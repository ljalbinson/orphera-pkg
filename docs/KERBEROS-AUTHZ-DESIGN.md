# Orphera: Kerberos identity for agent actions (design)

Status: design, decisions taken. K1 (identity logged) is built and tested on the lab. K2 (roles from IPA groups, accept and required, in the Go agent and issue-policy) is built and tested on the lab. K3 (the orchestrator: early refusals by ticket and groups, principal in the audit log) is built and tested on the lab. K4 (the Scala agent, version 0.1.239) is built and tested on the lab (bao1). K5 (`required`: the early refusal and `manifests/test_kerberos.sh`) is written, not yet run on the lab. `orphera whoami` (agents 0.1.240) is written, not yet compiled or run on the lab. It extends `docs/ACCESS-CONTROL-DESIGN.md`, which is built (operator
certificates with a role in the subject, the policy file at the agent, typed actions). Read that first.

## Summary

Today an operator's identity is a client certificate signed by the lab CA, with the role in the certificate's `OU`.
FreeIPA now exists in the lab, and every node is an IPA client. This design makes the operator's **Kerberos identity**
the identity the agent acts on, and takes the **role from the operator's FreeIPA groups**:

- The operator runs `kinit alice` on the control host. Each call to an agent carries a Kerberos service ticket for
  `host/<node fqdn>@LJALBINSON.COM` in the call metadata.
- The agent checks the ticket with the node's own host keytab (`/etc/krb5.keytab`, which `ipa-client-install` already
  put there). No new principals or keytabs to distribute.
- The agent finds the operator's groups on the node through SSSD, maps a group such as `orphera-deployer` to a role, and
  then applies the existing policy (operations, paths) exactly as it does for a certificate role.
- TLS stays for transport and for the existing certificate path. The shared token stays as a second factor.
- It is **per node and beside certificates** at first: a node accepts a ticket in addition to a certificate role until
  it is set to `required`, which switches the certificate's role off for that node.

What this gives that certificates do not: one place (IPA) to add and remove a person and change their role, no 30-day
certificate to renew, a ticket that expires in hours, and an audit line that names the person as IPA knows them.
What it does not change: a role with `run` is still root on the node (see ACCESS-CONTROL-DESIGN, "What this gives up").

## Decisions taken

1. Kerberos provides identity and roles, from FreeIPA groups, mapped to roles in `config/access.yaml`.
2. It rolls out per node, beside the certificate roles, and the certificate role is switched off per node later.

## How a call is authenticated

**Client (orchestrator).** The orchestrator takes the operator's credentials from the ticket cache (`KRB5CCNAME`, default
`FILE:/tmp/krb5cc_<uid>`), asks for a service ticket for `host/<node fqdn>`, builds an AP-REQ and puts it in the gRPC
metadata `orphera-krb: <base64>`. The service ticket is cached per node for the life of the run. For the Scala
orchestrator this is JGSS (`GSSManager`, mechanism krb5), part of the JDK. Constraint to check on scala0: Java reads
`FILE:` caches but not `KCM:` or `KEYRING:` ones, so scala0 must use a `FILE:` default cache (`default_ccache_name` in
`/etc/krb5.conf.d/`). Ubuntu defaults to `FILE:`; Rocky 9 defaults to `KCM:`.

**Server (agent).** The interceptor that checks the token and the certificate reads `orphera-krb`, verifies the AP-REQ
against the host keytab, and obtains the client principal (`alice@LJALBINSON.COM`).

- Go agent: a pure-Go Kerberos library (`github.com/jcmturner/gokrb5/v8`: keytab, `service.VerifyAPREQ`, replay cache).
  The agent is built with `CGO_ENABLED=0`, so no `libgssapi` and no cgo. This adds one module dependency, which I cannot
  fetch or compile in my sandbox; it is first compiled on scala0.
- Scala agent: JGSS acceptor with a JAAS `Krb5LoginModule` (`isInitiator=false`, `useKeyTab=true`,
  `keyTab=/etc/krb5.keytab`, `storeKey=true`). The JDK keeps its own replay cache.
- **Replay.** An AP-REQ holds a timestamped authenticator valid for a few minutes. The agent keeps a replay cache of
  authenticators seen, so a captured header cannot be sent again. TLS already hides the header on the wire; this covers
  a header leaked in a log.
- **Clock.** Kerberos refuses tickets when clocks differ by more than 5 minutes. All nodes run chrony; a clock failure
  is reported as such in the refusal, not as "bad credentials".
- **Streaming calls** (log tail, file transfer) authenticate once, when the stream opens.
- The `orphera-krb` metadata is read only after TLS is up; a node with no keytab entry refuses it with a clear message.

