// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

import scala.util.Try

import io.circe.Json

/** The configdrive of a VM built through Ironic (docs/IRONIC-DESIGN.md, section
  * 7): the JSON form Ironic's API takes with a deploy (`meta_data`,
  * `user_data`, `network_data`), from the VM's config. Ironic builds the ISO
  * from it; cloud-init reads it at first boot.
  *
  * It carries the public SSH key and nothing secret: no password (the user's
  * password is locked), no agent certificate or key. The agent is installed
  * afterwards by `orphera bootstrap` over SSH (decision D7).
  *
  * The network is nic0 with its static address, default route and DNS servers,
  * and any `nics` with an address (no route); each matched by its MAC. The
  * provisioning NIC is left out of it, and user_data removes the DHCP
  * connection NetworkManager gives it on its own, so it has no address.
  *
  * `orphera ironic-configdrive <vm>` prints it.
  */
object IronicConfigDrive:

  private val PlainValue = "^[A-Za-z0-9._:/@+-]+$".r

  private def plain(what: String, v: String): Either[String, String] =
    if PlainValue.matches(v) then Right(v)
    else Left(s"$what is not a plain value: '$v'")

  /** Dotted netmask of a prefix length. */
  def netmaskOf(prefix: Int): String =
    val bits =
      if prefix <= 0 then 0L else (0xffffffffL << (32 - prefix)) & 0xffffffffL
    List(24, 16, 8, 0).map(s => ((bits >> s) & 0xff).toString).mkString(".")

  def userData(
      vm: VmParams,
      user: String,
      sshKey: String,
      pxeMac: String
  ): String =
    val fqdn = s"${vm.hostname}.${vm.domainname}"
    s"""#cloud-config
       |# Managed by Orphera: the configdrive of a VM built through Ironic (docs/IRONIC-DESIGN.md, section 7).
       |# It carries the public SSH key only: the password of $user is locked.
       |preserve_hostname: false
       |hostname: ${vm.hostname}
       |fqdn: $fqdn
       |users:
       |  - default
       |  - name: $user
       |    shell: /bin/bash
       |    lock_passwd: true
       |    sudo:
       |      - ALL=(ALL) NOPASSWD:ALL
       |    ssh_authorized_keys:
       |      - "$sshKey"
       |ssh_pwauth: false
       |ssh_genkeytypes: ['ed25519', 'rsa']
       |timezone: Europe/London
       |write_files:
       |  - path: /etc/hosts
       |    content: |
       |      127.0.0.1 localhost localhost.localdomain localhost4 localhost4.localdomain4
       |      ::1 localhost localhost.localdomain localhost6 localhost6.localdomain6
       |      ${vm.nic0.ipaddress} $fqdn ${vm.hostname}
       |  - path: /etc/apt/apt.conf.d/20auto-upgrades
       |    content: |
       |      // Managed by Orphera: no automatic package-list updates or unattended
       |      // upgrades (they hold the dpkg lock and restart orphera-agent).
       |      APT::Periodic::Update-Package-Lists "0";
       |      APT::Periodic::Unattended-Upgrade "0";
       |  # NetworkManager (Rocky) makes a DHCP connection for every NIC nobody configured, the provisioning NIC
       |  # included, and dnsmasq on the Ironic host answers it. No such default connections from now on.
       |  - path: /etc/NetworkManager/conf.d/90-orphera-no-auto-default.conf
       |    content: |
       |      [main]
       |      no-auto-default=*
       |runcmd:
       |  - [ sh, -c, "command -v apt-get >/dev/null 2>&1 && systemctl mask --now apt-daily.timer apt-daily-upgrade.timer unattended-upgrades.service || true" ]
       |  # The provisioning NIC ($pxeMac) stays without an address: remove the default connection NetworkManager
       |  # gave it at first boot, before the file above was there (netplan, on Ubuntu, leaves it alone anyway).
       |  - |
       |    command -v nmcli >/dev/null 2>&1 || exit 0
       |    dev=$$(ip -o link | grep -i "link/ether $pxeMac " | cut -d: -f2 | tr -d ' ')
       |    [ -n "$$dev" ] || exit 0
       |    conn=$$(nmcli -g GENERAL.CONNECTION device show "$$dev")
       |    [ -z "$$conn" ] || nmcli connection delete "$$conn"
       |""".stripMargin

  def networkData(
      vm: VmParams,
      nic0Mac: String,
      extraNics: List[ExtraNic]
  ): Json =
    val nic0Link = Json.obj(
      "id" -> Json.fromString("nic0"),
      "type" -> Json.fromString("phy"),
      "ethernet_mac_address" -> Json.fromString(nic0Mac),
      "mtu" -> Json.fromInt(vm.nic0.mtu)
    )
    val nic0Net = Json.obj(
      "id" -> Json.fromString("nic0-ipv4"),
      "type" -> Json.fromString("ipv4"),
      "link" -> Json.fromString("nic0"),
      "ip_address" -> Json.fromString(vm.nic0.ipaddress),
      "netmask" -> Json.fromString(vm.nic0.netmask),
      "routes" -> Json.arr(
        Json.obj(
          "network" -> Json.fromString("0.0.0.0"),
          "netmask" -> Json.fromString("0.0.0.0"),
          "gateway" -> Json.fromString(vm.nic0.gateway)
        )
      )
    )
    val extra = extraNics.zipWithIndex.map { (n, i) =>
      val id = s"nic${i + 1}"
      val link = Json.obj(
        "id" -> Json.fromString(id),
        "type" -> Json.fromString("phy"),
        "ethernet_mac_address" -> Json.fromString(n.mac),
        "mtu" -> Json.fromInt(n.mtu)
      )
      val net = n.address.map(a =>
        Json.obj(
          "id" -> Json.fromString(s"$id-ipv4"),
          "type" -> Json.fromString("ipv4"),
          "link" -> Json.fromString(id),
          "ip_address" -> Json.fromString(a),
          "netmask" -> Json.fromString(netmaskOf(n.prefix))
        )
      )
      (link, net)
    }
    Json.obj(
      "links" -> Json.fromValues(nic0Link :: extra.map(_._1)),
      "networks" -> Json.fromValues(nic0Net :: extra.flatMap(_._2)),
      "services" -> Json.fromValues(
        List(vm.dns1, vm.dns2)
          .filter(_.nonEmpty)
          .map(d =>
            Json.obj(
              "type" -> Json.fromString("dns"),
              "address" -> Json.fromString(d)
            )
          )
      )
    )

  /** The configdrive, or why the config cannot have one. */
  def render(
      vm: VmParams,
      sshKey: String,
      user: String = "localadmin"
  ): Either[String, Json] =
    for
      _ <-
        if vm.provisioned == "ironic" then Right(())
        else Left(s"${vm.hostname} does not have provisioned: ironic")
      nic0Mac <- vm.nic0.mac.toRight(s"${vm.hostname} has no nic0 mac:")
      pxeMac <- vm.pxe.map(_.mac).toRight(s"${vm.hostname} has no pxe:")
      _ <- plain("pxe mac", pxeMac)
      extraNics <- Try(vm.extraNics).toEither.left.map(ValidateSchemas.message)
      _ <- plain("hostname", vm.hostname)
      _ <- plain("domainname", vm.domainname)
      _ <- plain("nic0 ipaddress", vm.nic0.ipaddress)
      _ <- plain("user", user)
      key = sshKey.trim
      _ <-
        if !key.exists(c => c == '"' || c == '\n' || c == '\\') &&
          (key.startsWith("ssh-") || key.startsWith("ecdsa-"))
        then Right(())
        else Left("the SSH public key is not a single plain ssh-... line")
    yield Json.obj(
      "meta_data" -> Json.obj(
        "name" -> Json.fromString(vm.hostname),
        "hostname" -> Json.fromString(s"${vm.hostname}.${vm.domainname}"),
        "public_keys" -> Json.obj("orphera" -> Json.fromString(key))
      ),
      "user_data" -> Json.fromString(userData(vm, user, key, pxeMac)),
      "network_data" -> networkData(vm, nic0Mac, extraNics)
    )

  /** The operator's public key, as the provision playbooks find it:
    * ORPHERA_SSH_PUBKEY_PATH, else ~/.ssh/id_ed25519.pub, else
    * ~/.ssh/id_rsa.pub.
    */
  def sshPublicKey(explicit: Option[String]): Either[String, String] =
    val home = sys.props.getOrElse("user.home", "/root")
    val candidates =
      explicit.toList ++ sys.env.get("ORPHERA_SSH_PUBKEY_PATH").toList ++
        List(s"$home/.ssh/id_ed25519.pub", s"$home/.ssh/id_rsa.pub")
    candidates
      .find(p => Files.isRegularFile(Paths.get(p)))
      .toRight(s"no SSH public key (looked at ${candidates.mkString(", ")})")
      .flatMap(p =>
        Try(Files.readString(Paths.get(p), UTF_8).trim).toEither.left
          .map(e => s"cannot read $p: ${ValidateSchemas.message(e)}")
      )

  val Usage: String =
    """Usage: orphera [-c <config-dir>] ironic-configdrive <vm> [--ssh-key <public key file>]
      |
      |Prints the configdrive of a VM built through Ironic (provisioned: ironic), as the JSON that Ironic's API takes
      |with a deploy: meta_data, user_data (cloud-config: the user localadmin with the public SSH key, password
      |locked), network_data (nic0's static address, route and DNS servers, by MAC). docs/IRONIC-DESIGN.md, section 7.
      |The key: --ssh-key, else ORPHERA_SSH_PUBKEY_PATH, else ~/.ssh/id_ed25519.pub, else ~/.ssh/id_rsa.pub.
      |Exit code: 0 printed, 1 an error, 2 wrong usage.""".stripMargin

  def run(args: List[String]): Int =
    val parsed: Either[Unit, (String, Option[String])] = args match
      case List(vm)                    => Right((vm, None))
      case List(vm, "--ssh-key", path) => Right((vm, Some(path)))
      case List("--ssh-key", path, vm) => Right((vm, Some(path)))
      case _                           => Left(())
    parsed match
      case Left(()) =>
        System.err.println(Usage)
        2
      case Right((vm, keyPath)) =>
        val out = for
          _ <- plain("the VM name", vm)
          dir <- ValidateSchemas.localPath(Locations.configDir)
          params <- ConfigYaml.load(Paths.get(dir, s"$vm.yaml").toString)
          key <- sshPublicKey(keyPath)
          drive <- render(params, key)
        yield drive
        out match
          case Right(j) =>
            println(j.noSpaces)
            0
          case Left(why) =>
            System.err.println(s"Error: $why")
            1
