#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Makes the certificates the prod Octavia cluster (manifests/prod_octavia_cluster.scala) shares between
# prod0, prod1 and prod2, and puts them in the secret store. The controllers and the amphorae trust each
# other through two certificate authorities, and every node must hold the same ones: an amphora made by
# prod0 has to be managed by prod1 after a failover.
#
#   prod/octavia/ca-passphrase       the passphrase of the two CA keys
#   prod/octavia/server-ca-crt, prod/octavia/server-ca-key
#                                    the server CA: signs the certificates of the amphorae; the
#                                    controllers trust it for them (the key is protected by the passphrase)
#   prod/octavia/client-ca-crt, prod/octavia/client-ca-key
#                                    the client CA: the amphorae trust it for the controllers
#   prod/octavia/client-pem          the controllers' client certificate followed by its key
#
# A PEM file is stored as one line with a literal \n for each newline (`orphera secrets set` reads one
# line); the manifest turns it back. Nothing is changed if any of these secrets exists: remove them with
# `orphera secrets rm <name>` first to start again (new authorities mean that existing amphorae stop
# working: delete the load balancers first, or fail them over).
#
#   utils/prod-octavia-secrets.sh
set -euo pipefail

NAMES=(ca-passphrase server-ca-crt server-ca-key client-ca-crt client-ca-key client-pem)

existing=$(orphera secrets list)
for n in "${NAMES[@]}"; do
  if grep -qx "prod/octavia/$n" <<<"$existing"; then
    echo "prod/octavia/$n exists; remove all six first to start again" >&2
    exit 1
  fi
done

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
umask 077

one_line() { awk 'NF{printf "%s\\n",$0}' "$1"; }
store() { one_line "$2" | orphera secrets set "prod/octavia/$1"; }

# alphanumeric, like `orphera secrets generate`
P=$(head -c 64 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 32)
export P
printf '%s\n' "$P" | orphera secrets set prod/octavia/ca-passphrase

for ca in server client; do
  openssl genrsa -aes256 -passout env:P -out "${ca}_ca.key.pem" 2048 >/dev/null 2>&1
  openssl req -x509 -new -key "${ca}_ca.key.pem" -passin env:P -days 3650 -sha256 \
    -subj "/O=Orphera/CN=Orphera prod Octavia $ca CA" \
    -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign" \
    -out "${ca}_ca.cert.pem"
done
openssl genrsa -out client.key.pem 2048 >/dev/null 2>&1
openssl req -new -key client.key.pem -subj "/O=Orphera/CN=octavia-controller" -out client.csr.pem
printf 'basicConstraints=CA:FALSE\nkeyUsage=digitalSignature,keyEncipherment\nextendedKeyUsage=clientAuth\n' > client.ext
openssl x509 -req -in client.csr.pem -CA client_ca.cert.pem -CAkey client_ca.key.pem -passin env:P \
  -CAcreateserial -days 3650 -sha256 -extfile client.ext -out client.cert.pem >/dev/null 2>&1
openssl verify -CAfile client_ca.cert.pem client.cert.pem >/dev/null
cat client.cert.pem client.key.pem > client.cert-and-key.pem

store server-ca-crt server_ca.cert.pem
store server-ca-key server_ca.key.pem
store client-ca-crt client_ca.cert.pem
store client-ca-key client_ca.key.pem
store client-pem client.cert-and-key.pem

echo "the Octavia certificate authorities and the controller certificate are in the secret store"
