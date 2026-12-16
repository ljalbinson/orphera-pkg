// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
)

// fakeIronic is an Ironic API in memory: nodes move to the state asked for
// one read after the request (through a busy state), as the real one does
// after some time.
type fakeIronic struct {
	mu          sync.Mutex
	nodes       map[string]*fakeNode
	ports       map[string]string // mac -> node uuid
	uuids       int
	failManage  bool   // manage goes back to enroll with an error
	lockedTimes int    // DELETE answers 409 this many times
	deleteTries int    // DELETEs seen
	echoInError string // a text the next refused request echoes back
	lastAPI     string // the X-OpenStack-Ironic-API-Version of the last request
}

type fakeNode struct {
	uuid, name, state, target, lastError, fault string
	maintenance                                 bool
	driverInfo, instanceInfo, properties        map[string]any
	pending                                     func() // the change the next read completes
	configdrive                                 map[string]any
}

const ironicUser, ironicPassword = "ironic", "api-secret"

func newFakeIronic() *fakeIronic {
	return &fakeIronic{nodes: map[string]*fakeNode{}, ports: map[string]string{}}
}

func (f *fakeIronic) view(n *fakeNode) map[string]any {
	opt := func(s string) any {
		if s == "" {
			return nil
		}
		return s
	}
	return map[string]any{
		"uuid": n.uuid, "name": n.name, "provision_state": n.state, "target_provision_state": opt(n.target),
		"power_state": "power off", "maintenance": n.maintenance, "fault": opt(n.fault),
		"last_error": opt(n.lastError), "driver_info": n.driverInfo, "instance_info": n.instanceInfo,
		"properties": n.properties,
	}
}

