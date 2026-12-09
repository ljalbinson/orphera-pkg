#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test for the Kafka cluster (kafka_cluster.scala) on kf0, kf1 and kf2.
#
# With KAFKA_TLS=on in the environment the same checks run against the cluster in TLS mode (see test_kafka_tls.sh,
# which moves the cluster there first); the apply is then the one with KAFKA_TLS=on and the Kafka tools take
# /etc/kafka/client.properties in both modes.
#
# Runs `orphera apply manifests/kafka_cluster.scala`, then independent checks over `orphera run`:
#   - a second apply (--check) has nothing to change;
#   - the KRaft quorum has three voters, one of them the leader;
#   - a topic with 3 replicas has all three in sync for every partition;
#   - 1000 messages produced are all consumed;
#   - with one node stopped (kf1) the cluster still takes writes (min.insync.replicas=2 holds with two nodes), every
#     message is still read, and when the node is started again its partitions come back in sync;
#   - a rolling restart (kafka_rolling_restart.scala) succeeds and leaves nothing under-replicated.
# The topic is deleted at the end.
#
# Prerequisites: the three VMs exist with an agent (manifests/par-mk-new-and-empty.sh kf0 kf1 kf2), DNS for them,
# the secret store (`orphera secrets init`), and the nodes reach downloads.apache.org and the Rocky repositories.
#
# Run from scala0, in orphera-pkg:   manifests/test_kafka.sh
# Exit code: 0 if every assertion passes, 1 otherwise.

set -uo pipefail

cd "$(dirname "$0")/.." || exit 1

NODES="kf0 kf1 kf2"
B=/opt/kafka/bin
CC=/etc/kafka/client.properties
TOPIC="orphera-test"

PASS=0
FAIL=0

LOG="/tmp/test_kafka.$(date +%Y%m%d-%H%M%S).log"
exec > >(tee -a "$LOG") 2>&1

ip_of() { grep -A3 "name: $1\$" inventory.yaml | grep -o 'cluster_ip: "[^"]*"' | cut -d'"' -f2; }
BOOT="$(ip_of kf0):9092,$(ip_of kf1):9092,$(ip_of kf2):9092"
BOOT_UP="$(ip_of kf0):9092,$(ip_of kf2):9092"   # without kf1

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

# under_replicated <bootstrap>: the number of under-replicated partitions, asked on kf0.
under_replicated() {
  run_on kf0 "timeout 30 $B/kafka-topics.sh --bootstrap-server $1 --command-config $CC --describe --under-replicated-partitions 2>/dev/null | grep -c 'Partition:'" | tail -1
}

# wait_in_sync <bootstrap>: up to 2 minutes for no under-replicated partitions; prints the last count.
wait_in_sync() {
  local n=99
  for _ in $(seq 1 24); do
    n=$(under_replicated "$1")
    [ "$n" = 0 ] && break
    sleep 5
  done
  printf '%s' "$n"
}

log "apply (KAFKA_TLS=${KAFKA_TLS:-off})"
if ! orphera apply manifests/kafka_cluster.scala; then
  log "FAIL: orphera apply manifests/kafka_cluster.scala"
  FAIL=$((FAIL + 1))
  finish
fi

log "a second apply has nothing to change"
again=$(orphera apply manifests/kafka_cluster.scala --check 2>&1)
assert_equals "second apply: nothing to change on all three nodes" "1" \
  "$(printf '%s\n' "$again" | grep -c 'All 3 nodes: 0 to change')" \
  "$(printf '%s\n' "$again" | grep -vE 'unchanged')"

log "quorum"
rep=""
for _ in $(seq 1 24); do
  rep=$(run_on kf0 "timeout 30 $B/kafka-metadata-quorum.sh --bootstrap-server $BOOT --command-config $CC describe --replication 2>&1")
  [ "$(printf '%s\n' "$rep" | grep -cE '(Leader|Follower)[[:space:]]*$')" = 3 ] && break
  sleep 5
