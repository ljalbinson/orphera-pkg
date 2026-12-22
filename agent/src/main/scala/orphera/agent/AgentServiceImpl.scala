// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import cats.effect.*
import cats.effect.std.Queue

import fs2.Stream

import io.grpc.Metadata

import orphera.common.*

class AgentServiceImpl(
    networkPending: Ref[IO, Map[String, Fiber[IO, Throwable, Unit]]]
) extends AgentFs2Grpc[IO, Metadata]:

  /** Runs `work` in a detached fiber and streams its queue to the caller until
    * a RESULT event. RESULT is the only thing that ends the stream, so a task
    * that raises before it has sent one would die silently inside the fiber and
    * leave the stream — and the orchestrator reading it — open forever (seen
    * with a failed `apt-get update`). Any such error is therefore turned into a
    * FAILED RESULT here. If `work` already sent its RESULT the extra event is
    * queued behind it and never read.
    */
  private def streamTask[A](
      work: Queue[IO, Event] => IO[A]
  ): Stream[IO, Event] =
    Stream.eval(Queue.unbounded[IO, Event]).flatMap { queue =>
      val guarded = work(queue).void.handleErrorWith { err =>
        queue.offer(
          Event(
            kind = Event.Kind.RESULT,
            message = s"FAILED: ${err.getMessage}",
            exitCode = 1,
            success = false
          )
        )
      }
      Stream.eval(guarded.start) >>
        Stream
          .fromQueueUnterminated(queue)
          .takeThrough(_.kind != Event.Kind.RESULT)
    }

  def install(request: InstallPackages, ctx: Metadata): Stream[IO, Event] =
    streamTask(queue => Dispatcher.dispatch(request, queue))

  def remove(request: RemovePackages, ctx: Metadata): Stream[IO, Event] =
    streamTask(queue => Dispatcher.dispatchRemove(request, queue))

  def runAutoRemove(request: AutoRemove, ctx: Metadata): Stream[IO, Event] =
    streamTask(queue => Dispatcher.dispatchAutoRemove(request, queue))

  def runDistUpgrade(request: DistUpgrade, ctx: Metadata): Stream[IO, Event] =
    streamTask(queue => Dispatcher.dispatchDistUpgrade(request, queue))

  def copyFile(
      request: Stream[IO, FileChunk],
      ctx: Metadata
  ): Stream[IO, Event] =
    streamTask(queue => FileTransfer.receive(request, queue, ctx))

  def checkFile(request: FileCheck, ctx: Metadata): IO[FileCheckResult] =
    PathLimits.check(ctx, List(request.destPath)) >> FileTransfer.check(request)

  def reloadNetwork(
      request: NetworkReload,
      ctx: Metadata
  ): IO[NetworkReloadResult] =
    NetworkReloader.reload(request, networkPending)

  def confirmNetwork(request: NetworkConfirm, ctx: Metadata): IO[Empty] =
    NetworkReloader.confirm(request.backupId, networkPending) >> IO.pure(
      Empty()
    )

  /** Refuses on a node without a certificate of its own: the package no longer
    * ships one, so after the upgrade the agent could not start, and this RPC is
    * the only way in (no ssh to recover with).
    */
  def installDebPackage(request: InstallDeb, ctx: Metadata): Stream[IO, Event] =
    streamTask { queue =>
      if TlsFiles.perNodePresent then
        Dispatcher.dispatchInstallDeb(request, queue)
      else
        queue.offer(
          Event(
            Event.Kind.RESULT,
            "Refusing to install: " + TlsFiles.Missing,
            exitCode = 1,
            success = false
          )
        )
    }

  def remoteFetchFile(request: FetchFile, ctx: Metadata): Stream[IO, FileData] =
    Stream.eval(PathLimits.check(ctx, List(request.path))) >>
      FileTransfer.send(request)

  def gatherFacts(request: FactsRequest, ctx: Metadata): IO[Facts] =
    FactGatherer.gather()

  def triggerReboot(request: RebootRequest, ctx: Metadata): IO[RebootAck] =
    Rebooter.trigger(request)

  def triggerShutdown(
      request: ShutdownRequest,
      ctx: Metadata
  ): IO[ShutdownAck] =
    Shutdowner.trigger(request)

  def getVersion(request: VersionRequest, ctx: Metadata): IO[VersionInfo] =
    IO.pure(VersionInfo(BuildInfo.version))

  def getUptime(request: UptimeRequest, ctx: Metadata): IO[UptimeInfo] =
    UptimeReader.read()

  def getThreadInfo(
      request: ThreadInfoRequest,
      ctx: Metadata
  ): IO[ThreadInfo] =
    ThreadReader.read(request.resetPeak)

  // The typed calls: a fixed set of reads and changes the agent makes itself,
  // as the Go agent does (Observe, TypedFiles, TypedAccess, TypedSoftware). A
  // path the caller's role may not reach (its `paths`) refuses the whole call
  // before anything is read or changed.
  def observeNode(request: ObserveRequest, ctx: Metadata): IO[ObserveReply] =
    if request.items.size > Observe.MaxItems then
      IO.raiseError(
        _root_.io.grpc.Status.INVALID_ARGUMENT
          .withDescription(s"at most ${Observe.MaxItems} items in one call")
          .asRuntimeException()
      )
    else
      val items = request.items.toList
      PathLimits.check(ctx, items.flatMap(Observe.paths)) >>
        IO.blocking(ObserveReply(items = items.map(Observe.item)))

  def applyFiles(request: ApplyFilesRequest, ctx: Metadata): IO[ApplyReply] =
    val actions = request.actions.toList
    PathLimits.check(ctx, actions.flatMap(TypedFiles.paths)) >>
      IO.blocking(TypedFiles.apply(actions))

  def applyAccess(
      request: ApplyAccessRequest,
      ctx: Metadata
  ): IO[ApplyReply] =
    val actions = request.actions.toList
    AccessLimits.check(ctx, actions) >>
      NameLimits.check(
        ctx,
        "ApplyAccess",
        actions.flatMap(NameLimits.accessNeeds)
      ) >>
      IO.blocking(actions.flatMap(TypedAccess.paths))
        .flatMap(PathLimits.check(ctx, _)) >>
      IO.blocking(TypedAccess.apply(actions))

  def applySoftware(
      request: ApplySoftwareRequest,
      ctx: Metadata
  ): IO[ApplyReply] =
    val actions = request.actions.toList
    NameLimits.check(
      ctx,
      "ApplySoftware",
      actions.flatMap(NameLimits.softwareNeeds)
    ) >> IO.blocking(TypedSoftware.apply(actions))

  def applyDatabase(
      request: ApplyDatabaseRequest,
      ctx: Metadata
  ): IO[ApplyReply] =
    val actions = request.actions.toList
    DatabaseLimits.check(ctx, actions) >>
      NameLimits.check(
        ctx,
        "ApplyDatabase",
        actions.flatMap(NameLimits.databaseNeeds)
      ) >>
      IO.blocking(TypedDatabase.apply(actions))

  def applyRabbit(
      request: ApplyRabbitRequest,
      ctx: Metadata
  ): IO[ApplyReply] =
    val actions = request.actions.toList
    RabbitLimits.check(ctx, actions) >>
      NameLimits.check(
        ctx,
        "ApplyRabbit",
        actions.flatMap(NameLimits.rabbitNeeds)
      ) >>
      IO.blocking(TypedRabbit.apply(actions))

  def applyContainers(
      request: ApplyContainersRequest,
      ctx: Metadata
  ): IO[ApplyReply] =
    val actions = request.actions.toList
    NameLimits.check(
      ctx,
      "ApplyContainers",
      actions.flatMap(NameLimits.containerNeeds)
    ) >> IO.blocking(TypedContainers.apply(actions))

  def applyKeystone(
      request: ApplyKeystoneRequest,
      ctx: Metadata
  ): IO[ApplyReply] =
    IO.blocking(TypedKeystone.apply(request.actions.toList))

  def applyOpenstack(
      request: ApplyOpenstackRequest,
      ctx: Metadata
  ): IO[ApplyReply] =
    val actions = request.actions.toList
    PathLimits.check(ctx, TypedGlance.paths(actions)) >>
      IO.blocking(TypedOpenstack.apply(actions))

  /** Keys and certificates are made by the Go agent only; this one answers
    * UNIMPLEMENTED, as an older agent does, and the orchestrator runs its
    * script instead.
    */
  def applyCerts(
      request: ApplyCertsRequest,
      ctx: Metadata
  ): IO[ApplyReply] =
    IO.raiseError(
      io.grpc.Status.UNIMPLEMENTED
        .withDescription("ApplyCerts is not implemented by this agent")
        .asRuntimeException()
    )

  /** Files fetched from a URL and apt repositories are made by the Go agent
    * only; this one answers UNIMPLEMENTED, as an older agent does, and the
    * orchestrator runs its script instead.
    */
  def applyFetch(
      request: ApplyFetchRequest,
      ctx: Metadata
  ): IO[ApplyReply] =
    IO.raiseError(
      io.grpc.Status.UNIMPLEMENTED
        .withDescription("ApplyFetch is not implemented by this agent")
        .asRuntimeException()
    )

  /** Ironic's nodes are changed by the Go agent only (docs/IRONIC-DESIGN.md);
    * this one answers UNIMPLEMENTED, and there is no script to run instead.
    */
  def applyIronic(
      request: ApplyIronicRequest,
      ctx: Metadata
  ): IO[ApplyReply] =
    IO.raiseError(
      io.grpc.Status.UNIMPLEMENTED
        .withDescription("ApplyIronic is not implemented by this agent")
        .asRuntimeException()
    )

  def executeCommand(
      request: RunCommandRequest,
      ctx: Metadata
  ): Stream[IO, Event] =
    streamTask(queue => Dispatcher.dispatchRunCommand(request, queue))
