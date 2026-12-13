// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import java.nio.file.{Files, Paths}
import java.util.Base64
import java.security.PrivilegedExceptionAction
import java.util.concurrent.TimeUnit

import javax.security.auth.Subject
import javax.security.auth.login.{
  AppConfigurationEntry,
  Configuration,
  LoginContext
}

import scala.annotation.nowarn
import scala.util.Try

import org.ietf.jgss.{GSSContext, GSSCredential, GSSManager}

import orphera.common.Policy

/** Who a Kerberos ticket says the caller is: the principal
  * (`alice@LJALBINSON.COM`), the account name in it, and that account's groups
  * on this node.
  */
final case class KrbIdentity(
    principal: String,
    user: String,
    groups: List[String]
):
  def describe: String = s"krb=$principal groups=${groups.mkString(",")}"

/** Checks the AP-REQ in a GSS-API token against this node's keytab and gives
  * the client principal it names, or why it is not accepted.
  */
trait TicketVerifier:
  def verify(token: Array[Byte]): Either[String, String]

/** This node's Kerberos state (docs/KERBEROS-AUTHZ-DESIGN.md, step K4: the
  * Scala agent does what the Go agent does in `krb.go`): how to check a ticket
  * and how to find the caller's groups.
  */
final class Kerberos(
    val realm: String,
    verifier: TicketVerifier,
    groups: Kerberos.GroupLookup
):

  /** Who the call's ticket (the base64 of the GSS-API token in the
    * `orphera-krb` header) says the caller is: Right(None) when the call
    * carried none, Left(why) when one was sent and not accepted.
    */
  def identify(header: Option[String]): Either[String, Option[KrbIdentity]] =
    header match
      case None        => Right(None)
      case Some(value) =>
        for
          raw <- Try(Base64.getDecoder.decode(value.trim)).toEither.left
            .map(_ => "the ticket is not base64")
          _ <- Either.cond(
            Kerberos.isKrb5Token(raw),
            (),
            "not a GSS-API Kerberos token"
          )
          principal <- verifier
            .verify(raw)
            .left
            .map(w => s"ticket not accepted: $w")
          user <- Kerberos.userOf(principal, realm)
          gs <- groups
            .of(user)
            .left
            .map(w => s"cannot find the groups of $user: $w")
        yield Some(KrbIdentity(principal, user, gs))

object Kerberos:

  val DefaultKeytab = "/etc/krb5.keytab"

  private val Krb5Oid: Array[Byte] =
    Array(0x06, 0x09, 0x2a, 0x86, 0x48, 0x86, 0xf7, 0x12, 0x01, 0x02, 0x02)
      .map(_.toByte)

  /** Whether `token` looks like a GSS-API initial context token for the
    * Kerberos 5 mechanism (RFC 2743 section 3.1: 0x60, a DER length, the
    * mechanism OID, token id 0x01 0x00, then the AP-REQ), so that anything else
    * is refused before the JDK looks at it.
    */
  def isKrb5Token(token: Array[Byte]): Boolean =
    token.length > 2 && token(0) == 0x60.toByte && {
      val first = token(1) & 0xff
      val (lengthBytes, length) =
        if first < 0x80 then (0, first)
        else
          val k = first & 0x7f
          if k == 0 || k > 3 || token.length < 2 + k then (-1, 0)
          else
            (
              k,
              token.slice(2, 2 + k).foldLeft(0)((n, b) => (n << 8) | (b & 0xff))
            )
      lengthBytes >= 0 && {
        val start = 2 + lengthBytes
        length == token.length - start &&
        token.slice(start, start + Krb5Oid.length).sameElements(Krb5Oid) &&
        token.length >= start + Krb5Oid.length + 2 &&
        token(start + Krb5Oid.length) == 0x01.toByte &&
        token(start + Krb5Oid.length + 1) == 0x00.toByte
      }
    }

  /** A plain account name: no instance (so not `alice/admin`), nothing a
    * command line or a path could take as something else.
    */
  private val AccountName = "[a-z_][a-z0-9_.-]{0,31}"

  /** The account name in a principal of `realm`: `alice` for
    * `alice@LJALBINSON.COM`.
    */
  def userOf(principal: String, realm: String): Either[String, String] =
    principal.split("@", 2).toList match
      case name :: r :: Nil if r == realm =>
        Either.cond(
          name.matches(AccountName),
          name,
          s"principal $principal is not a plain account name"
        )
      case _ => Left(s"principal $principal is not in realm $realm")

  /** A user's groups through the node's own account database (SSSD for IPA
    * users), remembered for a short while. `run` is `id -Gn` in the real one.
    */
  final class GroupLookup(
      run: String => Either[String, List[String]],
      ttlMillis: Long = 60000L,
      now: () => Long = () => System.currentTimeMillis()
  ):
    private val seen =
      scala.collection.concurrent.TrieMap.empty[String, (Long, List[String])]

    def of(user: String): Either[String, List[String]] =
      if !user.matches(AccountName) then
        Left(s"'$user' is not a plain account name")
      else
        seen.get(user).filter((at, _) => now() - at < ttlMillis) match
          case Some((_, groups)) => Right(groups)
          case None              =>
            run(user).map { groups =>
              seen.update(user, (now(), groups))
              groups
            }

  /** `id -Gn -- user`, with a fixed argument list and no shell. */
  def idGroups(user: String): Either[String, List[String]] =
    Try {
      val process = new ProcessBuilder("id", "-Gn", "--", user)
        .redirectErrorStream(true)
        .start()
      val out = new String(process.getInputStream.readAllBytes(), "UTF-8")
      if !process.waitFor(5, TimeUnit.SECONDS) then
        val _ = process.destroyForcibly()
        Left(s"id $user timed out")
      else if process.exitValue() != 0 then Left(s"id $user: ${out.trim}")
      else Right(out.trim.split("\\s+").toList.filter(_.nonEmpty))
    }.toEither.left.map(e => String.valueOf(e.getMessage)).flatMap(identity)

  /** The node's Kerberos state from the agent's environment: None when
    * `ORPHERA_KERBEROS` is unset or empty; `on` (or `log`) turns ticket
    * checking on, and what a ticket is worth is the policy's `kerberos_mode`. A
    * node that is asked for Kerberos and cannot do it does not start, rather
    * than running without what was asked for.
    */
  def fromEnv(env: String => Option[String]): Either[String, Option[Kerberos]] =
    env("ORPHERA_KERBEROS").filter(_.nonEmpty) match
      case None                     => Right(None)
      case Some("on") | Some("log") =>
        val realm = env("ORPHERA_KERBEROS_REALM").getOrElse("")
        if !realm.matches("[A-Z0-9][A-Z0-9.-]{0,254}") then
          Left(
            "ORPHERA_KERBEROS is set but ORPHERA_KERBEROS_REALM is missing or not a realm name (for example LJALBINSON.COM)"
          )
        else
          val keytab =
            env("ORPHERA_KEYTAB").filter(_.nonEmpty).getOrElse(DefaultKeytab)
          JgssVerifier
            .open(keytab)
            .map(v => Some(new Kerberos(realm, v, new GroupLookup(idGroups))))
      case Some(other) =>
        Left(
          s"ORPHERA_KERBEROS is '$other'; this agent knows 'on' (or 'log', the same)"
        )

  /** Why the agent should not start: the node's policy (`policyText`, None
    * without one) uses Kerberos and the agent is not set up for it, or for
    * another realm. None when there is no problem.
    */
  def policyProblem(
      policyText: Option[String],
      k: Option[Kerberos]
  ): Option[String] =
    policyText
      .flatMap(text => Policy.parse(text).toOption)
      .filter(_.usesKerberos)
      .flatMap { p =>
        k match
          case None =>
            Some(
              s"Refusing to start: this node's access policy (/etc/orphera-agent/policy) uses Kerberos (kerberos_mode ${p.krbMode}), " +
                "but ORPHERA_KERBEROS is not on in /etc/orphera-agent/agent.env. Run: utils/set-agent-kerberos.sh --nodes <this node> --realm " +
                s"${p.krbRealm}, or take Kerberos out of the policy"
            )
          case Some(kk) if kk.realm != p.krbRealm =>
            Some(
              s"Refusing to start: this node's access policy is for the Kerberos realm ${p.krbRealm} but ORPHERA_KERBEROS_REALM is ${kk.realm}"
            )
          case _ => None
      }

