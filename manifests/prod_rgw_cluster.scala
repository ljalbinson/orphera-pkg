// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Object storage for the prod cloud: the Ceph RADOS Gateway (RGW) with its S3 API and its Swift API, both
// authenticated by the prod Keystone, as a declarative description (OrpheraApply). It is the prod copy of
// rgw_single_node.scala (read its header for how RGW meets Keystone); what differs:
//
//   - Three daemons, one on each Ceph host of PROD_RGW_NODES (tst0, tst1, tst2), placed by the orchestrator
//     host label PROD_RGW_LABEL, each serving HTTPS on PROD_RGW_BACKEND_PORT (7443). haproxy on the control
//     nodes passes the VIP's port PROD_PORT_RGW (8080) through to them, TLS untouched, as for the other prod
//     APIs (prod_mariadb_haproxy_keepalived.scala, listen rgw_api). Clients use
//     https://prod.ljalbinson.com:8080 and trust the prod CA.
//   - A realm, zonegroup and zone of their own (all named PROD_RGW_REALM, `prod`), so the prod objects live in
//     the pools prod.rgw.* and never in the lab RGW's default.rgw.*, as prod-volumes is kept apart from the
//     lab's volumes. The lab RGW on tst0 (service rgw.orphera, port 8080) has no realm and is not touched.
//     Ceph makes the first realm of a cluster its default realm, and an RGW with no realm configured (the
//     lab's) would take the default realm's zone at its next start; so the description removes that default
//     again (the object default.realm in .rgw.root) whenever it names the prod realm. The prod daemons name
//     their realm, zonegroup and zone explicitly and do not need a default.
//   - TLS: the certificate prod/rgw/server-crt and its key (utils/prod-rgw-secrets.sh, signed by the prod CA,
//     names the VIP and the three hosts) are stored together, one PEM, in cephadm's certificate manager as
//     rgw_frontend_ssl_cert for the service (`certificate_source: reference`), so the key is not in the service
//     spec. The daemons verify Keystone
//     with the prod CA, which the spec gives them as their CA bundle (`custom_configs`: cephadm writes it on
//     each host itself, so no host has to be prepared before the daemon is placed).
//   - Keystone is reached through the VIP (https://10.10.1.10:5000) with the prod CA; the endpoints are
//     registered at the VIP name: object-store https://prod.ljalbinson.com:8080/swift/v1/AUTH_%(project_id)s
//     (admin: .../swift/v1) and s3 https://prod.ljalbinson.com:8080.
//
//   orphera secrets generate prod/rgw/service
//   utils/prod-rgw-secrets.sh
//   orphera apply manifests/prod_mariadb_haproxy_keepalived.scala    # the VIP's port 8080 (then utils/prod-nova-heal.sh)
//   orphera apply manifests/prod_rgw_cluster.scala --check
//   orphera apply manifests/prod_rgw_cluster.scala
//
// utils/prod-build.sh does all of this in its `rgw` step. Everything runs on PROD_CEPH_ADMIN_NODE (tst0): the
// orchestrator places the daemons on the other hosts itself.
//
// How people use it:
//   S3      `openstack ec2 credentials create` (with a prod project) gives an access key and a secret key; use
//           them with any S3 client against https://prod.ljalbinson.com:8080, path-style addressing, region
//           us-east-1, the prod CA as the CA bundle.
//   Swift   a token for a project with the role member or admin, then the object-store URL from the catalog.
//
// Prerequisites, not checked here: the Ceph cluster healthy with the orchestrator, the prod Keystone up behind
// the VIP, and routes both ways between the control nodes' network (10.10.1.0/24) and the Ceph hosts'
// (10.10.5.0/24): the Ceph hosts reach Keystone on the VIP, haproxy reaches the daemons. The first of these is
// checked by the step that waits for Keystone, the second by utils/prod-build.sh.
//
// Facts this was written from (Ceph 20.2.5, Tentacle): cephadm's RGW spec takes rgw_realm, rgw_zonegroup,
// rgw_zone, rgw_frontend_port, ssl and certificate_source; with `reference` the daemons get the PEM stored by
// `ceph orch certmgr cert set rgw_frontend_ssl_cert --service_name rgw.prod -i <pem>` (seen on the lab: RGW has
// that certificate name and no key name, so `cert-key set` is refused); `custom_configs` mounts a file into every
// daemon of the service; the image's libcurl reads /etc/pki/tls/certs/ca-bundle.crt.
//
// Commands, all guarded (docs/commands-allowed.txt): the realm, the host labels, the certificate upload, the
// redeploy, and the Swift and S3 round trips.
object prod_rgw_cluster extends OrpheraApply:
  /** The prod cloud's names, addresses and ports: config/prod-site.env, which
    * utils/prod-*.sh read too.
    */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def vip: String = site.str("PROD_VIP")
    def vipName: String = site.str("PROD_VIP_NAME")
    def keystonePort: Int = port("PROD_PORT_KEYSTONE")
    def rgwPort: Int = port("PROD_PORT_RGW")
    def backendPort: Int = port("PROD_RGW_BACKEND_PORT")
    private def port(key: String): Int = site.int(key, 1, 65535)
    def cephAdminNode: String = site.str("PROD_CEPH_ADMIN_NODE")
    def rgwNodes: List[(String, String)] = site.nodes("PROD_RGW_NODES")
    def rgwLabel: String = site.str("PROD_RGW_LABEL")
    def realm: String = site.str("PROD_RGW_REALM")

    /** Keystone as the services reach it: the VIP, with the TLS the prod CA
      * signs.
      */
    def keystoneUrl: String = s"https://$vip:$keystonePort"
  import Resources.*

  private val node = ProdSite.cephAdminNode
  override def nodes: List[String] = List(node)

  private val rgwNodes = ProdSite.rgwNodes
  require(rgwNodes.nonEmpty, "PROD_RGW_NODES names no host")
  private val label = ProdSite.rgwLabel
  require(
    label.matches("[a-z0-9][a-z0-9-]*"),
    s"PROD_RGW_LABEL is not a plain label: '$label'"
  )
  private val realm = ProdSite.realm
  require(
    realm.matches("[a-z][a-z0-9-]*") && realm != "default",
    s"PROD_RGW_REALM must be a plain name other than default: '$realm'"
  )
  // One name for the realm, the zonegroup, the zone and the service id (rgw.prod).
  private val serviceId = realm
  private val serviceName = s"rgw.$serviceId"
  private val who = s"client.$serviceName"

  private val vipName = ProdSite.vipName
  private val port = ProdSite.rgwPort
  private val backendPort = ProdSite.backendPort
  require(
    backendPort != 8080,
    "PROD_RGW_BACKEND_PORT must not be 8080: the lab RGW on tst0 holds it"
  )
  private val publicUrl = s"https://$vipName:$port"
  private val ksUrl = ProdSite.keystoneUrl
  // The admin node's address for cephOrchService, which finds the orchestrator host by address or short name.
  private val adminIp =
    rgwNodes.find(_._1 == node).map(_._2).getOrElse(rgwNodes.head._2)

  private val adminPassword = Secrets.secret("prod/keystone/admin")
  private val rgwPassword = Secrets.secret("prod/rgw/service")

  // The prod key material: one line with a literal \n per newline. A name never stored would be made up as a
  // random password, so the text is checked.
  private def stored(name: String, begin: String, script: String): String =
    val text = Secrets.get(name).replace("\\n", "\n").trim
    require(
      text.startsWith(begin),
      s"secret $name is not what $script stores: run it first"
    )
    text
  private val caPem = stored(
    "prod/keystone/ca-crt",
    "-----BEGIN CERTIFICATE-----",
    "utils/prod-keystone-secrets.sh"
  )
  private val serverCrt = stored(
    "prod/rgw/server-crt",
    "-----BEGIN CERTIFICATE-----",
    "utils/prod-rgw-secrets.sh"
  )
  private val serverKey = stored(
    "prod/rgw/server-key",
    "-----BEGIN PRIVATE KEY-----",
    "utils/prod-rgw-secrets.sh"
  )

  private val confDir = "/etc/orphera/rgw-prod"
  private val caCert = s"$confDir/ca.crt"
  private val tlsPem = s"$confDir/tls.pem"
  private val stateDir = "/var/lib/orphera"
  private val tlsStamp = s"$stateDir/rgw-$serviceId-tls.sha"
  private val helperPath = "/usr/local/sbin/orphera-prod-rgw-api"

  private val hostPackages = List("openssl", "curl", "ca-certificates", "python3")

  // ---- the realm, zonegroup and zone ----

  private val rgwAdmin = "cephadm shell -- radosgw-admin"
  private val names =
    s"--rgw-realm=$realm --rgw-zonegroup=$realm --rgw-zone=$realm"
  // The period of the realm holds the zonegroup with the zone (a committed period).
  private val committed =
    s"""$rgwAdmin period get --rgw-realm=$realm 2>/dev/null | python3 -c "import sys, json
       |t = sys.stdin.read()
       |p = json.loads(t[t.index('{'):]) if '{' in t else {}
       |zgs = (p.get('period_map') or {}).get('zonegroups') or []
       |sys.exit(0 if any(g.get('name') == '$realm' and any(z.get('name') == '$realm' for z in g.get('zones') or []) for g in zgs) else 1)"""".stripMargin
  // Prints the id of the realm when the cluster's default realm is the prod realm, nothing otherwise.
  private val defaultIsProd =
    s"""ID=$$($rgwAdmin realm get --rgw-realm=$realm 2>/dev/null | python3 -c "import sys, json
       |t = sys.stdin.read()
       |print(json.loads(t[t.index('{'):]).get('id', '') if '{' in t else '')")
       |DEF=$$($rgwAdmin realm get-default 2>/dev/null | tr -d '\\r' || true)
       |[ -n "$$ID" ] && echo "$$DEF" | grep -q -- "$$ID"""".stripMargin
  private val realmReady =
    s"""$rgwAdmin realm get --rgw-realm=$realm >/dev/null 2>&1 \\
       |  && $rgwAdmin zonegroup get --rgw-realm=$realm --rgw-zonegroup=$realm >/dev/null 2>&1 \\
       |  && $rgwAdmin zone get $names >/dev/null 2>&1 \\
       |  && $committed \\
       |  && ! ( $defaultIsProd )""".stripMargin
  private val realmScript =
    s"""set -e
       |if ! $rgwAdmin realm get --rgw-realm=$realm >/dev/null 2>&1; then
       |  $rgwAdmin realm create --rgw-realm=$realm
       |fi
       |if ! $rgwAdmin zonegroup get --rgw-realm=$realm --rgw-zonegroup=$realm >/dev/null 2>&1; then
       |  $rgwAdmin zonegroup create --rgw-realm=$realm --rgw-zonegroup=$realm --master --endpoints=$publicUrl
       |fi
       |if ! $rgwAdmin zone get $names >/dev/null 2>&1; then
       |  $rgwAdmin zone create $names --master --endpoints=$publicUrl
       |fi
       |if ! $committed; then
       |  $rgwAdmin period update --commit --rgw-realm=$realm
       |fi
       |# The first realm becomes the cluster's default, which an RGW with no realm (the lab's) would follow.
       |if $defaultIsProd; then
       |  cephadm shell -- rados -p .rgw.root rm default.realm
       |  echo "the cluster's default realm (the $realm realm) removed: the lab RGW keeps its default zone"
       |fi
       |if $defaultIsProd; then
       |  echo "the default realm is still the $realm realm" >&2
       |  exit 1
       |fi
       |echo "realm, zonegroup and zone $realm ready"""".stripMargin

  // ---- the orchestrator host labels ----

  private val wanted =
    rgwNodes.map((n, ip) => s"('$n', '$ip')").mkString("[", ", ", "]")
  // Prints `missing <name>` for a wanted host the orchestrator does not know, and the orchestrator name of each
  // wanted host that lacks the label.
  private val unlabelled =
    s"""cephadm shell -- ceph orch host ls --format json 2>/dev/null | python3 -c "import sys, json
       |t = sys.stdin.read()
       |hosts = json.loads(t[t.index('['):]) if '[' in t else []
       |for name, ip in $wanted:
       |    h = next((h for h in hosts if h.get('addr') == ip or h.get('hostname', '').split('.')[0] == name), None)
       |    if h is None:
       |        print('missing ' + name)
       |    elif '$label' not in (h.get('labels') or []):
       |        print(h['hostname'])"""".stripMargin
  private val labelScript =
    s"""set -e
       |LIST=$$($unlabelled)
       |if echo "$$LIST" | grep -q '^missing '; then
       |  echo "not orchestrator hosts (ceph orch host ls): $$(echo "$$LIST" | sed -n 's/^missing //p' | tr '\\n' ' ')" >&2
       |  exit 1
       |fi
       |for h in $$LIST; do
       |  cephadm shell -- ceph orch host label add "$$h" $label
       |done
       |echo "label $label on ${rgwNodes.map(_._1).mkString(", ")}"""".stripMargin

  // ---- the certificate ----

  // Ceph 20 keeps an RGW certificate under the service-scoped name rgw_frontend_ssl_cert and has no key name for
  // RGW (`ceph orch certmgr entity ls`: rgw keys: []): the key travels in the same PEM as the certificate, as the
  // older inline rgw_frontend_ssl_certificate did. `cert-key set` refuses (unknown entity rgw_frontend_ssl_key).
  private val certName = "rgw_frontend_ssl_cert"
  // A line of the certificate's body, to recognise it in what certmgr gives back.
  private val certMark = serverCrt.linesIterator.drop(1).next().trim
  require(
    certMark.matches("[A-Za-z0-9+/=]+"),
    "prod/rgw/server-crt is not a PEM certificate"
  )
  // What certmgr holds for the service is this certificate, with a private key in the same PEM.
  private val certStored =
    s"""S=$$(cephadm shell -- ceph orch certmgr cert get $certName --service_name $serviceName 2>/dev/null) \\
       |  && echo "$$S" | grep -qF -- '$certMark' && echo "$$S" | grep -q 'PRIVATE KEY'""".stripMargin
  private val tlsScript =
    s"""set -e
       |cephadm shell --mount $tlsPem -- ceph orch certmgr cert set $certName --service_name $serviceName -i /mnt/tls.pem
       |if ! ( $certStored ); then
       |  echo "certmgr does not give back the certificate with its key under $certName for $serviceName" >&2
       |  exit 1
       |fi
       |mkdir -p $stateDir
       |sha256sum < $tlsPem | cut -d' ' -f1 > $tlsStamp
       |echo "certificate and key stored as $certName for $serviceName"""".stripMargin
  private val tlsCurrent =
    s"""[ -f $tlsStamp ] && [ "$$(cat $tlsStamp)" = "$$(sha256sum < $tlsPem | cut -d' ' -f1)" ] && ( $certStored )"""

  // ---- the service ----

  private val caIndented = caPem.linesIterator.map("      " + _).mkString("\n")
  private val rgwSpec =
    s"""service_type: rgw
       |service_id: $serviceId
       |placement:
       |  label: $label
       |  count_per_host: 1
       |spec:
       |  rgw_realm: $realm
       |  rgw_zonegroup: $realm
       |  rgw_zone: $realm
       |  rgw_frontend_port: $backendPort
       |  ssl: true
       |  certificate_source: reference
       |custom_configs:
       |  - mount_path: /etc/pki/tls/certs/ca-bundle.crt
       |    content: |
       |$caIndented""".stripMargin

  // RGW options. The realm, zonegroup and zone are also set by cephadm from the spec, with the same values.
  private val rgwOptions: List[(String, String)] = List(
    "rgw_realm" -> realm,
    "rgw_zonegroup" -> realm,
    "rgw_zone" -> realm,
    "rgw_keystone_url" -> ksUrl,
    "rgw_keystone_admin_user" -> "rgw",
    "rgw_keystone_admin_password" -> rgwPassword.reveal,
    "rgw_keystone_admin_domain" -> "Default",
    "rgw_keystone_admin_project" -> "service",
    "rgw_keystone_accepted_roles" -> "member,admin",
    "rgw_keystone_implicit_tenants" -> "true",
    "rgw_keystone_verify_ssl" -> "true",
    "rgw_swift_account_in_url" -> "true",
    "rgw_swift_url" -> publicUrl,
    "rgw_s3_auth_use_keystone" -> "true"
  )

  private val daemonsListed =
    s"cephadm shell -- ceph orch ps --daemon-type rgw 2>/dev/null | grep -q '$serviceName\\.'"
  // RGW keeps the admin token it got for user rgw until it restarts, and reads its options at start. cephadm
  // writes the certificate into a daemon's files when it deploys it, so a restart would keep the old one: the
  // daemons are redeployed. The waits below follow.
  private val restartScript =
    s"""set -e
       |if ! $daemonsListed; then
       |  echo "no $serviceName daemon to redeploy"
       |  exit 0
       |fi
       |cephadm shell -- ceph orch redeploy $serviceName
       |echo "$serviceName redeployed"""".stripMargin

  // ---- the round trips (through the VIP, as a client would) ----

  // Standard-library Python, as rgw_single_node.scala's helper, through TLS to Keystone (the VIP address) and to
  // the object store (the VIP name, resolved to the VIP here if DNS does not know it). Plain string filled in with
  // replace(). Subcommands: catalog | swift-cycle | s3-cycle.
  private val apiHelperPython =
    """#!/usr/bin/python3
import hashlib, hmac, json, socket, ssl, sys, time, urllib.request, urllib.error

KS = '@@KS@@/v3'
RGW_HOST = '@@RGWHOST@@'
RGW_PORT = @@RGWPORT@@
VIP = '@@VIP@@'
ADMIN_PW = '@@ADMINPW@@'
CTX = ssl.create_default_context(cafile='@@CA@@')

_resolve = socket.getaddrinfo


def resolve(host, *args, **kw):
    # The VIP name may be unknown to this host's resolver; it is the VIP.
    try:
        return _resolve(host, *args, **kw)
    except socket.gaierror:
        if host == RGW_HOST:
            return _resolve(VIP, *args, **kw)
        raise


socket.getaddrinfo = resolve


def call(method, url, body=None, token=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header('Content-Type', 'application/json')
    if token:
        req.add_header('X-Auth-Token', token)
    try:
        r = urllib.request.urlopen(req, context=CTX, timeout=60)
        status, text, headers = r.status, r.read().decode(), r.headers
    except urllib.error.HTTPError as e:
        status, text, headers = e.code, e.read().decode(), e.headers
    try:
        parsed = json.loads(text) if text else {}
    except ValueError:
        parsed = {}
    return status, parsed, headers


def raw(method, url, headers, data=b''):
    # data is bytes, never None, so a PUT carries Content-Length: 0
    req = urllib.request.Request(url, data=data, method=method)
    for k, v in headers.items():
        req.add_header(k, v)
    try:
        r = urllib.request.urlopen(req, context=CTX, timeout=60)
        return r.status, r.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()


def die(msg):
    sys.stderr.write(msg + '\n')
    sys.exit(1)


def get_token(user, password, project):
    body = {'auth': {'identity': {'methods': ['password'], 'password': {'user': {'name': user, 'domain': {'name': 'Default'}, 'password': password}}}, 'scope': {'project': {'name': project, 'domain': {'name': 'Default'}}}}}
    status, parsed, headers = call('POST', KS + '/auth/tokens', body)
    if status != 201:
        die('token request for %s failed: HTTP %s %s' % (user, status, parsed))
    return headers['X-Subject-Token'], parsed


def endpoint(parsed, kind):
    for c in parsed['token']['catalog']:
        if c['type'] == kind:
            for e in c['endpoints']:
                if e['interface'] == 'public':
                    return e['url']
    return None


def catalog():
    _, p = get_token('admin', ADMIN_PW, 'admin')
    print('catalog types: ' + ' '.join(sorted(c['type'] for c in p['token']['catalog'])))
    print('object-store url: %s' % endpoint(p, 'object-store'))
    print('s3 url: %s' % endpoint(p, 's3'))


def swift_cycle():
    token, parsed = get_token('admin', ADMIN_PW, 'admin')
    url = endpoint(parsed, 'object-store')
    if not url:
        die('no object-store endpoint in the catalog; apply prod_rgw_cluster.scala again')
    if '%(' in url:
        die('the catalog URL still has an unreplaced placeholder: %s' % url)
    h = {'X-Auth-Token': token}
    name = 'orphera-test-%d' % int(time.time())
    payload = ('orphera-swift-%d' % int(time.time())).encode()
    s, b = raw('PUT', '%s/%s' % (url, name), h)
    if s not in (201, 202):
        die('container create failed: HTTP %s %r (is rgw_keystone configured, and the role member or admin?)' % (s, b[:200]))
    try:
        s, b = raw('PUT', '%s/%s/obj' % (url, name), h, payload)
        if s != 201:
            die('object upload failed: HTTP %s %r' % (s, b[:200]))
        s, b = raw('GET', '%s/%s/obj' % (url, name), h)
        if s != 200 or b != payload:
            die('object read back wrongly: HTTP %s %r' % (s, b[:80]))
    finally:
        raw('DELETE', '%s/%s/obj' % (url, name), h)
        raw('DELETE', '%s/%s' % (url, name), h)
    s, _ = raw('GET', '%s/%s' % (url, name), h)
    if s != 404:
        die('container %s is still there after the delete: HTTP %s' % (name, s))
    print('swift cycle ok: container and object made at %s, read back, deleted' % url)


def s3_call(method, path, ak, sk, body=b''):
    host = '%s:%d' % (RGW_HOST, RGW_PORT)
    amz = time.strftime('%Y%m%dT%H%M%SZ', time.gmtime())
    date = amz[:8]
    phash = hashlib.sha256(body).hexdigest()
    signed = 'host;x-amz-content-sha256;x-amz-date'
    canon = '\n'.join([method, path, '', 'host:%s\nx-amz-content-sha256:%s\nx-amz-date:%s\n' % (host, phash, amz), signed, phash])
    scope = '%s/us-east-1/s3/aws4_request' % date
    sts = '\n'.join(['AWS4-HMAC-SHA256', amz, scope, hashlib.sha256(canon.encode()).hexdigest()])

    def mac(key, msg):
        return hmac.new(key, msg.encode(), hashlib.sha256).digest()

    k = mac(('AWS4' + sk).encode(), date)
    k = mac(k, 'us-east-1')
    k = mac(k, 's3')
    k = mac(k, 'aws4_request')
    sig = hmac.new(k, sts.encode(), hashlib.sha256).hexdigest()
    headers = {'x-amz-content-sha256': phash, 'x-amz-date': amz,
               'Authorization': 'AWS4-HMAC-SHA256 Credential=%s/%s, SignedHeaders=%s, Signature=%s' % (ak, scope, signed, sig)}
    return raw(method, 'https://' + host + path, headers, body)


def s3_cycle():
    token, parsed = get_token('admin', ADMIN_PW, 'admin')
    uid = parsed['token']['user']['id']
    pid = parsed['token']['project']['id']
    s, p, _ = call('POST', KS + '/users/%s/credentials/OS-EC2' % uid, {'tenant_id': pid}, token)
    if s != 201:
        die('creating EC2 credentials failed: HTTP %s %s' % (s, p))
    ak, sk = p['credential']['access'], p['credential']['secret']
    bucket = 'orphera-test-%d' % int(time.time())
    payload = ('orphera-s3-%d' % int(time.time())).encode()
    try:
        s, b = s3_call('PUT', '/' + bucket, ak, sk)
        if s != 200:
            die('bucket create failed: HTTP %s %r (is rgw_s3_auth_use_keystone set?)' % (s, b[:200]))
        try:
            s, b = s3_call('PUT', '/%s/obj' % bucket, ak, sk, payload)
            if s != 200:
                die('object upload failed: HTTP %s %r' % (s, b[:200]))
            s, b = s3_call('GET', '/%s/obj' % bucket, ak, sk)
            if s != 200 or b != payload:
                die('object read back wrongly: HTTP %s %r' % (s, b[:80]))
        finally:
            s3_call('DELETE', '/%s/obj' % bucket, ak, sk)
            s3_call('DELETE', '/' + bucket, ak, sk)
        s, _ = s3_call('HEAD', '/' + bucket, ak, sk)
        if s != 404:
            die('bucket %s is still there after the delete: HTTP %s' % (bucket, s))
    finally:
        call('DELETE', KS + '/users/%s/credentials/OS-EC2/%s' % (uid, ak), None, token)
    print('s3 cycle ok: bucket and object made with EC2 credentials at https://%s:%d, read back, deleted' % (RGW_HOST, RGW_PORT))


if __name__ == '__main__':
    cmd = sys.argv[1] if len(sys.argv) > 1 else ''
    if cmd == 'catalog':
        catalog()
    elif cmd == 'swift-cycle':
        swift_cycle()
    elif cmd == 's3-cycle':
        s3_cycle()
    else:
        die('usage: orphera-prod-rgw-api catalog | swift-cycle | s3-cycle')
"""

  private val helper =
    apiHelperPython
      .replace("@@KS@@", ksUrl)
      .replace("@@RGWHOST@@", vipName)
      .replace("@@RGWPORT@@", port.toString)
      .replace("@@VIP@@", ProdSite.vip)
      .replace("@@ADMINPW@@", adminPassword.reveal)
      .replace("@@CA@@", caCert)

  def describe(target: Node): List[ApplyResource] =
    val tools = hostPackages.map(p => pkg(p, updateCache = true))

    val dir = directory(confDir, mode = "0700").after(tools*)
    val ca = file(caCert, caPem + "\n", mode = "0644").after(dir)
    val tls = secretFile(
      tlsPem,
      Secret(serverCrt + "\n" + serverKey + "\n"),
      mode = "0600",
      owner = "root",
      group = "root"
    ).after(dir)
    val helperFile = secretFile(
      helperPath,
      Secret(helper), // it holds the admin password
      mode = "0700",
      owner = "root",
      group = "root"
    ).after(ca)

    // The Ceph hosts must reach Keystone on the VIP, and RGW must verify it with the prod CA.
    val keystoneUp = waitForHttp(
      s"Keystone answers on the VIP ($ksUrl) with the prod CA",
      s"$ksUrl/v3",
      ca = caCert,
      timeout = 60,
      hint =
        "the Ceph hosts must reach the VIP: check the routes between 10.10.5.0/24 and 10.10.1.0/24, and that the prod Keystone is up"
    ).after(ca, tools.last)

    val registered = keystoneEntries(
      "register object-store and s3 in the prod Keystone",
      "rgw",
      rgwPassword,
      List(
        KeystoneService(
          "swift",
          "object-store",
          s"$publicUrl/swift/v1/AUTH_%(project_id)s",
          Some(s"$publicUrl/swift/v1")
        ),
        KeystoneService("s3", "s3", publicUrl)
      ),
      ksUrl,
      adminPassword,
      caCert,
      roles = List("member")
    ).after(keystoneUp)

    val realmReadyRes = command(
      s"the realm, zonegroup and zone $realm (the pools $realm.rgw.*), not the cluster's default realm",
      realmScript,
      unless = realmReady,
      timeout = 600
    ).after(tools*)

    val config = cephConfig(
      s"set the options of $who (realm, Keystone)",
      who,
      rgwOptions
    ).after(realmReadyRes, registered)

    val labels = command(
      s"the orchestrator label $label on ${rgwNodes.map(_._1).mkString(", ")}",
      labelScript,
      unless = s"""LIST=$$($unlabelled) && [ -z "$$LIST" ]""",
      timeout = 300
    ).after(tools*)

    val cert = command(
      s"the TLS certificate and key of $serviceName in cephadm's certificate manager",
      tlsScript,
      unless = tlsCurrent,
      timeout = 300
    ).after(tls)

    // The options and the certificate go in before the service, so a new daemon starts with them.
    val service = cephOrchService(
      s"apply the $serviceName service (label $label, HTTPS on $backendPort)",
      "rgw",
      serviceId,
      rgwSpec,
      adminIp,
      node
    ).after(config, labels, cert)

    val restarted = command(
      s"redeploy $serviceName so it takes its new Keystone token, options and certificate",
      restartScript,
      onlyIf = daemonsListed,
      onChangeOnly = true,
      timeout = 600
    ).after(service)

    // Each daemon serves the Swift capabilities document over TLS with the prod certificate.
    val waits = rgwNodes.map { (n, ip) =>
      waitForHttp(
        s"wait for the RGW on $n to serve Swift on https://$ip:$backendPort",
        s"https://$ip:$backendPort/swift/info",
        ca = caCert,
        consecutive = 3,
        timeout = 600,
        interval = 5,
        hint =
          s"check 'ceph orch ps --daemon-type rgw' and 'ceph health detail' (the daemon on $n), and 'ceph orch certmgr cert check'"
      ).after(restarted)
    }

    // Through the VIP: needs the rgw_api listener of prod_mariadb_haproxy_keepalived.scala.
    val viaVip = waitForHttp(
      s"the object store answers on $publicUrl (the VIP, through haproxy)",
      s"$publicUrl/swift/info",
      ca = caCert,
      resolve = s"$vipName:$port:${ProdSite.vip}",
      consecutive = 3,
      timeout = 120,
      interval = 5,
      hint =
        s"apply prod_mariadb_haproxy_keepalived.scala (listen rgw_api on the VIP's port $port)"
    ).after(waits*)

    val swift = command(
      "a container and an object through the Swift API with a Keystone token (through the VIP)",
      s"$helperPath swift-cycle",
      unless = s"$helperPath swift-cycle >/dev/null 2>&1",
      timeout = 180
    ).after(viaVip, helperFile)
    val s3 = command(
      "a bucket and an object through the S3 API with EC2 credentials (through the VIP)",
      s"$helperPath s3-cycle",
      unless = s"$helperPath s3-cycle >/dev/null 2>&1",
      timeout = 180
    ).after(viaVip, helperFile)

    tools ++ List(
      dir,
      ca,
      tls,
      helperFile,
      keystoneUp,
      registered.notifies(restarted),
      realmReadyRes,
      config.notifies(restarted),
      labels,
      cert.notifies(restarted),
      service,
      restarted
    ) ++ waits ++ List(viaVip, swift, s3)
