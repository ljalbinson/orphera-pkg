#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Shut down the whole lab, in the one order that is safe: the machines that use the lab Ceph cluster, then the
# prod OpenStack cloud and the Ceph cluster, then the lab stacks, then every VM that is still running. Run it from
# scala0, in orphera-pkg. The individual scripts do the work and keep their own safety checks; this one only runs
# them in sequence and stops at the first that fails.
#
# Usage:  utils/shutdown-all.sh [--yes] [--keep-ceph] [--allow-instances] [--allow-jobs] [--wait SECONDS]
#
#   (no option)         dry run: print the stages, the commands, and the VMs the two stop-vm stages would take
#   --yes               run the stages
#   --keep-ceph         leave the Ceph cluster running (prod-shutdown.sh without --ceph); the Ceph VMs are then also
#                       left out of the last sweep
#   --allow-instances   pass to prod-shutdown.sh: go on although a compute node runs guests (they are killed)
#   --allow-jobs        pass to lab-shutdown.sh: go on although Slurm has running jobs (they are lost)
#   --wait SECONDS      how long each VM may take to shut down in the two stop-vm stages (default 300)
#
# The stages:
#   1. the VMs that use the lab Ceph cluster: the Kubernetes VMs (group k8s) and the lab OpenStack (group openstack),
#      stopped gracefully, 10 at a time (utils/stop-vm.sh)
#   2. utils/prod-shutdown.sh --yes --poweroff --ceph: the prod cloud's services and VMs, then Ceph (its file systems
#      set down, the flags set, ceph.target stopped, the admin node last) and the Ceph VMs
#   3. utils/lab-shutdown.sh --yes --poweroff: Slurm, Kafka, PostgreSQL, OpenBao, FreeIPA and Lustre
#   4. every VM of the inventory group `all` that is still running, gracefully, 10 at a time (utils/stop-vm.sh). A VM
#      that is already off is left alone. No --force: if some do not stop, the stage fails and names them
#   5. a report: the VMs libvirt still lists as running
#
# The machine the script runs on is never stopped: it is left out of stages 1 and 4 when it is a member of those
# groups (scala0 is in neither; tst15 is in `all`). The physical hypervisors are not touched.
#
# Start again with the reverse (each script's own dry run first):
#   utils/lab-startup.sh --yes --start-vms
#   utils/prod-startup.sh --yes --start-vms      # starts the Ceph VMs, waits for Ceph and clears the flags
# The VMs the last stage stopped that no startup script starts (the lab OpenStack, Kubernetes, caches, runners) are
# started with utils/vmctl.sh start --node-groups <group>.
set -uo pipefail

YES="" KEEP_CEPH="" ALLOW_INSTANCES="" ALLOW_JOBS="" WAIT=300
while [ $# -gt 0 ]; do
  case "$1" in
    --yes) YES=1; shift ;;
    --keep-ceph) KEEP_CEPH=1; shift ;;
    --allow-instances) ALLOW_INSTANCES=1; shift ;;
    --allow-jobs) ALLOW_JOBS=1; shift ;;
    --wait) WAIT=${2:-}; [[ $WAIT =~ ^[0-9]+$ ]] || { echo "--wait needs a number of seconds" >&2; exit 2; }; shift 2 ;;
    -h|--help) sed -n '2,/^set -uo/p' "$0" | sed '$d'; exit 0 ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
done

UTILS=${SHUTDOWN_UTILS:-$(cd "$(dirname "$0")" && pwd)}
cd "$(dirname "$0")/.." || exit 1
SELF=${SHUTDOWN_SELF:-$(hostname -s)}

log() { printf '[%s] shutdown-all: %s\n' "$(date +%H:%M:%S)" "$1"; }
die() { log "$1"; exit 1; }

# members <groups>: the VMs of those inventory groups, one per line
members() { orphera nodes --node-groups "$1" 2>/dev/null; }

# stop_stage <title> <groups> [<extra VMs to leave out, comma-separated>]: stop-vm.sh on those groups, less the
# machine this runs on and the extra ones
stop_stage() {
  local title=$1 groups=$2 extra=${3:-} list skip=""
  local args=(--parallel 10 --wait "$WAIT" --node-groups "$groups")
  list=$(members "$groups") || list=""
  if grep -qx "$SELF" <<<"$list"; then
    skip=$SELF
    log "$SELF is a member of $groups: it is left out"
  fi
  [ -z "$extra" ] || skip=${skip:+$skip,}$extra
  [ -z "$skip" ] || args+=(--exclude-nodes "$skip")
  if [ -z "$YES" ]; then
    log "stage: $title"
    printf '    utils/stop-vm.sh %s\n' "${args[*]}"
    printf '    VMs: %s\n' "$(grep -vxF -f <(tr ',' '\n' <<<"$skip") <<<"$list" | tr '\n' ' ')"
    return 0
  fi
  log "== $title"
  "$UTILS/stop-vm.sh" "${args[@]}" || die "stage failed: $title. Look at which VMs are still running (utils/vmctl.sh list); add --force to stop-vm.sh for those alone. Nothing after this stage was run"
}

# script_stage <title> <script> <args...>
script_stage() {
  local title=$1 script=$2; shift 2
  if [ -z "$YES" ]; then
    log "stage: $title"
    printf '    utils/%s %s   (its own dry run: utils/%s%s)\n' "$script" "$*" "$script" "$([ "$script" = prod-shutdown.sh ] && [ -z "$KEEP_CEPH" ] && echo ' --ceph')"
    return 0
  fi
  log "== $title"
  "$UTILS/$script" "$@" || die "stage failed: $title. Nothing after this stage was run; the script above says what it stopped"
}

prod_args=(--yes --poweroff)
[ -n "$KEEP_CEPH" ] || prod_args+=(--ceph)
[ -z "$ALLOW_INSTANCES" ] || prod_args+=(--allow-instances)
lab_args=(--yes --poweroff)
[ -z "$ALLOW_JOBS" ] || lab_args+=(--allow-jobs)

# With --keep-ceph the Ceph VMs are left out of the last sweep too.
sweep_extra=""
if [ -n "$KEEP_CEPH" ]; then sweep_extra=$(members ceph | tr '\n' ',' | sed 's/,$//'); prod_title="the prod cloud (Ceph stays up)"; else prod_title="the prod cloud and the Ceph cluster"; fi

stop_stage "the VMs that use the lab Ceph cluster (Kubernetes, lab OpenStack)" "k8s,openstack"
script_stage "$prod_title" prod-shutdown.sh "${prod_args[@]}"
script_stage "the lab stacks (Slurm, Kafka, PostgreSQL, OpenBao, FreeIPA, Lustre)" lab-shutdown.sh "${lab_args[@]}"
stop_stage "every VM still running" "all" "$sweep_extra"

if [ -z "$YES" ]; then
  log "stage: report: the VMs libvirt still lists as running (utils/vmctl.sh list)"
  log "dry run: nothing was stopped (--yes runs the stages)"
  exit 0
fi
log "== report: VMs still running"
left=$("$UTILS/vmctl.sh" list 2>&1 | grep -w running)
if [ -n "$left" ]; then
  printf '%s\n' "$left"
  log "done, but $(grep -c . <<<"$left") VM(s) are still running (listed above; the hypervisors and $SELF are expected)"
else
  log "done: no VM is running"
fi
