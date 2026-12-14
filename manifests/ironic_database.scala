// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// The Ironic database and user on the lab Galera cluster (docs/IRONIC-DESIGN.md, decision D3), as a declarative
// description. Apply it before manifests/ironic_host.scala, whose database sync needs it; one description cannot
// order its nodes.
//
//   orphera apply manifests/ironic_database.scala --check
//   orphera apply manifests/ironic_database.scala
//
// As manila_database.scala: the check is a real login as the ironic user, through the VIP, to the ironic database;
// where it works, nothing changes. Otherwise the database and user are created (IF NOT EXISTS) and the user's
// password is set to the secret `ironic/db` (made on first use), so a rotated password is applied by running this
// again. The user is `@'%'` because haproxy's tcp mode hides the client's address.
//
// Runs on tst3, a Galera node: the root login is the unix socket. iro0 (10.10.1.80) reaches the VIP 10.10.5.100
// through the router.
object ironic_database extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List("tst3")

  // Keep in step with ironic_host.scala.
  private val vip = "10.10.5.100"
  private val dbName = "ironic"
  private val dbUser = "ironic"
  private val dbPassword = Secrets.secret("ironic/db")

  def describe(node: Node): List[ApplyResource] =
    List(
      sqlDatabase(
        s"the $dbName database and the $dbUser user on the Galera cluster",
        List(dbName),
        dbUser,
        dbPassword,
        vip
      )
    )
