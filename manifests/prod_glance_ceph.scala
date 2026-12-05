// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// The `prod-images` pool and the `client.prod-glance` cephx user for the prod cloud's Glance, on
// a Ceph node (tst0) of the lab cluster, as a declarative description (OrpheraApply). The prod
// copy of glance_ceph.scala: a pool and a user of their own, so the lab's Glance and the prod
// Glance cannot touch each other's images.
//
//   # a cephx key must be a valid key, not a random string (as utils/rotate-lab-secrets.sh makes them):
//   python3 -c 'import base64, os, struct, time; print(base64.b64encode(struct.pack("<HIIH", 1, int(time.time()), 0, 16) + os.urandom(16)).decode())' | orphera secrets set prod/glance/ceph-key
//   orphera apply manifests/prod_glance_ceph.scala --check
//   orphera apply manifests/prod_glance_ceph.scala
//
// Run it before prod_glance_cluster.scala. See glance_ceph.scala for how the check works and
// for the cipher rule that applies to the key from the secret store.
object prod_glance_ceph extends OrpheraApply:
  /** The prod cloud's names, addresses and ports: config/prod-site.env, which
    * utils/prod-*.sh read too.
    */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def cephAdminNode: String = site.str("PROD_CEPH_ADMIN_NODE")
    def cephImagesPool: String = site.str("PROD_CEPH_IMAGES_POOL")
    def cephGlanceUser: String = site.str("PROD_CEPH_GLANCE_USER")

  import Resources.*

  override def nodes: List[String] = List(ProdSite.cephAdminNode)

  // Keep in step with prod_glance_cluster.scala.
  private val cephKey = Secrets.secret("prod/glance/ceph-key")
  private val imagesPool = ProdSite.cephImagesPool

  def describe(node: Node): List[ApplyResource] =
    val pool = cephPool(s"the $imagesPool pool", imagesPool)
    val user = cephUser(
      s"the client.${ProdSite.cephGlanceUser} cephx user and its key",
      s"client.${ProdSite.cephGlanceUser}",
      cephKey,
      List("mon" -> "profile rbd", "osd" -> s"profile rbd pool=$imagesPool")
    ).after(pool)
    List(pool, user)
