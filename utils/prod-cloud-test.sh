#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test of the prod OpenStack cloud, as a user of it: from scala0, through the DNS name
# prod.ljalbinson.com and the VIP, it uploads an image, boots an instance on the `provider` network,
# attaches a Ceph-backed volume and cleans up.
#
# Usage:  utils/prod-cloud-test.sh [--image FILE] [--network NAME] [--keep]
#
#   --image FILE     a qcow2 cirros image (default ~/images/cirros-0.6.3-x86_64-disk.img, downloaded from
#                    download.cirros-cloud.net when it is not there)
#   --network NAME   the network to boot on (default: the provider network of config/prod-site.env)
#   --keep           leave what the test made (all named orphera-e2e) for a look; the next run removes it
#
# What it checks, in order:
#   1. Keystone: a token for admin, and a service catalog that names compute, network, image, volumev3, placement
#   2. Nova and Neutron: at least one nova-compute up, and every Neutron agent alive (11 with both compute nodes)
#   3. Glance: the image uploads and goes `active` (it lands in the prod-images Ceph pool)
#   4. Nova and Neutron together: the instance boots to ACTIVE with a config drive, its port goes ACTIVE (this
#      needs Neutron's notification to Nova), and its console reaches the login prompt; whether DHCP gave it a
#      lease is read from the console
#   5. Cinder and Ceph: a 1 GB volume (prod-volumes pool) is created, attached to the running instance and shows
#      `in-use` with the attachment on the instance
#   6. Cleanup: volume detached and deleted, instance, security group, flavor and image deleted
# A ping of the instance from scala0 is tried and reported, but is not a pass or fail: scala0 need not be
# on the provider network.
#
# Needs the OpenStack client (utils/openstack-client-setup.sh makes ~/.venvs/openstack) and `orphera secrets`
# (prod/keystone/admin and prod/keystone/ca-crt). Exit 0 only when everything passed.
set -uo pipefail
# shellcheck source=utils/prod-site.sh
. "$(dirname "$0")/prod-site.sh" || exit 2

IMAGE="${HOME}/images/cirros-0.6.3-x86_64-disk.img" NETWORK="$PROD_PROVIDER_NETWORK" KEEP=""
IMAGE_URL=https://download.cirros-cloud.net/0.6.3/cirros-0.6.3-x86_64-disk.img
while [ $# -gt 0 ]; do
  case "$1" in
    --image) IMAGE="${2:?--image needs a file}"; shift 2 ;;
    --network) NETWORK="${2:?--network needs a name}"; shift 2 ;;
    --keep) KEEP=1; shift ;;
    -h|--help) sed -n '2,29p' "$0"; exit 0 ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
done

NAME=orphera-e2e
log() { printf '[%s] prod-cloud-test: %s\n' "$(date +%H:%M:%S)" "$1"; }
FAILED=""
fail() { log "FAIL: $1"; FAILED=1; cleanup; exit 1; }

OS=$(command -v openstack || true)
[ -n "$OS" ] || OS="$HOME/.venvs/openstack/bin/openstack"
[ -x "$OS" ] || { echo "no openstack client: run utils/openstack-client-setup.sh first" >&2; exit 2; }

tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
PW=$(orphera secrets get prod/keystone/admin 2>/dev/null) && [ -n "$PW" ] || { echo "cannot read the secret prod/keystone/admin" >&2; exit 2; }
CA=$(orphera secrets get prod/keystone/ca-crt 2>/dev/null) && [ -n "$CA" ] || { echo "cannot read the secret prod/keystone/ca-crt" >&2; exit 2; }
printf '%b\n' "$CA" > "$tmp/ca.crt"
export OS_AUTH_URL="https://$PROD_VIP_NAME:$PROD_PORT_KEYSTONE/v3" OS_IDENTITY_API_VERSION=3 OS_VOLUME_API_VERSION=3
export OS_INTERFACE=public OS_REGION_NAME=RegionOne OS_AUTH_TYPE=password OS_USERNAME=admin OS_PASSWORD="$PW"
export OS_PROJECT_NAME=admin OS_USER_DOMAIN_NAME=Default OS_PROJECT_DOMAIN_NAME=Default OS_CACERT="$tmp/ca.crt"

# wait_for <seconds> <what> <command...>: poll every 3 s until the command succeeds.
wait_for() {
  local limit=$1 what=$2 t=0; shift 2
  until "$@" >/dev/null 2>&1; do
    t=$((t + 3))
    if [ "$t" -gt "$limit" ]; then
      [ -z "${ON_TIMEOUT:-}" ] || "$ON_TIMEOUT"
      fail "timed out after ${limit}s waiting for $what"
    fi
    sleep 3
  done
}
status_is() { [ "$("$OS" "$1" show "$NAME" -f value -c status 2>/dev/null)" = "$2" ]; }
# The volume is handled by its ID: a second volume with the same name (left by an aborted run) makes
# "volume show <name>" fail, and the test would wait for a status it can never read.
VOL=""
volume_is() { [ -n "$VOL" ] && [ "$("$OS" volume show "$VOL" -f value -c status 2>/dev/null)" = "$1" ]; }
volume_diag() {
  log "   volume ${VOL:-(none)}: status $("$OS" volume show "$VOL" -f value -c status 2>&1 | tail -n 1)"
  log "   volumes named $NAME: $("$OS" volume list --all-projects -f value -c ID -c Name -c Status 2>/dev/null | awk -v n="$NAME" '$2==n' | tr '\n' ';')"
}

