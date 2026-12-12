#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Tests utils/lab-shutdown.sh and utils/lab-startup.sh without a lab:
#   - the scripts that unmount the Lustre targets and clients are cut out of utils/lab-site.sh and run here against
#     stand-in `findmnt`, `blkid` and `umount`: each kind unmounts only its own targets (the OSTs; every MDT but
#     MDT0000; MDT0000; the MGS), client mounts are never touched by the target scripts and only they are touched by
#     the client script, and a mount that will not unmount fails the script;
#   - the dry runs list the stages in the order the design needs (Slurm, Kafka, PostgreSQL, Lustre clients, OSTs, MDT1,
#     MDT0, MGS going down; the reverse coming up), --stacks narrows them, bad options are refused;
#   - --yes runs against a stand-in `orphera` that records what it is asked and plays the nodes: the order of the
#     calls, nodes that are off being skipped, running jobs refusing the shutdown (and --allow-jobs going on), Lustre
#     refusing to stop under a running Slurm, the power-off order, a Lustre server that is off stopping the start,
#     the clients handed to lustre_cluster_script.scala, a node Slurm has down being resumed.
#   - the FreeIPA and OpenBao stages: the replicas stopped before the server, the server started first and waited for
#     (`ipactl status`), OpenBao started and unsealed with bao_unseal.scala, and the two waits run against stand-in
#     `ipactl` and `bao`.
#   - the PostgreSQL scripts (stop Patroni only where /replica answers 200, no postgres process left, the wait for one
#     leader and every replica in sync) run against stand-in `curl`, `systemctl`, `pgrep` and `sleep`.
# The output of every command that is meant to fail is captured and asserted on; nothing is printed for it.
#
#   utils/test-lab-power.sh
# Exit code 1 if any check fails.
set -u
repo=$(cd "$(dirname "$0")/.." && pwd)
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
fails=0 passes=0
ok() { if [ "$2" -eq 0 ]; then passes=$((passes + 1)); [ -z "${CHECK_VERBOSE:-}" ] || echo "PASS: $1"; else fails=$((fails + 1)); echo "FAIL: $1 ${3:-}"; fi; }

# order <file> <pattern>...: the first line each pattern matches is after the one before (basic regular expressions).
order() {
  local f=$1 prev=0 p n; shift
  for p in "$@"; do
    n=$(grep -n -m1 -- "$p" "$f" | cut -d: -f1)
    [ -n "$n" ] && [ "$n" -gt "$prev" ] || { echo "not in order at: $p (line ${n:-none}, after line $prev)"; return 1; }
    prev=$n
  done
}

# --- 1. the unmount scripts, against stand-in commands
. "$repo/utils/lab-site.sh"
mkdir -p "$T/bin"
cat > "$T/bin/findmnt" <<'STUB'
#!/usr/bin/env bash
cat <<'MOUNTS'
/lustre/mgs /dev/sdb
/lustre/lfs0-mdt0 /dev/sdc
/lustre/lfs0-mdt1 /dev/sdd
/lustre/lfs0-ost0 /dev/sde
/lustre/lfs0-ost1 /dev/sdf
/mnt/lfs0 10.10.5.55@tcp:/lfs0
MOUNTS
STUB
cat > "$T/bin/blkid" <<'STUB'
#!/usr/bin/env bash
case "${@: -1}" in
  /dev/sdb) echo MGS ;; /dev/sdc) echo lfs0-MDT0000 ;; /dev/sdd) echo lfs0-MDT0001 ;;
  /dev/sde) echo lfs0-OST0000 ;; /dev/sdf) echo lfs0-OST0001 ;;
