#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Lab test of the database rules of a role (docs/RESOURCE-LIMITS-DESIGN.md, L4) on one Galera node, with whichever agent
# it runs (Go or Scala, 0.1.247 or later). access.yaml has the role `dblimitlab`: apply-database on tst3, with the
# databases and the users limited to dblim_*. The test makes an operator certificate of that role (for the test, removed
# at the end) and asserts:
#   - a database and a user named dblim_*, as the limited role, are made, and a second apply changes nothing;
#   - the system database mysql, and the user root, are refused with the built-in wording, and nothing is changed;
#   - a database, and a user, with another name are refused with the limit's wording, and are not made;
#   - a global-privilege user with another name is refused (Go agent: the Scala agent has no such action);
#   - the default certificate (role admin, which has all and no limits) may make a database with another name.
# What the agent says is captured and asserted: a refusal is not logged as an error.
#
# The databases and users are named dblim_* or zzdblim_*; they are removed at the end, however the test ends.
#
# Settings, in the environment: DBLIM_NODE (default tst3: the node `dblimitlab` is limited to in access.yaml), DBLIM_VIA
# (the address clients use, resolved on the node; default the node's name), DBLIM_SSH_USER (localadmin).
#
# Run from scala0, in orphera-pkg:   manifests/test_database_limits.sh
# Exit code: 0 if every assertion passes, 1 otherwise.

set -uo pipefail

cd "$(dirname "$0")/.." || exit 1

NODE="${DBLIM_NODE:-tst3}"
VIA="${DBLIM_VIA:-$NODE}"
SSH_USER="${DBLIM_SSH_USER:-localadmin}"
OPERATOR="dblimlab"

PASS=0
FAIL=0
LOG="/tmp/test_database_limits.$(date +%Y%m%d-%H%M%S).log"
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

MANIFESTS="manifests/zz_dblim_ok.scala manifests/zz_dblim_system.scala manifests/zz_dblim_root.scala manifests/zz_dblim_name.scala manifests/zz_dblim_user.scala manifests/zz_dblim_sqluser.scala manifests/zz_dblim_admin.scala manifests/zz_dblim_remove.scala"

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

cleanup() {
  mk dblim_remove 'List(
      absentSqlDatabase("remove dblim_one", List("dblim_one"), "dblim_one"),
      absentSqlDatabase("remove zzdblim_admin", List("zzdblim_admin"), "zzdblim_admin")
    )'
  env -u ORPHERA_OPERATOR orphera apply manifests/zz_dblim_remove.scala >/dev/null 2>&1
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

as_limited() { ORPHERA_OPERATOR="$OPERATOR" orphera "$@" 2>&1; }
as_admin() { env -u ORPHERA_OPERATOR orphera "$@" 2>&1; }
# on_node <command>: the node's answer to a shell command, as the administrator
on_node() { as_admin run --nodes "$NODE" --quiet sh -c "$1" | grep -v '^exit=' | sed 's/^\[[a-z0-9]*\] //'; }
# db_state <name>: yes or no, whether the database is there
db_state() { on_node "mariadb -N -e \"SELECT COUNT(*) FROM information_schema.SCHEMATA WHERE SCHEMA_NAME='$1'\"" | awk '{print ($1 > 0) ? "yes" : "no"}'; }
# sqluser_state <name>: yes or no, whether the user is there
sqluser_state() { on_node "mariadb -N -e \"SELECT COUNT(*) FROM mysql.user WHERE User='$1'\"" | awk '{print ($1 > 0) ? "yes" : "no"}'; }

# ---- setup -------------------------------------------------------------------------------------------------------

log "the operator certificate ($OPERATOR, role dblimitlab, one day) and the policy on $NODE"
out=$(orphera issue-client-cert --operator "$OPERATOR" --role dblimitlab --days 1 2>&1) \
  || { log "FAIL: issue-client-cert"; printf '%s\n' "$out"; exit 1; }
out=$(orphera issue-policy --nodes "$NODE" --ssh-user "$SSH_USER" 2>&1) \
  || { log "FAIL: issue-policy on $NODE"; printf '%s\n' "$out"; exit 1; }
