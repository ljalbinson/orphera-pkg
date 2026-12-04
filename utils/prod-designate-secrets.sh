#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Makes the secrets the prod Designate (manifests/prod_designate_cluster.scala) needs, once:
#
#   prod/designate/db          the designate database user's password (random)
#   prod/designate/service     the designate Keystone service user's password (random)
#   prod/designate/rndc-key    the key the three BIND9 servers and the three workers share
#                              (a base64 string, 256 bits, as rndc wants it)
#
# A secret that exists is left alone (a new rndc key on a re-run would stop the workers' rndc
# calls until every BIND9 and worker was restarted); to start again: orphera secrets rm <name>.
#
#   utils/prod-designate-secrets.sh
set -euo pipefail

existing=$(orphera secrets list)
have() { grep -qx "$1" <<<"$existing"; }

for n in db service; do
  orphera secrets generate "prod/designate/$n"
done

if have prod/designate/rndc-key; then
  echo "prod/designate/rndc-key exists"
else
  openssl rand -base64 32 | orphera secrets set prod/designate/rndc-key
fi
