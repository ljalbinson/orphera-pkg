// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// The `prod-images` pool and the `client.prod-glance` cephx user for the prod cloud's Glance, on
// a Ceph node (tst0) of the lab cluster, as a declarative description (OrpheraApply). The prod
// copy of glance_ceph.scala: a pool and a user of their own, so the lab's Glance and the prod
// Glance cannot touch each other's images.
//
//   orphera secrets generate prod/glance/ceph-key
//   orphera apply manifests/prod_glance_ceph.scala --check
//   orphera apply manifests/prod_glance_ceph.scala
//
// Run it before prod_glance_cluster.scala. See glance_ceph.scala for how the check works and
// for the cipher rule that applies to the key from the secret store.
object prod_glance_ceph extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List("tst0")

  // Keep in step with prod_glance_cluster.scala.
  private val cephKey = Secrets.secret("prod/glance/ceph-key")
  private val imagesPool = "prod-images"

  def describe(node: Node): List[ApplyResource] =
    val pool = cephPool(s"the $imagesPool pool", imagesPool)
    val user = cephUser(
      "the client.prod-glance cephx user and its key",
      "client.prod-glance",
      cephKey,
      List("mon" -> "profile rbd", "osd" -> s"profile rbd pool=$imagesPool")
    ).after(pool)
    List(pool, user)
