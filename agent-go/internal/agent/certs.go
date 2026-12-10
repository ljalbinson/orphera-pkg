// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"bytes"
	"context"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"errors"
	"fmt"
	"math/big"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"time"
)

// Keys, certificate authorities and certificates, made by the agent itself with
// Go's crypto: no openssl and no script on the node, and a private key never
// leaves it. Each `ensure` has a matching check (the read the orchestrator
// compares with) that says yes only when the files are as wanted; the same
// checks decide whether the ensure has anything to do. The same descriptions as
// the helpers x509Ca, x509Certificate, x509Request, x509Sign, certificateChain,
// trustedCa and serverCa of the apply DSL, which an agent without ApplyCerts
// still runs as scripts. Policy operation `apply-certs`.

// These are variables so that tests need not touch the machine's trust store.
var (
	trustAnchorsDeb  = "/usr/local/share/ca-certificates"
	trustAnchorsRpm  = "/etc/pki/ca-trust/source/anchors"
	debTrustTool     = func() bool { _, err := exec.LookPath("update-ca-certificates"); return err == nil }
	refreshTrust     = runTrustRefresh
	refreshTrustGone = runTrustRefreshFresh
	serverCaTimeout  = 10 * time.Second
	certNotBeforeLag = 5 * time.Minute
)

var (
	nameCN  = regexp.MustCompile(`^[A-Za-z0-9 ._-]+$`)
	nameDNS = regexp.MustCompile(`^[A-Za-z0-9*.-]+$`)
	nameCA  = regexp.MustCompile(`^[A-Za-z0-9._-]+$`)
	nameMod = regexp.MustCompile(`^0[0-7]{3}$`)
	nameHst = regexp.MustCompile(`^[A-Za-z0-9.-]+$`)
)

// ---- descriptions (plain values; the gRPC messages are mapped onto them) ----

type caSpec struct {
	Dir, CommonName string
	Days, KeyBits   int
}

type serverCertSpec struct {
	Key, Cert, CaCert, CaKey, CommonName string
	DNSNames, IPAddresses                []string
	Days, RenewDays, KeyBits             int
}

type requestSpec struct {
	Key, Csr, CommonName string
	KeyBits              int
	KeyMode, CsrMode     string
}

type signSpec struct {
	Csr, Cert, CaCert, CaKey, CaCopy string
	DNSNames, IPAddresses            []string
	Days, RenewDays                  int
	SubCa                            bool
	// ClientAuth: the certificate is also good for TLS clients (extended key usage serverAuth and clientAuth).
	ClientAuth bool
}

type chainSpec struct {
	Cert, Ca, Chain, Key, CaCopy, ChainMode string
}

type trustSpec struct {
	Ca, Name, AnchorsDeb, AnchorsRpm string
	// Absent: the file Name is not in the trust store (Ca is not used).
	Absent bool
}

type serverCaSpec struct {
	Host, CaFile, Hint, AnchorsDeb, AnchorsRpm string
	Port                                       int
	Trust                                      bool
}

// ---- validation ----

func needCleanPath(what, p string) error {
	if p == "" || !filepath.IsAbs(p) || filepath.Clean(p) != p || strings.ContainsRune(p, 0) {
		return fmt.Errorf("%s must be a clean absolute path: %q", what, p)
	}
	return nil
}

func needCN(what, s string) error {
	if !nameCN.MatchString(s) {
		return fmt.Errorf("%s: a common name of letters, digits, spaces and . _ - only: %q", what, s)
	}
	return nil
}

func needNames(what string, dns, ips []string) error {
	for _, d := range dns {
		if !nameDNS.MatchString(d) {
			return fmt.Errorf("%s: not a DNS name: %q", what, d)
		}
	}
	for _, i := range ips {
		if p := net.ParseIP(i); p == nil || p.To4() == nil {
			return fmt.Errorf("%s: not an IPv4 address: %q", what, i)
		}
	}
	return nil
}

func needKeyBits(what string, bits int) error {
	if bits != 2048 && bits != 3072 && bits != 4096 {
		return fmt.Errorf("%s: key bits must be 2048, 3072 or 4096, not %d", what, bits)
	}
	return nil
}

func needDays(what string, days, renew int) error {
	if days < 1 || days > 36500 || renew < 0 || renew >= days {
		return fmt.Errorf("%s: days %d and renew days %d are out of range", what, days, renew)
	}
	return nil
}

