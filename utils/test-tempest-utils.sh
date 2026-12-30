#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Tests utils/tempest-check.sh, tempest-start.sh and tempest-progress.sh. `orphera run` is a stand-in that runs the
# command here, and the OpenStack client, systemctl, systemd-run and orphera-tempest are stand-ins too, so the
# programs the scripts send to prod0 run for real against a made-up cloud: a good cloud, then each thing that can be
# wrong with it. Provoked failures are captured and asserted here, not left in the output.
#
#   utils/test-tempest-utils.sh
# Exit code 1 if any check fails.
set -u
repo=$(cd "$(dirname "$0")/.." && pwd)
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
fails=0 passes=0
ok() { if [ "$2" -eq 0 ]; then passes=$((passes + 1)); [ -z "${CHECK_VERBOSE:-}" ] || echo "PASS: $1"; else fails=$((fails + 1)); echo "FAIL: $1 ${3:-}"; fi; }

mkdir -p "$T/bin" "$T/opt/venv/bin" "$T/sbin" "$T/state/workspace/etc"
ln -s "$(command -v python3)" "$T/opt/venv/bin/python"
echo "OS_AUTH_URL=x" > "$T/env"
printf -- '- username: tempest\n  project_name: tempest\n- username: tempest-alt\n  project_name: tempest-alt\n' > "$T/state/workspace/etc/accounts.yaml"
export TEMPEST_VENV=$T/opt TEMPEST_STATE=$T/state TEMPEST_ENV=$T/env TEMPEST_SBIN=$T/sbin PATH="$T/bin:$PATH"
export FAKE_SCN="$T/scn.json" SDRUN_LOG="$T/sdrun"

cat > "$T/bin/orphera" <<'STUB'
#!/usr/bin/env bash
[ "${ORPHERA_DOWN:-}" != 1 ] || exit 1
echo "Running: $*"
while [ "$1" != "--" ]; do shift; done; shift
"$@" 2>&1 | sed 's/^/[prod0] /'
echo "[prod0] exit=0 success=true"
STUB
cat > "$T/bin/systemctl" <<'STUB'
#!/usr/bin/env bash
st=${SYSTEMCTL_STATE:-inactive}
unit=${!#}
if [ -n "${SYSTEMCTL_UNIT:-}" ] && [ "$unit" != "$SYSTEMCTL_UNIT" ]; then st=inactive; fi
if [ "$2" = "--quiet" ]; then [ "$st" = active ]; exit; fi
echo "$st"; [ "$st" = active ]
STUB
cat > "$T/bin/systemd-run" <<'STUB'
#!/usr/bin/env bash
[ "${SDRUN_FAIL:-}" != 1 ] || exit 1
echo "$*" >> "$SDRUN_LOG"
for a in "$@"; do case "$a" in --property=StandardOutput=append:*) : > "${a#--property=StandardOutput=append:}" ;; esac; done
STUB
cat > "$T/sbin/orphera-tempest" <<'STUB'
#!/usr/bin/env bash
if [ "$1" = failing ]; then printf '%s\n' "${FAILING:-}"; fi
STUB
cat > "$T/sbin/orphera-tempest-fixtures" <<'STUB'
#!/usr/bin/env bash
[ "${FIX_RC:-0}" -eq 0 ] || echo "quota volumes is 5"
exit "${FIX_RC:-0}"
STUB
cat > "$T/opt/venv/bin/openstack" <<'STUB'
#!/usr/bin/env python3
import json, os, sys
a = sys.argv[1:]
a = a[:a.index('-f')] if '-f' in a else a
scn = json.load(open(os.environ['FAKE_SCN']))
key = ' '.join(a)
if key in scn.get('_fail', []):
    sys.stderr.write('stand-in: %s failed\n' % key); sys.exit(1)
