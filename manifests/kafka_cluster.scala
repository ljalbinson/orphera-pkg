// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// An Apache Kafka cluster on Rocky Linux 9, as an `orphera apply` description (docs/APPLY-DESIGN.md):
// three nodes (kf0-kf2), each a broker and a KRaft controller (combined mode, no ZooKeeper), so any one node can
// be down and the cluster still has a quorum and every partition still meets min.insync.replicas.
//
// On every node:
//   - Java (KAFKA_JAVA, default java-17-openjdk-headless), the kafka user and group (fixed id 982)
//   - the release tarball from Apache (KAFKA_VERSION, default 4.4.0), downloaded to /var/tmp, its sha512 checked
//     against Apache's, unpacked in /opt, and /opt/kafka pointing to it
//   - /etc/kafka/server.properties (node.id from the node's `kafka_id` var in inventory.yaml, the quorum voters
//     from all the nodes' `cluster_ip`), /var/lib/kafka (the log directory), /var/log/kafka, the systemd unit
//   - the storage formatted once with the cluster id (kafka-storage format), which is made from the secret
//     `kafka/cluster-id` (22 URL-safe base64 characters, the same on every node)
//   - ports 9092 (clients, brokers) and 9093 (controllers) in firewalld when it is active
//   - the service kafka, enabled and running
//
// A changed config file or unit is NOT applied by restarting: three nodes restarting at once would lose the
// quorum. The next rolling restart applies it (manifests/kafka_rolling_restart.scala: one node at a time, each
// waiting until no partition is under-replicated).
//
// TLS (KAFKA_TLS=on, default off): one SSL listener on 9092 for clients and the brokers, SSL on the controller
// listener 9093, no PLAINTEXT port. The certificates come from manifests/kafka_tls.scala (a lab CA on the first
// node, a certificate per node naming its host name and address, a PEM keystore and the CA in /etc/kafka/tls),
// which has to be applied first. It is mutual TLS (ssl.client.auth=required): the servers prove who they are to
// every client and to each other, and every client and every peer has to present a certificate signed by the
// same CA (the node certificates carry serverAuth and clientAuth), so a client that merely trusts the CA is
// refused. /etc/kafka/client.properties (the same file in both modes) is what the Kafka tools on a node take
// with --command-config, --producer.config or --consumer.config; with TLS it holds the node's keystore too (the
// tools run as root on the node, and the keystore is readable by kafka and root only).
//
// Changing a running cluster between PLAINTEXT and TLS cannot be a rolling restart: a node with an SSL
// controller listener cannot reach peers that still speak PLAINTEXT. The change is a short outage:
//   orphera run systemctl stop kafka --nodes kf0 ; ... kf1 ; ... kf2
//   KAFKA_TLS=on orphera apply manifests/kafka_cluster.scala     (writes the config and starts the service)
// Going back is the same with KAFKA_TLS=off. test_kafka_tls.sh does it all.
//
//   orphera apply manifests/kafka_cluster.scala --check
//   orphera apply manifests/kafka_cluster.scala
//   orphera apply manifests/kafka_cluster.scala        # a second run changes nothing
//
// Test with manifests/test_kafka.sh. Not compiled or run where this was written.
//
// Environment: KAFKA_NODES (default kf0 kf1 kf2), KAFKA_VERSION, KAFKA_JAVA, KAFKA_URL (the directory that holds
// the version directories, default https://downloads.apache.org/kafka; once a version is no longer current it is
// at https://archive.apache.org/dist/kafka), KAFKA_HEAP_MB (default 2048), KAFKA_TLS (on or off, default off).
object kafka_cluster extends OrpheraApply:
  import Resources.*

  private def env(key: String, default: String): String =
    sys.env.get(key).map(_.trim).filter(_.nonEmpty).getOrElse(default)

  private val allNodes =
    env("KAFKA_NODES", "kf0 kf1 kf2").split("[ ,]+").toList.filter(_.nonEmpty)
  private val version = env("KAFKA_VERSION", "4.4.0")
  private val javaPackage = env("KAFKA_JAVA", "java-17-openjdk-headless")
  private val baseUrl = env("KAFKA_URL", "https://downloads.apache.org/kafka")
  private val heap = env("KAFKA_HEAP_MB", "2048")
  private val tlsOn = env("KAFKA_TLS", "off").toLowerCase match
    case "on"  => true
    case "off" => false
    case other =>
      throw new IllegalArgumentException(
        s"KAFKA_TLS must be on or off, not '$other'"
      )

  private val tlsDir = "/etc/kafka/tls"
  private val keystore = s"$tlsDir/keystore.pem"
  private val caFile = s"$tlsDir/ca.crt"

  private val archiveName = s"kafka_2.13-$version.tgz"
  private val home = s"/opt/kafka_2.13-$version"
  private val tarball = s"/var/tmp/$archiveName"

  override def nodes: List[String] = allNodes

  private def nodeVar(node: String, key: String): String =
    Inventory.varsFor(node).getOrElse(key, "").trim

  // The cluster id: 16 bytes of the SHA-256 of the secret, as 22 URL-safe base64 characters (what
  // `kafka-storage random-uuid` makes).
  private val clusterId: String =
    val digest = java.security.MessageDigest
      .getInstance("SHA-256")
      .digest(Secrets.get("kafka/cluster-id").getBytes("UTF-8"))
    java.util.Base64.getUrlEncoder
      .withoutPadding()
      .encodeToString(digest.take(16))

  private def serverProperties(
      id: String,
      ip: String,
      fqdn: String,
      voters: String
  ): String =
    val listeners =
      if tlsOn then
        s"""listeners=SSL://0.0.0.0:9092,CONTROLLER://0.0.0.0:9093
           |advertised.listeners=SSL://$fqdn:9092
           |controller.listener.names=CONTROLLER
           |inter.broker.listener.name=SSL
           |listener.security.protocol.map=CONTROLLER:SSL,SSL:SSL
           |ssl.keystore.type=PEM
           |ssl.keystore.location=$keystore
           |ssl.truststore.type=PEM
           |ssl.truststore.location=$caFile
           |ssl.client.auth=required
           |ssl.endpoint.identification.algorithm=https""".stripMargin
      else
        s"""listeners=PLAINTEXT://0.0.0.0:9092,CONTROLLER://0.0.0.0:9093
           |advertised.listeners=PLAINTEXT://$ip:9092
           |controller.listener.names=CONTROLLER
           |inter.broker.listener.name=PLAINTEXT
           |listener.security.protocol.map=CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT""".stripMargin
    s"""# Managed by orphera (manifests/kafka_cluster.scala): changes made here are undone.
       |process.roles=broker,controller
       |node.id=$id
       |controller.quorum.voters=$voters
       |$listeners
       |log.dirs=/var/lib/kafka
       |num.partitions=6
       |default.replication.factor=3
       |min.insync.replicas=2
       |offsets.topic.replication.factor=3
       |transaction.state.log.replication.factor=3
       |transaction.state.log.min.isr=2
       |log.retention.hours=168
       |group.initial.rebalance.delay.ms=0
       |""".stripMargin

  // What the Kafka tools on a node are given: --command-config, --producer.config, --consumer.config.
  private val clientProperties: String =
    val body =
      if tlsOn then s"""security.protocol=SSL
           |ssl.truststore.type=PEM
           |ssl.truststore.location=$caFile
           |ssl.keystore.type=PEM
           |ssl.keystore.location=$keystore""".stripMargin
      else "security.protocol=PLAINTEXT"
    s"""# Managed by orphera (manifests/kafka_cluster.scala).
       |$body
       |""".stripMargin

  private val unit =
    s"""# Managed by orphera (manifests/kafka_cluster.scala).
       |[Unit]
       |Description=Apache Kafka (KRaft: broker and controller)
       |After=network-online.target
       |Wants=network-online.target
       |
       |[Service]
       |Type=simple
       |User=kafka
       |Group=kafka
       |Environment=KAFKA_HEAP_OPTS=-Xms${heap}m -Xmx${heap}m
       |Environment=LOG_DIR=/var/log/kafka
       |ExecStart=/opt/kafka/bin/kafka-server-start.sh /etc/kafka/server.properties
       |ExecStop=/opt/kafka/bin/kafka-server-stop.sh
       |Restart=on-failure
       |RestartSec=5
       |LimitNOFILE=131072
       |TimeoutStopSec=120
       |
       |[Install]
       |WantedBy=multi-user.target
       |""".stripMargin

  def describe(target: Node): List[ApplyResource] =
    val ids = allNodes.map(nodeVar(_, "kafka_id"))
    val ips = allNodes.map(nodeVar(_, "cluster_ip"))
    require(
      ids.forall(_.matches("[0-9]+")) && ids.distinct.size == ids.size,
      s"every Kafka node needs a distinct numeric kafka_id in inventory.yaml: ${allNodes.zip(ids).mkString(", ")}"
    )
    require(
      ips.forall(_.nonEmpty),
      "every Kafka node needs a cluster_ip in inventory.yaml"
    )
    val id = nodeVar(target.name, "kafka_id")
    val ip = nodeVar(target.name, "cluster_ip")
    val voters =
      ids.zip(ips).map((i, a) => s"$i@$a:9093").mkString(",")

    val java = pkg(javaPackage)
    val kafkaGroup = group("kafka", gid = 982, system = true)
    val kafkaUser = user(
      "kafka",
      uid = 982,
      group = "kafka",
      home = "/var/lib/kafka",
      shell = "/sbin/nologin",
      system = true
    ).after(kafkaGroup)

    val fetched = download(
      s"download Kafka $version",
      s"$baseUrl/$version/$archiveName",
      tarball
    )
    // sha512 of the download against the one Apache publishes next to it, then the unpacking.
    val unpacked = command(
      s"unpack Kafka $version in /opt",
      s"""set -e
         |want=$$(curl -fsSL ${baseUrl}/$version/$archiveName.sha512 | tr -d ' \\n')
         |have=$$(sha512sum $tarball | cut -d' ' -f1)
         |printf '%s' "$$want" | grep -qi "$$have" || { echo "sha512 of $archiveName differs from Apache's" >&2; exit 1; }
         |tar xzf $tarball -C /opt
         |chown -R root:root $home""".stripMargin,
      creates = s"$home/bin/kafka-server-start.sh",
      timeout = 600
    ).after(fetched)
    val link = symlink("/opt/kafka", home).after(unpacked)

    val confDir = directory("/etc/kafka", "0755", "root", "root")
    val dataDir =
      directory("/var/lib/kafka", "0750", "kafka", "kafka").after(kafkaUser)
    val logDir =
      directory("/var/log/kafka", "0750", "kafka", "kafka").after(kafkaUser)
    val conf = file(
      "/etc/kafka/server.properties",
      serverProperties(id, ip, target.host, voters),
      mode = "0644",
      owner = "root",
      group = "root"
    ).after(confDir)
    val clientConf = file(
      "/etc/kafka/client.properties",
      clientProperties,
      mode = "0644",
      owner = "root",
      group = "root"
    ).after(confDir)
    // TLS: the files kafka_tls.scala makes must be there before the service is started with them.
    val tlsFiles = Option.when(tlsOn)(
      requirePaths(
        "check the TLS files in /etc/kafka/tls",
        List(keystore, caFile),
        hint =
          "run: orphera cluster-playbook manifests/kafka_tls.scala (after applying this description once without KAFKA_TLS)"
      )
    )
    val unitFile = file(
      "/etc/systemd/system/kafka.service",
      unit,
      mode = "0644",
      owner = "root",
      group = "root"
    )
    // Once: the storage is formatted with the cluster id. Without meta.properties the node has none.
    val formatted = command(
      "format the Kafka storage",
      s"runuser -u kafka -- /opt/kafka/bin/kafka-storage.sh format -t $clusterId -c /etc/kafka/server.properties",
      creates = "/var/lib/kafka/meta.properties",
      timeout = 120
    ).after(link, conf, dataDir, logDir, java)
    val ports = command(
      "open the Kafka ports in firewalld",
      "firewall-cmd -q --permanent --add-port=9092-9093/tcp && firewall-cmd -q --reload",
      unless =
        "! systemctl is-active -q firewalld || firewall-cmd --permanent --query-port=9092-9093/tcp >/dev/null 2>&1",
      timeout = 60
    )
    val before: List[ApplyResource] =
      List(formatted, unitFile, ports, link, logDir) ++ tlsFiles.toList
    val kafka = service("kafka").after(before*)

    List(
      java,
      kafkaGroup,
      kafkaUser,
      fetched,
      unpacked,
      link,
      confDir,
      dataDir,
      logDir,
      conf,
      clientConf,
      unitFile,
      formatted,
      ports,
      kafka
    ) ++ tlsFiles.toList
