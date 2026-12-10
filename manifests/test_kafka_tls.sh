#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test for TLS on the Kafka cluster (kafka_tls.scala and KAFKA_TLS=on in kafka_cluster.scala).
#
# It always starts from a PLAINTEXT cluster: it stops Kafka on the three nodes, applies kafka_cluster.scala without
# KAFKA_TLS (which writes the plain config and starts the service), then:
#   - runs kafka_tls.scala; each node has a certificate that verifies against the CA and names its host name and
#     address, and a PEM keystore owned by kafka, mode 0600, holding a PKCS#8 key (the form Kafka reads);
#   - runs kafka_tls.scala again and checks that no certificate, chain or keystore changed;
#   - switches the cluster to TLS: stops Kafka on the three nodes, applies with KAFKA_TLS=on (config written,
#     service started); a second apply with --check has nothing to change;
#   - checks that port 9092 now presents a certificate that verifies against the CA for the node's host name,
#     that a client speaking PLAINTEXT is refused, that a TLS client that does not trust the CA is refused and
#     that one that trusts it but presents no certificate is refused too (mutual TLS: ssl.client.auth=required);
#     each is captured inside the check, so a refusal never appears as an error in the log;
#   - each node certificate is good for servers and for clients (extended key usage serverAuth and clientAuth);
#   - runs the whole of test_kafka.sh against the TLS cluster (KAFKA_TLS=on): quorum, a 3-replica topic, 1000 messages,
#     one node stopped and started, a rolling restart.
# The cluster is left in TLS mode. To go back: stop Kafka on the nodes, then KAFKA_TLS=off orphera apply
# manifests/kafka_cluster.scala.
#
# Prerequisites: the cluster of test_kafka.sh (kf0-kf2 built, kafka_cluster.scala applied at least once).
#
# Run from scala0, in orphera-pkg:   manifests/test_kafka_tls.sh
# Exit code: 0 if every assertion passes, 1 otherwise.

set -uo pipefail

cd "$(dirname "$0")/.." || exit 1

NODES="kf0 kf1 kf2"
B=/opt/kafka/bin
CC=/etc/kafka/client.properties
T=/etc/kafka/tls

PASS=0
FAIL=0

LOG="/tmp/test_kafka_tls.$(date +%Y%m%d-%H%M%S).log"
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

stop_all() { for n in $NODES; do run_on "$n" "systemctl stop kafka" >/dev/null; done; }

# wait_answers <node> <config>: up to 5 minutes for the broker on that node to answer with the given client config.
wait_answers() {
  for _ in $(seq 1 60); do
    if [ "$(run_on "$1" "if timeout 20 $B/kafka-broker-api-versions.sh --bootstrap-server $1.ljalbinson.com:9092 --command-config $2 >/dev/null 2>&1; then echo yes; else echo no; fi" | tail -1)" = yes ]; then
      printf yes; return
    fi
    sleep 5
  done
  printf no
}

# fingerprints: a checksum of every TLS file on every node, one line per node and file.
fingerprints() {
  for n in $NODES; do
    run_on "$n" "cd $T && sha256sum server.crt ca.crt server-chain.crt keystore.pem | sed 's/^/$n /'"
  done
}

log "start from PLAINTEXT"
stop_all
if ! env -u KAFKA_TLS orphera apply manifests/kafka_cluster.scala; then
  log "FAIL: orphera apply manifests/kafka_cluster.scala (plaintext)"
  FAIL=$((FAIL + 1))
  finish
fi
assert_equals "the plaintext cluster answers on kf0" "yes" "$(wait_answers kf0 $CC)"

log "kafka_tls.scala"
if ! orphera cluster-playbook manifests/kafka_tls.scala; then
  log "FAIL: orphera cluster-playbook manifests/kafka_tls.scala"
  FAIL=$((FAIL + 1))
  finish
fi
first=$(fingerprints)
assert_equals "12 TLS files fingerprinted (4 files on 3 nodes)" "12" "$(printf '%s\n' "$first" | grep -c .)" "$first"

for n in $NODES; do
  fqdn="$n.ljalbinson.com"
  assert_equals "$n: the certificate verifies against the CA" "OK" \
    "$(run_on "$n" "openssl verify -CAfile $T/ca.crt $T/server.crt 2>&1 | grep -o 'OK$'" | tail -1)"
  san=$(run_on "$n" "openssl x509 -in $T/server.crt -noout -ext subjectAltName 2>&1")
  ip=$(grep -A3 "name: $n\$" inventory.yaml | grep -o 'cluster_ip: "[^"]*"' | cut -d'"' -f2)
  assert_equals "$n: the certificate names $fqdn, $n and $ip" "3" \
    "$(printf '%s\n' "$san" | grep -oE "DNS:$fqdn|DNS:$n([,[:space:]]|\$)|IP Address:$ip" | grep -c .)" "$san"
  assert_equals "$n: the certificate is good for servers and clients" "2" \
    "$(run_on "$n" "openssl x509 -in $T/server.crt -noout -ext extendedKeyUsage 2>&1 | grep -oE 'TLS Web (Server|Client) Authentication' | sort -u | grep -c ." | tail -1)"
  assert_equals "$n: the keystore is kafka's, mode 0600" "kafka:kafka 600" \
    "$(run_on "$n" "stat -c '%U:%G %a' $T/keystore.pem" | tail -1)"
  assert_equals "$n: the keystore holds a PKCS#8 key" "1" \
    "$(run_on "$n" "grep -c 'BEGIN PRIVATE KEY' $T/keystore.pem" | tail -1)"
  assert_equals "$n: the key is not readable by kafka except through the keystore" "root:root 600" \
    "$(run_on "$n" "stat -c '%U:%G %a' $T/server.key" | tail -1)"
