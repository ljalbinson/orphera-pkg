// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// The Lustre server targets (MGT, MDTs, OSTs) of each server node, as an
// `orphera apply` description: what the "format" and "mount" stages of
// lustre_cluster_script.scala do with scripts, as one resource kind
// (LustreTarget in docs/APPLY-DESIGN.md) that reads the device first.
//
//   blank device                      mkfs.lustre (--mgs, or --fsname --mdt|--ost --index --mgsnode), then mount
//   already has this target's label   not formatted again; mounted if it is not
//   any other signature or label      REFUSED, naming the device and what it holds: nothing is
//                                     formatted (wipe the disk first: lustre_teardown.scala)
//   mounted from another device, or   reported and left alone
//   at a path of another file system
//
// Each node's targets are the `lustre_targets` var in inventory.yaml (`<role>:<disk>` pairs,
// role mgt, mdtN or ostN), mounted at /lustre/mgs and /lustre/<fsname>-<role> in the order MGT,
// MDTs, OSTs. The MGS NID is the cluster_ip of LUSTRE_MGS. The Lustre packages, kernel and LNet
// must be there already (lustre_net_mount.scala does LNet).
//
// The nodes are applied side by side, and an MDT or OST mount needs the MGS to be mounted, so on
// a file system that is being built, do the MGS node first:
//
//   orphera apply manifests/lustre_targets.scala --check
//   orphera apply manifests/lustre_targets.scala --nodes tst43
//   orphera apply manifests/lustre_targets.scala
//
// On a file system that is up, `--check` says `unchanged` for every target.
//
// Environment (as for the playbooks): LUSTRE_FSNAME (default lfs0), LUSTRE_MGS (default tst43),
// LUSTRE_SERVERS (default tst43..tst48: the nodes when none is given with --nodes).
object lustre_targets extends OrpheraApply:
  import Resources.*

  private def env(key: String, default: String): String =
    sys.env.get(key).map(_.trim).filter(_.nonEmpty).getOrElse(default)

  private val fsName = env("LUSTRE_FSNAME", "lfs0")
  private val mgs = env("LUSTRE_MGS", "tst43")

  override def nodes: List[String] =
    env("LUSTRE_SERVERS", "tst43 tst44 tst45 tst46 tst47 tst48")
      .split("[ ,]+")
      .toList
      .map(_.trim)
      .filter(_.nonEmpty)

  private def nodeVar(node: String, key: String): String =
    Inventory.varsFor(node).getOrElse(key, "").trim

  // MGT first, then the MDTs, then the OSTs, each by index.
  private def order(role: String): (Int, Int) =
    if role == "mgt" then (0, 0)
    else
      val n = role.drop(3).toIntOption.getOrElse(0)
      if role.startsWith("mdt") then (1, n) else (2, n)

  def describe(target: Node): List[ApplyResource] =
    val mgsIp = nodeVar(mgs, "cluster_ip")
    require(
      mgsIp.nonEmpty,
      s"$mgs (LUSTRE_MGS) has no cluster_ip in inventory.yaml"
    )
    val pairs = nodeVar(target.name, "lustre_targets")
      .split(",")
      .toList
      .map(_.trim)
      .filter(_.nonEmpty)
      .map { p =>
        val i = p.indexOf(':')
        require(
          i > 0,
          s"${target.name}: lustre_targets entry '$p' is not <role>:<disk>"
        )
        (p.take(i), p.drop(i + 1))
      }
      .sortBy((role, _) => order(role))
    require(
      pairs.nonEmpty,
      s"${target.name} has no lustre_targets in inventory.yaml"
    )
    val built = pairs.map((role, disk) =>
      lustreTarget(role, disk, fsName, s"$mgsIp@tcp")
    )
    // Each target after the one before it, so they are mounted in that order.
    built.zip(None :: built.map(Some(_))).map {
      case (t, Some(prev)) => t.after(prev)
      case (t, None)       => t
    }
