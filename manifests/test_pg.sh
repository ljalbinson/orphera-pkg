#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test for the PostgreSQL cluster (pg_cluster.scala and pg_haproxy_keepalived.scala) on pg0, pg1 and pg2.
#
# Runs `orphera apply` of both descriptions, then independent checks over `orphera run`:
#   - a second apply (--check) has nothing to change on the three nodes;
#   - Patroni has one leader and two replicas, all streaming with no lag (asked of its REST API on port 8008);
#   - through the address of the cluster (the VIP) port 5000 reaches the primary and port 5001 a replica;
#   - 1000 rows written through port 5000 are on every node;
#   - a switchover to a replica: the new leader is the one named, the writes through port 5000 go to it, nothing is lost;
#   - the leader's Patroni stopped (a failover): another node takes over within a minute, writes through port 5000
#     work again, nothing is lost, and when the old leader's Patroni is started again it comes back as a replica
#     with every row;
#   - the VIP is on exactly one node; with that node's keepalived stopped it moves, and port 5000 still reaches the
#     primary; the keepalived is started again.
# The test table is dropped at the end. The cluster is left running.
#
# The database password is read from the secret store (`orphera secrets get pg/postgres`, with PG_SECRET_PREFIX in place of pg) and goes to the nodes in
# the commands of `orphera run`, as it does for other test scripts of this repository: a lab, not a model for
# production.
#
# Prerequisites: the three VMs exist with an agent (manifests/par-mk-new-and-empty.sh pg0 pg1 pg2), DNS for them,
# the secret store (`orphera secrets init`), and the nodes reach the Rocky, EPEL and PostgreSQL (PGDG) repositories
# and github.com (etcd).
#
# Settings (as for the manifests): config/pg-site.env, or the same names in the environment, which win: PG_NODES,
# PG_MAJOR, PG_VIP, PG_CLUSTER, PG_SECRET_PREFIX.
#
# Run from scala0, in orphera-pkg:   manifests/test_pg.sh
# Exit code: 0 if every assertion passes, 1 otherwise.

set -uo pipefail

cd "$(dirname "$0")/.." || exit 1

# The settings: config/pg-site.env (or the file PG_SITE names, in the config directory ORPHERA_CONFIG_DIR); a variable
# already in the environment wins over the file, as it does in the manifests.
SITE="${PG_SITE:-${ORPHERA_CONFIG_DIR:-config}/pg-site.env}"
if [ -r "$SITE" ]; then
  while IFS='=' read -r k v; do
    case "$k" in ''|'#'*|*[!A-Z0-9_]*) continue ;; esac
    v="${v%\"}"; v="${v#\"}"
    [ -n "${!k:-}" ] || export "$k=$v"
  done < "$SITE"
fi
NODES="${PG_NODES:-pg0 pg1 pg2}"
NODES="${NODES//,/ }"
MAJOR="${PG_MAJOR:-16}"
SECRET_PREFIX="${PG_SECRET_PREFIX:-pg}"
VIP="${PG_VIP:-10.10.1.63}"
PSQL="/usr/pgsql-$MAJOR/bin/psql"
PATRONI_CONF=/etc/patroni/patroni.yml
SCOPE="${PG_CLUSTER:-pgcluster}"

PASS=0
FAIL=0

LOG="/tmp/test_pg.$(date +%Y%m%d-%H%M%S).log"
exec > >(tee -a "$LOG") 2>&1

ip_of() { grep -A3 "name: $1\$" inventory.yaml | grep -o 'cluster_ip: "[^"]*"' | cut -d'"' -f2; }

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

PW=""   # read after the applies: the first apply makes the secret

# sql <node> <host> <port> <statement>: the statement run with psql on <node> against <host>:<port>, one bare value.
sql() {
  run_on "$1" "PGPASSWORD='$PW' $PSQL -h $2 -p $3 -U postgres -d postgres -tAq -c \"$4\"" | tail -1
}

# The summary of Patroni's /cluster on a node: "<leader> <replicas> ok|wait". Done by a small script sent as base64, so
# that no quoting has to survive the trip.
SUMMARY_PY=$(base64 -w0 <<'PY'
import json, sys
m = json.load(open(sys.argv[1]))["members"]
leaders = [x["name"] for x in m if x["role"] == "leader" and x.get("state") == "running"]
replicas = [x for x in m if x["role"] != "leader"]
good = [x for x in replicas if x.get("state") in ("streaming", "running") and x.get("lag", 0) == 0]
print(leaders[0] if len(leaders) == 1 else "-", len(replicas), "ok" if len(leaders) == 1 and len(good) == len(replicas) else "wait")
PY
)

