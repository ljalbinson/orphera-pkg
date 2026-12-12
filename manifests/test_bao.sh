#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test for the OpenBao cluster (bao_cluster.scala, bao_init.scala, bao_unseal.scala) on bao0, bao1, bao2.
#
# Runs `orphera apply` of ipa_client.scala for the three nodes, then of the three descriptions, then independent
# checks over `orphera run`:
#   - a second apply (--check) of each has nothing to change;
#   - the initialisation kept the unseal keys and the root token in the secret store (names only are looked at);
#   - every node is initialised and unsealed, there is one leader and three voters in the raft cluster;
#   - the certificate on each node is from the FreeIPA CA, tracked by certmonger and valid for the node's name;
#   - a secret written through one node is read through each of the others;
#   - the leader's service stopped (a failover): another node takes over within a minute, a write and a read work,
#     and when it is started again it is sealed, bao_unseal.scala unseals it and it is a voter again;
#   - bao_init.scala, run again, has nothing to do.
# The test secret engine is removed at the end. The cluster is left running and unsealed.
#
# The root token is read from the secret store (`orphera secrets get bao/root-token`, with BAO_SECRET_PREFIX in place of
# bao) and goes to the nodes in the commands of `orphera run`, as the passwords do in the other test scripts of this
# repository: a lab, not a model for production.
#
# Prerequisites: the three VMs exist with an agent (manifests/par-mk-new-and-empty.sh bao0 bao1 bao2), DNS for them,
# FreeIPA running (test_ipa.sh passes), the secret store, BAO_RPM_SHA256 set in config/bao-site.env, and the nodes
# reach the Rocky and EPEL repositories and github.com.
#
# Settings (as for the manifests): config/bao-site.env, or the same names in the environment, which win: BAO_NODES,
# BAO_DOMAIN, BAO_SECRET_PREFIX, BAO_KEY_THRESHOLD.
#
# Run from scala0, in orphera-pkg:   manifests/test_bao.sh
# Exit code: 0 if every assertion passes, 1 otherwise.

set -uo pipefail

cd "$(dirname "$0")/.." || exit 1

SITE="${BAO_SITE:-${ORPHERA_CONFIG_DIR:-config}/bao-site.env}"
if [ -r "$SITE" ]; then
  while IFS='=' read -r k v; do
    case "$k" in ''|'#'*|*[!A-Z0-9_]*) continue ;; esac
    v="${v%\"}"; v="${v#\"}"
    [ -n "${!k:-}" ] || export "$k=$v"
  done < "$SITE"
fi
NODES="${BAO_NODES:-bao0 bao1 bao2}"
NODES="${NODES//,/ }"
DOMAIN="${BAO_DOMAIN:-ljalbinson.com}"
PREFIX="${BAO_SECRET_PREFIX:-bao}"
THRESHOLD="${BAO_KEY_THRESHOLD:-3}"
NODE_LIST="${NODES// /,}"
BAO_ENV="BAO_ADDR=https://\$(hostname -f):8200 BAO_CACERT=/etc/ipa/ca.crt"

PASS=0
FAIL=0

LOG="/tmp/test_bao.$(date +%Y%m%d-%H%M%S).log"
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

apply() {
  log "apply $1 ${2:-}"
  if ! orphera apply "manifests/$1" ${2:+"$2" "$NODE_LIST"}; then
    log "FAIL: orphera apply manifests/$1"
    FAIL=$((FAIL + 1))
    finish
  fi
}

apply ipa_client.scala --nodes
apply bao_cluster.scala
apply bao_init.scala
apply bao_unseal.scala

log "the keys are in the secret store"
names=$(orphera secrets list 2>/dev/null)
assert_equals "the root token is kept" "1" "$(printf '%s\n' "$names" | grep -c "^$PREFIX/root-token\$")"
assert_equals "the unseal keys are kept (at least $THRESHOLD)" "yes" \
  "$([ "$(printf '%s\n' "$names" | grep -c "^$PREFIX/unseal-[0-9]*\$")" -ge "$THRESHOLD" ] && echo yes || echo no)"
TOKEN=$(orphera secrets get "$PREFIX/root-token" 2>/dev/null) || {
  log "FAIL: the secret $PREFIX/root-token cannot be read"
  exit 1
}

# unchanged <apply --check output>: yes when it says "0 to change" and never another number.
unchanged() {
  local out="$1"
  if printf '%s\n' "$out" | grep -qE '(^|[^0-9])0 to change' &&
     ! printf '%s\n' "$out" | grep -E '[0-9]+ to change' | grep -qvE '(^|[^0-9])0 to change'; then echo yes; else echo no; fi
}

log "a second apply has nothing to change"
for f in bao_cluster bao_init bao_unseal; do
  again=$(orphera apply "manifests/$f.scala" --check 2>&1)
  assert_equals "a second apply of $f.scala: nothing to change" "yes" "$(unchanged "$again")" \
    "$(printf '%s\n' "$again" | grep -vE 'unchanged')"
done

# bao_on <node> <arguments>: the bao command on that node, with the root token.
bao_on() { local n="$1"; shift; run_on "$n" "$BAO_ENV BAO_TOKEN='$TOKEN' bao $*"; }

