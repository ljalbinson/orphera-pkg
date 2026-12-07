# SPDX-License-Identifier: Apache-2.0
#
# Sourced by the prod scripts (utils/prod-*.sh): reads the prod cloud's names, addresses and ports from
# config/prod-site.env (or the file PROD_SITE names; the config directory is ORPHERA_CONFIG_DIR, default
# config/ in the repository), the file the manifests read too, and sets
#
#   every PROD_* variable of the file
#   PROD_CONTROL, PROD_COMPUTE   comma-separated node names, as `orphera run --nodes` wants them
#   PROD_CONTROL_ARR, PROD_COMPUTE_ARR   the same as arrays of names
#   PROD_IP[<name>]              the address of each node (an associative array)
#   PROD_CAPI                    the name of the Cluster API management node (PROD_CAPI_NODE=name=address), empty when
#                                the site file has none; its address is in PROD_IP too
#   PROD_INIT_NODE               the one-writer node (the first control node unless the file says)
#   prod_node_ip <name>          the address of a node
#
# Not meant to be run on its own.

_site_dir=${ORPHERA_CONFIG_DIR:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/config}
PROD_SITE=${PROD_SITE:-$_site_dir/prod-site.env}
[ -r "$PROD_SITE" ] || { echo "prod site file $PROD_SITE not found" >&2; return 1 2>/dev/null || exit 1; }
set -a
# shellcheck disable=SC1090
. "$PROD_SITE"
set +a

declare -A PROD_IP=()
PROD_CONTROL_ARR=()
PROD_COMPUTE_ARR=()
for _w in $PROD_CONTROL_NODES; do PROD_CONTROL_ARR+=("${_w%%=*}"); PROD_IP[${_w%%=*}]=${_w#*=}; done
for _w in $PROD_COMPUTE_NODES; do PROD_COMPUTE_ARR+=("${_w%%=*}"); PROD_IP[${_w%%=*}]=${_w#*=}; done
PROD_CAPI=""
if [ -n "${PROD_CAPI_NODE:-}" ]; then PROD_CAPI=${PROD_CAPI_NODE%%=*}; PROD_IP[$PROD_CAPI]=${PROD_CAPI_NODE#*=}; fi
PROD_INIT_NODE=${PROD_INIT_NODE:-${PROD_CONTROL_ARR[0]}}
_join() { local IFS=,; echo "$*"; }
PROD_CONTROL=$(_join "${PROD_CONTROL_ARR[@]}")
PROD_COMPUTE=$(_join "${PROD_COMPUTE_ARR[@]}")
prod_node_ip() { echo "${PROD_IP[$1]:?$1 is not a prod node in $PROD_SITE}"; }
unset _w _site_dir
