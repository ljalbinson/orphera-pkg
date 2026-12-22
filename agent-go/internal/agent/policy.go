// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"context"
	"crypto/x509"
	"errors"
	"fmt"
	"log"
	"math/big"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"sort"
	"strings"

	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
)

// The access policy of this node: /etc/orphera-agent/policy, made for the node
// by `orphera issue-policy` from config/access.yaml. The Scala agent reads the
// same file and applies the same table (common Policy.scala); keep the two the
// same.
//
//	default_role admin            # the role of a certificate with no role in it
//	role viewer facts,version     # operations, comma-separated
//	role deployer copy,fetch
//	paths deployer /etc/ceph/,/srv/   # the calls that name a file (copy, check-file, fetch, observe, apply-files, apply-access, apply-openstack, apply-certs, apply-fetch) only under these
//	limit deployer packages ceph-*,chrony   # apply-access, apply-software, apply-database and apply-containers only on these names (limits.go): kind is users, groups, usergroups, packages, units, databases, sqlusers, containers or images
//	role admin all
//	kerberos_realm LJALBINSON.COM     # tickets of this realm; with the two lines below (K2, docs/KERBEROS-AUTHZ-DESIGN.md)
//	kerberos_mode accept              # off (default) | accept | required
//	kerberos_group orphera-deployers deployer   # a caller in this IPA group holds this role; a group may be listed for several roles
//
// A node with no policy file allows every call, as before. With one, a call is
// allowed only to a role that lists an operation containing it.

// PolicyPath and RevokedPath are relative to /etc/orphera-agent, the service's
// working directory.
const (
	PolicyPath  = "policy"
	RevokedPath = "revoked"
	allOps      = "all"
)

// Operations are the operations a policy may name, each a fixed set of agent
// calls (bare method names). A call in no operation is allowed only by "all".
var Operations = map[string][]string{
	"facts":            {"GatherFacts"},
	"version":          {"GetVersion"},
	"uptime":           {"GetUptime"},
	"thread-info":      {"GetThreadInfo"},
	"check-file":       {"CheckFile"},
	"observe":          {"ObserveNode"},
	"apply-files":      {"ApplyFiles"},
	"apply-access":     {"ApplyAccess"},
	"apply-software":   {"ApplySoftware"},
	"apply-database":   {"ApplyDatabase"},
	"apply-rabbit":     {"ApplyRabbit"},
	"apply-containers": {"ApplyContainers"},
	"apply-keystone":   {"ApplyKeystone"},
	"apply-openstack":  {"ApplyOpenstack"},
	"apply-certs":      {"ApplyCerts"},
	"apply-fetch":      {"ApplyFetch"},
	"apply-ironic":     {"ApplyIronic"},
	"fetch":            {"RemoteFetchFile"},
	"copy":             {"CopyFile", "CheckFile"},
	"packages":         {"Install", "Remove", "RunAutoRemove", "RunDistUpgrade", "InstallDebPackage"},
	"run":              {"ExecuteCommand"},
	"reboot":           {"TriggerReboot"},
	"shutdown":         {"TriggerShutdown"},
	"network":          {"ReloadNetwork", "ConfirmNetwork"},
}

// Policy is what each role may do on this node.
type Policy struct {
	DefaultRole string
	Roles       map[string]map[string]bool
	// Paths limits a role's CopyFile, CheckFile and RemoteFetchFile to these
	// prefixes. A role with no entry is not limited.
	Paths map[string][]string
	// Limits is, per role and kind (users, groups, usergroups, packages,
	// units, databases, sqlusers, containers, images), the names that role's
	// apply-access, apply-software, apply-database and apply-containers calls
	// may act on (limits.go). A role or kind with no entry is not limited.
	Limits map[string]map[string][]string
	// Kerberos (K2): the realm tickets must be from, the mode ("" or "off":
	// tickets decide nothing; "accept": a call with a ticket takes its roles
	// from the caller's groups, one without falls back to the certificate's
	// role; "required": a ticket is needed and the certificate's role is not
	// used) and the group to role table.
	KrbRealm  string
	KrbMode   string
	KrbGroups map[string][]string
}

// UsesKerberos is whether tickets decide anything on this node.
func (p *Policy) UsesKerberos() bool { return p.KrbMode == "accept" || p.KrbMode == "required" }

