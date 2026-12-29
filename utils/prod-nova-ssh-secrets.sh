#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Makes the SSH key pair the prod compute nodes (manifests/prod_nova_compute.scala) use to copy an instance's
# disk to each other when a server is resized or cold-migrated, and puts it in the secret store:
#
#   prod/nova/ssh-key    the private key (ed25519, no passphrase), as one line with a literal \n for each
#                        newline (`orphera secrets set` reads one line); the manifest turns it back
#   prod/nova/ssh-pub    the public key, one line
#
# Every compute node holds the same pair: the private key for the nova user's client, the public key in the
# authorized_keys of the account that receives the copy. Nothing is changed if both secrets exist; if only one
# exists the script stops (a new pair would not match the one that is stored). To start again, remove both
# (`orphera secrets rm prod/nova/ssh-key`, `orphera secrets rm prod/nova/ssh-pub`), run this and apply
# prod_nova_compute.scala again.
#
#   utils/prod-nova-ssh-secrets.sh
set -euo pipefail

existing=$(orphera secrets list)
have() { grep -qx "$1" <<<"$existing"; }

if have prod/nova/ssh-key && have prod/nova/ssh-pub; then
  echo "prod/nova/ssh-key and prod/nova/ssh-pub exist"
  exit 0
fi
if have prod/nova/ssh-key || have prod/nova/ssh-pub; then
  echo "only one of prod/nova/ssh-key and prod/nova/ssh-pub exists: remove it (orphera secrets rm <name>) to make the pair again" >&2
  exit 1
fi

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
umask 077
ssh-keygen -q -t ed25519 -N '' -C 'orphera-nova-resize' -f "$work/key"

awk 'NF{printf "%s\\n",$0}' "$work/key" | orphera secrets set prod/nova/ssh-key
orphera secrets set prod/nova/ssh-pub < "$work/key.pub"

echo "the nova SSH key pair is in the secret store (prod/nova/ssh-key, prod/nova/ssh-pub)"
