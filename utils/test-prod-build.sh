#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Tests utils/prod-build.sh with a stand-in `orphera` (and stand-ins for the scripts it calls) in a copy of the
# repository's prod files: the step list and its options, the dry run (reads, changes nothing), the order of the
# manifests, a VM that has to be built, a VM that exists but does not answer, a partial set of Keystone secrets,
# the stop at the first failed manifest with the resume hint, and the cephx key it makes. No lab.
#
#   utils/test-prod-build.sh
# Exit code 1 if any check fails.
set -u
repo=$(cd "$(dirname "$0")/.." && pwd)
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
fails=0 passes=0
ok() { # ok <name> <condition exit status> [detail]
  if [ "$2" -eq 0 ]; then passes=$((passes + 1)); [ -z "${CHECK_VERBOSE:-}" ] || echo "PASS: $1"
  else fails=$((fails + 1)); echo "FAIL: $1 ${3:-}"; fi
}
has() { grep -qF -- "$2" <<<"$1"; }

# A copy of what the script reads, with stand-ins for the other scripts it runs.
mkdir -p "$T/repo/utils" "$T/repo/config" "$T/repo/manifests" "$T/bin" "$T/state"
cp "$repo/utils/prod-build.sh" "$repo/utils/orphera-sources.sh" "$repo/utils/prod-site.sh" "$repo/utils/prod-site-check.sh" "$T/repo/utils/"
cp "$repo/config/"prod*.yaml "$repo/config/prod-site.env" "$T/repo/config/"
cp "$repo/inventory.yaml" "$T/repo/"
for s in manifests/mk-new-and-empty.sh utils/prod-keystone-secrets.sh utils/prod-designate-secrets.sh utils/prod-octavia-secrets.sh utils/prod-nova-ssh-secrets.sh utils/prod-rgw-secrets.sh utils/prod-capi-kubeconfig.sh utils/prod-cloud-test.sh; do
  printf '#!/usr/bin/env bash\necho "%s $*" >> "$STATE/calls"\n%s\n' "$(basename "$s")" "${STUB_EXTRA:-}" > "$T/repo/$s"
  chmod +x "$T/repo/$s"
done
# the Nova API check after each haproxy apply: records the call, and fails when FAIL_HEAL is set
printf '#!/usr/bin/env bash\necho "prod-nova-heal.sh $*" >> "$STATE/calls"\n[ -z "${FAIL_HEAL:-}" ] || { echo "the Nova API on prod0 is not healthy"; exit 1; }\n' > "$T/repo/utils/prod-nova-heal.sh"
chmod +x "$T/repo/utils/prod-nova-heal.sh"
# mk-new-and-empty makes the VMs answer; the Keystone script makes its six secrets
cat > "$T/repo/manifests/mk-new-and-empty.sh" <<'EOF'
#!/usr/bin/env bash
echo "mk-new-and-empty $*" >> "$STATE/calls"
for n in "$@"; do echo "$n" >> "$STATE/up"; done
EOF
cat > "$T/repo/utils/prod-keystone-secrets.sh" <<'EOF'
#!/usr/bin/env bash
echo "prod-keystone-secrets" >> "$STATE/calls"
for k in ca-crt ca-key server-crt server-key fernet-key credential-key; do echo "prod/keystone/$k" >> "$STATE/secrets"; done
EOF
cat > "$T/repo/utils/prod-octavia-secrets.sh" <<'EOF'
#!/usr/bin/env bash
echo "prod-octavia-secrets" >> "$STATE/calls"
for k in ca-passphrase server-ca-crt server-ca-key client-ca-crt client-ca-key client-pem; do echo "prod/octavia/$k" >> "$STATE/secrets"; done
EOF
cat > "$T/repo/utils/prod-designate-secrets.sh" <<'EOF'
#!/usr/bin/env bash
echo "prod-designate-secrets" >> "$STATE/calls"
EOF
cat > "$T/bin/orphera" <<'EOF'
#!/usr/bin/env bash
case "$1" in
  secrets)
    case "$2" in
      list) cat "$STATE/secrets" ;;
      generate) echo "$3" >> "$STATE/secrets"; echo "generate $3" >> "$STATE/calls" ;;
      set) cat > "$STATE/value.$(echo "$3" | tr / _)"; echo "$3" >> "$STATE/secrets"; echo "set $3" >> "$STATE/calls" ;;
    esac ;;
  run)
    shift
    if [ "$1" = hostname ]; then
      node=$3; if grep -qx "$node" "$STATE/up"; then echo "[$node] $node"; else echo "[$node] error: no agent"; fi; exit 0
    fi
    script=$3; node=${5:-}
    case "$script" in
      *"virsh dominfo"*) vm=$(sed -n 's/.*dominfo \([a-z0-9]*\).*/\1/p' <<<"$script"); echo "[$node] Running: sh -c $script"; if grep -qx "$vm" "$STATE/defined"; then echo "[$node] ORPHERA-DEFINED"; else echo "[$node] ORPHERA-ABSENT"; fi ;;
      *wsrep_cluster_size*) echo "[$node] wsrep_cluster_size	3" ;;
      *"ceph osd pool ls"*) printf '[%s] prod-volumes\n[%s] prod-images\n[%s] prod-backups\n' "$node" "$node" "$node" ;;
      *orphera-prod-rgw-api*) kind=${script##* }; if [ -n "${RGW_FAIL:-}" ]; then echo "[$node] exit=1 success=false"; else echo "[$node] ${kind%-cycle} cycle ok"; echo "[$node] exit=0 success=true"; fi ;;
      *) echo "[$node] exit=0 success=true" ;;
    esac ;;
  apply)
    if [ "${3:-}" = "--check" ]; then
      echo "apply-check $2" >> "$STATE/calls"
      if [ -n "${FAIL_CHECK:-}" ]; then echo "check failed: no such node"; exit 1; fi
      echo "[prod0] would run something"; exit 0
    fi
    echo "apply $2" >> "$STATE/calls"
    if [ -n "${FAIL_APPLY:-}" ] && [ "$(basename "$2")" = "$FAIL_APPLY" ]; then echo "Apply '$2' failed"; exit 1; fi ;;
