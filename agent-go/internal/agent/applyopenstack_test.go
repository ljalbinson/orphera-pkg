// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
)

// fakeCloud is Keystone's token call (with a catalogue naming Nova) and the
// parts of Nova's API the agent uses: flavors and key pairs. A token is for one
// user; key pairs belong to the user of the token. It records every change.
type fakeCloud struct {
	mu       sync.Mutex
	url      string
	users    map[string]string            // name -> password
	scoped   map[string]string            // user -> the project it may scope to
	tokens   map[string]string            // token -> user
	flavors  map[string]map[string]any    // id -> the flavor document
	keypairs map[string]map[string]string // user -> name -> public key
	writes   []string
	neutron  fakeNeutron
	glance   fakeGlance
}

func newFakeCloud(adminPassword string) *fakeCloud {
	return &fakeCloud{
		users:    map[string]string{"admin": adminPassword},
		scoped:   map[string]string{"admin": "admin"},
		tokens:   map[string]string{},
		flavors:  map[string]map[string]any{},
		keypairs: map[string]map[string]string{},
		neutron:  newFakeNeutron(),
		glance:   newFakeGlance(),
	}
}

func (c *fakeCloud) reply(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	if v != nil {
		_ = json.NewEncoder(w).Encode(v)
	}
}

func (c *fakeCloud) written(prefix string) int {
	n := 0
	for _, w := range c.writes {
		if strings.HasPrefix(w, prefix) {
			n++
		}
	}
	return n
}

func (c *fakeCloud) login(w http.ResponseWriter, body map[string]any) {
	auth := jsub(body, "auth")
	user := jsub(jsub(jsub(auth, "identity"), "password"), "user")
	project := jget(jsub(jsub(auth, "scope"), "project"), "name")
	name := jget(user, "name")
	if pw, ok := c.users[name]; !ok || pw != jget(user, "password") || c.scoped[name] != project {
		c.reply(w, 401, map[string]any{"error": map[string]any{"message": "The request you have made requires authentication."}})
		return
	}
	tok := "tok-" + name
	c.tokens[tok] = name
	w.Header().Set("X-Subject-Token", tok)
	c.reply(w, 201, map[string]any{"token": map[string]any{"catalog": []any{
		map[string]any{"type": "image", "endpoints": []any{map[string]any{"interface": "public", "url": c.url + "/glance"}}},
		map[string]any{"type": "compute", "endpoints": []any{
			map[string]any{"interface": "internal", "url": c.url + "/wrong"},
			map[string]any{"interface": "public", "url": c.url + "/nova/"},
		}},
		map[string]any{"type": "network", "endpoints": []any{map[string]any{"interface": "public", "url": c.url + "/neutron"}}},
	}}})
}