esac
STUB
cat > "$T/bin/umount" <<'STUB'
#!/usr/bin/env bash
echo "$1" >> "$STUB_UMOUNTED"
[ "$1" != "${STUB_BUSY:-}" ]
STUB
chmod +x "$T/bin/findmnt" "$T/bin/blkid" "$T/bin/umount"
export STUB_UMOUNTED="$T/umounted"
umounted() { # umounted <script>: the mount points it unmounted, sorted, space-separated
  : > "$STUB_UMOUNTED"; PATH="$T/bin:$PATH" sh -c "$1" >/dev/null 2>&1
  sort "$STUB_UMOUNTED" | tr '\n' ' '
}
kind_script() { echo "${LAB_UMOUNT_TARGETS//@KIND@/$1}"; }
[ "$(umounted "$(kind_script ost)")" = "/lustre/lfs0-ost0 /lustre/lfs0-ost1 " ]; ok "ost: only the OSTs are unmounted" $? "$(umounted "$(kind_script ost)")"
[ "$(umounted "$(kind_script mdt1)")" = "/lustre/lfs0-mdt1 " ];                   ok "mdt1: only MDT0001, not MDT0000" $? "$(umounted "$(kind_script mdt1)")"
[ "$(umounted "$(kind_script mdt0)")" = "/lustre/lfs0-mdt0 " ];                   ok "mdt0: only MDT0000" $? "$(umounted "$(kind_script mdt0)")"
[ "$(umounted "$(kind_script mgs)")" = "/lustre/mgs " ];                          ok "mgs: only the MGS" $? "$(umounted "$(kind_script mgs)")"
[ "$(umounted "$LAB_UMOUNT_CLIENTS")" = "/mnt/lfs0 " ];                           ok "clients: only the client mount, no target" $? "$(umounted "$LAB_UMOUNT_CLIENTS")"
out=$(STUB_BUSY=/lustre/lfs0-ost1 PATH="$T/bin:$PATH" sh -c "$(kind_script ost)" 2>&1); rc=$?
[ "$rc" -ne 0 ] && [[ $out == *"/lustre/lfs0-ost1 would not unmount"* ]];         ok "a busy target fails the script and is named" $? "$out"
out=$(STUB_BUSY=/mnt/lfs0 PATH="$T/bin:$PATH" sh -c "$LAB_UMOUNT_CLIENTS" 2>&1); rc=$?
[ "$rc" -ne 0 ] && [[ $out == *"/mnt/lfs0 would not unmount"* ]];                 ok "a busy client mount fails the script and is named" $? "$out"

# --- 2. the dry runs
down=$("$repo/utils/lab-shutdown.sh" 2>&1); echo "$down" > "$T/down"
order "$T/down" "stage: Slurm: no running jobs" "stage: Slurm compute nodes (lu1,lu2,lu3)" "stage: Slurm controller" \
  "stage: Kafka on kf2" "stage: Kafka on kf1" "stage: Kafka on kf0" "stage: PostgreSQL client access" \
  "stage: PostgreSQL: Patroni on the replicas" "stage: PostgreSQL: Patroni on the leader" "stage: PostgreSQL: no postgres process" "stage: PostgreSQL: etcd" \
  "stage: OpenBao on bao2" "stage: OpenBao on bao1" "stage: OpenBao on bao0" "stage: FreeIPA on ipa1" "stage: FreeIPA on ipa0" \
  "stage: Lustre clients" \
  "stage: Lustre targets: the OSTs" "stage: Lustre targets: every MDT but MDT0000" "stage: Lustre targets: MDT0000" "stage: Lustre targets: the MGS"; ok "shutdown dry run: Slurm, Kafka (kf2 first), PostgreSQL, clients, OSTs, MDT1, MDT0, MGS" $? "$down"
[[ $down == *"dry run: nothing was stopped"* ]]; ok "shutdown dry run says nothing was stopped" $? "$down"
up=$("$repo/utils/lab-startup.sh" --start-vms 2>&1); echo "$up" > "$T/up"
order "$T/up" "stage: start the VMs" "stage: FreeIPA on ipa0" "stage: FreeIPA: every service runs on ipa0" "stage: FreeIPA on ipa1" "stage: Lustre: every server answers" "lustre_cluster_script.scala (modules" "lustre_client.scala for the Ubuntu" \
  "stage: Kafka (kf0,kf1,kf2)" "stage: PostgreSQL: etcd (pg0,pg1,pg2)" "stage: PostgreSQL: etcd answers" "stage: PostgreSQL: Patroni (pg0,pg1,pg2)" \
  "stage: PostgreSQL: one leader" "stage: PostgreSQL client access" "stage: OpenBao (bao0,bao1,bao2)" "stage: OpenBao: unseal" "stage: OpenBao: every node is unsealed" "stage: Slurm: /mnt/lfs0 is mounted" "stage: munge" "stage: Slurm controller" "stage: Slurm compute nodes" "stage: Slurm: every compute node is idle"; ok "startup dry run: VMs, Lustre, Kafka, PostgreSQL, Slurm (controller, then compute)" $? "$up"
