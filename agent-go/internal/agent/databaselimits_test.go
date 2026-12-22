// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"bytes"
	"log"
	"os"
	"strings"
	"testing"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
)

// captureRefusals keeps the agent's log of refusals out of the test run's
// output, and fails the test if it logged none: a test that provokes refusals
// asserts that they were logged, and a passing run shows no refusal as an error.
func captureRefusals(t *testing.T) {
	t.Helper()
	var buf bytes.Buffer
	log.SetOutput(&buf)
	t.Cleanup(func() {
		log.SetOutput(os.Stderr)
		if !t.Failed() && !strings.Contains(buf.String(), "REFUSED") {
			t.Errorf("the refusals were not logged: %q", buf.String())
		}
	})
}

func sqlOnlyA(user string) *pb.DatabaseAction {
	return &pb.DatabaseAction{Action: &pb.DatabaseAction_EnsureUser{EnsureUser: &pb.EnsureSqlUser{
		User: user, Hosts: []string{"%"}, Password: "pw", Privileges: []string{"USAGE"}}}}
}

const databasePolicyText = `default_role admin
role dbapplier facts,observe,apply-database
role dblimited facts,observe,apply-database
limit dblimited databases app_*,nova
limit dblimited sqlusers app_*,nova
role boss all
role admin all
`

// The case table: what makes a database action a change to the server's own
// databases or accounts. The Scala agent has the same table (AgentTypedCheck);
// keep the two the same.
func TestDatabaseRisk(t *testing.T) {
	for _, c := range []struct {
		a    *pb.DatabaseAction
		want string
	}{
		{ensureA([]string{"nova"}, "nova", "pw", "", ""), ""},
		{ensureA([]string{"nova", "mysql"}, "nova", "pw", "", ""), "makes or changes the system database mysql"},
		{ensureA([]string{"sys"}, "x", "pw", "", ""), "makes or changes the system database sys"},
		{ensureA([]string{"Performance_Schema"}, "x", "pw", "", ""), "makes or changes the system database Performance_Schema"},
		{ensureA([]string{"information_schema"}, "x", "pw", "", ""), "makes or changes the system database information_schema"},
		{ensureA([]string{"nova"}, "root", "pw", "", ""), "sets the password of the database account root"},
		{ensureA([]string{"nova"}, "ROOT", "pw", "", ""), "sets the password of the database account ROOT"},
		{ensureA([]string{"nova"}, "mariadb.sys", "pw", "", ""), "sets the password of the database account mariadb.sys"},
		{ensureA([]string{"nova"}, "mysql", "pw", "", ""), "sets the password of the database account mysql"},
		{ensureA([]string{"mysql_extra"}, "rooty", "pw", "", ""), ""},
		{dropA([]string{"nova"}, "nova"), ""},
		{dropA([]string{"mysql"}, "nova"), "drops the system database mysql"},
		{dropA([]string{"nova"}, "root"), "drops the database account root"},
		{sqlOnlyA("exporter"), ""},
		{sqlOnlyA("root"), "sets the password of the database account root"},
		{sqlOnlyA("mysql"), "sets the password of the database account mysql"},
	} {
		if got := databaseRisk(c.a); got != c.want {
			t.Errorf("%v: %q, want %q", c.a, got, c.want)
		}
	}
}

