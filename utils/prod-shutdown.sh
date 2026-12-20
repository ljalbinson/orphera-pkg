#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Stop the prod OpenStack cloud (prod0-prod4) in the order that is safe, so that a later cold start finds
# every database and queue closed cleanly.
#
# Usage:  utils/prod-shutdown.sh [--yes] [--poweroff] [--allow-instances]
#
#   (no option)         dry run: print the stages and do nothing
#   --yes               stop the services, stage by stage, and stop at the first stage that fails
#   --poweroff          after the services are stopped, power the VMs off (orphera shutdown): prod5 first, then
#                       compute, then prod2, prod1 and prod0. Needs --yes. The VMs stay defined on gs9 and are
#                       started again with utils/vmctl.sh start --nodes prod0,prod1,prod2,prod3,prod4,prod5
#   --allow-instances   go on although a compute node is running guests (they are killed with the node: stop
#                       or shelve them first; the default is to refuse)
#
# The order, which is the reverse of how the cloud was built:
#   1. the compute nodes' guests are checked: none may be running (virsh on prod3 and prod4)
#   1b. Magnum, then the Cluster API management cluster on prod5 (PROD_CAPI_NODE): k3s is stopped cleanly with
#      k3s-killall.sh, so the cluster state it keeps in SQLite is closed properly. A prod5 that does not answer
#      is skipped
#   2. compute: nova-compute, then the Neutron Open vSwitch agent (prod3, prod4)
#   3. Nova: api, novncproxy, scheduler, conductor (prod0-prod2)
#   4. Neutron: server, then the l3, dhcp and Open vSwitch agents
#   5. Cinder: api, scheduler, backup, volume (backup before volume, which it reads through; both still need etcd
#      for their locks, so they go before etcd)
#   6. Glance, Placement, Keystone
#   7. etcd, memcached, RabbitMQ
#   8. haproxy and keepalived, so the VIP (10.10.1.10) is gone before the database is
#   9. Galera, one node at a time: prod2, prod1, then prod0. prod0 stops last and holds the newest data; its
#      grastate.dat then says safe_to_bootstrap: 1, which is printed
#
# Not touched: the lab, Ceph (the prod-volumes and prod-images pools live on the lab Ceph) and the hypervisor gs9.
# Kubernetes clusters that Magnum built are instances of this cloud: the guest check above refuses while they run.
# utils/prod-startup.sh needs that Ceph running again (Glance and Cinder use it) and waits for it.
# A unit that does not exist on a node (a stage for something not built yet) is skipped.
#
# Cold start afterwards: start the VMs, then start in the reverse order; Galera is bootstrapped from the node
# the last stage names (galera_new_cluster there, systemctl start mariadb on the others).
set -uo pipefail

YES="" POWEROFF="" ALLOW_INSTANCES=""
while [ $# -gt 0 ]; do
  case "$1" in
    --yes) YES=1; shift ;;
    --poweroff) POWEROFF=1; shift ;;
    --allow-instances) ALLOW_INSTANCES=1; shift ;;
    -h|--help) sed -n '2,37p' "$0"; exit 0 ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
done
[ -z "$POWEROFF" ] || [ -n "$YES" ] || { echo "--poweroff needs --yes" >&2; exit 2; }

