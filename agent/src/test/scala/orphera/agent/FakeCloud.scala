// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets.UTF_8

import scala.collection.mutable

import com.sun.net.httpserver.{HttpExchange, HttpServer}

import MiniJson.*

/** Keystone's token call (with a catalogue that names Nova) and the parts of
  * Nova's API the agent uses: flavors and key pairs. A token is for one user;
  * key pairs belong to the user of the token. It records every change in
  * `writes`. Checks only; the same as the Go agent's fake
  * (`applyopenstack_test.go`).
  */
final class FakeCloud(adminPassword: String):
  val users: mutable.Map[String, String] =
    mutable.Map("admin" -> adminPassword)

  /** The project each user may scope to. */
  val scoped: mutable.Map[String, String] = mutable.Map("admin" -> "admin")
  val flavors: mutable.LinkedHashMap[String, Map[String, Json]] =
    mutable.LinkedHashMap.empty

  /** user -> pair names. */
  val keypairs: mutable.Map[String, mutable.Set[String]] = mutable.Map.empty
  val writes: mutable.ListBuffer[String] = mutable.ListBuffer.empty
  private val tokens = mutable.Map.empty[String, String]

  private val server =
    HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
  server.createContext("/", (x: HttpExchange) => handle(x))
  server.start()

  def url: String = s"http://127.0.0.1:${server.getAddress.getPort}"

  def stop(): Unit = server.stop(0)

  def written(prefix: String): Int = writes.count(_.startsWith(prefix))

  private def send(
      x: HttpExchange,
      status: Int,
      body: Option[Json] = None,
      headers: Map[String, String] = Map.empty
  ): Unit =
    headers.foreach((k, v) => x.getResponseHeaders.add(k, v))
    body match
      case Some(b) =>
        val bytes = render(b).getBytes(UTF_8)
        x.getResponseHeaders.add("Content-Type", "application/json")
        x.sendResponseHeaders(status, bytes.length.toLong)
        x.getResponseBody.write(bytes)
      case None => x.sendResponseHeaders(status, -1)
    x.close()

  private def message(kind: String, text: String): Json =
    obj(kind -> strings("message" -> text))

  private def login(x: HttpExchange, body: Json): Unit =
    val auth = body.field("auth")
    val user = auth
      .flatMap(_.field("identity"))
      .flatMap(_.field("password"))
      .flatMap(_.field("user"))
    def text(j: Option[Json], key: String): String =
      j.flatMap(_.field(key)).flatMap(_.text).getOrElse("")
    val project =
      text(auth.flatMap(_.field("scope")).flatMap(_.field("project")), "name")
    val name = text(user, "name")
    if users.get(name).contains(text(user, "password")) &&
      scoped.get(name).contains(project)
    then
      val tok = s"tok-$name"
      tokens(tok) = name
      send(
        x,
        201,
        Some(
          obj(
            "token" -> obj(
              "catalog" -> Arr(
                List(
                  obj(
                    "type" -> Str("image"),
                    "endpoints" -> Arr(
                      List(
                        strings(
                          "interface" -> "public",
                          "url" -> s"$url/glance"
                        )
                      )
                    )
                  ),
                  obj(
                    "type" -> Str("compute"),
                    "endpoints" -> Arr(
                      List(
                        strings(
                          "interface" -> "internal",
                          "url" -> s"$url/wrong"
                        ),
                        strings("interface" -> "public", "url" -> s"$url/nova/")
                      )
                    )
                  )
                )
              )
            )
          )
        ),
        Map("X-Subject-Token" -> tok)
      )
    else
      send(
        x,
        401,
        Some(
          message("error", "The request you have made requires authentication.")
        )
      )

  private def handle(x: HttpExchange): Unit = synchronized {
    val method = x.getRequestMethod
    val path = x.getRequestURI.getPath
    val body = parse(new String(x.getRequestBody.readAllBytes(), UTF_8))
      .getOrElse(Obj(Map.empty))
    if path == "/v3/auth/tokens" && method == "POST" then login(x, body)
    else
      val token = Option(x.getRequestHeaders.getFirst("X-Auth-Token"))
      tokens.get(token.getOrElse("")) match
        case None       => send(x, 401)
        case Some(user) =>
          if !path.startsWith("/nova/v2.1") then send(x, 404)
          else
            val parts =
              path.stripPrefix("/nova/v2.1").stripPrefix("/").split("/").toList
            (method, parts) match
              case ("GET", List("flavors", id)) =>
                flavors.get(id) match
                  case Some(f) => send(x, 200, Some(obj("flavor" -> Obj(f))))
                  case None    =>
                    send(
                      x,
                      404,
                      Some(
                        message("itemNotFound", "Flavor could not be found.")
                      )
                    )
              case ("POST", List("flavors")) =>
                writes += "POST /flavors"
                val f = body.field("flavor")
                val id = f.flatMap(_.field("id")).flatMap(_.text).getOrElse("")
                if flavors.contains(id) then
                  send(
                    x,
                    409,
                    Some(message("conflictingRequest", s"Flavor $id exists."))
                  )
                else if !f
                    .flatMap(_.field("os-flavor-access:is_public"))
                    .contains(Bool(true))
                then send(x, 400, Some(message("badRequest", "not public")))
                else
                  val keep = List("id", "name", "ram", "vcpus", "disk")
                  val doc =
                    keep.flatMap(k => f.flatMap(_.field(k)).map(k -> _)).toMap
                  flavors(id) = doc
                  send(x, 200, Some(obj("flavor" -> Obj(doc))))
              case ("DELETE", List("flavors", id)) =>
                writes += s"DELETE /flavors/$id"
                if flavors.remove(id).isDefined then send(x, 202)
                else send(x, 404)
              case ("GET", List("os-keypairs", name)) =>
                if keypairs.get(user).exists(_.contains(name)) then
                  send(x, 200, Some(obj("keypair" -> strings("name" -> name))))
                else send(x, 404)
              case ("POST", List("os-keypairs")) =>
                writes += s"POST /os-keypairs $user"
                val name = body
                  .field("keypair")
                  .flatMap(_.field("name"))
                  .flatMap(_.text)
                  .getOrElse("")
                keypairs.getOrElseUpdate(user, mutable.Set.empty) += name
                send(
                  x,
                  200,
                  Some(
                    obj(
                      "keypair" -> strings(
                        "name" -> name,
                        "public_key" -> "ssh-rsa PUBLIC",
                        "private_key" -> s"-----PRIVATE $name-----\n"
                      )
                    )
                  )
                )
              case ("DELETE", List("os-keypairs", name)) =>
                writes += s"DELETE /os-keypairs/$name $user"
                keypairs.get(user).foreach(_ -= name)
                send(x, 202)
              case _ => send(x, 404)
  }
