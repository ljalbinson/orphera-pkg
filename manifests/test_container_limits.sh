#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Lab test of the `containers` and `images` limits of a role (docs/RESOURCE-LIMITS-DESIGN.md, L4) on one node with
# podman, with whichever agent it runs (Go or Scala, 0.1.248 or later). access.yaml has the role `ctrlimitlab`:
# apply-containers on tst13, with the containers limited to ctrlim-* and the images to localhost/ctrlim-*. The test
# makes an operator certificate of that role (for the test, removed at the end), makes containers and image tags from an
# image the node already has (nothing is pulled), and asserts:
#   - the limited role removes the container ctrlim-one and the image tag localhost/ctrlim-tag:1, and they are gone;
#   - it is refused, in the agent's words, the container zzctrlim-other and the tag localhost/zzctrlim-other:1, and
#     both are still there;
#   - it is refused a pull of docker.io/library/zzctrlim-evil:1, and nothing is pulled;
#   - the default certificate (role admin, which has no limits) removes the container zzctrlim-other.
# What the agent says is captured and asserted: a refusal is not logged as an error. An allowed pull is covered by the
# Go and Scala unit tests: the lab test does not need a registry.
#
# The containers and tags are named ctrlim-* or zzctrlim-*; they are removed at the end, however the test ends.
#
# Settings, in the environment: CTRLIM_NODE (default tst13: the node `ctrlimitlab` is limited to in access.yaml; it
# needs podman and at least one image), CTRLIM_SSH_USER (localadmin).
#
# Run from scala0, in orphera-pkg:   manifests/test_container_limits.sh
# Exit code: 0 if every assertion passes, 1 otherwise.

set -uo pipefail

cd "$(dirname "$0")/.." || exit 1

NODE="${CTRLIM_NODE:-tst13}"
SSH_USER="${CTRLIM_SSH_USER:-localadmin}"
OPERATOR="ctrlimlab"

PASS=0
FAIL=0
LOG="/tmp/test_container_limits.$(date +%Y%m%d-%H%M%S).log"
exec > >(tee -a "$LOG") 2>&1

log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$1"; }

assert_equals() {
  local desc="$1" want="$2" got="$3" context="${4:-}"
  if [ "$want" = "$got" ]; then
    log "PASS: $desc"; PASS=$((PASS + 1))
  else
    log "FAIL: $desc (expected '$want', got '$got')"
    [ -n "$context" ] && printf '%s\n' "$context" | sed 's/^/    /'
    FAIL=$((FAIL + 1))
  fi
}

assert_contains() {
  local desc="$1" want="$2" got="$3"
  if grep -qF -- "$want" <<<"$got"; then
    log "PASS: $desc"; PASS=$((PASS + 1))
  else
    log "FAIL: $desc (no '$want' in the output)"
    printf '%s\n' "$got" | sed 's/^/    /'
    FAIL=$((FAIL + 1))
  fi
}

MANIFESTS="manifests/zz_ctrlim_container.scala manifests/zz_ctrlim_other.scala manifests/zz_ctrlim_tag.scala manifests/zz_ctrlim_othertag.scala manifests/zz_ctrlim_pull.scala manifests/zz_ctrlim_admin.scala"

# mk <object name> <resources>: a description for the node, in manifests/ (removed at the end)
mk() {
  cat > "manifests/zz_$1.scala" <<SCALA
import orphera.orchestrator.*

object zz_$1 extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List("$NODE")

  def describe(target: Node): List[ApplyResource] =
    $2
SCALA
}

as_limited() { ORPHERA_OPERATOR="$OPERATOR" orphera "$@" 2>&1; }
as_admin() { env -u ORPHERA_OPERATOR orphera "$@" 2>&1; }
# on_node <command>: the node's answer to a shell command, as the administrator
on_node() { as_admin run --nodes "$NODE" --quiet sh -c "$1" | grep -v '^exit=' | sed 's/^\[[a-z0-9]*\] //'; }
ctr_state() { on_node "podman container exists $1 && echo yes || echo no"; }
img_state() { on_node "podman image exists $1 && echo yes || echo no"; }

cleanup() {
  on_node "podman rm -f ctrlim-one zzctrlim-other >/dev/null 2>&1; podman rmi -f localhost/ctrlim-tag:1 localhost/zzctrlim-other:1 >/dev/null 2>&1; true" >/dev/null 2>&1
  # shellcheck disable=SC2086
  rm -f $MANIFESTS "certs/operators/$OPERATOR.crt" "certs/operators/$OPERATOR.key"
}
trap cleanup EXIT

finish() {
  log "passed: $PASS, failed: $FAIL"
  [ "$FAIL" -eq 0 ] || log "failures: grep -A15 FAIL $LOG"
  [ "$FAIL" -eq 0 ]
  exit $?
}

# ---- setup -------------------------------------------------------------------------------------------------------

log "the operator certificate ($OPERATOR, role ctrlimitlab, one day) and the policy on $NODE"
out=$(orphera issue-client-cert --operator "$OPERATOR" --role ctrlimitlab --days 1 2>&1) \
  || { log "FAIL: issue-client-cert"; printf '%s\n' "$out"; exit 1; }
