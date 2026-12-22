// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"bytes"
	"context"
	"fmt"
	"os/exec"
	"regexp"
	"strings"
	"time"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
)

// ApplyDatabase creates or drops the databases and the user of a MariaDB
// server on this node, by running the `mariadb` client itself as root over the
// unix socket with a fixed argument list and the SQL on its standard input:
// no shell. It is its own policy operation, `apply-database`, since root on the
// database server can read and change everything in it. A role without the
// operation `all` is refused the system databases and the server's own accounts,
// and a role with `limit` lines only the databases and users they name
// (databaselimits.go); a refusal comes before anything is changed. It stops at
// the first action that fails and says how far it got.
func (s *Service) ApplyDatabase(ctx context.Context, req *pb.ApplyDatabaseRequest) (*pb.ApplyReply, error) {
	if err := databaseDenied(ctx, req.Actions); err != nil {
		return nil, err
	}
	if err := databaseLimitDenied(ctx, req.Actions); err != nil {
		return nil, err
	}
	reply := &pb.ApplyReply{}
	for i, a := range req.Actions {
		if err := applyOneDatabase(a); err != nil {
			reply.Error = validUTF8(fmt.Sprintf("%s: %s", describeDatabaseAction(a), err.Error()))
			return reply, nil
		}
		reply.Completed = int32(i + 1)
	}
	return reply, nil
}

func describeDatabaseAction(a *pb.DatabaseAction) string {
	switch x := a.Action.(type) {
	case *pb.DatabaseAction_Ensure:
		return "ensure databases " + strings.Join(x.Ensure.Databases, ",")
	case *pb.DatabaseAction_Drop:
		return "drop databases " + strings.Join(x.Drop.Databases, ",")
	case *pb.DatabaseAction_EnsureUser:
		return "ensure user " + x.EnsureUser.User
	}
	return "unknown action"
}

// A database, user, character set or collation name: letters, digits and
// underscores, as the orchestrator checks it.
var sqlWord = regexp.MustCompile(`^[A-Za-z0-9_]+$`)

// An address for a client to log in to: a name or an IPv4 address.
var sqlAddress = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9.-]*$`)

func needSQLNames(what string, names []string) error {
	if len(names) == 0 {
		return fmt.Errorf("no %s", what)
	}
	for _, n := range names {
		if !sqlWord.MatchString(n) {
			return fmt.Errorf("not a valid %s: %q", what, n)
		}
	}
	return nil
}

// sqlString is text as a MariaDB string between single quotes.
func sqlString(s string) string {
	return "'" + strings.NewReplacer(`\`, `\\`, `'`, `\'`).Replace(s) + "'"
}

func applyOneDatabase(a *pb.DatabaseAction) error {
	var sql, secret string
	switch x := a.Action.(type) {
	case *pb.DatabaseAction_Ensure:
		e := x.Ensure
		if err := needSQLNames("database name", e.Databases); err != nil {
			return err
		}
		if err := needSQLNames("user name", []string{e.User}); err != nil {
			return err
		}
		for _, w := range []string{e.Charset, e.Collation} {
			if w != "" && !sqlWord.MatchString(w) {
				return fmt.Errorf("not a character set or collation: %q", w)
			}
		}
		if strings.ContainsRune(e.Password, 0) {
			return fmt.Errorf("not a valid password")
		}
		sql, secret = ensureSQL(e), e.Password
	case *pb.DatabaseAction_Drop:
		d := x.Drop
		if err := needSQLNames("database name", d.Databases); err != nil {
			return err
		}
		if err := needSQLNames("user name", []string{d.User}); err != nil {
			return err
		}
		sql = dropSQL(d)
	case *pb.DatabaseAction_EnsureUser:
		u := sqlUserSpec{User: x.EnsureUser.User, Hosts: x.EnsureUser.Hosts,
			Password: x.EnsureUser.Password, Privileges: x.EnsureUser.Privileges}
		if err := u.validate(); err != nil {
			return err
		}
		sql, secret = ensureUserSQL(u), u.Password
	default:
		return fmt.Errorf("an action this agent does not know")
	}
	_, err := runMariadb(2*time.Minute, sql, nil, "-N")
	if err != nil && secret != "" {
		// A syntax error can quote the statement, password and all.
		err = fmt.Errorf("%s", strings.ReplaceAll(err.Error(), secret, "***"))
	}
	return err
}

