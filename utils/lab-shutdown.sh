#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Stop the lab stacks that sit on the Lustre file system and beside it (the Slurm cluster, the Kafka cluster, the
# PostgreSQL cluster, OpenBao, FreeIPA and Lustre itself) in the order that is safe, so that a later start finds every service closed cleanly and no client
# waiting on a server that has gone.
#
# Usage:  utils/lab-shutdown.sh [--yes] [--poweroff] [--stacks slurm,kafka,lustre,postgres,ipa,openbao] [--allow-jobs]
#
#   (no option)         dry run: print the stages and do nothing
#   --yes               stop the services, stage by stage, and stop at the first stage that fails
#   --poweroff          after the services are stopped, power the VMs off (orphera shutdown). Needs --yes.
#                       The VMs stay defined and are started again with utils/lab-startup.sh --start-vms
#   --stacks LIST       which stacks to work on, comma-separated (default all six)
#   --allow-jobs        go on although Slurm has running jobs (they are lost; the default is to refuse)
#
# The order:
#   1. Slurm (it uses the file system): no running jobs; slurmd on the compute nodes; then slurmctld, slurmdbd and
#      MariaDB on the controller. munge is left running
#   2. Kafka, one node at a time, the last of LAB_KAFKA_NODES first, each waiting for the broker's controlled
#      shutdown before the next one is touched
#   3. PostgreSQL (LAB_POSTGRES_NODES): keepalived and haproxy on every node (the VIP goes away); Patroni on the
#      replicas, then on the leader, so that no failover happens on the way down; a check that no postgres process
#      is left; then etcd
#   4. OpenBao (LAB_OPENBAO_NODES), one node at a time, the last first. A stopped node is sealed when it starts again
#   5. FreeIPA (LAB_IPA_NODES): the replicas, then the server (`ipa.service`, which is `ipactl stop`)
#   6. Lustre clients: every Lustre client mount is unmounted on every node that answers (Slurm's nodes, the
#      Rocky and Ubuntu clients, and tst43, which is a client too)
#   7. Lustre targets, found by the label on the device: the OSTs, then every MDT but MDT0000, then MDT0000, then
#      the MGS. A target that will not unmount fails the stage and nothing after it is stopped
#   8. (--poweroff) the VMs: Slurm's compute nodes, then its controller, Kafka's nodes, the PostgreSQL nodes, the OpenBao nodes,
#      the FreeIPA nodes, the Lustre clients that
#      are not Slurm nodes, and the Lustre servers last
#
# A node that does not answer is skipped, with a note: it is off already. Lustre is not stopped while Slurm runs on
# the nodes that use it (use --stacks slurm,lustre). Nothing is formatted or wiped: the file system is as it was and
# utils/lab-startup.sh mounts it again. The control host (scala0) is not touched.
set -uo pipefail

YES="" POWEROFF="" ALLOW_JOBS="" STACKS=""
while [ $# -gt 0 ]; do
  case "$1" in
    --yes) YES=1; shift ;;
    --poweroff) POWEROFF=1; shift ;;
    --allow-jobs) ALLOW_JOBS=1; shift ;;
    --stacks) STACKS="${2:?--stacks needs a list}"; shift 2 ;;
    -h|--help) sed -n '2,44p' "$0"; exit 0 ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
done
[ -z "$POWEROFF" ] || [ -n "$YES" ] || { echo "--poweroff needs --yes" >&2; exit 2; }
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
SLURM_ALL=("$LAB_SLURM_CONTROLLER" "${SLURM_COMPUTE[@]}")

log() { printf '[%s] lab-shutdown: %s\n' "$(date +%H:%M:%S)" "$1"; }
die() { log "$1"; exit 1; }
stage() { if [ -n "$YES" ]; then log "== $1"; else log "stage: $1"; fi; }

# run_on <nodes> <script> [timeout]: the script runs as root on each node; any failure stops everything.
run_on() {
  local out rc
  out=$(orphera run sh -c "$2" --nodes "$1" --timeout "${3:-300}" </dev/null 2>&1); rc=$?
  printf '%s\n' "$out"
  [ $rc -eq 0 ] || die "failed on $1 (exit $rc); nothing after this stage was stopped"
}