**Unattended runs** (GitLab runner, scheduled applies) use a service principal, for example `orphera-ci@LJALBINSON.COM`
with a keytab on the control host (`kinit -kt`, or a client keytab for JGSS). It belongs to an IPA group like any person,
so its role is as narrow as its job needs. That keytab is a credential of the same weight as `certs/ca.key`; it sits
mode 600 with the other control-host secrets.

## Where the role comes from

1. The agent turns `alice@LJALBINSON.COM` into a local user name (`alice`) and asks SSSD for that user's groups.
   Because the agent is a static `CGO_ENABLED=0` binary, Go's `os/user` reads only `/etc/passwd` and `/etc/group`
   and does not see SSSD. So the agent runs `id -Gn <name>` with a fixed argument list (no shell), after the name has
   been checked against `^[a-z_][a-z0-9_.-]{0,31}$`. The result is cached for 60 seconds per user.
2. `config/access.yaml` maps IPA groups to roles:

   ```yaml
   kerberos:
     realm: LJALBINSON.COM
     groups:
       orphera-viewers:   viewer
       orphera-deployers: deployer
       orphera-admins:    admin
   ```

   The role definitions (`allow`, `nodes`, `paths`) are the ones that exist now; nothing about them changes.
3. A person in several mapped groups holds all of those roles; a call is allowed if **any** of them allows it, and the
   audit line names them all. A person in none is refused with the message "alice has no Orphera role (not in any of
   orphera-viewers, orphera-deployers, orphera-admins)".
4. `orphera issue-policy` already writes the policy to each node. It gains the `kerberos` section, and a per-node mode:

   | mode | meaning |
   |------|---------|
   | `off` | as today: certificate role only (default; a node with no `kerberos` section) |
   | `accept` | a call with a ticket uses the groups' roles; a call without one uses the certificate role |
   | `required` | a call must carry a ticket; the certificate's `OU` is ignored (the certificate still authenticates the transport) |

   `accept` is the rollout state. `required` is what closes the gap: in `accept`, anyone holding an `admin`-role
   certificate (the default role for `client.crt`) bypasses Kerberos, so a node is not under Kerberos control until it is
   `required`.

**Revocation and delay.** Removing someone from an IPA group, or disabling them, takes effect on a node when SSSD's
cache for that user expires (default about 90 minutes; set `entry_cache_timeout` lower on nodes where it matters) and
the agent's own 60-second cache expires. A ticket already held is good until it expires (IPA default 24 hours). For an
immediate cut-off, the existing `revoked` file also accepts principals (one per line, `alice@LJALBINSON.COM`), placed
by `issue-policy`. Both delays are inherent to Kerberos and are the price of not renewing certificates.

## What changes in the code

**Go agent** (`agent-go/internal/agent`): `auth.go` gets a Kerberos path beside `peerCertificate`: `Identity` is
`{Operator, Roles, Source: cert|krb}`; `Decide` takes the identity instead of a certificate; `policy.go` parses the
`kerberos` block (realm, mode, group→role) and `RolesOf(identity)`; a new `groups.go` (the `id -Gn` lookup and cache);
`krb.go` (keytab, AP-REQ verification, replay cache). The method→operation table and path checks are untouched.

**Scala agent**: the same, in its own interceptor, with the same policy parser and the same test cases.

**Orchestrator**: `CurrentOperator` learns a second source: with a ticket present, the operator is the principal's
short name and the role set is looked up locally if scala0 is itself an IPA client (it should be; `id -Gn` gives the
groups); the early refusals ("alice (deployer) may not run commands") then work as now. If scala0 is not an IPA client,
early refusals are skipped and the agent's refusal is the one reported, as already happens for Scala manifests. A new
`Kerberos.scala` builds the AP-REQ per node. `ORPHERA_OPERATOR` and `certs/operators/` keep working for nodes in `off`
or `accept` mode.

**CLI**: `orphera issue-policy` (the `kerberos` block and per-node mode), `orphera policy-info` (shows each node's mode
and group→role map, so a node left on an older policy shows), `orphera whoami --nodes ...` (new, read-only: asks each
agent what identity and roles it sees for this ticket, which is the first thing to run when something is refused).

**Audit**: the per-call journal line and the orchestrator audit log record `operator`, `roles`, `source` (cert or krb),
method, and allowed or refused.

**FreeIPA**: a manifest `manifests/ipa_orphera_roles.scala` creates the groups (`orphera-viewers`, `orphera-deployers`,
`orphera-admins`) and puts the lab's first operator in `orphera-admins`, using the `ipa` commands as the existing IPA
manifests do. Optional: an IPA service principal for CI.

## Rollout

1. **K1, identity only.** Go agent verifies tickets and logs the principal and its groups per call; allows everything,
   as step 1 of the access-control rollout did. Check that tickets verify on every node, that the keytab is readable,
   that SSSD groups resolve, and that clocks are fine. `orphera whoami` appears here. Lab-test on two nodes.