// RolesForGroups are the roles the groups give, sorted, each once.
func (p *Policy) RolesForGroups(groups []string) []string {
	seen := map[string]bool{}
	for _, g := range groups {
		for _, r := range p.KrbGroups[g] {
			seen[r] = true
		}
	}
	roles := make([]string, 0, len(seen))
	for r := range seen {
		roles = append(roles, r)
	}
	sort.Strings(roles)
	return roles
}

// krbGroupName is what an IPA group name may be in a policy line.
var krbGroupName = regexp.MustCompile(`^[A-Za-z0-9_][A-Za-z0-9_.-]{0,63}$`)

func operationOf(method string) string {
	names := make([]string, 0, len(Operations))
	for name := range Operations {
		names = append(names, name)
	}
	sort.Strings(names)
	for _, name := range names {
		for _, m := range Operations[name] {
			if m == method {
				return name
			}
		}
	}
	return "(none)"
}

func opsAllow(ops map[string]bool, method string) bool {
	for op := range ops {
		for _, m := range Operations[op] {
			if m == method {
				return true
			}
		}
	}
	return false
}

// Refusal says why role may not make the call method (its bare name), or is ""
// when it may.
func (p *Policy) Refusal(role, method string) string {
	ops, ok := p.Roles[role]
	if !ok {
		return fmt.Sprintf("role '%s' is not in this node's access policy", role)
	}
	if ops[allOps] || opsAllow(ops, method) {
		return ""
	}
	names := make([]string, 0, len(ops))
	for op := range ops {
		names = append(names, op)
	}
	sort.Strings(names)
	return fmt.Sprintf("role '%s' may not make the call %s (operation %s); it may: %s",
		role, method, operationOf(method), strings.Join(names, ", "))
}

// PathRefusal says why role may not use path with copy, check-file or fetch,
// or is "" when it may: the role has no paths, or path is one of them or under
// one, after making it absolute, resolving "..", and following symbolic links
// (as isProtected does), so another name for the same place counts too.
func (p *Policy) PathRefusal(role, path string) string {
	prefixes := p.Paths[role]
	if len(prefixes) == 0 {
		return ""
	}
	resolved := resolvePath(path)
	sep := string(filepath.Separator)
	for _, pre := range prefixes {
		d := realPath(pre)
		if d == sep || resolved == d || strings.HasPrefix(resolved, d+sep) {
			return ""
		}
	}
	return fmt.Sprintf("role '%s' may reach files only under %s; %s is outside",
		role, strings.Join(prefixes, ", "), path)
}

// pathDeniedBy is nil when the caller may use path with copy, check-file or
// fetch, else the refusal to send: it may when any of its roles may. The
// interceptor has already refused a caller with no role or a policy that does
// not parse, so those are not refused again here.
func pathDeniedBy(files PolicyFiles, c Caller, path string) error {
	if !files.Present || c.Cert == nil {
		return nil
	}
	p, err := ParsePolicy(files.Policy)
	if err != nil {
		return nil
	}
	roles, why := p.rolesOf(files, c)
	if why != "" {
		return nil
	}
	var reasons []string
	for _, role := range roles {
		w := p.PathRefusal(role, path)
		if w == "" {
			return nil
		}
		reasons = append(reasons, w)
	}
	why = strings.Join(reasons, "; ")
	log.Printf("path %s as %s REFUSED: %s", c.who(), strings.Join(roles, ","), why)
	return status.Error(codes.PermissionDenied, "refused: "+why)
}

// pathDenied is pathDeniedBy for the caller of ctx, by this node's policy.
func pathDenied(ctx context.Context, path string) error {
	return pathDeniedBy(ReadPolicyFiles(PolicyPath, RevokedPath), callerFrom(ctx), path)
}

