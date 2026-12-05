// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.kolla.*

// OpenStack Trove (database as a service) on the three control nodes of the prod cloud (prod0, prod1,
// prod2), Kolla images under podman, as a declarative description (OrpheraApply). It is
// trove_single_node.scala made into three identical nodes, in the way prod_designate_cluster.scala is
// designate_single_node.scala made into three; read those files for the long explanations.
//
//   orphera secrets generate prod/trove/db prod/trove/service prod/trove/rabbit   # utils/prod-build.sh does this
//   orphera apply manifests/prod_trove_database.scala             # the trove database and user (prod0)
//   orphera apply manifests/prod_trove_rabbitmq.scala             # the `trove` vhost and user on RabbitMQ (prod0)
//   orphera apply manifests/prod_trove_cluster.scala --check
//   orphera apply manifests/prod_trove_cluster.scala
//   orphera apply manifests/prod_mariadb_haproxy_keepalived.scala # the VIP's port 8779
//   orphera apply manifests/prod_trove_guest_image.scala          # builds the guest image on tst21, uploads it to prod
//   orphera apply manifests/prod_trove_datastore.scala            # registers the mysql datastore (prod0)
//
// Prerequisites, not checked here: the prod Galera cluster and VIP, RabbitMQ, the prod Keystone, Glance, Nova
// with compute nodes, Neutron with the provider network, Cinder.
//
// What it builds, on each node: trove-api on the node's own address, port 8779 (so that haproxy holds the VIP's
// port 8779; the catalog entry is http://prod.ljalbinson.com:8779/v1.0/$(tenant_id)s), trove-taskmanager and
// trove-conductor, all three reading one trove.conf. The taskmanager also gives every guest a
// trove-guestagent.conf.
//
// How a guest works, and what prod needs for it (the assumptions to check):
//   - A guest is a Nova server booted from the Trove guest image (prod_trove_guest_image.scala). Its guest
//     agent runs the database as a container (MySQL from Docker Hub) and talks to the control plane over
//     RabbitMQ: the vhost `trove` and the user `trove` (prod_trove_rabbitmq.scala), not the `openstack`
//     user of the `/` vhost, since the guests are tenants' servers and must not hold the credentials of the
//     control plane's own bus. So a guest must reach the three RabbitMQ nodes (port 5672) and Docker Hub: the
//     provider network has to route to the control nodes' addresses and to the Internet.
//   - The guests' management network is the provider network, found by name (PROD_PROVIDER_NETWORK of
//     config/prod-site.env, or TROVE_MGMT_NETWORK in the environment of the run). The description makes a
//     security group `trove-mgmt` (ssh and ping in) and a keypair `trove-mgmt` of the trove user in project
//     `service`, where Trove makes its guests; the private key stays in /var/lib/orphera/trove/trove-mgmt.pem
//     on prod0 for troubleshooting. `default_neutron_networks` is the same network.
//   - The queues are quorum queues on both sides (rabbit_quorum_queue in trove.conf and in the guests' file):
//     the two must agree, or the broker refuses the second declaration.
//
// What differs from the single node:
//   - The database sync, the registration in Keystone and the guest security group and key pair run on prod0
//     only (one writer; the nodes are applied at the same moment). The other nodes wait until the `trove`
//     service user can get a token and the database has its tables, then read the ids of the management
//     network and the group (mgmt-state) themselves.
//   - Messages go through the three RabbitMQ nodes.
//   - Each node's trove.conf names its own address (bind_host); the rest is the same on all of them.
//
// Not in this version: backups to Swift, replication, the Trove dashboard, DNS records for instances.
object prod_trove_cluster extends OrpheraApply:
  /** The prod cloud's names, addresses and ports: config/prod-site.env, which
    * utils/prod-*.sh read too.
    */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def vip: String = site.str("PROD_VIP")
    def vipName: String = site.str("PROD_VIP_NAME")
    def kollaRegistry: String = site.str("PROD_KOLLA_REGISTRY")
    def kollaCache: String = site.str("PROD_KOLLA_CACHE")
    def providerNetwork: String = site.str("PROD_PROVIDER_NETWORK")
    def mysqlPort: Int = port("PROD_PORT_MYSQL")
    def keystonePort: Int = port("PROD_PORT_KEYSTONE")
    def trovePort: Int = port("PROD_PORT_TROVE")
    def rabbitPort: Int = port("PROD_PORT_RABBIT")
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
  private val trovePort = ProdSite.trovePort

  private val vip = ProdSite.vip
  private val vipName = ProdSite.vipName
  // The catalog entry: through haproxy on the VIP.
  private val troveUrl = s"http://$vipName:$trovePort"
  private val ksUrl = ProdSite.keystoneUrl

  // Keep in step with the other prod manifests.
  private val registry = ProdSite.kollaRegistry
  private val cacheHostPort = ProdSite.kollaCache

  // The `trove` vhost and user of prod_trove_rabbitmq.scala, on all three nodes.
  private val rabbitVhost = "trove"
  private val rabbitUser = "trove"
  private val troveRabbitPassword = Secrets.secret("prod/trove/rabbit")
  private val rabbitHosts: String = members
    .map((_, ip) =>
      s"$rabbitUser:${troveRabbitPassword.reveal}@$ip:${ProdSite.rabbitPort}"
    )
    .mkString(",")
  private val transportUrl = s"rabbit://$rabbitHosts/$rabbitVhost"

  private val adminPassword = Secrets.secret("prod/keystone/admin")
  private val dbName = "trove"
  private val dbUser = "trove"
  private val dbPassword = Secrets.secret("prod/trove/db")
  private val trovePassword = Secrets.secret("prod/trove/service")

  // The network the guests use for their management port, by name.
  private val mgmtNetwork = sys.env
    .get("TROVE_MGMT_NETWORK")
    .map(_.trim)
    .filter(_.nonEmpty)
    .getOrElse(ProdSite.providerNetwork)

  private val confRoot = "/etc/kolla"
  private val srcDir = "/etc/kolla/trove"
  private val caDir = "/etc/kolla/trove-ca"
  private val caCert = s"$caDir/ca.crt"
  private val logDir = "/var/log/kolla/trove"
  private val stateDir = "/var/lib/orphera/trove"
  private val hostCaBundle = "/etc/ssl/certs/ca-certificates.crt"
  private val helperPath = "/usr/local/sbin/orphera-trove-api"

  private def kolla(service: String): Image =
    Image(service, Release.R2025_1, Base.UbuntuNoble, registry)

  private val serviceNames =
    List("trove-api", "trove-taskmanager", "trove-conductor")

  // The host's CA bundle has Keystone's CA in it (the `ca` step): the clients in the containers verify
  // Keystone's certificate through it. Defined after confRoot, logDir, stateDir and hostCaBundle, which it
  // reads; a val used before its definition is null in an object.
  private def troveContainer(service: String): Container =
    Container(
      name = ContainerName(service),
      image = kolla(service),
      mounts = List(
        Mount(s"$confRoot/$service", "/var/lib/kolla/config_files"),
        Mount(logDir, "/var/log/kolla/trove", Access.ReadWrite),
        Mount(s"$stateDir/trove", "/var/lib/trove", Access.ReadWrite),
        Mount(hostCaBundle, hostCaBundle, Access.ReadOnlyUnlabelled)
      ),
      env = List(
        "KOLLA_CONFIG_STRATEGY" -> "COPY_ALWAYS",
        "REQUESTS_CA_BUNDLE" -> hostCaBundle,
        "SSL_CERT_FILE" -> hostCaBundle
      ),
      description =
        Some(s"Trove ($service) for the prod cloud managed by Orphera"),
      after = List("orphera-rabbitmq.service")
    )

  private val containers: List[Container] = serviceNames.map(troveContainer)
  private val apiImage = kolla("trove-api").ref

  private val hostPackages =
    List("podman", "openssl", "curl", "ca-certificates", "python3")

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

  private val images = containers.map(_.image.ref)

  // ---- configuration ---------------------------------------------------

  // @@MGMTNET@@ and @@MGMTSG@@ are put in on the node from $stateDir/mgmt.json, which the helper's
  // `mgmt-state` writes (see `render` below).
  private def troveConfTemplate(ip: String): String =
    s"""# Managed by Orphera (prod_trove_cluster.scala)
       |[DEFAULT]
       |bind_host = $ip
       |bind_port = $trovePort
       |transport_url = $transportUrl
       |control_exchange = trove
       |auth_strategy = keystone
       |log_dir = /var/log/kolla/trove
       |use_stderr = true
       |network_driver = trove.network.neutron.NeutronDriver
       |taskmanager_manager = trove.taskmanager.manager.Manager
       |management_networks = @@MGMTNET@@
       |management_security_groups = @@MGMTSG@@
       |default_neutron_networks = @@MGMTNET@@
       |nova_keypair = trove-mgmt
       |cinder_volume_type = __DEFAULT__
       |guest_config = /etc/trove/trove-guestagent.conf
       |
       |[database]
       |connection = mysql+pymysql://$dbUser:${dbPassword.reveal}@$vip:${ProdSite.mysqlPort}/$dbName
       |# haproxy on the VIP closes connections idle for 30 s; recycle older pooled ones before they are reused
       |connection_recycle_time = 20
       |
       |[oslo_messaging_rabbit]
       |rabbit_quorum_queue = true
       |
       |[keystone_authtoken]
       |www_authenticate_uri = $ksUrl
       |auth_url = $ksUrl
       |auth_type = password
       |project_domain_name = Default
       |user_domain_name = Default
       |project_name = service
       |username = trove
       |password = ${trovePassword.reveal}
       |cafile = /etc/trove/ssl/ca.crt
       |
       |[service_credentials]
       |auth_url = $ksUrl
       |username = trove
       |password = ${trovePassword.reveal}
       |user_domain_name = Default
       |project_name = service
       |project_domain_name = Default
       |region_name = RegionOne
       |
       |[oslo_concurrency]
       |lock_path = /var/lib/trove/tmp
       |""".stripMargin

  // What the taskmanager gives each guest, with the guest's own id and datastore settings added. The guests
  // reach the three RabbitMQ nodes over the provider network.
  private val guestConf: String =
    s"""# Managed by Orphera (prod_trove_cluster.scala)
       |[DEFAULT]
       |transport_url = $transportUrl
       |control_exchange = trove
       |use_stderr = true
       |
       |[oslo_messaging_rabbit]
       |rabbit_quorum_queue = true
       |""".stripMargin

  private val template = s"$srcDir/trove.conf.tmpl"

  // The directories that hold a rendered trove.conf: /etc/kolla/trove (trove_guest_image.scala mounts the file
  // from there) and one per service.
  private val renderedDirs =
    srcDir :: serviceNames.map(s => s"$confRoot/$s")

  // Fills the placeholders of the template from mgmt.json into $T/trove.conf. Exits 1 when mgmt.json is missing or has no ids.
  private val renderToTemp =
    s"""NETID=$$(python3 -c "import json; print(json.load(open('$stateDir/mgmt.json'))['network_id'])" 2>/dev/null) || exit 1
       |SGID=$$(python3 -c "import json; print(json.load(open('$stateDir/mgmt.json'))['security_group_id'])" 2>/dev/null) || exit 1
       |if [ -z "$$NETID" ] || [ -z "$$SGID" ]; then echo "no network or security group id in $stateDir/mgmt.json" >&2; exit 1; fi
       |umask 077
       |sed "s/@@MGMTNET@@/$$NETID/g; s/@@MGMTSG@@/$$SGID/g" $template > $$T/trove.conf""".stripMargin

  private val dirList = renderedDirs.mkString(" ")

  private val renderScript =
    s"""set -e
       |T=$$(mktemp -d)
       |trap 'rm -rf $$T' EXIT
       |$renderToTemp
       |for d in $dirList; do
       |  install -m 0600 -o root -g root $$T/trove.conf $$d/trove.conf
       |done
       |echo "trove.conf written to: $dirList"""".stripMargin

  private val renderCurrent =
    s"""T=$$(mktemp -d)
       |trap 'rm -rf $$T' EXIT
       |$renderToTemp
       |R=0
       |for d in $dirList; do cmp -s $$T/trove.conf $$d/trove.conf || R=1; done
       |exit $$R""".stripMargin

  // The files every Trove service's config.json copies in, and the ownership it sets.
  private val commonFiles =
    """{"source": "/var/lib/kolla/config_files/trove.conf", "dest": "/etc/trove/trove.conf", "owner": "trove", "perm": "0600"}, {"source": "/var/lib/kolla/config_files/ca.crt", "dest": "/etc/trove/ssl/ca.crt", "owner": "trove", "perm": "0644"}"""
  private val guestFile =
    """{"source": "/var/lib/kolla/config_files/trove-guestagent.conf", "dest": "/etc/trove/trove-guestagent.conf", "owner": "trove", "perm": "0600"}"""
  private val permissions =
    """"permissions": [{"path": "/var/log/kolla/trove", "owner": "trove:kolla", "recurse": true}, {"path": "/var/lib/trove", "owner": "trove:trove", "recurse": true}]"""
  private def configJson(service: String): String =
    val files =
      if service == "trove-taskmanager" then s"$commonFiles, $guestFile"
      else commonFiles
    s"""{"command": "$service --config-file /etc/trove/trove.conf", "config_files": [$files], $permissions}
       |""".stripMargin

  // trove-manage runs in a one-off container with trove.conf bind-mounted (entrypoint overridden, so
  // kolla_set_configs does not run).
  // The sync connects to this node's own MariaDB, not through the VIP: the first build's sync was cut when
  // the health check of prod0 failed for 9 s during an ALTER TABLE, and haproxy closed the sessions of the
  // write backend (the 149 of every service on prod0).
  private val initIp =
    members.collectFirst { case (`initNode`, ip) => ip }.getOrElse("")
  private val dbSyncScript =
    s"""set -e
       |conf=$stateDir/trove-sync.conf
       |trap 'rm -f "$$conf"' EXIT
       |(umask 077; sed 's#@$vip:#@$initIp:#' $srcDir/trove.conf > "$$conf")
       |podman run --rm --network host --user root --entrypoint trove-manage -v "$$conf":/etc/trove/trove.conf:ro,z -v $logDir:/var/log/kolla/trove:z -v $hostCaBundle:$hostCaBundle:ro -e REQUESTS_CA_BUNDLE=$hostCaBundle $apiImage --config-file /etc/trove/trove.conf db_sync
       |echo "trove database synced"""".stripMargin

  // Runs a Python snippet in the trove-api image, with its own interpreter (the one named on the first line
  // of trove-manage), which has pymysql. `body` is indented lines inside a `try`; the connection is `c`.
  // Exit 0 when the snippet ends normally, 1 on any error.
  private def dbProbe(body: String): String =
    s"""podman run --rm -i --network host --entrypoint sh $apiImage -c 'exec $$(head -1 "$$(command -v trove-manage)" | sed "s/^#!//") -' >/dev/null 2>&1 <<'PYEOF'
       |import sys, pymysql
       |try:
       |    c = pymysql.connect(host='$vip', port=${ProdSite.mysqlPort}, user='$dbUser', password='${dbPassword.reveal}', database='$dbName')
       |$body
       |except Exception:
       |    sys.exit(1)
       |PYEOF""".stripMargin

  private val dbStamp =
    Resource.sha256(dbSyncScript + troveConfTemplate(""))
  // True when prod0 has finished the sync that has this stamp: the table `orphera_trove_synced` holds it.
  // (The tables themselves say little: `datastores` exists after the first migration step, so a node that
  // waited for it started against a database that was still being migrated.)
  private val dbInState =
    dbProbe(
      s"""    assert c.cursor().execute("SELECT 1 FROM orphera_trove_synced WHERE stamp='$dbStamp'") == 1"""
    )
  // Written by prod0 after `db_sync` has succeeded, as the trove user, through the VIP.
  private val dbMark =
    dbProbe(
      s"""    cur = c.cursor()
         |    cur.execute('CREATE TABLE IF NOT EXISTS orphera_trove_synced (stamp VARCHAR(64) NOT NULL)')
         |    cur.execute('DELETE FROM orphera_trove_synced')
         |    cur.execute("INSERT INTO orphera_trove_synced (stamp) VALUES ('$dbStamp')")
         |    c.commit()""".stripMargin
    )
  // Current when the stamp matches AND the database is in that state.
  private val dbCurrent =
    s"""[ "$$(cat $stateDir/db.stamp 2>/dev/null)" = "$dbStamp" ] &&
       |$dbInState""".stripMargin
  private val dbSyncWithStamp =
    s"""$dbSyncScript
       |$dbMark
       |echo $dbStamp > $stateDir/db.stamp""".stripMargin

  // ---- the helper ------------------------------------------------------

  // Standard-library Python, as in the other service descriptions. Plain string filled in with replace().
  // Subcommands:
  //   mgmt-state | mgmt-ready | check | catalog
  // mgmt-state finds the management network by name and the security group of the guests in project service
  // (both made by typed steps of the description) and writes the ids to /var/lib/orphera/trove/mgmt.json.
  // mgmt-ready is the check for it (no change). check calls the Trove API with an admin token and looks at
  // what the description made.
  private val apiHelperPython =
    """#!/usr/bin/python3
import json, os, ssl, sys, urllib.parse, urllib.request, urllib.error

KS = '@@KS@@/v3'
TROVE = '@@TROVE@@'
ADMIN_PW = '@@ADMINPW@@'
TROVE_PW = '@@TROVEPW@@'
MGMT_NET = '@@MGMTNET@@'
STATE = '@@STATE@@'
CTX = ssl.create_default_context(cafile='@@CA@@')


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
    return headers['X-Subject-Token'], parsed


def endpoint(token_body, stype):
    for c in token_body['token']['catalog']:
        if c['type'] == stype:
            for e in c['endpoints']:
                if e['interface'] == 'public':
                    return e['url'].rstrip('/')
    die('no public endpoint of service type %s in the Keystone catalog' % stype)


def verify_guest(st, token, body):
    neutron = endpoint(body, 'network')
    nova = endpoint(body, 'compute')
    s, p, _ = call('GET', neutron + '/v2.0/security-groups/' + st['security_group_id'], None, token)
    if s != 200:
        die('security group %s: HTTP %s' % (st['security_group_id'], s))
    s, p, _ = call('GET', nova + '/os-keypairs/' + st['keypair'], None, token)
    if s != 200:
        die('keypair %s: HTTP %s' % (st['keypair'], s))


def mgmt_ready():
    # Exit 0 only when mgmt.json names the network that MGMT_NET is now, and the security group and keypair
    # it names exist. Makes no change.
    st = json.load(open(STATE + '/mgmt.json'))
    atoken, abody = get_token('admin', ADMIN_PW, 'admin')
    neutron = endpoint(abody, 'network')
    s, p, _ = call('GET', neutron + '/v2.0/networks?name=' + urllib.parse.quote(MGMT_NET), None, atoken)
    nets = p.get('networks', []) if s == 200 else []
    if not nets or nets[0]['id'] != st['network_id']:
        die('mgmt.json does not name the network %s' % MGMT_NET)
    token, body = get_token('trove', TROVE_PW, 'service')
    verify_guest(st, token, body)
    print('guest management resources are in place')


def mgmt_state():
    # Finds the management network by name and the guest security group, and writes their ids to mgmt.json.
    # The group and the key pair are made by the description's typed steps before this runs.
    atoken, abody = get_token('admin', ADMIN_PW, 'admin')
    neutron = endpoint(abody, 'network')
    s, p, _ = call('GET', neutron + '/v2.0/networks?name=' + urllib.parse.quote(MGMT_NET), None, atoken)
    nets = p.get('networks', []) if s == 200 else []
    if not nets:
        die('no Neutron network named %s (HTTP %s): set TROVE_MGMT_NETWORK to the name of the guests\' management network' % (MGMT_NET, s))
    net_id = nets[0]['id']

    token, body = get_token('trove', TROVE_PW, 'service')
    project_id = body['token']['project']['id']
    neutron = endpoint(body, 'network')
    s, p, _ = call('GET', neutron + '/v2.0/security-groups?name=trove-mgmt&project_id=' + project_id, None, token)
    groups = p.get('security_groups', []) if s == 200 else []
    if not groups:
        die('no security group trove-mgmt in project service (HTTP %s)' % s)
    sg_id = groups[0]['id']
    verify_guest({'security_group_id': sg_id, 'keypair': 'trove-mgmt'}, token, body)
    os.makedirs(STATE, exist_ok=True)
    with open(STATE + '/mgmt.json', 'w') as f:
        json.dump({'network_id': net_id, 'security_group_id': sg_id, 'keypair': 'trove-mgmt'}, f)
    print('guest management: network %s (%s), security group trove-mgmt %s, keypair trove-mgmt' % (MGMT_NET, net_id, sg_id))


def catalog():
    _, p = get_token('admin', ADMIN_PW, 'admin')
    print('catalog types: ' + ' '.join(sorted(c['type'] for c in p['token']['catalog'])))


def timings():
    import time
    t = time.time()
    token, body = get_token('trove', TROVE_PW, 'service')
    print('%-10s %6.2fs  token request' % ('identity', time.time() - t))
    atoken, abody = get_token('admin', ADMIN_PW, 'admin')
    tenant = abody['token']['project']['id']
    calls = [('compute', '/servers?limit=1'), ('network', '/v2.0/networks?limit=1'), ('volumev3', '/volumes?limit=1'),
             ('image', '/v2/images?limit=1'), ('placement', '/resource_providers?limit=1'), ('dns', '/v2/zones?limit=1'),
             ('database', '/datastores')]
    for stype, path in calls:
        try:
            url = endpoint(abody, stype)
        except SystemExit:
            continue
        url = url.replace('$(tenant_id)s', tenant)
        if stype == 'volumev3':
            url = url.rstrip('/')
        t = time.time()
        try:
            s, p, _ = call('GET', url + path, None, atoken)
            result = 'HTTP %s' % s
        except Exception as e:
            result = 'error %s' % e
        print('%-10s %6.2fs  GET %s%s  %s' % (stype, time.time() - t, url, path, result))


def check():
    st = json.load(open(STATE + '/mgmt.json'))
    token, body = get_token('trove', TROVE_PW, 'service')
    verify_guest(st, token, body)
    neutron = endpoint(body, 'network')
    s, p, _ = call('GET', neutron + '/v2.0/networks/' + st['network_id'], None, token)
    if s != 200:
        die('management network %s: HTTP %s' % (st['network_id'], s))
    atoken, abody = get_token('admin', ADMIN_PW, 'admin')
    url = TROVE.replace('$(tenant_id)s', abody['token']['project']['id'])
    s, p, _ = call('GET', url + '/datastores', None, atoken)
    if s != 200:
        die('Trove API %s/datastores: HTTP %s %s' % (url, s, p))
    names = ' '.join(d.get('name', '?') for d in p.get('datastores', [])) or 'none yet'
    print('trove check ok: API answers an admin request, guest network, security group and keypair exist; datastores: ' + names)


if __name__ == '__main__':
    cmd = sys.argv[1] if len(sys.argv) > 1 else ''
    if cmd == 'mgmt-ready':
        mgmt_ready()
    elif cmd == 'mgmt-state':
        mgmt_state()
    elif cmd == 'check':
        check()
    elif cmd == 'catalog':
        catalog()
    elif cmd == 'timings':
        timings()
    else:
        die('usage: orphera-trove-api mgmt-state | mgmt-ready | check | catalog | timings')
"""

  // The node's own API address is the one the helper's `check` asks.
  private def helper(ip: String) =
    apiHelperPython
      .replace("@@KS@@", ksUrl)
      .replace("@@TROVE@@", s"http://$ip:$trovePort/v1.0/$$(tenant_id)s")
      .replace("@@ADMINPW@@", adminPassword.reveal)
      .replace("@@TROVEPW@@", trovePassword.reveal)
      .replace("@@MGMTNET@@", mgmtNetwork)
      .replace("@@STATE@@", stateDir)
      .replace("@@CA@@", caCert)

  // The other nodes' gate: the trove service user can get a token (prod0 registers it) and prod0 has
  // marked the database as synced.
  private val tokenOk =
    s"""curl -sf --cacert $caCert -o /dev/null -H 'Content-Type: application/json' -d '{"auth":{"identity":{"methods":["password"],"password":{"user":{"name":"trove","domain":{"name":"Default"},"password":"${trovePassword.reveal}"}}},"scope":{"project":{"name":"service","domain":{"name":"Default"}}}}}' $ksUrl/v3/auth/tokens"""
  private val writerDone = s"$tokenOk && $dbInState"
  private val waitForWriter =
    s"""probe() {
       |$writerDone
       |}
       |for i in $$(seq 1 120); do probe && exit 0; sleep 5; done
       |echo "the trove service user or the trove tables never appeared: $initNode has not finished the database sync and registration" >&2
       |exit 1""".stripMargin
  // The other nodes read the ids of the guest network and group once prod0 has made the group and key pair.
  private val waitForGuestResources =
    s"""for i in $$(seq 1 120); do $helperPath mgmt-state && exit 0; sleep 5; done
       |$helperPath mgmt-state
       |exit 1""".stripMargin

  // The API accepts an admin token and the guest resources are there.
  private val acceptsToken = s"$helperPath check >/dev/null 2>&1"
  private val waitAcceptsToken =
    s"""for i in $$(seq 1 36); do $helperPath check && exit 0; sleep 5; done
       |$helperPath check
       |exit 1""".stripMargin

  def describe(target: Node): List[ApplyResource] =
    val ip = members.toMap.apply(target.name)
    val isInit = target.name == initNode
    val confTemplate = troveConfTemplate(ip)
    val tools = hostPackages.map(p => pkg(p, updateCache = true))
    val podman = tools(0)

    val mirrorDir = directory("/etc/containers/registries.conf.d").after(podman)
    val mirror = file(
      "/etc/containers/registries.conf.d/orphera-kolla-cache.conf",
      registryMirror,
      mode = "0644"
    ).after(mirrorDir)
    val pulled = pullImages(
      "pull the Trove images",
      images,
      hint = "the Image(...) values in prod_trove_cluster.scala",
      timeout = 2400
    ).after(podman, mirror)

    // The units come first so that what they depend on can name them in `notifies`.
    val unitOf: Map[String, ApplyResource] =
      serviceNames.zip(containers).map((n, c) => n -> service(c.unitName)).toMap
    val allUnits = serviceNames.map(unitOf)

    val caDirectory = directory(caDir, mode = "0755").after(podman)
    // The prod CA, trusted by the host (the units mount the host's bundle, which this rewrites; they
    // restart when it changes).
    val ca = serverCa(
      "fetch Keystone's CA from its TLS handshake on the VIP and trust it",
      vip,
      ProdSite.keystonePort,
      caCert,
      hint =
        "apply prod_keystone_cluster.scala and prod_mariadb_haproxy_keepalived.scala (the VIP's port 5000)"
    ).after(caDirectory, tools(1)).notifies(allUnits*)

    val logDirectory = directory(logDir)
    val stateDirectory = directory(stateDir)
    val troveState = directory(s"$stateDir/trove").after(stateDirectory)
    val troveTmp = directory(s"$stateDir/trove/tmp").after(troveState)
    val srcDirectory = directory(srcDir, mode = "0755")

    val helperFile = secretFile(
      helperPath,
      Secret(helper(ip)), // it holds the admin and trove passwords
      mode = "0700",
      owner = "root",
      group = "root"
    )

    val tmplFile = secretFile(
      template,
      Secret(
        confTemplate
      ), // it holds the database, message bus and service passwords
      mode = "0600",
      owner = "root",
      group = "root"
    ).after(srcDirectory)

    // One config directory per service, mounted by Kolla at /var/lib/kolla/config_files.
    val perService = serviceNames.zip(containers).map { (name, c) =>
      val dir = s"$confRoot/$name"
      val unitService = unitOf(name)
      val dirRes = directory(dir, mode = "0755")
      val kollaCa = fileCopy(
        s"$dir/ca.crt",
        caCert,
        mode = "0644"
      ).after(ca, dirRes).notifies(unitService)
      val json = file(
        s"$dir/config.json",
        configJson(name),
        mode = "0644",
        owner = "root",
        group = "root"
      ).after(dirRes).notifies(unitService)
      val unitFile = file(
        c.unitPath,
        c.render,
        mode = "0644",
        owner = "root",
        group = "root"
      ).notifies(unitService)
      val extras: List[ApplyResource] =
        if name == "trove-taskmanager" then
          List(
            secretFile(
              s"$dir/trove-guestagent.conf",
              Secret(guestConf),
              mode = "0600",
              owner = "root",
              group = "root"
            ).after(dirRes).notifies(unitService)
          )
        else Nil
      (name, dirRes, List(dirRes, kollaCa, json, unitFile) ++ extras)
    }
    val dirResources = perService.map(_._2)

    // One writer: the registration in Keystone, the guest security group and key pair, and the database
    // sync. The other nodes wait for them. `mgmt` finds the guest network and group and writes their ids,
    // which trove.conf needs, so each node runs it.
    val mgmtDone = s"$helperPath mgmt-ready >/dev/null 2>&1"
    val registered: Option[ApplyResource] =
      if isInit then
        Some(
          keystoneEntries(
            "register Trove in Keystone",
            "trove",
            trovePassword,
            List(
              KeystoneService(
                "trove",
                "database",
                s"$troveUrl/v1.0/$$(tenant_id)s"
              )
            ),
            ksUrl,
            adminPassword,
            caCert
          ).after(ca)
        )
      else None
    // The guest security group (ssh and ping in) in project service, and the key pair `trove-mgmt` of the
    // trove user there, whose private half stays in $stateDir/trove-mgmt.pem for troubleshooting.
    val guestResources: List[ApplyResource] = registered.toList.flatMap { reg =>
      val groupMade = openstackSecurityGroup(
        "make the guest security group",
        "trove-mgmt",
        "Trove guest management port",
        List(("tcp", Some(22)), ("icmp", None)),
        ksUrl,
        adminPassword,
        caCert,
        project = "service"
      ).after(reg)
      val pairMade = openstackKeypair(
        "make the guest key pair",
        "trove-mgmt",
        ksUrl,
        adminPassword,
        caCert,
        owner = Some(("trove", trovePassword)),
        project = "service",
        privateKeyFile = Some(s"$stateDir/trove-mgmt.pem")
      ).after(reg, stateDirectory)
      List(groupMade, pairMade)
    }
    // The other nodes: wait until prod0 has registered Trove and synced the database.
    val waited: Option[ApplyResource] =
      if isInit then None
      else
        Some(
          command(
            s"wait for $initNode's database sync and Keystone registration",
            waitForWriter,
            unless = writerDone,
            timeout = 660
          ).after(ca, pulled, tools(2))
        )
    val mgmt =
      if isInit then
        command(
          "find the management network and write its ids",
          s"$helperPath mgmt-state",
          unless = mgmtDone,
          timeout = 120
        ).after((helperFile :: stateDirectory :: guestResources)*)
      else
        command(
          s"wait for $initNode's guest security group and key pair, and write the ids",
          waitForGuestResources,
          unless = mgmtDone,
          timeout = 660
        ).after((helperFile :: stateDirectory :: waited.toList)*)

    val rendered = command(
      "fill the guest network and security group ids into trove.conf",
      renderScript,
      unless = renderCurrent,
      timeout = 60
    ).after((tmplFile :: mgmt :: srcDirectory :: dirResources)*)
      .notifies(allUnits*)

    // prod0 only. The registration comes after it, so that the others' gate (a token and the tables) tells
    // them it is finished.
    val dbSync: Option[ApplyResource] =
      if isInit then
        Some(
          command(
            "trove-manage db_sync",
            dbSyncWithStamp,
            unless = dbCurrent,
            timeout = 600
          ).after(pulled, rendered, logDirectory, stateDirectory)
        )
      else None

    val running = perService.map { (name, _, resources) =>
      unitOf(name).after(
        (rendered :: pulled :: logDirectory :: troveTmp :: resources ++
          dbSync.toList ++ registered.toList ++ waited.toList)*
      )
    }

    // The API answers its version document without a token (200, or 300 for a list of versions).
    val answering = waitForHttp(
      "trove-api answers on its port",
      s"http://$ip:$trovePort/",
      status = List(200, 300),
      timeout = 180,
      hint = s"see 'journalctl -xeu orphera-trove-api' and $logDir"
    ).after(running*)
    val authenticating = command(
      "the API accepts an admin token and the guest resources exist",
      waitAcceptsToken,
      unless = acceptsToken,
      timeout = 240
    ).after((answering :: running)*)

    tools ++ List(
      mirrorDir,
      mirror,
      pulled,
      caDirectory,
      ca,
      logDirectory,
      stateDirectory,
      troveState,
      troveTmp,
      srcDirectory,
      helperFile,
      tmplFile
    ) ++ registered.toList ++ guestResources ++ waited.toList ++ List(
      mgmt
    ) ++ perService.flatMap(_._3) ++
      List(rendered) ++ dbSync.toList ++ running ++ List(
        answering,
        authenticating
      )
