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

// ApplyRabbit makes or removes a RabbitMQ vhost and its user on the broker
// that runs as the container `rabbitmq` on this node, by running `podman exec
// rabbitmq rabbitmqctl ...` itself with fixed argument lists: no shell. It is
// its own policy operation, `apply-rabbit`, since the broker's administrator
// can read and change every queue. A role without the operation `all` is
// refused the broker's own account `guest`, and a role with `limit` lines only
// the vhosts and users they name (rabbitlimits.go); a refusal comes before
// anything is changed. It stops at the first action that fails and
// says how far it got.
func (s *Service) ApplyRabbit(ctx context.Context, req *pb.ApplyRabbitRequest) (*pb.ApplyReply, error) {
	if err := rabbitDenied(ctx, req.Actions); err != nil {
		return nil, err
	}
	if err := rabbitLimitDenied(ctx, req.Actions); err != nil {
		return nil, err
	}
	reply := &pb.ApplyReply{}
	for i, a := range req.Actions {
		if err := applyOneRabbit(a); err != nil {
			reply.Error = validUTF8(fmt.Sprintf("%s: %s", describeRabbitAction(a), err.Error()))
			return reply, nil
		}
		reply.Completed = int32(i + 1)
	}
	return reply, nil
}

func describeRabbitAction(a *pb.RabbitAction) string {
	switch x := a.Action.(type) {
	case *pb.RabbitAction_Ensure:
		return "ensure rabbit account " + x.Ensure.User + " in " + x.Ensure.Vhost
	case *pb.RabbitAction_Drop:
		return "drop rabbit account " + x.Drop.User + " in " + x.Drop.Vhost
	}
	return "unknown action"
}

// A vhost or user: letters, digits, underscores, hyphens and dots, not
// starting with a hyphen (it would be read as an option).
var rabbitWord = regexp.MustCompile(`^[A-Za-z0-9_.][A-Za-z0-9_.-]*$`)

func needRabbitName(what, s string, allowDefault bool) error {
	if allowDefault && s == "/" {
		return nil
	}
	if !rabbitWord.MatchString(s) {
		return fmt.Errorf("not a valid %s: %q", what, s)
	}
	return nil
}

func applyOneRabbit(a *pb.RabbitAction) error {
	switch x := a.Action.(type) {
	case *pb.RabbitAction_Ensure:
		e := x.Ensure
		if err := needRabbitName("vhost", e.Vhost, true); err != nil {
			return err
		}
		if err := needRabbitName("user", e.User, false); err != nil {
			return err
		}
		if strings.ContainsRune(e.Password, 0) {
			return fmt.Errorf("not a valid password")
		}
		err := ensureRabbitAccount(e)
		if err != nil && e.Password != "" {
			// rabbitmqctl can echo its arguments, password and all.
			err = fmt.Errorf("%s", strings.ReplaceAll(err.Error(), e.Password, "***"))
		}
		return err
	case *pb.RabbitAction_Drop:
		d := x.Drop
		if d.Vhost == "/" {
			return fmt.Errorf("the default vhost is never removed")
		}
		if err := needRabbitName("vhost", d.Vhost, false); err != nil {
			return err
		}
		if err := needRabbitName("user", d.User, false); err != nil {
			return err
		}
		return dropRabbitAccount(d)
	}
	return fmt.Errorf("an action this agent does not know")
}

// runPodmanCommand is what runs podman; tests replace it. It returns what
// podman printed (and, with `both`, what it printed as errors too), and an
// error, with the output in it, when it did not succeed.
var runPodmanCommand = func(timeout time.Duration, both bool, args ...string) (string, error) {
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	var out, errs bytes.Buffer
	cmd := exec.CommandContext(ctx, "podman", args...)
	cmd.Stdout = &out
	cmd.Stderr = &errs
	if err := cmd.Run(); err != nil {
		said := strings.TrimSpace(out.String() + "\n" + errs.String())
		if said == "" {
			return "", fmt.Errorf("podman: %v", err)
		}
		if len(said) > 2000 {
			said = said[len(said)-2000:]
		}
		return "", fmt.Errorf("podman: %s", said)
	}
	if both {
		return out.String() + errs.String(), nil
	}
	return out.String(), nil
}

func rabbitctl(timeout time.Duration, args ...string) (string, error) {
	return runPodmanCommand(timeout, false, append([]string{"exec", "rabbitmq", "rabbitmqctl"}, args...)...)
}

// rabbitRunning tells whether a container named rabbitmq is running.
func rabbitRunning() (bool, error) {
	out, err := runPodmanCommand(20*time.Second, false, "ps", "-q", "--filter", "name=^rabbitmq$")
	if err != nil {
		return false, err
	}
	return strings.TrimSpace(out) != "", nil
}

