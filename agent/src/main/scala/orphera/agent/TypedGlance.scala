// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import java.net.URI
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse.BodyHandlers
import java.net.http.{HttpClient, HttpRequest}
import java.nio.file.{Files, Paths}

import orphera.common.*

import Fixed.*
import MiniJson.*
import TypedKeystone.Answer
import TypedOpenstack.{httpClient, publicEndpoint, send}

/** The image part of ApplyOpenstack: Glance's API, with the admin user's token
  * and Glance's public endpoint from the catalogue. The upload streams the
  * file. The same as the Go agent (`applyglance.go`); keep the two the same.
  * The read (`openstack_image`) is an ObserveNode kind.
  */
object TypedGlance:

  /** How long, and how often, an uploaded image is looked at until it is active
    * (every 3 s, for 10 minutes, as the script did), and how long the upload
    * itself may take. Checks shorten the first two.
    */
  @volatile private[agent] var activeEveryMillis: Long = 3000L
  @volatile private[agent] var activeForMillis: Long = 600000L
  private val uploadTimeout = java.time.Duration.ofHours(1)

  private val Qcow2Magic = "QFI"

  private def needPlainText(what: String, text: String): Unit =
    if !text.forall(c => c >= ' ' && c <= '~') then
      fail(s"$what must be printable ASCII: '$text'")

  private def validateSpec(
      name: String,
      tags: Seq[String],
      properties: scala.collection.Map[String, String],
      diskFormat: String,
      visibility: String
  ): Unit =
    TypedKeystone.needNames("image name", List(name))
    TypedKeystone.needNames("disk format", List(diskFormat))
    TypedKeystone.needNames("visibility", List(visibility))
    TypedKeystone.needNames("an image tag", tags)
    TypedKeystone.needNames("an image property", properties.keys.toList)
    properties.values.foreach(needPlainText("an image property value", _))

  private def validateEnsure(e: EnsureOpenstackImage): KeystoneAccess =
    val access = TypedKeystone.validateAccess(e.keystone)
    validateSpec(e.name, e.tags, e.properties, e.diskFormat, e.visibility)
    if !e.file.startsWith("/") || e.file.contains('\u0000') then
      fail(s"the image file must be an absolute path: '${e.file}'")
    access

  /** The files the actions name, which the caller's role must be allowed to
    * reach.
    */
  def paths(actions: List[OpenstackAction]): List[String] =
    actions.flatMap(_.action match
      case OpenstackAction.Action.EnsureImage(e) => List(e.file)
      case _                                     => Nil)

  def ensureImage(e: EnsureOpenstackImage): Unit =
    val access = validateEnsure(e)
    TypedKeystone.scrub(List(access.adminPassword)) {
      doEnsure(access, e)
    }

  def removeImage(r: RemoveOpenstackImage): Unit =
    val access = TypedKeystone.validateAccess(r.keystone)
    validateSpec(r.name, r.tags, Map.empty, "raw", "public")
    TypedKeystone.scrub(List(access.adminPassword)) {
      doRemove(access, r)
    }

  /** A logged-in session with Glance as the admin user. */
  private final class Glance(http: HttpClient, base: String, token: String):
    def call(method: String, path: String, body: Option[Json] = None): Answer =
      send(http, method, base + path, body, token)

    /** The images of that name that carry every tag, in any state. */
    def images(name: String, tags: Seq[String]): List[Json] =
      val r = call("GET", "/images?limit=100&name=" + TypedKeystone.esc(name))
      if r.status != 200 then
        fail(s"image list failed: HTTP ${r.status}${reason(r)}")
      r.body
        .field("images")
        .map(_.items)
        .getOrElse(Nil)
        .filter(i => textOf(i, "name") == name)
        .filter { i =>
          val have = i.field("tags").map(_.items).getOrElse(Nil).flatMap(_.text)
          tags.forall(have.contains)
        }

    def delete(id: String): Unit =
      val r = call("DELETE", "/images/" + TypedKeystone.esc(id))
      if r.status != 204 && r.status != 404 then
        fail(s"deleting image $id failed: HTTP ${r.status}${reason(r)}")

    def upload(id: String, file: String): Unit =
      val request =
        try
          HttpRequest
            .newBuilder(
              URI.create(base + "/images/" + TypedKeystone.esc(id) + "/file")
            )
            .timeout(uploadTimeout)
            .header("Content-Type", "application/octet-stream")
            .header("X-Auth-Token", token)
            .PUT(BodyPublishers.ofFile(Paths.get(file)))
            .build()
        catch
          case e: java.io.IOException =>
            fail(s"cannot read the image file: ${messageOf(e)}")
      val response =
        try http.send(request, BodyHandlers.ofString())
        catch
          case e: java.io.IOException =>
            fail(s"image upload failed: ${messageOf(e)}")
      val code = response.statusCode()
      if code < 200 || code > 299 then
        fail(
          s"image upload failed: HTTP $code ${response.body().trim.take(300)}"
        )

  private def messageOf(e: Exception): String =
    Option(e.getMessage).getOrElse(e.toString)

  private def textOf(j: Json, key: String): String =
    j.field(key).flatMap(_.text).getOrElse("")

  /** The message of a Glance error document (`{"errors": [{"detail": ...}]}`),
    * as a suffix.
    */
  private def reason(a: Answer): String =
    a.body
      .field("errors")
      .map(_.items)
      .getOrElse(Nil)
      .headOption
      .flatMap(e => List("detail", "title").map(textOf(e, _)).find(_.nonEmpty))
      .fold("")(m => s" $m")

  /** A property as text, the way a wanted value is written. */
  private def valueText(j: Json): String = j match
    case Str(v)  => v
    case Num(d)  => d
    case Bool(b) => b.toString
    case other   => render(other)

  /** Why an image is not as wanted, or None when it is: active, with the
    * visibility, the disk format and every property.
    */
  private def problem(
      i: Json,
      diskFormat: String,
      visibility: String,
      properties: scala.collection.Map[String, String]
  ): Option[String] =
    val status = textOf(i, "status")
    if status != "active" then Some(s"image ${textOf(i, "id")} is $status")
    else if textOf(i, "visibility") != visibility then
      Some(s"visibility is ${textOf(i, "visibility")}, not $visibility")
    else if textOf(i, "disk_format") != diskFormat then
      Some(s"disk format is ${textOf(i, "disk_format")}, not $diskFormat")
    else
      properties.toList.sortBy(_._1).collectFirst {
        case (k, v) if !i.field(k).map(valueText).contains(v) =>
          s"property $k is not $v"
      }

  private def login(access: KeystoneAccess): Glance =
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
    val r = send(
      http,
      "POST",
      access.url.stripSuffix("/") + "/v3/auth/tokens",
      Some(obj("auth" -> auth)),
      ""
    )
    if r.status != 201 then
      fail(s"token request for admin failed: HTTP ${r.status}${r.reason}")
    val token = r.subjectToken.getOrElse(
      fail("token request for admin: no token in the answer")
    )
    val endpoint = publicEndpoint(r.body, "image").getOrElse(
      fail("no image service in the catalog")
    )
    new Glance(
      http,
      if endpoint.endsWith("/v2") then endpoint else endpoint + "/v2",
      token
    )

  /** The size of the file; refuses one that is not there, is not a regular
    * file, or, for qcow2, does not begin with the qcow2 magic. Nothing is
    * changed before.
    */
  private def checkFile(file: String, diskFormat: String): Unit =
    val path = Paths.get(file)
    if !Files.exists(path) then fail(s"the image file $file does not exist")
    if !Files.isRegularFile(path) then
      fail(s"the image file $file is not a regular file")
    if diskFormat == "qcow2" then
      val head =
        try
          val in = Files.newInputStream(path)
          try in.readNBytes(Qcow2Magic.length)
          finally in.close()
        catch
          case e: java.io.IOException =>
            fail(s"cannot read the image file: ${messageOf(e)}")
      if new String(
          head,
          java.nio.charset.StandardCharsets.ISO_8859_1
        ) != Qcow2Magic
      then fail(s"the image file $file is not a qcow2 image")

  private def doEnsure(access: KeystoneAccess, e: EnsureOpenstackImage): Unit =
    val glance = login(access)
    val existing = glance.images(e.name, e.tags)
    val asWanted = existing.exists(i =>
      problem(i, e.diskFormat, e.visibility, e.properties).isEmpty
    )
    if !asWanted || e.replace then
      checkFile(e.file, e.diskFormat)
      existing.foreach(i => glance.delete(textOf(i, "id")))
      val body = Obj(
        Map[String, Json](
          "name" -> Str(e.name),
          "disk_format" -> Str(e.diskFormat),
          "container_format" -> Str("bare"),
          "visibility" -> Str(e.visibility),
          "tags" -> Arr(e.tags.toList.map(Str(_)))
        ) ++ e.properties.map((k, v) => k -> (Str(v): Json))
      )
      val made = glance.call("POST", "/images", Some(body))
      if made.status != 201 then
        fail(s"image create failed: HTTP ${made.status}${reason(made)}")
      val id = textOf(made.body, "id")
      if id.isEmpty then fail("image create: no id in the answer")
      glance.upload(id, e.file)
      waitActive(glance, id)

  private def waitActive(glance: Glance, id: String): Unit =
    val deadline = System.currentTimeMillis() + activeForMillis
    @scala.annotation.tailrec
    def look(): Unit =
      val status =
        textOf(
          glance.call("GET", "/images/" + TypedKeystone.esc(id)).body,
          "status"
        )
      if status != "active" then
        if status == "killed" || status == "deleted" ||
          System.currentTimeMillis() >= deadline
        then fail(s"image $id did not become active (status $status)")
        Thread.sleep(activeEveryMillis)
        look()
    look()

  private def doRemove(access: KeystoneAccess, r: RemoveOpenstackImage): Unit =
    val glance = login(access)
    glance.images(r.name, r.tags).foreach(i => glance.delete(textOf(i, "id")))

  private def propertiesFrom(text: String): Map[String, String] =
    text
      .split("\n", -1)
      .toList
      .filter(_.nonEmpty)
      .map { line =>
        line.indexOf('=') match
          case -1 => fail(s"not a property: '$line'")
          case at => line.substring(0, at) -> line.substring(at + 1)
      }
      .toMap

  /** Whether an image of that name with the tags is in Glance (in any state)
    * and whether one is active and as wanted. A cloud that cannot be reached,
    * or that refuses the login, is "no" to both, with the reason.
    */
  def observeImage(
      target: String,
      args: scala.collection.Map[String, String]
  ): Map[String, String] =
    val access = TypedKeystone.accessFrom(target, args)
    TypedKeystone.validateAccess(Some(access))
    val name = args.getOrElse("name", "")
    val tags = TypedKeystone.splitList(args.getOrElse("tags", ""))
    val diskFormat = args.getOrElse("disk_format", "")
    val visibility = args.getOrElse("visibility", "")
    val properties = propertiesFrom(args.getOrElse("properties", ""))
    validateSpec(name, tags, properties, diskFormat, visibility)
    var state = Map("exists" -> "no", "matches" -> "no")
    try
      TypedKeystone.scrub(List(access.adminPassword)) {
        val found = login(access).images(name, tags)
        if found.nonEmpty then
          val problems =
            found.map(problem(_, diskFormat, visibility, properties))
          state =
            if problems.exists(_.isEmpty) then
              Map("exists" -> "yes", "matches" -> "yes")
            else
              Map(
                "exists" -> "yes",
                "matches" -> "no",
                "why" -> problems.flatten.lastOption.getOrElse("")
              )
      }
      state
    catch
      case f: ApplyFailure =>
        Map("exists" -> "no", "matches" -> "no", "why" -> f.getMessage)
