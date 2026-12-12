// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"bytes"
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"os/exec"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"google.golang.org/grpc/metadata"
)

// KerberosKey is the metadata key carrying the caller's Kerberos ticket: the
// base64 of a GSS-API token (RFC 4121 framing) holding an AP-REQ for this
// node's host/<fqdn> principal. docs/KERBEROS-AUTHZ-DESIGN.md.
const KerberosKey = "orphera-krb"

// DefaultKeytab is where an IPA client keeps its host key.
const DefaultKeytab = "/etc/krb5.keytab"

// TicketVerifier checks an AP-REQ against this node's keytab and returns the
// client principal it names ("alice@LJALBINSON.COM"). The real one is in
// krb_gokrb5.go (build tag krb); tests use a stand-in.
type TicketVerifier interface {
	Verify(apReq []byte) (principal string, err error)
}

// KrbIdentity is who a ticket says the caller is.
type KrbIdentity struct {
	Principal string   // alice@LJALBINSON.COM
	User      string   // alice, the name SSSD knows
	Groups    []string // the user's groups on this node
}

// Describe is the log text for the identity.
func (k KrbIdentity) Describe() string {
	return fmt.Sprintf("krb=%s groups=%s", k.Principal, strings.Join(k.Groups, ","))
}

// Kerberos is the node's Kerberos state: how to verify a ticket and how to find
// the caller's groups.
type Kerberos struct {
	Realm    string
	Verifier TicketVerifier
	Groups   *GroupLookup
}

var kerberos atomic.Pointer[Kerberos]

// EnableKerberos turns ticket handling on for this process (nil turns it off).
func EnableKerberos(k *Kerberos) { kerberos.Store(k) }

// KerberosFromEnv builds the node's Kerberos state from the agent's environment.
// ORPHERA_KERBEROS unset or empty: off (nil). "log": tickets are verified and
// the caller named in the log, and nothing is refused on it (K1 of the
// design). ORPHERA_KERBEROS_REALM is required; ORPHERA_KEYTAB defaults to
// /etc/krb5.keytab. A node that is asked for Kerberos and cannot do it does not
// start, rather than running without what was asked for.
func KerberosFromEnv(getenv func(string) string) (*Kerberos, error) {
	mode := getenv("ORPHERA_KERBEROS")
	switch mode {
	case "":
		return nil, nil
	case "log":
	default:
		return nil, fmt.Errorf("ORPHERA_KERBEROS is '%s'; the only value this agent knows is 'log'", mode)
	}
	realm := getenv("ORPHERA_KERBEROS_REALM")
	if !validRealm.MatchString(realm) {
		return nil, errors.New("ORPHERA_KERBEROS is set but ORPHERA_KERBEROS_REALM is missing or not a realm name (for example LJALBINSON.COM)")
	}
	keytab := getenv("ORPHERA_KEYTAB")
	if keytab == "" {
		keytab = DefaultKeytab
	}
	v, err := newKeytabVerifier(keytab)
	if err != nil {
		return nil, err
	}
	return &Kerberos{Realm: realm, Verifier: v, Groups: NewGroupLookup(idGroups)}, nil
}

var validRealm = regexp.MustCompile(`^[A-Z0-9][A-Z0-9.-]{0,254}$`)

// accountName is what a principal's name part may be to be looked up: a plain
// account name, no instance (so not alice/admin) and nothing a command line or
// a path could take as something else.
var accountName = regexp.MustCompile(`^[a-z_][a-z0-9_.-]{0,31}$`)

// UserOf is the account name in a principal of this realm: "alice" for
// "alice@LJALBINSON.COM". Anything else (another realm, an instance such as
// alice/admin, an odd name) is an error.
func UserOf(principal, realm string) (string, error) {
	name, r, ok := strings.Cut(principal, "@")
	if !ok || r != realm {
		return "", fmt.Errorf("principal %q is not in realm %s", principal, realm)
	}
	if !accountName.MatchString(name) {
		return "", fmt.Errorf("principal %q is not a plain account name", principal)
	}
	return name, nil
}

// gssKrb5OID is the DER of 1.2.840.113554.1.2.2, the Kerberos 5 mechanism.
var gssKrb5OID = []byte{0x06, 0x09, 0x2a, 0x86, 0x48, 0x86, 0xf7, 0x12, 0x01, 0x02, 0x02}

