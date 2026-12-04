// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// The Keystone database and user on the prod Galera cluster, as a declarative description
// (OrpheraApply). The prod copy of keystone_database.scala: run it before
// prod_keystone_cluster.scala, whose db_sync needs the database.
//
//   orphera secrets generate prod/keystone/db
//   orphera apply manifests/prod_keystone_database.scala --check
//   orphera apply manifests/prod_keystone_database.scala
//
// The check is a real login as the Keystone user through the VIP (10.10.1.10, haproxy on
// prod0-prod2), the path keystone.conf uses. Runs on prod0, a Galera node: the root login is
// the unix socket. The user is `@'%'` because haproxy's tcp mode hides the client's address.
object prod_keystone_database extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List(ProdSite.initNode)

  // Keep in step with prod_keystone_cluster.scala.
  private val vip = ProdSite.vip
  private val dbName = "keystone"
  private val dbUser = "keystone"
  private val dbPassword = Secrets.secret("prod/keystone/db")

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
