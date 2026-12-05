// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import scala.util.Try

/** Checks for the site file reader (`SiteFile`): the file format, the node
  * lists and the typed getters. Run with
  * `sbt "orchestrator/Test/runMain orphera.orchestrator.SiteFileCheck"`.
  */
object SiteFileCheck:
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

  def main(args: Array[String]): Unit =
    val text =
      """# a comment
        |
        |PROD_VIP=10.10.1.10
        |PROD_NAME="quoted value"
        |PROD_LIST="a b  c"
        |""".stripMargin
    val parsed = SiteFile.parse(text)
    check(
      "plain, quoted and list values parse",
      parsed == Right(
        Map(
          "PROD_VIP" -> "10.10.1.10",
          "PROD_NAME" -> "quoted value",
          "PROD_LIST" -> "a b  c"
        )
      ),
      parsed.toString
    )
    check(
      "a list value is split into words",
      SiteFile.words("a b  c") == List("a", "b", "c")
    )
    check(
      "comments and blank lines are ignored",
      SiteFile.parse("# x\n\n  # y\n") == Right(Map.empty)
    )
    check(
      "a duplicate key is an error",
      SiteFile.parse("PROD_A=1\nPROD_A=2\n").left.exists(_.contains("twice"))
    )
    check(
      "a line that is not KEY=VALUE is an error",
      SiteFile.parse("PROD_A=1\nnot a line\n").left.exists(_.contains("line 2"))
    )
    check(
      "a $ in a value is an error",
      SiteFile.parse("PROD_A=$HOME\n").isLeft
    )
    check(
      "a backtick in a value is an error",
      SiteFile.parse("PROD_A=`id`\n").isLeft
    )
    check(
      "a lower-case key is an error",
      SiteFile.parse("prod_a=1\n").isLeft
    )

    check(
      "a node list keeps its order",
      SiteFile.nodeList("K", "b=10.0.0.2 a=10.0.0.1") ==
        Right(List(("b", "10.0.0.2"), ("a", "10.0.0.1")))
    )
    check(
      "a node without an address is an error",
      SiteFile.nodeList("K", "a=10.0.0.1 b").isLeft
    )
    check(
      "a node with an empty address is an error",
      SiteFile.nodeList("K", "a=").isLeft
    )
    check(
      "an empty node list is an error",
      SiteFile.nodeList("K", "  ").isLeft
    )
    check(
      "a node named twice is an error",
      SiteFile.nodeList("K", "a=1.1.1.1 a=2.2.2.2").isLeft
    )

    val file = SiteFile.fromText(
      "test.env",
      "PROD_PORT=8080\nPROD_BIG=70000\nPROD_NODES=\"a=1.1.1.1 b=2.2.2.2\"\nPROD_WORDS=\"x y\"\n"
    )
    val f = file.toOption
    check("a site file is made from text", f.isDefined, file.toString)
    check("str gives a value", f.exists(_.str("PROD_PORT") == "8080"))
    check(
      "get gives None for a missing key",
      f.exists(_.get("PROD_NO").isEmpty)
    )
    check(
      "int gives a number in range",
      f.exists(_.int("PROD_PORT", 1, 65535) == 8080)
    )
    check(
      "words and nodes read lists",
      f.exists(x =>
        x.words("PROD_WORDS") == List("x", "y") &&
          x.nodes("PROD_NODES") == List(("a", "1.1.1.1"), ("b", "2.2.2.2"))
      )
    )
    val missing = f.map(x => Try(x.str("PROD_NO")))
    check(
      "a missing key stops with the file and the key named",
      missing.exists(
        _.failed.toOption.exists(e =>
          e.isInstanceOf[IllegalStateException] && e.getMessage.contains(
            "test.env"
          ) && e.getMessage.contains("PROD_NO")
        )
      )
    )
    check(
      "a number out of range stops",
      f.exists(x => Try(x.int("PROD_BIG", 1, 65535)).isFailure)
    )
    check(
      "a non-number stops",
      f.exists(x => Try(x.int("PROD_NODES", 1, 65535)).isFailure)
    )
    check("a bad file is an Left", SiteFile.fromText("t", "x").isLeft)

    if failures > 0 then
      println(s"SiteFileCheck: $failures FAILED, $passes passed")
      sys.exit(1)
    else println(s"SiteFileCheck: all $passes checks passed")
