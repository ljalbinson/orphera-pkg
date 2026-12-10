#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# A small demo of the Slurm cluster (slurm_cluster.scala) with its shared Lustre file system.
#
#   1. the cluster: sinfo, and the Lustre file system the nodes share
#   2. a job array of 12 tasks, each estimating pi by Monte Carlo on whichever compute node Slurm picks, writing
#      its result to /mnt/lfs0 (twelve tasks fit the three compute nodes with four CPUs each, so they run at once)
#   3. the results gathered from the shared file system on the controller: the combined estimate, and how many
#      tasks each node ran
#   4. a 256 MB file written by a job on lu1 striped over every OST, read back by a job on lu3 with the same
#      checksum, and where its stripes are (lfs getstripe)
#   5. the accounting database: sacct for the array
#
# Needs the cluster and lfs0 (manifests/test_slurm.sh passes). Takes about a minute. Leaves nothing behind
# unless run with --keep (the files stay in /mnt/lfs0/slurm-demo).
#
# Run from scala0, in orphera-pkg:   manifests/demo_slurm.sh [--keep]

set -uo pipefail
cd "$(dirname "$0")/.." || exit 1

CTRL="lu0"
DIR="/mnt/lfs0/slurm-demo"
KEEP=0
[ "${1:-}" = "--keep" ] && KEEP=1

# on <command>: runs on the controller; the "[lu0] " prefix of each line is removed.
on() { orphera run sh -c "$1" --nodes "$CTRL" --quiet 2>&1 | sed 's/^\[[a-z0-9]*\] //' | grep -v '^exit=[0-9]* success='; }

say() { printf '\n== %s\n' "$1"; }

say "the cluster"
on "sinfo; echo; lfs df -h /mnt/lfs0 | tail -3"

say "twelve tasks, each estimating pi (results go to $DIR)"
on "rm -rf $DIR; mkdir -p $DIR; chmod 777 $DIR
cat > $DIR/pi.sh <<'JOB'
#!/bin/sh
#SBATCH -J pi
#SBATCH -N1 -n1 -c1
#SBATCH -o /mnt/lfs0/slurm-demo/pi-%a.out
python3 - <<'PY'
import os, random, socket
random.seed(int(os.environ['SLURM_ARRAY_TASK_ID']))
n = 4_000_000
inside = sum(1 for _ in range(n) if random.random()**2 + random.random()**2 <= 1)
print(f'pi={4*inside/n:.5f} node={socket.gethostname().split(\".\")[0]}')
PY
JOB
sbatch --parsable --wait --array=1-12 $DIR/pi.sh | tee $DIR/jobid"

say "gathered from the shared file system"
on "cd $DIR && cat pi-*.out | sort -t= -k3 | head -12
echo
cat pi-*.out | awk -F'[= ]' '{ s += \$2; n++; c[\$4]++ } END { printf \"combined estimate of pi from %d tasks: %.5f\\n\", n, s/n; for (h in c) printf \"  %s ran %d tasks\\n\", h, c[h] }'"

say "a 256 MB file written on lu1, striped over every OST, read on lu3"
on "mkdir -p $DIR/big && lfs setstripe -c -1 $DIR/big
srun -N1 -w lu1 sh -c 'dd if=/dev/urandom of=$DIR/big/data bs=1M count=256 status=none && md5sum $DIR/big/data' | sed 's/^/written on lu1:  /'
srun -N1 -w lu3 md5sum $DIR/big/data | sed 's/^/read on lu3:      /'
echo
lfs getstripe -c $DIR/big/data | grep -E '^[0-9]+\$' | head -1 | sed 's/^/stripe count: /'
lfs getstripe $DIR/big/data | grep -E 'obdidx|^[[:space:]]*[0-9]+[[:space:]]' | head -9"

say "accounting"
on "sacct -j \$(cat $DIR/jobid | cut -d';' -f1) -X -o JobID%12,JobName,NodeList,Elapsed,State | head -16"

if [ "$KEEP" = 0 ]; then
  on "rm -rf $DIR" >/dev/null
  say "cleaned up (use --keep to leave the files in $DIR)"
fi
