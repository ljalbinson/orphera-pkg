#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Lab test of the `limits:` of a role (docs/RESOURCE-LIMITS-DESIGN.md, L2 and L3) on one node, with whichever agent it
# runs (Go or Scala, 0.1.245 or later). access.yaml has the role `limitlab`: apply-access and apply-software on tst39,
# with users, groups and usergroups limited to limlab-*, packages to curl and units to cron.service. The test makes an
# operator certificate of that role (for the test, removed at the end) and asserts:
#   - a group and a user named limlab-*, the user in that group, are made, and a second apply changes nothing;
#   - a user with another name is refused, in the agent's words, and is not made;
#   - a user limlab-* in a group that is not limlab-* is refused, and is not made;
#   - a package that is not curl, and a unit that is not cron.service, are refused, and nothing is installed;
#   - the default certificate (role admin, which has no limits) may make a user with another name.
# What the agent says is captured and asserted: a refusal is not logged as an error. The allowed package and unit
# cases (a name that matches) are covered by the Go and Scala unit tests: here a change is needed to reach the agent,
# and the lab test does not install packages or touch units.
#
# The users and group are named limlab-*; they are removed at the end, however the test ends.
#
# Settings, in the environment: LIMLAB_NODE (default tst39: the node `limitlab` is limited to in access.yaml),
# LIMLAB_SSH_USER (localadmin).
#
# Run from scala0, in orphera-pkg:   manifests/test_name_limits.sh
# Exit code: 0 if every assertion passes, 1 otherwise.

set -uo pipefail

cd "$(dirname "$0")/.." || exit 1

NODE="${LIMLAB_NODE:-tst39}"
SSH_USER="${LIMLAB_SSH_USER:-localadmin}"
OPERATOR="limlab"

PASS=0
FAIL=0
LOG="/tmp/test_name_limits.$(date +%Y%m%d-%H%M%S).log"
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

MANIFESTS="manifests/zz_limlab_ok.scala manifests/zz_limlab_user.scala manifests/zz_limlab_group.scala manifests/zz_limlab_pkg.scala manifests/zz_limlab_unit.scala manifests/zz_limlab_admin.scala manifests/zz_limlab_remove.scala"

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
  mk limlab_remove 'val u = absentUser("limlab-ok")
    List(u, absentUser("limlab-admin"), absentGroup("limlab-grp").after(u))'
  env -u ORPHERA_OPERATOR orphera apply manifests/zz_limlab_remove.scala >/dev/null 2>&1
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
user_state() { on_node "getent passwd $1 || echo absent"; }
pkg_state() { on_node "dpkg -s $1 >/dev/null 2>&1 && echo installed || echo absent"; }

# ---- setup -------------------------------------------------------------------------------------------------------

log "the operator certificate ($OPERATOR, role limitlab, one day) and the policy on $NODE"
out=$(orphera issue-client-cert --operator "$OPERATOR" --role limitlab --days 1 2>&1) \
  || { log "FAIL: issue-client-cert"; printf '%s\n' "$out"; exit 1; }
out=$(orphera issue-policy --nodes "$NODE" --ssh-user "$SSH_USER" 2>&1) \
  || { log "FAIL: issue-policy on $NODE"; printf '%s\n' "$out"; exit 1; }
sleep 2
out=$(as_admin facts --nodes "$NODE") || { log "FAIL: facts on $NODE as admin"; printf '%s\n' "$out"; exit 1; }
agent=$(as_admin version --nodes "$NODE" | tr '\n' ' ')
log "the agent: $agent"
have=$(grep -o '\[[^]]*\] [0-9][0-9.]*' <<<"$agent" | head -1 | awk '{print $2}')
if [ -z "$have" ] || [ "$(printf '%s\n0.1.245\n' "$have" | sort -V | head -1)" != "0.1.245" ]; then
  log "FAIL: the agent on $NODE is '${have:-unknown}', not 0.1.245 or later: it has no limits (orphera deploy-agent --nodes $NODE)"
  exit 1