out=$("$repo/utils/lab-shutdown.sh" --stacks kafka 2>&1)
[[ $out == *"Kafka on kf0"* && $out != *"Lustre"* && $out != *"Slurm"* && $out != *"PostgreSQL"* ]]; ok "--stacks kafka: only Kafka" $? "$out"
out=$("$repo/utils/lab-shutdown.sh" --stacks postgres 2>&1)
[[ $out == *"PostgreSQL: etcd"* && $out != *"Kafka"* && $out != *"Lustre"* && $out != *"Slurm"* ]]; ok "--stacks postgres: only PostgreSQL" $? "$out"
out=$("$repo/utils/lab-shutdown.sh" --stacks ipa,openbao 2>&1)
[[ $out == *"OpenBao on bao0"* && $out == *"FreeIPA on ipa0"* && $out != *"Kafka"* && $out != *"Lustre"* && $out != *"PostgreSQL"* ]]; ok "--stacks ipa,openbao: only those two" $? "$out"
out=$("$repo/utils/lab-startup.sh" --stacks openbao 2>&1)
[[ $out == *"bao_unseal.scala"* && $out != *"FreeIPA"* && $out != *"Slurm controller"* ]]; ok "startup --stacks openbao: only OpenBao" $? "$out"
out=$("$repo/utils/lab-startup.sh" --stacks lustre 2>&1)
[[ $out == *"lustre_cluster_script.scala"* && $out != *"Kafka"* && $out != *"PostgreSQL"* && $out != *"Slurm controller"* ]]; ok "startup --stacks lustre: only Lustre" $? "$out"
out=$("$repo/utils/lab-shutdown.sh" --stacks hdfs 2>&1); rc=$?
[ "$rc" -eq 2 ] && [[ $out == *"unknown stack: hdfs"* ]];                           ok "an unknown stack is refused" $? "$out"
out=$("$repo/utils/lab-shutdown.sh" --poweroff 2>&1); rc=$?
[ "$rc" -eq 2 ] && [[ $out == *"--poweroff needs --yes"* ]];                        ok "--poweroff without --yes is refused" $? "$out"

# --- 3. --yes against a stand-in orphera
cat > "$T/bin/orphera" <<'STUB'
#!/usr/bin/env bash
# run true --nodes N --timeout T | run sh -c SCRIPT --nodes N --timeout T | shutdown --nodes N --yes --delay 5 | playbook FILE
case "$1" in
  run)
    if [ "$2" = true ]; then case " ${STUB_OFF:-} " in *" $4 "*) exit 1 ;; esac; exit 0; fi
    script=$4 nodes=$6
    echo "run|$nodes|$(printf '%s' "$script" | tr '\n' ' ')" >> "$STUB_CALLS"
    case "$script" in
      *squeue*) [ -z "${STUB_JOBS:-}" ] || { echo "1 running job(s)"; exit 1; } ;;
      *'systemctl is-active --quiet $u'*) [ -z "${STUB_SLURM_ACTIVE:-}" ] || exit 1 ;;
      *"is not mounted"*) [ -z "${STUB_NO_MOUNT:-}" ] || exit 1 ;;
    esac
    exit 0 ;;
  shutdown) echo "shutdown|$3" >> "$STUB_CALLS" ;;
  apply) echo "apply|$2|$4" >> "$STUB_CALLS"; [ -z "${STUB_APPLY_FAILS:-}" ] || exit 1 ;;
  playbook) echo "playbook|$2|clients=${LUSTRE_CLIENTS-unset}|ubuntu=${LUSTRE_UBUNTU_CLIENTS-unset}" >> "$STUB_CALLS" ;;
esac
exit 0
STUB
printf '#!/bin/sh\nexit 0\n' > "$T/bin/sleep"
cat > "$T/bin/vmctl" <<'STUB'
#!/usr/bin/env bash
echo "vmctl|$3" >> "$STUB_CALLS"
STUB
chmod +x "$T/bin/orphera" "$T/bin/sleep" "$T/bin/vmctl"
export STUB_CALLS="$T/calls" LAB_VMCTL="$T/bin/vmctl"
yes_run() { : > "$STUB_CALLS"; PATH="$T/bin:$PATH" "$@" 2>&1; }

out=$(yes_run "$repo/utils/lab-shutdown.sh" --yes --poweroff); rc=$?
[ "$rc" -eq 0 ]; ok "shutdown --yes --poweroff succeeds" $? "$out"
order "$STUB_CALLS" "run|lu0|.*squeue" "run|lu1,lu2,lu3|.*stopping slurmd" "run|lu0|.*stopping slurmctld.*stopping slurmdbd.*stopping mariadb" \
  "run|kf2|.*stopping kafka" "run|kf1|.*stopping kafka" "run|kf0|.*stopping kafka" \
  "run|pg0,pg1,pg2|.*stopping keepalived.*stopping haproxy" "run|pg0,pg1,pg2|.*a replica, stopping patroni" "run|pg0,pg1,pg2|.*systemctl cat patroni.service" \
  "run|pg0,pg1,pg2|.*PostgreSQL is stopped" "run|pg0,pg1,pg2|.*stopping etcd" \
  "client mount(s) unmounted" "kind=ost" "kind=mdt1" "kind=mdt0" "kind=mgs"; ok "shutdown --yes: the commands go out in the designed order" $? "$(cat "$STUB_CALLS")"
