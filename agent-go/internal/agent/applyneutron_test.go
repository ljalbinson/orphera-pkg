// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"fmt"
	"net/http"
	"strings"
	"testing"
	"time"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
)

// fakeNeutron is the parts of Neutron's API the agent uses: networks, their
// subnets and ports, and security groups with their rules.
type fakeNeutron struct {
	nets     map[string]map[string]any
	subnets  map[string]map[string]any
	ports    map[string]map[string]any
	groups   map[string]map[string]any
	next     int
	busy     int  // answers to a network delete that say it is still in use
	groupUse bool // a group delete is refused as in use
}

func newFakeNeutron() fakeNeutron {
	return fakeNeutron{
		nets:    map[string]map[string]any{},
		subnets: map[string]map[string]any{},
		ports:   map[string]map[string]any{},
		groups:  map[string]map[string]any{},
	}
}

func (n *fakeNeutron) id(prefix string) string {
	n.next++
	return fmt.Sprintf("%s-%d", prefix, n.next)
}

func (c *fakeCloud) projects(w http.ResponseWriter, r *http.Request) {
	name := r.URL.Query().Get("name")
	if name != "admin" && name != "service" {
		c.reply(w, 200, map[string]any{"projects": []any{}})
		return
	}
	c.reply(w, 200, map[string]any{"projects": []any{map[string]any{"id": "pid-" + name, "name": name}}})
}

func (c *fakeCloud) serveNeutron(w http.ResponseWriter, r *http.Request, body map[string]any) {
	n := &c.neutron
	q := r.URL.Query()
	parts := strings.Split(strings.Trim(strings.TrimPrefix(r.URL.Path, "/neutron/v2.0"), "/"), "/")
	switch {
	case r.Method == "GET" && parts[0] == "networks":
		var out []any
		for _, net := range n.nets {
			if jget(net, "name") == q.Get("name") && jget(net, "project_id") == q.Get("project_id") {
				out = append(out, net)
			}
		}
		c.reply(w, 200, map[string]any{"networks": out})
	case r.Method == "POST" && parts[0] == "networks":
		c.writes = append(c.writes, "POST /networks")
		doc := jsub(body, "network")
		id := n.id("net")
		doc["id"] = id
		if doc["provider:network_type"] == nil {
			doc["provider:network_type"] = "vxlan"
		}
		n.nets[id] = doc
		c.reply(w, 201, map[string]any{"network": doc})
	case r.Method == "PUT" && parts[0] == "networks" && len(parts) == 2:
		c.writes = append(c.writes, "PUT /networks")
		net, ok := n.nets[parts[1]]
		if !ok {
			c.reply(w, 404, nil)
			return
		}
		for k, v := range jsub(body, "network") {
			net[k] = v
		}
		c.reply(w, 200, map[string]any{"network": net})
	case r.Method == "DELETE" && parts[0] == "networks" && len(parts) == 2:
		c.writes = append(c.writes, "DELETE /networks")
		if _, ok := n.nets[parts[1]]; !ok {
			c.reply(w, 404, nil)
			return
		}
		held := false
		for _, p := range n.ports {
			if jget(p, "network_id") == parts[1] && jget(p, "device_owner") != "network:dhcp" {
				held = true
			}
		}
		if n.busy > 0 || held {
			if n.busy > 0 {
				n.busy--
			}
			c.reply(w, 409, map[string]any{"NeutronError": map[string]any{"message": "Unable to complete operation on network: there are ports in use."}})
			return
		}
		delete(n.nets, parts[1])
		c.reply(w, 204, nil)
	case r.Method == "GET" && parts[0] == "subnets":
		var out []any
		for _, s := range n.subnets {
			if jget(s, "network_id") == q.Get("network_id") {
				out = append(out, s)
			}
		}
		c.reply(w, 200, map[string]any{"subnets": out})
	case r.Method == "POST" && parts[0] == "subnets":
		c.writes = append(c.writes, "POST /subnets")
		doc := jsub(body, "subnet")
		id := n.id("sub")
		doc["id"] = id
		n.subnets[id] = doc
		c.reply(w, 201, map[string]any{"subnet": doc})
	case r.Method == "GET" && parts[0] == "ports":
		var out []any
		for _, p := range n.ports {
			if jget(p, "network_id") == q.Get("network_id") {
				out = append(out, p)
			}
		}
		c.reply(w, 200, map[string]any{"ports": out})
	case r.Method == "DELETE" && parts[0] == "ports" && len(parts) == 2:
		c.writes = append(c.writes, "DELETE /ports/"+parts[1])
		delete(n.ports, parts[1])
		c.reply(w, 204, nil)
	case r.Method == "GET" && parts[0] == "security-groups":
		var out []any
		for _, g := range n.groups {
			if jget(g, "name") == q.Get("name") && jget(g, "project_id") == q.Get("project_id") {
				out = append(out, g)
			}
		}
		c.reply(w, 200, map[string]any{"security_groups": out})
	case r.Method == "POST" && parts[0] == "security-groups":
		c.writes = append(c.writes, "POST /security-groups")
		doc := jsub(body, "security_group")
		doc["id"] = n.id("sg")
		doc["security_group_rules"] = []any{
			// Neutron gives a new group its egress rules.
			map[string]any{"direction": "egress", "protocol": nil, "port_range_min": nil},
		}
		n.groups[jget(doc, "id")] = doc
		c.reply(w, 201, map[string]any{"security_group": doc})
	case r.Method == "DELETE" && parts[0] == "security-groups" && len(parts) == 2:
		c.writes = append(c.writes, "DELETE /security-groups")
		if n.groupUse {
			c.reply(w, 409, map[string]any{"NeutronError": map[string]any{"message": "Security Group is still in use."}})
			return
		}
		delete(n.groups, parts[1])
		c.reply(w, 204, nil)
	case r.Method == "POST" && parts[0] == "security-group-rules":
		rule := jsub(body, "security_group_rule")
		c.writes = append(c.writes, fmt.Sprintf("POST /security-group-rules %v %v", rule["protocol"], rule["port_range_min"]))
		g, ok := n.groups[jget(rule, "security_group_id")]
		if !ok {
			c.reply(w, 404, nil)
			return
		}
		g["security_group_rules"] = append(g["security_group_rules"].([]any), rule)
		c.reply(w, 201, map[string]any{"security_group_rule": rule})
	default:
		c.reply(w, 404, nil)
	}
}

