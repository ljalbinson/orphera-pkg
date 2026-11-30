// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets.UTF_8

import scala.collection.mutable

import com.sun.net.httpserver.{HttpExchange, HttpServer}

import MiniJson.*

/** Keystone's token call (with a catalogue that names Nova, Neutron and
  * Glance), its project lookup, and the parts of Nova's, Neutron's and Glance's
  * APIs the agent uses: flavors and key pairs, networks with their subnets and
  * ports, security groups with their rules, and images with their data. A token
  * is for one user; key pairs belong to the user of the token. It records every
  * change in `writes`. Checks only; the same as the Go agent's fake
  * (`applyopenstack_test.go`, `applyneutron_test.go`).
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

  /** Neutron: networks, subnets and ports by id (a port or subnet names its
    * network in `network_id`), groups by id with their rules.
    */
  val nets: mutable.LinkedHashMap[String, mutable.Map[String, Json]] =
    mutable.LinkedHashMap.empty
  val subnets: mutable.LinkedHashMap[String, Map[String, Json]] =
    mutable.LinkedHashMap.empty
  val ports: mutable.LinkedHashMap[String, Map[String, Json]] =
    mutable.LinkedHashMap.empty
  val groups: mutable.LinkedHashMap[String, Map[String, Json]] =
    mutable.LinkedHashMap.empty
  private val groupRules = mutable.Map.empty[String, mutable.ListBuffer[Json]]

  /** How many deletes of a network are answered as "still in use" first, and
    * whether a security group is refused as in use.
    */
  @volatile var busy: Int = 0
  @volatile var groupInUse: Boolean = false

  /** Glance: images by id, the bytes uploaded to each, how many looks at an
    * uploaded image still say "saving", whether it goes to "killed" instead,
    * and whether an upload is refused.
    */
  val images: mutable.LinkedHashMap[String, mutable.Map[String, Json]] =
    mutable.LinkedHashMap.empty
  val imageBytes: mutable.Map[String, Int] = mutable.Map.empty
  @volatile var saving: Int = 0
  @volatile var imageKilled: Boolean = false
  @volatile var uploadRefused: Boolean = false
  private var counter = 0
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
                  ),
                  obj(
                    "type" -> Str("network"),
                    "endpoints" -> Arr(
                      List(
                        strings(
                          "interface" -> "public",
                          "url" -> s"$url/neutron"
                        )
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

  private def query(x: HttpExchange): Map[String, String] =
    Option(x.getRequestURI.getRawQuery)
      .map(
        _.split("&").toList
          .flatMap { kv =>
            kv.split("=", 2) match
              case Array(k, v) =>
                Some(
                  java.net.URLDecoder.decode(k, UTF_8) ->
                    java.net.URLDecoder.decode(v, UTF_8)
                )
              case _ => None
          }
          .toMap
      )
      .getOrElse(Map.empty)

  private def projects(x: HttpExchange): Unit =
    val name = query(x).getOrElse("name", "")
    val found =
      if name == "admin" || name == "service" then
        List(strings("id" -> s"pid-$name", "name" -> name))
      else Nil
    send(x, 200, Some(obj("projects" -> Arr(found))))

  private def newId(prefix: String): String =
    counter += 1
    s"$prefix-$counter"

  private def text(j: Map[String, Json], key: String): String =
    j.get(key).flatMap(_.text).getOrElse("")

  private def groupDoc(id: String): Json =
    val base = groups.getOrElse(id, Map.empty)
    Obj(
      base + ("security_group_rules" -> Arr(
        groupRules.get(id).map(_.toList).getOrElse(Nil)
      ))
    )

  private def neutron(
      x: HttpExchange,
      method: String,
      path: String,
      body: Json
  ): Unit =
    val q = query(x)
    val parts =
      path.stripPrefix("/neutron/v2.0").stripPrefix("/").split("/").toList
    def fields(key: String): Map[String, Json] = body.field(key) match
      case Some(Obj(f)) => f
      case _            => Map.empty
    (method, parts) match
      case ("GET", List("networks")) =>
        val found = nets.values.toList
          .map(n => n.toMap)
          .filter(n =>
            text(n, "name") == q.getOrElse("name", "") &&
              text(n, "project_id") == q.getOrElse("project_id", "")
          )
        send(x, 200, Some(obj("networks" -> Arr(found.map(Obj(_))))))
      case ("POST", List("networks")) =>
        writes += "POST /networks"
        val id = newId("net")
        val doc = mutable.Map.from(fields("network")) += ("id" -> Str(id))
        if !doc.contains("provider:network_type") then
          doc("provider:network_type") = Str("vxlan")
        nets(id) = doc
        send(x, 201, Some(obj("network" -> Obj(doc.toMap))))
      case ("PUT", List("networks", id)) =>
        writes += "PUT /networks"
        nets.get(id) match
          case Some(n) =>
            n ++= fields("network")
            send(x, 200, Some(obj("network" -> Obj(n.toMap))))
          case None => send(x, 404)
      case ("DELETE", List("networks", id)) =>
        writes += "DELETE /networks"
        if !nets.contains(id) then send(x, 404)
        else
          val held = ports.values.exists(p =>
            text(p, "network_id") == id &&
              text(p, "device_owner") != "network:dhcp"
          )
          if busy > 0 || held then
            if busy > 0 then busy -= 1
            send(
              x,
              409,
              Some(
                message(
                  "NeutronError",
                  "Unable to complete operation on network: there are ports in use."
                )
              )
            )
          else
            nets.remove(id)
            send(x, 204)
      case ("GET", List("subnets")) =>
        val found = subnets.values.toList.filter(s =>
          text(s, "network_id") == q.getOrElse("network_id", "")
        )
        send(x, 200, Some(obj("subnets" -> Arr(found.map(Obj(_))))))
      case ("POST", List("subnets")) =>
        writes += "POST /subnets"
        val id = newId("sub")
        val doc = fields("subnet") + ("id" -> Str(id))
        subnets(id) = doc
        send(x, 201, Some(obj("subnet" -> Obj(doc))))
      case ("GET", List("ports")) =>
        val found = ports.values.toList.filter(p =>
          text(p, "network_id") == q.getOrElse("network_id", "")
        )
        send(x, 200, Some(obj("ports" -> Arr(found.map(Obj(_))))))
      case ("DELETE", List("ports", id)) =>
        writes += s"DELETE /ports/$id"
        ports.remove(id)
        send(x, 204)
      case ("GET", List("security-groups")) =>
        val found = groups.keys.toList
          .filter(id =>
            text(groups.getOrElse(id, Map.empty), "name") ==
              q.getOrElse("name", "") &&
              text(groups.getOrElse(id, Map.empty), "project_id") ==
              q.getOrElse("project_id", "")
          )
          .map(groupDoc)
        send(x, 200, Some(obj("security_groups" -> Arr(found))))
      case ("POST", List("security-groups")) =>
        writes += "POST /security-groups"
        val id = newId("sg")
        groups(id) = fields("security_group") + ("id" -> Str(id))
        // Neutron gives a new group its egress rules.
        groupRules(id) = mutable.ListBuffer(
          obj(
            "direction" -> Str("egress"),
            "protocol" -> Nul,
            "port_range_min" -> Nul
          )
        )
        send(x, 201, Some(obj("security_group" -> groupDoc(id))))
      case ("DELETE", List("security-groups", id)) =>
        writes += "DELETE /security-groups"
        if groupInUse then
          send(
            x,
            409,
            Some(message("NeutronError", "Security Group is still in use."))
          )
        else
          groups.remove(id)
          groupRules.remove(id)
          send(x, 204)
      case ("POST", List("security-group-rules")) =>
        val rule = fields("security_group_rule")
        val port = rule.get("port_range_min") match
          case Some(Num(d)) => d
          case _            => ""
        writes += s"POST /security-group-rules ${text(rule, "protocol")} $port"
        groupRules.get(text(rule, "security_group_id")) match
          case Some(l) =>
            l += Obj(rule)
            send(x, 201, Some(obj("security_group_rule" -> Obj(rule))))
          case None => send(x, 404)
      case _ => send(x, 404)

  private def glance(
      x: HttpExchange,
      method: String,
      path: String,
      body: Json,
      uploaded: Int
  ): Unit =
    val parts =
      path.stripPrefix("/glance/v2").stripPrefix("/").split("/").toList
    (method, parts) match
      case ("GET", List("images")) =>
        val name = query(x).getOrElse("name", "")
        val found = images.values.toList
          .filter(i => name.isEmpty || i.get("name").contains(Str(name)))
          .map(i => Obj(i.toMap))
        send(x, 200, Some(obj("images" -> Arr(found))))
      case ("POST", List("images")) =>
        writes += "POST /images"
        val id = newId("img")
        val doc = mutable.Map[String, Json](
          "id" -> Str(id),
          "status" -> Str("queued")
        )
        body match
          case Obj(f) => doc ++= f
          case _      => ()
        images(id) = doc
        send(x, 201, Some(Obj(doc.toMap)))
      case ("PUT", List("images", id, "file")) =>
        images.get(id) match
          case None                     => send(x, 404)
          case Some(_) if uploadRefused =>
            send(
              x,
              409,
              Some(
                obj(
                  "errors" -> Arr(
                    List(
                      strings(
                        "detail" -> "Image status transition from queued to active is not allowed"
                      )
                    )
                  )
                )
              )
            )
          case Some(img) =>
            writes += s"PUT /images/$id/file"
            imageBytes(id) = uploaded
            img("status") = Str("saving")
            send(x, 204)
      case ("GET", List("images", id)) =>
        images.get(id) match
          case None      => send(x, 404)
          case Some(img) =>
            if img.get("status").contains(Str("saving")) then
              if imageKilled then img("status") = Str("killed")
              else if saving > 0 then saving -= 1
              else img("status") = Str("active")
            send(x, 200, Some(Obj(img.toMap)))
      case ("DELETE", List("images", id)) =>
        writes += s"DELETE /images/$id"
        if images.remove(id).isDefined then send(x, 204) else send(x, 404)
      case _ => send(x, 404)

  private def handle(x: HttpExchange): Unit = synchronized {
    val method = x.getRequestMethod
    val path = x.getRequestURI.getPath
    val raw = x.getRequestBody.readAllBytes()
    val body = parse(new String(raw, UTF_8)).getOrElse(Obj(Map.empty))
    if path == "/v3/auth/tokens" && method == "POST" then login(x, body)
    else
      val token = Option(x.getRequestHeaders.getFirst("X-Auth-Token"))
      tokens.get(token.getOrElse("")) match
        case None       => send(x, 401)
        case Some(user) =>
          if path == "/v3/projects" && method == "GET" then projects(x)
          else if path.startsWith("/neutron/v2.0/") then
            neutron(x, method, path, body)
          else if path.startsWith("/glance/v2/") then
            glance(x, method, path, body, raw.length)
          else if !path.startsWith("/nova/v2.1") then send(x, 404)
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
