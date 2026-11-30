// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
)

// fakeGlance is the parts of Glance's API the agent uses: images with their
// tags and properties, and the upload of their data.
type fakeGlance struct {
	images   map[string]map[string]any
	data     map[string]int // id -> bytes uploaded
	next     int
	saving   int // GETs of an uploaded image that still say it is saving
	killed   bool
	noUpload bool // the upload is refused
}

func newFakeGlance() fakeGlance {
	return fakeGlance{images: map[string]map[string]any{}, data: map[string]int{}}
}

func (c *fakeCloud) serveGlanceUpload(w http.ResponseWriter, r *http.Request) {
	g := &c.glance
	if _, ok := c.tokens[r.Header.Get("X-Auth-Token")]; !ok {
		c.reply(w, 401, nil)
		return
	}
	id := strings.TrimSuffix(strings.TrimPrefix(r.URL.Path, "/glance/v2/images/"), "/file")
	img, ok := g.images[id]
	if !ok {
		io.Copy(io.Discard, r.Body)
		c.reply(w, 404, nil)
		return
	}
	n, _ := io.Copy(io.Discard, r.Body)
	if g.noUpload {
		c.reply(w, 409, map[string]any{"errors": []any{map[string]any{"detail": "Image status transition from queued to active is not allowed"}}})
		return
	}
	c.writes = append(c.writes, "PUT /images/"+id+"/file")
	g.data[id] = int(n)
	img["status"] = "saving"
	c.reply(w, 204, nil)
}

func (c *fakeCloud) serveGlance(w http.ResponseWriter, r *http.Request, body map[string]any) {
	g := &c.glance
	parts := strings.Split(strings.Trim(strings.TrimPrefix(r.URL.Path, "/glance/v2"), "/"), "/")
	switch {
	case r.Method == "GET" && len(parts) == 1 && parts[0] == "images":
		var out []any
		for _, i := range g.images {
			if r.URL.Query().Get("name") == "" || jget(i, "name") == r.URL.Query().Get("name") {
				out = append(out, i)
			}
		}
		c.reply(w, 200, map[string]any{"images": out})
	case r.Method == "POST" && len(parts) == 1 && parts[0] == "images":
		c.writes = append(c.writes, "POST /images")
		g.next++
		id := fmt.Sprintf("img-%d", g.next)
		doc := map[string]any{"id": id, "status": "queued"}
		for k, v := range body {
			doc[k] = v
		}
		g.images[id] = doc
		c.reply(w, 201, doc)
	case r.Method == "GET" && len(parts) == 2 && parts[0] == "images":
		img, ok := g.images[parts[1]]
		if !ok {
			c.reply(w, 404, nil)
			return
		}
		if jget(img, "status") == "saving" {
			switch {
			case g.killed:
				img["status"] = "killed"
			case g.saving > 0:
				g.saving--
			default:
				img["status"] = "active"
			}
		}
		c.reply(w, 200, img)
	case r.Method == "DELETE" && len(parts) == 2 && parts[0] == "images":
		c.writes = append(c.writes, "DELETE /images/"+parts[1])
		if _, ok := g.images[parts[1]]; !ok {
			c.reply(w, 404, nil)
			return
		}
		delete(g.images, parts[1])
		c.reply(w, 204, nil)
	default:
		c.reply(w, 404, nil)
	}
}

func fastGlance(t *testing.T) {
	t.Helper()
	every, forTime := glanceActiveEvery, glanceActiveFor
	glanceActiveEvery, glanceActiveFor = time.Millisecond, 200*time.Millisecond
	t.Cleanup(func() { glanceActiveEvery, glanceActiveFor = every, forTime })
}

func imageFile(t *testing.T, text string) string {
	t.Helper()
	p := filepath.Join(t.TempDir(), "disk.qcow2")
	if err := os.WriteFile(p, []byte(text), 0o600); err != nil {
		t.Fatal(err)
	}
	return p
}

func imageSpec(url, file string) *pb.EnsureOpenstackImage {
	return &pb.EnsureOpenstackImage{
		Keystone: osAccess(url), Name: "guest-image", File: file, Tags: []string{"guest", "mysql"},
		Properties: map[string]string{"hw_rng_model": "virtio"}, DiskFormat: "qcow2", Visibility: "public",
	}
}

func ensureImageAction(e *pb.EnsureOpenstackImage) *pb.OpenstackAction {
	return &pb.OpenstackAction{Action: &pb.OpenstackAction_EnsureImage{EnsureImage: e}}
}

func imageArgs(e *pb.EnsureOpenstackImage) map[string]string {
	var lines []string
	for k, v := range e.Properties {
		lines = append(lines, k+"="+v)
	}
	return map[string]string{
		"ca": e.Keystone.Ca, "admin_password": e.Keystone.AdminPassword, "name": e.Name,
		"tags": strings.Join(e.Tags, ","), "visibility": e.Visibility, "disk_format": e.DiskFormat,
		"properties": strings.Join(lines, "\n"),
	}
}

