// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import java.io.ByteArrayInputStream
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse.BodyHandlers
import java.net.http.{HttpClient, HttpRequest}
import java.net.{ProxySelector, URI, URLEncoder}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.{SSLContext, TrustManagerFactory}

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

import orphera.common.*

import Fixed.*
import MiniJson.*

/** ApplyKeystone: registers what a service needs in Keystone, or removes it, by
  * calling Keystone's HTTPS API itself as the admin user, with the CA file the
  * request names: no script and no helper on the node. It is its own policy
  * operation, `apply-keystone`, since the admin password in the request is the
  * cloud's. The same as the Go agent (`applykeystone.go`); keep the two the
  * same. The two reads (`keystone_entries`, `keystone_exists`) are ObserveNode
  * kinds.
  */
object TypedKeystone:

  /** A name of a user, project, role, domain, service or service type: letters,
    * digits, underscores, hyphens and dots, as the orchestrator checks it.
    */
  private val Word = "^[A-Za-z0-9_.-]+$".r

  /** Bounds each request, as the script did. */
  @volatile private[agent] var requestTimeout: FiniteDuration = 60.seconds

  private val Interfaces = List("public", "internal", "admin")
  private val ServiceRole = "service"

  def describe(a: KeystoneAction): String = a.action match
    case KeystoneAction.Action.Ensure(x) =>
      s"ensure keystone entries of ${x.name}"
    case KeystoneAction.Action.Remove(x) =>
      s"remove keystone entries of ${x.name}"
    case _ => "unknown action"

  def apply(actions: List[KeystoneAction]): ApplyReply =
    sequence(actions)(describe)(applyOne)

  private[agent] def needNames(what: String, names: Seq[String]): Unit =
    names.foreach(n =>
      if !Word.matches(n) then fail(s"not a valid $what: '$n'")
    )

  /** An http or https URL with a host and no white space or control characters.
    * The path may be a template (`%(tenant_id)s`).
    */
  private[agent] def needUrl(what: String, u: String): Unit =
    val schemeEnd = u.indexOf("://")
    val ok = (u.startsWith("http://") || u.startsWith("https://")) &&
      !u.exists(c => c <= ' ' || c == '\u007f') && schemeEnd >= 0 && {
        val rest = u.substring(schemeEnd + 3)
        rest.nonEmpty && !rest.startsWith("/")
      }
    if !ok then fail(s"not a $what URL: '$u'")

  private[agent] def needPassword(what: String, p: String): Unit =
    if p.isEmpty || p.contains('\u0000') then fail(s"not a valid $what")

  private[agent] def validateAccess(k: Option[KeystoneAccess]): KeystoneAccess =
    val access = k.getOrElse(fail("no Keystone to talk to"))
    needUrl("Keystone", access.url)
    if access.ca.nonEmpty && (!access.ca.startsWith("/") || access.ca
        .contains('\u0000'))
    then fail(s"not an absolute path: '${access.ca}'")
    needPassword("admin password", access.adminPassword)
    access

  private[agent] def validateEnsure(e: EnsureKeystoneEntries): KeystoneAccess =
    val access = validateAccess(e.keystone)
    needNames("user name", List(e.name))
    needNames("project", List(e.project))
    needPassword("password", e.password)
    needNames("role", e.roles)
    e.services.foreach { sv =>
      needNames("service name", List(sv.name))
      needNames("service type", List(sv.serviceType))
      needUrl("endpoint", sv.url)
      if sv.adminUrl.nonEmpty then needUrl("endpoint", sv.adminUrl)
    }
    e.domain.foreach { d =>
      needNames("domain name", List(d.name))
      needNames("domain admin", List(d.admin))
      needPassword("domain admin password", d.password)
      if d.description.contains('\u0000') then
        fail("not a valid domain description")
    }
    access

  private[agent] def validateRemove(
      r: RemoveKeystoneEntries
  ): KeystoneAccess =
    val access = validateAccess(r.keystone)
    needNames("user name", List(r.name))
    needNames("service type", r.serviceTypes)
    if r.domain.nonEmpty then needNames("domain name", List(r.domain))
    access

  /** Hides the passwords in an error message. */
  private[agent] def scrub(secrets: List[String])(body: => Unit): Unit =
    try body
    catch
      case f: ApplyFailure =>
        fail(secrets.filter(_.nonEmpty).foldLeft(f.getMessage) { (m, s) =>
          m.replace(s, "***")
        })

  private def applyOne(a: KeystoneAction): Unit = a.action match
    case KeystoneAction.Action.Ensure(e) =>
      val access = validateEnsure(e)
      val secrets =
        List(access.adminPassword, e.password) ++ e.domain.map(_.password)
      scrub(secrets) {
        new Client(access).ensure(e)
      }
    case KeystoneAction.Action.Remove(r) =>
      val access = validateRemove(r)
      scrub(List(access.adminPassword)) {
        new Client(access).remove(r)
      }
    case _ => fail("an action this agent does not know")

  private[agent] def esc(s: String): String =
    URLEncoder.encode(s, StandardCharsets.UTF_8)

  private[agent] def sslContext(ca: String): SSLContext =
    val bytes =
      try Files.readAllBytes(Paths.get(ca))
      catch
        case e: java.io.IOException =>
          fail(s"cannot read the CA file: ${e.getMessage}")
    val certs =
      try
        CertificateFactory
          .getInstance("X.509")
          .generateCertificates(new ByteArrayInputStream(bytes))
          .asScala
          .toList
      catch case _: java.security.GeneralSecurityException => Nil
    if certs.isEmpty then fail(s"no certificate in the CA file $ca")
    val store = KeyStore.getInstance(KeyStore.getDefaultType)
    store.load(null, null)
    certs.zipWithIndex.foreach((c, i) => store.setCertificateEntry(s"ca$i", c))
    val trust =
      TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
    trust.init(store)
    val ctx = SSLContext.getInstance("TLS")
    ctx.init(null, trust.getTrustManagers, null)
    ctx

  private[agent] final case class Answer(
      status: Int,
      body: Json,
      subjectToken: Option[String]
  ):
    /** The message of a Keystone error document, as a suffix. */
    def reason: String =
      body
        .field("error")
        .flatMap(_.field("message"))
        .flatMap(_.text)
        .filter(_.nonEmpty)
        .fold("")(m => s" $m")

  private[agent] def okStatus(s: Int): Boolean = s == 200 || s == 204

  /** Keystone's v3 API. */
  private final class Client(access: KeystoneAccess):
    private val base = access.url.stripSuffix("/") + "/v3"

    private val http: HttpClient =
      val builder = HttpClient
        .newBuilder()
        .proxy(
          ProxySelector.of(null)
        ) // no proxy: the agent's environment is its own
        .connectTimeout(java.time.Duration.ofMillis(requestTimeout.toMillis))
      if access.url.startsWith("https://") && access.ca.nonEmpty then
        builder.sslContext(sslContext(access.ca))
      builder.build()

    private def call(
        method: String,
        path: String,
        body: Option[Json],
        token: String
    ): Answer =
      val publisher = body.fold(BodyPublishers.noBody())(b =>
        BodyPublishers.ofString(render(b))
      )
      val builder =
        try
          HttpRequest
            .newBuilder(URI.create(base + path))
            .timeout(java.time.Duration.ofMillis(requestTimeout.toMillis))
            .header("Content-Type", "application/json")
        catch
          case e: IllegalArgumentException =>
            fail(s"$method $path: ${e.getMessage}")
      if token.nonEmpty then builder.header("X-Auth-Token", token)
      builder.method(method, publisher)
      val response =
        try http.send(builder.build(), BodyHandlers.ofString())
        catch
          case e: java.io.IOException =>
            fail(
              s"$method $path: ${Option(e.getMessage).getOrElse(e.toString)}"
            )
      Answer(
        response.statusCode(),
        MiniJson.parse(response.body()).getOrElse(Obj(Map.empty)),
        response.headers().firstValue("X-Subject-Token").toScala
      )

    private def idOf(item: Json): String =
      item.field("id").flatMap(_.text).getOrElse("")

    private def nameBody(user: String, domain: String, password: String): Json =
      obj(
        "name" -> Str(user),
        "domain" -> strings("name" -> domain),
        "password" -> Str(password)
      )

    /** A token for a user of the Default domain, scoped to a project of it. */
    def token(user: String, password: String, project: String): String =
      login(
        obj(
          "identity" -> obj(
            "methods" -> Arr(List(Str("password"))),
            "password" -> obj("user" -> nameBody(user, "Default", password))
          ),
          "scope" -> obj(
            "project" -> obj(
              "name" -> Str(project),
              "domain" -> strings("name" -> "Default")
            )
          )
        ),
        user
      )

    private def login(auth: Json, who: String): String =
      val r = call("POST", "/auth/tokens", Some(obj("auth" -> auth)), "")
      if r.status != 201 then
        fail(s"token request for $who failed: HTTP ${r.status}${r.reason}")
      r.subjectToken.getOrElse(
        fail(s"token request for $who: no token in the answer")
      )

    private def list(token: String, path: String, key: String): List[Json] =
      val r = call("GET", path, None, token)
      if r.status != 200 then fail(s"GET $path: HTTP ${r.status}${r.reason}")
      r.body.field(key).map(_.items).getOrElse(Nil)

    /** The first item of a list, or None when it is empty. */
    private def find(token: String, path: String, key: String): Option[Json] =
      list(token, path, key).headOption

    private def create(
        token: String,
        collection: String,
        body: Json,
        key: String,
        what: String
    ): Json =
      val r = call("POST", s"/$collection", Some(body), token)
      if r.status != 201 then
        fail(s"creating $what failed: HTTP ${r.status}${r.reason}")
      val item = r.body.field(key).getOrElse(Nul)
      if idOf(item).isEmpty then fail(s"creating $what: no id in the answer")
      item

    private def ensureOne(
        token: String,
        collection: String,
        path: String,
        listKey: String,
        body: Json,
        key: String,
        what: String
    ): Json =
      find(token, path, listKey).getOrElse(
        create(token, collection, body, key, what)
      )

    private def ensureUser(
        token: String,
        name: String,
        domainId: String,
        password: String
    ): Json =
      find(
        token,
        s"/users?name=${esc(name)}&domain_id=${esc(domainId)}",
        "users"
      ) match
        case None =>
          create(
            token,
            "users",
            obj(
              "user" -> strings(
                "name" -> name,
                "domain_id" -> domainId,
                "password" -> password
              )
            ),
            "user",
            s"user $name"
          )
        case Some(user) =>
          val r = call(
            "PATCH",
            s"/users/${idOf(user)}",
            Some(obj("user" -> strings("password" -> password))),
            token
          )
          if !okStatus(r.status) then
            fail(
              s"setting the password of $name failed: HTTP ${r.status}${r.reason}"
            )
          user

    private def grant(token: String, path: String, what: String): Unit =
      val r = call("PUT", path, None, token)
      if !okStatus(r.status) then
        fail(s"granting $what failed: HTTP ${r.status}${r.reason}")

    private def urlFor(sv: KeystoneServiceSpec, iface: String): String =
      if iface == "admin" && sv.adminUrl.nonEmpty then sv.adminUrl else sv.url

    def ensure(e: EnsureKeystoneEntries): Unit =
      val tok = token("admin", access.adminPassword, "admin")
      val project = ensureOne(
        tok,
        "projects",
        s"/projects?name=${esc(e.project)}",
        "projects",
        obj(
          "project" -> strings("name" -> e.project, "domain_id" -> "default")
        ),
        "project",
        s"project ${e.project}"
      )
      val user = ensureUser(tok, e.name, "default", e.password)
      val roleId = find(tok, "/roles?name=admin", "roles")
        .map(idOf)
        .getOrElse(fail("role admin not found"))
      grant(
        tok,
        s"/projects/${idOf(project)}/users/${idOf(user)}/roles/$roleId",
        s"admin to ${e.name}"
      )
      // The role service, as every OpenStack deployment gives its service
      // users: a service that passes a token of its own along with the
      // user's (Nova to Cinder, to delete an attachment that belongs to a
      // server) is accepted by the other service only when that token's user
      // holds it.
      val serviceRole = ensureOne(
        tok,
        "roles",
        s"/roles?name=$ServiceRole",
        "roles",
        obj("role" -> strings("name" -> ServiceRole)),
        "role",
        s"role $ServiceRole"
      )
      grant(
        tok,
        s"/projects/${idOf(project)}/users/${idOf(user)}/roles/${idOf(serviceRole)}",
        s"$ServiceRole to ${e.name}"
      )
      e.roles.foreach { role =>
        ensureOne(
          tok,
          "roles",
          s"/roles?name=${esc(role)}",
          "roles",
          obj("role" -> strings("name" -> role)),
          "role",
          s"role $role"
        )
      }
      e.domain.foreach { d =>
        val domain = ensureOne(
          tok,
          "domains",
          s"/domains?name=${esc(d.name)}",
          "domains",
          obj(
            "domain" -> strings(
              "name" -> d.name,
              "description" -> d.description
            )
          ),
          "domain",
          s"domain ${d.name}"
        )
        val dadmin = ensureUser(tok, d.admin, idOf(domain), d.password)
        grant(
          tok,
          s"/domains/${idOf(domain)}/users/${idOf(dadmin)}/roles/$roleId",
          s"admin on domain ${d.name} to ${d.admin}"
        )
      }
      e.services.foreach { sv =>
        val service = ensureOne(
          tok,
          "services",
          s"/services?type=${esc(sv.serviceType)}",
          "services",
          obj(
            "service" -> strings("name" -> sv.name, "type" -> sv.serviceType)
          ),
          "service",
          s"service ${sv.serviceType}"
        )
        Interfaces.foreach { iface =>
          val want = urlFor(sv, iface)
          find(
            tok,
            s"/endpoints?service_id=${esc(idOf(service))}&interface=$iface",
            "endpoints"
          ) match
            case None =>
              create(
                tok,
                "endpoints",
                obj(
                  "endpoint" -> strings(
                    "interface" -> iface,
                    "url" -> want,
                    "service_id" -> idOf(service),
                    "region_id" -> "RegionOne"
                  )
                ),
                "endpoint",
                s"$iface endpoint of ${sv.serviceType}"
              )
            case Some(ep) =>
              if ep.field("url").flatMap(_.text).getOrElse("") != want then
                val r = call(
                  "PATCH",
                  s"/endpoints/${idOf(ep)}",
                  Some(obj("endpoint" -> strings("url" -> want))),
                  tok
                )
                if !okStatus(r.status) then
                  fail(
                    s"changing the $iface endpoint of ${sv.serviceType} failed: HTTP ${r.status}${r.reason}"
                  )
        }
      }

    /** Fails unless the service's user holds the role service in its project.
      */
    private def checkServiceRole(tok: String, e: EnsureKeystoneEntries): Unit =
      val project = find(tok, s"/projects?name=${esc(e.project)}", "projects")
      val user = find(
        tok,
        s"/users?name=${esc(e.name)}&domain_id=default",
        "users"
      )
      val role = find(tok, s"/roles?name=$ServiceRole", "roles")
      (project, user, role) match
        case (Some(p), Some(u), Some(r)) =>
          val answer = call(
            "HEAD",
            s"/projects/${idOf(p)}/users/${idOf(u)}/roles/${idOf(r)}",
            None,
            tok
          )
          if answer.status != 204 then
            fail(
              s"${e.name} does not hold the role $ServiceRole in project ${e.project}: HTTP ${answer.status}"
            )
        case _ =>
          fail(s"role $ServiceRole is not given to ${e.name}")

    /** Fails unless everything `ensure` makes is in place. Changes nothing. */
    def check(e: EnsureKeystoneEntries): Unit =
      token(e.name, e.password, e.project)
      val tok = token("admin", access.adminPassword, "admin")
      checkServiceRole(tok, e)
      e.roles.foreach { role =>
        if find(tok, s"/roles?name=${esc(role)}", "roles").isEmpty then
          fail(s"role $role missing")
      }
      e.domain.foreach { d =>
        val domain = find(tok, s"/domains?name=${esc(d.name)}", "domains")
          .getOrElse(fail(s"no domain ${d.name}"))
        val dadmin = find(
          tok,
          s"/users?name=${esc(d.admin)}&domain_id=${esc(idOf(domain))}",
          "users"
        ).getOrElse(fail(s"no user ${d.admin}"))
        login(
          obj(
            "identity" -> obj(
              "methods" -> Arr(List(Str("password"))),
              "password" -> obj(
                "user" -> nameBody(d.admin, d.name, d.password)
              )
            )
          ),
          d.admin
        )
        val adminRole = find(tok, "/roles?name=admin", "roles")
          .getOrElse(fail("role admin not found"))
        val r = call(
          "HEAD",
          s"/domains/${idOf(domain)}/users/${idOf(dadmin)}/roles/${idOf(adminRole)}",
          None,
          tok
        )
        if r.status != 204 then
          fail(
            s"${d.admin} does not hold admin on domain ${d.name}: HTTP ${r.status}"
          )
      }
      e.services.foreach { sv =>
        val service =
          find(tok, s"/services?type=${esc(sv.serviceType)}", "services")
            .getOrElse(fail(s"no service of type ${sv.serviceType}"))
        Interfaces.foreach { iface =>
          val ok = find(
            tok,
            s"/endpoints?service_id=${esc(idOf(service))}&interface=$iface",
            "endpoints"
          ).exists(ep =>
            ep.field("url").flatMap(_.text).contains(urlFor(sv, iface))
          )
          if !ok then
            fail(s"endpoint $iface of ${sv.serviceType} missing or wrong")
        }
      }

    /** Whether anything of the registration is still there: the user, the
      * domain, or a service of one of the types.
      */
    def exists(r: RemoveKeystoneEntries): Boolean =
      val tok = token("admin", access.adminPassword, "admin")
      find(tok, s"/users?name=${esc(r.name)}", "users").isDefined ||
      (r.domain.nonEmpty &&
        find(tok, s"/domains?name=${esc(r.domain)}", "domains").isDefined) ||
      r.serviceTypes.exists(t =>
        find(tok, s"/services?type=${esc(t)}", "services").isDefined
      )

    private def delete(token: String, path: String, what: String): Unit =
      val r = call("DELETE", path, None, token)
      if r.status != 204 && r.status != 404 then
        fail(s"removing $what failed: HTTP ${r.status}${r.reason}")

    def remove(r: RemoveKeystoneEntries): Unit =
      val tok = token("admin", access.adminPassword, "admin")
      r.serviceTypes.foreach { t =>
        find(tok, s"/services?type=${esc(t)}", "services").foreach(s =>
          delete(tok, s"/services/${idOf(s)}", s"service $t")
        )
      }
      find(tok, s"/users?name=${esc(r.name)}", "users").foreach(u =>
        delete(tok, s"/users/${idOf(u)}", s"user ${r.name}")
      )
      if r.domain.nonEmpty then
        find(tok, s"/domains?name=${esc(r.domain)}", "domains").foreach {
          domain =>
            // The service makes users and projects in its domain: remove them
            // all, disable the domain, then delete it.
            val id = idOf(domain)
            list(tok, s"/users?domain_id=${esc(id)}", "users").foreach(u =>
              delete(tok, s"/users/${idOf(u)}", s"user ${nameOf(u)}")
            )
            list(tok, s"/projects?domain_id=${esc(id)}", "projects").foreach(
              p => delete(tok, s"/projects/${idOf(p)}", s"project ${nameOf(p)}")
            )
            val off = call(
              "PATCH",
              s"/domains/$id",
              Some(obj("domain" -> obj("enabled" -> Bool(false)))),
              tok
            )
            if !okStatus(off.status) then
              fail(
                s"disabling domain ${r.domain} failed: HTTP ${off.status}${off.reason}"
              )
            delete(tok, s"/domains/$id", s"domain ${r.domain}")
        }

    private def nameOf(item: Json): String =
      item.field("name").flatMap(_.text).getOrElse("")

  private[agent] def accessFrom(
      target: String,
      args: scala.collection.Map[String, String]
  ): KeystoneAccess =
    KeystoneAccess(
      url = target,
      ca = args.getOrElse("ca", ""),
      adminPassword = args.getOrElse("admin_password", "")
    )

  private[agent] def splitList(s: String): List[String] =
    if s.isEmpty then Nil else s.split(",", -1).toList

  /** The services of a `keystone_entries` probe: one per line, the name, type,
    * URL and admin URL separated by tabs.
    */
  private def servicesFrom(text: String): List[KeystoneServiceSpec] =
    text.split("\n", -1).toList.filter(_.nonEmpty).map { line =>
      line.split("\t", -1).toList match
        case List(name, typ, url, adminUrl) =>
          KeystoneServiceSpec(
            name = name,
            serviceType = typ,
            url = url,
            adminUrl = adminUrl
          )
        case _ => fail(s"not a service line: '$line'")
    }

  /** Whether a registration is in place, as the script's `check` did. A
    * Keystone that cannot be reached, or that refuses a login, is "no", with
    * the reason: it is how a cloud still to be built looks.
    */
  def observeEntries(
      target: String,
      args: scala.collection.Map[String, String]
  ): Map[String, String] =
    val e = EnsureKeystoneEntries(
      keystone = Some(accessFrom(target, args)),
      name = args.getOrElse("name", ""),
      password = args.getOrElse("password", ""),
      project = args.getOrElse("project", ""),
      roles = splitList(args.getOrElse("roles", "")),
      services = servicesFrom(args.getOrElse("services", "")),
      domain = Some(args.getOrElse("domain", "")).filter(_.nonEmpty).map { d =>
        KeystoneDomainSpec(
          name = d,
          admin = args.getOrElse("domain_admin", ""),
          password = args.getOrElse("domain_password", "")
        )
      }
    )
    val access = validateEnsure(e)
    val secrets =
      List(access.adminPassword, e.password) ++ e.domain.map(_.password)
    try
      scrub(secrets) {
        new Client(access).check(e)
      }
      Map("registered" -> "yes")
    catch
      case f: ApplyFailure => Map("registered" -> "no", "why" -> f.getMessage)

  /** Whether anything of a registration is still there. A Keystone that cannot
    * be reached is "no", with the reason: nothing can be removed from it.
    */
  def observeExists(
      target: String,
      args: scala.collection.Map[String, String]
  ): Map[String, String] =
    val r = RemoveKeystoneEntries(
      keystone = Some(accessFrom(target, args)),
      name = args.getOrElse("name", ""),
      serviceTypes = splitList(args.getOrElse("service_types", "")),
      domain = args.getOrElse("domain", "")
    )
    val access = validateRemove(r)
    try
      var there = false
      scrub(List(access.adminPassword)) {
        there = new Client(access).exists(r)
      }
      Map("exists" -> (if there then "yes" else "no"))
    catch case f: ApplyFailure => Map("exists" -> "no", "why" -> f.getMessage)
