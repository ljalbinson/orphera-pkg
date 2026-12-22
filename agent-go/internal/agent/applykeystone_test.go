// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"context"
	"encoding/json"
	"encoding/pem"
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

// fakeKeystone is enough of Keystone's v3 API to register a service: tokens,
// and users, projects, roles, domains, services and endpoints, with the
// filters the agent uses. It records every change.
type fakeKeystone struct {
	mu        sync.Mutex
	next      int
	users     map[string]map[string]string // id -> name, domain_id, password
	projects  map[string]map[string]string // id -> name, domain_id
	roles     map[string]string            // id -> name
	domains   map[string]map[string]string // id -> name, description, enabled
	services  map[string]map[string]string // id -> name, type
	endpoints map[string]map[string]string // id -> service_id, interface, url
	grants    map[string]bool              // "project/<p>/<u>/<r>", "domain/<d>/<u>/<r>"
	tokens    map[string]string            // token -> user id
	writes    []string
}

func newFakeKeystone(adminPassword string) *fakeKeystone {
	k := &fakeKeystone{
		users:     map[string]map[string]string{"u-admin": {"name": "admin", "domain_id": "default", "password": adminPassword}},
		projects:  map[string]map[string]string{"p-admin": {"name": "admin", "domain_id": "default"}},
		roles:     map[string]string{"r-admin": "admin"},
		domains:   map[string]map[string]string{"default": {"name": "Default", "enabled": "true"}},
		services:  map[string]map[string]string{},
		endpoints: map[string]map[string]string{},
		grants:    map[string]bool{"project/p-admin/u-admin/r-admin": true},
		tokens:    map[string]string{},
	}
	return k
}

func (k *fakeKeystone) id(prefix string) string {
	k.next++
	return fmt.Sprintf("%s-%d", prefix, k.next)
}

func (k *fakeKeystone) written(prefix string) int {
	n := 0
	for _, w := range k.writes {
		if strings.HasPrefix(w, prefix) {
			n++
		}
	}
	return n
}

func (k *fakeKeystone) json(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func jget(m map[string]any, key string) string {
	s, _ := m[key].(string)
	return s
}

func jsub(m map[string]any, key string) map[string]any {
	s, _ := m[key].(map[string]any)
	return s
}

func (k *fakeKeystone) login(w http.ResponseWriter, body map[string]any) {
	auth := jsub(body, "auth")
	u := jsub(jsub(jsub(auth, "identity"), "password"), "user")
	domainName := jget(jsub(u, "domain"), "name")
	domainID := ""
	for id, d := range k.domains {
		if d["name"] == domainName {
			domainID = id
		}
	}
	for id, user := range k.users {
		if user["name"] == jget(u, "name") && user["domain_id"] == domainID && user["password"] == jget(u, "password") {
			if scope := jsub(jsub(auth, "scope"), "project"); scope != nil {
				ok := false
				for pid, p := range k.projects {
					if p["name"] == jget(scope, "name") {
						for g := range k.grants {
							if strings.HasPrefix(g, "project/"+pid+"/"+id+"/") {
								ok = true
							}
						}
					}
				}
				if !ok {
					break
				}
			}
			tok := "tok-" + id
			k.tokens[tok] = id
			w.Header().Set("X-Subject-Token", tok)
			k.json(w, 201, map[string]any{"token": map[string]any{}})
			return
		}
	}
	k.json(w, 401, map[string]any{"error": map[string]any{"code": 401, "message": "The request you have made requires authentication."}})
}

func (k *fakeKeystone) handler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		k.mu.Lock()
		defer k.mu.Unlock()
		path := strings.TrimPrefix(r.URL.Path, "/v3")
		var body map[string]any
		if r.Body != nil {
			_ = json.NewDecoder(r.Body).Decode(&body)
		}
		if path == "/auth/tokens" && r.Method == "POST" {
			k.login(w, body)
			return
		}
		if _, ok := k.tokens[r.Header.Get("X-Auth-Token")]; !ok {
			k.json(w, 401, map[string]any{})
			return
		}
		q := r.URL.Query()
		parts := strings.Split(strings.Trim(path, "/"), "/")
		switch r.Method {
		case "GET":
			k.get(w, parts[0], q)
		case "POST":
			k.writes = append(k.writes, "POST "+path)
			k.post(w, parts[0], body)
		case "PATCH":
			k.writes = append(k.writes, "PATCH "+path)
			k.patch(w, parts, body)
		case "PUT":
			k.writes = append(k.writes, "PUT "+path)
			k.grants[grantKey(parts)] = true
			w.WriteHeader(204)
		case "HEAD":
			if k.grants[grantKey(parts)] {
				w.WriteHeader(204)
			} else {
				w.WriteHeader(404)
			}
		case "DELETE":
			k.writes = append(k.writes, "DELETE "+path)
			k.delete(w, parts)
		default:
			w.WriteHeader(405)
		}
	})
}

