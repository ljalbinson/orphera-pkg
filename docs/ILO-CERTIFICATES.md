# iLO certificates from FreeIPA

An iLO answers HTTPS with a self-signed certificate until a real one is installed, so every tool has to use
`--insecure`. This page replaces that certificate with one signed by the FreeIPA CA, so `utils/ilo.py` can verify the
iLO (`--cacert`, or `ILO_CACERT`) and a browser that trusts the FreeIPA CA shows no warning.

Written for iLO 4, firmware 2.82 or later (it has Redfish and the `HttpsCert` resource). The steps use the iLO's API;
the web page (Administration, Security, SSL Certificate, Customize Certificate) does the same by hand.

## What has to exist first

- The iLO has a full DNS name that resolves from scala0 (`ilo-gs1.ljalbinson.com`). FreeIPA only signs a request
  whose CN is the host's full name, so an address or a short name cannot be used. Add the record to the FreeIPA zone if
  it is not there: `ipa dnsrecord-add ljalbinson.com ilo-gs1 --a-rec 10.10.x.y` (as the administrator on ipa0).
- The secret of the iLO's Administrator password, named as the iLO is named on the command line, as for every other
  `ilo.py` action: `echo 'the password' | orphera secrets set ilo-gs1.ljalbinson.com`.
- The secret `ipa/admin` (it exists: the IPA manifests made it).

## The one-command run

From scala0, in `~/orphera-pkg`, as `localadmin`:

    utils/ilo-cert.sh ilo-gs1.ljalbinson.com --dry-run     # the steps, nothing done
    utils/ilo-cert.sh ilo-gs1.ljalbinson.com               # asks "type yes" before the install

It does four things and says which it is on:

1. `ilo.py csr`: the iLO makes its own private key (it never leaves the iLO) and a signing request. Key generation
   takes from a few seconds to a few minutes.
2. On ipa0: the host is added to FreeIPA if it is not there (`ipa host-add --force`; the iLO has no Kerberos keys, the
   entry is only the certificate's subject), then `ipa cert-request --principal host/<name> --profile-id
   caIPAserviceCert` signs the request. FreeIPA keeps the CN of the request and sets the rest of the subject itself;
   the DNS name goes into the subject alternative name.
3. `ilo.py install-cert`: the signed certificate goes into the iLO. **The iLO restarts its management processor**: its web
   page, its virtual console and `ilo.py` do not answer for about a minute. The server (the operating system) is not
   touched.
4. `ilo.py status --cacert ipa-ca.crt`: the check, this time verifying the certificate against the FreeIPA CA.

The files stay in `./ilo-certs/`: `<name>.csr`, `<name>.pem`, `ipa-ca.crt`. Use the CA certificate from now on:

    ILO_CACERT=ilo-certs/ipa-ca.crt utils/ilo.py status ilo-gs1.ljalbinson.com

`--yes` skips the question before the install. One iLO per run.

## The steps by hand

    utils/ilo.py cert ilo-gs1.ljalbinson.com --insecure                 # what it has now
    utils/ilo.py csr ilo-gs1.ljalbinson.com --insecure --out-dir /tmp   # /tmp/ilo-gs1.ljalbinson.com.csr
    # on ipa0, as the administrator (kinit admin), with the request copied there:
    ipa host-add ilo-gs1.ljalbinson.com --force
    ipa cert-request ilo-gs1.ljalbinson.com.csr --principal host/ilo-gs1.ljalbinson.com \
        --profile-id caIPAserviceCert --certificate-out ilo-gs1.pem
    # copy ilo-gs1.pem and /etc/ipa/ca.crt back to scala0, then:
    utils/ilo.py install-cert ilo-gs1.ljalbinson.com --cert ilo-gs1.pem --insecure
    utils/ilo.py status ilo-gs1.ljalbinson.com --cacert ca.crt

`install-cert` imports the first certificate in the file only (the iLO's own), so a file that also holds the chain is
fine.

## Renewal

A FreeIPA service certificate is valid for two years by default (`ipa cert-show` on the number shows the dates).
Run `utils/ilo-cert.sh` again before it ends: it makes a new key and request and replaces the certificate. FreeIPA
already has the host entry and just signs again.

## When something fails

| Message | Cause and fix |
|---|---|
| `the request needs the iLO's full DNS name` / `not a full DNS name` | Give the name, not an address or a short name (`ilo-gs1.ljalbinson.com`). |
| `this iLO has no HttpsCert resource` | Firmware without the API. Use the iLO's web page: make the request there, sign it on ipa0 as above, paste the certificate in. |
| `no certificate request after N s` | The iLO is still generating the key. Run `ilo.py cert` and try again with `--timeout 600`. |
| `FreeIPA refused: cert-request: ... Insufficient access` | The CN of the request is not the host's name, or the host has a CA ACL that excludes the profile. Check `ipa host-show <name>` and `ipa caacl-find`. |
| `FreeIPA refused: kinit admin was refused` | The secret `ipa/admin` does not hold the administrator's current password. |
| `the iLO does not verify against ipa-ca.crt` | The script already tried for two minutes. `certificate is not trusted (EE certificate key too weak)` means the iLO still serves its old self-signed certificate (1024-bit key); wait and run `ilo.py status <name> --cacert ilo-certs/ipa-ca.crt`. Otherwise the name does not resolve to this iLO, or `openssl s_client -connect <name>:443 -CAfile ilo-certs/ipa-ca.crt` shows where verification stops. |

Not tested on a real iLO yet: the tests run against a mock of the `HttpsCert` resource written from HPE's API description.
Run `utils/ilo-cert.sh <name> --dry-run` first, then the real run on one iLO that is not in use.
