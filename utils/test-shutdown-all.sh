#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Tests utils/shutdown-all.sh against stand-ins for the scripts it runs (stop-vm.sh, prod-shutdown.sh,
# lab-shutdown.sh, vmctl.sh) and for `orphera nodes`: the dry run changes nothing, the stages come in the right order,
# the machine the script runs on is left out, --keep-ceph keeps the Ceph VMs out of the sweep, the options pass
# through, and a stage that fails stops everything after it (the failure is provoked, captured and asserted here).
# No lab.
#
#   utils/test-shutdown-all.sh
# Exit code 1 if any check fails.
set -u
repo=$(cd "$(dirname "$0")/.." && pwd)
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
fails=0 passes=0
ok() { if [ "$2" -eq 0 ]; then passes=$((passes + 1)); [ -z "${CHECK_VERBOSE:-}" ] || echo "PASS: $1"; else fails=$((fails + 1)); echo "FAIL: $1 ${3:-}"; fi; }

mkdir -p "$T/utils" "$T/bin"
for s in stop-vm.sh prod-shutdown.sh lab-shutdown.sh vmctl.sh; do
  cat > "$T/utils/$s" <<'STUB'
#!/usr/bin/env bash
echo "$(basename "$0") $*" >> "$CALLS"
[ "$(basename "$0")" != "${FAIL:-}" ] || { echo "stand-in failure" >&2; exit 1; }
if [ "$(basename "$0") $1" = "vmctl.sh list" ] && [ -n "${STUB_RUNNING:-}" ]; then printf 'gs1  scala0  running  8  16G\ngs2  tst15  running  4  8G\ngs2  tst40  shut off  4  8G\n'; fi
exit 0
STUB
  chmod +x "$T/utils/$s"
done
cat > "$T/bin/orphera" <<'STUB'
#!/usr/bin/env bash
# orphera nodes --node-groups <groups>
case "$3" in
  k8s,openstack) printf 'tst30\ntst31\ntst6\ntst10\n' ;;
  all) printf 'tst0\ntst1\ntst2\ntst15\ntst30\ntst6\nprod0\nlu0\n' ;;
  ceph) printf 'tst0\ntst1\ntst2\n' ;;
esac
STUB
chmod +x "$T/bin/orphera"
export CALLS="$T/calls"
run() { : > "$CALLS"; PATH="$T/bin:$PATH" SHUTDOWN_UTILS="$T/utils" SHUTDOWN_SELF="${SELF:-scala0}" "$repo/utils/shutdown-all.sh" "$@" 2>&1; }

out=$(run); rc=$?
[ "$rc" -eq 0 ] && [ ! -s "$CALLS" ]; ok "the dry run succeeds and runs none of the scripts" $? "$out $(cat "$CALLS")"
a=$(grep -n "stage: the VMs that use" <<<"$out" | cut -d: -f1); b=$(grep -n "stage: the prod cloud and the Ceph" <<<"$out" | cut -d: -f1)
c=$(grep -n "stage: the lab stacks" <<<"$out" | cut -d: -f1); d=$(grep -n "stage: every VM still running" <<<"$out" | cut -d: -f1)
[ -n "$a" ] && [ -n "$b" ] && [ -n "$c" ] && [ -n "$d" ] && [ "$a" -lt "$b" ] && [ "$b" -lt "$c" ] && [ "$c" -lt "$d" ]; ok "the dry run lists the four stages in order" $? "$out"
[[ $out == *"VMs: tst30 tst31 tst6 tst10"* ]]; ok "the dry run names the VMs of the first stage" $? "$out"

