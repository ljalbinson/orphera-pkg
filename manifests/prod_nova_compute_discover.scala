// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.kolla.*

// Maps the compute hosts of prod_nova_compute.scala (prod3, prod4) into cell1, as a declarative description
// (OrpheraApply). Apply it after prod_nova_compute.scala: the hosts must have registered their nova-compute
// service, which is what that manifest waits for.
//
//   orphera apply manifests/prod_nova_compute_discover.scala --check
//   orphera apply manifests/prod_nova_compute_discover.scala
//
// It runs on prod0 and uses the nova.conf that prod_nova_cluster.scala keeps for the nova-api service, with
// the same image, in a one-off container. The step is skipped when `cell_v2
// list_hosts` already shows every compute host, so a second run changes nothing; the Nova scheduler also
// discovers hosts by itself every 60 s (discover_hosts_in_cells_interval), this step only avoids the wait.
// Keep `computeHosts` in step with prod_nova_compute.scala.
object prod_nova_compute_discover extends OrpheraApply:
  /** The prod cloud's names, addresses and ports: config/prod-site.env, which
    * utils/prod-*.sh read too.
    */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def kollaRegistry: String = site.str("PROD_KOLLA_REGISTRY")
    def controlNodes: List[(String, String)] = site.nodes("PROD_CONTROL_NODES")
    def computeNodes: List[(String, String)] = site.nodes("PROD_COMPUTE_NODES")
    def controlNames: List[String] = controlNodes.map(_._1)
    def computeNames: List[String] = computeNodes.map(_._1)

    /** The node that does the one-writer steps. */
    def initNode: String =
      site
        .get("PROD_INIT_NODE")
        .getOrElse(controlNames.headOption.getOrElse(""))

  import Resources.*

  private val controlNode = ProdSite.initNode
  private val computeHosts = ProdSite.computeNames

  private val registry = ProdSite.kollaRegistry
  private val apiImage =
    Image("nova-api", Release.R2025_1, Base.UbuntuNoble, registry).ref
  private val confRoot = "/etc/kolla"
  private val logDir = "/var/log/kolla/nova"

  override def nodes: List[String] = List(controlNode)

  private val nm =
    s"""podman run --rm --network host --user root --entrypoint nova-manage -v $confRoot/nova-api/nova.conf:/etc/nova/nova.conf:ro,z -v $logDir:/var/log/kolla/nova:z $apiImage"""

  // True when cell_v2 list_hosts names every compute host.
  private val allMapped =
    s"""NM="$nm"
       |OUT=$$($$NM cell_v2 list_hosts 2>/dev/null) || exit 1
       |for h in ${computeHosts.mkString(
        " "
      )}; do printf '%s\\n' "$$OUT" | grep -qw "$$h" || exit 1; done""".stripMargin

  // The services may have registered a moment ago: discover, check, and try again for up to a minute.
  private val discoverScript =
    s"""NM="$nm"
       |for i in $$(seq 1 12); do
       |  $$NM cell_v2 discover_hosts --verbose
       |  OUT=$$($$NM cell_v2 list_hosts)
       |  MISSING=""
       |  for h in ${computeHosts.mkString(
        " "
      )}; do printf '%s\\n' "$$OUT" | grep -qw "$$h" || MISSING="$$MISSING $$h"; done
       |  if [ -z "$$MISSING" ]; then echo "compute hosts mapped into cell1"; exit 0; fi
       |  sleep 5
       |done
       |echo "not mapped after a minute:$$MISSING (is nova-compute registered? see orphera-compute-api report on that node)" >&2
       |exit 1""".stripMargin

  def describe(target: Node): List[ApplyResource] =
    List(
      command(
        s"map ${computeHosts.mkString(", ")} into cell1 (nova-manage cell_v2 discover_hosts)",
        discoverScript,
        unless = allMapped,
        timeout = 240
      )
    )
