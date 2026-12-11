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
# The stand-in for the checker's JVM: it is called as `java [options] -cp <jar> orphera.scripting.CheckManifests
# <orchestrator.jar> <out> <jobs> <file>...` and does what the checker does, with "compiles" meaning "does not say
# BROKEN". A file saying CRASH makes it stop at once, as a JVM that cannot start would. It records its arguments.
cat > "$tmp/java" <<'J'
#!/bin/bash
printf '%s\n' "$*" > "${0%/*}/java.args"
while [ "$1" != orphera.scripting.CheckManifests ]; do shift; done
shift; shift; out=$1; shift; shift
for f in "$@"; do
  if grep -q CRASH "$f"; then echo "Error: Could not find or load main class orphera.scripting.CheckManifests" >&2; exit 1; fi
  n=$(basename "$f" .scala)
  if grep -q BROKEN "$f"; then echo "$f:3:1: Naming Error: devpiAnswers is already defined" > "$out/$n.log"
  else : > "$out/$n.log"; : > "$out/$n.ok"; fi
done
: > "$out/.done"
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

out=$(run "$tmp/m/a.scala" "$tmp/m/b.scala"); rc=$?
has "one JVM for all the manifests" "$(cat "$tmp/java.args")" "orphera.scripting.CheckManifests $tmp/orch.jar"
has "every manifest passed to it" "$(cat "$tmp/java.args")" "$tmp/m/a.scala $tmp/m/b.scala"

out=$(CHECK_MANIFESTS_JOBS=3 CHECK_MANIFESTS_JAVA_OPTS="-Xmx4g -Xss8m" run "$tmp/m/a.scala"); rc=$?
eq "JVM options: exit 0" "$rc" 0
has "JVM options and job count are passed" "$(cat "$tmp/java.args")" "-Xmx4g -Xss8m -cp $tmp/scr.jar orphera.scripting.CheckManifests $tmp/orch.jar"
has "job count is passed" "$(cat "$tmp/java.args")" " 3 $tmp/m/a.scala"

printf 'object d\n// CRASH\n' > "$tmp/m/d.scala"
out=$(run "$tmp/m/a.scala" "$tmp/m/d.scala"); rc=$?
eq "a checker that does not finish: exit 2" "$rc" 2
has "a checker that does not finish: says so" "$out" "the manifest checker did not finish"
has "a checker that does not finish: its output is shown" "$out" "Could not find or load main class"
lacks "a checker that does not finish: no manifest is called good" "$out" "manifest(s) compile"

# With the assembled jars of this tree, the real checker too: one manifest that compiles and one that does not.
# Without them (CI before the build, or no sbt) this part is left out and says so.
newest() { ls -t $1 2>/dev/null | head -n 1; }
orch=$(newest 'orchestrator/target/scala-*/orchestrator-assembly-*.jar')
scr=$(newest 'scripting/target/scala-*/scripting-assembly-*.jar')
if [ -n "$orch" ] && [ -n "$scr" ] && command -v java >/dev/null; then
  mkdir "$tmp/real"
  printf 'object realGood:\n  val n: Int = 1\n' > "$tmp/real/realGood.scala"
  printf 'object realBad:\n  val n: Int = "not a number"\n' > "$tmp/real/realBad.scala"
  out=$(utils/check-manifests.sh "$tmp/real/realGood.scala" 2>&1); rc=$?
  eq "real compiler, a good manifest: exit 0" "$rc" 0
  has "real compiler, a good manifest: said so" "$out" "all 1 manifest(s) compile"
  out=$(utils/check-manifests.sh "$tmp/real/realGood.scala" "$tmp/real/realBad.scala" 2>&1); rc=$?
  eq "real compiler, a broken manifest: exit 1" "$rc" 1
  has "real compiler, a broken manifest: it is named" "$out" "FAIL  $tmp/real/realBad.scala"
  has "real compiler, a broken manifest: the compiler's message" "$out" "Type Mismatch Error"
  lacks "real compiler, the good one is not reported" "$out" "FAIL  $tmp/real/realGood.scala"
else
  echo "  (real compiler part left out: no assembled jars; make check-manifests builds them)"
fi

if [ "$fail" -gt 0 ]; then echo "$fail check(s) failed" >&2; exit 1; fi
echo "check-manifests: all checks passed"
