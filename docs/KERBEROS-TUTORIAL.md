<!-- SPDX-License-Identifier: Apache-2.0 -->
# Tutorial: using Kerberos tickets for agent actions

This tutorial takes one node from "roles come only from client certificates" to "roles come from FreeIPA groups, by
Kerberos ticket", and shows how to see what each agent decides at every step. It uses the lab's names (realm
`LJALBINSON.COM`, node `bao1`, users `ktest` and `admin`); replace them with yours. The reasons behind the design are in
[KERBEROS-AUTHZ-DESIGN.md](KERBEROS-AUTHZ-DESIGN.md); the roles themselves are explained in the README under *Access
control*. You should know what a node, the agent and `access.yaml` are ([GETTING_STARTED.md](GETTING_STARTED.md)).

## The idea in one minute

Without Kerberos, the role of a call is the `OU` of the caller's client certificate (`orphera issue-client-cert --role`).
With Kerberos, a caller who has a ticket (`kinit`) sends it with each call. The agent checks the ticket against the
node's own host keytab, takes the caller's IPA groups on the node (`id -Gn`), and maps each group to a role with the
`kerberos_group` lines of the node's policy. The roles come from IPA, so adding someone to a group changes what they may
do on every node at once, with no certificate to reissue.

Each node has a **mode**, and you move nodes one at a time:

| Mode | A call with a ticket | A call without a ticket |
|---|---|---|
| `off` | The ticket decides nothing | Role from the certificate |
| `accept` | Roles from the caller's groups | Role from the certificate |
| `required` | Roles from the caller's groups | Refused |

In `accept`, a ticket that is sent but not accepted (expired, wrong realm, revoked principal) is refused, never ignored.
A caller in several groups holds all their roles, and a call is allowed when any one of them allows it. The certificate
is always still needed for the connection itself.

## What you need