func fastRetries(t *testing.T) {
	t.Helper()
	every, forTime := neutronRetryEvery, neutronRetryFor
	neutronRetryEvery, neutronRetryFor = time.Millisecond, 200*time.Millisecond
	t.Cleanup(func() { neutronRetryEvery, neutronRetryFor = every, forTime })
}

func networkSpec(url string) *pb.EnsureOpenstackNetwork {
	return &pb.EnsureOpenstackNetwork{
		Keystone: osAccess(url), Name: "provider", Project: "admin", Flat: "provider", Shared: true, External: true,
		Subnet: &pb.OpenstackSubnet{Name: "provider", Cidr: "10.10.6.0/24", Gateway: "10.10.6.1", PoolStart: "10.10.6.200", PoolEnd: "10.10.6.220", Dhcp: true},
	}
}

func ensureNetworkAction(e *pb.EnsureOpenstackNetwork) *pb.OpenstackAction {
	return &pb.OpenstackAction{Action: &pb.OpenstackAction_EnsureNetwork{EnsureNetwork: e}}
}

func removeNetworkAction(url, name, project string) *pb.OpenstackAction {
	return &pb.OpenstackAction{Action: &pb.OpenstackAction_RemoveNetwork{RemoveNetwork: &pb.RemoveOpenstackNetwork{Keystone: osAccess(url), Name: name, Project: project}}}
}

func networkArgs(e *pb.EnsureOpenstackNetwork) map[string]string {
	cidr := ""
	if e.Subnet != nil {
		cidr = e.Subnet.Cidr
	}
	return map[string]string{
		"ca": e.Keystone.Ca, "admin_password": e.Keystone.AdminPassword, "name": e.Name, "project": e.Project,
		"flat": e.Flat, "shared": fmt.Sprint(e.Shared), "external": fmt.Sprint(e.External), "subnet_cidr": cidr,
	}
}

func observeKind(t *testing.T, kind, url string, args map[string]string) map[string]string {
	t.Helper()
	v, err := observeOne(&pb.Observation{Kind: kind, Target: url, Args: args})
	if err != nil {
		t.Fatal(err)
	}
	return v
}