func (c *fakeCloud) handler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c.mu.Lock()
		defer c.mu.Unlock()
		if r.Method == "PUT" && strings.HasPrefix(r.URL.Path, "/glance/v2/images/") && strings.HasSuffix(r.URL.Path, "/file") {
			c.serveGlanceUpload(w, r)
			return
		}
		var body map[string]any
		_ = json.NewDecoder(r.Body).Decode(&body)
		if r.URL.Path == "/v3/auth/tokens" && r.Method == "POST" {
			c.login(w, body)
			return
		}
		user, ok := c.tokens[r.Header.Get("X-Auth-Token")]
		if !ok {
			c.reply(w, 401, nil)
			return
		}
		if r.URL.Path == "/v3/projects" && r.Method == "GET" {
			c.projects(w, r)
			return
		}
		if strings.HasPrefix(r.URL.Path, "/glance/v2/") {
			c.serveGlance(w, r, body)
			return
		}
		if strings.HasPrefix(r.URL.Path, "/neutron/v2.0/") {
			c.serveNeutron(w, r, body)
			return
		}
		path := strings.TrimPrefix(r.URL.Path, "/nova/v2.1")
		if path == r.URL.Path {
			c.reply(w, 404, nil)
			return
		}
		parts := strings.Split(strings.Trim(path, "/"), "/")
		switch {
		case r.Method == "GET" && len(parts) == 2 && parts[0] == "flavors":
			if f, ok := c.flavors[parts[1]]; ok {
				c.reply(w, 200, map[string]any{"flavor": f})
				return
			}
			c.reply(w, 404, map[string]any{"itemNotFound": map[string]any{"message": "Flavor could not be found."}})
		case r.Method == "POST" && len(parts) == 1 && parts[0] == "flavors":
			c.writes = append(c.writes, "POST /flavors")
			f := jsub(body, "flavor")
			id := jget(f, "id")
			if _, dup := c.flavors[id]; dup {
				c.reply(w, 409, map[string]any{"conflictingRequest": map[string]any{"message": "Flavor with ID " + id + " already exists."}})
				return
			}
			if f["os-flavor-access:is_public"] != true {
				c.reply(w, 400, map[string]any{"badRequest": map[string]any{"message": "not public"}})
				return
			}
			c.flavors[id] = map[string]any{"id": id, "name": jget(f, "name"), "ram": f["ram"], "vcpus": f["vcpus"], "disk": f["disk"]}
			c.reply(w, 200, map[string]any{"flavor": c.flavors[id]})
		case r.Method == "DELETE" && len(parts) == 2 && parts[0] == "flavors":
			c.writes = append(c.writes, "DELETE /flavors/"+parts[1])
			if _, ok := c.flavors[parts[1]]; !ok {
				c.reply(w, 404, nil)
				return
			}
			delete(c.flavors, parts[1])
			c.reply(w, 202, nil)
		case r.Method == "GET" && len(parts) == 2 && parts[0] == "os-keypairs":
			if _, ok := c.keypairs[user][parts[1]]; ok {
				c.reply(w, 200, map[string]any{"keypair": map[string]any{"name": parts[1]}})
				return
			}
			c.reply(w, 404, nil)
		case r.Method == "POST" && len(parts) == 1 && parts[0] == "os-keypairs":
			c.writes = append(c.writes, "POST /os-keypairs "+user)
			name := jget(jsub(body, "keypair"), "name")
			if c.keypairs[user] == nil {
				c.keypairs[user] = map[string]string{}
			}
			c.keypairs[user][name] = "ssh-rsa PUBLIC"
			c.reply(w, 200, map[string]any{"keypair": map[string]any{"name": name, "public_key": "ssh-rsa PUBLIC", "private_key": "-----PRIVATE " + name + "-----\n"}})
		case r.Method == "DELETE" && len(parts) == 2 && parts[0] == "os-keypairs":
			c.writes = append(c.writes, "DELETE /os-keypairs/"+parts[1]+" "+user)
			delete(c.keypairs[user], parts[1])
			c.reply(w, 202, nil)
		default:
			c.reply(w, 404, nil)
		}
	})
}

func startCloud(t *testing.T) (*fakeCloud, string) {
	t.Helper()
	c := newFakeCloud("adminpw")
	s := httptest.NewServer(c.handler())
	c.url = s.URL
	t.Cleanup(s.Close)
	return c, s.URL
}

func osAccess(url string) *pb.KeystoneAccess {
	return &pb.KeystoneAccess{Url: url, AdminPassword: "adminpw"}
}

func flavorSpec(url, id string, ram int32) *pb.EnsureOpenstackFlavor {
	return &pb.EnsureOpenstackFlavor{Keystone: osAccess(url), Id: id, Name: "orphera." + id, Ram: ram, Vcpus: 2, Disk: 30}
}

func ensureFlavorAction(e *pb.EnsureOpenstackFlavor) *pb.OpenstackAction {
	return &pb.OpenstackAction{Action: &pb.OpenstackAction_EnsureFlavor{EnsureFlavor: e}}
}

func removeFlavorAction(url, id string) *pb.OpenstackAction {
	return &pb.OpenstackAction{Action: &pb.OpenstackAction_RemoveFlavor{RemoveFlavor: &pb.RemoveOpenstackFlavor{Keystone: osAccess(url), Id: id}}}
}

func ensureKeypairAction(e *pb.EnsureOpenstackKeypair) *pb.OpenstackAction {
	return &pb.OpenstackAction{Action: &pb.OpenstackAction_EnsureKeypair{EnsureKeypair: e}}
}

