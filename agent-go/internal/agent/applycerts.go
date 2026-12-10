// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"context"
	"fmt"
	"strconv"
	"strings"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
)

// ApplyCerts makes keys, certificate authorities and certificates, and changes
// the trust store, with the agent's own crypto (certs.go): no openssl and no
// script on the node. Its own policy operation, `apply-certs`. Every path an
// action names is checked against the caller's `paths` before anything is
// changed; it stops at the first action that fails and says how far it got.
func (s *Service) ApplyCerts(ctx context.Context, req *pb.ApplyCertsRequest) (*pb.ApplyReply, error) {
	for _, a := range req.Actions {
		for _, p := range certActionPaths(a) {
			if err := pathDenied(ctx, p); err != nil {
				return nil, err
			}
		}
	}
	reply := &pb.ApplyReply{}
	for i, a := range req.Actions {
		if err := applyOneCert(a); err != nil {
			reply.Error = validUTF8(fmt.Sprintf("%s: %s", describeCertAction(a), err.Error()))
			return reply, nil
		}
		reply.Completed = int32(i + 1)
	}
	return reply, nil
}

func applyOneCert(a *pb.CertAction) error {
	switch x := a.Action.(type) {
	case *pb.CertAction_EnsureCa:
		return ensureCa(caFromPb(x.EnsureCa))
	case *pb.CertAction_EnsureServerCertificate:
		return ensureServerCert(serverCertFromPb(x.EnsureServerCertificate))
	case *pb.CertAction_EnsureRequest:
		return ensureRequest(requestFromPb(x.EnsureRequest))
	case *pb.CertAction_SignRequest:
		return ensureSigned(signFromPb(x.SignRequest))
	case *pb.CertAction_EnsureChain:
		return ensureChain(chainFromPb(x.EnsureChain))
	case *pb.CertAction_TrustCa:
		return ensureTrusted(trustFromPb(x.TrustCa))
	case *pb.CertAction_FetchServerCa:
		return ensureServerCa(serverCaFromPb(x.FetchServerCa))
	}
	return fmt.Errorf("an action this agent does not know")
}

func describeCertAction(a *pb.CertAction) string {
	switch x := a.Action.(type) {
	case *pb.CertAction_EnsureCa:
		return "ensure CA in " + x.EnsureCa.Dir
	case *pb.CertAction_EnsureServerCertificate:
		return "ensure certificate " + x.EnsureServerCertificate.Cert
	case *pb.CertAction_EnsureRequest:
		return "ensure certificate request " + x.EnsureRequest.Csr
	case *pb.CertAction_SignRequest:
		return "sign " + x.SignRequest.Csr
	case *pb.CertAction_EnsureChain:
		return "ensure chain " + x.EnsureChain.Chain
	case *pb.CertAction_TrustCa:
		if x.TrustCa.Absent {
			return "remove " + x.TrustCa.Name + " from the trust store"
		}
		return "trust CA " + x.TrustCa.Ca
	case *pb.CertAction_FetchServerCa:
		return fmt.Sprintf("fetch the CA of %s:%d", x.FetchServerCa.Host, x.FetchServerCa.Port)
	}
	return "certificate action"
}

// ---- messages to descriptions ----

func caFromPb(m *pb.EnsureCa) caSpec {
	return caSpec{Dir: m.Dir, CommonName: m.CommonName, Days: int(m.Days), KeyBits: int(m.KeyBits)}
}

func serverCertFromPb(m *pb.EnsureServerCertificate) serverCertSpec {
	return serverCertSpec{Key: m.Key, Cert: m.Cert, CaCert: m.CaCert, CaKey: m.CaKey, CommonName: m.CommonName,
		DNSNames: m.DnsNames, IPAddresses: m.IpAddresses, Days: int(m.Days), RenewDays: int(m.RenewDays), KeyBits: int(m.KeyBits)}
}

func requestFromPb(m *pb.EnsureCertificateRequest) requestSpec {
	return requestSpec{Key: m.Key, Csr: m.Csr, CommonName: m.CommonName, KeyBits: int(m.KeyBits), KeyMode: m.KeyMode, CsrMode: m.CsrMode}
}

