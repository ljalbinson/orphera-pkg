// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
)

// ApplyOpenstack makes Nova flavors and key pairs, Neutron networks and
// security groups and Glance images, or removes them, by calling the cloud's own HTTPS API itself
// (a token from Keystone, then Nova or Neutron from the catalogue), with the CA
// file the request names: no script and no helper on the node. It is its own
// policy operation, `apply-openstack`, since the admin password in the request
// is the cloud's. It stops at the first action that fails and says how far it
// got.
func (s *Service) ApplyOpenstack(ctx context.Context, req *pb.ApplyOpenstackRequest) (*pb.ApplyReply, error) {
	// An image file the caller's role may not reach (its `paths`) refuses the
	// whole call before anything is changed.
	for _, a := range req.Actions {
		if x, ok := a.Action.(*pb.OpenstackAction_EnsureImage); ok {
			if err := pathDenied(ctx, x.EnsureImage.File); err != nil {
				return nil, err
			}
		}
	}
	reply := &pb.ApplyReply{}
	for i, a := range req.Actions {
		if err := applyOneOpenstack(a); err != nil {
			reply.Error = validUTF8(fmt.Sprintf("%s: %s", describeOpenstackAction(a), err.Error()))
			return reply, nil
		}
		reply.Completed = int32(i + 1)
	}
	return reply, nil
}

func describeOpenstackAction(a *pb.OpenstackAction) string {
	switch x := a.Action.(type) {
	case *pb.OpenstackAction_EnsureFlavor:
		return "ensure flavor " + x.EnsureFlavor.Id
	case *pb.OpenstackAction_RemoveFlavor:
		return "remove flavor " + x.RemoveFlavor.Id
	case *pb.OpenstackAction_EnsureKeypair:
		return "ensure key pair " + x.EnsureKeypair.Name
	case *pb.OpenstackAction_RemoveKeypair:
		return "remove key pair " + x.RemoveKeypair.Name
	case *pb.OpenstackAction_EnsureNetwork:
		return "ensure network " + x.EnsureNetwork.Name
	case *pb.OpenstackAction_RemoveNetwork:
		return "remove network " + x.RemoveNetwork.Name
	case *pb.OpenstackAction_EnsureSecurityGroup:
		return "ensure security group " + x.EnsureSecurityGroup.Name
	case *pb.OpenstackAction_RemoveSecurityGroup:
		return "remove security group " + x.RemoveSecurityGroup.Name
	case *pb.OpenstackAction_EnsureImage:
		return "ensure image " + x.EnsureImage.Name
	case *pb.OpenstackAction_RemoveImage:
		return "remove image " + x.RemoveImage.Name
	}
	return "unknown action"
}

func validateFlavorSpec(id, name string, ram, vcpus, disk int32) error {
	if err := needKeystoneNames("flavor id", id); err != nil {
		return err
	}
	if err := needKeystoneNames("flavor name", name); err != nil {
		return err
	}
	if ram <= 0 || vcpus <= 0 || disk < 0 {
		return fmt.Errorf("a flavor needs positive memory and vCPUs, and a disk of 0 or more")
	}
	return nil
}

// validateKeypairOwner checks the owner of a key pair: empty means admin.
func validateKeypairOwner(keystone *pb.KeystoneAccess, name, user, password, project string) error {
	if err := validateKeystoneAccess(keystone); err != nil {
		return err
	}
	if err := needKeystoneNames("key pair name", name); err != nil {
		return err
	}
	if err := needKeystoneNames("project", project); err != nil {
		return err
	}
	if user != "" {
		if err := needKeystoneNames("key pair owner", user); err != nil {
			return err
		}
		return needKeystonePassword("owner's password", password)
	}
	return nil
}

