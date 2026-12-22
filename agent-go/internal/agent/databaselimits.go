// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"context"
	"fmt"
	"log"
	"strings"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
)

// Built-in refusals and name limits for ApplyDatabase (docs/RESOURCE-LIMITS-DESIGN.md,
// L4). Root on the database server reads and changes everything in it, and one
// name is enough: EnsureDatabases grants all privileges on each database it
// names, so `mysql` is the grant tables, and EnsureDatabases or EnsureSqlUser
// with the user `root` sets the password of the server's administrator. A role
// without the operation `all` is therefore refused the system databases and
// the server's own accounts, whatever its limits. The `limit` kinds `databases`
// (the databases of Ensure and Drop) and `sqlusers` (their user, and the user
// of EnsureSqlUser) narrow it to the names a role needs. A node with no policy,
// and a role with `all`, are not limited. The Scala agent applies the same rules
// in the same words (NameLimits.scala, TypedDatabase.scala); keep the two the
// same.

// systemDatabases are the databases that belong to the server. Not in the
// policy: a list in code, the same in both agents. Compared without regard to
// case, since a server may fold names (lower_case_table_names).
var systemDatabases = []string{"mysql", "sys", "performance_schema", "information_schema"}

// systemSQLUsers are the accounts the server keeps for itself, at any host.
var systemSQLUsers = []string{"root", "mariadb.sys", "mysql"}

func inFold(list []string, name string) bool {
	for _, s := range list {
		if strings.EqualFold(s, name) {
			return true
		}
	}
	return false
}

// databaseRisk says what makes the action a change to the server's own
// databases or accounts, or is "" when it is not one.
func databaseRisk(a *pb.DatabaseAction) string {
	switch x := a.Action.(type) {
	case *pb.DatabaseAction_Ensure:
		for _, d := range x.Ensure.Databases {
			if inFold(systemDatabases, d) {
				return fmt.Sprintf("makes or changes the system database %s", d)
			}
		}
		if inFold(systemSQLUsers, x.Ensure.User) {
			return fmt.Sprintf("sets the password of the database account %s", x.Ensure.User)
		}
	case *pb.DatabaseAction_Drop:
		for _, d := range x.Drop.Databases {
			if inFold(systemDatabases, d) {
				return fmt.Sprintf("drops the system database %s", d)
			}
		}
		if inFold(systemSQLUsers, x.Drop.User) {
			return fmt.Sprintf("drops the database account %s", x.Drop.User)
		}
	case *pb.DatabaseAction_EnsureUser:
		if inFold(systemSQLUsers, x.EnsureUser.User) {
			return fmt.Sprintf("sets the password of the database account %s", x.EnsureUser.User)
		}
	}
	return ""
}

// databaseRefusalText is the words of a refusal, the same in both agents.
func databaseRefusalText(roles []string, risk string) string {
	return fmt.Sprintf("role '%s' may not make this change: it %s (a database or account of the server itself; only a role with the operation all may make it)",
		strings.Join(roles, ","), risk)
}

// databaseNeeds are the names a database action acts on.
func databaseNeeds(a *pb.DatabaseAction) []limitNeed {
	switch x := a.Action.(type) {
	case *pb.DatabaseAction_Ensure:
		return append(needs("databases", x.Ensure.Databases...), needs("sqlusers", x.Ensure.User)...)
	case *pb.DatabaseAction_Drop:
		return append(needs("databases", x.Drop.Databases...), needs("sqlusers", x.Drop.User)...)
	case *pb.DatabaseAction_EnsureUser:
		return needs("sqlusers", x.EnsureUser.User)
	}
	return nil
}

// databaseDeniedBy is nil when the caller may make the actions, else the
// refusal to send. Same shape as accessDeniedBy: no policy, no certificate or a
// policy that does not parse is not limited here (the interceptor has refused
// those already), and a caller with a role that has `all` is not limited. A
// refusal comes before anything is changed.
func databaseDeniedBy(files PolicyFiles, c Caller, actions []*pb.DatabaseAction) error {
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
	for _, role := range roles {
		if p.Roles[role][allOps] {
			return nil
		}
	}
	for _, a := range actions {
		if risk := databaseRisk(a); risk != "" {
			text := databaseRefusalText(roles, risk)
			log.Printf("database %s as %s REFUSED: %s", c.who(), strings.Join(roles, ","), text)
			return status.Error(codes.PermissionDenied, "refused: "+text)
		}
	}
	return nil
}

// databaseDenied is databaseDeniedBy for the caller of ctx, by this node's policy.
func databaseDenied(ctx context.Context, actions []*pb.DatabaseAction) error {
	return databaseDeniedBy(ReadPolicyFiles(PolicyPath, RevokedPath), callerFrom(ctx), actions)
}

func databaseLimitDenied(ctx context.Context, actions []*pb.DatabaseAction) error {
	var all []limitNeed
	for _, a := range actions {
		all = append(all, databaseNeeds(a)...)
	}
	return limitDenied(ctx, "ApplyDatabase", all)
}