// firstFields is the first word of each line.
func firstFields(out string) map[string]bool {
	set := map[string]bool{}
	for _, l := range strings.Split(out, "\n") {
		if f := strings.Fields(l); len(f) > 0 {
			set[f[0]] = true
		}
	}
	return set
}

func rabbitVhostExists(vhost string) (bool, error) {
	out, err := rabbitctl(30*time.Second, "list_vhosts", "-q")
	if err != nil {
		return false, err
	}
	for _, l := range strings.Split(out, "\n") {
		if strings.TrimSpace(l) == vhost {
			return true, nil
		}
	}
	return false, nil
}

func rabbitUserExists(user string) (bool, error) {
	out, err := rabbitctl(30*time.Second, "list_users", "-q")
	if err != nil {
		return false, err
	}
	return firstFields(out)[user], nil
}

func ensureRabbitAccount(e *pb.EnsureRabbitAccount) error {
	up, err := rabbitRunning()
	if err != nil {
		return err
	}
	if !up {
		return fmt.Errorf("no running 'rabbitmq' container on this node - apply rabbitmq_single_node.scala first")
	}
	if e.Vhost != "/" {
		has, err := rabbitVhostExists(e.Vhost)
		if err != nil {
			return err
		}
		if !has {
			if _, err := rabbitctl(time.Minute, "add_vhost", e.Vhost); err != nil {
				return err
			}
		}
	}
	has, err := rabbitUserExists(e.User)
	if err != nil {
		return err
	}
	verb := "add_user"
	if has {
		verb = "change_password"
	}
	if _, err := rabbitctl(time.Minute, verb, e.User, e.Password); err != nil {
		return err
	}
	_, err = rabbitctl(time.Minute, "set_permissions", "-p", e.Vhost, e.User, ".*", ".*", ".*")
	return err
}

// dropRabbitAccount removes the vhost and the user; one that is already gone,
// or a node with no running broker, is not an error.
func dropRabbitAccount(d *pb.DropRabbitAccount) error {
	up, err := rabbitRunning()
	if err != nil {
		return err
	}
	if !up {
		return nil
	}
	_, _ = rabbitctl(time.Minute, "delete_vhost", d.Vhost)
	_, _ = rabbitctl(time.Minute, "delete_user", d.User)
	return nil
}

// observeRabbitAccount tells whether the vhost is there, the user can
// authenticate with the password and has full permissions on it. Anything
// less, a node with no running broker included, is "no": the apply then says
// what is wrong.
func observeRabbitAccount(vhost string, args map[string]string) (map[string]string, error) {
	if err := needRabbitName("vhost", vhost, true); err != nil {
		return nil, err
	}
	user := args["user"]
	if err := needRabbitName("user", user, false); err != nil {
		return nil, err
	}
	no := map[string]string{"login": "no"}
	up, err := rabbitRunning()
	if err != nil {
		return nil, err
	}
	if !up {
		return no, nil
	}
	if vhost != "/" {
		if has, err := rabbitVhostExists(vhost); err != nil || !has {
			return no, nil
		}
	}
	if _, err := rabbitctl(time.Minute, "authenticate_user", user, args["password"]); err != nil {
		return no, nil
	}
	out, err := rabbitctl(time.Minute, "list_permissions", "-p", vhost, "-q")
	if err != nil {
		return no, nil
	}
	for _, l := range strings.Split(out, "\n") {
		f := strings.Split(strings.TrimRight(l, "\r"), "\t")
		if len(f) >= 4 && f[0] == user && f[1] == ".*" && f[2] == ".*" && f[3] == ".*" {
			return map[string]string{"login": "yes"}, nil
		}
	}
	return no, nil
}

// observeRabbitExists tells whether the vhost or the user is there; a node
// with no running broker has neither.
func observeRabbitExists(vhost, user string) (map[string]string, error) {
	if err := needRabbitName("vhost", vhost, false); err != nil {
		return nil, err
	}
	if err := needRabbitName("user", user, false); err != nil {
		return nil, err
	}
	up, err := rabbitRunning()
	if err != nil {
		return nil, err
	}
	if !up {
		return map[string]string{"exists": "no"}, nil
	}
	hv, err := rabbitVhostExists(vhost)
	if err != nil {
		return nil, err
	}
	hu, err := rabbitUserExists(user)
	if err != nil {
		return nil, err
	}
	if hv || hu {
		return map[string]string{"exists": "yes"}, nil
	}
	return map[string]string{"exists": "no"}, nil
}
