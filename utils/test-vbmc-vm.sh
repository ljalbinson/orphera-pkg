#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Checks that utils/vbmc-vm.sh takes each VM's port from the port tables (`orphera bmc-port port`, `bmc-port list`)
# and no longer computes it from the name. A stand-in `orphera` on PATH answers `bmc-port port|list`, `secrets get`
# and records each `orphera run`; a stand-in `ipmitool` records its arguments. The VM configs are made in a
# temporary directory. No lab, no agent, no real orphera: nothing is changed anywhere.
#
#   utils/test-vbmc-vm.sh            (make check-vbmc-vm)
#
# The refusals it provokes (a VM with no port) are captured and asserted here; they are not errors of the run.
# Exit code 1 if any check fails.
set -u
cd "$(dirname "$0")/.." || exit 1

tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/bin" "$tmp/config" "$tmp/stub"
export STUB_DIR="$tmp/stub"

cat > "$tmp/bin/orphera" <<'EOF'
#!/usr/bin/env bash
# Stand-in: bmc-port port|list from a fixed table; secrets get; run records the script and answers RESULT|ok.
case "${1:-}" in
  bmc-port)
    case "${2:-}" in
      port)
        case "${3:-}" in
          tst17) echo 6247 ;;
          vmx)   echo 6301 ;;
          *) echo "Error: ${3:-} has no port: orphera bmc-port allocate ${3:-}, then commit" >&2; exit 1 ;;
        esac ;;
      list) printf 'gs2\t6247\ttst17\ngs9\t6301\tvmx\ngs3\t-\t(no ports; range 6230-6999)\n' ;;
      *) exit 2 ;;
    esac ;;
  secrets) echo "a-very-long-generated-password" ;;
  run)
    shift
    nodes=""
    while [ $# -gt 0 ]; do
      case "$1" in --nodes) nodes=$2; shift 2 ;; --timeout) shift 2 ;; --quiet) shift ;; --) shift; break ;; *) shift ;; esac
    done
    script=$3
    printf '%s\n' "$script" | sed -n "s/^ACTION='\([^']*\)'; DOM='\([^']*\)'; PORT='\([^']*\)'.*/run $nodes \1 \2 \3/p" >> "$STUB_DIR/calls"
    echo "[$nodes] RESULT|ok|done" ;;
  *) echo "stand-in orphera: $*" >&2; exit 1 ;;
esac
EOF
cat > "$tmp/bin/ipmitool" <<'EOF'
#!/usr/bin/env bash
echo "ipmitool $* pw=${IPMI_PASSWORD:-}" >> "$STUB_DIR/calls"
echo "Chassis Power is on"
EOF
chmod +x "$tmp/bin/orphera" "$tmp/bin/ipmitool"

for vm in tst17:gs2 vmx:gs9 tst18:gs2; do
  cat > "$tmp/config/${vm%%:*}.yaml" <<EOF
params:
  hypervisor: ${vm#*:}
  hostname: ${vm%%:*}
EOF
done
printf 'nodes:\n  - name: gs2\n    host: gs2.example\n  - name: gs9\n    host: gs9.example\n' > "$tmp/inventory.yaml"
export ORPHERA_CONFIG_DIR="$tmp/config" ORPHERA_INVENTORY="$tmp/inventory.yaml" PATH="$tmp/bin:$PATH"

pass=0 fail=0
ok() { pass=$((pass + 1)); }
bad() { fail=$((fail + 1)); echo "FAIL: $1"; [ -z "${2:-}" ] || printf '%s\n' "$2" | sed 's/^/    /'; }
expect() {  # expect <what> <want-exit> <needle> <command...>
  local what=$1 want=$2 needle=$3 out code
  shift 3
  : > "$STUB_DIR/calls"
  out=$("$@" 2>&1); code=$?
  if [ "$code" != "$want" ]; then bad "$what: exit $code, wanted $want" "$out"
  elif [ -n "$needle" ] && ! printf '%s\n%s\n' "$out" "$(cat "$STUB_DIR/calls")" | grep -qF -- "$needle"; then
    bad "$what: no '$needle'" "$out"$'\n'"$(cat "$STUB_DIR/calls")"
  else ok; fi
}
calls() { cat "$STUB_DIR/calls"; }

expect "add takes the port from the table"         0 "run gs2 add tst17 6247" utils/vbmc-vm.sh add tst17
expect "a VM with any name has a port"             0 "run gs9 add vmx 6301"   utils/vbmc-vm.sh add vmx
expect "add refuses a VM with no port"             1 "tst18 has no port"      utils/vbmc-vm.sh add tst18
[ -z "$(calls)" ] && ok || bad "nothing is sent for a VM with no port" "$(calls)"
expect "add --all takes the VMs of the tables"     0 "run gs9 add vmx 6301"   utils/vbmc-vm.sh add --all
grep -q "run gs2 add tst17 6247" "$STUB_DIR/calls" && ok || bad "add --all includes tst17" "$(calls)"
[ "$(wc -l < "$STUB_DIR/calls")" -eq 2 ] && ok || bad "add --all adds exactly the two VMs with ports" "$(calls)"
expect "remove needs no port"                      0 "run gs2 remove tst18 0" utils/vbmc-vm.sh remove tst18
expect "stop needs no port"                        0 "run gs2 stop tst18 0"   utils/vbmc-vm.sh stop tst18
expect "power uses the table's port"               0 "-p 6247"                utils/vbmc-vm.sh power tst17 status
grep -q "pw=a-very-long-gene$" "$STUB_DIR/calls" && ok || bad "the password is the first 16 characters, in the environment" "$(calls)"
expect "bootdev uses the table's port"             0 "-p 6301"                utils/vbmc-vm.sh bootdev vmx pxe
expect "power refuses a VM with no port"           1 "tst18 has no port"      utils/vbmc-vm.sh power tst18 status
grep -q ipmitool "$STUB_DIR/calls" && bad "ipmitool is not run for a VM with no port" "$(calls)" || ok

echo "test-vbmc-vm: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