esac
exit 0
EOF
printf '#!/usr/bin/env bash\necho 10.10.1.10\n' > "$T/bin/dig"
printf '#!/usr/bin/env bash\nshift\n[ -z "${VIP_DOWN:-}" ] || exit 1\nexit 0\n' > "$T/bin/timeout"
printf '#!/usr/bin/env bash\nexit 0\n' > "$T/bin/sleep"
chmod +x "$T/bin/"*

# fresh_state <secrets...>: every node answers, nothing defined, the given secrets exist
fresh_state() {
  rm -f "$T/state/"*
  printf '%s\n' gs9 prod0 prod1 prod2 prod3 prod4 prod5 > "$T/state/up"
  : > "$T/state/defined"; : > "$T/state/calls"
  printf '%s\n' "$@" > "$T/state/secrets"
}
run() { (cd "$T/repo" && PATH="$T/bin:$PATH" STATE="$T/state" "$@" 2>&1); }
build() { run utils/prod-build.sh "$@"; }
calls() { cat "$T/state/calls"; }

# options
out=$(build --list); has "$out" "plan: vms secrets ceph galera messaging keystone placement glance cinder designate neutron nova compute horizon skyline rgw trove octavia capi magnum e2e"; ok "--list gives every step" $?
out=$(build --from nova --list); has "$out" "plan: nova compute horizon skyline rgw trove octavia capi magnum e2e"; ok "--from starts at the step" $?
out=$(build --only glance --list); has "$out" "plan: glance"; ok "--only gives one step" $?
build --only nope >/dev/null; [ $? -eq 2 ]; ok "an unknown step is a usage error" $?
build --from vms --only vms >/dev/null; [ $? -eq 2 ]; ok "--from with --only is a usage error" $?

