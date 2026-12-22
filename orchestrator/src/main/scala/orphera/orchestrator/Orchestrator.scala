// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.nio.file.{Files, Paths}

import cats.effect.*
import cats.effect.implicits.*
import cats.syntax.all.*

import orphera.common.*

object Orchestrator:

  /** Pushes and installs the agent `.deb`, then polls each node's `getVersion`
    * RPC until it reports the `.deb`'s own `Version` field or
    * `confirmTimeoutSeconds` elapses — see `NodeClient.pollForVersion`'s doc
    * comment for why this exists: the install itself runs detached (the agent's
    * own service restart would otherwise kill it mid-unpack), so the RPC call
    * that launches it can never itself confirm completion. Returns each node's
    * confirmation result rather than `IO[Unit]`, so the CLI can report which
    * nodes actually finished upgrading and set its exit code accordingly,
    * instead of exit-0-means-nothing.
    */
  def deployDeb(
      nodes: List[Node],
      localDebPath: java.nio.file.Path,
      remoteDebPath: String = "/tmp/orphera-agent.deb",
      confirmTimeoutSeconds: Int = 60,
      // At most this many nodes are sent the package at a time: 40 uploads of
      // a 42 MB package at once saturate the control host's link.
      parallel: Int = 8
  ): IO[Map[String, Boolean]] =
    for
      _ <- AgentToken.requireConfigured
      expectedVersion <- requireOrpheraAgentPackage(localDebPath.toString)
      results <- nodes.parTraverseN(parallel) { node =>
        for
          _ <- NodeClient.deployDeb(
            node,
            localDebPath,
            remoteDebPath,
            ConsoleRenderer.render(node, _)
          )
          confirmed <- NodeClient.pollForVersion(
            node,
            expectedVersion,
            confirmTimeoutSeconds,
            line => IO.println(s"[${node.name}] $line")
          )
        yield node.name -> confirmed
      }
    yield results.toMap

  /** The version each node's agent reports; a node that does not answer is left
    * out (it is then treated as needing the package).
    */
  private def runningVersions(nodes: List[Node]): IO[Map[String, String]] =
    nodes
      .parTraverse(node =>
        NodeClient.getVersion(node).attempt.map(node.name -> _.toOption)
      )
      .map(_.collect { case (name, Some(v)) => name -> v }.toMap)

  def bootstrapAgent(
      nodes: List[Node],
      packages: AgentPackages,
      sshUser: String,
      sshKeyPath: Option[String],
      remotePath: String = "/tmp/orphera-agent.deb",
      forgetHostKey: Boolean = false,
      // Where each progress line goes. The default prints it prefixed with the
      // node's name; a parallel cluster-playbook run passes its own sink.
      onLine: (Node, String) => IO[Unit] = (node, line) =>
        IO.println(s"[${node.name}] $line")
  ): IO[Unit] =
    AgentToken.requireConfigured >>
      IO.raiseUnless(NodeCerts.caAvailable)(
        new RuntimeException(
          s"bootstrap needs ${Installation.caCert} and ${Installation.caKey} to issue each node its certificate (run: make certs)"
        )
      ) >>
      packages.paths.traverse_(requireOrpheraAgentPackage) >>
      nodes.parTraverse_ { node =>
        SshDeployer.bootstrap(
          node,
          packages,
          sshUser,
          sshKeyPath,
          remotePath,
          line => onLine(node, line),
          forgetHostKey
        )
      }

  // The only package this project's own deploy paths are allowed to
  // push and install. `deployDeb` also gets this checked again on the
  // agent side (DebInstaller.verifyPackageName) — that's the real
  // trust boundary, since deployDeb goes over an authenticated gRPC
  // call that could in principle be made directly. `bootstrapAgent`
  // has no agent to defer to yet (that's the whole point of
  // bootstrap), so this client-side check is its ONLY enforcement —
  // there is no second layer for that path.
  //
  // Checked via the .deb's own control metadata (`dpkg-deb -f <path>
  // Package Version`), not its filename, for the same reason as the
  // agent-side check: a wrong or tampered file given an
  // innocent-looking name would otherwise sail through.
  //
  // Also the source of the version `deployDeb` polls for afterward
  // (see `NodeClient.pollForVersion`) — reading both fields off one
  // `dpkg-deb` call rather than two.
  //
  // NOTE, found the hard way: `dpkg-deb -f <path> <one-field>` prints
  // just the bare value, no label — but as soon as you ask for MORE
  // than one field, it switches to labeled `Field: value` lines
  // instead (undocumented in the obvious places, but real: confirmed
  // against an actual `dpkg-deb` on 2026-09-30 after this exact check
  // rejected a genuine orphera-agent .deb with "its Package field is
  // 'Package: orphera-agent', not 'orphera-agent'" — the unlabeled
  // parsing below is what the earlier version of this method assumed
  // for the single-field case, and it broke the moment Version was
  // added alongside it). Parsed as `Field: value` pairs now, not
  // positionally, so it doesn't matter which order dpkg-deb prints them in.
  private def requireDebPackage(localDebPath: String): IO[String] =
    val expectedPackageName = "orphera-agent"

    // Checked up front, separately from dpkg-deb's own exit code:
    // dpkg-deb exits 2 for "no such file" exactly the same as it does
    // for "file exists but isn't a valid .deb", so without this check
    // a plain typo'd/missing path came back as "could not read its
    // package metadata — is this a valid .deb?", which sent someone
    // looking for a corrupt file that was never there in the first
    // place. Found in real use, same day as the fields-parsing fix
    // above.
    if !Files.exists(Paths.get(localDebPath)) then
      IO.raiseError(new RuntimeException(s"No such file: $localDebPath"))
    else
      IO.blocking {
        val process = new ProcessBuilder(
          "dpkg-deb",
          "-f",
          localDebPath,
          "Package",
          "Version"
        )
          .redirectErrorStream(true)
          .start()
        val output = new String(process.getInputStream.readAllBytes()).trim
        val exit = process.waitFor()
        val fields = output.linesIterator.flatMap { line =>
          line.split(":", 2) match
            case Array(key, value) => Some(key.trim -> value.trim)
            case _                 => None
        }.toMap
        (exit, fields, output)
      }.attempt
        .flatMap {
          case Right((0, fields, _))
              if fields.get("Package").contains(expectedPackageName) =>
            fields.get("Version") match
              case Some(version) => IO.pure(version)
              case None          =>
                IO.raiseError(
                  new RuntimeException(
                    s"Refusing to deploy $localDebPath: read its Package field but no Version field (dpkg-deb fields: ${fields.mkString(", ")})"
                  )
                )
          case Right((0, fields, _)) if fields.contains("Package") =>
            IO.raiseError(
              new RuntimeException(
                s"Refusing to deploy $localDebPath: its Package field is '${fields("Package")}', not '$expectedPackageName'. " +
                  "bootstrap/deploy-agent only install the orphera-agent package — build one with 'make deb' first."
              )
            )
          case Right((0, fields, _)) =>
            IO.raiseError(
              new RuntimeException(
                s"Refusing to deploy $localDebPath: could not find a Package field in dpkg-deb's output: ${fields.mkString(", ")}"
              )
            )
          case Right((exit, _, output)) =>
            IO.raiseError(
              new RuntimeException(
                s"Refusing to deploy $localDebPath: dpkg-deb exited $exit reading its metadata — " +
                  s"is this a valid .deb? (dpkg-deb said: ${
                      if output.isEmpty then "<no output>" else output
                    })"
              )
            )
          case Left(err) =>
            IO.raiseError(
              new RuntimeException(
                s"Refusing to deploy $localDebPath: failed to run dpkg-deb (${err.getMessage})"
              )
            )
        }

  /** Checks that `path` is this project's agent package and returns its
    * version. A `.deb` is read with dpkg-deb (requireDebPackage). An `.rpm` is
    * checked by file name, `orphera-agent-<version>-<release>.<arch>.rpm`,
    * since the orchestrator host (Ubuntu) may not have `rpm`; the name inside
    * the package is verified for real on the target (the agent's RpmInstaller
    * for deploy-agent, an `rpm -qp` over SSH for bootstrap).
    */
  private def requireOrpheraAgentPackage(path: String): IO[String] =
    if AgentPackages.isRpm(path) then requireRpmPackage(path)
    else requireDebPackage(path)

  private val rpmFileName = """orphera-agent-([^-]+)-[^-]+\.[^.]+\.rpm""".r

  private def requireRpmPackage(path: String): IO[String] =
    if !Files.exists(Paths.get(path)) then
      IO.raiseError(new RuntimeException(s"No such file: $path"))
    else
      Paths.get(path).getFileName.toString match
        case rpmFileName(version) => IO.pure(version)
        case other                =>
          IO.raiseError(
            new RuntimeException(
              s"Refusing to deploy $path: '$other' is not named orphera-agent-<version>-<release>.<arch>.rpm — build one with 'make rpm'."
            )
          )

  /** deploy-agent for a possibly mixed fleet: each node is asked for its OS
    * (facts), apt hosts get the `.deb` and dnf hosts the `.rpm`, and the
    * per-node confirmation results are merged. A group whose package file is
    * missing is reported and counted as not confirmed.
    */
  def deployAgent(
      nodes: List[Node],
      packages: AgentPackages,
      remotePath: String = "/tmp/orphera-agent.deb",
      confirmTimeoutSeconds: Int = 60,
      // Install even on a node already running the package's version.
      force: Boolean = false,
      parallel: Int = 8
  ): IO[Map[String, Boolean]] =
    // Before gatherFacts, which is already a call to every node.
    AgentToken.requireConfigured >> gatherFacts(nodes).flatMap { facts =>
      val (rpmNodes, debNodes) = nodes.partition(n =>
        facts
          .get(n.name)
          .exists(f => AgentPackages.rpmHostOsIds.contains(f.osId))
      )

      def deployGroup(
          group: List[Node],
          rpm: Boolean
      ): IO[Map[String, Boolean]] =
        if group.isEmpty then IO.pure(Map.empty)
        else
          packages.pick(rpm) match
            case Left(reason) =>
              IO.println(s"Error: ${group.map(_.name).mkString(", ")}: $reason")
                .as(group.map(_.name -> false).toMap)
            case Right(path) =>
              for
                expected <- requireOrpheraAgentPackage(path)
                running <-
                  if force then IO.pure(Map.empty[String, String])
                  else runningVersions(group)
                (current, stale) = group.partition(n =>
                  running.get(n.name).contains(expected)
                )
                _ <- current.traverse_(n =>
                  IO.println(
                    s"[${n.name}] already running $expected, skipped (--force installs anyway)"
                  )
                )
                installed <-
                  if stale.isEmpty then IO.pure(Map.empty[String, Boolean])
                  else
                    deployDeb(
                      stale,
                      Paths.get(path),
                      AgentPackages.remotePathFor(rpm, remotePath),
                      confirmTimeoutSeconds,
                      parallel
                    )
              yield installed ++ current.map(_.name -> true)

      for
        debResults <- deployGroup(debNodes, rpm = false)
        rpmResults <- deployGroup(rpmNodes, rpm = true)
      yield debResults ++ rpmResults
    }

  /** `orphera issue-certs`: each node gets a certificate of its own (see
    * NodeCerts). Nodes are done in parallel and independently, so one failure
    * does not stop the others; returns whether every node succeeded.
    */
  def issueNodeCerts(
      nodes: List[Node],
      sshUser: String,
      sshKeyPath: Option[String],
      clientAuth: Option[Boolean] = None
  ): IO[Boolean] =
    if !NodeCerts.caAvailable then
      IO.println(
        s"${Installation.caCert} and ${Installation.caKey} are needed to sign node certificates (make certs DOMAIN=...)"
      ).as(false)
    // Requiring client certificates on a node while this orchestrator has none
    // would leave it unable to reach the node.
    else if clientAuth.contains(true) && !ClientCert.present then
      IO.println(
        s"This orchestrator has no client certificate (${Installation.clientCert}), and the nodes " +
          "would then refuse it: run `orphera issue-client-cert` first. Nothing was changed."
      ).as(false)
    else
      nodes
        .parTraverse { node =>
          NodeCerts
            .issue(
              node,
              sshUser,
              sshKeyPath,
              line => IO.println(s"[${node.name}] $line"),
              clientAuth
            )
            .attempt
            .flatTap {
              case Left(e) =>
                IO.println(s"[${node.name}] FAILED: ${e.getMessage}")
              case Right(_) => IO.unit
            }
        }
        .flatMap { results =>
          val failed = results.count(_.isLeft)
          IO.println(
            s"Issued ${results.size - failed} of ${results.size} node certificates" +
              (if failed > 0 then
                 s"; $failed failed (their current certificate is unchanged)"
               else "")
          ).as(failed == 0)
        }

  /** `orphera issue-policy`: puts each node's access policy on it over SSH (see
    * AccessPolicy), or with `remove` takes it off, or with `dryRun` only prints
    * it. Nodes are done in parallel and independently; returns whether every
    * node succeeded. A node whose agent is too old to apply a policy is left
    * alone, since the agent would ignore the file and allow everything.
    */
  def issuePolicy(
      nodes: List[Node],
      sshUser: String,
      sshKeyPath: Option[String],
      policyFile: Option[String],
      remove: Boolean,
      dryRun: Boolean
  ): IO[Boolean] =
    def report(node: Node)(result: IO[Unit]): IO[Boolean] =
      result.attempt.flatMap {
        case Left(e) =>
          IO.println(s"[${node.name}] FAILED: ${e.getMessage}").as(false)
        case Right(_) => IO.pure(true)
      }
    def say(node: Node)(line: String): IO[Unit] =
      IO.println(s"[${node.name}] $line")
    def summary(oks: List[Boolean], what: String): IO[Boolean] =
      val failed = oks.count(!_)
      IO.println(
        s"$what on ${oks.size - failed} of ${oks.size} nodes" +
          (if failed > 0 then s"; $failed failed (nothing was changed on those)"
           else "")
      ).as(failed == 0)

    if remove then
      nodes
        .parTraverse(node =>
          report(node)(
            AccessPolicy.removeFrom(node, sshUser, sshKeyPath, say(node))
          )
        )
        .flatMap(summary(_, "Policy removed"))
    else
      val path = policyFile
        .map(java.nio.file.Paths.get(_))
        .getOrElse(
          AccessPolicy.defaultFile
        )
      val names = Inventory.all.map(_.name)
      AccessPolicy
        .read(path)
        .flatMap(spec =>
          AccessPolicy.check(spec, Inventory.groups, names).map(_ => spec)
        ) match
        case Left(err) =>
          IO.println(s"Error: $err. Nothing was changed.").as(false)
        case Right(spec) =>
          val warnings =
            AccessPolicy.unlimited(spec).map(w => s"warning: $w")
          (if warnings.isEmpty then IO.unit
           else IO.println(warnings.mkString("\n"))) >> nodes
            .parTraverse { node =>
              report(node) {
                for
                  policy <- IO.fromEither(
                    AccessPolicy
                      .policyFor(spec, node.name, Inventory.groups, names)
                      .left
                      .map(new RuntimeException(_))
                  )
                  _ <-
                    if dryRun then
                      IO.println(
                        s"[${node.name}] would get:\n$policy" +
                          s"revoked: ${spec.revoked.size} serial(s)"
                      )
                    else
                      for
                        version <- NodeClient.getVersion(node)
                        _ <- IO.raiseUnless(
                          AccessPolicy.agentIsNewEnough(version)
                        )(
                          new RuntimeException(
                            s"its agent is $version, which predates the access policy (needs " +
                              s"${AccessPolicy.MinAgentVersion} or later) and would ignore it: " +
                              "orphera deploy-agent first. Nothing was changed"
                          )
                        )
                        _ <- IO.raiseUnless(
                          !AccessPolicy.limitsPaths(policy) ||
                            AccessPolicy.agentCanLimitPaths(version)
                        )(
                          new RuntimeException(
                            s"its agent is $version, which cannot limit roles to paths (the Go agent " +
                              s"${AccessPolicy.MinAgentForPaths} or later can, and the Scala agent " +
                              s"${AccessPolicy.MinScalaAgentForPaths} or later): " +
                              "orphera deploy-agent first, or take paths out of access.yaml for this node. " +
                              "Nothing was changed"
                          )
                        )
                        _ <- IO.raiseUnless(
                          !AccessPolicy.limitsNames(policy) ||
                            AccessPolicy.agentCanLimitNames(version)
                        )(
                          new RuntimeException(
                            s"its agent is $version, which cannot limit roles to names (agents " +
                              s"${AccessPolicy.MinAgentForLimits} or later can) and would refuse every call " +
                              "under this policy: orphera deploy-agent first, " +
                              "or take limits out of access.yaml for this node. Nothing was changed"
                          )
                        )
                        _ <- AccessPolicy
                          .limitMinAgent(policy)
                          .filterNot((min, _) =>
                            AccessPolicy.atLeast(version, min)
                          )
                          .fold(IO.unit)((min, kinds) =>
                            IO.raiseError(
                              new RuntimeException(
                                s"its agent is $version, which cannot limit roles by ${kinds.mkString(", ")} (agents " +
                                  s"$min or later can) and would refuse every call " +
                                  "under this policy: orphera deploy-agent first, " +
                                  s"or take the ${kinds.mkString(" and ")} limits out of access.yaml for this node. Nothing was changed"
                              )
                            )
                          )
                        _ <- IO.raiseUnless(
                          !AccessPolicy.usesKerberos(policy) ||
                            AccessPolicy.agentCanUseKerberos(version)
                        )(
                          new RuntimeException(
                            s"its agent is $version, which cannot check Kerberos tickets (the Go agent " +
                              s"${AccessPolicy.MinAgentForKerberos} or later can, built with make GOTAGS=krb, and the Scala agent " +
                              s"${AccessPolicy.MinScalaAgentForKerberos} or later) and would refuse every call " +
                              "under this policy: orphera deploy-agent first, " +
                              "or put this node on Kerberos mode off in access.yaml. Nothing was changed"
                          )
                        )
                        _ <- IO.raiseUnless(
                          AccessPolicy
                            .unknownOperations(policy, version)
                            .isEmpty
                        )(
                          new RuntimeException(
                            s"its agent is $version, which does not know the operation " +
                              s"${AccessPolicy.unknownOperations(policy, version).mkString(", ")} " +
                              "and would refuse every call under this policy: orphera deploy-agent first. " +
                              "Nothing was changed"
                          )
                        )
                        _ <- AccessPolicy.placeOn(
                          node,
                          sshUser,
                          sshKeyPath,
                          policy,
                          AccessPolicy.revokedText(spec),
                          say(node)
                        )
                      yield ()
                yield ()
              }
            }
            .flatMap(summary(_, if dryRun then "Checked" else "Policy placed"))

  /** `orphera policy-info`: reads the policy each node holds over SSH and says
    * whether it is the one `access.yaml` gives that node. Changes nothing;
    * returns whether every node matches.
    */
  def policyInfo(
      nodes: List[Node],
      sshUser: String,
      sshKeyPath: Option[String],
      policyFile: Option[String]
  ): IO[Boolean] =
    val path = policyFile
      .map(java.nio.file.Paths.get(_))
      .getOrElse(AccessPolicy.defaultFile)
    val names = Inventory.all.map(_.name)
    AccessPolicy
      .read(path)
      .flatMap(spec =>
        AccessPolicy.check(spec, Inventory.groups, names).map(_ => spec)
      ) match
      case Left(err)   => IO.println(s"Error: $err.").as(false)
      case Right(spec) =>
        val expectedRevoked =
          spec.revoked.map(orphera.common.Policy.normaliseSerial(_)).toSet
        def verdict(
            outcome: Either[Throwable, Either[String, List[String]]]
        ): (Boolean, List[String]) =
          outcome match
            case Right(Right(Nil))   => (true, List("in step with access.yaml"))
            case Right(Right(diffs)) => (false, diffs)
            case Right(Left(err))    => (false, List(err))
            case Left(e)             =>
              (false, List(s"could not read the policy: ${e.getMessage}"))
        nodes
          .parTraverse { node =>
            for
              version <- NodeClient
                .getVersion(node)
                .attempt
                .map(_.getOrElse("unknown"))
              outcome <- (for
                expected <- IO.fromEither(
                  AccessPolicy
                    .policyFor(spec, node.name, Inventory.groups, names)
                    .left
                    .map(new RuntimeException(_))
                )
                held <- AccessPolicy.heldOn(node, sshUser, sshKeyPath)
              yield held.map(h =>
                AccessPolicy.compare(expected, expectedRevoked, h)
              )).attempt
              result = verdict(outcome)
              _ <- IO.println(
                (s"agent $version" :: result._2)
                  .map(l => s"[${node.name}] $l")
                  .mkString("\n")
              )
            yield result._1
          }
          .flatMap { oks =>
            val bad = oks.count(!_)
            IO.println(
              s"${oks.size - bad} of ${oks.size} nodes match access.yaml" +
                (if bad > 1 then s"; $bad do not"
                 else if bad == 1 then "; 1 does not"
                 else "")
            ).as(bad == 0)
          }

  def teardownAgent(
      nodes: List[Node],
      sshUser: String,
      sshKeyPath: Option[String],
      purgeConfig: Boolean = false
  ): IO[Unit] =
    nodes.parTraverse_ { node =>
      SshDeployer.teardown(
        node,
        sshUser,
        sshKeyPath,
        purgeConfig,
        line => IO.println(s"[${node.name}] $line")
      )
    }

  def fetchFile(
      nodes: List[Node],
      remotePath: String,
      localDir: java.nio.file.Path
  ): IO[Unit] =
    IO.blocking(java.nio.file.Files.createDirectories(localDir))
      .attempt
      .flatMap {
        case Left(e) =>
          IO.println(
            s"Error: cannot create the output directory $localDir: ${Option(e.getMessage).getOrElse(e.toString)}. Nothing was fetched."
          )
        case Right(_) => fetchInto(nodes, remotePath, localDir)
      }

  private def fetchInto(
      nodes: List[Node],
      remotePath: String,
      localDir: java.nio.file.Path
  ): IO[Unit] =
    nodes.parTraverse_ { node =>
      val localPath = localDir.resolve(
        s"${node.name}-${java.nio.file.Paths.get(remotePath).getFileName}"
      )
      NodeClient
        .fetchFile(node, remotePath, localPath)
        .flatMap {
          case Right(metadata) =>
            IO.println(
              s"[${node.name}] Fetched ${remotePath} -> $localPath (owner=${metadata.owner}, mode=0${java.lang.Long.toOctalString(metadata.mode.toLong)})"
            )
          case Left(err) =>
            ConsoleRenderer.nodeFailed(node, s"FAILED: $err")
        }
        .handleErrorWith(e =>
          ConsoleRenderer.nodeFailed(node, NodeError.line(e))
        )
    }

  /** Facts from every node. Every node is tried; if any fail, the error names
    * each of them (`[tst7] unreachable: UNAVAILABLE: io exception`) rather than
    * passing on the first bare gRPC status, which does not say which node it
    * came from.
    */
  def gatherFacts(nodes: List[Node]): IO[Map[String, Facts]] =
    nodes
      .parTraverse { node =>
        NodeClient.gatherFacts(node).attempt.map(node -> _)
      }
      .flatMap { results =>
        val failed = results.collect { case (node, Left(e)) =>
          s"[${node.name}] ${NodeError.line(e)}"
        }
        if failed.nonEmpty then
          IO.raiseError(new RuntimeException(failed.mkString("\n")))
        else
          IO.pure(results.collect { case (node, Right(facts)) =>
            node.name -> facts
          }.toMap)
      }

  def getVersions(nodes: List[Node]): IO[Map[String, String]] =
    nodes
      .parTraverse { node =>
        NodeClient.getVersion(node).attempt.map(result => node.name -> result)
      }
      .map(_.collect {
        case (name, Right(v)) => name -> v
        case (name, Left(e))  => name -> NodeError.line(e)
      }.toMap)

  def whoAmIs(nodes: List[Node]): IO[Map[String, Whoami.Answer]] =
    nodes
      .parTraverse(node => NodeClient.whoAmI(node).map(node.name -> _))
      .map(_.toMap)

  def shutdown(nodes: List[Node], delaySeconds: Int = 5): IO[Unit] =
    val protectedNodes = nodes.filter(Inventory.neverReboot)
    val allowed = nodes.filterNot(Inventory.neverReboot)
    protectedNodes.traverse_(n =>
      IO.println(
        s"[${n.name}] skipped: never-reboot is set in the inventory, so it is not shut down"
      )
    ) >>
      allowed.parTraverse_ { node =>
        NodeClient
          .shutdown(
            node,
            delaySeconds,
            line => IO.println(s"[${node.name}] $line")
          )
          .handleErrorWith(e =>
            ConsoleRenderer.nodeFailed(node, NodeError.line(e))
          )
      }

  def getUptimes(
      nodes: List[Node]
  ): IO[Map[String, Either[Throwable, UptimeInfo]]] =
    nodes
      .parTraverse { node =>
        NodeClient.getUptime(node).attempt.map(result => node.name -> result)
      }
      .map(_.toMap)

  def getThreadInfos(
      nodes: List[Node],
      resetPeak: Boolean
  ): IO[Map[String, Either[Throwable, ThreadInfo]]] =
    nodes
      .parTraverse { node =>
        NodeClient
          .getThreadInfo(node, resetPeak)
          .attempt
          .map(result => node.name -> result)
      }
      .map(_.toMap)