sleep 2
out=$(as_admin facts --nodes "$NODE") || { log "FAIL: facts on $NODE as admin"; printf '%s\n' "$out"; exit 1; }
agent=$(as_admin version --nodes "$NODE" | tr '\n' ' ')
log "the agent: $agent"
have=$(grep -o '\[[^]]*\] [0-9][0-9.]*' <<<"$agent" | head -1 | awk '{print $2}')
if [ -z "$have" ] || [ "$(printf '%s\n0.1.247\n' "$have" | sort -V | head -1)" != "0.1.247" ]; then
  log "FAIL: the agent on $NODE is '${have:-unknown}', not 0.1.247 or later: it has no database limits (orphera deploy-agent --nodes $NODE)"
  exit 1
fi
assert_equals "to start with, there is no dblim_one database" "no" "$(db_state dblim_one)"
assert_equals "and no dblim_one user" "no" "$(sqluser_state dblim_one)"

PW='Secret("dblim-test-pw")'
mk dblim_ok "List(sqlDatabase(\"dblim_one\", List(\"dblim_one\"), \"dblim_one\", $PW, \"$VIA\"))"
mk dblim_system "List(sqlDatabase(\"system\", List(\"mysql\"), \"dblim_one\", $PW, \"$VIA\"))"
mk dblim_root "List(sqlDatabase(\"root\", List(\"dblim_one\"), \"root\", $PW, \"$VIA\"))"
mk dblim_name "List(sqlDatabase(\"name\", List(\"zzdblim_other\"), \"dblim_one\", $PW, \"$VIA\"))"
mk dblim_user "List(sqlDatabase(\"user\", List(\"dblim_one\"), \"zzdblim_bob\", $PW, \"$VIA\"))"
mk dblim_sqluser "List(sqlUser(\"exporter\", \"zzdblim_exporter\", $PW, List(\"%\"), List(\"USAGE\")))"
mk dblim_admin "List(sqlDatabase(\"admin\", List(\"zzdblim_admin\"), \"zzdblim_admin\", $PW, \"$VIA\"))"

# ---- allowed -----------------------------------------------------------------------------------------------------

log "a database and a user named dblim_*, as the limited role"
out=$(as_limited apply manifests/zz_dblim_ok.scala); rc=$?
assert_equals "made" "0" "$rc" "$out"
assert_equals "the database is there" "yes" "$(db_state dblim_one)"
assert_equals "the user is there" "yes" "$(sqluser_state dblim_one)"
out=$(as_limited apply manifests/zz_dblim_ok.scala); rc=$?
assert_equals "a second apply succeeds" "0" "$rc" "$out"
assert_contains "and changes nothing" "0 changed" "$out"

# ---- refused -----------------------------------------------------------------------------------------------------

log "the system database mysql"
out=$(as_limited apply manifests/zz_dblim_system.scala)
assert_contains "refused, in the built-in wording" "role 'dblimitlab' may not make this change: it makes or changes the system database mysql" "$out"
assert_contains "and it says who may" "only a role with the operation all may make it" "$out"

log "the user root"
out=$(as_limited apply manifests/zz_dblim_root.scala)
assert_contains "refused, in the built-in wording" "it sets the password of the database account root" "$out"

log "a database with another name"
out=$(as_limited apply manifests/zz_dblim_name.scala)
assert_contains "refused, naming the role and the limit" "role 'dblimitlab' may change only the databases dblim_*; zzdblim_other is not one of them" "$out"
assert_equals "the database is not there" "no" "$(db_state zzdblim_other)"

log "a user with another name"
out=$(as_limited apply manifests/zz_dblim_user.scala)
assert_contains "refused, naming the role and the limit" "role 'dblimitlab' may change only the database users dblim_*; zzdblim_bob is not one of them" "$out"
assert_equals "the user is not there" "no" "$(sqluser_state zzdblim_bob)"

log "a global-privilege user with another name"
out=$(as_limited apply manifests/zz_dblim_sqluser.scala)
assert_contains "refused, naming the role and the limit" "zzdblim_exporter is not one of them" "$out"
assert_equals "the user is not there" "no" "$(sqluser_state zzdblim_exporter)"

# ---- the administrator -------------------------------------------------------------------------------------------

log "the default certificate (role admin, with all) makes a database with another name"
out=$(as_admin apply manifests/zz_dblim_admin.scala); rc=$?
assert_equals "a role with all is not limited" "0" "$rc" "$out"
assert_equals "the database is there" "yes" "$(db_state zzdblim_admin)"

# ---- end ---------------------------------------------------------------------------------------------------------

log "the test databases and users are removed (as the administrator)"
cleanup
for d in dblim_one zzdblim_admin; do
  assert_equals "database $d is gone" "no" "$(db_state "$d")"
  assert_equals "user $d is gone" "no" "$(sqluser_state "$d")"
done

finish
