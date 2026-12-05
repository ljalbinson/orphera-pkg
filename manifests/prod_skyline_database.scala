// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// The Skyline database and user on the prod Galera cluster, as a declarative description
// (OrpheraApply, docs/APPLY-DESIGN.md). prod_skyline_cluster.scala needs this to have run first,
// since its migrations would fail without the database, and one description cannot order its
// nodes.
//
//   orphera secrets generate prod/skyline/db
//   orphera apply manifests/prod_skyline_database.scala --check
//   orphera apply manifests/prod_skyline_database.scala
//
// The check is a real login as the Skyline user, through the VIP, to the skyline database:
// the path skyline.conf uses. Where it works, nothing is changed. Otherwise the database and
// user are created (IF NOT EXISTS, with the character set the Skyline documents give: utf8, utf8_general_ci) and the user's password is set to the one in the secret store,
// so a rotated password is applied by running this again. The user is `@'%'` because haproxy's tcp
// mode hides the real client address.
//
// Runs on prod0, a Galera node: the root login is the unix socket.
object prod_skyline_database extends OrpheraApply:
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

  // Keep in step with prod_skyline_cluster.scala.
  private val vip = ProdSite.vip
  private val dbName = "skyline"
  private val dbUser = "skyline"
  private val dbPassword = Secrets.secret("prod/skyline/db")

  def describe(node: Node): List[ApplyResource] =
    List(
      sqlDatabase(
        s"the $dbName database and the $dbUser user on the prod Galera cluster",
        List(dbName),
        dbUser,
        dbPassword,
        vip,
        charset = "utf8",
        collation = "utf8_general_ci"
      )
    )
