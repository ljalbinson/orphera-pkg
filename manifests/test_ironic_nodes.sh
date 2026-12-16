#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Test for phase 4 of docs/IRONIC-DESIGN.md: the machines built through Ironic by one playbook,
# ironic_nodes.scala (the ironic_node apply kind, then the agent over SSH), from their configs alone.
#
#  1. A clean start: the nodes of IRONIC_VMS (default irt0,irt1) are undeployed and removed from Ironic through
#     its API, as is the stray node of an earlier run.
#  2. A check run (ORPHERA_CHECK=true) plans the enrolment and the deploy of each, and changes nothing.
#  3. The playbook enrolls and deploys each (one after the other) and installs its agent: each is active in Ironic,
#     `orphera run` reaches it, and it has its hostname and OS.
#  4. A second run changes nothing, and finds each agent answering.
#  5. Drift: with a catalogue (ORPHERA_CATALOGUES) in which irt1's os names another image, the run reports irt1
#     as deployed with another image and leaves it alone (asserted; the run fails, as it should).
#  6. A node in Ironic that no config names (irstray, made here, never deployed) is reported and left alone; with
#     IRONIC_DELETE=yes it is removed.
#  7. Redeploy (SKIP_REDEPLOY=1 skips it, two deploys): with the other catalogue and IRONIC_REDEPLOY=yes, irt1 is
#     written with the other OS and gets its agent again; with the real catalogue and the flag, it is written back.
# The runs that fail on purpose are captured and asserted here; they are not errors of this run.
#
# Before: ironic_host.scala, kvm_ironic_vm_define.scala and DNS for the VMs, as for test_ironic_deploy.sh; iro0's
# agent 0.1.241 or later (the Go agent: `orphera deploy-agent --nodes iro0`); the Go agent package built (agent-go,
# `make deb`), which the bootstrap installs. About 45 minutes with the redeploys, 25 without.
# Run from scala0, in orphera-pkg:   manifests/test_ironic_nodes.sh
# Exit code: 0 if every assertion passes, 1 otherwise.

set -uo pipefail
cd "$(dirname "$0")/.." || exit 1
. utils/orphera-sources.sh

VMS=$(printf '%s' "${IRONIC_VMS:-irt0,irt1}" | tr ',' ' ')
VMS_CSV=$(printf '%s' "$VMS" | tr ' ' ',')
API="http://10.10.1.80:6385"
CFG=$(config_dir) || exit 1
CATALOGUE=${ORPHERA_CATALOGUES:-catalogues}/os-images.yaml
STRAY=irstray

PASS=0
FAIL=0
log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$1"; }
pass() { log "PASS: $1"; PASS=$((PASS + 1)); }
fail() { log "FAIL: $1"; [ -z "${2:-}" ] || printf '%s\n' "$2" | tail -40 | sed 's/^/    /'; FAIL=$((FAIL + 1)); }
# No pipe into grep -q: it stops at the first match, printf then dies of SIGPIPE, and pipefail calls the match a failure.
assert_contains() {
  if grep -qF -- "$2" <<<"$3"; then pass "$1"; else fail "$1 (expected to find: $2)" "$3"; fi
}
assert_absent() {
  if grep -qF -- "$2" <<<"$3"; then fail "$1 (did not expect: $2)" "$3"; else pass "$1"; fi
}

