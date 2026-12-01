// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"fmt"
	"strings"
	"testing"
	"time"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
)

// A fake server: accounts by "user@host" with password, and their global grants.
type fakeAccount struct{ password, grants string }

func fakeServer(t *testing.T, accounts map[string]fakeAccount) *[]string {
	t.Helper()
	old := runMariadbCommand
	t.Cleanup(func() { runMariadbCommand = old })
	var seen []string
	runMariadbCommand = func(_ time.Duration, stdin string, _ []string, _ ...string) (string, error) {
		seen = append(seen, stdin)
		if strings.HasPrefix(stdin, "SELECT COUNT(*)") {
			for key, a := range accounts {
				u, h, _ := strings.Cut(key, "@")
				if strings.Contains(stdin, "User='"+u+"'") && strings.Contains(stdin, "Host='"+h+"'") &&
					strings.Contains(stdin, "PASSWORD("+sqlString(a.password)+")") {
					return "1\n", nil
				}
			}
			return "0\n", nil
		}
		if strings.HasPrefix(stdin, "SHOW GRANTS FOR") {
			for key, a := range accounts {
				u, h, _ := strings.Cut(key, "@")
				if strings.Contains(stdin, "'"+u+"'@'"+h+"'") {
					return a.grants, nil
				}
			}
			return "", fmt.Errorf("mariadb: ERROR 1141 There is no such grant")
		}
		return "", nil
	}
	return &seen
}

func TestSQLUserSQL(t *testing.T) {
	sql := ensureUserSQL(sqlUserSpec{User: "clustercheck", Hosts: []string{"localhost", "%"}, Password: `p'w\x`, Privileges: []string{"usage"}})
	for _, w := range []string{
		`CREATE USER IF NOT EXISTS 'clustercheck'@'localhost' IDENTIFIED BY 'p\'w\\x';`,
		`ALTER USER 'clustercheck'@'localhost' IDENTIFIED BY 'p\'w\\x';`,
		"GRANT USAGE ON *.* TO 'clustercheck'@'localhost';",
		`CREATE USER IF NOT EXISTS 'clustercheck'@'%' IDENTIFIED BY`,
		"GRANT USAGE ON *.* TO 'clustercheck'@'%';",
		"FLUSH PRIVILEGES;",
	} {
		if !strings.Contains(sql, w) {
			t.Errorf("missing %q in\n%s", w, sql)
		}
	}
}

func TestSQLUserValidate(t *testing.T) {
	ok := sqlUserSpec{User: "x", Hosts: []string{"localhost"}, Password: "p", Privileges: []string{"SELECT", "replication client"}}
	if err := ok.validate(); err != nil {
		t.Fatal(err)
	}
	for name, mod := range map[string]func(*sqlUserSpec){
		"user":      func(u *sqlUserSpec) { u.User = "a'b" },
		"no host":   func(u *sqlUserSpec) { u.Hosts = nil },
		"bad host":  func(u *sqlUserSpec) { u.Hosts = []string{"a'; DROP"} },
		"no privs":  func(u *sqlUserSpec) { u.Privileges = nil },
		"all":       func(u *sqlUserSpec) { u.Privileges = []string{"ALL PRIVILEGES"} },
		"grant opt": func(u *sqlUserSpec) { u.Privileges = []string{"SELECT WITH GRANT OPTION"} },
		"nul":       func(u *sqlUserSpec) { u.Password = "a\x00b" },
	} {
		u := ok
		mod(&u)
		if u.validate() == nil {
			t.Errorf("%s accepted", name)
		}
	}
}

