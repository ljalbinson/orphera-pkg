// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// OpenBao on Rocky 9: bao0, bao1 and bao2 (inventory.yaml, group openbao), one cluster with integrated (raft)
// storage and TLS certificates from the FreeIPA CA. The nodes must be FreeIPA clients first (ipa_client.scala:
// they are in IPA_CLIENTS in config/ipa-site.env), because certmonger asks the IPA CA for the certificate with the
// node's host key.
//
// What it makes on every node:
//   - the upstream RPM at BAO_VERSION, downloaded and checked against BAO_RPM_SHA256 (required), then installed
//   - a certificate for <node>.<domain> from the IPA CA (ipa-getcert, tracked by certmonger, renewed by it; the
//     service is reloaded after a renewal), in /etc/pki/openbao, the key readable by the openbao user only
//   - /etc/openbao/openbao.hcl: raft storage in /var/lib/openbao with retry_join to all three nodes, the TCP listener
//     on 8200 (API) and 8201 (cluster) with that certificate, the UI on
//   - the directory /var/lib/openbao, firewalld 8200-8201, the service openbao, enabled and running
// The nodes start sealed and uninitialised. Then: bao_init.scala (once, on BAO_FIRST: initialises and keeps the
// unseal keys and the root token in the secret store), bao_unseal.scala (unseals every node that is sealed; run it
// again after a node restarts).
//
//   orphera apply manifests/bao_cluster.scala --check
//   orphera apply manifests/bao_cluster.scala
//   orphera apply manifests/bao_cluster.scala        # a second run changes nothing
//   orphera apply manifests/bao_init.scala
//   orphera apply manifests/bao_unseal.scala
//
// A changed configuration is NOT applied by a restart: restarting seals the node and it needs bao_unseal.scala
// again, and a restart of all three at once is an outage. Restart one node at a time (`systemctl restart openbao`
// then bao_unseal.scala), or reload where the setting is one OpenBao reloads (`systemctl reload openbao`: the
// certificate is).
//
// Test with manifests/test_bao.sh. Not compiled or run where this was written. The RPM's file name
// (openbao_<version>_linux_amd64.rpm, confirmed from the 2.7.3 checksums.txt), the unit name (openbao.service), its user (openbao) and the configuration
// path (/etc/openbao/openbao.hcl) are from the project's release configuration, not confirmed on a node.
//
// Settings: config/bao-site.env (the file BAO_SITE names), or the same names in the environment, which win:
// BAO_NODES, BAO_VERSION, BAO_RPM_URL, BAO_RPM_SHA256, BAO_DOMAIN.
object bao_cluster extends OrpheraApply:
  import Resources.*

  private val site = SiteFile.load("bao-site.env", "BAO_SITE")
  private def env(key: String, default: String): String =
    sys.env
      .get(key)
      .map(_.trim)
      .filter(_.nonEmpty)
      .orElse(site.get(key).map(_.trim).filter(_.nonEmpty))
      .getOrElse(default)

  private val allNodes =
    env("BAO_NODES", "bao0 bao1 bao2").split("[ ,]+").toList.filter(_.nonEmpty)
  private val version = env("BAO_VERSION", "2.7.3")
  private val domain = env("BAO_DOMAIN", "ljalbinson.com")
  private val sha256 = env("BAO_RPM_SHA256", "").toLowerCase
  private val rpmUrl = env(
    "BAO_RPM_URL",
    s"https://github.com/openbao/openbao/releases/download/v$version/openbao_${version}_linux_amd64.rpm"
  )
  require(
    version.matches("[0-9]+\\.[0-9]+\\.[0-9]+"),
    s"BAO_VERSION must look like 2.5.3, not '$version'"
  )
  require(
    domain.matches("[a-z0-9]([a-z0-9.-]*[a-z0-9])?"),
    s"BAO_DOMAIN must be a DNS domain in lower case, not '$domain'"
  )
  require(
    sha256.matches("[0-9a-f]{64}"),
    "BAO_RPM_SHA256 must be set to the sha256 of the RPM (config/bao-site.env; the release's checksums.txt has it)"
  )

  private val rpmFile = s"/var/tmp/orphera-bao-$version.rpm"
  private val tlsDir = "/etc/pki/openbao"
  private val dataDir = "/var/lib/openbao"

  override def nodes: List[String] = allNodes

  private def config: String =
    val join = allNodes
      .map(n => s"""  retry_join {
                   |    leader_api_addr = "https://$n.$domain:8200"
                   |    leader_ca_cert_file = "/etc/ipa/ca.crt"
                   |  }""".stripMargin)
      .mkString("\n")
    s"""# Managed by orphera (manifests/bao_cluster.scala): changes made here are undone.
       |ui            = true
       |cluster_name  = "bao"
       |disable_mlock = true
       |api_addr      = "https://{{node_name}}.$domain:8200"
       |cluster_addr  = "https://{{node_name}}.$domain:8201"
       |
       |storage "raft" {
       |  path    = "$dataDir"
       |  node_id = "{{node_name}}"
       |$join
       |}
       |
       |listener "tcp" {
       |  address         = "0.0.0.0:8200"
       |  cluster_address = "0.0.0.0:8201"
       |  tls_cert_file   = "$tlsDir/bao.crt"
       |  tls_key_file    = "$tlsDir/bao.key"
       |  tls_min_version = "tls12"
       |}
       |""".stripMargin

  def describe(target: Node): List[ApplyResource] =
    val node = target.name
    val fqdn = s"$node.$domain"

    val rpm = download(
      s"the OpenBao $version RPM",
      rpmUrl,
      rpmFile,
      sha256 = sha256,
      timeout = 900
    )
    val install = command(
      "install the OpenBao RPM",
      s"dnf install -y $rpmFile",
      unless = s"bao version 2>/dev/null | grep -q ' v$version '",
      timeout = 600
    ).after(rpm)
    // The package makes the openbao user and /etc/openbao. The certificate and key are in /etc/pki/openbao, which
    // SELinux labels cert_t (as the rest of /etc/pki), so that certmonger, which is confined, may write them: in
    // /etc/openbao it was refused (status NEED_KEY_GEN_PERMS).
    val tls = directory(tlsDir, "0750", "root", "openbao").after(install)
    val data = directory(dataDir, "0750", "openbao", "openbao").after(install)
    // certmonger asks the IPA CA with the node's host key; -w waits until the certificate is issued.
    val cert = command(
      s"get a certificate for $fqdn from the FreeIPA CA",
      // Any earlier, failed request of that name is dropped first; on a failure certmonger's reason is printed.
      s"getcert stop-tracking -i openbao >/dev/null 2>&1; " +
        s"ipa-getcert request -w -f $tlsDir/bao.crt -k $tlsDir/bao.key -K host/$fqdn -D $fqdn " +
        "-O root -o openbao -m 0640 -M 0644 -C 'systemctl reload openbao' -I openbao || " +
        "{ getcert list -i openbao 2>&1 | grep -E 'status:|ca-error:' >&2; getcert stop-tracking -i openbao >/dev/null 2>&1; exit 1; }",
      unless =
        s"getcert list -f $tlsDir/bao.crt 2>/dev/null | grep -q 'status: MONITORING'",
      timeout = 300
    ).after(tls)
    val conf = fileTemplate(
      "/etc/openbao/openbao.hcl",
      config,
      mode = "0640",
      owner = "root",
      group = "openbao"
    ).after(install)
    val ports = command(
      "open the OpenBao ports in firewalld",
      "firewall-cmd -q --permanent --add-port=8200-8201/tcp && firewall-cmd -q --reload",
      unless =
        "! systemctl is-active -q firewalld || firewall-cmd --permanent --query-port=8200-8201/tcp >/dev/null 2>&1",
      timeout = 60
    )
    val svc = service("openbao").after(install, data, cert, conf, ports)

    List(rpm, install, tls, data, cert, conf, ports, svc)
