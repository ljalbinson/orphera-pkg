#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Checks `orphera bmc-port` end to end, with the real orphera (ORPHERA, default `orphera` on PATH) against a config
# directory made in a temporary git repository. `check` and `import` ask VirtualBMC through `orphera run`; here that
# is a stand-in (ORPHERA_BMC_PORT_ORPHERA) that answers with the endpoints in $tmp/endpoints-<hypervisor>.json.
# Nothing on the lab is read or changed.
#
#   utils/test-bmc-port.sh                 (make check-bmc-port)
#
# The refusals it provokes (an uncommitted file, a VM with no config, a clash, a table that exists) are captured and
# asserted here; they are not errors of the run.
# Exit code 1 if any check fails.
set -u
cd "$(dirname "$0")/.." || exit 1
repo=$(pwd)
ORPHERA=${ORPHERA:-orphera}
command -v "$ORPHERA" >/dev/null 2>&1 || { echo "no $ORPHERA on PATH (make orpheracli, or ORPHERA=...)" >&2; exit 2; }

tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
cfg="$tmp/work/config"   # the test's own config directory, inside its temporary repository
mkdir -p "$cfg"
cd "$tmp/work" || exit 1
git init -q . && git config user.email test@example.com && git config user.name test

cat > inventory.yaml <<'EOF'
nodes:
  - name: gs2
    host: gs2.example.com
  - name: gs9
    host: gs9.example.com
EOF
vm() {  # vm <name> <hypervisor> <last octet>
  cat > "$cfg/$1.yaml" <<EOF
params:
  hypervisor: $2
  hostname: $1
  domainname: example.com
  os: noble-server-cloudimg-amd64.img
  disk: '32'
  memory: '4096'
  cpu: '2'
  dns1: '192.168.1.70'
  dns2: '192.168.1.71'
  host_type: host-passthrough
  nic0:
    nic: enp1s0
    ipaddress: '10.10.1.$3'
    gateway: '10.10.1.1'
    bridge: br-net101
    netmask: '255.255.255.0'
    cidr: '10.10.1.0/24'
    mtu: 1500
  nics: []
  disks: []
  pdisks: []
EOF
}
vm tst30 gs9 30
vm iro-a gs9 31
vm tst17 gs2 17
vm tst18 gs2 18
git add -A && git commit -qm configs

