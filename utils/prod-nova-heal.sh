#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Makes sure the Nova API of every control node answers database calls, and restarts the one that does not.
#
# Why: the API runs in Apache with mod_wsgi, and a worker that fails while it starts (the database was cut at
# that moment: haproxy restarting, Galera starting, a connection limit) answers HTTP 500 to every call from then
# on, while the node's version document (GET /) still answers 200 and the other worker is fine. Nothing recovers
# it but a restart of orphera-nova-api.service. `orphera-nova-api heal` on the node (written by
# manifests/prod_nova_cluster.scala) makes twelve database calls to the node's own API, and when one fails
# restarts the service and calls again.
#
# This script runs that on each control node, one at a time (the VIP keeps answering through the others), and
# tries again for about a minute when the node cannot get a token yet (Keystone behind the VIP is still coming
# back). A node where the helper is not installed yet (Nova is not built) is skipped. Nothing is changed on a
# healthy node. utils/prod-build.sh runs it after every apply of the haproxy manifest (which restarts haproxy on
# all three nodes at once and cuts every database connection for a few seconds), and utils/prod-startup.sh after
# the cloud is up.
#
#   utils/prod-nova-heal.sh
# Exit code 0 when every API answers, 1 when one still does not after the restart.
set -uo pipefail
cd "$(dirname "$0")/.."
# shellcheck source=utils/prod-site.sh
. utils/prod-site.sh

TRIES=${NOVA_HEAL_TRIES:-6} PAUSE=${NOVA_HEAL_PAUSE:-10}

HEAL_SCRIPT='H=@HELPER@
[ -x "$H" ] || { echo "$(hostname -s): $H is not there yet: skipped"; exit 0; }
for i in $(seq 1 @TRIES@); do
  "$H" heal && { echo "NOVA-API $(hostname -s) ok"; exit 0; }
  echo "$(hostname -s): not healthy (try $i of @TRIES@)" >&2
  sleep @PAUSE@
done
echo "NOVA-API $(hostname -s) FAILED" >&2
exit 1'

heal_script() {
  local s=${HEAL_SCRIPT//@HELPER@//usr/local/sbin/orphera-nova-api}
  s=${s//@TRIES@/$TRIES}; s=${s//@PAUSE@/$PAUSE}
  printf '%s' "$s"
}

[ "${1:-}" = "--script" ] && { heal_script; echo; exit 0; }

script=$(heal_script)
for n in "${PROD_CONTROL_ARR[@]}"; do
  out=$(orphera run sh -c "$script" --nodes "$n" --timeout $((TRIES * (PAUSE + 150) + 60)) 2>&1); rc=$?
  printf '%s\n' "$out"
  [ $rc -eq 0 ] || { echo "prod-nova-heal: the Nova API on $n is not healthy (exit $rc); look at: orphera run journalctl -u orphera-nova-api -n 50 --nodes $n" >&2; exit 1; }
done
echo "prod-nova-heal: the Nova API answers on ${PROD_CONTROL_ARR[*]}"
