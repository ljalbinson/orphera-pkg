// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"sort"
	"strconv"
	"strings"
	"time"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
)

// The image part of ApplyOpenstack: Glance's API, with the admin user's token
// and Glance's public endpoint from the catalogue. The upload streams the file.

// glanceActiveEvery and glanceActiveFor bound the wait for an uploaded image
// to become active (every 3 s, for 10 minutes), as the script did.
// glanceUploadTimeout bounds the upload itself.
var (
	glanceActiveEvery   = 3 * time.Second
	glanceActiveFor     = 600 * time.Second
	glanceUploadTimeout = time.Hour
)

const qcow2Magic = "QFI"

// needPlainText accepts printable ASCII, which is what a property value may be
// (the script took no more).
func needPlainText(what, text string) error {
	for _, r := range text {
		if r < ' ' || r > '~' {
			return fmt.Errorf("%s must be printable ASCII: %q", what, text)
		}
	}
	return nil
}

func validateImageSpec(name string, tags []string, properties map[string]string, diskFormat, visibility string) error {
	if err := needKeystoneNames("image name", name); err != nil {
		return err
	}
	if err := needKeystoneNames("disk format", diskFormat); err != nil {
		return err
	}
	if err := needKeystoneNames("visibility", visibility); err != nil {
		return err
	}
	for _, t := range tags {
		if err := needKeystoneNames("an image tag", t); err != nil {
			return err
		}
	}
	for k, v := range properties {
		if err := needKeystoneNames("an image property", k); err != nil {
			return err
		}
		if err := needPlainText("an image property value", v); err != nil {
			return err
		}
	}
	return nil
}

func validateEnsureImage(e *pb.EnsureOpenstackImage) error {
	if err := validateKeystoneAccess(e.Keystone); err != nil {
		return err
	}
	if err := validateImageSpec(e.Name, e.Tags, e.Properties, e.DiskFormat, e.Visibility); err != nil {
		return err
	}
	if !strings.HasPrefix(e.File, "/") || strings.ContainsRune(e.File, 0) {
		return fmt.Errorf("the image file must be an absolute path: %q", e.File)
	}
	return nil
}

func validateRemoveImage(r *pb.RemoveOpenstackImage) error {
	if err := validateKeystoneAccess(r.Keystone); err != nil {
		return err
	}
	return validateImageSpec(r.Name, r.Tags, nil, "raw", "public")
}

// glanceClient is a logged-in session with Glance as the admin user.
type glanceClient struct {
	ks    *keystoneClient
	base  string // Glance's public endpoint with /v2
	token string
}

func loginGlance(k *pb.KeystoneAccess) (*glanceClient, error) {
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
	endpoint := publicEndpoint(r.body, "image")
	if endpoint == "" {
		return nil, fmt.Errorf("no image service in the catalog")
	}
	if !strings.HasSuffix(endpoint, "/v2") {
		endpoint += "/v2"
	}
	return &glanceClient{ks: kc, base: endpoint, token: tok}, nil
}

