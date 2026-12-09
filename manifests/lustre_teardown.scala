// SPDX-License-Identifier: Apache-2.0

import cats.effect.IO

import orphera.orchestrator.*

// Removes the Lustre file system that lustre_cluster_script.scala builds: unmounts the
// clients, then the OSTs, then the MDTs and the MGT, and wipes the signatures
// off every disk listed in each server's `lustre_targets` (inventory.yaml).
// ALL DATA IN THE FILE SYSTEM IS LOST.
//
// Left in place, because they are slow to redo and harmless: the Lustre
// packages and kernel, the version locks, the repository file, LNet and its
// modprobe file, SELinux permissive. lustre_cluster_script.scala then rebuilds from
// the format stage on.
//
// Run:   orphera playbook manifests/lustre_teardown.scala
// Written as a script of apply descriptions (docs/APPLY-DESIGN.md): the client mounts as
// absentLustreMount, each target as absentLustreTarget (unmounted, then `wipefs -a`).
// Uses the same LUSTRE_FSNAME, LUSTRE_SERVERS and LUSTRE_CLIENTS settings as
// lustre_cluster_script.scala, and unmounts the Ubuntu clients of lustre_client.scala
// first too (LUSTRE_UBUNTU_CLIENTS, default tst49; set it to "" when that node is
// down, or the first stage fails there and nothing is wiped). The clients keep
// their Lustre build. A disk that is mounted from somewhere else, or is not a
// block device, stops the run rather than being wiped.
//
// Not compiled where this was written; the first run on scala0 is the first
// compile.
object lustre_teardown extends OrpheraScript:

  private def envList(name: String, default: String): List[String] =
    sys.env
      .getOrElse(name, default)
      .split("[ ,]+")
      .map(_.trim)
      .filter(_.nonEmpty)
      .toList

  private val fsName = sys.env.getOrElse("LUSTRE_FSNAME", "lfs0")
  private val servers =
    envList("LUSTRE_SERVERS", "tst43 tst44 tst45 tst46 tst47 tst48")
  private val clients =
    (envList("LUSTRE_CLIENTS", "tst43 tst50 lu0 lu1 lu2 lu3") ++ envList(
      "LUSTRE_UBUNTU_CLIENTS",
      "tst49"
    )).distinct

  private def nodeVar(node: String, key: String): String =
    Inventory.varsFor(node).getOrElse(key, "").trim

  // The node's targets whose role `wanted` accepts, to be unmounted and wiped.
  private def targetResources(
      node: String,
      wanted: String => Boolean
  ): List[ApplyResource] =
    nodeVar(node, "lustre_targets")
      .split(",")
      .toList
      .map(_.trim)
      .filter(_.nonEmpty)
      .flatMap { p =>
        val i = p.indexOf(':')
        if i > 0 then Some((p.take(i), p.drop(i + 1))) else None
      }
      .filter((role, _) => wanted(role))
      .sortBy((role, _) => role.drop(3).toIntOption.getOrElse(0))
      .map((role, disk) => Resources.absentLustreTarget(role, disk, fsName))

  def script(using orphera: Orphera): IO[Unit] =
    def stage(name: String, nodes: List[String])(
        resources: String => List[ApplyResource]
    ): IO[Unit] =
      orphera
        .nodes(nodes*)
        .each { node =>
          val rs = resources(node.name)
          if rs.isEmpty then IO.unit else node.apply(name, rs).void
        }
        .void

    for
      _ <- stage(s"unmount /mnt/$fsName", clients)(_ =>
        List(Resources.absentLustreMount(s"/mnt/$fsName"))
      )
      _ <- stage("unmount and wipe the OSTs", servers)(
        targetResources(_, _.startsWith("ost"))
      )
      _ <- stage("unmount and wipe the MDTs", servers)(
        targetResources(_, _.startsWith("mdt"))
      )
      _ <- stage("unmount and wipe the MGT", servers)(
        targetResources(_, _ == "mgt")
      )
    yield ()
