#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Builds the prod OpenStack cloud from nothing: the five VMs on their hypervisor, the secrets, and then the
# manifests in dependency order, each step checked before the next starts. Every name, address and port comes
# from config/prod-site.env (utils/prod-site.sh), the same file the manifests read.
#
# Usage:  utils/prod-build.sh [--yes] [--from STEP] [--only STEP] [--list]
#
#   (no option)    dry run: read the state (which VMs answer, which secrets exist) and print what each step
#                  would do; nothing is created, applied or changed
#   --yes          build. Stops at the first failure and says how to resume
#   --from STEP    start at STEP (for resuming after a failure)
#   --only STEP    run just that step
#   --list         print the steps and exit
#
# Steps, in order:
#   vms         create the VMs that have no agent answering (manifests/mk-new-and-empty.sh: provision, install
#               the agent, DNS, dist-upgrade, packages). A VM that exists but does not answer is never
#               replaced: the step stops and says what to do
#   secrets     every secret the manifests read that does not exist yet: random passwords, the Keystone CA,
#               certificate and keys (utils/prod-keystone-secrets.sh), the Designate secrets
#               (utils/prod-designate-secrets.sh), the Octavia certificate authorities (utils/prod-octavia-secrets.sh), the
#               SSH key pair the compute nodes use for resize (utils/prod-nova-ssh-secrets.sh), the
#               object store's certificate (utils/prod-rgw-secrets.sh) and the two cephx keys. A secret that exists
#               is left alone
#   ceph        the pools and users for Cinder and Glance on the Ceph cluster
#   galera      MariaDB Galera on the control nodes, then haproxy and keepalived (the VIP)
#   messaging   etcd, memcached, RabbitMQ
#   keystone, placement, glance, cinder, designate, neutron, nova
#               each: its database, then its service on the control nodes (neutron also makes the external
#               network); the API ports are checked on every node and on the VIP
#   compute     nova-compute and the Open vSwitch agent on the compute nodes, then the host discovery
#   horizon     the dashboard on the control nodes (Apache with TLS on each node, sessions in memcached),
#               and the VIP's port 443 through haproxy
#   skyline     its database, then the console on the control nodes (nginx with TLS on each node, the VIP's
#               port 9999 through haproxy)
#   rgw         object storage, S3 and Swift: haproxy's listener for the VIP's port PROD_PORT_RGW, then the Ceph
#               RADOS Gateway on the Ceph hosts of PROD_RGW_NODES (realm, zonegroup and zone PROD_RGW_REALM, HTTPS
#               with the prod CA, registered in the prod Keystone); each control node must reach each daemon, and
#               a bucket (S3, EC2 credentials) and a container (Swift) are made and removed through the VIP
#   trove       database as a service: its database, the `trove` vhost and user on RabbitMQ, then trove-api,
#               taskmanager and conductor on the control nodes (the VIP's port 8779 through haproxy), the
#               guest image (built on tst21, uploaded to the prod Glance) and the mysql datastore
#   octavia     load balancers: its database, the `octavia` vhost and user on RabbitMQ, then octavia-api,
#               worker, health manager and housekeeping on the control nodes (the VIP's port 9876 through
#               haproxy), each node's health-manager port on the amphora network, the amphora image and a
#               load balancer test on prod0
#   capi        the Cluster API management cluster for Magnum: the VM prod5 on its hypervisor (made here if it has no
#               agent, as in the vms step), then a single-node k3s on it with Cluster API, the OpenStack
#               provider, the addon provider and the janitor (manifests/prod_capi_management_cluster.scala).
#               Needs internet access from prod5 (get.k3s.io, GitHub, ghcr.io, quay.io, registry.k8s.io)
#   magnum      Kubernetes clusters as a service: prod5's kubeconfig into the secret store
#               (utils/prod-capi-kubeconfig.sh), the `magnum` database, the `magnum` vhost and user on RabbitMQ, then
#               magnum-api and magnum-conductor on the control nodes with the Cluster API Helm driver (the VIP's
#               port 9511 through haproxy), the node flavor and key pair, the Kubernetes node image (downloaded on
#               prod0 and uploaded to the prod Glance), the cluster template and a test cluster on prod0
#               (15 to 40 minutes). Needs the octavia and capi steps done
#   e2e         utils/prod-cloud-test.sh: a token, an image, an instance on the provider network and a volume
#
# It only applies: nothing is torn down, and every manifest is idempotent, so it is safe to run again on a
# half-built or fully built cloud (a built cloud shows changes of none). The dry run does not use
# `orphera apply --check` on each manifest, which changes nothing: an OrpheraApply description is read and
# compared, and a cluster playbook only says what it would do. A check that fails (a node that does not exist
# yet) is reported and the dry run goes on.
#
# Needs: the secret store (`orphera secrets init`), the hypervisor's agent answering, the Ceph cluster (the
# admin node of the site file), an image cache or registry reachable from the nodes, and for e2e the OpenStack
# client (utils/openstack-client-setup.sh). A log of a --yes run is kept in /tmp/prod-build.<time>.log.
# Exit code 0 when every step passed, 1 on a failure, 2 for a usage error.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1
# shellcheck source=utils/orphera-sources.sh
. utils/orphera-sources.sh
CONF_DIR=$(config_dir) || exit 1
# shellcheck source=utils/prod-site.sh
. utils/prod-site.sh || exit 2

