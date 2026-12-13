#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test of Kerberos roles for agent calls (docs/KERBEROS-AUTHZ-DESIGN.md) on one FreeIPA client node,
# with whichever agent it runs (Go built with GOTAGS=krb, or Scala 0.1.239 or later).
#
# It puts the node on Kerberos mode `accept`, then `required`, in a temporary change to access.yaml (the file is
# put back when the test ends, however it ends), and checks, with tickets for a viewer and an administrator:
#   accept:   the viewer may read and may not run (the agent's words, asserted here, not logged as an error);
#             the administrator may run; a run with no ticket keeps the certificate's role and may run;
#             the agent's journal names the viewer (krb=<principal> groups=...) as the caller;
#   required: a run with no ticket is refused, by the orchestrator before anything is sent (it says "no ticket") and,
#             with the early check off, by the agent ("requires a Kerberos ticket"); the viewer and the administrator
#             are as in accept mode.
# The node's policy is removed at the end (every call is allowed again); the agent keeps ORPHERA_KERBEROS=on.
#
# The viewer's IPA account must be in the group orphera-viewers and the administrator's in orphera-admins
# (manifests/ipa_orphera_roles.scala makes the groups; the lab's `admin` is in orphera-admins). The administrator's
# password is read from the secret store (`orphera secrets get ipa/admin`); the viewer's is asked for, once, and
# goes to kinit only. Tickets are kept in temporary cache files (FILE:, which the orchestrator's JDK can read) that
# are removed at the end; your own ticket cache is not touched.
#
# Settings, in the environment: KRB_TEST_NODE (default bao1), KRB_TEST_REALM (LJALBINSON.COM), KRB_TEST_VIEWER
# (ktest), KRB_TEST_ADMIN (admin), KRB_TEST_ADMIN_SECRET (ipa/admin), KRB_TEST_SSH_USER (localadmin).
#
# Prerequisites: the node is an IPA client with an agent (and the control host has `kinit`); the access.yaml in this
# directory has no kerberos: section of its own (the commented example is fine).
#
# Run from scala0, in orphera-pkg:   manifests/test_kerberos.sh
# Exit code: 0 if every assertion passes, 1 otherwise.

set -uo pipefail

cd "$(dirname "$0")/.." || exit 1

NODE="${KRB_TEST_NODE:-bao1}"
REALM="${KRB_TEST_REALM:-LJALBINSON.COM}"
VIEWER="${KRB_TEST_VIEWER:-ktest}"
ADMIN="${KRB_TEST_ADMIN:-admin}"
ADMIN_SECRET="${KRB_TEST_ADMIN_SECRET:-ipa/admin}"
SSH_USER="${KRB_TEST_SSH_USER:-localadmin}"

PASS=0
FAIL=0
LOG="/tmp/test_kerberos.$(date +%Y%m%d-%H%M%S).log"
exec > >(tee -a "$LOG") 2>&1

log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$1"; }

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

# assert_contains <description> <text that must be in the output> <output>
assert_contains() {
  local desc="$1" want="$2" got="$3"
  if printf '%s\n' "$got" | grep -qF -- "$want"; then
    log "PASS: $desc"; PASS=$((PASS + 1))
  else
    log "FAIL: $desc (no '$want' in the output)"
    printf '%s\n' "$got" | sed 's/^/    /'
    FAIL=$((FAIL + 1))
  fi
}

WORK=$(mktemp -d /tmp/test_kerberos.XXXXXX)
VIEWER_CC="$WORK/viewer.cc"
ADMIN_CC="$WORK/admin.cc"
NO_CC="$WORK/none.cc"          # never made: a call with this cache has no ticket
ACCESS_BACKUP="$WORK/access.yaml.orig"
cp access.yaml "$ACCESS_BACKUP"

cleanup() {
  cp "$ACCESS_BACKUP" access.yaml
  orphera issue-policy --nodes "$NODE" --ssh-user "$SSH_USER" --remove >/dev/null 2>&1
  rm -rf "$WORK"
}
trap cleanup EXIT

finish() {
  log "passed: $PASS, failed: $FAIL"
  [ "$FAIL" -eq 0 ] || log "failures: grep -A15 FAIL $LOG"
  [ "$FAIL" -eq 0 ]
  exit $?
}

# orph <cache> <orphera arguments...>: runs orphera with the tickets in <cache> (none: no ticket is sent).
orph() {
  local cc="$1"; shift
  if [ "$cc" = "$NO_CC" ]; then
    env -u ORPHERA_KERBEROS KRB5CCNAME="FILE:$cc" orphera "$@" 2>&1
  else
    env ORPHERA_KERBEROS=1 KRB5CCNAME="FILE:$cc" orphera "$@" 2>&1
  fi
}

# The test is about what the agent says, so the orchestrator's own early check is off except where it is the subject.
agent_only() { ORPHERA_ACCESS_CHECK=off "$@"; }

# ---- setup -------------------------------------------------------------------------------------------------------

log "tickets for $VIEWER and $ADMIN (kinit, into temporary caches)"
ADMIN_PW=$(orphera secrets get "$ADMIN_SECRET" 2>/dev/null) || {
  log "FAIL: the secret $ADMIN_SECRET is not in the secret store"; exit 1; }
