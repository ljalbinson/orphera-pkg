#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Start a full Tempest run on prod0, detached, with a log of its own. Run it from scala0, in orphera-pkg. It runs
# utils/tempest-check.sh first and starts nothing unless the cloud is ready.
#
# Usage:  utils/tempest-start.sh [--yes] [--log NAME] [--skip-check]
#
#   --yes         do not ask before starting (a full run makes load for about an hour: servers, volumes and
#                 networks are created and deleted)
#   --log NAME    the log file in /var/lib/orphera-tempest (default: the next free one: full.log, full2.log,
#                 full3.log, ...). The log is opened in append mode, so an existing name is refused: the Totals of
#                 an earlier run would stay in it
#   --skip-check  do not run utils/tempest-check.sh first
#
# The run is the systemd unit orphera-tempest-full, so it survives a closed terminal; it is refused while the unit is
# running. It starts `orphera-tempest full` (concurrency 1, the API tests of compute, image, network and volume) and
# leaves a file <log>.started with the start time for utils/tempest-progress.sh. Then:
#   utils/tempest-progress.sh        how far it is; when it has finished, the Totals and the failing tests
# Tests: utils/test-tempest-utils.sh
set -uo pipefail

die() { echo "tempest-start: $*" >&2; exit 1; }
YES="" LOG="" SKIP=""
while [ $# -gt 0 ]; do
  case "$1" in
    --yes) YES=1 ;;
    --skip-check) SKIP=1 ;;
    --log) [ $# -ge 2 ] || die "--log needs a name"; LOG=$2; shift ;;
    -h|--help) sed -n '2,/^set -uo/p' "$0" | sed '$d'; exit 0 ;;
    *) die "unknown argument $1 (see --help)" ;;
  esac
  shift
done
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
  read -r -p "tempest-start: start the full run on $NODE now (about an hour of load)? type yes to go on: " a
  [ "$a" = yes ] || die "not started"
fi

# on prod0: pick the log, refuse a running unit and an existing log, leave the start time, start the unit
REMOTE="STATE='$STATE'; SBIN='$SBIN'; WANT='$LOG'
if systemctl is-active --quiet orphera-tempest-full; then echo 'START-REFUSED orphera-tempest-full is already running'; exit 1; fi
cd \"\$STATE\" || { echo \"START-REFUSED no \$STATE\"; exit 1; }
if [ -n \"\$WANT\" ]; then NAME=\$WANT; else
  n=1
  for f in full*.log; do
    [ -e \"\$f\" ] || continue
    k=\${f#full}; k=\${k%.log}; [ -n \"\$k\" ] || k=1
    case \$k in *[!0-9]*) continue ;; esac
    [ \"\$k\" -ge \"\$n\" ] && n=\$((k + 1))
  done
  if [ \$n -eq 1 ]; then NAME=full.log; else NAME=full\$n.log; fi
fi
if [ -e \"\$NAME\" ]; then echo \"START-REFUSED \$STATE/\$NAME exists: a run needs a log of its own\"; exit 1; fi
date +%s > \"\$NAME.started\"
systemd-run --unit=orphera-tempest-full --collect --property=StandardOutput=append:\$STATE/\$NAME --property=StandardError=append:\$STATE/\$NAME \"\$SBIN/orphera-tempest\" full >/dev/null 2>&1 || { rm -f \"\$NAME.started\"; echo 'START-REFUSED systemd-run failed'; exit 1; }
echo \"START-OK \$NAME\""
out=$(orphera run --nodes "$NODE" --timeout 60 -- sh -c "$REMOTE" 2>&1 </dev/null)
out=$(printf '%s\n' "$out" | sed -E 's/^\[[^]]*\] //')
if r=$(printf '%s\n' "$out" | sed -n 's/^START-REFUSED //p' | head -1) && [ -n "$r" ]; then die "not started: $r"; fi
name=$(printf '%s\n' "$out" | sed -n 's/^START-OK //p' | head -1)
[ -n "$name" ] || die "not started: no answer from $NODE: $(printf '%s\n' "$out" | tail -3 | tr '\n' ' ')"
echo "tempest-start: started on $NODE, log $STATE/$name"
echo "tempest-start: look at it with utils/tempest-progress.sh (about an hour)"
