#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Tests utils/check-commands.sh on small manifests of its own (no lab, no sbt), then runs it on the real manifests.
# Run from the repository root: make check-commands-test
set -u
cd "$(dirname "$0")/.." || exit 1
fail=0
ok()  { printf '  ok    %s\n' "$1"; }
bad() { printf '  FAIL  %s\n' "$1"; fail=$((fail + 1)); }
eq()  { if [ "$2" = "$3" ]; then ok "$1"; else bad "$1: expected '$3', got '$2'"; fi; }
has() { case "$2" in *"$3"*) ok "$1" ;; *) bad "$1: '$3' not in: $2" ;; esac; }

tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
m="$tmp/manifests"; a="$tmp/allowed.txt"; mkdir "$m"
run() { COMMANDS_MANIFESTS=$m COMMANDS_ALLOWED=$a utils/check-commands.sh "$@" 2>&1; }

cat > "$m/one.scala" <<'S'
object one extends OrpheraApply:
  // command("not counted", "a comment")
  def describe = List(
    command("a", "echo a"),
    file("/x", "y"),   // command( in a trailing comment
    absentCommand("not a command"),
    x.command("a method of something else"),
    Resources.command("b", "echo b")
  )
S
cat > "$m/two.scala" <<'S'
object two extends OrpheraClusterPlaybook:
  val playbook = stage("s", "n")
    .task("t")(Task.RunCommand(List("sh", "-c", "true"), timeoutSeconds = 5))
    .task("u")(Task.Apply(plan))
S
cat > "$m/none.scala" <<'S'
object none extends OrpheraApply:
  def describe = List(file("/x", "y"))
S
printf '# comment\none.scala\t2\tdemo\ntwo.scala\t1\tplaybook test\n' > "$a"

out=$(run); rc=$?
eq "counts what is allowed: exit 0" "$rc" 0
has "the total is 3 (comments, absentCommand and x.command are not counted)" "$out" "commands: 3 in all"

printf 'object three extends OrpheraApply:\n  def d = List(command("c", "true"))\n' > "$m/three.scala"
out=$(run); rc=$?
eq "a file that is not listed fails" "$rc" 1
has "and is named" "$out" "NEW     three.scala has 1 command(s)"

printf 'three.scala\t1\tnew reason\n' >> "$a"
eq "listing it with a reason passes" "$(run >/dev/null; echo $?)" 0

printf '  command("d", "true"),\n' >> "$m/three.scala"
out=$(run); rc=$?
eq "one more than allowed fails" "$rc" 1
has "and says how many" "$out" "MORE    three.scala has 2 command(s), 1 allowed"

sed -i '$d' "$m/three.scala"
sed -i 's/Task.RunCommand/Task.Other/' "$m/two.scala"
out=$(run); rc=$?
eq "fewer than allowed still passes" "$rc" 0
has "and says to update" "$out" "fewer   two.scala: 0 now, 1 allowed"

out=$(run --update); rc=$?
eq "--update succeeds" "$rc" 0
eq "--update drops the file with none" "$(grep -c '^two.scala' "$a")" 0
has "--update keeps the reasons" "$(cat "$a")" "three.scala	1	new reason"
has "--update keeps the comments" "$(cat "$a")" "# comment"

sed -i 's/^one.scala\t2/one.scala\t1/' "$a"
sed -i 's/^one\.scala.*/one.scala\t1\tdemo/' "$a"
out=$(run --update); rc=$?
eq "--update refuses while a file is over its count" "$rc" 1
has "and leaves the count alone" "$(cat "$a")" "one.scala	1	demo"

printf 'one.scala\t2\tdemo\nmissing.scala\t4\tgone\nthree.scala\t1\tnew reason\n' > "$a"
out=$(run); rc=$?
eq "a listed file that is gone passes" "$rc" 0
has "and is reported" "$out" "GONE    missing.scala"

eq "an unknown argument is exit 2" "$(run --nope >/dev/null; echo $?)" 2
eq "a missing allowed file is exit 1" "$(COMMANDS_ALLOWED=$tmp/nope utils/check-commands.sh >/dev/null 2>&1; echo $?)" 1

out=$(utils/check-commands.sh 2>&1); rc=$?
eq "the real manifests are within docs/commands-allowed.txt" "$rc" 0
[ "$rc" -eq 0 ] || printf '%s\n' "$out"

if [ "$fail" -ne 0 ]; then echo "check-commands: $fail failure(s)"; exit 1; fi
echo "check-commands: all checks passed"
