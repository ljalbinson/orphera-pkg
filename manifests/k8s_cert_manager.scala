// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.ClusterPlaybookDsl.*

// Kubernetes cluster, step 6: certificates. Installs cert-manager and a
// ClusterIssuer `orphera-ca` that signs with a sub-CA of the lab's test CA
// ("Orphera Test CA", created by keystone_single_node.scala on tst6). Needs
// k8s_cilium.scala (the nodes must be Ready).
//
// The sub-CA's private key is made on tst30 and never leaves the cluster
// side: tst30 makes a key and a certificate request, tst6 signs the request
// with the test CA (valid 5 years, may sign only end-entity certificates:
// pathlen 0), and the signed certificate and the root certificate come back
// to tst30. The root CA's key does not go into the cluster. The key and
// certificate become the Secret `orphera-sub-ca` in the cert-manager
// namespace. Re-running keeps the existing key and certificate.
//
// Certificates issued this way are trusted by anything that trusts the test
// CA, which every lab node already does.
//
// The last stage asks for a certificate for test.k8s.ljalbinson.com, waits for
// it to be issued and verifies it against the root CA; the test objects are
// removed afterwards.
//
// Not compiled where this was written; the first run on scala0 is the first
// compile.
object k8s_cert_manager extends OrpheraClusterPlaybook:

  private val node = "tst30"
  private val caNode = "tst6"
  private val caDir = "/etc/kolla/keystone-ca"
  private val stateDir = "/etc/kubernetes/orphera"
  private val kc = "kubectl --kubeconfig /etc/kubernetes/admin.conf"

  // The key is made once and kept; the request is made again only when it is missing or is not for the key.
  private val requestPlan: ApplyPlan =
    import Resources.*
    val dir = requirePaths(
      s"check that $stateDir exists",
      List(stateDir),
      hint = "k8s_cluster.scala makes it",
      directories = true
    )
    ApplyPlan.orFail(
      "sub-ca-request",
      List(
        dir,
        x509Request(
          "make the sub-CA key and request",
          s"$stateDir/subca.key",
          s"$stateDir/subca.csr",
          "Orphera Kubernetes Sub CA",
          keyBits = 4096
        ).after(dir)
      )
    )

  // A sub-CA that may sign only end certificates (pathlen 0). It is signed again when the key in the request is not
  // the one the certificate is for, the certificate does not verify against the root, or little of it is left.
  private val signPlan: ApplyPlan =
    ApplyPlan.orFail(
      "sign-sub-ca",
      List(
        Resources.x509Sign(
          "sign the request with the test CA",
          s"$caDir/k8s-subca.csr",
          s"$caDir/k8s-subca.crt",
          s"$caDir/ca.crt",
          s"$caDir/ca.key",
          days = 1825,
          subCa = true
        )
      )
    )

  // The chart as a `helmRelease` (see k8s_metrics_server.scala): installed with `helm upgrade --install --wait`,
  // skipped while the description last installed is the one below and the release is deployed.
  private val installPlan: ApplyPlan =
    import Resources.*
    val (helper, installed) = helmRelease(
      "helm install cert-manager",
      "cert-manager",
      "jetstack/cert-manager",
      "https://charts.jetstack.io",
      "cert-manager",
      set = List("crds.enabled" -> "true")
    )
    ApplyPlan.orFail("cert-manager", List(helper, installed))

  // The certificate has to chain to the root and the key has to belong to it, before either goes into the cluster.
  private val subCaCheckScript =
    s"""set -e
       |cd $stateDir
       |openssl verify -CAfile ca.crt subca.crt
       |# the key must belong to the certificate
       |[ "$$(openssl x509 -in subca.crt -noout -pubkey | openssl sha256)" = "$$(openssl pkey -in subca.key -pubout | openssl sha256)" ] \\
       |  || { echo "subca.key does not match subca.crt; remove $caDir/k8s-subca.crt on $caNode and re-run" >&2; exit 1; }
       |echo "the sub-CA certificate chains to the root and the key belongs to it"
       |""".stripMargin

  // The sub-CA Secret (certificate, then the root, and the key; the files are read on the node when the helper
  // runs, so a new sub-CA is applied again) and the ClusterIssuer, as `kubeObjects`.
  private val issuerPlan: ApplyPlan =
    import Resources.*
    val (helper, made) = kubeObjects(
      "create the sub-CA secret and the ClusterIssuer",
      "cert-manager-issuer",
      Secret("""apiVersion: v1
               |kind: Secret
               |metadata:
               |  name: orphera-sub-ca
               |  namespace: cert-manager
               |type: kubernetes.io/tls
               |stringData:
               |  tls.crt: |
               |    @@SUBCA@@
               |    @@ROOTCA@@
               |  tls.key: |
               |    @@KEY@@
               |---
               |apiVersion: cert-manager.io/v1
               |kind: ClusterIssuer
               |metadata:
               |  name: orphera-ca
               |spec:
               |  ca:
               |    secretName: orphera-sub-ca
               |""".stripMargin),
      yamlFrom = List(
        "SUBCA" -> s"$stateDir/subca.crt",
        "ROOTCA" -> s"$stateDir/ca.crt",
        "KEY" -> s"$stateDir/subca.key"
      )
    )
    ApplyPlan.orFail("cert-manager-issuer", List(helper, made))

  private val issuerReadyScript =
    s"""set -e
       |$kc wait --for=condition=Ready clusterissuer/orphera-ca --timeout=120s
       |""".stripMargin

  private val testScript =
    s"""set -e
       |$kc create namespace cm-test --dry-run=client -o yaml | $kc apply -f -
       |cat <<EOF | $kc apply -f -
       |apiVersion: cert-manager.io/v1
       |kind: Certificate
       |metadata:
       |  name: test
       |  namespace: cm-test
       |spec:
       |  secretName: test-tls
       |  dnsNames:
       |  - test.k8s.ljalbinson.com
       |  issuerRef:
       |    name: orphera-ca
       |    kind: ClusterIssuer
       |EOF
       |$kc -n cm-test wait --for=condition=Ready certificate/test --timeout=180s
       |$kc -n cm-test get secret test-tls -o jsonpath='{.data.tls\\.crt}' | base64 -d > /tmp/cm-test.crt
       |$kc delete namespace cm-test --wait=false >/dev/null
       |cd $stateDir
       |openssl verify -CAfile ca.crt -untrusted subca.crt /tmp/cm-test.crt
       |openssl x509 -in /tmp/cm-test.crt -noout -subject -issuer -ext subjectAltName
       |rm -f /tmp/cm-test.crt
       |""".stripMargin

  val playbook: ClusterPlaybook =
    clusterPlaybook("k8s-cert-manager")(
      stage("sub-ca-request", node)
        .task("make the sub-CA key and request")(
          Task.Apply(requestPlan)
        )
        .build,
      stage("send-request", caNode)
        .task("copy the request to the CA host")(
          Task.DistributeFile(
            node,
            s"$stateDir/subca.csr",
            s"$caDir/k8s-subca.csr",
            "root",
            "root",
            420
          )
        )
        .build,
      stage("sign-sub-ca", caNode)
        .task("sign the request with the test CA")(
          Task.Apply(signPlan)
        )
        .build,
      stage("fetch-certificates", node)
        .task("copy the signed sub-CA certificate back")(
          Task.DistributeFile(
            caNode,
            s"$caDir/k8s-subca.crt",
            s"$stateDir/subca.crt",
            "root",
            "root",
            420
          )
        )
        .task("copy the root CA certificate")(
          Task.DistributeFile(
            caNode,
            s"$caDir/ca.crt",
            s"$stateDir/ca.crt",
            "root",
            "root",
            420
          )
        )
        .build,
      stage("install-cert-manager", node)
        .task("helm install cert-manager")(
          Task.Apply(installPlan)
        )
        .build,
      stage("create-issuer", node)
        .task("check the sub-CA certificate and key")(
          Task
            .RunCommand(List("sh", "-c", subCaCheckScript), timeoutSeconds = 60)
        )
        .task("create the sub-CA secret and the ClusterIssuer")(
          Task.Apply(issuerPlan)
        )
        .task("wait for the ClusterIssuer to be ready")(
          Task.RunCommand(
            List("sh", "-c", issuerReadyScript),
            timeoutSeconds = 180
          )
        )
        .build,
      stage("test-certificate", node)
        .task("issue and verify a certificate")(
          Task.RunCommand(List("sh", "-c", testScript), timeoutSeconds = 300)
        )
        .task("cert-manager ready")(
          Task.Debug(
            "cert-manager is installed; ClusterIssuer orphera-ca signs with a sub-CA of the Orphera Test CA " +
              "and a test certificate verified against the root CA."
          )
        )
        .build
    )
