#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Test for phase 2 of docs/IRONIC-DESIGN.md: blank VMs defined by kvm_ironic_vm_define.scala, enrolled in the
# standalone Ironic on iro0 through its REST API (by hand, as the design says for this phase; phase 4 replaces this
# with the ironic_node apply kind).
#
# Applies kvm_ironic_vm_define.scala (IRONIC_VMS, default irt0,irt1), then for each VM:
#  - the domain is defined, not running, with the provisioning NIC first and the MACs of its config, and the
#    firmware of its boot_mode; its VirtualBMC endpoint runs on the port of config/bmc-ports/;
#  - the node is created (ipmi, its hypervisor's VirtualBMC at the hypervisor's inventory var bmc_address) with a
#    port for its pxe MAC, `manage` reaches manageable (the IPMI credentials work), `provide` reaches available;
#  - a second node, the same but for a wrong IPMI password, cannot be managed (Ironic's refusal is asserted), and is
#    deleted;
#  - power on through Ironic: libvirt says running; power off: libvirt says shut off; Ironic agrees each time;
#  - boot device pxe through Ironic: the domain boots from the network; disk: from the disk;
#  - the node is deleted at the end (KEEP_NODES=1 keeps it) and the VM is left defined and off.
# A second apply of the description changes nothing.
#
# The refusals it checks for are expected answers, captured and asserted here; they are not errors of the run.
#
# Prerequisites: phase 1 (manifests/test_ironic_host.sh passes); VirtualBMC on the VMs' hypervisor; the VMs' ports
# allocated and committed (config/bmc-ports/). Powering a blank VM on makes it try to boot from the network; dnsmasq
# ignores it (its MAC is not listed until phase 3), so it does nothing until it is powered off again.
# Run from scala0, in orphera-pkg:   manifests/test_ironic_enroll.sh
# NO_APPLY=1 skips the apply runs. Exit code: 0 if every assertion passes, 1 otherwise.

set -uo pipefail
cd "$(dirname "$0")/.." || exit 1
. utils/orphera-sources.sh

VMS=$(printf '%s' "${IRONIC_VMS:-irt0,irt1}" | tr ',' ' ')
API="http://10.10.1.80:6385"
CFG=$(config_dir) || exit 1
INV=$(inventory_file) || exit 1

PASS=0
FAIL=0
log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$1"; }
pass() { log "PASS: $1"; PASS=$((PASS + 1)); }
fail() { log "FAIL: $1"; [ -z "${2:-}" ] || printf '%s\n' "$2" | sed 's/^/    /'; FAIL=$((FAIL + 1)); }
# No pipe into grep -q: it stops at the first match, printf then dies of SIGPIPE, and pipefail calls the match a failure.
assert_contains() {
  if grep -qF -- "$2" <<<"$3"; then pass "$1"; else fail "$1 (expected to find: $2)" "$3"; fi
}
on_hv() { orphera run sh -c "$2" --nodes "$1" --timeout "${RUN_TIMEOUT:-60}" 2>&1; }

if [ -z "${NO_APPLY:-}" ]; then
  log "define the VMs"
  IRONIC_VMS=$(printf '%s' "$VMS" | tr ' ' ',') orphera apply kvm_ironic_vm_define.scala ||
    { log "FAIL: kvm_ironic_vm_define.scala did not complete"; exit 1; }
fi

