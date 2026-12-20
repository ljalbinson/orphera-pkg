#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Lab test of the built-in refusals for apply-access (docs/RESOURCE-LIMITS-DESIGN.md, L1) on one node, with whichever
# agent it runs (Go or Scala, 0.1.244 or later). A role that may apply users and groups (`applier`, access.yaml) but has
# not `all` may not make a root-equivalent change; a role with `all` may. The test asserts, with an operator certificate
# of role applier (made for the test, removed at the end):
#   - a user with uid 0 is refused, in the agent's words, and the user is not there afterwards;
#   - a user put in the group sudo is refused, and is not there afterwards;
#   - an ordinary user is made, and a second apply changes nothing;
#   - the same user in the group sudo is made by the default certificate (role admin, which has `all`).
# What the agent says is captured and asserted here: a refusal is not logged as an error.
#
# The users are named limtest-*; every one is removed at the end, however the test ends. The policy of access.yaml is
# left on the node (it is placed at the start, with `orphera issue-policy`).
#
# Settings, in the environment: LIMITS_TEST_NODE (default tst39: the node `applier` is limited to in access.yaml),
# LIMITS_TEST_SSH_USER (localadmin).
#
# Run from scala0, in orphera-pkg:   manifests/test_access_limits.sh
# Exit code: 0 if every assertion passes, 1 otherwise.

set -uo pipefail

cd "$(dirname "$0")/.." || exit 1

NODE="${LIMITS_TEST_NODE:-tst39}"
SSH_USER="${LIMITS_TEST_SSH_USER:-localadmin}"
OPERATOR="limtest"

PASS=0
FAIL=0
LOG="/tmp/test_access_limits.$(date +%Y%m%d-%H%M%S).log"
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

MANIFESTS="manifests/zz_limtest_root.scala manifests/zz_limtest_sudo.scala manifests/zz_limtest_ok.scala manifests/zz_limtest_sudo_admin.scala manifests/zz_limtest_remove.scala"

# The descriptions are made here, in manifests/, and removed at the end.
mk() { # <object name> <resources>
  cat > "manifests/zz_$1.scala" <<SCALA
import orphera.orchestrator.*

object zz_$1 extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List("$NODE")

  def describe(target: Node): List[ApplyResource] =
    List($2)
SCALA
}

# absent <user>: asserts nothing, removes the user as the default certificate (role admin) if it is there
cleanup() {
  mk limtest_remove 'absentUser("limtest-root"), absentUser("limtest-sudo"), absentUser("limtest-ok"), absentUser("limtest-sudo-admin")'
  env -u ORPHERA_OPERATOR orphera apply manifests/zz_limtest_remove.scala >/dev/null 2>&1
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

# as_applier <orphera arguments...>: runs orphera as the operator with role applier
as_applier() { ORPHERA_OPERATOR="$OPERATOR" orphera "$@" 2>&1; }
# as_admin <orphera arguments...>: runs orphera with the default certificate (role admin)
as_admin() { env -u ORPHERA_OPERATOR orphera "$@" 2>&1; }
# present <user>: what the node says about the user
present() { as_admin run --nodes "$NODE" --quiet sh -c "getent passwd $1 || echo absent" | grep -v '^exit=' | sed 's/^\[[a-z0-9]*\] //'; }

# ---- setup -------------------------------------------------------------------------------------------------------

log "the operator certificate ($OPERATOR, role applier, one day) and the policy on $NODE"
out=$(orphera issue-client-cert --operator "$OPERATOR" --role applier --days 1 2>&1) \
  || { log "FAIL: issue-client-cert"; printf '%s\n' "$out"; exit 1; }
out=$(orphera issue-policy --nodes "$NODE" --ssh-user "$SSH_USER" 2>&1) \
  || { log "FAIL: issue-policy on $NODE"; printf '%s\n' "$out"; exit 1; }
sleep 2
out=$(as_admin facts --nodes "$NODE") || { log "FAIL: facts on $NODE as admin"; printf '%s\n' "$out"; exit 1; }
agent=$(as_admin version --nodes "$NODE" | tr '\n' ' ')
log "the agent: $agent"
have=$(grep -o '\[[^]]*\] [0-9][0-9.]*' <<<"$agent" | head -1 | awk '{print $2}')
if [ -z "$have" ] || [ "$(printf '%s\n0.1.244\n' "$have" | sort -V | head -1)" != "0.1.244" ]; then
  log "FAIL: the agent on $NODE is '${have:-unknown}', not 0.1.244 or later: it has no refusals (orphera deploy-agent --nodes $NODE)"
  exit 1
fi
cleanup_first=$(present limtest-ok)
assert_equals "to start with, there is no limtest-ok user" "absent" "$cleanup_first"

mk limtest_root 'user("limtest-root", uid = 0, shell = "/usr/sbin/nologin")'
mk limtest_sudo 'user("limtest-sudo", groups = List("sudo"), shell = "/usr/sbin/nologin")'
mk limtest_ok 'user("limtest-ok", shell = "/usr/sbin/nologin")'
mk limtest_sudo_admin 'user("limtest-sudo-admin", groups = List("sudo"), shell = "/usr/sbin/nologin")'

# ---- refused -----------------------------------------------------------------------------------------------------

log "a user with uid 0, as the applier"
out=$(as_applier apply manifests/zz_limtest_root.scala)
assert_contains "refused, naming the role" "role 'applier' may not make this change" "$out"
assert_contains "and the reason" "creates a user with uid 0" "$out"
assert_contains "and what would allow it" "only a role with the operation all may make it" "$out"
assert_equals "the user is not there" "absent" "$(present limtest-root)"

log "a user in the group sudo, as the applier"
out=$(as_applier apply manifests/zz_limtest_sudo.scala)
assert_contains "refused, naming the role" "role 'applier' may not make this change" "$out"
assert_contains "and the reason" "in the group sudo" "$out"
assert_equals "the user is not there" "absent" "$(present limtest-sudo)"

# ---- allowed -----------------------------------------------------------------------------------------------------

log "an ordinary user, as the applier"
out=$(as_applier apply manifests/zz_limtest_ok.scala); rc=$?
assert_equals "made" "0" "$rc" "$out"
case "$(present limtest-ok)" in
  limtest-ok:*) log "PASS: the user is there"; PASS=$((PASS + 1)) ;;
  *) log "FAIL: the user is not there"; FAIL=$((FAIL + 1)) ;;
esac
out=$(as_applier apply manifests/zz_limtest_ok.scala); rc=$?
assert_equals "a second apply succeeds" "0" "$rc" "$out"
assert_contains "and changes nothing" "0 changed" "$out"

log "a user in the group sudo, as the administrator"
out=$(as_admin apply manifests/zz_limtest_sudo_admin.scala); rc=$?
assert_equals "a role with all may make it" "0" "$rc" "$out"
case "$(present limtest-sudo-admin)" in
  limtest-sudo-admin:*) log "PASS: the user is there"; PASS=$((PASS + 1)) ;;
  *) log "FAIL: the user is not there"; FAIL=$((FAIL + 1)) ;;
esac

# ---- end ---------------------------------------------------------------------------------------------------------

log "the test users are removed (as the administrator)"
cleanup
for u in limtest-ok limtest-sudo-admin; do
  assert_equals "$u is gone" "absent" "$(present "$u")"
done

finish
