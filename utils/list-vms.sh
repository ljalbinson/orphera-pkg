#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Lists every VM on each hypervisor: name, state, vCPUs, memory and whether libvirt starts it
# when the hypervisor boots (AUTOSTART: yes, no, or ? if it did not say), with a total
# per hypervisor for the running VMs.
#
#   utils/list-vms.sh                 # the hypervisors: the inventory group `hypervisors`, else $HYPERVISORS, else gs1 gs2 gs3 st0
#   utils/list-vms.sh --nodes gs1,st0 # just those hypervisors
#   utils/list-vms.sh --hypervisor gs1 --hypervisor st0   # the same, named for what they are (a name or a comma list)
#   HYPERVISORS="gs1 gs2" utils/list-vms.sh   # used only while the inventory has no group `hypervisors`
#   utils/list-vms.sh --node-groups postgres  # just the VMs of an inventory group, on whichever hypervisor has them
#   utils/list-vms.sh --node-groups kafka,ipa --exclude-nodes kf2
#
# --node-groups G1,G2 takes the VMs in those inventory groups (--exclude-nodes takes VMs out of them) and shows only
# those, under the hypervisors that have them (all the hypervisors are asked, or those of --nodes: the hypervisors
# are what --nodes (or --hypervisor, the same) names here, not the VMs). The VMs are printed first, as for start-vm. A VM that no hypervisor that
# answered has is named at the end, and the exit code is 1.
#
# Run from scala0, in orphera-pkg (needs `orphera` and an agent on each
# hypervisor). Read-only. Exit code 1 if a hypervisor did not answer.

set -uo pipefail

. "$(dirname "${BASH_SOURCE[0]}")/orphera-sources.sh"
. "$(dirname "${BASH_SOURCE[0]}")/vm-common.sh"

usage() { sed -n '2,/^$/p' "$0" | sed 's/^# \{0,1\}//'; }
HV_ARGS=()
while [ $# -gt 0 ]; do
  case "$1" in
    --nodes) nodes_option "${2:-}"; HV_ARGS+=("${NODE_ARGS[@]}"); shift 2 ;;
    --hypervisor)
      case "${2:-}" in ''|-*) echo "--hypervisor needs a hypervisor name (or a comma-separated list)" >&2; exit 2 ;; esac
      nodes_option "$2"; HV_ARGS+=("${NODE_ARGS[@]}"); shift 2 ;;
    --node-groups|--exclude-nodes) vm_select_option "$1" "${2:-}"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    -*) echo "unknown option $1" >&2; exit 2 ;;
    *) unexpected_arg "$1" ;;
  esac
done
WANTED=""
if vm_select_wanted; then
  [ -n "$SEL_GROUPS" ] || { echo "--exclude-nodes takes VMs out of --node-groups: give --node-groups as well" >&2; exit 2; }
  vm_select
  WANTED=" ${SELECTED[*]} "
fi
if [ "${#HV_ARGS[@]}" -gt 0 ]; then
  HV="${HV_ARGS[*]}"
else
  HV=$(hypervisor_list)
fi

# Runs on each hypervisor; one machine-readable line per VM.
REMOTE='V="virsh --connect qemu:///system"; [ "$(id -u)" -eq 0 ] || V="sudo -n $V"; echo "HV|up"; for v in $($V list --all --name 2>/dev/null); do st=$($V domstate "$v" 2>/dev/null | head -1); info=$($V dominfo "$v" 2>/dev/null); cpu=$(printf "%s\n" "$info" | awk "/^CPU\\(s\\)/{print \$2}"); mem=$(printf "%s\n" "$info" | awk "/^Max memory/{printf \"%d\", \$3/1024}"); auto=$(printf "%s\n" "$info" | awk "/^Autostart/{print \$2}"); echo "VM|$v|$st|$cpu|$mem|$auto"; done'

NODES=$(printf '%s' "$HV" | tr -s ' ' ',')
RAW=$(orphera run --nodes "$NODES" --quiet -- sh -c "$REMOTE" 2>&1)

printf '%s\n' "$RAW" | awk -v want="$HV" -v wanted="$WANTED" '
function trim(s) { sub(/^[ \t]+/, "", s); sub(/[ \t\r]+$/, "", s); return s }
BEGIN { n = split(want, order, " "); filter = (wanted != ""); nw = split(wanted, wl, " "); for (i = 1; i <= nw; i++) w[wl[i]] = 1 }
{
  line = $0
  if (match(line, /^\[[^]]+\] /)) {
    node = substr(line, 2, RLENGTH - 3)
    rest = substr(line, RLENGTH + 1)
  } else { next }
  if (rest ~ /^HV\|up/) { up[node] = 1; next }
  if (rest ~ /^VM\|/) {
    split(rest, f, "|")
    if (filter && !(f[2] in w)) next
    found[f[2]] = 1
    cnt[node]++
    auto = trim(f[6])
    auto = (auto == "enable") ? "yes" : ((auto == "disable") ? "no" : "?")
    row[node, cnt[node]] = sprintf("  %-22s %-12s %5s %9s  %s", f[2], trim(f[3]), f[4], f[5] " MiB", auto)
    if (trim(f[3]) == "running") { rc[node]++; cpu[node] += f[4]; mem[node] += f[5] }
  }
}
END {
  bad = 0
  for (i = 1; i <= n; i++) {
    h = order[i]
    if (!(h in up)) { printf "%s: no answer (agent down or host unreachable)\n\n", h; bad = 1; continue }
    if (filter && cnt[h] == 0) continue
    printf "%s  (%d VMs, %d running: %d vCPU, %d MiB)\n", h, cnt[h] + 0, rc[h] + 0, cpu[h] + 0, mem[h] + 0
    printf "  %-22s %-12s %5s %13s  %s\n", "VM", "STATE", "VCPU", "MEMORY", "AUTOSTART"
    # names are sorted by virsh already; keep its order
    for (j = 1; j <= cnt[h]; j++) print row[h, j]
    print ""
  }
  if (filter) {
    miss = ""
    for (j = 1; j <= nw; j++) if (!(wl[j] in found)) miss = miss (miss == "" ? "" : " ") wl[j]
    if (miss != "") { print "not found on any hypervisor that answered: " miss; bad = 1 }
  }
  exit bad
}'
