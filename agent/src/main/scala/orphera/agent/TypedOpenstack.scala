// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse.BodyHandlers
import java.net.http.{HttpClient, HttpRequest}
import java.net.{ProxySelector, URI}
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Paths}

import scala.jdk.OptionConverters.*

import orphera.common.*

import Fixed.*
import MiniJson.*
import TypedKeystone.{Answer, requestTimeout}

/** ApplyOpenstack: makes Nova flavors and key pairs, Neutron networks and
  * security groups (in `TypedNeutron`) and Glance images (in `TypedGlance`), or
  * removes them, by calling the cloud's own HTTPS API itself (a token from
  * Keystone, then Nova or Neutron from the catalogue), with the CA file the
  * request names: no script and no helper on the node. It is its own policy
  * operation, `apply-openstack`, since the admin password in the request is the
  * cloud's. The same as the Go agent (`applyopenstack.go`); keep the two the
  * same. The two reads (`openstack_flavor`, `openstack_keypair`) are
  * ObserveNode kinds.
  */
object TypedOpenstack:

  def describe(a: OpenstackAction): String = a.action match
    case OpenstackAction.Action.EnsureFlavor(x)  => s"ensure flavor ${x.id}"
    case OpenstackAction.Action.RemoveFlavor(x)  => s"remove flavor ${x.id}"
    case OpenstackAction.Action.EnsureKeypair(x) =>
      s"ensure key pair ${x.name}"
    case OpenstackAction.Action.RemoveKeypair(x) =>
      s"remove key pair ${x.name}"
    case OpenstackAction.Action.EnsureNetwork(x) =>
      s"ensure network ${x.name}"
    case OpenstackAction.Action.RemoveNetwork(x) =>
      s"remove network ${x.name}"
    case OpenstackAction.Action.EnsureSecurityGroup(x) =>
      s"ensure security group ${x.name}"
    case OpenstackAction.Action.RemoveSecurityGroup(x) =>
      s"remove security group ${x.name}"
    case OpenstackAction.Action.EnsureImage(x) => s"ensure image ${x.name}"
    case OpenstackAction.Action.RemoveImage(x) => s"remove image ${x.name}"
    case _                                     => "unknown action"

  def apply(actions: List[OpenstackAction]): ApplyReply =
    sequence(actions)(describe)(applyOne)

  private def validateFlavor(
      id: String,
      name: String,
      ram: Int,
      vcpus: Int,
      disk: Int
  ): Unit =
    TypedKeystone.needNames("flavor id", List(id))
    TypedKeystone.needNames("flavor name", List(name))
    if ram <= 0 || vcpus <= 0 || disk < 0 then
      fail(
        "a flavor needs positive memory and vCPUs, and a disk of 0 or more"
      )

  /** The owner of a key pair: empty means admin. */
  private def validateOwner(
      keystone: Option[KeystoneAccess],
      name: String,
      user: String,
      password: String,
      project: String
  ): KeystoneAccess =
    val access = TypedKeystone.validateAccess(keystone)
    TypedKeystone.needNames("key pair name", List(name))
    TypedKeystone.needNames("project", List(project))
    if user.nonEmpty then
      TypedKeystone.needNames("key pair owner", List(user))
      TypedKeystone.needPassword("owner's password", password)
    access

  private def validateEnsureKeypair(e: EnsureOpenstackKeypair): KeystoneAccess =
    val access =
      validateOwner(e.keystone, e.name, e.user, e.password, e.project)
    val f = e.privateKeyFile
    if f.nonEmpty && (!f.startsWith("/") || f.contains('\u0000')) then
      fail(s"the private key file must be an absolute path: '$f'")
    access

  private def applyOne(a: OpenstackAction): Unit = a.action match
    case OpenstackAction.Action.EnsureFlavor(e) =>
      val access = TypedKeystone.validateAccess(e.keystone)
      validateFlavor(e.id, e.name, e.ram, e.vcpus, e.disk)
      TypedKeystone.scrub(List(access.adminPassword)) {
        ensureFlavor(access, e)
      }
    case OpenstackAction.Action.RemoveFlavor(r) =>
      val access = TypedKeystone.validateAccess(r.keystone)
      TypedKeystone.needNames("flavor id", List(r.id))
      TypedKeystone.scrub(List(access.adminPassword)) {
        removeFlavor(access, r.id)
      }
    case OpenstackAction.Action.EnsureKeypair(e) =>
      val access = validateEnsureKeypair(e)
      TypedKeystone.scrub(List(access.adminPassword, e.password)) {
        ensureKeypair(access, e)
      }
    case OpenstackAction.Action.RemoveKeypair(r) =>
      val access =
        validateOwner(r.keystone, r.name, r.user, r.password, r.project)
      TypedKeystone.scrub(List(access.adminPassword, r.password)) {
        removeKeypair(access, r)
      }
    case OpenstackAction.Action.EnsureNetwork(e) =>
      TypedNeutron.ensureNetwork(e)
    case OpenstackAction.Action.RemoveNetwork(r) =>
      TypedNeutron.removeNetwork(r)
    case OpenstackAction.Action.EnsureSecurityGroup(e) =>
      TypedNeutron.ensureSecurityGroup(e)
    case OpenstackAction.Action.RemoveSecurityGroup(r) =>
      TypedNeutron.removeSecurityGroup(r)
    case OpenstackAction.Action.EnsureImage(e) => TypedGlance.ensureImage(e)
    case OpenstackAction.Action.RemoveImage(r) => TypedGlance.removeImage(r)
    case _ => fail("an action this agent does not know")

  private[agent] def httpClient(access: KeystoneAccess): HttpClient =
    val builder = HttpClient
      .newBuilder()
      .proxy(
        ProxySelector.of(null)
      ) // no proxy: the agent's environment is its own
      .connectTimeout(java.time.Duration.ofMillis(requestTimeout.toMillis))
    if access.url.startsWith("https://") && access.ca.nonEmpty then
      builder.sslContext(TypedKeystone.sslContext(access.ca))
    builder.build()

  private[agent] def send(
      http: HttpClient,
      method: String,
      url: String,
      body: Option[Json],
      token: String
  ): Answer =
    val publisher = body.fold(BodyPublishers.noBody())(b =>
      BodyPublishers.ofString(render(b))
    )
    val builder =
      try
        HttpRequest
          .newBuilder(URI.create(url))
          .timeout(java.time.Duration.ofMillis(requestTimeout.toMillis))
          .header("Content-Type", "application/json")
      catch
        case e: IllegalArgumentException =>
          fail(s"$method $url: ${e.getMessage}")
    if token.nonEmpty then builder.header("X-Auth-Token", token)
    builder.method(method, publisher)
    val response =
      try http.send(builder.build(), BodyHandlers.ofString())
      catch
        case e: java.io.IOException =>
          fail(s"$method $url: ${Option(e.getMessage).getOrElse(e.toString)}")
    Answer(
      response.statusCode(),
      MiniJson.parse(response.body()).getOrElse(Obj(Map.empty)),
      response.headers().firstValue("X-Subject-Token").toScala
    )

  /** The public URL (no trailing slash) of the first service of the type in a
    * token document's catalogue.
    */
  private[agent] def publicEndpoint(
      doc: Json,
      serviceType: String
  ): Option[String] =
    doc
      .field("token")
      .flatMap(_.field("catalog"))
      .map(_.items)
      .getOrElse(Nil)
      .filter(_.field("type").flatMap(_.text).contains(serviceType))
      .flatMap(_.field("endpoints").map(_.items).getOrElse(Nil))
      .find(_.field("interface").flatMap(_.text).contains("public"))
      .flatMap(_.field("url"))
      .flatMap(_.text)
      .map(_.stripSuffix("/"))

  /** The message of a Nova error document, which is `{"badRequest": {"message":
    * ...}}` and the like, as a suffix.
    */
  private[agent] def novaReason(a: Answer): String = a.body match
    case Obj(fields) =>
      fields.values
        .flatMap(_.field("message").flatMap(_.text))
        .find(_.nonEmpty)
        .fold("")(m => s" $m")
    case _ => ""

  /** A logged-in session with Nova. */
  private final class Nova(http: HttpClient, base: String, token: String):
    def call(method: String, path: String, body: Option[Json] = None): Answer =
      send(http, method, base + path, body, token)

    /** The flavor of that id, or None when there is none. */
    def flavor(id: String): Option[Json] =
      val r = call("GET", s"/flavors/${TypedKeystone.esc(id)}")
      r.status match
        case 200 => r.body.field("flavor")
        case 404 => None
        case s   =>
          fail(s"flavor lookup failed: HTTP $s${novaReason(r)}")

    def deleteFlavor(id: String): Unit =
      val r = call("DELETE", s"/flavors/${TypedKeystone.esc(id)}")
      if !TypedKeystone.okStatus(r.status) && r.status != 202 && r.status != 404
      then fail(s"deleting flavor $id failed: HTTP ${r.status}${novaReason(r)}")

    def keypairExists(name: String): Boolean =
      val r = call("GET", s"/os-keypairs/${TypedKeystone.esc(name)}")
      r.status match
        case 200 => true
        case 404 => false
        case s   =>
          fail(s"key pair lookup failed: HTTP $s${novaReason(r)}")

  /** Logs in as the user (admin when `user` is empty) scoped to the project and
    * finds Nova's public endpoint in the catalogue. The user is of the Default
    * domain.
    */
  private def login(
      access: KeystoneAccess,
      user: String,
      password: String,
      project: String
  ): Nova =
    val http = httpClient(access)
    val (who, secret) =
      if user.isEmpty then ("admin", access.adminPassword) else (user, password)
    val byName = strings("name" -> "Default")
    val auth = obj(
      "identity" -> obj(
        "methods" -> Arr(List(Str("password"))),
        "password" -> obj(
          "user" -> obj(
            "name" -> Str(who),
            "domain" -> byName,
            "password" -> Str(secret)
          )
        )
      ),
      "scope" -> obj(
        "project" -> obj("name" -> Str(project), "domain" -> byName)
      )
    )
    val r = send(
      http,
      "POST",
      access.url.stripSuffix("/") + "/v3/auth/tokens",
      Some(obj("auth" -> auth)),
      ""
    )
    if r.status != 201 then
      fail(s"token request for $who failed: HTTP ${r.status}${r.reason}")
    val token = r.subjectToken.getOrElse(
      fail(s"token request for $who: no token in the answer")
    )
    val endpoint = publicEndpoint(r.body, "compute").getOrElse(
      fail("no compute service in the catalog")
    )
    new Nova(
      http,
      if endpoint.endsWith("/v2.1") then endpoint else endpoint + "/v2.1",
      token
    )

  private def intOf(j: Option[Json]): Option[Long] = j match
    case Some(Num(digits)) => digits.toLongOption
    case _                 => None

  private def flavorMatches(
      f: Json,
      name: String,
      ram: Int,
      vcpus: Int,
      disk: Int
  ): Boolean =
    f.field("name").flatMap(_.text).contains(name) &&
      intOf(f.field("ram")).contains(ram.toLong) &&
      intOf(f.field("vcpus")).contains(vcpus.toLong) &&
      intOf(f.field("disk")).contains(disk.toLong)

  private def ensureFlavor(
      access: KeystoneAccess,
      e: EnsureOpenstackFlavor
  ): Unit =
    val nova = login(access, "", "", "admin")
    val current = nova.flavor(e.id)
    if !current.exists(flavorMatches(_, e.name, e.ram, e.vcpus, e.disk)) then
      // A flavor cannot be changed. Servers keep their own copy, so replacing
      // it is safe.
      if current.isDefined then nova.deleteFlavor(e.id)
      val r = nova.call(
        "POST",
        "/flavors",
        Some(
          obj(
            "flavor" -> obj(
              "id" -> Str(e.id),
              "name" -> Str(e.name),
              "ram" -> Num(e.ram.toString),
              "vcpus" -> Num(e.vcpus.toString),
              "disk" -> Num(e.disk.toString),
              "os-flavor-access:is_public" -> Bool(true)
            )
          )
        )
      )
      if r.status != 200 && r.status != 201 then
        fail(
          s"creating flavor ${e.id} failed: HTTP ${r.status}${novaReason(r)}"
        )

  private def removeFlavor(access: KeystoneAccess, id: String): Unit =
    val nova = login(access, "", "", "admin")
    if nova.flavor(id).isDefined then nova.deleteFlavor(id)

  private def ensureKeypair(
      access: KeystoneAccess,
      e: EnsureOpenstackKeypair
  ): Unit =
    val nova = login(access, e.user, e.password, e.project)
    if !nova.keypairExists(e.name) then
      // No public key is given, so Nova makes a pair and keeps the public half.
      val r = nova.call(
        "POST",
        "/os-keypairs",
        Some(obj("keypair" -> strings("name" -> e.name)))
      )
      if r.status != 200 && r.status != 201 then
        fail(
          s"creating key pair ${e.name} failed: HTTP ${r.status}${novaReason(r)}"
        )
      if e.privateKeyFile.nonEmpty then
        val priv = r.body
          .field("keypair")
          .flatMap(_.field("private_key"))
          .flatMap(_.text)
          .filter(_.nonEmpty)
          .getOrElse(
            fail(s"key pair ${e.name} was made but Nova gave no private key")
          )
        writePrivate(e.privateKeyFile, priv)

  /** Writes the private half, readable by root only. */
  private def writePrivate(file: String, text: String): Unit =
    try
      val path = Paths.get(file)
      Option(path.getParent).foreach(p => Files.createDirectories(p))
      val only = PosixFilePermissions.fromString("rw-------")
      if Files.exists(path) then Files.setPosixFilePermissions(path, only)
      else Files.createFile(path, PosixFilePermissions.asFileAttribute(only))
      Files.writeString(path, text)
    catch
      case e: java.io.IOException =>
        fail(
          s"cannot write $file: ${Option(e.getMessage).getOrElse(e.toString)}"
        )

  private def removeKeypair(
      access: KeystoneAccess,
      r: RemoveOpenstackKeypair
  ): Unit =
    val nova = login(access, r.user, r.password, r.project)
    if nova.keypairExists(r.name) then
      val a = nova.call("DELETE", s"/os-keypairs/${TypedKeystone.esc(r.name)}")
      if !TypedKeystone.okStatus(a.status) && a.status != 202 &&
        a.status != 404
      then
        fail(
          s"deleting key pair ${r.name} failed: HTTP ${a.status}${novaReason(a)}"
        )

  /** Whether the flavor exists and is as wanted. A cloud that cannot be
    * reached, or that refuses the login, is "no" to both, with the reason: it
    * is how a cloud still to be built looks.
    */
  def observeFlavor(
      target: String,
      args: scala.collection.Map[String, String]
  ): Map[String, String] =
    val numbers =
      List("ram", "vcpus", "disk").map(k => args.get(k).flatMap(_.toIntOption))
    val (ram, vcpus, disk) = numbers match
      case List(Some(r), Some(v), Some(d)) => (r, v, d)
      case _ => fail("ram, vcpus and disk must be numbers")
    val access = TypedKeystone.accessFrom(target, args)
    TypedKeystone.validateAccess(Some(access))
    val id = args.getOrElse("id", "")
    val name = args.getOrElse("name", "")
    validateFlavor(id, name, ram, vcpus, disk)
    var state = Map("exists" -> "no", "matches" -> "no")
    try
      TypedKeystone.scrub(List(access.adminPassword)) {
        login(access, "", "", "admin").flavor(id).foreach { f =>
          state = Map(
            "exists" -> "yes",
            "matches" -> (if flavorMatches(f, name, ram, vcpus, disk) then "yes"
                          else "no")
          )
        }
      }
      state
    catch
      case f: ApplyFailure =>
        Map("exists" -> "no", "matches" -> "no", "why" -> f.getMessage)

  /** Whether the key pair exists for its owner. */
  def observeKeypair(
      target: String,
      args: scala.collection.Map[String, String]
  ): Map[String, String] =
    val access = TypedKeystone.accessFrom(target, args)
    val name = args.getOrElse("name", "")
    val user = args.getOrElse("user", "")
    val password = args.getOrElse("password", "")
    val project = args.getOrElse("project", "")
    validateOwner(Some(access), name, user, password, project)
    try
      var there = false
      TypedKeystone.scrub(List(access.adminPassword, password)) {
        there = login(access, user, password, project).keypairExists(name)
      }
      Map("exists" -> (if there then "yes" else "no"))
    catch case f: ApplyFailure => Map("exists" -> "no", "why" -> f.getMessage)
