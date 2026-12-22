// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import cats.effect.*
import cats.syntax.all.*

import io.circe.Json
import io.circe.yaml.parser

import orphera.common.{Operator, Policy}

/** `orphera issue-policy`: what each role may do, from `access.yaml`, put on
  * each node as `/etc/orphera-agent/policy` (and `revoked`) over SSH. The agent
  * applies it to every call, by the role in the caller's client certificate
  * (see docs/ACCESS-CONTROL-DESIGN.md). A node with no policy file allows every
  * call, as before.
  *
  * {{{
  * default_role: admin            # for a certificate with no role in it
  * roles:
  *   viewer:
  *     allow: [facts, version, uptime, thread-info, check-file, fetch]
  *   deployer:
  *     allow: [facts, copy, packages]
  *     nodes: [group:ceph, tst7]  # only these nodes; else every node
  *     paths: ["/etc/ceph/"]      # the calls that name a file only under these
  *   admin:
  *     allow: all
  * revoked: ["1a2b3c", "mallory@LJALBINSON.COM"]  # serial numbers of certificates, and Kerberos principals, not to accept
  * kerberos:                      # K2, docs/KERBEROS-AUTHZ-DESIGN.md: roles from FreeIPA groups
  *   realm: LJALBINSON.COM
  *   mode: off                    # the default for every node: off | accept | required
  *   groups:                      # IPA group: the role (or list of roles) it gives
  *     orphera-viewers: viewer
  *     orphera-deployers: [deployer, viewer]
  *   nodes:                       # nodes (and group:<name>) that are not on the default mode
  *     accept: [bao0, bao1]
  *     required: [group:openbao]
  * }}}
  */
