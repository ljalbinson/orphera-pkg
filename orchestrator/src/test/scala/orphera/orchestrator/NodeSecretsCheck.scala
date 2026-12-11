// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.attribute.PosixFilePermission.{OWNER_READ, OWNER_WRITE}
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import cats.effect.unsafe.implicits.global
import cats.effect.{IO, Ref}

/** Checks for secrets a command prints (`command(..., secretsOut = ...)`,
  * NodeSecrets.scala). Run with
  * `sbt "orchestrator/Test/runMain orphera.orchestrator.NodeSecretsCheck"`.
  *
  * The store uses a trivial cipher; the command is a stand-in that says what it
  * printed. Every failure provoked here is taken as a value and its message
  * checked, so a passing run prints no errors.
  */
object NodeSecretsCheck:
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

  /** Not secure; reverses the bytes so the file is not the plain text. */
  private object ReverseCipher extends Cipher:
    def encrypt(plain: String): Either[String, Array[Byte]] = Right(
      plain.getBytes(UTF_8).reverse
    )
    def decrypt(data: Array[Byte]): Either[String, String] = Right(
      String(data.reverse, UTF_8)
    )

  /** Reads, but cannot write: a store that cannot be saved. */
  private object ReadOnlyCipher extends Cipher:
    def encrypt(plain: String): Either[String, Array[Byte]] = Left(
      "no recipient (a stand-in that cannot encrypt)"
    )
    def decrypt(data: Array[Byte]): Either[String, String] =
      ReverseCipher.decrypt(data)

  /** Cannot read what is there: a YubiKey that is not plugged in. */
  private object LockedCipher extends Cipher:
    def encrypt(plain: String): Either[String, Array[Byte]] =
      ReverseCipher.encrypt(plain)
    def decrypt(data: Array[Byte]): Either[String, String] = Left(
      "no identity matched (a stand-in)"
    )

  private val root = Files.createTempDirectory("nodesecrets")
  private var n = 0
  private def freshStore(
      cipher: Cipher = ReverseCipher,
      seed: Map[String, String] = Map.empty
  ): (SecretStore, Path) =
    n += 1
    val dir = root.resolve(s"store$n")
    Files.createDirectories(dir)
    val file = dir.resolve("secrets.age")
    if seed.nonEmpty then
      val ok = new SecretStore(file, ReverseCipher).setAll(seed)
      check(s"store $n: seeded", ok.isRight, ok.toString)
    (new SecretStore(file, cipher), dir.resolve("unstored"))

  /** Runs `capture` with a stand-in command that prints `output` and exits
    * `exit`. Returns the failure message (None: it succeeded) and whether the
    * command ran.
    */
  private def capture(
      store: Either[String, SecretStore],
      unstored: Path,
      output: Vector[String],
      exit: Int = 0,
      names: List[String] = List("vault/root", "vault/unseal-1"),
      replace: Boolean = false,
      agentError: Option[String] = None
  ): (Option[String], Boolean) =
    (for
      ran <- Ref.of[IO, Boolean](false)
      result <- NodeSecrets
        .capture(
          "init the vault",
          names,
          replace,
          store,
          ran.set(true).as(NodeSecrets.Ran(agentError, exit, output)),
          unstored
        )
        .attempt
      did <- ran.get
    yield (result.left.toOption.map(_.getMessage), did)).unsafeRunSync()

  private def keptFiles(dir: Path): List[Path] =
    if !Files.isDirectory(dir) then Nil
    else Files.list(dir).iterator.asScala.toList

  private val Root = "s.rootTokenValue123"
  private val Key = "unsealKeyValueAbcdef"
  private val good = Vector(
    "a note on stderr",
    s"vault/root=$Root",
    s"vault/unseal-1=$Key"
  )

  def main(args: Array[String]): Unit =
    Secrets.clear()
    val names = List("vault/root", "vault/unseal-1")

    // --- parse ---
    check(
      "parse: both names",
      NodeSecrets.parse(good, names) == Right(
        Map("vault/root" -> Root, "vault/unseal-1" -> Key)
      )
    )
    check(
      "parse: a value with = in it is kept whole, a CR is dropped",
      NodeSecrets.parse(
        Vector("vault/root=a=b=c\r", "vault/unseal-1=k"),
        names
      ) == Right(Map("vault/root" -> "a=b=c", "vault/unseal-1" -> "k"))
    )
    check(
      "parse: a missing name is named",
      NodeSecrets.parse(Vector(s"vault/root=$Root"), names) == Left(
        "the command did not print vault/unseal-1"
      )
    )
    check(
      "parse: a name twice",
      NodeSecrets.parse(good :+ s"vault/root=$Root", names) == Left(
        "the command printed vault/root more than once"
      )
    )
    check(
      "parse: an empty value",
      NodeSecrets.parse(Vector("vault/root=", s"vault/unseal-1=$Key"), names) ==
        Left("the command printed vault/root with no value")
    )
    check(
      "parse: a name that is not asked for is not taken",
      NodeSecrets.parse(good :+ "other/thing=x", names).map(_.keySet) ==
        Right(names.toSet)
    )

    // --- a command that prints both: stored, nothing kept aside ---
    {
      val (store, unstored) = freshStore()
      val (err, ran) = capture(Right(store), unstored, good)
      check("stored: no failure", err.isEmpty, err.toString)
      check("stored: the command ran", ran)
      check(
        "stored: the root token is in the store",
        store.get("vault/root") == Right(Some(Root))
      )
      check(
        "stored: the key is in the store",
        store.get("vault/unseal-1") == Right(Some(Key))
      )
      check("stored: nothing kept aside", keptFiles(unstored).isEmpty)
      check(
        "stored: the values are masked from now on",
        Secrets.mask(s"token $Root key $Key") ==
          s"token ${Secrets.Placeholder} key ${Secrets.Placeholder}"
      )
    }

    // --- the store cannot be had: the command does not run ---
    {
      val (_, unstored) = freshStore()
      val (err, ran) =
        capture(Left("no identity file"), unstored, good)
      check("no store: the command did not run", !ran)
      check(
        "no store: said so",
        err.exists(_.startsWith("the secret store cannot be opened")),
        err.toString
      )
    }
    {
      val (store, unstored) =
        freshStore(LockedCipher, seed = Map("other/x" -> "value-x-123"))
      val (err, ran) = capture(Right(store), unstored, good)
      check("locked store: the command did not run", !ran)
      check(
        "locked store: said so",
        err.exists(_.startsWith("the secret store cannot be read")),
        err.toString
      )
    }

    // --- a name already in the store: stops before the command, unless replace ---
    {
      val (store, unstored) =
        freshStore(seed = Map("vault/root" -> "old-root-token"))
      val (err, ran) = capture(Right(store), unstored, good)
      check("already there: the command did not run", !ran)
      check(
        "already there: names it",
        err.exists(_.contains("already in the secret store: vault/root")),
        err.toString
      )
      check(
        "already there: the old value is kept",
        store.get("vault/root") == Right(Some("old-root-token"))
      )
      val (err2, ran2) = capture(Right(store), unstored, good, replace = true)
      check("replace: the command ran", ran2)
      check("replace: no failure", err2.isEmpty, err2.toString)
      check(
        "replace: the new value is stored",
        store.get("vault/root") == Right(Some(Root))
      )
    }

    // --- the command fails after printing: what it printed is kept aside ---
    {
      Secrets.clear()
      val (store, unstored) = freshStore()
      val (err, ran) = capture(
        Right(store),
        unstored,
        Vector(s"vault/root=$Root", s"error: half done, token was $Root"),
        exit = 2
      )
      check("failed: the command ran", ran)
      check(
        "failed: says it failed and where the values are",
        err.exists(m =>
          m.startsWith("the command failed (exit 2)") && m.contains(
            unstored.toString
          )
        ),
        err.toString
      )
      check(
        "failed: no value in the message",
        err.forall(m => !m.contains(Root) && !m.contains(Key)),
        err.toString
      )
      check(
        "failed: the other output is shown, masked",
        err.exists(_.contains(s"token was ${Secrets.Placeholder}")),
        err.toString
      )
      check(
        "failed: nothing stored",
        store.get("vault/root") == Right(None)
      )
      val kept = keptFiles(unstored)
      check("failed: one file kept aside", kept.size == 1, kept.toString)
      kept.foreach { f =>
        check(
          "failed: the kept file holds what was printed",
          new String(Files.readAllBytes(f), UTF_8) == s"vault/root=$Root\n"
        )
        check(
          "failed: the kept file is readable by its owner only",
          Files.getPosixFilePermissions(f).asScala.toSet ==
            Set(OWNER_READ, OWNER_WRITE)
        )
      }
    }

    // --- the command prints nothing it was asked for and fails: nothing to keep ---
    {
      val (store, unstored) = freshStore()
      val (err, _) = capture(
        Right(store),
        unstored,
        Vector("bao: connection refused"),
        exit = 1
      )
      check(
        "failed early: says so, with what it said",
        err == Some("the command failed (exit 1): bao: connection refused"),
        err.toString
      )
      check("failed early: nothing kept aside", keptFiles(unstored).isEmpty)
    }

    // --- the agent could not run it ---
    {
      val (store, unstored) = freshStore()
      val (err, _) = capture(
        Right(store),
        unstored,
        Vector.empty,
        exit = 0,
        agentError = Some("the node did not answer")
      )
      check(
        "agent error: said so",
        err == Some("the command could not be run: the node did not answer"),
        err.toString
      )
    }

    // --- it succeeds but leaves a name out: the rest is kept aside ---
    {
      val (store, unstored) = freshStore()
      val (err, _) =
        capture(Right(store), unstored, Vector(s"vault/root=$Root"))
      check(
        "a name missing: named",
        err.exists(_.startsWith("the command did not print vault/unseal-1")),
        err.toString
      )
      check(
        "a name missing: nothing stored (all or none)",
        store.get("vault/root") == Right(None)
      )
      check(
        "a name missing: what was printed is kept aside",
        keptFiles(unstored).size == 1
      )
    }

    // --- the store cannot be written: kept aside ---
    {
      val (store, unstored) =
        freshStore(ReadOnlyCipher, seed = Map("other/x" -> "value-x-123"))
      val (err, ran) = capture(Right(store), unstored, good)
      check("read-only store: the command ran", ran)
      check(
        "read-only store: says it could not write, and where the values are",
        err.exists(m =>
          m.startsWith("the secret store could not be written") &&
            m.contains(unstored.toString)
        ),
        err.toString
      )
      val kept = keptFiles(unstored)
      check(
        "read-only store: both values kept aside",
        kept.size == 1 && kept.forall(f =>
          new String(Files.readAllBytes(f), UTF_8) ==
            s"vault/root=$Root\nvault/unseal-1=$Key\n"
        )
      )
    }

    // --- setAll: all or none ---
    {
      val (store, _) = freshStore()
      check(
        "setAll: a bad name stores nothing",
        store.setAll(Map("ok/name" -> "v1-value", "bad name" -> "v2")).isLeft &&
          store.get("ok/name") == Right(None)
      )
      check(
        "setAll: an empty value stores nothing",
        store.setAll(Map("ok/name" -> "v1-value", "ok/empty" -> "")).isLeft &&
          store.get("ok/name") == Right(None)
      )
    }

    // --- the description: what command() accepts ---
    {
      import Resources.command
      def refused(f: => Any): Option[String] =
        scala.util.Try(f).failed.toOption.map(_.getMessage)
      check(
        "command: secretsOut needs a guard",
        refused(command("init", "true", secretsOut = List("a/b")))
          .exists(_.contains("needs onlyIf, unless or creates"))
      )
      check(
        "command: a bad secret name is refused",
        refused(
          command("init", "true", unless = "false", secretsOut = List("a b"))
        ).exists(_.contains("is not a secret name"))
      )
      check(
        "command: a name twice is refused",
        refused(
          command(
            "init",
            "true",
            unless = "false",
            secretsOut = List("a/b", "a/b")
          )
        ).exists(_.contains("twice"))
      )
      check(
        "command: with a guard it is made",
        refused(
          command("init", "true", unless = "false", secretsOut = List("a/b"))
        ).isEmpty
      )
    }

    Secrets.clear()
    println(s"NodeSecretsCheck: $passes passed, $failures failed")
    if failures > 0 then sys.exit(1)
