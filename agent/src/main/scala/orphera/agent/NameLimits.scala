// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import java.nio.file.Path

import cats.effect.*

import io.grpc.{Metadata, Status}

import orphera.common.*

/** A role's `limit` lines (docs/RESOURCE-LIMITS-DESIGN.md, L2 and L3): the
  * names `ApplyAccess`, `ApplySoftware`, `ApplyDatabase`, `ApplyContainers` and
  * `ApplyRabbit` may act on. Every action of a call is checked before the first
  * runs, so a refusal changes nothing. The roles are the ones the interceptor
  * found and put in the request headers, as for `PathLimits`; a node with no
  * policy and a caller with no role are not limited. The same rules, in the
  * same words, as the Go agent (`limits.go`).
  */
object NameLimits:

  private def need(kind: String, names: Seq[String]): List[(String, String)] =
    names.toList.filter(_.nonEmpty).map(kind -> _)

  /** The names an ApplyAccess action acts on. A key is a way to log in as its
    * user, so it counts as a change to that user.
    */
  def accessNeeds(a: AccessAction): List[(String, String)] =
    a.action match
      case AccessAction.Action.CreateUser(x) =>
        need("users", List(x.name)) ++
          need("usergroups", x.group :: x.groups.toList)
      case AccessAction.Action.ModifyUser(x) =>
        need("users", List(x.name)) ++
          need("usergroups", x.group :: x.addGroups.toList)
      case AccessAction.Action.DeleteUser(x)  => need("users", List(x.name))
      case AccessAction.Action.CreateGroup(x) => need("groups", List(x.name))
      case AccessAction.Action.ModifyGroup(x) => need("groups", List(x.name))
      case AccessAction.Action.DeleteGroup(x) => need("groups", List(x.name))
      case AccessAction.Action.AddAuthorizedKey(x) =>
        need("users", List(x.user))
      case AccessAction.Action.RemoveAuthorizedKey(x) =>
        need("users", List(x.user))
      case _ => Nil

  /** The names an ApplySoftware action acts on. */
  def softwareNeeds(a: SoftwareAction): List[(String, String)] =
    a.action match
      case SoftwareAction.Action.PackageInstall(x) =>
        need("packages", List(x.name))
      case SoftwareAction.Action.PackageRemove(x) =>
        need("packages", List(x.name))
      case SoftwareAction.Action.UnitControl(x) => need("units", List(x.unit))
      case _                                    => Nil

  /** The names an ApplyDatabase action acts on: the databases, and the user of
    * an Ensure or Drop and of an EnsureUser.
    */
  def databaseNeeds(a: DatabaseAction): List[(String, String)] =
    a.action match
      case DatabaseAction.Action.Ensure(x) =>
        need("databases", x.databases) ++ need("sqlusers", List(x.user))
      case DatabaseAction.Action.Drop(x) =>
        need("databases", x.databases) ++ need("sqlusers", List(x.user))
      case DatabaseAction.Action.EnsureUser(x) =>
        need("sqlusers", List(x.user))
      case _ => Nil

  /** The names an ApplyContainers action acts on: a container to remove, an
    * image to pull or remove.
    */
  def containerNeeds(a: ContainerAction): List[(String, String)] =
    a.action match
      case ContainerAction.Action.RemoveContainer(x) =>
        need("containers", List(x.name))
      case ContainerAction.Action.RemoveImage(x) =>
        need("images", List(x.image))
      case ContainerAction.Action.PullImage(x) =>
        need("images", List(x.image))
      case _ => Nil

  /** The names an ApplyRabbit action acts on: the vhost and the user. */
  def rabbitNeeds(a: RabbitAction): List[(String, String)] =
    a.action match
      case RabbitAction.Action.Ensure(x) =>
        need("vhosts", List(x.vhost)) ++ need("rabbitusers", List(x.user))
      case RabbitAction.Action.Drop(x) =>
        need("vhosts", List(x.vhost)) ++ need("rabbitusers", List(x.user))
      case _ => Nil

  /** Why the caller of `headers` may not make the call `method` on `needs`, or
    * None. Reads the policy as it is now, as the interceptor does for each
    * call.
    */
  def refusal(
      headers: Metadata,
      method: String,
      needs: List[(String, String)],
      policyPath: Path = AuthInterceptor.PolicyPath,
      revokedPath: Path = AuthInterceptor.RevokedPath
  ): Option[String] =
    for
      header <- Option(headers.get(PathLimits.RoleKey))
      roles = header.split(",").toList.filter(_.nonEmpty)
      if roles.nonEmpty && needs.nonEmpty
      (text, _) <- AuthInterceptor.readPolicy(policyPath, revokedPath)
      policy <- Policy.parse(text).toOption
      why <- policy.limitRefusalAny(roles, method, needs)
    yield why

  /** The call's failure when the caller may not act on `needs`: nothing is
    * changed before it.
    */
  def check(
      headers: Metadata,
      method: String,
      needs: List[(String, String)]
  ): IO[Unit] =
    IO.blocking(refusal(headers, method, needs)).flatMap {
      case None      => IO.unit
      case Some(why) =>
        println(s"limit as ${headers.get(PathLimits.RoleKey)} REFUSED: $why")
        IO.raiseError(
          Status.PERMISSION_DENIED
            .withDescription(s"refused: $why")
            .asRuntimeException()
        )
    }
