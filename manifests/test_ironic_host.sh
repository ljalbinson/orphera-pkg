#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Test for phase 1 of docs/IRONIC-DESIGN.md: ironic_database.scala and ironic_host.scala on iro0.
#
# Applies the two descriptions, then checks independently of them:
#  - orphera-ironic-api and orphera-ironic-conductor are active,
#  - the API answers its root document without a password, refuses /v1/drivers without one (401) and answers it
#    with one, offers the ipmi hardware type, and lists nodes (which needs the database),
#  - JSON-RPC (8089) is not reachable from outside iro0,
#  - nginx serves boot.ipxe on 10.10.4.10:8080 and nothing on the lab address,
#  - the deploy ramdisk matches its published checksums, and each OS image of catalogues/os-images.yaml is on iro0
#    with its pinned sha256 and is served over HTTP,
#  - the iPXE binaries are in the TFTP root,
#  - dnsmasq listens for DHCP and TFTP and not for DNS, and answers only known MACs,
#  - a second run of each description changes nothing.
#
# The refusals it checks for (401 without a password, a connection refused on 8089 and on the lab address) are
# expected answers, captured and asserted here; they are not errors of the run.
#
# Prerequisites: iro0 built from config/iro0.yaml with an agent; Galera and its VIP healthy.
# Run from scala0, in orphera-pkg:   manifests/test_ironic_host.sh
# NO_APPLY=1 skips the apply runs and only checks.
# Exit code: 0 if every assertion passes, 1 otherwise.

set -uo pipefail
cd "$(dirname "$0")/.." || exit 1

NODE=iro0
LAB_IP=10.10.1.80
PROV_IP=10.10.4.10
API=6385
HTTP="http://$PROV_IP:8080"
CATALOGUE=${ORPHERA_CATALOGUES:-catalogues}/os-images.yaml

PASS=0
FAIL=0
log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$1"; }
run_on() { orphera run sh -c "$1" --nodes "${2:-$NODE}" --timeout "${RUN_TIMEOUT:-60}" 2>&1; }
pass() { log "PASS: $1"; PASS=$((PASS + 1)); }
fail() { log "FAIL: $1"; [ -z "${2:-}" ] || printf '%s\n' "$2" | sed 's/^/    /'; FAIL=$((FAIL + 1)); }
# No pipe into grep -q: it stops at the first match, printf then dies of SIGPIPE, and pipefail calls the match a failure.
assert_contains() {
  if grep -qF -- "$2" <<<"$3"; then pass "$1"; else fail "$1 (expected to find: $2)" "$3"; fi
}
assert_absent() {
  if grep -qF -- "$2" <<<"$3"; then fail "$1 (did not expect: $2)" "$3"; else pass "$1"; fi
}

DESCRIPTIONS="ironic_database.scala ironic_host.scala"
if [ -z "${NO_APPLY:-}" ]; then
  log "install"
  for d in $DESCRIPTIONS; do
    orphera apply "$d" || { log "FAIL: $d did not complete"; exit 1; }
  done
fi

# The secret is made by the first apply, so it is read after it.
PW=$(orphera secrets get ironic/api 2>/dev/null) || { log "cannot read the secret ironic/api (apply ironic_host.scala first)"; exit 1; }
# curl with the password on standard input, not on a command line where ps would show it
api() { printf 'user = "ironic:%s"\n' "$PW" | curl -s -K - -H 'X-OpenStack-Ironic-API-Version: latest' "$@"; }

for u in ironic-conductor ironic-api; do
  assert_contains "orphera-$u is active" "state=active" "$(run_on "echo state=\$(systemctl is-active orphera-$u)")"
done

# --- the API, from scala0 over the lab network
assert_contains "the API answers its root document without a password" "http=200" \
  "$(curl -s -o /dev/null -w 'http=%{http_code}' "http://$LAB_IP:$API/")"
assert_contains "the API refuses /v1/drivers without a password" "http=401" \
  "$(curl -s -o /dev/null -w 'http=%{http_code}' "http://$LAB_IP:$API/v1/drivers")"
assert_contains "the API answers /v1/drivers with the password" "http=200" \
  "$(api -o /dev/null -w 'http=%{http_code}' "http://$LAB_IP:$API/v1/drivers")"
drivers=""
for _ in $(seq 1 12); do
  drivers=$(api "http://$LAB_IP:$API/v1/drivers")
  grep -qE '"name": ?"ipmi"' <<<"$drivers" && break
  sleep 5
