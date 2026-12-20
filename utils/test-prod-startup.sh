#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Tests the Ceph check of utils/prod-startup.sh: the script it sends to the Ceph admin node is cut out of
# prod-startup.sh and run here against a stand-in `cephadm` that prints what `ceph mon stat` and `ceph pg stat`
# print, for a healthy cluster, a monitor outside the quorum, a placement group that is not active, and no
# answer. The output of each case is captured and asserted on. Also checks the dry run lists the Ceph stage
# between the VMs and Galera. No lab.
#
#   utils/test-prod-startup.sh
# Exit code 1 if any check fails.
set -u
repo=$(cd "$(dirname "$0")/.." && pwd)
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
fails=0 passes=0
ok() { if [ "$2" -eq 0 ]; then passes=$((passes + 1)); [ -z "${CHECK_VERBOSE:-}" ] || echo "PASS: $1"; else fails=$((fails + 1)); echo "FAIL: $1 ${3:-}"; fi; }

# the script text, as prod-startup.sh builds it
src=$(sed -n "/^CEPH_SCRIPT='/,/^echo \"CEPH-STATE \$h ok\"'\$/p" "$repo/utils/prod-startup.sh")
[ -n "$src" ] || { echo "FAIL: the Ceph script was not found in utils/prod-startup.sh"; exit 1; }
eval "$src"
script=${CEPH_SCRIPT//@MONS@/tst0 tst1 tst2}

mkdir -p "$T/bin"
cat > "$T/bin/cephadm" <<'STUB'
#!/usr/bin/env bash
# cephadm shell -- ceph <args>
[ -z "${STUB_NO_ANSWER:-}" ] || exit 1
case "$4 $5" in
  "mon stat") echo "e3: 3 mons at {tst0=[v2:10.10.5.12:3300/0],tst1=[v2:10.10.5.13:3300/0],tst2=[v2:10.10.5.14:3300/0]} removed_ranks: {} disallowed_leaders: {}, election epoch 20, leader 0 tst0, quorum ${STUB_QUORUM:-0,1,2 tst0,tst2,tst1}" ;;
  "pg stat") echo "${STUB_PGS:-139 pgs: 139 active+clean; 31 GiB data, 93 GiB used, 1.4 TiB / 1.5 TiB avail}" ;;
esac
STUB
chmod +x "$T/bin/cephadm"
run() { PATH="$T/bin:$PATH" sh -c "$script" 2>&1; }

out=$(run);                                              [[ $out == *"CEPH-STATE "*" ok" ]];                      ok "a healthy cluster is ok" $? "$out"
out=$(STUB_QUORUM="0,1 tst0,tst2" run);                  [[ $out == *"monitor-tst1-not-in-quorum"* ]];            ok "a monitor outside the quorum is named" $? "$out"
out=$(STUB_PGS="139 pgs: 100 active+clean, 39 peering; 31 GiB data" run); [[ $out == *"pgs-not-active"* ]];       ok "a placement group that is peering is not ready" $? "$out"
out=$(STUB_PGS="139 pgs: 100 active+clean, 39 active+undersized+degraded; 31 GiB data" run); [[ $out == *"CEPH-STATE "*" ok" ]]; ok "degraded but active placement groups are ready" $? "$out"
out=$(STUB_NO_ANSWER=1 run);                             [[ $out == *"no-answer-from-the-monitors"* ]];           ok "no answer from the monitors is reported" $? "$out"

dry=$("$repo/utils/prod-startup.sh" 2>&1)
v=$(grep -n "start the Ceph VMs" <<<"$dry" | cut -d: -f1); c=$(grep -n "stage: Ceph (" <<<"$dry" | cut -d: -f1); g=$(grep -n "stage: Galera" <<<"$dry" | cut -d: -f1)
[ -n "$v" ] && [ -n "$c" ] && [ -n "$g" ] && [ "$v" -lt "$c" ] && [ "$c" -lt "$g" ]; ok "the dry run lists the VMs, then Ceph, then Galera" $? "$dry"
[[ $dry == *"utils/prod-nova-heal.sh"* ]]; ok "the dry run lists the Nova API check among the checks" $? "$dry"

