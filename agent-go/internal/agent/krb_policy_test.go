// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"errors"
	"strings"
	"testing"
)

const krbPolicy = `default_role admin
role viewer facts,version
role deployer copy,packages
role admin all
paths deployer /srv/
kerberos_realm R.COM
kerberos_mode accept
kerberos_group orphera-viewers viewer
kerberos_group orphera-deployers deployer
kerberos_group orphera-deployers viewer
kerberos_group orphera-admins admin
`

func krbCaller(roleOU string, groups ...string) Caller {
	return Caller{
		Cert:    operatorCert("alice", roleOU, 7),
		Krb:     &KrbIdentity{Principal: "alice@R.COM", User: "alice", Groups: groups},
		KrbSeen: true,
	}
}

func withMode(mode string) string {
	return strings.Replace(krbPolicy, "kerberos_mode accept", "kerberos_mode "+mode, 1)
}

func TestKerberosPolicyParse(t *testing.T) {
	p, err := ParsePolicy(krbPolicy)
	if err != nil {
		t.Fatal(err)
	}
	if p.KrbRealm != "R.COM" || p.KrbMode != "accept" || !p.UsesKerberos() {
		t.Errorf("parsed %+v", p)
	}
	if got := strings.Join(p.RolesForGroups([]string{"staff", "orphera-deployers"}), ","); got != "deployer,viewer" {
		t.Errorf("roles of a group listed for two roles: %s", got)
	}
	if got := p.RolesForGroups([]string{"staff"}); len(got) != 0 {
		t.Errorf("roles of a group that is not listed: %v", got)
	}
	off, err := ParsePolicy("default_role admin\nrole admin all\nkerberos_mode off\n")
	if err != nil || off.UsesKerberos() {
		t.Errorf("mode off: %v %v", off, err)
	}
	for name, bad := range map[string]string{
		"mode needs a realm":          "default_role admin\nrole admin all\nkerberos_mode accept\nkerberos_group g admin\n",
		"mode needs a group":          "default_role admin\nrole admin all\nkerberos_realm R.COM\nkerberos_mode required\n",
		"unknown mode":                "default_role admin\nrole admin all\nkerberos_realm R.COM\nkerberos_mode strict\n",
		"group for an undefined role": "default_role admin\nrole admin all\nkerberos_realm R.COM\nkerberos_group g nobody\n",
		"bad realm":                   "default_role admin\nrole admin all\nkerberos_realm r.com\n",
		"bad group name":              "default_role admin\nrole admin all\nkerberos_group -x admin\n",
		"group line too short":        "default_role admin\nrole admin all\nkerberos_group g\n",
	} {
		if _, err := ParsePolicy(bad); err == nil {
			t.Errorf("%s: accepted", name)
		}
	}
}

func TestDecideKerberos(t *testing.T) {
	deployer := krbCaller("viewer", "staff", "orphera-deployers") // the certificate says viewer; the groups say deployer and viewer
	cases := []struct {
		name   string
		policy string
		caller Caller
		method string
		allow  bool
		why    string
	}{
		{"accept: the groups give the roles, not the certificate", krbPolicy, deployer, "Install", true, ""},
		{"accept: a role the groups give may not do more", krbPolicy, deployer, "ExecuteCommand", false, "operation run"},
		{"accept: any of several roles may", krbPolicy, deployer, "GatherFacts", true, ""},
		{"accept: admin by group", krbPolicy, krbCaller("viewer", "orphera-admins"), "ExecuteCommand", true, ""},
		{"accept: no group, no role", krbPolicy, krbCaller("admin", "staff"), "GatherFacts", false, "has no role on this node"},
		{"accept: a ticket cannot be lifted by the certificate's role", krbPolicy, krbCaller("admin", "orphera-viewers"), "ExecuteCommand", false, "operation run"},
		{"accept: no ticket falls back to the certificate", krbPolicy, Caller{Cert: operatorCert("bob", "viewer", 8), KrbSeen: true}, "GatherFacts", true, ""},
		{"accept: no ticket, the certificate's role applies", krbPolicy, Caller{Cert: operatorCert("bob", "viewer", 8), KrbSeen: true}, "ExecuteCommand", false, "role 'viewer'"},
		{"accept: a ticket that was not accepted never falls back", krbPolicy,
			Caller{Cert: operatorCert("carol", "admin", 3), KrbErr: errors.New("clock skew too great"), KrbSeen: true}, "GatherFacts", false, "was not accepted (clock skew too great)"},
		{"accept: a ticket from another realm", krbPolicy,
			Caller{Cert: operatorCert("a", "admin", 3), Krb: &KrbIdentity{Principal: "alice@OTHER.COM", User: "alice", Groups: []string{"orphera-admins"}}, KrbSeen: true}, "GatherFacts", false, "not in the policy's realm R.COM"},
		{"required: a ticket works", withMode("required"), deployer, "Install", true, ""},
		{"required: no ticket is refused, whatever the certificate", withMode("required"),
			Caller{Cert: operatorCert("carol", "admin", 3), KrbSeen: true}, "GatherFacts", false, "requires a Kerberos ticket"},
		{"required: the orchestrator's own certificate has no way round", withMode("required"),
			Caller{Cert: orchestratorCert(5), KrbSeen: true}, "ExecuteCommand", false, "requires a Kerberos ticket"},
		{"off: a ticket decides nothing", withMode("off"), krbCaller("viewer", "orphera-admins"), "ExecuteCommand", false, "role 'viewer'"},
		{"a policy with Kerberos on an agent that does not check tickets", krbPolicy,
			Caller{Cert: operatorCert("carol", "admin", 3)}, "GatherFacts", false, "does not check tickets"},
		{"a revoked certificate is refused even with a ticket", krbPolicy, krbCaller("viewer", "orphera-admins"), "GatherFacts", false, "revoked"},
	}
	for _, c := range cases {
		revoked := ""
		if strings.Contains(c.name, "revoked certificate") {
			revoked = "7\n"
		}
		d := DecideCaller(files(c.policy, revoked), c.caller, c.method)
		if d.Allow != c.allow {
			t.Errorf("%s: allow=%v (%s), want %v", c.name, d.Allow, d.Why, c.allow)
			continue
		}
		if c.why != "" && !strings.Contains(d.Why, c.why) {
			t.Errorf("%s: reason %q does not contain %q", c.name, d.Why, c.why)
		}
	}

	// A revoked principal, in the revoked file beside serial numbers.
	d := DecideCaller(files(krbPolicy, "7a\nAlice@R.COM\n"), krbCaller("viewer", "orphera-admins"), "GatherFacts")
	if d.Allow || !strings.Contains(d.Why, "principal alice@R.COM has been revoked") {
		t.Errorf("revoked principal: %+v", d)
	}
	// Another principal is not revoked by that line.
	other := krbCaller("viewer", "orphera-admins")
	other.Krb.Principal = "bob@R.COM"
	other.Krb.User = "bob"
	if d := DecideCaller(files(krbPolicy, "alice@r.com\n"), other, "GatherFacts"); !d.Allow {
		t.Errorf("another principal refused: %+v", d)
	}
}