func needMode(what, mode string) error {
	if !nameMod.MatchString(mode) {
		return fmt.Errorf("%s: not a file mode: %q", what, mode)
	}
	return nil
}

func certFileMode(mode string, def os.FileMode) os.FileMode {
	if mode == "" {
		return def
	}
	var m uint32
	for _, c := range mode {
		m = m*8 + uint32(c-'0')
	}
	return os.FileMode(m)
}

// refuseProtected stops a write into the agent's own directory.
func refuseProtected(paths ...string) error {
	for _, p := range paths {
		if p == "" {
			continue // an optional path that is not given
		}
		if why := protectedRefusal(p); why != "" {
			return errors.New(why)
		}
	}
	return nil
}

func (c caSpec) validate() error {
	if err := needCleanPath("dir", c.Dir); err != nil {
		return err
	}
	if err := needCN("ensure CA", c.CommonName); err != nil {
		return err
	}
	if c.Days < 1 || c.Days > 36500 {
		return fmt.Errorf("ensure CA: days out of range: %d", c.Days)
	}
	if err := needKeyBits("ensure CA", c.KeyBits); err != nil {
		return err
	}
	return refuseProtected(filepath.Join(c.Dir, "ca.key"), filepath.Join(c.Dir, "ca.crt"))
}

func (s serverCertSpec) validate() error {
	for _, p := range []string{s.Key, s.Cert, s.CaCert, s.CaKey} {
		if err := needCleanPath("path", p); err != nil {
			return err
		}
	}
	if err := needCN("server certificate", s.CommonName); err != nil {
		return err
	}
	if len(s.DNSNames) == 0 && len(s.IPAddresses) == 0 {
		return errors.New("server certificate: at least one DNS name or IP address is needed")
	}
	if err := needNames("server certificate", s.DNSNames, s.IPAddresses); err != nil {
		return err
	}
	if s.Days > 3650 {
		return fmt.Errorf("server certificate: days out of range: %d", s.Days)
	}
	if err := needDays("server certificate", s.Days, s.RenewDays); err != nil {
		return err
	}
	if err := needKeyBits("server certificate", s.KeyBits); err != nil {
		return err
	}
	return refuseProtected(s.Key, s.Cert)
}

func (r requestSpec) validate() error {
	for _, p := range []string{r.Key, r.Csr} {
		if err := needCleanPath("path", p); err != nil {
			return err
		}
	}
	if err := needCN("certificate request", r.CommonName); err != nil {
		return err
	}
	if err := needKeyBits("certificate request", r.KeyBits); err != nil {
		return err
	}
	for _, m := range []string{r.KeyMode, r.CsrMode} {
		if m != "" {
			if err := needMode("certificate request", m); err != nil {
				return err
			}
		}
	}
	return refuseProtected(r.Key, r.Csr)
}

func (s signSpec) validate() error {
	paths := []string{s.Csr, s.Cert, s.CaCert, s.CaKey}
	if s.CaCopy != "" {
		paths = append(paths, s.CaCopy)
	}
	for _, p := range paths {
		if err := needCleanPath("path", p); err != nil {
			return err
		}
	}
	if err := needNames("sign request", s.DNSNames, s.IPAddresses); err != nil {
		return err
	}
	if !s.SubCa && len(s.DNSNames) == 0 && len(s.IPAddresses) == 0 {
		return errors.New("sign request: at least one DNS name or IP address, or a sub-CA")
	}
	if s.SubCa && (len(s.DNSNames) > 0 || len(s.IPAddresses) > 0) {
		return errors.New("sign request: a sub-CA certificate has no names")
	}
	if err := needDays("sign request", s.Days, s.RenewDays); err != nil {
		return err
	}
	return refuseProtected(s.Cert, s.CaCopy)
}

func (c chainSpec) validate() error {
	paths := []string{c.Cert, c.Ca, c.Chain}
	for _, p := range []string{c.Key, c.CaCopy} {
		if p != "" {
			paths = append(paths, p)
		}
	}
	for _, p := range paths {
		if err := needCleanPath("path", p); err != nil {
			return err
		}
	}
	if c.ChainMode != "" {
		if err := needMode("certificate chain", c.ChainMode); err != nil {
			return err
		}
	}
	return refuseProtected(c.Chain, c.CaCopy)
}

