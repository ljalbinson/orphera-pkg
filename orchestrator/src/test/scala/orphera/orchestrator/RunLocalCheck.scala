// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.util.concurrent.ConcurrentLinkedQueue

import scala.jdk.CollectionConverters.*

import cats.effect.ExitCode
import cats.effect.unsafe.implicits.global

import orphera.orchestrator.RunLocal.{Ended, Target}

/** Checks for `orphera run-local`: the command line, the node put into the
  * command, and real runs of `sh` for several nodes (one at a time, several at
  * a time, a failure, `--continue`, a timeout, a command that cannot start, a
  * host that does not resolve). Run with
  * `sbt "orchestrator/Test/runMain orphera.orchestrator.RunLocalCheck"`.
  */
object RunLocalCheck:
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

  private val shAvailable = java.nio.file.Files.isExecutable(
    java.nio.file.Paths.get("/bin/sh")
  )

  /** Runs for the nodes a, b, c (hosts 10.0.0.1 to .3, resolved as they are)
    * and returns the exit code, the results and the printed lines.
    */
  private def runFor(
      command: List[String],
      names: List[String],
      parallel: Int = 1,
      continueOnError: Boolean = false,
      timeoutSeconds: Int = 20,
      resolve: String => Option[String] = h => Some(h)
  ): (ExitCode, List[RunLocal.Result], List[String]) =
    val lines = new ConcurrentLinkedQueue[String]()
    val targets =
      names.zipWithIndex.map((n, i) => Target(n, s"10.0.0.${i + 1}"))
    val (code, results) = RunLocal
      .run(
        command,
        targets,
        parallel,
        continueOnError,
        timeoutSeconds,
        resolve,
        line => { lines.add(line); () }
      )
      .unsafeRunSync()
    (code, results, lines.asScala.toList)

  def main(args: Array[String]): Unit =
    // The command line
    check(
      "run-local with nodes and a command after --",
      Cli.parse(
        List("run-local", "--nodes", "a,b", "--", "ping", "-c1", "{ip}")
      ) == Right(
        Command.RunLocal(
          List("ping", "-c1", "{ip}"),
          Some(List("a", "b")),
          1,
          false,
          60
        )
      )
    )
    check(
      "the options are read before the command",
      Cli.parse(
        List(
          "run-local",
          "--nodes",
          "a",
          "--parallel",
          "3",
          "--continue",
          "--timeout",
          "9",
          "echo",
          "{node}"
        )
      ) == Right(
        Command.RunLocal(List("echo", "{node}"), Some(List("a")), 3, true, 9)
      )
    )
    check(
      "what follows the command is the command's own, even a --timeout",
      Cli.parse(List("run-local", "--nodes", "a", "tool", "--timeout", "5")) ==
        Right(
          Command.RunLocal(
            List("tool", "--timeout", "5"),
            Some(List("a")),
            1,
            false,
            60
          )
        )
    )
    check(
      "without --nodes the command is for every node",
      Cli.parse(List("run-local", "--", "true")) ==
        Right(Command.RunLocal(List("true"), None, 1, false, 60))
    )
    check(
      "--nodes after the command is still the selection, as the group expansion puts it",
      Cli.parse(List("run-local", "--", "true", "--nodes", "a,c")) ==
        Right(
          Command.RunLocal(List("true"), Some(List("a", "c")), 1, false, 60)
        )
    )
    check("no command is refused", Cli.parse(List("run-local")).isLeft)
    check(
      "only options and no command is refused",
      Cli.parse(List("run-local", "--nodes", "a", "--continue")).isLeft
    )
    check(
      "--parallel needs a positive number",
      Cli.parse(List("run-local", "--parallel", "0", "true")).isLeft &&
        Cli.parse(List("run-local", "--parallel", "x", "true")).isLeft
    )
    check(
      "--timeout needs a positive number",
      Cli.parse(List("run-local", "--timeout", "-1", "true")).isLeft
    )
    check(
      "--nodes with no value is refused",
      Cli.parse(List("run-local", "--nodes")).isLeft
    )
    check(
      "it is not a pipeline verb, so not a pipeline step",
      !Cli.pipelineVerbs.contains("run-local") &&
        Cli.stepArgs("run-local true", "a").isLeft
    )
    check(
      "it is audited",
      Cli
        .parse(List("run-local", "--", "true"))
        .toOption
        .exists(AuditLog.isAuditable)
    )
    check(
      "--node-groups and --exclude-nodes work as for run",
      Cli.expandNodeGroups(
        List(
          "run-local",
          "--node-groups",
          "g",
          "--exclude-nodes",
          "b",
          "--",
          "true"
        ),
        List(Group("g", List("a", "b", "c"))),
        List("a", "b", "c")
      ) == Right(
        List("run-local", "--", "true", "--nodes", "a,c")
      ),
      Cli
        .expandNodeGroups(
          List(
            "run-local",
            "--node-groups",
            "g",
            "--exclude-nodes",
            "b",
            "--",
            "true"
          ),
          List(Group("g", List("a", "b", "c"))),
          List("a", "b", "c")
        )
        .toString
    )

    // The node put into the command
    check(
      "{node}, {host} and {ip} are replaced, other braces are not",
      RunLocal.substitute(
        "{node}/{host}/{ip}/{1..3}/${HOME}",
        "prod0",
        "prod0.example.com",
        "10.10.1.20"
      ) == "prod0/prod0.example.com/10.10.1.20/{1..3}/${HOME}"
    )
    check(
      "the environment has the three",
      RunLocal.environment("prod0", "h", "1.2.3.4") == Map(
        "ORPHERA_NODE" -> "prod0",
        "ORPHERA_HOST" -> "h",
        "ORPHERA_IP" -> "1.2.3.4"
      )
    )
    check(
      "an address resolves to itself",
      RunLocal.resolveAddress("10.10.1.20").contains("10.10.1.20")
    )
    check(
      "the summary has a line per node",
      RunLocal
        .summary(
          List(
            RunLocal.Result("a", Ended.Succeeded, 1),
            RunLocal.Result("bb", Ended.Failed(2), 3),
            RunLocal.Result("c", Ended.Skipped, 0)
          )
        ) == List(
        "=== run-local summary ===",
        "  a     ok  1s",
        "  bb    FAILED (exit 2)  3s",
        "  c     skipped (an earlier node failed)"
      )
    )

    // Real runs
    if shAvailable then
      val (code1, res1, out1) = runFor(
        List("sh", "-c", "echo $ORPHERA_NODE $ORPHERA_HOST $ORPHERA_IP {node}"),
        List("a", "b", "c")
      )
      check("a run that succeeds exits 0", code1 == ExitCode.Success)
      check(
        "the nodes ran in the order given, each said who it was",
        out1.take(3) == List(
          "[a] a 10.0.0.1 10.0.0.1 a",
          "[b] b 10.0.0.2 10.0.0.2 b",
          "[c] c 10.0.0.3 10.0.0.3 c"
        ),
        out1.toString
      )
      check(
        "all results are ok and in order",
        res1.map(r => (r.node, r.ended)) ==
          List(
            ("a", Ended.Succeeded),
            ("b", Ended.Succeeded),
            ("c", Ended.Succeeded)
          )
      )
      check(
        "the summary is printed",
        out1.contains("=== run-local summary ===")
      )

      val (code2, res2, _) =
        runFor(List("sh", "-c", "exit 3"), List("a", "b", "c"))
      check("a failure exits 1", code2 == ExitCode.Error)
      check(
        "a failure stops the nodes after it",
        res2.map(_.ended) ==
          List(Ended.Failed(3), Ended.Skipped, Ended.Skipped),
        res2.toString
      )

      val (code3, res3, out3) = runFor(
        List("sh", "-c", """echo hello; test "$ORPHERA_NODE" != b"""),
        List("a", "b", "c"),
        continueOnError = true
      )
      check(
        "--continue goes on after a failure",
        res3.map(_.ended) ==
          List(Ended.Succeeded, Ended.Failed(1), Ended.Succeeded) &&
          code3 == ExitCode.Error,
        res3.toString
      )
      check(
        "every node's output was printed",
        List("[a] hello", "[b] hello", "[c] hello").forall(out3.contains)
      )

      val (_, res4, _) = runFor(
        List("sh", "-c", "echo oops >&2; exit 1"),
        List("a"),
        continueOnError = true
      )
      check(
        "standard error is part of the output",
        res4.map(_.ended) == List(Ended.Failed(1))
      )
      val (_, _, out4) =
        runFor(List("sh", "-c", "echo oops >&2"), List("a"))
      check("a line on stderr is printed", out4.contains("[a] oops"))

      val (code5, res5, out5) = runFor(
        List("sleep", "5"),
        List("a"),
        timeoutSeconds = 1
      )
      check(
        "a command that runs too long is killed and fails",
        res5.map(_.ended) == List(Ended.TimedOut(1)) &&
          code5 == ExitCode.Error,
        res5.toString
      )
      check(
        "the timeout is said",
        out5.exists(_.contains("killed after 1 seconds"))
      )

      val (code6, res6, _) =
        runFor(List("no-such-command-orphera-check"), List("a"))
      check(
        "a command that cannot start fails with a reason",
        code6 == ExitCode.Error && res6.exists(
          _.ended match
            case Ended.NotStarted(why) => why.contains("cannot start")
            case _                     => false
        ),
        res6.toString
      )

      val (code7, res7, _) = runFor(
        List("true"),
        List("a", "b"),
        resolve = h => if h == "10.0.0.2" then None else Some(h)
      )
      check(
        "a host that does not resolve fails that node and stops the rest",
        code7 == ExitCode.Error && res7
          .map(_.ended)
          .headOption
          .contains(
            Ended.Succeeded
          ) && res7.lastOption.exists(
          _.ended == Ended.NotStarted("cannot resolve 10.0.0.2")
        ),
        res7.toString
      )

      val began = System.nanoTime()
      val (code8, res8, _) =
        runFor(List("sleep", "1"), List("a", "b", "c"), parallel = 3)
      val took = (System.nanoTime() - began) / 1000000L
      check(
        "three at a time take about as long as one",
        code8 == ExitCode.Success && res8.size == 3 && took < 2500L,
        s"took $took ms"
      )
      val (_, res9, _) = runFor(
        List("sh", "-c", "exit 1"),
        List("a", "b", "c", "d"),
        parallel = 2
      )
      check(
        "with two at a time the nodes not yet started are skipped after a failure",
        res9.map(_.node) == List("a", "b", "c", "d") &&
          res9.count(_.ended == Ended.Skipped) >= 1,
        res9.toString
      )
    else println("RunLocalCheck: no /bin/sh, the real runs are skipped")

    if failures > 0 then
      println(s"$failures check(s) failed")
      sys.exit(1)
    else println(s"RunLocalCheck: all $passes checks passed")