func TestDecideKerberosNamesTheRoles(t *testing.T) {
	d := DecideCaller(files(krbPolicy, ""), krbCaller("viewer", "orphera-deployers"), "Install")
	if want := "operator=alice role=viewer krb=alice@R.COM groups=orphera-deployers as deployer,viewer"; d.Who != want {
		t.Errorf("who: %q, want %q", d.Who, want)
	}
}

func TestPathDeniedByRoles(t *testing.T) {
	// deployer is limited to /srv/, viewer has no paths, so a caller holding both
	// is not limited (any role that may, may).
	both := krbCaller("viewer", "orphera-deployers")
	if err := pathDeniedBy(files(krbPolicy, ""), both, "/etc/shadow"); err != nil {
		t.Errorf("a caller with a role that has no paths was limited: %v", err)
	}
	limited := Caller{Cert: operatorCert("a", "viewer", 9), KrbSeen: true,
		Krb: &KrbIdentity{Principal: "alice@R.COM", User: "alice", Groups: []string{"orphera-deployers"}}}
	policy := strings.Replace(krbPolicy, "kerberos_group orphera-deployers viewer\n", "", 1)
	if err := pathDeniedBy(files(policy, ""), limited, "/srv/site/a"); err != nil {
		t.Errorf("inside the role's path: %v", err)
	}
	if err := pathDeniedBy(files(policy, ""), limited, "/etc/shadow"); err == nil {
		t.Error("outside the role's path was allowed")
	}
}

func TestKerberosPolicyProblem(t *testing.T) {
	k := &Kerberos{Realm: "R.COM"}
	if why := KerberosPolicyProblem(PolicyFiles{}, nil); why != "" {
		t.Errorf("no policy: %s", why)
	}
	if why := KerberosPolicyProblem(files(testPolicy, ""), nil); why != "" {
		t.Errorf("a policy with no Kerberos: %s", why)
	}
	if why := KerberosPolicyProblem(files(withMode("off"), ""), nil); why != "" {
		t.Errorf("mode off: %s", why)
	}
	if why := KerberosPolicyProblem(files(krbPolicy, ""), k); why != "" {
		t.Errorf("Kerberos set up: %s", why)
	}
	if why := KerberosPolicyProblem(files(krbPolicy, ""), nil); !strings.Contains(why, "ORPHERA_KERBEROS is not on") || !strings.Contains(why, "--realm R.COM") {
		t.Errorf("not set up: %q", why)
	}
	if why := KerberosPolicyProblem(files(krbPolicy, ""), &Kerberos{Realm: "OTHER.COM"}); !strings.Contains(why, "realm R.COM") {
		t.Errorf("another realm: %q", why)
	}
	if why := KerberosPolicyProblem(files("rubbish\n", ""), nil); why != "" {
		t.Errorf("an unparseable policy is refused call by call, not at start: %q", why)
	}
}

// The ticket is checked once per call, however many times the call's path is
// looked at afterwards (the replay cache refuses a second look).
func TestCallerIsCheckedOnce(t *testing.T) {
	v := &countingVerifier{principal: "alice@R.COM"}
	EnableKerberos(krbWith(v))
	defer EnableKerberos(nil)
	ctx, c := withCaller(ctxWithTicket([]byte("a")))
	if c.Krb == nil || !c.KrbSeen {
		t.Fatalf("caller: %+v", c)
	}
	for range 3 {
		if got := callerFrom(ctx); got.Krb == nil || got.Krb.Principal != "alice@R.COM" {
			t.Errorf("callerFrom: %+v", got)
		}
	}
	if v.calls != 1 {
		t.Errorf("the ticket was checked %d times, want 1", v.calls)
	}
	if got := callerFrom(ctxWithTicket([]byte("a"))); got.Krb != nil || v.calls != 1 {
		t.Errorf("a context that went through no interceptor must not check a ticket: %+v, %d checks", got, v.calls)
	}
}

type countingVerifier struct {
	principal string
	calls     int
}

func (c *countingVerifier) Verify([]byte) (string, error) { c.calls++; return c.principal, nil }
