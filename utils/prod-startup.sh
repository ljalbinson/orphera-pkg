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
#   --start-vms         first start the five VMs on gs9 (utils/vmctl.sh start) and wait for their agents
#   --bootstrap <node>  start the Galera cluster from that node. Without it the node whose grastate.dat says
#                       safe_to_bootstrap: 1 is used (after prod-shutdown.sh that is prod0); the script
#                       refuses to guess when no node or several nodes say so
#
# The order:
#   1. (--start-vms) the VMs, then wait until the Orphera agent answers on each
#   2. Galera: a node that is up but in no cluster is stopped; the bootstrap node starts the cluster
#      (galera_new_cluster), the others join; waits for wsrep_cluster_size 3. A cluster that is already
#      running is left alone and only the missing nodes are started
#   3. haproxy and keepalived (the VIP 10.10.1.10)
#   4. etcd, memcached, RabbitMQ (all three nodes together: each waits for the others)
#   5. Keystone, Placement, Glance
#   6. Cinder: api, scheduler, volume
#   7. Neutron: server, then the Open vSwitch, dhcp and l3 agents
#   8. Nova: conductor, scheduler, api, novncproxy
#   9. compute: the Open vSwitch agent, then nova-compute (prod3, prod4)
#  10. checks: nova services, the Neutron agents and the hypervisors, retried for a few minutes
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
    -h|--help) sed -n '2,36p' "$0"; exit 0 ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
done
[ -z "$BOOT" ] || case "$BOOT" in prod0|prod1|prod2) ;; *) echo "--bootstrap must be prod0, prod1 or prod2" >&2; exit 2 ;; esac

CONTROL=prod0,prod1,prod2
COMPUTE=prod3,prod4
ALL=prod0,prod1,prod2,prod3,prod4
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

# 1. the VMs
stage "start the VMs and wait for their agents ($ALL)"
if [ -n "$YES" ] && [ -n "$START_VMS" ]; then
  utils/vmctl.sh start --nodes "$ALL" || die "starting the VMs failed"
  for i in $(seq 1 60); do
    orphera run true --nodes "$ALL" --timeout 20 >/dev/null 2>&1 && break
    [ "$i" -lt 60 ] || die "the agents on $ALL did not answer after 10 minutes"
    sleep 10
  done
elif [ -n "$YES" ]; then
  orphera run true --nodes "$ALL" --timeout 30 >/dev/null 2>&1 || die "the agents on $ALL do not answer: start the VMs (--start-vms)"
fi

# 2. Galera. One line per node: GALERA-STATE <host> up size=N | down safe=0|1 seqno=N
STATE_SCRIPT='h=$(hostname -s)
if ! systemctl cat mariadb.service >/dev/null 2>&1; then echo "GALERA-STATE $h none"; exit 0; fi
if [ "$(systemctl is-active mariadb)" = "active" ]; then
  size=$(mariadb -N -e "SHOW STATUS LIKE '"'"'wsrep_cluster_size'"'"'" 2>/dev/null | awk "{print \$2}")
  if [ "${size:-0}" != "0" ]; then echo "GALERA-STATE $h up size=$size"; exit 0; fi
  # running but in no cluster (it started alone at boot): stop it, bounded
  systemctl stop --no-block mariadb; for i in $(seq 1 10); do [ "$(systemctl is-active mariadb)" = "active" ] || break; sleep 1; done
  [ "$(systemctl is-active mariadb)" = "active" ] && systemctl kill --kill-whom=main -s KILL mariadb
  sleep 2; systemctl reset-failed mariadb 2>/dev/null
fi
safe=$(awk -F": *" "/^safe_to_bootstrap/{print \$2}" /var/lib/mysql/grastate.dat 2>/dev/null)
seq=$(awk -F": *" "/^seqno/{print \$2}" /var/lib/mysql/grastate.dat 2>/dev/null)
echo "GALERA-STATE $h down safe=${safe:-?} seqno=${seq:-?}"'

stage "Galera ($CONTROL)"
if [ -z "$YES" ]; then
  printf '    mariadb.service (bootstrap from %s, the others join)\n' "${BOOT:-the node with safe_to_bootstrap: 1}"