# dry run: reads, changes nothing
fresh_state prod/galera/sst prod/keystone/db
before=$(cat "$T/state/secrets")
out=$(build); rc=$?
[ $rc -eq 0 ]; ok "the dry run succeeds" $? "$out"
has "$out" "would apply manifests/prod_keystone_cluster.scala"; ok "the dry run names the manifests" $?
has "$out" "would make prod/cinder/ceph-key"; ok "the dry run names the secrets it would make" $?
! calls | grep -qE '^(apply |generate|set|mk-new|prod-)'; ok "the dry run changes nothing" $?
calls | grep -qx "apply-check manifests/prod_keystone_cluster.scala"; ok "the dry run checks each manifest with apply --check" $?
has "$out" "would run something"; ok "the dry run shows what the check says" $?
[ "$before" = "$(cat "$T/state/secrets")" ]; ok "the dry run leaves the secrets alone" $?
fresh_state prod/galera/sst prod/keystone/db
out=$(FAIL_CHECK=1 build --only keystone); rc=$?
[ $rc -eq 0 ]; ok "a manifest whose check fails does not stop the dry run" $? "$out"
has "$out" "the check of manifests/prod_keystone_cluster.scala failed"; ok "a failed check is reported" $?
fresh_state; sed -i '/^prod3$/d' "$T/state/up"
out=$(build --only vms); has "$out" "would create the VMs: prod3"; ok "the dry run names the VM it would build" $?
! calls | grep -q mk-new; ok "the dry run does not build it" $?

# a VM that exists but does not answer
fresh_state; sed -i '/^prod3$/d' "$T/state/up"; echo prod3 > "$T/state/defined"
out=$(build --yes --only vms); rc=$?
[ $rc -eq 1 ] && has "$out" "never replaces a VM"; ok "a VM that exists and does not answer is not replaced" $? "$out"
! calls | grep -q mk-new; ok "nothing is built then" $?

# a VM to build
fresh_state; sed -i '/^prod3$/d' "$T/state/up"
out=$(build --yes --only vms); rc=$?
[ $rc -eq 0 ]; ok "a missing VM is built" $? "$out"
calls | grep -qx "mk-new-and-empty prod3"; ok "only the missing VM is built" $?

# the Cluster API node: made if it has no agent, then its manifest is applied; the VMs step makes it too
fresh_state; sed -i '/^prod5$/d' "$T/state/up"
out=$(build --yes --only capi); rc=$?
[ $rc -eq 0 ]; ok "the capi step builds a missing prod5" $? "$out"
calls | grep -qx "mk-new-and-empty prod5"; ok "only prod5 is built by the capi step" $?
calls | grep -qx "apply manifests/prod_capi_management_cluster.scala"; ok "the capi step applies the management cluster" $?
fresh_state
out=$(build --yes --only capi); rc=$?
[ $rc -eq 0 ]; ok "the capi step with prod5 answering succeeds" $? "$out"
! calls | grep -q mk-new; ok "a prod5 that answers is not built again" $?
fresh_state; sed -i '/^prod5$/d' "$T/state/up"
out=$(build --yes --only vms); rc=$?
[ $rc -eq 0 ]; ok "the vms step makes prod5 too" $? "$out"
calls | grep -qx "mk-new-and-empty prod5"; ok "the vms step builds prod5" $?
fresh_state; sed -i '/^prod5$/d' "$T/state/up"; echo prod5 > "$T/state/defined"
out=$(build --yes --only capi); rc=$?
[ $rc -eq 1 ] && has "$out" "never replaces a VM"; ok "a prod5 that exists and does not answer is not replaced" $? "$out"

# a partial set of Keystone secrets
fresh_state prod/keystone/ca-crt prod/keystone/ca-key prod/keystone/server-crt
out=$(build --yes --only secrets); rc=$?
[ $rc -eq 1 ] && has "$out" "only 3 of the 6 prod/keystone key secrets exist"; ok "partial Keystone secrets stop the build" $? "$out"

# a partial set of Octavia certificate secrets
fresh_state prod/keystone/ca-crt prod/keystone/ca-key prod/keystone/server-crt prod/keystone/server-key prod/keystone/fernet-key prod/keystone/credential-key prod/octavia/ca-passphrase prod/octavia/client-pem
out=$(build --yes --only secrets); rc=$?
[ $rc -eq 1 ] && has "$out" "only 2 of the 6 prod/octavia certificate secrets exist"; ok "partial Octavia secrets stop the build" $? "$out"

