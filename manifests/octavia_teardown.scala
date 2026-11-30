// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Undoes octavia_database.scala, octavia_rabbitmq.scala and octavia_single_node.scala, as a declarative
// description (OrpheraApply, docs/APPLY-DESIGN.md): on tst19, through the helper if it is still there, deletes
// the amphora VMs (Nova servers named amphora-*) and the amphora image, then (through the helpers of
// openstackNetwork, openstackSecurityGroup and openstackFlavor) the network lb-mgmt-net with the health manager
// port, the two security groups and the flavor orphera.amphora, then removes Octavia from Keystone (service
// type load-balancer, its endpoints, user octavia). Then it stops and removes the four containers, their units
// and the o-hm0 unit, deletes the o-hm0 port from br-int, and removes the config (with the certificates), the
// state (with the downloaded image file) and the helper. On tst10 it removes the `octavia` vhost and user from
// RabbitMQ (the broker itself and the other services' use of it are untouched); on tst3 it drops the octavia
// database and user. Load balancers are in the database, so they go with it; run it only when none is needed.
// podman and the other packages stay. The secrets (octavia/db, octavia/service, octavia/rabbit,
// octavia/ca-passphrase, octavia/heartbeat-key) stay in the secret store. Keep `node` and the names in step
// with octavia_single_node.
//
//   orphera apply manifests/octavia_teardown.scala --check
//   orphera apply manifests/octavia_teardown.scala
//
// Each step is a command that runs only while there is something to remove (`onlyIf`), so a second run changes
// nothing. A database that cannot be queried fails the step instead of being skipped.
object octavia_teardown extends OrpheraApply:
  import Resources.*

  private val node = "tst19"
  private val rabbitNode = "tst10"
  private val dbNode = "tst3"
  private val dbName = "octavia"
  private val dbUser = "octavia"
  private val rabbitVhost = "octavia"
  private val rabbitUser = "octavia"
  private val helper = "/usr/local/sbin/orphera-octavia-api"
  private val units =
    List(
      "octavia-api",
      "octavia-worker",
      "octavia-health-manager",
      "octavia-housekeeping"
    )

  override def nodes: List[String] = List(dbNode, rabbitNode, node)

  // ---- tst19 ----
  // The helper deletes the amphorae and the image; it is there until the last step removes it. The network, the
  // groups and the flavor have helpers of their own.
  private val hasHelper = s"[ -x $helper ]"
  private val openstackScript =
    s"""$helper teardown || echo "openstack cleanup failed (continuing)""""

  // /etc/kolla/octavia is where the config and the certificates are kept.
  private val directories =
    List(
      "/etc/kolla/octavia",
      "/etc/kolla/octavia-ca",
      "/var/lib/orphera/octavia",
      "/var/log/kolla/octavia"
    ) ++ units.map(u => s"/etc/kolla/$u")

  private val keystoneUrl = "https://tst6.ljalbinson.com:5000"
  private val keystoneAdminPassword = Secrets.secret("keystone/admin")
  private val keystoneCa = "/etc/kolla/octavia-ca/ca.crt"

  def describe(target: Node): List[ApplyResource] =
    if target.name == dbNode then
      List(
        absentSqlDatabase(
          s"drop the $dbName database and the $dbUser user on the Galera cluster",
          List(dbName),
          dbUser
        )
      )
    else if target.name == rabbitNode then
      List(
        absentRabbitAccount(
          "remove the octavia vhost and user from RabbitMQ",
          rabbitVhost,
          rabbitUser
        )
      )
    else
      val openstack = command(
        "delete the amphorae and the image",
        openstackScript,
        onlyIf = hasHelper,
        timeout = 900
      )
      // The network goes first (with its ports); the groups can only be deleted once no port uses them.
      val networkGone = absentOpenstackNetwork(
        "delete the amphora network",
        "lb-mgmt-net",
        keystoneUrl,
        keystoneAdminPassword,
        keystoneCa,
        "service"
      ).after(openstack)
      val groupsGone = List("lb-mgmt-sec-grp", "lb-health-mgr-sec-grp").map(g =>
        absentOpenstackSecurityGroup(
          s"delete the security group $g",
          g,
          keystoneUrl,
          keystoneAdminPassword,
          keystoneCa,
          "service"
        ).after(networkGone)
      )
      val flavorGone =
        absentOpenstackFlavor(
          "delete the amphora flavor",
          "orphera-amphora",
          keystoneUrl,
          keystoneAdminPassword,
          keystoneCa
        ).after(openstack)
      val gone = networkGone :: flavorGone :: groupsGone
      val unregistered =
        absentKeystoneEntries(
          "remove Octavia from Keystone",
          "octavia",
          List("load-balancer"),
          keystoneUrl,
          keystoneAdminPassword,
          keystoneCa
        ).after(
          gone*
        )
      val stopped = absentContainerUnits(
        units.map(u => s"orphera-$u" -> u) :+ ("orphera-octavia-hm-port" -> "")
      ).map(_.after(unregistered))
      val unplugged = absentOvsPort(
        "remove the health manager port o-hm0 from br-int",
        "br-int",
        "o-hm0"
      )
        .after(stopped*)
      // The helper goes with the files: the first step above needed it, and runs before them.
      val cleaned =
        (directories.map(absentDirectory(_, recursive = true)) ++
          List(
            absentFile(helper),
            absentFile("/usr/local/sbin/orphera-octavia-hm-port"),
            absentFile(keystoneHelperPath("octavia")),
            absentFile(openstackImageHelperPath("amphora-x64-haproxy-test")),
            absentFile(openstackNetworkHelperPath("lb-mgmt-net", "service")),
            absentFile(
              openstackSecurityGroupHelperPath("lb-mgmt-sec-grp", "service")
            ),
            absentFile(
              openstackSecurityGroupHelperPath(
                "lb-health-mgr-sec-grp",
                "service"
              )
            ),
            absentFile(openstackFlavorHelperPath("orphera-amphora"))
          )).map(_.after(unplugged))
      List(openstack) ++ gone ++ List(unregistered) ++ stopped ++
        List(unplugged) ++ cleaned
