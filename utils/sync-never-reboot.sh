#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Puts the never-reboot marker on every host the inventory protects.
#
# The inventory's `never-reboot: true` is checked by the orphera command, but an older
# orphera does not know it. A host that carries /etc/orphera-agent/never-reboot is protected
# by its own agent, whichever orphera calls it (agents built with this check refuse
# TriggerReboot and TriggerShutdown while the file exists). This script creates that file on
# the protected hosts, using the same rule as orphera (`orphera nodes --protected`): the node
# itself, or any group it is in.
#
#   utils/sync-never-reboot.sh                 show what it would do (nothing is changed)
#   utils/sync-never-reboot.sh --apply         create the marker on the protected hosts
#   utils/sync-never-reboot.sh --apply --prune also remove it from hosts that are not protected
#   utils/sync-never-reboot.sh -I FILE         read another inventory (default: $ORPHERA_INVENTORY,
#                                              else inventory.yaml; a plain path or file: URI)
#
# The agent looks at the file on every request, so no restart is needed. The agent on the
# host must be a build that has the check (deploy it first); an older agent ignores the file.
# Check afterwards with:  orphera run sh -c 'ls -l /etc/orphera-agent/never-reboot' --nodes <host>
set -uo pipefail

MARKER=/etc/orphera-agent/never-reboot
APPLY="" PRUNE="" INV=()
while [ $# -gt 0 ]; do
  case "$1" in
    --apply) APPLY=1; shift ;;
    --prune) PRUNE=1; shift ;;
    -I|--inventory) INV=(-I "${2:?$1 needs a file}"); shift 2 ;;
    -h|--help) sed -n '2,19p' "$0"; exit 0 ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
done

out=$(orphera "${INV[@]}" nodes --protected) || exit 1
read -r -a PROTECTED <<<"${out//$'\n'/ }"
out=$(orphera "${INV[@]}" nodes --unprotected) || exit 1
read -r -a OTHERS <<<"${out//$'\n'/ }"
join() { local IFS=,; echo "$*"; }
names() { local list; list=$(join "$@"); echo "${list//,/, }"; }

# Prints the command, and runs it with --apply.
run() {
  local command=$1 nodes=$2
  printf "  orphera run sh -c '%s' --nodes %s\n" "$command" "$nodes"
  [ -z "$APPLY" ] || orphera "${INV[@]}" run sh -c "$command" --nodes "$nodes"
}

echo "inventory: ${INV[1]:-${ORPHERA_INVENTORY:-inventory.yaml}}"
echo "protected (${#PROTECTED[@]}): $([ ${#PROTECTED[@]} -gt 0 ] && names "${PROTECTED[@]}" || echo none)"
rc=0
if [ ${#PROTECTED[@]} -gt 0 ]; then
  echo "$([ -n "$APPLY" ] && echo creating || echo 'would create') $MARKER on the protected hosts:"
  run "install -D -m 644 /dev/null $MARKER" "$(join "${PROTECTED[@]}")" || rc=1
fi
if [ -n "$PRUNE" ] && [ ${#OTHERS[@]} -gt 0 ]; then
  echo "$([ -n "$APPLY" ] && echo removing || echo 'would remove') $MARKER from the ${#OTHERS[@]} other hosts:"
  run "rm -f $MARKER" "$(join "${OTHERS[@]}")" || rc=1
fi
[ -n "$APPLY" ] || echo "dry run: nothing was changed. Add --apply to do it."
exit $rc