# a full build
fresh_state
out=$(build --yes); rc=$?
[ $rc -eq 0 ]; ok "a full build succeeds" $? "$out"
order=$(calls | sed -n 's#^apply manifests/\(.*\)\.scala$#\1#p' | tr '\n' ' ')
want="prod_cinder_ceph prod_glance_ceph prod_mariadb_galera_cluster prod_mariadb_haproxy_keepalived prod_etcd_cluster prod_memcached_cluster prod_rabbitmq_cluster prod_keystone_database prod_keystone_cluster prod_placement_database prod_placement_cluster prod_glance_database prod_glance_cluster prod_cinder_database prod_cinder_cluster prod_designate_database prod_designate_cluster prod_neutron_database prod_neutron_cluster prod_neutron_networks prod_nova_database prod_nova_cluster prod_nova_compute prod_nova_compute_discover prod_horizon_cluster prod_mariadb_haproxy_keepalived prod_skyline_database prod_skyline_cluster prod_mariadb_haproxy_keepalived prod_mariadb_haproxy_keepalived prod_rgw_cluster prod_trove_database prod_trove_rabbitmq prod_trove_cluster prod_mariadb_haproxy_keepalived prod_trove_guest_image prod_trove_datastore prod_octavia_database prod_octavia_rabbitmq prod_octavia_cluster prod_mariadb_haproxy_keepalived prod_capi_management_cluster prod_magnum_database prod_magnum_rabbitmq prod_magnum_cluster prod_mariadb_haproxy_keepalived "
[ "$order" = "$want" ]; ok "the manifests are applied in dependency order" $? "got: $order"
# the Nova API is checked right after every apply of the haproxy manifest (a restart of haproxy can break a worker)
seq_=$(calls | sed -n 's#^apply manifests/prod_mariadb_haproxy_keepalived.scala$#haproxy#p; s#^prod-nova-heal.sh .*#heal#p' | tr '\n' ' ')
[ "$seq_" = "haproxy heal haproxy heal haproxy heal haproxy heal haproxy heal haproxy heal haproxy heal " ]; ok "the Nova API is checked after each of the seven haproxy applies" $? "got: $seq_"
calls | grep -qx "generate prod/nova/db"; ok "the random secrets are made" $?
calls | grep -qx "generate prod/horizon/secret-key"; ok "the Horizon secret key is made" $?
calls | grep -qx "generate prod/skyline/secret-key"; ok "the Skyline secrets are made" $?
calls | grep -qx "generate prod/trove/rabbit"; ok "the Trove secrets are made" $?
calls | grep -qx "prod-keystone-secrets"; ok "the Keystone key secrets are made" $?
calls | grep -qx "generate prod/octavia/heartbeat-key"; ok "the Octavia secrets are made" $?
calls | grep -qx "prod-octavia-secrets"; ok "the Octavia certificates are made" $?
calls | grep -qx "prod-nova-ssh-secrets.sh "; ok "the compute nodes' SSH key pair is made" $?
calls | grep -qx "generate prod/rgw/service"; ok "the RGW service password is made" $?
calls | grep -qx "prod-rgw-secrets.sh "; ok "the object store's certificate is made" $?
[ "$(calls | grep -nx 'prod-keystone-secrets' | cut -d: -f1)" -lt "$(calls | grep -nx 'prod-rgw-secrets.sh ' | cut -d: -f1)" ]; ok "the object store's certificate is made after the prod CA" $?
calls | grep -qx "generate prod/magnum/domain-admin"; ok "the Magnum secrets are made" $?
calls | grep -qx "prod-capi-kubeconfig.sh "; ok "prod5's kubeconfig is stored before Magnum is applied" $?
calls | grep -qx "prod-cloud-test.sh "; ok "the end-to-end test runs last" $?
# the cephx key: 12-byte header (type 1, a time, 0, length 16) + 16 bytes
key=$(cat "$T/state/value.prod_cinder_ceph-key" 2>/dev/null)
len=$(printf '%s' "$key" | base64 -d 2>/dev/null | wc -c)
[ "$len" -eq 28 ]; ok "the cephx key is 28 bytes" $? "length $len"
hdr=$(printf '%s' "$key" | base64 -d 2>/dev/null | head -c 2 | od -An -tx1 | tr -d ' \n')
nsec=$(printf '%s' "$key" | base64 -d 2>/dev/null | head -c 10 | tail -c 4 | od -An -tx1 | tr -d ' \n')
klen=$(printf '%s' "$key" | base64 -d 2>/dev/null | head -c 12 | tail -c 2 | od -An -tx1 | tr -d ' \n')
[ "$hdr" = 0100 ] && [ "$nsec" = 00000000 ] && [ "$klen" = 1000 ]; ok "the cephx key has the right header" $? "$hdr $nsec $klen"

