// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.ClusterPlaybookDsl.*

// The TLS files for the Kafka cluster (kafka_cluster.scala, KAFKA_TLS=on): a lab CA on the first node, a key and a
// certificate for each node, and what Kafka reads, in /etc/kafka/tls on every node. A cluster playbook, as
// keycloak_tls.scala is: the key is made on the node, the certificate request goes to the CA node and is signed
// there, and the certificate comes back. A description (`orphera apply`) works on one node and cannot move a file
// from one node to another.
//
//   orphera apply manifests/kafka_cluster.scala            # first, without KAFKA_TLS: it makes the kafka user
//   orphera cluster-playbook manifests/kafka_tls.scala
//
// Run again it changes nothing while the certificates are good: the keys are made once and stay; a certificate is
// signed only when there is none, it is for another key, does not verify against the CA, lacks a name, or
// expires within 30 days. A renewed certificate is read by Kafka at its next start (kafka_rolling_restart.scala).
//
// Stages:
//   - kafka-tls-ca (the CA node, the first of KAFKA_NODES): /etc/kafka/ca with ca.key (0600) and ca.crt. The key
//     of this lab CA sits on the node that signs: a CA for a test or lab, not for production.
//   - kafka-tls-request (every node): /etc/kafka/tls (root:kafka, 0750), server.key (0600) and server.csr.
//   - kafka-tls-sign (the CA node): the requests are fetched into /etc/kafka/ca/issued/<node>/ and signed,
//     naming the node's host name, its short name and its cluster_ip.
//   - kafka-tls-<node> (each node): its certificate and the CA certificate come back; server-chain.crt is the
//     certificate followed by the CA, and keystore.pem is the key and that chain in one file owned by kafka
//     (mode 0600), the PEM keystore format that Kafka reads (ssl.keystore.type=PEM).
//
// Result on each node, in /etc/kafka/tls: server.key, server.csr, server.crt, ca.crt, server-chain.crt,
// keystore.pem. ca.crt is also the trust store (ssl.truststore.type=PEM).
//
// The certificates carry the extended key usage serverAuth and clientAuth (clientAuth = true in the signing), so a
// node's certificate identifies it as a server to clients and as a client to the other brokers, and clients can
// present the same kind of certificate: mutual TLS (kafka_cluster.scala, ssl.client.auth=required). A certificate
// signed earlier for servers only is signed again at the next run.
//
// Environment: KAFKA_NODES (default kf0 kf1 kf2), KAFKA_CA_NODE (default the first of them).
//
// Not compiled or run where this was written.
object kafka_tls extends OrpheraClusterPlaybook:

  private def env(key: String, default: String): String =
    sys.env.get(key).map(_.trim).filter(_.nonEmpty).getOrElse(default)

  private val allNodes =
    env("KAFKA_NODES", "kf0 kf1 kf2").split("[ ,]+").toList.filter(_.nonEmpty)
  private val caNode = env("KAFKA_CA_NODE", allNodes.headOption.getOrElse(""))

  private val caDir = "/etc/kafka/ca"
  private val issuedDir = s"$caDir/issued"
  private val tlsDir = "/etc/kafka/tls"

  private def nodeVar(node: String, key: String): String =
    Inventory.varsFor(node).getOrElse(key, "").trim

  private def hostOf(node: String): String =
    Inventory.all.find(_.name == node).map(_.host.trim).getOrElse("")

  private val problems: List[String] =
    (if allNodes.isEmpty then List("KAFKA_NODES is empty") else Nil) ++
      (if allNodes.contains(caNode) then Nil
       else
         List(
           s"KAFKA_CA_NODE $caNode is not one of ${allNodes.mkString(" ")}"
         )) ++
      allNodes.flatMap { n =>
        List("host", "cluster_ip")
          .filter(k =>
            (if k == "host" then hostOf(n) else nodeVar(n, k)).isEmpty
          )
          .map(k => s"inventory.yaml: no $k for $n")
      }

  private def plan(name: String, resources: List[ApplyResource]): ApplyPlan =
    ApplyPlan.orFail(name, resources)

  // ---- the CA node ---------------------------------------------------------

  private val caPlan: ApplyPlan =
    import Resources.*
    val openssl = pkg("openssl")
    val dir = directory(caDir, mode = "0700", owner = "root", group = "root")
    val ca = x509Ca("the Kafka lab CA", caDir, "Kafka Lab CA", days = 3650)
      .after(dir, openssl)
    val issued =
      directory(issuedDir, mode = "0700", owner = "root", group = "root")
        .after(dir)
    val perNode = allNodes.map(n =>
      directory(
        s"$issuedDir/$n",
        mode = "0700",
        owner = "root",
        group = "root"
      ).after(issued)
    )
    plan("kafka-tls-ca", List(openssl, dir, ca, issued) ++ perNode)

  // ---- every node: key and request -----------------------------------------

  private def requestPlan(node: String): ApplyPlan =
    import Resources.*
    val openssl = pkg("openssl")
    val installed = requirePaths(
      "check that kafka_cluster.scala has been applied",
      List("/etc/kafka/server.properties"),
      hint = "run: orphera apply manifests/kafka_cluster.scala"
    )
    val dir = directory(tlsDir, mode = "0750", owner = "root", group = "kafka")
      .after(installed)
    val req = x509Request(
      "make the TLS key and certificate request",
      s"$tlsDir/server.key",
      s"$tlsDir/server.csr",
      hostOf(node)
    ).after(dir, openssl)
    plan(s"kafka-tls-request-$node", List(openssl, installed, dir, req))

  // ---- the CA node: sign one request ----------------------------------------

  private def signPlan(node: String): ApplyPlan =
    val dir = s"$issuedDir/$node"
    plan(
      s"kafka-tls-sign-$node",
      List(
        Resources.x509Sign(
          s"sign the certificate for $node with the Kafka lab CA",
          s"$dir/server.csr",
          s"$dir/server.crt",
          s"$caDir/ca.crt",
          s"$caDir/ca.key",
          dnsNames = List(hostOf(node), node),
          ipAddresses = List(nodeVar(node, "cluster_ip")),
          caCopy = s"$dir/ca.crt",
          clientAuth = true
        )
      )
    )

  // ---- a node: the chain and the keystore ----------------------------------

  // The key and the chain in one file, which is the PEM keystore. No typed kind joins files, so this is a
  // command; it changes only when the file differs from key + chain or is not kafka's, mode 0600.
  private def installPlan(node: String): ApplyPlan =
    import Resources.*
    val chain = certificateChain(
      "check the certificate and write the chain",
      s"$tlsDir/server.crt",
      s"$tlsDir/ca.crt",
      s"$tlsDir/server-chain.crt",
      key = s"$tlsDir/server.key"
    )
    val keystore = command(
      "write the PEM keystore (key and chain, owned by kafka)",
      s"""set -e
         |cd $tlsDir
         |( umask 077; cat server.key server-chain.crt > keystore.pem.new )
         |chown kafka:kafka keystore.pem.new
         |mv keystore.pem.new keystore.pem""".stripMargin,
      unless =
        s"""cat $tlsDir/server.key $tlsDir/server-chain.crt | cmp -s - $tlsDir/keystore.pem && [ "$$(stat -c '%U:%G %a' $tlsDir/keystore.pem)" = "kafka:kafka 600" ]""",
      timeout = 60
    ).after(chain)
    plan(s"kafka-tls-install-$node", List(chain, keystore))

  private def fetch(
      from: String,
      path: String,
      dest: String
  ): Task =
    Task.DistributeFile(from, path, dest, "root", "root", 420) // 0644

  val playbook: ClusterPlaybook =
    require(problems.isEmpty, problems.mkString("; "))
    val signStage = allNodes
      .foldLeft(stage("kafka-tls-sign", caNode)) { (b, n) =>
        b.task(s"fetch the certificate request from $n")(
          fetch(
            n,
            s"$tlsDir/server.csr",
            s"$issuedDir/$n/server.csr"
          )
        ).task(s"sign the certificate for $n")(Task.Apply(signPlan(n)))
      }
      .build
    val nodeStages = allNodes.map { n =>
      stage(s"kafka-tls-$n", n)
        .task(s"fetch the certificate from $caNode")(
          fetch(caNode, s"$issuedDir/$n/server.crt", s"$tlsDir/server.crt")
        )
        .task(s"fetch the CA certificate from $caNode")(
          fetch(caNode, s"$issuedDir/$n/ca.crt", s"$tlsDir/ca.crt")
        )
        .task("write the chain and the PEM keystore")(
          Task.Apply(installPlan(n))
        )
        .build
    }
    val caStage = stage("kafka-tls-ca", caNode)
      .task("make the Kafka lab CA")(Task.Apply(caPlan))
      .build
    val requestStages = allNodes.map(n =>
      stage(s"kafka-tls-request-$n", n)
        .task("make the TLS key and certificate request")(
          Task.Apply(requestPlan(n))
        )
        .build
    )
    val stages: List[Stage] =
      List(caStage) ++ requestStages ++ List(signStage) ++ nodeStages
    clusterPlaybook("kafka-tls")(stages*)