// grantKey names a grant: "project/<id>/<user>/<role>" or "domain/...".
func grantKey(parts []string) string {
	return strings.Join([]string{strings.TrimSuffix(parts[0], "s"), parts[1], parts[3], parts[5]}, "/")
}

func (k *fakeKeystone) get(w http.ResponseWriter, collection string, q map[string][]string) {
	match := func(item map[string]string, filters ...string) bool {
		for _, f := range filters {
			if v := q[f]; len(v) > 0 && item[f] != v[0] {
				return false
			}
		}
		return true
	}
	out := []any{}
	add := func(id string, item map[string]string) {
		m := map[string]any{"id": id}
		for key, v := range item {
			if key != "password" {
				m[key] = v
			}
		}
		out = append(out, m)
	}
	switch collection {
	case "users":
		for id, u := range k.users {
			if match(u, "name", "domain_id") {
				add(id, u)
			}
		}
	case "projects":
		for id, p := range k.projects {
			if match(p, "name", "domain_id") {
				add(id, p)
			}
		}
	case "roles":
		for id, name := range k.roles {
			if match(map[string]string{"name": name}, "name") {
				add(id, map[string]string{"name": name})
			}
		}
	case "domains":
		for id, d := range k.domains {
			if match(d, "name") {
				add(id, d)
			}
		}
	case "services":
		for id, s := range k.services {
			if match(s, "type") {
				add(id, s)
			}
		}
	case "endpoints":
		for id, e := range k.endpoints {
			if match(e, "service_id", "interface") {
				add(id, e)
			}
		}
	}
	k.json(w, 200, map[string]any{collection: out})
}

func (k *fakeKeystone) post(w http.ResponseWriter, collection string, body map[string]any) {
	single := strings.TrimSuffix(collection, "s")
	item := jsub(body, single)
	field := func(keys ...string) map[string]string {
		m := map[string]string{}
		for _, key := range keys {
			if v, ok := item[key]; ok {
				m[key] = fmt.Sprint(v)
			}
		}
		return m
	}
	id := k.id(single)
	var made map[string]string
	switch collection {
	case "users":
		made = field("name", "domain_id", "password")
		k.users[id] = made
	case "projects":
		made = field("name", "domain_id")
		k.projects[id] = made
	case "roles":
		made = field("name")
		k.roles[id] = made["name"]
	case "domains":
		made = field("name", "description")
		made["enabled"] = "true"
		k.domains[id] = made
	case "services":
		made = field("name", "type")
		k.services[id] = made
	case "endpoints":
		made = field("service_id", "interface", "url", "region_id")
		k.endpoints[id] = made
	default:
		k.json(w, 404, map[string]any{})
		return
	}
	reply := map[string]any{"id": id}
	for key, v := range made {
		if key != "password" {
			reply[key] = v
		}
	}
	k.json(w, 201, map[string]any{single: reply})
}

func (k *fakeKeystone) patch(w http.ResponseWriter, parts []string, body map[string]any) {
	if len(parts) != 2 {
		w.WriteHeader(404)
		return
	}
	switch parts[0] {
	case "users":
		if u, ok := k.users[parts[1]]; ok {
			u["password"] = jget(jsub(body, "user"), "password")
		}
	case "endpoints":
		if e, ok := k.endpoints[parts[1]]; ok {
			e["url"] = jget(jsub(body, "endpoint"), "url")
		}
	case "domains":
		if d, ok := k.domains[parts[1]]; ok {
			if en, ok := jsub(body, "domain")["enabled"].(bool); ok {
				d["enabled"] = fmt.Sprint(en)
			}
		}
	}
	k.json(w, 200, map[string]any{})
}

