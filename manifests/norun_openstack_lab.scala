// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Lab test of a role with no `run` for the Nova kinds (docs/TYPED-ACTIONS-PLAN.md):
// a scratch flavor and key pairs, and no `command` anywhere, so the operator's
// role needs only apply-openstack.
//
//   tst23  the flavor `norun-flavor` and the admin's key pair `norun-key`
//   tst25  the key pair `norun-owned` of the trove user in project service, with
//          its private half kept in /var/lib/orphera/norun/owned.pem
//
//   orphera apply manifests/norun_openstack_lab.scala --check
//   orphera apply manifests/norun_openstack_lab.scala
//   NORUN_RAM=768 orphera apply manifests/norun_openstack_lab.scala
//
// The last one changes the memory, so the flavor is deleted and made again.
// norun_openstack_lab_remove.scala undoes it.
object norun_openstack_lab extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List("tst23", "tst25")

  private val ram =
    sys.env.get("NORUN_RAM").flatMap(_.toIntOption).getOrElse(512)

  def describe(target: Node): List[ApplyResource] =
    val keystone = "https://tst6.ljalbinson.com:5000"
    val admin = Secrets.secret("keystone/admin")
    target.name match
      case "tst23" =>
        val ca = "/etc/kolla/magnum-ca/ca.crt"
        List(
          openstackFlavor(
            "the norun scratch flavor",
            "norun-flavor",
            "norun.flavor",
            ram,
            1,
            1,
            keystone,
            admin,
            ca
          ),
          openstackKeypair(
            "the norun scratch key pair",
            "norun-key",
            keystone,
            admin,
            ca
          )
        )
      case _ =>
        List(
          openstackKeypair(
            "the norun scratch key pair of the trove user",
            "norun-owned",
            keystone,
            admin,
            "/etc/kolla/trove-ca/ca.crt",
            owner = Some(("trove", Secrets.secret("trove/service"))),
            project = "service",
            privateKeyFile = Some("/var/lib/orphera/norun/owned.pem")
          )
        )
