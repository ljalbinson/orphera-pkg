#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Tests utils/prod-nova-ssh-secrets.sh with a stand-in `orphera` that keeps the secrets in a directory: the pair
# is made once, what is stored turns back into a working private key that matches the stored public key (the
# way manifests/prod_nova_compute.scala reads it), a second run changes nothing, and a half pair stops the run
# without making a new one. Needs ssh-keygen. No lab.
#
#   utils/test-prod-nova-ssh-secrets.sh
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

mkdir -p "$T/bin" "$T/store"
cat > "$T/bin/orphera" <<'STUB'
#!/usr/bin/env bash
# secrets list | secrets set <name> (one line from stdin)
[ "$1" = secrets ] || exit 2
case "$2" in
  list) ls "$STORE" | tr '#' '/' ;;
  set) head -n 1 > "$STORE/$(echo "$3" | tr / '#')" ;;
  *) exit 2 ;;
esac
STUB
chmod +x "$T/bin/orphera"
export STORE="$T/store" PATH="$T/bin:$PATH"
script="$repo/utils/prod-nova-ssh-secrets.sh"
get() { cat "$STORE/$(echo "$1" | tr / '#')"; }

out=$("$script" 2>&1); rc=$?
[ $rc -eq 0 ]; ok "the first run succeeds" $? "$out"
[ -f "$STORE/prod#nova#ssh-key" ] && [ -f "$STORE/prod#nova#ssh-pub" ]; ok "both secrets are stored" $?
[ "$(grep -c '' "$STORE/prod#nova#ssh-key")" -eq 1 ]; ok "the private key is stored as one line" $?
[ "$(wc -l < "$STORE/prod#nova#ssh-pub")" -eq 1 ] && get prod/nova/ssh-pub | grep -q '^ssh-ed25519 '; ok "the public key is one ssh-ed25519 line" $?

# what the manifest does: a literal \n back into a newline; the text must start and end as a private key does
key="$T/key"
get prod/nova/ssh-key | sed 's/\\n/\n/g' > "$key"; chmod 600 "$key"
head -1 "$key" | grep -qx -- '-----BEGIN OPENSSH PRIVATE KEY-----'; ok "the restored key starts as an OpenSSH private key" $?
tail -1 "$key" | grep -qx -- '-----END OPENSSH PRIVATE KEY-----'; ok "the restored key ends with its END line and a newline" $?
[ "$(tail -c 1 "$key" | od -An -tx1 | tr -d ' ')" = 0a ]; ok "the restored key ends with a newline" $?
derived=$(ssh-keygen -y -f "$key" 2>&1)
[ "$(cut -d' ' -f1,2 <<<"$derived")" = "$(get prod/nova/ssh-pub | cut -d' ' -f1,2)" ]; ok "the restored private key matches the stored public key" $? "$derived"
ssh-keygen -y -P wrong -f "$key" >/dev/null 2>&1; ok "the key has no passphrase" $?

# a second run changes nothing
before=$(cat "$STORE"/* | sha256sum)
out=$("$script" 2>&1); rc=$?
[ $rc -eq 0 ] && has "$out" "exist"; ok "a second run says the pair exists" $? "$out"
[ "$before" = "$(cat "$STORE"/* | sha256sum)" ]; ok "and leaves the stored pair as it was" $?

# a half pair: stop, change nothing
rm "$STORE/prod#nova#ssh-pub"
before=$(cat "$STORE"/* | sha256sum)
out=$("$script" 2>&1); rc=$?
[ $rc -eq 1 ] && has "$out" "only one of prod/nova/ssh-key and prod/nova/ssh-pub exists"; ok "a half pair stops the run" $? "$out"
[ "$before" = "$(cat "$STORE"/* | sha256sum)" ] && [ ! -f "$STORE/prod#nova#ssh-pub" ]; ok "and no new pair is made over it" $?

if [ "$fails" -gt 0 ]; then echo "test-prod-nova-ssh-secrets: $fails FAILED, $passes passed"; exit 1; fi
echo "test-prod-nova-ssh-secrets: all $passes checks passed"
