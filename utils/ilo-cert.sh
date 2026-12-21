#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Give an iLO an HTTPS certificate signed by the FreeIPA CA. Run it from scala0, in orphera-pkg, as the admin user.
#
# Usage:  utils/ilo-cert.sh ILO-NAME [--yes] [--dry-run] [--out-dir DIR] [--user NAME]
#
#   ILO-NAME   the iLO's full DNS name (ilo-gs1.ljalbinson.com). It must resolve from here, and the secret of
#              its Administrator password must exist (the name is the secret's name, as for utils/ilo.py)
#   --yes      do not ask before the certificate is installed (the iLO restarts its management processor)
#   --dry-run  show the steps, do nothing
#   --out-dir  where the request, the signed certificate and the CA certificate are kept (default ./ilo-certs)
#   --user     the iLO account (default Administrator, or ILO_USER)
#
# The steps:
#   1. utils/ilo.py csr: the iLO makes its own key and a signing request (the key never leaves the iLO)
#   2. on the FreeIPA server (IPA_SERVER, default ipa0): the host ILO-NAME is added to FreeIPA if it is not there
#      (--force: the iLO has no Kerberos keys, it only needs an entry to be the certificate's subject), and
#      `ipa cert-request --principal host/ILO-NAME` signs the request with the profile caIPAserviceCert.
#      FreeIPA keeps only the CN of the request and sets the rest of the subject itself.
#   3. utils/ilo.py install-cert: the signed certificate goes into the iLO
#   4. a check: utils/ilo.py status, this time verifying the certificate against the FreeIPA CA certificate
#
# The administrator's password is read from the secret ipa/admin (IPA_SECRET_PREFIX) and given to kinit on the
# FreeIPA server in a private credential cache that is destroyed at the end; the password is in the command line of
# that one `orphera run`, as in manifests/test_ipa.sh.
#
# Files in --out-dir: ILO-NAME.csr, ILO-NAME.pem (the certificate), ipa-ca.crt (the CA certificate, for ILO_CACERT or
# --cacert). Settings: config/ipa-site.env (IPA_SERVER, IPA_SECRET_PREFIX), the environment wins.
# Tests: utils/test-ilo-cert.sh
set -uo pipefail

log() { echo "ilo-cert: $*"; }
die() { echo "ilo-cert: $*" >&2; exit 1; }

NAME="" YES="" DRY="" OUT=./ilo-certs USER_OPT=()
while [ $# -gt 0 ]; do
  case "$1" in
    --yes) YES=--yes ;;
    --dry-run) DRY=1 ;;
    --out-dir) [ $# -ge 2 ] || die "--out-dir needs a directory"; OUT=$2; shift ;;
    --user) [ $# -ge 2 ] || die "--user needs a name"; USER_OPT=(--user "$2"); shift ;;
    -h|--help) sed -n '2,/^set -uo/p' "$0" | sed '$d'; exit 0 ;;
    -*) die "unknown option $1" ;;
    *) [ -z "$NAME" ] || die "one iLO at a time: $NAME and $1"; NAME=$1 ;;
  esac
  shift
done
[ -n "$NAME" ] || die "usage: utils/ilo-cert.sh ILO-NAME [--yes] [--dry-run] [--out-dir DIR]  (see --help)"
case "$NAME" in
  *[!A-Za-z0-9.-]*|.*|*.|-*) die "'$NAME' is not a DNS name (letters, digits, dots and hyphens)" ;;
  *.*) : ;;
  *) die "'$NAME' is not a full DNS name: FreeIPA only signs a request whose CN is the host's full name (ilo-gs1.example.com)" ;;
esac
case "$NAME" in *[!0-9.]*) : ;; *) die "'$NAME' is an address: use the iLO's DNS name" ;; esac

# settings from config/ipa-site.env; the environment wins
SITE="${IPA_SITE:-${ORPHERA_CONFIG_DIR:-config}/ipa-site.env}"
if [ -r "$SITE" ]; then
  while IFS='=' read -r k v; do
    case "$k" in ''|'#'*|*[!A-Z0-9_]*) continue ;; esac
    v="${v%\"}"; v="${v#\"}"
    [ -n "${!k:-}" ] || export "$k=$v"
  done < "$SITE"
fi
IPA_NODE="${IPA_SERVER:-ipa0}"
PREFIX="${IPA_SECRET_PREFIX:-ipa}"
ILO_PY="${ILO_CERT_ILO:-$(dirname "$0")/ilo.py}"
CSR="$OUT/$NAME.csr" PEM="$OUT/$NAME.pem" CA="$OUT/ipa-ca.crt"

