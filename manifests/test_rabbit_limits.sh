#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Lab test of the `vhosts` and `rabbitusers` limits of a role, and of the built-in refusal of the broker's account
# `guest` (docs/RESOURCE-LIMITS-DESIGN.md, L4), on the node that runs the RabbitMQ container, with whichever agent it
# runs (Go or Scala, 0.1.249 or later). access.yaml has the role `rmqlimitlab`: apply-rabbit on tst10, with the vhosts
# and users limited to rmqlim_*. The test makes an operator certificate of that role (for the test, removed at the
# end) and asserts:
#   - the limited role makes the vhost and user rmqlim_one, and removes them, checked on the broker;
#   - it is refused, in the agent's words, a vhost or a user with another name, and the default vhost /, and
#     nothing is made;
#   - it is refused the broker's account guest, before the limits are read, and nothing is made;
#   - the default certificate (role admin, which has no limits) makes and removes zzrmqlim_other.
# What the agent says is captured and asserted: a refusal is not logged as an error. The test never sends guest
# to the broker as the administrator.
#
# The vhosts and users are named rmqlim_* or zzrmqlim_*; they are removed at the end, however the test ends.
#
# Settings, in the environment: RMQLIM_NODE (default tst10: the node `rmqlimitlab` is limited to in access.yaml; it
# must run the container rabbitmq), RMQLIM_SSH_USER (localadmin).
#
# Run from scala0, in orphera-pkg:   manifests/test_rabbit_limits.sh
# Exit code: 0 if every assertion passes, 1 otherwise.

set -uo pipefail

cd "$(dirname "$0")/.." || exit 1

NODE="${RMQLIM_NODE:-tst10}"
SSH_USER="${RMQLIM_SSH_USER:-localadmin}"
OPERATOR="rmqlimlab"

PASS=0
FAIL=0
LOG="/tmp/test_rabbit_limits.$(date +%Y%m%d-%H%M%S).log"
exec > >(tee -a "$LOG") 2>&1

log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$1"; }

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

assert_contains() {
  local desc="$1" want="$2" got="$3"
  if grep -qF -- "$want" <<<"$got"; then
    log "PASS: $desc"; PASS=$((PASS + 1))
  else
    log "FAIL: $desc (no '$want' in the output)"
    printf '%s\n' "$got" | sed 's/^/    /'
    FAIL=$((FAIL + 1))
  fi
}

MANIFESTS="manifests/zz_rmqlim_make.scala manifests/zz_rmqlim_drop.scala manifests/zz_rmqlim_vhost.scala manifests/zz_rmqlim_user.scala manifests/zz_rmqlim_default.scala manifests/zz_rmqlim_guest.scala manifests/zz_rmqlim_admin.scala manifests/zz_rmqlim_admindrop.scala"

# mk <object name> <resources>: a description for the node, in manifests/ (removed at the end)
mk() {
  cat > "manifests/zz_$1.scala" <<SCALA
import orphera.orchestrator.*

object zz_$1 extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List("$NODE")

  def describe(target: Node): List[ApplyResource] =
    $2
SCALA
}

as_limited() { ORPHERA_OPERATOR="$OPERATOR" orphera "$@" 2>&1; }
as_admin() { env -u ORPHERA_OPERATOR orphera "$@" 2>&1; }
# on_node <command>: the node's answer to a shell command, as the administrator
on_node() { as_admin run --nodes "$NODE" --quiet sh -c "$1" | grep -v '^exit=' | sed 's/^\[[a-z0-9]*\] //'; }
vhost_state() { on_node "podman exec rabbitmq rabbitmqctl -q list_vhosts | grep -qx $1 && echo yes || echo no"; }
user_state() { on_node "podman exec rabbitmq rabbitmqctl -q list_users | awk '{print \$1}' | grep -qx $1 && echo yes || echo no"; }

cleanup() {
  on_node "for v in rmqlim_one rmqlim_two zzrmqlim_other; do podman exec rabbitmq rabbitmqctl -q delete_vhost \$v >/dev/null 2>&1; done; for u in rmqlim_one zzrmqlim_other; do podman exec rabbitmq rabbitmqctl -q delete_user \$u >/dev/null 2>&1; done; true" >/dev/null 2>&1
  # shellcheck disable=SC2086
  rm -f $MANIFESTS "certs/operators/$OPERATOR.crt" "certs/operators/$OPERATOR.key"
}
trap cleanup EXIT

finish() {
  log "passed: $PASS, failed: $FAIL"
  [ "$FAIL" -eq 0 ] || log "failures: grep -A15 FAIL $LOG"
  [ "$FAIL" -eq 0 ]
  exit $?
}

# ---- setup -------------------------------------------------------------------------------------------------------

log "the operator certificate ($OPERATOR, role rmqlimitlab, one day) and the policy on $NODE"
out=$(orphera issue-client-cert --operator "$OPERATOR" --role rmqlimitlab --days 1 2>&1) \
  || { log "FAIL: issue-client-cert"; printf '%s\n' "$out"; exit 1; }
out=$(orphera issue-policy --nodes "$NODE" --ssh-user "$SSH_USER" 2>&1) \
  || { log "FAIL: issue-policy on $NODE"; printf '%s\n' "$out"; exit 1; }