# answering <node>...: the nodes that answer, comma-separated (empty when none does). A node that is off is skipped.
answering() {
  local n up=()
  for n in "$@"; do
    if orphera run true --nodes "$n" --timeout 20 </dev/null >/dev/null 2>&1; then up+=("$n"); else log "$n does not answer: skipped (it is off)" >&2; fi
  done
  lab_csv ${up[@]+"${up[@]}"}
}

# stop_units <nodes> <label> <unit>...: stop each unit, in order, where it exists, on the nodes that answer.
stop_units() {
  local nodes=$1 label=$2 script="" u up; shift 2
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
  # shellcheck disable=SC2046
  up=$(answering $(tr ',' ' ' <<<"$nodes"))
  [ -n "$up" ] || { log "none of $nodes answers: nothing to stop"; return 0; }
  run_on "$up" "$script" 600
}

# 1. Slurm
if has_stack slurm; then
  stage "Slurm: no running jobs ($LAB_SLURM_CONTROLLER)"
  if [ -n "$YES" ]; then
    JOBS='command -v squeue >/dev/null 2>&1 || exit 0
n=$(squeue -h -t RUNNING,COMPLETING 2>/dev/null | wc -l)
echo "$(hostname -s): $n running job(s)"
[ "$n" -eq 0 ]'
    if [ -n "$(answering "$LAB_SLURM_CONTROLLER")" ]; then
      if [ -n "$ALLOW_JOBS" ]; then
        orphera run sh -c "$JOBS" --nodes "$LAB_SLURM_CONTROLLER" --timeout 60 </dev/null 2>&1 || log "jobs are running; going on because of --allow-jobs"
      else
        run_on "$LAB_SLURM_CONTROLLER" "$JOBS" 60
      fi
    fi
  else
    printf '    squeue: no RUNNING or COMPLETING job (--allow-jobs goes on anyway)\n'
  fi
  stop_units "$(lab_csv "${SLURM_COMPUTE[@]}")" "Slurm compute nodes" slurmd.service
  stop_units "$LAB_SLURM_CONTROLLER" "Slurm controller and accounting" slurmctld.service slurmdbd.service mariadb.service
fi

# 2. Kafka, one node at a time
if has_stack kafka; then
  while read -r n; do
    stop_units "$n" "Kafka on $n" kafka.service
  done < <(lab_reverse "${KAFKA[@]}")
fi

# 3. PostgreSQL. Patroni is stopped on the replicas first and on the leader last (a node that answers /replica on
# Patroni's REST port is a running replica), so that the leader is never stopped while a replica could take over.
# Patroni stops PostgreSQL with it; a check follows. etcd goes last, as the cluster's store.
PG_REPLICAS='if systemctl is-active --quiet patroni.service && [ "$(curl -s -m 5 -o /dev/null -w "%{http_code}" http://127.0.0.1:8008/replica)" = 200 ]; then
  echo "$(hostname -s): a replica, stopping patroni.service"
  systemctl stop patroni.service || exit 1
else
  echo "$(hostname -s): not a running replica, left for the next stage"
fi'
PG_CHECK='for i in 1 2 3 4 5 6 7 8 9 10; do pgrep -x postgres >/dev/null || break; sleep 3; done
if pgrep -x postgres >/dev/null; then echo "$(hostname -s): a postgres process is still running" >&2; exit 1; fi
echo "$(hostname -s): PostgreSQL is stopped"'
if has_stack postgres; then
  pgcsv=$(lab_csv "${PG[@]}")
  stop_units "$pgcsv" "PostgreSQL client access (the VIP)" keepalived.service haproxy.service
  stage "PostgreSQL: Patroni on the replicas ($pgcsv)"
  if [ -n "$YES" ]; then
    up=$(answering "${PG[@]}")
    [ -z "$up" ] || run_on "$up" "$PG_REPLICAS" 300
  else
    printf '    patroni.service on every node that answers /replica\n'
  fi
  stop_units "$pgcsv" "PostgreSQL: Patroni on the leader" patroni.service
  stage "PostgreSQL: no postgres process is left ($pgcsv)"
  if [ -n "$YES" ]; then
    up=$(answering "${PG[@]}")
    [ -z "$up" ] || run_on "$up" "$PG_CHECK" 120
  else
    printf '    pgrep -x postgres finds nothing\n'
  fi
  stop_units "$pgcsv" "PostgreSQL: etcd" etcd.service
fi

