// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import io.circe.Json
import io.circe.yaml.parser

/** Checks for the VirtualBMC port tables (BmcPorts): reading and writing a
  * file, the rules, allocate and release, what VirtualBMC answers, import, the
  * rows for the database and back, and validate-schemas on a config directory
  * with tables. No lab and no database. Run from the repository root with
  * `sbt "orchestrator/Test/runMain orphera.orchestrator.BmcPortsCheck"`.
  *
  * The broken tables below are made on purpose; that they are refused is what
  * is checked, so their messages are captured, not printed.
  */
object BmcPortsCheck:
  private var failures = 0
  private var passes = 0
  private val verbose = sys.env.contains("CHECK_VERBOSE")

  private def check(name: String, ok: Boolean, detail: => String = ""): Unit =
    if ok then
      passes += 1
      if verbose then println(s"PASS: $name")
    else
      failures += 1
      println(s"FAIL: $name $detail")

  private def yaml(text: String): Json =
    parser.parse(text).fold(e => sys.error(e.getMessage), identity)

  import BmcPorts.{Entry, Table}

  private val gs9 = Table(
    "gs9",
    6230,
    6999,
    List(Entry(6261, "iro-a"), Entry(6230, "tst30"))
  )
  private val vms = Map("tst30" -> "gs9", "iro-a" -> "gs9", "tst17" -> "gs2")
  private val inventory = Some(Set("gs9", "gs2", "tst30"))

  private def messages(ps: List[BmcPorts.Problem]): String =
    ps.map(p => s"${p.hypervisor}: ${p.message}").mkString("; ")

  private def files(): Unit =
    val text = BmcPorts.render(gs9)
    check(
      "a table is written in port order",
      text.indexOf("6230") < text.indexOf("6261"),
      text
    )
    check(
      "a written table reads back the same",
      BmcPorts.fromJson("gs9.yaml", yaml(text)) == Right(gs9.sorted),
      text
    )
    check(
      "an empty table is written as ports: []",
      BmcPorts.render(BmcPorts.empty("gs3")).contains("ports: []") &&
        BmcPorts
          .fromJson("gs3.yaml", yaml(BmcPorts.render(BmcPorts.empty("gs3"))))
          .map(_.entries) == Right(Nil)
    )
    check(
      "a port that is not a number is refused",
      BmcPorts
        .fromJson(
          "x.yaml",
          yaml(
            "hypervisor: gs9\nrange: [6230, 6999]\nports:\n  - port: six\n    node: tst30\n"
          )
        )
        .left
        .exists(_.contains("ports[0]"))
    )
    check(
      "a range that is not two numbers is refused",
      BmcPorts
        .fromJson("x.yaml", yaml("hypervisor: gs9\nrange: [6230]\nports: []\n"))
        .isLeft
    )
    check(
      "a node that is not a plain name is refused",
      BmcPorts
        .fromJson(
          "x.yaml",
          yaml(
            "hypervisor: gs9\nrange: [6230, 6999]\nports:\n  - port: 6230\n    node: 'a b'\n"
          )
        )
        .isLeft
    )

  private def rules(): Unit =
    check(
      "a good table has no problems",
      BmcPorts.problems(List("gs9" -> gs9), vms, inventory).isEmpty,
      messages(BmcPorts.problems(List("gs9" -> gs9), vms, inventory))
    )
    val dup = gs9.copy(entries = Entry(6230, "iro-a") :: gs9.entries)
    check(
      "a port used twice is refused",
      messages(BmcPorts.tableProblems(dup))
        .contains("port 6230 is used 2 times")
    )
    check(
      "a VM with two ports is refused",
      messages(BmcPorts.tableProblems(dup)).contains("iro-a has 2 ports")
    )
    check(
      "a port outside the range is refused",
      messages(
        BmcPorts.tableProblems(gs9.copy(entries = List(Entry(7000, "tst30"))))
      ).contains("outside the range")
    )
    check(
      "a reversed range is refused",
      BmcPorts.tableProblems(gs9.copy(first = 7000, last = 6000)).nonEmpty
    )
    check(
      "a range below 1024 is refused",
      BmcPorts
        .tableProblems(gs9.copy(first = 623, last = 700, entries = Nil))
        .nonEmpty
    )
    check(
      "a file named for another hypervisor is refused",
      messages(BmcPorts.problems(List("gs2" -> gs9), vms, inventory))
        .contains("must be named gs9.yaml")
    )
    val gs2 = Table("gs2", 6230, 6999, List(Entry(6247, "tst30")))
    check(
      "a VM in two tables is refused",
      messages(
        BmcPorts.problems(List("gs9" -> gs9, "gs2" -> gs2), vms, inventory)
      )
        .contains("tst30 is in the tables of gs2 and gs9")
    )
    check(
      "a VM whose config names another hypervisor is refused",
      messages(BmcPorts.problems(List("gs2" -> gs2), vms, inventory))
        .contains("its config says hypervisor: gs9")
    )
    check(
      "a VM with no config is refused",
      messages(
        BmcPorts.problems(
          List("gs9" -> gs9.copy(entries = List(Entry(6230, "gone")))),
          vms,
          inventory
        )
      ).contains("gone (port 6230) has no VM config")
    )
    check(
      "a hypervisor not in the inventory is refused",
      messages(BmcPorts.problems(List("gs9" -> gs9), vms, Some(Set("gs2"))))
        .contains("not in the inventory")
    )
    check(
      "without an inventory, that rule is not applied",
      BmcPorts.problems(List("gs9" -> gs9), vms, None).isEmpty
    )

  private def changes(): Unit =
    check(
      "allocate gives the lowest free port",
      BmcPorts.allocate(gs9, "tst17").map((_, p, c) => (p, c)) == Right(
        (6231, true)
      )
    )
    check(
      "allocate keeps a VM's port and changes nothing",
      BmcPorts.allocate(gs9, "iro-a").map((t, p, c) => (t == gs9, p, c)) ==
        Right((true, 6261, false))
    )
    check(
      "allocate refuses when the range is full",
      BmcPorts
        .allocate(Table("gs9", 6230, 6230, List(Entry(6230, "tst30"))), "iro-a")
        .left
        .exists(_.contains("no free port"))
    )
    check(
      "release takes the VM out",
      BmcPorts.release(gs9, "tst30").entries == List(Entry(6261, "iro-a"))
    )
    check(
      "release of a VM that is not there changes nothing",
      BmcPorts.release(gs9, "nobody") == gs9
    )
    check(
      "holding finds the table of a VM",
      BmcPorts.holding(List(gs9), "iro-a").map(_.hypervisor).contains("gs9") &&
        BmcPorts.holding(List(gs9), "nobody").isEmpty
    )

  private def endpoints(): Unit =
    val answer =
      """Running on gs9
        |[gs9] VBMC|ok|[{"Domain name": "tst30", "Status": "running", "Address": "0.0.0.0", "Port": 6230}, {"Domain name": "iro-a", "Status": "down", "Address": "0.0.0.0", "Port": 6262}, {"Domain name": "old", "Status": "running", "Address": "0.0.0.0", "Port": 6240}]
        |""".stripMargin
    val eps = BmcPorts.parseEndpoints(answer)
    check(
      "the endpoints are read from the VBMC| line",
      eps.map(_.map(e => (e.domain, e.port, e.status))) == Right(
        List(
          ("tst30", 6230, "running"),
          ("iro-a", 6262, "down"),
          ("old", 6240, "running")
        )
      ),
      eps.toString
    )
    check(
      "no endpoints is an empty list",
      BmcPorts.parseEndpoints("[gs9] VBMC|ok|[]") == Right(Nil)
    )
    check(
      "an error from the hypervisor is reported",
      BmcPorts
        .parseEndpoints("[gs9] VBMC|error|VirtualBMC is not installed here")
        .left
        .exists(_.contains("not installed"))
    )
    check(
      "no answer at all is reported",
      BmcPorts.parseEndpoints("Error: no agent answered on gs9").isLeft
    )
    val diffs = eps.map(BmcPorts.differences(gs9, _)).getOrElse(Nil)
    check(
      "a port that differs is reported",
      diffs.exists(
        _.contains("iro-a: endpoint on port 6262, the table says 6261")
      ),
      diffs.mkString("; ")
    )
    check(
      "an endpoint not in the table is reported",
      diffs.exists(_.contains("old: endpoint on port 6240, not in the table"))
    )
    check(
      "a matching running endpoint is not reported",
      !diffs.exists(_.contains("tst30"))
    )
    check(
      "an entry with no endpoint is reported",
      BmcPorts
        .differences(gs9, Nil)
        .exists(_.contains("tst30: port 6230 in the table, no endpoint"))
    )
    check(
      "a stopped endpoint on the right port is reported",
      BmcPorts
        .differences(
          gs9,
          List(
            BmcPorts.Endpoint("tst30", 6230, "down"),
            BmcPorts.Endpoint("iro-a", 6261, "running")
          )
        )
        .exists(_.contains("is down, not running"))
    )
    val (imported, skipped) = BmcPorts.imported(
      "gs9",
      List(
        BmcPorts.Endpoint("tst30", 6230, "running"),
        BmcPorts.Endpoint("iro-a", 7100, "running"),
        BmcPorts.Endpoint("tst17", 6247, "running"),
        BmcPorts.Endpoint("old", 6240, "running")
      ),
      vms
    )
    check(
      "import keeps the ports of the VMs on that hypervisor",
      imported.entries == List(Entry(6230, "tst30"), Entry(7100, "iro-a")),
      imported.toString
    )
    check(
      "import widens the range to take in every port",
      imported.first == 6230 && imported.last == 7100
    )
    check(
      "import leaves out, with the reason, a VM on another hypervisor and one with no config",
      skipped.sizeIs == 2 && skipped.exists(_.contains("tst17")) && skipped
        .exists(_.contains("old"))
    )

  private def database(): Unit =
    val gs3 = BmcPorts.empty("gs3")
    val inserts = BmcPorts.inserts(List(gs9, gs3))
    val rows = DbLoad.rows(inserts)
    check(
      "the tables come back from their rows",
      BmcPorts.fromRows(rows) == Right(List(gs3, gs9.sorted)),
      BmcPorts.fromRows(rows).toString
    )
    check(
      "the ranges are inserted before the ports",
      inserts
        .map(_.table)
        .dropWhile(_ == "bmc_port_range")
        .forall(_ == "bmc_port")
    )
    check(
      "no difference when the files and the database agree",
      BmcPorts.compare(List(gs9, gs3), List(gs3, gs9)).isEmpty
    )
    val lines = BmcPorts.compare(
      List(gs9),
      List(gs9.copy(last = 6500, entries = List(Entry(6230, "tst31"))), gs3)
    )
    check(
      "the differences are reported",
      lines.exists(_.contains("bmc-ports gs9.range")) &&
        lines.exists(_.contains("port 6230: file tst30 != database tst31")) &&
        lines.exists(_.contains("port 6261: file iro-a != database (none)")) &&
        lines.exists(_.contains("bmc-ports gs3: only in the database")),
      lines.mkString("; ")
    )
    check(
      "a port row with no range row is refused",
      BmcPorts
        .fromRows(
          DbLoad.rows(BmcPorts.inserts(List(gs9)).filter(_.table == "bmc_port"))
        )
        .isLeft
    )
    check(
      "db load --replace deletes the port tables before the VM configs",
      DbLoad.DeleteOrder.indexOf("bmc_port") >= 0 &&
        DbLoad.DeleteOrder.indexOf("bmc_port") < DbLoad.DeleteOrder.indexOf(
          "bmc_port_range"
        ) &&
        DbLoad.DeleteOrder.indexOf("bmc_port_range") < DbLoad.DeleteOrder
          .indexOf("vm_config")
    )
    // The columns the reader takes are those of 003-bmc-ports.sql.
    val sql =
      Files.readString(Paths.get("schemas/mariadb/003-bmc-ports.sql"), UTF_8)
    val table = "(?s)CREATE TABLE IF NOT EXISTS (\\w+) \\((.*?)\\n\\) ENGINE".r
    val skip = Set("PRIMARY", "UNIQUE", "KEY", "CONSTRAINT", "CHECK")
    val real = table
      .findAllMatchIn(sql)
      .map(m =>
        m.group(1) -> m.group(2).split("\n", -1).toList.flatMap { line =>
          val first = line.trim.split("\\s+").headOption.getOrElse("")
          if !line.startsWith("    ") && first.matches("[a-z_0-9]+") &&
            !skip.contains(first.toUpperCase) && first != "updated_at"
          then List(first)
          else Nil
        }
      )
      .toMap
    check(
      "the readers take exactly the columns of 003-bmc-ports.sql",
      real == BmcPorts.DbTables.toMap,
      s"$real vs ${BmcPorts.DbTables}"
    )

  private def write(dir: Path, name: String, text: String): Unit =
    Files.createDirectories(dir)
    Files.writeString(dir.resolve(name), text, UTF_8)
    ()

  private def validation(): Unit =
    val root = Files.createTempDirectory("bmc-ports-check")
    val config = root.resolve("config")
    write(
      root,
      "inventory.yaml",
      """nodes:
        |  - name: gs9
        |    host: gs9.example.com
        |  - name: tst30
        |    host: tst30.example.com
        |""".stripMargin
    )
    write(
      config,
      "tst30.yaml",
      """params:
        |  hypervisor: gs9
        |  hostname: tst30
        |  domainname: example.com
        |  os: noble-server-cloudimg-amd64.img
        |  disk: '32'
        |  memory: '4096'
        |  cpu: '2'
        |  dns1: '192.168.1.70'
        |  dns2: '192.168.1.71'
        |  host_type: host-passthrough
        |  nic0:
        |    nic: enp1s0
        |    ipaddress: '10.10.1.30'
        |    gateway: '10.10.1.1'
        |    bridge: br-net101
        |    netmask: '255.255.255.0'
        |    table: 1
        |    priority: 101
        |    cidr: '10.10.1.0/24'
        |    mtu: 1500
        |  nics: []
        |  disks: []
        |  pdisks: []
        |""".stripMargin
    )
    val tables = config.resolve(BmcPorts.DirName)
    write(
      tables,
      "gs9.yaml",
      BmcPorts.render(Table("gs9", 6230, 6999, List(Entry(6230, "tst30"))))
    )
    def run() =
      ValidateSchemas.check(
        "schemas",
        root.resolve("inventory.yaml").toString,
        config.toString,
        Nil
      )
    val good = run()
    check(
      "validate-schemas passes a good table",
      good.exists(o => o.errors == 0),
      good.map(_.lines.mkString("; ")).toString
    )
    check(
      "validate-schemas counts the table as a file checked",
      good.exists(_.checked == 2)
    )
    write(
      tables,
      "gs9.yaml",
      BmcPorts.render(
        Table(
          "gs9",
          6230,
          6999,
          List(Entry(6230, "tst30"), Entry(6230, "tst31"))
        )
      )
    )
    val bad = run()
    check(
      "validate-schemas refuses a port used twice and a VM with no config",
      bad.exists(o =>
        o.errors >= 2 && o.lines.exists(
          _.contains("port 6230 is used 2 times")
        ) &&
          o.lines.exists(_.contains("tst31 (port 6230) has no VM config"))
      ),
      bad.map(_.lines.mkString("; ")).toString
    )
    write(
      tables,
      "gs9.yaml",
      "hypervisor: gs9\nrange: [6230, 6999]\nports:\n  - port: 80\n    node: tst30\n"
    )
    check(
      "validate-schemas checks a table against its schema",
      run().exists(o =>
        o.lines.exists(l => l.contains("gs9.yaml") && l.contains("error"))
      )
    )
    check(
      "validate-schemas of named files leaves the tables out",
      ValidateSchemas
        .check(
          "schemas",
          root.resolve("inventory.yaml").toString,
          config.toString,
          List(config.resolve("tst30.yaml").toString)
        )
        .exists(o => o.errors == 0 && o.checked == 1)
    )

  /** A VM built through Ironic: its config is read, its rules are checked by
    * validate-schemas, and it survives the database round trip.
    */
  private def ironicConfigs(): Unit =
    val root = Files.createTempDirectory("ironic-config-check")
    val config = root.resolve("config")
    write(
      root,
      "inventory.yaml",
      "nodes:\n  - name: gs9\n    host: gs9.example.com\n"
    )
    def vm(name: String, ip: Int, os: String, pxeMac: String): String =
      s"""params:
         |  provisioned: ironic
         |  boot_mode: uefi
         |  pxe:
         |    mac: '$pxeMac'
         |    bridge: br-net104
         |  root_device:
         |    size: 32
         |  hypervisor: gs9
         |  hostname: $name
         |  domainname: example.com
         |  os: $os
         |  disk: '32'
         |  memory: '4096'
         |  cpu: '2'
         |  dns1: '192.168.1.70'
         |  dns2: '192.168.1.71'
         |  host_type: host-passthrough
         |  nic0:
         |    nic: enp2s0
         |    mac: '52:54:00:0a:01:${f"$ip%02x"}'
         |    ipaddress: '10.10.1.$ip'
         |    gateway: '10.10.1.1'
         |    bridge: br-net101
         |    netmask: '255.255.255.0'
         |    cidr: '10.10.1.0/24'
         |  nics: []
         |  disks: []
         |  pdisks: []
         |""".stripMargin
    write(config, "va.yaml", vm("va", 81, "rocky9", "52:54:00:0a:04:51"))
    val parsed = ConfigYaml.load(config.resolve("va.yaml").toString)
    check(
      "an Ironic VM's config is read",
      parsed.exists(p =>
        p.provisioned == "ironic" && p.bootMode.contains("uefi") &&
          p.pxe.contains(PxeNic("52:54:00:0a:04:51", "br-net104")) &&
          p.nic0.mac.contains("52:54:00:0a:01:51") && p.rootDeviceGb.contains(
            32
          )
      ),
      parsed.toString
    )
    check(
      "a config without provisioned: is native",
      ConfigYaml.load("config/iro0.yaml").exists(_.provisioned == "native")
    )
    def run() =
      ValidateSchemas.check(
        "schemas",
        root.resolve("inventory.yaml").toString,
        config.toString,
        Nil
      )
    val alone = run()
    check(
      "an Ironic VM with no VirtualBMC port is a warning, not an error",
      alone.exists(o =>
        o.errors == 0 && o.lines.exists(l =>
          l.contains("warning") && l.contains("orphera bmc-port allocate va")
        )
      ),
      alone.map(_.lines.mkString("; ")).toString
    )
    write(config, "vb.yaml", vm("vb", 82, "nosuch", "52:54:00:0a:04:51"))
    val bad = run()
    check(
      "an os that is not in the catalogue is refused",
      bad.exists(
        _.lines.exists(l =>
          l.contains("vb.yaml") && l.contains("os 'nosuch' is not a key")
        )
      ),
      bad.map(_.lines.mkString("; ")).toString
    )
    check(
      "a MAC used by two configs is refused",
      bad.exists(
        _.lines.exists(l =>
          l.contains("pxe mac 52:54:00:0a:04:51 is also used by")
        )
      ),
      bad.map(_.lines.mkString("; ")).toString
    )
    write(
      config,
      "vb.yaml",
      vm("vb", 82, "noble", "52:54:00:0a:04:52")
        .replace("  provisioned: ironic\n", "  provisioned: magic\n")
    )
    check(
      "provisioned: other than native or ironic is refused",
      run().exists(
        _.lines.exists(l => l.contains("vb.yaml") && l.contains("error"))
      )
    )
    // The database keeps the new keys.
    val doc = parser
      .parse(vm("va", 81, "rocky9", "52:54:00:0a:04:51"))
      .fold(e => sys.error(e.getMessage), identity)
    val params = doc.hcursor.downField("params").focus.getOrElse(Json.Null)
    val inserts = DbLoad
      .inventory(
        parser
          .parse("nodes:\n  - name: gs9\n    host: gs9\n")
          .fold(e => sys.error(e.getMessage), identity)
      ) ++
      DbLoad.config("va", params).fold(e => sys.error(e), identity)
    val back = DbDocuments.config(DbLoad.rows(inserts), "va")
    check(
      "the database keeps provisioned, boot_mode, pxe, root_device and nic0's mac",
      back.exists(d =>
        DbExport.compare(
          DbLoad.rows(inserts),
          parser
            .parse("nodes:\n  - name: gs9\n    host: gs9\n")
            .fold(e => sys.error(e.getMessage), identity),
          List("va" -> doc)
        ) == Right(Nil) &&
          d.hcursor
            .downField("params")
            .downField("nic0")
            .downField("mac")
            .as[String] == Right("52:54:00:0a:01:51") &&
          d.hcursor
            .downField("params")
            .downField("pxe")
            .downField("mac")
            .as[String] == Right("52:54:00:0a:04:51")
      ),
      back.toString
    )
    val changed = parser
      .parse(vm("va", 81, "noble", "52:54:00:0a:04:59"))
      .fold(e => sys.error(e.getMessage), identity)
    check(
      "a changed pxe MAC is a difference between the files and the database",
      DbExport
        .compare(
          DbLoad.rows(inserts),
          parser
            .parse("nodes:\n  - name: gs9\n    host: gs9\n")
            .fold(e => sys.error(e.getMessage), identity),
          List("va" -> changed)
        )
        .exists(_.exists(_.contains("pxe")))
    )
    macRule(config, vm, () => run())

  /** The MACs of an Ironic VM worked out from nic0's address when its config
    * has none (VmMacs), and checked for clashes like written ones.
    */
  private def macRule(
      config: Path,
      vm: (String, Int, String, String) => String,
      run: () => Either[String, ValidateSchemas.Outcome]
  ): Unit =
    check(
      "the rule: 52:54:00 and the last three octets of the address in hex",
      VmMacs.ofAddress("10.10.1.81").contains("52:54:00:0a:01:51") &&
        VmMacs.ofAddress("192.168.1.255").contains("52:54:00:a8:01:ff") &&
        VmMacs.pxeOf("10.10.1.81").contains("52:54:00:0a:04:51")
    )
    check(
      "no MAC from an address that is not IPv4",
      List("10.10.1.256", "10.10.1", "fe80::1", "10.10.1.x", "").forall(a =>
        VmMacs.ofAddress(a).isEmpty && VmMacs.pxeOf(a).isEmpty
      )
    )
    def noMacs(name: String, ip: Int): String =
      vm(name, ip, "rocky9", "unused")
        .replace("    mac: 'unused'\n", "")
        .replace(f"    mac: '52:54:00:0a:01:$ip%02x'\n", "")
    write(config, "vc.yaml", noMacs("vc", 83))
    val derived = ConfigYaml.load(config.resolve("vc.yaml").toString)
    check(
      "an Ironic VM with no mac: gets both MACs from nic0's address",
      derived.exists(p =>
        p.nic0.mac.contains("52:54:00:0a:01:53") &&
          p.pxe.contains(PxeNic("52:54:00:0a:04:53", "br-net104"))
      ),
      derived.toString
    )
    write(
      config,
      "vc.yaml",
      vm("vc", 83, "rocky9", "")
        .replace("    mac: '52:54:00:0a:01:53'\n", "    mac:\n")
    )
    val empty = ConfigYaml.load(config.resolve("vc.yaml").toString)
    check(
      "an empty mac: ('' or nothing) is worked out the same way",
      empty.exists(p =>
        p.nic0.mac.contains("52:54:00:0a:01:53") &&
          p.pxe.exists(_.mac == "52:54:00:0a:04:53")
      ),
      empty.toString
    )
    write(
      config,
      "vd.yaml",
      noMacs("vd", 84).replace("  provisioned: ironic\n", "")
    )
    val native = ConfigYaml.load(config.resolve("vd.yaml").toString)
    check(
      "a VM that is not built through Ironic gets no MAC: libvirt chooses",
      native.exists(_.nic0.mac.isEmpty),
      native.toString
    )
    write(
      config,
      "vd.yaml",
      noMacs("vd", 84).replace("'10.10.1.84'", "'fd00::84'")
    )
    check(
      "an Ironic VM with no mac: and an address that is not IPv4 is refused",
      ConfigYaml
        .load(config.resolve("vd.yaml").toString)
        .left
        .exists(_.contains("not an IPv4 address"))
    )
    Files.delete(config.resolve("vd.yaml"))
    // va (written MACs, pxe 52:54:00:0a:04:51) and ve (none, nic0 10.10.2.81):
    // ve's worked-out pxe MAC is va's.
    write(
      config,
      "ve.yaml",
      noMacs("ve", 85).replace("'10.10.1.85'", "'10.10.2.81'")
    )
    val clash = run()
    check(
      "a worked-out MAC that another config uses is refused",
      clash.exists(
        _.lines.exists(l =>
          l.contains("ve.yaml") &&
            l.contains("pxe mac 52:54:00:0a:04:51 is also used by")
        )
      ),
      clash.map(_.lines.mkString("; ")).toString
    )

  def main(args: Array[String]): Unit =
    files()
    rules()
    changes()
    endpoints()
    database()
    validation()
    ironicConfigs()
    if failures > 0 then
      println(s"$failures check(s) failed, $passes passed")
      sys.exit(1)
    else println(s"All $passes checks passed")