func (k *fakeKeystone) delete(w http.ResponseWriter, parts []string) {
	if len(parts) != 2 {
		w.WriteHeader(404)
		return
	}
	id := parts[1]
	switch parts[0] {
	case "users":
		if _, ok := k.users[id]; !ok {
			w.WriteHeader(404)
			return
		}
		delete(k.users, id)
	case "projects":
		if _, ok := k.projects[id]; !ok {
			w.WriteHeader(404)
			return
		}
		delete(k.projects, id)
	case "services":
		if _, ok := k.services[id]; !ok {
			w.WriteHeader(404)
			return
		}
		delete(k.services, id)
		for eid, e := range k.endpoints {
			if e["service_id"] == id {
				delete(k.endpoints, eid)
			}
		}
	case "domains":
		d, ok := k.domains[id]
		if !ok {
			w.WriteHeader(404)
			return
		}
		if d["enabled"] != "false" {
			k.json(w, 403, map[string]any{"error": map[string]any{"message": "Cannot delete a domain that is enabled"}})
			return
		}
		delete(k.domains, id)
	}
	w.WriteHeader(204)
}

func (k *fakeKeystone) find(m map[string]map[string]string, key, value string) string {
	for id, item := range m {
		if item[key] == value {
			return id
		}
	}
	return ""
}

// roleID is the id of the role of that name, or "".
func (k *fakeKeystone) roleID(name string) string {
	for id, n := range k.roles {
		if n == name {
			return id
		}
	}
	return ""
}

func startKeystone(t *testing.T, adminPassword string) (*fakeKeystone, string) {
	t.Helper()
	k := newFakeKeystone(adminPassword)
	s := httptest.NewServer(k.handler())
	t.Cleanup(s.Close)
	return k, s.URL
}

func keystoneEnsure(url, name, password string, services ...*pb.KeystoneServiceSpec) *pb.EnsureKeystoneEntries {
	return &pb.EnsureKeystoneEntries{
		Keystone: &pb.KeystoneAccess{Url: url, AdminPassword: "adminpw"},
		Name:     name,
		Password: password,
		Project:  "service",
		Services: services,
	}
}

func ksService(name, typ, url string) *pb.KeystoneServiceSpec {
	return &pb.KeystoneServiceSpec{Name: name, ServiceType: typ, Url: url}
}

func ensureAction(e *pb.EnsureKeystoneEntries) *pb.KeystoneAction {
	return &pb.KeystoneAction{Action: &pb.KeystoneAction_Ensure{Ensure: e}}
}

func removeAction(r *pb.RemoveKeystoneEntries) *pb.KeystoneAction {
	return &pb.KeystoneAction{Action: &pb.KeystoneAction_Remove{Remove: r}}
}

func applyKeystone(t *testing.T, actions ...*pb.KeystoneAction) *pb.ApplyReply {
	t.Helper()
	r, err := NewService().ApplyKeystone(context.Background(), &pb.ApplyKeystoneRequest{Actions: actions})
	if err != nil {
		t.Fatal(err)
	}
	return r
}

// checkArgs are the args of a keystone_entries probe for an ensure.
func checkArgs(e *pb.EnsureKeystoneEntries) map[string]string {
	var lines []string
	for _, s := range e.Services {
		lines = append(lines, strings.Join([]string{s.Name, s.ServiceType, s.Url, s.AdminUrl}, "\t"))
	}
	args := map[string]string{
		"ca": e.Keystone.Ca, "admin_password": e.Keystone.AdminPassword, "name": e.Name, "password": e.Password,
		"project": e.Project, "roles": strings.Join(e.Roles, ","), "services": strings.Join(lines, "\n"),
	}
	if e.Domain != nil {
		args["domain"], args["domain_admin"], args["domain_password"] = e.Domain.Name, e.Domain.Admin, e.Domain.Password
	}
	return args
}