2. **K2, roles enforced in `accept` mode.** Policy `kerberos` block, `issue-policy`, group→role. A node with a ticket
   uses the groups; without one it uses the certificate role. Tested on a few nodes with a role that is deliberately too
   wide, then tightened from the journal.
3. **K3, orchestrator side.** `CurrentOperator`, early refusals, audit log, `--check` for a viewer by ticket.
4. **K4, Scala agent** to the same behaviour, checked against the same case table.
5. **K5, `required`** per node, once all operators and the CI principal use tickets. The certificate roles stay in code
   until the last node is `required`; removal of `issue-client-cert --role` is a separate, later decision.

A node that is not an IPA client (none in the lab at present) stays `off`.

## Moving a node to `required` (K5)

`required` takes a node's roles from tickets only; the certificate's role is not used (the certificate must still be
valid and not revoked, since the connection needs it). Do it one node at a time, after `accept` has run for a while.

1. Everyone who works on the node has a ticket path: `kinit`, then `ORPHERA_KERBEROS=1` on the control host. A job that
   runs without a person (a cron, a pipeline) needs an IPA account of its own with a keytab: `ipa user-add svc-orphera
   --first=Orphera --last=Service`, put it in the group whose role it needs (the narrowest that does the job), make its
   keytab with `ipa-getkeytab` on a host that can read it, and have the job run `kinit -kt <keytab> svc-orphera` first (a
   `FILE:` cache, so that the orchestrator's JDK reads it). This recipe is not yet tried on the lab.
2. In `access.yaml` list the node under `kerberos: nodes: required:`, then `orphera issue-policy --nodes X --dry-run`
   and `orphera issue-policy --nodes X`. From the next call, a run with no ticket is refused by the orchestrator before
   any node is contacted ("this caller (no ticket) may not ...: this node requires a Kerberos ticket"), and by the agent
   in its own words if the early check is off or the call comes from elsewhere.
3. Run `manifests/test_kerberos.sh` against a node first (it moves the node to `accept`, then `required`, and puts
   everything back), and the lab's own tests afterwards, as a person with a ticket.

**If everyone is locked out** (IPA is down and tickets have run out, or a group was emptied by mistake) the way back does
not use the agent: `orphera issue-policy --nodes X --ssh-user localadmin --remove` (or put the node back on `accept` in
`access.yaml` and place the policy again) goes over SSH, as the first placement does. The lab's own SSH logins are not
under the policy. `ORPHERA_ACCESS_CHECK=off` only turns off the orchestrator's early advice, never what an agent decides.

The certificate roles stay in the code; removing `orphera issue-client-cert --role` is a separate, later decision.

## Tests

- `policy` unit tests (Go and Scala, one shared case table): a ticket for a person in one group, in two groups, in no
  group; `accept` with and without a ticket; `required` with a certificate admin and no ticket (refused); `off` ignoring a
  ticket; a revoked principal; an unparseable `kerberos` block refuses everything.
- AP-REQ verification against a keytab generated in the test (gokrb5 can build keytabs and tickets in-process), including
  an expired ticket, a wrong service principal, a clock skew, and a replayed authenticator. No KDC needed for these.
- `groups`: the name check and the cache, with `id` replaced by a stand-in.
- One lab script, `manifests/test_kerberos.sh`: tickets for a viewer, a deployer and an admin against two nodes; an
  allowed call and a refused call for each; a person removed from a group and refused after the cache expires; `required`
  refusing a certificate admin. Expected refusals are captured and asserted inside the test, not logged as errors.

## What this gives up

- The control host and IPA become part of the trust root. Whoever can administer IPA groups can grant roles; whoever has
  the KDC's database has every identity. In the certificate design the root was `certs/ca.key`; here it is IPA's
  administrators, which the lab already trusts for logins.
- Two delays on removal (SSSD cache and ticket life), unless the principal is also listed in `revoked`.
- If the IPA servers are down, no new tickets and no group lookups for uncached users. Held tickets keep working to
  expiry; `accept` mode falls back to the certificate role only if the call carries no ticket, so a node cannot be locked
  out in `accept` mode, only in `required`. The lab's IPA has a replica for this reason.
- A new library dependency in the Go agent (gokrb5), and Java's `FILE:` ticket-cache limit on the control host.
- A role with `run` is root; the policy makes it explicit and recorded, not safe.

## Open points (small; I would decide them as listed unless told otherwise)

1. Group names `orphera-viewers`, `orphera-deployers`, `orphera-admins` (plural, `orphera-` prefix).
2. Multiple groups give the union of roles (above), not the most privileged only.
3. The service is the node's `host/<fqdn>` principal, not a dedicated `orphera/<fqdn>` one, to avoid new keytabs.
4. K1 begins with the Go agent and the lab's FreeIPA clients; the Scala agent follows in K4.