// APReqFromGSS takes the AP-REQ out of a GSS-API initial context token
// (RFC 2743 section 3.1): 0x60, a DER length, the mechanism OID, the two-byte
// token id 0x01 0x00, then the AP-REQ. What JGSS's initSecContext produces.
func APReqFromGSS(tok []byte) ([]byte, error) {
	bad := errors.New("not a GSS-API Kerberos token")
	if len(tok) < 2 || tok[0] != 0x60 {
		return nil, bad
	}
	i, n := 2, int(tok[1])
	if n >= 0x80 {
		k := n & 0x7f
		if k == 0 || k > 3 || len(tok) < 2+k {
			return nil, bad
		}
		n = 0
		for _, b := range tok[2 : 2+k] {
			n = n<<8 | int(b)
		}
		i = 2 + k
	}
	if n != len(tok)-i {
		return nil, errors.New("GSS-API token length does not match its contents")
	}
	rest := tok[i:]
	if !bytes.HasPrefix(rest, gssKrb5OID) {
		return nil, errors.New("GSS-API token is not for the Kerberos 5 mechanism")
	}
	rest = rest[len(gssKrb5OID):]
	if len(rest) < 3 || rest[0] != 0x01 || rest[1] != 0x00 {
		return nil, errors.New("GSS-API token does not hold an AP-REQ")
	}
	return rest[2:], nil
}

// Identify is who the call's ticket says the caller is. It returns nil, nil when
// Kerberos is off or the call carries no ticket; an error says why a ticket
// that was sent was not accepted.
func Identify(ctx context.Context, k *Kerberos) (*KrbIdentity, error) {
	if k == nil {
		return nil, nil
	}
	md, ok := metadata.FromIncomingContext(ctx)
	if !ok {
		return nil, nil
	}
	vals := md.Get(KerberosKey)
	if len(vals) == 0 {
		return nil, nil
	}
	raw, err := base64.StdEncoding.DecodeString(vals[len(vals)-1])
	if err != nil {
		return nil, errors.New("the ticket is not base64")
	}
	apReq, err := APReqFromGSS(raw)
	if err != nil {
		return nil, err
	}
	principal, err := k.Verifier.Verify(apReq)
	if err != nil {
		return nil, fmt.Errorf("ticket not accepted: %w", err)
	}
	user, err := UserOf(principal, k.Realm)
	if err != nil {
		return nil, err
	}
	groups, err := k.Groups.Of(user)
	if err != nil {
		return nil, fmt.Errorf("cannot find the groups of %s: %w", user, err)
	}
	return &KrbIdentity{Principal: principal, User: user, Groups: groups}, nil
}

// krbNote is what the call log gets about the caller's ticket, " krb=... ", or
// the reason a ticket was not accepted, or nothing at all when there is no
// ticket.
func krbNote(ctx context.Context) string {
	id, err := Identify(ctx, kerberos.Load())
	switch {
	case err != nil:
		return " krb=REJECTED(" + err.Error() + ")"
	case id != nil:
		return " " + id.Describe()
	}
	return ""
}

// GroupLookup finds a user's groups through the node's own account database
// (SSSD for IPA users) and remembers the answer for a short while. The agent is
// built without cgo, so Go's os/user does not see SSSD; the lookup runs
// `id -Gn <user>` instead.
type GroupLookup struct {
	run func(user string) ([]string, error)
	ttl time.Duration
	now func() time.Time
	mu  sync.Mutex
	hit map[string]groupEntry
}

type groupEntry struct {
	groups []string
	at     time.Time
}

// NewGroupLookup caches run's answers for 60 seconds.
func NewGroupLookup(run func(user string) ([]string, error)) *GroupLookup {
	return &GroupLookup{run: run, ttl: time.Minute, now: time.Now, hit: map[string]groupEntry{}}
}

// Of is the user's groups; user must already have passed UserOf.
func (g *GroupLookup) Of(user string) ([]string, error) {
	if !accountName.MatchString(user) {
		return nil, fmt.Errorf("%q is not a plain account name", user)
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	if e, ok := g.hit[user]; ok && g.now().Sub(e.at) < g.ttl {
		return e.groups, nil
	}
	groups, err := g.run(user)
	if err != nil {
		return nil, err
	}
	g.hit[user] = groupEntry{groups: groups, at: g.now()}
	return groups, nil
}

// idGroups runs `id -Gn -- user`, with a fixed argument list and no shell.
func idGroups(user string) ([]string, error) {
	path, err := exec.LookPath("id")
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, path, "-Gn", "--", user).Output()
	if err != nil {
		return nil, fmt.Errorf("id %s: %w", user, err)
	}
	return strings.Fields(string(out)), nil
}
