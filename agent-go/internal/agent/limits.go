// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"context"
	"fmt"
	"log"
	"regexp"
	"strings"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
)

// Limits on the names a role may act on with ApplyAccess, ApplySoftware,
// ApplyDatabase, ApplyContainers and ApplyRabbit (docs/RESOURCE-LIMITS-DESIGN.md, L2, L3 and L4). The policy line is
//
//	limit <role> <kind> <pattern>[,<pattern>...]
//
// where kind is one of limitKinds and a pattern is a name, or a name with `*` at
// the end. A role with no line for a kind is not limited for that kind. A caller
// with several roles may do what any role that may make the call allows. Every
// action of a call is checked before the first runs, so a refusal changes
// nothing. The Scala agent applies the same rules in the same words
// (common Policy.scala, agent AccessLimits.scala); keep the two the same.

// limitKinds are the kinds a `limit` line may name.
var limitKinds = []string{"users", "groups", "usergroups", "packages", "units", "databases", "sqlusers", "containers", "images", "vhosts", "rabbitusers"}

// limitPattern is a name made of what account, group, package and unit names
// use, with an optional `*` at the end. A bare `*` limits nothing and is refused,
// so that a line which means nothing cannot be mistaken for one that does.
var limitPattern = regexp.MustCompile(`^[A-Za-z0-9_][A-Za-z0-9_.@:+~-]*\*?$`)

