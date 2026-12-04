// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// The prod copy of cinder_database.scala (prod0, the prod Galera VIP, secret prod/cinder/db).
// Run it before prod_cinder_cluster.scala.
//   orphera secrets generate prod/cinder/db

// The Cinder database and user on the prod Galera cluster, as a declarative
// description (OrpheraApply, docs/APPLY-DESIGN.md). It was the first stage of
// prod_cinder_cluster.scala when that was a cluster playbook; the description
// for the Cinder node (prod_cinder_cluster.scala) needs this to have run
// first, since its db_sync would fail without the database, and one description
// cannot order its nodes.
//
//   orphera apply manifests/prod_cinder_database.scala --check
//   orphera apply manifests/prod_cinder_database.scala
//
// The check is a real login as the Cinder user, through the VIP, to the
// cinder database: the path cinder-api.conf uses. Where it works, nothing is
// changed. Otherwise the database and user are created (IF NOT EXISTS) and the
// user's password is set to the one in the secret store, so a rotated password
// is applied by running this again. The user is `@'%'` because haproxy's tcp
// mode hides the real client address (as in wordpress_site.scala).
//
// Runs on prod0, a Galera node: the root login is the unix socket.
//
// Test-only credentials from the secret store (`orphera secrets`), as before.
object prod_cinder_database extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List(ProdSite.initNode)

  // Keep in step with prod_cinder_cluster.scala.
  private val vip = ProdSite.vip
  private val dbName = "cinder"
  private val dbUser = "cinder"
  private val dbPassword = Secrets.secret("prod/cinder/db")

  def describe(node: Node): List[ApplyResource] =
    List(
      sqlDatabase(
        s"the $dbName database and $dbUser user on the prod Galera cluster",
        List(dbName),
        dbUser,
        dbPassword,
        vip
      )
    )
