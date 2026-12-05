#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Tests utils/sync-never-reboot.sh with a stand-in `orphera` that answers `nodes --protected`, `nodes
# --unprotected` and records the other calls: a dry run only prints, --apply runs the marker command on the
# protected nodes, --prune also removes it from the others, and a failing orphera makes the script fail.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
T=$(mktemp -d) && trap 'rm -rf "$T"' EXIT
fail=0
ok()  { echo "ok: $1"; }
bad() { echo "FAIL: $1"; fail=1; }
t()   { if eval "$2"; then ok "$1"; else bad "$1"; fi; }

cat >"$T/orphera" <<'STUB'
#!/bin/sh
case "$*" in
  *"nodes --protected"*)   [ -z "$STUB_FAIL" ] || exit 1; printf 'a\nc\n' ;;
  *"nodes --unprotected"*) printf 'b\nd\n' ;;
  *) echo "$*" >>"$STUB_LOG" ;;
esac
STUB
chmod +x "$T/orphera"
export STUB_LOG="$T/log" STUB_FAIL=""
run() { PATH="$T:$PATH" "$here/sync-never-reboot.sh" "$@" 2>&1; }

: >"$STUB_LOG"; out=$(run)
t "dry run names the protected nodes and changes nothing" 'grep -q "protected (2): a, c" <<<"$out" && grep -q "dry run: nothing was changed" <<<"$out" && [ ! -s "$STUB_LOG" ]'
: >"$STUB_LOG"; run --apply >/dev/null
t "--apply creates the marker on the protected nodes only" '[ "$(wc -l <"$STUB_LOG")" -eq 1 ] && grep -q "run sh -c install -D -m 644 /dev/null /etc/orphera-agent/never-reboot --nodes a,c" "$STUB_LOG"'
: >"$STUB_LOG"; run --apply --prune >/dev/null
t "--prune removes it from the others" 'grep -q "rm -f /etc/orphera-agent/never-reboot --nodes b,d" "$STUB_LOG"'
: >"$STUB_LOG"; run --prune >/dev/null
t "--prune without --apply only prints" '[ ! -s "$STUB_LOG" ]'
: >"$STUB_LOG"; run -I other.yaml --apply >/dev/null
t "-I is passed on to orphera" 'grep -q "^-I other.yaml run sh -c" "$STUB_LOG"'
STUB_FAIL=1 run >/dev/null; rc=$?
t "an orphera that fails stops the script" '[ $rc -ne 0 ]'
run --bogus >/dev/null; rc=$?
t "an unknown option exits 2" '[ $rc -eq 2 ]'
exit $fail
