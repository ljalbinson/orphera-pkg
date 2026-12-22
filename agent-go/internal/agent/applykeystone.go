// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"regexp"
	"strings"
	"time"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
)

// ApplyKeystone registers what a service needs in Keystone, or removes it, by
// calling Keystone's HTTPS API itself as the admin user, with the CA file the
// request names: no script and no helper on the node. It is its own policy
// operation, `apply-keystone`, since the admin password in the request is the
// cloud's. It stops at the first action that fails and says how far it got.
func (s *Service) ApplyKeystone(ctx context.Context, req *pb.ApplyKeystoneRequest) (*pb.ApplyReply, error) {
	reply := &pb.ApplyReply{}
	for i, a := range req.Actions {
		if err := applyOneKeystone(a); err != nil {
			reply.Error = validUTF8(fmt.Sprintf("%s: %s", describeKeystoneAction(a), err.Error()))
			return reply, nil
		}
		reply.Completed = int32(i + 1)
	}
	return reply, nil
}

func describeKeystoneAction(a *pb.KeystoneAction) string {
	switch x := a.Action.(type) {
	case *pb.KeystoneAction_Ensure:
		return "ensure keystone entries of " + x.Ensure.Name
	case *pb.KeystoneAction_Remove:
		return "remove keystone entries of " + x.Remove.Name
	}
	return "unknown action"
}

// A name of a user, project, role, domain, service or service type: letters,
// digits, underscores, hyphens and dots, as the orchestrator checks it.
var keystoneWord = regexp.MustCompile(`^[A-Za-z0-9_.-]+$`)

func needKeystoneNames(what string, names ...string) error {
	for _, n := range names {
		if !keystoneWord.MatchString(n) {
			return fmt.Errorf("not a valid %s: %q", what, n)
		}
	}
	return nil
}

// needKeystoneURL accepts an http or https URL with a host and no white space
// or control characters. The path may be a template (%(tenant_id)s).
func needKeystoneURL(what, u string) error {
	if !strings.HasPrefix(u, "http://") && !strings.HasPrefix(u, "https://") {
		return fmt.Errorf("not a %s URL: %q", what, u)
	}
	if strings.IndexFunc(u, func(r rune) bool { return r <= ' ' || r == 0x7f }) >= 0 {
		return fmt.Errorf("not a %s URL: %q", what, u)
	}
	// Not url.Parse: an endpoint is a template, such as .../v1/%(tenant_id)s,
	// which is not a valid escape.
	rest := u[strings.Index(u, "://")+3:]
	if rest == "" || strings.HasPrefix(rest, "/") {
		return fmt.Errorf("not a %s URL: %q", what, u)
	}
	return nil
}

func needKeystonePassword(what, p string) error {
	if p == "" || strings.ContainsRune(p, 0) {
		return fmt.Errorf("not a valid %s", what)
	}
	return nil
}

func validateKeystoneAccess(k *pb.KeystoneAccess) error {
	if k == nil {
		return fmt.Errorf("no Keystone to talk to")
	}
	if err := needKeystoneURL("Keystone", k.Url); err != nil {
		return err
	}
	if k.Ca != "" && (!strings.HasPrefix(k.Ca, "/") || strings.ContainsRune(k.Ca, 0)) {
		return fmt.Errorf("not an absolute path: %q", k.Ca)
	}
	return needKeystonePassword("admin password", k.AdminPassword)
}

