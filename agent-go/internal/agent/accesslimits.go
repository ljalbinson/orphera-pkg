// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"context"
	"fmt"
	"log"
	"strconv"
	"strings"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
)

// Built-in refusals for ApplyAccess (docs/RESOURCE-LIMITS-DESIGN.md, L1). A role
// without the operation `all` may not make a change that is root by definition:
// a user with uid 0, a user in a group that gives root, a key for a uid 0 user,
// or a change to the uid 0 user or the gid 0 group. No policy line is needed,
// and `paths` does not reach these, since the calls name no file. A node with no
// policy, and a role with `all`, are not limited. The Scala agent applies the
// same rules in the same words (TypedAccess.scala); keep the two the same.

// privilegedGroups are the groups that give root, or most of it, on a node. A
// group with gid 0 counts too, whatever its name. Not in the policy: a list in
// code, the same in both agents.
var privilegedGroups = []string{
	"root", "sudo", "wheel", "adm", "shadow", "disk", "docker", "lxd", "libvirt", "kvm",
}

// groupLookup finds a group's `getent group` fields; tests replace it.
var groupLookup = getentGroup

func getentGroup(name string) ([]string, bool) {
	out, code := observeRun("getent", "group", name)
	if code != 0 {
		return nil, false
	}
	f := strings.Split(firstLine(out), ":")
	if len(f) < 3 {
		return nil, false
	}
	return f, true
}

// isZero is whether s is a number with the value 0 ("0", "00").
func isZero(s string) bool {
	n, err := strconv.ParseUint(s, 10, 32)
	return err == nil && n == 0
}

func userIsRoot(name string) bool {
	f, ok := passwdLookup(name)
	return ok && len(f) > 2 && isZero(f[2])
}

func groupIsRoot(name string) bool {
	if isZero(name) {
		return true
	}
	f, ok := groupLookup(name)
	return ok && isZero(f[2])
}

func groupIsPrivileged(name string) bool {
	for _, g := range privilegedGroups {
		if name == g {
			return true
		}
	}
	return groupIsRoot(name)
}

// firstPrivileged is the first of groups that gives root, or "".
func firstPrivileged(groups ...string) string {
	for _, g := range groups {
		if g != "" && groupIsPrivileged(g) {
			return g
		}
	}
	return ""
}

// accessRisk says what makes the action a root-equivalent change, or is "" when
// it is not one.
func accessRisk(a *pb.AccessAction) string {
	switch x := a.Action.(type) {
	case *pb.AccessAction_CreateUser:
		u := x.CreateUser
		if isZero(u.Uid) {
			return "creates a user with uid 0"
		}
		if g := firstPrivileged(append([]string{u.Group}, u.Groups...)...); g != "" {
			return fmt.Sprintf("puts the new user %s in the group %s", u.Name, g)
		}
	case *pb.AccessAction_ModifyUser:
		u := x.ModifyUser
		if userIsRoot(u.Name) {
			return fmt.Sprintf("changes the uid 0 user %s", u.Name)
		}
		if isZero(u.Uid) {
			return fmt.Sprintf("gives the user %s uid 0", u.Name)
		}
		if g := firstPrivileged(append([]string{u.Group}, u.AddGroups...)...); g != "" {
			return fmt.Sprintf("puts the user %s in the group %s", u.Name, g)
		}
	case *pb.AccessAction_DeleteUser:
		if userIsRoot(x.DeleteUser.Name) {
			return fmt.Sprintf("deletes the uid 0 user %s", x.DeleteUser.Name)
		}
	case *pb.AccessAction_CreateGroup:
		if isZero(x.CreateGroup.Gid) {
			return "makes a group with gid 0"
		}
	case *pb.AccessAction_ModifyGroup:
		g := x.ModifyGroup
		if groupIsRoot(g.Name) {
			return fmt.Sprintf("changes the gid 0 group %s", g.Name)
		}
		if isZero(g.Gid) {
			return fmt.Sprintf("gives the group %s gid 0", g.Name)
		}
	case *pb.AccessAction_DeleteGroup:
		if groupIsRoot(x.DeleteGroup.Name) {
			return fmt.Sprintf("deletes the gid 0 group %s", x.DeleteGroup.Name)
		}
	case *pb.AccessAction_AddAuthorizedKey:
		if userIsRoot(x.AddAuthorizedKey.User) {
			return fmt.Sprintf("adds a key for the uid 0 user %s", x.AddAuthorizedKey.User)
		}
	}
	return ""
}

// accessRefusalText is the words of a refusal, the same in both agents.
func accessRefusalText(roles []string, risk string) string {
	return fmt.Sprintf("role '%s' may not make this change: it %s (a root-equivalent change; only a role with the operation all may make it)",
		strings.Join(roles, ","), risk)
}

// accessDeniedBy is nil when the caller may make the actions, else the refusal
// to send. It is the same shape as pathDeniedBy: no policy, no certificate or a
// policy that does not parse is not limited here (the interceptor has refused
// those already), and a caller with a role that has `all` is not limited. A
// refusal comes before anything is changed.
func accessDeniedBy(files PolicyFiles, c Caller, actions []*pb.AccessAction) error {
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
		if risk := accessRisk(a); risk != "" {
			text := accessRefusalText(roles, risk)
			log.Printf("access %s as %s REFUSED: %s", c.who(), strings.Join(roles, ","), text)
			return status.Error(codes.PermissionDenied, "refused: "+text)
		}
	}
	return nil
}

// accessDenied is accessDeniedBy for the caller of ctx, by this node's policy.
func accessDenied(ctx context.Context, actions []*pb.AccessAction) error {
	return accessDeniedBy(ReadPolicyFiles(PolicyPath, RevokedPath), callerFrom(ctx), actions)
}
