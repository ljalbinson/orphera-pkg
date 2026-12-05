// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.kolla.*

// OpenStack Skyline, the dashboard with a console, on the three nodes of the prod cloud (prod0, prod1, prod2) next
// to Horizon, as a declarative description (OrpheraApply). It is skyline_single_node.scala made into three
// identical nodes; read that file for the long explanation of its pieces (the image, the nginx file written from
// the Keystone catalog at every start, the PyMySQL driver, the migrations) and prod_horizon_cluster.scala and
// prod_placement_cluster.scala for what differs between one node and three.
//
//   orphera secrets generate prod/skyline/db
//   orphera secrets generate prod/skyline/service
//   orphera secrets generate prod/skyline/secret-key
//   orphera apply manifests/prod_skyline_database.scala
//   orphera apply manifests/prod_skyline_cluster.scala
//   orphera apply manifests/prod_mariadb_haproxy_keepalived.scala    # the VIP's port 9999
//
// Then open https://prod.ljalbinson.com:9999/ and sign in as `admin`, domain Default, with the password of the
// secret prod/keystone/admin (the CA is the prod Keystone CA).
//
// Prerequisites, not checked here: the prod Galera cluster and VIP, the prod Keystone (with the services you want
// in the console registered: the console shows what the catalog lists), and the image docker.io/99cloud/skyline
// reachable from the nodes (SKYLINE_IMAGE names another reference or a tag).
//
// What differs from the single node:
//   - Each node's nginx listens on the node's own address, port 9999 (the image's LISTEN_ADDRESS), so that haproxy
//     can hold the VIP's port 9999 on the same node (it passes the TLS through). The certificate is the one the
//     three Keystone nodes use (prod/keystone/server-crt and server-key): it names the VIP, its DNS name and every
//     node.
//   - The database migrations and the registration of the `skyline` user in Keystone are done on prod0 only (one
//     writer; the nodes are applied at the same moment). The other nodes wait until that user can get a token,
//     which is after the migrations, and then start.
//   - The sessions are held in the browser's cookie, signed with the secret key every node shares
//     (prod/skyline/secret-key), so any node accepts a session another made.
//   - Keystone is reached through the VIP (https://10.10.1.10:5000) and the database through the VIP's port 3306.
//   - No Prometheus (the monitoring pages stay empty) and no single sign-on (prod has no Keycloak).
//   - Each node's nginx.conf is written from the catalog when the container starts; the description restarts the
//     container whenever the catalog's public endpoints have changed since the last run.
object prod_skyline_cluster extends OrpheraApply:
  /** The prod cloud's names, addresses and ports: config/prod-site.env, which
    * utils/prod-*.sh read too.
    */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def vip: String = site.str("PROD_VIP")
    def mysqlPort: Int = port("PROD_PORT_MYSQL")
    def keystonePort: Int = port("PROD_PORT_KEYSTONE")
    def skylinePort: Int = port("PROD_PORT_SKYLINE")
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
  private val port = ProdSite.skylinePort

  private val vip = ProdSite.vip
  private val ksUrl = ProdSite.keystoneUrl
  private val region = "RegionOne"

  private val skylineImage = ExternalImage(
    sys.env.getOrElse("SKYLINE_IMAGE", "docker.io/99cloud/skyline:latest")
  )
  private val imageRef = skylineImage.ref

  private val adminPassword = Secrets.secret("prod/keystone/admin")
  private val dbName = "skyline"
  private val dbUser = "skyline"
  private val dbPassword = Secrets.secret("prod/skyline/db")
  private val skylinePassword = Secrets.secret("prod/skyline/service")
  private val secretKey = Secrets.secret("prod/skyline/secret-key")

  // The prod key material (utils/prod-keystone-secrets.sh): one line with a literal \n per newline. A name
  // never stored would be made up as a random password, so the text is checked.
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

  private val confDir = "/etc/skyline"
  private val caDir = "/etc/skyline/ca"
  private val caCert = s"$caDir/ca.crt"
  private val logDir = "/var/log/skyline"
  private val stateDir = "/var/lib/orphera/skyline"
  private val pylibDir = "/var/lib/orphera/skyline/pylib"
  private val socketDir = "/var/lib/orphera/skyline/run"
  // A copy of the node's certificate chain and key, owned by the image's user (the files below are root's).
  private val skylineTlsDir = "/var/lib/orphera/skyline/tls"
  // The certificate files this description writes on the node.
  private val tlsDir = "/etc/orphera/tls"

  // Defined after the directories above, which they read; a val used before its definition is null in an
  // object. Host network. The CA bundle is mounted unlabelled (relabelling a system file is not wanted).
  private def skylineContainer(ip: String) = Container(
    name = ContainerName("skyline"),
    image = skylineImage,
    mounts = List(
      Mount(s"$confDir/skyline.yaml", "/etc/skyline/skyline.yaml"),
      Mount(logDir, "/var/log/skyline", Access.ReadWrite),
      Mount(socketDir, "/var/lib/skyline", Access.ReadWrite),
      Mount(pylibDir, pylibDir),
      Mount(skylineTlsDir, "/etc/skyline/tls"),
      Mount(
        "/etc/ssl/certs/ca-certificates.crt",
        "/etc/ssl/certs/ca-certificates.crt",
        Access.ReadOnlyUnlabelled
      )
    ),
    env = List(
      "PYTHONPATH" -> pylibDir,
      "REQUESTS_CA_BUNDLE" -> "/etc/ssl/certs/ca-certificates.crt",
      "SSL_CERT_FILE" -> "/etc/ssl/certs/ca-certificates.crt",
      // The image's nginx serves HTTPS when these are set, on the node's own address.
      "LISTEN_ADDRESS" -> s"$ip:$port",
      "SSL_CERTFILE" -> "/etc/skyline/tls/server-chain.crt",
      "SSL_KEYFILE" -> "/etc/skyline/tls/server.key"
    ),
    description = Some("OpenStack Skyline dashboard for the prod cloud"),
    startTimeoutSeconds = 300,
    settleSeconds = 15
  )

  private val hostPackages =
    List("podman", "openssl", "curl", "ca-certificates", "python3")

  // skyline.yaml. The same names the Skyline settings reference gives.
  private val skylineYaml: String =
    s"""# Managed by Orphera (prod_skyline_cluster.scala)
       |default:
       |  database_url: mysql+pymysql://$dbUser:${dbPassword.reveal}@$vip:${ProdSite.mysqlPort}/$dbName
       |  debug: false
       |  log_dir: /var/log/skyline
       |  secret_key: ${secretKey.reveal}
       |  ssl_enabled: true
       |openstack:
       |  keystone_url: $ksUrl/v3/
       |  default_region: $region
       |  interface_type: public
       |  system_project: service
       |  system_project_domain: Default
       |  system_user_name: skyline
       |  system_user_domain: Default
       |  system_user_password: ${skylinePassword.reveal}
       |""".stripMargin

  // The documented bootstrap: the image's start script runs the migrations when KOLLA_BOOTSTRAP is set (even
  // empty) and exits.
  private val bootstrapRun =
    s"""podman rm -f skyline_bootstrap >/dev/null 2>&1 || true
       |RC=0
       |podman run --rm --name skyline_bootstrap --network host --user root -e KOLLA_BOOTSTRAP= -e PYTHONPATH=$pylibDir -e REQUESTS_CA_BUNDLE=/etc/ssl/certs/ca-certificates.crt -v $confDir/skyline.yaml:/etc/skyline/skyline.yaml:ro,z -v $logDir:/var/log/skyline:z -v $pylibDir:$pylibDir:ro,z -v /etc/ssl/certs/ca-certificates.crt:/etc/ssl/certs/ca-certificates.crt:ro $imageRef >/tmp/skyline-bootstrap.log 2>&1 || RC=$$?
       |tail -n 25 /tmp/skyline-bootstrap.log
       |if [ "$$RC" != "0" ]; then echo "skyline_bootstrap failed (exit $$RC) - the output above names the reason" >&2; exit 1; fi
       |echo "skyline database migrated"""".stripMargin
  // The migrations are current when this stamp (the step and the image) is the one the last run left, and the
  // database has tables, read as the skyline user with the image's own Python.
  private val stampValue =
    s"""echo "${Resource.sha256(
        bootstrapRun
      )}-$$(podman images -q $imageRef | head -1)""""
  private val bootstrapScript =
    s"""$bootstrapRun
       |$stampValue > $stateDir/bootstrap.stamp
       |echo "stamped"""".stripMargin
  private val migrated =
    s"""[ "$$(cat $stateDir/bootstrap.stamp 2>/dev/null)" = "$$($stampValue)" ] &&
       |podman image exists $imageRef &&
       |podman run --rm -i --network host --user root -e PYTHONPATH=$pylibDir -v $pylibDir:$pylibDir:ro,z --entrypoint sh $imageRef -c 'PY=/var/lib/kolla/venv/bin/python; [ -x "$$PY" ] || PY=$$(command -v python3); exec "$$PY" -' <<'PYEOF'
       |import sys, pymysql
       |c = pymysql.connect(host='$vip', port=${ProdSite.mysqlPort}, user='$dbUser', password='${dbPassword.reveal}', database='$dbName')
       |cur = c.cursor()
       |cur.execute("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=%s", ('$dbName',))
       |sys.exit(0 if cur.fetchone()[0] > 0 else 1)
       |PYEOF""".stripMargin

  // The other nodes wait until the skyline service user can get a token: prod0 registers it after the
  // migrations.
  private val tokenOk =
    s"""curl -sf --cacert $caCert -o /dev/null -H 'Content-Type: application/json' -d '{"auth":{"identity":{"methods":["password"],"password":{"user":{"name":"skyline","domain":{"name":"Default"},"password":"${skylinePassword.reveal}"}}},"scope":{"project":{"name":"service","domain":{"name":"Default"}}}}}' $ksUrl/v3/auth/tokens"""
  private val waitForWriter =
    s"""for i in $$(seq 1 120); do $tokenOk && exit 0; sleep 5; done
       |echo "the skyline service user never appeared in Keystone: $initNode has not finished the migrations and registration" >&2
       |exit 1""".stripMargin

  // After the container is up: if the catalog's public endpoints differ from those the last start saw,
  // restart it so nginx.conf is written again.
  private val helperPath = "/usr/local/sbin/orphera-skyline-api"
  private val catalogRestartScript =
    s"""set -e
       |NEW=$$($helperPath catalog-hash)
       |OLD=$$(cat $stateDir/catalog.sha 2>/dev/null || true)
       |if [ "$$NEW" != "$$OLD" ]; then
       |  if [ -n "$$OLD" ]; then
       |    echo "the Keystone catalog changed since the last run; restarting skyline to write nginx.conf again"
       |    systemctl restart orphera-skyline.service
       |  fi
       |  echo "$$NEW" > $stateDir/catalog.sha
       |fi
       |echo "catalog hash $$NEW"""".stripMargin
  private val catalogCurrent =
    s"""[ "$$($helperPath catalog-hash 2>/dev/null)" = "$$(cat $stateDir/catalog.sha 2>/dev/null)" ]"""

  // ---- the helper ------------------------------------------------------

  // Standard-library Python, as in the other service playbooks. Plain string filled in with replace().
  // Subcommands: catalog-hash | login-check
  private val apiHelperPython =
    """#!/usr/bin/python3
import hashlib, json, ssl, sys, urllib.error, urllib.request

KS = 'https://@@KS@@/v3'
SKY = 'https://@@IP@@:@@PORT@@'
REGION = '@@REGION@@'
ADMIN_PW = '@@ADMINPW@@'
CTX = ssl.create_default_context(cafile='@@CA@@')
# The test CA has no keyUsage extension, which Python 3.13 and later reject by default.
CTX.verify_flags &= ~getattr(ssl, 'VERIFY_X509_STRICT', 0)


def call(method, url, body=None, token=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header('Content-Type', 'application/json')
    if token:
        req.add_header('X-Auth-Token', token)
    ctx = CTX if url.startswith('https') else None
    try:
        r = urllib.request.urlopen(req, context=ctx, timeout=60)
        status, text, headers = r.status, r.read().decode(), r.headers
    except urllib.error.HTTPError as e:
        status, text, headers = e.code, e.read().decode(), e.headers
    try:
        parsed = json.loads(text) if text else {}
    except ValueError:
        parsed = {'raw': text[:300]}
    return status, parsed, headers


def die(msg):
    sys.stderr.write(msg + '\n')
    sys.exit(1)


def get_token(user, password, project):
    body = {'auth': {'identity': {'methods': ['password'], 'password': {'user': {'name': user, 'domain': {'name': 'Default'}, 'password': password}}}, 'scope': {'project': {'name': project, 'domain': {'name': 'Default'}}}}}
    status, parsed, headers = call('POST', KS + '/auth/tokens', body)
    if status != 201:
        die('token request for %s failed: HTTP %s %s' % (user, status, parsed))
    return headers['X-Subject-Token'], parsed


def catalog_hash():
    _, p = get_token('admin', ADMIN_PW, 'admin')
    rows = []
    for c in p['token']['catalog']:
        for e in c['endpoints']:
            if e['interface'] == 'public':
                rows.append('%s %s' % (c['type'], e['url']))
    print(hashlib.sha256('\n'.join(sorted(rows)).encode()).hexdigest()[:16])


def login_check():
    s, p, _ = call('GET', SKY + '/')
    if s != 200:
        die('console page: HTTP %s' % s)
    s, p, _ = call('GET', SKY + '/api/openstack/skyline/docs')
    if s != 200:
        die('API docs at /api/openstack/skyline/docs: HTTP %s %s' % (s, p))
    body = {'region': REGION, 'domain': 'Default', 'username': 'admin', 'password': ADMIN_PW}
    s, p, _ = call('POST', SKY + '/api/openstack/skyline/api/v1/login', body)
    if s != 200:
        die('login as admin failed: HTTP %s %s' % (s, p))
    print('login ok: console page, API docs and the admin login answer HTTP 200')


if __name__ == '__main__':
    cmd = sys.argv[1] if len(sys.argv) > 1 else ''
    if cmd == 'catalog-hash':
        catalog_hash()
    elif cmd == 'login-check':
        login_check()
    else:
        die('usage: orphera-skyline-api catalog-hash | login-check')
"""

  private def helper(ip: String): String =
    apiHelperPython
      .replace("@@KS@@", s"$vip:${ProdSite.keystonePort}")
      .replace("@@PORT@@", port.toString)
      .replace("@@IP@@", ip)
      .replace("@@REGION@@", region)
      .replace("@@ADMINPW@@", adminPassword.reveal)
      .replace("@@CA@@", caCert)

  private val loggedIn = s"$helperPath login-check >/dev/null 2>&1"

  def describe(target: Node): List[ApplyResource] =
    val ip = members.toMap.apply(target.name)
    val container = skylineContainer(ip)
    val tools = hostPackages.map(p => pkg(p, updateCache = true))
    val podman = tools(0)

    val pulled = pullImages(
      "pull the Skyline image",
      List(imageRef),
      hint = "SKYLINE_IMAGE or the Image in prod_skyline_cluster.scala",
      timeout = 1800
    ).after(podman)

    val confDirectory = directory(confDir)
    val caDirectory =
      directory(caDir, mode = "0755").after(confDirectory, podman)
    val logDirectory = directory(logDir)
    val state = directory(stateDir)
    val pylib = directory(pylibDir).after(state)
    val socket = directory(socketDir).after(state)
    val tlsDirectory = directory(tlsDir, mode = "0755")

    val unitService = service(container.unitName)

    // The prod CA, trusted by the host (the container mounts the host's bundle).
    val ca = serverCa(
      "fetch Keystone's CA from its TLS handshake on the VIP and trust it",
      vip,
      ProdSite.keystonePort,
      caCert,
      hint =
        "apply prod_keystone_cluster.scala and prod_mariadb_haproxy_keepalived.scala (the VIP's port 5000)"
    ).after(caDirectory, tools(1)).notifies(unitService)
    val chain = file(
      s"$tlsDir/server-chain.crt",
      serverCrt.reveal + caCrt.reveal,
      mode = "0644",
      owner = "root",
      group = "root"
    ).after(tlsDirectory)
    val key = secretFile(
      s"$tlsDir/server.key",
      serverKey,
      mode = "0600",
      owner = "root",
      group = "root"
    ).after(tlsDirectory)
    // The key goes to a directory of Skyline's own, owned by the user the image runs as, whoever that is.
    val tlsCopy = copyForImageUser(
      "give Skyline its copy of the certificate and key",
      imageRef,
      skylineTlsDir,
      List(
        s"$tlsDir/server-chain.crt" -> "0644",
        s"$tlsDir/server.key" -> "0600"
      )
    ).after(chain, key, pulled, state).notifies(unitService)

    val helperFile = secretFile(
      helperPath,
      Secret(helper(ip)), // it holds the admin password
      mode = "0700",
      owner = "root",
      group = "root"
    ).after(ca)

    // PyMySQL goes into pylibDir with the image's own Python, so it matches the Python in the container.
    val driver = pythonPackagesInImage(
      "install the PyMySQL driver with the image's Python",
      skylineImage.ref,
      pylibDir,
      List("PyMySQL"),
      "pymysql"
    ).after(pulled, pylib)

    val config = secretFile(
      s"$confDir/skyline.yaml",
      Secret(
        skylineYaml
      ), // it holds the database and service passwords and the session key
      mode = "0600",
      owner = "root",
      group = "root"
    ).after(confDirectory).notifies(unitService)

    val unitFile = file(
      container.unitPath,
      container.render,
      mode = "0644",
      owner = "root",
      group = "root"
    ).notifies(unitService)

    // One writer: the migrations, then the registration of the service user in Keystone. The other nodes
    // wait for that user to get a token.
    val writer: List[ApplyResource] =
      if target.name == initNode then
        val bootstrap = command(
          "skyline_bootstrap (database migrations)",
          bootstrapScript,
          unless = migrated,
          timeout = 600
        ).after(pulled, config, driver, ca, logDirectory, state)
        val registered = keystoneEntries(
          "register the Skyline user in Keystone",
          "skyline",
          skylinePassword,
          Nil,
          ksUrl,
          adminPassword,
          caCert
        ).after(ca, bootstrap)
        List(bootstrap, registered)
      else
        List(
          command(
            s"wait for $initNode's migrations and Keystone registration",
            waitForWriter,
            unless = tokenOk,
            timeout = 660
          ).after(ca)
        )

    val running = unitService.after(
      List(
        pulled,
        config,
        ca,
        tlsCopy,
        driver,
        unitFile,
        logDirectory,
        socket,
        pylib
      ) ++ writer*
    )
    val catalogRestart = command(
      "restart skyline if the Keystone catalog changed",
      catalogRestartScript,
      unless = catalogCurrent,
      timeout = 180
    ).after(running, helperFile)
    val answering = waitForHttp(
      "skyline answers on its port",
      s"https://$ip:$port/",
      ca = caCert,
      timeout = 180,
      hint = s"see 'journalctl -xeu ${container.unitName}' and $logDir"
    ).after(catalogRestart)
    val login = command(
      "the console, the API docs and an admin login answer",
      s"$helperPath login-check",
      unless = loggedIn,
      timeout = 120
    ).after(answering, helperFile)

    tools ++ List(
      pulled,
      confDirectory,
      caDirectory,
      logDirectory,
      state,
      pylib,
      socket,
      tlsDirectory,
      ca,
      chain,
      key,
      tlsCopy,
      helperFile,
      driver,
      config,
      unitFile
    ) ++ writer ++ List(running, catalogRestart, answering, login)
