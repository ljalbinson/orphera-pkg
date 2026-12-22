// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"strings"
	"testing"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
)

const rabbitPolicyText = `default_role admin
role rmqapplier facts,observe,apply-rabbit
role rmqlimited facts,observe,apply-rabbit
limit rmqlimited vhosts app_*,nova
limit rmqlimited rabbitusers app_*,nova
role boss all
role admin all
`

func TestRabbitRisk(t *testing.T) {
	for _, c := range []struct {
		a    *pb.RabbitAction
		want string
	}{
		{ensureR("nova", "nova", "pw"), ""},
		{ensureR("nova", "guest", "pw"), "sets the password of the broker account guest and gives it permissions"},
		{ensureR("/", "guest", "pw"), "sets the password of the broker account guest and gives it permissions"},
		{dropR("nova", "guest"), "drops the broker account guest"},
		{dropR("nova", "nova"), ""},
		{ensureR("nova", "Guest", "pw"), ""}, // RabbitMQ names are case-sensitive
		{ensureR("guest", "nova", "pw"), ""}, // a vhost may be called guest
		{&pb.RabbitAction{}, ""},
	} {
		if got := rabbitRisk(c.a); got != c.want {
			t.Errorf("%v: %q, want %q", c.a, got, c.want)
		}
	}
}

func TestRabbitDeniedBy(t *testing.T) {
	captureRefusals(t)
	applier := Caller{Cert: operatorCert("alice", "rmqapplier", 1)}
	risky := []*pb.RabbitAction{ensureR("nova", "nova", "pw"), ensureR("nova", "guest", "pw")}
	safe := []*pb.RabbitAction{ensureR("nova", "nova", "pw")}

	err := rabbitDeniedBy(files(rabbitPolicyText, ""), applier, risky)
	if status.Code(err) != codes.PermissionDenied ||
		!strings.Contains(err.Error(), "refused: role 'rmqapplier' may not make this change: it sets the password of the broker account guest and gives it permissions") ||
		!strings.Contains(err.Error(), "only a role with the operation all may make it") {
		t.Errorf("risky: %v", err)
	}
	if err := rabbitDeniedBy(files(rabbitPolicyText, ""), applier, safe); err != nil {
		t.Errorf("safe refused: %v", err)
	}
	if err := rabbitDeniedBy(files(rabbitPolicyText, ""), Caller{Cert: operatorCert("bob", "boss", 2)}, risky); err != nil {
		t.Errorf("a role with all is not limited: %v", err)
	}
	if err := rabbitDeniedBy(files(rabbitPolicyText, ""), Caller{Cert: orchestratorCert(3)}, risky); err != nil {
		t.Errorf("the default role admin has all: %v", err)
	}
	if err := rabbitDeniedBy(PolicyFiles{}, applier, risky); err != nil {
		t.Errorf("no policy, no limit: %v", err)
	}
	if err := rabbitDeniedBy(files("rubbish\n", ""), applier, risky); err != nil {
		t.Errorf("an unparseable policy is refused by the interceptor, not here: %v", err)
	}
	if err := rabbitDeniedBy(files(rabbitPolicyText, ""), Caller{}, risky); err != nil {
		t.Errorf("no certificate is refused by the interceptor, not here: %v", err)
	}
}

func TestRabbitNeeds(t *testing.T) {
	str := func(n []limitNeed) string {
		var s []string
		for _, x := range n {
			s = append(s, x.kind+":"+x.name)
		}
		return strings.Join(s, ",")
	}
	for _, c := range []struct {
		a    *pb.RabbitAction
		want string
	}{
		{ensureR("nova", "nova_user", "pw"), "vhosts:nova,rabbitusers:nova_user"},
		{dropR("nova", "nova_user"), "vhosts:nova,rabbitusers:nova_user"},
		{ensureR("/", "nova", "pw"), "vhosts:/,rabbitusers:nova"},
		{&pb.RabbitAction{}, ""},
	} {
		if got := str(rabbitNeeds(c.a)); got != c.want {
			t.Errorf("%v: %q, want %q", c.a, got, c.want)
		}
	}
}

func TestRabbitLimits(t *testing.T) {
	captureRefusals(t)
	f := files(rabbitPolicyText, "")
	limited := Caller{Cert: operatorCert("carol", "rmqlimited", 4)}
	open := Caller{Cert: operatorCert("alice", "rmqapplier", 1)}
	call := func(c Caller, a *pb.RabbitAction) error {
		return limitDeniedBy(f, c, "ApplyRabbit", rabbitNeeds(a))
	}

	for _, a := range []*pb.RabbitAction{ensureR("app_web", "app_web", "pw"), ensureR("nova", "nova", "pw"), dropR("app_x", "app_x")} {
		if err := call(limited, a); err != nil {
			t.Errorf("%v refused: %v", a, err)
		}
	}
	err := call(limited, ensureR("cinder", "nova", "pw"))
	if status.Code(err) != codes.PermissionDenied ||
		!strings.Contains(err.Error(), "refused: role 'rmqlimited' may change only the RabbitMQ vhosts app_*, nova; cinder is not one of them") {
		t.Errorf("an unlisted vhost: %v", err)
	}
	err = call(limited, ensureR("nova", "cinder", "pw"))
	if err == nil || !strings.Contains(err.Error(), "may change only the RabbitMQ users app_*, nova; cinder is not one of them") {
		t.Errorf("an unlisted user: %v", err)
	}
	// The default vhost is not a name a pattern can match.
	if err := call(limited, ensureR("/", "nova", "pw")); err == nil || !strings.Contains(err.Error(), "/ is not one of them") {
		t.Errorf("the default vhost: %v", err)
	}
	// A role with no limit line is not limited; neither is the default role.
	if err := call(open, ensureR("anything", "anyone", "pw")); err != nil {
		t.Errorf("role with no limits: %v", err)
	}
	if err := call(Caller{Cert: orchestratorCert(3)}, ensureR("/", "guest", "pw")); err != nil {
		t.Errorf("default role admin: %v", err)
	}
	// The limit patterns of the new kinds parse, and a slash is not one.
	if _, err := ParsePolicy("default_role r\nrole r facts,apply-rabbit\nlimit r vhosts nova*\nlimit r rabbitusers nova.user\n"); err != nil {
		t.Errorf("vhosts and rabbitusers: %v", err)
	}
	for _, text := range []string{"limit r vhosts /\n", "limit r vhosts *\n", "limit r rabbitusers a/b\n"} {
		if _, err := ParsePolicy("default_role r\nrole r facts\n" + text); err == nil || !strings.Contains(err.Error(), "not a usable limit pattern") {
			t.Errorf("%q: %v", text, err)
		}
	}
}
