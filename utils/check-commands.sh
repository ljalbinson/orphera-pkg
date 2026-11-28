#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# A ratchet on shell commands in the manifests. Counts, per file in manifests/*.scala, the `command(...)` resources
# of apply descriptions and the `Task.RunCommand(...)` steps of cluster playbooks (comments are not counted) and
# compares them with docs/commands-allowed.txt: one line per file, `file<TAB>count<TAB>reason`. It fails when a file
# has more than it is allowed (or is not listed at all), so a new command cannot appear without a line in that file,
# which a reviewer sees; a typed kind (docs/APPLY-DESIGN.md) is the way to avoid one.
#
#   utils/check-commands.sh            check (exit 1 on an increase; a decrease is reported)
#   utils/check-commands.sh --update   lower the allowed counts to what is there now (never raises one)
#
# Environment (for the tests): COMMANDS_MANIFESTS (default manifests), COMMANDS_ALLOWED (default
# docs/commands-allowed.txt). Needs no lab, no sbt and no `orphera`. Run from anywhere: make check-commands
set -u
cd "$(dirname "$0")/.." || exit 1
manifests=${COMMANDS_MANIFESTS:-manifests}
allowed=${COMMANDS_ALLOWED:-docs/commands-allowed.txt}
update=0
case "${1:-}" in
  "") ;;
  --update) update=1 ;;
  *) echo "usage: $0 [--update]" >&2; exit 2 ;;
esac

# count <file>: the command resources and RunCommand tasks, comments removed (a // after a space or at the start of a line).
count() {
  awk '
    { sub(/(^|[ \t])\/\/.*/, "") }
    { line = $0
      while (match(line, /(^|[^A-Za-z0-9_.])command\(/)) { n++; line = substr(line, RSTART + RLENGTH) }
      line = $0
      while (match(line, /(Task|Resources)\.(RunCommand|command)\(/)) { n++; line = substr(line, RSTART + RLENGTH) }
    }
    END { print n + 0 }' "$1"
}

[ -f "$allowed" ] || { echo "$allowed not found" >&2; exit 1; }
declare -A max reason
while IFS=$'\t' read -r f n r; do
  case "$f" in ""|\#*) continue ;; esac
  max[$f]=$n; reason[$f]=${r:-}
done < "$allowed"

fail=0 total=0 lower=0
declare -A now
shopt -s nullglob
for path in "$manifests"/*.scala; do
  f=$(basename "$path")
  n=$(count "$path")
  now[$f]=$n
  total=$((total + n))
  allow=${max[$f]:-}
  if [ "$n" -eq 0 ]; then
    [ -z "$allow" ] || [ "$allow" -eq 0 ] || { lower=$((lower + 1)); echo "  fewer   $f: $n now, $allow allowed (run $0 --update)"; }
    continue
  fi
  if [ -z "$allow" ]; then
    echo "  NEW     $f has $n command(s) and is not in $allowed" >&2; fail=1
  elif [ "$n" -gt "$allow" ]; then
    echo "  MORE    $f has $n command(s), $allow allowed" >&2; fail=1
  elif [ "$n" -lt "$allow" ]; then
    lower=$((lower + 1)); echo "  fewer   $f: $n now, $allow allowed (run $0 --update)"
  fi
done
for f in "${!max[@]}"; do
  [ -e "$manifests/$f" ] || { echo "  GONE    $f is in $allowed but not in $manifests (run $0 --update)"; lower=$((lower + 1)); }
done

if [ "$update" -eq 1 ]; then
  if [ "$fail" -ne 0 ]; then echo "not updating: fix the increases above first" >&2; exit 1; fi
  tmp=$(mktemp); trap 'rm -f "$tmp"' EXIT
  while IFS= read -r l; do
    IFS=$'\t' read -r f n r <<< "$l"
    case "$f" in ""|\#*) printf '%s\n' "$l"; continue ;; esac
    [ -e "$manifests/$f" ] || continue
    c=${now[$f]:-0}
    [ "$c" -gt 0 ] || continue
    printf '%s\t%s\t%s\n' "$f" "$c" "$r"
  done < "$allowed" > "$tmp"
  cat "$tmp" > "$allowed"
  echo "updated $allowed: $total command(s) in all"
  exit 0
fi

if [ "$fail" -ne 0 ]; then
  echo "commands: $total in all; some files have more than they are allowed. Replace the command with a typed kind, or" >&2
  echo "add it to $allowed with a reason a reviewer can judge (docs/COMMAND-CONVERSION-PLAN.md)." >&2
  exit 1
fi
extra=""
[ "$lower" -eq 0 ] || extra=" ($lower file(s) have fewer: run $0 --update)"
echo "commands: $total in all, none over what $allowed allows$extra"