PW=$(orphera secrets get ironic/api 2>/dev/null) || { log "cannot read the secret ironic/api"; exit 1; }
VBMC_PW=$(orphera secrets get vbmc/password 2>/dev/null | cut -c1-16) || { log "cannot read the secret vbmc/password"; exit 1; }
# curl with the password on standard input, not on a command line where ps would show it
api() {  # api <method> <path> [json]
  if [ -n "${3:-}" ]; then
    printf 'user = "ironic:%s"\n' "$PW" | curl -s -K - -X "$1" -H 'X-OpenStack-Ironic-API-Version: latest' \
      -H 'Content-Type: application/json' --data-binary "$3" "$API$2"
  else
    printf 'user = "ironic:%s"\n' "$PW" | curl -s -K - -X "$1" -H 'X-OpenStack-Ironic-API-Version: latest' "$API$2"
  fi
}
# json_field <name>: the first "name": "value" in the JSON on standard input
json_field() { grep -o "\"$1\": *\"[^\"]*\"" | head -1 | sed 's/.*: *"\(.*\)"/\1/'; }
node_field() { api GET "/v1/nodes/$1" | json_field "$2"; }
wait_field() {  # wait_field <node> <field> <value> <seconds>
  local v=""
  for _ in $(seq 1 "$4"); do
    v=$(node_field "$1" "$2"); [ "$v" = "$3" ] && return 0
    sleep 1
  done
  echo "$v"; return 1
}
node_code() { printf 'user = "ironic:%s"\n' "$PW" | curl -s -K - -o /dev/null -w '%{http_code}' -H 'X-OpenStack-Ironic-API-Version: latest' "$API/v1/nodes/$1"; }
# delete_node <node>: maintenance on, then DELETE until it is gone (a node is locked while the conductor works on it,
# for example retrying IPMI, and DELETE is refused meanwhile). No power call: a node with a broken BMC would lock
# itself again retrying it. Returns 1 if the node is still there after 3 minutes.
delete_node() {
  [ "$(node_code "$1")" = 404 ] && return 0
  api PATCH "/v1/nodes/$1" '[{"op": "replace", "path": "/maintenance", "value": true}]' >/dev/null
  for _ in $(seq 1 36); do
    api DELETE "/v1/nodes/$1" >/dev/null
    [ "$(node_code "$1")" = 404 ] && return 0
    sleep 5
  done
  return 1
}
# config_value under a block: cfg_sub <file> <block> <key>
cfg_sub() { awk -v b="$2" -v k="$3" '$0 ~ "^  " b ":" { inb = 1; next } inb && /^  [^ ]/ { inb = 0 } inb && $1 == k ":" { gsub(/["\x27]/, "", $2); print $2; exit }' "$1"; }
node_host() { awk -v n="$1" '$1 == "-" && $2 == "name:" { hit = ($3 == n) } hit && $1 == "host:" { gsub(/"/, "", $2); print $2; exit }' "$INV"; }
# node_var <node> <var>: a var of an inventory node
node_var() { awk -v n="$1" -v v="$2" '$1 == "-" && $2 == "name:" { hit = ($3 == n) } hit && $1 == v ":" { gsub(/"/, "", $2); print $2; exit }' "$INV"; }