/** Checks AP-REQs with the JDK's own GSS-API as the acceptor: a JAAS login with
  * the host keytab (`isInitiator=false`, `useKeyTab=true`, `storeKey=true`,
  * `principal=*`: every key in it) and `acceptSecContext`. The JDK keeps its
  * own replay cache of the authenticators it has seen.
  */
final class JgssVerifier(subject: Subject) extends TicketVerifier:

  // Subject.doAs, not Subject.callAs: callAs is Java 18 and later, and the
  // agent runs on Java 17 as well. doAs is deprecated from Java 18 but still
  // works in the versions in use.
  @nowarn("cat=deprecation")
  def verify(token: Array[Byte]): Either[String, String] =
    try
      Right(
        Subject.doAs[String](
          subject,
          new PrivilegedExceptionAction[String]:
            def run(): String =
              val credential: GSSCredential = null
              val context: GSSContext =
                GSSManager.getInstance().createContext(credential)
              try
                val _ = context.acceptSecContext(token, 0, token.length)
                if !context.isEstablished then
                  throw new IllegalStateException(
                    "the ticket did not establish a context"
                  )
                context.getSrcName.toString
              finally context.dispose()
        )
      )
    catch
      // A LinkageError (a JDK call this Java does not have) is not NonFatal:
      // it must still refuse the one call, not escape the interceptor.
      case e: (Exception | LinkageError) =>
        Left(JgssVerifier.rootMessage(e))

object JgssVerifier:

  /** Logs in with the keytab, or says why not. */
  def open(keytab: String): Either[String, JgssVerifier] =
    if !Files.isReadable(Paths.get(keytab)) then
      Left(s"cannot read the keytab $keytab")
    else
      Try {
        val configuration = new Configuration:
          override def getAppConfigurationEntry(
              name: String
          ): Array[AppConfigurationEntry] =
            Array(
              new AppConfigurationEntry(
                "com.sun.security.auth.module.Krb5LoginModule",
                AppConfigurationEntry.LoginModuleControlFlag.REQUIRED,
                java.util.Map.of(
                  "isInitiator",
                  "false",
                  "useKeyTab",
                  "true",
                  "keyTab",
                  keytab,
                  "storeKey",
                  "true",
                  "principal",
                  "*",
                  "doNotPrompt",
                  "true",
                  "refreshKrb5Config",
                  "true"
                )
              )
            )
        val context =
          new LoginContext("orphera-agent", null, null, configuration)
        context.login()
        new JgssVerifier(context.getSubject)
      }.toEither.left.map(e =>
        s"cannot log in with the keytab $keytab: ${rootMessage(e)}"
      )

  def rootMessage(e: Throwable): String =
    Iterator
      .iterate(e)(_.getCause)
      .takeWhile(_ != null)
      .map(_.getMessage)
      .filter(m => m != null && m.nonEmpty)
      .toList
      .lastOption
      .getOrElse(e.getClass.getSimpleName)