func (t trustSpec) validate() error {
	if t.Absent {
		if t.Ca != "" {
			if err := needCleanPath("ca", t.Ca); err != nil {
				return err
			}
		}
	} else if err := needCleanPath("ca", t.Ca); err != nil {
		return err
	}
	if !nameCA.MatchString(t.Name) {
		return fmt.Errorf("trust CA: not a plain file name: %q", t.Name)
	}
	for _, d := range []string{t.AnchorsDeb, t.AnchorsRpm} {
		if d != "" {
			if err := needCleanPath("trust anchors directory", d); err != nil {
				return err
			}
		}
	}
	return nil
}

func (f serverCaSpec) validate() error {
	if f.Host == "" || !nameHst.MatchString(f.Host) {
		return fmt.Errorf("server CA: not a host name: %q", f.Host)
	}
	if f.Port < 1 || f.Port > 65535 {
		return fmt.Errorf("server CA: not a port: %d", f.Port)
	}
	if err := needCleanPath("caFile", f.CaFile); err != nil {
		return err
	}
	for _, d := range []string{f.AnchorsDeb, f.AnchorsRpm} {
		if d != "" {
			if err := needCleanPath("trust anchors directory", d); err != nil {
				return err
			}
		}
	}
	return refuseProtected(f.CaFile)
}

// ---- files, keys and certificates ----

// writeFileAtomic puts data in path with mode, by way of a file in the same
// directory, so a reader never sees half of it.
func writeFileAtomic(path string, data []byte, mode os.FileMode) error {
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	f, err := os.CreateTemp(dir, ".orphera-cert-*")
	if err != nil {
		return err
	}
	name := f.Name()
	ok := false
	defer func() {
		if !ok {
			os.Remove(name)
		}
	}()
	if err := f.Chmod(mode); err != nil {
		f.Close()
		return err
	}
	if _, err := f.Write(data); err != nil {
		f.Close()
		return err
	}
	if err := f.Close(); err != nil {
		return err
	}
	if err := os.Rename(name, path); err != nil {
		return err
	}
	ok = true
	return nil
}

func firstPEM(data []byte, types ...string) (*pem.Block, error) {
	for {
		var b *pem.Block
		b, data = pem.Decode(data)
		if b == nil {
			return nil, errors.New("no PEM block")
		}
		for _, t := range types {
			if b.Type == t {
				return b, nil
			}
		}
	}
}

func readCert(path string) (*x509.Certificate, []byte, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, nil, err
	}
	b, err := firstPEM(data, "CERTIFICATE")
	if err != nil {
		return nil, nil, fmt.Errorf("%s: no certificate", path)
	}
	c, err := x509.ParseCertificate(b.Bytes)
	if err != nil {
		return nil, nil, fmt.Errorf("%s: %v", path, err)
	}
	return c, data, nil
}

func readKey(path string) (crypto.Signer, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	b, err := firstPEM(data, "PRIVATE KEY", "RSA PRIVATE KEY", "EC PRIVATE KEY")
	if err != nil {
		return nil, fmt.Errorf("%s: no private key", path)
	}
	switch b.Type {
	case "RSA PRIVATE KEY":
		k, err := x509.ParsePKCS1PrivateKey(b.Bytes)
		if err != nil {
			return nil, fmt.Errorf("%s: %v", path, err)
		}
		return k, nil
	case "EC PRIVATE KEY":
		k, err := x509.ParseECPrivateKey(b.Bytes)
		if err != nil {
			return nil, fmt.Errorf("%s: %v", path, err)
		}
		return k, nil
	}
	k, err := x509.ParsePKCS8PrivateKey(b.Bytes)
	if err != nil {
		return nil, fmt.Errorf("%s: %v", path, err)
	}
	s, ok := k.(crypto.Signer)
	if !ok {
		return nil, fmt.Errorf("%s: not a signing key", path)
	}
	return s, nil
}

func readRequest(path string) (*x509.CertificateRequest, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	b, err := firstPEM(data, "CERTIFICATE REQUEST", "NEW CERTIFICATE REQUEST")
	if err != nil {
		return nil, fmt.Errorf("%s: no certificate request", path)
	}
	r, err := x509.ParseCertificateRequest(b.Bytes)
	if err != nil {
		return nil, fmt.Errorf("%s: %v", path, err)
	}
	return r, nil
}

