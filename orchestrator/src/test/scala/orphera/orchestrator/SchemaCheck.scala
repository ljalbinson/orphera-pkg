// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

/** Checks for `orphera validate-schemas`: the JSON Schema checker
  * (`JsonSchema`) on small schemas, and the whole command
  * (`ValidateSchemas.check`) on the real inventory and config files and on
  * files made here with one thing wrong each. Run from the repository root with
  * `sbt "orchestrator/Test/runMain orphera.orchestrator.SchemaCheck"`.
  */
object SchemaCheck:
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

  /** The test JSON is written compactly; the YAML parser that reads it wants a
    * space after the colon.
    */
  private def spaced(json: String): String = json.replace("\":", "\": ")

  private def schemaOf(text: String): JsonSchema =
    JsonSchema.parse(spaced(text)).flatMap(JsonSchema.load) match
      case Right(s)  => s
      case Left(why) => sys.error(s"test schema: $why")

  private def violations(schema: JsonSchema, doc: String): List[String] =
    JsonSchema.parse(spaced(doc)) match
      case Right(j) =>
        schema.validate(j).map(v => s"${v.path.mkString("/")}: ${v.message}")
      case Left(why) => List(s"bad test document: $why")

  private def loadFails(schema: String, part: String): Boolean =
    JsonSchema.parse(spaced(schema)).flatMap(JsonSchema.load) match
      case Left(why) => why.contains(part)
      case Right(_)  => false

  private val basic = schemaOf(
    """{
      |  "$defs": { "name": { "type": "string", "pattern": "^[a-z]+$" } },
      |  "type": "object",
      |  "required": ["name"],
      |  "additionalProperties": false,
      |  "patternProperties": { "^x-": {} },
      |  "properties": {
      |    "name": { "$ref": "#/$defs/name", "default": "x" },
      |    "n": { "type": "integer", "minimum": 1, "maximum": 5 },
      |    "ip": { "type": "string", "format": "ipv4" },
      |    "host": { "type": "string", "format": "hostname" },
      |    "tags": { "type": "array", "items": { "type": "string" }, "uniqueItems": true, "maxItems": 2 },
      |    "k": { "const": 1 }
      |  }
      |}""".stripMargin
  )

  private def schemaTests(): Unit =
    check(
      "a good document has no violations",
      violations(
        basic,
        """{"name":"abc","n":3,"ip":"10.0.0.1","host":"a.example.com","tags":["a"],"k":1,"x-extra":[1]}"""
      ).isEmpty
    )
    check(
      "required",
      violations(basic, "{}") == List(": 'name' is a required property")
    )
    check(
      "a $ref with a keyword beside it",
      violations(basic, """{"name":"ABC"}""") ==
        List("name: 'ABC' does not match '^[a-z]+$'")
    )
    check(
      "additionalProperties false names the extra key",
      violations(basic, """{"name":"a","other":1}""") ==
        List(": Additional properties are not allowed ('other' was unexpected)")
    )
    check(
      "patternProperties let a key through",
      violations(basic, """{"name":"a","x-1":1}""").isEmpty
    )
    check(
      "minimum and maximum",
      violations(basic, """{"name":"a","n":0}""") ==
        List("n: 0 is less than the minimum of 1") &&
        violations(basic, """{"name":"a","n":6}""") ==
        List("n: 6 is greater than the maximum of 5")
    )
    check(
      "integer refuses a fraction and a string",
      violations(basic, """{"name":"a","n":2.5}""") ==
        List("n: 2.5 is not of type 'integer'") &&
        violations(basic, """{"name":"a","n":"2"}""") ==
        List("n: '2' is not of type 'integer'")
    )
    check(
      "ipv4 refuses a big octet, a leading zero and a short address",
      List("10.0.0.256", "010.0.0.1", "10.0.0").forall(ip =>
        violations(basic, s"""{"name":"a","ip":"$ip"}""") ==
          List(s"ip: '$ip' is not a 'ipv4'")
      )
    )
    check(
      "hostname format",
      violations(
        basic,
        """{"name":"a","host":"-bad.example.com"}"""
      ).sizeIs == 1
    )
    check(
      "uniqueItems and maxItems",
      violations(basic, """{"name":"a","tags":["x","x"]}""").exists(
        _.contains("has non-unique elements")
      ) &&
        violations(basic, """{"name":"a","tags":["x","y","z"]}""").exists(
          _.contains("is too long")
        )
    )
    check(
      "const",
      violations(basic, """{"name":"a","k":2}""") == List("k: 1 was expected")
    )

    val more = schemaOf(
      """{
        |  "type": "object",
        |  "propertyNames": { "pattern": "^[a-z_]+$" },
        |  "properties": {
        |    "v": { "anyOf": [{ "type": "integer" }, { "type": "string", "minLength": 2 }] },
        |    "rr": { "type": "boolean" },
        |    "servers": { "type": "array" },
        |    "ip": { "type": "string" },
        |    "cidr": { "type": "string" }
        |  },
        |  "if": { "properties": { "rr": { "const": true } }, "required": ["rr"] },
        |  "then": { "properties": { "servers": { "minItems": 2 } } },
        |  "dependentSchemas": { "ip": { "anyOf": [{ "required": ["cidr"] }, { "required": ["netmask"] }] } }
        |}""".stripMargin
    )
    check(
      "anyOf accepts either",
      violations(more, """{"v":3}""").isEmpty && violations(
        more,
        """{"v":"ab"}"""
      ).isEmpty
    )
    val why = violations(more, """{"v":"a"}""").mkString("|")
    check(
      "anyOf says why nothing matched",
      why.startsWith("v: 'a' is not valid under any of the given schemas (") &&
        why.contains("is too short") && why.contains(
          "is not of type 'integer'"
        ),
      why
    )
    check(
      "if/then applies when the if holds only",
      violations(more, """{"rr":true,"servers":["a"]}""") == List(
        """servers: ["a"] is too short"""
      ) &&
        violations(more, """{"rr":false,"servers":["a"]}""").isEmpty
    )
    check(
      "propertyNames",
      violations(more, """{"Bad":1}""") == List(
        ": 'Bad' does not match '^[a-z_]+$'"
      )
    )
    check(
      "dependentSchemas",
      violations(more, """{"ip":"1"}""").nonEmpty &&
        violations(more, """{"ip":"1","cidr":"c"}""").isEmpty
    )

    check(
      "a keyword it does not know is refused",
      loadFails("""{"contains":{}}""", "'contains' is not supported")
    )
    check(
      "an unknown format is refused",
      loadFails("""{"format":"uri"}""", "format not supported")
    )
    check(
      "a $ref it cannot find is refused",
      loadFails("""{"$ref":"#/$defs/none"}""", "cannot find")
    )
    check(
      "a bad pattern is refused",
      loadFails("""{"pattern":"("}""", "not a regular expression")
    )
    check(
      "a schema that refers to itself ends",
      schemaOf("""{"$ref":"#"}""").validate(io.circe.Json.fromInt(1)).nonEmpty
    )

    check(
      "hostnames",
      JsonSchema.isHostname("tst0.ljalbinson.com") && JsonSchema.isHostname(
        "a-b.c."
      ) && !JsonSchema.isHostname("a_b") && !JsonSchema.isHostname(
        "-a"
      ) && !JsonSchema.isHostname("")
    )
    check(
      "ipv6",
      JsonSchema.isIpv6("fe80::1") && JsonSchema.isIpv6("::1") && !JsonSchema
        .isIpv6("1.2.3.4") && !JsonSchema.isIpv6("[::1]") && !JsonSchema.isIpv6(
        "a:b"
      )
    )

  // ---- the whole command ----

  private val inventory =
    """nodes:
      |  - name: gs9
      |    host: gs9.example.com
      |  - name: prod0
      |    host: prod0.example.com
      |    vars:
      |      cluster_ip: "10.10.1.20"
      |""".stripMargin

  private def write(dir: Path, name: String, text: String): Unit =
    Files.writeString(dir.resolve(name), text, UTF_8): Unit

  /** Runs the command on an inventory and config files made here. */
  private def run(
      inv: String,
      configs: Map[String, String]
  ): Either[String, ValidateSchemas.Outcome] =
    val dir = Files.createTempDirectory("schemacheck")
    val cfg = Files.createDirectory(dir.resolve("config"))
    write(dir, "inventory.yaml", inv)
    configs.foreach((name, text) => write(cfg, name, text))
    ValidateSchemas.check(
      "schemas",
      dir.resolve("inventory.yaml").toString,
      cfg.toString,
      Nil
    )

  private def has(
      r: Either[String, ValidateSchemas.Outcome],
      part: String
  ): Boolean =
    r.exists(_.lines.exists(_.contains(part)))

  private def commandTests(): Unit =
    // The real config of prod0, put on gs9 (the hypervisor of this test's inventory) wherever prod0 lives now: the
    // test is about the checks, not about where prod0 runs (it broke when prod0 moved to gs2).
    val real =
      Files
        .readString(java.nio.file.Paths.get("config/prod0.yaml"), UTF_8)
        .replaceAll("(?m)^([ \\t]*hypervisor:[ \\t]*)\\S+[ \\t]*$", "$1gs9")
    val ok = run(inventory, Map("prod0.yaml" -> real))
    check(
      "a good inventory and config: no error, no warning, one file checked",
      ok.exists(o => o.errors == 0 && o.warnings == 0 && o.checked == 1),
      ok.toString
    )

    val twin = run(
      inventory,
      Map(
        "prod0.yaml" -> real,
        "prod1.yaml" -> real.replace("hostname: prod0", "hostname: prod1")
      )
    )
    check(
      "the same nic0 address in two configs",
      has(twin, "nic0 ipaddress 10.10.1.20 is also used by"),
      twin.toString
    )

    val gw = run(
      inventory,
      Map(
        "prod0.yaml" -> real.replace(
          "gateway: '10.10.1.1'",
          "gateway: '10.10.2.1'"
        )
      )
    )
    check(
      "a gateway outside the network",
      has(gw, "nic0: gateway 10.10.2.1 is not in 10.10.1.0/24"),
      gw.toString
    )

    val cidr = run(
      inventory,
      Map(
        "prod0.yaml" -> real.replace(
          "cidr: '10.10.1.0/24'",
          "cidr: '10.10.2.0/24'"
        )
      )
    )
    check(
      "a cidr that disagrees with the address and the netmask",
      has(cidr, "ipaddress 10.10.1.20 is not in cidr 10.10.2.0/24") &&
        has(
          cidr,
          "netmask 255.255.255.0 does not agree with cidr 10.10.2.0/24"
        ),
      cidr.toString
    )

    val hostBits = run(
      inventory,
      Map(
        "prod0.yaml" -> real.replace(
          "cidr: '10.10.1.0/24'",
          "cidr: '10.10.1.5/24'"
        )
      )
    )
    check(
      "a cidr with host bits set",
      has(hostBits, "cidr 10.10.1.5/24 has host bits set"),
      hostBits.toString
    )

    val noHv = run(
      inventory.replace("  - name: gs9\n    host: gs9.example.com\n", ""),
      Map("prod0.yaml" -> real)
    )
    check(
      "a hypervisor that is not in the inventory",
      has(noHv, "hypervisor 'gs9' is not a node of the inventory"),
      noHv.toString
    )

    val self = run(
      inventory,
      Map("prod0.yaml" -> real.replace("hypervisor: gs9", "hypervisor: prod0"))
    )
    check(
      "a VM that is its own hypervisor",
      has(self, "hypervisor is the VM itself"),
      self.toString
    )

    val misnamed = run(inventory, Map("other.yaml" -> real))
    check(
      "a file name that is not the hostname is a warning only",
      misnamed.exists(o => o.errors == 0 && o.warnings == 1) && has(
        misnamed,
        "file name does not match hostname 'prod0'"
      ),
      misnamed.toString
    )

    val schema = run(
      inventory,
      Map("prod0.yaml" -> real.replace("  hostname: prod0\n", ""))
    )
    check(
      "a schema violation names the file and the missing key",
      has(schema, "prod0.yaml: error: (top level)") || has(
        schema,
        "'hostname' is a required property"
      ),
      schema.toString
    )

    val notConfig = run(
      inventory,
      Map("prod0.yaml" -> real, "x.yaml" -> "params:\n  something: 1\n")
    )
    check(
      "a config of no known kind is skipped with a warning",
      has(notConfig, "not checked") && notConfig.exists(_.errors == 0),
      notConfig.toString
    )

    val noParams = run(inventory, Map("x.yaml" -> "a: 1\n"))
    check(
      "a config without params is an error",
      has(noParams, "no top-level params: map"),
      noParams.toString
    )

    val empty = run(inventory, Map("x.yaml" -> ""))
    check(
      "an empty config is an error",
      has(empty, "the file is empty"),
      empty.toString
    )

    val badInv = run(
      """nodes:
        |  - name: a
        |    host: a.example.com
        |    vars:
        |      cluster_ip: "10.1.1.5"
        |  - name: a
        |    host: A.example.com
        |  - name: b
        |    host: b.example.com
        |    vars:
        |      cluster_ip: "10.1.1.5"
        |groups:
        |  - name: g
        |    members: [a, zzz]
        |  - name: g
        |    members: [b]
        |""".stripMargin,
      Map.empty
    )
    check(
      "duplicate node and group names, a shared cluster_ip, a member that is not a node",
      has(badInv, "node name 'a' is used twice") && has(
        badInv,
        "cluster_ip 10.1.1.5 is on both 'a' and 'b'"
      ) &&
        has(badInv, "group name 'g' is used twice") && has(
          badInv,
          "group 'g' has member 'zzz', which is not a node"
        ),
      badInv.toString
    )

    val noDir = ValidateSchemas.check(
      "schemas",
      "inventory.yaml",
      "no-such-directory",
      Nil
    )
    check(
      "a config directory that is not there is an error",
      has(noDir, "cannot list the config directory"),
      noDir.toString
    )
    check(
      "a location that is not a file cannot be read",
      ValidateSchemas
        .check("schemas", "https://example.com/inventory.yaml", "config", Nil)
        .left
        .exists(_.contains("files only"))
    )
    check(
      "a missing schema directory cannot run",
      ValidateSchemas
        .check("no-schemas", "inventory.yaml", "config", Nil)
        .isLeft
    )

    if Files.exists(java.nio.file.Paths.get("inventory.yaml")) && Files
        .isDirectory(java.nio.file.Paths.get("config"))
    then
      val repo =
        ValidateSchemas.check("schemas", "inventory.yaml", "config", Nil)
      check(
        "the repository's own inventory and configs are clean",
        repo.exists(o => o.errors == 0 && o.warnings == 0 && o.checked > 0),
        repo.map(_.lines).toString
      )

  def main(args: Array[String]): Unit =
    schemaTests()
    commandTests()
    if failures > 0 then
      println(s"SchemaCheck: $failures FAILED, $passes passed")
      sys.exit(1)
    else println(s"SchemaCheck: all $passes checks passed")