# shellcheck source=utils/prod-site.sh
. "$(dirname "$0")/prod-site.sh"
CONTROL=$PROD_CONTROL
COMPUTE=$PROD_COMPUTE
# the stop order is the reverse of the start order: the first control node (the Galera bootstrap node) is last
REVERSED_CONTROL=(); for ((i=${#PROD_CONTROL_ARR[@]}-1; i>=0; i--)); do REVERSED_CONTROL+=("${PROD_CONTROL_ARR[i]}"); done
REVERSED_COMPUTE=(); for ((i=${#PROD_COMPUTE_ARR[@]}-1; i>=0; i--)); do REVERSED_COMPUTE+=("${PROD_COMPUTE_ARR[i]}"); done

log() { printf '[%s] prod-shutdown: %s\n' "$(date +%H:%M:%S)" "$1"; }
die() { log "$1"; exit 1; }

# run_on <nodes> <script> [timeout]: the script runs as root on each node; any failure stops everything.
run_on() {
  local out rc
  out=$(orphera run sh -c "$2" --nodes "$1" --timeout "${3:-300}" 2>&1); rc=$?
  printf '%s\n' "$out"
  [ $rc -eq 0 ] || die "failed on $1 (exit $rc); nothing after this stage was stopped"
}

# stop_units <nodes> <unit>...: stop each unit, in order, where it exists.
stop_units() {
  local nodes=$1 label=$2 script="" u; shift 2
  for u in "$@"; do
    script="$script
if systemctl cat $u >/dev/null 2>&1; then
  echo \"\$(hostname -s): stopping $u\"
  systemctl stop $u || exit 1
else
  echo \"\$(hostname -s): $u not present, skipped\"
fi"
  done
  stage "$label ($nodes)"
  [ -n "$YES" ] || { printf '    %s\n' "$@"; return 0; }
  run_on "$nodes" "$script" 600
}

stage() { if [ -n "$YES" ]; then log "== $1"; else log "stage: $1"; fi; }

# 1. no guests on the compute nodes
stage "check that no guests run on the compute nodes ($COMPUTE)"
if [ -n "$YES" ]; then
  GUESTS='command -v virsh >/dev/null 2>&1 || exit 0
N=$(virsh -c qemu:///system list --state-running --name 2>/dev/null | grep -c .)
echo "$(hostname -s): $N running guests"
[ "$N" -eq 0 ]'
  if [ -n "$ALLOW_INSTANCES" ]; then
    orphera run sh -c "$GUESTS" --nodes "$COMPUTE" --timeout 60 2>&1 || log "guests are running; going on because of --allow-instances"
  else
    run_on "$COMPUTE" "$GUESTS" 60
  fi
fi

stop_units "$CONTROL" "Magnum" orphera-magnum-api.service orphera-magnum-conductor.service

# The Cluster API management cluster (prod5) is not an OpenStack node: stop its k3s once Magnum no longer
# asks it for anything, and leave it alone when it is not there.
CAPI_UP=""
if [ -n "$PROD_CAPI" ]; then
  stage "Cluster API management cluster ($PROD_CAPI: k3s)"
  if [ -z "$YES" ]; then
    printf '    k3s.service (k3s-killall.sh)\n'
  elif orphera run true --nodes "$PROD_CAPI" --timeout 30 >/dev/null 2>&1; then
    CAPI_UP=1
    run_on "$PROD_CAPI" 'if systemctl cat k3s.service >/dev/null 2>&1; then
  echo "$(hostname -s): stopping k3s"
  if [ -x /usr/local/bin/k3s-killall.sh ]; then /usr/local/bin/k3s-killall.sh >/dev/null 2>&1; else systemctl stop k3s.service; fi
  systemctl is-active --quiet k3s.service && { echo "$(hostname -s): k3s is still running" >&2; exit 1; }
  echo "$(hostname -s): k3s stopped"
else
  echo "$(hostname -s): k3s not present, skipped"
fi' 300
  else
    log "$PROD_CAPI does not answer: skipped (it is off, or was never built)"
  fi
fi
stop_units "$CONTROL" "Octavia" orphera-octavia-api.service orphera-octavia-health-manager.service orphera-octavia-worker.service orphera-octavia-housekeeping.service
stop_units "$CONTROL" "Trove" orphera-trove-api.service orphera-trove-taskmanager.service orphera-trove-conductor.service
stop_units "$CONTROL" "Horizon, Skyline" orphera-skyline.service orphera-horizon.service
stop_units "$COMPUTE" "compute services" orphera-nova-compute.service orphera-neutron-openvswitch-agent.service
stop_units "$CONTROL" "Nova" orphera-nova-api.service orphera-nova-novncproxy.service orphera-nova-scheduler.service orphera-nova-conductor.service
stop_units "$CONTROL" "Neutron" orphera-neutron-server.service orphera-neutron-l3-agent.service orphera-neutron-dhcp-agent.service orphera-neutron-openvswitch-agent.service
stop_units "$CONTROL" "Cinder" orphera-cinder-api.service orphera-cinder-scheduler.service orphera-cinder-backup.service orphera-cinder-volume.service
stop_units "$CONTROL" "Designate" orphera-designate-worker.service orphera-designate-producer.service orphera-designate-api.service orphera-designate-mdns.service orphera-designate-central.service orphera-designate-backend-bind9.service
stop_units "$CONTROL" "Glance, Placement, Keystone" orphera-glance-api.service orphera-placement-api.service orphera-keystone.service
stop_units "$CONTROL" "etcd, memcached, RabbitMQ" orphera-etcd.service orphera-memcached.service orphera-rabbitmq.service
stop_units "$CONTROL" "haproxy and keepalived" haproxy.service keepalived.service

# 9. Galera, one node at a time, the node with the newest data last
for n in "${REVERSED_CONTROL[@]}"; do
  stage "Galera on $n"
  if [ -z "$YES" ]; then printf '    mariadb.service\n'; continue; fi
  run_on "$n" 'if systemctl cat mariadb.service >/dev/null 2>&1; then
  systemctl stop mariadb.service || exit 1
  echo "$(hostname -s): mariadb stopped; $(grep -E "^(seqno|safe_to_bootstrap)" /var/lib/mysql/grastate.dat 2>/dev/null | tr "\n" " ")"
else
  echo "$(hostname -s): mariadb not present, skipped"
fi' 900
done

if [ -z "$YES" ]; then
  log "dry run: nothing was stopped (--yes stops the services; --yes --poweroff also powers the VMs off)"
  exit 0
fi

log "all services are stopped; ${PROD_CONTROL_ARR[0]} was the last Galera node to stop and is the one to bootstrap from"
if [ -n "$POWEROFF" ]; then
  for n in ${CAPI_UP:+"$PROD_CAPI"} "${REVERSED_COMPUTE[@]}" "${REVERSED_CONTROL[@]}"; do
    log "powering off $n"
    orphera shutdown --nodes "$n" --yes --delay 5 || die "shutdown of $n failed; the nodes after it are still up"
    sleep 20
  done
  log "done: the VMs are off. Start them with utils/vmctl.sh start --nodes $PROD_CONTROL,$PROD_COMPUTE${PROD_CAPI:+,$PROD_CAPI}"
else
  log "done: the services are stopped, the VMs are still running (add --poweroff to power them off)"
fi
