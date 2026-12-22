// SPDX-License-Identifier: Apache-2.0

package orphera.common

import java.math.BigInteger
import java.security.cert.X509Certificate

import scala.jdk.CollectionConverters.*

/** What each role may do on one node: the file `/etc/orphera-agent/policy`,
  * made for that node by `orphera issue-policy` from `config/access.yaml`. The
  * Go agent reads the same file and applies the same table (agent-go
  * `policy.go`); keep the two the same.
  *
  * The file, one line each:
  * {{{
  * default_role admin            # the role of a certificate with no role in it
  * role viewer facts,version     # operations, comma-separated
  * role deployer copy,fetch
  * paths deployer /etc/ceph/,/srv/   # limits the files that role's calls may name
  * limit deployer packages ceph-*,chrony   # apply-access and apply-software only on these names
  * role admin all
  * }}}
  * `paths` limits a role's copy, check-file, fetch, observe and apply-* calls
  * to the files under those prefixes (Go agent 0.1.212 or later, Scala agent
  * 0.1.218 or later; an older Scala agent does not parse the line and so
  * refuses every call). A node with no policy file allows every call, as
  * before. With one, a call is allowed only to a role that lists an operation
  * containing it; a role not listed, or a certificate that names no valid role,
  * is refused.
  */
final case class Policy(
    defaultRole: String,
    roles: Map[String, Set[String]],
    paths: Map[String, List[String]] = Map.empty,
    krbRealm: String = "",
    krbMode: String = "",
    krbGroups: Map[String, List[String]] = Map.empty,
    limits: Map[String, Map[String, List[String]]] = Map.empty
):

  /** Whether tickets decide anything on this node (Kerberos mode `accept` or
    * `required`; docs/KERBEROS-AUTHZ-DESIGN.md).
    */
  def usesKerberos: Boolean = krbMode == "accept" || krbMode == "required"

  /** The roles the groups give: sorted, each once. */
  def rolesForGroups(groups: List[String]): List[String] =
    groups.flatMap(g => krbGroups.getOrElse(g, Nil)).distinct.sorted

  /** Whether `role` has the operation `all`. */
  def hasAll(role: String): Boolean =
    roles.get(role).exists(_.contains(Policy.All))

  /** Why none of `roles` may make the call `method`, or None when one may (a
    * caller in several groups may do what any of its roles may).
    */
  def refusalAny(roles: List[String], method: String): Option[String] =
    val reasons = roles.map(r => refusal(r, method))
    if reasons.exists(_.isEmpty) then None
    else Some(reasons.flatten.mkString("; "))

  /** Why none of `roles` may use `path`, or None when one may, or when there
    * are no roles (nobody to limit).
    */
  def pathRefusalAny(roles: List[String], path: String): Option[String] =
    val reasons = roles.map(r => pathRefusal(r, path))
    if reasons.forall(_.isDefined) && reasons.nonEmpty then
      Some(reasons.flatten.mkString("; "))
    else None

  /** Why `role` may not use `path` with a call that names a file, or None: the
    * role has no `paths`, or `path` is one of them or under one, after making
    * it absolute, resolving `..` and following symbolic links, so another name
    * for the same place counts too.
    */
  def pathRefusal(role: String, path: String): Option[String] =
    paths.get(role).filter(_.nonEmpty).flatMap { prefixes =>
      val resolved = Policy.resolvePath(path)
      val allowed = prefixes.exists { pre =>
        val d = Policy.realPath(pre)
        Option(d.getParent).isEmpty || resolved.startsWith(d)
      }
      Option.unless(allowed)(
        s"role '$role' may reach files only under ${prefixes.mkString(", ")}; $path is outside"
      )
    }

  /** Why `role` may not act on `name` for `kind` (users, groups, usergroups,
    * packages, units), or None: the role has no `limit` for the kind, or `name`
    * is one of its patterns or starts with one that ends in `*`.
    */
  def limitRefusal(role: String, kind: String, name: String): Option[String] =
    limits
      .get(role)
      .flatMap(_.get(kind))
      .filter(_.nonEmpty)
      .flatMap { patterns =>
        Option.unless(patterns.exists(Policy.limitMatches(_, name)))(
          s"role '$role' ${Policy.LimitWords.getOrElse(kind, kind)} " +
            s"${patterns.mkString(", ")}; $name is not one of them"
        )
      }

  /** Why the call `method` may not act on the names in `needs` (kind and name),
    * or None. Only the `roles` that may make the call count (a role without the
    * operation has no say in it, and no `limit` line for it either, so it must
    * not make the call unlimited); a name is allowed when any of them allows
    * it. The first name refused decides. No roles that may make the call: None
    * (the interceptor has refused such a caller already).
    */
  def limitRefusalAny(
      roles: List[String],
      method: String,
      needs: List[(String, String)]
  ): Option[String] =
    val callers = roles.filter(r => refusal(r, method).isEmpty)
    if callers.isEmpty then None
    else
      needs.view.flatMap { case (kind, name) =>
        val reasons = callers.map(r => limitRefusal(r, kind, name))
        if reasons.exists(_.isEmpty) then None
        else Some(reasons.flatten.mkString("; "))
      }.headOption

  /** Why `role` may not make the call `method` (its bare name, `Install`), or
    * None when it may.
    */
  def refusal(role: String, method: String): Option[String] =
    roles.get(role) match
      case None =>
        Some(s"role '$role' is not in this node's access policy")
      case Some(ops) =>
        if ops.contains(Policy.All) || Policy.allows(ops, method) then None
        else
          val operation = Policy.operationOf(method).getOrElse("(none)")
          Some(
            s"role '$role' may not make the call $method (operation $operation); it may: " +
              ops.toList.sorted.mkString(", ")
          )

