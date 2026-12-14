// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import io.circe.Json

/** The VirtualBMC port tables: one file per hypervisor,
  * `config/bmc-ports/<hypervisor>.yaml`, listing the IPMI port of each VM that
  * has an endpoint there (docs/IRONIC-DESIGN.md, section 5a). The files are the
  * source of truth; `orphera db load` copies them into the tables of
  * `schemas/mariadb/003-bmc-ports.sql`.
  *
  * Pure: parsing, the rules, the changes `orphera bmc-port` makes, the rows for
  * the database and the comparisons. `BmcPortTool` does the reading, writing
  * and running.
  */
object BmcPorts:

  val DirName: String = "bmc-ports"
  val DefaultFirst: Int = 6230
  val DefaultLast: Int = 6999

  final case class Entry(port: Int, node: String)

  final case class Table(
      hypervisor: String,
      first: Int,
      last: Int,
      entries: List[Entry]
  ):
    def sorted: Table = copy(entries = entries.sortBy(_.port))
    def portOf(node: String): Option[Int] =
      entries.find(_.node == node).map(_.port)

  /** A problem found in the tables, and the hypervisor whose table it is in. */
  final case class Problem(hypervisor: String, message: String)

  private val NamePattern = "^[A-Za-z0-9][A-Za-z0-9._-]{0,62}$".r

  def plainName(s: String): Boolean = NamePattern.matches(s)

  // ---- reading a file --------------------------------------------------------

  private def get(j: Json, key: String): Option[Json] =
    j.asObject.flatMap(_(key)).filterNot(_.isNull)

  private def int(j: Json): Option[Int] =
    j.asNumber.flatMap(_.toInt)

  /** The table in a parsed file. `where` names the file in a message. */
  def fromJson(where: String, doc: Json): Either[String, Table] =
    for
      hv <- get(doc, "hypervisor")
        .flatMap(_.asString)
        .filter(plainName)
        .toRight(s"$where: hypervisor is missing or not a plain name")
      range <- get(doc, "range")
        .flatMap(_.asArray)
        .map(_.toList.flatMap(int))
        .collect { case List(a, b) => (a, b) }
        .toRight(s"$where: range must be [first, last], two whole numbers")
      items <- get(doc, "ports")
        .flatMap(_.asArray)
        .map(_.toList)
        .toRight(s"$where: ports is missing or not a list")
      entries <- items.zipWithIndex.foldRight(
        Right(Nil): Either[String, List[Entry]]
      ) { case ((item, i), acc) =>
        for
          port <- get(item, "port")
            .flatMap(int)
            .toRight(s"$where: ports[$i]: port is not a whole number")
          node <- get(item, "node")
            .flatMap(_.asString)
            .filter(plainName)
            .toRight(s"$where: ports[$i]: node is missing or not a plain name")
          rest <- acc
        yield Entry(port, node) :: rest
      }
    yield Table(hv, range._1, range._2, entries)

  // ---- writing a file --------------------------------------------------------

  /** The text of a table's file, entries in port order. */
  def render(t: Table): String =
    val head =
      s"""# VirtualBMC (IPMI) ports on ${t.hypervisor}: one endpoint per VM (utils/vbmc-vm.sh), and the
         |# ipmi_port Ironic uses for that VM. Kept by `orphera bmc-port`; docs/IRONIC-DESIGN.md, section 5a.
         |# yaml-language-server: $$schema=../../schemas/bmc-ports.schema.json
         |hypervisor: ${t.hypervisor}
         |range: [${t.first}, ${t.last}]
         |""".stripMargin
    val sorted = t.sorted.entries
    if sorted.isEmpty then head + "ports: []\n"
    else
      head + "ports:\n" + sorted
        .map(e => s"  - port: ${e.port}\n    node: ${e.node}\n")
        .mkString

  // ---- the rules ---------------------------------------------------------------

  /** The rules within one table. */
  def tableProblems(t: Table): List[Problem] =
    def p(m: String) = Problem(t.hypervisor, m)
    val range =
      if t.first < 1024 || t.last > 65535 || t.first > t.last then
        List(
          p(
            s"range [${t.first}, ${t.last}] is not a range of ports from 1024 up"
          )
        )
      else Nil
    val outside = t.entries
      .filter(e => e.port < t.first || e.port > t.last)
      .map(e =>
        p(
          s"port ${e.port} (${e.node}) is outside the range [${t.first}, ${t.last}]"
        )
      )
    val ports = t.entries
      .groupBy(_.port)
      .toList
      .sortBy(_._1)
      .collect {
        case (port, es) if es.sizeIs > 1 =>
          p(
            s"port $port is used ${es.size} times: ${es.map(_.node).mkString(", ")}"
          )
      }
    val nodes = t.entries
      .groupBy(_.node)
      .toList
      .sortBy(_._1)
      .collect {
        case (node, es) if es.sizeIs > 1 =>
          p(s"$node has ${es.size} ports: ${es.map(_.port).mkString(", ")}")
      }
    range ++ outside ++ ports ++ nodes

  /** All the rules: each table on its own, and across the tables, the configs
    * and the inventory.
    *
    * @param tables
    *   the tables, each with the stem of its file
    * @param vmHypervisors
    *   each VM config's hostname and its hypervisor
    * @param inventory
    *   the inventory's node names, if the inventory could be read
    */
  def problems(
      tables: List[(String, Table)],
      vmHypervisors: Map[String, String],
      inventory: Option[Set[String]]
  ): List[Problem] =
    val own = tables.flatMap((_, t) => tableProblems(t))
    val misnamed = tables.collect {
      case (stem, t) if stem != t.hypervisor =>
        Problem(
          t.hypervisor,
          s"the file $stem.yaml is for hypervisor ${t.hypervisor}: it must be named ${t.hypervisor}.yaml"
        )
    }
    val twice = tables
      .groupBy(_._2.hypervisor)
      .toList
      .sortBy(_._1)
      .collect {
        case (hv, ts) if ts.sizeIs > 1 =>
          Problem(hv, s"${ts.size} tables are for hypervisor $hv")
      }
    val notInInventory = inventory.toList.flatMap(nodes =>
      tables.collect {
        case (_, t) if !nodes.contains(t.hypervisor) =>
          Problem(
            t.hypervisor,
            s"hypervisor ${t.hypervisor} is not in the inventory"
          )
      }
    )
    val placed = tables.flatMap((_, t) => t.entries.map(e => (e.node, t)))
    val elsewhere = placed
      .groupBy(_._1)
      .toList
      .sortBy(_._1)
      .collect {
        case (node, ts) if ts.map(_._2.hypervisor).distinct.sizeIs > 1 =>
          val hvs = ts.map(_._2.hypervisor).distinct.sorted
          hvs.map(hv =>
            Problem(hv, s"$node is in the tables of ${hvs.mkString(" and ")}")
          )
      }
      .flatten
    val configs = tables.flatMap { (_, t) =>
      t.entries.flatMap { e =>
        vmHypervisors.get(e.node) match
          case None =>
            List(
              Problem(
                t.hypervisor,
                s"${e.node} (port ${e.port}) has no VM config"
              )
            )
          case Some(hv) if hv != t.hypervisor =>
            List(
              Problem(
                t.hypervisor,
                s"${e.node} (port ${e.port}) is in the table of ${t.hypervisor}, but its config says hypervisor: $hv"
              )
            )
          case Some(_) => Nil
      }
    }
    own ++ misnamed ++ twice ++ notInInventory ++ elsewhere ++ configs

  // ---- the changes -------------------------------------------------------------

  /** The table with a port for `node`: the one it has, or the lowest free one.
    * The Boolean says whether the table changed.
    */
  def allocate(t: Table, node: String): Either[String, (Table, Int, Boolean)] =
    t.portOf(node) match
      case Some(port) => Right((t, port, false))
      case None       =>
        val used = t.entries.map(_.port).toSet
        (t.first to t.last).find(p => !used.contains(p)) match
          case None =>
            Left(
              s"no free port on ${t.hypervisor} in [${t.first}, ${t.last}]: widen the range in its file"
            )
          case Some(port) =>
            Right(
              (
                t.copy(entries = Entry(port, node) :: t.entries).sorted,
                port,
                true
              )
            )

  def release(t: Table, node: String): Table =
    t.copy(entries = t.entries.filterNot(_.node == node))

  /** The table that holds `node`, if any. */
  def holding(tables: List[Table], node: String): Option[Table] =
    tables.find(_.portOf(node).isDefined)

  def empty(hypervisor: String): Table =
    Table(hypervisor, DefaultFirst, DefaultLast, Nil)

  // ---- the endpoints VirtualBMC runs --------------------------------------------

  final case class Endpoint(domain: String, port: Int, status: String)

  /** What the script `BmcPortTool` runs on a hypervisor prints: a line
    * containing `VBMC|ok|<vbmc list -f json>` or `VBMC|error|<why>`, possibly
    * after a `[node] ` prefix. The endpoints, or why there are none.
    */
  def parseEndpoints(output: String): Either[String, List[Endpoint]] =
    val marker = "VBMC|"
    output.linesIterator
      .collectFirst {
        case line if line.contains(marker) =>
          line.substring(line.indexOf(marker) + marker.length)
      }
      .toRight(
        s"no answer from VirtualBMC: ${output.linesIterator.toList.takeRight(3).mkString(" | ")}"
      )
      .flatMap { rest =>
        if rest.startsWith("error|") then Left(rest.stripPrefix("error|"))
        else if !rest.startsWith("ok|") then Left(s"unexpected answer: $rest")
        else
          // JSON is YAML too, and the YAML parser is already a dependency.
          io.circe.yaml.parser
            .parse(rest.stripPrefix("ok|"))
            .left
            .map(e => s"vbmc list did not give JSON: ${e.getMessage}")
            .flatMap(j =>
              j.asArray
                .map(_.toList)
                .toRight("vbmc list did not give a list")
            )
            .flatMap(items =>
              items.foldRight(Right(Nil): Either[String, List[Endpoint]]) {
                (item, acc) =>
                  for
                    domain <- get(item, "Domain name")
                      .flatMap(_.asString)
                      .toRight(
                        s"an endpoint without a domain name: ${item.noSpaces}"
                      )
                    port <- get(item, "Port")
                      .flatMap(j =>
                        int(j).orElse(j.asString.flatMap(_.toIntOption))
                      )
                      .toRight(s"the endpoint of $domain has no port")
                    rest <- acc
                  yield Endpoint(
                    domain,
                    port,
                    get(item, "Status").flatMap(_.asString).getOrElse("unknown")
                  ) :: rest
              }
            )
      }

  /** The differences between a table and the endpoints on its hypervisor. */
  def differences(t: Table, endpoints: List[Endpoint]): List[String] =
    val hv = t.hypervisor
    val byDomain = endpoints.groupBy(_.domain)
    val fromTable = t.sorted.entries.flatMap { e =>
      byDomain.getOrElse(e.node, Nil) match
        case Nil =>
          List(
            s"$hv ${e.node}: port ${e.port} in the table, no endpoint on $hv"
          )
        case List(ep) if ep.port == e.port && ep.status == "running" => Nil
        case List(ep) if ep.port == e.port                           =>
          List(
            s"$hv ${e.node}: endpoint on port ${e.port} is ${ep.status}, not running (utils/vbmc-vm.sh start ${e.node})"
          )
        case eps =>
          List(
            s"$hv ${e.node}: endpoint on port ${eps.map(_.port).mkString(", ")}, the table says ${e.port}"
          )
    }
    val inTable = t.entries.map(_.node).toSet
    val fromEndpoints = endpoints
      .sortBy(_.port)
      .filterNot(ep => inTable.contains(ep.domain))
      .map(ep =>
        s"$hv ${ep.domain}: endpoint on port ${ep.port}, not in the table"
      )
    fromTable ++ fromEndpoints

  /** A table made from the endpoints on a hypervisor: the ones whose VM config
    * names this hypervisor; the others are left out, with the reason. The range
    * is `base`, widened to take in every port imported.
    */
  def imported(
      hypervisor: String,
      endpoints: List[Endpoint],
      vmHypervisors: Map[String, String],
      base: (Int, Int) = (DefaultFirst, DefaultLast)
  ): (Table, List[String]) =
    val (keep, skip) =
      endpoints.partition(ep =>
        vmHypervisors.get(ep.domain).contains(hypervisor)
      )
    val reasons = skip.sortBy(_.port).map { ep =>
      vmHypervisors.get(ep.domain) match
        case None =>
          s"${ep.domain} (port ${ep.port}): no VM config; remove the endpoint with utils/vbmc-vm.sh remove on $hypervisor"
        case Some(other) =>
          s"${ep.domain} (port ${ep.port}): its config says hypervisor: $other"
    }
    val ports = keep.map(_.port)
    val first = ports.foldLeft(base._1)((a, b) => math.min(a, b))
    val last = ports.foldLeft(base._2)((a, b) => math.max(a, b))
    (
      Table(
        hypervisor,
        first,
        last,
        keep.map(ep => Entry(ep.port, ep.domain))
      ).sorted,
      reasons
    )

  // ---- the database ------------------------------------------------------------

  /** The tables and their columns, as `orphera db export` reads them. */
  val DbTables: List[(String, List[String])] = List(
    "bmc_port_range" -> List("hypervisor", "first_port", "last_port"),
    "bmc_port" -> List("hypervisor", "port", "node")
  )

  def inserts(tables: List[Table]): List[DbLoad.Insert] =
    val sorted = tables.sortBy(_.hypervisor)
    sorted.map(t =>
      DbLoad.Insert(
        "bmc_port_range",
        List(
          "hypervisor" -> DbLoad.Text(t.hypervisor),
          "first_port" -> DbLoad.Num(t.first.toLong),
          "last_port" -> DbLoad.Num(t.last.toLong)
        )
      )
    ) ++ sorted.flatMap(t =>
      t.sorted.entries.map(e =>
        DbLoad.Insert(
          "bmc_port",
          List(
            "hypervisor" -> DbLoad.Text(t.hypervisor),
            "port" -> DbLoad.Num(e.port.toLong),
            "node" -> DbLoad.Text(e.node)
          )
        )
      )
    )

  private def rowText(row: Json, key: String): Option[String] =
    get(row, key).flatMap(j => j.asString.orElse(j.asNumber.map(_.toString)))

  private def rowInt(row: Json, key: String): Option[Int] =
    get(row, key).flatMap(j => int(j).orElse(j.asString.flatMap(_.toIntOption)))

  /** The tables the rows hold. */
  def fromRows(rows: DbDocuments.Rows): Either[String, List[Table]] =
    val ranges = rows.getOrElse("bmc_port_range", Nil)
    val ports = rows.getOrElse("bmc_port", Nil)
    val entries = ports.foldRight(
      Right(Nil): Either[String, List[(String, Entry)]]
    )((row, acc) =>
      for
        hv <- rowText(row, "hypervisor").toRight(
          s"bmc_port row ${row.noSpaces}: no hypervisor"
        )
        port <- rowInt(row, "port").toRight(
          s"bmc_port row ${row.noSpaces}: no port"
        )
        node <- rowText(row, "node").toRight(
          s"bmc_port row ${row.noSpaces}: no node"
        )
        rest <- acc
      yield (hv, Entry(port, node)) :: rest
    )
    for
      es <- entries
      tables <- ranges.foldRight(Right(Nil): Either[String, List[Table]])(
        (row, acc) =>
          for
            hv <- rowText(row, "hypervisor").toRight(
              s"bmc_port_range row ${row.noSpaces}: no hypervisor"
            )
            first <- rowInt(row, "first_port").toRight(
              s"bmc_port_range row ${row.noSpaces}: no first_port"
            )
            last <- rowInt(row, "last_port").toRight(
              s"bmc_port_range row ${row.noSpaces}: no last_port"
            )
            rest <- acc
          yield Table(
            hv,
            first,
            last,
            es.collect { case (h, e) if h == hv => e }
          ).sorted :: rest
      )
      known = tables.map(_.hypervisor).toSet
      _ <- orphanCheck(es, known)
    yield tables.sortBy(_.hypervisor)

  private def orphanCheck(
      es: List[(String, Entry)],
      known: Set[String]
  ): Either[String, Unit] =
    es.find((hv, _) => !known.contains(hv)) match
      case Some((hv, e)) =>
        Left(s"bmc_port ${e.node}: hypervisor $hv has no bmc_port_range row")
      case None => Right(())

  /** One line per difference between the tables in the files and in the
    * database.
    */
  def compare(files: List[Table], db: List[Table]): List[String] =
    val f = files.map(t => t.hypervisor -> t.sorted).toMap
    val d = db.map(t => t.hypervisor -> t.sorted).toMap
    (f.keySet ++ d.keySet).toList.sorted.flatMap { hv =>
      val label = s"bmc-ports $hv"
      (f.get(hv), d.get(hv)) match
        case (Some(a), Some(b)) =>
          val range =
            if (a.first, a.last) == (b.first, b.last) then Nil
            else
              List(
                s"$label.range: file [${a.first}, ${a.last}] != database [${b.first}, ${b.last}]"
              )
          val ports =
            (a.entries.map(_.port) ++ b.entries.map(_.port)).distinct.sorted
          range ++ ports.flatMap { p =>
            val an = a.entries.find(_.port == p).map(_.node)
            val bn = b.entries.find(_.port == p).map(_.node)
            if an == bn then Nil
            else
              List(
                s"$label port $p: file ${an.getOrElse("(none)")} != database ${bn.getOrElse("(none)")}"
              )
          }
        case (Some(_), None) => List(s"$label: only in the files")
        case (None, Some(_)) => List(s"$label: only in the database")
        case (None, None)    => Nil
    }

  // ---- the VM configs ------------------------------------------------------------

  /** A VM config's hostname and hypervisor, from its parsed file; None for a
    * config of another kind.
    */
  def vmOf(doc: Json): Option[(String, String)] =
    for
      params <- get(doc, "params")
      if get(params, "is_hypervisor").isEmpty
      hv <- get(params, "hypervisor").flatMap(_.asString)
      host <- get(params, "hostname").flatMap(_.asString)
    yield host -> hv