# field <json on stdin> <python expression of d>
field() { python3 -c "import json,sys; d=json.load(sys.stdin); print($1)"; }

log "every node is initialised and unsealed"
first=${NODES%% *}
for n in $NODES; do
  st=$(run_on "$n" "$BAO_ENV bao status -format=json 2>/dev/null" | field "str(d['initialized']).lower()+' '+str(d['sealed']).lower()" 2>/dev/null)
  assert_equals "$n: initialised and not sealed" "true false" "$st"
  assert_equals "$n: the service is running" "active" "$(run_on "$n" "systemctl is-active openbao" | tail -1)"
done

peers() {  # peers <node>: "<leader> <voters>"
  bao_on "$1" "operator raft list-peers -format=json 2>/dev/null" |
    field "(([s['node_id'] for s in d['data']['config']['servers'] if s['leader']] or ['-'])[0]) + ' ' + str(len([s for s in d['data']['config']['servers'] if s['voter']]))" 2>/dev/null
}
wait_peers() {  # wait_peers <node>: up to 2 minutes for one leader and 3 voters
  local s=""
  for _ in $(seq 1 24); do
    s=$(peers "$1")
    case "$s" in "- "*|"") ;; *" 3") break ;; esac
    sleep 5
  done
  printf '%s' "$s"
}
s=$(wait_peers "$first")
leader=${s%% *}
assert_equals "raft: one leader and three voters" "3" "${s##* }" "$s"
if [ "$leader" = "-" ] || [ -z "$leader" ]; then
  log "FAIL: no leader; the rest of the test needs one"
  FAIL=$((FAIL + 1))
  finish
fi
log "the leader is $leader"

log "the certificates"
for n in $NODES; do
  assert_equals "$n: certmonger tracks the certificate" "1" \
    "$(run_on "$n" "getcert list -f /etc/pki/openbao/bao.crt | grep -c 'status: MONITORING'" | tail -1)"
  assert_equals "$n: the certificate is signed by the FreeIPA CA" "OK" \
    "$(run_on "$n" "openssl verify -CAfile /etc/ipa/ca.crt /etc/pki/openbao/bao.crt | sed 's/.*: //'" | tail -1)"
  assert_equals "$n: the certificate names the node" "1" \
    "$(run_on "$n" "openssl x509 -in /etc/pki/openbao/bao.crt -noout -ext subjectAltName | grep -c 'DNS:$n.$DOMAIN'" | tail -1)"
  assert_equals "$n: the key is not readable by others" "0" \
    "$(run_on "$n" "stat -c %a /etc/pki/openbao/bao.key | grep -c '[0-7][0-7][1-7]\$'" | tail -1)"
done

log "a secret written through one node is read through the others"
bao_on "$first" "secrets disable orphera-test" >/dev/null 2>&1
bao_on "$first" "secrets enable -path=orphera-test kv-v2" >/dev/null
bao_on "$first" "kv put -mount=orphera-test probe value=one" >/dev/null
for n in $NODES; do
  assert_equals "$n: reads the value" "one" "$(bao_on "$n" "kv get -mount=orphera-test -field=value probe" | tail -1)"
done

log "failover: the service stopped on the leader $leader"
old=$leader
run_on "$old" "systemctl stop openbao" >/dev/null
alive=$(for n in $NODES; do [ "$n" != "$old" ] && echo "$n"; done | head -1)
new=""
for _ in $(seq 1 24); do
  new=$(peers "$alive" | cut -d' ' -f1)
  [ -n "$new" ] && [ "$new" != "-" ] && [ "$new" != "$old" ] && break
  sleep 5
done
assert_equals "another node took over" "yes" "$([ -n "$new" ] && [ "$new" != "-" ] && [ "$new" != "$old" ] && echo yes || echo no)" "leader: '$new'"
bao_on "$alive" "kv put -mount=orphera-test probe value=two" >/dev/null
assert_equals "a write and a read work with one node down" "two" "$(bao_on "$alive" "kv get -mount=orphera-test -field=value probe" | tail -1)"

log "the service started again on $old"
run_on "$old" "systemctl start openbao" >/dev/null
sealed=""
for _ in $(seq 1 12); do
  sealed=$(run_on "$old" "$BAO_ENV bao status -format=json 2>/dev/null" | field "str(d['sealed']).lower()" 2>/dev/null)
  [ -n "$sealed" ] && break
  sleep 5
done
assert_equals "$old comes back sealed" "true" "$sealed"
apply bao_unseal.scala
s=$(wait_peers "$alive")
assert_equals "$old is a voter again: three voters" "3" "${s##* }" "$s"
assert_equals "$old reads the value written while it was down" "two" "$(bao_on "$old" "kv get -mount=orphera-test -field=value probe" | tail -1)"

log "the initialisation is not run again"
again=$(orphera apply manifests/bao_init.scala --check 2>&1)
assert_equals "bao_init.scala has nothing to do" "yes" "$(unchanged "$again")" \
  "$(printf '%s\n' "$again" | grep -vE 'unchanged')"

bao_on "$first" "secrets disable orphera-test" >/dev/null 2>&1
assert_equals "the test secret engine is removed" "0" \
  "$(bao_on "$first" "secrets list -format=json" | field "len([k for k in d if k=='orphera-test/'])" 2>/dev/null)"

finish