func TestApplyOpenstackNetwork(t *testing.T) {
	cloud, url := startCloud(t)
	e := networkSpec(url)
	args := networkArgs(e)
	if v := observeKind(t, "openstack_network", url, args); v["exists"] != "no" || v["matches"] != "no" {
		t.Errorf("before: %v", v)
	}
	if r := applyOpenstack(t, ensureNetworkAction(e)); r.Error != "" || r.Completed != 1 {
		t.Fatalf("%+v", r)
	}
	if len(cloud.neutron.nets) != 1 || len(cloud.neutron.subnets) != 1 {
		t.Fatalf("%v %v", cloud.neutron.nets, cloud.neutron.subnets)
	}
	for _, net := range cloud.neutron.nets {
		if jget(net, "provider:network_type") != "flat" || jget(net, "provider:physical_network") != "provider" ||
			net["shared"] != true || net["router:external"] != true || jget(net, "project_id") != "pid-admin" {
			t.Errorf("network %v", net)
		}
	}
	for _, sub := range cloud.neutron.subnets {
		pools, _ := sub["allocation_pools"].([]any)
		if jget(sub, "cidr") != "10.10.6.0/24" || jget(sub, "gateway_ip") != "10.10.6.1" || len(pools) != 1 || sub["enable_dhcp"] != true {
			t.Errorf("subnet %v", sub)
		}
	}
	if v := observeKind(t, "openstack_network", url, args); v["exists"] != "yes" || v["matches"] != "yes" {
		t.Errorf("after: %v", v)
	}
	writes := len(cloud.writes)
	if r := applyOpenstack(t, ensureNetworkAction(e)); r.Error != "" || len(cloud.writes) != writes {
		t.Errorf("a second run changes nothing: %+v %v", r, cloud.writes)
	}
	// another flag is put right in place
	private := networkSpec(url)
	private.Shared = false
	pargs := networkArgs(private)
	if v := observeKind(t, "openstack_network", url, pargs); v["exists"] != "yes" || v["matches"] != "no" || !strings.Contains(v["why"], "shared") {
		t.Errorf("shared differs: %v", v)
	}
	if r := applyOpenstack(t, ensureNetworkAction(private)); r.Error != "" || cloud.written("PUT /networks") != 1 || cloud.written("POST /networks") != 1 {
		t.Errorf("%+v %v", r, cloud.writes)
	}
	// another CIDR is an error, and so is a network that is not flat on the physical network
	other := networkSpec(url)
	other.Subnet.Cidr = "10.10.7.0/24"
	if r := applyOpenstack(t, ensureNetworkAction(other)); !strings.Contains(r.Error, "has the subnet 10.10.6.0/24, not 10.10.7.0/24") {
		t.Errorf("%+v", r)
	}
	if v := observeKind(t, "openstack_network", url, networkArgs(other)); v["matches"] != "no" || !strings.Contains(v["why"], "subnet") {
		t.Errorf("%v", v)
	}
	elsewhere := networkSpec(url)
	elsewhere.Flat = "other"
	if r := applyOpenstack(t, ensureNetworkAction(elsewhere)); !strings.Contains(r.Error, "not flat on other") {
		t.Errorf("%+v", r)
	}
}

func TestApplyOpenstackNetworkWithoutGatewayOrPool(t *testing.T) {
	cloud, url := startCloud(t)
	e := networkSpec(url)
	e.Flat = ""
	e.Subnet = &pb.OpenstackSubnet{Name: "s", Cidr: "192.168.0.0/24", Dhcp: false}
	if r := applyOpenstack(t, ensureNetworkAction(e)); r.Error != "" {
		t.Fatalf("%+v", r)
	}
	for _, sub := range cloud.neutron.subnets {
		if sub["gateway_ip"] != nil || sub["allocation_pools"] != nil || sub["enable_dhcp"] != false {
			t.Errorf("subnet %v", sub)
		}
	}
	// no subnet wanted: none is made, and the read does not look for one
	bare := networkSpec(url)
	bare.Name, bare.Subnet = "bare", nil
	if r := applyOpenstack(t, ensureNetworkAction(bare)); r.Error != "" || len(cloud.neutron.subnets) != 1 {
		t.Errorf("%+v %v", r, cloud.neutron.subnets)
	}
	if v := observeKind(t, "openstack_network", url, networkArgs(bare)); v["matches"] != "yes" {
		t.Errorf("%v", v)
	}
}

