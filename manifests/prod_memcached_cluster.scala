// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.kolla.*

// Memcached for the prod cloud: one instance on each of prod0, prod1 and prod2, as a declarative
// description (OrpheraApply, docs/APPLY-DESIGN.md).
//
//   orphera apply manifests/prod_memcached_cluster.scala --check
//   orphera apply manifests/prod_memcached_cluster.scala
//
// The Kolla memcached image, run as the unit orphera-memcached.service with host networking,
// listening on the node's own address (not on every interface), port 11211. The three instances
// are independent: memcached has no clustering. The OpenStack services list all three in
// `memcached_servers` and keep the keys themselves (keystonemiddleware and oslo.cache hash
// each key to one server), so a lost node loses only the cached entries it held.
//
// Layout on each node:
//   /etc/kolla/memcached/config.json   the command Kolla's start script runs
//   /etc/systemd/system/orphera-memcached.service
object prod_memcached_cluster extends OrpheraApply:
  /** The prod cloud's names, addresses and ports: config/prod-site.env, which
    * utils/prod-*.sh read too.
    */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def kollaRegistry: String = site.str("PROD_KOLLA_REGISTRY")
    def kollaCache: String = site.str("PROD_KOLLA_CACHE")
    def memcachedPort: Int = port("PROD_PORT_MEMCACHED")
    private def port(key: String): Int = site.int(key, 1, 65535)
    def controlNodes: List[(String, String)] = site.nodes("PROD_CONTROL_NODES")
    def controlNames: List[String] = controlNodes.map(_._1)

  import Resources.*

  private val addresses = ProdSite.controlNodes.toMap
  override def nodes: List[String] = ProdSite.controlNames

  private val registry = ProdSite.kollaRegistry
  // Kolla image cache from kolla_cache.scala (tst9), tried first; quay.io is the fallback.
  private val cacheHostPort = ProdSite.kollaCache
  private val port = ProdSite.memcachedPort
  private val confDir = "/etc/kolla/memcached"

  private val registryMirror =
    s"""[[registry]]
       |prefix = "quay.io"
       |location = "quay.io"
       |
       |[[registry.mirror]]
       |location = "$cacheHostPort"
       |insecure = true
       |""".stripMargin

  private def configJson(ip: String): String =
    s"""{
       |  "command": "/usr/bin/memcached -v -l $ip -p $port -c 5000 -U 0 -m 1024",
       |  "config_files": [],
       |  "permissions": []
       |}
       |""".stripMargin

  private val memcachedContainer = Container(
    name = ContainerName("memcached"),
    image = Image("memcached", Release.R2025_1, Base.UbuntuNoble, registry),
    mounts = List(Mount(confDir, "/var/lib/kolla/config_files")),
    env = List("KOLLA_CONFIG_STRATEGY" -> "COPY_ALWAYS"),
    description = Some("Memcached for OpenStack managed by Orphera"),
    settleSeconds = 3
  )

  def describe(target: Node): List[ApplyResource] =
    val ip = addresses(target.name)
    val podman = pkg("podman", updateCache = true)
    val mirrorDir = directory("/etc/containers/registries.conf.d").after(podman)
    val mirror = file(
      "/etc/containers/registries.conf.d/orphera-kolla-cache.conf",
      registryMirror,
      mode = "0644"
    ).after(mirrorDir)
    val pulled = pullImages(
      "pull the Kolla memcached image",
      List(memcachedContainer.image.ref),
      hint =
        "the Image(...) in memcachedContainer in prod_memcached_cluster.scala",
      timeout = 1200
    ).after(podman, mirror)
    val confDirectory = directory(confDir, mode = "0755")
    val config = file(s"$confDir/config.json", configJson(ip), mode = "0644")
      .after(confDirectory)
    val unitService = service(memcachedContainer.unitName)
    val unitFile = file(
      memcachedContainer.unitPath,
      memcachedContainer.render,
      mode = "0644",
      owner = "root",
      group = "root"
    ).notifies(unitService)
    val running = unitService.after(pulled, config, unitFile)
    val answering = waitForPort(
      "memcached answers",
      ip,
      port,
      timeout = 60,
      interval = 2,
      hint = "see 'journalctl -xeu orphera-memcached'"
    ).after(running)
    List(
      podman,
      mirrorDir,
      mirror,
      pulled,
      confDirectory,
      config,
      unitFile,
      running,
      answering
    )
