// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.kolla.*

// OpenStack Octavia (load balancing as a service) on the three control nodes of the prod cloud (prod0,
// prod1, prod2), Kolla images under podman, with the Amphora provider: every load balancer is a small VM that
// runs HAProxy. A declarative description (OrpheraApply). It is octavia_single_node.scala made into three
// identical nodes, in the way prod_trove_cluster.scala is trove_single_node.scala made into three; read those
// files for the long explanations.
//
//   utils/prod-octavia-secrets.sh                                 # the certificate authorities (utils/prod-build.sh does this)
//   orphera secrets generate prod/octavia/db prod/octavia/service prod/octavia/rabbit prod/octavia/heartbeat-key
//   orphera apply manifests/prod_octavia_database.scala           # the octavia database and user (prod0)
//   orphera apply manifests/prod_octavia_rabbitmq.scala           # the `octavia` vhost and user on RabbitMQ (prod0)
//   orphera apply manifests/prod_octavia_cluster.scala --check
//   orphera apply manifests/prod_octavia_cluster.scala
//   orphera apply manifests/prod_mariadb_haproxy_keepalived.scala # the VIP's port 9876
//
// Prerequisites, not checked here: the prod Galera cluster and VIP, RabbitMQ, the prod Keystone, Glance, Nova
// with compute nodes, Neutron with its Open vSwitch and DHCP agents on all three control nodes
// (prod_neutron_cluster.scala): the test boots a real VM.
//
// What it builds, on each node (four Kolla containers on the host network):
//   - octavia-api            the REST API on the node's own address, port 9876 (haproxy holds the VIP's 9876;
//                            the catalog entry is http://prod.ljalbinson.com:9876)
//   - octavia-worker         builds and changes load balancers (boots amphorae through Nova)
//   - octavia-health-manager receives the heartbeats of the amphorae (UDP 5555) and fails over
//   - octavia-housekeeping   removes spare and deleted amphorae, rotates certificates
// All four read one octavia.conf (the node's own addresses differ). Several workers, health managers and
// housekeepers can run side by side: they share the database and the message bus.
//
// What it makes outside the containers, all in project `service` (made on prod0 only; the network, the groups,
// the flavor and the image are typed resources):
//   - the network lb-mgmt-net (VXLAN) with the subnet PROD_OCTAVIA_NET_CIDR (config/prod-site.env; DHCP on, the
//     amphorae's addresses from a pool above the health managers' fixed addresses). Every amphora has one port
//     on it, and the controllers reach the amphora agent (TCP 9443) there.
//   - the security groups lb-mgmt-sec-grp (TCP 9443, ICMP in) for the amphorae and lb-health-mgr-sec-grp
//     (UDP 5555, ICMP in) for the health managers' ports
//   - the Nova flavor `orphera.amphora` (id orphera-amphora; 1 vCPU, 1024 MB, 5 GB)
//   - the amphora image: the Octavia project's TEST image (haproxy on Ubuntu noble, ~360 MB) is downloaded from
//     tarballs.opendev.org on prod0 and uploaded to Glance as `amphora-x64-haproxy-test`, public, with the tag
//     `amphora` (Octavia finds the image by that tag). It is for tests; build your own with diskimage-builder
//     for anything else. If prod0 cannot reach opendev.org, put the file at /var/lib/orphera/octavia/amphora.qcow2
//     on prod0 and run again.
// And on every node:
//   - a Neutron port on lb-mgmt-net (name octavia-hm-prodN, bound to that host) with a FIXED address
//     (PROD_OCTAVIA_HM_NODES of config/prod-site.env). The unit orphera-octavia-hm-port.service plugs it into
//     br-int as the internal port `o-hm0` with the port's MAC and address, which is how the containers (host
//     network) reach the amphorae and the amphorae reach the node's health manager. The health manager binds to
//     that address. The addresses are fixed so that every node's octavia.conf can list all three health managers
//     (controller_ip_port_list: each amphora sends its heartbeat to all of them) before any port exists.
//   - the certificates, the same on all three nodes: a server CA and a client CA and the controllers' client
//     certificate, made once by utils/prod-octavia-secrets.sh and held in the secret store (prod/octavia/*).
//     The amphorae trust the client CA for the controllers; the controllers trust the server CA for the
//     amphorae. An amphora made by one node is managed by another after a failover only because they share these.
//
// What it adds to Keystone (`keystoneEntries`, prod0): user `octavia` in project `service` with the admin role;
// the roles load-balancer_admin, _member, _observer, _global_observer and _quota_admin; the service `octavia` of
// type `load-balancer` with the endpoint http://prod.ljalbinson.com:9876.
//
// What differs from the single node:
//   - The database sync, the registration in Keystone, the network, groups, flavor and image, and the load
//     balancer test run on prod0 only (one writer; the nodes are applied at the same moment). The other nodes wait
//     until the `octavia` service user can get a token and prod0 has marked the database as synced, and make their
//     own port once the network and groups exist.
//   - Messages go through the three RabbitMQ nodes (quorum queues).
//   - Each node's octavia.conf names its own API and health-manager addresses; the rest is the same on all of them.
//   - The load balancers have the topology SINGLE (one amphora each), as in the lab. The controllers are highly
//     available; a load balancer is not, until the topology is changed to ACTIVE_STANDBY.
//
// How it stays idempotent: as in the lab (stamps and read-only checks), see octavia_single_node.scala. The load
// balancer test (an amphora is booted: several minutes) is made again only when its stamp changes. Delete
// /var/lib/orphera/octavia/cycle.stamp on prod0 to have the next run make one.
object prod_octavia_cluster extends OrpheraApply:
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
    def octaviaPort: Int = port("PROD_PORT_OCTAVIA")
    def hmPort: Int = port("PROD_PORT_OCTAVIA_HM")
    def rabbitPort: Int = port("PROD_PORT_RABBIT")
    private def port(key: String): Int = site.int(key, 1, 65535)
    def controlNodes: List[(String, String)] = site.nodes("PROD_CONTROL_NODES")
    def controlNames: List[String] = controlNodes.map(_._1)
    def hmNodes: List[(String, String)] = site.nodes("PROD_OCTAVIA_HM_NODES")
    def netCidr: String = site.str("PROD_OCTAVIA_NET_CIDR")
    def poolStart: String = site.str("PROD_OCTAVIA_POOL_START")
    def poolEnd: String = site.str("PROD_OCTAVIA_POOL_END")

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
  private val apiPort = ProdSite.octaviaPort

  // The health-manager address of every control node on the amphora network.
  private val hmIps: Map[String, String] = ProdSite.hmNodes.toMap
  require(
    members.forall((n, _) => hmIps.contains(n)),
    s"PROD_OCTAVIA_HM_NODES in prod-site.env has no address for every control node (${members.map(_._1).mkString(" ")})"
  )
  require(
    hmIps.values.toSet.size == hmIps.size,
    "PROD_OCTAVIA_HM_NODES in prod-site.env gives two nodes the same address"
  )

  private val vip = ProdSite.vip
  private val vipName = ProdSite.vipName
  // The catalog entry: through haproxy on the VIP.
  private val octaviaUrl = s"http://$vipName:$apiPort"
  private val ksUrl = ProdSite.keystoneUrl

  // Keep in step with the other prod manifests.
  private val registry = ProdSite.kollaRegistry
  private val cacheHostPort = ProdSite.kollaCache

  // The `octavia` vhost and user of prod_octavia_rabbitmq.scala, on all three nodes.
  private val rabbitUser = "octavia"
  private val rabbitVhost = "octavia"
  private val rabbitPassword = Secrets.secret("prod/octavia/rabbit")
  private val rabbitHosts: String = members
    .map((_, ip) =>
      s"$rabbitUser:${rabbitPassword.reveal}@$ip:${ProdSite.rabbitPort}"
    )
    .mkString(",")
  private val transportUrl = s"rabbit://$rabbitHosts/$rabbitVhost"

  private val adminPassword = Secrets.secret("prod/keystone/admin")
  private val dbName = "octavia"
  private val dbUser = "octavia"
  private val dbPassword = Secrets.secret("prod/octavia/db")
  private val octaviaPassword = Secrets.secret("prod/octavia/service")
  private val caPassphrase = Secrets.secret("prod/octavia/ca-passphrase")
  private val heartbeatKey = Secrets.secret("prod/octavia/heartbeat-key")

  // The shared certificates (utils/prod-octavia-secrets.sh): a PEM file is held as one line with a literal
  // \n. A name that was never stored would be made up as a random password by the store, so the text is
  // checked.
  private def stored(name: String): Secret =
    val text = Secrets.get(name).replace("\\n", "\n")
    require(
      text.startsWith("-----BEGIN "),
      s"secret $name is not what utils/prod-octavia-secrets.sh stores: run it first"
    )
    Secret(text)
  private val certSecrets: Map[String, Secret] = Map(
    "server_ca.key.pem" -> stored("prod/octavia/server-ca-key"),
    "server_ca.cert.pem" -> stored("prod/octavia/server-ca-crt"),
    "client_ca.cert.pem" -> stored("prod/octavia/client-ca-crt"),
    "client.cert-and-key.pem" -> stored("prod/octavia/client-pem")
  )

  private val amphoraImageUrl =
    "https://tarballs.opendev.org/openstack/octavia/test-images/test-only-amphora-x64-haproxy-ubuntu-noble.qcow2"
  private val amphoraFlavorId = "orphera-amphora"

  private val confRoot = "/etc/kolla"
  private val srcDir = "/etc/kolla/octavia"
  private val certDir = "/etc/kolla/octavia/certs"
  private val logDir = "/var/log/kolla/octavia"
  private val stateDir = "/var/lib/orphera/octavia"
  private val dataDir = "/var/lib/orphera/octavia/data"
  private val caDir = "/etc/kolla/octavia-ca"
  private val caCert = s"$caDir/ca.crt"
  private val hmUnit = "orphera-octavia-hm-port.service"
  private val helperPath = "/usr/local/sbin/orphera-octavia-api"
  private val initIp =
    members.collectFirst { case (`initNode`, ip) => ip }.getOrElse("")

  // The four containers as data (orchestrator/.../kolla/Container.scala, checked by ContainerCheck). They start
  // after the unit that plugs the health-manager port into br-int, because the health manager binds to its
  // address and the worker reaches the amphorae through it. Defined after the directory vals, which they read;
  // a val used before its definition is null in an object.
  private def octaviaContainer(service: String): Container =
    Container(
      name = ContainerName(service),
      image = Image(service, Release.R2025_1, Base.UbuntuNoble, registry),
      mounts = List(
        Mount(s"$confRoot/$service", "/var/lib/kolla/config_files"),
        Mount(logDir, "/var/log/kolla/octavia", Access.ReadWrite),
        Mount(dataDir, "/var/lib/octavia", Access.ReadWrite)
      ),
      env = List("KOLLA_CONFIG_STRATEGY" -> "COPY_ALWAYS"),
      description =
        Some("Octavia (" + service + ") for the prod cloud managed by Orphera"),
      after = List(hmUnit, "orphera-rabbitmq.service"),
      wants = List(hmUnit)
    )
  // Housekeeping, worker and health manager first, the API last.
  private val octaviaServices: List[Container] =
    List(
      "octavia-housekeeping",
      "octavia-worker",
      "octavia-health-manager",
      "octavia-api"
    ).map(octaviaContainer)

  private val apiImage =
    Image("octavia-api", Release.R2025_1, Base.UbuntuNoble, registry).ref

  private val hostPackages =
    List(
      "podman",
      "openssl",
      "curl",
      "ca-certificates",
      "python3",
      "iproute2",
      "openvswitch-switch"
    )

  // Plain text with @@NAME@@ markers; fill() replaces the directory markers, so shell `$` needs no escape.
  private def fill(s: String): String =
    s.replace("@@CONF@@", confRoot)
      .replace("@@SRC@@", srcDir)
      .replace("@@CERTS@@", certDir)
      .replace("@@LOG@@", logDir)
      .replace("@@STATE@@", stateDir)
      .replace("@@DATA@@", dataDir)
      .replace("@@CA@@", caDir)
      .replace("@@HELPER@@", helperPath)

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

  private val images = octaviaServices.map(_.image.ref)

  // Every command the units and the database step run must exist in its image.
  private val imageCheckScript: String =
    val checks = octaviaServices
      .map { c =>
        val cmd = c.name.value
        s"""if ! podman run --rm --entrypoint sh ${c.image.ref} -c 'command -v $cmd >/dev/null'; then
           |  echo "$cmd not found in ${c.image.ref}" >&2
           |  exit 1
           |fi""".stripMargin
      }
      .mkString("\n")
    s"""$checks
       |if ! podman run --rm --entrypoint sh $apiImage -c 'command -v octavia-db-manage >/dev/null'; then
       |  echo "octavia-db-manage not found in $apiImage" >&2
       |  exit 1
       |fi
       |echo "the Octavia commands are in the images"""".stripMargin

  private val imageCheckOk = s"( $imageCheckScript ) >/dev/null 2>&1"

  // ---- the health-manager port ----------------------------------------

  private val hmPortScript: String =
    fill("""#!/bin/sh
      |# Managed by Orphera (prod_octavia_cluster.scala). Plugs the Neutron port of this node on lb-mgmt-net into
      |# br-int as o-hm0. Repeatable.
      |set -e
      |. @@STATE@@/ids.env
      |for i in $(seq 1 60); do
      |  if ovs-vsctl br-exists br-int; then break; fi
      |  sleep 2
      |done
      |ovs-vsctl br-exists br-int
      |# An o-hm0 left from an earlier install carries another port's iface-id, and the Open vSwitch agent does not
      |# notice an iface-id that changes on a live interface. Make it again so the agent sees a new port.
      |if ovs-vsctl list-ports br-int | grep -qx o-hm0 && [ "$(ovs-vsctl get Interface o-hm0 external_ids:iface-id 2>/dev/null | tr -d '"')" != "$HM_PORT_ID" ]; then
      |  ovs-vsctl --if-exists del-port br-int o-hm0
      |fi
      |ovs-vsctl --may-exist add-port br-int o-hm0 -- set Interface o-hm0 type=internal -- set Interface o-hm0 external-ids:iface-status=active -- set Interface o-hm0 external-ids:attached-mac=$HM_MAC -- set Interface o-hm0 external-ids:iface-id=$HM_PORT_ID -- set Interface o-hm0 external-ids:skip_cleanup=true
      |ip link set dev o-hm0 address $HM_MAC
      |ip link set dev o-hm0 mtu $HM_MTU
      |ip addr flush dev o-hm0
      |ip addr add $HM_IP/$HM_PREFIX dev o-hm0
      |ip link set dev o-hm0 up
      |sysctl -qw net.ipv4.conf.o-hm0.rp_filter=0 || true
      |echo "o-hm0 is $HM_IP/$HM_PREFIX ($HM_MAC) on br-int"
      |""".stripMargin)

  private val hmUnitText =
    """# Managed by Orphera (prod_octavia_cluster.scala)
      |[Unit]
      |Description=Octavia health manager port o-hm0 on br-int (Orphera)
      |After=network-online.target openvswitch-switch.service orphera-neutron-openvswitch-agent.service
      |Wants=openvswitch-switch.service
      |
      |[Service]
      |Type=oneshot
      |RemainAfterExit=yes
      |ExecStart=/usr/local/sbin/orphera-octavia-hm-port
      |
      |[Install]
      |WantedBy=multi-user.target
      |""".stripMargin

  private val hmStartScript =
    """set -e
      |systemctl daemon-reload
      |systemctl enable orphera-octavia-hm-port.service
      |/usr/local/sbin/orphera-octavia-hm-port
      |systemctl start orphera-octavia-hm-port.service
      |ip -4 -o addr show dev o-hm0""".stripMargin

  // The plug-in script and unit are kept with a stamp, so that a change is plugged in again.
  private val hmStamp = Resource.sha256(hmPortScript + hmUnitText)
  private val hmStampFile = s"$stateDir/hm.stamp"
  private val hmPlugScript =
    s"""$hmStartScript
       |echo $hmStamp > $hmStampFile""".stripMargin
  // True when o-hm0 is on br-int with the address and MAC in ids.env, the unit is enabled and active, and the
  // stamp is the one the last plug-in made.
  private val hmPlugged =
    fill(
      s"""[ "$$(cat $hmStampFile 2>/dev/null)" = "$hmStamp" ] && . @@STATE@@/ids.env && ip -4 -o addr show dev o-hm0 2>/dev/null | grep -q " $$HM_IP/$$HM_PREFIX " && [ "$$(cat /sys/class/net/o-hm0/address 2>/dev/null)" = "$$HM_MAC" ] && ovs-vsctl list-ports br-int 2>/dev/null | grep -qx o-hm0 && systemctl is-enabled --quiet $hmUnit && systemctl is-active --quiet $hmUnit"""
    )

  private val hmPort = ProdSite.hmPort
  // Every health manager: each amphora sends its heartbeat to all of them.
  private val controllers: String =
    members.map((n, _) => s"${hmIps(n)}:$hmPort").mkString(",")

  // ---- octavia.conf ----------------------------------------------------

  // Written with markers that the next task fills from ids.env (the helper's `plumbing` makes the network, the
  // security group and the port, whose ids are not known when this file is built).
  private def octaviaConfTemplate(ip: String, hmIp: String): String =
    s"""# Managed by Orphera (prod_octavia_cluster.scala)
       |[DEFAULT]
       |transport_url = $transportUrl
       |log_dir = /var/log/kolla/octavia
       |use_stderr = true
       |
       |[api_settings]
       |bind_host = $ip
       |bind_port = $apiPort
       |auth_strategy = keystone
       |api_base_uri = $octaviaUrl
       |
       |[database]
       |connection = mysql+pymysql://$dbUser:${dbPassword.reveal}@$vip:${ProdSite.mysqlPort}/$dbName
       |
       |[health_manager]
       |bind_ip = $hmIp
       |bind_port = $hmPort
       |controller_ip_port_list = $controllers
       |heartbeat_key = ${heartbeatKey.reveal}
       |
       |[keystone_authtoken]
       |www_authenticate_uri = $ksUrl
       |auth_url = $ksUrl
       |auth_type = password
       |project_domain_name = Default
       |user_domain_name = Default
       |project_name = service
       |username = octavia
       |password = ${octaviaPassword.reveal}
       |cafile = /etc/octavia/ssl/ca.crt
       |
       |[service_auth]
       |auth_url = $ksUrl/v3
       |auth_type = password
       |project_domain_name = Default
       |user_domain_name = Default
       |project_name = service
       |username = octavia
       |password = ${octaviaPassword.reveal}
       |cafile = /etc/octavia/ssl/ca.crt
       |region_name = RegionOne
       |
       |[nova]
       |cafile = /etc/octavia/ssl/ca.crt
       |region_name = RegionOne
       |
       |[neutron]
       |cafile = /etc/octavia/ssl/ca.crt
       |region_name = RegionOne
       |
       |[glance]
       |cafile = /etc/octavia/ssl/ca.crt
       |region_name = RegionOne
       |
       |[certificates]
       |cert_generator = local_cert_generator
       |ca_certificate = /etc/octavia/certs/server_ca.cert.pem
       |ca_private_key = /etc/octavia/certs/server_ca.key.pem
       |ca_private_key_passphrase = ${caPassphrase.reveal}
       |
       |[haproxy_amphora]
       |server_ca = /etc/octavia/certs/server_ca.cert.pem
       |client_cert = /etc/octavia/certs/client.cert-and-key.pem
       |
       |[controller_worker]
       |amp_image_tag = amphora
       |amp_flavor_id = $amphoraFlavorId
       |amp_boot_network_list = @@AMP_NET_ID@@
       |amp_secgroup_list = @@AMP_SG_ID@@
       |client_ca = /etc/octavia/certs/client_ca.cert.pem
       |network_driver = allowed_address_pairs_driver
       |compute_driver = compute_nova_driver
       |amphora_driver = amphora_haproxy_rest_driver
       |loadbalancer_topology = SINGLE
       |
       |[oslo_messaging_rabbit]
       |rabbit_quorum_queue = true
       |
       |[oslo_messaging]
       |topic = octavia_prov
       |
       |[oslo_concurrency]
       |lock_path = /var/lib/octavia/tmp
       |""".stripMargin

  private val renderConfScript =
    fill(
      """set -e
        |. @@STATE@@/ids.env
        |sed -e "s|@@AMP_NET_ID@@|$AMP_NET_ID|g" -e "s|@@AMP_SG_ID@@|$AMP_SG_ID|g" @@SRC@@/octavia.conf.in > @@SRC@@/octavia.conf.new
        |if grep -q '@@' @@SRC@@/octavia.conf.new; then
        |  echo "octavia.conf still has unfilled markers" >&2
        |  exit 1
        |fi
        |chmod 600 @@SRC@@/octavia.conf.new
        |mv @@SRC@@/octavia.conf.new @@SRC@@/octavia.conf
        |echo "octavia.conf written (amphora network $AMP_NET_ID)"""".stripMargin
    )

  // Current when filling in the template from ids.env gives the installed octavia.conf.
  private val renderCurrent =
    fill(
      """. @@STATE@@/ids.env && T=$(mktemp) && sed -e "s|@@AMP_NET_ID@@|$AMP_NET_ID|g" -e "s|@@AMP_SG_ID@@|$AMP_SG_ID|g" @@SRC@@/octavia.conf.in > $T && cmp -s $T @@SRC@@/octavia.conf; R=$?; rm -f $T; exit $R"""
    )

  // The files every service's config.json copies in, and the ownership it sets. The command is the service's
  // own name.
  private def configJson(service: String): String =
    s"""{"command": "$service --config-file /etc/octavia/octavia.conf", "config_files": [
       |  {"source": "/var/lib/kolla/config_files/octavia.conf", "dest": "/etc/octavia/octavia.conf", "owner": "octavia", "perm": "0600"},
       |  {"source": "/var/lib/kolla/config_files/ca.crt", "dest": "/etc/octavia/ssl/ca.crt", "owner": "octavia", "perm": "0644"},
       |  {"source": "/var/lib/kolla/config_files/server_ca.key.pem", "dest": "/etc/octavia/certs/server_ca.key.pem", "owner": "octavia", "perm": "0600"},
       |  {"source": "/var/lib/kolla/config_files/server_ca.cert.pem", "dest": "/etc/octavia/certs/server_ca.cert.pem", "owner": "octavia", "perm": "0644"},
       |  {"source": "/var/lib/kolla/config_files/client_ca.cert.pem", "dest": "/etc/octavia/certs/client_ca.cert.pem", "owner": "octavia", "perm": "0644"},
       |  {"source": "/var/lib/kolla/config_files/client.cert-and-key.pem", "dest": "/etc/octavia/certs/client.cert-and-key.pem", "owner": "octavia", "perm": "0600"}
       |], "permissions": [
       |  {"path": "/var/log/kolla/octavia", "owner": "octavia:kolla", "recurse": true},
       |  {"path": "/var/lib/octavia", "owner": "octavia:octavia", "recurse": true}
       |]}
       |""".stripMargin

  // The certificate files every container gets, with their modes.
  private val certFiles = List(
    "server_ca.key.pem",
    "server_ca.cert.pem",
    "client_ca.cert.pem",
    "client.cert-and-key.pem"
  )
  private def certMode(file: String): String =
    if file.endsWith(".key.pem") || file.endsWith("cert-and-key.pem") then
      "0600"
    else "0644"

  // octavia-db-manage runs in a one-off container with octavia.conf bind-mounted (entrypoint overridden, so
  // kolla_set_configs does not run).
  // octavia-db-manage runs in a one-off container with a copy of octavia.conf bind-mounted (entrypoint
  // overridden, so kolla_set_configs does not run). The sync connects to prod0's own MariaDB, not through the
  // VIP: a sync cut when haproxy closes the sessions of the write backend (the health check of the node failing
  // for seconds during an ALTER TABLE) leaves the database half migrated. The copy is made for the one run.
  private val dbSyncScript =
    fill(
      s"""set -e
         |conf=@@STATE@@/octavia-sync.conf
         |trap 'rm -f "$$conf"' EXIT
         |(umask 077; sed 's#@$vip:#@$initIp:#' @@SRC@@/octavia.conf > "$$conf")
         |podman run --rm --network host --user root --entrypoint octavia-db-manage -v "$$conf":/etc/octavia/octavia.conf:ro,z -v @@LOG@@:/var/log/kolla/octavia:z $apiImage --config-file /etc/octavia/octavia.conf upgrade head
         |echo "octavia database synced"""".stripMargin
    )

  // Runs a Python snippet in the octavia-api image, with its own interpreter (the one named on the first line of
  // octavia-db-manage), which has pymysql. `body` is indented lines inside a `try`; the connection is `c`. Exit 0
  // when the snippet ends normally, 1 on any error.
  private def dbProbe(body: String): String =
    s"""podman run --rm -i --network host --entrypoint sh $apiImage -c 'exec $$(head -1 "$$(command -v octavia-db-manage)" | sed "s/^#!//") -' >/dev/null 2>&1 <<'PYEOF'
       |import sys, pymysql
       |try:
       |    c = pymysql.connect(host='$vip', port=${ProdSite.mysqlPort}, user='$dbUser', password='${dbPassword.reveal}', database='$dbName')
       |$body
       |except Exception:
       |    sys.exit(1)
       |PYEOF""".stripMargin

  private val dbStamp =
    Resource.sha256(dbSyncScript + octaviaConfTemplate("", ""))
  // True when prod0 has finished the sync that has this stamp: the table `orphera_octavia_synced` holds it. (The
  // tables themselves say little: `load_balancer` exists after an early migration step, so a node that waited
  // for it started against a database that was still being migrated.)
  private val dbInState =
    dbProbe(
      s"""    assert c.cursor().execute("SELECT 1 FROM orphera_octavia_synced WHERE stamp='$dbStamp'") == 1"""
    )
  // Written by prod0 after the sync has succeeded, as the octavia user, through the VIP.
  private val dbMark =
    dbProbe(
      s"""    cur = c.cursor()
         |    cur.execute('CREATE TABLE IF NOT EXISTS orphera_octavia_synced (stamp VARCHAR(64) NOT NULL)')
         |    cur.execute('DELETE FROM orphera_octavia_synced')
         |    cur.execute("INSERT INTO orphera_octavia_synced (stamp) VALUES ('$dbStamp')")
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

  // ---- the amphora image ---------------------------------------------------

  // A step that runs for minutes with no output can lose its connection to the agent, so the download and the
  // upload each print a line every 20 seconds while they work.
  private val heartbeat =
    """heartbeat() { "$@" & P=$!; while kill -0 $P 2>/dev/null; do sleep 20; echo "still working ($(date +%H:%M:%S))"; done; wait $P; }"""

  private val amphoraFile = s"$stateDir/amphora.qcow2"
  private val amphoraImageName = "amphora-x64-haproxy-test"

  // ---- the helper ----------------------------------------------------------

  private val apiHelperPython =
    """#!/usr/bin/python3
import json, os, re, subprocess, shutil, ssl, sys, tempfile, time, urllib.request, urllib.error

KS = '@@KS@@/v3'
OCTAVIA = '@@OCTAVIA@@'
NODE = '@@NODE@@'
HM_IP = '@@HMIP@@'
WRITER = '@@WRITER@@' == 'yes'
ADMIN_PW = '@@ADMINPW@@'
CTX = ssl.create_default_context(cafile='@@CAFILE@@')
STATE = '@@STATE@@'
MGMT_NET = 'lb-mgmt-net'
MGMT_SUBNET = 'lb-mgmt-subnet'
MGMT_CIDR = '@@CIDR@@'
MGMT_POOL = ('@@POOLSTART@@', '@@POOLEND@@')
MGMT_SG = 'lb-mgmt-sec-grp'
HM_SG = 'lb-health-mgr-sec-grp'
HM_PORT = 'octavia-hm-' + NODE
FLAVOR_ID = '@@FLAVORID@@'
IMAGE_TAG = 'amphora'


def call(method, url, body=None, token=None, timeout=60):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header('Content-Type', 'application/json')
    if token:
        req.add_header('X-Auth-Token', token)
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


def admin():
    token, parsed = get_token('admin', ADMIN_PW, 'admin')
    return token, parsed


def endpoint(parsed, svc_type):
    for c in parsed['token']['catalog']:
        if c['type'] == svc_type:
            for e in c['endpoints']:
                if e['interface'] == 'public':
                    return e['url'].rstrip('/')
    die('no %s service in the catalog' % svc_type)


def versioned(url, suffix):
    return url if url.endswith(suffix) else url + suffix


def find(token, path, key):
    status, parsed, _ = call('GET', KS + path, token=token)
    items = parsed.get(key, [])
    return items[0] if items else None


def catalog():
    _, p = admin()
    print('catalog types: ' + ' '.join(sorted(c['type'] for c in p['token']['catalog'])))


class Clients(object):
    def __init__(self):
        self.token, parsed = admin()
        self.neutron = versioned(endpoint(parsed, 'network'), '/v2.0')
        self.nova = versioned(endpoint(parsed, 'compute'), '/v2.1')
        self.glance = versioned(endpoint(parsed, 'image'), '/v2')

    def n(self, method, path, body=None):
        return call(method, self.neutron + path, body, self.token)

    def c(self, method, path, body=None):
        return call(method, self.nova + path, body, self.token)

    def g(self, method, path, body=None):
        return call(method, self.glance + path, body, self.token)

    def o(self, method, path, body=None):
        return call(method, OCTAVIA + '/v2' + path, body, self.token)


def service_project(cl):
    p = find(cl.token, '/projects?name=service', 'projects')
    if p is None:
        die('project service not found')
    return p['id']


def first(cl, path, key, what):
    s, p, _ = cl.n('GET', path)
    if s != 200:
        die('%s lookup failed: HTTP %s %s' % (what, s, p))
    items = p.get(key, [])
    return items[0] if items else None


def ovs_host(cl):
    s, p, _ = cl.n('GET', '/agents?binary=neutron-openvswitch-agent')
    if s != 200:
        die('agent list failed: HTTP %s %s' % (s, p))
    for a in p.get('agents', []):
        if a.get('host', '').split('.')[0] == NODE:
            if not a.get('alive'):
                die('the Open vSwitch agent on %s is not alive' % a.get('host'))
            return a['host']
    die('no Open vSwitch agent for %s (prod_neutron_cluster.scala)' % NODE)


def wait_base():
    # The writer node makes the network, the groups and the flavor; the other nodes wait for them (up to 15 min).
    if WRITER:
        return
    end = time.time() + 900
    while time.time() < end:
        try:
            cl = Clients()
            pid = service_project(cl)
            net = first(cl, '/networks?name=%s&project_id=%s' % (MGMT_NET, pid), 'networks', 'network')
            if (net is not None and net.get('provider:network_type') == 'vxlan'
                    and first(cl, '/subnets?network_id=' + net['id'], 'subnets', 'subnet') is not None
                    and sg_ok(cl, pid, MGMT_SG, [('tcp', 9443), ('icmp', None)]) is not None
                    and sg_ok(cl, pid, HM_SG, [('udp', 5555), ('icmp', None)]) is not None
                    and cl.c('GET', '/flavors/' + FLAVOR_ID)[0] == 200):
                return
        except SystemExit:
            pass
        time.sleep(5)
    die('the amphora network, security groups or flavor do not exist after 15 min: the writer node has not made them (see its apply)')


# Every load balancer is a virtual machine (two with the topology ACTIVE_STANDBY), a security group and some ports in the
# project service, so the quotas of that project limit the load balancers of the whole cloud: the defaults (10 security
# groups, 10 servers) allow about 7. These allow 100 load balancers of two amphorae each. The writer node sets them (only
# upwards: a larger limit, or -1, is left as it is) and plumbing-ok checks them. (neutron or nova, path, key, wanted)
SERVICE_QUOTAS = (
    ('neutron', '/quotas/', 'quota', {'security_group': 200, 'security_group_rule': 4000, 'port': 1000}),
    ('nova', '/os-quota-sets/', 'quota_set', {'instances': 200, 'cores': 200, 'ram': 204800}),
)


def quota_calls(cl, which):
    return cl.n if which == 'neutron' else cl.c


def quotas_short(cl, pid):
    # What the quotas of the project service lack: ['neutron security_group is 10, wanted 200', ...]
    short = []
    for which, path, key, want in SERVICE_QUOTAS:
        s, p, _ = quota_calls(cl, which)('GET', path + pid)
        if s != 200:
            die('the %s quotas of the project service: HTTP %s %s' % (which, s, p))
        have = p.get(key, {})
        for name, value in sorted(want.items()):
            limit = have.get(name)
            if limit is None or (limit != -1 and limit < value):
                short.append('%s %s is %s, wanted %s' % (which, name, limit, value))
    return short


def ensure_quotas(cl, pid):
    for which, path, key, want in SERVICE_QUOTAS:
        s, p, _ = quota_calls(cl, which)('GET', path + pid)
        if s != 200:
            die('the %s quotas of the project service: HTTP %s %s' % (which, s, p))
        have = p.get(key, {})
        change = {n: v for n, v in want.items() if have.get(n) is None or (have[n] != -1 and have[n] < v)}
        if change:
            s, p, _ = quota_calls(cl, which)('PUT', path + pid, {key: change})
            if s != 200:
                die('setting the %s quotas of the project service failed: HTTP %s %s' % (which, s, p))
            print('quotas of the project service (%s): %s' % (which, ', '.join('%s %s' % (n, v) for n, v in sorted(change.items()))))


def plumbing():
    wait_base()
    cl = Clients()
    pid = service_project(cl)
    # The network, its subnet, the two security groups and the flavor are made by the description
    # (openstackNetwork, openstackSecurityGroup, openstackFlavor) before this runs; here they are looked up.
    net = first(cl, '/networks?name=%s&project_id=%s' % (MGMT_NET, pid), 'networks', 'network')
    if net is None:
        die('network %s not found: the description makes it before the plumbing' % MGMT_NET)
    if net.get('provider:network_type') != 'vxlan':
        die('%s is %s, expected vxlan' % (MGMT_NET, net.get('provider:network_type')))
    sub = first(cl, '/subnets?network_id=' + net['id'], 'subnets', 'subnet')
    if sub is None:
        die('the subnet of %s is missing' % MGMT_NET)
    mgmt_sg = sg_ok(cl, pid, MGMT_SG, [('tcp', 9443), ('icmp', None)])
    hm_sg = sg_ok(cl, pid, HM_SG, [('udp', 5555), ('icmp', None)])
    if mgmt_sg is None or hm_sg is None:
        die('a security group or one of its rules is missing: the description makes them before the plumbing')
    s, _, _ = cl.c('GET', '/flavors/' + FLAVOR_ID)
    if s != 200:
        die('flavor %s is missing (HTTP %s): the description makes it before the plumbing' % (FLAVOR_ID, s))
    if WRITER:
        ensure_quotas(cl, pid)
    host = ovs_host(cl)
    port = first(cl, '/ports?name=%s&network_id=%s' % (HM_PORT, net['id']), 'ports', 'port')
    if port is None:
        body = {'port': {'name': HM_PORT, 'network_id': net['id'], 'project_id': pid, 'device_owner': 'Octavia:health-mgr', 'device_id': HM_PORT, 'binding:host_id': host, 'security_groups': [hm_sg], 'fixed_ips': [{'subnet_id': sub['id'], 'ip_address': HM_IP}]}}
        s, p, _ = cl.n('POST', '/ports', body)
        if s != 201:
            die('creating port %s failed: HTTP %s %s' % (HM_PORT, s, p))
        port = p['port']
    elif port.get('binding:host_id') != host or port.get('binding:vif_type') == 'binding_failed' or port.get('security_groups') != [hm_sg]:
        s, p, _ = cl.n('PUT', '/ports/' + port['id'], {'port': {'binding:host_id': host, 'security_groups': [hm_sg]}})
        if s != 200:
            die('updating port %s failed: HTTP %s %s' % (HM_PORT, s, p))
        port = p['port']
    ip = port['fixed_ips'][0]['ip_address']
    if ip != HM_IP:
        die('port %s has the address %s, not %s (PROD_OCTAVIA_HM_NODES): delete the port (openstack port delete) and run again' % (HM_PORT, ip, HM_IP))
    prefix = MGMT_CIDR.split('/')[1]
    os.makedirs(STATE, exist_ok=True)
    tmp = os.path.join(STATE, 'ids.env.new')
    with open(tmp, 'w') as fh:
        fh.write('AMP_NET_ID=%s\nAMP_SG_ID=%s\nHM_PORT_ID=%s\nHM_MAC=%s\nHM_IP=%s\nHM_PREFIX=%s\nHM_MTU=%s\n' % (net['id'], mgmt_sg, port['id'], port['mac_address'], ip, prefix, net.get('mtu') or 1450))
    os.replace(tmp, os.path.join(STATE, 'ids.env'))
    print('plumbing ready: network %s, security groups %s %s, flavor %s, health manager port %s %s on host %s' % (net['id'], mgmt_sg, hm_sg, FLAVOR_ID, port['id'], ip, host))


def wait_hm():
    cl = Clients()
    pid = service_project(cl)
    net = first(cl, '/networks?name=%s&project_id=%s' % (MGMT_NET, pid), 'networks', 'network')
    if net is None:
        die('network %s not found; run plumbing' % MGMT_NET)
    end = time.time() + 150
    port = None
    while time.time() < end:
        port = first(cl, '/ports?name=%s&network_id=%s' % (HM_PORT, net['id']), 'ports', 'port')
        if port is not None and port.get('status') == 'ACTIVE':
            print('health manager port %s is ACTIVE (%s)' % (port['id'], port['fixed_ips'][0]['ip_address']))
            return
        time.sleep(3)
    die('health manager port is not ACTIVE after 150 s: status %s, vif_type %s (check orphera-neutron-openvswitch-agent and ovs-vsctl show on this node)' % (port and port.get('status'), port and port.get('binding:vif_type')))


def amphora_images(cl):
    s, p, _ = cl.g('GET', '/images?tag=' + IMAGE_TAG)
    if s != 200:
        die('image list failed: HTTP %s %s' % (s, p))
    return p.get('images', [])


def providers():
    cl = Clients()
    s, p, _ = cl.o('GET', '/lbaas/providers')
    if s != 200:
        die('provider list failed: HTTP %s %s' % (s, p))
    names = [x.get('name') for x in p.get('providers', [])]
    print('providers: ' + ' '.join(names))
    if 'amphora' not in names:
        die('the amphora provider is not listed')


def wait_lb(cl, lb_id, prov, oper, seconds):
    end = time.time() + seconds
    last = {}
    while time.time() < end:
        s, p, _ = cl.o('GET', '/lbaas/loadbalancers/' + lb_id)
        if s == 200:
            last = p['loadbalancer']
            if last.get('provisioning_status') == 'ERROR':
                die('load balancer %s went to ERROR (operating %s); see orphera-octavia-worker on this node (journalctl -u orphera-octavia-worker)' % (lb_id, last.get('operating_status')))
            if last.get('provisioning_status') == prov and (oper is None or last.get('operating_status') == oper):
                return last
        time.sleep(5)
    die('load balancer %s is %s/%s after %d s, wanted %s/%s' % (lb_id, last.get('provisioning_status'), last.get('operating_status'), seconds, prov, oper))


def netns_exists(name):
    r = subprocess.run(['ip', 'netns', 'list'], capture_output=True, text=True)
    return any(line.split(' ')[0] == name for line in r.stdout.splitlines())


def lb_cycle():
    cl = Clients()
    stamp = int(time.time())
    net_id = None
    lb_id = None
    backend = None
    tmpdir = tempfile.mkdtemp(prefix='orphera-octavia-')
    try:
        s, p, _ = cl.n('POST', '/networks', {'network': {'name': 'orphera-lb-net-%d' % stamp}})
        if s != 201:
            die('network create failed: HTTP %s %s' % (s, p))
        net_id = p['network']['id']
        s, p, _ = cl.n('POST', '/subnets', {'subnet': {'network_id': net_id, 'ip_version': 4, 'cidr': '192.168.78.0/24', 'name': 'orphera-lb-subnet-%d' % stamp, 'enable_dhcp': True}})
        if s != 201:
            die('subnet create failed: HTTP %s %s' % (s, p))
        sub_id = p['subnet']['id']
        end = time.time() + 90
        dhcp_ip = None
        while time.time() < end and dhcp_ip is None:
            s, p, _ = cl.n('GET', '/ports?network_id=%s&device_owner=network:dhcp' % net_id)
            for port in p.get('ports', []):
                if port.get('fixed_ips'):
                    dhcp_ip = port['fixed_ips'][0]['ip_address']
            if dhcp_ip is None:
                time.sleep(3)
        if dhcp_ip is None:
            die('no DHCP port with an address on the test network after 90 s (is neutron-dhcp-agent running?)')
        ns = 'qdhcp-' + net_id
        end = time.time() + 90
        while time.time() < end and not netns_exists(ns):
            time.sleep(3)
        if not netns_exists(ns):
            die('namespace %s does not exist on this node after 90 s' % ns)

        s, p, _ = cl.o('POST', '/lbaas/loadbalancers', {'loadbalancer': {'name': 'orphera-test-%d' % stamp, 'vip_subnet_id': sub_id}})
        if s != 201:
            die('load balancer create failed: HTTP %s %s' % (s, p))
        lb_id = p['loadbalancer']['id']
        print('lb cycle: load balancer %s created, waiting for ACTIVE (%s)' % (lb_id, time.strftime('%H:%M:%S')), flush=True)
        lb = wait_lb(cl, lb_id, 'ACTIVE', None, 900)
        print('lb cycle: ACTIVE (%s)' % time.strftime('%H:%M:%S'), flush=True)
        vip = lb['vip_address']
        s, p, _ = cl.o('POST', '/lbaas/listeners', {'listener': {'name': 'orphera-listener', 'protocol': 'HTTP', 'protocol_port': 80, 'loadbalancer_id': lb_id}})
        if s != 201:
            die('listener create failed: HTTP %s %s' % (s, p))
        listener_id = p['listener']['id']
        wait_lb(cl, lb_id, 'ACTIVE', None, 300)
        s, p, _ = cl.o('POST', '/lbaas/pools', {'pool': {'name': 'orphera-pool', 'protocol': 'HTTP', 'lb_algorithm': 'ROUND_ROBIN', 'listener_id': listener_id}})
        if s != 201:
            die('pool create failed: HTTP %s %s' % (s, p))
        pool_id = p['pool']['id']
        wait_lb(cl, lb_id, 'ACTIVE', None, 300)
        s, p, _ = cl.o('POST', '/lbaas/pools/%s/members' % pool_id, {'member': {'address': dhcp_ip, 'protocol_port': 8080, 'subnet_id': sub_id}})
        if s != 201:
            die('member create failed: HTTP %s %s' % (s, p))
        wait_lb(cl, lb_id, 'ACTIVE', None, 300)

        print('lb cycle: listener, pool and member ACTIVE (%s)' % time.strftime('%H:%M:%S'), flush=True)
        marker = 'octavia-backend-%d' % stamp
        with open(os.path.join(tmpdir, 'index.html'), 'w') as fh:
            fh.write(marker + '\n')
        backend = subprocess.Popen(['ip', 'netns', 'exec', ns, 'python3', '-m', 'http.server', '8080', '--bind', dhcp_ip, '--directory', tmpdir], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        end = time.time() + 120
        body = ''
        while time.time() < end:
            r = subprocess.run(['ip', 'netns', 'exec', ns, 'curl', '-s', '-m', '5', 'http://%s:80/' % vip], capture_output=True, text=True)
            body = r.stdout
            if marker in body:
                break
            time.sleep(3)
        if marker not in body:
            die('the load balancer address %s did not return the backend page within 120 s (last answer: %r)' % (vip, body[:80]))
        print('lb cycle ok: load balancer %s ACTIVE, %s answered with the backend page through the amphora, then deleted' % (lb_id, vip))
    finally:
        if backend is not None:
            backend.terminate()
        if lb_id is not None:
            cl.o('DELETE', '/lbaas/loadbalancers/%s?cascade=true' % lb_id)
            end = time.time() + 300
            while time.time() < end:
                s, _, _ = cl.o('GET', '/lbaas/loadbalancers/' + lb_id)
                if s == 404:
                    break
                time.sleep(5)
        if net_id is not None:
            end = time.time() + 180
            while time.time() < end:
                s, _, _ = cl.n('DELETE', '/networks/' + net_id)
                if s in (204, 404):
                    break
                time.sleep(5)
        shutil.rmtree(tmpdir, ignore_errors=True)


def teardown():
    cl = Clients()
    pid = service_project(cl)
    s, p, _ = cl.c('GET', '/servers/detail?all_tenants=1&name=amphora-')
    for srv in p.get('servers', []) if s == 200 else []:
        if srv.get('tenant_id') == pid or srv.get('name', '').startswith('amphora-'):
            cl.c('DELETE', '/servers/' + srv['id'])
    for i in amphora_images(cl):
        cl.g('DELETE', '/images/' + i['id'])
    print('removed the Octavia amphorae and image')


def sg_ok(cl, pid, name, rules):
    sg = first(cl, '/security-groups?name=%s&project_id=%s' % (name, pid), 'security_groups', 'security group')
    if sg is None:
        return None
    have = set((r.get('direction'), r.get('protocol'), r.get('port_range_min')) for r in sg.get('security_group_rules', []))
    for proto, port in rules:
        if ('ingress', proto, port) not in have:
            return None
    return sg['id']


def plumbing_ok():
    # Exit 0 only when everything plumbing() makes is in place and ids.env says what plumbing() would write:
    # the network (vxlan) and subnet, the two security groups with their rules, the flavor, and the health
    # manager's port bound to this host. Makes no change.
    cl = Clients()
    pid = service_project(cl)
    net = first(cl, '/networks?name=%s&project_id=%s' % (MGMT_NET, pid), 'networks', 'network')
    if net is None or net.get('provider:network_type') != 'vxlan':
        die('network %s is missing or not vxlan' % MGMT_NET)
    sub = first(cl, '/subnets?network_id=' + net['id'], 'subnets', 'subnet')
    if sub is None:
        die('the subnet of %s is missing' % MGMT_NET)
    mgmt_sg = sg_ok(cl, pid, MGMT_SG, [('tcp', 9443), ('icmp', None)])
    hm_sg = sg_ok(cl, pid, HM_SG, [('udp', 5555), ('icmp', None)])
    if mgmt_sg is None or hm_sg is None:
        die('a security group or one of its rules is missing')
    s, _, _ = cl.c('GET', '/flavors/' + FLAVOR_ID)
    if s != 200:
        die('flavor %s is missing (HTTP %s)' % (FLAVOR_ID, s))
    if WRITER:
        short = quotas_short(cl, pid)
        if short:
            die('the quotas of the project service are below what load balancers need: ' + '; '.join(short))
    host = ovs_host(cl)
    port = first(cl, '/ports?name=%s&network_id=%s' % (HM_PORT, net['id']), 'ports', 'port')
    if port is None or port.get('binding:host_id') != host or port.get('binding:vif_type') == 'binding_failed' or port.get('security_groups') != [hm_sg]:
        die('the health manager port is missing, not bound to %s or in the wrong group' % host)
    ip = port['fixed_ips'][0]['ip_address']
    prefix = MGMT_CIDR.split('/')[1]
    want = 'AMP_NET_ID=%s\nAMP_SG_ID=%s\nHM_PORT_ID=%s\nHM_MAC=%s\nHM_IP=%s\nHM_PREFIX=%s\nHM_MTU=%s\n' % (net['id'], mgmt_sg, port['id'], port['mac_address'], ip, prefix, net.get('mtu') or 1450)
    try:
        have = open(os.path.join(STATE, 'ids.env')).read()
    except IOError:
        die('%s/ids.env is missing' % STATE)
    if have != want:
        die('%s/ids.env differs from the ids Neutron has' % STATE)
    print('plumbing is in place')


def hm_active():
    # Exit 0 when the health manager's port is ACTIVE. Makes no change and does not wait.
    cl = Clients()
    pid = service_project(cl)
    net = first(cl, '/networks?name=%s&project_id=%s' % (MGMT_NET, pid), 'networks', 'network')
    if net is None:
        die('network %s not found' % MGMT_NET)
    port = first(cl, '/ports?name=%s&network_id=%s' % (HM_PORT, net['id']), 'ports', 'port')
    if port is None or port.get('status') != 'ACTIVE':
        die('the health manager port is not ACTIVE')
    print('health manager port %s is ACTIVE' % port['id'])


if __name__ == '__main__':
    cmd = sys.argv[1] if len(sys.argv) > 1 else ''
    if cmd == 'catalog':
        catalog()
    elif cmd == 'plumbing':
        plumbing()
    elif cmd == 'plumbing-ok':
        plumbing_ok()
    elif cmd == 'wait-hm':
        wait_hm()
    elif cmd == 'hm-active':
        hm_active()
    elif cmd == 'providers':
        providers()
    elif cmd == 'lb-cycle':
        lb_cycle()
    elif cmd == 'teardown':
        teardown()
    else:
        die('usage: orphera-octavia-api catalog | plumbing | plumbing-ok | wait-hm | hm-active | providers | lb-cycle | teardown')
"""

  // The node's own API address is the one the helper's calls go to.
  private def helper(node: String, ip: String, writer: Boolean) =
    apiHelperPython
      .replace("@@KS@@", ksUrl)
      .replace("@@OCTAVIA@@", s"http://$ip:$apiPort")
      .replace("@@NODE@@", node)
      .replace("@@HMIP@@", hmIps(node))
      .replace("@@WRITER@@", if writer then "yes" else "no")
      .replace("@@ADMINPW@@", adminPassword.reveal)
      .replace("@@CAFILE@@", caCert)
      .replace("@@STATE@@", stateDir)
      .replace("@@FLAVORID@@", amphoraFlavorId)
      .replace("@@CIDR@@", ProdSite.netCidr)
      .replace("@@POOLSTART@@", ProdSite.poolStart)
      .replace("@@POOLEND@@", ProdSite.poolEnd)

  // The other nodes' gate: the octavia service user can get a token (prod0 registers it) and prod0 has marked
  // the database as synced.
  private val tokenOk =
    s"""curl -sf --cacert $caCert -o /dev/null -H 'Content-Type: application/json' -d '{"auth":{"identity":{"methods":["password"],"password":{"user":{"name":"octavia","domain":{"name":"Default"},"password":"${octaviaPassword.reveal}"}}},"scope":{"project":{"name":"service","domain":{"name":"Default"}}}}}' $ksUrl/v3/auth/tokens"""
  private val writerDone = s"$tokenOk && $dbInState"
  private val waitForWriter =
    s"""probe() {
       |$writerDone
       |}
       |for i in $$(seq 1 120); do probe && exit 0; sleep 5; done
       |echo "the octavia service user or the octavia tables never appeared: $initNode has not finished the database sync and registration" >&2
       |exit 1""".stripMargin

  // The amphora provider appears once the API is up and the database is in place.
  private val providersListed = s"$helperPath providers >/dev/null 2>&1"
  private val waitProviders =
    s"""for i in $$(seq 1 36); do $helperPath providers && exit 0; sleep 5; done
       |echo "the amphora provider is not listed - see 'journalctl -xeu orphera-octavia-api'" >&2
       |exit 1""".stripMargin

  private val waitHmActive =
    s"""for i in $$(seq 1 60); do $helperPath hm-active && exit 0; sleep 3; done
       |echo "health manager port is not ACTIVE after 180 s (check orphera-neutron-openvswitch-agent and ovs-vsctl show on this node)" >&2
       |exit 1""".stripMargin
  private val hmActive = s"$helperPath hm-active >/dev/null 2>&1"

  // The load balancer test is made again when this changes: the configuration template, the plug-in script, the
  // image address, and the server CA (read when the guard runs).
  private val cycleStamp =
    Resource.sha256(octaviaConfTemplate("", "") + hmStamp + amphoraImageUrl)
  private val cycleStampFile = s"$stateDir/cycle.stamp"
  private val cycleValue =
    s"""$cycleStamp-$$(sha256sum $certDir/server_ca.cert.pem 2>/dev/null | cut -c1-16)"""
  private val cycleCurrent =
    s"""[ "$$(cat $cycleStampFile 2>/dev/null)" = "$cycleValue" ]"""
  // The helper writes to a log: the heartbeat lines would otherwise push its error message out of the few lines
  // the apply shows for a failed command. On a failure the last lines of the log are the last thing printed.
  private val cycleLog = s"$stateDir/cycle.log"
  private val cycleScript =
    s"""set -e
       |$heartbeat
       |heartbeat sh -c '$helperPath lb-cycle > $cycleLog 2>&1' || { tail -n 4 $cycleLog; exit 1; }
       |tail -n 1 $cycleLog
       |echo "$cycleValue" > $cycleStampFile""".stripMargin

  // One service: its resources (written before it starts), the ones that decide when it restarts.
  private final case class Svc(
      unit: ApplyResource,
      resources: List[ApplyResource],
      deps: List[ApplyResource]
  )

  def describe(target: Node): List[ApplyResource] =
    val node = target.name
    val ip = members.toMap.apply(node)
    val hmIp = hmIps(node)
    val isInit = node == initNode
    val confTemplate = octaviaConfTemplate(ip, hmIp)
    val tools = hostPackages.map(p => pkg(p, updateCache = true))
    val podman = tools(0)
    val opensslPkg = tools(1)

    val mirrorDir = directory("/etc/containers/registries.conf.d").after(podman)
    val mirror = file(
      "/etc/containers/registries.conf.d/orphera-kolla-cache.conf",
      registryMirror,
      mode = "0644"
    ).after(mirrorDir)
    val pulled = pullImages(
      "pull the Octavia images",
      images,
      hint = "the Image(...) values in prod_octavia_cluster.scala",
      timeout = 2400
    ).after(podman, mirror)
    val commandsOk = command(
      "check that the commands are in the images",
      imageCheckScript,
      unless = imageCheckOk,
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
    val srcDirectory = directory(srcDir, mode = "0755")

    val helperFile = secretFile(
      helperPath,
      Secret(helper(node, ip, isInit)), // it holds the admin password
      mode = "0700",
      owner = "root",
      group = "root"
    )

    // One writer (prod0): the registration in Keystone, the amphora network, groups, flavor and image, and the
    // database sync. The other nodes wait for the registration and the sync (the network and groups are waited
    // for by the helper's plumbing).
    val registered: Option[ApplyResource] =
      if isInit then
        Some(
          keystoneEntries(
            "register Octavia in Keystone",
            "octavia",
            octaviaPassword,
            List(KeystoneService("octavia", "load-balancer", octaviaUrl)),
            ksUrl,
            adminPassword,
            caCert,
            roles = List(
              "load-balancer_admin",
              "load-balancer_member",
              "load-balancer_observer",
              "load-balancer_global_observer",
              "load-balancer_quota_admin"
            )
          ).after(ca)
        )
      else None

    val writerOnly: List[ApplyResource] = registered.toList.flatMap { reg =>
      val netMade = openstackNetwork(
        "make the amphora network and its subnet",
        "lb-mgmt-net",
        ksUrl,
        adminPassword,
        caCert,
        project = "service",
        subnet = Some(
          OpenstackSubnet(
            "lb-mgmt-subnet",
            ProdSite.netCidr,
            pool = Some((ProdSite.poolStart, ProdSite.poolEnd))
          )
        )
      ).after(ca, reg)
      val mgmtSgMade = openstackSecurityGroup(
        "make the amphora management security group",
        "lb-mgmt-sec-grp",
        "Octavia, managed by Orphera",
        List(("tcp", Some(9443)), ("icmp", None)),
        ksUrl,
        adminPassword,
        caCert,
        project = "service"
      ).after(ca, reg)
      val hmSgMade = openstackSecurityGroup(
        "make the health manager security group",
        "lb-health-mgr-sec-grp",
        "Octavia, managed by Orphera",
        List(("udp", Some(5555)), ("icmp", None)),
        ksUrl,
        adminPassword,
        caCert,
        project = "service"
      ).after(ca, reg)
      val flavorMade = openstackFlavor(
        "make the amphora flavor",
        amphoraFlavorId,
        "orphera.amphora",
        1024, // MB
        1, // vCPU
        5, // GB
        ksUrl,
        adminPassword,
        caCert
      ).after(ca, reg)
      List(netMade, mgmtSgMade, hmSgMade, flavorMade)
    }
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

    val plumbing = command(
      "make the health manager port",
      s"$helperPath plumbing",
      unless = s"$helperPath plumbing-ok >/dev/null 2>&1",
      timeout = if isInit then 180 else 960
    ).after((helperFile :: ca :: stateDirectory :: writerOnly)*)

    val hmScriptFile = file(
      "/usr/local/sbin/orphera-octavia-hm-port",
      hmPortScript,
      mode = "0755",
      owner = "root",
      group = "root"
    )
    val hmUnitFile = file(
      s"/etc/systemd/system/$hmUnit",
      hmUnitText,
      mode = "0644",
      owner = "root",
      group = "root"
    )
    val plugged = command(
      "plug the health manager port into br-int",
      hmPlugScript,
      unless = hmPlugged,
      timeout = 120
    ).after(plumbing, hmScriptFile, hmUnitFile, tools(5), tools(6))
    val hmReady = command(
      "wait for the health manager port to be ACTIVE",
      waitHmActive,
      unless = hmActive,
      timeout = 200
    ).after(plugged)

    // The certificates, the same on all three nodes (utils/prod-octavia-secrets.sh).
    val certDirectory = directory(certDir, mode = "0700").after(srcDirectory)
    val certResources: Map[String, ApplyResource] = certSecrets.map { (f, s) =>
      f -> secretFile(
        s"$certDir/$f",
        s,
        mode = certMode(f),
        owner = "root",
        group = "root"
      ).after(certDirectory)
    }

    val confTemplateFile = secretFile(
      s"$srcDir/octavia.conf.in",
      Secret(
        confTemplate
      ), // it holds the database, message bus, service and heartbeat secrets
      mode = "0600",
      owner = "root",
      group = "root"
    ).after(srcDirectory)
    val rendered = command(
      "fill in octavia.conf",
      renderConfScript,
      unless = renderCurrent
    ).after(confTemplateFile, plumbing)

    // One config directory per container, mounted by Kolla at /var/lib/kolla/config_files.
    val svcs = octaviaServices.map { c =>
      val name = c.name.value
      val dir = s"$confRoot/$name"
      val unitService = service(c.unitName)
      val dirRes = directory(dir, mode = "0755")
      val conf =
        fileCopy(s"$dir/octavia.conf", s"$srcDir/octavia.conf", mode = "0600")
          .after(rendered, dirRes)
          .notifies(unitService)
      val kollaCa = fileCopy(
        s"$dir/ca.crt",
        caCert,
        mode = "0644"
      ).after(ca, dirRes).notifies(unitService)
      val certCopies = certFiles.map { f =>
        fileCopy(s"$dir/$f", s"$certDir/$f", mode = certMode(f))
          .after(certResources(f), dirRes)
          .notifies(unitService)
      }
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
        List(dirRes, conf, kollaCa) ::: certCopies ::: List(
          kollaJson,
          unitFile
        ),
        List(conf, kollaCa) ::: certCopies ::: List(kollaJson, unitFile)
      )
    }

    // prod0 only. The registration comes first, so that the others' gate (a token and the sync mark) tells
    // them it is finished.
    val dbSync: Option[ApplyResource] =
      if isInit then
        Some(
          command(
            "octavia-db-manage upgrade head",
            dbSyncWithStamp,
            unless = dbCurrent,
            timeout = 600
          ).after(commandsOk, rendered, logDirectory, stateDirectory)
        )
      else None

    val running = svcs.map { s =>
      s.unit.after(
        ((hmReady :: pulled :: commandsOk :: logDirectory :: dataDirectory :: tmpDirectory :: s.deps) ++
          dbSync.toList ++ registered.toList ++ waited.toList)*
      )
    }

    // The API answers its version document without a token (200, or 300 for a list of versions).
    val answering = waitForHttp(
      "octavia-api answers on its port",
      s"http://$ip:$apiPort/",
      status = List(200, 300),
      timeout = 180,
      hint = s"see 'journalctl -xeu orphera-octavia-api' and $logDir"
    ).after(running*)
    val providerListed = command(
      "the amphora provider is listed",
      waitProviders,
      unless = providersListed,
      timeout = 240
    ).after((answering :: running)*)

    // The image and the load balancer test: prod0 only (the image is shared through Glance).
    val image: List[ApplyResource] =
      if isInit then
        val fetched = download(
          "download the amphora image",
          amphoraImageUrl,
          amphoraFile,
          magic = "QFI",
          timeout = 1800
        ).after(stateDirectory, tools(2))
        val uploaded = openstackImage(
          "upload the amphora image to Glance",
          amphoraImageName,
          amphoraFile,
          ksUrl,
          adminPassword,
          caCert,
          tags = List("amphora")
        ).after((fetched :: ca :: registered.toList)*)
        val cycle = command(
          "make a load balancer, send an HTTP request through its amphora, delete it",
          cycleScript,
          unless = cycleCurrent,
          timeout = 1800
        ).after(providerListed, uploaded, stateDirectory)
        List(fetched, uploaded, cycle)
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
      srcDirectory,
      helperFile
    ) ++ registered.toList ++ writerOnly ++ waited.toList ++ List(
      plumbing,
      hmScriptFile,
      hmUnitFile,
      plugged,
      hmReady,
      certDirectory
    ) ++ certResources.values ++ List(
      confTemplateFile,
      rendered
    ) ++ svcs.flatMap(_.resources) ++ dbSync.toList ++ running ++
      List(answering, providerListed) ++ image
