// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// The `prod-volumes` pool and the `client.prod-cinder` cephx user for the prod cloud's Cinder, on
// a Ceph node (tst0) of the lab cluster, as a declarative description (OrpheraApply). The prod
// copy of cinder_ceph.scala: a pool and a user of their own, so the lab's Cinder and the prod
// Cinder cannot touch each other's volumes.
//
//   # a cephx key must be a valid key, not a random string (as utils/rotate-lab-secrets.sh makes them):
//   python3 -c 'import base64, os, struct, time; print(base64.b64encode(struct.pack("<HIIH", 1, int(time.time()), 0, 16) + os.urandom(16)).decode())' | orphera secrets set prod/cinder/ceph-key
//   orphera apply manifests/prod_cinder_ceph.scala --check
//   orphera apply manifests/prod_cinder_ceph.scala
//
// Run it before prod_cinder_cluster.scala. See cinder_ceph.scala for how the check works and
// for the cipher rule that applies to the key from the secret store.
object prod_cinder_ceph extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List(ProdSite.cephAdminNode)

  // Keep in step with prod_cinder_cluster.scala.
  private val cephKey = Secrets.secret("prod/cinder/ceph-key")
  private val volumesPool = ProdSite.cephVolumesPool

  def describe(node: Node): List[ApplyResource] =
    val pool = cephPool(s"the $volumesPool pool", volumesPool)
    val user = cephUser(
      s"the client.${ProdSite.cephCinderUser} cephx user and its key",
      s"client.${ProdSite.cephCinderUser}",
      cephKey,
      List("mon" -> "profile rbd", "osd" -> s"profile rbd pool=$volumesPool")
    ).after(pool)
    List(pool, user)
