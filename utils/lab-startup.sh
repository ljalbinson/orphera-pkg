#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Start the lab stacks that utils/lab-shutdown.sh stopped (Lustre, Kafka and Slurm), in the reverse order, and
# check at the end that each answers. Lustre is not in /etc/fstab, so after the VMs have been off it has to be
# mounted again; Slurm needs it before the compute nodes can run a job that uses it.
#
# Usage:  utils/lab-startup.sh [--yes] [--start-vms] [--stacks slurm,kafka,lustre]
#
#   (no option)         dry run: print the stages and do nothing
#   --yes               start the services, stage by stage, and stop at the first stage that fails
#   --start-vms         first start the VMs of the stacks (utils/vmctl.sh start: the Lustre servers first) and wait
#                       for their agents
#   --stacks LIST       which stacks to work on, comma-separated (default slurm,kafka,lustre)
#
# The order:
#   1. (--start-vms) the VMs, then wait until the Orphera agent answers on each
#   2. Lustre: lustre_cluster_script.scala, which is safe to run on a file system that is built (it loads the modules,
#      sets LNet up, mounts the targets MGS and MDT0 first, then the other MDTs, then the OSTs, waits for recovery
#      and mounts the file system on the clients that answer); then lustre_client.scala for the Ubuntu clients
#      that answer; then a check that every client that answers has the mount
#   3. Kafka: the service on every node, then until the broker answers and no partition is under-replicated
#   4. Slurm: the file system is checked on every Slurm node; munge; then MariaDB, slurmdbd and slurmctld on the
#      controller; then slurmd on the compute nodes; then until every compute node is idle. A node that Slurm marked
#      down because it was off is put back with scontrol update ... state=resume (a drained node is left alone)
#
# A Lustre server that does not answer stops the run: the file system cannot be mounted without all of them.
# Clients that do not answer are left out. Nothing is formatted: lustre_cluster_script.scala leaves a file system
# that is built alone, and fails when a target does not hold what it should.
set -uo pipefail

YES="" START_VMS="" STACKS=""
while [ $# -gt 0 ]; do
  case "$1" in
    --yes) YES=1; shift ;;
    --start-vms) START_VMS=1; shift ;;
    --stacks) STACKS="${2:?--stacks needs a list}"; shift 2 ;;
    -h|--help) sed -n '2,31p' "$0"; exit 0 ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
done
cd "$(dirname "$0")/.." || exit 1
# shellcheck source=utils/lab-site.sh
. utils/lab-site.sh
[ -z "$STACKS" ] || lab_parse_stacks "$STACKS" || exit 2

read -r -a SLURM_COMPUTE <<<"$LAB_SLURM_COMPUTE"
read -r -a KAFKA <<<"$LAB_KAFKA_NODES"
read -r -a SERVERS <<<"$LAB_LUSTRE_SERVERS"
read -r -a CLIENTS <<<"$LAB_LUSTRE_CLIENTS"
read -r -a UBUNTU <<<"$LAB_LUSTRE_UBUNTU"
SLURM_ALL=("$LAB_SLURM_CONTROLLER" "${SLURM_COMPUTE[@]}")
VMCTL=${LAB_VMCTL:-utils/vmctl.sh}

log() { printf '[%s] lab-startup: %s\n' "$(date +%H:%M:%S)" "$1"; }
die() { log "$1"; exit 1; }
stage() { if [ -n "$YES" ]; then log "== $1"; else log "stage: $1"; fi; }

# run_on <nodes> <script> [timeout]: the script runs as root on each node; any failure stops everything.
run_on() {
  local out rc
  out=$(orphera run sh -c "$2" --nodes "$1" --timeout "${3:-300}" </dev/null 2>&1); rc=$?
  printf '%s\n' "$out"
  [ $rc -eq 0 ] || die "failed on $1 (exit $rc); nothing after this stage was started"
}