# summary <node>: asks that node's Patroni.
summary() {
  run_on "$1" "curl -s -m 5 http://127.0.0.1:8008/cluster > /tmp/pg-cluster.json && echo $SUMMARY_PY | base64 -d > /tmp/pg-cluster.py && python3 /tmp/pg-cluster.py /tmp/pg-cluster.json" | tail -1
}

# wait_healthy <node> <replicas wanted>: up to 5 minutes for one leader and that many replicas, all in sync;
# prints the last summary.
wait_healthy() {
  local s=""
  for _ in $(seq 1 60); do
    s=$(summary "$1")
    case "$s" in "- "*|"") ;; *" $2 ok") break ;; esac
    sleep 5
  done
  printf '%s' "$s"
}

# leader_of <node>: the leader's name according to that node.
leader_of() { summary "$1" | cut -d' ' -f1; }

# wait_count <node> <host> <port> <want>: up to 2 minutes for the row count of the test table to be <want>.
wait_count() {
  local n=""
  for _ in $(seq 1 24); do
    n=$(sql "$1" "$2" "$3" "select count(*) from orphera_test")
    [ "$n" = "$4" ] && break
    sleep 5
  done
  printf '%s' "$n"
}

log "apply pg_cluster.scala"
if ! orphera apply manifests/pg_cluster.scala; then
  log "FAIL: orphera apply manifests/pg_cluster.scala"
  FAIL=$((FAIL + 1))
  finish
fi
log "apply pg_haproxy_keepalived.scala"
if ! orphera apply manifests/pg_haproxy_keepalived.scala; then
  log "FAIL: orphera apply manifests/pg_haproxy_keepalived.scala"
  FAIL=$((FAIL + 1))
  finish
fi

PW=$(orphera secrets get "$SECRET_PREFIX/postgres" 2>/dev/null) || {
  log "FAIL: the secret $SECRET_PREFIX/postgres is not in the secret store after the apply"
  exit 1
}

log "a second apply has nothing to change"
for f in pg_cluster pg_haproxy_keepalived; do
  again=$(orphera apply "manifests/$f.scala" --check 2>&1)
  assert_equals "a second apply of $f.scala: nothing to change on all three nodes" "1" \
    "$(printf '%s\n' "$again" | grep -c 'All 3 nodes: 0 to change')" \
    "$(printf '%s\n' "$again" | grep -vE 'unchanged')"
done

log "Patroni"
s=$(wait_healthy pg0 2)
assert_equals "Patroni: one leader, two replicas, all in sync (leader replicas state)" "ok" "$(printf '%s' "$s" | cut -d' ' -f3)" "$s"
leader=$(printf '%s' "$s" | cut -d' ' -f1)
if [ "$leader" = "-" ] || [ -z "$leader" ]; then
  log "FAIL: no leader; the rest of the test needs one"
  FAIL=$((FAIL + 1))
  finish
fi
log "the leader is $leader"
for n in $NODES; do
  assert_equals "$n: Patroni and etcd are running" "active active" \
    "$(run_on "$n" "systemctl is-active patroni etcd | tr '\n' ' ' | sed 's/ \$//'" | tail -1)"
  assert_equals "$n: etcd says the cluster is healthy" "1" \
    "$(run_on "$n" "ETCDCTL_API=3 /usr/local/bin/etcdctl --endpoints=http://127.0.0.1:2379 endpoint health 2>&1 | grep -c 'is healthy'" | tail -1)"
done

log "through the VIP"
other=$(for n in $NODES; do [ "$n" != "$leader" ] && echo "$n"; done | head -1)
assert_equals "port 5000 reaches the primary" "f" "$(sql "$other" "$VIP" 5000 "select pg_is_in_recovery()")"
assert_equals "port 5000 reaches the leader's address" "$(ip_of "$leader")" "$(sql "$other" "$VIP" 5000 "select inet_server_addr()")"
assert_equals "port 5001 reaches a replica" "t" "$(sql "$other" "$VIP" 5001 "select pg_is_in_recovery()")"

log "1000 rows"
sql "$other" "$VIP" 5000 "drop table if exists orphera_test" >/dev/null
sql "$other" "$VIP" 5000 "create table orphera_test (id int primary key, note text)" >/dev/null
sql "$other" "$VIP" 5000 "insert into orphera_test select g, 'row ' || g from generate_series(1, 1000) g" >/dev/null
assert_equals "1000 rows through port 5000" "1000" "$(sql "$other" "$VIP" 5000 "select count(*) from orphera_test")"
assert_equals "the primary streams to two replicas" "2" "$(sql "$leader" 127.0.0.1 5432 "select count(*) from pg_stat_replication")"
for n in $NODES; do
  assert_equals "$n: all 1000 rows are on the node" "1000" "$(wait_count "$n" "$(ip_of "$n")" 5432 1000)"
done

