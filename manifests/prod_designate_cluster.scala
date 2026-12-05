// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.kolla.*

// OpenStack Designate (DNS as a service) with a BIND9 name server on each node, on the three
// nodes of the prod cloud (prod0, prod1, prod2), Kolla images under podman, as a declarative
// description (OrpheraApply). It is designate_single_node.scala made into three identical nodes;
// read that file and prod_nova_cluster.scala for the long explanations.
//
//   utils/prod-designate-secrets.sh                       # prod/designate/{db,service,rndc-key}
//   orphera apply manifests/prod_designate_database.scala
//   orphera apply manifests/prod_mariadb_haproxy_keepalived.scala    # the VIP's port 9001
//   orphera apply manifests/prod_designate_cluster.scala --check
//   orphera apply manifests/prod_designate_cluster.scala
//   orphera apply manifests/prod_neutron_cluster.scala    # Neutron's DNS integration (see there)
//
// Prerequisites, not checked here: the prod Galera cluster and VIP, RabbitMQ, etcd, memcached and
// the prod Keystone.
//
// What it builds, on each node:
//   - designate-api (Apache + mod_wsgi when the image has designate-api-wsgi) on the node's own
//     address, port 9001, so that haproxy holds the VIP's port 9001; the catalog entry is
//     http://prod.ljalbinson.com:9001
//   - designate-central, designate-producer, designate-worker and designate-mdns (the "hidden
//     master" BIND9 transfers zones from, port 5354 on the node's address)
//   - designate-backend-bind9, port 53 on the node's address and rndc on the node's address,
//     port 953 (from the three nodes only)
// One pool, `default`, with three BIND9 targets, one per node, is loaded with
// `designate-manage pool update`. A zone is ACTIVE once two of the three servers have it
// (threshold_percentage), so one node down does not stop zone changes.
//
// The zone and the outside world (the assumption to check): the prod zone is `prod.ljalbinson.com.`
// and the three BIND9 servers are its primaries. Servers outside the cloud (the existing
// 192.168.1.70 and .71) are meant to be SECONDARIES for it: BIND9 allows zone transfers to them
// and sends them NOTIFY (transferTo below, or DESIGNATE_TRANSFER_TO, semicolon-separated). They
// must be configured by hand as secondaries with the three node addresses as masters. The apex
// A record `prod.ljalbinson.com. -> 10.10.1.10` is made here, so the name the catalog uses keeps
// resolving. Delegating the zone to the three servers instead needs no change here, but a name
// server outside must then still answer for the VIP name while the cloud is down.
//
// What differs from the single node:
//   - The database steps (designate-manage database sync, the pool update), the registration in
//     Keystone and the zone with its apex record run on prod0 only (one writer; the nodes are
//     applied at the same moment). The other nodes wait until the `designate` service user can get
//     a token, which is after prod0 has finished the database steps, and their worker and mdns
//     wait for the pool to be in the database. If pools.yaml changes later, prod0 loads the pool
//     again and restarts its own worker and mdns; restart the other two with
//     `orphera run systemctl restart orphera-designate-worker orphera-designate-mdns --nodes prod1,prod2`.
//   - Messages go through the three RabbitMQ nodes (quorum queues), the prod broker's `/` vhost.
//   - The producers coordinate through etcd on the VIP (tooz), so periodic tasks are shared.
//   - The rndc key is one secret (prod/designate/rndc-key) on all nodes, not made on the node.
object prod_designate_cluster extends OrpheraApply:
  /** The prod cloud's names, addresses and ports: config/prod-site.env, which
    * utils/prod-*.sh read too.
    */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def vip: String = site.str("PROD_VIP")
    def vipName: String = site.str("PROD_VIP_NAME")
    def domain: String = site.str("PROD_DOMAIN")
    def zoneEmail: String = site.str("PROD_ZONE_EMAIL")
    def kollaRegistry: String = site.str("PROD_KOLLA_REGISTRY")
    def kollaCache: String = site.str("PROD_KOLLA_CACHE")
    def rabbitUser: String = site.str("PROD_RABBIT_USER")
    def zoneSecondaries: List[String] = site.words("PROD_ZONE_SECONDARIES")
    def mysqlPort: Int = port("PROD_PORT_MYSQL")
    def keystonePort: Int = port("PROD_PORT_KEYSTONE")
    def designatePort: Int = port("PROD_PORT_DESIGNATE")
    def etcdClientPort: Int = port("PROD_PORT_ETCD_CLIENT")
    def memcachedPort: Int = port("PROD_PORT_MEMCACHED")
    def rabbitPort: Int = port("PROD_PORT_RABBIT")
    def dnsPort: Int = port("PROD_PORT_DNS")
    def mdnsPort: Int = port("PROD_PORT_MDNS")
    def rndcPort: Int = port("PROD_PORT_RNDC")
    private def port(key: String): Int = site.int(key, 1, 65535)

    /** The cloud's DNS zone, with the final dot. */
    def zone: String = s"$vipName."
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
  private val apiPort = ProdSite.designatePort
  private val mdnsPort = ProdSite.mdnsPort
  private val dnsPort = ProdSite.dnsPort
  private val rndcPort = ProdSite.rndcPort

  private val vip = ProdSite.vip
  private val vipName = ProdSite.vipName
  private val domain = ProdSite.domain
  private val ksUrl = ProdSite.keystoneUrl

  // The zone the cloud's names live in, its owner address, and the name made at its apex.
  private val zoneName = ProdSite.zone
  private val zoneEmail = ProdSite.zoneEmail

  // Servers outside the cloud that are secondaries for the zone.
  private val transferTo: List[String] = ProdSite.zoneSecondaries

  // Keep in step with the other prod manifests.
  private val registry = ProdSite.kollaRegistry
  private val cacheHostPort = ProdSite.kollaCache

  private val adminPassword = Secrets.secret("prod/keystone/admin")
  private val dbName = "designate"
  private val dbUser = "designate"
  private val dbPassword = Secrets.secret("prod/designate/db")
  private val designatePassword = Secrets.secret("prod/designate/service")
  // The user of prod_rabbitmq_cluster.scala.
  private val rabbitPassword = Secrets.secret("prod/rabbit/openstack")

  private val confRoot = "/etc/kolla"
  private val logDir = "/var/log/kolla/designate"
  private val stateDir = "/var/lib/orphera/designate"
  private val centralDir = s"$confRoot/designate-central"
  private val bindDir = s"$confRoot/designate-backend-bind9"
  private val caCert = s"$confRoot/designate-api/ca.crt"

  // The prod CA (utils/prod-keystone-secrets.sh): one line with a literal \n per newline.
  private val caPem: Secret =
    val text = Secrets.get("prod/keystone/ca-crt").replace("\\n", "\n")
    require(
      text.startsWith("-----BEGIN CERTIFICATE-----"),
      "secret prod/keystone/ca-crt is not the CA: run utils/prod-keystone-secrets.sh first"
    )
    Secret(text)

  // The key BIND9 and rndc share (utils/prod-designate-secrets.sh): a base64 string.
  private val rndcKeyFile: Secret =
    val secret = Secrets.get("prod/designate/rndc-key").trim
    require(
      secret.matches("[A-Za-z0-9+/=]{20,}"),
      "secret prod/designate/rndc-key is not a base64 key: run utils/prod-designate-secrets.sh first"
    )
    Secret(
      s"""key "designate" {
         |    algorithm hmac-sha256;
         |    secret "$secret";
         |};
         |""".stripMargin
    )

  private def designateContainer(service: String): Container =
    Container(
      name = ContainerName(service),
      image = Image(service, Release.R2025_1, Base.UbuntuNoble, registry),
      mounts = List(
        Mount(s"$confRoot/$service", "/var/lib/kolla/config_files"),
        Mount(logDir, "/var/log/kolla/designate", Access.ReadWrite),
        Mount(stateDir, "/var/lib/designate", Access.ReadWrite)
      ),
      env = List("KOLLA_CONFIG_STRATEGY" -> "COPY_ALWAYS"),
      description =
        Some(s"Designate ($service) for the prod cloud managed by Orphera"),
      // The image's own user cannot open Apache's log files; the API container starts as root.
      user = if service == "designate-api" then Some("root") else None,
      after = List("orphera-rabbitmq.service", "orphera-etcd.service")
    )
  private val designateNames = List(
    "designate-central",
    "designate-mdns",
    "designate-api",
    "designate-producer",
    "designate-worker"
  )
  private val designateServices: List[Container] =
    designateNames.map(designateContainer)

  // BIND9 keeps the zones Designate adds with rndc (allow-new-zones) in /var/lib/named.
  private val bind9 = Container(
    name = ContainerName("designate-backend-bind9"),
    image = Image(
      "designate-backend-bind9",
      Release.R2025_1,
      Base.UbuntuNoble,
      registry
    ),
    mounts = List(
      Mount(bindDir, "/var/lib/kolla/config_files"),
      Mount(s"$stateDir/bind", "/var/lib/named", Access.ReadWrite)
    ),
    env = List("KOLLA_CONFIG_STRATEGY" -> "COPY_ALWAYS"),
    description =
      Some("BIND9 (Designate backend) for the prod cloud managed by Orphera")
  )

  private val allContainers: List[Container] = bind9 :: designateServices
  private def imageRef(service: String): String =
    Image(service, Release.R2025_1, Base.UbuntuNoble, registry).ref
  private val apiImage = imageRef("designate-api")
  private val centralImage = imageRef("designate-central")
  private val workerImage = imageRef("designate-worker")
  private val bindImage = bind9.image.ref
  private val images = allContainers.map(_.image.ref)

  private val hostPackages =
    List("podman", "curl", "ca-certificates", "python3", "bind9-dnsutils")

  private val memcachedServers =
    members.map((_, ip) => s"$ip:${ProdSite.memcachedPort}").mkString(",")
  private val transportUrl =
    "rabbit://" + members
      .map((_, ip) =>
        s"${ProdSite.rabbitUser}:${rabbitPassword.reveal}@$ip:${ProdSite.rabbitPort}"
      )
      .mkString(",") + "/"

  // designate.conf, plain text (there is no catalogue of Designate's options). The same file goes
  // to all five services of a node; it differs between nodes in the addresses they listen on.
  private def designateConf(ip: String): String =
    s"""# Managed by Orphera (prod_designate_cluster.scala)
       |[DEFAULT]
       |transport_url = $transportUrl
       |log_dir = /var/log/kolla/designate
       |use_stderr = true
       |state_path = /var/lib/designate
       |
       |[oslo_messaging_rabbit]
       |rabbit_quorum_queue = true
       |
       |[coordination]
       |backend_url = etcd3+http://$vip:${ProdSite.etcdClientPort}
       |
       |[service:api]
       |listen = $ip:$apiPort
       |auth_strategy = keystone
       |api_base_uri = http://$vipName:$apiPort/
       |
       |[service:mdns]
       |listen = $ip:$mdnsPort
       |
       |[service:worker]
       |enabled = true
       |threshold_percentage = 67
       |
       |[storage:sqlalchemy]
       |connection = mysql+pymysql://$dbUser:${dbPassword.reveal}@$vip:${ProdSite.mysqlPort}/$dbName
       |
       |[keystone_authtoken]
       |www_authenticate_uri = $ksUrl
       |auth_url = $ksUrl
       |auth_type = password
       |project_domain_name = Default
       |user_domain_name = Default
       |project_name = service
       |username = designate
       |password = ${designatePassword.reveal}
       |cafile = /etc/designate/ssl/ca.crt
       |memcached_servers = $memcachedServers
       |""".stripMargin

  // The default pool: one BIND9 target per node. Each node's mdns is a master for every BIND9; the
  // workers add and remove zones through rndc on each node's address.
  private val poolsYaml: String =
    val nsRecords = members.zipWithIndex
      .map { case ((n, _), i) =>
        s"    - hostname: $n.$domain.\n      priority: ${i + 1}"
      }
      .mkString("\n")
    val nameservers = members
      .map((_, ip) => s"    - host: $ip\n      port: $dnsPort")
      .mkString("\n")
    val masters = members
      .map((_, ip) => s"        - host: $ip\n          port: $mdnsPort")
      .mkString("\n")
    val targets = members
      .map { (n, ip) =>
        s"""    - type: bind9
           |      description: BIND9 on $n
           |      masters:
           |$masters
           |      options:
           |        host: $ip
           |        port: $dnsPort
           |        rndc_host: $ip
           |        rndc_port: $rndcPort
           |        rndc_key_file: /etc/designate/rndc.key""".stripMargin
      }
      .mkString("\n")
    s"""# Managed by Orphera (prod_designate_cluster.scala)
       |- name: default
       |  description: Default pool, one BIND9 server on each prod control node
       |  attributes: {}
       |  ns_records:
       |$nsRecords
       |  nameservers:
       |$nameservers
       |  targets:
       |$targets
       |""".stripMargin

  // BIND9 answers on the node's address only (systemd-resolved holds 127.0.0.53:53), takes no
  // recursion, learns zones from rndc, fetches them from the mdns of any node, and lets the
  // outside servers transfer them.
  private def namedConf(ip: String): String =
    val nodeIps = members.map(_._2).map(a => s"$a;").mkString(" ")
    val outside = transferTo.map(a => s"$a;").mkString(" ")
    s"""// Managed by Orphera (prod_designate_cluster.scala)
       |include "/etc/bind/rndc.key";
       |
       |controls {
       |    inet $ip port $rndcPort allow { $nodeIps } keys { "designate"; };
       |};
       |
       |options {
       |    directory "/var/lib/named";
       |    pid-file "/var/lib/named/named.pid";
       |    listen-on port $dnsPort { $ip; };
       |    listen-on-v6 { none; };
       |    allow-new-zones yes;
       |    allow-notify { $nodeIps };
       |    allow-query { any; };
       |    allow-transfer { $outside };
       |    notify yes;
       |    also-notify { $outside };
       |    recursion no;
       |    dnssec-validation no;
       |    version "none";
       |    auth-nxdomain no;
       |};
       |""".stripMargin

  private val registryMirror =
    s"""[[registry]]
       |prefix = "quay.io"
       |location = "quay.io"
       |
       |[[registry.mirror]]
       |location = "$cacheHostPort"
       |insecure = true
       |""".stripMargin

  // The files every Designate service's config.json copies in, and the ownership it sets.
  private val commonFiles =
    """{"source": "/var/lib/kolla/config_files/designate.conf", "dest": "/etc/designate/designate.conf", "owner": "designate", "perm": "0600"}, {"source": "/var/lib/kolla/config_files/ca.crt", "dest": "/etc/designate/ssl/ca.crt", "owner": "designate", "perm": "0644"}"""
  private val permissions =
    """"permissions": [{"path": "/var/log/kolla/designate", "owner": "designate:kolla", "recurse": true}, {"path": "/var/lib/designate", "owner": "designate:designate", "recurse": true}]"""
  private def plainConfigJson(name: String): String =
    s"""{"command": "$name --config-file /etc/designate/designate.conf", "config_files": [$commonFiles], $permissions}
       |""".stripMargin
  private val workerConfigJson =
    s"""{"command": "designate-worker --config-file /etc/designate/designate.conf", "config_files": [$commonFiles, {"source": "/var/lib/kolla/config_files/rndc.key", "dest": "/etc/designate/rndc.key", "owner": "designate", "perm": "0600"}], $permissions}
       |""".stripMargin

  // The API runs behind Apache + mod_wsgi when the image has the WSGI script, else as the
  // standalone designate-api (which listens where designate.conf says). The vhost (WSGI case
  // only) and config.json are generated into `out` (the real directory, or a temporary one for the
  // guard to compare with).
  private def kollaApiScript(out: String, ip: String): String =
    s"""set -e
       |WSGI=$$(podman run --rm --entrypoint sh $apiImage -c 'command -v designate-api-wsgi' || true)
       |if [ -n "$$WSGI" ]; then
       |  if podman run --rm --entrypoint sh $apiImage -c 'test -d /etc/apache2/conf-enabled'; then
       |    APACHE_CONF=/etc/apache2/conf-enabled/designate-api.conf
       |    APACHE_CMD="apache2 -DFOREGROUND"
       |    # apache2ctl loads /etc/apache2/envvars (APACHE_RUN_DIR and the rest); plain apache2 does not
       |    if podman run --rm --entrypoint sh $apiImage -c 'command -v apache2ctl' >/dev/null 2>&1; then APACHE_CMD="apache2ctl -DFOREGROUND"; fi
       |  else
       |    APACHE_CONF=/etc/httpd/conf.d/designate-api.conf
       |    APACHE_CMD="/usr/sbin/httpd -DFOREGROUND"
       |  fi
       |  echo "api: wsgi script $$WSGI; apache config $$APACHE_CONF"
       |cat > $out/designate-api.conf <<WSGICONF
       |Listen $ip:$apiPort
       |ServerSignature Off
       |ServerTokens Prod
       |TraceEnable off
       |
       |<VirtualHost $ip:$apiPort>
       |    ErrorLog "$logDir/designate-apache-error.log"
       |    CustomLog "$logDir/designate-apache-access.log" combined
       |    WSGIApplicationGroup %{GLOBAL}
       |    WSGIDaemonProcess designate-api group=designate processes=2 threads=1 user=designate
       |    WSGIProcessGroup designate-api
       |    WSGIScriptAlias / "$$WSGI"
       |    WSGIPassAuthorization On
       |
       |    <Directory "$$(dirname "$$WSGI")">
       |        Require all granted
       |    </Directory>
       |</VirtualHost>
       |WSGICONF
       |cat > $out/config.json <<JSON
       |{"command": "$$APACHE_CMD", "config_files": [$commonFiles, {"source": "/var/lib/kolla/config_files/designate-api.conf", "dest": "$$APACHE_CONF", "owner": "designate", "perm": "0600"}], $permissions}
       |JSON
       |else
       |  echo "api: no designate-api-wsgi in $apiImage; running the standalone designate-api"
       |cat > $out/config.json <<JSON
       |{"command": "designate-api --config-file /etc/designate/designate.conf", "config_files": [$commonFiles], $permissions}
       |JSON
       |fi
       |echo "kolla config written under $out"""".stripMargin

  // BIND9's config.json: the path of `named` and the name of its user (`bind` or `named`) are read
  // from the image.
  private def kollaBindScript(out: String): String =
    s"""set -e
       |NAMED=$$(podman run --rm --entrypoint sh $bindImage -c 'command -v named' || true)
       |if [ -z "$$NAMED" ]; then echo "named not found in $bindImage" >&2; exit 1; fi
       |BINDUSER=$$(podman run --rm --entrypoint sh $bindImage -c 'id -u bind >/dev/null 2>&1 && echo bind || echo named')
       |cat > $out/config.json <<JSON
       |{"command": "$$NAMED -f -u $$BINDUSER -c /etc/bind/named.conf", "config_files": [{"source": "/var/lib/kolla/config_files/named.conf", "dest": "/etc/bind/named.conf", "owner": "$$BINDUSER", "perm": "0640"}, {"source": "/var/lib/kolla/config_files/rndc.key", "dest": "/etc/bind/rndc.key", "owner": "$$BINDUSER", "perm": "0640"}], "permissions": [{"path": "/var/lib/named", "owner": "$$BINDUSER:$$BINDUSER", "recurse": true}]}
       |JSON
       |echo "kolla config written under $out (bind user $$BINDUSER)"""".stripMargin

  // Current when every file the script generates is installed with the same content.
  private def kollaCurrent(generate: String, dir: String): String =
    s"""T=$$(mktemp -d)
       |$generate >/dev/null
       |R=0
       |for f in $$T/*; do cmp -s $$f $dir/$$(basename $$f) || R=1; done
       |rm -rf $$T
       |exit $$R""".stripMargin

  // The worker cannot manage BIND9 without rndc in its image.
  private val workerHasRndc =
    s"""podman run --rm --entrypoint sh $workerImage -c 'command -v rndc' >/dev/null 2>&1"""
  private val workerRndcMissing =
    s"""echo "rndc is not in $workerImage; the worker cannot manage BIND9 without it" >&2
       |exit 1""".stripMargin

  // The producers coordinate through tooz's etcd3+http driver, which needs a Python module in the
  // image; without it the producer would not start.
  private val coordinationProbe =
    s"""podman run --rm -i --network host --entrypoint sh $centralImage -c 'exec $$(head -1 "$$(command -v designate-manage)" | sed "s/^#!//") -' >/dev/null 2>&1 <<'PYEOF'
       |from tooz import coordination
       |coordination.get_coordinator('etcd3+http://$vip:${ProdSite.etcdClientPort}', b'orphera-check')
       |PYEOF""".stripMargin
  private val coordinationMissing =
    s"""echo "the tooz etcd3+http driver cannot be loaded in $centralImage; the producers cannot coordinate (remove [coordination] from designate.conf, or use another backend)" >&2
       |exit 1""".stripMargin

  // designate-manage runs in a one-off container with designate.conf and pools.yaml bind-mounted
  // (entrypoint overridden, so kolla_set_configs does not run).
  private def manage(args: String): String =
    s"podman run --rm --network host --user root --entrypoint designate-manage -v $centralDir/designate.conf:/etc/designate/designate.conf:ro,z -v $centralDir/pools.yaml:/etc/designate/pools.yaml:ro,z -v $logDir:/var/log/kolla/designate:z $centralImage $args"

  // Runs a Python snippet in the central image, with its own interpreter (the one named on the
  // first line of designate-manage), which has pymysql. `body` is indented lines inside a `try`;
  // the connection is `c`. Exit 0 when the snippet ends normally, 1 on any error.
  private def dbProbe(body: String): String =
    s"""podman run --rm -i --network host --entrypoint sh $centralImage -c 'exec $$(head -1 "$$(command -v designate-manage)" | sed "s/^#!//") -' >/dev/null 2>&1 <<'PYEOF'
       |import sys, pymysql
       |try:
       |    c = pymysql.connect(host='$vip', user='$dbUser', password='${dbPassword.reveal}', database='$dbName')
       |$body
       |except Exception:
       |    sys.exit(1)
       |PYEOF""".stripMargin

  private val initIp = members.toMap.apply(initNode)
  private val dbSyncScript =
    s"""set -e
       |${manage("database sync")}
       |echo "designate database synced"""".stripMargin
  private val dbStamp =
    Resource.sha256(dbSyncScript + designateConf(initIp))
  private val dbInState =
    dbProbe("    c.cursor().execute('SELECT COUNT(*) FROM pools')")
  private val dbCurrent =
    s"""[ "$$(cat $stateDir/db.stamp 2>/dev/null)" = "$dbStamp" ] &&
       |$dbInState""".stripMargin
  private val dbSyncWithStamp =
    s"""$dbSyncScript
       |echo $dbStamp > $stateDir/db.stamp""".stripMargin

  // `pool update` calls designate-central over RabbitMQ, so central must be up.
  private val poolRun =
    s"""set -e
       |ok=""
       |for i in $$(seq 1 24); do
       |  if ${manage("pool update --file /etc/designate/pools.yaml")}; then ok=1; break; fi
       |  echo "pool update not accepted yet (attempt $$i of 24); central may still be starting"
       |  sleep 5
       |done
       |if [ -z "$$ok" ]; then echo "designate-manage pool update failed; see the output above and: journalctl -u orphera-designate-central" >&2; exit 1; fi
       |echo "pool loaded"""".stripMargin
  private val poolStamp = Resource.sha256(poolRun + poolsYaml)
  private val poolInDatabase =
    dbProbe(
      "    cur = c.cursor()\n    cur.execute(\"SELECT 1 FROM pools WHERE name = 'default'\")\n    sys.exit(0 if cur.fetchone() else 1)"
    )
  private val poolCurrent =
    s"""[ "$$(cat $stateDir/pool.stamp 2>/dev/null)" = "$poolStamp" ] &&
       |$poolInDatabase""".stripMargin
  private val poolWithStamp =
    s"""$poolRun
       |echo $poolStamp > $stateDir/pool.stamp""".stripMargin
  // The other nodes: wait until prod0 has loaded the pool.
  private val waitPool =
    s"""probe() {
       |$poolInDatabase
       |}
       |for i in $$(seq 1 120); do probe && exit 0; sleep 5; done
       |echo "the default pool never appeared in the designate database: $initNode has not loaded it" >&2
       |exit 1""".stripMargin

  // The other nodes' gate: the designate service user can get a token. The user is made by the
  // registration, which prod0 does after the database steps.
  private val tokenOk =
    s"""curl -sf --cacert $caCert -o /dev/null -H 'Content-Type: application/json' -d '{"auth":{"identity":{"methods":["password"],"password":{"user":{"name":"designate","domain":{"name":"Default"},"password":"${designatePassword.reveal}"}}},"scope":{"project":{"name":"service","domain":{"name":"Default"}}}}}' $ksUrl/v3/auth/tokens"""
  private val waitForWriter =
    s"""for i in $$(seq 1 120); do $tokenOk && exit 0; sleep 5; done
       |echo "the designate service user never appeared in Keystone: $initNode has not finished the database steps and registration" >&2
       |exit 1""".stripMargin

  // Standard-library Python. Plain string filled in with replace().
  // Subcommands:
  //   catalog | zone-list | zone-create <name> <email> | zone-wait <id> |
  //   record-create <zone-id> <name> <ipv4> | record-wait <zone-id> <id> | zone-delete <id> |
  //   zone-ensure <zone> <email> | a-ensure <zone> <name> <ipv4> | a-check <zone> <name> <ipv4> |
  //   zone-cycle
  // zone-cycle is the whole path: a zone and an A record made through the API, every BIND9 asked
  // for them on port 53, then the zone deleted.
  private val apiHelperPython =
    """#!/usr/bin/python3
import json, ssl, subprocess, sys, time, urllib.request, urllib.error

KS = 'https://@@KS@@:5000/v3'
DNS = '@@DNS@@'
NS_IPS = '@@NSIPS@@'.split(',')
ADMIN_PW = '@@ADMINPW@@'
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


def admin_token():
    return get_token('admin', ADMIN_PW, 'admin')[0]


def catalog():
    _, p = get_token('admin', ADMIN_PW, 'admin')
    print('catalog types: ' + ' '.join(sorted(c['type'] for c in p['token']['catalog'])))


def zone_list():
    token = admin_token()
    s, p, _ = call('GET', DNS + '/v2/zones', None, token)
    if s != 200:
        die('zone list failed: HTTP %s %s' % (s, p))
    for z in p.get('zones', []):
        print('zone %s name=%s status=%s' % (z.get('id'), z.get('name'), z.get('status')))
    print('zones: %d' % len(p.get('zones', [])))


def wait_status(token, url, want, what, seconds=300):
    # want None means: wait until the object is gone (404)
    end = time.time() + seconds
    last = None
    while time.time() < end:
        s, p, _ = call('GET', url, None, token)
        if want is None:
            if s == 404:
                return
        elif s == 200:
            last = p.get('status')
            if last == want:
                return
            if last == 'ERROR':
                die('%s went to ERROR: %s' % (what, p))
        time.sleep(2)
    die('%s did not reach %s within %d s (last status %s)' % (what, want or 'deleted', seconds, last))


def make_zone(token, name, email):
    s, p, _ = call('POST', DNS + '/v2/zones', {'name': name, 'email': email, 'ttl': 3600}, token)
    if s not in (201, 202):
        die('zone create failed: HTTP %s %s' % (s, p))
    return p['id']


def make_record(token, zone_id, name, ip):
    s, p, _ = call('POST', DNS + '/v2/zones/%s/recordsets' % zone_id, {'name': name, 'type': 'A', 'ttl': 60, 'records': [ip]}, token)
    if s not in (201, 202):
        die('record create failed: HTTP %s %s' % (s, p))
    return p['id']


def find_zone(token, name):
    s, p, _ = call('GET', DNS + '/v2/zones?name=' + name, None, token)
    if s != 200:
        die('zone lookup failed: HTTP %s %s' % (s, p))
    zones = p.get('zones', [])
    return zones[0] if zones else None


def find_record(token, zone_id, name):
    s, p, _ = call('GET', DNS + '/v2/zones/%s/recordsets?type=A&name=%s' % (zone_id, name), None, token)
    if s != 200:
        die('record lookup failed: HTTP %s %s' % (s, p))
    recs = p.get('recordsets', [])
    return recs[0] if recs else None


def zone_create(name, email):
    print(make_zone(admin_token(), name, email))


def zone_wait(zone_id):
    wait_status(admin_token(), DNS + '/v2/zones/' + zone_id, 'ACTIVE', 'zone ' + zone_id)
    print('zone %s ACTIVE' % zone_id)


def record_create(zone_id, name, ip):
    print(make_record(admin_token(), zone_id, name, ip))


def record_wait(zone_id, record_id):
    wait_status(admin_token(), DNS + '/v2/zones/%s/recordsets/%s' % (zone_id, record_id), 'ACTIVE', 'record ' + record_id)
    print('record %s ACTIVE' % record_id)


def zone_delete(zone_id):
    token = admin_token()
    s, p, _ = call('DELETE', DNS + '/v2/zones/' + zone_id, None, token)
    if s not in (200, 202, 204):
        die('zone delete failed: HTTP %s %s' % (s, p))
    wait_status(token, DNS + '/v2/zones/' + zone_id, None, 'zone ' + zone_id)
    print('deleted ' + zone_id)


def zone_ensure(name, email):
    token = admin_token()
    z = find_zone(token, name)
    zid = z['id'] if z else make_zone(token, name, email)
    wait_status(token, DNS + '/v2/zones/' + zid, 'ACTIVE', 'zone ' + name)
    print('zone %s %s ACTIVE' % (name, zid))


def a_ensure(zone, name, ip):
    token = admin_token()
    z = find_zone(token, zone)
    if not z:
        die('zone %s does not exist' % zone)
    r = find_record(token, z['id'], name)
    if r is None:
        rid = make_record(token, z['id'], name, ip)
    else:
        rid = r['id']
        if r.get('records') != [ip]:
            s, p, _ = call('PUT', DNS + '/v2/zones/%s/recordsets/%s' % (z['id'], rid), {'records': [ip], 'ttl': 60}, token)
            if s not in (200, 202):
                die('record update failed: HTTP %s %s' % (s, p))
    wait_status(token, DNS + '/v2/zones/%s/recordsets/%s' % (z['id'], rid), 'ACTIVE', 'record ' + name)
    print('%s A %s ACTIVE' % (name, ip))


def a_check(zone, name, ip):
    token = admin_token()
    z = find_zone(token, zone)
    if not z or z.get('status') != 'ACTIVE':
        sys.exit(1)
    r = find_record(token, z['id'], name)
    if r is None or r.get('records') != [ip] or r.get('status') != 'ACTIVE':
        sys.exit(1)


def dig(server, name, rtype):
    r = subprocess.run(['dig', '+short', '+time=3', '+tries=2', '@' + server, name, rtype], capture_output=True, text=True)
    return r.stdout.strip()


def zone_cycle():
    token = admin_token()
    zname = 'orphera-test-%d.example.org.' % int(time.time())
    zone_id = make_zone(token, zname, 'hostmaster@example.org')
    try:
        wait_status(token, DNS + '/v2/zones/' + zone_id, 'ACTIVE', 'zone ' + zone_id)
        rname = 'www.' + zname
        record_id = make_record(token, zone_id, rname, '192.0.2.10')
        wait_status(token, DNS + '/v2/zones/%s/recordsets/%s' % (zone_id, record_id), 'ACTIVE', 'record ' + record_id)
        for ns in NS_IPS:
            end = time.time() + 90
            answer = ''
            while time.time() < end:
                answer = dig(ns, rname, 'A')
                if answer == '192.0.2.10':
                    break
                time.sleep(2)
            if answer != '192.0.2.10':
                die('BIND9 at %s does not serve %s (answer: %r)' % (ns, rname, answer))
            if not dig(ns, zname, 'SOA'):
                die('BIND9 at %s has no SOA for %s' % (ns, zname))
    finally:
        call('DELETE', DNS + '/v2/zones/' + zone_id, None, token)
    wait_status(token, DNS + '/v2/zones/' + zone_id, None, 'zone ' + zone_id)
    print('zone cycle ok: %s created, %s answered 192.0.2.10 from %s, zone deleted' % (zname, rname, ', '.join(NS_IPS)))


if __name__ == '__main__':
    cmd = sys.argv[1] if len(sys.argv) > 1 else ''
    args = sys.argv[2:]
    if cmd == 'catalog':
        catalog()
    elif cmd == 'zone-list':
        zone_list()
    elif cmd == 'zone-create' and len(args) == 2:
        zone_create(args[0], args[1])
    elif cmd == 'zone-wait' and len(args) == 1:
        zone_wait(args[0])
    elif cmd == 'record-create' and len(args) == 3:
        record_create(args[0], args[1], args[2])
    elif cmd == 'record-wait' and len(args) == 2:
        record_wait(args[0], args[1])
    elif cmd == 'zone-delete' and len(args) == 1:
        zone_delete(args[0])
    elif cmd == 'zone-ensure' and len(args) == 2:
        zone_ensure(args[0], args[1])
    elif cmd == 'a-ensure' and len(args) == 3:
        a_ensure(args[0], args[1], args[2])
    elif cmd == 'a-check' and len(args) == 3:
        a_check(args[0], args[1], args[2])
    elif cmd == 'zone-cycle':
        zone_cycle()
    else:
        die('usage: orphera-designate-api catalog | zone-list | zone-create <name> <email> | zone-wait <id> | record-create <zone-id> <name> <ipv4> | record-wait <zone-id> <id> | zone-delete <id> | zone-ensure <zone> <email> | a-ensure <zone> <name> <ipv4> | a-check <zone> <name> <ipv4> | zone-cycle')
"""

  private def helper(ip: String): String =
    apiHelperPython
      .replace("@@KS@@", vip)
      .replace("@@DNS@@", s"http://$ip:$apiPort")
      .replace("@@NSIPS@@", members.map(_._2).mkString(","))
      .replace("@@ADMINPW@@", adminPassword.reveal)
      .replace("@@CA@@", caCert)
  private val helperPath = "/usr/local/sbin/orphera-designate-api"

  private val acceptsToken = s"$helperPath zone-list >/dev/null 2>&1"
  private val waitAcceptsToken =
    s"""for i in $$(seq 1 24); do $helperPath zone-list && exit 0; sleep 5; done
       |$helperPath zone-list
       |exit 1""".stripMargin

  // The zone of the cloud and the name of the VIP at its apex.
  private val zoneCurrent =
    s"$helperPath a-check $zoneName $zoneName $vip >/dev/null 2>&1"
  private val zoneRun =
    s"""set -e
       |$helperPath zone-ensure $zoneName $zoneEmail
       |$helperPath a-ensure $zoneName $zoneName $vip""".stripMargin

  private final case class Svc(
      name: String,
      unit: ApplyResource,
      resources: List[ApplyResource],
      deps: List[ApplyResource],
      conf: ApplyResource,
      kollaCa: ApplyResource
  )

  def describe(target: Node): List[ApplyResource] =
    val ip = members.toMap.apply(target.name)
    val isInit = target.name == initNode
    val confText = designateConf(ip)
    val tools = hostPackages.map(p => pkg(p, updateCache = true))
    val podman = tools(0)

    val mirrorDir = directory("/etc/containers/registries.conf.d").after(podman)
    val mirror = file(
      "/etc/containers/registries.conf.d/orphera-kolla-cache.conf",
      registryMirror,
      mode = "0644"
    ).after(mirrorDir)
    val pulled = pullImages(
      "pull the Designate and BIND9 images",
      images,
      hint = "the Image(...) values in prod_designate_cluster.scala",
      timeout = 2400
    ).after(podman, mirror)

    val logDirectory = directory(logDir)
    val stateDirectory = directory(stateDir)
    val bindState = directory(s"$stateDir/bind").after(stateDirectory)

    // The units come first so that what they depend on can name them in `notifies`.
    val bindUnit = service(bind9.unitName)
    val unitOf: Map[String, ApplyResource] =
      designateNames
        .zip(designateServices)
        .map((n, c) => n -> service(c.unitName))
        .toMap

    // ---- BIND9: its config directory, named.conf, the shared rndc key and config.json ----
    val bindDirRes = directory(bindDir, mode = "0755")
    val namedFile = file(
      s"$bindDir/named.conf",
      namedConf(ip),
      mode = "0644",
      owner = "root",
      group = "root"
    ).after(bindDirRes).notifies(bindUnit)
    val rndcBind = secretFile(
      s"$bindDir/rndc.key",
      rndcKeyFile,
      mode = "0600",
      owner = "root",
      group = "root"
    ).after(bindDirRes).notifies(bindUnit)
    val bindJson = command(
      "write the Kolla config.json for designate-backend-bind9",
      kollaBindScript(bindDir),
      unless = kollaCurrent(kollaBindScript("$T"), bindDir),
      timeout = 180
    ).after(pulled, bindDirRes).notifies(bindUnit)
    val bindUnitFile = file(
      bind9.unitPath,
      bind9.render,
      mode = "0644",
      owner = "root",
      group = "root"
    ).notifies(bindUnit)
    val bindResources =
      List(bindState, bindDirRes, namedFile, rndcBind, bindJson, bindUnitFile)

    // ---- the five Designate services: a config directory each ----
    val svcs = designateNames.zip(designateServices).map { (name, c) =>
      val dir = s"$confRoot/$name"
      val unitService = unitOf(name)
      val dirRes = directory(dir, mode = "0755")
      val conf = secretFile(
        s"$dir/designate.conf",
        Secret(
          confText
        ), // it holds the database, message bus and service passwords
        mode = "0640",
        owner = "root",
        group = "root"
      ).after(dirRes).notifies(unitService)
      val kollaCa = file(
        s"$dir/ca.crt",
        caPem.reveal,
        mode = "0644",
        owner = "root",
        group = "root"
      ).after(dirRes).notifies(unitService)
      val kollaJson = name match
        case "designate-api" =>
          command(
            s"write the Apache vhost and the Kolla config.json for $name",
            kollaApiScript(dir, ip),
            unless = kollaCurrent(kollaApiScript("$T", ip), dir),
            timeout = 180
          ).after(pulled, dirRes, logDirectory).notifies(unitService)
        case "designate-worker" =>
          file(
            s"$dir/config.json",
            workerConfigJson,
            mode = "0644",
            owner = "root",
            group = "root"
          ).after(dirRes).notifies(unitService)
        case _ =>
          file(
            s"$dir/config.json",
            plainConfigJson(name),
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
      // Central keeps pools.yaml in its directory (the pool update mounts it from there); the
      // worker gets the rndc key.
      val extras: List[ApplyResource] = name match
        case "designate-central" =>
          List(
            file(
              s"$dir/pools.yaml",
              poolsYaml,
              mode = "0644",
              owner = "root",
              group = "root"
            ).after(dirRes)
          )
        case "designate-worker" =>
          val rndcHere = secretFile(
            s"$dir/rndc.key",
            rndcKeyFile,
            mode = "0600",
            owner = "root",
            group = "root"
          ).after(dirRes).notifies(unitService)
          val rndcInImage = command(
            "the worker image has rndc",
            workerRndcMissing,
            unless = workerHasRndc
          ).after(pulled)
          List(rndcHere, rndcInImage)
        case "designate-producer" =>
          List(
            command(
              "the Designate image can load the etcd3+http coordination driver",
              coordinationMissing,
              unless = coordinationProbe
            ).after(pulled)
          )
        case _ => Nil
      Svc(
        name,
        unitService,
        List(dirRes, conf, kollaCa, kollaJson, unitFile) ++ extras,
        List(conf, kollaCa, kollaJson, unitFile) ++ extras,
        conf,
        kollaCa
      )
    }
    val byName = svcs.map(s => s.name -> s).toMap
    val central = byName("designate-central")

    val helperFile = secretFile(
      helperPath,
      Secret(helper(ip)), // it holds the admin password
      mode = "0700",
      owner = "root",
      group = "root"
    )

    // One writer: the database steps and the registration in Keystone, before the units start.
    // The other nodes wait until the registration has happened.
    val writer: List[ApplyResource] =
      if isInit then
        val dbSync = command(
          "designate-manage database sync",
          dbSyncWithStamp,
          unless = dbCurrent,
          timeout = 600
        ).after((pulled :: logDirectory :: stateDirectory :: central.deps)*)
        val registered = keystoneEntries(
          "register Designate in Keystone",
          "designate",
          designatePassword,
          List(
            KeystoneService(
              "designate",
              "dns",
              s"http://$vipName:$apiPort"
            )
          ),
          ksUrl,
          adminPassword,
          caCert
        ).after(central.kollaCa, dbSync)
        List(dbSync, registered)
      else
        List(
          command(
            s"wait for $initNode's database steps and Keystone registration",
            waitForWriter,
            unless = tokenOk,
            timeout = 660
          ).after(central.kollaCa)
        )

    def start(name: String, more: ApplyResource*): ApplyResource =
      val s = byName(name)
      s.unit.after((writer ++ s.deps ++ more)*)

    val bindRunning = bindUnit.after((pulled :: bindResources)*)
    val centralRunning = start("designate-central")
    // The pool is loaded once central answers; the worker and mdns read it when they start.
    val pool: ApplyResource =
      if isInit then
        command(
          "load the default pool (designate-manage pool update)",
          poolWithStamp,
          unless = poolCurrent,
          timeout = 300
        ).after(
          (centralRunning :: stateDirectory :: central.deps)*
        ).notifies(unitOf("designate-worker"), unitOf("designate-mdns"))
      else
        command(
          s"wait for $initNode to load the default pool",
          waitPool,
          unless = poolInDatabase,
          timeout = 660
        ).after((centralRunning :: central.deps)*)
    val running = List(
      bindRunning,
      centralRunning,
      start("designate-mdns", pool),
      start("designate-api"),
      start("designate-producer"),
      start("designate-worker", pool, bindRunning)
    )

    // The API answers its version document without a token (200, or 300 for a list of versions),
    // and BIND9 accepts connections on port 53 of the node's address.
    val apiAnswers = waitForHttp(
      "designate-api answers on its port",
      s"http://$ip:$apiPort/",
      status = List(200, 300),
      timeout = 120,
      hint = s"see 'journalctl -xeu orphera-designate-api' and $logDir"
    ).after(running*)
    val bindAnswers = waitForPort(
      "BIND9 answers on its port",
      ip,
      dnsPort,
      timeout = 120,
      hint = s"see 'journalctl -xeu ${bind9.unitName}'"
    ).after(running*)
    val authenticating = command(
      "the API accepts an admin token and reaches its database",
      waitAcceptsToken,
      unless = acceptsToken,
      timeout = 180
    ).after((helperFile :: apiAnswers :: bindAnswers :: running)*)
    // prod0 makes the zone once everything is up: the zone goes ACTIVE only when two of the three
    // BIND9 servers have it, so the other nodes' workers must be running.
    val zone: List[ApplyResource] =
      if isInit then
        List(
          command(
            s"the zone $zoneName with $zoneName A $vip",
            zoneRun,
            unless = zoneCurrent,
            timeout = 420
          ).after(authenticating)
        )
      else Nil

    tools ++ List(
      mirrorDir,
      mirror,
      pulled,
      logDirectory,
      stateDirectory
    ) ++ bindResources ++ svcs.flatMap(_.resources) ++ writer ++ List(
      pool
    ) ++ running ++ List(
      helperFile,
      apiAnswers,
      bindAnswers,
      authenticating
    ) ++ zone