# Everything the test makes is called orphera-e2e; this also removes what an earlier run left behind.
CLEANING=""
cleanup() {
  if [ -n "$KEEP" ] && [ -z "$CLEANING" ]; then log "--keep: left everything named $NAME in place"; return 0; fi
  [ -n "$CLEANING" ] || log "cleaning up"
  "$OS" server remove volume "$NAME" "${VOL:-$NAME}" >/dev/null 2>&1
  local i
  for i in $(seq 1 20); do
    volume_is in-use || break
    sleep 3
  done
  "$OS" server delete --wait "$NAME" >/dev/null 2>&1
  local v
  for v in $("$OS" volume list --all-projects -f value -c ID -c Name 2>/dev/null | awk -v n="$NAME" '$2==n {print $1}'); do
    "$OS" volume delete "$v" >/dev/null 2>&1
  done
  "$OS" security group delete "$NAME" >/dev/null 2>&1
  "$OS" flavor delete "$NAME" >/dev/null 2>&1
  "$OS" image delete "$NAME" >/dev/null 2>&1
  return 0
}
CLEANING=1; cleanup; CLEANING=""

# 1. Keystone
log "1. Keystone"
"$OS" token issue -f value -c id >/dev/null 2>&1 || fail "no token from $OS_AUTH_URL as admin"
CATALOG=$("$OS" catalog list -f value -c Type 2>/dev/null)
for t in compute network image volumev3 placement; do
  printf '%s\n' "$CATALOG" | grep -qx "$t" || fail "the service catalog has no $t"
done
log "   token ok; catalog has compute, network, image, volumev3, placement"

# 2. Nova and Neutron
log "2. services and agents"
NC=$("$OS" compute service list --service nova-compute -f value -c State 2>/dev/null | grep -c '^up$')
[ "$NC" -ge 1 ] || fail "no nova-compute service is up"
AGENTS=$("$OS" network agent list -f value -c Alive 2>/dev/null)
ALIVE=$(printf '%s\n' "$AGENTS" | grep -c -x -e True -e ':-)')
DEAD=$(printf '%s\n' "$AGENTS" | grep -c -x -e False -e 'XXX')
[ "$DEAD" -eq 0 ] || fail "$DEAD Neutron agent(s) not alive"
log "   nova-compute up on $NC node(s); $ALIVE Neutron agents alive, none dead"

# 3. Glance
log "3. image"
if [ ! -f "$IMAGE" ]; then
  log "   $IMAGE is not there: downloading $IMAGE_URL"
  mkdir -p "$(dirname "$IMAGE")" && curl -fsSL -o "$IMAGE" "$IMAGE_URL" || { rm -f "$IMAGE"; fail "cannot get an image: download one and use --image FILE"; }
fi
"$OS" image create "$NAME" --file "$IMAGE" --disk-format qcow2 --container-format bare --private >/dev/null || fail "image upload failed"
status_is image active || wait_for 120 "the image to become active" status_is image active
log "   image active"

# 4. the instance
log "4. instance"
"$OS" flavor create "$NAME" --vcpus 1 --ram 256 --disk 1 >/dev/null || fail "flavor create failed"
"$OS" security group create "$NAME" >/dev/null || fail "security group create failed"
"$OS" security group rule create --protocol icmp --ingress "$NAME" >/dev/null || fail "security group rule failed"
"$OS" server create --image "$NAME" --flavor "$NAME" --network "$NETWORK" --security-group "$NAME" --config-drive True --wait "$NAME" >"$tmp/server.out" 2>&1 \
  || { cat "$tmp/server.out"; "$OS" server show "$NAME" -f value -c fault 2>/dev/null; fail "the instance did not boot"; }
status_is server ACTIVE || fail "the instance is $("$OS" server show "$NAME" -f value -c status 2>/dev/null), not ACTIVE"
HOST=$("$OS" server show "$NAME" -f value -c 'OS-EXT-SRV-ATTR:host' 2>/dev/null)
IP=$("$OS" server show "$NAME" -f value -c addresses 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+' | head -1)
PORT=$("$OS" port list --server "$NAME" -f value -c Status 2>/dev/null | head -1)
[ "$PORT" = ACTIVE ] || fail "the instance's port is '$PORT', not ACTIVE (does Neutron notify Nova? see prod_neutron_cluster.scala)"
log "   ACTIVE on ${HOST:-?}, ip ${IP:-?}, port ACTIVE"
log "   waiting for the login prompt on the console"
console_ready() { "$OS" console log show "$NAME" 2>/dev/null | grep -q 'login:'; }
wait_for 240 "the console to reach the login prompt" console_ready
if "$OS" console log show "$NAME" 2>/dev/null | grep -qi 'lease of'; then log "   console: DHCP lease obtained"; else log "   console: no DHCP lease line seen (informational)"; fi
if [ -n "$IP" ] && ping -c2 -W2 "$IP" >/dev/null 2>&1; then log "   ping $IP from here: answers"; else log "   ping ${IP:-?} from here: no answer (informational)"; fi

# 5. the volume
log "5. volume"
VOL=$("$OS" volume create --size 1 -f value -c id "$NAME") && [ -n "$VOL" ] || fail "volume create failed"
ON_TIMEOUT=volume_diag
wait_for 120 "the volume to become available" volume_is available
"$OS" server add volume "$NAME" "$VOL" >/dev/null || fail "attaching the volume failed"
wait_for 120 "the volume to become in-use" volume_is in-use
ON_TIMEOUT=""
ATT=$("$OS" volume show "$VOL" -f value -c attachments 2>/dev/null)
printf '%s\n' "$ATT" | grep -q "$("$OS" server show "$NAME" -f value -c id 2>/dev/null)" || fail "the volume's attachment does not name the instance: $ATT"
log "   volume attached and in-use"

log "all checks passed"
cleanup
log "done"