func TestApplyOpenstackRemoveNetwork(t *testing.T) {
	fastRetries(t)
	cloud, url := startCloud(t)
	e := networkSpec(url)
	if r := applyOpenstack(t, ensureNetworkAction(e)); r.Error != "" {
		t.Fatalf("%+v", r)
	}
	var id string
	for k := range cloud.neutron.nets {
		id = k
	}
	cloud.neutron.ports["p-dhcp"] = map[string]any{"id": "p-dhcp", "network_id": id, "device_owner": "network:dhcp"}
	cloud.neutron.ports["p-vm"] = map[string]any{"id": "p-vm", "network_id": id, "device_owner": "compute:nova"}
	cloud.neutron.busy = 2
	if r := applyOpenstack(t, removeNetworkAction(url, "provider", "admin")); r.Error != "" || len(cloud.neutron.nets) != 0 {
		t.Fatalf("%+v %v", r, cloud.neutron.nets)
	}
	if _, ok := cloud.neutron.ports["p-vm"]; ok {
		t.Error("the other ports are deleted first")
	}
	if _, ok := cloud.neutron.ports["p-dhcp"]; !ok {
		t.Error("the DHCP port is left to Neutron")
	}
	if cloud.written("DELETE /networks") != 3 {
		t.Errorf("retried while busy: %v", cloud.writes)
	}
	before := len(cloud.writes)
	if r := applyOpenstack(t, removeNetworkAction(url, "provider", "admin")); r.Error != "" || len(cloud.writes) != before {
		t.Errorf("removing what is not there does nothing: %+v", r)
	}
	// a network Neutron never lets go of fails after the wait
	if r := applyOpenstack(t, ensureNetworkAction(e)); r.Error != "" {
		t.Fatalf("%+v", r)
	}
	cloud.neutron.busy = 1 << 20
	if r := applyOpenstack(t, removeNetworkAction(url, "provider", "admin")); !strings.Contains(r.Error, "could not be deleted: HTTP 409") ||
		!strings.Contains(r.Error, "ports in use") {
		t.Errorf("%+v", r)
	}
}

func groupSpec(url string) *pb.EnsureOpenstackSecurityGroup {
	return &pb.EnsureOpenstackSecurityGroup{
		Keystone: osAccess(url), Name: "lb-mgmt", Project: "service", Description: "amphora management",
		Rules: []*pb.SecurityGroupRule{{Protocol: "tcp", Port: 9443}, {Protocol: "icmp"}},
	}
}

func ensureGroupAction(e *pb.EnsureOpenstackSecurityGroup) *pb.OpenstackAction {
	return &pb.OpenstackAction{Action: &pb.OpenstackAction_EnsureSecurityGroup{EnsureSecurityGroup: e}}
}

func removeGroupAction(url, name, project string) *pb.OpenstackAction {
	return &pb.OpenstackAction{Action: &pb.OpenstackAction_RemoveSecurityGroup{RemoveSecurityGroup: &pb.RemoveOpenstackSecurityGroup{Keystone: osAccess(url), Name: name, Project: project}}}
}

func groupArgs(e *pb.EnsureOpenstackSecurityGroup) map[string]string {
	var rules []string
	for _, r := range e.Rules {
		rules = append(rules, ruleText(r))
	}
	return map[string]string{
		"ca": e.Keystone.Ca, "admin_password": e.Keystone.AdminPassword, "name": e.Name, "project": e.Project,
		"rules": strings.Join(rules, ","),
	}
}

func TestApplyOpenstackSecurityGroup(t *testing.T) {
	cloud, url := startCloud(t)
	e := groupSpec(url)
	args := groupArgs(e)
	if v := observeKind(t, "openstack_security_group", url, args); v["exists"] != "no" || v["matches"] != "no" {
		t.Errorf("before: %v", v)
	}
	if r := applyOpenstack(t, ensureGroupAction(e)); r.Error != "" || r.Completed != 1 {
		t.Fatalf("%+v", r)
	}
	if len(cloud.neutron.groups) != 1 || cloud.written("POST /security-group-rules") != 2 {
		t.Fatalf("%v", cloud.writes)
	}
	for _, g := range cloud.neutron.groups {
		if jget(g, "project_id") != "pid-service" || jget(g, "description") != "amphora management" {
			t.Errorf("group %v", g)
		}
	}
	if v := observeKind(t, "openstack_security_group", url, args); v["exists"] != "yes" || v["matches"] != "yes" {
		t.Errorf("after: %v", v)
	}
	writes := len(cloud.writes)
	if r := applyOpenstack(t, ensureGroupAction(e)); r.Error != "" || len(cloud.writes) != writes {
		t.Errorf("a second run changes nothing: %+v %v", r, cloud.writes)
	}
	// only the missing rule is added
	more := groupSpec(url)
	more.Rules = append(more.Rules, &pb.SecurityGroupRule{Protocol: "udp", Port: 5555})
	margs := groupArgs(more)
	if v := observeKind(t, "openstack_security_group", url, margs); v["exists"] != "yes" || v["matches"] != "no" || !strings.Contains(v["why"], "udp:5555") {
		t.Errorf("a rule is missing: %v", v)
	}
	if r := applyOpenstack(t, ensureGroupAction(more)); r.Error != "" || cloud.written("POST /security-group-rules") != 3 ||
		cloud.written("POST /security-groups") != 1 {
		t.Errorf("%+v %v", r, cloud.writes)
	}
	// removed, once
	if r := applyOpenstack(t, removeGroupAction(url, "lb-mgmt", "service")); r.Error != "" || len(cloud.neutron.groups) != 0 {
		t.Errorf("%+v", r)
	}
	before := len(cloud.writes)
	if r := applyOpenstack(t, removeGroupAction(url, "lb-mgmt", "service")); r.Error != "" || len(cloud.writes) != before {
		t.Errorf("removing what is not there does nothing: %+v", r)
	}
	// a group still in use is an error that says why
	if r := applyOpenstack(t, ensureGroupAction(e)); r.Error != "" {
		t.Fatalf("%+v", r)
	}
	cloud.neutron.groupUse = true
	if r := applyOpenstack(t, removeGroupAction(url, "lb-mgmt", "service")); !strings.Contains(r.Error, "HTTP 409") || !strings.Contains(r.Error, "still in use") {
		t.Errorf("%+v", r)
	}
}