func observeRegistered(t *testing.T, e *pb.EnsureKeystoneEntries) map[string]string {
	t.Helper()
	v, err := observeOne(&pb.Observation{Kind: "keystone_entries", Target: e.Keystone.Url, Args: checkArgs(e)})
	if err != nil {
		t.Fatal(err)
	}
	return v
}

func TestApplyKeystoneEnsure(t *testing.T) {
	k, url := startKeystone(t, "adminpw")
	e := keystoneEnsure(url, "placement", "pw1", ksService("placement", "placement", "http://tst13:8780"))
	e.Roles = []string{"reader"}
	r := applyKeystone(t, ensureAction(e))
	if r.Error != "" || r.Completed != 1 {
		t.Fatalf("%+v", r)
	}
	if k.find(k.projects, "name", "service") == "" {
		t.Error("the project is made")
	}
	uid := k.find(k.users, "name", "placement")
	if uid == "" || k.users[uid]["password"] != "pw1" || k.users[uid]["domain_id"] != "default" {
		t.Errorf("user %v", k.users)
	}
	pid := k.find(k.projects, "name", "service")
	if !k.grants["project/"+pid+"/"+uid+"/r-admin"] {
		t.Error("admin is granted in the project")
	}
	hasRole := false
	for _, n := range k.roles {
		hasRole = hasRole || n == "reader"
	}
	if !hasRole {
		t.Error("the extra role is made")
	}
	if sr := k.roleID("service"); sr == "" || !k.grants["project/"+pid+"/"+uid+"/"+sr] {
		t.Errorf("the role service is made and granted in the project: roles %v grants %v", k.roles, k.grants)
	}
	sid := k.find(k.services, "type", "placement")
	if sid == "" || len(k.endpoints) != 3 {
		t.Fatalf("services %v endpoints %v", k.services, k.endpoints)
	}
	for _, ep := range k.endpoints {
		if ep["service_id"] != sid || ep["url"] != "http://tst13:8780" || ep["region_id"] != "RegionOne" {
			t.Errorf("endpoint %v", ep)
		}
	}
	if v := observeRegistered(t, e); v["registered"] != "yes" {
		t.Errorf("check after ensure: %v", v)
	}
	// Again: nothing is made.
	k.writes = nil
	if r := applyKeystone(t, ensureAction(e)); r.Error != "" {
		t.Fatal(r.Error)
	}
	if k.written("POST") != 0 || k.written("DELETE") != 0 || k.written("PATCH /endpoints") != 0 {
		t.Errorf("a second run makes nothing: %v", k.writes)
	}
}

func TestApplyKeystoneAdminEndpoint(t *testing.T) {
	k, url := startKeystone(t, "adminpw")
	sv := ksService("swift", "object-store", "http://tst0:8080/v1/AUTH_%(tenant_id)s")
	sv.AdminUrl = "http://tst0:8080/v1"
	e := keystoneEnsure(url, "rgw", "pw", sv)
	if r := applyKeystone(t, ensureAction(e)); r.Error != "" {
		t.Fatal(r.Error)
	}
	got := map[string]string{}
	for _, ep := range k.endpoints {
		got[ep["interface"]] = ep["url"]
	}
	if got["public"] != sv.Url || got["internal"] != sv.Url || got["admin"] != sv.AdminUrl {
		t.Errorf("%v", got)
	}
}

