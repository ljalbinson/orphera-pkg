// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Removes what norun_openstack_lab.scala made, with no `command` either.
object norun_openstack_lab_remove extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List("tst23", "tst25")

  def describe(target: Node): List[ApplyResource] =
    val keystone = "https://tst6.ljalbinson.com:5000"
    val admin = Secrets.secret("keystone/admin")
    target.name match
      case "tst23" =>
        val ca = "/etc/kolla/magnum-ca/ca.crt"
        List(
          absentOpenstackFlavor(
            "the norun scratch flavor",
            "norun-flavor",
            keystone,
            admin,
            ca
          ),
          absentOpenstackKeypair(
            "the norun scratch key pair",
            "norun-key",
            keystone,
            admin,
            ca
          )
        )
      case _ =>
        List(
          absentOpenstackKeypair(
            "the norun scratch key pair of the trove user",
            "norun-owned",
            keystone,
            admin,
            "/etc/kolla/trove-ca/ca.crt",
            owner = Some(("trove", Secrets.secret("trove/service"))),
            project = "service"
          ),
          absentFile("/var/lib/orphera/norun/owned.pem")
        )
