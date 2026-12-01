// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"fmt"
	"regexp"
	"strings"
	"time"
)

// A user of a MariaDB server with global privileges and no database of its own
// (a health check, a metrics exporter), made by ApplyDatabase's third action
// and read by the observe kind `sql_user`. The same description as the apply
// DSL's `sqlUser`, whose script an agent without the action still runs.
//
// The privileges are granted, never revoked: a user that has more than asked
// keeps it. Only the privileges below can be asked for.

// A host a user may connect from: `%`, or a name or address that may hold `%`.
var sqlHost = regexp.MustCompile(`^(%|[A-Za-z0-9][A-Za-z0-9._%-]*)$`)

var sqlPrivileges = map[string]bool{
	"USAGE": true, "SELECT": true, "PROCESS": true,
	"REPLICATION CLIENT": true, "REPLICATION SLAVE": true,
	"SHOW DATABASES": true, "SHOW VIEW": true,
}

type sqlUserSpec struct {
	User       string
	Hosts      []string
	Password   string
	Privileges []string
}

func (u sqlUserSpec) validate() error {
	if err := needSQLNames("user name", []string{u.User}); err != nil {
		return err
	}
	if len(u.Hosts) == 0 {
		return fmt.Errorf("no host")
	}
	for _, h := range u.Hosts {
		if !sqlHost.MatchString(h) {
			return fmt.Errorf("not a valid host: %q", h)
		}
	}
	if len(u.Privileges) == 0 {
		return fmt.Errorf("no privileges")
	}
	for _, p := range u.Privileges {
		if !sqlPrivileges[strings.ToUpper(p)] {
			return fmt.Errorf("not a privilege this agent grants: %q", p)
		}
	}
	if strings.ContainsRune(u.Password, 0) {
		return fmt.Errorf("not a valid password")
	}
	return nil
}

func (u sqlUserSpec) privs() string {
	out := make([]string, len(u.Privileges))
	for i, p := range u.Privileges {
		out[i] = strings.ToUpper(p)
	}
	return strings.Join(out, ", ")
}

// ensureUserSQL is the statements that make the user at each host, set its
// password and grant the privileges on every database.
func ensureUserSQL(u sqlUserSpec) string {
	var b strings.Builder
	pw := sqlString(u.Password)
	for _, h := range u.Hosts {
		acct := "'" + u.User + "'@" + sqlString(h)
		fmt.Fprintf(&b, "CREATE USER IF NOT EXISTS %s IDENTIFIED BY %s;\n", acct, pw)
		fmt.Fprintf(&b, "ALTER USER %s IDENTIFIED BY %s;\n", acct, pw)
		fmt.Fprintf(&b, "GRANT %s ON *.* TO %s;\n", u.privs(), acct)
	}
	b.WriteString("FLUSH PRIVILEGES;\n")
	return b.String()
}

// globalPrivileges are the privileges a SHOW GRANTS output gives on *.*.
func globalPrivileges(out string) (map[string]bool, bool) {
	for _, line := range strings.Split(out, "\n") {
		line = strings.TrimSpace(line)
		i := strings.Index(line, " ON *.* TO ")
		if !strings.HasPrefix(line, "GRANT ") || i < 0 {
			continue
		}
		have := map[string]bool{}
		for _, p := range strings.Split(line[len("GRANT "):i], ",") {
			have[strings.ToUpper(strings.TrimSpace(p))] = true
		}
		return have, true
	}
	return nil, false
}

// checkSQLUser says whether the user exists at every host with the password
// and at least the privileges. A server that cannot be queried is an error.
func checkSQLUser(u sqlUserSpec) (bool, string, error) {
	for _, h := range u.Hosts {
		sql := fmt.Sprintf("SELECT COUNT(*) FROM mysql.user WHERE User='%s' AND Host=%s AND Password=PASSWORD(%s);\n",
			u.User, sqlString(h), sqlString(u.Password))
		out, err := runMariadb(20*time.Second, sql, nil, "-N")
		if err != nil {
			if u.Password != "" {
				err = fmt.Errorf("%s", strings.ReplaceAll(err.Error(), u.Password, "***"))
			}
			return false, "", err
		}
		if strings.TrimSpace(out) != "1" {
			return false, fmt.Sprintf("'%s'@'%s' is not there with this password", u.User, h), nil
		}
		grants, err := runMariadb(20*time.Second, "SHOW GRANTS FOR '"+u.User+"'@"+sqlString(h)+";\n", nil, "-N")
		if err != nil {
			return false, "", err
		}
		have, found := globalPrivileges(grants)
		if !found {
			return false, fmt.Sprintf("'%s'@'%s' has no grants on all databases", u.User, h), nil
		}
		if have["ALL PRIVILEGES"] {
			continue
		}
		for _, p := range u.Privileges {
			if !have[strings.ToUpper(p)] && strings.ToUpper(p) != "USAGE" {
				return false, fmt.Sprintf("'%s'@'%s' lacks %s", u.User, h, strings.ToUpper(p)), nil
			}
		}
	}
	return true, "", nil
}

// observeSQLUser is the observe kind `sql_user`: target the user; args hosts and
// privileges (one per line) and password. Answers ok yes/no and why.
func observeSQLUser(user string, args map[string]string) (map[string]string, error) {
	u := sqlUserSpec{User: user, Password: args["password"]}
	for _, h := range strings.Split(args["hosts"], "\n") {
		if h != "" {
			u.Hosts = append(u.Hosts, h)
		}
	}
	for _, p := range strings.Split(args["privileges"], "\n") {
		if p != "" {
			u.Privileges = append(u.Privileges, p)
		}
	}
	if err := u.validate(); err != nil {
		return nil, err
	}
	ok, why, err := checkSQLUser(u)
	if err != nil {
		return nil, err
	}
	return certAnswer(ok, why), nil
}
