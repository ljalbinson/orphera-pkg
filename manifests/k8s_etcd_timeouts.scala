// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.ClusterPlaybookDsl.*

// Kubernetes cluster: give etcd timeouts that suit the lab's disks. Needs k8s_cluster.scala.
// Safe to repeat.
//
// The etcd members tst30, tst31 and tst32 keep their data on ZFS pools whose synchronous writes
// take 7 to 21 ms (measured with 300 dsync writes of 2 KiB; gs3, with two SATA disks in a mirror,
// is the slowest). etcd waits for the disk before it answers, so its default timers (a heartbeat
// every 100 ms, an election after 1000 ms) are missed now and then: the leader logs "leader failed
// to send out heartbeat on time; took too long, leader is overloaded likely from slow disk", and
// the API servers answer 500 and 504 for leases and /readyz, which is what raised
// KubeAPIErrorBudgetBurn on 27 December 2026.
//
// 1. The ConfigMap kube-system/kubeadm-config gets heartbeat-interval=500 and election-timeout=5000
//    (milliseconds) in the etcd extraArgs, so `kubeadm upgrade` keeps them. The original ConfigMap
//    is saved to /etc/kubernetes/orphera/kubeadm-config.before-etcd-timeouts.json.
// 2. The running manifest /etc/kubernetes/manifests/etcd.yaml gets the same two arguments on tst30,
//    tst31 and tst32, one node at a time. kubelet restarts the etcd pod; the playbook waits until
//    that node's etcd reports healthy and its API server is live. If that does not happen within
//    3 minutes the old manifest is put back and the playbook stops. The other two members keep
//    the quorum during each restart. The old manifest is kept in
//    /etc/kubernetes/orphera/manifests-before-etcd-timeouts/etcd.yaml.
// 3. The last task checks that all three etcd pods run with the new values and that the three
//    members are healthy.
//
// New clusters get the same values at `kubeadm init`, in k8s_cluster.scala.
//
// Not compiled where this was written; the first run on scala0 is the first compile. The Python
// that edits the ConfigMap and the manifest is tested by utils/test-etcd-timeouts.py.
object k8s_etcd_timeouts extends OrpheraClusterPlaybook:

  private val stateDir = "/etc/kubernetes/orphera"
  private val kc = "kubectl --kubeconfig /etc/kubernetes/admin.conf"

  private val configMapPython =
    """import sys, json, yaml
cm = json.load(sys.stdin)
cc = yaml.safe_load(cm['data']['ClusterConfiguration'])


def add_arg(section, name, value):
    args = section.setdefault('extraArgs', [])
    if isinstance(args, dict):
        args[name] = value
        return
    for a in args:
        if a.get('name') == name:
            a['value'] = value
            return
    args.append({'name': name, 'value': value})


etcd = cc.setdefault('etcd', {}).setdefault('local', {})
add_arg(etcd, 'heartbeat-interval', '500')
add_arg(etcd, 'election-timeout', '5000')
cm['data']['ClusterConfiguration'] = yaml.safe_dump(cc, default_flow_style=False)
print(json.dumps(cm))
"""

  // The ConfigMap is replaced only when the edit changes it (the edited and the saved copy differ).
  private val configMapScript =
    s"""set -e
       |$kc -n kube-system get configmap kubeadm-config -o json > /tmp/kubeadm-config.current.json
       |cat > /tmp/kubeadm-config-etcd-edit.py <<'PYEOF'
       |$configMapPython
       |PYEOF
       |python3 /tmp/kubeadm-config-etcd-edit.py < /tmp/kubeadm-config.current.json > /tmp/kubeadm-config.after.json
       |rm -f /tmp/kubeadm-config-etcd-edit.py
       |if python3 -c 'import json,sys; a=json.load(open(sys.argv[1])); b=json.load(open(sys.argv[2])); sys.exit(0 if a["data"]["ClusterConfiguration"] == b["data"]["ClusterConfiguration"] else 1)' /tmp/kubeadm-config.current.json /tmp/kubeadm-config.after.json; then
       |  echo "kubeadm-config already has the etcd timeouts"
       |else
       |  mkdir -p $stateDir
       |  [ -f $stateDir/kubeadm-config.before-etcd-timeouts.json ] || cp /tmp/kubeadm-config.current.json $stateDir/kubeadm-config.before-etcd-timeouts.json
       |  $kc replace -f /tmp/kubeadm-config.after.json >/dev/null
       |  echo "kubeadm-config now has the etcd timeouts"
       |fi
       |rm -f /tmp/kubeadm-config.current.json /tmp/kubeadm-config.after.json
       |$kc -n kube-system get configmap kubeadm-config -o jsonpath='{.data.ClusterConfiguration}' | grep -E 'heartbeat-interval|election-timeout' -A1
       |""".stripMargin

  // MANIFESTS names the directory (the default is the real one); utils/test-etcd-timeouts.py uses it.
  private val patchPython =
    """import os, yaml
M = os.environ.get('MANIFESTS', '/etc/kubernetes/manifests') + '/'
WANT = [('--heartbeat-interval', '500'), ('--election-timeout', '5000')]
with open(M + 'etcd.yaml') as f:
    d = yaml.safe_load(f)
cmd = d['spec']['containers'][0]['command']
changed = False
for flag, value in WANT:
    new = flag + '=' + value
    found = [i for i, c in enumerate(cmd) if c.startswith(flag + '=')]
    if found:
        if cmd[found[0]] != new:
            cmd[found[0]] = new
            changed = True
    else:
        cmd.append(new)
        changed = True
if changed:
    with open(M + '.etcd.yaml.new', 'w') as f:
        yaml.safe_dump(d, f, default_flow_style=False)
    print('etcd.yaml: --heartbeat-interval=500 --election-timeout=5000')
else:
    print('etcd.yaml: already has them')
"""

  private val patchScript =
    s"""set -e
       |M=/etc/kubernetes/manifests
       |mkdir -p $stateDir/manifests-before-etcd-timeouts
       |[ -f $stateDir/manifests-before-etcd-timeouts/etcd.yaml ] || cp $$M/etcd.yaml $stateDir/manifests-before-etcd-timeouts/etcd.yaml
       |cat > /tmp/patch-etcd-timeouts.py <<'PYEOF'
       |$patchPython
       |PYEOF
       |python3 /tmp/patch-etcd-timeouts.py
       |rm -f /tmp/patch-etcd-timeouts.py
       |[ -f $$M/.etcd.yaml.new ] || exit 0
       |mv $$M/.etcd.yaml.new $$M/etcd.yaml
       |sleep 10
       |healthy() {
       |  curl -s --max-time 3 http://{{cluster_ip}}:2381/health | grep -q '"health":"true"' &&
       |  [ "$$(curl -sk --max-time 3 https://{{cluster_ip}}:6443/livez)" = "ok" ]
       |}
       |for I in $$(seq 1 36); do healthy && { echo "$$(hostname): etcd runs with the new timeouts and is healthy"; exit 0; }; sleep 5; done
       |echo "$$(hostname): etcd not healthy within 3 minutes; restoring the old manifest" >&2
       |cp $stateDir/manifests-before-etcd-timeouts/etcd.yaml $$M/etcd.yaml
       |exit 1
       |""".stripMargin

  private val testScript =
    s"""FAIL=0
       |for N in tst30 tst31 tst32; do
       |  ARGS=$$($kc -n kube-system get pod etcd-$$N -o jsonpath='{.spec.containers[0].command}')
       |  if echo "$$ARGS" | grep -q 'heartbeat-interval=500' && echo "$$ARGS" | grep -q 'election-timeout=5000'; then
       |    echo "ok    etcd-$$N runs with heartbeat 500 ms and election timeout 5000 ms"
       |  else
       |    echo "FAIL  etcd-$$N does not have the new timeouts" >&2
       |    FAIL=1
       |  fi
       |done
       |H=$$($kc -n kube-system exec etcd-tst30 -- etcdctl --cacert=/etc/kubernetes/pki/etcd/ca.crt --cert=/etc/kubernetes/pki/etcd/server.crt --key=/etc/kubernetes/pki/etcd/server.key --endpoints=https://127.0.0.1:2379 endpoint health --cluster 2>&1 | grep -c 'is healthy' || true)
       |if [ "$$H" = "3" ]; then echo "ok    three etcd members are healthy"; else echo "FAIL  $$H of 3 etcd members are healthy" >&2; FAIL=1; fi
       |[ "$$FAIL" -eq 0 ] || exit 1
       |""".stripMargin

  private def patchStage(n: String) =
    stage(s"etcd-timeouts-$n", n)
      .task("run etcd with a 500 ms heartbeat and a 5000 ms election timeout")(
        Task.RunCommand(List("sh", "-c", patchScript), timeoutSeconds = 400)
      )
      .build

  val playbook: ClusterPlaybook =
    clusterPlaybook("k8s-etcd-timeouts")(
      stage("persist-in-kubeadm-config", "tst30")
        .task("add the etcd timeouts to the kubeadm-config ConfigMap")(
          Task
            .RunCommand(List("sh", "-c", configMapScript), timeoutSeconds = 120)
        )
        .build,
      patchStage("tst30"),
      patchStage("tst31"),
      patchStage("tst32"),
      stage("check-etcd-timeouts", "tst30")
        .task("all three etcd pods run with the new timeouts and are healthy")(
          Task.RunCommand(List("sh", "-c", testScript), timeoutSeconds = 180)
        )
        .task("etcd timeouts ready")(
          Task.Debug(
            "etcd on tst30, tst31 and tst32 runs with heartbeat-interval=500 and election-timeout=5000, " +
              "and kubeadm-config carries them for upgrades."
          )
        )
        .build
    )
