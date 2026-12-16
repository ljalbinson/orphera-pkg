#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Test for phase 3 of docs/IRONIC-DESIGN.md: the VMs defined in phase 2 deployed by Ironic, through its REST API (by
# hand, as for phase 2; phase 4 replaces this with the ironic_node apply kind).
#
# Applies ironic_host.scala (which writes the VMs' pxe MACs for dnsmasq), then for each VM (IRONIC_VMS, default
# irt0,irt1):
#  - dnsmasq lists its pxe MAC;
#  - it is enrolled and available (made so if it is not: a deployed node is undeployed first);
#  - a deploy with a wrong image checksum fails, and Ironic says why (asserted; SKIP_BAD_CHECKSUM=1 skips it, it
#    costs a ramdisk boot);
#  - it is deployed with the image of its `os` (catalogues/os-images.yaml, sha256 checked by Ironic) and the
#    configdrive of `orphera ironic-configdrive`, and reaches active;
#  - it answers SSH as localadmin on its address, with its hostname, its OS, the firmware of its boot_mode, nic0's
#    address and nothing on the provisioning network, and localadmin's password locked;
#  - `orphera bootstrap` installs the agent, `orphera run` reaches it, and an ordinary playbook (gen_set_dns.scala)
#    runs on it;
#  - it is undeployed (available, powered off), deployed again, and comes back fresh (a file written before is
#    gone), and is bootstrapped again.
# It is left deployed, enrolled and bootstrapped (CLEANUP=1 undeploys it and removes the node).
#
# The refusals it checks for (the wrong checksum) are expected answers, captured and asserted here; they are not
# errors of the run.
#
# Prerequisites: phases 1 and 2 (test_ironic_host.sh, test_ironic_enroll.sh); DNS for the VMs; scala0's SSH key in
# ~/.ssh (as for mk-new-and-empty.sh). Each deploy boots the ramdisk and writes about 1 GB, a few minutes.
# Run from scala0, in orphera-pkg:   manifests/test_ironic_deploy.sh
# NO_APPLY=1 skips the apply of ironic_host.scala. Exit code: 0 if every assertion passes, 1 otherwise.

set -uo pipefail
cd "$(dirname "$0")/.." || exit 1
. utils/orphera-sources.sh

VMS=$(printf '%s' "${IRONIC_VMS:-irt0,irt1}" | tr ',' ' ')
API="http://10.10.1.80:6385"
HTTP="http://10.10.4.10:8080"
CFG=$(config_dir) || exit 1
INV=$(inventory_file) || exit 1
CATALOGUE=${ORPHERA_CATALOGUES:-catalogues}/os-images.yaml
SSH_OPTS=(-o BatchMode=yes -o StrictHostKeyChecking=accept-new -o ConnectTimeout=5)

PASS=0
FAIL=0
log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$1"; }
pass() { log "PASS: $1"; PASS=$((PASS + 1)); }
fail() { log "FAIL: $1"; [ -z "${2:-}" ] || printf '%s\n' "$2" | sed 's/^/    /'; FAIL=$((FAIL + 1)); }
# No pipe into grep -q: it stops at the first match, printf then dies of SIGPIPE, and pipefail calls the match a failure.
assert_contains() {
  if grep -qF -- "$2" <<<"$3"; then pass "$1"; else fail "$1 (expected to find: $2)" "$3"; fi
}
assert_absent() {
  if grep -qF -- "$2" <<<"$3"; then fail "$1 (did not expect: $2)" "$3"; else pass "$1"; fi
}
on_node() { orphera run sh -c "$2" --nodes "$1" --timeout "${RUN_TIMEOUT:-60}" 2>&1; }

if [ -z "${NO_APPLY:-}" ]; then
  log "apply ironic_host.scala (the VMs' pxe MACs for dnsmasq)"
  orphera apply ironic_host.scala || { log "FAIL: ironic_host.scala did not complete"; exit 1; }
fi

