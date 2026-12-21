#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Tests utils/ilo-cert.sh against stand-ins for utils/ilo.py and `orphera` (no iLO, no FreeIPA): the steps come in
# the right order, the request is signed on the FreeIPA server with the host principal and the service profile, the
# certificate and the CA certificate land in --out-dir, the iLO gets the first certificate only after FreeIPA has
# signed, and every failure (a short name, a refusal by FreeIPA, no secret, no certificate back) stops before the
# iLO is touched. The failures are provoked, captured and asserted here.
#
#   utils/test-ilo-cert.sh
# Exit code 1 if any check fails.
set -u
repo=$(cd "$(dirname "$0")/.." && pwd)
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
fails=0 passes=0
ok() { if [ "$2" -eq 0 ]; then passes=$((passes + 1)); [ -z "${CHECK_VERBOSE:-}" ] || echo "PASS: $1"; else fails=$((fails + 1)); echo "FAIL: $1 ${3:-}"; fi; }

mkdir -p "$T/bin" "$T/cfg"
export ILO_CERT_SLEEP=0 ILO_CERT_TRIES=4
export CALLS="$T/calls" ORPHERA_CONFIG_DIR="$T/cfg" IPA_SITE="$T/cfg/none.env"

# stand-in for utils/ilo.py: csr writes a request, the others log
cat > "$T/ilo.py" <<'STUB'
#!/usr/bin/env python3
import os, sys
a = sys.argv[1:]
open(os.environ["CALLS"], "a").write("ilo.py " + " ".join(a) + "\n")
if a[0] == "csr":
    if os.environ.get("ILO_FAIL") == "csr":
        sys.stderr.write("stand-in: the iLO refused\n"); sys.exit(1)
    out = a[a.index("--out-dir") + 1]
    open(os.path.join(out, a[1] + ".csr"), "w").write("-----BEGIN CERTIFICATE REQUEST-----\nREQ\n-----END CERTIFICATE REQUEST-----\n")
if a[0] == "install-cert":
    print(a[1] + ": certificate sent")
if a[0] == "status":
    n = os.environ.get("STATUS_FAILS")
    if n:
        f = os.environ["CALLS"] + ".n"
        k = int(open(f).read()) if os.path.exists(f) else 0
        open(f, "w").write(str(k + 1))
        if k < int(n):
            sys.stderr.write("FAIL  stand-in: EE certificate key too weak\n"); sys.exit(1)
    print(a[1] + ": On")
STUB
# stand-in for orphera: secrets get, and run (the script it is given is kept and its markers are played back)
cat > "$T/bin/orphera" <<'STUB'
#!/usr/bin/env bash
case "$1" in
  secrets) echo "orphera $*" >> "$CALLS"; [ "${NO_SECRET:-}" != 1 ] || exit 1; echo "pa55word" ;;
  run)
    echo "orphera run --nodes $6" >> "$CALLS"; printf "%s" "$4" > "$SCRIPT_SEEN"
    case "${IPA:-ok}" in
      ok) printf '[ipa0] IPA-CERT-BEGIN\n[ipa0] -----BEGIN CERTIFICATE-----\n[ipa0] SIGNED\n[ipa0] -----END CERTIFICATE-----\n[ipa0] IPA-CERT-END\n[ipa0] IPA-CA-BEGIN\n[ipa0] -----BEGIN CERTIFICATE-----\n[ipa0] CACERT\n[ipa0] -----END CERTIFICATE-----\n[ipa0] IPA-CA-END\n' ;;
      refuse) echo "[ipa0] IPA-FAIL cert-request: ipa: ERROR: Insufficient access: the CN does not match" ;;
      nothing) echo "[ipa0] something else" ; exit 1 ;;
    esac ;;
esac
STUB
chmod +x "$T/bin/orphera" "$T/ilo.py"
export SCRIPT_SEEN="$T/script"
run() { : > "$CALLS"; rm -f "$CALLS.n"; rm -rf "$T/out"; PATH="$T/bin:$PATH" ILO_CERT_ILO="$T/ilo.py" "$repo/utils/ilo-cert.sh" "$@" 2>&1; }

out=$(run ilo-gs1.example.com --dry-run --out-dir "$T/out"); rc=$?
[ "$rc" -eq 0 ] && [ ! -s "$CALLS" ] && [ ! -e "$T/out" ]; ok "--dry-run lists the steps and does nothing" $? "$out"
[[ $out == *"1. "*"csr ilo-gs1.example.com"*"4. "*"status ilo-gs1.example.com --cacert"* ]]; ok "the dry run names the four steps" $? "$out"

