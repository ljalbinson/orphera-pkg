#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Reads the kubeconfig of the Cluster API management cluster (the k3s on prod5, written by
# manifests/prod_capi_management_cluster.scala) and puts it in the secret store as prod/capi/kubeconfig,
# where manifests/prod_magnum_cluster.scala reads it to give it to the Magnum containers on the three control
# nodes. The file is stored as base64 on one line (`orphera secrets set` reads one line); the manifest turns
# it back.
#
# Unlike the certificate script it replaces what is there: when prod5's file differs from the stored one (the
# k3s certificates were renewed, or prod5 was rebuilt) the secret is removed and stored again, and applying
# prod_magnum_cluster.scala then restarts the Magnum services with the new file. When they are the same nothing
# is changed.
#
# Checks before it stores anything: the text starts with `apiVersion:` and its server is the management
# cluster's name, https://<prod5>.<domain>:6443 (not 127.0.0.1, which would be each control node itself).
#
#   utils/prod-capi-kubeconfig.sh
set -euo pipefail
cd "$(dirname "$0")/.."
# shellcheck source=utils/prod-site.sh
. utils/prod-site.sh

NAME=prod/capi/kubeconfig
FILE=/var/lib/orphera/capi/kubeconfig
die() { echo "prod-capi-kubeconfig: $1" >&2; exit 1; }

[ -n "$PROD_CAPI" ] || die "the site file has no PROD_CAPI_NODE"

out=$(orphera run sh -c "base64 -w0 $FILE; echo" --nodes "$PROD_CAPI" --quiet 2>&1) \
  || die "cannot read $FILE on $PROD_CAPI (is it built? utils/prod-build.sh --yes --only capi): $out"
# the answer may carry a "[node] " prefix, and the agent's own lines; the file is the one long base64 token
b64=$(grep -oE '[A-Za-z0-9+/=]{200,}' <<<"$out" | head -n 1 || true)
[ -n "$b64" ] || die "no kubeconfig came back from $PROD_CAPI: $out"
text=$(base64 -d <<<"$b64" 2>/dev/null) || die "what came back from $PROD_CAPI is not base64"
case "$text" in apiVersion:*) ;; *) die "what came back from $PROD_CAPI is not a kubeconfig" ;; esac
want="https://$PROD_CAPI.$PROD_DOMAIN:6443"
grep -qF "server: $want" <<<"$text" || die "the kubeconfig's server is not $want (the management cluster's name must be what its certificate carries)"

if orphera secrets list | grep -x "$NAME" >/dev/null; then
  if [ "$(orphera secrets get "$NAME" | tr -d '[:space:]')" = "$b64" ]; then
    echo "$NAME is up to date (the kubeconfig of $PROD_CAPI)"
    exit 0
  fi
  orphera secrets rm "$NAME" >/dev/null
  echo "$NAME differs from the file on $PROD_CAPI: replacing it"
fi
printf '%s\n' "$b64" | orphera secrets set "$NAME" >/dev/null
echo "$NAME stored (the kubeconfig of $PROD_CAPI)"
