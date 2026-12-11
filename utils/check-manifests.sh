#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Compiles every manifest in manifests/*.scala the way `orphera apply` and `orphera playbook` do at run time: the
# Scala 3 compiler from the scripting jar, with the orchestrator jar as the classpath, one compiler run per file
# (so a name that two manifests share cannot hide an error that a single run would show). All the runs happen in
# one JVM (orphera.scripting.CheckManifests, in the scripting jar), several at once, so the JVM and the compiler
# start once rather than once per manifest. A manifest is only compiled
# when it is run, so without this a mistake in one that nobody has run since it changed (a name defined twice,
# a kind that does not exist) stays unnoticed until someone needs it. It runs nothing and needs no lab.
#
#   utils/check-manifests.sh                       compile all of manifests/*.scala
#   utils/check-manifests.sh manifests/a.scala ... compile only these
#
# Needs the two assembled jars (`sbt orchestrator/assembly scripting/assembly`, which `make check-manifests` runs):
# the newest orchestrator-assembly-*.jar and scripting-assembly-*.jar under their target directories, or the files
# in ORPHERA_ORCHESTRATOR_JAR and ORPHERA_SCRIPTING_JAR. CHECK_MANIFESTS_JOBS is the number of compiles at once
# (default: the number of processors). CHECK_MANIFESTS_JAVA names the java command (default: java; the tests
# put a stand-in compiler there) and CHECK_MANIFESTS_JAVA_OPTS adds JVM options (such as -Xmx4g). Exit 0 when all
# compile, 1 when one does not (its compiler output is shown), 2 for a missing jar or a checker that did not
# finish (its output is shown). Run from anywhere: make check-manifests
set -u
cd "$(dirname "$0")/.." || exit 1

newest() { ls -t $1 2>/dev/null | head -n 1; }
orch=${ORPHERA_ORCHESTRATOR_JAR:-$(newest 'orchestrator/target/scala-*/orchestrator-assembly-*.jar')}
scr=${ORPHERA_SCRIPTING_JAR:-$(newest 'scripting/target/scala-*/scripting-assembly-*.jar')}
if [ -z "$orch" ] || [ ! -f "$orch" ] || [ -z "$scr" ] || [ ! -f "$scr" ]; then
  echo "the assembled jars are missing: run 'sbt orchestrator/assembly scripting/assembly' (or make check-manifests)" >&2
  exit 2
fi
java=${CHECK_MANIFESTS_JAVA:-java}
jobs=${CHECK_MANIFESTS_JOBS:-$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 2)}

if [ "$#" -gt 0 ]; then files=("$@"); else files=(manifests/*.scala); fi
out=$(mktemp -d) || exit 1
trap 'rm -rf "$out"' EXIT

# One JVM for all of them. For each manifest it leaves <name>.log and, when it compiled, <name>.ok in $out, and
# .done once every manifest was tried; no .done means the checker itself did not run to the end.
# shellcheck disable=SC2086 # CHECK_MANIFESTS_JAVA_OPTS is a list of options
"$java" ${CHECK_MANIFESTS_JAVA_OPTS:-} -cp "$scr" orphera.scripting.CheckManifests "$orch" "$out" "$jobs" "${files[@]}" \
  >"$out/.checker.log" 2>&1
if [ ! -f "$out/.done" ]; then
  echo "the manifest checker did not finish (a scripting jar older than this script has no" \
    "orphera.scripting.CheckManifests: run 'make check-manifests'):" >&2
  sed 's/^/      /' "$out/.checker.log" >&2
  exit 2
fi

failed=0
for f in "${files[@]}"; do
  n=$(basename "$f" .scala)
  if [ ! -f "$out/$n.ok" ]; then
    failed=$((failed + 1))
    echo "FAIL  $f"
    sed 's/^/      /' "$out/$n.log" 2>/dev/null
  fi
done
total=${#files[@]}
if [ "$failed" -gt 0 ]; then
  echo "$failed of $total manifest(s) do not compile" >&2
  exit 1
fi
echo "all $total manifest(s) compile"