done

if [ "$FAIL" -ne 0 ]; then
  log "stopping before the switch to TLS: a certificate is not good for clients as well as servers."
  log "The agents on the Kafka nodes need 0.1.237 or later (make -C agent-go deb; orphera deploy-agent --nodes kf0,kf1,kf2), then run this again."
  finish
fi

log "kafka_tls.scala again"
if ! orphera cluster-playbook manifests/kafka_tls.scala; then
  log "FAIL: second run of manifests/kafka_tls.scala"
  FAIL=$((FAIL + 1))
  finish
fi
assert_equals "a second run changes no certificate, chain or keystore" "$first" "$(fingerprints)"

log "switch to TLS"
stop_all
if ! KAFKA_TLS=on orphera apply manifests/kafka_cluster.scala; then
  log "FAIL: KAFKA_TLS=on orphera apply manifests/kafka_cluster.scala"
  FAIL=$((FAIL + 1))
  finish
fi
again=$(KAFKA_TLS=on orphera apply manifests/kafka_cluster.scala --check 2>&1)
assert_equals "a second apply with KAFKA_TLS=on: nothing to change on all three nodes" "1" \
  "$(printf '%s\n' "$again" | grep -c 'All 3 nodes: 0 to change')" \
  "$(printf '%s\n' "$again" | grep -vE 'unchanged')"
for n in $NODES; do
  assert_equals "$n: the TLS broker answers with /etc/kafka/client.properties" "yes" "$(wait_answers "$n" $CC)"
done

log "who is refused"
for n in $NODES; do
  fqdn="$n.ljalbinson.com"
  assert_equals "$n: port 9092 presents a certificate that verifies for $fqdn" "1" \
    "$(run_on kf0 "echo | timeout 30 openssl s_client -connect $fqdn:9092 -CAfile $T/ca.crt -verify_hostname $fqdn -verify_return_error 2>&1 | grep -c 'Verify return code: 0 (ok)'" | tail -1)"
done
run_on kf0 "printf 'security.protocol=PLAINTEXT\n' > /tmp/kafka-plain.properties; printf 'security.protocol=SSL\n' > /tmp/kafka-notrust.properties; printf 'security.protocol=SSL\nssl.truststore.type=PEM\nssl.truststore.location=$T/ca.crt\n' > /tmp/kafka-nocert.properties" >/dev/null
assert_equals "a PLAINTEXT client is refused on 9092" "refused" \
  "$(run_on kf0 "if timeout 60 $B/kafka-broker-api-versions.sh --bootstrap-server kf1.ljalbinson.com:9092 --command-config /tmp/kafka-plain.properties >/dev/null 2>&1; then echo accepted; else echo refused; fi" | tail -1)"
assert_equals "a TLS client that does not trust the CA is refused" "refused" \
  "$(run_on kf0 "if timeout 60 $B/kafka-broker-api-versions.sh --bootstrap-server kf1.ljalbinson.com:9092 --command-config /tmp/kafka-notrust.properties >/dev/null 2>&1; then echo accepted; else echo refused; fi" | tail -1)"
assert_equals "a TLS client that trusts the CA but presents no certificate is refused" "refused" \
  "$(run_on kf0 "if timeout 60 $B/kafka-broker-api-versions.sh --bootstrap-server kf1.ljalbinson.com:9092 --command-config /tmp/kafka-nocert.properties >/dev/null 2>&1; then echo accepted; else echo refused; fi" | tail -1)"
assert_equals "while the one that trusts it and presents its certificate is accepted" "accepted" \
  "$(run_on kf0 "if timeout 60 $B/kafka-broker-api-versions.sh --bootstrap-server kf1.ljalbinson.com:9092 --command-config $CC >/dev/null 2>&1; then echo accepted; else echo refused; fi" | tail -1)"
run_on kf0 "rm -f /tmp/kafka-plain.properties /tmp/kafka-notrust.properties /tmp/kafka-nocert.properties" >/dev/null

log "test_kafka.sh against the TLS cluster"
KAFKA_TLS=on manifests/test_kafka.sh
assert_equals "test_kafka.sh passes with KAFKA_TLS=on" "0" "$?"

finish
