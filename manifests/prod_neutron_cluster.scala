// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.kolla.*
import orphera.orchestrator.conf.*

// OpenStack Neutron on the three nodes of the prod cloud (prod0, prod1, prod2): neutron-server, the
// Open vSwitch agent, the DHCP agent and the L3 agent on each, Kolla images under podman, as a
// declarative description (OrpheraApply). It is neutron_single_node.scala made into three
// identical nodes; read that file and prod_cinder_cluster.scala for the long explanations.
//
//   orphera secrets generate prod/neutron/db
//   orphera secrets generate prod/neutron/service
//   orphera apply manifests/prod_neutron_database.scala     # the database and user (prod0)
//   orphera apply manifests/prod_mariadb_haproxy_keepalived.scala    # the VIP's port 9696
//   orphera apply manifests/prod_neutron_cluster.scala --check
//   orphera apply manifests/prod_neutron_cluster.scala
//
// Prerequisites, not checked here: the prod Galera cluster and VIP, RabbitMQ, memcached, the prod
// Keystone, and a second NIC (enp7s0) on each node, on the external network (10.10.2.0/24).
//
// What differs from the single node:
//   - neutron-server listens on the node's own address, port 9696, so that haproxy can hold the
//     VIP's port 9696 on the same node. The catalog entry is http://prod.ljalbinson.com:9696.
//   - Routers are HA (l3_ha): each router lives on all three nodes (keepalived inside the L3 agent
//     container, VRRP over a hidden tenant network), one of them active; a node lost means the
//     router's addresses move to another. The DHCP agent of each network runs on all three nodes.
//   - The provider NIC enp7s0 is a port of the Open vSwitch bridge br-provider on each node. It
//     has no address; a netplan file brings the link up at boot. The flat provider network itself
//     is made by prod_neutron_networks.scala, not here.
//   - Tenant networks are VXLAN; the tunnel endpoint of each node is its management address.
//   - db migration and the registration in Keystone run on prod0 only (one writer; the nodes are
//     applied at the same moment). The other nodes wait until the `neutron` service user can get
//     a token, which is after prod0 has migrated the database, before their units start.
//   - Messages go through the three RabbitMQ nodes (quorum queues), as for Cinder.
//   - Neutron notifies Nova when a port is plugged or changes (notify_nova_on_port_* true and the
//     [nova] section, as the `nova` service user): Nova waits for that event (vif_plugging_is_fatal)
//     before it lets an instance boot.
//   - Neutron's DNS integration with Designate (prod_designate_cluster.scala): the `dns` ML2
//     extension, dns_domain prod.ljalbinson.com., external_dns_driver designate and the
//     [designate] section (the `neutron` service user, through the VIP's port 9001). Apply
//     Designate first; this file restarts Neutron when it changes.
object prod_neutron_cluster extends OrpheraApply:
  /** The prod cloud's names, addresses and ports: config/prod-site.env, which
    * utils/prod-*.sh read too.
    */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def vip: String = site.str("PROD_VIP")
    def vipName: String = site.str("PROD_VIP_NAME")
    def controlProviderNic: String = site.str("PROD_CONTROL_PROVIDER_NIC")
    def providerBridge: String = site.str("PROD_PROVIDER_BRIDGE")
    def physnet: String = site.str("PROD_PHYSNET")
    def kollaRegistry: String = site.str("PROD_KOLLA_REGISTRY")
    def kollaCache: String = site.str("PROD_KOLLA_CACHE")
    def rabbitUser: String = site.str("PROD_RABBIT_USER")
    def dnsServers: List[String] = site.words("PROD_DNS_SERVERS")
    def mysqlPort: Int = port("PROD_PORT_MYSQL")
    def keystonePort: Int = port("PROD_PORT_KEYSTONE")
    def neutronPort: Int = port("PROD_PORT_NEUTRON")
    def designatePort: Int = port("PROD_PORT_DESIGNATE")
    def memcachedPort: Int = port("PROD_PORT_MEMCACHED")
    def rabbitPort: Int = port("PROD_PORT_RABBIT")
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
  private val apiPort = ProdSite.neutronPort

  // Provider network: physical network name `provider`, mapped to the OVS bridge `br-provider`,
  // whose only physical port is the NIC `providerNic` (the second NIC, on the external network).
  private val physnet = ProdSite.physnet
  // The DNS domain of the cloud (with the final dot DNS needs): a zone of prod_designate_cluster.scala.
  private val dnsDomain = ProdSite.zone
  private val providerBridge = ProdSite.providerBridge
  private val providerNic = ProdSite.controlProviderNic

  private val vip = ProdSite.vip
  private val vipName = ProdSite.vipName
  private val ksUrl = ProdSite.keystoneUrl

  // Keep in step with keystone_single_node.scala / kolla_cache.scala.
  private val registry = ProdSite.kollaRegistry
  private val cacheHostPort = ProdSite.kollaCache

  private val adminPassword = Secrets.secret("prod/keystone/admin")
  private val dbName = "neutron"
  private val dbUser = "neutron"
  private val dbPassword = Secrets.secret("prod/neutron/db")
  private val neutronPassword = Secrets.secret("prod/neutron/service")
  private val novaPassword = Secrets.secret("prod/nova/service")
  // The user of prod_rabbitmq_cluster.scala.
  private val rabbitPassword = Secrets.secret("prod/rabbit/openstack")

  private val confRoot = "/etc/kolla"
  private val logDir = "/var/log/kolla/neutron"
  private val stateDir = "/var/lib/orphera/neutron"
  private val caCert = s"$confRoot/neutron-server/ca.crt"

  // The prod CA (utils/prod-keystone-secrets.sh): one line with a literal \n per newline. A name
  // never stored would be made up as a random password, so the text is checked.
  private val caPem: Secret =
    val text = Secrets.get("prod/keystone/ca-crt").replace("\\n", "\n")
    require(
      text.startsWith("-----BEGIN CERTIFICATE-----"),
      "secret prod/keystone/ca-crt is not the CA: run utils/prod-keystone-secrets.sh first"
    )
    Secret(text)

  // The four Neutron containers as data (orchestrator/.../kolla/Container.scala). The three agents
  // run privileged in the host's process table with the Open vSwitch socket directory, the
  // network-namespace directory (shared both ways) and the kernel modules; the server needs none
  // of that. See neutron_single_node.scala.
  private def neutronContainer(service: String, agent: Boolean): Container =
    val common = List(
      Mount(s"$confRoot/$service", "/var/lib/kolla/config_files"),
      Mount(logDir, "/var/log/kolla/neutron", Access.ReadWrite),
      Mount(stateDir, "/var/lib/neutron", Access.ReadWrite)
    )
    val agentMounts = List(
      Mount("/run/openvswitch", "/run/openvswitch", Access.Unlabelled),
      Mount("/run/netns", "/run/netns", Access.Shared),
      Mount("/lib/modules", "/lib/modules", Access.ReadOnlyUnlabelled)
    )
    Container(
      name = ContainerName(service),
      image = Image(service, Release.R2025_1, Base.UbuntuNoble, registry),
      mounts = if agent then common ++ agentMounts else common,
      env = List("KOLLA_CONFIG_STRATEGY" -> "COPY_ALWAYS"),
      privileged = agent,
      hostPid = agent,
      description =
        Some(s"Neutron ($service) for the prod cloud managed by Orphera"),
      after = List("openvswitch-switch.service", "orphera-rabbitmq.service"),
      preStart =
        if agent then
          List(
            "/bin/sh -c 'mkdir -p /run/netns && (mountpoint -q /run/netns || mount --bind /run/netns /run/netns) && mount --make-rshared /run/netns'"
          )
        else Nil,
      settleSeconds = 12
    )
  private val serviceNames = List(
    "neutron-server",
    "neutron-openvswitch-agent",
    "neutron-dhcp-agent",
    "neutron-l3-agent"
  )
  private val neutronServices: List[Container] =
    serviceNames.map(n => neutronContainer(n, agent = n != "neutron-server"))
  private val serverImage = neutronServices.head.image.ref
  private val ovsAgentImage = neutronServices(1).image.ref
  private val l3Image = neutronServices(3).image.ref
  private val images = neutronServices.map(_.image.ref)

  private val hostPackages =
    List("podman", "curl", "ca-certificates", "openvswitch-switch")

  private val registryMirror =
    s"""[[registry]]
       |prefix = "quay.io"
       |location = "quay.io"
       |
       |[[registry.mirror]]
       |location = "$cacheHostPort"
       |insecure = true
       |""".stripMargin

  // The server's command, the rootwrap config and (for HA routers) keepalived must be in the images.
  private val imagesCarry =
    s"""podman run --rm --entrypoint sh $serverImage -c 'command -v neutron-server >/dev/null' && podman run --rm --entrypoint sh $ovsAgentImage -c 'test -f /etc/neutron/rootwrap.conf' && podman run --rm --entrypoint sh $l3Image -c 'command -v keepalived >/dev/null'"""
  private val imagesCarryFail =
    s"""echo "neutron-server, /etc/neutron/rootwrap.conf or keepalived not found in the images ($serverImage, $ovsAgentImage, $l3Image) - see the header of prod_neutron_cluster.scala" >&2; exit 1"""

  // The option lists of the image (neutron), from catalogues/. Every section and key of the files
  // below is checked against them when this manifest is built.
  private val neutronCatalogue: Catalogue =
    Catalogues.load("neutron", Set.empty[String])

  private val memcachedServers =
    members.map((_, ip) => s"$ip:${ProdSite.memcachedPort}").mkString(",")
  private val transportUrl =
    "rabbit://" + members
      .map((_, ip) =>
        s"${ProdSite.rabbitUser}:${rabbitPassword.reveal}@$ip:${ProdSite.rabbitPort}"
      )
      .mkString(",") + "/"

  private def neutronConf(ip: String): ConfFile =
    ConfFile.text(s"$confRoot/neutron-server/neutron.conf", neutronCatalogue)(
      ("DEFAULT", "log_dir", "/var/log/kolla/neutron"),
      ("DEFAULT", "state_path", "/var/lib/neutron"),
      ("DEFAULT", "use_stderr", "true"),
      ("DEFAULT", "bind_host", ip),
      ("DEFAULT", "bind_port", apiPort.toString),
      ("DEFAULT", "core_plugin", "ml2"),
      ("DEFAULT", "service_plugins", "router"),
      ("DEFAULT", "auth_strategy", "keystone"),
      ("DEFAULT", "transport_url", transportUrl),
      ("DEFAULT", "notify_nova_on_port_status_changes", "true"),
      ("DEFAULT", "notify_nova_on_port_data_changes", "true"),
      ("DEFAULT", "api_workers", "2"),
      ("DEFAULT", "rpc_workers", "2"),
      ("DEFAULT", "l3_ha", "true"),
      ("DEFAULT", "max_l3_agents_per_router", members.size.toString),
      ("DEFAULT", "dhcp_agents_per_network", members.size.toString),
      // DNS integration with Designate (prod_designate_cluster.scala): ports and floating IPs get
      // records in the zone of their network's dns_domain, and the guests' domain is this one.
      ("DEFAULT", "dns_domain", dnsDomain),
      ("DEFAULT", "external_dns_driver", "designate"),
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
      ("keystone_authtoken", "username", "neutron"),
      ("keystone_authtoken", "password", neutronPassword.reveal),
      ("keystone_authtoken", "cafile", "/etc/neutron/ssl/ca.crt"),
      ("keystone_authtoken", "memcached_servers", memcachedServers),
      ("nova", "auth_url", ksUrl),
      ("nova", "auth_type", "password"),
      ("nova", "project_domain_name", "Default"),
      ("nova", "user_domain_name", "Default"),
      ("nova", "region_name", "RegionOne"),
      ("nova", "project_name", "service"),
      ("nova", "username", "nova"),
      ("nova", "password", novaPassword.reveal),
      ("nova", "endpoint_type", "internal"),
      ("nova", "cafile", "/etc/neutron/ssl/ca.crt"),
      ("designate", "url", s"http://$vip:${ProdSite.designatePort}/v2"),
      ("designate", "auth_url", ksUrl),
      ("designate", "auth_type", "password"),
      ("designate", "project_domain_name", "Default"),
      ("designate", "user_domain_name", "Default"),
      ("designate", "project_name", "service"),
      ("designate", "username", "neutron"),
      ("designate", "password", neutronPassword.reveal),
      ("designate", "cafile", "/etc/neutron/ssl/ca.crt"),
      ("designate", "allow_reverse_dns_lookup", "false"),
      ("oslo_concurrency", "lock_path", "/var/lib/neutron/tmp"),
      ("oslo_messaging_rabbit", "rabbit_quorum_queue", "true"),
      (
        "agent",
        "root_helper",
        "sudo neutron-rootwrap /etc/neutron/rootwrap.conf"
      ),
      (
        "agent",
        "root_helper_daemon",
        "sudo neutron-rootwrap-daemon /etc/neutron/rootwrap.conf"
      )
    )

  private val ml2ConfIni: ConfFile =
    ConfFile.text(s"$confRoot/neutron-server/ml2_conf.ini", neutronCatalogue)(
      ("ml2", "type_drivers", "flat,vxlan"),
      ("ml2", "tenant_network_types", "vxlan"),
      ("ml2", "mechanism_drivers", "openvswitch,l2population"),
      ("ml2", "extension_drivers", "port_security,dns"),
      ("ml2_type_flat", "flat_networks", physnet),
      ("ml2_type_vxlan", "vni_ranges", "1:1000"),
      ("securitygroup", "enable_security_group", "true")
    )

  private def openvswitchAgentIni(ip: String): ConfFile =
    ConfFile.text(
      s"$confRoot/neutron-server/openvswitch_agent.ini",
      neutronCatalogue
    )(
      ("ovs", "bridge_mappings", s"$physnet:$providerBridge"),
      ("ovs", "local_ip", ip),
      ("securitygroup", "firewall_driver", "openvswitch"),
      ("securitygroup", "enable_security_group", "true"),
      ("agent", "tunnel_types", "vxlan"),
      ("agent", "l2_population", "true")
    )

  // The DHCP agent's dnsmasq runs in a network namespace, where the host's resolver stub
  // (127.0.0.53) does not exist, so without upstream servers the guests' DNS answers nothing for
  // outside names. They are PROD_DNS_SERVERS of config/prod-site.env.
  private val dnsServers = ProdSite.dnsServers.mkString(",")

  private val dhcpAgentIni: ConfFile =
    ConfFile.text(s"$confRoot/neutron-server/dhcp_agent.ini", neutronCatalogue)(
      ("DEFAULT", "interface_driver", "openvswitch"),
      ("DEFAULT", "dhcp_driver", "neutron.agent.linux.dhcp.Dnsmasq"),
      ("DEFAULT", "enable_isolated_metadata", "false"),
      ("DEFAULT", "dnsmasq_dns_servers", dnsServers)
    )

  // Centralised routers in namespaces, made highly available by l3_ha in neutron.conf. The external
  // network is the flat provider network, wired to br-provider by the Open vSwitch agent's bridge
  // mapping. No metadata proxy (no metadata agent; instances use a config drive).
  private val l3AgentIni: ConfFile =
    ConfFile.text(s"$confRoot/neutron-server/l3_agent.ini", neutronCatalogue)(
      ("DEFAULT", "interface_driver", "openvswitch"),
      ("DEFAULT", "agent_mode", "legacy"),
      ("DEFAULT", "enable_metadata_proxy", "false")
    )

  private val ml2Text: String = ml2ConfIni.render
  private val dhcpText: String = dhcpAgentIni.render
  private val l3Text: String = l3AgentIni.render

  private val commonFiles =
    """{"source": "/var/lib/kolla/config_files/neutron.conf", "dest": "/etc/neutron/neutron.conf", "owner": "neutron", "perm": "0600"}, {"source": "/var/lib/kolla/config_files/ca.crt", "dest": "/etc/neutron/ssl/ca.crt", "owner": "neutron", "perm": "0644"}"""
  private val permissions =
    """"permissions": [{"path": "/var/log/kolla/neutron", "owner": "neutron:kolla", "recurse": true}, {"path": "/var/lib/neutron", "owner": "neutron:neutron", "recurse": true}]"""

  // One entry per service: its command line, and the .ini it carries (source name, destination
  // under /etc/neutron, text for a node).
  private final case class Svc(
      name: String,
      command: String,
      ini: String,
      iniDest: String,
      iniText: String => String
  )
  private val svcs = List(
    Svc(
      "neutron-server",
      "neutron-server --config-file /etc/neutron/neutron.conf --config-file /etc/neutron/plugins/ml2/ml2_conf.ini",
      "ml2_conf.ini",
      "/etc/neutron/plugins/ml2/ml2_conf.ini",
      _ => ml2Text
    ),
    Svc(
      "neutron-openvswitch-agent",
      "neutron-openvswitch-agent --config-file /etc/neutron/neutron.conf --config-file /etc/neutron/plugins/ml2/openvswitch_agent.ini",
      "openvswitch_agent.ini",
      "/etc/neutron/plugins/ml2/openvswitch_agent.ini",
      ip => openvswitchAgentIni(ip).render
    ),
    Svc(
      "neutron-dhcp-agent",
      "neutron-dhcp-agent --config-file /etc/neutron/neutron.conf --config-file /etc/neutron/dhcp_agent.ini",
      "dhcp_agent.ini",
      "/etc/neutron/dhcp_agent.ini",
      _ => dhcpText
    ),
    Svc(
      "neutron-l3-agent",
      "neutron-l3-agent --config-file /etc/neutron/neutron.conf --config-file /etc/neutron/l3_agent.ini",
      "l3_agent.ini",
      "/etc/neutron/l3_agent.ini",
      _ => l3Text
    )
  )
  private def configJson(s: Svc): String =
    s"""{"command": "${s.command}", "config_files": [$commonFiles, {"source": "/var/lib/kolla/config_files/${s.ini}", "dest": "${s.iniDest}", "owner": "neutron", "perm": "0600"}], $permissions}
       |""".stripMargin

  // neutron-db-manage runs in a one-off container with the two config files bind-mounted.
  private val dbSyncScript =
    s"""set -e
       |podman run --rm --network host --user root --entrypoint neutron-db-manage -v $confRoot/neutron-server/neutron.conf:/etc/neutron/neutron.conf:ro,z -v $confRoot/neutron-server/ml2_conf.ini:/etc/neutron/plugins/ml2/ml2_conf.ini:ro,z -v $logDir:/var/log/kolla/neutron:z $serverImage --config-file /etc/neutron/neutron.conf --config-file /etc/neutron/plugins/ml2/ml2_conf.ini upgrade heads
       |echo "neutron database synced"""".stripMargin
  private val dbStamp = Resource.sha256(
    dbSyncScript + neutronConf(members.toMap.apply(initNode)).render + ml2Text
  )

  // True when the database, queried as the neutron user through the VIP, has the `networks` table.
  private val dbHasTables =
    s"""podman run --rm -i --network host --entrypoint sh $serverImage -c 'exec $$(head -1 "$$(command -v neutron-db-manage)" | sed "s/^#!//") -' >/dev/null 2>&1 <<'PYEOF'
       |import sys, pymysql
       |try:
       |    c = pymysql.connect(host='$vip', user='$dbUser', password='${dbPassword.reveal}', database='$dbName')
       |    c.cursor().execute('SELECT COUNT(*) FROM networks')
       |except Exception:
       |    sys.exit(1)
       |PYEOF""".stripMargin
  private val dbCurrent =
    s"""[ "$$(cat $stateDir/db.stamp 2>/dev/null)" = "$dbStamp" ] &&
       |$dbHasTables""".stripMargin
  private val dbSyncWithStamp =
    s"""$dbSyncScript
       |echo $dbStamp > $stateDir/db.stamp""".stripMargin

  // The other nodes' gate: the neutron service user can get a token. The user is made by the
  // registration, which prod0 does after the database migration.
  private val tokenOk =
    s"""curl -sf --cacert $caCert -o /dev/null -H 'Content-Type: application/json' -d '{"auth":{"identity":{"methods":["password"],"password":{"user":{"name":"neutron","domain":{"name":"Default"},"password":"${neutronPassword.reveal}"}}},"scope":{"project":{"name":"service","domain":{"name":"Default"}}}}}' $ksUrl/v3/auth/tokens"""
  private val waitForWriter =
    s"""for i in $$(seq 1 120); do $tokenOk && exit 0; sleep 5; done
       |echo "the neutron service user never appeared in Keystone: $initNode has not finished the database migration and registration" >&2
       |exit 1""".stripMargin

  // The provider NIC: no address, link up at boot (netplan) and now.
  private val providerNetplanFile = "/etc/netplan/60-orphera-provider.yaml"
  private val providerNetplan =
    s"""network:
       |  version: 2
       |  ethernets:
       |    $providerNic:
       |      dhcp4: false
       |      dhcp6: false
       |      accept-ra: false
       |      link-local: []
       |""".stripMargin

  // A short shell script, like orphera-cinder-api: a token for admin from Keystone, then calls to
  // this node's Neutron API.
  //   agents          counts the agents that are alive; fails unless all (the Open vSwitch, DHCP
  //                   and L3 agent of each node) are
  //   net-list        the names of the networks
  //   router-test     a tenant network and a highly available router with its gateway on the
  //                   provider network; checks it sits on every L3 agent with one active; removes it
  private def helper(ip: String): String =
    s"""#!/bin/sh
       |set -e
       |KS=https://$vip:5000/v3
       |API=http://$ip:$apiPort/v2.0
       |CA=$caCert
       |RESP=$$(curl -s --cacert $$CA -D - -H 'Content-Type: application/json' -d '{"auth":{"identity":{"methods":["password"],"password":{"user":{"name":"admin","domain":{"name":"Default"},"password":"${adminPassword.reveal}"}}},"scope":{"project":{"name":"admin","domain":{"name":"Default"}}}}}' $$KS/auth/tokens | tr -d '\\r')
       |TOKEN=$$(printf '%s\\n' "$$RESP" | awk -F': ' 'tolower($$1)=="x-subject-token"{print $$2}')
       |[ -n "$$TOKEN" ] || { echo "no token from Keystone" >&2; exit 1; }
       |get() { curl -sf -H "X-Auth-Token: $$TOKEN" "$$API/$$1"; }
       |send() {
       |  if [ $$# -ge 3 ]; then curl -sf -X "$$1" -H "X-Auth-Token: $$TOKEN" -H 'Content-Type: application/json' -d "$$3" "$$API/$$2"
       |  else curl -sf -X "$$1" -H "X-Auth-Token: $$TOKEN" "$$API/$$2"; fi
       |}
       |fid() { grep -oE '"id": *"[0-9a-f-]{36}"' | head -1 | cut -d'"' -f4; }
       |val() { printf '%s' "$$1" | grep -o '"'"$$2"'": *"[^"]*"' | head -1 | cut -d'"' -f4; }
       |case "$$1" in
       |  agents)
       |    BODY=$$(get agents) || { echo "agent list failed" >&2; exit 1; }
       |    ALIVE=$$(printf '%s' "$$BODY" | grep -oE '"alive": *true' | wc -l)
       |    DEAD=$$(printf '%s' "$$BODY" | grep -oE '"alive": *false' | wc -l)
       |    echo "agents alive: $$ALIVE, not alive: $$DEAD"
       |    [ "$$ALIVE" -ge $${EXPECT:-${members.size * 3}} ] && [ "$$DEAD" -eq 0 ]
       |    ;;
       |  net-list)
       |    BODY=$$(get networks) || { echo "network list failed" >&2; exit 1; }
       |    printf '%s' "$$BODY" | grep -oE '"name": *"[^"]*"' | cut -d'"' -f4
       |    ;;
       |  router-test)
       |    EXT=$$(get "networks?name=provider" | fid)
       |    [ -n "$$EXT" ] || { echo "no network named provider: apply prod_neutron_networks.scala first" >&2; exit 1; }
       |    NET=; SUB=; RTR=
       |    cleanup() {
       |      [ -n "$$RTR" ] && [ -n "$$SUB" ] && send PUT "routers/$$RTR/remove_router_interface" '{"subnet_id":"'"$$SUB"'"}' >/dev/null || true
       |      [ -n "$$RTR" ] && send PUT "routers/$$RTR" '{"router":{"external_gateway_info":{}}}' >/dev/null || true
       |      [ -n "$$RTR" ] && send DELETE "routers/$$RTR" >/dev/null || true
       |      [ -n "$$SUB" ] && send DELETE "subnets/$$SUB" >/dev/null || true
       |      [ -n "$$NET" ] && send DELETE "networks/$$NET" >/dev/null || true
       |    }
       |    trap cleanup EXIT
       |    NET=$$(send POST networks '{"network":{"name":"orphera-test-net"}}' | fid)
       |    SUB=$$(send POST subnets '{"subnet":{"network_id":"'"$$NET"'","ip_version":4,"cidr":"192.168.99.0/24","name":"orphera-test-sub"}}' | fid)
       |    RTR=$$(send POST routers '{"router":{"name":"orphera-test-router","external_gateway_info":{"network_id":"'"$$EXT"'"}}}' | fid)
       |    [ -n "$$NET" ] && [ -n "$$SUB" ] && [ -n "$$RTR" ] || { echo "could not create the test network, subnet and router" >&2; exit 1; }
       |    send PUT "routers/$$RTR/add_router_interface" '{"subnet_id":"'"$$SUB"'"}' >/dev/null || { echo "could not add the subnet to the router" >&2; exit 1; }
       |    for i in $$(seq 1 30); do
       |      L=$$(get "routers/$$RTR/l3-agents")
       |      N=$$(printf '%s' "$$L" | grep -oE '"binary": *"neutron-l3-agent"' | wc -l)
       |      A=$$(printf '%s' "$$L" | grep -oE '"ha_state": *"active"' | wc -l)
       |      S=$$(printf '%s' "$$L" | grep -oE '"ha_state": *"standby"' | wc -l)
       |      [ "$$N" -eq ${members.size} ] && [ "$$A" -eq 1 ] && [ "$$S" -eq ${members.size - 1} ] && break
       |      sleep 2
       |    done
       |    echo "HA router on $$N l3 agents: $$A active, $$S standby (router status: $$(val "$$(get routers/$$RTR)" status))"
       |    [ "$$N" -eq ${members.size} ] && [ "$$A" -eq 1 ] && [ "$$S" -eq ${members.size - 1} ]
       |    ;;
       |  *) echo "usage: orphera-neutron-api agents | net-list | router-test" >&2; exit 1 ;;
       |esac
       |""".stripMargin
  private val helperPath = "/usr/local/sbin/orphera-neutron-api"
  private val agentsUp = s"$helperPath agents >/dev/null 2>&1"
  private val waitAgentsUp =
    s"""for i in $$(seq 1 36); do $helperPath agents && exit 0; sleep 5; done
       |$helperPath agents
       |exit 1""".stripMargin

  def describe(target: Node): List[ApplyResource] =
    val ip = members.toMap.apply(target.name)
    val neutronConfText = neutronConf(ip).render
    val tools = hostPackages.map(p => pkg(p, updateCache = true))
    val podman = tools(0)
    val ovsService =
      service("openvswitch-switch.service").after(tools.last)

    val nicConfig = file(
      providerNetplanFile,
      providerNetplan,
      mode = "0600",
      owner = "root",
      group = "root"
    )
    val nicUp = command(
      s"bring the link of $providerNic up",
      s"ip link set $providerNic up",
      unless = s"ip -br link show $providerNic | grep -qw UP",
      timeout = 30
    ).after(nicConfig)
    val bridge = ovsBridge(
      s"create $providerBridge with $providerNic as its port",
      providerBridge,
      List(providerNic)
    ).after(ovsService, nicUp)

    val mirrorDir = directory("/etc/containers/registries.conf.d").after(podman)
    val mirror = file(
      "/etc/containers/registries.conf.d/orphera-kolla-cache.conf",
      registryMirror,
      mode = "0644"
    ).after(mirrorDir)
    val pulled = pullImages(
      "pull the Neutron images",
      images,
      hint = "the Image(...) in neutronContainer in prod_neutron_cluster.scala",
      timeout = 2400
    ).after(podman, mirror)
    val carried = command(
      "check the images carry neutron-server, the rootwrap config and keepalived",
      imagesCarryFail,
      unless = imagesCarry,
      timeout = 180
    ).after(pulled)

    val logDirectory = directory(logDir)
    val stateDirectory = directory(stateDir)

    val units = svcs.zip(neutronServices).map { (svc, c) =>
      val dir = s"$confRoot/${svc.name}"
      val unitService = service(c.unitName)
      val dirRes = directory(dir, mode = "0755")
      val conf = secretFile(
        s"$dir/neutron.conf",
        Secret(
          neutronConfText
        ), // it holds the database, message bus and service passwords
        mode = "0640",
        owner = "root",
        group = "root"
      ).after(dirRes).notifies(unitService)
      val ini = file(
        s"$dir/${svc.ini}",
        svc.iniText(ip),
        mode = "0644",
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
      val json = file(
        s"$dir/config.json",
        configJson(svc),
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
      (
        unitService,
        List(dirRes, conf, ini, kollaCa, json, unitFile),
        List(conf, ini, kollaCa, json, unitFile)
      )
    }
    val serverConf = units.head._2(1)
    val serverIni = units.head._2(2)
    val serverKollaCa = units.head._2(3)

    // One writer: the database migration and the registration in Keystone, before the units
    // start. The other nodes wait until the registration has happened.
    val writer: List[ApplyResource] =
      if target.name == initNode then
        val dbSync = command(
          "neutron-db-manage upgrade heads",
          dbSyncWithStamp,
          unless = dbCurrent,
          timeout = 900
        ).after(carried, serverConf, serverIni, logDirectory, stateDirectory)
        val registered = keystoneEntries(
          "register Neutron in Keystone",
          "neutron",
          neutronPassword,
          List(
            KeystoneService("neutron", "network", s"http://$vipName:$apiPort")
          ),
          ksUrl,
          adminPassword,
          caCert
        ).after(serverKollaCa, dbSync)
        List(dbSync, registered)
      else
        List(
          command(
            s"wait for $initNode's database migration and Keystone registration",
            waitForWriter,
            unless = tokenOk,
            timeout = 660
          ).after(serverKollaCa)
        )

    val running = units.map { (unitService, _, deps) =>
      unitService.after((writer ++ (bridge :: carried :: deps))*)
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
      "neutron-server answers on its port",
      s"http://$ip:$apiPort/",
      status = List(200, 300),
      timeout = 120,
      hint = s"see 'journalctl -xeu orphera-neutron-server' and $logDir"
    ).after(running*)
    val reporting: List[ApplyResource] =
      if target.name == initNode then
        List(
          command(
            "the Open vSwitch, DHCP and L3 agents of all nodes report in through the API",
            waitAgentsUp,
            unless = agentsUp,
            timeout = 240
          ).after((answering :: helperFile :: running)*)
        )
      else Nil

    tools ++ List(
      ovsService,
      nicConfig,
      nicUp,
      bridge,
      mirrorDir,
      mirror,
      pulled,
      carried,
      logDirectory,
      stateDirectory
    ) ++ units.flatMap(_._2) ++ writer ++ running ++ List(
      helperFile,
      answering
    ) ++ reporting
