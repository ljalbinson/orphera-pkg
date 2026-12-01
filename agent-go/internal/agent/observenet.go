// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"
)

// What a wait reads from this node's own network: whether an HTTP(S) endpoint
// answers the way a description says, and whether a TCP port accepts a
// connection. Each call is one try; the orchestrator repeats it until the
// answer is yes or its time is up, so the node needs no script and a role
// that may only look (`observe`) can wait. Only yes or no, the status code and
// a short reason come back, never the body.

const (
	httpAnswerTimeout = 10 * time.Second
	tcpAnswerTimeout  = 3 * time.Second
	maxAnswerBody     = 1 << 20
)

// observeHTTPAnswer reads `http_answer`: target is the URL; args are
// `also` (more URLs, one per line: any one answering counts), `status`
// (comma-separated codes, default 200), `ca` (a file with the CA that signs
// the server), `resolve` (curl's host:port:address, to reach a name at an
// address of this node whatever DNS says) and `contains` (text the body must
// hold). A server that does not answer is answered=no with the reason; only
// a bad description is an error.
func observeHTTPAnswer(target string, args map[string]string) (map[string]string, error) {
	urls := []string{target}
	for _, u := range strings.Split(args["also"], "\n") {
		if strings.TrimSpace(u) != "" {
			urls = append(urls, strings.TrimSpace(u))
		}
	}
	for _, u := range urls {
		p, err := url.Parse(u)
		if err != nil || (p.Scheme != "http" && p.Scheme != "https") || p.Host == "" {
			return nil, fmt.Errorf("not an http or https URL: %q", u)
		}
	}
	codes, err := parseStatusCodes(args["status"])
	if err != nil {
		return nil, err
	}
	contains := args["contains"]
	if err := printableText("the text the body must hold", contains); err != nil {
		return nil, err
	}
	dial, err := resolveDialer(args["resolve"])
	if err != nil {
		return nil, err
	}
	var roots *x509.CertPool
	caProblem := ""
	if ca := args["ca"]; ca != "" {
		pem, err := os.ReadFile(ca)
		if err == nil {
			roots = x509.NewCertPool()
			if !roots.AppendCertsFromPEM(pem) {
				caProblem = fmt.Sprintf("no certificate in %s", ca)
			}
		} else {
			caProblem = err.Error()
		}
	}
	if caProblem != "" {
		return map[string]string{"answered": "no", "code": "", "why": caProblem}, nil
	}
	client := &http.Client{
		Timeout: httpAnswerTimeout,
		Transport: &http.Transport{
			Proxy:             nil,
			DialContext:       dial,
			TLSClientConfig:   &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12},
			DisableKeepAlives: true,
		},
		// An answer is the first one, as with curl without -L.
		CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
	why := ""
	code := ""
	for _, u := range urls {
		ok, c, w := httpAnswers(client, u, codes, contains)
		if ok {
			return map[string]string{"answered": "yes", "code": c, "why": ""}, nil
		}
		code, why = c, w
	}
	return map[string]string{"answered": "no", "code": code, "why": why}, nil
}

func httpAnswers(client *http.Client, u string, codes map[int]bool, contains string) (bool, string, string) {
	ctx, cancel := context.WithTimeout(context.Background(), httpAnswerTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	if err != nil {
		return false, "", err.Error()
	}
	resp, err := client.Do(req)
	if err != nil {
		return false, "", shortError(err)
	}
	defer resp.Body.Close()
	code := strconv.Itoa(resp.StatusCode)
	if !codes[resp.StatusCode] {
		return false, code, fmt.Sprintf("%s answered %s", u, code)
	}
	if contains != "" {
		body, err := io.ReadAll(io.LimitReader(resp.Body, maxAnswerBody))
		if err != nil {
			return false, code, shortError(err)
		}
		if !strings.Contains(string(body), contains) {
			return false, code, fmt.Sprintf("%s answered %s without the text", u, code)
		}
	}
	return true, code, ""
}

// observeTCPPort reads `tcp_port`: target is host:port.
func observeTCPPort(target string) (map[string]string, error) {
	host, port, err := net.SplitHostPort(target)
	if err != nil {
		return nil, fmt.Errorf("not host:port: %q", target)
	}
	if host == "" {
		return nil, fmt.Errorf("no host in %q", target)
	}
	for _, c := range host {
		if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || strings.ContainsRune(".-_:", c)) {
			return nil, fmt.Errorf("not a plain host name or address: %q", host)
		}
	}
	n, err := strconv.Atoi(port)
	if err != nil || n < 1 || n > 65535 {
		return nil, fmt.Errorf("not a port: %q", port)
	}
	conn, err := net.DialTimeout("tcp", target, tcpAnswerTimeout)
	if err != nil {
		return map[string]string{"open": "no", "why": shortError(err)}, nil
	}
	conn.Close()
	return map[string]string{"open": "yes", "why": ""}, nil
}

func parseStatusCodes(s string) (map[int]bool, error) {
	if strings.TrimSpace(s) == "" {
		return map[int]bool{200: true}, nil
	}
	codes := map[int]bool{}
	for _, f := range strings.Split(s, ",") {
		n, err := strconv.Atoi(strings.TrimSpace(f))
		if err != nil || n < 100 || n > 599 {
			return nil, fmt.Errorf("not a status code between 100 and 599: %q", f)
		}
		codes[n] = true
	}
	return codes, nil
}

func printableText(what, s string) error {
	for _, r := range s {
		if r < 0x20 || r > 0x7e {
			return fmt.Errorf("%s must be printable ASCII", what)
		}
	}
	return nil
}

// resolveDialer sends connections for host:port to the address given, as
// curl --resolve does; with no such pair it dials as usual.
func resolveDialer(resolve string) (func(context.Context, string, string) (net.Conn, error), error) {
	d := &net.Dialer{Timeout: httpAnswerTimeout}
	if resolve == "" {
		return d.DialContext, nil
	}
	parts := strings.Split(resolve, ":")
	if len(parts) < 3 {
		return nil, fmt.Errorf("resolve is host:port:address, not %q", resolve)
	}
	host := parts[0]
	port := parts[1]
	address := strings.Join(parts[2:], ":")
	if n, err := strconv.Atoi(port); err != nil || n < 1 || n > 65535 {
		return nil, fmt.Errorf("resolve: not a port: %q", port)
	}
	if host == "" || net.ParseIP(address) == nil {
		return nil, fmt.Errorf("resolve is host:port:address with an IP address, not %q", resolve)
	}
	return func(ctx context.Context, network, addr string) (net.Conn, error) {
		if addr == net.JoinHostPort(host, port) {
			addr = net.JoinHostPort(address, port)
		}
		return d.DialContext(ctx, network, addr)
	}, nil
}

// shortError is the reason a try failed, on one line.
func shortError(err error) string {
	s := strings.ReplaceAll(err.Error(), "\n", " ")
	if len(s) > 200 {
		s = s[:200]
	}
	return s
}
