// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Lab test of a role with no `run` for the Neutron kinds (docs/TYPED-ACTIONS-PLAN.md):
// a scratch tenant network with a subnet and a security group, and no `command`
// anywhere, so the operator's role needs only apply-openstack.
//
//   tst23  the network `norun-net` (subnet 10.77.0.0/24) and the security group
//          `norun-sg` (ssh and ping in), both in project admin
//
//   orphera apply manifests/norun_neutron_lab.scala --check
//   orphera apply manifests/norun_neutron_lab.scala
//   NORUN_SHARED=true NORUN_PORT=8080 orphera apply manifests/norun_neutron_lab.scala
//
// The last one puts the network's shared flag right and adds a rule to the group.
// norun_neutron_lab_remove.scala undoes it.
object norun_neutron_lab extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List("tst23")

  private val shared = sys.env.get("NORUN_SHARED").contains("true")
  private val extraPort = sys.env.get("NORUN_PORT").flatMap(_.toIntOption)

  def describe(target: Node): List[ApplyResource] =
    val keystone = "https://tst6.ljalbinson.com:5000"
    val admin = Secrets.secret("keystone/admin")
    val ca = "/etc/kolla/magnum-ca/ca.crt"
    List(
      openstackNetwork(
        "the norun scratch network",
        "norun-net",
        keystone,
        admin,
        ca,
        shared = shared,
        subnet = Some(OpenstackSubnet("norun-subnet", "10.77.0.0/24"))
      ),
      openstackSecurityGroup(
        "the norun scratch security group",
        "norun-sg",
        "Orphera norun lab",
        List(("tcp", Some(22)), ("icmp", None)) ++
          extraPort.toList.map(p => ("tcp", Some(p))),
        keystone,
        admin,
        ca
      )
    )