out=$(orphera issue-policy --nodes "$NODE" --ssh-user "$SSH_USER" 2>&1) \
  || { log "FAIL: issue-policy on $NODE"; printf '%s\n' "$out"; exit 1; }
sleep 2
out=$(as_admin facts --nodes "$NODE") || { log "FAIL: facts on $NODE as admin"; printf '%s\n' "$out"; exit 1; }
agent=$(as_admin version --nodes "$NODE" | tr '\n' ' ')
log "the agent: $agent"
have=$(grep -o '\[[^]]*\] [0-9][0-9.]*' <<<"$agent" | head -1 | awk '{print $2}')
if [ -z "$have" ] || [ "$(printf '%s\n0.1.248\n' "$have" | sort -V | head -1)" != "0.1.248" ]; then
  log "FAIL: the agent on $NODE is '${have:-unknown}', not 0.1.248 or later: it has no container limits (orphera deploy-agent --nodes $NODE)"
  exit 1
fi
[ "$(on_node 'command -v podman >/dev/null && echo yes || echo no')" = "yes" ] \
  || { log "FAIL: $NODE has no podman (set CTRLIM_NODE, and the node of ctrlimitlab in access.yaml)"; exit 1; }
BASE=$(on_node "podman images --format '{{.Repository}}:{{.Tag}}' | grep -v '<none>' | head -1")
[ -n "$BASE" ] || { log "FAIL: $NODE has no image to make containers from (podman pull a small one there first)"; exit 1; }
log "the image the test containers and tags are made from: $BASE"
assert_equals "to start with, there is no ctrlim-one container" "no" "$(ctr_state ctrlim-one)"
assert_equals "and no localhost/ctrlim-tag:1 image" "no" "$(img_state localhost/ctrlim-tag:1)"
on_node "podman create --name ctrlim-one $BASE true >/dev/null && podman create --name zzctrlim-other $BASE true >/dev/null && podman tag $BASE localhost/ctrlim-tag:1 localhost/zzctrlim-other:1 && echo made" | grep -q made \
  || { log "FAIL: could not make the test containers and tags on $NODE"; exit 1; }

mk ctrlim_container 'absentContainerUnits(Nil, List("ctrlim-one"))'
mk ctrlim_other 'absentContainerUnits(Nil, List("zzctrlim-other"))'
mk ctrlim_tag 'List(absentContainerImage("remove the ctrlim tag", "localhost/ctrlim-tag:1"))'
mk ctrlim_othertag 'List(absentContainerImage("remove the other tag", "localhost/zzctrlim-other:1"))'
mk ctrlim_pull 'List(pullImages("pull", List("docker.io/library/zzctrlim-evil:1")))'
mk ctrlim_admin 'absentContainerUnits(Nil, List("zzctrlim-other"))'

# ---- allowed -----------------------------------------------------------------------------------------------------

log "a container named ctrlim-*, as the limited role"
out=$(as_limited apply manifests/zz_ctrlim_container.scala); rc=$?
assert_equals "removed" "0" "$rc" "$out"
assert_equals "the container is gone" "no" "$(ctr_state ctrlim-one)"

log "an image tag localhost/ctrlim-*, as the limited role"
out=$(as_limited apply manifests/zz_ctrlim_tag.scala); rc=$?
assert_equals "removed" "0" "$rc" "$out"
assert_equals "the tag is gone" "no" "$(img_state localhost/ctrlim-tag:1)"

# ---- refused -----------------------------------------------------------------------------------------------------

log "a container with another name"
out=$(as_limited apply manifests/zz_ctrlim_other.scala)
assert_contains "refused, naming the role and the limit" "role 'ctrlimitlab' may remove only the containers ctrlim-*; zzctrlim-other is not one of them" "$out"
assert_equals "the container is still there" "yes" "$(ctr_state zzctrlim-other)"

log "an image tag with another name"
out=$(as_limited apply manifests/zz_ctrlim_othertag.scala)
assert_contains "refused, naming the role and the limit" "role 'ctrlimitlab' may pull or remove only the images localhost/ctrlim-*; localhost/zzctrlim-other:1 is not one of them" "$out"
assert_equals "the tag is still there" "yes" "$(img_state localhost/zzctrlim-other:1)"

log "a pull of another image"
out=$(as_limited apply manifests/zz_ctrlim_pull.scala)
assert_contains "refused, naming the image" "docker.io/library/zzctrlim-evil:1 is not one of them" "$out"
assert_equals "nothing was pulled" "no" "$(img_state docker.io/library/zzctrlim-evil:1)"

# ---- the administrator -------------------------------------------------------------------------------------------

log "the default certificate (role admin, with no limits) removes the other container"
out=$(as_admin apply manifests/zz_ctrlim_admin.scala); rc=$?
assert_equals "a role with no limit lines is not limited" "0" "$rc" "$out"
assert_equals "the container is gone" "no" "$(ctr_state zzctrlim-other)"

# ---- end ---------------------------------------------------------------------------------------------------------

log "what is left of the test is removed (as the administrator)"
cleanup
assert_equals "the other tag is gone" "no" "$(img_state localhost/zzctrlim-other:1)"

finish
