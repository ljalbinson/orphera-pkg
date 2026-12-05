// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.kolla.*
import orphera.orchestrator.conf.*

// OpenStack Keystone on the three nodes of the prod cloud (prod0, prod1, prod2), TLS, from the
// Kolla image, as a declarative description (OrpheraApply). It is keystone_single_node.scala made
// into three identical nodes; read that file for the long explanation of the Kolla pieces.
//
//   utils/prod-keystone-secrets.sh                      # once: the CA, the certificate, the keys
//   orphera secrets generate prod/keystone/db
//   orphera secrets generate prod/keystone/admin
//   orphera apply manifests/prod_keystone_database.scala
//   orphera apply manifests/prod_keystone_cluster.scala --check
//   orphera apply manifests/prod_keystone_cluster.scala
//
// Prerequisites, not checked here: the prod Galera cluster and its VIP (prod_mariadb_*), memcached
// (prod_memcached_cluster.scala) and the database (prod_keystone_database.scala).
//
// What differs from the single node:
//   - One shared identity. The CA, the server certificate and key (valid for the VIP name, the
//     VIP and all three nodes) and the fernet and credential keys are made once by
//     utils/prod-keystone-secrets.sh and held in the secret store; every node gets the same
//     files. No key is made on a node, so no copying between nodes is needed, and a token issued
//     by one node is valid on the others. The files are copied into the container by Kolla at
//     start (config.json), so no host directory is owned by the container's user.
//   - Apache listens on the node's own address, port 5000 (not on every address), so that
//     haproxy can later hold the VIP's port 5000 on the same node.
//   - db_sync and bootstrap run on prod0 only. The nodes are applied at the same moment, so the
//     others do not wait for them: their Keystone starts at once and serves the version
//     document, and answers logins as soon as the database has its tables.
//   - Memcached: the token and catalog caches use the three memcached servers.
//   - The public, internal and admin endpoints are at the VIP name (prod.ljalbinson.com, an A
//     record for 10.10.1.10), where haproxy (a later step) will front the three nodes.
//   - No federation or WebSSO yet.
//
// Each node's Keystone is checked directly at its own address; the VIP is not involved here.
//
// Layout on each node (root-owned):
//   /etc/kolla/keystone/        mounted read-only into the container
//       config.json keystone.conf wsgi-keystone.conf
//       ssl/{server-chain.crt,server.key,ca.crt}  fernet-keys/0  credential-keys/0
//   /var/log/kolla/keystone/    logs
//   /var/lib/orphera/keystone/init.stamp            (prod0)
//   /etc/systemd/system/orphera-keystone.service
//   /usr/local/sbin/prod-keystone-admin-token
object prod_keystone_cluster extends OrpheraApply:
  /** The prod cloud's names, addresses and ports: config/prod-site.env, which
    * utils/prod-*.sh read too.
    */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def vip: String = site.str("PROD_VIP")
    def vipName: String = site.str("PROD_VIP_NAME")
    def kollaRegistry: String = site.str("PROD_KOLLA_REGISTRY")
    def kollaCache: String = site.str("PROD_KOLLA_CACHE")
    def mysqlPort: Int = port("PROD_PORT_MYSQL")
    def keystonePort: Int = port("PROD_PORT_KEYSTONE")
    def memcachedPort: Int = port("PROD_PORT_MEMCACHED")
    private def port(key: String): Int = site.int(key, 1, 65535)
    def controlNodes: List[(String, String)] = site.nodes("PROD_CONTROL_NODES")
    def controlNames: List[String] = controlNodes.map(_._1)

    /** The node that does the one-writer steps. */
    def initNode: String =
      site
        .get("PROD_INIT_NODE")
        .getOrElse(controlNames.headOption.getOrElse(""))

  import Resources.*

  private val members = ProdSite.controlNodes
  override def nodes: List[String] = members.map(_._1)
  private val initNode = ProdSite.initNode

  private val vip = ProdSite.vip
  private val vipName = ProdSite.vipName
  private val endpoint = s"https://$vipName:${ProdSite.keystonePort}/v3/"

  private val registry = ProdSite.kollaRegistry
  private val cacheHostPort = ProdSite.kollaCache

  private val dbName = "keystone"
  private val dbUser = "keystone"
  private val dbPassword = Secrets.secret("prod/keystone/db")
  private val adminPassword = Secrets.secret("prod/keystone/admin")

  // The shared key material (utils/prod-keystone-secrets.sh): a PEM file is held as one line
  // with a literal \n. A name that was never stored would be made up as a random password by
  // the store, so the text is checked.
  private def stored(name: String, begin: String): Secret =
    val text = Secrets.get(name).replace("\\n", "\n")
    require(
      text.startsWith(begin),
      s"secret $name is not what utils/prod-keystone-secrets.sh stores: run it first"
    )
    Secret(text)
  private val caCrt =
    stored("prod/keystone/ca-crt", "-----BEGIN CERTIFICATE-----")
  private val serverCrt =
    stored("prod/keystone/server-crt", "-----BEGIN CERTIFICATE-----")
  private val serverKey =
    stored("prod/keystone/server-key", "-----BEGIN PRIVATE KEY-----")
  private def fernetKey(name: String): Secret =
    val text = Secrets.get(name).trim
    require(
      text.length == 44 && text.endsWith("="),
      s"secret $name is not a fernet key: run utils/prod-keystone-secrets.sh first"
    )
    Secret(text + "\n")
  private val fernet = fernetKey("prod/keystone/fernet-key")
  private val credential = fernetKey("prod/keystone/credential-key")

  private val confDir = "/etc/kolla/keystone"
  private val sslDir = s"$confDir/ssl"
  private val fernetDir = s"$confDir/fernet-keys"
  private val credentialDir = s"$confDir/credential-keys"
  private val dataDir = "/var/lib/orphera/keystone"
  private val logDir = "/var/log/kolla/keystone"
  private val caFile = s"$sslDir/ca.crt"

  private val keystoneContainer = Container(
    name = ContainerName("keystone"),
    image = Image("keystone", Release.R2025_1, Base.UbuntuNoble, registry),
    mounts = List(
      Mount(confDir, "/var/lib/kolla/config_files"),
      Mount(logDir, "/var/log/kolla/keystone", Access.ReadWrite)
    ),
    env = List("KOLLA_CONFIG_STRATEGY" -> "COPY_ALWAYS"),
    description = Some("Keystone for the prod cloud managed by Orphera"),
    settleSeconds = 5
  )
  private val image = keystoneContainer.image.ref

  private val hostPackages = List("podman", "curl", "ca-certificates")

  private val keystoneCatalogue: Catalogue =
    Catalogues.load("keystone", Set.empty[String])

  private val memcachedServers =
    members.map((_, ip) => s"$ip:${ProdSite.memcachedPort}").mkString(",")

  private val keystoneConf: ConfFile =
    ConfFile.text(s"$confDir/keystone.conf", keystoneCatalogue)(
      ("DEFAULT", "log_dir", "/var/log/kolla/keystone"),
      ("DEFAULT", "use_stderr", "true"),
      (
        "database",
        "connection",
        s"mysql+pymysql://$dbUser:${dbPassword.reveal}@$vip:${ProdSite.mysqlPort}/$dbName"
      ),
      ("cache", "enabled", "true"),
      ("cache", "backend", "oslo_cache.memcache_pool"),
      ("cache", "memcache_servers", memcachedServers),
      ("token", "provider", "fernet"),
      ("auth", "methods", "password,token,application_credential")
    )
  private val keystoneConfText: String = keystoneConf.render

  // Where keystone-wsgi-public lives and which Apache flavour the image has, worked out from the
  // image; then the vhost (on the node's address) and Kolla's config.json.
  private def kollaConfigScript(out: String, ip: String): String =
    s"""set -e
       |WSGI=$$(podman run --rm --entrypoint sh $image -c 'command -v keystone-wsgi-public')
       |if [ -z "$$WSGI" ]; then echo "keystone-wsgi-public not found in $image" >&2; exit 1; fi
       |if podman run --rm --entrypoint sh $image -c 'test -d /etc/apache2/conf-enabled'; then
       |  APACHE_CONF=/etc/apache2/conf-enabled/wsgi-keystone.conf
       |  APACHE_CMD="apache2"
       |else
       |  APACHE_CONF=/etc/httpd/conf.d/wsgi-keystone.conf
       |  APACHE_CMD="/usr/sbin/httpd"
       |fi
       |SSLMOD=$$(podman run --rm --entrypoint sh $image -c 'ls /usr/lib/apache2/modules/mod_ssl.so /etc/httpd/modules/mod_ssl.so /usr/lib64/httpd/modules/mod_ssl.so 2>/dev/null | head -n 1')
       |if [ -z "$$SSLMOD" ]; then echo "mod_ssl.so not found in $image" >&2; exit 1; fi
       |echo "wsgi script: $$WSGI; apache config: $$APACHE_CONF; mod_ssl: $$SSLMOD"
       |cat > $out/wsgi-keystone.conf <<WSGICONF
       |<IfModule !ssl_module>
       |LoadModule ssl_module $$SSLMOD
       |</IfModule>
       |Listen $ip:${ProdSite.keystonePort}
       |ServerSignature Off
       |ServerTokens Prod
       |TraceEnable off
       |
       |<VirtualHost $ip:${ProdSite.keystonePort}>
       |    ErrorLog "$logDir/keystone-apache-public-error.log"
       |    CustomLog "$logDir/keystone-apache-public-access.log" combined
       |    WSGIApplicationGroup %{GLOBAL}
       |    WSGIDaemonProcess keystone-public group=keystone processes=2 threads=1 user=keystone
       |    WSGIProcessGroup keystone-public
       |    WSGIScriptAlias / "$$WSGI"
       |    WSGIPassAuthorization On
       |
       |    SSLEngine on
       |    SSLCertificateFile /etc/keystone/ssl/server.crt
       |    SSLCertificateKeyFile /etc/keystone/ssl/server.key
       |
       |    <Directory "$$(dirname "$$WSGI")">
       |        Require all granted
       |    </Directory>
       |</VirtualHost>
       |WSGICONF
       |cat > $out/config.json <<JSON
       |{
       |  "command": "$$APACHE_CMD",
       |  "config_files": [
       |    {"source": "/var/lib/kolla/config_files/keystone.conf", "dest": "/etc/keystone/keystone.conf", "owner": "keystone", "perm": "0600"},
       |    {"source": "/var/lib/kolla/config_files/wsgi-keystone.conf", "dest": "$$APACHE_CONF", "owner": "keystone", "perm": "0600"},
       |    {"source": "/var/lib/kolla/config_files/ssl/server-chain.crt", "dest": "/etc/keystone/ssl/server.crt", "owner": "keystone", "perm": "0644"},
       |    {"source": "/var/lib/kolla/config_files/ssl/server.key", "dest": "/etc/keystone/ssl/server.key", "owner": "keystone", "perm": "0600"},
       |    {"source": "/var/lib/kolla/config_files/ssl/ca.crt", "dest": "/etc/keystone/ssl/ca.crt", "owner": "keystone", "perm": "0644"},
       |    {"source": "/var/lib/kolla/config_files/fernet-keys/0", "dest": "/etc/keystone/fernet-keys/0", "owner": "keystone", "perm": "0600"},
       |    {"source": "/var/lib/kolla/config_files/credential-keys/0", "dest": "/etc/keystone/credential-keys/0", "owner": "keystone", "perm": "0600"}
       |  ],
       |  "permissions": [
       |    {"path": "/var/log/kolla/keystone", "owner": "keystone:kolla", "recurse": true}
       |  ]
       |}
       |JSON
       |echo "kolla config written to $out"""".stripMargin

  // db_sync and bootstrap, in a one-off container with keystone.conf and the (read-only) key
  // directories: bootstrap refuses to run without a fernet key repository.
  // db_sync is idempotent; bootstrap re-asserts the admin user and endpoints.
  private val initScript =
    s"""set -e
       |mkdir -p $dataDir $logDir
       |ks() {
       |  podman run --rm --network host --user root --entrypoint keystone-manage -v $confDir/keystone.conf:/etc/keystone/keystone.conf:ro,z -v $fernetDir:/etc/keystone/fernet-keys:ro,z -v $credentialDir:/etc/keystone/credential-keys:ro,z -v $logDir:/var/log/kolla/keystone:z $image "$$@"
       |}
       |ks db_sync
       |ks bootstrap --bootstrap-password '${adminPassword.reveal}' --bootstrap-admin-url $endpoint --bootstrap-internal-url $endpoint --bootstrap-public-url $endpoint --bootstrap-region-id RegionOne
       |echo "keystone database and bootstrap done"""".stripMargin

  private val registryMirror =
    s"""[[registry]]
       |prefix = "quay.io"
       |location = "quay.io"
       |
       |[[registry.mirror]]
       |location = "$cacheHostPort"
       |insecure = true
       |""".stripMargin

  private def kollaFilesCurrent(ip: String) =
    s"""T=$$(mktemp -d)
       |${kollaConfigScript("$T", ip)}
       |R=0
       |cmp -s $$T/wsgi-keystone.conf $confDir/wsgi-keystone.conf && cmp -s $$T/config.json $confDir/config.json || R=1
       |rm -rf $$T
       |exit $$R""".stripMargin

  private val initStamp = Resource.sha256(initScript + keystoneConfText)
  private val initCurrent =
    s"""[ "$$(cat $dataDir/init.stamp 2>/dev/null)" = "$initStamp" ] && podman run --rm --network host --user root --entrypoint keystone-manage -v $confDir/keystone.conf:/etc/keystone/keystone.conf:ro,z -v $logDir:/var/log/kolla/keystone:z $image db_sync --check >/dev/null 2>&1"""
  private val initWithStamp =
    s"""$initScript
       |echo $initStamp > $dataDir/init.stamp""".stripMargin

  // Prints a scoped admin token on stdout, asking this node's own Keystone.
  private def tokenHelper(ip: String) =
    s"""#!/bin/sh
       |curl -s --cacert $caFile -D - -o /dev/null -H 'Content-Type: application/json' -d '{"auth":{"identity":{"methods":["password"],"password":{"user":{"name":"admin","domain":{"name":"Default"},"password":"${adminPassword.reveal}"}}},"scope":{"project":{"name":"admin","domain":{"name":"Default"}}}}}' https://$ip:${ProdSite.keystonePort}/v3/auth/tokens | tr -d '\\r' | awk -F': ' 'tolower($$1)=="x-subject-token"{print $$2}'
       |""".stripMargin

  private val tokenHelperPath = "/usr/local/sbin/prod-keystone-admin-token"
  private val canAuthenticate = s"""[ -n "$$($tokenHelperPath)" ]"""

  def describe(target: Node): List[ApplyResource] =
    val ip = members.toMap.apply(target.name)
    val tools = hostPackages.map(p => pkg(p, updateCache = true))
    val podman = tools(0)
    val unitService = service(keystoneContainer.unitName)

    val mirrorDir = directory("/etc/containers/registries.conf.d").after(podman)
    val mirror = file(
      "/etc/containers/registries.conf.d/orphera-kolla-cache.conf",
      registryMirror,
      mode = "0644"
    ).after(mirrorDir)
    val pulled = pullImages(
      "pull the Kolla keystone image",
      List(image),
      hint =
        "the Image(...) in keystoneContainer in prod_keystone_cluster.scala",
      timeout = 1200
    ).after(podman, mirror)

    val confDirectory = directory(confDir, mode = "0755")
    val sslDirectory = directory(sslDir, mode = "0755").after(confDirectory)
    val fernetDirectory =
      directory(fernetDir, mode = "0700").after(confDirectory)
    val credentialDirectory =
      directory(credentialDir, mode = "0700").after(confDirectory)
    val logDirectory = directory(logDir, mode = "0755")

    val ca =
      file(caFile, caCrt.reveal, mode = "0644", owner = "root", group = "root")
        .after(sslDirectory)
        .notifies(unitService)
    val chain = file(
      s"$sslDir/server-chain.crt",
      serverCrt.reveal + caCrt.reveal,
      mode = "0644",
      owner = "root",
      group = "root"
    ).after(sslDirectory).notifies(unitService)
    val key = secretFile(
      s"$sslDir/server.key",
      serverKey,
      mode = "0600",
      owner = "root",
      group = "root"
    ).after(sslDirectory).notifies(unitService)
    val fernetFile = secretFile(
      s"$fernetDir/0",
      fernet,
      mode = "0600",
      owner = "root",
      group = "root"
    ).after(fernetDirectory).notifies(unitService)
    val credentialFile = secretFile(
      s"$credentialDir/0",
      credential,
      mode = "0600",
      owner = "root",
      group = "root"
    ).after(credentialDirectory).notifies(unitService)
    val trust = trustedCa(
      "add the prod Keystone CA to the system trust store",
      caFile,
      "orphera-prod-ca"
    )
      .after(ca)

    val conf = secretFile(
      s"$confDir/keystone.conf",
      Secret(keystoneConfText), // it holds the database password
      mode = "0640",
      owner = "root",
      group = "root"
    ).after(confDirectory).notifies(unitService)
    val kollaFiles = command(
      "write the Apache vhost and Kolla config.json",
      kollaConfigScript(confDir, ip),
      unless = kollaFilesCurrent(ip),
      timeout = 300
    ).after(pulled, confDirectory, sslDirectory, logDirectory)
      .notifies(unitService)

    val unitFile = file(
      keystoneContainer.unitPath,
      keystoneContainer.render,
      mode = "0644",
      owner = "root",
      group = "root"
    ).notifies(unitService)

    val init =
      if target.name == initNode then
        val dir = directory(dataDir, mode = "0755")
        List(
          dir,
          command(
            "db_sync and bootstrap",
            initWithStamp,
            unless = initCurrent,
            timeout = 600
          ).after(pulled, conf, logDirectory, dir)
        )
      else Nil

    val running = unitService.after(
      List(
        unitFile,
        kollaFiles,
        ca,
        chain,
        key,
        fernetFile,
        credentialFile,
        conf
      ) ++ init.lastOption.toList*
    )
    val tokenHelperFile = secretFile(
      tokenHelperPath,
      Secret(tokenHelper(ip)), // it holds the admin password
      mode = "0700",
      owner = "root",
      group = "root"
    )
    val answering = waitForHttp(
      "keystone answers over TLS",
      s"https://$ip:${ProdSite.keystonePort}/v3/",
      ca = caFile,
      contains = "\"version\"",
      timeout = 90,
      hint = s"see 'journalctl -xeu ${keystoneContainer.unitName}' and $logDir"
    ).after(running, ca)
    // Only on the node that made the database: the others may be applied before it has tables.
    val authenticating =
      if target.name == initNode then
        List(
          command(
            "the admin can authenticate",
            "echo 'no token returned by keystone: see the database, keystone.conf and the logs' >&2; exit 1",
            unless = canAuthenticate
          ).after(answering, tokenHelperFile)
        )
      else Nil

    tools ++ List(
      mirrorDir,
      mirror,
      pulled,
      confDirectory,
      sslDirectory,
      fernetDirectory,
      credentialDirectory,
      logDirectory,
      ca,
      chain,
      key,
      fernetFile,
      credentialFile,
      trust,
      conf,
      kollaFiles
    ) ++ init ++ List(
      unitFile,
      running,
      tokenHelperFile,
      answering
    ) ++ authenticating