# answering <node>...: the nodes that answer, comma-separated (empty when none does).
answering() {
  local n up=()
  for n in "$@"; do
    if orphera run true --nodes "$n" --timeout 20 </dev/null >/dev/null 2>&1; then up+=("$n"); else log "$n does not answer: left out" >&2; fi
  done
  lab_csv ${up[@]+"${up[@]}"}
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
if [ -n "$START_VMS" ]; then
  first=() rest=()
  if has_stack lustre; then
    first+=("${SERVERS[@]}")
    for n in "${CLIENTS[@]}"; do lab_in "$n" "${SERVERS[@]}" "${SLURM_ALL[@]}" || rest+=("$n"); done
  fi
  has_stack kafka && rest+=("${KAFKA[@]}")
  has_stack slurm && rest+=("${SLURM_ALL[@]}")
  all=(${first[@]+"${first[@]}"} ${rest[@]+"${rest[@]}"})
  stage "start the VMs and wait for their agents ($(lab_csv "${all[@]}"))"
  if [ -n "$YES" ]; then
    [ ${#first[@]} -eq 0 ] || "$VMCTL" start --nodes "$(lab_csv "${first[@]}")" </dev/null || die "starting the Lustre servers failed"
    [ ${#rest[@]} -eq 0 ] || "$VMCTL" start --nodes "$(lab_csv "${rest[@]}")" </dev/null || die "starting the VMs failed"
    for i in $(seq 1 60); do
      orphera run true --nodes "$(lab_csv "${all[@]}")" --timeout 20 </dev/null >/dev/null 2>&1 && break
      [ "$i" -lt 60 ] || die "the agents on $(lab_csv "${all[@]}") did not answer after 10 minutes"
      sleep 10
    done
  fi
fi

# 2. Lustre
if has_stack lustre; then
  stage "Lustre: every server answers (${SERVERS[*]})"
  if [ -n "$YES" ]; then
    for n in "${SERVERS[@]}"; do
      orphera run true --nodes "$n" --timeout 20 </dev/null >/dev/null 2>&1 || die "the Lustre server $n does not answer: the file system cannot be mounted without it (--start-vms starts the VMs)"
    done
  fi
  stage "Lustre: lustre_cluster_script.scala (modules, LNet, targets, clients)"
  if [ -n "$YES" ]; then
    reg=()
    for n in "${CLIENTS[@]}"; do lab_in "$n" "${UBUNTU[@]}" || reg+=("$n"); done
    up=$(answering "${reg[@]}")
    [ -n "$up" ] || die "no Lustre client answers"
    LUSTRE_CLIENTS="${up//,/ }" orphera playbook manifests/lustre_cluster_script.scala </dev/null || die "lustre_cluster_script.scala failed"
  else
    printf '    orphera playbook manifests/lustre_cluster_script.scala\n'
  fi
  stage "Lustre: lustre_client.scala for the Ubuntu clients (${UBUNTU[*]})"
  if [ -n "$YES" ]; then
    uup=$(answering "${UBUNTU[@]}")
    if [ -n "$uup" ]; then
      LUSTRE_UBUNTU_CLIENTS="${uup//,/ }" orphera playbook manifests/lustre_client.scala </dev/null || die "lustre_client.scala failed"
    fi
  else
    printf '    orphera playbook manifests/lustre_client.scala (the clients that answer)\n'
  fi
  stage "Lustre: $LAB_LUSTRE_MOUNT is mounted on every client that answers"
  if [ -n "$YES" ]; then
    up=$(answering "${CLIENTS[@]}")
    run_on "$up" "findmnt -rn -t lustre $LAB_LUSTRE_MOUNT >/dev/null && echo \"\$(hostname -s): $LAB_LUSTRE_MOUNT mounted\"" 60
  else
    printf '    findmnt of %s\n' "$LAB_LUSTRE_MOUNT"
  fi
fi

# 3. Kafka. The service is enabled, so it also starts with the VM; it is started here when it is not running.
KAFKA_WAIT='B=/opt/kafka/bin; C=/etc/kafka/client.properties
bs=$(sed -n "s#^advertised.listeners=[A-Za-z_]*://##p" /etc/kafka/server.properties | head -1)
[ -n "$bs" ] || { echo "$(hostname -s): no advertised.listeners in /etc/kafka/server.properties" >&2; exit 1; }
for i in $(seq 1 @TRIES@); do
  timeout 15 $B/kafka-broker-api-versions.sh --bootstrap-server "$bs" --command-config $C >/dev/null 2>&1 && break
  [ "$i" = @TRIES@ ] && { echo "$(hostname -s): the broker does not answer on $bs" >&2; exit 1; }
  sleep 5
done
for i in $(seq 1 @TRIES@); do
  n=$(timeout 30 $B/kafka-topics.sh --bootstrap-server "$bs" --command-config $C --describe --under-replicated-partitions 2>/dev/null | grep -c "Partition:")
  [ "$n" = 0 ] && { echo "KAFKA-STATE $(hostname -s) ok"; exit 0; }
  echo "$(hostname -s): $n partition(s) still under-replicated"
  sleep 5
done
echo "$(hostname -s): partitions are still under-replicated" >&2; exit 1'
KAFKA_WAIT=${KAFKA_WAIT//@TRIES@/60}
if has_stack kafka; then
  start_units "$(lab_csv "${KAFKA[@]}")" "Kafka" kafka.service
  stage "Kafka: the broker answers and nothing is under-replicated (${KAFKA[0]})"
  if [ -n "$YES" ]; then run_on "${KAFKA[0]}" "$KAFKA_WAIT" 900; else printf '    kafka-broker-api-versions, kafka-topics --under-replicated-partitions\n'; fi
fi

# 4. Slurm. SLURM_WAIT gives one line, SLURM-STATE ok, or fails naming the nodes that are not idle. A node that
# is down (it was off, and ReturnToService is 0) is resumed once after a minute; a drained node is never resumed.
SLURM_WAIT='want="@NODES@"; bad=""
ready() { bad=""; for n in $want; do s=$(sinfo -h -N -n "$n" -o %T 2>/dev/null | head -1); case "$s" in idle|mixed|allocated) ;; *) bad="$bad $n:${s:-none}" ;; esac; done; [ -z "$bad" ]; }
for i in $(seq 1 @FIRST@); do ready && { echo "SLURM-STATE ok"; exit 0; }; sleep 5; done
for n in $want; do s=$(sinfo -h -N -n "$n" -o %T 2>/dev/null | head -1); case "$s" in down|down\*) echo "resuming $n (was $s)"; scontrol update nodename="$n" state=resume ;; esac; done
for i in $(seq 1 @SECOND@); do ready && { echo "SLURM-STATE ok"; exit 0; }; sleep 5; done
echo "nodes that are not idle:$bad" >&2; exit 1'
SLURM_WAIT=${SLURM_WAIT//@NODES@/${SLURM_COMPUTE[*]}}; SLURM_WAIT=${SLURM_WAIT//@FIRST@/12}; SLURM_WAIT=${SLURM_WAIT//@SECOND@/36}
if has_stack slurm; then
  stage "Slurm: $LAB_LUSTRE_MOUNT is mounted on ${SLURM_ALL[*]}"
  if [ -n "$YES" ]; then
    orphera run sh -c "findmnt -rn -t lustre $LAB_LUSTRE_MOUNT >/dev/null || { echo \"\$(hostname -s): $LAB_LUSTRE_MOUNT is not mounted\" >&2; exit 1; }" --nodes "$(lab_csv "${SLURM_ALL[@]}")" --timeout 60 </dev/null >/dev/null 2>&1 \
      || die "$LAB_LUSTRE_MOUNT is not mounted on every Slurm node: start Lustre first (utils/lab-startup.sh --yes --stacks lustre)"
  else
    printf '    findmnt of %s on every Slurm node\n' "$LAB_LUSTRE_MOUNT"
  fi
  start_units "$(lab_csv "${SLURM_ALL[@]}")" "munge" munge.service
  start_units "$LAB_SLURM_CONTROLLER" "Slurm controller and accounting" mariadb.service slurmdbd.service slurmctld.service
  start_units "$(lab_csv "${SLURM_COMPUTE[@]}")" "Slurm compute nodes" slurmd.service
  stage "Slurm: every compute node is idle (${SLURM_COMPUTE[*]})"
  if [ -n "$YES" ]; then run_on "$LAB_SLURM_CONTROLLER" "$SLURM_WAIT" 600; else printf '    sinfo (a down node is resumed once)\n'; fi
fi

if [ -z "$YES" ]; then
  log "dry run: nothing was started (--yes starts the services; --start-vms starts the VMs first)"
  exit 0
fi
log "the lab stacks are up: $LAB_STACKS"
