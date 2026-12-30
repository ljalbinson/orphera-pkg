#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# How far is the Tempest run on prod0? Run it from scala0, in orphera-pkg. It only reads.
#
# Usage:  utils/tempest-progress.sh [--verb VERB] [--log NAME] [--expected N]
#
#   --verb VERB   which run: full (the default), designate, octavia, trove or magnum: the unit orphera-tempest-VERB and the logs
#                 VERB.log, VERB2.log, ...
#   --log NAME    the log to read (default: the newest of the verb's logs)
#   --expected N  how many tests the run has, for the percentage (default: full 764, the last full run; designate 283,
#                 the last run; octavia 590, the last run; trove 13, the tests the verb lists; magnum 33, the last run; swift 200, a guess until a run has been counted)
#
# While the run is going it prints: the unit's state, the log and how long it has run, the tests done so far
# (passed, skipped, failed) with a rough percentage and time left, the failed tests so far, and the last line of the log.
# The time left is a guess: skipped tests take no time and most of the run is the tests that do. When the run has
# finished it prints the Totals and the failing tests (`orphera-tempest failing`) instead.
# Exit code: 0 going or finished with no failed test, 1 finished with failed tests, 2 prod0 could not be asked,
# 3 no run found.
# Settings (environment): TEMPEST_NODE (prod0), TEMPEST_VENV (/opt/orphera-tempest), TEMPEST_STATE
# (/var/lib/orphera-tempest), TEMPEST_SBIN (/usr/local/sbin).
# Tests: utils/test-tempest-utils.sh
set -uo pipefail

die() { echo "tempest-progress: $*" >&2; exit 2; }
LOG="" EXPECTED="" VERB=full
while [ $# -gt 0 ]; do
  case "$1" in
    --log) [ $# -ge 2 ] || die "--log needs a name"; LOG=$2; shift ;;
    --verb) [ $# -ge 2 ] || die "--verb needs a name"; VERB=$2; shift ;;
    --expected) [ $# -ge 2 ] || die "--expected needs a number"; EXPECTED=$2; shift ;;
    -h|--help) sed -n '2,/^set -uo/p' "$0" | sed '$d'; exit 0 ;;
    *) die "unknown argument $1 (see --help)" ;;
  esac
  shift
