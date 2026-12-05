// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.kolla.*

// OpenStack Horizon (the web dashboard) on the three nodes of the prod cloud (prod0, prod1, prod2), Kolla image
// under podman, Apache + mod_wsgi, HTTPS, as a declarative description (OrpheraApply). It is
// horizon_single_node.scala made into three identical nodes; read that file for the long explanation of its
// pieces and prod_placement_cluster.scala for what differs between one node and three.
//
//   orphera secrets generate prod/horizon/secret-key
//   orphera apply manifests/prod_horizon_cluster.scala --check
//   orphera apply manifests/prod_horizon_cluster.scala
//   orphera apply manifests/prod_mariadb_haproxy_keepalived.scala    # the VIP's port 443
//
// Then open https://prod.ljalbinson.com/ (the CA is the prod Keystone CA, secret prod/keystone/ca-crt; import it
// into the browser or accept the warning). Sign in as `admin`, domain Default, with the password of the secret
// prod/keystone/admin.
//
// Prerequisites, not checked here: the prod Keystone (prod_keystone_cluster.scala, with its secrets from
// utils/prod-keystone-secrets.sh) and the memcached on the three nodes. Cinder, Glance, Neutron, Nova and
// Placement are optional: their panels appear when they are in the Keystone catalog.
//
// What differs from the single node:
//   - Each node's Apache listens on the node's own address, port 443, so that haproxy can hold the VIP's port 443
//     on the same node (it passes the TLS through, mode tcp). The certificate is the one the three Keystone nodes
//     use (prod/keystone/server-crt and server-key): it names the VIP, its DNS name and every node.
//   - The sessions are in the three memcached servers (Django's cache sessions), not in files of one container,
//     so a node can fail and a signed-in user stays signed in. A session is lost when memcached is restarted
//     on all three nodes, and the browser goes back to the login page.
//   - Keystone is reached through the VIP address (https://10.10.1.10:5000) with the prod CA from the secret store.
//   - There is no database, no registration in Keystone and no single sign-on (there is no Keycloak in prod), so
//     the three nodes do the same and no node is special.
//   - The last step signs in as admin like a browser would, against this node's own address.
object prod_horizon_cluster extends OrpheraApply:
  /** The prod cloud's names, addresses and ports: config/prod-site.env, which
    * utils/prod-*.sh read too.
    */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def vip: String = site.str("PROD_VIP")
    def vipName: String = site.str("PROD_VIP_NAME")
    def kollaRegistry: String = site.str("PROD_KOLLA_REGISTRY")
    def kollaCache: String = site.str("PROD_KOLLA_CACHE")
    def keystonePort: Int = port("PROD_PORT_KEYSTONE")
    def horizonPort: Int = port("PROD_PORT_HORIZON")
    def memcachedPort: Int = port("PROD_PORT_MEMCACHED")
    private def port(key: String): Int = site.int(key, 1, 65535)
    def controlNodes: List[(String, String)] = site.nodes("PROD_CONTROL_NODES")

    /** Keystone as the services reach it: the VIP, with the TLS the prod CA
      * signs.
      */
    def keystoneUrl: String = s"https://$vip:$keystonePort"
  import Resources.*

  private val members = ProdSite.controlNodes
  override def nodes: List[String] = members.map(_._1)
  private val port = ProdSite.horizonPort

  private val vip = ProdSite.vip
  private val vipName = ProdSite.vipName
  private val ksUrl = ProdSite.keystoneUrl

  private val registry = ProdSite.kollaRegistry
  private val cacheHostPort = ProdSite.kollaCache

  private val adminPassword = Secrets.secret("prod/keystone/admin")
  // Signs the session ids and the CSRF tokens; the same on every node.
  private val secretKey = Secrets.secret("prod/horizon/secret-key")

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

  private val webDir = "/etc/kolla/horizon-web"
  private val logDir = "/var/log/kolla/horizon"
  private val caCert = s"$webDir/ca.crt"

  private val horizonWeb = Container(
    name = ContainerName("horizon"),
    image = Image("horizon", Release.R2025_1, Base.UbuntuNoble, registry),
    mounts = List(
      Mount(webDir, "/var/lib/kolla/config_files"),
      Mount(logDir, "/var/log/kolla/horizon", Access.ReadWrite)
    ),
    env = List("KOLLA_CONFIG_STRATEGY" -> "COPY_ALWAYS"),
    description = Some("Horizon for the prod cloud managed by Orphera"),
    settleSeconds = 10
  )
  private val webImage = horizonWeb.image.ref

  private val hostPackages =
    List("podman", "openssl", "curl", "ca-certificates", "python3")

  private val registryMirror =
    s"""[[registry]]
       |prefix = "quay.io"
       |location = "quay.io"
       |
       |[[registry.mirror]]
       |location = "$cacheHostPort"
       |insecure = true
       |""".stripMargin

  private val memcachedLocations =
    members.map((_, ip) => s"'$ip:${ProdSite.memcachedPort}'").mkString(", ")
  // The names and addresses a browser (or the check) may open Horizon by.
  private val origins =
    (vipName :: vip :: members.flatMap((n, ip) => List(n, ip)))
      .map(h => s"'https://$h'")
      .mkString(", ")

  // Sessions in the three memcached servers (Django's cache sessions): the cache is shared, so any node
  // finds the session another node made. COMPRESS_OFFLINE matches how the Kolla image prepared its static
  // files at build time.
  private val localSettings: String =
    s"""|import os
       |from django.utils.translation import gettext_lazy as _
       |from openstack_dashboard.settings import HORIZON_CONFIG
       |
       |DEBUG = False
       |WEBROOT = '/'
       |ALLOWED_HOSTS = ['*']
       |SECRET_KEY = '${secretKey.reveal}'
       |TIME_ZONE = 'UTC'
       |
       |SESSION_ENGINE = 'django.contrib.sessions.backends.cache'
       |SESSION_COOKIE_HTTPONLY = True
       |# HTTPS, so the cookies are Secure-flagged.
       |CSRF_COOKIE_SECURE = True
       |SESSION_COOKIE_SECURE = True
       |CSRF_TRUSTED_ORIGINS = [$origins]
       |CACHES = {
       |    'default': {
       |        'BACKEND': 'django.core.cache.backends.memcached.PyMemcacheCache',
       |        'LOCATION': [$memcachedLocations],
       |    },
       |}
       |COMPRESS_OFFLINE = True
       |
       |OPENSTACK_HOST = '$vip'
       |OPENSTACK_KEYSTONE_URL = '$ksUrl/v3'
       |OPENSTACK_SSL_CACERT = '/etc/openstack-dashboard/ca.crt'
       |OPENSTACK_KEYSTONE_MULTIDOMAIN_SUPPORT = False
       |OPENSTACK_KEYSTONE_DEFAULT_DOMAIN = 'Default'
       |OPENSTACK_KEYSTONE_DEFAULT_ROLE = 'member'
       |OPENSTACK_API_VERSIONS = {
       |    'identity': 3,
       |    'volume': 3,
       |}
       |""".stripMargin

  // The check that the image has the memcached client the session engine needs.
  private val pymemcacheThere =
    s"""podman run --rm --entrypoint sh $webImage -c '/var/lib/kolla/venv/bin/python -c "import pymemcache"' >/dev/null 2>&1"""

  // The vhost (on the node's address) and config.json are generated into `out` (the real directory, or a
  // temporary one for the guard to compare with). The site-packages directory (where openstack_dashboard and
  // the collected static files live), the Apache flavour and the module paths are read from the image.
  private def kollaScript(out: String, ip: String): String =
    s"""set -e
       |SITE=$$(podman run --rm --entrypoint sh $webImage -c '/var/lib/kolla/venv/bin/python -c "import os, openstack_dashboard; print(os.path.dirname(os.path.dirname(openstack_dashboard.__file__)))"')
       |if [ -z "$$SITE" ]; then echo "openstack_dashboard not found in $webImage" >&2; exit 1; fi
       |if podman run --rm --entrypoint sh $webImage -c 'test -d /etc/apache2/conf-enabled'; then
       |  APACHE_CONF=/etc/apache2/conf-enabled/horizon.conf
       |  APACHE_CMD="apache2 -DFOREGROUND"
       |else
       |  APACHE_CONF=/etc/httpd/conf.d/horizon.conf
       |  APACHE_CMD="/usr/sbin/httpd -DFOREGROUND"
       |fi
       |SSLMOD=$$(podman run --rm --entrypoint sh $webImage -c 'ls /usr/lib/apache2/modules/mod_ssl.so /etc/httpd/modules/mod_ssl.so /usr/lib64/httpd/modules/mod_ssl.so 2>/dev/null | head -n 1')
       |HDRMOD=$$(podman run --rm --entrypoint sh $webImage -c 'ls /usr/lib/apache2/modules/mod_headers.so /etc/httpd/modules/mod_headers.so /usr/lib64/httpd/modules/mod_headers.so 2>/dev/null | head -n 1')
       |if [ -z "$$HDRMOD" ]; then echo "mod_headers.so not found in $webImage" >&2; exit 1; fi
       |if [ -z "$$SSLMOD" ]; then echo "mod_ssl.so not found in $webImage" >&2; exit 1; fi
       |echo "site-packages: $$SITE; apache config: $$APACHE_CONF; mod_ssl: $$SSLMOD"
       |cat > $out/horizon.conf <<WSGICONF
       |<IfModule !headers_module>
       |LoadModule headers_module $$HDRMOD
       |</IfModule>
       |<IfModule !ssl_module>
       |LoadModule ssl_module $$SSLMOD
       |</IfModule>
       |Listen $ip:$port
       |ServerSignature Off
       |ServerTokens Prod
       |TraceEnable off
       |
       |<VirtualHost $ip:$port>
       |    LogLevel warn
       |    ErrorLog "$logDir/horizon-error.log"
       |    CustomLog "$logDir/horizon-access.log" combined
       |    WSGIScriptReloading On
       |    WSGIDaemonProcess horizon-http processes=2 threads=1 user=horizon group=horizon display-name=%{GROUP} python-path=$$SITE
       |    WSGIProcessGroup horizon-http
       |    WSGIScriptAlias / $$SITE/openstack_dashboard/wsgi.py
       |    WSGIPassAuthorization On
       |
       |    SSLEngine on
       |    SSLCertificateFile /etc/openstack-dashboard/horizon-server-chain.crt
       |    SSLCertificateKeyFile /etc/openstack-dashboard/horizon-server.key
       |
       |    <Directory $$SITE/openstack_dashboard>
       |        Require all granted
       |    </Directory>
       |
       |    Alias /static $$SITE/static
       |    <Location "/static">
       |        SetHandler None
       |    </Location>
       |    <Directory $$SITE/static>
       |        Require all granted
       |    </Directory>
       |</VirtualHost>
       |WSGICONF
       |cat > $out/config.json <<JSON
       |{"command": "$$APACHE_CMD", "config_files": [{"source": "/var/lib/kolla/config_files/local_settings.py", "dest": "/etc/openstack-dashboard/local_settings.py", "owner": "horizon", "perm": "0600"}, {"source": "/var/lib/kolla/config_files/ca.crt", "dest": "/etc/openstack-dashboard/ca.crt", "owner": "horizon", "perm": "0644"}, {"source": "/var/lib/kolla/config_files/horizon.conf", "dest": "$$APACHE_CONF", "owner": "horizon", "perm": "0600"}, {"source": "/var/lib/kolla/config_files/server-chain.crt", "dest": "/etc/openstack-dashboard/horizon-server-chain.crt", "owner": "horizon", "perm": "0644"}, {"source": "/var/lib/kolla/config_files/server.key", "dest": "/etc/openstack-dashboard/horizon-server.key", "owner": "horizon", "perm": "0600"}], "permissions": [{"path": "/var/log/kolla/horizon", "owner": "horizon:kolla", "recurse": true}]}
       |JSON
       |echo "kolla config written under $out"""".stripMargin

  private def kollaCurrent(ip: String) =
    s"""T=$$(mktemp -d)
       |${kollaScript("$T", ip)} >/dev/null
       |R=0
       |for f in $$T/*; do cmp -s $$f $webDir/$$(basename $$f) || R=1; done
       |rm -rf $$T
       |exit $$R""".stripMargin

  // Standard-library Python (as in horizon_single_node.scala). Plain string filled in with replace().
  // Subcommands: login-page | login | static
  // login signs in as admin the way a browser does (reads the hidden form
  // fields, posts the credentials, follows redirects) and checks that the page
  // it lands on is a signed-in page; static fetches one collected static file.
  private val checkHelperPython =
    """#!/usr/bin/python3
import http.cookiejar, re, ssl, sys, urllib.parse, urllib.request, urllib.error

BASE = '@@BASE@@'
USER = 'admin'
PASSWORD = '@@ADMINPW@@'


def die(msg):
    sys.stderr.write(msg + '\n')
    sys.exit(1)


JAR = http.cookiejar.CookieJar()


CTX = ssl.create_default_context(cafile='@@CA@@')
# The test CA has no keyUsage extension, which Python 3.13 and later reject by default.
CTX.verify_flags &= ~getattr(ssl, 'VERIFY_X509_STRICT', 0)


def opener():
    return urllib.request.build_opener(urllib.request.HTTPCookieProcessor(JAR), urllib.request.HTTPSHandler(context=CTX))


def why(body):
    text = re.sub(r'<[^>]+>', ' ', body)
    text = re.sub(r'\s+', ' ', text)
    m = re.search(r'(Reason given for failure:.{0,160}|CSRF verification failed.{0,160}|Forbidden.{0,160})', text)
    return m.group(1) if m else text[:200]


def fetch(op, url, data=None):
    req = urllib.request.Request(url, data=data)
    req.add_header('Referer', BASE + '/auth/login/')
    try:
        r = op.open(req, timeout=60)
        return r.status, r.geturl(), r.read().decode('utf-8', 'replace')
    except urllib.error.HTTPError as e:
        return e.code, e.geturl(), e.read().decode('utf-8', 'replace')


def login_page():
    s, url, body = fetch(opener(), BASE + '/')
    if s != 200 or '/auth/login' not in url:
        die('expected the root to lead to the login page; got HTTP %s at %s' % (s, url))
    if 'csrfmiddlewaretoken' not in body:
        die('login page has no CSRF field')
    print('login page ok (%s)' % url)


def login():
    op = opener()
    s, url, body = fetch(op, BASE + '/auth/login/')
    if s != 200:
        die('login page: HTTP %s' % s)
    fields = dict(re.findall(r'<input[^>]*type="hidden"[^>]*name="([^"]+)"[^>]*value="([^"]*)"', body))
    fields.update(dict((n, v) for v, n in re.findall(r'<input[^>]*value="([^"]*)"[^>]*type="hidden"[^>]*name="([^"]+)"', body)))
    if 'csrfmiddlewaretoken' not in fields:
        die('login page has no CSRF field')
    fields['username'] = USER
    fields['password'] = PASSWORD
    # With single sign-on on, the form also has a choice of method; this is the password login.
    fields['auth_type'] = 'credentials'
    s, url, body = fetch(op, BASE + '/auth/login/', urllib.parse.urlencode(fields).encode())
    if s != 200:
        flags = ', '.join('%s%s' % (c.name, ' [Secure]' if c.secure else '') for c in sorted(JAR, key=lambda c: c.name)) or 'none'
        tail = ''
        for name, pat, n in (('access', None, 6), ('error', r'Traceback|Error|Exception|Forbidden|Unauthorized|denied', 6)):
            try:
                with open('@@LOGDIR@@/horizon-%s.log' % name) as f:
                    lines = [l.strip() for l in f.read().splitlines() if l.strip()]
                if pat:
                    lines = [l for l in lines if re.search(pat, l) and 'UserWarning' not in l]
                tail += ' | %s log: %s' % (name, ' // '.join(l[-220:] for l in lines[-n:]))
            except Exception:
                pass
        die('login post: HTTP %s at %s - %s (cookies held: %s)%s' % (s, url, why(body), flags, tail))
    if 'auth/logout' not in body:
        m = re.search(r'alert[^>]*>\s*([^<]{3,200})', body)
        die('login did not reach a signed-in page (at %s)%s' % (url, ': ' + m.group(1).strip() if m else ''))
    print('login ok as %s (landed on %s)' % (USER, url))


def static():
    op = opener()
    s, url, body = fetch(op, BASE + '/auth/login/')
    m = re.search(r'(/static/[^"\']+\.(?:css|js))', body)
    if not m:
        die('no static file referenced by the login page')
    s, _, _ = fetch(op, BASE + m.group(1))
    if s != 200:
        die('static file %s: HTTP %s' % (m.group(1), s))
    print('static ok (%s)' % m.group(1))


if __name__ == '__main__':
    cmd = sys.argv[1] if len(sys.argv) > 1 else ''
    if cmd == 'login-page':
        login_page()
    elif cmd == 'login':
        login()
    elif cmd == 'static':
        static()
    else:
        die('usage: orphera-horizon-check login-page | login | static')
"""

  private def helper(ip: String): String =
    checkHelperPython
      .replace("@@BASE@@", s"https://$ip:$port")
      .replace("@@CA@@", caCert)
      .replace("@@LOGDIR@@", logDir)
      .replace("@@ADMINPW@@", adminPassword.reveal)
  private val helperPath = "/usr/local/sbin/orphera-horizon-check"
  private val signedIn = s"$helperPath login >/dev/null 2>&1"

  def describe(target: Node): List[ApplyResource] =
    val ip = members.toMap.apply(target.name)
    val tools = hostPackages.map(p => pkg(p, updateCache = true))
    val podman = tools(0)
    val unitService = service(horizonWeb.unitName)

    val mirrorDir = directory("/etc/containers/registries.conf.d").after(podman)
    val mirror = file(
      "/etc/containers/registries.conf.d/orphera-kolla-cache.conf",
      registryMirror,
      mode = "0644"
    ).after(mirrorDir)
    val pulled = pullImages(
      "pull the Horizon image",
      List(webImage),
      hint = "the Image(...) in horizonWeb in prod_horizon_cluster.scala",
      timeout = 1800
    ).after(podman, mirror)
    val memcachedClient = command(
      "the Horizon image has the memcached client (pymemcache) for the sessions",
      s"""echo "pymemcache is not in $webImage: Horizon's cache sessions need it (change CACHES in prod_horizon_cluster.scala)" >&2; exit 1""",
      unless = pymemcacheThere,
      timeout = 120
    ).after(pulled)

    val logDirectory = directory(logDir)
    val web = directory(webDir, mode = "0755")

    val settings = secretFile(
      s"$webDir/local_settings.py",
      Secret(localSettings), // it holds the session key
      mode = "0640",
      owner = "root",
      group = "root"
    ).after(web).notifies(unitService)
    val ca =
      file(caCert, caCrt.reveal, mode = "0644", owner = "root", group = "root")
        .after(web)
        .notifies(unitService)
    val chain = file(
      s"$webDir/server-chain.crt",
      serverCrt.reveal + caCrt.reveal,
      mode = "0644",
      owner = "root",
      group = "root"
    ).after(web).notifies(unitService)
    val key = secretFile(
      s"$webDir/server.key",
      serverKey,
      mode = "0600",
      owner = "root",
      group = "root"
    ).after(web).notifies(unitService)
    val vhost = command(
      "write the Apache vhost and the Kolla config.json",
      kollaScript(webDir, ip),
      unless = kollaCurrent(ip),
      timeout = 180
    ).after(pulled, web, logDirectory).notifies(unitService)
    val unitFile = file(
      horizonWeb.unitPath,
      horizonWeb.render,
      mode = "0644",
      owner = "root",
      group = "root"
    ).notifies(unitService)

    val helperFile = secretFile(
      helperPath,
      Secret(helper(ip)), // it holds the admin password
      mode = "0700",
      owner = "root",
      group = "root"
    )

    val running =
      unitService.after(
        settings,
        ca,
        chain,
        key,
        vhost,
        unitFile,
        memcachedClient
      )
    // The login page answers 200 (the root redirects to it).
    val answering = waitForHttp(
      "horizon answers on its port",
      s"https://$ip:$port/auth/login/",
      ca = caCert,
      timeout = 120,
      hint = s"see 'journalctl -xeu ${horizonWeb.unitName}' and $logDir"
    ).after(running)
    val login = command(
      "sign in as admin like a browser would",
      s"$helperPath login",
      unless = signedIn,
      timeout = 120
    ).after(answering, helperFile)

    tools ++ List(
      mirrorDir,
      mirror,
      pulled,
      memcachedClient,
      logDirectory,
      web,
      settings,
      ca,
      chain,
      key,
      vhost,
      unitFile,
      helperFile,
      running,
      answering,
      login
    )
