#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Makes the TLS certificate of the prod object store (manifests/prod_rgw_cluster.scala) and puts it in the
# secret store. The RGW daemons run on the Ceph hosts of PROD_RGW_NODES and haproxy passes the VIP's port
# PROD_PORT_RGW through to them untouched, so each daemon must present a certificate that is valid for the VIP.
# It is signed by the prod CA (prod/keystone/ca-crt and ca-key, made by utils/prod-keystone-secrets.sh), which
# every prod client already trusts, but it is a certificate and key of its own: the Keystone key stays on the
# control nodes.
#
#   prod/rgw/server-crt, prod/rgw/server-key
#            names: the VIP name and address, and each RGW host's name, <name>.<domain> and address
#
# A PEM file is stored as one line with a literal \n for each newline (`orphera secrets set` reads one
# line); the manifest turns it back. Nothing is changed if either secret exists: remove both with
# `orphera secrets rm prod/rgw/<name>` first to make them again (the manifest then uploads the new pair).
#
#   utils/prod-rgw-secrets.sh
set -euo pipefail

# shellcheck source=utils/prod-site.sh
. "$(dirname "$0")/prod-site.sh"
: "${PROD_RGW_NODES:?config/prod-site.env has no PROD_RGW_NODES}"
NAMES=(server-crt server-key)

existing=$(orphera secrets list)
found=0
for n in "${NAMES[@]}"; do grep -qx "prod/rgw/$n" <<<"$existing" && found=$((found + 1)); done
if [ "$found" -gt 0 ]; then
  echo "prod/rgw/server-crt or server-key exists; remove both first to start again" >&2
  exit 1
fi
for n in ca-crt ca-key; do
  grep -qx "prod/keystone/$n" <<<"$existing" || { echo "prod/keystone/$n is missing: run utils/prod-keystone-secrets.sh first" >&2; exit 1; }
done

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
umask 077

one_line() { awk 'NF{printf "%s\\n",$0}' "$1"; }
store() { one_line "$2" | orphera secrets set "prod/rgw/$1"; }
# The store holds a PEM with a literal \n for each newline.
from_store() { orphera secrets get "$1" | sed 's/\\n/\n/g'; }

from_store prod/keystone/ca-crt > ca.crt
from_store prod/keystone/ca-key > ca.key
grep -q -e '-----BEGIN CERTIFICATE-----' ca.crt || { echo "prod/keystone/ca-crt is not a certificate" >&2; exit 1; }

san="DNS:$PROD_VIP_NAME,IP:$PROD_VIP"
for w in $PROD_RGW_NODES; do
  san="$san,DNS:${w%%=*},DNS:${w%%=*}.$PROD_DOMAIN,IP:${w#*=}"
done
openssl req -newkey rsa:2048 -nodes -keyout server.key -out server.csr \
  -subj "/CN=$PROD_VIP_NAME" >/dev/null 2>&1
printf 'subjectAltName=%s\nextendedKeyUsage=serverAuth\nbasicConstraints=CA:FALSE\n' "$san" > ext.cnf
openssl x509 -req -in server.csr -CA ca.crt -CAkey ca.key -CAcreateserial -out server.crt \
  -days 825 -extfile ext.cnf >/dev/null 2>&1
openssl verify -CAfile ca.crt server.crt >/dev/null

store server-crt server.crt
store server-key server.key
echo "names in the RGW certificate: $san"
