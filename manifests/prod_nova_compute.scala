// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.kolla.*
import orphera.orchestrator.conf.*

// The hypervisors of the prod cloud: nova-compute and the Neutron Open vSwitch agent on prod3 and prod4,
// Kolla images under podman, with libvirt and QEMU from the host, as a declarative description
// (OrpheraApply). It is nova_compute.scala (the lab's tst17 and tst18) pointed at the prod control plane;
// read that file for the long explanations. Apply it after prod_nova_cluster.scala and
// prod_neutron_cluster.scala, then map the new hosts into cell1:
//
//   orphera apply manifests/prod_nova_compute.scala --check
//   orphera apply manifests/prod_nova_compute.scala            # prod3 and prod4
//   orphera apply manifests/prod_nova_compute_discover.scala   # map them into cell1 (prod0)
//
// Prerequisites, not checked here: the prod control plane (Galera and the VIP, RabbitMQ, Keystone,
// Placement, Glance, Cinder, Neutron, Nova), the pool and user of prod_cinder_ceph.scala, and the two VMs
// of config/prod3.yaml and config/prod4.yaml (8 vCPUs, host-passthrough so /dev/kvm exists, a second NIC
// on br-net102).
//
// What differs from the lab:
//   - Messages go through the three prod RabbitMQ nodes (quorum queues, user `openstack`, vhost `/`), and
//     Keystone is reached through the VIP (https://10.10.1.10:5000) with the prod CA from the secret store.
//     The catalog (prod.ljalbinson.com) must resolve on the compute nodes: nova-compute finds Neutron,
//     Placement, Glance and Cinder through it.
//   - The provider NIC is enp2s0 (10.10.2.2x from provisioning, taken off by the description) and goes
//     into br-provider with the physnet name `provider`, as on the control nodes (enp7s0 there).
//   - The Ceph key for the libvirt secret is prod/cinder/ceph-key, the key of client.prod-cinder; the
//     secret's UUID is the rbd_secret_uuid of prod_cinder_cluster.scala (keep the two in step). Cinder
//     hands QEMU the monitors and the user name when a volume is attached, so no ceph.conf is needed here.
//   - No metadata agent: nova.conf forces a config drive.
//   - Resize and cold migration need SSH between the compute nodes. The instances' disks are files in
//     /var/lib/nova/instances, and to move a server Nova copies them to the other node: nova-compute (as the
//     nova user in its container) runs `ssh <the other node's IP> mkdir -p ...` and `scp`. Each node therefore
//     holds one shared key pair (utils/prod-nova-ssh-secrets.sh makes it: prod/nova/ssh-key and
//     prod/nova/ssh-pub): the private key and an ssh config in /var/lib/nova/.ssh, which the container sees as
//     the nova user's home, and the public key in the authorized_keys of the host account nova-kolla (the same
//     uid, 42436) with its home there, a /bin/sh shell, and the options from=<the compute nodes' addresses>
//     and `restrict` (no pty, no forwarding). A resize onto the same node does not use SSH.
//
// Check it with (on a compute node, as root; both are run for this node by the last step of the
// description, which waits up to three minutes):
//   /usr/local/sbin/orphera-compute-api report      this node's nova-compute is up and its OVS agent alive
//   /usr/local/sbin/orphera-compute-api hypervisors  every hypervisor Nova knows
object prod_nova_compute extends OrpheraApply:
  /** The prod cloud's names, addresses and ports: config/prod-site.env, which
    * utils/prod-*.sh read too.
    */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def vip: String = site.str("PROD_VIP")
    def computeProviderNic: String = site.str("PROD_COMPUTE_PROVIDER_NIC")
    def providerBridge: String = site.str("PROD_PROVIDER_BRIDGE")
    def physnet: String = site.str("PROD_PHYSNET")
    def kollaRegistry: String = site.str("PROD_KOLLA_REGISTRY")
    def kollaCache: String = site.str("PROD_KOLLA_CACHE")
    def rabbitUser: String = site.str("PROD_RABBIT_USER")
    def cephCinderUser: String = site.str("PROD_CEPH_CINDER_USER")
    def rbdSecretUuid: String = site.str("PROD_RBD_SECRET_UUID")
    def keystonePort: Int = port("PROD_PORT_KEYSTONE")
    def rabbitPort: Int = port("PROD_PORT_RABBIT")
    private def port(key: String): Int = site.int(key, 1, 65535)
    def controlNodes: List[(String, String)] = site.nodes("PROD_CONTROL_NODES")
    def computeNodes: List[(String, String)] = site.nodes("PROD_COMPUTE_NODES")
    def controlIps: List[String] = controlNodes.map(_._2)

    /** Keystone as the services reach it: the VIP, with the TLS the prod CA
      * signs.
      */
    def keystoneUrl: String = s"https://$vip:$keystonePort"

  import Resources.*

  private val members = ProdSite.computeNodes
  override def nodes: List[String] = members.map(_._1)

  // The RabbitMQ servers of prod_rabbitmq_cluster.scala.
  private val rabbitHosts = ProdSite.controlIps

  private val vip = ProdSite.vip
  private val ksUrl = ProdSite.keystoneUrl

  // Keep in step with keystone_single_node.scala / kolla_cache.scala.
  private val registry = ProdSite.kollaRegistry
  private val cacheHostPort = ProdSite.kollaCache

  // client.prod-cinder's key; the UUID is Cinder's rbd_secret_uuid (prod_cinder_cluster.scala).
  private val rbdSecretUuid = ProdSite.rbdSecretUuid
  private val cephKey = Secrets.secret("prod/cinder/ceph-key")

  private val physnet = ProdSite.physnet
  private val providerBridge = ProdSite.providerBridge
  private val providerNic = ProdSite.computeProviderNic

  private val adminPassword = Secrets.secret("prod/keystone/admin")
  private val novaPassword = Secrets.secret("prod/nova/service")
  private val neutronPassword = Secrets.secret("prod/neutron/service")
  // The user of prod_rabbitmq_cluster.scala.
  private val rabbitPassword = Secrets.secret("prod/rabbit/openstack")

  private val confRoot = "/etc/kolla"
  private val novaLogDir = "/var/log/kolla/nova"
  private val neutronLogDir = "/var/log/kolla/neutron"
  // The same path on the host and in the container: libvirt (on the host) opens the instance disks by the
  // paths nova (in the container) writes into the domain XML.
  private val novaStateDir = "/var/lib/nova"
  private val neutronStateDir = "/var/lib/orphera/neutron"
  private val novaDir = s"$confRoot/nova-compute"
  private val ovsDir = s"$confRoot/neutron-openvswitch-agent"
  private val caCert = s"$novaDir/ca.crt"

  // The prod CA (utils/prod-keystone-secrets.sh): one line with a literal \n per newline.
  private val caPem: Secret =
    val text = Secrets.get("prod/keystone/ca-crt").replace("\\n", "\n")
    require(
      text.startsWith("-----BEGIN CERTIFICATE-----"),
      "secret prod/keystone/ca-crt is not the CA: run utils/prod-keystone-secrets.sh first"
    )
    Secret(text)

  // The key pair of utils/prod-nova-ssh-secrets.sh. A name that was never stored would be made up as a random
  // password by the store, so what comes back is checked.
  private val sshAccount = "nova-kolla"
  private val sshDir = s"$novaStateDir/.ssh"
  private val sshKey: Secret =
    val text = Secrets.get("prod/nova/ssh-key").replace("\\n", "\n")
    require(
      text.startsWith("-----BEGIN OPENSSH PRIVATE KEY-----") &&
        text.endsWith("\n"),
      "secret prod/nova/ssh-key is not an SSH private key: run utils/prod-nova-ssh-secrets.sh first"
    )
    Secret(text)
  private val sshPub: String =
    val text = Secrets.get("prod/nova/ssh-pub").trim
    require(
      text.startsWith("ssh-ed25519 ") && !text.contains("\n"),
      "secret prod/nova/ssh-pub is not an SSH public key: run utils/prod-nova-ssh-secrets.sh first"
    )
    text

  // nova-compute runs privileged in the host's process table with the libvirt and Open vSwitch sockets,
  // the kernel modules and /dev (the guest consoles are ptys that Nova must see). It wants libvirtd.
  private val novaCompute = Container(
    name = ContainerName("nova-compute"),
    image = Image("nova-compute", Release.R2025_1, Base.UbuntuNoble, registry),
    mounts = List(
      Mount(novaDir, "/var/lib/kolla/config_files"),
      Mount(novaLogDir, "/var/log/kolla/nova", Access.ReadWrite),
      Mount(novaStateDir, "/var/lib/nova", Access.Unlabelled),
      Mount("/run/libvirt", "/run/libvirt", Access.Unlabelled),
      Mount("/run/openvswitch", "/run/openvswitch", Access.Unlabelled),
      Mount("/lib/modules", "/lib/modules", Access.ReadOnlyUnlabelled),
      Mount("/dev", "/dev", Access.Unlabelled)
    ),
    env = List("KOLLA_CONFIG_STRATEGY" -> "COPY_ALWAYS"),
    privileged = true,
    hostPid = true,
    description =
      Some("Nova (nova-compute) for the prod cloud managed by Orphera"),
    after = List("openvswitch-switch.service", "libvirtd.service"),
    wants = List("libvirtd.service"),
    stopGraceSeconds = 60,
    settleSeconds = 15
  )
  // The Open vSwitch agent is set up like the ones on the control nodes (prod_neutron_cluster.scala).
  private val ovsAgent = Container(
    name = ContainerName("neutron-openvswitch-agent"),
    image = Image(
      "neutron-openvswitch-agent",
      Release.R2025_1,
      Base.UbuntuNoble,
      registry
    ),
    mounts = List(
      Mount(ovsDir, "/var/lib/kolla/config_files"),
      Mount(neutronLogDir, "/var/log/kolla/neutron", Access.ReadWrite),
      Mount(neutronStateDir, "/var/lib/neutron", Access.ReadWrite),
      Mount("/run/openvswitch", "/run/openvswitch", Access.Unlabelled),
      Mount("/run/netns", "/run/netns", Access.Shared),
      Mount("/lib/modules", "/lib/modules", Access.ReadOnlyUnlabelled)
    ),
    env = List("KOLLA_CONFIG_STRATEGY" -> "COPY_ALWAYS"),
    privileged = true,
    hostPid = true,
    description = Some(
      "Neutron (neutron-openvswitch-agent) for the prod cloud managed by Orphera"
    ),
    after = List("openvswitch-switch.service"),
    preStart = List(
      "/bin/sh -c 'mkdir -p /run/netns && (mountpoint -q /run/netns || mount --bind /run/netns /run/netns) && mount --make-rshared /run/netns'"
    ),
    settleSeconds = 15
  )
  private val computeImage = novaCompute.image.ref
  private val ovsAgentImage = ovsAgent.image.ref
  private val images = List(computeImage, ovsAgentImage)

  private val hostPackages =
    List(
      "podman",
      "curl",
      "ca-certificates",
      "python3",
      "openvswitch-switch",
      "libvirt-daemon-system",
      "libvirt-clients",
      "qemu-system-x86",
      "qemu-block-extra",
      "qemu-utils",
      "openssh-server"
    )

  // Hardware virtualization must be visible in the VM. The command only runs (and fails) when /dev/kvm is
  // missing.
  private val kvmPresent = "[ -c /dev/kvm ]"
  private val kvmMissingScript =
    """echo "no /dev/kvm on $(hostname): the VM does not see hardware virtualization." >&2
      |echo "  cpu flags with svm/vmx: $(grep -cE 'svm|vmx' /proc/cpuinfo)" >&2
      |echo "  on gs9: nested must be enabled (/sys/module/kvm_intel/parameters/nested or kvm_amd) and the VM needs host_type host-passthrough" >&2
      |exit 1""".stripMargin

  // Wait for libvirtd, drop its default NAT network, and check that the socket is world-accessible (the
  // container's nova user, uid 42436, is not in the host's libvirt group).
  private val libvirtScript =
    """set -e
      |for i in $(seq 1 20); do
      |  if virsh -c qemu:///system list --all >/dev/null 2>&1; then break; fi
      |  sleep 2
      |done
      |virsh -c qemu:///system list --all >/dev/null
      |virsh -c qemu:///system net-destroy default 2>/dev/null || true
      |virsh -c qemu:///system net-autostart --disable default 2>/dev/null || true
      |MODE=$(stat -c %a /run/libvirt/libvirt-sock)
      |if [ "$MODE" != "777" ]; then echo "libvirt socket mode is $MODE, expected 777" >&2; exit 1; fi
      |virsh -c qemu:///system version | head -3
      |echo "libvirtd running, socket mode $MODE"""".stripMargin
  private val libvirtSocketsScript =
    """set -e
      |systemctl daemon-reload
      |systemctl stop libvirtd.service libvirtd.socket libvirtd-ro.socket libvirtd-admin.socket
      |pkill -f 'libvirt/dnsmasq/[d]efault.conf' || true
      |systemctl start libvirtd.socket libvirtd-ro.socket libvirtd-admin.socket
      |MODE=$(stat -c %a /run/libvirt/libvirt-sock)
      |if [ "$MODE" != "777" ]; then echo "libvirt socket mode is $MODE, expected 777" >&2; exit 1; fi
      |echo "libvirt sockets started, mode $MODE"""".stripMargin
  private val libvirtSocketsReady =
    """[ "$(stat -c %a /run/libvirt/libvirt-sock 2>/dev/null)" = "777" ] && systemctl is-active --quiet libvirtd.socket"""
  private val libvirtReady =
    s"""[ "$$(stat -c %a /run/libvirt/libvirt-sock 2>/dev/null)" = "777" ] &&
       |virsh -c qemu:///system list --all >/dev/null 2>&1 &&
       |! virsh -c qemu:///system net-list --name 2>/dev/null | grep -qx default &&
       |! virsh -c qemu:///system net-list --all --autostart --name 2>/dev/null | grep -qx default""".stripMargin

  private val registryMirror =
    s"""[[registry]]
       |prefix = "quay.io"
       |location = "quay.io"
       |
       |[[registry.mirror]]
       |location = "$cacheHostPort"
       |insecure = true
       |""".stripMargin

  // The option lists of the images, from catalogues/. Every section and key of the files below is
  // checked against them when this manifest is built.
  private val novaCatalogue: Catalogue =
    Catalogues.load("nova", Set("service_user"))
  private val neutronCatalogue: Catalogue =
    Catalogues.load("neutron", Set.empty[String])

  private val transportUrl =
    "rabbit://" + rabbitHosts
      .map(ip =>
        s"${ProdSite.rabbitUser}:${rabbitPassword.reveal}@$ip:${ProdSite.rabbitPort}"
      )
      .mkString(",") + "/"

  // The host name is what Nova and Neutron both use as the binding host, so it is set explicitly and
  // identically in both files.
  private def novaConf(host: String, ip: String): ConfFile =
    ConfFile.text(s"$novaDir/nova.conf", novaCatalogue)(
      ("DEFAULT", "host", host),
      ("DEFAULT", "my_ip", ip),
      ("DEFAULT", "log_dir", "/var/log/kolla/nova"),
      ("DEFAULT", "state_path", "/var/lib/nova"),
      ("DEFAULT", "instances_path", "/var/lib/nova/instances"),
      ("DEFAULT", "use_stderr", "true"),
      ("DEFAULT", "compute_driver", "libvirt.LibvirtDriver"),
      ("DEFAULT", "transport_url", transportUrl),
      ("DEFAULT", "force_config_drive", "true"),
      ("DEFAULT", "vif_plugging_is_fatal", "true"),
      ("DEFAULT", "vif_plugging_timeout", "120"),
      ("oslo_messaging_rabbit", "rabbit_quorum_queue", "true"),
      ("api", "auth_strategy", "keystone"),
      ("keystone_authtoken", "www_authenticate_uri", ksUrl),
      ("keystone_authtoken", "auth_url", ksUrl),
      ("keystone_authtoken", "auth_type", "password"),
      ("keystone_authtoken", "project_domain_name", "Default"),
      ("keystone_authtoken", "user_domain_name", "Default"),
      ("keystone_authtoken", "project_name", "service"),
      ("keystone_authtoken", "username", "nova"),
      ("keystone_authtoken", "password", novaPassword.reveal),
      ("keystone_authtoken", "cafile", "/etc/nova/ssl/ca.crt"),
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
      ("libvirt", "virt_type", "kvm"),
      ("libvirt", "cpu_mode", "host-passthrough"),
      ("libvirt", "connection_uri", "qemu:///system"),
      ("libvirt", "rbd_user", ProdSite.cephCinderUser),
      ("libvirt", "rbd_secret_uuid", rbdSecretUuid),
      ("vnc", "enabled", "true"),
      ("vnc", "server_listen", "0.0.0.0"),
      ("vnc", "server_proxyclient_address", ip),
      // nova-compute (uid 42436 in its container) cannot open the root-only OVS socket; it talks to ovsdb
      // over loopback TCP, which ovsManager sets up.
      ("os_vif_ovs", "ovsdb_connection", "tcp:127.0.0.1:6640")
    )

  private def neutronConf(host: String): ConfFile =
    ConfFile.text(s"$ovsDir/neutron.conf", neutronCatalogue)(
      ("DEFAULT", "host", host),
      ("DEFAULT", "log_dir", "/var/log/kolla/neutron"),
      ("DEFAULT", "state_path", "/var/lib/neutron"),
      ("DEFAULT", "use_stderr", "true"),
      ("DEFAULT", "core_plugin", "ml2"),
      ("DEFAULT", "auth_strategy", "keystone"),
      ("DEFAULT", "transport_url", transportUrl),
      ("oslo_messaging_rabbit", "rabbit_quorum_queue", "true"),
      ("oslo_concurrency", "lock_path", "/var/lib/neutron/tmp"),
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

  private def ovsAgentIni(ip: String): ConfFile =
    ConfFile.text(s"$ovsDir/openvswitch_agent.ini", neutronCatalogue)(
      ("ovs", "bridge_mappings", s"$physnet:$providerBridge"),
      ("ovs", "local_ip", ip),
      ("securitygroup", "firewall_driver", "openvswitch"),
      ("securitygroup", "enable_security_group", "true"),
      ("agent", "tunnel_types", "vxlan"),
      ("agent", "l2_population", "true")
    )

  private val novaConfigJson =
    """{"command": "nova-compute --config-file /etc/nova/nova.conf", "config_files": [{"source": "/var/lib/kolla/config_files/nova.conf", "dest": "/etc/nova/nova.conf", "owner": "nova", "perm": "0600"}, {"source": "/var/lib/kolla/config_files/ca.crt", "dest": "/etc/nova/ssl/ca.crt", "owner": "nova", "perm": "0644"}], "permissions": [{"path": "/var/log/kolla/nova", "owner": "nova:kolla", "recurse": true}, {"path": "/var/lib/nova", "owner": "nova:nova"}]}
      |""".stripMargin
  private val ovsConfigJson =
    """{"command": "neutron-openvswitch-agent --config-file /etc/neutron/neutron.conf --config-file /etc/neutron/plugins/ml2/openvswitch_agent.ini", "config_files": [{"source": "/var/lib/kolla/config_files/neutron.conf", "dest": "/etc/neutron/neutron.conf", "owner": "neutron", "perm": "0600"}, {"source": "/var/lib/kolla/config_files/ca.crt", "dest": "/etc/neutron/ssl/ca.crt", "owner": "neutron", "perm": "0644"}, {"source": "/var/lib/kolla/config_files/openvswitch_agent.ini", "dest": "/etc/neutron/plugins/ml2/openvswitch_agent.ini", "owner": "neutron", "perm": "0600"}], "permissions": [{"path": "/var/log/kolla/neutron", "owner": "neutron:kolla", "recurse": true}, {"path": "/var/lib/neutron", "owner": "neutron:neutron", "recurse": true}]}
      |""".stripMargin

  // What the images must have; each check is a command that runs, and fails with the reason, only when the
  // image lacks it.
  private val novaImageOk =
    s"""podman run --rm --entrypoint sh $computeImage -c 'command -v nova-compute >/dev/null && test -f /etc/nova/rootwrap.conf'"""
  private val isoToolOk =
    s"""podman run --rm --entrypoint sh $computeImage -c 'command -v genisoimage >/dev/null || command -v mkisofs >/dev/null'"""
  private val sshImageOk =
    s"""podman run --rm --entrypoint sh $computeImage -c 'command -v ssh >/dev/null && command -v scp >/dev/null && [ "$$(getent passwd nova | cut -d: -f6)" = $novaStateDir ]'"""
  private val ovsRootwrapOk =
    s"""podman run --rm --entrypoint sh $ovsAgentImage -c 'test -f /etc/neutron/rootwrap.conf'"""
  private def failWith(message: String): String =
    s"""echo "$message" >&2
       |exit 1""".stripMargin

  // A short shell script, like orphera-nova-api: a token for admin from Keystone, then calls to the Nova and
  // Neutron APIs on the VIP.
  //   report        this node's nova-compute service is enabled and up, and its Open vSwitch agent alive
  //   hypervisors   one line per hypervisor Nova knows (state, status, vCPUs, memory)
  private val helperPath = "/usr/local/sbin/orphera-compute-api"
  private val helper: String =
    s"""#!/bin/sh
       |set -e
       |KS=https://$vip:5000/v3
       |NOVA=http://$vip:8774/v2.1
       |NEUTRON=http://$vip:9696/v2.0
       |CA=$caCert
       |val() { printf '%s' "$$1" | grep -o '"'"$$2"'": *"[^"]*"' | head -1 | cut -d'"' -f4; }
       |RESP=$$(curl -s --cacert $$CA -D - -H 'Content-Type: application/json' -d '{"auth":{"identity":{"methods":["password"],"password":{"user":{"name":"admin","domain":{"name":"Default"},"password":"${adminPassword.reveal}"}}},"scope":{"project":{"name":"admin","domain":{"name":"Default"}}}}}' $$KS/auth/tokens | tr -d '\\r')
       |TOKEN=$$(printf '%s\\n' "$$RESP" | awk -F': ' 'tolower($$1)=="x-subject-token"{print $$2}')
       |[ -n "$$TOKEN" ] || { echo "no token from Keystone" >&2; exit 1; }
       |get() { curl -sf -H "X-Auth-Token: $$TOKEN" "$$1"; }
       |case "$$1" in
       |  report)
       |    H=$$(hostname -s)
       |    S=$$(get "$$NOVA/os-services?binary=nova-compute&host=$$H") || { echo "nova service list failed" >&2; exit 1; }
       |    STATE=$$(val "$$S" state); STATUS=$$(val "$$S" status)
       |    echo "nova-compute on $$H: state=$${STATE:-missing} status=$${STATUS:-missing}"
       |    A=$$(get "$$NEUTRON/agents?binary=neutron-openvswitch-agent&host=$$H") || { echo "neutron agent list failed" >&2; exit 1; }
       |    ALIVE=$$(printf '%s' "$$A" | grep -oE '"alive": *(true|false)' | head -1 | sed 's/.*: *//')
       |    echo "neutron-openvswitch-agent on $$H: alive=$${ALIVE:-missing}"
       |    [ "$$STATE" = up ] && [ "$$STATUS" = enabled ] && [ "$$ALIVE" = true ]
       |    ;;
       |  hypervisors)
       |    BODY=$$(get "$$NOVA/os-hypervisors/detail") || { echo "hypervisor list failed" >&2; exit 1; }
       |    str() { printf '%s' "$$BODY" | grep -o '"'"$$1"'": *"[^"]*"' | cut -d'"' -f4; }
       |    num() { printf '%s' "$$BODY" | grep -o '"'"$$1"'": *[0-9]*' | sed 's/.*: *//'; }
       |    str hypervisor_hostname > /tmp/.orphera-h1.$$$$; str state > /tmp/.orphera-h2.$$$$; str status > /tmp/.orphera-h3.$$$$
       |    num vcpus > /tmp/.orphera-h4.$$$$; num memory_mb > /tmp/.orphera-h5.$$$$
       |    paste -d' ' /tmp/.orphera-h1.$$$$ /tmp/.orphera-h2.$$$$ /tmp/.orphera-h3.$$$$ /tmp/.orphera-h4.$$$$ /tmp/.orphera-h5.$$$$ | while read -r A B C D E; do echo "hypervisor $$A state=$$B status=$$C vcpus=$$D memory_mb=$$E"; done
       |    echo "hypervisors: $$(wc -l < /tmp/.orphera-h1.$$$$)"
       |    rm -f /tmp/.orphera-h?.$$$$
       |    ;;
       |  *) echo "usage: orphera-compute-api report | hypervisors" >&2; exit 1 ;;
       |esac
       |""".stripMargin

  private val reportsIn = s"$helperPath report >/dev/null 2>&1"
  private val waitReportsIn =
    s"""for i in $$(seq 1 36); do
       |  if $helperPath report >/dev/null 2>&1; then $helperPath report; exit 0; fi
       |  sleep 5
       |done
       |$helperPath report
       |exit 1""".stripMargin

  def describe(target: Node): List[ApplyResource] =
    val host = target.name
    val ip = members.toMap.apply(host)
    val novaConfText = novaConf(host, ip).render
    val neutronConfText = neutronConf(host).render
    val ovsIniText = ovsAgentIni(ip).render

    val kvm = command(
      "check that the VM has hardware virtualization",
      kvmMissingScript,
      unless = kvmPresent
    )
    val tools = hostPackages.map(p => pkg(p, updateCache = true))
    val podman = tools(0)

    // libvirtd from the host package. The container's nova user (uid 42436) must exist on the host, because
    // libvirtd looks the caller's uid up to build its identity. The socket's mode is set in a drop-in for
    // libvirtd.socket (Ubuntu's systemd creates the socket), and polkit is off (auth_unix_rw/ro = "none").
    val kollaGroup = group("nova-kolla", gid = 42436, system = true)
    // Its home is the nova user's home in the container, and it has a shell, so that the other compute node's
    // `ssh ... mkdir` and `scp` can log in as it (see the SSH resources below); the account has no password.
    val kollaUser = user(
      sshAccount,
      uid = 42436,
      group = "nova-kolla",
      home = novaStateDir,
      shell = "/bin/sh",
      system = true
    ).after(kollaGroup)
    val socketDir = directory(
      "/etc/systemd/system/libvirtd.socket.d",
      mode = "0755",
      owner = "root",
      group = "root"
    ).after(tools*)
    val libvirtd = service("libvirtd.service")
    val socketMode = file(
      "/etc/systemd/system/libvirtd.socket.d/orphera.conf",
      "[Socket]\nSocketMode=0777\n",
      mode = "0644",
      owner = "root",
      group = "root"
    ).after(socketDir)
    val libvirtSettings = List(
      lineInFile(
        "/etc/libvirt/libvirtd.conf",
        """unix_sock_rw_perms = "0777"""",
        matching = "^unix_sock_rw_perms"
      ),
      lineInFile(
        "/etc/libvirt/libvirtd.conf",
        """auth_unix_rw = "none"""",
        matching = "^auth_unix_rw "
      ),
      lineInFile(
        "/etc/libvirt/libvirtd.conf",
        """auth_unix_ro = "none"""",
        matching = "^auth_unix_ro "
      )
    ).map(_.after(tools*).notifies(libvirtd))
    // The package starts libvirtd.service (and its dnsmasq) at install time. systemd then refuses to
    // (re)start libvirtd.socket while its service is active ("Socket service libvirtd.service already
    // active, refusing"), so a plain restart of the socket for the new drop-in fails. The service and the
    // three sockets are stopped together and the sockets started again, which makes the socket with mode
    // 0777; the service is then started by the first connection or by the resource below. The pkill pattern
    // has its first letter in brackets so that it does not match the shell running this very script (a plain
    // pattern killed the script with exit 143).
    val libvirtSockets = command(
      "restart libvirt's sockets with the world-accessible mode",
      libvirtSocketsScript,
      unless = libvirtSocketsReady,
      timeout = 120
    ).after((socketMode :: kollaUser :: libvirtSettings)*)
    val libvirtRunning = libvirtd.after(libvirtSockets)
    val libvirt = command(
      "wait for libvirtd; remove its default network",
      libvirtScript,
      unless = libvirtReady,
      timeout = 120
    ).after(libvirtRunning)
    // The libvirt secret that holds the key of client.prod-cinder (see rbdSecretUuid).
    val cephSecret = libvirtSecret(
      "define the libvirt secret for the Ceph volumes",
      rbdSecretUuid,
      "ceph",
      s"client.${ProdSite.cephCinderUser} secret",
      cephKey
    ).after(libvirt)

    // The provisioning gave the NIC an address (netplan, from cloud-init); Neutron needs plain layer 2.
    val addressless = addresslessNic(
      s"make $providerNic an address-less layer-2 port",
      providerNic
    ).after(tools*)
    val nicUp = command(
      s"bring the link of $providerNic up",
      s"ip link set $providerNic up",
      unless = s"ip -br link show $providerNic | grep -qw UP",
      timeout = 30
    ).after(addressless)
    // Open vSwitch comes from the host (apt). br-provider's only physical port is the provider NIC; the OVS
    // agent in the container creates br-int and the patch ports.
    val ovsHost = service("openvswitch-switch.service").after(tools*)
    val ovsLoopback = ovsManager(
      "let nova-compute reach Open vSwitch over loopback TCP",
      "ptcp:6640:127.0.0.1"
    ).after(ovsHost)
    val bridge = ovsBridge(
      s"create $providerBridge with $providerNic as its port",
      providerBridge,
      List(providerNic)
    ).after(nicUp, ovsLoopback)

    val mirrorDir = directory("/etc/containers/registries.conf.d").after(podman)
    val mirror = file(
      "/etc/containers/registries.conf.d/orphera-kolla-cache.conf",
      registryMirror,
      mode = "0644"
    ).after(mirrorDir)
    val pulled = pullImages(
      "pull the Nova compute and Neutron OVS agent images",
      images,
      hint =
        "the Image(...) values novaCompute and ovsAgent in prod_nova_compute.scala",
      timeout = 2400
    ).after(podman, mirror)

    val novaLogDirectory = directory(novaLogDir)
    val neutronLogDirectory = directory(neutronLogDir)
    val novaState = directory(novaStateDir)
    val neutronState = directory(neutronStateDir)

    val novaImage = command(
      s"$computeImage has nova-compute and its rootwrap config",
      failWith(
        s"nova-compute or /etc/nova/rootwrap.conf not found in $computeImage - see prod_nova_compute.scala"
      ),
      unless = novaImageOk
    ).after(pulled)
    val isoTool = command(
      s"$computeImage has genisoimage or mkisofs (config drives)",
      failWith(
        s"neither genisoimage nor mkisofs is in $computeImage, which config drives need"
      ),
      unless = isoToolOk
    ).after(pulled)
    val ovsImage = command(
      s"$ovsAgentImage has the Neutron rootwrap config",
      failWith(s"/etc/neutron/rootwrap.conf not found in $ovsAgentImage"),
      unless = ovsRootwrapOk
    ).after(pulled)

    // ---- the Open vSwitch agent ----
    val ovsUnit = service(ovsAgent.unitName)
    val ovsDirRes = directory(ovsDir, mode = "0755")
    val ovsNeutronConf = secretFile(
      s"$ovsDir/neutron.conf",
      Secret(neutronConfText), // it holds the message bus password
      mode = "0640",
      owner = "root",
      group = "root"
    ).after(ovsDirRes).notifies(ovsUnit)
    val ovsIni = file(
      s"$ovsDir/openvswitch_agent.ini",
      ovsIniText,
      mode = "0640",
      owner = "root",
      group = "root"
    ).after(ovsDirRes).notifies(ovsUnit)
    val ovsCa = file(
      s"$ovsDir/ca.crt",
      caPem.reveal,
      mode = "0644",
      owner = "root",
      group = "root"
    ).after(ovsDirRes).notifies(ovsUnit)
    val ovsJson = file(
      s"$ovsDir/config.json",
      ovsConfigJson,
      mode = "0644",
      owner = "root",
      group = "root"
    ).after(ovsDirRes).notifies(ovsUnit)
    val ovsUnitFile = file(
      ovsAgent.unitPath,
      ovsAgent.render,
      mode = "0644",
      owner = "root",
      group = "root"
    ).notifies(ovsUnit)
    val ovsResources =
      List(ovsDirRes, ovsNeutronConf, ovsIni, ovsCa, ovsJson, ovsUnitFile)

    // ---- nova-compute ----
    val novaUnit = service(novaCompute.unitName)
    val novaDirRes = directory(novaDir, mode = "0755")
    val novaConfFile = secretFile(
      s"$novaDir/nova.conf",
      Secret(novaConfText), // it holds the message bus and service passwords
      mode = "0640",
      owner = "root",
      group = "root"
    ).after(novaDirRes).notifies(novaUnit)
    val novaCa = file(
      caCert,
      caPem.reveal,
      mode = "0644",
      owner = "root",
      group = "root"
    ).after(novaDirRes).notifies(novaUnit)
    val novaJson = file(
      s"$novaDir/config.json",
      novaConfigJson,
      mode = "0644",
      owner = "root",
      group = "root"
    ).after(novaDirRes).notifies(novaUnit)
    val novaUnitFile = file(
      novaCompute.unitPath,
      novaCompute.render,
      mode = "0644",
      owner = "root",
      group = "root"
    ).notifies(novaUnit)
    val novaResources =
      List(novaDirRes, novaConfFile, novaCa, novaJson, novaUnitFile)

    // ---- SSH between the compute nodes (resize and cold migration) ----
    // The container sees /var/lib/nova as the nova user's home, so ~/.ssh there is the client's; on the host the
    // same directory is the home of nova-kolla, whose authorized_keys the other node's nova logs in with. sshd
    // wants the files owned by the account (uid 42436 either way) and not readable by others.
    val computeIps = members.map(_._2)
    val peers = computeIps.filter(_ != ip)
    val authorizedLine =
      s"""from="${computeIps.mkString(",")}",restrict $sshPub"""
    val sshConfigText =
      s"""Host ${computeIps.mkString(" ")}
         |    User $sshAccount
         |    IdentityFile $sshDir/id_ed25519
         |    IdentitiesOnly yes
         |    BatchMode yes
         |    StrictHostKeyChecking accept-new
         |    ConnectTimeout 10
         |""".stripMargin
    val sshHome = directory(
      sshDir,
      mode = "0700",
      owner = sshAccount,
      group = sshAccount
    ).after(novaState, kollaUser)
    val sshPrivate = secretFile(
      s"$sshDir/id_ed25519",
      sshKey,
      mode = "0600",
      owner = sshAccount,
      group = sshAccount
    ).after(sshHome)
    val sshAuthorized = secretFile(
      s"$sshDir/authorized_keys",
      Secret(authorizedLine + "\n"),
      mode = "0600",
      owner = sshAccount,
      group = sshAccount
    ).after((sshHome :: tools)*)
    val sshConfig = file(
      s"$sshDir/config",
      sshConfigText,
      mode = "0600",
      owner = sshAccount,
      group = sshAccount
    ).after(sshHome)
    val sshImage = command(
      s"$computeImage has ssh and scp, and the nova user's home is $novaStateDir",
      failWith(
        s"ssh or scp is missing in $computeImage, or its nova user's home is not $novaStateDir: resize between compute nodes needs both - see prod_nova_compute.scala"
      ),
      unless = sshImageOk
    ).after(pulled)

    val helperFile = secretFile(
      helperPath,
      Secret(helper), // it holds the admin password
      mode = "0700",
      owner = "root",
      group = "root"
    ).after(novaCa)

    // The agent first, then nova-compute (which wants libvirtd and the OVS manager on 127.0.0.1:6640).
    val ovsRunning = ovsUnit.after(
      (pulled :: bridge :: ovsImage :: neutronLogDirectory :: neutronState ::
        List(ovsNeutronConf, ovsIni, ovsCa, ovsJson, ovsUnitFile))*
    )
    val novaRunning = novaUnit.after(
      (ovsRunning :: kvm :: libvirt :: cephSecret :: bridge :: novaImage :: isoTool ::
        novaLogDirectory :: novaState :: List(
          novaConfFile,
          novaCa,
          novaJson,
          novaUnitFile
        ))*
    )

    // What this node can check alone (the other node may not have been applied yet): the nova user in the
    // container can read its key, and the ssh config names the account for the other nodes. The login itself is
    // tried by hand, from each node to the other (docs/PROD-CLOUD.md).
    val sshReady = command(
      "the nova user in the nova-compute container can use its SSH key and config",
      failWith(
        s"the nova user in the nova-compute container cannot read $sshDir/id_ed25519 or its ssh config does not name the account $sshAccount for ${peers.mkString(", ")}: resize between compute nodes needs both"
      ),
      unless =
        s"""podman exec --user nova ${novaCompute.name.value} sh -c 'ssh-keygen -y -f $sshDir/id_ed25519 >/dev/null && ssh -G ${peers.headOption
            .getOrElse(ip)} | grep -qx "user $sshAccount"'""",
      timeout = 60
    ).after(sshPrivate, sshConfig, novaRunning)

    val reporting = command(
      "nova-compute and the OVS agent report in",
      waitReportsIn,
      unless = reportsIn,
      timeout = 240
    ).after(helperFile, ovsRunning, novaRunning)

    tools ++ List(
      kvm,
      kollaGroup,
      kollaUser,
      socketDir,
      socketMode
    ) ++ libvirtSettings ++ List(
      libvirtSockets,
      libvirtRunning,
      libvirt,
      cephSecret,
      addressless,
      nicUp,
      ovsHost,
      ovsLoopback,
      bridge,
      mirrorDir,
      mirror,
      pulled,
      novaLogDirectory,
      neutronLogDirectory,
      novaState,
      neutronState,
      novaImage,
      isoTool,
      ovsImage
    ) ++ ovsResources ++ novaResources ++ List(
      sshHome,
      sshPrivate,
      sshAuthorized,
      sshConfig,
      sshImage,
      sshReady,
      helperFile,
      ovsRunning,
      novaRunning,
      reporting
    )
