// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.kolla.*
import orphera.orchestrator.conf.*

// OpenStack Glance (image service) on the three nodes of the prod cloud (prod0, prod1, prod2),
// Kolla image under podman, the images kept in the lab Ceph cluster (tst0-tst2) in a pool of
// their own, as a declarative description (OrpheraApply). It is glance_single_node.scala made
// into three identical nodes; read that file and prod_placement_cluster.scala for the long
// explanations.
//
//   orphera secrets generate prod/glance/db
//   orphera secrets generate prod/glance/service
//   # a cephx key must be a valid key, not a random string (as utils/rotate-lab-secrets.sh makes them):
//   python3 -c 'import base64, os, struct, time; print(base64.b64encode(struct.pack("<HIIH", 1, int(time.time()), 0, 16) + os.urandom(16)).decode())' | orphera secrets set prod/glance/ceph-key
//   orphera apply manifests/prod_glance_database.scala     # the database and user (prod0)
//   orphera apply manifests/prod_glance_ceph.scala         # pool prod-images, client.prod-glance (tst0)
//   orphera apply manifests/prod_glance_cluster.scala --check
//   orphera apply manifests/prod_glance_cluster.scala
//   orphera apply manifests/prod_mariadb_haproxy_keepalived.scala    # the VIP's port 9292
//
// Prerequisites, not checked here: the prod Galera cluster and VIP, memcached, the prod Keystone,
// the lab Ceph cluster healthy, and the prod nodes able to reach the Ceph monitors (tst0-tst2).
//
// What differs from the single node:
//   - Each node's glance-api listens on the node's own address, port 9292 (plain HTTP), so
//     that haproxy can hold the VIP's port 9292 on the same node. Every node reads and writes
//     the same Ceph pool, so any node can serve any image.
//   - db_sync and the registration in Keystone run on prod0 only (one writer; the nodes are
//     applied at the same moment). The catalog entry is http://prod.ljalbinson.com:9292.
//   - Keystone is reached through the VIP address (https://10.10.1.10:5000) with the prod CA
//     from the secret store; keystonemiddleware caches tokens in the three memcached servers.
//   - The Ceph pool is `prod-images` and the cephx user `client.prod-glance`, so the lab's
//     own Glance and this one cannot touch each other's images.
object prod_glance_cluster extends OrpheraApply:
  /** The prod cloud's names, addresses and ports: config/prod-site.env, which
    * utils/prod-*.sh read too.
    */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def vip: String = site.str("PROD_VIP")
    def vipName: String = site.str("PROD_VIP_NAME")
    def kollaRegistry: String = site.str("PROD_KOLLA_REGISTRY")
    def kollaCache: String = site.str("PROD_KOLLA_CACHE")
    def cephImagesPool: String = site.str("PROD_CEPH_IMAGES_POOL")
    def cephGlanceUser: String = site.str("PROD_CEPH_GLANCE_USER")
    def cephMons: List[String] = site.words("PROD_CEPH_MONS")
    def mysqlPort: Int = port("PROD_PORT_MYSQL")
    def keystonePort: Int = port("PROD_PORT_KEYSTONE")
    def glancePort: Int = port("PROD_PORT_GLANCE")
    def memcachedPort: Int = port("PROD_PORT_MEMCACHED")
    private def port(key: String): Int = site.int(key, 1, 65535)
    def controlNodes: List[(String, String)] = site.nodes("PROD_CONTROL_NODES")
    def controlNames: List[String] = controlNodes.map(_._1)

    /** The node that does the one-writer steps. */
    def initNode: String =
      site
        .get("PROD_INIT_NODE")
        .getOrElse(controlNames.headOption.getOrElse(""))

    /** Keystone as the services reach it: the VIP, with the TLS the prod CA
      * signs.
      */
    def keystoneUrl: String = s"https://$vip:$keystonePort"

  import Resources.*

  private val members = ProdSite.controlNodes
  override def nodes: List[String] = members.map(_._1)
  private val initNode = ProdSite.initNode
  private val port = ProdSite.glancePort

  private val vip = ProdSite.vip
  private val vipName = ProdSite.vipName
  private val ksUrl = ProdSite.keystoneUrl
  private val endpoint = s"http://$vipName:$port"

  // Keep in step with keystone_single_node.scala / kolla_cache.scala.
  private val registry = ProdSite.kollaRegistry
  private val cacheHostPort = ProdSite.kollaCache

  private val adminPassword = Secrets.secret("prod/keystone/admin")
  private val dbName = "glance"
  private val dbUser = "glance"
  private val dbPassword = Secrets.secret("prod/glance/db")
  private val glancePassword = Secrets.secret("prod/glance/service")

  // Keep in step with prod_glance_ceph.scala.
  private val cephKey = Secrets.secret("prod/glance/ceph-key")
  private val cephPool = ProdSite.cephImagesPool
  private val cephMons = ProdSite.cephMons

  private val confRoot = "/etc/kolla"
  private val apiDir = "/etc/kolla/glance-api"
  private val logDir = "/var/log/kolla/glance"
  private val stateDir = "/var/lib/orphera/glance"
  private val caCert = s"$apiDir/ca.crt"

  // The prod CA (utils/prod-keystone-secrets.sh): one line with a literal \n per newline. A name
  // never stored would be made up as a random password, so the text is checked.
  private val caPem: Secret =
    val text = Secrets.get("prod/keystone/ca-crt").replace("\\n", "\n")
    require(
      text.startsWith("-----BEGIN CERTIFICATE-----"),
      "secret prod/keystone/ca-crt is not the CA: run utils/prod-keystone-secrets.sh first"
    )
    Secret(text)

  // The container as data: the unit file text comes from it
  // (orchestrator/.../kolla/Container.scala), checked by ContainerCheck. Defined
  // after the directories it reads; a val used before its definition is null in
  // an object.
  private val glanceApi = Container(
    name = ContainerName("glance-api"),
    image = Image("glance-api", Release.R2025_1, Base.UbuntuNoble, registry),
    mounts = List(
      Mount(apiDir, "/var/lib/kolla/config_files"),
      Mount(logDir, "/var/log/kolla/glance", Access.ReadWrite),
      Mount(stateDir, "/var/lib/glance", Access.ReadWrite)
    ),
    env = List("KOLLA_CONFIG_STRATEGY" -> "COPY_ALWAYS"),
    description = Some("Glance API for the prod cloud managed by Orphera")
  )
  private val apiImage = glanceApi.image.ref

  private val hostPackages =
    List("podman", "curl", "ca-certificates")

  // The option lists of the image (glance), from catalogues/. Every section and
  // key of the file below is checked against them when this manifest is built.
  private val glanceCatalogue: Catalogue =
    Catalogues.load("glance", Set("ceph", "keystone_authtoken"))

  // Multi-store layout (enabled_backends), the form current Glance expects; the
  // store is called `ceph` and is the default.
  private val memcachedServers =
    members.map((_, ip) => s"$ip:${ProdSite.memcachedPort}").mkString(",")

  private def glanceApiConf(ip: String): ConfFile =
    ConfFile.text(s"$apiDir/glance-api.conf", glanceCatalogue)(
      ("DEFAULT", "log_dir", "/var/log/kolla/glance"),
      ("DEFAULT", "use_stderr", "true"),
      ("DEFAULT", "bind_host", ip),
      ("DEFAULT", "bind_port", port.toString),
      // glance-direct stages the image data on the disk of the node that took the upload; the later import
      // call can reach another node through the VIP. With this URL the other nodes pass the import on to the
      // node that holds the staged file (otherwise: FileNotFoundError in os_glance_staging_store).
      ("DEFAULT", "worker_self_reference_url", s"http://$ip:$port"),
      ("DEFAULT", "show_image_direct_url", "true"),
      ("DEFAULT", "enabled_backends", "ceph:rbd"),
      (
        "database",
        "connection",
        s"mysql+pymysql://$dbUser:${dbPassword.reveal}@$vip:${ProdSite.mysqlPort}/$dbName"
      ),
      ("keystone_authtoken", "www_authenticate_uri", s"$ksUrl"),
      ("keystone_authtoken", "auth_url", s"$ksUrl"),
      ("keystone_authtoken", "auth_type", "password"),
      ("keystone_authtoken", "project_domain_name", "Default"),
      ("keystone_authtoken", "user_domain_name", "Default"),
      ("keystone_authtoken", "project_name", "service"),
      ("keystone_authtoken", "username", "glance"),
      ("keystone_authtoken", "password", s"${glancePassword.reveal}"),
      ("keystone_authtoken", "cafile", "/etc/glance/ssl/ca.crt"),
      ("keystone_authtoken", "memcached_servers", memcachedServers),
      ("paste_deploy", "flavor", "keystone"),
      ("glance_store", "default_backend", "ceph"),
      ("ceph", "rbd_store_pool", s"$cephPool"),
      ("ceph", "rbd_store_user", ProdSite.cephGlanceUser),
      ("ceph", "rbd_store_ceph_conf", "/etc/ceph/ceph.conf"),
      ("ceph", "rbd_store_chunk_size", "8"),
      ("ceph", "store_description", "Ceph RBD images")
    )
  private def glanceApiConfText(ip: String): String = glanceApiConf(ip).render

  // The monitors' addresses come from the inventory (`cluster_ip`), as the
  // playbook's {{nodes.tst0.cluster_ip}} did.
  private val cephConf: String =
    val ips = cephMons.map { n =>
      Inventory.all
        .find(_.name == n)
        .flatMap(_.vars.get("cluster_ip"))
        .getOrElse(sys.error(s"inventory: node $n has no cluster_ip"))
    }
    s"""[global]
       |mon_host = ${ips.mkString(",")}
       |""".stripMargin

  private val cephKeyring =
    s"""[client.${ProdSite.cephGlanceUser}]
       |    key = ${cephKey.reveal}
       |""".stripMargin

  // What Kolla copies into the container, and where.
  private val configJson =
    s"""{"command": "glance-api", "config_files": [{"source": "/var/lib/kolla/config_files/glance-api.conf", "dest": "/etc/glance/glance-api.conf", "owner": "glance", "perm": "0600"}, {"source": "/var/lib/kolla/config_files/ca.crt", "dest": "/etc/glance/ssl/ca.crt", "owner": "glance", "perm": "0644"}, {"source": "/var/lib/kolla/config_files/ceph.conf", "dest": "/etc/ceph/ceph.conf", "owner": "glance", "perm": "0644"}, {"source": "/var/lib/kolla/config_files/ceph.client.${ProdSite.cephGlanceUser}.keyring", "dest": "/etc/ceph/ceph.client.${ProdSite.cephGlanceUser}.keyring", "owner": "glance", "perm": "0600"}], "permissions": [{"path": "/var/log/kolla/glance", "owner": "glance:kolla", "recurse": true}, {"path": "/var/lib/glance", "owner": "glance:glance", "recurse": true}]}
      |""".stripMargin

  // The Kolla cache as a mirror of quay.io (podman registries.conf.d drop-in).
  private val registryMirror =
    s"""[[registry]]
       |prefix = "quay.io"
       |location = "quay.io"
       |
       |[[registry.mirror]]
       |location = "$cacheHostPort"
       |insecure = true
       |""".stripMargin

  // The kolla copy of the CA is a separate file (the container mounts apiDir).
  // Mounts read-only; glance-manage reads the config only.
  private val glanceManage =
    s"podman run --rm --network host --user root --entrypoint glance-manage -v $apiDir/glance-api.conf:/etc/glance/glance-api.conf:ro,z -v $logDir:/var/log/kolla/glance:z -v $stateDir:/var/lib/glance:z $apiImage"

  private val dbSyncScript =
    s"""set -e
       |$glanceManage db_sync
       |echo "glance database synced"""".stripMargin
  private val dbStamp =
    Resource.sha256(dbSyncScript + glanceApiConfText(members.head._2))
  // Current when the stamp matches AND the database schema is current, so a
  // database dropped or replaced since the stamp was written is synced again.
  private val dbCurrent =
    s"""[ "$$(cat $stateDir/db.stamp 2>/dev/null)" = "$dbStamp" ] && $glanceManage db check >/dev/null 2>&1"""
  private val dbSyncWithStamp =
    s"""$dbSyncScript
       |echo $dbStamp > $stateDir/db.stamp""".stripMargin

  // A short shell script, like prod-keystone-admin-token: a token for admin from Keystone, then
  // one call to this node's Glance. `image-list` prints the number of images and fails unless
  // Keystone, the registration, the database and Ceph-backed Glance all work.
  private def helper(ip: String): String =
    s"""#!/bin/sh
       |set -e
       |TOKEN=$$(curl -sf --cacert $caCert -D - -o /dev/null -H 'Content-Type: application/json' -d '{"auth":{"identity":{"methods":["password"],"password":{"user":{"name":"admin","domain":{"name":"Default"},"password":"${adminPassword.reveal}"}}},"scope":{"project":{"name":"admin","domain":{"name":"Default"}}}}}' https://$vip:5000/v3/auth/tokens | tr -d '\\r' | awk -F': ' 'tolower($$1)=="x-subject-token"{print $$2}')
       |[ -n "$$TOKEN" ] || { echo "no token from Keystone" >&2; exit 1; }
       |[ "$$1" = image-list ] || { echo "usage: orphera-glance-api image-list" >&2; exit 1; }
       |BODY=$$(curl -sf -H "X-Auth-Token: $$TOKEN" http://$ip:$port/v2/images) || { echo "image list failed" >&2; exit 1; }
       |echo "images: $$(printf '%s' "$$BODY" | grep -o '"status"' | wc -l)"
       |""".stripMargin
  private val helperPath = "/usr/local/sbin/orphera-glance-api"

  def describe(target: Node): List[ApplyResource] =
    val ip = members.toMap.apply(target.name)
    val confText = glanceApiConfText(ip)
    val tools = hostPackages.map(p => pkg(p, updateCache = true))
    val podman = tools(0)
    val unit = glanceApi.unitName
    val unitService = service(unit)

    val mirrorDir = directory("/etc/containers/registries.conf.d").after(podman)
    val mirror = file(
      "/etc/containers/registries.conf.d/orphera-kolla-cache.conf",
      registryMirror,
      mode = "0644"
    ).after(mirrorDir)
    val pulled = pullImages(
      "pull the Kolla glance-api image",
      List(apiImage),
      hint = "the Image(...) in glanceApi in prod_glance_cluster.scala",
      timeout = 1800
    ).after(podman, mirror)

    val apiDirectory = directory(apiDir, mode = "0755")
    val logDirectory = directory(logDir)
    val stateDirectory = directory(stateDir)

    val conf = secretFile(
      s"$apiDir/glance-api.conf",
      Secret(confText), // it holds the database and service passwords
      mode = "0640",
      owner = "root",
      group = "root"
    ).after(apiDirectory).notifies(unitService)
    val kollaCa =
      file(caCert, caPem.reveal, mode = "0644", owner = "root", group = "root")
        .after(apiDirectory)
        .notifies(unitService)
    val cephConfFile = file(
      s"$apiDir/ceph.conf",
      cephConf,
      mode = "0644",
      owner = "root",
      group = "root"
    ).after(apiDirectory).notifies(unitService)
    val keyring = secretFile(
      s"$apiDir/ceph.client.${ProdSite.cephGlanceUser}.keyring",
      Secret(cephKeyring),
      mode = "0640",
      owner = "root",
      group = "root"
    ).after(apiDirectory).notifies(unitService)
    val configFile = file(
      s"$apiDir/config.json",
      configJson,
      mode = "0644",
      owner = "root",
      group = "root"
    ).after(apiDirectory).notifies(unitService)

    val dbSync = command(
      "glance-manage db_sync",
      dbSyncWithStamp,
      unless = dbCurrent,
      timeout = 600
    ).after(pulled, conf, logDirectory, stateDirectory)

    val unitFile = file(
      glanceApi.unitPath,
      glanceApi.render,
      mode = "0644",
      owner = "root",
      group = "root"
    ).notifies(unitService)
    val syncStep = if target.name == initNode then List(dbSync) else Nil
    val running = unitService.after(
      List(
        unitFile,
        conf,
        kollaCa,
        cephConfFile,
        keyring,
        configFile
      ) ++ syncStep*
    )

    val helperFile = secretFile(
      helperPath,
      Secret(helper(ip)), // it holds the admin and glance passwords
      mode = "0700",
      owner = "root",
      group = "root"
    )
    // Glance answers with a version document (HTTP 200 or 300) once it is up.
    val answering = waitForHttp(
      "glance answers on 9292",
      s"http://$ip:$port/",
      status = List(200, 300),
      timeout = 90,
      hint = s"see 'journalctl -xeu ${glanceApi.unitName}' and $logDir"
    ).after(running)
    // One writer: the registration in Keystone and the check that goes through it.
    val registration =
      if target.name == initNode then
        val registered = keystoneEntries(
          "register Glance in Keystone",
          "glance",
          glancePassword,
          List(KeystoneService("glance", "image", endpoint)),
          ksUrl,
          adminPassword,
          caCert
        ).after(answering, kollaCa)
        val listing = command(
          "list images through Keystone-authenticated access",
          "echo 'the image list failed: see the Keystone registration, glance-api.conf and the logs' >&2; exit 1",
          unless = s"$helperPath image-list >/dev/null 2>&1",
          timeout = 60
        ).after(registered, helperFile)
        List(registered, listing)
      else Nil

    tools ++ List(
      mirrorDir,
      mirror,
      pulled,
      apiDirectory,
      logDirectory,
      stateDirectory,
      conf,
      kollaCa,
      cephConfFile,
      keyring,
      configFile
    ) ++ syncStep ++ List(
      unitFile,
      running,
      helperFile,
      answering
    ) ++ registration
