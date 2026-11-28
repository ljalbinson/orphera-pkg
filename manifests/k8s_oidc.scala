// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.ClusterPlaybookDsl.*

// Kubernetes cluster, step 9: who may do what. Needs k8s_cluster.scala and
// k8s_cert_manager.scala (its stage copied the root CA to tst30) and the
// Keycloak on tst26 (keycloak_single_node.scala).
//
// Keycloak (tst26): a NEW realm `k8s`, separate from the OpenStack realm
// `openstack`. A public client `kubernetes` (authorization code with PKCE for
// `kubectl oidc-login`; the password grant is on only so that this playbook
// can test), a `groups` claim holding the group names, the groups
// k8s-admins, k8s-developers and k8s-viewers, and four test users: k8sadmin,
// k8sdev, k8sview and k8snogroup (in no group). Passwords are the secrets
// keycloak/k8sadmin, keycloak/k8sdev, keycloak/k8sview, keycloak/k8snogroup.
// The helpers are /usr/local/sbin/orphera-keycloak-realm-k8s and orphera-keycloak-kubernetes on tst26.
//
// API servers (tst30, tst31, tst32), one at a time: the kube-apiserver static
// pod gets two flags. `--authentication-config` points at a file that makes
// the API server accept Keycloak ID tokens from the realm `k8s` for the client
// `kubernetes` (the username is `oidc:<preferred_username>`, each group is
// `oidc:<group>`); the test CA's certificate is in the file so the API server
// trusts tst26. `--encryption-provider-config` encrypts Secrets in etcd with
// secretbox (key from the secret `k8s/encryption-key`); existing Secrets are
// rewritten so they are encrypted too, and the playbook reads one straight
// from etcd to prove it. Before a manifest is changed it is copied to
// /etc/kubernetes/orphera/kube-apiserver.yaml.pre-oidc; if the API server does
// not become healthy again within 3 minutes the copy is put back and the
// playbook stops, so a mistake cannot take down more than one node.
//
// RBAC: group oidc:k8s-admins -> cluster-admin, oidc:k8s-developers -> edit,
// oidc:k8s-viewers -> view (ClusterRoleBindings). The last stage logs in each
// test user at Keycloak, calls the API with the ID token and checks what each
// may and may not do.
//
// The two flags are not yet in the kubeadm-config ConfigMap, so `kubeadm
// upgrade` would remove them; the upgrade step will carry them. The admin
// certificate kubeconfig on tst30 keeps working whatever Keycloak does.
//
// Human login (kubelogin, run on a workstation):
//   kubectl krew install oidc-login   (or the kubelogin release)
//   kubectl oidc-login setup --oidc-issuer-url=https://tst26.ljalbinson.com:8443/realms/k8s \
//     --oidc-client-id=kubernetes --certificate-authority=<root ca.crt>
//
// Versions and field names I could not check where this was written: the
// AuthenticationConfiguration is `apiserver.config.k8s.io/v1` (served from
// Kubernetes 1.34). If the first API server does not start, the rollback runs
// and the log says so.
//
// Not compiled where this was written; the first run on scala0 is the first
// compile.
object k8s_oidc extends OrpheraClusterPlaybook:

  private val kcNode = "tst26"
  private val kcFqdn = "tst26.ljalbinson.com"
  private val kcPort = 8443
  private val kcRealm = "k8s"
  private val issuer = s"https://$kcFqdn:$kcPort/realms/$kcRealm"
  private val clientId = "kubernetes"
  private val cpNodes = List("tst30", "tst31", "tst32")
  private val stateDir = "/etc/kubernetes/orphera"
  private val kc = "kubectl --kubeconfig /etc/kubernetes/admin.conf"
  private val apiUrl = "https://api.k8s.ljalbinson.com:8443"

  private val kcAdminPassword = Secrets.secret("keycloak/admin")
  private val adminPw = Secrets.secret("keycloak/k8sadmin")
  private val devPw = Secrets.secret("keycloak/k8sdev")
  private val viewPw = Secrets.secret("keycloak/k8sview")
  private val nogroupPw = Secrets.secret("keycloak/k8snogroup")

  // 32 bytes, base64: the secretbox key.
  private val encryptionKey =
    val digest = java.security.MessageDigest
      .getInstance("SHA-256")
      .digest(Secrets.get("k8s/encryption-key").getBytes("UTF-8"))
    val k = java.util.Base64.getEncoder.encodeToString(digest)
    Secrets.register(k)
    k

  // ---- Keycloak realm, client, groups and users (runs on tst26) ---------

  // keycloakRealm makes the realm, the groups and the users (and proves each password by logging in through the
  // client); keycloakPublicClient makes the client, after the realm. Each is a root-only helper on tst26 and a
  // command that is unchanged once everything is as described.
  private val realmPlan: ApplyPlan =
    import Resources.*
    val url = s"https://$kcFqdn:$kcPort"
    val ca = "/etc/keycloak/tls/ca.crt"
    def user(name: String, pw: Secret, group: Option[String], last: String) =
      KeycloakUser(
        name,
        pw,
        group,
        "Kubernetes",
        last,
        s"$name@ljalbinson.com"
      )
    val (realmHelper, realmMade) = keycloakRealm(
      s"the realm $kcRealm, its groups and test users",
      url,
      kcRealm,
      "Kubernetes (Orphera lab)",
      List("k8s-admins", "k8s-developers", "k8s-viewers"),
      List(
        user("k8sadmin", adminPw, Some("k8s-admins"), "Admin"),
        user("k8sdev", devPw, Some("k8s-developers"), "Developer"),
        user("k8sview", viewPw, Some("k8s-viewers"), "Viewer"),
        user("k8snogroup", nogroupPw, None, "Nogroup")
      ),
      kcAdminPassword,
      ca,
      loginClient = Some(clientId)
    )
    val (clientHelper, clientMade) = keycloakPublicClient(
      s"the client $clientId",
      url,
      kcRealm,
      clientId,
      "Kubernetes",
      kcAdminPassword,
      ca,
      List("http://localhost:8000/*", "http://localhost:18000/*"),
      pkce = true,
      directGrants = true
    )
    ApplyPlan.orFail(
      "keycloak-k8s",
      List(realmHelper, realmMade, clientHelper, clientMade.after(realmMade))
    )

  // The discovery document must name the issuer the API server is configured with.
  private val issuerScript =
    s"""set -e
       |ISS=$$(curl -fsS --cacert /etc/keycloak/tls/ca.crt $issuer/.well-known/openid-configuration | python3 -c 'import sys,json; print(json.load(sys.stdin).get("issuer",""))')
       |[ "$$ISS" = "$issuer" ] || { echo "the discovery document names '$$ISS', not $issuer" >&2; exit 1; }
       |echo "issuer $$ISS"
       |""".stripMargin

  // ---- files for the API servers (made on tst30) -------------------------

  private val configFilesScript =
    s"""set -e
       |cd $stateDir
       |[ -s ca.crt ] || { echo "$stateDir/ca.crt is missing; run k8s_cert_manager.scala first" >&2; exit 1; }
       |umask 077
       |{
       |cat <<EOF
       |apiVersion: apiserver.config.k8s.io/v1
       |kind: AuthenticationConfiguration
       |jwt:
       |- issuer:
       |    url: $issuer
       |    audiences:
       |    - $clientId
       |    certificateAuthority: |
       |EOF
       |sed 's/^/      /' ca.crt
       |cat <<EOF
       |  claimMappings:
       |    username:
       |      claim: preferred_username
       |      prefix: "oidc:"
       |    groups:
       |      claim: groups
       |      prefix: "oidc:"
       |EOF
       |} > authn.yaml
       |chmod 600 authn.yaml
       |echo "authn.yaml written"
       |""".stripMargin

  // encryption.yaml as an apply description: a secret file (the key is never
  // shown in a plan or diff), mode 0600, no restart (the API servers read it when
  // the flag is added, a later stage). authn.yaml stays a script: it embeds
  // ca.crt, a file on the node, which a template cannot include.
  private val encryptionPlan: ApplyPlan =
    import Resources.*
    ApplyPlan.orFail(
      "k8s-encryption-config",
      List(
        secretFile(
          s"$stateDir/encryption.yaml",
          Secret(s"""apiVersion: apiserver.config.k8s.io/v1
                    |kind: EncryptionConfiguration
                    |resources:
                    |- resources:
                    |  - secrets
                    |  providers:
                    |  - secretbox:
                    |      keys:
                    |      - name: key1
                    |        secret: $encryptionKey
                    |  - identity: {}
                    |""".stripMargin),
          mode = "0600"
        )
      )
    )

  // Adds the two flags, the volume and the mount to the kube-apiserver static
  // pod, waits for the new pod, and puts the old manifest back if it does not
  // become healthy.
  private val patchPython =
    """import sys, yaml
m = '/etc/kubernetes/manifests/kube-apiserver.yaml'
d = yaml.safe_load(open(m))
c = d['spec']['containers'][0]
dirp = '@@DIR@@'
c['command'] += ['--authentication-config=' + dirp + '/authn.yaml', '--encryption-provider-config=' + dirp + '/encryption.yaml']
c.setdefault('volumeMounts', []).append({'name': 'orphera-auth', 'mountPath': dirp, 'readOnly': True})
d['spec'].setdefault('volumes', []).append({'name': 'orphera-auth', 'hostPath': {'path': dirp, 'type': 'Directory'}})
yaml.safe_dump(d, open('/etc/kubernetes/manifests/.kube-apiserver.yaml.new', 'w'), default_flow_style=False)
"""

  private val patchScript =
    s"""set -e
       |M=/etc/kubernetes/manifests/kube-apiserver.yaml
       |if grep -q -- '--authentication-config' $$M; then echo "$$(hostname): kube-apiserver already has the flags"; exit 0; fi
       |[ -s $stateDir/authn.yaml ] && [ -s $stateDir/encryption.yaml ] || { echo "authn.yaml or encryption.yaml missing in $stateDir" >&2; exit 1; }
       |cp $$M $stateDir/kube-apiserver.yaml.pre-oidc
       |cat > /tmp/patch-apiserver.py <<'PYEOF'
       |${patchPython.replace("@@DIR@@", stateDir)}
       |PYEOF
       |python3 /tmp/patch-apiserver.py
       |rm -f /tmp/patch-apiserver.py
       |mv /etc/kubernetes/manifests/.kube-apiserver.yaml.new $$M
       |healthy() {
       |  pgrep -af kube-apiserver | grep -q -- '--authentication-config' || return 1
       |  [ "$$(curl -sk --max-time 3 https://{{cluster_ip}}:6443/livez)" = "ok" ]
       |}
       |wait_healthy() {
       |  for I in $$(seq 1 36); do healthy && return 0; sleep 5; done
       |  return 1
       |}
       |if wait_healthy; then echo "$$(hostname): kube-apiserver restarted with the Keycloak login and secret encryption"; exit 0; fi
       |echo "$$(hostname): kube-apiserver did not become healthy within 3 minutes; restoring the old manifest" >&2
       |cp $stateDir/kube-apiserver.yaml.pre-oidc $$M
       |for I in $$(seq 1 36); do
       |  [ "$$(curl -sk --max-time 3 https://{{cluster_ip}}:6443/livez)" = "ok" ] && pgrep -af kube-apiserver | grep -qv -- '--authentication-config' && break
       |  sleep 5
       |done
       |crictl ps -a --name kube-apiserver 2>/dev/null | head -5 >&2 || true
       |exit 1
       |""".stripMargin

  // After the last API server restarts, haproxy needs a few seconds to stop
  // sending requests to it, so wait for five successful answers in a row.
  private val waitApiScript =
    s"""for I in $$(seq 1 40); do
       |  OKS=0
       |  for J in 1 2 3 4 5; do $kc get --raw /readyz >/dev/null 2>&1 && OKS=$$((OKS+1)); done
       |  [ "$$OKS" -eq 5 ] && break
       |  sleep 3
       |done
       |[ "$$OKS" -eq 5 ] || { echo "the API server behind the VIP is not stable" >&2; exit 1; }
       |""".stripMargin

  private val rbacWaitScript =
    s"""set -e
       |$waitApiScript
       |echo "the API server behind the VIP is stable"
       |""".stripMargin

  // The three ClusterRoleBindings as `kubeObjects` (made again if one is deleted).
  private val rbacPlan: ApplyPlan =
    import Resources.*
    val (helper, made) = kubeObjects(
      "bind the Keycloak groups to cluster roles",
      "oidc-rbac",
      Secret("""apiVersion: rbac.authorization.k8s.io/v1
               |kind: ClusterRoleBinding
               |metadata:
               |  name: oidc-k8s-admins
               |roleRef: {apiGroup: rbac.authorization.k8s.io, kind: ClusterRole, name: cluster-admin}
               |subjects:
               |- {apiGroup: rbac.authorization.k8s.io, kind: Group, name: "oidc:k8s-admins"}
               |---
               |apiVersion: rbac.authorization.k8s.io/v1
               |kind: ClusterRoleBinding
               |metadata:
               |  name: oidc-k8s-developers
               |roleRef: {apiGroup: rbac.authorization.k8s.io, kind: ClusterRole, name: edit}
               |subjects:
               |- {apiGroup: rbac.authorization.k8s.io, kind: Group, name: "oidc:k8s-developers"}
               |---
               |apiVersion: rbac.authorization.k8s.io/v1
               |kind: ClusterRoleBinding
               |metadata:
               |  name: oidc-k8s-viewers
               |roleRef: {apiGroup: rbac.authorization.k8s.io, kind: ClusterRole, name: view}
               |subjects:
               |- {apiGroup: rbac.authorization.k8s.io, kind: Group, name: "oidc:k8s-viewers"}
               |""".stripMargin)
    )
    ApplyPlan.orFail("oidc-rbac", List(helper, made))

  // Rewrites every Secret so it is stored encrypted, then reads one from etcd.
  private val encryptScript =
    s"""set -e
       |$waitApiScript
       |$kc get secrets -A -o json | $kc replace -f - >/dev/null
       |RAW=$$($kc -n kube-system exec etcd-tst30 -- etcdctl --endpoints=https://127.0.0.1:2379 \\
       |  --cacert=/etc/kubernetes/pki/etcd/ca.crt --cert=/etc/kubernetes/pki/etcd/server.crt \\
       |  --key=/etc/kubernetes/pki/etcd/server.key get /registry/secrets/cert-manager/orphera-sub-ca | grep -a -c 'k8s:enc:secretbox:v1:key1' || true)
       |[ "$$RAW" -ge 1 ] || { echo "the Secret cert-manager/orphera-sub-ca is not encrypted in etcd" >&2; exit 1; }
       |echo "etcd holds cert-manager/orphera-sub-ca encrypted (k8s:enc:secretbox:v1:key1)"
       |""".stripMargin

  private val loginTestScript =
    s"""set -e
       |CA=$stateDir/ca.crt
       |tok() {
       |  curl -s --cacert $$CA $issuer/protocol/openid-connect/token -d grant_type=password -d client_id=$clientId \\
       |    -d scope=openid -d "username=$$1" --data-urlencode "password=$$2" \\
       |    | python3 -c 'import sys,json; print(json.load(sys.stdin)["id_token"])'
       |}
       |k() { T=$$1; shift; kubectl --server=$apiUrl --certificate-authority=/etc/kubernetes/pki/ca.crt --token="$$T" "$$@"; }
       |FAIL=0
       |expect() {  # description, wanted (yes|no), command...
       |  D=$$1; W=$$2; shift 2
       |  GOT=$$("$$@" 2>/dev/null || true)
       |  GOT=$$(echo "$$GOT" | tail -n 1)
       |  if [ "$$GOT" = "$$W" ]; then echo "ok    $$D: $$GOT"; else echo "FAIL  $$D: wanted $$W, got '$$GOT'" >&2; FAIL=1; fi
       |}
       |TA=$$(tok k8sadmin '${adminPw.reveal}'); TD=$$(tok k8sdev '${devPw.reveal}')
       |TV=$$(tok k8sview '${viewPw.reveal}'); TN=$$(tok k8snogroup '${nogroupPw.reveal}')
       |echo "k8sadmin is $$(k $$TA auth whoami -o jsonpath='{.status.userInfo.username}') in $$(k $$TA auth whoami -o jsonpath='{.status.userInfo.groups}')"
       |expect "k8sadmin can do anything"          yes k $$TA auth can-i '*' '*'
       |expect "k8sdev can create pods"            yes k $$TD auth can-i create pods -n default
       |expect "k8sdev cannot create cluster roles" no k $$TD auth can-i create clusterroles
       |expect "k8sview can list pods"             yes k $$TV auth can-i list pods -A
       |expect "k8sview cannot create pods"        no k $$TV auth can-i create pods -n default
       |expect "k8snogroup cannot list pods"       no k $$TN auth can-i list pods -n default
       |[ "$$FAIL" -eq 0 ] || exit 1
       |echo "all logins and permissions as expected"
       |""".stripMargin

  val playbook: ClusterPlaybook =
    clusterPlaybook("k8s-oidc")(
      stage("keycloak-realm", kcNode)
        .task("create the realm k8s, the client, groups and test users")(
          Task.Apply(realmPlan)
        )
        .task("check the issuer")(
          Task.RunCommand(List("sh", "-c", issuerScript), timeoutSeconds = 60)
        )
        .build,
      stage("python-yaml", cpNodes*)
        .task("install python3-yaml")(
          Task.Install(packages = List("python3-yaml"), updateCache = true)
        )
        .build,
      stage("write-config-files", "tst30")
        .task("write authn.yaml")(
          Task.RunCommand(
            List("sh", "-c", configFilesScript),
            timeoutSeconds = 60
          )
        )
        .task("write encryption.yaml")(
          Task.Apply(encryptionPlan)
        )
        .build,
      stage("distribute-config-files", "tst31", "tst32")
        .task("copy authn.yaml")(
          Task.DistributeFile(
            "tst30",
            s"$stateDir/authn.yaml",
            s"$stateDir/authn.yaml",
            "root",
            "root",
            384
          )
        )
        .task("copy encryption.yaml")(
          Task.DistributeFile(
            "tst30",
            s"$stateDir/encryption.yaml",
            s"$stateDir/encryption.yaml",
            "root",
            "root",
            384
          )
        )
        .build,
      stage("apiserver-tst30", "tst30")
        .task("add the flags to kube-apiserver")(
          Task.RunCommand(List("sh", "-c", patchScript), timeoutSeconds = 400)
        )
        .build,
      stage("apiserver-tst31", "tst31")
        .task("add the flags to kube-apiserver")(
          Task.RunCommand(List("sh", "-c", patchScript), timeoutSeconds = 400)
        )
        .build,
      stage("apiserver-tst32", "tst32")
        .task("add the flags to kube-apiserver")(
          Task.RunCommand(List("sh", "-c", patchScript), timeoutSeconds = 400)
        )
        .build,
      stage("rbac", "tst30")
        .task("wait for the API server behind the VIP to be stable")(
          Task
            .RunCommand(List("sh", "-c", rbacWaitScript), timeoutSeconds = 180)
        )
        .task("bind the Keycloak groups to cluster roles")(
          Task.Apply(rbacPlan)
        )
        .task("encrypt the existing Secrets and check etcd")(
          Task.RunCommand(List("sh", "-c", encryptScript), timeoutSeconds = 180)
        )
        .build,
      stage("login-test", "tst30")
        .task("log in as each test user and check permissions")(
          Task
            .RunCommand(List("sh", "-c", loginTestScript), timeoutSeconds = 180)
        )
        .task("login ready")(
          Task.Debug(
            s"Keycloak realm $kcRealm is the identity provider of the API servers ($issuer, client $clientId); " +
              "groups k8s-admins, k8s-developers, k8s-viewers map to cluster-admin, edit, view; Secrets are encrypted in etcd."
          )
        )
        .build
    )