# --- the Cluster API stage: the script it sends to prod5, run against stand-in `systemctl` and `k3s`
src=$(sed -n "/^CAPI_SCRIPT='/,/^echo \"CAPI-STATE \$(hostname -s) ok\"'\$/p" "$repo/utils/prod-startup.sh")
[ -n "$src" ] || { echo "FAIL: the Cluster API script was not found in utils/prod-startup.sh"; exit 1; }
eval "$src"
capi=${CAPI_SCRIPT//@TRIES@/1}; capi=${capi//@PAUSE@/0}
cat > "$T/bin/systemctl" <<'STUB'
#!/usr/bin/env bash
case "$1" in
  cat) [ -z "${STUB_NOK3S:-}" ] ;;
  is-active) [ -z "${STUB_K3S_DOWN:-}" ] ;;
  start) [ -z "${STUB_START_FAILS:-}" ] && : > "${STUB_STARTED:-/dev/null}" ;;
  *) true ;;
esac
STUB
cat > "$T/bin/k3s" <<'STUB'
#!/usr/bin/env bash
# k3s kubectl <args>
case "$2 $3" in
  "get nodes") echo "prod5   ${STUB_NODE:-Ready}   control-plane,master   3m   v1.31.4+k3s1" ;;
  "wait --for=condition=Available") exit "${STUB_WAIT_RC:-0}" ;;
  "get deployments") printf 'NAMESPACE NAME READY UP-TO-DATE AVAILABLE AGE\nkube-system coredns 1/1 1 1 5d\ncapo-system capo-controller-manager 0/1 1 0 5d\n' ;;
esac
STUB
chmod +x "$T/bin/systemctl" "$T/bin/k3s"
crun() { PATH="$T/bin:$PATH" sh -c "$capi" 2>&1; }

out=$(crun);                                   [[ $out == *"CAPI-STATE "*" ok" ]];                       ok "a healthy management cluster is ok" $? "$out"
out=$(STUB_NODE=NotReady crun);                [[ $out == *"the k3s node is not Ready"* && $out != *"CAPI-STATE"* ]]; ok "a node that is not Ready is reported" $? "$out"
out=$(STUB_WAIT_RC=1 crun);                    [[ $out == *"deployments that are not Available"* && $out == *"capo-controller-manager"* && $out != *"coredns"* && $out != *"CAPI-STATE"* ]]; ok "deployments that are not Available are named, the healthy ones are not" $? "$out"
out=$(STUB_NOK3S=1 crun);                      [[ $out == *"k3s not present, skipped"* ]];               ok "a node without k3s is skipped" $? "$out"
: > "$T/started"; out=$(STUB_K3S_DOWN=1 STUB_STARTED="$T/started" crun)
[[ $out == *"CAPI-STATE "*" ok" ]];            ok "a stopped k3s is started and then checked" $? "$out"
out=$(STUB_K3S_DOWN=1 STUB_START_FAILS=1 crun); [[ $out != *"CAPI-STATE"* ]];                            ok "a k3s that does not start stops the stage" $? "$out"

