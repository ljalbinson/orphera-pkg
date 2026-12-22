// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"strings"
	"testing"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
)

// fakeAccounts replaces the account lookups: root (uid 0, group root gid 0), a
// user "svc" (uid 1001), a group "ops" (gid 2001), and a group "sysadm" that
// has gid 0 under another name.
func fakeAccounts(t *testing.T) {
	t.Helper()
	oldP, oldG := passwdLookup, groupLookup
	t.Cleanup(func() { passwdLookup, groupLookup = oldP, oldG })
	passwdLookup = func(name string) ([]string, bool) {
		switch name {
		case "root":
			return []string{"root", "x", "0", "0", "", "/root", "/bin/bash"}, true
		case "toor":
			return []string{"toor", "x", "00", "0", "", "/root", "/bin/bash"}, true
		case "svc":
			return []string{"svc", "x", "1001", "1001", "", "/home/svc", "/bin/bash"}, true
		}
		return nil, false
	}
	groupLookup = func(name string) ([]string, bool) {
		switch name {
		case "root", "sysadm":
			return []string{name, "x", "0", ""}, true
		case "ops":
			return []string{"ops", "x", "2001", ""}, true
		}
		return nil, false
	}
}

func createUserA(u *pb.CreateUser) *pb.AccessAction {
	return &pb.AccessAction{Action: &pb.AccessAction_CreateUser{CreateUser: u}}
}
func modifyUserA(u *pb.ModifyUser) *pb.AccessAction {
	return &pb.AccessAction{Action: &pb.AccessAction_ModifyUser{ModifyUser: u}}
}
func deleteUserA(name string) *pb.AccessAction {
	return &pb.AccessAction{Action: &pb.AccessAction_DeleteUser{DeleteUser: &pb.DeleteUser{Name: name}}}
}
func createGroupA(g *pb.CreateGroup) *pb.AccessAction {
	return &pb.AccessAction{Action: &pb.AccessAction_CreateGroup{CreateGroup: g}}
}
func modifyGroupA(g *pb.ModifyGroup) *pb.AccessAction {
	return &pb.AccessAction{Action: &pb.AccessAction_ModifyGroup{ModifyGroup: g}}
}
func deleteGroupA(name string) *pb.AccessAction {
	return &pb.AccessAction{Action: &pb.AccessAction_DeleteGroup{DeleteGroup: &pb.DeleteGroup{Name: name}}}
}

// The case table: what makes an action a root-equivalent change. The Scala agent
// has the same table (AgentTypedCheck); keep the two the same.
func TestAccessRisk(t *testing.T) {
	fakeAccounts(t)
	cases := []struct {
		name string
		a    *pb.AccessAction
		want string // "" = allowed, else a part of the reason
	}{
		{"plain user", createUserA(&pb.CreateUser{Name: "deploy", Uid: "1500", Groups: []string{"ops", "ceph"}}), ""},
		{"uid 0", createUserA(&pb.CreateUser{Name: "r2", Uid: "0"}), "creates a user with uid 0"},
		{"uid 00", createUserA(&pb.CreateUser{Name: "r2", Uid: "00"}), "creates a user with uid 0"},
		{"sudo among several", createUserA(&pb.CreateUser{Name: "d", Groups: []string{"ops", "sudo"}}), "group sudo"},
		{"primary group wheel", createUserA(&pb.CreateUser{Name: "d", Group: "wheel"}), "group wheel"},
		{"group by number", createUserA(&pb.CreateUser{Name: "d", Groups: []string{"0"}}), "group 0"},
		{"group with gid 0 under another name", createUserA(&pb.CreateUser{Name: "d", Groups: []string{"sysadm"}}), "group sysadm"},
		{"docker", createUserA(&pb.CreateUser{Name: "d", Groups: []string{"docker"}}), "group docker"},
		{"modify an ordinary user", modifyUserA(&pb.ModifyUser{Name: "svc", Shell: "/bin/false"}), ""},
		{"modify to uid 0", modifyUserA(&pb.ModifyUser{Name: "svc", Uid: "0"}), "gives the user svc uid 0"},
		{"modify root", modifyUserA(&pb.ModifyUser{Name: "root", Shell: "/bin/false"}), "changes the uid 0 user root"},
		{"modify another uid 0 name", modifyUserA(&pb.ModifyUser{Name: "toor", Shell: "/bin/false"}), "changes the uid 0 user toor"},
		{"add to adm", modifyUserA(&pb.ModifyUser{Name: "svc", AddGroups: []string{"adm"}}), "group adm"},
		{"add to ops", modifyUserA(&pb.ModifyUser{Name: "svc", AddGroups: []string{"ops"}}), ""},
		{"delete ordinary", deleteUserA("svc"), ""},
		{"delete root", deleteUserA("root"), "deletes the uid 0 user root"},
		{"group gid 0", createGroupA(&pb.CreateGroup{Name: "g", Gid: "0"}), "gid 0"},
		{"group ordinary", createGroupA(&pb.CreateGroup{Name: "g", Gid: "2100"}), ""},
		{"modify root group", modifyGroupA(&pb.ModifyGroup{Name: "root", Gid: "5"}), "changes the gid 0 group root"},
		{"modify to gid 0", modifyGroupA(&pb.ModifyGroup{Name: "ops", Gid: "0"}), "gives the group ops gid 0"},
		{"modify ordinary group", modifyGroupA(&pb.ModifyGroup{Name: "ops", Gid: "2002"}), ""},
		{"delete root group", deleteGroupA("sysadm"), "deletes the gid 0 group sysadm"},
		{"delete ordinary group", deleteGroupA("ops"), ""},
		{"key for root", addKeyA("root", "ssh-ed25519 AAAA x"), "adds a key for the uid 0 user root"},
		{"key for a user", addKeyA("svc", "ssh-ed25519 AAAA x"), ""},
		{"key for an unknown user", addKeyA("nobody-here", "ssh-ed25519 AAAA x"), ""},
		{"removing root's key is not refused here", rmKeyA("root", "ssh-ed25519 AAAA"), ""},
	}
	for _, c := range cases {
		got := accessRisk(c.a)
		if c.want == "" && got != "" {
			t.Errorf("%s: refused: %s", c.name, got)
		}
		if c.want != "" && !strings.Contains(got, c.want) {
			t.Errorf("%s: want %q in %q", c.name, c.want, got)
		}
	}
}

