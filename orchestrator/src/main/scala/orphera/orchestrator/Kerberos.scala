// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

import scala.util.Try

import io.grpc.Metadata

import org.ietf.jgss.{GSSContext, GSSManager, GSSName, Oid}

import orphera.common.Auth

/** The operator's Kerberos ticket, sent with every call to an agent that is set
  * up to read it (docs/KERBEROS-AUTHZ-DESIGN.md, step K1: the agent names the
  * caller in its log and refuses nothing on it).
  *
  * It is off unless `ORPHERA_KERBEROS=1`. The ticket comes from the operator's
  * ticket cache (`kinit alice`), through the JDK's own GSS-API: Java reads a
  * `FILE:` cache, not `KCM:` or `KEYRING:`, so `default_ccache_name` in
  * krb5.conf must be a `FILE:` one on the control host. The service is
  * `host/<node's host name>`, so the inventory's `host` must be the node's
  * fully qualified name, the one in its IPA host entry.
  *
  * A call is never held up by a missing ticket in this step: the reason is
  * printed once per node, and the call goes without it.
  */
object Kerberos:

  val EnvVar: String = "ORPHERA_KERBEROS"

  private val Krb5Mechanism = "1.2.840.113554.1.2.2"

  def requested: Boolean =
    sys.env.get(EnvVar).exists(v => v == "1" || v == "on")

  /** A GSS-API token holding an AP-REQ for `host/<host>`, as base64, or why
    * there is none. Each call makes a new one: the agent refuses a ticket
    * authenticator it has already seen.
    */
  def tokenFor(host: String): Either[String, String] =
    // Use the ticket cache without a JAAS login, the way kinit users expect.
    if System.getProperty("javax.security.auth.useSubjectCredsOnly") == null
    then System.setProperty("javax.security.auth.useSubjectCredsOnly", "false")
    Try {
      val manager = GSSManager.getInstance()
      val mech = new Oid(Krb5Mechanism)
      val service =
        manager.createName(s"host@$host", GSSName.NT_HOSTBASED_SERVICE, mech)
      val context = manager.createContext(
        service,
        mech,
        null,
        GSSContext.DEFAULT_LIFETIME
      )
      try
        context.requestMutualAuth(false)
        context.requestConf(false)
        context.requestInteg(false)
        val token = context.initSecContext(Array.emptyByteArray, 0, 0)
        Base64.getEncoder.encodeToString(token)
      finally context.dispose()
    }.toEither.left.map(e =>
      s"no Kerberos ticket for host/$host (is there a ticket? run: kinit <you>): ${e.getMessage}"
    )

  private val warned = ConcurrentHashMap.newKeySet[String]()

  /** Adds the ticket for `host` to the call's metadata when Kerberos is
    * requested. On failure the call goes without one, and the reason is printed
    * once for that host.
    */
  def attach(metadata: Metadata, host: String): Unit =
    if requested then
      tokenFor(host) match
        case Right(token) => metadata.put(Auth.KerberosKey, token)
        case Left(why)    =>
          if warned.add(host) then System.err.println(s"Warning: $why")