po=$(grep '^shutdown|' "$STUB_CALLS" | cut -d'|' -f2 | tr '\n' ' ')
[ "$po" = "lu3 lu2 lu1 lu0 kf2 kf1 kf0 pg2 pg1 pg0 bao2 bao1 bao0 ipa1 ipa0 tst50 tst49 tst48 tst47 tst46 tst45 tst44 tst43 " ]; ok "the VMs power off: Slurm, Kafka, PostgreSQL, OpenBao, FreeIPA, the other clients, the Lustre servers last" $? "$po"

out=$(STUB_OFF="tst49 kf1" yes_run "$repo/utils/lab-shutdown.sh" --yes --poweroff); rc=$?
po=$(grep '^shutdown|' "$STUB_CALLS" | cut -d'|' -f2 | tr '\n' ' ')
[ "$rc" -eq 0 ] && [[ $po != *tst49* && $po != *kf1* && $po == *kf2*kf0* ]] && ! grep -q '^run|kf1|' "$STUB_CALLS"; ok "nodes that are off are skipped, not an error" $? "$out $po"
c=$(grep '^run|tst43,tst50,lu0,lu1,lu2,lu3|' "$STUB_CALLS" | wc -l)
[ "$c" -ge 1 ]; ok "the client unmount goes to the clients that answer (tst49 left out)" $? "$(cat "$STUB_CALLS")"

out=$(STUB_JOBS=1 yes_run "$repo/utils/lab-shutdown.sh" --yes); rc=$?
[ "$rc" -ne 0 ] && [[ $out == *"failed on lu0"* ]] && ! grep -q 'stopping slurmd' "$STUB_CALLS"; ok "running jobs stop the shutdown before anything is stopped" $? "$out"
out=$(STUB_JOBS=1 yes_run "$repo/utils/lab-shutdown.sh" --yes --allow-jobs); rc=$?
[ "$rc" -eq 0 ] && grep -q 'stopping slurmd' "$STUB_CALLS" && [[ $out == *"going on because of --allow-jobs"* ]]; ok "--allow-jobs goes on" $? "$out"

out=$(STUB_SLURM_ACTIVE=1 yes_run "$repo/utils/lab-shutdown.sh" --yes --stacks lustre); rc=$?
[ "$rc" -ne 0 ] && [[ $out == *"Slurm is running"* ]] && ! grep -q 'kind=' "$STUB_CALLS" && ! grep -q 'client mount(s) unmounted' "$STUB_CALLS"; ok "Lustre is not stopped under a running Slurm" $? "$out"
out=$(yes_run "$repo/utils/lab-shutdown.sh" --yes --stacks lustre); rc=$?
[ "$rc" -eq 0 ] && grep -q 'kind=mgs' "$STUB_CALLS" && ! grep -q '^shutdown|' "$STUB_CALLS"; ok "Lustre alone, Slurm stopped: unmounted, and no VM powered off" $? "$out"

# startup
out=$(yes_run "$repo/utils/lab-startup.sh" --yes --start-vms); rc=$?
[ "$rc" -eq 0 ]; ok "startup --yes --start-vms succeeds" $? "$out"
order "$STUB_CALLS" "run|ipa0|.*starting ipa.service" "run|ipa0|.*IPA-STATE" "run|ipa1|.*starting ipa.service" "run|ipa1|.*IPA-STATE" "playbook|manifests/lustre_cluster_script.scala"; ok "startup: FreeIPA, server then replica, before Lustre" $? "$(cat "$STUB_CALLS")"
order "$STUB_CALLS" "vmctl|tst43,tst44,tst45,tst46,tst47,tst48" "vmctl|tst50,tst49,kf0,kf1,kf2,pg0,pg1,pg2,ipa0,ipa1,bao0,bao1,bao2,lu0,lu1,lu2,lu3" \
  "playbook|manifests/lustre_cluster_script.scala" "playbook|manifests/lustre_client.scala" "findmnt.*mounted" \
  "run|kf0,kf1,kf2|.*starting kafka" "run|kf0|.*KAFKA-STATE" \
  "run|pg0,pg1,pg2|.*starting etcd" "run|pg0,pg1,pg2|.*etcdctl" "run|pg0,pg1,pg2|.*starting patroni" "run|pg0|.*PG-STATE" \
  "run|pg0,pg1,pg2|.*starting haproxy.*starting keepalived" \
  "run|bao0,bao1,bao2|.*starting openbao" "apply|manifests/bao_unseal.scala|bao0,bao1,bao2" "run|bao0,bao1,bao2|.*BAO-STATE" \
  "run|lu0,lu1,lu2,lu3|.*starting munge" \
  "run|lu0|.*starting mariadb.*starting slurmdbd.*starting slurmctld" "run|lu1,lu2,lu3|.*starting slurmd" "run|lu0|.*SLURM-STATE"; ok "startup: VMs, Lustre, Kafka, PostgreSQL, Slurm in the designed order" $? "$(cat "$STUB_CALLS")"
