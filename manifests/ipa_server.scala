// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// The first FreeIPA server on Rocky 9: ipa0 (inventory.yaml, group ipa). FreeIPA is the directory server (389-ds),
// Kerberos, a certificate authority (Dogtag), and the web interface and `ipa` command, in one install. DNS is not
// part of it: the names come from the lab's own DNS. A replica is made by ipa_replica.scala and the machines that
// use it by ipa_client.scala.
//
// What it makes:
//   - the host name set to the full name (ipa0.<domain>), after a check that DNS gives that name this node's
//     address and the address that name back (forward and reverse: the installer needs both)
//   - the package ipa-server
//   - firewalld: the services freeipa-ldap, freeipa-ldaps, freeipa-replication, http, https, kerberos, kpasswd, ntp
//   - ipa-server-install --unattended (once: it is skipped when the directory server instance of the realm is
//     already there), with the CA, and the services of the `ipa` unit enabled and running
//
// Secrets (made on first use in the secret store, `orphera secrets init`): ipa/admin, the password of the IPA
// administrator admin, and ipa/dirsrv, the Directory Manager's (the prefix ipa can be changed with
// IPA_SECRET_PREFIX). Neither appears in a plan or a diff. The installer takes both on its command line, so they
// are visible in the process list of the node for the minutes the install takes: a lab, not a model for production.
//
//   orphera apply manifests/ipa_server.scala --check
//   orphera apply manifests/ipa_server.scala        # the first install of server and replica took about 40 minutes together on the lab; a second run changes nothing
//   orphera apply manifests/ipa_replica.scala
//   orphera apply manifests/ipa_client.scala
//
// Test with manifests/test_ipa.sh. Not compiled or run where this was written; the installer options and the
// firewalld service names are from the FreeIPA and RHEL 9 documentation, not confirmed on a node.
//
// Settings: config/ipa-site.env (the file IPA_SITE names), or the same names in the environment, which win:
// IPA_SERVER (default ipa0), IPA_DOMAIN (default ljalbinson.com), IPA_REALM (default the domain in capitals),
// IPA_SECRET_PREFIX (default ipa).
object ipa_server extends OrpheraApply:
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

  override def nodes: List[String] = List(server)

  // The passwords go into a shell command between single quotes: only characters that need no escaping.
  private def plain(name: String): Secret =
    val s = Secrets.secret(name)
    require(
      s.reveal.matches("[A-Za-z0-9_.-]{8,}"),
      s"the secret $name must be at least 8 characters of letters, digits, _ . -"
    )
    s
  private val adminPassword = plain(s"$secretPrefix/admin")
  private val dirsrvPassword = plain(s"$secretPrefix/dirsrv")

  private def nodeVar(node: String, key: String): String =
    Inventory.varsFor(node).getOrElse(key, "").trim

  def describe(target: Node): List[ApplyResource] =
    val ip = nodeVar(server, "cluster_ip")
    require(ip.nonEmpty, s"$server needs a cluster_ip in inventory.yaml")
    val fqdn = s"$server.$domain"
    // Where the directory server instance of the realm lives: its presence says the install was done.
    val instance = s"/etc/dirsrv/slapd-${realm.replace('.', '-')}"

    val hostName = command(
      "set the host name to the full name",
      s"hostnamectl set-hostname $fqdn",
      unless = s"""[ "$$(hostnamectl --static)" = "$fqdn" ]""",
      timeout = 60
    )
    val dns = command(
      "check that DNS knows this node by its full name",
      s"""getent ahostsv4 $fqdn | awk '{print $$1}' | grep -qx $ip || { echo "$fqdn does not resolve to $ip: add it to DNS" >&2; exit 1; }
         |getent hosts $ip | grep -qw $fqdn || { echo "$ip does not resolve back to $fqdn: add the reverse record to DNS" >&2; exit 1; }""".stripMargin,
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
    val install = command(
      "install the FreeIPA server",
      s"ipa-server-install --unattended --realm=$realm --domain=$domain --hostname=$fqdn --ip-address=$ip " +
        s"--ds-password='${dirsrvPassword.reveal}' --admin-password='${adminPassword.reveal}' --mkhomedir",
      unless = s"test -d $instance",
      timeout = 1800
    ).after(dns, ipaPkg, ports)
    val running = service("ipa").after(install)

    List(hostName, dns, ipaPkg, ports, install, running)
