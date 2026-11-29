// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import scala.concurrent.duration.*

import orphera.common.*

import Fixed.*

/** ApplyRabbit: makes or removes a RabbitMQ vhost and its user on the broker
  * that runs as the container `rabbitmq` on this node, by running `podman exec
  * rabbitmq rabbitmqctl ...` itself with fixed argument lists: no shell. It is
  * its own policy operation, `apply-rabbit`, since the broker's administrator
  * can read and change every queue. The same as the Go agent
  * (`applyrabbit.go`); keep the two the same. The two reads (`rabbit_account`,
  * `rabbit_exists`) are ObserveNode kinds.
  */
object TypedRabbit:

  /** A vhost or user: letters, digits, underscores, hyphens and dots, not
    * starting with a hyphen (it would be read as an option).
    */
  private val RabbitWord = "^[A-Za-z0-9_.][A-Za-z0-9_.-]*$".r

  /** What runs podman (the checks replace it): the arguments, whether the error
    * output is part of the answer, and what it printed with its exit code.
    */
  @volatile private[agent] var podman
      : (FiniteDuration, List[String], Boolean) => (String, Int) =
    (timeout, args, both) =>
      execute("podman", args, timeout, Map.empty, mergeStderr = both)

  private def runPodman(
      timeout: FiniteDuration,
      args: List[String]
  ): String =
    val (out, code) = podman(timeout, args, true)
    if code != 0 then
      val said = out.trim
      val tail = if said.length > 2000 then said.takeRight(2000) else said
      fail(if tail.isEmpty then s"podman: exit status $code" else s"podman: $tail")
    out

  /** rabbitmqctl through the container; what it printed on standard output. */
  private def rabbitctl(timeout: FiniteDuration, args: String*): String =
    val all = List("exec", "rabbitmq", "rabbitmqctl") ++ args
    val (out, code) = podman(timeout, all, false)
    if code != 0 then
      fail(s"podman: ${out.trim.takeRight(2000)}".trim)
    out

  private def running: Boolean =
    val (out, code) =
      podman(20.seconds, List("ps", "-q", "--filter", "name=^rabbitmq$"), false)
    if code != 0 then fail(s"podman: ${out.trim.takeRight(2000)}".trim)
    out.trim.nonEmpty

  private def needName(
      what: String,
      s: String,
      allowDefault: Boolean
  ): Unit =
    if !(allowDefault && s == "/") && !RabbitWord.matches(s) then
      fail(s"not a valid $what: '$s'")

  def describe(a: RabbitAction): String = a.action match
    case RabbitAction.Action.Ensure(x) =>
      s"ensure rabbit account ${x.user} in ${x.vhost}"
    case RabbitAction.Action.Drop(x) =>
      s"drop rabbit account ${x.user} in ${x.vhost}"
    case _ => "unknown action"

  def apply(actions: List[RabbitAction]): ApplyReply =
    sequence(actions)(describe)(applyOne)

  private def applyOne(a: RabbitAction): Unit = a.action match
    case RabbitAction.Action.Ensure(e) =>
      needName("vhost", e.vhost, allowDefault = true)
      needName("user", e.user, allowDefault = false)
      if e.password.contains('\u0000') then fail("not a valid password")
      // rabbitmqctl can echo its arguments, password and all.
      try ensureAccount(e)
      catch
        case f: ApplyFailure if e.password.nonEmpty =>
          fail(f.getMessage.replace(e.password, "***"))
    case RabbitAction.Action.Drop(d) =>
      if d.vhost == "/" then fail("the default vhost is never removed")
      needName("vhost", d.vhost, allowDefault = false)
      needName("user", d.user, allowDefault = false)
      dropAccount(d)
    case _ => fail("an action this agent does not know")

  private def vhostExists(vhost: String): Boolean =
    rabbitctl(30.seconds, "list_vhosts", "-q").linesIterator
      .exists(_.trim == vhost)

  private def userExists(user: String): Boolean =
    rabbitctl(30.seconds, "list_users", "-q").linesIterator
      .exists(_.trim.split("\\s+").headOption.contains(user))

  private def ensureAccount(e: EnsureRabbitAccount): Unit =
    if !running then
      fail(
        "no running 'rabbitmq' container on this node - apply rabbitmq_single_node.scala first"
      )
    if e.vhost != "/" && !vhostExists(e.vhost) then
      rabbitctl(1.minute, "add_vhost", e.vhost)
    val verb = if userExists(e.user) then "change_password" else "add_user"
    rabbitctl(1.minute, verb, e.user, e.password)
    rabbitctl(1.minute, "set_permissions", "-p", e.vhost, e.user, ".*", ".*", ".*")
    ()

  /** Removes the vhost and the user; one that is already gone, or a node with
    * no running broker, is not an error.
    */
  private def dropAccount(d: DropRabbitAccount): Unit =
    if running then
      scala.util.Try(rabbitctl(1.minute, "delete_vhost", d.vhost))
      scala.util.Try(rabbitctl(1.minute, "delete_user", d.user))
      ()

  /** Whether the vhost is there, the user can authenticate with the password
    * and has full permissions on it. Anything less, a node with no running
    * broker included, is "no": the apply then says what is wrong.
    */
  def observeAccount(
      vhost: String,
      args: scala.collection.Map[String, String]
  ): Map[String, String] =
    needName("vhost", vhost, allowDefault = true)
    val user = args.getOrElse("user", "")
    needName("user", user, allowDefault = false)
    val yes = Map("login" -> "yes")
    val no = Map("login" -> "no")
    if !running then no
    else if vhost != "/" && !scala.util.Try(vhostExists(vhost)).getOrElse(false)
    then no
    else if scala.util
        .Try(
          rabbitctl(
            1.minute,
            "authenticate_user",
            user,
            args.getOrElse("password", "")
          )
        )
        .isFailure
    then no
    else
      scala.util
        .Try(rabbitctl(1.minute, "list_permissions", "-p", vhost, "-q"))
        .toOption
        .filter(
          _.linesIterator
            .map(_.stripSuffix("\r").split("\t", -1).toList)
            .exists {
              case u :: ".*" :: ".*" :: ".*" :: _ => u == user
              case _                              => false
            }
        )
        .fold(no)(_ => yes)

  /** Whether the vhost or the user is there; a node with no running broker has
    * neither.
    */
  def observeExists(vhost: String, user: String): Map[String, String] =
    needName("vhost", vhost, allowDefault = false)
    needName("user", user, allowDefault = false)
    val there = running && (vhostExists(vhost) || userExists(user))
    Map("exists" -> (if there then "yes" else "no"))