grep -q 'playbook|manifests/lustre_cluster_script.scala|clients=tst43 tst50 lu0 lu1 lu2 lu3|' "$STUB_CALLS"; ok "lustre_cluster_script.scala gets the clients that answer, without the Ubuntu one" $? "$(grep '^playbook' "$STUB_CALLS")"
grep -q 'playbook|manifests/lustre_client.scala|clients=unset|ubuntu=tst49' "$STUB_CALLS"; ok "lustre_client.scala gets the Ubuntu client" $? "$(grep '^playbook' "$STUB_CALLS")"

out=$(STUB_OFF="tst49 lu3" yes_run "$repo/utils/lab-startup.sh" --yes --stacks lustre); rc=$?
grep -q 'clients=tst43 tst50 lu0 lu1 lu2|' "$STUB_CALLS" && ! grep -q 'lustre_client.scala' "$STUB_CALLS"; ok "clients that are off are left out; no Ubuntu playbook when it is off" $? "$(grep '^playbook' "$STUB_CALLS")"
out=$(STUB_OFF="tst46" yes_run "$repo/utils/lab-startup.sh" --yes --stacks lustre); rc=$?
[ "$rc" -ne 0 ] && [[ $out == *"the Lustre server tst46 does not answer"* ]] && ! grep -q '^playbook' "$STUB_CALLS"; ok "a Lustre server that is off stops the start before any playbook" $? "$out"
out=$(STUB_NO_MOUNT=1 yes_run "$repo/utils/lab-startup.sh" --yes --stacks slurm); rc=$?
[ "$rc" -ne 0 ] && [[ $out == *"is not mounted on every Slurm node"* ]] && ! grep -q 'starting slurmctld' "$STUB_CALLS"; ok "Slurm is not started without the file system" $? "$out"

# OpenBao: a node that is off is left out of the unseal; a failed unseal stops the start; FreeIPA is waited for node by node
out=$(STUB_OFF="bao2" yes_run "$repo/utils/lab-startup.sh" --yes --stacks openbao); rc=$?
grep -q '^apply|manifests/bao_unseal.scala|bao0,bao1$' "$STUB_CALLS" && ! grep -q '^run|bao2|' "$STUB_CALLS"; ok "a stopped OpenBao node is left out of the unseal" $? "$(grep '^apply' "$STUB_CALLS")"
out=$(STUB_APPLY_FAILS=1 yes_run "$repo/utils/lab-startup.sh" --yes --stacks openbao); rc=$?
[ "$rc" -ne 0 ] && [[ $out == *"manifests/bao_unseal.scala failed"* ]] && ! grep -q 'BAO-STATE' "$STUB_CALLS"; ok "a failed unseal stops the start before the check" $? "$out"
out=$(yes_run "$repo/utils/lab-shutdown.sh" --yes --stacks ipa,openbao); rc=$?
order "$STUB_CALLS" "run|bao2|.*stopping openbao" "run|bao1|.*stopping openbao" "run|bao0|.*stopping openbao" "run|ipa1|.*stopping ipa.service" "run|ipa0|.*stopping ipa.service"; ok "shutdown: OpenBao last node first, then the IPA replica, then the server" $? "$(cat "$STUB_CALLS")"