func TestDatabaseDeniedBy(t *testing.T) {
	captureRefusals(t)
	applier := Caller{Cert: operatorCert("alice", "dbapplier", 1)}
	risky := []*pb.DatabaseAction{ensureA([]string{"nova"}, "nova", "pw", "", ""), dropA([]string{"mysql"}, "nova")}
	safe := []*pb.DatabaseAction{ensureA([]string{"nova"}, "nova", "pw", "", "")}

	err := databaseDeniedBy(files(databasePolicyText, ""), applier, risky)
	if status.Code(err) != codes.PermissionDenied ||
		!strings.Contains(err.Error(), "refused: role 'dbapplier' may not make this change: it drops the system database mysql") ||
		!strings.Contains(err.Error(), "only a role with the operation all may make it") {
		t.Errorf("risky: %v", err)
	}
	if err := databaseDeniedBy(files(databasePolicyText, ""), applier, safe); err != nil {
		t.Errorf("safe refused: %v", err)
	}
	if err := databaseDeniedBy(files(databasePolicyText, ""), Caller{Cert: operatorCert("bob", "boss", 2)}, risky); err != nil {
		t.Errorf("a role with all is not limited: %v", err)
	}
	if err := databaseDeniedBy(files(databasePolicyText, ""), Caller{Cert: orchestratorCert(3)}, risky); err != nil {
		t.Errorf("the default role admin has all: %v", err)
	}
	if err := databaseDeniedBy(PolicyFiles{}, applier, risky); err != nil {
		t.Errorf("no policy, no limit: %v", err)
	}
	if err := databaseDeniedBy(files("rubbish\n", ""), applier, risky); err != nil {
		t.Errorf("an unparseable policy is refused by the interceptor, not here: %v", err)
	}
	if err := databaseDeniedBy(files(databasePolicyText, ""), Caller{}, risky); err != nil {
		t.Errorf("no certificate is refused by the interceptor, not here: %v", err)
	}
}

func TestDatabaseNeeds(t *testing.T) {
	str := func(n []limitNeed) string {
		var s []string
		for _, x := range n {
			s = append(s, x.kind+":"+x.name)
		}
		return strings.Join(s, ",")
	}
	for _, c := range []struct {
		a    *pb.DatabaseAction
		want string
	}{
		{ensureA([]string{"a", "b"}, "u", "pw", "", ""), "databases:a,databases:b,sqlusers:u"},
		{dropA([]string{"a"}, "u"), "databases:a,sqlusers:u"},
		{sqlOnlyA("exporter"), "sqlusers:exporter"},
	} {
		if got := str(databaseNeeds(c.a)); got != c.want {
			t.Errorf("%v: %q, want %q", c.a, got, c.want)
		}
	}
}

func TestDatabaseLimits(t *testing.T) {
	captureRefusals(t)
	p, err := ParsePolicy(databasePolicyText)
	if err != nil {
		t.Fatal(err)
	}
	if got := strings.Join(p.Limits["dblimited"]["databases"], "|"); got != "app_*|nova" {
		t.Errorf("databases: %q", got)
	}
	f := files(databasePolicyText, "")
	limited := Caller{Cert: operatorCert("carol", "dblimited", 4)}
	open := Caller{Cert: operatorCert("alice", "dbapplier", 1)}
	call := func(c Caller, a *pb.DatabaseAction) error {
		return limitDeniedBy(f, c, "ApplyDatabase", databaseNeeds(a))
	}

	if err := call(limited, ensureA([]string{"app_one", "nova"}, "app_one", "pw", "", "")); err != nil {
		t.Errorf("listed names refused: %v", err)
	}
	err = call(limited, ensureA([]string{"neutron"}, "nova", "pw", "", ""))
	if status.Code(err) != codes.PermissionDenied ||
		!strings.Contains(err.Error(), "refused: role 'dblimited' may change only the databases app_*, nova; neutron is not one of them") {
		t.Errorf("an unlisted database: %v", err)
	}
	err = call(limited, ensureA([]string{"nova"}, "other", "pw", "", ""))
	if err == nil || !strings.Contains(err.Error(), "may change only the database users app_*, nova; other is not one of them") {
		t.Errorf("an unlisted user: %v", err)
	}
	if err := call(limited, dropA([]string{"zzz"}, "nova")); err == nil {
		t.Error("an unlisted database dropped")
	}
	if err := call(limited, sqlOnlyA("exporter")); err == nil {
		t.Error("an unlisted SQL user made")
	}
	// A role with no limit line is not limited by names (the built-ins still apply).
	if err := call(open, ensureA([]string{"anything"}, "anyone", "pw", "", "")); err != nil {
		t.Errorf("role with no limits: %v", err)
	}
	// A bad kind is said, and an agent with such a file refuses every call.
	if _, err := ParsePolicy("default_role r\nrole r facts,apply-database\nlimit r tables x\n"); err == nil ||
		!strings.Contains(err.Error(), "unknown limit kind tables") {
		t.Errorf("unknown kind: %v", err)
	}
}
