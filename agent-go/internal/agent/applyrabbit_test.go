// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"context"
	"fmt"
	"sort"
	"strings"
	"testing"
	"time"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
)

// fakeBroker stands in for podman and the rabbitmqctl in the container.
type fakeBroker struct {
	running bool
	vhosts  map[string]bool
	users   map[string]string // user -> password
	perms   map[string]bool   // "vhost\x00user" -> full permissions
	calls   []string
	fail    string // a call containing this fails
}

func newBroker() *fakeBroker {
	return &fakeBroker{running: true, vhosts: map[string]bool{"/": true}, users: map[string]string{}, perms: map[string]bool{}}
}

func (b *fakeBroker) install(t *testing.T) {
	t.Helper()
	old := runPodmanCommand
	t.Cleanup(func() { runPodmanCommand = old })
	runPodmanCommand = func(_ time.Duration, _ bool, args ...string) (string, error) {
		line := strings.Join(args, " ")
		b.calls = append(b.calls, line)
		if b.fail != "" && strings.Contains(line, b.fail) {
			return "", fmt.Errorf("podman: boom %s", line)
		}
		if args[0] == "ps" {
			if b.running {
				return "abc123\n", nil
			}
			return "", nil
		}
		if len(args) < 3 || args[0] != "exec" || args[1] != "rabbitmq" || args[2] != "rabbitmqctl" {
			return "", fmt.Errorf("podman: unexpected %s", line)
		}
		a := args[3:]
		switch a[0] {
		case "list_vhosts":
			var out []string
			for v := range b.vhosts {
				out = append(out, v)
			}
			sort.Strings(out)
			return strings.Join(out, "\n") + "\n", nil
		case "list_users":
			var out []string
			for u := range b.users {
				out = append(out, u+"\t[]")
			}
			sort.Strings(out)
			return strings.Join(out, "\n") + "\n", nil
		case "add_vhost":
			b.vhosts[a[1]] = true
		case "add_user":
			b.users[a[1]] = a[2]
		case "change_password":
			b.users[a[1]] = a[2]
		case "set_permissions":
			b.perms[a[2]+"\x00"+a[3]] = true
		case "authenticate_user":
			if pw, ok := b.users[a[1]]; !ok || pw != a[2] {
				return "", fmt.Errorf("podman: authentication failed")
			}
		case "list_permissions":
			var out []string
			for k := range b.perms {
				p := strings.SplitN(k, "\x00", 2)
				if p[0] == a[2] {
					out = append(out, p[1]+"\t.*\t.*\t.*")
				}
			}
			return strings.Join(out, "\n") + "\n", nil
		case "delete_vhost":
			delete(b.vhosts, a[1])
		case "delete_user":
			delete(b.users, a[1])
		default:
			return "", fmt.Errorf("podman: unknown %s", a[0])
		}
		return "", nil
	}
}

func ensureR(vhost, user, pw string) *pb.RabbitAction {
	return &pb.RabbitAction{Action: &pb.RabbitAction_Ensure{Ensure: &pb.EnsureRabbitAccount{Vhost: vhost, User: user, Password: pw}}}
}

func dropR(vhost, user string) *pb.RabbitAction {
	return &pb.RabbitAction{Action: &pb.RabbitAction_Drop{Drop: &pb.DropRabbitAccount{Vhost: vhost, User: user}}}
}

func applyRabbit(t *testing.T, actions ...*pb.RabbitAction) *pb.ApplyReply {
	t.Helper()
	r, err := NewService().ApplyRabbit(context.Background(), &pb.ApplyRabbitRequest{Actions: actions})
	if err != nil {
		t.Fatal(err)
	}
	return r
}

func TestApplyRabbitEnsureAndRepeat(t *testing.T) {
	b := newBroker()
	b.install(t)
	r := applyRabbit(t, ensureR("nova", "nova", "pw1"))
	if r.Error != "" || r.Completed != 1 || !b.vhosts["nova"] || b.users["nova"] != "pw1" || !b.perms["nova\x00nova"] {
		t.Fatalf("%+v %+v", r, b)
	}
	if !strings.Contains(strings.Join(b.calls, "|"), "add_user nova pw1") {
		t.Errorf("calls %q", b.calls)
	}
	b.calls = nil
	r = applyRabbit(t, ensureR("nova", "nova", "pw2"))
	if r.Error != "" || b.users["nova"] != "pw2" {
		t.Fatalf("%+v", r)
	}
	joined := strings.Join(b.calls, "|")
	if strings.Contains(joined, "add_vhost") || strings.Contains(joined, "add_user") || !strings.Contains(joined, "change_password nova pw2") {
		t.Errorf("a repeat changes the password and makes nothing again: %q", b.calls)
	}
}