// ensureSQL is the statements that make the databases, the user and its
// grants; running them again sets the password again.
func ensureSQL(e *pb.EnsureDatabases) string {
	settings := ""
	if e.Charset != "" {
		settings += " DEFAULT CHARACTER SET " + e.Charset
	}
	if e.Collation != "" {
		settings += " DEFAULT COLLATE " + e.Collation
	}
	user := "'" + e.User + "'@'%'"
	pw := sqlString(e.Password)
	var b strings.Builder
	for _, d := range e.Databases {
		fmt.Fprintf(&b, "CREATE DATABASE IF NOT EXISTS `%s`%s;\n", d, settings)
	}
	fmt.Fprintf(&b, "CREATE USER IF NOT EXISTS %s IDENTIFIED BY %s;\n", user, pw)
	fmt.Fprintf(&b, "ALTER USER %s IDENTIFIED BY %s;\n", user, pw)
	for _, d := range e.Databases {
		fmt.Fprintf(&b, "GRANT ALL PRIVILEGES ON `%s`.* TO %s;\n", d, user)
	}
	b.WriteString("FLUSH PRIVILEGES;\n")
	return b.String()
}

func dropSQL(d *pb.DropDatabases) string {
	var b strings.Builder
	for _, name := range d.Databases {
		fmt.Fprintf(&b, "DROP DATABASE IF EXISTS `%s`;\n", name)
	}
	fmt.Fprintf(&b, "DROP USER IF EXISTS '%s'@'%%';\n", d.User)
	b.WriteString("FLUSH PRIVILEGES;\n")
	return b.String()
}

// runMariadbCommand is what runs the client; tests replace it. It returns what
// the client printed (the error output too), and an error when it did not
// succeed.
var runMariadbCommand = func(timeout time.Duration, stdin string, env []string, args ...string) (string, error) {
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	var out bytes.Buffer
	cmd := exec.CommandContext(ctx, "mariadb", args...)
	cmd.Env = append(withEnv(nil), env...)
	cmd.Stdin = strings.NewReader(stdin)
	cmd.Stdout = &out
	cmd.Stderr = &out
	if err := cmd.Run(); err != nil {
		said := strings.TrimSpace(out.String())
		if said == "" {
			return "", fmt.Errorf("mariadb: %v", err)
		}
		if len(said) > 2000 {
			said = said[len(said)-2000:]
		}
		return "", fmt.Errorf("mariadb: %s", said)
	}
	return out.String(), nil
}

func runMariadb(timeout time.Duration, stdin string, env []string, args ...string) (string, error) {
	return runMariadbCommand(timeout, stdin, env, args...)
}

// observeSQLExists tells whether any of the databases (target, comma
// separated) or the user exists, as root over the unix socket. A server that
// cannot be queried is an error of the item, not "no".
func observeSQLExists(databases, user string) (map[string]string, error) {
	names := strings.Split(databases, ",")
	if err := needSQLNames("database name", names); err != nil {
		return nil, err
	}
	if err := needSQLNames("user name", []string{user}); err != nil {
		return nil, err
	}
	quoted := make([]string, len(names))
	for i, n := range names {
		quoted[i] = "'" + n + "'"
	}
	sql := "SELECT 1 FROM information_schema.SCHEMATA WHERE SCHEMA_NAME IN (" + strings.Join(quoted, ",") +
		") UNION SELECT 1 FROM mysql.user WHERE User='" + user + "';\n"
	out, err := runMariadb(20*time.Second, sql, nil, "-N")
	if err != nil {
		return nil, err
	}
	if strings.TrimSpace(out) != "" {
		return map[string]string{"exists": "yes"}, nil
	}
	return map[string]string{"exists": "no"}, nil
}

// observeSQLLogin tells whether a real login as the user, with the password,
// through the address (target) reaches every one of the databases. A login
// that fails is "no", not an error: it is how a password to be set looks.
func observeSQLLogin(via string, args map[string]string) (map[string]string, error) {
	if !sqlAddress.MatchString(via) {
		return nil, fmt.Errorf("not an address: %q", via)
	}
	user := args["user"]
	if err := needSQLNames("user name", []string{user}); err != nil {
		return nil, err
	}
	names := strings.Split(args["databases"], ",")
	if err := needSQLNames("database name", names); err != nil {
		return nil, err
	}
	for _, d := range names {
		_, err := runMariadb(30*time.Second, "", []string{"MYSQL_PWD=" + args["password"]},
			"-N", "--connect-timeout=10", "-h", via, "-u", user, d, "-e", "SELECT 1")
		if err != nil {
			return map[string]string{"login": "no"}, nil
		}
	}
	return map[string]string{"login": "yes"}, nil
}