done
assert_equals "the quorum has three voters (one leader, two followers)" "3" \
  "$(printf '%s\n' "$rep" | grep -cE '(Leader|Follower)[[:space:]]*$')" "$rep"
assert_equals "and exactly one leader" "1" \
  "$(printf '%s\n' "$rep" | grep -cE 'Leader[[:space:]]*$')" "$rep"

log "a topic with 3 replicas"
run_on kf0 "$B/kafka-topics.sh --bootstrap-server $BOOT --command-config $CC --delete --topic $TOPIC >/dev/null 2>&1; sleep 3; $B/kafka-topics.sh --bootstrap-server $BOOT --command-config $CC --create --topic $TOPIC --partitions 6 --replication-factor 3" >/dev/null
assert_equals "no partition is under-replicated" "0" "$(wait_in_sync "$BOOT")"
desc=$(run_on kf0 "$B/kafka-topics.sh --bootstrap-server $BOOT --command-config $CC --describe --topic $TOPIC")
assert_equals "all 6 partitions have 3 replicas in sync" "6" \
  "$(printf '%s\n' "$desc" | grep 'Partition:' | grep -c 'Isr: [0-9],[0-9],[0-9]')" "$desc"

# consumed <node> <bootstrap> <count>: how many of the numbers 1..N the consumer printed (other lines, such as a tool's
# own messages, are not counted). The output stays in /tmp/kafka-consumed.txt on the node; odd_lines shows the lines
# that are not a number, and numbers seen twice.
consumed() { run_on "$1" "timeout 60 $B/kafka-console-consumer.sh --bootstrap-server $2 --consumer.config $CC --topic $TOPIC --from-beginning --max-messages $3 --timeout-ms 30000 2>/dev/null > /tmp/kafka-consumed.txt; grep -cE '^[0-9]+\$' /tmp/kafka-consumed.txt" | tail -1; }
odd_lines() { run_on "$1" "grep -vE '^[0-9]+\$' /tmp/kafka-consumed.txt | head -3; grep -E '^[0-9]+\$' /tmp/kafka-consumed.txt | sort | uniq -d | head -3"; }

log "1000 messages out and in"
run_on kf0 "seq 1 1000 | $B/kafka-console-producer.sh --bootstrap-server $BOOT --producer.config $CC --topic $TOPIC >/dev/null 2>&1; echo done" >/dev/null
got=$(consumed kf2 "$BOOT" 1000)
assert_equals "1000 messages consumed (on kf2)" "1000" "$got" "$(odd_lines kf2)"

log "kf1 stopped"
run_on kf1 "systemctl stop kafka" >/dev/null
run_on kf0 "seq 1001 1500 | $B/kafka-console-producer.sh --bootstrap-server $BOOT_UP --producer.config $CC --topic $TOPIC >/dev/null 2>&1; echo done" >/dev/null
got=$(consumed kf2 "$BOOT_UP" 1500)
assert_equals "with kf1 down, all 1500 messages are consumed" "1500" "$got" "$(odd_lines kf2)"

log "kf1 started again"
run_on kf1 "systemctl start kafka" >/dev/null
assert_equals "after kf1 is back, no partition is under-replicated" "0" "$(wait_in_sync "$BOOT")"
got=$(consumed kf1 "$BOOT" 1500)
assert_equals "and all 1500 messages are still there" "1500" "$got" "$(odd_lines kf1)"

log "rolling restart"
roll=$(orphera playbook manifests/kafka_rolling_restart.scala 2>&1)
rc=$?
assert_equals "kafka_rolling_restart.scala succeeds" "0" "$rc" "$(printf '%s\n' "$roll" | tail -15)"
assert_equals "after it, no partition is under-replicated" "0" "$(wait_in_sync "$BOOT")"

run_on kf0 "$B/kafka-topics.sh --bootstrap-server $BOOT --command-config $CC --delete --topic $TOPIC" >/dev/null
finish
