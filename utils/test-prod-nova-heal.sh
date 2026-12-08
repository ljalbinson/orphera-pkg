#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Tests the recovery of the Nova API (utils/prod-nova-heal.sh and the `probe` and `heal` commands of the
# orphera-nova-api helper in manifests/prod_nova_cluster.scala). The helper is cut out of the manifest, rendered
# the way Scala renders it and run here against a stand-in `curl` (a Keystone that issues a token, a Nova API
# whose workers answer 200 or 500, and which a restart repairs) and a stand-in `systemctl`. The script is run
# against a stand-in `orphera` that runs what it is given on this machine. Every failure case is captured and
# its output asserted on. No cloud.
#
#   utils/test-prod-nova-heal.sh
# Exit code 1 if any check fails.
set -u
repo=$(cd "$(dirname "$0")/.." && pwd)
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
fails=0 passes=0
ok() { if [ "$2" -eq 0 ]; then passes=$((passes + 1)); [ -z "${CHECK_VERBOSE:-}" ] || echo "PASS: $1"; else fails=$((fails + 1)); echo "FAIL: $1 ${3:-}"; fi; }

# --- the helper, as the manifest renders it -------------------------------------------------------------------
M="$repo/manifests/prod_nova_cluster.scala"
body=$(sed -n '/private def helper(ip: String): String =/,/""".stripMargin/p' "$M" | sed '1,2d;$d' | sed 's/^ *|//')
[ -n "$body" ] || { echo "FAIL: the helper was not found in $M"; exit 1; }
# Scala's s"""...""": $$ is a dollar sign, \\ a backslash, and the few values are filled in
body=${body//\$\$/\$}
body=${body//\\\\/\\}
body=${body//\$\{adminPassword.reveal\}/admin-pw}
body=${body//\$\{members.size\}/3}
body=${body//\$vip/prod.example}
body=${body//\$apiPort/8774}
body=${body//\$caCert//etc/ca.crt}
body=${body//\$ip/10.10.1.20}
mkdir -p "$T/bin" "$T/state"
printf '%s\n' "$body" > "$T/helper"; chmod +x "$T/helper"
grep -q '\$\$' "$T/helper" && { echo "FAIL: the rendered helper still holds a \$\$"; exit 1; }
sh -n "$T/helper"; ok "the rendered helper is valid shell" $?

# --- stand-ins ----------------------------------------------------------------------------------------------
# curl: Keystone (POST to /auth/tokens) gives a token unless STUB_NO_TOKEN; the Nova API (http://10.10.1.20:8774)
# answers 200 for / and, for flavors and servers, 200 or 500 by the state file "workers" ("ok" or "bad")
cat > "$T/bin/curl" <<'STUB'
#!/usr/bin/env bash
args="$*"
case "$args" in
  *auth/tokens*)
    [ -z "${STUB_NO_TOKEN:-}" ] || exit 7
    printf 'HTTP/1.1 201 Created\r\nX-Subject-Token: tok123\r\n\r\n{}'; exit 0 ;;
esac
echo "$args" >> "$STATE/calls"
code=200
case "$args" in
  *"/v2.1/flavors"*|*"/v2.1/servers"*) [ "$(cat "$STATE/workers")" = ok ] || code=500 ;;
esac
case "$args" in *"-w "*) printf '%s' "$code" ;; esac
exit 0
STUB
cat > "$T/bin/systemctl" <<'STUB'
#!/usr/bin/env bash
echo "systemctl $*" >> "$STATE/calls"
[ "$1 $2" = "restart orphera-nova-api.service" ] || exit 1
[ -z "${STUB_RESTART_DOES_NOT_HELP:-}" ] && echo ok > "$STATE/workers"
exit 0
STUB
chmod +x "$T/bin/curl" "$T/bin/systemctl"
export STATE="$T/state" PATH="$T/bin:$PATH"
workers() { echo "$1" > "$STATE/workers"; : > "$STATE/calls"; }

# --- the helper on the node ---------------------------------------------------------------------------------
workers ok
out=$(sh "$T/helper" probe 2>&1); rc=$?
[ "$rc" -eq 0 ] && [[ $out == *"answered 12 database calls"* ]];                          ok "probe passes when every call answers 200" $? "$out"
[ "$(grep -c '/v2.1/flavors' "$STATE/calls")" -eq 6 ] && [ "$(grep -c '/v2.1/servers' "$STATE/calls")" -eq 6 ]; ok "probe makes six calls to each of flavors and servers" $?

workers bad
out=$(sh "$T/helper" probe 2>&1); rc=$?
[ "$rc" -eq 1 ] && [[ $out == *"GET flavors on 10.10.1.20: HTTP 500"* ]] && [[ $out == *"GET servers on 10.10.1.20: HTTP 500"* ]]; ok "probe fails and names the calls when a worker answers 500" $? "$out"

workers ok
out=$(sh "$T/helper" heal 2>&1); rc=$?
[ "$rc" -eq 0 ] && [[ $out == *"every worker answers"* ]] && ! grep -q 'systemctl' "$STATE/calls"; ok "heal leaves a healthy API alone (no restart)" $? "$out"

workers bad
out=$(sh "$T/helper" heal 2>&1); rc=$?
[ "$rc" -eq 0 ] && [[ $out == *"restarting orphera-nova-api.service"* ]] && [[ $out == *"restarted, every worker answers"* ]] \
  && [ "$(grep -c 'systemctl restart orphera-nova-api.service' "$STATE/calls")" -eq 1 ];  ok "heal restarts the service once when a worker is broken, then it answers" $? "$out"

workers bad
out=$(STUB_RESTART_DOES_NOT_HELP=1 sh "$T/helper" heal 2>&1); rc=$?
[ "$rc" -eq 1 ] && [[ $out == *"HTTP 500"* ]] && [[ $out != *"restarted, every worker answers"* ]]; ok "heal fails when the restart does not repair it" $? "$out"

workers bad
out=$(STUB_NO_TOKEN=1 sh "$T/helper" heal 2>&1); rc=$?
[ "$rc" -eq 1 ] && [[ $out == *"no token from Keystone"* ]] && ! grep -q 'systemctl' "$STATE/calls"; ok "no token: heal fails without restarting anything" $? "$out"

# --- utils/prod-nova-heal.sh --------------------------------------------------------------------------------
# a stand-in orphera that runs the script it is given here, "on" the named node, with the helper at a test path
cat > "$T/bin/orphera" <<'STUB'
#!/usr/bin/env bash
# orphera run sh -c <script> --nodes <n> --timeout <t>
[ "$1 $2 $3" = "run sh -c" ] || exit 2
echo "$4" | grep -q 'orphera-nova-api' || exit 2
echo "$5 $6" >> "$STATE/nodes"
script=${4//\/usr\/local\/sbin\/orphera-nova-api/${HELPER_PATH}}
sh -c "$script"
STUB
chmod +x "$T/bin/orphera"
run() { env NOVA_HEAL_TRIES=3 NOVA_HEAL_PAUSE=0 "$repo/utils/prod-nova-heal.sh" 2>&1; }
export HELPER_PATH="$T/helper"

: > "$STATE/nodes"; workers ok
out=$(run); rc=$?
nodes=$(sed -n 's/^--nodes //p' "$STATE/nodes" | tr -s ' ' | awk '{print $1}' | tr '\n' ' ')
[ "$rc" -eq 0 ] && [[ $out == *"NOVA-API "*" ok"* ]] && [[ $out == *"the Nova API answers on"* ]]; ok "a healthy cloud: the script reports every node ok and changes nothing" $? "$out"
[ "$(wc -l < "$STATE/nodes")" -eq "$(. "$repo/utils/prod-site.sh"; echo "${#PROD_CONTROL_ARR[@]}")" ]; ok "the script visits each control node once" $? "$nodes"

: > "$STATE/nodes"; workers bad
out=$(run); rc=$?
[ "$rc" -eq 0 ] && [[ $out == *"restarting orphera-nova-api.service"* ]]; ok "a broken worker is restarted through the script" $? "$out"

workers bad
out=$(STUB_RESTART_DOES_NOT_HELP=1 run); rc=$?
[ "$rc" -eq 1 ] && [[ $out == *"not healthy (try 3 of 3)"* ]] && [[ $out == *"the Nova API on "*" is not healthy"* ]]; ok "a node that stays broken stops the script with a clear message" $? "$out"

workers ok
out=$(HELPER_PATH="$T/none" run); rc=$?
[ "$rc" -eq 0 ] && [[ $out == *"is not there yet: skipped"* ]]; ok "no helper (Nova not built): skipped, not an error" $? "$out"

out=$("$repo/utils/prod-nova-heal.sh" --script)
[[ $out == *"/usr/local/sbin/orphera-nova-api"* ]] && [[ $out != *"@"* ]]; ok "--script prints the node script with every placeholder filled" $? "$out"

if [ "$fails" -eq 0 ]; then echo "test-prod-nova-heal: all $passes checks passed"; else echo "test-prod-nova-heal: $fails FAILED, $passes passed"; exit 1; fi