const accessPolicyText = `default_role admin
role applier facts,observe,apply-access
role boss all
role admin all
`

func TestAccessDeniedBy(t *testing.T) {
	captureRefusals(t)
	fakeAccounts(t)
	applier := Caller{Cert: operatorCert("alice", "applier", 1)}
	risky := []*pb.AccessAction{
		createUserA(&pb.CreateUser{Name: "ok", Uid: "1500"}),
		createUserA(&pb.CreateUser{Name: "r2", Uid: "0"}),
	}
	safe := []*pb.AccessAction{createUserA(&pb.CreateUser{Name: "ok", Uid: "1500"})}

	err := accessDeniedBy(files(accessPolicyText, ""), applier, risky)
	if status.Code(err) != codes.PermissionDenied ||
		!strings.Contains(err.Error(), "refused: role 'applier' may not make this change: it creates a user with uid 0") ||
		!strings.Contains(err.Error(), "only a role with the operation all may make it") {
		t.Errorf("risky: %v", err)
	}
	if err := accessDeniedBy(files(accessPolicyText, ""), applier, safe); err != nil {
		t.Errorf("safe refused: %v", err)
	}
	if err := accessDeniedBy(files(accessPolicyText, ""), Caller{Cert: operatorCert("bob", "boss", 2)}, risky); err != nil {
		t.Errorf("a role with all is not limited: %v", err)
	}
	if err := accessDeniedBy(files(accessPolicyText, ""), Caller{Cert: orchestratorCert(3)}, risky); err != nil {
		t.Errorf("the default role admin has all: %v", err)
	}
	if err := accessDeniedBy(PolicyFiles{}, applier, risky); err != nil {
		t.Errorf("no policy, no limit: %v", err)
	}
	if err := accessDeniedBy(files("rubbish\n", ""), applier, risky); err != nil {
		t.Errorf("an unparseable policy is refused by the interceptor, not here: %v", err)
	}
	if err := accessDeniedBy(files(accessPolicyText, ""), Caller{}, risky); err != nil {
		t.Errorf("no certificate is refused by the interceptor, not here: %v", err)
	}
}

// A caller in two groups holds two roles; one with all is enough.
func TestAccessDeniedByTwoRoles(t *testing.T) {
	captureRefusals(t)
	fakeAccounts(t)
	text := accessPolicyText + "kerberos_realm TEST.EXAMPLE\nkerberos_mode accept\n" +
		"kerberos_group g-apply applier\nkerberos_group g-boss boss\n"
	risky := []*pb.AccessAction{createUserA(&pb.CreateUser{Name: "r2", Uid: "0"})}
	cert := operatorCert("alice", "applier", 1)
	one := Caller{Cert: cert, KrbSeen: true, Krb: &KrbIdentity{Principal: "alice@TEST.EXAMPLE", User: "alice", Groups: []string{"g-apply"}}}
	two := Caller{Cert: cert, KrbSeen: true, Krb: &KrbIdentity{Principal: "alice@TEST.EXAMPLE", User: "alice", Groups: []string{"g-apply", "g-boss"}}}
	if err := accessDeniedBy(files(text, ""), one, risky); err == nil {
		t.Error("one role without all was allowed")
	}
	if err := accessDeniedBy(files(text, ""), two, risky); err != nil {
		t.Errorf("a second role with all was refused: %v", err)
	}
}
