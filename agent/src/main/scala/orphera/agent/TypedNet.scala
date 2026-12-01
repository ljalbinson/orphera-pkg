// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import java.io.{ByteArrayOutputStream, IOException}
import java.net.{InetSocketAddress, Socket, URI}
import java.nio.charset.StandardCharsets
import javax.net.ssl.{SNIHostName, SSLContext, SSLSocket}

import scala.jdk.CollectionConverters.*

import Fixed.*

/** What a wait reads from this node's own network: whether an HTTP(S) endpoint
  * answers the way a description says (`http_answer`), and whether a TCP port
  * accepts a connection (`tcp_port`). Each call is one try; the orchestrator
  * repeats it until the answer is yes or its time is up. Only yes or no, the
  * status code and a short reason come back, never the body. The same as the Go
  * agent (`observenet.go`); keep the two the same.
  */
object TypedNet:

  private val httpTimeoutMillis = 10000
  private val tcpTimeoutMillis = 3000
  private val maxBody = 1 << 20

  private final case class Url(
      text: String,
      secure: Boolean,
      host: String,
      port: Int,
      path: String
  )

  def observeHttp(
      target: String,
      args: scala.collection.Map[String, String]
  ): Map[String, String] =
    val urls = (target :: args
      .getOrElse("also", "")
      .split("\n")
      .toList
      .map(_.trim)
      .filter(_.nonEmpty)).map(parseUrl)
    val codes = statusCodes(args.getOrElse("status", ""))
    val contains = args.getOrElse("contains", "")
    if contains.exists(c => c < ' ' || c > '~') then
      fail("the text the body must hold must be printable ASCII")
    val resolve = parseResolve(args.getOrElse("resolve", ""))
    val ca = args.getOrElse("ca", "")
    val context: Either[String, Option[SSLContext]] =
      if ca.isEmpty then Right(None)
      else
        try Right(Some(TypedKeystone.sslContext(ca)))
        catch case e: ApplyFailure => Left(e.getMessage)
    context match
      case Left(why) =>
        Map("answered" -> "no", "code" -> "", "why" -> why)
      case Right(ctx) =>
        val tries =
          urls.map(u => answer(u, ctx, resolve, codes, contains))
        tries.find(_._1) match
          case Some((_, code, _)) =>
            Map("answered" -> "yes", "code" -> code, "why" -> "")
          case None =>
            val (_, code, why) = tries.lastOption.getOrElse((false, "", ""))
            Map("answered" -> "no", "code" -> code, "why" -> why)

  def observeTcp(target: String): Map[String, String] =
    val cut = target.lastIndexOf(':')
    if cut <= 0 then fail(s"not host:port: '$target'")
    val host = target.substring(0, cut).stripPrefix("[").stripSuffix("]")
    val port = target.substring(cut + 1)
    if !host.forall(c => c.isLetterOrDigit || ".-_:".contains(c)) then
      fail(s"not a plain host name or address: '$host'")
    val number = port.toIntOption.filter(n => n >= 1 && n <= 65535)
    val n = number.getOrElse(fail(s"not a port: '$port'"))
    val socket = new Socket()
    try
      socket.connect(new InetSocketAddress(host, n), tcpTimeoutMillis)
      Map("open" -> "yes", "why" -> "")
    catch
      case e @ (_: IOException | _: IllegalArgumentException) =>
        Map("open" -> "no", "why" -> short(e))
    finally socket.close()

  private def parseUrl(text: String): Url =
    val uri =
      try URI.create(text)
      catch
        case _: IllegalArgumentException =>
          fail(s"not an http or https URL: '$text'")
    val scheme = Option(uri.getScheme).getOrElse("")
    val host = Option(uri.getHost).getOrElse("")
    if (scheme != "http" && scheme != "https") || host.isEmpty then
      fail(s"not an http or https URL: '$text'")
    val secure = scheme == "https"
    val port =
      if uri.getPort >= 0 then uri.getPort else if secure then 443 else 80
    val rawPath = Option(uri.getRawPath).filter(_.nonEmpty).getOrElse("/")
    val path = rawPath + Option(uri.getRawQuery).fold("")("?" + _)
    Url(text, secure, host, port, path)

  private def statusCodes(text: String): Set[Int] =
    if text.trim.isEmpty then Set(200)
    else
      text
        .split(",")
        .toList
        .map { f =>
          f.trim.toIntOption
            .filter(n => n >= 100 && n <= 599)
            .getOrElse(fail(s"not a status code between 100 and 599: '$f'"))
        }
        .toSet

  /** curl's `host:port:address`: connections for that host and port go to the
    * address.
    */
  private def parseResolve(text: String): Option[(String, Int, String)] =
    if text.isEmpty then None
    else
      text.split(":", 3).toList match
        case host :: port :: address :: Nil =>
          val n = port.toIntOption
            .filter(p => p >= 1 && p <= 65535)
            .getOrElse(fail(s"resolve: not a port: '$port'"))
          if host.isEmpty || !isAddress(address) then
            fail(
              s"resolve is host:port:address with an IP address, not '$text'"
            )
          Some((host, n, address))
        case _ => fail(s"resolve is host:port:address, not '$text'")

  private def isAddress(s: String): Boolean =
    s.matches("""\d{1,3}(\.\d{1,3}){3}""") ||
      (s.contains(":") && s.forall(c =>
        c.isDigit || ":abcdefABCDEF.".contains(c)
      ))

  private def answer(
      u: Url,
      ctx: Option[SSLContext],
      resolve: Option[(String, Int, String)],
      codes: Set[Int],
      contains: String
  ): (Boolean, String, String) =
    val connectTo = resolve
      .filter(r => r._1 == u.host && r._2 == u.port)
      .map(_._3)
      .getOrElse(u.host)
    val plain = new Socket()
    try
      plain.connect(new InetSocketAddress(connectTo, u.port), httpTimeoutMillis)
      plain.setSoTimeout(httpTimeoutMillis)
      val socket: Socket =
        if u.secure then
          val factory = ctx.getOrElse(SSLContext.getDefault).getSocketFactory
          factory.createSocket(plain, u.host, u.port, true) match
            case ssl: SSLSocket =>
              val params = ssl.getSSLParameters
              params.setEndpointIdentificationAlgorithm("HTTPS")
              if !isAddress(u.host) then
                params.setServerNames(List(new SNIHostName(u.host)).asJava)
              ssl.setSSLParameters(params)
              ssl.startHandshake()
              ssl
            case _ => fail("no TLS socket")
        else plain
      val hostHeader =
        if u.port == 80 && !u.secure || u.port == 443 && u.secure then u.host
        else s"${u.host}:${u.port}"
      val request =
        s"GET ${u.path} HTTP/1.0\r\nHost: $hostHeader\r\nConnection: close\r\n\r\n"
      val out = socket.getOutputStream
      out.write(request.getBytes(StandardCharsets.US_ASCII))
      out.flush()
      val raw = readUpTo(socket.getInputStream, maxBody + 8192)
      val text = new String(raw, StandardCharsets.ISO_8859_1)
      val statusLine = text.takeWhile(_ != '\r')
      val code = statusLine.split(" ").toList match
        case _ :: c :: _ => c
        case _           => ""
      val body = text.indexOf("\r\n\r\n") match
        case -1 => ""
        case i  => text.substring(i + 4)
      val said = if code.isEmpty then "nothing" else code
      if !code.toIntOption.exists(codes.contains) then
        (false, code, s"${u.text} answered $said")
      else if contains.nonEmpty && !body.contains(contains) then
        (false, code, s"${u.text} answered $code without the text")
      else (true, code, "")
    catch
      case e @ (_: IOException | _: IllegalArgumentException) =>
        (false, "", short(e))
    finally plain.close()

  private def readUpTo(in: java.io.InputStream, limit: Int): Array[Byte] =
    val out = new ByteArrayOutputStream()
    val buffer = new Array[Byte](8192)
    var done = false
    while !done && out.size < limit do
      val n = in.read(buffer)
      if n < 0 then done = true else out.write(buffer, 0, n)
    out.toByteArray

  private def short(e: Throwable): String =
    Option(e.getMessage).getOrElse(e.toString).replace("\n", " ").take(200)
