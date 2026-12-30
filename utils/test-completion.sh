#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Tests orphera-completion.bash: runs its completion functions on command lines, with stand-ins for the
# bash-completion helpers (_init_completion, _filedir, compopt), so it needs neither the bash-completion package
# nor an orphera, a ZFS pool or a lab. The helpers' stand-ins record what they were asked: `_filedir json` gives
# "FILEDIR json". Also checks that every verb in the help text of the CLI is completed, so a new verb cannot be
# forgotten. Run from anywhere: make check-shell-tools
set -u
cd "$(dirname "$0")/.." || exit 1
fail=0
ok()  { printf '  ok    %s\n' "$1"; }
bad() { printf '  FAIL  %s\n' "$1"; fail=$((fail + 1)); }
eq()  { if [ "$2" = "$3" ]; then ok "$1"; else bad "$1: expected '$3', got '$2'"; fi; }
# has <what> <output> <word>...: every word is one of the words of the output
has() {
  local what="$1" out="$2" w miss=""
  shift 2
  for w in "$@"; do case " $out " in *" $w "*) ;; *) miss="$miss $w" ;; esac; done
  if [ -z "$miss" ]; then ok "$what"; else bad "$what: missing$miss in '$out'"; fi
}

tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT

# The stand-ins. They set the caller's variables, as the real ones do (bash scopes them dynamically).
_init_completion() { cur=${COMP_WORDS[COMP_CWORD]}; prev=${COMP_WORDS[COMP_CWORD-1]}; words=("${COMP_WORDS[@]}"); cword=$COMP_CWORD; }
_filedir() { COMPREPLY=("FILEDIR${*:+ $*}"); }
compopt() { return 0; }

. ./orphera-completion.bash

