// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Undoes keystone_database.scala and keystone_single_node.scala, as a
// declarative description (OrpheraApply, docs/APPLY-DESIGN.md): drops the
// keystone database and user on the Galera cluster (tst3), then stops and
// removes the container, its systemd unit, the config, keys, logs, the test CA
// and its system-trust entry from the Keystone node (tst6). podman itself is
// left installed. No `command`: the trust entry goes by the agent's own call
// (`absentTrustedCa`, ApplyCerts), so a role needs `apply-certs` and not `run`.
//
//   orphera apply keystone_teardown.scala --check
//   orphera apply keystone_teardown.scala
//
// Each step is a command that runs only while there is something to remove
// (`onlyIf`), so a second run changes nothing, and a run where nothing was
// installed changes nothing either. Keep `node`, `image`, `dbName` and `dbUser`
// in step with keystone_single_node.scala and keystone_database.scala.
object keystone_teardown extends OrpheraApply:
  import Resources.*

  private val node = "tst6"
  private val dbNode = "tst3"
  private val image = "quay.io/openstack.kolla/keystone:2025.1-ubuntu-noble"
  private val dbName = "keystone"
  private val dbUser = "keystone"
  private val unit = "orphera-keystone"

  override def nodes: List[String] = List(dbNode, node)

  def describe(target: Node): List[ApplyResource] =
    if target.name == dbNode then
      List(
        absentSqlDatabase(
          s"drop the $dbName database and the $dbUser user on the Galera cluster",
          List(dbName),
          dbUser
        )
      )
    else
      val stopped = absentContainerUnits(List(unit -> "keystone"))
      // The test CA leaves the system's trust store (both the Debian and the Red Hat directory), which is then rebuilt, by the
      // agent itself (ApplyCerts).
      val trustGone =
        absentTrustedCa("remove the test CA from the system CA trust")
      // Keystone's configuration, keys and logs, the admin token helper and the test CA in the trust store (the
      // path is the Debian one or the Red Hat one).
      val cleaned = List(
        absentDirectory("/etc/kolla/keystone", recursive = true),
        absentDirectory("/etc/kolla/keystone-ca", recursive = true),
        absentDirectory("/var/lib/orphera/keystone", recursive = true),
        absentDirectory("/var/log/kolla/keystone", recursive = true),
        absentFile("/usr/local/sbin/keystone-admin-token")
      ).map(_.after(stopped*))
      val image_ =
        absentContainerImage("remove the keystone image", image).after(stopped*)
      stopped ++ cleaned ++ List(trustGone.after(cleaned*), image_)