// applyOne is the error text of one action, nil when it worked.
func applyOne(t *testing.T, a *pb.OpenstackAction) error {
	t.Helper()
	r := applyOpenstack(t, a)
	if r.Error != "" {
		return fmt.Errorf("%s", r.Error)
	}
	return nil
}

func removeImageAction(url string) *pb.OpenstackAction {
	return &pb.OpenstackAction{Action: &pb.OpenstackAction_RemoveImage{RemoveImage: &pb.RemoveOpenstackImage{
		Keystone: osAccess(url), Name: "guest-image", Tags: []string{"guest"}}}}
}

func TestApplyOpenstackImage(t *testing.T) {
	fastGlance(t)
	cloud, url := startCloud(t)
	file := imageFile(t, "QFI"+strings.Repeat("0", 1000))
	e := imageSpec(url, file)
	args := imageArgs(e)
	if v := observeKind(t, "openstack_image", url, args); v["exists"] != "no" || v["matches"] != "no" {
		t.Errorf("before: %v", v)
	}
	if err := applyOne(t, ensureImageAction(e)); err != nil {
		t.Fatal(err)
	}
	if len(cloud.glance.images) != 1 {
		t.Fatalf("images: %v", cloud.glance.images)
	}
	for id, img := range cloud.glance.images {
		if img["status"] != "active" || cloud.glance.data[id] != 1003 || img["hw_rng_model"] != "virtio" ||
			img["visibility"] != "public" || img["container_format"] != "bare" {
			t.Errorf("made: %v, %d bytes", img, cloud.glance.data[id])
		}
	}
	if v := observeKind(t, "openstack_image", url, args); v["exists"] != "yes" || v["matches"] != "yes" {
		t.Errorf("after: %v", v)
	}
	before := len(cloud.writes)
	if err := applyOne(t, ensureImageAction(e)); err != nil {
		t.Fatal(err)
	}
	if len(cloud.writes) != before {
		t.Errorf("a second ensure wrote: %v", cloud.writes[before:])
	}
	// Another property: the image is deleted and made again.
	e2 := imageSpec(url, file)
	e2.Properties = map[string]string{"hw_rng_model": "virtio", "hw_vif_model": "e1000"}
	if v := observeKind(t, "openstack_image", url, imageArgs(e2)); v["exists"] != "yes" || v["matches"] != "no" || !strings.Contains(v["why"], "hw_vif_model") {
		t.Errorf("other property: %v", v)
	}
	if err := applyOne(t, ensureImageAction(e2)); err != nil {
		t.Fatal(err)
	}
	if len(cloud.glance.images) != 1 || cloud.written("DELETE /images/") != 1 {
		t.Errorf("replace: %v %v", cloud.glance.images, cloud.writes)
	}
	// replace uploads again even when nothing differs.
	e3 := imageSpec(url, file)
	e3.Properties = e2.Properties
	e3.Replace = true
	puts := cloud.written("PUT ")
	if err := applyOne(t, ensureImageAction(e3)); err != nil {
		t.Fatal(err)
	}
	if cloud.written("PUT ") != puts+1 || len(cloud.glance.images) != 1 {
		t.Errorf("replace=true: %v", cloud.writes)
	}
	// Removal takes the images of the name that carry the tags, and none is no error.
	if err := applyOne(t, removeImageAction(url)); err != nil {
		t.Fatal(err)
	}
	if len(cloud.glance.images) != 0 {
		t.Errorf("remove: %v", cloud.glance.images)
	}
	if err := applyOne(t, removeImageAction(url)); err != nil {
		t.Errorf("remove again: %v", err)
	}
}

func TestApplyOpenstackImageNeedsTheTags(t *testing.T) {
	fastGlance(t)
	cloud, url := startCloud(t)
	file := imageFile(t, "QFI0")
	other := imageSpec(url, file)
	other.Tags = []string{"other"}
	if err := applyOne(t, ensureImageAction(other)); err != nil {
		t.Fatal(err)
	}
	e := imageSpec(url, file)
	if v := observeKind(t, "openstack_image", url, imageArgs(e)); v["exists"] != "no" {
		t.Errorf("an image without the tags is not it: %v", v)
	}
	if err := applyOne(t, ensureImageAction(e)); err != nil {
		t.Fatal(err)
	}
	if len(cloud.glance.images) != 2 {
		t.Errorf("the other image is left alone: %v", cloud.glance.images)
	}
}