done
if grep -qE '"name": ?"ipmi"' <<<"$drivers"; then pass "the conductor offers the ipmi hardware type"
else fail "the conductor offers the ipmi hardware type" "$drivers"; fi
assert_contains "the API lists nodes (the database answers)" "http=200" \
  "$(api -o /dev/null -w 'http=%{http_code}' "http://$LAB_IP:$API/v1/nodes")"
assert_contains "JSON-RPC (8089) is not reachable from outside iro0" "http=000" \
  "$(curl -s -o /dev/null --connect-timeout 5 -w 'http=%{http_code}' "http://$LAB_IP:8089/" 2>/dev/null)"

# --- nginx, on iro0
OUT=$(run_on "curl -s -w '\nhttp=%{http_code}' $HTTP/boot.ipxe")
assert_contains "nginx serves boot.ipxe on the provisioning address" "http=200" "$OUT"
assert_contains "boot.ipxe is an iPXE script" "#!ipxe" "$OUT"
assert_contains "nginx serves nothing on the lab address" "http=000" \
  "$(curl -s -o /dev/null --connect-timeout 5 -w 'http=%{http_code}' "http://$LAB_IP:8080/boot.ipxe" 2>/dev/null)"

# --- the files
OUT=$(RUN_TIMEOUT=300 run_on "cd /var/lib/ironic/httpboot/ipa && for f in kernel initramfs; do [ \"\$(cut -d' ' -f1 ipa.\$f.sha256)\" = \"\$(sha256sum ipa.\$f | cut -d' ' -f1)\" ] && echo ipa.\$f=ok; done")
assert_contains "the deploy kernel matches its published checksum" "ipa.kernel=ok" "$OUT"
assert_contains "the deploy ramdisk matches its published checksum" "ipa.initramfs=ok" "$OUT"
assert_contains "the deploy kernel is served" "http=200" "$(run_on "curl -s -o /dev/null -w 'http=%{http_code}' $HTTP/ipa/ipa.kernel")"

# key, file and sha256 of each catalogue entry (the format of catalogues/os-images.yaml: two-space keys under a key)
awk '/^[A-Za-z0-9_-]+:$/ { k = substr($1, 1, length($1) - 1) } $1 == "file:" { f[k] = $2 } $1 == "sha256:" { s[k] = $2 }
     END { for (k in f) print k, f[k], s[k] }' "$CATALOGUE" | sort > /tmp/ironic-catalogue.$$
[ -s /tmp/ironic-catalogue.$$ ] || fail "catalogues/os-images.yaml lists images" "$(cat "$CATALOGUE")"
while read -r key file sum; do
  OUT=$(RUN_TIMEOUT=600 run_on "echo sum=\$(sha256sum /var/lib/ironic/httpboot/images/$file | cut -d' ' -f1); curl -s -o /dev/null -I -w 'http=%{http_code}' $HTTP/images/$file")
  assert_contains "the $key image has its pinned sha256" "sum=$sum" "$OUT"
  assert_contains "the $key image is served" "http=200" "$OUT"
done < /tmp/ironic-catalogue.$$
rm -f /tmp/ironic-catalogue.$$

OUT=$(run_on "ls /var/lib/ironic/tftpboot")
assert_contains "undionly.kpxe is in the TFTP root" "undionly.kpxe" "$OUT"
assert_contains "snponly.efi is in the TFTP root" "snponly.efi" "$OUT"

# --- dnsmasq
OUT=$(run_on "ss -Hltunp | grep dnsmasq; echo known=\$(grep -c 'dhcp-ignore=tag:!known' /etc/dnsmasq.d/ironic.conf)")
assert_contains "dnsmasq listens for DHCP" ":67 " "$OUT"
assert_contains "dnsmasq listens for TFTP" ":69 " "$OUT"
assert_absent "dnsmasq does not serve DNS" ":53 " "$OUT"
assert_contains "dnsmasq answers only known MACs" "known=1" "$OUT"

# --- a second run changes nothing
if [ -z "${NO_APPLY:-}" ]; then
  log "re-apply (idempotence)"
  for d in $DESCRIPTIONS; do
    SECOND=$(orphera apply "$d" 2>&1); RC=$?
    printf '%s\n' "$SECOND"
    [ "$RC" -eq 0 ] || fail "second run of $d failed"
    assert_contains "second run of $d changed nothing" "0 changed" "$SECOND"
  done
fi

log "passed=$PASS failed=$FAIL"
[ "$FAIL" -eq 0 ]
