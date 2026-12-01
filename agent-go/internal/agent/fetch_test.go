// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func fastFetch(t *testing.T) {
	t.Helper()
	oldPause, oldTries := fetchPause, fetchTries
	fetchPause = time.Millisecond
	t.Cleanup(func() { fetchPause, fetchTries = oldPause, oldTries })
}

func TestDownload(t *testing.T) {
	fastFetch(t)
	body := "QFI\x00 some image bytes"
	var hits int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/img":
			atomic.AddInt32(&hits, 1)
			w.Write([]byte(body))
		case "/moved":
			http.Redirect(w, r, "/img", http.StatusFound)
		case "/flaky":
			if atomic.AddInt32(&hits, 1) < 3 {
				http.Error(w, "try later", http.StatusServiceUnavailable)
				return
			}
			w.Write([]byte(body))
		default:
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()
	d := t.TempDir()
	sum := sha256.Sum256([]byte(body))
	sha := hex.EncodeToString(sum[:])
	spec := downloadSpec{URL: srv.URL + "/img", Path: filepath.Join(d, "sub", "img.qcow2"), Magic: "QFI", Sha256: sha}
	if ok, _ := checkDownload(spec); ok {
		t.Fatal("current before it exists")
	}
	if err := ensureDownload(spec); err != nil {
		t.Fatal(err)
	}
	if ok, why := checkDownload(spec); !ok {
		t.Fatal(why)
	}
	if _, err := os.Stat(spec.Path + ".part"); err == nil {
		t.Fatal(".part left behind")
	}
	before := atomic.LoadInt32(&hits)
	if err := ensureDownload(spec); err != nil || atomic.LoadInt32(&hits) != before {
		t.Fatal("fetched again although current", err)
	}
	// redirects are followed, a flaky server is tried again
	atomic.StoreInt32(&hits, 0)
	red := downloadSpec{URL: srv.URL + "/moved", Path: filepath.Join(d, "red")}
	if err := ensureDownload(red); err != nil {
		t.Fatal(err)
	}
	flaky := downloadSpec{URL: srv.URL + "/flaky", Path: filepath.Join(d, "flaky")}
	atomic.StoreInt32(&hits, 0)
	if err := ensureDownload(flaky); err != nil {
		t.Fatal(err)
	}
	// a wrong magic or checksum leaves nothing
	bad := downloadSpec{URL: srv.URL + "/img", Path: filepath.Join(d, "bad"), Magic: "XYZ"}
	if err := ensureDownload(bad); err == nil || !strings.Contains(err.Error(), "not what was expected") {
		t.Fatalf("wrong magic accepted: %v", err)
	}
	if _, err := os.Stat(bad.Path); err == nil {
		t.Fatal("a rejected file was put in place")
	}
	if _, err := os.Stat(bad.Path + ".part"); err == nil {
		t.Fatal(".part left behind after a rejection")
	}
	missing := downloadSpec{URL: srv.URL + "/none", Path: filepath.Join(d, "none")}
	if err := ensureDownload(missing); err == nil || !strings.Contains(err.Error(), "cannot download") {
		t.Fatalf("a 404 accepted: %v", err)
	}
	// a file that fails the checks is fetched again
	if err := os.WriteFile(spec.Path, []byte("old"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := ensureDownload(spec); err != nil {
		t.Fatal(err)
	}
	if got, _ := os.ReadFile(spec.Path); string(got) != body {
		t.Fatal("not replaced")
	}
}

func TestDownloadValidation(t *testing.T) {
	for _, d := range []downloadSpec{
		{URL: "ftp://x/y", Path: "/a/b"},
		{URL: "https://x/y z", Path: "/a/b"},
		{URL: "https://x/y", Path: "rel"},
		{URL: "https://x/y", Path: "/a/../b"},
		{URL: "https://x/y", Path: "/a/b", Magic: "toolongmagic"},
		{URL: "https://x/y", Path: "/a/b", Sha256: "ABC"},
	} {
		if d.validate() == nil {
			t.Fatalf("accepted %+v", d)
		}
	}
}

func armor(bin []byte, header bool) string {
	b := base64.StdEncoding.EncodeToString(bin)
	var lines []string
	for len(b) > 64 {
		lines = append(lines, b[:64])
		b = b[64:]
	}
	lines = append(lines, b)
	s := "-----BEGIN PGP PUBLIC KEY BLOCK-----\n"
	if header {
		s += "Version: SKS 1.1.6\nComment: Hostname: keyserver\n"
	}
	return s + "\n" + strings.Join(lines, "\n") + "\n=abcd\n-----END PGP PUBLIC KEY BLOCK-----\n"
}

func TestDearmor(t *testing.T) {
	key := append([]byte{0x99, 0x01, 0x0d}, []byte(strings.Repeat("keybytes", 20))...)
	for name, in := range map[string]string{
		"plain":   armor(key, false),
		"headers": armor(key, true),
		"html":    "<html><body><pre>\n" + armor(key, true) + "</pre></body></html>",
		"crlf":    strings.ReplaceAll(armor(key, true), "\n", "\r\n"),
		"binary":  string(key),
	} {
		got, err := dearmorKey([]byte(in))
		if err != nil || string(got) != string(key) {
			t.Fatalf("%s: %v", name, err)
		}
	}
	two, err := dearmorKey([]byte(armor(key, false) + armor(key, false)))
	if err != nil || len(two) != 2*len(key) {
		t.Fatalf("two blocks: %v", err)
	}
	for _, in := range []string{"", "<html>no key here</html>", "-----BEGIN PGP PUBLIC KEY BLOCK-----\n\n!!!notbase64\n=x\n-----END"} {
		if _, err := dearmorKey([]byte(in)); err == nil {
			t.Fatalf("accepted %q", in)
		}
	}
}

func TestAptRepository(t *testing.T) {
	fastFetch(t)
	key := append([]byte{0x99, 0x01, 0x0d}, []byte("some key material")...)
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/key" {
			w.Write([]byte(armor(key, true)))
			return
		}
		http.NotFound(w, r)
	}))
	defer srv.Close()
	oldClient := fetchClient
	fetchClient = srv.Client()
	oldPolicy, oldRefresh := aptPolicy, aptRefresh
	defer func() { fetchClient, aptPolicy, aptRefresh = oldClient, oldPolicy, oldRefresh }()
	refreshed := 0
	aptRefresh = func(string) error { refreshed++; return nil }
	policy := "Candidate: 1.2\n 500 https://pkgs.example.com/deb Packages\n"
	aptPolicy = func(string) (string, error) { return policy, nil }

	d := t.TempDir()
	spec := aptRepoSpec{
		KeyURL: srv.URL + "/key", Keyring: filepath.Join(d, "keyrings", "x.gpg"),
		SourcesFile: filepath.Join(d, "sources.list.d", "x.list"),
		Repository:  "https://pkgs.example.com/deb stable main", Offers: "kubeadm", Update: true,
	}
	if ok, _ := checkApt(spec); ok {
		t.Fatal("current before it exists")
	}
	if err := ensureApt(spec); err != nil {
		t.Fatal(err)
	}
	if ok, why := checkApt(spec); !ok {
		t.Fatal(why)
	}
	if got, _ := os.ReadFile(spec.Keyring); string(got) != string(key) {
		t.Fatal("the keyring is not the binary key")
	}
	if got, _ := os.ReadFile(spec.SourcesFile); string(got) != "deb [signed-by="+spec.Keyring+"] https://pkgs.example.com/deb stable main\n" {
		t.Fatalf("sources: %q", got)
	}
	if refreshed != 1 {
		t.Fatalf("refreshed %d times", refreshed)
	}
	if err := ensureApt(spec); err != nil || refreshed != 1 {
		t.Fatal("changed although current", err, refreshed)
	}
	// another repository line is not current and is written again
	other := spec
	other.Repository = "https://pkgs.example.com/deb stable universe"
	if ok, _ := checkApt(other); ok {
		t.Fatal("a different line is current")
	}
	if err := ensureApt(other); err != nil || refreshed != 2 {
		t.Fatal(err, refreshed)
	}
	// a package the repository does not offer fails the step
	policy = "Candidate: 1.2\n 500 https://elsewhere.example.org/ Packages\n"
	noOffer := other
	noOffer.SourcesFile = filepath.Join(d, "sources.list.d", "y.list")
	if err := ensureApt(noOffer); err == nil || !strings.Contains(err.Error(), "is not offered by pkgs.example.com") {
		t.Fatalf("an offer that is not made accepted: %v", err)
	}
	// no key: nothing is written
	gone := spec
	gone.KeyURL = srv.URL + "/missing"
	gone.Keyring = filepath.Join(d, "k2.gpg")
	gone.SourcesFile = filepath.Join(d, "k2.list")
	if err := ensureApt(gone); err == nil || !strings.Contains(err.Error(), "no key came from") {
		t.Fatalf("a missing key accepted: %v", err)
	}
	if _, err := os.Stat(gone.SourcesFile); err == nil {
		t.Fatal("a sources file was written without a key")
	}
}

func TestAptValidation(t *testing.T) {
	ok := aptRepoSpec{KeyURL: "https://k/key", Keyring: "/etc/apt/keyrings/x.gpg", SourcesFile: "/etc/apt/sources.list.d/x.list", Repository: "https://r/deb stable main"}
	if err := ok.validate(); err != nil {
		t.Fatal(err)
	}
	for name, mod := range map[string]func(*aptRepoSpec){
		"http key":     func(a *aptRepoSpec) { a.KeyURL = "http://k/key" },
		"quote in url": func(a *aptRepoSpec) { a.KeyURL = "https://k/'key" },
		"relative":     func(a *aptRepoSpec) { a.Keyring = "x.gpg" },
		"http repo":    func(a *aptRepoSpec) { a.Repository = "http://r/deb stable main" },
		"newline":      func(a *aptRepoSpec) { a.Repository = "https://r/deb\nstable main" },
		"option":       func(a *aptRepoSpec) { a.Offers = "a b" },
	} {
		a := ok
		mod(&a)
		if a.validate() == nil {
			t.Fatalf("%s accepted", name)
		}
	}
}
