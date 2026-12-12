// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.util.concurrent.ConcurrentHashMap

import orphera.common.Event

/** Secrets: `get` returns a named secret from the encrypted store
  * (SecretStore.scala); the rest keeps secret values out of the output.
  *
  * Values that must not appear in what the orchestrator prints or logs:
  * passwords, tokens, connection strings with credentials. A playbook (or a
  * `Resource` that holds secrets) registers them; every event received from a
  * node passes through `mask` first, so the console and the run log show
  * `<redacted>` where a value was echoed, in a "Running: ..." line or in
  * command output.
  *
  * This hides a value from the orchestrator's own output. It does not hide it
  * from the node: a command that contains a password still has it in its
  * arguments there (see `Resource.checkTask`, which avoids that for file
  * checks).
  */
object Secrets:
  /** Values shorter than this are not registered: masking "yes" or "1" would
    * mangle every line that contains it.
    */
  val MinLength = 6

  val Placeholder = "<redacted>"

  private val registered = ConcurrentHashMap.newKeySet[String]()

  def register(value: String): Unit =
    if value.length >= MinLength then registered.add(value)

  def registerAll(values: Iterable[String]): Unit = values.foreach(register)

  private var store: Option[SecretStore] = None

  /** Uses this store for `get`. For tests; a playbook gets the default one. */
  def useStore(s: SecretStore): Unit = this.synchronized { store = Some(s) }

  private def theStore: SecretStore = this.synchronized {
    store match
      case Some(s) => s
      case None    =>
        val s = SecretStore
          .default()
          .fold(msg => throw new RuntimeException(msg), identity)
        store = Some(s)
        s
  }

  /** The secret called `name` (like `placement/db`), made and stored on first
    * use, and registered so that it is hidden from the output. Throws, saying
    * what to do, when there is no store yet.
    */
  def get(name: String): String =
    val value = theStore
      .getOrCreate(name)
      .fold(msg => throw new RuntimeException(s"secret $name: $msg"), identity)
    register(value)
    value

  /** The secret called `name` if there is one, registered so that it is hidden
    * from the output; unlike `get` it makes nothing. For a value that must have
    * been stored on purpose (the keys `command(..., secrets = ...)` kept).
    * Throws when the store cannot be read.
    */
  def lookup(name: String): Option[Secret] =
    theStore
      .get(name)
      .fold(msg => throw new RuntimeException(s"secret $name: $msg"), identity)
      .map { v => register(v); Secret(v) }

  /** Which of these names have a value already (nothing is made). */
  def existing(names: List[String]): Either[String, List[String]] =
    theStore.names.map(have => names.filter(have.contains))

  /** Stores these values in one save (see `SecretStore.setAll`) and registers
    * them, so that they are hidden from the output.
    */
  def putAll(
      values: Map[String, String],
      replace: Boolean
  ): Either[String, Unit] =
    theStore.setAll(values, replace).map(_ => registerAll(values.values))

  /** Like `get`, but as a `Secret`, which does not print. Prefer this one: the
    * text is only available through `.reveal`, where a playbook needs it.
    */
  def secret(name: String): Secret = Secret(get(name))

  /** Forgets everything registered. For tests. */
  def clear(): Unit = registered.clear()

  def mask(text: String): String =
    if registered.isEmpty then text
    else
      // Longest first, so a value that contains another is masked whole.
      import scala.jdk.CollectionConverters.*
      registered.asScala.toList
        .sortBy(-_.length)
        .foldLeft(text)((t, v) => t.replace(v, Placeholder))

  def mask(event: Event): Event =
    val m = mask(event.message)
    if m == event.message then event else event.copy(message = m)
