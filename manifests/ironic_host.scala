// SPDX-License-Identifier: Apache-2.0

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

import scala.jdk.CollectionConverters.*

import io.circe.yaml.parser
import orphera.orchestrator.*
import orphera.orchestrator.kolla.*

// The standalone Ironic host on iro0 (docs/IRONIC-DESIGN.md, sections 1, 2 and 4; phase 1), as a declarative
// description. No Nova, Neutron, Glance or Keystone: the API takes HTTP basic auth, the API and the conductor talk
// JSON-RPC to each other, Orphera manages the DHCP server, and images are served over plain HTTP.
//
//   orphera apply manifests/ironic_database.scala      # the ironic database and user on Galera (tst3)
//   orphera apply manifests/ironic_host.scala --check
//   orphera apply manifests/ironic_host.scala
//   manifests/test_ironic_host.sh                      # the checks of phase 1 (auth, drivers, dnsmasq, files)
//
// Three commands, each for something with no typed kind: the deploy ramdisk (checked against a checksum file
// published beside it, not a pinned one), the htpasswd file (bcrypt, so it is rewritten only when the password
// no longer verifies), and `ironic-dbsync upgrade` (a migration, guarded by a stamp and the `nodes` table).
//
// iro0 is a VM made the present way (config/iro0.yaml: mk-new-and-empty.sh iro0): nic0 10.10.1.80 on the lab
// network, enp2s0 10.10.4.10 on the provisioning network (VLAN 104, br-net104 on gs9).
//
// What it builds on iro0:
//   - ironic-api        Kolla 2025.1 container, port 6385 on every address: the operators' API (HTTP basic,
//                       user `ironic`, password the secret `ironic/api`) and the deploy ramdisk's lookup and
//                       heartbeat calls, which Ironic serves without a password
//   - ironic-conductor  Kolla 2025.1 container: power and boot device over IPMI (`ipmi` hardware type), iPXE
//                       boot, `direct` deploy. JSON-RPC on 127.0.0.1:8089 only, with the same basic auth
//   - nginx (package)   http://10.10.4.10:8080/ serving /var/lib/ironic/httpboot: Ironic's boot.ipxe and per-node
//                       scripts, the deploy ramdisk (ipa/) and the OS images (images/)
//   - dnsmasq (package) DHCP and TFTP on enp2s0 only, no DNS (port=0). It answers only MACs listed in
//                       /etc/ironic-dnsmasq/hosts.d/orphera (dhcp-ignore=tag:!known): the pxe MAC of every
//                       VM config with provisioned: ironic, rewritten from the configs on each run. A BIOS machine gets undionly.kpxe, a UEFI one snponly.efi (from the
//                       `ipxe` package, by TFTP), and iPXE then fetches boot.ipxe over HTTP. No router or DNS
//                       server is handed out, so a node in the ramdisk talks only to iro0
//   - the deploy ramdisk: Ironic Python Agent, CentOS Stream 9, stable/2025.1, from tarballs.opendev.org, checked
//                       against the .sha256 files published beside it (those files are rebuilt from time to time,
//                       so the checksum is not pinned here; the files on iro0 are kept until removed)
//   - the OS images of catalogues/os-images.yaml, each checked against its pinned sha256
//
// The database is the lab Galera cluster through its VIP (decision D3; ironic_database.scala). Secrets made on
// first use: ironic/db, ironic/api.
//
// Facts about Ironic this was written from, to check if a run fails: the console scripts ironic-api,
// ironic-conductor and ironic-dbsync are in the Kolla images; `[DEFAULT]auth_strategy =
// http_basic` reads an htpasswd file of bcrypt entries (`htpasswd -B`); `rpc_transport = json-rpc` makes the API
// call the conductor at http://<conductor host>:<[json_rpc]port>, so the conductor's `host` is 127.0.0.1 here;
// `[service_catalog]endpoint_override` is the API URL the ramdisk is given; `[dhcp]dhcp_provider = none` leaves
// DHCP to us; the conductor writes boot.ipxe into `[deploy]http_root` when it starts with iPXE enabled; Ubuntu's
// `ipxe` package has /usr/lib/ipxe/undionly.kpxe and /usr/lib/ipxe/snponly.efi as regular files (its ipxe.efi is a
// symlink to /boot/ipxe.efi, which a typed copy refuses; snponly.efi, which drives the NIC through the firmware's own
// network driver, is also the UEFI binary Ironic recommends). Not compiled or run where this was
// written.
object ironic_host extends OrpheraApply:
  import Resources.*

  private val node = "iro0"
  private val provIp = "10.10.4.10"
  private val provNic = "enp2s0"
  private val dhcpFirst = "10.10.4.100"
  private val dhcpLast = "10.10.4.199"
  private val apiPort = 6385
  private val rpcPort = 8089
  private val httpPort = 8080

  override def nodes: List[String] = List(node)

  // Keep in step with ironic_database.scala.
  private val vip = "10.10.5.100"
  private val dbName = "ironic"
  private val dbUser = "ironic"
  private val dbPassword = Secrets.secret("ironic/db")
  private val apiUser = "ironic"
  private val apiPassword = Secrets.secret("ironic/api")

  // Keep in step with manila_single_node.scala / kolla_cache.scala.
  private val registry = "quay.io/openstack.kolla"
  private val cacheHostPort = "tst9.ljalbinson.com:5000"

  private val confRoot = "/etc/kolla"
  private val logDir = "/var/log/kolla/ironic"
  private val varDir = "/var/lib/ironic"
  private val httpRoot = s"$varDir/httpboot"
  private val tftpRoot = s"$varDir/tftpboot"
  private val ipaDir = s"$httpRoot/ipa"
  private val imagesDir = s"$httpRoot/images"
  private val stateDir = "/var/lib/orphera/ironic"
  private val dnsmasqHosts = "/etc/ironic-dnsmasq/hosts.d"
  private val htpasswd = s"$confRoot/ironic-api/htpasswd"

  private val httpUrl = s"http://$provIp:$httpPort"
  private val apiUrl = s"http://$provIp:$apiPort"

  // The deploy ramdisk (Ironic Python Agent).
  private val ipaBase =
    "https://tarballs.opendev.org/openstack/ironic-python-agent/dib/files"
  private val ipaName = "ipa-centos9-stable-2025.1"

  // ---- the OS catalogue -------------------------------------------------

  private final case class OsImage(
      key: String,
      source: String,
      file: String,
      sha256: String
  )

  private val catalogueFile: String =
    Paths
      .get(
        sys.env
          .get("ORPHERA_CATALOGUES")
          .map(_.trim)
          .filter(_.nonEmpty)
          .getOrElse("catalogues"),
        "os-images.yaml"
      )
      .toString

  /** The images of catalogues/os-images.yaml; a file that cannot be read, or an
    * entry without source, file or sha256, stops the run before anything is
    * done.
    */
  private val osImages: List[OsImage] =
    val doc = scala.util
      .Try(Files.readString(Paths.get(catalogueFile), UTF_8))
      .toEither
      .left
      .map(e => s"cannot read $catalogueFile: ${e.getMessage}")
      .flatMap(text =>
        parser.parse(text).left.map(e => s"$catalogueFile: ${e.getMessage}")
      )
      .fold(sys.error, identity)
    doc.asObject.toList.flatMap(_.toList).map { (key, entry) =>
      def field(name: String): String =
        entry.hcursor
          .downField(name)
          .focus
          .flatMap(_.asString)
          .map(_.trim)
          .filter(_.nonEmpty)
          .getOrElse(sys.error(s"$catalogueFile: $key has no $name"))
      val image = OsImage(key, field("source"), field("file"), field("sha256"))
      require(
        image.file.matches("[A-Za-z0-9][A-Za-z0-9._+-]*"),
        s"$catalogueFile: $key: file must be a plain file name: ${image.file}"
      )
      require(
        image.sha256.matches("[0-9a-f]{64}"),
        s"$catalogueFile: $key: sha256 must be 64 lower-case hex digits"
      )
      image
    }

  // ---- the nodes dnsmasq answers -----------------------------------------

  private val configDir: String =
    sys.env
      .get("ORPHERA_CONFIG_DIR")
      .map(_.trim.stripPrefix("file://"))
      .filter(_.nonEmpty)
      .getOrElse("config")

  /** One dhcp-host line (`<pxe mac>,<name>`) for every VM config with
    * provisioned: ironic: the only machines dnsmasq answers.
    */
  private val dnsmasqHostLines: List[String] =
    val paths = scala.util.Using
      .resource(Files.list(Paths.get(configDir)))(
        _.iterator().asScala.toList
      )
      .filter(p => Files.isRegularFile(p) && p.toString.endsWith(".yaml"))
      .map(_.toString)
      .sorted
    paths
      .flatMap(p => ConfigYaml.load(p).toOption)
      .filter(_.provisioned == "ironic")
      .flatMap(vm => vm.pxe.map(x => s"${x.mac},${vm.hostname}"))

  private val dnsmasqHostsFile =
    s"""# Managed by Orphera (ironic_host.scala): the provisioning NIC of every VM config with provisioned: ironic.
       |# dnsmasq answers only these MACs (dhcp-ignore=tag:!known) and rereads this file when it changes.
       |${dnsmasqHostLines.mkString("\n")}
       |""".stripMargin

  // ---- the containers ---------------------------------------------------

  private def kolla(service: String): Image =
    Image(service, Release.R2025_1, Base.UbuntuNoble, registry)

  private def ironicContainer(service: String): Container =
    Container(
      name = ContainerName(service),
      image = kolla(service),
      mounts = List(
        Mount(s"$confRoot/$service", "/var/lib/kolla/config_files"),
        Mount(logDir, "/var/log/kolla/ironic", Access.ReadWrite)
      ) ++ (if service == "ironic-conductor" then
              List(Mount(varDir, varDir, Access.ReadWrite))
            else Nil),
      env = List("KOLLA_CONFIG_STRATEGY" -> "COPY_ALWAYS")
    )

  // The conductor first, the API last.
  private val serviceNames = List("ironic-conductor", "ironic-api")
  private val containers: List[Container] = serviceNames.map(ironicContainer)
  private val apiImage = kolla("ironic-api").ref
  private val images = containers.map(_.image.ref)

  private val hostPackages =
    List("podman", "curl", "ca-certificates", "apache2-utils", "ipxe", "nginx")

  // The Kolla caches as mirrors of quay.io (podman registries.conf.d drop-in), as for the other services.
  private val registryMirror =
    s"""[[registry]]
       |prefix = "quay.io"
       |location = "quay.io"
       |
       |[[registry.mirror]]
       |location = "tst21.ljalbinson.com:5000"
       |insecure = true
       |
       |[[registry.mirror]]
       |location = "$cacheHostPort"
       |insecure = true
       |""".stripMargin

  // ---- configuration ----------------------------------------------------

  // ironic.conf, plain text; the same file goes to both containers.
  private val ironicConf: String =
    s"""# Managed by Orphera (ironic_host.scala); docs/IRONIC-DESIGN.md
       |[DEFAULT]
       |auth_strategy = http_basic
       |http_basic_auth_user_file = /etc/ironic/htpasswd
       |rpc_transport = json-rpc
       |host = 127.0.0.1
       |my_ip = $provIp
       |log_dir = /var/log/kolla/ironic
       |use_stderr = true
       |enabled_hardware_types = ipmi
       |enabled_boot_interfaces = ipxe,pxe
       |enabled_deploy_interfaces = direct,ramdisk
       |enabled_inspect_interfaces = agent,no-inspect
       |enabled_management_interfaces = ipmitool
       |enabled_power_interfaces = ipmitool
       |enabled_network_interfaces = noop
       |enabled_raid_interfaces = agent,no-raid
       |enabled_vendor_interfaces = ipmitool,no-vendor
       |enabled_console_interfaces = no-console
       |enabled_bios_interfaces = no-bios
       |enabled_rescue_interfaces = no-rescue
       |default_boot_interface = ipxe
       |default_deploy_interface = direct
       |default_network_interface = noop
       |default_inspect_interface = no-inspect
       |default_raid_interface = no-raid
       |default_rescue_interface = no-rescue
       |
       |[api]
       |host_ip = 0.0.0.0
       |port = $apiPort
       |
       |[json_rpc]
       |auth_strategy = http_basic
       |http_basic_auth_user_file = /etc/ironic/htpasswd
       |auth_type = http_basic
       |username = $apiUser
       |password = ${apiPassword.reveal}
       |host_ip = 127.0.0.1
       |port = $rpcPort
       |
       |[database]
       |connection = mysql+pymysql://$dbUser:${dbPassword.reveal}@$vip:3306/$dbName
       |
       |[conductor]
       |automated_clean = false
       |deploy_kernel = $httpUrl/ipa/ipa.kernel
       |deploy_ramdisk = $httpUrl/ipa/ipa.initramfs
       |deploy_callback_timeout = 1800
       |
       |[deploy]
       |http_url = $httpUrl
       |http_root = $httpRoot
       |erase_devices_priority = 0
       |erase_devices_metadata_priority = 10
       |
       |[agent]
       |image_download_source = http
       |
       |[pxe]
       |tftp_root = $tftpRoot
       |# The default, /tftpboot/master_images, is outside the conductor's mounts, and its user cannot create it.
       |tftp_master_path = $tftpRoot/master_images
       |tftp_server = $provIp
       |
       |[service_catalog]
       |auth_type = none
       |endpoint_override = $apiUrl
       |
       |[dhcp]
       |dhcp_provider = none
       |
       |[oslo_concurrency]
       |lock_path = $varDir/tmp
       |""".stripMargin

  private val commonFiles =
    """{"source": "/var/lib/kolla/config_files/ironic.conf", "dest": "/etc/ironic/ironic.conf", "owner": "ironic", "perm": "0600"}, {"source": "/var/lib/kolla/config_files/htpasswd", "dest": "/etc/ironic/htpasswd", "owner": "ironic", "perm": "0600"}"""
  private val logPermission =
    """{"path": "/var/log/kolla/ironic", "owner": "ironic:kolla", "recurse": true}"""
  private val apiConfigJson =
    s"""{"command": "ironic-api --config-file /etc/ironic/ironic.conf", "config_files": [$commonFiles], "permissions": [$logPermission]}
       |""".stripMargin
  private val conductorConfigJson =
    s"""{"command": "ironic-conductor --config-file /etc/ironic/ironic.conf", "config_files": [$commonFiles], "permissions": [$logPermission, {"path": "$varDir", "owner": "ironic:ironic", "recurse": true}]}
       |""".stripMargin

  // nginx: the HTTP server on the provisioning address only.
  private val nginxSite =
    s"""# Managed by Orphera (ironic_host.scala)
       |server {
       |    listen $provIp:$httpPort;
       |    server_name _;
       |    root $httpRoot;
       |    autoindex off;
       |    access_log /var/log/nginx/ironic-http.access.log;
       |    error_log /var/log/nginx/ironic-http.error.log;
       |    location / {
       |        try_files $$uri =404;
       |    }
       |}
       |""".stripMargin

  // dnsmasq: DHCP and TFTP on the provisioning NIC, for listed MACs only. Written before the package is
  // installed, so that its first start already has port=0 and does not collide with systemd-resolved on port 53.
  private val dnsmasqConf =
    s"""# Managed by Orphera (ironic_host.scala); docs/IRONIC-DESIGN.md, section 1
       |port=0
       |interface=$provNic
       |bind-interfaces
       |dhcp-range=$dhcpFirst,$dhcpLast,255.255.255.0,10m
       |# No router and no DNS server: a node in the deploy ramdisk talks only to $provIp.
       |dhcp-option=3
       |dhcp-option=6
       |# Only the MACs written to $dnsmasqHosts (one dhcp-host line per node) are answered.
       |dhcp-hostsdir=$dnsmasqHosts
       |dhcp-ignore=tag:!known
       |enable-tftp
       |tftp-root=$tftpRoot
       |dhcp-userclass=set:ipxe,iPXE
       |dhcp-match=set:ipxe,175
       |dhcp-match=set:efi64,option:client-arch,7
       |dhcp-match=set:efi64,option:client-arch,9
       |dhcp-boot=tag:ipxe,$httpUrl/boot.ipxe
       |dhcp-boot=tag:!ipxe,tag:efi64,snponly.efi,,$provIp
       |dhcp-boot=tag:!ipxe,tag:!efi64,undionly.kpxe,,$provIp
       |log-dhcp
       |""".stripMargin

  // ---- the htpasswd file -------------------------------------------------

  // bcrypt salts differ each time, so the file is written only when the password no longer verifies against it.
  private val htpasswdCurrent =
    s"""[ -s $htpasswd ] && printf '%s' '${apiPassword.reveal}' | htpasswd -v -i $htpasswd $apiUser >/dev/null 2>&1"""
  private val htpasswdWrite =
    s"""set -e
       |umask 077
       |printf '%s' '${apiPassword.reveal}' | htpasswd -n -i -B $apiUser > $htpasswd.new
       |mv $htpasswd.new $htpasswd
       |echo "wrote $htpasswd for the user $apiUser"""".stripMargin

  // ---- the deploy ramdisk ------------------------------------------------

  private val ipaCurrent =
    s"""cd $ipaDir 2>/dev/null || exit 1
       |for f in kernel initramfs; do
       |  [ -s ipa.$$f ] && [ -s ipa.$$f.sha256 ] || exit 1
       |  [ "$$(cut -d' ' -f1 ipa.$$f.sha256)" = "$$(sha256sum ipa.$$f | cut -d' ' -f1)" ] || exit 1
       |done""".stripMargin
  private val ipaFetch =
    s"""set -e
       |heartbeat() { "$$@" & P=$$!; N=0; while kill -0 $$P 2>/dev/null; do sleep 1; N=$$((N+1)); if [ $$((N % 20)) -eq 0 ]; then echo "still downloading ($$(date +%H:%M:%S))"; fi; done; wait $$P; }
       |mkdir -p $ipaDir
       |cd $ipaDir
       |for f in kernel initramfs; do
       |  rm -f ipa.$$f.part ipa.$$f.sha256.part
       |  curl -fsSL --retry 3 --connect-timeout 30 -o ipa.$$f.sha256.part $ipaBase/$ipaName.$$f.sha256
       |  heartbeat curl -fsSL --retry 3 --connect-timeout 30 -o ipa.$$f.part $ipaBase/$ipaName.$$f
       |  want=$$(cut -d' ' -f1 ipa.$$f.sha256.part)
       |  got=$$(sha256sum ipa.$$f.part | cut -d' ' -f1)
       |  if [ "$$want" != "$$got" ]; then
       |    rm -f ipa.$$f.part ipa.$$f.sha256.part
       |    echo "$ipaName.$$f: sha256 $$got, the published one is $$want" >&2
       |    exit 1
       |  fi
       |  mv ipa.$$f.part ipa.$$f
       |  mv ipa.$$f.sha256.part ipa.$$f.sha256
       |  echo "ipa.$$f: $$(du -h ipa.$$f | cut -f1), sha256 $$got"
       |done""".stripMargin

  // ---- the database sync -------------------------------------------------

  private val dbSyncScript =
    s"""set -e
       |podman run --rm --network host --user root --entrypoint ironic-dbsync -v $confRoot/ironic-api/ironic.conf:/etc/ironic/ironic.conf:ro,z -v $logDir:/var/log/kolla/ironic:z $apiImage --config-file /etc/ironic/ironic.conf upgrade
       |echo "ironic database upgraded"""".stripMargin

  // Runs a Python snippet in the ironic-api image with the interpreter of ironic-dbsync, which has pymysql.
  private def dbProbe(body: String): String =
    s"""podman run --rm -i --network host --entrypoint sh $apiImage -c 'exec $$(head -1 "$$(command -v ironic-dbsync)" | sed "s/^#!//") -' >/dev/null 2>&1 <<'PYEOF'
       |import sys, pymysql
       |try:
       |    c = pymysql.connect(host='$vip', user='$dbUser', password='${dbPassword.reveal}', database='$dbName')
       |$body
       |except Exception:
       |    sys.exit(1)
       |PYEOF""".stripMargin

  private val dbStamp = Resource.sha256(dbSyncScript + ironicConf)
  private val dbCurrent =
    s"""[ "$$(cat $stateDir/db.stamp 2>/dev/null)" = "$dbStamp" ] &&
       |${dbProbe(
        "    c.cursor().execute('SELECT COUNT(*) FROM nodes')"
      )}""".stripMargin
  private val dbSyncWithStamp =
    s"""$dbSyncScript
       |echo $dbStamp > $stateDir/db.stamp""".stripMargin

  // ---- the description --------------------------------------------------

  def describe(target: Node): List[ApplyResource] =
    val tools = hostPackages.map(p => pkg(p, updateCache = true))
    val podman = tools(0)
    val htpasswdTool = tools(3)
    val ipxeTool = tools(4)
    val nginxPkg = tools(5)

    val mirrorDir = directory("/etc/containers/registries.conf.d").after(podman)
    val mirror = file(
      "/etc/containers/registries.conf.d/orphera-kolla-cache.conf",
      registryMirror,
      mode = "0644"
    ).after(mirrorDir)
    val pulled = pullImages(
      "pull the Ironic images",
      images,
      hint = "the Image(...) values in ironic_host.scala",
      timeout = 2400
    ).after(podman, mirror)

    // Directories. /var/lib/ironic and what is under it are owned by the conductor's user once it starts (its
    // config.json says so); no owner is set here, so the two do not fight.
    val logDirectory = directory(logDir)
    val stateDirectory = directory(stateDir)
    val var0 = directory(varDir, mode = "0755")
    // Kolla's start script for Ironic stops the container when its temporary directory is not mode 0700: it tries
    // `sudo chmod 700`, which the image's sudo rules refuse.
    val tmpDirectory = directory(s"$varDir/tmp", mode = "0700").after(var0)
    val http0 = directory(httpRoot, mode = "0755").after(var0)
    val tftp0 = directory(tftpRoot, mode = "0755").after(var0)
    val ipa0 = directory(ipaDir, mode = "0755").after(http0)
    val images0 = directory(imagesDir, mode = "0755").after(http0)

    // TFTP: the two iPXE binaries.
    val ipxeFiles = List("undionly.kpxe", "snponly.efi").map(f =>
      fileCopy(s"$tftpRoot/$f", s"/usr/lib/ipxe/$f", mode = "0644")
        .after(ipxeTool, tftp0)
    )

    // The deploy ramdisk and the OS images.
    val ipa = command(
      s"download the deploy ramdisk ($ipaName) and check it",
      ipaFetch,
      unless = ipaCurrent,
      timeout = 3600
    ).after(ipa0, tools(1))
    val osDownloads = osImages.map(i =>
      download(
        s"the ${i.key} image (${i.file})",
        i.source,
        s"$imagesDir/${i.file}",
        magic = "QFI",
        sha256 = i.sha256,
        timeout = 3600
      ).after(images0, tools(1))
    )

    // nginx.
    val nginxService = service("nginx")
    val nginxSiteFile = file(
      "/etc/nginx/sites-available/ironic-http",
      nginxSite,
      mode = "0644"
    ).after(nginxPkg).notifies(nginxService)
    val nginxEnabled = symlink(
      "/etc/nginx/sites-enabled/ironic-http",
      "/etc/nginx/sites-available/ironic-http"
    ).after(nginxSiteFile).notifies(nginxService)
    val nginxDefaultGone =
      absentSymlink("/etc/nginx/sites-enabled/default")
        .after(nginxPkg)
        .notifies(nginxService)
    val nginxRunning =
      nginxService.after(nginxSiteFile, nginxEnabled, nginxDefaultGone, http0)

    // dnsmasq: its configuration and the (empty) hosts directory before the package.
    val dnsmasqService = service("dnsmasq")
    val dnsmasqDir = directory("/etc/dnsmasq.d", mode = "0755")
    val hostsDir = directory(dnsmasqHosts, mode = "0755")
    val dnsmasqConfFile = file(
      "/etc/dnsmasq.d/ironic.conf",
      dnsmasqConf,
      mode = "0644"
    ).after(dnsmasqDir).notifies(dnsmasqService)
    val knownHosts = file(
      s"$dnsmasqHosts/orphera",
      dnsmasqHostsFile,
      mode = "0644"
    ).after(hostsDir)
    val dnsmasqPkg = pkg("dnsmasq", updateCache = true)
      .after(dnsmasqConfFile, hostsDir)
    val dnsmasqRunning =
      dnsmasqService.after(dnsmasqPkg, dnsmasqConfFile, hostsDir, tftp0)

    // Kolla config directories, one per service.
    val apiDir = directory(s"$confRoot/ironic-api", mode = "0755")
    val conductorDir = directory(s"$confRoot/ironic-conductor", mode = "0755")
    val units = containers.map(c => c.name.value -> service(c.unitName)).toMap
    def unit(name: String): ApplyResource =
      units.getOrElse(name, sys.error(s"no unit for $name"))

    val passwords = command(
      s"the API's htpasswd file (user $apiUser)",
      htpasswdWrite,
      unless = htpasswdCurrent,
      timeout = 60
    ).after(apiDir, htpasswdTool)
      .notifies(unit("ironic-api"), unit("ironic-conductor"))
    val conductorPasswords = fileCopy(
      s"$confRoot/ironic-conductor/htpasswd",
      htpasswd,
      mode = "0600",
      owner = "root",
      group = "root"
    ).after(passwords, conductorDir).notifies(unit("ironic-conductor"))

    def confFiles(name: String, dir: ApplyResource, json: String) =
      List(
        secretFile(
          s"$confRoot/$name/ironic.conf",
          Secret(ironicConf), // the database and API passwords
          mode = "0600",
          owner = "root",
          group = "root"
        ).after(dir).notifies(unit(name)),
        file(
          s"$confRoot/$name/config.json",
          json,
          mode = "0644",
          owner = "root",
          group = "root"
        ).after(dir).notifies(unit(name))
      )
    val apiFiles = confFiles("ironic-api", apiDir, apiConfigJson)
    val conductorFiles =
      confFiles("ironic-conductor", conductorDir, conductorConfigJson)

    val unitFiles = containers.map(c =>
      file(c.unitPath, c.render, mode = "0644", owner = "root", group = "root")
        .notifies(unit(c.name.value))
    )

    val dbSync = command(
      "ironic-dbsync upgrade",
      dbSyncWithStamp,
      unless = dbCurrent,
      timeout = 600
    ).after((pulled :: logDirectory :: stateDirectory :: apiFiles)*)

    val conductorRunning = unit("ironic-conductor").after(
      ((dbSync :: pulled :: logDirectory :: tmpDirectory :: http0 :: tftp0 ::
        conductorPasswords :: conductorFiles) ++ unitFiles)*
    )
    val apiRunning = unit("ironic-api").after(
      ((dbSync :: logDirectory :: passwords :: conductorRunning ::
        apiFiles) ++ unitFiles)*
    )

    // The API answers its root document without a password.
    val answering = waitForHttp(
      "ironic-api answers on its port",
      s"http://127.0.0.1:$apiPort/",
      timeout = 180,
      hint = "see 'journalctl -xeu orphera-ironic-api' and " + logDir
    ).after(apiRunning)
    // The conductor writes boot.ipxe when it starts, so this wait fails while the conductor does not run.
    // (Two waits: alsoUrls would accept either URL.)
    val serving = waitForHttp(
      "nginx serves boot.ipxe, which the conductor writes when it starts",
      s"$httpUrl/boot.ipxe",
      contains = "#!ipxe",
      timeout = 180,
      hint =
        "boot.ipxe is written by ironic-conductor; see 'journalctl -xeu orphera-ironic-conductor' and " + logDir
    ).after(nginxRunning, conductorRunning)
    val servingRamdisk = waitForHttp(
      "nginx serves the deploy ramdisk",
      s"$httpUrl/ipa/ipa.kernel.sha256",
      timeout = 60
    ).after(nginxRunning, ipa)

    tools ++ List(
      mirrorDir,
      mirror,
      pulled,
      logDirectory,
      stateDirectory,
      var0,
      tmpDirectory,
      http0,
      tftp0,
      ipa0,
      images0
    ) ++ ipxeFiles ++ List(ipa) ++ osDownloads ++ List(
      nginxSiteFile,
      nginxEnabled,
      nginxDefaultGone,
      nginxRunning,
      dnsmasqDir,
      hostsDir,
      knownHosts,
      dnsmasqConfFile,
      dnsmasqPkg,
      dnsmasqRunning,
      apiDir,
      conductorDir,
      passwords,
      conductorPasswords
    ) ++ apiFiles ++ conductorFiles ++ unitFiles ++ List(
      dbSync,
      conductorRunning,
      apiRunning,
      answering,
      serving,
      servingRamdisk
    )
