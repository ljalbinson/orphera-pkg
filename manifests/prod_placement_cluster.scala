// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.kolla.*
import orphera.orchestrator.conf.*

// OpenStack Placement on the three nodes of the prod cloud (prod0, prod1, prod2), Kolla image
// under podman, as a declarative description (OrpheraApply). It is placement_single_node.scala
// made into three identical nodes; read that file for the long explanation of its pieces and
// prod_keystone_cluster.scala for what differs between one node and three.
//
//   orphera secrets generate prod/placement/db
//   orphera secrets generate prod/placement/service
//   orphera apply manifests/prod_placement_database.scala
//   orphera apply manifests/prod_placement_cluster.scala --check
//   orphera apply manifests/prod_placement_cluster.scala
//   orphera apply manifests/prod_mariadb_haproxy_keepalived.scala    # the VIP's port 8780
//
// Prerequisites, not checked here: the prod Galera cluster and VIP, memcached, and the prod
// Keystone (prod_keystone_cluster.scala, with its secrets from utils/prod-keystone-secrets.sh).
//
// What differs from the single node:
//   - Each node's Apache listens on the node's own address, port 8780 (plain HTTP, as before),
//     so that haproxy can hold the VIP's port 8780 on the same node.
//   - db sync runs on prod0 only, and so does the registration in Keystone (one writer; the
//     nodes are applied at the same moment). The other nodes start their service at once.
//   - The catalog entry (public, internal, admin) is http://prod.ljalbinson.com:8780, the VIP's
//     name. The checks on prod0 ask prod0's own Placement, so they do not depend on haproxy.
//   - Keystone is reached through the VIP address (https://10.10.1.10:5000), whose certificate
//     names that address, with the prod CA from the secret store (no fetch from the network).
//   - keystonemiddleware caches tokens in the three memcached servers.
object prod_placement_cluster extends OrpheraApply:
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
    def placementPort: Int = port("PROD_PORT_PLACEMENT")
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
  private val port = ProdSite.placementPort

  private val vip = ProdSite.vip
  private val vipName = ProdSite.vipName
  private val ksUrl = ProdSite.keystoneUrl
  private val endpoint = s"http://$vipName:$port"

  private val registry = ProdSite.kollaRegistry
  private val cacheHostPort = ProdSite.kollaCache

  private val adminPassword = Secrets.secret("prod/keystone/admin")
  private val dbName = "placement"
  private val dbUser = "placement"
  private val dbPassword = Secrets.secret("prod/placement/db")
  private val placementPassword = Secrets.secret("prod/placement/service")

  // The prod CA (utils/prod-keystone-secrets.sh): one line with a literal \n per newline. A name
  // never stored would be made up as a random password, so the text is checked.
  private val caPem: Secret =
    val text = Secrets.get("prod/keystone/ca-crt").replace("\\n", "\n")
    require(
      text.startsWith("-----BEGIN CERTIFICATE-----"),
      "secret prod/keystone/ca-crt is not the CA: run utils/prod-keystone-secrets.sh first"
    )
    Secret(text)

  private val apiDir = "/etc/kolla/placement-api"
  private val logDir = "/var/log/kolla/placement"
  private val stateDir = "/var/lib/orphera/placement"
  private val caCert = s"$apiDir/ca.crt"

  private val placementApi = Container(
    name = ContainerName("placement-api"),
    image = Image("placement-api", Release.R2025_1, Base.UbuntuNoble, registry),
    mounts = List(
      Mount(apiDir, "/var/lib/kolla/config_files"),
      Mount(logDir, "/var/log/kolla/placement", Access.ReadWrite)
    ),
    env = List("KOLLA_CONFIG_STRATEGY" -> "COPY_ALWAYS"),
    description = Some("Placement for the prod cloud managed by Orphera")
  )
  private val apiImage = placementApi.image.ref

  private val hostPackages =
    List("podman", "curl", "ca-certificates", "python3")

  private val placementCatalogue: Catalogue =
    Catalogues.load("placement-api", Set("keystone_authtoken"))

  private val memcachedServers =
    members.map((_, ip) => s"$ip:${ProdSite.memcachedPort}").mkString(",")

  private val placementConf: ConfFile =
    ConfFile
      .of(s"$apiDir/placement.conf", placementCatalogue)(
        ("DEFAULT", "log_dir", Value.Str("/var/log/kolla/placement")),
        ("DEFAULT", "use_stderr", Value.Bool(true)),
        ("api", "auth_strategy", Value.Str("keystone")),
        (
          "placement_database",
          "connection",
          Value.Str(
            s"mysql+pymysql://$dbUser:${dbPassword.reveal}@$vip:${ProdSite.mysqlPort}/$dbName"
          )
        ),
        ("keystone_authtoken", "www_authenticate_uri", Value.Str(ksUrl)),
        ("keystone_authtoken", "auth_url", Value.Str(ksUrl)),
        ("keystone_authtoken", "auth_type", Value.Str("password")),
        ("keystone_authtoken", "project_domain_name", Value.Str("Default")),
        ("keystone_authtoken", "user_domain_name", Value.Str("Default")),
        ("keystone_authtoken", "project_name", Value.Str("service")),
        ("keystone_authtoken", "username", Value.Str("placement")),
        ("keystone_authtoken", "password", Value.Str(placementPassword.reveal)),
        (
          "keystone_authtoken",
          "cafile",
          Value.Str("/etc/placement/ssl/ca.crt")
        ),
        ("keystone_authtoken", "memcached_servers", Value.Str(memcachedServers))
      )
      .fold(
        errs =>
          throw new RuntimeException(
            "placement.conf: " + errs.map(_.message).mkString("; ")
          ),
        identity
      )
  private val placementConfText: String = placementConf.render

  private val registryMirror =
    s"""[[registry]]
       |prefix = "quay.io"
       |location = "quay.io"
       |
       |[[registry.mirror]]
       |location = "$cacheHostPort"
       |insecure = true
       |""".stripMargin

  // The WSGI script path and the Apache flavour are read from the image. The vhost (on the
  // node's address) and config.json are generated into `out`.
  private def kollaConfigScript(out: String, ip: String): String =
    s"""set -e
       |WSGI=$$(podman run --rm --entrypoint sh $apiImage -c 'command -v placement-api')
       |if [ -z "$$WSGI" ]; then echo "placement-api not found in $apiImage" >&2; exit 1; fi
       |if podman run --rm --entrypoint sh $apiImage -c 'test -d /etc/apache2/conf-enabled'; then
       |  APACHE_CONF=/etc/apache2/conf-enabled/placement-api.conf
       |  APACHE_CMD="apache2 -DFOREGROUND"
       |else
       |  APACHE_CONF=/etc/httpd/conf.d/placement-api.conf
       |  APACHE_CMD="/usr/sbin/httpd -DFOREGROUND"
       |fi
       |echo "wsgi script: $$WSGI; apache config: $$APACHE_CONF"
       |cat > $out/placement-api.conf <<WSGICONF
       |Listen $ip:$port
       |ServerSignature Off
       |ServerTokens Prod
       |TraceEnable off
       |
       |<VirtualHost $ip:$port>
       |    ErrorLog "$logDir/placement-apache-error.log"
       |    CustomLog "$logDir/placement-apache-access.log" combined
       |    WSGIApplicationGroup %{GLOBAL}
       |    WSGIDaemonProcess placement-api group=placement processes=2 threads=1 user=placement
       |    WSGIProcessGroup placement-api
       |    WSGIScriptAlias / "$$WSGI"
       |    WSGIPassAuthorization On
       |
       |    <Directory "$$(dirname "$$WSGI")">
       |        Require all granted
       |    </Directory>
       |</VirtualHost>
       |WSGICONF
       |cat > $out/config.json <<JSON
       |{"command": "$$APACHE_CMD", "config_files": [{"source": "/var/lib/kolla/config_files/placement.conf", "dest": "/etc/placement/placement.conf", "owner": "placement", "perm": "0600"}, {"source": "/var/lib/kolla/config_files/ca.crt", "dest": "/etc/placement/ssl/ca.crt", "owner": "placement", "perm": "0644"}, {"source": "/var/lib/kolla/config_files/placement-api.conf", "dest": "$$APACHE_CONF", "owner": "placement", "perm": "0600"}], "permissions": [{"path": "/var/log/kolla/placement", "owner": "placement:kolla", "recurse": true}]}
       |JSON
       |echo "kolla config written under $out"""".stripMargin

  private def kollaFilesCurrent(ip: String) =
    s"""T=$$(mktemp -d)
       |${kollaConfigScript("$T", ip)} >/dev/null
       |R=0
       |cmp -s $$T/placement-api.conf $apiDir/placement-api.conf && cmp -s $$T/config.json $apiDir/config.json || R=1
       |rm -rf $$T
       |exit $$R""".stripMargin

  private val dbSyncScript =
    s"""set -e
       |podman run --rm --network host --user root --entrypoint placement-manage -v $apiDir/placement.conf:/etc/placement/placement.conf:ro,z -v $logDir:/var/log/kolla/placement:z $apiImage db sync
       |echo "placement database synced"""".stripMargin
  private val dbStamp = Resource.sha256(dbSyncScript + placementConfText)

  // True when the database, queried as the placement user through the VIP, has the
  // resource_providers table, using the image's own Python (which has pymysql).
  private val dbHasTables =
    s"""podman run --rm -i --network host --entrypoint sh $apiImage -c 'exec $$(head -1 "$$(command -v placement-manage)" | sed "s/^#!//") -' >/dev/null 2>&1 <<'PYEOF'
       |import sys, pymysql
       |try:
       |    c = pymysql.connect(host='$vip', user='$dbUser', password='${dbPassword.reveal}', database='$dbName')
       |    c.cursor().execute('SELECT COUNT(*) FROM resource_providers')
       |except Exception:
       |    sys.exit(1)
       |PYEOF""".stripMargin
  private val dbCurrent =
    s"""[ "$$(cat $stateDir/db.stamp 2>/dev/null)" = "$dbStamp" ] &&
       |$dbHasTables""".stripMargin
  private val dbSyncWithStamp =
    s"""$dbSyncScript
       |echo $dbStamp > $stateDir/db.stamp""".stripMargin

  // Standard-library Python: a token for admin, then one call to this node's Placement.
  // Subcommand: rp-list (the resource providers, which fails unless Keystone, the registration
  // and the database all work).
  private def apiHelperPython(ip: String): String =
    """#!/usr/bin/python3
import json, ssl, sys, urllib.request, urllib.error

KS = 'https://@@KS@@/v3'
PLACEMENT = '@@PLACEMENT@@'
ADMIN_PW = '@@ADMINPW@@'
CTX = ssl.create_default_context(cafile='@@CA@@')
MICROVERSION = {'OpenStack-API-Version': 'placement 1.30'}


def call(method, url, body=None, token=None, extra=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header('Content-Type', 'application/json')
    if token:
        req.add_header('X-Auth-Token', token)
    for k, v in (extra or {}).items():
        req.add_header(k, v)
    ctx = CTX if url.startswith('https') else None
    try:
        r = urllib.request.urlopen(req, context=ctx, timeout=60)
        status, text, headers = r.status, r.read().decode(), r.headers
    except urllib.error.HTTPError as e:
        status, text, headers = e.code, e.read().decode(), e.headers
    try:
        parsed = json.loads(text) if text else {}
    except ValueError:
        parsed = {}
    return status, parsed, headers


def die(msg):
    sys.stderr.write(msg + '\n')
    sys.exit(1)


def get_token():
    body = {'auth': {'identity': {'methods': ['password'], 'password': {'user': {'name': 'admin', 'domain': {'name': 'Default'}, 'password': ADMIN_PW}}}, 'scope': {'project': {'name': 'admin', 'domain': {'name': 'Default'}}}}}
    status, parsed, headers = call('POST', KS + '/auth/tokens', body)
    if status != 201:
        die('token request for admin failed: HTTP %s %s' % (status, parsed))
    return headers['X-Subject-Token']


def rp_list():
    token = get_token()
    s, p, _ = call('GET', PLACEMENT + '/resource_providers', None, token, MICROVERSION)
    if s != 200:
        die('resource provider list failed: HTTP %s %s' % (s, p))
    print('resource providers: %d' % len(p.get('resource_providers', [])))


if __name__ == '__main__':
    if len(sys.argv) > 1 and sys.argv[1] == 'rp-list':
        rp_list()
    else:
        die('usage: orphera-placement-api rp-list')
"""
      .replace("@@KS@@", s"$vip:5000")
      .replace("@@PLACEMENT@@", s"http://$ip:$port")
      .replace("@@ADMINPW@@", adminPassword.reveal)
      .replace("@@CA@@", caCert)
  private val helperPath = "/usr/local/sbin/orphera-placement-api"

  def describe(target: Node): List[ApplyResource] =
    val ip = members.toMap.apply(target.name)
    val tools = hostPackages.map(p => pkg(p, updateCache = true))
    val podman = tools(0)
    val unitService = service(placementApi.unitName)

    val mirrorDir = directory("/etc/containers/registries.conf.d").after(podman)
    val mirror = file(
      "/etc/containers/registries.conf.d/orphera-kolla-cache.conf",
      registryMirror,
      mode = "0644"
    ).after(mirrorDir)
    val pulled = pullImages(
      "pull the Kolla placement-api image",
      List(apiImage),
      hint = "the Image(...) in placementApi in prod_placement_cluster.scala",
      timeout = 1800
    ).after(podman, mirror)

    val apiDirectory = directory(apiDir, mode = "0755")
    val logDirectory = directory(logDir)
    val stateDirectory = directory(stateDir)

    val conf = secretFile(
      s"$apiDir/placement.conf",
      Secret(placementConfText), // it holds the database and service passwords
      mode = "0640",
      owner = "root",
      group = "root"
    ).after(apiDirectory).notifies(unitService)
    val ca =
      file(caCert, caPem.reveal, mode = "0644", owner = "root", group = "root")
        .after(apiDirectory)
        .notifies(unitService)
    val kollaFiles = command(
      "write the Apache vhost and Kolla config.json",
      kollaConfigScript(apiDir, ip),
      unless = kollaFilesCurrent(ip),
      timeout = 120
    ).after(pulled, apiDirectory, logDirectory).notifies(unitService)

    val dbSync = command(
      "placement-manage db sync",
      dbSyncWithStamp,
      unless = dbCurrent,
      timeout = 600
    ).after(pulled, conf, logDirectory, stateDirectory)

    val unitFile = file(
      placementApi.unitPath,
      placementApi.render,
      mode = "0644",
      owner = "root",
      group = "root"
    ).notifies(unitService)
    val syncStep = if target.name == initNode then List(dbSync) else Nil
    val running = unitService.after(
      List(unitFile, conf, ca, kollaFiles) ++ syncStep*
    )

    val helperFile = secretFile(
      helperPath,
      Secret(apiHelperPython(ip)), // it holds the admin password
      mode = "0700",
      owner = "root",
      group = "root"
    )
    // Placement answers its version document (HTTP 200) without a token.
    val answering = waitForHttp(
      "placement answers on its port",
      s"http://$ip:$port/",
      status = List(200),
      timeout = 90,
      hint = s"see 'journalctl -xeu ${placementApi.unitName}' and $logDir"
    ).after(running)

    // One writer: the registration in Keystone and the check that goes through it.
    val registration =
      if target.name == initNode then
        val registered = keystoneEntries(
          "register Placement in Keystone",
          "placement",
          placementPassword,
          List(KeystoneService("placement", "placement", endpoint)),
          ksUrl,
          adminPassword,
          caCert
        ).after(answering, ca)
        val listing = command(
          "list resource providers with an admin token",
          "echo 'the resource provider list failed: see the Keystone registration, placement.conf and the logs' >&2; exit 1",
          unless = s"$helperPath rp-list >/dev/null 2>&1",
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
      ca,
      kollaFiles
    ) ++ syncStep ++ List(
      unitFile,
      running,
      helperFile,
      answering
    ) ++ registration
