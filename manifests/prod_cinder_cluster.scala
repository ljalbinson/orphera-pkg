// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.kolla.*
import orphera.orchestrator.conf.*

// OpenStack Cinder (block storage) on the three nodes of the prod cloud (prod0, prod1, prod2),
// Kolla images under podman, the volumes kept in the lab Ceph cluster (tst0-tst2) in a pool of
// their own, as a declarative description (OrpheraApply). It is cinder_single_node.scala made
// into three identical nodes; read that file and prod_glance_cluster.scala for the long
// explanations.
//
//   orphera secrets generate prod/cinder/db
//   orphera secrets generate prod/cinder/service
//   # a cephx key must be a valid key, not a random string:
//   python3 -c 'import base64, os, struct, time; print(base64.b64encode(struct.pack("<HIIH", 1, int(time.time()), 0, 16) + os.urandom(16)).decode())' | orphera secrets set prod/cinder/ceph-key
//   (the same, into prod/cinder/backup-ceph-key, for the backup user)
//   orphera apply manifests/prod_cinder_database.scala     # the database and user (prod0)
//   orphera apply manifests/prod_cinder_ceph.scala         # pool prod-volumes, client.prod-cinder (tst0)
//   orphera apply manifests/prod_mariadb_haproxy_keepalived.scala    # the VIP's ports 8776 and 2379
//   orphera apply manifests/prod_cinder_cluster.scala --check
//   orphera apply manifests/prod_cinder_cluster.scala
//
// Prerequisites, not checked here: the prod Galera cluster and VIP, RabbitMQ, memcached, etcd, the
// prod Keystone, the lab Ceph cluster healthy, and the prod nodes able to reach the Ceph monitors.
//
// What differs from the single node:
//   - cinder-api, cinder-scheduler, cinder-volume and cinder-backup run on all three nodes. cinder-api's Apache
//     listens on the node's own address, port 8776, so that haproxy can hold the VIP's port 8776
//     on the same node.
//   - cinder-volume runs active/active: the three services share the cluster name `prod` and take
//     their locks in etcd (tooz, through the VIP's port 2379), so a volume operation is served by
//     whichever node is up. This needs the RBD driver, which supports it.
//   - db sync and the registration in Keystone run on prod0 only (one writer; the nodes are
//     applied at the same moment). The catalog entry is http://prod.ljalbinson.com:8776/v3/%(project_id)s.
//   - Keystone is reached through the VIP address (https://10.10.1.10:5000) with the prod CA
//     from the secret store; the messages go through the three RabbitMQ nodes (quorum queues).
//   - The Ceph pool is `prod-volumes` and the cephx user `client.prod-cinder`, so the lab's own
//     Cinder and this one cannot touch each other's volumes.
//   - cinder-backup uses the Ceph driver: the backups go to the pool `prod-backups` as the cephx user
//     `client.prod-cinder-backup` (prod_cinder_ceph.scala makes both). It reads and restores the volumes
//     through the volume's own connection, so its container holds both keyrings. Like cinder-volume it
//     runs active/active in the cluster `prod`, with its locks in etcd.
object prod_cinder_cluster extends OrpheraApply:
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
    def cephVolumesPool: String = site.str("PROD_CEPH_VOLUMES_POOL")
    def cephCinderUser: String = site.str("PROD_CEPH_CINDER_USER")
    def cephBackupsPool: String = site.str("PROD_CEPH_BACKUPS_POOL")
    def cephBackupUser: String = site.str("PROD_CEPH_BACKUP_USER")
    def rbdSecretUuid: String = site.str("PROD_RBD_SECRET_UUID")
    def cephMons: List[String] = site.words("PROD_CEPH_MONS")
    def mysqlPort: Int = port("PROD_PORT_MYSQL")
    def keystonePort: Int = port("PROD_PORT_KEYSTONE")
    def cinderPort: Int = port("PROD_PORT_CINDER")
    def etcdClientPort: Int = port("PROD_PORT_ETCD_CLIENT")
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
  private val apiPort = ProdSite.cinderPort

  private val vip = ProdSite.vip
  private val vipName = ProdSite.vipName
  private val ksUrl = ProdSite.keystoneUrl
  private val endpoint = s"http://$vipName:$apiPort/v3/%(project_id)s"

  // Keep in step with keystone_single_node.scala / kolla_cache.scala.
  private val registry = ProdSite.kollaRegistry
  private val cacheHostPort = ProdSite.kollaCache

  private val adminPassword = Secrets.secret("prod/keystone/admin")
  private val dbName = "cinder"
  private val dbUser = "cinder"
  private val dbPassword = Secrets.secret("prod/cinder/db")
  private val cinderPassword = Secrets.secret("prod/cinder/service")
  // The user of prod_rabbitmq_cluster.scala.
  private val rabbitPassword = Secrets.secret("prod/rabbit/openstack")

  // Keep in step with prod_cinder_ceph.scala.
  private val cephKey = Secrets.secret("prod/cinder/ceph-key")
  private val backupKey = Secrets.secret("prod/cinder/backup-ceph-key")
  private val cephPool = ProdSite.cephVolumesPool
  private val cephMons = ProdSite.cephMons
  // The UUID of the libvirt secret that will hold this key on the prod compute nodes. Cinder
  // gives it to Nova when a volume is attached; the prod Nova compute manifest must define the
  // secret under the same UUID.
  private val rbdSecretUuid = ProdSite.rbdSecretUuid
  private val clusterName = "prod"

  private val confRoot = "/etc/kolla"
  private val logDir = "/var/log/kolla/cinder"
  private val stateDir = "/var/lib/orphera/cinder"
  private val caCert = s"$confRoot/cinder-api/ca.crt"

  // The prod CA (utils/prod-keystone-secrets.sh): one line with a literal \n per newline. A name
  // never stored would be made up as a random password, so the text is checked.
  private val caPem: Secret =
    val text = Secrets.get("prod/keystone/ca-crt").replace("\\n", "\n")
    require(
      text.startsWith("-----BEGIN CERTIFICATE-----"),
      "secret prod/keystone/ca-crt is not the CA: run utils/prod-keystone-secrets.sh first"
    )
    Secret(text)

  // The containers as data (orchestrator/.../kolla/Container.scala). cinder-volume and cinder-backup
  // get three extra capabilities for their privsep helper (see cinder_single_node.scala).
  private def cinderContainer(
      service: String,
      capabilities: List[String] = Nil
  ): Container =
    Container(
      name = ContainerName(service),
      image = Image(service, Release.R2025_1, Base.UbuntuNoble, registry),
      mounts = List(
        Mount(s"$confRoot/$service", "/var/lib/kolla/config_files"),
        Mount(logDir, "/var/log/kolla/cinder", Access.ReadWrite),
        Mount(stateDir, "/var/lib/cinder", Access.ReadWrite)
      ),
      env = List("KOLLA_CONFIG_STRATEGY" -> "COPY_ALWAYS"),
      capabilities = capabilities,
      description =
        Some(s"Cinder ($service) for the prod cloud managed by Orphera"),
      after = List("orphera-rabbitmq.service", "orphera-etcd.service")
    )
  private val serviceNames =
    List("cinder-api", "cinder-scheduler", "cinder-volume", "cinder-backup")
  private val cinderServices: List[Container] =
    serviceNames.map(n =>
      cinderContainer(
        n,
        if n == "cinder-volume" || n == "cinder-backup" then
          List("SYS_ADMIN", "NET_ADMIN", "DAC_READ_SEARCH")
        else Nil
      )
    )
  private val apiImage = cinderServices.head.image.ref
  private val images = cinderServices.map(_.image.ref)

  private val hostPackages = List("podman", "curl", "ca-certificates")

  // The option lists of the image (cinder), from catalogues/. Every section and key of the file
  // below is checked against them when this manifest is built.
  private val cinderCatalogue: Catalogue =
    Catalogues.load("cinder", Set("ceph"))

  private val memcachedServers =
    members.map((_, ip) => s"$ip:${ProdSite.memcachedPort}").mkString(",")
  private val transportUrl =
    "rabbit://" + members
      .map((_, ip) =>
        s"${ProdSite.rabbitUser}:${rabbitPassword.reveal}@$ip:${ProdSite.rabbitPort}"
      )
      .mkString(",") + "/"

  private def cinderConf(ip: String): ConfFile =
    ConfFile.text(s"$confRoot/cinder-api/cinder.conf", cinderCatalogue)(
      ("DEFAULT", "log_dir", "/var/log/kolla/cinder"),
      ("DEFAULT", "use_stderr", "true"),
      ("DEFAULT", "state_path", "/var/lib/cinder"),
      ("DEFAULT", "my_ip", ip),
      ("DEFAULT", "auth_strategy", "keystone"),
      ("DEFAULT", "transport_url", transportUrl),
      ("DEFAULT", "enabled_backends", "ceph"),
      ("DEFAULT", "cluster", clusterName),
      // The backup service (cinder-backup, which is the only one that reads these): the Ceph driver,
      // writing to its own pool as its own cephx user.
      (
        "DEFAULT",
        "backup_driver",
        "cinder.backup.drivers.ceph.CephBackupDriver"
      ),
      ("DEFAULT", "backup_ceph_conf", "/etc/ceph/ceph.conf"),
      ("DEFAULT", "backup_ceph_user", ProdSite.cephBackupUser),
      ("DEFAULT", "backup_ceph_pool", ProdSite.cephBackupsPool),
      ("DEFAULT", "backup_ceph_chunk_size", "134217728"),
      ("DEFAULT", "backup_ceph_stripe_unit", "0"),
      ("DEFAULT", "backup_ceph_stripe_count", "0"),
      ("DEFAULT", "restore_discard_excess_bytes", "true"),
      (
        "database",
        "connection",
        s"mysql+pymysql://$dbUser:${dbPassword.reveal}@$vip:${ProdSite.mysqlPort}/$dbName"
      ),
      ("keystone_authtoken", "www_authenticate_uri", ksUrl),
      ("keystone_authtoken", "auth_url", ksUrl),
      ("keystone_authtoken", "auth_type", "password"),
      ("keystone_authtoken", "project_domain_name", "Default"),
      ("keystone_authtoken", "user_domain_name", "Default"),
      ("keystone_authtoken", "project_name", "service"),
      ("keystone_authtoken", "username", "cinder"),
      ("keystone_authtoken", "password", cinderPassword.reveal),
      ("keystone_authtoken", "cafile", "/etc/cinder/ssl/ca.crt"),
      ("keystone_authtoken", "memcached_servers", memcachedServers),
      // cinder-api asks Nova (with the caller's token, through Keystone over https) before it deletes
      // the attachment of an in-use volume. Without a CA here that call failed with CERTIFICATE_VERIFY_FAILED,
      // cinder-api answered 500, and no volume could be detached (Tempest, 2026-12-20).
      ("nova", "cafile", "/etc/cinder/ssl/ca.crt"),
      ("oslo_concurrency", "lock_path", "/var/lib/cinder/tmp"),
      ("oslo_messaging_rabbit", "rabbit_quorum_queue", "true"),
      (
        "coordination",
        "backend_url",
        s"etcd3+http://$vip:${ProdSite.etcdClientPort}"
      ),
      ("ceph", "volume_driver", "cinder.volume.drivers.rbd.RBDDriver"),
      ("ceph", "volume_backend_name", "ceph"),
      ("ceph", "rbd_pool", cephPool),
      ("ceph", "rbd_ceph_conf", "/etc/ceph/ceph.conf"),
      ("ceph", "rbd_user", ProdSite.cephCinderUser),
      ("ceph", "rbd_secret_uuid", rbdSecretUuid),
      ("ceph", "rbd_flatten_volume_from_snapshot", "false"),
      ("ceph", "rbd_max_clone_depth", "5"),
      ("ceph", "rados_connect_timeout", "-1")
    )
  private def cinderConfText(ip: String): String = cinderConf(ip).render

  // The monitors' addresses come from the inventory (`cluster_ip`).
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
    s"""[client.${ProdSite.cephCinderUser}]
       |    key = ${cephKey.reveal}
       |""".stripMargin

  private val backupKeyring =
    s"""[client.${ProdSite.cephBackupUser}]
       |    key = ${backupKey.reveal}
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

  // The files every service's config.json copies in, and the ownership it sets.
  private val commonFiles =
    """{"source": "/var/lib/kolla/config_files/cinder.conf", "dest": "/etc/cinder/cinder.conf", "owner": "cinder", "perm": "0600"}, {"source": "/var/lib/kolla/config_files/ca.crt", "dest": "/etc/cinder/ssl/ca.crt", "owner": "cinder", "perm": "0644"}"""
  private val permissions =
    """"permissions": [{"path": "/var/log/kolla/cinder", "owner": "cinder:kolla", "recurse": true}, {"path": "/var/lib/cinder", "owner": "cinder:cinder", "recurse": true}]"""
  private val schedulerConfigJson =
    s"""{"command": "cinder-scheduler --config-file /etc/cinder/cinder.conf", "config_files": [$commonFiles], $permissions}
       |""".stripMargin
  private val volumeConfigJson =
    s"""{"command": "cinder-volume --config-file /etc/cinder/cinder.conf", "config_files": [$commonFiles, {"source": "/var/lib/kolla/config_files/ceph.conf", "dest": "/etc/ceph/ceph.conf", "owner": "cinder", "perm": "0644"}, {"source": "/var/lib/kolla/config_files/ceph.client.${ProdSite.cephCinderUser}.keyring", "dest": "/etc/ceph/ceph.client.${ProdSite.cephCinderUser}.keyring", "owner": "cinder", "perm": "0600"}], $permissions}
       |""".stripMargin

  // The backup service holds both keyrings: its own, for the backups pool, and the volume user's, because
  // it reads and restores the volumes through their RBD connection.
  private val backupConfigJson =
    s"""{"command": "cinder-backup --config-file /etc/cinder/cinder.conf", "config_files": [$commonFiles, {"source": "/var/lib/kolla/config_files/ceph.conf", "dest": "/etc/ceph/ceph.conf", "owner": "cinder", "perm": "0644"}, {"source": "/var/lib/kolla/config_files/ceph.client.${ProdSite.cephCinderUser}.keyring", "dest": "/etc/ceph/ceph.client.${ProdSite.cephCinderUser}.keyring", "owner": "cinder", "perm": "0600"}, {"source": "/var/lib/kolla/config_files/ceph.client.${ProdSite.cephBackupUser}.keyring", "dest": "/etc/ceph/ceph.client.${ProdSite.cephBackupUser}.keyring", "owner": "cinder", "perm": "0600"}], $permissions}
       |""".stripMargin

  // The API runs behind Apache + mod_wsgi; the WSGI script path and the Apache flavour are read
  // from the image. The vhost (on the node's address) and the API's config.json are generated
  // into `out` (the real directory, or a temporary one for the guard to compare with).
  private def kollaApiScript(out: String, ip: String): String =
    s"""set -e
       |WSGI=$$(podman run --rm --entrypoint sh $apiImage -c 'command -v cinder-wsgi')
       |if [ -z "$$WSGI" ]; then echo "cinder-wsgi not found in $apiImage" >&2; exit 1; fi
       |if podman run --rm --entrypoint sh $apiImage -c 'test -d /etc/apache2/conf-enabled'; then
       |  APACHE_CONF=/etc/apache2/conf-enabled/wsgi-cinder.conf
       |  APACHE_CMD="apache2 -DFOREGROUND"
       |else
       |  APACHE_CONF=/etc/httpd/conf.d/wsgi-cinder.conf
       |  APACHE_CMD="/usr/sbin/httpd -DFOREGROUND"
       |fi
       |echo "wsgi script: $$WSGI; apache config: $$APACHE_CONF"
       |cat > $out/wsgi-cinder.conf <<WSGICONF
       |Listen $ip:$apiPort
       |ServerSignature Off
       |ServerTokens Prod
       |TraceEnable off
       |
       |<VirtualHost $ip:$apiPort>
       |    ErrorLog "$logDir/cinder-apache-error.log"
       |    CustomLog "$logDir/cinder-apache-access.log" combined
       |    WSGIApplicationGroup %{GLOBAL}
       |    WSGIDaemonProcess cinder-api group=cinder processes=2 threads=1 user=cinder
       |    WSGIProcessGroup cinder-api
       |    WSGIScriptAlias / "$$WSGI"
       |    WSGIPassAuthorization On
       |
       |    <Directory "$$(dirname "$$WSGI")">
       |        Require all granted
       |    </Directory>
       |</VirtualHost>
       |WSGICONF
       |cat > $out/config.json <<JSON
       |{"command": "$$APACHE_CMD", "config_files": [$commonFiles, {"source": "/var/lib/kolla/config_files/wsgi-cinder.conf", "dest": "$$APACHE_CONF", "owner": "cinder", "perm": "0600"}], $permissions}
       |JSON
       |echo "kolla config written under $out"""".stripMargin

  private def kollaApiCurrent(ip: String) =
    s"""T=$$(mktemp -d)
       |${kollaApiScript("$T", ip)} >/dev/null
       |R=0
       |cmp -s $$T/wsgi-cinder.conf $confRoot/cinder-api/wsgi-cinder.conf && cmp -s $$T/config.json $confRoot/cinder-api/config.json || R=1
       |rm -rf $$T
       |exit $$R""".stripMargin

  // cinder-manage runs in a one-off container with cinder.conf bind-mounted.
  private val cinderManage =
    s"podman run --rm --network host --user root --entrypoint cinder-manage -v $confRoot/cinder-api/cinder.conf:/etc/cinder/cinder.conf:ro,z -v $logDir:/var/log/kolla/cinder:z -v $stateDir:/var/lib/cinder:z $apiImage"
  private val dbSyncScript =
    s"""set -e
       |$cinderManage db sync
       |echo "cinder database synced"""".stripMargin
  private val dbStamp =
    Resource.sha256(
      dbSyncScript + cinderConfText(members.toMap.apply(initNode))
    )

  // True when the cinder database, queried as the cinder user through the VIP, has the
  // `volumes` table (the image's own Python, which has pymysql).
  private val dbInState =
    s"""podman run --rm -i --network host --entrypoint sh $apiImage -c 'exec $$(head -1 "$$(command -v cinder-manage)" | sed "s/^#!//") -' >/dev/null 2>&1 <<'PYEOF'
       |import sys, pymysql
       |try:
       |    c = pymysql.connect(host='$vip', user='$dbUser', password='${dbPassword.reveal}', database='$dbName')
       |    c.cursor().execute('SELECT COUNT(*) FROM volumes')
       |except Exception:
       |    sys.exit(1)
       |PYEOF""".stripMargin
  private val dbCurrent =
    s"""[ "$$(cat $stateDir/db.stamp 2>/dev/null)" = "$dbStamp" ] &&
       |$dbInState""".stripMargin
  private val dbSyncWithStamp =
    s"""$dbSyncScript
       |echo $dbStamp > $stateDir/db.stamp""".stripMargin

  // A short shell script, like orphera-glance-api: a token for admin from Keystone, then calls
  // to this node's Cinder API.
  //   services        the Cinder services and their state; fails unless every scheduler,
  //                   volume and backup service of the three nodes is up
  //   create          makes a 1 GB volume, waits until it is available, prints its id
  //   delete <id>     deletes it and waits until it is gone
  private def helper(ip: String): String =
    s"""#!/bin/sh
       |set -e
       |KS=https://$vip:5000/v3
       |API=http://$ip:$apiPort/v3
       |CA=$caCert
       |val() { printf '%s' "$$1" | grep -o '"'"$$2"'": *"[^"]*"' | head -1 | cut -d'"' -f4; }
       |RESP=$$(curl -s --cacert $$CA -D - -H 'Content-Type: application/json' -d '{"auth":{"identity":{"methods":["password"],"password":{"user":{"name":"admin","domain":{"name":"Default"},"password":"${adminPassword.reveal}"}}},"scope":{"project":{"name":"admin","domain":{"name":"Default"}}}}}' $$KS/auth/tokens | tr -d '\\r')
       |TOKEN=$$(printf '%s\\n' "$$RESP" | awk -F': ' 'tolower($$1)=="x-subject-token"{print $$2}')
       |[ -n "$$TOKEN" ] || { echo "no token from Keystone" >&2; exit 1; }
       |PID=$$(curl -sf --cacert $$CA -H "X-Auth-Token: $$TOKEN" "$$KS/projects?name=admin" | grep -oE '"id": *"[0-9a-f]+"' | head -1 | cut -d'"' -f4)
       |[ -n "$$PID" ] || { echo "no admin project id" >&2; exit 1; }
       |get() { curl -sf -H "X-Auth-Token: $$TOKEN" "$$API/$$PID/$$1"; }
       |case "$$1" in
       |  services)
       |    BODY=$$(get os-services) || { echo "os-services failed" >&2; exit 1; }
       |    LIST=$$(printf '%s' "$$BODY" | tr '{' '\\n' | grep '"binary"' | while read -r L; do echo "$$(val "$$L" binary) on $$(val "$$L" host): $$(val "$$L" state)"; done)
       |    echo "$$LIST"
       |    [ "$$(echo "$$LIST" | grep -c 'cinder-scheduler.*: up')" -ge ${members.size} ] && [ "$$(echo "$$LIST" | grep -c 'cinder-volume.*: up')" -ge ${members.size} ] && [ "$$(echo "$$LIST" | grep -c 'cinder-backup.*: up')" -ge ${members.size} ]
       |    ;;
       |  create)
       |    R=$$(curl -sf -H "X-Auth-Token: $$TOKEN" -H 'Content-Type: application/json' -d '{"volume":{"size":1,"name":"orphera-prod-test"}}' "$$API/$$PID/volumes") || { echo "volume create failed" >&2; exit 1; }
       |    ID=$$(printf '%s' "$$R" | grep -oE '"id": *"[0-9a-f-]{36}"' | head -1 | cut -d'"' -f4)
       |    [ -n "$$ID" ] || { echo "no volume id in the answer" >&2; exit 1; }
       |    for i in $$(seq 1 45); do
       |      S=$$(val "$$(get volumes/$$ID)" status)
       |      [ "$$S" = available ] && { echo "$$ID"; exit 0; }
       |      [ "$$S" = error ] && { echo "volume $$ID went to error" >&2; exit 1; }
       |      sleep 2
       |    done
       |    echo "volume $$ID not available after 90s (status $$S)" >&2; exit 1
       |    ;;
       |  delete)
       |    [ -n "$$2" ] || { echo "usage: orphera-cinder-api delete <id>" >&2; exit 1; }
       |    curl -sf -X DELETE -H "X-Auth-Token: $$TOKEN" "$$API/$$PID/volumes/$$2" >/dev/null || { echo "volume delete failed" >&2; exit 1; }
       |    for i in $$(seq 1 45); do
       |      CODE=$$(curl -s -o /dev/null -w '%{http_code}' -H "X-Auth-Token: $$TOKEN" "$$API/$$PID/volumes/$$2")
       |      [ "$$CODE" = 404 ] && { echo "deleted $$2"; exit 0; }
       |      sleep 2
       |    done
       |    echo "volume $$2 still present after 90s" >&2; exit 1
       |    ;;
       |  *) echo "usage: orphera-cinder-api services | create | delete <id>" >&2; exit 1 ;;
       |esac
       |""".stripMargin
  private val helperPath = "/usr/local/sbin/orphera-cinder-api"

  // The scheduler and volume services report in every few seconds; give them a minute and a
  // half to appear as `up` through the API.
  private val servicesUp = s"$helperPath services >/dev/null 2>&1"
  private val waitServicesUp =
    s"""for i in $$(seq 1 18); do $helperPath services && exit 0; sleep 5; done
       |echo "a cinder-scheduler, cinder-volume or cinder-backup never reported up - see 'journalctl -xeu orphera-cinder-volume' or orphera-cinder-backup (RBD, etcd and ceph errors show there)" >&2
       |exit 1""".stripMargin

  // One service: its resources (written before it starts), the ones that decide when it
  // restarts, and its cinder.conf (the database sync waits for the API's).
  private final case class Svc(
      unit: ApplyResource,
      resources: List[ApplyResource],
      deps: List[ApplyResource],
      conf: ApplyResource
  )

  def describe(target: Node): List[ApplyResource] =
    val ip = members.toMap.apply(target.name)
    val confText = cinderConfText(ip)
    val tools = hostPackages.map(p => pkg(p, updateCache = true))
    val podman = tools(0)

    val mirrorDir = directory("/etc/containers/registries.conf.d").after(podman)
    val mirror = file(
      "/etc/containers/registries.conf.d/orphera-kolla-cache.conf",
      registryMirror,
      mode = "0644"
    ).after(mirrorDir)
    val pulled = pullImages(
      "pull the Cinder images",
      images,
      hint = "the Image(...) in cinderContainer in prod_cinder_cluster.scala",
      timeout = 2400
    ).after(podman, mirror)

    val logDirectory = directory(logDir)
    val stateDirectory = directory(stateDir)

    val svcs = serviceNames.zip(cinderServices).map { (name, c) =>
      val dir = s"$confRoot/$name"
      val unitService = service(c.unitName)
      val dirRes = directory(dir, mode = "0755")
      val conf = secretFile(
        s"$dir/cinder.conf",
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
        case "cinder-api" =>
          command(
            "write the Apache vhost and the API's Kolla config.json",
            kollaApiScript(dir, ip),
            unless = kollaApiCurrent(ip),
            timeout = 180
          ).after(pulled, dirRes, logDirectory).notifies(unitService)
        case "cinder-scheduler" =>
          file(
            s"$dir/config.json",
            schedulerConfigJson,
            mode = "0644",
            owner = "root",
            group = "root"
          ).after(dirRes).notifies(unitService)
        case "cinder-backup" =>
          file(
            s"$dir/config.json",
            backupConfigJson,
            mode = "0644",
            owner = "root",
            group = "root"
          ).after(dirRes).notifies(unitService)
        case _ =>
          file(
            s"$dir/config.json",
            volumeConfigJson,
            mode = "0644",
            owner = "root",
            group = "root"
          ).after(dirRes).notifies(unitService)
      // The volume service also gets the Ceph client config and its keyring; the backup service
      // those and the keyring of the backup user.
      val ceph: List[ApplyResource] =
        if name == "cinder-volume" || name == "cinder-backup" then
          List(
            file(
              s"$dir/ceph.conf",
              cephConf,
              mode = "0644",
              owner = "root",
              group = "root"
            ).after(dirRes).notifies(unitService),
            secretFile(
              s"$dir/ceph.client.${ProdSite.cephCinderUser}.keyring",
              Secret(cephKeyring), // the cephx key
              mode = "0640",
              owner = "root",
              group = "root"
            ).after(dirRes).notifies(unitService)
          ) ++ (
            if name == "cinder-backup" then
              List(
                secretFile(
                  s"$dir/ceph.client.${ProdSite.cephBackupUser}.keyring",
                  Secret(backupKeyring), // the backup user's cephx key
                  mode = "0640",
                  owner = "root",
                  group = "root"
                ).after(dirRes).notifies(unitService)
              )
            else Nil
          )
        else Nil
      val unitFile = file(
        c.unitPath,
        c.render,
        mode = "0644",
        owner = "root",
        group = "root"
      ).notifies(unitService)
      Svc(
        unitService,
        List(dirRes, conf, kollaCa, kollaJson) ++ ceph :+ unitFile,
        List(conf, kollaCa, kollaJson, unitFile) ++ ceph,
        conf
      )
    }
    val apiConf = svcs.head.conf
    val apiCa = svcs.head.resources(2) // the API directory's copy of the CA

    // One writer: the database sync and the registration in Keystone, before the units start.
    val writer: List[ApplyResource] =
      if target.name == initNode then
        val dbSync = command(
          "cinder-manage db sync",
          dbSyncWithStamp,
          unless = dbCurrent,
          timeout = 600
        ).after(pulled, apiConf, logDirectory, stateDirectory)
        val registered = keystoneEntries(
          "register Cinder in Keystone",
          "cinder",
          cinderPassword,
          List(KeystoneService("cinderv3", "volumev3", endpoint)),
          ksUrl,
          adminPassword,
          caCert
        ).after(apiCa)
        List(dbSync, registered)
      else Nil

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
    // Cinder answers with a version document (HTTP 200 or 300) once Apache is up.
    val answering = waitForHttp(
      "cinder-api answers on its port",
      s"http://$ip:$apiPort/",
      status = List(200, 300),
      timeout = 120,
      hint = s"see 'journalctl -xeu orphera-cinder-api' and $logDir"
    ).after(running*)
    // The check that goes through Keystone and the database: all the services, all nodes.
    val reporting: List[ApplyResource] =
      if target.name == initNode then
        List(
          command(
            "the scheduler, volume and backup services of all nodes report up through the API",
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
