// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.ClusterPlaybookDsl.*

// DRAFT. The Cluster API management cluster of the prod cloud, on the VM prod5 (PROD_CAPI_NODE in
// config/prod-site.env, 10.10.1.25): capi_management_cluster.scala of the lab, with the node, its address and the
// DNS domain taken from the site file. A single-node k3s with Cluster API, the OpenStack infrastructure provider
// (CAPO), the Azimuth addon provider and the Azimuth OpenStack janitor. It is the first half of Magnum with the
// Cluster API Helm driver (the prod Magnum manifests, the next stage, are the second): Magnum does not build
// Kubernetes clusters itself, it asks this cluster to, through the Helm chart `openstack-cluster`.
//
// What it installs on prod5:
//   - k3s (one server, no traefik, no servicelb), version K3S_VERSION
//   - helm 3 and clusterctl (binaries, from get.helm.sh and the Cluster API GitHub release)
//   - Cluster API core, the kubeadm bootstrap and control-plane providers, cert-manager and CAPO, installed by
//     `clusterctl init --infrastructure openstack`
//   - cluster-api-addon-provider and cluster-api-janitor-openstack, from the Azimuth Helm repositories
//   - /var/lib/orphera/capi/kubeconfig: the kubeconfig of this cluster for Magnum, with the server address
//     https://prod5.ljalbinson.com:6443 (mode 0600). On prod the Magnum containers run on the three control
//     nodes, not here: the next stage copies this file to them.
//
// The same environment variables as the lab version pin versions (each empty means the newest, and the versions
// that were installed are written to /var/lib/orphera/capi/versions.txt):
//   K3S_VERSION (e.g. v1.31.4+k3s1)   HELM_VERSION (default v3.16.4)
//   CAPI_VERSION (e.g. v1.9.5)         CAPO_VERSION (e.g. v0.11.5)
//   ADDON_PROVIDER_VERSION (default 0.15.1: 0.16.x installs add-ons with Helm 4, which waits for custom resources to
//                           become ready; the NVIDIA GPU operator's ClusterPolicy never does on a cluster without
//                           GPUs or a Prometheus ServiceMonitor CRD, so every Magnum cluster stalled in CREATE_IN_PROGRESS)
//   JANITOR_VERSION                (chart version)
//   ORC_VERSION                        (OpenStack Resource Controller, default v2.0.3; CAPO needs its CRDs)
//
// Network: prod5 needs to reach get.k3s.io, github.com (release downloads), ghcr.io, registry.k8s.io, quay.io and
// azimuth-cloud.github.io. If it cannot, the playbook stops at the first download with the address it could not
// reach. The clusters it builds are on the prod cloud's networks: it must also reach their API servers (the
// provider network, 10.10.2.0/24, through the gateway) once Magnum makes them.
//
// Resources: prod5 has 4 vCPU and 8 GB (config/prod5.yaml). k3s plus the Cluster API controllers use about 2 GB.
//
// The playbook is repeatable: components already installed are left alone (clusterctl init and helm upgrade
// --install are idempotent). Run it through `utils/prod-build.sh --yes --only capi`, which also makes the VM, or
// with `orphera cluster-playbook prod_capi_management_cluster.scala`. Not compiled where this was written.

