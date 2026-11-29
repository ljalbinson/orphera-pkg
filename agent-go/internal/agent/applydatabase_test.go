// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"context"
	"fmt"
	"strings"
	"testing"
	"time"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
)

type mariadbCall struct {
	stdin string
	env   []string
	args  []string
}

// withMariadb replaces the client with a recorder; fail is a substring of the
// SQL (or an argument) that makes the call fail, and out is what it prints.
func withMariadb(t *testing.T, fail, out string) *[]mariadbCall {
	t.Helper()
	old := runMariadbCommand
	t.Cleanup(func() { runMariadbCommand = old })
	var calls []mariadbCall
	runMariadbCommand = func(_ time.Duration, stdin string, env []string, args ...string) (string, error) {
		calls = append(calls, mariadbCall{stdin, env, args})
		if fail != "" && (strings.Contains(stdin, fail) || strings.Contains(strings.Join(args, " "), fail)) {
			return "", fmt.Errorf("mariadb: ERROR 1064 near %s", fail)
		}
		return out, nil
	}
	return &calls
}

func ensureA(dbs []string, user, pw, charset, collation string) *pb.DatabaseAction {
	return &pb.DatabaseAction{Action: &pb.DatabaseAction_Ensure{Ensure: &pb.EnsureDatabases{
		Databases: dbs, User: user, Password: pw, Charset: charset, Collation: collation}}}
}

func dropA(dbs []string, user string) *pb.DatabaseAction {
	return &pb.DatabaseAction{Action: &pb.DatabaseAction_Drop{Drop: &pb.DropDatabases{Databases: dbs, User: user}}}
}

func applyDatabase(t *testing.T, actions ...*pb.DatabaseAction) *pb.ApplyReply {
	t.Helper()
	r, err := NewService().ApplyDatabase(context.Background(), &pb.ApplyDatabaseRequest{Actions: actions})
	if err != nil {
		t.Fatal(err)
	}
	return r
}

func TestApplyDatabaseEnsure(t *testing.T) {
	calls := withMariadb(t, "", "")
	r := applyDatabase(t, ensureA([]string{"nova", "nova_api"}, "nova", `p'w\x`, "utf8mb3", "utf8mb3_general_ci"))
	if r.Error != "" || r.Completed != 1 || len(*calls) != 1 {
		t.Fatalf("%+v %v", r, *calls)
	}
	c := (*calls)[0]
	if strings.Join(c.args, " ") != "-N" {
		t.Errorf("arguments %q", c.args)
	}
	for _, w := range []string{
		"CREATE DATABASE IF NOT EXISTS `nova` DEFAULT CHARACTER SET utf8mb3 DEFAULT COLLATE utf8mb3_general_ci;",
		"CREATE DATABASE IF NOT EXISTS `nova_api` DEFAULT CHARACTER SET utf8mb3",
		`CREATE USER IF NOT EXISTS 'nova'@'%' IDENTIFIED BY 'p\'w\\x';`,
		`ALTER USER 'nova'@'%' IDENTIFIED BY 'p\'w\\x';`,
		"GRANT ALL PRIVILEGES ON `nova_api`.* TO 'nova'@'%';",
		"FLUSH PRIVILEGES;",
	} {
		if !strings.Contains(c.stdin, w) {
			t.Errorf("missing %q in\n%s", w, c.stdin)
		}
	}
}

func TestApplyDatabaseDrop(t *testing.T) {
	calls := withMariadb(t, "", "")
	r := applyDatabase(t, dropA([]string{"a", "b"}, "u"))
	if r.Error != "" || r.Completed != 1 {
		t.Fatalf("%+v", r)
	}
	want := "DROP DATABASE IF EXISTS `a`;\nDROP DATABASE IF EXISTS `b`;\nDROP USER IF EXISTS 'u'@'%';\nFLUSH PRIVILEGES;\n"
	if (*calls)[0].stdin != want {
		t.Errorf("sql %q", (*calls)[0].stdin)
	}
}

func TestApplyDatabaseRefusals(t *testing.T) {
	for _, a := range []*pb.DatabaseAction{
		ensureA(nil, "u", "p", "", ""),
		ensureA([]string{"a b"}, "u", "p", "", ""),
		ensureA([]string{"a`;drop"}, "u", "p", "", ""),
		ensureA([]string{"a"}, "u'; --", "p", "", ""),
		ensureA([]string{"a"}, "", "p", "", ""),
		ensureA([]string{"a"}, "u", "p", "utf8; x", ""),
		ensureA([]string{"a"}, "u", "p\x00", "", ""),
		dropA(nil, "u"),
		dropA([]string{"a-b"}, "u"),
		dropA([]string{"a"}, "u@%"),
		{},
	} {
		calls := withMariadb(t, "", "")
		r := applyDatabase(t, a)
		if r.Error == "" || len(*calls) != 0 {
			t.Errorf("should be refused without running anything: %v -> %+v", a, r)
		}
	}
}