func (f *fakeIronic) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.lastAPI = r.Header.Get("X-OpenStack-Ironic-API-Version")
	answer := func(code int, v any) {
		w.WriteHeader(code)
		if v != nil {
			_ = json.NewEncoder(w).Encode(v)
		}
	}
	fault := func(code int, msg string) {
		inner, _ := json.Marshal(map[string]string{"faultstring": msg + f.echoInError})
		answer(code, map[string]string{"error_message": string(inner)})
	}
	if u, p, ok := r.BasicAuth(); !ok || u != ironicUser || p != ironicPassword {
		fault(401, "Unauthorized")
		return
	}
	var body any
	if r.Body != nil {
		b, _ := io.ReadAll(r.Body)
		if len(b) > 0 {
			_ = json.Unmarshal(b, &body)
		}
	}
	path := r.URL.Path
	switch {
	case r.Method == "GET" && path == "/v1/nodes":
		list := []any{}
		for _, n := range f.nodes {
			list = append(list, map[string]any{"name": n.name, "uuid": n.uuid, "provision_state": n.state})
		}
		answer(200, map[string]any{"nodes": list})
	case r.Method == "POST" && path == "/v1/nodes":
		m := body.(map[string]any)
		name := m["name"].(string)
		if _, ok := f.nodes[name]; ok {
			fault(409, "exists")
			return
		}
		f.uuids++
		f.nodes[name] = &fakeNode{
			uuid: "uuid-" + name, name: name, state: "enroll",
			driverInfo: m["driver_info"].(map[string]any), instanceInfo: map[string]any{},
			properties: m["properties"].(map[string]any),
		}
		answer(201, f.view(f.nodes[name]))
	case r.Method == "GET" && path == "/v1/ports":
		uuid := r.URL.Query().Get("node_uuid")
		list := []any{}
		for mac, u := range f.ports {
			if u == uuid {
				list = append(list, map[string]any{"address": strings.ToUpper(mac)})
			}
		}
		answer(200, map[string]any{"ports": list})
	case r.Method == "POST" && path == "/v1/ports":
		m := body.(map[string]any)
		mac := m["address"].(string)
		if _, ok := f.ports[mac]; ok {
			fault(409, "A port with MAC address "+mac+" already exists")
			return
		}
		f.ports[mac] = m["node_uuid"].(string)
		answer(201, m)
	case strings.HasPrefix(path, "/v1/nodes/"):
		rest := strings.TrimPrefix(path, "/v1/nodes/")
		name, sub, _ := strings.Cut(rest, "/")
		n := f.nodes[name]
		if n == nil {
			fault(404, "Node "+name+" could not be found")
			return
		}
		switch {
		case r.Method == "GET" && sub == "":
			if n.pending != nil {
				p := n.pending
				n.pending = nil
				p()
			}
			answer(200, f.view(n))
		case r.Method == "PATCH" && sub == "":
			for _, op := range body.([]any) {
				o := op.(map[string]any)
				p := o["path"].(string)
				switch {
				case strings.HasPrefix(p, "/driver_info/"):
					n.driverInfo[strings.TrimPrefix(p, "/driver_info/")] = o["value"]
				case p == "/properties/capabilities":
					n.properties["capabilities"] = o["value"]
				case p == "/instance_info":
					n.instanceInfo = o["value"].(map[string]any)
				}
			}
			answer(200, f.view(n))
		case r.Method == "DELETE" && sub == "maintenance":
			n.maintenance, n.fault = false, ""
			answer(202, nil)
		case r.Method == "PUT" && sub == "maintenance":
			n.maintenance = true
			answer(202, nil)
		case r.Method == "DELETE" && sub == "":
			f.deleteTries++
			if f.lockedTimes > 0 {
				f.lockedTimes--
				fault(409, "Node "+name+" is locked by host iro0")
				return
			}
			delete(f.nodes, name)
			answer(204, nil)
		case r.Method == "PUT" && sub == "states/provision":
			m := body.(map[string]any)
			target := m["target"].(string)
			switch target {
			case "manage":
				n.state, n.target = "verifying", "manageable"
				n.pending = func() {
					n.target = ""
					if f.failManage {
						n.state, n.lastError = "enroll", "IPMI call failed: power status"
					} else {
						n.state, n.lastError = "manageable", ""
					}
				}
			case "provide":
				n.state, n.target = "cleaning", "available"
				n.pending = func() { n.state, n.target = "available", "" }
			case "active":
				n.configdrive, _ = m["configdrive"].(map[string]any)
				n.state, n.target = "wait call-back", "active"
				n.pending = func() {
					n.target = ""
					if n.instanceInfo["image_os_hash_value"] == strings.Repeat("0", 64) {
						n.state, n.lastError = "deploy failed", "Image checksum mismatch"
					} else {
						n.state, n.lastError = "active", ""
					}
				}
			case "deleted":
				n.state, n.target = "deleting", "available"
				n.pending = func() { n.state, n.target, n.instanceInfo = "available", "", map[string]any{} }
			case "never":
				n.state, n.target = "deploying", "active" // never settles
			default:
				fault(400, "bad target "+target)
				return
			}
			answer(202, nil)
		default:
			fault(405, "not here")
		}
	default:
		fault(404, "no such path")
	}
}

func ironicTestServer(t *testing.T) (*fakeIronic, *pb.IronicAccess) {
	t.Helper()
	old, oldTries := ironicPollEvery, ironicDeleteTries
	ironicPollEvery = time.Millisecond
	t.Cleanup(func() { ironicPollEvery, ironicDeleteTries = old, oldTries })
	f := newFakeIronic()
	srv := httptest.NewServer(f)
	t.Cleanup(srv.Close)
	return f, &pb.IronicAccess{Url: srv.URL, User: ironicUser, Password: ironicPassword}
}

// ironicSpec is a new spec each time: a message holds a lock and is not copied.
func ironicSpec(name string, port int32, mode string) *pb.IronicNodeSpec {
	return &pb.IronicNodeSpec{
		Name: name, IpmiAddress: "10.10.1.11", IpmiPort: port, IpmiUsername: "admin",
		IpmiPassword: "ipmi-secret", BootMode: mode,
	}
}

var testSpec = ironicSpec("irt0", 6230, "uefi")

const goodSha = "4f88f4209de50813d8054ab97309e7169a580206a0c4ea04f375d36c4846d50e"

func deployAction(sha, drive string) *pb.IronicAction {
	return &pb.IronicAction{Action: &pb.IronicAction_Deploy{Deploy: &pb.DeployIronicNode{
		Node: "irt0", ImageUrl: "http://10.10.4.10:8080/images/rocky.qcow2", ImageSha256: sha, Configdrive: drive,
	}}}
}