out=$(run --yes); rc=$?
[ "$rc" -eq 0 ]; ok "--yes runs" $? "$out"
order=$(awk '{print $1 ($0 ~ /node-groups k8s,openstack/ ? "(consumers)" : ($0 ~ /node-groups all/ ? "(sweep)" : ""))}' "$CALLS" | tr '\n' ' ')
[ "$order" = "stop-vm.sh(consumers) prod-shutdown.sh lab-shutdown.sh stop-vm.sh(sweep) vmctl.sh " ]; ok "the scripts run in the order: consumers, prod and Ceph, lab, sweep, report" $? "$order"
grep -q "^prod-shutdown.sh --yes --poweroff --ceph$" "$CALLS"; ok "prod-shutdown.sh gets --yes --poweroff --ceph" $? "$(cat "$CALLS")"
grep -q "^lab-shutdown.sh --yes --poweroff$" "$CALLS"; ok "lab-shutdown.sh gets --yes --poweroff" $? "$(cat "$CALLS")"
grep -q "^stop-vm.sh --parallel 10 --wait 300 --node-groups all$" "$CALLS"; ok "the sweep is stop-vm.sh --parallel 10 --wait 300 --node-groups all, with no --force" $? "$(cat "$CALLS")"
! grep -q -- "--force" "$CALLS"; ok "no stage uses --force" $? "$(cat "$CALLS")"
[[ $out == *"no VM is running"* ]]; ok "the report says no VM is running when none is" $? "$out"

out=$(SELF=tst15 run --yes); rc=$?
grep -q "^stop-vm.sh .*--node-groups all --exclude-nodes tst15$" "$CALLS" && ! grep -q "node-groups k8s,openstack --exclude" "$CALLS"; ok "the machine the script runs on (a member of all) is left out of the sweep only" $? "$(cat "$CALLS")"

out=$(run --yes --keep-ceph); rc=$?
grep -q "^prod-shutdown.sh --yes --poweroff$" "$CALLS" && grep -q "^stop-vm.sh .*--node-groups all --exclude-nodes tst0,tst1,tst2$" "$CALLS"; ok "--keep-ceph: no --ceph for prod, and the Ceph VMs are left out of the sweep" $? "$(cat "$CALLS")"

out=$(run --yes --allow-instances --allow-jobs --wait 90); rc=$?
grep -q "^prod-shutdown.sh --yes --poweroff --ceph --allow-instances$" "$CALLS" && grep -q "^lab-shutdown.sh --yes --poweroff --allow-jobs$" "$CALLS" && [ "$(grep -c -- "--wait 90" "$CALLS")" -eq 2 ]; ok "--allow-instances, --allow-jobs and --wait pass through" $? "$(cat "$CALLS")"

out=$(FAIL=prod-shutdown.sh run --yes); rc=$?
[ "$rc" -ne 0 ] && [[ $out == *"stage failed: the prod cloud"* ]] && ! grep -q "^lab-shutdown.sh\|node-groups all\|^vmctl.sh" "$CALLS"; ok "a failing prod stage stops everything after it" $? "$out $(cat "$CALLS")"
out=$(FAIL=stop-vm.sh run --yes); rc=$?
[ "$rc" -ne 0 ] && [[ $out == *"stage failed: the VMs that use"* ]] && [ "$(wc -l < "$CALLS")" -eq 1 ]; ok "a failing first stage runs nothing else" $? "$out $(cat "$CALLS")"

out=$(STUB_RUNNING=1 run --yes); rc=$?
[[ $out == *"scala0  running"* ]] && [[ $out == *"2 VM(s) are still running"* ]] && [[ $out != *"tst40"* ]]; ok "the report lists the VMs still running and not the ones that are off" $? "$out"

out=$(run --bogus); rc=$?
[ "$rc" -eq 2 ] && [[ $out == *"unknown option"* ]]; ok "an unknown option is a usage error" $? "$out"
out=$(run --wait abc); rc=$?
[ "$rc" -eq 2 ] && [[ $out == *"--wait needs a number"* ]]; ok "a --wait that is not a number is a usage error" $? "$out"
out=$("$repo/utils/shutdown-all.sh" -h); [[ $out == *"Usage:  utils/shutdown-all.sh"* ]] && [[ $out != *"set -uo"* ]]; ok "-h prints the header" $? "$out"

if [ "$fails" -eq 0 ]; then echo "test-shutdown-all: all $passes checks passed"; else echo "test-shutdown-all: $fails failed, $passes passed"; exit 1; fi
