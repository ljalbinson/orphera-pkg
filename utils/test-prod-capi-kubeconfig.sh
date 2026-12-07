#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Tests utils/prod-capi-kubeconfig.sh with a stand-in `orphera`: the kubeconfig is stored when it is missing,
# left alone when it is the same, replaced when prod5's differs, and refused when it is not a kubeconfig or
# names the wrong server (each refusal is captured and asserted, and leaves the store as it was). No lab.
#
#   utils/test-prod-capi-kubeconfig.sh
# Exit code 1 if any check fails.
set -u
repo=$(cd "$(dirname "$0")/.." && pwd)
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
fails=0 passes=0
ok() { if [ "$2" -eq 0 ]; then passes=$((passes + 1)); else fails=$((fails + 1)); echo "FAIL: $1 ${3:-}"; fi; }
has() { grep -qF -- "$2" <<<"$1"; }

mkdir -p "$T/repo/utils" "$T/repo/config" "$T/bin" "$T/state"
cp "$repo/utils/prod-capi-kubeconfig.sh" "$repo/utils/prod-site.sh" "$T/repo/utils/"
cp "$repo/config/prod-site.env" "$T/repo/config/"
cat > "$T/bin/orphera" <<'STUB'
#!/usr/bin/env bash
case "$1" in
  run) printf '[prod5] Running: sh -c base64 -w0 /var/lib/orphera/capi/kubeconfig; echo\n[prod5] %s\n[prod5] exit=0 success=true\n' "$(base64 -w0 "$STATE/kubeconfig")" ;;
  secrets)
    case "$2" in
      list) ls "$STATE/store" 2>/dev/null | tr _ / ;;
      get) cat "$STATE/store/$(tr / _ <<<"$3")" ;;
      rm) rm -f "$STATE/store/$(tr / _ <<<"$3")"; echo "rm $3" >> "$STATE/calls" ;;
      set) mkdir -p "$STATE/store"; cat > "$STATE/store/$(tr / _ <<<"$3")"; echo "set $3" >> "$STATE/calls" ;;
    esac ;;
esac
STUB
chmod +x "$T/bin/orphera"
run() { (cd "$T/repo" && PATH="$T/bin:$PATH" STATE="$T/state" utils/prod-capi-kubeconfig.sh 2>&1); }
good() { printf 'apiVersion: v1\nclusters:\n- cluster:\n    certificate-authority-data: %s\n    server: https://prod5.ljalbinson.com:6443\n  name: default\n' "$(head -c 300 /dev/urandom | base64 -w0)" > "$T/state/kubeconfig"; }
fresh() { rm -rf "$T/state/store" "$T/state/calls"; : > "$T/state/calls"; }

fresh; good
out=$(run); rc=$?
[ $rc -eq 0 ] && has "$out" "stored"; ok "a missing secret is stored" $? "$out"
[ "$(base64 -d < "$T/state/store/prod_capi_kubeconfig")" = "$(cat "$T/state/kubeconfig")" ]; ok "what is stored is the file, as base64" $?
n=$(wc -l < "$T/state/store/prod_capi_kubeconfig"); [ "$n" -eq 1 ]; ok "it is one line" $?

: > "$T/state/calls"
out=$(run); rc=$?
[ $rc -eq 0 ] && has "$out" "up to date"; ok "the same file leaves the secret alone" $? "$out"
[ ! -s "$T/state/calls" ]; ok "and changes nothing" $?

good
out=$(run); rc=$?
[ $rc -eq 0 ] && has "$out" "replacing"; ok "a different file replaces the secret" $? "$out"
grep -qx "rm prod/capi/kubeconfig" "$T/state/calls" && grep -qx "set prod/capi/kubeconfig" "$T/state/calls"; ok "by removing and storing it" $?
[ "$(base64 -d < "$T/state/store/prod_capi_kubeconfig")" = "$(cat "$T/state/kubeconfig")" ]; ok "the new file is what is stored" $?

fresh; printf 'not a kubeconfig at all, but long enough to look like base64 data: %s\n' "$(head -c 300 /dev/urandom | base64 -w0)" > "$T/state/kubeconfig"
out=$(run); rc=$?
[ $rc -eq 1 ] && has "$out" "is not a kubeconfig"; ok "text that is not a kubeconfig is refused" $? "$out"
[ ! -e "$T/state/store" ]; ok "and nothing is stored" $?

fresh; good; sed -i 's#https://prod5.ljalbinson.com:6443#https://127.0.0.1:6443#' "$T/state/kubeconfig"
out=$(run); rc=$?
[ $rc -eq 1 ] && has "$out" "server is not https://prod5.ljalbinson.com:6443"; ok "a kubeconfig for 127.0.0.1 is refused" $? "$out"
[ ! -e "$T/state/store" ]; ok "and nothing is stored then" $?

if [ "$fails" -eq 0 ]; then echo "test-prod-capi-kubeconfig: all $passes checks passed"; else echo "test-prod-capi-kubeconfig: $fails FAILED, $passes passed"; exit 1; fi