func TestApplyDatabaseStopsAtFirstFailureAndHidesPassword(t *testing.T) {
	withMariadb(t, "DROP USER", "")
	r := applyDatabase(t, ensureA([]string{"a"}, "u", "pw", "", ""), dropA([]string{"a"}, "u"), ensureA([]string{"b"}, "u", "pw", "", ""))
	if r.Error == "" || r.Completed != 1 || !strings.Contains(r.Error, "drop databases a") {
		t.Fatalf("%+v", r)
	}
	withMariadb(t, "secret-pw", "")
	r = applyDatabase(t, ensureA([]string{"a"}, "u", "secret-pw", "", ""))
	if r.Error == "" || strings.Contains(r.Error, "secret-pw") || !strings.Contains(r.Error, "***") {
		t.Errorf("the password must not be in the error: %q", r.Error)
	}
}

func TestObserveSQLExists(t *testing.T) {
	calls := withMariadb(t, "", "1\n")
	v, err := observeOne(&pb.Observation{Kind: "sql_exists", Target: "a,b", Args: map[string]string{"user": "u"}})
	if err != nil || v["exists"] != "yes" {
		t.Fatalf("%v %v", v, err)
	}
	if !strings.Contains((*calls)[0].stdin, "SCHEMA_NAME IN ('a','b')") || !strings.Contains((*calls)[0].stdin, "User='u'") {
		t.Errorf("sql %q", (*calls)[0].stdin)
	}
	withMariadb(t, "", "")
	if v, err := observeOne(&pb.Observation{Kind: "sql_exists", Target: "a", Args: map[string]string{"user": "u"}}); err != nil || v["exists"] != "no" {
		t.Errorf("empty answer is no: %v %v", v, err)
	}
	withMariadb(t, "SCHEMATA", "")
	if _, err := observeOne(&pb.Observation{Kind: "sql_exists", Target: "a", Args: map[string]string{"user": "u"}}); err == nil {
		t.Error("a server that cannot be queried is an error, not no")
	}
	for _, bad := range []*pb.Observation{
		{Kind: "sql_exists", Target: "a'b", Args: map[string]string{"user": "u"}},
		{Kind: "sql_exists", Target: "a", Args: map[string]string{"user": "u'"}},
		{Kind: "sql_exists", Target: "a"},
	} {
		if _, err := observeOne(bad); err == nil {
			t.Errorf("should be refused: %v", bad)
		}
	}
}

func TestObserveSQLLogin(t *testing.T) {
	calls := withMariadb(t, "", "1\n")
	args := map[string]string{"user": "u", "password": "pw", "databases": "a,b"}
	v, err := observeOne(&pb.Observation{Kind: "sql_login", Target: "10.0.0.5", Args: args})
	if err != nil || v["login"] != "yes" || len(*calls) != 2 {
		t.Fatalf("%v %v %v", v, err, *calls)
	}
	c := (*calls)[1]
	if strings.Join(c.args, " ") != "-N --connect-timeout=10 -h 10.0.0.5 -u u b -e SELECT 1" ||
		len(c.env) != 1 || c.env[0] != "MYSQL_PWD=pw" || strings.Contains(strings.Join(c.args, " "), "pw") {
		t.Errorf("%+v", c)
	}
	calls = withMariadb(t, " b ", "")
	v, err = observeOne(&pb.Observation{Kind: "sql_login", Target: "10.0.0.5", Args: args})
	if err != nil || v["login"] != "no" {
		t.Errorf("a failed login is no: %v %v", v, err)
	}
	for _, bad := range []*pb.Observation{
		{Kind: "sql_login", Target: "-h", Args: args},
		{Kind: "sql_login", Target: "a b", Args: args},
		{Kind: "sql_login", Target: "x", Args: map[string]string{"user": "u;", "databases": "a"}},
		{Kind: "sql_login", Target: "x", Args: map[string]string{"user": "u", "databases": "a b"}},
	} {
		if _, err := observeOne(bad); err == nil {
			t.Errorf("should be refused: %v", bad)
		}
	}
}

func TestApplyDatabaseOperation(t *testing.T) {
	if got := operationOf("ApplyDatabase"); got != "apply-database" {
		t.Errorf("operation %q", got)
	}
}