func validateEnsureKeypair(e *pb.EnsureOpenstackKeypair) error {
	if err := validateKeypairOwner(e.Keystone, e.Name, e.User, e.Password, e.Project); err != nil {
		return err
	}
	if f := e.PrivateKeyFile; f != "" && (!strings.HasPrefix(f, "/") || strings.ContainsRune(f, 0)) {
		return fmt.Errorf("the private key file must be an absolute path: %q", f)
	}
	return nil
}

func applyOneOpenstack(a *pb.OpenstackAction) error {
	switch x := a.Action.(type) {
	case *pb.OpenstackAction_EnsureFlavor:
		e := x.EnsureFlavor
		if err := validateKeystoneAccess(e.Keystone); err != nil {
			return err
		}
		if err := validateFlavorSpec(e.Id, e.Name, e.Ram, e.Vcpus, e.Disk); err != nil {
			return err
		}
		return scrubKeystone(ensureFlavor(e), []string{e.Keystone.AdminPassword})
	case *pb.OpenstackAction_RemoveFlavor:
		r := x.RemoveFlavor
		if err := validateKeystoneAccess(r.Keystone); err != nil {
			return err
		}
		if err := needKeystoneNames("flavor id", r.Id); err != nil {
			return err
		}
		return scrubKeystone(removeFlavor(r), []string{r.Keystone.AdminPassword})
	case *pb.OpenstackAction_EnsureKeypair:
		e := x.EnsureKeypair
		if err := validateEnsureKeypair(e); err != nil {
			return err
		}
		return scrubKeystone(ensureKeypair(e), []string{e.Keystone.AdminPassword, e.Password})
	case *pb.OpenstackAction_RemoveKeypair:
		r := x.RemoveKeypair
		if err := validateKeypairOwner(r.Keystone, r.Name, r.User, r.Password, r.Project); err != nil {
			return err
		}
		return scrubKeystone(removeKeypair(r), []string{r.Keystone.AdminPassword, r.Password})
	case *pb.OpenstackAction_EnsureNetwork:
		e := x.EnsureNetwork
		if err := validateKeystoneAccess(e.Keystone); err != nil {
			return err
		}
		if err := validateNetworkSpec(e.Name, e.Project, e.Flat, e.Subnet); err != nil {
			return err
		}
		return scrubKeystone(ensureNetwork(e), []string{e.Keystone.AdminPassword})
	case *pb.OpenstackAction_RemoveNetwork:
		r := x.RemoveNetwork
		if err := validateKeystoneAccess(r.Keystone); err != nil {
			return err
		}
		if err := validateNetworkSpec(r.Name, r.Project, "", nil); err != nil {
			return err
		}
		return scrubKeystone(removeNetwork(r), []string{r.Keystone.AdminPassword})
	case *pb.OpenstackAction_EnsureSecurityGroup:
		e := x.EnsureSecurityGroup
		if err := validateKeystoneAccess(e.Keystone); err != nil {
			return err
		}
		if err := validateSecurityGroupSpec(e.Name, e.Project, e.Rules); err != nil {
			return err
		}
		return scrubKeystone(ensureSecurityGroup(e), []string{e.Keystone.AdminPassword})
	case *pb.OpenstackAction_RemoveSecurityGroup:
		r := x.RemoveSecurityGroup
		if err := validateKeystoneAccess(r.Keystone); err != nil {
			return err
		}
		if err := validateSecurityGroupSpec(r.Name, r.Project, nil); err != nil {
			return err
		}
		return scrubKeystone(removeSecurityGroup(r), []string{r.Keystone.AdminPassword})
	case *pb.OpenstackAction_EnsureImage:
		e := x.EnsureImage
		if err := validateEnsureImage(e); err != nil {
			return err
		}
		return scrubKeystone(ensureImage(e), []string{e.Keystone.AdminPassword})
	case *pb.OpenstackAction_RemoveImage:
		r := x.RemoveImage
		if err := validateRemoveImage(r); err != nil {
			return err
		}
		return scrubKeystone(removeImage(r), []string{r.Keystone.AdminPassword})
	}
	return fmt.Errorf("an action this agent does not know")
}