- A FreeIPA realm, and each node you move is an IPA client (it has `/etc/krb5.keytab` and resolves IPA groups with SSSD).
- Agents that can check tickets: the Go agent 0.1.238 or later built with Kerberos (`make GOTAGS=krb` in `agent-go`),
  or the Scala agent 0.1.239 or later (no special build; it uses the JDK's own Kerberos). `orphera whoami` needs
  0.1.240 or later.
- Nodes that already require client certificates (`orphera issue-certs --nodes bao1 --ssh-user localadmin
  --client-auth`). An agent refuses to start with a Kerberos policy otherwise.
- On the control host, `kinit`. The orchestrator reads the ticket through the JDK, so use a ticket cache the JDK can
  read; if your system default is a keyring, use a file cache (`export KRB5CCNAME=FILE:/tmp/krb5cc_$(id -u)`).

## Step 1. Make the IPA groups

`manifests/ipa_orphera_roles.scala` makes three groups, `orphera-viewers`, `orphera-deployers` and `orphera-admins`, and
puts the users you name in them. Make the users first on the IPA server (`ipa user-add ktest --first=... --last=...
--password`), then:

```
export IPA_ORPHERA_VIEWERS=ktest
orphera apply manifests/ipa_orphera_roles.scala --check
orphera apply manifests/ipa_orphera_roles.scala
```

A second run changes nothing. The lab's `admin` is in `orphera-admins` by default.

One trap: a user who also has a local account of the same name on a node (`localadmin` on the lab nodes) is looked up
in `/etc/passwd` there, so their IPA groups do not show on that node. Use IPA users that have no local account for
roles.

## Step 2. Turn ticket checking on in the agent

```
utils/set-agent-kerberos.sh --nodes bao1 --realm LJALBINSON.COM
```

This sets `ORPHERA_KERBEROS=on` and `ORPHERA_KERBEROS_REALM` in `/etc/orphera-agent/agent.env` and restarts the agent.
With no policy on the node, nothing is refused yet; the agent only starts naming the caller. `--off` undoes it.

## Step 3. See who the agent thinks you are

```
unset ORPHERA_KERBEROS
orphera whoami --nodes bao1
```
```
[bao1] client=CN=orphera-orchestrator@scala0 allowed
```

That is the agent's own log line for your call: no ticket, so only the certificate. Now send a ticket:

```
export ORPHERA_KERBEROS=1
kinit ktest
orphera whoami --nodes bao1
```
```
[bao1] client=CN=orphera-orchestrator@scala0 krb=ktest@LJALBINSON.COM groups=ktest,orphera-viewers allowed
```

The principal and groups are what the node resolved. If `krb=` is missing, the ticket was not sent (check
`ORPHERA_KERBEROS=1` and `klist`). If the groups are missing the one you expect, SSSD on the node does not see them yet.
`orphera whoami` works even when your calls are being refused, which is when it matters. It shows the roles and the
decision once a policy exists (step 5). The same line is in the node's journal for every call (`journalctl -u
orphera-agent`), and `orphera audit-log --limit 3 --full` on the control host records `krb` and `groups` too.

## Step 4. Say which group gives which role

In `access.yaml`, beside `inventory.yaml`, uncomment and edit the `kerberos:` section:

```yaml
kerberos:
  realm: LJALBINSON.COM
  mode: off              # the default for nodes not listed below
  groups:
    orphera-viewers: viewer
    orphera-admins: admin
  nodes:
    accept: [bao1]
```

The roles (`viewer`, `admin`, ...) are the ones already defined under `roles:` in the same file. `mode: off` is read as
the word, not a boolean. A node with no `nodes:` entry gets the default mode.

## Step 5. Place the policy in `accept` mode

```
orphera issue-policy --nodes bao1 --dry-run
orphera issue-policy --nodes bao1 --ssh-user localadmin
```

The dry run prints the policy lines for the node, including `kerberos_realm`, `kerberos_mode accept` and one
`kerberos_group` line for each group that gives a role that applies on that node. A node whose groups give it no role is
an error. Then try the three kinds of caller:

```
kinit ktest                                   # a viewer
orphera whoami --nodes bao1                   # ... krb=ktest@... groups=ktest,orphera-viewers as viewer allowed
orphera run --nodes bao1 -- id                # refused, in the agent's words: viewer may not run commands
kinit admin
orphera run --nodes bao1 -- id                # allowed: orphera-admins gives admin
unset ORPHERA_KERBEROS
orphera run --nodes bao1 -- id                # no ticket: the certificate's role, as before
```

When the control host can resolve the caller's groups (it is itself an IPA client), the orchestrator refuses the viewer's
`run` before contacting any node ("ktest (viewer) may not run commands (access.yaml); no node was contacted"). When it
cannot, which is the case on scala0 at present, that early check says nothing and the agent's refusal is the one you see.
A viewer needs the `observe` operation to use `apply --check`; the `viewer` role in `access.yaml` has it.

## Step 6. Move the node to `required`

Do this only after `accept` has run for a while and everyone who works on the node has a ticket path. A person uses
`kinit` and `ORPHERA_KERBEROS=1`. A job with no person (cron, a pipeline) needs an IPA account of its own with a keytab,
in the group of the narrowest role it needs, and runs `kinit -kt <keytab> <account>` first. That recipe is not yet tried
on the lab.

Edit `access.yaml`:

```yaml
  nodes:
    required: [bao1]
```

```
orphera issue-policy --nodes bao1 --dry-run
orphera issue-policy --nodes bao1 --ssh-user localadmin
unset ORPHERA_KERBEROS
orphera facts --nodes bao1
```

The last command is now refused before any node is contacted: "this node requires a Kerberos ticket and this run
carries none (kinit, then ORPHERA_KERBEROS=1)". With a ticket, calls are decided by groups as in `accept`.

**If everyone is locked out** (IPA down and tickets expired, or a group emptied by mistake), go back without the agent:

```
orphera issue-policy --nodes bao1 --ssh-user localadmin --remove
```

This goes over SSH like the first placement, so the policy cannot lock it out. `ORPHERA_ACCESS_CHECK=off` only turns
off the orchestrator's early advice, never what an agent decides.

## Revoking a principal

`revoked:` in `access.yaml` takes principals as well as certificate serial numbers:

```yaml
revoked: ["mallory@LJALBINSON.COM"]
```

Place the policy again (`orphera issue-policy`) and that principal's tickets are refused on those nodes.

## Testing it end to end

`manifests/test_kerberos.sh` runs steps 5 and 6 on one node for you: it makes temporary ticket caches for a viewer and
an administrator, puts the node on `accept` and then `required` through a temporary change to `access.yaml` (put back
however the script ends), checks 13 outcomes and removes the policy. Run it from `orphera-pkg`:

```
manifests/test_kerberos.sh
KRB_TEST_NODE=bao0 manifests/test_kerberos.sh
```

It asks once for the viewer's password and reads the administrator's from the secret `ipa/admin`. The settings it reads
are listed at the top of the script.

## Things that surprise people

- **A leftover `export ORPHERA_KERBEROS=1`** sends the ticket on every call, including `deploy-agent`. If the agent on
  the node is broken, that makes the deploy fail too. `unset ORPHERA_KERBEROS` first, deploy, then set it again. It also
  changes some test counts (`OperatorCheck` shows 9 checks instead of 10).
- **Same version needs `--force`.** Redeploying an agent of the version it already runs: `orphera deploy-agent --nodes
  bao0 --force`. Use `--scala` for a Scala agent; the Go agent is the default.
- **Groups come from the node.** The roles are those of `id -Gn <user>` on the node, not on the control host. A group
  change shows after the node's SSSD cache refreshes, and the agent keeps its own lookup for 60 seconds.
- **Clocks.** Kerberos fails when the clocks differ by more than a few minutes. Check `chronyc tracking` on both ends if
  tickets are refused for no clear reason.
- **A ticket is for one node.** The agent checks a ticket for `host/<its own name>`; the orchestrator gets one for each
  node it calls, so `klist` shows several `host/...` tickets after a run.
- **Certificates stay.** In `required` the certificate's role is not used, but the certificate must still be valid and
  not revoked. Removing `issue-client-cert --role` is a separate, later decision.

## Where to look next

- [KERBEROS-AUTHZ-DESIGN.md](KERBEROS-AUTHZ-DESIGN.md): how a call is authenticated, the decision table, the rollout
  steps K1 to K5, and the open points.
- [ACCESS-CONTROL-DESIGN.md](ACCESS-CONTROL-DESIGN.md): the roles, operations and `paths` the groups map onto.
- `access.yaml`: the commented `kerberos:` example.
