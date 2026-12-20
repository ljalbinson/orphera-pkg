// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import java.nio.file.Path

import cats.effect.*

import io.grpc.{Metadata, Status}

import orphera.common.*

/** The built-in refusals of ApplyAccess (docs/RESOURCE-LIMITS-DESIGN.md, L1): a
  * role without the operation `all` may not make a change that is root by
  * definition (`TypedAccess.risk`), whatever its `paths`. The roles are the
  * ones the interceptor found and put in the request headers, comma-separated,
  * as for `PathLimits`; a node with no policy, a caller with no role, and a
  * caller with a role that has `all` are not limited. The same as the Go agent
  * (`accesslimits.go`).
  */
object AccessLimits:

  /** Why the caller of `headers` may not make `actions`, or None. Reads the
    * policy as it is now, as the interceptor does for each call.
    */
  def refusal(
      headers: Metadata,
      actions: List[AccessAction],
      accounts: TypedAccess.Accounts = TypedAccess.Accounts.Live,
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
      risk <- actions.view
        .flatMap(a => TypedAccess.risk(a, accounts))
        .headOption
    yield TypedAccess.refusalText(roles, risk)

  /** The call's failure when the caller may not make the actions: nothing is
    * changed before it.
    */
  def check(headers: Metadata, actions: List[AccessAction]): IO[Unit] =
    IO.blocking(refusal(headers, actions)).flatMap {
      case None      => IO.unit
      case Some(why) =>
        println(s"access as ${headers.get(PathLimits.RoleKey)} REFUSED: $why")
        IO.raiseError(
          Status.PERMISSION_DENIED
            .withDescription(s"refused: $why")
            .asRuntimeException()
        )
    }
