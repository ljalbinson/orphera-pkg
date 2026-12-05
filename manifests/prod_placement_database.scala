// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// The prod copy of placement_database.scala (prod0, the prod Galera VIP, secret prod/placement/db).
// Run it before prod_placement_cluster.scala.
//   orphera secrets generate prod/placement/db

// The Placement database and user on the prod Galera cluster, as a declarative
// description (OrpheraApply, docs/APPLY-DESIGN.md). It was the first stage of
// prod_placement_cluster.scala when that was a cluster playbook; the description
// for the Placement node (prod_placement_cluster.scala) needs this to have run
// first, since its db_sync would fail without the database, and one description
// cannot order its nodes.
//
//   orphera apply manifests/prod_placement_database.scala --check
//   orphera apply manifests/prod_placement_database.scala
//
// The check is a real login as the Placement user, through the VIP, to the
// placement database: the path placement.conf uses. Where it works, nothing is
// changed. Otherwise the database and user are created (IF NOT EXISTS) and the
// user's password is set to the one in the secret store, so a rotated password
// is applied by running this again. The user is `@'%'` because haproxy's tcp
// mode hides the real client address (as in wordpress_site.scala).
//
// Runs on prod0, a Galera node: the root login is the unix socket.
//
// Test-only credentials from the secret store (`orphera secrets`), as before.
object prod_placement_database extends OrpheraApply:
  /** The prod cloud's names, addresses and ports: config/prod-site.env, which
    * utils/prod-*.sh read too.
    */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def vip: String = site.str("PROD_VIP")
    def controlNodes: List[(String, String)] = site.nodes("PROD_CONTROL_NODES")
    def controlNames: List[String] = controlNodes.map(_._1)

    /** The node that does the one-writer steps. */
    def initNode: String =
      site
        .get("PROD_INIT_NODE")
        .getOrElse(controlNames.headOption.getOrElse(""))

  import Resources.*

  override def nodes: List[String] = List(ProdSite.initNode)

  // Keep in step with prod_placement_cluster.scala.
  private val vip = ProdSite.vip
  private val dbName = "placement"
  private val dbUser = "placement"
  private val dbPassword = Secrets.secret("prod/placement/db")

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
