#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Start the prod OpenStack cloud (prod0-prod4) again after utils/prod-shutdown.sh, in the reverse order, and
# check at the end that the cloud answers.
#
# Usage:  utils/prod-startup.sh [--yes] [--start-vms] [--bootstrap <node>]
#
#   (no option)         dry run: print the stages and do nothing
#   --yes               start the services, stage by stage, and stop at the first stage that fails
#   --start-vms         first start the lab Ceph VMs (PROD_CEPH_MONS), the five prod VMs on gs9 and the Cluster API
#                       VM prod5 (utils/vmctl.sh start) and wait for their agents
#   --bootstrap <node>  start the Galera cluster from that node. Without it the node whose grastate.dat says
#                       safe_to_bootstrap: 1 is used (after prod-shutdown.sh that is prod0); the script
#                       refuses to guess when no node or several nodes say so
#
# The order:
#   1. (--start-vms) the Ceph VMs, then the prod VMs, then wait until the Orphera agent answers on each
#   2. Ceph: the prod volumes and images are pools of the lab Ceph cluster (PROD_CEPH_MONS), and Glance cannot
#      start without it, nor can Cinder, nor Nova's boot-from-volume. Waits (up to 15 minutes) until every
#      monitor is in quorum and every placement group is active. This script does not start the Ceph VMs unless
#      --start-vms is given, and stops at once, naming them, when the Ceph admin node does not answer
#   3. Galera: a node that is up but in no cluster is stopped; the bootstrap node starts the cluster
#      (galera_new_cluster), the others join; waits for wsrep_cluster_size 3. A cluster that is already
#      running is left alone and only the missing nodes are started
#   4. haproxy and keepalived (the VIP 10.10.1.10)
#   5. etcd, memcached, RabbitMQ (all three nodes together: each waits for the others)
#   6. Keystone, Placement, Glance
#   7. Cinder: api, scheduler, volume, backup
#   8. Neutron: server, then the Open vSwitch, dhcp and l3 agents
#   9. Nova: conductor, scheduler, api, novncproxy
#  10. compute: the Open vSwitch agent, then nova-compute (prod3, prod4)
#  11. the Cluster API management cluster on prod5 (PROD_CAPI_NODE): k3s is started and waited for (node Ready, every
#      deployment Available), then its port 6443 is checked from a control node. Magnum asks it to build Kubernetes
#      clusters. A prod5 that does not answer is skipped, with a note
#  12. checks: the Nova API of each control node answers database calls (utils/prod-nova-heal.sh restarts a
#      worker that failed while the database was coming up), nova services, the Neutron agents (9, or 11 with the
#      compute nodes built) and the compute nodes' own report, each retried for up to 5 minutes
#
# Units that are already running are left as they are; a unit that failed while the node booted (its
# database was not up yet) is reset and started again. A unit that does not exist on a node is skipped.
# RabbitMQ: if a node was the last to stop and the others cannot start it, that is a RabbitMQ matter
# (rabbitmqctl force_boot); the stage then fails and says so.
set -uo pipefail

YES="" START_VMS="" BOOT=""
while [ $# -gt 0 ]; do
  case "$1" in
    --yes) YES=1; shift ;;
    --start-vms) START_VMS=1; shift ;;
    --bootstrap) BOOT="${2:?--bootstrap needs a node name}"; shift 2 ;;
    -h|--help) sed -n '2,43p' "$0"; exit 0 ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
done
# shellcheck source=utils/prod-site.sh
. "$(dirname "$0")/prod-site.sh"
[ -z "$BOOT" ] || case ",$PROD_CONTROL," in *",$BOOT,"*) ;; *) echo "--bootstrap must be one of: ${PROD_CONTROL//,/, }" >&2; exit 2 ;; esac

