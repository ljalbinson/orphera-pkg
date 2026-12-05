// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"bytes"
	"crypto/tls"
	"crypto/x509"
	"log"
	"net"
	"os"
	"strings"
	"testing"
)

// kxHandshake runs one TLS handshake between a client with the given curves
// (nil: Go's defaults) and a server using ServerTLSConfig, and returns what the
// server logged.
func kxHandshake(t *testing.T, curves []tls.CurveID) string {
	t.Helper()
	cert, parsed, _ := testCert(t, "localhost", false, x509.ExtKeyUsageServerAuth, nil, nil)
	pool := x509.NewCertPool()
	pool.AddCert(parsed)
	conf, err := ServerTLSConfig(cert, "")
	if err != nil {
		t.Fatal(err)
	}
	var buf bytes.Buffer
	log.SetOutput(&buf)
	t.Cleanup(func() { log.SetOutput(os.Stderr) })

	c, s := net.Pipe()
	done := make(chan error, 1)
	go func() { done <- tls.Server(s, conf).Handshake() }()
	client := tls.Client(c, &tls.Config{RootCAs: pool, ServerName: "localhost", CurvePreferences: curves})
	if err := client.Handshake(); err != nil {
		t.Fatalf("client handshake: %v", err)
	}
	if err := <-done; err != nil {
		t.Fatalf("server handshake: %v", err)
	}
	c.Close()
	s.Close()
	return buf.String()
}

func TestKeyExchangeNote(t *testing.T) {
	kxSeen.Store(0)
	if out := kxHandshake(t, nil); !strings.Contains(out, "offers X25519MLKEM768: the key exchange is post-quantum hybrid") {
		t.Errorf("a default Go client offers the hybrid group, log: %q", out)
	}
	if out := kxHandshake(t, nil); out != "" {
		t.Errorf("the same answer is not logged again, log: %q", out)
	}
	if out := kxHandshake(t, []tls.CurveID{tls.X25519}); !strings.Contains(out, "does not offer X25519MLKEM768") || !strings.Contains(out, "classical") {
		t.Errorf("a client without the hybrid group is logged as classical, log: %q", out)
	}
	if out := kxHandshake(t, nil); !strings.Contains(out, "post-quantum hybrid") {
		t.Errorf("a change back is logged again, log: %q", out)
	}
}
