#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Counts the Scala, Go, Python and shell source by part: raw lines (as `wc -l` counts them) and code lines.
#
# Reads the file names (one per line) from stdin; `make lines` feeds it the files git tracks plus new ones
# not yet added, minus what .gitignore excludes and the protobuf-generated Go in internal/pb/. Code lines are
# the lines that are neither blank nor only a comment (`//`, or inside a `/* ... */` block; `#` in Python and
# shell, shebang line included). Python docstrings count as code here (they are not told apart from other
# strings). Scripts embedded in Scala strings and heredoc text in shell scripts count as code. A file is a
# shell script when it is named *.sh or *.bash, or has no extension and starts with a #! line naming sh,
# bash or dash.
set -uo pipefail

PARTS=("Scala framework" "Scala playbooks (manifests/)" "Scala tests" "Go agent and tools" "Go tests"
       "Python tools" "Python tests" "Shell scripts" "Shell tests")
declare -A FILES RAW CODE
for p in "${PARTS[@]}"; do FILES[$p]=0; RAW[$p]=0; CODE[$p]=0; done

is_extensionless_shell() {
  local f=$1 first words
  case "${f##*/}" in *.*) return 1 ;; esac
  first=$(head -n 1 "$f" 2>/dev/null | head -c 200)
  case "$first" in '#!'*) ;; *) return 1 ;; esac
  read -r -a words <<<"${first:2}"
  [ "${words[0]:-}" ] || return 1
  [ "${words[0]##*/}" = env ] && words=("${words[@]:1}")
  case "${words[0]##*/}" in sh|bash|dash) return 0 ;; esac
  return 1
}

# part of a file, or nothing
part() {
  local f=$1 base=${1##*/}
  case "$f" in
    *.scala|*.sc)
      case "$f" in manifests/*) echo "Scala playbooks (manifests/)" ;;
        */src/test/*|test/*) echo "Scala tests" ;; *) echo "Scala framework" ;; esac ;;
    *.go) case "$f" in *_test.go) echo "Go tests" ;; *) echo "Go agent and tools" ;; esac ;;
    *.py) case "$base" in test*) echo "Python tests" ;; *) echo "Python tools" ;; esac ;;
    *.sh|*.bash) case "$base" in test*) echo "Shell tests" ;; *) echo "Shell scripts" ;; esac ;;
    *) if is_extensionless_shell "$f"; then
         case "$base" in test*) echo "Shell tests" ;; *) echo "Shell scripts" ;; esac
       fi ;;
  esac
}

code_slash() {
  awk 'BEGIN { inb = 0; c = 0 }
    { s = $0; gsub(/^[ \t\r]+|[ \t\r]+$/, "", s)
      if (inb) { i = index(s, "*/"); if (i == 0) next; inb = 0; s = substr(s, i + 2); gsub(/^[ \t]+/, "", s) }
      if (s == "" || substr(s, 1, 2) == "//") next
      if (substr(s, 1, 2) == "/*") {
        i = index(s, "*/")
        if (i > 0) { r = substr(s, i + 2); gsub(/^[ \t]+|[ \t]+$/, "", r); if (r == "") next }
        else { inb = 1; next }
      }
      c++ }
    END { print c + 0 }' "$1"
}

code_hash() {
  awk '{ s = $0; gsub(/^[ \t\r]+|[ \t\r]+$/, "", s); if (s != "" && substr(s, 1, 1) != "#") c++ } END { print c + 0 }' "$1"
}

while IFS= read -r f; do
  [ -f "$f" ] || continue
  p=$(part "$f")
  [ -n "$p" ] || continue
  raw=$(wc -l <"$f")
  case "$p" in Python*|Shell*) code=$(code_hash "$f") ;; *) code=$(code_slash "$f") ;; esac
  FILES[$p]=$((FILES[$p] + 1)); RAW[$p]=$((RAW[$p] + raw)); CODE[$p]=$((CODE[$p] + code))
done

row() { printf '%-30s %6s %9s %9s\n' "$@"; }
row Part Files Raw Code
total_f=0 total_r=0 total_c=0
group() {   # title, then the parts of the group
  local title=$1 f=0 r=0 c=0 p; shift
  for p in "$@"; do
    if [ "${FILES[$p]}" -gt 0 ]; then row "$p" "${FILES[$p]}" "${RAW[$p]}" "${CODE[$p]}"; fi
    f=$((f + FILES[$p])); r=$((r + RAW[$p])); c=$((c + CODE[$p]))
  done
  row "$title total" "$f" "$r" "$c"
  total_f=$((total_f + f)); total_r=$((total_r + r)); total_c=$((total_c + c))
}
group Scala "${PARTS[@]:0:3}"
group Go "${PARTS[@]:3:2}"
group Python "${PARTS[@]:5:2}"
group Shell "${PARTS[@]:7:2}"
row Total "$total_f" "$total_r" "$total_c"
echo "Raw = lines as wc -l counts them; Code = without blank lines and comments."
