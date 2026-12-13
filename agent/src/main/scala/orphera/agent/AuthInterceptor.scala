// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import java.nio.file.{Files, Path, Paths}
import java.security.cert.X509Certificate
import java.time.Instant

import scala.util.Try

import io.grpc.*

import orphera.common.{Auth, Operator, Policy}

/** Lets a call through only when it carries `token` (see `Auth.requireToken`)
  * and, on a node that has a policy file, only when the caller's role may make
  * it (see `Policy`, `AuthInterceptor.decide`). The caller is the operator and
  * role in the client certificate the connection presented, so a node with a
  * policy must also require client certificates (`tls/ca.crt`). Each call is
  * logged with who made it and whether it was allowed.
  */
class AuthInterceptor(
    token: String,
    policyPath: Path = AuthInterceptor.PolicyPath,
    revokedPath: Path = AuthInterceptor.RevokedPath,
    kerberos: Option[Kerberos] = None
) extends ServerInterceptor:
  override def interceptCall[ReqT, RespT](
      call: ServerCall[ReqT, RespT],
      headers: Metadata,
      next: ServerCallHandler[ReqT, RespT]
  ): ServerCall.Listener[ReqT] =
    // The role reaches the handlers in this header; a caller cannot supply it.
    headers.discardAll(PathLimits.RoleKey)
    val provided = Option(headers.get(Auth.TokenKey))
    if !Auth.accepts(token, provided) then
      call.close(
        Status.UNAUTHENTICATED.withDescription("missing or invalid token"),
        new Metadata()
      )
      new ServerCall.Listener[ReqT] {}
    else
      val method = call.getMethodDescriptor.getBareMethodName
      // The ticket is checked once, here: the JDK refuses an authenticator it
      // has seen, and the handlers only read the roles from the header.
      val (krb, krbErr) = kerberos
        .map(_.identify(Option(headers.get(Auth.KerberosKey))))
        .fold[(Option[KrbIdentity], Option[String])]((None, None))(r =>
          (r.toOption.flatten, r.left.toOption)
        )
      val caller = AuthInterceptor.Caller(
        AuthInterceptor.peerCertificate(call.getAttributes),
        krb,
        krbErr,
        kerberos.isDefined
      )
      val decision = AuthInterceptor.decideCaller(
        AuthInterceptor.readPolicy(policyPath, revokedPath),
        caller,
        method
      )
      // What the caller is told about itself (orphera whoami): the words of the
      // log line, in the response trailers, for a refused call too.
      val told = AuthInterceptor.whoText(decision)
      decision match
        case AuthInterceptor.Decision.Allow(who, role) =>
          println(s"${Instant.now} $method $who allowed")
          role.foreach(headers.put(PathLimits.RoleKey, _))
          next.startCall(new AuthInterceptor.Telling(call, told), headers)
        case AuthInterceptor.Decision.Refuse(who, why) =>
          println(s"${Instant.now} $method $who REFUSED: $why")
          val trailers = new Metadata()
          trailers.put(Auth.WhoKey, told)
          call.close(
            Status.PERMISSION_DENIED.withDescription(s"refused: $why"),
            trailers
          )
          new ServerCall.Listener[ReqT] {}

