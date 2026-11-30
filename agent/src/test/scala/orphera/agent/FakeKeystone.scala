// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import java.net.{InetSocketAddress, URLDecoder}
import java.nio.charset.StandardCharsets.UTF_8

import scala.collection.mutable

import com.sun.net.httpserver.{HttpExchange, HttpServer}

import MiniJson.*

/** Enough of Keystone's v3 API to register a service: tokens, and users,
  * projects, roles, domains, services and endpoints, with the filters the agent
  * uses. It records every change in `writes`. Checks only; the same as the Go
  * agent's fake (`applykeystone_test.go`).
  */
final class FakeKeystone(adminPassword: String):
  type Store = mutable.LinkedHashMap[String, mutable.Map[String, String]]

  private def store(entries: (String, Map[String, String])*): Store =
    val s = new Store
    entries.foreach((id, m) => s(id) = mutable.Map.from(m))
    s

  val users: Store = store(
    "u-admin" -> Map(
      "name" -> "admin",
      "domain_id" -> "default",
      "password" -> adminPassword
    )
  )
  val projects: Store =
    store("p-admin" -> Map("name" -> "admin", "domain_id" -> "default"))
  val roles: Store = store("r-admin" -> Map("name" -> "admin"))
  val domains: Store =
    store("default" -> Map("name" -> "Default", "enabled" -> "true"))
  val services: Store = store()
  val endpoints: Store = store()

  /** "project/<id>/<user>/<role>" and "domain/<id>/<user>/<role>". */
  val grants: mutable.Set[String] =
    mutable.Set("project/p-admin/u-admin/r-admin")
  val writes: mutable.ListBuffer[String] = mutable.ListBuffer.empty
  private val tokens = mutable.Set.empty[String]
  private var next = 0

  private val server =
    HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
  server.createContext("/", (x: HttpExchange) => handle(x))
  server.start()

  def url: String = s"http://127.0.0.1:${server.getAddress.getPort}"

  def stop(): Unit = server.stop(0)

  def written(prefix: String): Int = writes.count(_.startsWith(prefix))

  def idOf(s: Store, key: String, value: String): Option[String] =
    s.collectFirst { case (id, m) if m.get(key).contains(value) => id }

  private def send(
      x: HttpExchange,
      status: Int,
      body: Json = Obj(Map.empty),
      headers: Map[String, String] = Map.empty
  ): Unit =
    headers.foreach((k, v) => x.getResponseHeaders.add(k, v))
    if status == 204 || x.getRequestMethod == "HEAD" then
      x.sendResponseHeaders(status, -1)
    else
      val bytes = render(body).getBytes(UTF_8)
      x.getResponseHeaders.add("Content-Type", "application/json")
      x.sendResponseHeaders(status, bytes.length.toLong)
      x.getResponseBody.write(bytes)
    x.close()

  private def shown(id: String, m: collection.Map[String, String]): Json =
    Obj(
      m.toMap.collect {
        case (k, v) if k != "password" => k -> (Str(v): Json)
      } +
        ("id" -> (Str(id): Json))
    )

  private def query(x: HttpExchange): Map[String, String] =
    Option(x.getRequestURI.getRawQuery)
      .getOrElse("")
      .split("&")
      .toList
      .filter(_.nonEmpty)
      .map(_.split("=", 2).toList)
      .map {
        case List(k, v) =>
          URLDecoder.decode(k, UTF_8) -> URLDecoder.decode(v, UTF_8)
        case other => URLDecoder.decode(other.mkString, UTF_8) -> ""
      }
      .toMap

  private def handle(x: HttpExchange): Unit = synchronized {
    val method = x.getRequestMethod
    val path = x.getRequestURI.getPath.stripPrefix("/v3")
    val body =
      parse(new String(x.getRequestBody.readAllBytes(), UTF_8))
        .getOrElse(Obj(Map.empty))
    val parts = path.stripPrefix("/").split("/").toList
    val token =
      Option(x.getRequestHeaders.getFirst("X-Auth-Token")).getOrElse("")
    if path == "/auth/tokens" && method == "POST" then login(x, body)
    else if !tokens.contains(token) then send(x, 401)
    else
      (method, parts) match
        case ("GET", List(c))  => get(x, c, query(x))
        case ("POST", List(c)) =>
          writes += s"POST $path"
          post(x, c, body)
        case ("PATCH", List(c, id)) =>
          writes += s"PATCH $path"
          patch(x, c, id, body)
        case ("PUT", List(c, p, "users", u, "roles", r)) =>
          writes += s"PUT $path"
          grants += s"${c.stripSuffix("s")}/$p/$u/$r"
          send(x, 204)
        case ("HEAD", List(c, p, "users", u, "roles", r)) =>
          val found = grants.contains(s"${c.stripSuffix("s")}/$p/$u/$r")
          send(x, if found then 204 else 404)
        case ("DELETE", List(c, id)) =>
          writes += s"DELETE $path"
          remove(x, c, id)
        case _ => send(x, 404)
  }

  private def login(x: HttpExchange, body: Json): Unit =
    val user = body
      .field("auth")
      .flatMap(_.field("identity"))
      .flatMap(_.field("password"))
      .flatMap(_.field("user"))
    def text(j: Option[Json], key: String): String =
      j.flatMap(_.field(key)).flatMap(_.text).getOrElse("")
    val domainName = text(user.flatMap(_.field("domain")), "name")
    val domainId = idOf(domains, "name", domainName)
    val found = users.collectFirst {
      case (id, u)
          if u("name") == text(user, "name") &&
            domainId.contains(u("domain_id")) &&
            u("password") == text(user, "password") =>
        id
    }
    val scope =
      body.field("auth").flatMap(_.field("scope")).flatMap(_.field("project"))
    def scoped(userId: String): Boolean = scope.forall { sc =>
      val name = sc.field("name").flatMap(_.text).getOrElse("")
      projects.exists((pid, p) =>
        p("name") == name && grants.exists(
          _.startsWith(s"project/$pid/$userId/")
        )
      )
    }
    found match
      case Some(id) if scoped(id) =>
        tokens += s"tok-$id"
        send(
          x,
          201,
          obj("token" -> obj()),
          Map("X-Subject-Token" -> s"tok-$id")
        )
      case _ =>
        send(
          x,
          401,
          obj(
            "error" -> strings(
              "message" -> "The request you have made requires authentication."
            )
          )
        )

  private def storeOf(collection: String): Option[Store] = collection match
    case "users"     => Some(users)
    case "projects"  => Some(projects)
    case "roles"     => Some(roles)
    case "domains"   => Some(domains)
    case "services"  => Some(services)
    case "endpoints" => Some(endpoints)
    case _           => None

  private def get(
      x: HttpExchange,
      collection: String,
      q: Map[String, String]
  ): Unit =
    val items = storeOf(collection).toList
      .flatMap(_.toList)
      .filter((_, m) => q.forall((k, v) => m.get(k).contains(v)))
    send(
      x,
      200,
      obj(collection -> Arr(items.map((id, m) => shown(id, m))))
    )

  private def post(x: HttpExchange, collection: String, body: Json): Unit =
    val single = collection.stripSuffix("s")
    val item = body.field(single).getOrElse(Nul)
    val keys = List(
      "name",
      "domain_id",
      "password",
      "description",
      "type",
      "service_id",
      "interface",
      "url",
      "region_id"
    )
    storeOf(collection) match
      case None     => send(x, 404)
      case Some(st) =>
        next += 1
        val id = s"$single-$next"
        val m = mutable.Map.from(
          keys.flatMap(k => item.field(k).flatMap(_.text).map(k -> _))
        )
        if collection == "domains" then m("enabled") = "true"
        st(id) = m
        send(x, 201, obj(single -> shown(id, m)))

  private def patch(
      x: HttpExchange,
      collection: String,
      id: String,
      body: Json
  ): Unit =
    storeOf(collection).flatMap(_.get(id)) match
      case None    => send(x, 404)
      case Some(m) =>
        collection match
          case "users" =>
            body
              .field("user")
              .flatMap(_.field("password"))
              .flatMap(_.text)
              .foreach(p => m("password") = p)
          case "endpoints" =>
            body
              .field("endpoint")
              .flatMap(_.field("url"))
              .flatMap(_.text)
              .foreach(u => m("url") = u)
          case "domains" =>
            body.field("domain").flatMap(_.field("enabled")) match
              case Some(Bool(b)) => m("enabled") = b.toString
              case _             => ()
          case _ => ()
        send(x, 200)

  private def remove(x: HttpExchange, collection: String, id: String): Unit =
    storeOf(collection) match
      case Some(st) if st.contains(id) =>
        if collection == "domains" && st(id)("enabled") != "false" then
          send(
            x,
            403,
            obj(
              "error" -> strings(
                "message" -> "Cannot delete a domain that is enabled"
              )
            )
          )
        else
          st.remove(id)
          if collection == "services" then
            endpoints.filterInPlace((_, e) => e("service_id") != id)
          send(x, 204)
      case _ => send(x, 404)
