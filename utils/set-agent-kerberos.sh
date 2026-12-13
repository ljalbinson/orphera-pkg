#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Turns the agents' Kerberos ticket checking (docs/KERBEROS-AUTHZ-DESIGN.md) on or off on
# the named nodes and restarts them. An agent that is on checks the ticket a caller sends,
# and names the caller (principal and groups) in its journal. What a ticket is worth is the
# node's policy (orphera issue-policy, the kerberos section of access.yaml): with none, or
# mode off, nothing is refused on it. The node needs a Go agent built with Kerberos support (make GOTAGS=krb in
# agent-go) or a Scala agent of 0.1.239 or later, and a host keytab (an IPA client has /etc/krb5.keytab).
#
#   utils/set-agent-kerberos.sh --nodes tst0,tst1 --realm LJALBINSON.COM
#   utils/set-agent-kerberos.sh --nodes tst0,tst1 --off
#
# It sets ORPHERA_KERBEROS=on and ORPHERA_KERBEROS_REALM in /etc/orphera-agent/agent.env
# (--off removes them); other lines stay. SSH_USER defaults to localadmin.
set -uo pipefail

. "$(dirname "${BASH_SOURCE[0]}")/orphera-sources.sh"

usage() { sed -n '2,/^set /p' "$0" | sed 's/^# \{0,1\}//' | head -n -1; }
nodes=()
realm=""
off=0
while [ $# -gt 0 ]; do
  case "$1" in
    --nodes) nodes_option "${2:-}"; nodes+=("${NODE_ARGS[@]}"); shift 2 ;;
    --realm) realm=${2:-}; shift 2 ;;
    --off) off=1; shift ;;
    -h|--help) usage; exit 0 ;;
    -*) echo "unknown option $1" >&2; exit 2 ;;
    *) unexpected_arg "$1" ;;
  esac
done
[ "${#nodes[@]}" -gt 0 ] || { usage; exit 2; }
if [ "$off" -eq 0 ]; then
  case "$realm" in
    ''|*[!A-Z0-9.-]*) echo "--realm is needed, in capitals, for example LJALBINSON.COM" >&2; exit 2 ;;
  esac
fi

user=${SSH_USER:-localadmin}
STRIP='f=${AGENT_ENV:-/etc/orphera-agent/agent.env}; { grep -v "^#*ORPHERA_KERBEROS" "$f" 2>/dev/null || true; }'
if [ "$off" -eq 1 ]; then
  REMOTE="umask 077; $STRIP > \"\$f.new\" && mv \"\$f.new\" \"\$f\" && systemctl restart orphera-agent"
else
  REMOTE="umask 077; $STRIP > \"\$f.new\"; { echo ORPHERA_KERBEROS=on; echo ORPHERA_KERBEROS_REALM=$realm; } >> \"\$f.new\" && mv \"\$f.new\" \"\$f\" && systemctl restart orphera-agent"
fi

failed=()
for node in "${nodes[@]}"; do
  if ssh "$user@$node" "sudo sh -c '$REMOTE'"; then
    echo "ok    $node"
  else
    echo "FAIL  $node"
    failed+=("$node")
  fi
done
[ ${#failed[@]} -eq 0 ] || { echo "failed: ${failed[*]}" >&2; exit 1; }