func newKey(bits int) (*rsa.PrivateKey, []byte, error) {
	k, err := rsa.GenerateKey(rand.Reader, bits)
	if err != nil {
		return nil, nil, err
	}
	der, err := x509.MarshalPKCS8PrivateKey(k)
	if err != nil {
		return nil, nil, err
	}
	return k, pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der}), nil
}

func certPEM(der []byte) []byte {
	return pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
}

func serial() (*big.Int, error) {
	return rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 127))
}

func samePublicKey(a, b crypto.PublicKey) bool {
	x, err1 := x509.MarshalPKIXPublicKey(a)
	y, err2 := x509.MarshalPKIXPublicKey(b)
	return err1 == nil && err2 == nil && bytes.Equal(x, y)
}

// verifies is nil when cert chains to ca (as `openssl verify -CAfile` asks: the
// signature, the dates and the CA's constraints, for any purpose).
func verifies(cert, ca *x509.Certificate) error {
	pool := x509.NewCertPool()
	pool.AddCert(ca)
	_, err := cert.Verify(x509.VerifyOptions{
		Roots:     pool,
		KeyUsages: []x509.ExtKeyUsage{x509.ExtKeyUsageAny},
	})
	return err
}

func missingNames(c *x509.Certificate, dns, ips []string) []string {
	var missing []string
	for _, d := range dns {
		found := false
		for _, have := range c.DNSNames {
			if have == d {
				found = true
			}
		}
		if !found {
			missing = append(missing, "DNS:"+d)
		}
	}
	for _, i := range ips {
		want := net.ParseIP(i)
		found := false
		for _, have := range c.IPAddresses {
			if want != nil && have.Equal(want) {
				found = true
			}
		}
		if !found {
			missing = append(missing, "IP:"+i)
		}
	}
	return missing
}

// expiresWithin is true when c is no longer good for the whole of d (the
// opposite of `openssl x509 -checkend`).
func expiresWithin(c *x509.Certificate, d time.Duration) bool {
	return !time.Now().Add(d).Before(c.NotAfter)
}

func parseIPs(ips []string) []net.IP {
	var out []net.IP
	for _, i := range ips {
		if p := net.ParseIP(i); p != nil {
			out = append(out, p.To4())
		}
	}
	return out
}

func serverTemplate(cn string, dns, ips []string, days int) (*x509.Certificate, error) {
	sn, err := serial()
	if err != nil {
		return nil, err
	}
	now := time.Now()
	return &x509.Certificate{
		SerialNumber:          sn,
		Subject:               pkix.Name{CommonName: cn},
		NotBefore:             now.Add(-certNotBeforeLag),
		NotAfter:              now.AddDate(0, 0, days),
		KeyUsage:              x509.KeyUsageDigitalSignature | x509.KeyUsageKeyEncipherment,
		ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		BasicConstraintsValid: true,
		DNSNames:              dns,
		IPAddresses:           parseIPs(ips),
	}, nil
}

// loadCa reads a CA's certificate and key and checks they belong together.
func loadCa(certPath, keyPath string) (*x509.Certificate, crypto.Signer, error) {
	cert, _, err := readCert(certPath)
	if err != nil {
		return nil, nil, fmt.Errorf("the CA certificate %s or its key %s is missing: %v", certPath, keyPath, err)
	}
	key, err := readKey(keyPath)
	if err != nil {
		return nil, nil, fmt.Errorf("the CA certificate %s or its key %s is missing: %v", certPath, keyPath, err)
	}
	if !samePublicKey(key.Public(), cert.PublicKey) {
		return nil, nil, fmt.Errorf("the CA key %s is not the key of %s", keyPath, certPath)
	}
	return cert, key, nil
}

// ---- x509Ca: ca.key and ca.crt in a directory ----

// checkCa is "yes" when both files are there, "no" with why when neither is, or
// when only one is (which an ensure refuses to touch).
func checkCa(c caSpec) (string, string) {
	_, errK := os.Stat(filepath.Join(c.Dir, "ca.key"))
	_, errC := os.Stat(filepath.Join(c.Dir, "ca.crt"))
	switch {
	case errK == nil && errC == nil:
		return "yes", ""
	case errK != nil && errC != nil:
		return "no", "no CA in " + c.Dir
	}
	return "no", fmt.Sprintf("only one of ca.key and ca.crt is in %s - restore the other, or remove this one and run again", c.Dir)
}