if [ -n "$DRY" ]; then
  log "dry run for $NAME; nothing is done. The steps:"
  log "  1. $ILO_PY csr $NAME --out-dir $OUT --yes"
  log "  2. on $IPA_NODE: kinit admin (secret $PREFIX/admin); ipa host-add $NAME --force (if the host is not there);"
  log "     ipa cert-request --principal host/$NAME --profile-id caIPAserviceCert; the CA certificate /etc/ipa/ca.crt"
  log "  3. $ILO_PY install-cert $NAME --cert $PEM ${YES:-(asks first)}"
  log "  4. $ILO_PY status $NAME --cacert $CA"
  exit 0
fi

mkdir -p "$OUT" || die "cannot make $OUT"
log "1/4 $NAME makes its key and certificate request"
python3 "$ILO_PY" csr "$NAME" ${USER_OPT[@]+"${USER_OPT[@]}"} --out-dir "$OUT" --yes --insecure || die "the request was not made; nothing changed"
[ -s "$CSR" ] || die "no request in $CSR"

PW=$(orphera secrets get "$PREFIX/admin" 2>/dev/null) && [ -n "$PW" ] || die "the secret $PREFIX/admin is not in the secret store"
case "$PW$NAME" in *"'"*) die "a quote in the IPA password or the name: not supported" ;; esac

# the script that runs on the FreeIPA server; the markers let this script cut the certificates out of the output
REMOTE=$(cat <<SCRIPT
set -u
W=\$(mktemp -d); export KRB5CCNAME=\$W/cc
trap 'kdestroy -q >/dev/null 2>&1; rm -rf "\$W"' EXIT
cat > \$W/r.csr <<'CSR_END'
$(cat "$CSR")
CSR_END
echo '$PW' | kinit admin >/dev/null 2>&1 || { echo 'IPA-FAIL kinit admin was refused'; exit 1; }
ipa host-show $NAME >/dev/null 2>&1 || ipa host-add $NAME --force >/dev/null 2>\$W/e || { echo "IPA-FAIL host-add: \$(tr '\n' ' ' < \$W/e)"; exit 1; }
ipa cert-request \$W/r.csr --principal=host/$NAME --profile-id=caIPAserviceCert --certificate-out=\$W/c.pem >/dev/null 2>\$W/e || { echo "IPA-FAIL cert-request: \$(tr '\n' ' ' < \$W/e)"; exit 1; }
echo IPA-CERT-BEGIN; cat \$W/c.pem; echo IPA-CERT-END
echo IPA-CA-BEGIN; cat /etc/ipa/ca.crt; echo IPA-CA-END
SCRIPT
)

log "2/4 $IPA_NODE signs it (host/$NAME, profile caIPAserviceCert)"
out=$(orphera run sh -c "$REMOTE" --nodes "$IPA_NODE" --timeout 120 </dev/null 2>&1); rc=$?
out=$(printf '%s\n' "$out" | sed -E 's/^\[[^]]*\] //')   # orphera run puts [node] in front of each line
fail=$(printf '%s\n' "$out" | sed -n 's/^IPA-FAIL //p' | head -1)
[ -z "$fail" ] || die "FreeIPA refused: $fail"
part() { printf '%s\n' "$out" | sed -n "/^IPA-$1-BEGIN\$/,/^IPA-$1-END\$/p" | sed '1d;$d'; }
part CERT > "$PEM"; part CA > "$CA"
grep -q 'BEGIN CERTIFICATE' "$PEM" && grep -q 'BEGIN CERTIFICATE' "$CA" \
  || die "no certificate came back from $IPA_NODE (orphera run exit $rc): $(printf '%s\n' "$out" | tail -3 | tr '\n' ' ')"
log "signed: $PEM (issuer $(openssl x509 -in "$PEM" -noout -issuer 2>/dev/null | sed 's/^issuer= *//'))"

log "3/4 installing it in $NAME; the iLO restarts its management processor"
python3 "$ILO_PY" install-cert "$NAME" ${USER_OPT[@]+"${USER_OPT[@]}"} --cert "$PEM" --insecure ${YES:+"$YES"} || die "the certificate was not installed (it is in $PEM)"

log "4/4 checking that $NAME answers with a certificate the FreeIPA CA signed"
# The iLO's API shows the new certificate a little before its web server serves it, and the old one has a short
# key that OpenSSL refuses first ("key too weak"): try for up to two minutes.
verified=""
for _ in $(seq 1 "${ILO_CERT_TRIES:-12}"); do
  if res=$(python3 "$ILO_PY" status "$NAME" ${USER_OPT[@]+"${USER_OPT[@]}"} --cacert "$CA" 2>&1); then verified=1; echo "$res"; break; fi
  sleep "${ILO_CERT_SLEEP:-10}"
done
[ -n "$verified" ] || die "the iLO does not verify against $CA after two minutes: $res
ilo-cert: to look at what it serves: openssl s_client -connect $NAME:443 -CAfile $CA -verify_return_error </dev/null"
log "done. Use the CA certificate from now on: ILO_CACERT=$CA, or --cacert $CA, instead of --insecure"