done
case "$LOG" in "") : ;; *[!A-Za-z0-9._-]*|.*|*/*) die "'$LOG' is not a plain file name" ;; esac
case "$VERB" in full|designate|octavia|trove|magnum|swift) : ;; *) die "--verb is full, designate, octavia, trove, magnum or swift, not '$VERB'" ;; esac
if [ -z "$EXPECTED" ]; then
  case "$VERB" in designate) EXPECTED=283 ;; octavia) EXPECTED=590 ;; trove) EXPECTED=13 ;; magnum) EXPECTED=33 ;; swift) EXPECTED=200 ;; *) EXPECTED=764 ;; esac
fi
case "$EXPECTED" in *[!0-9]*) die "--expected needs a number" ;; esac

NODE=${TEMPEST_NODE:-prod0}
VENV=${TEMPEST_VENV:-/opt/orphera-tempest}
STATE=${TEMPEST_STATE:-/var/lib/orphera-tempest}
SBIN=${TEMPEST_SBIN:-/usr/local/sbin}

PY=$(cat <<'PYEOF'
import os, re, subprocess, sys, time

STATE, SBIN = os.environ['TEMPEST_STATE'], os.environ['TEMPEST_SBIN']
want, expected = os.environ.get('TEMPEST_LOG', ''), int(os.environ['TEMPEST_EXPECTED'])
verb = os.environ['TEMPEST_VERB']


def newest():
    best, name = 0, None
    for f in os.listdir(STATE):
        m = re.match(r'^%s(\d*)\.log$' % verb, f)
        if m and int(m.group(1) or 1) >= best:
            best, name = int(m.group(1) or 1), f
    return name


def hms(sec):
    sec = int(sec)
    return '%d:%02d:%02d' % (sec // 3600, sec % 3600 // 60, sec % 60)


name = want or newest()
if not name or not os.path.exists(STATE + '/' + name):
    print('PROGRESS-NONE no log %s in %s' % (name or '(%s*.log)' % verb, STATE))
    sys.exit(0)
unit = subprocess.run(['systemctl', 'is-active', 'orphera-tempest-' + verb], capture_output=True, text=True).stdout.strip()
running = unit in ('active', 'activating')
started = None
try:
    started = int(open(STATE + '/' + name + '.started').read().strip())
except (OSError, ValueError):
    pass
ok = skipped = failed = 0
failed_names, last, totals = [], '', []
lines = open(STATE + '/' + name, errors='replace').read().split('\n')
for i, line in enumerate(lines):
    m = re.search(r'^\{\d+\} (\S+(?: \(\S+\))?)(?: \[[\d.]+s\])? \.\.\. (ok|FAILED|SKIPPED)', line)
    if m:
        if m.group(2) == 'ok':
            ok += 1
        elif m.group(2) == 'SKIPPED':
            skipped += 1
        else:
            failed += 1
            failed_names.append(m.group(1))
    if line.strip():
        last = line.strip()
    if line == 'Totals':
        totals = [l for l in lines[i:i + 9]]
done = ok + skipped + failed
now = int(time.time())
print('unit: %s' % ('running' if running else 'not running (%s)' % unit))
print('log: %s/%s%s' % (STATE, name, '' if started is None else ' (started %s, %s %s)' % (
    time.strftime('%H:%M', time.localtime(started)), 'running for' if running else 'ran for',
    hms((now if running else os.path.getmtime(STATE + '/' + name)) - started))))
if totals:
    print('finished; the Totals:')
    for l in totals:
        print('  ' + l)
    f = subprocess.run([SBIN + '/orphera-tempest', 'failing'], capture_output=True, text=True)
    print('failing tests:' if f.stdout.strip() else 'failing tests: none')
    for l in f.stdout.strip().split('\n'):
        if l.strip() and not l.startswith('exit='):
            print('  ' + l)
    m = re.search(r'- Failed: (\d+)', '\n'.join(totals))
    print('PROGRESS-DONE %d' % (int(m.group(1)) if m else failed))
else:
    pct = min(100, 100 * done // expected) if expected else 0
    print('tests: %d of about %d (%d%%): %d passed, %d skipped, %d failed' % (done, expected, pct, ok, skipped, failed))
    if running and started and done > 0 and now > started and done < expected:
        left = (expected - done) * (now - started) / done
        print('estimate: about %s left (a guess)' % hms(left))
    if failed_names:
        print('failed so far: ' + ', '.join(failed_names))
    print('last line: ' + last[:150])
    if not running:
        print('the run is not going and has no Totals: it was stopped, or it has not started')
    print('PROGRESS-GOING' if running else 'PROGRESS-STOPPED')
PYEOF
)
B64=$(printf '%s' "$PY" | base64 -w0)
REMOTE="export TEMPEST_STATE='$STATE' TEMPEST_SBIN='$SBIN' TEMPEST_LOG='$LOG' TEMPEST_EXPECTED='$EXPECTED' TEMPEST_VERB='$VERB'; set -a; . '${TEMPEST_ENV:-/etc/orphera-tempest/env}'; set +a; echo $B64 | base64 -d | '$VENV/venv/bin/python' -"

out=$(orphera run --nodes "$NODE" --timeout 120 -- sh -c "$REMOTE" 2>&1 </dev/null)
out=$(printf '%s\n' "$out" | sed -E 's/^\[[^]]*\] //' | grep -v -e '^Running: ' -e '^exit=[0-9]* success=')
printf '%s\n' "$out" | sed -E -e 's/^PROGRESS-NONE //' -e '/^PROGRESS-(GOING|STOPPED|DONE)/d'
if printf '%s\n' "$out" | grep -q '^PROGRESS-NONE'; then exit 3; fi
if r=$(printf '%s\n' "$out" | sed -n 's/^PROGRESS-DONE //p' | head -1) && [ -n "$r" ]; then [ "$r" -eq 0 ] && exit 0 || exit 1; fi
if printf '%s\n' "$out" | grep -q '^PROGRESS-GOING'; then exit 0; fi
if printf '%s\n' "$out" | grep -q '^PROGRESS-STOPPED'; then exit 1; fi
echo "tempest-progress: no answer from $NODE" >&2
exit 2
