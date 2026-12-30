#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Is the prod cloud ready for a full Tempest run? Run it from scala0, in orphera-pkg. It reads the cloud on prod0
# (through `orphera run`, as the Tempest user's admin file does) and changes nothing.
#
# Usage:  utils/tempest-check.sh
#
# It checks, and prints one line each:
#   - no Tempest unit is running (full, rerun, designate, octavia, trove, magnum) (a second run at the same time shares the accounts and breaks both)
#   - every Nova, Cinder and Neutron service is up, with at least the number each of them has on this cloud
#     (TEMPEST_NEED, "binary:count ..."; the default is the prod cloud: 3 schedulers, 3 conductors, 2 computes,
#     3 cinder-volume, 3 cinder-backup, 3 L3 and 3 DHCP agents)
#   - accounts.yaml lists the two accounts (a class that asks for a reader needs the second)
#   - orphera-tempest-fixtures check is clean (flavors, images, quotas, network and router of both projects)
#   - the projects tempest and tempest-alt have no servers, volumes or snapshots left behind
#   - no backup is in a state that blocks (error, creating, restoring, deleting; backups that are available are only
#     counted), and no image `tempest-test-*` is left behind
# The last line is READY or NOT READY: n problem(s). The exit code is 0 when ready, 1 when not, 2 when prod0 could
# not be asked. For what to do with leftovers, see docs/PROD-TEMPEST.md, *Resources left behind*.
#
# Settings (environment): TEMPEST_NODE (prod0), TEMPEST_VENV (/opt/orphera-tempest), TEMPEST_STATE
# (/var/lib/orphera-tempest), TEMPEST_ENV (/etc/orphera-tempest/env), TEMPEST_SBIN (/usr/local/sbin),
# TEMPEST_PROJECTS ("tempest tempest-alt"), TEMPEST_NEED, TEMPEST_ACCOUNTS (2).
# Tests: utils/test-tempest-utils.sh
set -uo pipefail

case "${1:-}" in
  -h|--help) sed -n '2,/^set -uo/p' "$0" | sed '$d'; exit 0 ;;
  "") : ;;
  *) echo "tempest-check: unknown argument $1 (see --help)" >&2; exit 2 ;;
esac

NODE=${TEMPEST_NODE:-prod0}
VENV=${TEMPEST_VENV:-/opt/orphera-tempest}
STATE=${TEMPEST_STATE:-/var/lib/orphera-tempest}
ENVF=${TEMPEST_ENV:-/etc/orphera-tempest/env}
SBIN=${TEMPEST_SBIN:-/usr/local/sbin}
PROJECTS=${TEMPEST_PROJECTS:-tempest tempest-alt}
NEED=${TEMPEST_NEED:-nova-scheduler:3 nova-conductor:3 nova-compute:2 cinder-scheduler:3 cinder-volume:3 cinder-backup:3 neutron-l3-agent:3 neutron-dhcp-agent:3}
ACCOUNTS=${TEMPEST_ACCOUNTS:-2}

