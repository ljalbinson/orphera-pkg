// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// The Designate database and user on the prod Galera cluster, as a declarative description
// (OrpheraApply, docs/APPLY-DESIGN.md). prod_designate_cluster.scala needs this to have run first,
// since its database sync would fail without the database, and one description cannot order its
// nodes.
//
//   orphera secrets generate prod/designate/db
//   orphera apply manifests/prod_designate_database.scala --check
//   orphera apply manifests/prod_designate_database.scala
//
// The check is a real login as the Designate user, through the VIP, to the designate database:
// the path designate.conf uses. Where it works, nothing is changed. Otherwise the database and
// user are created (IF NOT EXISTS) and the user's password is set to the one in the secret store,
// so a rotated password is applied by running this again. The user is `@'%'` because haproxy's tcp
// mode hides the real client address.
//
// Runs on prod0, a Galera node: the root login is the unix socket.
object prod_designate_database extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List(ProdSite.initNode)

  // Keep in step with prod_designate_cluster.scala.
  private val vip = ProdSite.vip
  private val dbName = "designate"
  private val dbUser = "designate"
  private val dbPassword = Secrets.secret("prod/designate/db")

  def describe(node: Node): List[ApplyResource] =
    List(
      sqlDatabase(
        s"the $dbName database and the $dbUser user on the prod Galera cluster",
        List(dbName),
        dbUser,
        dbPassword,
        vip
      )
    )