// novaClient is a logged-in session with Nova, found in the token's catalogue.
type novaClient struct {
	http  *http.Client
	base  string // Nova's public endpoint with /v2.1
	token string
}

// loginNova logs in as the user (admin when user is empty) scoped to the
// project and finds Nova's public endpoint in the catalogue. The user is of
// the Default domain.
func loginNova(k *pb.KeystoneAccess, user, password, project string) (*novaClient, error) {
	kc, err := newKeystoneClient(k)
	if err != nil {
		return nil, err
	}
	if user == "" {
		user, password = "admin", k.AdminPassword
	}
	byName := map[string]any{"name": "Default"}
	r, err := kc.call("POST", "/auth/tokens", map[string]any{"auth": map[string]any{
		"identity": map[string]any{
			"methods":  []string{"password"},
			"password": map[string]any{"user": map[string]any{"name": user, "domain": byName, "password": password}},
		},
		"scope": map[string]any{"project": map[string]any{"name": project, "domain": byName}},
	}}, "")
	if err != nil {
		return nil, err
	}
	if r.status != 201 {
		return nil, fmt.Errorf("token request for %s failed: HTTP %d%s", user, r.status, r.reason())
	}
	tok := r.header.Get("X-Subject-Token")
	if tok == "" {
		return nil, fmt.Errorf("token request for %s: no token in the answer", user)
	}
	endpoint := publicEndpoint(r.body, "compute")
	if endpoint == "" {
		return nil, fmt.Errorf("no compute service in the catalog")
	}
	if !strings.HasSuffix(endpoint, "/v2.1") {
		endpoint += "/v2.1"
	}
	return &novaClient{http: kc.client, base: endpoint, token: tok}, nil
}

// publicEndpoint is the public URL (no trailing slash) of the first service of
// the type in a token document's catalogue, or "".
func publicEndpoint(doc map[string]any, serviceType string) string {
	token, _ := doc["token"].(map[string]any)
	catalog, _ := token["catalog"].([]any)
	for _, c := range catalog {
		svc, _ := c.(map[string]any)
		if jstr(svc, "type") != serviceType {
			continue
		}
		endpoints, _ := svc["endpoints"].([]any)
		for _, e := range endpoints {
			ep, _ := e.(map[string]any)
			if jstr(ep, "interface") == "public" {
				return strings.TrimRight(jstr(ep, "url"), "/")
			}
		}
	}
	return ""
}

