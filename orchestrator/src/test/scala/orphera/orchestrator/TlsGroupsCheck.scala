// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.nio.ByteBuffer

import io.grpc.netty.shaded.io.netty.buffer.ByteBufAllocator
import io.grpc.netty.shaded.io.netty.handler.ssl.util.InsecureTrustManagerFactory

/** Checks what the TLS client every connection to an agent starts from
  * (`NodeClient.clientContextBuilder`) offers in its ClientHello: the key
  * exchange groups. It must offer the post-quantum hybrid X25519MLKEM768
  * (0x11EC), which needs the BoringSSL of grpc-netty-shaded 1.83.0 or later and
  * its native library (not the JDK's own TLS, which has no hybrid group). The
  * hello is made by the engine in memory; nothing is connected. Run with
  * `sbt "orchestrator/Test/runMain orphera.orchestrator.TlsGroupsCheck"`.
  */
object TlsGroupsCheck:
  private var failures = 0
  private var passes = 0

  private def check(name: String, ok: Boolean, detail: => String = ""): Unit =
    if ok then passes += 1
    else
      failures += 1
      println(s"FAIL: $name $detail")

  private val X25519 = 0x001d
  private val X25519MLKEM768 = 0x11ec

  private def u8(b: ByteBuffer): Int = b.get() & 0xff
  private def u16(b: ByteBuffer): Int = (u8(b) << 8) | u8(b)

  /** Skips `n` bytes. `n` is read before the call, so that the length field
    * has been consumed when the position is taken (`b.position() + u8(b)`
    * takes the position first and skips one byte too few).
    */
  private def skip(b: ByteBuffer, n: Int): Unit =
    b.position(b.position() + n)
  
  /** The supported_groups of a TLS ClientHello record. */
  def offeredGroups(record: Array[Byte]): Either[String, List[Int]] =
    scala.util
      .Try {
        val b = ByteBuffer.wrap(record)
        val recordType = u8(b)
        b.position(b.position() + 2) // record version
        u16(b) // record length
        val handshakeType = u8(b)
        if recordType != 22 || handshakeType != 1 then
          Left(
            s"not a ClientHello (record $recordType, handshake $handshakeType)"
          )
        else
          b.position(b.position() + 3 + 2 + 32) // length, version, random
          skip(b, u8(b)) // session id
          skip(b, u16(b)) // cipher suites
          skip(b, u8(b)) // compression methods
          val end = u16(b) + b.position()
          var groups: Option[List[Int]] = None
          while b.position() < end do
            val extension = u16(b)
            val length = u16(b)
            val next = b.position() + length
            if extension == 10 then
              val listEnd = u16(b) + b.position()
              val found = List.newBuilder[Int]
              while b.position() < listEnd do found += u16(b)
              groups = Some(found.result())
            b.position(next)
          groups.toRight("the ClientHello has no supported_groups")
      }
      .toEither
      .left
      .map(e => s"cannot read the ClientHello: $e")
      .flatMap(identity)

  /** A ClientHello record offering `groups`, built byte by byte. */
  private def helloWith(groups: List[Int]): Array[Byte] =
    def u16b(n: Int): Array[Byte] = Array((n >> 8).toByte, n.toByte)
    val extension =
      u16b(10) ++ u16b(2 + 2 * groups.length) ++ u16b(2 * groups.length) ++
        groups.flatMap(u16b)
    val body =
      Array[Byte](3, 3) ++ Array.fill[Byte](32)(7) ++ Array[Byte](0) ++
        Array[Byte](0, 2, 0x13, 0x01) ++ Array[Byte](1, 0) ++
        u16b(extension.length) ++ extension
    val handshake =
      Array[Byte](1, 0) ++ u16b(body.length) ++ body // type, 3-byte length
    Array[Byte](22, 3, 1) ++ u16b(handshake.length) ++ handshake

  def main(args: Array[String]): Unit =
    // the parser, on hellos with known groups
    check(
      "the parser reads the groups of a hello",
      offeredGroups(helloWith(List(0x11ec, 0x001d, 0x0017))) ==
        Right(List(0x11ec, 0x001d, 0x0017)),
      offeredGroups(helloWith(List(0x11ec, 0x001d, 0x0017))).toString
    )
    check(
      "the parser reports a cut-off hello",
      offeredGroups(helloWith(List(0x001d)).dropRight(1)).isLeft
    )
    check(
      "the parser reports a record that is not a hello",
      offeredGroups(Array[Byte](23, 3, 3, 0, 4, 1, 2, 3, 4)).isLeft
    )

    val context = NodeClient
      .clientContextBuilder()
      .trustManager(InsecureTrustManagerFactory.INSTANCE)
      .build()
    val engine = context.newEngine(ByteBufAllocator.DEFAULT)
    check(
      "the client uses the native BoringSSL, not the JDK's TLS",
      engine.getClass.getName.contains("OpenSsl"),
      engine.getClass.getName
    )
    engine.beginHandshake()
    val out = ByteBuffer.allocate(65536)
    engine.wrap(ByteBuffer.allocate(0), out)
    out.flip()
    val hello = new Array[Byte](out.remaining())
    out.get(hello)
    engine.closeOutbound()

    offeredGroups(hello) match
      case Left(why)     => check("the ClientHello can be read", false, why)
      case Right(groups) =>
        check(
          "the client offers X25519MLKEM768 (post-quantum hybrid)",
          groups.contains(X25519MLKEM768),
          groups.map(g => f"0x$g%04x").mkString(", ")
        )
        check(
          "and still offers x25519, for agents that do not have the hybrid",
          groups.contains(X25519),
          groups.map(g => f"0x$g%04x").mkString(", ")
        )
        check(
          "the hybrid group comes before the classical ones",
          groups.indexOf(X25519MLKEM768) < groups.indexOf(X25519),
          groups.map(g => f"0x$g%04x").mkString(", ")
        )

    if failures > 0 then
      println(s"TlsGroupsCheck: $failures FAILED, $passes passed")
      sys.exit(1)
    else println(s"TlsGroupsCheck: all $passes checks passed")
