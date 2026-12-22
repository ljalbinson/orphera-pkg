// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"strings"
	"testing"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
)

const limitPolicyText = `default_role admin
role deployer facts,observe,apply-access,apply-software
limit deployer packages ceph-*,chrony
limit deployer units ceph-*,chronyd.service
limit deployer users ceph,svc-*
limit deployer groups ceph
limit deployer usergroups ceph,svc
role softer facts,apply-software
role other facts,observe
role open facts,apply-access,apply-software
role admin all
`

func TestParseLimits(t *testing.T) {
	p, err := ParsePolicy(limitPolicyText)
	if err != nil {
		t.Fatal(err)
	}
	if got := strings.Join(p.Limits["deployer"]["packages"], "|"); got != "ceph-*|chrony" {
		t.Errorf("packages: %q", got)
	}
	if len(p.Limits["open"]) != 0 {
		t.Errorf("a role with no line is not limited: %v", p.Limits["open"])
	}
	// What is wrong is said, and an agent with such a file refuses every call.
	for text, want := range map[string]string{
		"limit nobody users a\n":                           "not defined above it",
		"role r facts\nlimit r colours red\n":              "unknown limit kind colours",
		"role r facts\nlimit r users a\nlimit r users b\n": "two limit lines for users",
		"role r facts\nlimit r users *\n":                  "not a usable limit pattern",
		"role r facts\nlimit r users a*b\n":                "not a usable limit pattern",
		"role r facts\nlimit r users a b\n":                "cannot read the policy line",
		"role r facts\nlimit r users ,\n":                  "no patterns for users",
		"role r facts\nlimit r users /etc/x\n":             "not a usable limit pattern",
	} {
		_, err := ParsePolicy("default_role r\n" + text)
		if err == nil || !strings.Contains(err.Error(), want) {
			t.Errorf("%q: want %q, got %v", text, want, err)
		}
	}
}

func TestLimitMatches(t *testing.T) {
	for _, c := range []struct {
		pat, name string
		want      bool
	}{
		{"ceph-*", "ceph-common", true},
		{"ceph-*", "ceph-", true},
		{"ceph-*", "ceph", false},
		{"ceph-*", "xceph-common", false},
		{"chrony", "chrony", true},
		{"chrony", "chrony-extra", false},
		{"chronyd.service", "chronyd", false},
		{"ceph", "Ceph", false},
	} {
		if got := limitMatches(c.pat, c.name); got != c.want {
			t.Errorf("%s vs %s: %v", c.pat, c.name, got)
		}
	}
}

func installNeed(name string) []limitNeed {
	return softwareNeeds(&pb.SoftwareAction{Action: &pb.SoftwareAction_PackageInstall{PackageInstall: &pb.PackageInstall{Name: name}}})
}

// The refusal says the role, the limit and the name; a provoked refusal is
// asserted here, not left as an error in a passing run.
func TestLimitDeniedBy(t *testing.T) {
	captureRefusals(t)
	deployer := Caller{Cert: operatorCert("alice", "deployer", 1)}
	f := files(limitPolicyText, "")
	call := func(c Caller, method string, n []limitNeed) error { return limitDeniedBy(f, c, method, n) }

	if err := call(deployer, "ApplySoftware", installNeed("ceph-common")); err != nil {
		t.Errorf("a listed package was refused: %v", err)
	}
	err := call(deployer, "ApplySoftware", installNeed("openssh-server"))
	if status.Code(err) != codes.PermissionDenied ||
		!strings.Contains(err.Error(), "refused: role 'deployer' may install or remove only the packages ceph-*, chrony; openssh-server is not one of them") {
		t.Errorf("an unlisted package: %v", err)
	}
	// One name among several that is not listed refuses the call.
	both := append(installNeed("chrony"), installNeed("telnetd")...)
	if err := call(deployer, "ApplySoftware", both); err == nil || !strings.Contains(err.Error(), "telnetd is not one of them") {
		t.Errorf("one bad name among two: %v", err)
	}
	// Units, users, groups and the groups of a user.
	for _, c := range []struct {
		n    []limitNeed
		want string
	}{
		{needs("units", "ssh.service"), "may control only the units ceph-*, chronyd.service; ssh.service is not one of them"},
		{needs("users", "bob"), "may change only the users ceph, svc-*; bob is not one of them"},
		{needs("groups", "ops"), "may change only the groups ceph; ops is not one of them"},
		{needs("usergroups", "ops"), "may give a user only the groups ceph, svc; ops is not one of them"},
	} {
		method := "ApplyAccess"
		if c.n[0].kind == "units" {
			method = "ApplySoftware"
		}
		if err := call(deployer, method, c.n); err == nil || !strings.Contains(err.Error(), c.want) {
			t.Errorf("%v: %v", c.n, err)
		}
	}
	if err := call(deployer, "ApplyAccess", needs("users", "svc-web")); err != nil {
		t.Errorf("svc-* matches svc-web: %v", err)
	}
	// A kind a role has no line for is not limited; neither is a role with none.
	if err := call(Caller{Cert: operatorCert("bob", "open", 2)}, "ApplySoftware", installNeed("anything")); err != nil {
		t.Errorf("role open: %v", err)
	}
	if err := call(Caller{Cert: orchestratorCert(3)}, "ApplySoftware", installNeed("anything")); err != nil {
		t.Errorf("default role admin has no limit lines: %v", err)
	}
	// No policy, an unparseable one and no certificate are the interceptor's.
	if err := limitDeniedBy(PolicyFiles{}, deployer, "ApplySoftware", installNeed("x")); err != nil {
		t.Errorf("no policy: %v", err)
	}
	if err := limitDeniedBy(files("rubbish\n", ""), deployer, "ApplySoftware", installNeed("x")); err != nil {
		t.Errorf("unparseable: %v", err)
	}
	if err := call(Caller{}, "ApplySoftware", installNeed("x")); err != nil {
		t.Errorf("no certificate: %v", err)
	}
}

