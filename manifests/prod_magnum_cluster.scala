// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.kolla.*

// OpenStack Magnum (Kubernetes clusters as a service) with the Cluster API Helm driver (magnum-capi-helm) on the
// three control nodes of the prod cloud (prod0, prod1, prod2), Kolla images under podman, as a declarative
// description (OrpheraApply). It is magnum_single_node.scala made into three nodes, in the way
// prod_octavia_cluster.scala is octavia_single_node.scala made into three; read those files for the long
// explanations (what Magnum builds, the Cluster API driver, the idempotence stamps).
//
// Apply them in this order, after prod_octavia_cluster.scala (every cluster's API load balancer is an Octavia
// amphora) and prod_capi_management_cluster.scala (the Cluster API management cluster on prod5), or run
// `utils/prod-build.sh --yes --only magnum`, which also stores prod5's kubeconfig:
//
//   utils/prod-capi-kubeconfig.sh                                  # prod5's kubeconfig into the secret store
//   orphera apply manifests/prod_magnum_database.scala             # the magnum database and user (prod0)
//   orphera apply manifests/prod_magnum_rabbitmq.scala             # the `magnum` vhost and user on RabbitMQ (prod0)
//   orphera apply manifests/prod_magnum_cluster.scala              # this one (prod0, prod1, prod2)
//   orphera apply manifests/prod_mariadb_haproxy_keepalived.scala  # the VIP's port 9511
//
// The API is on each node's own address, port 9511, with haproxy on the VIP in front of the three; the catalog
// entry is the VIP's name: http://prod.ljalbinson.com:9511/v1.
//
// What differs from the single node:
//   - The management cluster is on prod5, not on the node. Its kubeconfig (server https://prod5.ljalbinson.com:6443)
//     is read from prod5 into the secret store (prod/capi/kubeconfig, base64 on one line) by
//     utils/prod-capi-kubeconfig.sh, and every node writes it for its two containers. The node also needs helm:
//     it is downloaded on each node (HELM_VERSION, default v3.16.4, the version prod5 has).
//   - The registration in Keystone (the `magnum` user, service and trustee domain), the database sync, the flavor
//     `orphera.k8s`, the key pair `orphera-magnum`, the Kubernetes node image, the cluster template `orphera-k8s`
//     and the test cluster run on prod0 only (one writer; the nodes are applied at the same moment). The other
//     nodes wait until the `magnum` service user can get a token and prod0 has marked the database as synced.
//   - Messages go through the three RabbitMQ nodes (quorum queues); the database is reached through the VIP,
//     except for the schema sync, which goes to prod0's own address (a sync cut by a Galera node change would
//     leave the schema half migrated).
//   - Each node's magnum.conf names its own API address; the rest is the same on all of them. Magnum's
//     certificates are kept in the database (x509keypair), so every conductor and API reads the same ones.
//   - The driver (`magnum-capi-helm`, a pip package, not pinned) is installed on each node: the three nodes may
//     differ if a release appears between their runs. Pin it with MAGNUM_CAPI_HELM_SPEC to be sure.
//
// The cluster template uses the provider network (PROD_PROVIDER_NETWORK) as the external network, the first of
// PROD_DNS_SERVERS as the clusters' resolver (MAGNUM_DNS), and public cluster API addresses on the provider
// network: prod0 (which makes the test cluster) and prod5 (which builds the clusters) must reach them, the test
// asks for a route to the first address of the floating range. The test cluster is a control-plane node and a
// worker (2 vCPU, 3 GB each) and an amphora; it takes 15 to 40 minutes and is made again only when its stamp
// changes. Delete /var/lib/orphera/magnum/cycle.stamp on prod0 to have the next run make one.
//
// Test-only credentials come from the secret store (prod/magnum/db, prod/magnum/service, prod/magnum/rabbit,
// prod/magnum/domain-admin), made on first use. Not compiled where this was written.
object prod_magnum_cluster extends OrpheraApply:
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
    def magnumPort: Int = port("PROD_PORT_MAGNUM")
    def rabbitPort: Int = port("PROD_PORT_RABBIT")
    private def port(key: String): Int = site.int(key, 1, 65535)
    def controlNodes: List[(String, String)] = site.nodes("PROD_CONTROL_NODES")
    def controlNames: List[String] = controlNodes.map(_._1)
    def dnsServers: List[String] =
      site.str("PROD_DNS_SERVERS").split("\\s+").toList.filter(_.nonEmpty)
    def providerPoolStart: String = site.str("PROD_PROVIDER_POOL_START")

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
  private val initIp =
    members.collectFirst { case (`initNode`, ip) => ip }.getOrElse("")
  private val apiPort = ProdSite.magnumPort

  private val vip = ProdSite.vip
  private val vipName = ProdSite.vipName
  // The catalog entry: through haproxy on the VIP.
  private val magnumUrl = s"http://$vipName:$apiPort"
  private val ksUrl = ProdSite.keystoneUrl

  // Keep in step with the other prod manifests.
  private val registry = ProdSite.kollaRegistry
  private val cacheHostPort = ProdSite.kollaCache

  // The `magnum` vhost and user of prod_magnum_rabbitmq.scala, on all three nodes.
  private val rabbitUser = "magnum"
  private val rabbitVhost = "magnum"
  private val rabbitPassword = Secrets.secret("prod/magnum/rabbit")
  private val rabbitHosts: String = members
    .map((_, ip) =>
      s"$rabbitUser:${rabbitPassword.reveal}@$ip:${ProdSite.rabbitPort}"
    )
    .mkString(",")
  private val transportUrl = s"rabbit://$rabbitHosts/$rabbitVhost"

  private val adminPassword = Secrets.secret("prod/keystone/admin")
  private val dbName = "magnum"
  private val dbUser = "magnum"
  private val dbPassword = Secrets.secret("prod/magnum/db")
  private val magnumPassword = Secrets.secret("prod/magnum/service")
  private val domainAdminPassword = Secrets.secret("prod/magnum/domain-admin")

  // The management cluster's kubeconfig, as utils/prod-capi-kubeconfig.sh stores it (base64 on one line). A name
  // that was never stored would be made up as a random password by the store, so the text is checked.
  private val mgmtKubeconfig: Secret =
    val text = scala.util
      .Try(
        new String(
          java.util.Base64.getDecoder.decode(
            Secrets.get("prod/capi/kubeconfig").trim
          ),
          "UTF-8"
        )
      )
      .getOrElse("")
    require(
      text.startsWith("apiVersion:"),
      "secret prod/capi/kubeconfig is not what utils/prod-capi-kubeconfig.sh stores: run it first (utils/prod-build.sh --yes --only magnum does)"
    )
    Secret(text)

  private def env(name: String, default: String = ""): String =
    sys.env.get(name).map(_.trim).filter(_.nonEmpty).getOrElse(default)

  private val chartVersion = env("MAGNUM_CHART_VERSION", "0.26.0")
  private val dnsServer =
    env("MAGNUM_DNS", ProdSite.dnsServers.headOption.getOrElse(""))
  private val helmVersion = env("HELM_VERSION", "v3.16.4")
  private val capiHelmSpec = env("MAGNUM_CAPI_HELM_SPEC", "magnum-capi-helm")
  private val k8sVersion = env("K8S_VERSION")
  private val k8sMinor = env("K8S_MINOR")
  private val k8sImageUrl = env("K8S_IMAGE_URL")
  private val k8sOsVersion = env("K8S_OS_VERSION")
  private val manifestUrl = env(
    "K8S_MANIFEST_URL",
    "https://github.com/azimuth-cloud/azimuth-images/releases/latest/download/manifest.json"
  )
  private val k8sFlavorId = "orphera-k8s"

  private val confRoot = "/etc/kolla"
  private val logDir = "/var/log/kolla/magnum"
  private val stateDir = "/var/lib/orphera/magnum"
  private val dataDir = "/var/lib/orphera/magnum/data"
  private val buildDir = "/var/lib/orphera/magnum/build"
  private val pylibDir = "/var/lib/orphera/magnum/pylib"
  private val caDir = "/etc/kolla/magnum-ca"
  private val caCert = s"$caDir/ca.crt"
  private val helperPath = "/usr/local/sbin/orphera-magnum-api"

  private val apiBase =
    Image("magnum-api", Release.R2025_1, Base.UbuntuNoble, registry).ref
  private val conductorBase =
    Image("magnum-conductor", Release.R2025_1, Base.UbuntuNoble, registry).ref

  // The conductor first, the API last.
  private val serviceNames = List("magnum-conductor", "magnum-api")

  // The two containers as data. They run the stock Kolla images. Defined after the directory vals, which they
  // read; a val used before its definition is null in an object.
  private def magnumContainer(service: String): Container =
    Container(
      name = ContainerName(service),
      image = ExternalImage(if service == "magnum-api" then apiBase
      else conductorBase),
      mounts = List(
        Mount(s"$confRoot/$service", "/var/lib/kolla/config_files"),
        Mount(logDir, "/var/log/kolla/magnum", Access.ReadWrite),
        Mount(dataDir, "/var/lib/magnum", Access.ReadWrite),
        Mount(pylibDir, pylibDir),
        Mount("/usr/local/bin/helm", "/usr/local/bin/helm")
      ),
      env = List(
        "KOLLA_CONFIG_STRATEGY" -> "COPY_ALWAYS",
        "PYTHONPATH" -> pylibDir
      ),
      user = Some("root"),
      settleSeconds = 12
    )
  private val containers: List[Container] = serviceNames.map(magnumContainer)

  private val hostPackages =
    List("podman", "openssl", "curl", "ca-certificates", "python3", "tar")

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

  private val images = List(apiBase, conductorBase)

  // The commands the service needs are in its image, and the image can switch off the other Cluster API driver.
  private val imageCommandsScript =
    s"""for spec in "$apiBase magnum-api" "$conductorBase magnum-conductor" "$apiBase magnum-db-manage"; do
       |  set -- $$spec
       |  if ! podman run --rm --entrypoint sh $$1 -c "command -v $$2 >/dev/null"; then
       |    echo "$$2 not found in $$1" >&2
       |    exit 1
       |  fi
       |done
       |if ! podman run --rm --entrypoint sh $apiBase -c "grep -q disabled_drivers /var/lib/kolla/venv/lib/python3*/site-packages/magnum/conf/drivers.py"; then
       |  echo "this Magnum has no [drivers] disabled_drivers option; the other Cluster API driver in the image cannot be switched off" >&2
       |  exit 1
       |fi
       |echo "the Magnum commands are in the images"""".stripMargin
  private val imageCommandsOk = s"( $imageCommandsScript ) >/dev/null 2>&1"

  // ---- helm and the Cluster API driver -------------------------------------

  // helm, which the Cluster API driver runs from the conductor container (mounted from the host). prod5 has the
  // same version; the binary comes from get.helm.sh.
  private val helmInstalled = "[ -x /usr/local/bin/helm ]"
  private val installHelmScript =
    s"""set -e
       |mkdir -p $stateDir
       |curl -fsSL --retry 3 --connect-timeout 30 -o $stateDir/helm.tgz https://get.helm.sh/helm-$helmVersion-linux-amd64.tar.gz || { echo "cannot download helm $helmVersion from get.helm.sh" >&2; exit 1; }
       |tar -xzf $stateDir/helm.tgz -C $stateDir linux-amd64/helm
       |install -m 0755 $stateDir/linux-amd64/helm /usr/local/bin/helm
       |rm -rf $stateDir/linux-amd64 $stateDir/helm.tgz
       |helm version --short""".stripMargin

  // The driver goes into pylibDir with the image's own Python, so the wheel matches the Python in the
  // containers. No dependencies are installed (pip cannot replace the Magnum and oslo libraries); a missing
  // dependency shows up in the import check, which names it. Only `podman run` is used.
  private val installInImage =
    s"""PY=/var/lib/kolla/venv/bin/python; [ -x "$$PY" ] || PY=$$(command -v python3)
       |rm -rf /out/*
       |"$$PY" -m pip install --no-deps --target /out '$capiHelmSpec' || { echo "pip is not usable in the image" >&2; exit 1; }
       |chmod -R a+rX /out
       |PYTHONPATH=/out "$$PY" -c 'import magnum_capi_helm.driver; print("driver import ok")'""".stripMargin

  private val driverStamp =
    Resource.sha256(installInImage + apiBase + conductorBase)
  private val driverStampFile = s"$stateDir/driver.stamp"
  // True when the driver imports in the conductor image with the directory mounted, helm is there, and the stamp
  // is the one the last install made.
  private val driverCurrent =
    s"""[ "$$(cat $driverStampFile 2>/dev/null)" = "$driverStamp" ] && [ -x /usr/local/bin/helm ] && podman run --rm --user root --entrypoint sh -e PYTHONPATH=$pylibDir -v $pylibDir:$pylibDir:ro,z $conductorBase -c "/var/lib/kolla/venv/bin/python -c 'import magnum_capi_helm.driver'" >/dev/null 2>&1"""

  private val driverScript =
    s"""set -e
       |if [ ! -x /usr/local/bin/helm ]; then
       |  echo "helm is not installed: the step that installs it failed" >&2
       |  exit 1
       |fi
       |mkdir -p $pylibDir $buildDir
       |cat > $buildDir/install-in-image.sh <<'INSTALL'
       |$installInImage
       |INSTALL
       |podman run --rm --user root --entrypoint sh -v $pylibDir:/out:z -v $buildDir/install-in-image.sh:/install-in-image.sh:ro,z $conductorBase /install-in-image.sh
       |podman run --rm --user root --entrypoint sh -e PYTHONPATH=$pylibDir -v $pylibDir:$pylibDir:ro,z $apiBase -c "/var/lib/kolla/venv/bin/python -c 'import magnum_capi_helm.driver' && echo api-image-import-ok"
       |helm version --short
       |echo $driverStamp > $driverStampFile
       |echo "driver installed in $pylibDir"""".stripMargin

  // ---- the helper ----------------------------------------------------------

  private val apiHelperPython =
    """#!/usr/bin/python3
import json, os, ssl, subprocess, sys, time, urllib.request, urllib.error

KS = '@@KS@@/v3'
MAGNUM = '@@MAGNUM@@'
NODE = '@@NODE@@'
ADMIN_PW = '@@ADMINPW@@'
CTX = ssl.create_default_context(cafile='@@CAFILE@@')
FLAVOR_NAME = 'orphera.k8s'
TEMPLATE = 'orphera-k8s'
KEYPAIR = 'orphera-magnum'
DNS = '@@DNS@@'
IMAGE_PREFIX = 'orphera-k8s-'


def call(method, url, body=None, token=None, extra=None, timeout=60):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header('Content-Type', 'application/json')
    if token:
        req.add_header('X-Auth-Token', token)
    for k, v in (extra or {}).items():
        req.add_header(k, v)
    ctx = CTX if url.startswith('https') else None
    try:
        r = urllib.request.urlopen(req, context=ctx, timeout=timeout)
        status, text, headers = r.status, r.read().decode(), r.headers
    except urllib.error.HTTPError as e:
        status, text, headers = e.code, e.read().decode(), e.headers
    except OSError as e:
        die('%s %s did not answer within %d s: %s' % (method, url, timeout, e))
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


def endpoint(parsed, svc_type):
    for c in parsed['token']['catalog']:
        if c['type'] == svc_type:
            for e in c['endpoints']:
                if e['interface'] == 'public':
                    return e['url'].rstrip('/')
    die('no %s service in the catalog' % svc_type)


def versioned(url, suffix):
    return url if url.endswith(suffix) else url + suffix


class Clients(object):
    def __init__(self):
        self.token, parsed = get_token('admin', ADMIN_PW, 'admin')
        self.neutron = versioned(endpoint(parsed, 'network'), '/v2.0')
        self.nova = versioned(endpoint(parsed, 'compute'), '/v2.1')
        self.glance = versioned(endpoint(parsed, 'image'), '/v2')
        self.magnum_url = MAGNUM

    def n(self, method, path, body=None):
        return call(method, self.neutron + path, body, self.token)

    def c(self, method, path, body=None):
        return call(method, self.nova + path, body, self.token)

    def g(self, method, path, body=None):
        return call(method, self.glance + path, body, self.token)

    def m(self, method, path, body=None):
        return call(method, MAGNUM + '/v1' + path, body, self.token, {'OpenStack-API-Version': 'container-infra latest'}, 120)


def catalog():
    _, p = get_token('admin', ADMIN_PW, 'admin')
    print('catalog types: ' + ' '.join(sorted(c['type'] for c in p['token']['catalog'])))


def mservices():
    cl = Clients()
    s, p, _ = cl.m('GET', '/mservices')
    if s != 200:
        die('service list failed: HTTP %s %s' % (s, p))
    svcs = p.get('mservices', [])
    print(' '.join('%s@%s=%s' % (x.get('binary'), x.get('host'), 'up' if not x.get('disabled') and x.get('state') == 'up' else x.get('state')) for x in svcs))
    print('mservices: %d' % len(svcs))
    if not any(x.get('binary') == 'magnum-conductor' and x.get('state') == 'up' and (x.get('host') or '').split('.')[0] in (NODE, '') for x in svcs):
        die('magnum-conductor on %s is not up' % NODE)


def k8s_images(cl):
    s, p, _ = cl.g('GET', '/images?os_distro=ubuntu&status=active')
    if s != 200:
        die('image list failed: HTTP %s %s' % (s, p))
    return [i for i in p.get('images', []) if i.get('name', '').startswith(IMAGE_PREFIX) and i.get('kube_version')]


def image_present():
    cl = Clients()
    imgs = k8s_images(cl)
    if imgs:
        print('kubernetes image %s (%s, kube_version %s) is active in Glance' % (imgs[0]['name'], imgs[0]['id'], imgs[0]['kube_version']))
        return
    sys.exit(1)


def image_upload(path, kube_version, os_version):
    cl = Clients()
    for i in cl.g('GET', '/images?os_distro=ubuntu')[1].get('images', []):
        if i.get('name', '').startswith(IMAGE_PREFIX) and i.get('status') != 'active':
            cl.g('DELETE', '/images/' + i['id'])
    name = IMAGE_PREFIX + kube_version
    body = {'name': name, 'disk_format': 'qcow2', 'container_format': 'bare', 'visibility': 'public', 'os_distro': 'ubuntu', 'os_version': os_version, 'kube_version': kube_version}
    s, p, _ = cl.g('POST', '/images', body)
    if s != 201:
        die('image create failed: HTTP %s %s' % (s, p))
    iid = p['id']
    size = os.path.getsize(path)
    with open(path, 'rb') as fh:
        req = urllib.request.Request(cl.glance + '/images/%s/file' % iid, data=fh, method='PUT')
        req.add_header('Content-Type', 'application/octet-stream')
        req.add_header('Content-Length', str(size))
        req.add_header('X-Auth-Token', cl.token)
        try:
            urllib.request.urlopen(req, timeout=3600).read()
        except urllib.error.HTTPError as e:
            die('image upload failed: HTTP %s %s' % (e.code, e.read().decode()[:300]))
    end = time.time() + 600
    status = None
    while time.time() < end:
        s, p, _ = cl.g('GET', '/images/' + iid)
        status = p.get('status')
        if status == 'active':
            print('kubernetes image uploaded: %s (%s), %d bytes' % (name, iid, size))
            return
        if status in ('killed', 'deleted'):
            break
        time.sleep(3)
    die('image %s did not become active (status %s)' % (iid, status))


def external_network(cl):
    s, p, _ = cl.n('GET', '/networks?router:external=True')
    nets = p.get('networks', []) if s == 200 else []
    for n in nets:
        if n.get('provider:network_type') == 'flat':
            return n
    if nets:
        return nets[0]
    die('no external network: mark the flat provider network external (openstack network set --external <name>)')


def ensure_template(cl):
    imgs = k8s_images(cl)
    if not imgs:
        die('no Kubernetes image in Glance (os_distro ubuntu, name %s*, kube_version set)' % IMAGE_PREFIX)
    img = imgs[0]
    s, p, _ = cl.m('GET', '/clustertemplates')
    if s != 200:
        die('template list failed: HTTP %s %s' % (s, p))
    for t in p.get('clustertemplates', []):
        if t.get('name') == TEMPLATE:
            if t.get('image_id') == img['id'] and t.get('dns_nameserver') == DNS:
                return t['uuid']
            s, _, _ = cl.m('DELETE', '/clustertemplates/' + t['uuid'])
            if s not in (204, 202):
                die('the template %s uses another image or DNS server and cannot be replaced (clusters use it): HTTP %s' % (TEMPLATE, s))
    ext = external_network(cl)
    body = {'name': TEMPLATE, 'image_id': img['id'], 'coe': 'kubernetes', 'external_network_id': ext['id'], 'flavor_id': FLAVOR_NAME, 'master_flavor_id': FLAVOR_NAME, 'dns_nameserver': DNS, 'network_driver': 'calico', 'public': True, 'master_lb_enabled': True, 'floating_ip_enabled': True, 'labels': {}}
    s, p, _ = cl.m('POST', '/clustertemplates', body)
    if s not in (200, 201):
        die('template create failed: HTTP %s %s' % (s, p))
    return p['uuid']


def template():
    cl = Clients()
    uuid = ensure_template(cl)
    print('cluster template %s ready (%s)' % (TEMPLATE, uuid))


def cluster_cycle():
    cl = Clients()
    tpl = ensure_template(cl)
    stamp = int(time.time())
    name = 'orphera-test-%d' % stamp
    s, p, _ = cl.m('POST', '/clusters', {'name': name, 'cluster_template_id': tpl, 'master_count': 1, 'node_count': 1, 'keypair': KEYPAIR, 'create_timeout': 60})
    if s not in (200, 201, 202):
        die('cluster create failed: HTTP %s %s' % (s, p))
    cid = p['uuid']
    try:
        end = time.time() + 3000
        last = None
        cluster = {}
        while time.time() < end:
            s, cluster, _ = cl.m('GET', '/clusters/' + cid)
            if s == 200:
                st = cluster.get('status')
                if st != last:
                    sys.stderr.write('[%s] cluster %s: %s\n' % (time.strftime('%H:%M:%S'), name, st))
                    last = st
                if st == 'CREATE_COMPLETE':
                    break
                if st and st.endswith('FAILED'):
                    die('cluster %s went to %s: %s' % (name, st, cluster.get('status_reason')))
            time.sleep(15)
        if cluster.get('status') != 'CREATE_COMPLETE':
            die('cluster %s is %s after 50 minutes: %s' % (name, cluster.get('status'), cluster.get('status_reason')))
        api = cluster.get('api_address')
        if not api:
            die('cluster %s has no api_address' % name)
        end = time.time() + 300
        body = ''
        while time.time() < end:
            r = subprocess.run(['curl', '-sk', '-m', '10', api.rstrip('/') + '/version'], capture_output=True, text=True)
            body = r.stdout
            if 'gitVersion' in body:
                break
            time.sleep(10)
        if 'gitVersion' not in body:
            die('the Kubernetes API at %s did not answer /version from this node within 300 s (last answer: %r)' % (api, body[:80]))
        version = json.loads(body).get('gitVersion')
        print('cluster cycle ok: cluster %s CREATE_COMPLETE, %s answers with Kubernetes %s, then deleted' % (name, api, version))
    finally:
        cl.m('DELETE', '/clusters/' + cid)
        end = time.time() + 1800
        while time.time() < end:
            s, c, _ = cl.m('GET', '/clusters/' + cid)
            if s == 404:
                break
            if c.get('status') == 'DELETE_FAILED':
                sys.stderr.write('cluster %s is DELETE_FAILED: %s\n' % (name, c.get('status_reason')))
                break
            time.sleep(15)


def delete_clusters():
    cl = Clients()
    s, p, _ = cl.m('GET', '/clusters')
    for c in p.get('clusters', []) if s == 200 else []:
        cl.m('DELETE', '/clusters/' + c['uuid'])
        print('deleting cluster %s' % c['name'])
    end = time.time() + 1800
    while time.time() < end:
        s, p, _ = cl.m('GET', '/clusters')
        if s != 200 or not p.get('clusters'):
            print('no clusters left')
            return
        time.sleep(15)
    die('clusters are still there after 30 minutes')


def teardown():
    cl = Clients()
    s, p, _ = cl.m('GET', '/clusters')
    for c in p.get('clusters', []) if s == 200 else []:
        cl.m('DELETE', '/clusters/' + c['uuid'])
    end = time.time() + 1800
    while time.time() < end:
        s, p, _ = cl.m('GET', '/clusters')
        if s != 200 or not p.get('clusters'):
            break
        time.sleep(15)
    s, p, _ = cl.m('GET', '/clustertemplates')
    for t in p.get('clustertemplates', []) if s == 200 else []:
        if t.get('name') == TEMPLATE:
            cl.m('DELETE', '/clustertemplates/' + t['uuid'])
    for i in k8s_images(cl):
        cl.g('DELETE', '/images/' + i['id'])
    print('removed the Magnum clusters, template and image')


def template_ok():
    # Exit 0 when the template exists with the Kubernetes image Glance has now and the DNS server chosen, which
    # is what ensure_template() leaves. Makes no change.
    cl = Clients()
    imgs = k8s_images(cl)
    if not imgs:
        die('no Kubernetes image in Glance')
    s, p, _ = cl.m('GET', '/clustertemplates')
    if s != 200:
        die('template list failed: HTTP %s %s' % (s, p))
    for t in p.get('clustertemplates', []):
        if t.get('name') == TEMPLATE and t.get('image_id') == imgs[0]['id'] and t.get('dns_nameserver') == DNS:
            print('cluster template %s is in place (%s)' % (TEMPLATE, t['uuid']))
            return
    die('cluster template %s is missing or differs' % TEMPLATE)


if __name__ == '__main__':
    cmd = sys.argv[1] if len(sys.argv) > 1 else ''
    if cmd == 'catalog':
        catalog()
    elif cmd == 'mservices':
        mservices()
    elif cmd == 'image-present':
        image_present()
    elif cmd == 'image-upload' and len(sys.argv) > 4:
        image_upload(sys.argv[2], sys.argv[3], sys.argv[4])
    elif cmd == 'template':
        template()
    elif cmd == 'template-ok':
        template_ok()
    elif cmd == 'cluster-cycle':
        cluster_cycle()
    elif cmd == 'delete-clusters':
        delete_clusters()
    elif cmd == 'teardown':
        teardown()
    else:
        die('usage: orphera-magnum-api catalog | mservices | image-present | image-upload FILE KUBE_VERSION OS_VERSION | template | template-ok | cluster-cycle | delete-clusters | teardown')
"""

  private def helper(node: String, ip: String): String =
    apiHelperPython
      .replace("@@KS@@", ksUrl)
      .replace("@@MAGNUM@@", s"http://$ip:$apiPort")
      .replace("@@NODE@@", node)
      .replace("@@ADMINPW@@", adminPassword.reveal)
      .replace("@@CAFILE@@", caCert)
      .replace("@@DNS@@", dnsServer)

  // ---- magnum.conf ---------------------------------------------------------

  private def magnumConf(ip: String): String =
    s"""# Managed by Orphera (prod_magnum_cluster.scala)
       |[DEFAULT]
       |transport_url = $transportUrl
       |log_dir = /var/log/kolla/magnum
       |use_stderr = true
       |state_path = /var/lib/magnum
       |
       |[oslo_messaging_rabbit]
       |rabbit_quorum_queue = true
       |
       |[api]
       |host = $ip
       |port = $apiPort
       |
       |[database]
       |connection = mysql+pymysql://$dbUser:${dbPassword.reveal}@$vip:${ProdSite.mysqlPort}/$dbName
       |
       |[keystone_authtoken]
       |www_authenticate_uri = $ksUrl
       |auth_url = $ksUrl
       |auth_type = password
       |project_domain_name = Default
       |user_domain_name = Default
       |project_name = service
       |username = magnum
       |password = ${magnumPassword.reveal}
       |cafile = /etc/magnum/ssl/ca.crt
       |
       |[keystone_auth]
       |auth_url = $ksUrl/v3
       |auth_type = password
       |project_domain_name = Default
       |user_domain_name = Default
       |project_name = service
       |username = magnum
       |password = ${magnumPassword.reveal}
       |cafile = /etc/magnum/ssl/ca.crt
       |
       |[trust]
       |trustee_domain_name = magnum
       |trustee_domain_admin_name = magnum_domain_admin
       |trustee_domain_admin_password = ${domainAdminPassword.reveal}
       |trustee_keystone_interface = public
       |
       |[certificates]
       |cert_manager_type = x509keypair
       |
       |[drivers]
       |openstack_ca_file = /etc/magnum/ssl/ca.crt
       |verify_ca = true
       |disabled_drivers = k8s_cluster_api_ubuntu,k8s_cluster_api_ubuntu_focal,k8s_cluster_api_debian,k8s_cluster_api_flatcar,k8s_cluster_api_rockylinux
       |
       |[capi_helm]
       |kubeconfig_file = /etc/magnum/kubeconfig
       |default_helm_chart_version = $chartVersion
       |
       |[nova_client]
       |region_name = RegionOne
       |endpoint_type = publicURL
       |ca_file = /etc/magnum/ssl/ca.crt
       |
       |[glance_client]
       |region_name = RegionOne
       |endpoint_type = publicURL
       |ca_file = /etc/magnum/ssl/ca.crt
       |
       |[neutron_client]
       |region_name = RegionOne
       |endpoint_type = publicURL
       |ca_file = /etc/magnum/ssl/ca.crt
       |
       |[cinder_client]
       |region_name = RegionOne
       |endpoint_type = publicURL
       |ca_file = /etc/magnum/ssl/ca.crt
       |
       |[octavia_client]
       |region_name = RegionOne
       |endpoint_type = publicURL
       |ca_file = /etc/magnum/ssl/ca.crt
       |
       |[oslo_concurrency]
       |lock_path = /var/lib/magnum/tmp
       |""".stripMargin

  // The files every service's config.json copies in, and the ownership it sets.
  private def configJson(service: String): String =
    s"""{"command": "$service", "config_files": [
       |  {"source": "/var/lib/kolla/config_files/magnum.conf", "dest": "/etc/magnum/magnum.conf", "owner": "magnum", "perm": "0600"},
       |  {"source": "/var/lib/kolla/config_files/ca.crt", "dest": "/etc/magnum/ssl/ca.crt", "owner": "magnum", "perm": "0644"},
       |  {"source": "/var/lib/kolla/config_files/kubeconfig", "dest": "/etc/magnum/kubeconfig", "owner": "magnum", "perm": "0600"}
       |], "permissions": [
       |  {"path": "/var/log/kolla/magnum", "owner": "magnum:kolla", "recurse": true},
       |  {"path": "/var/lib/magnum", "owner": "magnum:magnum", "recurse": true}
       |]}
       |""".stripMargin

  // magnum-db-manage runs in a one-off container with a copy of magnum.conf bind-mounted (entrypoint
  // overridden, so kolla_set_configs does not run) and the driver directory on the path. `:z` relabels for
  // SELinux hosts and is ignored elsewhere. The copy names prod0's own address instead of the VIP: a connection
  // through haproxy is cut when the Galera write node changes, and a sync cut in the middle of an ALTER TABLE
  // leaves the schema half migrated. The copy is made for the one run.
  private val dbSyncScript =
    s"""set -e
       |conf=$stateDir/magnum-sync.conf
       |trap 'rm -f "$$conf"' EXIT
       |(umask 077; sed 's#@$vip:#@$initIp:#' $confRoot/magnum-api/magnum.conf > "$$conf")
       |podman run --rm --network host --user root --entrypoint magnum-db-manage -v "$$conf":/etc/magnum/magnum.conf:ro,z -v $logDir:/var/log/kolla/magnum:z -e PYTHONPATH=$pylibDir -v $pylibDir:$pylibDir:ro,z $apiBase --config-file /etc/magnum/magnum.conf upgrade
       |echo "magnum database synced"""".stripMargin

  // Runs a Python snippet in the magnum-api image, with its own interpreter (the one named on the first line of
  // magnum-db-manage), which has pymysql. `body` is indented lines inside a `try`; the connection is `c`. Exit 0
  // when the snippet ends normally, 1 on any error.
  private def dbProbe(body: String): String =
    s"""podman run --rm -i --network host --entrypoint sh $apiBase -c 'exec $$(head -1 "$$(command -v magnum-db-manage)" | sed "s/^#!//") -' >/dev/null 2>&1 <<'PYEOF'
       |import sys, pymysql
       |try:
       |    c = pymysql.connect(host='$vip', port=${ProdSite.mysqlPort}, user='$dbUser', password='${dbPassword.reveal}', database='$dbName')
       |$body
       |except Exception:
       |    sys.exit(1)
       |PYEOF""".stripMargin

  private val dbStamp = Resource.sha256(dbSyncScript + magnumConf(""))
  // True when prod0 has finished the sync that has this stamp: the table `orphera_magnum_synced` holds it. (The
  // tables themselves say little: `cluster_template` exists after an early migration step, so a node that
  // waited for it started against a database that was still being migrated.)
  private val dbInState =
    dbProbe(
      s"""    assert c.cursor().execute("SELECT 1 FROM orphera_magnum_synced WHERE stamp='$dbStamp'") == 1"""
    )
  // Written by prod0 after the sync has succeeded, as the magnum user, through the VIP.
  private val dbMark =
    dbProbe(
      s"""    cur = c.cursor()
         |    cur.execute('CREATE TABLE IF NOT EXISTS orphera_magnum_synced (stamp VARCHAR(64) NOT NULL)')
         |    cur.execute('DELETE FROM orphera_magnum_synced')
         |    cur.execute("INSERT INTO orphera_magnum_synced (stamp) VALUES ('$dbStamp')")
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

  // ---- the Kubernetes node image -------------------------------------------

  private def fill(s: String): String =
    s.replace("@@STATE@@", stateDir).replace("@@HELPER@@", helperPath)

  // A step that runs for minutes with no output can lose its connection to the agent, so the download and the
  // upload each print a line every 20 seconds while they work.
  private val heartbeat =
    """heartbeat() { "$@" & P=$!; while kill -0 $P 2>/dev/null; do sleep 20; echo "still working ($(date +%H:%M:%S))"; done; wait $P; }"""

  // What was asked for, to tell a downloaded image from one for another choice.
  private val imageChoice =
    Resource.sha256(
      k8sVersion + "|" + k8sMinor + "|" + k8sImageUrl + "|" + k8sOsVersion + "|" + manifestUrl
    )

  // Step one: choose the image, download it and check it, and note what was chosen in image.current.
  private val fetchImageScript =
    fill(
      s"""set -e
         |$heartbeat
         |K8S_VERSION='$k8sVersion'
         |K8S_MINOR='$k8sMinor'
         |IMAGE_URL='$k8sImageUrl'
         |OS_VERSION='$k8sOsVersion'
         |MANIFEST_URL='$manifestUrl'
         |SUM=
         |if [ -z "$$IMAGE_URL" ]; then
         |  curl -fsSL --retry 3 --connect-timeout 30 -o @@STATE@@/manifest.json "$$MANIFEST_URL" || { echo "cannot download $$MANIFEST_URL - set K8S_IMAGE_URL, K8S_VERSION and K8S_OS_VERSION" >&2; exit 1; }
         |  python3 -I - <<'PY' > @@STATE@@/image.env
         |import json, os, re, sys
         |data = json.load(open(os.environ.get('MANIFEST', '@@STATE@@/manifest.json')))
         |want_version = os.environ.get('WANT_VERSION', '')
         |want_minor = os.environ.get('WANT_MINOR', '')
         |entries = []
         |def walk(obj):
         |    if isinstance(obj, dict):
         |        if 'url' in obj and 'name' in obj:
         |            entries.append(obj)
         |        else:
         |            for v in obj.values():
         |                walk(v)
         |    elif isinstance(obj, list):
         |        for v in obj:
         |            walk(v)
         |walk(data)
         |found = []
         |for e in entries:
         |    m = re.search(r'kube-v(\\d+)\\.(\\d+)\\.(\\d+)', e['name'])
         |    if not m:
         |        continue
         |    ver = tuple(int(x) for x in m.groups())
         |    vs = 'v%d.%d.%d' % ver
         |    if want_version and vs != want_version:
         |        continue
         |    if want_minor and '%d.%d' % ver[:2] != want_minor:
         |        continue
         |    osv = '24.04' if 'noble' in e['name'] else '22.04'
         |    found.append((ver, osv, vs, e))
         |if not found:
         |    sys.stderr.write('no image in the manifest matches; names seen: %s\\n' % [e.get('name') for e in entries][:10])
         |    sys.exit(1)
         |found.sort(key=lambda t: (t[0], t[1]))
         |ver, osv, vs, e = found[-1]
         |print("IMAGE_URL='%s'" % e['url'])
         |print("K8S_VERSION='%s'" % vs)
         |print("OS_VERSION='%s'" % osv)
         |print("SUM='%s'" % str(e.get('checksum', '')).replace('sha256:', ''))
         |PY
         |  . @@STATE@@/image.env
         |fi
         |if [ -z "$$IMAGE_URL" ] || [ -z "$$K8S_VERSION" ] || [ -z "$$OS_VERSION" ]; then
         |  echo "need the image URL, K8S_VERSION and K8S_OS_VERSION" >&2
         |  exit 1
         |fi
         |echo "image: $$IMAGE_URL ($$K8S_VERSION, Ubuntu $$OS_VERSION)"
         |IMG=@@STATE@@/k8s-image-$$K8S_VERSION.qcow2
         |rm -f @@STATE@@/k8s-image.qcow2
         |if [ -s $$IMG ] && [ -n "$$SUM" ] && ! echo "$$SUM  $$IMG" | sha256sum -c - >/dev/null 2>&1; then
         |  echo "the kept image file does not match its checksum; downloading it again"
         |  rm -f $$IMG
         |fi
         |if [ ! -s $$IMG ]; then
         |  heartbeat curl -fsSL --retry 3 --connect-timeout 30 -o $$IMG.part "$$IMAGE_URL" || { rm -f $$IMG.part; echo "cannot download the image - put it at $$IMG and run again" >&2; exit 1; }
         |  mv $$IMG.part $$IMG
         |fi
         |if [ -n "$$SUM" ]; then
         |  echo "$$SUM  $$IMG" | sha256sum -c - || { echo "checksum mismatch after the download - the image at $$IMAGE_URL differs from its manifest entry" >&2; exit 1; }
         |fi
         |MAGIC=$$(head -c 3 $$IMG)
         |if [ "$$MAGIC" != "QFI" ]; then
         |  echo "$$IMG is not a qcow2 file - delete it and run again" >&2
         |  exit 1
         |fi
         |ls -l $$IMG
         |printf "IMG='%s'\\nK8S_VERSION='%s'\\nOS_VERSION='%s'\\nCHOICE='%s'\\n" "$$IMG" "$$K8S_VERSION" "$$OS_VERSION" "$imageChoice" > @@STATE@@/image.current
         |echo "image ready: $$IMG"""".stripMargin
    )

  // Step two: upload what step one noted.
  private val uploadImageScript =
    fill(
      s"""set -e
         |$heartbeat
         |. @@STATE@@/image.current
         |heartbeat @@HELPER@@ image-upload "$$IMG" "$$K8S_VERSION" "$$OS_VERSION"""".stripMargin
    )

  private val imagePresent = s"$helperPath image-present >/dev/null 2>&1"
  // Nothing to fetch when Glance has an image, or the file for this choice is there.
  private val imageFetched =
    s"""$imagePresent || ( [ -s $stateDir/image.current ] && . $stateDir/image.current && [ "$$CHOICE" = "$imageChoice" ] && [ -s "$$IMG" ] )"""

  // The other nodes' gate: the magnum service user can get a token (prod0 registers it) and prod0 has marked
  // the database as synced.
  private val tokenOk =
    s"""curl -sf --cacert $caCert -o /dev/null -H 'Content-Type: application/json' -d '{"auth":{"identity":{"methods":["password"],"password":{"user":{"name":"magnum","domain":{"name":"Default"},"password":"${magnumPassword.reveal}"}}},"scope":{"project":{"name":"service","domain":{"name":"Default"}}}}}' $ksUrl/v3/auth/tokens"""
  private val writerDone = s"$tokenOk && $dbInState"
  private val waitForWriter =
    s"""probe() {
       |$writerDone
       |}
       |for i in $$(seq 1 120); do probe && exit 0; sleep 5; done
       |echo "the magnum service user or the magnum tables never appeared: $initNode has not finished the database sync and registration" >&2
       |exit 1""".stripMargin

  // The conductor reports in every few seconds; give it three minutes to appear as `up` through the API.
  private val conductorUp = s"$helperPath mservices >/dev/null 2>&1"
  private val waitConductorUp =
    s"""for i in $$(seq 1 36); do $helperPath mservices && exit 0; sleep 5; done
       |echo "magnum-conductor never reported up - see 'journalctl -xeu orphera-magnum-conductor'" >&2
       |exit 1""".stripMargin

  private val routeTarget = ProdSite.providerPoolStart
  private val routeOk = s"ip route get $routeTarget >/dev/null 2>&1"
  private val routeScript =
    s"""ip route get $routeTarget
       |echo "route to the provider network ok"""".stripMargin

  // The test cluster is made again when this changes: the configuration, the driver and the image choice.
  private val cycleStamp = Resource.sha256(
    magnumConf(
      ""
    ) + driverStamp + dnsServer + k8sVersion + k8sMinor + k8sImageUrl + k8sOsVersion + manifestUrl
  )
  private val cycleStampFile = s"$stateDir/cycle.stamp"
  private val cycleCurrent =
    s"""[ "$$(cat $cycleStampFile 2>/dev/null)" = "$cycleStamp" ]"""
  // The helper writes to a log: the heartbeat lines would otherwise push its error message out of the few lines
  // the apply shows for a failed command. On a failure the last lines of the log are the last thing printed.
  private val cycleLog = s"$stateDir/cycle.log"
  private val cycleScript =
    s"""set -e
       |$heartbeat
       |heartbeat sh -c '$helperPath cluster-cycle > $cycleLog 2>&1' || { tail -n 4 $cycleLog; exit 1; }
       |tail -n 1 $cycleLog
       |echo $cycleStamp > $cycleStampFile""".stripMargin

  // One service: its resources (written before it starts), the ones that decide when it restarts.
  private final case class Svc(
      unit: ApplyResource,
      resources: List[ApplyResource],
      deps: List[ApplyResource],
      conf: ApplyResource
  )

  def describe(target: Node): List[ApplyResource] =
    val node = target.name
    val ip = members.toMap.apply(node)
    val isInit = node == initNode
    val conf = magnumConf(ip)
    val tools = hostPackages.map(p => pkg(p, updateCache = true))
    val podman = tools(0)
    val opensslPkg = tools(1)
    val curlPkg = tools(2)
    val tarPkg = tools(5)

    val mirrorDir = directory("/etc/containers/registries.conf.d").after(podman)
    val mirror = file(
      "/etc/containers/registries.conf.d/orphera-kolla-cache.conf",
      registryMirror,
      mode = "0644"
    ).after(mirrorDir)
    val pulled = pullImages(
      "pull the Magnum images",
      images,
      hint = "the Image(...) values in prod_magnum_cluster.scala",
      timeout = 2400
    ).after(podman, mirror)
    val commandsOk = command(
      "check that the commands are in the images",
      imageCommandsScript,
      unless = imageCommandsOk,
      timeout = 300
    ).after(pulled)

    val caDirectory = directory(caDir, mode = "0755").after(podman)
    // The prod CA, from Keystone's TLS handshake on the VIP.
    val ca = serverCa(
      "fetch Keystone's CA from its TLS handshake on the VIP",
      vip,
      ProdSite.keystonePort,
      caCert,
      hint =
        "apply prod_keystone_cluster.scala and prod_mariadb_haproxy_keepalived.scala (the VIP's port 5000)"
    ).after(caDirectory, opensslPkg)

    val logDirectory = directory(logDir)
    val stateDirectory = directory(stateDir)
    val dataDirectory = directory(dataDir).after(stateDirectory)
    val tmpDirectory = directory(s"$dataDir/tmp").after(dataDirectory)
    val buildDirectory = directory(buildDir).after(stateDirectory)
    val pylibDirectory = directory(pylibDir).after(stateDirectory)

    val helm = command(
      "install helm",
      installHelmScript,
      unless = helmInstalled,
      timeout = 300
    ).after(curlPkg, tarPkg, stateDirectory)

    val unitServices = containers.map(c => service(c.unitName))
    val driver = command(
      "install the Cluster API driver for Magnum",
      driverScript,
      unless = driverCurrent,
      timeout = 1800
    ).after(
      (commandsOk :: pulled :: podman :: curlPkg :: helm :: stateDirectory :: pylibDirectory :: buildDirectory :: Nil)*
    ).notifies(unitServices*)

    // One config directory per service, mounted by Kolla at /var/lib/kolla/config_files.
    val svcs = serviceNames.zip(containers).zip(unitServices).map {
      case ((name, c), unitService) =>
        val dir = s"$confRoot/$name"
        val dirRes = directory(dir, mode = "0755")
        val confFile = secretFile(
          s"$dir/magnum.conf",
          Secret(
            conf
          ), // it holds the database, message bus and service passwords
          mode = "0600",
          owner = "root",
          group = "root"
        ).after(dirRes).notifies(unitService)
        val kollaCa = fileCopy(
          s"$dir/ca.crt",
          caCert,
          mode = "0644"
        ).after(ca, dirRes).notifies(unitService)
        // The management cluster's kubeconfig, from the secret store (utils/prod-capi-kubeconfig.sh).
        val kubeconfig = secretFile(
          s"$dir/kubeconfig",
          mgmtKubeconfig,
          mode = "0600",
          owner = "root",
          group = "root"
        ).after(dirRes).notifies(unitService)
        val kollaJson = file(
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
        Svc(
          unitService,
          List(dirRes, confFile, kollaCa, kubeconfig, kollaJson, unitFile),
          List(confFile, kollaCa, kubeconfig, kollaJson, unitFile),
          confFile
        )
    }
    val apiConf = svcs.last.conf

    val helperFile = secretFile(
      helperPath,
      Secret(helper(node, ip)), // it holds the admin password
      mode = "0700",
      owner = "root",
      group = "root"
    )

    // One writer (prod0): the registration in Keystone and the database sync. The other nodes wait for both (a
    // token for the magnum user, and the mark the sync leaves in the database).
    val registered: Option[ApplyResource] =
      if isInit then
        Some(
          keystoneEntries(
            "register Magnum and its trustee domain in Keystone",
            "magnum",
            magnumPassword,
            List(
              KeystoneService("magnum", "container-infra", s"$magnumUrl/v1")
            ),
            ksUrl,
            adminPassword,
            caCert,
            domain = Some(
              KeystoneDomain(
                "magnum",
                "Owns users and projects created by magnum",
                "magnum_domain_admin",
                domainAdminPassword
              )
            )
          ).after(ca)
        )
      else None
    val waited: Option[ApplyResource] =
      if isInit then None
      else
        Some(
          command(
            s"wait for $initNode's database sync and Keystone registration",
            waitForWriter,
            unless = writerDone,
            timeout = 660
          ).after(ca, pulled, curlPkg)
        )
    val dbSync: Option[ApplyResource] =
      if isInit then
        Some(
          command(
            "magnum-db-manage upgrade",
            dbSyncWithStamp,
            unless = dbCurrent,
            timeout = 600
          ).after(
            (commandsOk :: driver :: apiConf :: logDirectory :: stateDirectory :: registered.toList)*
          )
        )
      else None

    val running = svcs.map { s =>
      s.unit.after(
        ((pulled :: driver :: logDirectory :: dataDirectory :: tmpDirectory :: s.deps) ++
          dbSync.toList ++ registered.toList ++ waited.toList)*
      )
    }

    // The API answers its version document without a token (200, or 300 for a list of versions).
    val answering = waitForHttp(
      "magnum-api answers on its port",
      s"http://$ip:$apiPort/",
      status = List(200, 300),
      timeout = 180,
      hint = s"see 'journalctl -xeu orphera-magnum-api' and $logDir"
    ).after(running*)
    val reporting = command(
      "this node's conductor reports up through the API",
      waitConductorUp,
      unless = conductorUp,
      timeout = 240
    ).after((answering :: helperFile :: running)*)

    // prod0 only: what is shared through Keystone, Nova and Glance, and the test cluster.
    val shared: List[ApplyResource] =
      if isInit then
        val flavor = openstackFlavor(
          "make the Kubernetes node flavor",
          k8sFlavorId,
          "orphera.k8s",
          3072, // MB
          2, // vCPUs
          30, // GB
          ksUrl,
          adminPassword,
          caCert
        ).after(reporting)
        val keypair = openstackKeypair(
          "make the Kubernetes node key pair",
          "orphera-magnum",
          ksUrl,
          adminPassword,
          caCert
        ).after(reporting)
        val fetchedImage = command(
          "download the Kubernetes node image",
          fetchImageScript,
          unless = imageFetched,
          timeout = 3600
        ).after(flavor, keypair, stateDirectory, curlPkg, tools(4))
        val nodeImage = command(
          "upload the Kubernetes node image to Glance",
          uploadImageScript,
          unless = imagePresent,
          timeout = 3600
        ).after(fetchedImage)
        val clusterTemplate = command(
          "make the cluster template",
          s"$helperPath template",
          unless = s"$helperPath template-ok >/dev/null 2>&1",
          timeout = 120
        ).after(nodeImage)
        val route = command(
          "this node reaches the provider network",
          routeScript,
          unless = routeOk
        ).after(clusterTemplate)
        val cycle = command(
          "make a Kubernetes cluster, ask its API for the version, delete it",
          cycleScript,
          unless = cycleCurrent,
          timeout = 5400
        ).after(route, stateDirectory)
        List(
          flavor,
          keypair,
          fetchedImage,
          nodeImage,
          clusterTemplate,
          route,
          cycle
        )
      else Nil

    tools ++ List(
      mirrorDir,
      mirror,
      pulled,
      commandsOk,
      caDirectory,
      ca,
      logDirectory,
      stateDirectory,
      dataDirectory,
      tmpDirectory,
      buildDirectory,
      pylibDirectory,
      helm,
      driver
    ) ++ svcs.flatMap(_.resources) ++ List(
      helperFile
    ) ++ registered.toList ++ waited.toList ++ dbSync.toList ++
      running ++ List(answering, reporting) ++ shared
