#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Compiles every manifest in manifests/*.scala the way `orphera apply` and `orphera playbook` do at run time: the
# Scala 3 compiler from the scripting jar, with the orchestrator jar as the classpath, one file at a time (so a
# name that two manifests share cannot hide an error that a single run would show). A manifest is only compiled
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
# put a stand-in compiler there). Exit 0 when all compile, 1 when one does not (its compiler output is shown), 2 for
# a missing jar. Run from anywhere: make check-manifests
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

# One compile per file; the result is a file named after it, so that a parallel run keeps each output apart.
compile() {
  f=$1; out=$2; scr=$3; orch=$4; java=$5
  d="$out/$(basename "$f" .scala)"
  mkdir -p "$d"
  if "$java" -cp "$scr" dotty.tools.dotc.Main -classpath "$orch" -d "$d" "$f" >"$d.log" 2>&1; then
    : >"$d.ok"
  fi
}
export -f compile
printf '%s\n' "${files[@]}" | xargs -P "$jobs" -I{} bash -c 'compile "$@"' _ {} "$out" "$scr" "$orch" "$java"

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