func ensureCa(c caSpec) error {
	if err := c.validate(); err != nil {
		return err
	}
	switch ok, why := checkCa(c); {
	case ok == "yes":
		return nil
	case strings.HasPrefix(why, "only one"):
		return errors.New(why)
	}
	key, keyPEM, err := newKey(c.KeyBits)
	if err != nil {
		return err
	}
	sn, err := serial()
	if err != nil {
		return err
	}
	now := time.Now()
	tmpl := &x509.Certificate{
		SerialNumber:          sn,
		Subject:               pkix.Name{CommonName: c.CommonName},
		NotBefore:             now.Add(-certNotBeforeLag),
		NotAfter:              now.AddDate(0, 0, c.Days),
		KeyUsage:              x509.KeyUsageCertSign | x509.KeyUsageCRLSign | x509.KeyUsageDigitalSignature,
		BasicConstraintsValid: true,
		IsCA:                  true,
		MaxPathLen:            -1,
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, key.Public(), key)
	if err != nil {
		return err
	}
	if err := writeFileAtomic(filepath.Join(c.Dir, "ca.key"), keyPEM, 0o600); err != nil {
		return err
	}
	return writeFileAtomic(filepath.Join(c.Dir, "ca.crt"), certPEM(der), 0o644)
}

// ---- x509Certificate: a key and a certificate signed by a CA on the node ----

func checkServerCert(s serverCertSpec) (bool, string) {
	if _, err := os.Stat(s.Key); err != nil {
		return false, "no key " + s.Key
	}
	cert, _, err := readCert(s.Cert)
	if err != nil {
		return false, "no certificate " + s.Cert
	}
	ca, _, err := readCert(s.CaCert)
	if err != nil {
		return false, "no CA certificate " + s.CaCert
	}
	if err := verifies(cert, ca); err != nil {
		return false, "it does not verify against the CA: " + err.Error()
	}
	key, err := readKey(s.Key)
	if err != nil || !samePublicKey(key.Public(), cert.PublicKey) {
		return false, "the certificate is not for the key"
	}
	if expiresWithin(cert, time.Duration(s.RenewDays)*24*time.Hour) {
		return false, "it expires within " + fmt.Sprint(s.RenewDays) + " days"
	}
	if m := missingNames(cert, s.DNSNames, s.IPAddresses); len(m) > 0 {
		return false, "it does not name " + strings.Join(m, ", ")
	}
	return true, ""
}

func ensureServerCert(s serverCertSpec) error {
	if err := s.validate(); err != nil {
		return err
	}
	if ok, _ := checkServerCert(s); ok {
		return nil
	}
	ca, caKey, err := loadCa(s.CaCert, s.CaKey)
	if err != nil {
		return err
	}
	key, keyPEM, err := newKey(s.KeyBits)
	if err != nil {
		return err
	}
	tmpl, err := serverTemplate(s.CommonName, s.DNSNames, s.IPAddresses, s.Days)
	if err != nil {
		return err
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, ca, key.Public(), caKey)
	if err != nil {
		return err
	}
	// Both files go in place together: the key first, then the certificate.
	if err := writeFileAtomic(s.Key, keyPEM, 0o600); err != nil {
		return err
	}
	return writeFileAtomic(s.Cert, certPEM(der), 0o644)
}

// ---- x509Request: a key kept for good and a request made from it ----

func checkRequest(r requestSpec) (bool, string) {
	key, err := readKey(r.Key)
	if err != nil {
		return false, "no key " + r.Key
	}
	req, err := readRequest(r.Csr)
	if err != nil {
		return false, "no request " + r.Csr
	}
	if err := req.CheckSignature(); err != nil {
		return false, "the request does not verify: " + err.Error()
	}
	if !samePublicKey(key.Public(), req.PublicKey) {
		return false, "the request is not for the key"
	}
	return true, ""
}

func ensureRequest(r requestSpec) error {
	if err := r.validate(); err != nil {
		return err
	}
	if ok, _ := checkRequest(r); ok {
		return nil
	}
	var key crypto.Signer
	if k, err := readKey(r.Key); err == nil {
		key = k
	} else if _, statErr := os.Stat(r.Key); statErr == nil {
		return fmt.Errorf("the key %s cannot be read: %v", r.Key, err)
	} else {
		k, keyPEM, err := newKey(r.KeyBits)
		if err != nil {
			return err
		}
		if err := writeFileAtomic(r.Key, keyPEM, 0o600); err != nil {
			return err
		}
		key = k
	}
	if err := os.Chmod(r.Key, certFileMode(r.KeyMode, 0o600)); err != nil {
		return err
	}
	der, err := x509.CreateCertificateRequest(rand.Reader, &x509.CertificateRequest{
		Subject: pkix.Name{CommonName: r.CommonName},
	}, key)
	if err != nil {
		return err
	}
	data := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE REQUEST", Bytes: der})
	return writeFileAtomic(r.Csr, data, certFileMode(r.CsrMode, 0o644))
}