func name(n string) *pb.IronicNodeName { return &pb.IronicNodeName{Node: n} }

func enrollActions() []*pb.IronicAction {
	return []*pb.IronicAction{
		{Action: &pb.IronicAction_Create{Create: &pb.CreateIronicNode{Node: testSpec}}},
		{Action: &pb.IronicAction_AddPort{AddPort: &pb.AddIronicPort{Node: "irt0", Mac: "52:54:00:0A:04:51"}}},
		{Action: &pb.IronicAction_Manage{Manage: name("irt0")}},
		{Action: &pb.IronicAction_Provide{Provide: name("irt0")}},
	}
}

func applyIronic(t *testing.T, a *pb.IronicAccess, actions ...*pb.IronicAction) *pb.ApplyReply {
	t.Helper()
	r, err := (&Service{}).ApplyIronic(context.Background(), &pb.ApplyIronicRequest{Access: a, Actions: actions, TimeoutSeconds: 5})
	if err != nil {
		t.Fatalf("ApplyIronic: %v", err)
	}
	return r
}

func TestIronicEnrollAndDeploy(t *testing.T) {
	f, a := ironicTestServer(t)
	drive := `{"meta_data": {"name": "irt0"}}`
	r := applyIronic(t, a, append(enrollActions(), deployAction(goodSha, drive))...)
	if r.Error != "" || r.Completed != 5 {
		t.Fatalf("want 5 steps and no error, got %d, %q", r.Completed, r.Error)
	}
	n := f.nodes["irt0"]
	if n.state != "active" {
		t.Errorf("state %s, want active", n.state)
	}
	if n.instanceInfo["image_source"] != "http://10.10.4.10:8080/images/rocky.qcow2" ||
		n.instanceInfo["image_os_hash_algo"] != "sha256" || n.instanceInfo["image_os_hash_value"] != goodSha {
		t.Errorf("instance_info %v", n.instanceInfo)
	}
	if md, _ := n.configdrive["meta_data"].(map[string]any); md["name"] != "irt0" {
		t.Errorf("the configdrive went as %v", n.configdrive)
	}
	if f.ports["52:54:00:0a:04:51"] != "uuid-irt0" {
		t.Errorf("the port, lower case, is not on irt0: %v", f.ports)
	}
	if n.driverInfo["ipmi_port"] != float64(6230) || n.properties["capabilities"] != "boot_mode:uefi" {
		t.Errorf("driver_info %v, properties %v", n.driverInfo, n.properties)
	}
	if f.lastAPI != "latest" {
		t.Errorf("API version header %q", f.lastAPI)
	}
}

func TestIronicObserveNode(t *testing.T) {
	_, a := ironicTestServer(t)
	args := map[string]string{"url": a.Url, "user": a.User, "password": a.Password}
	v, err := observeIronicNode("irt0", args)
	if err != nil || v["exists"] != "no" {
		t.Fatalf("absent: %v %v", v, err)
	}
	applyIronic(t, a, append(enrollActions(), deployAction(goodSha, "{}"))...)
	v, err = observeIronicNode("irt0", args)
	if err != nil {
		t.Fatal(err)
	}
	want := map[string]string{
		"exists": "yes", "provision_state": "active", "target_provision_state": "", "maintenance": "false",
		"image_source": "http://10.10.4.10:8080/images/rocky.qcow2", "image_sha256": goodSha,
		"macs": "52:54:00:0a:04:51", "ipmi_address": "10.10.1.11", "ipmi_port": "6230",
		"ipmi_username": "admin", "boot_mode": "uefi", "fault": "", "last_error": "",
	}
	for k, w := range want {
		if v[k] != w {
			t.Errorf("%s = %q, want %q", k, v[k], w)
		}
	}
	if _, ok := v["ipmi_password"]; ok {
		t.Errorf("the IPMI password is read back")
	}
}

func TestIronicDeployFailedSaysWhy(t *testing.T) {
	_, a := ironicTestServer(t)
	r := applyIronic(t, a, append(enrollActions(), deployAction(strings.Repeat("0", 64), "{}"))...)
	if r.Completed != 4 || !strings.Contains(r.Error, "deploy irt0: deploy failed: Image checksum mismatch") {
		t.Fatalf("got %d, %q", r.Completed, r.Error)
	}
}