func removeKeypairAction(r *pb.RemoveOpenstackKeypair) *pb.OpenstackAction {
	return &pb.OpenstackAction{Action: &pb.OpenstackAction_RemoveKeypair{RemoveKeypair: r}}
}

func applyOpenstack(t *testing.T, actions ...*pb.OpenstackAction) *pb.ApplyReply {
	t.Helper()
	r, err := NewService().ApplyOpenstack(context.Background(), &pb.ApplyOpenstackRequest{Actions: actions})
	if err != nil {
		t.Fatal(err)
	}
	return r
}

func flavorArgs(e *pb.EnsureOpenstackFlavor) map[string]string {
	return map[string]string{
		"ca": e.Keystone.Ca, "admin_password": e.Keystone.AdminPassword, "id": e.Id, "name": e.Name,
		"ram": fmt.Sprint(e.Ram), "vcpus": fmt.Sprint(e.Vcpus), "disk": fmt.Sprint(e.Disk),
	}
}

func observeFlavor(t *testing.T, e *pb.EnsureOpenstackFlavor) map[string]string {
	t.Helper()
	v, err := observeOne(&pb.Observation{Kind: "openstack_flavor", Target: e.Keystone.Url, Args: flavorArgs(e)})
	if err != nil {
		t.Fatal(err)
	}
	return v
}

func observeKeypair(t *testing.T, url string, args map[string]string) map[string]string {
	t.Helper()
	v, err := observeOne(&pb.Observation{Kind: "openstack_keypair", Target: url, Args: args})
	if err != nil {
		t.Fatal(err)
	}
	return v
}

func TestApplyOpenstackFlavor(t *testing.T) {
	cloud, url := startCloud(t)
	e := flavorSpec(url, "k8s", 3072)
	if v := observeFlavor(t, e); v["exists"] != "no" || v["matches"] != "no" {
		t.Errorf("before: %v", v)
	}
	if r := applyOpenstack(t, ensureFlavorAction(e)); r.Error != "" || r.Completed != 1 {
		t.Fatalf("%+v", r)
	}
	if v := observeFlavor(t, e); v["exists"] != "yes" || v["matches"] != "yes" {
		t.Errorf("after: %v", v)
	}
	if cloud.written("POST /flavors") != 1 {
		t.Errorf("writes %v", cloud.writes)
	}
	if r := applyOpenstack(t, ensureFlavorAction(e)); r.Error != "" || cloud.written("POST /flavors") != 1 || cloud.written("DELETE") != 0 {
		t.Errorf("a second run changes nothing: %+v %v", r, cloud.writes)
	}
	// other values: deleted and made again
	bigger := flavorSpec(url, "k8s", 4096)
	if v := observeFlavor(t, bigger); v["exists"] != "yes" || v["matches"] != "no" {
		t.Errorf("differs: %v", v)
	}
	if r := applyOpenstack(t, ensureFlavorAction(bigger)); r.Error != "" {
		t.Fatalf("%+v", r)
	}
	if cloud.written("DELETE /flavors/k8s") != 1 || cloud.written("POST /flavors") != 2 || jint(cloud.flavors["k8s"], "ram") != 4096 {
		t.Errorf("replaced: %v %v", cloud.writes, cloud.flavors)
	}
	// removed, once
	if r := applyOpenstack(t, removeFlavorAction(url, "k8s")); r.Error != "" || len(cloud.flavors) != 0 {
		t.Errorf("%+v %v", r, cloud.flavors)
	}
	before := len(cloud.writes)
	if r := applyOpenstack(t, removeFlavorAction(url, "k8s")); r.Error != "" || len(cloud.writes) != before {
		t.Errorf("removing what is not there does nothing: %+v", r)
	}
}

