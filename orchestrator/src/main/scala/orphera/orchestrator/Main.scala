// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.nio.file.Paths

import cats.effect.*
import cats.syntax.all.*

object Main extends IOApp:

  def run(args: List[String]): IO[ExitCode] =
    // The global options (-I, -c, -m) come off first, before anything reads the
    // inventory, which is loaded the first time it is used.
    Locations.extract(args) match
      case Left(err) =>
        IO.println(s"Error: $err") >> IO.pure(ExitCode.Error)
      case Right((overrides, rest)) =>
        Locations.install(overrides)
        Locations.manifestsEnvError.filter(_ =>
          overrides.manifests.isEmpty
        ) match
          case Some(err) =>
            IO.println(s"Error: ORPHERA_MANIFESTS: $err") >>
              IO.pure(ExitCode.Error)
          case None =>
            dispatch(rest).handleErrorWith { err =>
              IO.println(s"Error: ${err.getMessage}") >>
                IO.pure(ExitCode.Error)
            }

  /** Entry point for every invocation. Auditable commands (see
    * AuditLog.isAuditable) get a start/end record in the audit trail wrapped
    * around dispatchCommand; everything else (read-only commands, a parse
    * failure) goes straight through. `args` gets parsed twice on the audited
    * path — once here just to classify the command, once more inside
    * dispatchCommand to actually run it — a deliberate trade: parsing is cheap
    * and pure, and this way dispatchCommand's existing, already-verified match
    * over every Command case needed no restructuring at all for this feature.
    */
  private def dispatch(args: List[String]): IO[ExitCode] =
    args match
      // Looked after before the command parser, so no Command case or audit
      // classification has to change for it (its usage is in the help text).
      case "show-config" :: rest =>
        IO.blocking(ShowConfig.run(rest))
          .map(code => if code == 0 then ExitCode.Success else ExitCode.Error)
      // Interruptible, not blocking: the agent waits on its socket until stopped, and the other commands
      // may wait on an agent for a PIN or a touch; with IO.blocking, Ctrl-C waited for them (IOApp waits for
      // a blocking call to finish).
      case "secrets" :: rest =>
        IO.interruptible(SecretsTool.run(rest))
          .map(code => if code == 0 then ExitCode.Success else ExitCode.Error)
      case "os10" :: rest =>
        IO.blocking(Os10Tool.run(rest))
          .map(code => if code == 0 then ExitCode.Success else ExitCode.Error)
      case "ilo" :: rest =>
        IO.blocking(IloTool.run(rest))
          .map(code => if code == 0 then ExitCode.Success else ExitCode.Error)
      case "db" :: rest =>
        IO.blocking(DbTool.run(rest))
          .map(code => if code == 0 then ExitCode.Success else ExitCode.Error)
      // Its exit code as it is: 2 for a usage error, as its help says.
      case "ironic-configdrive" :: rest =>
        IO.blocking(IronicConfigDrive.run(rest)).map(ExitCode(_))
      case "bmc-port" :: rest =>
        IO.blocking(BmcPortTool.run(rest)).map(ExitCode(_))
      case "zfs-backup-sets" :: rest =>
        IO.blocking(ZfsBackupSets.run(rest))
          .map(code => if code == 0 then ExitCode.Success else ExitCode.Error)
      case "slim-catalogue" :: rest =>
        IO.blocking(conf.SlimCatalogue.run(rest))
          .map(code => if code == 0 then ExitCode.Success else ExitCode.Error)
      case "validate-schemas" :: rest =>
        IO.blocking(ValidateSchemas.run(rest))
          .map(code => if code == 0 then ExitCode.Success else ExitCode.Error)
      case "nodes" :: rest =>
        IO.blocking(ListNodes.run(rest))
          .map(code => if code == 0 then ExitCode.Success else ExitCode.Error)
      case "init-ca" :: rest =>
        IO.blocking(CaInit.run(rest))
          .map(code => if code == 0 then ExitCode.Success else ExitCode.Error)
      case "issue-client-cert" :: rest =>
        IO.blocking(ClientCert.run(rest))
          .map(code => if code == 0 then ExitCode.Success else ExitCode.Error)
      case _ =>
        CurrentOperator.problem match
          case Some(why) =>
            IO.println(s"Error: $why") >> IO.pure(ExitCode.Error)
          case None =>
            val parsed = Cli.parse(args).toOption
            parsed.flatMap(AccessPolicy.early) match
              case Some(why) =>
                IO.println(s"Error: $why") >> IO.pure(ExitCode.Error)
              case None =>
                parsed.filter(AuditLog.isAuditable) match
                  case Some(command) => auditedRun(command, args)
                  case None          => dispatchCommand(args)

  private def auditedRun(command: Command, args: List[String]): IO[ExitCode] =
    for
      invocationId <- IO.delay(java.util.UUID.randomUUID().toString)
      startMs <- IO.delay(System.currentTimeMillis())
      _ <- AuditLog.recordStart(command, invocationId)
      // The end is recorded however the command finishes: with its own exit
      // code, by throwing (exit 1 and the message; Main.run still prints it),
      // or interrupted with Ctrl-C (exit 130). Before, only the first wrote an
      // end record, and the others were listed as still in progress for ever.
      exitCode <- dispatchCommand(args).guaranteeCase { outcome =>
        IO.delay(System.currentTimeMillis() - startMs).flatMap { took =>
          outcome match
            case Outcome.Succeeded(result) =>
              result.flatMap(code =>
                AuditLog.recordEnd(command, invocationId, code.code, took)
              )
            case Outcome.Errored(err) =>
              AuditLog.recordEnd(
                command,
                invocationId,
                1,
                took,
                Some(Option(err.getMessage).getOrElse(err.getClass.getName))
              )
            case Outcome.Canceled() =>
              AuditLog.recordEnd(
                command,
                invocationId,
                130,
                took,
                Some("interrupted")
              )
        }
      }
    yield exitCode

  /** `--config tst0` names a file of the config directory (-c), see
    * Locations.resolveConfig; a bare playbook file name is looked for in the
    * manifests directory (-m), see Locations.resolveManifest.
    */
  private def withResolvedConfigs(command: Command): Command =
    command match
      case a: Command.Apply =>
        a.copy(path = Locations.resolveManifest(a.path))
      case Command.RunPlaybook(source, resume, config) =>
        Command.RunPlaybook(
          Locations.resolveManifest(source),
          resume,
          config.map(Locations.resolveConfig)
        )
      case Command.RunClusterPlaybook(
            paths,
            resume,
            configs,
            parallel,
            quiet,
            bootstrap
          ) =>
        Command.RunClusterPlaybook(
          paths.map(Locations.resolveManifest(_)),
          resume,
          configs.map(Locations.resolveConfig),
          parallel,
          quiet,
          bootstrap
        )
      case other => other

  private def dispatchCommand(args: List[String]): IO[ExitCode] =
    // --retries/--retry-delay: parse has checked them and left them out of the
    // Command; read them here for the commands that run as a task.
    val retry = Cli.extractRetry(args).toOption.flatMap(_._1)

    def runAsTask(
        command: String,
        nodeNames: Option[List[String]],
        task: Task,
        quiet: Boolean = false
    ): IO[ExitCode] =
      runAsTaskOn(command, nodeNames, task, quiet, retry)

    def runOnNodes(
        command: String,
        targets: List[Node],
        task: Task
    ): IO[ExitCode] =
      runOnNodesWith(command, targets, task, quiet = false, retry)

    Cli.parse(args).map(withResolvedConfigs) match

      case Left(error) =>
        // The whole usage text only for an unknown command; for a bad
        // argument it would bury the one-line error.
        val hint =
          if error.startsWith("Unknown command") then IO.println(Cli.usage)
          else IO.println("Run 'orphera help' for usage.")
        IO.println(s"Error: $error") >> hint >> IO.pure(ExitCode.Error)

      case Right(Command.Help) =>
        IO.println(Cli.usage) >> IO.pure(ExitCode.Success)

      // The commands that change a node run as a playbook of one task, through
      // the same executor as playbooks (PlaybookRunner.runCommand).
      case Right(Command.Install(packages, nodeNames, updateCache)) =>
        runAsTask("install", nodeNames, Task.Install(packages, updateCache))

      case Right(Command.Remove(packages, nodeNames, purge)) =>
        runAsTask("remove", nodeNames, Task.Remove(packages, purge))

      case Right(Command.AutoRemove(nodeNames, purge)) =>
        runAsTask("autoremove", nodeNames, Task.AutoRemove(purge))

      case Right(Command.DistUpgrade(nodeNames, updateCache)) =>
        runAsTask("dist-upgrade", nodeNames, Task.DistUpgrade(updateCache))

      // The local path as given (made absolute, so it is never looked for
      // under ORPHERA_ROOT as a playbook's relative path is).
      case Right(Command.Copy(local, dest, nodeNames, owner, group, mode)) =>
        runAsTask(
          "copy",
          nodeNames,
          Task.Copy(absolute(local), dest, owner, group, mode)
        )

      case Right(
            Command.WriteFile(
              destPath,
              contentSource,
              nodeNames,
              owner,
              group,
              mode
            )
          ) =>
        contentSource match
          // --content: the text itself (sent as typed: no templating)
          case Left(literal) =>
            runAsTask(
              "write-file",
              nodeNames,
              Task.WriteFile(literal, destPath, owner, group, mode)
            )
          // --content-file: sent as it is, so any bytes, like `copy`; checked
          // here first so a bad path is one error, not one per node
          case Right(path) =>
            checkContentFile(path) match
              case Some(err) =>
                IO.println(s"Error: $err") >> IO.pure(ExitCode.Error)
              case None =>
                runAsTask(
                  "write-file",
                  nodeNames,
                  Task.Copy(absolute(path), destPath, owner, group, mode)
                )

      case Right(Command.NetworkApply(nodeNames, timeoutSeconds)) =>
        runAsTask("network-apply", nodeNames, Task.NetworkApply(timeoutSeconds))

      case Right(
            Command.DeployAgent(
              localOpt,
              remotePath,
              nodeNames,
              useScala,
              force,
              parallel
            )
          ) =>
        AgentPackages.resolve(localOpt, useScala = useScala) match
          case Left(err) =>
            IO.println(s"Error: $err") >> IO.pure(ExitCode.Error)
          case Right(packages) =>
            val targets = nodeNames match
              case Some(names) =>
                Inventory.all.filter(n => names.contains(n.name))
              case None => Inventory.all
            if targets.isEmpty then
              IO.println("No matching nodes found in inventory.") >> IO.pure(
                ExitCode.Error
              )
            else
              // Unlike withTargets (which always reports Success once
              // its action runs, whatever that action actually did),
              // this reflects Orchestrator.deployDeb's per-node version
              // confirmation in both the summary and the exit code —
              // closing the gap where `deploy-agent` exiting 0 only
              // ever meant "every install was launched," not "every
              // node actually finished upgrading."
              Orchestrator
                .deployAgent(
                  targets,
                  packages,
                  remotePath,
                  force = force,
                  parallel = parallel.getOrElse(8)
                )
                .flatMap { confirmed =>
                  val (ok, failed) =
                    targets.partition(n => confirmed.getOrElse(n.name, false))
                  IO.println(
                    s"${ok.size}/${targets.size} node(s) confirmed running the new version" +
                      (if failed.isEmpty then ""
                       else
                         s" — not confirmed: ${failed.map(_.name).mkString(", ")}")
                  ) >> IO.pure(if failed.isEmpty then ExitCode.Success
                  else ExitCode.Error)
                }

      case Right(
            Command.Bootstrap(
              localOpt,
              nodeNames,
              sshUser,
              sshKeyPath,
              remotePath,
              forgetHostKey
            )
          ) =>
        AgentPackages.resolve(localOpt) match
          case Left(err) =>
            IO.println(s"Error: $err") >> IO.pure(ExitCode.Error)
          case Right(packages) =>
            withTargets(nodeNames) { targets =>
              Orchestrator.bootstrapAgent(
                targets,
                packages,
                sshUser,
                sshKeyPath,
                remotePath,
                forgetHostKey
              )
            }

      case Right(
            Command.IssueCerts(nodeNames, sshUser, sshKeyPath, clientAuth)
          ) =>
        val targets = nodeNames match
          case Some(names) => Inventory.all.filter(n => names.contains(n.name))
          case None        => Inventory.all
        if targets.isEmpty then
          IO.println("No matching nodes found in inventory.") >> IO.pure(
            ExitCode.Error
          )
        else
          Orchestrator
            .issueNodeCerts(targets, sshUser, sshKeyPath, clientAuth)
            .map(allOk => if allOk then ExitCode.Success else ExitCode.Error)

      case Right(
            Command.IssuePolicy(
              nodeNames,
              sshUser,
              sshKeyPath,
              policyFile,
              remove,
              dryRun,
              check
            )
          ) =>
        val targets = nodeNames match
          case Some(names) => Inventory.all.filter(n => names.contains(n.name))
          case None        => Inventory.all
        if targets.isEmpty then
          IO.println("No matching nodes found in inventory.") >> IO.pure(
            ExitCode.Error
          )
        else if check then
          Orchestrator
            .policyInfo(targets, sshUser, sshKeyPath, policyFile)
            .map(allOk => if allOk then ExitCode.Success else ExitCode.Error)
        else
          Orchestrator
            .issuePolicy(
              targets,
              sshUser,
              sshKeyPath,
              policyFile,
              remove,
              dryRun
            )
            .map(allOk => if allOk then ExitCode.Success else ExitCode.Error)

      case Right(
            Command.Teardown(nodeNames, sshUser, sshKeyPath, purge, confirmed)
          ) =>
        if !confirmed then
          IO.println(
            "Refusing to run teardown without --yes (this uninstalls the agent and disables remote management of the host until re-bootstrapped)."
          ) >>
            IO.pure(ExitCode.Error)
        else
          val targets = Inventory.all.filter(n => nodeNames.contains(n.name))
          if targets.isEmpty then
            IO.println("No matching nodes found in inventory.") >> IO.pure(
              ExitCode.Error
            )
          else
            Orchestrator.teardownAgent(
              targets,
              sshUser,
              sshKeyPath,
              purge
            ) >> IO.pure(ExitCode.Success)

      case Right(Command.Fetch(remotePath, localDir, nodeNames)) =>
        withTargets(nodeNames) { targets =>
          Orchestrator.fetchFile(
            targets,
            remotePath,
            java.nio.file.Paths.get(localDir)
          )
        }

      case Right(Command.Facts(nodeNames)) =>
        withTargets(nodeNames) { targets =>
          Orchestrator.gatherFacts(targets).flatMap { factsByNode =>
            targets.traverse_ { node =>
              factsByNode.get(node.name) match
                case Some(f) =>
                  IO.println(
                    s"[${node.name}] ${f.osId} ${f.osVersion}, kernel ${f.kernelVersion}, " +
                      s"${f.architecture}, ${f.cpuCount} CPUs, ${f.memoryTotalBytes / (1024 * 1024)} MiB RAM"
                  )
                case None =>
                  IO.println(s"[${node.name}] no facts returned")
            }
          }
        }

      case Right(Command.Version(nodeNames)) =>
        IO.println(s"orphera ${BuildInfo.summary}") >>
          withTargets(nodeNames) { targets =>
            Orchestrator.getVersions(targets).flatMap { versions =>
              targets.traverse_ { node =>
                IO.println(
                  s"[${node.name}] ${versions.getOrElse(node.name, "unknown")}"
                )
              }
            }
          }

      case Right(Command.Whoami(nodeNames)) =>
        withTargets(nodeNames) { targets =>
          Orchestrator.whoAmIs(targets).flatMap { answers =>
            targets.traverse_ { node =>
              IO.println(
                Whoami.line(
                  node.name,
                  answers.getOrElse(node.name, Whoami.Answer(None, None))
                )
              )
            }
          }
        }

      case Right(Command.Apply(source, check, nodes, stopOnFailure)) =>
        if source.endsWith(".yaml") || source.endsWith(".yml") then
          ApplyYaml
            .load(source)
            .flatMap(d =>
              ApplyPlan(d.name, d.resources).left
                .map(ps => s"description '${d.name}': ${ps.mkString("; ")}")
                .as(d)
            ) match
            case Left(err) =>
              IO.println(s"Error: $err") >> IO.pure(ExitCode.Error)
            case Right(d) =>
              OrpheraApply
                .runOn(
                  d.name,
                  nodes.getOrElse(d.nodes),
                  _ => d.resources,
                  check,
                  stopOnFailure,
                  s"list them under nodes: in $source"
                )
                .attempt
                .flatMap {
                  case Right(())               => IO.pure(ExitCode.Success)
                  case Left(e: PlaybookFailed) =>
                    IO.println(e.getMessage) >> IO.pure(ExitCode.Error)
                  case Left(e) =>
                    IO.println(s"Error: ${TaskExecutor.describe(e)}") >> IO
                      .pure(ExitCode.Error)
                }
        else if !source.endsWith(".scala") then
          IO.println(
            s"Error: apply takes a .scala (OrpheraApply) or .yaml description, not $source"
          ) >> IO.pure(ExitCode.Error)
        else
          runScalaPlaybookScript(
            source,
            resume = false,
            config = None,
            extraEnv = Map(
              "ORPHERA_CHECK" -> check.toString,
              "ORPHERA_STOP_ON_FAILURE" -> stopOnFailure.toString
            ) ++
              nodes.map(ns => "ORPHERA_APPLY_NODES" -> ns.mkString(","))
          )

      case Right(Command.RunPlaybook(source, resume, config)) =>
        if source.endsWith(".scala") then
          runScalaPlaybookScript(source, resume, config)
        else
          val playbookResult: Either[String, Playbook] =
            if source.endsWith(".yaml") || source.endsWith(".yml") then
              PlaybookYaml.load(source)
            else
              PlaybookRegistry.all
                .get(source)
                .toRight(
                  s"No compiled playbook named '$source' (and it doesn't end in .yaml/.yml/.scala)"
                )

          // --config only reaches a running .scala script via
          // ORPHERA_CONFIG (see runScalaPlaybookScript) — a .yaml
          // file or a compiled, registered playbook has no code of its
          // own to read that env var, so there's nothing to wire it
          // into. Warn rather than silently ignore, so a typo'd
          // --config on the wrong kind of playbook doesn't look like
          // it did something.
          val configWarning =
            if config.isDefined then
              IO.println(
                "Note: --config has no effect on a .yaml file or a compiled playbook — only a .scala script can read it (via ConfigYaml.fromEnv())."
              )
            else IO.unit

          configWarning >> (playbookResult match
            case Left(err) =>
              IO.println(s"Error: $err") >> IO.pure(ExitCode.Error)
            case Right(pb) =>
              // PlaybookRunner.run reports whether every node's task
              // sequence actually succeeded, and --resume skips any
              // (node, task) already recorded complete from a previous
              // run's checkpoint file — see PlaybookRunner/Checkpoint.
              PlaybookRunner
                .run(pb, resume)
                .map(ok => if ok then ExitCode.Success else ExitCode.Error))

      case Right(
            Command.Reboot(nodeNames, delaySeconds, wait, waitTimeoutSeconds)
          ) =>
        // A never-reboot node is skipped here, with a line saying so; in a
        // playbook, the reboot task fails on it instead (NodeClient.reboot).
        val targets = selectTargets(nodeNames)
        val (protectedNodes, rebootable) =
          targets.partition(Inventory.neverReboot)
        if targets.isEmpty then noMatchingNodes
        else
          protectedNodes.traverse_(n =>
            IO.println(
              s"[${n.name}] skipped: never-reboot is set in the inventory"
            )
          ) >>
            (if rebootable.isEmpty then IO.pure(ExitCode.Success)
             else
               runOnNodes(
                 "reboot",
                 rebootable,
                 Task.Reboot(delaySeconds, wait, waitTimeoutSeconds)
               ))

      case Right(Command.Shutdown(nodeNames, delaySeconds, confirmed)) =>
        if !confirmed then
          IO.println(
            "Refusing to run shutdown without --yes (this powers the host OFF; it cannot be powered back on remotely)."
          ) >> IO.pure(ExitCode.Error)
        else if nodeNames.isEmpty then
          IO.println(
            "Refusing to run shutdown without explicit targets: pass --nodes or --node-groups."
          ) >> IO.pure(ExitCode.Error)
        else
          withTargets(nodeNames) { targets =>
            Orchestrator.shutdown(targets, delaySeconds)
          }

      case Right(Command.CertInfo(nodeNames)) =>
        val targets = nodeNames match
          case Some(names) => Inventory.all.filter(n => names.contains(n.name))
          case None        => Inventory.all
        if targets.isEmpty then
          IO.println("No matching nodes found in inventory.") >> IO.pure(
            ExitCode.Error
          )
        else
          IO.realTimeInstant.flatMap { now =>
            targets
              .parTraverse(node =>
                CertInfo.inspect(node).attempt.map(node -> _)
              )
              .flatMap { results =>
                results.traverse_ {
                  case (node, Right(report)) =>
                    IO.println(CertInfo.render(node.name, report, now))
                  case (node, Left(e)) =>
                    IO.println(
                      s"[${node.name}] unreachable: ${Option(e.getMessage).getOrElse(e.toString)}"
                    )
                } >> IO.pure(
                  if results.forall(_._2.exists(_.ok(now))) then
                    ExitCode.Success
                  else ExitCode.Error
                )
              }
          }

      case Right(Command.Threads(nodeNames, detail, resetPeak)) =>
        withTargets(nodeNames) { targets =>
          Orchestrator.getThreadInfos(targets, resetPeak).flatMap { results =>
            targets.traverse_ { node =>
              results.get(node.name) match
                case Some(Right(info)) =>
                  ThreadReport
                    .lines(info, detail, resetPeak)
                    .traverse_(line => IO.println(s"[${node.name}] $line"))
                case Some(Left(e)) =>
                  IO.println(s"[${node.name}] ${NodeError.line(e)}")
                case None =>
                  IO.println(s"[${node.name}] unreachable")
            }
          }
        }

      case Right(Command.Uptime(nodeNames)) =>
        withTargets(nodeNames) { targets =>
          Orchestrator.getUptimes(targets).flatMap { uptimes =>
            targets.traverse_ { node =>
              uptimes.get(node.name) match
                case Some(Right(info)) =>
                  IO.println(
                    s"[${node.name}] up ${formatUptime(info.uptimeSeconds)}, load avg (1m) ${info.loadAverage1M}"
                  )
                case Some(Left(e)) =>
                  IO.println(s"[${node.name}] ${NodeError.line(e)}")
                case None =>
                  IO.println(s"[${node.name}] unreachable")
            }
          }
        }

      case Right(
            Command.RunClusterPlaybook(
              paths,
              resume,
              configs,
              parallel,
              quiet,
              bootstrap
            )
          ) =>
        configs match
          case Nil =>
            runClusterPlaybookSequence(paths, resume, None, bootstrap)
          case single :: Nil =>
            runClusterPlaybookSequence(paths, resume, Some(single), bootstrap)
          case many =>
            runClusterPlaybookMatrix(
              paths,
              resume,
              many,
              parallel,
              quiet,
              bootstrap
            )

      case Right(
            Command.RunCommand(command, nodeNames, timeoutSeconds, quiet)
          ) =>
        runAsTask(
          "run",
          nodeNames,
          Task.RunCommand(command, timeoutSeconds),
          quiet
        )

      case Right(
            Command.RunLocal(
              command,
              nodeNames,
              parallel,
              continueOnError,
              timeoutSeconds
            )
          ) =>
        val targets = selectTargets(nodeNames)
        val unknown =
          nodeNames
            .getOrElse(Nil)
            .filterNot(n => Inventory.all.exists(_.name == n))
        if unknown.nonEmpty then
          IO.println(
            s"Error: not in inventory.yaml: ${unknown.mkString(", ")}"
          ) >>
            IO.pure(ExitCode.Error)
        else if targets.isEmpty then noMatchingNodes
        else
          // The order given on the command line, not the inventory's.
          val ordered = nodeNames match
            case Some(names) =>
              names.distinct.flatMap(n => targets.find(_.name == n))
            case None => targets
          RunLocal
            .run(
              command,
              ordered.map(n => RunLocal.Target(n.name, n.host)),
              parallel,
              continueOnError,
              timeoutSeconds
            )
            .map(_._1)

      case Right(Command.Pipeline(steps, nodeNames, parallel, quiet)) =>
        runPipeline(steps, nodeNames.getOrElse(Nil), parallel, quiet)

      case Right(Command.LogSummary(target)) =>
        // Read-only reporting command: its own exit code reflects
        // whether the summary could be produced (file found/parsed),
        // not whether the run it's summarizing succeeded — see
        // LogSummary.run's doc comment.
        LogSummary
          .run(target)
          .map(ok => if ok then ExitCode.Success else ExitCode.Error)

      case Right(Command.ShowAuditLog(limit, full)) =>
        // Same "own exit code is about whether the report itself
        // rendered, not about what it reports" reasoning as
        // LogSummary above — a table full of FAILED rows is still a
        // successfully produced report.
        LogSummary
          .runAuditLog(limit, full)
          .map(ok => if ok then ExitCode.Success else ExitCode.Error)

  private def formatUptime(seconds: Long): String =
    val days = seconds / 86400
    val hours = (seconds % 86400) / 3600
    val minutes = (seconds % 3600) / 60
    if days > 0 then s"${days}d ${hours}h ${minutes}m"
    else if hours > 0 then s"${hours}h ${minutes}m"
    else s"${minutes}m"

  /** Runs one or more cluster playbooks in order, stopping at the first one
    * that fails — same "don't press on past a failure" convention as a single
    * playbook's own stages, applied one level up. `--resume` (if given) applies
    * to every playbook in the sequence, not just the first, since each has its
    * own independent checkpoint file. Prints a "[N/M]" header before each one
    * only when there's more than one, so a normal single-playbook invocation's
    * output is unchanged.
    */
  private def runClusterPlaybookSequence(
      paths: List[String],
      resume: Boolean,
      config: Option[String],
      bootstrap: BootstrapOpts
  ): IO[ExitCode] =
    val total = paths.size
    def go(remaining: List[(String, Int)]): IO[ExitCode] =
      remaining match
        case Nil                   => IO.pure(ExitCode.Success)
        case (path, index) :: rest =>
          val header =
            if total > 1 then IO.println(s"[$index/$total] $path") else IO.unit
          val step =
            if path == Cli.BootstrapStep then
              runBootstrapStep(config, bootstrap, line => IO.println(line))
            else runOneClusterPlaybook(path, resume, config)
          header >> step.flatMap {
            case ExitCode.Success => go(rest)
            case failed           => IO.pure(failed)
          }
    go(paths.zipWithIndex.map { case (p, i) => (p, i + 1) })

  /** One result row of a multi-config run. */
  private final case class MatrixResult(
      label: String,
      ok: Boolean,
      seconds: Long,
      failedAt: Option[String],
      log: java.nio.file.Path
  )

  /** The short name of a config file for output prefixes and log names: its
    * file name without the extension (`config/tst3.yaml` -> `tst3`).
    */
  private def configLabel(config: String): String =
    Locations.label(config)

  /** `cluster-playbook <chain> --config a b c ...`: runs the whole playbook
    * sequence once per config, at most `parallel` configs at a time (default
    * min(4, number of configs)). Within one config the sequence is exactly the
    * single-run behaviour — in order, stopping at the first failure — and a
    * failure stops only that config; the others carry on. Each playbook is the
    * same child process a single run starts, with `ORPHERA_CONFIG` set to that
    * config and `ORPHERA_RUN_TAG` set to its label (so the run-log and
    * checkpoint files of parallel runs of the same playbook don't collide; see
    * RunLog/Checkpoint). Only `.scala` playbooks: a YAML playbook can't read
    * the config, so running it once per config would just repeat it.
    *
    * Output of each child is read line by line, prefixed `[label]`, appended to
    * `.orphera-build-logs/<time>/<label>.log`, and printed (or, with `quiet`,
    * printed only if it is a stage header or a failure).
    */
  private def runClusterPlaybookMatrix(
      paths: List[String],
      resume: Boolean,
      configs: List[String],
      parallel: Option[Int],
      quiet: Boolean,
      bootstrap: BootstrapOpts
  ): IO[ExitCode] =
    val labels = configs.map(configLabel)
    if labels.distinct.size != labels.size then
      IO.println(
        "Error: the --config files must have distinct names (file name without extension), " +
          "since the name labels each run's output and logs"
      ) >> IO.pure(ExitCode.Error)
    else if paths.exists(p =>
        !p.endsWith(".scala") && !Cli.builtinSteps.contains(p)
      )
    then
      IO.println(
        "Error: several --config files need .scala playbooks (or the @bootstrap step) only — a .yaml playbook cannot read a config"
      ) >> IO.pure(ExitCode.Error)
    else
      val width = math.min(parallel.getOrElse(4), configs.size)
      for
        stamp <- IO.delay(
          java.time.LocalDateTime
            .now()
            .format(
              java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            )
        )
        logDir = Installation.statePath(".orphera-build-logs").resolve(stamp)
        _ <- IO.blocking(java.nio.file.Files.createDirectories(logDir))
        _ <- IO.println(
          s"Running ${paths.size} playbook(s) for ${configs.size} config(s), " +
            s"$width at a time — logs in $logDir"
        )
        sem <- cats.effect.std.Semaphore[IO](width.toLong)
        results <- configs.zip(labels).parTraverse { case (config, label) =>
          sem.permit.use { _ =>
            runChainForConfig(
              paths,
              resume,
              config,
              label,
              logDir,
              quiet,
              bootstrap
            )
          }
        }
        code <- summarizeMatrix(results)
      yield code

  private def runChainForConfig(
      paths: List[String],
      resume: Boolean,
      config: String,
      label: String,
      logDir: java.nio.file.Path,
      quiet: Boolean,
      bootstrap: BootstrapOpts
  ): IO[MatrixResult] =
    val logFile = logDir.resolve(s"$label.log")

    // Output of in-process steps (@bootstrap): same destination as a child
    // playbook's lines — the config's log file, and the terminal (all of it,
    // or only errors/failures when quiet), prefixed with the config's name.
    def emit(line: String): IO[Unit] =
      IO.blocking(
        java.nio.file.Files.write(
          logFile,
          java.util.Collections.singletonList(line),
          java.nio.file.StandardOpenOption.CREATE,
          java.nio.file.StandardOpenOption.APPEND
        )
      ) >> (if !quiet || isProgressLine(line) then
              IO.println(withLabel(label, line))
            else IO.unit)

    // Returns the path of the playbook that failed, or None if all passed.
    def go(remaining: List[(String, Int)]): IO[Option[String]] =
      remaining match
        case Nil                   => IO.pure(None)
        case (path, index) :: rest =>
          val header = s"[$index/${paths.size}] $path"
          IO.blocking(
            java.nio.file.Files.write(
              logFile,
              java.util.Collections.singletonList(header),
              java.nio.file.StandardOpenOption.CREATE,
              java.nio.file.StandardOpenOption.APPEND
            )
          ) >> IO.println(s"[$label] $header") >> {
            val step =
              if path == Cli.BootstrapStep then
                runBootstrapStep(Some(config), bootstrap, emit)
              else
                runScalaPlaybookCaptured(
                  path,
                  resume,
                  config,
                  label,
                  logFile,
                  quiet
                )
            step.flatMap {
              case ExitCode.Success => go(rest)
              case _                => IO.pure(Some(path))
            }
          }

    for
      start <- IO.monotonic
      failedAt <- go(paths.zipWithIndex.map { case (p, i) => (p, i + 1) })
      end <- IO.monotonic
    yield MatrixResult(
      label,
      failedAt.isEmpty,
      (end - start).toSeconds,
      failedAt,
      logFile
    )

  /** Same child process as runScalaPlaybookScript, but with its output piped
    * through this process instead of inherited: each line is prefixed with
    * `[label]`, appended to `logFile`, and printed (all of it, or only progress
    * lines and failures when `quiet`). The child and everything it started are
    * killed if this fiber is cancelled (Ctrl-C).
    */
  private def runScalaPlaybookCaptured(
      scriptPath: String,
      resume: Boolean,
      config: String,
      label: String,
      logFile: java.nio.file.Path,
      quiet: Boolean
  ): IO[ExitCode] =
    IO.blocking(Installation.scriptingJar).flatMap {
      case Left(err) =>
        IO.println(s"[$label] Error: $err") >> IO.pure(ExitCode.Error)
      case Right(jar) =>
        val builder = new ProcessBuilder(
          "java",
          "-cp",
          jar,
          "orphera.scripting.Main",
          scriptPath
        )
        Locations.childEnv.foreach((k, v) => builder.environment().put(k, v))
        builder.environment().put("ORPHERA_CONFIG", config)
        builder.environment().put("ORPHERA_RUN_TAG", label)
        if resume then builder.environment().put("ORPHERA_RESUME", "true")
        runProcessCaptured(builder, label, logFile, quiet)
    }

  /** Starts `builder` with its stderr merged into stdout and its stdin closed,
    * pumps the output through pumpLines (prefix, log file, quiet filter), and
    * waits for it. The process and everything it started are killed if this
    * fiber is cancelled (Ctrl-C).
    */
  private def runProcessCaptured(
      builder: ProcessBuilder,
      label: String,
      logFile: java.nio.file.Path,
      quiet: Boolean
  ): IO[ExitCode] =
    builder.redirectErrorStream(true)
    Resource
      .make(IO.blocking(builder.start()))(killProcessTree)
      .use { process =>
        for
          _ <- IO.blocking(process.getOutputStream.close())
          pump <- pumpLines(process, label, logFile, quiet).start
          exit <- IO.interruptible(process.waitFor())
          _ <- pump.joinWithNever
        yield if exit == 0 then ExitCode.Success else ExitCode.Error
      }

  private def killProcessTree(process: Process): IO[Unit] =
    IO.blocking {
      process.descendants().forEach { h =>
        h.destroyForcibly()
        ()
      }
      process.destroyForcibly()
      ()
    }

  /** `[label] line`, unless the line already starts with `[label]` (verbs and
    * the @bootstrap step prefix their own output with the node name, which is
    * also the config's label).
    */
  private def withLabel(label: String, line: String): String =
    if line.startsWith(s"[$label]") then line else s"[$label] $line"

  private def pumpLines(
      process: Process,
      label: String,
      logFile: java.nio.file.Path,
      quiet: Boolean
  ): IO[Unit] =
    IO.blocking {
      val reader = new java.io.BufferedReader(
        new java.io.InputStreamReader(process.getInputStream)
      )
      val writer = java.nio.file.Files.newBufferedWriter(
        logFile,
        java.nio.charset.StandardCharsets.UTF_8,
        java.nio.file.StandardOpenOption.CREATE,
        java.nio.file.StandardOpenOption.APPEND
      )
      try
        var line = reader.readLine()
        while line != null do
          writer.write(line)
          writer.newLine()
          writer.flush()
          // A verb run as a child already prefixes its lines with [node];
          // don't print the label twice.
          if !quiet || isProgressLine(line) then println(withLabel(label, line))
          line = reader.readLine()
      finally writer.close()
    }

  /** Lines worth showing in a `--quiet` multi-config run. */
  private def isProgressLine(line: String): Boolean =
    line.startsWith("--- Stage") ||
      line.startsWith("Running cluster playbook") ||
      line.startsWith("Error") ||
      line.contains("FAILED") ||
      line.contains("success=false")

  private def summarizeMatrix(results: List[MatrixResult]): IO[ExitCode] =
    val rows = results.map { r =>
      val secs = "%02d".format(r.seconds % 60)
      val time = s"${r.seconds / 60}m${secs}s"
      val name = r.label.padTo(10, ' ')
      val stoppedAt = r.failedAt.getOrElse("?")
      if r.ok then s"  $name OK      $time"
      else s"  $name FAILED  $time  (stopped at $stoppedAt; log ${r.log})"
    }
    val failed = results.filterNot(_.ok)
    val tails = failed.flatTraverse { r =>
      IO.blocking {
        val all = java.nio.file.Files.readAllLines(r.log)
        val n = all.size
        s"--- last lines of ${r.label} ---" ::
          (math.max(0, n - 8) until n).map(i => all.get(i)).toList
      }.handleError(_ => Nil)
    }
    for
      _ <- IO.println("")
      _ <- IO.println("=== Summary ===")
      _ <- rows.traverse_(row => IO.println(row))
      lines <- tails
      _ <- if lines.nonEmpty then IO.println("") else IO.unit
      _ <- lines.traverse_(line => IO.println(line))
    yield if failed.isEmpty then ExitCode.Success else ExitCode.Error

  /** `pipeline <step>... --nodes a,b,c`: every node runs the steps in order
    * (each step is one orphera verb line, run against that node alone as a
    * child `orphera` process), the nodes in parallel — at most `parallel` at a
    * time, default min(4, number of nodes). A failed step stops that node only.
    * Output, per-node logs, summary and exit code work as in the multi-config
    * `cluster-playbook`.
    */
  private def runPipeline(
      steps: List[String],
      nodes: List[String],
      parallel: Option[Int],
      quiet: Boolean
  ): IO[ExitCode] =
    val targets = nodes.distinct
    val unknown = targets.filterNot(n => Inventory.all.exists(_.name == n))
    if unknown.nonEmpty then
      IO.println(
        s"Error: not in inventory.yaml: ${unknown.mkString(", ")}"
      ) >> IO.pure(ExitCode.Error)
    else
      val width = math.min(parallel.getOrElse(4), targets.size)
      for
        stamp <- IO.delay(
          java.time.LocalDateTime
            .now()
            .format(
              java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            )
        )
        logDir = Installation.statePath(".orphera-build-logs").resolve(stamp)
        _ <- IO.blocking(java.nio.file.Files.createDirectories(logDir))
        _ <- IO.println(
          s"Running ${steps.size} step(s) on ${targets.size} node(s), " +
            s"$width at a time — logs in $logDir"
        )
        sem <- cats.effect.std.Semaphore[IO](width.toLong)
        results <- targets.parTraverse { node =>
          sem.permit.use(_ => runPipelineForNode(steps, node, logDir, quiet))
        }
        code <- summarizeMatrix(results)
      yield code

  /** The command line that runs this same orchestrator with `args`. */
  private def selfCommand(args: List[String]): List[String] =
    List(
      Paths.get(System.getProperty("java.home"), "bin", "java").toString,
      "-cp",
      System.getProperty("java.class.path"),
      "orphera.orchestrator.Main"
    ) ++ args

  private def runPipelineForNode(
      steps: List[String],
      node: String,
      logDir: java.nio.file.Path,
      quiet: Boolean
  ): IO[MatrixResult] =
    val logFile = logDir.resolve(s"$node.log")

    def note(line: String): IO[Unit] =
      IO.blocking(
        java.nio.file.Files.write(
          logFile,
          java.util.Collections.singletonList(line),
          java.nio.file.StandardOpenOption.CREATE,
          java.nio.file.StandardOpenOption.APPEND
        )
      ) >> IO.println(s"[$node] $line")

    // Returns the step that failed, or None if all passed.
    def go(remaining: List[(String, Int)]): IO[Option[String]] =
      remaining match
        case Nil                   => IO.pure(None)
        case (step, index) :: rest =>
          Cli.stepArgs(step, node) match
            case Left(err) =>
              note(s"Error: $err") >> IO.pure(Some(step))
            case Right(args) =>
              note(s"[$index/${steps.size}] $step") >> {
                val builder = new ProcessBuilder(selfCommand(args)*)
                Locations.childEnv.foreach((k, v) =>
                  builder.environment().put(k, v)
                )
                runProcessCaptured(builder, node, logFile, quiet).flatMap {
                  case ExitCode.Success => go(rest)
                  case _                => IO.pure(Some(step))
                }
              }

    for
      start <- IO.monotonic
      failedAt <- go(steps.zipWithIndex.map { case (s, i) => (s, i + 1) })
      end <- IO.monotonic
    yield MatrixResult(
      node,
      failedAt.isEmpty,
      (end - start).toSeconds,
      failedAt,
      logFile
    )

  /** The `@bootstrap` chain step: installs the agent on the node named by the
    * config's `hostname` (which must be in inventory.yaml), over SSH, exactly
    * as `orphera bootstrap` does for that node. `emit` receives every progress
    * line and error message.
    */
  private def runBootstrapStep(
      config: Option[String],
      opts: BootstrapOpts,
      emit: String => IO[Unit]
  ): IO[ExitCode] =
    def fail(message: String): IO[ExitCode] =
      emit(s"Error: $message") >> IO.pure(ExitCode.Error)

    config match
      case None =>
        fail(
          s"${Cli.BootstrapStep} needs --config (the node to bootstrap is the config's hostname)"
        )
      case Some(path) =>
        ConfigYaml.load(path) match
          case Left(err)     => fail(err)
          case Right(params) =>
            Inventory.all.find(_.name == params.hostname) match
              case None =>
                fail(
                  s"${params.hostname} (hostname in $path) is not in inventory.yaml — add it first"
                )
              case Some(node) =>
                AgentPackages.resolve(opts.file) match
                  case Left(err)       => fail(err)
                  case Right(packages) =>
                    Orchestrator
                      .bootstrapAgent(
                        List(node),
                        packages,
                        opts.sshUser,
                        opts.sshKeyPath,
                        "/tmp/orphera-agent.deb",
                        opts.forgetHostKey,
                        (n, line) => emit(s"[${n.name}] $line")
                      )
                      .attempt
                      .flatMap {
                        case Right(_)  => IO.pure(ExitCode.Success)
                        case Left(err) =>
                          fail(
                            s"bootstrap of ${node.name} failed: ${err.getMessage}"
                          )
                      }

  private def runOneClusterPlaybook(
      path: String,
      resume: Boolean,
      config: Option[String]
  ): IO[ExitCode] =
    if path.endsWith(".scala") then runScalaPlaybookScript(path, resume, config)
    else
      // Same reasoning as RunPlaybook above: --config only reaches a
      // running .scala script, never a YAML cluster-playbook, which has
      // no code of its own to read ORPHERA_CONFIG.
      val configWarning =
        if config.isDefined then
          IO.println(
            "Note: --config has no effect on a .yaml cluster-playbook — only a .scala script can read it (via ConfigYaml.fromEnv())."
          )
        else IO.unit

      configWarning >> (ClusterPlaybookYaml.load(path) match
        case Left(err) =>
          IO.println(s"Error: $err") >> IO.pure(ExitCode.Error)
        case Right(pb) =>
          // Same --resume support as RunPlaybook above, via
          // ClusterPlaybookRunner/Checkpoint.
          ClusterPlaybookRunner
            .run(pb, resume)
            .map(ok => if ok then ExitCode.Success else ExitCode.Error))

  /** Compiles and runs a standalone `.scala` playbook script in a separate
    * `java` process (see scripting/Main.scala). `resume`/`config` are passed
    * via the `ORPHERA_RESUME`/`ORPHERA_CONFIG` environment variables rather
    * than as process arguments: OrpheraPlaybook/ OrpheraClusterPlaybook extend
    * `IOApp.Simple`, whose `run: IO[Unit]` has no access to the process's
    * command-line args at all, so an env var is the only way to reach them here
    * without changing that trait's shape (and without needing to touch
    * scripting/Main.scala's own arg-forwarding, which this file has no
    * visibility into). A script reads ORPHERA_CONFIG via ConfigYaml.fromEnv(),
    * same file.
    */
  private def runScalaPlaybookScript(
      scriptPath: String,
      resume: Boolean,
      config: Option[String],
      extraEnv: Map[String, String] = Map.empty
  ): IO[ExitCode] =
    IO.blocking {
      Installation.scriptingJar match
        case Left(err)  => Left(err)
        case Right(jar) =>
          val builder = new ProcessBuilder(
            "java",
            "-cp",
            jar,
            "orphera.scripting.Main",
            scriptPath
          )
          Locations.childEnv.foreach((k, v) => builder.environment().put(k, v))
          if resume then builder.environment().put("ORPHERA_RESUME", "true")
          config
            .foreach(path => builder.environment().put("ORPHERA_CONFIG", path))
          extraEnv.foreach((k, v) => builder.environment().put(k, v))
          val exit = builder
            .inheritIO()
            .start()
            .waitFor()
          Right(exit)
    }.flatMap {
      case Left(err) => IO.println(s"Error: $err") >> IO.pure(ExitCode.Error)
      case Right(0)  => IO.pure(ExitCode.Success)
      case Right(_)  => IO.pure(ExitCode.Error)
    }

  /** Why write-file's --content-file cannot be sent, if it cannot. */
  private def checkContentFile(path: String): Option[String] =
    val file = Paths.get(path)
    if !java.nio.file.Files.isRegularFile(file) then
      Some(s"Could not read --content-file '$path': no such file")
    else if !java.nio.file.Files.isReadable(file) then
      Some(s"Could not read --content-file '$path': permission denied")
    else None

  private def absolute(path: String): String =
    Paths.get(path).toAbsolutePath.toString

  /** The nodes `--nodes` names (every node when it is not given), in inventory
    * order.
    */
  private def selectTargets(nodeNames: Option[List[String]]): List[Node] =
    nodeNames match
      case Some(names) => Inventory.all.filter(n => names.contains(n.name))
      case None        => Inventory.all

  private def noMatchingNodes: IO[ExitCode] =
    IO.println("No matching nodes found in inventory.") >> IO.pure(
      ExitCode.Error
    )

  /** A command that changes a node, run as a playbook of one task named after
    * the command; exits non-zero if it failed on any node.
    */
  private def runAsTaskOn(
      command: String,
      nodeNames: Option[List[String]],
      task: Task,
      quiet: Boolean,
      retry: Option[Retry]
  ): IO[ExitCode] =
    val targets = selectTargets(nodeNames)
    if targets.isEmpty then noMatchingNodes
    else runOnNodesWith(command, targets, task, quiet, retry)

  private def runOnNodesWith(
      command: String,
      targets: List[Node],
      task: Task,
      quiet: Boolean,
      retry: Option[Retry]
  ): IO[ExitCode] =
    PlaybookRunner
      .runCommand(command, targets, task, quiet, retry)
      .map(ok => if ok then ExitCode.Success else ExitCode.Error)

  private def withTargets(nodeNames: Option[List[String]])(
      action: List[Node] => IO[Unit]
  ): IO[ExitCode] =
    val targets = selectTargets(nodeNames)

    if targets.isEmpty then noMatchingNodes
    else
      // A node reporting an unsuccessful RESULT (see ConsoleRenderer) makes
      // the command exit non-zero; previously this always returned Success.
      IO.delay(ConsoleRenderer.resetFailures()) >> action(targets) >>
        IO.delay(
          if ConsoleRenderer.failureCount == 0 then ExitCode.Success
          else ExitCode.Error
        )
