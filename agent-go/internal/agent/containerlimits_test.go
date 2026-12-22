// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"strings"
	"testing"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
)

func removeContainerA(name string) *pb.ContainerAction {
	return &pb.ContainerAction{Action: &pb.ContainerAction_RemoveContainer{RemoveContainer: &pb.RemoveContainer{Name: name}}}
}
func removeImageA(image string) *pb.ContainerAction {
	return &pb.ContainerAction{Action: &pb.ContainerAction_RemoveImage{RemoveImage: &pb.RemoveImage{Image: image}}}
}
func pullImageA(image string) *pb.ContainerAction {
	return &pb.ContainerAction{Action: &pb.ContainerAction_PullImage{PullImage: &pb.PullImage{Image: image}}}
}

const containerPolicyText = `default_role admin
role ctrapplier facts,observe,apply-containers
role ctrlimited facts,observe,apply-containers
limit ctrlimited containers app-*,bootstrap
limit ctrlimited images quay.io/openstack.kolla/*,localhost/app:1
role other facts,observe
role admin all
`

func TestContainerNeeds(t *testing.T) {
	str := func(n []limitNeed) string {
		var s []string
		for _, x := range n {
			s = append(s, x.kind+":"+x.name)
		}
		return strings.Join(s, ",")
	}
	for _, c := range []struct {
		a    *pb.ContainerAction
		want string
	}{
		{removeContainerA("app-1"), "containers:app-1"},
		{removeImageA("quay.io/x/y:1"), "images:quay.io/x/y:1"},
		{pullImageA("quay.io/x/y:1"), "images:quay.io/x/y:1"},
		{&pb.ContainerAction{}, ""},
	} {
		if got := str(containerNeeds(c.a)); got != c.want {
			t.Errorf("%v: %q, want %q", c.a, got, c.want)
		}
	}
}

func TestContainerLimitsParse(t *testing.T) {
	p, err := ParsePolicy(containerPolicyText)
	if err != nil {
		t.Fatal(err)
	}
	if got := strings.Join(p.Limits["ctrlimited"]["images"], "|"); got != "quay.io/openstack.kolla/*|localhost/app:1" {
		t.Errorf("images: %q", got)
	}
	// An image pattern takes a slash, a colon and an @, which no other kind's names do.
	for text, want := range map[string]string{
		"role r facts\nlimit r images *\n":                   "not a usable limit pattern",
		"role r facts\nlimit r images a*b\n":                 "not a usable limit pattern",
		"role r facts\nlimit r images /etc/x\n":              "not a usable limit pattern",
		"role r facts\nlimit r images -x\n":                  "not a usable limit pattern",
		"role r facts\nlimit r containers quay.io/x\n":       "not a usable limit pattern",
		"role r facts\nlimit r packages quay.io/x\n":         "not a usable limit pattern",
		"role r facts\nlimit r images a\nlimit r images b\n": "two limit lines for images",
	} {
		_, err := ParsePolicy("default_role r\n" + text)
		if err == nil || !strings.Contains(err.Error(), want) {
			t.Errorf("%q: want %q, got %v", text, want, err)
		}
	}
	if _, err := ParsePolicy("default_role r\nrole r facts\nlimit r images quay.io/openstack.kolla/mariadb-server:2025.1@sha256:abc\n"); err != nil {
		t.Errorf("a tag and a digest: %v", err)
	}
}

func TestContainerLimits(t *testing.T) {
	captureRefusals(t)
	f := files(containerPolicyText, "")
	limited := Caller{Cert: operatorCert("carol", "ctrlimited", 4)}
	open := Caller{Cert: operatorCert("alice", "ctrapplier", 1)}
	call := func(c Caller, a *pb.ContainerAction) error {
		return limitDeniedBy(f, c, "ApplyContainers", containerNeeds(a))
	}

	for _, a := range []*pb.ContainerAction{
		removeContainerA("app-web"), removeContainerA("bootstrap"),
		pullImageA("quay.io/openstack.kolla/nova-api:2025.1-ubuntu-noble"),
		removeImageA("quay.io/openstack.kolla/nova-api:2025.1-ubuntu-noble"),
		pullImageA("localhost/app:1"),
	} {
		if err := call(limited, a); err != nil {
			t.Errorf("%v refused: %v", a, err)
		}
	}
	err := call(limited, removeContainerA("mariadb"))
	if status.Code(err) != codes.PermissionDenied ||
		!strings.Contains(err.Error(), "refused: role 'ctrlimited' may remove only the containers app-*, bootstrap; mariadb is not one of them") {
		t.Errorf("an unlisted container: %v", err)
	}
	err = call(limited, pullImageA("docker.io/evil/miner:latest"))
	if err == nil || !strings.Contains(err.Error(),
		"may pull or remove only the images quay.io/openstack.kolla/*, localhost/app:1; docker.io/evil/miner:latest is not one of them") {
		t.Errorf("an unlisted image: %v", err)
	}
	// A reference must start with the prefix: another registry, a longer name and a tag of another image do not match.
	for _, img := range []string{"evil.io/quay.io/openstack.kolla/x", "quay.io/openstack.kollax/x", "localhost/app:2", "localhost/app"} {
		if err := call(limited, removeImageA(img)); err == nil {
			t.Errorf("%s was allowed", img)
		}
	}
	// A role with no limit line is not limited; neither is the default role.
	if err := call(open, pullImageA("docker.io/anything:1")); err != nil {
		t.Errorf("role with no limits: %v", err)
	}
	if err := call(Caller{Cert: orchestratorCert(3)}, removeContainerA("mariadb")); err != nil {
		t.Errorf("default role admin: %v", err)
	}
	// One name among several that is not listed refuses the whole call.
	both := append(containerNeeds(removeContainerA("app-1")), containerNeeds(removeContainerA("rabbitmq"))...)
	if err := limitDeniedBy(f, limited, "ApplyContainers", both); err == nil || !strings.Contains(err.Error(), "rabbitmq is not one of them") {
		t.Errorf("one bad name among two: %v", err)
	}
}
