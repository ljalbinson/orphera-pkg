// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator.conf

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

/** Checks for `orphera slim-catalogue`. Run with
  * `sbt "orchestrator/Test/runMain orphera.orchestrator.conf.SlimCatalogueCheck"`.
  */
object SlimCatalogueCheck:
  private var failures = 0
  private var passes = 0

  private def check(name: String, ok: Boolean, detail: => String = ""): Unit =
    if ok then passes += 1
    else
      failures += 1
      println(s"FAIL: $name $detail")

  private val dump =
    """{
      |  "deprecated_options": { "DEFAULT": [] },
      |  "options": {
      |    "DEFAULT": {
      |      "help": "the section help",
      |      "opts": [
      |        { "name": "debug", "type": "boolean value", "default": false, "help": "long text", "required": false, "short": "d" },
      |        { "name": "host", "type": "string value", "default": "x", "help": "more text", "secret": false }
      |      ]
      |    },
      |    "api": { "opts": [ { "name": "port", "type": "port value", "min": 0, "max": 65535, "help": "h" } ] }
      |  }
      |}""".stripMargin

  def main(args: Array[String]): Unit =
    val doc =
      io.circe.yaml.parser.parse(dump).toOption.getOrElse(io.circe.Json.Null)
    val result = SlimCatalogue.slim(doc)
    check(
      "a dump is slimmed: 3 options in 2 sections",
      result.exists(r => r._2 == 3 && r._3 == 2),
      result.toString
    )
    val text = result.map(_._1.noSpaces).getOrElse("")
    check(
      "the help text and unread keys are dropped",
      !text.contains("help") && !text.contains("short"),
      text
    )
    check(
      "name, type, default, min and max are kept",
      text.contains("\"default\":false") && text.contains(
        "\"max\":65535"
      ) && text.contains("\"name\":\"port\""),
      text
    )
    check(
      "deprecated_options is kept",
      text.contains("\"deprecated_options\":{\"DEFAULT\":[]}"),
      text
    )
    check(
      "a document without options is refused",
      SlimCatalogue
        .slim(io.circe.Json.obj())
        .left
        .exists(_.contains("no \"options\" object"))
    )

    val dir = Files.createTempDirectory("slimcheck")
    val in = dir.resolve("in.json")
    val out = dir.resolve("out.json")
    Files.writeString(in, dump, UTF_8)
    check(
      "run writes the file and exits 0",
      SlimCatalogue.run(List(in.toString, out.toString)) == 0
    )
    val written = Files.readString(out, UTF_8)
    check(
      "the file has two-space indent, sorted keys and a final newline",
      written.endsWith("}\n") && written.startsWith(
        "{\n  \"deprecated_options\""
      ) &&
        written.indexOf("\"default\"") < written.indexOf("\"name\""),
      written
    )
    check(
      "the output reads back as a catalogue",
      OsloJson.load("t", written).isRight,
      OsloJson.load("t", written).toString
    )
    check("wrong usage exits 2", SlimCatalogue.run(Nil) == 2)
    check(
      "a missing file exits 1",
      SlimCatalogue.run(List(dir.resolve("none").toString, out.toString)) == 1
    )

    if failures > 0 then
      println(s"SlimCatalogueCheck: $failures FAILED, $passes passed")
      sys.exit(1)
    else println(s"SlimCatalogueCheck: all $passes checks passed")
