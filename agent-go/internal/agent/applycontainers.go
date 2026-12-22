// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"context"
	"fmt"
	"os/exec"
	"regexp"
	"strings"
	"time"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
)

// ApplyContainers removes containers and images and pulls images, by running
// `podman` itself with fixed argument lists: no shell. It is its own policy
// operation, `apply-containers`, since an image the node pulls runs as root.
// A role with `limit` lines for `containers` and `images` may remove only the
// containers, and pull or remove only the images, they name
// (containerlimits.go); a refusal comes before anything is changed. It stops at
// the first action that fails and says how far it got.
func (s *Service) ApplyContainers(ctx context.Context, req *pb.ApplyContainersRequest) (*pb.ApplyReply, error) {
	if err := containerLimitDenied(ctx, req.Actions); err != nil {
		return nil, err
	}
	reply := &pb.ApplyReply{}
	for i, a := range req.Actions {
		if err := applyOneContainer(a); err != nil {
			reply.Error = validUTF8(fmt.Sprintf("%s: %s", describeContainerAction(a), err.Error()))
			return reply, nil
		}
		reply.Completed = int32(i + 1)
	}
	return reply, nil
}

func describeContainerAction(a *pb.ContainerAction) string {
	switch x := a.Action.(type) {
	case *pb.ContainerAction_RemoveContainer:
		return "remove container " + x.RemoveContainer.Name
	case *pb.ContainerAction_RemoveImage:
		return "remove image " + x.RemoveImage.Image
	case *pb.ContainerAction_PullImage:
		return "pull image " + x.PullImage.Image
	}
	return "unknown action"
}

// A container name as podman takes it.
var containerWord = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_.-]*$`)

// An image reference: a name, a registry with a port, a tag or a digest. No
// space, quote or option.
var imageWord = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._/:@+-]*$`)

func needContainerName(s string) error {
	if !containerWord.MatchString(s) {
		return fmt.Errorf("not a valid container name: %q", s)
	}
	return nil
}

func needImage(s string) error {
	if !imageWord.MatchString(s) {
		return fmt.Errorf("not a valid image reference: %q", s)
	}
	return nil
}

// Whether the node has podman, and how long a pull waits between tries; tests
// replace them.
var (
	havePodman = func() bool { _, err := exec.LookPath("podman"); return err == nil }
	pullPause  = 15 * time.Second
)

func podmanExists(kind, name string) bool {
	if !havePodman() {
		return false
	}
	_, err := runPodmanCommand(30*time.Second, false, kind, "exists", name)
	return err == nil
}

func applyOneContainer(a *pb.ContainerAction) error {
	switch x := a.Action.(type) {
	case *pb.ContainerAction_RemoveContainer:
		n := x.RemoveContainer.Name
		if err := needContainerName(n); err != nil {
			return err
		}
		if !podmanExists("container", n) {
			return nil
		}
		_, err := runPodmanCommand(2*time.Minute, true, "rm", "-f", n)
		return err
	case *pb.ContainerAction_RemoveImage:
		img := x.RemoveImage.Image
		if err := needImage(img); err != nil {
			return err
		}
		if !podmanExists("image", img) {
			return nil
		}
		_, err := runPodmanCommand(2*time.Minute, true, "rmi", "-f", img)
		return err
	case *pb.ContainerAction_PullImage:
		return pullImage(x.PullImage)
	}
	return fmt.Errorf("an action this agent does not know")
}

func pullImage(p *pb.PullImage) error {
	if err := needImage(p.Image); err != nil {
		return err
	}
	if !havePodman() {
		return fmt.Errorf("podman is not installed on this node")
	}
	if podmanExists("image", p.Image) {
		return nil
	}
	attempts, pause := int(p.Attempts), time.Duration(p.PauseSeconds)*time.Second
	if attempts <= 0 {
		attempts = 3
	}
	if p.PauseSeconds <= 0 {
		pause = pullPause
	}
	where := p.Hint
	if where == "" {
		where = "the image names in the manifest"
	}
	var last error
	for n := 1; n <= attempts; n++ {
		if _, last = runPodmanCommand(30*time.Minute, true, "pull", p.Image); last == nil {
			return nil
		}
		if n < attempts {
			time.Sleep(pause)
		}
	}
	return fmt.Errorf("could not pull %s after %d attempts - a registry or network failure, or a wrong image (check %s): %v", p.Image, attempts, where, last)
}

// observeContainer tells whether a container of that name exists; a node with
// no podman has none.
func observeContainer(name string) (map[string]string, error) {
	if err := needContainerName(name); err != nil {
		return nil, err
	}
	if podmanExists("container", name) {
		return map[string]string{"exists": "yes"}, nil
	}
	return map[string]string{"exists": "no"}, nil
}

// observeContainerImages tells which of the images (comma separated) the node
// has and which it lacks.
func observeContainerImages(images string) (map[string]string, error) {
	var missing, present []string
	for _, img := range strings.Split(images, ",") {
		if err := needImage(img); err != nil {
			return nil, err
		}
		if podmanExists("image", img) {
			present = append(present, img)
		} else {
			missing = append(missing, img)
		}
	}
	return map[string]string{"missing": strings.Join(missing, ","), "present": strings.Join(present, ",")}, nil
}
