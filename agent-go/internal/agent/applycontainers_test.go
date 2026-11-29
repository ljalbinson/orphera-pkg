// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"context"
	"fmt"
	"strings"
	"testing"
	"time"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
)

// fakePodman keeps the containers and images of a node.
type fakePodman struct {
	present    bool
	containers map[string]bool
	images     map[string]bool
	pullFails  int // the first this many pulls fail
	calls      []string
}

func newPodman() *fakePodman {
	return &fakePodman{present: true, containers: map[string]bool{}, images: map[string]bool{}}
}

func (p *fakePodman) install(t *testing.T) {
	t.Helper()
	oldRun, oldHave, oldPause := runPodmanCommand, havePodman, pullPause
	t.Cleanup(func() { runPodmanCommand, havePodman, pullPause = oldRun, oldHave, oldPause })
	havePodman = func() bool { return p.present }
	pullPause = time.Millisecond
	runPodmanCommand = func(_ time.Duration, _ bool, args ...string) (string, error) {
		p.calls = append(p.calls, strings.Join(args, " "))
		switch {
		case len(args) == 3 && args[0] == "container" && args[1] == "exists":
			if p.containers[args[2]] {
				return "", nil
			}
			return "", fmt.Errorf("podman: no such container")
		case len(args) == 3 && args[0] == "image" && args[1] == "exists":
			if p.images[args[2]] {
				return "", nil
			}
			return "", fmt.Errorf("podman: no such image")
		case len(args) == 3 && args[0] == "rm" && args[1] == "-f":
			delete(p.containers, args[2])
			return "", nil
		case len(args) == 3 && args[0] == "rmi" && args[1] == "-f":
			delete(p.images, args[2])
			return "", nil
		case len(args) == 2 && args[0] == "pull":
			if p.pullFails > 0 {
				p.pullFails--
				return "", fmt.Errorf("podman: 500 from the registry")
			}
			p.images[args[1]] = true
			return "", nil
		}
		return "", fmt.Errorf("podman: unexpected %v", args)
	}
}

func rmC(n string) *pb.ContainerAction {
	return &pb.ContainerAction{Action: &pb.ContainerAction_RemoveContainer{RemoveContainer: &pb.RemoveContainer{Name: n}}}
}
func rmI(i string) *pb.ContainerAction {
	return &pb.ContainerAction{Action: &pb.ContainerAction_RemoveImage{RemoveImage: &pb.RemoveImage{Image: i}}}
}
func pullI(i string) *pb.ContainerAction {
	return &pb.ContainerAction{Action: &pb.ContainerAction_PullImage{PullImage: &pb.PullImage{Image: i, Hint: "the manifest"}}}
}

func applyContainers(t *testing.T, actions ...*pb.ContainerAction) *pb.ApplyReply {
	t.Helper()
	r, err := NewService().ApplyContainers(context.Background(), &pb.ApplyContainersRequest{Actions: actions})
	if err != nil {
		t.Fatal(err)
	}
	return r
}

func TestApplyContainersRemove(t *testing.T) {
	p := newPodman()
	p.containers["keystone"] = true
	p.images["quay.io/x/keystone:1"] = true
	p.install(t)
	r := applyContainers(t, rmC("keystone"), rmI("quay.io/x/keystone:1"))
	if r.Error != "" || r.Completed != 2 || p.containers["keystone"] || p.images["quay.io/x/keystone:1"] {
		t.Fatalf("%+v %+v", r, p)
	}
	p.calls = nil
	r = applyContainers(t, rmC("keystone"), rmI("quay.io/x/keystone:1"))
	if r.Error != "" || strings.Contains(strings.Join(p.calls, "|"), "rm -f") {
		t.Errorf("what is gone is left alone: %+v %q", r, p.calls)
	}
}

func TestApplyContainersNoPodman(t *testing.T) {
	p := newPodman()
	p.present = false
	p.install(t)
	if r := applyContainers(t, rmC("a"), rmI("b")); r.Error != "" || len(p.calls) != 0 {
		t.Errorf("a node without podman has nothing to remove: %+v %q", r, p.calls)
	}
	if r := applyContainers(t, pullI("quay.io/x:1")); !strings.Contains(r.Error, "podman is not installed") {
		t.Errorf("%+v", r)
	}
}

func TestApplyContainersPull(t *testing.T) {
	p := newPodman()
	p.pullFails = 2
	p.install(t)
	r := applyContainers(t, pullI("quay.io/x/a:1"))
	if r.Error != "" || !p.images["quay.io/x/a:1"] {
		t.Fatalf("a pull is tried again: %+v", r)
	}
	p.calls = nil
	if r := applyContainers(t, pullI("quay.io/x/a:1")); r.Error != "" || strings.Contains(strings.Join(p.calls, "|"), "pull") {
		t.Errorf("an image the node has is not pulled: %+v %q", r, p.calls)
	}
	p.pullFails = 5
	r = applyContainers(t, pullI("quay.io/x/b:1"))
	if !strings.Contains(r.Error, "after 3 attempts") || !strings.Contains(r.Error, "the manifest") || r.Completed != 0 {
		t.Errorf("%+v", r)
	}
}

func TestApplyContainersStopsAtFirstFailure(t *testing.T) {
	p := newPodman()
	p.pullFails = 9
	p.install(t)
	r := applyContainers(t, rmC("a"), pullI("x/b:1"), rmC("c"))
	if r.Completed != 1 || !strings.Contains(r.Error, "pull image x/b:1") {
		t.Errorf("%+v", r)
	}
}

func TestApplyContainersRefusals(t *testing.T) {
	for _, a := range []*pb.ContainerAction{
		rmC(""), rmC("-f"), rmC("a b"), rmC("a/b"),
		rmI(""), rmI("-a"), rmI("a b"), rmI("a'b"),
		pullI(""), pullI("--tls-verify=false"), pullI("a;b"),
		{},
	} {
		p := newPodman()
		p.install(t)
		r := applyContainers(t, a)
		if r.Error == "" || len(p.calls) != 0 {
			t.Errorf("should be refused without running anything: %v -> %+v %q", a, r, p.calls)
		}
	}
}

func TestObserveContainers(t *testing.T) {
	p := newPodman()
	p.containers["k"] = true
	p.images["a:1"] = true
	p.install(t)
	v, err := observeOne(&pb.Observation{Kind: "container", Target: "k"})
	if err != nil || v["exists"] != "yes" {
		t.Errorf("%v %v", v, err)
	}
	v, _ = observeOne(&pb.Observation{Kind: "container", Target: "z"})
	if v["exists"] != "no" {
		t.Errorf("%v", v)
	}
	v, err = observeOne(&pb.Observation{Kind: "container_images", Target: "a:1,b:2,c:3"})
	if err != nil || v["present"] != "a:1" || v["missing"] != "b:2,c:3" {
		t.Errorf("%v %v", v, err)
	}
	p.present = false
	v, _ = observeOne(&pb.Observation{Kind: "container_images", Target: "a:1"})
	if v["present"] != "" || v["missing"] != "a:1" {
		t.Errorf("no podman means nothing there: %v", v)
	}
	for _, bad := range []*pb.Observation{
		{Kind: "container", Target: "-x"},
		{Kind: "container_images", Target: "a:1,b c"},
	} {
		if _, err := observeOne(bad); err == nil {
			t.Errorf("should be refused: %v", bad)
		}
	}
}

func TestApplyContainersOperation(t *testing.T) {
	if got := operationOf("ApplyContainers"); got != "apply-containers" {
		t.Errorf("operation %q", got)
	}
}
