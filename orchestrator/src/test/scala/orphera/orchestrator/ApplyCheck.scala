// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.nio.charset.StandardCharsets
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import cats.effect.*
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*

import orphera.common.Event

/** Checks for declarative apply (Apply, docs/APPLY-DESIGN.md).
  *
  * Part 1 uses a fake node held in memory: plan checks and order, a first run
  * that creates, a second that changes nothing, check mode, diffs, secrets,
  * guards, notifications, failures and what they skip.
  *
  * Part 2 runs the real node side (TaskExecutor.applyOn and its shell scripts)
  * against a temporary directory on this machine: a stand-in task runner runs
  * each `sh -c` step here and writes files here, so the observe script, its
  * parsing and the change commands are the ones a node gets.
  *
  * Run with `sbt "orchestrator/Test/runMain orphera.orchestrator.ApplyCheck"`.
  */
object ApplyCheck:
  import Resources.*

  private var failures = 0
  private var passes = 0

  private def check(name: String, ok: Boolean, detail: => String = ""): Unit =
    if ok then passes += 1
    else
      failures += 1
      println(s"FAIL: $name ${detail}")

  // ---- a node in memory ---------------------------------------------------

  private enum Entry:
    case F(content: String, mode: Int, owner: String, group: String)
    case D(mode: Int, owner: String, group: String)
    case L(target: String)

  private class FakeNode(
      var fs: Map[String, Entry],
      guards: Map[String, Boolean] = Map.empty,
      var failing: Set[String] = Set.empty,
      var pkgs: Map[String, String] = Map.empty,
      var units: Map[String, (String, String)] = Map.empty,
      var users: Map[String, Observed.Account] = Map.empty,
      var groupsDb: Map[String, Int] = Map.empty
  ) extends ApplyTarget:
    var ran: Vector[String] = Vector.empty
    var observed: Int = 0
    def node = "fake"

    // Notifications still owed, as a node keeps them between runs.
    var owed: Set[String] = Set.empty
    var kept: Int = 0
    override def pendingNotices(plan: String): IO[Set[String]] = IO(owed)
    override def keepPendingNotices(plan: String, ids: Set[String]): IO[Unit] =
      IO { kept += 1; owed = ids }

    private def sha(t: String) =
      java.security.MessageDigest
        .getInstance("SHA-256")
        .digest(t.getBytes(StandardCharsets.UTF_8))
        .map(b => f"${b & 0xff}%02x")
        .mkString

    def observe(rs: List[(Int, ApplyResource)]): IO[Map[Int, Observed]] = IO {
      observed += 1
      rs.map { (i, r) =>
        val seen = r match
          case c: ApplyResource.Command =>
            val g = if c.onlyIf.nonEmpty then guards.getOrElse(c.onlyIf, true)
            else if c.unless.nonEmpty then !guards.getOrElse(c.unless, false)
            else !fs.contains(c.creates)
            Observed.Guard(g, if g then "" else "guard says no")
          case p: ApplyResource.Package =>
            Observed.Pkg("apt", pkgs.contains(p.name), pkgs.get(p.name).toList)
          case u: ApplyResource.Service =>
            val (e, a) = units.getOrElse(u.unit, ("not-found", "inactive"))
            Observed.ServiceState(e, a)
          case u: ApplyResource.User => users.getOrElse(u.name, Observed.Absent)
          case g: ApplyResource.Group =>
            groupsDb.get(g.name).fold(Observed.Absent)(Observed.GroupEntry(_))
          case other =>
            val p = other match
              case f: ApplyResource.File      => f.path
              case d: ApplyResource.Directory => d.path
              case s: ApplyResource.Symlink   => s.path
              case _                          => ""
            fs.get(p) match
              case None                      => Observed.Absent
              case Some(Entry.F(t, m, o, g)) =>
                Observed.RegularFile(m, o, g, sha(t))
              case Some(Entry.D(m, o, g)) => Observed.Dir(m, o, g)
              case Some(Entry.L(t))       => Observed.Link(t)
        i -> seen
      }.toMap
    }

    def readText(path: String): IO[Option[String]] = IO(
      fs.get(path).collect { case Entry.F(t, _, _, _) => t }
    )

    def source(path: String, vars: Map[String, String]): IO[String] =
      IO(Templating.render(s"source $path for {{name}}", vars))

    def render(text: String, vars: Map[String, String]): IO[String] =
      IO(
        Templating.render(
          text,
          Map("node" -> node, "default_interface" -> "eth9") ++ vars
        )
      )

    def write(
        path: String,
        content: String,
        owner: String,
        group: String,
        mode: Int
    ): IO[Unit] = IO {
      ran :+= s"write $path"
      val old = fs.get(path).collect { case e: Entry.F => e }
      fs += path -> Entry.F(
        content,
        if mode > 0 then mode else old.fold(0x1a4 /* 0644 */ )(_.mode),
        if owner.nonEmpty then owner else old.fold("root")(_.owner),
        if group.nonEmpty then group else old.fold("root")(_.group)
      )
    }

    private val Q = "'((?:[^']|'\\\\'')*)'"
    private def unq(s: String) = s.replace("'\\''", "'")
    private val Rm = s"rm -f -- $Q".r
    private val Mkdir = s"mkdir -p -- $Q.*".r
    private val Rmdir = s"rmdir -- $Q".r
    private val Ln = s"ln -sfn -- $Q $Q".r
    private val Chmod = s"chmod ([0-7]+) $Q".r
    private val AptInstall = s".*apt-get install .* $Q".r
    private val AptRemove = s".*apt-get remove .* $Q".r
    private val Systemctl = s"systemctl ([a-z-]+) $Q".r
    private val UserAdd = s"useradd (.*)$Q".r
    private val UserMod = s"usermod (.*)$Q".r
    private val UserDel = s"userdel $Q".r
    private val GroupAdd = s"groupadd (.*)$Q".r
    private val GroupDel = s"groupdel $Q".r
    private def flag(flags: String, f: String): Option[String] =
      s"$f (?:$Q|(\\S+))".r
        .findFirstMatchIn(flags)
        .map(m => Option(m.group(1)).map(unq).getOrElse(m.group(2)))

    def shell(label: String, script: String, timeout: Int): IO[Unit] =
      IO {
        ran :+= s"$label: $script"
        if failing.contains(label) then
          throw new RuntimeException(s"$label failed on purpose")
        script.split(" && ").toList.foreach {
          case Rm(p)    => fs -= unq(p)
          case Mkdir(p) =>
            fs += unq(p) -> Entry.D(0x1ed /* 0755 */, "root", "root")
          case Rmdir(p)    => fs -= unq(p)
          case Ln(t, p)    => fs += unq(p) -> Entry.L(unq(t))
          case Chmod(m, p) =>
            val mode = Integer.parseInt(m, 8)
            fs = fs.updatedWith(unq(p)) {
              case Some(e: Entry.F) => Some(e.copy(mode = mode))
              case Some(e: Entry.D) => Some(e.copy(mode = mode))
              case other            => other
            }
          case AptInstall(spec) =>
            unq(spec).split("=", 2) match
              case Array(n, v) => pkgs += n -> v
              case other       => pkgs += other.mkString -> "1.0-1"
          case AptRemove(n)       => pkgs -= unq(n)
          case Systemctl(verb, u) =>
            val (e, a) = units.getOrElse(unq(u), ("not-found", "inactive"))
            if e == "not-found" then
              throw new RuntimeException(s"no unit ${unq(u)}")
            units += unq(u) -> (verb match
              case "enable"            => ("enabled", a)
              case "disable"           => ("disabled", a)
              case "start" | "restart" => (e, "active")
              case "stop"              => (e, "inactive")
              case _                   => (e, a))
          case UserAdd(flags, n) =>
            val name = unq(n)
            users += name -> Observed.Account(
              flag(flags, "-u").flatMap(_.toIntOption).getOrElse(1001),
              flag(flags, "-g").getOrElse(name),
              flag(flags, "-G").fold(List.empty[String])(_.split(",").toList),
              flag(flags, "-d").getOrElse(s"/home/$name"),
              flag(flags, "-s").getOrElse("/bin/sh")
            )
          case UserMod(flags, n) =>
            users = users.updatedWith(unq(n))(_.map { a =>
              a.copy(
                shell = flag(flags, "-s").getOrElse(a.shell),
                groups = a.groups ++ flag(flags, "-a -G")
                  .fold(List.empty[String])(_.split(",").toList)
              )
            })
          case UserDel(n)         => users -= unq(n)
          case GroupAdd(flags, n) =>
            groupsDb += unq(n) -> flag(flags, "-g")
              .flatMap(_.toIntOption)
              .getOrElse(1001)
          case GroupDel(n) => groupsDb -= unq(n)
          case _           => () // a command: recorded in `ran`
        }
      }

  // A run's report and the lines it printed.
  private final case class Ran(report: ApplyReport, lines: Vector[String])

  private def applyTo(
      t: ApplyTarget,
      rs: List[ApplyResource],
      check: Boolean = false,
      stop: Boolean = false
  ): Ran =
    (for
      lines <- Ref.of[IO, Vector[String]](Vector.empty)
      p <- Apply.plan("t", rs)
      r <- Apply.run(p, t, check, s => lines.update(_ :+ s), stop)
      ls <- lines.get
    yield Ran(r, ls)).unsafeRunSync()

  private def outcome(r: ApplyReport, id: String): Option[ApplyOutcome] =
    r.results.find(_.id == id).map(_.outcome)

  private def problems(rs: List[ApplyResource]): List[String] =
    ApplyPlan("t", rs).left.getOrElse(Nil)

  private def planChecks(): Unit =
    val restart = command("restart", "systemctl restart x", onChangeOnly = true)
    check(
      "a good description has no problems",
      problems(List(file("/etc/x", "x").notifies(restart), restart)).isEmpty,
      problems(List(file("/etc/x", "x").notifies(restart), restart)).toString
    )
    check(
      "a name used twice",
      problems(List(file("/etc/x", "a"), file("/etc/x", "b")))
        .exists(_.contains("file[/etc/x] is described 2 times"))
    )
    check(
      "a relative path",
      problems(List(file("etc/x", "a"))).exists(_.contains("must be absolute"))
    )
    check(
      "a bad mode",
      problems(List(file("/etc/x", "a", mode = "0999")))
        .exists(_.contains("not an octal mode"))
    )
    check(
      "an unguarded command",
      problems(List(command("go", "true")))
        .exists(_.contains("would run every time"))
    )
    check(
      "two guards",
      problems(List(command("go", "true", onlyIf = "a", unless = "b")))
        .exists(_.contains("one of onlyIf"))
    )
    check(
      "a gate with no guard",
      problems(List(gate("g"))).exists(_.contains("a gate needs onlyIf")),
      problems(List(gate("g"))).toString
    )
    check(
      "a gate with a guard, and a file after it, is a good description",
      problems(
        List(
          gate("g", onlyIf = "test -e /x"),
          file("/etc/x", "a").afterIds("command[g]")
        )
      ).isEmpty
    )
    check(
      "after something not described",
      problems(List(file("/etc/x", "a").afterIds("file[/nope]")))
        .exists(_.contains("which is not described"))
    )
    check(
      "notifying a file",
      problems(List(file("/a", "a").notifiesIds("file[/b]"), file("/b", "b")))
        .exists(_.contains("not a service or an onChangeOnly command"))
    )
    check(
      "onChangeOnly with nothing notifying it",
      problems(List(restart)).exists(_.contains("nothing notifies it"))
    )
    val a = file("/a", "a")
    val b = file("/b", "b").after(a)
    check(
      "a cycle",
      problems(List(a.afterIds("file[/b]"), b))
        .exists(_.contains("wait for each other"))
    )
    // Order: declaration order, except what `after` and notification require.
    val plan = ApplyPlan(
      "t",
      List(
        restart,
        file("/z", "z").after(file("/y", "y")),
        file("/y", "y"),
        file("/x", "x").notifies(restart)
      )
    )
    check(
      "order: declaration order unless after/notify say otherwise",
      plan.toOption
        .map(p => p.order.map(p.resources(_).id).toList)
        .contains(List("file[/y]", "file[/z]", "file[/x]", "command[restart]")),
      plan.toString
    )

  private def runChecks(): Unit =
    val clean = command("clean", "dnf clean metadata -q", onChangeOnly = true)
    def desc = List(
      directory("/etc/app", mode = "0750"),
      file("/etc/app/app.conf", "a = 1\nb = 2\n", mode = "0640")
        .after(directory("/etc/app"))
        .notifies(clean),
      symlink("/etc/app/current", "/etc/app/app.conf"),
      clean
    )
    val n = new FakeNode(Map.empty)
    val ranFirst = applyTo(n, desc)
    val first = ranFirst.report
    val lines1 = ranFirst.lines
    check(
      "first run: everything changed",
      first.results.forall(_.changed) && !first.failed,
      first.toString
    )
    check(
      "first run: one read, then each resource again once something changed",
      n.observed == 3,
      n.observed.toString
    )
    check(
      "first run: the directory got its mode",
      n.fs.get("/etc/app").contains(Entry.D(0x1e8, "root", "root")),
      n.fs.toString
    )
    check(
      "first run: the notified command ran last",
      n.ran.lastOption.exists(_.contains("dnf clean")),
      n.ran.toString
    )
    check(
      "first run: the plan line names who notified",
      lines1.exists(l =>
        l.contains("command[clean]") && l.contains(
          "ran (notified by file[/etc/app/app.conf])"
        )
      ),
      lines1.mkString("\n")
    )
    check(
      "first run: summary",
      lines1.lastOption.contains("4 changed, 0 unchanged"),
      lines1.lastOption.toString
    )

    n.ran = Vector.empty
    val ranSecond = applyTo(n, desc)
    val second = ranSecond.report
    val lines2 = ranSecond.lines
    check(
      "second run: nothing changed",
      !second.changed && n.ran.isEmpty,
      second.toString + n.ran
    )
    check(
      "second run: the command was not notified",
      outcome(second, "command[clean]").contains(ApplyOutcome.NotNotified)
    )
    check(
      "second run: summary",
      lines2.lastOption.contains("0 changed, 4 unchanged"),
      lines2.lastOption.toString
    )

    // A changed content: check mode shows it and changes nothing.
    val changed = desc.updated(
      1,
      file("/etc/app/app.conf", "a = 1\nb = 3\n", mode = "0640")
        .after(directory("/etc/app"))
        .notifies(clean)
    )
    val before = n.fs
    val ranPlan = applyTo(n, changed, check = true)
    val plan = ranPlan.report
    val lines3 = ranPlan.lines
    check(
      "check: nothing changed on the node",
      n.fs == before && n.ran.isEmpty,
      n.ran.toString
    )
    check(
      "check: the file would change",
      outcome(plan, "file[/etc/app/app.conf]").exists(
        _.isInstanceOf[ApplyOutcome.WouldChange]
      )
    )
    check(
      "check: the command would run",
      lines3.exists(
        _.contains("would run (notified by file[/etc/app/app.conf])")
      ),
      lines3.mkString("\n")
    )
    check(
      "check: a diff of the content",
      lines3.contains("  -b = 2") && lines3.contains("  +b = 3"),
      lines3.mkString("\n")
    )
    check(
      "check: summary",
      lines3.lastOption.contains(
        "2 to change, 2 unchanged (check: nothing changed)"
      ),
      lines3.lastOption.toString
    )

    // Only the mode differs: chmod, not a rewrite.
    n.fs = n.fs.updated(
      "/etc/app/app.conf",
      Entry.F("a = 1\nb = 2\n", 0x1a4, "root", "root")
    )
    n.ran = Vector.empty
    val modeOnly = applyTo(n, desc).report
    check(
      "mode only: chmod, not a write",
      n.ran.exists(_.contains("chmod 0640")) && !n.ran.exists(
        _.startsWith("write")
      ),
      n.ran.toString
    )
    check(
      "mode only: says what",
      outcome(modeOnly, "file[/etc/app/app.conf]").contains(
        ApplyOutcome.Changed(List("mode 0644 -> 0640"), Nil)
      ),
      modeOnly.toString
    )

    // seedFile: written when missing, never replaced.
    val seedNew = new FakeNode(Map.empty)
    applyTo(
      seedNew,
      List(seedFile("/etc/app/list.txt", "a\nb\n", mode = "0644"))
    )
    check(
      "seedFile: written when missing",
      seedNew.ran.contains("write /etc/app/list.txt"),
      seedNew.ran.toString
    )
    val seedOld = new FakeNode(
      Map("/etc/app/list.txt" -> Entry.F("mine\n", 0x1a4, "root", "root"))
    )
    val seedKept = applyTo(
      seedOld,
      List(seedFile("/etc/app/list.txt", "a\nb\n", mode = "0644"))
    ).report
    check(
      "seedFile: an existing file's content is left alone",
      !seedOld.ran.exists(_.startsWith("write")) &&
        outcome(seedKept, "file[/etc/app/list.txt]").exists(
          _.isInstanceOf[ApplyOutcome.Unchanged]
        ),
      seedOld.ran.toString
    )

    // A secret is never shown.
    val sn = new FakeNode(
      Map("/etc/key" -> Entry.F("old secret", 0x180, "root", "root"))
    )
    val slines = applyTo(
      sn,
      List(secretFile("/etc/key", new Secret("new secret"))),
      check = true
    ).lines
    check(
      "secret: content not shown",
      slines.exists(_.contains("content (secret: not shown)")) && !slines
        .exists(l => l.contains("new secret") || l.contains("old secret")),
      slines.mkString("\n")
    )

    // A template that holds a secret: no diff, so the old value (no longer registered once rotated) is not printed.
    val tplSecretNode = new FakeNode(
      Map("/etc/db.cnf" -> Entry.F("pw=oldpassword1\n", 0x180, "root", "root"))
    )
    val tplSecretLines = applyTo(
      tplSecretNode,
      List(
        fileTemplate(
          "/etc/db.cnf",
          "pw=newpassword2\n",
          mode = "0600",
          secret = true
        )
      ),
      check = true
    ).lines
    check(
      "secret template: content changed, neither password shown",
      tplSecretLines.exists(
        _.contains("content (secret: not shown)")
      ) && !tplSecretLines
        .exists(l => l.contains("newpassword2") || l.contains("oldpassword1")),
      tplSecretLines.mkString("\n")
    )
    val tplPlainNode = new FakeNode(
      Map("/etc/db.cnf" -> Entry.F("pw=oldpassword1\n", 0x180, "root", "root"))
    )
    val tplPlainLines = applyTo(
      tplPlainNode,
      List(fileTemplate("/etc/db.cnf", "pw=newpassword2\n", mode = "0600")),
      check = true
    ).lines
    check(
      "plain template: the diff is still shown",
      tplPlainLines.exists(_.contains("oldpassword1")),
      tplPlainLines.mkString("\n")
    )

    // Guards.
    val gn = new FakeNode(
      Map("/opt/done" -> Entry.F("", 0x1a4, "root", "root")),
      guards = Map("test -e /x" -> false)
    )
    val guarded = applyTo(
      gn,
      List(
        command("only if", "echo a", onlyIf = "test -e /x"),
        command("creates", "echo b", creates = "/opt/done"),
        command("unless", "echo c", unless = "test -e /x")
      )
    ).report
    check(
      "guards: onlyIf false and creates existing leave it unchanged",
      outcome(guarded, "command[only if]").exists(
        _.isInstanceOf[ApplyOutcome.Unchanged]
      ) && outcome(guarded, "command[creates]").exists(
        _.isInstanceOf[ApplyOutcome.Unchanged]
      ),
      guarded.toString
    )
    check(
      "guards: unless false runs it",
      outcome(guarded, "command[unless]").exists(
        _.isInstanceOf[ApplyOutcome.Changed]
      ) && gn.ran.exists(_.contains("echo c")),
      gn.ran.toString
    )

    // Gates: what comes after a gate that answers no is skipped, the rest runs.
    val yesNode = new FakeNode(Map.empty, guards = Map("is-resolved" -> true))
    val yes = applyTo(
      yesNode,
      List(
        gate("resolved", onlyIf = "is-resolved"),
        file("/etc/resolved.conf", "a").afterIds("command[resolved]")
      )
    ).report
    check(
      "gate: a yes leaves the gate unchanged and applies what follows",
      outcome(yes, "command[resolved]").contains(ApplyOutcome.Unchanged(""))
        && outcome(yes, "file[/etc/resolved.conf]").exists(
          _.isInstanceOf[ApplyOutcome.Changed]
        ) && yesNode.fs.contains("/etc/resolved.conf")
        && yesNode.ran == Vector("write /etc/resolved.conf"),
      yes.toString + yesNode.ran.toString
    )
    val noNode = new FakeNode(Map.empty, guards = Map("is-resolved" -> false))
    val unitRestart = service("resolved", Some(false), Some(true))
    val no = applyTo(
      noNode,
      List(
        gate("resolved", onlyIf = "is-resolved"),
        file("/etc/resolved.conf", "a")
          .afterIds("command[resolved]")
          .notifies(unitRestart),
        unitRestart,
        file("/etc/always.conf", "b")
      )
    )
    check(
      "gate: a no skips the gate and what follows it, and what it notifies",
      outcome(no.report, "command[resolved]").contains(
        ApplyOutcome.Skipped("not for this node (guard says no)")
      ) && outcome(no.report, "file[/etc/resolved.conf]").contains(
        ApplyOutcome.Skipped("command[resolved] was skipped")
      ) && outcome(no.report, "service[resolved]").contains(
        ApplyOutcome.Skipped("file[/etc/resolved.conf] was skipped")
      ),
      no.report.toString
    )
    check(
      "gate: a no changes nothing, the rest still runs, and it is not a failure",
      !noNode.fs.contains("/etc/resolved.conf") && noNode.fs.contains(
        "/etc/always.conf"
      ) && !no.report.failed
        && noNode.ran == Vector("write /etc/always.conf")
        && no.lines.lastOption.contains("1 changed, 0 unchanged, 3 skipped"),
      no.lines.mkString("\n")
    )
    val unlessNode =
      new FakeNode(Map.empty, guards = Map("has-unit" -> true))
    val unlessRun = applyTo(
      unlessNode,
      List(
        gate("no unit", unless = "has-unit"),
        file("/etc/static.conf", "s").afterIds("command[no unit]")
      )
    ).report
    check(
      "gate: unless true (the test passes) is a no",
      outcome(unlessRun, "file[/etc/static.conf]").contains(
        ApplyOutcome.Skipped("command[no unit] was skipped")
      ) && !unlessNode.fs.contains("/etc/static.conf"),
      unlessRun.toString
    )
    val checkRun = applyTo(
      new FakeNode(Map.empty, guards = Map("is-resolved" -> false)),
      List(
        gate("resolved", onlyIf = "is-resolved"),
        file("/etc/resolved.conf", "a").afterIds("command[resolved]")
      ),
      check = true
    ).report
    check(
      "gate: with check, a no also skips what follows",
      outcome(checkRun, "file[/etc/resolved.conf]").contains(
        ApplyOutcome.Skipped("command[resolved] was skipped")
      ),
      checkRun.toString
    )

    // Failures: a directory where a file should be; what comes after it is skipped, the rest runs.
    val restart =
      command("restart", "systemctl restart app", onChangeOnly = true)
    val fn = new FakeNode(
      Map("/etc/app.conf" -> Entry.D(0x1ed, "root", "root"))
    )
    val ranFailed = applyTo(
      fn,
      List(
        file("/etc/app.conf", "x").notifies(restart),
        file("/etc/other", "y").afterIds("file[/etc/app.conf]"),
        file("/etc/third", "z"),
        restart
      )
    )
    val failed = ranFailed.report
    val flines = ranFailed.lines
    check(
      "failure: the file fails",
      outcome(failed, "file[/etc/app.conf]").exists(
        _.isInstanceOf[ApplyOutcome.Failed]
      ) && failed.failed,
      failed.toString
    )
    check(
      "failure: what comes after it is skipped",
      outcome(failed, "file[/etc/other]").contains(
        ApplyOutcome.Skipped("file[/etc/app.conf] failed")
      ),
      failed.toString
    )
    check(
      "failure: what it notifies is skipped",
      outcome(failed, "command[restart]").contains(
        ApplyOutcome.Skipped("file[/etc/app.conf] failed")
      ),
      failed.toString
    )
    check(
      "failure: the rest still runs",
      outcome(failed, "file[/etc/third]").exists(
        _.isInstanceOf[ApplyOutcome.Changed]
      ),
      failed.toString
    )
    check(
      "failure: summary counts it",
      flines.lastOption.contains("1 changed, 0 unchanged, 2 skipped, 1 failed"),
      flines.lastOption.toString
    )
    val sn2 = new FakeNode(
      Map("/etc/app.conf" -> Entry.D(0x1ed, "root", "root"))
    )
    val stopped = applyTo(
      sn2,
      List(file("/etc/app.conf", "x"), file("/etc/third", "z")),
      stop = true
    ).report
    check(
      "stop on failure: the rest is skipped",
      outcome(stopped, "file[/etc/third]").contains(
        ApplyOutcome.Skipped("stopped after file[/etc/app.conf] failed")
      ),
      stopped.toString
    )

    // A change that fails.
    val cn = new FakeNode(Map.empty, failing = Set("command[boom]"))
    val boom = applyTo(
      cn,
      List(
        command("boom", "false", creates = "/nope"),
        file("/after", "x").afterIds("command[boom]")
      )
    ).report
    check(
      "a failing change: failed, and what follows skipped",
      outcome(boom, "command[boom]").exists(
        _.isInstanceOf[ApplyOutcome.Failed]
      ) && outcome(boom, "file[/after]").exists(
        _.isInstanceOf[ApplyOutcome.Skipped]
      ),
      boom.toString
    )

    // Removal.
    val rn = new FakeNode(
      Map(
        "/old" -> Entry.F("x", 0x1a4, "root", "root"),
        "/oldlink" -> Entry.L("/x"),
        "/olddir" -> Entry.D(0x1ed, "root", "root")
      )
    )
    val removed = applyTo(
      rn,
      List(
        absentFile("/old"),
        absentSymlink("/oldlink"),
        absentDirectory("/olddir"),
        absentFile("/never")
      )
    ).report
    check(
      "removal: removed, and absent left alone",
      rn.fs.isEmpty && outcome(removed, "file[/never]").exists(
        _.isInstanceOf[ApplyOutcome.Unchanged]
      ),
      rn.fs.toString + removed
    )
    check(
      "removal: a directory is not removed as a file",
      applyTo(
        new FakeNode(Map("/d" -> Entry.D(0x1ed, "r", "r"))),
        List(absentFile("/d"))
      ).report.failed
    )

    // A template source is rendered with its vars.
    val tn = new FakeNode(Map.empty)
    applyTo(tn, List(fileFrom("/etc/t", "t.mustache", Map("name" -> "tst8"))))
    check(
      "fileFrom: rendered with vars",
      tn.fs.get("/etc/t").exists {
        case Entry.F(t, _, _, _) => t == "source t.mustache for tst8";
        case _                   => false
      },
      tn.fs.toString
    )

    // Inline template text is rendered with the node's vars, then compared as
    // content, so a second run changes nothing.
    val tt = new FakeNode(Map.empty)
    val tplPlan = List(
      fileTemplate(
        "/etc/k.conf",
        "iface {{default_interface}} on {{node}} peer {{peer}}",
        Map("peer" -> "10.0.0.4"),
        mode = "0644"
      )
    )
    val tplFirst = applyTo(tt, tplPlan)
    check(
      "fileTemplate: rendered with the node's vars",
      tt.fs.get("/etc/k.conf").exists {
        case Entry.F(t, _, _, _) => t == "iface eth9 on fake peer 10.0.0.4"
        case _                   => false
      },
      tt.fs.toString
    )
    check("fileTemplate: first run changed", tplFirst.report.changed)
    check(
      "fileTemplate: second run changed nothing",
      !applyTo(tt, tplPlan).report.changed
    )

  // A file changes and the service it restarts is skipped because a step before the service fails:
  // the restart is owed, kept, and delivered by the next run although the file no longer differs.
  private def owedChecks(): Unit =
    def desc(conf: String) =
      val prep = command("prep", "prep-script", unless = "prep-done")
      List(
        file("/etc/app.conf", conf).notifiesIds("service[app.service]"),
        prep,
        service("app.service").after(prep)
      )
    val n = new FakeNode(
      Map.empty,
      failing = Set("command[prep]"),
      units = Map("app.service" -> ("enabled", "active"))
    )
    val first = applyTo(n, desc("a\n"))
    check(
      "owed: the service is skipped when its step fails",
      outcome(first.report, "service[app.service]").contains(
        ApplyOutcome.Skipped("command[prep] failed")
      ),
      first.lines.mkString("\n")
    )
    check(
      "owed: the skipped restart is kept and said",
      n.owed == Set("service[app.service]") && first.lines.exists(
        _.contains("still owed a notification")
      ),
      n.owed.toString + first.lines.mkString("\n")
    )
    n.failing = Set.empty
    val keptBefore = n.kept
    val planned = applyTo(n, desc("a\n"), check = true)
    check(
      "owed: check says who notifies and records nothing",
      planned.lines.exists(l =>
        l.contains("service[app.service]") && l.contains(
          "restarted (notified by an earlier run)"
        )
      ) && n.kept == keptBefore && n.owed == Set("service[app.service]"),
      planned.lines.mkString("\n")
    )
    n.ran = Vector.empty
    val third = applyTo(n, desc("a\n"))
    check(
      "owed: the next run restarts it, though the file is unchanged",
      outcome(third.report, "file[/etc/app.conf]").exists(
        _.isInstanceOf[ApplyOutcome.Unchanged]
      ) && third.lines.exists(l =>
        l.contains("service[app.service]") && l.contains(
          "restarted (notified by an earlier run)"
        )
      ) && n.ran.exists(_.contains("systemctl restart 'app.service'")),
      third.lines.mkString("\n") + n.ran
    )
    check("owed: and the record is cleared", n.owed.isEmpty, n.owed.toString)
    n.ran = Vector.empty
    val fourth = applyTo(n, desc("a\n"))
    check(
      "owed: after that nothing is restarted",
      !n.ran.exists(_.contains("systemctl restart")) && !fourth.lines.exists(
        _.contains("restarted")
      ),
      fourth.lines.mkString("\n") + n.ran
    )

  private def kindChecks(): Unit =
    // Plans.
    check(
      "a bad package name",
      problems(List(pkg("no spaces"))).exists(_.contains("not a package name"))
    )
    check(
      "a bad user name",
      problems(List(user("Bad Name"))).exists(_.contains("not a user name"))
    )
    check(
      "a service with nothing to do",
      problems(List(service("x.service", enabled = None, running = None)))
        .exists(_.contains("says nothing about it"))
    )
    check(
      "a service may be notified",
      problems(
        List(
          file("/etc/x", "x").notifiesIds("service[x.service]"),
          service("x.service")
        )
      ).isEmpty
    )
    val implied = ApplyPlan(
      "t",
      List(
        file("/srv/f", "x", owner = "app", group = "app"),
        user("app", group = "app"),
        group("app")
      )
    )
    check(
      "order: a group before its users, a user before the files it owns",
      implied.toOption
        .map(p => p.order.map(p.resources(_).id).toList)
        .contains(List("group[app]", "user[app]", "file[/srv/f]")),
      implied.toString
    )

    // A package, its config, its service, restarted on a config change.
    def desc(conf: String) = List(
      group("app", gid = 990, system = true),
      user(
        "app",
        group = "app",
        groups = List("adm"),
        shell = "/usr/sbin/nologin",
        system = true
      ),
      pkg("app-server", updateCache = true),
      file("/etc/app.conf", conf, owner = "app")
        .after(pkg("app-server"))
        .notifiesIds("service[app.service]"),
      service("app.service").after(pkg("app-server"))
    )
    val n = new FakeNode(
      Map.empty,
      users = Map(
        "root" -> Observed.Account(0, "root", Nil, "/root", "/bin/bash")
      )
    )
    val planned = applyTo(n, desc("a\n"), check = true)
    check(
      "kinds check: all would change",
      planned.report.results.forall(_.changed),
      planned.lines.mkString("\n")
    )
    check(
      "kinds check: a unit that a package will bring",
      planned.lines.exists(l =>
        l.contains("service[app.service]") && l.contains(
          "the unit does not exist yet"
        )
      ),
      planned.lines.mkString("\n")
    )
    // Installing the package brings its unit, disabled and stopped.
    val withUnit = new FakeNode(Map.empty) {
      override def shell(
          label: String,
          script: String,
          timeout: Int
      ): IO[Unit] =
        super.shell(label, script, timeout) >> IO {
          if script.contains("apt-get install") then
            units += "app.service" -> ("disabled", "inactive")
        }
    }
    val first = applyTo(withUnit, desc("a\n"))
    check(
      "kinds first run: nothing failed",
      !first.report.failed,
      first.lines.mkString("\n")
    )
    check(
      "kinds first run: group then user",
      withUnit.groupsDb.get("app").contains(990) && withUnit.users
        .get("app")
        .exists(a => a.group == "app" && a.groups == List("adm")),
      withUnit.users.toString
    )
    check(
      "kinds first run: apt-get update then install",
      withUnit.ran.exists(r =>
        r.contains("apt-get update -q && ") && r.contains("'app-server'")
      ),
      withUnit.ran.toString
    )
    check(
      "kinds first run: the service enabled and started, not restarted",
      withUnit.units
        .get("app.service")
        .contains(("enabled", "active")) && first.lines.exists(l =>
        l.contains("service[app.service]") && l.contains(
          "enabled, started"
        ) && !l.contains("restarted")
      ),
      first.lines.mkString("\n")
    )
    withUnit.ran = Vector.empty
    val second = applyTo(withUnit, desc("a\n"))
    check(
      "kinds second run: nothing changed",
      !second.report.changed && withUnit.ran.isEmpty,
      second.lines.mkString("\n") + withUnit.ran
    )
    val third = applyTo(withUnit, desc("b\n"))
    check(
      "kinds config change: restarted",
      third.lines.exists(
        _.contains("restarted (notified by file[/etc/app.conf])")
      ) && withUnit.ran.exists(_.contains("systemctl restart 'app.service'")),
      third.lines.mkString("\n")
    )
    val pinned = applyTo(
      withUnit,
      List(pkg("app-server", version = "2.0-1")),
      check = true
    )
    check(
      "a version differs",
      pinned.lines.exists(_.contains("version 1.0-1 -> 2.0-1")),
      pinned.lines.mkString("\n")
    )
    check(
      "a version without its release matches",
      Apply.versionMatches("2.0-1.el9", "2.0") && !Apply.versionMatches(
        "2.01",
        "2.0"
      )
    )
    val more =
      applyTo(withUnit, List(user("app", groups = List("adm", "ceph"))))
    check(
      "supplementary groups are added, not replaced",
      withUnit.users
        .get("app")
        .exists(_.groups == List("adm", "ceph")) && more.lines.exists(
        _.contains("added to ceph")
      ),
      more.lines.mkString("\n")
    )
    val gone = applyTo(
      withUnit,
      List(
        service("app.service", enabled = Some(false), running = Some(false)),
        absentPkg("app-server"),
        absentUser("app"),
        absentGroup("app")
      )
    )
    check(
      "removal of the four kinds",
      withUnit.units
        .get("app.service")
        .contains(
          ("disabled", "inactive")
        ) && withUnit.pkgs.isEmpty && withUnit.users.isEmpty && withUnit.groupsDb.isEmpty,
      gone.lines.mkString("\n")
    )
    val masked = new FakeNode(
      Map.empty,
      units = Map("m.service" -> ("masked", "inactive"))
    )
    check(
      "a masked unit fails",
      applyTo(masked, List(service("m.service"))).report.failures
        .exists(_.contains("masked"))
    )
    val missing = new FakeNode(Map.empty)
    check(
      "a unit that does not exist fails in a real run",
      applyTo(missing, List(service("none.service"))).report.failures
        .exists(_.contains("no such unit"))
    )

  private def newKindChecks(): Unit =
    check(
      "new kinds: a good description has no problems",
      problems(
        List(
          kernelModule("br_netfilter"),
          sysctl("net.bridge.bridge-nf-call-iptables", "1")
            .afterIds("kernel_module[br_netfilter]"),
          lineInFile(
            "/etc/ssh/sshd_config",
            "PermitRootLogin no",
            "^PermitRootLogin"
          ),
          user("alice"),
          authorizedKey("alice", "ssh-ed25519 AAAAC3Nza alice@x"),
          mount("/mnt/data", "UUID=abc", "ext4")
        )
      ).isEmpty
    )
    check(
      "new kinds: removing a key, then its user and group, is a valid order", {
        val key = absentAuthorizedKey("alice", "ssh-ed25519 AAAAC3Nza alice@x")
        val gone = absentUser("alice").after(key)
        problems(List(key, gone, absentGroup("alice").after(gone))).isEmpty
      }
    )
    check(
      "new kinds: bad sysctl key, module, path, key and mount are named",
      problems(
        List(
          sysctl("bad key", "1"),
          sysctl("net.x", ""),
          kernelModule("a b"),
          lineInFile("relative", "x"),
          lineInFile("/etc/x", "a\nb"),
          authorizedKey("alice", "justonefield"),
          mount("/mnt/x", "", "ext4"),
          mount("/mnt/y", "/dev/sdb 1", "ext4")
        )
      ).size >= 8
    )
    val parsed = yaml(
      """name: kinds
        |resources:
        |  - kernel_module: br_netfilter
        |  - sysctl: net.ipv4.ip_forward
        |    value: 1
        |    requires: ["kernel_module[br_netfilter]"]
        |  - line: "PermitRootLogin no"
        |    path: /etc/ssh/sshd_config
        |    match: "^#?PermitRootLogin"
        |  - line: "old"
        |    path: /etc/x
        |    state: absent
        |  - user: alice
        |  - authorized_key: alice
        |    key: ssh-ed25519 AAAAC3Nza alice@x
        |  - mount: /mnt/data
        |    device: UUID=abc
        |    fstype: ext4
        |    options: noatime
        |    mounted: any
        |  - mount: /mnt/old
        |    state: absent
        |""".stripMargin
    )
    check(
      "new kinds: YAML reads them",
      parsed.map(_.resources.map(_.id)) == Right(
        List(
          "kernel_module[br_netfilter]",
          "sysctl[net.ipv4.ip_forward]",
          "line[/etc/ssh/sshd_config: PermitRootLogin no]",
          "line[/etc/x: old]",
          "user[alice]",
          "authorized_key[alice: ssh-ed25519 ...AAAC3Nza alice@x]",
          "mount[/mnt/data]",
          "mount[/mnt/old]"
        )
      ),
      parsed.toString
    )
    check(
      "new kinds: YAML mount options and mounted: any",
      parsed.exists(
        _.resources.contains(
          ApplyResource.Mount(
            "/mnt/data",
            "UUID=abc",
            "ext4",
            "noatime",
            None,
            present = true
          )
        )
      )
    )
    check(
      "new kinds: sysctl in YAML needs a value; state absent is refused",
      yamlError("name: x\nresources:\n  - sysctl: a.b\n").contains("value") &&
        yamlError(
          "name: x\nresources:\n  - sysctl: a.b\n    value: 1\n    state: absent\n"
        ).contains("absent") &&
        yamlError("name: x\nresources:\n  - line: x\n").contains("path")
    )

  private def yaml(text: String): Either[String, ApplyDescription] =
    io.circe.yaml.parser
      .parse(text)
      .left
      .map(_.getMessage)
      .flatMap(ApplyYaml.decode)

  private def yamlError(text: String): String = yaml(text).left.getOrElse("")

  private def yamlChecks(): Unit =
    val full = yaml(
      """name: all-kinds
        |nodes: [tst5, tst6]
        |resources:
        |  - file: /etc/a.conf
        |    content: "a = 1\n"
        |    mode: "0640"
        |    owner: app
        |    group: app
        |    notify: ["service[app.service]"]
        |  - file: /etc/b.conf
        |    source: files/b.conf.mustache
        |    vars: {port: 8080}
        |  - file: /etc/old
        |    state: absent
        |  - directory: /srv/app
        |    mode: "0750"
        |  - symlink: /srv/current
        |    target: /srv/app
        |  - package: app-server
        |    version: 2.0
        |    update_cache: true
        |  - package: telnet
        |    state: absent
        |  - service: app.service
        |    running: any
        |  - user: app
        |    group: app
        |    groups: [adm]
        |    system: true
        |  - group: app
        |    gid: 990
        |  - command: reload
        |    run: systemctl daemon-reload
        |    unless: test -e /x
        |    requires: ["file[/etc/a.conf]", "directory[/srv/app]"]
        |""".stripMargin
    )
    val expected = List(
      file(
        "/etc/a.conf",
        "a = 1\n",
        mode = "0640",
        owner = "app",
        group = "app"
      ).notifiesIds("service[app.service]"),
      fileFrom("/etc/b.conf", "files/b.conf.mustache", Map("port" -> "8080")),
      absentFile("/etc/old"),
      directory("/srv/app", mode = "0750"),
      symlink("/srv/current", "/srv/app"),
      pkg("app-server", version = "2.0", updateCache = true),
      absentPkg("telnet"),
      service("app.service", running = None),
      user("app", group = "app", groups = List("adm"), system = true),
      group("app", gid = 990),
      command("reload", "systemctl daemon-reload", unless = "test -e /x")
        .afterIds("file[/etc/a.conf]", "directory[/srv/app]")
    )
    check(
      "yaml: every kind reads into the same resources as Scala",
      full.map(_.resources) == Right(expected),
      full.toString
    )
    check(
      "yaml: name and nodes",
      full.exists(d =>
        d.name == "all-kinds" && d.nodes == List("tst5", "tst6")
      ),
      full.toString
    )
    check(
      "yaml: the description is a valid plan",
      full.toOption.exists(d => ApplyPlan(d.name, d.resources).isRight),
      full.map(d => ApplyPlan(d.name, d.resources)).toString
    )
    check(
      "yaml: group as an option is not a second kind",
      yaml("name: x\nresources:\n  - directory: /d\n    group: app\n").isRight
    )
    check(
      "yaml: an unknown option",
      yamlError(
        "name: x\nresources:\n  - file: /a\n    content: x\n    mod: \"0644\"\n"
      ).contains("unknown option(s) mod")
    )
    check(
      "yaml: two kinds",
      yamlError("name: x\nresources:\n  - file: /a\n    package: b\n").contains(
        "more than one kind"
      )
    )
    check(
      "yaml: no kind",
      yamlError("name: x\nresources:\n  - path: /a\n").contains("no kind")
    )
    check(
      "yaml: an unquoted mode",
      yamlError(
        "name: x\nresources:\n  - file: /a\n    content: x\n    mode: 0644\n"
      ).contains("quote it")
    )
    check(
      "yaml: content and source",
      yamlError(
        "name: x\nresources:\n  - file: /a\n    content: x\n    source: y\n"
      ).contains("not both")
    )
    check(
      "yaml: absent with options",
      yamlError(
        "name: x\nresources:\n  - file: /a\n    state: absent\n    mode: \"0644\"\n"
      ).contains("takes no mode")
    )
    check(
      "yaml: a bad state",
      yamlError("name: x\nresources:\n  - file: /a\n    state: gone\n")
        .contains("present or absent")
    )
    check(
      "yaml: an unknown top-level key",
      yamlError("name: x\nresource: []\n").contains("unknown key(s) resource")
    )
    check(
      "yaml: the error names the resource",
      yamlError(
        "name: x\nresources:\n  - file: /a\n    content: x\n  - symlink: /b\n"
      ).startsWith("resource 2: symlink: target is needed"),
      yamlError(
        "name: x\nresources:\n  - file: /a\n    content: x\n  - symlink: /b\n"
      )
    )
    // The demo descriptions in manifests/ read and plan (sbt may run this from the repository or from orchestrator/).
    List("apply_demo.yaml", "apply_demo_remove.yaml").foreach { f =>
      List(s"manifests/$f", s"../manifests/$f").find(p =>
        Files.exists(Paths.get(p))
      ) match
        case None    => check(s"yaml: $f found", false)
        case Some(p) =>
          val d = ApplyYaml.load(p)
          check(
            s"yaml: $f reads and plans",
            d.exists(x => ApplyPlan(x.name, x.resources).isRight),
            d.toString
          )
    }
    // A YAML description applies as the Scala one does.
    val desc = yaml(
      """name: d
        |resources:
        |  - directory: /etc/app
        |  - file: /etc/app/app.conf
        |    content: "x\n"
        |    notify: ["command[clean]"]
        |  - command: clean
        |    run: dnf clean metadata
        |    on_change_only: true
        |""".stripMargin
    ).map(_.resources).getOrElse(Nil)
    val n = new FakeNode(Map.empty)
    val first = applyTo(n, desc).report
    val second = applyTo(n, desc).report
    check(
      "yaml: applied, then unchanged",
      desc.size == 3 && first.results.forall(_.changed) && !second.changed,
      first.toString + second
    )

  private def totalChecks(): Unit =
    def report(node: String, o: ApplyOutcome) =
      ApplyReport(node, "t", check = false, List(ResourceResult("file[/x]", o)))
    val rs = Map(
      "a" -> report("a", ApplyOutcome.Changed(Nil, Nil)),
      "b" -> report("b", ApplyOutcome.Unchanged(""))
    )
    check(
      "total: changed, unchanged, and a node without a report counted as failed",
      OrpheraApply.total(
        List("a", "b", "c"),
        rs,
        check = false
      ) == "All 3 nodes: 1 changed, 1 unchanged, 1 failed (c)",
      OrpheraApply.total(List("a", "b", "c"), rs, check = false)
    )
    check(
      "total: check mode says to change, and no failures part when none failed",
      OrpheraApply.total(
        List("a", "b"),
        rs,
        check = true
      ) == "All 2 nodes: 1 to change, 1 unchanged"
    )

  // ---- a command's output kept as secrets -----------------------------------

  private object CaptureCipher extends Cipher:
    def encrypt(plain: String): Either[String, Array[Byte]] =
      Right(plain.getBytes(StandardCharsets.UTF_8).reverse)
    def decrypt(data: Array[Byte]): Either[String, String] =
      Right(String(data.reverse, StandardCharsets.UTF_8))

  private def captureChecks(): Unit =
    val dir = Files.createTempDirectory("capturecheck")
    val store = new SecretStore(dir.resolve("secrets.age"), CaptureCipher)
    Secrets.useStore(store)
    val key1 = "unseal-key-one-aaaaaaaa"
    val key2 = "unseal-key-two-bbbbbbbb"
    val token = "root-token-cccccccc"
    val json =
      s"""{"unseal_keys_b64":["$key1","$key2"],"root_token":"$token","n":3}"""
    val fields = SecretCapture.Fields(
      List(
        "bao/unseal-1" -> "/unseal_keys_b64/0",
        "bao/unseal-2" -> "/unseal_keys_b64/1",
        "bao/root-token" -> "/root_token"
      )
    )
    check(
      "capture: fields are read by pointer",
      fields.parse(json) == Right(
        Map(
          "bao/unseal-1" -> key1,
          "bao/unseal-2" -> key2,
          "bao/root-token" -> token
        )
      ),
      fields.parse(json).toString
    )
    check(
      "capture: whole output is trimmed",
      SecretCapture.Whole("a/b").parse(s"  $token\n") == Right(
        Map("a/b" -> token)
      )
    )
    val notJson = fields.parse(s"error: $token is wrong")
    check(
      "capture: not JSON is refused without the output",
      notJson.isLeft && !notJson.left.getOrElse("").contains(token),
      notJson.toString
    )
    val missing = SecretCapture
      .Fields(List("x/y" -> "/nothing", "x/z" -> "/n"))
      .parse(json)
    check(
      "capture: a pointer with no text is named, not a value",
      missing.left.exists(m =>
        m.contains("/nothing") && m.contains("/n") && !m.contains(key1)
      ),
      missing.toString
    )
    check(
      "capture: a bad or doubled name is a problem of the plan",
      problems(
        List(command("c", "x", secrets = Some(SecretCapture.Whole("a b"))))
      ).exists(_.contains("secrets:")) &&
        problems(
          List(
            command(
              "c",
              "x",
              secrets = Some(
                SecretCapture.Fields(List("a/b" -> "/x", "a/b" -> "/y"))
              )
            )
          )
        ).exists(_.contains("named twice"))
    )

    final class Capturing(out: String) extends FakeNode(Map.empty):
      override def capture(
          label: String,
          script: String,
          timeout: Int
      ): IO[String] = IO { ran :+= s"capture $label: $script"; out }
    val init = command(
      "init",
      "bao operator init -format=json",
      unless = "u",
      secrets = Some(fields)
    )

    val dry = applyTo(new Capturing(json), List(init), check = true)
    check(
      "capture: a check names the secrets and keeps nothing",
      outcome(dry.report, "command[init]").exists {
        case ApplyOutcome.WouldChange(ch, _) =>
          ch.exists(_.contains("bao/root-token"))
        case _ => false
      } &&
        !dry.report.toString.contains(token) &&
        !dry.lines.exists(l => l.contains(token)) &&
        store.get("bao/root-token") == Right(None),
      dry.report.toString
    )
    val node = new Capturing(json)
    val first = applyTo(node, List(init))
    check(
      "capture: a run stores the secrets",
      outcome(first.report, "command[init]").exists(
        _.isInstanceOf[ApplyOutcome.Changed]
      ) &&
        store.get("bao/unseal-1") == Right(Some(key1)) &&
        store.get("bao/unseal-2") == Right(Some(key2)) &&
        store.get("bao/root-token") == Right(Some(token)),
      first.report.toString
    )
    check(
      "capture: nothing printed holds a value",
      !first.lines.exists(l => l.contains(token) || l.contains(key1)) &&
        !first.report.toString.contains(token),
      first.lines.toString
    )
    val again = new Capturing(json)
    val second = applyTo(again, List(init))
    check(
      "capture: a second run does not run the command",
      outcome(second.report, "command[init]").exists(
        _.isInstanceOf[ApplyOutcome.Failed]
      ) && !again.ran.exists(_.startsWith("capture")),
      second.report.toString
    )
    val replaced = new Capturing(
      json.replace(token, "root-token-dddddddd")
    )
    applyTo(
      replaced,
      List(
        command(
          "init",
          "bao operator init -format=json",
          unless = "u",
          secrets = Some(fields),
          replaceSecrets = true
        )
      )
    )
    check(
      "capture: replaceSecrets replaces",
      store.get("bao/root-token") == Right(Some("root-token-dddddddd"))
    )
    val bad = applyTo(
      new Capturing("  \n"),
      List(
        command(
          "other",
          "x",
          unless = "u",
          secrets = Some(SecretCapture.Whole("other/one")),
          replaceSecrets = true
        )
      )
    )
    check(
      "capture: an empty output stores nothing",
      store.get("other/one") == Right(None) &&
        outcome(bad.report, "command[other]").exists(
          _.isInstanceOf[ApplyOutcome.Failed]
        ),
      bad.report.toString
    )

  private def diffChecks(): Unit =
    val d =
      TextDiff.unified("a\nb\nc\nd\ne\nf\ng\n", "a\nb\nc\nX\ne\nf\ng\n", "/f")
    check(
      "diff: header and the change",
      d.take(2) == List("--- /f (now)", "+++ /f (wanted)") && d.contains(
        "-d"
      ) && d.contains("+X"),
      d.toString
    )
    check(
      "diff: the removed line before the added one",
      d.indexOf("-d") >= 0 && d.indexOf("-d") < d.indexOf("+X"),
      d.toString
    )
    check(
      "diff: two lines of context, not more",
      d.contains(" b") && d.contains(" f") && !d.contains(" a") && !d.contains(
        " g"
      ),
      d.toString
    )

  // ---- the real node side, on this machine ------------------------------

  private def localRunner(
      nt: NamedTask,
      node: Node,
      env: TaskExecutor.Env
  ): IO[Boolean] =
    def ev(kind: Event.Kind, msg: String, exit: Int = 0, ok: Boolean = true) =
      env.output.event(node, nt.name, Event(kind, msg, exit, ok))
    nt.task match
      case Task.RunCommand(command, _, _) =>
        IO.blocking {
          val p =
            new ProcessBuilder(command.asJava).redirectErrorStream(true).start()
          val out =
            new String(p.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
          (out.linesIterator.toList, p.waitFor())
        }.flatMap((out, code) =>
          out.traverse_(l => ev(Event.Kind.OUTPUT, l)) >> ev(
            Event.Kind.RESULT,
            "",
            code,
            code == 0
          ) >>
            IO.raiseWhen(code != 0)(new TaskExecutor.RemoteFailure("FAILED"))
              .as(true)
        )
      case Task.WriteFile(content, dest, _, _, mode) =>
        IO.blocking {
          val path = Paths.get(dest)
          val same = Files.exists(path) && new String(
            Files.readAllBytes(path),
            StandardCharsets.UTF_8
          ) == content
          if !same then
            Files.write(path, content.getBytes(StandardCharsets.UTF_8))
          if mode > 0 then
            Files.setPosixFilePermissions(
              path,
              PosixFilePermissions.fromString(rwx(mode))
            )
          same
        }.flatMap(same =>
          ev(
            Event.Kind.RESULT,
            if same then "Skipped: unchanged" else "",
            0,
            true
          ).as(!same)
        )
      case _ => IO.pure(false)

  private def rwx(mode: Int): String =
    (0 until 9)
      .map(i => if (mode & (1 << (8 - i))) != 0 then "rwx" (i % 3) else '-')
      .mkString

  private def localChecks(): Unit =
    val dir: Path = Files.createTempDirectory("orphera-apply-check")
    val base = dir.toString
    val node = Node("local", "localhost")
    val restart =
      command("touch the marker", s"touch $base/notified", onChangeOnly = true)
    def desc = List(
      directory(s"$base/conf.d", mode = "0750"),
      file(s"$base/conf.d/it's.conf", "x = 1\ny = 2\n", mode = "0640")
        .after(directory(s"$base/conf.d"))
        .notifies(restart),
      symlink(s"$base/current", s"$base/conf.d/it's.conf"),
      command(
        "make the state file",
        s"echo made > $base/state",
        creates = s"$base/state"
      ),
      restart
    )
    def run(rs: List[ApplyResource], check: Boolean): Ran =
      (for
        lines <- Ref.of[IO, Vector[String]](Vector.empty)
        setFacts <- SetFacts.empty
        env = TaskExecutor.Env(
          ClusterContext(Map.empty),
          setFacts,
          TaskExecutor.Output(
            (_, _, _) => IO.unit,
            (_, _, _) => IO.unit,
            (_, _, _) => IO.unit
          ),
          templating = false,
          perform = localRunner,
          // No agent here: ObserveNode and ApplyFiles are unimplemented, so the
          // engine reads and changes the node with scripts, as it does on a
          // Scala agent.
          observe = (_, _) =>
            IO.raiseError(
              _root_.io.grpc.Status.UNIMPLEMENTED.asRuntimeException()
            ),
          applyFiles = (_, _) =>
            IO.raiseError(
              _root_.io.grpc.Status.UNIMPLEMENTED.asRuntimeException()
            ),
          applyAccess = (_, _) =>
            IO.raiseError(
              _root_.io.grpc.Status.UNIMPLEMENTED.asRuntimeException()
            ),
          applySoftware = (_, _) =>
            IO.raiseError(
              _root_.io.grpc.Status.UNIMPLEMENTED.asRuntimeException()
            )
        )
        plan <- Apply.plan("local", rs)
        report <- TaskExecutor.applyOn(
          plan,
          node,
          env,
          check,
          stopOnFailure = false,
          s => lines.update(_ :+ s)
        )
        ls <- lines.get
      yield Ran(report, ls)).unsafeRunSync()

    try
      val planned = run(desc, check = true).report
      check(
        "local check: all would change, nothing made",
        planned.results.count(_.changed) == 5 && !Files.exists(
          Paths.get(s"$base/conf.d")
        ),
        planned.toString
      )
      val ranFirst = run(desc, check = false)
      val first = ranFirst.report
      val l1 = ranFirst.lines
      check("local first run: no failures", !first.failed, l1.mkString("\n"))
      check(
        "local first run: made as described",
        Files.isDirectory(Paths.get(s"$base/conf.d")) &&
          Files.readString(
            Paths.get(s"$base/conf.d/it's.conf")
          ) == "x = 1\ny = 2\n" &&
          Files
            .readSymbolicLink(Paths.get(s"$base/current"))
            .toString == s"$base/conf.d/it's.conf" &&
          Files.exists(Paths.get(s"$base/state")) && Files.exists(
            Paths.get(s"$base/notified")
          ),
        l1.mkString("\n")
      )
      check(
        "local first run: modes",
        PosixFilePermissions.toString(
          Files.getPosixFilePermissions(Paths.get(s"$base/conf.d"))
        ) == "rwxr-x---" &&
          PosixFilePermissions.toString(
            Files.getPosixFilePermissions(Paths.get(s"$base/conf.d/it's.conf"))
          ) == "rw-r-----",
        l1.mkString("\n")
      )
      Files.delete(Paths.get(s"$base/notified"))
      val ranSecond = run(desc, check = false)
      val second = ranSecond.report
      val l2 = ranSecond.lines
      check(
        "local second run: nothing changed (read back by the real observe script)",
        !second.changed && !Files.exists(Paths.get(s"$base/notified")),
        l2.mkString("\n")
      )
      val edited = desc.updated(
        1,
        file(s"$base/conf.d/it's.conf", "x = 1\ny = 3\n", mode = "0640")
          .after(directory(s"$base/conf.d"))
          .notifies(restart)
      )
      val ranDiff = run(edited, check = true)
      val diff = ranDiff.report
      val l3 = ranDiff.lines
      check(
        "local check after an edit: a real diff",
        diff.changed && l3.contains("  -y = 2") && l3.contains("  +y = 3"),
        l3.mkString("\n")
      )
      val clash = List(file(s"$base/conf.d", "not a dir"))
      check(
        "local: a directory where a file is wanted fails",
        run(clash, check = false).report.failed
      )
      // The four kinds, read by the real observe script on this machine (check mode only: nothing changes).
      val kinds = run(
        List(
          pkg("bash"),
          absentPkg("orphera-no-such-package"),
          service("orphera-no-such-unit.service"),
          user("root"),
          absentUser("orphera-nobody"),
          group("root"),
          absentGroup("orphera-nogroup"),
          group("orphera-new-group")
        ),
        check = true
      )
      val kl = kinds.lines.mkString("\n")
      def kindOutcome(id: String) = outcome(kinds.report, id)
      check(
        "local: an installed package (bash) is unchanged",
        kindOutcome("package[bash]").exists(
          _.isInstanceOf[ApplyOutcome.Unchanged]
        ),
        kl
      )
      check(
        "local: an absent package stays absent",
        kindOutcome("package[orphera-no-such-package]").exists(
          _.isInstanceOf[ApplyOutcome.Unchanged]
        ),
        kl
      )
      check(
        "local: a unit that does not exist would change in check mode",
        kindOutcome("service[orphera-no-such-unit.service]").exists(
          _.isInstanceOf[ApplyOutcome.WouldChange]
        ),
        kl
      )
      check(
        "local: root exists",
        kindOutcome("user[root]")
          .exists(_.isInstanceOf[ApplyOutcome.Unchanged]) && kindOutcome(
          "group[root]"
        ).exists(_.isInstanceOf[ApplyOutcome.Unchanged]),
        kl
      )
      check(
        "local: absent user and group",
        kindOutcome("user[orphera-nobody]")
          .exists(_.isInstanceOf[ApplyOutcome.Unchanged]) && kindOutcome(
          "group[orphera-nogroup]"
        ).exists(_.isInstanceOf[ApplyOutcome.Unchanged]),
        kl
      )
      check(
        "local: a new group would be created",
        kindOutcome("group[orphera-new-group]").contains(
          ApplyOutcome.WouldChange(List("created"), Nil)
        ),
        kl
      )

      // Lines and keys, edited by the real scripts on this machine.
      val cfg = s"$base/sshd_config"
      Files.writeString(
        Paths.get(cfg),
        "Port 22\n#PermitRootLogin yes\nPermitRootLogin prohibit-password\nUseDNS yes"
      )
      val wantLine = lineInFile(cfg, "PermitRootLogin no", "^#?PermitRootLogin")
      val lineRun1 = run(List(wantLine), check = true)
      check(
        "local line: check mode would replace and changes nothing",
        lineRun1.report.changed && Files
          .readString(Paths.get(cfg))
          .contains("prohibit-password"),
        lineRun1.lines.mkString("\n")
      )
      val lineRun2 = run(List(wantLine), check = false)
      check(
        "local line: replaces the first match and drops the others",
        !lineRun2.report.failed &&
          Files.readString(
            Paths.get(cfg)
          ) == "Port 22\nPermitRootLogin no\nUseDNS yes\n",
        lineRun2.lines.mkString("\n") + Files.readString(Paths.get(cfg))
      )
      check(
        "local line: second run changes nothing",
        !run(List(wantLine), check = false).report.changed
      )
      val addLine = lineInFile(cfg, "it's here")
      check(
        "local line: appends a line with a quote in it, once",
        !run(List(addLine), check = false).report.failed &&
          !run(List(addLine), check = false).report.changed &&
          Files.readString(Paths.get(cfg)).endsWith("UseDNS yes\nit's here\n"),
        Files.readString(Paths.get(cfg))
      )
      check(
        "local line: removes it",
        !run(List(absentLine(cfg, "it's here")), check = false).report.failed &&
          !Files.readString(Paths.get(cfg)).contains("it's here") &&
          !run(List(absentLine(cfg, "it's here")), check = false).report.changed
      )
      val fresh = s"$base/new.conf"
      check(
        "local line: a missing file is created",
        !run(List(lineInFile(fresh, "a = 1")), check = false).report.failed &&
          Files.readString(Paths.get(fresh)) == "a = 1\n"
      )
      // Read by the real observe script (check mode): what this machine has, and what it has not.
      val others = run(
        List(
          sysctl("orphera.no.such.key", "1"),
          kernelModule("orphera_no_such_module"),
          authorizedKey("orphera-nobody", "ssh-ed25519 AAAA x"),
          mount("/orphera-no-such-mount", "/dev/orphera", "ext4"),
          absentMount("/orphera-no-such-mount-either")
        ),
        check = true
      )
      val ol = others.lines.mkString("\n")
      check(
        "local: a sysctl key the node lacks would change; so does a key for a user that does not exist yet",
        outcome(others.report, "sysctl[orphera.no.such.key]")
          .exists(_.isInstanceOf[ApplyOutcome.WouldChange]) &&
          outcome(
            others.report,
            "authorized_key[orphera-nobody: ssh-ed25519 ...AAAA x]"
          ).exists(_.isInstanceOf[ApplyOutcome.WouldChange]),
        ol
      )
      check(
        "local: a missing module and mount would change; an absent mount is unchanged",
        outcome(others.report, "kernel_module[orphera_no_such_module]")
          .exists(_.isInstanceOf[ApplyOutcome.WouldChange]) &&
          outcome(others.report, "mount[/orphera-no-such-mount]")
            .exists(_.isInstanceOf[ApplyOutcome.WouldChange]) &&
          outcome(others.report, "mount[/orphera-no-such-mount-either]")
            .exists(_.isInstanceOf[ApplyOutcome.Unchanged]),
        ol
      )
      // Lustre kinds: the real observe scripts on this machine, which has no such interface or mount
      val lustre = run(
        List(
          lnetConfig("tcp0", "10.255.255.254"),
          lustreMount("/orphera-no-such-lustre", "10.255.255.254@tcp", "lfs0"),
          absentLustreMount("/orphera-no-such-lustre-either"),
          lustreTarget(
            "ost0",
            "/dev/orphera-no-such-disk",
            "lfs0",
            "10.255.255.254@tcp"
          )
        ),
        check = true
      )
      val ll = lustre.lines.mkString("\n")
      check(
        "local: LNet on an address no interface holds is reported by name, not guessed at",
        outcome(lustre.report, "lnet[tcp0 10.255.255.254]").exists {
          case ApplyOutcome.Failed(e) =>
            e.contains("no interface has 10.255.255.254")
          case _ => false
        },
        ll
      )
      check(
        "local: a Lustre mount that is not there would be mounted; an absent one is unchanged",
        outcome(lustre.report, "lustre_mount[/orphera-no-such-lustre]")
          .contains(ApplyOutcome.WouldChange(List("mounted"), Nil)) &&
          outcome(lustre.report, "lustre_mount[/orphera-no-such-lustre-either]")
            .exists(_.isInstanceOf[ApplyOutcome.Unchanged]),
        ll
      )
      check(
        "local: a Lustre target on a device that does not exist is reported, not formatted",
        outcome(lustre.report, "lustre_target[ost0 /dev/orphera-no-such-disk]")
          .exists {
            case ApplyOutcome.Failed(e) => e.contains("not a block device")
            case _                      => false
          },
        ll
      )
      val goneKey = run(
        List(absentAuthorizedKey("orphera-nobody", "ssh-ed25519 AAAA x")),
        check = true
      )
      check(
        "local: removing a key of a user that does not exist is not a failure",
        outcome(
          goneKey.report,
          "authorized_key[orphera-nobody: ssh-ed25519 ...AAAA x]"
        ).exists(_.isInstanceOf[ApplyOutcome.Unchanged]),
        goneKey.lines.mkString("\n")
      )
    finally
      new ProcessBuilder("rm", "-rf", base).start().waitFor()
      ()

  // ---- what the agent's ObserveNode reads -----------------------------------

  private def observeChecks(): Unit =
    val line = lineInFile("/etc/x.conf", "beta = 3", "^beta")
    val kinds = List(
      file("/etc/a", "x") -> Apply.Probe("path", "/etc/a"),
      directory("/opt/d") -> Apply.Probe("path", "/opt/d"),
      symlink("/opt/l", "/opt/d") -> Apply.Probe("path", "/opt/l"),
      pkg("tree") -> Apply.Probe("package", "tree"),
      service("sshd") -> Apply.Probe("unit", "sshd"),
      user("bob") -> Apply.Probe("user", "bob"),
      group("grp") -> Apply.Probe("group", "grp"),
      sysctl("net.ipv4.ip_forward", "1") -> Apply.Probe(
        "sysctl",
        "net.ipv4.ip_forward",
        "/etc/sysctl.d/60-orphera-net.ipv4.ip_forward.conf"
      ),
      kernelModule("overlay") -> Apply.Probe(
        "module",
        "overlay",
        "/etc/modules-load.d/orphera-overlay.conf"
      ),
      line -> Apply.Probe("file_text", "/etc/x.conf"),
      authorizedKey("bob", "ssh-ed25519 AAAA x") -> Apply.Probe(
        "key",
        "bob",
        "ssh-ed25519 AAAA"
      ),
      mount("/opt/ram", "tmpfs", "tmpfs") -> Apply.Probe("mount", "/opt/ram")
    )
    kinds.foreach { (r, p) =>
      check(
        s"probe of ${r.id}",
        Apply.probe(r) == Some(p),
        s"${Apply.probe(r)}"
      )
    }
    check(
      "a command's guard has no typed read",
      Apply.probe(command("c", "true")).isEmpty
    )

    def one(r: ApplyResource, kv: Map[String, String]): Option[Observed] =
      Apply.observedFromAgent(List(0 -> r), Map(0 -> kv)).get(0)
    check(
      "a file as the agent reads it",
      one(
        file("/etc/a", "x"),
        Map(
          "type" -> "file",
          "mode" -> "644",
          "owner" -> "root",
          "group" -> "root",
          "sha256" -> "ab"
        )
      ).contains(
        Observed.RegularFile(Integer.parseInt("644", 8), "root", "root", "ab")
      )
    )
    check(
      "an absent path, a link and a directory",
      one(file("/e", "x"), Map("type" -> "absent")).contains(Observed.Absent) &&
        one(symlink("/l", "/t"), Map("type" -> "link", "target" -> "/t"))
          .contains(Observed.Link("/t")) &&
        one(
          directory("/d"),
          Map(
            "type" -> "directory",
            "mode" -> "750",
            "owner" -> "a",
            "group" -> "b"
          )
        ).contains(Observed.Dir(Integer.parseInt("750", 8), "a", "b"))
    )
    check(
      "a package and a unit",
      one(
        pkg("tree"),
        Map("manager" -> "apt", "installed" -> "yes", "versions" -> "2.1-1")
      ).contains(Observed.Pkg("apt", true, List("2.1-1"))) &&
        one(service("sshd"), Map("enabled" -> "enabled", "active" -> "active"))
          .contains(Observed.ServiceState("enabled", "active"))
    )
    check(
      "a user, an absent user and a group",
      one(
        user("bob"),
        Map(
          "exists" -> "yes",
          "uid" -> "1001",
          "home" -> "/home/bob",
          "shell" -> "/bin/sh",
          "group" -> "bob",
          "groups" -> "bob,adm"
        )
      ).contains(
        Observed
          .Account(1001, "bob", List("bob", "adm"), "/home/bob", "/bin/sh")
      ) &&
        one(user("bob"), Map("exists" -> "no")).contains(Observed.Absent) &&
        one(group("g"), Map("exists" -> "yes", "gid" -> "50"))
          .contains(Observed.GroupEntry(50))
    )
    check(
      "a line resource: the counts are worked out from the file's text",
      one(
        line,
        Map(
          "exists" -> "yes",
          "truncated" -> "no",
          "content" -> "alpha = 1\nbeta = 2\nbeta = 3\n"
        )
      ).contains(
        Observed.Facts(
          Map(
            "exists" -> "yes",
            "exact" -> "1",
            "matches" -> "2",
            "content" -> "alpha = 1\nbeta = 2\nbeta = 3\n"
          )
        )
      ) &&
        one(line, Map("exists" -> "no"))
          .contains(Observed.Facts(Map("exists" -> "no", "content" -> "")))
    )
    check(
      "a file too large to read, or a bad regular expression, is not read at all",
      one(
        line,
        Map("exists" -> "yes", "truncated" -> "yes", "content" -> "")
      ).isEmpty &&
        one(
          lineInFile("/etc/x", "a", "("),
          Map("exists" -> "yes", "truncated" -> "no", "content" -> "a\n")
        ).isEmpty
    )
    check(
      "a resource the agent could not read is missing from the answer",
      Apply.observedFromAgent(List(0 -> pkg("tree")), Map.empty).isEmpty
    )
    check(
      "sysctl, module, key and mount values pass through as facts",
      one(
        sysctl("k", "1"),
        Map("found" -> "yes", "runtime" -> "1", "persisted" -> "")
      )
        .contains(
          Observed.Facts(
            Map("found" -> "yes", "runtime" -> "1", "persisted" -> "")
          )
        ) &&
        one(
          mount("/m", "tmpfs", "tmpfs"),
          Map("fstab" -> "no", "mounted" -> "no")
        )
          .contains(Observed.Facts(Map("fstab" -> "no", "mounted" -> "no")))
    )

  // ---- typed changes ---------------------------------------------------------

  // A node as the agent's ObserveNode reports it (values by what is read), that
  // records the typed changes asked of it and refuses to run a script.
  private class TypedTarget(values: Map[String, Map[String, String]])
      extends ApplyTarget:
    var seen: Vector[FileChange] = Vector.empty
    var written: Vector[String] = Vector.empty
    var access: Vector[AccessChange] = Vector.empty
    var scripts: Vector[String] = Vector.empty
    var software: Vector[SoftwareChange] = Vector.empty
    def node = "typed"
    def observe(rs: List[(Int, ApplyResource)]): IO[Map[Int, Observed]] =
      IO.pure(
        rs.flatMap { (i, r) =>
          Apply
            .probe(r)
            .flatMap(p => values.get(p.target))
            .flatMap(kv =>
              Apply.observedFromAgent(List(i -> r), Map(i -> kv)).get(i)
            )
            .map(i -> _)
        }.toMap
      )
    def readText(path: String): IO[Option[String]] = IO.pure(None)
    def source(path: String, vars: Map[String, String]): IO[String] =
      IO.pure("")
    def render(text: String, vars: Map[String, String]): IO[String] =
      IO.pure(text)
    def write(
        path: String,
        content: String,
        owner: String,
        group: String,
        mode: Int
    ): IO[Unit] = IO { written :+= path }
    def shell(label: String, script: String, timeout: Int): IO[Unit] =
      IO.raiseError(new RuntimeException(s"a script ran: $script"))
    override def typed(
        label: String,
        changes: List[FileChange],
        fallback: String,
        timeout: Int
    ): IO[Unit] = IO { seen ++= changes }
    override def software(
        label: String,
        changes: List[SoftwareChange],
        fallback: String,
        timeout: Int
    ): IO[Unit] = IO { software ++= changes }
    override def access(
        label: String,
        changes: List[AccessChange],
        fallback: String,
        timeout: Int
    ): IO[Unit] = IO { access ++= changes }

  private def shaOf(t: String): String =
    java.security.MessageDigest
      .getInstance("SHA-256")
      .digest(t.getBytes(StandardCharsets.UTF_8))
      .map(b => f"${b & 0xff}%02x")
      .mkString

  private def typedChecks(): Unit =
    def seenFor(
        values: Map[String, Map[String, String]],
        r: ApplyResource
    ): (Vector[FileChange], Ran) =
      val t = new TypedTarget(values)
      val ran = applyTo(t, List(r))
      (t.seen, ran)

    val old = "alpha = 1\nbeta = 2\n"
    val fileOf = (c: String) =>
      Map("exists" -> "yes", "truncated" -> "no", "content" -> c)
    val (put, ran) = seenFor(
      Map("/etc/x.conf" -> fileOf(old)),
      lineInFile("/etc/x.conf", "beta = 3", "^beta")
    )
    check(
      "a line replaced: the new text is worked out here and sent with the old hash",
      put == Vector(
        FileChange.ReplaceText(
          "/etc/x.conf",
          "alpha = 1\nbeta = 3\n",
          shaOf(old),
          "0644"
        )
      ) && !ran.report.failed,
      s"$put ${ran.lines}"
    )
    check(
      "a line in a file that is not there: the file is created",
      seenFor(
        Map("/etc/x.conf" -> Map("exists" -> "no")),
        lineInFile("/etc/x.conf", "alpha = 1")
      )._1 == Vector(
        FileChange.ReplaceText("/etc/x.conf", "alpha = 1\n", "", "0644")
      )
    )
    check(
      "a line removed: it and the lines that match go",
      seenFor(
        Map("/f" -> fileOf("a\nb\nc\n")),
        absentLine("/f", "b")
      )._1 == Vector(
        FileChange.ReplaceText("/f", "a\nc\n", shaOf("a\nb\nc\n"), "0644")
      )
    )
    check(
      "a line already there changes nothing",
      seenFor(
        Map("/f" -> fileOf("a\nb\n")),
        lineInFile("/f", "b", "^b")
      )._1.isEmpty
    )
    check(
      "a directory that is not there is made with its mode, owner and group",
      seenFor(
        Map("/opt/d" -> Map("type" -> "absent")),
        directory("/opt/d", mode = "0750")
      )._1 == Vector(FileChange.MakeDirectory("/opt/d", "0750", "", ""))
    )
    def fileKv(sum: String, mode: String = "644") =
      Map(
        "type" -> "file",
        "mode" -> mode,
        "owner" -> "root",
        "group" -> "root",
        "sha256" -> sum
      )
    check(
      "fileCopy: the destination is not there, so the agent copies the file on the node",
      seenFor(
        Map("/src/ca" -> fileKv("aa"), "/dst/ca" -> Map("type" -> "absent")),
        fileCopy("/dst/ca", "/src/ca", mode = "0644")
      )._1 == Vector(
        FileChange.ReplaceText("/dst/ca", "", "", "0644", false, "/src/ca"),
        FileChange.SetAttributes("/dst/ca", "0644", "", "")
      )
    )
    check(
      "fileCopy: a different hash is replaced, guarded by the hash it replaces",
      seenFor(
        Map("/src/ca" -> fileKv("aa"), "/dst/ca" -> fileKv("bb")),
        fileCopy("/dst/ca", "/src/ca")
      )._1 == Vector(
        FileChange.ReplaceText("/dst/ca", "", "bb", "0644", false, "/src/ca")
      )
    )
    check(
      "fileCopy: the same hash changes nothing",
      seenFor(
        Map("/src/ca" -> fileKv("aa"), "/dst/ca" -> fileKv("aa")),
        fileCopy("/dst/ca", "/src/ca", mode = "0644")
      )._1.isEmpty
    )
    check(
      "fileCopy: the same hash but the wrong mode sets only the mode",
      seenFor(
        Map("/src/ca" -> fileKv("aa"), "/dst/ca" -> fileKv("aa", "600")),
        fileCopy("/dst/ca", "/src/ca", mode = "0644")
      )._1 == Vector(FileChange.SetAttributes("/dst/ca", "0644", "", ""))
    )
    check(
      "fileCopy: a source that is not on the node fails and nothing is written", {
        val t = new TypedTarget(
          Map(
            "/src/ca" -> Map("type" -> "absent"),
            "/dst/ca" -> Map("type" -> "absent")
          )
        )
        val ran = applyTo(t, List(fileCopy("/dst/ca", "/src/ca")))
        ran.report.failed && t.seen.isEmpty && ran.lines.exists(
          _.contains("is not on the node")
        )
      }
    )
    check(
      "fileCopy in a check: a source an earlier needed step would make is not a failure", {
        val absent = Map("type" -> "absent")
        val t = new TypedTarget(
          Map("/d" -> absent, "/src/ca" -> absent, "/d/ca" -> absent)
        )
        val dir = directory("/d")
        val ran = applyTo(
          t,
          List(dir, fileCopy("/d/ca", "/src/ca").after(dir)),
          check = true
        )
        !ran.report.failed && t.seen.isEmpty && ran.lines.exists(
          _.contains("an earlier step makes")
        )
      }
    )
    check(
      "fileCopy in a check: a source nothing needed would make still fails", {
        val absent = Map("type" -> "absent")
        val t = new TypedTarget(
          Map("/src/ca" -> absent, "/d/ca" -> absent)
        )
        val ran = applyTo(t, List(fileCopy("/d/ca", "/src/ca")), check = true)
        ran.report.failed && ran.lines.exists(_.contains("is not on the node"))
      }
    )
    check(
      "a directory with the wrong mode: only the mode is set",
      seenFor(
        Map(
          "/opt/d" -> Map(
            "type" -> "directory",
            "mode" -> "755",
            "owner" -> "root",
            "group" -> "root"
          )
        ),
        directory("/opt/d", mode = "0750")
      )._1 == Vector(FileChange.SetAttributes("/opt/d", "0750", "", ""))
    )
    check(
      "a link to somewhere else is made again; a file is removed",
      seenFor(
        Map("/l" -> Map("type" -> "link", "target" -> "/old")),
        symlink("/l", "/new")
      )._1 == Vector(FileChange.MakeSymlink("/l", "/new")) &&
        seenFor(
          Map(
            "/f" -> Map(
              "type" -> "file",
              "mode" -> "644",
              "owner" -> "root",
              "group" -> "root",
              "sha256" -> "ab"
            )
          ),
          absentFile("/f")
        )._1 == Vector(FileChange.RemovePath("/f", false))
    )
    check(
      "a directory removed with its contents: one typed recursive removal",
      seenFor(
        Map(
          "/srv/t" -> Map(
            "type" -> "directory",
            "mode" -> "755",
            "owner" -> "root",
            "group" -> "root"
          )
        ),
        absentDirectory("/srv/t", recursive = true)
      )._1 == Vector(FileChange.RemovePath("/srv/t", true, true))
    )
    check(
      "absentDirectory(recursive) refuses a path near the root or not clean", {
        def refused(p: String) =
          scala.util.Try(absentDirectory(p, recursive = true)).isFailure
        refused("/") && refused("/srv") && refused("/srv/") &&
        refused("/srv/../etc") && refused("srv/x") &&
        scala.util.Try(absentDirectory("/srv/x", recursive = true)).isSuccess
      }
    )
    check(
      "a sysctl that differs is set through the agent, and persisted as a file write", {
        val t = new TypedTarget(
          Map(
            "net.ipv4.ip_forward" -> Map(
              "found" -> "yes",
              "runtime" -> "0",
              "persisted" -> ""
            )
          )
        )
        applyTo(t, List(sysctl("net.ipv4.ip_forward", "1")))
        t.seen == Vector(FileChange.SetSysctl("net.ipv4.ip_forward", "1")) &&
        t.written == Vector(
          "/etc/sysctl.d/60-orphera-net.ipv4.ip_forward.conf"
        )
      }
    )
    check(
      "a module that is not loaded is loaded through the agent",
      seenFor(
        Map("overlay" -> Map("loaded" -> "no", "persisted" -> "overlay")),
        kernelModule("overlay")
      )._1 == Vector(FileChange.LoadModule("overlay"))
    )

    def edited(l: ApplyResource, text: String): String = l match
      case x: ApplyResource.LineInFile => Apply.editedText(x, text)
      case _                           => ""
    check(
      "the text a line resource makes: replace the first match, drop the others, or add",
      edited(lineInFile("/f", "k = 1", "^k"), "a\nk = 0\nb\nk = 9\n") ==
        "a\nk = 1\nb\n" &&
        edited(lineInFile("/f", "k = 1", "^k"), "a\nb\n") == "a\nb\nk = 1\n" &&
        edited(lineInFile("/f", "k = 1"), "a\n") == "a\nk = 1\n" &&
        edited(absentLine("/f", "x", "^y"), "x\ny1\nz\n") == "z\n" &&
        edited(absentLine("/f", "z"), "z\n") == "" &&
        edited(lineInFile("/f", "n"), "a") == "a\nn\n"
    )
    check(
      "records are split on newline only, as awk does",
      Apply.records("a\r\nb\n") == List("a\r", "b") &&
        Apply.records("a\nb") == List("a", "b") &&
        Apply.records("") == Nil &&
        Apply.records("\n") == List("")
    )

  // Packages and units go through ApplySoftware.
  private def softwareChecks(): Unit =
    def softFor(
        values: Map[String, Map[String, String]],
        r: ApplyResource
    ): (Vector[SoftwareChange], Ran) =
      val t = new TypedTarget(values)
      val ran = applyTo(t, List(r))
      (t.software, ran)

    val absentPkg = Map("manager" -> "apt", "installed" -> "no")
    val (inst, r1) = softFor(
      Map("curl" -> absentPkg),
      ApplyResource.Package("curl", "7.1-2", true, true)
    )
    check(
      "typed software: a missing package is installed at its version",
      inst == Vector(SoftwareChange.InstallPackage("curl", "7.1-2", true)) &&
        !r1.report.failed,
      s"$inst ${r1.lines}"
    )
    val (up, _) = softFor(
      Map(
        "curl" -> Map(
          "manager" -> "dnf",
          "installed" -> "yes",
          "versions" -> "7.0-1"
        )
      ),
      ApplyResource.Package("curl", "7.1-2", false, true)
    )
    check(
      "typed software: another installed version is replaced",
      up == Vector(SoftwareChange.InstallPackage("curl", "7.1-2", false)),
      s"$up"
    )
    val (rm, _) = softFor(
      Map(
        "curl" -> Map(
          "manager" -> "apt",
          "installed" -> "yes",
          "versions" -> "7.0-1"
        )
      ),
      ApplyResource.Package("curl", "", false, false)
    )
    check(
      "typed software: an installed package is removed",
      rm == Vector(SoftwareChange.RemovePackage("curl")),
      s"$rm"
    )
    val (same, _) = softFor(
      Map(
        "curl" -> Map(
          "manager" -> "apt",
          "installed" -> "yes",
          "versions" -> "7.1-2"
        )
      ),
      ApplyResource.Package("curl", "7.1-2", false, true)
    )
    check("typed software: the right version is left", same.isEmpty, s"$same")
    val (unit, _) = softFor(
      Map(
        "ssh.service" -> Map("enabled" -> "disabled", "active" -> "inactive")
      ),
      ApplyResource.Service("ssh.service", Some(true), Some(true))
    )
    check(
      "typed software: a unit is reloaded, enabled and started",
      unit == Vector(
        SoftwareChange.ReloadUnits,
        SoftwareChange.ControlUnit("ssh.service", "enable"),
        SoftwareChange.ControlUnit("ssh.service", "start")
      ),
      s"$unit"
    )
    val (steady, _) = softFor(
      Map("ssh.service" -> Map("enabled" -> "enabled", "active" -> "active")),
      ApplyResource.Service("ssh.service", Some(true), Some(true))
    )
    check(
      "typed software: a unit as wanted is left",
      steady.isEmpty,
      s"$steady"
    )
    check(
      "typed write: the replacement, then mode, owner and group",
      Apply.writeChanges("/etc/a", "x", "root", "", 416, "abc", false) ==
        List(
          FileChange.ReplaceText("/etc/a", "x", "abc", "0640", false),
          FileChange.SetAttributes("/etc/a", "0640", "root", "")
        ) &&
        Apply.writeChanges("/etc/s", "k = 1\n", "", "", 420, "", true) ==
        List(
          FileChange.ReplaceText("/etc/s", "k = 1\n", "", "0644", true),
          FileChange.SetAttributes("/etc/s", "0644", "", "")
        ) &&
        Apply.writeChanges("/etc/a", "x", "", "", 0, "", false) ==
        List(FileChange.ReplaceText("/etc/a", "x", "", "0644", false))
    )

  // Accounts, keys and mounts go through ApplyAccess, with fstab worked out here.
  private def accessChecks(): Unit =
    def accessFor(
        values: Map[String, Map[String, String]],
        r: ApplyResource
    ): (Vector[AccessChange], Ran) =
      val t = new TypedTarget(values)
      val ran = applyTo(t, List(r))
      (t.access, ran)

    val (made, r1) = accessFor(
      Map("svc" -> Map("exists" -> "no")),
      ApplyResource.User("svc", 501, "", List("adm"), "", "/bin/sh", true, true)
    )
    check(
      "typed access: a missing user is created by the agent",
      made == Vector(
        AccessChange.CreateUser(
          "svc",
          "501",
          "",
          List("adm"),
          "",
          "/bin/sh",
          true,
          false
        )
      ) && !r1.report.failed,
      s"$made ${r1.lines}"
    )
    val (mod, _) = accessFor(
      Map(
        "svc" -> Map(
          "exists" -> "yes",
          "uid" -> "501",
          "group" -> "svc",
          "groups" -> "svc",
          "home" -> "/home/svc",
          "shell" -> "/bin/bash"
        )
      ),
      ApplyResource.User("svc", -1, "", List("adm"), "", "/bin/sh", false, true)
    )
    check(
      "typed access: only what differs is modified",
      mod == Vector(
        AccessChange.ModifyUser("svc", "", "", List("adm"), "", "/bin/sh")
      ),
      s"$mod"
    )
    val (gone, _) = accessFor(
      Map("svc" -> Map("exists" -> "no")),
      ApplyResource.Group("svc", 700, false, true)
    )
    check(
      "typed access: a group is created with its gid",
      gone == Vector(AccessChange.CreateGroup("svc", "700", false)),
      s"$gone"
    )
    val (key, _) = accessFor(
      Map("alice" -> Map("exists" -> "yes", "count" -> "0")),
      ApplyResource.AuthorizedKey("alice", "ssh-ed25519 AAAA c", true)
    )
    check(
      "typed access: a key is added",
      key == Vector(
        AccessChange.AddAuthorizedKey("alice", "ssh-ed25519 AAAA c")
      ),
      s"$key"
    )
    val (unkey, _) = accessFor(
      Map("alice" -> Map("exists" -> "yes", "count" -> "1")),
      ApplyResource.AuthorizedKey("alice", "ssh-ed25519 AAAA c", false)
    )
    check(
      "typed access: a key is removed by its id",
      unkey == Vector(
        AccessChange.RemoveAuthorizedKey("alice", "ssh-ed25519 AAAA")
      ),
      s"$unkey"
    )
    val tab = "# c\n/dev/sda1 / ext4 defaults 0 1\n"
    val mnt =
      ApplyResource.Mount(
        "/mnt/x",
        "tmpfs",
        "tmpfs",
        "size=8m",
        Some(true),
        true
      )
    val (mounted, _) = accessFor(
      Map(
        "/mnt/x" -> Map(
          "fstab" -> "no",
          "mounted" -> "no",
          "fstab_text" -> tab
        )
      ),
      mnt
    )
    check(
      "typed access: fstab text is worked out here, hash-guarded, then mounted",
      mounted == Vector(
        AccessChange.ReplaceFstab(
          tab + "tmpfs /mnt/x tmpfs size=8m 0 0\n",
          shaOf(tab)
        ),
        AccessChange.MountPath("/mnt/x", true)
      ),
      s"$mounted"
    )
    val (unmounted, _) = accessFor(
      Map(
        "/mnt/x" -> Map(
          "fstab" -> "yes",
          "mounted" -> "yes",
          "dev" -> "tmpfs",
          "fstype" -> "tmpfs",
          "opts" -> "size=8m",
          "fstab_text" -> (tab + "tmpfs /mnt/x tmpfs size=8m 0 0\n")
        )
      ),
      mnt.copy(present = false)
    )
    check(
      "typed access: a mount is unmounted and its fstab line dropped",
      unmounted == Vector(
        AccessChange.Unmount("/mnt/x"),
        AccessChange.ReplaceFstab(
          tab,
          shaOf(tab + "tmpfs /mnt/x tmpfs size=8m 0 0\n")
        )
      ),
      s"$unmounted"
    )
    check(
      "fstab edits: first match replaced, duplicates and comments handled",
      Apply.fstabEdited(
        "a /m x 0 0\n#b /m y\nc /m z\nd /o e\n",
        "/m",
        Some("N /m t o 0 0")
      ) ==
        "N /m t o 0 0\n#b /m y\nd /o e\n" &&
        Apply.fstabEdited("a /m x\nb /m y\n", "/m", None) == "" &&
        Apply.fstabEdited("a /o x", "/m", Some("N")) == "a /o x\nN\n"
    )
    // No fstab text read (a Scala agent): the script edits the file.
    val sh = new TypedTarget(
      Map("/mnt/x" -> Map("fstab" -> "no", "mounted" -> "yes"))
    ):
      override def shell(l: String, script: String, t: Int): IO[Unit] =
        IO { scripts :+= script }
    val r = applyTo(sh, List(mnt))
    check(
      "no fstab text: the fstab edit is the script",
      sh.scripts.exists(
        _.contains("/etc/fstab")
      ) && sh.access.isEmpty && !r.report.failed,
      s"${sh.scripts} ${r.lines}"
    )

  // ---- waitForHttp and waitForPort: the checks they generate, run against a server on this machine ----

  private def runShell(script: String): (Int, String) =
    val pb = new ProcessBuilder("sh", "-c", script)
    pb.redirectErrorStream(true)
    val proc = pb.start()
    val out =
      new String(proc.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
    (proc.waitFor(), out.trim)

  private def rabbitChecks(): Unit =
    val dir = Files.createTempDirectory("rabbit")
    val bin = dir.resolve("bin")
    Files.createDirectory(bin)
    val calls = dir.resolve("calls")
    // A stand-in podman: it answers from files in the test directory and records the commands that change things.
    val fake = bin.resolve("podman")
    Files.writeString(
      fake,
      s"""#!/bin/sh
         |case "$$*" in
         |  "ps "*) [ -e "$dir/up" ] && echo abc123; exit 0 ;;
         |  *list_vhosts*) cat "$dir/vhosts" 2>/dev/null; exit 0 ;;
         |  *list_users*) cat "$dir/users" 2>/dev/null; exit 0 ;;
         |  *authenticate_user*) [ -e "$dir/authok" ] ;;
         |  *list_permissions*) cat "$dir/perms" 2>/dev/null; exit 0 ;;
         |  *) echo "$$*" >> "$calls"; exit 0 ;;
         |esac
         |""".stripMargin
    )
    check(
      "rabbit: the fake podman is executable",
      fake.toFile.setExecutable(true)
    )
    def sh(script: String): (Int, String) = runShell(
      s"PATH=$bin:$$PATH\n$script"
    )
    def put(n: String, text: String): Unit = {
      val _ = Files.writeString(dir.resolve(n), text)
    }
    def gone(n: String): Unit = { val _ = Files.deleteIfExists(dir.resolve(n)) }
    def part(r: ApplyResource, pick: Apply.RabbitScripts => String): String =
      r match
        case a: ApplyResource.RabbitAccount => pick(Apply.rabbitScripts(a))
        case other                          => s"not a rabbit account: $other"
    val acct = rabbitAccount("acct", "svc", "svcuser", Secret("pa'ss"))
    put("vhosts", "/\n")
    put("users", "guest\t[administrator]\n")
    check(
      "rabbitAccount: no vhost means it is needed",
      sh(part(acct, _.guard))._1 != 0
    )
    put("vhosts", "/\nsvc\n")
    put("users", "guest\t[administrator]\nsvcuser\t[]\n")
    put("authok", "")
    put("perms", "svcuser\t.*\t.*\t.*\n")
    check(
      "rabbitAccount: vhost, login and permissions mean unchanged",
      sh(part(acct, _.guard))._1 == 0
    )
    put("perms", "svcuser\t.*\t.*\t\n")
    check(
      "rabbitAccount: lesser permissions mean it is needed",
      sh(part(acct, _.guard))._1 != 0
    )
    gone("up")
    val down = sh(part(acct, _.run))
    check(
      "rabbitAccount: no running broker fails and says so",
      down._1 != 0 && down._2.contains(
        "apply rabbitmq_single_node.scala first"
      ),
      down.toString
    )
    put("up", "")
    put("vhosts", "/\n")
    put("users", "guest\t[administrator]\n")
    gone("authok")
    put("calls", "")
    val made = sh(part(acct, _.run))
    val c1 = Files.readString(calls)
    check(
      "rabbitAccount: a new vhost and user are made",
      made._1 == 0 && c1.contains("add_vhost svc") && c1.contains(
        "add_user svcuser pa'ss"
      ),
      made.toString + c1
    )
    check(
      "rabbitAccount: and given full permissions",
      c1.contains("set_permissions -p svc svcuser .* .* .*"),
      c1
    )
    put("vhosts", "/\nsvc\n")
    put("users", "svcuser\t[]\n")
    put("calls", "")
    sh(part(acct, _.run))
    val c2 = Files.readString(calls)
    check(
      "rabbitAccount: an existing user gets the password set, no vhost is added",
      c2.contains("change_password svcuser") && !c2.contains("add_vhost") && !c2
        .contains("add_user"),
      c2
    )
    val root = rabbitAccount("root", "/", "svcuser", Secret("x"))
    check(
      "rabbitAccount: the default vhost is not made",
      !part(root, _.run).contains("add_vhost") && !part(root, _.guard)
        .contains("list_vhosts")
    )
    check(
      "rabbitAccount: a bad name is refused",
      scala.util.Try(rabbitAccount("x", "a b", "u", Secret("x"))).isFailure
    )
    val drop = absentRabbitAccount("drop", "svc", "svcuser")
    put("vhosts", "/\n")
    put("users", "guest\t[administrator]\n")
    check(
      "absentRabbitAccount: nothing there means nothing to do",
      sh(part(drop, _.guard))._1 != 0
    )
    put("users", "guest\t[administrator]\nsvcuser\t[]\n")
    check(
      "absentRabbitAccount: the user there means it runs",
      sh(part(drop, _.guard))._1 == 0
    )
    gone("up")
    check(
      "absentRabbitAccount: no running broker means nothing to do",
      sh(part(drop, _.guard))._1 != 0
    )
    put("calls", "")
    sh(part(drop, _.run))
    val c3 = Files.readString(calls)
    check(
      "absentRabbitAccount: the vhost and the user are deleted",
      c3.contains("delete_vhost svc") && c3.contains("delete_user svcuser"),
      c3
    )
    check(
      "absentRabbitAccount: the default vhost is refused",
      scala.util.Try(absentRabbitAccount("x", "/", "u")).isFailure
    )

    // The agent's typed call
    check(
      "rabbitAccount: read by the agent, with the password only in the arguments",
      Apply
        .probe(acct)
        .contains(
          Apply.Probe(
            "rabbit_account",
            "svc",
            "",
            Map("user" -> "svcuser", "password" -> "pa'ss")
          )
        ) && Apply
        .probe(drop)
        .contains(
          Apply.Probe("rabbit_exists", "svc", "", Map("user" -> "svcuser"))
        )
    )
    class RabbitTarget(values: Map[String, Map[String, String]])
        extends TypedTarget(values):
      var changes: Vector[RabbitChange] = Vector.empty
      override def rabbit(
          label: String,
          cs: List[RabbitChange],
          fallback: String,
          timeout: Int
      ): IO[Unit] = IO { changes ++= cs }
    def rabbitFor(
        values: Map[String, Map[String, String]],
        r: ApplyResource
    ): (Vector[RabbitChange], Ran) =
      val t = new RabbitTarget(values)
      val ran = applyTo(t, List(r))
      (t.changes, ran)
    val (madeRabbit, r1) = rabbitFor(Map("svc" -> Map("login" -> "no")), acct)
    check(
      "rabbitAccount: not in place means the agent makes it",
      madeRabbit == Vector(RabbitChange.Ensure("svc", "svcuser", "pa'ss")) &&
        !r1.report.failed,
      s"$madeRabbit ${r1.lines}"
    )
    check(
      "rabbitAccount: in place means unchanged",
      rabbitFor(Map("svc" -> Map("login" -> "yes")), acct)._1.isEmpty
    )
    check(
      "absentRabbitAccount: something there means the agent removes it",
      rabbitFor(Map("svc" -> Map("exists" -> "yes")), drop)._1 ==
        Vector(RabbitChange.Drop("svc", "svcuser"))
    )
    check(
      "absentRabbitAccount: nothing there means nothing to do",
      rabbitFor(Map("svc" -> Map("exists" -> "no")), drop)._1.isEmpty
    )
    check(
      "rabbitAccount: an agent without the call gets the steps as a script", {
        val ran = applyTo(
          new TypedTarget(Map("svc" -> Map("login" -> "no"))),
          List(acct)
        )
        ran.report.failed && ran.lines
          .mkString("\n")
          .contains("a script ran:")
      }
    )
    def observedBy(r: ApplyResource): String =
      sh(Apply.observeScript(List(0 -> r)))._2
    put("up", "")
    put("vhosts", "/\nsvc\n")
    put("users", "svcuser\t[]\n")
    put("authok", "")
    put("perms", "svcuser\t.*\t.*\t.*\n")
    check(
      "rabbitAccount read by script: in place",
      observedBy(acct).contains("login=yes"),
      observedBy(acct)
    )
    put("perms", "")
    check(
      "rabbitAccount read by script: not in place",
      observedBy(acct).contains("login=no")
    )
    check(
      "absentRabbitAccount read by script: something there",
      observedBy(drop).contains("exists=yes")
    )
    gone("up")
    check(
      "absentRabbitAccount read by script: no broker, nothing there",
      observedBy(drop).contains("exists=no")
    )
    check(
      "rabbitAccount: a name that starts with a hyphen is refused",
      scala.util.Try(rabbitAccount("x", "-p", "u", Secret("x"))).isFailure &&
        scala.util.Try(rabbitAccount("x", "v", "-u", Secret("x"))).isFailure
    )

  private def serverCaChecks(): Unit =
    val dir = Files.createTempDirectory("serverca")
    val bin = dir.resolve("bin")
    Files.createDirectory(bin)
    val calls = dir.resolve("calls")
    val realOpenssl = runShell("command -v openssl")
    check(
      "serverCa: openssl is installed",
      realOpenssl._1 == 0,
      realOpenssl.toString
    )
    if realOpenssl._1 == 0 then
      // A CA, a certificate it signed, and the chain a server would present.
      val made = runShell(s"""cd $dir
        |openssl req -x509 -newkey rsa:2048 -nodes -keyout ca.key -out ca.crt -subj /CN=testca -days 2 >/dev/null 2>&1
        |openssl req -newkey rsa:2048 -nodes -keyout leaf.key -out leaf.csr -subj /CN=leaf >/dev/null 2>&1
        |openssl x509 -req -in leaf.csr -CA ca.crt -CAkey ca.key -CAcreateserial -out leaf.crt -days 2 >/dev/null 2>&1
        |cat leaf.crt ca.crt > chain.pem""".stripMargin)
      check(
        "serverCa: the test certificates are made",
        made._1 == 0 && Files.exists(dir.resolve("chain.pem")),
        made.toString
      )
      // A stand-in openssl answers s_client from a file (with text after the certificates that differs on each
      // call, as a real handshake's does) and passes everything else to the real one.
      val fakeOpenssl = bin.resolve("openssl")
      Files.writeString(
        fakeOpenssl,
        s"""#!/bin/sh
           |if [ "$$1" = s_client ]; then cat "$dir/served"; echo "read bytes $$(date +%s%N)"; exit 0; fi
           |exec ${realOpenssl._2} "$$@"
           |""".stripMargin
      )
      val fakeUpdate = bin.resolve("update-ca-certificates")
      Files.writeString(
        fakeUpdate,
        s"""#!/bin/sh
          |echo update >> "$calls"
          |""".stripMargin
      )
      check(
        "serverCa: the stand-ins are executable",
        fakeOpenssl.toFile.setExecutable(true) && fakeUpdate.toFile
          .setExecutable(true)
      )
      def sh(script: String): (Int, String) = runShell(
        s"PATH=$bin:$$PATH\n$script"
      )
      def serve(file: String): Unit = {
        val _ = Files.writeString(
          dir.resolve("served"),
          "Certificate chain\n" + Files.readString(dir.resolve(file))
        )
      }
      def part(
          r: ApplyResource,
          pick: ApplyResource.Command => String
      ): String = r match
        case c: ApplyResource.Command => pick(c)
        case other                    => s"not a command: $other"
      val caFile = s"$dir/out/ca.crt"
      val anchor = s"$dir/anchors/orphera-test-ca.crt"
      val step = serverCa(
        "ca",
        "ks.example.com",
        5000,
        caFile,
        hint = "apply keystone_single_node.scala",
        anchorsDeb = s"$dir/anchors",
        anchorsRpm = s"$dir/rpm"
      )
      serve("chain.pem")
      Files.createDirectory(dir.resolve("anchors"))
      check(
        "serverCa: nothing installed means it is needed",
        sh(part(step, _.unless))._1 != 0
      )
      val ran = sh(part(step, _.run))
      check(
        "serverCa: the run succeeds and says what it installed",
        ran._1 == 0 && ran._2.contains("installed: CN"),
        ran.toString
      )
      check(
        "serverCa: the CA is saved, in a directory the run made",
        sh(s"cmp $dir/ca.crt $caFile")._1 == 0
      )
      check(
        "serverCa: and put in the trust store, which is refreshed",
        sh(s"cmp $dir/ca.crt $anchor")._1 == 0 && Files.exists(calls)
      )
      check(
        "serverCa: the installed CA means unchanged, whatever the handshake adds",
        sh(part(step, _.unless))._1 == 0 && sh(part(step, _.unless))._1 == 0
      )
      Files.delete(dir.resolve("anchors/orphera-test-ca.crt"))
      check(
        "serverCa: a CA missing from the trust store means it is needed",
        sh(part(step, _.unless))._1 != 0
      )
      sh(part(step, _.run))
      check(
        "serverCa: and the run puts it back",
        sh(part(step, _.unless))._1 == 0
      )
      val leafOnly = sh(s"cp $dir/leaf.crt $dir/leafonly.pem")
      check("serverCa: leaf copy made", leafOnly._1 == 0, leafOnly.toString)
      serve("leafonly.pem")
      check(
        "serverCa: a server presenting one certificate leaves it needed",
        sh(part(step, _.unless))._1 != 0
      )
      val one = sh(part(step, _.run))
      check(
        "serverCa: and the run fails with the count and the hint",
        one._1 != 0 && one._2.contains("presented 1 certificate") && one._2
          .contains("apply keystone_single_node.scala"),
        one.toString
      )
      sh(s"cat $dir/leaf.crt $dir/leaf.crt > $dir/twoleaves.pem")
      serve("twoleaves.pem")
      check(
        "serverCa: a last certificate that is not self-signed fails",
        sh(part(step, _.run))._1 != 0
      )
      val noTrust = serverCa(
        "ca",
        "ks.example.com",
        5000,
        s"$dir/img/ca.crt",
        trust = false,
        anchorsDeb = s"$dir/anchors2"
      )
      serve("chain.pem")
      check(
        "serverCa: trust = false: needed at first",
        sh(part(noTrust, _.unless))._1 != 0
      )
      check(
        "serverCa: trust = false: the run succeeds",
        sh(part(noTrust, _.run))._1 == 0
      )
      check(
        "serverCa: trust = false: then unchanged, with no trust store file made",
        sh(part(noTrust, _.unless))._1 == 0 && !Files.exists(
          dir.resolve("anchors2")
        )
      )
      check(
        "serverCa: a bad host is refused",
        scala.util.Try(serverCa("x", "a b", 5000, "/x/ca.crt")).isFailure
      )
      check(
        "serverCa: a bad port is refused",
        scala.util.Try(serverCa("x", "h", 0, "/x/ca.crt")).isFailure
      )
      check(
        "serverCa: a relative file is refused",
        scala.util.Try(serverCa("x", "h", 5000, "ca.crt")).isFailure
      )
      check(
        "serverCa: a hint with a quote is refused",
        scala.util
          .Try(serverCa("x", "h", 5000, "/x/ca.crt", hint = "say \"no\""))
          .isFailure
      )

  private def aptRepositoryChecks(): Unit =
    val dir = Files.createTempDirectory("aptrepo")
    val bin = dir.resolve("bin")
    Files.createDirectory(bin)
    val calls = dir.resolve("calls")
    def stand(name: String, body: String): Unit =
      val f = bin.resolve(name)
      Files.writeString(f, s"#!/bin/sh\n$body\n")
      check(
        s"aptRepository: the stand-in $name is executable",
        f.toFile.setExecutable(true)
      )
    // curl gives a key unless told otherwise, gpg --dearmor copies it to the -o file, apt-get records its
    // arguments, and apt-cache answers from a file.
    stand(
      "curl",
      s"""[ -e "$dir/nokey" ] && exit 22; echo "KEYDATA $$*"; exit 0"""
    )
    stand(
      "gpg",
      """while [ $# -gt 0 ]; do [ "$1" = -o ] && OUT="$2"; shift; done; cat > "$OUT"; exit 0"""
    )
    stand("apt-get", s"""echo "apt-get $$*" >> "$calls"; exit 0""")
    stand("apt-cache", s"""cat "$dir/policy" 2>/dev/null; exit 0""")
    def sh(script: String): (Int, String) = runShell(
      s"PATH=$bin:$$PATH\n$script"
    )
    def part(r: ApplyResource, pick: ApplyResource.Command => String): String =
      r match
        case c: ApplyResource.Command => pick(c)
        case other                    => s"not a command: $other"
    val keyring = s"$dir/keys/repo.gpg"
    val list = s"$dir/lists/repo.list"
    val repo = "https://apt.example.com/deb stable main"
    val step = aptRepository(
      "repo",
      "https://apt.example.com/key.asc",
      keyring,
      list,
      repo,
      offers = "foo",
      update = true
    )
    check(
      "aptRepository: nothing configured means it is needed",
      sh(part(step, _.unless))._1 != 0
    )
    Files.writeString(
      dir.resolve("policy"),
      "foo:\n  Candidate: 1\n     500 https://other.example.org stable/main Packages\n"
    )
    val bad = sh(part(step, _.run))
    check(
      "aptRepository: a package the repository does not offer fails the run, and says so",
      bad._1 != 0 && bad._2.contains("foo is not offered by apt.example.com"),
      bad.toString
    )
    Files.writeString(
      dir.resolve("policy"),
      "foo:\n  Candidate: 1\n     500 https://apt.example.com/deb stable/main Packages\n"
    )
    val ran = sh(part(step, _.run))
    check(
      "aptRepository: the run succeeds",
      ran._1 == 0 && ran._2.contains(
        "apt repository apt.example.com configured"
      ),
      ran.toString
    )
    check(
      "aptRepository: the key is in the keyring, in a directory the run made",
      Files.readString(Path.of(keyring)).startsWith("KEYDATA")
    )
    check(
      "aptRepository: the sources file holds the one line",
      Files.readString(Path.of(list)) == s"deb [signed-by=$keyring] $repo\n",
      Files.readString(Path.of(list))
    )
    check(
      "aptRepository: with update, only this source's lists are refreshed",
      Files
        .readString(calls)
        .contains(
          s"update -o Dir::Etc::sourcelist=$list -o Dir::Etc::sourceparts=-"
        ),
      Files.readString(calls)
    )
    check(
      "aptRepository: configured and offered means unchanged",
      sh(part(step, _.unless))._1 == 0
    )
    Files.writeString(dir.resolve("policy"), "foo:\n  Candidate: (none)\n")
    check(
      "aptRepository: a package no longer offered means it is needed",
      sh(part(step, _.unless))._1 != 0
    )
    val other = aptRepository(
      "repo",
      "https://apt.example.com/key.asc",
      keyring,
      list,
      "https://apt.example.com/deb stable contrib"
    )
    check(
      "aptRepository: a different line means it is needed",
      sh(part(other, _.unless))._1 != 0
    )
    sh(part(other, _.run))
    check(
      "aptRepository: and the run rewrites the line",
      Files.readString(Path.of(list)).contains("stable contrib") && sh(
        part(other, _.unless)
      )._1 == 0
    )
    check(
      "aptRepository: without update there is no apt-get call",
      !part(other, _.run).contains("apt-get")
    )
    Files.delete(Path.of(keyring))
    Files.writeString(dir.resolve("nokey"), "")
    val noKey = sh(part(other, _.run))
    check(
      "aptRepository: a key that cannot be fetched fails the run",
      noKey._1 != 0,
      noKey.toString
    )
    check(
      "aptRepository: and leaves it needed",
      sh(part(other, _.unless))._1 != 0
    )
    check(
      "aptRepository: a key URL that is not https is refused",
      scala.util
        .Try(aptRepository("x", "http://k/x", keyring, list, repo))
        .isFailure
    )
    check(
      "aptRepository: a relative keyring is refused",
      scala.util
        .Try(aptRepository("x", "https://k/x", "k.gpg", list, repo))
        .isFailure
    )
    check(
      "aptRepository: a repository with a quote is refused",
      scala.util
        .Try(aptRepository("x", "https://k/x", keyring, list, "https://r/ 'x'"))
        .isFailure
    )
    check(
      "aptRepository: a bad package name is refused",
      scala.util
        .Try(
          aptRepository("x", "https://k/x", keyring, list, repo, offers = "a b")
        )
        .isFailure
    )

  private def downloadChecks(): Unit =
    val dir = Files.createTempDirectory("download")
    val bin = dir.resolve("bin")
    Files.createDirectory(bin)
    val curl = bin.resolve("curl")
    // A stand-in curl: it copies the file `served` to the -o file, or fails when `fail` exists.
    Files.writeString(
      curl,
      s"""#!/bin/sh
         |while [ $$# -gt 0 ]; do [ "$$1" = -o ] && OUT="$$2"; shift; done
         |[ -e "$dir/fail" ] && exit 22
         |cat "$dir/served" > "$$OUT"
         |""".stripMargin
    )
    check(
      "download: the stand-in curl is executable",
      curl.toFile.setExecutable(true)
    )
    def sh(script: String): (Int, String) = runShell(
      s"PATH=$bin:$$PATH\n$script"
    )
    def serve(text: String): Unit = {
      val _ = Files.writeString(dir.resolve("served"), text)
    }
    def part(r: ApplyResource, pick: ApplyResource.Command => String): String =
      r match
        case c: ApplyResource.Command => pick(c)
        case other                    => s"not a command: $other"
    val img = s"$dir/img/a.qcow2"
    val step =
      download("img", "https://example.com/a.qcow2", img, magic = "QFI")
    serve("QFIdata")
    check(
      "download: no file means it is needed",
      sh(part(step, _.unless))._1 != 0
    )
    val ran = sh(part(step, _.run))
    check(
      "download: the run succeeds and puts the file in place",
      ran._1 == 0 && Files.readString(Path.of(img)) == "QFIdata",
      ran.toString
    )
    check(
      "download: and leaves no .part file",
      !Files.exists(Path.of(img + ".part"))
    )
    check(
      "download: a file that passes the checks means unchanged",
      sh(part(step, _.unless))._1 == 0
    )
    Files.writeString(Path.of(img), "XXXdata")
    check(
      "download: a file with the wrong magic means it is needed",
      sh(part(step, _.unless))._1 != 0
    )
    sh(part(step, _.run))
    check(
      "download: and the run replaces it",
      Files.readString(Path.of(img)) == "QFIdata"
    )
    Files.delete(Path.of(img))
    serve("XXXdata")
    val wrong = sh(part(step, _.run))
    check(
      "download: a download with the wrong magic fails, says so and leaves nothing",
      wrong._1 != 0 && wrong._2.contains("not what was expected") && !Files
        .exists(Path.of(img)) && !Files.exists(Path.of(img + ".part")),
      wrong.toString
    )
    Files.writeString(dir.resolve("fail"), "")
    val failed = sh(part(step, _.run))
    check(
      "download: a failing curl fails the run and names the file to put there",
      failed._1 != 0 && failed._2.contains(s"put the file at $img"),
      failed.toString
    )
    Files.delete(dir.resolve("fail"))
    val skipped = download(
      "img",
      "https://example.com/a.qcow2",
      img,
      magic = "QFI",
      skipIf = "true"
    )
    check(
      "download: skipIf true means unchanged without the file",
      sh(part(skipped, _.unless))._1 == 0
    )
    val notSkipped = download(
      "img",
      "https://example.com/a.qcow2",
      img,
      magic = "QFI",
      skipIf = "false"
    )
    check(
      "download: skipIf false means the checks decide",
      sh(part(notSkipped, _.unless))._1 != 0
    )
    val sum = sh("printf QFIdata | sha256sum | cut -d' ' -f1")._2
    val summed =
      download("img", "https://example.com/a.qcow2", img, sha256 = sum)
    serve("QFIdata")
    check(
      "download: a matching checksum is accepted",
      sh(part(summed, _.run))._1 == 0 && sh(part(summed, _.unless))._1 == 0
    )
    val badSum =
      download("img", "https://example.com/a.qcow2", img, sha256 = "0" * 64)
    check(
      "download: a file with another checksum means it is needed",
      sh(part(badSum, _.unless))._1 != 0
    )
    check(
      "download: a bad checksum is refused",
      scala.util
        .Try(download("x", "https://e/x", img, sha256 = "abc"))
        .isFailure
    )
    check(
      "download: a relative path is refused",
      scala.util.Try(download("x", "https://e/x", "a.qcow2")).isFailure
    )
    check(
      "download: a path with .. is refused",
      scala.util.Try(download("x", "https://e/x", "/a/../b")).isFailure
    )
    check(
      "download: a URL with a quote is refused",
      scala.util.Try(download("x", "https://e/'x", img)).isFailure
    )

  private def archiveFilesChecks(): Unit =
    val dir = Files.createTempDirectory("archive")
    val bin = dir.resolve("bin")
    Files.createDirectory(bin)
    val curl = bin.resolve("curl")
    Files.writeString(
      curl,
      s"""#!/bin/sh
         |while [ $$# -gt 0 ]; do [ "$$1" = -o ] && OUT="$$2"; shift; done
         |cat "$dir/served.tar.gz" > "$$OUT"
         |""".stripMargin
    )
    check(
      "archiveFiles: the stand-in curl is executable",
      curl.toFile.setExecutable(true)
    )
    def sh(script: String): (Int, String) = runShell(
      s"PATH=$bin:$$PATH\n$script"
    )
    def part(r: ApplyResource, pick: ApplyResource.Command => String): String =
      r match
        case c: ApplyResource.Command => pick(c)
        case other                    => s"not a command: $other"
    val made = sh(
      s"""cd $dir && mkdir -p pkg-1/sub && printf 'one' > pkg-1/one && printf 'two' > pkg-1/sub/two && tar czf served.tar.gz pkg-1"""
    )
    check("archiveFiles: the test archive is made", made._1 == 0, made.toString)
    val t1 = s"$dir/out/bin/one"
    val t2 = s"$dir/out/lib/two"
    val step = archiveFiles(
      "tools",
      "https://example.com/pkg.tar.gz",
      List("pkg-1/one" -> t1, "pkg-1/sub/two" -> t2)
    )
    check(
      "archiveFiles: nothing installed means it is needed",
      sh(part(step, _.unless))._1 != 0
    )
    val ran = sh(part(step, _.run))
    check("archiveFiles: the run succeeds", ran._1 == 0, ran.toString)
    check(
      "archiveFiles: both files are in place, with their directories made",
      Files.readString(Path.of(t1)) == "one" && Files.readString(
        Path.of(t2)
      ) == "two"
    )
    check(
      "archiveFiles: and executable",
      Files.isExecutable(Path.of(t1)) && Files.isExecutable(Path.of(t2))
    )
    check(
      "archiveFiles: everything there means unchanged",
      sh(part(step, _.unless))._1 == 0
    )
    Files.delete(Path.of(t2))
    check(
      "archiveFiles: one missing means it is needed",
      sh(part(step, _.unless))._1 != 0
    )
    val missing = archiveFiles(
      "tools",
      "https://example.com/pkg.tar.gz",
      List("pkg-1/nothing" -> s"$dir/out/x")
    )
    val bad = sh(part(missing, _.run))
    check(
      "archiveFiles: a file not in the archive fails the run and says so",
      bad._1 != 0 && bad._2.contains("pkg-1/nothing is not in the archive"),
      bad.toString
    )
    val data = archiveFiles(
      "data",
      "https://example.com/pkg.tar.gz",
      List("pkg-1/one" -> s"$dir/out/data"),
      mode = "0644"
    )
    sh(part(data, _.run))
    check(
      "archiveFiles: mode 0644 gives a file that is not executable",
      Files.exists(Path.of(s"$dir/out/data")) && !Files.isExecutable(
        Path.of(s"$dir/out/data")
      ) && sh(part(data, _.unless))._1 == 0
    )
    check(
      "archiveFiles: a path with .. inside is refused",
      scala.util
        .Try(archiveFiles("x", "https://e/x", List("../one" -> t1)))
        .isFailure
    )
    check(
      "archiveFiles: a relative target is refused",
      scala.util
        .Try(archiveFiles("x", "https://e/x", List("one" -> "bin/one")))
        .isFailure
    )
    check(
      "archiveFiles: a bad mode is refused",
      scala.util
        .Try(archiveFiles("x", "https://e/x", List("one" -> t1), mode = "755"))
        .isFailure
    )
    check(
      "archiveFiles: no files is refused",
      scala.util.Try(archiveFiles("x", "https://e/x", Nil)).isFailure
    )

  // A small Keystone in Python (projects, users, roles, services, endpoints and tokens in memory), for the helper
  // that keystoneEntries writes.
  private val fakeKeystone: String =
    """import json, sys, uuid
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import urlparse, parse_qs
DB = {'projects': [{'id':'p-admin','name':'admin'}], 'users':[{'id':'u-admin','name':'admin','password':'adminpw'}], 'roles':[{'id':'r-admin','name':'admin'}], 'services':[], 'endpoints':[], 'grants':[], 'domains':[]}
class H(BaseHTTPRequestHandler):
    def log_message(self,*a): pass
    def send(self,code,obj=None,headers=None):
        b=json.dumps(obj).encode() if obj is not None else b''
        self.send_response(code)
        for k,v in (headers or {}).items(): self.send_header(k,v)
        self.send_header('Content-Length',str(len(b))); self.end_headers(); self.wfile.write(b)
    def body(self):
        n=int(self.headers.get('Content-Length') or 0); return json.loads(self.rfile.read(n)) if n else None
    def do_GET(self):
        u=urlparse(self.path); q={k:v[0] for k,v in parse_qs(u.query).items()}; coll=u.path.strip('/').split('/')[-1]
        if coll=='dump': return self.send(200,DB)
        items=[x for x in DB.get(coll,[]) if all(str(x.get(k))==v for k,v in q.items())]
        self.send(200,{coll:[{k:v for k,v in x.items() if k!='password'} for x in items]})
    def do_POST(self):
        u=urlparse(self.path); b=self.body()
        if u.path.endswith('/auth/tokens'):
            us=b['auth']['identity']['password']['user']; dn=us['domain']['name']
            did='default' if dn=='Default' else next((d['id'] for d in DB['domains'] if d['name']==dn),None)
            usr=next((x for x in DB['users'] if x['name']==us['name'] and x['password']==us['password'] and x.get('domain_id','default')==did),None)
            if not usr: return self.send(401,{})
            if 'scope' not in b['auth']: return self.send(201,{'token':{}},{'X-Subject-Token':'tok'})
            proj=b['auth']['scope']['project']['name']
            if proj not in [p['name'] for p in DB['projects']]: return self.send(401,{})
            if us['name']!='admin' and not any(g[0]==usr['id'] and g[1]==next(p['id'] for p in DB['projects'] if p['name']==proj) for g in DB['grants']): return self.send(401,{})
            return self.send(201,{'token':{}},{'X-Subject-Token':'tok'})
        coll=u.path.strip('/').split('/')[-1]; key=coll[:-1]; obj=dict(b[key]); obj['id']=str(uuid.uuid4()); DB[coll].append(obj); self.send(201,{key:{k:v for k,v in obj.items() if k!='password'}})
    def do_PATCH(self):
        u=urlparse(self.path); b=self.body(); parts=u.path.strip('/').split('/'); coll,i=parts[-2],parts[-1]; key=coll[:-1]
        for x in DB[coll]:
            if x['id']==i: x.update(b[key])
        self.send(200,{})
    def do_HEAD(self):
        p=urlparse(self.path).path.strip('/').split('/')
        self.send(204 if (p[-3],p[-5],p[-1]) in [tuple(g) for g in DB['grants']] else 404)
    def do_PUT(self):
        p=urlparse(self.path).path.strip('/').split('/')
        DB['grants'].append((p[-3],p[-5],p[-1])); self.send(204)
    def do_DELETE(self):
        parts=urlparse(self.path).path.strip('/').split('/'); coll,i=parts[-2],parts[-1]
        if coll=='domains' and any(x['id']==i and x.get('enabled',True) for x in DB[coll]): return self.send(403,{})
        DB[coll]=[x for x in DB[coll] if x['id']!=i]
        if coll=='services': DB['endpoints']=[e for e in DB['endpoints'] if e['service_id']!=i]
        self.send(204)
HTTPServer(('127.0.0.1',int(sys.argv[1])),H).serve_forever()
"""

  // A small stand-in for Keycloak's admin API: realm `k8s` (more can be made), with clients, groups and users in memory.
  private val fakeKeycloak: String =
    """import json, sys, uuid
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import urlparse, parse_qs
def new_realm():
    return {'clients': [], 'groups': [], 'users': []}
REALMS = {'k8s': new_realm()}
class H(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def send(self, code, obj=None, headers=None):
        b = json.dumps(obj).encode() if obj is not None else b''
        self.send_response(code)
        for k, v in (headers or {}).items(): self.send_header(k, v)
        self.send_header('Content-Length', str(len(b))); self.end_headers(); self.wfile.write(b)
    def body(self):
        n = int(self.headers.get('Content-Length') or 0)
        return self.rfile.read(n).decode() if n else ''
    def authed(self):
        return self.headers.get('Authorization') == 'Bearer tok'
    def route(self):
        u = urlparse(self.path); parts = u.path.strip('/').split('/')
        realm = REALMS.get(parts[2]) if len(parts) > 2 else None
        return u, parts, realm
    def token(self, parts, form):
        if parts[1] == 'master':
            ok = form.get('username') == ['admin'] and form.get('password') == ['adminpw'] and form.get('client_id') == ['admin-cli']
            return self.send(200, {'access_token': 'tok'}) if ok else self.send(401, {})
        realm = REALMS.get(parts[1])
        if realm is None or not any(c['clientId'] == form.get('client_id', [''])[0] for c in realm['clients']): return self.send(401, {})
        ok = any(x['username'] == form.get('username', [''])[0] and x.get('password') == form.get('password', [''])[0] for x in realm['users'])
        return self.send(200, {'access_token': 'user'}) if ok else self.send(401, {})
    def do_POST(self):
        u, parts, realm = self.route()
        if u.path.endswith('/protocol/openid-connect/token'):
            return self.token(parts, parse_qs(self.body()))
        if not self.authed(): return self.send(401, {})
        b = json.loads(self.body())
        if parts == ['admin', 'realms']:
            REALMS[b['realm']] = new_realm(); return self.send(201)
        if realm is None: return self.send(404, {})
        loc = lambda i: {'Location': 'http://x/' + u.path + '/' + i}
        if parts[3:] == ['clients']:
            c = dict(b); c['id'] = str(uuid.uuid4()); c['mappers'] = []; realm['clients'].append(c); return self.send(201)
        if parts[3:] == ['groups']:
            g = dict(b); g['id'] = str(uuid.uuid4()); realm['groups'].append(g); return self.send(201, None, loc(g['id']))
        if parts[3:] == ['users']:
            x = dict(b); x['id'] = str(uuid.uuid4()); x['groups'] = []; realm['users'].append(x); return self.send(201, None, loc(x['id']))
        if len(parts) == 7 and parts[5:] == ['protocol-mappers', 'models']:
            c = next(x for x in realm['clients'] if x['id'] == parts[4]); m = dict(b); m['id'] = str(uuid.uuid4()); c['mappers'].append(m); return self.send(201)
        self.send(404, {})
    def do_GET(self):
        u, parts, realm = self.route()
        if not self.authed(): return self.send(401, {})
        if realm is None: return self.send(404, {})
        q = parse_qs(u.query)
        if len(parts) == 3: return self.send(200, {'realm': parts[2]})
        if parts[3:] == ['clients']:
            cid = q.get('clientId', [None])[0]
            return self.send(200, [c for c in realm['clients'] if cid is None or c['clientId'] == cid])
        if parts[3:] == ['groups']:
            n = q.get('search', [None])[0]
            return self.send(200, [g for g in realm['groups'] if n is None or g['name'] == n])
        if parts[3:] == ['users']:
            n = q.get('username', [None])[0]
            return self.send(200, [{k: v for k, v in x.items() if k not in ('password', 'groups')} for x in realm['users'] if n is None or x['username'] == n])
        if parts[3] == 'users' and parts[5:] == ['groups']:
            x = next((x for x in realm['users'] if x['id'] == parts[4]), None)
            return self.send(200, [{'id': g} for g in x['groups']]) if x else self.send(404, {})
        c = next((x for x in realm['clients'] if len(parts) > 4 and x['id'] == parts[4]), None)
        if c is None: return self.send(404, {})
        if parts[5:] == ['client-secret']: return self.send(200, {'type': 'secret', 'value': c.get('secret')})
        if parts[5:] == ['protocol-mappers', 'models']: return self.send(200, c['mappers'])
        self.send(404, {})
    def do_PUT(self):
        u, parts, realm = self.route()
        if not self.authed() or realm is None: return self.send(404, {})
        b = json.loads(self.body()) if parts[3] != 'users' or len(parts) < 7 else {}
        if parts[3] == 'users':
            x = next((x for x in realm['users'] if x['id'] == parts[4]), None)
            if x is None: return self.send(404, {})
            if len(parts) == 5:
                keep = {'id': x['id'], 'groups': x['groups'], 'password': x.get('password')}; x.clear(); x.update(b); x.update(keep); return self.send(204)
            if parts[5] == 'reset-password':
                x['password'] = b['value']; return self.send(204)
            if parts[5] == 'groups':
                if parts[6] not in x['groups']: x['groups'].append(parts[6])
                return self.send(204)
        c = next((x for x in realm['clients'] if x['id'] == parts[4]), None)
        if c is None: return self.send(404, {})
        if len(parts) == 5:
            mappers = c['mappers']; c.clear(); c.update(b); c['id'] = parts[4]; c['mappers'] = mappers; return self.send(204)
        if len(parts) == 8:
            c['mappers'] = [dict(b, id=parts[7]) if m['id'] == parts[7] else m for m in c['mappers']]; return self.send(204)
        self.send(404, {})
    def do_DELETE(self):
        u, parts, realm = self.route()
        if not self.authed() or realm is None or parts[3] != 'users': return self.send(404, {})
        x = next((x for x in realm['users'] if x['id'] == parts[4]), None)
        if x is not None and parts[6] in x['groups']: x['groups'].remove(parts[6])
        self.send(204)
HTTPServer(('127.0.0.1', int(sys.argv[1])), H).serve_forever()
"""

  private def keycloakClientChecks(): Unit =
    val dir = Files.createTempDirectory("keycloak")
    val server = dir.resolve("fake_kc.py")
    Files.writeString(server, fakeKeycloak)
    val port =
      val sock = new java.net.ServerSocket(0)
      try sock.getLocalPort
      finally sock.close()
    val proc = new ProcessBuilder("python3", server.toString, port.toString)
      .redirectErrorStream(true)
      .start()
    try
      def up: Boolean =
        scala.util.Try(new java.net.Socket("127.0.0.1", port).close()).isSuccess
      var tries = 0
      while !up && tries < 50 do
        Thread.sleep(100)
        tries += 1
      check("keycloakClient: the fake Keycloak is up", up)
      def fileText(r: ApplyResource): String = r match
        case f: ApplyResource.File =>
          f.content match
            case Some(ApplyResource.Content.Hidden(secret)) => secret.reveal
            case other => s"not hidden text: $other"
        case other => s"not a file: $other"
      def part(
          r: ApplyResource,
          pick: ApplyResource.Command => String
      ): String =
        r match
          case c: ApplyResource.Command => pick(c)
          case other                    => s"not a command: $other"
      def client(
          secret: String,
          realm: String = "k8s",
          mapper: Boolean = true,
          redirect: String = "https://g.example.com/login/generic_oauth"
      ) =
        Resources.keycloakClient(
          "create the client",
          s"http://127.0.0.1:$port",
          realm,
          "grafana",
          "Grafana",
          Secret(secret),
          Secret("adminpw"),
          "/no/ca.crt",
          "https://g.example.com",
          "https://g.example.com",
          List(redirect),
          groupsMapper = mapper
        )
      def helperRun(
          h: ApplyResource,
          name: String,
          arg: String
      ): (Int, String) =
        val script = dir.resolve(s"$name.py")
        Files.writeString(script, fileText(h))
        runShell(s"python3 -I $script $arg")
      val (helper, ensure) = client("s\"e\\cret1")
      check(
        "keycloakClient: the helper is a secret file named for the client",
        helper.id == "file[/usr/local/sbin/orphera-keycloak-grafana]"
      )
      check(
        "keycloakClient: the command runs the helper and is guarded by its check",
        part(ensure, _.run).contains("orphera-keycloak-grafana' ensure") &&
          part(ensure, _.unless).contains("check"),
        part(ensure, _.run)
      )
      check(
        "keycloakClient: no client fails the check",
        helperRun(helper, "h1", "check")._1 != 0
      )
      val made = helperRun(helper, "h1", "ensure")
      check(
        "keycloakClient: ensure makes the client",
        made._1 == 0 && made._2.contains("client grafana in realm k8s ready"),
        made.toString
      )
      check(
        "keycloakClient: then the check passes (a secret with a quote and a backslash works)",
        helperRun(helper, "h1", "check")._1 == 0,
        helperRun(helper, "h1", "check").toString
      )
      check(
        "keycloakClient: ensure again changes nothing and succeeds",
        helperRun(helper, "h1", "ensure")._1 == 0 &&
          helperRun(helper, "h1", "check")._1 == 0
      )
      val (changedSecret, _) = client("another")
      check(
        "keycloakClient: a different secret is needed",
        helperRun(changedSecret, "h2", "check")._1 != 0
      )
      check(
        "keycloakClient: ensure puts it right",
        helperRun(changedSecret, "h2", "ensure")._1 == 0 &&
          helperRun(changedSecret, "h2", "check")._1 == 0
      )
      val (moved, _) = client("another", redirect = "https://other/cb")
      check(
        "keycloakClient: a different redirect URI is needed, then put right",
        helperRun(moved, "h3", "check")._1 != 0 &&
          helperRun(moved, "h3", "ensure")._1 == 0 &&
          helperRun(moved, "h3", "check")._1 == 0
      )
      val (noMapper, _) =
        client("another", redirect = "https://other/cb", mapper = false)
      check(
        "keycloakClient: without the mapper the check passes and ensure still succeeds",
        helperRun(noMapper, "h4", "check")._1 == 0 &&
          helperRun(noMapper, "h4", "ensure")._1 == 0
      )
      val (noRealm, _) = client("another", realm = "nope")
      check(
        "keycloakClient: a missing realm fails ensure and the check",
        helperRun(noRealm, "h5", "check")._1 != 0 &&
          helperRun(noRealm, "h5", "ensure")._1 != 0 &&
          helperRun(noRealm, "h5", "ensure")._2
            .contains("realm nope not found"),
        helperRun(noRealm, "h5", "ensure").toString
      )
      check(
        "keycloakClient: a wrong admin password fails",
        helperRun(
          Resources
            .keycloakClient(
              "x",
              s"http://127.0.0.1:$port",
              "k8s",
              "grafana",
              "Grafana",
              Secret("s"),
              Secret("wrong"),
              "/no/ca.crt",
              "https://g",
              "https://g",
              List("https://g/cb")
            )
            ._1,
          "h6",
          "ensure"
        )._1 != 0
      )
      check(
        "keycloakClient: an odd realm name is refused",
        scala.util.Try(client("s", realm = "k8s;x")).isFailure
      )
      // a public client, then a realm with groups and users that logs in through it
      val (pub, pubEnsure) = Resources.keycloakPublicClient(
        "public client",
        s"http://127.0.0.1:$port",
        "k8s",
        "kubernetes",
        "Kubernetes",
        Secret("adminpw"),
        "/no/ca.crt",
        List("http://localhost:8000/*"),
        pkce = true,
        directGrants = true
      )
      check(
        "keycloakPublicClient: no client fails the check, ensure makes it, then the check passes",
        helperRun(pub, "p1", "check")._1 != 0 &&
          helperRun(pub, "p1", "ensure")._1 == 0 &&
          helperRun(pub, "p1", "check")._1 == 0 &&
          part(pubEnsure, _.run).contains("orphera-keycloak-kubernetes")
      )
      def realmOf(
          pw: String,
          admin: String = "adminpw",
          realm: String = "k8s"
      ) =
        Resources.keycloakRealm(
          "realm",
          s"http://127.0.0.1:$port",
          realm,
          "Kubernetes",
          List("k8s-admins", "k8s-viewers"),
          List(
            Resources.KeycloakUser(
              "k8sadmin",
              Secret(pw),
              Some("k8s-admins"),
              "Kubernetes",
              "Admin",
              "k8sadmin@example.com"
            ),
            Resources.KeycloakUser(
              "k8snogroup",
              Secret("np\"w"),
              None,
              "Kubernetes",
              "Nogroup",
              "k8snogroup@example.com"
            )
          ),
          Secret(admin),
          "/no/ca.crt",
          loginClient = Some("kubernetes")
        )
      val (rh1, re1) = realmOf("pw1")
      check(
        "keycloakRealm: the helper is named for the realm and guarded by its check",
        rh1.id == "file[/usr/local/sbin/orphera-keycloak-realm-k8s]" &&
          part(re1, _.unless).contains("check"),
        rh1.id
      )
      check(
        "keycloakRealm: nothing there fails the check",
        helperRun(rh1, "r1", "check")._1 != 0
      )
      val rmade = helperRun(rh1, "r1", "ensure")
      check(
        "keycloakRealm: ensure makes the groups and users",
        rmade._1 == 0 && rmade._2.contains("k8sadmin, k8snogroup"),
        rmade.toString
      )
      check(
        "keycloakRealm: then the check passes, with the logins proved (a quote in a password works)",
        helperRun(rh1, "r1", "check")._1 == 0,
        helperRun(rh1, "r1", "check").toString
      )
      check(
        "keycloakRealm: ensure again succeeds and changes nothing",
        helperRun(rh1, "r1", "ensure")._1 == 0 &&
          helperRun(rh1, "r1", "check")._1 == 0
      )
      val (rh2, _) = realmOf("pw2")
      check(
        "keycloakRealm: a different password is needed, then put right",
        helperRun(rh2, "r2", "check")._1 != 0 &&
          helperRun(rh2, "r2", "ensure")._1 == 0 &&
          helperRun(rh2, "r2", "check")._1 == 0
      )
      val (rh3, _) = realmOf("pw2", realm = "fresh")
      check(
        "keycloakRealm: a missing realm is made",
        helperRun(rh3, "r3", "check")._1 != 0 &&
          helperRun(rh3, "r3", "ensure")._2.contains("realm fresh created"),
        helperRun(rh3, "r3", "ensure").toString
      )
      val (rh4, _) = realmOf("pw2", admin = "wrong")
      check(
        "keycloakRealm: a wrong admin password fails",
        helperRun(rh4, "r4", "ensure")._1 != 0
      )
      check(
        "keycloakRealm: a user in a group that is not made is refused",
        scala.util
          .Try(
            Resources.keycloakRealm(
              "x",
              "http://k",
              "k8s",
              "K",
              List("a"),
              List(
                Resources.KeycloakUser(
                  "u",
                  Secret("p"),
                  Some("b"),
                  "F",
                  "L",
                  "u@x"
                )
              ),
              Secret("p"),
              "/ca"
            )
          )
          .isFailure
      )
    finally proc.destroy()

  private def keystoneChecks(): Unit =
    val dir = Files.createTempDirectory("keystone")
    val server = dir.resolve("fake_ks.py")
    Files.writeString(server, fakeKeystone)
    val port =
      val sock = new java.net.ServerSocket(0)
      try sock.getLocalPort
      finally sock.close()
    val proc = new ProcessBuilder("python3", server.toString, port.toString)
      .redirectErrorStream(true)
      .start()
    try
      def up: Boolean =
        scala.util.Try(new java.net.Socket("127.0.0.1", port).close()).isSuccess
      var tries = 0
      while !up && tries < 50 do
        Thread.sleep(100)
        tries += 1
      check("keystone: the fake Keystone is up", up)
      val url = s"http://127.0.0.1:$port"
      def exec(r: ApplyResource, verb: String): (Int, String) = r match
        case e: ApplyResource.KeystoneEntries =>
          runShell(Resources.keystoneCommandLine(e, verb))
        case other => (1, s"not keystone entries: $other")
      def entries(password: String, urlPath: String) =
        keystoneEntries(
          "register placement",
          "placement",
          Secret(password),
          List(
            KeystoneService(
              "placement",
              "placement",
              s"http://tst13:8780$urlPath"
            )
          ),
          url,
          Secret("adminpw"),
          "/no/ca.crt",
          roles = List("creator")
        )
      val ensure = entries("p\"w\\1", "")
      check(
        "keystone: one typed resource, named by its label",
        ensure.id == "keystone_entries[register placement]",
        ensure.id
      )
      def run(arg: String): (Int, String) = exec(ensure, arg)
      check(
        "keystone: nothing registered fails the check",
        run("check")._1 != 0
      )
      check("keystone: and exists finds nothing", run("exists")._1 != 0)
      val made = run("ensure")
      check(
        "keystone: ensure succeeds",
        made._1 == 0 && made._2.contains("registered placement"),
        made.toString
      )
      check(
        "keystone: then the check passes (a password with a quote and a backslash works)",
        run("check")._1 == 0,
        run("check").toString
      )
      check("keystone: and exists finds the entries", run("exists")._1 == 0)
      // The role service is part of the registration: Nova's service token is accepted by Cinder only with it.
      val dropRole =
        runShell(
          "python3 -c \"import json,urllib.request as u; b='" + url + "/v3'; " +
            "r=json.load(u.urlopen(b+'/roles?name=service'))['roles'][0]['id']; " +
            "u.urlopen(u.Request(b+'/roles/'+r, method='DELETE'))\""
        )
      check(
        "keystone: the role service is made, and the check fails without it",
        dropRole._1 == 0 && run("check")._1 != 0 &&
          run("check")._2.contains("service"),
        dropRole.toString + run("check").toString
      )
      check(
        "keystone: ensure makes the role service again",
        run("ensure")._1 == 0 && run("check")._1 == 0,
        run("check").toString
      )
      check(
        "keystone: ensure again changes nothing and succeeds",
        run("ensure")._1 == 0 && run("check")._1 == 0
      )
      val urlHelper = entries("p\"w\\1", "/v2")
      check(
        "keystone: another endpoint URL fails the check",
        exec(urlHelper, "check")._1 != 0
      )
      check(
        "keystone: ensure puts the URL right",
        exec(urlHelper, "ensure")._1 == 0 && exec(urlHelper, "check")._1 == 0
      )
      val pwHelper = entries("another", "/v2")
      check(
        "keystone: another password fails the check",
        exec(pwHelper, "check")._1 != 0
      )
      check(
        "keystone: ensure sets the password",
        exec(pwHelper, "ensure")._1 == 0 && exec(pwHelper, "check")._1 == 0
      )
      val gone = absentKeystoneEntries(
        "remove placement",
        "placement",
        List("placement"),
        url,
        Secret("adminpw"),
        "/no/ca.crt"
      )
      val removed = exec(pwHelper, "remove")
      check(
        "keystone: remove succeeds",
        removed._1 == 0 && removed._2.contains("removed placement"),
        removed.toString
      )
      check(
        "keystone: and nothing is left",
        exec(pwHelper, "exists")._1 != 0 && exec(pwHelper, "check")._1 != 0
      )
      check(
        "keystone: removing again succeeds",
        exec(pwHelper, "remove")._1 == 0
      )
      check(
        "keystone: a name with a space is refused",
        scala.util
          .Try(
            keystoneEntries(
              "x",
              "a b",
              Secret("x"),
              List(KeystoneService("a", "a", "http://h")),
              url,
              Secret("x"),
              "/ca"
            )
          )
          .isFailure
      )
      val userHelper = keystoneEntries(
        "register a user",
        "plain",
        Secret("pw"),
        Nil,
        url,
        Secret("adminpw"),
        "/no/ca.crt"
      )
      def userRun(arg: String): (Int, String) =
        exec(userHelper, arg)
      check(
        "keystone: a user without services fails the check before it exists",
        userRun("check")._1 != 0 && userRun("exists")._1 != 0
      )
      check(
        "keystone: ensure makes only the user, and the check then passes",
        userRun("ensure")._1 == 0 && userRun("check")._1 == 0 && userRun(
          "exists"
        )._1 == 0,
        userRun("check").toString
      )
      val userRemoved = userRun("remove")
      check(
        "keystone: remove takes the user away",
        userRemoved._1 == 0 && userRun("exists")._1 != 0,
        userRemoved.toString
      )
      // A domain with its admin (Heat's stack domain, Magnum's trustee domain), and a service on top.
      def dumpDb: String =
        scala.util.Using.resource(
          java.net.URI.create(s"$url/dump").toURL.openStream()
        )(in => new String(in.readAllBytes(), "UTF-8"))
      def domainEntries(password: String) =
        keystoneEntries(
          "register heat",
          "heat",
          Secret("heatpw"),
          List(
            KeystoneService(
              "heat",
              "orchestration",
              "http://tst20:8004/v1/%(tenant_id)s"
            ),
            KeystoneService(
              "heat-cfn",
              "cloudformation",
              "http://tst20:8000/v1"
            )
          ),
          url,
          Secret("adminpw"),
          "/no/ca.crt",
          roles = List("heat_stack_owner", "heat_stack_user"),
          domain = Some(
            KeystoneDomain(
              "heat",
              "Owns stack users",
              "heat_domain_admin",
              Secret(password)
            )
          )
        )
      val domHelper = domainEntries("dom\"pw")
      def domRun(arg: String): (Int, String) =
        exec(domHelper, arg)
      check(
        "keystone: a domain registration fails the check before it exists",
        domRun("check")._1 != 0 && domRun("exists")._1 != 0
      )
      val domMade = domRun("ensure")
      check(
        "keystone: ensure makes the domain, its admin and the services",
        domMade._1 == 0 && domMade._2.contains("domain heat") && domMade._2
          .contains("orchestration cloudformation"),
        domMade.toString
      )
      check(
        "keystone: the domain registration then passes the check",
        domRun("check")._1 == 0,
        domRun("check").toString
      )
      check(
        "keystone: and ensure again changes nothing",
        domRun("ensure")._1 == 0 && domRun("check")._1 == 0 && dumpDb
          .split("\"name\": \"heat_domain_admin\"")
          .length == 2
      )
      val domPwHelper = domainEntries("another")
      check(
        "keystone: another domain admin password fails the check",
        exec(domPwHelper, "check")._1 != 0
      )
      check(
        "keystone: ensure sets it",
        exec(domPwHelper, "ensure")._1 == 0 && exec(
          domPwHelper,
          "check"
        )._1 == 0
      )
      // The service makes a user and a project of its own in the domain, as Heat does for stacks.
      val domainId =
        "\"name\": \"heat\", \"description\": \"Owns stack users\", \"id\": \"([^\"]+)\"".r
          .findFirstMatchIn(dumpDb)
          .map(_.group(1))
          .getOrElse("none")
      check(
        "keystone: the domain is in the database",
        domainId != "none",
        dumpDb
      )
      val seeded = runShell(
        s"""python3 -I -c "
import json, urllib.request
def post(path, body):
    r = urllib.request.Request('$url/v3/' + path, data=json.dumps(body).encode(), method='POST')
    urllib.request.urlopen(r)
post('users', {'user': {'name': 'stack-user', 'domain_id': '$domainId', 'password': 'x'}})
post('projects', {'project': {'name': 'stack-project', 'domain_id': '$domainId'}})
" """
      )
      check(
        "keystone: a stack user and project are made in the domain",
        seeded._1 == 0 && dumpDb.contains("stack-user") && dumpDb.contains(
          "stack-project"
        ),
        seeded.toString
      )
      val domRemoved = exec(domPwHelper, "remove")
      check(
        "keystone: remove succeeds and says what went",
        domRemoved._1 == 0 && domRemoved._2.contains("domain heat"),
        domRemoved.toString
      )
      check(
        "keystone: the domain, its users and projects, and the services are all gone",
        domRun("exists")._1 != 0 && !dumpDb.contains("stack-user") && !dumpDb
          .contains("stack-project") && !dumpDb.contains("heat_domain_admin"),
        dumpDb
      )
      check(
        "keystone: removing a domain registration again succeeds",
        domRun("remove")._1 == 0
      )
      check(
        "keystone: a domain name with a space is refused",
        scala.util
          .Try(
            keystoneEntries(
              "x",
              "a",
              Secret("x"),
              Nil,
              url,
              Secret("x"),
              "/ca",
              domain = Some(KeystoneDomain("a b", "d", "adm", Secret("x")))
            )
          )
          .isFailure
      )
      check(
        "keystone: an endpoint that is not a URL is refused",
        scala.util
          .Try(
            keystoneEntries(
              "x",
              "a",
              Secret("x"),
              List(KeystoneService("a", "a", "tst13:80")),
              url,
              Secret("x"),
              "/ca"
            )
          )
          .isFailure
      )
      check(
        "keystone: a password with a non-ASCII character is refused",
        scala.util
          .Try(
            keystoneEntries(
              "x",
              "a",
              Secret("pä"),
              List(KeystoneService("a", "a", "http://h")),
              url,
              Secret("x"),
              "/ca"
            )
          )
          .isFailure
      )
      // Swift: the admin endpoint has no project in its URL, the other two have.
      val swiftPublic = "http://rgw:8080/swift/v1/AUTH_%(project_id)s"
      val swiftAdmin = "http://rgw:8080/swift/v1"
      def swiftEntries(adminUrl: String) =
        keystoneEntries(
          "register object storage",
          "rgw",
          Secret("rgwpw"),
          List(
            KeystoneService(
              "swift",
              "object-store",
              swiftPublic,
              Some(adminUrl)
            ),
            KeystoneService("s3", "s3", "http://rgw:8080")
          ),
          url,
          Secret("adminpw"),
          "/no/ca.crt",
          roles = List("member")
        )
      val swiftHelper = swiftEntries(swiftAdmin)
      def swiftRun(arg: String): (Int, String) =
        exec(swiftHelper, arg)
      check(
        "keystone: object storage fails the check before it exists",
        swiftRun("check")._1 != 0
      )
      check(
        "keystone: ensure makes both services",
        swiftRun("ensure")._1 == 0 && swiftRun("check")._1 == 0,
        swiftRun("check").toString
      )
      val swiftDb = dumpDb
      check(
        "keystone: the admin endpoint has its own URL and the other two the project one",
        swiftDb
          .split(
            java.util.regex.Pattern.quote("\"url\": \"" + swiftPublic + "\"")
          )
          .length == 3 &&
          swiftDb
            .split(
              java.util.regex.Pattern.quote("\"url\": \"" + swiftAdmin + "\"")
            )
            .length == 2,
        swiftDb
      )
      val swiftOtherHelper = swiftEntries("http://rgw:8080/swift/v2")
      check(
        "keystone: another admin URL fails the check",
        exec(swiftOtherHelper, "check")._1 != 0
      )
      check(
        "keystone: ensure puts the admin URL right and leaves the others",
        exec(swiftOtherHelper, "ensure")._1 == 0 && exec(
          swiftOtherHelper,
          "check"
        )._1 == 0 && swiftRun("check")._1 != 0
      )
      check(
        "keystone: an admin URL that is not a URL is refused",
        scala.util.Try(swiftEntries("rgw:8080")).isFailure
      )
      check(
        "keystone: object storage is removed with its user",
        exec(swiftOtherHelper, "remove")._1 == 0 && exec(
          swiftOtherHelper,
          "exists"
        )._1 != 0
      )
      // The agent's typed call
      val typed = entries("pw", "")
      check(
        "keystone: read by the agent, with the secrets only in the arguments",
        Apply
          .probe(typed)
          .exists(p =>
            p.kind == "keystone_entries" && p.target == url &&
              p.args.get("ca").contains("/no/ca.crt") &&
              p.args.get("admin_password").contains("adminpw") &&
              p.args.get("name").contains("placement") &&
              p.args.get("password").contains("pw") &&
              p.args.get("roles").contains("creator") &&
              p.args
                .get("services")
                .contains("placement\tplacement\thttp://tst13:8780\t")
          ) && Apply
          .probe(gone)
          .exists(p =>
            p.kind == "keystone_exists" && p.target == url &&
              p.args.get("service_types").contains("placement") &&
              p.args.get("name").contains("placement")
          )
      )
      class KeystoneTarget(values: Map[String, Map[String, String]])
          extends TypedTarget(values):
        var changes: Vector[KeystoneChange] = Vector.empty
        override def keystone(
            label: String,
            cs: List[KeystoneChange],
            fallback: String,
            timeout: Int
        ): IO[Unit] = IO { changes ++= cs }
      def keystoneFor(
          values: Map[String, Map[String, String]],
          r: ApplyResource
      ): (Vector[KeystoneChange], Ran) =
        val t = new KeystoneTarget(values)
        val ran = applyTo(t, List(r))
        (t.changes, ran)
      val (madeKs, k1) =
        keystoneFor(Map(url -> Map("registered" -> "no")), typed)
      check(
        "keystone: not registered means the agent makes it",
        madeKs.map {
          case KeystoneChange.Ensure(e) => e.name
          case KeystoneChange.Remove(e) => s"remove ${e.name}"
        } == Vector("placement") && !k1.report.failed,
        s"$madeKs ${k1.lines}"
      )
      check(
        "keystone: registered means unchanged",
        keystoneFor(Map(url -> Map("registered" -> "yes")), typed)._1.isEmpty
      )
      check(
        "keystone: something there means the agent removes it",
        keystoneFor(Map(url -> Map("exists" -> "yes")), gone)._1.map {
          case KeystoneChange.Remove(e) => e.name
          case KeystoneChange.Ensure(e) => s"ensure ${e.name}"
        } == Vector("placement")
      )
      check(
        "keystone: nothing there means nothing to do",
        keystoneFor(Map(url -> Map("exists" -> "no")), gone)._1.isEmpty
      )
      check(
        "keystone: an agent without the call gets the script", {
          val ran = applyTo(
            new TypedTarget(Map(url -> Map("registered" -> "no"))),
            List(typed)
          )
          ran.report.failed && ran.lines
            .mkString("\n")
            .contains("a script ran:")
        }
      )
      check(
        "keystone: the script that reads it, and the one that is its fallback, agree with the fake",
        runShell(Apply.observeScript(List(0 -> typed)))._2
          .contains("registered=no") &&
          exec(typed, "ensure")._1 == 0 &&
          runShell(Apply.observeScript(List(0 -> typed)))._2
            .contains("registered=yes") &&
          runShell(Apply.observeScript(List(0 -> gone)))._2
            .contains("exists=yes") &&
          exec(gone, "remove")._1 == 0 &&
          runShell(Apply.observeScript(List(0 -> gone)))._2
            .contains("exists=no")
      )
    finally proc.destroy()

  // A small Keystone with Glance and Nova in Python (a token with a catalogue, images, flavors), for the
  // openstack kinds' scripts.
  private val fakeOpenstack: String =
    """import json, sys, re, uuid
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import urlparse, parse_qs
PORT = int(sys.argv[1])
DB = {'images': {}, 'flavors': {}, 'uploads': {}, 'keypairs': {}, 'nets': {}, 'subnets': {}, 'sgs': {}, 'ports': {}}
class H(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def send(self, code, obj=None, headers=None):
        b = json.dumps(obj).encode() if obj is not None else b''
        self.send_response(code)
        self.send_header('Content-Length', str(len(b)))
        for k, v in (headers or {}).items(): self.send_header(k, v)
        self.end_headers(); self.wfile.write(b)
    def body(self):
        n = int(self.headers.get('Content-Length') or 0)
        return self.rfile.read(n)
    def route(self, method):
        u = urlparse(self.path); path = u.path; q = parse_qs(u.query)
        raw = self.body()
        if path == '/v3/auth/tokens' and method == 'POST':
            b = json.loads(raw)
            who = b['auth']['identity']['password']['user']
            if who['password'] != ('adminpw' if who['name'] == 'admin' else 'userpw'): return self.send(401, {})
            base = 'http://127.0.0.1:%d' % PORT
            cat = [{'type': 'image', 'endpoints': [{'interface': 'public', 'url': base}]}, {'type': 'compute', 'endpoints': [{'interface': 'public', 'url': base + '/v2.1'}]}, {'type': 'network', 'endpoints': [{'interface': 'public', 'url': base}]}]
            return self.send(201, {'token': {'catalog': cat}}, {'X-Subject-Token': 'tok' if who['name'] == 'admin' else 'tok-' + who['name']})
        if path == '/dump': return self.send(200, DB)
        if not (self.headers.get('X-Auth-Token') or '').startswith('tok'): return self.send(401, {})
        if path == '/v2/images' and method == 'GET':
            imgs = [i for i in DB['images'].values() if 'name' not in q or i['name'] == q['name'][0]]
            return self.send(200, {'images': imgs})
        if path == '/v2/images' and method == 'POST':
            b = json.loads(raw); i = dict(b); i['id'] = str(uuid.uuid4()); i['status'] = 'queued'
            DB['images'][i['id']] = i; return self.send(201, i)
        m = re.match(r'/v2/images/([^/]+)(/file)?$', path)
        if m:
            i = DB['images'].get(m.group(1))
            if i is None: return self.send(404, {})
            if m.group(2) and method == 'PUT':
                DB['uploads'][i['id']] = len(raw); i['status'] = 'active'; return self.send(204)
            if method == 'GET': return self.send(200, i)
            if method == 'DELETE': del DB['images'][i['id']]; return self.send(204)
        m = re.match(r'/v2\.1/flavors/([^/]+)$', path)
        if m:
            f = DB['flavors'].get(m.group(1))
            if method == 'GET': return self.send(200, {'flavor': f}) if f else self.send(404, {})
            if method == 'DELETE':
                if f: del DB['flavors'][m.group(1)]; return self.send(202)
                return self.send(404, {})
        if path == '/v3/projects' and method == 'GET':
            return self.send(200, {'projects': [{'id': 'pid-' + q['name'][0], 'name': q['name'][0]}]})
        def match(items):
            return [i for i in items if all(k not in q or str(i.get(k)) == q[k][0] for k in ('name', 'project_id', 'network_id'))]
        if path == '/v2.0/networks' and method == 'GET': return self.send(200, {'networks': match(DB['nets'].values())})
        if path == '/v2.0/networks' and method == 'POST':
            n = json.loads(raw)['network']; n['id'] = 'net-' + str(len(DB['nets']) + 1)
            n.setdefault('shared', False); n.setdefault('router:external', False)
            DB['nets'][n['id']] = n; return self.send(201, {'network': n})
        m = re.match(r'/v2\.0/networks/([^/]+)$', path)
        if m and m.group(1) in DB['nets']:
            n = DB['nets'][m.group(1)]
            if method == 'PUT': n.update(json.loads(raw)['network']); return self.send(200, {'network': n})
            if method == 'DELETE':
                if any(x['network_id'] == n['id'] and x.get('device_owner') != 'network:dhcp' for x in DB['ports'].values()): return self.send(409, {})
                del DB['nets'][n['id']]; return self.send(204)
        if path == '/v2.0/subnets' and method == 'GET': return self.send(200, {'subnets': match(DB['subnets'].values())})
        if path == '/v2.0/subnets' and method == 'POST':
            n = json.loads(raw)['subnet']; n['id'] = 'sub-' + str(len(DB['subnets']) + 1); DB['subnets'][n['id']] = n; return self.send(201, {'subnet': n})
        if path == '/v2.0/ports' and method == 'GET': return self.send(200, {'ports': match(DB['ports'].values())})
        if path == '/v2.0/ports' and method == 'POST':
            n = json.loads(raw)['port']; n['id'] = 'port-' + str(len(DB['ports']) + 1); DB['ports'][n['id']] = n; return self.send(201, {'port': n})
        m = re.match(r'/v2\.0/ports/([^/]+)$', path)
        if m and method == 'DELETE': DB['ports'].pop(m.group(1), None); return self.send(204)
        if path == '/v2.0/security-groups' and method == 'GET': return self.send(200, {'security_groups': match(DB['sgs'].values())})
        if path == '/v2.0/security-groups' and method == 'POST':
            n = json.loads(raw)['security_group']; n['id'] = 'sg-' + str(len(DB['sgs']) + 1); n['security_group_rules'] = []; DB['sgs'][n['id']] = n; return self.send(201, {'security_group': n})
        if path == '/v2.0/security-group-rules' and method == 'POST':
            r = json.loads(raw)['security_group_rule']; DB['sgs'][r['security_group_id']]['security_group_rules'].append(r); return self.send(201, {'security_group_rule': r})
        m = re.match(r'/v2\.0/security-groups/([^/]+)$', path)
        if m and method == 'DELETE':
            if m.group(1) in DB['sgs']: del DB['sgs'][m.group(1)]; return self.send(204)
            return self.send(404, {})
        m = re.match(r'/v2\.1/os-keypairs/([^/]+)$', path)
        if m:
            k = DB['keypairs'].get(m.group(1))
            if method == 'GET': return self.send(200, {'keypair': k}) if k else self.send(404, {})
            if method == 'DELETE':
                if k: del DB['keypairs'][m.group(1)]; return self.send(202)
                return self.send(404, {})
        if path == '/v2.1/os-keypairs' and method == 'POST':
            k = json.loads(raw)['keypair']; k['owner'] = (self.headers.get('X-Auth-Token') or 'tok')[4:] or 'admin'; DB['keypairs'][k['name']] = k; return self.send(200, {'keypair': dict(k, private_key='secret')})
        if path == '/v2.1/flavors' and method == 'POST':
            f = json.loads(raw)['flavor']; DB['flavors'][f['id']] = f; return self.send(200, {'flavor': f})
        self.send(404, {})
    def do_GET(self): self.route('GET')
    def do_POST(self): self.route('POST')
    def do_PUT(self): self.route('PUT')
    def do_DELETE(self): self.route('DELETE')
HTTPServer(('127.0.0.1', PORT), H).serve_forever()
"""

  private def openstackChecks(): Unit =
    val dir = Files.createTempDirectory("openstack")
    val server = dir.resolve("fake_os.py")
    Files.writeString(server, fakeOpenstack)
    val port =
      val sock = new java.net.ServerSocket(0)
      try sock.getLocalPort
      finally sock.close()
    val proc = new ProcessBuilder("python3", server.toString, port.toString)
      .redirectErrorStream(true)
      .start()
    try
      def up: Boolean =
        scala.util.Try(new java.net.Socket("127.0.0.1", port).close()).isSuccess
      var tries = 0
      while !up && tries < 50 do
        Thread.sleep(100)
        tries += 1
      check("openstack: the fake Keystone, Glance and Nova are up", up)
      val url = s"http://127.0.0.1:$port"
      val imageFile = dir.resolve("disk.qcow2")
      Files.write(imageFile, ("QFI" + "0" * 1000).getBytes("UTF-8"))
      // The script an agent without ApplyOpenstack runs: the same steps as the agent's, against the fake cloud.
      def scriptRun(r: ApplyResource, arg: String): (Int, String) =
        val text = r match
          case f: ApplyResource.OpenstackFlavor =>
            Resources.openstackFlavorScript(f)
          case k: ApplyResource.OpenstackKeypair =>
            Resources.openstackKeypairScript(k)
          case n: ApplyResource.OpenstackNetwork =>
            Resources.openstackNetworkScript(n)
          case g: ApplyResource.OpenstackSecurityGroup =>
            Resources.openstackSecurityGroupScript(g)
          case i: ApplyResource.OpenstackImage =>
            Resources.openstackImageScript(i)
          case other => s"not an openstack resource: $other"
        val script =
          dir.resolve(s"script-${r.id.hashCode.abs}-${text.hashCode.abs}.py")
        Files.writeString(script, text)
        runShell(s"python3 -I ${script} $arg")
      def images(
          props: Map[String, String],
          replace: Boolean = false,
          file: String = imageFile.toString
      ) =
        openstackImage(
          "upload the guest image",
          "guest-image",
          file,
          url,
          Secret("adminpw"),
          "/no/ca.crt",
          tags = List("guest", "mysql"),
          properties = props,
          replace = replace
        )
      val image = images(Map("hw_rng_model" -> "virtio"))
      check(
        "openstack: one typed image resource, named by its label",
        image.id == "openstack_image[upload the guest image]",
        image.id
      )
      def run(arg: String): (Int, String) = scriptRun(image, arg)
      check(
        "openstack: no image fails the check and exists",
        run("check")._1 != 0 && run("exists")._1 != 0
      )
      val uploaded = run("ensure")
      check(
        "openstack: the script uploads the file",
        uploaded._1 == 0 && uploaded._2.contains(
          "image uploaded: guest-image"
        ) && uploaded._2.contains("1003 bytes"),
        uploaded.toString
      )
      check(
        "openstack: then the check passes and exists finds it",
        run("check")._1 == 0 && run("exists")._1 == 0,
        run("check").toString
      )
      val again = run("ensure")
      check(
        "openstack: ensure again uploads nothing",
        again._1 == 0 && again._2.contains("already active"),
        again.toString
      )
      val replaced = run("ensure --replace")
      check(
        "openstack: ensure --replace uploads again and leaves one image",
        replaced._1 == 0 && replaced._2.contains("image uploaded") && run(
          "remove"
        )._2.contains("removed 1 image(s)"),
        replaced.toString
      )
      check(
        "openstack: after the removal nothing is left",
        run("exists")._1 != 0 && run("check")._1 != 0 && run("remove")._2
          .contains("removed 0 image(s)")
      )
      val otherProps = images(Map("hw_rng_model" -> "none"))
      check(
        "openstack: a new image is made for the properties",
        scriptRun(otherProps, "ensure")._1 == 0
      )
      val changed = images(Map("hw_rng_model" -> "virtio"))
      check(
        "openstack: another property value fails the check",
        scriptRun(changed, "check")._1 != 0
      )
      check(
        "openstack: ensure replaces the image and the check then passes",
        scriptRun(changed, "ensure")._1 == 0 &&
          scriptRun(changed, "check")._1 == 0 &&
          scriptRun(changed, "remove")._2.contains("removed 1 image(s)")
      )
      val missingImage =
        images(Map.empty, file = dir.resolve("none.qcow2").toString)
      val missing = scriptRun(missingImage, "ensure")
      check(
        "openstack: a missing image file fails with its name",
        missing._1 != 0 && missing._2.contains("none.qcow2"),
        missing.toString
      )
      val imageGone = absentOpenstackImage(
        "remove the guest image",
        "guest-image",
        url,
        Secret("adminpw"),
        "/no/ca.crt",
        tags = List("guest", "mysql")
      )
      check(
        "openstack: the removal is a typed image resource that is not present",
        imageGone.id == "openstack_image[remove the guest image]" && (
          imageGone match
            case i: ApplyResource.OpenstackImage => !i.present
            case _                               => false
        ),
        imageGone.id
      )
      check(
        "openstack: an image name with a space is refused",
        scala.util
          .Try(openstackImage("x", "a b", "/f", url, Secret("x"), "/ca"))
          .isFailure
      )
      check(
        "openstack: a relative image file is refused",
        scala.util
          .Try(openstackImage("x", "a", "f", url, Secret("x"), "/ca"))
          .isFailure
      )
      check(
        "openstack: a property value that is not ASCII is refused",
        scala.util
          .Try(
            openstackImage(
              "x",
              "a",
              "/f",
              url,
              Secret("x"),
              "/ca",
              properties = Map("p" -> "pä")
            )
          )
          .isFailure
      )
      def flavors(ram: Int) =
        openstackFlavor(
          "make the flavor",
          "guest-flavor",
          "guest.flavor",
          ram,
          1,
          10,
          url,
          Secret("adminpw"),
          "/no/ca.crt"
        )
      val flavor = flavors(2048)
      check(
        "openstack: one typed flavor resource, named by its label",
        flavor.id == "openstack_flavor[make the flavor]",
        flavor.id
      )
      def flavorRun(arg: String): (Int, String) = scriptRun(flavor, arg)
      check(
        "openstack: no flavor fails the check and exists",
        flavorRun("check")._1 != 0 && flavorRun("exists")._1 != 0
      )
      val made = flavorRun("ensure")
      check(
        "openstack: ensure makes the flavor",
        made._1 == 0 && made._2.contains("made (1 vCPU, 2048 MB, 10 GB)"),
        made.toString
      )
      check(
        "openstack: then the check passes and ensure again changes nothing",
        flavorRun("check")._1 == 0 && flavorRun("exists")._1 == 0 && flavorRun(
          "ensure"
        )._2.contains("exists")
      )
      val bigger = flavors(4096)
      check(
        "openstack: other memory fails the check",
        scriptRun(bigger, "check")._1 != 0
      )
      val flavorReplaced = scriptRun(bigger, "ensure")
      check(
        "openstack: ensure replaces the flavor",
        flavorReplaced._1 == 0 && flavorReplaced._2.contains("4096 MB") &&
          scriptRun(bigger, "check")._1 == 0,
        flavorReplaced.toString
      )
      val flavorGone = absentOpenstackFlavor(
        "remove the flavor",
        "guest-flavor",
        url,
        Secret("adminpw"),
        "/no/ca.crt"
      )
      check(
        "openstack: the script removes the flavor and nothing is left",
        scriptRun(flavorGone, "remove")._1 == 0 &&
          scriptRun(bigger, "exists")._1 != 0
      )
      check(
        "openstack: a flavor with no memory is refused",
        scala.util
          .Try(openstackFlavor("x", "a", "a", 0, 1, 1, url, Secret("x"), "/ca"))
          .isFailure
      )
      check(
        "openstack: a Keystone that is not a URL is refused",
        scala.util
          .Try(
            openstackFlavor(
              "x",
              "a",
              "a",
              1,
              1,
              1,
              "tst6:5000",
              Secret("x"),
              "/ca"
            )
          )
          .isFailure
      )
      val keypair = openstackKeypair(
        "make the key pair",
        "guest-key",
        url,
        Secret("adminpw"),
        "/no/ca.crt"
      )
      check(
        "openstack: one typed key pair resource, named by its label",
        keypair.id == "openstack_keypair[make the key pair]",
        keypair.id
      )
      def keypairRun(arg: String): (Int, String) = scriptRun(keypair, arg)
      check(
        "openstack: no key pair fails the check and exists",
        keypairRun("check")._1 != 0 && keypairRun("exists")._1 != 0
      )
      val pairMade = keypairRun("ensure")
      check(
        "openstack: ensure makes the key pair and prints no private key",
        pairMade._1 == 0 && pairMade._2.contains(
          "key pair guest-key made"
        ) && !pairMade._2.contains("secret"),
        pairMade.toString
      )
      check(
        "openstack: then the check passes and ensure again changes nothing",
        keypairRun("check")._1 == 0 && keypairRun("ensure")._2.contains(
          "exists"
        )
      )
      check(
        "openstack: the script removes the key pair",
        keypairRun("remove")._1 == 0 && keypairRun("exists")._1 != 0
      )
      check(
        "openstack: a key pair name with a space is refused",
        scala.util
          .Try(openstackKeypair("x", "a b", url, Secret("x"), "/ca"))
          .isFailure
      )
      // a key pair of another user, with its private key kept
      val keyFile = dir.resolve("state/guest.pem")
      val owned = openstackKeypair(
        "make the user's key pair",
        "user-key",
        url,
        Secret("adminpw"),
        "/no/ca.crt",
        owner = Some(("trove", Secret("userpw"))),
        project = "service",
        privateKeyFile = Some(keyFile.toString)
      )
      val ownedMade = scriptRun(owned, "ensure")
      check(
        "openstack: the owned key pair is made as that user",
        ownedMade._1 == 0 && ownedMade._2.contains(
          "key pair user-key made"
        ) && scala.io.Source
          .fromURL(s"$url/dump")
          .mkString
          .contains("\"owner\": \"trove\""),
        ownedMade.toString
      )
      check(
        "openstack: the private key is written, for root only",
        Files.exists(keyFile) && Files.readString(
          keyFile
        ) == "secret" && runShell(s"stat -c %a ${keyFile}")._2.trim == "600"
      )
      check(
        "openstack: ensure again keeps the key file and changes nothing", {
          Files.writeString(keyFile, "kept");
          val again = scriptRun(owned, "ensure");
          again._2.contains("exists") && Files.readString(keyFile) == "kept"
        }
      )
      val ownedGone = absentOpenstackKeypair(
        "remove the user's key pair",
        "user-key",
        url,
        Secret("adminpw"),
        "/no/ca.crt",
        owner = Some(("trove", Secret("userpw"))),
        project = "service"
      )
      check(
        "openstack: the owned key pair checks and is removed",
        scriptRun(owned, "check")._1 == 0 &&
          scriptRun(ownedGone, "remove")._1 == 0 &&
          scriptRun(owned, "exists")._1 != 0
      )
      check(
        "openstack: a relative private key path is refused",
        scala.util
          .Try(
            openstackKeypair(
              "x",
              "k",
              url,
              Secret("x"),
              "/ca",
              privateKeyFile = Some("k.pem")
            )
          )
          .isFailure
      )
      check(
        "openstack: a password with a non-ASCII character is refused",
        scala.util
          .Try(
            openstackKeypair(
              "x",
              "k",
              url,
              Secret("x"),
              "/ca",
              owner = Some(("u", Secret("pä")))
            )
          )
          .isFailure
      )
      // The agent's typed call
      val typedFlavor = flavors(2048)
      val typedPair = openstackKeypair(
        "make the typed key pair",
        "typed-key",
        url,
        Secret("adminpw"),
        "/no/ca.crt",
        owner = Some(("trove", Secret("userpw"))),
        project = "service",
        privateKeyFile = Some("/var/lib/k.pem")
      )
      val adminPair = openstackKeypair(
        "make the admin key pair",
        "admin-key",
        url,
        Secret("adminpw"),
        "/no/ca.crt"
      )
      check(
        "openstack: the flavor is read by the agent, with the secrets only in the arguments",
        Apply
          .probe(typedFlavor)
          .exists(p =>
            p.kind == "openstack_flavor" && p.target == url &&
              p.args.get("ca").contains("/no/ca.crt") &&
              p.args.get("admin_password").contains("adminpw") &&
              p.args.get("id").contains("guest-flavor") &&
              p.args.get("name").contains("guest.flavor") &&
              p.args.get("ram").contains("2048") &&
              p.args.get("vcpus").contains("1") &&
              p.args.get("disk").contains("10")
          )
      )
      check(
        "openstack: the key pair is read as its owner, and as admin without a user",
        Apply
          .probe(typedPair)
          .exists(p =>
            p.kind == "openstack_keypair" && p.target == url &&
              p.args.get("name").contains("typed-key") &&
              p.args.get("user").contains("trove") &&
              p.args.get("password").contains("userpw") &&
              p.args.get("project").contains("service")
          ) && Apply
          .probe(adminPair)
          .exists(p =>
            p.kind == "openstack_keypair" && !p.args.contains("user") &&
              !p.args.contains("password") &&
              p.args.get("project").contains("admin")
          )
      )
      class OpenstackTarget(values: Map[String, Map[String, String]])
          extends TypedTarget(values):
        var changes: Vector[OpenstackChange] = Vector.empty
        override def openstack(
            label: String,
            cs: List[OpenstackChange],
            fallback: String,
            timeout: Int
        ): IO[Unit] = IO { changes ++= cs }
      def openstackFor(
          facts: Map[String, String],
          r: ApplyResource
      ): (Vector[OpenstackChange], Ran) =
        val t = new OpenstackTarget(Map(url -> facts))
        val ran = applyTo(t, List(r))
        (t.changes, ran)
      def named(c: OpenstackChange): String = c match
        case OpenstackChange.EnsureFlavor(f)  => s"ensure flavor ${f.flavorId}"
        case OpenstackChange.RemoveFlavor(f)  => s"remove flavor ${f.flavorId}"
        case OpenstackChange.EnsureKeypair(k) => s"ensure key pair ${k.name}"
        case OpenstackChange.RemoveKeypair(k) => s"remove key pair ${k.name}"
        case OpenstackChange.EnsureNetwork(n) => s"ensure network ${n.name}"
        case OpenstackChange.RemoveNetwork(n) => s"remove network ${n.name}"
        case OpenstackChange.EnsureSecurityGroup(g) =>
          s"ensure group ${g.name} ${g.rules.size}"
        case OpenstackChange.RemoveSecurityGroup(g) =>
          s"remove group ${g.name}"
        case OpenstackChange.EnsureImage(i) => s"ensure image ${i.name}"
        case OpenstackChange.RemoveImage(i) => s"remove image ${i.name}"
      check(
        "openstack: no flavor means the agent makes it",
        openstackFor(Map("exists" -> "no", "matches" -> "no"), typedFlavor)._1
          .map(named) == Vector("ensure flavor guest-flavor")
      )
      check(
        "openstack: a flavor that differs means the agent puts it right",
        openstackFor(Map("exists" -> "yes", "matches" -> "no"), typedFlavor)._1
          .map(named) == Vector("ensure flavor guest-flavor")
      )
      check(
        "openstack: a flavor as wanted means unchanged",
        openstackFor(
          Map("exists" -> "yes", "matches" -> "yes"),
          typedFlavor
        )._1.isEmpty
      )
      val typedGone = absentOpenstackFlavor(
        "remove the typed flavor",
        "guest-flavor",
        url,
        Secret("adminpw"),
        "/no/ca.crt"
      )
      check(
        "openstack: a flavor there means the agent removes it, none means nothing to do",
        openstackFor(Map("exists" -> "yes"), typedGone)._1.map(named) ==
          Vector("remove flavor guest-flavor") &&
          openstackFor(Map("exists" -> "no"), typedGone)._1.isEmpty
      )
      check(
        "openstack: no key pair means the agent makes it, one there means unchanged",
        openstackFor(Map("exists" -> "no"), typedPair)._1.map(named) ==
          Vector("ensure key pair typed-key") &&
          openstackFor(Map("exists" -> "yes"), typedPair)._1.isEmpty
      )
      check(
        "openstack: a key pair there means the agent removes it, none means nothing to do",
        openstackFor(Map("exists" -> "yes"), ownedGone)._1.map(named) ==
          Vector("remove key pair user-key") &&
          openstackFor(Map("exists" -> "no"), ownedGone)._1.isEmpty
      )
      val typedImage = images(Map("hw_rng_model" -> "virtio"))
      check(
        "openstack: no image means the agent uploads it, a different one means it replaces it",
        openstackFor(Map("exists" -> "no", "matches" -> "no"), typedImage)._1
          .map(named) == Vector("ensure image guest-image") &&
          openstackFor(Map("exists" -> "yes", "matches" -> "no"), typedImage)._1
            .map(named) == Vector("ensure image guest-image")
      )
      check(
        "openstack: an image as wanted means unchanged, unless replace is set",
        openstackFor(
          Map("exists" -> "yes", "matches" -> "yes"),
          typedImage
        )._1.isEmpty &&
          openstackFor(
            Map("exists" -> "yes", "matches" -> "yes"),
            images(Map.empty, replace = true)
          )._1.map(named) == Vector("ensure image guest-image")
      )
      check(
        "openstack: an image there means the agent removes it, none means nothing to do",
        openstackFor(Map("exists" -> "yes"), imageGone)._1.map(named) ==
          Vector("remove image guest-image") &&
          openstackFor(Map("exists" -> "no"), imageGone)._1.isEmpty
      )
      check(
        "openstack: the image is read by the agent, with the secret only in the arguments",
        Apply
          .probe(typedImage)
          .exists(p =>
            p.kind == "openstack_image" && p.target == url &&
              p.args.get("admin_password").contains("adminpw") &&
              p.args.get("name").contains("guest-image") &&
              p.args.get("tags").contains("guest,mysql") &&
              p.args.get("properties").contains("hw_rng_model=virtio") &&
              p.args.get("disk_format").contains("qcow2") &&
              p.args.get("visibility").contains("public") &&
              !p.args.contains("file")
          ),
        Apply.probe(typedImage).toString
      )
      check(
        "openstack: the script that reads the image agrees with the fake",
        runShell(Apply.observeScript(List(0 -> typedImage)))._2
          .contains("exists=no matches=no") &&
          scriptRun(typedImage, "ensure")._1 == 0 &&
          runShell(Apply.observeScript(List(0 -> typedImage)))._2
            .contains("exists=yes matches=yes") &&
          runShell(Apply.observeScript(List(0 -> imageGone)))._2
            .contains("exists=yes") &&
          scriptRun(imageGone, "remove")._1 == 0 &&
          runShell(Apply.observeScript(List(0 -> imageGone)))._2
            .contains("exists=no")
      )
      check(
        "openstack: an agent without the call gets the script", {
          val ran = applyTo(
            new TypedTarget(
              Map(url -> Map("exists" -> "no", "matches" -> "no"))
            ),
            List(typedFlavor)
          )
          ran.report.failed && ran.lines
            .mkString("\n")
            .contains("a script ran:")
        }
      )
      check(
        "openstack: the script that reads the flavor, and the one that is its fallback, agree with the fake",
        runShell(Apply.observeScript(List(0 -> typedFlavor)))._2
          .contains("exists=no matches=no") &&
          scriptRun(typedFlavor, "ensure")._1 == 0 &&
          runShell(Apply.observeScript(List(0 -> typedFlavor)))._2
            .contains("exists=yes matches=yes") &&
          runShell(Apply.observeScript(List(0 -> typedGone)))._2
            .contains("exists=yes") &&
          scriptRun(typedGone, "remove")._1 == 0 &&
          runShell(Apply.observeScript(List(0 -> typedGone)))._2
            .contains("exists=no")
      )
      check(
        "openstack: the script that reads the key pair agrees with the fake",
        runShell(Apply.observeScript(List(0 -> adminPair)))._2
          .contains("exists=no") &&
          scriptRun(adminPair, "ensure")._1 == 0 &&
          runShell(Apply.observeScript(List(0 -> adminPair)))._2
            .contains("exists=yes")
      )
      // networks and security groups
      val sn = OpenstackSubnet(
        "provider",
        "10.10.6.0/24",
        Some("10.10.6.1"),
        Some(("10.10.6.200", "10.10.6.220"))
      )
      def nets(shared: Boolean = true, cidr: String = "10.10.6.0/24") =
        openstackNetwork(
          "make the network",
          "provider",
          url,
          Secret("adminpw"),
          "/no/ca.crt",
          flat = Some("provider"),
          shared = shared,
          external = true,
          subnet = Some(sn.copy(cidr = cidr))
        )
      val net = nets()
      check(
        "openstack: one typed network resource, named by its label",
        net.id == "openstack_network[make the network]",
        net.id
      )
      def netRun(arg: String): (Int, String) = scriptRun(net, arg)
      check(
        "openstack: no network fails the check and exists",
        netRun("check")._1 != 0 && netRun("exists")._1 != 0
      )
      val netMade = netRun("ensure")
      check(
        "openstack: ensure makes the network and its subnet",
        netMade._1 == 0 && netMade._2.contains("network provider ready"),
        netMade.toString
      )
      check(
        "openstack: then the check passes and exists passes",
        netRun("check")._1 == 0 && netRun("exists")._1 == 0
      )
      val netDump =
        scala.io.Source.fromURL(s"http://127.0.0.1:$port/dump").mkString
      check(
        "openstack: the network is flat on the physical network, shared, external and has the pool",
        (netDump.contains(
          "\"provider:physical_network\": \"provider\""
        ) && netDump.contains("\"shared\": true") && netDump.contains(
          "10.10.6.200"
        )),
        netDump
      )
      check(
        "openstack: a second ensure creates nothing new",
        netRun("ensure")._1 == 0 && scala.io.Source
          .fromURL(s"http://127.0.0.1:$port/dump")
          .mkString
          .split("\"id\": \"net-")
          .length == 2
      )
      val privNet = nets(shared = false)
      check(
        "openstack: another shared flag fails the check",
        scriptRun(privNet, "check")._1 != 0
      )
      check(
        "openstack: ensure puts the flag right",
        scriptRun(privNet, "ensure")._1 == 0 &&
          scriptRun(privNet, "check")._1 == 0 && netRun("check")._1 != 0
      )
      val wrongNet = nets(cidr = "10.99.0.0/24")
      check(
        "openstack: another CIDR fails the check and ensure",
        scriptRun(wrongNet, "check")._1 != 0 &&
          scriptRun(wrongNet, "ensure")._1 != 0
      )
      val netGone = absentOpenstackNetwork(
        "remove the network",
        "provider",
        url,
        Secret("adminpw"),
        "/no/ca.crt"
      )
      check(
        "openstack: remove deletes the network",
        scriptRun(netGone, "remove")._1 == 0 && netRun("exists")._1 != 0
      )
      check(
        "openstack: a network name with a space is refused",
        scala.util
          .Try(openstackNetwork("x", "a b", url, Secret("x"), "/ca"))
          .isFailure
      )
      check(
        "openstack: a network with a Keystone that is not a URL is refused",
        scala.util
          .Try(openstackNetwork("x", "a", "tst6", Secret("x"), "/ca"))
          .isFailure
      )
      check(
        "openstack: a CIDR that is not an address is refused",
        scala.util
          .Try(
            openstackNetwork(
              "x",
              "a",
              url,
              Secret("x"),
              "/ca",
              subnet = Some(OpenstackSubnet("s", "10.0.0.0/24; id"))
            )
          )
          .isFailure
      )
      def groups(rules: List[(String, Option[Int])]) =
        openstackSecurityGroup(
          "make the group",
          "amp-mgmt",
          "Test",
          rules,
          url,
          Secret("adminpw"),
          "/no/ca.crt",
          project = "service"
        )
      val sg = groups(List(("tcp", Some(9443)), ("icmp", None)))
      check(
        "openstack: one typed security group resource, named by its label",
        sg.id == "openstack_security_group[make the group]",
        sg.id
      )
      def sgRun(arg: String): (Int, String) = scriptRun(sg, arg)
      check(
        "openstack: no group fails the check and exists",
        sgRun("check")._1 != 0 && sgRun("exists")._1 != 0
      )
      val sgMade = sgRun("ensure")
      check(
        "openstack: ensure makes the group with its rules",
        sgMade._1 == 0 && sgMade._2.contains(
          "security group amp-mgmt ready"
        ) && sgRun("check")._1 == 0,
        sgMade.toString
      )
      check(
        "openstack: a second ensure adds no rule",
        sgRun("ensure")._1 == 0 && scala.io.Source
          .fromURL(s"http://127.0.0.1:$port/dump")
          .mkString
          .split("\"protocol\": \"tcp\"")
          .length == 2
      )
      val sgMore = groups(List(("tcp", Some(9443)), ("udp", Some(5555))))
      check(
        "openstack: a missing rule fails the check",
        scriptRun(sgMore, "check")._1 != 0
      )
      check(
        "openstack: ensure adds the missing rule",
        scriptRun(sgMore, "ensure")._1 == 0 &&
          scriptRun(sgMore, "check")._1 == 0
      )
      val sgGone = absentOpenstackSecurityGroup(
        "remove the group",
        "amp-mgmt",
        url,
        Secret("adminpw"),
        "/no/ca.crt",
        "service"
      )
      check(
        "openstack: remove deletes the group",
        scriptRun(sgGone, "remove")._1 == 0 && sgRun("exists")._1 != 0
      )
      check(
        "openstack: an unknown protocol is refused",
        scala.util
          .Try(
            openstackSecurityGroup(
              "x",
              "a",
              "d",
              List(("gre", None)),
              url,
              Secret("x"),
              "/ca"
            )
          )
          .isFailure
      )
      check(
        "openstack: a description that is not ASCII is refused",
        scala.util
          .Try(
            openstackSecurityGroup(
              "x",
              "a",
              "dä",
              Nil,
              url,
              Secret("x"),
              "/ca"
            )
          )
          .isFailure
      )
      // The agent's typed call
      check(
        "openstack: the network is read by the agent, with the secrets only in the arguments",
        Apply
          .probe(net)
          .exists(p =>
            p.kind == "openstack_network" && p.target == url &&
              p.args.get("ca").contains("/no/ca.crt") &&
              p.args.get("admin_password").contains("adminpw") &&
              p.args.get("name").contains("provider") &&
              p.args.get("project").contains("admin") &&
              p.args.get("flat").contains("provider") &&
              p.args.get("shared").contains("true") &&
              p.args.get("external").contains("true") &&
              p.args.get("subnet_cidr").contains("10.10.6.0/24")
          ) && Apply
          .probe(
            openstackNetwork("t", "tenant", url, Secret("x"), "/ca")
          )
          .exists(p =>
            p.args.get("flat").contains("") &&
              p.args.get("subnet_cidr").contains("") &&
              p.args.get("shared").contains("false")
          )
      )
      check(
        "openstack: the security group is read by the agent with its rules as protocol:port",
        Apply
          .probe(sg)
          .exists(p =>
            p.kind == "openstack_security_group" && p.target == url &&
              p.args.get("name").contains("amp-mgmt") &&
              p.args.get("project").contains("service") &&
              p.args.get("rules").contains("tcp:9443,icmp:") &&
              p.args.get("admin_password").contains("adminpw")
          )
      )
      check(
        "openstack: no network means the agent makes it, one that differs is put right, one as wanted is unchanged",
        openstackFor(Map("exists" -> "no", "matches" -> "no"), net)._1
          .map(named) == Vector("ensure network provider") &&
          openstackFor(Map("exists" -> "yes", "matches" -> "no"), net)._1
            .map(named) == Vector("ensure network provider") &&
          openstackFor(
            Map("exists" -> "yes", "matches" -> "yes"),
            net
          )._1.isEmpty
      )
      val typedNetGone = absentOpenstackNetwork(
        "remove the typed network",
        "provider",
        url,
        Secret("adminpw"),
        "/no/ca.crt"
      )
      check(
        "openstack: a network there means the agent removes it, none means nothing to do",
        openstackFor(Map("exists" -> "yes"), typedNetGone)._1.map(named) ==
          Vector("remove network provider") &&
          openstackFor(Map("exists" -> "no"), typedNetGone)._1.isEmpty
      )
      check(
        "openstack: no group means the agent makes it, a group short of a rule gets it, one as wanted is unchanged",
        openstackFor(Map("exists" -> "no", "matches" -> "no"), sg)._1
          .map(named) == Vector("ensure group amp-mgmt 2") &&
          openstackFor(Map("exists" -> "yes", "matches" -> "no"), sg)._1
            .map(named) == Vector("ensure group amp-mgmt 2") &&
          openstackFor(
            Map("exists" -> "yes", "matches" -> "yes"),
            sg
          )._1.isEmpty
      )
      check(
        "openstack: a group there means the agent removes it, none means nothing to do",
        openstackFor(Map("exists" -> "yes"), sgGone)._1.map(named) ==
          Vector("remove group amp-mgmt") &&
          openstackFor(Map("exists" -> "no"), sgGone)._1.isEmpty
      )
      check(
        "openstack: a network read that is neither is an error",
        openstackFor(
          Map("exists" -> "maybe", "matches" -> "no"),
          net
        )._2.report.failed
      )
      check(
        "openstack: the scripts that read the network and the group agree with the fake",
        runShell(Apply.observeScript(List(0 -> net)))._2
          .contains("exists=no matches=no") &&
          scriptRun(net, "ensure")._1 == 0 &&
          runShell(Apply.observeScript(List(0 -> net)))._2
            .contains("exists=yes matches=yes") &&
          runShell(Apply.observeScript(List(0 -> typedNetGone)))._2
            .contains("exists=yes") &&
          scriptRun(typedNetGone, "remove")._1 == 0 &&
          runShell(Apply.observeScript(List(0 -> typedNetGone)))._2
            .contains("exists=no") &&
          runShell(Apply.observeScript(List(0 -> sg)))._2
            .contains("exists=no matches=no") &&
          scriptRun(sg, "ensure")._1 == 0 &&
          runShell(Apply.observeScript(List(0 -> sg)))._2
            .contains("exists=yes matches=yes") &&
          scriptRun(sgGone, "remove")._1 == 0 &&
          runShell(Apply.observeScript(List(0 -> sgGone)))._2
            .contains("exists=no")
      )
    finally proc.destroy()

  // A stand-in `cephadm shell` for the Ceph helpers: pools, cephx users and settings in a JSON file, and `dump` to
  // read it back. FAKE_CEPH_DOWN makes every command fail, as a cluster that cannot be reached does.
  private val fakeCephadm: String =
    """#!/usr/bin/python3
import json, os, sys
S = os.environ['FAKE_CEPH']
if os.environ.get('FAKE_CEPH_DOWN'):
    sys.exit(1)
a = sys.argv[1:]
assert a[0] == 'shell'
a = a[1:]
mount = None
if a[0] == '--mount':
    mount = a[1]
    a = a[2:]
assert a[0] == '--'
a = a[1:]
st = json.load(open(S)) if os.path.exists(S) else {'pools': [], 'users': {}, 'conf': {}, 'log': []}
for k in ('fs', 'nfs', 'svc'):
    st.setdefault(k, [])
st.setdefault('cfg', {})
st.setdefault('specs', {})
def save():
    json.dump(st, open(S, 'w'))
c = ' '.join(a)
if a[0] == 'dump':
    print(json.dumps(st))
elif c == 'ceph osd pool ls':
    print('\n'.join(st['pools']))
elif c.startswith('ceph osd pool create '):
    st['pools'].append(a[4]); st['log'].append(c); save()
elif c.startswith('rbd pool init '):
    if a[3] not in st['pools']:
        sys.exit(2)
    st['log'].append(c); save()
elif c.startswith('ceph osd pool application enable '):
    st['log'].append(c); save()
elif c.startswith('ceph osd pool delete '):
    if st['conf'].get('mon_allow_pool_delete') != 'true' or a[4] != a[5] or a[4] not in st['pools']:
        sys.exit(1)
    st['pools'].remove(a[4]); st['log'].append(c); save()
elif a[:3] == ['ceph', 'config', 'set'] and a[3] != 'mon':
    st['cfg'].setdefault(a[3], {})[a[4]] = a[5]; st['log'].append(c); save()
elif a[:3] == ['ceph', 'config', 'get']:
    v = st['cfg'].get(a[3], {}).get(a[4])
    if v is None:
        sys.exit(2)
    print(v)
elif a[:3] == ['ceph', 'config', 'rm']:
    st['cfg'].get(a[3], {}).pop(a[4], None); st['log'].append(c); save()
elif c == 'ceph config dump':
    print('WHO MASK LEVEL OPTION VALUE RO')
    print('mon  advanced  mon_x  1')
    for who, o in st['cfg'].items():
        for k, v in o.items():
            print('%s  advanced  %s  %s' % (who, k, v))
elif c.startswith('ceph orch ls --service-type ') and c.endswith(' --format json'):
    print(json.dumps([dict(service_type=k, placement=v) for k, v in st.setdefault('place', {}).items() if k == a[4]]))
elif c.startswith('ceph orch apply ') and a[4].startswith('--placement='):
    st.setdefault('place', {})[a[3]] = {'hosts': a[4][len('--placement='):].split(',')}
    st['log'].append(c); save()
elif c.startswith('ceph orch host add '):
    st.setdefault('hosts', [{'hostname': 'tst0.example', 'addr': '10.10.5.12'}, {'hostname': 'tst1.example', 'addr': '10.10.5.13'}])
    st['hosts'] = [h for h in st['hosts'] if h['hostname'].split('.')[0] != a[4]] + [{'hostname': a[4], 'addr': a[5]}]
    st['log'].append(c); save()
elif c.startswith('ceph orch ls --service-type '):
    print('NAME  PORTS  RUNNING  REFRESHED  AGE  PLACEMENT')
    for n in st['svc']:
        if n.startswith(a[4] + '.'):
            print('%s  ?:8080  1/1  1s  1m  tst0' % n)
elif a[:3] == ['ceph', 'orch', 'apply']:
    assert mount is not None and a[4] == '/mnt/' + os.path.basename(mount), (mount, a)
    text = open(mount).read()
    if 'unknown_field' in text:
        # as Ceph 20 does: the spec refused, and the exit status 0
        print("ServiceSpec: __init__() got an unexpected keyword argument 'unknown_field'")
        sys.exit(0)
    f = dict(l.split(': ', 1) for l in text.splitlines() if l and not l.startswith(' ') and ': ' in l)
    n = f['service_type'] + '.' + f['service_id']
    if n not in st['svc']:
        st['svc'].append(n)
    st['specs'][n] = text; st['log'].append(c); save()
elif a[:3] == ['ceph', 'orch', 'rm']:
    if a[3] not in st['svc']:
        sys.exit(2)
    st['svc'].remove(a[3]); st['specs'].pop(a[3], None); save()
elif a[0] == 'radosgw-admin':
    st.setdefault('rgw', {})
    fl = dict(x[2:].split('=', 1) for x in a[3:] if x.startswith('--') and '=' in x)
    verb = a[1] + ' ' + a[2]
    if verb == 'user info':
        if fl['uid'] not in st['rgw']:
            sys.exit(22)
        print(json.dumps({'user_id': fl['uid'], 'keys': st['rgw'][fl['uid']]}))
    elif verb == 'user create':
        if fl['uid'] in st['rgw']:
            sys.exit(17)
        st['rgw'][fl['uid']] = [{'user': fl['uid'], 'access_key': fl['access-key'], 'secret_key': fl['secret-key']}]
        st['log'].append('rgw user create ' + fl['uid'] + ' ' + fl['display-name']); save()
    elif verb == 'key create':
        if fl['uid'] not in st['rgw']:
            sys.exit(22)
        st['rgw'][fl['uid']].append({'user': fl['uid'], 'access_key': fl['access-key'], 'secret_key': fl['secret-key']})
        st['log'].append('rgw key create ' + fl['uid']); save()
    elif verb == 'user rm':
        if fl['uid'] not in st['rgw']:
            sys.exit(22)
        del st['rgw'][fl['uid']]; st['log'].append('rgw user rm ' + fl['uid']); save()
    elif verb == 'user list':
        print(json.dumps(sorted(st['rgw'])))
    else:
        sys.exit(1)
elif c.startswith('ceph config set mon '):
    st['conf'][a[4]] = a[5]; save()
elif c.startswith('ceph mon set auth_allowed_ciphers '):
    st['log'].append(c); save()
elif a[:3] == ['ceph', 'auth', 'get-key']:
    if a[3] not in st['users']:
        sys.exit(2)
    print(st['users'][a[3]]['key'])
elif a[:3] == ['ceph', 'auth', 'get']:
    u = st['users'].get(a[3])
    if u is None:
        sys.exit(2)
    print('[%s]\n\tkey = %s' % (a[3], u['key']))
    for k, v in u['caps'].items():
        print('\tcaps %s = "%s"' % (k, v))
elif a[:3] == ['ceph', 'auth', 'import']:
    assert mount is not None and a[4] == '/mnt/' + os.path.basename(mount), (mount, a)
    name = None
    for line in open(mount).read().splitlines():
        line = line.strip()
        if line.startswith('['):
            name = line.strip('[]'); st['users'][name] = {'key': '', 'caps': {}}
        elif line.startswith('key = '):
            st['users'][name]['key'] = line[6:]
        elif line.startswith('caps '):
            k, v = line[5:].split(' = ', 1)
            st['users'][name]['caps'][k] = v.strip('"')
    st['log'].append('import ' + name); save()
elif a[:3] == ['ceph', 'auth', 'del']:
    if a[3] not in st['users']:
        sys.exit(2)
    del st['users'][a[3]]; save()
elif c == 'ceph fs ls':
    for n in st['fs']:
        print('name: %s, metadata pool: %s_meta, data pools: [%s_data ]' % (n, n, n))
    if not st['fs']:
        print('No filesystems enabled')
elif c.startswith('ceph fs volume create '):
    st['fs'].append(a[4]); st['log'].append(c); save()
elif c.startswith('ceph fs volume rm '):
    if st['conf'].get('mon_allow_pool_delete') != 'true' or a[4] not in st['fs'] or a[5] != '--yes-i-really-mean-it':
        sys.exit(1)
    st['fs'].remove(a[4]); st['log'].append(c); save()
elif c == 'ceph mds stat':
    print('%s:1 {0=a=up:active}' % st['fs'][0] if st['fs'] and not os.environ.get('FAKE_NO_MDS') else 'cephfs:0')
elif c == 'ceph orch host ls --format json' and 'hosts' in st:
    print(json.dumps(st['hosts']))
elif c == 'ceph orch host ls --format json':
    print(json.dumps([{'hostname': 'tst0.example', 'addr': '10.10.5.12'}, {'hostname': 'tst1.example', 'addr': '10.10.5.13'}]))
elif c == 'ceph nfs cluster ls':
    print(json.dumps(st['nfs']))
elif c.startswith('ceph nfs cluster create '):
    st['nfs'].append(a[4]); st['log'].append(c); save()
elif c.startswith('ceph nfs cluster rm '):
    if a[4] not in st['nfs']:
        sys.exit(2)
    st['nfs'].remove(a[4]); st['log'].append(c); save()
elif a[:3] == ['ceph', 'auth', 'ls']:
    print('installed auth entries:\n')
    for n in st['users']:
        print(n)
else:
    sys.stderr.write('fake cephadm: unknown ' + c + '\n'); sys.exit(3)
"""

  // A whole cephx key of the given type (1 = aes, 2 = aes256k) over 16 bytes of `seed`.
  private def cephKeyText(keyType: Int, seed: Int): String =
    val b =
      java.nio.ByteBuffer.allocate(28).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    b.putShort(keyType.toShort)
      .putInt(1700000000)
      .putInt(0)
      .putShort(16.toShort)
    (0 until 16).foreach(i => b.put((seed + i).toByte))
    java.util.Base64.getEncoder.encodeToString(b.array())

  // A stand-in for the helm command: it keeps the releases in $FAKE_HELM (a JSON file) and records every call.
  private val fakeHelm: String =
    """#!/usr/bin/python3
import json, os, sys
P = os.environ['FAKE_HELM']
try:
    S = json.load(open(P))
except OSError:
    S = {'repos': {}, 'releases': {}, 'calls': []}
a = sys.argv[1:]
S['calls'].append(' '.join(a))
def save():
    json.dump(S, open(P, 'w'))
def opt(name):
    return a[a.index(name) + 1] if name in a else None
if a[:2] == ['repo', 'add']:
    S['repos'][a[2]] = a[3]
elif a[:2] == ['repo', 'update']:
    pass
elif a[:2] == ['show', 'chart']:
    v = opt('--version')
    print('apiVersion: v2\nname: ' + a[2].split('/')[1] + '\nversion: ' + ('1.18.9' if v == '~1.18.0' else v or '9.9.9'))
elif a[0] == 'list':
    n = opt('--filter').strip('^$')
    r = S['releases'].get(opt('-n') + '/' + n)
    print(json.dumps([] if r is None else [{'name': n, 'chart': r['chart'].split('/')[1] + '-' + r['version']}]))
elif a[0] == 'status':
    r = S['releases'].get(opt('-n') + '/' + a[1])
    if r is None:
        save(); sys.stderr.write('Error: release: not found\n'); sys.exit(1)
    print(json.dumps({'name': a[1], 'info': {'status': r.get('status', 'deployed')}}))
elif a[:2] == ['upgrade', '--install']:
    vals = open(opt('-f')).read() if '-f' in a else None
    S['releases'][opt('--namespace') + '/' + a[2]] = {'chart': a[3], 'version': opt('--version'), 'values': vals, 'files': [open(a[i + 1]).read() for i, x in enumerate(a) if x == '-f'], 'sets': [a[i + 1] for i, x in enumerate(a) if x == '--set'], 'wait': '--wait' in a, 'timeout': opt('--timeout'), 'create_ns': '--create-namespace' in a, 'reuse': '--reuse-values' in a, 'status': 'deployed'}
elif a[0] == 'uninstall':
    S['releases'].pop(opt('-n') + '/' + a[1], None)
else:
    sys.stderr.write('fake helm: unknown ' + ' '.join(a) + '\n'); sys.exit(2)
save()
"""

  // A stand-in for kubectl: the YAML texts applied are kept in $FAKE_KUBE (a JSON file); `get -f` succeeds while the file's text is among them.
  private val fakeKubectl: String =
    """#!/usr/bin/python3
import json, os, sys
P = os.environ['FAKE_KUBE']
try:
    S = json.load(open(P))
except OSError:
    S = {'objects': [], 'calls': []}
a = sys.argv[1:]
S['calls'].append(' '.join(a))
def text():
    return open(a[a.index('-f') + 1]).read()
code = 0
if a[0] == 'apply':
    t = text()
    if t not in S['objects']:
        S['objects'].append(t)
    print('applied')
elif a[0] == 'get':
    if text() not in S['objects']:
        code = 1
        sys.stderr.write('Error from server (NotFound)\n')
elif a[0] == 'delete':
    t = text()
    if t in S['objects']:
        S['objects'].remove(t)
else:
    sys.stderr.write('fake kubectl: unknown ' + ' '.join(a) + '\n')
    code = 2
json.dump(S, open(P, 'w'))
sys.exit(code)
"""

  private def kubeObjectsChecks(): Unit =
    val dir = Files.createTempDirectory("kube")
    val bin = dir.resolve("bin")
    Files.createDirectory(bin)
    val fake = bin.resolve("kubectl")
    Files.writeString(fake, fakeKubectl)
    check(
      "kubeObjects: the fake kubectl is executable",
      fake.toFile.setExecutable(true)
    )
    val state = dir.resolve("state.json")
    val shaDir = dir.resolve("sha")
    def fileText(r: ApplyResource): String = r match
      case f: ApplyResource.File =>
        f.content match
          case Some(ApplyResource.Content.Hidden(secret)) => secret.reveal
          case other => s"not hidden text: $other"
      case other => s"not a file: $other"
    def part(r: ApplyResource, pick: ApplyResource.Command => String): String =
      r match
        case c: ApplyResource.Command => pick(c)
        case other                    => s"not a command: $other"
    var n = 0
    def run(helper: ApplyResource, arg: String): (Int, String) =
      n += 1
      val script = dir.resolve(s"helper-$n.sh")
      Files.writeString(script, fileText(helper))
      runShell(
        s"PATH=$bin:$$PATH\nFAKE_KUBE=$state\nexport FAKE_KUBE\nsh $script $arg"
      )
    def dump: String =
      if Files.exists(state) then Files.readString(state) else "{}"
    val yaml =
      "apiVersion: v1\nkind: Namespace\nmetadata:\n  name: demo\n---\napiVersion: v1\nkind: Secret\nmetadata:\n  name: s\n  namespace: demo\nstringData:\n  secret: \"a$b`c\"\n"
    def make(text: String = yaml) =
      kubeObjects(
        "make the demo objects",
        "demo",
        Secret(text),
        stateDir = shaDir.toString
      )
    val (helper, ensure) = make()
    check(
      "kubeObjects: the helper is named for the description",
      helper.id == "file[/usr/local/sbin/orphera-kube-demo]",
      helper.id
    )
    check(
      "kubeObjects: the command runs the helper and is guarded by its check",
      part(ensure, _.run).contains("orphera-kube-demo' ensure") &&
        part(ensure, _.unless).contains("check")
    )
    check(
      "kubeObjects: nothing applied fails the check and exists",
      run(helper, "check")._1 != 0 && run(helper, "exists")._1 != 0
    )
    check(
      "kubeObjects: ensure applies the YAML as it is, with $ and a backtick untouched",
      run(helper, "ensure")._1 == 0 && dump.contains(
        "secret: \\\"a$b`c\\\""
      ),
      dump
    )
    check(
      "kubeObjects: applied, the check and exists pass",
      run(helper, "check")._1 == 0 && run(helper, "exists")._1 == 0
    )
    check(
      "kubeObjects: the state file holds the hash",
      Files.exists(shaDir.resolve("demo.sha"))
    )
    val (changed, _) = make(yaml.replace("name: demo", "name: demo2"))
    check(
      "kubeObjects: a changed description fails the check",
      run(changed, "check")._1 != 0
    )
    run(changed, "ensure")
    val applied = dump
    check(
      "kubeObjects: a changed description is applied and the new check passes",
      run(changed, "check")._1 == 0 && applied.contains("demo2"),
      applied
    )
    Files.writeString(state, """{"objects": [], "calls": []}""")
    check(
      "kubeObjects: an object deleted by hand fails the check",
      run(changed, "check")._1 != 0
    )
    check(
      "kubeObjects: ensure makes it again",
      run(changed, "ensure")._1 == 0 && run(changed, "check")._1 == 0
    )
    val caFile = dir.resolve("ca.crt")
    val cmYaml =
      "apiVersion: v1\nkind: ConfigMap\nmetadata:\n  name: orphera-ca\n  namespace: demo\ndata:\n  ca.crt: |\n    @@CA@@\n"
    val (fromHelper, _) = kubeObjects(
      "make the CA ConfigMap",
      "ca",
      Secret(cmYaml),
      stateDir = shaDir.toString,
      yamlFrom = List("CA" -> caFile.toString)
    )
    val missing = run(fromHelper, "ensure")
    check(
      "kubeObjects: a missing file for yamlFrom stops the helper with a message",
      missing._1 != 0 && missing._2.contains("is missing") &&
        run(fromHelper, "check")._1 != 0,
      missing.toString
    )
    Files.writeString(caFile, "")
    check(
      "kubeObjects: an empty file stops it too",
      run(fromHelper, "ensure")._1 != 0
    )
    Files.writeString(caFile, "-----BEGIN-----\nabc\n-----END-----\n")
    check(
      "kubeObjects: the file's lines are put in with the placeholder's indentation",
      run(fromHelper, "ensure")._1 == 0 && dump.contains(
        "ca.crt: |\\n    -----BEGIN-----\\n    abc\\n    -----END-----\\n"
      ),
      dump
    )
    check(
      "kubeObjects: applied, the check passes",
      run(fromHelper, "check")._1 == 0
    )
    Files.writeString(caFile, "-----BEGIN-----\nxyz\n-----END-----\n")
    check(
      "kubeObjects: a changed file fails the check, and ensure applies the new text",
      run(fromHelper, "check")._1 != 0 && run(fromHelper, "ensure")._1 == 0 &&
        run(fromHelper, "check")._1 == 0 && dump.contains("xyz"),
      dump
    )
    check(
      "kubeObjects: a lower-case placeholder name is refused",
      scala.util
        .Try(
          kubeObjects(
            "x",
            "y",
            Secret("a: 1"),
            yamlFrom = List("ca" -> "/etc/ca.crt")
          )
        )
        .isFailure
    )
    val gone = absentKubeObjects("delete the demo objects", "demo")
    check(
      "kubeObjects: the absent command runs remove only while the objects exist",
      part(gone, _.run).contains("orphera-kube-demo' remove") &&
        part(gone, _.onlyIf).contains("exists")
    )
    check(
      "kubeObjects: remove deletes them and the state file",
      run(changed, "remove")._1 == 0 && run(changed, "exists")._1 != 0 &&
        !Files.exists(shaDir.resolve("demo.sha"))
    )
    check(
      "kubeObjects: a name with a slash is refused",
      scala.util
        .Try(kubeObjects("x", "a/b", Secret("kind: Namespace")))
        .isFailure
    )
    check(
      "kubeObjects: an empty description is refused",
      scala.util.Try(kubeObjects("x", "e", Secret("\n\n"))).isFailure
    )
    check(
      "kubeObjects: a line that ends the heredoc is refused",
      scala.util
        .Try(kubeObjects("x", "h", Secret("a: 1\nORPHERA_KUBE_EOF\nb: 2")))
        .isFailure
    )

  private def helmChecks(): Unit =
    val dir = Files.createTempDirectory("helm")
    val bin = dir.resolve("bin")
    Files.createDirectory(bin)
    val fake = bin.resolve("helm")
    Files.writeString(fake, fakeHelm)
    check(
      "helmRelease: the fake helm is executable",
      fake.toFile.setExecutable(true)
    )
    val state = dir.resolve("state.json")
    val shaDir = dir.resolve("sha")
    def fileText(r: ApplyResource): String = r match
      case f: ApplyResource.File =>
        f.content match
          case Some(ApplyResource.Content.Hidden(secret)) => secret.reveal
          case other => s"not hidden text: $other"
      case other => s"not a file: $other"
    def part(r: ApplyResource, pick: ApplyResource.Command => String): String =
      r match
        case c: ApplyResource.Command => pick(c)
        case other                    => s"not a command: $other"
    var n = 0
    def run(helper: ApplyResource, arg: String): (Int, String) =
      n += 1
      val script = dir.resolve(s"helper-$n.sh")
      Files.writeString(script, fileText(helper))
      runShell(
        s"PATH=$bin:$$PATH\nFAKE_HELM=$state\nexport FAKE_HELM\nsh $script $arg"
      )
    def dump: String =
      if Files.exists(state) then Files.readString(state) else "{}"
    def make(
        version: Option[String] = None,
        values: Option[String] = Some(
          "replicaCount: 2\nargs:\n  - |\n    keep\n"
        ),
        set: List[(String, String)] =
          List("replicas" -> "2", "args" -> "{--kubelet-insecure-tls}")
    ) =
      helmRelease(
        "helm install metrics-server",
        "metrics-server",
        "metrics-server/metrics-server",
        "https://example.org/charts/",
        "kube-system",
        version,
        values.map(Secret(_)),
        set,
        stateDir = shaDir.toString
      )
    val (helper, ensure) = make()
    check(
      "helmRelease: the helper is named for the namespace and the release",
      helper.id == "file[/usr/local/sbin/orphera-helm-kube-system-metrics-server]",
      helper.id
    )
    check(
      "helmRelease: the command runs the helper and is guarded by its check",
      part(ensure, _.run).contains(
        "orphera-helm-kube-system-metrics-server' ensure"
      ) && part(ensure, _.unless).contains("check")
    )
    check(
      "helmRelease: nothing installed fails the check and exists",
      run(helper, "check")._1 != 0 && run(helper, "exists")._1 != 0
    )
    val made = run(helper, "ensure")
    check(
      "helmRelease: ensure installs the newest chart when no version is given",
      made._1 == 0 && made._2.contains(
        "metrics-server/metrics-server 9.9.9 as metrics-server in kube-system"
      ) && dump.contains("\"version\": \"9.9.9\""),
      made.toString + dump
    )
    check(
      "helmRelease: it adds the repository and makes the namespace",
      dump.contains(
        "\"metrics-server\": \"https://example.org/charts/\""
      ) && dump.contains("\"create_ns\": true"),
      dump
    )
    check(
      "helmRelease: the values reach helm as a file, including a line that starts with a pipe",
      dump.contains("replicaCount: 2\\nargs:\\n  - |\\n    keep\\n"),
      dump
    )
    check(
      "helmRelease: the set pairs are passed as they are",
      dump.contains("\"replicas=2\", \"args={--kubelet-insecure-tls}\""),
      dump
    )
    check(
      "helmRelease: it waits with the timeout",
      dump.contains("\"wait\": true") && dump.contains("\"timeout\": \"10m\""),
      dump
    )
    check(
      "helmRelease: then the check passes and exists finds the release",
      run(helper, "check")._1 == 0 && run(helper, "exists")._1 == 0
    )
    val (changed, _) = make(set = List("replicas" -> "3"))
    check(
      "helmRelease: a changed description fails the check",
      run(changed, "check")._1 != 0
    )
    val (pinned, _) = make(version = Some("1.2.3"))
    check(
      "helmRelease: a pinned version is not the unpinned description",
      run(pinned, "check")._1 != 0
    )
    val again = run(pinned, "ensure")
    check(
      "helmRelease: a pinned version is installed as given",
      again._1 == 0 && again._2.contains("metrics-server 1.2.3") && dump
        .contains("\"version\": \"1.2.3\"") && run(pinned, "check")._1 == 0,
      again.toString + dump
    )
    val (ranged, _) = make(version = Some("~1.18.0"))
    val rangedMade = run(ranged, "ensure")
    check(
      "helmRelease: a version range is resolved by helm to the newest match",
      rangedMade._1 == 0 && rangedMade._2.contains(
        "metrics-server 1.18.9"
      ) && dump
        .contains("\"version\": \"1.18.9\"") && run(ranged, "check")._1 == 0,
      rangedMade.toString + dump
    )
    val gone = absentHelmRelease("remove it", "metrics-server", "kube-system")
    check(
      "helmRelease: removal is guarded by the helper and the release being deployed",
      part(gone, _.onlyIf)
        .contains("orphera-helm-kube-system-metrics-server' exists"),
      part(gone, _.onlyIf)
    )
    check(
      "helmRelease: remove uninstalls it and forgets the hash",
      run(pinned, "remove")._1 == 0 && run(pinned, "exists")._1 != 0 && run(
        pinned,
        "check"
      )._1 != 0
    )
    val (plain, _) = make(values = None, set = Nil)
    val plainMade = run(plain, "ensure")
    check(
      "helmRelease: with no values there is no -f and no --set",
      plainMade._1 == 0 && !dump.contains("\"values\": \"") && dump.contains(
        "\"sets\": []"
      ),
      dump
    )
    val (noWait, _) = helmRelease(
      "x",
      "r",
      "a/b",
      "http://h/",
      "ns",
      wait = false,
      stateDir = shaDir.toString
    )
    val noWaitMade = run(noWait, "ensure")
    check(
      "helmRelease: without wait the release is installed with no --wait",
      noWaitMade._1 == 0 && dump.contains("\"ns/r\": {") && dump.contains(
        "\"wait\": false"
      ),
      dump
    )
    val caFile = dir.resolve("ca.crt")
    val (fromFile, _) = helmRelease(
      "x",
      "f",
      "a/b",
      "http://h/",
      "ns",
      values = Some(Secret("cm:\n  rootCA: |\n    @@CA@@\n  other: 1\n")),
      stateDir = shaDir.toString,
      valuesFrom = List("CA" -> caFile.toString)
    )
    val missingFile = run(fromFile, "ensure")
    check(
      "helmRelease: a values file that is missing stops the install",
      missingFile._1 != 0 && missingFile._2.contains("is missing") && !dump
        .contains("\"ns/f\""),
      missingFile.toString
    )
    Files.writeString(caFile, "LINE1\nLINE2\n")
    val fromFileMade = run(fromFile, "ensure")
    check(
      "helmRelease: the placeholder line is replaced by the file, indented like the placeholder",
      fromFileMade._1 == 0 && dump.contains(
        "cm:\\n  rootCA: |\\n    LINE1\\n    LINE2\\n  other: 1\\n"
      ),
      fromFileMade.toString + dump
    )
    val (reuse, _) = helmRelease(
      "x",
      "f",
      "a/b",
      "http://h/",
      "ns",
      values = Some(Secret("x: 1\n")),
      stateDir = shaDir.toString,
      reuseValues = true,
      variant = "more"
    )
    val reuseMade = run(reuse, "ensure")
    check(
      "helmRelease: with reuseValues the installed chart version is kept and --reuse-values is passed",
      reuseMade._1 == 0 && reuseMade._2.contains("a/b 9.9.9 as f in ns") && dump
        .contains("\"reuse\": true") && dump.contains("\"create_ns\": false"),
      reuseMade.toString + dump
    )
    val (reuseMissing, _) = helmRelease(
      "x",
      "nothere",
      "a/b",
      "http://h/",
      "ns",
      values = Some(Secret("x: 1\n")),
      stateDir = shaDir.toString,
      reuseValues = true
    )
    val reuseNone = run(reuseMissing, "ensure")
    check(
      "helmRelease: a variant has its own helper and state file",
      reuse.id == "file[/usr/local/sbin/orphera-helm-ns-f-more]" && run(
        reuse,
        "check"
      )._1 == 0 && Files.exists(shaDir.resolve("ns-f-more.sha")),
      reuse.id
    )
    check(
      "helmRelease: with reuseValues a release that is not installed stops the helper",
      reuseNone._1 != 0 && reuseNone._2.contains("is not installed") && !dump
        .contains("\"ns/nothere\""),
      reuseNone.toString
    )
    val extraFile = dir.resolve("extra.yaml")
    val (withExtra, _) = helmRelease(
      "x",
      "e",
      "a/b",
      "http://h/",
      "ns",
      values = Some(Secret("a: 1\n")),
      stateDir = shaDir.toString,
      valuesFiles = List(extraFile.toString)
    )
    val noExtra = run(withExtra, "ensure")
    check(
      "helmRelease: a values file that is not there is not passed",
      noExtra._1 == 0 && dump.contains("\"ns/e\": {") && dump.contains(
        "\"files\": [\"a: 1\\n\\n\"]"
      ),
      noExtra.toString + dump
    )
    Files.writeString(extraFile, "b: 2\n")
    val withExtraMade = run(withExtra, "ensure")
    check(
      "helmRelease: a values file that is there is passed after the values",
      withExtraMade._1 == 0 && dump.contains(
        "\"files\": [\"a: 1\\n\\n\", \"b: 2\\n\"]"
      ),
      withExtraMade.toString + dump
    )
    check(
      "helmRelease: a values file path with a space is refused",
      scala.util
        .Try(
          helmRelease(
            "x",
            "r",
            "a/b",
            "https://h",
            "ns",
            valuesFiles = List("/a b")
          )
        )
        .isFailure
    )
    check(
      "helmRelease: a placeholder name in lower case is refused",
      scala.util
        .Try(
          helmRelease(
            "x",
            "r",
            "a/b",
            "https://h",
            "ns",
            valuesFrom = List("ca" -> "/x")
          )
        )
        .isFailure
    )
    check(
      "helmRelease: a chart without a repository is refused",
      scala.util
        .Try(helmRelease("x", "r", "chart", "https://h", "ns"))
        .isFailure
    )
    check(
      "helmRelease: a repository that is not a URL is refused",
      scala.util.Try(helmRelease("x", "r", "a/b", "h", "ns")).isFailure
    )
    check(
      "helmRelease: a namespace with a space is refused",
      scala.util.Try(helmRelease("x", "r", "a/b", "https://h", "a b")).isFailure
    )
    check(
      "helmRelease: values with the closing line are refused",
      scala.util
        .Try(
          helmRelease(
            "x",
            "r",
            "a/b",
            "https://h",
            "ns",
            values = Some(Secret("a\nORPHERA_VALUES_END\nb"))
          )
        )
        .isFailure
    )
    check(
      "helmRelease: a version with a quote is refused",
      scala.util
        .Try(
          helmRelease("x", "r", "a/b", "https://h", "ns", version = Some("1'2"))
        )
        .isFailure
    )

  // A stand-in for virsh: the secrets are kept in $FAKE_VIRSH (a JSON file).
  private val fakeVirsh: String =
    """#!/usr/bin/python3
import json, os, re, sys
P = os.environ['FAKE_VIRSH']
S = json.load(open(P)) if os.path.exists(P) else {}
a = sys.argv[1:]
assert a[:2] == ['-c', 'qemu:///system'], a
a = a[2:]
if a[0] == 'secret-define':
    u = re.search('<uuid>(.*)</uuid>', open(a[2]).read()).group(1)
    S.setdefault(u, None)
elif a[0] == 'secret-set-value':
    if a[2] not in S:
        sys.exit(1)
    S[a[2]] = a[4]
elif a[0] == 'secret-get-value':
    if S.get(a[1]) is None:
        sys.exit(1)
    print(S[a[1]])
else:
    sys.exit(3)
json.dump(S, open(P, 'w'))
"""

  // A stand-in for virsh with domains: $FAKE_DOMS holds one "name enable|disable" per line.
  private val fakeVirshDomains: String =
    """#!/usr/bin/python3
import os, sys
P = os.environ['FAKE_DOMS']
D = dict(l.split() for l in open(P).read().splitlines() if l.strip())
a = sys.argv[1:]
assert a[:2] == ['-c', 'qemu:///system'], a
a = a[2:]
if a[:3] == ['list', '--all', '--name']:
    for n in D:
        print(n)
    print()
elif a[0] == 'dominfo':
    if a[1] not in D:
        sys.stderr.write('error: failed to get domain\n')
        sys.exit(1)
    print('Name:           ' + a[1])
    print('Autostart:      ' + D[a[1]])
elif a[0] == 'autostart':
    off = a[1] == '--disable'
    n = a[-1]
    if n not in D or n == 'transient1':
        sys.stderr.write('error: cannot set autostart\n')
        sys.exit(1)
    D[n] = 'disable' if off else 'enable'
    open(P, 'w').write(''.join(k + ' ' + v + '\n' for k, v in D.items()))
else:
    sys.exit(3)
"""

  private def libvirtAutostartChecks(): Unit =
    val dir = Files.createTempDirectory("virshdoms")
    val bin = dir.resolve("bin")
    Files.createDirectory(bin)
    val fake = bin.resolve("virsh")
    Files.writeString(fake, fakeVirshDomains)
    fake.toFile.setExecutable(true)
    val doms = dir.resolve("doms")
    def setDoms(text: String): Unit = Files.writeString(doms, text)
    def sh(script: String): (Int, String) =
      runShell(
        s"PATH=$bin:$$PATH\nFAKE_DOMS=$doms\nexport FAKE_DOMS\n$script"
      )
    def part(r: ApplyResource, pick: ApplyResource.Command => String): String =
      r match
        case c: ApplyResource.Command => pick(c)
        case other                    => s"not a command: $other"
    def state: String = Files.readString(doms)
    val on = Resources.libvirtAutostart("on", List("a", "b"), enabled = true)
    setDoms("a disable\nb enable\nc disable\n")
    check(
      "libvirtAutostart: a VM that is off means it is needed",
      sh(part(on, _.unless))._1 != 0
    )
    val r1 = sh(part(on, _.run))
    check(
      "libvirtAutostart: it turns on the one that is off and leaves the other",
      r1._1 == 0 && r1._2.contains("a: autostart turned on") &&
        r1._2.contains("b: autostart is already on") && state.contains(
          "a enable"
        ) && state.contains("c disable"),
      r1.toString + state
    )
    check(
      "libvirtAutostart: it then means unchanged",
      sh(part(on, _.unless))._1 == 0
    )
    val off = Resources.libvirtAutostart("off", List("a"), enabled = false)
    check(
      "libvirtAutostart: off is needed while it is on",
      sh(part(off, _.unless))._1 != 0
    )
    val r2 = sh(part(off, _.run))
    check(
      "libvirtAutostart: it turns it off",
      r2._1 == 0 && r2._2.contains("a: autostart turned off") && state
        .contains("a disable"),
      r2.toString
    )
    val missing =
      Resources.libvirtAutostart("m", List("a", "nope"), enabled = true)
    check(
      "libvirtAutostart: a name that is not defined is never unchanged",
      sh(part(missing, _.unless))._1 != 0
    )
    val r3 = sh(part(missing, _.run))
    check(
      "libvirtAutostart: it fails for a name that is not defined, after doing the others",
      r3._1 != 0 && r3._2.contains("nope is not defined") &&
        r3._2.contains("failed: nope") && state.contains("a enable"),
      r3.toString
    )
    setDoms("a disable\nb enable\ntransient1 disable\n")
    val r4 =
      sh(part(Resources.libvirtAutostart("t", List("transient1"), true), _.run))
    check(
      "libvirtAutostart: it fails when virsh refuses",
      r4._1 != 0 && r4._2.contains("transient1: error: cannot set autostart"),
      r4.toString
    )
    setDoms("a disable\nb disable\n")
    val all = Resources.libvirtAutostart("all", Nil, enabled = true)
    val r5 = sh(part(all, _.run))
    check(
      "libvirtAutostart: with no names it covers every defined VM",
      r5._1 == 0 && state == "a enable\nb enable\n" && sh(
        part(all, _.unless)
      )._1 == 0,
      r5.toString + state
    )
    setDoms("")
    check(
      "libvirtAutostart: with no VMs defined it is unchanged and the run says so",
      sh(part(all, _.unless))._1 == 0 &&
        sh(part(all, _.run))._2.contains("no VMs defined"),
      sh(part(all, _.run)).toString
    )
    check(
      "libvirtAutostart: unusual names are refused",
      scala.util
        .Try(Resources.libvirtAutostart("x", List("a;b"), true))
        .isFailure
    )

  private def libvirtSecretChecks(): Unit =
    val dir = Files.createTempDirectory("virsh")
    val bin = dir.resolve("bin")
    Files.createDirectory(bin)
    val fake = bin.resolve("virsh")
    Files.writeString(fake, fakeVirsh)
    check(
      "libvirtSecret: the fake virsh is executable",
      fake.toFile.setExecutable(true)
    )
    val state = dir.resolve("state")
    def sh(script: String): (Int, String) =
      runShell(
        s"PATH=$bin:$$PATH\nFAKE_VIRSH=$state\nexport FAKE_VIRSH\n$script"
      )
    def part(r: ApplyResource, pick: ApplyResource.Command => String): String =
      r match
        case c: ApplyResource.Command => pick(c)
        case other                    => s"not a command: $other"
    val uuid = "8c256f90-1c37-4fb6-b8be-cedcf0fffd3c"
    val sec = libvirtSecret(
      "the Ceph secret",
      uuid,
      "ceph",
      "client.cinder secret",
      Secret("QUJDREVGR0g=")
    )
    check(
      "libvirtSecret: no secret means it is needed",
      sh(part(sec, _.unless))._1 != 0
    )
    val made = sh(part(sec, _.run))
    check(
      "libvirtSecret: it defines the secret and sets the value",
      made._1 == 0 && made._2.contains(s"libvirt secret $uuid set"),
      made.toString
    )
    check(
      "libvirtSecret: it then means unchanged",
      sh(part(sec, _.unless))._1 == 0
    )
    val other = libvirtSecret(
      "x",
      uuid,
      "ceph",
      "client.cinder secret",
      Secret("QUJDREVGR0g9")
    )
    check(
      "libvirtSecret: another value means it is needed",
      sh(part(other, _.unless))._1 != 0
    )
    check(
      "libvirtSecret: the new value replaces the old one",
      sh(part(other, _.run))._1 == 0 && sh(part(other, _.unless))._1 == 0 && sh(
        part(sec, _.unless)
      )._1 != 0
    )
    check(
      "libvirtSecret: a uuid that is not one is refused",
      scala.util
        .Try(libvirtSecret("x", "not-a-uuid", "ceph", "n", Secret("QUJD")))
        .isFailure
    )
    check(
      "libvirtSecret: a value with a quote is refused",
      scala.util
        .Try(libvirtSecret("x", uuid, "ceph", "n", Secret("QU'JD")))
        .isFailure
    )
    check(
      "libvirtSecret: a usage name with a tag is refused",
      scala.util
        .Try(libvirtSecret("x", uuid, "ceph", "<a>", Secret("QUJD")))
        .isFailure
    )
    check(
      "libvirtSecret: an unknown usage type is refused",
      scala.util
        .Try(libvirtSecret("x", uuid, "nfs", "n", Secret("QUJD")))
        .isFailure
    )

  private def cephChecks(): Unit =
    val dir = Files.createTempDirectory("ceph")
    val bin = dir.resolve("bin")
    Files.createDirectory(bin)
    val fake = bin.resolve("cephadm")
    Files.writeString(fake, fakeCephadm)
    check(
      "ceph: the fake cephadm is executable",
      fake.toFile.setExecutable(true)
    )
    val state = dir.resolve("state")
    def sh(script: String, down: Boolean = false): (Int, String) =
      val env = if down then "FAKE_CEPH_DOWN=1\nexport FAKE_CEPH_DOWN\n" else ""
      runShell(
        s"PATH=$bin:$$PATH\nFAKE_CEPH=$state\nexport FAKE_CEPH\n$env$script"
      )
    def dump: String = sh("cephadm shell -- dump")._2
    def part(r: ApplyResource, pick: ApplyResource.Command => String): String =
      r match
        case c: ApplyResource.Command => pick(c)
        case other                    => s"not a command: $other"
    // pools
    val pool = cephPool("the volumes pool", "volumes")
    check(
      "cephPool: no pool means it is needed",
      sh(part(pool, _.unless))._1 != 0
    )
    val made = sh(part(pool, _.run))
    check(
      "cephPool: it makes the pool and initialises it for rbd",
      made._1 == 0 && made._2.contains("pool volumes ready") && dump.contains(
        "rbd pool init volumes"
      ),
      made.toString + dump
    )
    check(
      "cephPool: the pool then means unchanged",
      sh(part(pool, _.unless))._1 == 0
    )
    check(
      "cephPool: a pool with a similar name does not count",
      sh(part(cephPool("x", "vol"), _.unless))._1 != 0
    )
    val fs = cephPool("the data pool", "cephfs_data", application = "cephfs")
    sh(part(fs, _.run))
    check(
      "cephPool: another application is enabled instead of rbd init",
      dump.contains("pool application enable cephfs_data cephfs") && !dump
        .contains("rbd pool init cephfs_data"),
      dump
    )
    check(
      "cephPool: a bad pool name is refused",
      scala.util.Try(cephPool("x", "a b")).isFailure
    )
    // users
    val aes = cephKeyText(1, 10)
    val user = cephUser(
      "client.cinder",
      "client.cinder",
      Secret(aes),
      List("mon" -> "profile rbd", "osd" -> "profile rbd pool=volumes")
    )
    check(
      "cephUser: no user means it is needed",
      sh(part(user, _.unless))._1 != 0
    )
    val imported = sh(part(user, _.run))
    check(
      "cephUser: it imports the user and says so",
      imported._1 == 0 && imported._2.contains("client.cinder ready"),
      imported.toString
    )
    check(
      "cephUser: an aes key first allows aes",
      dump.contains("auth_allowed_ciphers aes,aes256k"),
      dump
    )
    check(
      "cephUser: the key and both capabilities are in Ceph",
      dump.contains(aes) && dump.contains("profile rbd pool=volumes") && dump
        .contains("\"mon\": \"profile rbd\""),
      dump
    )
    check(
      "cephUser: the keyring file is gone afterwards",
      !Files.exists(Path.of("/tmp/orphera-client.cinder.keyring"))
    )
    check("cephUser: it then means unchanged", sh(part(user, _.unless))._1 == 0)
    val rotated = cephUser(
      "rotated",
      "client.cinder",
      Secret(cephKeyText(1, 40)),
      List("mon" -> "profile rbd", "osd" -> "profile rbd pool=volumes")
    )
    check(
      "cephUser: another key means it is needed",
      sh(part(rotated, _.unless))._1 != 0
    )
    sh(part(rotated, _.run))
    check(
      "cephUser: running it puts the new key right",
      sh(part(rotated, _.unless))._1 == 0 && sh(part(user, _.unless))._1 != 0
    )
    val widerCaps = cephUser(
      "wider",
      "client.cinder",
      Secret(cephKeyText(1, 40)),
      List("mon" -> "profile rbd", "osd" -> "profile rbd pool=images")
    )
    check(
      "cephUser: a different capability means it is needed",
      sh(part(widerCaps, _.unless))._1 != 0
    )
    val newer = cephKeyText(2, 70)
    val modern = cephUser(
      "modern",
      "client.glance",
      Secret(newer),
      List("mon" -> "allow r", "mgr" -> "allow rw")
    )
    val before = dump
    val m = sh(part(modern, _.run))
    check(
      "cephUser: an aes256k key leaves the cipher setting alone and says so",
      m._1 == 0 && m._2.contains("client.glance has an aes256k key") && dump
        .split("auth_allowed_ciphers")
        .length == before.split("auth_allowed_ciphers").length,
      m.toString
    )
    check("cephUser: and the user is made", sh(part(modern, _.unless))._1 == 0)
    check(
      "cephUser: a name without a type is refused",
      scala.util
        .Try(cephUser("x", "cinder", Secret(aes), List("mon" -> "profile rbd")))
        .isFailure
    )
    check(
      "cephUser: text that is not a cephx key is refused",
      scala.util
        .Try(
          cephUser(
            "x",
            "client.a",
            Secret("not a key"),
            List("mon" -> "profile rbd")
          )
        )
        .isFailure
    )
    check(
      "cephUser: a capability with a quote is refused",
      scala.util
        .Try(
          cephUser(
            "x",
            "client.a",
            Secret(aes),
            List("mon" -> "profile \"rbd\"")
          )
        )
        .isFailure
    )
    check(
      "cephUser: an unknown capability type is refused",
      scala.util
        .Try(cephUser("x", "client.a", Secret(aes), List("net" -> "allow")))
        .isFailure
    )
    check(
      "cephUser: no capabilities is refused",
      scala.util.Try(cephUser("x", "client.a", Secret(aes), Nil)).isFailure
    )
    // removal
    val noUser = absentCephUser("remove client.cinder", "client.cinder")
    check(
      "absentCephUser: it is wanted while the user is listed",
      sh(part(noUser, _.onlyIf))._1 == 0
    )
    check(
      "absentCephUser: and also when Ceph cannot be queried, so the failure is shown",
      sh(part(noUser, _.onlyIf), down = true)._1 == 0
    )
    val removedUser = sh(part(noUser, _.run))
    check(
      "absentCephUser: it removes the user",
      removedUser._1 == 0 && removedUser._2.contains(
        "client.cinder removed"
      ) && !dump.contains("\"client.cinder\""),
      removedUser.toString + dump
    )
    check(
      "absentCephUser: nothing to do afterwards",
      sh(part(noUser, _.onlyIf))._1 != 0
    )
    // object gateway users
    val s3 = rgwUser(
      "the etcd-backup S3 user",
      "etcd-backup",
      "etcd backups",
      "ACCESSKEY1",
      Secret("SecretKeyOne24Chars")
    )
    check(
      "rgwUser: no user means it is needed",
      sh(part(s3, _.unless))._1 != 0
    )
    val s3made = sh(part(s3, _.run))
    check(
      "rgwUser: it makes the user with the display name and says so",
      s3made._1 == 0 && s3made._2.contains(
        "RGW user etcd-backup created"
      ) && dump.contains("rgw user create etcd-backup etcd backups"),
      s3made.toString + dump
    )
    check(
      "rgwUser: the user with that key pair then means unchanged",
      sh(part(s3, _.unless))._1 == 0
    )
    val s3again = sh(part(s3, _.run))
    check(
      "rgwUser: running it again adds a key to the existing user, not a second user",
      s3again._1 == 0 && s3again._2.contains("given the key ACCESSKEY1"),
      s3again.toString + dump
    )
    val s3other = rgwUser(
      "x",
      "etcd-backup",
      "etcd backups",
      "ACCESSKEY2",
      Secret("SecretKeyTwo24Chars")
    )
    check(
      "rgwUser: another key pair means it is needed",
      sh(part(s3other, _.unless))._1 != 0
    )
    val s3second = sh(part(s3other, _.run))
    check(
      "rgwUser: it adds the key pair and leaves the first one",
      s3second._1 == 0 && sh(part(s3other, _.unless))._1 == 0 && sh(
        part(s3, _.unless)
      )._1 == 0,
      s3second.toString + dump
    )
    val s3wrongSecret = rgwUser(
      "x",
      "etcd-backup",
      "etcd backups",
      "ACCESSKEY1",
      Secret("NotTheSecretAtAll123")
    )
    check(
      "rgwUser: the access key with another secret does not count",
      sh(part(s3wrongSecret, _.unless))._1 != 0
    )
    check(
      "rgwUser: a key with a space is refused",
      scala.util
        .Try(rgwUser("x", "u", "n", "A B", Secret("SecretKeyOne24Chars")))
        .isFailure
    )
    check(
      "rgwUser: a secret with a quote is refused",
      scala.util
        .Try(rgwUser("x", "u", "n", "ACCESSKEY1", Secret("a'b'c'd'e")))
        .isFailure
    )
    check(
      "rgwUser: a display name with a quote is refused",
      scala.util
        .Try(
          rgwUser("x", "u", "it's", "ACCESSKEY1", Secret("SecretKeyOne24Chars"))
        )
        .isFailure
    )
    val noS3 = absentRgwUser("remove the S3 user", "etcd-backup")
    check(
      "absentRgwUser: it is wanted while the user is listed",
      sh(part(noS3, _.onlyIf))._1 == 0
    )
    check(
      "absentRgwUser: and when the gateway cannot be queried",
      sh(part(noS3, _.onlyIf), down = true)._1 == 0
    )
    val s3gone = sh(part(noS3, _.run))
    check(
      "absentRgwUser: it removes the user",
      s3gone._1 == 0 && s3gone._2.contains("RGW user etcd-backup removed"),
      s3gone.toString + dump
    )
    check(
      "absentRgwUser: nothing to do afterwards",
      sh(part(noS3, _.onlyIf))._1 != 0
    )
    check(
      "absentCephUser: a cluster that is down fails the removal",
      sh(part(noUser, _.run), down = true)._1 != 0
    )
    val noPool = absentCephPool("remove the volumes pool", "volumes")
    check(
      "absentCephPool: it is wanted while the pool is listed",
      sh(part(noPool, _.onlyIf))._1 == 0
    )
    check(
      "absentCephPool: and when Ceph cannot be queried",
      sh(part(noPool, _.onlyIf), down = true)._1 == 0
    )
    val removedPool = sh(part(noPool, _.run))
    check(
      "absentCephPool: it deletes the pool",
      removedPool._1 == 0 && removedPool._2.contains(
        "pool volumes removed"
      ) && !dump.contains("\"volumes\""),
      removedPool.toString + dump
    )
    check(
      "absentCephPool: and sets pool deletion back to false",
      dump.contains("\"mon_allow_pool_delete\": \"false\""),
      dump
    )
    check(
      "absentCephPool: nothing to do afterwards",
      sh(part(noPool, _.onlyIf))._1 != 0
    )
    check(
      "absentCephPool: a pool that is not there fails the removal",
      sh(part(noPool, _.run))._1 != 0
    )
    val rgwPools = absentCephPools(
      "remove the RGW pools",
      exact = List(".rgw.root"),
      prefixes = List("default.rgw.")
    )
    check(
      "absentCephPools: nothing matches yet, so nothing is wanted",
      sh(part(rgwPools, _.onlyIf))._1 != 0
    )
    check(
      "absentCephPools: and it does nothing when it runs",
      sh(part(rgwPools, _.run))._1 == 0
    )
    for p <- List(
        ".rgw.root",
        ".rgw.root2",
        "rgw.root",
        "default.rgw.log",
        "default.rgw.buckets.data",
        "default.rgwx",
        "volumes"
      )
    do sh(s"cephadm shell -- ceph osd pool create $p 8")
    check(
      "absentCephPools: it is wanted while a pool matches",
      sh(part(rgwPools, _.onlyIf))._1 == 0
    )
    check(
      "absentCephPools: and when Ceph cannot be queried",
      sh(part(rgwPools, _.onlyIf), down = true)._1 == 0
    )
    val rgwGone = sh(part(rgwPools, _.run))
    check(
      "absentCephPools: it removes the pools that match",
      rgwGone._1 == 0 && rgwGone._2.contains("pools removed:") &&
        !dump.contains("\".rgw.root\"") &&
        !dump.contains("\"default.rgw.log\"") &&
        !dump.contains("\"default.rgw.buckets.data\""),
      rgwGone.toString + dump
    )
    check(
      "absentCephPools: pools with a similar name stay",
      dump.contains("\".rgw.root2\"") && dump.contains("\"rgw.root\"") &&
        dump.contains("\"default.rgwx\"") && dump.contains("\"volumes\""),
      dump
    )
    check(
      "absentCephPools: and sets pool deletion back to false",
      dump.contains("\"mon_allow_pool_delete\": \"false\""),
      dump
    )
    check(
      "absentCephPools: nothing to do afterwards",
      sh(part(rgwPools, _.onlyIf))._1 != 0
    )
    check(
      "absentCephPools: a cluster that is down fails the removal",
      sh(part(rgwPools, _.run), down = true)._1 != 0
    )
    check(
      "absentCephPools: a name with a space is refused",
      scala.util.Try(absentCephPools("x", exact = List("a b"))).isFailure
    )
    check(
      "absentCephPools: no name at all is refused",
      scala.util.Try(absentCephPools("x")).isFailure
    )
    // configuration options
    val optsRes = cephConfig(
      "the RGW options",
      "client.rgw.x",
      List("rgw_a" -> "member,admin", "rgw_b" -> "true", "other" -> "keep")
    )
    check(
      "cephConfig: no options means it is needed",
      sh(part(optsRes, _.unless))._1 != 0
    )
    val optsMade = sh(part(optsRes, _.run))
    check(
      "cephConfig: it sets every option",
      optsMade._1 == 0 && optsMade._2.contains(
        "3 option(s) set for client.rgw.x"
      ) && dump.contains("member,admin"),
      optsMade.toString + dump
    )
    check(
      "cephConfig: it then means unchanged",
      sh(part(optsRes, _.unless))._1 == 0
    )
    check(
      "cephConfig: another value means it is needed",
      sh(
        part(
          cephConfig("x", "client.rgw.x", List("rgw_b" -> "false")),
          _.unless
        )
      )._1 != 0
    )
    check(
      "cephConfig: a value with a single quote is refused",
      scala.util
        .Try(cephConfig("x", "client.rgw.x", List("rgw_a" -> "it's")))
        .isFailure
    )
    check(
      "cephConfig: no options is refused",
      scala.util.Try(cephConfig("x", "client.rgw.x", Nil)).isFailure
    )
    val optsGone =
      absentCephConfig("remove the options", "client.rgw.x", "rgw_")
    check(
      "absentCephConfig: it is wanted while an option with the prefix is set, and when Ceph is down",
      sh(part(optsGone, _.onlyIf))._1 == 0 && sh(
        part(optsGone, _.onlyIf),
        down = true
      )._1 == 0
    )
    val optsRemoved = sh(part(optsGone, _.run))
    check(
      "absentCephConfig: it removes the options with the prefix only",
      optsRemoved._1 == 0 && sh(
        "cephadm shell -- ceph config get client.rgw.x rgw_a"
      )._1 != 0 && sh(
        "cephadm shell -- ceph config get client.rgw.x other"
      )._2.trim == "keep",
      optsRemoved.toString + dump
    )
    check(
      "absentCephConfig: nothing to do afterwards",
      sh(part(optsGone, _.onlyIf))._1 != 0
    )
    // orchestrator hosts and placement
    val newHost = cephHost("add tst2", "tst2", "10.10.5.14")
    check(
      "cephHost: an unknown host means it is needed",
      sh(part(newHost, _.unless))._1 != 0
    )
    check(
      "cephHost: and also when Ceph cannot be queried",
      sh(part(newHost, _.unless), down = true)._1 != 0
    )
    val hostAdded = sh(part(newHost, _.run))
    check(
      "cephHost: it adds the host with its address",
      hostAdded._1 == 0 && hostAdded._2.contains(
        "host tst2 (10.10.5.14) added"
      ),
      hostAdded.toString + dump
    )
    check(
      "cephHost: it then means unchanged",
      sh(part(newHost, _.unless))._1 == 0
    )
    check(
      "cephHost: another address means it is needed",
      sh(part(cephHost("x", "tst2", "10.10.5.99"), _.unless))._1 != 0
    )
    check(
      "cephHost: a host listed by its full name counts (tst0.example)",
      sh(part(cephHost("x", "tst0", "10.10.5.12"), _.unless))._1 == 0
    )
    check(
      "cephHost: a bad address is refused",
      scala.util.Try(cephHost("x", "tst2", "10.0.0.1; reboot")).isFailure
    )
    val mons =
      cephPlacement("mons on three hosts", "mon", List("tst0", "tst1", "tst2"))
    check(
      "cephPlacement: no placement means it is needed",
      sh(part(mons, _.unless))._1 != 0
    )
    val placed = sh(part(mons, _.run))
    check(
      "cephPlacement: it applies the placement",
      placed._1 == 0 && placed._2.contains("mon placed on tst0,tst1,tst2"),
      placed.toString + dump
    )
    check(
      "cephPlacement: it then means unchanged",
      sh(part(mons, _.unless))._1 == 0
    )
    check(
      "cephPlacement: the same hosts in another order are unchanged",
      sh(
        part(cephPlacement("x", "mon", List("tst2", "tst0", "tst1")), _.unless)
      )._1 == 0
    )
    check(
      "cephPlacement: another set of hosts means it is needed",
      sh(
        part(cephPlacement("x", "mon", List("tst0", "tst1")), _.unless)
      )._1 != 0
    )
    check(
      "cephPlacement: another service type is not satisfied by it",
      sh(
        part(
          cephPlacement("x", "mgr", List("tst0", "tst1", "tst2"), 60),
          _.unless
        )
      )._1 != 0
    )
    check(
      "cephPlacement: a cluster that is down means it is needed",
      sh(part(mons, _.unless), down = true)._1 != 0
    )
    check(
      "cephPlacement: no hosts is refused",
      scala.util.Try(cephPlacement("x", "mon", Nil)).isFailure
    )
    check(
      "cephPlacement: a host name with a quote is refused",
      scala.util.Try(cephPlacement("x", "mon", List("a'b"))).isFailure
    )
    // orchestrator service
    val stateDir = dir.resolve("sha").toString
    val svcSpec =
      "service_type: rgw\nservice_id: x\nplacement:\n  hosts:\n    - @@HOST@@\nspec:\n  rgw_frontend_port: 8080"
    val svc = cephOrchService(
      "the RGW service",
      "rgw",
      "x",
      svcSpec,
      "10.10.5.12",
      "tst0",
      stateDir
    )
    check(
      "cephOrchService: no service means it is needed",
      sh(part(svc, _.unless))._1 != 0
    )
    val svcMade = sh(part(svc, _.run))
    check(
      "cephOrchService: it applies the spec with the host's name in it",
      svcMade._1 == 0 && svcMade._2.contains("rgw.x applied") && dump.contains(
        "- tst0.example"
      ),
      svcMade.toString + dump
    )
    check(
      "cephOrchService: the spec file is gone afterwards",
      !Files.exists(Path.of("/tmp/orphera-rgw-x.yaml"))
    )
    check(
      "cephOrchService: it then means unchanged",
      sh(part(svc, _.unless))._1 == 0
    )
    val svcOther = cephOrchService(
      "x",
      "rgw",
      "x",
      svcSpec.replace("8080", "8081"),
      "10.10.5.12",
      "tst0",
      stateDir
    )
    check(
      "cephOrchService: another spec means it is needed",
      sh(part(svcOther, _.unless))._1 != 0
    )
    val svcNoHost = cephOrchService(
      "x",
      "rgw",
      "y",
      svcSpec.replace("service_id: x", "service_id: y"),
      "10.9.9.9",
      "nowhere",
      stateDir
    )
    val svcNoHostRun = sh(part(svcNoHost, _.run))
    check(
      "cephOrchService: no matching host fails with a message",
      svcNoHostRun._1 != 0 && svcNoHostRun._2.contains(
        "no Ceph orchestrator host"
      ),
      svcNoHostRun.toString
    )
    val svcRefused = cephOrchService(
      "x",
      "rgw",
      "z",
      svcSpec
        .replace("service_id: x", "service_id: z") + "\n  unknown_field: 1",
      "10.10.5.12",
      "tst0",
      stateDir
    )
    val svcRefusedRun = sh(part(svcRefused, _.run))
    check(
      "cephOrchService: a spec cephadm refuses with exit 0 fails with cephadm's message",
      svcRefusedRun._1 != 0 && svcRefusedRun._2.contains(
        "cephadm did not take the spec of rgw.z"
      ) && svcRefusedRun._2.contains("unexpected keyword argument"),
      svcRefusedRun.toString
    )
    check(
      "cephOrchService: a refused spec leaves no state file, so the next run tries again",
      !Files.exists(Path.of(cephOrchStatePath("rgw", "z", stateDir))) &&
        sh(part(svcRefused, _.unless))._1 != 0
    )
    check(
      "cephOrchService: a spec with a dollar sign is refused",
      scala.util
        .Try(cephOrchService("x", "rgw", "x", "a: $b", "10.10.5.12", "tst0"))
        .isFailure
    )
    check(
      "cephOrchService: a spec with a SPEC_END line is refused",
      scala.util
        .Try(
          cephOrchService(
            "x",
            "rgw",
            "x",
            "a: b\nSPEC_END",
            "10.10.5.12",
            "tst0"
          )
        )
        .isFailure
    )
    val noSvc =
      absentCephOrchService("remove the RGW service", "rgw", "x", stateDir)
    check(
      "absentCephOrchService: it is wanted while the service is listed, and when Ceph is down",
      sh(part(noSvc, _.onlyIf))._1 == 0 && sh(
        part(noSvc, _.onlyIf),
        down = true
      )._1 == 0
    )
    val svcGone = sh(part(noSvc, _.run))
    check(
      "absentCephOrchService: it removes the service and its state file",
      svcGone._1 == 0 && svcGone._2.contains("rgw.x removed") && !Files.exists(
        Path.of(cephOrchStatePath("rgw", "x", stateDir))
      ),
      svcGone.toString
    )
    check(
      "absentCephOrchService: nothing to do afterwards",
      sh(part(noSvc, _.onlyIf))._1 != 0
    )
    // filesystem and NFS cluster
    val fsRes = cephFilesystem("the filesystem", "cephfs")
    check(
      "cephFilesystem: no filesystem means it is needed",
      sh(part(fsRes, _.unless))._1 != 0
    )
    val fsMade = sh(part(fsRes, _.run))
    check(
      "cephFilesystem: it creates the filesystem and sees an active MDS",
      fsMade._1 == 0 && fsMade._2.contains(
        "filesystem cephfs created"
      ) && fsMade._2.contains("an MDS is active"),
      fsMade.toString
    )
    check(
      "cephFilesystem: it then means unchanged",
      sh(part(fsRes, _.unless))._1 == 0
    )
    val fsAgain = sh(part(fsRes, _.run))
    check(
      "cephFilesystem: running it again does not create it twice",
      fsAgain._1 == 0 && dump.split("fs volume create").length == 2,
      fsAgain.toString + dump
    )
    check(
      "cephFilesystem: a filesystem with a similar name does not count",
      sh(part(cephFilesystem("x", "ceph"), _.unless))._1 != 0
    )
    check(
      "cephFilesystem: a bad name is refused",
      scala.util.Try(cephFilesystem("x", "a b")).isFailure
    )
    val noFs = absentCephFilesystem("remove the filesystem", "cephfs")
    check(
      "absentCephFilesystem: it is wanted while the filesystem is listed, and when Ceph is down",
      sh(part(noFs, _.onlyIf))._1 == 0 && sh(
        part(noFs, _.onlyIf),
        down = true
      )._1 == 0
    )
    val fsGone = sh(part(noFs, _.run))
    check(
      "absentCephFilesystem: it removes it and puts pool deletion back to false",
      fsGone._1 == 0 && fsGone._2.contains("filesystem cephfs removed") && dump
        .contains("\"fs\": []") && dump.contains(
        "\"mon_allow_pool_delete\": \"false\""
      ),
      fsGone.toString + dump
    )
    check(
      "absentCephFilesystem: nothing to do afterwards",
      sh(part(noFs, _.onlyIf))._1 != 0
    )
    check(
      "absentCephFilesystem: a cluster that is down fails the removal",
      sh(part(noFs, _.run), down = true)._1 != 0
    )
    val listener = new java.net.ServerSocket(
      0,
      5,
      java.net.InetAddress.getByName("127.0.0.1")
    )
    try
      val nfsPort = listener.getLocalPort
      val nfsRes = cephNfsCluster(
        "the NFS cluster",
        "manila",
        "10.10.5.12",
        "tst0",
        nfsPort
      )
      val nfsLocal = cephNfsCluster(
        "the NFS cluster",
        "manila",
        "127.0.0.1",
        "tst0",
        nfsPort
      )
      check(
        "cephNfsCluster: no cluster means it is needed",
        sh(part(nfsLocal, _.unless))._1 != 0
      )
      val nfsMade = sh(part(nfsLocal, _.run))
      check(
        "cephNfsCluster: it creates the cluster on the matching host and waits for the port",
        nfsMade._1 == 0 && nfsMade._2.contains(
          "NFS cluster manila created on tst0.example"
        ) && nfsMade._2.contains("answers on"),
        nfsMade.toString
      )
      check(
        "cephNfsCluster: it then means unchanged",
        sh(part(nfsLocal, _.unless))._1 == 0
      )
      val byName = cephNfsCluster("x", "other", "10.9.9.9", "tst1", nfsPort)
      val viaName = sh(part(byName, _.run).replace("10.9.9.9", "127.0.0.1"))
      check(
        "cephNfsCluster: the host is found by its short name too",
        viaName._1 == 0 && viaName._2.contains("created on tst1.example"),
        viaName.toString
      )
      val nobody = cephNfsCluster("x", "third", "10.9.9.9", "nowhere", nfsPort)
      val noHost = sh(part(nobody, _.run))
      check(
        "cephNfsCluster: an address and name that match no host fail with a message",
        noHost._1 != 0 && noHost._2.contains("no Ceph orchestrator host"),
        noHost.toString
      )
      check(
        "cephNfsCluster: a listed cluster whose port does not answer is still needed",
        sh(
          part(nfsRes, _.unless)
            .replace("10.10.5.12", "127.0.0.1")
            .replace(nfsPort.toString, "1")
        )._1 != 0
      )
      check(
        "cephNfsCluster: a bad address is refused",
        scala.util.Try(cephNfsCluster("x", "a", "1.2.3.4; id", "h")).isFailure
      )
      val noNfs = absentCephNfsCluster("remove the NFS cluster", "manila")
      check(
        "absentCephNfsCluster: it is wanted while the cluster is listed, and when Ceph is down",
        sh(part(noNfs, _.onlyIf))._1 == 0 && sh(
          part(noNfs, _.onlyIf),
          down = true
        )._1 == 0
      )
      val nfsGone = sh(part(noNfs, _.run))
      check(
        "absentCephNfsCluster: it removes it",
        nfsGone._1 == 0 && nfsGone._2.contains("NFS cluster manila removed"),
        nfsGone.toString
      )
      check(
        "absentCephNfsCluster: nothing to do afterwards",
        sh(part(noNfs, _.onlyIf))._1 != 0
      )
    finally listener.close()

  // Stand-ins for `ovs-vsctl` and `ip` that keep Open vSwitch bridges, their ports and the manager in a JSON file;
  // `ovs-vsctl dump` prints it. A port on a bridge that does not exist fails, as it does for real.
  private val fakeOvs: String =
    """#!/usr/bin/python3
import json, os, sys
S = os.environ['FAKE_OVS']
st = json.load(open(S)) if os.path.exists(S) else {'bridges': {}, 'manager': ''}
def save():
    json.dump(st, open(S, 'w'))
a = sys.argv[1:]
prog = os.path.basename(sys.argv[0])
if prog == 'ip':
    if a[:2] == ['link', 'set']:
        if a[2] not in st['bridges']:
            print('Cannot find device "%s"' % a[2], file=sys.stderr); sys.exit(1)
        st['bridges'][a[2]]['up'] = (a[3] == 'up'); save(); sys.exit(0)
    if a[:3] == ['-o', 'link', 'show']:
        b = st['bridges'].get(a[3])
        if b is None:
            print('Device "%s" does not exist.' % a[3], file=sys.stderr); sys.exit(1)
        print('7: %s: <BROADCAST,MULTICAST%s> mtu 1500 state UNKNOWN' % (a[3], ',UP,LOWER_UP' if b['up'] else ''))
        sys.exit(0)
    sys.exit(2)
flag = ''
if a and a[0] in ('--may-exist', '--if-exists'):
    flag = a.pop(0)
cmd = a[0]
def need(name):
    if name not in st['bridges']:
        print('ovs-vsctl: no bridge named %s' % name, file=sys.stderr); sys.exit(1)
if cmd == 'dump':
    print(json.dumps(st, sort_keys=True))
elif cmd == 'br-exists':
    sys.exit(0 if a[1] in st['bridges'] else 2)
elif cmd == 'add-br':
    if a[1] in st['bridges'] and flag != '--may-exist':
        print('ovs-vsctl: bridge %s already exists' % a[1], file=sys.stderr); sys.exit(1)
    st['bridges'].setdefault(a[1], {'ports': [], 'up': False}); save()
elif cmd == 'add-port':
    need(a[1])
    if a[2] in st['bridges'][a[1]]['ports'] and flag != '--may-exist':
        sys.exit(1)
    if a[2] not in st['bridges'][a[1]]['ports']:
        st['bridges'][a[1]]['ports'].append(a[2])
    save()
elif cmd == 'list-ports':
    need(a[1])
    print('\n'.join(st['bridges'][a[1]]['ports']))
elif cmd == 'del-br':
    if a[1] not in st['bridges'] and flag != '--if-exists':
        need(a[1])
    st['bridges'].pop(a[1], None); save()
elif cmd == 'del-port':
    need(a[1])
    if a[2] in st['bridges'][a[1]]['ports']:
        st['bridges'][a[1]]['ports'].remove(a[2])
    elif flag != '--if-exists':
        sys.exit(1)
    save()
elif cmd == 'set-manager':
    st['manager'] = a[1]; save()
elif cmd == 'get-manager':
    print(st['manager'])
else:
    sys.exit(2)
"""

  private val nicNetplan: String =
    """network:
  version: 2
  ethernets:
    enp1s0:
      dhcp4: true
      addresses: [10.0.0.5/24]
    enp2s0:
      match:
        macaddress: "52:54:00:aa:bb:cc"
      set-name: enp2s0
      addresses: [192.168.9.5/24]
      routes:
        - to: 0.0.0.0/0
          via: 192.168.9.1
          table: 2
      routing-policy:
        - from: 192.168.9.5
          table: 2
          priority: 100
      nameservers:
        addresses: [8.8.8.8]
      dhcp4: false
      mtu: 9000
"""

  private def addresslessNicChecks(): Unit =
    if runShell("python3 -c 'import yaml'")._1 != 0 then
      check("addresslessNic: skipped, python3 has no PyYAML here", true)
    else
      val dir = Files.createTempDirectory("nic")
      val bin = dir.resolve("bin")
      Files.createDirectory(bin)
      def tool(name: String, body: String): Unit =
        val f = bin.resolve(name)
        Files.writeString(f, "#!/bin/sh\n" + body)
        f.toFile.setExecutable(true)
      tool("netplan", "echo \"netplan $*\" >> \"$FAKE_NIC/log\"\n")
      tool(
        "ip",
        """D="$FAKE_NIC"
case "$*" in
  "-4 -o addr show dev "*) cat "$D/addr" 2>/dev/null; exit 0 ;;
  "-4 -br addr show "*) cat "$D/addr" 2>/dev/null; exit 0 ;;
  "addr flush dev "*) : > "$D/addr"; echo "flush $4" >> "$D/log"; exit 0 ;;
  "rule del priority 100") [ -s "$D/rules" ] || exit 2; sed -i 1d "$D/rules"; echo "rule deleted" >> "$D/log"; exit 0 ;;
  "route flush table 2") echo "table 2 flushed" >> "$D/log"; exit 0 ;;
esac
exit 3
"""
      )
      val netplanFile = dir.resolve("50-cloud-init.yaml")
      val cloudInit = dir.resolve("cloud.cfg.d").resolve("99-off.cfg")
      def reset(): Unit =
        Files.writeString(netplanFile, nicNetplan)
        Files.writeString(
          dir.resolve("addr"),
          "2: enp2s0    inet 192.168.9.5/24 brd 192.168.9.255 scope global enp2s0\n"
        )
        Files.writeString(
          dir.resolve("rules"),
          "100: from 192.168.9.5 lookup 2\n"
        )
        Files.deleteIfExists(dir.resolve("log"))
        Files.deleteIfExists(cloudInit)
      reset()
      def sh(script: String): (Int, String) =
        runShell(s"PATH=$bin:$$PATH\nFAKE_NIC=$dir\nexport FAKE_NIC\n$script")
      def read(f: String): String =
        val p = dir.resolve(f)
        if Files.exists(p) then Files.readString(p) else ""
      val res = addresslessNic(
        "make enp2s0 an address-less layer-2 port",
        "enp2s0",
        netplanFile.toString,
        cloudInit.toString
      )
      def part(pick: ApplyResource.Command => String): String =
        res match
          case c: ApplyResource.Command => pick(c)
          case other                    => s"not a command: $other"
      check(
        "addresslessNic: an interface with an address is needed",
        sh(part(_.unless))._1 != 0
      )
      val ran = sh(part(_.run))
      val yaml = read("50-cloud-init.yaml")
      check(
        "addresslessNic: it strips the address, routes, policy and nameservers of that interface only",
        ran._1 == 0 && ran._2.contains(
          "enp2s0 is an address-less layer-2 port"
        ) &&
          !yaml.contains("192.168.9") && !yaml.contains("8.8.8.8") &&
          !yaml.contains("routing-policy") && yaml.contains("10.0.0.5/24") &&
          yaml.contains("set-name: enp2s0") && yaml.contains("mtu: 9000") &&
          yaml.contains("52:54:00:aa:bb:cc"),
        ran.toString + yaml
      )
      check(
        "addresslessNic: it turns DHCP and link-local off for it",
        yaml.contains("link-local: []") && yaml.contains("dhcp6: false"),
        yaml
      )
      check(
        "addresslessNic: it tells cloud-init to leave the network alone",
        read("cloud.cfg.d/99-off.cfg").contains("network: {config: disabled}"),
        read("cloud.cfg.d/99-off.cfg")
      )
      check(
        "addresslessNic: it applies netplan and clears the kernel's address, rule and table",
        read("log").contains("netplan apply") && read("log").contains(
          "flush enp2s0"
        ) && read("log").contains("rule deleted") && read("log").contains(
          "table 2 flushed"
        ) && read("addr").isEmpty && read("rules").isEmpty,
        read("log")
      )
      check(
        "addresslessNic: it then means unchanged",
        sh(part(_.unless))._1 == 0
      )
      val again = sh(part(_.run))
      check(
        "addresslessNic: running it again changes nothing",
        again._1 == 0 && again._2.contains("already has no address"),
        again.toString
      )
      Files.writeString(
        dir.resolve("addr"),
        "2: enp2s0    inet 192.168.9.7/24 scope global enp2s0\n"
      )
      check(
        "addresslessNic: an address in the kernel means it is needed",
        sh(part(_.unless))._1 != 0
      )
      sh(part(_.run))
      Files.writeString(
        netplanFile,
        yaml.replace(
          "    enp2s0:\n",
          "    enp2s0:\n      addresses:\n      - 192.168.9.5/24\n"
        )
      )
      check(
        "addresslessNic: an address in netplan means it is needed",
        sh(part(_.unless))._1 != 0
      )
      sh(part(_.run))
      Files.delete(cloudInit)
      check(
        "addresslessNic: cloud-init not told to leave the network means it is needed",
        sh(part(_.unless))._1 != 0
      )
      sh(part(_.run))
      Files.writeString(
        netplanFile,
        yaml.replace("dhcp4: false", "dhcp4: true")
      )
      check(
        "addresslessNic: DHCP turned on means it is needed",
        sh(part(_.unless))._1 != 0
      )
      check(
        "addresslessNic: an interface name with a space is refused",
        scala.util.Try(addresslessNic("x", "en p2")).isFailure
      )
      check(
        "addresslessNic: a relative netplan path is refused",
        scala.util.Try(addresslessNic("x", "enp2s0", "netplan.yaml")).isFailure
      )

  private def ovsChecks(): Unit =
    val dir = Files.createTempDirectory("ovs")
    val bin = dir.resolve("bin")
    Files.createDirectory(bin)
    val real = bin.resolve("ovs-vsctl")
    Files.writeString(real, fakeOvs)
    check(
      "ovs: the fake ovs-vsctl is executable",
      real.toFile.setExecutable(true)
    )
    Files.createSymbolicLink(bin.resolve("ip"), real)
    val state = dir.resolve("state.json")
    def sh(script: String, installed: Boolean = true): (Int, String) =
      val path = if installed then s"$bin:$$PATH" else "/nonexistent"
      runShell(s"PATH=$path\nFAKE_OVS=$state\nexport FAKE_OVS\n$script")
    def dump: String = sh("ovs-vsctl dump")._2
    def part(r: ApplyResource, pick: ApplyResource.Command => String): String =
      r match
        case c: ApplyResource.Command => pick(c)
        case other                    => s"not a command: $other"
    // bridge
    val bridge =
      ovsBridge("br-provider with enp2s0", "br-provider", List("enp2s0"))
    check(
      "ovsBridge: no bridge means it is needed",
      sh(part(bridge, _.unless))._1 != 0
    )
    val made = sh(part(bridge, _.run))
    check(
      "ovsBridge: it makes the bridge, its port and brings it up",
      made._1 == 0 && made._2.contains("br-provider has enp2s0") && dump
        .contains("\"ports\": [\"enp2s0\"]") && dump.contains("\"up\": true"),
      made.toString + dump
    )
    check(
      "ovsBridge: it then means unchanged",
      sh(part(bridge, _.unless))._1 == 0
    )
    sh("ovs-vsctl del-port br-provider enp2s0")
    check(
      "ovsBridge: a missing port means it is needed",
      sh(part(bridge, _.unless))._1 != 0
    )
    sh(part(bridge, _.run))
    check(
      "ovsBridge: running it puts the port back",
      sh(part(bridge, _.unless))._1 == 0
    )
    sh("ip link set br-provider down")
    check(
      "ovsBridge: a bridge whose link is down means it is needed",
      sh(part(bridge, _.unless))._1 != 0
    )
    sh(part(bridge, _.run))
    check(
      "ovsBridge: running it brings the link up",
      sh(part(bridge, _.unless))._1 == 0
    )
    check(
      "ovsBridge: a port whose name only starts the same does not count",
      sh(part(ovsBridge("x", "br-provider", List("enp2s")), _.unless))._1 != 0
    )
    val bare = ovsBridge("a bridge with no ports", "br-int")
    check(
      "ovsBridge: a bridge with no ports is made and says so",
      sh(part(bare, _.run))._2.contains("br-int has no ports") && sh(
        part(bare, _.unless)
      )._1 == 0
    )
    check(
      "ovsBridge: a name with a space is refused",
      scala.util.Try(ovsBridge("x", "br x")).isFailure
    )
    check(
      "ovsBridge: a port name that is too long is refused",
      scala.util.Try(ovsBridge("x", "br0", List("a" * 16))).isFailure
    )
    // manager
    val manager = ovsManager("loopback manager", "ptcp:6640:127.0.0.1")
    check(
      "ovsManager: no manager means it is needed",
      sh(part(manager, _.unless))._1 != 0
    )
    val set = sh(part(manager, _.run))
    check(
      "ovsManager: it sets the manager",
      set._1 == 0 && dump.contains("\"manager\": \"ptcp:6640:127.0.0.1\""),
      set.toString + dump
    )
    check(
      "ovsManager: it then means unchanged",
      sh(part(manager, _.unless))._1 == 0
    )
    check(
      "ovsManager: another manager means it is needed",
      sh(part(ovsManager("x", "ptcp:6640:127.0.0.2"), _.unless))._1 != 0
    )
    check(
      "ovsManager: a target with a quote is refused",
      scala.util.Try(ovsManager("x", "a'b")).isFailure
    )
    // port removal
    sh("ovs-vsctl add-port br-int o-hm0")
    val port = absentOvsPort("remove o-hm0", "br-int", "o-hm0")
    check(
      "absentOvsPort: it is wanted while the bridge has the port",
      sh(part(port, _.onlyIf))._1 == 0
    )
    check(
      "absentOvsPort: it is not wanted without Open vSwitch",
      sh(part(port, _.onlyIf), installed = false)._1 != 0
    )
    val unplugged = sh(part(port, _.run))
    check(
      "absentOvsPort: it removes the port and says so",
      unplugged._1 == 0 && unplugged._2.contains(
        "o-hm0 removed from br-int"
      ) && !dump.contains("o-hm0"),
      unplugged.toString + dump
    )
    check(
      "absentOvsPort: nothing to do afterwards",
      sh(part(port, _.onlyIf))._1 != 0
    )
    check(
      "absentOvsPort: nor when the bridge is gone",
      sh(part(absentOvsPort("x", "br-gone", "o-hm0"), _.onlyIf))._1 != 0
    )
    check(
      "absentOvsPort: removing again still succeeds",
      sh(part(port, _.run))._1 == 0
    )
    // bridge removal
    val gone =
      absentOvsBridge("delete the bridges", List("br-provider", "br-int"))
    check(
      "absentOvsBridge: it is wanted while either bridge exists",
      sh(part(gone, _.onlyIf))._1 == 0 && sh(
        part(absentOvsBridge("x", List("br-gone", "br-int")), _.onlyIf)
      )._1 == 0
    )
    check(
      "absentOvsBridge: it is not wanted without Open vSwitch",
      sh(part(gone, _.onlyIf), installed = false)._1 != 0
    )
    val removed = sh(part(gone, _.run))
    check(
      "absentOvsBridge: it removes both and says so",
      removed._1 == 0 && removed._2.contains(
        "br-provider br-int removed"
      ) && dump.contains("\"bridges\": {}"),
      removed.toString + dump
    )
    check(
      "absentOvsBridge: nothing to do afterwards",
      sh(part(gone, _.onlyIf))._1 != 0
    )
    check(
      "absentOvsBridge: removing bridges that are gone still succeeds",
      sh(part(gone, _.run))._1 == 0
    )
    check(
      "absentOvsBridge: no bridge is refused",
      scala.util.Try(absentOvsBridge("x", Nil)).isFailure
    )

  private def sqlChecks(): Unit =
    val dir = Files.createTempDirectory("sqldb")
    val bin = dir.resolve("bin")
    Files.createDirectory(bin)
    val log = dir.resolve("log")
    // A stand-in mariadb: it records its arguments and the password variable, and answers as the test says.
    val fake = bin.resolve("mariadb")
    Files.writeString(
      fake,
      s"""#!/bin/sh
         |echo "pw=$$MYSQL_PWD args=$$*" >> "$log"
         |case "$$*" in
         |  *information_schema*) [ -e "$dir/exists" ] && echo 1; [ -e "$dir/down" ] && exit 1; exit 0 ;;
         |  *"SELECT 1"*) [ -e "$dir/login" ] ;;
         |  *) exit 0 ;;
         |esac
         |""".stripMargin
    )
    check(
      "sql: the fake mariadb is executable",
      fake.toFile.setExecutable(true)
    )
    val pw = Secret("p'a\"s$s")
    val db = sqlDatabase(
      "db",
      List("alpha", "beta"),
      "owner",
      pw,
      "10.0.0.5",
      charset = "utf8mb4",
      collation = "utf8mb4_unicode_ci"
    )
    val drop = absentSqlDatabase("drop", List("alpha", "beta"), "owner")

    // The agent's typed call
    check(
      "sqlDatabase: a typed resource, not a command",
      db match
        case d: ApplyResource.SqlDatabase =>
          d.present && d.databases == List(
            "alpha",
            "beta"
          ) && d.via == "10.0.0.5"
        case _ => false
    )
    check(
      "sqlDatabase: read by a real login through the address",
      Apply
        .probe(db)
        .contains(
          Apply.Probe(
            "sql_login",
            "10.0.0.5",
            "",
            Map(
              "user" -> "owner",
              "password" -> pw.reveal,
              "databases" -> "alpha,beta"
            )
          )
        )
    )
    check(
      "absentSqlDatabase: read by asking the server as root",
      Apply
        .probe(drop)
        .contains(
          Apply.Probe("sql_exists", "alpha,beta", "", Map("user" -> "owner"))
        )
    )
    class SqlTarget(values: Map[String, Map[String, String]])
        extends TypedTarget(values):
      var databases: Vector[SqlChange] = Vector.empty
      override def database(
          label: String,
          changes: List[SqlChange],
          fallback: String,
          timeout: Int
      ): IO[Unit] = IO { databases ++= changes }
    def sqlFor(
        values: Map[String, Map[String, String]],
        r: ApplyResource
    ): (Vector[SqlChange], Ran) =
      val t = new SqlTarget(values)
      val ran = applyTo(t, List(r))
      (t.databases, ran)
    val (made, r1) = sqlFor(Map("10.0.0.5" -> Map("login" -> "no")), db)
    check(
      "sqlDatabase: no login means the agent makes the databases and the user",
      made == Vector(
        SqlChange.Ensure(
          List("alpha", "beta"),
          "utf8mb4",
          "utf8mb4_unicode_ci",
          "owner",
          pw.reveal
        )
      ) && !r1.report.failed,
      s"$made ${r1.lines}"
    )
    check(
      "sqlDatabase: a login on every database means unchanged",
      sqlFor(Map("10.0.0.5" -> Map("login" -> "yes")), db)._1.isEmpty
    )
    check(
      "absentSqlDatabase: something there means the agent drops it",
      sqlFor(Map("alpha,beta" -> Map("exists" -> "yes")), drop)._1 ==
        Vector(SqlChange.Drop(List("alpha", "beta"), "owner"))
    )
    check(
      "absentSqlDatabase: nothing there means nothing to do",
      sqlFor(Map("alpha,beta" -> Map("exists" -> "no")), drop)._1.isEmpty
    )
    check(
      "sqlDatabase: an agent without the call gets the statements as a script", {
        val ran = applyTo(
          new TypedTarget(Map("10.0.0.5" -> Map("login" -> "no"))),
          List(db)
        )
        ran.report.failed && ran.lines
          .mkString("\n")
          .contains(
            "a script ran: mariadb -N -e"
          )
      }
    )

    // The script for an agent without the call, run against the fake mariadb
    def sh(script: String): (Int, String) =
      runShell(s"PATH=$bin:$$PATH\n$script")
    def touch(n: String): Unit = {
      val _ = Files.writeString(dir.resolve(n), "")
    }
    def gone(n: String): Unit = { val _ = Files.deleteIfExists(dir.resolve(n)) }
    def observed(r: ApplyResource): String =
      sh(Apply.observeScript(List(0 -> r)))._2
    val ensure = Apply.sqlEnsureScript(
      db match
        case d: ApplyResource.SqlDatabase => d
        case _                            => sys.error("not sql")
    )
    check(
      "sqlDatabase script: each database is created with the character set",
      ensure.contains(
        "CREATE DATABASE IF NOT EXISTS alpha DEFAULT CHARACTER SET utf8mb4 DEFAULT COLLATE utf8mb4_unicode_ci; CREATE DATABASE IF NOT EXISTS beta"
      ),
      ensure
    )
    check(
      "sqlDatabase script: the user is created, set and granted on each database",
      ensure.contains("CREATE USER IF NOT EXISTS 'owner'@'%'") &&
        ensure.contains("ALTER USER 'owner'@'%'") &&
        ensure.contains("GRANT ALL PRIVILEGES ON alpha.* TO 'owner'@'%'") &&
        ensure.contains("GRANT ALL PRIVILEGES ON beta.* TO 'owner'@'%'") &&
        ensure.endsWith("FLUSH PRIVILEGES;\"")
    )
    Files.writeString(log, "")
    check("sqlDatabase script: it is accepted by sh", sh(ensure)._1 == 0)
    val ran = Files.readString(log)
    check(
      "sqlDatabase script: the password reaches the SQL with its quote escaped",
      ran.contains("IDENTIFIED BY 'p\\'a\"s$s'"),
      ran
    )
    gone("login")
    check(
      "sqlDatabase read by script: no login",
      observed(db).contains("login=no"),
      observed(db)
    )
    touch("login")
    check(
      "sqlDatabase read by script: a login on every database",
      observed(db).contains("login=yes")
    )
    val seen = Files.readString(log)
    check(
      "sqlDatabase read by script: it logs in as the user through the address, with the password",
      seen.contains(
        "pw=p'a\"s$s args=-N -h 10.0.0.5 -u owner alpha -e SELECT 1"
      ) && seen.contains("owner beta -e"),
      seen
    )
    check(
      "absentSqlDatabase script: both databases and the user are dropped",
      Apply.sqlDropScript(
        drop match
          case d: ApplyResource.SqlDatabase => d
          case _                            => sys.error("not sql")
      ) == "mariadb -N -e \"DROP DATABASE IF EXISTS alpha; DROP DATABASE IF EXISTS beta; DROP USER IF EXISTS 'owner'@'%'; FLUSH PRIVILEGES;\""
    )
    gone("exists")
    check(
      "absentSqlDatabase read by script: nothing there",
      observed(drop).contains("exists=no")
    )
    touch("exists")
    check(
      "absentSqlDatabase read by script: something there",
      observed(drop).contains("exists=yes")
    )
    gone("exists")
    touch("down")
    check(
      "absentSqlDatabase read by script: a server that cannot be queried is not 'nothing there'",
      !observed(drop).contains("exists=") && observed(drop).contains("error=")
    )

    // Names
    check(
      "sqlDatabase: a name with a quote is refused",
      scala.util.Try(sqlDatabase("x", List("a'b"), "u", pw, "h")).isFailure
    )
    check(
      "sqlDatabase: no databases is refused",
      scala.util.Try(sqlDatabase("x", Nil, "u", pw, "h")).isFailure
    )
    check(
      "sqlDatabase: a bad address is refused",
      scala.util.Try(sqlDatabase("x", List("a"), "u", pw, "a b")).isFailure
    )
    check(
      "absentSqlDatabase: no databases is refused",
      scala.util.Try(absentSqlDatabase("x", Nil, "u")).isFailure
    )

    // A user on its own (exporter, health check)
    val sqlu = sqlUser(
      "exp",
      "exporter",
      pw,
      List("localhost", "%"),
      List("PROCESS", "SELECT")
    )
    check(
      "sqlUser: read by the agent from the user's hosts and grants",
      Apply
        .probe(sqlu)
        .contains(
          Apply.Probe(
            "sql_user",
            "exporter",
            "",
            Map(
              "password" -> pw.reveal,
              "hosts" -> "localhost\n%",
              "privileges" -> "PROCESS\nSELECT"
            )
          )
        )
    )
    check(
      "sqlUser: a difference means the agent ensures the user",
      sqlFor(
        Map("exporter" -> Map("ok" -> "no", "why" -> "grants differ")),
        sqlu
      )._1 ==
        Vector(
          SqlChange.EnsureUser(
            "exporter",
            List("localhost", "%"),
            pw.reveal,
            List("PROCESS", "SELECT")
          )
        )
    )
    check(
      "sqlUser: nothing differs means unchanged",
      sqlFor(Map("exporter" -> Map("ok" -> "yes")), sqlu)._1.isEmpty
    )
    check(
      "sqlUser: an agent without the call gets the statements as a script",
      Apply
        .sqlUserScript(sqlu match
          case d: ApplyResource.SqlDatabase => d
          case _                            => sys.error("not sql"))
        .contains("GRANT PROCESS, SELECT ON *.* TO 'exporter'@'%'")
    )
    check(
      "sqlUser: read by script says ok=yes or ok=no",
      observed(sqlu).contains("ok=")
    )
    check(
      "sqlUser: a bad privilege, host or no host is refused",
      List(
        scala.util.Try(sqlUser("x", "u", pw, List("h"), List("ALL"))),
        scala.util.Try(sqlUser("x", "u", pw, List("h'"), List("USAGE"))),
        scala.util.Try(sqlUser("x", "u", pw, Nil, List("USAGE")))
      ).forall(_.isFailure)
    )

  private def absentContainerUnitsChecks(): Unit =
    val rs = absentContainerUnits(List("orphera-a" -> "a", "orphera-b" -> "b"))
    check(
      "absentContainerUnits: three resources a unit and a reload",
      rs.size == 7,
      rs.map(_.id).toString
    )
    check(
      "absentContainerUnits: the description is valid",
      ApplyPlan("gone", rs).isRight,
      ApplyPlan("gone", rs).toString
    )
    check(
      "absentContainerUnits: the units are stopped and disabled",
      rs.contains(service("orphera-a", Some(false), Some(false))) &&
        rs.contains(service("orphera-b", Some(false), Some(false)))
    )
    check(
      "absentContainerUnits: the unit files go",
      rs.exists(_.id == "file[/etc/systemd/system/orphera-a.service]") &&
        rs.exists(_.id == "file[/etc/systemd/system/orphera-b.service]")
    )
    val removal = rs.collectFirst {
      case c: ApplyResource.ContainerAbsent
          if c.label == "remove the a container" =>
        c
    }
    check(
      "absentContainerUnits: a container is removed by the agent, by its name",
      removal.exists(_.container == "a") &&
        removal
          .flatMap(c => Apply.probe(c))
          .contains(Apply.Probe("container", "a")),
      removal.toString
    )
    check(
      "absentContainerUnits: systemd reloads once, when notified",
      rs.collect { case c: ApplyResource.SystemdReload => c }.size == 1
    )
    val mixed = absentContainerUnits(
      List("orphera-a" -> "a", "orphera-nocontainer" -> ""),
      List("boot")
    )
    check(
      "absentContainerUnits: a unit without a container removes no container",
      !mixed.exists(_.id.contains("remove the  container")) &&
        mixed.count {
          case c: ApplyResource.ContainerAbsent =>
            c.label.startsWith("remove the")
          case _ => false
        } == 2 &&
        mixed.exists(
          _.id == "file[/etc/systemd/system/orphera-nocontainer.service]"
        ),
      mixed.map(_.id).toString
    )
    check(
      "absentContainerUnits: a container with no unit is removed when podman has it",
      mixed.exists {
        case c: ApplyResource.ContainerAbsent =>
          c.label == "remove the boot container" && c.container == "boot"
        case _ => false
      },
      mixed.toString
    )
    val onlyContainers = absentContainerUnits(Nil, List("boot"))
    check(
      "absentContainerUnits: containers alone need no reload, and are valid",
      onlyContainers.size == 1 &&
        !onlyContainers.exists(_.isInstanceOf[ApplyResource.SystemdReload]) &&
        ApplyPlan("gone", onlyContainers).isRight,
      onlyContainers.toString
    )
    check(
      "absentContainerUnits: a description with extra containers is valid",
      ApplyPlan("gone", mixed).isRight,
      ApplyPlan("gone", mixed).toString
    )
    check(
      "absentContainerUnits: containers alone are allowed",
      scala.util.Try(absentContainerUnits(Nil, List("x"))).isSuccess
    )
    check(
      "absentContainerUnits: no units is refused",
      scala.util.Try(absentContainerUnits(Nil)).isFailure
    )
    check(
      "absentContainerUnits: a space in a name is refused",
      scala.util.Try(absentContainerUnits(List("a b" -> "c"))).isFailure
    )
    check(
      "absentContainerUnits: a container name that starts with a hyphen is refused",
      scala.util.Try(absentContainerUnits(List("a" -> "-f"))).isFailure
    )

    // The agent's typed call
    class ContainerTarget(values: Map[String, Map[String, String]])
        extends TypedTarget(values):
      var changes: Vector[ContainerChange] = Vector.empty
      override def containers(
          label: String,
          cs: List[ContainerChange],
          fallback: String,
          timeout: Int
      ): IO[Unit] = IO { changes ++= cs }
    def containersFor(
        values: Map[String, Map[String, String]],
        r: ApplyResource
    ): Vector[ContainerChange] =
      val t = new ContainerTarget(values)
      applyTo(t, List(r))
      t.changes
    val c1 = ApplyResource.ContainerAbsent("remove the a container", "a")
    check(
      "container: there means the agent removes it",
      containersFor(Map("a" -> Map("exists" -> "yes")), c1) ==
        Vector(ContainerChange.RemoveContainer("a"))
    )
    check(
      "container: not there means nothing to do",
      containersFor(Map("a" -> Map("exists" -> "no")), c1).isEmpty
    )
    val imgs = pullImages("images", List("i1:1", "i2:2"), hint = "the manifest")
    check(
      "pullImages: read by the agent, and only the missing one is pulled",
      Apply
        .probe(imgs)
        .contains(Apply.Probe("container_images", "i1:1,i2:2")) &&
        containersFor(
          Map("i1:1,i2:2" -> Map("missing" -> "i2:2", "present" -> "i1:1")),
          imgs
        ) == Vector(ContainerChange.Pull("i2:2", "the manifest"))
    )
    check(
      "pullImages: all present means nothing to do",
      containersFor(
        Map("i1:1,i2:2" -> Map("missing" -> "", "present" -> "i1:1,i2:2")),
        imgs
      ).isEmpty
    )
    val gone = absentContainerImage("remove the x image", "localhost/x:1")
    check(
      "absentContainerImage: there means the agent removes it",
      containersFor(
        Map(
          "localhost/x:1" -> Map("missing" -> "", "present" -> "localhost/x:1")
        ),
        gone
      ) == Vector(ContainerChange.RemoveImage("localhost/x:1")) &&
        containersFor(
          Map(
            "localhost/x:1" -> Map(
              "missing" -> "localhost/x:1",
              "present" -> ""
            )
          ),
          gone
        ).isEmpty
    )
    val reload = ApplyResource.SystemdReload("reload")
    val unitFile = absentFile("/etc/systemd/system/u.service").notifies(reload)
    def reloaded(kind: Map[String, String]): Vector[SoftwareChange] =
      val t = new TypedTarget(Map("/etc/systemd/system/u.service" -> kind))
      applyTo(t, List(unitFile, reload))
      t.software
    check(
      "systemdReload: runs through the agent only when something notified it",
      reloaded(
        Map(
          "type" -> "file",
          "mode" -> "644",
          "owner" -> "root",
          "group" -> "root",
          "sha256" -> "x"
        )
      ) == Vector(SoftwareChange.ReloadUnits) &&
        reloaded(Map("type" -> "absent")).isEmpty
    )
    check(
      "systemdReload: nothing notifying it is an error in the description",
      ApplyPlan("x", List(reload)).isLeft
    )

  private def absentContainerImageChecks(): Unit =
    val r = absentContainerImage("remove the x image", "localhost/x:1")
    check(
      "absentContainerImage: one image, to be removed",
      r == ApplyResource.ContainerImages(
        "remove the x image",
        List("localhost/x:1"),
        "",
        present = false,
        timeout = 120
      ),
      r.toString
    )
    check(
      "absentContainerImage: the description is valid",
      ApplyPlan("gone", List(r)).isRight
    )
    val dir = Files.createTempDirectory("rmi")
    val bin = dir.resolve("bin")
    Files.createDirectory(bin)
    val images = dir.resolve("images")
    Files.writeString(images, "localhost/x:1\n")
    val fake = bin.resolve("podman")
    Files.writeString(
      fake,
      s"""#!/bin/sh
         |case "$$1 $$2" in
         |  "image exists") grep -qx "$$3" "${images}" ;;
         |  "rmi -f") grep -vx "$$3" "${images}" > "${images}.new"; mv "${images}.new" "${images}" ;;
         |esac
         |""".stripMargin
    )
    fake.toFile.setExecutable(true)
    val path = s"PATH=${bin}:$$PATH"
    def seen: String =
      runShell(s"$path; ${Apply.observeScript(List(0 -> r))}")._2
    check(
      "absentContainerImage read by script: the image is there",
      seen.contains("present=localhost/x:1"),
      seen
    )
    val ran = applyTo(
      new TypedTarget(
        Map(
          "localhost/x:1" -> Map("missing" -> "", "present" -> "localhost/x:1")
        )
      ),
      List(r)
    )
    check(
      "absentContainerImage: an agent without the call gets podman rmi as a script",
      ran.report.failed && ran.lines
        .mkString("\n")
        .contains("a script ran: podman rmi -f 'localhost/x:1'"),
      ran.lines.toString
    )
    runShell(s"$path; podman rmi -f 'localhost/x:1'")
    check(
      "absentContainerImage: the image is gone afterwards",
      seen.contains("present=") && !seen.contains("present=localhost") &&
        !Files.readString(images).contains("localhost/x:1")
    )
    check(
      "absentContainerImage: a space in the reference is refused",
      scala.util.Try(absentContainerImage("x", "a b")).isFailure
    )

  private def warmImageCacheChecks(): Unit =
    val dir = Files.createTempDirectory("warmcache")
    val bin = dir.resolve("bin")
    Files.createDirectory(bin)
    val cached = dir.resolve("cached")
    val log = dir.resolve("log")
    Files.writeString(cached, "")
    // A stand-in registry catalog (curl) and podman: pulling adds the repository to the catalog, as the registry would.
    val curl = bin.resolve("curl")
    Files.writeString(
      curl,
      s"""#!/bin/sh
         |printf '{"repositories":['
         |sed 's/.*/"&"/' "${cached}" | paste -sd, -
         |printf ']}'
         |""".stripMargin
    )
    val podman = bin.resolve("podman")
    Files.writeString(
      podman,
      s"""#!/bin/sh
         |echo "$$*" >> "${log}"
         |case "$$1" in
         |  pull) ref=$${3#*/}; echo "$${ref%:*}" >> "${cached}" ;;
         |esac
         |""".stripMargin
    )
    curl.toFile.setExecutable(true)
    podman.toFile.setExecutable(true)
    def sh(script: String): (Int, String) =
      runShell(s"PATH=$bin:$$PATH\n$script")
    val r = warmImageCache(
      "warm",
      5000,
      List("openstack.kolla/one", "openstack.kolla/two"),
      "t1"
    )
    val c = r match
      case c: ApplyResource.Command => Some(c)
      case _                        => None
    val unless = c.map(_.unless).getOrElse("false")
    val run = c.map(_.run).getOrElse("false")
    check(
      "warmImageCache: the description is valid",
      ApplyPlan("w", List(r)).isRight
    )
    check("warmImageCache: a cold cache is not warm", sh(unless)._1 != 0)
    val first = sh(run)
    check("warmImageCache: the run succeeds", first._1 == 0, first.toString)
    val calls = Files.readAllLines(log).toArray.toList.map(_.toString)
    check(
      "warmImageCache: each repository is pulled through the local port, then removed",
      calls == List(
        "pull --tls-verify=false localhost:5000/openstack.kolla/one:t1",
        "rmi -f localhost:5000/openstack.kolla/one:t1",
        "pull --tls-verify=false localhost:5000/openstack.kolla/two:t1",
        "rmi -f localhost:5000/openstack.kolla/two:t1"
      ),
      calls.toString
    )
    check("warmImageCache: a warm cache is not run again", sh(unless)._1 == 0)
    check(
      "warmImageCache: no repositories is refused",
      scala.util.Try(warmImageCache("x", 5000, Nil, "t")).isFailure
    )
    check(
      "warmImageCache: a space in a repository is refused",
      scala.util.Try(warmImageCache("x", 5000, List("a b"), "t")).isFailure
    )
    check(
      "warmImageCache: a quote in the tag is refused",
      scala.util.Try(warmImageCache("x", 5000, List("a"), "t'")).isFailure
    )

  private def cmd(r: ApplyResource): ApplyResource.Command = r match
    case c: ApplyResource.Command => c
    case other => throw new IllegalArgumentException(s"not a command: $other")

  private def pythonVenvChecks(): Unit =
    val dir = Files.createTempDirectory("pyvenv")
    val bin = dir.resolve("bin")
    Files.createDirectory(bin)
    val log = dir.resolve("log")
    val venv = dir.resolve("env")
    // A stand-in python3: `-m venv DIR` makes DIR/bin/pip, which logs its arguments and makes DIR/bin/mytool.
    val py = bin.resolve("python3")
    Files.writeString(
      py,
      s"""#!/bin/sh
         |[ "$$1" = -m ] && [ "$$2" = venv ] || exit 2
         |echo "venv $$3" >> "${log}"
         |mkdir -p "$$3/bin"
         |cat > "$$3/bin/pip" <<'PIP'
         |#!/bin/sh
         |echo "pip $$*" >> "${log}"
         |D=$$(dirname "$$0")
         |printf '#!/bin/sh\necho "mytool 1.0 $$*"\n' > "$$D/mytool"
         |chmod +x "$$D/mytool"
         |PIP
         |chmod +x "$$3/bin/pip"
         |""".stripMargin
    )
    py.toFile.setExecutable(true)
    def sh(script: String): (Int, String) =
      runShell(s"PATH=$bin:$$PATH\n$script")
    val r = pythonVenv(
      "venv",
      venv.toString,
      List("kolla>=20,<21", "podman"),
      binary = "mytool",
      upgrade = List("pip", "setuptools"),
      indexUrl = "http://localhost:3141/root/pypi/+simple/",
      verify = List("mytool", "--version")
    )
    val c = cmd(r)
    check(
      "pythonVenv: guarded by the binary in the environment",
      c.creates == s"$venv/bin/mytool",
      c.toString
    )
    check(
      "pythonVenv: the description is valid",
      ApplyPlan("v", List(r)).isRight
    )
    val ran = sh(c.run)
    check("pythonVenv: the run succeeds", ran._1 == 0, ran.toString)
    val lines = Files.readAllLines(log).toArray.toList.map(_.toString)
    check(
      "pythonVenv: the environment is made, pip upgraded, the packages installed from the index",
      lines == List(
        s"venv $venv",
        "pip install --quiet --upgrade pip setuptools",
        "pip install --quiet --index-url http://localhost:3141/root/pypi/+simple/ --trusted-host localhost kolla>=20,<21 podman"
      ),
      lines.toString
    )
    check(
      "pythonVenv: the verify command ran from the environment",
      ran._2.contains("mytool 1.0 --version"),
      ran.toString
    )
    check(
      "pythonVenv: with the binary there it is unchanged",
      Files.exists(venv.resolve("bin/mytool"))
    )
    check(
      "pythonVenv: no packages is refused",
      scala.util
        .Try(pythonVenv("x", "/opt/x", Nil, binary = "b"))
        .isFailure
    )
    check(
      "pythonVenv: a package with a quote is refused",
      scala.util
        .Try(pythonVenv("x", "/opt/x", List("a'b"), binary = "b"))
        .isFailure
    )
    check(
      "pythonVenv: a relative path is refused",
      scala.util
        .Try(pythonVenv("x", "opt/x", List("a"), binary = "b"))
        .isFailure
    )

  private def gitCheckoutChecks(): Unit =
    val dir = Files.createTempDirectory("gitco")
    val bin = dir.resolve("bin")
    Files.createDirectory(bin)
    val log = dir.resolve("log")
    val git = bin.resolve("git")
    // A stand-in git: `clone ... URL DIR` logs its arguments and makes DIR/.git.
    Files.writeString(
      git,
      s"""#!/bin/sh
         |echo "$$*" >> "${log}"
         |for last; do :; done
         |mkdir -p "$$last/.git"
         |""".stripMargin
    )
    git.toFile.setExecutable(true)
    val target = dir.resolve("src")
    val r = gitCheckout(
      "clone",
      "https://example.org/x/y",
      target.toString,
      "stable/2025.1"
    )
    val c = cmd(r)
    check(
      "gitCheckout: guarded by the .git directory",
      c.creates == s"$target/.git",
      c.toString
    )
    val ran = runShell(s"PATH=$bin:$$PATH\n${c.run}")
    check("gitCheckout: the run succeeds", ran._1 == 0, ran.toString)
    check(
      "gitCheckout: a shallow clone of the one branch",
      Files.readAllLines(log).toArray.toList.map(_.toString) == List(
        s"clone -q --depth 1 -b stable/2025.1 https://example.org/x/y $target"
      )
    )
    check(
      "gitCheckout: a branch with a space is refused",
      scala.util
        .Try(gitCheckout("x", "https://e.org/x", "/opt/x", "a b"))
        .isFailure
    )
    check(
      "gitCheckout: a URL with a quote is refused",
      scala.util
        .Try(gitCheckout("x", "https://e.org/'x", "/opt/x", "main"))
        .isFailure
    )

  private def requirePathsChecks(): Unit =
    val dir = Files.createTempDirectory("reqpaths")
    val a = dir.resolve("a.crt")
    val b = dir.resolve("b.key")
    val d = dir.resolve("elements")
    val files = requirePaths(
      "the files are there",
      List(a.toString, b.toString),
      hint = "run the playbook"
    )
    val fc = cmd(files)
    check(
      "requirePaths: missing files are not an answer",
      runShell(fc.unless)._1 != 0
    )
    Files.writeString(a, "x")
    val partly = runShell(fc.run)
    check(
      "requirePaths: fails naming only the file that is missing, with the hint",
      partly._1 == 1 && partly._2 == s"the files are there: the file $b is missing - run the playbook",
      partly.toString
    )
    Files.writeString(b, "x")
    check(
      "requirePaths: all there is an answer",
      runShell(fc.unless)._1 == 0 && runShell(fc.run)._1 == 0
    )
    val dirs = cmd(
      requirePaths("elements", List(d.toString), directories = true)
    )
    check(
      "requirePaths: a missing directory is not an answer",
      runShell(dirs.unless)._1 != 0
    )
    Files.createDirectory(d)
    check(
      "requirePaths: the directory is an answer",
      runShell(dirs.unless)._1 == 0
    )
    check(
      "requirePaths: a file is not a directory",
      runShell(
        cmd(requirePaths("f", List(a.toString), directories = true)).unless
      )._1 != 0
    )
    check(
      "requirePaths: no paths is refused",
      scala.util.Try(requirePaths("x", Nil)).isFailure
    )

  private def certificateChainChecks(): Unit =
    val dir = Files.createTempDirectory("chain")
    def sh(script: String): (Int, String) = runShell(s"cd $dir\n$script")
    val made = sh(
      """openssl req -x509 -newkey rsa:2048 -nodes -keyout ca.key -out ca.crt -subj /CN=testca -days 30 >/dev/null 2>&1
        |openssl req -newkey rsa:2048 -nodes -keyout server.key -out server.csr -subj /CN=host >/dev/null 2>&1
        |openssl x509 -req -in server.csr -CA ca.crt -CAkey ca.key -CAcreateserial -out server.crt -days 30 >/dev/null 2>&1
        |openssl req -newkey rsa:2048 -nodes -keyout other.key -out other.csr -subj /CN=other >/dev/null 2>&1""".stripMargin
    )
    check(
      "certificateChain: the test certificates are made",
      made._1 == 0,
      made.toString
    )
    def p(f: String): String = dir.resolve(f).toString
    val r = certificateChain(
      "chain",
      p("server.crt"),
      p("ca.crt"),
      p("chain.crt"),
      key = p("server.key"),
      caCopy = p("ca-copy.crt"),
      chainMode = "0640"
    )
    val c = cmd(r)
    check(
      "certificateChain: the description is valid",
      ApplyPlan("c", List(r)).isRight
    )
    check(
      "certificateChain: with no chain it is not current",
      sh(c.unless)._1 != 0
    )
    val ran = sh(c.run)
    check("certificateChain: the run succeeds", ran._1 == 0, ran.toString)
    check(
      "certificateChain: the chain is the certificate then the CA",
      Files.readString(dir.resolve("chain.crt")) ==
        Files.readString(dir.resolve("server.crt")) + Files.readString(
          dir.resolve("ca.crt")
        )
    )
    check(
      "certificateChain: the CA is copied",
      Files.readString(dir.resolve("ca-copy.crt")) == Files.readString(
        dir.resolve("ca.crt")
      )
    )
    val mode = sh(s"stat -c %a ${p("chain.crt")}")
    check(
      "certificateChain: the chain has the mode asked for",
      mode._2 == "640",
      mode.toString
    )
    check(
      "certificateChain: a second look finds it current",
      sh(c.unless)._1 == 0
    )
    Files.writeString(dir.resolve("chain.crt"), "stale")
    check(
      "certificateChain: a stale chain is not current",
      sh(c.unless)._1 != 0
    )
    sh(c.run)
    check("certificateChain: and is written again", sh(c.unless)._1 == 0)
    val wrongKey = cmd(
      certificateChain(
        "chain",
        p("server.crt"),
        p("ca.crt"),
        p("chain2.crt"),
        key = p("other.key")
      )
    )
    check(
      "certificateChain: a key that is not the certificate's is not current",
      sh(wrongKey.unless)._1 != 0
    )
    val bad = sh(wrongKey.run)
    check(
      "certificateChain: a key that is not the certificate's fails the step and writes nothing",
      bad._1 == 1 && bad._2.contains("is not for the key") && !Files.exists(
        dir.resolve("chain2.crt")
      ),
      bad.toString
    )
    val wrongCa = cmd(
      certificateChain(
        "chain",
        p("server.crt"),
        p("other.csr"),
        p("chain3.crt")
      )
    )
    check(
      "certificateChain: a certificate that does not verify against the CA fails and writes nothing",
      sh(wrongCa.run)._1 != 0 && !Files.exists(dir.resolve("chain3.crt"))
    )
    check(
      "certificateChain: a mode that is not a mode is refused",
      scala.util
        .Try(certificateChain("x", "/a", "/b", "/c", chainMode = "rw"))
        .isFailure
    )

  private def x509Checks(): Unit =
    val dir = Files.createTempDirectory("x509")
    def p(f: String): String = dir.resolve(f).toString
    def sh(script: String): (Int, String) = runShell(script)
    val ca = x509Ca("ca", dir.toString, "Test CA", days = 30, keyBits = 2048)
    val cac = cmd(ca)
    check("x509Ca: the description is valid", ApplyPlan("c", List(ca)).isRight)
    check("x509Ca: with no CA it is not current", sh(cac.unless)._1 != 0)
    val made = sh(cac.run)
    check("x509Ca: the run succeeds", made._1 == 0, made.toString)
    check("x509Ca: both files are there", sh(cac.unless)._1 == 0)
    check(
      "x509Ca: the key is private to its owner",
      sh(s"stat -c %a ${p("ca.key")}")._2 == "600"
    )
    check(
      "x509Ca: the certificate is a CA named as asked",
      sh(s"openssl x509 -in ${p("ca.crt")} -noout -subject")._2
        .contains("Test CA")
    )
    Files.delete(dir.resolve("ca.crt"))
    val half = sh(cac.run)
    val keyBefore = Files.readString(dir.resolve("ca.key"))
    check(
      "x509Ca: half a CA fails the step and touches nothing",
      half._1 == 1 && half._2.contains("only one of ca.key and ca.crt") &&
        Files.readString(dir.resolve("ca.key")) == keyBefore &&
        !Files.exists(dir.resolve("ca.crt")),
      half.toString
    )
    Files.delete(dir.resolve("ca.key"))
    sh(cac.run)
    check("x509Ca: made again from nothing", sh(cac.unless)._1 == 0)

    def cert(
        names: List[String] = List("host.example.org", "host"),
        ips: List[String] = List("10.1.2.3"),
        renew: Int = 30
    ): ApplyResource.Command =
      cmd(
        x509Certificate(
          "cert",
          p("server.key"),
          p("server.crt"),
          p("ca.crt"),
          p("ca.key"),
          commonName = "host.example.org",
          dnsNames = names,
          ipAddresses = ips,
          days = 60,
          renewDays = renew
        )
      )
    val cc = cert()
    check(
      "x509Certificate: the description is valid",
      ApplyPlan("c", List(cc)).isRight
    )
    check(
      "x509Certificate: with no certificate it is not current",
      sh(cc.unless)._1 != 0
    )
    val issued = sh(cc.run)
    check("x509Certificate: the run succeeds", issued._1 == 0, issued.toString)
    check("x509Certificate: and then it is current", sh(cc.unless)._1 == 0)
    check(
      "x509Certificate: the key is private to its owner",
      sh(s"stat -c %a ${p("server.key")}")._2 == "600"
    )
    check(
      "x509Certificate: the certificate verifies against the CA",
      sh(s"openssl verify -CAfile ${p("ca.crt")} ${p("server.crt")}")._1 == 0
    )
    val text = sh(s"openssl x509 -in ${p("server.crt")} -noout -text")._2
    check(
      "x509Certificate: it names the host, the short name and the address",
      text.contains("DNS:host.example.org") && text.contains("DNS:host") &&
        text.contains("IP Address:10.1.2.3") && text.contains("CA:FALSE")
    )
    check(
      "x509Certificate: no work files are left",
      !Files.exists(dir.resolve("server.crt.work"))
    )
    val before = Files.readString(dir.resolve("server.crt"))
    sh(cc.run)
    check(
      "x509Certificate: a name added is not current, and the certificate is made again",
      sh(
        cert(names = List("host.example.org", "host", "other")).unless
      )._1 != 0 &&
        sh(cert(ips = List("10.1.2.30")).unless)._1 != 0
    )
    check(
      "x509Certificate: a name that is only the start of another is not covered",
      sh(cert(names = List("host.example")).unless)._1 != 0
    )
    val longLived = cmd(
      x509Certificate(
        "cert",
        p("server.key"),
        p("server.crt"),
        p("ca.crt"),
        p("ca.key"),
        commonName = "host.example.org",
        dnsNames = List("host.example.org", "host"),
        ipAddresses = List("10.1.2.3"),
        days = 1000,
        renewDays = 900
      )
    )
    check(
      "x509Certificate: a certificate with less than renewDays left is not current",
      sh(cert(renew = 59).unless)._1 == 0 && sh(longLived.unless)._1 != 0
    )
    check(
      "x509Certificate: renewDays not below days is refused",
      scala.util.Try(cert(renew = 61)).isFailure
    )
    val moved = sh(
      s"openssl req -newkey rsa:2048 -nodes -keyout ${p("server.key")} -out ${p("x.csr")} -subj /CN=x >/dev/null 2>&1"
    )
    check(
      "x509Certificate: a key that is not the certificate's is not current",
      moved._1 == 0 && sh(cc.unless)._1 != 0
    )
    val again = sh(cc.run)
    check(
      "x509Certificate: and a new key and certificate put it right",
      again._1 == 0 && sh(cc.unless)._1 == 0 &&
        Files.readString(dir.resolve("server.crt")) != before
    )
    Files.delete(dir.resolve("ca.key"))
    val noCa = sh(cc.run)
    check(
      "x509Certificate: without the CA key it fails and says so",
      noCa._1 == 1 && noCa._2.contains("is missing"),
      noCa.toString
    )
    check(
      "x509Certificate: no names is refused",
      scala.util
        .Try(
          x509Certificate("x", "/a", "/b", "/c", "/d", commonName = "h")
        )
        .isFailure
    )
    check(
      "x509Certificate: a name with a quote is refused",
      scala.util
        .Try(
          x509Certificate(
            "x",
            "/a",
            "/b",
            "/c",
            "/d",
            "h",
            dnsNames = List("a'b")
          )
        )
        .isFailure
    )
    check(
      "x509Ca: a common name with a quote is refused",
      scala.util.Try(x509Ca("x", "/a", "it's")).isFailure
    )

  private def x509SignChecks(): Unit =
    val dir = Files.createTempDirectory("x509sign")
    def p(f: String): String = dir.resolve(f).toString
    def sh(script: String): (Int, String) = runShell(script)
    sh(
      s"""openssl req -x509 -newkey rsa:2048 -nodes -keyout ${p(
          "ca.key"
        )} -out ${p("ca.crt")} -subj /CN=testca -days 30 >/dev/null 2>&1"""
    )
    val req = cmd(
      x509Request(
        "request",
        p("server.key"),
        p("server.csr"),
        "host.example.org",
        keyMode = "0640"
      )
    )
    check(
      "x509Request: the description is valid",
      ApplyPlan("r", List(req)).isRight
    )
    check(
      "x509Request: with nothing there it is not current",
      sh(req.unless)._1 != 0
    )
    val made = sh(req.run)
    check("x509Request: the run succeeds", made._1 == 0, made.toString)
    check("x509Request: and then it is current", sh(req.unless)._1 == 0)
    check(
      "x509Request: the key and request have the modes asked for",
      sh(s"stat -c %a ${p("server.key")} ${p("server.csr")}")._2 == "640\n644"
    )
    check(
      "x509Request: the request is for the host",
      sh(s"openssl req -in ${p("server.csr")} -noout -subject")._2
        .contains("host.example.org")
    )
    val keyBefore = Files.readString(dir.resolve("server.key"))
    Files.delete(dir.resolve("server.csr"))
    check("x509Request: a lost request is not current", sh(req.unless)._1 != 0)
    sh(req.run)
    check(
      "x509Request: it is made again from the key that was kept",
      sh(req.unless)._1 == 0 && Files.readString(
        dir.resolve("server.key")
      ) == keyBefore
    )
    sh(s"openssl genrsa -out ${p("server.key")} 2048 >/dev/null 2>&1")
    check(
      "x509Request: a key that is not the request's is not current",
      sh(req.unless)._1 != 0
    )
    sh(req.run)
    check(
      "x509Request: and the request is made for the new key",
      sh(req.unless)._1 == 0
    )
    check(
      "x509Request: key bits that are not allowed are refused",
      scala.util
        .Try(x509Request("x", "/a", "/b", "h", keyBits = 1024))
        .isFailure
    )

    def sign(
        names: List[String] = List("host.example.org", "host"),
        ips: List[String] = List("10.1.2.3"),
        renew: Int = 30,
        days: Int = 60
    ): ApplyResource.Command =
      cmd(
        x509Sign(
          "sign",
          p("server.csr"),
          p("server.crt"),
          p("ca.crt"),
          p("ca.key"),
          dnsNames = names,
          ipAddresses = ips,
          days = days,
          renewDays = renew,
          caCopy = p("issued-ca.crt")
        )
      )
    // clientAuth: the certificate is good for TLS clients too, and one signed for servers only is signed again.
    def signBoth(clientAuth: Boolean): ApplyResource.Command =
      cmd(
        x509Sign(
          "sign both",
          p("server.csr"),
          p("both.crt"),
          p("ca.crt"),
          p("ca.key"),
          dnsNames = List("host.example.org"),
          clientAuth = clientAuth
        )
      )
    def usages: String =
      sh(s"openssl x509 -in ${p("both.crt")} -noout -text")._2
    val serversOnly = signBoth(false)
    sh(serversOnly.run)
    check(
      "x509Sign: without clientAuth the certificate is for servers only",
      usages.contains("TLS Web Server Authentication") &&
        !usages.contains("TLS Web Client Authentication")
    )
    val bothWays = signBoth(true)
    check(
      "x509Sign: a servers-only certificate is not current when clientAuth is asked",
      sh(serversOnly.unless)._1 == 0 && sh(bothWays.unless)._1 != 0
    )
    val resigned = sh(bothWays.run)
    check(
      "x509Sign: clientAuth: the run succeeds",
      resigned._1 == 0,
      resigned.toString
    )
    check(
      "x509Sign: clientAuth: the certificate is good for servers and clients",
      usages.contains("TLS Web Server Authentication") &&
        usages.contains("TLS Web Client Authentication") &&
        sh(s"openssl verify -CAfile ${p("ca.crt")} ${p("both.crt")}")._1 == 0
    )
    check(
      "x509Sign: clientAuth: and then it is current",
      sh(bothWays.unless)._1 == 0
    )
    check(
      "x509Sign: a sub-CA with clientAuth is refused",
      scala.util
        .Try(
          x509Sign("x", "/a", "/b", "/c", "/d", subCa = true, clientAuth = true)
        )
        .isFailure
    )

    val sc = sign()
    check(
      "x509Sign: the description is valid",
      ApplyPlan("s", List(sc)).isRight
    )
    check(
      "x509Sign: with no certificate it is not current",
      sh(sc.unless)._1 != 0
    )
    val signed = sh(sc.run)
    check("x509Sign: the run succeeds", signed._1 == 0, signed.toString)
    check("x509Sign: and then it is current", sh(sc.unless)._1 == 0)
    check(
      "x509Sign: the certificate verifies against the CA and names the host",
      sh(s"openssl verify -CAfile ${p("ca.crt")} ${p("server.crt")}")._1 == 0 &&
        sh(s"openssl x509 -in ${p("server.crt")} -noout -text")._2
          .contains("IP Address:10.1.2.3")
    )
    check(
      "x509Sign: the CA certificate is copied beside it",
      Files.readString(dir.resolve("issued-ca.crt")) == Files.readString(
        dir.resolve("ca.crt")
      )
    )
    check(
      "x509Sign: no work files are left",
      !Files.exists(dir.resolve("server.crt.work"))
    )
    check(
      "x509Sign: a name added is not current",
      sh(sign(names = List("host.example.org", "host", "other")).unless)._1 != 0
    )
    check(
      "x509Sign: a certificate with less than renewDays left is not current",
      sh(sign(renew = 59).unless)._1 == 0 &&
        sh(sign(days = 1000, renew = 900).unless)._1 != 0
    )
    val before = Files.readString(dir.resolve("server.crt"))
    sh(
      s"openssl genrsa -out ${p("server.key")} 2048 >/dev/null 2>&1; openssl req -new -key ${p("server.key")} -out ${p("server.csr")} -subj /CN=host.example.org"
    )
    check(
      "x509Sign: a request for another key is not current, and is signed again",
      sh(sc.unless)._1 != 0 && sh(sc.run)._1 == 0 && sh(sc.unless)._1 == 0 &&
        Files.readString(dir.resolve("server.crt")) != before
    )
    Files.writeString(dir.resolve("server.csr"), "not a request")
    val bad = sh(sc.run)
    check(
      "x509Sign: a request that does not verify fails the step",
      bad._1 != 0
    )
    Files.delete(dir.resolve("ca.key"))
    val noKey = sh(sc.run)
    check(
      "x509Sign: without the CA key it fails and says so",
      noKey._1 == 1 && noKey._2.contains("is missing"),
      noKey.toString
    )

    // A sub-CA
    sh(s"""openssl req -x509 -newkey rsa:2048 -nodes -keyout ${p(
           "ca.key"
         )} -out ${p("ca.crt")} -subj /CN=testca -days 30 >/dev/null 2>&1
         |openssl genrsa -out ${p("sub.key")} 2048 >/dev/null 2>&1
         |openssl req -new -key ${p("sub.key")} -out ${p(
           "sub.csr"
         )} -subj /CN=sub""".stripMargin)
    val subCa = cmd(
      x509Sign(
        "sub",
        p("sub.csr"),
        p("sub.crt"),
        p("ca.crt"),
        p("ca.key"),
        days = 30,
        renewDays = 5,
        subCa = true
      )
    )
    check(
      "x509Sign: a sub-CA is signed",
      sh(subCa.unless)._1 != 0 && sh(subCa.run)._1 == 0 && sh(
        subCa.unless
      )._1 == 0
    )
    val subText = sh(s"openssl x509 -in ${p("sub.crt")} -noout -text")._2
    check(
      "x509Sign: the sub-CA certificate is a CA that may not sign other CAs",
      subText.contains("CA:TRUE") && subText.contains("pathlen:0") && subText
        .contains("Certificate Sign"),
      subText
    )
    check(
      "x509Sign: a sub-CA with names is refused",
      scala.util
        .Try(
          x509Sign(
            "x",
            "/a",
            "/b",
            "/c",
            "/d",
            dnsNames = List("h"),
            subCa = true
          )
        )
        .isFailure
    )
    check(
      "x509Sign: a server certificate with no names is refused",
      scala.util.Try(x509Sign("x", "/a", "/b", "/c", "/d")).isFailure
    )

  private def trustedCaChecks(): Unit =
    val dir = Files.createTempDirectory("trust")
    val bin = dir.resolve("bin")
    Files.createDirectory(bin)
    val anchors = dir.resolve("anchors")
    Files.createDirectory(anchors)
    val log = dir.resolve("log")
    val upd = bin.resolve("update-ca-certificates")
    Files.writeString(upd, s"#!/bin/sh\necho updated >> \"${log}\"\n")
    upd.toFile.setExecutable(true)
    val ca = dir.resolve("ca.crt")
    Files.writeString(ca, "CERT\n")
    val c = cmd(trustedCa("trust", ca.toString, name = "test-ca"))
    // The script names the system directory; the test points it at a temporary one.
    def local(script: String): String =
      script.replace("/usr/local/share/ca-certificates", anchors.toString)
    def sh(script: String): (Int, String) =
      runShell(s"PATH=$bin:$$PATH\n${local(script)}")
    check(
      "trustedCa: the description is valid",
      ApplyPlan("t", List(c)).isRight
    )
    check(
      "trustedCa: names both distributions' directories",
      c.run.contains("/usr/local/share/ca-certificates/test-ca.crt") &&
        c.run.contains("/etc/pki/ca-trust/source/anchors/test-ca.crt") &&
        c.run.contains("update-ca-trust")
    )
    check("trustedCa: not trusted yet", sh(c.unless)._1 != 0)
    val ran = sh(c.run)
    check("trustedCa: the run succeeds", ran._1 == 0, ran.toString)
    check(
      "trustedCa: the certificate is in the anchors and the store was rebuilt",
      Files.readString(anchors.resolve("test-ca.crt")) == "CERT\n" &&
        Files.readString(log) == "updated\n"
    )
    check("trustedCa: trusted now", sh(c.unless)._1 == 0)
    Files.writeString(ca, "NEW CERT\n")
    check("trustedCa: a changed CA is not current", sh(c.unless)._1 != 0)
    check(
      "trustedCa: a name with a slash is refused",
      scala.util.Try(trustedCa("x", "/a", name = "a/b")).isFailure
    )

    // The CA taken out again
    val gone = cmd(absentTrustedCa("untrust", name = "test-ca"))
    Files.writeString(upd, s"#!/bin/sh\necho \"updated $$*\" >> \"${log}\"\n")
    Files.deleteIfExists(log)
    check(
      "absentTrustedCa: the description is valid and typed",
      ApplyPlan("t", List(gone)).isRight &&
        gone.certs.contains(CertSpec.TrustGone("test-ca")) &&
        Apply
          .probe(gone)
          .contains(
            Apply.Probe(
              "trusted_ca",
              "",
              "",
              Map("name" -> "test-ca", "absent" -> "yes")
            )
          )
    )
    check(
      "absentTrustedCa: still there, so not current",
      sh(gone.unless)._1 != 0
    )
    val removed = sh(gone.run)
    check(
      "absentTrustedCa: the file is gone and the store was rebuilt fresh",
      removed._1 == 0 && !Files.exists(anchors.resolve("test-ca.crt")) &&
        Files.readString(log) == "updated --fresh\n",
      removed.toString
    )
    check("absentTrustedCa: current once gone", sh(gone.unless)._1 == 0)
    check(
      "absentTrustedCa: a name with a slash is refused",
      scala.util.Try(absentTrustedCa("x", name = "a/b")).isFailure
    )

  private def contentStampAndRndcChecks(): Unit =
    val dir = Files.createTempDirectory("stamp")
    val a = dir.resolve("a.crt")
    val b = dir.resolve("b.key")
    Files.writeString(a, "A\n")
    Files.writeString(b, "B\n")
    val stamp = dir.resolve("tls.stamp")
    val c = cmd(
      contentStamp("note", stamp.toString, List(a.toString, b.toString))
    )
    check(
      "contentStamp: the description is valid",
      ApplyPlan("t", List(c)).isRight
    )
    check(
      "contentStamp: not current before the first run",
      runShell(c.unless)._1 != 0
    )
    val ran = runShell(c.run)
    check("contentStamp: the run succeeds", ran._1 == 0, ran.toString)
    check("contentStamp: current after the run", runShell(c.unless)._1 == 0)
    check(
      "contentStamp: no temporary file is left",
      !Files.exists(dir.resolve("tls.stamp.new"))
    )
    Files.writeString(b, "B2\n")
    check(
      "contentStamp: a changed file is not current",
      runShell(c.unless)._1 != 0
    )
    runShell(c.run)
    check(
      "contentStamp: current again after a rerun",
      runShell(c.unless)._1 == 0
    )
    Files.delete(a)
    check(
      "contentStamp: a missing file is not current",
      runShell(c.unless)._1 != 0
    )
    val before = Files.readString(stamp)
    check("contentStamp: a missing file fails the run", runShell(c.run)._1 != 0)
    check(
      "contentStamp: and keeps the old note",
      Files.readString(stamp) == before
    )
    check(
      "contentStamp: no files is refused",
      scala.util.Try(contentStamp("x", "/s", Nil)).isFailure
    )
    // rndcKey
    val key = dir.resolve("rndc.key")
    val r = cmd(bindRndcKey("rndc", key.toString))
    check(
      "bindRndcKey: the description is valid",
      ApplyPlan("t", List(r)).isRight
    )
    check(
      "bindRndcKey: not current without the file",
      runShell(r.unless)._1 != 0
    )
    val made = runShell(r.run)
    check("bindRndcKey: the run succeeds", made._1 == 0, made.toString)
    val text = Files.readString(key)
    check(
      "bindRndcKey: BIND key form with a secret",
      text.startsWith("key \"designate\" {") &&
        text.contains("algorithm hmac-sha256;") &&
        """secret "[A-Za-z0-9+/=]{40,}";""".r.findFirstIn(text).isDefined &&
        text.trim.endsWith("};"),
      text
    )
    check(
      "bindRndcKey: mode 0600",
      runShell(s"[ \"$$(stat -c %a $key)\" = 600 ]")._1 == 0
    )
    check("bindRndcKey: current after the run", runShell(r.unless)._1 == 0)
    check(
      "bindRndcKey: no temporary file is left",
      !Files.exists(dir.resolve("rndc.key.new"))
    )
    check(
      "bindRndcKey: a bad name or algorithm is refused",
      scala.util.Try(bindRndcKey("x", "/k", name = "a b")).isFailure &&
        scala.util.Try(bindRndcKey("x", "/k", algorithm = "md5")).isFailure
    )

  private def mutualTlsAndImageUserChecks(): Unit =
    val dir = Files.createTempDirectory("mtls")
    val certs = dir.resolve("certs")
    val c = cmd(
      mutualTlsCertificates("certs", certs.toString, Secret("pa ss$1"))
    )
    check(
      "mutualTlsCertificates: the description is valid",
      ApplyPlan("t", List(c)).isRight
    )
    check(
      "mutualTlsCertificates: not current before the first run",
      runShell(c.unless)._1 != 0
    )
    val ran = runShell(c.run)
    check("mutualTlsCertificates: the run succeeds", ran._1 == 0, ran.toString)
    check(
      "mutualTlsCertificates: current after the run",
      runShell(c.unless)._1 == 0
    )
    check(
      "mutualTlsCertificates: the directory is 0700 and every file 0600",
      runShell(
        s"""[ "$$(stat -c %a $certs)" = 700 ] && [ -z "$$(find $certs -type f ! -perm 600)" ]"""
      )._1 == 0
    )
    check(
      "mutualTlsCertificates: no request, extension file or serial is left",
      runShell(
        s"ls $certs | grep -E 'csr|ext|srl'"
      )._1 != 0
    )
    check(
      "mutualTlsCertificates: the CA keys are encrypted",
      runShell(
        s"grep -q 'ENCRYPTED PRIVATE KEY' $certs/server_ca.key.pem && grep -q 'ENCRYPTED PRIVATE KEY' $certs/client_ca.key.pem"
      )._1 == 0
    )
    check(
      "mutualTlsCertificates: the client certificate is for client authentication and verifies against the client CA only",
      runShell(
        s"""openssl x509 -in $certs/client.cert.pem -noout -text | grep -q 'TLS Web Client Authentication' &&
           |openssl verify -CAfile $certs/client_ca.cert.pem $certs/client.cert.pem >/dev/null &&
           |! openssl verify -CAfile $certs/server_ca.cert.pem $certs/client.cert.pem >/dev/null 2>&1""".stripMargin
      )._1 == 0
    )
    check(
      "mutualTlsCertificates: the combined file is the certificate then the key",
      runShell(
        s"cat $certs/client.cert.pem $certs/client.key.pem | cmp -s - $certs/client.cert-and-key.pem"
      )._1 == 0
    )
    val before = Files.readString(certs.resolve("server_ca.cert.pem"))
    check(
      "mutualTlsCertificates: another passphrase is not current",
      runShell(
        cmd(mutualTlsCertificates("c", certs.toString, Secret("other"))).unless
      )._1 != 0
    )
    runShell(
      cmd(mutualTlsCertificates("c", certs.toString, Secret("other"))).run
    )
    check(
      "mutualTlsCertificates: another passphrase makes new authorities",
      Files.readString(certs.resolve("server_ca.cert.pem")) != before &&
        runShell(
          cmd(
            mutualTlsCertificates("c", certs.toString, Secret("other"))
          ).unless
        )._1 == 0
    )
    Files.delete(certs.resolve("client.cert-and-key.pem"))
    check(
      "mutualTlsCertificates: a missing file is not current",
      runShell(
        cmd(mutualTlsCertificates("c", certs.toString, Secret("other"))).unless
      )._1 != 0
    )
    check(
      "mutualTlsCertificates: an empty passphrase is refused",
      scala.util.Try(mutualTlsCertificates("x", "/d", Secret(""))).isFailure
    )
    // copyForImageUser
    val bin = dir.resolve("bin")
    Files.createDirectory(bin)
    val podman = bin.resolve("podman")
    Files.writeString(
      podman,
      """#!/bin/sh
        |case "$1 $2" in
        |  "image exists") exit 0 ;;
        |esac
        |case "$*" in
        |  *" -u") id -u ;;
        |  *" -g") id -g ;;
        |esac
        |""".stripMargin
    )
    podman.toFile.setExecutable(true)
    val src = dir.resolve("src")
    Files.createDirectory(src)
    Files.writeString(src.resolve("server-chain.crt"), "CHAIN\n")
    Files.writeString(src.resolve("server.key"), "KEY\n")
    val dest = dir.resolve("skyline-tls")
    val u = cmd(
      copyForImageUser(
        "copy",
        "localhost/skyline:1",
        dest.toString,
        List(
          s"$src/server-chain.crt" -> "0644",
          s"$src/server.key" -> "0600"
        )
      )
    )
    def sh(script: String): (Int, String) =
      runShell(s"PATH=$bin:$$PATH\n$script")
    check(
      "copyForImageUser: the description is valid",
      ApplyPlan("t", List(u)).isRight
    )
    check("copyForImageUser: not current at first", sh(u.unless)._1 != 0)
    val copied = sh(u.run)
    check("copyForImageUser: the run succeeds", copied._1 == 0, copied.toString)
    check("copyForImageUser: current after the run", sh(u.unless)._1 == 0)
    check(
      "copyForImageUser: contents and modes",
      Files.readString(dest.resolve("server.key")) == "KEY\n" &&
        sh(
          s"""[ "$$(stat -c %a $dest/server.key)" = 600 ] && [ "$$(stat -c %a $dest/server-chain.crt)" = 644 ] && [ "$$(stat -c %a $dest)" = 750 ]"""
        )._1 == 0
    )
    check(
      "copyForImageUser: owned by the image's user",
      sh(
        s"""[ "$$(stat -c %u:%g $dest/server.key)" = "$$(id -u):$$(id -g)" ]"""
      )._1 == 0
    )
    Files.writeString(src.resolve("server.key"), "KEY2\n")
    check(
      "copyForImageUser: a changed source is not current",
      sh(u.unless)._1 != 0
    )
    check(
      "copyForImageUser: no files is refused",
      scala.util.Try(copyForImageUser("x", "img", "/d", Nil)).isFailure
    )

  private def pythonPackagesInImageChecks(): Unit =
    val dir = Files.createTempDirectory("pyimage")
    val bin = dir.resolve("bin")
    Files.createDirectory(bin)
    val log = dir.resolve("log")
    val target = dir.resolve("pylib")
    Files.createDirectory(target)
    // A stand-in podman: `run` logs its arguments and makes the module in the mounted directory, as pip would.
    val podman = bin.resolve("podman")
    Files.writeString(
      podman,
      s"""#!/bin/sh
         |echo "$$*" >> "${log}"
         |mkdir -p "${target}/pymysql"
         |: > "${target}/pymysql/__init__.py"
         |""".stripMargin
    )
    podman.toFile.setExecutable(true)
    val r = pythonPackagesInImage(
      "driver",
      "localhost/skyline:1",
      target.toString,
      List("PyMySQL"),
      "pymysql"
    )
    val c = cmd(r)
    check(
      "pythonPackagesInImage: guarded by the module in the target directory",
      c.creates == s"$target/pymysql/__init__.py",
      c.toString
    )
    check(
      "pythonPackagesInImage: not done while the module is missing",
      !Files.exists(target.resolve("pymysql/__init__.py"))
    )
    val ran = runShell(s"PATH=$bin:$$PATH\n${c.run}")
    check("pythonPackagesInImage: the run succeeds", ran._1 == 0, ran.toString)
    val call = Files.readString(log)
    check(
      "pythonPackagesInImage: runs the image as root with the target mounted at /out",
      call.contains(
        "run --rm --user root --entrypoint sh -v " + target + ":/out:z localhost/skyline:1 -c"
      ),
      call
    )
    check(
      "pythonPackagesInImage: installs without dependencies into /out and imports the module",
      call.contains(
        "-m pip install --no-deps --upgrade --target /out PyMySQL"
      ) &&
        call.contains("import pymysql"),
      call
    )
    check(
      "pythonPackagesInImage: a module name with a dot is refused",
      scala.util
        .Try(
          pythonPackagesInImage("x", "i", "/opt/x", List("a"), "a.b")
        )
        .isFailure
    )
    check(
      "pythonPackagesInImage: an image with a quote is refused",
      scala.util
        .Try(pythonPackagesInImage("x", "i'", "/opt/x", List("a"), "a"))
        .isFailure
    )
    check(
      "pythonPackagesInImage: no packages is refused",
      scala.util
        .Try(pythonPackagesInImage("x", "i", "/opt/x", Nil, "a"))
        .isFailure
    )

  private def pullImagesChecks(): Unit =
    val dir = java.nio.file.Files.createTempDirectory("pullimages")
    val bin = dir.resolve("bin")
    java.nio.file.Files.createDirectory(bin)
    val state = dir.resolve("state")
    java.nio.file.Files.createDirectory(state)
    val fake = bin.resolve("podman")
    java.nio.file.Files.writeString(
      fake,
      s"""#!/bin/sh
         |case "$$1" in
         |  image) [ -e "${state}/$$(echo "$$3" | tr / _)" ] ;;
         |  pull) echo "$$2" >> "${state}/log"; : > "${state}/$$(echo "$$2" | tr / _)" ;;
         |esac
         |""".stripMargin
    )
    check(
      "pullImages: the fake podman is executable",
      fake.toFile.setExecutable(true)
    )
    def sh(script: String): (Int, String) = runShell(
      s"PATH=$bin:$$PATH\n$script"
    )
    val r = pullImages(
      "images",
      List("quay.io/a/one:1", "quay.io/a/two:2"),
      hint = "the manifest"
    )
    check(
      "pullImages: a typed resource that waits as long as asked",
      r == ApplyResource.ContainerImages(
        "images",
        List("quay.io/a/one:1", "quay.io/a/two:2"),
        "the manifest",
        present = true,
        timeout = 1800
      ),
      r.toString
    )
    def seen: String = sh(Apply.observeScript(List(0 -> r)))._2
    check(
      "pullImages read by script: both are missing",
      seen.contains("missing=quay.io/a/one:1,quay.io/a/two:2") &&
        seen.contains("present=") && !seen.contains("present=quay"),
      seen
    )
    val first = sh(
      Apply.pullScript(
        r match
          case c: ApplyResource.ContainerImages => c.images
          case _                                => Nil
        ,
        "the manifest"
      )
    )
    check("pullImages: the script pulls them", first._1 == 0, first.toString)
    check(
      "pullImages: both were pulled once",
      java.nio.file.Files
        .readAllLines(state.resolve("log"))
        .toArray
        .toList == List("quay.io/a/one:1", "quay.io/a/two:2")
    )
    check(
      "pullImages read by script: none is missing now",
      seen.contains("present=quay.io/a/one:1,quay.io/a/two:2") &&
        !seen.contains("missing=quay"),
      seen
    )
    sh(Apply.pullScript(List("quay.io/a/one:1", "quay.io/a/two:2"), ""))
    check(
      "pullImages: a run with them present pulls nothing more",
      java.nio.file.Files.readAllLines(state.resolve("log")).size == 2
    )
    sh(Apply.pullScript(List("quay.io/a/one:1", "quay.io/a/three:3"), ""))
    check(
      "pullImages: only the missing one is pulled",
      java.nio.file.Files
        .readAllLines(state.resolve("log"))
        .toArray
        .toList
        .last == "quay.io/a/three:3" &&
        java.nio.file.Files.readAllLines(state.resolve("log")).size == 3
    )
    val ran = applyTo(
      new TypedTarget(
        Map(
          "quay.io/a/one:1,quay.io/a/two:2" -> Map(
            "missing" -> "quay.io/a/two:2",
            "present" -> "quay.io/a/one:1"
          )
        )
      ),
      List(r)
    )
    check(
      "pullImages: an agent without the call gets the pull as a script",
      ran.report.failed && ran.lines.mkString("\n").contains("a script ran:"),
      ran.lines.toString
    )
    check(
      "pullImages: no images is refused",
      scala.util.Try(pullImages("x", Nil)).isFailure
    )
    check(
      "pullImages: a space in a reference is refused",
      scala.util.Try(pullImages("x", List("a b"))).isFailure
    )
    check(
      "pullImages: an option as a reference is refused",
      scala.util.Try(pullImages("x", List("--tls-verify=false"))).isFailure
    )

  private def waitForChecks(): Unit =
    val server = com.sun.net.httpserver.HttpServer
      .create(new java.net.InetSocketAddress("127.0.0.1", 0), 0)
    def reply(path: String, code: Int, text: String): Unit =
      server.createContext(
        path,
        exchange =>
          val bytes = text.getBytes(StandardCharsets.UTF_8)
          exchange.sendResponseHeaders(code, bytes.length.toLong)
          exchange.getResponseBody.write(bytes)
          exchange.close()
      )
    reply("/ok", 200, "{\"version\": \"v3\"}")
    reply("/multi", 300, "several versions")
    reply("/down", 503, "not ready")
    server.start()
    val port = server.getAddress.getPort
    val base = s"http://127.0.0.1:$port"
    def guard(r: ApplyResource): String = r match
      case w: ApplyResource.WaitFor => w.fallback.unless
      case c: ApplyResource.Command => c.unless
      case other                    => s"not a command: $other"
    def body(r: ApplyResource): String = r match
      case w: ApplyResource.WaitFor => w.fallback.run
      case c: ApplyResource.Command => c.run
      case other                    => s"not a command: $other"
    try
      check(
        "waitForHttp: a 200 answers",
        runShell(guard(waitForHttp("ok", s"$base/ok")))._1 == 0
      )
      check(
        "waitForHttp: a 300 is not 200",
        runShell(guard(waitForHttp("multi", s"$base/multi")))._1 != 0
      )
      check(
        "waitForHttp: a 300 counts when listed",
        runShell(
          guard(waitForHttp("multi", s"$base/multi", status = List(200, 300)))
        )._1 == 0
      )
      check(
        "waitForHttp: a 503 is not an answer",
        runShell(guard(waitForHttp("down", s"$base/down")))._1 != 0
      )
      check(
        "waitForHttp: the body text is found",
        runShell(
          guard(waitForHttp("v", s"$base/ok", contains = "\"version\""))
        )._1 == 0
      )
      check(
        "waitForHttp: the body text is missing",
        runShell(
          guard(waitForHttp("v", s"$base/ok", contains = "nothing like this"))
        )._1 != 0
      )
      check(
        "waitForHttp: a text with a quote is passed safely",
        runShell(
          guard(waitForHttp("q", s"$base/ok", contains = "it's"))
        )._1 != 0
      )
      val waited = runShell(
        body(
          waitForHttp(
            "the api",
            s"$base/down",
            timeout = 2,
            interval = 1,
            hint = "see the log"
          )
        )
      )
      check(
        "waitForHttp: gives up with the URL and the hint",
        waited._1 == 1 && waited._2.contains(
          s"the api: no answer from $base/down after 2 s - see the log"
        ),
        waited.toString
      )
      val soon = runShell(
        body(waitForHttp("the api", s"$base/ok", timeout = 5, interval = 1))
      )
      check(
        "waitForHttp: the script exits 0 at once when it answers",
        soon._1 == 0 && soon._2.isEmpty,
        soon.toString
      )
      check(
        "waitForHttp: a name is resolved to this node",
        runShell(
          guard(
            waitForHttp(
              "r",
              s"http://named.invalid:$port/ok",
              resolve = s"named.invalid:$port:127.0.0.1"
            )
          )
        )._1 == 0
      )
      check(
        "waitForHttp: without the mapping the name does not resolve",
        runShell(
          guard(waitForHttp("r", s"http://named.invalid:$port/ok"))
        )._1 != 0
      )
      val flaps = new java.util.concurrent.atomic.AtomicInteger(0)
      server.createContext(
        "/flap",
        exchange =>
          val code = if flaps.incrementAndGet() % 2 == 1 then 200 else 503
          exchange.sendResponseHeaders(code, -1L)
          exchange.close()
      )
      check(
        "waitForHttp: any of the listed URLs answering counts",
        runShell(
          guard(
            waitForHttp("any", s"$base/down", alsoUrls = List(s"$base/ok"))
          )
        )._1 == 0
      )
      check(
        "waitForHttp: none of the URLs answering is not an answer",
        runShell(
          guard(
            waitForHttp("none", s"$base/down", alsoUrls = List(s"$base/multi"))
          )
        )._1 != 0
      )
      val steady = runShell(
        body(
          waitForHttp(
            "steady",
            s"$base/ok",
            consecutive = 3,
            timeout = 10,
            interval = 1
          )
        )
      )
      check(
        "waitForHttp: three answers in a row are found",
        steady._1 == 0,
        steady.toString
      )
      val unsteady = runShell(
        body(
          waitForHttp(
            "unsteady",
            s"$base/flap",
            consecutive = 2,
            timeout = 4,
            interval = 1,
            hint = "flapping"
          )
        )
      )
      check(
        "waitForHttp: an endpoint that answers every other time never has two in a row",
        unsteady._1 == 1 && unsteady._2.contains("after 4 s - flapping"),
        unsteady.toString
      )
      check(
        "waitFor: the script that reads an answering endpoint says yes, one that does not says no",
        runShell(
          Apply.observeScript(List(0 -> waitForHttp("ok", s"$base/ok")))
        )._2
          .contains("answered=yes") &&
          runShell(
            Apply.observeScript(List(0 -> waitForHttp("down", s"$base/down")))
          )._2.contains("answered=no")
      )
      check(
        "waitForPort: an open port answers",
        runShell(guard(waitForPort("port", "127.0.0.1", port)))._1 == 0
      )
      server.stop(0)
      check(
        "waitForPort: a closed port does not",
        runShell(guard(waitForPort("port", "127.0.0.1", port)))._1 != 0
      )
      val closed = runShell(
        body(
          waitForPort("the port", "127.0.0.1", port, timeout = 2, interval = 1)
        )
      )
      check(
        "waitForPort: gives up with the address",
        closed._1 == 1 && closed._2.contains(
          s"the port: no answer from 127.0.0.1:$port after 2 s"
        ),
        closed.toString
      )
    finally server.stop(0)
    // The typed form: one resource, read through the agent and waited for through it.
    class WaitTarget(values: Map[String, Map[String, String]])
        extends TypedTarget(values):
      var waited: Vector[ApplyResource.WaitFor] = Vector.empty
      override def waitFor(
          label: String,
          spec: ApplyResource.WaitFor
      ): IO[Unit] = IO { waited :+= spec }
    val typedHttp = waitForHttp(
      "the api",
      "https://x.test:5000/v3",
      status = List(200, 300),
      ca = "/etc/ca.crt",
      contains = "version",
      resolve = "x.test:5000:127.0.0.1",
      alsoUrls = List("https://y.test/"),
      timeout = 60,
      interval = 3,
      hint = "the log",
      consecutive = 2
    )
    check(
      "waitFor: one typed resource, named by its label",
      typedHttp.id == "wait[the api]",
      typedHttp.id
    )
    check(
      "waitFor: the endpoint is read by the agent with the description in the arguments",
      Apply
        .probe(typedHttp)
        .exists(p =>
          p.kind == "http_answer" && p.target == "https://x.test:5000/v3" &&
            p.args.get("status").contains("200,300") &&
            p.args.get("ca").contains("/etc/ca.crt") &&
            p.args.get("contains").contains("version") &&
            p.args.get("resolve").contains("x.test:5000:127.0.0.1") &&
            p.args.get("also").contains("https://y.test/")
        ),
      Apply.probe(typedHttp).toString
    )
    check(
      "waitFor: a port is read as host:port, an IPv6 address in brackets",
      Apply
        .probe(waitForPort("p", "127.0.0.1", 8080))
        .exists(p => p.kind == "tcp_port" && p.target == "127.0.0.1:8080") &&
        Apply
          .probe(waitForPort("p6", "::1", 8080))
          .exists(_.target == "[::1]:8080")
    )
    def waitedFor(facts: Map[String, String], r: ApplyResource, dry: Boolean) =
      val t = new WaitTarget(
        Map(Apply.probe(r).map(_.target).getOrElse("") -> facts)
      )
      val ran = applyTo(t, List(r), check = dry)
      (t.waited, ran)
    val answering = waitedFor(Map("answered" -> "yes"), typedHttp, false)
    check(
      "waitFor: an endpoint that already answers is unchanged and not waited for",
      answering._1.isEmpty &&
        outcome(answering._2.report, typedHttp.id)
          .exists(_.isInstanceOf[ApplyOutcome.Unchanged])
    )
    val silent =
      waitedFor(Map("answered" -> "no", "why" -> "refused"), typedHttp, false)
    check(
      "waitFor: one that does not is waited for, through the agent",
      silent._1 == Vector(typedHttp) &&
        outcome(silent._2.report, typedHttp.id)
          .exists(_.isInstanceOf[ApplyOutcome.Changed])
    )
    val checked =
      waitedFor(Map("answered" -> "no", "why" -> "refused"), typedHttp, true)
    check(
      "waitFor: a check waits for nothing and says it would change",
      checked._1.isEmpty &&
        outcome(checked._2.report, typedHttp.id)
          .exists(_.isInstanceOf[ApplyOutcome.WouldChange])
    )
    val openPort = waitForPort("p", "127.0.0.1", 8080)
    check(
      "waitFor: an open port is an answer, a closed one is waited for",
      waitedFor(Map("open" -> "yes"), openPort, false)._1.isEmpty &&
        waitedFor(Map("open" -> "no"), openPort, false)._1 == Vector(openPort)
    )
    check(
      "waitFor: an agent without the call is given the shell loop",
      scala.util
        .Try(
          applyTo(
            new TypedTarget(
              Map("https://x.test:5000/v3" -> Map("answered" -> "no"))
            ),
            List(typedHttp)
          )
        )
        .toOption
        .exists(_.lines.mkString("\n").contains("a script ran:"))
    )
    check(
      "waitFor: a body text that is not ASCII is refused",
      scala.util.Try(waitForHttp("x", "http://h/", contains = "pä")).isFailure
    )
    def guard2(r: ApplyResource): String = r match
      case c: ApplyResource.Command => c.unless
      case other                    => s"not a command: $other"
    def body2(r: ApplyResource): String = r match
      case c: ApplyResource.Command => c.run
      case other                    => s"not a command: $other"
    val rdir = Files.createTempDirectory("waitrabbit")
    val rbin = rdir.resolve("bin")
    Files.createDirectory(rbin)
    val up = rdir.resolve("up")
    val rfake = rbin.resolve("podman")
    // A stand-in podman: `exec <container> rabbitmq-diagnostics -q check_running` passes once the file `up` exists.
    Files.writeString(
      rfake,
      s"""#!/bin/sh
         |[ "$$1" = exec ] && [ "$$2" = rabbitmq ] && [ "$$3" = rabbitmq-diagnostics ] && [ "$$4" = -q ] && [ "$$5" = check_running ] && [ -e "${up}" ]
         |""".stripMargin
    )
    rfake.toFile.setExecutable(true)
    val rw = waitForRabbitmq(
      "rabbit",
      "rabbitmq",
      timeout = 2,
      interval = 1,
      hint = "the unit log"
    )
    def rsh(script: String): (Int, String) =
      runShell(s"PATH=$rbin:$$PATH\n$script")
    check(
      "waitForRabbitmq: not running is not an answer",
      rsh(guard2(rw))._1 != 0
    )
    val rgave = rsh(body2(rw))
    check(
      "waitForRabbitmq: gives up with the hint",
      rgave._1 == 1 && rgave._2.contains(
        "rabbit: no answer from RabbitMQ in rabbitmq after 2 s - the unit log"
      ),
      rgave.toString
    )
    Files.writeString(up, "")
    check(
      "waitForRabbitmq: running is an answer",
      rsh(guard2(rw))._1 == 0 && rsh(body2(rw))._1 == 0
    )
    check(
      "waitForRabbitmq: a container name with a space is refused",
      scala.util.Try(waitForRabbitmq("x", "a b")).isFailure
    )
    check(
      "waitForHttp: no status codes is refused",
      scala.util.Try(waitForHttp("x", "http://h/", status = Nil)).isFailure
    )
    check(
      "waitForHttp: a timeout below the interval is refused",
      scala.util
        .Try(waitForHttp("x", "http://h/", timeout = 1, interval = 5))
        .isFailure
    )
    check(
      "waitForPort: a host with a space is refused",
      scala.util.Try(waitForPort("x", "a b", 80)).isFailure
    )
    check(
      "waitForPort: port 0 is refused",
      scala.util.Try(waitForPort("x", "h", 0)).isFailure
    )
    val http = waitForHttp("l", "http://h/", ca = "/etc/ca.crt")
    check(
      "waitForHttp: the CA is passed to curl",
      guard(http).contains("--cacert '/etc/ca.crt'"),
      guard(http)
    )

  /** The certificate helpers read and made through the agent (`ApplyCerts`),
    * with their scripts as the fallback.
    */
  private def certsChecks(): Unit =
    class CertTarget(values: Map[String, Map[String, String]])
        extends TypedTarget(values):
      var made: Vector[List[CertSpec]] = Vector.empty
      override def certs(
          label: String,
          specs: List[CertSpec],
          fallback: String,
          timeout: Int
      ): IO[Unit] = IO { made :+= specs }
    val ca = x509Ca("ca", "/etc/lab/ca", "Lab CA", days = 30, keyBits = 2048)
    val server = x509Certificate(
      "web",
      "/etc/lab/web.key",
      "/etc/lab/web.crt",
      "/etc/lab/ca/ca.crt",
      "/etc/lab/ca/ca.key",
      "web",
      dnsNames = List("web.lab", "*.web.lab"),
      ipAddresses = List("10.0.0.5"),
      renewDays = 10
    )
    val request = x509Request("req", "/e/r.key", "/e/r.csr", "sub")
    val signed = x509Sign(
      "sign",
      "/e/r.csr",
      "/e/r.crt",
      "/e/ca.crt",
      "/e/ca.key",
      dnsNames = List("a.lab"),
      caCopy = "/e/copy.crt"
    )
    val chain = certificateChain(
      "chain",
      "/e/r.crt",
      "/e/ca.crt",
      "/e/chain.pem",
      key = "/e/r.key",
      caCopy = "/e/c.crt",
      chainMode = "0640"
    )
    val trust = trustedCa("trust", "/e/ca.crt", name = "lab-ca")
    val fetched = serverCa(
      "fetch",
      "ks.lab",
      5000,
      "/e/ks-ca.crt",
      hint = "apply keystone"
    )
    def probeOf(r: ApplyResource) = Apply.probe(r)
    check(
      "certs: a CA is read as its directory",
      probeOf(ca).exists(p => p.kind == "x509_ca" && p.target == "/etc/lab/ca"),
      probeOf(ca).toString
    )
    check(
      "certs: a server certificate is read with its key, CA, names and renewal",
      probeOf(server).exists(p =>
        p.kind == "x509_server_cert" && p.target == "/etc/lab/web.crt" &&
          p.args.get("key").contains("/etc/lab/web.key") &&
          p.args.get("ca_cert").contains("/etc/lab/ca/ca.crt") &&
          p.args.get("dns_names").contains("web.lab\n*.web.lab") &&
          p.args.get("ip_addresses").contains("10.0.0.5") &&
          p.args.get("renew_days").contains("10")
      ),
      probeOf(server).toString
    )
    check(
      "certs: a request, a signed request, a chain, a trusted CA and a server's CA are read by their kinds",
      probeOf(request).exists(p =>
        p.kind == "x509_request" && p.target == "/e/r.csr" &&
          p.args.get("key").contains("/e/r.key")
      ) &&
        probeOf(signed).exists(p =>
          p.kind == "x509_signed" && p.target == "/e/r.crt" &&
            p.args.get("csr").contains("/e/r.csr") &&
            p.args.get("ca_copy").contains("/e/copy.crt")
        ) &&
        probeOf(chain).exists(p =>
          p.kind == "x509_chain" && p.target == "/e/chain.pem" &&
            p.args.get("cert").contains("/e/r.crt") &&
            p.args.get("key").contains("/e/r.key")
        ) &&
        probeOf(trust).exists(p =>
          p.kind == "trusted_ca" && p.target == "/e/ca.crt" &&
            p.args.get("name").contains("lab-ca")
        ) &&
        probeOf(fetched).exists(p =>
          p.kind == "server_ca" && p.target == "ks.lab:5000" &&
            p.args.get("ca_file").contains("/e/ks-ca.crt") &&
            p.args.get("trust").contains("yes")
        )
    )
    check(
      "certs: the helpers are still commands with their scripts",
      List(ca, server, request, signed, chain, trust, fetched).forall {
        case c: ApplyResource.Command =>
          c.certs.isDefined && c.run.nonEmpty && c.unless.nonEmpty
        case _ => false
      }
    )
    def run(
        r: ApplyResource,
        facts: Map[String, String],
        dry: Boolean = false
    ) =
      val t = new CertTarget(
        Map(Apply.probe(r).map(_.target).getOrElse("") -> facts)
      )
      val ran = applyTo(t, List(r), check = dry)
      (t.made, ran)
    val current = run(server, Map("ok" -> "yes", "why" -> ""))
    check(
      "certs: files as wanted are unchanged and nothing is made",
      current._1.isEmpty &&
        outcome(current._2.report, server.id)
          .exists(_.isInstanceOf[ApplyOutcome.Unchanged])
    )
    val stale =
      run(server, Map("ok" -> "no", "why" -> "it expires within 10 days"))
    check(
      "certs: files that are not are made through the agent, once",
      stale._1.size == 1 && stale._1.headOption.exists(_.size == 1) &&
        stale._1.flatten.exists {
          case s: CertSpec.ServerCertificate => s.cert == "/etc/lab/web.crt"
          case _                             => false
        } &&
        outcome(stale._2.report, server.id)
          .exists(_.isInstanceOf[ApplyOutcome.Changed]),
      stale._2.lines.mkString("\n")
    )
    check(
      "certs: the reason is shown",
      stale._2.lines.exists(_.contains("it expires within 10 days")),
      stale._2.lines.mkString("\n")
    )
    val dry = run(trust, Map("ok" -> "no", "why" -> "not trusted"), dry = true)
    check(
      "certs: a check makes nothing and says it would change",
      dry._1.isEmpty &&
        outcome(dry._2.report, trust.id)
          .exists(_.isInstanceOf[ApplyOutcome.WouldChange])
    )
    check(
      "certs: a read that says neither yes nor no is an error",
      outcome(
        run(ca, Map("ok" -> "maybe"))._2.report,
        ca.id
      ).exists(_.isInstanceOf[ApplyOutcome.Failed])
    )
    check(
      "certs: an agent without the call runs the helper's script",
      scala.util
        .Try(
          applyTo(
            new TypedTarget(
              Map("/etc/lab/ca" -> Map("ok" -> "no", "why" -> "none"))
            ),
            List(ca)
          )
        )
        .toOption
        .exists(_.lines.mkString("\n").contains("a script ran:"))
    )
    check(
      "certs: each kind is made through the agent, by its own spec",
      List(
        ca -> "Ca",
        server -> "ServerCertificate",
        request -> "Request",
        signed -> "Sign",
        chain -> "Chain",
        trust -> "Trust",
        fetched -> "ServerCa"
      ).forall { (r, name) =>
        val ran = run(r, Map("ok" -> "no", "why" -> ""))
        ran._1.flatten.map(_.toString).exists(_.startsWith(s"$name(")) &&
        ran._2.lines.exists(_.contains(r.id))
      }
    )

  /** `download` and `aptRepository` read and made through the agent
    * (`ApplyFetch`), with their scripts as the fallback.
    */
  private def fetchChecks(): Unit =
    class FetchTarget(values: Map[String, Map[String, String]])
        extends TypedTarget(values):
      var made: Vector[List[FetchSpec]] = Vector.empty
      override def fetch(
          label: String,
          specs: List[FetchSpec],
          fallback: String,
          timeout: Int
      ): IO[Unit] = IO { made :+= specs }
    val image = download(
      "the image",
      "https://images.example.com/img.qcow2",
      "/var/lib/img/img.qcow2",
      magic = "QFI",
      sha256 = "a" * 64
    )
    val own = download(
      "with a test of its own",
      "https://images.example.com/crds.yaml",
      "/var/lib/crds.yaml",
      skipIf = "true"
    )
    val repo = aptRepository(
      "the repository",
      "https://pkgs.example.com/key.gpg",
      "/etc/apt/keyrings/x.gpg",
      "/etc/apt/sources.list.d/x.list",
      "https://pkgs.example.com/deb stable main",
      offers = "kubeadm",
      update = true
    )
    check(
      "fetch: a download is read as its file with the checks in the arguments",
      Apply
        .probe(image)
        .exists(p =>
          p.kind == "download" && p.target == "/var/lib/img/img.qcow2" &&
            p.args.get("magic").contains("QFI") &&
            p.args.get("sha256").contains("a" * 64)
        ),
      Apply.probe(image).toString
    )
    check(
      "fetch: an apt repository is read as its sources file, key and line",
      Apply
        .probe(repo)
        .exists(p =>
          p.kind == "apt_repository" &&
            p.target == "/etc/apt/sources.list.d/x.list" &&
            p.args.get("keyring").contains("/etc/apt/keyrings/x.gpg") &&
            p.args
              .get("repository")
              .contains("https://pkgs.example.com/deb stable main") &&
            p.args.get("offers").contains("kubeadm")
        ),
      Apply.probe(repo).toString
    )
    check(
      "fetch: a download with a test of its own stays a script",
      Apply.probe(own).isEmpty && (own match
        case c: ApplyResource.Command => c.fetch.isEmpty && c.unless.nonEmpty
        case _                        => false)
    )
    check(
      "fetch: the helpers are still commands with their scripts",
      List(image, repo).forall {
        case c: ApplyResource.Command =>
          c.fetch.isDefined && c.run.nonEmpty && c.unless.nonEmpty
        case _ => false
      }
    )
    def run(
        r: ApplyResource,
        facts: Map[String, String],
        dry: Boolean = false
    ) =
      val t = new FetchTarget(
        Map(Apply.probe(r).map(_.target).getOrElse("") -> facts)
      )
      val ran = applyTo(t, List(r), check = dry)
      (t.made, ran)
    val current = run(image, Map("ok" -> "yes", "why" -> ""))
    check(
      "fetch: a file as wanted is unchanged and nothing is fetched",
      current._1.isEmpty &&
        outcome(current._2.report, image.id)
          .exists(_.isInstanceOf[ApplyOutcome.Unchanged])
    )
    val missing = run(image, Map("ok" -> "no", "why" -> "it is not there"))
    check(
      "fetch: one that is not is fetched through the agent, once, with the reason shown",
      missing._1.size == 1 && missing._1.flatten.exists {
        case d: FetchSpec.Download =>
          d.url == "https://images.example.com/img.qcow2" && d.magic == "QFI"
        case _ => false
      } && outcome(missing._2.report, image.id)
        .exists(_.isInstanceOf[ApplyOutcome.Changed]) &&
        missing._2.lines.exists(_.contains("it is not there")),
      missing._2.lines.mkString("\n")
    )
    val configured = run(repo, Map("ok" -> "no", "why" -> "no key"))
    check(
      "fetch: a repository that is not in place is made through the agent",
      configured._1.flatten.exists {
        case a: FetchSpec.AptRepository =>
          a.update && a.offers == "kubeadm" && a.keyUrl.endsWith("key.gpg")
        case _ => false
      }
    )
    check(
      "fetch: a check fetches nothing and says it would change", {
        val dry = run(repo, Map("ok" -> "no", "why" -> ""), dry = true)
        dry._1.isEmpty && outcome(dry._2.report, repo.id)
          .exists(_.isInstanceOf[ApplyOutcome.WouldChange])
      }
    )
    check(
      "fetch: a read that says neither yes nor no is an error",
      outcome(run(image, Map("ok" -> "maybe"))._2.report, image.id)
        .exists(_.isInstanceOf[ApplyOutcome.Failed])
    )
    check(
      "fetch: an agent without the call runs the helper's script",
      scala.util
        .Try(
          applyTo(
            new TypedTarget(
              Map(
                "/etc/apt/sources.list.d/x.list" -> Map(
                  "ok" -> "no",
                  "why" -> ""
                )
              )
            ),
            List(repo)
          )
        )
        .toOption
        .exists(_.lines.mkString("\n").contains("a script ran:"))
    )

  // A node whose script-read resources answer with the given facts; it records the scripts and files it is asked to change.
  private class FactsTarget(facts: Map[String, String])
      extends TypedTarget(Map.empty):
    var ranScripts: Vector[String] = Vector.empty
    var files: Vector[(String, String)] = Vector.empty
    override def observe(
        rs: List[(Int, ApplyResource)]
    ): IO[Map[Int, Observed]] =
      IO.pure(rs.map((i, _) => i -> Observed.Facts(facts)).toMap)
    override def write(
        path: String,
        content: String,
        owner: String,
        group: String,
        mode: Int
    ): IO[Unit] = IO { files :+= path -> content }
    override def shell(label: String, script: String, timeout: Int): IO[Unit] =
      IO { ranScripts :+= script }

  private def lustreChecks(): Unit =
    def runOn(
        facts: Map[String, String],
        r: ApplyResource
    ): (FactsTarget, Ran) =
      val t = new FactsTarget(facts)
      (t, applyTo(t, List(r)))
    def problemsOf(r: ApplyResource): List[String] = problems(List(r))
    val net = lnetConfig("tcp0", "10.10.5.60")
    val whole = Map(
      "iface" -> "ens3",
      "nids" -> "10.10.5.60@tcp,",
      "options" -> "yes",
      "saved" -> "yes",
      "enabled" -> "yes",
      "firewall" -> "yes"
    )

    check(
      "lnet: the id names the network and the address",
      net.id == "lnet[tcp0 10.10.5.60]"
    )
    check(
      "lnet: only TCP networks and IPv4 addresses are accepted",
      problemsOf(lnetConfig("o2ib0", "10.10.5.60")).exists(
        _.contains("TCP only")
      ) &&
        problemsOf(lnetConfig("tcp0", "ens3")).exists(_.contains("IPv4")) &&
        problemsOf(lnetConfig("tcp1", "10.10.5.60")).isEmpty
    )
    check(
      "lnet: a tcp0 NID is written @tcp, any other network keeps its number",
      Apply.nidOf("tcp0", "10.1.1.1") == "10.1.1.1@tcp" &&
        Apply.nidOf("tcp1", "10.1.1.1") == "10.1.1.1@tcp1" &&
        Apply.nidOf("tcp", "10.1.1.1") == "10.1.1.1@tcp"
    )
    val (t0, r0) = runOn(whole, net)
    check(
      "lnet: a node that has it all changes nothing",
      !r0.report.changed && !r0.report.failed && t0.ranScripts.isEmpty && t0.files.isEmpty,
      r0.lines.mkString("\n")
    )
    val (t1, _) = runOn(
      Map(
        "iface" -> "ens3",
        "nids" -> "",
        "options" -> "no",
        "saved" -> "no",
        "enabled" -> "no",
        "firewall" -> "no"
      ),
      net
    )
    check(
      "lnet: a bare node gets the options file, the network, the saved configuration, the unit and the port",
      t1.files == Vector(
        "/etc/modprobe.d/lustre.conf" -> "options lnet networks=\"tcp0(ens3)\"\n"
      ) &&
        t1.ranScripts.size == 4 &&
        t1.ranScripts(0).contains("lnetctl net add --net 'tcp0' --if 'ens3'") &&
        t1.ranScripts(0).contains("grep -qx '10.10.5.60@tcp'") &&
        t1.ranScripts(1)
          .contains("lnetctl export --backup > /etc/lnet.conf.new") &&
        t1.ranScripts(2) == "systemctl enable -q lnet.service" &&
        t1.ranScripts(3).contains("--add-port=988/tcp"),
      s"${t1.files} ${t1.ranScripts}"
    )
    val (t2, _) = runOn(whole ++ Map("saved" -> "no"), net)
    check(
      "lnet: a running network that is not saved is saved, and nothing else is touched",
      t2.ranScripts.size == 1 && t2.ranScripts.head
        .contains("lnetctl export") && t2.files.isEmpty,
      t2.ranScripts.toString
    )
    val (t3, _) = runOn(whole ++ Map("options" -> "no"), net)
    check(
      "lnet: a different options file is rewritten and the running network is left alone",
      t3.files.size == 1 && t3.ranScripts.isEmpty,
      s"${t3.files} ${t3.ranScripts}"
    )
    val (t4, _) = runOn(
      whole ++ Map("firewall" -> "no"),
      lnetConfig("tcp0", "10.10.5.60", openPort = false)
    )
    check(
      "lnet: with openPort off the firewall is not touched",
      t4.ranScripts.isEmpty
    )
    val (t5, r5) =
      runOn(whole ++ Map("firewall" -> "na", "enabled" -> "na"), net)
    check(
      "lnet: no firewalld and no lnet.service on the node are nothing to do",
      !r5.report.changed && t5.ranScripts.isEmpty
    )
    val (t6, r6) = runOn(Map("iface" -> ""), net)
    check(
      "lnet: an address no interface holds fails and changes nothing",
      r6.report.failed && t6.ranScripts.isEmpty && t6.files.isEmpty &&
        r6.lines.mkString("\n").contains("no interface has 10.10.5.60"),
      r6.lines.mkString("\n")
    )

    val (u1, ru1) = runOn(whole ++ Map("ufw" -> "no"), net)
    check(
      "lnet: an active ufw that does not allow 988/tcp gets `ufw allow 988/tcp`, and nothing else changes",
      u1.ranScripts == Vector("ufw allow 988/tcp >/dev/null") &&
        ru1.report.changed,
      u1.ranScripts.toString
    )
    val (u2, ru2) = runOn(whole ++ Map("ufw" -> "yes"), net)
    val (u3, _) = runOn(
      whole ++ Map("ufw" -> "no"),
      lnetConfig("tcp0", "10.10.5.60", openPort = false)
    )
    check(
      "lnet: ufw already allowing the port, or openPort off, changes nothing",
      !ru2.report.changed && u2.ranScripts.isEmpty && u3.ranScripts.isEmpty
    )

    val mnt = lustreMount("/mnt/lfs0", "10.10.5.60@tcp", "lfs0")
    check(
      "lustre mount: the id is the path",
      mnt.id == "lustre_mount[/mnt/lfs0]"
    )
    check(
      "lustre mount: a bad NID, file system name or path is named",
      problemsOf(lustreMount("/mnt/x", "10.10.5.60", "lfs0"))
        .exists(_.contains("NID")) &&
        problemsOf(lustreMount("/mnt/x", "10.10.5.60@tcp", "toolongname"))
          .exists(_.contains("1 to 8")) &&
        problemsOf(lustreMount("mnt/x", "10.10.5.60@tcp", "lfs0"))
          .exists(_.contains("absolute")) &&
        problemsOf(lustreMount("/mnt/x y", "10.10.5.60@tcp", "lfs0"))
          .exists(_.contains("whitespace")) &&
        problemsOf(
          lustreMount("/mnt/x", "10.10.5.60@tcp", "lfs0", "flock")
        ).isEmpty
    )
    val (m1, _) = runOn(Map("mounted" -> "no"), mnt)
    check(
      "lustre mount: not mounted means mkdir and mount of mgs:/fs",
      m1.ranScripts == Vector(
        "mkdir -p -- '/mnt/lfs0' && mount -t lustre '10.10.5.60@tcp:/lfs0' '/mnt/lfs0'"
      ),
      m1.ranScripts.toString
    )
    val (m2, _) = runOn(
      Map("mounted" -> "no"),
      lustreMount("/mnt/lfs0", "10.10.5.60@tcp", "lfs0", "flock,noatime")
    )
    check(
      "lustre mount: options are passed to mount -o",
      m2.ranScripts.headOption.exists(
        _.contains("mount -t lustre -o 'flock,noatime' '10.10.5.60@tcp:/lfs0'")
      ),
      m2.ranScripts.toString
    )
    val (m3, r3) = runOn(
      Map(
        "mounted" -> "yes",
        "source" -> "10.10.5.60@tcp:/lfs0",
        "alive" -> "yes"
      ),
      mnt
    )
    check(
      "lustre mount: a live mount from the right source changes nothing",
      !r3.report.changed && m3.ranScripts.isEmpty
    )
    val (m4, _) = runOn(
      Map(
        "mounted" -> "yes",
        "source" -> "10.10.5.60@tcp:/lfs0",
        "alive" -> "no"
      ),
      mnt
    )
    check(
      "lustre mount: a dead mount is detached lazily and mounted again, in one step",
      m4.ranScripts.size == 1 &&
        m4.ranScripts.head.startsWith(
          "umount -l '/mnt/lfs0' && mkdir -p -- '/mnt/lfs0' && mount -t lustre"
        ),
      m4.ranScripts.toString
    )
    val (m5, r5b) = runOn(
      Map(
        "mounted" -> "yes",
        "source" -> "10.10.5.61@tcp:/other",
        "alive" -> "yes"
      ),
      mnt
    )
    check(
      "lustre mount: another source is reported with both names and nothing is unmounted",
      r5b.report.failed && m5.ranScripts.isEmpty &&
        r5b.lines
          .mkString("\n")
          .contains(
            "mounted from 10.10.5.61@tcp:/other, not 10.10.5.60@tcp:/lfs0"
          ),
      r5b.lines.mkString("\n")
    )
    val (m6, r6b) = runOn(Map("mounted" -> "other"), mnt)
    check(
      "lustre mount: a mount point of another file system is reported and left alone",
      r6b.report.failed && m6.ranScripts.isEmpty &&
        r6b.lines.mkString("\n").contains("not Lustre"),
      r6b.lines.mkString("\n")
    )
    val gone = absentLustreMount("/mnt/lfs0")
    val (g1, _) = runOn(
      Map("mounted" -> "yes", "alive" -> "yes", "source" -> "x@tcp:/lfs0"),
      gone
    )
    val (g2, _) = runOn(
      Map("mounted" -> "yes", "alive" -> "no", "source" -> "x@tcp:/lfs0"),
      gone
    )
    val (g3, rg3) = runOn(Map("mounted" -> "no"), gone)
    val (g4, rg4) = runOn(Map("mounted" -> "other"), gone)
    check(
      "absent lustre mount: a live one is unmounted, a dead one detached, no mount or another kind is nothing to do",
      g1.ranScripts == Vector("umount '/mnt/lfs0'") &&
        g2.ranScripts == Vector("umount -l '/mnt/lfs0'") &&
        g3.ranScripts.isEmpty && !rg3.report.changed &&
        g4.ranScripts.isEmpty && !rg4.report.changed,
      s"${g1.ranScripts} ${g2.ranScripts}"
    )
    val dev = "/dev/disk/by-id/scsi-0QEMU_QEMU_HARDDISK_tst48-data1"
    val ost3 = lustreTarget("ost3", dev, "lfs0", "10.10.5.55@tcp")
    val mdt1 = lustreTarget("mdt1", dev, "lfs0", "10.10.5.55@tcp")
    val mgt = lustreTarget("mgt", dev, "lfs0", "10.10.5.55@tcp")
    def tgt(r: ApplyResource): ApplyResource.LustreTarget =
      r.asInstanceOf[ApplyResource.LustreTarget]
    val blank = Map(
      "device" -> "yes",
      "resolved" -> "/dev/sdb",
      "label" -> "-",
      "sigs" -> "-",
      "mounted" -> "no"
    )
    check(
      "lustre target: the id names the role and the device, and the mount points follow the playbook",
      ost3.id == s"lustre_target[ost3 $dev]" &&
        tgt(ost3).path ==
        "/lustre/lfs0-ost3" &&
        tgt(mgt).path ==
        "/lustre/mgs" &&
        tgt(
          lustreTarget("mdt0", dev, "lfs0", "n@tcp", "/srv/mdt0")
        ).path == "/srv/mdt0"
    )
    check(
      "lustre target: a bad role, file system name, NID, device or path is named",
      problemsOf(lustreTarget("ost", dev, "lfs0", "n@tcp"))
        .exists(_.contains("mgt, mdtN or ostN")) &&
        problemsOf(lustreTarget("ost0", dev, "toolongname", "n@tcp"))
          .exists(_.contains("1 to 8")) &&
        problemsOf(lustreTarget("ost0", dev, "lfs0", "10.10.5.55"))
          .exists(_.contains("NID")) &&
        problemsOf(lustreTarget("ost0", "sdb", "lfs0", "n@tcp"))
          .exists(_.contains("under /dev")) &&
        problemsOf(lustreTarget("ost0", "/dev/sd b", "lfs0", "n@tcp"))
          .exists(_.contains("whitespace")) &&
        problemsOf(lustreTarget("ost0", dev, "lfs0", "n@tcp", "rel"))
          .exists(_.contains("absolute")) &&
        problemsOf(lustreTarget("mgt", dev, "lfs0", "")).isEmpty &&
        problemsOf(ost3).isEmpty
    )
    check(
      "lustre target: labels are MGS, <fs>-OSTxxxx with the index in hex, and the pre-registration form",
      Apply.targetLabels(tgt(mgt)) == List("MGS") &&
        Apply.targetLabels(tgt(lustreTarget("ost10", dev, "lfs0", "n@tcp"))) ==
        List("lfs0-OST000a", "lfs0:OST000a") &&
        Apply.targetLabels(tgt(mdt1)) == List("lfs0-MDT0001", "lfs0:MDT0001")
    )
    val (f1, rf1) = runOn(blank, ost3)
    check(
      "lustre target: a blank device is formatted with the index and MGS NID, then mounted, in one step",
      f1.ranScripts == Vector(
        s"mkfs.lustre --fsname=lfs0 --ost --index=3 --mgsnode='10.10.5.55@tcp' '$dev' && mkdir -p -- '/lustre/lfs0-ost3' && mount -t lustre '$dev' '/lustre/lfs0-ost3'"
      ) && rf1.report.changed,
      f1.ranScripts.toString
    )
    val (f2, _) = runOn(blank, mdt1)
    val (f3, _) = runOn(blank, mgt)
    check(
      "lustre target: an MDT is formatted with --mdt and the MGT with --mgs only",
      f2.ranScripts.headOption.exists(
        _.startsWith("mkfs.lustre --fsname=lfs0 --mdt --index=1 --mgsnode=")
      ) &&
        f3.ranScripts.headOption.exists(
          _.startsWith(s"mkfs.lustre --mgs '$dev' && mkdir -p -- '/lustre/mgs'")
        ),
      s"${f2.ranScripts} ${f3.ranScripts}"
    )
    val formatted =
      blank ++ Map("label" -> "lfs0-OST0003", "sigs" -> "ldiskfs,")
    val (a1, ra1) = runOn(formatted, ost3)
    check(
      "lustre target: a formatted device is only mounted, never formatted again",
      a1.ranScripts == Vector(
        s"mkdir -p -- '/lustre/lfs0-ost3' && mount -t lustre '$dev' '/lustre/lfs0-ost3'"
      ) && ra1.report.changed,
      a1.ranScripts.toString
    )
    val (a2, _) = runOn(formatted + ("label" -> "lfs0:OST0003"), ost3)
    check(
      "lustre target: the label before registration with the MGS counts as formatted",
      a2.ranScripts.size == 1 && !a2.ranScripts.head.contains("mkfs")
    )
    val (a3, ra3) = runOn(
      formatted ++ Map("mounted" -> "yes", "source" -> "/dev/sdb"),
      ost3
    )
    check(
      "lustre target: formatted and mounted changes nothing",
      !ra3.report.changed && a3.ranScripts.isEmpty
    )
    val (x1, rx1) = runOn(
      blank ++ Map("label" -> "-", "sigs" -> "ext4,"),
      ost3
    )
    check(
      "lustre target: a device with another file system is refused, naming it, and nothing runs",
      rx1.report.failed && x1.ranScripts.isEmpty &&
        rx1.lines.mkString("\n").contains(s"$dev already holds ext4"),
      rx1.lines.mkString("\n")
    )
    val (x2, rx2) = runOn(
      blank ++ Map("label" -> "lfs0-OST0005", "sigs" -> "ldiskfs,"),
      ost3
    )
    check(
      "lustre target: another target's label is refused and nothing runs",
      rx2.report.failed && x2.ranScripts.isEmpty &&
        rx2.lines.mkString("\n").contains("lfs0-OST0005") &&
        rx2.lines.mkString("\n").contains("not formatted"),
      rx2.lines.mkString("\n")
    )
    val (x3, rx3) = runOn(
      blank ++ Map("label" -> "old-OST0003", "sigs" -> "ldiskfs,"),
      ost3
    )
    check(
      "lustre target: the label of another file system is refused",
      rx3.report.failed && x3.ranScripts.isEmpty,
      rx3.lines.mkString("\n")
    )
    val (x4, rx4) = runOn(blank + ("device" -> "no"), ost3)
    check(
      "lustre target: a path that is not a block device is reported and nothing runs",
      rx4.report.failed && x4.ranScripts.isEmpty &&
        rx4.lines.mkString("\n").contains("not a block device")
    )
    val (x5, rx5) = runOn(
      formatted ++ Map("mounted" -> "yes", "source" -> "/dev/sdc"),
      ost3
    )
    check(
      "lustre target: the path mounted from another device is reported and left alone",
      rx5.report.failed && x5.ranScripts.isEmpty &&
        rx5.lines.mkString("\n").contains("mounted from /dev/sdc, not"),
      rx5.lines.mkString("\n")
    )
    val (x6, rx6) = runOn(formatted + ("mounted" -> "other"), ost3)
    check(
      "lustre target: a mount point of another kind of file system is left alone",
      rx6.report.failed && x6.ranScripts.isEmpty &&
        rx6.lines.mkString("\n").contains("not Lustre")
    )
    val (x7, rx7) = runOn(
      blank ++ Map(
        "mounted" -> "yes",
        "source" -> "/dev/sdb",
        "label" -> "lfs0-OST0009",
        "sigs" -> "ldiskfs,"
      ),
      ost3
    )
    check(
      "lustre target: mounted but labelled as another target is reported, not changed",
      rx7.report.failed && x7.ranScripts.isEmpty,
      rx7.lines.mkString("\n")
    )
    val gone3 = absentLustreTarget("ost3", dev, "lfs0")
    val mountedHere = Map(
      "device" -> "yes",
      "resolved" -> "/dev/sdb",
      "label" -> "lfs0-OST0003",
      "sigs" -> "ldiskfs,",
      "mounted" -> "yes",
      "source" -> "/dev/sdb"
    )
    val (d1, rd1) = runOn(mountedHere, gone3)
    check(
      "absent lustre target: a mounted one is unmounted, then wiped and its mount point removed, in one step",
      d1.ranScripts == Vector(
        s"(umount '/lustre/lfs0-ost3' || umount -f '/lustre/lfs0-ost3') && wipefs -a -q '$dev'; rmdir -- '/lustre/lfs0-ost3' 2>/dev/null || true"
      ) && rd1.report.changed,
      d1.ranScripts.toString
    )
    val (d2, _) = runOn(
      blank ++ Map(
        "label" -> "lfs0-OST0003",
        "sigs" -> "ldiskfs,",
        "busy" -> "no"
      ),
      gone3
    )
    val (d3, rd3) = runOn(blank + ("busy" -> "no"), gone3)
    check(
      "absent lustre target: an unmounted one with signatures is wiped; a blank one is nothing to do",
      d2.ranScripts.size == 1 && d2.ranScripts.head
        .startsWith("wipefs -a -q") &&
        !d2.ranScripts.head.contains("umount") &&
        d3.ranScripts.isEmpty && !rd3.report.changed,
      d2.ranScripts.toString
    )
    val (d4, rd4) = runOn(
      blank ++ Map("sigs" -> "ext4,", "busy" -> "yes"),
      gone3
    )
    val (d5, rd5) = runOn(mountedHere + ("source" -> "/dev/sdc"), gone3)
    val (d6, rd6) = runOn(mountedHere + ("device" -> "no"), gone3)
    check(
      "absent lustre target: a device mounted elsewhere, a path mounted from another device and a missing device are reported and nothing runs",
      rd4.report.failed && d4.ranScripts.isEmpty &&
        rd4.lines.mkString("\n").contains("mounted elsewhere") &&
        rd5.report.failed && d5.ranScripts.isEmpty &&
        rd6.report.failed && d6.ranScripts.isEmpty,
      List(rd4, rd5, rd6).flatMap(_.lines).mkString("\n")
    )
    check(
      "absent lustre target: it needs no MGS NID and a bad role is still named",
      problemsOf(gone3).isEmpty &&
        problemsOf(absentLustreTarget("x", dev, "lfs0"))
          .exists(_.contains("mgt, mdtN or ostN"))
    )
    check(
      "lustre kinds: they have no typed read, so a Go agent reads them with the observe script",
      Apply.probe(net).isEmpty && Apply.probe(mnt).isEmpty &&
        Apply.probe(ost3).isEmpty
    )

  def main(args: Array[String]): Unit =
    typedChecks()
    accessChecks()
    lustreChecks()
    softwareChecks()
    observeChecks()
    planChecks()
    runChecks()
    owedChecks()
    waitForChecks()
    certsChecks()
    fetchChecks()
    pullImagesChecks()
    absentContainerUnitsChecks()
    absentContainerImageChecks()
    warmImageCacheChecks()
    pythonVenvChecks()
    gitCheckoutChecks()
    requirePathsChecks()
    pythonPackagesInImageChecks()
    certificateChainChecks()
    trustedCaChecks()
    contentStampAndRndcChecks()
    mutualTlsAndImageUserChecks()
    x509Checks()
    x509SignChecks()
    sqlChecks()
    rabbitChecks()
    serverCaChecks()
    aptRepositoryChecks()
    downloadChecks()
    archiveFilesChecks()
    keystoneChecks()
    keycloakClientChecks()
    openstackChecks()
    cephChecks()
    libvirtSecretChecks()
    libvirtAutostartChecks()
    helmChecks()
    kubeObjectsChecks()
    ovsChecks()
    addresslessNicChecks()
    kindChecks()
    yamlChecks()
    newKindChecks()
    totalChecks()
    diffChecks()
    captureChecks()
    localChecks()
    println(s"ApplyCheck: $passes passed, $failures failed")
    if failures > 0 then sys.exit(1)