// A role that may not make the call does not make it unlimited: the caller in
// groups deployer and other may install only what deployer allows, since other
// has no apply-software and so no say in it.
func TestLimitDeniedByTwoRoles(t *testing.T) {
	captureRefusals(t)
	text := limitPolicyText + "kerberos_realm TEST.EXAMPLE\nkerberos_mode accept\n" +
		"kerberos_group g-dep deployer\nkerberos_group g-oth other\nkerberos_group g-open open\n"
	cert := operatorCert("alice", "deployer", 1)
	krb := func(groups ...string) Caller {
		return Caller{Cert: cert, KrbSeen: true, Krb: &KrbIdentity{Principal: "alice@TEST.EXAMPLE", User: "alice", Groups: groups}}
	}
	f := files(text, "")
	if err := limitDeniedBy(f, krb("g-dep", "g-oth"), "ApplySoftware", installNeed("telnetd")); err == nil {
		t.Error("a role without the operation made the call unlimited")
	}
	if err := limitDeniedBy(f, krb("g-dep", "g-open"), "ApplySoftware", installNeed("telnetd")); err != nil {
		t.Errorf("a second role that may make the call, with no limit, was refused: %v", err)
	}
	// Two limited roles: a name either allows is allowed.
	two := text + "role second facts,apply-software\nlimit second packages telnetd\nkerberos_group g-two second\n"
	if err := limitDeniedBy(files(two, ""), krb("g-dep", "g-two"), "ApplySoftware", installNeed("telnetd")); err != nil {
		t.Errorf("allowed by one of two limited roles: %v", err)
	}
	err := limitDeniedBy(files(two, ""), krb("g-dep", "g-two"), "ApplySoftware", installNeed("sshd"))
	if err == nil || !strings.Contains(err.Error(), "role 'deployer'") || !strings.Contains(err.Error(), "role 'second'") {
		t.Errorf("both roles named in the refusal: %v", err)
	}
}

func TestAccessAndSoftwareNeeds(t *testing.T) {
	str := func(n []limitNeed) string {
		var s []string
		for _, x := range n {
			s = append(s, x.kind+":"+x.name)
		}
		return strings.Join(s, ",")
	}
	for _, c := range []struct {
		a    *pb.AccessAction
		want string
	}{
		{createUserA(&pb.CreateUser{Name: "u", Group: "g", Groups: []string{"a", "b"}}), "users:u,usergroups:g,usergroups:a,usergroups:b"},
		{createUserA(&pb.CreateUser{Name: "u"}), "users:u"},
		{modifyUserA(&pb.ModifyUser{Name: "u", AddGroups: []string{"a"}}), "users:u,usergroups:a"},
		{deleteUserA("u"), "users:u"},
		{createGroupA(&pb.CreateGroup{Name: "g"}), "groups:g"},
		{modifyGroupA(&pb.ModifyGroup{Name: "g"}), "groups:g"},
		{deleteGroupA("g"), "groups:g"},
		{&pb.AccessAction{Action: &pb.AccessAction_AddAuthorizedKey{AddAuthorizedKey: &pb.AddAuthorizedKey{User: "u"}}}, "users:u"},
		{&pb.AccessAction{Action: &pb.AccessAction_RemoveAuthorizedKey{RemoveAuthorizedKey: &pb.RemoveAuthorizedKey{User: "u"}}}, "users:u"},
		{&pb.AccessAction{Action: &pb.AccessAction_Unmount{Unmount: &pb.Unmount{}}}, ""},
	} {
		if got := str(accessNeeds(c.a)); got != c.want {
			t.Errorf("%v: %q, want %q", c.a, got, c.want)
		}
	}
	for _, c := range []struct {
		a    *pb.SoftwareAction
		want string
	}{
		{installA("p", "1", false), "packages:p"},
		{removeA("p"), "packages:p"},
		{unitA("u.service", "start"), "units:u.service"},
		{reloadA(), ""},
	} {
		if got := str(softwareNeeds(c.a)); got != c.want {
			t.Errorf("%v: %q, want %q", c.a, got, c.want)
		}
	}
}
