# SPDX-License-Identifier: Apache-2.0
#
# Where the shell scripts find the inventory and the per-VM configs, the same places the
# `orphera` command reads them from: ORPHERA_CONFIG_DIR and ORPHERA_INVENTORY (a plain
# path or a file: URI), else config/ and inventory.yaml in the current directory.
# A shell script cannot read any other kind of location, so for a database use
# `orphera db export --from mariadb://... --out DIR` and point both variables at DIR.
# Sourced, not run.

# In an installation (utils/ is PREFIX/share/orphera/utils, and PREFIX/lib/orphera/orphera-env.sh exists) the
# site defaults, and the orphera command on PATH, come from the installation; in a checkout there is no such
# file and nothing changes.
_orphera_utils_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
if [ "${_orphera_utils_dir%/share/orphera/utils}" != "$_orphera_utils_dir" ] &&
  [ -f "${_orphera_utils_dir%/share/orphera/utils}/lib/orphera/orphera-env.sh" ]; then
  ORPHERA_PREFIX=${_orphera_utils_dir%/share/orphera/utils}
  [ -n "$ORPHERA_PREFIX" ] || ORPHERA_PREFIX=/
  export ORPHERA_PREFIX
  # shellcheck disable=SC1091
  . "$ORPHERA_PREFIX/lib/orphera/orphera-env.sh"
  case ":$PATH:" in
    *":$ORPHERA_PREFIX/bin:"*) ;;
    *) PATH="$ORPHERA_PREFIX/bin:$PATH"; export PATH ;;
  esac
fi
unset _orphera_utils_dir

# Value of a top-level `key:` under `params:` in a config file, without quotes.
config_value() {
  awk -v key="$2" '
    $0 ~ "^  " key ":" {
      v = $0
      sub("^  " key ":[ \t]*", "", v)
      sub(/[ \t]*#.*$/, "", v)
      gsub(/^["\x27]|["\x27]$/, "", v)
      print v
      exit
    }' "$1"
}

# The directory of config files: ORPHERA_CONFIG_DIR, as a path or a file: URI,
# else config. Any other kind of location cannot be read by a shell script.
config_dir() {
  local d="${ORPHERA_CONFIG_DIR:-config}"
  d="${d#file://}"
  case "$d" in
    *://*) echo "ORPHERA_CONFIG_DIR is $d: these scripts read files only" >&2; return 1 ;;
  esac
  printf '%s\n' "${d%/}"
}

# The inventory file: ORPHERA_INVENTORY as a path or a file: URI, else inventory.yaml.
inventory_file() {
  local f="${ORPHERA_INVENTORY:-inventory.yaml}"
  f="${f#file://}"
  case "$f" in
    *://*) echo "ORPHERA_INVENTORY is $f: these scripts read files only" >&2; return 1 ;;
  esac
  printf '%s\n' "$f"
}

# The hypervisors, as one line of names separated by spaces: the members of the inventory group named
# `hypervisors` (read with `orphera nodes --groups`, so a database inventory works too); if there is no such
# group, or it is empty, or `orphera` cannot be run, the environment variable HYPERVISORS; if that is empty
# too, gs1 gs2 gs3 st0. The group comes first, so HYPERVISORS only counts while the inventory has none.
hypervisor_list() {
  local line members=""
  if command -v orphera >/dev/null 2>&1; then
    while IFS= read -r line; do
      [ "${line%%:*}" = hypervisors ] && members=${line#*:}
    done < <(orphera nodes --groups 2>/dev/null)
  fi
  members=$(printf '%s' "$members" | tr -s ' \t,' ' ' | sed 's/^ //; s/ $//')
  if [ -n "$members" ]; then
    printf '%s\n' "$members"
  elif [ -n "${HYPERVISORS:-}" ]; then
    printf '%s\n' "$HYPERVISORS"
  else
    printf '%s\n' "gs1 gs2 gs3 st0"
  fi
}

# --nodes V1,V2: a comma-separated list (each item a name, a bare number or a config file, as the script says) goes
# into NODE_ARGS, in order. Node and VM names are only taken after --nodes, never as bare arguments, as for the
# orphera commands: a bare argument is refused by unexpected_arg.
nodes_option() {
  NODE_ARGS=()
  local item IFS=,
  case "${1:-}" in
    -*) echo "--nodes needs a comma-separated list of names, for example --nodes tst7,tst8" >&2; exit 2 ;;
  esac
  for item in ${1:-}; do
    [ -z "$item" ] || NODE_ARGS+=("$item")
  done
  [ "${#NODE_ARGS[@]}" -gt 0 ] || {
    echo "--nodes needs a comma-separated list of names, for example --nodes tst7,tst8" >&2; exit 2; }
}

unexpected_arg() {
  echo "unexpected argument '$1': names are given after --nodes (for example --nodes tst7,tst8)" >&2
  exit 2
}

# The MAC of an IPv4 address by the rule for VMs built through Ironic (VmMacs in ConfigYaml.scala; keep the two the
# same): 52:54:00 and the last three octets in hex. 10.10.1.81 gives 52:54:00:0a:01:51. The provisioning NIC's MAC
# is that of the same last octet on 10.10.4.0/24: ironic_mac <config> nic0|pxe gives either, from the config's mac:
# if it has one, else by the rule.
mac_of_ipv4() {
  local b c d
  IFS=. read -r _ b c d <<<"$1"
  printf '52:54:00:%02x:%02x:%02x\n' "$b" "$c" "$d"
}
ironic_mac() {  # ironic_mac <config file> nic0|pxe
  local f=$1 which=$2 mac ip
  mac=$(awk -v b="$which" '$0 ~ "^  " b ":" { inb = 1; next } inb && /^  [^ ]/ { inb = 0 } inb && $1 == "mac:" { gsub(/["\x27]/, "", $2); print $2; exit }' "$f")
  if [ -n "$mac" ]; then printf '%s\n' "$mac" | tr 'A-F' 'a-f'; return; fi
  ip=$(awk '/^  nic0:/ { inb = 1; next } inb && /^  [^ ]/ { inb = 0 } inb && $1 == "ipaddress:" { gsub(/["\x27]/, "", $2); print $2; exit }' "$f")
  [ -n "$ip" ] || return 1
  case "$which" in
    nic0) mac_of_ipv4 "$ip" ;;
    pxe) mac_of_ipv4 "10.10.4.${ip##*.}" ;;
    *) return 1 ;;
  esac
}
