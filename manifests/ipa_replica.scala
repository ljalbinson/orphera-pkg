// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// A FreeIPA replica on Rocky 9: ipa1 (inventory.yaml, group ipa), of the server ipa_server.scala made. A replica
// holds a full copy of the directory and the CA, answers the same requests, and takes over when the server is
// down. Run ipa_server.scala first.
//
// What it makes on each replica:
//   - the host name set to the full name, after a check that DNS gives it this node's address and back, and that
//     it finds the server by name
//   - the package ipa-server and the firewalld services (as on the server)
//   - ipa-client-install, which makes the node a client of the server (a replica is first a client), and then
//     ipa-replica-install --setup-ca, each once: the first is skipped when the node is enrolled in the realm and
//     the KDC accepts its host key (a node enrolled to an earlier install is unenrolled first), both when the
//     directory server instance of the realm is there
//   - the services of the `ipa` unit enabled and running
//
// The secrets are the server's (ipa/admin): see ipa_server.scala. They go on the command line of the installers, as
// there. When it is done, the replication can be seen with `ipa-replica-manage list` on either server.
//
//   orphera apply manifests/ipa_replica.scala --check
//   orphera apply manifests/ipa_replica.scala       # see ipa_server.scala for the time; a second run changes nothing
//
// Test with manifests/test_ipa.sh. Not compiled or run where this was written.
//
// Settings: config/ipa-site.env (the file IPA_SITE names), or the same names in the environment, which win:
// IPA_SERVER, IPA_REPLICAS (default ipa1), IPA_DOMAIN, IPA_REALM, IPA_SECRET_PREFIX.
object ipa_replica extends OrpheraApply:
  import Resources.*

  private val site = SiteFile.load("ipa-site.env", "IPA_SITE")
  private def env(key: String, default: String): String =
    sys.env
      .get(key)
      .map(_.trim)
      .filter(_.nonEmpty)
      .orElse(site.get(key).map(_.trim).filter(_.nonEmpty))
      .getOrElse(default)

  private val server = env("IPA_SERVER", "ipa0")
  private val replicas =
    env("IPA_REPLICAS", "ipa1").split("[ ,]+").toList.filter(_.nonEmpty)
  private val domain = env("IPA_DOMAIN", "ljalbinson.com")
  private val realm = env("IPA_REALM", domain.toUpperCase)
  private val secretPrefix = env("IPA_SECRET_PREFIX", "ipa")
  require(replicas.nonEmpty, "IPA_REPLICAS is empty")
  require(
    domain.matches("[a-z0-9]([a-z0-9.-]*[a-z0-9])?"),
    s"IPA_DOMAIN must be a DNS domain in lower case, not '$domain'"
  )
  require(
    realm.matches("[A-Z0-9]([A-Z0-9.-]*[A-Z0-9])?"),
    s"IPA_REALM must be a Kerberos realm in capitals, not '$realm'"
  )

  override def nodes: List[String] = replicas

  private val adminPassword =
    val s = Secrets.secret(s"$secretPrefix/admin")
    require(
      s.reveal.matches("[A-Za-z0-9_.-]{8,}"),
      s"the secret $secretPrefix/admin must be at least 8 characters of letters, digits, _ . -"
    )
    s

  private def nodeVar(node: String, key: String): String =
    Inventory.varsFor(node).getOrElse(key, "").trim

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
    val ip = nodeVar(node, "cluster_ip")
    require(ip.nonEmpty, s"$node needs a cluster_ip in inventory.yaml")
    val fqdn = s"$node.$domain"
    val serverFqdn = s"$server.$domain"
    val instance = s"/etc/dirsrv/slapd-${realm.replace('.', '-')}"

    val hostName = command(
      "set the host name to the full name",
      s"hostnamectl set-hostname $fqdn",
      unless = s"""[ "$$(hostnamectl --static)" = "$fqdn" ]""",
      timeout = 60
    )
    val dns = command(
      "check that DNS knows this node and the server by name",
      s"""getent ahostsv4 $fqdn | awk '{print $$1}' | grep -qx $ip || { echo "$fqdn does not resolve to $ip: add it to DNS" >&2; exit 1; }
         |getent hosts $ip | grep -qw $fqdn || { echo "$ip does not resolve back to $fqdn: add the reverse record to DNS" >&2; exit 1; }
         |getent hosts $serverFqdn >/dev/null || { echo "$serverFqdn does not resolve: has ipa_server.scala been applied?" >&2; exit 1; }""".stripMargin,
      unless = s"test -d $instance",
      timeout = 60
    ).after(hostName)
    val ipaPkg = pkg("ipa-server")
    val ports = command(
      "open the FreeIPA ports in firewalld",
      "firewall-cmd -q --permanent --add-service=freeipa-ldap --add-service=freeipa-ldaps --add-service=freeipa-replication --add-service=http --add-service=https --add-service=kerberos --add-service=kpasswd --add-service=ntp && firewall-cmd -q --reload",
      unless =
        "! systemctl is-active -q firewalld || { for s in freeipa-ldap freeipa-ldaps freeipa-replication http https kerberos kpasswd ntp; do firewall-cmd --permanent --query-service=$s || exit 1; done; } >/dev/null 2>&1",
      timeout = 60
    )
    val enrol = command(
      "make the node a client of the server",
      unenrolStale(fqdn) +
        s"ipa-client-install --unattended --domain=$domain --realm=$realm --server=$serverFqdn --hostname=$fqdn " +
        s"--principal=admin --password='${adminPassword.reveal}' --mkhomedir --force-join",
      unless = s"test -d $instance || ( ${enrolledHere(fqdn)} )",
      timeout = 900
    ).after(dns, ipaPkg)
    val install = command(
      "install the FreeIPA replica",
      s"ipa-replica-install --unattended --setup-ca --principal=admin --admin-password='${adminPassword.reveal}' --mkhomedir",
      unless = s"test -d $instance",
      timeout = 1800
    ).after(enrol, ports)
    val running = service("ipa").after(install)

    List(hostName, dns, ipaPkg, ports, enrol, install, running)
