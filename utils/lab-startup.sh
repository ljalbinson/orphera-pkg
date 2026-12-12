#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Start the lab stacks that utils/lab-shutdown.sh stopped (FreeIPA, Lustre, Kafka, PostgreSQL, OpenBao and Slurm), in the reverse order, and
# check at the end that each answers. Lustre is not in /etc/fstab, so after the VMs have been off it has to be
# mounted again; Slurm needs it before the compute nodes can run a job that uses it.
#
# Usage:  utils/lab-startup.sh [--yes] [--start-vms] [--stacks slurm,kafka,lustre,postgres,ipa,openbao]
#
#   (no option)         dry run: print the stages and do nothing
#   --yes               start the services, stage by stage, and stop at the first stage that fails
#   --start-vms         first start the VMs of the stacks (utils/vmctl.sh start: the Lustre servers first) and wait
#                       for their agents
#   --stacks LIST       which stacks to work on, comma-separated (default all six)
#
# The order:
#   1. (--start-vms) the VMs, then wait until the Orphera agent answers on each
#   2. FreeIPA: the server first, until `ipactl status` shows every service running, then the replicas the same way
#   3. Lustre: lustre_cluster_script.scala, which is safe to run on a file system that is built (it loads the modules,
#      sets LNet up, mounts the targets MGS and MDT0 first, then the other MDTs, then the OSTs, waits for recovery
#      and mounts the file system on the clients that answer); then lustre_client.scala for the Ubuntu clients
#      that answer; then a check that every client that answers has the mount
#   4. Kafka: the service on every node, then until the broker answers and no partition is under-replicated
#   5. PostgreSQL: etcd on every node, until it answers; Patroni, until there is one leader and every replica is
#      streaming with no lag; then haproxy and keepalived (the VIP)
#   6. OpenBao: the service on every node, then manifests/bao_unseal.scala (LAB_OPENBAO_UNSEAL) for the nodes that answer,
#      which unseals with the keys in the secret store, then a check that every node is unsealed
#   7. Slurm: the file system is checked on every Slurm node; munge; then MariaDB, slurmdbd and slurmctld on the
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
    -h|--help) sed -n '2,40p' "$0"; exit 0 ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
done
cd "$(dirname "$0")/.." || exit 1
# shellcheck source=utils/lab-site.sh
. utils/lab-site.sh
[ -z "$STACKS" ] || lab_parse_stacks "$STACKS" || exit 2

read -r -a SLURM_COMPUTE <<<"$LAB_SLURM_COMPUTE"
read -r -a KAFKA <<<"$LAB_KAFKA_NODES"
read -r -a PG <<<"$LAB_POSTGRES_NODES"
read -r -a IPA <<<"$LAB_IPA_NODES"
read -r -a BAO <<<"$LAB_OPENBAO_NODES"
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
  has_stack postgres && rest+=("${PG[@]}")
  has_stack ipa && rest+=("${IPA[@]}")
  has_stack openbao && rest+=("${BAO[@]}")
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

# 2. FreeIPA. ipa.service is enabled, so it also starts with the VM; it is started here when it is not running, the
# server first and each replica after it. IPA_WAIT passes when `ipactl status` succeeds and shows no stopped service.
IPA_WAIT='for i in $(seq 1 @TRIES@); do
  out=$(ipactl status 2>&1); rc=$?
  if [ "$rc" -eq 0 ] && ! printf "%s" "$out" | grep -q STOPPED; then echo "IPA-STATE $(hostname -s) ok"; exit 0; fi
  sleep 5
