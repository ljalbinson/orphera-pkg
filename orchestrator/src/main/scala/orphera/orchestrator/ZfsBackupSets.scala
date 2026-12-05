// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

import scala.collection.mutable
import scala.util.Try

/** `orphera zfs-backup-sets`: lists the KVM backup sets held on ZFS backup
  * pools, and can destroy the old ones. It replaces utils/zfs-backup-sets.py,
  * which was kept in /usr/local/sbin on router0.
  *
  * A backup set is `<pool>/kvm/<YYYY-MM-DD>/<host>`, holding one dataset per
  * VM. Each set is compared with the live VMs in `<live-root>/<host>` (default
  * `tank/kvm`) so that an incomplete set is flagged. The sets are listed oldest
  * first, and all but the newest `--keep` (default 3) are marked OLDER.
  *
  * `--delete` acts on exactly the sets the listing marks OLDER. It is a dry run
  * (`zfs destroy -r -n -v`) unless `--yes` is given. The newest set of each
  * host, in any pool, is never deleted whatever `--keep` says, and a name is
  * checked against `<pool>/kvm/<date>/<host>` before it is destroyed.
  *
  * It runs `zfs` on this machine only and sends nothing to a node. `zfs` is
  * reached through the `Zfs` trait so that the check can stand in for it.
  */