func signFromPb(m *pb.SignCertificateRequest) signSpec {
	return signSpec{Csr: m.Csr, Cert: m.Cert, CaCert: m.CaCert, CaKey: m.CaKey, CaCopy: m.CaCopy,
		DNSNames: m.DnsNames, IPAddresses: m.IpAddresses, Days: int(m.Days), RenewDays: int(m.RenewDays), SubCa: m.SubCa, ClientAuth: m.ClientAuth}
}

func chainFromPb(m *pb.EnsureCertificateChain) chainSpec {
	return chainSpec{Cert: m.Cert, Ca: m.Ca, Chain: m.Chain, Key: m.Key, CaCopy: m.CaCopy, ChainMode: m.ChainMode}
}

func trustFromPb(m *pb.TrustCa) trustSpec {
	return trustSpec{Ca: m.Ca, Name: m.Name, AnchorsDeb: m.AnchorsDeb, AnchorsRpm: m.AnchorsRpm, Absent: m.Absent}
}

func serverCaFromPb(m *pb.FetchServerCa) serverCaSpec {
	return serverCaSpec{Host: m.Host, Port: int(m.Port), CaFile: m.CaFile, Trust: m.Trust, Hint: m.Hint,
		AnchorsDeb: m.AnchorsDeb, AnchorsRpm: m.AnchorsRpm}
}

// certActionPaths are the files an action names, for the role's path limits.
func certActionPaths(a *pb.CertAction) []string {
	switch x := a.Action.(type) {
	case *pb.CertAction_EnsureCa:
		return []string{x.EnsureCa.Dir + "/ca.key", x.EnsureCa.Dir + "/ca.crt"}
	case *pb.CertAction_EnsureServerCertificate:
		m := x.EnsureServerCertificate
		return nonEmpty(m.Key, m.Cert, m.CaCert, m.CaKey)
	case *pb.CertAction_EnsureRequest:
		return nonEmpty(x.EnsureRequest.Key, x.EnsureRequest.Csr)
	case *pb.CertAction_SignRequest:
		m := x.SignRequest
		return nonEmpty(m.Csr, m.Cert, m.CaCert, m.CaKey, m.CaCopy)
	case *pb.CertAction_EnsureChain:
		m := x.EnsureChain
		return nonEmpty(m.Cert, m.Ca, m.Chain, m.Key, m.CaCopy)
	case *pb.CertAction_TrustCa:
		m := x.TrustCa
		return nonEmpty(m.Ca, trustTarget(debTrustTool(), m.AnchorsDeb, m.AnchorsRpm, m.Name))
	case *pb.CertAction_FetchServerCa:
		m := x.FetchServerCa
		out := nonEmpty(m.CaFile)
		if m.Trust {
			out = append(out, trustTarget(debTrustTool(), m.AnchorsDeb, m.AnchorsRpm, "orphera-test-ca"))
		}
		return out
	}
	return nil
}

func nonEmpty(paths ...string) []string {
	var out []string
	for _, p := range paths {
		if p != "" {
			out = append(out, p)
		}
	}
	return out
}

// ---- the reads ----

func intArg(args map[string]string, name string) int {
	n, _ := strconv.Atoi(args[name])
	return n
}

func listArg(args map[string]string, name string) []string {
	if args[name] == "" {
		return nil
	}
	return strings.Split(args[name], "\n")
}

func certAnswer(ok bool, why string) map[string]string {
	if ok {
		return map[string]string{"ok": "yes", "why": ""}
	}
	return map[string]string{"ok": "no", "why": why}
}