object AuthInterceptor:

  /** Relative to /etc/orphera-agent, the service's working directory. */
  val PolicyPath: Path = Paths.get("policy")
  val RevokedPath: Path = Paths.get("revoked")

  enum Decision:
    case Allow(who: String, role: Option[String] = None)
    case Refuse(who: String, why: String)

  /** The policy file and the revoked list, as text; None when the node has no
    * policy (every call is then allowed, as before). A policy that is there but
    * cannot be read is returned as an empty text, which does not parse, so
    * every call is refused rather than allowed.
    */
  def readPolicy(
      policyPath: Path,
      revokedPath: Path
  ): Option[(String, Option[String])] =
    if !Files.exists(policyPath) then None
    else
      val policy = Try(Files.readString(policyPath)).getOrElse("")
      val revoked =
        if Files.exists(revokedPath) then
          Try(Files.readString(revokedPath)).toOption
        else Some("")
      revoked match
        case Some(r) => Some((policy, Some(r)))
        case None    => Some(("", None))

  /** A call that puts `told` in its response trailers when it closes. */
  final class Telling[ReqT, RespT](call: ServerCall[ReqT, RespT], told: String)
      extends ForwardingServerCall.SimpleForwardingServerCall[ReqT, RespT](
        call
      ):
    override def close(status: Status, trailers: Metadata): Unit =
      trailers.put(Auth.WhoKey, told)
      super.close(status, trailers)

  /** The log line's words for `decision` as printable ASCII, at most 1000
    * characters: what `orphera whoami` shows.
    */
  def whoText(decision: Decision): String =
    val text = decision match
      case Decision.Allow(who, _)      => s"$who allowed"
      case Decision.Refuse(who, why) => s"$who REFUSED: $why"
    text.map(c => if c < ' ' || c > '~' then '?' else c).take(1000)

  /** The certificate the caller presented over TLS. The connection has verified
    * it against the CA; it cannot be set by the caller as a header could.
    */
  def peerCertificate(attributes: Attributes): Option[X509Certificate] =
    Option(attributes.get(Grpc.TRANSPORT_ATTR_SSL_SESSION))
      .flatMap(session => Try(session.getPeerCertificates.toList).toOption)
      .flatMap(_.headOption)
      .collect { case c: X509Certificate => c }

  def callerOf(attributes: Attributes): String =
    peerCertificate(attributes).fold("no client certificate")(Operator.describe)

  /** Who made a call: the certificate its connection presented, and the
    * Kerberos ticket it carried when this agent checks tickets (`krbSeen`):
    * `krb` when one was sent and accepted, `krbErr` why one that was sent was
    * not.
    */
  final case class Caller(
      cert: Option[X509Certificate],
      krb: Option[KrbIdentity] = None,
      krbErr: Option[String] = None,
      krbSeen: Boolean = false
  ):
    def who: String =
      val base = cert.fold("no client certificate")(Operator.describe)
      krbErr match
        case Some(why) => s"$base krb=REJECTED($why)"
        case None      => krb.fold(base)(k => s"$base ${k.describe}")

  /** The roles `caller` holds on this node, or why it holds none. With Kerberos
    * off (the default) it is the role in the certificate. In `accept` mode a
    * call with a ticket takes its roles from the ticket's groups, and one
    * without falls back to the certificate; a ticket that was sent and not
    * accepted is refused and never falls back. In `required` mode there is no
    * fallback at all. The same as the Go agent's `rolesOf`.
    */
  def rolesOf(
      p: Policy,
      revokedText: Option[String],
      caller: Caller
  ): Either[String, List[String]] =
    caller.cert match
      case None    => Left("no client certificate, so no role")
      case Some(c) =>
        val revoked = revokedText.map(Policy.parseRevoked).getOrElse(Set.empty)
        if revoked.contains(Policy.serialOf(c)) then
          Left("the client certificate has been revoked")
        else if p.usesKerberos then
          if !caller.krbSeen then
            Left(
              s"this node's access policy uses Kerberos (${p.krbMode}), but its agent does not check tickets " +
                "(ORPHERA_KERBEROS is not on in /etc/orphera-agent/agent.env); every call is refused until it does or the policy changes"
            )
          else
            (caller.krbErr, caller.krb) match
              case (Some(why), _) =>
                Left(s"the Kerberos ticket was not accepted ($why)")
              case (None, Some(k)) =>
                if !k.principal.endsWith("@" + p.krbRealm) then
                  Left(
                    s"the ticket's principal ${k.principal} is not in the policy's realm ${p.krbRealm}"
                  )
                else if revoked.contains(k.principal.toLowerCase) then
                  Left(s"the principal ${k.principal} has been revoked")
                else
                  p.rolesForGroups(k.groups) match
                    case Nil =>
                      val listed = p.krbGroups.keys.toList.sorted.mkString(", ")
                      Left(
                        s"${k.user} has no role on this node (not in any of the groups $listed)"
                      )
                    case roles => Right(roles)
              case (None, None) if p.krbMode == "required" =>
                Left(
                  "this node requires a Kerberos ticket and the call carried none (kinit, then ORPHERA_KERBEROS=1)"
                )
              case (None, None) => certRole(p, c)
        else certRole(p, c)

  private def certRole(
      p: Policy,
      c: X509Certificate
  ): Either[String, List[String]] =
    Policy.roleOf(c, p.defaultRole).map(List(_))

  /** Whether the call `method` (its bare name) may go ahead, for a caller that
    * has only a certificate.
    */
  def decide(
      policy: Option[(String, Option[String])],
      cert: Option[X509Certificate],
      method: String
  ): Decision = decideCaller(policy, Caller(cert), method)

  /** Whether the call `method` may go ahead for `caller`. With several roles (a
    * caller in several groups) it may when any role may; the `Allow` then
    * carries the roles comma-separated.
    */
  def decideCaller(
      policy: Option[(String, Option[String])],
      caller: Caller,
      method: String
  ): Decision =
    val who = caller.who
    policy match
      case None                      => Decision.Allow(who)
      case Some((text, revokedText)) =>
        Policy.parse(text) match
          case Left(why) =>
            Decision.Refuse(
              who,
              s"this node's access policy cannot be read ($why); every call is refused until it is fixed"
            )
          case Right(p) =>
            rolesOf(p, revokedText, caller) match
              case Left(why)    => Decision.Refuse(who, why)
              case Right(roles) =>
                val names = roles.mkString(",")
                p.refusalAny(roles, method) match
                  case None => Decision.Allow(s"$who as $names", Some(names))
                  case Some(why) => Decision.Refuse(s"$who as $names", why)