// ---- x509Sign: a request signed with a CA on the node ----

// hasExtKeyUsage reports whether the certificate lists the extended key usage.
func hasExtKeyUsage(c *x509.Certificate, u x509.ExtKeyUsage) bool {
	for _, have := range c.ExtKeyUsage {
		if have == u {
			return true
		}
	}
	return false
}

func checkSigned(s signSpec) (bool, string) {
	cert, _, err := readCert(s.Cert)
	if err != nil {
		return false, "no certificate " + s.Cert
	}
	req, err := readRequest(s.Csr)
	if err != nil {
		return false, "no request " + s.Csr
	}
	if !samePublicKey(cert.PublicKey, req.PublicKey) {
		return false, "the certificate is not for the key in the request"
	}
	ca, caBytes, err := readCert(s.CaCert)
	if err != nil {
		return false, "no CA certificate " + s.CaCert
	}
	if err := verifies(cert, ca); err != nil {
		return false, "it does not verify against the CA: " + err.Error()
	}
	if expiresWithin(cert, time.Duration(s.RenewDays)*24*time.Hour) {
		return false, "it expires within " + fmt.Sprint(s.RenewDays) + " days"
	}
	if m := missingNames(cert, s.DNSNames, s.IPAddresses); len(m) > 0 {
		return false, "it does not name " + strings.Join(m, ", ")
	}
	if s.ClientAuth && !hasExtKeyUsage(cert, x509.ExtKeyUsageClientAuth) {
		return false, "it is not good for TLS clients (no clientAuth)"
	}
	if s.CaCopy != "" {
		have, err := os.ReadFile(s.CaCopy)
		if err != nil || !bytes.Equal(have, caBytes) {
			return false, "the copy of the CA certificate is not the CA certificate"
		}
	}
	return true, ""
}

func ensureSigned(s signSpec) error {
	if err := s.validate(); err != nil {
		return err
	}
	if ok, _ := checkSigned(s); ok {
		return nil
	}
	ca, caKey, err := loadCa(s.CaCert, s.CaKey)
	if err != nil {
		return err
	}
	req, err := readRequest(s.Csr)
	if err != nil {
		return err
	}
	if err := req.CheckSignature(); err != nil {
		return fmt.Errorf("the request %s does not verify: %v", s.Csr, err)
	}
	var tmpl *x509.Certificate
	if s.SubCa {
		sn, err := serial()
		if err != nil {
			return err
		}
		now := time.Now()
		tmpl = &x509.Certificate{
			SerialNumber:          sn,
			Subject:               req.Subject,
			NotBefore:             now.Add(-certNotBeforeLag),
			NotAfter:              now.AddDate(0, 0, s.Days),
			KeyUsage:              x509.KeyUsageCertSign | x509.KeyUsageCRLSign,
			BasicConstraintsValid: true,
			IsCA:                  true,
			MaxPathLen:            0,
			MaxPathLenZero:        true,
		}
	} else {
		tmpl, err = serverTemplate("", s.DNSNames, s.IPAddresses, s.Days)
		if err != nil {
			return err
		}
		tmpl.Subject = req.Subject
		if s.ClientAuth {
			tmpl.ExtKeyUsage = append(tmpl.ExtKeyUsage, x509.ExtKeyUsageClientAuth)
		}
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, ca, req.PublicKey, caKey)
	if err != nil {
		return err
	}
	signed, err := x509.ParseCertificate(der)
	if err != nil {
		return err
	}
	if err := verifies(signed, ca); err != nil {
		return fmt.Errorf("the new certificate does not verify: %v", err)
	}
	if err := writeFileAtomic(s.Cert, certPEM(der), 0o644); err != nil {
		return err
	}
	if s.CaCopy != "" {
		_, caBytes, err := readCert(s.CaCert)
		if err != nil {
			return err
		}
		return writeFileAtomic(s.CaCopy, caBytes, 0o644)
	}
	return nil
}