log "switchover"
candidate=$(for n in $NODES; do [ "$n" != "$leader" ] && echo "$n"; done | tail -1)
run_on "$leader" "runuser -u postgres -- patronictl -c $PATRONI_CONF switchover $SCOPE --leader $leader --candidate $candidate --force" >/dev/null
s=$(wait_healthy "$leader" 2)
assert_equals "after the switchover $candidate is the leader" "$candidate" "$(printf '%s' "$s" | cut -d' ' -f1)" "$s"
assert_equals "and the cluster is in sync again" "ok" "$(printf '%s' "$s" | cut -d' ' -f3)" "$s"
leader=$candidate
assert_equals "port 5000 reaches the new leader" "$(ip_of "$leader")" "$(sql "$leader" "$VIP" 5000 "select inet_server_addr()")"
sql "$leader" "$VIP" 5000 "insert into orphera_test select g, 'row ' || g from generate_series(1001, 1500) g" >/dev/null
for n in $NODES; do
  assert_equals "$n: 1500 rows after the switchover" "1500" "$(wait_count "$n" "$(ip_of "$n")" 5432 1500)"
done

log "failover: Patroni stopped on the leader $leader"
old=$leader
run_on "$old" "systemctl stop patroni" >/dev/null
alive=$(for n in $NODES; do [ "$n" != "$old" ] && echo "$n"; done | head -1)
new=""
for _ in $(seq 1 24); do
  new=$(leader_of "$alive")
  [ -n "$new" ] && [ "$new" != "-" ] && [ "$new" != "$old" ] && break
  sleep 5
done
assert_equals "another node took over" "yes" "$([ -n "$new" ] && [ "$new" != "-" ] && [ "$new" != "$old" ] && echo yes || echo no)" "leader: '$new'"
leader=$new
for _ in $(seq 1 12); do
  [ "$(sql "$alive" "$VIP" 5000 "select pg_is_in_recovery()")" = f ] && break
  sleep 5
done
assert_equals "port 5000 reaches the new primary" "f" "$(sql "$alive" "$VIP" 5000 "select pg_is_in_recovery()")"
sql "$alive" "$VIP" 5000 "insert into orphera_test select g, 'row ' || g from generate_series(1501, 2000) g" >/dev/null
assert_equals "no row was lost and the writes work: 2000 rows" "2000" "$(sql "$alive" "$VIP" 5000 "select count(*) from orphera_test")"

log "Patroni started again on $old"
run_on "$old" "systemctl start patroni" >/dev/null
s=$(wait_healthy "$alive" 2)
assert_equals "$old is back, as a replica, and in sync" "ok" "$(printf '%s' "$s" | cut -d' ' -f3)" "$s"
assert_equals "$old is not the leader" "yes" "$([ "$(printf '%s' "$s" | cut -d' ' -f1)" != "$old" ] && echo yes || echo no)" "$s"
assert_equals "$old holds all 2000 rows" "2000" "$(wait_count "$old" "$(ip_of "$old")" 5432 2000)"

log "the VIP"
holders=""
for n in $NODES; do
  if [ "$(run_on "$n" "ip -4 addr show | grep -c 'inet $VIP/'" | tail -1)" = 1 ]; then holders="$holders $n"; fi
done
holders=${holders# }
assert_equals "the VIP is on exactly one node" "1" "$(printf '%s\n' "$holders" | wc -w)" "$holders"
holder=${holders%% *}
if [ -n "$holder" ]; then
  run_on "$holder" "systemctl stop keepalived" >/dev/null
  moved=""
  for _ in $(seq 1 12); do
    for n in $NODES; do
      [ "$n" != "$holder" ] && [ "$(run_on "$n" "ip -4 addr show | grep -c 'inet $VIP/'" | tail -1)" = 1 ] && moved=$n
    done
    [ -n "$moved" ] && break
    sleep 3
  done
  assert_equals "with keepalived stopped on $holder the VIP moved to another node" "yes" \
    "$([ -n "$moved" ] && [ "$moved" != "$holder" ] && echo yes || echo no)" "moved to: '$moved'"
  client=$(for n in $NODES; do [ "$n" != "$holder" ] && echo "$n"; done | head -1)
  assert_equals "port 5000 still reaches the primary through the VIP" "2000" "$(sql "$client" "$VIP" 5000 "select count(*) from orphera_test")"
  run_on "$holder" "systemctl start keepalived" >/dev/null
  assert_equals "keepalived is running again on $holder" "active" "$(run_on "$holder" "systemctl is-active keepalived" | tail -1)"
fi

sql pg0 "$VIP" 5000 "drop table if exists orphera_test" >/dev/null
assert_equals "the test table is dropped" "0" "$(sql pg0 "$VIP" 5000 "select count(*) from pg_tables where tablename = 'orphera_test'")"

finish
