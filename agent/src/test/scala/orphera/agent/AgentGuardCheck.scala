// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import java.nio.file.Files

import cats.effect.unsafe.implicits.global

import io.grpc.{Status, StatusRuntimeException}

import orphera.common.*

/** Checks that an agent on a host with the never-reboot marker refuses to
  * reboot or power it off. Run with
  * `sbt "agent/Test/runMain orphera.agent.AgentGuardCheck"`.
  *
  * Only the PROTECTED path is called. The unprotected path would really
  * schedule a reboot or shutdown of the machine running this check, so it is
  * never reached here; that the refusal comes before anything is started is
  * what the checks below rely on.
  */
object AgentGuardCheck:
  private var failures = 0
  private var passes = 0
  private val verbose = sys.env.contains("CHECK_VERBOSE")

  private def check(name: String, ok: Boolean, detail: => String = ""): Unit =
    if ok then
      passes += 1
      if verbose then println(s"PASS: $name")
    else
      failures += 1
      println(s"FAIL: $name${if detail.nonEmpty then s" — $detail" else ""}")

  private def failedPrecondition(e: Throwable): Boolean =
    e match
      case s: StatusRuntimeException =>
        s.getStatus.getCode == Status.Code.FAILED_PRECONDITION
      case _ => false

  private val testPolicy =
    """# a policy
      |default_role admin
      |role viewer facts,version,uptime,thread-info,check-file,fetch
      |role deployer facts,copy,packages   # no run
      |role admin all
      |""".stripMargin

  private def certFor(
      dir: java.nio.file.Path,
      subject: String
  ): Option[java.security.cert.X509Certificate] =
    scala.util.Try {
      val key = dir.resolve("k.pem")
      val crt = dir.resolve("c.pem")
      val p = new ProcessBuilder(
        "openssl",
        "req",
        "-x509",
        "-newkey",
        "rsa:2048",
        "-nodes",
        "-keyout",
        key.toString,
        "-out",
        crt.toString,
        "-subj",
        subject,
        "-days",
        "1"
      ).redirectErrorStream(true).start()
      p.getInputStream.readAllBytes()
      require(p.waitFor() == 0)
      val in = Files.newInputStream(crt)
      try
        java.security.cert.CertificateFactory
          .getInstance("X.509")
          .generateCertificate(in)
          .asInstanceOf[java.security.cert.X509Certificate]
      finally in.close()
    }.toOption

  private def verdict(
      policy: Option[(String, Option[String])],
      cert: Option[java.security.cert.X509Certificate],
      method: String
  ): Option[String] =
    AuthInterceptor.decide(policy, cert, method) match
      case AuthInterceptor.Decision.Allow(_, _)    => None
      case AuthInterceptor.Decision.Refuse(_, why) => Some(why)

  private def policyChecks(): Unit =
    val pol = Some((testPolicy, Some("")))
    check(
      "the policy parses",
      Policy
        .parse(testPolicy)
        .exists(p => p.defaultRole == "admin" && p.roles.size == 3)
    )
    check(
      "a policy with no default_role, an unknown operation, no operations or a stray line is refused",
      List(
        "role viewer facts\n",
        "default_role admin\nrole v nonsense\n",
        "default_role admin\nrole v\n",
        "default_role admin\nwhat is this\n",
        "default_role Admin\nrole admin all\n",
        ""
      ).forall(t => Policy.parse(t).isLeft)
    )
    check(
      "a node with no policy allows everything, certificate or not",
      verdict(None, None, "ExecuteCommand").isEmpty
    )
    check(
      "an unparseable policy refuses every call",
      verdict(Some(("rubbish\n", Some(""))), None, "GatherFacts")
        .exists(_.contains("cannot be read"))
    )
    check(
      "a call with no certificate has no role and is refused",
      verdict(pol, None, "GatherFacts").exists(
        _.contains("no client certificate")
      )
    )
    if !opensslInstalled then
      println("openssl is not installed: skipped the certificate cases")
    else
      val dir = Files.createTempDirectory("agent-policy-check")
      val viewer = certFor(dir, "/CN=alice/OU=viewer")
      val deployer = certFor(dir, "/CN=bob/OU=deployer")
      val admin = certFor(dir, "/CN=carol/OU=admin")
      val orch = certFor(dir, "/CN=orphera-orchestrator@scala0")
      val stranger = certFor(dir, "/CN=dave/OU=auditor")
      val badOu = certFor(dir, "/CN=mallory/OU=Not A Role")
      check(
        "the certificates for the cases were made",
        List(viewer, deployer, admin, orch, stranger, badOu).forall(_.isDefined)
      )
      check(
        "a viewer may read",
        verdict(pol, viewer, "GatherFacts").isEmpty
      )
      check(
        "a viewer may not run, and is told the operation",
        verdict(pol, viewer, "ExecuteCommand").exists(w =>
          w.contains("ExecuteCommand") && w.contains("operation run")
        )
      )
      check(
        "a viewer may not copy",
        verdict(pol, viewer, "CopyFile").isDefined
      )
      check(
        "a deployer may copy, check a file and install, but not reboot",
        verdict(pol, deployer, "CopyFile").isEmpty &&
          verdict(pol, deployer, "CheckFile").isEmpty &&
          verdict(pol, deployer, "Install").isEmpty &&
          verdict(pol, deployer, "TriggerReboot").isDefined
      )
      check(
        "an admin may make any call, one no operation lists too",
        verdict(pol, admin, "ExecuteCommand").isEmpty &&
          verdict(pol, admin, "SomethingNew").isEmpty
      )
      check(
        "another role may not make a call no operation lists",
        verdict(pol, deployer, "SomethingNew").exists(
          _.contains("operation (none)")
        )
      )
      check(
        "the orchestrator's own certificate has the default role",
        verdict(pol, orch, "ExecuteCommand").isEmpty
      )
      check(
        "a role the policy does not list is refused",
        verdict(pol, stranger, "GatherFacts")
          .exists(_.contains("not in this node's access policy"))
      )
      check(
        "an OU that is no valid role is refused, not given the default",
        verdict(pol, badOu, "GatherFacts")
          .exists(_.contains("no valid operator and role"))
      )
      val serial = admin.map(c => Policy.serialOf(c)).getOrElse("")
      check(
        "a revoked serial is refused",
        verdict(
          Some((testPolicy, Some(s"# gone\n$serial\n"))),
          admin,
          "GatherFacts"
        ).exists(_.contains("revoked"))
      )
      check(
        "a revoked serial in upper case with a 0x prefix is refused too",
        verdict(
          Some((testPolicy, Some(s"0x${serial.toUpperCase}\n"))),
          admin,
          "GatherFacts"
        ).exists(_.contains("revoked"))
      )
      check(
        "another serial is not revoked",
        verdict(Some((testPolicy, Some("1\n"))), admin, "GatherFacts").isEmpty
      )
      // The files, as the interceptor reads them
      val policyFile = dir.resolve("policy")
      val revokedFile = dir.resolve("revoked")
      check(
        "no policy file: no policy",
        AuthInterceptor.readPolicy(policyFile, revokedFile).isEmpty
      )
      Files.writeString(policyFile, testPolicy)
      check(
        "a policy file without a revoked file reads with an empty list",
        AuthInterceptor
          .readPolicy(policyFile, revokedFile)
          .contains((testPolicy, Some("")))
      )
      Files.writeString(revokedFile, "5\n")
      check(
        "and with one",
        AuthInterceptor
          .readPolicy(policyFile, revokedFile)
          .contains((testPolicy, Some("5\n")))
      )
      List("k.pem", "c.pem", "policy", "revoked").foreach(f =>
        Files.deleteIfExists(dir.resolve(f))
      )
      Files.deleteIfExists(dir)

  // Kerberos (K4): the same cases as the Go agent's krb_policy_test.go.
  private val krbPolicy =
    testPolicy +
      """kerberos_realm R.COM
        |kerberos_mode accept
        |kerberos_group orphera-viewers viewer
        |kerberos_group orphera-deployers deployer
        |kerberos_group orphera-deployers viewer
        |kerberos_group orphera-admins admin
        |""".stripMargin

  private def krbToken(payload: List[Int]): Array[Byte] =
    val oid =
      List(0x06, 0x09, 0x2a, 0x86, 0x48, 0x86, 0xf7, 0x12, 0x01, 0x02, 0x02)
    val body = oid ++ List(0x01, 0x00) ++ payload
    (0x60 :: body.length :: body).map(_.toByte).toArray

  private final class StubVerifier(answer: Either[String, String])
      extends TicketVerifier:
    var asked = 0
    def verify(token: Array[Byte]): Either[String, String] =
      asked += 1
      answer

  private def kerberosChecks(): Unit =
    val parsed = Policy.parse(krbPolicy)
    check(
      "a policy with Kerberos lines parses (mode, realm, groups with several roles)",
      parsed.exists(p =>
        p.krbMode == "accept" && p.krbRealm == "R.COM" &&
          p.krbGroups("orphera-deployers") == List("deployer", "viewer") &&
          p.usesKerberos
      ),
      parsed.toString
    )
    check(
      "a policy without Kerberos lines does not use it",
      Policy.parse(testPolicy).exists(!_.usesKerberos)
    )
    check(
      "bad Kerberos lines are refused: group for an undefined role, mode with no realm or no group, odd mode or realm",
      List(
        testPolicy + "kerberos_group g nosuch\n",
        testPolicy + "kerberos_mode accept\nkerberos_group g viewer\n",
        testPolicy + "kerberos_realm R.COM\nkerberos_mode required\n",
        testPolicy + "kerberos_mode maybe\n",
        testPolicy + "kerberos_realm r.com\n"
      ).forall(t => Policy.parse(t).isLeft)
    )
    check(
      "the roles of groups: sorted, each once",
      parsed.exists(
        _.rolesForGroups(List("orphera-admins", "orphera-deployers", "x")) ==
          List("admin", "deployer", "viewer")
      )
    )

    // Tokens and principals
    check(
      "a GSS-API Kerberos token is recognised, anything else is not",
      Kerberos.isKrb5Token(krbToken(List(1, 2, 3, 4))) &&
        !Kerberos.isKrb5Token(Array[Byte](1, 2, 3)) &&
        !Kerberos.isKrb5Token(krbToken(List(1)).dropRight(1)) &&
        !Kerberos.isKrb5Token(
          krbToken(List(1, 2)).updated(3, 0x07.toByte)
        )
    )
    check(
      "a principal of the realm gives its account name; another realm, an instance or an odd name does not",
      Kerberos.userOf("alice@R.COM", "R.COM") == Right("alice") &&
        Kerberos.userOf("alice@OTHER.COM", "R.COM").isLeft &&
        Kerberos.userOf("alice/admin@R.COM", "R.COM").isLeft &&
        Kerberos.userOf("-x@R.COM", "R.COM").isLeft &&
        Kerberos.userOf("Alice@R.COM", "R.COM").isLeft
    )
    var runs = 0
    var clock = 0L
    val lookup = new Kerberos.GroupLookup(
      { u =>
        runs += 1
        Right(List(u, "staff"))
      },
      60000L,
      () => clock
    )
    check(
      "groups are looked up once a minute, not for every call, and only for a plain name",
      lookup.of("alice") == Right(List("alice", "staff")) && {
        clock = 59000L
        lookup.of("alice").isRight && runs == 1
      } && {
        clock = 61000L
        lookup.of("alice").isRight && runs == 2
      } && lookup.of("a b").isLeft && lookup.of("-x").isLeft && runs == 2
    )
    def krb(answer: Either[String, String], groups: List[String]) =
      new Kerberos(
        "R.COM",
        new StubVerifier(answer),
        new Kerberos.GroupLookup(_ => Right(groups))
      )
    val good64 =
      java.util.Base64.getEncoder.encodeToString(krbToken(List(1, 2, 3, 4)))
    check(
      "a call with no ticket has no identity",
      krb(Right("alice@R.COM"), Nil).identify(None) == Right(None)
    )
    check(
      "a good ticket names the principal, the user and the groups",
      krb(Right("alice@R.COM"), List("orphera-viewers"))
        .identify(Some(good64)) ==
        Right(
          Some(KrbIdentity("alice@R.COM", "alice", List("orphera-viewers")))
        )
    )
    check(
      "a ticket that is not base64, not a token, not verified or of another realm is not accepted",
      krb(Right("alice@R.COM"), Nil).identify(Some("!!!")).isLeft &&
        krb(Right("alice@R.COM"), Nil)
          .identify(Some("AAAA"))
          .isLeft &&
        krb(Left("replay"), Nil)
          .identify(Some(good64))
          .left
          .exists(_.contains("replay")) &&
        krb(Right("alice@OTHER.COM"), Nil).identify(Some(good64)).isLeft
    )
    check(
      "the verifier is not asked about a call with no ticket or a bad token", {
        val v = new StubVerifier(Right("alice@R.COM"))
        val k =
          new Kerberos("R.COM", v, new Kerberos.GroupLookup(_ => Right(Nil)))
        val _ = (k.identify(None), k.identify(Some("AAAA")))
        v.asked == 0
      }
    )
    check(
      "the identity reads as krb=principal groups=a,b",
      KrbIdentity("alice@R.COM", "alice", List("a", "b")).describe ==
        "krb=alice@R.COM groups=a,b"
    )

    // The environment
    def env(pairs: (String, String)*): String => Option[String] =
      pairs.toMap.get
    check(
      "Kerberos is off with no ORPHERA_KERBEROS, and is an error with a bad value, no realm or an unreadable keytab",
      Kerberos.fromEnv(env()) == Right(None) &&
        Kerberos.fromEnv(env("ORPHERA_KERBEROS" -> "")) == Right(None) &&
        Kerberos.fromEnv(env("ORPHERA_KERBEROS" -> "yes")).isLeft &&
        Kerberos
          .fromEnv(env("ORPHERA_KERBEROS" -> "on"))
          .left
          .exists(_.contains("ORPHERA_KERBEROS_REALM")) &&
        Kerberos
          .fromEnv(
            env(
              "ORPHERA_KERBEROS" -> "on",
              "ORPHERA_KERBEROS_REALM" -> "R.COM",
              "ORPHERA_KEYTAB" -> "/nonexistent/keytab"
            )
          )
          .left
          .exists(_.contains("cannot read the keytab"))
    )
    val someKrb = Some(krb(Right("alice@R.COM"), Nil))
    check(
      "the agent does not start when the policy uses Kerberos and the agent does not, or is for another realm",
      Kerberos
        .policyProblem(Some(krbPolicy), None)
        .exists(_.contains("ORPHERA_KERBEROS is not on")) &&
        Kerberos
          .policyProblem(
            Some(krbPolicy),
            Some(
              new Kerberos(
                "OTHER.COM",
                new StubVerifier(Left("x")),
                new Kerberos.GroupLookup(_ => Right(Nil))
              )
            )
          )
          .exists(_.contains("OTHER.COM")) &&
        Kerberos.policyProblem(Some(krbPolicy), someKrb).isEmpty &&
        Kerberos.policyProblem(Some(testPolicy), None).isEmpty &&
        Kerberos.policyProblem(None, None).isEmpty &&
        Kerberos
          .policyProblem(
            Some(
              krbPolicy.replace("kerberos_mode accept", "kerberos_mode off")
            ),
            None
          )
          .isEmpty
    )

    // What the caller is told about itself (orphera whoami)
    check(
      "the text for whoami is the log line's words, allowed or refused",
      AuthInterceptor.whoText(
        AuthInterceptor.Decision.Allow("krb=a@R.COM as viewer")
      ) == "krb=a@R.COM as viewer allowed" &&
        AuthInterceptor.whoText(
          AuthInterceptor.Decision.Refuse("x", "no role")
        ) == "x REFUSED: no role"
    )
    check(
      "the text for whoami is printable ASCII and at most 1000 characters",
      AuthInterceptor
        .whoText(AuthInterceptor.Decision.Allow("J\u00fcrgen\t\n"))
        .forall(c => c >= ' ' && c <= '~') &&
        AuthInterceptor
          .whoText(AuthInterceptor.Decision.Refuse("x", "y" * 5000))
          .length == 1000
    )

    // The decision, for a caller with a certificate and a ticket
    if !opensslInstalled then
      println("openssl is not installed: skipped the Kerberos decision cases")
    else
      val dir = Files.createTempDirectory("agent-krb-check")
      val orch = certFor(dir, "/CN=orphera-orchestrator@scala0")
      val viewerCert = certFor(dir, "/CN=alice/OU=viewer")
      check(
        "the certificates for the Kerberos cases were made",
        orch.isDefined && viewerCert.isDefined
      )
      def ident(user: String, groups: String*) =
        Some(
          KrbIdentity(s"$user@R.COM", user, groups.toList)
        )
      def caller(
          cert: Option[java.security.cert.X509Certificate],
          krbId: Option[KrbIdentity] = None,
          err: Option[String] = None,
          seen: Boolean = true
      ) = AuthInterceptor.Caller(cert, krbId, err, seen)
      def decide(
          policy: String,
          c: AuthInterceptor.Caller,
          method: String,
          revoked: String = ""
      ) =
        AuthInterceptor.decideCaller(Some((policy, Some(revoked))), c, method)
      def allowed(d: AuthInterceptor.Decision) = d match
        case AuthInterceptor.Decision.Allow(_, _) => true
        case _                                    => false
      def why(d: AuthInterceptor.Decision) = d match
        case AuthInterceptor.Decision.Refuse(_, w) => w
        case _                                     => ""
      def roles(d: AuthInterceptor.Decision) = d match
        case AuthInterceptor.Decision.Allow(_, r) => r
        case _                                    => None
      val viewer = ident("ktest", "ktest", "orphera-viewers")
      check(
        "accept: a ticket's groups give the role, not the certificate's (an admin certificate with a viewer ticket is a viewer)",
        allowed(decide(krbPolicy, caller(orch, viewer), "GatherFacts")) &&
          why(decide(krbPolicy, caller(orch, viewer), "ExecuteCommand"))
            .contains("role 'viewer'") &&
          roles(decide(krbPolicy, caller(orch, viewer), "GatherFacts"))
            .contains("viewer")
      )
      check(
        "a caller in two groups holds both roles, and may do what either may", {
          val d = decide(
            krbPolicy,
            caller(orch, ident("bob", "orphera-deployers")),
            "CopyFile"
          )
          allowed(d) && roles(d).contains("deployer,viewer")
        } &&
          !allowed(
            decide(
              krbPolicy,
              caller(orch, ident("bob", "orphera-deployers")),
              "TriggerReboot"
            )
          )
      )
      check(
        "accept: a call with no ticket keeps the certificate's role",
        allowed(decide(krbPolicy, caller(orch), "ExecuteCommand")) &&
          !allowed(decide(krbPolicy, caller(viewerCert), "ExecuteCommand"))
      )
      check(
        "a ticket that was sent and not accepted is refused, even with an admin certificate",
        why(
          decide(
            krbPolicy,
            caller(orch, None, Some("ticket not accepted: replay")),
            "GatherFacts"
          )
        ).contains("not accepted")
      )
      check(
        "a ticket for a user in no listed group is refused and the groups named",
        why(
          decide(krbPolicy, caller(orch, ident("eve", "staff")), "GatherFacts")
        ).contains("eve has no role") &&
          why(
            decide(
              krbPolicy,
              caller(orch, ident("eve", "staff")),
              "GatherFacts"
            )
          ).contains("orphera-viewers")
      )
      check(
        "a principal of another realm is refused",
        why(
          decide(
            krbPolicy,
            caller(
              orch,
              Some(
                KrbIdentity("ktest@OTHER.COM", "ktest", List("orphera-admins"))
              )
            ),
            "GatherFacts"
          )
        ).contains("not in the policy's realm")
      )
      check(
        "required: a call with no ticket is refused, the certificate's role is not used",
        why(
          decide(
            krbPolicy.replace("kerberos_mode accept", "kerberos_mode required"),
            caller(orch),
            "GatherFacts"
          )
        ).contains("requires a Kerberos ticket")
      )
      check(
        "a policy that uses Kerberos on an agent that does not check tickets refuses every call",
        why(
          decide(krbPolicy, caller(orch, seen = false), "GatherFacts")
        ).contains("does not check tickets")
      )
      check(
        "mode off: the ticket decides nothing, the certificate's role does", {
          val off =
            krbPolicy.replace("kerberos_mode accept", "kerberos_mode off")
          allowed(decide(off, caller(orch, viewer), "ExecuteCommand"))
        }
      )
      check(
        "a revoked principal is refused (case does not matter)",
        why(
          decide(
            krbPolicy,
            caller(orch, ident("ktest", "orphera-admins")),
            "GatherFacts",
            "# gone\nKtest@R.COM\n"
          )
        ).contains("has been revoked")
      )
      check(
        "the caller is named with the principal and groups in the log",
        caller(orch, viewer).who
          .contains("krb=ktest@R.COM groups=ktest,orphera-viewers") &&
          caller(orch, None, Some("replay")).who.contains(
            "krb=REJECTED(replay)"
          )
      )
      List("k.pem", "c.pem").foreach(f => Files.deleteIfExists(dir.resolve(f)))
      Files.deleteIfExists(dir)

  private def opensslInstalled: Boolean =
    scala.util
      .Try {
        val p = new ProcessBuilder("openssl", "version")
          .redirectErrorStream(true)
          .start()
        p.getInputStream.readAllBytes()
        p.waitFor() == 0
      }
      .getOrElse(false)

  def main(args: Array[String]): Unit =
    check(
      "a call with no TLS session is logged as having no client certificate",
      AuthInterceptor.callerOf(io.grpc.Attributes.EMPTY) ==
        "no client certificate"
    )

    policyChecks()
    kerberosChecks()

    val dir = Files.createTempDirectory("agent-guard-check")
    val marker = dir.resolve("never-reboot")
    val env = Map(NeverReboot.EnvVar -> marker.toString)

    check(
      "the marker defaults to /etc/orphera-agent/never-reboot",
      NeverReboot
        .markerPath(Map.empty)
        .toString == "/etc/orphera-agent/never-reboot"
    )
    check(
      "ORPHERA_NEVER_REBOOT_FILE overrides the marker path",
      NeverReboot.markerPath(env) == marker
    )
    check(
      "no marker file: the host is not protected",
      !NeverReboot.isProtected(marker)
    )

    Files.createFile(marker)
    check("a marker file protects the host", NeverReboot.isProtected(marker))

    val reboot = Rebooter.trigger(RebootRequest(0), env).attempt.unsafeRunSync()
    check(
      "the agent refuses a reboot on a protected host (FAILED_PRECONDITION)",
      reboot.left.exists(failedPrecondition),
      reboot.toString
    )
    check(
      "the refusal names the marker and says how to lift it",
      reboot.left.exists(e =>
        e.getMessage.contains(marker.toString) && e.getMessage.contains(
          "never-reboot"
        )
      ),
      reboot.toString
    )

    val shutdown =
      Shutdowner.trigger(ShutdownRequest(0), env).attempt.unsafeRunSync()
    check(
      "the agent refuses a power off on a protected host (FAILED_PRECONDITION)",
      shutdown.left.exists(failedPrecondition),
      shutdown.toString
    )
    check(
      "the power-off refusal says so",
      shutdown.left.exists(_.getMessage.contains("power off")),
      shutdown.toString
    )

    Files.delete(marker)
    check(
      "removing the marker lifts the protection",
      !NeverReboot.isProtected(marker)
    )
    Files.delete(dir)

    protectedPathChecks()

    if failures > 0 then
      println(s"$failures check(s) failed")
      sys.exit(1)
    else println(s"AgentGuardCheck: all $passes checks passed")

  /** copy and fetch refuse the agent's own directory (ProtectedPaths). */
  private def protectedPathChecks(): Unit =
    val base = Files.createTempDirectory("orphera-protected")
    val prot = base.resolve("orphera-agent")
    Files.createDirectories(prot.resolve("tls"))
    Files.writeString(prot.resolve("agent.env"), "ORPHERA_TOKEN=x\n")
    val link = base.resolve("link")
    Files.createSymbolicLink(link, prot)
    def p(path: java.nio.file.Path): Boolean =
      ProtectedPaths.isProtected(path.toString, prot)

    check("the token file is protected", p(prot.resolve("agent.env")))
    check("the directory itself is protected", p(prot))
    check(
      "a file that does not exist yet in it is protected",
      p(prot.resolve("tls/server.key"))
    )
    check(
      "a path with .. into it is protected",
      p(base.resolve("other/../orphera-agent/agent.env"))
    )
    check(
      "a path through a symbolic link to it is protected",
      p(link.resolve("agent.env"))
    )
    check(
      "a new file through a symbolic link is protected",
      p(link.resolve("tls/new.crt"))
    )
    check(
      "a directory whose name only starts the same is not",
      !p(base.resolve("orphera-agent-other/x"))
    )
    check("another file is not protected", !p(base.resolve("elsewhere.txt")))
    check(
      "the real agent directory is refused, with the reason",
      ProtectedPaths
        .refusal("/etc/orphera-agent/agent.env")
        .exists(_.contains("token")) &&
        ProtectedPaths.refusal("/etc/motd").isEmpty
    )

    val fetched = FileTransfer
      .send(FetchFile("/etc/orphera-agent/agent.env"))
      .compile
      .toList
      .unsafeRunSync()
    check(
      "fetch of the token file sends only a refusal",
      fetched
        .map(_.payload.error)
        .flatten
        .exists(_.startsWith("Refused")) && fetched.length == 1,
      fetched.toString
    )
    val checked = FileTransfer
      .check(FileCheck("/etc/orphera-agent/agent.env", "x"))
      .unsafeRunSync()
    check(
      "the check before a copy says nothing about a protected file",
      checked.needsCopy && checked.reason == "protected path",
      checked.toString
    )