func validateEnsureKeystone(e *pb.EnsureKeystoneEntries) error {
	if err := validateKeystoneAccess(e.Keystone); err != nil {
		return err
	}
	if err := needKeystoneNames("user name", e.Name); err != nil {
		return err
	}
	if err := needKeystoneNames("project", e.Project); err != nil {
		return err
	}
	if err := needKeystonePassword("password", e.Password); err != nil {
		return err
	}
	if err := needKeystoneNames("role", e.Roles...); err != nil {
		return err
	}
	for _, sv := range e.Services {
		if err := needKeystoneNames("service name", sv.Name); err != nil {
			return err
		}
		if err := needKeystoneNames("service type", sv.ServiceType); err != nil {
			return err
		}
		if err := needKeystoneURL("endpoint", sv.Url); err != nil {
			return err
		}
		if sv.AdminUrl != "" {
			if err := needKeystoneURL("endpoint", sv.AdminUrl); err != nil {
				return err
			}
		}
	}
	if d := e.Domain; d != nil {
		if err := needKeystoneNames("domain name", d.Name); err != nil {
			return err
		}
		if err := needKeystoneNames("domain admin", d.Admin); err != nil {
			return err
		}
		if err := needKeystonePassword("domain admin password", d.Password); err != nil {
			return err
		}
		if strings.ContainsRune(d.Description, 0) {
			return fmt.Errorf("not a valid domain description")
		}
	}
	return nil
}

func validateRemoveKeystone(r *pb.RemoveKeystoneEntries) error {
	if err := validateKeystoneAccess(r.Keystone); err != nil {
		return err
	}
	if err := needKeystoneNames("user name", r.Name); err != nil {
		return err
	}
	if err := needKeystoneNames("service type", r.ServiceTypes...); err != nil {
		return err
	}
	if r.Domain != "" {
		return needKeystoneNames("domain name", r.Domain)
	}
	return nil
}

func applyOneKeystone(a *pb.KeystoneAction) error {
	switch x := a.Action.(type) {
	case *pb.KeystoneAction_Ensure:
		e := x.Ensure
		if err := validateEnsureKeystone(e); err != nil {
			return err
		}
		c, err := newKeystoneClient(e.Keystone)
		if err != nil {
			return err
		}
		secrets := []string{e.Keystone.AdminPassword, e.Password}
		if e.Domain != nil {
			secrets = append(secrets, e.Domain.Password)
		}
		return scrubKeystone(c.ensure(e), secrets)
	case *pb.KeystoneAction_Remove:
		r := x.Remove
		if err := validateRemoveKeystone(r); err != nil {
			return err
		}
		c, err := newKeystoneClient(r.Keystone)
		if err != nil {
			return err
		}
		return scrubKeystone(c.remove(r), []string{r.Keystone.AdminPassword})
	}
	return fmt.Errorf("an action this agent does not know")
}

// scrubKeystone hides the passwords in an error message.
func scrubKeystone(err error, secrets []string) error {
	if err == nil {
		return nil
	}
	msg := err.Error()
	for _, s := range secrets {
		if s != "" {
			msg = strings.ReplaceAll(msg, s, "***")
		}
	}
	return fmt.Errorf("%s", msg)
}

// keystoneClient talks to Keystone's v3 API.
type keystoneClient struct {
	base   string
	client *http.Client
}

// keystoneTimeout bounds each request, as the script did.
var keystoneTimeout = 60 * time.Second

func newKeystoneClient(k *pb.KeystoneAccess) (*keystoneClient, error) {
	tr := &http.Transport{Proxy: nil}
	if strings.HasPrefix(k.Url, "https://") {
		cfg := &tls.Config{MinVersion: tls.VersionTLS12}
		if k.Ca != "" {
			pem, err := os.ReadFile(k.Ca)
			if err != nil {
				return nil, fmt.Errorf("cannot read the CA file: %v", err)
			}
			pool := x509.NewCertPool()
			if !pool.AppendCertsFromPEM(pem) {
				return nil, fmt.Errorf("no certificate in the CA file %s", k.Ca)
			}
			cfg.RootCAs = pool
		}
		tr.TLSClientConfig = cfg
	}
	return &keystoneClient{
		base:   strings.TrimSuffix(k.Url, "/") + "/v3",
		client: &http.Client{Transport: tr, Timeout: keystoneTimeout},
	}, nil
}

type keystoneReply struct {
	status int
	body   map[string]any
	header http.Header
}

