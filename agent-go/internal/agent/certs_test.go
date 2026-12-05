// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"crypto/tls"
	"net"
	"os"
	"path/filepath"
	"testing"
)

func TestCertFlow(t *testing.T) {
	d := t.TempDir()
	ca := caSpec{Dir: filepath.Join(d, "ca"), CommonName: "Test CA", Days: 3650, KeyBits: 2048}
	if ok, _ := checkCa(ca); ok == "yes" {
		t.Fatal("ca before")
	}
	if err := ensureCa(ca); err != nil {
		t.Fatal(err)
	}
	if ok, why := checkCa(ca); ok != "yes" {
		t.Fatal(why)
	}
	st, _ := os.Stat(filepath.Join(ca.Dir, "ca.key"))
	if st.Mode().Perm() != 0o600 {
		t.Fatal("key mode", st.Mode())
	}
	before, _ := os.ReadFile(filepath.Join(ca.Dir, "ca.crt"))
	if err := ensureCa(ca); err != nil {
		t.Fatal(err)
	}
	after, _ := os.ReadFile(filepath.Join(ca.Dir, "ca.crt"))
	if string(before) != string(after) {
		t.Fatal("ca changed")
	}
	os.Remove(filepath.Join(ca.Dir, "ca.key"))
	if err := ensureCa(ca); err == nil {
		t.Fatal("half CA accepted")
	}
	os.Remove(filepath.Join(ca.Dir, "ca.crt"))
	if err := ensureCa(ca); err != nil {
		t.Fatal(err)
	}

	caCert, caKey := filepath.Join(ca.Dir, "ca.crt"), filepath.Join(ca.Dir, "ca.key")
	sc := serverCertSpec{Key: filepath.Join(d, "s.key"), Cert: filepath.Join(d, "s.crt"), CaCert: caCert, CaKey: caKey,
		CommonName: "host1", DNSNames: []string{"host1.example"}, IPAddresses: []string{"10.0.0.5"}, Days: 825, RenewDays: 30, KeyBits: 2048}
	if err := ensureServerCert(sc); err != nil {
		t.Fatal(err)
	}
	if ok, why := checkServerCert(sc); !ok {
		t.Fatal(why)
	}
	b1, _ := os.ReadFile(sc.Cert)
	if err := ensureServerCert(sc); err != nil {
		t.Fatal(err)
	}
	b2, _ := os.ReadFile(sc.Cert)
	if string(b1) != string(b2) {
		t.Fatal("cert reissued")
	}
	sc2 := sc
	sc2.DNSNames = []string{"host1.example", "other.example"}
	if ok, _ := checkServerCert(sc2); ok {
		t.Fatal("new name not noticed")
	}
	if err := ensureServerCert(sc2); err != nil {
		t.Fatal(err)
	}
	if ok, why := checkServerCert(sc2); !ok {
		t.Fatal(why)
	}
	sc3 := sc2
	sc3.RenewDays = 900
	sc3.Days = 1000
	if ok, _ := checkServerCert(sc3); ok {
		t.Fatal("renewal not noticed")
	}

	rq := requestSpec{Key: filepath.Join(d, "r.key"), Csr: filepath.Join(d, "r.csr"), CommonName: "sub", KeyBits: 2048}
	if err := ensureRequest(rq); err != nil {
		t.Fatal(err)
	}
	if ok, why := checkRequest(rq); !ok {
		t.Fatal(why)
	}
	k1, _ := os.ReadFile(rq.Key)
	os.Remove(rq.Csr)
	if err := ensureRequest(rq); err != nil {
		t.Fatal(err)
	}
	k2, _ := os.ReadFile(rq.Key)
	if string(k1) != string(k2) {
		t.Fatal("request key replaced")
	}

	sg := signSpec{Csr: rq.Csr, Cert: filepath.Join(d, "r.crt"), CaCert: caCert, CaKey: caKey, CaCopy: filepath.Join(d, "ca-copy.crt"),
		DNSNames: []string{"sub.example"}, Days: 825, RenewDays: 30}
	if err := ensureSigned(sg); err != nil {
		t.Fatal(err)
	}
	if ok, why := checkSigned(sg); !ok {
		t.Fatal(why)
	}
	// No caCopy: the empty path must not be taken for the agent's own directory.
	bare := sg
	bare.Cert, bare.CaCopy = filepath.Join(d, "bare.crt"), ""
	if err := ensureSigned(bare); err != nil {
		t.Fatal(err)
	}
	if ok, why := checkSigned(bare); !ok {
		t.Fatal(why)
	}
	sub := signSpec{Csr: rq.Csr, Cert: filepath.Join(d, "sub.crt"), CaCert: caCert, CaKey: caKey, Days: 825, RenewDays: 30, SubCa: true}
	if err := ensureSigned(sub); err != nil {
		t.Fatal(err)
	}
	if ok, why := checkSigned(sub); !ok {
		t.Fatal(why)
	}
	c, _, _ := readCert(sub.Cert)
	if !c.IsCA || c.MaxPathLen != 0 || !c.MaxPathLenZero {
		t.Fatal("not a pathlen 0 sub CA")
	}

	ch := chainSpec{Cert: sg.Cert, Ca: caCert, Chain: filepath.Join(d, "chain.pem"), Key: rq.Key, CaCopy: filepath.Join(d, "cc.pem"), ChainMode: "0640"}
	if ok, _ := checkChain(ch); ok {
		t.Fatal("chain before")
	}
	if err := ensureChain(ch); err != nil {
		t.Fatal(err)
	}
	if ok, why := checkChain(ch); !ok {
		t.Fatal(why)
	}
	st, _ = os.Stat(ch.Chain)
	if st.Mode().Perm() != 0o640 {
		t.Fatal("chain mode", st.Mode())
	}
	bad := ch
	bad.Key = sc.Key
	bad.Chain = filepath.Join(d, "chain2.pem")
	if err := ensureChain(bad); err == nil {
		t.Fatal("wrong key accepted")
	}

	tr := trustSpec{Ca: caCert, Name: "t-ca", AnchorsDeb: filepath.Join(d, "deb"), AnchorsRpm: filepath.Join(d, "rpm")}
	calls := 0
	oldRefresh, oldTool := refreshTrust, debTrustTool
	defer func() { refreshTrust, debTrustTool = oldRefresh, oldTool }()
	refreshTrust = func(bool) error { calls++; return nil }
	debTrustTool = func() bool { return true }
	if err := ensureTrusted(tr); err != nil {
		t.Fatal(err)
	}
	if ok, why := checkTrusted(tr); !ok {
		t.Fatal(why)
	}
	if err := ensureTrusted(tr); err != nil || calls != 1 {
		t.Fatal("trust not idempotent", calls, err)
	}

	// A trusted CA taken out again: the file goes, the store is rebuilt fresh, and it is idempotent
	gone := 0
	oldGone := refreshTrustGone
	defer func() { refreshTrustGone = oldGone }()
	refreshTrustGone = func(bool) error { gone++; return nil }
	ab := trustSpec{Name: "t-ca", AnchorsDeb: tr.AnchorsDeb, AnchorsRpm: tr.AnchorsRpm, Absent: true}
	if ok, _ := checkTrusted(ab); ok {
		t.Fatal("a trusted CA read as absent")
	}
	if err := ensureTrusted(ab); err != nil || gone != 1 {
		t.Fatal("trust not removed", gone, err)
	}
	if ok, why := checkTrusted(ab); !ok {
		t.Fatal(why)
	}
	if err := ensureTrusted(ab); err != nil || gone != 1 {
		t.Fatal("removal not idempotent", gone, err)
	}
	if err := ensureTrusted(tr); err != nil {
		t.Fatal(err)
	}

	// serverCa against a TLS server presenting leaf + CA
	leaf, _ := tls.LoadX509KeyPair(sc.Cert, sc.Key)
	_, caBytes, _ := readCert(caCert)
	cb, _ := firstPEM(caBytes, "CERTIFICATE")
	leaf.Certificate = append(leaf.Certificate, cb.Bytes)
	ln, err := tls.Listen("tcp", "127.0.0.1:0", &tls.Config{Certificates: []tls.Certificate{leaf}})
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func() { c.(*tls.Conn).Handshake(); c.Close() }()
		}
	}()
	port := ln.Addr().(*net.TCPAddr).Port
	sv := serverCaSpec{Host: "127.0.0.1", Port: port, CaFile: filepath.Join(d, "srv-ca.crt"), Trust: true, AnchorsDeb: filepath.Join(d, "deb"), AnchorsRpm: filepath.Join(d, "rpm")}
	if ok, _ := checkServerCa(sv); ok {
		t.Fatal("serverCa before")
	}
	if err := ensureServerCa(sv); err != nil {
		t.Fatal(err)
	}
	if ok, why := checkServerCa(sv); !ok {
		t.Fatal(why)
	}
}

func TestValidate(t *testing.T) {
	if (caSpec{Dir: "rel", CommonName: "x", Days: 1, KeyBits: 2048}).validate() == nil {
		t.Fatal("rel dir")
	}
	if (caSpec{Dir: "/a", CommonName: "x;rm", Days: 1, KeyBits: 2048}).validate() == nil {
		t.Fatal("cn")
	}
	if (caSpec{Dir: "/a", CommonName: "x", Days: 1, KeyBits: 512}).validate() == nil {
		t.Fatal("bits")
	}
	if (serverCertSpec{Key: "/k", Cert: "/c", CaCert: "/a", CaKey: "/b", CommonName: "x", DNSNames: []string{"a b"}, Days: 10, RenewDays: 1, KeyBits: 2048}).validate() == nil {
		t.Fatal("dns")
	}
}
