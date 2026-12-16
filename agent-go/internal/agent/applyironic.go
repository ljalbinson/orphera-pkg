// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
)

// ApplyIronic changes the nodes of a standalone Ironic (docs/IRONIC-DESIGN.md)
// through Ironic's REST API with HTTP basic authentication, on the Ironic host:
// the steps the orchestrator decided (IronicPlan), in order. Each change of
// provision state is waited for before the next step; the first step that
// fails stops the call, saying why with Ironic's last_error. It is its own
// policy operation, `apply-ironic`, since the request carries Ironic's password
// and the IPMI passwords, and a deploy writes a disk.
func (s *Service) ApplyIronic(ctx context.Context, req *pb.ApplyIronicRequest) (*pb.ApplyReply, error) {
	reply := &pb.ApplyReply{}
	c, err := newIronicClient(req.GetAccess())
	if err != nil {
		reply.Error = validUTF8(err.Error())
		return reply, nil
	}
	wait := time.Duration(req.GetTimeoutSeconds()) * time.Second
	if wait <= 0 {
		wait = ironicDefaultWait
	}
	secrets := []string{req.GetAccess().GetPassword()}
	for _, a := range req.GetActions() {
		secrets = append(secrets, ironicActionSecrets(a)...)
	}
	for i, a := range req.GetActions() {
		if err := c.apply(ctx, a, wait); err != nil {
			reply.Error = validUTF8(fmt.Sprintf("%s: %s", describeIronicAction(a), scrubKeystone(err, secrets).Error()))
			return reply, nil
		}
		reply.Completed = int32(i + 1)
	}
	return reply, nil
}