func TestObserveKeystoneEntriesNotRegistered(t *testing.T) {
	k, url := startKeystone(t, "adminpw")
	e := keystoneEnsure(url, "nova", "pw", ksService("nova", "compute", "http://tst14:8774/v2.1"))
	if v := observeRegistered(t, e); v["registered"] != "no" || v["why"] == "" {
		t.Errorf("nothing there yet: %v", v)
	}
	if r := applyKeystone(t, ensureAction(e)); r.Error != "" {
		t.Fatal(r.Error)
	}
	// A changed password, a changed URL and a missing endpoint each make it "no".
	k.users[k.find(k.users, "name", "nova")]["password"] = "other"
	if v := observeRegistered(t, e); v["registered"] != "no" {
		t.Errorf("a wrong password: %v", v)
	}
	if r := applyKeystone(t, ensureAction(e)); r.Error != "" {
		t.Fatal(r.Error)
	}
	if v := observeRegistered(t, e); v["registered"] != "yes" {
		t.Errorf("put right: %v", v)
	}
	for _, ep := range k.endpoints {
		if ep["interface"] == "internal" {
			ep["url"] = "http://old:1"
		}
	}
	if v := observeRegistered(t, e); v["registered"] != "no" || !strings.Contains(v["why"], "internal") {
		t.Errorf("a wrong URL: %v", v)
	}
	if r := applyKeystone(t, ensureAction(e)); r.Error != "" {
		t.Fatal(r.Error)
	}
	if k.written("PATCH /endpoints") != 1 {
		t.Errorf("only the wrong endpoint changes: %v", k.writes)
	}
	for id, ep := range k.endpoints {
		if ep["interface"] == "admin" {
			delete(k.endpoints, id)
		}
	}
	if v := observeRegistered(t, e); v["registered"] != "no" || !strings.Contains(v["why"], "admin") {
		t.Errorf("a missing endpoint: %v", v)
	}
}

// The role service is part of what is registered: without it a service token from this user is not accepted by the
// other services (Nova to Cinder, to delete an attachment).
func TestKeystoneServiceRole(t *testing.T) {
	k, url := startKeystone(t, "adminpw")
	e := keystoneEnsure(url, "nova", "pw", ksService("nova", "compute", "http://tst13:8774/v2.1"))
	if r := applyKeystone(t, ensureAction(e)); r.Error != "" {
		t.Fatal(r.Error)
	}
	pid, uid, rid := k.find(k.projects, "name", "service"), k.find(k.users, "name", "nova"), k.roleID("service")
	key := "project/" + pid + "/" + uid + "/" + rid
	if rid == "" || !k.grants[key] {
		t.Fatalf("not granted: %v", k.grants)
	}
	if v := observeRegistered(t, e); v["registered"] != "yes" {
		t.Errorf("registered with the role: %v", v)
	}
	delete(k.grants, key) // what a registration made by an older agent looks like
	if v := observeRegistered(t, e); v["registered"] != "no" || !strings.Contains(v["why"], "does not hold the role service") {
		t.Errorf("without the grant: %v", v)
	}
	if r := applyKeystone(t, ensureAction(e)); r.Error != "" {
		t.Fatal(r.Error)
	}
	if !k.grants[key] {
		t.Error("the apply grants it again")
	}
	if v := observeRegistered(t, e); v["registered"] != "yes" {
		t.Errorf("after the apply: %v", v)
	}
	k.writes = nil
	if r := applyKeystone(t, ensureAction(e)); r.Error != "" {
		t.Fatal(r.Error)
	}
	if k.written("POST") != 0 {
		t.Errorf("a second run creates nothing, the role included: %v", k.writes)
	}
}

func TestObserveKeystoneEntriesRoles(t *testing.T) {
	_, url := startKeystone(t, "adminpw")
	e := keystoneEnsure(url, "magnum", "pw")
	e.Roles = []string{"heat_stack_owner"}
	applyKeystone(t, ensureAction(keystoneEnsure(url, "magnum", "pw")))
	if v := observeRegistered(t, e); v["registered"] != "no" || !strings.Contains(v["why"], "heat_stack_owner") {
		t.Errorf("a missing role: %v", v)
	}
	if r := applyKeystone(t, ensureAction(e)); r.Error != "" {
		t.Fatal(r.Error)
	}
	if v := observeRegistered(t, e); v["registered"] != "yes" {
		t.Errorf("%v", v)
	}
}

func domainEnsure(url string) *pb.EnsureKeystoneEntries {
	e := keystoneEnsure(url, "heat", "pw", ksService("heat", "orchestration", "http://tst20:8004/v1/%(tenant_id)s"))
	e.Domain = &pb.KeystoneDomainSpec{Name: "heat", Description: "Stack projects and users", Admin: "heat_domain_admin", Password: "dpw"}
	return e
}

