// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"context"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
)

// Name limits for ApplyContainers (docs/RESOURCE-LIMITS-DESIGN.md, L4). An image
// the node pulls runs as root when a container uses it, and RemoveContainer
// removes any container, the database's and the broker's included, so a role
// with this operation is limited to what it needs: the `limit` kinds
// `containers` (the names RemoveContainer takes) and `images` (the references
// PullImage and RemoveImage take, each a reference or the start of one ending in
// `*`, such as `quay.io/openstack.kolla/*`). There is no built-in refusal: no
// container or image name is root by itself. A role with no line for a kind is
// not limited for it. The Scala agent applies the same rules in the same words
// (NameLimits.scala); keep the two the same.

// containerNeeds are the names a container action acts on.
func containerNeeds(a *pb.ContainerAction) []limitNeed {
	switch x := a.Action.(type) {
	case *pb.ContainerAction_RemoveContainer:
		return needs("containers", x.RemoveContainer.Name)
	case *pb.ContainerAction_RemoveImage:
		return needs("images", x.RemoveImage.Image)
	case *pb.ContainerAction_PullImage:
		return needs("images", x.PullImage.Image)
	}
	return nil
}

func containerLimitDenied(ctx context.Context, actions []*pb.ContainerAction) error {
	var all []limitNeed
	for _, a := range actions {
		all = append(all, containerNeeds(a)...)
	}
	return limitDenied(ctx, "ApplyContainers", all)
}
