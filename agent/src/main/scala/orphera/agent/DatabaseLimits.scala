// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import java.nio.file.Path

import cats.effect.*

import io.grpc.{Metadata, Status}

import orphera.common.*

/** The built-in refusals of ApplyDatabase (docs/RESOURCE-LIMITS-DESIGN.md, L4):
  * a role without the operation `all` may not touch the server's own databases
  * or accounts, whatever its `limit` lines. Root on the database server reads
  * and changes everything in it, and one name is enough: Ensure grants all
  * privileges on each database it names (`mysql` is the grant tables), and
  * Ensure or EnsureUser with the user `root` sets the password of the
  * server's administrator. The roles are the ones the interceptor found and
  * put in the request headers, comma-separated, as for `AccessLimits`; a node
  * with no policy, a caller with no role, and a caller with a role that has
  * `all` are not limited. The same rules, in the same words, as the Go agent
  * (`databaselimits.go`).
  */
object DatabaseLimits:

  /** The databases that belong to the server, compared without regard to case
    * (a server may fold names). A list in code, the same in both agents.
    */
  val SystemDatabases: List[String] =
    List("mysql", "sys", "performance_schema", "information_schema")

  /** The accounts the server keeps for itself, at any host. */
  val SystemUsers: List[String] = List("root", "mariadb.sys", "mysql")

  private def inFold(list: List[String], name: String): Boolean =
    list.exists(_.equalsIgnoreCase(name))

  /** What makes the action a change to the server's own databases or accounts,
    * or None when it is not one.
    */
  def risk(a: DatabaseAction): Option[String] =
    a.action match
      case DatabaseAction.Action.Ensure(x) =>
        x.databases
          .find(inFold(SystemDatabases, _))
          .map(d => s"makes or changes the system database $d")
          .orElse(
            Option.when(inFold(SystemUsers, x.user))(
              s"sets the password of the database account ${x.user}"
            )
          )
      case DatabaseAction.Action.Drop(x) =>
        x.databases
          .find(inFold(SystemDatabases, _))
          .map(d => s"drops the system database $d")
          .orElse(
            Option.when(inFold(SystemUsers, x.user))(
              s"drops the database account ${x.user}"
            )
          )
      case DatabaseAction.Action.EnsureUser(x) =>
        Option.when(inFold(SystemUsers, x.user))(
          s"sets the password of the database account ${x.user}"
        )
      case _ => None

  /** The words of a refusal, the same in both agents. */
  def refusalText(roles: List[String], risk: String): String =
    s"role '${roles.mkString(",")}' may not make this change: it $risk " +
      "(a database or account of the server itself; only a role with the operation all may make it)"

  /** Why the caller of `headers` may not make `actions`, or None. Reads the
    * policy as it is now, as the interceptor does for each call.
    */
  def refusal(
      headers: Metadata,
      actions: List[DatabaseAction],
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
  def check(headers: Metadata, actions: List[DatabaseAction]): IO[Unit] =
    IO.blocking(refusal(headers, actions)).flatMap {
      case None      => IO.unit
      case Some(why) =>
        println(
          s"database as ${headers.get(PathLimits.RoleKey)} REFUSED: $why"
        )
        IO.raiseError(
          Status.PERMISSION_DENIED
            .withDescription(s"refused: $why")
            .asRuntimeException()
        )
    }
