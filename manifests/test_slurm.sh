#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test for the Slurm cluster (slurm_cluster.scala) on lu0 (controller) and lu1-lu3 (compute).
#
# Runs `orphera apply manifests/slurm_cluster.scala`, then independent checks over `orphera run`:
#   - a second apply (--check) has nothing to change;
#   - a munge credential made on lu0 decodes on every compute node (the keys are the same);
#   - the three compute nodes come to the state idle, and the cluster is registered in the accounting database;
#   - `srun -N3 hostname` runs on all three compute nodes;
#   - a job that writes a file in /tmp on its node is accounted for (sacct lists it);
#   - the Lustre file system (SLURM_SHARED, default lfs0) is mounted on every node, and a file a job writes on lu1
#     is read by a job on lu2 and by the controller.
#
# Prerequisites: the four VMs exist with an agent (manifests/par-mk-new-and-empty.sh lu0 lu1 lu2 lu3), the secret
# store exists (`orphera secrets init`), and the nodes reach the Rocky and EPEL repositories.
#
# Run from scala0, in orphera-pkg:   manifests/test_slurm.sh
# Exit code: 0 if every assertion passes, 1 otherwise.

set -uo pipefail

cd "$(dirname "$0")/.." || exit 1

CTRL="lu0"
COMPUTE="lu1 lu2 lu3"
CLUSTER="lu"

PASS=0
FAIL=0

LOG="/tmp/test_slurm.$(date +%Y%m%d-%H%M%S).log"
exec > >(tee -a "$LOG") 2>&1

log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$1"; }

# run_on <node> <command>: --quiet, so only the command's own output comes back.
# The "[node] " prefix of each line is removed.
run_on() { orphera run sh -c "$2" --nodes "$1" --quiet 2>&1 | sed 's/^\[[a-z0-9]*\] //'; }

# value_of <KEY> <text>: the value printed as KEY=value in the output.
# Everything after the first = (a munge credential ends in = signs).
value_of() { printf '%s\n' "$2" | grep -o "$1=[^ ]*" | tail -1 | sed 's/^[^=]*=//'; }

# assert_equals <description> <want> <got> [output to show on failure]
assert_equals() {
  local desc="$1" want="$2" got="$3" context="${4:-}"
  if [ "$want" = "$got" ]; then
    log "PASS: $desc"; PASS=$((PASS + 1))
  else
    log "FAIL: $desc (expected '$want', got '$got')"
    [ -n "$context" ] && printf '%s\n' "$context" | sed 's/^/    /'
    FAIL=$((FAIL + 1))
  fi
}

finish() {
  log "passed: $PASS, failed: $FAIL"
  [ "$FAIL" -eq 0 ] || log "failures: grep -A15 FAIL $LOG"
  [ "$FAIL" -eq 0 ]
  exit $?
}

log "apply"
if ! orphera apply manifests/slurm_cluster.scala; then
  log "FAIL: orphera apply manifests/slurm_cluster.scala"
  FAIL=$((FAIL + 1))
  finish
fi

log "a second apply has nothing to change"
again=$(orphera apply manifests/slurm_cluster.scala --check 2>&1)
assert_equals "second apply: nothing to change on all four nodes" "1" \
  "$(printf '%s\n' "$again" | grep -c 'All 4 nodes: 0 to change')" \
  "$(printf '%s\n' "$again" | grep -vE 'unchanged$')"

log "munge"
cred=$(value_of CRED "$(run_on "$CTRL" 'echo CRED=$(munge -n)')")
for n in $COMPUTE; do
  out=$(run_on "$n" "echo '$cred' | unmunge | grep '^STATUS' ")
  assert_equals "a credential from $CTRL decodes on $n" "1" \
    "$(printf '%s\n' "$out" | grep -c 'STATUS: *Success')" "$out"
done

log "compute nodes idle"
idle=0
for _ in $(seq 1 24); do
  out=$(run_on "$CTRL" "sinfo -h -N -o '%N %T'")
  idle=$(printf '%s\n' "$out" | grep -cE '^lu[0-9]+ idle$')
  [ "$idle" = 3 ] && break
  sleep 5
done
assert_equals "the three compute nodes are idle" "3" "$idle" "$out"

log "accounting"
out=$(run_on "$CTRL" "sacctmgr -n -P list cluster format=cluster")
assert_equals "the cluster $CLUSTER is registered in the accounting database" "1" \
  "$(printf '%s\n' "$out" | grep -cx "$CLUSTER")" "$out"

log "a job on every compute node"
out=$(run_on "$CTRL" "srun -N3 --ntasks-per-node=1 hostname | sort | tr '\n' ' '; echo")
for n in $COMPUTE; do
  assert_equals "srun -N3 ran on $n" "1" "$(printf '%s\n' "$out" | grep -c "$n")" "$out"
done

log "the job is accounted for"
run_on "$CTRL" "srun -N1 -J orphera-test sh -c 'echo ok > /tmp/orphera-slurm-test.\$SLURMD_NODENAME'" >/dev/null
acct=0
for _ in $(seq 1 12); do
  acct=$(run_on "$CTRL" "sacct -n -X -P --starttime=now-1hours -o JobName,State | grep -c '^orphera-test|COMPLETED'")
  acct=$(printf '%s\n' "$acct" | tail -1)
  [ "${acct:-0}" -ge 1 ] 2>/dev/null && break
  sleep 5
done
assert_equals "sacct lists the completed test job" "1" "$([ "${acct:-0}" -ge 1 ] 2>/dev/null && echo 1 || echo 0)" "$acct"

for n in $COMPUTE; do run_on "$n" "rm -f /tmp/orphera-slurm-test.*" >/dev/null; done

# Shared storage: the Lustre file system is mounted on every node, and a file a job writes on one compute
# node is read by a job on another (SLURM_SHARED=none skips this).
SHARED="${SLURM_SHARED:-lfs0}"
if [ "$SHARED" != none ]; then
  log "shared storage /mnt/$SHARED"
  for n in $CTRL $COMPUTE; do
    out=$(run_on "$n" "grep -c ' /mnt/$SHARED lustre ' /proc/mounts")
    assert_equals "$n has /mnt/$SHARED mounted (Lustre)" "1" "$(printf '%s\n' "$out" | tail -1)" "$out"
  done
  dir="/mnt/$SHARED/orphera-slurm-test"
  stamp="slurm-$(date +%s)"
  run_on "$CTRL" "mkdir -p $dir && chmod 777 $dir" >/dev/null
  run_on "$CTRL" "srun -N1 -w lu1 sh -c 'echo $stamp > $dir/f'" >/dev/null
  out=$(run_on "$CTRL" "srun -N1 -w lu2 cat $dir/f")
  assert_equals "a file written by a job on lu1 is read by a job on lu2" "$stamp" "$(printf '%s\n' "$out" | tail -1)" "$out"
  out=$(run_on "$CTRL" "cat $dir/f")
  assert_equals "and by the controller" "$stamp" "$(printf '%s\n' "$out" | tail -1)" "$out"
  run_on "$CTRL" "rm -rf $dir" >/dev/null
fi
finish
