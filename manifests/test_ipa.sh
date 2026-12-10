#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test for FreeIPA (ipa_server.scala, ipa_replica.scala, ipa_client.scala) on ipa0, ipa1 and the clients.
#
# Runs `orphera apply` of the three descriptions, then independent checks over `orphera run`:
#   - a second apply (--check) of each has nothing to change;
#   - the `ipa` service is active on the server and the replica and no FreeIPA service is stopped (ipactl);
#   - the administrator gets a Kerberos ticket (kinit admin) and `ipa ping` answers;
#   - `ipa server-find` knows the server and every replica;
#   - a user made on the server is seen on the replica (replication);
#   - every client resolves that user through SSSD (getent passwd, id) and a login makes the home directory;
#   - with the server's `ipa` stopped, the replica still answers and every client still resolves the user (SSSD moves
#     to the replica); the server is then started again;
#   - the user is deleted and its home directories removed at the end. The servers and clients are left in place.
#
# The administrator's password is read from the secret store (`orphera secrets get ipa/admin`, with IPA_SECRET_PREFIX
# in place of ipa) and goes to the nodes in the commands of `orphera run`, as it does for other test scripts of this
# repository: a lab, not a model for production.
#
# Prerequisites: the VMs exist with an agent (manifests/par-mk-new-and-empty.sh ipa0 ipa1), the clients are up,
# DNS has forward and reverse records for ipa0 and ipa1 (the full names, in IPA_DOMAIN), the secret store
# (`orphera secrets init`), and the servers reach the Rocky repositories.
#
# Settings (as for the manifests): config/ipa-site.env, or the same names in the environment, which win: IPA_SERVER,
# IPA_REPLICAS, IPA_CLIENTS, IPA_UBUNTU_CLIENTS, IPA_DOMAIN, IPA_SECRET_PREFIX.
#
# Run from scala0, in orphera-pkg:   manifests/test_ipa.sh
# Exit code: 0 if every assertion passes, 1 otherwise.

set -uo pipefail

cd "$(dirname "$0")/.." || exit 1

# The settings: config/ipa-site.env (or the file IPA_SITE names, in the config directory ORPHERA_CONFIG_DIR); a variable
# already in the environment wins over the file, as it does in the manifests.
SITE="${IPA_SITE:-${ORPHERA_CONFIG_DIR:-config}/ipa-site.env}"
if [ -r "$SITE" ]; then
  while IFS='=' read -r k v; do
    case "$k" in ''|'#'*|*[!A-Z0-9_]*) continue ;; esac
    v="${v%\"}"; v="${v#\"}"
    [ -n "${!k:-}" ] || export "$k=$v"
  done < "$SITE"
fi
SERVER="${IPA_SERVER:-ipa0}"
REPLICAS="${IPA_REPLICAS:-ipa1}"; REPLICAS="${REPLICAS//,/ }"
CLIENTS="${IPA_CLIENTS:-kf0} ${IPA_UBUNTU_CLIENTS:-tst49}"; CLIENTS="${CLIENTS//,/ }"
DOMAIN="${IPA_DOMAIN:-ljalbinson.com}"
SECRET_PREFIX="${IPA_SECRET_PREFIX:-ipa}"
REPLICA="${REPLICAS%% *}"
USER_NAME=ipatest

PASS=0
FAIL=0

LOG="/tmp/test_ipa.$(date +%Y%m%d-%H%M%S).log"
exec > >(tee -a "$LOG") 2>&1

log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$1"; }

# run_on <node> <command>: --quiet; the "[node] " prefix of each line and the exit line are removed.
run_on() { orphera run sh -c "$2" --nodes "$1" --quiet 2>&1 | sed 's/^\[[a-z0-9]*\] //' | grep -v '^exit=[0-9]* success='; }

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

# apply_all <manifest>: apply it; a failure ends the test.
apply_all() {
  log "apply $1"
  if ! orphera apply "manifests/$1"; then
    log "FAIL: orphera apply manifests/$1"
    FAIL=$((FAIL + 1))
    finish
  fi
}

apply_all ipa_server.scala
apply_all ipa_replica.scala
apply_all ipa_client.scala

PW=$(orphera secrets get "$SECRET_PREFIX/admin" 2>/dev/null) || {
  log "FAIL: the secret $SECRET_PREFIX/admin is not in the secret store after the apply"
  exit 1
}

# ipa_on <node> <command>: the command as the administrator (a ticket is got first), its output.
ipa_on() { run_on "$1" "echo '$PW' | kinit admin >/dev/null 2>&1; $2"; }

