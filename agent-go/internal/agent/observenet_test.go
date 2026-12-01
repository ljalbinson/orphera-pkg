// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"encoding/pem"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
)

func answerServer(t *testing.T, tls bool) *httptest.Server {
	t.Helper()
	mux := http.NewServeMux()
	mux.HandleFunc("/ok", func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte("service is READY now"))
	})
	mux.HandleFunc("/missing", func(w http.ResponseWriter, r *http.Request) {
		http.NotFound(w, r)
	})
	mux.HandleFunc("/moved", func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, "/ok", http.StatusFound)
	})
	var s *httptest.Server
	if tls {
		s = httptest.NewTLSServer(mux)
	} else {
		s = httptest.NewServer(mux)
	}
	t.Cleanup(s.Close)
	return s
}

func answered(t *testing.T, target string, args map[string]string) (string, string) {
	t.Helper()
	got, err := observeHTTPAnswer(target, args)
	if err != nil {
		t.Fatalf("%s %v: %v", target, args, err)
	}
	return got["answered"], got["code"]
}

func TestObserveHTTPAnswer(t *testing.T) {
	s := answerServer(t, false)
	if a, c := answered(t, s.URL+"/ok", nil); a != "yes" || c != "200" {
		t.Errorf("plain 200: %s %s", a, c)
	}
	if a, c := answered(t, s.URL+"/missing", nil); a != "no" || c != "404" {
		t.Errorf("404 is not the default answer: %s %s", a, c)
	}
	if a, _ := answered(t, s.URL+"/missing", map[string]string{"status": "200, 404"}); a != "yes" {
		t.Errorf("404 listed: %s", a)
	}
	if a, c := answered(t, s.URL+"/moved", nil); a != "no" || c != "302" {
		t.Errorf("a redirect is not followed: %s %s", a, c)
	}
	if a, _ := answered(t, s.URL+"/moved", map[string]string{"status": "302"}); a != "yes" {
		t.Errorf("302 listed: %s", a)
	}
	if a, _ := answered(t, s.URL+"/ok", map[string]string{"contains": "READY"}); a != "yes" {
		t.Errorf("body text: %s", a)
	}
	got, err := observeHTTPAnswer(s.URL+"/ok", map[string]string{"contains": "BROKEN"})
	if err != nil || got["answered"] != "no" || !strings.Contains(got["why"], "without the text") {
		t.Errorf("missing body text: %v %v", got, err)
	}
	if a, _ := answered(t, s.URL+"/missing", map[string]string{"also": s.URL + "/ok"}); a != "yes" {
		t.Errorf("any of several URLs: %s", a)
	}
	if a, _ := answered(t, "http://127.0.0.1:1/", nil); a != "no" {
		t.Errorf("nothing listening: %s", a)
	}
}

func TestObserveHTTPAnswerRefusesBadDescriptions(t *testing.T) {
	for name, tc := range map[string]struct {
		target string
		args   map[string]string
	}{
		"not a URL":      {"ftp://x/", nil},
		"no host":        {"http:///x", nil},
		"status text":    {"http://127.0.0.1/", map[string]string{"status": "ok"}},
		"status range":   {"http://127.0.0.1/", map[string]string{"status": "99"}},
		"body not ASCII": {"http://127.0.0.1/", map[string]string{"contains": "pä"}},
		"resolve shape":  {"http://127.0.0.1/", map[string]string{"resolve": "a:b"}},
		"resolve port":   {"http://127.0.0.1/", map[string]string{"resolve": "a:0:127.0.0.1"}},
		"resolve name":   {"http://127.0.0.1/", map[string]string{"resolve": "a:80:host"}},
		"also not a URL": {"http://127.0.0.1/", map[string]string{"also": "ftp://y"}},
	} {
		if _, err := observeHTTPAnswer(tc.target, tc.args); err == nil {
			t.Errorf("%s was accepted", name)
		}
	}
}

func TestObserveHTTPAnswerTLSAndResolve(t *testing.T) {
	s := answerServer(t, true)
	// The test server's certificate is for example.com and 127.0.0.1.
	ca := filepath.Join(t.TempDir(), "ca.crt")
	pemBytes := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: s.Certificate().Raw})
	if err := os.WriteFile(ca, pemBytes, 0o644); err != nil {
		t.Fatal(err)
	}
	if a, _ := answered(t, s.URL+"/ok", map[string]string{"ca": ca}); a != "yes" {
		t.Errorf("the CA that signs it: %s", a)
	}
	if a, _ := answered(t, s.URL+"/ok", nil); a != "no" {
		t.Errorf("an unknown CA must not answer: %s", a)
	}
	got, _ := observeHTTPAnswer(s.URL+"/ok", map[string]string{"ca": filepath.Join(t.TempDir(), "none.crt")})
	if got["answered"] != "no" || got["why"] == "" {
		t.Errorf("an unreadable CA file: %v", got)
	}
	empty := filepath.Join(t.TempDir(), "empty.crt")
	if err := os.WriteFile(empty, []byte("nothing"), 0o644); err != nil {
		t.Fatal(err)
	}
	got, _ = observeHTTPAnswer(s.URL+"/ok", map[string]string{"ca": empty})
	if got["answered"] != "no" || !strings.Contains(got["why"], "no certificate") {
		t.Errorf("a file with no certificate: %v", got)
	}
	// example.com is on the certificate; resolve sends it to the test server.
	host, port, _ := net.SplitHostPort(strings.TrimPrefix(s.URL, "https://"))
	args := map[string]string{"ca": ca, "resolve": "example.com:" + port + ":" + host}
	if a, _ := answered(t, "https://example.com:"+port+"/ok", args); a != "yes" {
		t.Errorf("resolve: %s", a)
	}
	if a, _ := answered(t, "https://example.com:"+port+"/ok", map[string]string{"ca": ca}); a != "no" {
		t.Errorf("without resolve the name leads nowhere: %s", a)
	}
}

func TestObserveTCPPort(t *testing.T) {
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	addr := l.Addr().String()
	got, err := observeTCPPort(addr)
	if err != nil || got["open"] != "yes" {
		t.Errorf("a listening port: %v %v", got, err)
	}
	l.Close()
	got, err = observeTCPPort(addr)
	if err != nil || got["open"] != "no" || got["why"] == "" {
		t.Errorf("a closed port: %v %v", got, err)
	}
	for _, bad := range []string{"127.0.0.1", ":80", "a b:80", "host:0", "host:99999", "host:x", "h;rm:80"} {
		if _, err := observeTCPPort(bad); err == nil {
			t.Errorf("%q was accepted", bad)
		}
	}
}

func TestObserveNetKindsAreDispatched(t *testing.T) {
	s := answerServer(t, false)
	got, err := observeOne(&pb.Observation{Id: 1, Kind: "http_answer", Target: s.URL + "/ok", Args: map[string]string{"contains": "READY"}})
	if err != nil || got["answered"] != "yes" {
		t.Errorf("http_answer: %v %v", got, err)
	}
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	got, err = observeOne(&pb.Observation{Id: 2, Kind: "tcp_port", Target: l.Addr().String()})
	if err != nil || got["open"] != "yes" {
		t.Errorf("tcp_port: %v %v", got, err)
	}
}