object Policy:

  val All = "all"

  /** The kinds a `limit` line may name (docs/RESOURCE-LIMITS-DESIGN.md, L2 and
    * L4).
    */
  val LimitKinds: List[String] =
    List(
      "users",
      "groups",
      "usergroups",
      "packages",
      "units",
      "databases",
      "sqlusers",
      "containers",
      "images",
      "vhosts",
      "rabbitusers"
    )

  /** What each kind limits, in a refusal; the same words as the Go agent. */
  val LimitWords: Map[String, String] = Map(
    "users" -> "may change only the users",
    "groups" -> "may change only the groups",
    "usergroups" -> "may give a user only the groups",
    "packages" -> "may install or remove only the packages",
    "units" -> "may control only the units",
    "databases" -> "may change only the databases",
    "sqlusers" -> "may change only the database users",
    "containers" -> "may remove only the containers",
    "images" -> "may pull or remove only the images",
    "vhosts" -> "may change only the RabbitMQ vhosts",
    "rabbitusers" -> "may change only the RabbitMQ users"
  )

  /** A name as accounts, groups, packages and units are written, with `*`
    * allowed at the end. A bare `*` limits nothing and is refused.
    */
  private val LimitPattern = "^[A-Za-z0-9_][A-Za-z0-9_.@:+~-]*\\*?$".r

  /** An image reference, or the start of one, with `*` allowed at the end (a
    * repository path and a `*`): the characters of a reference, so it takes the
    * `/` that no other kind's names do.
    */
  private val ImageLimitPattern = "^[A-Za-z0-9][A-Za-z0-9._/:@+-]*\\*?$".r

  /** Whether `p` is a pattern a `limit` line accepts for `kind`. */
  def validLimitPattern(kind: String, p: String): Boolean =
    (if kind == "images" then ImageLimitPattern else LimitPattern).matches(p)

  /** Whether `name` is the pattern, or starts with it when it ends in `*`. */
  def limitMatches(pattern: String, name: String): Boolean =
    if pattern.endsWith("*") then name.startsWith(pattern.dropRight(1))
    else pattern == name

  private def addLimit(
      p: Policy,
      role: String,
      kind: String,
      list: String
  ): Either[String, Policy] =
    val patterns = list.split(",").toList.map(_.trim).filter(_.nonEmpty)
    if !p.roles.contains(role) then
      Left(s"limit for role $role, which is not defined above it")
    else if !LimitKinds.contains(kind) then
      Left(
        s"role $role: unknown limit kind $kind (known: ${LimitKinds.mkString(", ")})"
      )
    else if p.limits.get(role).exists(_.contains(kind)) then
      Left(s"role $role has two limit lines for $kind")
    else if patterns.isEmpty then Left(s"role $role has no patterns for $kind")
    else
      patterns.find(pat => !validLimitPattern(kind, pat)) match
        case Some(bad) =>
          Left(
            s"role $role: $bad is not a usable limit pattern (a name, with * allowed at the end only, and not * alone)"
          )
        case None =>
          Right(
            p.copy(limits =
              p.limits + (role -> (p.limits
                .getOrElse(role, Map.empty) + (kind -> patterns)))
            )
          )

  /** The operations a policy may name, each a fixed set of agent calls (bare
    * method names). A call in no operation is allowed only by `all`, so a call
    * added to the agent later is refused to every role but `admin` until it is
    * listed here.
    */
  val Operations: Map[String, Set[String]] = Map(
    "facts" -> Set("GatherFacts"),
    "version" -> Set("GetVersion"),
    "uptime" -> Set("GetUptime"),
    "thread-info" -> Set("GetThreadInfo"),
    "check-file" -> Set("CheckFile"),
    "observe" -> Set("ObserveNode"),
    "apply-files" -> Set("ApplyFiles"),
    "apply-access" -> Set("ApplyAccess"),
    "apply-software" -> Set("ApplySoftware"),
    "apply-database" -> Set("ApplyDatabase"),
    "apply-rabbit" -> Set("ApplyRabbit"),
    "apply-containers" -> Set("ApplyContainers"),
    "apply-keystone" -> Set("ApplyKeystone"),
    "apply-openstack" -> Set("ApplyOpenstack"),
    "apply-certs" -> Set("ApplyCerts"),
    "apply-fetch" -> Set("ApplyFetch"),
    "apply-ironic" -> Set("ApplyIronic"),
    "fetch" -> Set("RemoteFetchFile"),
    "copy" -> Set("CopyFile", "CheckFile"),
    "packages" -> Set(
      "Install",
      "Remove",
      "RunAutoRemove",
      "RunDistUpgrade",
      "InstallDebPackage"
    ),
    "run" -> Set("ExecuteCommand"),
    "reboot" -> Set("TriggerReboot"),
    "shutdown" -> Set("TriggerShutdown"),
    "network" -> Set("ReloadNetwork", "ConfirmNetwork")
  )

  def allows(ops: Set[String], method: String): Boolean =
    ops.exists(op => Operations.get(op).exists(_.contains(method)))

  def operationOf(method: String): Option[String] =
    Operations.toList.sortBy(_._1).collectFirst {
      case (op, methods) if methods.contains(method) => op
    }

  /** Parses the file; Left says what is wrong, and an agent with a file it
    * cannot parse refuses every call rather than allowing them.
    */
  def parse(text: String): Either[String, Policy] =
    val lines = text.linesIterator
      .map(_.takeWhile(_ != '#').trim)
      .filter(_.nonEmpty)
      .toList
    lines
      .foldLeft[Either[String, Policy]](
        Right(Policy("", Map.empty))
      ) { (acc, line) =>
        acc.flatMap { p =>
          line.split("\\s+").toList match
            case "default_role" :: role :: Nil if Operator.validName(role) =>
              Right(p.copy(defaultRole = role))
            case "role" :: name :: ops :: Nil if Operator.validName(name) =>
              val names = ops.split(",").toList.map(_.trim).filter(_.nonEmpty)
              val unknown =
                names.filterNot(n => n == All || Operations.contains(n))
              if names.isEmpty then Left(s"role $name has no operations")
              else if unknown.nonEmpty then
                Left(s"role $name: unknown operation ${unknown.mkString(", ")}")
              else Right(p.copy(roles = p.roles + (name -> names.toSet)))
            case "paths" :: name :: list :: Nil if Operator.validName(name) =>
              val prefixes =
                list.split(",").toList.map(_.trim).filter(_.nonEmpty)
              if !p.roles.contains(name) then
                Left(s"paths for role $name, which is not defined above it")
              else if p.paths.contains(name) then
                Left(s"role $name has two paths lines")
              else if prefixes.isEmpty then Left(s"role $name has no paths")
              else
                prefixes.find(!_.startsWith("/")) match
                  case Some(bad) =>
                    Left(s"role $name: the path $bad is not absolute")
                  case None =>
                    Right(p.copy(paths = p.paths + (name -> prefixes)))
            case "limit" :: name :: kind :: list :: Nil
                if Operator.validName(name) =>
              addLimit(p, name, kind, list)
            case "kerberos_realm" :: realm :: Nil if validRealm(realm) =>
              Right(p.copy(krbRealm = realm))
            case "kerberos_mode" :: mode :: Nil
                if Set("off", "accept", "required").contains(mode) =>
              Right(p.copy(krbMode = mode))
            case "kerberos_group" :: group :: role :: Nil
                if krbGroupName.matches(group) && Operator.validName(role) =>
              if !p.roles.contains(role) then
                Left(
                  s"kerberos_group $group: the role $role is not defined above it"
                )
              else
                val had = p.krbGroups.getOrElse(group, Nil)
                Right(
                  p.copy(krbGroups =
                    p.krbGroups + (group -> (if had.contains(role) then had
                                             else had :+ role))
                  )
                )
            case _ => Left(s"cannot read the policy line: $line")
        }
      }
      .flatMap(p =>
        if p.defaultRole.isEmpty then
          Left("the policy has no default_role line")
        else if p.usesKerberos && p.krbRealm.isEmpty then
          Left(s"kerberos_mode ${p.krbMode} needs a kerberos_realm line")
        else if p.usesKerberos && p.krbGroups.isEmpty then
          Left(
            s"kerberos_mode ${p.krbMode} needs at least one kerberos_group line, or nobody has a role"
          )
        else Right(p)
      )

  private def validRealm(r: String): Boolean =
    r.matches("[A-Z0-9][A-Z0-9.-]{0,254}")

  private val krbGroupName = "[A-Za-z0-9_][A-Za-z0-9_.-]{0,63}".r

  /** `path` made absolute, `..` resolved, and symbolic links followed (for a
    * file that does not exist yet, those in its directory).
    */
  def resolvePath(path: String): java.nio.file.Path =
    val abs = java.nio.file.Paths.get(path).toAbsolutePath.normalize
    if java.nio.file.Files.exists(abs) then realPath(abs)
    else
      Option(abs.getParent) match
        case Some(parent) => realPath(parent).resolve(abs.getFileName)
        case None         => abs

  def realPath(path: String): java.nio.file.Path =
    realPath(java.nio.file.Paths.get(path))

  private def realPath(path: java.nio.file.Path): java.nio.file.Path =
    scala.util
      .Try(path.toRealPath())
      .getOrElse(path.toAbsolutePath.normalize)

  /** The serial numbers in a `revoked` file: hexadecimal, one per line, `#`
    * starts a comment. Lower-case, no leading zeros.
    */
  def parseRevoked(text: String): Set[String] =
    text.linesIterator
      .map(_.takeWhile(_ != '#').trim.toLowerCase)
      .filter(_.nonEmpty)
      .map(normaliseSerial)
      .toSet

  def normaliseSerial(hex: String): String =
    scala.util
      .Try(new BigInteger(hex.stripPrefix("0x"), 16).toString(16))
      .getOrElse(hex)

  def serialOf(c: X509Certificate): String = c.getSerialNumber.toString(16)

  /** The role a caller's certificate gives: the OU of an operator certificate;
    * `defaultRole` for one with no OU at all (the orchestrator's own). One with
    * an OU that is not a valid role has none: refused.
    */
  def roleOf(c: X509Certificate, defaultRole: String): Either[String, String] =
    Operator.fromCertificate(c) match
      case Some(op)                                         => Right(op.role)
      case None if hasOu(c.getSubjectX500Principal.getName) =>
        Left(
          s"the client certificate ${c.getSubjectX500Principal.getName} names no valid operator and role"
        )
      case None => Right(defaultRole)

  private def hasOu(dn: String): Boolean =
    scala.util
      .Try(
        new javax.naming.ldap.LdapName(dn).getRdns.asScala
          .exists(_.getType.equalsIgnoreCase("OU"))
      )
      .getOrElse(true)
