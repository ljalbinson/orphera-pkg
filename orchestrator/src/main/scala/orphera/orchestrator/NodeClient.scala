// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.io.File

import scala.concurrent.duration.*

import cats.effect.*

import fs2.grpc.syntax.all.*

import io.grpc.{
  CallOptions,
  Channel,
  ClientCall,
  ClientInterceptor,
  ForwardingClientCall,
  ForwardingClientCallListener,
  Metadata,
  MethodDescriptor,
  Status
}
import io.grpc.netty.shaded.io.grpc.netty.{GrpcSslContexts, NettyChannelBuilder}
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder

import orphera.common.*

object NodeClient:

  /** The TLS settings every connection to an agent starts from, before the CA
    * and the client certificate are added. Kept apart so that TlsGroupsCheck
    * can look at what the client offers in its handshake: with
    * grpc-netty-shaded 1.83.0 or later that includes the post-quantum hybrid
    * key exchange X25519MLKEM768.
    */
  def clientContextBuilder(): SslContextBuilder = GrpcSslContexts.forClient()

  private def channelBuilder(node: Node): NettyChannelBuilder =
    Installation.caCertProblem.foreach(problem =>
      throw new IllegalStateException(problem)
    )
    // The client certificate, when this orchestrator has one, for agents that
    // require it (mutual TLS: `issue-certs --client-auth`).
    val trusting = clientContextBuilder()
      .trustManager(new File(Installation.caCert))
    val sslContext =
      (if ClientCert.present then
         trusting.keyManager(
           new File(Installation.clientCert),
           new File(Installation.clientKey)
         )
       else trusting).build()

    NettyChannelBuilder
      .forTarget(s"dns:///${node.host}:${node.port}")
      .sslContext(sslContext)

  private def authMetadata(node: Node): Metadata =
    val metadata = new Metadata()
    metadata.put(Auth.TokenKey, AgentToken.current)
    Kerberos.attach(metadata, node.host)
    metadata

  def installPackages(
      node: Node,
      packages: List[String],
      updateCache: Boolean,
      onEvent: Event => IO[Unit]
  ): IO[Unit] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub
          .install(InstallPackages(packages, updateCache), authMetadata(node))
          .evalMap(e => onEvent(Secrets.mask(e)))
          .compile
          .drain
      }

  def removePackages(
      node: Node,
      packages: List[String],
      purge: Boolean,
      onEvent: Event => IO[Unit]
  ): IO[Unit] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub
          .remove(RemovePackages(packages, purge), authMetadata(node))
          .evalMap(e => onEvent(Secrets.mask(e)))
          .compile
          .drain
      }

  def autoRemove(
      node: Node,
      purge: Boolean,
      onEvent: Event => IO[Unit]
  ): IO[Unit] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub
          .runAutoRemove(AutoRemove(purge), authMetadata(node))
          .evalMap(e => onEvent(Secrets.mask(e)))
          .compile
          .drain
      }

  def distUpgrade(
      node: Node,
      updateCache: Boolean,
      onEvent: Event => IO[Unit]
  ): IO[Unit] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub
          .runDistUpgrade(DistUpgrade(updateCache), authMetadata(node))
          .evalMap(e => onEvent(Secrets.mask(e)))
          .compile
          .drain
      }

  private def localSha256(path: java.nio.file.Path): IO[String] =
    IO.blocking {
      val digest = java.security.MessageDigest.getInstance("SHA-256")
      val bytes = java.nio.file.Files.readAllBytes(path)
      digest.digest(bytes).map(b => f"$b%02x").mkString
    }

  def copyFile(
      node: Node,
      localPath: java.nio.file.Path,
      destPath: String,
      owner: String,
      group: String,
      mode: Int,
      onEvent: Event => IO[Unit]
  ): IO[Unit] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        val metadata = authMetadata(node)

        for
          hash <- localSha256(localPath)

          checkResult <- stub.checkFile(
            FileCheck(destPath, hash, owner, group, mode),
            metadata
          )

          _ <-
            if !checkResult.needsCopy then
              onEvent(
                Event(
                  Event.Kind.RESULT,
                  s"Skipped: ${checkResult.reason}",
                  exitCode = 0,
                  success = true
                )
              )
            else
              val metadataChunk =
                FileChunk(
                  FileChunk.Payload
                    .Metadata(FileMetadata(destPath, owner, group, mode))
                )

              val contentChunks =
                fs2.io.file
                  .Files[IO]
                  .readAll(fs2.io.file.Path.fromNioPath(localPath))
                  .chunkN(64 * 1024)
                  .map(chunk =>
                    FileChunk(
                      FileChunk.Payload.Content(
                        com.google.protobuf.ByteString.copyFrom(chunk.toArray)
                      )
                    )
                  )

              val requestStream =
                fs2.Stream.emit(metadataChunk) ++ contentChunks

              stub
                .copyFile(requestStream, metadata)
                .evalMap(e => onEvent(Secrets.mask(e)))
                .compile
                .drain
        yield ()
      }

  /** Pushes raw bytes already in memory, verbatim — no local file, no
    * idempotent pre-check (a freshly generated file, e.g. a keyring, should
    * always be pushed, not skipped because a stale version happens to match by
    * coincidence). Used by Task.DistributeFile.
    */
  def copyBytes(
      node: Node,
      content: Array[Byte],
      destPath: String,
      owner: String,
      group: String,
      mode: Int,
      onEvent: Event => IO[Unit]
  ): IO[Unit] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        val metadata = authMetadata(node)
        val metadataChunk = FileChunk(
          FileChunk.Payload.Metadata(FileMetadata(destPath, owner, group, mode))
        )
        val contentChunk = FileChunk(
          FileChunk.Payload
            .Content(com.google.protobuf.ByteString.copyFrom(content))
        )
        val requestStream =
          fs2.Stream.emit(metadataChunk) ++ fs2.Stream.emit(contentChunk)
        val hash = java.security.MessageDigest
          .getInstance("SHA-256")
          .digest(content)
          .map(b => f"$b%02x")
          .mkString

        // As copyFile: a file that already has this content, owner, group
        // and mode is not sent again ("Skipped: unchanged"), which is also how
        // a write_file task tells that it changed nothing.
        stub
          .checkFile(FileCheck(destPath, hash, owner, group, mode), metadata)
          .flatMap { check =>
            if !check.needsCopy then
              onEvent(
                Event(
                  Event.Kind.RESULT,
                  s"Skipped: ${check.reason}",
                  exitCode = 0,
                  success = true
                )
              )
            else
              stub
                .copyFile(requestStream, metadata)
                .evalMap(e => onEvent(Secrets.mask(e)))
                .compile
                .drain
          }
      }

  /** Simple boolean health-probe wrapper around CheckFile: true if the remote
    * file's content hash matches expectedSha256 exactly.
    */
  def checkFile(
      node: Node,
      remotePath: String,
      expectedSha256: String
  ): IO[Boolean] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub
          .checkFile(
            FileCheck(remotePath, expectedSha256, "", "", 0),
            authMetadata(node)
          )
          .map(result => !result.needsCopy)
      }

  def applyNetworkConfig(
      node: Node,
      confirmTimeoutSeconds: Int,
      onEvent: Event => IO[Unit]
  ): IO[Unit] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        val metadata = authMetadata(node)

        for
          result <- stub.reloadNetwork(
            NetworkReload(confirmTimeoutSeconds),
            metadata
          )
          _ <- onEvent(
            Event(
              Event.Kind.PROGRESS,
              s"Reload applied, backup ${result.backupId}"
            )
          )

          _ <- IO.sleep(3.seconds)

          verifyResult <- stub
            .checkFile(FileCheck("/etc/hostname", "", "", "", 0), metadata)
            .attempt

          _ <- verifyResult match
            case Right(_) =>
              stub.confirmNetwork(NetworkConfirm(result.backupId), metadata) >>
                onEvent(
                  Event(
                    Event.Kind.RESULT,
                    "Confirmed — connectivity OK",
                    exitCode = 0,
                    success = true
                  )
                )
            case Left(err) =>
              onEvent(
                Event(
                  Event.Kind.RESULT,
                  s"Connectivity check failed, not confirming: ${err.getMessage}",
                  exitCode = 1,
                  success = false
                )
              )
        yield ()
      }

  def deployDeb(
      node: Node,
      localDebPath: java.nio.file.Path,
      remoteDebPath: String,
      onEvent: Event => IO[Unit]
  ): IO[Unit] =
    for
      _ <- copyFile(
        node,
        localDebPath,
        remoteDebPath,
        "root",
        "root",
        420,
        onEvent
      )
      _ <- installDeb(node, remoteDebPath, onEvent)
    yield ()

  private def installDeb(
      node: Node,
      remotePath: String,
      onEvent: Event => IO[Unit]
  ): IO[Unit] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub
          .installDebPackage(InstallDeb(remotePath), authMetadata(node))
          .evalMap(e => onEvent(Secrets.mask(e)))
          .compile
          .drain
          .handleErrorWith { err =>
            onEvent(
              Event(
                Event.Kind.RESULT,
                s"Connection lost during install, likely due to agent self-restart — verify agent version manually (${err.getMessage})",
                exitCode = 0,
                success = false
              )
            )
          }
      }

  def reboot(
      node: Node,
      delaySeconds: Int,
      waitForReturn: Boolean,
      waitTimeoutSeconds: Int,
      onLine: String => IO[Unit]
  ): IO[Unit] =
    if Inventory.neverReboot(node) then
      IO.raiseError(
        new IllegalStateException(
          s"${node.name} has never-reboot set in the inventory, so it is not rebooted"
        )
      )
    else
      rebootAllowed(
        node,
        delaySeconds,
        waitForReturn,
        waitTimeoutSeconds,
        onLine
      )

  private def rebootAllowed(
      node: Node,
      delaySeconds: Int,
      waitForReturn: Boolean,
      waitTimeoutSeconds: Int,
      onLine: String => IO[Unit]
  ): IO[Unit] =
    for
      askedAt <- IO.monotonic
      ack <- channelBuilder(node)
        .resource[IO]
        .flatMap(AgentFs2Grpc.stubResource[IO])
        .use(_.triggerReboot(RebootRequest(delaySeconds), authMetadata(node)))

      _ <- onLine(ack.message)

      _ <-
        if !waitForReturn then IO.unit
        else
          onLine("Waiting for host to come back...") >>
            IO.sleep((delaySeconds + 5).seconds) >>
            pollUntilBack(node, waitTimeoutSeconds, onLine) >>
            confirmRebooted(node, askedAt, onLine)
    yield ()

  /** After `reboot --wait` sees the agent answer again: whether the host really
    * rebooted, rather than only the agent restarting. Its uptime must be
    * shorter than the time since the reboot was asked for. Fails if it is not;
    * an agent too old to report uptime gets a line saying the reboot could not
    * be confirmed.
    */
  private def confirmRebooted(
      node: Node,
      askedAt: FiniteDuration,
      onLine: String => IO[Unit]
  ): IO[Unit] =
    for
      now <- IO.monotonic
      uptime <- getUptime(node).attempt
      _ <- uptime match
        case Right(info) =>
          rebootVerdict(info.uptimeSeconds, (now - askedAt).toSeconds)
            .fold(why => IO.raiseError(new RuntimeException(why)), onLine)
        case Left(e) if NodeError.isUnimplemented(e) =>
          onLine(
            "Its agent is too old to report uptime, so the reboot is not confirmed"
          )
        case Left(e) => IO.raiseError(e)
    yield ()

  /** Whether a host whose uptime is `uptimeSeconds`, `sinceAskedSeconds` after
    * the reboot was asked for, rebooted: Right with a line, or Left with why
    * not.
    */
  def rebootVerdict(
      uptimeSeconds: Long,
      sinceAskedSeconds: Long
  ): Either[String, String] =
    Either.cond(
      uptimeSeconds < sinceAskedSeconds,
      s"Rebooted: up ${uptimeSeconds}s, ${sinceAskedSeconds}s after the reboot was asked for",
      s"the agent answers again but the host did not reboot: it has been up ${uptimeSeconds}s, " +
        s"longer than the ${sinceAskedSeconds}s since the reboot was asked for"
    )

  /** Powers the host off after `delaySeconds`. Returns once the agent has
    * acknowledged scheduling it — the host going down afterwards is not
    * confirmed (the agent is the thing being shut down), see `uptime`/ping.
    * Fails, without contacting the node, if it has `never-reboot` set: a host
    * that must not be rebooted must not be powered off either, and powering off
    * is worse, since it cannot be undone remotely.
    */
  def shutdown(
      node: Node,
      delaySeconds: Int,
      onLine: String => IO[Unit]
  ): IO[Unit] =
    if Inventory.neverReboot(node) then
      IO.raiseError(
        new IllegalStateException(
          s"${node.name} has never-reboot set in the inventory, so it is not shut down"
        )
      )
    else shutdownAllowed(node, delaySeconds, onLine)

  private def shutdownAllowed(
      node: Node,
      delaySeconds: Int,
      onLine: String => IO[Unit]
  ): IO[Unit] =
    for
      ack <- channelBuilder(node)
        .resource[IO]
        .flatMap(AgentFs2Grpc.stubResource[IO])
        .use(
          _.triggerShutdown(ShutdownRequest(delaySeconds), authMetadata(node))
        )
      _ <- onLine(ack.message)
    yield ()

  private def pollUntilBack(
      node: Node,
      timeoutSeconds: Int,
      onLine: String => IO[Unit],
      elapsed: Int = 0
  ): IO[Unit] =
    if elapsed >= timeoutSeconds then
      IO.raiseError(
        new RuntimeException(
          s"timed out after ${timeoutSeconds}s waiting for the host to come back"
        )
      )
    else
      channelBuilder(node)
        .resource[IO]
        .flatMap(AgentFs2Grpc.stubResource[IO])
        .use(
          _.checkFile(
            FileCheck("/etc/hostname", "", "", "", 0),
            authMetadata(node)
          )
        )
        .attempt
        .flatMap {
          case Right(_) =>
            onLine(s"Host is back after ~${elapsed}s")
          case Left(_) =>
            IO.sleep(5.seconds) >> pollUntilBack(
              node,
              timeoutSeconds,
              onLine,
              elapsed + 5
            )
        }

  /** Polls `getVersion` until it reports `expectedVersion` or `timeoutSeconds`
    * elapses — closes the gap `deployDeb`/`installDeb` left open:
    * `success = true` on the install's `RESULT` event only ever meant "the
    * detached `dpkg -i` was launched" (it has to run detached — see
    * `installDeb`'s doc comment on why — so the RPC call itself can't wait for
    * the install to actually finish), never "the install completed and the
    * agent is now running the new version." This is the actual confirmation.
    * Same shape as `pollUntilBack` above (poll every 5s, same timeout style),
    * but returns whether it was confirmed rather than just narrating it, so the
    * caller can decide the CLI's exit code on it.
    */
  def pollForVersion(
      node: Node,
      expectedVersion: String,
      timeoutSeconds: Int,
      onLine: String => IO[Unit],
      elapsed: Int = 0
  ): IO[Boolean] =
    if elapsed >= timeoutSeconds then
      onLine(
        s"Timed out after ${timeoutSeconds}s waiting for version $expectedVersion " +
          "(agent may still be mid-install, unreachable, or the install failed — check manually)"
      ).as(false)
    else
      getVersion(node).attempt.flatMap {
        case Right(v) if v == expectedVersion =>
          onLine(s"Confirmed running $v after ~${elapsed}s").as(true)
        case Right(_) =>
          // Reachable but not yet on the new version — still mid
          // install/restart, not a failure yet.
          IO.sleep(5.seconds) >>
            pollForVersion(
              node,
              expectedVersion,
              timeoutSeconds,
              onLine,
              elapsed + 5
            )
        case Left(_) =>
          // Unreachable — expected for a few seconds around the
          // agent's own service restart, same as pollUntilBack's
          // checkFile probe during a reboot.
          IO.sleep(5.seconds) >>
            pollForVersion(
              node,
              expectedVersion,
              timeoutSeconds,
              onLine,
              elapsed + 5
            )
      }

  def fetchFile(
      node: Node,
      remotePath: String,
      localPath: java.nio.file.Path
  ): IO[Either[String, FileMetadata]] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub
          .remoteFetchFile(FetchFile(remotePath), authMetadata(node))
          .compile
          .toList
          .flatMap { chunks =>
            chunks.headOption.flatMap(_.payload.error) match

              case Some(err) =>
                IO.pure(Left(err))

              case None =>
                chunks.headOption.flatMap(_.payload.metadata) match
                  case None =>
                    IO.pure(Left("No metadata received from agent"))
                  case Some(metadata) =>
                    val content = chunks.drop(1).flatMap(_.payload.content)
                    IO.blocking {
                      val out = java.nio.file.Files.newOutputStream(localPath)
                      try content.foreach(c => out.write(c.toByteArray))
                      finally out.close()
                    }.as(Right(metadata))
          }
      }

  /** Same RPC as fetchFile, but returns the content as bytes in memory instead
    * of writing to a local file — used by Task.DistributeFile, which never
    * wants the fetched content to touch local disk.
    */
  def fetchFileBytes(
      node: Node,
      remotePath: String
  ): IO[Either[String, Array[Byte]]] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub
          .remoteFetchFile(FetchFile(remotePath), authMetadata(node))
          .compile
          .toList
          .map { chunks =>
            chunks.headOption.flatMap(_.payload.error) match
              case Some(err) => Left(err)
              case None      =>
                val content = chunks.drop(1).flatMap(_.payload.content)
                Right(content.iterator.flatMap(_.toByteArray).toArray)
          }
      }

  def gatherFacts(node: Node): IO[Facts] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub.gatherFacts(FactsRequest(), authMetadata(node))
      }

  def getVersion(node: Node): IO[String] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub.getVersion(VersionRequest(), authMetadata(node)).map(_.version)
      }

  /** What the agent says about who it took this caller to be: the words it puts
    * in the response trailers of a call (a `GetVersion`, which a refusal does
    * not stop from answering), or why there is no answer.
    */
  def whoAmI(node: Node): IO[Whoami.Answer] =
    val seen = new java.util.concurrent.atomic.AtomicReference[Option[String]](
      None
    )
    channelBuilder(node)
      .intercept(new WhoCapture(seen))
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub.getVersion(VersionRequest(), authMetadata(node)).attempt
      }
      .attempt
      .map { outcome =>
        val failure = outcome.fold(
          e => Some(NodeError.line(e)),
          _.left.toOption.map(e => NodeError.line(e))
        )
        Whoami.Answer(seen.get, failure)
      }

  private final class WhoCapture(
      seen: java.util.concurrent.atomic.AtomicReference[Option[String]]
  ) extends ClientInterceptor:
    override def interceptCall[ReqT, RespT](
        method: MethodDescriptor[ReqT, RespT],
        options: CallOptions,
        next: Channel
    ): ClientCall[ReqT, RespT] =
      new WhoCall(next.newCall(method, options), seen)

  private final class WhoCall[ReqT, RespT](
      delegate: ClientCall[ReqT, RespT],
      seen: java.util.concurrent.atomic.AtomicReference[Option[String]]
  ) extends ForwardingClientCall.SimpleForwardingClientCall[ReqT, RespT](
        delegate
      ):
    override def start(
        listener: ClientCall.Listener[RespT],
        headers: Metadata
    ): Unit =
      super.start(new WhoListener(listener, seen), headers)

  private final class WhoListener[RespT](
      delegate: ClientCall.Listener[RespT],
      seen: java.util.concurrent.atomic.AtomicReference[Option[String]]
  ) extends ForwardingClientCallListener.SimpleForwardingClientCallListener[
        RespT
      ](delegate):
    override def onClose(status: Status, trailers: Metadata): Unit =
      Option(trailers)
        .flatMap(t => Option(t.get(Auth.WhoKey)))
        .foreach(v => seen.set(Some(v)))
      super.onClose(status, trailers)

  def getUptime(node: Node): IO[UptimeInfo] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub.getUptime(UptimeRequest(), authMetadata(node))
      }

  /** The agent's `ObserveNode`: what it read for each item, by the item's id
    * (an item that could not be read is left out, with its error in the second
    * map). Raises UNIMPLEMENTED on an agent that does not have it.
    */
  def observeNode(
      node: Node,
      items: List[(Int, Apply.Probe)]
  ): IO[(Map[Int, Map[String, String]], Map[Int, String])] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub.observeNode(
          ObserveRequest(
            items.map((i, p) =>
              Observation(
                id = i,
                kind = p.kind,
                target = p.target,
                extra = p.extra,
                args = p.args
              )
            )
          ),
          authMetadata(node)
        )
      }
      .map { reply =>
        val (bad, good) = reply.items.partition(_.error.nonEmpty)
        (
          good.map(o => o.id -> o.values).toMap,
          bad.map(o => o.id -> o.error).toMap
        )
      }

  private def fileAction(c: FileChange): FileAction =
    import FileChange.*
    FileAction(c match
      case MakeDirectory(p, m, o, g) =>
        FileAction.Action.MakeDirectory(
          orphera.common.MakeDirectory(p, m, o, g)
        )
      case SetAttributes(p, m, o, g) =>
        FileAction.Action.SetAttributes(
          orphera.common.SetAttributes(p, m, o, g)
        )
      case RemovePath(p, d, r) =>
        FileAction.Action.RemovePath(orphera.common.RemovePath(p, d, r))
      case MakeSymlink(p, t) =>
        FileAction.Action.MakeSymlink(orphera.common.MakeSymlink(p, t))
      case SetSysctl(k, v) =>
        FileAction.Action.SetSysctl(orphera.common.SetSysctl(k, v))
      case LoadModule(n) =>
        FileAction.Action.LoadModule(orphera.common.LoadModule(n))
      case ReplaceText(p, c, h, m, o, src) =>
        FileAction.Action.ReplaceText(
          orphera.common.ReplaceText(p, c, h, m, o, src)
        ))

  /** The agent's `ApplyFiles`: makes the changes in order and raises, naming
    * the one that failed, if one does. Raises UNIMPLEMENTED on an agent that
    * does not have it.
    */
  def applyFiles(node: Node, changes: List[FileChange]): IO[Unit] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub.applyFiles(
          ApplyFilesRequest(changes.map(fileAction)),
          authMetadata(node)
        )
      }
      .flatMap(reply =>
        if reply.error.isEmpty then IO.unit
        else IO.raiseError(new RuntimeException(reply.error))
      )

  private def accessAction(c: AccessChange): AccessAction =
    import AccessChange.*
    import orphera.common as pb
    AccessAction(c match
      case CreateUser(n, u, g, gs, h, sh, sys, ch) =>
        AccessAction.Action.CreateUser(
          pb.CreateUser(n, u, g, gs, h, sh, sys, ch)
        )
      case ModifyUser(n, u, g, gs, h, sh) =>
        AccessAction.Action.ModifyUser(pb.ModifyUser(n, u, g, gs, h, sh))
      case DeleteUser(n) => AccessAction.Action.DeleteUser(pb.DeleteUser(n))
      case CreateGroup(n, g, sys) =>
        AccessAction.Action.CreateGroup(pb.CreateGroup(n, g, sys))
      case ModifyGroup(n, g) =>
        AccessAction.Action.ModifyGroup(pb.ModifyGroup(n, g))
      case DeleteGroup(n) => AccessAction.Action.DeleteGroup(pb.DeleteGroup(n))
      case AddAuthorizedKey(u, k) =>
        AccessAction.Action.AddAuthorizedKey(pb.AddAuthorizedKey(u, k))
      case RemoveAuthorizedKey(u, k) =>
        AccessAction.Action.RemoveAuthorizedKey(pb.RemoveAuthorizedKey(u, k))
      case ReplaceFstab(c, h) =>
        AccessAction.Action.ReplaceFstab(pb.ReplaceFstab(c, h))
      case MountPath(p, d) => AccessAction.Action.MountPath(pb.MountPath(p, d))
      case Remount(p)      => AccessAction.Action.Remount(pb.Remount(p))
      case Unmount(p)      => AccessAction.Action.Unmount(pb.Unmount(p)))

  private def softwareAction(c: SoftwareChange): SoftwareAction =
    import SoftwareChange.*
    import orphera.common as pb
    SoftwareAction(c match
      case InstallPackage(n, v, u) =>
        SoftwareAction.Action.PackageInstall(pb.PackageInstall(n, v, u))
      case RemovePackage(n) =>
        SoftwareAction.Action.PackageRemove(pb.PackageRemove(n))
      case ControlUnit(u, v) =>
        SoftwareAction.Action.UnitControl(pb.UnitControl(u, v))
      case ReloadUnits =>
        SoftwareAction.Action.ReloadUnits(pb.ReloadUnits()))

  /** The agent's `ApplySoftware`: makes the changes in order and raises, naming
    * the one that failed, if one does. Raises UNIMPLEMENTED on an agent that
    * does not have it.
    */
  def applySoftware(node: Node, changes: List[SoftwareChange]): IO[Unit] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub.applySoftware(
          ApplySoftwareRequest(changes.map(softwareAction)),
          authMetadata(node)
        )
      }
      .flatMap(reply =>
        if reply.error.isEmpty then IO.unit
        else IO.raiseError(new RuntimeException(reply.error))
      )

  private def containerAction(c: ContainerChange): ContainerAction =
    import orphera.common as pb
    ContainerAction(c match
      case ContainerChange.RemoveContainer(n) =>
        ContainerAction.Action.RemoveContainer(pb.RemoveContainer(n))
      case ContainerChange.RemoveImage(i) =>
        ContainerAction.Action.RemoveImage(pb.RemoveImage(i))
      case ContainerChange.Pull(i, h) =>
        ContainerAction.Action.PullImage(pb.PullImage(image = i, hint = h)))

  /** The agent's `ApplyContainers`: makes the changes in order and raises,
    * naming the one that failed, if one does. Raises UNIMPLEMENTED on an agent
    * that does not have it.
    */
  def applyContainers(node: Node, changes: List[ContainerChange]): IO[Unit] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub.applyContainers(
          ApplyContainersRequest(changes.map(containerAction)),
          authMetadata(node)
        )
      }
      .flatMap(reply =>
        if reply.error.isEmpty then IO.unit
        else IO.raiseError(new RuntimeException(reply.error))
      )

  private def rabbitAction(c: RabbitChange): RabbitAction =
    import orphera.common as pb
    RabbitAction(c match
      case RabbitChange.Ensure(v, u, p) =>
        RabbitAction.Action.Ensure(pb.EnsureRabbitAccount(v, u, p))
      case RabbitChange.Drop(v, u) =>
        RabbitAction.Action.Drop(pb.DropRabbitAccount(v, u)))

  /** The agent's `ApplyRabbit`: makes the changes in order and raises, naming
    * the one that failed, if one does. Raises UNIMPLEMENTED on an agent that
    * does not have it.
    */
  def applyRabbit(node: Node, changes: List[RabbitChange]): IO[Unit] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub.applyRabbit(
          ApplyRabbitRequest(changes.map(rabbitAction)),
          authMetadata(node)
        )
      }
      .flatMap(reply =>
        if reply.error.isEmpty then IO.unit
        else IO.raiseError(new RuntimeException(reply.error))
      )

  private def keystoneAccess(
      e: ApplyResource.KeystoneEntries
  ): orphera.common.KeystoneAccess =
    orphera.common.KeystoneAccess(
      url = e.keystone,
      ca = e.ca,
      adminPassword = e.adminPassword.reveal
    )

  private def keystoneAction(c: KeystoneChange): KeystoneAction =
    import orphera.common as pb
    KeystoneAction(c match
      case KeystoneChange.Ensure(e) =>
        KeystoneAction.Action.Ensure(
          pb.EnsureKeystoneEntries(
            keystone = Some(keystoneAccess(e)),
            name = e.name,
            password = e.password.reveal,
            project = e.project,
            roles = e.roles,
            services = e.services.map(sv =>
              pb.KeystoneServiceSpec(
                name = sv.name,
                serviceType = sv.serviceType,
                url = sv.url,
                adminUrl = sv.adminUrl.getOrElse("")
              )
            ),
            domain = e.domain.map(d =>
              pb.KeystoneDomainSpec(
                name = d.name,
                description = d.description,
                admin = d.adminUser,
                password = d.adminPassword.reveal
              )
            )
          )
        )
      case KeystoneChange.Remove(e) =>
        KeystoneAction.Action.Remove(
          pb.RemoveKeystoneEntries(
            keystone = Some(keystoneAccess(e)),
            name = e.name,
            serviceTypes = e.services.map(_.serviceType),
            domain = e.domain.fold("")(_.name)
          )
        ))

  /** The agent's `ApplyKeystone`: makes the changes in order and raises, naming
    * the one that failed, if one does. Raises UNIMPLEMENTED on an agent that
    * does not have it.
    */
  def applyKeystone(node: Node, changes: List[KeystoneChange]): IO[Unit] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub.applyKeystone(
          ApplyKeystoneRequest(changes.map(keystoneAction)),
          authMetadata(node)
        )
      }
      .flatMap(reply =>
        if reply.error.isEmpty then IO.unit
        else IO.raiseError(new RuntimeException(reply.error))
      )

  private def openstackAccess(
      keystone: String,
      ca: String,
      adminPassword: Secret
  ): orphera.common.KeystoneAccess =
    orphera.common.KeystoneAccess(
      url = keystone,
      ca = ca,
      adminPassword = adminPassword.reveal
    )

  private def openstackAction(c: OpenstackChange): OpenstackAction =
    import orphera.common as pb
    def access(f: ApplyResource.OpenstackFlavor) =
      Some(openstackAccess(f.keystone, f.ca, f.adminPassword))
    // The admin owns a key pair unless another user is named; the agent takes
    // an empty user for the admin.
    def owner(k: ApplyResource.OpenstackKeypair): (String, String) =
      if k.user == "admin" then ("", "") else (k.user, k.password.reveal)
    OpenstackAction(c match
      case OpenstackChange.EnsureFlavor(f) =>
        OpenstackAction.Action.EnsureFlavor(
          pb.EnsureOpenstackFlavor(
            keystone = access(f),
            id = f.flavorId,
            name = f.name,
            ram = f.ram,
            vcpus = f.vcpus,
            disk = f.disk
          )
        )
      case OpenstackChange.RemoveFlavor(f) =>
        OpenstackAction.Action.RemoveFlavor(
          pb.RemoveOpenstackFlavor(keystone = access(f), id = f.flavorId)
        )
      case OpenstackChange.EnsureKeypair(k) =>
        val (user, password) = owner(k)
        OpenstackAction.Action.EnsureKeypair(
          pb.EnsureOpenstackKeypair(
            keystone = Some(openstackAccess(k.keystone, k.ca, k.adminPassword)),
            name = k.name,
            user = user,
            password = password,
            project = k.project,
            privateKeyFile = k.privateKeyFile.getOrElse("")
          )
        )
      case OpenstackChange.RemoveKeypair(k) =>
        val (user, password) = owner(k)
        OpenstackAction.Action.RemoveKeypair(
          pb.RemoveOpenstackKeypair(
            keystone = Some(openstackAccess(k.keystone, k.ca, k.adminPassword)),
            name = k.name,
            user = user,
            password = password,
            project = k.project
          )
        )
      case OpenstackChange.EnsureImage(i) =>
        OpenstackAction.Action.EnsureImage(
          pb.EnsureOpenstackImage(
            keystone = Some(openstackAccess(i.keystone, i.ca, i.adminPassword)),
            name = i.name,
            file = i.file,
            tags = i.tags,
            properties = i.properties,
            diskFormat = i.diskFormat,
            visibility = i.visibility,
            replace = i.replace
          )
        )
      case OpenstackChange.RemoveImage(i) =>
        OpenstackAction.Action.RemoveImage(
          pb.RemoveOpenstackImage(
            keystone = Some(openstackAccess(i.keystone, i.ca, i.adminPassword)),
            name = i.name,
            tags = i.tags
          )
        )
      case OpenstackChange.EnsureNetwork(n) =>
        OpenstackAction.Action.EnsureNetwork(
          pb.EnsureOpenstackNetwork(
            keystone = Some(openstackAccess(n.keystone, n.ca, n.adminPassword)),
            name = n.name,
            project = n.project,
            flat = n.flat.getOrElse(""),
            shared = n.shared,
            external = n.external,
            subnet = n.subnet.map(sn =>
              pb.OpenstackSubnet(
                name = sn.name,
                cidr = sn.cidr,
                gateway = sn.gateway.getOrElse(""),
                poolStart = sn.pool.fold("")(_._1),
                poolEnd = sn.pool.fold("")(_._2),
                dhcp = sn.dhcp
              )
            )
          )
        )
      case OpenstackChange.RemoveNetwork(n) =>
        OpenstackAction.Action.RemoveNetwork(
          pb.RemoveOpenstackNetwork(
            keystone = Some(openstackAccess(n.keystone, n.ca, n.adminPassword)),
            name = n.name,
            project = n.project
          )
        )
      case OpenstackChange.EnsureSecurityGroup(g) =>
        OpenstackAction.Action.EnsureSecurityGroup(
          pb.EnsureOpenstackSecurityGroup(
            keystone = Some(openstackAccess(g.keystone, g.ca, g.adminPassword)),
            name = g.name,
            project = g.project,
            description = g.description,
            rules = g.rules.map((proto, port) =>
              pb.SecurityGroupRule(protocol = proto, port = port.getOrElse(0))
            )
          )
        )
      case OpenstackChange.RemoveSecurityGroup(g) =>
        OpenstackAction.Action.RemoveSecurityGroup(
          pb.RemoveOpenstackSecurityGroup(
            keystone = Some(openstackAccess(g.keystone, g.ca, g.adminPassword)),
            name = g.name,
            project = g.project
          )
        ))

  /** The agent's `ApplyOpenstack`: makes the changes in order and raises,
    * naming the one that failed, if one does. Raises UNIMPLEMENTED on an agent
    * that does not have it.
    */
  def applyOpenstack(node: Node, changes: List[OpenstackChange]): IO[Unit] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub.applyOpenstack(
          ApplyOpenstackRequest(changes.map(openstackAction)),
          authMetadata(node)
        )
      }
      .flatMap(reply =>
        if reply.error.isEmpty then IO.unit
        else IO.raiseError(new RuntimeException(reply.error))
      )

  /** The agent's `ApplyIronic`: the steps on a node of the Ironic on that node,
    * in order, each change of state waited for up to `timeout` seconds; raises,
    * saying which step failed and why.
    */
  def applyIronic(
      node: Node,
      n: ApplyResource.IronicNode,
      steps: List[IronicPlan.Step],
      timeout: Int
  ): IO[Unit] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub.applyIronic(
          ApplyIronicRequest(
            access = Some(
              orphera.common.IronicAccess(n.url, n.user, n.password.reveal)
            ),
            actions = steps.map(ironicAction),
            timeoutSeconds = timeout
          ),
          authMetadata(node)
        )
      }
      .flatMap(reply =>
        if reply.error.isEmpty then IO.unit
        else IO.raiseError(new RuntimeException(reply.error))
      )

  private def ironicAction(s: IronicPlan.Step): IronicAction =
    import orphera.common as pb
    def spec(w: IronicPlan.Wanted) =
      Some(
        pb.IronicNodeSpec(
          name = w.name,
          ipmiAddress = w.bmc.address,
          ipmiPort = w.bmc.port,
          ipmiUsername = w.bmc.username,
          ipmiPassword = w.bmc.password.reveal,
          bootMode = w.bootMode
        )
      )
    def named(n: String) = pb.IronicNodeName(n)
    IronicAction(s match
      case IronicPlan.Step.Create(w) =>
        IronicAction.Action.Create(pb.CreateIronicNode(spec(w)))
      case IronicPlan.Step.AddPort(n, mac) =>
        IronicAction.Action.AddPort(pb.AddIronicPort(n, mac.toLowerCase))
      case IronicPlan.Step.SetBmc(w) =>
        IronicAction.Action.SetBmc(pb.SetIronicBmc(spec(w)))
      case IronicPlan.Step.ClearMaintenance(n) =>
        IronicAction.Action.ClearMaintenance(named(n))
      case IronicPlan.Step.Manage(n)   => IronicAction.Action.Manage(named(n))
      case IronicPlan.Step.Provide(n)  => IronicAction.Action.Provide(named(n))
      case IronicPlan.Step.Undeploy(n) => IronicAction.Action.Undeploy(named(n))
      case IronicPlan.Step.Delete(n)   => IronicAction.Action.Delete(named(n))
      case IronicPlan.Step.Deploy(w)   =>
        IronicAction.Action.Deploy(
          pb.DeployIronicNode(
            w.name,
            w.image.url,
            w.image.sha256.toLowerCase,
            w.configdrive
          )
        ))

  private def certAction(c: CertSpec): CertAction =
    import orphera.common as pb
    CertAction(c match
      case CertSpec.Ca(dir, cn, days, bits) =>
        CertAction.Action.EnsureCa(pb.EnsureCa(dir, cn, days, bits))
      case CertSpec.ServerCertificate(
            key,
            cert,
            caCert,
            caKey,
            cn,
            dns,
            ips,
            days,
            renew,
            bits
          ) =>
        CertAction.Action.EnsureServerCertificate(
          pb.EnsureServerCertificate(
            key,
            cert,
            caCert,
            caKey,
            cn,
            dns,
            ips,
            days,
            renew,
            bits
          )
        )
      case CertSpec.Request(key, csr, cn, bits, keyMode, csrMode) =>
        CertAction.Action.EnsureRequest(
          pb.EnsureCertificateRequest(key, csr, cn, bits, keyMode, csrMode)
        )
      case CertSpec.Sign(
            csr,
            cert,
            caCert,
            caKey,
            caCopy,
            dns,
            ips,
            days,
            renew,
            subCa,
            clientAuth
          ) =>
        CertAction.Action.SignRequest(
          pb.SignCertificateRequest(
            csr,
            cert,
            caCert,
            caKey,
            caCopy,
            dns,
            ips,
            days,
            renew,
            subCa,
            clientAuth
          )
        )
      case CertSpec.Chain(cert, ca, chain, key, caCopy, mode) =>
        CertAction.Action.EnsureChain(
          pb.EnsureCertificateChain(cert, ca, chain, key, caCopy, mode)
        )
      case CertSpec.Trust(ca, name) =>
        CertAction.Action.TrustCa(pb.TrustCa(ca, name))
      case CertSpec.TrustGone(name) =>
        CertAction.Action.TrustCa(
          pb.TrustCa(ca = "", name = name, absent = true)
        )
      case CertSpec.ServerCa(host, port, caFile, trust, hint, deb, rpm) =>
        CertAction.Action.FetchServerCa(
          pb.FetchServerCa(host, port, caFile, trust, hint, deb, rpm)
        ))

  /** The agent's `ApplyCerts`: makes the keys and certificates in order and
    * raises, naming the one that failed, if one does. Raises UNIMPLEMENTED on
    * an agent that does not have it.
    */
  def applyCerts(node: Node, specs: List[CertSpec]): IO[Unit] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub.applyCerts(
          ApplyCertsRequest(specs.map(certAction)),
          authMetadata(node)
        )
      }
      .flatMap(reply =>
        if reply.error.isEmpty then IO.unit
        else IO.raiseError(new RuntimeException(reply.error))
      )

  private def fetchAction(c: FetchSpec): FetchAction =
    import orphera.common as pb
    FetchAction(c match
      case FetchSpec.Download(url, path, magic, sha256) =>
        FetchAction.Action.EnsureDownload(
          pb.EnsureDownload(url, path, magic, sha256)
        )
      case FetchSpec.AptRepository(
            keyUrl,
            keyring,
            sources,
            repository,
            offers,
            update
          ) =>
        FetchAction.Action.EnsureAptRepository(
          pb.EnsureAptRepository(
            keyUrl,
            keyring,
            sources,
            repository,
            offers,
            update
          )
        ))

  /** The agent's `ApplyFetch`: makes the fetches in order and raises, naming
    * the one that failed, if one does. Raises UNIMPLEMENTED on an agent that
    * does not have it.
    */
  def applyFetch(node: Node, specs: List[FetchSpec]): IO[Unit] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub.applyFetch(
          ApplyFetchRequest(specs.map(fetchAction)),
          authMetadata(node)
        )
      }
      .flatMap(reply =>
        if reply.error.isEmpty then IO.unit
        else IO.raiseError(new RuntimeException(reply.error))
      )

  private def databaseAction(c: SqlChange): DatabaseAction =
    import orphera.common as pb
    DatabaseAction(c match
      case SqlChange.Ensure(d, cs, co, u, p) =>
        DatabaseAction.Action.Ensure(pb.EnsureDatabases(d, cs, co, u, p))
      case SqlChange.Drop(d, u) =>
        DatabaseAction.Action.Drop(pb.DropDatabases(d, u))
      case SqlChange.EnsureUser(u, h, p, g) =>
        DatabaseAction.Action.EnsureUser(pb.EnsureSqlUser(u, h, p, g)))

  /** The agent's `ApplyDatabase`: makes the changes in order and raises, naming
    * the one that failed, if one does. Raises UNIMPLEMENTED on an agent that
    * does not have it.
    */
  def applyDatabase(node: Node, changes: List[SqlChange]): IO[Unit] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub.applyDatabase(
          ApplyDatabaseRequest(changes.map(databaseAction)),
          authMetadata(node)
        )
      }
      .flatMap(reply =>
        if reply.error.isEmpty then IO.unit
        else IO.raiseError(new RuntimeException(reply.error))
      )

  /** The agent's `ApplyAccess`: makes the changes in order and raises, naming
    * the one that failed, if one does. Raises UNIMPLEMENTED on an agent that
    * does not have it.
    */
  def applyAccess(node: Node, changes: List[AccessChange]): IO[Unit] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub.applyAccess(
          ApplyAccessRequest(changes.map(accessAction)),
          authMetadata(node)
        )
      }
      .flatMap(reply =>
        if reply.error.isEmpty then IO.unit
        else IO.raiseError(new RuntimeException(reply.error))
      )

  def getThreadInfo(node: Node, resetPeak: Boolean): IO[ThreadInfo] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub.getThreadInfo(ThreadInfoRequest(resetPeak), authMetadata(node))
      }

  def executeCommand(
      node: Node,
      command: List[String],
      timeoutSeconds: Int,
      onEvent: Event => IO[Unit]
  ): IO[Unit] =
    channelBuilder(node)
      .resource[IO]
      .flatMap(AgentFs2Grpc.stubResource[IO])
      .use { stub =>
        stub
          .executeCommand(
            RunCommandRequest(command, timeoutSeconds),
            authMetadata(node)
          )
          .evalMap(e => onEvent(Secrets.mask(e)))
          .compile
          .drain
      }
