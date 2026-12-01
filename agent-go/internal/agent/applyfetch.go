// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"context"
	"fmt"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
)

// ApplyFetch fetches files from a URL and makes apt repositories with their
// keys (fetch.go), with no curl, gpg or script on the node. Its own policy
// operation, `apply-fetch`. Every path an action names is checked against the
// caller's `paths` before anything is changed; it stops at the first action
// that fails and says how far it got.
func (s *Service) ApplyFetch(ctx context.Context, req *pb.ApplyFetchRequest) (*pb.ApplyReply, error) {
	for _, a := range req.Actions {
		for _, p := range fetchActionPaths(a) {
			if err := pathDenied(ctx, p); err != nil {
				return nil, err
			}
		}
	}
	reply := &pb.ApplyReply{}
	for i, a := range req.Actions {
		if err := applyOneFetch(a); err != nil {
			reply.Error = validUTF8(fmt.Sprintf("%s: %s", describeFetchAction(a), err.Error()))
			return reply, nil
		}
		reply.Completed = int32(i + 1)
	}
	return reply, nil
}

func applyOneFetch(a *pb.FetchAction) error {
	switch x := a.Action.(type) {
	case *pb.FetchAction_EnsureDownload:
		return ensureDownload(downloadFromPb(x.EnsureDownload))
	case *pb.FetchAction_EnsureAptRepository:
		return ensureApt(aptFromPb(x.EnsureAptRepository))
	}
	return fmt.Errorf("an action this agent does not know")
}

func describeFetchAction(a *pb.FetchAction) string {
	switch x := a.Action.(type) {
	case *pb.FetchAction_EnsureDownload:
		return "download " + x.EnsureDownload.Url
	case *pb.FetchAction_EnsureAptRepository:
		return "ensure apt repository " + x.EnsureAptRepository.SourcesFile
	}
	return "fetch action"
}

func downloadFromPb(m *pb.EnsureDownload) downloadSpec {
	return downloadSpec{URL: m.Url, Path: m.Path, Magic: m.Magic, Sha256: m.Sha256}
}

func aptFromPb(m *pb.EnsureAptRepository) aptRepoSpec {
	return aptRepoSpec{KeyURL: m.KeyUrl, Keyring: m.Keyring, SourcesFile: m.SourcesFile,
		Repository: m.Repository, Offers: m.Offers, Update: m.Update}
}

// fetchActionPaths are the files an action names, for the role's path limits.
func fetchActionPaths(a *pb.FetchAction) []string {
	switch x := a.Action.(type) {
	case *pb.FetchAction_EnsureDownload:
		return nonEmpty(x.EnsureDownload.Path, x.EnsureDownload.Path+".part")
	case *pb.FetchAction_EnsureAptRepository:
		return nonEmpty(x.EnsureAptRepository.Keyring, x.EnsureAptRepository.SourcesFile)
	}
	return nil
}

// fetchObservation is the pb action an observation of kind describes, built
// from its target and args, or nil when the kind is not a fetch kind.
func fetchObservation(kind, target string, args map[string]string) *pb.FetchAction {
	switch kind {
	case "download":
		return &pb.FetchAction{Action: &pb.FetchAction_EnsureDownload{EnsureDownload: &pb.EnsureDownload{
			Path: target, Magic: args["magic"], Sha256: args["sha256"]}}}
	case "apt_repository":
		return &pb.FetchAction{Action: &pb.FetchAction_EnsureAptRepository{EnsureAptRepository: &pb.EnsureAptRepository{
			SourcesFile: target, Keyring: args["keyring"], Repository: args["repository"], Offers: args["offers"]}}}
	}
	return nil
}

// observeFetch answers whether the files a fetch item names are as the
// matching action would leave them: ok yes/no, and why. Nothing is changed.
func observeFetch(kind, target string, args map[string]string) (map[string]string, error) {
	a := fetchObservation(kind, target, args)
	if a == nil {
		return nil, fmt.Errorf("unknown kind of observation: %q", kind)
	}
	switch x := a.Action.(type) {
	case *pb.FetchAction_EnsureDownload:
		d := downloadFromPb(x.EnsureDownload)
		if err := needFilePath("path", d.Path); err != nil {
			return nil, err
		}
		if !nameMagic.MatchString(d.Magic) || !nameSha.MatchString(d.Sha256) {
			return nil, fmt.Errorf("magic or sha256 is not valid")
		}
		return certAnswer(checkDownload(d)), nil
	case *pb.FetchAction_EnsureAptRepository:
		r := aptFromPb(x.EnsureAptRepository)
		for _, p := range []string{r.Keyring, r.SourcesFile} {
			if err := needFilePath("path", p); err != nil {
				return nil, err
			}
		}
		if !nameRepo.MatchString(r.Repository) || !namePkg.MatchString(r.Offers) {
			return nil, fmt.Errorf("repository or package is not valid")
		}
		return certAnswer(checkApt(r)), nil
	}
	return nil, fmt.Errorf("unknown kind of observation: %q", kind)
}