func (c *novaClient) call(method, path string, body any) (keystoneReply, error) {
	var reader io.Reader
	if body != nil {
		data, err := json.Marshal(body)
		if err != nil {
			return keystoneReply{}, err
		}
		reader = bytes.NewReader(data)
	}
	req, err := http.NewRequest(method, c.base+path, reader)
	if err != nil {
		return keystoneReply{}, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("X-Auth-Token", c.token)
	resp, err := c.http.Do(req)
	if err != nil {
		return keystoneReply{}, fmt.Errorf("%s %s: %v", method, path, err)
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	var parsed map[string]any
	_ = json.Unmarshal(data, &parsed)
	return keystoneReply{resp.StatusCode, parsed, resp.Header}, nil
}

// novaReason is the message of a Nova error document, which is
// {"badRequest": {"message": ...}} and the like, when it has one.
func novaReason(r keystoneReply) string {
	for _, v := range r.body {
		if m, ok := v.(map[string]any); ok {
			if msg, ok := m["message"].(string); ok && msg != "" {
				return " " + msg
			}
		}
	}
	return ""
}

// currentFlavor is the flavor of that id, or nil when there is none.
func (c *novaClient) currentFlavor(id string) (map[string]any, error) {
	r, err := c.call("GET", "/flavors/"+esc(id), nil)
	if err != nil {
		return nil, err
	}
	switch r.status {
	case 200:
		f, _ := r.body["flavor"].(map[string]any)
		return f, nil
	case 404:
		return nil, nil
	}
	return nil, fmt.Errorf("flavor lookup failed: HTTP %d%s", r.status, novaReason(r))
}

func jint(m map[string]any, key string) int64 {
	switch v := m[key].(type) {
	case float64:
		return int64(v)
	case json.Number:
		n, _ := v.Int64()
		return n
	}
	return -1
}

func flavorMatches(f map[string]any, name string, ram, vcpus, disk int32) bool {
	return jstr(f, "name") == name && jint(f, "ram") == int64(ram) &&
		jint(f, "vcpus") == int64(vcpus) && jint(f, "disk") == int64(disk)
}

func ensureFlavor(e *pb.EnsureOpenstackFlavor) error {
	c, err := loginNova(e.Keystone, "", "", "admin")
	if err != nil {
		return err
	}
	f, err := c.currentFlavor(e.Id)
	if err != nil {
		return err
	}
	if f != nil && flavorMatches(f, e.Name, e.Ram, e.Vcpus, e.Disk) {
		return nil
	}
	if f != nil {
		// A flavor cannot be changed. Servers keep their own copy, so
		// replacing it is safe.
		r, err := c.call("DELETE", "/flavors/"+esc(e.Id), nil)
		if err != nil {
			return err
		}
		if !okStatus(r.status) && r.status != 202 && r.status != 404 {
			return fmt.Errorf("deleting flavor %s failed: HTTP %d%s", e.Id, r.status, novaReason(r))
		}
	}
	r, err := c.call("POST", "/flavors", map[string]any{"flavor": map[string]any{
		"id": e.Id, "name": e.Name, "ram": e.Ram, "vcpus": e.Vcpus, "disk": e.Disk,
		"os-flavor-access:is_public": true,
	}})
	if err != nil {
		return err
	}
	if r.status != 200 && r.status != 201 {
		return fmt.Errorf("creating flavor %s failed: HTTP %d%s", e.Id, r.status, novaReason(r))
	}
	return nil
}

func removeFlavor(r *pb.RemoveOpenstackFlavor) error {
	c, err := loginNova(r.Keystone, "", "", "admin")
	if err != nil {
		return err
	}
	f, err := c.currentFlavor(r.Id)
	if err != nil || f == nil {
		return err
	}
	a, err := c.call("DELETE", "/flavors/"+esc(r.Id), nil)
	if err != nil {
		return err
	}
	if !okStatus(a.status) && a.status != 202 && a.status != 404 {
		return fmt.Errorf("deleting flavor %s failed: HTTP %d%s", r.Id, a.status, novaReason(a))
	}
	return nil
}

// keypairExists tells whether the key pair of that name exists for the session's user.
func (c *novaClient) keypairExists(name string) (bool, error) {
	r, err := c.call("GET", "/os-keypairs/"+esc(name), nil)
	if err != nil {
		return false, err
	}
	switch r.status {
	case 200:
		return true, nil
	case 404:
		return false, nil
	}
	return false, fmt.Errorf("key pair lookup failed: HTTP %d%s", r.status, novaReason(r))
}

func ensureKeypair(e *pb.EnsureOpenstackKeypair) error {
	c, err := loginNova(e.Keystone, e.User, e.Password, e.Project)
	if err != nil {
		return err
	}
	there, err := c.keypairExists(e.Name)
	if err != nil || there {
		return err
	}
	// No public key is given, so Nova makes a pair and keeps the public half.
	r, err := c.call("POST", "/os-keypairs", map[string]any{"keypair": map[string]any{"name": e.Name}})
	if err != nil {
		return err
	}
	if r.status != 200 && r.status != 201 {
		return fmt.Errorf("creating key pair %s failed: HTTP %d%s", e.Name, r.status, novaReason(r))
	}
	if e.PrivateKeyFile == "" {
		return nil
	}
	pair, _ := r.body["keypair"].(map[string]any)
	private := jstr(pair, "private_key")
	if private == "" {
		return fmt.Errorf("key pair %s was made but Nova gave no private key", e.Name)
	}
	if err := os.MkdirAll(filepath.Dir(e.PrivateKeyFile), 0o755); err != nil {
		return err
	}
	f, err := os.OpenFile(e.PrivateKeyFile, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o600)
	if err != nil {
		return err
	}
	if _, err := f.WriteString(private); err != nil {
		f.Close()
		return err
	}
	return f.Close()
}

func removeKeypair(r *pb.RemoveOpenstackKeypair) error {
	c, err := loginNova(r.Keystone, r.User, r.Password, r.Project)
	if err != nil {
		return err
	}
	there, err := c.keypairExists(r.Name)
	if err != nil || !there {
		return err
	}
	a, err := c.call("DELETE", "/os-keypairs/"+esc(r.Name), nil)
	if err != nil {
		return err
	}
	if !okStatus(a.status) && a.status != 202 && a.status != 404 {
		return fmt.Errorf("deleting key pair %s failed: HTTP %d%s", r.Name, a.status, novaReason(a))
	}
	return nil
}

// observeOpenstackFlavor tells whether the flavor exists and is as wanted. A
// cloud that cannot be reached, or that refuses the login, is "no" to both,
// with the reason: it is how a cloud still to be built looks.
func observeOpenstackFlavor(target string, args map[string]string) (map[string]string, error) {
	ram, e1 := strconv.ParseInt(args["ram"], 10, 32)
	vcpus, e2 := strconv.ParseInt(args["vcpus"], 10, 32)
	disk, e3 := strconv.ParseInt(args["disk"], 10, 32)
	if e1 != nil || e2 != nil || e3 != nil {
		return nil, fmt.Errorf("ram, vcpus and disk must be numbers")
	}
	k := keystoneAccessFromArgs(target, args)
	if err := validateKeystoneAccess(k); err != nil {
		return nil, err
	}
	if err := validateFlavorSpec(args["id"], args["name"], int32(ram), int32(vcpus), int32(disk)); err != nil {
		return nil, err
	}
	no := func(err error) (map[string]string, error) {
		why := scrubKeystone(err, []string{k.AdminPassword}).Error()
		return map[string]string{"exists": "no", "matches": "no", "why": why}, nil
	}
	c, err := loginNova(k, "", "", "admin")
	if err != nil {
		return no(err)
	}
	f, err := c.currentFlavor(args["id"])
	if err != nil {
		return no(err)
	}
	if f == nil {
		return map[string]string{"exists": "no", "matches": "no"}, nil
	}
	if flavorMatches(f, args["name"], int32(ram), int32(vcpus), int32(disk)) {
		return map[string]string{"exists": "yes", "matches": "yes"}, nil
	}
	return map[string]string{"exists": "yes", "matches": "no"}, nil
}

// observeOpenstackKeypair tells whether the key pair exists for its owner.
func observeOpenstackKeypair(target string, args map[string]string) (map[string]string, error) {
	k := keystoneAccessFromArgs(target, args)
	if err := validateKeypairOwner(k, args["name"], args["user"], args["password"], args["project"]); err != nil {
		return nil, err
	}
	secrets := []string{k.AdminPassword, args["password"]}
	no := func(err error) (map[string]string, error) {
		return map[string]string{"exists": "no", "why": scrubKeystone(err, secrets).Error()}, nil
	}
	c, err := loginNova(k, args["user"], args["password"], args["project"])
	if err != nil {
		return no(err)
	}
	there, err := c.keypairExists(args["name"])
	if err != nil {
		return no(err)
	}
	if there {
		return map[string]string{"exists": "yes"}, nil
	}
	return map[string]string{"exists": "no"}, nil
}