# --- the dry runs: the stage is in its place
dry=$("$repo/utils/prod-startup.sh" 2>&1)
c=$(grep -n "stage: compute services" <<<"$dry" | cut -d: -f1); k=$(grep -n "stage: Cluster API management cluster (prod5" <<<"$dry" | cut -d: -f1); h=$(grep -n "stage: checks" <<<"$dry" | cut -d: -f1)
[ -n "$c" ] && [ -n "$k" ] && [ -n "$h" ] && [ "$c" -lt "$k" ] && [ "$k" -lt "$h" ]; ok "startup: prod5 comes after the compute services and before the checks" $? "$dry"
grep -q "start the Ceph VMs (.*) and the prod VMs, and wait for their agents (.*prod5)" <<<"$dry"; ok "startup: --start-vms names prod5 among the VMs" $? "$dry"
sdry=$("$repo/utils/prod-shutdown.sh" 2>&1)
m=$(grep -n "stage: Magnum" <<<"$sdry" | cut -d: -f1); k=$(grep -n "stage: Cluster API management cluster (prod5" <<<"$sdry" | cut -d: -f1); o=$(grep -n "stage: Octavia" <<<"$sdry" | cut -d: -f1)
[ -n "$m" ] && [ -n "$k" ] && [ -n "$o" ] && [ "$m" -lt "$k" ] && [ "$k" -lt "$o" ]; ok "shutdown: prod5 is stopped after Magnum and before Octavia" $? "$sdry"
# without a Cluster API node in the site file neither script mentions it
nocapi="$T/site-nocapi.env"; grep -v '^PROD_CAPI_NODE=' "$repo/config/prod-site.env" > "$nocapi"
d1=$(PROD_SITE="$nocapi" "$repo/utils/prod-startup.sh" 2>&1); d2=$(PROD_SITE="$nocapi" "$repo/utils/prod-shutdown.sh" 2>&1)
! grep -q "Cluster API" <<<"$d1$d2"; ok "a site file without PROD_CAPI_NODE gets no Cluster API stage" $? "$d1$d2"

# --- shutdown --yes --poweroff against a stand-in `orphera` that records its calls: prod5 answering, and not answering
cat > "$T/bin/orphera" <<'STUB'
#!/usr/bin/env bash
echo "$*" | tr '\n' ' ' >> "$STUB_CALLS"; echo >> "$STUB_CALLS"   # one line per call, scripts included
if [ "$1 $2 $3 $4" = "run true --nodes prod5" ] && [ -n "${STUB_CAPI_DOWN:-}" ]; then exit 1; fi
exit 0
STUB
printf '#!/bin/sh\nexit 0\n' > "$T/bin/sleep"; chmod +x "$T/bin/orphera" "$T/bin/sleep"
STUB_CALLS="$T/calls-up"; : > "$STUB_CALLS"; export STUB_CALLS
out=$(PATH="$T/bin:$PATH" "$repo/utils/prod-shutdown.sh" --yes --poweroff 2>&1); rc=$?
[ "$rc" -eq 0 ] && grep -q "k3s-killall.sh" "$STUB_CALLS" && grep -q -- "--nodes prod5 --timeout 300" "$STUB_CALLS"; ok "shutdown: k3s is stopped on prod5 when it answers" $? "$out"
order=$(grep "^shutdown" "$STUB_CALLS" | sed 's/.*--nodes \([a-z0-9]*\).*/\1/' | tr '\n' ' ')
[ "$order" = "prod5 prod4 prod3 prod2 prod1 prod0 " ]; ok "shutdown: the VMs are powered off prod5 first, then compute, then the control nodes in reverse" $? "$order"
STUB_CALLS="$T/calls-down"; : > "$STUB_CALLS"
out=$(STUB_CAPI_DOWN=1 PATH="$T/bin:$PATH" "$repo/utils/prod-shutdown.sh" --yes --poweroff 2>&1); rc=$?
[ "$rc" -eq 0 ] && [[ $out == *"prod5 does not answer: skipped"* ]] && ! grep -q "k3s-killall.sh" "$STUB_CALLS" && ! grep -q "^shutdown .*--nodes prod5" "$STUB_CALLS"; ok "shutdown: a prod5 that does not answer is skipped and not powered off" $? "$out"

