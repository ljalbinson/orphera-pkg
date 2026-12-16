// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*
import scala.util.Try

import io.circe.Json
import io.circe.yaml.parser

/** `orphera db`: the inventory and the per-VM configs in MariaDB
  * (docs/MARIADB.md). The files in git are the source of truth and the database
  * is a copy loaded from them.
  *
  *   - `db load` writes the files as SQL on standard output (`DbLoad`); it
  *     checks them first, as `validate-schemas` does, and writes nothing if
  *     there is an error. It connects to nothing: pipe it to `mariadb orphera`.
  *   - `db export` reads the tables (only `SELECT`, over the verified TLS
  *     connection `-I mariadb://...` uses) and writes them as files, and/or
  *     compares them with the files (`DbExport`).
  */
object DbTool:

  val Usage: String =
    """Usage:
      |  orphera [-I <inventory>] [-c <config-dir>] db load [--replace] [--schemas <dir>] [<config-file>...]
      |  orphera [-I <inventory>] [-c <config-dir>] db export --from mariadb://<user>@<host>[:<port>]/<database> [--out <dir> [--force]] [--compare]
      |
      |Both include the VirtualBMC port tables (<config-dir>/bmc-ports/, schemas/mariadb/003-bmc-ports.sql);
      |load includes them only when no config files are named.
      |
      |db load     the inventory and the configs as SQL on standard output, for `mariadb orphera`.
      |            They are checked first (as validate-schemas does) and nothing is written if there is
      |            an error. By default it only inserts, so loading twice fails and changes nothing;
      |            --replace first deletes every row, so the database becomes what the files are.
      |db export   reads the database (SELECT only; the password is the secret orphera/inventory-db-reader,
      |            the server's certificate is checked against the Orphera CA) and
      |              --compare  prints one line per difference from the inventory and configs (-I, -c);
      |                         exit 1 if there is any
      |              --out DIR  writes DIR/inventory.yaml and DIR/config/*.yaml; DIR must be empty or new
      |                         (--force: write over files that are there)
      |Exit code: 0 done, 1 an error or a difference, 2 wrong usage.""".stripMargin

  def run(args: List[String]): Int =
    args match
      case "load" :: rest              => loadDb(rest)
      case "export" :: rest            => exportDb(rest)
      case List("-h") | List("--help") =>
        println(Usage)
        0
      case _ =>
        System.err.println(Usage)
        2

  private def readYaml(path: String): Either[String, Json] =
    Try(Files.readString(Paths.get(path), UTF_8)).toEither.left
      .map(e => s"cannot read $path: ${ValidateSchemas.message(e)}")
      .flatMap(text =>
        parser.parse(text).left.map(e => s"$path: ${e.getMessage}")
      )

  private def sequence[A](
      xs: List[Either[String, A]]
  ): Either[String, List[A]] =
    xs.foldRight(Right(Nil): Either[String, List[A]])((x, acc) =>
      for
        a <- x
        rest <- acc
      yield a :: rest
    )

  // ---- db load ---------------------------------------------------------------

  private def loadDb(args: List[String]): Int =
    def go(
        rest: List[String],
        replace: Boolean,
        schemas: Option[String],
        files: List[String]
    ): Either[String, (Boolean, Option[String], List[String])] =
      rest match
        case Nil                 => Right((replace, schemas, files.reverse))
        case "--replace" :: tail => go(tail, true, schemas, files)
        case "--schemas" :: dir :: tail => go(tail, replace, Some(dir), files)
        case option :: _ if option.startsWith("-") =>
          Left(s"unknown option: $option")
        case file :: tail => go(tail, replace, schemas, file :: files)
    go(args, false, None, Nil) match
      case Left(why) =>
        System.err.println(why)
        System.err.println(Usage)
        2
      case Right((replace, schemasOpt, files)) =>
        val schemas = schemasOpt
          .orElse(
            sys.env.get("ORPHERA_SCHEMAS_DIR").map(_.trim).filter(_.nonEmpty)
          )
          .getOrElse("schemas")
        loadScript(schemas, files, replace) match
          case Right(text) =>
            print(text)
            0
          case Left((code, why)) =>
            System.err.println(why)
            code

  /** The script, or the exit code and why there is none. */
  private def loadScript(
      schemas: String,
      files: List[String],
      replace: Boolean
  ): Either[(Int, String), String] =
    ValidateSchemas
      .check(schemas, Locations.inventory, Locations.configDir, files) match
      case Left(why)      => Left((2, why))
      case Right(outcome) =>
        outcome.lines.foreach(System.err.println)
        if outcome.errors > 0 then
          Left((1, "not writing SQL: fix the errors above first"))
        else
          statementsFor(files).left
            .map(why => (1, why))
            .map(DbLoad.script(_, replace))

  private def statementsFor(
      files: List[String]
  ): Either[String, List[DbLoad.Insert]] =
    for
      inventoryPath <- ValidateSchemas.localPath(Locations.inventory)
      configDir <- ValidateSchemas.localPath(Locations.configDir)
      inventory <- readYaml(inventoryPath)
      paths <-
        if files.nonEmpty then Right(files)
        else ValidateSchemas.listConfigFiles(configDir)
      configs <- sequence(paths.map { path =>
        for
          doc <- readYaml(path)
          inserts <- doc.hcursor
            .downField("params")
            .focus
            .toRight(s"$path: no top-level params: map")
            .flatMap(DbLoad.config(ValidateSchemas.stem(path), _))
        yield inserts
      })
      // The VirtualBMC port tables (config/bmc-ports/) refer to every VM
      // config, so they are loaded only with all of them, after them.
      ports <-
        if files.nonEmpty then Right(Nil)
        else
          BmcPortTool
            .readTables(configDir)
            .map(ts => BmcPorts.inserts(ts.map(_._2)))
    yield DbLoad.inventory(inventory) ++ configs.flatten ++ ports

  // ---- db export ---------------------------------------------------------------

  private final case class ExportOptions(
      from: Option[String],
      out: Option[String],
      force: Boolean,
      compare: Boolean
  )

  private def exportDb(args: List[String]): Int =
    def go(
        rest: List[String],
        o: ExportOptions
    ): Either[String, ExportOptions] =
      rest match
        case Nil                   => Right(o)
        case "--from" :: v :: tail => go(tail, o.copy(from = Some(v)))
        case "--out" :: v :: tail  => go(tail, o.copy(out = Some(v)))
        case "--force" :: tail     => go(tail, o.copy(force = true))
        case "--compare" :: tail   => go(tail, o.copy(compare = true))
        case other :: _ => Left(s"unknown option or missing value: $other")
    go(args, ExportOptions(None, None, force = false, compare = false)) match
      case Left(why) =>
        System.err.println(why)
        System.err.println(Usage)
        2
      case Right(o) if o.from.isEmpty || (o.out.isEmpty && !o.compare) =>
        System.err.println("give --from, and --compare, --out DIR, or both")
        System.err.println(Usage)
        2
      case Right(o) =>
        val result = for
          location <- o.from.toRight("no --from")
          rows <- MariaDbSource.allRows(location)
          _ <- o.out.fold(Right(()): Either[String, Unit])(dir =>
            writeOut(rows, dir, o.force)
          )
          differences <-
            if o.compare then compareWithFiles(rows).map(Some(_))
            else Right(None)
        yield differences
        result match
          case Left(why) =>
            System.err.println(s"Error: $why")
            1
          case Right(None)        => 0
          case Right(Some(lines)) =>
            val where = s"${Locations.inventory} + ${Locations.configDir}"
            lines.foreach(println)
            if lines.isEmpty then
              println(s"the database equals $where")
              0
            else
              println(
                s"${lines.size} difference(s) between the database and $where"
              )
              1

  private def compareWithFiles(
      rows: DbDocuments.Rows
  ): Either[String, List[String]] =
    for
      inventoryPath <- ValidateSchemas.localPath(Locations.inventory)
      configDir <- ValidateSchemas.localPath(Locations.configDir)
      inventory <- readYaml(inventoryPath)
      paths <- ValidateSchemas.listConfigFiles(configDir)
      configs <- sequence(
        paths.map(p => readYaml(p).map(doc => ValidateSchemas.stem(p) -> doc))
      )
      lines <- DbExport.compare(rows, inventory, configs)
      fileTables <- BmcPortTool.readTables(configDir)
      dbTables <- BmcPorts.fromRows(rows)
    yield lines ++ BmcPorts.compare(fileTables.map(_._2), dbTables)

  private def isEmptyDir(dir: Path): Boolean =
    !Files.exists(dir) ||
      (Files.isDirectory(dir) &&
        scala.util
          .Using(Files.list(dir))(_.iterator().asScala.isEmpty)
          .getOrElse(false))

  /** Writes the database as `inventory.yaml` and the files of the `config`
    * directory under `dir`.
    */
  private def writeOut(
      rows: DbDocuments.Rows,
      dir: String,
      force: Boolean
  ): Either[String, Unit] =
    val out = Paths.get(dir)
    if !force && !isEmptyDir(out) then
      Left(
        s"$out is not empty; use an empty or new directory, or --force to write over files in it"
      )
    else
      for
        configs <- DbExport.configs(rows)
        tables <- BmcPorts.fromRows(rows)
        _ <- Try {
          Files.createDirectories(out.resolve("config"))
          if tables.nonEmpty then
            Files.createDirectories(
              out.resolve("config").resolve(BmcPorts.DirName)
            )
          tables.foreach(t =>
            Files.writeString(
              out
                .resolve("config")
                .resolve(BmcPorts.DirName)
                .resolve(s"${t.hypervisor}.yaml"),
              BmcPorts.render(t),
              UTF_8
            )
          )
          Files.writeString(
            out.resolve("inventory.yaml"),
            DbExport.yamlText(DbDocuments.inventory(rows)),
            UTF_8
          )
          configs.foreach((stem, doc) =>
            Files.writeString(
              out.resolve("config").resolve(s"$stem.yaml"),
              DbExport.yamlText(doc),
              UTF_8
            )
          )
        }.toEither.left.map(e =>
          s"cannot write under $out: ${ValidateSchemas.message(e)}"
        )
      yield println(
        s"wrote ${1 + configs.size + tables.size} file(s) under $out"
      )
