// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"time"
)

// Files fetched from a URL and apt repositories, made by the agent itself: no
// curl, gpg or script on the node. The same descriptions as the helpers
// `download` and `aptRepository` of the apply DSL, which an agent without
// ApplyFetch still runs as scripts. Policy operation `apply-fetch`.

// Variables so that tests can replace them.
var (
	fetchTries  = 3
	fetchPause  = 2 * time.Second
	fetchClient = &http.Client{Transport: &http.Transport{
		Proxy:                 http.ProxyFromEnvironment,
		DialContext:           (&net.Dialer{Timeout: 30 * time.Second}).DialContext,
		TLSHandshakeTimeout:   30 * time.Second,
		ResponseHeaderTimeout: 60 * time.Second,
	}}
	// aptPolicy says what apt makes of a package: `apt-cache policy name`.
	aptPolicy = func(pkg string) (string, error) {
		out, err := exec.Command("apt-cache", "policy", pkg).Output()
		return string(out), err
	}
	// aptRefresh is `apt-get update` for the one sources file, with up to three tries.
	aptRefresh = func(sources string) error {
		cmd := aptUpdateCommand(
			"-o", "Dir::Etc::sourcelist="+sources,
			"-o", "Dir::Etc::sourceparts=-",
			"-o", "APT::Get::List-Cleanup=0")
		return runSoftware(15*time.Minute, cmd[0], cmd[1:]...)
	}
)

const maxKeyBytes = 1 << 20

var (
	nameURL   = regexp.MustCompile(`^https?://[^\s'"` + "`" + `$\\]+$`)
	nameMagic = regexp.MustCompile(`^[A-Za-z0-9]{0,8}$`)
	nameSha   = regexp.MustCompile(`^([0-9a-f]{64})?$`)
	namePath  = regexp.MustCompile(`^[A-Za-z0-9/._+-]+$`)
	nameRepo  = regexp.MustCompile(`^https://[A-Za-z0-9:/._+~ -]+$`)
	namePkg   = regexp.MustCompile(`^[A-Za-z0-9._+-]*$`)
)

type downloadSpec struct {
	URL, Path, Magic, Sha256 string
}

type aptRepoSpec struct {
	KeyURL, Keyring, SourcesFile, Repository, Offers string
	Update                                           bool
}

func needFilePath(what, p string) error {
	if err := needCleanPath(what, p); err != nil {
		return err
	}
	if !namePath.MatchString(p) || strings.HasSuffix(p, "/") || strings.Contains(p, "//") ||
		strings.Contains(p, "/../") {
		return fmt.Errorf("%s must be a plain absolute file path: %q", what, p)
	}
	return nil
}

func (d downloadSpec) validate() error {
	if !nameURL.MatchString(d.URL) {
		return fmt.Errorf("not a plain http(s) URL: %q", d.URL)
	}
	if err := needFilePath("path", d.Path); err != nil {
		return err
	}
	if !nameMagic.MatchString(d.Magic) {
		return fmt.Errorf("magic must be up to 8 letters or digits: %q", d.Magic)
	}
	if !nameSha.MatchString(d.Sha256) {
		return errors.New("sha256 must be 64 lower-case hex digits")
	}
	return refuseProtected(d.Path, d.Path+".part")
}

func (a aptRepoSpec) validate() error {
	for _, p := range []string{a.Keyring, a.SourcesFile} {
		if err := needFilePath("path", p); err != nil {
			return err
		}
	}
	if !strings.HasPrefix(a.KeyURL, "https://") || !nameURL.MatchString(a.KeyURL) {
		return fmt.Errorf("keyUrl must be an https URL: %q", a.KeyURL)
	}
	if !nameRepo.MatchString(a.Repository) {
		return fmt.Errorf("repository must start with https:// and hold letters, digits and : / . _ + ~ - and spaces: %q", a.Repository)
	}
	if !namePkg.MatchString(a.Offers) {
		return fmt.Errorf("not a package name: %q", a.Offers)
	}
	return refuseProtected(a.Keyring, a.SourcesFile)
}

// ---- download ----

// fileOK is nil when path is a file that is not empty, starts with magic and
// has the checksum sha, each when given.
func fileOK(path, magic, sha string) error {
	st, err := os.Stat(path)
	if err != nil {
		return err
	}
	if !st.Mode().IsRegular() || st.Size() == 0 {
		return fmt.Errorf("%s is empty or not a file", path)
	}
	if magic != "" {
		f, err := os.Open(path)
		if err != nil {
			return err
		}
		defer f.Close()
		head := make([]byte, len(magic))
		if _, err := io.ReadFull(f, head); err != nil || string(head) != magic {
			return fmt.Errorf("%s does not start with %q", path, magic)
		}
	}
	if sha != "" {
		f, err := os.Open(path)
		if err != nil {
			return err
		}
		defer f.Close()
		h := sha256.New()
		if _, err := io.Copy(h, f); err != nil {
			return err
		}
		if hex.EncodeToString(h.Sum(nil)) != sha {
			return fmt.Errorf("%s has another checksum", path)
		}
	}
	return nil
}

func checkDownload(d downloadSpec) (bool, string) {
	if err := fileOK(d.Path, d.Magic, d.Sha256); err != nil {
		return false, err.Error()
	}
	return true, ""
}

// getTo copies what url answers (200, redirects followed) into w, trying up to
// fetchTries times when the connection fails or the server answers an error.
func getTo(url string, w func() (io.WriteCloser, error), limit int64) error {
	var last error
	for try := 1; try <= fetchTries; try++ {
		if try > 1 {
			time.Sleep(fetchPause)
		}
		last = getOnce(url, w, limit)
		if last == nil {
			return nil
		}
	}
	return last
}