# --- Ceph in the shutdown (--ceph): the script it sends to the Ceph admin node, and the startup's undo of it, both
# cut out of the scripts and run against a stand-in `cephadm` that records what it is asked to do. The refusals are
# captured and asserted here, not left to show in the log.
src=$(sed -n "/^CEPH_FLAGS='/,/^echo \"\$(hostname -s): Ceph flags set.*'\$/p" "$repo/utils/prod-shutdown.sh")
[ -n "$src" ] || { echo "FAIL: the Ceph flags script was not found in utils/prod-shutdown.sh"; exit 1; }
eval "$src"
src=$(sed -n "/^CEPH_UNSET='/,/^echo \"CEPH-FLAGS cleared\"'\$/p" "$repo/utils/prod-startup.sh")
[ -n "$src" ] || { echo "FAIL: the Ceph unset script was not found in utils/prod-startup.sh"; exit 1; }
eval "$src"
M="$T/ceph-marker"
flags=${CEPH_FLAGS//@MARKER@/$M}; unset_flags=${CEPH_UNSET//@MARKER@/$M}
mkdir -p "$T/cbin"
cat > "$T/cbin/cephadm" <<'STUB'
#!/usr/bin/env bash
# cephadm shell -- ceph <args>; every call is recorded
[ -z "${STUB_NO_ANSWER:-}" ] || exit 1
echo "$*" >> "$CEPH_LOG"
case "$4 $5" in
  "pg stat") echo "${STUB_PGS:-139 pgs: 139 active+clean; 31 GiB data}" ;;
  "fs ls") [ -z "${STUB_FS:-}" ] || echo "name: $STUB_FS, metadata pool: cephfs.meta, data pools: [cephfs.data ]" ;;
esac
exit 0
STUB
chmod +x "$T/cbin/cephadm"
crun() { PATH="$T/cbin:$PATH" CEPH_LOG="$T/ceph-log" sh -c "$1" 2>&1; }

rm -f "$M"; : > "$T/ceph-log"
out=$(STUB_FS=cephfs crun "$flags"); rc=$?
[ "$rc" -eq 0 ] && [[ $out == *"Ceph flags set"* ]]; ok "shutdown: a healthy cluster gets its flags set" $? "$out"
sets=$(grep -c "ceph osd set " "$T/ceph-log"); [ "$sets" -eq 6 ] && grep -q "ceph osd set pause" "$T/ceph-log" && grep -q "ceph osd set noout" "$T/ceph-log"; ok "shutdown: all six flags are set, noout and pause among them" $? "$(cat "$T/ceph-log")"
grep -q "ceph fs set cephfs down true" "$T/ceph-log"; ok "shutdown: a CephFS file system is set down" $? "$(cat "$T/ceph-log")"
[ "$(cat "$M")" = "fs=cephfs " ]; ok "shutdown: the marker names the file system" $? "$(cat "$M" 2>&1)"

rm -f "$M"; : > "$T/ceph-log"
out=$(STUB_PGS="139 pgs: 100 active+clean, 39 peering; 31 GiB data" crun "$flags"); rc=$?
[ "$rc" -ne 0 ] && [[ $out == *"not active, so it is not stopped"* ]]; ok "shutdown: placement groups that are not active refuse the stop" $? "$out"
! grep -q "ceph osd set" "$T/ceph-log" && [ ! -e "$M" ]; ok "shutdown: a refused stop sets no flag and leaves no marker" $? "$(cat "$T/ceph-log")"
out=$(STUB_NO_ANSWER=1 crun "$flags"); rc=$?
[ "$rc" -ne 0 ] && [[ $out == *"Ceph does not answer"* ]]; ok "shutdown: a cluster that does not answer is refused" $? "$out"