# --- 4. the Slurm wait, run against stand-in sinfo and scontrol
src=$(sed -n "/^SLURM_WAIT='/,/^echo \"nodes that are not idle:\$bad\" >&2; exit 1'\$/p" "$repo/utils/lab-startup.sh")
[ -n "$src" ] || { echo "FAIL: the Slurm wait script was not found in utils/lab-startup.sh"; exit 1; }
eval "$src"
wait_script=${SLURM_WAIT//@NODES@/lu1 lu2 lu3}; wait_script=${wait_script//@FIRST@/1}; wait_script=${wait_script//@SECOND@/1}
cat > "$T/bin/sinfo" <<'STUB'
#!/usr/bin/env bash
# sinfo -h -N -n NODE -o %T: the state in $T/state-NODE, "idle" when there is none; a resumed node turns idle
node=$4
[ -f "$STUB_STATES/resumed-$node" ] && { echo idle; exit 0; }
cat "$STUB_STATES/state-$node" 2>/dev/null || echo idle
STUB
cat > "$T/bin/scontrol" <<'STUB'
#!/usr/bin/env bash
# scontrol update nodename=NODE state=resume
node=${2#nodename=}
echo "$node" >> "$STUB_STATES/resume-calls"; : > "$STUB_STATES/resumed-$node"
STUB
chmod +x "$T/bin/sinfo" "$T/bin/scontrol"
export STUB_STATES="$T/states"
swait() { rm -rf "$STUB_STATES"; mkdir -p "$STUB_STATES"; for kv in "$@"; do echo "${kv#*=}" > "$STUB_STATES/state-${kv%%=*}"; done; PATH="$T/bin:$PATH" sh -c "$wait_script" 2>&1; }
out=$(swait lu1=idle lu2=mixed lu3=allocated);  [[ $out == *"SLURM-STATE ok"* && ! -f "$STUB_STATES/resume-calls" ]]; ok "idle, mixed and allocated nodes are ready, nothing is resumed" $? "$out"
out=$(swait 'lu2=down*' lu3=down);              [[ $out == *"SLURM-STATE ok"* ]] && [ "$(sort "$STUB_STATES/resume-calls" | tr '\n' ' ')" = "lu2 lu3 " ]; ok "nodes that are down are resumed once and then ready" $? "$out"
out=$(swait lu1=drained lu2=idle lu3=idle);     rc=$?; [ "$rc" -ne 0 ] && [[ $out == *"nodes that are not idle: lu1:drained"* ]] && [ ! -f "$STUB_STATES/resume-calls" ]; ok "a drained node is not resumed and is named" $? "$out"

# --- 5. the Kafka wait, against stand-in Kafka tools
src=$(sed -n "/^KAFKA_WAIT='/,/^echo \"\$(hostname -s): partitions are still under-replicated\" >&2; exit 1'\$/p" "$repo/utils/lab-startup.sh")
[ -n "$src" ] || { echo "FAIL: the Kafka wait script was not found in utils/lab-startup.sh"; exit 1; }
eval "$src"
kscript=${KAFKA_WAIT//@TRIES@/1}
mkdir -p "$T/kafka/bin" "$T/etc"
for t in kafka-broker-api-versions kafka-topics; do
  cat > "$T/kafka/bin/$t.sh" <<'STUB'
#!/usr/bin/env bash
case "$(basename "$0")" in
  kafka-broker-api-versions.sh) [ -z "${STUB_NO_BROKER:-}" ]; exit $? ;;
  kafka-topics.sh) [ -z "${STUB_UNDER:-}" ] || echo "Topic: t Partition: 0 Leader: 1 Replicas: 1,2,3 Isr: 1,2" ;;
esac
STUB
  chmod +x "$T/kafka/bin/$t.sh"
done
printf 'listeners=SSL://0.0.0.0:9092\nadvertised.listeners=SSL://kf0.ljalbinson.com:9092\n' > "$T/etc/server.properties"
kscript=${kscript//\/opt\/kafka\/bin/$T/kafka/bin}; kscript=${kscript//\/etc\/kafka\/server.properties/$T/etc/server.properties}
out=$(sh -c "$kscript" 2>&1);                          [[ $out == *"KAFKA-STATE"*" ok" ]];                    ok "a broker that answers with nothing under-replicated is ready" $? "$out"
out=$(STUB_UNDER=1 sh -c "$kscript" 2>&1); rc=$?;      [ "$rc" -ne 0 ] && [[ $out == *"still under-replicated"* ]]; ok "under-replicated partitions fail the wait" $? "$out"
out=$(STUB_NO_BROKER=1 sh -c "$kscript" 2>&1); rc=$?;  [ "$rc" -ne 0 ] && [[ $out == *"the broker does not answer on kf0.ljalbinson.com:9092"* ]]; ok "a broker that does not answer fails the wait, naming its address" $? "$out"

# --- 6. the PostgreSQL scripts, against stand-in curl, systemctl, pgrep
. "$repo/utils/lab-site.sh"
src=$(sed -n "/^PG_REPLICAS='/,/^fi'\$/p" "$repo/utils/lab-shutdown.sh")
[ -n "$src" ] || { echo "FAIL: the PG_REPLICAS script was not found in utils/lab-shutdown.sh"; exit 1; }
eval "$src"
src=$(sed -n "/^PG_CHECK='/,/^echo \"\$(hostname -s): PostgreSQL is stopped\"'\$/p" "$repo/utils/lab-shutdown.sh")
[ -n "$src" ] || { echo "FAIL: the PG_CHECK script was not found in utils/lab-shutdown.sh"; exit 1; }
eval "$src"
src=$(sed -n "/^PG_WAIT='/,/^echo \"\$(hostname -s): the PostgreSQL cluster is not ready: \$last\" >&2; exit 1'\$/p" "$repo/utils/lab-startup.sh")
[ -n "$src" ] || { echo "FAIL: the PG_WAIT script was not found in utils/lab-startup.sh"; exit 1; }
eval "$src"
cat > "$T/bin/curl" <<'STUB'
#!/usr/bin/env bash
# the /replica probe answers STUB_REPLICA_CODE; the /cluster call prints $STUB_PG_JSON
case "$*" in
  *"/replica"*) printf '%s' "${STUB_REPLICA_CODE:-503}" ;;
  *"/cluster"*) cat "${STUB_PG_JSON:-/dev/null}" 2>/dev/null ;;
