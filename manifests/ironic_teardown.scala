// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Undoes ironic_host.scala and ironic_database.scala (docs/IRONIC-DESIGN.md, phase 1), as a description.
//
//   orphera apply manifests/ironic_teardown.scala --check
//   orphera apply manifests/ironic_teardown.scala
//
// On iro0: the two containers and their units, the Kolla config and log directories, Orphera's state, dnsmasq's
// configuration (the service is stopped and disabled; the package stays) and the nginx site. The downloaded files
// under /var/lib/ironic (the deploy ramdisk and the OS images, a few GB) stay unless IRONIC_PURGE=yes, so that a
// rebuild does not fetch them again.
//
// On tst3: the ironic database and user are dropped only with IRONIC_DROP_DB=yes. Ironic's records of the nodes
// it manages are in that database; dropping it while nodes are deployed leaves them running but forgotten.
object ironic_teardown extends OrpheraApply:
  import Resources.*

  private val node = "iro0"
  private val dbNode = "tst3"
  private val dbName = "ironic"
  private val dbUser = "ironic"
  private val purge = sys.env.get("IRONIC_PURGE").contains("yes")
  private val dropDb = sys.env.get("IRONIC_DROP_DB").contains("yes")
  private val units = List("ironic-api", "ironic-conductor")

  override def nodes: List[String] =
    if dropDb then List(dbNode, node) else List(node)

  private val dirs = List(
    "/etc/kolla/ironic-api",
    "/etc/kolla/ironic-conductor",
    "/var/log/kolla/ironic",
    "/var/lib/orphera/ironic"
  ) ++ (if purge then List("/var/lib/ironic") else Nil)

  def describe(target: Node): List[ApplyResource] =
    if target.name == dbNode then
      List(
        absentSqlDatabase(
          s"drop the $dbName database and the $dbUser user on the Galera cluster (IRONIC_DROP_DB=yes)",
          List(dbName),
          dbUser
        )
      )
    else
      val stopped = absentContainerUnits(units.map(u => s"orphera-$u" -> u))
      val dnsmasqStopped =
        service("dnsmasq", enabled = Some(false), running = Some(false))
      val dnsmasqFiles = List(
        absentFile("/etc/dnsmasq.d/ironic.conf"),
        absentDirectory("/etc/ironic-dnsmasq/hosts.d", recursive = true)
      ).map(_.after(dnsmasqStopped))
      val nginxService = service("nginx")
      val nginxSite = List(
        absentSymlink("/etc/nginx/sites-enabled/ironic-http"),
        absentFile("/etc/nginx/sites-available/ironic-http")
      ).map(_.notifies(nginxService))
      val cleaned =
        dirs.map(absentDirectory(_, recursive = true).after(stopped*))
      stopped ++ List(dnsmasqStopped) ++ dnsmasqFiles ++ nginxSite ++
        List(nginxService.after(nginxSite*)) ++ cleaned