PW=$(orphera secrets get ironic/api 2>/dev/null) || { log "cannot read the secret ironic/api"; exit 1; }
api() {  # api <method> <path> [json]; the password on standard input, not on a command line
  if [ -n "${3:-}" ]; then
    printf 'user = "ironic:%s"\n' "$PW" | curl -s -K - -X "$1" -H 'X-OpenStack-Ironic-API-Version: latest' \
      -H 'Content-Type: application/json' --data-binary "$3" "$API$2"
  else
    printf 'user = "ironic:%s"\n' "$PW" | curl -s -K - -X "$1" -H 'X-OpenStack-Ironic-API-Version: latest' "$API$2"
  fi
}
json_field() { grep -o "\"$1\": *\"[^\"]*\"" | head -1 | sed 's/.*: *"\(.*\)"/\1/'; }
node_field() { api GET "/v1/nodes/$1" | json_field "$2"; }
node_code() { printf 'user = "ironic:%s"\n' "$PW" | curl -s -K - -o /dev/null -w '%{http_code}' -H 'X-OpenStack-Ironic-API-Version: latest' "$API/v1/nodes/$1"; }
wait_state() {  # wait_state <node> <state> <seconds>
  local end v=""
  end=$(( $(date +%s) + $3 ))
  while [ "$(date +%s)" -lt "$end" ]; do
    v=$(node_field "$1" provision_state)
    [ "$v" = "$2" ] && return 0
    sleep 5
  done
  echo "$v"; return 1
}
# remove_node <node>: undeployed if deployed, then maintenance and DELETE (retried while the conductor holds it).
remove_node() {
  [ "$(node_code "$1")" = 404 ] && return 0
  case "$(node_field "$1" provision_state)" in
    active | "deploy failed" | error | "wait call-back" | deploying)
      api PUT "/v1/nodes/$1/states/provision" '{"target": "deleted"}' >/dev/null
      wait_state "$1" available 900 >/dev/null ;;
  esac
  api PATCH "/v1/nodes/$1" '[{"op": "replace", "path": "/maintenance", "value": true}]' >/dev/null
  for _ in $(seq 1 36); do
    api DELETE "/v1/nodes/$1" >/dev/null
    [ "$(node_code "$1")" = 404 ] && return 0
    sleep 5
  done
  return 1
}
cfg_sub() { awk -v b="$2" -v k="$3" '$0 ~ "^  " b ":" { inb = 1; next } inb && /^  [^ ]/ { inb = 0 } inb && $1 == k ":" { gsub(/["\x27]/, "", $2); print $2; exit }' "$1"; }
cat_field() { awk -v e="$1" -v k="$2" '/^[A-Za-z0-9_-]+:$/ { cur = substr($1, 1, length($1) - 1) } cur == e && $1 == k ":" { print $2; exit }' "$CATALOGUE"; }
forget_keys() {  # the host keys of a VM, which a deploy makes anew
  local f="$CFG/$1.yaml"
  ssh-keygen -R "$1" >/dev/null 2>&1
  ssh-keygen -R "$1.$(config_value "$f" domainname)" >/dev/null 2>&1
  ssh-keygen -R "$(cfg_sub "$f" nic0 ipaddress)" >/dev/null 2>&1
}
# run_pb [VAR=value ...]: the playbook, its output in OUT (and in a numbered file under LOGS) and its exit code in RC.
LOGS=$(mktemp -d /tmp/test_ironic_nodes.XXXXXX)
RUNS=0
run_pb() {
  RUNS=$((RUNS + 1))
  OUT=$(env "$@" orphera cluster-playbook ironic_nodes.scala 2>&1)
  RC=$?
  printf '%s\n' "$OUT" >"$LOGS/run$RUNS.log"
}
# what the playbook said about the machines and their agents, for a failed check
said() { printf '%s\n' "$OUT" | grep -F '[ironic-nodes]'; }
os_id() { orphera run sh -c '. /etc/os-release; echo "id=$ID"' --nodes "$1" --timeout 30 2>&1; }

# ---- 1. a clean start
log "the playbook's output goes to $LOGS"
log "removing ${VMS_CSV} and $STRAY from Ironic, if there"
for n in $VMS $STRAY; do
  remove_node "$n" || fail "$n is removed from Ironic before the test" "$(node_field "$n" provision_state)"
  forget_keys "$n" 2>/dev/null
done

# ---- 2. a check run changes nothing
run_pb IRONIC_VMS="$VMS_CSV" ORPHERA_CHECK=true
[ "$RC" = 0 ] && pass "a check run succeeds" || fail "a check run succeeds (exit $RC)" "$OUT"
for vm in $VMS; do
  assert_contains "the check run plans enrolling $vm" "enroll $vm" "$OUT"
  assert_contains "the check run plans deploying $vm" "deploy $vm with" "$OUT"
  [ "$(node_code "$vm")" = 404 ] && pass "the check run made no node $vm" || fail "the check run made no node $vm"
done

# ---- 3. one run: enrolled, deployed, managed
log "the playbook: enrol, deploy and bootstrap $VMS_CSV (several minutes each)"
for vm in $VMS; do forget_keys "$vm"; done
t0=$(date +%s)
run_pb IRONIC_VMS="$VMS_CSV"
[ "$RC" = 0 ] && pass "the playbook enrolls, deploys and bootstraps ($(( $(date +%s) - t0 ))s)" || fail "the playbook enrolls, deploys and bootstraps (exit $RC)" "$OUT"
for vm in $VMS; do
  f="$CFG/$vm.yaml"
  os=$(config_value "$f" os)
  assert_contains "$vm got its agent" "$vm: agent installed and answering" "$(said)"
  [ "$(node_field "$vm" provision_state)" = active ] && pass "$vm is active in Ironic" || fail "$vm is active in Ironic" "$(node_field "$vm" provision_state)"
  assert_contains "$vm is deployed with its catalogue image" "$(cat_field "$os" file)" "$(node_field "$vm" image_source)"
  case "$os" in rocky*) want_id=rocky ;; noble) want_id=ubuntu ;; *) want_id=$os ;; esac
  assert_contains "$vm runs $os, through orphera run" "id=$want_id" "$(os_id "$vm")"
  assert_contains "$vm has its hostname" "$vm.$(config_value "$f" domainname)" \
    "$(orphera run hostname -f --nodes "$vm" --timeout 30 2>&1)"
done

# ---- 4. a second run changes nothing
run_pb IRONIC_VMS="$VMS_CSV"
[ "$RC" = 0 ] && pass "a second run succeeds" || fail "a second run succeeds (exit $RC)" "$OUT"
assert_contains "a second run changes nothing in Ironic" " 0 changed" "$OUT"
for vm in $VMS; do
  assert_contains "a second run finds $vm's agent answering" "$vm: its agent answers" "$(said)"
done

