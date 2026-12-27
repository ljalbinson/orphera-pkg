#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Tests manifests/k8s_etcd_timeouts.scala without a cluster.

It takes the embedded Python and the shell scripts out of the Scala source (the Scala is not
compiled here; `make check-manifests` does that) and runs them against stand-ins:

- the ConfigMap edit: the etcd extraArgs get the two timeouts, in the list form and the older
  map form, and a second run changes nothing;
- the manifest edit: both arguments are added, a different value is replaced, nothing is
  duplicated, and a manifest that has them is left alone;
- the patch script as a whole, with a stand-in curl: the new manifest is put in place and the
  old one saved; when the node does not become healthy the old manifest is put back and the
  script fails with its message (captured here and checked);
- the test script's and the other scripts' shell syntax.

Run: python3 utils/test-etcd-timeouts.py
"""
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = open(os.path.join(ROOT, 'manifests', 'k8s_etcd_timeouts.scala')).read()

failures = []


def check(name, ok, detail=''):
    print(('ok    ' if ok else 'FAIL  ') + name + ('' if ok or not detail else ': ' + detail))
    if not ok:
        failures.append(name)


def plain_block(name):
    """The text of `private val NAME =` followed by a plain triple-quoted string."""
    m = re.search(r'private val ' + name + r' =\s*\n?\s*"""(.*?)"""', SRC, re.S)
    if not m:
        raise SystemExit('cannot find ' + name + ' in the Scala source')
    return m.group(1)


def interpolated_block(name):
    """The text of `private val NAME = s\"\"\"...\"\"\".stripMargin`, margin removed."""
    m = re.search(r'private val ' + name + r' =\s*\n?\s*s"""(.*?)""".stripMargin', SRC, re.S)
    if not m:
        raise SystemExit('cannot find ' + name + ' in the Scala source')
    return '\n'.join(re.sub(r'^\s*\|', '', line, count=1) for line in m.group(1).split('\n'))


CONFIGMAP_PY = plain_block('configMapPython')
PATCH_PY = plain_block('patchPython')
STATE = '/etc/kubernetes/orphera'


def render(script, extra=None):
    """What the orchestrator would send: Scala interpolation, then {{cluster_ip}} replaced."""
    values = {'stateDir': STATE, 'kc': 'kubectl --kubeconfig /etc/kubernetes/admin.conf',
              'configMapPython': CONFIGMAP_PY, 'patchPython': PATCH_PY}
    values.update(extra or {})
    out = script.replace('$$', '\x00')
    out = re.sub(r'\$\{(\w+)\}', lambda m: values[m.group(1)], out)
    out = re.sub(r'\$(\w+)', lambda m: values[m.group(1)] if m.group(1) in values else m.group(0), out)
    return out.replace('\x00', '$').replace('{{cluster_ip}}', '10.10.3.30')


def run(cmd, **kw):
    return subprocess.run(cmd, capture_output=True, text=True, **kw)


tmp = tempfile.mkdtemp(prefix='etcd-timeouts-')
try:
    # Both embedded Python texts compile
    for n, t in (('configMapPython', CONFIGMAP_PY), ('patchPython', PATCH_PY)):
        try:
            compile(t, n, 'exec')
            check(n + ' compiles', True)
        except SyntaxError as e:
            check(n + ' compiles', False, str(e))

    # --- the ConfigMap edit
    import yaml

    def configmap_json(cc):
        return json.dumps({'metadata': {'name': 'kubeadm-config'},
                           'data': {'ClusterConfiguration': yaml.safe_dump(cc, default_flow_style=False)}})

    def edit(text):
        r = run([sys.executable, '-c', CONFIGMAP_PY], input=text)
        return r

    def etcd_args(out):
        cc = yaml.safe_load(json.loads(out)['data']['ClusterConfiguration'])
        return cc['etcd']['local']['extraArgs']

    base = {'clusterName': 'k8s', 'etcd': {'local': {'dataDir': '/var/lib/etcd', 'extraArgs': [
        {'name': 'listen-metrics-urls', 'value': 'http://0.0.0.0:2381'}]}}}
    r = edit(configmap_json(base))
    args = etcd_args(r.stdout) if r.returncode == 0 else []
    check('ConfigMap edit (list form) adds both timeouts and keeps listen-metrics-urls',
          r.returncode == 0 and {'name': 'heartbeat-interval', 'value': '500'} in args
          and {'name': 'election-timeout', 'value': '5000'} in args
          and {'name': 'listen-metrics-urls', 'value': 'http://0.0.0.0:2381'} in args, r.stderr)
    again = edit(r.stdout)
    check('ConfigMap edit twice changes nothing',
          again.returncode == 0 and etcd_args(again.stdout) == args and len(args) == 3, again.stderr)

    old_form = {'etcd': {'local': {'dataDir': '/var/lib/etcd', 'extraArgs': {'listen-metrics-urls': 'http://0.0.0.0:2381'}}}}
    r = edit(configmap_json(old_form))
    check('ConfigMap edit (map form)',
          r.returncode == 0 and etcd_args(r.stdout) == {
              'listen-metrics-urls': 'http://0.0.0.0:2381', 'heartbeat-interval': '500', 'election-timeout': '5000'}, r.stderr)

    no_args = {'etcd': {'local': {'dataDir': '/var/lib/etcd'}}}
    r = edit(configmap_json(no_args))
    check('ConfigMap edit when there are no extraArgs yet',
          r.returncode == 0 and len(etcd_args(r.stdout)) == 2, r.stderr)

    wrong = {'etcd': {'local': {'extraArgs': [{'name': 'heartbeat-interval', 'value': '100'}]}}}
    r = edit(configmap_json(wrong))
    check('ConfigMap edit replaces another value without a second entry',
          r.returncode == 0 and etcd_args(r.stdout).count({'name': 'heartbeat-interval', 'value': '500'}) == 1
          and len(etcd_args(r.stdout)) == 2, r.stderr)

    # --- the manifest edit
    def etcd_manifest(extra=()):
        return {'apiVersion': 'v1', 'kind': 'Pod', 'metadata': {'name': 'etcd', 'namespace': 'kube-system'},
                'spec': {'containers': [{'name': 'etcd', 'command': [
                    'etcd', '--data-dir=/var/lib/etcd', '--listen-metrics-urls=http://0.0.0.0:2381',
                    '--snapshot-count=10000'] + list(extra)}]}}

    def write_manifest(d, dirname):
        os.makedirs(dirname, exist_ok=True)
        with open(os.path.join(dirname, 'etcd.yaml'), 'w') as f:
            yaml.safe_dump(etcd_manifest(d), f, default_flow_style=False)

    def patch(dirname):
        env = dict(os.environ, MANIFESTS=dirname)
        return run([sys.executable, '-c', PATCH_PY], env=env)

    def command_of(path):
        return yaml.safe_load(open(path))['spec']['containers'][0]['command']

    d1 = os.path.join(tmp, 'm1')
    write_manifest([], d1)
    r = patch(d1)
    new = os.path.join(d1, '.etcd.yaml.new')
    cmd = command_of(new) if os.path.exists(new) else []
    check('manifest edit adds both arguments and keeps the others',
          r.returncode == 0 and '--heartbeat-interval=500' in cmd and '--election-timeout=5000' in cmd
          and '--snapshot-count=10000' in cmd and '--data-dir=/var/lib/etcd' in cmd, r.stderr)
    check('manifest edit leaves etcd.yaml itself alone until the script moves the new one',
          '--heartbeat-interval=500' not in command_of(os.path.join(d1, 'etcd.yaml')))

    d2 = os.path.join(tmp, 'm2')
    write_manifest(['--heartbeat-interval=500', '--election-timeout=5000'], d2)
    r = patch(d2)
    check('manifest that has the arguments is left alone',
          r.returncode == 0 and 'already' in r.stdout and not os.path.exists(os.path.join(d2, '.etcd.yaml.new')), r.stderr)

    d3 = os.path.join(tmp, 'm3')
    write_manifest(['--heartbeat-interval=100', '--election-timeout=1000'], d3)
    r = patch(d3)
    new = os.path.join(d3, '.etcd.yaml.new')
    cmd = command_of(new) if os.path.exists(new) else []
    check('manifest edit replaces other values without duplicates',
          r.returncode == 0 and cmd.count('--heartbeat-interval=500') == 1 and cmd.count('--election-timeout=5000') == 1
          and not [c for c in cmd if c.startswith('--heartbeat-interval=') and c != '--heartbeat-interval=500'], r.stderr)

    # --- the patch script as a whole, with a stand-in curl
    script = render(interpolated_block('patchScript'))
    check('patch script has no Scala interpolation left over', '$stateDir' not in script and '{{' not in script)
    script = script.replace('seq 1 36', 'seq 1 2').replace('sleep 5', 'sleep 0').replace('sleep 10', 'sleep 0')

    def setup(name, healthy):
        root = os.path.join(tmp, name)
        man = os.path.join(root, 'manifests')
        state = os.path.join(root, 'state')
        bindir = os.path.join(root, 'bin')
        os.makedirs(bindir)
        write_manifest([], man)
        body = '#!/bin/sh\nfor a in "$@"; do case "$a" in\n'
        if healthy:
            body += '  *2381/health) echo \'{"health":"true"}\'; exit 0;;\n  *6443/livez) printf ok; exit 0;;\n'
        else:
            body += '  *2381/health) echo \'{"health":"false"}\'; exit 0;;\n  *6443/livez) printf notready; exit 0;;\n'
        body += 'esac; done; exit 0\n'
        with open(os.path.join(bindir, 'curl'), 'w') as f:
            f.write(body)
        os.chmod(os.path.join(bindir, 'curl'), 0o755)
        s = script.replace('/etc/kubernetes/manifests', man).replace(STATE, state)
        sh = os.path.join(root, 'patch.sh')
        with open(sh, 'w') as f:
            f.write(s)
        env = dict(os.environ, PATH=bindir + os.pathsep + os.environ['PATH'], MANIFESTS=man)
        return root, man, state, sh, env

    root, man, state, sh, env = setup('ok', True)
    r = run(['sh', sh], env=env)
    check('patch script: a healthy node ends with the new manifest in place',
          r.returncode == 0 and '--heartbeat-interval=500' in command_of(os.path.join(man, 'etcd.yaml'))
          and 'new timeouts and is healthy' in r.stdout, r.stdout + r.stderr)
    check('patch script: the old manifest is saved',
          os.path.exists(os.path.join(state, 'manifests-before-etcd-timeouts', 'etcd.yaml'))
          and '--heartbeat-interval=500' not in command_of(os.path.join(state, 'manifests-before-etcd-timeouts', 'etcd.yaml')))
    r2 = run(['sh', sh], env=env)
    check('patch script: a second run changes nothing and succeeds',
          r2.returncode == 0 and 'already has them' in r2.stdout, r2.stdout + r2.stderr)

    root, man, state, sh, env = setup('bad', False)
    r = run(['sh', sh], env=env)
    check('patch script: a node that does not become healthy fails with its message',
          r.returncode == 1 and 'not healthy within 3 minutes; restoring the old manifest' in r.stderr, r.stdout + r.stderr)
    check('patch script: and the old manifest is back',
          '--heartbeat-interval=500' not in command_of(os.path.join(man, 'etcd.yaml')))

    # --- the other scripts: shell syntax
    for n in ('configMapScript', 'testScript'):
        s = render(interpolated_block(n))
        p = os.path.join(tmp, n + '.sh')
        open(p, 'w').write(s)
        r = run(['sh', '-n', p])
        check(n + ' is valid shell', r.returncode == 0, r.stderr)

    # --- the new-cluster config carries the same values
    cluster = open(os.path.join(ROOT, 'manifests', 'k8s_cluster.scala')).read()
    check('k8s_cluster.scala gives new clusters the same timeouts',
          'name: heartbeat-interval' in cluster and 'value: "500"' in cluster
          and 'name: election-timeout' in cluster and 'value: "5000"' in cluster)
finally:
    shutil.rmtree(tmp, ignore_errors=True)

print()
if failures:
    print('%d check(s) failed: %s' % (len(failures), ', '.join(failures)))
    sys.exit(1)
print('all checks passed')
