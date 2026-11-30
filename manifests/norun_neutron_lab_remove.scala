// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Removes what norun_neutron_lab.scala made, with no `command` either.
object norun_neutron_lab_remove extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List("tst23")

  def describe(target: Node): List[ApplyResource] =
    val keystone = "https://tst6.ljalbinson.com:5000"
    val admin = Secrets.secret("keystone/admin")
    val ca = "/etc/kolla/magnum-ca/ca.crt"
    val network = absentOpenstackNetwork(
      "the norun scratch network",
      "norun-net",
      keystone,
      admin,
      ca
    )
    List(
      network,
      absentOpenstackSecurityGroup(
        "the norun scratch security group",
        "norun-sg",
        keystone,
        admin,
        ca
      ).after(network)
    )