done
echo "$(hostname -s): not every IPA service is running: $(printf "%s" "$out" | grep -c STOPPED) stopped" >&2; exit 1'
IPA_WAIT=${IPA_WAIT//@TRIES@/60}
if has_stack ipa; then
  for n in "${IPA[@]}"; do
    start_units "$n" "FreeIPA on $n" ipa.service
    stage "FreeIPA: every service runs on $n"
    if [ -n "$YES" ]; then run_on "$n" "$IPA_WAIT" 900; else printf '    ipactl status\n'; fi
  done
fi

# 3. Lustre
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

# 4. PostgreSQL. The services are enabled, so they also start with the VM; they are started here when they are not
# running. PG_WAIT gives one line, PG-STATE ok, once Patroni (asked on the first node) shows one running leader and
# every other member streaming or running with no lag, and the number of members is the number of nodes.
PG_ETCD_WAIT='for i in $(seq 1 36); do
  ETCDCTL_API=3 /usr/local/bin/etcdctl --endpoints=http://127.0.0.1:2379 endpoint health >/dev/null 2>&1 && { echo "$(hostname -s): etcd answers"; exit 0; }
  sleep 5
done
echo "$(hostname -s): etcd does not answer" >&2; exit 1'
PG_WAIT='cat > /tmp/pg-wait.py <<"PY"
import json, sys
try:
    m = json.load(open(sys.argv[1]))["members"]
except Exception:
    print("Patroni does not answer")
    sys.exit(1)
want = int(sys.argv[2])
leaders = [x for x in m if x["role"] == "leader" and x.get("state") == "running"]
rest = [x for x in m if x["role"] != "leader"]
good = [x for x in rest if x.get("state") in ("streaming", "running") and x.get("lag", 0) == 0]
if len(leaders) == 1 and len(m) == want and len(good) == len(rest):
    print("PG-STATE ok leader " + leaders[0]["name"])
    sys.exit(0)
print("%d member(s) of %d, %d leader(s), %d replica(s) in sync" % (len(m), want, len(leaders), len(good)))
sys.exit(1)
PY
last=""
for i in $(seq 1 @TRIES@); do
  curl -s -m 5 http://127.0.0.1:8008/cluster > /tmp/pg-wait.json 2>/dev/null
  last=$(python3 /tmp/pg-wait.py /tmp/pg-wait.json @NODES@) && { echo "$last"; exit 0; }
  sleep 5
done
echo "$(hostname -s): the PostgreSQL cluster is not ready: $last" >&2; exit 1'
PG_WAIT=${PG_WAIT//@TRIES@/60}; PG_WAIT=${PG_WAIT//@NODES@/${#PG[@]}}
if has_stack postgres; then
  pgcsv=$(lab_csv "${PG[@]}")
  start_units "$pgcsv" "PostgreSQL: etcd" etcd.service
  stage "PostgreSQL: etcd answers ($pgcsv)"
  if [ -n "$YES" ]; then run_on "$pgcsv" "$PG_ETCD_WAIT" 300; else printf '    etcdctl endpoint health\n'; fi
  start_units "$pgcsv" "PostgreSQL: Patroni" patroni.service
  stage "PostgreSQL: one leader, every replica in sync (${PG[0]})"
  if [ -n "$YES" ]; then run_on "${PG[0]}" "$PG_WAIT" 600; else printf '    Patroni /cluster: one leader, %s members, no lag\n' "${#PG[@]}"; fi
  start_units "$pgcsv" "PostgreSQL client access (the VIP)" haproxy.service keepalived.service
fi

# 6. OpenBao. The service is enabled, so it also starts with the VM; a started node is sealed and
# manifests/bao_unseal.scala (which reads the keys from the secret store) unseals it. BAO_WAIT passes when the node
# says it is unsealed.
BAO_WAIT='export BAO_ADDR=https://$(hostname -f):8200 BAO_CACERT=/etc/ipa/ca.crt
for i in $(seq 1 @TRIES@); do
  bao status -format=json 2>/dev/null | grep -Eq "\"sealed\": *false" && { echo "BAO-STATE $(hostname -s) ok"; exit 0; }
  sleep 5
done
echo "$(hostname -s): OpenBao is sealed or does not answer" >&2; exit 1'
BAO_WAIT=${BAO_WAIT//@TRIES@/36}
if has_stack openbao; then
  baocsv=$(lab_csv "${BAO[@]}")
  start_units "$baocsv" "OpenBao" openbao.service
  stage "OpenBao: unseal ($LAB_OPENBAO_UNSEAL)"
  up=""
  if [ -n "$YES" ]; then
    up=$(answering "${BAO[@]}")
    [ -n "$up" ] || die "no OpenBao node answers"
    orphera apply "$LAB_OPENBAO_UNSEAL" --nodes "$up" </dev/null || die "$LAB_OPENBAO_UNSEAL failed"
  else
    printf '    orphera apply %s (the nodes that answer)\n' "$LAB_OPENBAO_UNSEAL"
  fi
  stage "OpenBao: every node is unsealed ($baocsv)"
  if [ -n "$YES" ]; then run_on "$up" "$BAO_WAIT" 300; else printf '    bao status: sealed false\n'; fi
fi

# 7. Slurm. SLURM_WAIT gives one line, SLURM-STATE ok, or fails naming the nodes that are not idle. A node that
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
