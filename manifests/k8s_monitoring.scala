// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.ClusterPlaybookDsl.*

// Kubernetes cluster, step 12: monitoring. Needs k8s_ceph_csi.scala (volumes),
// k8s_gateway.scala (the front door) and k8s_oidc.scala (the Keycloak realm
// `k8s`, whose helper this one does not use; it has its own).
//
// Installs the Helm chart kube-prometheus-stack as the release `kps` in the
// namespace `monitoring`: Prometheus Operator, Prometheus (20 GiB volume, 15
// days), Alertmanager (2 GiB), Grafana (5 GiB), node-exporter on every node,
// kube-state-metrics, and the stock rules and dashboards. Everything with state
// runs on the infra nodes (nodeSelector pool=infra) and its volumes are Ceph
// RBD volumes (StorageClass ceph-rbd).
//
// Grafana is published at https://grafana.k8s.ljalbinson.com through the Gateway
// (an HTTPRoute on the https listener). People sign in with Keycloak: a client
// `grafana` in the realm `k8s` (confidential, secret k8s/grafana-client) with the
// `groups` claim; the group decides the Grafana role (k8s-admins -> Admin,
// k8s-developers -> Editor, k8s-viewers -> Viewer; a user in none of them is
// refused). Grafana trusts Keycloak's certificate through a ConfigMap holding the
// root CA. A local `admin` account stays for emergencies, with the password in the
// secret k8s/grafana-admin. Prometheus and Alertmanager are NOT published; reach
// them with `kubectl -n monitoring port-forward`.
//
// Known gaps, on purpose for now:
//   - The etcd, scheduler and controller-manager metrics are scraped, which needs them
//     to listen on the node address (set at init by k8s_cluster.scala, or afterwards by
//     k8s_kubeadm_config.scala); until then those three targets show as down.
//   - Cilium and Hubble metrics are not enabled; k8s_cilium_metrics.scala turns them on.
//   - Alertmanager has no receivers, so alerts show in its UI and in Grafana only;
//     k8s_alertmanager.scala adds the e-mail receiver (its settings are kept in
//     alertmanager-values.yaml, which this playbook applies again if it exists).
//
// The last stage queries Prometheus (through the API server's service proxy):
// all 10 nodes report node-exporter metrics, the 3 API servers and the kubelets
// are up; and checks Grafana over HTTPS: the health endpoint says the database
// is ok, and /login/generic_oauth redirects to
// the Keycloak realm k8s.
//
// Not compiled where this was written; the first run on scala0 is the first
// compile. Chart value names are from memory of kube-prometheus-stack and Grafana's
// chart; if Helm reports an unknown value or a pod does not start, the output says
// which.
object k8s_monitoring extends OrpheraClusterPlaybook:

  private val node = "tst30"
  private val kcNode = "tst26"
  private val kcFqdn = "tst26.ljalbinson.com"
  private val kcPort = 8443
  private val kcRealm = "k8s"
  private val issuer = s"https://$kcFqdn:$kcPort/realms/$kcRealm"
  private val domain = "k8s.ljalbinson.com"
  private val grafanaHost = s"grafana.$domain"
  private val ns = "monitoring"
  private val stateDir = "/etc/kubernetes/orphera"
  private val kc = "kubectl --kubeconfig /etc/kubernetes/admin.conf"

  private val kcAdminPassword = Secrets.secret("keycloak/admin")
  private val clientSecret = Secrets.secret("k8s/grafana-client")
  private val grafanaAdminPassword = Secrets.secret("k8s/grafana-admin")

  // ---- Keycloak client (runs on tst26) ----------------------------------

  private val clientPlan: ApplyPlan =
    import Resources.*
    val root = s"https://$grafanaHost"
    val (helper, made) = keycloakClient(
      "create the Keycloak client grafana",
      s"https://$kcFqdn:$kcPort",
      kcRealm,
      "grafana",
      "Grafana",
      clientSecret,
      kcAdminPassword,
      "/etc/keycloak/tls/ca.crt",
      root,
      root,
      List(s"$root/login/generic_oauth")
    )
    ApplyPlan.orFail("keycloak-grafana", List(helper, made))

  // ---- cluster side (tst30) ----------------------------------------------

  private def yamlQuote(text: String): String =
    "\"" + text.flatMap {
      case '\\' => "\\\\"
      case '"'  => "\\\""
      case '\n' => "\\n"
      case c    => c.toString
    } + "\""

  // The CA file has to be there before the ConfigMap can be made (a message that says where it comes from).
  private val caCheckScript =
    s"""set -e
       |[ -s $stateDir/ca.crt ] || { echo "$stateDir/ca.crt is missing; run k8s_cert_manager.scala first" >&2; exit 1; }
       |echo "the CA file is there"
       |""".stripMargin

  // The namespace, the CA ConfigMap and the OAuth Secret as `kubeObjects` (a description: made again if deleted,
  // applied again if the CA file or the client secret changes). The namespace is made here too: the ConfigMap and
  // the Secret must be there before the pods start.
  private val configPlan: ApplyPlan =
    import Resources.*
    val oauthSecret = yamlQuote(clientSecret.reveal)
    val (helper, made) = kubeObjects(
      "namespace, CA ConfigMap and OAuth Secret",
      "monitoring-config",
      Secret(s"""apiVersion: v1
                |kind: Namespace
                |metadata:
                |  name: $ns
                |---
                |apiVersion: v1
                |kind: ConfigMap
                |metadata:
                |  name: orphera-ca
                |  namespace: $ns
                |data:
                |  ca.crt: |
                |    @@CA@@
                |---
                |apiVersion: v1
                |kind: Secret
                |metadata:
                |  name: grafana-oauth
                |  namespace: $ns
                |type: Opaque
                |stringData:
                |  GF_AUTH_GENERIC_OAUTH_CLIENT_SECRET: $oauthSecret
                |""".stripMargin),
      yamlFrom = List("CA" -> s"$stateDir/ca.crt")
    )
    ApplyPlan.orFail("monitoring-config", List(helper, made))

  private val monitoringValues =
    s"""fullnameOverride: kps
       |kubeEtcd:
       |  enabled: true
       |kubeScheduler:
       |  enabled: true
       |kubeControllerManager:
       |  enabled: true
       |kubeProxy:
       |  enabled: false
       |defaultRules:
       |  disabled:
       |    # metrics-server (two replicas) is briefly unavailable now and then, which fired this warning and its
       |    # RESOLVED message every few hours. KubeAggregatedAPIErrors stays.
       |    KubeAggregatedAPIDown: true
       |prometheus:
       |  prometheusSpec:
       |    nodeSelector:
       |      pool: infra
       |    retention: 15d
       |    serviceMonitorSelectorNilUsesHelmValues: false
       |    podMonitorSelectorNilUsesHelmValues: false
       |    storageSpec:
       |      volumeClaimTemplate:
       |        spec:
       |          storageClassName: ceph-rbd
       |          accessModes: [ReadWriteOnce]
       |          resources:
       |            requests:
       |              storage: 20Gi
       |alertmanager:
       |  alertmanagerSpec:
       |    nodeSelector:
       |      pool: infra
       |    storage:
       |      volumeClaimTemplate:
       |        spec:
       |          storageClassName: ceph-rbd
       |          accessModes: [ReadWriteOnce]
       |          resources:
       |            requests:
       |              storage: 2Gi
       |prometheusOperator:
       |  nodeSelector:
       |    pool: infra
       |kube-state-metrics:
       |  nodeSelector:
       |    pool: infra
       |grafana:
       |  fullnameOverride: grafana
       |  adminPassword: '${grafanaAdminPassword.reveal}'
       |  nodeSelector:
       |    pool: infra
       |  deploymentStrategy:
       |    type: Recreate
       |  persistence:
       |    enabled: true
       |    type: pvc
       |    storageClassName: ceph-rbd
       |    size: 5Gi
       |  envFromSecret: grafana-oauth
       |  extraConfigmapMounts:
       |  - name: orphera-ca
       |    mountPath: /etc/grafana/ca
       |    configMap: orphera-ca
       |    readOnly: true
       |  grafana.ini:
       |    server:
       |      root_url: https://$grafanaHost
       |    auth.generic_oauth:
       |      enabled: true
       |      name: Keycloak
       |      allow_sign_up: true
       |      client_id: grafana
       |      scopes: openid profile email
       |      auth_url: $issuer/protocol/openid-connect/auth
       |      token_url: $issuer/protocol/openid-connect/token
       |      api_url: $issuer/protocol/openid-connect/userinfo
       |      use_pkce: true
       |      login_attribute_path: preferred_username
       |      groups_attribute_path: groups
       |      role_attribute_path: "contains(groups[*], 'k8s-admins') && 'Admin' || contains(groups[*], 'k8s-developers') && 'Editor' || contains(groups[*], 'k8s-viewers') && 'Viewer'"
       |      role_attribute_strict: true
       |      tls_client_ca: /etc/grafana/ca/ca.crt
       |""".stripMargin

  // k8s_alertmanager.scala keeps the e-mail receiver in alertmanager-values.yaml; it is passed after these
  // values when it exists, so a new install does not drop the receiver.
  private val installPlan: ApplyPlan =
    import Resources.*
    val (helper, installed) = helmRelease(
      "helm install kube-prometheus-stack",
      "kps",
      "prometheus-community/kube-prometheus-stack",
      "https://prometheus-community.github.io/helm-charts",
      ns,
      values = Some(Secret(monitoringValues)),
      minutes = 20,
      valuesFiles = List(s"$stateDir/alertmanager-values.yaml")
    )
    ApplyPlan.orFail("monitoring", List(helper, installed))

  // The route on the Gateway's https listener, as `kubeObjects`; the wait below is the check that the Gateway took it.
  private val routePlan: ApplyPlan =
    import Resources.*
    val (helper, made) = kubeObjects(
      s"HTTPRoute for $grafanaHost",
      "grafana-route",
      Secret(s"""apiVersion: gateway.networking.k8s.io/v1
                |kind: HTTPRoute
                |metadata:
                |  name: grafana
                |  namespace: $ns
                |spec:
                |  parentRefs:
                |  - name: public
                |    namespace: gateway
                |    sectionName: https
                |  hostnames:
                |  - $grafanaHost
                |  rules:
                |  - backendRefs:
                |    - name: grafana
                |      port: 80
                |""".stripMargin)
    )
    ApplyPlan.orFail("grafana-route", List(helper, made))

  private val routeWaitScript =
    s"""set -e
       |$kc -n $ns wait --for=jsonpath='{.status.parents[0].conditions[?(@.type=="Accepted")].status}'=True httproute/grafana --timeout=120s
       |""".stripMargin

  // Prometheus is queried through the API server's service proxy, so it need not be published.
  private val testScript =
    s"""set -e
       |q() {
       |  $kc get --raw "/api/v1/namespaces/$ns/services/kps-prometheus:9090/proxy/api/v1/query?query=$$(python3 -c 'import sys,urllib.parse; print(urllib.parse.quote(sys.argv[1]))' "$$1")" \\
       |    | python3 -c 'import sys,json; r=json.load(sys.stdin)["data"]["result"]; print(int(float(r[0]["value"][1])) if r else 0)'
       |}
       |want() {  # description, query, minimum
       |  GOT=0
       |  for I in $$(seq 1 40); do GOT=$$(q "$$2" 2>/dev/null || echo 0); [ "$$GOT" -ge "$$3" ] && break; sleep 5; done
       |  if [ "$$GOT" -ge "$$3" ]; then echo "ok    $$1: $$GOT"; else echo "FAIL  $$1: $$GOT (wanted at least $$3)" >&2; FAIL=1; fi
       |}
       |FAIL=0
       |want "nodes reporting node-exporter metrics" 'count(count by (instance) (node_uname_info))' 10
       |want "API servers up" 'count(up{job="apiserver"} == 1)' 3
       |want "kubelets up" 'count(up{job="kubelet"} == 1)' 10
       |want "kube-state-metrics up" 'count(up{job="kube-state-metrics"} == 1)' 1
       |echo "targets down right now: $$(q 'count(up == 0)')"
       |$kc get --raw "/api/v1/namespaces/$ns/services/kps-prometheus:9090/proxy/api/v1/query?query=up%3D%3D0" \\
       |  | python3 -c 'import sys,json; [print("  down: %s %s" % (r["metric"].get("job"), r["metric"].get("instance"))) for r in json.load(sys.stdin)["data"]["result"]]'
       |HEALTH=$$(curl -s --cacert $stateDir/ca.crt https://$grafanaHost/api/health | tr -d ' \\n')
       |echo "Grafana health: $$HEALTH"
       |case "$$HEALTH" in *'"database":"ok"'*) echo "ok    Grafana database ok" ;; *) echo "FAIL  Grafana health" >&2; FAIL=1 ;; esac
       |REDIR=$$(curl -s --cacert $stateDir/ca.crt -o /dev/null -w '%{redirect_url}' https://$grafanaHost/login/generic_oauth)
       |case "$$REDIR" in $issuer/protocol/openid-connect/auth*) echo "ok    /login/generic_oauth redirects to the Keycloak realm $kcRealm" ;; *) echo "FAIL  unexpected redirect: $$REDIR" >&2; FAIL=1 ;; esac
       |[ "$$FAIL" -eq 0 ] || exit 1
       |""".stripMargin

  val playbook: ClusterPlaybook =
    clusterPlaybook("k8s-monitoring")(
      stage("keycloak-grafana-client", kcNode)
        .task("create the Keycloak client grafana")(
          Task.Apply(clientPlan)
        )
        .build,
      stage("monitoring-config", node)
        .task("check that the CA file is there")(
          Task.RunCommand(List("sh", "-c", caCheckScript), timeoutSeconds = 60)
        )
        .task("namespace, CA ConfigMap and OAuth Secret")(
          Task.Apply(configPlan)
        )
        .build,
      stage("install-kube-prometheus-stack", node)
        .task("helm install kube-prometheus-stack")(
          Task.Apply(installPlan)
        )
        .build,
      stage("publish-grafana", node)
        .task(s"HTTPRoute for $grafanaHost")(
          Task.Apply(routePlan)
        )
        .task(s"wait for the Gateway to accept the route for $grafanaHost")(
          Task
            .RunCommand(List("sh", "-c", routeWaitScript), timeoutSeconds = 180)
        )
        .build,
      stage("test-monitoring", node)
        .task("query Prometheus and request Grafana")(
          Task.RunCommand(List("sh", "-c", testScript), timeoutSeconds = 600)
        )
        .task("monitoring ready")(
          Task.Debug(
            s"kube-prometheus-stack is running in $ns on the infra nodes; Grafana at https://$grafanaHost signs in with Keycloak (realm $kcRealm)."
          )
        )
        .build
    )