printf '%s\n' "$ADMIN_PW" | KRB5CCNAME="FILE:$ADMIN_CC" kinit "$ADMIN@$REALM" >/dev/null 2>&1 || {
  log "FAIL: kinit $ADMIN@$REALM"; exit 1; }
unset ADMIN_PW
printf 'Password for %s@%s: ' "$VIEWER" "$REALM" >&2
IFS= read -rs VIEWER_PW; echo >&2
printf '%s\n' "$VIEWER_PW" | KRB5CCNAME="FILE:$VIEWER_CC" kinit "$VIEWER@$REALM" >/dev/null 2>&1 || {
  log "FAIL: kinit $VIEWER@$REALM"; exit 1; }
unset VIEWER_PW

log "the node: client certificates, Kerberos checking on in the agent"
orphera issue-certs --nodes "$NODE" --client-auth --ssh-user "$SSH_USER" >/dev/null 2>&1 \
  || { log "FAIL: issue-certs on $NODE"; exit 1; }
utils/set-agent-kerberos.sh --nodes "$NODE" --realm "$REALM" >/dev/null 2>&1 \
  || { log "FAIL: set-agent-kerberos.sh on $NODE"; exit 1; }
sleep 8

# kerberos_section <mode list>: the kerberos: section for access.yaml, with $NODE in the given list (accept|required)
kerberos_section() {
  cat <<YAML

kerberos:
  realm: $REALM
  mode: "off"
  groups:
    orphera-viewers: viewer
    orphera-admins: admin
  nodes:
    $1: [$NODE]
YAML
}

# place_policy <accept|required>
place_policy() {
  { cat "$ACCESS_BACKUP"; kerberos_section "$1"; } > access.yaml
  out=$(orphera issue-policy --nodes "$NODE" --ssh-user "$SSH_USER" 2>&1) \
    || { log "FAIL: issue-policy ($1)"; printf '%s\n' "$out"; finish; }
  sleep 2
}

# ---- accept ------------------------------------------------------------------------------------------------------

log "mode accept"
place_policy accept
out=$(orph "$VIEWER_CC" facts --nodes "$NODE"); rc=$?
assert_equals "accept: the viewer may read (facts)" "0" "$rc" "$out"
out=$(agent_only orph "$VIEWER_CC" run --nodes "$NODE" true)
assert_contains "accept: the viewer may not run, in the agent's words" "role 'viewer' may not make the call ExecuteCommand" "$out"
out=$(agent_only orph "$ADMIN_CC" run --nodes "$NODE" true); rc=$?
assert_equals "accept: the administrator may run" "0" "$rc" "$out"
out=$(agent_only orph "$NO_CC" run --nodes "$NODE" true); rc=$?
assert_equals "accept: a run with no ticket keeps the certificate's role and may run" "0" "$rc" "$out"
seen=$(agent_only orph "$ADMIN_CC" run sh -c "journalctl -u orphera-agent --since '-5min' --no-pager 2>&1 | grep -c 'krb=$VIEWER@$REALM'" --nodes "$NODE" --quiet \
  | sed 's/^\[[a-z0-9]*\] //' | grep -v '^exit=[0-9]* success=' | tail -1)
case "$seen" in
  ''|*[!0-9]*|0) log "FAIL: the agent's journal has no krb=$VIEWER@$REALM line (got '$seen')"; FAIL=$((FAIL + 1)) ;;
  *) log "PASS: the agent's journal names the viewer: krb=$VIEWER@$REALM ($seen lines)"; PASS=$((PASS + 1)) ;;
esac

# ---- required ----------------------------------------------------------------------------------------------------

log "mode required"
place_policy required
out=$(orph "$NO_CC" run --nodes "$NODE" true); rc=$?
assert_equals "required: a run with no ticket is refused at once by the orchestrator" "1" "$rc" "$out"
assert_contains "required: and it says why, before any node is contacted" "no ticket" "$out"
assert_contains "required: naming the node" "$NODE" "$out"
out=$(agent_only orph "$NO_CC" run --nodes "$NODE" true)
assert_contains "required: with the early check off, the agent refuses it" "requires a Kerberos ticket" "$out"
out=$(agent_only orph "$ADMIN_CC" run --nodes "$NODE" true); rc=$?
assert_equals "required: the administrator may run" "0" "$rc" "$out"
out=$(orph "$VIEWER_CC" facts --nodes "$NODE"); rc=$?
assert_equals "required: the viewer may read" "0" "$rc" "$out"
out=$(agent_only orph "$VIEWER_CC" run --nodes "$NODE" true)
assert_contains "required: the viewer may not run" "role 'viewer' may not make the call ExecuteCommand" "$out"

# ---- end ---------------------------------------------------------------------------------------------------------

log "the node's policy is removed and access.yaml put back"
out=$(orphera issue-policy --nodes "$NODE" --ssh-user "$SSH_USER" --remove 2>&1) || { log "FAIL: removing the policy"; printf '%s\n' "$out"; }
cp "$ACCESS_BACKUP" access.yaml
out=$(orph "$NO_CC" run --nodes "$NODE" true); rc=$?
assert_equals "with no policy every call is allowed again (a run with no ticket)" "0" "$rc" "$out"

finish