// ParsePolicy reads the file; an agent with a file it cannot parse refuses
// every call rather than allowing them.
func ParsePolicy(text string) (*Policy, error) {
	p := &Policy{Roles: map[string]map[string]bool{}, Paths: map[string][]string{}, Limits: map[string]map[string][]string{}, KrbGroups: map[string][]string{}}
	for _, raw := range strings.Split(text, "\n") {
		line := raw
		if i := strings.Index(line, "#"); i >= 0 {
			line = line[:i]
		}
		fields := strings.Fields(line)
		if len(fields) == 0 {
			continue
		}
		switch {
		case len(fields) == 2 && fields[0] == "default_role" && validName.MatchString(fields[1]):
			p.DefaultRole = fields[1]
		case len(fields) == 3 && fields[0] == "role" && validName.MatchString(fields[1]):
			ops := map[string]bool{}
			for _, op := range strings.Split(fields[2], ",") {
				op = strings.TrimSpace(op)
				if op == "" {
					continue
				}
				if _, known := Operations[op]; !known && op != allOps {
					return nil, fmt.Errorf("role %s: unknown operation %s", fields[1], op)
				}
				ops[op] = true
			}
			if len(ops) == 0 {
				return nil, fmt.Errorf("role %s has no operations", fields[1])
			}
			p.Roles[fields[1]] = ops
		case len(fields) == 3 && fields[0] == "paths" && validName.MatchString(fields[1]):
			if _, ok := p.Roles[fields[1]]; !ok {
				return nil, fmt.Errorf("paths for role %s, which is not defined above it", fields[1])
			}
			if _, again := p.Paths[fields[1]]; again {
				return nil, fmt.Errorf("role %s has two paths lines", fields[1])
			}
			var prefixes []string
			for _, pre := range strings.Split(fields[2], ",") {
				pre = strings.TrimSpace(pre)
				if pre == "" {
					continue
				}
				if !strings.HasPrefix(pre, "/") {
					return nil, fmt.Errorf("role %s: the path %s is not absolute", fields[1], pre)
				}
				prefixes = append(prefixes, pre)
			}
			if len(prefixes) == 0 {
				return nil, fmt.Errorf("role %s has no paths", fields[1])
			}
			p.Paths[fields[1]] = prefixes
		case len(fields) == 4 && fields[0] == "limit" && validName.MatchString(fields[1]):
			if err := p.addLimit(fields[1], fields[2], fields[3]); err != nil {
				return nil, err
			}
		case len(fields) == 2 && fields[0] == "kerberos_realm" && validRealm.MatchString(fields[1]):
			p.KrbRealm = fields[1]
		case len(fields) == 2 && fields[0] == "kerberos_mode" && (fields[1] == "off" || fields[1] == "accept" || fields[1] == "required"):
			p.KrbMode = fields[1]
		case len(fields) == 3 && fields[0] == "kerberos_group" && krbGroupName.MatchString(fields[1]) && validName.MatchString(fields[2]):
			if _, ok := p.Roles[fields[2]]; !ok {
				return nil, fmt.Errorf("kerberos_group %s: the role %s is not defined above it", fields[1], fields[2])
			}
			if !slices.Contains(p.KrbGroups[fields[1]], fields[2]) {
				p.KrbGroups[fields[1]] = append(p.KrbGroups[fields[1]], fields[2])
			}
		default:
			return nil, fmt.Errorf("cannot read the policy line: %s", strings.TrimSpace(raw))
		}
	}
	if p.DefaultRole == "" {
		return nil, errors.New("the policy has no default_role line")
	}
	if p.UsesKerberos() {
		if p.KrbRealm == "" {
			return nil, fmt.Errorf("kerberos_mode %s needs a kerberos_realm line", p.KrbMode)
		}
		if len(p.KrbGroups) == 0 {
			return nil, fmt.Errorf("kerberos_mode %s needs at least one kerberos_group line, or nobody has a role", p.KrbMode)
		}
	}
	return p, nil
}

func normaliseSerial(hex string) string {
	n, ok := new(big.Int).SetString(strings.TrimPrefix(hex, "0x"), 16)
	if !ok {
		return hex
	}
	return n.Text(16)
}

// ParseRevoked reads a revoked file: serial numbers in hexadecimal, one per
// line, "#" starts a comment.
func ParseRevoked(text string) map[string]bool {
	out := map[string]bool{}
	for _, raw := range strings.Split(text, "\n") {
		line := raw
		if i := strings.Index(line, "#"); i >= 0 {
			line = line[:i]
		}
		line = strings.ToLower(strings.TrimSpace(line))
		if line != "" {
			out[normaliseSerial(line)] = true
		}
	}
	return out
}

