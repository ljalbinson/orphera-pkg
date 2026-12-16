#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Fails if a tracked file looks like it holds a credential: a lab password in the
# old published style, a quoted cephx key, or a PEM private key. Secrets belong in
# the store (`orphera secrets ...`), never in the repository, which is public.
#
#   utils/check-no-secrets.sh        (also: make check-secrets)
#
# Prose that discusses these patterns lives in the files excluded below.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1

EXCLUDE=(':!CHANGELOG.md' ':!README.md' ':!docs/TESTS.md' ':!docs/ROTATING-LAB-SECRETS.md' ':!utils/check-no-secrets.sh')
fail=0
scan() {   # scan DESCRIPTION REGEX
  local out rc
  # -e: a pattern may begin with a dash. git grep exits 1 for no match and 2 or more for an error, which fails.
  out=$(git grep -nE -e "$2" -- . "${EXCLUDE[@]}"); rc=$?
  if [ "$rc" -gt 1 ]; then echo "ERROR: git grep failed on the pattern for $1" >&2; fail=1; return; fi
  out=$(printf '%s' "$out" | cut -c1-110)
  if [ -n "$out" ]; then
    echo "FOUND: $1" >&2
    echo "$out" | sed 's/^/  /' >&2
    fail=1
  fi
}

scan "a lab password in the old published style (orphera-test-...-password)" 'orphera-test-[a-z-]*-(password|pass|key)'
scan "a quoted cephx key" "['\"]AQ[A-Za-z0-9+/]{30,}={0,2}"
# A key's header ends its line (a PEM file) or is followed by the key (a string with \n or base64 after it).
# A header alone (a check that a stored secret starts with it, or a grep for it) is not a key: it is not
# framed by dashes on both sides, or the string closes right after it.
scan "a PEM private key" "-----BEGIN (RSA |EC |OPENSSH |ENCRYPTED )?PRIVATE KEY-----([^\"']|\$)"

[ "$fail" -eq 0 ] && echo "no credentials found in tracked files"
exit "$fail"