printf 'fs=cephfs \n' > "$M"; : > "$T/ceph-log"
out=$(crun "$unset_flags"); rc=$?
[ "$rc" -eq 0 ] && [[ $out == *"CEPH-FLAGS cleared"* ]]; ok "startup: the flags are cleared when the marker is there" $? "$out"
order=$(grep "ceph osd unset" "$T/ceph-log" | sed 's/.*unset //' | tr '\n' ' ')
[ "$order" = "noout norecover norebalance nobackfill nodown pause " ]; ok "startup: the flags are unset in Ceph's documented order, pause last" $? "$order"
grep -q "ceph fs set cephfs down false" "$T/ceph-log" && [ ! -e "$M" ]; ok "startup: the file system is brought up and the marker removed" $? "$(cat "$T/ceph-log")"
: > "$T/ceph-log"
out=$(crun "$unset_flags"); rc=$?
[ "$rc" -eq 0 ] && [[ $out == *"CEPH-FLAGS none"* ]] && [ ! -s "$T/ceph-log" ]; ok "startup: with no marker nothing is unset (a flag set by hand stays)" $? "$out"
[ "$(grep -h '^CEPH_MARKER=' "$repo/utils/prod-shutdown.sh")" = "$(grep -h '^CEPH_MARKER=' "$repo/utils/prod-startup.sh")" ]; ok "the shutdown and the startup name the same marker file" $?

STUB_CALLS="$T/calls-ceph"; : > "$STUB_CALLS"
out=$(PATH="$T/bin:$PATH" "$repo/utils/prod-shutdown.sh" --yes --poweroff --ceph 2>&1); rc=$?
[ "$rc" -eq 0 ]; ok "shutdown --ceph --poweroff runs" $? "$out"
flags_line=$(grep -n "Ceph flags set" "$STUB_CALLS" | head -1 | cut -d: -f1)
t2=$(grep -n "ceph.target.*--nodes tst2" "$STUB_CALLS" | head -1 | cut -d: -f1)
t1=$(grep -n "ceph.target.*--nodes tst1" "$STUB_CALLS" | head -1 | cut -d: -f1)
t0=$(grep -n "ceph.target.*--nodes tst0" "$STUB_CALLS" | head -1 | cut -d: -f1)
[ -n "$flags_line" ] && [ -n "$t2" ] && [ -n "$t1" ] && [ -n "$t0" ] && [ "$flags_line" -lt "$t2" ] && [ "$t2" -lt "$t1" ] && [ "$t1" -lt "$t0" ]; ok "shutdown --ceph: the flags first, then ceph.target on tst2, tst1 and the admin node tst0 last" $? "$flags_line $t2 $t1 $t0"
mariadb_line=$(grep -n "mariadb.service" "$STUB_CALLS" | tail -1 | cut -d: -f1)
[ -n "$mariadb_line" ] && [ "$mariadb_line" -lt "$flags_line" ]; ok "shutdown --ceph: Ceph is stopped after the prod services" $? "$mariadb_line $flags_line"
order=$(grep "^shutdown" "$STUB_CALLS" | sed 's/.*--nodes \([a-z0-9]*\).*/\1/' | tr '\n' ' ')
[ "$order" = "prod5 prod4 prod3 prod2 prod1 prod0 tst2 tst1 tst0 " ]; ok "shutdown --ceph --poweroff: the Ceph VMs are powered off after the prod VMs, the admin node last" $? "$order"
STUB_CALLS="$T/calls-noceph"; : > "$STUB_CALLS"
PATH="$T/bin:$PATH" "$repo/utils/prod-shutdown.sh" --yes --poweroff >/dev/null 2>&1
! grep -q "ceph.target\|osd set\|--nodes tst" "$STUB_CALLS"; ok "shutdown without --ceph never touches the Ceph nodes" $? "$(grep 'ceph\|tst' "$STUB_CALLS")"
dry=$("$repo/utils/prod-shutdown.sh" --ceph 2>&1); dry0=$("$repo/utils/prod-shutdown.sh" 2>&1)
[[ $dry == *"stage: Ceph on tst0"* ]] && [[ $dry != *"stage: Ceph on tst2"*"stage: Ceph on tst0"*"stage: Ceph on tst1"* ]] && [[ $dry0 != *"Ceph on"* ]]; ok "the dry run lists the Ceph stages only with --ceph" $? "$dry"

if [ "$fails" -eq 0 ]; then echo "test-prod-startup: all $passes checks passed"; else echo "test-prod-startup: $fails failed, $passes passed"; exit 1; fi