cat > "$tmp/orphera-run" <<'EOF'
#!/usr/bin/env bash
# Stand-in for `orphera run --nodes HV ... -- sh -c SCRIPT`: the VBMC| line from $STUB_DIR/endpoints-HV.json.
nodes=""
while [ $# -gt 0 ]; do case "$1" in --nodes) nodes=$2; shift 2 ;; --) shift; break ;; *) shift ;; esac; done
f="$STUB_DIR/endpoints-$nodes.json"
if [ -f "$f" ]; then echo "[$nodes] VBMC|ok|$(tr '\n' ' ' < "$f")"; else echo "Error: no agent answered on $nodes"; fi
EOF
chmod +x "$tmp/orphera-run"
export STUB_DIR="$tmp" ORPHERA_BMC_PORT_ORPHERA="$tmp/orphera-run"
export ORPHERA_CONFIG_DIR="$tmp/work/config" ORPHERA_INVENTORY="$tmp/work/inventory.yaml" ORPHERA_SCHEMAS_DIR="$repo/schemas"

pass=0 fail=0
ok() { pass=$((pass + 1)); }
bad() { fail=$((fail + 1)); echo "FAIL: $1"; [ -z "${2:-}" ] || printf '%s\n' "$2" | sed 's/^/    /'; }
expect() {  # expect <what> <want-exit> <needle> <args of orphera...>
  local what=$1 want=$2 needle=$3 out code
  shift 3
  out=$("$ORPHERA" "$@" 2>&1); code=$?
  if [ "$code" != "$want" ]; then bad "$what: exit $code, wanted $want" "$out"
  elif [ -n "$needle" ] && ! printf '%s\n' "$out" | grep -qF -- "$needle"; then bad "$what: no '$needle'" "$out"
  else ok; fi
}
commit() { git add -A && git commit -qm "$1"; }

expect "allocate gives the first port of a new table"   0 "tst30: port 6230 on gs9"  bmc-port allocate tst30
[ -f config/bmc-ports/gs9.yaml ] && ok || bad "allocate writes config/bmc-ports/gs9.yaml"
expect "a second change waits for the commit"           1 "uncommitted changes"      bmc-port allocate iro-a
commit "tst30"
expect "allocate gives the next free port"              0 "iro-a: port 6231 on gs9"  bmc-port allocate iro-a
commit "iro-a"
expect "allocate again changes nothing"                 0 "already allocated"        bmc-port allocate tst30
[ -z "$(git status --porcelain)" ] && ok || bad "allocate again leaves no change" "$(git status --porcelain)"
expect "allocate refuses a VM with no config"           1 "has no VM config"         bmc-port allocate nosuch
expect "a usage error exits 2"                          2 "give one VM"              bmc-port allocate
expect "--range sets the range of a new table"          0 "tst17: port 7000 on gs2"  bmc-port allocate --range 7000-7099 tst17
grep -q "range: \[7000, 7099\]" config/bmc-ports/gs2.yaml && ok || bad "the range is written" "$(cat config/bmc-ports/gs2.yaml)"
commit "tst17"
expect "port prints the port alone"                     0 "6231"                     bmc-port port iro-a
[ "$("$ORPHERA" bmc-port port iro-a 2>/dev/null)" = 6231 ] && ok || bad "port prints only the number"
expect "port of a VM with no port fails"                1 "has no port"              bmc-port port tst18
expect "list shows every table"                         0 "gs9	6231	iro-a"           bmc-port list
expect "list of a hypervisor with no table fails"       1 "gs3: no table"            bmc-port list gs3

# move: the config is changed first (move-vm.sh does), then the entry.
sed -i 's/^  hypervisor: gs9$/  hypervisor: gs2/' config/iro-a.yaml && commit "iro-a to gs2"
expect "port refuses a table that disagrees with the config" 1 "its config says hypervisor: gs2" bmc-port port iro-a
expect "validate-schemas reports the same"              1 "its config says hypervisor: gs2" validate-schemas
expect "move releases and allocates"                    0 "port 6231 on gs9 released, port 7001 on gs2" bmc-port move iro-a gs2
commit "move iro-a"
expect "move to a hypervisor the config does not name fails" 1 "set it to gs9 first" bmc-port move tst17 gs9
expect "validate-schemas passes the tables"             0 "0 error(s)"               validate-schemas

# a clash made by hand is refused by the rules, and by any change to that table
printf '  - port: 6230\n    node: tst18\n' >> config/bmc-ports/gs9.yaml && commit "clash"
expect "validate-schemas refuses a clash"               1 "port 6230 is used 2 times" validate-schemas
expect "db load writes no SQL with a clash"             1 "fix the errors above"     db load
git revert --no-edit HEAD >/dev/null

expect "release takes the VM out"                       0 "tst30: port 6230 on gs9 released" bmc-port release tst30
commit "release tst30"
expect "release of a VM with no port changes nothing"   0 "nothing changed"          bmc-port release tst30

# check and import ask VirtualBMC (the stand-in)
echo '[{"Domain name": "tst17", "Status": "running", "Address": "0.0.0.0", "Port": 7000}, {"Domain name": "iro-a", "Status": "running", "Address": "0.0.0.0", "Port": 7001}]' > "$tmp/endpoints-gs2.json"
echo '[]' > "$tmp/endpoints-gs9.json"
expect "check passes when VirtualBMC agrees"            0 "agree with VirtualBMC"    bmc-port check
echo '[{"Domain name": "tst17", "Status": "running", "Address": "0.0.0.0", "Port": 7005}, {"Domain name": "stray", "Status": "running", "Address": "0.0.0.0", "Port": 7050}]' > "$tmp/endpoints-gs2.json"
expect "check reports a port that differs"              1 "tst17: endpoint on port 7005, the table says 7000" bmc-port check gs2
expect "check reports a missing endpoint"               1 "iro-a: port 7001 in the table, no endpoint" bmc-port check gs2
expect "check reports an endpoint not in the table"     1 "stray: endpoint on port 7050, not in the table" bmc-port check gs2
rm "$tmp/endpoints-gs9.json"
expect "check reports a hypervisor that does not answer" 1 "cannot ask VirtualBMC"  bmc-port check gs9
expect "check reports a hypervisor with no table"       1 "gs3: no table"            bmc-port check gs3

rm config/bmc-ports/gs2.yaml && commit "drop gs2"
echo '[{"Domain name": "tst17", "Status": "running", "Address": "0.0.0.0", "Port": 6247}, {"Domain name": "tst18", "Status": "running", "Address": "0.0.0.0", "Port": 6248}, {"Domain name": "gone", "Status": "running", "Address": "0.0.0.0", "Port": 6290}]' > "$tmp/endpoints-gs2.json"
expect "import writes the table from the endpoints"     0 "gs2: 2 port(s) imported"  bmc-port import gs2
grep -q "node: tst18" config/bmc-ports/gs2.yaml && grep -q "port: 6248" config/bmc-ports/gs2.yaml && ok || bad "import keeps the ports" "$(cat config/bmc-ports/gs2.yaml)"
grep -q gone config/bmc-ports/gs2.yaml && bad "import leaves out a VM with no config" || ok
commit "import gs2"
expect "import refuses a table that exists"             1 "exists"                  bmc-port import gs2
expect "check after import passes, but for the stray"   1 "gone: endpoint on port 6290, not in the table" bmc-port check gs2

out=$("$ORPHERA" db load 2>&1)
printf '%s\n' "$out" | grep -q "INSERT INTO bmc_port (hypervisor, port, node) VALUES ('gs2', 6248, 'tst18');" && ok || bad "db load inserts the ports" "$out"
printf '%s\n' "$out" | grep -q "INSERT INTO bmc_port_range" && ok || bad "db load inserts the ranges" "$out"
out=$("$ORPHERA" db load config/tst17.yaml 2>&1)
printf '%s\n' "$out" | grep -q "bmc_port" && bad "db load of named files leaves the tables out" "$out" || ok

echo "test-bmc-port: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
