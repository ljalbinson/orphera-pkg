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

if [ "$fails" -eq 0 ]; then echo "test-prod-startup: all $passes checks passed"; else echo "test-prod-startup: $fails failed, $passes passed"; exit 1; fi