sleep 2
out=$(as_admin facts --nodes "$NODE") || { log "FAIL: facts on $NODE as admin"; printf '%s\n' "$out"; exit 1; }
agent=$(as_admin version --nodes "$NODE" | tr '\n' ' ')
log "the agent: $agent"
have=$(grep -o '\[[^]]*\] [0-9][0-9.]*' <<<"$agent" | head -1 | awk '{print $2}')
if [ -z "$have" ] || [ "$(printf '%s\n0.1.249\n' "$have" | sort -V | head -1)" != "0.1.249" ]; then
  log "FAIL: the agent on $NODE is '${have:-unknown}', not 0.1.249 or later: it has no rabbit limits (orphera deploy-agent --nodes $NODE)"
  exit 1
fi
[ "$(on_node 'podman ps -q --filter name=^rabbitmq$ | grep -q . && echo yes || echo no')" = "yes" ] \
  || { log "FAIL: $NODE has no running container rabbitmq (set RMQLIM_NODE, and the node of rmqlimitlab in access.yaml)"; exit 1; }
for n in rmqlim_one rmqlim_two zzrmqlim_other; do
  assert_equals "to start with, there is no vhost $n" "no" "$(vhost_state $n)"
done
for n in rmqlim_one zzrmqlim_other; do
  assert_equals "and no user $n" "no" "$(user_state $n)"
done

mk rmqlim_make 'List(rabbitAccount("make rmqlim_one", "rmqlim_one", "rmqlim_one", Secret("rmqlim-test-pw-1")))'
mk rmqlim_drop 'List(absentRabbitAccount("remove rmqlim_one", "rmqlim_one", "rmqlim_one"))'
mk rmqlim_vhost 'List(rabbitAccount("another vhost", "zzrmqlim_other", "rmqlim_one", Secret("rmqlim-test-pw-1")))'
mk rmqlim_user 'List(rabbitAccount("another user", "rmqlim_two", "zzrmqlim_other", Secret("rmqlim-test-pw-1")))'
mk rmqlim_default 'List(rabbitAccount("the default vhost", "/", "rmqlim_one", Secret("rmqlim-test-pw-1")))'
mk rmqlim_guest 'List(rabbitAccount("guest", "rmqlim_two", "guest", Secret("rmqlim-test-pw-1")))'
mk rmqlim_admin 'List(rabbitAccount("make the other", "zzrmqlim_other", "zzrmqlim_other", Secret("rmqlim-test-pw-1")))'
mk rmqlim_admindrop 'List(absentRabbitAccount("remove the other", "zzrmqlim_other", "zzrmqlim_other"))'

# ---- allowed -----------------------------------------------------------------------------------------------------

log "a vhost and a user named rmqlim_*, as the limited role"
out=$(as_limited apply manifests/zz_rmqlim_make.scala); rc=$?
assert_equals "made" "0" "$rc" "$out"
assert_equals "the vhost is on the broker" "yes" "$(vhost_state rmqlim_one)"
assert_equals "the user is on the broker" "yes" "$(user_state rmqlim_one)"

log "the same, removed as the limited role"
out=$(as_limited apply manifests/zz_rmqlim_drop.scala); rc=$?
assert_equals "removed" "0" "$rc" "$out"
assert_equals "the vhost is gone" "no" "$(vhost_state rmqlim_one)"
assert_equals "the user is gone" "no" "$(user_state rmqlim_one)"

# ---- refused -----------------------------------------------------------------------------------------------------

log "a vhost with another name"
out=$(as_limited apply manifests/zz_rmqlim_vhost.scala)
assert_contains "refused, naming the role and the limit" "role 'rmqlimitlab' may change only the RabbitMQ vhosts rmqlim_*; zzrmqlim_other is not one of them" "$out"
assert_equals "no vhost was made" "no" "$(vhost_state zzrmqlim_other)"
assert_equals "no user was made" "no" "$(user_state rmqlim_one)"

log "a user with another name"
out=$(as_limited apply manifests/zz_rmqlim_user.scala)
assert_contains "refused, naming the role and the limit" "role 'rmqlimitlab' may change only the RabbitMQ users rmqlim_*; zzrmqlim_other is not one of them" "$out"
assert_equals "no vhost was made" "no" "$(vhost_state rmqlim_two)"
assert_equals "no user was made" "no" "$(user_state zzrmqlim_other)"

log "the default vhost"
out=$(as_limited apply manifests/zz_rmqlim_default.scala)
assert_contains "refused: no pattern matches /" "may change only the RabbitMQ vhosts rmqlim_*; / is not one of them" "$out"
assert_equals "no user was made" "no" "$(user_state rmqlim_one)"

log "the broker's account guest"
out=$(as_limited apply manifests/zz_rmqlim_guest.scala)
assert_contains "refused as a change to the broker's own account, before the limits" "may not make this change: it sets the password of the broker account guest and gives it permissions" "$out"
assert_equals "no vhost was made" "no" "$(vhost_state rmqlim_two)"

# ---- the administrator -------------------------------------------------------------------------------------------

log "the default certificate (role admin, with no limits) makes and removes a vhost and user of another name"
out=$(as_admin apply manifests/zz_rmqlim_admin.scala); rc=$?
assert_equals "a role with no limit lines is not limited" "0" "$rc" "$out"
assert_equals "the vhost is on the broker" "yes" "$(vhost_state zzrmqlim_other)"
assert_equals "the user is on the broker" "yes" "$(user_state zzrmqlim_other)"
out=$(as_admin apply manifests/zz_rmqlim_admindrop.scala); rc=$?
assert_equals "removed" "0" "$rc" "$out"
assert_equals "the vhost is gone" "no" "$(vhost_state zzrmqlim_other)"

# ---- end ---------------------------------------------------------------------------------------------------------

log "what is left of the test is removed (as the administrator)"
cleanup
assert_equals "no test vhost is left" "no" "$(vhost_state zzrmqlim_other)"

finish