func TestIronicManageRefused(t *testing.T) {
	f, a := ironicTestServer(t)
	f.failManage = true
	r := applyIronic(t, a, enrollActions()...)
	if r.Completed != 2 || !strings.Contains(r.Error, "manage irt0: still enroll: IPMI call failed: power status") {
		t.Fatalf("got %d, %q", r.Completed, r.Error)
	}
}

func TestIronicUndeployAndRemove(t *testing.T) {
	f, a := ironicTestServer(t)
	applyIronic(t, a, append(enrollActions(), deployAction(goodSha, "{}"))...)
	f.lockedTimes = 2
	r := applyIronic(t, a,
		&pb.IronicAction{Action: &pb.IronicAction_Undeploy{Undeploy: name("irt0")}},
		&pb.IronicAction{Action: &pb.IronicAction_Delete{Delete: name("irt0")}})
	if r.Error != "" || r.Completed != 2 {
		t.Fatalf("got %d, %q", r.Completed, r.Error)
	}
	if _, ok := f.nodes["irt0"]; ok || f.deleteTries != 3 {
		t.Errorf("node still there, or %d tries (want 3: locked twice)", f.deleteTries)
	}
	// Removing a node that is gone is done.
	if r := applyIronic(t, a, &pb.IronicAction{Action: &pb.IronicAction_Delete{Delete: name("irt0")}}); r.Error != "" {
		t.Errorf("removing a node that is gone: %q", r.Error)
	}
}

func TestIronicRemoveGivesUpWhenLocked(t *testing.T) {
	f, a := ironicTestServer(t)
	applyIronic(t, a, enrollActions()...)
	ironicDeleteTries = 3
	f.lockedTimes = 10
	r := applyIronic(t, a, &pb.IronicAction{Action: &pb.IronicAction_Delete{Delete: name("irt0")}})
	if !strings.Contains(r.Error, "still locked after 3 tries") || !strings.Contains(r.Error, "is locked by host iro0") {
		t.Fatalf("got %q", r.Error)
	}
}

func TestIronicRepairs(t *testing.T) {
	f, a := ironicTestServer(t)
	applyIronic(t, a, enrollActions()...)
	f.nodes["irt0"].maintenance, f.nodes["irt0"].fault = true, "power failure"
	moved := ironicSpec("irt0", 6231, "bios")
	r := applyIronic(t, a,
		&pb.IronicAction{Action: &pb.IronicAction_ClearMaintenance{ClearMaintenance: name("irt0")}},
		&pb.IronicAction{Action: &pb.IronicAction_SetBmc{SetBmc: &pb.SetIronicBmc{Node: moved}}})
	n := f.nodes["irt0"]
	if r.Error != "" || n.maintenance || n.driverInfo["ipmi_port"] != float64(6231) ||
		n.properties["capabilities"] != "boot_mode:bios" {
		t.Fatalf("got %q; maintenance %v, driver_info %v, properties %v", r.Error, n.maintenance, n.driverInfo, n.properties)
	}
}

func TestIronicOthers(t *testing.T) {
	_, a := ironicTestServer(t)
	applyIronic(t, a, enrollActions()...)
	other := ironicSpec("old0", 6230, "uefi")
	applyIronic(t, a, &pb.IronicAction{Action: &pb.IronicAction_Create{Create: &pb.CreateIronicNode{Node: other}}})
	args := map[string]string{"url": a.Url, "user": a.User, "password": a.Password}
	v, err := observeIronicOthers("irt0,irt1", args)
	if err != nil || v["others"] != "old0:enroll" {
		t.Fatalf("got %v %v", v, err)
	}
	v, err = observeIronicOthers("irt0,old0", args)
	if err != nil || v["others"] != "" {
		t.Fatalf("got %v %v", v, err)
	}
	if _, err := observeIronicOthers("irt0,bad name", args); err == nil {
		t.Errorf("a kept name with a space is taken")
	}
}

