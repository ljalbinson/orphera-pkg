#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Times how long a new server's port and the server itself take to go ACTIVE on a network, to tell a slow
# Neutron-to-Nova port event from anything else. It boots one server (the amphora image and flavor that
# prod_octavia_cluster.scala makes) on each network named, polls every 2 s for up to 200 s, prints the times
# and deletes the server. Nova waits 120 s for the event (vif_plugging_timeout), so a server that goes ERROR
# at about that time never got it.
#
# Usage:  utils/prod-vif-timing.sh [NETWORK...]      (default: lb-mgmt-net and the provider network)
set -uo pipefail
# shellcheck source=utils/prod-site.sh
. "$(dirname "$0")/prod-site.sh" || exit 2

NETS=("$@")
[ ${#NETS[@]} -gt 0 ] || NETS=(lb-mgmt-net "$PROD_PROVIDER_NETWORK")
NAME=orphera-vif-timing
log() { printf '[%s] vif-timing: %s\n' "$(date +%H:%M:%S)" "$1"; }

OS=$(command -v openstack || true)
[ -n "$OS" ] || OS="$HOME/.venvs/openstack/bin/openstack"
[ -x "$OS" ] || { echo "no openstack client: run utils/openstack-client-setup.sh first" >&2; exit 2; }
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
PW=$(orphera secrets get prod/keystone/admin 2>/dev/null) && [ -n "$PW" ] || { echo "cannot read prod/keystone/admin" >&2; exit 2; }
CA=$(orphera secrets get prod/keystone/ca-crt 2>/dev/null) && [ -n "$CA" ] || { echo "cannot read prod/keystone/ca-crt" >&2; exit 2; }
printf '%b\n' "$CA" > "$tmp/ca.crt"
export OS_AUTH_URL="https://$PROD_VIP_NAME:$PROD_PORT_KEYSTONE/v3" OS_IDENTITY_API_VERSION=3 OS_VOLUME_API_VERSION=3
export OS_INTERFACE=public OS_REGION_NAME=RegionOne OS_AUTH_TYPE=password OS_USERNAME=admin OS_PASSWORD="$PW"
export OS_PROJECT_NAME=admin OS_USER_DOMAIN_NAME=Default OS_PROJECT_DOMAIN_NAME=Default OS_CACERT="$tmp/ca.crt"

IMG=amphora-x64-haproxy-test FLAVOR=orphera.amphora
"$OS" image show "$IMG" >/dev/null 2>&1 || { echo "image $IMG is not in Glance: build the octavia step first" >&2; exit 2; }
"$OS" flavor show "$FLAVOR" >/dev/null 2>&1 || { echo "flavor $FLAVOR does not exist" >&2; exit 2; }

for net in "${NETS[@]}"; do
  "$OS" server delete --wait "$NAME" >/dev/null 2>&1
  nid=$("$OS" network show "$net" -f value -c id 2>/dev/null) || { log "$net: no such network"; continue; }
  log "$net: booting"
  start=$(date +%s)
  sid=$("$OS" server create --image "$IMG" --flavor "$FLAVOR" --nic "net-id=$nid" "$NAME" -f value -c id 2>/dev/null)
  [ -n "$sid" ] || { log "$net: the server was not created"; continue; }
  pt="" st=""
  while [ $(( $(date +%s) - start )) -le 200 ]; do
    now=$(( $(date +%s) - start ))
    if [ -z "$pt" ]; then
      ps=$("$OS" port list --server "$sid" -f value -c Status 2>/dev/null | head -1)
      [ "$ps" = ACTIVE ] && { pt=$now; log "$net: port ACTIVE after ${now}s"; }
    fi
    s=$("$OS" server show "$sid" -f value -c status 2>/dev/null)
    case "$s" in ACTIVE|ERROR) st="$s"; log "$net: server $s after ${now}s"; break ;; esac
    sleep 2
  done
  [ -n "$st" ] || log "$net: server still not ACTIVE or ERROR after 200 s"
  "$OS" server delete --wait "$sid" >/dev/null 2>&1
done
log "done"