fi
assert_equals "to start with, there is no limlab-ok user" "absent" "$(user_state limlab-ok)"
# a package that is not installed, so that the apply needs to install it (and the agent is called)
PKG=""
for c in telnet ftp tree cowsay nmap; do
  if [ "$(pkg_state "$c")" = "absent" ]; then PKG="$c"; break; fi
done
[ -n "$PKG" ] || { log "FAIL: none of telnet, ftp, tree, cowsay or nmap is absent on $NODE; remove one"; exit 1; }
log "the package that must be refused: $PKG"

mk limlab_ok 'val g = group("limlab-grp")
    List(g, user("limlab-ok", groups = List("limlab-grp"), shell = "/usr/sbin/nologin").after(g))'
mk limlab_user 'List(user("bob-limlab", shell = "/usr/sbin/nologin"))'
mk limlab_group 'List(user("limlab-badgroup", groups = List("users"), shell = "/usr/sbin/nologin"))'
mk limlab_pkg "List(pkg(\"$PKG\"))"
mk limlab_unit 'List(service("fstrim.service", enabled = None, running = Some(true)))'
mk limlab_admin 'List(user("limlab-admin", shell = "/usr/sbin/nologin"))'

# ---- allowed -----------------------------------------------------------------------------------------------------

log "a group and a user named limlab-*, in that group, as the limited role"
out=$(as_limited apply manifests/zz_limlab_ok.scala); rc=$?
assert_equals "made" "0" "$rc" "$out"
case "$(user_state limlab-ok)" in
  limlab-ok:*) log "PASS: the user is there"; PASS=$((PASS + 1)) ;;
  *) log "FAIL: the user is not there"; FAIL=$((FAIL + 1)) ;;
esac
out=$(as_limited apply manifests/zz_limlab_ok.scala); rc=$?
assert_equals "a second apply succeeds" "0" "$rc" "$out"
assert_contains "and changes nothing" "0 changed" "$out"

# ---- refused -----------------------------------------------------------------------------------------------------

log "a user with another name"
out=$(as_limited apply manifests/zz_limlab_user.scala)
assert_contains "refused, naming the role and the limit" "role 'limitlab' may change only the users limlab-*; bob-limlab is not one of them" "$out"
assert_equals "the user is not there" "absent" "$(user_state bob-limlab)"

log "a user limlab-* in a group that is not limlab-*"
out=$(as_limited apply manifests/zz_limlab_group.scala)
assert_contains "refused, naming the group" "role 'limitlab' may give a user only the groups limlab-*; users is not one of them" "$out"
assert_equals "the user is not there" "absent" "$(user_state limlab-badgroup)"

log "a package that is not curl"
out=$(as_limited apply manifests/zz_limlab_pkg.scala)
assert_contains "refused, naming the role and the limit" "role 'limitlab' may install or remove only the packages curl; $PKG is not one of them" "$out"
assert_equals "$PKG is not installed" "absent" "$(pkg_state "$PKG")"

log "a unit that is not cron.service (fstrim.service, a one-shot that only trims the disks)"
out=$(as_limited apply manifests/zz_limlab_unit.scala)
assert_contains "refused, naming the role and the limit" "role 'limitlab' may control only the units cron.service; fstrim.service is not one of them" "$out"

# ---- the administrator -------------------------------------------------------------------------------------------

log "the default certificate (role admin, with no limits) makes a user with another name"
out=$(as_admin apply manifests/zz_limlab_admin.scala); rc=$?
assert_equals "a role with no limit lines is not limited" "0" "$rc" "$out"
case "$(user_state limlab-admin)" in
  limlab-admin:*) log "PASS: the user is there"; PASS=$((PASS + 1)) ;;
  *) log "FAIL: the user is not there"; FAIL=$((FAIL + 1)) ;;
esac

# ---- end ---------------------------------------------------------------------------------------------------------

log "the test users and the group are removed (as the administrator)"
cleanup
for u in limlab-ok limlab-admin; do
  assert_equals "$u is gone" "absent" "$(user_state "$u")"
done

finish