func TestOpenstackNeutronUnreachable(t *testing.T) {
	s := newClosedURL()
	for kind, args := range map[string]map[string]string{
		"openstack_network":        {"admin_password": "adminpw", "name": "n", "project": "admin", "shared": "false", "external": "false"},
		"openstack_security_group": {"admin_password": "adminpw", "name": "g", "project": "admin", "rules": "tcp:22"},
	} {
		if v := observeKind(t, kind, s, args); v["exists"] != "no" || v["matches"] != "no" || v["why"] == "" {
			t.Errorf("%s: %v", kind, v)
		}
	}
}

func TestOpenstackNeutronHidesPasswords(t *testing.T) {
	_, url := startCloud(t)
	e := networkSpec(url)
	e.Keystone.AdminPassword = "wrong-admin-secret"
	r := applyOpenstack(t, ensureNetworkAction(e))
	if !strings.Contains(r.Error, "ensure network provider") || strings.Contains(r.Error, "wrong-admin-secret") || r.Completed != 0 {
		t.Errorf("%+v", r)
	}
	args := networkArgs(e)
	if v := observeKind(t, "openstack_network", url, args); v["exists"] != "no" || strings.Contains(v["why"], "wrong-admin-secret") {
		t.Errorf("%v", v)
	}
}

func TestApplyOpenstackNeutronRefusals(t *testing.T) {
	_, url := startCloud(t)
	badCidr := networkSpec(url)
	badCidr.Subnet.Cidr = "10.0.0.0/24; rm"
	badGateway := networkSpec(url)
	badGateway.Subnet.Gateway = "gw"
	halfPool := networkSpec(url)
	halfPool.Subnet.PoolEnd = ""
	badName := networkSpec(url)
	badName.Name = "a b"
	badFlat := networkSpec(url)
	badFlat.Flat = "x/y"
	noProject := networkSpec(url)
	noProject.Project = ""
	badProto := groupSpec(url)
	badProto.Rules = []*pb.SecurityGroupRule{{Protocol: "gre", Port: 1}}
	badPort := groupSpec(url)
	badPort.Rules = []*pb.SecurityGroupRule{{Protocol: "tcp", Port: 70000}}
	badGroup := groupSpec(url)
	badGroup.Name = "a;b"
	cases := map[string]*pb.OpenstackAction{
		"cidr":     ensureNetworkAction(badCidr),
		"gateway":  ensureNetworkAction(badGateway),
		"pool":     ensureNetworkAction(halfPool),
		"name":     ensureNetworkAction(badName),
		"flat":     ensureNetworkAction(badFlat),
		"project":  ensureNetworkAction(noProject),
		"protocol": ensureGroupAction(badProto),
		"port":     ensureGroupAction(badPort),
		"group":    ensureGroupAction(badGroup),
		"remove":   removeNetworkAction(url, "a b", "admin"),
		"rm group": removeGroupAction(url, "g", "a b"),
	}
	for what, a := range cases {
		if r := applyOpenstack(t, a); r.Error == "" || r.Completed != 0 {
			t.Errorf("%s was accepted: %+v", what, r)
		}
	}
	args := networkArgs(networkSpec(url))
	args["subnet_cidr"] = "x"
	if _, err := observeOne(&pb.Observation{Kind: "openstack_network", Target: url, Args: args}); err == nil {
		t.Error("a CIDR that is not one is refused when read")
	}
	gargs := groupArgs(groupSpec(url))
	gargs["rules"] = "tcp:ssh"
	if _, err := observeOne(&pb.Observation{Kind: "openstack_security_group", Target: url, Args: gargs}); err == nil {
		t.Error("a port that is not a number is refused when read")
	}
}