// certObservation is the pb action an observation of kind describes, built from
// its target and args, or nil when the kind is not a certificate kind.
func certObservation(kind, target string, args map[string]string) *pb.CertAction {
	switch kind {
	case "x509_ca":
		return &pb.CertAction{Action: &pb.CertAction_EnsureCa{EnsureCa: &pb.EnsureCa{Dir: target}}}
	case "x509_server_cert":
		return &pb.CertAction{Action: &pb.CertAction_EnsureServerCertificate{EnsureServerCertificate: &pb.EnsureServerCertificate{
			Cert: target, Key: args["key"], CaCert: args["ca_cert"], CaKey: args["ca_key"],
			DnsNames: listArg(args, "dns_names"), IpAddresses: listArg(args, "ip_addresses"), RenewDays: int32(intArg(args, "renew_days"))}}}
	case "x509_request":
		return &pb.CertAction{Action: &pb.CertAction_EnsureRequest{EnsureRequest: &pb.EnsureCertificateRequest{Csr: target, Key: args["key"]}}}
	case "x509_signed":
		return &pb.CertAction{Action: &pb.CertAction_SignRequest{SignRequest: &pb.SignCertificateRequest{
			Cert: target, Csr: args["csr"], CaCert: args["ca_cert"], CaCopy: args["ca_copy"],
			DnsNames: listArg(args, "dns_names"), IpAddresses: listArg(args, "ip_addresses"), RenewDays: int32(intArg(args, "renew_days")),
			ClientAuth: args["client_auth"] == "yes"}}}
	case "x509_chain":
		return &pb.CertAction{Action: &pb.CertAction_EnsureChain{EnsureChain: &pb.EnsureCertificateChain{
			Chain: target, Cert: args["cert"], Ca: args["ca"], Key: args["key"], CaCopy: args["ca_copy"]}}}
	case "trusted_ca":
		return &pb.CertAction{Action: &pb.CertAction_TrustCa{TrustCa: &pb.TrustCa{
			Ca: target, Name: args["name"], AnchorsDeb: args["anchors_deb"], AnchorsRpm: args["anchors_rpm"],
			Absent: args["absent"] == "yes"}}}
	case "server_ca":
		host, port, ok := strings.Cut(target, ":")
		p, _ := strconv.Atoi(port)
		if !ok {
			p = 0
		}
		return &pb.CertAction{Action: &pb.CertAction_FetchServerCa{FetchServerCa: &pb.FetchServerCa{
			Host: host, Port: int32(p), CaFile: args["ca_file"], Trust: args["trust"] == "yes",
			AnchorsDeb: args["anchors_deb"], AnchorsRpm: args["anchors_rpm"]}}}
	}
	return nil
}

// observeCert answers whether the files a certificate item names are as the
// matching action would leave them: ok yes/no, and why. Nothing is changed and
// no key leaves the node.
func observeCert(kind, target string, args map[string]string) (map[string]string, error) {
	a := certObservation(kind, target, args)
	if a == nil {
		return nil, fmt.Errorf("unknown kind of observation: %q", kind)
	}
	switch x := a.Action.(type) {
	case *pb.CertAction_EnsureCa:
		c := caFromPb(x.EnsureCa)
		if err := needCleanPath("dir", c.Dir); err != nil {
			return nil, err
		}
		ok, why := checkCa(c)
		return certAnswer(ok == "yes", why), nil
	case *pb.CertAction_EnsureServerCertificate:
		s := serverCertFromPb(x.EnsureServerCertificate)
		if err := needCleanPaths(s.Key, s.Cert, s.CaCert); err != nil {
			return nil, err
		}
		return certAnswer(checkServerCert(s)), nil
	case *pb.CertAction_EnsureRequest:
		r := requestFromPb(x.EnsureRequest)
		if err := needCleanPaths(r.Key, r.Csr); err != nil {
			return nil, err
		}
		return certAnswer(checkRequest(r)), nil
	case *pb.CertAction_SignRequest:
		s := signFromPb(x.SignRequest)
		if err := needCleanPaths(s.Csr, s.Cert, s.CaCert); err != nil {
			return nil, err
		}
		return certAnswer(checkSigned(s)), nil
	case *pb.CertAction_EnsureChain:
		c := chainFromPb(x.EnsureChain)
		if err := needCleanPaths(c.Cert, c.Ca, c.Chain); err != nil {
			return nil, err
		}
		return certAnswer(checkChain(c)), nil
	case *pb.CertAction_TrustCa:
		t := trustFromPb(x.TrustCa)
		if err := t.validate(); err != nil {
			return nil, err
		}
		return certAnswer(checkTrusted(t)), nil
	case *pb.CertAction_FetchServerCa:
		f := serverCaFromPb(x.FetchServerCa)
		if err := f.validate(); err != nil {
			return nil, err
		}
		return certAnswer(checkServerCa(f)), nil
	}
	return nil, fmt.Errorf("unknown kind of observation: %q", kind)
}

func needCleanPaths(paths ...string) error {
	for _, p := range paths {
		if err := needCleanPath("path", p); err != nil {
			return err
		}
	}
	return nil
}
