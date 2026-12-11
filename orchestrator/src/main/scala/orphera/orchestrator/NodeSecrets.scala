// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path}
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

import cats.effect.IO

/** A command whose output is secrets: `command(..., secretsOut = List(...))` in
  * a description. What the command prints on the node (the keys of a vault it
  * initialises, a token it makes) goes into the secret store on the machine
  * that runs `orphera`, and is never printed or written there in clear.
  *
  * The command prints one line `<name>=<value>` for each name in `secretsOut`
  * (each exactly once); its other lines (stderr, notes) are ignored unless it
  * fails, when the last of them are shown, masked.
  *
  * Such a command usually makes something that cannot be made twice, so what it
  * prints must not be lost:
  *   - the store is opened (decrypted: the YubiKey is asked here) before the
  *     command runs, and the command is not run when it cannot be;
  *   - a name already in the store stops it before it runs, unless `replace`:
  *     the values of an earlier install are not overwritten by accident;
  *   - the values are stored together (one encryption), all or none;
  *   - when they cannot be stored, or the command printed some of them and then
  *     failed, what it printed is kept in a file only its owner can read
  *     (`<store directory>/unstored/`) and the step fails saying where.
  */
object NodeSecrets:

  /** What the command did: why it could not be run at all (the agent's error),
    * its exit code, and its output lines (stdout and stderr together, as the
    * agent sends them).
    */
  final case class Ran(
      failure: Option[String],
      exitCode: Int,
      output: Vector[String]
  )

  /** The `<name>=<value>` lines of `names` in `lines`, in order. */
  private def pairs(
      lines: Vector[String],
      names: List[String]
  ): Vector[(String, String)] =
    lines.flatMap { line =>
      val text = line.stripSuffix("\r")
      val at = text.indexOf('=')
      if at > 0 && names.contains(text.substring(0, at)) then
        Vector(text.substring(0, at) -> text.substring(at + 1))
      else Vector.empty
    }

  /** The value of each of `names`, each printed exactly once and not empty. */
  def parse(
      lines: Vector[String],
      names: List[String]
  ): Either[String, Map[String, String]] =
    val found = pairs(lines, names)
    val count = found.groupBy(_._1).view.mapValues(_.size).toMap
    val missing = names.filterNot(count.contains)
    val twice = names.filter(n => count.getOrElse(n, 0) > 1)
    val empty = found.collect { case (n, "") => n }.distinct
    if missing.nonEmpty then
      Left(s"the command did not print ${missing.mkString(", ")}")
    else if twice.nonEmpty then
      Left(s"the command printed ${twice.mkString(", ")} more than once")
    else if empty.nonEmpty then
      Left(s"the command printed ${empty.mkString(", ")} with no value")
    else Right(found.toMap)

  /** The lines that are not one of `names`, for a message: the last five,
    * masked.
    */
  def notes(lines: Vector[String], names: List[String]): List[String] =
    val ours = pairs(lines, names).map((n, v) => s"$n=$v").toSet
    lines
      .map(_.stripSuffix("\r"))
      .filterNot(ours.contains)
      .map(l => Secrets.mask(l).trim)
      .filter(_.nonEmpty)
      .takeRight(5)
      .toList

  /** Writes `values` to a new file in `dir`, readable by its owner only.
    * Returns the file.
    */
  def keepAside(
      dir: Path,
      label: String,
      values: Map[String, String]
  ): Either[String, Path] =
    scala.util
      .Try {
        val owner = PosixFilePermissions.fromString("rwx------")
        Files.createDirectories(
          dir,
          PosixFilePermissions.asFileAttribute(owner)
        )
        val stamp =
          LocalDateTime.now.format(
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
          )
        val name = label.replaceAll("[^A-Za-z0-9_.-]+", "-").take(60)
        val file = Files.createTempFile(
          dir,
          s"$name-$stamp-",
          ".txt",
          PosixFilePermissions.asFileAttribute(
            PosixFilePermissions.fromString("rw-------")
          )
        )
        val text =
          values.toList.sorted.map((n, v) => s"$n=$v\n").mkString
        Files.write(file, text.getBytes(UTF_8))
        file
      }
      .toEither
      .left
      .map(e => Option(e.getMessage).getOrElse(e.toString))

  private def fail(message: String): IO[Unit] =
    IO.raiseError(new RuntimeException(message))

  /** Opens the store, runs the command (`run`) and stores what it printed, as
    * the object's comment says. `unstored` is where values are kept when they
    * cannot be stored. Fails, with a message fit to print, when anything is
    * wrong.
    */
  def capture(
      label: String,
      names: List[String],
      replace: Boolean,
      store: Either[String, SecretStore],
      run: IO[Ran],
      unstored: Path
  ): IO[Unit] =
    store match
      case Left(why) =>
        fail(
          s"the secret store cannot be opened, so the command was not run: $why"
        )
      case Right(s) =>
        IO.blocking(s.names).flatMap {
          case Left(why) =>
            fail(
              s"the secret store cannot be read, so the command was not run: $why"
            )
          case Right(existing) =>
            val there = names.filter(existing.contains)
            if there.nonEmpty && !replace then
              fail(
                s"already in the secret store: ${there.mkString(", ")}; the command was not run. If they " +
                  "belong to an earlier install, remove them (orphera secrets rm <name>) and apply again"
              )
            else run.flatMap(ran => keep(label, names, s, ran, unstored))
        }

  private def keep(
      label: String,
      names: List[String],
      store: SecretStore,
      ran: Ran,
      unstored: Path
  ): IO[Unit] =
    val printed = pairs(ran.output, names).filter(_._2.nonEmpty).toMap
    def said: String =
      val n = notes(ran.output, names)
      if n.isEmpty then "" else s": ${n.mkString(" / ")}"
    // What was printed is kept aside when it cannot be stored, so it is not lost.
    def aside(why: String): IO[Unit] =
      if printed.isEmpty then fail(why)
      else
        IO.blocking(keepAside(unstored, label, printed)).flatMap {
          case Right(file) =>
            fail(
              s"$why. What it printed (${printed.keys.toList.sorted.mkString(", ")}) is kept in $file, " +
                "readable by you only: store it (orphera secrets set <name>) and delete the file"
            )
          case Left(e) =>
            fail(
              s"$why, and what it printed could not be kept aside either ($e): it is lost"
            )
        }
    // Registered first of all, so that nothing printed from here on shows them.
    IO(Secrets.registerAll(printed.values)) >> (ran.failure match
      case Some(why) => aside(s"the command could not be run: $why")
      case None if ran.exitCode != 0 =>
        aside(s"the command failed (exit ${ran.exitCode})$said")
      case None =>
        parse(ran.output, names) match
          case Left(why)     => aside(s"$why$said")
          case Right(values) =>
            IO.blocking(store.setAll(values)).flatMap {
              case Right(()) => IO.unit
              case Left(why) =>
                aside(s"the secret store could not be written: $why")
            })
