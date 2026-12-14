// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import io.circe.Json
import io.circe.yaml.Printer as YamlPrinter

/** What `orphera db export` does with the rows of the MariaDB tables: write
  * them as files, and compare them with the files that are the source of truth.
  * Pure (the files are read and written by `DbTool`): rows and documents in,
  * documents, text and difference lines out. The rows become documents through
  * `DbDocuments`.
  *
  * What the files have that the database does not: the order of nodes, groups
  * and members (the export is sorted by name), and `pdisks`, which is not
  * stored. A config key the database has no column for is reported by `compare`
  * as a difference.
  */
object DbExport:

  /** The params keys a VM config can have and the database holds; any other key
    * with a value is "unstored".
    */
  private val VmKeys = Set(
    "hypervisor",
    "hostname",
    "domainname",
    "os",
    "disk",
    "memory",
    "cpu",
    "host_type",
    "dns1",
    "dns2",
    "nic0",
    "nics",
    "disks",
    "pre_basic_packages",
    "basic_packages"
  ) ++ DbLoad.ProvisioningKeys

  /** The configs the rows hold, by file name without extension. */
  def configs(rows: DbDocuments.Rows): Either[String, List[(String, Json)]] =
    DbDocuments
      .configNames(rows)
      .foldRight(Right(Nil): Either[String, List[(String, Json)]])(
        (name, acc) =>
          for
            doc <- DbDocuments.config(rows, name)
            rest <- acc
          yield (name -> doc) :: rest
      )

  // ---- the files ---------------------------------------------------------------

  val Header: String =
    "# Exported from the database by orphera db export; the order of nodes, groups and members is by name.\n"

  private val yaml = YamlPrinter(
    preserveOrder = true,
    maxScalarWidth = 120
  )

  /** A document as the text of a YAML file. */
  def yamlText(doc: Json): String = Header + yaml.pretty(doc)

  // ---- comparing ---------------------------------------------------------------

  private def get(j: Json, key: String): Option[Json] =
    j.asObject.flatMap(_(key)).filterNot(_.isNull)

  private def scalarText(j: Json): String =
    j.asString.getOrElse(j.noSpaces)

  private def whole(j: Option[Json], default: Long): Json =
    Json.fromLong(
      j.flatMap(v =>
        v.asNumber
          .flatMap(_.toLong)
          .orElse(v.asString.flatMap(_.trim.toLongOption))
      ).getOrElse(default)
    )

  private def orNull(j: Json, key: String): Json =
    get(j, key).getOrElse(Json.Null)

  private def objectOf(j: Json, key: String): List[(String, Json)] =
    get(j, key).flatMap(_.asObject).toList.flatMap(_.toList)

  private def listOf(j: Json, key: String): List[Json] =
    get(j, key).flatMap(_.asArray).toList.flatMap(_.toList)

  private def sortedObject(fields: List[(String, Json)]): Json =
    Json.obj(fields.sortBy(_._1)*)

  private def vars(j: Json): Json =
    sortedObject(
      objectOf(j, "vars").map((k, v) => k -> Json.fromString(scalarText(v)))
    )

  /** The inventory with only what the database can hold, so two documents that
    * mean the same compare equal.
    */
  def canonInventory(doc: Json): Json =
    def entry(extra: List[(String, Json)])(j: Json): (String, Json) =
      scalarText(orNull(j, "name")) -> Json.obj(
        (extra ++ List(
          "never-reboot" -> Json.fromBoolean(
            get(j, "never-reboot").exists(_.asBoolean.contains(true))
          ),
          "vars" -> vars(j)
        ))*
      )
    val nodes = listOf(doc, "nodes").map(n =>
      entry(
        List(
          "host" -> orNull(n, "host"),
          "port" -> whole(get(n, "port"), 50051)
        )
      )(n)
    )
    val groups = listOf(doc, "groups").map(g =>
      entry(
        List(
          "members" -> Json.arr(
            listOf(g, "members")
              .map(m => Json.fromString(scalarText(m)))
              .sortBy(_.noSpaces)*
          )
        )
      )(g)
    )
    Json.obj(
      "nodes" -> sortedObject(nodes),
      "groups" -> sortedObject(groups)
    )

  private def canonNic(n: Json): Json =
    Json.obj(
      "nic" -> orNull(n, "nic"),
      "bridge" -> orNull(n, "bridge"),
      "ipaddress" -> orNull(n, "ipaddress"),
      "netmask" -> orNull(n, "netmask"),
      "cidr" -> orNull(n, "cidr"),
      "gateway" -> orNull(n, "gateway"),
      "mtu" -> whole(get(n, "mtu"), 1500),
      "table" -> whole(get(n, "table"), 0),
      "priority" -> whole(get(n, "priority"), 0),
      "mac" -> orNull(n, "mac")
    )

  private def canonVm(params: Json): Json =
    val fields = params.asObject.toList.flatMap(_.toList).sortBy(_._1)
    val empty = (v: Json) =>
      v.isNull || v.asString.exists(_.isEmpty) ||
        v.asArray.exists(_.isEmpty) || v.asObject.exists(_.isEmpty)
    Json.obj(
      "hypervisor" -> orNull(params, "hypervisor"),
      "hostname" -> orNull(params, "hostname"),
      "domainname" -> orNull(params, "domainname"),
      "os" -> orNull(params, "os"),
      "host_type" -> orNull(params, "host_type"),
      "dns1" -> orNull(params, "dns1"),
      "dns2" -> orNull(params, "dns2"),
      "disk" -> whole(get(params, "disk"), 0),
      "memory" -> whole(get(params, "memory"), 0),
      "cpu" -> whole(get(params, "cpu"), 0),
      "nic0" -> canonNic(get(params, "nic0").getOrElse(Json.obj())),
      "nics" -> Json.arr(listOf(params, "nics").map(canonNic)*),
      "disks" -> Json.arr(
        listOf(params, "disks").map(d =>
          whole(Some(get(d, "disk").getOrElse(d)), 0)
        )*
      ),
      "pre_basic_packages" -> Json.arr(listOf(params, "pre_basic_packages")*),
      "basic_packages" -> Json.arr(listOf(params, "basic_packages")*),
      "extensions" -> Json.obj(fields.filter(_._1.startsWith("x-"))*),
      "provisioned" -> get(params, "provisioned")
        .getOrElse(Json.fromString("native")),
      "provisioning" -> Json.obj(
        fields.filter((k, _) =>
          DbLoad.ProvisioningKeys.contains(k) && k != "provisioned"
        )*
      ),
      "unstored" -> Json.obj(
        fields.filter((k, v) =>
          !VmKeys.contains(k) && !k.startsWith("x-") && !empty(v)
        )*
      )
    )

  /** The configs by (kind, name), each in its canonical form. */
  def canonConfigs(docs: List[(String, Json)]): Map[(String, String), Json] =
    docs.map { (stem, doc) =>
      val params = get(doc, "params").getOrElse(Json.obj())
      if get(params, "is_hypervisor").isDefined then
        ("hypervisor", stem) -> params
      else if get(params, "hypervisor").isDefined then
        ("vm", scalarText(orNull(params, "hostname"))) -> canonVm(params)
      else if get(params, "dns_servers").isDefined then ("dns", stem) -> params
      else ("other", stem) -> params
    }.toMap

  /** A value as Python's `repr` would show it, which is how the differences
    * have always been printed.
    */
  def repr(j: Json): String =
    j.fold(
      "None",
      b => if b then "True" else "False",
      n => n.toString,
      s => s"'$s'",
      a => a.map(repr).mkString("[", ", ", "]"),
      o => o.toList.map((k, v) => s"'$k': ${repr(v)}").mkString("{", ", ", "}")
    )

  private def diff(
      a: Json,
      b: Json,
      path: String,
      aName: String,
      bName: String
  ): List[String] =
    (a.asObject, b.asObject) match
      case (Some(x), Some(y)) =>
        (x.keys.toSet ++ y.keys.toSet).toList.sorted.flatMap { k =>
          (x(k), y(k)) match
            case (None, Some(v)) =>
              List(s"$path.$k: only in the $bName: ${repr(v)}")
            case (Some(v), None) =>
              List(s"$path.$k: only in the $aName: ${repr(v)}")
            case (Some(u), Some(v)) => diff(u, v, s"$path.$k", aName, bName)
            case (None, None)       => Nil
        }
      case _ =>
        if a == b then Nil
        else List(s"$path: $aName ${repr(a)} != $bName ${repr(b)}")

  /** One line for each difference between the files (an inventory and the
    * configs by file name) and the database's rows; none when the database
    * holds what the files hold, as data and not as text.
    */
  def compare(
      rows: DbDocuments.Rows,
      fileInventory: Json,
      fileConfigs: List[(String, Json)]
  ): Either[String, List[String]] =
    configs(rows).map { dbConfigs =>
      val inventoryLines = diff(
        canonInventory(fileInventory),
        canonInventory(DbDocuments.inventory(rows)),
        "inventory",
        "file",
        "database"
      )
      val files = canonConfigs(fileConfigs)
      val db = canonConfigs(dbConfigs)
      val configLines = (files.keySet ++ db.keySet).toList.sorted.flatMap {
        key =>
          val label = s"config ${key._1} ${key._2}"
          (files.get(key), db.get(key)) match
            case (Some(f), Some(d)) => diff(f, d, label, "file", "database")
            case (Some(_), None)    => List(s"$label: only in the files")
            case (None, Some(_))    => List(s"$label: only in the database")
            case (None, None)       => Nil
      }
      inventoryLines ++ configLines
    }
