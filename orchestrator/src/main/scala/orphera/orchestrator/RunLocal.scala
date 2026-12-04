// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import scala.concurrent.duration.*

import cats.effect.*
import cats.effect.std.Semaphore
import cats.syntax.all.*

/** `orphera run-local`: runs a command on this machine (the orchestrator) once
  * for each selected node, with the node put into the command. It is for
  * things that must be done from here about a node: a ping, an `ssh` or `curl`
  * to its address, a script that talks to its management interface, a call to
  * another `orphera` verb.
  *
  * What a node puts in:
  *   - `{node}`, `{host}` and `{ip}` in any argument are replaced by the node's
  *     name in the inventory, its `host:` value, and the address that host
  *     resolves to (the host itself when it is an address already). Any other
  *     brace text (`{1..3}`, `${HOME}`) is left alone.
  *   - the same three are in the environment as ORPHERA_NODE, ORPHERA_HOST and
  *     ORPHERA_IP, which is the way for a script (and for `sh -c '...'`
  *     without quoting trouble).
  *
  * The command is run as given, as a list of words, not through a shell; use
  * `sh -c '...'` for pipes and the like. Its output (standard output and error
  * together) is printed line by line with a `[node] ` in front; the exit code
  * of `orphera` is 1 when the command failed, timed out or could not start
  * for any node, and a summary table says which.
  *
  * Order: one node after another in the order given (the default), or
  * `parallel` at a time. A failure stops the run (the nodes not yet started
  * are shown as skipped) unless `continueOnError`; with several at a time the
  * ones already running finish.
  */
object RunLocal:

  /** A node to run for: its inventory name and `host:`. */
  final case class Target(name: String, host: String)

  /** How one node ended. */
  enum Ended:
    case Succeeded
    case Failed(exitCode: Int)
    case TimedOut(seconds: Int)
    case NotStarted(reason: String)
    case Skipped

    def ok: Boolean = this == Succeeded

    def text: String = this match
      case Succeeded => "ok"
      case Failed(code) => s"FAILED (exit $code)"
      case TimedOut(s) => s"FAILED (timed out after ${s}s)"
      case NotStarted(why) => s"FAILED ($why)"
      case Skipped => "skipped (an earlier node failed)"

  final case class Result(node: String, ended: Ended, seconds: Long)

  /** `{node}`, `{host}` and `{ip}` in `arg` replaced. */
  def substitute(arg: String, node: String, host: String, ip: String): String =
    arg
      .replace("{node}", node)
      .replace("{host}", host)
      .replace("{ip}", ip)

  /** The environment variables a node sets for the command. */
  def environment(node: String, host: String, ip: String): Map[String, String] =
    Map("ORPHERA_NODE" -> node, "ORPHERA_HOST" -> host, "ORPHERA_IP" -> ip)

  /** The address of `host`: itself when it is an IPv4 or IPv6 literal, else
    * what the resolver gives. None when it does not resolve.
    */
  def resolveAddress(host: String): Option[String] =
    scala.util.Try(java.net.InetAddress.getByName(host).getHostAddress).toOption

  /** The summary table, one line per node. */
  def summary(results: List[Result]): List[String] =
    val width = results.map(_.node.length).maxOption.getOrElse(4).max(4)
    "=== run-local summary ===" ::
      results.map { r =>
        val time = if r.ended == Ended.Skipped then "" else s"  ${r.seconds}s"
        s"  ${r.node.padTo(width, ' ')}  ${r.ended.text}$time"
      }

  private def kill(process: Process): IO[Unit] =
    IO.blocking {
      process.descendants().forEach { h =>
        h.destroyForcibly()
        ()
      }
      process.destroyForcibly()
      ()
    }

  /** Runs the command for one node. `emit` prints a line. */
  def runOne(
      command: List[String],
      target: Target,
      timeoutSeconds: Int,
      resolve: String => Option[String],
      emit: String => Unit
  ): IO[Ended] =
    IO.blocking(resolve(target.host)).flatMap {
      case None =>
        IO.pure(Ended.NotStarted(s"cannot resolve ${target.host}"))
      case Some(ip) =>
        val words =
          command.map(substitute(_, target.name, target.host, ip))
        val builder = new ProcessBuilder(words*)
        environment(target.name, target.host, ip).foreach((k, v) =>
          builder.environment().put(k, v)
        )
        builder.redirectErrorStream(true)
        val run: IO[Ended] =
          Resource
            .make(IO.blocking(builder.start()))(kill)
            .use { process =>
              val pump = IO.blocking {
                val reader = new java.io.BufferedReader(
                  new java.io.InputStreamReader(process.getInputStream)
                )
                var line = reader.readLine()
                while line != null do
                  emit(s"[${target.name}] $line")
                  line = reader.readLine()
              }
              for
                _ <- IO.blocking(process.getOutputStream.close())
                reading <- pump.start
                exit <- IO.interruptible(process.waitFor())
                _ <- reading.joinWithNever
              yield
                if exit == 0 then Ended.Succeeded else Ended.Failed(exit)
            }
        run
          .timeout(timeoutSeconds.seconds)
          .handleErrorWith {
            case _: java.util.concurrent.TimeoutException =>
              IO.pure(Ended.TimedOut(timeoutSeconds))
            case e: java.io.IOException =>
              IO.pure(
                Ended.NotStarted(
                  s"cannot start ${words.headOption.getOrElse("")}: ${e.getMessage}"
                )
              )
            case e => IO.raiseError(e)
          }
          .flatTap {
            case Ended.NotStarted(why) =>
              IO.delay(emit(s"[${target.name}] $why"))
            case Ended.TimedOut(s) =>
              IO.delay(emit(s"[${target.name}] killed after $s seconds"))
            case _ => IO.unit
          }
    }

  /** The whole run for `targets`: output, summary and the exit code. */
  def run(
      command: List[String],
      targets: List[Target],
      parallel: Int,
      continueOnError: Boolean,
      timeoutSeconds: Int,
      resolve: String => Option[String] = resolveAddress,
      emit: String => Unit = line => println(line)
  ): IO[(ExitCode, List[Result])] =
    for
      stop <- Ref.of[IO, Boolean](false)
      sem <- Semaphore[IO](parallel.toLong)
      one = (t: Target) =>
        sem.permit.use { _ =>
          stop.get.flatMap {
            case true  => IO.pure(Result(t.name, Ended.Skipped, 0))
            case false =>
              for
                start <- IO.monotonic
                ended <- runOne(command, t, timeoutSeconds, resolve, emit)
                end <- IO.monotonic
                _ <-
                  if !ended.ok && !continueOnError then stop.set(true)
                  else IO.unit
              yield Result(t.name, ended, (end - start).toSeconds)
          }
        }
      results <-
        if parallel <= 1 then targets.traverse(one)
        else targets.parTraverse(one)
      _ <- IO.delay {
        emit("")
        summary(results).foreach(emit)
      }
    yield (
      if results.forall(_.ended.ok) then ExitCode.Success
      else ExitCode.Error,
      results
    )