CONTROL=$PROD_CONTROL
COMPUTE=$PROD_COMPUTE
ALL=$PROD_CONTROL,$PROD_COMPUTE
NCONTROL=${#PROD_CONTROL_ARR[@]}
NCOMPUTE=${#PROD_COMPUTE_ARR[@]}
FIRST_COMPUTE=${PROD_COMPUTE_ARR[0]:-}
cd "$(dirname "$0")/.." || exit 1

log() { printf '[%s] prod-startup: %s\n' "$(date +%H:%M:%S)" "$1"; }
die() { log "$1"; exit 1; }
stage() { if [ -n "$YES" ]; then log "== $1"; else log "stage: $1"; fi; }

# run_on <nodes> <script> [timeout]: the script runs as root on each node; any failure stops everything.
run_on() {
  local out rc
  out=$(orphera run sh -c "$2" --nodes "$1" --timeout "${3:-300}" 2>&1); rc=$?
  printf '%s\n' "$out"
  [ $rc -eq 0 ] || die "failed on $1 (exit $rc); nothing after this stage was started"
}

# start_units <nodes> <label> <unit>...: start each unit in order where it exists.
start_units() {
  local nodes=$1 label=$2 script="" u; shift 2
  for u in "$@"; do
    script="$script
if systemctl cat $u >/dev/null 2>&1; then
  systemctl reset-failed $u 2>/dev/null
  echo \"\$(hostname -s): starting $u\"
  systemctl start $u || exit 1
else
  echo \"\$(hostname -s): $u not present, skipped\"
fi"
  done
  stage "$label ($nodes)"
  [ -n "$YES" ] || { printf '    %s\n' "$@"; return 0; }
  run_on "$nodes" "$script" 600
}

CEPH_NODES=${PROD_CEPH_MONS// /,}

# 1. the VMs: the lab Ceph first, then the prod VMs
stage "start the Ceph VMs ($CEPH_NODES) and the prod VMs, and wait for their agents ($ALL${PROD_CAPI:+,$PROD_CAPI})"
if [ -n "$YES" ] && [ -n "$START_VMS" ]; then
  utils/vmctl.sh start --nodes "$CEPH_NODES" || die "starting the Ceph VMs ($CEPH_NODES) failed"
  utils/vmctl.sh start --nodes "$ALL${PROD_CAPI:+,$PROD_CAPI}" || die "starting the VMs failed"
  for i in $(seq 1 60); do
    orphera run true --nodes "$CEPH_NODES,$ALL${PROD_CAPI:+,$PROD_CAPI}" --timeout 20 >/dev/null 2>&1 && break
    [ "$i" -lt 60 ] || die "the agents on $CEPH_NODES,$ALL${PROD_CAPI:+,$PROD_CAPI} did not answer after 10 minutes"
    sleep 10
  done
elif [ -n "$YES" ]; then
  orphera run true --nodes "$ALL" --timeout 30 >/dev/null 2>&1 || die "the agents on $ALL do not answer: start the VMs (--start-vms)"
fi

# 2. Ceph. One line comes back from the Ceph admin node: CEPH-STATE <host> ok, or the first thing that is not
# ready. Nothing is changed. `ceph mon stat` ends in "quorum 0,1,2 tst0,tst2,tst1"; `ceph pg stat` is
# "139 pgs: 139 active+clean; 31 GiB data, ..." (a state without "active" in it is a PG that serves nothing).
CEPH_SCRIPT='h=$(hostname -s)
mon=$(timeout 90 cephadm shell -- ceph mon stat 2>/dev/null) || { echo "CEPH-STATE $h no-answer-from-the-monitors"; exit 0; }
q=${mon##*quorum }
for m in @MONS@; do
  case ",$q" in *"$m"*) ;; *) echo "CEPH-STATE $h monitor-$m-not-in-quorum"; exit 0 ;; esac
done
pg=$(timeout 90 cephadm shell -- ceph pg stat 2>/dev/null) || { echo "CEPH-STATE $h no-pg-status"; exit 0; }
states=$(echo "$pg" | sed "s/^[0-9]* pgs: //; s/;.*//" | tr "," "\n")
if echo "$states" | grep -qv active; then echo "CEPH-STATE $h pgs-not-active: $(echo "$pg" | cut -c1-100)"; exit 0; fi
echo "CEPH-STATE $h ok"'
CEPH_SCRIPT=${CEPH_SCRIPT//@MONS@/$PROD_CEPH_MONS}

# prod-shutdown.sh --ceph sets flags (noout, norecover, norebalance, nobackfill, nodown, pause) and sets any
# CephFS file system down, and leaves a marker file naming them. They stay set across the power cycle: while
# `pause` is set no client can read or write. Cleared here, once the cluster answers, and only when the marker
# is there, so a noout that someone set by hand is not touched.
CEPH_MARKER=/var/lib/orphera/prod-ceph-shutdown
CEPH_UNSET='M=@MARKER@
[ -f "$M" ] || { echo "CEPH-FLAGS none"; exit 0; }
C="cephadm shell --"
for f in noout norecover norebalance nobackfill nodown pause; do $C ceph osd unset $f || { echo "CEPH-FLAGS failed-unsetting-$f"; exit 1; }; done
for f in $(sed -n "s/^fs=//p" "$M"); do $C ceph fs set $f down false || { echo "CEPH-FLAGS failed-on-file-system-$f"; exit 1; }; done
rm -f "$M"
echo "CEPH-FLAGS cleared"'
CEPH_UNSET=${CEPH_UNSET//@MARKER@/$CEPH_MARKER}

stage "Ceph ($PROD_CEPH_MONS: monitors in quorum, placement groups active)"
if [ -n "$YES" ]; then
  orphera run true --nodes "$PROD_CEPH_ADMIN_NODE" --timeout 30 >/dev/null 2>&1 \
    || die "the Ceph admin node $PROD_CEPH_ADMIN_NODE does not answer: the prod volumes and images are on that cluster, so start $PROD_CEPH_MONS (--start-vms does) and run this again"
  last="" ceph_end=$((SECONDS + 900))
  while :; do
    out=$(orphera run sh -c "$CEPH_SCRIPT" --nodes "$PROD_CEPH_ADMIN_NODE" --timeout 200 2>&1)
    cur=$(printf '%s\n' "$out" | grep -m1 -E 'CEPH-STATE [a-z0-9]+ [a-z]' | sed 's/.*CEPH-STATE [a-z0-9]* //')
    [ -n "$cur" ] || cur="no answer from $PROD_CEPH_ADMIN_NODE"
    [ "$cur" = "$last" ] || { log "Ceph: $cur"; last=$cur; }
    [ "$cur" = ok ] && break
    [ "$SECONDS" -lt "$ceph_end" ] || die "Ceph is not ready after 15 minutes (last: $cur): Glance and Cinder cannot work without it. Look at it with: orphera run sh -c 'cephadm shell -- ceph -s' --nodes $PROD_CEPH_ADMIN_NODE"
    sleep 10
  done
  out=$(orphera run sh -c "$CEPH_UNSET" --nodes "$PROD_CEPH_ADMIN_NODE" --timeout 600 2>&1) || { printf '%s\n' "$out"; die "could not clear the Ceph flags that prod-shutdown.sh --ceph set (the marker $CEPH_MARKER on $PROD_CEPH_ADMIN_NODE is still there); no client can use Ceph while pause is set"; }
  if grep -qE '^\[[a-z0-9]+\] CEPH-FLAGS cleared$' <<<"$out"; then log "Ceph: the flags set by prod-shutdown.sh --ceph are cleared"; fi
fi

# 3. Galera. The state script only looks; it never stops anything. One line per node:
#   GALERA-STATE <host> none | up size=N | stuck | down safe=0|1 seqno=N | unknown <why>
# `up` is a running mariadb that reports a cluster size; `stuck` is one that runs and reports size 0 (it
# started alone at boot); `unknown` is a running mariadb that could not be asked (nothing is changed then).
STATE_SCRIPT='h=$(hostname -s)
if ! systemctl cat mariadb.service >/dev/null 2>&1; then echo "GALERA-STATE $h none"; exit 0; fi
if [ "$(systemctl is-active mariadb)" = "active" ]; then
  out=$(mariadb -N -e "SHOW STATUS LIKE '"'"'wsrep_cluster_size'"'"'" 2>&1); rc=$?
  if [ $rc -ne 0 ]; then echo "GALERA-STATE $h unknown mariadb exit $rc: $(echo "$out" | head -1)"; exit 0; fi
  size=$(echo "$out" | awk "{print \$2}")
  if [ -n "$size" ] && [ "$size" != "0" ]; then echo "GALERA-STATE $h up size=$size"; else echo "GALERA-STATE $h stuck"; fi
  exit 0
fi
safe=$(awk -F": *" "/^safe_to_bootstrap/{print \$2}" /var/lib/mysql/grastate.dat 2>/dev/null)
seq=$(awk -F": *" "/^seqno/{print \$2}" /var/lib/mysql/grastate.dat 2>/dev/null)
echo "GALERA-STATE $h down safe=${safe:-?} seqno=${seq:-?}"'

# A mariadb that started alone and sits in no cluster ignores SIGTERM while it looks for its peers: ask,
# give it 10 s, then kill the main process. It serves nothing, so this is no worse than the crash that put
# it there. Only used on a `stuck` node.
STOP_STUCK='systemctl stop --no-block mariadb
for i in $(seq 1 10); do [ "$(systemctl is-active mariadb)" = "active" ] || break; sleep 1; done
[ "$(systemctl is-active mariadb)" = "active" ] && systemctl kill --kill-whom=main -s KILL mariadb
sleep 2; systemctl reset-failed mariadb 2>/dev/null; [ "$(systemctl is-active mariadb)" != "active" ]'

declare -A GS
read_state() { # read_state <node>: sets GS[<node>]
  local out
  out=$(orphera run sh -c "$STATE_SCRIPT" --nodes "$1" --timeout 120 2>&1) || { printf '%s\n' "$out"; die "could not read the state of Galera on $1"; }
  # `orphera run` echoes the script too, which contains the text "GALERA-STATE $h": only a line with a real
  # host name and one of the states is the answer.
  GS[$1]=$(printf '%s\n' "$out" | grep -m1 -E 'GALERA-STATE [a-z0-9]+ (none|up|stuck|down|unknown)( |$)' | sed 's/.*GALERA-STATE //')
  [ -n "${GS[$1]}" ] || { printf '%s\n' "$out"; die "no Galera state from $1"; }
  log "${GS[$1]}"
}

stage "Galera ($CONTROL)"
if [ -z "$YES" ]; then
  printf '    mariadb.service (bootstrap from %s, the others join)\n' "${BOOT:-the node with safe_to_bootstrap: 1}"
else
  for n in "${PROD_CONTROL_ARR[@]}"; do
    read_state "$n"
    case "${GS[$n]}" in
      *" none"*) die "$n has no Galera (mariadb.service not found)" ;;
      *" unknown"*) die "Galera is running on $n but cannot be asked; nothing was changed. Look at it with: orphera run mariadb -N -e \"SHOW STATUS LIKE 'wsrep%'\" --nodes $n" ;;
      *" stuck"*) log "mariadb on $n runs in no cluster: stopping it"; run_on "$n" "$STOP_STUCK" 120; read_state "$n" ;;
    esac
  done
  up=0 down=()
  for n in "${PROD_CONTROL_ARR[@]}"; do
    case "${GS[$n]}" in *" up "*) up=$((up + 1)) ;; *" down "*) down+=("$n") ;; esac
  done
  [ $((up + ${#down[@]})) -eq "$NCONTROL" ] || die "the control nodes did not all report a usable state"
  if [ "$up" -eq 0 ]; then
    boot=$BOOT
    if [ -z "$boot" ]; then
      safe=()
      for n in "${down[@]}"; do case "${GS[$n]}" in *"safe=1"*) safe+=("$n") ;; esac; done
      [ "${#safe[@]}" -eq 1 ] || die "cannot tell which node to bootstrap from (${#safe[@]} say safe_to_bootstrap: 1); look at /var/lib/mysql/grastate.dat on the nodes and use --bootstrap <node>"
      boot=${safe[0]}
    fi
    log "bootstrapping Galera from $boot"
    run_on "$boot" 'galera_new_cluster' 300
    rest=()
    for n in "${PROD_CONTROL_ARR[@]}"; do [ "$n" = "$boot" ] || rest+=("$n"); done
    for n in "${rest[@]}"; do run_on "$n" 'systemctl reset-failed mariadb 2>/dev/null; systemctl start mariadb' 600; done
  elif [ "${#down[@]}" -gt 0 ]; then
    log "Galera is already running on $up node(s): starting it on the others"
    for n in "${down[@]}"; do run_on "$n" 'systemctl reset-failed mariadb 2>/dev/null; systemctl start mariadb' 600; done
  else
    log "Galera is already running on all control nodes"
  fi
  ok="" out=""
  for i in $(seq 1 36); do
    out=$(orphera run sh -c 'mariadb -N -e "SHOW STATUS LIKE '"'"'wsrep_cluster_size'"'"'" 2>&1' --nodes "$PROD_INIT_NODE" --timeout 30 2>&1)
    if grep -Eq "wsrep_cluster_size[[:space:]]+$NCONTROL\$" <<<"$out"; then ok=1; break; fi
    sleep 5
  done
  [ -n "$ok" ] || { printf '%s\n' "$out"; die "Galera did not reach cluster size $NCONTROL within 3 minutes"; }
  log "Galera: cluster size $NCONTROL"
fi

start_units "$CONTROL" "haproxy and keepalived" haproxy.service keepalived.service
start_units "$CONTROL" "etcd, memcached, RabbitMQ" orphera-etcd.service orphera-memcached.service orphera-rabbitmq.service
start_units "$CONTROL" "Keystone, Placement, Glance" orphera-keystone.service orphera-placement-api.service orphera-glance-api.service
start_units "$CONTROL" "Cinder" orphera-cinder-api.service orphera-cinder-scheduler.service orphera-cinder-volume.service orphera-cinder-backup.service
start_units "$CONTROL" "Neutron" orphera-neutron-server.service orphera-neutron-openvswitch-agent.service orphera-neutron-dhcp-agent.service orphera-neutron-l3-agent.service
start_units "$CONTROL" "Nova" orphera-nova-conductor.service orphera-nova-scheduler.service orphera-nova-api.service orphera-nova-novncproxy.service
start_units "$CONTROL" "Designate" orphera-designate-backend-bind9.service orphera-designate-central.service orphera-designate-mdns.service orphera-designate-api.service orphera-designate-producer.service orphera-designate-worker.service
start_units "$CONTROL" "Horizon, Skyline" orphera-horizon.service orphera-skyline.service
start_units "$CONTROL" "Trove" orphera-trove-conductor.service orphera-trove-taskmanager.service orphera-trove-api.service
start_units "$CONTROL" "Octavia" orphera-octavia-hm-port.service orphera-octavia-housekeeping.service orphera-octavia-worker.service orphera-octavia-health-manager.service orphera-octavia-api.service
start_units "$CONTROL" "Magnum" orphera-magnum-conductor.service orphera-magnum-api.service
start_units "$COMPUTE" "compute services" orphera-neutron-openvswitch-agent.service orphera-nova-compute.service

# The Cluster API management cluster. k3s is enabled, so it also starts with the VM, but then before the cloud
# is up: its controllers (CAPO) fail their calls to OpenStack and retry, so it is started again here when it is
# not running and waited for. @TRIES@ and @PAUSE@ are filled in below (and by the test).
CAPI_SCRIPT='systemctl cat k3s.service >/dev/null 2>&1 || { echo "$(hostname -s): k3s not present, skipped"; exit 0; }
systemctl reset-failed k3s.service 2>/dev/null
systemctl is-active --quiet k3s.service || systemctl start k3s.service || exit 1
for i in $(seq 1 @TRIES@); do
  k3s kubectl get nodes 2>/dev/null | grep -qw Ready && break
  sleep @PAUSE@
done
k3s kubectl get nodes 2>/dev/null | grep -qw Ready || { echo "$(hostname -s): the k3s node is not Ready" >&2; exit 1; }
k3s kubectl wait --for=condition=Available deployment --all --all-namespaces --timeout=300s >/dev/null 2>&1 \
  || { echo "$(hostname -s): deployments that are not Available:" >&2; k3s kubectl get deployments -A 2>&1 | grep -vE "([0-9]+)/\1 " >&2; exit 1; }
echo "CAPI-STATE $(hostname -s) ok"'
CAPI_SCRIPT=${CAPI_SCRIPT//@TRIES@/60}; CAPI_SCRIPT=${CAPI_SCRIPT//@PAUSE@/5}

if [ -n "$PROD_CAPI" ]; then
  stage "Cluster API management cluster ($PROD_CAPI: k3s, then port 6443 from $PROD_INIT_NODE)"
  if [ -z "$YES" ]; then
    printf '    k3s.service (node Ready, every deployment Available)\n'
  elif orphera run true --nodes "$PROD_CAPI" --timeout 30 >/dev/null 2>&1; then
    run_on "$PROD_CAPI" "$CAPI_SCRIPT" 900
    run_on "$PROD_INIT_NODE" "timeout 10 bash -c 'exec 3<>/dev/tcp/${PROD_IP[$PROD_CAPI]}/6443' && echo \"$PROD_CAPI:6443 answers from \$(hostname -s)\"" 60
  else
    log "$PROD_CAPI does not answer: skipped (Magnum cannot build Kubernetes clusters until it is up; --start-vms starts it)"
  fi
fi

stage "checks"
if [ -z "$YES" ]; then
  printf '    utils/prod-nova-heal.sh (restarts a Nova API worker that failed while the database was coming up), orphera-nova-api services, orphera-neutron-api agents (EXPECT=9, or 11 once the compute nodes are built), orphera-compute-api report\n'
  log "dry run: nothing was started (--yes starts the services; --start-vms starts the VMs first)"
  exit 0
fi
check() { # check <label> <nodes> <command>: retried for up to 5 minutes
  local i out
  for i in $(seq 1 30); do
    out=$(orphera run sh -c "$3" --nodes "$2" --timeout 60 2>&1) && { printf '%s\n' "$out"; log "$1: ok"; return 0; }
    log "$1: not yet (try $i of 30)"
    sleep 10
  done
  printf '%s\n' "$out"; die "$1: not healthy after 5 minutes"
}
# The compute nodes are only expected once prod_nova_compute.scala has been applied (it makes the unit).
if orphera run sh -c 'systemctl cat orphera-nova-compute.service >/dev/null 2>&1' --nodes "$FIRST_COMPUTE" --timeout 30 >/dev/null 2>&1; then
  # three agents on each control node (openvswitch, dhcp, l3), one on each compute node
  EXPECT=$((3 * NCONTROL + NCOMPUTE)) COMPUTE_BUILT=1
else
  EXPECT=$((3 * NCONTROL)) COMPUTE_BUILT=""
  log "no compute service on $FIRST_COMPUTE: the compute nodes are not built, so $EXPECT Neutron agents are expected and the compute check is skipped"
fi
# The services start while Galera and haproxy settle: an API worker whose start met a cut database answers 500 for good.
utils/prod-nova-heal.sh || die "the Nova API is not healthy (utils/prod-nova-heal.sh, see above)"
check "Nova services" "$PROD_INIT_NODE" '/usr/local/sbin/orphera-nova-api services'
check "Neutron agents" "$PROD_INIT_NODE" "EXPECT=$EXPECT /usr/local/sbin/orphera-neutron-api agents"
[ -z "$COMPUTE_BUILT" ] || check "compute nodes report in" "$COMPUTE" '/usr/local/sbin/orphera-compute-api report'
log "the prod cloud is up"