// ---- certificateChain: the certificate followed by the CA's ----

func checkChain(c chainSpec) (bool, string) {
	cert, certBytes, err := readCert(c.Cert)
	if err != nil {
		return false, "no certificate " + c.Cert
	}
	ca, caBytes, err := readCert(c.Ca)
	if err != nil {
		return false, "no CA certificate " + c.Ca
	}
	if c.Key != "" {
		key, err := readKey(c.Key)
		if err != nil || !samePublicKey(key.Public(), cert.PublicKey) {
			return false, "the certificate is not for the key " + c.Key
		}
	}
	if c.CaCopy != "" {
		have, err := os.ReadFile(c.CaCopy)
		if err != nil || !bytes.Equal(have, caBytes) {
			return false, "the copy of the CA certificate is not the CA certificate"
		}
	}
	if err := verifies(cert, ca); err != nil {
		return false, "it does not verify against the CA: " + err.Error()
	}
	have, err := os.ReadFile(c.Chain)
	if err != nil || !bytes.Equal(have, append(append([]byte{}, certBytes...), caBytes...)) {
		return false, "the chain is not the certificate followed by the CA certificate"
	}
	return true, ""
}

func ensureChain(c chainSpec) error {
	if err := c.validate(); err != nil {
		return err
	}
	if ok, _ := checkChain(c); ok {
		return nil
	}
	cert, certBytes, err := readCert(c.Cert)
	if err != nil {
		return err
	}
	ca, caBytes, err := readCert(c.Ca)
	if err != nil {
		return err
	}
	if c.Key != "" {
		key, err := readKey(c.Key)
		if err != nil {
			return err
		}
		if !samePublicKey(key.Public(), cert.PublicKey) {
			return fmt.Errorf("the certificate %s is not for the key %s", c.Cert, c.Key)
		}
	}
	if err := verifies(cert, ca); err != nil {
		return fmt.Errorf("the certificate %s does not verify against %s: %v", c.Cert, c.Ca, err)
	}
	if c.CaCopy != "" {
		if err := writeFileAtomic(c.CaCopy, caBytes, 0o644); err != nil {
			return err
		}
	}
	return writeFileAtomic(c.Chain, append(append([]byte{}, certBytes...), caBytes...), certFileMode(c.ChainMode, 0o644))
}

// ---- trustedCa and serverCa: the system's trust store ----

func trustTarget(deb bool, anchorsDeb, anchorsRpm, name string) string {
	if anchorsDeb == "" {
		anchorsDeb = trustAnchorsDeb
	}
	if anchorsRpm == "" {
		anchorsRpm = trustAnchorsRpm
	}
	if deb {
		return filepath.Join(anchorsDeb, name+".crt")
	}
	return filepath.Join(anchorsRpm, name+".crt")
}

func runTrustRefresh(deb bool) error { return runTrustTool(deb, false) }

// runTrustRefreshFresh rebuilds the store after a certificate was removed:
// update-ca-certificates keeps the links of a removed anchor unless --fresh.
func runTrustRefreshFresh(deb bool) error { return runTrustTool(deb, true) }

