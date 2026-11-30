// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Undoes skyline_database.scala and skyline_single_node.scala, as a declarative description (OrpheraApply,
// docs/APPLY-DESIGN.md): removes the Keystone user `skyline` through the helper installed by the main
// description if it is still there, stops and removes the container, its unit, config, state (including the
// PyMySQL directory, the copy of the certificate and the helper) on tst13, and drops the skyline database and
// user on tst3. podman, the image, the certificate from dashboard_tls.scala and Keystone's CA stay, as do the
// secrets (skyline/db, skyline/service, skyline/secret-key). Horizon is not touched. Keep the names in step
// with skyline_single_node.
//
//   orphera apply manifests/skyline_teardown.scala --check
//   orphera apply manifests/skyline_teardown.scala
//
// Each step is a command that runs only while there is something to remove (`onlyIf`), so a second run
// changes nothing. A database that cannot be queried fails the step instead of being skipped.
object skyline_teardown extends OrpheraApply:
  import Resources.*

  private val node = "tst13"
  private val dbNode = "tst3"
  private val dbName = "skyline"
  private val dbUser = "skyline"
  private val helper = "/usr/local/sbin/orphera-skyline-api"

  override def nodes: List[String] = List(dbNode, node)

  private val keystoneUrl = "https://tst6.ljalbinson.com:5000"
  private val keystoneAdminPassword = Secrets.secret("keystone/admin")
  private val keystoneCa = "/etc/skyline/ca/ca.crt"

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
      val unregistered = absentKeystoneEntries(
        "remove the Skyline user from Keystone",
        "skyline",
        Nil,
        keystoneUrl,
        keystoneAdminPassword,
        keystoneCa
      )
      val stopped = absentContainerUnits(
        List("orphera-skyline" -> "skyline"),
        List("skyline_bootstrap")
      ).map(_.after(unregistered))
      // Typed removal, no script: the three directories with their contents, the bootstrap log, the helper.
      val cleaned = List(
        absentDirectory("/etc/skyline", recursive = true),
        absentDirectory("/var/lib/orphera/skyline", recursive = true),
        absentDirectory("/var/log/skyline", recursive = true),
        absentFile("/tmp/skyline-bootstrap.log"),
        absentFile(helper),
        absentFile(keystoneHelperPath("skyline"))
      ).map(_.after(stopped*))
      List(unregistered) ++ stopped ++ cleaned