# ---- a catalogue in which irt1's os names the image of the other OS
OTHER=$(mktemp -d)
trap 'rm -rf "$OTHER"' EXIT
if printf '%s\n' $VMS | grep -x irt1 >/dev/null; then
  os1=$(config_value "$CFG/irt1.yaml" os)
  alt=$(awk '/^[A-Za-z0-9_-]+:$/ { print substr($1, 1, length($1) - 1) }' "$CATALOGUE" | grep -vx "$os1" | head -1)
  awk -v k="$os1" -v f="$(cat_field "$alt" file)" -v s="$(cat_field "$alt" sha256)" '
    /^[A-Za-z0-9_-]+:$/ { cur = substr($1, 1, length($1) - 1) }
    cur == k && $1 == "file:" { sub(/file:.*/, "file: " f) }
    cur == k && $1 == "sha256:" { sub(/sha256:.*/, "sha256: " s) }
    { print }' "$CATALOGUE" >"$OTHER/os-images.yaml"
  alt_file=$(cat_field "$alt" file)

  # ---- 5. drift is reported, nothing done
  before=$(node_field irt1 image_source)
  run_pb IRONIC_VMS=irt1 ORPHERA_CATALOGUES="$OTHER"
  [ "$RC" != 0 ] && pass "a drifted node fails the run (expected)" || fail "a drifted node fails the run" "$OUT"
  assert_contains "the drift is reported" "irt1 is deployed with" "$OUT"
  assert_contains "the report names the flag" "IRONIC_REDEPLOY=yes" "$OUT"
  [ "$(node_field irt1 image_source)" = "$before" ] && [ "$(node_field irt1 provision_state)" = active ] &&
    pass "the drifted node is left as it is" || fail "the drifted node is left as it is" "$(node_field irt1 image_source)"
else
  log "irt1 is not in IRONIC_VMS: the drift and redeploy checks are skipped"
fi

# ---- 6. a node no config names
first=${VMS%% *}
api POST /v1/nodes "{\"name\": \"$STRAY\", \"driver\": \"ipmi\", \"driver_info\": {\"ipmi_address\": \"127.0.0.1\", \"ipmi_port\": 1, \"ipmi_username\": \"none\", \"ipmi_password\": \"none\"}}" >/dev/null
[ "$(node_code "$STRAY")" = 200 ] || fail "the stray node $STRAY is made for the test"
run_pb IRONIC_VMS="$first"
[ "$RC" != 0 ] && pass "a node no config names fails the run (expected)" || fail "a node no config names fails the run" "$OUT"
assert_contains "the stray node is reported" "$STRAY (enroll)" "$OUT"
assert_contains "the report names the flag" "IRONIC_DELETE=yes" "$OUT"
[ "$(node_code "$STRAY")" = 200 ] && pass "the stray node is left without the flag" || fail "the stray node is left without the flag"
run_pb IRONIC_VMS="$first" IRONIC_DELETE=yes
[ "$RC" = 0 ] && pass "with IRONIC_DELETE=yes the run succeeds" || fail "with IRONIC_DELETE=yes the run succeeds (exit $RC)" "$OUT"
[ "$(node_code "$STRAY")" = 404 ] && pass "with IRONIC_DELETE=yes the stray node is removed" || fail "with IRONIC_DELETE=yes the stray node is removed"
remove_node "$STRAY" >/dev/null 2>&1

# ---- 7. redeploy with the flag, there and back
if [ -n "${alt_file:-}" ] && [ -z "${SKIP_REDEPLOY:-}" ]; then
  log "irt1 written with $alt, then back with $os1 (two deploys)"
  forget_keys irt1
  run_pb IRONIC_VMS=irt1 IRONIC_REDEPLOY=yes ORPHERA_CATALOGUES="$OTHER"
  [ "$RC" = 0 ] && pass "IRONIC_REDEPLOY=yes writes irt1 with the other image" || fail "IRONIC_REDEPLOY=yes writes irt1 with the other image (exit $RC)" "$OUT"
  assert_contains "irt1 is deployed with $alt_file" "$alt_file" "$(node_field irt1 image_source)"
  assert_contains "irt1 got its agent again" "irt1: agent installed and answering" "$(said)"
  case "$alt" in rocky*) alt_id=rocky ;; noble) alt_id=ubuntu ;; *) alt_id=$alt ;; esac
  assert_contains "irt1 now runs $alt" "id=$alt_id" "$(os_id irt1)"
  forget_keys irt1
  run_pb IRONIC_VMS=irt1 IRONIC_REDEPLOY=yes
  [ "$RC" = 0 ] && pass "IRONIC_REDEPLOY=yes writes irt1 back with its own image" || fail "IRONIC_REDEPLOY=yes writes irt1 back (exit $RC)" "$OUT"
  case "$os1" in rocky*) id1=rocky ;; noble) id1=ubuntu ;; *) id1=$os1 ;; esac
  assert_contains "irt1 runs $os1 again" "id=$id1" "$(os_id irt1)"
fi

log "passed=$PASS failed=$FAIL"
[ "$FAIL" -eq 0 ]
