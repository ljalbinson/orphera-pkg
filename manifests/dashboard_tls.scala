// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.ClusterPlaybookDsl.*

// The TLS certificate for the dashboards on tst13 (Horizon and Skyline), from Keystone's test CA. It was the
// first three stages of horizon_single_node.scala when that was a cluster playbook, and stays one: the key is
// made on tst13, the certificate request goes to tst6 and is signed there, and the certificate comes back, and
// a description (`orphera apply`) works on one node and cannot move a file from one node to another.
//
//   orphera cluster-playbook manifests/dashboard_tls.scala
//
// Apply it before horizon_single_node.scala, which checks for the files and fails with a message when they
// are missing. Run again, it changes nothing while the certificate is still good: the key is made once and
// stays; a new certificate is signed only when there is none, it is for another key, does not verify against
// the CA, lacks the name, or expires within 30 days. skyline_single_node.scala makes the same certificate
// with the same steps when it is missing.
//
// Result on tst13, in /etc/orphera/tls: server.key, server.csr, server.crt, ca.crt and server-chain.crt.
//
// Keep `node`, `fqdn` and `nodeIp` in step with horizon_single_node.scala.
object dashboard_tls extends OrpheraClusterPlaybook:

  private val node = "tst13"
  private val fqdn = "tst13.ljalbinson.com"
  private val nodeIp = "10.10.5.25"

  private val ksNode = "tst6"
  private val ksCaDir = "/etc/kolla/keystone-ca"
  private val tlsDir = "/etc/orphera/tls"
  private val signDir = s"$ksCaDir/issued/$node"

  // The key is made once and kept, so the certificate only changes when it has to.
  private val requestPlan: ApplyPlan =
    import Resources.*
    val dir = directory(tlsDir, mode = "0750", owner = "root", group = "root")
    ApplyPlan.orFail(
      "dashboard-tls-request",
      List(
        dir,
        x509Request(
          "make the TLS key and certificate request",
          s"$tlsDir/server.key",
          s"$tlsDir/server.csr",
          fqdn
        ).after(dir)
      )
    )

  // The CA key must be there (keystone_single_node.scala makes it); then the directory for the certificates
  // of this node, readable by root only.
  private val signDirPlan: ApplyPlan =
    import Resources.{directory, requirePaths}
    val caKey = requirePaths(
      s"check that the CA key exists in $ksCaDir",
      List(s"$ksCaDir/ca.key"),
      hint = "keystone_single_node.scala makes it"
    )
    ApplyPlan.orFail(
      "dashboard-tls-signdir",
      List(
        caKey,
        directory(signDir, mode = "0700", owner = "root", group = "root")
          .after(caKey)
      )
    )

  // Signs only when needed: no certificate yet, one for another key, one that does not verify against the CA,
  // lacks a name, or expires within 30 days. The CA certificate is copied beside it.
  private val signPlan: ApplyPlan =
    ApplyPlan.orFail(
      "dashboard-tls-sign",
      List(
        Resources.x509Sign(
          s"sign the certificate for $fqdn with the test CA",
          s"$signDir/server.csr",
          s"$signDir/server.crt",
          s"$ksCaDir/ca.crt",
          s"$ksCaDir/ca.key",
          dnsNames = List(fqdn, node),
          ipAddresses = List(nodeIp),
          caCopy = s"$signDir/ca.crt"
        )
      )
    )

  private val installPlan: ApplyPlan =
    ApplyPlan.orFail(
      "dashboard-tls-install",
      List(
        Resources.certificateChain(
          "check the certificate and write the chain",
          s"$tlsDir/server.crt",
          s"$tlsDir/ca.crt",
          s"$tlsDir/server-chain.crt",
          key = s"$tlsDir/server.key"
        )
      )
    )

  val playbook: ClusterPlaybook =
    clusterPlaybook("dashboard-tls")(
      stage("dashboard-tls-request", node)
        .task("make the TLS key and certificate request")(
          Task.Apply(requestPlan)
        )
        .build,
      stage("dashboard-tls-sign", ksNode)
        .task(s"prepare $signDir")(
          Task.Apply(signDirPlan)
        )
        .task(s"fetch the certificate request from $node")(
          Task.DistributeFile(
            node,
            s"$tlsDir/server.csr",
            s"$signDir/server.csr",
            "root",
            "root",
            420
          )
        )
        .task(s"sign the certificate for $fqdn with the test CA")(
          Task.Apply(signPlan)
        )
        .build,
      stage("dashboard-tls-install", node)
        .task(s"fetch the certificate from $ksNode")(
          Task.DistributeFile(
            ksNode,
            s"$signDir/server.crt",
            s"$tlsDir/server.crt",
            "root",
            "root",
            420
          )
        )
        .task(s"fetch the CA certificate from $ksNode")(
          Task.DistributeFile(
            ksNode,
            s"$signDir/ca.crt",
            s"$tlsDir/ca.crt",
            "root",
            "root",
            420
          )
        )
        .task("check the certificate and write the chain")(
          Task.Apply(installPlan)
        )
        .build
    )