func TestApplyKeystoneDomain(t *testing.T) {
	k, url := startKeystone(t, "adminpw")
	e := domainEnsure(url)
	if r := applyKeystone(t, ensureAction(e)); r.Error != "" {
		t.Fatal(r.Error)
	}
	did := k.find(k.domains, "name", "heat")
	aid := k.find(k.users, "name", "heat_domain_admin")
	if did == "" || aid == "" || k.users[aid]["domain_id"] != did || !k.grants["domain/"+did+"/"+aid+"/r-admin"] {
		t.Fatalf("domain %v users %v grants %v", k.domains, k.users, k.grants)
	}
	if v := observeRegistered(t, e); v["registered"] != "yes" {
		t.Errorf("%v", v)
	}
	delete(k.grants, "domain/"+did+"/"+aid+"/r-admin")
	if v := observeRegistered(t, e); v["registered"] != "no" || !strings.Contains(v["why"], "does not hold admin") {
		t.Errorf("a domain admin without the role: %v", v)
	}
	k.users[aid]["password"] = "changed"
	if v := observeRegistered(t, e); v["registered"] != "no" {
		t.Errorf("a domain admin that cannot log in: %v", v)
	}
	if r := applyKeystone(t, ensureAction(e)); r.Error != "" {
		t.Fatal(r.Error)
	}
	if v := observeRegistered(t, e); v["registered"] != "yes" {
		t.Errorf("put right: %v", v)
	}
}

func removeSpec(url string) *pb.RemoveKeystoneEntries {
	return &pb.RemoveKeystoneEntries{
		Keystone: &pb.KeystoneAccess{Url: url, AdminPassword: "adminpw"},
		Name:     "heat", ServiceTypes: []string{"orchestration", "cloudformation"}, Domain: "heat",
	}
}

func observeExists(t *testing.T, r *pb.RemoveKeystoneEntries) map[string]string {
	t.Helper()
	v, err := observeOne(&pb.Observation{Kind: "keystone_exists", Target: r.Keystone.Url, Args: map[string]string{
		"admin_password": r.Keystone.AdminPassword, "name": r.Name, "service_types": strings.Join(r.ServiceTypes, ","), "domain": r.Domain}})
	if err != nil {
		t.Fatal(err)
	}
	return v
}

func TestApplyKeystoneRemove(t *testing.T) {
	k, url := startKeystone(t, "adminpw")
	e := domainEnsure(url)
	if r := applyKeystone(t, ensureAction(e)); r.Error != "" {
		t.Fatal(r.Error)
	}
	// The service made a user and a project of its own in its domain.
	did := k.find(k.domains, "name", "heat")
	k.users["u-stack"] = map[string]string{"name": "stack_user", "domain_id": did}
	k.projects["p-stack"] = map[string]string{"name": "stack_project", "domain_id": did}
	rm := removeSpec(url)
	if v := observeExists(t, rm); v["exists"] != "yes" {
		t.Fatalf("%v", v)
	}
	if r := applyKeystone(t, removeAction(rm)); r.Error != "" || r.Completed != 1 {
		t.Fatalf("%+v", r)
	}
	if len(k.services) != 0 || len(k.endpoints) != 0 || len(k.domains) != 1 || len(k.projects) != 2 {
		t.Errorf("services %v endpoints %v domains %v projects %v", k.services, k.endpoints, k.domains, k.projects)
	}
	for _, u := range k.users {
		if u["name"] != "admin" {
			t.Errorf("a user is left: %v", u)
		}
	}
	if v := observeExists(t, rm); v["exists"] != "no" {
		t.Errorf("%v", v)
	}
	// Again: nothing to remove, no error.
	k.writes = nil
	if r := applyKeystone(t, removeAction(rm)); r.Error != "" || k.written("DELETE") != 0 {
		t.Errorf("%+v %v", r, k.writes)
	}
}