func getOnce(url string, w func() (io.WriteCloser, error), limit int64) error {
	resp, err := fetchClient.Get(url)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("%s answered %s", url, resp.Status)
	}
	out, err := w()
	if err != nil {
		return err
	}
	var src io.Reader = resp.Body
	if limit > 0 {
		src = io.LimitReader(resp.Body, limit+1)
	}
	n, err := io.Copy(out, src)
	if cerr := out.Close(); err == nil {
		err = cerr
	}
	if err == nil && limit > 0 && n > limit {
		err = fmt.Errorf("%s answered more than %d bytes", url, limit)
	}
	return err
}

func ensureDownload(d downloadSpec) error {
	if err := d.validate(); err != nil {
		return err
	}
	if ok, _ := checkDownload(d); ok {
		return nil
	}
	if err := os.MkdirAll(filepath.Dir(d.Path), 0o755); err != nil {
		return err
	}
	part := d.Path + ".part"
	os.Remove(part)
	err := getTo(d.URL, func() (io.WriteCloser, error) {
		return os.OpenFile(part, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o644)
	}, 0)
	if err != nil {
		os.Remove(part)
		return fmt.Errorf("cannot download %s - put the file at %s and run again: %v", d.URL, d.Path, err)
	}
	if err := fileOK(part, d.Magic, d.Sha256); err != nil {
		os.Remove(part)
		return fmt.Errorf("the file from %s is not what was expected (magic '%s', sha256 '%s')", d.URL, d.Magic, d.Sha256)
	}
	return os.Rename(part, d.Path)
}

// ---- apt repository ----

func aptLine(a aptRepoSpec) string {
	return "deb [signed-by=" + a.Keyring + "] " + a.Repository
}

func aptHost(a aptRepoSpec) string {
	h := strings.TrimPrefix(a.Repository, "https://")
	if i := strings.IndexAny(h, "/ "); i >= 0 {
		h = h[:i]
	}
	return h
}

func offered(a aptRepoSpec) error {
	if a.Offers == "" {
		return nil
	}
	out, _ := aptPolicy(a.Offers)
	if !strings.Contains(out, aptHost(a)) {
		return fmt.Errorf("%s is not offered by %s", a.Offers, aptHost(a))
	}
	return nil
}

func checkApt(a aptRepoSpec) (bool, string) {
	if st, err := os.Stat(a.Keyring); err != nil || st.Size() == 0 {
		return false, "no key " + a.Keyring
	}
	have, err := os.ReadFile(a.SourcesFile)
	if err != nil {
		return false, "no sources file " + a.SourcesFile
	}
	if strings.TrimRight(string(have), "\n") != aptLine(a) {
		return false, a.SourcesFile + " does not hold the repository line"
	}
	if err := offered(a); err != nil {
		return false, err.Error()
	}
	return true, ""
}

// dearmorKey turns what a key URL answers into the binary key `gpg --dearmor`
// makes: the base64 of every armored block in it (a keyserver wraps the block
// in a web page), or the answer itself when it is binary already.
func dearmorKey(data []byte) ([]byte, error) {
	const begin = "-----BEGIN PGP PUBLIC KEY BLOCK-----"
	s := string(data)
	var out []byte
	for {
		i := strings.Index(s, begin)
		if i < 0 {
			break
		}
		lines := strings.Split(s[i+len(begin):], "\n")
		j := 1                      // the rest of the BEGIN line is not a header
		for ; j < len(lines); j++ { // the headers end at a blank line
			if strings.TrimSpace(lines[j]) == "" {
				j++
				break
			}
		}
		var b64 strings.Builder
		k := j
		for ; k < len(lines); k++ {
			l := strings.TrimSpace(lines[k])
			if strings.HasPrefix(l, "=") || strings.HasPrefix(l, "-----") {
				break
			}
			b64.WriteString(l)
		}
		bin, err := base64.StdEncoding.DecodeString(b64.String())
		if err != nil || len(bin) == 0 || bin[0]&0x80 == 0 {
			return nil, errors.New("the armored key cannot be read")
		}
		out = append(out, bin...)
		s = strings.Join(lines[k:], "\n")
	}
	if out != nil {
		return out, nil
	}
	if len(data) > 0 && data[0]&0x80 != 0 {
		return data, nil
	}
	return nil, errors.New("no PGP key in the answer")
}

func ensureApt(a aptRepoSpec) error {
	if err := a.validate(); err != nil {
		return err
	}
	if ok, _ := checkApt(a); ok {
		return nil
	}
	for _, p := range []string{a.Keyring, a.SourcesFile} {
		if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
			return err
		}
	}
	var got bytes.Buffer
	err := getTo(a.KeyURL, func() (io.WriteCloser, error) {
		got.Reset()
		return nopCloser{&got}, nil
	}, maxKeyBytes)
	if err != nil {
		return fmt.Errorf("no key came from %s: %v", a.KeyURL, err)
	}
	key, err := dearmorKey(got.Bytes())
	if err != nil {
		return fmt.Errorf("no key came from %s: %v", a.KeyURL, err)
	}
	if err := writeFileAtomic(a.Keyring, key, 0o644); err != nil {
		return err
	}
	if err := writeFileAtomic(a.SourcesFile, []byte(aptLine(a)+"\n"), 0o644); err != nil {
		return err
	}
	if a.Update {
		if err := aptRefresh(a.SourcesFile); err != nil {
			return err
		}
	}
	if err := offered(a); err != nil {
		return err
	}
	return nil
}

type nopCloser struct{ io.Writer }

func (nopCloser) Close() error { return nil }
