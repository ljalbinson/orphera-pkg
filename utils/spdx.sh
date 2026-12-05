#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Adds, or checks for, an SPDX-License-Identifier header in the tracked source files.
#
#   utils/spdx.sh --check            list files that lack one; exit 1 if any (make check-spdx, CI)
#   utils/spdx.sh --dry-run          list the files --apply would change
#   utils/spdx.sh --apply [ID]       add the header (default Apache-2.0)
#
# A file is covered if it has "SPDX-License-Identifier" in its first 10 lines, or matches a
# glob in utils/spdx-exempt.txt (data, docs and files that cannot carry a comment; the
# repository LICENSE covers those). The header goes after a shebang, and after a
# "# yaml-language-server" modeline, so neither stops working. A tracked file that is neither
# covered nor of a type this tool knows how to comment is reported as an error.
set -uo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
MODE=check LIC=Apache-2.0
for a in "$@"; do
  case "$a" in
    --check|--dry-run|--apply) MODE=${a#--} ;;
    -h|--help) sed -n '2,12p' "$0"; exit 0 ;;
    -*) sed -n '2,12p' "$0"; exit 2 ;;
    *) LIC=$a ;;
  esac
done
cd "$ROOT" || exit 1

# A glob of spdx-exempt.txt as an extended regular expression: ** any path, * within a directory.
glob_to_re() {
  local g=$1 out="" c i=0
  while [ $i -lt ${#g} ]; do
    c=${g:i:1}
    if [ "${g:i:2}" = '**' ]; then out+='.*'; i=$((i + 2)); continue; fi
    case "$c" in
      '*') out+='[^/]*' ;;
      '?') out+='[^/]' ;;
      '.'|'+'|'('|')'|'{'|'}'|'|'|'^'|'$'|'\'|'[') out+="\\$c" ;;
      *) out+=$c ;;
    esac
    i=$((i + 1))
  done
  printf '%s\n' "$out"
}

PATTERNS=$(mktemp) && trap 'rm -f "$PATTERNS"' EXIT
while IFS= read -r line; do
  line=${line#"${line%%[![:space:]]*}"}; line=${line%"${line##*[![:space:]]}"}
  case "$line" in ''|'#'*) continue ;; esac
  glob_to_re "$line" >>"$PATTERNS"
done <utils/spdx-exempt.txt
[ -s "$PATTERNS" ] || echo '^$' >"$PATTERNS"

# slash, hash or none, from the file's name and first line
style() {
  local f=$1 first=$2 base=${1##*/}
  case "$first" in '#!'*) echo hash; return ;; esac
  case "$base" in
    *.scala|*.sbt|*.proto|*.go) echo slash ;;
    *.sh|*.yaml|*.yml|*.py|*.service|Makefile) echo hash ;;
    *) echo none ;;
  esac
}

with_header() {   # file style licence: the file's text with the header added, on stdout
  local f=$1 st=$2 lic=$3 first nl=$'\n'
  first=$(head -n 1 "$f")
  case "$first" in *$'\r') nl=$'\r\n' ;; esac
  if [ "$st" = slash ]; then
    printf '// SPDX-License-Identifier: %s%s%s' "$lic" "$nl" "$nl"; cat "$f"
  else
    case "$first" in
      '#!'*|'# yaml-language-server'*)
        printf '%s' "${first%$'\r'}"; printf '%s' "$nl"
        printf '# SPDX-License-Identifier: %s%s' "$lic" "$nl"
        tail -n +2 "$f" ;;
      *) printf '# SPDX-License-Identifier: %s%s' "$lic" "$nl"; cat "$f" ;;
    esac
  fi
}

MISSING=() UNKNOWN=() CHANGED=()
while IFS= read -r -d '' f; do
  [ -f "$f" ] || continue
  printf '%s\n' "$f" | grep -q -x -E -f "$PATTERNS" && continue
  iconv -f UTF-8 -t UTF-8 "$f" >/dev/null 2>&1 || { UNKNOWN+=("$f"); continue; }
  head -n 10 "$f" | grep -q 'SPDX-License-Identifier' && continue
  st=$(style "$f" "$(head -n 1 "$f")")
  [ "$st" != none ] || { UNKNOWN+=("$f"); continue; }
  MISSING+=("$f")
  if [ "$MODE" = apply ]; then
    tmp=$(mktemp) && with_header "$f" "$st" "$LIC" >"$tmp" && cat "$tmp" >"$f" && rm -f "$tmp"
    CHANGED+=("$f")
  fi
done < <(git ls-files -z)

case "$MODE" in
  check)   for f in "${MISSING[@]}"; do echo "missing SPDX header: $f" >&2; done ;;
  dry-run) for f in "${MISSING[@]}"; do echo "would add header: $f"; done ;;
  apply)   for f in "${CHANGED[@]}"; do echo "added header: $f"; done ;;
esac
for f in "${UNKNOWN[@]}"; do
  echo "no rule for $f: add a comment style to utils/spdx.sh or a glob to utils/spdx-exempt.txt" >&2
done
if [ "$MODE" = check ]; then
  if [ ${#MISSING[@]} -gt 0 ] || [ ${#UNKNOWN[@]} -gt 0 ]; then
    echo "${#MISSING[@]} missing, ${#UNKNOWN[@]} without a rule" >&2; exit 1
  fi
  echo "every tracked file has a header or is exempt"; exit 0
fi
echo "${#MISSING[@]} file(s) $([ "$MODE" = dry-run ] && echo 'to change' || echo updated)"
[ ${#UNKNOWN[@]} -eq 0 ]
