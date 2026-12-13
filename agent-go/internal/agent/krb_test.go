// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"bytes"
	"context"
	"encoding/base64"
	"errors"
	"log"
	"os"
	"strings"
	"testing"
	"time"

	"google.golang.org/grpc/metadata"
)

// gssToken frames an AP-REQ as JGSS does: 0x60, DER length, mechanism OID, 0x0100.
func gssToken(apReq []byte) []byte {
	body := append(append(append([]byte{}, gssKrb5OID...), 0x01, 0x00), apReq...)
	n := len(body)
	var hdr []byte
	switch {
	case n < 0x80:
		hdr = []byte{0x60, byte(n)}
	case n < 0x100:
		hdr = []byte{0x60, 0x81, byte(n)}
	default:
		hdr = []byte{0x60, 0x82, byte(n >> 8), byte(n)}
	}
	return append(hdr, body...)
}

func TestAPReqFromGSS(t *testing.T) {
	for _, size := range []int{5, 200, 1500} {
		req := bytes.Repeat([]byte{0x6e}, size)
		got, err := APReqFromGSS(gssToken(req))
		if err != nil || !bytes.Equal(got, req) {
			t.Errorf("size %d: got %d bytes, err %v", size, len(got), err)
		}
	}
	good := gssToken([]byte{1, 2, 3})
	wrongOID := append([]byte{}, good...)
	wrongOID[5] ^= 0xff
	notReq := bytes.Replace(good, append(append([]byte{}, gssKrb5OID...), 0x01, 0x00), append(append([]byte{}, gssKrb5OID...), 0x02, 0x00), 1)
	for name, tok := range map[string][]byte{
		"empty":         nil,
		"not DER":       {0x30, 0x03, 1, 2, 3},
		"short length":  good[:len(good)-1],
		"extra bytes":   append(append([]byte{}, good...), 0),
		"wrong OID":     wrongOID,
		"not an AP-REQ": notReq,
		"truncated":     good[:4],
	} {
		if _, err := APReqFromGSS(tok); err == nil {
			t.Errorf("%s: accepted", name)
		}
	}
}

func TestUserOf(t *testing.T) {
	for in, want := range map[string]string{"alice@R.COM": "alice", "orphera-ci@R.COM": "orphera-ci"} {
		if got, err := UserOf(in, "R.COM"); err != nil || got != want {
			t.Errorf("%s: %q %v", in, got, err)
		}
	}
	for _, in := range []string{"alice@OTHER.COM", "alice", "alice/admin@R.COM", "-x@R.COM", "Al@R.COM", "a b@R.COM", "@R.COM", "../x@R.COM"} {
		if _, err := UserOf(in, "R.COM"); err == nil {
			t.Errorf("%q accepted", in)
		}
	}
}

func TestGroupLookupCaches(t *testing.T) {
	calls := 0
	g := NewGroupLookup(func(u string) ([]string, error) {
		calls++
		return []string{"orphera-viewers", u}, nil
	})
	now := time.Unix(1000, 0)
	g.now = func() time.Time { return now }
	for range 3 {
		if got, err := g.Of("alice"); err != nil || len(got) != 2 {
			t.Fatal(got, err)
		}
	}
	if calls != 1 {
		t.Errorf("%d lookups within the minute, want 1", calls)
	}
	now = now.Add(61 * time.Second)
	_, _ = g.Of("alice")
	if calls != 2 {
		t.Errorf("%d lookups after the cache expired, want 2", calls)
	}
	if _, err := g.Of("--help"); err == nil || calls != 2 {
		t.Errorf("a name that is not an account name reached the lookup (calls %d, err %v)", calls, err)
	}
	failing := NewGroupLookup(func(string) ([]string, error) { return nil, errors.New("no such user") })
	if _, err := failing.Of("bob"); err == nil {
		t.Error("a failed lookup was reported as success")
	}
}

type fakeVerifier struct {
	principal string
	err       error
	got       []byte
}

func (f *fakeVerifier) Verify(apReq []byte) (string, error) { f.got = apReq; return f.principal, f.err }

func krbWith(v TicketVerifier) *Kerberos {
	return &Kerberos{Realm: "R.COM", Verifier: v, Groups: NewGroupLookup(func(u string) ([]string, error) {
		return []string{"orphera-deployers", "staff"}, nil
	})}
}

func ctxWithTicket(apReq []byte) context.Context {
	return metadata.NewIncomingContext(context.Background(),
		metadata.Pairs(KerberosKey, base64.StdEncoding.EncodeToString(gssToken(apReq))))
}