func runTrustTool(deb, fresh bool) error {
	prog := "update-ca-trust"
	var args []string
	if deb {
		prog = "update-ca-certificates"
		if fresh {
			args = []string{"--fresh"}
		}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	out, err := exec.CommandContext(ctx, prog, args...).CombinedOutput()
	if err != nil {
		return fmt.Errorf("%s: %v: %s", prog, err, strings.TrimSpace(string(out)))
	}
	return nil
}

func checkTrusted(t trustSpec) (bool, string) {
	if t.Absent {
		target := trustTarget(debTrustTool(), t.AnchorsDeb, t.AnchorsRpm, t.Name)
		if _, err := os.Stat(target); err == nil {
			return false, target + " is still in the trust store"
		}
		return true, ""
	}
	_, caBytes, err := readCert(t.Ca)
	if err != nil {
		return false, "no CA certificate " + t.Ca
	}
	target := trustTarget(debTrustTool(), t.AnchorsDeb, t.AnchorsRpm, t.Name)
	have, err := os.ReadFile(target)
	if err != nil || !bytes.Equal(have, caBytes) {
		return false, target + " is not the CA certificate"
	}
	return true, ""
}

func ensureTrusted(t trustSpec) error {
	if err := t.validate(); err != nil {
		return err
	}
	if ok, _ := checkTrusted(t); ok {
		return nil
	}
	if t.Absent {
		deb := debTrustTool()
		target := trustTarget(deb, t.AnchorsDeb, t.AnchorsRpm, t.Name)
		if err := os.Remove(target); err != nil && !os.IsNotExist(err) {
			return err
		}
		return refreshTrustGone(deb)
	}
	_, caBytes, err := readCert(t.Ca)
	if err != nil {
		return err
	}
	deb := debTrustTool()
	target := trustTarget(deb, t.AnchorsDeb, t.AnchorsRpm, t.Name)
	if err := writeFileAtomic(target, caBytes, 0o644); err != nil {
		return err
	}
	return refreshTrust(deb)
}

// presentedChain is what the server presents when asked in TLS for `host`,
// leaf first, as it sent it (nothing is verified: the last certificate is
// trusted on first use, and checked against the leaf below).
func presentedChain(host string, port int) ([]*x509.Certificate, error) {
	d := &net.Dialer{Timeout: serverCaTimeout}
	conn, err := tls.DialWithDialer(d, "tcp", net.JoinHostPort(host, fmt.Sprint(port)), &tls.Config{
		ServerName:         host,
		InsecureSkipVerify: true, //nolint:gosec // see the comment: the CA is taken on first use
		MinVersion:         tls.VersionTLS12,
	})
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	return conn.ConnectionState().PeerCertificates, nil
}

func checkServerCa(f serverCaSpec) (bool, string) {
	chain, err := presentedChain(f.Host, f.Port)
	if err != nil {
		return false, fmt.Sprintf("%s:%d: %v", f.Host, f.Port, err)
	}
	if len(chain) < 2 {
		return false, fmt.Sprintf("%s:%d presented %d certificate(s); expected leaf + CA", f.Host, f.Port, len(chain))
	}
	last := chain[len(chain)-1]
	have, _, err := readCert(f.CaFile)
	if err != nil || !bytes.Equal(have.Raw, last.Raw) {
		return false, f.CaFile + " is not the CA the server presents"
	}
	if f.Trust {
		target := trustTarget(debTrustTool(), f.AnchorsDeb, f.AnchorsRpm, "orphera-test-ca")
		data, err := os.ReadFile(target)
		if err != nil || !bytes.Equal(data, certPEM(last.Raw)) {
			return false, target + " is not the CA the server presents"
		}
	}
	return true, ""
}

func ensureServerCa(f serverCaSpec) error {
	if err := f.validate(); err != nil {
		return err
	}
	if ok, _ := checkServerCa(f); ok {
		return nil
	}
	chain, err := presentedChain(f.Host, f.Port)
	if err != nil {
		return fmt.Errorf("%s:%d: %v", f.Host, f.Port, err)
	}
	more := ""
	if f.Hint != "" {
		more = " - " + f.Hint
	}
	if len(chain) < 2 {
		return fmt.Errorf("%s:%d presented %d certificate(s); expected leaf + CA%s", f.Host, f.Port, len(chain), more)
	}
	leaf, last := chain[0], chain[len(chain)-1]
	pool := x509.NewCertPool()
	pool.AddCert(last)
	inter := x509.NewCertPool()
	for _, c := range chain[1 : len(chain)-1] {
		inter.AddCert(c)
	}
	if _, err := leaf.Verify(x509.VerifyOptions{Roots: pool, Intermediates: inter, KeyUsages: []x509.ExtKeyUsage{x509.ExtKeyUsageAny}}); err != nil {
		return fmt.Errorf("the last certificate does not verify the server's: %v", err)
	}
	if !bytes.Equal(last.RawSubject, last.RawIssuer) {
		return fmt.Errorf("last certificate is not self-signed: %s / %s", last.Subject, last.Issuer)
	}
	pemBytes := certPEM(last.Raw)
	if err := writeFileAtomic(f.CaFile, pemBytes, 0o644); err != nil {
		return err
	}
	if f.Trust {
		deb := debTrustTool()
		target := trustTarget(deb, f.AnchorsDeb, f.AnchorsRpm, "orphera-test-ca")
		if err := writeFileAtomic(target, pemBytes, 0o644); err != nil {
			return err
		}
		return refreshTrust(deb)
	}
	return nil
}