esac
STUB
cat > "$T/bin/systemctl" <<'STUB'
#!/usr/bin/env bash
case "$1" in is-active) [ -z "${STUB_PATRONI_DOWN:-}" ] ;; stop) echo "stop $2" >> "$STUB_SYSTEMCTL" ;; esac
STUB
cat > "$T/bin/pgrep" <<'STUB'
#!/usr/bin/env bash
[ -n "${STUB_POSTGRES_UP:-}" ]
STUB
chmod +x "$T/bin/curl" "$T/bin/systemctl" "$T/bin/pgrep"
export STUB_SYSTEMCTL="$T/systemctl-calls"
: > "$STUB_SYSTEMCTL"; out=$(STUB_REPLICA_CODE=200 PATH="$T/bin:$PATH" sh -c "$PG_REPLICAS" 2>&1)
[ "$(cat "$STUB_SYSTEMCTL")" = "stop patroni.service" ];                                ok "a replica (/replica answers 200) has Patroni stopped" $? "$out"
: > "$STUB_SYSTEMCTL"; out=$(STUB_REPLICA_CODE=503 PATH="$T/bin:$PATH" sh -c "$PG_REPLICAS" 2>&1)
[ ! -s "$STUB_SYSTEMCTL" ] && [[ $out == *"not a running replica"* ]];                    ok "the leader (/replica answers 503) is left for the next stage" $? "$out"
: > "$STUB_SYSTEMCTL"; out=$(STUB_REPLICA_CODE=200 STUB_PATRONI_DOWN=1 PATH="$T/bin:$PATH" sh -c "$PG_REPLICAS" 2>&1)
[ ! -s "$STUB_SYSTEMCTL" ];                                                              ok "a node whose Patroni is not running is left alone" $? "$out"
out=$(PATH="$T/bin:$PATH" sh -c "$PG_CHECK" 2>&1);                                       [[ $out == *"PostgreSQL is stopped"* ]]; ok "no postgres process: the check passes" $? "$out"
out=$(STUB_POSTGRES_UP=1 PATH="$T/bin:$PATH" sh -c "$PG_CHECK" 2>&1); rc=$?;             [ "$rc" -ne 0 ] && [[ $out == *"a postgres process is still running"* ]]; ok "a postgres process still running fails the check" $? "$out"