PW=$(orphera secrets get ironic/api 2>/dev/null) || { log "cannot read the secret ironic/api"; exit 1; }
VBMC_PW=$(orphera secrets get vbmc/password 2>/dev/null | cut -c1-16) || { log "cannot read the secret vbmc/password"; exit 1; }
api() {  # api <method> <path> [json]; the password on standard input, not on a command line
  if [ -n "${3:-}" ]; then
    printf 'user = "ironic:%s"\n' "$PW" | curl -s -K - -X "$1" -H 'X-OpenStack-Ironic-API-Version: latest' \
      -H 'Content-Type: application/json' --data-binary "$3" "$API$2"
  else
    printf 'user = "ironic:%s"\n' "$PW" | curl -s -K - -X "$1" -H 'X-OpenStack-Ironic-API-Version: latest' "$API$2"
  fi
}
json_field() { grep -o "\"$1\": *\"[^\"]*\"" | head -1 | sed 's/.*: *"\(.*\)"/\1/'; }
node_field() { api GET "/v1/nodes/$1" | json_field "$2"; }
last_error() { api GET "/v1/nodes/$1" | grep -o '"last_error": *"[^"]*"' | head -1; }
node_code() { printf 'user = "ironic:%s"\n' "$PW" | curl -s -K - -o /dev/null -w '%{http_code}' -H 'X-OpenStack-Ironic-API-Version: latest' "$API/v1/nodes/$1"; }
# wait_state <node> <state> <seconds> [fail-state]: provision_state reaches <state>; stops early on [fail-state].
# Each new state on the way is logged (to standard error), so a long wait shows where it is.
# When the API gives no state (it, the conductor or the database is down), that is logged with the HTTP code and the
# start of the answer, and after 2 minutes of it the wait ends with that answer.
wait_state() {
  local v="" seen="" body="" end=$(( $(date +%s) + $3 )) silent_since=""
  while [ "$(date +%s)" -lt "$end" ]; do
    body=$(printf 'user = "ironic:%s"\n' "$PW" | curl -s -m 20 -K - -w '\nHTTP %{http_code}' -H 'X-OpenStack-Ironic-API-Version: latest' "$API/v1/nodes/$1")
    v=$(printf '%s' "$body" | json_field provision_state)
    [ "$v" = "$2" ] && return 0
    [ -n "${4:-}" ] && [ "$v" = "$4" ] && break
    if [ -z "$v" ]; then
      [ -n "$silent_since" ] || { silent_since=$(date +%s); log "  $1: no state from the API: $(printf '%s' "$body" | tr '\n' ' ' | tail -c 300)" >&2; }
      if [ $(( $(date +%s) - silent_since )) -ge 120 ]; then
        echo "no state from the API for 2 minutes: $(printf '%s' "$body" | tr '\n' ' ' | tail -c 300)"; return 1
      fi
    else
      silent_since=""
      if [ "$v" != "$seen" ]; then log "  $1: $v (waiting for $2)" >&2; seen=$v; fi
    fi
    sleep 5
  done
  echo "$v"; return 1
}
cfg_sub() { awk -v b="$2" -v k="$3" '$0 ~ "^  " b ":" { inb = 1; next } inb && /^  [^ ]/ { inb = 0 } inb && $1 == k ":" { gsub(/["\x27]/, "", $2); print $2; exit }' "$1"; }
cat_field() { awk -v e="$1" -v k="$2" '/^[A-Za-z0-9_-]+:$/ { cur = substr($1, 1, length($1) - 1) } cur == e && $1 == k ":" { print $2; exit }' "$CATALOGUE"; }
node_host() { awk -v n="$1" '$1 == "-" && $2 == "name:" { hit = ($3 == n) } hit && $1 == "host:" { gsub(/"/, "", $2); print $2; exit }' "$INV"; }
node_var() { awk -v n="$1" -v v="$2" '$1 == "-" && $2 == "name:" { hit = ($3 == n) } hit && $1 == v ":" { gsub(/"/, "", $2); print $2; exit }' "$INV"; }