ALL_STEPS=(vms secrets ceph galera messaging keystone placement glance cinder designate neutron nova compute horizon skyline rgw trove octavia capi magnum e2e)
YES="" FROM="" ONLY="" LIST=""
while [ $# -gt 0 ]; do
  case "$1" in
    --yes) YES=1 ;;
    --from) FROM="${2:-}"; shift ;;
    --only) ONLY="${2:-}"; shift ;;
    --list) LIST=1 ;;
    -h|--help) sed -n '2,/^set -uo/p' "$0" | sed '$d' | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "unknown option: $1 (try --help)" >&2; exit 2 ;;
  esac
  shift
done

valid_step() { local s; for s in "${ALL_STEPS[@]}"; do [ "$s" = "$1" ] && return 0; done; return 1; }
[ -n "$FROM" ] && ! valid_step "$FROM" && { echo "unknown step for --from: $FROM" >&2; exit 2; }
[ -n "$ONLY" ] && ! valid_step "$ONLY" && { echo "unknown step for --only: $ONLY" >&2; exit 2; }
[ -n "$FROM" ] && [ -n "$ONLY" ] && { echo "use --from or --only, not both" >&2; exit 2; }

STEPS=() started=""
for s in "${ALL_STEPS[@]}"; do
  if [ -n "$ONLY" ]; then [ "$s" = "$ONLY" ] && STEPS+=("$s"); continue; fi
  if [ -z "$FROM" ] || [ "$s" = "$FROM" ]; then started=1; fi
  [ -n "$started" ] && STEPS+=("$s")
done
if [ -n "$LIST" ]; then echo "plan: ${STEPS[*]}"; exit 0; fi

DRY=""; [ -n "$YES" ] || DRY=1
if [ -n "$YES" ]; then
  LOG="/tmp/prod-build.$(date +%Y%m%d-%H%M%S).log"
  exec > >(tee -a "$LOG") 2>&1
fi