# comp <command line> <function>: what the function offers at the end of the line (a trailing space starts a new word)
comp() {
  local line="$1" fn="$2"
  local -a w
  read -ra w <<<"$line"
  [[ "$line" == *" " ]] && w+=("")
  COMP_WORDS=("${w[@]}"); COMP_CWORD=$((${#w[@]} - 1)); COMPREPLY=()
  "$fn"
  echo "${COMPREPLY[*]:-}"
}
o() { comp "$1" _orphera_completions; }

# --- every verb of the help text is completed
verbs=$(sed -n 's/^      |  \([a-z][a-z0-9-]*\)[ ].*/\1/p' orchestrator/src/main/scala/orphera/orchestrator/Cli.scala | sort -u)
missing=""
for v in $verbs; do
  case " $(o "orphera $v") " in *" $v "*) ;; *) missing="$missing $v" ;; esac
done
eq "every verb in the help text is offered" "$missing" ""

# --- the verbs added with the Scala ports
eq "validate-schemas is offered"      "$(o 'orphera val')"                         "validate-schemas"
eq "slim-catalogue is offered"        "$(o 'orphera sl')"                          "slim-catalogue"
eq "zfs-backup-sets is offered"       "$(o 'orphera zf')"                          "zfs-backup-sets"
eq "db is offered"                    "$(o 'orphera d' | tr ' ' '\n' | grep -x db)" "db"

# --- bmc-port: its actions, then VMs (the config files) or hypervisors (the port tables)
mkdir -p "$tmp/cfg/bmc-ports"
printf 'params:\n  hypervisor: gs9\n  hostname: tst30\n' > "$tmp/cfg/tst30.yaml"
printf "params:\n  hypervisor: 'gs2'\n  hostname: tst17\n" > "$tmp/cfg/tst17.yaml"
: > "$tmp/cfg/bmc-ports/gs9.yaml"
has "bmc-port: its actions"           "$(o 'orphera bmc-port ')" list port allocate release move check import
eq "bmc-port allocate: the VMs"       "$(ORPHERA_CONFIG_DIR=$tmp/cfg o 'orphera bmc-port allocate tst')" "tst17 tst30"
eq "bmc-port allocate: --range"       "$(o 'orphera bmc-port allocate --r')"     "--range"
eq "bmc-port check: the tables"       "$(ORPHERA_CONFIG_DIR=$tmp/cfg o 'orphera bmc-port check ')" "gs9"
eq "bmc-port move: then a hypervisor" "$(ORPHERA_CONFIG_DIR=$tmp/cfg o 'orphera bmc-port move tst30 ')" "gs9"
eq "bmc-port import: the hypervisors of the configs" "$(ORPHERA_CONFIG_DIR=$tmp/cfg o 'orphera bmc-port import ')" "gs2 gs9"

eq "validate-schemas: --schemas"      "$(o 'orphera validate-schemas --sc')"       "--schemas"
eq "validate-schemas: a directory"    "$(o 'orphera validate-schemas --schemas ')" "FILEDIR -d"
eq "validate-schemas: config files"   "$(o 'orphera validate-schemas ')"           "FILEDIR @(yaml|yml)"

eq "db: load or export"               "$(o 'orphera db ')"                         "load export"
eq "db load: its options"             "$(o 'orphera db load --')"                  "--replace --schemas"
eq "db load: files"                   "$(o 'orphera db load ')"                    "FILEDIR @(yaml|yml)"
eq "db load: a schemas directory"     "$(o 'orphera db load --schemas ')"          "FILEDIR -d"
eq "db export: its options"           "$(o 'orphera db export --')"                "--from --out --force --compare"
eq "db export: the location"          "$(o 'orphera db export --from m')"          "mariadb://"
eq "db export: an output directory"   "$(o 'orphera db export --out ')"           "FILEDIR -d"

eq "slim-catalogue: json files"       "$(o 'orphera slim-catalogue ')"             "FILEDIR json"

eq "nodes: --protected"               "$(o 'orphera nodes --prot')"                "--protected"
eq "nodes: --unprotected"             "$(o 'orphera nodes --unp')"                 "--unprotected"

# --- zfs-backup-sets: the verb and the script offer the same, and the pools come from zfs
has "zfs-backup-sets: its options" "$(o 'orphera zfs-backup-sets -')" --input --pool --live-root --keep --delete --yes -v --verbose
eq "zfs-backup-sets: an input file"   "$(o 'orphera zfs-backup-sets --input ')"    "FILEDIR"
eq "zfs-backup-sets: --keep takes a number" "$(o 'orphera zfs-backup-sets --keep ')" ""
mkdir -p "$tmp/bin"
cat > "$tmp/bin/zfs" <<'SH'
#!/bin/sh
[ "$1 $2 $3 $4 $5" = "list -H -o name -d" ] && [ "$6" = 0 ] || exit 2
printf 'tank\ntank-backup-ext\n'
SH
chmod +x "$tmp/bin/zfs"
eq "zfs-backup-sets: the pools"       "$(PATH="$tmp/bin:$PATH" o 'orphera zfs-backup-sets --pool ')"    "tank tank-backup-ext"
eq "zfs-backup-sets: a pool by prefix" "$(PATH="$tmp/bin:$PATH" o 'orphera zfs-backup-sets --pool tank-')" "tank-backup-ext"
eq "zfs-backup-sets: no zfs, no pools" "$(PATH="/usr/bin:/bin" o 'orphera zfs-backup-sets --pool ' | sed 's/^$//')" ""
eq "zfs-backup-sets.py: its options"  "$(comp 'zfs-backup-sets.py --ke' _zfs_backup_sets_script_completions)" "--keep"
eq "zfs-backup-sets.py is registered" "$(complete -p utils/zfs-backup-sets.py | sed 's/.*-F \([^ ]*\) .*/\1/')" "_zfs_backup_sets_script_completions"

# --- the prod scripts
p() { comp "$1" _prod_script_completions; }
steps=$(sed -n 's/^ALL_STEPS=(\(.*\))$/\1/p' utils/prod-build.sh)
eq "prod-build.sh --from: the steps of the script" "$(p 'utils/prod-build.sh --from ')" "$steps"
has "prod-build.sh --only: skyline and e2e" "$(p 'utils/prod-build.sh --only ')" skyline e2e
eq "prod-build.sh --only: by prefix"  "$(p 'utils/prod-build.sh --only sk')"       "skyline"
eq "prod-build.sh: the options"       "$(p 'utils/prod-build.sh --')"              "--yes --from --only --list --help"
printf 'ALL_STEPS=(one two three)\n' > "$tmp/prod-build.sh"
eq "prod-build.sh: steps read from the script that was typed" "$(p "$tmp/prod-build.sh --from t")" "two three"
eq "prod-build.sh: not found: the built-in steps" "$(cd "$tmp" && PATH=/usr/bin:/bin p 'nonesuch/prod-build.sh --only e')" "e2e"
has "prod-startup.sh: the options" "$(p 'utils/prod-startup.sh --')" --yes --start-vms --bootstrap
has "prod-shutdown.sh: the options" "$(p 'utils/prod-shutdown.sh --')" --yes --poweroff --ceph --allow-instances
has "lab-shutdown.sh: the options" "$(p 'utils/lab-shutdown.sh --')" --yes --poweroff --stacks --allow-jobs
has "lab-startup.sh: the options" "$(p 'utils/lab-startup.sh --')" --yes --start-vms --stacks
eq "lab-shutdown.sh --stacks: the stacks" "$(p 'utils/lab-shutdown.sh --stacks ')" "slurm kafka lustre postgres ipa openbao"
eq "lab-startup.sh --stacks: by prefix" "$(p 'utils/lab-startup.sh --stacks ku')" ""
eq "lab-startup.sh --stacks: a second stack, the first not offered again" "$(p 'utils/lab-startup.sh --stacks lustre,')" "lustre,slurm lustre,kafka lustre,postgres lustre,ipa lustre,openbao"
eq "shutdown-all.sh: the options" "$(p 'utils/shutdown-all.sh --')" "--yes --keep-ceph --allow-instances --allow-jobs --wait --help"
eq "shutdown-all.sh: by prefix" "$(p 'utils/shutdown-all.sh --a')" "--allow-instances --allow-jobs"
eq "shutdown-all.sh --wait takes a number" "$(p 'utils/shutdown-all.sh --wait ')" ""
eq "shutdown-all.sh is registered" "$(complete -p ./utils/shutdown-all.sh | sed 's/.*-F \([^ ]*\) .*/\1/')" "_prod_script_completions"
eq "tempest-start.sh: the options" "$(p 'utils/tempest-start.sh --')" "--verb --yes --log --skip-check --help"
eq "tempest-progress.sh: the options" "$(p 'utils/tempest-progress.sh --')" "--verb --log --expected --help"
eq "tempest-start.sh --verb offers the verbs the script accepts" "$(p 'utils/tempest-start.sh --verb ')" "full designate octavia trove magnum swift"
eq "tempest-progress.sh --verb offers the same" "$(p 'utils/tempest-progress.sh --verb t')" "trove"
# every verb offered is one the script accepts: the script's own check, run for each with an `orphera` that fails at
# once, so that nothing is started
mkdir -p "$tmp/nobin"; printf '#!/bin/sh\nexit 1\n' > "$tmp/nobin/orphera"; chmod +x "$tmp/nobin/orphera"
for v in $(p 'utils/tempest-start.sh --verb '); do
  out=$(PATH="$tmp/nobin:$PATH" utils/tempest-start.sh --verb "$v" --yes --skip-check 2>&1 </dev/null)
  case "$out" in *"--verb is "*) bad "tempest-start.sh refuses the offered verb $v: $out" ;; *) ok "tempest-start.sh accepts the offered verb $v" ;; esac
