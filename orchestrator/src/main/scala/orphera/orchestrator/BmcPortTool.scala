// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import scala.sys.process.{Process, ProcessLogger}
import scala.util.Try

import io.circe.Json
import io.circe.yaml.parser

/** `orphera bmc-port`: the VirtualBMC port tables, one file per hypervisor in
  * `<config-dir>/bmc-ports/` (docs/IRONIC-DESIGN.md, section 5a). The files are
  * the source of truth: `allocate`, `release`, `move` and `import` change them
  * for you to commit, and `orphera db load` copies them into the database.
  * `check` and `import` ask VirtualBMC on the hypervisors, through
  * `orphera run`; the other actions read and write files only.
  */
object BmcPortTool:

  val Usage: String =
    """Usage: orphera [-c <config-dir>] bmc-port <action> [args...]
      |
      |The VirtualBMC (IPMI) ports of the VMs, one table per hypervisor in <config-dir>/bmc-ports/<hypervisor>.yaml.
      |The files are the source of truth: the actions that change them leave the change for you to commit
      |(and `orphera db load` copies them into the database).
      |
      |  list [<hypervisor>...]       the tables: hypervisor, port, VM
      |  port <vm>                    the VM's port, alone on a line (for scripts); exit 1 if it has none
      |  allocate <vm>                the lowest free port in the table of the VM's hypervisor (its config's
      |                               hypervisor:); a VM that has one keeps it. A hypervisor with no table yet
      |                               gets one, with the range 6230-6999 or --range FIRST-LAST
      |  release <vm>                 removes the VM's entry
      |  move <vm> <hypervisor>       releases the VM's port and allocates one on <hypervisor> (for move-vm.sh)
      |  check [<hypervisor>...]      compares each table with the endpoints VirtualBMC runs on that hypervisor
      |                               and with the configs; read-only; exit 1 on any difference
      |  import <hypervisor>          writes the table of <hypervisor> from the endpoints VirtualBMC runs there
      |                               now (their ports unchanged); refuses if the table exists
      |
      |allocate, release, move and import refuse to change a file that has uncommitted changes, so that each
      |change is one commit. Default hypervisors (list, check): every table there is.
      |Exit code: 0 done, 1 an error or a difference, 2 wrong usage.""".stripMargin

  private sealed trait Cmd
  private final case class ListCmd(hypervisors: List[String]) extends Cmd
  private final case class PortCmd(vm: String) extends Cmd
  private final case class AllocateCmd(vm: String, range: Option[(Int, Int)])
      extends Cmd
  private final case class ReleaseCmd(vm: String) extends Cmd
  private final case class MoveCmd(vm: String, hypervisor: String) extends Cmd
  private final case class CheckCmd(hypervisors: List[String]) extends Cmd
  private final case class ImportCmd(
      hypervisor: String,
      range: Option[(Int, Int)]
  ) extends Cmd

  private def names(args: List[String]): Either[String, List[String]] =
    args.find(a => !BmcPorts.plainName(a)) match
      case Some(bad) => Left(s"not a plain name: $bad")
      case None      => Right(args)

  private def one(args: List[String], what: String): Either[String, String] =
    names(args).flatMap {
      case List(n) => Right(n)
      case _       => Left(s"give one $what")
    }

  private def parseRange(
      args: List[String]
  ): Either[String, (Option[(Int, Int)], List[String])] =
    args match
      case "--range" :: r :: rest =>
        r.split("-", -1).toList.map(_.trim.toIntOption) match
          case List(Some(a), Some(b)) if a >= 1024 && a <= b && b <= 65535 =>
            Right((Some((a, b)), rest))
          case _ => Left(s"--range FIRST-LAST, ports from 1024 to 65535: $r")
      case other => Right((None, other))

  /** The command, or a usage error. */
  private def parse(action: String, rest: List[String]): Either[String, Cmd] =
    action match
      case "list"     => names(rest).map(ListCmd(_))
      case "port"     => one(rest, "VM").map(PortCmd(_))
      case "release"  => one(rest, "VM").map(ReleaseCmd(_))
      case "check"    => names(rest).map(CheckCmd(_))
      case "allocate" =>
        parseRange(rest).flatMap((range, args) =>
          one(args, "VM").map(AllocateCmd(_, range))
        )
      case "import" =>
        parseRange(rest).flatMap((range, args) =>
          one(args, "hypervisor").map(ImportCmd(_, range))
        )
      case "move" =>
        names(rest).flatMap {
          case List(vm, hv) => Right(MoveCmd(vm, hv))
          case _            => Left("give a VM and the hypervisor it moves to")
        }
      case other => Left(s"unknown action: $other")

  def run(args: List[String]): Int =
    args match
      case Nil =>
        System.err.println(Usage)
        2
      case List("-h") | List("--help") =>
        println(Usage)
        0
      case action :: rest =>
        parse(action, rest) match
          case Left(why) =>
            System.err.println(why)
            System.err.println(Usage)
            2
          case Right(cmd) =>
            val outcome = ValidateSchemas
              .localPath(Locations.configDir)
              .flatMap(dir =>
                cmd match
                  case ListCmd(hvs)       => list(dir, hvs)
                  case PortCmd(vm)        => port(dir, vm)
                  case AllocateCmd(vm, r) => allocate(dir, vm, r)
                  case ReleaseCmd(vm)     => release(dir, vm)
                  case MoveCmd(vm, hv)    => move(dir, vm, hv)
                  case CheckCmd(hvs)      => check(dir, hvs)
                  case ImportCmd(hv, r)   => importTable(dir, hv, r)
              )
            outcome match
              case Right(code) => code
              case Left(why)   =>
                System.err.println(s"Error: $why")
                1

  private type Result = Either[String, Int]

  // ---- the files -------------------------------------------------------------

  def tablesDir(configDir: String): Path =
    Paths.get(configDir, BmcPorts.DirName)

  def fileFor(configDir: String, hypervisor: String): Path =
    tablesDir(configDir).resolve(s"$hypervisor.yaml")

  private def readYaml(path: Path): Either[String, Json] =
    Try(Files.readString(path, UTF_8)).toEither.left
      .map(e => s"cannot read $path: ${ValidateSchemas.message(e)}")
      .flatMap(text =>
        parser.parse(text).left.map(e => s"$path: ${e.getMessage}")
      )

  /** Every table in `<config-dir>/bmc-ports/`, each with its file's path; none
    * if the directory is not there.
    */
  def readTables(
      configDir: String
  ): Either[String, List[(String, BmcPorts.Table)]] =
    val dir = tablesDir(configDir)
    if !Files.isDirectory(dir) then Right(Nil)
    else
      ValidateSchemas
        .listConfigFiles(dir.toString)
        .flatMap(paths =>
          paths.foldRight(
            Right(Nil): Either[String, List[(String, BmcPorts.Table)]]
          )((path, acc) =>
            for
              doc <- readYaml(Paths.get(path))
              t <- BmcPorts.fromJson(path, doc)
              rest <- acc
            yield (path, t) :: rest
          )
        )

  /** Each VM config's hostname and hypervisor. */
  def vmHypervisors(configDir: String): Either[String, Map[String, String]] =
    ValidateSchemas
      .listConfigFiles(configDir)
      .flatMap(paths =>
        paths.foldRight(Right(Nil): Either[String, List[(String, String)]])(
          (path, acc) =>
            for
              doc <- readYaml(Paths.get(path))
              rest <- acc
            yield BmcPorts.vmOf(doc).toList ++ rest
        )
      )
      .map(_.toMap)

  /** The inventory's node names, if it can be read. */
  private def inventoryNames: Option[Set[String]] =
    ValidateSchemas
      .localPath(Locations.inventory)
      .flatMap(p => readYaml(Paths.get(p)))
      .toOption
      .map(doc =>
        doc.hcursor
          .downField("nodes")
          .focus
          .flatMap(_.asArray)
          .toList
          .flatMap(_.toList)
          .flatMap(n => n.hcursor.downField("name").focus.flatMap(_.asString))
          .toSet
      )

  /** Refuses when `file` has changes git has not committed (in a git work tree;
    * elsewhere there is nothing to protect).
    */
  private def committed(file: Path): Either[String, Unit] =
    val parent = Option(file.toAbsolutePath.getParent).getOrElse(Paths.get("."))
    val dir = Iterator
      .iterate(parent)(p => Option(p.getParent).getOrElse(p))
      .take(64)
      .find(Files.isDirectory(_))
      .getOrElse(Paths.get("."))
    val out = new StringBuilder
    val code = Try(
      Process(
        Seq("git", "status", "--porcelain", "--", file.toAbsolutePath.toString),
        dir.toFile
      ).!(ProcessLogger(line => out.append(line).append('\n'), _ => ()))
    ).getOrElse(-1)
    if code == 0 && out.toString.trim.nonEmpty then
      Left(
        s"$file has uncommitted changes: commit or discard them first, so that each change is one commit"
      )
    else Right(())

  /** Writes a table after checking the rules for its hypervisor; problems in
    * other tables are printed as warnings.
    */
  private def write(
      configDir: String,
      changed: List[BmcPorts.Table]
  ): Either[String, Unit] =
    for
      tables <- readTables(configDir)
      vms <- vmHypervisors(configDir)
      byHv = changed.map(t => t.hypervisor -> t).toMap
      after = tables.map((path, t) =>
        (ValidateSchemas.stem(path), byHv.getOrElse(t.hypervisor, t))
      ) ++ changed
        .filterNot(t => tables.exists(_._2.hypervisor == t.hypervisor))
        .map(t => (t.hypervisor, t))
      problems = BmcPorts.problems(after, vms, inventoryNames)
      (mine, others) = problems.partition(p => byHv.contains(p.hypervisor))
      _ <-
        if mine.isEmpty then Right(())
        else
          Left(
            ("not written, the result would break the rules:" ::
              mine.map(p => s"  ${p.hypervisor}: ${p.message}")).mkString("\n")
          )
      _ <- Try {
        Files.createDirectories(tablesDir(configDir))
        changed.foreach(t =>
          Files.writeString(
            fileFor(configDir, t.hypervisor),
            BmcPorts.render(t),
            UTF_8
          )
        )
      }.toEither.left.map(e => s"cannot write: ${ValidateSchemas.message(e)}")
    yield others.foreach(p =>
      System.err.println(s"warning: ${p.hypervisor}: ${p.message}")
    )

  // ---- the actions -------------------------------------------------------------

  private def list(dir: String, hvs: List[String]): Result =
    readTables(dir).map { tables =>
      val have = tables.map(_._2)
      val wanted =
        if hvs.isEmpty then have
        else have.filter(t => hvs.contains(t.hypervisor))
      val missing = hvs.filterNot(a => have.exists(_.hypervisor == a))
      missing.foreach(a =>
        System.err.println(s"$a: no table (${fileFor(dir, a)})")
      )
      wanted.sortBy(_.hypervisor).foreach { t =>
        if t.entries.isEmpty then
          println(s"${t.hypervisor}\t-\t(no ports; range ${t.first}-${t.last})")
        else
          t.sorted.entries
            .foreach(e => println(s"${t.hypervisor}\t${e.port}\t${e.node}"))
      }
      if missing.isEmpty then 0 else 1
    }

  private def hypervisorCheck(
      vm: String,
      p: Int,
      t: BmcPorts.Table,
      vms: Map[String, String]
  ): Either[String, Unit] =
    vms.get(vm) match
      case Some(hv) if hv == t.hypervisor => Right(())
      case Some(hv)                       =>
        Left(
          s"$vm has port $p on ${t.hypervisor}, but its config says hypervisor: $hv (orphera bmc-port move $vm $hv)"
        )
      case None => Left(s"$vm has port $p on ${t.hypervisor}, but no VM config")

  private def port(dir: String, vm: String): Result =
    for
      tables <- readTables(dir)
      vms <- vmHypervisors(dir)
      t <- BmcPorts
        .holding(tables.map(_._2), vm)
        .toRight(s"$vm has no port: orphera bmc-port allocate $vm, then commit")
      p <- t.portOf(vm).toRight(s"$vm has no port")
      _ <- hypervisorCheck(vm, p, t, vms)
    yield
      println(p)
      0

  private def allocate(
      dir: String,
      vm: String,
      range: Option[(Int, Int)]
  ): Result =
    for
      tables <- readTables(dir)
      vms <- vmHypervisors(dir)
      hv <- vms.get(vm).toRight(s"$vm has no VM config in $dir")
      _ <- BmcPorts.holding(tables.map(_._2), vm) match
        case Some(t) if t.hypervisor != hv =>
          Left(
            s"$vm already has port ${t.portOf(vm).getOrElse(0)} on ${t.hypervisor}; its config says $hv: use orphera bmc-port move $vm $hv"
          )
        case _ => Right(())
      table = tables
        .map(_._2)
        .find(_.hypervisor == hv)
        .getOrElse(
          range.fold(BmcPorts.empty(hv))((a, b) =>
            BmcPorts.Table(hv, a, b, Nil)
          )
        )
      result <- BmcPorts.allocate(table, vm)
      (updated, p, changed) = result
      _ <-
        if changed then
          committed(fileFor(dir, hv)).flatMap(_ => write(dir, List(updated)))
        else Right(())
    yield
      if changed then
        println(
          s"$vm: port $p on $hv (written to ${fileFor(dir, hv)}; commit it)"
        )
      else println(s"$vm: port $p on $hv (already allocated; nothing changed)")
      0

  private def release(dir: String, vm: String): Result =
    for
      tables <- readTables(dir)
      held = BmcPorts.holding(tables.map(_._2), vm)
      _ <- held.fold(Right(()): Either[String, Unit])(t =>
        committed(fileFor(dir, t.hypervisor))
          .flatMap(_ => write(dir, List(BmcPorts.release(t, vm))))
      )
    yield
      held match
        case None    => println(s"$vm has no port; nothing changed")
        case Some(t) =>
          println(
            s"$vm: port ${t.portOf(vm).getOrElse(0)} on ${t.hypervisor} released (written to ${fileFor(dir, t.hypervisor)}; commit it)"
          )
      0

  private def move(dir: String, vm: String, hv: String): Result =
    for
      tables <- readTables(dir)
      vms <- vmHypervisors(dir)
      _ <- vms.get(vm) match
        case Some(h) if h == hv => Right(())
        case Some(h)            =>
          Left(
            s"$vm's config says hypervisor: $h; set it to $hv first (move-vm.sh does)"
          )
        case None => Left(s"$vm has no VM config in $dir")
      from = BmcPorts.holding(tables.map(_._2), vm)
      target = tables
        .map(_._2)
        .find(_.hypervisor == hv)
        .getOrElse(BmcPorts.empty(hv))
      result <- BmcPorts.allocate(target, vm)
      (updated, p, changed) = result
      released = from
        .filter(_.hypervisor != hv)
        .map(BmcPorts.release(_, vm))
        .toList
      toWrite = (if changed then List(updated) else Nil) ++ released
      _ <- toWrite.foldLeft(Right(()): Either[String, Unit])((acc, t) =>
        acc.flatMap(_ => committed(fileFor(dir, t.hypervisor)))
      )
      _ <- if toWrite.isEmpty then Right(()) else write(dir, toWrite)
    yield
      from match
        case Some(t) if t.hypervisor == hv =>
          println(s"$vm: already on $hv with port $p; nothing changed")
        case Some(t) =>
          println(
            s"$vm: port ${t.portOf(vm).getOrElse(0)} on ${t.hypervisor} released, port $p on $hv allocated (commit both files)"
          )
        case None =>
          println(s"$vm: had no port; port $p on $hv allocated (commit it)")
      0

  // ---- asking VirtualBMC --------------------------------------------------------

  /** The script run on a hypervisor: the endpoints as one JSON line after
    * `VBMC|ok|`, or why not after `VBMC|error|`.
    */
  private val ListScript: String =
    """B=/opt/virtualbmc/bin/vbmc
      |if [ ! -x "$B" ]; then echo "VBMC|error|VirtualBMC is not installed here (manifests/virtualbmc.scala)"; exit 0; fi
      |if out=$(HOME=/root "$B" list -f json --noindent 2>&1); then
      |  echo "VBMC|ok|$(printf '%s' "$out" | tr '\n' ' ')"
      |else
      |  echo "VBMC|error|vbmc list failed: $(printf '%s' "$out" | tr '\n' ' ')"
      |fi""".stripMargin

  /** The `orphera` to run `orphera run` with: ORPHERA_BMC_PORT_ORPHERA (a
    * stand-in, for tests), else `orphera` on the PATH.
    */
  private def orpheraCommand: String =
    sys.env
      .get("ORPHERA_BMC_PORT_ORPHERA")
      .map(_.trim)
      .filter(_.nonEmpty)
      .getOrElse("orphera")

  def endpoints(hypervisor: String): Either[String, List[BmcPorts.Endpoint]] =
    val out = new StringBuilder
    Try(
      Process(
        Seq(
          orpheraCommand,
          "run",
          "--nodes",
          hypervisor,
          "--quiet",
          "--timeout",
          "60",
          "--",
          "sh",
          "-c",
          ListScript
        )
      ).!(
        ProcessLogger(
          l => out.append(l).append('\n'),
          l => out.append(l).append('\n')
        )
      )
    ).toEither.left
      .map(e => s"cannot run $orpheraCommand: ${ValidateSchemas.message(e)}")
      .flatMap(_ => BmcPorts.parseEndpoints(out.toString))
      .left
      .map(why => s"$hypervisor: $why")

  private def check(dir: String, hvs: List[String]): Result =
    for
      tables <- readTables(dir)
      vms <- vmHypervisors(dir)
    yield
      val wanted =
        if hvs.isEmpty then tables.map(_._2)
        else tables.map(_._2).filter(t => hvs.contains(t.hypervisor))
      val missing = hvs.filterNot(a => tables.exists(_._2.hypervisor == a))
      val ruleLines = BmcPorts
        .problems(
          tables.map((p, t) => (ValidateSchemas.stem(p), t)),
          vms,
          inventoryNames
        )
        .filter(p => wanted.exists(_.hypervisor == p.hypervisor))
        .map(p => s"${p.hypervisor}: ${p.message}")
      val liveLines = wanted.sortBy(_.hypervisor).flatMap { t =>
        endpoints(t.hypervisor) match
          case Left(why)  => List(s"cannot ask VirtualBMC: $why")
          case Right(eps) => BmcPorts.differences(t, eps)
      }
      val lines = missing.map(a =>
        s"$a: no table (${fileFor(dir, a)})"
      ) ++ ruleLines ++ liveLines
      lines.foreach(println)
      if lines.isEmpty then
        println(
          s"the tables of ${wanted.map(_.hypervisor).sorted.mkString(", ")} agree with VirtualBMC and the configs"
        )
        0
      else
        println(s"${lines.size} difference(s)")
        1

  private def importTable(
      dir: String,
      hv: String,
      range: Option[(Int, Int)]
  ): Result =
    for
      _ <-
        if Files.exists(fileFor(dir, hv)) then
          Left(
            s"${fileFor(dir, hv)} exists: use orphera bmc-port check $hv to compare it"
          )
        else Right(())
      vms <- vmHypervisors(dir)
      eps <- endpoints(hv)
      made = BmcPorts.imported(
        hv,
        eps,
        vms,
        range.getOrElse((BmcPorts.DefaultFirst, BmcPorts.DefaultLast))
      )
      (table, skipped) = made
      _ <- write(dir, List(table))
    yield
      skipped.foreach(s => println(s"left out: $s"))
      println(
        s"$hv: ${table.entries.size} port(s) imported, range ${table.first}-${table.last} (written to ${fileFor(dir, hv)}; commit it)"
      )
      0
