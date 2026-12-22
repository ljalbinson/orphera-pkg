// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import java.nio.file.Path

import cats.effect.*

import io.grpc.{Metadata, Status}

import orphera.common.*

/** The built-in refusal of ApplyRabbit (docs/RESOURCE-LIMITS-DESIGN.md, L4): a
  * role without the operation `all` may not make or remove the broker's own
  * account `guest`, whatever its `limit` lines. The broker is made with that
  * user, whose password is `guest`: Ensure with it sets the password and gives
  * it full permissions on a vhost. RabbitMQ names are case-sensitive, so
  * `Guest` is another user. The roles are the ones the interceptor found and
  * put in the request headers, comma-separated, as for `DatabaseLimits`; a node
  * with no policy, a caller with no role, and a caller with a role that has
  * `all` are not limited. The same rules, in the same words, as the Go agent
  * (`rabbitlimits.go`).
  */
object RabbitLimits:

  /** The accounts the broker makes for itself. A list in code, the same in both
    * agents.
    */
  val SystemUsers: List[String] = List("guest")

  /** What makes the action a change to the broker's own account, or None. */
  def risk(a: RabbitAction): Option[String] =
    a.action match
      case RabbitAction.Action.Ensure(x) =>
        SystemUsers
          .find(_ == x.user)
          .map(u =>
            s"sets the password of the broker account $u and gives it permissions"
          )
      case RabbitAction.Action.Drop(x) =>
        SystemUsers.find(_ == x.user).map(u => s"drops the broker account $u")
      case _ => None

  /** The words of a refusal, the same in both agents. */
  def refusalText(roles: List[String], risk: String): String =
    s"role '${roles.mkString(",")}' may not make this change: it $risk " +
      "(an account of the broker itself; only a role with the operation all may make it)"

  /** Why the caller of `headers` may not make `actions`, or None. Reads the
    * policy as it is now, as the interceptor does for each call.
    */
  def refusal(
      headers: Metadata,
      actions: List[RabbitAction],
      policyPath: Path = AuthInterceptor.PolicyPath,
      revokedPath: Path = AuthInterceptor.RevokedPath
  ): Option[String] =
    for
      header <- Option(headers.get(PathLimits.RoleKey))
      roles = header.split(",").toList.filter(_.nonEmpty)
      if roles.nonEmpty
      (text, _) <- AuthInterceptor.readPolicy(policyPath, revokedPath)
      policy <- Policy.parse(text).toOption
      if !roles.exists(policy.hasAll)
      why <- actions.view.flatMap(risk).headOption
    yield refusalText(roles, why)

  /** The call's failure when the caller may not make the actions: nothing is
    * changed before it.
    */
  def check(headers: Metadata, actions: List[RabbitAction]): IO[Unit] =
    IO.blocking(refusal(headers, actions)).flatMap {
      case None      => IO.unit
      case Some(why) =>
        println(s"rabbit as ${headers.get(PathLimits.RoleKey)} REFUSED: $why")
        IO.raiseError(
          Status.PERMISSION_DENIED
            .withDescription(s"refused: $why")
            .asRuntimeException()
        )
    }