pg_wait_script=${PG_WAIT//@TRIES@/1}; pg_wait_script=${pg_wait_script//@NODES@/3}; pg_wait_script=${pg_wait_script//\/tmp\/pg-wait/$T/pg-wait}
pg_json() { # pg_json <leader state> <replica1 state:lag> <replica2 state:lag>: the /cluster answer
  python3 - "$@" > "$T/cluster.json" <<'PY'
import json, sys
a = sys.argv[1:]
m = []
if a[0] != "none":
    m.append({"name": "pg0", "role": "leader", "state": a[0]})
for i, r in enumerate(a[1:], 1):
    st, lag = r.split(":")
    m.append({"name": "pg%d" % i, "role": "replica", "state": st, "lag": int(lag)})
print(json.dumps({"members": m}))
PY
}
pgw() { PATH="$T/bin:$PATH" STUB_PG_JSON="$T/cluster.json" sh -c "$pg_wait_script" 2>&1; }
pg_json running streaming:0 streaming:0; out=$(pgw);                  [[ $out == *"PG-STATE ok leader pg0"* ]]; ok "one leader and two replicas in sync is ready" $? "$out"
pg_json running streaming:0 streaming:4096; out=$(pgw); rc=$?;        [ "$rc" -ne 0 ] && [[ $out == *"1 replica(s) in sync"* ]]; ok "a replica with lag is not ready" $? "$out"
pg_json none streaming:0 streaming:0; out=$(pgw); rc=$?;              [ "$rc" -ne 0 ] && [[ $out == *"0 leader(s)"* ]]; ok "no leader is not ready" $? "$out"
pg_json running streaming:0; out=$(pgw); rc=$?;                       [ "$rc" -ne 0 ] && [[ $out == *"2 member(s) of 3"* ]]; ok "fewer members than nodes is not ready" $? "$out"
pg_json running "starting:0" streaming:0; out=$(pgw); rc=$?;          [ "$rc" -ne 0 ]; ok "a replica that is still starting is not ready" $? "$out"
rm -f "$T/cluster.json"; out=$(pgw); rc=$?;                           [ "$rc" -ne 0 ] && [[ $out == *"Patroni does not answer"* ]]; ok "no answer from Patroni is not ready" $? "$out"

# --- 7. the FreeIPA and OpenBao waits, against stand-in ipactl and bao
src=$(sed -n "/^IPA_WAIT='/,/^echo .*not every IPA service is running.*exit 1'\$/p" "$repo/utils/lab-startup.sh")
[ -n "$src" ] || { echo "FAIL: the IPA_WAIT script was not found in utils/lab-startup.sh"; exit 1; }
eval "$src"
src=$(sed -n "/^BAO_WAIT='/,/^echo .*OpenBao is sealed or does not answer.*exit 1'\$/p" "$repo/utils/lab-startup.sh")
[ -n "$src" ] || { echo "FAIL: the BAO_WAIT script was not found in utils/lab-startup.sh"; exit 1; }
eval "$src"
ipa_wait=${IPA_WAIT//@TRIES@/1}; bao_wait=${BAO_WAIT//@TRIES@/1}
cat > "$T/bin/ipactl" <<'STUB'
#!/usr/bin/env bash
# ipactl status: STUB_IPA_STOPPED names a service that is stopped; STUB_IPA_FAIL makes it fail
[ -z "${STUB_IPA_FAIL:-}" ] || { echo "IPA is not configured" >&2; exit 4; }
echo "Directory Service: RUNNING"
echo "krb5kdc Service: RUNNING"
[ -z "${STUB_IPA_STOPPED:-}" ] || echo "$STUB_IPA_STOPPED Service: STOPPED"
exit 0
STUB
cat > "$T/bin/bao" <<'STUB'
#!/usr/bin/env bash
# bao status -format=json: sealed unless STUB_BAO_UNSEALED, no answer when STUB_BAO_DOWN
[ -z "${STUB_BAO_DOWN:-}" ] || exit 2
if [ -n "${STUB_BAO_UNSEALED:-}" ]; then printf '{\n  "initialized": true,\n  "sealed": false\n}\n'; else printf '{\n  "initialized": true,\n  "sealed": true\n}\n'; fi
STUB
chmod +x "$T/bin/ipactl" "$T/bin/bao"
out=$(PATH="$T/bin:$PATH" sh -c "$ipa_wait" 2>&1);                                  [[ $out == *"IPA-STATE"*" ok" ]]; ok "IPA with every service running is ready" $? "$out"
out=$(STUB_IPA_STOPPED=pki-tomcatd PATH="$T/bin:$PATH" sh -c "$ipa_wait" 2>&1); rc=$?; [ "$rc" -ne 0 ] && [[ $out == *"1 stopped"* ]]; ok "IPA with a stopped service is not ready" $? "$out"
out=$(STUB_IPA_FAIL=1 PATH="$T/bin:$PATH" sh -c "$ipa_wait" 2>&1); rc=$?;           [ "$rc" -ne 0 ] && [[ $out == *"not every IPA service is running"* ]]; ok "ipactl failing is not ready" $? "$out"
out=$(STUB_BAO_UNSEALED=1 PATH="$T/bin:$PATH" sh -c "$bao_wait" 2>&1);              [[ $out == *"BAO-STATE"*" ok" ]]; ok "an unsealed OpenBao node is ready" $? "$out"
out=$(PATH="$T/bin:$PATH" sh -c "$bao_wait" 2>&1); rc=$?;                           [ "$rc" -ne 0 ] && [[ $out == *"OpenBao is sealed or does not answer"* ]]; ok "a sealed OpenBao node is not ready" $? "$out"
out=$(STUB_BAO_DOWN=1 PATH="$T/bin:$PATH" sh -c "$bao_wait" 2>&1); rc=$?;           [ "$rc" -ne 0 ]; ok "an OpenBao node that does not answer is not ready" $? "$out"

if [ "$fails" -eq 0 ]; then echo "test-lab-power: all $passes checks passed"; else echo "test-lab-power: $fails failed, $passes passed"; exit 1; fi
