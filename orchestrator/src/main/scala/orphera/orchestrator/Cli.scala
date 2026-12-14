// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

/** How the `@bootstrap` step of a `cluster-playbook` chain connects: the same
  * values `orphera bootstrap` takes (`--ssh-user`, `--ssh-key`, `--agent`,
  * `--forget-host-key`), with the same defaults.
  */
final case class BootstrapOpts(
    sshUser: String = "root",
    sshKeyPath: Option[String] = None,
    file: Option[String] = None,
    forgetHostKey: Boolean = false
)

/** Everything `cluster-playbook` accepts after its list of playbooks. */
private final case class ClusterFlags(
    resume: Boolean = false,
    configs: List[String] = Nil,
    parallel: Option[Int] = None,
    quiet: Boolean = false,
    bootstrap: BootstrapOpts = BootstrapOpts()
)

enum Command:
  case Install(
      packages: List[String],
      nodes: Option[List[String]],
      updateCache: Boolean
  )
  case Remove(
      packages: List[String],
      nodes: Option[List[String]],
      purge: Boolean
  )
  case AutoRemove(nodes: Option[List[String]], purge: Boolean)
  case DistUpgrade(nodes: Option[List[String]], updateCache: Boolean)
  case Copy(
      localPath: String,
      destPath: String,
      nodes: Option[List[String]],
      owner: String,
      group: String,
      mode: Int
  )
  // `contentSource` is Left(literal) for `--content <string>` or
  // Right(localPath) for `--content-file <path>` — mutually exclusive,
  // see parseWriteFile. A file path is only read (in Main.scala, at
  // dispatch time) once a --content-file is actually given; parsing
  // itself stays pure, same as every other Command here.
  case WriteFile(
      destPath: String,
      contentSource: Either[String, String],
      nodes: Option[List[String]],
      owner: String,
      group: String,
      mode: Int
  )
  case NetworkApply(nodes: Option[List[String]], timeoutSeconds: Int)
  case DeployAgent(
      localPath: Option[String],
      remotePath: String,
      nodes: Option[List[String]],
      useScala: Boolean = false,
      force: Boolean = false,
      parallel: Option[Int] = None
  )
  case Bootstrap(
      localPath: Option[String],
      nodes: Option[List[String]],
      sshUser: String,
      sshKeyPath: Option[String],
      remotePath: String,
      forgetHostKey: Boolean = false
  )
  // Issues each node a TLS certificate of its own over SSH (see NodeCerts).
  // clientAuth: Some(true) puts the CA on the node as tls/ca.crt, so its agent
  // requires a client certificate (--client-auth); Some(false) takes it off
  // (--no-client-auth); None leaves it as it is.
  case IssueCerts(
      nodes: Option[List[String]],
      sshUser: String,
      sshKeyPath: Option[String],
      clientAuth: Option[Boolean] = None
  )
  // Puts the access policy (access.yaml, beside the inventory) on each node over SSH, or takes
  // it off (--remove). --dry-run only prints each node's policy. check (the policy-info command)
  // only reads what each node holds and compares it with access.yaml.
  case IssuePolicy(
      nodes: Option[List[String]],
      sshUser: String,
      sshKeyPath: Option[String],
      policyFile: Option[String] = None,
      remove: Boolean = false,
      dryRun: Boolean = false,
      check: Boolean = false
  )
  case Teardown(
      nodes: List[String],
      sshUser: String,
      sshKeyPath: Option[String],
      purge: Boolean,
      confirmed: Boolean
  )
  case Fetch(remotePath: String, localDir: String, nodes: Option[List[String]])
  case Facts(nodes: Option[List[String]])
  // config (--config <path>) is handed to the running script as
  // ORPHERA_CONFIG, the same way `resume` becomes ORPHERA_RESUME —
  // see Main.scala's runScalaPlaybookScript and ConfigYaml.fromEnv.
  // Only meaningful for a .scala script; ignored for .yaml/a registered
  // compiled playbook, which have no way to read it at all.
  case RunPlaybook(path: String, resume: Boolean, config: Option[String])
  // `apply <file.scala|file.yaml>`: a declarative description. A .scala one
  // (OrpheraApply) is run as a script is, with --check, --nodes and
  // --stop-on-failure handed over as ORPHERA_CHECK, ORPHERA_APPLY_NODES and
  // ORPHERA_STOP_ON_FAILURE; a .yaml one (ApplyYaml) is read and run here.
  case Apply(
      path: String,
      check: Boolean,
      nodes: Option[List[String]],
      stopOnFailure: Boolean
  )
  case Reboot(
      nodes: Option[List[String]],
      delaySeconds: Int,
      waitForReturn: Boolean,
      waitTimeoutSeconds: Int
  )
  case Shutdown(
      nodes: Option[List[String]],
      delaySeconds: Int,
      confirmed: Boolean
  )
  case Version(nodes: Option[List[String]])
  case Whoami(nodes: Option[List[String]])
  case CertInfo(nodes: Option[List[String]])
  case Uptime(nodes: Option[List[String]])
  case Threads(
      nodes: Option[List[String]],
      detail: Boolean,
      resetPeak: Boolean
  )
  // `paths` is one or more — `cluster-playbook a.scala b.scala c.scala`
  // runs each in turn, in the order given, stopping at the first one that
  // fails (same "don't press on past a failure" convention as a single
  // playbook's own stages). Saves typing multiple full invocations for
  // the common case of a fixed sequence (teardown, then rebuild, then a
  // follow-up exercise) without needing a wrapper shell script.
  // Same config hand-off as RunPlaybook above, applied to every path
  // in the sequence. `configs` may hold several files: the whole sequence
  // is then run once per config, the configs in parallel (at most
  // `parallel` at a time; default min(4, number of configs)), each with
  // its own prefixed output and log file — see Main.runClusterPlaybookMatrix.
  // With zero or one config the behaviour is exactly the single-run one.
  // `quiet` (multi-config only) limits the terminal to stage headers,
  // failures and the final summary; the full output is in the log files.
  // A path of `@bootstrap` is a built-in step, not a playbook: it installs
  // the agent on the config's `hostname` node over SSH (like `orphera
  // bootstrap`, with the `bootstrap` options), so a VM built by a playbook
  // earlier in the chain can be used by the ones after it. Needs --config.
  case RunClusterPlaybook(
      paths: List[String],
      resume: Boolean,
      configs: List[String],
      parallel: Option[Int],
      quiet: Boolean,
      bootstrap: BootstrapOpts
  )
  // `quiet`: print only the command's own output (still prefixed [node]),
  // not the "Running: ..." and "exit=0 success=true" lines; a failure still
  // prints its exit line and sets the exit code. See ConsoleRenderer.renderQuiet.
  case RunCommand(
      command: List[String],
      nodes: Option[List[String]],
      timeoutSeconds: Int,
      quiet: Boolean = false
  )
  // `run-local`: a command that runs on this machine (the orchestrator), once
  // per selected node, with the node's name, host and address put in — see
  // RunLocal.scala. `parallel` nodes at a time (1: one after the other, in the
  // order given); `continueOnError` goes on to the other nodes after a
  // failure. A command line verb only: not a pipeline step, not in a playbook.
  case RunLocal(
      command: List[String],
      nodes: Option[List[String]],
      parallel: Int = 1,
      continueOnError: Boolean = false,
      timeoutSeconds: Int = 60
  )
  // Reads a .orphera-logs/*.jsonl run log and prints a human-readable
  // summary table — see LogSummary.scala. `target` is either a direct
  // .jsonl path or a playbook name (resolves to that playbook's most
  // recently modified log file).
  case LogSummary(target: String)
  // Reads .orphera-audit/audit.jsonl (see AuditLog.scala) and prints a
  // human-readable table of recent mutating-command invocations —
  // command, nodes, outcome, duration — correlated from its
  // command_start/command_end pairs. Distinct from LogSummary: that's
  // one playbook run's task-by-task detail, this is a flat trail
  // across every mutating command ever run here.
  case ShowAuditLog(limit: Int, full: Boolean = false)
  // `pipeline`: each step is a verb line (e.g. "install tree"); the whole
  // list runs on every node, nodes in parallel, steps in order per node —
  // see Main.runPipeline.
  case Pipeline(
      steps: List[String],
      nodes: Option[List[String]],
      parallel: Option[Int],
      quiet: Boolean
  )
  case Help