func TestApplyOpenstackKeypairAdmin(t *testing.T) {
	cloud, url := startCloud(t)
	file := filepath.Join(t.TempDir(), "keys", "pair.pem")
	e := &pb.EnsureOpenstackKeypair{Keystone: osAccess(url), Name: "orphera-magnum", Project: "admin", PrivateKeyFile: file}
	args := map[string]string{"admin_password": "adminpw", "name": "orphera-magnum", "project": "admin"}
	if v := observeKeypair(t, url, args); v["exists"] != "no" {
		t.Errorf("before: %v", v)
	}
	if r := applyOpenstack(t, ensureKeypairAction(e)); r.Error != "" {
		t.Fatalf("%+v", r)
	}
	if v := observeKeypair(t, url, args); v["exists"] != "yes" {
		t.Errorf("after: %v", v)
	}
	data, err := os.ReadFile(file)
	if err != nil || string(data) != "-----PRIVATE orphera-magnum-----\n" {
		t.Errorf("private key %q %v", data, err)
	}
	if st, _ := os.Stat(file); st == nil || st.Mode().Perm() != 0o600 {
		t.Errorf("mode %v", st)
	}
	if r := applyOpenstack(t, ensureKeypairAction(e)); r.Error != "" || cloud.written("POST /os-keypairs") != 1 {
		t.Errorf("a second run changes nothing: %+v %v", r, cloud.writes)
	}
	rm := &pb.RemoveOpenstackKeypair{Keystone: osAccess(url), Name: "orphera-magnum", Project: "admin"}
	if r := applyOpenstack(t, removeKeypairAction(rm)); r.Error != "" || len(cloud.keypairs["admin"]) != 0 {
		t.Errorf("%+v %v", r, cloud.keypairs)
	}
	before := len(cloud.writes)
	if r := applyOpenstack(t, removeKeypairAction(rm)); r.Error != "" || len(cloud.writes) != before {
		t.Errorf("removing what is not there does nothing: %+v", r)
	}
}

func TestApplyOpenstackKeypairOwner(t *testing.T) {
	cloud, url := startCloud(t)
	cloud.users["trove"] = "trovepw"
	cloud.scoped["trove"] = "service"
	e := &pb.EnsureOpenstackKeypair{Keystone: osAccess(url), Name: "trove-mgmt", User: "trove", Password: "trovepw", Project: "service"}
	if r := applyOpenstack(t, ensureKeypairAction(e)); r.Error != "" {
		t.Fatalf("%+v", r)
	}
	if _, ok := cloud.keypairs["trove"]["trove-mgmt"]; !ok || len(cloud.keypairs["admin"]) != 0 {
		t.Errorf("the pair belongs to the owner: %v", cloud.keypairs)
	}
	args := map[string]string{"admin_password": "adminpw", "name": "trove-mgmt", "user": "trove", "password": "trovepw", "project": "service"}
	if v := observeKeypair(t, url, args); v["exists"] != "yes" {
		t.Errorf("%v", v)
	}
	rm := &pb.RemoveOpenstackKeypair{Keystone: osAccess(url), Name: "trove-mgmt", User: "trove", Password: "trovepw", Project: "service"}
	if r := applyOpenstack(t, removeKeypairAction(rm)); r.Error != "" || len(cloud.keypairs["trove"]) != 0 {
		t.Errorf("%+v %v", r, cloud.keypairs)
	}
	// a wrong password is no, with a reason that hides it
	args["password"] = "guess-secret"
	if v := observeKeypair(t, url, args); v["exists"] != "no" || v["why"] == "" || strings.Contains(v["why"], "guess-secret") {
		t.Errorf("%v", v)
	}
}

func TestApplyOpenstackErrorsHidePasswords(t *testing.T) {
	_, url := startCloud(t)
	e := flavorSpec(url, "k8s", 1024)
	e.Keystone.AdminPassword = "wrong-admin-secret"
	r := applyOpenstack(t, ensureFlavorAction(e))
	if !strings.Contains(r.Error, "ensure flavor k8s") || !strings.Contains(r.Error, "token request for admin failed: HTTP 401") ||
		strings.Contains(r.Error, "wrong-admin-secret") || r.Completed != 0 {
		t.Errorf("%+v", r)
	}
}