done
out=$(utils/tempest-start.sh --verb nonsense 2>&1 </dev/null)
case "$out" in *"--verb is "*) ok "tempest-start.sh refuses a verb that is not offered" ;; *) bad "tempest-start.sh did not refuse 'nonsense': $out" ;; esac
eq "ilo-cert.sh: the options" "$(p 'utils/ilo-cert.sh --')" "--yes --dry-run --out-dir --user --help"
eq "ilo-cert.sh --out-dir takes a directory" "$(p 'utils/ilo-cert.sh --out-dir ')" "FILEDIR -d"
eq "ilo-cert.sh --user takes a name" "$(p 'utils/ilo-cert.sh --user ')" ""
eq "set-agent-token.sh: the options" "$(p 'utils/set-agent-token.sh --')" "--nodes --help"
eq "set-agent-kerberos.sh: the options" "$(p 'utils/set-agent-kerberos.sh --')" "--nodes --off --realm --help"
eq "set-agent-kerberos.sh --realm takes a name" "$(p 'utils/set-agent-kerberos.sh --realm ')" ""
eq "rotate-lab-secrets.sh: the options" "$(p 'utils/rotate-lab-secrets.sh --')" "--yes --help"
for t in ilo-cert set-agent-token set-agent-kerberos rotate-lab-secrets; do
  eq "$t.sh is registered" "$(complete -p ./utils/$t.sh | sed 's/.*-F \([^ ]*\) .*/\1/')" "_prod_script_completions"
done