# 4. OpenBao, one node at a time, the last first. A node that is stopped comes back sealed (utils/lab-startup.sh unseals it).
if has_stack openbao; then
  while read -r n; do
    stop_units "$n" "OpenBao on $n" openbao.service
  done < <(lab_reverse "${BAO[@]}")
fi

# 5. FreeIPA: the replicas first, the server last. ipa.service stops every IPA service (ipactl stop).
if has_stack ipa; then
  while read -r n; do
    stop_units "$n" "FreeIPA on $n" ipa.service
  done < <(lab_reverse "${IPA[@]}")
fi

# 6 and 7. Lustre
if has_stack lustre; then
  if ! has_stack slurm; then
    stage "Slurm must not be running on the nodes that use $LAB_LUSTRE_FS (${SLURM_ALL[*]})"
    if [ -n "$YES" ]; then
      up=$(answering "${SLURM_ALL[@]}")
      if [ -n "$up" ]; then
        orphera run sh -c 'for u in slurmd slurmctld; do systemctl is-active --quiet $u && { echo "$(hostname -s): $u is running" >&2; exit 1; }; done; exit 0' --nodes "$up" --timeout 60 </dev/null >/dev/null 2>&1 \
          || die "Slurm is running on ${SLURM_ALL[*]} and uses $LAB_LUSTRE_MOUNT: stop it first (--stacks slurm,lustre)"
      fi
    else
      printf '    slurmd and slurmctld are not active\n'
    fi
  fi

  stage "Lustre clients: unmount every Lustre mount (${CLIENTS[*]})"
  if [ -n "$YES" ]; then
    up=$(answering "${CLIENTS[@]}")
    [ -z "$up" ] || run_on "$up" "$LAB_UMOUNT_CLIENTS" 300
  else
    printf '    umount of every Lustre client mount (a source with an @), also on %s, which is a server too\n' "${SERVERS[0]}"
  fi

  SERVERS_UP=""
  [ -z "$YES" ] || SERVERS_UP=$(answering "${SERVERS[@]}")
  for kind in ost mdt1 mdt0 mgs; do
    case "$kind" in
      ost) what="the OSTs" ;;
      mdt1) what="every MDT but MDT0000" ;;
      mdt0) what="MDT0000" ;;
      mgs) what="the MGS" ;;
    esac
    stage "Lustre targets: $what (${SERVERS[*]})"
    if [ -z "$YES" ]; then printf '    umount of %s, found by the label on the device\n' "$what"; continue; fi
    [ -n "$SERVERS_UP" ] || { log "no Lustre server answers: nothing to unmount"; continue; }
    run_on "$SERVERS_UP" "${LAB_UMOUNT_TARGETS//@KIND@/$kind}" 600
  done
fi

if [ -z "$YES" ]; then
  log "dry run: nothing was stopped (--yes stops the services; --yes --poweroff also powers the VMs off)"
  exit 0
fi

# 5. power off
if [ -n "$POWEROFF" ]; then
  order=()
  if has_stack slurm; then
    while read -r n; do order+=("$n"); done < <(lab_reverse "${SLURM_COMPUTE[@]}")
    order+=("$LAB_SLURM_CONTROLLER")
  fi
  if has_stack kafka; then
    while read -r n; do order+=("$n"); done < <(lab_reverse "${KAFKA[@]}")
  fi
  if has_stack postgres; then
    while read -r n; do order+=("$n"); done < <(lab_reverse "${PG[@]}")
  fi
  if has_stack openbao; then
    while read -r n; do order+=("$n"); done < <(lab_reverse "${BAO[@]}")
  fi
  if has_stack ipa; then
    while read -r n; do order+=("$n"); done < <(lab_reverse "${IPA[@]}")
  fi
  if has_stack lustre; then
    for n in "${CLIENTS[@]}"; do
      lab_in "$n" "${SERVERS[@]}" "${SLURM_ALL[@]}" || order+=("$n")
    done
    while read -r n; do order+=("$n"); done < <(lab_reverse "${SERVERS[@]}")
  fi
  for n in "${order[@]}"; do
    [ -n "$(answering "$n")" ] || continue
    log "powering off $n"
    orphera shutdown --nodes "$n" --yes --delay 5 </dev/null || die "shutdown of $n failed; the nodes after it are still up"
    sleep 20
  done
  log "done: the VMs are off. Start them with utils/lab-startup.sh --yes --start-vms"
else
  log "done: the services are stopped, the VMs are still running (add --poweroff to power them off)"
fi
