#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Tests utils/prod-openrc.sh against a stand-in `orphera` (the two prod Keystone secrets) and a stand-in
# `openstack` client: the files it writes (mode, address from the site file, no password in the rc file, a valid
# CA), what sourcing the rc file sets and `deactivate-openstack` undoes, and the refusals (no client, a missing
# secret, a secret that is no certificate, a token request that fails). Every refusal is captured and asserted on.
# No cloud.
#
#   utils/test-prod-openrc.sh
# Exit code 1 if any check fails.
set -u
repo=$(cd "$(dirname "$0")/.." && pwd)
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
fails=0 passes=0
ok() { if [ "$2" -eq 0 ]; then passes=$((passes + 1)); [ -z "${CHECK_VERBOSE:-}" ] || echo "PASS: $1"; else fails=$((fails + 1)); echo "FAIL: $1 ${3:-}"; fi; }

# a throw-away CA, stored the way the secret store holds it: one line, literal \n
openssl req -x509 -newkey rsa:2048 -nodes -keyout "$T/ca.key" -out "$T/ca.pem" -subj "/CN=prod-test-ca" -days 2 >/dev/null 2>&1
CA_LINE=$(awk '{printf "%s\\n", $0}' "$T/ca.pem")

mkdir -p "$T/bin" "$T/venv/bin"
cat > "$T/bin/orphera" <<'STUB'
#!/usr/bin/env bash
# orphera secrets get <name>
[ "$1 $2" = "secrets get" ] || exit 1
case "$3" in
  prod/keystone/admin) [ -z "${STUB_NO_ADMIN:-}" ] && echo "s3cret-admin-pw" || exit 1 ;;
  prod/keystone/ca-crt) [ -z "${STUB_NO_CA:-}" ] || exit 1; printf '%s\n' "${STUB_CA:?}" ;;
  *) exit 1 ;;
esac
STUB
cat > "$T/venv/bin/openstack" <<'STUB'
#!/usr/bin/env bash
# only a token request, and only with the right environment
[ "$1 $2" = "token issue" ] || exit 2
[ -z "${STUB_TOKEN_FAILS:-}" ] || { echo "Failed to discover available identity versions" >&2; exit 1; }
[ "$OS_AUTH_URL" = "https://prod.ljalbinson.com:5000/v3" ] && [ "$OS_PASSWORD" = "s3cret-admin-pw" ] && [ -s "$OS_CACERT" ] && echo "project-id-1"
STUB
chmod +x "$T/bin/orphera" "$T/venv/bin/openstack"

run() { # run <extra env...>: the script, with the stand-ins; output and exit code
  env HOME="$T/home" VENV_DIR="$T/venv" PATH="$T/bin:$PATH" STUB_CA="$CA_LINE" "$@" "$repo/utils/prod-openrc.sh" 2>&1
}
mkdir -p "$T/home"
SITE_URL="https://$(sed -n 's/^PROD_VIP_NAME=//p' "$repo/config/prod-site.env"):$(sed -n 's/^PROD_PORT_KEYSTONE=//p' "$repo/config/prod-site.env")/v3"

out=$(run X=1); rc=$?
RC="$T/home/.config/openstack/prod-openrc.sh"; CA="$T/home/.config/openstack/prod-keystone-ca.crt"
[ "$rc" -eq 0 ] && [[ $out == *"the client can authenticate"* ]];                       ok "the script succeeds and proves a token" $? "$out"
[ "$(stat -c %a "$RC")" = 600 ] && [ "$(stat -c %a "$T/home/.config/openstack")" = 700 ]; ok "the rc file is 600 and its directory 700" $? "$(stat -c %a "$RC")"
grep -q "OS_AUTH_URL=\"$SITE_URL\"" "$RC";                                                ok "the address comes from the site file" $? "$(grep OS_AUTH_URL "$RC")"
! grep -q "s3cret-admin-pw" "$RC";                                                        ok "the password is not in the rc file" $? "$(cat "$RC")"
grep -q "orphera secrets get prod/keystone/admin" "$RC";                                  ok "the rc file reads the password from the secret store" $? "$(cat "$RC")"
openssl x509 -in "$CA" -noout -subject 2>&1 | grep -q prod-test-ca;                       ok "the CA file is the certificate from the secret" $? "$(cat "$CA")"

# what sourcing does, in a clean shell
res=$(env -i HOME="$T/home" PATH="/usr/bin:/bin:$T/bin" bash -c "before=\$PATH; . '$RC'; echo \"url=\$OS_AUTH_URL user=\$OS_USERNAME pw=\$OS_PASSWORD ca=\$OS_CACERT project=\$OS_PROJECT_NAME\"; echo \"path=\${PATH%%:*}\"; deactivate-openstack; echo \"after=\${OS_PASSWORD:-unset} \${OS_AUTH_URL:-unset} samepath=\$([ \"\$PATH\" = \"\$before\" ] && echo yes || echo no) fn=\$(type -t deactivate-openstack || echo gone)\"")
[[ $res == *"url=$SITE_URL user=admin pw=s3cret-admin-pw ca=$CA project=admin"* ]];       ok "sourcing sets the variables" $? "$res"
[[ $res == *"path=$T/venv/bin"* ]];                                                       ok "sourcing puts the client first on the PATH" $? "$res"
[[ $res == *"after=unset unset samepath=yes fn=gone"* ]];                                ok "deactivate-openstack undoes all of it" $? "$res"

# the refusals
rm -rf "$T/home"; mkdir -p "$T/home"
rm -rf "$T/home"; mkdir -p "$T/home"; out=$(run VENV_DIR="$T/nonesuch"); rc=$?
[ "$rc" -ne 0 ] && [[ $out == *"run utils/openstack-client-setup.sh first"* ]] && [ ! -e "$RC" ]; ok "no client: refused, nothing written" $? "$out"
rm -rf "$T/home"; mkdir -p "$T/home"; out=$(run STUB_NO_ADMIN=1); rc=$?
[ "$rc" -ne 0 ] && [[ $out == *"cannot read the secret prod/keystone/admin"* ]] && [ ! -e "$RC" ]; ok "no admin secret: refused, nothing written" $? "$out"
rm -rf "$T/home"; mkdir -p "$T/home"; out=$(run STUB_NO_CA=1); rc=$?
[ "$rc" -ne 0 ] && [[ $out == *"cannot read the secret prod/keystone/ca-crt"* ]] && [ ! -e "$RC" ]; ok "no CA secret: refused, nothing written" $? "$out"
rm -rf "$T/home"; mkdir -p "$T/home"; out=$(env HOME="$T/home" VENV_DIR="$T/venv" PATH="$T/bin:$PATH" STUB_CA='not a certificate' "$repo/utils/prod-openrc.sh" 2>&1); rc=$?
[ "$rc" -ne 0 ] && [[ $out == *"is not a certificate"* ]] && [ ! -e "$RC" ]; ok "a CA secret that is no certificate: refused, nothing written" $? "$out"
out=$(run STUB_TOKEN_FAILS=1); rc=$?
[ "$rc" -ne 0 ] && [[ $out == *"the token request failed"* && $out == *"Failed to discover"* ]]; ok "a failing token request is reported with the client's message" $? "$out"
out=$("$repo/utils/prod-openrc.sh" --nonesuch 2>&1); rc=$?
[ "$rc" -eq 2 ] && [[ $out == *"unknown option"* ]];                                      ok "an unknown option is refused" $? "$out"

if [ "$fails" -eq 0 ]; then echo "test-prod-openrc: all $passes checks passed"; else echo "test-prod-openrc: $fails failed, $passes passed"; exit 1; fi