object ZfsBackupSets:

  val Usage: String =
    """Usage: orphera zfs-backup-sets [--input FILE] [--pool POOL] [--live-root DATASET]
      |                                [--keep N] [-v] [--delete [--yes]]
      |
      |Lists the KVM backup sets <pool>/kvm/<YYYY-MM-DD>/<host> and compares each
      |with the live VMs in <live-root>/<host>, so that incomplete sets show.
      |
      |  --input FILE        read saved `zfs list` output instead of running zfs
      |  --pool POOL         only show this backup pool
      |  --live-root DATASET dataset holding the live VMs (default: tank/kvm)
      |  --keep N            the newest N sets are kept; older ones are marked
      |                      OLDER (default: 3, at least 1)
      |  -v, --verbose       list the VMs in each set
      |  --delete            destroy the sets marked OLDER: a dry run
      |                      (zfs destroy -r -n -v) unless --yes is given; the
      |                      newest set of each host, in any pool, is never
      |                      deleted, whatever --keep says
      |  --yes               with --delete: really destroy, instead of a dry run""".stripMargin

  /** What this tool needs from `zfs`. */
  trait Zfs:
    /** The lines of `zfs list -H -p -o name,used -t filesystem`. */
    def list(): Either[String, List[String]]

    /** Runs `zfs destroy` (a dry run unless `execute`): whether it succeeded
      * and what it printed, standard error included.
      */
    def destroy(
        name: String,
        recursive: Boolean,
        execute: Boolean
    ): (Boolean, String)

  /** The `zfs destroy` command line. Without `execute` it is `-n -v`, which
    * destroys nothing and lists what would go, snapshots included.
    */
  def destroyCommand(
      name: String,
      recursive: Boolean,
      execute: Boolean
  ): List[String] =
    List("zfs", "destroy") ++
      (if recursive then List("-r") else Nil) ++
      (if execute then Nil else List("-n", "-v")) :+ name

  /** The real `zfs`. */
  object RealZfs extends Zfs:
    private def runCommand(
        command: List[String],
        mergeErrors: Boolean
    ): Either[String, (Int, String)] =
      Try {
        val builder = new ProcessBuilder(command*)
        if mergeErrors then builder.redirectErrorStream(true)
        else builder.redirectError(ProcessBuilder.Redirect.INHERIT)
        val p = builder.start()
        p.getOutputStream.close()
        val out = new String(p.getInputStream.readAllBytes(), UTF_8)
        (p.waitFor(), out)
      }.toEither.left.map(e => s"cannot run zfs: ${e.getMessage}")

    def list(): Either[String, List[String]] =
      runCommand(
        List("zfs", "list", "-H", "-p", "-o", "name,used", "-t", "filesystem"),
        mergeErrors = false
      ).flatMap { (code, out) =>
        if code == 0 then Right(splitLines(out))
        else Left(s"zfs list failed (exit status $code)")
      }

    def destroy(
        name: String,
        recursive: Boolean,
        execute: Boolean
    ): (Boolean, String) =
      runCommand(destroyCommand(name, recursive, execute), mergeErrors = true)
        .fold(msg => (false, msg), (code, out) => (code == 0, out.trim))

  private def splitLines(text: String): List[String] =
    text.split("\r?\n", -1).toList

  // ---- sizes ----------------------------------------------------------------

  private val Units = "BKMGTP"
  private val SizeText = """([\d.]+)([BKMGTP])""".r

  /** Bytes from `8.08G`, `96K` or a plain number of bytes; 0 for anything else.
    */
  def parseSize(text: String): Long =
    val s = text.trim
    if s.nonEmpty && s.forall(c => c >= '0' && c <= '9') then
      Try(s.toLong).getOrElse(0L)
    else
      s match
        case SizeText(number, unit) =>
          Try(number.toDouble).toOption
            .map(n =>
              (n * Math.pow(1024.0, Units.indexOf(unit).toDouble)).toLong
            )
            .getOrElse(0L)
        case _ => 0L

  /** `1.5K`, `8.1G`; whole bytes as `96B`. Rounds half to even on the exact
    * value, as the Python script did.
    */
  def human(bytes: Long): String =
    def digits(n: Double, places: Int): String =
      new java.math.BigDecimal(n)
        .setScale(places, java.math.RoundingMode.HALF_EVEN)
        .toPlainString
    @scala.annotation.tailrec
    def loop(n: Double, units: List[Char]): String =
      units match
        case _ :: rest if n >= 1024 && rest.nonEmpty =>
          loop(n / 1024, rest)
        case unit :: _ =>
          if unit == 'B' then s"${digits(n, 0)}B" else s"${digits(n, 1)}$unit"
        case Nil => s"${digits(n, 0)}B"
    loop(bytes.toDouble, Units.toList)

  // ---- reading the datasets -------------------------------------------------

  /** The dataset names and bytes used, in the order first seen, from `zfs list`
    * output or from a paste of it: prompts, the NAME header, snapshot lines and
    * blank lines are skipped.
    */
  def parseDatasets(lines: List[String]): List[(String, Long)] =
    val found = mutable.LinkedHashMap.empty[String, Long]
    lines.foreach { line =>
      line.trim.split("\\s+").toList.filter(_.nonEmpty) match
        case name :: used :: _
            if name != "NAME" && !name.contains("$") && !name.contains("@") =>
          found(name) = parseSize(used)
        case _ => ()
    }
    found.toList

  // ---- the listing ----------------------------------------------------------

  private val DateText = """\d{4}-\d{2}-\d{2}""".r
  private val SetName = """[^/@]+/kvm/\d{4}-\d{2}-\d{2}/[^/@]+""".r

  final case class Options(
      input: Option[String] = None,
      pool: Option[String] = None,
      liveRoot: String = "tank/kvm",
      keep: Int = 3,
      delete: Boolean = false,
      yes: Boolean = false,
      verbose: Boolean = false
  )

  /** One backup set: its dataset's own use and the use of each VM in it. */
  private final case class BackupSet(
      pool: String,
      date: String,
      host: String,
      used: Long,
      vms: Map[String, Long]
  ):
    def name: String = s"$pool/kvm/$date/$host"

  private val ValueFlags = Set("--input", "--pool", "--live-root", "--keep")

  /** `--flag=value` as `--flag value`. */
  private def splitEquals(args: List[String]): List[String] =
    args.flatMap { a =>
      a.indexOf('=') match
        case i if a.startsWith("--") && i > 0 =>
          List(a.substring(0, i), a.substring(i + 1))
        case _ => List(a)
    }

  private def parse(
      args: List[String],
      o: Options
  ): Either[String, Options] =
    args match
      case Nil                          => Right(o)
      case ("-v" | "--verbose") :: rest => parse(rest, o.copy(verbose = true))
      case "--delete" :: rest           => parse(rest, o.copy(delete = true))
      case "--yes" :: rest              => parse(rest, o.copy(yes = true))
      case flag :: Nil if ValueFlags.contains(flag) =>
        Left(s"$flag needs a value")
      case "--input" :: v :: rest     => parse(rest, o.copy(input = Some(v)))
      case "--pool" :: v :: rest      => parse(rest, o.copy(pool = Some(v)))
      case "--live-root" :: v :: rest =>
        parse(rest, o.copy(liveRoot = v))
      case "--keep" :: v :: rest =>
        Try(v.trim.toInt).toOption match
          case Some(n) => parse(rest, o.copy(keep = n))
          case None    => Left(s"--keep: invalid integer value: '$v'")
      case other :: _ => Left(s"unrecognized argument: $other")

  /** The options, or why the command line is wrong. */
  def parseOptions(args: List[String]): Either[String, Options] =
    parse(splitEquals(args), Options()).flatMap { o =>
      if o.yes && !o.delete then Left("--yes only makes sense with --delete")
      else if o.delete && o.input.nonEmpty then
        Left(
          "--delete works on the live pool; it cannot be combined with --input"
        )
      else if o.keep < 1 then Left("--keep must be at least 1")
      else Right(o)
    }

  private def padRight(s: String, width: Int): String =
    s + " " * math.max(0, width - s.length)

  private def padLeft(s: String, width: Int): String =
    " " * math.max(0, width - s.length) + s

  /** The VMs on each live host: `<live-root>/<host>/<vm>`. */
  private def liveVms(
      datasets: List[(String, Long)],
      liveRoot: String
  ): Map[String, Set[String]] =
    val prefix = liveRoot + "/"
    datasets
      .map(_._1)
      .filter(_.startsWith(prefix))
      .map(_.substring(prefix.length).split("/", -1).toList)
      .collect { case host :: vm :: Nil => host -> vm }
      .groupMap(_._1)(_._2)
      .view
      .mapValues(_.toSet)
      .toMap

  /** The backup sets `<pool>/kvm/<date>/<host>[/<vm>]`, in the order first
    * seen.
    */
  private def backupSets(
      datasets: List[(String, Long)],
      pool: Option[String]
  ): List[BackupSet] =
    val found = mutable.LinkedHashMap.empty[(String, String, String), BackupSet]
    datasets.foreach { (name, used) =>
      name.split("/", -1).toList match
        case p :: "kvm" :: date :: host :: rest
            if DateText.matches(date) && pool.forall(_ == p) =>
          val key = (p, date, host)
          val current =
            found.getOrElse(key, BackupSet(p, date, host, 0L, Map()))
          found(key) = rest match
            case Nil       => current.copy(used = used)
            case vm :: Nil => current.copy(vms = current.vms.updated(vm, used))
            case _         => current
        case _ => ()
    }
    found.values.toList

  /** Lists the sets, and with `--delete` destroys the old ones. The exit
    * status.
    */
  private def report(
      o: Options,
      datasets: List[(String, Long)],
      zfs: Zfs,
      out: String => Unit
  ): Int =
    val live = liveVms(datasets, o.liveRoot)
    val sets = backupSets(datasets, o.pool)
    if sets.isEmpty then
      out("No backup sets found.")
      0
    else
      val ordered = sets.sortBy(s => (s.date, s.pool))
      val nOld = math.max(ordered.length - o.keep, 0)

      val header =
        s"${padRight("AGE", 6)} ${padRight("POOL", 18)} ${padRight("DATE", 10)}  " +
          s"${padRight("HOST", 10)} ${padLeft("VMS", 7)} ${padLeft("SIZE", 8)}  STATUS"
      out(header)
      out("-" * header.length)
      ordered.zipWithIndex.foreach { (s, i) =>
        val age = if i < nOld then "OLDER" else "NEWEST"
        val expected = live.getOrElse(s.host, Set.empty[String])
        val have = s.vms.keySet
        val missing = (expected -- have).toList.sorted
        val extra = (have -- expected).toList.sorted
        val count =
          if expected.nonEmpty then s"${have.size}/${expected.size}"
          else have.size.toString
        val status0 =
          if expected.isEmpty then "no live host to compare"
          else if missing.nonEmpty then
            "INCOMPLETE - missing: " + missing.mkString(", ")
          else "complete"
        val status =
          if extra.nonEmpty then
            status0 + "  (not live now: " + extra.mkString(", ") + ")"
          else status0
        out(
          s"${padRight(age, 6)} ${padRight(s.pool, 18)} ${padRight(s.date, 10)}  " +
            s"${padRight(s.host, 10)} ${padLeft(count, 7)} ${padLeft(human(s.used), 8)}  $status"
        )
        if o.verbose then
          s.vms.toList.sortBy(_._1).foreach { (vm, used) =>
            out(
              s"${" " * 49}${padRight(vm, 10)} ${padLeft(human(used), 8)}"
            )
          }
      }

      val older = ordered.take(nOld)
      out("")
      if nOld > 0 then
        out(
          s"$nOld set(s) older than the newest ${o.keep}, using ${human(older.map(_.used).sum)}:"
        )
        older.foreach(s => out(s"  ${s.name}"))
      else out(s"No sets older than the newest ${o.keep}.")
      out("")
      ordered.groupBy(_.pool).toList.sortBy(_._1).foreach { (pool, inPool) =>
        out(
          s"${padRight(pool, 18)} ${inPool.length} set(s), ${human(inPool.map(_.used).sum)}"
        )
      }

      if o.delete then deleteOldSets(ordered, nOld, datasets, o.yes, zfs, out)
      else 0

  /** Destroys the OLDER sets, except the newest set of each host. The exit
    * status: 1 if any destroy failed.
    */
  private def deleteOldSets(
      ordered: List[BackupSet],
      nOld: Int,
      datasets: List[(String, Long)],
      execute: Boolean,
      zfs: Zfs,
      out: String => Unit
  ): Int =
    val names = datasets.map(_._1)
    // the newest set of each host, in any pool, is always kept
    val newest: Map[String, (String, String)] =
      ordered.map(s => (s.host, (s.date, s.pool))).toMap
    val (kept, toDelete) =
      ordered
        .take(nOld)
        .partition(s => newest.get(s.host).contains((s.date, s.pool)))

    out("")
    kept.foreach(s => out(s"keeping ${s.name}: newest set for that host"))
    if toDelete.isEmpty then
      out("Nothing to delete.")
      0
    else
      out(
        (if execute then "DELETING" else "DRY RUN - would delete") +
          s" ${toDelete.length} set(s):"
      )
      def indented(text: String): String = "    " + text.replace("\n", "\n    ")

      val results = toDelete.map { s =>
        val name = s.name
        // never destroy anything that is not exactly <pool>/kvm/<date>/<host>
        if !SetName.matches(name) then
          out(s"  refusing odd name $name")
          (name, false)
        else
          val (ok, text) = zfs.destroy(name, recursive = true, execute)
          out(s"  $name: ${if ok then "ok" else "FAILED"}")
          if text.nonEmpty then out(indented(text))
          (name, ok)
      }
      val gone = results.collect { case (name, true) => name }.toSet
      val failed = results.count(!_._2)

      // remove date datasets that are now empty
      toDelete.map(s => (s.pool, s.date)).distinct.sorted.foreach {
        (pool, date) =>
          val parent = s"$pool/kvm/$date"
          if names.contains(parent) then
            val left = names.filter(n =>
              n.startsWith(parent + "/") &&
                !gone.exists(g => n == g || n.startsWith(g + "/"))
            )
            if left.isEmpty then
              if execute then
                val (ok, text) = zfs.destroy(parent, recursive = false, true)
                out(s"  $parent (now empty): ${
                    if ok then "ok" else "not removed"
                  }")
                if text.nonEmpty && !ok then out(indented(text))
              else out(s"  $parent would be removed too (empty afterwards)")
      }

      if !execute then
        out("")
        out("Dry run only. Re-run with --yes to destroy.")
      if failed > 0 then 1 else 0

  /** Runs the tool with `zfs` and the two output streams given: the exit status
    * (0 done, 1 failed, 2 wrong command line).
    */
  def runWith(
      args: List[String],
      zfs: Zfs,
      out: String => Unit,
      err: String => Unit
  ): Int =
    if args.exists(a => a == "-h" || a == "--help") then
      out(Usage)
      0
    else
      parseOptions(args) match
        case Left(why) =>
          err(Usage)
          err(s"orphera zfs-backup-sets: error: $why")
          2
        case Right(o) =>
          val lines = o.input match
            case Some(file) =>
              Try(
                new String(Files.readAllBytes(Paths.get(file)), UTF_8)
              ).toEither.left
                .map(e => s"$file: ${e.getMessage}")
                .map(splitLines)
            case None => zfs.list()
          lines match
            case Left(why) =>
              err(s"error reading datasets: $why")
              1
            case Right(ls) => report(o, parseDatasets(ls), zfs, out)

  def run(args: List[String]): Int =
    runWith(args, RealZfs, s => println(s), s => System.err.println(s))
