// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// The Nova databases (nova_api, nova, nova_cell0) and user on the prod Galera cluster, as a declarative
// description (OrpheraApply, docs/APPLY-DESIGN.md). It was the first stage of
// prod_nova_cluster.scala when that was a cluster playbook; the description
// for the Nova node (prod_nova_cluster.scala) needs this to have run
// first, since its db_sync would fail without the database, and one description
// cannot order its nodes.
//
//   orphera secrets generate prod/nova/db
//   orphera apply manifests/prod_nova_database.scala --check
//   orphera apply manifests/prod_nova_database.scala
//
// The check is a real login as the Nova user, through the VIP, to each of the
// three databases (nova_api, nova, nova_cell0): the paths nova.conf uses. Where it works, nothing is
// changed. Otherwise the database and user are created (IF NOT EXISTS) and the
// user's password is set to the one in the secret store, so a rotated password
// is applied by running this again. The user is `@'%'` because haproxy's tcp
// mode hides the real client address (as in wordpress_site.scala).
//
// Runs on prod0, a Galera node: the root login is the unix socket.
//
// Test-only credentials from the secret store (`orphera secrets`), as before.
object prod_nova_database extends OrpheraApply:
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

  // Keep in step with prod_nova_cluster.scala.
  private val vip = ProdSite.vip
  private val dbs = List("nova_api", "nova", "nova_cell0")
  private val dbUser = "nova"
  private val dbPassword = Secrets.secret("prod/nova/db")

  def describe(node: Node): List[ApplyResource] =
    List(
      sqlDatabase(
        "the " + dbs.mkString(
          ", "
        ) + " databases and the " + dbUser + " user on the prod Galera cluster",
        dbs,
        dbUser,
        dbPassword,
        vip
      )
    )
