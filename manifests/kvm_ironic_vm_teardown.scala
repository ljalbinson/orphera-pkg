// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Undoes kvm_ironic_vm_define.scala for the VMs named in IRONIC_VMS (no default: it destroys VMs), as a
// description (docs/IRONIC-DESIGN.md, phase 2).
//
//   IRONIC_VMS=irt0,irt1 orphera apply manifests/kvm_ironic_vm_teardown.scala --check
//   IRONIC_VMS=irt0,irt1 orphera apply manifests/kvm_ironic_vm_teardown.scala
//
// For each VM, on the hypervisor its config names: the VirtualBMC endpoint deleted, the domain powered off and
// undefined with its UEFI variables, and its disk removed (the ZFS dataset tank/kvm/<hypervisor>/<vm>, or
// /var/lib/libvirt/images/orphera/<vm>). The config, its port table entry (`orphera bmc-port release <vm>`) and
// the node in Ironic, if it was enrolled, are left alone. One command, which runs only while the domain or the
// endpoint is there.
object kvm_ironic_vm_teardown extends OrpheraApply:
  import Resources.*

  private val configDir: String =
    sys.env
      .get("ORPHERA_CONFIG_DIR")
      .map(_.trim.stripPrefix("file://"))
      .filter(_.nonEmpty)
      .getOrElse("config")

  private val chosen: List[VmParams] =
    val names = sys.env
      .get("IRONIC_VMS")
      .toList
      .flatMap(_.split(",").map(_.trim).filter(_.nonEmpty))
    require(
      names.nonEmpty,
      "name the VMs to destroy in IRONIC_VMS (for example IRONIC_VMS=irt0,irt1)"
    )
    names.map { n =>
      val vm = ConfigYaml
        .load(s"$configDir/$n.yaml")
        .fold(why => sys.error(s"$n: $why"), identity)
      require(
        vm.provisioned == "ironic",
        s"$n does not have provisioned: ironic; this tears down only VMs built through Ironic"
      )
      require(
        vm.hostname.forall(c => c.isLetterOrDigit || "._-".contains(c)) &&
          vm.hypervisor.forall(c => c.isLetterOrDigit || "._-".contains(c)),
        s"$n: unusual characters in hostname or hypervisor"
      )
      vm
    }

  override def nodes: List[String] = chosen.map(_.hypervisor).distinct

  private val vbmc = "/opt/virtualbmc/bin/vbmc"

  private def present(vm: String): String =
    s"virsh --connect qemu:///system dominfo $vm >/dev/null 2>&1 || HOME=/root $vbmc show $vm >/dev/null 2>&1"

  private def removeScript(vm: String, hv: String): String =
    s"""export HOME=/root
       |if [ -x $vbmc ] && $vbmc show $vm >/dev/null 2>&1; then
       |  $vbmc stop $vm >/dev/null 2>&1 || true
       |  $vbmc delete $vm
       |fi
       |if virsh --connect qemu:///system dominfo $vm >/dev/null 2>&1; then
       |  virsh --connect qemu:///system destroy $vm >/dev/null 2>&1 || true
       |  virsh --connect qemu:///system undefine $vm --nvram 2>/dev/null || virsh --connect qemu:///system undefine $vm
       |fi
       |if zfs list -H -o name tank/kvm/$hv/$vm >/dev/null 2>&1; then
       |  zfs destroy -r tank/kvm/$hv/$vm
       |else
       |  rm -rf /var/lib/libvirt/images/orphera/$vm
       |fi
       |echo "$vm: endpoint, domain and disk removed"""".stripMargin

  def describe(target: Node): List[ApplyResource] =
    chosen
      .filter(_.hypervisor == target.name)
      .map(vm =>
        command(
          s"destroy ${vm.hostname}: VirtualBMC endpoint, domain, disk",
          removeScript(vm.hostname, vm.hypervisor),
          onlyIf = present(vm.hostname),
          timeout = 120
        )
      )
