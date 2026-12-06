// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// The `octavia` vhost and user on the prod RabbitMQ cluster (prod_rabbitmq_cluster.scala), as a declarative
// description (OrpheraApply, docs/APPLY-DESIGN.md). prod_octavia_cluster.scala needs this to have run first,
// and one description cannot order its nodes.
//
//   orphera secrets generate prod/octavia/rabbit
//   orphera apply manifests/prod_octavia_rabbitmq.scala --check
//   orphera apply manifests/prod_octavia_rabbitmq.scala
//
// Why a vhost and a user of its own, not the `openstack` user of the `/` vhost the other services use: as
// in the lab, Octavia's messages (the API to the workers) stay on a bus of their own, so that a mistake
// or a purge there cannot touch the queues of Nova or Neutron.
//
// The check is on the broker: the vhost exists, the user can authenticate with the password from the
// secret store, and has full permissions on the vhost. Where all three hold, nothing is changed. The user
// is made on one node; the cluster carries it to the others. With no running `rabbitmq` container on the
// node the step fails and says to apply prod_rabbitmq_cluster.scala first.
object prod_octavia_rabbitmq extends OrpheraApply:
  /** The prod cloud's names, addresses and ports: config/prod-site.env, which
    * utils/prod-*.sh read too.
    */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def controlNodes: List[(String, String)] = site.nodes("PROD_CONTROL_NODES")
    def controlNames: List[String] = controlNodes.map(_._1)

    /** The node that does the one-writer steps. */
    def initNode: String =
      site
        .get("PROD_INIT_NODE")
        .getOrElse(controlNames.headOption.getOrElse(""))

  import Resources.*

  override def nodes: List[String] = List(ProdSite.initNode)

  // Keep in step with prod_octavia_cluster.scala.
  private val rabbitUser = "octavia"
  private val rabbitPassword = Secrets.secret("prod/octavia/rabbit")
  private val rabbitVhost = "octavia"

  def describe(node: Node): List[ApplyResource] =
    List(
      rabbitAccount(
        s"the $rabbitVhost vhost and the $rabbitUser user on RabbitMQ",
        rabbitVhost,
        rabbitUser,
        rabbitPassword
      )
    )