func (c *glanceClient) call(method, path string, body any) (keystoneReply, error) {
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

// glanceReason is the message of a Glance error document
// ({"errors": [{"detail": ...}]}) when it has one.
func glanceReason(r keystoneReply) string {
	errs, _ := r.body["errors"].([]any)
	if len(errs) > 0 {
		e, _ := errs[0].(map[string]any)
		for _, k := range []string{"detail", "title"} {
			if m := jstr(e, k); m != "" {
				return " " + m
			}
		}
	}
	return ""
}

// images are the images of that name that carry every tag, in any state.
func (c *glanceClient) images(name string, tags []string) ([]map[string]any, error) {
	r, err := c.call("GET", "/images?limit=100&name="+esc(name), nil)
	if err != nil {
		return nil, err
	}
	if r.status != 200 {
		return nil, fmt.Errorf("image list failed: HTTP %d%s", r.status, glanceReason(r))
	}
	list, _ := r.body["images"].([]any)
	var out []map[string]any
	for _, item := range list {
		i, _ := item.(map[string]any)
		if jstr(i, "name") != name {
			continue
		}
		have := map[string]bool{}
		got, _ := i["tags"].([]any)
		for _, t := range got {
			if s, ok := t.(string); ok {
				have[s] = true
			}
		}
		all := true
		for _, t := range tags {
			if !have[t] {
				all = false
			}
		}
		if all {
			out = append(out, i)
		}
	}
	return out, nil
}

// imageValue is a property as text, the way a wanted value is written.
func imageValue(v any) string {
	switch x := v.(type) {
	case string:
		return x
	case float64:
		return strconv.FormatFloat(x, 'f', -1, 64)
	case bool:
		return strconv.FormatBool(x)
	}
	return fmt.Sprint(v)
}

// imageProblem says why an image is not as wanted, or "" when it is: active,
// with the visibility, the disk format and every property.
func imageProblem(i map[string]any, diskFormat, visibility string, properties map[string]string) string {
	if st := jstr(i, "status"); st != "active" {
		return fmt.Sprintf("image %s is %s", jstr(i, "id"), st)
	}
	if v := jstr(i, "visibility"); v != visibility {
		return fmt.Sprintf("visibility is %s, not %s", v, visibility)
	}
	if f := jstr(i, "disk_format"); f != diskFormat {
		return fmt.Sprintf("disk format is %s, not %s", f, diskFormat)
	}
	keys := make([]string, 0, len(properties))
	for k := range properties {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	for _, k := range keys {
		have, ok := i[k]
		if !ok || imageValue(have) != properties[k] {
			return fmt.Sprintf("property %s is not %s", k, properties[k])
		}
	}
	return ""
}

func (c *glanceClient) deleteImage(id string) error {
	r, err := c.call("DELETE", "/images/"+esc(id), nil)
	if err != nil {
		return err
	}
	if r.status != 204 && r.status != 404 {
		return fmt.Errorf("deleting image %s failed: HTTP %d%s", id, r.status, glanceReason(r))
	}
	return nil
}

// checkImageFile refuses a file that is not there, is not a regular file, or,
// for qcow2, does not begin with the qcow2 magic; nothing is changed before.
func checkImageFile(path, diskFormat string) (int64, error) {
	st, err := os.Stat(path)
	if err != nil {
		return 0, fmt.Errorf("the image file %s does not exist", path)
	}
	if !st.Mode().IsRegular() {
		return 0, fmt.Errorf("the image file %s is not a regular file", path)
	}
	if diskFormat == "qcow2" {
		f, err := os.Open(path)
		if err != nil {
			return 0, fmt.Errorf("cannot read the image file: %v", err)
		}
		defer f.Close()
		head := make([]byte, len(qcow2Magic))
		if _, err := io.ReadFull(f, head); err != nil || string(head) != qcow2Magic {
			return 0, fmt.Errorf("the image file %s is not a qcow2 image", path)
		}
	}
	return st.Size(), nil
}

func (c *glanceClient) upload(id, path string, size int64) error {
	f, err := os.Open(path)
	if err != nil {
		return fmt.Errorf("cannot read the image file: %v", err)
	}
	defer f.Close()
	req, err := http.NewRequest("PUT", c.base+"/images/"+esc(id)+"/file", f)
	if err != nil {
		return err
	}
	req.ContentLength = size
	req.Header.Set("Content-Type", "application/octet-stream")
	req.Header.Set("X-Auth-Token", c.token)
	// The client of the other calls gives up after a minute, which is too short
	// for a large image.
	client := &http.Client{Transport: c.ks.client.Transport, Timeout: glanceUploadTimeout}
	resp, err := client.Do(req)
	if err != nil {
		return fmt.Errorf("image upload failed: %v", err)
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		text := strings.TrimSpace(string(data))
		if len(text) > 300 {
			text = text[:300]
		}
		return fmt.Errorf("image upload failed: HTTP %d %s", resp.StatusCode, text)
	}
	return nil
}

func ensureImage(e *pb.EnsureOpenstackImage) error {
	c, err := loginGlance(e.Keystone)
	if err != nil {
		return err
	}
	existing, err := c.images(e.Name, e.Tags)
	if err != nil {
		return err
	}
	if !e.Replace {
		for _, i := range existing {
			if imageProblem(i, e.DiskFormat, e.Visibility, e.Properties) == "" {
				return nil
			}
		}
	}
	size, err := checkImageFile(e.File, e.DiskFormat)
	if err != nil {
		return err
	}
	for _, i := range existing {
		if err := c.deleteImage(jstr(i, "id")); err != nil {
			return err
		}
	}
	body := map[string]any{
		"name": e.Name, "disk_format": e.DiskFormat, "container_format": "bare",
		"visibility": e.Visibility, "tags": append([]string{}, e.Tags...),
	}
	for k, v := range e.Properties {
		body[k] = v
	}
	r, err := c.call("POST", "/images", body)
	if err != nil {
		return err
	}
	if r.status != 201 {
		return fmt.Errorf("image create failed: HTTP %d%s", r.status, glanceReason(r))
	}
	id := jstr(r.body, "id")
	if id == "" {
		return fmt.Errorf("image create: no id in the answer")
	}
	if err := c.upload(id, e.File, size); err != nil {
		return err
	}
	deadline := time.Now().Add(glanceActiveFor)
	status := ""
	for {
		g, err := c.call("GET", "/images/"+esc(id), nil)
		if err != nil {
			return err
		}
		status = jstr(g.body, "status")
		if status == "active" {
			return nil
		}
		if status == "killed" || status == "deleted" || !time.Now().Before(deadline) {
			break
		}
		time.Sleep(glanceActiveEvery)
	}
	return fmt.Errorf("image %s did not become active (status %s)", id, status)
}

func removeImage(r *pb.RemoveOpenstackImage) error {
	c, err := loginGlance(r.Keystone)
	if err != nil {
		return err
	}
	found, err := c.images(r.Name, r.Tags)
	if err != nil {
		return err
	}
	for _, i := range found {
		if err := c.deleteImage(jstr(i, "id")); err != nil {
			return err
		}
	}
	return nil
}

// propertiesFromArg reads key=value lines.
func propertiesFromArg(text string) (map[string]string, error) {
	out := map[string]string{}
	for _, line := range strings.Split(text, "\n") {
		if line == "" {
			continue
		}
		k, v, ok := strings.Cut(line, "=")
		if !ok {
			return nil, fmt.Errorf("not a property: %q", line)
		}
		out[k] = v
	}
	return out, nil
}

// observeOpenstackImage tells whether an image of that name with the tags is
// in Glance (in any state) and whether one is active and as wanted.
func observeOpenstackImage(target string, args map[string]string) (map[string]string, error) {
	k := keystoneAccessFromArgs(target, args)
	if err := validateKeystoneAccess(k); err != nil {
		return nil, err
	}
	props, err := propertiesFromArg(args["properties"])
	if err != nil {
		return nil, err
	}
	tags := splitList(args["tags"])
	if err := validateImageSpec(args["name"], tags, props, args["disk_format"], args["visibility"]); err != nil {
		return nil, err
	}
	no := func(err error) (map[string]string, error) {
		why := scrubKeystone(err, []string{k.AdminPassword}).Error()
		return map[string]string{"exists": "no", "matches": "no", "why": why}, nil
	}
	c, err := loginGlance(k)
	if err != nil {
		return no(err)
	}
	found, err := c.images(args["name"], tags)
	if err != nil {
		return no(err)
	}
	if len(found) == 0 {
		return map[string]string{"exists": "no", "matches": "no"}, nil
	}
	why := ""
	for _, i := range found {
		p := imageProblem(i, args["disk_format"], args["visibility"], props)
		if p == "" {
			return map[string]string{"exists": "yes", "matches": "yes"}, nil
		}
		why = p
	}
	return map[string]string{"exists": "yes", "matches": "no", "why": why}, nil
}
