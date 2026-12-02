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
//   orphera secrets generate prod/glance/ceph-key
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
  import Resources.*

  private val members = List(
    "prod0" -> "10.10.1.20",
    "prod1" -> "10.10.1.21",
    "prod2" -> "10.10.1.22"
  )
  override def nodes: List[String] = members.map(_._1)
  private val initNode = "prod0"
  private val port = 9292

  private val vip = "10.10.1.10"
  private val vipName = "prod.ljalbinson.com"
  private val ksUrl = s"https://$vip:5000"
  private val endpoint = s"http://$vipName:$port"

  // Keep in step with keystone_single_node.scala / kolla_cache.scala.
  private val registry = "quay.io/openstack.kolla"
  private val cacheHostPort = "tst9.ljalbinson.com:5000"

  private val adminPassword = Secrets.secret("prod/keystone/admin")
  private val dbName = "glance"
  private val dbUser = "glance"
  private val dbPassword = Secrets.secret("prod/glance/db")
  private val glancePassword = Secrets.secret("prod/glance/service")

  // Keep in step with prod_glance_ceph.scala.
  private val cephKey = Secrets.secret("prod/glance/ceph-key")
  private val cephPool = "prod-images"
  private val cephMons = List("tst0", "tst1", "tst2")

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
    List("podman", "curl", "ca-certificates", "python3")

  // The option lists of the image (glance), from catalogues/. Every section and
  // key of the file below is checked against them when this manifest is built.
  private val glanceCatalogue: Catalogue =
    Catalogues.load("glance", Set("ceph", "keystone_authtoken"))

  // Multi-store layout (enabled_backends), the form current Glance expects; the
  // store is called `ceph` and is the default.
  private val memcachedServers =
    members.map((_, ip) => s"$ip:11211").mkString(",")

  private def glanceApiConf(ip: String): ConfFile =
    ConfFile.text(s"$apiDir/glance-api.conf", glanceCatalogue)(
      ("DEFAULT", "log_dir", "/var/log/kolla/glance"),
      ("DEFAULT", "use_stderr", "true"),
      ("DEFAULT", "bind_host", ip),
      ("DEFAULT", "bind_port", port.toString),
      ("DEFAULT", "show_image_direct_url", "true"),
      ("DEFAULT", "enabled_backends", "ceph:rbd"),
      (
        "database",
        "connection",
        s"mysql+pymysql://$dbUser:${dbPassword.reveal}@$vip:3306/$dbName"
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
      ("ceph", "rbd_store_user", "prod-glance"),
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
    s"""[client.prod-glance]
       |    key = ${cephKey.reveal}
       |""".stripMargin

  // What Kolla copies into the container, and where.
  private val configJson =
    """{"command": "glance-api", "config_files": [{"source": "/var/lib/kolla/config_files/glance-api.conf", "dest": "/etc/glance/glance-api.conf", "owner": "glance", "perm": "0600"}, {"source": "/var/lib/kolla/config_files/ca.crt", "dest": "/etc/glance/ssl/ca.crt", "owner": "glance", "perm": "0644"}, {"source": "/var/lib/kolla/config_files/ceph.conf", "dest": "/etc/ceph/ceph.conf", "owner": "glance", "perm": "0644"}, {"source": "/var/lib/kolla/config_files/ceph.client.prod-glance.keyring", "dest": "/etc/ceph/ceph.client.prod-glance.keyring", "owner": "glance", "perm": "0600"}], "permissions": [{"path": "/var/log/kolla/glance", "owner": "glance:kolla", "recurse": true}, {"path": "/var/lib/glance", "owner": "glance:glance", "recurse": true}]}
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
  private val dbStamp = Resource.sha256(dbSyncScript + glanceApiConfText(members.head._2))
  // Current when the stamp matches AND the database schema is current, so a
  // database dropped or replaced since the stamp was written is synced again.
  private val dbCurrent =
    s"""[ "$$(cat $stateDir/db.stamp 2>/dev/null)" = "$dbStamp" ] && $glanceManage db check >/dev/null 2>&1"""
  private val dbSyncWithStamp =
    s"""$dbSyncScript
       |echo $dbStamp > $stateDir/db.stamp""".stripMargin

  // Standard-library Python, as in cinder_single_node.scala. Plain string filled
  // in with replace(). Subcommands:
  //   catalog | image-list | image-create | image-delete <id>
  private val apiHelperPython =
    """#!/usr/bin/python3
import json, ssl, sys, time, urllib.request, urllib.error

KS = 'https://@@KS@@/v3'
GLANCE = '@@GLANCE@@'
ADMIN_PW = '@@ADMINPW@@'
CTX = ssl.create_default_context(cafile='@@CA@@')


def call(method, url, body=None, token=None, raw=None, ctype='application/json'):
    if raw is not None:
        data = raw
    else:
        data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header('Content-Type', ctype)
    if token:
        req.add_header('X-Auth-Token', token)
    ctx = CTX if url.startswith('https') else None
    try:
        r = urllib.request.urlopen(req, context=ctx, timeout=120)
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


def get_token(user, password, project):
    body = {'auth': {'identity': {'methods': ['password'], 'password': {'user': {'name': user, 'domain': {'name': 'Default'}, 'password': password}}}, 'scope': {'project': {'name': project, 'domain': {'name': 'Default'}}}}}
    status, parsed, headers = call('POST', KS + '/auth/tokens', body)
    if status != 201:
        die('token request for %s failed: HTTP %s %s' % (user, status, parsed))
    return headers['X-Subject-Token']


def find(token, path, key):
    status, parsed, _ = call('GET', KS + path, token=token)
    items = parsed.get(key, [])
    return items[0] if items else None


def catalog():
    body = {'auth': {'identity': {'methods': ['password'], 'password': {'user': {'name': 'admin', 'domain': {'name': 'Default'}, 'password': ADMIN_PW}}}, 'scope': {'project': {'name': 'admin', 'domain': {'name': 'Default'}}}}}
    s, p, _ = call('POST', KS + '/auth/tokens', body)
    if s != 201:
        die('token request failed: HTTP %s %s' % (s, p))
    print('catalog types: ' + ' '.join(sorted(c['type'] for c in p['token']['catalog'])))


def admin_token():
    return get_token('admin', ADMIN_PW, 'admin')


def image_list():
    token = admin_token()
    s, p, _ = call('GET', GLANCE + '/v2/images', None, token)
    if s != 200:
        die('image list failed: HTTP %s %s' % (s, p))
    for img in p.get('images', []):
        print('image %s name=%s status=%s' % (img.get('id'), img.get('name'), img.get('status')))
    print('images: %d' % len(p.get('images', [])))


def image_create():
    token = admin_token()
    s, p, _ = call('POST', GLANCE + '/v2/images', {'name': 'orphera-test', 'disk_format': 'raw', 'container_format': 'bare'}, token)
    if s != 201:
        die('image create failed: HTTP %s %s' % (s, p))
    iid = p['id']
    s, p, _ = call('PUT', GLANCE + '/v2/images/%s/file' % iid, token=token, raw=b'orphera glance test image\n' * 40000, ctype='application/octet-stream')
    if s not in (200, 204):
        die('image upload failed: HTTP %s %s' % (s, p))
    status = None
    for _ in range(30):
        s, p, _ = call('GET', GLANCE + '/v2/images/' + iid, None, token)
        status = p.get('status')
        if status == 'active':
            print(iid)
            return
        if status in ('killed', 'deleted'):
            die('image %s went to %s' % (iid, status))
        time.sleep(2)
    die('image %s not active after 60s (last status %s)' % (iid, status))


def image_delete(iid):
    token = admin_token()
    s, p, _ = call('DELETE', GLANCE + '/v2/images/' + iid, None, token)
    if s not in (200, 202, 204):
        die('image delete failed: HTTP %s %s' % (s, p))
    for _ in range(30):
        s, p, _ = call('GET', GLANCE + '/v2/images/' + iid, None, token)
        if s == 404:
            print('deleted ' + iid)
            return
        time.sleep(2)
    die('image %s still present after 60s' % iid)


if __name__ == '__main__':
    cmd = sys.argv[1] if len(sys.argv) > 1 else ''
    if cmd == 'catalog':
        catalog()
    elif cmd == 'image-list':
        image_list()
    elif cmd == 'image-create':
        image_create()
    elif cmd == 'image-delete' and len(sys.argv) > 2:
        image_delete(sys.argv[2])
    else:
        die('usage: orphera-glance-api catalog | image-list | image-create | image-delete <id>')
"""

  private def helper(ip: String) =
    apiHelperPython
      .replace("@@KS@@", s"$vip:5000")
      .replace("@@GLANCE@@", s"http://$ip:$port")
      .replace("@@ADMINPW@@", adminPassword.reveal)
      .replace("@@CA@@", caCert)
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
    val kollaCa = file(caCert, caPem.reveal, mode = "0644", owner = "root", group = "root")
      .after(apiDirectory).notifies(unitService)
    val cephConfFile = file(
      s"$apiDir/ceph.conf",
      cephConf,
      mode = "0644",
      owner = "root",
      group = "root"
    ).after(apiDirectory).notifies(unitService)
    val keyring = secretFile(
      s"$apiDir/ceph.client.prod-glance.keyring",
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
      List(unitFile, conf, kollaCa, cephConfFile, keyring, configFile) ++ syncStep*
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
      mirrorDir, mirror, pulled, apiDirectory, logDirectory, stateDirectory,
      conf, kollaCa, cephConfFile, keyring, configFile
    ) ++ syncStep ++ List(unitFile, running, helperFile, answering) ++ registration
