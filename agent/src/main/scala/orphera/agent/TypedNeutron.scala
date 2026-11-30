// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import java.net.http.HttpClient

import orphera.common.*

import Fixed.*
import MiniJson.*
import TypedKeystone.Answer
import TypedOpenstack.{httpClient, novaReason, publicEndpoint, send}

/** The network and security group parts of ApplyOpenstack: Neutron's API, with
  * the admin user's token and Neutron's public endpoint from the catalogue. The
  * same as the Go agent (`applyneutron.go`); keep the two the same. The two
  * reads (`openstack_network`, `openstack_security_group`) are ObserveNode
  * kinds.
  */
object TypedNeutron:

  /** How long, and how often, a network that Neutron still holds is deleted
    * again (as the script did: every 5 s, for 2 minutes). Checks shorten it.
    */
  @volatile private[agent] var retryEveryMillis: Long = 5000L
  @volatile private[agent] var retryForMillis: Long = 120000L

  private def needIpv4Text(what: String, text: String): Unit =
    if !text.matches("[0-9./]+") then
      fail(s"$what is not an IPv4 address or network: '$text'")

  private def validateSubnet(sn: Option[OpenstackSubnet]): Unit =
    sn.foreach { s =>
      TypedKeystone.needNames("subnet name", List(s.name))
      needIpv4Text("a CIDR", s.cidr)
      if s.gateway.nonEmpty then needIpv4Text("a gateway", s.gateway)
      if s.poolStart.isEmpty != s.poolEnd.isEmpty then
        fail("a pool needs a first and a last address")
      if s.poolStart.nonEmpty then
        needIpv4Text("a pool address", s.poolStart)
        needIpv4Text("a pool address", s.poolEnd)
    }

  private def validateNetwork(
      name: String,
      project: String,
      flat: String,
      subnet: Option[OpenstackSubnet]
  ): Unit =
    TypedKeystone.needNames("network name", List(name))
    TypedKeystone.needNames("project", List(project))
    if flat.nonEmpty then
      TypedKeystone.needNames("physical network", List(flat))
    validateSubnet(subnet)

  private def validateRules(rules: Seq[SecurityGroupRule]): Unit =
    rules.foreach { r =>
      if !Set("tcp", "udp", "icmp").contains(r.protocol) then
        fail(s"not a protocol: '${r.protocol}'")
      if r.port < 0 || r.port > 65535 then fail(s"not a port: ${r.port}")
    }

  private def validateGroup(
      name: String,
      project: String,
      rules: Seq[SecurityGroupRule]
  ): Unit =
    TypedKeystone.needNames("security group name", List(name))
    TypedKeystone.needNames("project", List(project))
    validateRules(rules)

  def ensureNetwork(e: EnsureOpenstackNetwork): Unit =
    val access = TypedKeystone.validateAccess(e.keystone)
    validateNetwork(e.name, e.project, e.flat, e.subnet)
    TypedKeystone.scrub(List(access.adminPassword)) {
      doEnsureNetwork(access, e)
    }

  def removeNetwork(r: RemoveOpenstackNetwork): Unit =
    val access = TypedKeystone.validateAccess(r.keystone)
    validateNetwork(r.name, r.project, "", None)
    TypedKeystone.scrub(List(access.adminPassword)) {
      doRemoveNetwork(access, r)
    }

  def ensureSecurityGroup(e: EnsureOpenstackSecurityGroup): Unit =
    val access = TypedKeystone.validateAccess(e.keystone)
    validateGroup(e.name, e.project, e.rules)
    TypedKeystone.scrub(List(access.adminPassword)) {
      doEnsureGroup(access, e)
    }

  def removeSecurityGroup(r: RemoveOpenstackSecurityGroup): Unit =
    val access = TypedKeystone.validateAccess(r.keystone)
    validateGroup(r.name, r.project, Nil)
    TypedKeystone.scrub(List(access.adminPassword)) {
      doRemoveGroup(access, r)
    }

  /** A logged-in session with Neutron as the admin user. */
  private final class Neutron(
      http: HttpClient,
      keystone: String,
      base: String,
      token: String
  ):
    def call(method: String, path: String, body: Option[Json] = None): Answer =
      send(http, method, base + path, body, token)

    def projectId(name: String): String =
      val r = send(
        http,
        "GET",
        keystone + "/v3/projects?name=" + TypedKeystone.esc(name),
        None,
        token
      )
      val projects = r.body.field("projects").map(_.items).getOrElse(Nil)
      projects.headOption
        .filter(_ => r.status == 200)
        .flatMap(_.field("id"))
        .flatMap(_.text)
        .getOrElse(fail(s"project $name not found (HTTP ${r.status})"))

    /** The first item under `key` of the list at `path`, or None. */
    def first(path: String, key: String, what: String): Option[Json] =
      val r = call("GET", path)
      if r.status != 200 then
        fail(s"$what lookup failed: HTTP ${r.status}${novaReason(r)}")
      r.body.field(key).map(_.items).getOrElse(Nil).headOption

    def findNetwork(name: String, project: String): (String, Option[Json]) =
      val pid = projectId(project)
      val q =
        s"name=${TypedKeystone.esc(name)}&project_id=${TypedKeystone.esc(pid)}"
      (pid, first(s"/networks?$q", "networks", "network"))

    def findGroup(name: String, project: String): (String, Option[Json]) =
      val pid = projectId(project)
      val q =
        s"name=${TypedKeystone.esc(name)}&project_id=${TypedKeystone.esc(pid)}"
      (pid, first(s"/security-groups?$q", "security_groups", "security group"))

    def subnetOf(net: Json): Option[Json] =
      first(
        "/subnets?network_id=" + TypedKeystone.esc(textOf(net, "id")),
        "subnets",
        "subnet"
      )

  private def textOf(j: Json, key: String): String =
    j.field(key).flatMap(_.text).getOrElse("")

  private def boolOf(j: Json, key: String): Boolean = j.field(key) match
    case Some(Bool(b)) => b
    case _             => false

  private def login(access: KeystoneAccess): Neutron =
    val http = httpClient(access)
    val byName = strings("name" -> "Default")
    val auth = obj(
      "identity" -> obj(
        "methods" -> Arr(List(Str("password"))),
        "password" -> obj(
          "user" -> obj(
            "name" -> Str("admin"),
            "domain" -> byName,
            "password" -> Str(access.adminPassword)
          )
        )
      ),
      "scope" -> obj(
        "project" -> obj("name" -> Str("admin"), "domain" -> byName)
      )
    )
    val keystone = access.url.stripSuffix("/")
    val r =
      send(
        http,
        "POST",
        keystone + "/v3/auth/tokens",
        Some(obj("auth" -> auth)),
        ""
      )
    if r.status != 201 then
      fail(s"token request for admin failed: HTTP ${r.status}${r.reason}")
    val token = r.subjectToken.getOrElse(
      fail("token request for admin: no token in the answer")
    )
    val endpoint = publicEndpoint(r.body, "network").getOrElse(
      fail("no network service in the catalog")
    )
    new Neutron(
      http,
      keystone,
      if endpoint.endsWith("/v2.0") then endpoint else endpoint + "/v2.0",
      token
    )

  private def isFlat(net: Json, flat: String): Boolean =
    textOf(net, "provider:network_type") == "flat" &&
      textOf(net, "provider:physical_network") == flat

  /** What differs from the description; none means the network is as wanted. */
  private def networkProblems(
      n: Neutron,
      net: Option[Json],
      name: String,
      flat: String,
      shared: Boolean,
      external: Boolean,
      cidr: String
  ): List[String] = net match
    case None        => List(s"network $name is missing")
    case Some(there) =>
      val flags = List(
        Option.when(flat.nonEmpty && !isFlat(there, flat))(
          s"network $name is not flat on $flat"
        ),
        Option.when(boolOf(there, "shared") != shared)(
          s"network $name: shared is ${boolOf(there, "shared")}"
        ),
        Option.when(boolOf(there, "router:external") != external)(
          s"network $name: external is ${boolOf(there, "router:external")}"
        )
      ).flatten
      val subnet: List[String] =
        if cidr.isEmpty then Nil
        else
          n.subnetOf(there) match
            case None => List(s"network $name has no subnet")
            case Some(sub) if textOf(sub, "cidr") != cidr =>
              List(s"subnet of $name is ${textOf(sub, "cidr")}, not $cidr")
            case Some(_) => Nil
      flags ++ subnet

  private def doEnsureNetwork(
      access: KeystoneAccess,
      e: EnsureOpenstackNetwork
  ): Unit =
    val n = login(access)
    val (pid, found) = n.findNetwork(e.name, e.project)
    val net: Json = found match
      case None =>
        val base = List[(String, Json)](
          "name" -> Str(e.name),
          "project_id" -> Str(pid),
          "shared" -> Bool(e.shared),
          "router:external" -> Bool(e.external)
        )
        val provider =
          if e.flat.isEmpty then Nil
          else
            List[(String, Json)](
              "provider:network_type" -> Str("flat"),
              "provider:physical_network" -> Str(e.flat)
            )
        val r = n.call(
          "POST",
          "/networks",
          Some(obj("network" -> obj((base ++ provider)*)))
        )
        if r.status != 200 && r.status != 201 then
          fail(
            s"creating network ${e.name} failed: HTTP ${r.status}${novaReason(r)}"
          )
        r.body.field("network").getOrElse(Obj(Map.empty))
      case Some(there) if e.flat.nonEmpty && !isFlat(there, e.flat) =>
        fail(
          s"network ${e.name} exists but is ${textOf(there, "provider:network_type")} on ${textOf(there, "provider:physical_network")}, not flat on ${e.flat}"
        )
      case Some(there) =>
        val change = List[Option[(String, Json)]](
          Option.when(boolOf(there, "shared") != e.shared)(
            "shared" -> Bool(e.shared)
          ),
          Option.when(boolOf(there, "router:external") != e.external)(
            "router:external" -> Bool(e.external)
          )
        ).flatten
        if change.nonEmpty then
          val r = n.call(
            "PUT",
            "/networks/" + TypedKeystone.esc(textOf(there, "id")),
            Some(obj("network" -> obj(change*)))
          )
          if r.status != 200 then
            fail(
              s"updating network ${e.name} failed: HTTP ${r.status}${novaReason(r)}"
            )
        there
    e.subnet.foreach { sn =>
      n.subnetOf(net) match
        case Some(have) =>
          if textOf(have, "cidr") != sn.cidr then
            fail(
              s"network ${e.name} has the subnet ${textOf(have, "cidr")}, not ${sn.cidr}; delete the network and run again"
            )
        case None =>
          val pool =
            if sn.poolStart.isEmpty then Nil
            else
              List[(String, Json)](
                "allocation_pools" -> Arr(
                  List(
                    obj(
                      "start" -> Str(sn.poolStart),
                      "end" -> Str(sn.poolEnd)
                    )
                  )
                )
              )
          val body = List[(String, Json)](
            "network_id" -> Str(textOf(net, "id")),
            "ip_version" -> Num("4"),
            "name" -> Str(sn.name),
            "cidr" -> Str(sn.cidr),
            "project_id" -> Str(pid),
            "enable_dhcp" -> Bool(sn.dhcp),
            "gateway_ip" -> (if sn.gateway.isEmpty then Nul
                             else Str(sn.gateway))
          ) ++ pool
          val r = n.call("POST", "/subnets", Some(obj("subnet" -> obj(body*))))
          if r.status != 200 && r.status != 201 then
            fail(
              s"creating subnet ${sn.name} failed: HTTP ${r.status}${novaReason(r)}"
            )
    }

  private def doRemoveNetwork(
      access: KeystoneAccess,
      r: RemoveOpenstackNetwork
  ): Unit =
    val n = login(access)
    n.findNetwork(r.name, r.project)._2.foreach { net =>
      val id = textOf(net, "id")
      val ports = n.call("GET", "/ports?network_id=" + TypedKeystone.esc(id))
      if ports.status == 200 then
        ports.body.field("ports").map(_.items).getOrElse(Nil).foreach { p =>
          if textOf(p, "device_owner") != "network:dhcp" then
            n.call("DELETE", "/ports/" + TypedKeystone.esc(textOf(p, "id")))
        }
      val deadline = System.currentTimeMillis() + retryForMillis
      @scala.annotation.tailrec
      def delete(): Unit =
        val d = n.call("DELETE", "/networks/" + TypedKeystone.esc(id))
        if d.status != 204 && d.status != 404 then
          if System.currentTimeMillis() > deadline then
            fail(
              s"network ${r.name} could not be deleted: HTTP ${d.status}${novaReason(d)}"
            )
          Thread.sleep(retryEveryMillis)
          delete()
      delete()
    }

  /** The first port of a rule, or -1 for a rule with none. */
  private def portOf(rule: Json): Long = rule.field("port_range_min") match
    case Some(Num(d)) => d.toLongOption.getOrElse(-1L)
    case _            => -1L

  /** The wanted rules the group does not have (ingress, by protocol and first
    * port).
    */
  private def missingRules(
      sg: Json,
      rules: Seq[SecurityGroupRule]
  ): List[SecurityGroupRule] =
    val have = sg
      .field("security_group_rules")
      .map(_.items)
      .getOrElse(Nil)
      .filter(r => textOf(r, "direction") == "ingress")
      .map(r => (textOf(r, "protocol"), portOf(r)))
      .toSet
    rules.toList.filter(r =>
      !have.contains((r.protocol, if r.port == 0 then -1L else r.port.toLong))
    )

  private def ruleText(r: SecurityGroupRule): String =
    if r.port == 0 then r.protocol + ":" else s"${r.protocol}:${r.port}"

  private def doEnsureGroup(
      access: KeystoneAccess,
      e: EnsureOpenstackSecurityGroup
  ): Unit =
    val n = login(access)
    val (pid, found) = n.findGroup(e.name, e.project)
    val sg = found.getOrElse {
      val r = n.call(
        "POST",
        "/security-groups",
        Some(
          obj(
            "security_group" -> obj(
              "name" -> Str(e.name),
              "description" -> Str(e.description),
              "project_id" -> Str(pid)
            )
          )
        )
      )
      if r.status != 200 && r.status != 201 then
        fail(
          s"creating security group ${e.name} failed: HTTP ${r.status}${novaReason(r)}"
        )
      r.body.field("security_group").getOrElse(Obj(Map.empty))
    }
    missingRules(sg, e.rules).foreach { rule =>
      val ports =
        if rule.port == 0 then Nil
        else
          List[(String, Json)](
            "port_range_min" -> Num(rule.port.toString),
            "port_range_max" -> Num(rule.port.toString)
          )
      val body = List[(String, Json)](
        "security_group_id" -> Str(textOf(sg, "id")),
        "direction" -> Str("ingress"),
        "ethertype" -> Str("IPv4"),
        "protocol" -> Str(rule.protocol),
        "remote_ip_prefix" -> Str("0.0.0.0/0")
      ) ++ ports
      val r = n.call(
        "POST",
        "/security-group-rules",
        Some(obj("security_group_rule" -> obj(body*)))
      )
      if r.status != 200 && r.status != 201 then
        fail(
          s"creating a rule in ${e.name} failed: HTTP ${r.status}${novaReason(r)}"
        )
    }

  private def doRemoveGroup(
      access: KeystoneAccess,
      r: RemoveOpenstackSecurityGroup
  ): Unit =
    val n = login(access)
    n.findGroup(r.name, r.project)._2.foreach { sg =>
      val d =
        n.call(
          "DELETE",
          "/security-groups/" + TypedKeystone.esc(textOf(sg, "id"))
        )
      if d.status != 204 && d.status != 404 then
        fail(
          s"deleting security group ${r.name} failed: HTTP ${d.status}${novaReason(d)}"
        )
    }

  /** Whether the network exists and is as wanted. A cloud that cannot be
    * reached, or that refuses the login, is "no" to both, with the reason.
    */
  def observeNetwork(
      target: String,
      args: scala.collection.Map[String, String]
  ): Map[String, String] =
    val access = TypedKeystone.accessFrom(target, args)
    TypedKeystone.validateAccess(Some(access))
    val name = args.getOrElse("name", "")
    val project = args.getOrElse("project", "")
    val flat = args.getOrElse("flat", "")
    val cidr = args.getOrElse("subnet_cidr", "")
    validateNetwork(name, project, flat, None)
    if cidr.nonEmpty then needIpv4Text("a CIDR", cidr)
    var state = Map("exists" -> "no", "matches" -> "no")
    try
      TypedKeystone.scrub(List(access.adminPassword)) {
        val n = login(access)
        n.findNetwork(name, project)._2.foreach { net =>
          val bad = networkProblems(
            n,
            Some(net),
            name,
            flat,
            args.get("shared").contains("true"),
            args.get("external").contains("true"),
            cidr
          )
          state =
            if bad.isEmpty then Map("exists" -> "yes", "matches" -> "yes")
            else
              Map(
                "exists" -> "yes",
                "matches" -> "no",
                "why" -> bad.mkString("; ")
              )
        }
      }
      state
    catch
      case f: ApplyFailure =>
        Map("exists" -> "no", "matches" -> "no", "why" -> f.getMessage)

  private def rulesFromArg(text: String): List[SecurityGroupRule] =
    val rules = TypedKeystone
      .splitList(text)
      .map { item =>
        val (proto, port) = item.span(_ != ':')
        val digits = port.stripPrefix(":")
        SecurityGroupRule(
          proto,
          if digits.isEmpty then 0
          else digits.toIntOption.getOrElse(fail(s"not a port: '$digits'"))
        )
      }
    validateRules(rules)
    rules

  /** Whether the group exists with every rule. */
  def observeSecurityGroup(
      target: String,
      args: scala.collection.Map[String, String]
  ): Map[String, String] =
    val access = TypedKeystone.accessFrom(target, args)
    TypedKeystone.validateAccess(Some(access))
    val rules = rulesFromArg(args.getOrElse("rules", ""))
    val name = args.getOrElse("name", "")
    val project = args.getOrElse("project", "")
    validateGroup(name, project, rules)
    var state = Map("exists" -> "no", "matches" -> "no")
    try
      TypedKeystone.scrub(List(access.adminPassword)) {
        login(access).findGroup(name, project)._2.foreach { sg =>
          val missing = missingRules(sg, rules)
          state =
            if missing.isEmpty then Map("exists" -> "yes", "matches" -> "yes")
            else
              Map(
                "exists" -> "yes",
                "matches" -> "no",
                "why" -> s"lacks the rules ${missing.map(ruleText).mkString(", ")}"
              )
        }
      }
      state
    catch
      case f: ApplyFailure =>
        Map("exists" -> "no", "matches" -> "no", "why" -> f.getMessage)