for vm in $VMS; do
  f="$CFG/$vm.yaml"
  [ -f "$f" ] || { fail "$vm has a config" "$f"; continue; }
  hv=$(config_value "$f" hypervisor); mode=$(config_value "$f" boot_mode)
  pxe_mac=$(ironic_mac "$f" pxe); nic0_mac=$(ironic_mac "$f" nic0)
  port=$(orphera bmc-port port "$vm" 2>&1) || { fail "$vm has a VirtualBMC port" "$port"; continue; }
  # the hypervisor's address on iro0's network (inventory var bmc_address), else its inventory host
  bmc_host=$(node_var "$hv" bmc_address); bmc_host=${bmc_host:-$(node_host "$hv")}; bmc_host=${bmc_host:-$hv}
  log "== $vm ($mode) on $hv, VirtualBMC $bmc_host:$port"

  # --- the domain and its endpoint
  OUT=$(on_hv "$hv" "virsh --connect qemu:///system domstate $vm; virsh --connect qemu:///system dumpxml --inactive $vm; HOME=/root /opt/virtualbmc/bin/vbmc list -f value -c 'Domain name' -c Status -c Port")
  assert_contains "$vm is defined and not running" "shut off" "$OUT"
  first_mac=$(printf '%s\n' "$OUT" | grep -o "<mac address='[^']*'" | head -1 | sed "s/.*'\(.*\)'/\1/")
  [ "$first_mac" = "$pxe_mac" ] && pass "$vm's first NIC is the provisioning NIC ($pxe_mac)" || fail "$vm's first NIC is the provisioning NIC" "first MAC $first_mac, pxe mac $pxe_mac"
  assert_contains "$vm has nic0's MAC" "$nic0_mac" "$OUT"
  # libvirt's firmware selection writes firmware='efi' (the loader itself appears once it has started)
  if grep -qE "firmware='efi'|<loader" <<<"$OUT"; then efi=1; else efi=0; fi
  if [ "$mode" = uefi ] && [ "$efi" = 1 ]; then pass "$vm has UEFI firmware"
  elif [ "$mode" = bios ] && [ "$efi" = 0 ]; then pass "$vm has BIOS firmware (no UEFI)"
  else fail "$vm has the firmware of boot_mode $mode" "$OUT"; fi
  assert_contains "$vm's VirtualBMC endpoint runs on port $port" "$vm running $port" "$OUT"

  # --- enroll, manage, provide
  delete_node "$vm" || { fail "a leftover node $vm can be removed" "$(api GET "/v1/nodes/$vm")"; continue; }
  OUT=$(api POST /v1/nodes "{\"name\": \"$vm\", \"driver\": \"ipmi\", \"boot_interface\": \"ipxe\", \"deploy_interface\": \"direct\", \"driver_info\": {\"ipmi_address\": \"$bmc_host\", \"ipmi_port\": $port, \"ipmi_username\": \"admin\", \"ipmi_password\": \"$VBMC_PW\"}, \"properties\": {\"capabilities\": \"boot_mode:$mode\"}}")
  uuid=$(printf '%s' "$OUT" | json_field uuid)
  [ -n "$uuid" ] && pass "$vm is enrolled ($uuid)" || { fail "$vm is enrolled" "$OUT"; continue; }
  OUT=$(api POST /v1/ports "{\"node_uuid\": \"$uuid\", \"address\": \"$pxe_mac\", \"pxe_enabled\": true}")
  assert_contains "$vm has a port for its pxe MAC" "\"address\": \"$pxe_mac\"" "$OUT"
  api PUT "/v1/nodes/$vm/states/provision" '{"target": "manage"}' >/dev/null
  if v=$(wait_field "$vm" provision_state manageable 120); then pass "$vm reaches manageable (IPMI credentials work)"
  else fail "$vm reaches manageable" "state $v; $(api GET "/v1/nodes/$vm" | grep -o '"last_error": *"[^"]*"' | head -1)"; fi
  api PUT "/v1/nodes/$vm/states/provision" '{"target": "provide"}' >/dev/null
  if v=$(wait_field "$vm" provision_state available 120); then pass "$vm reaches available"
  else fail "$vm reaches available" "state $v"; fi

  # --- a wrong IPMI password is refused (expected), then that node is removed. After the node above was managed
  # through the same address and port, the password is the only difference.
  delete_node "$vm-badpw" 2>/dev/null
  api POST /v1/nodes "{\"name\": \"$vm-badpw\", \"driver\": \"ipmi\", \"driver_info\": {\"ipmi_address\": \"$bmc_host\", \"ipmi_port\": $port, \"ipmi_username\": \"admin\", \"ipmi_password\": \"not-the-password\"}}" >/dev/null
  api PUT "/v1/nodes/$vm-badpw/states/provision" '{"target": "manage"}' >/dev/null
  state="" err=""
  for _ in $(seq 1 120); do  # Ironic retries IPMI for a while before it gives up
    state=$(node_field "$vm-badpw" provision_state)
    err=$(api GET "/v1/nodes/$vm-badpw" | grep -o '"last_error": *"[^"]*"' | head -1)
    [ "$state" = verifying ] || [ -z "$err" ] || break
    sleep 1
  done
  if [ "$state" = enroll ] && [ -n "$err" ]; then pass "a node with a wrong IPMI password is not managed (stays in enroll, with an error)"
  else fail "a node with a wrong IPMI password is not managed" "state $state, $err"; fi
  delete_node "$vm-badpw" || fail "the node $vm-badpw is removed" "$(api GET "/v1/nodes/$vm-badpw")"

  # --- power, compared with libvirt
  api PUT "/v1/nodes/$vm/states/power" '{"target": "power on"}' >/dev/null
  if v=$(wait_field "$vm" power_state "power on" 90); then pass "Ironic powers $vm on"; else fail "Ironic powers $vm on" "power_state $v"; fi
  assert_contains "libvirt agrees that $vm is running" "running" "$(on_hv "$hv" "virsh --connect qemu:///system domstate $vm")"
  api PUT "/v1/nodes/$vm/states/power" '{"target": "power off"}' >/dev/null
  if v=$(wait_field "$vm" power_state "power off" 90); then pass "Ironic powers $vm off"; else fail "Ironic powers $vm off" "power_state $v"; fi
  assert_contains "libvirt agrees that $vm is shut off" "shut off" "$(on_hv "$hv" "virsh --connect qemu:///system domstate $vm")"

  # --- boot device, compared with the domain
  for dev in pxe:network disk:hd; do
    want=${dev%%:*}; xml=${dev#*:}
    api PUT "/v1/nodes/$vm/management/boot_device" "{\"boot_device\": \"$want\", \"persistent\": true}" >/dev/null
    sleep 3
    assert_contains "Ironic sets $vm's boot device to $want" "\"boot_device\": \"$want\"" "$(api GET "/v1/nodes/$vm/management/boot_device")"
    assert_contains "the domain of $vm boots from $xml" "<boot dev='$xml'/>" "$(on_hv "$hv" "virsh --connect qemu:///system dumpxml --inactive $vm")"
  done

  if [ -z "${KEEP_NODES:-}" ]; then
    if delete_node "$vm"; then pass "$vm is removed from Ironic"; else fail "$vm is removed from Ironic" "$(api GET "/v1/nodes/$vm")"; fi
  fi
  assert_contains "$vm is left shut off" "shut off" "$(on_hv "$hv" "virsh --connect qemu:///system domstate $vm")"
done

if [ -z "${NO_APPLY:-}" ]; then
  log "re-apply (idempotence)"
  SECOND=$(IRONIC_VMS=$(printf '%s' "$VMS" | tr ' ' ',') orphera apply kvm_ironic_vm_define.scala 2>&1); RC=$?
  printf '%s\n' "$SECOND"
  [ "$RC" -eq 0 ] || fail "second run of kvm_ironic_vm_define.scala failed"
  assert_contains "second run of kvm_ironic_vm_define.scala changed nothing" "0 changed" "$SECOND"
fi

log "passed=$PASS failed=$FAIL"
[ "$FAIL" -eq 0 ]