// imageLimitPattern is an image reference, or the start of one, with an optional
// `*` at the end: `quay.io/openstack.kolla/*` is every image of that repository
// path. It is the characters of an image reference (applycontainers.go), so it
// takes `/`, which no other kind's names do.
var imageLimitPattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._/:@+-]*\*?$`)

func limitPatternFor(kind string) *regexp.Regexp {
	if kind == "images" {
		return imageLimitPattern
	}
	return limitPattern
}

func (p *Policy) addLimit(role, kind, list string) error {
	if _, ok := p.Roles[role]; !ok {
		return fmt.Errorf("limit for role %s, which is not defined above it", role)
	}
	known := false
	for _, k := range limitKinds {
		known = known || k == kind
	}
	if !known {
		return fmt.Errorf("role %s: unknown limit kind %s (known: %s)", role, kind, strings.Join(limitKinds, ", "))
	}
	if _, again := p.Limits[role][kind]; again {
		return fmt.Errorf("role %s has two limit lines for %s", role, kind)
	}
	var patterns []string
	for _, pat := range strings.Split(list, ",") {
		pat = strings.TrimSpace(pat)
		if pat == "" {
			continue
		}
		if !limitPatternFor(kind).MatchString(pat) {
			return fmt.Errorf("role %s: %s is not a usable limit pattern (a name, with * allowed at the end only, and not * alone)", role, pat)
		}
		patterns = append(patterns, pat)
	}
	if len(patterns) == 0 {
		return fmt.Errorf("role %s has no patterns for %s", role, kind)
	}
	if p.Limits[role] == nil {
		p.Limits[role] = map[string][]string{}
	}
	p.Limits[role][kind] = patterns
	return nil
}

// limitMatches is whether name is the pattern, or starts with it when the
// pattern ends in `*`.
func limitMatches(pattern, name string) bool {
	if prefix, ok := strings.CutSuffix(pattern, "*"); ok {
		return strings.HasPrefix(name, prefix)
	}
	return pattern == name
}

// limitWords say what each kind limits, in the refusal.
var limitWords = map[string]string{
	"users":       "may change only the users",
	"groups":      "may change only the groups",
	"usergroups":  "may give a user only the groups",
	"packages":    "may install or remove only the packages",
	"units":       "may control only the units",
	"databases":   "may change only the databases",
	"sqlusers":    "may change only the database users",
	"containers":  "may remove only the containers",
	"images":      "may pull or remove only the images",
	"vhosts":      "may change only the RabbitMQ vhosts",
	"rabbitusers": "may change only the RabbitMQ users",
}

// LimitRefusal says why role may not act on name for kind, or is "" when it may:
// the role has no limit for the kind, or name matches one of its patterns.
func (p *Policy) LimitRefusal(role, kind, name string) string {
	patterns := p.Limits[role][kind]
	if len(patterns) == 0 {
		return ""
	}
	for _, pat := range patterns {
		if limitMatches(pat, name) {
			return ""
		}
	}
	return fmt.Sprintf("role '%s' %s %s; %s is not one of them",
		role, limitWords[kind], strings.Join(patterns, ", "), name)
}

// limitNeed is one name a call acts on.
type limitNeed struct{ kind, name string }

func needs(kind string, names ...string) []limitNeed {
	var out []limitNeed
	for _, n := range names {
		if n != "" {
			out = append(out, limitNeed{kind, n})
		}
	}
	return out
}

// accessNeeds are the names an ApplyAccess action acts on. A key is a way to log
// in as its user, so it counts as a change to that user.
func accessNeeds(a *pb.AccessAction) []limitNeed {
	switch x := a.Action.(type) {
	case *pb.AccessAction_CreateUser:
		u := x.CreateUser
		return append(needs("users", u.Name), needs("usergroups", append([]string{u.Group}, u.Groups...)...)...)
	case *pb.AccessAction_ModifyUser:
		u := x.ModifyUser
		return append(needs("users", u.Name), needs("usergroups", append([]string{u.Group}, u.AddGroups...)...)...)
	case *pb.AccessAction_DeleteUser:
		return needs("users", x.DeleteUser.Name)
	case *pb.AccessAction_CreateGroup:
		return needs("groups", x.CreateGroup.Name)
	case *pb.AccessAction_ModifyGroup:
		return needs("groups", x.ModifyGroup.Name)
	case *pb.AccessAction_DeleteGroup:
		return needs("groups", x.DeleteGroup.Name)
	case *pb.AccessAction_AddAuthorizedKey:
		return needs("users", x.AddAuthorizedKey.User)
	case *pb.AccessAction_RemoveAuthorizedKey:
		return needs("users", x.RemoveAuthorizedKey.User)
	}
	return nil
}

// softwareNeeds are the names an ApplySoftware action acts on.
func softwareNeeds(a *pb.SoftwareAction) []limitNeed {
	switch x := a.Action.(type) {
	case *pb.SoftwareAction_PackageInstall:
		return needs("packages", x.PackageInstall.Name)
	case *pb.SoftwareAction_PackageRemove:
		return needs("packages", x.PackageRemove.Name)
	case *pb.SoftwareAction_UnitControl:
		return needs("units", x.UnitControl.Unit)
	}
	return nil
}

// limitDeniedBy is nil when the caller may act on every name in all, else the
// refusal to send. Only the roles that may make the call `method` count: a role
// that has no operation for it, and so no limit line for it either, does not
// make the call unlimited. A name is allowed when any of those roles allows it.
// No policy, no certificate or a policy that does not parse is not refused
// here (the interceptor has refused those already).
func limitDeniedBy(files PolicyFiles, c Caller, method string, all []limitNeed) error {
	if !files.Present || c.Cert == nil || len(all) == 0 {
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
	var callers []string
	for _, r := range roles {
		if p.Refusal(r, method) == "" {
			callers = append(callers, r)
		}
	}
	if len(callers) == 0 {
		return nil
	}
	for _, n := range all {
		var reasons []string
		allowed := false
		for _, r := range callers {
			w := p.LimitRefusal(r, n.kind, n.name)
			if w == "" {
				allowed = true
				break
			}
			reasons = append(reasons, w)
		}
		if !allowed {
			text := strings.Join(reasons, "; ")
			log.Printf("limit %s as %s REFUSED: %s", c.who(), strings.Join(callers, ","), text)
			return status.Error(codes.PermissionDenied, "refused: "+text)
		}
	}
	return nil
}

func limitDenied(ctx context.Context, method string, all []limitNeed) error {
	return limitDeniedBy(ReadPolicyFiles(PolicyPath, RevokedPath), callerFrom(ctx), method, all)
}

func accessLimitDenied(ctx context.Context, actions []*pb.AccessAction) error {
	var all []limitNeed
	for _, a := range actions {
		all = append(all, accessNeeds(a)...)
	}
	return limitDenied(ctx, "ApplyAccess", all)
}

func softwareLimitDenied(ctx context.Context, actions []*pb.SoftwareAction) error {
	var all []limitNeed
	for _, a := range actions {
		all = append(all, softwareNeeds(a)...)
	}
	return limitDenied(ctx, "ApplySoftware", all)
}