func TestApplyOpenstackImageFile(t *testing.T) {
	fastGlance(t)
	cloud, url := startCloud(t)
	good := imageFile(t, "QFI0")
	e := imageSpec(url, good)
	if err := applyOne(t, ensureImageAction(e)); err != nil {
		t.Fatal(err)
	}
	// The image has to be replaced, but its file is missing or no qcow2: nothing is deleted.
	e2 := imageSpec(url, "/no/such/file")
	e2.Visibility = "private"
	if err := applyOne(t, ensureImageAction(e2)); err == nil || !strings.Contains(err.Error(), "does not exist") {
		t.Errorf("missing file: %v", err)
	}
	e3 := imageSpec(url, imageFile(t, "not an image"))
	e3.Visibility = "private"
	if err := applyOne(t, ensureImageAction(e3)); err == nil || !strings.Contains(err.Error(), "not a qcow2 image") {
		t.Errorf("no magic: %v", err)
	}
	if cloud.written("DELETE ") != 0 || len(cloud.glance.images) != 1 {
		t.Errorf("a bad file changed the cloud: %v", cloud.writes)
	}
	// A raw image may hold anything.
	e4 := imageSpec(url, imageFile(t, "plain"))
	e4.Name, e4.DiskFormat = "raw-image", "raw"
	if err := applyOne(t, ensureImageAction(e4)); err != nil {
		t.Errorf("raw: %v", err)
	}
	// A directory is no image.
	e5 := imageSpec(url, t.TempDir())
	e5.Name, e5.DiskFormat = "dir-image", "raw"
	if err := applyOne(t, ensureImageAction(e5)); err == nil || !strings.Contains(err.Error(), "not a regular file") {
		t.Errorf("directory: %v", err)
	}
}

func TestApplyOpenstackImageBecomesActive(t *testing.T) {
	fastGlance(t)
	cloud, url := startCloud(t)
	cloud.glance.saving = 3
	e := imageSpec(url, imageFile(t, "QFI0"))
	if err := applyOne(t, ensureImageAction(e)); err != nil {
		t.Errorf("a slow image: %v", err)
	}
	cloud.glance.killed = true
	e.Name = "dies"
	if err := applyOne(t, ensureImageAction(e)); err == nil || !strings.Contains(err.Error(), "did not become active (status killed)") {
		t.Errorf("killed: %v", err)
	}
	cloud.glance.killed = false
	cloud.glance.saving = 1000
	e.Name = "never"
	if err := applyOne(t, ensureImageAction(e)); err == nil || !strings.Contains(err.Error(), "did not become active (status saving)") {
		t.Errorf("never: %v", err)
	}
}

func TestApplyOpenstackImageUploadRefused(t *testing.T) {
	fastGlance(t)
	cloud, url := startCloud(t)
	cloud.glance.noUpload = true
	e := imageSpec(url, imageFile(t, "QFI0"))
	err := applyOne(t, ensureImageAction(e))
	if err == nil || !strings.Contains(err.Error(), "image upload failed: HTTP 409") ||
		!strings.Contains(err.Error(), "ensure image guest-image") {
		t.Errorf("refused upload: %v", err)
	}
	if strings.Contains(fmt.Sprint(err), "adminpw") {
		t.Errorf("the password is in the error: %v", err)
	}
}

func TestApplyOpenstackImageRefusesBadInput(t *testing.T) {
	_, url := startCloud(t)
	file := imageFile(t, "QFI0")
	for name, change := range map[string]func(*pb.EnsureOpenstackImage){
		"name":        func(e *pb.EnsureOpenstackImage) { e.Name = "a b" },
		"tag":         func(e *pb.EnsureOpenstackImage) { e.Tags = []string{"a;b"} },
		"property":    func(e *pb.EnsureOpenstackImage) { e.Properties = map[string]string{"a b": "c"} },
		"value":       func(e *pb.EnsureOpenstackImage) { e.Properties = map[string]string{"a": "c\nd"} },
		"value-utf8":  func(e *pb.EnsureOpenstackImage) { e.Properties = map[string]string{"a": "pä"} },
		"format":      func(e *pb.EnsureOpenstackImage) { e.DiskFormat = "qcow 2" },
		"visibility":  func(e *pb.EnsureOpenstackImage) { e.Visibility = "" },
		"relative":    func(e *pb.EnsureOpenstackImage) { e.File = "disk.qcow2" },
		"no keystone": func(e *pb.EnsureOpenstackImage) { e.Keystone = nil },
	} {
		e := imageSpec(url, file)
		change(e)
		if err := applyOne(t, ensureImageAction(e)); err == nil {
			t.Errorf("%s was accepted", name)
		}
	}
}

func TestObserveOpenstackImageWithoutCloud(t *testing.T) {
	e := imageSpec("http://127.0.0.1:1", "/x")
	v := observeKind(t, "openstack_image", "http://127.0.0.1:1", imageArgs(e))
	if v["exists"] != "no" || v["matches"] != "no" || v["why"] == "" {
		t.Errorf("no cloud: %v", v)
	}
	if strings.Contains(v["why"], "adminpw") {
		t.Errorf("the password is in why: %v", v)
	}
}
