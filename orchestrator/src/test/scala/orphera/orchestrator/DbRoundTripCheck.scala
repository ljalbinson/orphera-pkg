// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

import io.circe.Json
import io.circe.yaml.parser

/** Checks that `orphera db load` and `orphera db export` are each other's
  * inverse, without a MariaDB server: the files become `INSERT` statements
  * (`DbLoad`), the statements become the rows a `SELECT` would return, the rows
  * become documents (`DbDocuments`) and files again (`DbExport`), and what
  * comes out must equal what went in. It tests the data going in and out, not
  * the server's own rules (keys, checks, TLS). Run from the repository root
  * with
  * `sbt "orchestrator/Test/runMain orphera.orchestrator.DbRoundTripCheck"`.
  */
object DbRoundTripCheck:
  private var failures = 0
  private var passes = 0

  private def check(name: String, ok: Boolean, detail: => String = ""): Unit =
    if ok then passes += 1
    else
      failures += 1
      println(s"FAIL: $name $detail")

  private def yaml(text: String): Json =
    parser.parse(text).fold(e => sys.error(e.getMessage), identity)

  private def readFile(p: String): String =
    Files.readString(Paths.get(p), UTF_8)

  /** The columns of each table, from the CREATE TABLE statements of
    * 001-tables.sql: the lines at two spaces' indent that start with a column
    * name.
    */
  private def tableColumns(): Map[String, List[String]] =
    val text = readFile("schemas/mariadb/001-tables.sql")
    val table =
      "(?s)CREATE TABLE (?:IF NOT EXISTS )?(\\w+) \\((.*?)\\n\\) ENGINE".r
    val skip = Set("PRIMARY", "UNIQUE", "KEY", "CONSTRAINT", "CHECK")
    table
      .findAllMatchIn(text)
      .map { m =>
        val columns = m.group(2).split("\n", -1).toList.flatMap { line =>
          val first = line.trim.split("\\s+").headOption.getOrElse("")
          if !line.startsWith("    ") && first.matches("[a-z_0-9]+") && !skip
              .contains(first.toUpperCase)
          then List(first)
          else Nil
        }
        m.group(1) -> columns
      }
      .toMap

  /** The statements for an inventory and configs (file name -> text). */
  private def statements(
      inventory: String,
      configs: List[(String, String)]
  ): List[DbLoad.Insert] =
    DbLoad.inventory(yaml(inventory)) ++ configs.flatMap { (stem, text) =>
      val params =
        yaml(text).hcursor.downField("params").focus.getOrElse(Json.Null)
      DbLoad.config(stem, params) match
        case Right(inserts) => inserts
        case Left(why)      => sys.error(why)
    }

  /** Loads, reads back, and checks everything that should hold. */
  private def roundTrip(
      label: String,
      inventory: String,
      configs: List[(String, String)]
  ): Option[DbDocuments.Rows] =
    val inserts = statements(inventory, configs)
    val rows = DbLoad.rows(inserts)
    check(s"$label: rows were loaded", inserts.nonEmpty)
    val fileConfigs = configs.map((stem, text) => stem -> yaml(text))
    val differences = DbExport.compare(rows, yaml(inventory), fileConfigs)
    check(
      s"$label: the database equals the files",
      differences == Right(Nil),
      differences.toString
    )

    // export, then the exported files must validate and equal the database too
    DbExport.configs(rows) match
      case Left(why) =>
        check(s"$label: the rows make configs", ok = false, why)
        None
      case Right(exported) =>
        val dir = Files.createTempDirectory("dbroundtrip")
        val cfg = Files.createDirectory(dir.resolve("config"))
        Files.writeString(
          dir.resolve("inventory.yaml"),
          DbExport.yamlText(DbDocuments.inventory(rows)),
          UTF_8
        )
        exported.foreach((stem, doc) =>
          Files.writeString(
            cfg.resolve(s"$stem.yaml"),
            DbExport.yamlText(doc),
            UTF_8
          )
        )
        val outcome = ValidateSchemas.check(
          "schemas",
          dir.resolve("inventory.yaml").toString,
          cfg.toString,
          Nil
        )
        check(
          s"$label: the exported files pass the schemas and rules",
          outcome.exists(o => o.errors == 0),
          outcome.map(_.lines).toString
        )
        val exportedFiles = exported.map((stem, _) =>
          stem -> yaml(readFile(cfg.resolve(s"$stem.yaml").toString))
        )
        val again = DbExport.compare(
          rows,
          yaml(readFile(dir.resolve("inventory.yaml").toString)),
          exportedFiles
        )
        check(
          s"$label: the exported files equal the database",
          again == Right(Nil),
          again.toString
        )
        Some(rows)

  private def mutate(rows: DbDocuments.Rows, table: String)(
      change: List[Json] => List[Json]
  ): DbDocuments.Rows =
    rows.updated(table, change(rows.getOrElse(table, Nil)))

  private def column(row: Json, key: String): String =
    row.hcursor
      .downField(key)
      .focus
      .flatMap(j => j.asString.orElse(j.asNumber.map(_.toString)))
      .getOrElse("")

  private def set(row: Json, key: String, value: Json): Json =
    row.mapObject(_.add(key, value))

  private val fixtureInventory =
    """nodes:
      |  - name: hv1
      |    host: hv1.example.com
      |    never-reboot: true
      |    vars:
      |      cluster_ip: "10.0.0.1"
      |  - name: hv2
      |    host: hv2.example.com
      |    port: 50052
      |  - name: vm1
      |    host: vm1.example.com
      |    vars:
      |      role: mon
      |      cluster_ip: "10.0.0.11"
      |groups:
      |  - name: hypervisors
      |    members: [hv2, hv1]
      |    never-reboot: true
      |    vars:
      |      tier: "1"
      |  - name: vms
      |    members: [vm1]
      |""".stripMargin

  private val fixtureVm =
    """params:
      |  hypervisor: hv1
      |  hostname: vm1
      |  domainname: example.com
      |  os: noble-server-cloudimg-amd64.img
      |  disk: '20'
      |  memory: '4096'
      |  cpu: '2'
      |  host_type: host-passthrough
      |  dns1: '10.0.0.53'
      |  dns2: '10.0.0.54'
      |  nic0:
      |    nic: enp1s0
      |    ipaddress: '10.0.0.11'
      |    gateway: '10.0.0.1'
      |    bridge: br0
      |    netmask: '255.255.255.0'
      |    mtu: 9000
      |    table: 1
      |    priority: 101
      |  nics:
      |    - nic: enp2s0
      |      bridge: br1
      |      ipaddress: '10.1.0.11'
      |      netmask: '255.255.255.0'
      |      gateway: '10.1.0.1'
      |      mtu: 1400
      |      table: 2
      |      priority: 7
      |    - bridge: br2
      |  disks:
      |    - 30
      |    - disk: 40
      |  pre_basic_packages: [qemu-guest-agent, openvswitch-switch]
      |  basic_packages: [htop, tree]
      |  x-note: from the fixture
      |""".stripMargin

  private val fixtureDns =
    """params:
      |  nodes: [vm1]
      |  dns_servers: ['10.0.0.53', '10.0.0.54']
      |  search_domains: [example.com]
      |""".stripMargin

  def main(args: Array[String]): Unit =
    // 1. the readers' column lists are the real tables'
    val real = tableColumns()
    val known = (DbDocuments.InventoryTables ++ DbDocuments.ConfigTables).toMap
    check(
      "every table in 001-tables.sql is read (and the reverse)",
      real.keySet - "orphera_schema" == known.keySet,
      s"${real.keySet.toList.sorted} vs ${known.keySet.toList.sorted}"
    )
    known.foreach { (table, columns) =>
      val stored = real
        .getOrElse(table, Nil)
        .filterNot(c => c == "updated_at" || c == "cluster_ip_unique")
      check(
        s"the readers take exactly the columns of $table",
        stored == columns,
        s"$stored vs $columns"
      )
    }

    // 2. the real inventory and configs
    val paths = ValidateSchemas.listConfigFiles("config").getOrElse(Nil)
    val configs = paths.map(p => ValidateSchemas.stem(p) -> readFile(p))
    val db = roundTrip("real", readFile("inventory.yaml"), configs)
    check("the repository has configs to load", configs.sizeIs > 5)
    val inserted = statements(readFile("inventory.yaml"), configs)
    check(
      "every column a statement writes is a column of its table",
      inserted.forall(i =>
        i.columns.forall(c => real.getOrElse(i.table, Nil).contains(c._1))
      )
    )

    // 3. a fixture that uses what the real files do not
    val fixture = roundTrip(
      "fixture",
      fixtureInventory,
      List("vm1" -> fixtureVm, "dns" -> fixtureDns)
    )

    // 4. differences are found
    db.foreach { rows =>
      val inv = yaml(readFile("inventory.yaml"))
      val files = configs.map((stem, text) => stem -> yaml(text))
      def reported(
          label: String,
          changed: DbDocuments.Rows,
          expect: String
      ): Unit =
        val lines = DbExport.compare(changed, inv, files)
        check(
          s"$label is reported",
          lines.exists(l => l.nonEmpty && l.exists(_.contains(expect))),
          lines.toString
        )
      reported(
        "a changed host",
        mutate(rows, "node")(
          _.map(r =>
            if column(r, "name") == "tst3" then
              set(r, "host", Json.fromString("elsewhere.example.com"))
            else r
          )
        ),
        "tst3"
      )
      reported(
        "a removed node variable",
        mutate(rows, "node_var")(
          _.filterNot(r =>
            column(r, "node_name") == "tst4" && column(
              r,
              "name"
            ) == "cluster_ip"
          )
        ),
        "tst4"
      )
      reported(
        "a changed disk size",
        mutate(rows, "vm_disk")(
          _.map(r =>
            if column(r, "hostname") == "tst0" && column(r, "ordinal") == "0"
            then set(r, "size_gb", Json.fromInt(1))
            else r
          )
        ),
        "tst0"
      )
      reported(
        "a lost never-reboot",
        mutate(rows, "node")(
          _.map(r =>
            if column(r, "name") == "gs1" then
              set(r, "never_reboot", Json.False)
            else r
          )
        ),
        "gs1"
      )
      reported(
        "a removed package",
        mutate(rows, "vm_package")(
          _.filterNot(r =>
            column(r, "hostname") == "tst1" && column(
              r,
              "package_name"
            ) == "htop"
          )
        ),
        "tst1"
      )
    }

    // 5. what the database cannot hold: the loader refuses a non-empty pdisks, and a pdisks entry is reported
    fixture.foreach { rows =>
      val withPdisks = fixtureVm + "  pdisks:\n    - /dev/sdx\n"
      val params =
        yaml(withPdisks).hcursor.downField("params").focus.getOrElse(Json.Null)
      check(
        "the loader refuses a non-empty pdisks",
        DbLoad.config("vm1", params).left.exists(_.contains("pdisks"))
      )
      val lines = DbExport.compare(
        rows,
        yaml(fixtureInventory),
        List("vm1" -> yaml(withPdisks), "dns" -> yaml(fixtureDns))
      )
      check(
        "a pdisks entry the database cannot hold is reported",
        lines.exists(_.exists(_.contains("pdisks"))),
        lines.toString
      )
    }

    // 6. the SQL text
    check(
      "a string literal doubles quotes and backslashes",
      DbLoad.literal(DbLoad.Text("it's a\\b")) == "'it''s a\\\\b'" &&
        DbLoad.literal(DbLoad.SqlNull) == "NULL" && DbLoad.literal(
          DbLoad.Bool(true)
        ) == "TRUE" &&
        DbLoad.literal(DbLoad.Num(50051)) == "50051"
    )
    val script = DbLoad.script(
      statements(
        fixtureInventory,
        List("vm1" -> fixtureVm, "dns" -> fixtureDns)
      ),
      replace = true
    )
    val lines = script.split("\n", -1).toList
    check(
      "the script is one transaction that deletes children first",
      lines.contains("START TRANSACTION;") && lines
        .filter(_.nonEmpty)
        .lastOption
        .contains(
          "COMMIT;"
        ) &&
        lines.indexOf("DELETE FROM vm_package;") < lines.indexOf(
          "DELETE FROM node;"
        ) &&
        lines.indexOf("DELETE FROM node;") < lines.indexWhere(
          _.startsWith("INSERT INTO node ")
        )
    )
    check(
      "without --replace nothing is deleted",
      !DbLoad.script(Nil, replace = false).contains("DELETE")
    )
    val dnsParams =
      yaml("params:\n  nodes: [a]\n  dns_servers: ['\u00e9']\n").hcursor
        .downField("params")
        .focus
        .getOrElse(Json.Null)
    val dnsInsert =
      DbLoad.config("dns", dnsParams).getOrElse(Nil).headOption.map(DbLoad.sql)
    check(
      "a JSON column holds only ASCII",
      dnsInsert.exists(t => t.contains("\\u00e9") && !t.contains("\u00e9")),
      dnsInsert.toString
    )
    check(
      "the exported YAML reads back as the same document",
      db.forall { rows =>
        val doc = DbDocuments.inventory(rows)
        yaml(DbExport.yamlText(doc)) == doc
      }
    )

    if failures > 0 then
      println(s"DbRoundTripCheck: $failures FAILED, $passes passed")
      sys.exit(1)
    else println(s"DbRoundTripCheck: all $passes checks passed")
