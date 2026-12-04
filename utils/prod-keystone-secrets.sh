#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Makes the key material the prod Keystone cluster (manifests/prod_keystone_cluster.scala) shares
# between prod0, prod1 and prod2, and puts it in the secret store:
#
#   prod/keystone/ca-crt, prod/keystone/ca-key      the CA (4096-bit, 10 years)
#   prod/keystone/server-crt, prod/keystone/server-key
#                                                   one server certificate for all three nodes
#                                                   (names: the VIP name, prodN, prodN.<domain>;
#                                                   addresses: the VIP and the three nodes)
#   prod/keystone/fernet-key, prod/keystone/credential-key
#                                                   one fernet key each, the same on every node
#
# A PEM file is stored as one line with a literal \n for each newline (`orphera secrets set` reads
# one line); the manifest turns it back. Nothing is changed if any of these secrets exists: remove
# them with `orphera secrets rm <name>` first to start again (a new CA or fernet key invalidates
# what was issued under the old one).
#
#   utils/prod-keystone-secrets.sh
set -euo pipefail

# shellcheck source=utils/prod-site.sh
. "$(dirname "$0")/prod-site.sh"
VIP_NAME="${VIP_NAME:-$PROD_VIP_NAME}"
DOMAIN="${DOMAIN:-$PROD_DOMAIN}"
VIP="${VIP:-$PROD_VIP}"
NODES=(); for n in "${PROD_CONTROL_ARR[@]}"; do NODES+=("$n:${PROD_IP[$n]}"); done
NAMES=(ca-crt ca-key server-crt server-key fernet-key credential-key)

existing=$(orphera secrets list)
for n in "${NAMES[@]}"; do
  if grep -qx "prod/keystone/$n" <<<"$existing"; then
    echo "prod/keystone/$n exists; remove all six first to start again" >&2
    exit 1
  fi
done

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"

one_line() { awk 'NF{printf "%s\\n",$0}' "$1"; }
store() { one_line "$2" | orphera secrets set "prod/keystone/$1"; }

openssl req -x509 -newkey rsa:4096 -nodes -keyout ca.key -out ca.crt -days 3650 \
  -subj "/CN=Orphera prod Keystone CA" >/dev/null 2>&1

san="DNS:$VIP_NAME,IP:$VIP"
for nd in "${NODES[@]}"; do
  san="$san,DNS:${nd%%:*},DNS:${nd%%:*}.$DOMAIN,IP:${nd##*:}"
done
openssl req -newkey rsa:2048 -nodes -keyout server.key -out server.csr \
  -subj "/CN=$VIP_NAME" >/dev/null 2>&1
printf 'subjectAltName=%s\nextendedKeyUsage=serverAuth\nbasicConstraints=CA:FALSE\n' "$san" > ext.cnf
openssl x509 -req -in server.csr -CA ca.crt -CAkey ca.key -CAcreateserial -out server.crt \
  -days 825 -extfile ext.cnf >/dev/null 2>&1
openssl verify -CAfile ca.crt server.crt >/dev/null

store ca-crt ca.crt
store ca-key ca.key
store server-crt server.crt
store server-key server.key

fernet() { python3 -c 'import os,base64;print(base64.urlsafe_b64encode(os.urandom(32)).decode())'; }
fernet | orphera secrets set prod/keystone/fernet-key
fernet | orphera secrets set prod/keystone/credential-key

echo "names in the server certificate: $san"