func (c *keystoneClient) call(method, path string, body any, token string) (keystoneReply, error) {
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
	if token != "" {
		req.Header.Set("X-Auth-Token", token)
	}
	resp, err := c.client.Do(req)
	if err != nil {
		return keystoneReply{}, fmt.Errorf("%s %s: %v", method, path, err)
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	var parsed map[string]any
	_ = json.Unmarshal(data, &parsed) // an empty or unreadable body is no document
	return keystoneReply{resp.StatusCode, parsed, resp.Header}, nil
}

// reason is the message of a Keystone error document, when it has one.
func (r keystoneReply) reason() string {
	if e, ok := r.body["error"].(map[string]any); ok {
		if m, ok := e["message"].(string); ok && m != "" {
			return " " + m
		}
	}
	return ""
}

func jstr(m map[string]any, key string) string {
	s, _ := m[key].(string)
	return s
}

func esc(s string) string { return url.QueryEscape(s) }

// token logs in as a user of the Default domain, scoped to a project of it.
func (c *keystoneClient) token(user, password, project string) (string, error) {
	byName := map[string]any{"name": "Default"}
	return c.login(map[string]any{
		"identity": map[string]any{
			"methods":  []string{"password"},
			"password": map[string]any{"user": map[string]any{"name": user, "domain": byName, "password": password}},
		},
		"scope": map[string]any{"project": map[string]any{"name": project, "domain": byName}},
	}, user)
}

func (c *keystoneClient) login(auth map[string]any, who string) (string, error) {
	r, err := c.call("POST", "/auth/tokens", map[string]any{"auth": auth}, "")
	if err != nil {
		return "", err
	}
	if r.status != 201 {
		return "", fmt.Errorf("token request for %s failed: HTTP %d%s", who, r.status, r.reason())
	}
	tok := r.header.Get("X-Subject-Token")
	if tok == "" {
		return "", fmt.Errorf("token request for %s: no token in the answer", who)
	}
	return tok, nil
}

// find is the first item of a list, or nil when the list is empty.
func (c *keystoneClient) find(token, path, key string) (map[string]any, error) {
	r, err := c.call("GET", path, nil, token)
	if err != nil {
		return nil, err
	}
	if r.status != 200 {
		return nil, fmt.Errorf("GET %s: HTTP %d%s", path, r.status, r.reason())
	}
	list, _ := r.body[key].([]any)
	if len(list) == 0 {
		return nil, nil
	}
	first, _ := list[0].(map[string]any)
	return first, nil
}

func (c *keystoneClient) list(token, path, key string) ([]map[string]any, error) {
	r, err := c.call("GET", path, nil, token)
	if err != nil {
		return nil, err
	}
	if r.status != 200 {
		return nil, fmt.Errorf("GET %s: HTTP %d%s", path, r.status, r.reason())
	}
	var out []map[string]any
	items, _ := r.body[key].([]any)
	for _, it := range items {
		if m, ok := it.(map[string]any); ok {
			out = append(out, m)
		}
	}
	return out, nil
}

// create posts a body to a collection and returns the item it made.
func (c *keystoneClient) create(token, collection string, body map[string]any, key, what string) (map[string]any, error) {
	r, err := c.call("POST", "/"+collection, body, token)
	if err != nil {
		return nil, err
	}
	if r.status != 201 {
		return nil, fmt.Errorf("creating %s failed: HTTP %d%s", what, r.status, r.reason())
	}
	item, _ := r.body[key].(map[string]any)
	if jstr(item, "id") == "" {
		return nil, fmt.Errorf("creating %s: no id in the answer", what)
	}
	return item, nil
}

// ensureOne is the item the path finds, made from the body when there is none.
func (c *keystoneClient) ensureOne(token, collection, path, listKey string, body map[string]any, key, what string) (map[string]any, error) {
	found, err := c.find(token, path, listKey)
	if err != nil || found != nil {
		return found, err
	}
	return c.create(token, collection, body, key, what)
}

func okStatus(s int) bool { return s == 200 || s == 204 }

// ensureUser makes a user in a domain, or sets the password of the one there.
func (c *keystoneClient) ensureUser(token, name, domainID, password string) (map[string]any, error) {
	user, err := c.find(token, fmt.Sprintf("/users?name=%s&domain_id=%s", esc(name), esc(domainID)), "users")
	if err != nil {
		return nil, err
	}
	if user == nil {
		return c.create(token, "users", map[string]any{"user": map[string]any{
			"name": name, "domain_id": domainID, "password": password}}, "user", "user "+name)
	}
	r, err := c.call("PATCH", "/users/"+jstr(user, "id"), map[string]any{"user": map[string]any{"password": password}}, token)
	if err != nil {
		return nil, err
	}
	if !okStatus(r.status) {
		return nil, fmt.Errorf("setting the password of %s failed: HTTP %d%s", name, r.status, r.reason())
	}
	return user, nil
}

func (c *keystoneClient) grant(token, path, what string) error {
	r, err := c.call("PUT", path, nil, token)
	if err != nil {
		return err
	}
	if !okStatus(r.status) {
		return fmt.Errorf("granting %s failed: HTTP %d%s", what, r.status, r.reason())
	}
	return nil
}

var keystoneInterfaces = []string{"public", "internal", "admin"}

// keystoneServiceRole is given to every service user, in its project, besides admin.
const keystoneServiceRole = "service"

// checkServiceRole fails unless the service's user holds the role service in its project.
func (c *keystoneClient) checkServiceRole(token string, e *pb.EnsureKeystoneEntries) error {
	project, err := c.find(token, "/projects?name="+esc(e.Project), "projects")
	if err != nil {
		return err
	}
	user, err := c.find(token, fmt.Sprintf("/users?name=%s&domain_id=default", esc(e.Name)), "users")
	if err != nil {
		return err
	}
	role, err := c.find(token, "/roles?name="+keystoneServiceRole, "roles")
	if err != nil {
		return err
	}
	if project == nil || user == nil || role == nil {
		return fmt.Errorf("role %s is not given to %s", keystoneServiceRole, e.Name)
	}
	r, err := c.call("HEAD", fmt.Sprintf("/projects/%s/users/%s/roles/%s", jstr(project, "id"), jstr(user, "id"), jstr(role, "id")), nil, token)
	if err != nil {
		return err
	}
	if r.status != 204 {
		return fmt.Errorf("%s does not hold the role %s in project %s: HTTP %d", e.Name, keystoneServiceRole, e.Project, r.status)
	}
	return nil
}

func keystoneURLFor(sv *pb.KeystoneServiceSpec, iface string) string {
	if iface == "admin" && sv.AdminUrl != "" {
		return sv.AdminUrl
	}
	return sv.Url
}

func (c *keystoneClient) ensure(e *pb.EnsureKeystoneEntries) error {
	token, err := c.token("admin", e.Keystone.AdminPassword, "admin")
	if err != nil {
		return err
	}
	project, err := c.ensureOne(token, "projects", "/projects?name="+esc(e.Project), "projects",
		map[string]any{"project": map[string]any{"name": e.Project, "domain_id": "default"}}, "project", "project "+e.Project)
	if err != nil {
		return err
	}
	user, err := c.ensureUser(token, e.Name, "default", e.Password)
	if err != nil {
		return err
	}
	adminRole, err := c.find(token, "/roles?name=admin", "roles")
	if err != nil {
		return err
	}
	if adminRole == nil {
		return fmt.Errorf("role admin not found")
	}
	roleID := jstr(adminRole, "id")
	if err := c.grant(token, fmt.Sprintf("/projects/%s/users/%s/roles/%s", jstr(project, "id"), jstr(user, "id"), roleID),
		"admin to "+e.Name); err != nil {
		return err
	}
	// The role service, as every OpenStack deployment gives its service users: a service that passes a token of its
	// own along with the user's (Nova to Cinder, to delete an attachment that belongs to a server) is accepted by the
	// other service only when that token's user holds it.
	serviceRole, err := c.ensureOne(token, "roles", "/roles?name="+keystoneServiceRole, "roles",
		map[string]any{"role": map[string]any{"name": keystoneServiceRole}}, "role", "role "+keystoneServiceRole)
	if err != nil {
		return err
	}
	if err := c.grant(token, fmt.Sprintf("/projects/%s/users/%s/roles/%s", jstr(project, "id"), jstr(user, "id"), jstr(serviceRole, "id")),
		keystoneServiceRole+" to "+e.Name); err != nil {
		return err
	}
	for _, role := range e.Roles {
		if _, err := c.ensureOne(token, "roles", "/roles?name="+esc(role), "roles",
			map[string]any{"role": map[string]any{"name": role}}, "role", "role "+role); err != nil {
			return err
		}
	}
	if d := e.Domain; d != nil {
		domain, err := c.ensureOne(token, "domains", "/domains?name="+esc(d.Name), "domains",
			map[string]any{"domain": map[string]any{"name": d.Name, "description": d.Description}}, "domain", "domain "+d.Name)
		if err != nil {
			return err
		}
		dadmin, err := c.ensureUser(token, d.Admin, jstr(domain, "id"), d.Password)
		if err != nil {
			return err
		}
		if err := c.grant(token, fmt.Sprintf("/domains/%s/users/%s/roles/%s", jstr(domain, "id"), jstr(dadmin, "id"), roleID),
			"admin on domain "+d.Name+" to "+d.Admin); err != nil {
			return err
		}
	}
	for _, sv := range e.Services {
		service, err := c.ensureOne(token, "services", "/services?type="+esc(sv.ServiceType), "services",
			map[string]any{"service": map[string]any{"name": sv.Name, "type": sv.ServiceType}}, "service", "service "+sv.ServiceType)
		if err != nil {
			return err
		}
		for _, iface := range keystoneInterfaces {
			ep, err := c.find(token, fmt.Sprintf("/endpoints?service_id=%s&interface=%s", esc(jstr(service, "id")), iface), "endpoints")
			if err != nil {
				return err
			}
			want := keystoneURLFor(sv, iface)
			if ep == nil {
				if _, err := c.create(token, "endpoints", map[string]any{"endpoint": map[string]any{
					"interface": iface, "url": want, "service_id": jstr(service, "id"), "region_id": "RegionOne"}},
					"endpoint", iface+" endpoint of "+sv.ServiceType); err != nil {
					return err
				}
			} else if jstr(ep, "url") != want {
				r, err := c.call("PATCH", "/endpoints/"+jstr(ep, "id"), map[string]any{"endpoint": map[string]any{"url": want}}, token)
				if err != nil {
					return err
				}
				if !okStatus(r.status) {
					return fmt.Errorf("changing the %s endpoint of %s failed: HTTP %d%s", iface, sv.ServiceType, r.status, r.reason())
				}
			}
		}
	}
	return nil
}

// check is nil only when everything ensure makes is in place. It changes
// nothing; an error says what is missing or why Keystone could not be asked.
func (c *keystoneClient) check(e *pb.EnsureKeystoneEntries) error {
	if _, err := c.token(e.Name, e.Password, e.Project); err != nil {
		return err
	}
	token, err := c.token("admin", e.Keystone.AdminPassword, "admin")
	if err != nil {
		return err
	}
	if err := c.checkServiceRole(token, e); err != nil {
		return err
	}
	for _, role := range e.Roles {
		found, err := c.find(token, "/roles?name="+esc(role), "roles")
		if err != nil {
			return err
		}
		if found == nil {
			return fmt.Errorf("role %s missing", role)
		}
	}
	if d := e.Domain; d != nil {
		domain, err := c.find(token, "/domains?name="+esc(d.Name), "domains")
		if err != nil {
			return err
		}
		if domain == nil {
			return fmt.Errorf("no domain %s", d.Name)
		}
		dadmin, err := c.find(token, fmt.Sprintf("/users?name=%s&domain_id=%s", esc(d.Admin), esc(jstr(domain, "id"))), "users")
		if err != nil {
			return err
		}
		if dadmin == nil {
			return fmt.Errorf("no user %s", d.Admin)
		}
		if _, err := c.login(map[string]any{"identity": map[string]any{
			"methods": []string{"password"},
			"password": map[string]any{"user": map[string]any{
				"name": d.Admin, "domain": map[string]any{"name": d.Name}, "password": d.Password}},
		}}, d.Admin); err != nil {
			return err
		}
		adminRole, err := c.find(token, "/roles?name=admin", "roles")
		if err != nil {
			return err
		}
		if adminRole == nil {
			return fmt.Errorf("role admin not found")
		}
		r, err := c.call("HEAD", fmt.Sprintf("/domains/%s/users/%s/roles/%s", jstr(domain, "id"), jstr(dadmin, "id"), jstr(adminRole, "id")), nil, token)
		if err != nil {
			return err
		}
		if r.status != 204 {
			return fmt.Errorf("%s does not hold admin on domain %s: HTTP %d", d.Admin, d.Name, r.status)
		}
	}
	for _, sv := range e.Services {
		service, err := c.find(token, "/services?type="+esc(sv.ServiceType), "services")
		if err != nil {
			return err
		}
		if service == nil {
			return fmt.Errorf("no service of type %s", sv.ServiceType)
		}
		for _, iface := range keystoneInterfaces {
			ep, err := c.find(token, fmt.Sprintf("/endpoints?service_id=%s&interface=%s", esc(jstr(service, "id")), iface), "endpoints")
			if err != nil {
				return err
			}
			if ep == nil || jstr(ep, "url") != keystoneURLFor(sv, iface) {
				return fmt.Errorf("endpoint %s of %s missing or wrong", iface, sv.ServiceType)
			}
		}
	}
	return nil
}

// exists is true when anything of the registration is still there: the user,
// the domain, or a service of one of the types.
func (c *keystoneClient) exists(r *pb.RemoveKeystoneEntries) (bool, error) {
	token, err := c.token("admin", r.Keystone.AdminPassword, "admin")
	if err != nil {
		return false, err
	}
	user, err := c.find(token, "/users?name="+esc(r.Name), "users")
	if err != nil || user != nil {
		return user != nil, err
	}
	if r.Domain != "" {
		domain, err := c.find(token, "/domains?name="+esc(r.Domain), "domains")
		if err != nil || domain != nil {
			return domain != nil, err
		}
	}
	for _, t := range r.ServiceTypes {
		service, err := c.find(token, "/services?type="+esc(t), "services")
		if err != nil || service != nil {
			return service != nil, err
		}
	}
	return false, nil
}

func (c *keystoneClient) delete(token, path, what string) error {
	r, err := c.call("DELETE", path, nil, token)
	if err != nil {
		return err
	}
	if r.status != 204 && r.status != 404 {
		return fmt.Errorf("removing %s failed: HTTP %d%s", what, r.status, r.reason())
	}
	return nil
}

func (c *keystoneClient) remove(r *pb.RemoveKeystoneEntries) error {
	token, err := c.token("admin", r.Keystone.AdminPassword, "admin")
	if err != nil {
		return err
	}
	for _, t := range r.ServiceTypes {
		service, err := c.find(token, "/services?type="+esc(t), "services")
		if err != nil {
			return err
		}
		if service != nil {
			if err := c.delete(token, "/services/"+jstr(service, "id"), "service "+t); err != nil {
				return err
			}
		}
	}
	user, err := c.find(token, "/users?name="+esc(r.Name), "users")
	if err != nil {
		return err
	}
	if user != nil {
		if err := c.delete(token, "/users/"+jstr(user, "id"), "user "+r.Name); err != nil {
			return err
		}
	}
	if r.Domain == "" {
		return nil
	}
	domain, err := c.find(token, "/domains?name="+esc(r.Domain), "domains")
	if err != nil || domain == nil {
		return err
	}
	// The service makes users and projects in its domain: remove them all,
	// disable the domain, then delete it.
	id := jstr(domain, "id")
	users, err := c.list(token, "/users?domain_id="+esc(id), "users")
	if err != nil {
		return err
	}
	for _, u := range users {
		if err := c.delete(token, "/users/"+jstr(u, "id"), "user "+jstr(u, "name")); err != nil {
			return err
		}
	}
	projects, err := c.list(token, "/projects?domain_id="+esc(id), "projects")
	if err != nil {
		return err
	}
	for _, p := range projects {
		if err := c.delete(token, "/projects/"+jstr(p, "id"), "project "+jstr(p, "name")); err != nil {
			return err
		}
	}
	off, err := c.call("PATCH", "/domains/"+id, map[string]any{"domain": map[string]any{"enabled": false}}, token)
	if err != nil {
		return err
	}
	if !okStatus(off.status) {
		return fmt.Errorf("disabling domain %s failed: HTTP %d%s", r.Domain, off.status, off.reason())
	}
	return c.delete(token, "/domains/"+id, "domain "+r.Domain)
}

// keystoneServicesFromArg reads the services of a keystone_entries probe: one
// per line, the name, type, URL and admin URL separated by tabs.
func keystoneServicesFromArg(text string) ([]*pb.KeystoneServiceSpec, error) {
	var out []*pb.KeystoneServiceSpec
	for _, line := range strings.Split(text, "\n") {
		if line == "" {
			continue
		}
		f := strings.Split(line, "\t")
		if len(f) != 4 {
			return nil, fmt.Errorf("not a service line: %q", line)
		}
		out = append(out, &pb.KeystoneServiceSpec{Name: f[0], ServiceType: f[1], Url: f[2], AdminUrl: f[3]})
	}
	return out, nil
}

func splitList(s string) []string {
	if s == "" {
		return nil
	}
	return strings.Split(s, ",")
}

func keystoneAccessFromArgs(target string, args map[string]string) *pb.KeystoneAccess {
	return &pb.KeystoneAccess{Url: target, Ca: args["ca"], AdminPassword: args["admin_password"]}
}

// observeKeystoneEntries tells whether a registration is in place, as the
// script's `check` did. A Keystone that cannot be reached, or that refuses a
// login, is "no", with the reason: it is how a cloud still to be built looks.
func observeKeystoneEntries(target string, args map[string]string) (map[string]string, error) {
	services, err := keystoneServicesFromArg(args["services"])
	if err != nil {
		return nil, err
	}
	e := &pb.EnsureKeystoneEntries{
		Keystone: keystoneAccessFromArgs(target, args),
		Name:     args["name"],
		Password: args["password"],
		Project:  args["project"],
		Roles:    splitList(args["roles"]),
		Services: services,
	}
	if args["domain"] != "" {
		e.Domain = &pb.KeystoneDomainSpec{Name: args["domain"], Admin: args["domain_admin"], Password: args["domain_password"]}
	}
	if err := validateEnsureKeystone(e); err != nil {
		return nil, err
	}
	c, err := newKeystoneClient(e.Keystone)
	if err != nil {
		return map[string]string{"registered": "no", "why": err.Error()}, nil
	}
	if err := c.check(e); err != nil {
		why := scrubKeystone(err, []string{e.Keystone.AdminPassword, e.Password, args["domain_password"]}).Error()
		return map[string]string{"registered": "no", "why": why}, nil
	}
	return map[string]string{"registered": "yes"}, nil
}

// observeKeystoneExists tells whether anything of a registration is still
// there. A Keystone that cannot be reached is "no", with the reason: nothing
// can be removed from it.
func observeKeystoneExists(target string, args map[string]string) (map[string]string, error) {
	r := &pb.RemoveKeystoneEntries{
		Keystone:     keystoneAccessFromArgs(target, args),
		Name:         args["name"],
		ServiceTypes: splitList(args["service_types"]),
		Domain:       args["domain"],
	}
	if err := validateRemoveKeystone(r); err != nil {
		return nil, err
	}
	c, err := newKeystoneClient(r.Keystone)
	if err != nil {
		return map[string]string{"exists": "no", "why": err.Error()}, nil
	}
	there, err := c.exists(r)
	if err != nil {
		why := scrubKeystone(err, []string{r.Keystone.AdminPassword}).Error()
		return map[string]string{"exists": "no", "why": why}, nil
	}
	if there {
		return map[string]string{"exists": "yes"}, nil
	}
	return map[string]string{"exists": "no"}, nil
}
