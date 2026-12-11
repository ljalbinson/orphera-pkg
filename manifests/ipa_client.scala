// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// FreeIPA clients: the Rocky nodes in IPA_CLIENTS (default kf0) and the Ubuntu nodes in IPA_UBUNTU_CLIENTS (default
// tst49). A client gets its users, groups and sudo rules from FreeIPA through SSSD, logs in with Kerberos or a
// password, and has a home directory made at the first login. Run ipa_server.scala first, and ipa_replica.scala
// before it, so that the client knows both servers and keeps working when one is down.
//
// What it makes on each client:
//   - the package ipa-client on Rocky (and oddjob-mkhomedir), freeipa-client on Ubuntu
//   - ipa-client-install --unattended --mkhomedir with every server named (once: skipped when the node is enrolled
//     in the realm and the KDC accepts its host key; a node enrolled to an earlier install of the servers is
//     unenrolled first). It sets up SSSD, Kerberos, the host's keytab and chrony against the servers. The node's host name
//     in the installer is <name>.<domain>
//   - the service sssd, enabled and running
// Nodes in the other networks reach the servers by name, which has to resolve there too.
//
// The secret is the server's (ipa/admin): see ipa_server.scala. It goes on the command line of the installer.
//
//   orphera apply manifests/ipa_client.scala --check
//   orphera apply manifests/ipa_client.scala        # a second run changes nothing
//
// Test with manifests/test_ipa.sh. Not compiled or run where this was written; the Ubuntu package name is from
// the Ubuntu archive (24.04: freeipa-client), not confirmed on tst49.
//
// Settings: config/ipa-site.env (the file IPA_SITE names), or the same names in the environment, which win:
// IPA_SERVER, IPA_REPLICAS, IPA_CLIENTS, IPA_UBUNTU_CLIENTS, IPA_DOMAIN, IPA_REALM, IPA_SECRET_PREFIX.
object ipa_client extends OrpheraApply:
  import Resources.*

  private val site = SiteFile.load("ipa-site.env", "IPA_SITE")
  private def env(key: String, default: String): String =
    sys.env
      .get(key)
      .map(_.trim)
      .filter(_.nonEmpty)
      .orElse(site.get(key).map(_.trim).filter(_.nonEmpty))
      .getOrElse(default)
  private def list(key: String, default: String): List[String] =
    env(key, default).split("[ ,]+").toList.filter(_.nonEmpty)

  private val server = env("IPA_SERVER", "ipa0")
  private val replicas = list("IPA_REPLICAS", "ipa1")
  private val rockyClients = list("IPA_CLIENTS", "kf0")
  private val ubuntuClients = list("IPA_UBUNTU_CLIENTS", "tst49")
  private val domain = env("IPA_DOMAIN", "ljalbinson.com")
  private val realm = env("IPA_REALM", domain.toUpperCase)
  private val secretPrefix = env("IPA_SECRET_PREFIX", "ipa")
  require(
    domain.matches("[a-z0-9]([a-z0-9.-]*[a-z0-9])?"),
    s"IPA_DOMAIN must be a DNS domain in lower case, not '$domain'"
  )
  require(
    realm.matches("[A-Z0-9]([A-Z0-9.-]*[A-Z0-9])?"),
    s"IPA_REALM must be a Kerberos realm in capitals, not '$realm'"
  )
  require(
    rockyClients.forall(c => !ubuntuClients.contains(c)),
    "a node is in both IPA_CLIENTS and IPA_UBUNTU_CLIENTS"
  )

  override def nodes: List[String] = rockyClients ++ ubuntuClients

  private val adminPassword =
    val s = Secrets.secret(s"$secretPrefix/admin")
    require(
      s.reveal.matches("[A-Za-z0-9_.-]{8,}"),
      s"the secret $secretPrefix/admin must be at least 8 characters of letters, digits, _ . -"
    )
    s

  // Exit 0 when the node is enrolled in this realm and the KDC accepts its host
  // key. A node enrolled to an earlier install of the servers (rebuilt since)
  // has the files but a key the KDC does not know, and is enrolled again.
  private def enrolledHere(fqdn: String): String =
    s"""c=/tmp/orphera-ipa-check.$$$$; grep -qx 'realm = $realm' /etc/ipa/default.conf 2>/dev/null && kinit -k -c $$c host/$fqdn >/dev/null 2>&1; r=$$?; kdestroy -c $$c 2>/dev/null; exit $$r"""

  // Put before ipa-client-install: a node enrolled to another install (another
  // realm, or a host key the KDC does not know) is unenrolled first; when the
  // key cannot be checked for any other reason (the KDC down) it stops instead.
  private def unenrolStale(fqdn: String): String =
    s"""if [ -f /etc/ipa/default.conf ]; then
       |  c=/tmp/orphera-ipa-check.$$$$
       |  if grep -qx 'realm = $realm' /etc/ipa/default.conf; then
       |    why=$$(kinit -k -c $$c host/$fqdn 2>&1); kdestroy -c $$c 2>/dev/null
       |    case "$$why" in
       |      *"not found in Kerberos database"*|*"Preauthentication failed"*|*"Password incorrect"*|*"No key table entry"*) ;;
       |      *) echo "enrolled in $realm, but the host key could not be checked: $$why" >&2; exit 1 ;;
       |    esac
       |  else why="enrolled in another realm"; fi
       |  echo "enrolled to another FreeIPA install ($$why): unenrolling first" >&2
       |  ipa-client-install --uninstall --unattended || exit 1
       |fi
       |""".stripMargin

  def describe(target: Node): List[ApplyResource] =
    val node = target.name
    val fqdn = s"$node.$domain"
    val servers =
      (server :: replicas).map(s => s"--server=$s.$domain").mkString(" ")
    val ubuntu = ubuntuClients.contains(node)

    val packages =
      // apt's index can name versions the archive has since replaced (404):
      // refresh it first, as dnf does by itself.
      if ubuntu then List(pkg("freeipa-client", updateCache = true))
      else List(pkg("ipa-client"), pkg("oddjob-mkhomedir"))
    val dns = command(
      "check that DNS knows the servers by name",
      s"""getent hosts $server.$domain >/dev/null || { echo "$server.$domain does not resolve from this node" >&2; exit 1; }""",
      unless = enrolledHere(fqdn),
      timeout = 60
    )
    val enrol = command(
      "make the node a FreeIPA client",
      unenrolStale(fqdn) +
        s"ipa-client-install --unattended --domain=$domain --realm=$realm $servers --hostname=$fqdn " +
        s"--principal=admin --password='${adminPassword.reveal}' --mkhomedir --force-join",
      unless = enrolledHere(fqdn),
      timeout = 900
    ).after((dns :: packages)*)
    val sssd = service("sssd").after(enrol)

    packages ++ List(dns, enrol, sssd)