# start-vm.sh has --retries of its own (a number); scan-vm-sizes.sh has --help
v() { ORPHERA_CONFIG_DIR=$tmp/cfg comp "$1" "$2"; }
eq "start-vm.sh: the options" "$(v 'utils/start-vm.sh --' _vm_script_completions)" "--retries --nodes --parallel --node-groups --exclude-nodes --help"
eq "start-vm.sh --retries takes a number" "$(v 'utils/start-vm.sh --retries ' _vm_script_completions)" ""
eq "stop-vm.sh does not offer --retries" "$(v 'utils/stop-vm.sh --r' _vm_script_completions)" ""
eq "scan-vm-sizes.sh: the options" "$(v 'utils/scan-vm-sizes.sh --' _scan_vm_sizes_completions)" "--nodes --help"

# vbmc-vm.sh: the action, then VM names, hypervisors, power states or boot devices (as the script's own checks)
b() { ORPHERA_CONFIG_DIR=$tmp/cfg comp "$1" _vbmc_vm_completions; }
eq "vbmc-vm.sh is registered" "$(complete -p ./utils/vbmc-vm.sh | sed 's/.*-F \([^ ]*\) .*/\1/')" "_vbmc_vm_completions"
eq "vbmc-vm.sh: the actions" "$(b 'utils/vbmc-vm.sh ')" "add remove start stop list power bootdev --help"
eq "vbmc-vm.sh add: --all and the VMs" "$(b 'utils/vbmc-vm.sh add ')" "--all tst17 tst30"
eq "vbmc-vm.sh add: only VMs after the first" "$(b 'utils/vbmc-vm.sh add tst17 ')" "tst17 tst30"
eq "vbmc-vm.sh power: a VM, then a state" "$(b 'utils/vbmc-vm.sh power tst1')" "tst17"
eq "vbmc-vm.sh power: the states" "$(b 'utils/vbmc-vm.sh power tst17 ')" "on off soft cycle reset status"
eq "vbmc-vm.sh power: nothing after the state" "$(b 'utils/vbmc-vm.sh power tst17 on ')" ""
eq "vbmc-vm.sh bootdev: the devices" "$(b 'utils/vbmc-vm.sh bootdev tst30 ')" "pxe disk cdrom"
# the lists in the completion are the ones the script accepts
for st in on off soft cycle reset status; do case " $(b 'utils/vbmc-vm.sh power tst17 ') " in *" $st "*) ;; *) bad "vbmc-vm.sh power $st is not completed" ;; esac; done
grep -q 'on|off|soft|cycle|reset|status)' utils/vbmc-vm.sh && grep -q 'pxe|disk|cdrom)' utils/vbmc-vm.sh; eq "the script still accepts exactly those states and devices" "$?" "0"

# utils/ilo.py and utils/os10.py: the actions come from the tool's own --help (run here), then the options and files
q() { comp "$1" _py_tool_completions; }
eq "ilo.py is registered" "$(complete -p ./utils/ilo.py | sed 's/.*-F \([^ ]*\) .*/\1/')" "_py_tool_completions"
eq "os10.py is registered" "$(complete -p os10.py | sed 's/.*-F \([^ ]*\) .*/\1/')" "_py_tool_completions"
eq "ilo.py: the actions" "$(q 'utils/ilo.py ')" "status on off shutdown reset soft-reset cert csr install-cert"
eq "ilo.py: an action by its first letters" "$(q 'utils/ilo.py in')" "install-cert"
eq "ilo.py: after the action comes the address, nothing to offer" "$(q 'utils/ilo.py status ')" ""
eq "ilo.py: after an option and its value the action is still next" "$(q 'utils/ilo.py -u admin --timeout 60 s')" "status shutdown soft-reset"
eq "ilo.py: --cert takes a file" "$(q 'utils/ilo.py install-cert --cert ')" "FILEDIR"
eq "ilo.py: --out-dir takes a directory" "$(q 'utils/ilo.py csr --out-dir ')" "FILEDIR -d"
eq "ilo.py: --user takes a name" "$(q 'utils/ilo.py --user ')" ""
has "ilo.py: the options" "$(q 'utils/ilo.py --')" --password-file --secret --cacert --dry-run --no-wait --timeout --cn --out-dir --cert --country --state --city --org --unit --yes --insecure
eq "os10.py: the actions" "$(q 'utils/os10.py ')" "interfaces vlans vlan port get operations schema save backup set-description set-mtu set-speed set-mode vlan-create vlan-delete vlan-add vlan-remove"
eq "os10.py: the options" "$(q 'utils/os10.py --')" "--yes --untagged --dry-run --user --password-file --secret --insecure --cacert --json --help"
# every action and option the two tools really have is offered: from their own --help
for tool in ilo os10; do
  help=$(python3 utils/$tool.py -h 2>&1 | tr '\n' ' ')
  offered=" $(q "utils/$tool.py --") "
  for o in $(grep -oE -- ' --[a-z][-a-z0-9]*' <<<"$help" | sort -u); do
    case "$offered" in *" $o "*) ;; *) bad "$tool.py: the option $o is not completed" ;; esac
  done