print(json.dumps(scn.get(key, [])))
STUB
chmod +x "$T"/bin/* "$T"/sbin/* "$T/opt/venv/bin/openstack"

# the scenario: a good cloud; each test changes one thing. mk 'key=json' ...
mk() { python3 - "$@" <<'PY'
import json, sys
def svc(b, hosts, up=True): return [{'Binary': b, 'Host': h, 'Status': 'enabled', 'State': 'up' if up else 'down'} for h in hosts]
def agent(b, hosts): return [{'Binary': b, 'Host': h, 'Alive': True, 'State': 'UP'} for h in hosts]
h3 = ['prod0', 'prod1', 'prod2']
s = {'compute service list': svc('nova-scheduler', h3) + svc('nova-conductor', h3) + svc('nova-compute', ['prod3', 'prod4']),
     'volume service list': svc('cinder-scheduler', h3) + svc('cinder-volume', h3) + svc('cinder-backup', h3),
     'network agent list': agent('neutron-l3-agent', h3) + agent('neutron-dhcp-agent', h3) + agent('neutron-openvswitch-agent', h3 + ['prod3', 'prod4']),
     'image list': [{'Name': 'cirros-0.6.3-tempest', 'Status': 'active'}, {'Name': 'trove-guest', 'Status': 'active'}]}
for kv in sys.argv[1:]:
    k, v = kv.split('=', 1)
    s[k] = json.loads(v)
json.dump(s, open(__import__('os').environ['FAKE_SCN'], 'w'))
PY
}
check() { "$repo/utils/tempest-check.sh" 2>&1; }

echo "tempest-check.sh"
mk; out=$(check); rc=$?
[ $rc -eq 0 ] && [[ $out == *READY* && $out != *"NOT READY"* && $out != *FAIL* ]]; ok "a good cloud is READY, exit 0" $? "$out"
[[ $out != *"[prod0]"* && $out != *"Running:"* && $out != *"exit="* ]]; ok "the output has no [prod0] prefix, command echo or exit line" $? "$out"
mk 'volume service list=[]'; out=$(check); rc=$?
[ $rc -eq 1 ] && [[ $out == *"NOT READY"* && $out == *"cinder-backup 0 of 3"* ]]; ok "missing cinder-backup: not ready, says how many" $? "$out"
mk 'compute service list=[{"Binary":"nova-compute","Host":"prod4","State":"down"}]'; out=$(check); rc=$?
[ $rc -eq 1 ] && [[ $out == *"nova-compute on prod4"* ]]; ok "a service that is down is named" $? "$out"
mk 'server list --project tempest=[{"ID":"abc","Status":"SHUTOFF"}]'; out=$(check); rc=$?
[ $rc -eq 1 ] && [[ $out == *"FAIL  the project tempest is empty: server abc (SHUTOFF)"* && $out == *"ok    the project tempest-alt is empty"* ]]; ok "a server left in tempest is named; tempest-alt is still ok" $? "$out"
mk 'volume list --project tempest-alt=[{"ID":"v1","Status":"in-use"}]'; out=$(check)
[[ $out == *"the project tempest-alt is empty: volume v1 (in-use)"* ]]; ok "a volume left in tempest-alt is named" $? "$out"
mk 'volume snapshot list --project tempest=[{"ID":"s1","Status":"backing-up"}]'; out=$(check)
[[ $out == *"snapshot s1 (backing-up)"* ]]; ok "a snapshot left behind is named" $? "$out"
mk 'volume backup list --all-projects=[{"ID":"b1","Status":"error"}]'; out=$(check); rc=$?
[ $rc -eq 1 ] && [[ $out == *"b1 (error)"* ]]; ok "a backup in error blocks" $? "$out"
mk 'volume backup list --all-projects=[{"ID":"b2","Status":"available"}]'; out=$(check); rc=$?
[ $rc -eq 0 ]; ok "an available backup does not" $? "$out"
mk 'image list=[{"Name":"tempest-test-446182765","Status":"queued"}]'; out=$(check); rc=$?
[ $rc -eq 1 ] && [[ $out == *"tempest-test-446182765 (queued)"* && $out == *"openstack image delete"* ]]; ok "a tempest-test image is named, with the command to delete it" $? "$out"
mk; out=$(SYSTEMCTL_STATE=active check); rc=$?
[ $rc -eq 1 ] && [[ $out == *"orphera-tempest-full is active"* ]]; ok "a running unit blocks" $? "$out"
printf -- '- username: tempest\n' > "$T/state/workspace/etc/accounts.yaml"; out=$(check); rc=$?
[ $rc -eq 1 ] && [[ $out == *"it lists 1"* ]]; ok "one account in accounts.yaml blocks" $? "$out"
printf -- '- username: tempest\n- username: tempest-alt\n' > "$T/state/workspace/etc/accounts.yaml"
mk; out=$(FIX_RC=1 check); rc=$?
[ $rc -eq 1 ] && [[ $out == *"fixtures are as wanted"*"apply manifests/prod_tempest_install.scala"* ]]; ok "fixtures that differ block, with what to do" $? "$out"
mk '_fail=["volume service list"]'; out=$(check); rc=$?
[ $rc -eq 1 ] && [[ $out == *"FAIL  the services: openstack volume service list"* && $out != *"READY"$'\n' ]] && [[ $out == *"NOT READY"* ]]; ok "a failing client call is a failed check, not a crash" $? "$out"
mk; out=$(ORPHERA_DOWN=1 check); rc=$?
[ $rc -eq 2 ] && [[ $out == *"no answer"* ]]; ok "prod0 not answering: exit 2 and says so" $? "$out"
out=$("$repo/utils/tempest-check.sh" --bogus 2>&1); rc=$?
[ $rc -eq 2 ] && [[ $out == *"unknown argument"* ]]; ok "an unknown argument is refused" $? "$out"
out=$("$repo/utils/tempest-check.sh" --help); rc=$?
[ $rc -eq 0 ] && [[ $out == *"Usage:"* && $out != *"set -uo"* ]]; ok "--help prints the header" $? "$out"

echo "tempest-start.sh"
start() { "$repo/utils/tempest-start.sh" "$@" 2>&1 </dev/null; }
mk; rm -f "$SDRUN_LOG" "$T"/state/full*
out=$(start --yes); rc=$?
[ $rc -eq 0 ] && [[ $out == *"log $T/state/full.log"* ]] && [ -f "$T/state/full.log" ]; ok "with no log yet the first one is full.log" $? "$out"
[[ $(cat "$SDRUN_LOG") == *"--unit=orphera-tempest-full --collect"*"StandardOutput=append:$T/state/full.log"*"StandardError=append:$T/state/full.log"*"$T/sbin/orphera-tempest full" ]]; ok "the unit is started with the log for both outputs and the full command" $? "$(cat "$SDRUN_LOG")"
[[ $(cat "$T/state/full.log.started") =~ ^[0-9]{9,}$ ]]; ok "the start time is left in <log>.started" $? "$(cat "$T/state/full.log.started")"
: > "$T/state/full2.log"; rm -f "$SDRUN_LOG"
out=$(start --yes); rc=$?
[ $rc -eq 0 ] && [[ $out == *"full3.log"* ]]; ok "the next log is one past the highest (full.log, full2.log: full3.log)" $? "$out"
[[ $out == *"tempest-progress.sh"* ]]; ok "it says how to look at progress" $? "$out"
rm -f "$SDRUN_LOG"; out=$(start --yes --log full9.log); rc=$?
[ $rc -eq 0 ] && [ -f "$T/state/full9.log" ] && [[ $out == *"full9.log"* ]]; ok "--log names the log" $? "$out"
rm -f "$SDRUN_LOG"; out=$(start --yes --log full2.log); rc=$?
[ $rc -eq 1 ] && [[ $out == *"exists: a run needs a log of its own"* ]] && [ ! -e "$SDRUN_LOG" ] && [ ! -e "$T/state/full2.log.started" ]; ok "an existing log is refused and nothing is started" $? "$out"
for bad in ../x.log 'a b.log' notalog .hidden.log; do
  out=$(start --yes --log "$bad"); rc=$?
  [ $rc -eq 1 ] && [[ $out == *"not a plain file name"* || $out == *"must end in .log"* ]] && [ ! -e "$SDRUN_LOG" ]; ok "--log '$bad' is refused" $? "$out"
done
mk 'volume service list=[]'; rm -f "$SDRUN_LOG"
out=$(start --yes); rc=$?
[ $rc -eq 1 ] && [[ $out == *"NOT READY"* && $out == *"the cloud is not ready"* ]] && [ ! -e "$SDRUN_LOG" ]; ok "a cloud that is not ready is not started" $? "$out"
out=$(start --yes --skip-check --log full10.log); rc=$?
[ $rc -eq 0 ] && [ -e "$SDRUN_LOG" ]; ok "--skip-check starts without the check" $? "$out"
mk; rm -f "$SDRUN_LOG"
out=$(SYSTEMCTL_STATE=active start --yes --skip-check); rc=$?
[ $rc -eq 1 ] && [[ $out == *"already running"* ]] && [ ! -e "$SDRUN_LOG" ]; ok "a unit that is running is not started again" $? "$out"
out=$(SDRUN_FAIL=1 start --yes --skip-check --log full11.log); rc=$?
[ $rc -eq 1 ] && [[ $out == *"systemd-run failed"* ]] && [ ! -e "$T/state/full11.log.started" ]; ok "a failing systemd-run is reported and leaves no start time" $? "$out"
out=$(start); rc=$?
[ $rc -eq 1 ] && [[ $out == *"no terminal"* ]]; ok "without --yes and a terminal it does not start" $? "$out"
out=$(ORPHERA_DOWN=1 start --yes --skip-check --log full12.log); rc=$?
[ $rc -eq 1 ] && [[ $out == *"no answer"* ]]; ok "prod0 not answering: not started, says so" $? "$out"
out=$("$repo/utils/tempest-start.sh" --help); [[ $out == *"Usage:"* && $out != *"set -uo"* ]]; ok "--help prints the header" $? "$out"

echo "tempest-progress.sh"
prog() { "$repo/utils/tempest-progress.sh" "$@" 2>&1; }
rm -f "$T"/state/full*
out=$(prog); rc=$?
[ $rc -eq 3 ] && [[ $out == *"no log"* ]]; ok "no run: exit 3 and says so" $? "$out"
cat > "$T/state/full3.log" <<'LOG'
{0} tempest.api.compute.test_a.A.test_one[id-1] [1.5s] ... ok
{0} tempest.api.compute.test_a.A.test_two[id-2] [2.5s] ... ok
{0} setUpClass (tempest.api.compute.test_b.B) ... SKIPPED: not configured
{0} tempest.api.volume.test_c.C.test_three[id-3] [0.5s] ... ok
{0} tempest.api.volume.test_c.C.test_four[id-4] [9.5s] ... FAILED
{0} tempest.api.volume.test_c.C.test_five[id-5] [3.5s] ... 
LOG
echo $(( $(date +%s) - 600 )) > "$T/state/full3.log.started"
out=$(SYSTEMCTL_STATE=active prog --expected 10); rc=$?
[ $rc -eq 0 ] && [[ $out == *"unit: running"* && $out == *"running for 0:10:"* ]]; ok "a run going: running, how long, exit 0" $? "$out"
[[ $out == *"tests: 5 of about 10 (50%): 3 passed, 1 skipped, 1 failed"* ]]; ok "the tests so far are counted, with the percentage" $? "$out"
[[ $out == *"failed so far: tempest.api.volume.test_c.C.test_four[id-4]"* ]]; ok "the failed test is named" $? "$out"
[[ $out == *"estimate: about 0:10:"* && $out == *"(a guess)"* ]]; ok "a time left is estimated from the rate" $? "$out"
[[ $out == *"last line: {0} tempest.api.volume.test_c.C.test_five[id-5]"* ]]; ok "the last line of the log is shown" $? "$out"
[[ $out != *PROGRESS* ]]; ok "no internal marker is shown" $? "$out"
out=$(prog --expected 10); rc=$?
[ $rc -eq 1 ] && [[ $out == *"not running (inactive)"* && $out == *"has no Totals"* ]]; ok "a log with no Totals and no unit: stopped, exit 1" $? "$out"
cat >> "$T/state/full3.log" <<'LOG'

======
Totals
======
Ran: 5 tests in 100.0 sec.
 - Passed: 3
 - Skipped: 1
 - Expected Fail: 0
 - Unexpected Success: 0
 - Failed: 1
Sum of execute time for each test: 99.0 sec.
LOG
out=$(FAILING='tempest.api.volume.test_c.C.test_four[id-4]' prog); rc=$?
[ $rc -eq 1 ] && [[ $out == *"finished; the Totals:"* && $out == *"- Passed: 3"* && $out == *"- Failed: 1"* ]]; ok "a finished run prints the Totals; exit 1 with a failed test" $? "$out"
[[ $out == *"failing tests:"*"  tempest.api.volume.test_c.C.test_four[id-4]"* ]]; ok "and the failing tests" $? "$out"
sed -i 's/ - Failed: 1/ - Failed: 0/; s/FAILED/ok/' "$T/state/full3.log"
out=$(FAILING= prog); rc=$?
[ $rc -eq 0 ] && [[ $out == *"failing tests: none"* ]]; ok "a clean finished run: none failing, exit 0" $? "$out"
echo 'x' > "$T/state/full4.log"; out=$(prog --log full3.log)
[[ $out == *"full3.log"* && $out == *"Totals"* ]]; ok "--log reads that log, not the newest" $? "$out"
out=$(prog --log nolog.log); rc=$?
[ $rc -eq 3 ]; ok "a log that does not exist: exit 3" $? "$out"
out=$(ORPHERA_DOWN=1 prog); rc=$?
[ $rc -eq 2 ] && [[ $out == *"no answer"* ]]; ok "prod0 not answering: exit 2" $? "$out"
out=$(prog --expected abc); rc=$?
[ $rc -eq 2 ] && [[ $out == *"needs a number"* ]]; ok "a bad --expected is refused" $? "$out"
out=$(prog --log ../x); rc=$?
[ $rc -eq 2 ] && [[ $out == *"not a plain file name"* ]]; ok "a path as --log is refused" $? "$out"
out=$("$repo/utils/tempest-progress.sh" --help); [[ $out == *"Usage:"* && $out != *"set -uo"* ]]; ok "--help prints the header" $? "$out"

echo "the verbs (octavia, designate, trove, magnum)"
mk; rm -f "$SDRUN_LOG" "$T"/state/*.log "$T"/state/*.started
: > "$T/state/full9.log"
out=$(start --verb octavia --yes); rc=$?
[ $rc -eq 0 ] && [[ $out == *"log $T/state/octavia.log"* ]] && [ -f "$T/state/octavia.log" ] && [[ $out == *"several hours"* && $out == *"tempest-progress.sh --verb octavia"* ]]; ok "octavia: the first log is octavia.log (the full logs do not count), and it says how to look at it" $? "$out"
[[ $(cat "$SDRUN_LOG") == *"--unit=orphera-tempest-octavia --collect"*"StandardOutput=append:$T/state/octavia.log"*"$T/sbin/orphera-tempest octavia" ]]; ok "octavia: the unit orphera-tempest-octavia runs orphera-tempest octavia" $? "$(cat "$SDRUN_LOG")"
[ -f "$T/state/octavia.log.started" ]; ok "octavia: the start time is left in octavia.log.started" $?
rm -f "$SDRUN_LOG"; out=$(start --verb octavia --yes); rc=$?
[ $rc -eq 0 ] && [[ $out == *"octavia2.log"* ]]; ok "octavia: the next log is octavia2.log" $? "$out"
rm -f "$SDRUN_LOG"; out=$(start --verb designate --yes); rc=$?
[ $rc -eq 0 ] && [[ $out == *"designate.log"* && $(cat "$SDRUN_LOG") == *"--unit=orphera-tempest-designate "* && $(cat "$SDRUN_LOG") == *"orphera-tempest designate" ]]; ok "designate: its own log and unit" $? "$out"
rm -f "$SDRUN_LOG"; out=$(start --verb trove --yes); rc=$?
[ $rc -eq 0 ] && [[ $out == *"log $T/state/trove.log"* && $out == *"database instance"* && $out == *"tempest-progress.sh --verb trove"* && $(cat "$SDRUN_LOG") == *"--unit=orphera-tempest-trove --collect"* && $(cat "$SDRUN_LOG") == *"orphera-tempest trove" ]]; ok "trove: its own log and unit, and it says how to look at it" $? "$out"
rm -f "$SDRUN_LOG"; out=$(SYSTEMCTL_STATE=active SYSTEMCTL_UNIT=orphera-tempest-trove start --verb octavia --yes --skip-check); rc=$?
[ $rc -eq 1 ] && [[ $out == *"orphera-tempest-trove is already running"* ]] && [ ! -e "$SDRUN_LOG" ]; ok "a running trove run blocks the octavia run (they share the accounts)" $? "$out"
out=$(SYSTEMCTL_STATE=active SYSTEMCTL_UNIT=orphera-tempest-trove check); rc=$?
[ $rc -eq 1 ] && [[ $out == *"orphera-tempest-trove is active"* ]]; ok "tempest-check.sh sees a running trove run" $? "$out"
rm -f "$SDRUN_LOG"; out=$(SYSTEMCTL_STATE=active SYSTEMCTL_UNIT=orphera-tempest-full start --verb octavia --yes --skip-check); rc=$?
[ $rc -eq 1 ] && [[ $out == *"orphera-tempest-full is already running"* ]] && [ ! -e "$SDRUN_LOG" ]; ok "a running full run blocks the octavia run (they share the accounts)" $? "$out"
out=$(SYSTEMCTL_STATE=active SYSTEMCTL_UNIT=orphera-tempest-octavia check); rc=$?
[ $rc -eq 1 ] && [[ $out == *"orphera-tempest-octavia is active"* ]]; ok "tempest-check.sh sees a running octavia run" $? "$out"
rm -f "$SDRUN_LOG"; out=$(start --verb magnum --yes); rc=$?
[ $rc -eq 0 ] && [[ $out == *"log $T/state/magnum.log"* && $out == *"Kubernetes cluster"* && $out == *"tempest-progress.sh --verb magnum"* && $(cat "$SDRUN_LOG") == *"--unit=orphera-tempest-magnum --collect"* && $(cat "$SDRUN_LOG") == *"orphera-tempest magnum" ]]; ok "magnum: the unit orphera-tempest-magnum runs orphera-tempest magnum and the log is magnum.log" $? "$out"
rm -f "$SDRUN_LOG"; out=$(start --verb swift --yes); rc=$?
[ $rc -eq 0 ] && [[ $out == *"log $T/state/swift.log"* && $out == *"tempest-progress.sh --verb swift"* && $(cat "$SDRUN_LOG") == *"--unit=orphera-tempest-swift --collect"* && $(cat "$SDRUN_LOG") == *"orphera-tempest swift" ]]; ok "swift: the unit orphera-tempest-swift runs orphera-tempest swift and the log is swift.log" $? "$out"
out=$(start --verb nova --yes); rc=$?
[ $rc -eq 1 ] && [[ $out == *"--verb is full, designate, octavia, trove, magnum or swift"* ]]; ok "start: another verb is refused" $? "$out"
out=$(prog --verb nova); rc=$?
[ $rc -eq 2 ] && [[ $out == *"--verb is full, designate, octavia, trove, magnum or swift"* ]]; ok "progress: another verb is refused" $? "$out"
rm -f "$T"/state/*.log "$T"/state/*.started
: > "$T/state/full9.log"
out=$(prog --verb octavia); rc=$?
[ $rc -eq 3 ] && [[ $out == *"no log"*"octavia*.log"* || $out == *"no log (octavia*.log)"* ]]; ok "progress octavia: the full logs are not its logs: exit 3" $? "$out"
cat > "$T/state/octavia2.log" <<'LOG'
{0} octavia_tempest_plugin.tests.api.v2.test_flavor.FlavorAPITest.test_flavor_show [0.2s] ... ok
{0} octavia_tempest_plugin.tests.api.v2.test_load_balancer.LoadBalancerAPITest.test_load_balancer_ipv4_create [464.1s] ... ok
{0} setUpClass (octavia_tempest_plugin.tests.api.v2.test_pool.PoolAPITest) ... SKIPPED: not configured
LOG
echo $(( $(date +%s) - 600 )) > "$T/state/octavia2.log.started"
out=$(SYSTEMCTL_STATE=active SYSTEMCTL_UNIT=orphera-tempest-octavia prog --verb octavia); rc=$?
[ $rc -eq 0 ] && [[ $out == *"unit: running"* && $out == *"octavia2.log"* && $out == *"tests: 3 of about 590 (0%): 2 passed, 1 skipped, 0 failed"* ]]; ok "progress octavia: reads its newest log and its unit, expects 590 tests by default" $? "$out"
out=$(SYSTEMCTL_STATE=active SYSTEMCTL_UNIT=orphera-tempest-full prog --verb octavia); rc=$?
[[ $out == *"not running"* ]]; ok "progress octavia: a running full unit is not the octavia run" $? "$out"
cat > "$T/state/trove.log" <<'LOG'
{0} trove_tempest_plugin.tests.scenario.test_instance_basic.TestInstanceBasicMySQL.test_database_access [96.4s] ... ok
{0} setUpClass (trove_tempest_plugin.tests.scenario.test_instance_basic.TestInstanceBasicMariaDB) ... SKIPPED: Datastore mariadb is not enabled.
LOG
echo $(( $(date +%s) - 300 )) > "$T/state/trove.log.started"
out=$(SYSTEMCTL_STATE=active SYSTEMCTL_UNIT=orphera-tempest-trove prog --verb trove); rc=$?
[ $rc -eq 0 ] && [[ $out == *"unit: running"* && $out == *"trove.log"* && $out == *"tests: 2 of about 13 (15%): 1 passed, 1 skipped, 0 failed"* ]]; ok "progress trove: reads its log and its unit, expects 13 tests by default" $? "$out"

if [ "$fails" -eq 0 ]; then echo "test-tempest-utils: all $passes checks passed"; else echo "test-tempest-utils: $fails of $((passes + fails)) checks FAILED"; fi
[ "$fails" -eq 0 ]