PASS=0 FAIL=0 CURRENT_STEP="${STEPS[0]:-vms}"
ALL_NODES=("${PROD_CONTROL_ARR[@]}" "${PROD_COMPUTE_ARR[@]}")
NCONTROL=${#PROD_CONTROL_ARR[@]}

log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$1"; }
contains() { grep -qF -- "$1" <<<"$2"; }
die() {
  log "STOPPED: $1"
  log "fix the problem, then resume with:  $0 --yes --from $CURRENT_STEP"
  [ -n "${LOG:-}" ] && log "log: $LOG"
  exit 1
}

# check <description> <command...>: the command succeeding is a pass; a failure stops the run.
check() {
  local desc="$1"; shift
  if [ -n "$DRY" ]; then log "would check: $desc"; return 0; fi
  if "$@"; then log "PASS: $desc"; PASS=$((PASS + 1)); else log "FAIL: $desc"; FAIL=$((FAIL + 1)); die "$desc"; fi
}

# wait_for <command...>: the command succeeding within a minute (services take a moment to listen).
wait_for() { local i; for i in $(seq 1 12); do "$@" && return 0; sleep 5; done; return 1; }

# apply <manifest in manifests/>: orphera apply; a failure of the run or its markers stops the build.
apply() {
  local f="manifests/$1" out rc
  if [ -n "$DRY" ]; then
    # --check changes nothing: each task that would change a node says what it would do. On a cloud that is
    # not built yet the nodes may not exist, so a failed check is reported and the dry run goes on.
    log "would apply $f (orphera apply --check):"
    orphera apply "$f" --check 2>&1 || log "the check of $f failed (nodes missing, or something it needs is not there yet)"
    return 0
  fi
  log "applying $f"
  out=$(mktemp)
  orphera apply "$f" 2>&1 | tee "$out"
  rc=${PIPESTATUS[0]}
  if [ "$rc" -ne 0 ] || grep -qE "aborting remaining stages|Cluster playbook .* failed|Apply '.*' failed" "$out"; then
    rm -f "$out"
    die "$1 did not complete"
  fi
  rm -f "$out"
}

# apply_haproxy: the haproxy manifest, then the Nova API of every control node is checked. The manifest restarts
# haproxy on all three nodes at once, which cuts every database connection for a few seconds, and an Apache
# worker of the Nova API that starts in that moment answers HTTP 500 for good (utils/prod-nova-heal.sh).
apply_haproxy() {
  apply prod_mariadb_haproxy_keepalived.scala
  if [ -n "$DRY" ]; then log "would run utils/prod-nova-heal.sh (restarts a Nova API worker that the haproxy restart broke)"; return 0; fi
  utils/prod-nova-heal.sh || die "utils/prod-nova-heal.sh failed (see above)"
}

vip_listens() { timeout 5 bash -c "exec 3<>/dev/tcp/$PROD_VIP/$1" 2>/dev/null; }
node_listens() {
  local out
  out=$(orphera run sh -c "timeout 5 bash -c 'exec 3<>/dev/tcp/${PROD_IP[$1]}/$2'" --nodes "$1" --timeout 30 2>&1)
  contains "success=true" "$out"
}
# The agent answers when `hostname` comes back as the node (short or full name), not an error that names it.
agent_answers() { orphera run hostname --nodes "$1" --quiet 2>&1 | grep -E "^(\[$1\] )?$1(\.[A-Za-z0-9.-]+)?\$" >/dev/null; }

# The Kubernetes API of the management cluster accepts connections from every control node.
capi_api_up() {
  local n
  for n in "${PROD_CONTROL_ARR[@]}"; do
    node_reaches "$n" "${PROD_IP[$PROD_CAPI]}" 6443 || return 1
  done
}
node_reaches() {
  local out
  out=$(orphera run sh -c "timeout 5 bash -c 'exec 3<>/dev/tcp/$2/$3'" --nodes "$1" --timeout 30 2>&1)
  contains "success=true" "$out"
}

# ports_up <port>...: each port accepts connections on every control node (its own address).
ports_up() {
  local n p
  for p in "$@"; do
    for n in "${PROD_CONTROL_ARR[@]}"; do
      check "$n listens on port $p" wait_for node_listens "$n" "$p"
    done
  done
}
# vip_up <port>...: haproxy answers on the VIP for each port.
vip_up() { local p; for p in "$@"; do check "the VIP $PROD_VIP answers on port $p" wait_for vip_listens "$p"; done; }

# ---- preflight (reads only) ------------------------------------------------

preflight() {
  log "preflight: the site file agrees with inventory.yaml and config/"
  utils/prod-site-check.sh || die "the prod site file disagrees with the inventory or the VM configs (see above)"
  command -v orphera >/dev/null || die "orphera is not in PATH"
  orphera secrets list >/dev/null 2>&1 || die "the secret store does not answer (orphera secrets init?)"
  local n
  for n in "${ALL_NODES[@]}"; do
    [ -f "$CONF_DIR/$n.yaml" ] || die "missing $CONF_DIR/$n.yaml"
  done
  if ! printf '%s\n' "${STEPS[@]}" | grep -x vms >/dev/null; then
    log "preflight: every node must answer through its agent"
    local bad=""
    for n in "${ALL_NODES[@]}"; do
      if agent_answers "$n"; then log "  $n ok"; else log "  $n NOT answering"; bad="$bad $n"; fi
    done
    [ -z "$bad" ] || die "no agent answer from:$bad (run the vms step: $0 --yes --only vms)"
  fi
}

# ---- steps -----------------------------------------------------------------

# ensure_vms <node>...: makes the VMs among them that have no agent answering.
ensure_vms() {
  local n hv out to_build=()
  for n in "$@"; do
    if agent_answers "$n"; then log "$n: up, its agent answers"; continue; fi
    hv=$(config_value "$CONF_DIR/$n.yaml" hypervisor)
    [ -n "$hv" ] || die "$n: no hypervisor in $CONF_DIR/$n.yaml"
    agent_answers "$hv" || die "the hypervisor $hv does not answer through its agent"
    # `orphera run` prints the command it runs, so the answers are written in two pieces in the command (DEF""INED):
    # the word only appears in the output of the command, never in the echo of its text.
    out=$(orphera run sh -c "if virsh dominfo $n >/dev/null 2>&1; then echo ORPHERA-DEF\"\"INED; else echo ORPHERA-ABS\"\"ENT; fi" --nodes "$hv" 2>&1)
    if contains "ORPHERA-DEFINED" "$out"; then
      die "$n exists on $hv but its agent does not answer. The build never replaces a VM: start it (utils/vmctl.sh start --nodes $n) and install the agent (orphera bootstrap --nodes $n), or remove it ('virsh destroy $n; virsh undefine --nvram $n' on $hv, and its disk) and run this step again"
    elif contains "ORPHERA-ABSENT" "$out"; then
      to_build+=("$n")
    else
      die "cannot tell whether $n exists on $hv: $out"
    fi
  done
  if [ ${#to_build[@]} -eq 0 ]; then log "all VMs exist and answer"; return 0; fi
  if [ -n "$DRY" ]; then log "would create the VMs: ${to_build[*]} (manifests/mk-new-and-empty.sh)"; return 0; fi
  log "creating the VMs: ${to_build[*]}"
  manifests/mk-new-and-empty.sh "${to_build[@]}" || die "creating the VMs failed (see above)"
  for n in "${to_build[@]}"; do check "$n answers through its agent" wait_for agent_answers "$n"; done
}

step_vms() { ensure_vms "${ALL_NODES[@]}" ${PROD_CAPI:+"$PROD_CAPI"}; }

# A cephx key: the 12-byte header (type 1, the time, 0, key length 16) and 16 random bytes, in base64.
cephx_key() {
  local t; t=$(date +%s)
  {
    printf '\001\000'
    # shellcheck disable=SC2059
    printf "$(printf '\\%03o\\%03o\\%03o\\%03o' $((t & 255)) $((t >> 8 & 255)) $((t >> 16 & 255)) $((t >> 24 & 255)))"
    printf '\000\000\000\000\020\000'
    head -c 16 /dev/urandom
  } | base64 -w0
  echo
}

step_secrets() {
  local existing n svc missing=()
  existing=$(orphera secrets list 2>&1) || die "orphera secrets list failed: $existing"
  have() { grep -qx "$1" <<<"$existing"; }
  local random=(prod/galera/sst prod/galera/clustercheck prod/galera/vrrp prod/rabbit/cookie prod/rabbit/openstack
    prod/keystone/db prod/keystone/admin prod/horizon/secret-key prod/skyline/db prod/skyline/service prod/skyline/secret-key
    prod/trove/db prod/trove/service prod/trove/rabbit
    prod/octavia/db prod/octavia/service prod/octavia/rabbit prod/octavia/heartbeat-key
    prod/magnum/db prod/magnum/service prod/magnum/rabbit prod/magnum/domain-admin
    prod/rgw/service)
  for svc in placement glance cinder designate neutron nova; do random+=("prod/$svc/db" "prod/$svc/service"); done
  for n in "${random[@]}"; do have "$n" || missing+=("$n"); done
  local kfound=0 k
  for k in ca-crt ca-key server-crt server-key fernet-key credential-key; do have "prod/keystone/$k" && kfound=$((kfound + 1)); done
  local dfound=0
  for k in db service rndc-key; do have "prod/designate/$k" && dfound=$((dfound + 1)); done
  local ofound=0 rfound=0 nfound=0
  for k in ssh-key ssh-pub; do have "prod/nova/$k" && nfound=$((nfound + 1)); done
  for k in server-crt server-key; do have "prod/rgw/$k" && rfound=$((rfound + 1)); done
  for k in ca-passphrase server-ca-crt server-ca-key client-ca-crt client-ca-key client-pem; do have "prod/octavia/$k" && ofound=$((ofound + 1)); done
  if [ -n "$DRY" ]; then
    log "random secrets to make: ${missing[*]:-none}"
    log "Keystone CA, certificate and keys: $kfound of 6 exist$([ "$kfound" -eq 0 ] && echo " (would run utils/prod-keystone-secrets.sh)")"
    log "Designate secrets: $dfound of 3 exist$([ "$dfound" -lt 3 ] && echo " (would run utils/prod-designate-secrets.sh)")"
    log "Octavia certificates: $ofound of 6 exist$([ "$ofound" -eq 0 ] && echo " (would run utils/prod-octavia-secrets.sh)")"
    log "nova SSH key pair: $nfound of 2 exist$([ "$nfound" -eq 0 ] && echo " (would run utils/prod-nova-ssh-secrets.sh)")"
    log "object store certificate: $rfound of 2 exist$([ "$rfound" -eq 0 ] && echo " (would run utils/prod-rgw-secrets.sh)")"
    for k in cinder/ceph-key glance/ceph-key cinder/backup-ceph-key; do have "prod/$k" && log "prod/$k exists" || log "would make prod/$k"; done
    return 0
  fi
  for n in "${random[@]}"; do orphera secrets generate "$n" >/dev/null || die "could not make $n"; done
  if [ "$kfound" -eq 0 ]; then
    utils/prod-keystone-secrets.sh || die "utils/prod-keystone-secrets.sh failed"
  elif [ "$kfound" -ne 6 ]; then
    die "only $kfound of the 6 prod/keystone key secrets exist: remove them all (orphera secrets rm prod/keystone/<name>) to make them again"
  fi
  if [ "$ofound" -eq 0 ]; then
    utils/prod-octavia-secrets.sh || die "utils/prod-octavia-secrets.sh failed"
  elif [ "$ofound" -ne 6 ]; then
    die "only $ofound of the 6 prod/octavia certificate secrets exist: remove them all (orphera secrets rm prod/octavia/<name>) to make them again"
  fi
  utils/prod-designate-secrets.sh || die "utils/prod-designate-secrets.sh failed"
  if [ "$nfound" -eq 0 ]; then
    utils/prod-nova-ssh-secrets.sh || die "utils/prod-nova-ssh-secrets.sh failed"
  elif [ "$nfound" -ne 2 ]; then
    die "only $nfound of the 2 prod/nova SSH key secrets exist: remove it (orphera secrets rm prod/nova/<name>) to make the pair again"
  fi
  # After the Keystone secrets: the object store's certificate is signed by the prod CA.
  if [ "$rfound" -eq 0 ]; then
    utils/prod-rgw-secrets.sh || die "utils/prod-rgw-secrets.sh failed"
  elif [ "$rfound" -ne 2 ]; then
    die "only $rfound of the 2 prod/rgw certificate secrets exist: remove them both (orphera secrets rm prod/rgw/<name>) to make them again"
  fi
  for k in cinder/ceph-key glance/ceph-key cinder/backup-ceph-key; do
    have "prod/$k" || cephx_key | orphera secrets set "prod/$k" >/dev/null || die "could not make prod/$k"
  done
  log "secrets: all present"
}

pools_exist() {
  local out
  out=$(orphera run sh -c "sudo cephadm shell -- ceph osd pool ls" --nodes "$PROD_CEPH_ADMIN_NODE" --timeout 120 2>&1)
  contains "$PROD_CEPH_VOLUMES_POOL" "$out" && contains "$PROD_CEPH_IMAGES_POOL" "$out" && contains "$PROD_CEPH_BACKUPS_POOL" "$out"
}
step_ceph() {
  apply prod_cinder_ceph.scala
  apply prod_glance_ceph.scala
  check "the Ceph pools $PROD_CEPH_VOLUMES_POOL, $PROD_CEPH_IMAGES_POOL and $PROD_CEPH_BACKUPS_POOL exist" pools_exist
}

galera_full() {
  local out
  out=$(orphera run sh -c 'mariadb -N -e "SHOW STATUS LIKE '"'"'wsrep_cluster_size'"'"'" 2>&1' --nodes "$PROD_INIT_NODE" --timeout 30 2>&1)
  grep -Eq "wsrep_cluster_size[[:space:]]+$NCONTROL\$" <<<"$out"
}
step_galera() {
  apply prod_mariadb_galera_cluster.scala
  check "Galera has $NCONTROL nodes in the cluster" wait_for galera_full
  apply_haproxy
  vip_up "$PROD_PORT_MYSQL" "$PROD_PORT_MYSQL_READ"
}

step_messaging() {
  apply prod_etcd_cluster.scala
  apply prod_memcached_cluster.scala
  apply prod_rabbitmq_cluster.scala
  ports_up "$PROD_PORT_ETCD_CLIENT" "$PROD_PORT_MEMCACHED" "$PROD_PORT_RABBIT"
  vip_up "$PROD_PORT_ETCD_CLIENT"
}

step_service() {  # step_service <name> <api ports...>: <name>'s database, its cluster, and the ports
  local name=$1; shift
  apply "prod_${name}_database.scala"
  apply "prod_${name}_cluster.scala"
  ports_up "$@"
  vip_up "$@"
}
step_keystone() { step_service keystone "$PROD_PORT_KEYSTONE"; }
step_placement() { step_service placement "$PROD_PORT_PLACEMENT"; }
step_glance() { step_service glance "$PROD_PORT_GLANCE"; }
step_cinder() { step_service cinder "$PROD_PORT_CINDER"; }

zone_answers() {
  local n out
  for n in "${PROD_CONTROL_ARR[@]}"; do
    out=$(dig +short +time=3 +tries=1 "@${PROD_IP[$n]}" "${PROD_VIP_NAME}." A 2>&1)
    contains "$PROD_VIP" "$out" || return 1
  done
}
step_designate() {
  step_service designate "$PROD_PORT_DESIGNATE"
  ports_up "$PROD_PORT_DNS" "$PROD_PORT_MDNS"
  check "every BIND9 answers for ${PROD_VIP_NAME} with $PROD_VIP" wait_for zone_answers
}

step_neutron() {
  step_service neutron "$PROD_PORT_NEUTRON"
  apply prod_neutron_networks.scala
}

step_nova() {
  step_service nova "$PROD_PORT_NOVA"
  ports_up "$PROD_PORT_NOVNC"
  vip_up "$PROD_PORT_NOVNC"
}

compute_reports() {
  local out
  out=$(orphera run sh -c "sudo /usr/local/sbin/orphera-compute-api report" --nodes "$1" --timeout 120 2>&1)
  contains "success=true" "$out"
}
step_compute() {
  apply prod_nova_compute.scala
  apply prod_nova_compute_discover.scala
  local n
  for n in "${PROD_COMPUTE_ARR[@]}"; do check "$n: nova-compute is up and its OVS agent alive" wait_for compute_reports "$n"; done
}

step_horizon() {
  apply prod_horizon_cluster.scala
  apply_haproxy
  ports_up "$PROD_PORT_HORIZON"
  vip_up "$PROD_PORT_HORIZON"
}

step_skyline() {
  apply prod_skyline_database.scala
  apply prod_skyline_cluster.scala
  apply_haproxy
  ports_up "$PROD_PORT_SKYLINE"
  vip_up "$PROD_PORT_SKYLINE"
}

# rgw_cycle <swift-cycle|s3-cycle>: the round trip of prod_rgw_cluster.scala's helper, on the Ceph admin node,
# through the VIP.
rgw_cycle() {
  local out
  out=$(orphera run sh -c "sudo /usr/local/sbin/orphera-prod-rgw-api $1" --nodes "$PROD_CEPH_ADMIN_NODE" --timeout 180 2>&1)
  contains "success=true" "$out" && contains "${1%-cycle} cycle ok" "$out"
}
step_rgw() {
  # The listener first: the manifest ends with round trips through the VIP.
  apply_haproxy
  apply prod_rgw_cluster.scala
  local w n
  for w in $PROD_RGW_NODES; do
    for n in "${PROD_CONTROL_ARR[@]}"; do
      check "$n reaches the RGW on ${w%%=*} (${w#*=}:$PROD_RGW_BACKEND_PORT)" wait_for node_reaches "$n" "${w#*=}" "$PROD_RGW_BACKEND_PORT"
    done
  done
  vip_up "$PROD_PORT_RGW"
  check "a bucket and an object through the S3 API on the VIP's port $PROD_PORT_RGW" rgw_cycle s3-cycle
  check "a container and an object through the Swift API on the VIP's port $PROD_PORT_RGW" rgw_cycle swift-cycle
}

step_trove() {
  apply prod_trove_database.scala
  apply prod_trove_rabbitmq.scala
  apply prod_trove_cluster.scala
  apply_haproxy
  ports_up "$PROD_PORT_TROVE"
  vip_up "$PROD_PORT_TROVE"
  apply prod_trove_guest_image.scala
  apply prod_trove_datastore.scala
}

step_octavia() {
  apply prod_octavia_database.scala
  apply prod_octavia_rabbitmq.scala
  apply prod_octavia_cluster.scala
  apply_haproxy
  ports_up "$PROD_PORT_OCTAVIA"
  vip_up "$PROD_PORT_OCTAVIA"
}

step_capi() {
  [ -n "$PROD_CAPI" ] || die "the site file has no PROD_CAPI_NODE"
  [ -f "$CONF_DIR/$PROD_CAPI.yaml" ] || die "missing $CONF_DIR/$PROD_CAPI.yaml"
  ensure_vms "$PROD_CAPI"
  apply prod_capi_management_cluster.scala
  check "the Kubernetes API of $PROD_CAPI (port 6443) answers from the control nodes" wait_for capi_api_up
}

step_magnum() {
  if [ -n "$DRY" ]; then
    log "would store prod5's kubeconfig in the secret store (utils/prod-capi-kubeconfig.sh)"
  else
    utils/prod-capi-kubeconfig.sh || die "utils/prod-capi-kubeconfig.sh failed (is the capi step done?)"
  fi
  apply prod_magnum_database.scala
  apply prod_magnum_rabbitmq.scala
  apply prod_magnum_cluster.scala
  apply_haproxy
  ports_up "$PROD_PORT_MAGNUM"
  vip_up "$PROD_PORT_MAGNUM"
}

step_e2e() {
  if [ -n "$DRY" ]; then log "would run utils/prod-cloud-test.sh"; return 0; fi
  utils/prod-cloud-test.sh || die "utils/prod-cloud-test.sh failed (see above)"
  PASS=$((PASS + 1))
}

# ---- run -------------------------------------------------------------------

T0=$(date +%s)
[ -n "$DRY" ] && log "dry run: nothing is changed (--yes builds)"
log "prod build: ${STEPS[*]}"
preflight
for s in "${STEPS[@]}"; do
  CURRENT_STEP=$s
  log "=== step: $s ==="
  "step_$s"
done
if [ -n "$DRY" ]; then
  log "dry run finished: nothing was changed. Build with: $0 --yes${FROM:+ --from $FROM}${ONLY:+ --only $ONLY}"
else
  log "prod build finished in $(($(date +%s) - T0)) s: ${STEPS[*]} ($PASS checks passed)"
fi