func TestIronicRefusals(t *testing.T) {
	f, a := ironicTestServer(t)
	cases := []struct {
		action *pb.IronicAction
		want   string
	}{
		{&pb.IronicAction{Action: &pb.IronicAction_AddPort{AddPort: &pb.AddIronicPort{Node: "irt0", Mac: "52:54:00:0a:04"}}}, "not a MAC address"},
		{deployAction(goodSha, "not json"), "the configdrive is not a JSON object"},
		{deployAction("abc", "{}"), "64 hex digits"},
		{&pb.IronicAction{Action: &pb.IronicAction_Manage{Manage: name("irt0; rm")}}, "must be a plain node name"},
		{&pb.IronicAction{Action: &pb.IronicAction_Create{Create: &pb.CreateIronicNode{Node: &pb.IronicNodeSpec{
			Name: "x", IpmiAddress: "h", IpmiPort: 6230, IpmiUsername: "u", IpmiPassword: "p", BootMode: "efi"}}}}, "uefi or bios"},
		{&pb.IronicAction{}, "an action this agent does not know"},
	}
	for _, c := range cases {
		r := applyIronic(t, a, c.action)
		if r.Completed != 0 || !strings.Contains(r.Error, c.want) {
			t.Errorf("want %q, got %d %q", c.want, r.Completed, r.Error)
		}
	}
	if len(f.nodes) != 0 {
		t.Errorf("a refused action changed something: %v", f.nodes)
	}
}

func TestIronicAccessChecked(t *testing.T) {
	_, a := ironicTestServer(t)
	bad := []*pb.IronicAccess{
		nil,
		{Url: "ftp://127.0.0.1:6385", User: "u", Password: "p"},
		{Url: "http://u:p@127.0.0.1:6385", User: "u", Password: "p"},
		{Url: a.Url, User: "a:b", Password: "p"},
		{Url: a.Url, User: "u", Password: ""},
	}
	for _, b := range bad {
		if r := applyIronic(t, b, enrollActions()...); r.Error == "" || r.Completed != 0 {
			t.Errorf("access %v taken", b)
		}
	}
	wrong := &pb.IronicAccess{Url: a.Url, User: ironicUser, Password: "not-it"}
	wrongArgs := map[string]string{"url": wrong.Url, "user": wrong.User, "password": wrong.Password}
	// Ironic refusing is a value of the read, so that the reason reaches the operator.
	v, err := observeIronicNode("irt0", wrongArgs)
	if err != nil || !strings.Contains(v["error"], "HTTP 401") || strings.Contains(v["error"], "not-it") {
		t.Errorf("a wrong password: %v %v", v, err)
	}
	v, err = observeIronicOthers("irt0", wrongArgs)
	if err != nil || !strings.Contains(v["error"], "HTTP 401") {
		t.Errorf("a wrong password, others: %v %v", v, err)
	}
	gone := map[string]string{"url": "http://127.0.0.1:1", "user": "u", "password": "p"}
	if v, err := observeIronicNode("irt0", gone); err != nil || !strings.Contains(v["error"], "Ironic does not answer") {
		t.Errorf("Ironic not answering: %v %v", v, err)
	}
	if _, err := observeIronicNode("irt0", map[string]string{"url": "ftp://x", "user": "u", "password": "p"}); err == nil {
		t.Errorf("a wrong URL is an error of the item")
	}
}

func TestIronicSecretsHidden(t *testing.T) {
	f, a := ironicTestServer(t)
	applyIronic(t, a, enrollActions()...)
	// An answer that repeats the passwords (as an error from a driver can).
	f.echoInError = " ipmi-secret api-secret"
	r := applyIronic(t, a, &pb.IronicAction{Action: &pb.IronicAction_Create{Create: &pb.CreateIronicNode{Node: testSpec}}})
	if r.Error == "" || strings.Contains(r.Error, "ipmi-secret") || strings.Contains(r.Error, "api-secret") || !strings.Contains(r.Error, "***") {
		t.Fatalf("got %q", r.Error)
	}
}

func TestIronicWaitTimesOut(t *testing.T) {
	_, a := ironicTestServer(t)
	applyIronic(t, a, enrollActions()...)
	c, _ := newIronicClient(a)
	err := c.provision(context.Background(), "irt0", "never", nil, "active", 20*time.Millisecond)
	if err == nil || !strings.Contains(err.Error(), "still deploying (heading for active) after 20ms") {
		t.Fatalf("got %v", err)
	}
}
