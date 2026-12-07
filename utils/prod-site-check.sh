#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Checks that config/prod-site.env agrees with the rest of the repository about the prod nodes:
#   - every node of the site file (the control and compute nodes and the Cluster API node) is in inventory.yaml, with the same address as its `cluster_ip`
#   - every node has a config/<node>.yaml whose nic0 `ipaddress` is that address
#   - every PROD_* key that a manifest in manifests/prod_*.scala asks for is in the site file (a missing key
#     would otherwise show only when the manifest is applied)
#   - the init node is a control node, the VIP is not the address of a node, and no two nodes share an address
# Prints one line per problem and exits 1 when there is any; exit 0 means the files agree.
#
#   utils/prod-site-check.sh
set -euo pipefail
here=$(cd "$(dirname "$0")/.." && pwd)
# shellcheck source=utils/prod-site.sh
. "$here/utils/prod-site.sh"

PROD_SITE="$PROD_SITE" PROD_ROOT="$here" PROD_CONFIG_DIR="${ORPHERA_CONFIG_DIR:-$here/config}" \
PROD_NODES="$PROD_CONTROL,$PROD_COMPUTE${PROD_CAPI:+,$PROD_CAPI}" PROD_CONTROL="$PROD_CONTROL" PROD_INIT="$PROD_INIT_NODE" PROD_VIP="$PROD_VIP" \
python3 - "$(for n in "${!PROD_IP[@]}"; do printf '%s=%s ' "$n" "${PROD_IP[$n]}"; done)" <<'PY'
import os, sys, yaml

problems = []
site = dict(w.split("=", 1) for w in sys.argv[1].split())
root, cfg = os.environ["PROD_ROOT"], os.environ["PROD_CONFIG_DIR"]
inv = yaml.safe_load(open(os.path.join(root, "inventory.yaml")))
inv_ip = {n["name"]: str((n.get("vars") or {}).get("cluster_ip", "")) for n in inv["nodes"]}
for node in os.environ["PROD_NODES"].split(","):
    ip = site[node]
    if node not in inv_ip:
        problems.append(f"{node}: not in inventory.yaml")
    elif inv_ip[node] != ip:
        problems.append(f"{node}: site file says {ip}, inventory.yaml cluster_ip is {inv_ip[node] or '(none)'}")
    path = os.path.join(cfg, node + ".yaml")
    if not os.path.exists(path):
        problems.append(f"{node}: {path} does not exist")
    else:
        nic = ((yaml.safe_load(open(path)) or {}).get("params") or {}).get("nic0") or {}
        if str(nic.get("ipaddress", "")) != ip:
            problems.append(f"{node}: site file says {ip}, {path} nic0 ipaddress is {nic.get('ipaddress', '(none)')}")
import glob, re
have = set(l.split("=", 1)[0] for l in open(os.environ["PROD_SITE"]) if re.match(r"[A-Z][A-Z0-9_]*=", l))
for m in sorted(glob.glob(os.path.join(root, "manifests", "prod_*.scala"))):
    for key in sorted(set(re.findall(r'"(PROD_[A-Z0-9_]+)"', open(m).read()))):
        if key not in have and key != "PROD_SITE":
            problems.append(f"{os.path.basename(m)}: asks for {key}, which {os.environ['PROD_SITE']} does not have")
if os.environ["PROD_INIT"] not in os.environ["PROD_CONTROL"].split(","):
    problems.append(f"PROD_INIT_NODE {os.environ['PROD_INIT']} is not a control node")
ips = list(site.values())
for ip in sorted(set(i for i in ips if ips.count(i) > 1)):
    problems.append(f"address {ip} is used by more than one node")
if os.environ["PROD_VIP"] in ips:
    problems.append(f"the VIP {os.environ['PROD_VIP']} is also the address of a node")
for p in problems:
    print("prod-site-check: " + p)
if problems:
    sys.exit(1)
print(f"prod-site-check: ok ({len(site)} nodes agree with inventory.yaml and config/)")
PY
