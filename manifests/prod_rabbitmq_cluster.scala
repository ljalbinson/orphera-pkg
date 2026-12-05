// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.kolla.*

// The RabbitMQ cluster of the prod cloud: one broker on each of prod0, prod1 and prod2, as a
// declarative description (OrpheraApply, docs/APPLY-DESIGN.md), like rabbitmq_single_node.scala
// (tst10) but clustered.
//
//   orphera secrets generate prod/rabbit/cookie
//   orphera secrets generate prod/rabbit/openstack
//   orphera apply manifests/prod_rabbitmq_cluster.scala --check
//   orphera apply manifests/prod_rabbitmq_cluster.scala
//
// What it does, on each of the three nodes: the official docker.io/library/rabbitmq image, run as
// the unit orphera-rabbitmq.service with host networking and its data in /var/lib/orphera/rabbitmq.
// Every node holds the same Erlang cookie (the secret `prod/rabbit/cookie`; it is in the unit, so
// the unit is a secret file) and a node name rabbit@<host>.ljalbinson.com (long names, which DNS
// resolves). The cluster forms by itself, from a configuration file that lists the three nodes
// (classic_config peer discovery), so the nodes may start in any order and no `join_cluster` runs.
// A network split pauses the minority side (pause_minority), and no node is a master: queues are
// made as quorum queues by the services that use them (oslo.messaging's rabbit_quorum_queue).
// The `openstack` user and its permissions on the vhost `/` are made once, on prod0, and the
// cluster carries them to the others.
//
// Check the cluster afterwards (the apply itself waits only for each broker to run):
//   orphera run podman exec rabbitmq rabbitmqctl cluster_status --nodes prod0
// lists the three nodes as running.
object prod_rabbitmq_cluster extends OrpheraApply:
  /** The prod cloud's names, addresses and ports: config/prod-site.env, which
    * utils/prod-*.sh read too.
    */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def domain: String = site.str("PROD_DOMAIN")
    def rabbitUser: String = site.str("PROD_RABBIT_USER")
    def controlNodes: List[(String, String)] = site.nodes("PROD_CONTROL_NODES")
    def controlNames: List[String] = controlNodes.map(_._1)

  import Resources.*

  private val members = ProdSite.controlNames
  private val domain = ProdSite.domain
  private def nodeName(host: String) = s"rabbit@$host.$domain"

  override def nodes: List[String] = members

  private val rabbitUser = ProdSite.rabbitUser
  private val rabbitPassword = Secrets.secret("prod/rabbit/openstack")
  private val cookie = Secrets.secret("prod/rabbit/cookie")
  private val dataDir = "/var/lib/orphera/rabbitmq"
  private val confDir = "/etc/orphera/rabbitmq"
  private val confFile = s"$confDir/20-orphera.conf"

  private val config: String =
    val peers = members.zipWithIndex
      .map((m, i) =>
        s"cluster_formation.classic_config.nodes.${i + 1} = ${nodeName(m)}"
      )
      .mkString("\n")
    s"""cluster_formation.peer_discovery_backend = classic_config
       |$peers
       |cluster_partition_handling = pause_minority
       |""".stripMargin

  private def rabbitContainer(host: String) = Container(
    name = ContainerName("rabbitmq"),
    image = ExternalImage("docker.io/library/rabbitmq:3.13"),
    mounts = List(
      Mount(dataDir, "/var/lib/rabbitmq", Access.ReadWrite),
      Mount(confFile, "/etc/rabbitmq/conf.d/20-orphera.conf", Access.ReadOnly)
    ),
    env = List(
      "RABBITMQ_DEFAULT_USER" -> rabbitUser,
      "RABBITMQ_DEFAULT_PASS" -> rabbitPassword.reveal,
      "RABBITMQ_ERLANG_COOKIE" -> cookie.reveal,
      "RABBITMQ_NODENAME" -> nodeName(host),
      "RABBITMQ_USE_LONGNAME" -> "true"
    ),
    description =
      Some("RabbitMQ cluster member for OpenStack managed by Orphera"),
    settleSeconds = 3
  )

  def describe(target: Node): List[ApplyResource] =
    val container = rabbitContainer(target.name)
    val podman = pkg("podman", updateCache = true)
    val pulled = pullImages(
      "pull the RabbitMQ image",
      List(container.image.ref),
      hint =
        "the ExternalImage in rabbitContainer in prod_rabbitmq_cluster.scala",
      timeout = 1200
    ).after(podman)
    val data = directory(dataDir).after(podman)
    val confDirectory = directory(confDir)
    val conf =
      file(confFile, config, mode = "0644", owner = "root", group = "root")
        .after(confDirectory)
    val unitService = service(container.unitName)
    val unitFile = secretFile(
      container.unitPath,
      Secret(container.render), // it holds the passwords and the cookie
      mode = "0600",
      owner = "root",
      group = "root"
    ).notifies(unitService)
    val running = unitService.after(pulled, data, unitFile, conf)
    val answering = waitForRabbitmq(
      "RabbitMQ answers",
      "rabbitmq",
      timeout = 180,
      interval = 3,
      hint = "see 'journalctl -xeu orphera-rabbitmq'"
    ).after(running)
    val base = List(
      podman,
      pulled,
      data,
      confDirectory,
      conf,
      unitFile,
      running,
      answering
    )
    // One node makes the user; the cluster carries it to the others.
    if target.name == members.head then
      base :+ rabbitAccount(
        s"the $rabbitUser user and its permissions on RabbitMQ",
        "/",
        rabbitUser,
        rabbitPassword
      ).after(answering)
    else base