# set_image <node> <file> <sha256>: instance_info for a whole-disk image served by iro0
set_image() {
  api PATCH "/v1/nodes/$1" "[{\"op\": \"add\", \"path\": \"/instance_info\", \"value\": {\"image_source\": \"$HTTP/images/$2\", \"image_os_hash_algo\": \"sha256\", \"image_os_hash_value\": \"$3\"}}]" >/dev/null
}
# provision <node> <json body>: a provision-state change; Ironic answers 202 when it accepts it. Anything else (a node
# in maintenance, locked, or in a state that does not allow it) is printed and fails, rather than being waited on.
provision() {
  local out code
  out=$(printf 'user = "ironic:%s"\n' "$PW" | curl -s -K - -X PUT -w '\nHTTP %{http_code}' -H 'X-OpenStack-Ironic-API-Version: latest' \
    -H 'Content-Type: application/json' --data-binary "$2" "$API/v1/nodes/$1/states/provision")
  code=${out##*HTTP }
  [ "$code" = 202 ] && return 0
  log "  Ironic refused the provision request for $1 (HTTP $code): $(printf '%s' "${out%HTTP *}" | tr '\n' ' ' | tail -c 300)" >&2
  return 1
}
# deploy <node> <configdrive json>
deploy() { provision "$1" "{\"target\": \"active\", \"configdrive\": $2}"; }
undeploy() { provision "$1" '{"target": "deleted"}'; }
ssh_wait() {  # ssh_wait <host> <seconds>
  for _ in $(seq 1 $(($2 / 5))); do
    ssh "${SSH_OPTS[@]}" "localadmin@$1" true 2>/dev/null && return 0
    sleep 5
  done
  return 1
}

# Ironic builds the configdrive ISO from the JSON given with the deploy; the conductor's image needs an ISO tool.
# (The markers asserted on are printed by the command and do not appear in its text, which the output repeats.)
OUT=$(on_node iro0 "sudo podman exec ironic-conductor sh -c 'echo iso-tool=\$(command -v genisoimage || command -v mkisofs || command -v xorrisofs)'")
assert_contains "the conductor's image can build a configdrive ISO" "iso-tool=/" "$OUT"

OUT=$(on_node iro0 "cat /etc/ironic-dnsmasq/hosts.d/orphera")
for vm in $VMS; do
  mac=$(ironic_mac "$CFG/$vm.yaml" pxe)
  assert_contains "dnsmasq lists $vm's pxe MAC" "$mac,$vm" "$OUT"
done

for vm in $VMS; do
  f="$CFG/$vm.yaml"
  hv=$(config_value "$f" hypervisor); mode=$(config_value "$f" boot_mode); os=$(config_value "$f" os)
  domain=$(config_value "$f" domainname); ip=$(cfg_sub "$f" nic0 ipaddress)
  pxe_mac=$(ironic_mac "$f" pxe)
  file=$(cat_field "$os" file); sum=$(cat_field "$os" sha256)
  port=$(orphera bmc-port port "$vm" 2>&1) || { fail "$vm has a VirtualBMC port" "$port"; continue; }
  bmc_host=$(node_var "$hv" bmc_address); bmc_host=${bmc_host:-$(node_host "$hv")}
  log "== $vm: $os ($file), $mode, $ip"
  [ -n "$file" ] && [ -n "$sum" ] || { fail "$os is in the catalogue" "$(cat "$CATALOGUE")"; continue; }

  # --- enrolled and available
  if [ "$(node_code "$vm")" = 404 ]; then
    OUT=$(api POST /v1/nodes "{\"name\": \"$vm\", \"driver\": \"ipmi\", \"boot_interface\": \"ipxe\", \"deploy_interface\": \"direct\", \"driver_info\": {\"ipmi_address\": \"$bmc_host\", \"ipmi_port\": $port, \"ipmi_username\": \"admin\", \"ipmi_password\": \"$VBMC_PW\"}, \"properties\": {\"capabilities\": \"boot_mode:$mode\"}}")
    uuid=$(printf '%s' "$OUT" | json_field uuid)
    [ -n "$uuid" ] || { fail "$vm is enrolled" "$OUT"; continue; }
    api POST /v1/ports "{\"node_uuid\": \"$uuid\", \"address\": \"$pxe_mac\", \"pxe_enabled\": true}" >/dev/null
    api PUT "/v1/nodes/$vm/states/provision" '{"target": "manage"}' >/dev/null
    wait_state "$vm" manageable 120 >/dev/null
    api PUT "/v1/nodes/$vm/states/provision" '{"target": "provide"}' >/dev/null
  fi
  # A node left by an earlier run is brought back to available, whatever state it was left in. Ironic puts a node in
  # maintenance (fault "power failure") when it cannot reach its BMC for a while, as after a hypervisor crash; it then
  # refuses to deploy it, so that maintenance is lifted here, once the BMC answers again.
  if [ "$(api GET "/v1/nodes/$vm" | json_field fault)" = "power failure" ]; then
    log "$vm is in maintenance after power failures (its BMC did not answer): taking it out of maintenance"
    api DELETE "/v1/nodes/$vm/maintenance" >/dev/null
    sleep 5
  fi
  state=$(node_field "$vm" provision_state)
  case "$state" in
    available) ;;
    active | "deploy failed" | "wait call-back" | deploying | error)
      log "$vm is $state from an earlier run: undeploy it first"
      undeploy "$vm" ;;
    manageable | "clean failed")
      log "$vm is $state from an earlier run: provide it"
      api PUT "/v1/nodes/$vm/states/provision" '{"target": "provide"}' >/dev/null ;;
    *) log "$vm is $state from an earlier run: waiting for it to settle" ;;
  esac
  if v=$(wait_state "$vm" available 600); then pass "$vm is enrolled and available"
  else fail "$vm is enrolled and available" "state $v; $(last_error "$vm")"; continue; fi

  CD=$(orphera ironic-configdrive "$vm" 2>&1) || { fail "orphera ironic-configdrive $vm" "$CD"; continue; }
  assert_absent "the configdrive of $vm carries no password" "chpasswd" "$CD"

  # --- a wrong checksum is refused (expected)
  if [ -z "${SKIP_BAD_CHECKSUM:-}" ]; then
    set_image "$vm" "$file" "0000000000000000000000000000000000000000000000000000000000000000"
    if ! deploy "$vm" "$CD"; then fail "Ironic accepts the deploy with a wrong checksum (to fail it later)"; continue
    elif v=$(wait_state "$vm" "deploy failed" 1500 active); then
      err=$(last_error "$vm")
      if grep -qi checksum <<<"$err"; then pass "a deploy with a wrong image checksum fails, and says so"
      else fail "a deploy with a wrong image checksum fails, and says so" "$err"; fi
    else fail "a deploy with a wrong image checksum fails" "state $v"; fi
    undeploy "$vm" || true
    v=$(wait_state "$vm" available 600) || { fail "$vm is available again after the failed deploy" "state $v; $(last_error "$vm")"; continue; }
  fi

  # --- deploy
  t0=$(date +%s)
  set_image "$vm" "$file" "$sum"
  deploy "$vm" "$CD" || { fail "Ironic accepts the deploy of $vm"; continue; }
  if v=$(wait_state "$vm" active 1800 "deploy failed"); then pass "$vm is deployed (active, $(( $(date +%s) - t0 ))s)"
  else fail "$vm is deployed" "state $v; $(last_error "$vm")"; continue; fi

  ssh-keygen -R "$vm" >/dev/null 2>&1; ssh-keygen -R "$vm.$domain" >/dev/null 2>&1; ssh-keygen -R "$ip" >/dev/null 2>&1
  if ssh_wait "$vm" 600; then pass "$vm answers SSH as localadmin"; else fail "$vm answers SSH as localadmin"; continue; fi
  OUT=$(ssh "${SSH_OPTS[@]}" "localadmin@$vm" 'hostname -f; . /etc/os-release; echo "id=$ID"; [ -d /sys/firmware/efi ] && echo fw=uefi || echo fw=bios; ip -4 -o addr show; sudo passwd -S localadmin; echo marker > /var/tmp/orphera-deploy-marker && echo marked' 2>&1)
  assert_contains "$vm has its hostname" "$vm.$domain" "$OUT"
  case "$os" in rocky*) want_id=rocky ;; noble) want_id=ubuntu ;; *) want_id=$os ;; esac
  assert_contains "$vm runs $os" "id=$want_id" "$OUT"
  assert_contains "$vm boots with $mode firmware" "fw=$mode" "$OUT"
  assert_contains "$vm has nic0's address" "inet $ip/" "$OUT"
  assert_absent "$vm has no address on the provisioning network" "inet 10.10.4." "$OUT"
  if grep -qE "localadmin (L|LK) " <<<"$OUT"; then pass "localadmin's password is locked"; else fail "localadmin's password is locked" "$OUT"; fi

  # --- the agent and an ordinary playbook
  if orphera bootstrap --ssh-user localadmin --nodes "$vm" --forget-host-key >/tmp/ironic-bootstrap.$$ 2>&1; then pass "orphera bootstrap installs the agent on $vm"
  else fail "orphera bootstrap installs the agent on $vm" "$(tail -20 /tmp/ironic-bootstrap.$$)"; fi
  rm -f /tmp/ironic-bootstrap.$$
  assert_contains "orphera run reaches $vm" "agent-ok" "$(on_node "$vm" "printf 'agent-%s\n' ok")"
  if OUT=$(orphera cluster-playbook gen_set_dns.scala --config "$f" 2>&1); then pass "an ordinary playbook (gen_set_dns.scala) runs on $vm"
  else fail "an ordinary playbook (gen_set_dns.scala) runs on $vm" "$(printf '%s\n' "$OUT" | tail -20)"; fi

  # --- undeploy and deploy again: a fresh disk
  undeploy "$vm" || { fail "Ironic accepts the undeploy of $vm"; continue; }
  if v=$(wait_state "$vm" available 900); then pass "$vm is undeployed (available)"; else fail "$vm is undeployed" "state $v; $(last_error "$vm")"; continue; fi
  assert_contains "libvirt says $vm is shut off after the undeploy" "shut off" "$(on_node "$hv" "virsh --connect qemu:///system domstate $vm")"
  set_image "$vm" "$file" "$sum"
  deploy "$vm" "$CD" || { fail "Ironic accepts the second deploy of $vm"; continue; }
  if v=$(wait_state "$vm" active 1800 "deploy failed"); then pass "$vm is deployed again"; else fail "$vm is deployed again" "state $v; $(last_error "$vm")"; continue; fi
  ssh-keygen -R "$vm" >/dev/null 2>&1; ssh-keygen -R "$vm.$domain" >/dev/null 2>&1; ssh-keygen -R "$ip" >/dev/null 2>&1
  if ssh_wait "$vm" 600; then pass "$vm answers SSH after the second deploy"; else fail "$vm answers SSH after the second deploy"; continue; fi
  assert_contains "the second deploy wrote a fresh disk (the marker is gone)" "no-marker" \
    "$(ssh "${SSH_OPTS[@]}" "localadmin@$vm" '[ -e /var/tmp/orphera-deploy-marker ] && echo marker-still-there || echo no-marker' 2>&1)"
  if orphera bootstrap --ssh-user localadmin --nodes "$vm" --forget-host-key >/tmp/ironic-bootstrap.$$ 2>&1; then pass "orphera bootstrap installs the agent on $vm again"
  else fail "orphera bootstrap installs the agent on $vm again" "$(tail -20 /tmp/ironic-bootstrap.$$)"; fi
  rm -f /tmp/ironic-bootstrap.$$
  assert_contains "orphera run reaches $vm again" "agent-ok" "$(on_node "$vm" "printf 'agent-%s\n' ok")"

  if [ -n "${CLEANUP:-}" ]; then
    undeploy "$vm"; wait_state "$vm" available 900 >/dev/null
    api PATCH "/v1/nodes/$vm" '[{"op": "replace", "path": "/maintenance", "value": true}]' >/dev/null
    api DELETE "/v1/nodes/$vm" >/dev/null
    log "$vm undeployed and removed from Ironic (CLEANUP=1)"
  fi
done

log "passed=$PASS failed=$FAIL"
[ "$FAIL" -eq 0 ]
