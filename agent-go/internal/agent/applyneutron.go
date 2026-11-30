// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
)

// The network and security group parts of ApplyOpenstack: Neutron's API, with
// the admin user's token and Neutron's public endpoint from the catalogue.

// neutronRetryEvery and neutronRetryFor bound the wait for a network that
// Neutron still holds, as the script did (every 5 s, for 2 minutes).
var (
	neutronRetryEvery = 5 * time.Second
	neutronRetryFor   = 120 * time.Second
)

var ipv4Text = regexp.MustCompile(`^[0-9./]+$`)

func needIPv4Text(what, text string) error {
	if !ipv4Text.MatchString(text) {
		return fmt.Errorf("%s is not an IPv4 address or network: %q", what, text)
	}
	return nil
}

func validateSubnet(sn *pb.OpenstackSubnet) error {
	if sn == nil {
		return nil
	}
	if err := needKeystoneNames("subnet name", sn.Name); err != nil {
		return err
	}
	if err := needIPv4Text("a CIDR", sn.Cidr); err != nil {
		return err
	}
	if sn.Gateway != "" {
		if err := needIPv4Text("a gateway", sn.Gateway); err != nil {
			return err
		}
	}
	if (sn.PoolStart == "") != (sn.PoolEnd == "") {
		return fmt.Errorf("a pool needs a first and a last address")
	}
	if sn.PoolStart != "" {
		if err := needIPv4Text("a pool address", sn.PoolStart); err != nil {
			return err
		}
		return needIPv4Text("a pool address", sn.PoolEnd)
	}
	return nil
}

func validateNetworkSpec(name, project, flat string, sn *pb.OpenstackSubnet) error {
	if err := needKeystoneNames("network name", name); err != nil {
		return err
	}
	if err := needKeystoneNames("project", project); err != nil {
		return err
	}
	if flat != "" {
		if err := needKeystoneNames("physical network", flat); err != nil {
			return err
		}
	}
	return validateSubnet(sn)
}

func validateRules(rules []*pb.SecurityGroupRule) error {
	for _, r := range rules {
		switch r.Protocol {
		case "tcp", "udp", "icmp":
		default:
			return fmt.Errorf("not a protocol: %q", r.Protocol)
		}
		if r.Port < 0 || r.Port > 65535 {
			return fmt.Errorf("not a port: %d", r.Port)
		}
	}
	return nil
}

func validateSecurityGroupSpec(name, project string, rules []*pb.SecurityGroupRule) error {
	if err := needKeystoneNames("security group name", name); err != nil {
		return err
	}
	if err := needKeystoneNames("project", project); err != nil {
		return err
	}
	return validateRules(rules)
}

// neutronClient is a logged-in session with Neutron as the admin user.
type neutronClient struct {
	ks    *keystoneClient
	base  string // Neutron's public endpoint with /v2.0
	token string
}

func loginNeutron(k *pb.KeystoneAccess) (*neutronClient, error) {
	kc, err := newKeystoneClient(k)
	if err != nil {
		return nil, err
	}
	byName := map[string]any{"name": "Default"}
	r, err := kc.call("POST", "/auth/tokens", map[string]any{"auth": map[string]any{
		"identity": map[string]any{
			"methods":  []string{"password"},
			"password": map[string]any{"user": map[string]any{"name": "admin", "domain": byName, "password": k.AdminPassword}},
		},
		"scope": map[string]any{"project": map[string]any{"name": "admin", "domain": byName}},
	}}, "")
	if err != nil {
		return nil, err
	}
	if r.status != 201 {
		return nil, fmt.Errorf("token request for admin failed: HTTP %d%s", r.status, r.reason())
	}
	tok := r.header.Get("X-Subject-Token")
	if tok == "" {
		return nil, fmt.Errorf("token request for admin: no token in the answer")
	}
	endpoint := publicEndpoint(r.body, "network")
	if endpoint == "" {
		return nil, fmt.Errorf("no network service in the catalog")
	}
	if !strings.HasSuffix(endpoint, "/v2.0") {
		endpoint += "/v2.0"
	}
	return &neutronClient{ks: kc, base: endpoint, token: tok}, nil
}