// RoleOf is the role a caller's certificate gives: the OU of an operator
// certificate; defaultRole for one with no OU at all (the orchestrator's own).
// One with an OU that is not a valid operator and role has none: refused.
func RoleOf(c *x509.Certificate, defaultRole string) (string, error) {
	if len(c.Subject.OrganizationalUnit) == 1 && validName.MatchString(c.Subject.CommonName) &&
		validName.MatchString(c.Subject.OrganizationalUnit[0]) {
		return c.Subject.OrganizationalUnit[0], nil
	}
	if len(c.Subject.OrganizationalUnit) > 0 {
		return "", fmt.Errorf("the client certificate %s names no valid operator and role", c.Subject.String())
	}
	return defaultRole, nil
}

// Decision is whether a call may go ahead, and who made it.
type Decision struct {
	Allow bool
	Who   string
	Why   string
}

// WhoKey is the response trailer in which the agent tells the caller who it
// took the caller to be and what it decided (`orphera whoami`): the words of its
// own log line, for this call only, so it shows a caller nothing but itself. It is
// there for a refused call too.
const WhoKey = "orphera-who"

// WhoText is the log line's words for d, as printable ASCII (a header value may
// hold nothing else) and not too long.
func WhoText(d Decision) string {
	text := d.Who + " allowed"
	if !d.Allow {
		text = d.Who + " REFUSED: " + d.Why
	}
	out := make([]rune, 0, len(text))
	for _, r := range text {
		if r < 0x20 || r > 0x7e {
			r = '?'
		}
		out = append(out, r)
		if len(out) == 1000 {
			break
		}
	}
	return string(out)
}

// PolicyFiles are the policy and the revoked list as text. Present is false
// when the node has no policy (every call is then allowed, as before).
type PolicyFiles struct {
	Present bool
	Policy  string
	Revoked string
}

// ReadPolicyFiles reads them. A policy that is there but cannot be read is
// returned as an empty text, which does not parse, so every call is refused
// rather than allowed.
func ReadPolicyFiles(policyPath, revokedPath string) PolicyFiles {
	if _, err := os.Stat(policyPath); err != nil {
		if os.IsNotExist(err) {
			return PolicyFiles{}
		}
		return PolicyFiles{Present: true}
	}
	policy, err := os.ReadFile(policyPath)
	if err != nil {
		return PolicyFiles{Present: true}
	}
	revoked, err := os.ReadFile(revokedPath)
	if err != nil && !os.IsNotExist(err) {
		return PolicyFiles{Present: true}
	}
	return PolicyFiles{Present: true, Policy: string(policy), Revoked: string(revoked)}
}

// Caller is who made a call: the certificate its connection presented, and the
// Kerberos ticket it carried, if the agent checks tickets. A ticket is checked
// once per call (the replay cache refuses a second look at the same one), so the
// interceptor makes the Caller and keeps it with the call's context.
type Caller struct {
	Cert    *x509.Certificate
	Krb     *KrbIdentity // the ticket, when one was sent and accepted
	KrbErr  error        // why a ticket that was sent was not accepted
	KrbSeen bool         // this agent checks tickets (ORPHERA_KERBEROS)
}

func (c Caller) who() string {
	who := "no client certificate"
	if c.Cert != nil {
		who = DescribeCert(c.Cert)
	}
	switch {
	case c.KrbErr != nil:
		who += " krb=REJECTED(" + c.KrbErr.Error() + ")"
	case c.Krb != nil:
		who += " " + c.Krb.Describe()
	}
	return who
}

type callerKey struct{}

// withCaller checks the call's certificate and ticket and keeps the result with
// the context, for the handlers that check a path later.
func withCaller(ctx context.Context) (context.Context, Caller) {
	k := kerberos.Load()
	c := Caller{Cert: peerCertificate(ctx), KrbSeen: k != nil}
	c.Krb, c.KrbErr = Identify(ctx, k)
	return context.WithValue(ctx, callerKey{}, c), c
}

// callerFrom is the Caller withCaller kept; a context that has none (a handler
// called directly, in a test) gives the certificate alone.
func callerFrom(ctx context.Context) Caller {
	if c, ok := ctx.Value(callerKey{}).(Caller); ok {
		return c
	}
	return Caller{Cert: peerCertificate(ctx)}
}