else
  declare -A GS
  for n in prod0 prod1 prod2; do
    out=$(orphera run sh -c "$STATE_SCRIPT" --nodes "$n" --timeout 120 2>&1) || { printf '%s\n' "$out"; die "could not read the state of Galera on $n"; }
    # `orphera run` echoes the script too, which contains the text "GALERA-STATE $h": only a line with a
    # real host name and one of the three states is the answer.
    GS[$n]=$(printf '%s\n' "$out" | grep -m1 -E 'GALERA-STATE [a-z0-9]+ (none|up|down)( |$)' | sed 's/.*GALERA-STATE //')
    [ -n "${GS[$n]}" ] || { printf '%s\n' "$out"; die "no Galera state from $n"; }
    case "${GS[$n]}" in *" none"*) die "$n has no Galera (mariadb.service not found)" ;; esac
    log "${GS[$n]}"
  done
  up=0 down=()
  for n in prod0 prod1 prod2; do
    case "${GS[$n]}" in *" up "*) up=$((up + 1)) ;; *" down "*) down+=("$n") ;; esac
  done
  [ $((up + ${#down[@]})) -eq 3 ] || die "the three nodes did not all report a state"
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
    for n in prod0 prod1 prod2; do [ "$n" = "$boot" ] || rest+=("$n"); done
    for n in "${rest[@]}"; do run_on "$n" 'systemctl reset-failed mariadb 2>/dev/null; systemctl start mariadb' 600; done
  else
    log "Galera is already running on $up node(s): starting it on the others"
    for n in "${down[@]}"; do run_on "$n" 'systemctl reset-failed mariadb 2>/dev/null; systemctl start mariadb' 600; done
  fi
  ok=""
  for i in $(seq 1 36); do
    out=$(orphera run sh -c 'mariadb -N -e "SHOW STATUS LIKE '"'"'wsrep_cluster_size'"'"'" 2>/dev/null | awk "{print \$2}"' --nodes prod0 --timeout 30 2>&1)
    if printf '%s\n' "$out" | grep -qx 3; then ok=1; break; fi
    sleep 5
  done
  [ -n "$ok" ] || die "Galera did not reach cluster size 3 within 3 minutes"
  log "Galera: cluster size 3"
fi

start_units "$CONTROL" "haproxy and keepalived" haproxy.service keepalived.service
start_units "$CONTROL" "etcd, memcached, RabbitMQ" orphera-etcd.service orphera-memcached.service orphera-rabbitmq.service
start_units "$CONTROL" "Keystone, Placement, Glance" orphera-keystone.service orphera-placement-api.service orphera-glance-api.service
start_units "$CONTROL" "Cinder" orphera-cinder-api.service orphera-cinder-scheduler.service orphera-cinder-volume.service
start_units "$CONTROL" "Neutron" orphera-neutron-server.service orphera-neutron-openvswitch-agent.service orphera-neutron-dhcp-agent.service orphera-neutron-l3-agent.service
start_units "$CONTROL" "Nova" orphera-nova-conductor.service orphera-nova-scheduler.service orphera-nova-api.service orphera-nova-novncproxy.service
start_units "$COMPUTE" "compute services" orphera-neutron-openvswitch-agent.service orphera-nova-compute.service

stage "checks"
if [ -z "$YES" ]; then
  printf '    orphera-nova-api services, orphera-neutron-api agents (EXPECT=11), orphera-compute-api report\n'
  log "dry run: nothing was started (--yes starts the services; --start-vms starts the VMs first)"
  exit 0
fi
check() { # check <label> <nodes> <command>: retried for up to 5 minutes
  local i out
  for i in $(seq 1 30); do
    out=$(orphera run sh -c "$3" --nodes "$2" --timeout 60 2>&1) && { printf '%s\n' "$out"; log "$1: ok"; return 0; }
    sleep 10
  done
  printf '%s\n' "$out"; die "$1: not healthy after 5 minutes"
}
check "Nova services" prod0 '/usr/local/sbin/orphera-nova-api services'
check "Neutron agents" prod0 'EXPECT=11 /usr/local/sbin/orphera-neutron-api agents'
check "compute nodes report in" "$COMPUTE" '/usr/local/sbin/orphera-compute-api report'
log "the prod cloud is up"
