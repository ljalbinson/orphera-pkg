#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Start a Tempest run on prod0 (the full run, or one plugin's), detached, with a log of its own. Run it from scala0, in orphera-pkg. It runs
# utils/tempest-check.sh first and starts nothing unless the cloud is ready.
#
# Usage:  utils/tempest-start.sh [--verb VERB] [--yes] [--log NAME] [--skip-check]
#
#   --verb VERB   what to run: full (the default: concurrency 1, the API tests of compute, image, network and
#                 volume, about an hour), designate (the Designate plugin's API tests, about 30 minutes), octavia
#                 (the Octavia plugin's API tests: every load balancer is an amphora that has to boot, several hours) or
#                 trove (the Trove plugin's MySQL scenario tests: every test class makes a database instance, a guest
#                 that has to boot and pull the database image, about 20 minutes) or magnum (the Magnum plugin's API tests;
#                 one of them builds a real Kubernetes cluster, 15 to 40 minutes, and every test that makes a cluster
#                 template or cluster uses the project tempest) or swift (Tempest's own object storage API tests against the
#                 Ceph gateway's Swift API)
#   --yes         do not ask before starting (a run makes load: servers, volumes, networks and load balancers are
#                 created and deleted)
#   --log NAME    the log file in /var/lib/orphera-tempest (default: the next free one: full.log, full2.log, ... or
#                 octavia.log, trove.log, ...). The log is opened in append mode, so an existing name is refused:
#                 the Totals of an earlier run would stay in it
#   --skip-check  do not run utils/tempest-check.sh first
#
# The run is the systemd unit orphera-tempest-VERB, so it survives a closed terminal; it is refused while any of the
# units (a second run at the same time shares the accounts and breaks both) is running. It starts
# `orphera-tempest VERB` and leaves a file <log>.started with the start time for utils/tempest-progress.sh. Then:
#   utils/tempest-progress.sh --verb VERB   how far it is; when it has finished, the Totals and the failing tests
# Tests: utils/test-tempest-utils.sh
set -uo pipefail

die() { echo "tempest-start: $*" >&2; exit 1; }
YES="" LOG="" SKIP="" VERB=full
while [ $# -gt 0 ]; do
  case "$1" in
    --yes) YES=1 ;;
    --skip-check) SKIP=1 ;;
    --verb) [ $# -ge 2 ] || die "--verb needs a name"; VERB=$2; shift ;;
    --log) [ $# -ge 2 ] || die "--log needs a name"; LOG=$2; shift ;;
    -h|--help) sed -n '2,/^set -uo/p' "$0" | sed '$d'; exit 0 ;;
    *) die "unknown argument $1 (see --help)" ;;
  esac
  shift
done
case "$VERB" in full|designate|octavia|trove|magnum|swift) : ;; *) die "--verb is full, designate, octavia, trove, magnum or swift, not '$VERB'" ;; esac
case "$VERB" in
  octavia) LOAD="several hours of load: every load balancer is an amphora that has to boot" ;;
  trove) LOAD="every test class makes a database instance, which has to boot: up to an hour of load" ;;
  swift) LOAD="Tempest's object storage API tests against the Ceph gateway: containers and objects are made and deleted in the project tempest, little load" ;;
  magnum) LOAD="one test builds a Kubernetes cluster (two servers and a load balancer): up to an hour of load" ;;
  designate) LOAD="about 30 minutes of load" ;;
  *) LOAD="about an hour of load" ;;
esac
case "$LOG" in
  "") : ;;
  *[!A-Za-z0-9._-]*|.*|*/*) die "'$LOG' is not a plain file name" ;;
  *.log) : ;;
  *) die "'$LOG' must end in .log" ;;
esac

NODE=${TEMPEST_NODE:-prod0}
STATE=${TEMPEST_STATE:-/var/lib/orphera-tempest}
SBIN=${TEMPEST_SBIN:-/usr/local/sbin}
here=$(cd "$(dirname "$0")" && pwd)

if [ -z "$SKIP" ]; then
  echo "tempest-start: checking that the cloud is ready"
  "${TEMPEST_CHECK:-$here/tempest-check.sh}" || die "not started: the cloud is not ready (see above)"
fi
if [ -z "$YES" ]; then
  [ -t 0 ] || die "not started: no terminal to ask on; use --yes"
  read -r -p "tempest-start: start the $VERB run on $NODE now ($LOAD)? type yes to go on: " a
  [ "$a" = yes ] || die "not started"
fi

# on prod0: pick the log, refuse a running unit and an existing log, leave the start time, start the unit
REMOTE="STATE='$STATE'; SBIN='$SBIN'; WANT='$LOG'; VERB='$VERB'
for u in full rerun designate octavia trove magnum swift; do
  if systemctl is-active --quiet orphera-tempest-\$u; then echo \"START-REFUSED orphera-tempest-\$u is already running\"; exit 1; fi
done
cd \"\$STATE\" || { echo \"START-REFUSED no \$STATE\"; exit 1; }
if [ -n \"\$WANT\" ]; then NAME=\$WANT; else
  n=1
  for f in \${VERB}*.log; do
    [ -e \"\$f\" ] || continue
    k=\${f#\$VERB}; k=\${k%.log}; [ -n \"\$k\" ] || k=1
    case \$k in *[!0-9]*) continue ;; esac
    [ \"\$k\" -ge \"\$n\" ] && n=\$((k + 1))
  done
  if [ \$n -eq 1 ]; then NAME=\$VERB.log; else NAME=\$VERB\$n.log; fi
fi
if [ -e \"\$NAME\" ]; then echo \"START-REFUSED \$STATE/\$NAME exists: a run needs a log of its own\"; exit 1; fi
date +%s > \"\$NAME.started\"
systemd-run --unit=orphera-tempest-\$VERB --collect --property=StandardOutput=append:\$STATE/\$NAME --property=StandardError=append:\$STATE/\$NAME \"\$SBIN/orphera-tempest\" \$VERB >/dev/null 2>&1 || { rm -f \"\$NAME.started\"; echo 'START-REFUSED systemd-run failed'; exit 1; }
echo \"START-OK \$NAME\""
out=$(orphera run --nodes "$NODE" --timeout 60 -- sh -c "$REMOTE" 2>&1 </dev/null)
out=$(printf '%s\n' "$out" | sed -E 's/^\[[^]]*\] //')
if r=$(printf '%s\n' "$out" | sed -n 's/^START-REFUSED //p' | head -1) && [ -n "$r" ]; then die "not started: $r"; fi
name=$(printf '%s\n' "$out" | sed -n 's/^START-OK //p' | head -1)
[ -n "$name" ] || die "not started: no answer from $NODE: $(printf '%s\n' "$out" | tail -3 | tr '\n' ' ')"
echo "tempest-start: started on $NODE, log $STATE/$name"
echo "tempest-start: look at it with utils/tempest-progress.sh$([ "$VERB" = full ] || echo " --verb $VERB") ($LOAD)"
