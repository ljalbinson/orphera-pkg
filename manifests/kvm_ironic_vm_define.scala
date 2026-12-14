// SPDX-License-Identifier: Apache-2.0

import java.nio.file.{Files, Paths}

import scala.jdk.CollectionConverters.*

import orphera.orchestrator.*

// The VMs built through Ironic (`provisioned: ironic` in config/<vm>.yaml), defined blank on their hypervisors, as
// a description (docs/IRONIC-DESIGN.md, section 5; phase 2). Ironic then powers them on and deploys them; this
// only makes the empty machine and its power switch.
//
//   orphera apply manifests/kvm_ironic_vm_define.scala --check
//   orphera apply manifests/kvm_ironic_vm_define.scala
//   IRONIC_VMS=irt0 orphera apply manifests/kvm_ironic_vm_define.scala     # only these VMs
//
// For each VM, on its hypervisor:
//   - a blank qcow2 root disk of `disk` GB, in the VM's ZFS dataset tank/kvm/<hypervisor>/<vm> (mounted at
//     /exports/kvm/<hypervisor>/<vm>) when the hypervisor has tank/kvm/<hypervisor>, otherwise in
//     /var/lib/libvirt/images/orphera/<vm>, as the provision playbooks do;
//   - the libvirt domain, defined and NOT started: q35, the CPU model of `host_type`; firmware from `boot_mode`
//     (uefi: OVMF chosen by libvirt with secure boot and enrolled keys off, since iPXE and the deploy ramdisk are
//     not signed for it; bios: SeaBIOS); the provisioning NIC FIRST (`pxe`: its MAC, on br-net104), then nic0 with
//     its MAC, then any `nics`; no cloud-init ISO;
//   - its VirtualBMC endpoint, on the port of config/bmc-ports/<hypervisor>.yaml (`orphera bmc-port allocate <vm>`
//     first), with the user and password of /etc/orphera-vbmc.conf (manifests/virtualbmc.scala).
//
// A domain that exists already is left as it is (its definition is not compared): undefine it with
// kvm_ironic_vm_teardown.scala to define it again. From here on, only Ironic powers these VMs on and off.
//
// Two commands, for things with no typed kind: defining the domain, and the VirtualBMC endpoint.
object kvm_ironic_vm_define extends OrpheraApply:
  import Resources.*

  // ---- the VMs -----------------------------------------------------------

  private val configDir: String =
    sys.env
      .get("ORPHERA_CONFIG_DIR")
      .map(_.trim.stripPrefix("file://"))
      .filter(_.nonEmpty)
      .getOrElse("config")

  /** Every VM config in the config directory with provisioned: ironic. */
  private val ironicVms: List[VmParams] =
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

  private val chosen: List[VmParams] =
    sys.env.get("IRONIC_VMS").map(_.trim).filter(_.nonEmpty) match
      case None       => ironicVms
      case Some(list) =>
        val names = list.split(",").map(_.trim).filter(_.nonEmpty).toList
        names.map(n =>
          ironicVms
            .find(_.hostname == n)
            .getOrElse(
              sys.error(
                s"IRONIC_VMS: $n has no config with provisioned: ironic in $configDir"
              )
            )
        )

  require(
    chosen.nonEmpty,
    s"no VM config in $configDir has provisioned: ironic"
  )

  /** The VirtualBMC port of each VM, from config/bmc-ports/. */
  private val ports: Map[String, Int] =
    val tables = BmcPortTool
      .readTables(configDir)
      .fold(why => sys.error(why), _.map(_._2))
    chosen.map { vm =>
      val table = BmcPorts
        .holding(tables, vm.hostname)
        .getOrElse(
          sys.error(
            s"${vm.hostname} has no VirtualBMC port: orphera bmc-port allocate ${vm.hostname}, commit, and run again"
          )
        )
      require(
        table.hypervisor == vm.hypervisor,
        s"${vm.hostname}'s port is in the table of ${table.hypervisor}, but its config says hypervisor: ${vm.hypervisor}"
      )
      vm.hostname -> table.portOf(vm.hostname).getOrElse(0)
    }.toMap

  override def nodes: List[String] = chosen.map(_.hypervisor).distinct

  // ---- the scripts --------------------------------------------------------

  private def plain(what: String, s: String): String =
    require(
      s.nonEmpty && s.forall(c => c.isLetterOrDigit || "._:-".contains(c)),
      s"$what is not a plain value: '$s'"
    )
    s

  private def virshExists(vm: String): String =
    s"virsh --connect qemu:///system dominfo ${plain("the VM name", vm)} >/dev/null 2>&1"

  // The libvirt os-variant from the catalogue key (rocky9, noble), as the provision playbooks pick it.
  private def osVariant(os: String): String =
    if os.startsWith("rocky") then os
    else if os == "noble" then "ubuntu24.04"
    else "generic"

  private def defineScript(vm: VmParams): String =
    val name = plain("the VM name", vm.hostname)
    val hv = plain("the hypervisor", vm.hypervisor)
    val pxe = vm.pxe.getOrElse(sys.error(s"$name has no pxe:"))
    val nic0Mac = vm.nic0.mac.getOrElse(sys.error(s"$name has no nic0 mac:"))
    val boot = vm.bootMode match
      case Some("uefi") =>
        " --boot uefi,firmware.feature0.name=secure-boot,firmware.feature0.enabled=no,firmware.feature1.name=enrolled-keys,firmware.feature1.enabled=no"
      case Some("bios") => ""
      case other        =>
        sys.error(s"$name: boot_mode must be uefi or bios, not $other")
    val extra = vm.extraNics.map { n =>
      s" --network bridge=${plain("a bridge", n.bridge)},model=virtio,mac=${plain("a MAC", n.mac)},virtualport_type=openvswitch"
    }.mkString
    s"""set -e
       |if zfs list -H -o name tank/kvm/$hv >/dev/null 2>&1; then
       |  zfs list -H -o name tank/kvm/$hv/$name >/dev/null 2>&1 || zfs create tank/kvm/$hv/$name
       |  dir=$$(zfs get -H -o value mountpoint tank/kvm/$hv/$name)
       |else
       |  dir=/var/lib/libvirt/images/orphera/$name
       |  mkdir -p "$$dir"
       |fi
       |echo "the disk goes in $$dir"
       |[ -e "$$dir/$name.qcow2" ] || qemu-img create -q -f qcow2 "$$dir/$name.qcow2" ${plain(
        "disk",
        vm.disk
      )}G
       |want=${osVariant(vm.os)}
       |if virt-install --osinfo list 2>/dev/null | grep -qw -- "$$want"; then variant=$$want; else variant=generic; fi
       |virt-install --connect qemu:///system --name $name --memory ${plain(
        "memory",
        vm.memory
      )} --vcpus ${plain("cpu", vm.cpu)} --cpu ${plain(
        "host_type",
        vm.hostType
      )} --machine q35$boot --disk "$$dir/$name.qcow2",format=qcow2,bus=scsi,serial=$name-root --controller type=scsi,model=virtio-scsi --network bridge=${plain(
        "the pxe bridge",
        pxe.bridge
      )},model=virtio,mac=${plain(
        "the pxe MAC",
        pxe.mac
      )},virtualport_type=openvswitch --network bridge=${plain(
        "the nic0 bridge",
        vm.nic0.bridge
      )},model=virtio,mac=${plain(
        "the nic0 MAC",
        nic0Mac
      )},virtualport_type=openvswitch$extra --channel unix,target_type=virtio,name=org.qemu.guest_agent.0 --os-variant "$$variant" --import --noautoconsole --print-xml > "$$dir/$name.xml"
       |virsh --connect qemu:///system define "$$dir/$name.xml"
       |echo "$name defined, not started (${vm.bootMode.getOrElse(
        ""
      )})"""".stripMargin

  private val vbmc = "/opt/virtualbmc/bin/vbmc"

  // Current when the endpoint is there, on its port, and running.
  private def vbmcCurrent(vm: String, port: Int): String =
    s"""HOME=/root $vbmc list -f value -c 'Domain name' -c Status -c Port 2>/dev/null | grep -qx '$vm running $port'"""

  private def vbmcScript(vm: String, port: Int): String =
    s"""set -e
       |export HOME=/root
       |[ -x $vbmc ] || { echo "VirtualBMC is not installed here: apply manifests/virtualbmc.scala" >&2; exit 1; }
       |. /etc/orphera-vbmc.conf
       |if $vbmc show $vm >/dev/null 2>&1; then
       |  $vbmc stop $vm >/dev/null 2>&1 || true
       |  $vbmc delete $vm
       |fi
       |$vbmc add $vm --port $port --username "$$VBMC_USER" --password "$$VBMC_PASSWORD" --address 0.0.0.0
       |$vbmc start $vm
       |sleep 1
       |$vbmc list -f value -c 'Domain name' -c Status -c Port | grep -x '$vm running $port'""".stripMargin

  // ---- the description ------------------------------------------------------

  def describe(target: Node): List[ApplyResource] =
    val here = chosen.filter(_.hypervisor == target.name)
    val tools = List(pkg("qemu-utils"), pkg("virtinst")) ++
      (if here.exists(_.bootMode.contains("uefi")) then List(pkg("ovmf"))
       else Nil)
    here
      .flatMap { vm =>
        val port = ports.getOrElse(vm.hostname, 0)
        val defined = command(
          s"define ${vm.hostname} blank (${vm.bootMode.getOrElse("")}, not started)",
          defineScript(vm),
          unless = virshExists(vm.hostname),
          timeout = 300
        ).after(tools*)
        val endpoint = command(
          s"the VirtualBMC endpoint of ${vm.hostname} on port $port",
          vbmcScript(vm.hostname, port),
          unless = vbmcCurrent(vm.hostname, port),
          timeout = 60
        ).after(defined)
        List(defined, endpoint)
      }
      .prependedAll(tools)
