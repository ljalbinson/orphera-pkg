// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

import io.circe.Json
import io.circe.yaml.parser as yamlParser

import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.{Try, Using}

/** `orphera validate-schemas`: checks the inventory and the config files
  * against their JSON schemas (`schemas/`), and then against the rules a schema
  * cannot state: names are unique, group members exist, a VM's hypervisor is in
  * the inventory, addresses agree. It reads files only and contacts no node.
  *
  * Which schema a config file is checked against follows from its content:
  * `params.is_hypervisor` makes it a hypervisor config, `params.hypervisor` a
  * VM config, `params.dns_servers` a DNS config. Anything else is reported and
  * skipped.
  */
object ValidateSchemas:

  val Usage: String =
    """Usage: orphera [-I <inventory>] [-c <config-dir>] validate-schemas [--schemas <dir>] [<config-file>...]
      |
      |Checks the inventory and the config files against their JSON schemas, and then against the
      |rules a schema cannot state: names are unique, group members exist, a VM's hypervisor is in
      |the inventory, addresses agree.
      |
      |  (no file)        the inventory and every file of the config directory
      |  <config-file>... just these config files (and the inventory)
      |  --schemas <dir>  where the schemas are (ORPHERA_SCHEMAS_DIR; default: schemas)
      |
      |The inventory is -I / ORPHERA_INVENTORY (default inventory.yaml) and the config directory is
      |-c / ORPHERA_CONFIG_DIR (default config). Only plain paths and file: locations are read.
      |Exit code: 0 no errors (warnings alone do not fail), 1 an error was found, 2 it could not run.""".stripMargin

  /** What a check found: the lines it printed, and the counts. */
  final case class Outcome(
      lines: List[String],
      errors: Int,
      warnings: Int,
      checked: Int
  )

  private final class Report:
    val lines = mutable.ListBuffer.empty[String]
    var errors = 0
    var warnings = 0
    def error(where: String, message: String): Unit =
      errors += 1
      lines += s"$where: error: $message"
    def warning(where: String, message: String): Unit =
      warnings += 1
      lines += s"$where: warning: $message"

  private final class Seen:
    val hostnames = mutable.Map.empty[String, String]
    val ips = mutable.Map.empty[String, String]
    val macs = mutable.Map.empty[String, String]
    // VMs built through Ironic that use their hypervisor's VirtualBMC (no bmc:)
    val ironicVms = mutable.Set.empty[String]

  def run(args: List[String]): Int =
    parseArgs(args) match
      case Left(problem) =>
        if problem.isEmpty then
          println(Usage)
          0
        else
          System.err.println(problem)
          System.err.println(Usage)
          2
      case Right((schemasOpt, files)) =>
        val schemas = schemasOpt
          .orElse(
            sys.env.get("ORPHERA_SCHEMAS_DIR").map(_.trim).filter(_.nonEmpty)
          )
          .getOrElse("schemas")
        check(schemas, Locations.inventory, Locations.configDir, files) match
          case Left(why) =>
            System.err.println(why)
            2
          case Right(outcome) =>
            outcome.lines.foreach(println)
            println(
              s"checked the inventory and ${outcome.checked} config file(s): " +
                s"${outcome.errors} error(s), ${outcome.warnings} warning(s)"
            )
            if outcome.errors > 0 then 1 else 0

  /** Left with an empty message for --help. */
  private def parseArgs(
      args: List[String]
  ): Either[String, (Option[String], List[String])] =
    def go(
        rest: List[String],
        schemas: Option[String],
        files: List[String]
    ): Either[String, (Option[String], List[String])] =
      rest match
        case Nil                        => Right((schemas, files.reverse))
        case ("-h" | "--help") :: _     => Left("")
        case "--schemas" :: dir :: tail => go(tail, Some(dir), files)
        case "--schemas" :: Nil         => Left("--schemas needs a directory")
        case option :: _ if option.startsWith("-") =>
          Left(s"unknown option: $option")
        case file :: tail => go(tail, schemas, file :: files)
    go(args, None, Nil)

  /** Checks the inventory and the configs. Left when it could not run (a
    * location it cannot read as a file, a schema it cannot load); otherwise
    * what it found.
    */
  def check(
      schemasDir: String,
      inventory: String,
      configDir: String,
      files: List[String]
  ): Either[String, Outcome] =
    for
      invPath <- localPath(inventory)
      cfgDir <- localPath(configDir)
      invSchema <- loadSchema(schemasDir, "inventory.schema.json")
      vmSchema <- loadSchema(schemasDir, "vm-config.schema.json")
      dnsSchema <- loadSchema(schemasDir, "dns-config.schema.json")
      hvSchema <- loadSchema(schemasDir, "hypervisor-config.schema.json")
      bmcSchema <- loadSchema(schemasDir, "bmc-ports.schema.json")
    yield
      val report = new Report
      val inventoryNames =
        loadYaml(report, invPath).flatMap { doc =>
          if checkSchema(report, invPath, doc, invSchema) then
            Some(checkInventory(report, invPath, doc))
          else None
        }
      val paths =
        if files.nonEmpty then files
        else listConfigs(report, cfgDir)
      val seen = new Seen
      val vmHypervisors = mutable.Map.empty[String, String]
      var checked = 0
      paths.foreach { path =>
        loadYaml(report, path).foreach { doc =>
          BmcPorts.vmOf(doc).foreach((host, hv) => vmHypervisors(host) = hv)
          doc.asObject.flatMap(_("params")).flatMap(_.asObject) match
            case None =>
              report.error(path, "no top-level params: map")
            case Some(params) =>
              val p = Json.fromJsonObject(params)
              if params.contains("is_hypervisor") then
                checked += 1
                if checkSchema(report, path, doc, hvSchema) then
                  checkHypervisorConfig(report, path, p, inventoryNames, seen)
              else if params.contains("hypervisor") then
                checked += 1
                if checkSchema(report, path, doc, vmSchema) then
                  checkVmConfig(report, path, p, inventoryNames, seen)
              else if params.contains("dns_servers") then
                checked += 1
                if checkSchema(report, path, doc, dnsSchema) then
                  inventoryNames.foreach { names =>
                    strings(p, "nodes")
                      .filterNot(names.contains)
                      .foreach(n =>
                        report.error(path, s"node '$n' is not in the inventory")
                      )
                  }
              else
                report.warning(
                  path,
                  "neither a hypervisor config (params.is_hypervisor), a VM config " +
                    "(params.hypervisor) nor a DNS config (params.dns_servers); not checked"
                )
        }
      }
      // The port tables refer to every VM config, so they are checked only
      // when every config was read.
      if files.isEmpty then
        checked += checkBmcPorts(
          report,
          cfgDir,
          bmcSchema,
          vmHypervisors.toMap,
          inventoryNames,
          seen.ironicVms.toSet
        )
      Outcome(report.lines.toList, report.errors, report.warnings, checked)

  /** The VirtualBMC port tables in `<config-dir>/bmc-ports/`, if there are any:
    * each against its schema, then the rules across the tables, the configs and
    * the inventory (BmcPorts.problems). The number of files checked.
    */
  private def checkBmcPorts(
      report: Report,
      cfgDir: String,
      schema: JsonSchema,
      vmHypervisors: Map[String, String],
      inventoryNames: Option[Set[String]],
      ironicVms: Set[String]
  ): Int =
    val dir = Paths.get(cfgDir, BmcPorts.DirName)
    if !Files.isDirectory(dir) then
      ironicVms.toList.sorted.foreach(vm =>
        report.warning(
          dir.toString,
          s"$vm is built through Ironic and has no VirtualBMC port yet: orphera bmc-port allocate $vm"
        )
      )
      0
    else
      val paths = listConfigs(report, dir.toString)
      val tables = paths.flatMap { path =>
        loadYaml(report, path).toList.flatMap { doc =>
          if !checkSchema(report, path, doc, schema) then Nil
          else
            BmcPorts.fromJson(path, doc) match
              case Left(why) =>
                report.error(path, why)
                Nil
              case Right(t) => List((path, t))
        }
      }
      val byHypervisor = tables.map((path, t) => t.hypervisor -> path).toMap
      BmcPorts
        .problems(
          tables.map((path, t) => (stem(path), t)),
          vmHypervisors,
          inventoryNames
        )
        .foreach(p =>
          report.error(
            byHypervisor.getOrElse(p.hypervisor, dir.toString),
            p.message
          )
        )
      val withPorts = tables.flatMap(_._2.entries.map(_.node)).toSet
      ironicVms
        .diff(withPorts)
        .toList
        .sorted
        .foreach(vm =>
          report.warning(
            dir.toString,
            s"$vm is built through Ironic and has no VirtualBMC port yet: orphera bmc-port allocate $vm"
          )
        )
      paths.size

  // ---- reading ----

  /** A plain path, or the path of a file: location; anything else is not
    * readable here.
    */
  private[orchestrator] def localPath(
      location: String
  ): Either[String, String] =
    Sources.schemeOf(location) match
      case None         => Right(location)
      case Some("file") =>
        Try(new URI(location).getPath).toOption.filter(_.nonEmpty) match
          case Some(p) => Right(p)
          case None    => Left(s"$location: not a usable file location")
      case Some(scheme) =>
        Left(
          s"$location: this command reads files only (scheme '$scheme')"
        )

  private def loadSchema(
      dir: String,
      name: String
  ): Either[String, JsonSchema] =
    val file = Paths.get(dir, name)
    Try(Files.readString(file, UTF_8)).toEither.left
      .map(e => s"cannot read the schema $file: ${message(e)}")
      .flatMap(text =>
        JsonSchema.parse(text).left.map(e => s"$file: not JSON: $e")
      )
      .flatMap(json =>
        JsonSchema.load(json).left.map(e => s"$file: unusable schema: $e")
      )

  private[orchestrator] def message(e: Throwable): String =
    e match
      case _: java.nio.file.NoSuchFileException => "no such file"
      case other => Option(other.getMessage).getOrElse(other.toString)

  /** The document in a YAML file, or None after reporting why not. */
  private def loadYaml(report: Report, path: String): Option[Json] =
    val read: Either[String, Json] =
      Try(Files.readString(Paths.get(path), UTF_8)).toEither.left
        .map(e => s"cannot read: ${message(e)}")
        .flatMap(text =>
          if text.trim.isEmpty then Left("cannot read: the file is empty")
          else
            yamlParser
              .parse(text)
              .left
              .map(e => s"cannot read: ${e.getMessage}")
        )
    read match
      case Left(why) =>
        report.error(path, why)
        None
      case Right(doc) => Some(doc)

  /** The `*.y*ml` files of the config directory, in name order, or why it
    * cannot be listed.
    */
  private[orchestrator] def listConfigFiles(
      dir: String
  ): Either[String, List[String]] =
    val isConfig = "(?s).*\\.y.*ml".r
    Using(Files.list(Paths.get(dir)))(stream =>
      stream.iterator().asScala.toList
    ).toEither.left
      .map(e => s"cannot list the config directory: ${message(e)}")
      .map(
        _.filter(p => Files.isRegularFile(p))
          .map(p => p.toString)
          .filter(p => isConfig.matches(fileName(p)))
          .sorted
      )

  private def listConfigs(report: Report, dir: String): List[String] =
    listConfigFiles(dir) match
      case Left(why) =>
        report.error(dir, why)
        Nil
      case Right(files) => files

  private def fileName(path: String): String =
    Option(Paths.get(path).getFileName).map(_.toString).getOrElse(path)

  /** The file name without its last extension. */
  private[orchestrator] def stem(path: String): String =
    val name = fileName(path)
    val dot = name.lastIndexOf('.')
    if dot > 0 then name.substring(0, dot) else name

  // ---- the schema ----

  private def checkSchema(
      report: Report,
      path: String,
      doc: Json,
      schema: JsonSchema
  ): Boolean =
    val violations = schema.validate(doc)
    violations.foreach { v =>
      val where = if v.path.isEmpty then "(top level)" else v.path.mkString("/")
      report.error(path, s"$where: ${v.message}")
    }
    violations.isEmpty

  // ---- reading a document that has passed its schema ----

  private def field(j: Json, key: String): Option[Json] =
    j.asObject.flatMap(_(key))

  private def string(j: Json, key: String): Option[String] =
    field(j, key).flatMap(_.asString).filter(_.nonEmpty)

  private def strings(j: Json, key: String): List[String] =
    field(j, key)
      .flatMap(_.asArray)
      .toList
      .flatMap(_.toList.flatMap(_.asString))

  private def items(j: Json, key: String): List[Json] =
    field(j, key).flatMap(_.asArray).toList.flatMap(_.toList)

  // ---- the inventory ----

  private def checkInventory(
      report: Report,
      path: String,
      doc: Json
  ): Set[String] =
    val names = mutable.Set.empty[String]
    val hosts = mutable.Map.empty[String, String]
    val ips = mutable.Map.empty[String, String]
    items(doc, "nodes").foreach { node =>
      val name = string(node, "name").getOrElse("")
      if names.contains(name) then
        report.error(path, s"node name '$name' is used twice")
      names += name
      val rawHost = string(node, "host").getOrElse("")
      val host = rawHost.toLowerCase
      hosts.get(host).filter(_ != name).foreach { other =>
        report.warning(
          path,
          s"nodes '$other' and '$name' have the same host $rawHost"
        )
      }
      hosts(host) = name
      field(node, "vars").flatMap(string(_, "cluster_ip")).foreach { ip =>
        ips.get(ip).foreach { other =>
          report.error(path, s"cluster_ip $ip is on both '$other' and '$name'")
        }
        ips(ip) = name
      }
    }
    val groups = mutable.Set.empty[String]
    items(doc, "groups").foreach { group =>
      val name = string(group, "name").getOrElse("")
      if groups.contains(name) then
        report.error(path, s"group name '$name' is used twice")
      groups += name
      strings(group, "members").filterNot(names.contains).foreach { member =>
        report.error(
          path,
          s"group '$name' has member '$member', which is not a node"
        )
      }
    }
    names.toSet

  // ---- IPv4 networks ----

  /** A network: the address with the host bits cleared, and the prefix length.
    */
  private final case class Net(addr: Long, prefix: Int):
    def contains(ip: Long): Boolean = (ip & maskOf(prefix)) == addr
    override def toString: String = s"${dotted(addr)}/$prefix"

  private def maskOf(prefix: Int): Long =
    if prefix == 0 then 0L else (0xffffffffL << (32 - prefix)) & 0xffffffffL

  private def dotted(a: Long): String =
    s"${(a >> 24) & 255}.${(a >> 16) & 255}.${(a >> 8) & 255}.${a & 255}"

  private def parseV4(s: String): Option[Long] =
    if JsonSchema.isIpv4(s) then
      Some(s.split("\\.").foldLeft(0L)((acc, part) => (acc << 8) | part.toLong))
    else None

  /** The prefix length of a netmask such as 255.255.255.0; None when its one
    * bits are not all at the left.
    */
  private def prefixOf(mask: Long): Option[Int] =
    val inverse = ~mask & 0xffffffffL
    if (inverse & (inverse + 1)) == 0 then
      Some(32 - java.lang.Long.bitCount(inverse))
    else None

  private def netFromMask(ip: String, mask: String): Option[Net] =
    for
      a <- parseV4(ip)
      m <- parseV4(mask)
      p <- prefixOf(m)
    yield Net(a & m, p)

  /** A network in a.b.c.d/n form with no host bits set. */
  private def parseCidr(cidr: String): Either[String, Net] =
    cidr.split("/", -1).toList match
      case address :: length :: Nil =>
        (
          parseV4(address),
          length.toIntOption.filter(n => n >= 0 && n <= 32)
        ) match
          case (Some(a), Some(p)) =>
            if (a & ~maskOf(p) & 0xffffffffL) == 0 then Right(Net(a, p))
            else Left("has host bits set")
          case _ => Left("is not a valid network")
      case _ => Left("is not a valid network")

  private def checkNic(
      report: Report,
      where: String,
      nic: Json,
      label: String
  ): Unit =
    val ip = string(nic, "ipaddress")
    val mask = string(nic, "netmask")
    val cidr = string(nic, "cidr")
    val gateway = string(nic, "gateway")
    val fromMask =
      for
        i <- ip
        m <- mask
        n <- netFromMask(i, m)
      yield n
    val declared = cidr.flatMap { c =>
      parseCidr(c) match
        case Left(why) =>
          report.error(where, s"$label: cidr $c $why")
          None
        case Right(n) => Some(n)
    }
    for
      d <- declared
      i <- ip
      a <- parseV4(i)
    do
      if !d.contains(a) then
        report.error(
          where,
          s"$label: ipaddress $i is not in cidr ${cidr.getOrElse("")}"
        )
      fromMask.filter(_ != d).foreach { _ =>
        report.error(
          where,
          s"$label: netmask ${mask.getOrElse("")} does not agree with cidr ${cidr.getOrElse("")}"
        )
      }
    val net = fromMask.orElse(declared)
    for
      g <- gateway
      a <- parseV4(g)
      n <- net
    do
      if !n.contains(a) then
        report.error(where, s"$label: gateway $g is not in $n")

  // ---- the config files ----

  private def checkHostname(
      report: Report,
      path: String,
      host: String,
      seen: Seen
  ): Unit =
    if stem(path) != host then
      report.warning(
        path,
        s"file name does not match hostname '$host' (config/<hostname>.yaml is the convention)"
      )
    seen.hostnames.get(host).foreach { other =>
      report.error(path, s"hostname '$host' is also in $other")
    }
    seen.hostnames(host) = path

  private def checkVmConfig(
      report: Report,
      path: String,
      params: Json,
      inventoryNames: Option[Set[String]],
      seen: Seen
  ): Unit =
    val host = string(params, "hostname").getOrElse("")
    val hypervisor = string(params, "hypervisor").getOrElse("")
    checkHostname(report, path, host, seen)
    if hypervisor == host then report.error(path, "hypervisor is the VM itself")
    inventoryNames.foreach { names =>
      if !names.contains(hypervisor) then
        report.error(
          path,
          s"hypervisor '$hypervisor' is not a node of the inventory"
        )
      if !names.contains(host) then
        report.warning(
          path,
          s"hostname '$host' is not in the inventory yet (add it after provisioning)"
        )
    }
    field(params, "nic0").foreach { nic0 =>
      checkNic(report, path, nic0, "nic0")
      string(nic0, "ipaddress").foreach { ip =>
        seen.ips.get(ip).foreach { other =>
          report.error(path, s"nic0 ipaddress $ip is also used by $other")
        }
        seen.ips(ip) = path
      }
    }
    items(params, "nics").zipWithIndex.foreach((nic, i) =>
      checkNic(report, path, nic, s"nics[$i]")
    )
    checkProvisioning(report, path, params, host, seen)

  /** A VM built through Ironic (`provisioned: ironic`): its `os` is a key of
    * catalogues/os-images.yaml, and its MACs are used once across all the
    * configs: the ones in the config, or for a VM built through Ironic, the
    * ones worked out from nic0's address where the config has none (VmMacs).
    * (The schema already requires boot_mode and pxe.)
    */
  private def checkProvisioning(
      report: Report,
      path: String,
      params: Json,
      host: String,
      seen: Seen
  ): Unit =
    val ironic = string(params, "provisioned").contains("ironic")
    val nic0Ip = field(params, "nic0").flatMap(string(_, "ipaddress"))
    def macIn(j: Option[Json]): Option[String] =
      j.flatMap(string(_, "mac")).map(_.trim).filter(_.nonEmpty)
    def orRule(
        what: String,
        mac: Option[String],
        rule: String => Option[String]
    ): Option[String] =
      mac.orElse(
        if !ironic then None
        else
          val worked = nic0Ip.flatMap(rule)
          if worked.isEmpty then
            report.error(
              path,
              s"$what: none given, and nic0's ipaddress (${nic0Ip.getOrElse("none")}) is not an IPv4 address to work one out from"
            )
          worked
      )
    val pxe = field(params, "pxe")
    val macs =
      orRule("nic0 mac", macIn(field(params, "nic0")), VmMacs.ofAddress)
        .map("nic0 mac" -> _)
        .toList ++
        (if pxe.isEmpty then None
         else orRule("pxe mac", macIn(pxe), VmMacs.pxeOf))
          .map("pxe mac" -> _)
          .toList
    macs.foreach { (what, mac) =>
      val m = mac.toLowerCase
      seen.macs
        .get(m)
        .foreach(other =>
          report.error(path, s"$what $mac is also used by $other")
        )
      seen.macs(m) = s"$path ($what)"
    }
    if ironic then
      if field(params, "bmc").isEmpty then seen.ironicVms += host
      val os = string(params, "os").getOrElse("")
      osCatalogue match
        case Left(why) =>
          report.error(path, s"cannot check os '$os': $why")
        case Right(keys) if !keys.contains(os) =>
          report.error(
            path,
            s"os '$os' is not a key of $osCatalogueFile (provisioned: ironic): ${keys.toList.sorted.mkString(", ")}"
          )
        case Right(_) => ()

  private def osCatalogueFile: String =
    Paths
      .get(
        sys.env
          .get("ORPHERA_CATALOGUES")
          .map(_.trim)
          .filter(_.nonEmpty)
          .getOrElse("catalogues"),
        "os-images.yaml"
      )
      .toString

  /** The keys of catalogues/os-images.yaml. */
  private lazy val osCatalogue: Either[String, Set[String]] =
    Try(Files.readString(Paths.get(osCatalogueFile), UTF_8)).toEither.left
      .map(e => s"cannot read $osCatalogueFile: ${message(e)}")
      .flatMap(text =>
        yamlParser
          .parse(text)
          .left
          .map(e => s"$osCatalogueFile: ${e.getMessage}")
      )
      .map(_.asObject.toList.flatMap(_.keys).toSet)

  private def checkHypervisorConfig(
      report: Report,
      path: String,
      params: Json,
      inventoryNames: Option[Set[String]],
      seen: Seen
  ): Unit =
    val host = string(params, "hostname").getOrElse("")
    checkHostname(report, path, host, seen)
    inventoryNames.foreach { names =>
      if !names.contains(host) then
        report.error(path, s"hostname '$host' is not a node of the inventory")
    }
