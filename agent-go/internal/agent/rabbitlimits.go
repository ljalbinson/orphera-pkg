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

// Built-in refusal and name limits for ApplyRabbit (docs/RESOURCE-LIMITS-DESIGN.md,
// L4). The broker is made with the user `guest`, whose password is `guest` and
// who may log in from the node itself: EnsureRabbitAccount with that user sets
// its password and gives it full permissions on a vhost, and DropRabbitAccount
// removes it. A role without the operation `all` is therefore refused the
// account `guest`, whatever its limits. The `limit` kinds `vhosts` and
// `rabbitusers` narrow it to the vhosts and users a role needs; the default
// vhost `/` is not a name a limit pattern can match, so a role with a `vhosts`
// limit never reaches it. A node with no policy, and a role with `all`, are not
// limited. RabbitMQ names are case-sensitive, so `Guest` is another user. The
// Scala agent applies the same rules in the same words (NameLimits.scala,
// RabbitLimits.scala); keep the two the same.

// rabbitSystemUsers are the accounts the broker makes for itself.
var rabbitSystemUsers = []string{"guest"}

func rabbitRisk(a *pb.RabbitAction) string {
	switch x := a.Action.(type) {
	case *pb.RabbitAction_Ensure:
		for _, u := range rabbitSystemUsers {
			if x.Ensure.User == u {
				return fmt.Sprintf("sets the password of the broker account %s and gives it permissions", u)
			}
		}
	case *pb.RabbitAction_Drop:
		for _, u := range rabbitSystemUsers {
			if x.Drop.User == u {
				return fmt.Sprintf("drops the broker account %s", u)
			}
		}
	}
	return ""
}

// rabbitRefusalText is the words of a refusal, the same in both agents.
func rabbitRefusalText(roles []string, risk string) string {
	return fmt.Sprintf("role '%s' may not make this change: it %s (an account of the broker itself; only a role with the operation all may make it)",
		strings.Join(roles, ","), risk)
}

// rabbitNeeds are the names a rabbit action acts on.
func rabbitNeeds(a *pb.RabbitAction) []limitNeed {
	switch x := a.Action.(type) {
	case *pb.RabbitAction_Ensure:
		return append(needs("vhosts", x.Ensure.Vhost), needs("rabbitusers", x.Ensure.User)...)
	case *pb.RabbitAction_Drop:
		return append(needs("vhosts", x.Drop.Vhost), needs("rabbitusers", x.Drop.User)...)
	}
	return nil
}

// rabbitDeniedBy is nil when the caller may make the actions, else the refusal
// to send; the shape of databaseDeniedBy. A refusal comes before anything is
// changed.
func rabbitDeniedBy(files PolicyFiles, c Caller, actions []*pb.RabbitAction) error {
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
		if risk := rabbitRisk(a); risk != "" {
			text := rabbitRefusalText(roles, risk)
			log.Printf("rabbit %s as %s REFUSED: %s", c.who(), strings.Join(roles, ","), text)
			return status.Error(codes.PermissionDenied, "refused: "+text)
		}
	}
	return nil
}

// rabbitDenied is rabbitDeniedBy for the caller of ctx, by this node's policy.
func rabbitDenied(ctx context.Context, actions []*pb.RabbitAction) error {
	return rabbitDeniedBy(ReadPolicyFiles(PolicyPath, RevokedPath), callerFrom(ctx), actions)
}

func rabbitLimitDenied(ctx context.Context, actions []*pb.RabbitAction) error {
	var all []limitNeed
	for _, a := range actions {
		all = append(all, rabbitNeeds(a)...)
	}
	return limitDenied(ctx, "ApplyRabbit", all)
}