var (
	// How often a node is looked at while a change of state is waited for, and
	// how often a locked node's removal is tried again. Tests shorten them.
	ironicPollEvery   = 5 * time.Second
	ironicDeleteTries = 36

	ironicDefaultWait = 30 * time.Minute
	ironicTimeout     = 60 * time.Second

	ironicNameRe = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,62}$`)
	ironicMacRe  = regexp.MustCompile(`^[0-9a-fA-F]{2}(:[0-9a-fA-F]{2}){5}$`)
	ironicShaRe  = regexp.MustCompile(`^[0-9a-fA-F]{64}$`)
)

func describeIronicAction(a *pb.IronicAction) string {
	switch x := a.GetAction().(type) {
	case *pb.IronicAction_Create:
		return "enroll " + x.Create.GetNode().GetName()
	case *pb.IronicAction_AddPort:
		return "add the port " + x.AddPort.GetMac() + " to " + x.AddPort.GetNode()
	case *pb.IronicAction_SetBmc:
		return "set the IPMI settings of " + x.SetBmc.GetNode().GetName()
	case *pb.IronicAction_ClearMaintenance:
		return "take " + x.ClearMaintenance.GetNode() + " out of maintenance"
	case *pb.IronicAction_Manage:
		return "manage " + x.Manage.GetNode()
	case *pb.IronicAction_Provide:
		return "provide " + x.Provide.GetNode()
	case *pb.IronicAction_Deploy:
		return "deploy " + x.Deploy.GetNode()
	case *pb.IronicAction_Undeploy:
		return "undeploy " + x.Undeploy.GetNode()
	case *pb.IronicAction_Delete:
		return "remove " + x.Delete.GetNode()
	}
	return "unknown action"
}

func ironicActionSecrets(a *pb.IronicAction) []string {
	switch x := a.GetAction().(type) {
	case *pb.IronicAction_Create:
		return []string{x.Create.GetNode().GetIpmiPassword()}
	case *pb.IronicAction_SetBmc:
		return []string{x.SetBmc.GetNode().GetIpmiPassword()}
	}
	return nil
}

// ironicClient talks to Ironic's v1 API.
type ironicClient struct {
	base     string
	user     string
	password string
	client   *http.Client
}

func newIronicClient(a *pb.IronicAccess) (*ironicClient, error) {
	if a == nil {
		return nil, fmt.Errorf("no access to Ironic given")
	}
	u, err := url.Parse(a.GetUrl())
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" || u.User != nil ||
		u.RawQuery != "" || u.Fragment != "" || !printableASCII(a.GetUrl()) {
		return nil, fmt.Errorf("Ironic's URL must be a plain http(s) URL: '%s'", a.GetUrl())
	}
	if a.GetUser() == "" || !printableASCII(a.GetUser()) || strings.Contains(a.GetUser(), ":") {
		return nil, fmt.Errorf("Ironic's user must be printable ASCII without ':'")
	}
	if a.GetPassword() == "" {
		return nil, fmt.Errorf("no password for Ironic given")
	}
	return &ironicClient{
		base:     strings.TrimRight(a.GetUrl(), "/"),
		user:     a.GetUser(),
		password: a.GetPassword(),
		client:   &http.Client{Transport: &http.Transport{Proxy: nil}, Timeout: ironicTimeout},
	}, nil
}

func printableASCII(s string) bool {
	for i := 0; i < len(s); i++ {
		if s[i] < ' ' || s[i] > '~' {
			return false
		}
	}
	return true
}

// call sends one request; the answer's body is read up to 4 MiB.
func (c *ironicClient) call(method, path string, body any) (int, []byte, error) {
	var rd io.Reader
	if body != nil {
		b, err := json.Marshal(body)
		if err != nil {
			return 0, nil, err
		}
		rd = bytes.NewReader(b)
	}
	req, err := http.NewRequest(method, c.base+path, rd)
	if err != nil {
		return 0, nil, err
	}
	req.SetBasicAuth(c.user, c.password)
	req.Header.Set("X-OpenStack-Ironic-API-Version", "latest")
	req.Header.Set("Accept", "application/json")
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	resp, err := c.client.Do(req)
	if err != nil {
		return 0, nil, fmt.Errorf("Ironic does not answer: %v", err)
	}
	defer resp.Body.Close()
	out, err := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	if err != nil {
		return resp.StatusCode, nil, err
	}
	return resp.StatusCode, out, nil
}

// ironicFault is the message of an error answer (`{"error_message": "..."}`,
// itself often JSON with a faultstring).
func ironicFault(code int, body []byte) error {
	msg := strings.TrimSpace(string(body))
	var e struct {
		ErrorMessage string `json:"error_message"`
	}
	if json.Unmarshal(body, &e) == nil && e.ErrorMessage != "" {
		msg = e.ErrorMessage
		var f struct {
			Faultstring string `json:"faultstring"`
		}
		if json.Unmarshal([]byte(e.ErrorMessage), &f) == nil && f.Faultstring != "" {
			msg = f.Faultstring
		}
	}
	if len(msg) > 400 {
		msg = msg[:400]
	}
	return fmt.Errorf("HTTP %d: %s", code, msg)
}

// ironicNode is what this agent reads of a node.
type ironicNode struct {
	UUID           string         `json:"uuid"`
	Name           string         `json:"name"`
	ProvisionState string         `json:"provision_state"`
	TargetState    *string        `json:"target_provision_state"`
	PowerState     *string        `json:"power_state"`
	Maintenance    bool           `json:"maintenance"`
	Fault          *string        `json:"fault"`
	LastError      *string        `json:"last_error"`
	DriverInfo     map[string]any `json:"driver_info"`
	InstanceInfo   map[string]any `json:"instance_info"`
	Properties     map[string]any `json:"properties"`
}

func str(p *string) string {
	if p == nil {
		return ""
	}
	return *p
}

func anyText(v any) string {
	switch t := v.(type) {
	case nil:
		return ""
	case string:
		return t
	case float64:
		return strconv.FormatFloat(t, 'f', -1, 64)
	default:
		return fmt.Sprint(t)
	}
}

// node reads a node by name; nil when Ironic has none of that name.
func (c *ironicClient) node(name string) (*ironicNode, error) {
	code, body, err := c.call("GET", "/v1/nodes/"+url.PathEscape(name), nil)
	if err != nil {
		return nil, err
	}
	if code == 404 {
		return nil, nil
	}
	if code != 200 {
		return nil, ironicFault(code, body)
	}
	var n ironicNode
	if err := json.Unmarshal(body, &n); err != nil {
		return nil, fmt.Errorf("Ironic's answer is not a node: %v", err)
	}
	return &n, nil
}

// macs are the addresses of a node's ports, lower case.
func (c *ironicClient) macs(uuid string) ([]string, error) {
	code, body, err := c.call("GET", "/v1/ports?node_uuid="+url.QueryEscape(uuid), nil)
	if err != nil {
		return nil, err
	}
	if code != 200 {
		return nil, ironicFault(code, body)
	}
	var r struct {
		Ports []struct {
			Address string `json:"address"`
		} `json:"ports"`
	}
	if err := json.Unmarshal(body, &r); err != nil {
		return nil, fmt.Errorf("Ironic's answer is not a list of ports: %v", err)
	}
	out := []string{}
	for _, p := range r.Ports {
		out = append(out, strings.ToLower(p.Address))
	}
	sort.Strings(out)
	return out, nil
}

// bootMode is the boot_mode of a node's capabilities ("boot_mode:uefi,...").
func bootMode(props map[string]any) string {
	for _, kv := range strings.Split(anyText(props["capabilities"]), ",") {
		if k, v, ok := strings.Cut(strings.TrimSpace(kv), ":"); ok && k == "boot_mode" {
			return v
		}
	}
	return ""
}

func validIronicName(what, name string) error {
	if !ironicNameRe.MatchString(name) {
		return fmt.Errorf("%s must be a plain node name: '%s'", what, name)
	}
	return nil
}

func validNodeSpec(n *pb.IronicNodeSpec) error {
	if n == nil {
		return fmt.Errorf("no node given")
	}
	if err := validIronicName("the node", n.GetName()); err != nil {
		return err
	}
	if n.GetIpmiAddress() == "" || !printableASCII(n.GetIpmiAddress()) || strings.ContainsAny(n.GetIpmiAddress(), " /") {
		return fmt.Errorf("the IPMI address must be a plain host name or address: '%s'", n.GetIpmiAddress())
	}
	if n.GetIpmiPort() < 1 || n.GetIpmiPort() > 65535 {
		return fmt.Errorf("the IPMI port must be 1-65535: %d", n.GetIpmiPort())
	}
	if n.GetIpmiUsername() == "" || !printableASCII(n.GetIpmiUsername()) {
		return fmt.Errorf("the IPMI user must be printable ASCII")
	}
	if n.GetIpmiPassword() == "" {
		return fmt.Errorf("no IPMI password given")
	}
	if n.GetBootMode() != "uefi" && n.GetBootMode() != "bios" {
		return fmt.Errorf("the boot mode must be uefi or bios: '%s'", n.GetBootMode())
	}
	return nil
}

func ironicDriverInfo(n *pb.IronicNodeSpec) map[string]any {
	return map[string]any{
		"ipmi_address":  n.GetIpmiAddress(),
		"ipmi_port":     n.GetIpmiPort(),
		"ipmi_username": n.GetIpmiUsername(),
		"ipmi_password": n.GetIpmiPassword(),
	}
}

func (c *ironicClient) apply(ctx context.Context, a *pb.IronicAction, wait time.Duration) error {
	switch x := a.GetAction().(type) {
	case *pb.IronicAction_Create:
		n := x.Create.GetNode()
		if err := validNodeSpec(n); err != nil {
			return err
		}
		code, body, err := c.call("POST", "/v1/nodes", map[string]any{
			"name":             n.GetName(),
			"driver":           "ipmi",
			"boot_interface":   "ipxe",
			"deploy_interface": "direct",
			"driver_info":      ironicDriverInfo(n),
			"properties":       map[string]any{"capabilities": "boot_mode:" + n.GetBootMode()},
		})
		if err != nil {
			return err
		}
		if code != 201 {
			return ironicFault(code, body)
		}
		return nil
	case *pb.IronicAction_AddPort:
		p := x.AddPort
		if err := validIronicName("the node", p.GetNode()); err != nil {
			return err
		}
		if !ironicMacRe.MatchString(p.GetMac()) {
			return fmt.Errorf("not a MAC address: '%s'", p.GetMac())
		}
		n, err := c.node(p.GetNode())
		if err != nil {
			return err
		}
		if n == nil {
			return fmt.Errorf("Ironic has no node %s", p.GetNode())
		}
		code, body, err := c.call("POST", "/v1/ports", map[string]any{
			"node_uuid":   n.UUID,
			"address":     strings.ToLower(p.GetMac()),
			"pxe_enabled": true,
		})
		if err != nil {
			return err
		}
		if code != 201 {
			return ironicFault(code, body)
		}
		return nil
	case *pb.IronicAction_SetBmc:
		n := x.SetBmc.GetNode()
		if err := validNodeSpec(n); err != nil {
			return err
		}
		patch := []map[string]any{}
		for k, v := range ironicDriverInfo(n) {
			patch = append(patch, map[string]any{"op": "add", "path": "/driver_info/" + k, "value": v})
		}
		sort.Slice(patch, func(i, j int) bool { return patch[i]["path"].(string) < patch[j]["path"].(string) })
		patch = append(patch, map[string]any{
			"op": "add", "path": "/properties/capabilities", "value": "boot_mode:" + n.GetBootMode(),
		})
		return c.patch(n.GetName(), patch)
	case *pb.IronicAction_ClearMaintenance:
		name := x.ClearMaintenance.GetNode()
		if err := validIronicName("the node", name); err != nil {
			return err
		}
		code, body, err := c.call("DELETE", "/v1/nodes/"+url.PathEscape(name)+"/maintenance", nil)
		if err != nil {
			return err
		}
		if code != 202 {
			return ironicFault(code, body)
		}
		return nil
	case *pb.IronicAction_Manage:
		return c.provision(ctx, x.Manage.GetNode(), "manage", nil, "manageable", wait)
	case *pb.IronicAction_Provide:
		return c.provision(ctx, x.Provide.GetNode(), "provide", nil, "available", wait)
	case *pb.IronicAction_Undeploy:
		return c.provision(ctx, x.Undeploy.GetNode(), "deleted", nil, "available", wait)
	case *pb.IronicAction_Deploy:
		d := x.Deploy
		if err := validIronicName("the node", d.GetNode()); err != nil {
			return err
		}
		u, err := url.Parse(d.GetImageUrl())
		if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" || !printableASCII(d.GetImageUrl()) {
			return fmt.Errorf("the image must be a plain http(s) URL: '%s'", d.GetImageUrl())
		}
		if !ironicShaRe.MatchString(d.GetImageSha256()) {
			return fmt.Errorf("the image's sha256 must be 64 hex digits")
		}
		var drive map[string]any
		if err := json.Unmarshal([]byte(d.GetConfigdrive()), &drive); err != nil {
			return fmt.Errorf("the configdrive is not a JSON object: %v", err)
		}
		if err := c.patch(d.GetNode(), []map[string]any{{
			"op": "add", "path": "/instance_info", "value": map[string]any{
				"image_source":        d.GetImageUrl(),
				"image_os_hash_algo":  "sha256",
				"image_os_hash_value": strings.ToLower(d.GetImageSha256()),
			},
		}}); err != nil {
			return err
		}
		return c.provision(ctx, d.GetNode(), "active", drive, "active", wait)
	case *pb.IronicAction_Delete:
		return c.remove(ctx, x.Delete.GetNode())
	}
	return fmt.Errorf("an action this agent does not know")
}

func (c *ironicClient) patch(name string, ops []map[string]any) error {
	code, body, err := c.call("PATCH", "/v1/nodes/"+url.PathEscape(name), ops)
	if err != nil {
		return err
	}
	if code != 200 {
		return ironicFault(code, body)
	}
	return nil
}

// provision asks for a change of provision state and waits until the node is
// `want` and settled (no target), or failed: a state with "failed" in it, or
// `error`, or back where it was with a last_error (a refused manage).
func (c *ironicClient) provision(ctx context.Context, name, target string, configdrive map[string]any, want string, wait time.Duration) error {
	if err := validIronicName("the node", name); err != nil {
		return err
	}
	req := map[string]any{"target": target}
	if configdrive != nil {
		req["configdrive"] = configdrive
	}
	before, err := c.node(name)
	if err != nil {
		return err
	}
	if before == nil {
		return fmt.Errorf("Ironic has no node %s", name)
	}
	code, body, err := c.call("PUT", "/v1/nodes/"+url.PathEscape(name)+"/states/provision", req)
	if err != nil {
		return err
	}
	if code != 202 {
		return ironicFault(code, body)
	}
	deadline := time.Now().Add(wait)
	moved := false
	for {
		n, err := c.node(name)
		if err != nil {
			return err
		}
		if n == nil {
			return fmt.Errorf("the node is gone")
		}
		settled := str(n.TargetState) == ""
		if n.ProvisionState != before.ProvisionState || !settled {
			moved = true
		}
		if settled && n.ProvisionState == want && (moved || want != before.ProvisionState) {
			return nil
		}
		if settled && (strings.Contains(n.ProvisionState, "failed") || n.ProvisionState == "error") {
			return fmt.Errorf("%s: %s", n.ProvisionState, str(n.LastError))
		}
		// Back where it was with an error: refused (a manage whose IPMI call
		// failed). A refusal fast enough to show no busy state in between is
		// told by an error that is new.
		if settled && n.ProvisionState == before.ProvisionState && str(n.LastError) != "" &&
			(moved || str(n.LastError) != str(before.LastError)) {
			return fmt.Errorf("still %s: %s", n.ProvisionState, str(n.LastError))
		}
		if time.Now().After(deadline) {
			return fmt.Errorf("still %s (heading for %s) after %s", n.ProvisionState, str(n.TargetState), wait)
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(ironicPollEvery):
		}
	}
}

// remove puts the node in maintenance (so that the conductor stops reaching
// for its BMC) and removes it; a node still locked by the conductor is tried
// again.
func (c *ironicClient) remove(ctx context.Context, name string) error {
	if err := validIronicName("the node", name); err != nil {
		return err
	}
	code, body, err := c.call("PUT", "/v1/nodes/"+url.PathEscape(name)+"/maintenance",
		map[string]any{"reason": "removed by Orphera"})
	if err != nil {
		return err
	}
	if code == 404 {
		return nil
	}
	if code != 202 {
		return ironicFault(code, body)
	}
	var last error
	for i := 0; i < ironicDeleteTries; i++ {
		code, body, err = c.call("DELETE", "/v1/nodes/"+url.PathEscape(name), nil)
		if err != nil {
			return err
		}
		if code == 204 || code == 404 {
			return nil
		}
		last = ironicFault(code, body)
		if code != 409 {
			return last
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(ironicPollEvery):
		}
	}
	return fmt.Errorf("still locked after %d tries: %v", ironicDeleteTries, last)
}

func ironicAccessFromArgs(args map[string]string) *pb.IronicAccess {
	return &pb.IronicAccess{Url: args["url"], User: args["user"], Password: args["password"]}
}

// ironicReadError is the answer of a read that could not ask Ironic: the
// reason as the value `error` (an item error would not reach the operator).
func ironicReadError(err error, password string) map[string]string {
	return map[string]string{"error": validUTF8(scrubKeystone(err, []string{password}).Error())}
}

// observeIronicNode reads a node for the `ironic_node` kind. A request that
// is wrong (a name, the access) is an error of the item; Ironic not answering
// or refusing is the value `error`.
func observeIronicNode(name string, args map[string]string) (map[string]string, error) {
	if err := validIronicName("the node", name); err != nil {
		return nil, err
	}
	c, err := newIronicClient(ironicAccessFromArgs(args))
	if err != nil {
		return nil, err
	}
	n, err := c.node(name)
	if err != nil {
		return ironicReadError(err, args["password"]), nil
	}
	if n == nil {
		return map[string]string{"exists": "no"}, nil
	}
	macs, err := c.macs(n.UUID)
	if err != nil {
		return ironicReadError(err, args["password"]), nil
	}
	return map[string]string{
		"exists":                 "yes",
		"provision_state":        n.ProvisionState,
		"target_provision_state": str(n.TargetState),
		"power_state":            str(n.PowerState),
		"maintenance":            strconv.FormatBool(n.Maintenance),
		"fault":                  str(n.Fault),
		"last_error":             validUTF8(str(n.LastError)),
		"image_source":           anyText(n.InstanceInfo["image_source"]),
		"image_sha256":           strings.ToLower(anyText(n.InstanceInfo["image_os_hash_value"])),
		"macs":                   strings.Join(macs, ","),
		"ipmi_address":           anyText(n.DriverInfo["ipmi_address"]),
		"ipmi_port":              anyText(n.DriverInfo["ipmi_port"]),
		"ipmi_username":          anyText(n.DriverInfo["ipmi_username"]),
		"boot_mode":              bootMode(n.Properties),
	}, nil
}

// observeIronicOthers lists the nodes not in `keep` (comma separated) for the
// `ironic_others` kind.
func observeIronicOthers(keep string, args map[string]string) (map[string]string, error) {
	kept := map[string]bool{}
	for _, k := range strings.Split(keep, ",") {
		if k = strings.TrimSpace(k); k != "" {
			if err := validIronicName("a kept node", k); err != nil {
				return nil, err
			}
			kept[k] = true
		}
	}
	c, err := newIronicClient(ironicAccessFromArgs(args))
	if err != nil {
		return nil, err
	}
	code, body, err := c.call("GET", "/v1/nodes?fields=name,uuid,provision_state", nil)
	if err != nil {
		return ironicReadError(err, args["password"]), nil
	}
	if code != 200 {
		return ironicReadError(ironicFault(code, body), args["password"]), nil
	}
	var r struct {
		Nodes []struct {
			Name           *string `json:"name"`
			UUID           string  `json:"uuid"`
			ProvisionState string  `json:"provision_state"`
		} `json:"nodes"`
	}
	if err := json.Unmarshal(body, &r); err != nil {
		return nil, fmt.Errorf("Ironic's answer is not a list of nodes: %v", err)
	}
	others := []string{}
	for _, n := range r.Nodes {
		name := str(n.Name)
		if name == "" {
			name = n.UUID
		}
		if !kept[name] {
			others = append(others, name+":"+n.ProvisionState)
		}
	}
	sort.Strings(others)
	return map[string]string{"others": strings.Join(others, ",")}, nil
}