PY=$(cat <<'PYEOF'
import json, os, subprocess, sys

VENV, STATE, SBIN = os.environ['TEMPEST_VENV'], os.environ['TEMPEST_STATE'], os.environ['TEMPEST_SBIN']
PROJECTS = os.environ['TEMPEST_PROJECTS'].split()
NEED = dict((n, int(c)) for n, c in (x.split(':') for x in os.environ['TEMPEST_NEED'].split()))
bad = []


def say(ok, what, detail=''):
    print(('ok    ' if ok else 'FAIL  ') + what + ((': ' + detail) if detail else ''))
    if not ok:
        bad.append(what)


def osc(*a):
    p = subprocess.run([VENV + '/venv/bin/openstack'] + list(a) + ['-f', 'json'], capture_output=True, text=True)
    if p.returncode:
        raise RuntimeError('openstack %s: %s' % (' '.join(a), p.stderr.strip()[:200]))
    return json.loads(p.stdout or '[]')


def guarded(what, fn):
    try:
        fn()
    except Exception as e:  # a check that cannot run is a failed check
        say(False, what, str(e))


def units():
    live = []
    for u in ('orphera-tempest-full', 'orphera-tempest-rerun', 'orphera-tempest-designate', 'orphera-tempest-octavia', 'orphera-tempest-trove', 'orphera-tempest-magnum', 'orphera-tempest-swift'):
        s = subprocess.run(['systemctl', 'is-active', u], capture_output=True, text=True).stdout.strip()
        if s in ('active', 'activating', 'reloading'):
            live.append('%s is %s' % (u, s))
    say(not live, 'no Tempest run is going', ', '.join(live))


def services():
    rows = []
    for cmd, is_service in ((('compute', 'service', 'list'), True), (('volume', 'service', 'list'), True),
                            (('network', 'agent', 'list'), False)):
        for r in osc(*cmd):
            alive = r.get('State') == 'up' if is_service else r.get('Alive') in (True, 'True', ':-)')
            rows.append((r['Binary'], r['Host'], alive))
    down = ['%s on %s' % (b, h) for b, h, a in rows if not a]
    say(not down, 'no service or agent is down', ', '.join(down))
    short = []
    for binary, need in sorted(NEED.items()):
        have = sum(1 for b, h, a in rows if b == binary and a)
        if have < need:
            short.append('%s %d of %d' % (binary, have, need))
    say(not short, 'every service is there in the number needed', ', '.join(short))


def accounts():
    want = int(os.environ['TEMPEST_ACCOUNTS'])
    path = STATE + '/workspace/etc/accounts.yaml'
    n = sum(1 for line in open(path) if line.startswith('- username:'))
    say(n >= want, 'accounts.yaml lists %d accounts' % want, '' if n >= want else 'it lists %d' % n)


def fixtures():
    p = subprocess.run([SBIN + '/orphera-tempest-fixtures', 'check'], capture_output=True, text=True)
    say(p.returncode == 0, 'the fixtures are as wanted (orphera-tempest-fixtures check)',
        '' if p.returncode == 0 else 'apply manifests/prod_tempest_install.scala again; ' + (p.stdout + p.stderr).strip()[:200])


def leftovers():
    for p in PROJECTS:
        found = []
        for label, cmd in (('server', ('server', 'list')), ('volume', ('volume', 'list')),
                           ('snapshot', ('volume', 'snapshot', 'list'))):
            for r in osc(*(cmd + ('--project', p))):
                found.append('%s %s (%s)' % (label, r['ID'], r.get('Status')))
        say(not found, 'the project %s is empty' % p, '; '.join(found))


def backups():
    rows = osc('volume', 'backup', 'list', '--all-projects')
    stuck = ['%s (%s)' % (r['ID'], r.get('Status')) for r in rows if r.get('Status') != 'available']
    say(not stuck, 'no backup is in error or in progress', '; '.join(stuck))


def images():
    left = ['%s (%s)' % (r['Name'], r.get('Status')) for r in osc('image', 'list') if (r.get('Name') or '').startswith('tempest-test-')]
    say(not left, 'no tempest-test image is left behind', '; '.join(left) + ('; openstack image delete <name>' if left else ''))


guarded('the Tempest units', units)
guarded('the services', services)
guarded('accounts.yaml', accounts)
guarded('the fixtures', fixtures)
guarded('the projects', leftovers)
guarded('the backups', backups)
guarded('the images', images)
print('READY' if not bad else 'NOT READY: %d problem(s)' % len(bad))
PYEOF
)
B64=$(printf '%s' "$PY" | base64 -w0)
REMOTE="export TEMPEST_VENV='$VENV' TEMPEST_STATE='$STATE' TEMPEST_SBIN='$SBIN' TEMPEST_PROJECTS='$PROJECTS' TEMPEST_NEED='$NEED' TEMPEST_ACCOUNTS='$ACCOUNTS'; set -a; . '$ENVF'; set +a; echo $B64 | base64 -d | '$VENV/venv/bin/python' -"

out=$(orphera run --nodes "$NODE" --timeout 180 -- sh -c "$REMOTE" 2>&1 </dev/null)
out=$(printf '%s\n' "$out" | sed -E 's/^\[[^]]*\] //' | grep -v -e '^Running: ' -e '^exit=[0-9]* success=')
printf '%s\n' "$out"
if printf '%s\n' "$out" | grep -qx 'READY'; then exit 0; fi
if printf '%s\n' "$out" | grep -q '^NOT READY'; then exit 1; fi
echo "tempest-check: no answer from $NODE (the output above is all there was)" >&2
exit 2