object Cli:

  /** Built-in chain step names (cluster-playbook), as opposed to playbook
    * files.
    */
  val BootstrapStep = "@bootstrap"
  val builtinSteps: Set[String] = Set(BootstrapStep)

  /** `--node-groups g1,g2` is sugar for `--nodes <members of g1 and g2>`:
    * rewritten away before any command parser runs, so every command that takes
    * `--nodes` (teardown and bootstrap included) accepts it without per-command
    * plumbing, and the audit log records the expanded node list. Combined with
    * an explicit `--nodes` it is a union (order kept, duplicates dropped). With
    * neither `--node-groups` nor `--exclude-nodes` present the args pass
    * through untouched. An unknown group is an error rather than a silently
    * smaller target set.
    *
    * `--exclude-nodes a,b` takes those nodes out of what `--nodes` and
    * `--node-groups` selected, so a group can be used with some members left
    * out. With neither, it means every node except those, but only for the
    * verbs where no `--nodes` already means every node (`defaultsToAll`:
    * `deploy-agent --agent x.deb --exclude-nodes tst8`). For the others
    * (`reboot`, `shutdown`, `teardown`, `bootstrap`, a pipeline, the playbooks)
    * it is an error: they refuse to default to every node and this must not be
    * a way round that. A name that was not selected is an error (a typo would
    * otherwise leave the node in), as is an exclusion that leaves nothing.
    */
  /** The verbs where leaving out `--nodes` already means every node in the
    * inventory. `reboot` and `shutdown` are the pipeline verbs that are not
    * here: one needs an explicit target and the other a deliberate override.
    */
  private def defaultsToAll: Set[String] =
    pipelineVerbs -- Set("reboot", "shutdown") + "nodes" + "run-local"

  def expandNodeGroups(
      args: List[String],
      groups: List[Group] = Inventory.groups,
      allNodes: => List[String] = Inventory.all.map(_.name)
  ): Either[String, List[String]] =
    def split(v: String): List[String] =
      v.split(",").toList.map(_.trim).filter(_.nonEmpty)

    @scala.annotation.tailrec
    def scan(
        in: List[String],
        rest: List[String],
        nodes: List[String],
        grps: List[String],
        excluded: List[String]
    ): (List[String], List[String], List[String], List[String]) =
      in match
        case "--node-groups" :: v :: tl =>
          scan(tl, rest, nodes, grps ++ split(v), excluded)
        case "--nodes" :: v :: tl =>
          scan(tl, rest, nodes ++ split(v), grps, excluded)
        case "--exclude-nodes" :: v :: tl =>
          scan(tl, rest, nodes, grps, excluded ++ split(v))
        case h :: tl => scan(tl, rest :+ h, nodes, grps, excluded)
        case Nil     => (rest, nodes, grps, excluded)

    if !args.exists(a => a == "--node-groups" || a == "--exclude-nodes") then
      Right(args)
    else
      val (rest, nodes, grps, excluded) = scan(args, Nil, Nil, Nil, Nil)
      val unknown = grps.filterNot(g => groups.exists(_.name == g))
      if unknown.nonEmpty then
        Left(
          s"Unknown node group(s): ${unknown.mkString(", ")}. " +
            s"Defined in inventory: ${
                if groups.isEmpty then "(none)"
                else groups.map(_.name).mkString(", ")
              }"
        )
      else if excluded.nonEmpty && nodes.isEmpty && grps.isEmpty &&
        !args.headOption.exists(defaultsToAll.contains)
      then
        Left(
          "--exclude-nodes takes nodes out of a selection: give --nodes or " +
            "--node-groups as well (this command does not default to every node)"
        )
      else
        val members =
          grps.flatMap(g => groups.find(_.name == g).toList.flatMap(_.members))
        val merged =
          if nodes.isEmpty && grps.isEmpty then allNodes
          else (nodes ++ members).distinct
        val notSelected = excluded.filterNot(merged.contains)
        if notSelected.nonEmpty then
          Left(
            s"--exclude-nodes names node(s) that are not selected: ${notSelected.mkString(", ")}. " +
              s"Selected: ${merged.mkString(", ")}"
          )
        else
          val targets = merged.filterNot(excluded.contains)
          if excluded.nonEmpty && targets.isEmpty then
            Left("--exclude-nodes leaves no nodes to act on")
          else Right(rest ++ List("--nodes", targets.mkString(",")))

  def parse(rawArgs: List[String]): Either[String, Command] =
    extractRetry(rawArgs).flatMap { case (_, args) =>
      expandNodeGroups(args).flatMap(parseExpanded)
    }

  /** The commands that change a node: they run as one task through
    * TaskExecutor, so they take `--retries` and `--retry-delay`.
    */
  val retryVerbs: Set[String] = Set(
    "install",
    "remove",
    "autoremove",
    "dist-upgrade",
    "copy",
    "write-file",
    "network-apply",
    "reboot",
    "run"
  )

  /** Takes `--retries N` and `--retry-delay S` off `args`, wherever they are
    * (as `--nodes` is; so `run` cannot pass a literal `--retries` to its
    * command). Returns the Retry they give (None without them, or for
    * `--retries 0`) and the other arguments. parse uses it to drop them, Main
    * to read them.
    */
  def extractRetry(
      args: List[String]
  ): Either[String, (Option[Retry], List[String])] =
    @scala.annotation.tailrec
    def scan(
        in: List[String],
        rest: List[String],
        retries: Option[String],
        delay: Option[String]
    ): (List[String], Option[String], Option[String]) =
      in match
        case "--retries" :: v :: tl     => scan(tl, rest, Some(v), delay)
        case "--retry-delay" :: v :: tl => scan(tl, rest, retries, Some(v))
        case h :: tl                    => scan(tl, rest :+ h, retries, delay)
        case Nil                        => (rest, retries, delay)

    val (rest, retries, delay) = scan(args, Nil, None, None)
    (retries, delay) match
      case (None, None) => Right((None, args))
      case _ if !args.headOption.exists(retryVerbs.contains) =>
        Left(
          "--retries and --retry-delay apply only to " +
            retryVerbs.toList.sorted.mkString(", ")
        )
      case (None, Some(_)) => Left("--retry-delay needs --retries")
      case (Some(r), d)    =>
        for
          n <- r.toIntOption
            .filter(n => n >= 0 && n <= 100)
            .toRight(s"Invalid --retries value: $r (0 to 100)")
          seconds <- d.fold[Either[String, Int]](
            Right(Retry.DefaultDelaySeconds)
          )(v =>
            v.toIntOption
              .filter(_ >= 0)
              .toRight(s"Invalid --retry-delay value: $v (seconds, 0 or more)")
          )
        yield (Retry.of(n, seconds), rest)

  private def parseExpanded(args: List[String]): Either[String, Command] =
    args match
      case "install" :: rest =>
        parseInstall(rest, Nil, None, updateCache = false)
      case "remove" :: rest       => parseRemove(rest, Nil, None, purge = false)
      case "autoremove" :: rest   => parseAutoRemove(rest, None, purge = false)
      case "dist-upgrade" :: rest =>
        parseDistUpgrade(rest, None, updateCache = true)
      case "copy" :: local :: dest :: rest =>
        parseCopy(rest, local, dest, None, "", "", 0)
      case "write-file" :: dest :: rest =>
        parseWriteFile(rest, dest, None, None, None, "", "", 0)
      case "network-apply" :: rest => parseNetworkApply(rest, None, 60)
      case "deploy-agent" :: rest  =>
        parseDeployAgent(
          rest,
          None,
          "/tmp/orphera-agent.deb",
          None,
          false,
          false,
          None
        )
      case "bootstrap" :: rest =>
        parseBootstrap(
          rest,
          None,
          None,
          "root",
          None,
          "/tmp/orphera-agent.deb"
        )
      case "issue-certs" :: rest =>
        parseIssueCerts(rest, None, "root", None)
      case "issue-policy" :: rest =>
        parseIssuePolicy(rest, Command.IssuePolicy(None, "root", None))
      case "policy-info" :: rest =>
        parseIssuePolicy(
          rest,
          Command.IssuePolicy(None, "root", None, check = true)
        )
      case "teardown" :: rest =>
        parseTeardown(rest, Nil, "root", None, purge = false, confirmed = false)
      case "fetch" :: remote :: rest => parseFetch(rest, remote, ".", None)
      case "facts" :: rest           => parseFacts(rest, None)
      case "apply" :: path :: rest   =>
        parseApplyFlags(
          rest,
          Command.Apply(
            path,
            check = false,
            nodes = None,
            stopOnFailure = false
          )
        )
      case "playbook" :: path :: rest =>
        parsePlaybookFlags(rest, resume = false, config = None).map {
          case (resume, config) => Command.RunPlaybook(path, resume, config)
        }
      case "version" :: rest     => parseVersion(rest, None)
      case "whoami" :: rest      => parseWhoami(rest, None)
      case "cert-info" :: rest   => parseCertInfo(rest, None)
      case "uptime" :: rest      => parseUptime(rest, None)
      case "thread-info" :: rest =>
        parseThreads(rest, None, detail = false, resetPeak = false)
      case "shutdown" :: rest =>
        parseShutdown(rest, None, 5, confirmed = false)
      case "reboot" :: rest =>
        parseReboot(rest, None, 5, waitForReturn = false, 300)
      case "cluster-playbook" :: rest =>
        // One or more paths, all before any flag — `--resume`/`--config`
        // only make sense once, applied to the whole sequence, not
        // interleaved per-path, so paths.takeWhile/dropWhile on "starts
        // with --" is enough: no path is ever expected to itself start
        // with "--".
        val paths = rest.takeWhile(!_.startsWith("--"))
        val flagArgs = rest.drop(paths.length)
        val unknownStep =
          paths.find(p => p.startsWith("@") && !builtinSteps.contains(p))
        if paths.isEmpty then
          Left("cluster-playbook requires at least one playbook path")
        else
          unknownStep match
            case Some(bad) =>
              Left(
                s"Unknown step '$bad' (the built-in step is $BootstrapStep)"
              )
            case None =>
              parseClusterPlaybookFlags(flagArgs, ClusterFlags()).map { f =>
                Command.RunClusterPlaybook(
                  paths,
                  f.resume,
                  f.configs,
                  f.parallel,
                  f.quiet,
                  f.bootstrap
                )
              }
      case "log-summary" :: Nil =>
        Left(
          "log-summary requires a target: a .jsonl file path, or a playbook name (finds its most recent run)"
        )
      case "log-summary" :: target :: rest =>
        parseLogSummary(rest, target)
      case "pipeline" :: rest                => parsePipeline(rest)
      case "audit-log" :: rest               => parseAuditLog(rest, 20, false)
      case "help" :: _ | "--help" :: _ | Nil => Right(Command.Help)
      case "run" :: rest       => parseRunCommand(rest, Nil, None, 60, false)
      case "run-local" :: rest =>
        takeNodes(rest, Nil, None).flatMap { (others, nodes) =>
          parseRunLocal(others, Command.RunLocal(Nil, nodes), false)
        }
      case other => Left(s"Unknown command: ${other.headOption.getOrElse("")}")

  /** Shared flag parser for `playbook`/`cluster-playbook`. Kept separate rather
    * than inlined since both commands need identical handling — see
    * `Command.RunPlaybook`/`RunClusterPlaybook` for what `resume`
    * (checkpoint-based restart skipping, `Checkpoint.scala`) and `config`
    * (ORPHERA_CONFIG hand-off, `ConfigYaml.scala`) do.
    */
  private def parseApplyFlags(
      args: List[String],
      acc: Command.Apply
  ): Either[String, Command] =
    args match
      case Nil               => Right(acc)
      case "--check" :: rest => parseApplyFlags(rest, acc.copy(check = true))
      case "--stop-on-failure" :: rest =>
        parseApplyFlags(rest, acc.copy(stopOnFailure = true))
      case "--nodes" :: value :: rest =>
        parseApplyFlags(
          rest,
          acc.copy(nodes =
            Some(value.split(",").toList.map(_.trim).filter(_.nonEmpty))
          )
        )
      case other :: _ =>
        Left(
          s"Unknown argument to apply: $other (expected --check, --nodes, --node-groups, --stop-on-failure)"
        )

  private def parsePlaybookFlags(
      args: List[String],
      resume: Boolean,
      config: Option[String]
  ): Either[String, (Boolean, Option[String])] =
    args match
      case Nil                => Right((resume, config))
      case "--resume" :: rest =>
        parsePlaybookFlags(rest, resume = true, config)
      case "--config" :: path :: rest =>
        parsePlaybookFlags(rest, resume, config = Some(path))
      case "--config" :: Nil =>
        Left("--config requires a path")
      case other :: _ =>
        Left(
          s"Unknown argument: $other (expected at most --resume and/or --config <path>)"
        )

  /** Flag parser for `cluster-playbook`: `playbook`'s `--resume`, plus
    *   - `--config <path> [<path> ...]`: one or more files (values run up to
    *     the next `--flag`, so a shell glob like `config/tst*.yaml` works; a
    *     comma-separated list and repeating the flag work too),
    *   - `--parallel <n>`: how many configs to run at once,
    *   - `--quiet`: terse terminal output for a multi-config run,
    *   - `--ssh-user`, `--ssh-key`, `--agent`, `--forget-host-key`: how the
    *     `@bootstrap` step connects and which agent package it installs (the
    *     same options, and defaults, as `orphera bootstrap`).
    */
  /** Verbs that may be a `pipeline` step: the ones that act on nodes and take
    * `--nodes`. (`playbook`/`cluster-playbook`, `bootstrap`/`teardown` and the
    * read-only reporting commands are not.)
    */
  val pipelineVerbs: Set[String] = Set(
    "install",
    "remove",
    "autoremove",
    "dist-upgrade",
    "copy",
    "write-file",
    "network-apply",
    "deploy-agent",
    "run",
    "fetch",
    "facts",
    "version",
    "uptime",
    "thread-info",
    "reboot",
    "shutdown"
  )

  /** Splits one pipeline step into words, shell style: whitespace separates,
    * single or double quotes group (and are removed). No escapes.
    */
  def splitStep(step: String): Either[String, List[String]] =
    val out = scala.collection.mutable.ListBuffer.empty[String]
    val cur = new StringBuilder
    var quote: Option[Char] = None
    var inToken = false
    step.foreach { c =>
      quote match
        case Some(q) =>
          if c == q then quote = None
          else
            cur.append(c)
            ()
        case None =>
          if c == '"' || c == '\'' then
            quote = Some(c)
            inToken = true
          else if c.isWhitespace then
            if inToken then
              out += cur.toString
              cur.clear()
              inToken = false
          else
            cur.append(c)
            inToken = true
    }
    if quote.isDefined then Left(s"Unterminated quote in pipeline step: $step")
    else
      if inToken then out += cur.toString
      Right(out.toList)

  /** The full argument list that runs `step` against one `node`: the step's own
    * words plus `--nodes <node>`. Left if the step is empty, is not a pipeline
    * verb, names its own targets, or does not parse as that verb.
    */
  def stepArgs(step: String, node: String): Either[String, List[String]] =
    splitStep(step).flatMap { tokens =>
      tokens match
        case Nil => Left("Empty pipeline step")
        case verb :: _ if !pipelineVerbs.contains(verb) =>
          Left(
            s"'$verb' cannot be a pipeline step (allowed: ${pipelineVerbs.toList.sorted.mkString(", ")})"
          )
        case _
            if tokens.exists(t =>
              t == "--nodes" || t == "--node-groups" || t == "--exclude-nodes"
            ) =>
          Left(
            s"A pipeline step must not give its own --nodes/--node-groups/--exclude-nodes (the pipeline's targets apply): $step"
          )
        case _ =>
          val full = tokens ++ List("--nodes", node)
          parse(full).map(_ => full)
    }

  private def parsePipeline(args: List[String]): Either[String, Command] =
    @scala.annotation.tailrec
    def go(
        in: List[String],
        steps: List[String],
        nodes: Option[List[String]],
        parallel: Option[Int],
        quiet: Boolean
    ): Either[String, Command] =
      in match
        case Nil =>
          if steps.isEmpty then
            Left(
              "pipeline needs at least one step, e.g. pipeline --nodes tst0,tst1 \"install tree\" \"dist-upgrade\""
            )
          else if nodes.forall(_.isEmpty) then
            Left("pipeline needs --nodes or --node-groups (explicit targets)")
          else
            steps
              .foldLeft[Either[String, Unit]](Right(())) { (acc, step) =>
                acc.flatMap(_ => stepArgs(step, "probe").map(_ => ()))
              }
              .map(_ => Command.Pipeline(steps, nodes, parallel, quiet))
        case "--nodes" :: v :: tl =>
          go(
            tl,
            steps,
            Some(v.split(",").toList.map(_.trim).filter(_.nonEmpty)),
            parallel,
            quiet
          )
        case "--quiet" :: tl         => go(tl, steps, nodes, parallel, true)
        case "--parallel" :: n :: tl =>
          n.toIntOption.filter(_ > 0) match
            case Some(p) => go(tl, steps, nodes, Some(p), quiet)
            case None    => Left(s"Invalid --parallel value: $n")
        case flag :: _ if flag.startsWith("--") =>
          Left(s"Unknown argument to pipeline: $flag")
        case step :: tl => go(tl, steps :+ step, nodes, parallel, quiet)
    go(args, Nil, None, None, false)

  private def parseClusterPlaybookFlags(
      args: List[String],
      flags: ClusterFlags
  ): Either[String, ClusterFlags] =
    args match
      case Nil =>
        Right(flags.copy(configs = flags.configs.distinct))
      case "--resume" :: rest =>
        parseClusterPlaybookFlags(rest, flags.copy(resume = true))
      case "--quiet" :: rest =>
        parseClusterPlaybookFlags(rest, flags.copy(quiet = true))
      case "--forget-host-key" :: rest =>
        parseClusterPlaybookFlags(
          rest,
          flags.copy(bootstrap = flags.bootstrap.copy(forgetHostKey = true))
        )
      case "--config" :: rest =>
        val raw = rest.takeWhile(!_.startsWith("--"))
        val values =
          raw.flatMap(_.split(',').toList).map(_.trim).filter(_.nonEmpty)
        if values.isEmpty then Left("--config requires at least one path")
        else
          parseClusterPlaybookFlags(
            rest.drop(raw.length),
            flags.copy(configs = flags.configs ++ values)
          )
      case "--parallel" :: n :: rest =>
        n.toIntOption.filter(_ > 0) match
          case Some(v) =>
            parseClusterPlaybookFlags(rest, flags.copy(parallel = Some(v)))
          case None =>
            Left(s"--parallel requires a positive number, got '$n'")
      case "--ssh-user" :: user :: rest =>
        parseClusterPlaybookFlags(
          rest,
          flags.copy(bootstrap = flags.bootstrap.copy(sshUser = user))
        )
      case "--ssh-key" :: key :: rest =>
        parseClusterPlaybookFlags(
          rest,
          flags.copy(bootstrap = flags.bootstrap.copy(sshKeyPath = Some(key)))
        )
      case ("--agent" | "--file") :: file :: rest =>
        parseClusterPlaybookFlags(
          rest,
          flags.copy(bootstrap = flags.bootstrap.copy(file = Some(file)))
        )
      case flag :: Nil
          if List("--parallel", "--ssh-user", "--ssh-key", "--agent", "--file")
            .contains(flag) =>
        Left(s"$flag requires a value")
      case other :: _ =>
        Left(
          s"Unknown argument: $other (expected --resume, --config <path> [<path> ...], --parallel <n>, --quiet, --ssh-user, --ssh-key, --agent and/or --forget-host-key)"
        )

  private def parseLogSummary(
      args: List[String],
      target: String
  ): Either[String, Command] =
    args match
      case Nil        => Right(Command.LogSummary(target))
      case other :: _ => Left(s"Unknown argument to log-summary: $other")

  private def parseAuditLog(
      args: List[String],
      limit: Int,
      full: Boolean
  ): Either[String, Command] =
    args match
      case Nil              => Right(Command.ShowAuditLog(limit, full))
      case "--full" :: rest => parseAuditLog(rest, limit, true)
      case "--limit" :: value :: rest =>
        scala.util.Try(value.toInt).toOption match
          case Some(parsed) if parsed > 0 => parseAuditLog(rest, parsed, full)
          case _ => Left(s"Invalid limit: $value (expected a positive integer)")
      case other :: _ =>
        Left(s"Unknown argument to audit-log: $other")

  private def parseInstall(
      args: List[String],
      packages: List[String],
      nodes: Option[List[String]],
      updateCache: Boolean
  ): Either[String, Command] =
    args match
      case Nil =>
        if packages.isEmpty then Left("install requires at least one package")
        else Right(Command.Install(packages, nodes, updateCache))
      case "--nodes" :: value :: rest =>
        parseInstall(
          rest,
          packages,
          Some(value.split(",").toList.map(_.trim)),
          updateCache
        )
      case "--update-cache" :: rest =>
        parseInstall(rest, packages, nodes, updateCache = true)
      case pkg :: rest =>
        parseInstall(rest, packages :+ pkg, nodes, updateCache)

  private def parseRemove(
      args: List[String],
      packages: List[String],
      nodes: Option[List[String]],
      purge: Boolean
  ): Either[String, Command] =
    args match
      case Nil =>
        if packages.isEmpty then Left("remove requires at least one package")
        else Right(Command.Remove(packages, nodes, purge))
      case "--nodes" :: value :: rest =>
        parseRemove(
          rest,
          packages,
          Some(value.split(",").toList.map(_.trim)),
          purge
        )
      case "--purge" :: rest =>
        parseRemove(rest, packages, nodes, purge = true)
      case pkg :: rest =>
        parseRemove(rest, packages :+ pkg, nodes, purge)

  private def parseAutoRemove(
      args: List[String],
      nodes: Option[List[String]],
      purge: Boolean
  ): Either[String, Command] =
    args match
      case Nil                        => Right(Command.AutoRemove(nodes, purge))
      case "--nodes" :: value :: rest =>
        parseAutoRemove(rest, Some(value.split(",").toList.map(_.trim)), purge)
      case "--purge" :: rest =>
        parseAutoRemove(rest, nodes, purge = true)
      case other :: _ =>
        Left(s"Unknown argument to autoremove: $other")

  // updateCache defaults to true here (unlike install's opt-in
  // --update-cache): a dist-upgrade against a stale index is rarely what
  // anyone wants, and Task.DistUpgrade defaults the same way.
  private def parseDistUpgrade(
      args: List[String],
      nodes: Option[List[String]],
      updateCache: Boolean
  ): Either[String, Command] =
    args match
      case Nil => Right(Command.DistUpgrade(nodes, updateCache))
      case "--nodes" :: value :: rest =>
        parseDistUpgrade(
          rest,
          Some(value.split(",").toList.map(_.trim)),
          updateCache
        )
      case "--no-update-cache" :: rest =>
        parseDistUpgrade(rest, nodes, updateCache = false)
      case other :: _ =>
        Left(s"Unknown argument to dist-upgrade: $other")

  private def parseCopy(
      args: List[String],
      local: String,
      dest: String,
      nodes: Option[List[String]],
      owner: String,
      group: String,
      mode: Int
  ): Either[String, Command] =
    args match
      case Nil => Right(Command.Copy(local, dest, nodes, owner, group, mode))
      case "--nodes" :: value :: rest =>
        parseCopy(
          rest,
          local,
          dest,
          Some(value.split(",").toList.map(_.trim)),
          owner,
          group,
          mode
        )
      case "--owner" :: value :: rest =>
        parseCopy(rest, local, dest, nodes, value, group, mode)
      case "--group" :: value :: rest =>
        parseCopy(rest, local, dest, nodes, owner, value, mode)
      case "--mode" :: value :: rest =>
        scala.util.Try(Integer.parseInt(value, 8)).toOption match
          case Some(parsed) =>
            parseCopy(rest, local, dest, nodes, owner, group, parsed)
          case None => Left(s"Invalid mode: $value (expected octal, e.g. 0644)")
      case other :: _ =>
        Left(s"Unknown argument to copy: $other")

  private def parseWriteFile(
      args: List[String],
      dest: String,
      contentLiteral: Option[String],
      contentFile: Option[String],
      nodes: Option[List[String]],
      owner: String,
      group: String,
      mode: Int
  ): Either[String, Command] =
    args match
      case Nil =>
        (contentLiteral, contentFile) match
          case (Some(_), Some(_)) =>
            Left("write-file: pass only one of --content or --content-file")
          case (Some(literal), None) =>
            Right(
              Command.WriteFile(dest, Left(literal), nodes, owner, group, mode)
            )
          case (None, Some(path)) =>
            Right(
              Command.WriteFile(dest, Right(path), nodes, owner, group, mode)
            )
          case (None, None) =>
            Left(
              "write-file requires --content <string> or --content-file <path>"
            )
      case "--content" :: value :: rest =>
        parseWriteFile(
          rest,
          dest,
          Some(value),
          contentFile,
          nodes,
          owner,
          group,
          mode
        )
      case "--content-file" :: value :: rest =>
        parseWriteFile(
          rest,
          dest,
          contentLiteral,
          Some(value),
          nodes,
          owner,
          group,
          mode
        )
      case "--owner" :: value :: rest =>
        parseWriteFile(
          rest,
          dest,
          contentLiteral,
          contentFile,
          nodes,
          value,
          group,
          mode
        )
      case "--group" :: value :: rest =>
        parseWriteFile(
          rest,
          dest,
          contentLiteral,
          contentFile,
          nodes,
          owner,
          value,
          mode
        )
      case "--mode" :: value :: rest =>
        scala.util.Try(Integer.parseInt(value, 8)).toOption match
          case Some(parsed) =>
            parseWriteFile(
              rest,
              dest,
              contentLiteral,
              contentFile,
              nodes,
              owner,
              group,
              parsed
            )
          case None => Left(s"Invalid mode: $value (expected octal, e.g. 0644)")
      case "--nodes" :: value :: rest =>
        parseWriteFile(
          rest,
          dest,
          contentLiteral,
          contentFile,
          Some(value.split(",").toList.map(_.trim)),
          owner,
          group,
          mode
        )
      case other :: _ =>
        Left(s"Unknown argument to write-file: $other")

  private def parseNetworkApply(
      args: List[String],
      nodes: Option[List[String]],
      timeoutSeconds: Int
  ): Either[String, Command] =
    args match
      case Nil => Right(Command.NetworkApply(nodes, timeoutSeconds))
      case "--nodes" :: value :: rest =>
        parseNetworkApply(
          rest,
          Some(value.split(",").toList.map(_.trim)),
          timeoutSeconds
        )
      case "--timeout" :: value :: rest =>
        scala.util.Try(value.toInt).toOption match
          case Some(parsed) => parseNetworkApply(rest, nodes, parsed)
          case None         => Left(s"Invalid timeout: $value")
      case other :: _ =>
        Left(s"Unknown argument to network-apply: $other")

  private def parseDeployAgent(
      args: List[String],
      local: Option[String],
      remotePath: String,
      nodes: Option[List[String]],
      useScala: Boolean,
      force: Boolean,
      parallel: Option[Int]
  ): Either[String, Command] =
    args match
      case Nil if useScala && local.nonEmpty =>
        Left(
          "deploy-agent: --scala picks the Scala packages by itself; --agent names a file, so give one or the other"
        )
      case Nil =>
        Right(
          Command.DeployAgent(
            local,
            remotePath,
            nodes,
            useScala,
            force,
            parallel
          )
        )
      case ("--agent" | "--file") :: value :: rest =>
        parseDeployAgent(
          rest,
          Some(value),
          remotePath,
          nodes,
          useScala,
          force,
          parallel
        )
      case "--scala" :: rest =>
        parseDeployAgent(rest, local, remotePath, nodes, true, force, parallel)
      // The Go agent is the default now; --go is still accepted.
      case "--go" :: rest =>
        parseDeployAgent(
          rest,
          local,
          remotePath,
          nodes,
          useScala,
          force,
          parallel
        )
      case "--force" :: rest =>
        parseDeployAgent(
          rest,
          local,
          remotePath,
          nodes,
          useScala,
          true,
          parallel
        )
      case "--parallel" :: n :: rest =>
        n.toIntOption.filter(_ > 0) match
          case Some(p) =>
            parseDeployAgent(
              rest,
              local,
              remotePath,
              nodes,
              useScala,
              force,
              Some(p)
            )
          case None =>
            Left(s"--parallel requires a positive number, got '$n'")
      case "--remote-path" :: value :: rest =>
        parseDeployAgent(rest, local, value, nodes, useScala, force, parallel)
      case "--nodes" :: value :: rest =>
        parseDeployAgent(
          rest,
          local,
          remotePath,
          Some(value.split(",").toList.map(_.trim)),
          useScala,
          force,
          parallel
        )
      case other :: _ =>
        Left(s"Unknown argument to deploy-agent: $other")

  private def parseBootstrap(
      args: List[String],
      local: Option[String],
      nodes: Option[List[String]],
      sshUser: String,
      sshKeyPath: Option[String],
      remotePath: String,
      forgetHostKey: Boolean = false
  ): Either[String, Command] =
    args match
      case Nil =>
        Right(
          Command.Bootstrap(
            local,
            nodes,
            sshUser,
            sshKeyPath,
            remotePath,
            forgetHostKey
          )
        )
      case ("--agent" | "--file") :: value :: rest =>
        parseBootstrap(
          rest,
          Some(value),
          nodes,
          sshUser,
          sshKeyPath,
          remotePath,
          forgetHostKey
        )
      case "--nodes" :: value :: rest =>
        parseBootstrap(
          rest,
          local,
          Some(value.split(",").toList.map(_.trim)),
          sshUser,
          sshKeyPath,
          remotePath,
          forgetHostKey
        )
      case "--ssh-user" :: value :: rest =>
        parseBootstrap(
          rest,
          local,
          nodes,
          value,
          sshKeyPath,
          remotePath,
          forgetHostKey
        )
      case "--ssh-key" :: value :: rest =>
        parseBootstrap(
          rest,
          local,
          nodes,
          sshUser,
          Some(value),
          remotePath,
          forgetHostKey
        )
      case "--remote-path" :: value :: rest =>
        parseBootstrap(
          rest,
          local,
          nodes,
          sshUser,
          sshKeyPath,
          value,
          forgetHostKey
        )
      case "--forget-host-key" :: rest =>
        parseBootstrap(
          rest,
          local,
          nodes,
          sshUser,
          sshKeyPath,
          remotePath,
          true
        )
      case other :: _ =>
        Left(s"Unknown argument to bootstrap: $other")

  private def parseIssueCerts(
      args: List[String],
      nodes: Option[List[String]],
      sshUser: String,
      sshKeyPath: Option[String],
      clientAuth: Option[Boolean] = None
  ): Either[String, Command] =
    args match
      case Nil =>
        Right(Command.IssueCerts(nodes, sshUser, sshKeyPath, clientAuth))
      case "--nodes" :: value :: rest =>
        parseIssueCerts(
          rest,
          Some(value.split(",").toList.map(_.trim)),
          sshUser,
          sshKeyPath,
          clientAuth
        )
      case "--ssh-user" :: value :: rest =>
        parseIssueCerts(rest, nodes, value, sshKeyPath, clientAuth)
      case "--ssh-key" :: value :: rest =>
        parseIssueCerts(rest, nodes, sshUser, Some(value), clientAuth)
      case "--client-auth" :: rest =>
        if clientAuth.contains(false) then
          Left("--client-auth and --no-client-auth cannot both be given")
        else parseIssueCerts(rest, nodes, sshUser, sshKeyPath, Some(true))
      case "--no-client-auth" :: rest =>
        if clientAuth.contains(true) then
          Left("--client-auth and --no-client-auth cannot both be given")
        else parseIssueCerts(rest, nodes, sshUser, sshKeyPath, Some(false))
      case other :: _ =>
        Left(s"Unknown argument to issue-certs: $other")

  private def parseIssuePolicy(
      args: List[String],
      acc: Command.IssuePolicy
  ): Either[String, Command] =
    args match
      case Nil =>
        if acc.check && (acc.remove || acc.dryRun) then
          Left("policy-info changes nothing; it takes no --remove or --dry-run")
        else if acc.remove && acc.dryRun then
          Left("--remove and --dry-run cannot both be given")
        else if acc.remove && acc.policyFile.nonEmpty then
          Left("--remove and --policy cannot both be given")
        else Right(acc)
      case "--nodes" :: value :: rest =>
        parseIssuePolicy(
          rest,
          acc.copy(nodes = Some(value.split(",").toList.map(_.trim)))
        )
      case "--ssh-user" :: value :: rest =>
        parseIssuePolicy(rest, acc.copy(sshUser = value))
      case "--ssh-key" :: value :: rest =>
        parseIssuePolicy(rest, acc.copy(sshKeyPath = Some(value)))
      case "--policy" :: value :: rest =>
        parseIssuePolicy(rest, acc.copy(policyFile = Some(value)))
      case "--remove" :: rest =>
        parseIssuePolicy(rest, acc.copy(remove = true))
      case "--dry-run" :: rest =>
        parseIssuePolicy(rest, acc.copy(dryRun = true))
      case other :: _ =>
        Left(
          s"Unknown argument to ${
              if acc.check then "policy-info" else "issue-policy"
            }: $other"
        )

  private def parseTeardown(
      args: List[String],
      nodes: List[String],
      sshUser: String,
      sshKeyPath: Option[String],
      purge: Boolean,
      confirmed: Boolean
  ): Either[String, Command] =
    args match
      case Nil =>
        if nodes.isEmpty then
          Left("teardown requires --nodes (no default — this is destructive)")
        else
          Right(Command.Teardown(nodes, sshUser, sshKeyPath, purge, confirmed))

      case "--nodes" :: value :: rest =>
        parseTeardown(
          rest,
          value.split(",").toList.map(_.trim),
          sshUser,
          sshKeyPath,
          purge,
          confirmed
        )

      case "--ssh-user" :: value :: rest =>
        parseTeardown(rest, nodes, value, sshKeyPath, purge, confirmed)

      case "--ssh-key" :: value :: rest =>
        parseTeardown(rest, nodes, sshUser, Some(value), purge, confirmed)

      case "--purge" :: rest =>
        parseTeardown(rest, nodes, sshUser, sshKeyPath, purge = true, confirmed)

      case "--yes" :: rest =>
        parseTeardown(rest, nodes, sshUser, sshKeyPath, purge, confirmed = true)

      case other :: _ =>
        Left(s"Unknown argument to teardown: $other")

  private def parseFetch(
      args: List[String],
      remote: String,
      localDir: String,
      nodes: Option[List[String]]
  ): Either[String, Command] =
    args match
      case Nil => Right(Command.Fetch(remote, localDir, nodes))
      case "--out" :: value :: rest =>
        parseFetch(rest, remote, value, nodes)
      case "--nodes" :: value :: rest =>
        parseFetch(
          rest,
          remote,
          localDir,
          Some(value.split(",").toList.map(_.trim))
        )
      case other :: _ =>
        Left(s"Unknown argument to fetch: $other")

  private def parseFacts(
      args: List[String],
      nodes: Option[List[String]]
  ): Either[String, Command] =
    args match
      case Nil                        => Right(Command.Facts(nodes))
      case "--nodes" :: value :: rest =>
        parseFacts(rest, Some(value.split(",").toList.map(_.trim)))
      case other :: _ =>
        Left(s"Unknown argument to facts: $other")

  private def parseReboot(
      args: List[String],
      nodes: Option[List[String]],
      delaySeconds: Int,
      waitForReturn: Boolean,
      waitTimeoutSeconds: Int
  ): Either[String, Command] =
    args match
      case Nil =>
        Right(
          Command.Reboot(nodes, delaySeconds, waitForReturn, waitTimeoutSeconds)
        )
      case "--nodes" :: value :: rest =>
        parseReboot(
          rest,
          Some(value.split(",").toList.map(_.trim)),
          delaySeconds,
          waitForReturn,
          waitTimeoutSeconds
        )
      case "--delay" :: value :: rest =>
        scala.util.Try(value.toInt).toOption match
          case Some(parsed) =>
            parseReboot(rest, nodes, parsed, waitForReturn, waitTimeoutSeconds)
          case None => Left(s"Invalid delay: $value")
      case "--wait" :: rest =>
        parseReboot(
          rest,
          nodes,
          delaySeconds,
          waitForReturn = true,
          waitTimeoutSeconds
        )
      case "--wait-timeout" :: value :: rest =>
        scala.util.Try(value.toInt).toOption match
          case Some(parsed) =>
            parseReboot(rest, nodes, delaySeconds, waitForReturn, parsed)
          case None => Left(s"Invalid wait-timeout: $value")
      case other :: _ =>
        Left(s"Unknown argument to reboot: $other")

  private def parseShutdown(
      args: List[String],
      nodes: Option[List[String]],
      delaySeconds: Int,
      confirmed: Boolean
  ): Either[String, Command] =
    args match
      case Nil =>
        Right(Command.Shutdown(nodes, delaySeconds, confirmed))
      case "--nodes" :: value :: rest =>
        parseShutdown(
          rest,
          Some(value.split(",").toList.map(_.trim)),
          delaySeconds,
          confirmed
        )
      case "--delay" :: value :: rest =>
        scala.util.Try(value.toInt).toOption match
          case Some(parsed) => parseShutdown(rest, nodes, parsed, confirmed)
          case None         => Left(s"Invalid delay: $value")
      case "--yes" :: rest =>
        parseShutdown(rest, nodes, delaySeconds, confirmed = true)
      case other :: _ =>
        Left(s"Unknown argument to shutdown: $other")

  private def parseVersion(
      args: List[String],
      nodes: Option[List[String]]
  ): Either[String, Command] =
    args match
      case Nil                        => Right(Command.Version(nodes))
      case "--nodes" :: value :: rest =>
        parseVersion(rest, Some(value.split(",").toList.map(_.trim)))
      case other :: _ =>
        Left(s"Unknown argument to version: $other")

  private def parseWhoami(
      args: List[String],
      nodes: Option[List[String]]
  ): Either[String, Command] =
    args match
      case Nil                        => Right(Command.Whoami(nodes))
      case "--nodes" :: value :: rest =>
        parseWhoami(rest, Some(value.split(",").toList.map(_.trim)))
      case other :: _ =>
        Left(s"Unknown argument to whoami: $other")

  private def parseCertInfo(
      args: List[String],
      nodes: Option[List[String]]
  ): Either[String, Command] =
    args match
      case Nil                        => Right(Command.CertInfo(nodes))
      case "--nodes" :: value :: rest =>
        parseCertInfo(rest, Some(value.split(",").toList.map(_.trim)))
      case other :: _ =>
        Left(s"Unknown argument to cert-info: $other")

  private def parseUptime(
      args: List[String],
      nodes: Option[List[String]]
  ): Either[String, Command] =
    args match
      case Nil                        => Right(Command.Uptime(nodes))
      case "--nodes" :: value :: rest =>
        parseUptime(rest, Some(value.split(",").toList.map(_.trim)))
      case other :: _ =>
        Left(s"Unknown argument to uptime: $other")

  private def parseThreads(
      args: List[String],
      nodes: Option[List[String]],
      detail: Boolean,
      resetPeak: Boolean
  ): Either[String, Command] =
    args match
      case Nil => Right(Command.Threads(nodes, detail, resetPeak))
      case "--nodes" :: value :: rest =>
        parseThreads(
          rest,
          Some(value.split(",").toList.map(_.trim)),
          detail,
          resetPeak
        )
      case "--detail" :: rest     => parseThreads(rest, nodes, true, resetPeak)
      case "--reset-peak" :: rest => parseThreads(rest, nodes, detail, true)
      case other :: _             =>
        Left(s"Unknown argument to thread-info: $other")

  private def parseRunCommand(
      args: List[String],
      command: List[String],
      nodes: Option[List[String]],
      timeoutSeconds: Int,
      quiet: Boolean
  ): Either[String, Command] =
    args match
      case Nil =>
        if command.isEmpty then Left("run requires a command")
        else Right(Command.RunCommand(command, nodes, timeoutSeconds, quiet))

      case "--nodes" :: value :: rest =>
        parseRunCommand(
          rest,
          command,
          Some(value.split(",").toList.map(_.trim)),
          timeoutSeconds,
          quiet
        )

      case "--timeout" :: value :: rest =>
        scala.util.Try(value.toInt).toOption match
          case Some(parsed) =>
            parseRunCommand(rest, command, nodes, parsed, quiet)
          case None => Left(s"Invalid timeout: $value")

      // Like --nodes and --timeout, recognised anywhere in the arguments, so
      // a command that itself needs a literal --quiet cannot be run this way.
      case "--quiet" :: rest =>
        parseRunCommand(rest, command, nodes, timeoutSeconds, true)

      case "--" :: rest =>
        parseRunCommand(rest, command, nodes, timeoutSeconds, quiet)

      case arg :: rest =>
        parseRunCommand(rest, command :+ arg, nodes, timeoutSeconds, quiet)

  /** Takes every `--nodes <list>` out of `args`, wherever it is (the node
    * selection puts its result at the end, after the command), and returns the
    * other arguments and the nodes (None when there was none).
    */
  @scala.annotation.tailrec
  private def takeNodes(
      args: List[String],
      kept: List[String],
      nodes: Option[List[String]]
  ): Either[String, (List[String], Option[List[String]])] =
    args match
      case Nil                    => Right((kept, nodes))
      case "--nodes" :: Nil       => Left("--nodes needs a value")
      case "--nodes" :: v :: rest =>
        val names = v.split(",").toList.map(_.trim).filter(_.nonEmpty)
        takeNodes(rest, kept, Some(nodes.getOrElse(Nil) ++ names))
      case other :: rest => takeNodes(rest, kept :+ other, nodes)

  /** `run-local [--nodes a,b] [--parallel N] [--continue] [--timeout S] [--]
    * <command> [args...]`. The options are recognised before the command
    * starts; the command is the first word that is not an option, or what
    * follows `--`, and everything after it is the command's own (so its own
    * `--timeout` stays its own). `--nodes` (and the node selection's
    * `--node-groups` and `--exclude-nodes`) is read anywhere, as for `run`.
    */
  private def parseRunLocal(
      args: List[String],
      acc: Command.RunLocal,
      commandStarted: Boolean
  ): Either[String, Command] =
    def positive(flag: String, v: String): Either[String, Int] =
      v.toIntOption.filter(_ > 0).toRight(s"$flag needs a positive number: $v")
    args match
      case Nil =>
        if acc.command.isEmpty then
          Left(
            "run-local requires a command, e.g. run-local --node-groups prod -- ping -c1 {ip}"
          )
        else Right(acc)
      case _ if commandStarted =>
        parseRunLocal(
          Nil,
          acc.copy(command = acc.command ++ args),
          true
        )
      case "--parallel" :: v :: rest =>
        positive("--parallel", v).flatMap(n =>
          parseRunLocal(rest, acc.copy(parallel = n), false)
        )
      case "--timeout" :: v :: rest =>
        positive("--timeout", v).flatMap(n =>
          parseRunLocal(rest, acc.copy(timeoutSeconds = n), false)
        )
      case "--continue" :: rest =>
        parseRunLocal(rest, acc.copy(continueOnError = true), false)
      case "--" :: rest =>
        parseRunLocal(rest, acc, true)
      case flag :: Nil if flag == "--parallel" || flag == "--timeout" =>
        Left(s"$flag needs a value")
      case word :: rest =>
        parseRunLocal(
          Nil,
          acc.copy(command = acc.command ++ (word :: rest)),
          true
        )

  val usage: String =
    """orphera-orchestrator - test CLI for the Orphera agent protocol
      |
      |Usage: orphera [-I <inventory>] [-c <config-dir>] [-m <manifests>] <command> [args...]
      |  -I, --inventory <uri>   where the inventory is: a path or a URI such as
      |                          file:///etc/orphera/inventory.yaml
      |                          (default $ORPHERA_INVENTORY, else inventory.yaml)
      |  -c, --config-dir <uri>  where the per-VM config files are; `--config tst0`
      |                          then means <config-dir>/tst0.yaml
      |                          (default $ORPHERA_CONFIG_DIR, else config)
      |                          mariadb://<user>@<host>/<database>/inventory (or
      |                          .../config) reads the database, read-only
      |  -m, --manifests <dir>   where the playbooks are: a playbook given as a bare file
      |                          name (etcd_cluster.scala) is looked for there first; a path
      |                          (manifests/etcd_cluster.scala) is used as it is
      |                          (default $ORPHERA_MANIFESTS, else manifests)
      |  These go before the command.
      |
      |Targeting: every command taking --nodes also takes
      |  --node-groups g1,g2   (groups from inventory.yaml; union with --nodes)
      |  --exclude-nodes a,b   (takes nodes out of what --nodes/--node-groups selected,
      |                         or out of all nodes for a command that defaults to all,
      |                         such as deploy-agent; names must be in the selection)
      |  --retries N           (the commands that change a node: install, remove, autoremove,
      |  --retry-delay S        dist-upgrade, copy, write-file, network-apply, reboot, run)
      |                        tries a node where the command failed up to N more times,
      |                        S seconds (default 5) before the first retry, doubling
      |                        after, at most 300
      |
      |Usage:
      |  install           <package> [<package> ...] [--nodes host1,host2] [--update-cache]
      |  remove            <package> [<package> ...] [--nodes host1,host2] [--purge]
      |  autoremove        [--nodes host1,host2] [--purge]
      |  dist-upgrade      [--nodes host1,host2] [--no-update-cache]
      |                    — apt-get update (skip with --no-update-cache), then dist-upgrade,
      |                      keeping existing config files; follow with autoremove
      |  copy              <local-path> <remote-path> [--owner user] [--group grp] [--mode 0644] [--nodes host1,host2]
      |  write-file        <remote-path> (--content <string> | --content-file <local-path>)
      |                    [--owner user] [--group grp] [--mode 0644] [--nodes host1,host2]
      |                    — writes a literal string straight to a file on the agent, no
      |                      local source file required first unlike copy (--content-file
      |                      is for when the string is awkward to pass inline, e.g.
      |                      multi-line; it still reads that file and sends its bytes,
      |                      same as copy, just under this command's own flags)
      |  network-apply     [--nodes host1,host2] [--timeout 60]
      |  deploy-agent      [--agent <local.deb|.rpm> | --scala] [--force] [--parallel 8] [--remote-path /tmp/orphera-agent.deb] [--nodes host1,host2]
      |                    — installs only the orphera-agent package (verified against
      |                      its control metadata, refused otherwise). Without --agent
      |                      it uses the Go agent: the newest package built by
      |                      `make deb` / `make rpm` in agent-go/ (run from the
      |                      repository directory). --scala uses the Scala agent's
      |                      newest orphera-agent_*.deb / .rpm in the current
      |                      directory instead. A node already
      |                      running the package's version is skipped unless --force;
      |                      at most --parallel (default 8) nodes are sent the package
      |                      at a time
      |  bootstrap         [--agent <local.deb|.rpm>] --nodes host1,host2 [--ssh-user root] [--ssh-key ~/.ssh/id_ed25519] [--remote-path /tmp/x.deb] [--forget-host-key]
      |                    — same package check and default (the Go agent) as
      |                      deploy-agent; also issues the node its own certificate (as issue-certs)
      |                      and sets its ORPHERA_TOKEN
      |  issue-certs       [--nodes host1,host2] [--ssh-user root] [--ssh-key ~/.ssh/id_ed25519]
      |                    [--client-auth | --no-client-auth]
      |                    — gives each node a TLS certificate of its own, signed by
      |                      certs/ca.key; the key is generated on the node and never
      |                      leaves it. Restarts the agent; a failure changes nothing.
      |                      --client-auth also puts certs/ca.crt on the node, after which
      |                      its agent accepts only callers with a client certificate
      |                      from that CA (mutual TLS; see issue-client-cert);
      |                      --no-client-auth takes it off again
      |  issue-policy      [--nodes host1,host2] [--policy access.yaml] [--dry-run | --remove]
      |                    [--ssh-user root] [--ssh-key ~/.ssh/id_ed25519]
      |                    — puts what each role may do (access.yaml, beside the inventory) on each node
      |                      as /etc/orphera-agent/policy, over SSH. The agent then allows
      |                      each call only to a role that may make it, by the role in the
      |                      caller's client certificate (issue-client-cert --operator
      |                      --role); the node must already require client certificates
      |                      (issue-certs --client-auth) and run an agent that applies a
      |                      policy. --dry-run prints each node's policy and changes
      |                      nothing; --remove takes the policy off (every call allowed again)
      |  policy-info       [--nodes host1,host2] [--policy access.yaml]
      |                    [--ssh-user root] [--ssh-key ~/.ssh/id_ed25519]
      |                    — reads the policy each node holds, over SSH, and says whether it is
      |                      the one access.yaml gives that node, so a node left on an older
      |                      policy shows. Changes nothing; exit 1 if any node differs
      |  issue-client-cert [--days 825] [--force]
      |                    [--operator <name> --role <role>]
      |                    — makes this orchestrator's client certificate, certs/client.crt
      |                      and client.key, signed by certs/ca.key; orphera presents it to
      |                      every agent. Needed before issue-certs --client-auth
      |  teardown          --nodes host1,host2 --yes [--purge] [--ssh-user root] [--ssh-key ~/.ssh/id_ed25519]
      |  apply             <file.scala | file.yaml> [--nodes host1,host2] [--check] [--stop-on-failure]
      |                    — a declarative description (OrpheraApply, or YAML): each resource is
      |                      read, compared and changed only where it differs; --check
      |                      changes nothing and shows what would change, with diffs
      |  playbook          <file.yaml | file.scala | compiled-name> [--resume] [--config <path>]
      |                    — .scala files are compiled at run time; --resume skips
      |                      tasks already completed in a previous run (per
      |                      .orphera-state/ checkpoint); --config points at a
      |                      kttb-virt-ansible-style per-VM YAML config file (e.g.
      |                      hypervisor/memory/cpu/nic0.*) that a .scala script can
      |                      read via ConfigYaml.fromEnv() — ignored by .yaml/
      |                      compiled playbooks, which have no way to read it
      |  cluster-playbook  <file.yaml | file.scala | @bootstrap> [<file2> ...] [--resume] [--config <path> [<path> ...]] [--parallel <n>] [--quiet]
      |                      [--ssh-user root] [--ssh-key ~/.ssh/id_ed25519] [--agent <local.deb>] [--forget-host-key]
      |                    — same --resume/--config semantics, per stage/task/node;
      |                      one or more files run in order, stopping at the first failure.
      |                      Several --config files (e.g. config/tst*.yaml) run the whole
      |                      sequence once per config, the configs in parallel (--parallel,
      |                      default 4): .scala playbooks only; output is prefixed [config],
      |                      saved to .orphera-build-logs/<time>/<config>.log, and ends with a
      |                      summary; a failure stops that config only. --quiet shows only
      |                      stage headers and failures on the terminal. The step
      |                      @bootstrap (not a file) installs the agent on the config's
      |                      hostname node over SSH, as `bootstrap` does (the last four
      |                      options are its), so a chain can build a VM and then use it
      |  run-local         [--nodes a,b] [--parallel <n>] [--continue] [--timeout <s>] [--] <command> [args...]
      |                    run a command here, on the orchestrator, once per node; {node} {host} {ip} in the
      |                    arguments (and ORPHERA_NODE/HOST/IP in the environment) are that node's
      |  pipeline          <step> [<step> ...] --nodes host1,host2 [--parallel <n>] [--quiet]
      |                    — each <step> is one quoted verb line, e.g. "install tree" or
      |                      "reboot --wait"; every node runs the steps in order, the nodes
      |                      in parallel (default 4 at a time); a failed step stops that
      |                      node only. Output is prefixed [node] and saved to
      |                      .orphera-build-logs/<time>/<node>.log, with a summary at the end
      |  run               <command...> [--nodes host1,host2] [--timeout 60] [--quiet]
      |                    — run an arbitrary command, capturing stdout/stderr;
      |                      --quiet prints only the command's output (a failure still
      |                      prints its exit line and sets the exit code)
      |  fetch             <remote-path> [--out ./local-dir] [--nodes host1,host2]
      |  facts             [--nodes host1,host2]
      |  reboot            [--nodes host1,host2] [--delay 5] [--wait] [--wait-timeout 300]
      |  shutdown          --nodes host1,host2 --yes [--delay 5]
      |                    — powers the host OFF (not reboot); needs explicit targets and
      |                      --yes, and there is no remote way to power it back on;
      |                      skips nodes with never-reboot set in the inventory
      |  version           [--nodes host1,host2]
      |  whoami            [--nodes host1,host2]
      |                    — who each agent takes you to be (certificate, Kerberos ticket,
      |                      groups, roles) and whether it would allow a call, in its own
      |                      words; works when the call is refused too (agents 0.1.240+)
      |  uptime            [--nodes host1,host2]
      |  thread-info       [--nodes host1,host2] [--detail] [--reset-peak]
      |                    — how many threads each agent process has (java threads, the
      |                      highest number since it started, cpus, memory); --detail adds
      |                      the thread states and the threads by name; --reset-peak starts
      |                      the peak again after reading it, to measure one piece of work
      |  cert-info         [--nodes host1,host2]
      |                    — the TLS certificate each agent presents: per-node or
      |                      wildcard, the names it covers, whether it names the host
      |                      and is signed by certs/ca.crt, expiry, serial, fingerprint
      |  log-summary       <playbook-name | file.jsonl>
      |                    — summarizes a run's .orphera-logs/*.jsonl output as a
      |                      table (latest run for that playbook, if a name is given)
      |  audit-log         [--limit 20] [--full]
      |                    — lists recent mutating-command invocations from
      |                      .orphera-audit/audit.jsonl (command, nodes, outcome,
      |                      duration); node lists and details are cut
      |                      short unless --full; see log-summary for one
      |                      playbook run's task-level detail
      |  nodes             [--nodes a,b] [--node-groups g1,g2] [--exclude-nodes x,y]
      |                    — prints the node names the selection stands for, one per
      |                      line (every node when none is given); `nodes --groups`
      |                      prints each group and its members; read-only, nothing
      |                      is sent to a node
      |  show-config       <name>...
      |                    — prints each VM config as orphera reads it, from the
      |                      -c / ORPHERA_CONFIG_DIR location (files or mariadb://);
      |                      read-only, nothing is sent to a node
      |  validate-schemas  [--schemas <dir>] [<config-file>...]
      |                    — checks the inventory and the config files against the
      |                      JSON schemas, then the rules a schema cannot state
      |                      (unique names, group members, hypervisors, addresses);
      |                      read-only, nothing is sent to a node
      |  db                load [--replace] | export --from mariadb://... [--out DIR]
      |                    [--compare] — the inventory and configs in MariaDB: `load`
      |                      writes the files as SQL on standard output, `export` reads
      |                      the database (SELECT only) and writes or compares it;
      |                      nothing is sent to a node (docs/MARIADB.md)
      |  ironic-configdrive <vm> [--ssh-key FILE] — the configdrive (JSON) of a VM built
      |                      through Ironic, for its deploy (docs/IRONIC-DESIGN.md)
      |  bmc-port          list | port <vm> | allocate <vm> | release <vm> | move <vm> <hv>
      |                    | check | import <hv> — the VirtualBMC port table of each
      |                      hypervisor (<config-dir>/bmc-ports/); changes the files for
      |                      you to commit; check and import ask VirtualBMC through
      |                      orphera run (docs/IRONIC-DESIGN.md, section 5a)
      |  zfs-backup-sets   [--pool P] [--keep N] [-v] [--delete [--yes]] [--input FILE]
      |                    — lists the KVM backup sets <pool>/kvm/<date>/<host> on this
      |                      machine's ZFS pools and marks all but the newest N as OLDER;
      |                      --delete shows what destroying those would do, --yes does it
      |                      (the newest set of each host is always kept); runs zfs here,
      |                      nothing is sent to a node
      |  slim-catalogue    <dump.json> <out.json>
      |                    — shrinks an oslo-config-generator JSON dump to what the
      |                      catalogue loader reads (drops the help text); reads and
      |                      writes files here, nothing is sent to a node
      |  init-ca           [--days 3650] [--name "Orphera CA"]
      |                    — makes the certificate authority (ca.crt, ca.key) in
      |                      ORPHERA_CERTS_DIR that signs each node's certificate,
      |                      as 'make certs' does; refuses if one is already there;
      |                      runs on this machine only, nothing is sent to a node
      |  os10              <command> <switch> ...
      |                    — reads and changes a Dell OS10 switch through its RESTCONF API
      |                      (interfaces, vlans, port, set-mtu, vlan-add, save ...; run
      |                      `orphera os10 --help`); runs on this machine only
      |  ilo               <status|on|off|shutdown|reset|soft-reset> <ilo>...
      |                    — power control of HPE ProLiant servers through the iLO
      |                      (Redfish, or the HP REST API on older iLO 4 firmware; run
      |                      `orphera ilo --help`); runs on this machine only
      |  secrets           init | list | generate <name> | set <name> | get <name> | rm <name> | recipients | rekey | agent
      |                    — the encrypted store of passwords and keys that playbooks
      |                      use (~/.config/orphera/secrets.age); runs on this machine
      |                      only, nothing is sent to a node
      |
      |Examples:
      |  install curl vim
      |  remove nginx --purge --nodes web1
      |  autoremove --purge
      |  dist-upgrade --nodes tst0,tst1
      |  dist-upgrade --node-groups mons
      |  nodes --node-groups k8s-workers --exclude-nodes tst39
      |  pipeline "install tree" "dist-upgrade" "reboot --wait" --node-groups mons
      |  run-local --node-groups prod -- ping -c1 {ip}
      |  copy /tmp/test.txt /etc/orphera-test.txt --owner root --group root --mode 0644
      |  write-file /etc/motd --content "Welcome to tst0" --nodes tst0
      |  network-apply --nodes web1 --timeout 90
      |  cluster-playbook manifests/cephadm_add_osds.scala --resume
      |  cluster-playbook manifests/etcd_teardown.scala manifests/etcd_cluster.scala
      |  cluster-playbook manifests/kvm_zfs_vm_provision.scala --config config/testvm0-config.yml
      |  log-summary cephadm-add-osds
      |""".stripMargin