func TestApplyKeystoneRemoveWithoutDomain(t *testing.T) {
	k, url := startKeystone(t, "adminpw")
	e := keystoneEnsure(url, "glance", "pw", ksService("glance", "image", "http://tst13:9292"))
	applyKeystone(t, ensureAction(e))
	rm := &pb.RemoveKeystoneEntries{Keystone: e.Keystone, Name: "glance", ServiceTypes: []string{"image"}}
	if r := applyKeystone(t, removeAction(rm)); r.Error != "" {
		t.Fatal(r.Error)
	}
	if k.find(k.users, "name", "glance") != "" || len(k.services) != 0 || len(k.endpoints) != 0 {
		t.Errorf("%v %v %v", k.users, k.services, k.endpoints)
	}
	if k.find(k.projects, "name", "service") == "" {
		t.Error("the project stays")
	}
}

func TestApplyKeystoneErrorsHidePasswords(t *testing.T) {
	_, url := startKeystone(t, "adminpw")
	e := keystoneEnsure(url, "placement", "svc-secret")
	e.Keystone.AdminPassword = "wrong-admin-secret"
	r := applyKeystone(t, ensureAction(e))
	if r.Error == "" || !strings.Contains(r.Error, "token request for admin failed: HTTP 401") ||
		strings.Contains(r.Error, "wrong-admin-secret") || strings.Contains(r.Error, "svc-secret") {
		t.Errorf("%q", r.Error)
	}
	if r.Completed != 0 {
		t.Errorf("completed %d", r.Completed)
	}
}

func TestApplyKeystoneStopsAtFirstFailure(t *testing.T) {
	_, url := startKeystone(t, "adminpw")
	good := keystoneEnsure(url, "a", "pw")
	bad := keystoneEnsure(url, "b", "pw")
	bad.Keystone.AdminPassword = "nope"
	r := applyKeystone(t, ensureAction(good), ensureAction(bad), ensureAction(keystoneEnsure(url, "c", "pw")))
	if r.Completed != 1 || !strings.Contains(r.Error, "ensure keystone entries of b") {
		t.Errorf("%+v", r)
	}
}

func TestKeystoneUnreachable(t *testing.T) {
	s := httptest.NewServer(http.NotFoundHandler())
	url := s.URL
	s.Close()
	e := keystoneEnsure(url, "nova", "pw", ksService("nova", "compute", "http://tst14:8774"))
	if v := observeRegistered(t, e); v["registered"] != "no" || v["why"] == "" {
		t.Errorf("a Keystone that is not there is no, with a reason: %v", v)
	}
	if v := observeExists(t, removeSpec(url)); v["exists"] != "no" || v["why"] == "" {
		t.Errorf("%v", v)
	}
	if r := applyKeystone(t, ensureAction(e)); r.Error == "" {
		t.Error("registering in a Keystone that is not there fails")
	}
}

func TestKeystoneTLS(t *testing.T) {
	k := newFakeKeystone("adminpw")
	s := httptest.NewTLSServer(k.handler())
	defer s.Close()
	ca := filepath.Join(t.TempDir(), "ca.crt")
	pemBytes := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: s.Certificate().Raw})
	if err := os.WriteFile(ca, pemBytes, 0o644); err != nil {
		t.Fatal(err)
	}
	e := keystoneEnsure(s.URL, "placement", "pw", ksService("placement", "placement", "http://tst13:8780"))
	e.Keystone.Ca = ca
	if r := applyKeystone(t, ensureAction(e)); r.Error != "" {
		t.Fatalf("with the CA: %s", r.Error)
	}
	if v := observeRegistered(t, e); v["registered"] != "yes" {
		t.Errorf("%v", v)
	}
	e.Keystone.Ca = ""
	if r := applyKeystone(t, ensureAction(e)); r.Error == "" {
		t.Error("a certificate the system does not trust is refused without the CA")
	}
	e.Keystone.Ca = filepath.Join(t.TempDir(), "missing.crt")
	if r := applyKeystone(t, ensureAction(e)); !strings.Contains(r.Error, "cannot read the CA file") {
		t.Errorf("%q", r.Error)
	}
	empty := filepath.Join(t.TempDir(), "empty.crt")
	_ = os.WriteFile(empty, []byte("not a certificate"), 0o644)
	e.Keystone.Ca = empty
	if r := applyKeystone(t, ensureAction(e)); !strings.Contains(r.Error, "no certificate in the CA file") {
		t.Errorf("%q", r.Error)
	}
}

