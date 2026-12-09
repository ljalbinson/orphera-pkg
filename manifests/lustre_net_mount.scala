// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// LNet and the file system mount of Lustre client nodes, as an `orphera apply`
// description: what the "LNet on tcp0" and "mount" stages of lustre_client.scala
// and lustre_cluster_script.scala do with scripts, as two resource kinds that
// read the node first and change only what differs (LnetConfig, LustreMount in
// docs/APPLY-DESIGN.md).
//
//   LnetConfig    tcp0 on the interface that holds the node's cluster_ip: the options file
//                 /etc/modprobe.d/lustre.conf, the network in the running LNet, the saved
//                 /etc/lnet.conf, lnet.service enabled, port 988/tcp open when firewalld runs
//   LustreMount   <MGS NID>:/<fsname> at /mnt/<fsname>; a mount whose root does not answer
//                 within 15 s is detached (umount -l) and mounted again; a path mounted from
//                 another source, or by another file system, is reported and left alone
//
// The Lustre packages and kernel must be there already (the playbooks above install them).
// Each node's cluster_ip comes from inventory.yaml, as in the playbooks.
//
//   orphera apply manifests/lustre_net_mount.scala --check --nodes tst50
//   orphera apply manifests/lustre_net_mount.scala --nodes tst50
//   orphera apply manifests/lustre_net_mount.scala --nodes tst50     # a second run changes nothing
//
// Environment (as for the playbooks): LUSTRE_FSNAME (default lfs0), LUSTRE_MGS (default
// tst43), LUSTRE_CLIENTS (default tst49,tst50: the nodes when none is given with --nodes).
object lustre_net_mount extends OrpheraApply:
  import Resources.*

  private def env(key: String, default: String): String =
    sys.env.get(key).map(_.trim).filter(_.nonEmpty).getOrElse(default)

  private val fsName = env("LUSTRE_FSNAME", "lfs0")
  private val mgs = env("LUSTRE_MGS", "tst43")

  override def nodes: List[String] =
    env("LUSTRE_CLIENTS", "tst49,tst50").split(",").toList.map(_.trim)

  private def nodeVar(node: String, key: String): String =
    Inventory.varsFor(node).getOrElse(key, "").trim

  def describe(target: Node): List[ApplyResource] =
    val ip = nodeVar(target.name, "cluster_ip")
    val mgsIp = nodeVar(mgs, "cluster_ip")
    require(ip.nonEmpty, s"${target.name} has no cluster_ip in inventory.yaml")
    require(
      mgsIp.nonEmpty,
      s"$mgs (LUSTRE_MGS) has no cluster_ip in inventory.yaml"
    )
    val lnet = lnetConfig("tcp0", ip)
    // The module is loaded for this run only: the playbooks do not list it for boot either.
    val module = kernelModule("lustre", persist = false).after(lnet)
    val mount =
      lustreMount(s"/mnt/$fsName", s"$mgsIp@tcp", fsName).after(module)
    List(lnet, module, mount)