func (c *neutronClient) call(method, path string, body any) (keystoneReply, error) {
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
	resp, err := c.ks.client.Do(req)
	if err != nil {
		return keystoneReply{}, fmt.Errorf("%s %s: %v", method, path, err)
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	var parsed map[string]any
	_ = json.Unmarshal(data, &parsed)
	return keystoneReply{resp.StatusCode, parsed, resp.Header}, nil
}

// neutronReason is the message of a Neutron error document ({"NeutronError":
// {"message": ...}}) when it has one.
func neutronReason(r keystoneReply) string {
	for _, v := range r.body {
		if m, ok := v.(map[string]any); ok {
			if msg, ok := m["message"].(string); ok && msg != "" {
				return " " + msg
			}
		}
	}
	return ""
}

// projectID is the id of the project of that name.
func (c *neutronClient) projectID(name string) (string, error) {
	r, err := c.ks.call("GET", "/projects?name="+esc(name), nil, c.token)
	if err != nil {
		return "", err
	}
	projects, _ := r.body["projects"].([]any)
	if r.status != 200 || len(projects) == 0 {
		return "", fmt.Errorf("project %s not found (HTTP %d)", name, r.status)
	}
	p, _ := projects[0].(map[string]any)
	return jstr(p, "id"), nil
}

// first is the first item of the list under key at path, or nil.
func (c *neutronClient) first(path, key, what string) (map[string]any, error) {
	r, err := c.call("GET", path, nil)
	if err != nil {
		return nil, err
	}
	if r.status != 200 {
		return nil, fmt.Errorf("%s lookup failed: HTTP %d%s", what, r.status, neutronReason(r))
	}
	items, _ := r.body[key].([]any)
	if len(items) == 0 {
		return nil, nil
	}
	m, _ := items[0].(map[string]any)
	return m, nil
}

func (c *neutronClient) findNetwork(name, project string) (string, map[string]any, error) {
	pid, err := c.projectID(project)
	if err != nil {
		return "", nil, err
	}
	net, err := c.first(fmt.Sprintf("/networks?name=%s&project_id=%s", esc(name), esc(pid)), "networks", "network")
	return pid, net, err
}

func isFlat(net map[string]any, flat string) bool {
	return jstr(net, "provider:network_type") == "flat" && jstr(net, "provider:physical_network") == flat
}

func jbool(m map[string]any, key string) bool {
	b, _ := m[key].(bool)
	return b
}

// networkProblems says what differs from the description, as the script's
// `check` did; none means the network is as wanted.
func (c *neutronClient) networkProblems(net map[string]any, name, flat string, shared, external bool, cidr string) ([]string, error) {
	if net == nil {
		return []string{"network " + name + " is missing"}, nil
	}
	var out []string
	if flat != "" && !isFlat(net, flat) {
		out = append(out, fmt.Sprintf("network %s is not flat on %s", name, flat))
	}
	if jbool(net, "shared") != shared {
		out = append(out, fmt.Sprintf("network %s: shared is %v", name, jbool(net, "shared")))
	}
	if jbool(net, "router:external") != external {
		out = append(out, fmt.Sprintf("network %s: external is %v", name, jbool(net, "router:external")))
	}
	if cidr != "" {
		sub, err := c.first("/subnets?network_id="+esc(jstr(net, "id")), "subnets", "subnet")
		if err != nil {
			return nil, err
		}
		if sub == nil {
			out = append(out, fmt.Sprintf("network %s has no subnet", name))
		} else if jstr(sub, "cidr") != cidr {
			out = append(out, fmt.Sprintf("subnet of %s is %s, not %s", name, jstr(sub, "cidr"), cidr))
		}
	}
	return out, nil
}

func ensureNetwork(e *pb.EnsureOpenstackNetwork) error {
	c, err := loginNeutron(e.Keystone)
	if err != nil {
		return err
	}
	pid, net, err := c.findNetwork(e.Name, e.Project)
	if err != nil {
		return err
	}
	switch {
	case net == nil:
		body := map[string]any{"name": e.Name, "project_id": pid, "shared": e.Shared, "router:external": e.External}
		if e.Flat != "" {
			body["provider:network_type"] = "flat"
			body["provider:physical_network"] = e.Flat
		}
		r, err := c.call("POST", "/networks", map[string]any{"network": body})
		if err != nil {
			return err
		}
		if r.status != 200 && r.status != 201 {
			return fmt.Errorf("creating network %s failed: HTTP %d%s", e.Name, r.status, neutronReason(r))
		}
		net, _ = r.body["network"].(map[string]any)
	case e.Flat != "" && !isFlat(net, e.Flat):
		return fmt.Errorf("network %s exists but is %s on %s, not flat on %s", e.Name,
			jstr(net, "provider:network_type"), jstr(net, "provider:physical_network"), e.Flat)
	default:
		change := map[string]any{}
		if jbool(net, "shared") != e.Shared {
			change["shared"] = e.Shared
		}
		if jbool(net, "router:external") != e.External {
			change["router:external"] = e.External
		}
		if len(change) > 0 {
			r, err := c.call("PUT", "/networks/"+esc(jstr(net, "id")), map[string]any{"network": change})
			if err != nil {
				return err
			}
			if r.status != 200 {
				return fmt.Errorf("updating network %s failed: HTTP %d%s", e.Name, r.status, neutronReason(r))
			}
		}
	}
	sn := e.Subnet
	if sn == nil {
		return nil
	}
	have, err := c.first("/subnets?network_id="+esc(jstr(net, "id")), "subnets", "subnet")
	if err != nil {
		return err
	}
	if have != nil {
		if jstr(have, "cidr") != sn.Cidr {
			return fmt.Errorf("network %s has the subnet %s, not %s; delete the network and run again", e.Name, jstr(have, "cidr"), sn.Cidr)
		}
		return nil
	}
	body := map[string]any{
		"network_id": jstr(net, "id"), "ip_version": 4, "name": sn.Name, "cidr": sn.Cidr,
		"project_id": pid, "enable_dhcp": sn.Dhcp,
	}
	if sn.Gateway == "" {
		body["gateway_ip"] = nil
	} else {
		body["gateway_ip"] = sn.Gateway
	}
	if sn.PoolStart != "" {
		body["allocation_pools"] = []any{map[string]any{"start": sn.PoolStart, "end": sn.PoolEnd}}
	}
	r, err := c.call("POST", "/subnets", map[string]any{"subnet": body})
	if err != nil {
		return err
	}
	if r.status != 200 && r.status != 201 {
		return fmt.Errorf("creating subnet %s failed: HTTP %d%s", sn.Name, r.status, neutronReason(r))
	}
	return nil
}

func removeNetwork(r *pb.RemoveOpenstackNetwork) error {
	c, err := loginNeutron(r.Keystone)
	if err != nil {
		return err
	}
	_, net, err := c.findNetwork(r.Name, r.Project)
	if err != nil || net == nil {
		return err
	}
	id := jstr(net, "id")
	if ports, err := c.call("GET", "/ports?network_id="+esc(id), nil); err == nil && ports.status == 200 {
		list, _ := ports.body["ports"].([]any)
		for _, p := range list {
			port, _ := p.(map[string]any)
			if jstr(port, "device_owner") != "network:dhcp" {
				_, _ = c.call("DELETE", "/ports/"+esc(jstr(port, "id")), nil)
			}
		}
	}
	deadline := time.Now().Add(neutronRetryFor)
	for {
		d, err := c.call("DELETE", "/networks/"+esc(id), nil)
		if err != nil {
			return err
		}
		if d.status == 204 || d.status == 404 {
			return nil
		}
		if time.Now().After(deadline) {
			return fmt.Errorf("network %s could not be deleted: HTTP %d%s", r.Name, d.status, neutronReason(d))
		}
		time.Sleep(neutronRetryEvery)
	}
}

func (c *neutronClient) findGroup(name, project string) (string, map[string]any, error) {
	pid, err := c.projectID(project)
	if err != nil {
		return "", nil, err
	}
	sg, err := c.first(fmt.Sprintf("/security-groups?name=%s&project_id=%s", esc(name), esc(pid)), "security_groups", "security group")
	return pid, sg, err
}

// missingRules are the wanted rules the group does not have (ingress, by
// protocol and first port), as protocol:port with the port empty for none.
func missingRules(sg map[string]any, rules []*pb.SecurityGroupRule) []*pb.SecurityGroupRule {
	type key struct {
		protocol string
		port     int64
	}
	have := map[key]bool{}
	list, _ := sg["security_group_rules"].([]any)
	for _, x := range list {
		r, _ := x.(map[string]any)
		if jstr(r, "direction") != "ingress" {
			continue
		}
		have[key{jstr(r, "protocol"), jint(r, "port_range_min")}] = true
	}
	var out []*pb.SecurityGroupRule
	for _, r := range rules {
		want := int64(r.Port)
		if r.Port == 0 {
			want = -1 // jint reads a missing or null port as -1
		}
		if !have[key{r.Protocol, want}] {
			out = append(out, r)
		}
	}
	return out
}

func ruleText(r *pb.SecurityGroupRule) string {
	if r.Port == 0 {
		return r.Protocol + ":"
	}
	return r.Protocol + ":" + strconv.Itoa(int(r.Port))
}

func ensureSecurityGroup(e *pb.EnsureOpenstackSecurityGroup) error {
	c, err := loginNeutron(e.Keystone)
	if err != nil {
		return err
	}
	pid, sg, err := c.findGroup(e.Name, e.Project)
	if err != nil {
		return err
	}
	if sg == nil {
		r, err := c.call("POST", "/security-groups", map[string]any{"security_group": map[string]any{
			"name": e.Name, "description": e.Description, "project_id": pid}})
		if err != nil {
			return err
		}
		if r.status != 200 && r.status != 201 {
			return fmt.Errorf("creating security group %s failed: HTTP %d%s", e.Name, r.status, neutronReason(r))
		}
		sg, _ = r.body["security_group"].(map[string]any)
	}
	for _, rule := range missingRules(sg, e.Rules) {
		body := map[string]any{
			"security_group_id": jstr(sg, "id"), "direction": "ingress", "ethertype": "IPv4",
			"protocol": rule.Protocol, "remote_ip_prefix": "0.0.0.0/0",
		}
		if rule.Port != 0 {
			body["port_range_min"] = rule.Port
			body["port_range_max"] = rule.Port
		}
		r, err := c.call("POST", "/security-group-rules", map[string]any{"security_group_rule": body})
		if err != nil {
			return err
		}
		if r.status != 200 && r.status != 201 {
			return fmt.Errorf("creating a rule in %s failed: HTTP %d%s", e.Name, r.status, neutronReason(r))
		}
	}
	return nil
}

func removeSecurityGroup(r *pb.RemoveOpenstackSecurityGroup) error {
	c, err := loginNeutron(r.Keystone)
	if err != nil {
		return err
	}
	_, sg, err := c.findGroup(r.Name, r.Project)
	if err != nil || sg == nil {
		return err
	}
	d, err := c.call("DELETE", "/security-groups/"+esc(jstr(sg, "id")), nil)
	if err != nil {
		return err
	}
	if d.status != 204 && d.status != 404 {
		return fmt.Errorf("deleting security group %s failed: HTTP %d%s", r.Name, d.status, neutronReason(d))
	}
	return nil
}

// observeOpenstackNetwork tells whether the network exists and is as wanted. A
// cloud that cannot be reached, or that refuses the login, is "no" to both,
// with the reason.
func observeOpenstackNetwork(target string, args map[string]string) (map[string]string, error) {
	k := keystoneAccessFromArgs(target, args)
	if err := validateKeystoneAccess(k); err != nil {
		return nil, err
	}
	if err := validateNetworkSpec(args["name"], args["project"], args["flat"], nil); err != nil {
		return nil, err
	}
	cidr := args["subnet_cidr"]
	if cidr != "" {
		if err := needIPv4Text("a CIDR", cidr); err != nil {
			return nil, err
		}
	}
	no := func(err error) (map[string]string, error) {
		why := scrubKeystone(err, []string{k.AdminPassword}).Error()
		return map[string]string{"exists": "no", "matches": "no", "why": why}, nil
	}
	c, err := loginNeutron(k)
	if err != nil {
		return no(err)
	}
	_, net, err := c.findNetwork(args["name"], args["project"])
	if err != nil {
		return no(err)
	}
	if net == nil {
		return map[string]string{"exists": "no", "matches": "no"}, nil
	}
	bad, err := c.networkProblems(net, args["name"], args["flat"], args["shared"] == "true", args["external"] == "true", cidr)
	if err != nil {
		return no(err)
	}
	if len(bad) > 0 {
		return map[string]string{"exists": "yes", "matches": "no", "why": strings.Join(bad, "; ")}, nil
	}
	return map[string]string{"exists": "yes", "matches": "yes"}, nil
}

func rulesFromArg(text string) ([]*pb.SecurityGroupRule, error) {
	var out []*pb.SecurityGroupRule
	for _, item := range splitList(text) {
		proto, port, _ := strings.Cut(item, ":")
		rule := &pb.SecurityGroupRule{Protocol: proto}
		if port != "" {
			n, err := strconv.Atoi(port)
			if err != nil {
				return nil, fmt.Errorf("not a port: %q", port)
			}
			rule.Port = int32(n)
		}
		out = append(out, rule)
	}
	return out, validateRules(out)
}

// observeOpenstackSecurityGroup tells whether the group exists with every rule.
func observeOpenstackSecurityGroup(target string, args map[string]string) (map[string]string, error) {
	k := keystoneAccessFromArgs(target, args)
	if err := validateKeystoneAccess(k); err != nil {
		return nil, err
	}
	rules, err := rulesFromArg(args["rules"])
	if err != nil {
		return nil, err
	}
	if err := validateSecurityGroupSpec(args["name"], args["project"], rules); err != nil {
		return nil, err
	}
	no := func(err error) (map[string]string, error) {
		why := scrubKeystone(err, []string{k.AdminPassword}).Error()
		return map[string]string{"exists": "no", "matches": "no", "why": why}, nil
	}
	c, err := loginNeutron(k)
	if err != nil {
		return no(err)
	}
	_, sg, err := c.findGroup(args["name"], args["project"])
	if err != nil {
		return no(err)
	}
	if sg == nil {
		return map[string]string{"exists": "no", "matches": "no"}, nil
	}
	if bad := missingRules(sg, rules); len(bad) > 0 {
		var texts []string
		for _, r := range bad {
			texts = append(texts, ruleText(r))
		}
		return map[string]string{"exists": "yes", "matches": "no", "why": "lacks the rules " + strings.Join(texts, ", ")}, nil
	}
	return map[string]string{"exists": "yes", "matches": "yes"}, nil
}