func TestIdentify(t *testing.T) {
	v := &fakeVerifier{principal: "alice@R.COM"}
	id, err := Identify(ctxWithTicket([]byte("apreq")), krbWith(v))
	if err != nil || id == nil {
		t.Fatal(id, err)
	}
	if string(v.got) != "apreq" || id.User != "alice" || id.Principal != "alice@R.COM" ||
		strings.Join(id.Groups, ",") != "orphera-deployers,staff" {
		t.Errorf("%+v, verifier saw %q", id, v.got)
	}
	if got := id.Describe(); got != "krb=alice@R.COM groups=orphera-deployers,staff" {
		t.Errorf("Describe: %s", got)
	}

	if id, err := Identify(context.Background(), krbWith(v)); id != nil || err != nil {
		t.Errorf("no metadata: %v %v", id, err)
	}
	none := metadata.NewIncomingContext(context.Background(), metadata.Pairs(TokenKey, "x"))
	if id, err := Identify(none, krbWith(v)); id != nil || err != nil {
		t.Errorf("no ticket: %v %v", id, err)
	}
	if id, err := Identify(ctxWithTicket([]byte("a")), nil); id != nil || err != nil {
		t.Errorf("Kerberos off: %v %v", id, err)
	}

	bad := map[string]context.Context{
		"not base64": metadata.NewIncomingContext(context.Background(), metadata.Pairs(KerberosKey, "***")),
		"not GSS":    metadata.NewIncomingContext(context.Background(), metadata.Pairs(KerberosKey, base64.StdEncoding.EncodeToString([]byte("hello")))),
	}
	for name, ctx := range bad {
		if id, err := Identify(ctx, krbWith(v)); id != nil || err == nil {
			t.Errorf("%s accepted: %v", name, id)
		}
	}
	refused := &fakeVerifier{err: errors.New("replay")}
	if id, err := Identify(ctxWithTicket([]byte("a")), krbWith(refused)); id != nil || err == nil || !strings.Contains(err.Error(), "replay") {
		t.Errorf("a ticket the verifier refused: %v %v", id, err)
	}
	other := &fakeVerifier{principal: "mallory@OTHER.COM"}
	if id, err := Identify(ctxWithTicket([]byte("a")), krbWith(other)); id != nil || err == nil {
		t.Errorf("a principal of another realm: %v %v", id, err)
	}
}

func TestKerberosFromEnv(t *testing.T) {
	env := func(m map[string]string) func(string) string { return func(k string) string { return m[k] } }
	if k, err := KerberosFromEnv(env(nil)); k != nil || err != nil {
		t.Errorf("off: %v %v", k, err)
	}
	for name, m := range map[string]map[string]string{
		"unknown mode": {"ORPHERA_KERBEROS": "enforce"},
		"no realm":     {"ORPHERA_KERBEROS": "log"},
		"bad realm":    {"ORPHERA_KERBEROS": "log", "ORPHERA_KERBEROS_REALM": "lower case"},
	} {
		if k, err := KerberosFromEnv(env(m)); k != nil || err == nil {
			t.Errorf("%s: started (%v)", name, err)
		}
	}
	// Realm given, keytab missing: the agent must not start.
	m := map[string]string{"ORPHERA_KERBEROS": "log", "ORPHERA_KERBEROS_REALM": "R.COM", "ORPHERA_KEYTAB": "/nonexistent/keytab"}
	if k, err := KerberosFromEnv(env(m)); k != nil || err == nil {
		t.Errorf("no keytab: started (%v)", err)
	}
}

// A ticket is named in the log and decides nothing: K1.
func TestAdmitNamesTheTicketAndRefusesNothingOnIt(t *testing.T) {
	var buf bytes.Buffer
	log.SetOutput(&buf)
	defer log.SetOutput(os.Stderr)
	defer EnableKerberos(nil)

	EnableKerberos(krbWith(&fakeVerifier{principal: "alice@R.COM"}))
	if _, err := admit(ctxWithTicket([]byte("a")), "/orphera.common.Agent/Install"); err != nil {
		t.Fatalf("refused: %v", err)
	}
	if !strings.Contains(buf.String(), "krb=alice@R.COM groups=orphera-deployers,staff") {
		t.Errorf("log: %s", buf.String())
	}

	buf.Reset()
	EnableKerberos(krbWith(&fakeVerifier{err: errors.New("clock skew too great")}))
	if _, err := admit(ctxWithTicket([]byte("a")), "/orphera.common.Agent/Install"); err != nil {
		t.Fatalf("a rejected ticket changed the decision: %v", err)
	}
	if !strings.Contains(buf.String(), "krb=REJECTED(") || !strings.Contains(buf.String(), "clock skew too great") {
		t.Errorf("log: %s", buf.String())
	}

	buf.Reset()
	EnableKerberos(nil)
	if _, err := admit(ctxWithTicket([]byte("a")), "/orphera.common.Agent/Install"); err != nil || strings.Contains(buf.String(), "krb=") {
		t.Errorf("Kerberos off: %v, log %s", err, buf.String())
	}
}
