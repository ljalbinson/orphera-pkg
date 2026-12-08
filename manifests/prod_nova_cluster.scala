// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.kolla.*
import orphera.orchestrator.conf.*

// OpenStack Nova control plane (compute API, scheduler, conductor and the noVNC console proxy) on
// the three nodes of the prod cloud (prod0, prod1, prod2), Kolla images under podman, as a
// declarative description (OrpheraApply). It is nova_single_node.scala made into three identical
// nodes; read that file and prod_cinder_cluster.scala for the long explanations. There is no
// hypervisor here: nova-compute comes later, on other nodes. Until one exists the API, scheduler
// and conductor all work, but no server can be booted.
//
//   orphera secrets generate prod/nova/db
//   orphera secrets generate prod/nova/service
//   orphera apply manifests/prod_nova_database.scala     # nova_api, nova, nova_cell0 and the user (prod0)
//   orphera apply manifests/prod_mariadb_haproxy_keepalived.scala    # the VIP's ports 8774 and 6080
//   orphera apply manifests/prod_nova_cluster.scala --check
//   orphera apply manifests/prod_nova_cluster.scala
//
// Prerequisites, not checked here: the prod Galera cluster and VIP, RabbitMQ, memcached, the prod
// Keystone, Placement, Glance, Cinder and Neutron.
//
// What differs from the single node:
//   - nova-api's Apache listens on the node's own address, port 8774, and nova-novncproxy on the
//     node's address, port 6080, so that haproxy can hold the VIP's ports on the same node. The
//     catalog entry is http://prod.ljalbinson.com:8774/v2.1 and the console URL
//     http://prod.ljalbinson.com:6080/vnc_auto.html.
//   - The nova-manage steps (api_db sync, cell0 and cell1 mapping, db sync) and the registration in
//     Keystone run on prod0 only (one writer; the nodes are applied at the same moment). The other
//     nodes wait until the `nova` service user can get a token, which is after prod0 has finished.
//   - Messages go through the three RabbitMQ nodes (quorum queues); the vhost is the prod broker's
//     `/` as for Cinder and Neutron.
//   - Keystone is reached through the VIP address (https://10.10.1.10:5000) with the prod CA from
//     the secret store; tokens and Nova's own cache use the three memcached servers.
//   - No metadata API: instances use a config drive.
object prod_nova_cluster extends OrpheraApply:
  /** The prod cloud's names, addresses and ports: config/prod-site.env, which
    * utils/prod-*.sh read too.
    */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def vip: String = site.str("PROD_VIP")
    def vipName: String = site.str("PROD_VIP_NAME")
    def kollaRegistry: String = site.str("PROD_KOLLA_REGISTRY")
    def kollaCache: String = site.str("PROD_KOLLA_CACHE")
    def rabbitUser: String = site.str("PROD_RABBIT_USER")
    def mysqlPort: Int = port("PROD_PORT_MYSQL")
    def keystonePort: Int = port("PROD_PORT_KEYSTONE")
    def novaPort: Int = port("PROD_PORT_NOVA")
    def novncPort: Int = port("PROD_PORT_NOVNC")
    def memcachedPort: Int = port("PROD_PORT_MEMCACHED")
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
  private val apiPort = ProdSite.novaPort
  private val vncPort = ProdSite.novncPort

  private val vip = ProdSite.vip
  private val vipName = ProdSite.vipName
  private val ksUrl = ProdSite.keystoneUrl

  // Keep in step with keystone_single_node.scala / kolla_cache.scala.
  private val registry = ProdSite.kollaRegistry
  private val cacheHostPort = ProdSite.kollaCache

  private val adminPassword = Secrets.secret("prod/keystone/admin")
  private val dbUser = "nova"
  private val dbPassword = Secrets.secret("prod/nova/db")
  private val novaPassword = Secrets.secret("prod/nova/service")
  // Nova calls Neutron as the `neutron` service user (prod_neutron_cluster.scala).
  private val neutronPassword = Secrets.secret("prod/neutron/service")
  // The user of prod_rabbitmq_cluster.scala.
  private val rabbitPassword = Secrets.secret("prod/rabbit/openstack")

  private val confRoot = "/etc/kolla"
  private val logDir = "/var/log/kolla/nova"
  private val stateDir = "/var/lib/orphera/nova"
  private val caCert = s"$confRoot/nova-api/ca.crt"

  // The prod CA (utils/prod-keystone-secrets.sh): one line with a literal \n per newline. A name
  // never stored would be made up as a random password, so the text is checked.
  private val caPem: Secret =
    val text = Secrets.get("prod/keystone/ca-crt").replace("\\n", "\n")
    require(
      text.startsWith("-----BEGIN CERTIFICATE-----"),
      "secret prod/keystone/ca-crt is not the CA: run utils/prod-keystone-secrets.sh first"
    )
    Secret(text)

  // The four Nova containers as data (orchestrator/.../kolla/Container.scala). They share one set
  // of mounts apart from their own config directory.
  private def novaContainer(service: String): Container =
    Container(
      name = ContainerName(service),
      image = Image(service, Release.R2025_1, Base.UbuntuNoble, registry),
      mounts = List(
        Mount(s"$confRoot/$service", "/var/lib/kolla/config_files"),
        Mount(logDir, "/var/log/kolla/nova", Access.ReadWrite),
        Mount(stateDir, "/var/lib/nova", Access.ReadWrite)
      ),
      env = List("KOLLA_CONFIG_STRATEGY" -> "COPY_ALWAYS"),
      description =
        Some(s"Nova ($service) for the prod cloud managed by Orphera"),
      after = List("orphera-rabbitmq.service")
    )
  private val serviceNames =
    List("nova-api", "nova-scheduler", "nova-conductor", "nova-novncproxy")
  private val novaServices: List[Container] = serviceNames.map(novaContainer)
  private val apiImage = novaServices.head.image.ref
  private val images = novaServices.map(_.image.ref)

  private val hostPackages = List("podman", "curl", "ca-certificates")

  // The option lists of the image (nova), from catalogues/. Every section and key of the file
  // below is checked against them when this manifest is built.
  private val novaCatalogue: Catalogue =
    Catalogues.load("nova", Set("service_user"))

  private val memcachedServers =
    members.map((_, ip) => s"$ip:${ProdSite.memcachedPort}").mkString(",")
  private val transportUrl =
    "rabbit://" + members
      .map((_, ip) =>
        s"${ProdSite.rabbitUser}:${rabbitPassword.reveal}@$ip:${ProdSite.rabbitPort}"
      )
      .mkString(",") + "/"

  private def novaConf(ip: String): ConfFile =
    ConfFile.text(s"$confRoot/nova-api/nova.conf", novaCatalogue)(
      ("DEFAULT", "log_dir", "/var/log/kolla/nova"),
      ("DEFAULT", "state_path", "/var/lib/nova"),
      ("DEFAULT", "use_stderr", "true"),
      ("DEFAULT", "my_ip", ip),
      ("DEFAULT", "transport_url", transportUrl),
      ("oslo_messaging_rabbit", "rabbit_quorum_queue", "true"),
      ("api", "auth_strategy", "keystone"),
      (
        "api_database",
        "connection",
        s"mysql+pymysql://$dbUser:${dbPassword.reveal}@$vip:${ProdSite.mysqlPort}/nova_api"
      ),
      (
        "database",
        "connection",
        s"mysql+pymysql://$dbUser:${dbPassword.reveal}@$vip:${ProdSite.mysqlPort}/nova"
      ),
      ("cache", "enabled", "true"),
      ("cache", "backend", "oslo_cache.memcache_pool"),
      ("cache", "memcache_servers", memcachedServers),
      ("keystone_authtoken", "www_authenticate_uri", ksUrl),
      ("keystone_authtoken", "auth_url", ksUrl),
      ("keystone_authtoken", "auth_type", "password"),
      ("keystone_authtoken", "project_domain_name", "Default"),
      ("keystone_authtoken", "user_domain_name", "Default"),
      ("keystone_authtoken", "project_name", "service"),
      ("keystone_authtoken", "username", "nova"),
      ("keystone_authtoken", "password", novaPassword.reveal),
      ("keystone_authtoken", "cafile", "/etc/nova/ssl/ca.crt"),
      ("keystone_authtoken", "memcached_servers", memcachedServers),
      ("service_user", "send_service_user_token", "true"),
      ("service_user", "auth_url", ksUrl),
      ("service_user", "auth_type", "password"),
      ("service_user", "project_domain_name", "Default"),
      ("service_user", "user_domain_name", "Default"),
      ("service_user", "project_name", "service"),
      ("service_user", "username", "nova"),
      ("service_user", "password", novaPassword.reveal),
      ("service_user", "cafile", "/etc/nova/ssl/ca.crt"),
      ("placement", "auth_url", ksUrl),
      ("placement", "auth_type", "password"),
      ("placement", "project_domain_name", "Default"),
      ("placement", "user_domain_name", "Default"),
      ("placement", "project_name", "service"),
      ("placement", "username", "nova"),
      ("placement", "password", novaPassword.reveal),
      ("placement", "region_name", "RegionOne"),
      ("placement", "valid_interfaces", "internal"),
      ("placement", "cafile", "/etc/nova/ssl/ca.crt"),
      ("glance", "valid_interfaces", "internal"),
      ("glance", "cafile", "/etc/nova/ssl/ca.crt"),
      ("neutron", "auth_url", ksUrl),
      ("neutron", "auth_type", "password"),
      ("neutron", "project_domain_name", "Default"),
      ("neutron", "user_domain_name", "Default"),
      ("neutron", "region_name", "RegionOne"),
      ("neutron", "project_name", "service"),
      ("neutron", "username", "neutron"),
      ("neutron", "password", neutronPassword.reveal),
      ("neutron", "valid_interfaces", "internal"),
      ("neutron", "cafile", "/etc/nova/ssl/ca.crt"),
      ("cinder", "os_region_name", "RegionOne"),
      ("cinder", "cafile", "/etc/nova/ssl/ca.crt"),
      ("oslo_concurrency", "lock_path", "/var/lib/nova/tmp"),
      ("scheduler", "discover_hosts_in_cells_interval", "60"),
      ("vnc", "enabled", "true"),
      ("vnc", "novncproxy_host", ip),
      ("vnc", "novncproxy_port", vncPort.toString),
      (
        "vnc",
        "novncproxy_base_url",
        s"http://$vipName:$vncPort/vnc_auto.html"
      )
    )

  private val registryMirror =
    s"""[[registry]]
       |prefix = "quay.io"
       |location = "quay.io"
       |
       |[[registry.mirror]]
       |location = "$cacheHostPort"
       |insecure = true
       |""".stripMargin

  // The files every service's config.json copies in, and the ownership it sets.
  private val commonFiles =
    """{"source": "/var/lib/kolla/config_files/nova.conf", "dest": "/etc/nova/nova.conf", "owner": "nova", "perm": "0600"}, {"source": "/var/lib/kolla/config_files/ca.crt", "dest": "/etc/nova/ssl/ca.crt", "owner": "nova", "perm": "0644"}"""
  private val permissions =
    """"permissions": [{"path": "/var/log/kolla/nova", "owner": "nova:kolla", "recurse": true}, {"path": "/var/lib/nova", "owner": "nova:nova", "recurse": true}]"""
  private def simpleConfigJson(command: String): String =
    s"""{"command": "$command --config-file /etc/nova/nova.conf", "config_files": [$commonFiles], $permissions}
       |""".stripMargin

  // The API runs behind Apache + mod_wsgi; the WSGI script path and the Apache flavour are read
  // from the image. The vhost (on the node's address) and the API's config.json are generated into
  // `out` (the real directory, or a temporary one for the guard to compare with).
  private def kollaApiScript(out: String, ip: String): String =
    s"""set -e
       |WSGI=$$(podman run --rm --entrypoint sh $apiImage -c 'command -v nova-api-wsgi')
       |if [ -z "$$WSGI" ]; then echo "nova-api-wsgi not found in $apiImage" >&2; exit 1; fi
       |if ! podman run --rm --entrypoint sh $apiImage -c 'test -f /etc/nova/api-paste.ini'; then
       |  echo "/etc/nova/api-paste.ini not found in $apiImage" >&2
       |  exit 1
       |fi
       |if podman run --rm --entrypoint sh $apiImage -c 'test -d /etc/apache2/conf-enabled'; then
       |  APACHE_CONF=/etc/apache2/conf-enabled/nova-api.conf
       |  APACHE_CMD="apache2 -DFOREGROUND"
       |else
       |  APACHE_CONF=/etc/httpd/conf.d/nova-api.conf
       |  APACHE_CMD="/usr/sbin/httpd -DFOREGROUND"
       |fi
       |echo "wsgi script: $$WSGI; apache config: $$APACHE_CONF"
       |cat > $out/nova-api.conf <<WSGICONF
       |Listen $ip:$apiPort
       |ServerSignature Off
       |ServerTokens Prod
       |TraceEnable off
       |
       |<VirtualHost $ip:$apiPort>
       |    ErrorLog "$logDir/nova-apache-error.log"
       |    CustomLog "$logDir/nova-apache-access.log" combined
       |    WSGIApplicationGroup %{GLOBAL}
       |    WSGIDaemonProcess nova-api group=nova processes=2 threads=1 user=nova
       |    WSGIProcessGroup nova-api
       |    WSGIScriptAlias / "$$WSGI"
       |    WSGIPassAuthorization On
       |
       |    <Directory "$$(dirname "$$WSGI")">
       |        Require all granted
       |    </Directory>
       |</VirtualHost>
       |WSGICONF
       |cat > $out/config.json <<JSON
       |{"command": "$$APACHE_CMD", "config_files": [$commonFiles, {"source": "/var/lib/kolla/config_files/nova-api.conf", "dest": "$$APACHE_CONF", "owner": "nova", "perm": "0600"}], $permissions}
       |JSON
       |echo "kolla config written under $out"""".stripMargin

  private def kollaApiCurrent(ip: String) =
    s"""T=$$(mktemp -d)
       |${kollaApiScript("$T", ip)} >/dev/null
       |R=0
       |cmp -s $$T/nova-api.conf $confRoot/nova-api/nova-api.conf && cmp -s $$T/config.json $confRoot/nova-api/config.json || R=1
       |rm -rf $$T
       |exit $$R""".stripMargin

  // nova-manage runs in a one-off container with nova.conf bind-mounted. Order matters: the API
  // database, then cell0 (for instances that never got a host), then cell1 (takes transport_url
  // and the [database] connection from nova.conf), then the main schema. Each mapping step is
  // skipped when it already exists.
  private val dbSyncScript =
    s"""set -e
       |NM="podman run --rm --network host --user root --entrypoint nova-manage -v $confRoot/nova-api/nova.conf:/etc/nova/nova.conf:ro,z -v $logDir:/var/log/kolla/nova:z $apiImage"
       |$$NM api_db sync
       |if ! $$NM cell_v2 list_cells | grep -qw cell0; then $$NM cell_v2 map_cell0; fi
       |if ! $$NM cell_v2 list_cells | grep -qw cell1; then $$NM cell_v2 create_cell --name cell1 --verbose; fi
       |$$NM db sync
       |$$NM cell_v2 list_cells
       |echo "nova databases synced; cell0 and cell1 mapped"""".stripMargin
  private val dbStamp = Resource.sha256(
    dbSyncScript + novaConf(members.toMap.apply(initNode)).render
  )

  // True when the databases, queried as the nova user through the VIP, are in the state the steps
  // above leave: cell0 and cell1 in cell_mappings, and the instances tables in nova and nova_cell0.
  private val dbInState =
    s"""podman run --rm -i --network host --entrypoint sh $apiImage -c 'exec $$(head -1 "$$(command -v nova-manage)" | sed "s/^#!//") -' >/dev/null 2>&1 <<'PYEOF'
       |import sys, pymysql
       |try:
       |    c = pymysql.connect(host='$vip', user='$dbUser', password='${dbPassword.reveal}', database='nova_api')
       |    cur = c.cursor()
       |    cur.execute("SELECT COUNT(*) FROM cell_mappings WHERE name IN ('cell0', 'cell1')")
       |    if cur.fetchone()[0] != 2:
       |        sys.exit(1)
       |    cur.execute('SELECT COUNT(*) FROM nova.instances')
       |    cur.execute('SELECT COUNT(*) FROM nova_cell0.instances')
       |except Exception:
       |    sys.exit(1)
       |PYEOF""".stripMargin
  private val dbCurrent =
    s"""[ "$$(cat $stateDir/db.stamp 2>/dev/null)" = "$dbStamp" ] &&
       |$dbInState""".stripMargin
  private val dbSyncWithStamp =
    s"""$dbSyncScript
       |echo $dbStamp > $stateDir/db.stamp""".stripMargin

  // The other nodes' gate: the nova service user can get a token. The user is made by the
  // registration, which prod0 does after the database steps.
  private val tokenOk =
    s"""curl -sf --cacert $caCert -o /dev/null -H 'Content-Type: application/json' -d '{"auth":{"identity":{"methods":["password"],"password":{"user":{"name":"nova","domain":{"name":"Default"},"password":"${novaPassword.reveal}"}}},"scope":{"project":{"name":"service","domain":{"name":"Default"}}}}}' $ksUrl/v3/auth/tokens"""
  private val waitForWriter =
    s"""for i in $$(seq 1 120); do $tokenOk && exit 0; sleep 5; done
       |echo "the nova service user never appeared in Keystone: $initNode has not finished the database steps and registration" >&2
       |exit 1""".stripMargin

  // A short shell script, like orphera-cinder-api: a token for admin from Keystone, then calls to
  // this node's Nova API.
  //   services        the Nova services and their state; fails unless the scheduler and the
  //                   conductor of every node are up
  //   flavor-test     makes a flavor, reads it back, deletes it: the whole path from the API
  //                   through Keystone to the database
  //   probe           twelve database calls (the flavor and server lists) to this node's API: an
  //                   Apache worker whose start failed (the database was cut for a moment, as when haproxy
  //                   restarts) answers HTTP 500 to every call for good, while the other one is fine
  //   heal            probe; when a call fails, restarts orphera-nova-api.service (the only cure) and
  //                   probes again. utils/prod-nova-heal.sh runs it on every control node.
  private def helper(ip: String): String =
    s"""#!/bin/sh
       |set -e
       |KS=https://$vip:5000/v3
       |API=http://$ip:$apiPort/v2.1
       |CA=$caCert
       |val() { printf '%s' "$$1" | grep -o '"'"$$2"'": *"[^"]*"' | head -1 | cut -d'"' -f4; }
       |RESP=$$(curl -s --cacert $$CA -D - -H 'Content-Type: application/json' -d '{"auth":{"identity":{"methods":["password"],"password":{"user":{"name":"admin","domain":{"name":"Default"},"password":"${adminPassword.reveal}"}}},"scope":{"project":{"name":"admin","domain":{"name":"Default"}}}}}' $$KS/auth/tokens | tr -d '\\r')
       |TOKEN=$$(printf '%s\\n' "$$RESP" | awk -F': ' 'tolower($$1)=="x-subject-token"{print $$2}')
       |[ -n "$$TOKEN" ] || { echo "no token from Keystone" >&2; exit 1; }
       |case "$$1" in
       |  services)
       |    BODY=$$(curl -sf -H "X-Auth-Token: $$TOKEN" "$$API/os-services") || { echo "os-services failed" >&2; exit 1; }
       |    LIST=$$(printf '%s' "$$BODY" | tr '{' '\\n' | grep '"binary"' | while read -r L; do echo "$$(val "$$L" binary) on $$(val "$$L" host): $$(val "$$L" state)"; done)
       |    echo "$$LIST"
       |    [ "$$(echo "$$LIST" | grep -c 'nova-scheduler.*: up')" -ge ${members.size} ] && [ "$$(echo "$$LIST" | grep -c 'nova-conductor.*: up')" -ge ${members.size} ]
       |    ;;
       |  flavor-test)
       |    R=$$(curl -sf -H "X-Auth-Token: $$TOKEN" -H 'Content-Type: application/json' -d '{"flavor":{"name":"orphera-prod-test","ram":64,"vcpus":1,"disk":1}}' "$$API/flavors") || { echo "flavor create failed" >&2; exit 1; }
       |    ID=$$(printf '%s' "$$R" | grep -oE '"id": *"[^"]*"' | head -1 | cut -d'"' -f4)
       |    [ -n "$$ID" ] || { echo "no flavor id in the answer" >&2; exit 1; }
       |    curl -sf -H "X-Auth-Token: $$TOKEN" "$$API/flavors/$$ID" >/dev/null || { echo "created flavor $$ID cannot be read back" >&2; exit 1; }
       |    curl -sf -X DELETE -H "X-Auth-Token: $$TOKEN" "$$API/flavors/$$ID" >/dev/null || { echo "flavor delete failed" >&2; exit 1; }
       |    echo "flavor $$ID created, read back and deleted"
       |    ;;
       |  probe)
       |    BAD=0
       |    for I in 1 2 3 4 5 6; do
       |      for P in flavors servers; do
       |        C=$$(curl -s -o /dev/null -w '%{http_code}' -H "X-Auth-Token: $$TOKEN" "$$API/$$P") || C=000
       |        [ "$$C" = 200 ] || { echo "GET $$P on $ip: HTTP $$C" >&2; BAD=1; }
       |      done
       |    done
       |    if [ "$$BAD" = 0 ]; then echo "nova-api on $ip answered 12 database calls"; else exit 1; fi
       |    ;;
       |  heal)
       |    if "$$0" probe >/dev/null 2>&1; then echo "nova-api on $ip: every worker answers"; exit 0; fi
       |    echo "nova-api on $ip: a worker fails a database call: restarting orphera-nova-api.service" >&2
       |    systemctl restart orphera-nova-api.service
       |    for I in $$(seq 1 30); do
       |      case "$$(curl -s -o /dev/null -w '%{http_code}' "$${API%/v2.1}/")" in 200|300) break ;; esac
       |      sleep 2
       |    done
       |    "$$0" probe
       |    echo "nova-api on $ip: restarted, every worker answers"
       |    ;;
       |  *) echo "usage: orphera-nova-api services | flavor-test | probe | heal" >&2; exit 1 ;;
       |esac
       |""".stripMargin
  private val helperPath = "/usr/local/sbin/orphera-nova-api"
  private val servicesUp = s"$helperPath services >/dev/null 2>&1"
  private val waitServicesUp =
    s"""for i in $$(seq 1 24); do $helperPath services && exit 0; sleep 5; done
       |$helperPath services
       |exit 1""".stripMargin

  // One service: its resources (written before it starts) and the ones that decide when it
  // restarts.
  private final case class Svc(
      unit: ApplyResource,
      resources: List[ApplyResource],
      deps: List[ApplyResource],
      conf: ApplyResource,
      kollaCa: ApplyResource
  )

  def describe(target: Node): List[ApplyResource] =
    val ip = members.toMap.apply(target.name)
    val novaConfText = novaConf(ip).render
    val tools = hostPackages.map(p => pkg(p, updateCache = true))
    val podman = tools(0)

    val mirrorDir = directory("/etc/containers/registries.conf.d").after(podman)
    val mirror = file(
      "/etc/containers/registries.conf.d/orphera-kolla-cache.conf",
      registryMirror,
      mode = "0644"
    ).after(mirrorDir)
    val pulled = pullImages(
      "pull the Nova images",
      images,
      hint = "the Image(...) in novaContainer in prod_nova_cluster.scala",
      timeout = 2400
    ).after(podman, mirror)

    val logDirectory = directory(logDir)
    val stateDirectory = directory(stateDir)

    val svcs = serviceNames.zip(novaServices).map { (name, c) =>
      val dir = s"$confRoot/$name"
      val unitService = service(c.unitName)
      val dirRes = directory(dir, mode = "0755")
      val conf = secretFile(
        s"$dir/nova.conf",
        Secret(
          novaConfText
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
      val kollaJson =
        if name == "nova-api" then
          command(
            "write the Apache vhost and the API's Kolla config.json",
            kollaApiScript(dir, ip),
            unless = kollaApiCurrent(ip),
            timeout = 180
          ).after(pulled, dirRes, logDirectory).notifies(unitService)
        else
          file(
            s"$dir/config.json",
            simpleConfigJson(name),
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
        List(dirRes, conf, kollaCa, kollaJson, unitFile),
        List(conf, kollaCa, kollaJson, unitFile),
        conf,
        kollaCa
      )
    }
    val apiConf = svcs.head.conf
    val apiCa = svcs.head.kollaCa

    // One writer: the database steps and the registration in Keystone, before the units start.
    // The other nodes wait until the registration has happened.
    val writer: List[ApplyResource] =
      if target.name == initNode then
        val dbSync = command(
          "nova-manage: api_db sync, map cell0, create cell1, db sync",
          dbSyncWithStamp,
          unless = dbCurrent,
          timeout = 900
        ).after(pulled, apiConf, logDirectory, stateDirectory)
        val registered = keystoneEntries(
          "register Nova in Keystone",
          "nova",
          novaPassword,
          List(
            KeystoneService("nova", "compute", s"http://$vipName:$apiPort/v2.1")
          ),
          ksUrl,
          adminPassword,
          caCert
        ).after(apiCa, dbSync)
        List(dbSync, registered)
      else
        List(
          command(
            s"wait for $initNode's database steps and Keystone registration",
            waitForWriter,
            unless = tokenOk,
            timeout = 660
          ).after(apiCa)
        )

    val running = svcs.map { s =>
      s.unit.after((writer ++ s.deps)*)
    }

    val helperFile = secretFile(
      helperPath,
      Secret(helper(ip)), // it holds the admin password
      mode = "0700",
      owner = "root",
      group = "root"
    )
    // The root answers its version document without a token (200, or 300).
    val answering = waitForHttp(
      "nova-api answers on its port",
      s"http://$ip:$apiPort/",
      status = List(200, 300),
      timeout = 120,
      hint = s"see 'journalctl -xeu orphera-nova-api' and $logDir"
    ).after(running*)
    val reporting: List[ApplyResource] =
      if target.name == initNode then
        List(
          command(
            "scheduler and conductor of all nodes report in through the API",
            waitServicesUp,
            unless = servicesUp,
            timeout = 180
          ).after((answering :: helperFile :: running)*)
        )
      else Nil

    tools ++ List(
      mirrorDir,
      mirror,
      pulled,
      logDirectory,
      stateDirectory
    ) ++ svcs.flatMap(_.resources) ++ writer ++ running ++ List(
      helperFile,
      answering
    ) ++ reporting
