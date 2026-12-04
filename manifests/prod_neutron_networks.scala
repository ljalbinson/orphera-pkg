// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// The external network of the prod cloud: the flat network `provider` (shared, external) with its
// subnet 10.10.2.0/24, as a declarative description (OrpheraApply). Routers take their gateway
// address from it and floating IPs come from it. It is the prod copy of the last step of
// neutron_single_node.scala; run it after prod_neutron_cluster.scala.
//
//   orphera apply manifests/prod_neutron_networks.scala --check
//   orphera apply manifests/prod_neutron_networks.scala
//
// The network is flat on the physical network `provider`, which every node maps to its bridge
// br-provider (port enp7s0, on the external network). The subnet has the gateway 10.10.2.1 and
// hands out 10.10.2.200 to 10.10.2.220; change them here if the external network is laid out
// differently. A network that exists is put right (its flags), one that is not flat on `provider`
// is an error, and so is a subnet with another CIDR.
//
// Runs on prod0 only: the network lives in the database, not on a node.
//
// Test it afterwards (a tenant network, a highly available router with its gateway on this
// network, removed again):
//   orphera run sudo orphera-neutron-api router-test --nodes prod0
object prod_neutron_networks extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List(ProdSite.initNode)

  // Keep in step with prod_neutron_cluster.scala.
  private val ksUrl = ProdSite.keystoneUrl
  private val adminPassword = Secrets.secret("prod/keystone/admin")
  private val caCert = "/etc/kolla/neutron-server/ca.crt"
  private val physnet = ProdSite.physnet

  def describe(node: Node): List[ApplyResource] =
    List(
      openstackNetwork(
        "make the flat provider network with its subnet",
        ProdSite.providerNetwork,
        ksUrl,
        adminPassword,
        caCert,
        flat = Some(physnet),
        shared = true,
        external = true,
        subnet = Some(
          OpenstackSubnet(
            ProdSite.providerNetwork,
            ProdSite.providerCidr,
            Some(ProdSite.providerGateway),
            Some(ProdSite.providerPool)
          )
        )
      )
    )