done
ok "every option of ilo.py and os10.py is completed"
eq "tempest-progress.sh --expected takes a number" "$(p 'utils/tempest-progress.sh --expected ')" ""
eq "tempest-check.sh offers only --help" "$(p 'utils/tempest-check.sh --')" "--help"
eq "tempest-start.sh is registered" "$(complete -p ./utils/tempest-start.sh | sed 's/.*-F \([^ ]*\) .*/\1/')" "_prod_script_completions"
has "prod-cloud-test.sh: the options" "$(p 'utils/prod-cloud-test.sh --')" --image --network --keep
has "sync-never-reboot.sh: the options" "$(p 'utils/sync-never-reboot.sh -')" --apply --prune -I
has "fping-nodes.sh: the options" "$(p 'utils/fping-nodes.sh --')" --nodes --node-groups --exclude-nodes --count --alive --unreachable --cluster-ip
printf 'PROD_CONTROL_NODES="a0=10.0.0.1 a1=10.0.0.2"\nPROD_COMPUTE_NODES="c0=10.0.0.3"\n' > "$tmp/site.env"
eq "prod-startup.sh --bootstrap: the control nodes" "$(PROD_SITE=$tmp/site.env p 'utils/prod-startup.sh --bootstrap ')" "a0 a1"
eq "prod-startup.sh --bootstrap: by prefix" "$(PROD_SITE=$tmp/site.env p 'utils/prod-startup.sh --bootstrap a1')" "a1"
eq "prod-startup.sh --bootstrap: the real site file" "$(unset PROD_SITE; p 'utils/prod-startup.sh --bootstrap ')" "$(sed -n 's/^PROD_CONTROL_NODES="\(.*\)"$/\1/p' config/prod-site.env | tr ' ' '\n' | sed 's/=.*//' | tr '\n' ' ' | sed 's/ $//')"
eq "prod-startup.sh --bootstrap: no site file, no names" "$(PROD_SITE=$tmp/none.env p 'utils/prod-startup.sh --bootstrap ')" ""
printf 'nodes:\n  - name: tst0\n  - name: tst1\n  - name: web1\n' > "$tmp/inv.yaml"
eq "fping-nodes.sh --nodes: names from the inventory" "$(ORPHERA_INVENTORY=$tmp/inv.yaml p 'utils/fping-nodes.sh --nodes ts')" "tst0 tst1"
eq "sync-never-reboot.sh -I: a file"  "$(p 'utils/sync-never-reboot.sh -I ')"      "FILEDIR"
eq "prod-build.sh is registered"      "$(complete -p ./utils/prod-build.sh | sed 's/.*-F \([^ ]*\) .*/\1/')" "_prod_script_completions"

# --- the retry options of the commands that change a node, and every option of the help text
for v in install remove autoremove dist-upgrade copy write-file network-apply reboot run; do
  has "$v: --retries and --retry-delay" "$(o "orphera $v --")" --retries --retry-delay
done
eq "--retries takes a number" "$(o 'orphera install --retries ')"      ""
eq "--retry-delay takes a number" "$(o 'orphera run --retry-delay ')" ""
has "apply: --exclude-nodes" "$(o 'orphera apply --')" --exclude-nodes --nodes --check
flags=$(sed -n '/^  val usage/,/^    """.stripMargin/p' orchestrator/src/main/scala/orphera/orchestrator/Cli.scala | grep -oE '(^|[ \[(|<])--[a-z][a-z0-9-]*' | tr -d ' [(|<' | sort -u)
missing=""
for f in $flags; do grep -q -- "$f" orphera-completion.bash || missing="$missing $f"; done
eq "every option in the help text is somewhere in the completion" "$missing" ""

if [ "$fail" -eq 0 ]; then echo "test-completion: all checks passed"; else echo "test-completion: $fail failed"; exit 1; fi
