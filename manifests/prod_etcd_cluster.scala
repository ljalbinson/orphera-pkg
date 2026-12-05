// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.kolla.*

// A three-node etcd cluster on prod0, prod1 and prod2, as a declarative description
// (OrpheraApply). It is the lock service for the prod cloud: Cinder's volume services
// run active/active and take their locks in it (tooz, `etcd3+http`), and other services
// can use it later. See etcd_cluster.scala for the lab's playbook (a static binary from
// GitHub); this one runs the official image under podman, like the other prod services.
//
//   orphera apply manifests/prod_etcd_cluster.scala --check
//   orphera apply manifests/prod_etcd_cluster.scala
//
// Each node: the unit orphera-etcd.service (host network), the data in
// /var/lib/orphera/etcd, client port 2379 and peer port 2380 on the node's own address (the
// client port also on localhost). The cluster is formed by the same static member list on
// every node, so the nodes may start in any order; the apply waits (up to two minutes) for
// each node's /health to say true, which needs a quorum.
//
// Plain HTTP, as in the lab: the traffic is lock requests on the prod network. TLS and
// client authentication can be added later together with the services that use it.
//
// Check the members afterwards:
//   orphera run podman exec etcd etcdctl member list -w table --nodes prod0
object prod_etcd_cluster extends OrpheraApply:
  /** The prod cloud's names, addresses and ports: config/prod-site.env, which
    * utils/prod-*.sh read too.
    */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def etcdClientPort: Int = port("PROD_PORT_ETCD_CLIENT")
    def etcdPeerPort: Int = port("PROD_PORT_ETCD_PEER")
    private def port(key: String): Int = site.int(key, 1, 65535)
    def controlNodes: List[(String, String)] = site.nodes("PROD_CONTROL_NODES")

  import Resources.*

  private val members = ProdSite.controlNodes
  override def nodes: List[String] = members.map(_._1)

  private val dataDir = "/var/lib/orphera/etcd"
  private val clientPort = ProdSite.etcdClientPort
  private val peerPort = ProdSite.etcdPeerPort

  private val initialCluster =
    members.map((n, ip) => s"$n=http://$ip:$peerPort").mkString(",")

  private def etcdContainer(name: String, ip: String) = Container(
    name = ContainerName("etcd"),
    image = ExternalImage("quay.io/coreos/etcd:v3.5.21"),
    mounts = List(Mount(dataDir, "/etcd-data", Access.ReadWrite)),
    description = Some("etcd for the prod cloud's locks managed by Orphera"),
    settleSeconds = 3,
    args = List(
      "/usr/local/bin/etcd",
      s"--name=$name",
      "--data-dir=/etcd-data",
      s"--listen-peer-urls=http://$ip:$peerPort",
      s"--listen-client-urls=http://$ip:$clientPort,http://127.0.0.1:$clientPort",
      s"--initial-advertise-peer-urls=http://$ip:$peerPort",
      s"--advertise-client-urls=http://$ip:$clientPort",
      s"--initial-cluster=$initialCluster",
      "--initial-cluster-token=prod-etcd",
      "--initial-cluster-state=new"
    )
  )

  def describe(target: Node): List[ApplyResource] =
    val ip = members.toMap.apply(target.name)
    val container = etcdContainer(target.name, ip)
    val podman = pkg("podman", updateCache = true)
    val pulled = pullImages(
      "pull the etcd image",
      List(container.image.ref),
      hint = "the ExternalImage in etcdContainer in prod_etcd_cluster.scala",
      timeout = 1200
    ).after(podman)
    val data = directory(dataDir, mode = "0700").after(podman)
    val unitService = service(container.unitName)
    val unitFile = file(
      container.unitPath,
      container.render,
      mode = "0644",
      owner = "root",
      group = "root"
    ).notifies(unitService)
    val running = unitService.after(pulled, data, unitFile)
    val healthy = waitForHttp(
      "etcd reports healthy (needs a quorum)",
      s"http://$ip:$clientPort/health",
      status = List(200),
      timeout = 120,
      hint = s"see 'journalctl -xeu ${container.unitName}'"
    ).after(running)
    List(podman, pulled, data, unitFile, running, healthy)