func TestObserveSQLUser(t *testing.T) {
	args := map[string]string{"hosts": "localhost", "password": "pw", "privileges": "PROCESS\nREPLICATION CLIENT\nSELECT"}
	good := "GRANT SELECT, PROCESS, REPLICATION CLIENT ON *.* TO `exporter`@`localhost` IDENTIFIED BY PASSWORD '*ABC'\n"
	fakeServer(t, map[string]fakeAccount{"exporter@localhost": {"pw", good}})
	got, err := observeSQLUser("exporter", args)
	if err != nil || got["ok"] != "yes" {
		t.Fatalf("%v %v", got, err)
	}
	// another password
	fakeServer(t, map[string]fakeAccount{"exporter@localhost": {"old", good}})
	if got, _ := observeSQLUser("exporter", args); got["ok"] != "no" || !strings.Contains(got["why"], "not there with this password") {
		t.Fatalf("%v", got)
	}
	// a missing privilege
	fakeServer(t, map[string]fakeAccount{"exporter@localhost": {"pw", "GRANT SELECT ON *.* TO `exporter`@`localhost`\n"}})
	if got, _ := observeSQLUser("exporter", args); got["ok"] != "no" || !strings.Contains(got["why"], "lacks PROCESS") {
		t.Fatalf("%v", got)
	}
	// more privileges than asked is fine; ALL PRIVILEGES covers everything
	fakeServer(t, map[string]fakeAccount{"exporter@localhost": {"pw", "GRANT ALL PRIVILEGES ON *.* TO `exporter`@`localhost`\n"}})
	if got, _ := observeSQLUser("exporter", args); got["ok"] != "yes" {
		t.Fatalf("%v", got)
	}
	// a user that is only there at one of two hosts
	two := map[string]string{"hosts": "localhost\n%", "password": "pw", "privileges": "USAGE"}
	fakeServer(t, map[string]fakeAccount{"u@localhost": {"pw", "GRANT USAGE ON *.* TO `u`@`localhost`\n"}})
	if got, _ := observeSQLUser("u", two); got["ok"] != "no" {
		t.Fatalf("%v", got)
	}
	fakeServer(t, map[string]fakeAccount{
		"u@localhost": {"pw", "GRANT USAGE ON *.* TO `u`@`localhost`\n"},
		"u@%":         {"pw", "GRANT USAGE ON *.* TO `u`@`%`\n"}})
	if got, err := observeSQLUser("u", two); err != nil || got["ok"] != "yes" {
		t.Fatalf("%v %v", got, err)
	}
	// a server that cannot be queried is an error, and the password is not in it
	old := runMariadbCommand
	defer func() { runMariadbCommand = old }()
	runMariadbCommand = func(time.Duration, string, []string, ...string) (string, error) {
		return "", fmt.Errorf("mariadb: syntax error near PASSWORD('pw')")
	}
	if _, err := observeSQLUser("exporter", args); err == nil || strings.Contains(err.Error(), "'pw'") && !strings.Contains(err.Error(), "***") {
		t.Fatalf("error %v", err)
	}
}

func ensureUserA(user string, hosts []string, pw string, privs ...string) *pb.DatabaseAction {
	return &pb.DatabaseAction{Action: &pb.DatabaseAction_EnsureUser{EnsureUser: &pb.EnsureSqlUser{
		User: user, Hosts: hosts, Password: pw, Privileges: privs}}}
}

func TestApplyDatabaseEnsureUser(t *testing.T) {
	calls := withMariadb(t, "", "")
	r := applyDatabase(t, ensureUserA("clustercheck", []string{"localhost", "%"}, "pw", "USAGE"))
	if r.Error != "" || r.Completed != 1 || len(*calls) != 1 {
		t.Fatalf("%+v %v", r, *calls)
	}
	if !strings.Contains((*calls)[0].stdin, "GRANT USAGE ON *.* TO 'clustercheck'@'%';") {
		t.Errorf("sql %q", (*calls)[0].stdin)
	}
	// a privilege that is not on the list is refused before the client runs
	r = applyDatabase(t, ensureUserA("x", []string{"localhost"}, "pw", "ALL PRIVILEGES"))
	if r.Error == "" || r.Completed != 0 || len(*calls) != 1 {
		t.Fatalf("%+v %v", r, *calls)
	}
	// and a failure does not show the password
	withMariadb(t, "IDENTIFIED", "")
	r = applyDatabase(t, ensureUserA("x", []string{"localhost"}, "s3cret", "SELECT"))
	if r.Error == "" || strings.Contains(r.Error, "s3cret") {
		t.Fatalf("%+v", r)
	}
}