object prod_capi_management_cluster extends OrpheraClusterPlaybook:

  /** The names and addresses this playbook needs, from the site file the other
    * prod manifests and the utils/prod-*.sh scripts read too.
    */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def domain: String = site.str("PROD_DOMAIN")
    def capiNode: (String, String) =
      site
        .nodes("PROD_CAPI_NODE")
        .headOption
        .getOrElse(
          throw new IllegalArgumentException(
            "PROD_CAPI_NODE (name=address) is not in the prod site file"
          )
        )

  private val node = ProdSite.capiNode._1
  private val fqdn = s"$node.${ProdSite.domain}"
  private val nodeIp = ProdSite.capiNode._2
  private val stateDir = "/var/lib/orphera/capi"

  private def env(name: String, default: String = ""): String =
    sys.env.get(name).map(_.trim).filter(_.nonEmpty).getOrElse(default)

  private val k3sVersion = env("K3S_VERSION")
  private val helmVersion = env("HELM_VERSION", "v3.16.4")
  private val capiVersion = env("CAPI_VERSION")
  private val capoVersion = env("CAPO_VERSION")
  private val addonVersion = env("ADDON_PROVIDER_VERSION", "0.15.1")
  private val janitorVersion = env("JANITOR_VERSION")
  // ORC (OpenStack Resource Controller) is a separate project that CAPO v0.12 and later need; clusterctl does
  // not install it. Without its CRDs the CAPO controller crash-loops and its webhook has no endpoints.
  private val orcVersion = env("ORC_VERSION", "v2.0.3")

  private def fill(s: String): String =
    s.replace("@@STATE@@", stateDir)
      .replace("@@FQDN@@", fqdn)
      .replace("@@IP@@", nodeIp)
      .replace("@@K3S@@", k3sVersion)
      .replace("@@HELM@@", helmVersion)
      .replace("@@CAPI@@", capiVersion)
      .replace("@@CAPO@@", capoVersion)
      .replace("@@ADDON@@", addonVersion)
      .replace("@@JANITOR@@", janitorVersion)
      .replace("@@ORC@@", orcVersion)

  private val k3sScript =
    fill("""set -e
      |mkdir -p @@STATE@@
      |if [ -x /usr/local/bin/k3s ] && systemctl is-active --quiet k3s; then
      |  echo "k3s is running: $(k3s --version | head -n 1)"
      |else
      |  if [ -n "@@K3S@@" ]; then export INSTALL_K3S_VERSION="@@K3S@@"; fi
      |  export INSTALL_K3S_EXEC="server --disable traefik --disable servicelb --write-kubeconfig-mode 0600 --tls-san @@FQDN@@ --tls-san @@IP@@"
      |  if ! curl -fsSL --retry 3 --connect-timeout 30 https://get.k3s.io -o @@STATE@@/k3s-install.sh; then
      |    echo "cannot download https://get.k3s.io from this node" >&2
      |    exit 1
      |  fi
      |  sh @@STATE@@/k3s-install.sh
      |fi
      |for i in $(seq 1 60); do
      |  if k3s kubectl get nodes 2>/dev/null | grep -qw Ready; then break; fi
      |  sleep 5
      |done
      |k3s kubectl get nodes | grep -qw Ready || { echo "the k3s node is not Ready after 5 minutes" >&2; exit 1; }
      |k3s kubectl get nodes
      |""".stripMargin)

  private val toolsScript =
    fill("""set -e
      |if ! command -v helm >/dev/null 2>&1; then
      |  curl -fsSL --retry 3 --connect-timeout 30 -o @@STATE@@/helm.tgz https://get.helm.sh/helm-@@HELM@@-linux-amd64.tar.gz || { echo "cannot download helm @@HELM@@ from get.helm.sh" >&2; exit 1; }
      |  tar -xzf @@STATE@@/helm.tgz -C @@STATE@@ linux-amd64/helm
      |  install -m 0755 @@STATE@@/linux-amd64/helm /usr/local/bin/helm
      |  rm -rf @@STATE@@/linux-amd64 @@STATE@@/helm.tgz
      |fi
      |if ! command -v clusterctl >/dev/null 2>&1; then
      |  if [ -n "@@CAPI@@" ]; then URL=https://github.com/kubernetes-sigs/cluster-api/releases/download/@@CAPI@@/clusterctl-linux-amd64; else URL=https://github.com/kubernetes-sigs/cluster-api/releases/latest/download/clusterctl-linux-amd64; fi
      |  curl -fsSL --retry 3 --connect-timeout 30 -o @@STATE@@/clusterctl "$URL" || { echo "cannot download clusterctl from $URL" >&2; exit 1; }
      |  install -m 0755 @@STATE@@/clusterctl /usr/local/bin/clusterctl
      |  rm -f @@STATE@@/clusterctl
      |fi
      |helm version --short
      |clusterctl version -o short
      |""".stripMargin)

  // The kubeconfig for Magnum and for the commands below. k3s writes 127.0.0.1; Magnum runs on the control nodes, so
  // the address is the name the certificate carries (--tls-san), which works from other hosts.
  private val kubeconfigScript =
    fill("""set -e
      |sed "s|https://127.0.0.1:6443|https://@@FQDN@@:6443|" /etc/rancher/k3s/k3s.yaml > @@STATE@@/kubeconfig.new
      |chmod 600 @@STATE@@/kubeconfig.new
      |mv @@STATE@@/kubeconfig.new @@STATE@@/kubeconfig
      |KUBECONFIG=@@STATE@@/kubeconfig k3s kubectl get nodes >/dev/null || { echo "the kubeconfig does not work against https://@@FQDN@@:6443" >&2; exit 1; }
      |echo "kubeconfig written to @@STATE@@/kubeconfig"
      |""".stripMargin)

  private val capiScript =
    fill("""set -e
      |export KUBECONFIG=@@STATE@@/kubeconfig
      |INFRA=openstack
      |if [ -n "@@CAPO@@" ]; then INFRA=openstack:@@CAPO@@; fi
      |ARGS="--infrastructure $INFRA"
      |if [ -n "@@CAPI@@" ]; then ARGS="$ARGS --core cluster-api:@@CAPI@@ --bootstrap kubeadm:@@CAPI@@ --control-plane kubeadm:@@CAPI@@"; fi
      |echo "clusterctl init $ARGS"
      |clusterctl init $ARGS 2>&1 | tail -n 25
      |echo "installing ORC @@ORC@@"
      |k3s kubectl apply --server-side --force-conflicts -f "https://github.com/k-orc/openstack-resource-controller/releases/download/@@ORC@@/install.yaml" || { echo "cannot install ORC @@ORC@@ (set ORC_VERSION)" >&2; exit 1; }
      |for crd in images.openstack.k-orc.cloud servers.openstack.k-orc.cloud; do
      |  k3s kubectl wait --for=condition=Established crd/$crd --timeout=120s || { echo "CRD $crd did not appear" >&2; exit 1; }
      |  k3s kubectl label crd/$crd clusterctl.cluster.x-k8s.io/move= --overwrite
      |done
      |k3s kubectl -n capo-system rollout restart deployment capo-controller-manager
      |for ns in cert-manager capi-system capi-kubeadm-bootstrap-system capi-kubeadm-control-plane-system capo-system; do
      |  k3s kubectl -n $ns wait --for=condition=Available deployment --all --timeout=600s || { echo "deployments in $ns are not available" >&2; k3s kubectl -n $ns get pods >&2; exit 1; }
      |done
      |echo "Cluster API, CAPO and cert-manager are available"
      |""".stripMargin)

  private val addonsScript =
    fill("""set -e
      |export KUBECONFIG=@@STATE@@/kubeconfig
      |helm repo add azimuth-addon https://azimuth-cloud.github.io/cluster-api-addon-provider >/dev/null
      |helm repo add azimuth-janitor https://azimuth-cloud.github.io/cluster-api-janitor-openstack >/dev/null
      |if ! helm repo update >/dev/null; then
      |  echo 'cannot reach azimuth-cloud.github.io' >&2
      |  exit 1
      |fi
      |ADDON_ARGS=
      |JAN_ARGS=
      |if [ -n '@@ADDON@@' ]; then ADDON_ARGS='--version @@ADDON@@'; fi
      |if [ -n '@@JANITOR@@' ]; then JAN_ARGS='--version @@JANITOR@@'; fi
      |helm upgrade --install cluster-api-addon-provider azimuth-addon/cluster-api-addon-provider --namespace capi-addon-system --create-namespace $ADDON_ARGS --wait --timeout 10m
      |helm upgrade --install cluster-api-janitor-openstack azimuth-janitor/cluster-api-janitor-openstack --namespace capi-janitor-system --create-namespace $JAN_ARGS --wait --timeout 10m
      |{
      |  echo "k3s: $(k3s --version | head -n 1)"
      |  echo "helm: $(helm version --short)"
      |  echo "clusterctl: $(clusterctl version -o short)"
      |  clusterctl upgrade plan 2>/dev/null | sed -n '/Providers/,$p' | head -n 12 || true
      |  helm list -A
      |  k3s kubectl get deployments -A -o custom-columns=NS:.metadata.namespace,NAME:.metadata.name,IMAGE:.spec.template.spec.containers[0].image
      |} > @@STATE@@/versions.txt 2>&1
      |echo "addon provider and janitor installed; versions in @@STATE@@/versions.txt"
      |""".stripMargin)

  private val checkScript =
    fill("""set -e
      |export KUBECONFIG=@@STATE@@/kubeconfig
      |for crd in clusters.cluster.x-k8s.io openstackclusters.infrastructure.cluster.x-k8s.io kubeadmcontrolplanes.controlplane.cluster.x-k8s.io; do
      |  k3s kubectl get crd $crd >/dev/null || { echo "CRD $crd is missing" >&2; exit 1; }
      |done
      |k3s kubectl get crd | grep -c addons.stackhpc.com | sed 's/^/addon CRDs: /'
      |k3s kubectl -n capo-system wait --for=condition=Available deployment/capo-controller-manager --timeout=120s || { echo "the CAPO controller is not available" >&2; k3s kubectl -n capo-system logs deploy/capo-controller-manager --tail=15 >&2; exit 1; }
      |k3s kubectl -n capo-system get endpoints capo-webhook-service -o jsonpath='{.subsets[0].addresses[0].ip}' | grep -q . || { echo "the CAPO webhook service has no endpoints" >&2; exit 1; }
      |k3s kubectl get pods -A | grep -vE 'Running|Completed|NAME' || true
      |echo "management cluster ready at https://@@FQDN@@:6443"
      |""".stripMargin)

  // The tools the scripts below call. `pkg` waits for apt and dpkg to be idle itself (unattended-upgrades on a
  // fresh VM), as the wait step it replaces did.
  private val packagesPlan: ApplyPlan =
    import Resources.pkg
    ApplyPlan.orFail(
      "capi-packages",
      List("curl", "ca-certificates", "tar").map(pkg(_, updateCache = true))
    )

  private def run(script: String, seconds: Int = 120): Task =
    Task.RunCommand(List("sh", "-c", script), timeoutSeconds = seconds)

  val playbook: ClusterPlaybook =
    clusterPlaybook("prod-capi-management-cluster")(
      stage("install-capi-management-cluster", node)
        .task("install curl and tar")(Task.Apply(packagesPlan))
        .task("install k3s")(run(k3sScript, 900))
        .task("install helm and clusterctl")(run(toolsScript, 600))
        .task("write the kubeconfig for Magnum")(run(kubeconfigScript))
        .task("install Cluster API, CAPO and cert-manager")(
          run(capiScript, 1500)
        )
        .task("install the addon provider and the OpenStack janitor")(
          run(addonsScript, 1500)
        )
        .task("check the management cluster")(run(checkScript, 120))
        .build
    )