func TestApplyKeystoneRefusals(t *testing.T) {
	good := func() *pb.EnsureKeystoneEntries {
		return keystoneEnsure("https://tst6:5000", "placement", "pw", ksService("placement", "placement", "http://tst13:8780"))
	}
	cases := map[string]func(e *pb.EnsureKeystoneEntries){
		"no keystone":      func(e *pb.EnsureKeystoneEntries) { e.Keystone = nil },
		"a Keystone URL":   func(e *pb.EnsureKeystoneEntries) { e.Keystone.Url = "ftp://x" },
		"a space in a URL": func(e *pb.EnsureKeystoneEntries) { e.Keystone.Url = "https://a b:5000" },
		"a relative CA":    func(e *pb.EnsureKeystoneEntries) { e.Keystone.Ca = "ca.crt" },
		"admin password":   func(e *pb.EnsureKeystoneEntries) { e.Keystone.AdminPassword = "" },
		"user name":        func(e *pb.EnsureKeystoneEntries) { e.Name = "a b" },
		"project":          func(e *pb.EnsureKeystoneEntries) { e.Project = "" },
		"password":         func(e *pb.EnsureKeystoneEntries) { e.Password = "" },
		"role":             func(e *pb.EnsureKeystoneEntries) { e.Roles = []string{"a/b"} },
		"service type":     func(e *pb.EnsureKeystoneEntries) { e.Services[0].ServiceType = "x y" },
		"endpoint URL":     func(e *pb.EnsureKeystoneEntries) { e.Services[0].Url = "tst13:8780" },
		"an admin URL":     func(e *pb.EnsureKeystoneEntries) { e.Services[0].AdminUrl = "nope" },
		"domain name": func(e *pb.EnsureKeystoneEntries) {
			e.Domain = &pb.KeystoneDomainSpec{Name: "a'b", Admin: "x", Password: "p"}
		},
		"domain admin": func(e *pb.EnsureKeystoneEntries) {
			e.Domain = &pb.KeystoneDomainSpec{Name: "a", Admin: "", Password: "p"}
		},
		"domain admin password": func(e *pb.EnsureKeystoneEntries) {
			e.Domain = &pb.KeystoneDomainSpec{Name: "a", Admin: "x"}
		},
	}
	for what, change := range cases {
		e := good()
		change(e)
		r := applyKeystone(t, ensureAction(e))
		if r.Error == "" || r.Completed != 0 {
			t.Errorf("%s should be refused: %+v", what, r)
		}
	}
	rm := &pb.RemoveKeystoneEntries{Keystone: good().Keystone, Name: "x y"}
	if r := applyKeystone(t, removeAction(rm)); r.Error == "" {
		t.Error("a bad name is refused on removal")
	}
	if r := applyKeystone(t, &pb.KeystoneAction{}); !strings.Contains(r.Error, "does not know") {
		t.Errorf("%q", r.Error)
	}
	for _, bad := range []*pb.Observation{
		{Kind: "keystone_entries", Target: "https://tst6:5000", Args: map[string]string{"name": "a b", "password": "p", "project": "service", "admin_password": "x"}},
		{Kind: "keystone_entries", Target: "https://tst6:5000", Args: map[string]string{"name": "a", "password": "p", "project": "service", "admin_password": "x", "services": "only\tthree\tfields"}},
		{Kind: "keystone_exists", Target: "https://tst6:5000", Args: map[string]string{"name": "a b", "admin_password": "x"}},
		{Kind: "keystone_exists", Target: "file:///etc", Args: map[string]string{"name": "a", "admin_password": "x"}},
	} {
		if _, err := observeOne(bad); err == nil {
			t.Errorf("should be refused: %v", bad)
		}
	}
}

func TestApplyKeystoneOperation(t *testing.T) {
	if got := operationOf("ApplyKeystone"); got != "apply-keystone" {
		t.Errorf("operation %q", got)
	}
}