// rolesOf are the roles a caller holds on this node, or why it holds none.
// With Kerberos off (the default) it is the role in the certificate, as before.
// In accept mode a call with a ticket takes its roles from the ticket's groups,
// and one without falls back to the certificate; a ticket that was sent and not
// accepted is refused and never falls back, so a bad ticket is not a way round
// the groups. In required mode there is no fallback at all.
func (p *Policy) rolesOf(files PolicyFiles, c Caller) ([]string, string) {
	if c.Cert == nil {
		return nil, "no client certificate, so no role"
	}
	revoked := ParseRevoked(files.Revoked)
	if revoked[c.Cert.SerialNumber.Text(16)] {
		return nil, "the client certificate has been revoked"
	}
	if p.UsesKerberos() {
		switch {
		case !c.KrbSeen:
			return nil, "this node's access policy uses Kerberos (" + p.KrbMode + "), but its agent does not check tickets " +
				"(ORPHERA_KERBEROS is not on in /etc/orphera-agent/agent.env); every call is refused until it does or the policy changes"
		case c.KrbErr != nil:
			return nil, fmt.Sprintf("the Kerberos ticket was not accepted (%v)", c.KrbErr)
		case c.Krb != nil:
			if !strings.HasSuffix(c.Krb.Principal, "@"+p.KrbRealm) {
				return nil, fmt.Sprintf("the ticket's principal %s is not in the policy's realm %s", c.Krb.Principal, p.KrbRealm)
			}
			if revoked[strings.ToLower(c.Krb.Principal)] {
				return nil, fmt.Sprintf("the principal %s has been revoked", c.Krb.Principal)
			}
			roles := p.RolesForGroups(c.Krb.Groups)
			if len(roles) == 0 {
				groups := make([]string, 0, len(p.KrbGroups))
				for g := range p.KrbGroups {
					groups = append(groups, g)
				}
				sort.Strings(groups)
				return nil, fmt.Sprintf("%s has no role on this node (not in any of the groups %s)", c.Krb.User, strings.Join(groups, ", "))
			}
			return roles, ""
		case p.KrbMode == "required":
			return nil, "this node requires a Kerberos ticket and the call carried none (kinit, then ORPHERA_KERBEROS=1)"
		}
	}
	role, err := RoleOf(c.Cert, p.DefaultRole)
	if err != nil {
		return nil, err.Error()
	}
	return []string{role}, ""
}

// Decide says whether the call method (its bare name) may go ahead for a caller
// that has only a certificate.
func Decide(files PolicyFiles, cert *x509.Certificate, method string) Decision {
	return DecideCaller(files, Caller{Cert: cert}, method)
}

// DecideCaller says whether the call method (its bare name) may go ahead for c.
// With several roles (a caller in several groups) it may when any role may.
func DecideCaller(files PolicyFiles, c Caller, method string) Decision {
	who := c.who()
	if !files.Present {
		return Decision{Allow: true, Who: who}
	}
	p, err := ParsePolicy(files.Policy)
	if err != nil {
		return Decision{Who: who, Why: fmt.Sprintf("this node's access policy cannot be read (%v); every call is refused until it is fixed", err)}
	}
	roles, why := p.rolesOf(files, c)
	if why != "" {
		return Decision{Who: who, Why: why}
	}
	who += " as " + strings.Join(roles, ",")
	var reasons []string
	for _, role := range roles {
		w := p.Refusal(role, method)
		if w == "" {
			return Decision{Allow: true, Who: who}
		}
		reasons = append(reasons, w)
	}
	return Decision{Who: who, Why: strings.Join(reasons, "; ")}
}

// KerberosPolicyProblem is why the agent should not start: the node's policy
// uses Kerberos and the agent is not set up for it, or is set up for another
// realm. "" when there is none.
func KerberosPolicyProblem(files PolicyFiles, k *Kerberos) string {
	if !files.Present {
		return ""
	}
	p, err := ParsePolicy(files.Policy)
	if err != nil || !p.UsesKerberos() {
		return ""
	}
	switch {
	case k == nil:
		return "Refusing to start: this node's access policy (/etc/orphera-agent/policy) uses Kerberos (kerberos_mode " + p.KrbMode +
			"), but ORPHERA_KERBEROS is not on in /etc/orphera-agent/agent.env. Run: utils/set-agent-kerberos.sh --nodes <this node> --realm " +
			p.KrbRealm + ", or take Kerberos out of the policy"
	case k.Realm != p.KrbRealm:
		return "Refusing to start: this node's access policy is for the Kerberos realm " + p.KrbRealm + " but ORPHERA_KERBEROS_REALM is " + k.Realm
	}
	return ""
}
