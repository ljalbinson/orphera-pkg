#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Tests utils/check-manifests.sh with a stand-in for the Scala compiler (no sbt, no jars of the real build, no lab):
# a java command that fails on any file containing the word BROKEN. Run from the repository root:
# make check-manifests-test
set -u
cd "$(dirname "$0")/.." || exit 1
fail=0
ok()  { printf '  ok    %s\n' "$1"; }
bad() { printf '  FAIL  %s\n' "$1"; fail=$((fail + 1)); }
eq()  { if [ "$2" = "$3" ]; then ok "$1"; else bad "$1: expected '$3', got '$2'"; fi; }
has() { case "$2" in *"$3"*) ok "$1" ;; *) bad "$1: '$3' not in: $2" ;; esac; }
lacks() { case "$2" in *"$3"*) bad "$1: '$3' found in: $2" ;; *) ok "$1" ;; esac; }

tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
touch "$tmp/orch.jar" "$tmp/scr.jar"
# The stand-in: the last argument is the file; it fails (with a message) when the file says BROKEN.
cat > "$tmp/java" <<'J'
#!/bin/sh
for a in "$@"; do f=$a; done
if grep -q BROKEN "$f"; then echo "$f:3:1: Naming Error: devpiAnswers is already defined" >&2; exit 1; fi
exit 0
J
chmod +x "$tmp/java"
mkdir "$tmp/m"
printf 'object a\n' > "$tmp/m/a.scala"
printf 'object b\n' > "$tmp/m/b.scala"
printf 'object c\n// BROKEN\n' > "$tmp/m/c.scala"
run() {
  ORPHERA_ORCHESTRATOR_JAR=$tmp/orch.jar ORPHERA_SCRIPTING_JAR=$tmp/scr.jar CHECK_MANIFESTS_JAVA=$tmp/java \
    utils/check-manifests.sh "$@" 2>&1
}

out=$(run "$tmp/m/a.scala" "$tmp/m/b.scala"); rc=$?
eq "two good manifests: exit 0" "$rc" 0
has "two good manifests: said so" "$out" "all 2 manifest(s) compile"

out=$(run "$tmp/m/a.scala" "$tmp/m/b.scala" "$tmp/m/c.scala"); rc=$?
eq "one broken manifest: exit 1" "$rc" 1
has "one broken manifest: it is named" "$out" "FAIL  $tmp/m/c.scala"
has "one broken manifest: the compiler's message is shown" "$out" "devpiAnswers is already defined"
has "one broken manifest: the count" "$out" "1 of 3 manifest(s) do not compile"
lacks "good manifests are not reported" "$out" "FAIL  $tmp/m/a.scala"

out=$(run "$tmp/m/c.scala"); rc=$?
eq "only the broken one: exit 1" "$rc" 1
has "only the broken one: count" "$out" "1 of 1 manifest(s) do not compile"

out=$(CHECK_MANIFESTS_JOBS=1 ORPHERA_ORCHESTRATOR_JAR=$tmp/orch.jar ORPHERA_SCRIPTING_JAR=$tmp/scr.jar CHECK_MANIFESTS_JAVA=$tmp/java \
  utils/check-manifests.sh "$tmp/m/a.scala" "$tmp/m/b.scala" 2>&1); rc=$?
eq "one job at a time: exit 0" "$rc" 0

out=$(ORPHERA_ORCHESTRATOR_JAR=$tmp/none.jar ORPHERA_SCRIPTING_JAR=$tmp/scr.jar CHECK_MANIFESTS_JAVA=$tmp/java \
  utils/check-manifests.sh "$tmp/m/a.scala" 2>&1); rc=$?
eq "a missing jar: exit 2" "$rc" 2
has "a missing jar: says how to build it" "$out" "sbt orchestrator/assembly scripting/assembly"

out=$(cd "$tmp" && ORPHERA_ORCHESTRATOR_JAR=$tmp/orch.jar ORPHERA_SCRIPTING_JAR=$tmp/scr.jar CHECK_MANIFESTS_JAVA=$tmp/java \
  "$OLDPWD/utils/check-manifests.sh" "$tmp/m/a.scala" 2>&1); rc=$?
eq "run from another directory: exit 0" "$rc" 0

if [ "$fail" -gt 0 ]; then echo "$fail check(s) failed" >&2; exit 1; fi
echo "check-manifests: all checks passed"
