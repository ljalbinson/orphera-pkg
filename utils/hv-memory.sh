#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# The memory balance of each hypervisor: its RAM against the memory given to its VMs (the running ones, and all
# that are defined, as if every one were started), the ZFS cache (ARC: its limit and its size now), what is in use
# now, and swap. A hypervisor is marked OVER when its running VMs plus the ZFS cache's limit come to more than its
# RAM: as the guests touch their memory and the cache fills, it can run out, and a host with ZFS that runs out often
# hangs without a word in its journal (gs9, 2026-12-14).
#
#   utils/hv-memory.sh                    # every hypervisor (the inventory group `hypervisors`)
#   utils/hv-memory.sh --nodes gs2,st0    # just those
#   utils/hv-memory.sh --vms              # and each VM, largest first, to choose what to move (utils/move-vm.sh)
#
# Memory in GB (GiB), the multiples against the hypervisor's RAM. The hypervisors are the members of the inventory
# group `hypervisors`, else $HYPERVISORS, else gs1 gs2 gs3 st0 (as for the other VM scripts).
# Run from scala0, in orphera-pkg (needs `orphera` and an agent on each hypervisor). Read-only.
# Exit code 0, 1 if a hypervisor did not answer, 2 on wrong usage.

set -uo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
. "$HERE/orphera-sources.sh"

usage() { sed -n '4,/^# Exit code/{s/^# \{0,1\}//;p}' "$0"; }

SHOW_VMS=0
NODES=""
while [ $# -gt 0 ]; do
  case "$1" in
    --nodes) shift; nodes_option "${1:-}"; NODES=$(IFS=,; echo "${NODE_ARGS[*]}") ;;
    --nodes=*) nodes_option "${1#--nodes=}"; NODES=$(IFS=,; echo "${NODE_ARGS[*]}") ;;
    --vms) SHOW_VMS=1 ;;
    -h|--help) usage; exit 0 ;;
    -*) echo "unknown option $1 (see --help)" >&2; exit 2 ;;
    *) unexpected_arg "$1" ;;
  esac
  shift
done
[ -n "$NODES" ] || NODES=$(hypervisor_list | tr -s ' ' ',')

# Runs on each hypervisor: one HM line (RAM, in use, swap, ARC limit and size, in MiB; - without ZFS), then one VM
# line per domain (name, state, memory in MiB).
HV_CMD='V="virsh --connect qemu:///system"; [ "$(id -u)" -eq 0 ] || V="sudo -n $V"
ram=$(awk "/^MemTotal/{printf \"%d\", \$2/1024}" /proc/meminfo)
used=$(free -m | awk "/^Mem/{print \$3}"); swap=$(free -m | awk "/^Swap/{print \$2}")
amax=-; asize=-
if [ -r /proc/spl/kstat/zfs/arcstats ]; then
  amax=$(awk "/^c_max /{printf \"%d\", \$3/1048576}" /proc/spl/kstat/zfs/arcstats)
  asize=$(awk "/^size /{printf \"%d\", \$3/1048576}" /proc/spl/kstat/zfs/arcstats)
fi
echo "HM|$ram|$used|$swap|$amax|$asize"
for d in $($V list --all --name 2>/dev/null); do
  st=$($V domstate "$d" 2>/dev/null | head -1)
  mem=$($V dominfo "$d" 2>/dev/null | awk "/^Max memory/{printf \"%d\", \$3/1024}")
  echo "VM|$d|$st|$mem"
done'

RAW=$(orphera run --nodes "$NODES" --quiet --timeout 60 -- sh -c "$HV_CMD" 2>&1)

declare -A HM
VMLINES=""
while IFS= read -r line; do
  [[ "$line" =~ ^\[([^]]+)\]\ (.*)$ ]] || continue
  node=${BASH_REMATCH[1]}
  rest=${BASH_REMATCH[2]}
  case "$rest" in
    HM\|*) HM[$node]=${rest#HM|} ;;
    VM\|*) VMLINES+="$node|${rest#VM|}"$'\n' ;;
  esac
done <<<"$RAW"

rc=0
printf '%-11s %7s %9s %6s %9s %6s %8s %8s %8s %6s  %s\n' \
  HYPERVISOR "RAM" "VMS-ON" "xRAM" "VMS-ALL" "xRAM" "ARC-MAX" "ARC-NOW" "IN-USE" "SWAP" "VMS-ON+ARC-MAX"
IFS=, read -r -a LIST <<<"$NODES"
for hv in "${LIST[@]}"; do
  if [ -z "${HM[$hv]:-}" ]; then
    printf '%-11s did not answer\n' "$hv"
    printf '%s\n' "$RAW" | grep -F "[$hv]" | grep -vE '\] (HM|VM)\|' | head -3 | sed 's/^/    /'
    rc=1
    continue
  fi
  IFS='|' read -r ram used swap amax asize <<<"${HM[$hv]}"
  printf '%s' "$VMLINES" | awk -F'|' -v hv="$hv" -v ram="$ram" -v used="$used" -v swap="$swap" \
    -v amax="$amax" -v asize="$asize" '
    $1 == hv { all += $4; if ($3 == "running") on += $4 }
    function gb(m) { return (m == "-") ? "-" : sprintf("%.0f", m / 1024) }
    END {
      a = (amax == "-") ? 0 : amax
      tot = on + a
      flag = (tot > ram) ? sprintf("%.2fx RAM  OVER", tot / ram) : sprintf("%.2fx RAM", tot / ram)
      printf "%-11s %7s %9s %6.2f %9s %6.2f %8s %8s %8s %6s  %s\n", hv, gb(ram), gb(on), on / ram, gb(all), all / ram,
        gb(amax), gb(asize), gb(used), gb(swap), flag
    }'
done

if [ "$SHOW_VMS" -eq 1 ]; then
  echo
  printf '%-11s %-20s %-10s %8s\n' HYPERVISOR VM STATE "MEM GB"
  printf '%s' "$VMLINES" | sort -t'|' -k4,4nr -k1,1 -k2,2 |
    awk -F'|' '{ printf "%-11s %-20s %-10s %8.0f\n", $1, $2, $3, $4 / 1024 }'
fi
exit "$rc"