log "a second apply has nothing to change"
for f in ipa_server ipa_replica ipa_client; do
  again=$(orphera apply "manifests/$f.scala" --check 2>&1)
  assert_equals "a second apply of $f.scala: nothing to change" "0" \
    "$(printf '%s\n' "$again" | grep -Ec ' [1-9][0-9]* to change|would ')" \
    "$(printf '%s\n' "$again" | grep -vE 'unchanged')"
done

log "the servers"
for n in $SERVER $REPLICAS; do
  assert_equals "$n: the ipa service is active" "active" "$(run_on "$n" "systemctl is-active ipa" | tail -1)"
  assert_equals "$n: no FreeIPA service is stopped" "0" "$(run_on "$n" "ipactl status 2>&1 | grep -ci stopped" | tail -1)"
done
assert_equals "the administrator gets a ticket and ipa ping answers" "1" \
  "$(ipa_on "$SERVER" "ipa ping 2>&1 | grep -c 'IPA server version'" | tail -1)"
servers=$(ipa_on "$SERVER" "ipa server-find --pkey-only 2>&1 | grep -i 'server name'")
want_servers=$(printf '%s\n' $SERVER $REPLICAS | wc -l)
assert_equals "ipa server-find knows $want_servers servers" "$want_servers" "$(printf '%s\n' "$servers" | grep -c .)" "$servers"
for n in $SERVER $REPLICAS; do
  assert_equals "ipa server-find lists $n" "1" "$(printf '%s\n' "$servers" | grep -c "$n.$DOMAIN")" "$servers"
done

log "replication"
ipa_on "$SERVER" "ipa user-del $USER_NAME >/dev/null 2>&1; ipa user-add $USER_NAME --first=Ipa --last=Test >/dev/null 2>&1; ipa user-show $USER_NAME 2>&1 | grep -c 'User login: $USER_NAME'" >/dev/null
seen=0
for _ in $(seq 1 24); do
  seen=$(ipa_on "$REPLICA" "ipa user-show $USER_NAME 2>&1 | grep -c 'User login: $USER_NAME'" | tail -1)
  [ "$seen" = 1 ] && break
  sleep 5
done
assert_equals "a user made on $SERVER is on $REPLICA" "1" "$seen"

log "the clients"
for n in $CLIENTS; do
  got=""
  for _ in $(seq 1 18); do
    got=$(run_on "$n" "sss_cache -E >/dev/null 2>&1; getent passwd $USER_NAME | cut -d: -f1" | tail -1)
    [ "$got" = "$USER_NAME" ] && break
    sleep 5
  done
  assert_equals "$n: SSSD resolves $USER_NAME" "$USER_NAME" "$got"
  assert_equals "$n: id knows $USER_NAME" "1" "$(run_on "$n" "id $USER_NAME 2>/dev/null | grep -c 'uid='" | tail -1)"
  assert_equals "$n: a login makes the home directory" "/home/$USER_NAME" "$(run_on "$n" "su - $USER_NAME -c pwd 2>&1" | tail -1)"
done

log "the server is down: ipa stopped on $SERVER"
run_on "$SERVER" "systemctl stop ipa" >/dev/null
assert_equals "$REPLICA still answers" "1" "$(ipa_on "$REPLICA" "ipa user-show $USER_NAME 2>&1 | grep -c 'User login: $USER_NAME'" | tail -1)"
for n in $CLIENTS; do
  got=""
  for _ in $(seq 1 24); do
    got=$(run_on "$n" "sss_cache -E >/dev/null 2>&1; getent passwd $USER_NAME | cut -d: -f1" | tail -1)
    [ "$got" = "$USER_NAME" ] && break
    sleep 5
  done
  assert_equals "$n: SSSD still resolves $USER_NAME through the replica" "$USER_NAME" "$got"
done
log "ipa started again on $SERVER"
run_on "$SERVER" "systemctl start ipa" >/dev/null
assert_equals "$SERVER is back: no FreeIPA service is stopped" "0" "$(run_on "$SERVER" "ipactl status 2>&1 | grep -ci stopped" | tail -1)"
assert_equals "$SERVER answers again" "1" "$(ipa_on "$SERVER" "ipa ping 2>&1 | grep -c 'IPA server version'" | tail -1)"

log "clean up"
ipa_on "$SERVER" "ipa user-del $USER_NAME" >/dev/null
for n in $CLIENTS; do run_on "$n" "rm -rf /home/$USER_NAME; sss_cache -E >/dev/null 2>&1" >/dev/null; done
assert_equals "the test user is deleted" "0" "$(ipa_on "$SERVER" "ipa user-find $USER_NAME 2>&1 | grep -c 'User login: $USER_NAME'" | tail -1)"

finish