object AccessPolicy:

  /** The first agent version that applies a policy file. An older agent ignores
    * it and allows everything, so a policy is not placed on one.
    */
  val MinAgentVersion = "0.1.211"

  /** The first Go agent version that limits a role to `paths`; an agent that
    * cannot read a `paths` line refuses every call, so a policy with one is not
    * placed on it.
    */
  val MinAgentForPaths = "0.1.212"

  /** The same for the Scala agent, which gained the typed calls and path limits
    * to match the Go agent in 0.1.218.
    */
  val MinScalaAgentForPaths = "0.1.218"

  /** The first Go agent that reads the `kerberos_*` lines of a policy, and the
    * first Scala agent (docs/KERBEROS-AUTHZ-DESIGN.md, K4). An older agent
    * refuses every call under such a policy, so one is not placed on it.
    */
  val MinAgentForKerberos = "0.1.238"
  val MinScalaAgentForKerberos = "0.1.239"

  /** The first agent (Go and Scala) that reads the `limit` lines of a policy
    * and refuses names outside them (docs/RESOURCE-LIMITS-DESIGN.md, L2 and
    * L3). An older agent refuses every call under such a policy, so one is not
    * placed on it.
    */
  val MinAgentForLimits = "0.1.245"

  /** The first agent (Go and Scala) that knows each `limit` kind added after
    * 0.1.245 (docs/RESOURCE-LIMITS-DESIGN.md, L4): `databases` and `sqlusers`
    * from 0.1.247, `containers` and `images` from 0.1.248, `vhosts` and `rabbitusers` from
    * 0.1.249. An older agent reads
    * a line with such a kind as an error and refuses every call, so a policy
    * with one is not placed on it (`limitMinAgent`).
    */
  val LimitKindMinAgent: Map[String, String] = Map(
    "databases" -> "0.1.247",
    "sqlusers" -> "0.1.247",
    "containers" -> "0.1.248",
    "images" -> "0.1.248",
    "vhosts" -> "0.1.249",
    "rabbitusers" -> "0.1.249"
  )

  /** Kerberos in `access.yaml`: the realm, which IPA group gives which roles,
    * the mode for nodes not named below, and the nodes that are on `accept` or
    * `required` instead.
    */
  final case class KerberosSpec(
      realm: String,
      groups: List[(String, List[String])],
      mode: String,
      accept: List[String],
      required: List[String]
  )

  private val KerberosModes = Set("off", "accept", "required")

  final case class Role(
      name: String,
      allow: Set[String],
      nodes: Option[List[String]],
      paths: Option[List[String]] = None,
      limits: List[(String, List[String])] = Nil
  )

  final case class Spec(
      defaultRole: String,
      roles: List[Role],
      revoked: List[String],
      kerberos: Option[KerberosSpec] = None
  )

  private val RoleKeys = Set("allow", "nodes", "paths", "limits")

  /** The policy in `text` (YAML), or what is wrong with it. */
  def parse(text: String): Either[String, Spec] =
    parser
      .parse(text)
      .left
      .map(e => s"not valid YAML: ${e.getMessage}")
      .flatMap { json =>
        json.asObject.toRight("expected a mapping at the top").flatMap { top =>
          val unknown = top.keys.toList
            .filterNot(k =>
              Set("default_role", "roles", "revoked", "kerberos").contains(k)
            )
          if unknown.nonEmpty then
            Left(s"unknown key(s): ${unknown.mkString(", ")}")
          else
            for
              default <- top("default_role") match
                case None       => Right("admin")
                case Some(json) =>
                  json.asString
                    .filter(Operator.validName)
                    .toRight("default_role must be a role name")
              rolesJson <- top("roles")
                .flatMap(_.asObject)
                .toRight("roles: a mapping of role names is needed")
              roles <- rolesJson.toList.traverse { case (name, body) =>
                role(name, body)
              }
              revoked <- top("revoked") match
                case None       => Right(Nil)
                case Some(json) =>
                  json.asArray
                    .toRight(
                      "revoked must be a list of serial numbers and principals"
                    )
                    .flatMap(
                      _.toList.traverse(j =>
                        j.asString
                          .filter(r =>
                            r.matches("(0x)?[0-9a-fA-F]+") || isPrincipal(r)
                          )
                          .toRight(
                            s"revoked: not a serial number or a principal: $j (write each one in quotes: a serial as hexadecimal, a principal as name@REALM)"
                          )
                      )
                    )
              kerberos <- top("kerberos") match
                case None       => Right(None)
                case Some(json) => kerberosSpec(json, roles).map(Some(_))
              _ <- Either.cond(
                roles.exists(_.name == default),
                (),
                s"default_role '$default' is not one of the roles; certificates with no role would be refused everywhere"
              )
              _ <- Either.cond(roles.nonEmpty, (), "roles: none given")
            yield Spec(default, roles, revoked, kerberos)
        }
      }

  /** `name@REALM`, as in the revoked list. */
  def isPrincipal(text: String): Boolean =
    text.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,63}@[A-Z0-9][A-Z0-9.-]{0,254}")

  private val KerberosKeys = Set("realm", "mode", "groups", "nodes")

  private def stringList(json: Json): Option[List[String]] =
    json.asString
      .map(List(_))
      .orElse(json.asArray.flatMap(_.toList.traverse(_.asString)))
      .filter(_.nonEmpty)

  private def kerberosSpec(
      json: Json,
      roles: List[Role]
  ): Either[String, KerberosSpec] =
    for
      obj <- json.asObject.toRight(
        "kerberos: expected realm:, groups: and optionally mode: and nodes:"
      )
      _ <- obj.keys.toList.filterNot(KerberosKeys.contains) match
        case Nil     => Right(())
        case unknown =>
          Left(s"kerberos: unknown key(s): ${unknown.mkString(", ")}")
      realm <- obj("realm")
        .flatMap(_.asString)
        .filter(_.matches("[A-Z0-9][A-Z0-9.-]{0,254}"))
        .toRight("kerberos: realm: is needed, in capitals (LJALBINSON.COM)")
      mode <- obj("mode") match
        case None       => Right("off")
        case Some(json) =>
          // YAML reads an unquoted off as the boolean false.
          json.asString
            .orElse(json.asBoolean.filterNot(identity).map(_ => "off"))
            .filter(KerberosModes.contains)
            .toRight("kerberos: mode: is off, accept or required")
      groupsObj <- obj("groups")
        .flatMap(_.asObject)
        .filter(_.nonEmpty)
        .toRight(
          "kerberos: groups: is needed, a mapping of IPA group to role (or list of roles)"
        )
      groups <- groupsObj.toList.traverse { case (group, body) =>
        for
          _ <- Either.cond(
            group.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,63}"),
            (),
            s"kerberos: group '$group' is not a usable IPA group name"
          )
          names <- stringList(body).toRight(
            s"kerberos: group $group: a role name, or a list of them"
          )
          _ <- names.traverse(n =>
            Either.cond(
              roles.exists(_.name == n),
              (),
              s"kerberos: group $group gives the role '$n', which is not one of the roles"
            )
          )
        yield group -> names.distinct
      }
      nodesObj <- obj("nodes") match
        case None       => Right(None)
        case Some(json) =>
          json.asObject
            .toRight("kerberos: nodes: has accept: and required: lists")
            .map(Some(_))
      _ <- nodesObj.map(
        _.keys.toList.filterNot(Set("accept", "required"))
      ) match
        case Some(unknown) if unknown.nonEmpty =>
          Left(s"kerberos: nodes: unknown key(s): ${unknown.mkString(", ")}")
        case _ => Right(())
      accept <- nodeList(nodesObj, "accept")
      required <- nodeList(nodesObj, "required")
    yield KerberosSpec(realm, groups, mode, accept, required)

  private def nodeList(
      nodes: Option[io.circe.JsonObject],
      key: String
  ): Either[String, List[String]] =
    nodes.flatMap(_(key)) match
      case None       => Right(Nil)
      case Some(json) =>
        json.asArray
          .flatMap(_.toList.traverse(_.asString))
          .filter(_.forall(_.nonEmpty))
          .toRight(
            s"kerberos: nodes: $key: is a list of node names and group:<name>"
          )

  /** The Kerberos mode `node` is on: `required` or `accept` when it is named
    * (or in a named group) there, else the default mode.
    */
  def kerberosMode(
      k: KerberosSpec,
      node: String,
      groups: List[Group],
      nodeNames: List[String]
  ): Either[String, String] =
    def listed(selectors: List[String]) =
      selectors
        .traverse(members(_, groups, nodeNames))
        .map(_.flatten.contains(node))
    for
      req <- listed(k.required)
      acc <- listed(k.accept)
      _ <- Either.cond(
        !(req && acc),
        (),
        s"node $node is in both kerberos nodes: accept and required"
      )
    yield if req then "required" else if acc then "accept" else k.mode

  private def role(name: String, body: Json): Either[String, Role] =
    for
      _ <- Either.cond(
        Operator.validName(name),
        (),
        s"role '$name' is not a usable name (lower-case letters, digits, '.', '_' and '-')"
      )
      obj <- body.asObject.toRight(
        s"role $name: expected allow: and optionally nodes:"
      )
      _ <- obj.keys.toList.filterNot(RoleKeys.contains) match
        case Nil     => Right(())
        case unknown =>
          Left(s"role $name: unknown key(s): ${unknown.mkString(", ")}")
      allow <- obj("allow") match
        case None    => Left(s"role $name: allow: is needed")
        case Some(j) =>
          j.asString
            .map(List(_))
            .orElse(j.asArray.flatMap(_.toList.traverse(_.asString)))
            .toRight(s"role $name: allow: is a list of operations, or all")
      unknownOps = allow.filterNot(op =>
        op == Policy.All || Policy.Operations.contains(op)
      )
      _ <- Either.cond(
        unknownOps.isEmpty && allow.nonEmpty,
        (),
        if allow.isEmpty then s"role $name: allow: is empty"
        else
          s"role $name: unknown operation(s) ${unknownOps.mkString(", ")} " +
            s"(known: ${Policy.Operations.keys.toList.sorted.mkString(", ")}, all)"
      )
      nodes <- obj("nodes") match
        case None    => Right(None)
        case Some(j) =>
          j.asArray
            .flatMap(_.toList.traverse(_.asString))
            .filter(_.nonEmpty)
            .map(Some(_))
            .toRight(
              s"role $name: nodes: is a list of node names and group:<name>"
            )
      paths <- obj("paths") match
        case None    => Right(None)
        case Some(j) =>
          j.asArray
            .flatMap(_.toList.traverse(_.asString))
            .filter(l => l.nonEmpty && l.forall(validPath))
            .map(Some(_))
            .toRight(
              s"role $name: paths: is a list of absolute paths, each starting with / " +
                "and with no spaces, commas or #"
            )
      _ <- Either.cond(
        paths.isEmpty || !(allow.contains(Policy.All) || allow.contains("run")),
        (),
        s"role $name: paths limits the calls that name a file, but a role that can " +
          "run commands can reach any path anyway; take paths or run out"
      )
      _ <- Either.cond(
        paths.isEmpty || allow.exists(op =>
          op == Policy.All || FileOperations.contains(op)
        ),
        (),
        s"role $name: paths limits the calls that name a file (" +
          FileOperations.mkString(", ") + "), and this role allows none of them"
      )
      limits <- limitsOf(name, obj("limits"), allow)
    yield Role(name, allow.toSet, nodes, paths, limits)

  /** The operation each kind of `limits:` needs: a limit for a kind the role
    * has no operation for is a mistake (a typo guard), as `paths` for a role
    * with no file operation is.
    */
  private val LimitOperation: Map[String, String] = Map(
    "users" -> "apply-access",
    "groups" -> "apply-access",
    "usergroups" -> "apply-access",
    "packages" -> "apply-software",
    "units" -> "apply-software",
    "databases" -> "apply-database",
    "sqlusers" -> "apply-database",
    "containers" -> "apply-containers",
    "images" -> "apply-containers",
    "vhosts" -> "apply-rabbit",
    "rabbitusers" -> "apply-rabbit"
  )

  private def limitsOf(
      name: String,
      json: Option[Json],
      allow: List[String]
  ): Either[String, List[(String, List[String])]] =
    json match
      case None    => Right(Nil)
      case Some(j) =>
        j.asObject
          .toRight(
            s"role $name: limits: is a mapping from a kind (${Policy.LimitKinds.mkString(", ")}) to a list of names"
          )
          .flatMap { obj =>
            val unknown =
              obj.keys.toList.filterNot(k => Policy.LimitKinds.contains(k))
            if unknown.nonEmpty then
              Left(
                s"role $name: limits: unknown kind(s) ${unknown.mkString(", ")} " +
                  s"(known: ${Policy.LimitKinds.mkString(", ")})"
              )
            else
              Policy.LimitKinds
                .flatMap(kind => obj(kind).map(kind -> _))
                .traverse { case (kind, list) =>
                  for
                    names <- list.asArray
                      .flatMap(_.toList.traverse(_.asString))
                      .filter(l =>
                        l.nonEmpty && l
                          .forall(Policy.validLimitPattern(kind, _))
                      )
                      .toRight(
                        s"role $name: limits: $kind: is a list of names, each a name or a name ending in * " +
                          "(not * alone), made of letters, digits and . _ @ : + ~ - (an image also /)"
                      )
                    needed = LimitOperation.getOrElse(kind, "")
                    _ <- Either.cond(
                      allow.contains(Policy.All) || allow.contains(needed),
                      (),
                      s"role $name: limits: $kind: limits the operation $needed, and this role does not allow it"
                    )
                  yield kind -> names
                }
          }

  /** The operations that change what a `limit` line can limit, and the kinds of
    * limit each needs, for the warning of `unlimited`.
    */
  private val LimitsOfOperation: List[(String, List[String])] = List(
    "apply-access" -> List("users", "groups", "usergroups"),
    "apply-software" -> List("packages", "units"),
    "apply-database" -> List("databases", "sqlusers"),
    "apply-containers" -> List("containers", "images"),
    "apply-rabbit" -> List("vhosts", "rabbitusers")
  )

  /** Warnings for roles that may apply users, groups, packages or units, and
    * have no `limits:` for some kind of them, so can change any name of that
    * kind (L1 still refuses the root-equivalent changes). A role with `all` or
    * `run` is root anyway and is not listed.
    */
  def unlimited(spec: Spec): List[String] =
    spec.roles
      .filterNot(r => r.allow.contains(Policy.All) || r.allow.contains("run"))
      .flatMap { r =>
        LimitsOfOperation.flatMap { case (op, kinds) =>
          val open = kinds.filterNot(k => r.limits.exists(_._1 == k))
          Option
            .when(r.allow.contains(op) && open.nonEmpty)(
              s"role ${r.name}: $op with no limit for ${open.mkString(", ")}: it can change any of those names"
            )
            .toList
        }
      }

  /** The operations whose calls name a file, which a role's `paths` limit. */
  private val FileOperations: List[String] = List(
    "copy",
    "check-file",
    "fetch",
    "observe",
    "apply-files",
    "apply-access",
    "apply-openstack",
    "apply-certs",
    "apply-fetch"
  )

  private def validPath(p: String): Boolean =
    p.startsWith("/") && !p.exists(c => c == ',' || c == '#' || c.isWhitespace)

  /** The node names a selector means: `group:<name>` or a node's own name. */
  def members(
      selector: String,
      groups: List[Group],
      nodeNames: List[String]
  ): Either[String, List[String]] =
    if selector.startsWith("group:") then
      val g = selector.stripPrefix("group:")
      groups
        .find(_.name == g)
        .map(_.members)
        .toRight(s"no node group '$g' in the inventory")
    else if nodeNames.contains(selector) then Right(List(selector))
    else Left(s"no node '$selector' in the inventory")

  /** Checks every `nodes:` selector against the inventory, so a typo is an
    * error here and not a role that silently applies nowhere.
    */
  def check(
      spec: Spec,
      groups: List[Group],
      nodeNames: List[String]
  ): Either[String, Unit] =
    spec.roles
      .flatMap(r => r.nodes.getOrElse(Nil).map(r.name -> _))
      .traverse { case (role, sel) =>
        members(sel, groups, nodeNames).left.map(e => s"role $role: $e")
      }
      .flatMap(_ =>
        spec.kerberos.toList
          .flatMap(k =>
            (k.accept ++ k.required).map(sel =>
              members(sel, groups, nodeNames).left
                .map(e => s"kerberos nodes: $e")
                .void
            ) ++ nodeNames.map(n => kerberosMode(k, n, groups, nodeNames).void)
          )
          .sequence
      )
      .void

  /** The policy file for `node`: the roles that apply to it. A role limited to
    * other nodes is not listed, so on this node it is refused.
    */
  def policyFor(
      spec: Spec,
      node: String,
      groups: List[Group],
      nodeNames: List[String]
  ): Either[String, String] =
    spec.roles
      .traverse { r =>
        (r.nodes match
          case None      => Right(true)
          case Some(sel) =>
            sel
              .traverse(members(_, groups, nodeNames))
              .map(_.flatten.contains(node))
        ).map(applies => r -> applies)
      }
      .map(_.collect { case (r, true) => r })
      .flatMap { applying =>
        val lines = applying.flatMap { r =>
          val ops =
            if r.allow.contains(Policy.All) then Policy.All
            else r.allow.toList.sorted.mkString(",")
          s"role ${r.name} $ops" ::
            r.paths.map(ps => s"paths ${r.name} ${ps.mkString(",")}").toList ++
            r.limits.map { case (kind, names) =>
              s"limit ${r.name} $kind ${names.mkString(",")}"
            }
        }
        kerberosLines(spec, node, applying.map(_.name), groups, nodeNames)
          .map { krb =>
            (List(
              s"# Made by orphera issue-policy for $node from the access policy. Do not edit: it is replaced the next time.",
              s"default_role ${spec.defaultRole}"
            ) ++ lines ++ krb).mkString("", "\n", "\n")
          }
      }

  /** The `kerberos_*` lines for `node`: none when it is on mode `off` (or
    * access.yaml has no kerberos section); else the realm, the mode, and each
    * group's roles that apply on this node. A node whose Kerberos groups give
    * it no role at all is an error, not a policy nobody can use.
    */
  private def kerberosLines(
      spec: Spec,
      node: String,
      rolesHere: List[String],
      groups: List[Group],
      nodeNames: List[String]
  ): Either[String, List[String]] =
    spec.kerberos match
      case None    => Right(Nil)
      case Some(k) =>
        kerberosMode(k, node, groups, nodeNames).flatMap {
          case "off" => Right(Nil)
          case mode  =>
            val groupLines = k.groups.flatMap { case (group, roles) =>
              roles
                .filter(rolesHere.contains)
                .map(r => s"kerberos_group $group $r")
            }
            Either.cond(
              groupLines.nonEmpty,
              s"kerberos_realm ${k.realm}" :: s"kerberos_mode $mode" :: groupLines,
              s"node $node is on Kerberos mode $mode, but none of the roles its groups give applies to this node"
            )
        }

  def revokedText(spec: Spec): String =
    spec.revoked
      .map(r =>
        if r.contains("@") then r.toLowerCase else Policy.normaliseSerial(r)
      )
      .distinct
      .sorted
      .mkString(
        "# Serial numbers (hexadecimal) of client certificates, and Kerberos principals, not accepted.\n",
        "\n",
        "\n"
      )

  /** The agent calls (bare method names) `command` makes on its nodes, which
    * nodes (None: every node), and what to call it in a message. None for a
    * command that makes no call the policy governs: one that goes over SSH
    * (`bootstrap`, `issue-certs`, `issue-policy`, `teardown`), one that runs on
    * this machine, and a playbook or pipeline, whose calls are only known as it
    * runs (the agent refuses those).
    */
  def callsOf(
      command: Command
  ): Option[(List[String], Option[List[String]], String)] =
    command match
      case Command.Install(_, nodes, _) =>
        Some((List("Install"), nodes, "install packages"))
      case Command.Remove(_, nodes, _) =>
        Some((List("Remove"), nodes, "remove packages"))
      case Command.AutoRemove(nodes, _) =>
        Some((List("RunAutoRemove"), nodes, "remove unused packages"))
      case Command.DistUpgrade(nodes, _) =>
        Some((List("RunDistUpgrade"), nodes, "upgrade packages"))
      case Command.Copy(_, _, nodes, _, _, _) =>
        Some((List("CheckFile", "CopyFile"), nodes, "copy files"))
      case Command.WriteFile(_, _, nodes, _, _, _) =>
        Some((List("CheckFile", "CopyFile"), nodes, "write files"))
      case Command.NetworkApply(nodes, _) =>
        Some(
          (
            List("ReloadNetwork", "ConfirmNetwork", "CheckFile"),
            nodes,
            "reload the network"
          )
        )
      case Command.DeployAgent(_, _, nodes, _, _, _) =>
        Some(
          (
            List("CheckFile", "CopyFile", "InstallDebPackage", "GetVersion"),
            nodes,
            "deploy the agent"
          )
        )
      case Command.Fetch(_, _, nodes) =>
        Some((List("RemoteFetchFile"), nodes, "fetch files"))
      case Command.Facts(nodes) =>
        Some((List("GatherFacts"), nodes, "read facts"))
      case Command.Version(nodes) =>
        Some((List("GetVersion"), nodes, "read versions"))
      case Command.Uptime(nodes) =>
        Some((List("GetUptime"), nodes, "read uptime"))
      case Command.Threads(nodes, _, _) =>
        Some((List("GetThreadInfo"), nodes, "read thread information"))
      case Command.Reboot(nodes, _, wait, _) =>
        Some(
          (
            List("TriggerReboot") ++
              (if wait then List("CheckFile", "GetUptime") else Nil),
            nodes,
            "reboot"
          )
        )
      case Command.Shutdown(nodes, _, _) =>
        Some((List("TriggerShutdown"), nodes, "shut down"))
      case Command.RunCommand(_, nodes, _, _) =>
        Some((List("ExecuteCommand"), nodes, "run commands"))
      // An apply reads the node with GatherFacts and ObserveNode, and changes
      // it with the typed calls its kinds need (ApplyFiles, ApplyAccess,
      // ApplySoftware); only a `command` resource, or a guard on one, runs
      // anything (ExecuteCommand). A YAML description that cannot be read is taken to need it.
      // A Scala description is not read here, so neither what it needs nor
      // the nodes it names are known: guessing run on every node refused a role
      // that needs no run. The agents enforce, naming what was refused.
      case Command.Apply(path, _, _, _) if path.endsWith(".scala") => None
      case Command.Apply(path, check, nodes, _)                    =>
        Some(
          (
            applyMethods(path, check),
            nodes,
            if check then "check descriptions" else "apply descriptions"
          )
        )
      case _ => None

  /** The agent calls applying the description at `path` makes (with `check`:
    * only the reading ones), from the kinds of its resources.
    */
  private[orchestrator] def applyMethods(
      path: String,
      check: Boolean
  ): List[String] =
    val reads = List("GatherFacts", "ObserveNode")
    ApplyYaml.load(path).toOption match
      case None    => if check then reads else reads :+ "ExecuteCommand"
      case Some(d) =>
        import ApplyResource.*
        val rs = d.resources
        val runs = rs.exists {
          case c: Command => !check || c.guarded
          case _          => false
        }
        val files = !check && rs.exists {
          case _: File | _: Directory | _: Symlink | _: Sysctl |
              _: KernelModule | _: LineInFile =>
            true
          case _ => false
        }
        val access = !check && rs.exists {
          case _: User | _: Group | _: AuthorizedKey | _: Mount => true
          case _                                                => false
        }
        val software = !check && rs.exists {
          case _: Package | _: Service | _: SystemdReload => true
          case _                                          => false
        }
        val database = !check && rs.exists {
          case _: SqlDatabase => true
          case _              => false
        }
        val rabbit = !check && rs.exists {
          case _: RabbitAccount => true
          case _                => false
        }
        val keystone = !check && rs.exists {
          case _: KeystoneEntries => true
          case _                  => false
        }
        val openstack = !check && rs.exists {
          case _: OpenstackFlavor | _: OpenstackKeypair | _: OpenstackNetwork |
              _: OpenstackSecurityGroup | _: OpenstackImage =>
            true
          case _ => false
        }
        val containers = !check && rs.exists {
          case _: ContainerAbsent | _: ContainerImages => true
          case _                                       => false
        }
        val ironic = !check && rs.exists {
          case _: IronicNode => true
          case _             => false
        }
        reads ++ List(
          Option.when(files)("ApplyFiles"),
          Option.when(access)("ApplyAccess"),
          Option.when(software)("ApplySoftware"),
          Option.when(database)("ApplyDatabase"),
          Option.when(rabbit)("ApplyRabbit"),
          Option.when(keystone)("ApplyKeystone"),
          Option.when(openstack)("ApplyOpenstack"),
          Option.when(containers)("ApplyContainers"),
          Option.when(ironic)("ApplyIronic"),
          Option.when(runs)("ExecuteCommand")
        ).flatten

  /** The roles a caller has on `node`, and whom to call them, or None when the
    * orchestrator cannot tell (so it says nothing and the agent decides). The
    * node's Kerberos mode decides: `off` is the certificate's role; `accept` is
    * the roles of the caller's IPA groups when any are known, else the
    * certificate's; `required` is the groups' roles only.
    */
  def rolesOn(
      spec: Spec,
      node: String,
      groups: List[Group],
      nodeNames: List[String],
      operator: Option[Operator],
      krb: Option[CurrentOperator.KrbCaller]
  ): Option[(String, List[String])] =
    val mode = modeOf(spec, node, groups, nodeNames)
    val fromGroups = for
      k <- spec.kerberos
      c <- krb
      roles = rolesForGroups(k, c.groups)
      if roles.nonEmpty
    yield c.user -> roles
    val fromCert = operator.map(o => o.name -> List(o.role))
    mode match
      case "required" => fromGroups
      case "accept"   => fromGroups.orElse(fromCert)
      case _          => fromCert

  /** The Kerberos mode `node` is on: `off` without a kerberos section. */
  def modeOf(
      spec: Spec,
      node: String,
      groups: List[Group],
      nodeNames: List[String]
  ): String =
    spec.kerberos
      .flatMap(k => kerberosMode(k, node, groups, nodeNames).toOption)
      .getOrElse("off")

  val NoTicket: String =
    "this node requires a Kerberos ticket and this run carries none (kinit, then ORPHERA_KERBEROS=1)"

  /** The roles `groups` give under `k`, each once, in the order of `k`. */
  def rolesForGroups(k: KerberosSpec, groups: List[String]): List[String] =
    k.groups
      .filter { case (g, _) => groups.contains(g) }
      .flatMap(_._2)
      .distinct

  /** Why the caller may not run `command`, by the policy `spec`, or None. The
    * same words as the agent's refusal, but before any node is contacted, and
    * for every node at once. A caller with several roles may do what any of
    * them may. Only advice: the agent is what enforces, and a node may hold an
    * older policy than `access.yaml`.
    */
  def earlyRefusal(
      command: Command,
      operator: Option[Operator],
      krb: Option[CurrentOperator.KrbCaller],
      spec: Spec,
      groups: List[Group],
      nodeNames: List[String],
      hasTicket: Boolean = true
  ): Option[String] =
    callsOf(command).flatMap { case (methods, nodes, what) =>
      val targets = nodes.getOrElse(nodeNames).filter(nodeNames.contains)
      val caller = operator.map(_.name).getOrElse("this caller")
      val refused = targets.flatMap { node =>
        // A node on `required` takes no call without a ticket, whoever holds
        // the certificate: said before anything is sent to it.
        if !hasTicket && modeOf(spec, node, groups, nodeNames) == "required"
        then Some(node -> (caller, Nil, NoTicket))
        else
          rolesOn(spec, node, groups, nodeNames, operator, krb).flatMap {
            case (name, roles) =>
              policyFor(spec, node, groups, nodeNames).toOption
                .flatMap(text => Policy.parse(text).toOption)
                .flatMap { p =>
                  val perRole = roles
                    .map(r => methods.flatMap(m => p.refusal(r, m)).headOption)
                  if perRole.forall(_.isDefined) then
                    perRole.flatten.headOption
                      .map(why => node -> (name, roles, why))
                  else None
                }
          }
      }
      if refused.isEmpty then None
      else
        val byReason =
          refused
            .map(_._2._3)
            .distinct
            .map(why => why -> refused.filter(_._2._3 == why).map(_._1))
        val (name, roles, _) = refused.map(_._2).take(1) match
          case List(t) => t
          case _       => ("", Nil, "")
        Some(
          s"$name (${
              if roles.isEmpty then "no ticket" else roles.mkString(", ")
            }) may not $what (access.yaml); " +
            "no node was contacted:\n" +
            byReason
              .map { case (why, nodes) =>
                s"  ${nodes.mkString(", ")}: $why"
              }
              .mkString("\n")
        )
    }

  /** The early check for a command this orchestrator is about to run: only when
    * there is a caller (`ORPHERA_OPERATOR`, or `ORPHERA_KERBEROS` with a
    * ticket) and an `access.yaml`; `ORPHERA_ACCESS_CHECK=off` turns it off. A
    * policy that cannot be read is a warning, not a refusal: the agent decides.
    */
  def early(command: Command): Option[String] =
    if sys.env.get("ORPHERA_ACCESS_CHECK").map(_.trim).contains("off") then None
    else
      val operator = CurrentOperator.current
      val krb = CurrentOperator.kerberos
      // With no operator and no ticket there is still a check: a node on
      // `required` refuses such a call. It says nothing about a policy file it
      // cannot read, since this caller never asked for access control.
      val asked = operator.isDefined || krb.isDefined
      if !Files.isRegularFile(defaultFile) then None
      else
        read(defaultFile)
          .flatMap(spec =>
            check(spec, Inventory.groups, Inventory.all.map(_.name))
              .map(_ => spec)
          ) match
          case Left(err) =>
            if asked then
              Console.err.println(
                s"Warning: early access checks skipped: $err"
              )
            None
          case Right(spec) =>
            earlyRefusal(
              command,
              operator,
              krb,
              spec,
              Inventory.groups,
              Inventory.all.map(_.name),
              Kerberos.principal.isDefined
            )

  /** `1.2.3` or `1.2.3+go` as numbers, for comparing. */
  def versionOf(text: String): Option[(Int, Int, Int)] =
    text.takeWhile(c => c.isDigit || c == '.').split('.').toList match
      case a :: b :: c :: Nil =>
        (a.toIntOption, b.toIntOption, c.toIntOption).tupled
      case _ => None

  def atLeast(agentVersion: String, minimum: String): Boolean =
    (versionOf(agentVersion), versionOf(minimum)).tupled.exists {
      case (have, need) => Ordering[(Int, Int, Int)].gteq(have, need)
    }

  def agentIsNewEnough(agentVersion: String): Boolean =
    atLeast(agentVersion, MinAgentVersion)

  /** Whether `policy` (a node's policy file) limits any role to paths. */
  def limitsPaths(policy: String): Boolean =
    policy.linesIterator.exists(_.startsWith("paths "))

  /** Whether `policy` (a node's policy file) has `limit` lines in it. */
  def limitsNames(policy: String): Boolean =
    policy.linesIterator.exists(_.startsWith("limit "))

  /** The newest agent a policy needs for the kinds of its `limit` lines (see
    * `LimitKindMinAgent`), with the kinds that need it, or None when every kind
    * is one that agents from `MinAgentForLimits` read.
    */
  def limitMinAgent(policy: String): Option[(String, List[String])] =
    val kinds = policy.linesIterator
      .map(_.split("\\s+"))
      .filter(f => f.length > 2 && f(0) == "limit")
      .map(_(2))
      .toList
      .distinct
      .filter(LimitKindMinAgent.contains)
    kinds
      .map(LimitKindMinAgent)
      .reduceOption((a, b) => if atLeast(a, b) then a else b)
      .map(min => min -> kinds.filter(LimitKindMinAgent(_) == min))

  /** Whether this agent reads `limit` lines: Go and Scala alike, from
    * `MinAgentForLimits`.
    */
  def agentCanLimitNames(agentVersion: String): Boolean =
    atLeast(agentVersion, MinAgentForLimits)

  /** Whether `policy` (a node's policy file) has Kerberos lines in it. */
  def usesKerberos(policy: String): Boolean =
    policy.linesIterator.exists(_.startsWith("kerberos_"))

  /** Whether this agent checks tickets: a Go agent from `MinAgentForKerberos`,
    * a Scala agent from `MinScalaAgentForKerberos`.
    */
  def agentCanUseKerberos(agentVersion: String): Boolean =
    if agentVersion.contains("+go") then
      atLeast(agentVersion, MinAgentForKerberos)
    else atLeast(agentVersion, MinScalaAgentForKerberos)

  /** The first agent version that knows each operation added after the policy
    * itself. An agent that does not know an operation refuses the whole policy
    * file (so every call), so a policy that names one is not placed on it.
    */
  val OperationSince: Map[String, String] = Map(
    "observe" -> "0.1.213",
    "apply-files" -> "0.1.214",
    "apply-access" -> "0.1.215",
    "apply-software" -> "0.1.216",
    "apply-database" -> "0.1.224",
    "apply-rabbit" -> "0.1.225",
    "apply-containers" -> "0.1.226",
    "apply-keystone" -> "0.1.227",
    "apply-openstack" -> "0.1.228",
    "apply-certs" -> "0.1.232",
    "apply-fetch" -> "0.1.233",
    "apply-ironic" -> "0.1.241"
  )

  /** The operations in `policy` (a node's policy file) that an agent of
    * `agentVersion` does not know.
    */
  def unknownOperations(policy: String, agentVersion: String): List[String] =
    policy.linesIterator
      .filter(_.startsWith("role "))
      .flatMap(_.split("\\s+").drop(2).flatMap(_.split(",")))
      .toList
      .distinct
      .filter(op =>
        OperationSince.get(op).exists(since => !atLeast(agentVersion, since))
      )

  /** The Go agent from `MinAgentForPaths` on, the Scala agent from
    * `MinScalaAgentForPaths`.
    */
  def agentCanLimitPaths(agentVersion: String): Boolean =
    if agentVersion.contains("+go") then atLeast(agentVersion, MinAgentForPaths)
    else atLeast(agentVersion, MinScalaAgentForPaths)

  // `orphera policy-info`: what a node holds, read over SSH as the files are
  // placed, between markers so that a login banner does not matter.
  private val readHeld: String =
    """sudo sh -c 'cd /etc/orphera-agent; if [ -f policy ]; then echo @@POLICY@@; cat policy; echo @@REVOKED@@; cat revoked 2>/dev/null; echo @@END@@; else echo @@NONE@@; fi'"""

  /** The policy and revoked list a node holds, from the lines `readHeld`
    * printed: None when it has no policy (every call is allowed).
    */
  def parseHeld(lines: List[String]): Either[String, Option[(String, String)]] =
    if lines.exists(_.trim == "@@NONE@@") then Right(None)
    else
      lines.dropWhile(_.trim != "@@POLICY@@") match
        case _ :: afterStart =>
          val (policy, rest) = afterStart.span(_.trim != "@@REVOKED@@")
          rest match
            case _ :: afterMarker =>
              val revoked = afterMarker.takeWhile(_.trim != "@@END@@")
              Right(
                Some(
                  (
                    policy.mkString("", "\n", "\n"),
                    revoked.mkString("", "\n", "\n")
                  )
                )
              )
            case Nil => Left("the node's answer was cut short")
        case Nil => Left("the node did not answer with its policy")

  private def significant(text: String): List[String] =
    text.linesIterator
      .map(_.takeWhile(_ != '#').trim)
      .filter(_.nonEmpty)
      .toList

  /** How what a node holds compares with what access.yaml gives it: no lines
    * when they are the same, else what differs.
    */
  def compare(
      expectedPolicy: String,
      expectedRevoked: Set[String],
      held: Option[(String, String)]
  ): List[String] =
    held match
      case None =>
        List(
          "no policy: every call is allowed (orphera issue-policy puts one on)"
        )
      case Some((policy, revoked)) =>
        val want = significant(expectedPolicy)
        val have = significant(policy)
        val missing = want.filterNot(have.contains)
        val extra = have.filterNot(want.contains)
        val policyLines =
          if want == have then Nil
          else
            List("policy differs from access.yaml") ++
              missing.map(l => s"  missing: $l") ++
              extra.map(l => s"  extra:   $l") ++
              (if missing.isEmpty && extra.isEmpty then
                 List("  the same lines, in another order")
               else Nil)
        val heldRevoked = Policy.parseRevoked(revoked)
        val revokedLines =
          if heldRevoked == expectedRevoked then Nil
          else
            List(
              s"revoked list differs from access.yaml: the node has ${heldRevoked.size} serial(s), access.yaml ${expectedRevoked.size}"
            )
        policyLines ++ revokedLines

  def heldOn(
      node: Node,
      sshUser: String,
      sshKeyPath: Option[String]
  ): IO[Either[String, Option[(String, String)]]] =
    Ref.of[IO, List[String]](Nil).flatMap { seen =>
      SshDeployer
        .sshRunWithInput(
          node,
          sshUser,
          sshKeyPath,
          readHeld,
          "",
          line => seen.update(line :: _)
        ) >> seen.get.map(newestFirst => parseHeld(newestFirst.reverse))
    }

  private val Marker = "@@REVOKED@@"

  /** Reads the policy and the revoked list from stdin (separated by a line
    * `@@REVOKED@@`) and puts each in place if it differs. It does not touch a
    * node that does not require client certificates, since the agent would have
    * no caller role to check. The agent reads the files on every call, so no
    * restart is needed.
    */
  private val install: String =
    """sudo sh -c 'set -e; d=/etc/orphera-agent; t=$(mktemp -d); trap "rm -rf $t" EXIT;
      |if [ ! -f $d/tls/ca.crt ]; then echo "this node does not require client certificates (run issue-certs --client-auth first); nothing changed"; exit 1; fi;
      |: > $t/policy; : > $t/revoked;
      |awk -v p=$t/policy -v r=$t/revoked "BEGIN{o=p} /^@@REVOKED@@$/{o=r;next} {print > o}";
      |changed=0;
      |for f in policy revoked; do if ! cmp -s $t/$f $d/$f; then install -m 644 -o root -g root $t/$f $d/$f.new; mv $d/$f.new $d/$f; changed=1; fi; done;
      |if [ $changed = 1 ]; then echo "policy placed; it applies from the next call"; else echo "policy unchanged"; fi'""".stripMargin
      .replace("\n", " ")

  private val remove: String =
    "sudo sh -c 'rm -f /etc/orphera-agent/policy /etc/orphera-agent/revoked; echo \"policy removed; every call is allowed again\"'"

  def placeOn(
      node: Node,
      sshUser: String,
      sshKeyPath: Option[String],
      policy: String,
      revoked: String,
      onLine: String => IO[Unit]
  ): IO[Unit] =
    SshDeployer.sshRunWithInput(
      node,
      sshUser,
      sshKeyPath,
      install,
      policy + Marker + "\n" + revoked,
      onLine
    )

  def removeFrom(
      node: Node,
      sshUser: String,
      sshKeyPath: Option[String],
      onLine: String => IO[Unit]
  ): IO[Unit] =
    SshDeployer.sshRunWithInput(node, sshUser, sshKeyPath, remove, "", onLine)

  /** `access.yaml` beside the inventory (not in `config/`, which holds the VM
    * configs that the schema checks and the database tools read as such).
    */
  def defaultFile: Path =
    Paths.get(Locations.inventory).resolveSibling("access.yaml")

  def read(path: Path): Either[String, Spec] =
    scala.util
      .Try(Files.readString(path, UTF_8))
      .toEither
      .left
      .map(e => s"cannot read $path: ${e.getMessage}")
      .flatMap(parse(_).left.map(e => s"$path: $e"))