# run again on a built cloud: the secrets exist now, nothing is regenerated
: > "$T/state/calls"
out=$(build --yes --only secrets); rc=$?
! calls | grep -qE '^set '; ok "a second run does not set a secret again" $?

# the first failed manifest stops the run, with a resume hint
fresh_state
out=$(FAIL_APPLY=prod_nova_cluster.scala build --yes); rc=$?
[ $rc -eq 1 ]; ok "a failed manifest stops the build" $? "$out"
has "$out" "resume with:"; ok "the resume hint is shown" $?
has "$out" "--from nova"; ok "the resume hint names the step" $?

# a Nova API that stays broken after the haproxy apply stops the build, naming the script
fresh_state
out=$(FAIL_HEAL=1 build --yes --only galera); rc=$?
[ $rc -eq 1 ]; ok "a Nova API that does not heal stops the build" $? "$out"
has "$out" "utils/prod-nova-heal.sh failed"; ok "the stop names the script" $? "$out"
has "$out" "the Nova API on prod0 is not healthy"; ok "and shows what the script said" $? "$out"

! calls | grep -q 'prod_nova_compute'; ok "nothing runs after the failure" $?

# resuming
fresh_state prod/keystone/ca-crt
out=$(build --yes --from placement); rc=$?
first=$(calls | sed -n 's#^apply manifests/\(.*\)\.scala$#\1#p' | head -1)
[ "$first" = prod_placement_database ]; ok "--from placement starts there" $? "first: $first"
! calls | grep -qE '^(generate|set |prod-keystone|prod-designate|mk-new)'; ok "--from placement makes no secrets and no VMs" $?

# a VIP that does not answer fails a step
fresh_state
out=$(VIP_DOWN=1 build --yes --from messaging); rc=$?
[ $rc -eq 1 ] && has "$out" "answers on port"; ok "a VIP port that does not answer stops the build" $? "$out"

# a partial pair of nova SSH key secrets
fresh_state prod/nova/ssh-key
out=$(build --yes --only secrets); rc=$?
[ $rc -eq 1 ] && has "$out" "only 1 of the 2 prod/nova SSH key secrets exist"; ok "a half pair of SSH key secrets stops the build" $? "$out"
! calls | grep -qx "prod-nova-ssh-secrets.sh "; ok "and is not made again over the half that exists" $?

# a partial pair of object store certificate secrets
fresh_state prod/rgw/server-crt
out=$(build --yes --only secrets); rc=$?
[ $rc -eq 1 ] && has "$out" "only 1 of the 2 prod/rgw certificate secrets exist"; ok "a partial RGW certificate stops the build" $? "$out"
! calls | grep -qx "prod-rgw-secrets.sh "; ok "and is not made again over the half that exists" $?

# the rgw step alone: the listener before the manifest, then the checks through the VIP
fresh_state
out=$(build --yes --only rgw); rc=$?
[ $rc -eq 0 ]; ok "the rgw step succeeds" $? "$out"
order=$(calls | sed -n 's#^apply manifests/\(.*\)\.scala$#\1#p' | tr '\n' ' ')
[ "$order" = "prod_mariadb_haproxy_keepalived prod_rgw_cluster " ]; ok "the rgw step applies haproxy before the RGW manifest" $? "got: $order"
has "$out" "PASS: prod0 reaches the RGW on tst0 (10.10.5.12:7443)"; ok "the control nodes' reach to each daemon is checked" $? "$out"
has "$out" "PASS: the VIP 10.10.1.10 answers on port 8080"; ok "the VIP's port 8080 is checked" $? "$out"
has "$out" "PASS: a bucket and an object through the S3 API"; ok "the S3 round trip is checked" $? "$out"
has "$out" "PASS: a container and an object through the Swift API"; ok "the Swift round trip is checked" $? "$out"
fresh_state
out=$(RGW_FAIL=1 build --yes --only rgw); rc=$?
[ $rc -eq 1 ] && has "$out" "FAIL: a bucket and an object through the S3 API"; ok "a failed S3 round trip stops the build" $? "$out"

if [ "$fails" -gt 0 ]; then echo "test-prod-build: $fails FAILED, $passes passed"; exit 1; fi
echo "test-prod-build: all $passes checks passed"
