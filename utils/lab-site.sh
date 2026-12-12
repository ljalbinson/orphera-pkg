# SPDX-License-Identifier: Apache-2.0
#
# Sourced by utils/lab-shutdown.sh and utils/lab-startup.sh: the lab stacks they stop and start, and the helpers
# they share. Every name can be changed in the environment.
#
#   LAB_SLURM_CONTROLLER   the Slurm controller (slurmctld, slurmdbd and MariaDB)         default lu0
#   LAB_SLURM_COMPUTE      the compute nodes (slurmd)                                       default "lu1 lu2 lu3"
#   LAB_KAFKA_NODES        the Kafka nodes                                                  default "kf0 kf1 kf2"
#   LAB_POSTGRES_NODES     the PostgreSQL nodes (etcd, Patroni, haproxy and keepalived on each)  default "pg0 pg1 pg2"
#   LAB_IPA_NODES          the FreeIPA servers, the first one the server, the others replicas  default "ipa0 ipa1"
#   LAB_OPENBAO_NODES      the OpenBao nodes (raft)                                         default "bao0 bao1 bao2"
#   LAB_OPENBAO_UNSEAL     the manifest that unseals them (started nodes are sealed)       default manifests/bao_unseal.scala
#   LAB_LUSTRE_FS          the Lustre file system                                           default lfs0
#   LAB_LUSTRE_SERVERS     the nodes with targets                                           default "tst43 .. tst48"
#   LAB_LUSTRE_CLIENTS     every node that mounts it, Ubuntu ones included                  default "tst43 tst50 lu0 lu1 lu2 lu3 tst49"
#   LAB_LUSTRE_UBUNTU      the clients that lustre_client.scala looks after, not lustre_cluster_script.scala  default tst49
#   LAB_LUSTRE_MOUNT       where the clients mount it                                       default /mnt/lfs0
#
# Not meant to be run on its own.

LAB_SLURM_CONTROLLER=${LAB_SLURM_CONTROLLER:-lu0}
LAB_SLURM_COMPUTE=${LAB_SLURM_COMPUTE:-lu1 lu2 lu3}
LAB_KAFKA_NODES=${LAB_KAFKA_NODES:-kf0 kf1 kf2}
LAB_POSTGRES_NODES=${LAB_POSTGRES_NODES:-pg0 pg1 pg2}
LAB_IPA_NODES=${LAB_IPA_NODES:-ipa0 ipa1}
LAB_OPENBAO_NODES=${LAB_OPENBAO_NODES:-bao0 bao1 bao2}
LAB_OPENBAO_UNSEAL=${LAB_OPENBAO_UNSEAL:-manifests/bao_unseal.scala}
LAB_LUSTRE_FS=${LAB_LUSTRE_FS:-lfs0}
LAB_LUSTRE_SERVERS=${LAB_LUSTRE_SERVERS:-tst43 tst44 tst45 tst46 tst47 tst48}
LAB_LUSTRE_CLIENTS=${LAB_LUSTRE_CLIENTS:-tst43 tst50 lu0 lu1 lu2 lu3 tst49}
LAB_LUSTRE_UBUNTU=${LAB_LUSTRE_UBUNTU:-tst49}
LAB_LUSTRE_MOUNT=${LAB_LUSTRE_MOUNT:-/mnt/lfs0}

# lab_csv <name>...: comma-separated, as `orphera run --nodes` wants them.
lab_csv() { local IFS=,; echo "$*"; }
# lab_reverse <name>...: the names in reverse order, one per line.
lab_reverse() { local i; for ((i=$#; i>=1; i--)); do echo "${!i}"; done; }
# lab_in <name> <name>...: whether the first is among the others.
lab_in() { local x=$1 y; shift; for y in "$@"; do [ "$x" = "$y" ] && return 0; done; return 1; }

# The stacks the script works on: --stacks slurm,kafka,lustre,postgres,ipa,openbao (default all six).
LAB_STACKS="slurm kafka lustre postgres ipa openbao"
lab_parse_stacks() { # lab_parse_stacks <comma list>
  local s
  LAB_STACKS=$(echo "$1" | tr ',' ' ')
  [ -n "${LAB_STACKS// /}" ] || { echo "--stacks needs a list: slurm, kafka, lustre, postgres, ipa, openbao" >&2; return 1; }
  for s in $LAB_STACKS; do
    case "$s" in slurm|kafka|lustre|postgres|ipa|openbao) ;; *) echo "unknown stack: $s (slurm, kafka, lustre, postgres, ipa, openbao)" >&2; return 1 ;; esac
  done
}
has_stack() { lab_in "$1" $LAB_STACKS; }

# The script that unmounts the Lustre targets of one kind on a server, found by the label on the device:
# ost (lfs0-OSTxxxx), mdt1 (every MDT but MDT0000), mdt0 (lfs0-MDT0000), mgs (MGS). Client mounts (a source with an
# @ in it) are never touched. Prints what it did; a mount that will not unmount fails the script.
LAB_UMOUNT_TARGETS='kind=@KIND@
h=$(hostname -s); rc=0; n=0
list=$(findmnt -rn -t lustre -o TARGET,SOURCE | awk "\$2 ~ /^\\/dev\\// { print \$1, \$2 }")
while read -r mp dev; do
  [ -n "$mp" ] || continue
  label=$(blkid -o value -s LABEL "$dev" 2>/dev/null)
  case "$kind:$label" in
    ost:*-OST*) ;;
    mdt0:*-MDT0000) ;;
    mdt1:*-MDT*) case "$label" in *-MDT0000) continue ;; esac ;;
    mgs:MGS) ;;
    *) continue ;;
  esac
  echo "$h: unmounting $mp ($label)"
  if umount "$mp"; then n=$((n + 1)); else echo "$h: $mp would not unmount" >&2; rc=1; fi
done <<LIST
$list
LIST
[ "$rc" -eq 0 ] || exit 1
echo "$h: $n $kind target(s) unmounted"'

# The script that unmounts the Lustre client mounts (a source with an @ in it) on a node.
LAB_UMOUNT_CLIENTS='h=$(hostname -s); rc=0; n=0
list=$(findmnt -rn -t lustre -o TARGET,SOURCE | awk "\$2 ~ /@/ { print \$1 }")
while read -r mp; do
  [ -n "$mp" ] || continue
  echo "$h: unmounting $mp"
  if umount "$mp"; then n=$((n + 1)); else echo "$h: $mp would not unmount" >&2; rc=1; fi
done <<LIST
$list
LIST
[ "$rc" -eq 0 ] || exit 1
echo "$h: $n client mount(s) unmounted"'