func TestApplyRabbitDefaultVhostIsNotMade(t *testing.T) {
	b := newBroker()
	b.install(t)
	r := applyRabbit(t, ensureR("/", "guest2", "pw"))
	if r.Error != "" || b.users["guest2"] != "pw" || !b.perms["/\x00guest2"] {
		t.Fatalf("%+v", r)
	}
	if strings.Contains(strings.Join(b.calls, "|"), "add_vhost") || strings.Contains(strings.Join(b.calls, "|"), "list_vhosts") {
		t.Errorf("the default vhost is not looked for or made: %q", b.calls)
	}
}

func TestApplyRabbitNoBroker(t *testing.T) {
	b := newBroker()
	b.running = false
	b.install(t)
	r := applyRabbit(t, ensureR("v", "u", "p"))
	if !strings.Contains(r.Error, "no running 'rabbitmq' container") || r.Completed != 0 {
		t.Errorf("%+v", r)
	}
	if r := applyRabbit(t, dropR("v", "u")); r.Error != "" {
		t.Errorf("nothing to remove without a broker: %+v", r)
	}
}

func TestApplyRabbitDrop(t *testing.T) {
	b := newBroker()
	b.install(t)
	applyRabbit(t, ensureR("v", "u", "p"))
	r := applyRabbit(t, dropR("v", "u"))
	if r.Error != "" || b.vhosts["v"] || len(b.users) != 0 {
		t.Fatalf("%+v %+v", r, b)
	}
	if r := applyRabbit(t, dropR("v", "u")); r.Error != "" {
		t.Errorf("removing what is gone succeeds: %+v", r)
	}
}

func TestApplyRabbitRefusals(t *testing.T) {
	for _, a := range []*pb.RabbitAction{
		ensureR("", "u", "p"),
		ensureR("v", "", "p"),
		ensureR("-p", "u", "p"),
		ensureR("v", "-u", "p"),
		ensureR("v w", "u", "p"),
		ensureR("v", "u;x", "p"),
		ensureR("v", "u", "p\x00"),
		dropR("/", "u"),
		dropR("v", "u w"),
		{},
	} {
		b := newBroker()
		b.install(t)
		r := applyRabbit(t, a)
		if r.Error == "" || len(b.calls) != 0 {
			t.Errorf("should be refused without running anything: %v -> %+v %q", a, r, b.calls)
		}
	}
}

func TestApplyRabbitHidesPassword(t *testing.T) {
	b := newBroker()
	b.fail = "add_user"
	b.install(t)
	r := applyRabbit(t, ensureR("v", "u", "secret-pw"))
	if r.Error == "" || strings.Contains(r.Error, "secret-pw") || !strings.Contains(r.Error, "***") {
		t.Errorf("the password must not be in the error: %q", r.Error)
	}
}

func TestObserveRabbitAccount(t *testing.T) {
	b := newBroker()
	b.install(t)
	obs := func(vhost, user, pw string) map[string]string {
		v, err := observeOne(&pb.Observation{Kind: "rabbit_account", Target: vhost, Args: map[string]string{"user": user, "password": pw}})
		if err != nil {
			t.Fatal(err)
		}
		return v
	}
	if obs("v", "u", "p")["login"] != "no" {
		t.Error("nothing there is no")
	}
	applyRabbit(t, ensureR("v", "u", "p"))
	if obs("v", "u", "p")["login"] != "yes" {
		t.Error("made and authenticating is yes")
	}
	if obs("v", "u", "other")["login"] != "no" {
		t.Error("the wrong password is no")
	}
	delete(b.perms, "v\x00u")
	if obs("v", "u", "p")["login"] != "no" {
		t.Error("without permissions is no")
	}
	b.running = false
	if obs("v", "u", "p")["login"] != "no" {
		t.Error("no broker is no")
	}
	if _, err := observeOne(&pb.Observation{Kind: "rabbit_account", Target: "-x", Args: map[string]string{"user": "u"}}); err == nil {
		t.Error("a bad vhost is refused")
	}
}

func TestObserveRabbitExists(t *testing.T) {
	b := newBroker()
	b.install(t)
	obs := func() string {
		v, err := observeOne(&pb.Observation{Kind: "rabbit_exists", Target: "v", Args: map[string]string{"user": "u"}})
		if err != nil {
			t.Fatal(err)
		}
		return v["exists"]
	}
	if obs() != "no" {
		t.Error("nothing there")
	}
	b.users["u"] = "p"
	if obs() != "yes" {
		t.Error("the user is there")
	}
	delete(b.users, "u")
	b.vhosts["v"] = true
	if obs() != "yes" {
		t.Error("the vhost is there")
	}
	b.running = false
	if obs() != "no" {
		t.Error("no broker has neither")
	}
}

func TestApplyRabbitOperation(t *testing.T) {
	if got := operationOf("ApplyRabbit"); got != "apply-rabbit" {
		t.Errorf("operation %q", got)
	}
}