out=$(run ilo-gs1.example.com --yes --out-dir "$T/out"); rc=$?
[ "$rc" -eq 0 ]; ok "the whole run succeeds" $? "$out"
order=$(awk '{print $1 ($1=="ilo.py" ? "-" $2 : "")}' "$CALLS" | tr '\n' ' ')
[ "$order" = "ilo.py-csr orphera orphera ilo.py-install-cert ilo.py-status " ]; ok "order: csr, secret, signing on FreeIPA, install, check" $? "$order"
grep -q "^orphera run --nodes ipa0$" "$CALLS"; ok "the signing runs on ipa0 (the IPA server of the settings)" $? "$(cat "$CALLS")"
grep -q "orphera secrets get ipa/admin" "$CALLS"; ok "the administrator password comes from the secret ipa/admin" $? "$(cat "$CALLS")"
s=$(cat "$SCRIPT_SEEN")
[[ $s == *"ipa cert-request"*"--principal=host/ilo-gs1.example.com"*"--profile-id=caIPAserviceCert"* ]]; ok "the script signs with principal host/<name> and profile caIPAserviceCert" $? "$s"
[[ $s == *"ipa host-add ilo-gs1.example.com --force"* ]]; ok "the script adds the host to FreeIPA when it is missing" $? "$s"
[[ $s == *"REQ"* && $s == *"kinit admin"* && $s == *"kdestroy"* ]]; ok "the script carries the request, gets a ticket and destroys it" $? "$s"
[[ $out != *pa55word* ]]; ok "the password is not in the script's own output" $? "$out"
grep -q "SIGNED" "$T/out/ilo-gs1.example.com.pem" && ! grep -q "ipa0\]" "$T/out/ilo-gs1.example.com.pem"; ok "the signed certificate is in <name>.pem, without the [node] prefix" $? "$(cat "$T/out/"*.pem 2>&1)"
grep -q "CACERT" "$T/out/ipa-ca.crt"; ok "the CA certificate is in ipa-ca.crt" $? ""
grep -q "^ilo.py install-cert ilo-gs1.example.com .*--cert $T/out/ilo-gs1.example.com.pem .*--insecure --yes$" "$CALLS"; ok "install-cert gets the signed file and --yes (the old certificate is self-signed: --insecure)" $? "$(cat "$CALLS")"
grep -q "^ilo.py status ilo-gs1.example.com --cacert $T/out/ipa-ca.crt$" "$CALLS"; ok "the check verifies against the FreeIPA CA certificate" $? "$(cat "$CALLS")"

out=$(run ilo-gs1.example.com --out-dir "$T/out"); rc=$?
grep -q "^ilo.py install-cert .*--insecure$" "$CALLS"; ok "without --yes install-cert is called without it (the iLO script asks)" $? "$(cat "$CALLS")"
out=$(run ilo-gs1.example.com --yes --user admin2 --out-dir "$T/out")
grep -q "^ilo.py csr ilo-gs1.example.com --user admin2 " "$CALLS" && grep -q "^ilo.py install-cert ilo-gs1.example.com --user admin2 " "$CALLS"; ok "--user goes to every ilo.py call" $? "$(cat "$CALLS")"

out=$(STATUS_FAILS=2 run ilo-gs1.example.com --yes --out-dir "$T/out"); rc=$?
[ "$rc" -eq 0 ] && [ "$(grep -c '^ilo.py status' "$CALLS")" -eq 3 ]; ok "the check is retried while the iLO still serves its old certificate (two failures, then ok)" $? "$out"
out=$(STATUS_FAILS=99 run ilo-gs1.example.com --yes --out-dir "$T/out"); rc=$?
[ "$rc" -eq 1 ] && [ "$(grep -c '^ilo.py status' "$CALLS")" -eq 4 ] && [[ $out == *"does not verify"*"key too weak"*"s_client"* ]]; ok "a check that never passes fails after the tries, with the last message and the s_client command" $? "$out"

# failures: each stops before the iLO is touched, and says why
out=$(run ilo-gs1 --yes --out-dir "$T/out"); rc=$?
[ "$rc" -eq 1 ] && [ ! -s "$CALLS" ] && [[ $out == *"not a full DNS name"* ]]; ok "a short name is refused before anything runs" $? "$out"
out=$(run 10.1.2.3 --yes --out-dir "$T/out"); rc=$?
[ "$rc" -eq 1 ] && [ ! -s "$CALLS" ] && [[ $out == *"is an address"* ]]; ok "an address is refused: the certificate needs the DNS name" $? "$out"
out=$(run "bad name.example.com" --yes --out-dir "$T/out"); rc=$?
[ "$rc" -eq 1 ] && [ ! -s "$CALLS" ]; ok "a name with a space is refused" $? "$out"
out=$(ILO_FAIL=csr run ilo-gs1.example.com --yes --out-dir "$T/out"); rc=$?
[ "$rc" -eq 1 ] && ! grep -q "orphera\|install-cert" "$CALLS" && [[ $out == *"nothing changed"* ]]; ok "no request from the iLO: FreeIPA is not asked, nothing is installed" $? "$out $(cat "$CALLS")"
out=$(NO_SECRET=1 run ilo-gs1.example.com --yes --out-dir "$T/out"); rc=$?
[ "$rc" -eq 1 ] && ! grep -q "orphera run\|install-cert" "$CALLS" && [[ $out == *"secret ipa/admin"* ]]; ok "no ipa/admin secret: stops, naming it" $? "$out"
out=$(IPA=refuse run ilo-gs1.example.com --yes --out-dir "$T/out"); rc=$?
[ "$rc" -eq 1 ] && ! grep -q "install-cert" "$CALLS" && [[ $out == *"FreeIPA refused: cert-request: ipa: ERROR: Insufficient access"* ]]; ok "FreeIPA refuses: its message is shown and the iLO is not touched" $? "$out"
out=$(IPA=nothing run ilo-gs1.example.com --yes --out-dir "$T/out"); rc=$?
[ "$rc" -eq 1 ] && ! grep -q "install-cert" "$CALLS" && [[ $out == *"no certificate came back"* ]]; ok "no certificate in the answer: the iLO is not touched" $? "$out"
out=$(run ilo-gs1.example.com --bogus); rc=$?
[ "$rc" -eq 1 ] && [[ $out == *"unknown option"* ]]; ok "an unknown option is refused" $? "$out"
out=$(run a.example.com b.example.com); rc=$?
[ "$rc" -eq 1 ] && [[ $out == *"one iLO at a time"* ]]; ok "two iLOs in one call are refused" $? "$out"
out=$("$repo/utils/ilo-cert.sh" --help); rc=$?
[ "$rc" -eq 0 ] && [[ $out == *"Usage:"* && $out != *"set -uo"* ]]; ok "--help prints the header" $? "$out"

echo "$passes passed, $fails failed"
[ "$fails" -eq 0 ]