func TestApplyOpenstackStopsAtFirstFailure(t *testing.T) {
	cloud, url := startCloud(t)
	bad := flavorSpec(url, "b", 1024)
	bad.Keystone.AdminPassword = "nope"
	r := applyOpenstack(t, ensureFlavorAction(flavorSpec(url, "a", 1024)), ensureFlavorAction(bad), ensureFlavorAction(flavorSpec(url, "c", 1024)))
	if r.Completed != 1 || !strings.Contains(r.Error, "ensure flavor b") || len(cloud.flavors) != 1 {
		t.Errorf("%+v %v", r, cloud.flavors)
	}
}

func TestOpenstackUnreachable(t *testing.T) {
	s := httptest.NewServer(http.NotFoundHandler())
	url := s.URL
	s.Close()
	e := flavorSpec(url, "k8s", 1024)
	if v := observeFlavor(t, e); v["exists"] != "no" || v["matches"] != "no" || v["why"] == "" {
		t.Errorf("%v", v)
	}
	if v := observeKeypair(t, url, map[string]string{"admin_password": "adminpw", "name": "x", "project": "admin"}); v["exists"] != "no" || v["why"] == "" {
		t.Errorf("%v", v)
	}
	if r := applyOpenstack(t, ensureFlavorAction(e)); r.Error == "" {
		t.Error("a cloud that is not there fails")
	}
}

func TestApplyOpenstackRefusals(t *testing.T) {
	_, url := startCloud(t)
	cases := map[string]*pb.OpenstackAction{
		"flavor id":     ensureFlavorAction(&pb.EnsureOpenstackFlavor{Keystone: osAccess(url), Id: "a b", Name: "n", Ram: 1, Vcpus: 1}),
		"flavor name":   ensureFlavorAction(&pb.EnsureOpenstackFlavor{Keystone: osAccess(url), Id: "a", Name: "n;x", Ram: 1, Vcpus: 1}),
		"memory":        ensureFlavorAction(&pb.EnsureOpenstackFlavor{Keystone: osAccess(url), Id: "a", Name: "n", Ram: 0, Vcpus: 1}),
		"no cloud":      ensureFlavorAction(&pb.EnsureOpenstackFlavor{Id: "a", Name: "n", Ram: 1, Vcpus: 1}),
		"not a URL":     ensureFlavorAction(&pb.EnsureOpenstackFlavor{Keystone: &pb.KeystoneAccess{Url: "ftp://x", AdminPassword: "p"}, Id: "a", Name: "n", Ram: 1, Vcpus: 1}),
		"key pair name": ensureKeypairAction(&pb.EnsureOpenstackKeypair{Keystone: osAccess(url), Name: "a/b", Project: "admin"}),
		"owner":         ensureKeypairAction(&pb.EnsureOpenstackKeypair{Keystone: osAccess(url), Name: "a", User: "bob", Project: "admin"}),
		"key file":      ensureKeypairAction(&pb.EnsureOpenstackKeypair{Keystone: osAccess(url), Name: "a", Project: "admin", PrivateKeyFile: "rel.pem"}),
		"project":       removeKeypairAction(&pb.RemoveOpenstackKeypair{Keystone: osAccess(url), Name: "a", Project: "a b"}),
		"nothing":       {},
	}
	for what, a := range cases {
		if r := applyOpenstack(t, a); r.Error == "" || r.Completed != 0 {
			t.Errorf("%s was accepted: %+v", what, r)
		}
	}
}

func TestObserveOpenstackFlavorNeedsNumbers(t *testing.T) {
	_, url := startCloud(t)
	args := flavorArgs(flavorSpec(url, "k8s", 1024))
	args["ram"] = "lots"
	if _, err := observeOne(&pb.Observation{Kind: "openstack_flavor", Target: url, Args: args}); err == nil {
		t.Error("memory must be a number")
	}
}

func TestApplyOpenstackOperation(t *testing.T) {
	if got := operationOf("ApplyOpenstack"); got != "apply-openstack" {
		t.Errorf("operation %q", got)
	}
}

// newClosedURL is the address of a server that has been shut down.
func newClosedURL() string {
	s := httptest.NewServer(http.NotFoundHandler())
	url := s.URL
	s.Close()
	return url
}
