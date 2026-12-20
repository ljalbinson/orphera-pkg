<!-- SPDX-License-Identifier: Apache-2.0 -->
# Orphera: limits on what a role may change with `apply-*` (design)

Status: design, agreed. L1 (the built-in refusals, agents 0.1.244, Go and Scala) is written, not yet compiled (Scala) or run on the lab; L2 to L4 are not built. It extends `docs/ACCESS-CONTROL-DESIGN.md` (roles, operations, `paths`) and
`docs/KERBEROS-AUTHZ-DESIGN.md` (roles from IPA groups).

## The problem

A role without `run` is meant to be less than root. The typed `apply-*` operations let it change a node without a shell,
but some of them reach root all the same. What a role can do today, by operation:

| Operation | Limited by `paths` today | What is not limited |
|---|---|---|
| `apply-files`, `apply-certs`, `apply-fetch`, `observe`, `copy`, `check-file`, `fetch` | Yes, every file the call names | |
| `apply-access`, files part | Yes: `authorized_keys` of the named user, `/etc/fstab`, mount points | |
| `apply-access`, users and groups | No | `create_user` takes any `uid` (0 included) and any supplementary `groups` (`sudo`, `wheel`, `docker`, ...); `modify_user`, `delete_user`, group changes name any user or group |
| `apply-software` | No | Any package at any version (its maintainer scripts run as root); any unit enabled, started or stopped |
| `apply-containers`, `-database`, `-rabbit`, `-keystone`, `-openstack`, `-ironic` | Only the image file of `apply-openstack` | What each may do is fixed by its typed actions, but not which names it may act on |

A role that has `apply-access` or `apply-software` and a `paths` line is therefore still root: it can make a uid 0 user, or
install a package. `paths` does not help, because those calls name no file. This is the gap, and it makes a "narrow" role
look safer than it is.

## What this design adds

Two things, one default-safe and one opt-in.

### 1. Built-in refusals for any role without `all`

Some changes are root by definition, and no role without `all` has a use for them. The agent refuses them whatever the
policy says, with a message naming the rule:

- a user created or modified with uid 0, or a user whose uid is changed to 0;
- a user created or modified into a privileged group: `root`, `sudo`, `wheel`, `adm`, `shadow`, `disk`, `docker`, `lxd`,
  `libvirt`, `kvm` (the list is in the agent and in the policy parser's tests, and is the same in Go and Scala);
- an authorized key added for a uid 0 user (also reached by `paths` today, but only when a `paths` line exists; removing a key is not refused);
- a deleted or modified user that is uid 0, a deleted or modified group that is gid 0 (by name or by number), and a group made or renamed to gid 0. The agent runs as root, so its own account is covered by the uid 0 rule.

A role with `all` is not limited, and neither is a node with no policy. A caller with several roles is limited only when none of them has `all`. This is a code change only: no policy line, no new syntax. The refusal reads `role 'applier' may not make this change: it creates a user with uid 0 (a root-equivalent change; only a role with the operation all may make it)`, in both agents, before any action of the call runs.

### 2. Allow-lists per role, in the policy

One new line, same shape as `paths`:

```
limit <role> <kind> <pattern>[,<pattern>...]
```

where `kind` is one of `users`, `groups`, `usergroups`, `packages`, `units`, and a pattern is a name, or a name with `*`
at the end (`deploy-*`). Meaning:

| Kind | Limits |
|---|---|
| `users` | the account names `apply-access` may create, change or delete |
| `groups` | the group names it may create, change or delete |
| `usergroups` | the supplementary groups it may give a user (always minus the built-in list above) |
| `packages` | the package names `apply-software` may install or remove |
| `units` | the systemd units it may enable, disable, start, stop or restart |

As with `paths`, a role with no `limit` line for a kind is not limited for that kind, and a caller with several roles
may do what any of them allows. A role that has `apply-access` or `apply-software` with no `limit` line for the kind is
legitimate (the lab's `admin` is one), so the policy cannot refuse it, but `orphera issue-policy` prints a warning for it
and `orphera policy-info` shows it. `access.yaml` gets a matching key:

```yaml
roles:
  deployer:
    allow: [facts, version, observe, apply-software, apply-access]
    nodes: [group:ceph]
    limits:
      packages: [ceph-*, chrony]
      units: [ceph-*, chronyd.service]
      users: [ceph]
      usergroups: [ceph]
```

## Where it is checked

The agent, before any action of the call runs, as `ApplyAccess` already does for paths: every action is checked first,
and a refusal refuses the whole call, so a description is never half-applied for a policy reason. The Go agent
(`policy.go`, `applyaccess.go`, `applysoftware.go`) and the Scala agent (`Policy.scala`, its apply handlers) take the same
rules from the shared case table, as for Kerberos.

The refusal says the role, the name and the limit: `role 'deployer' may install only ceph-*, chrony; openssh-server is
not one of them`. It is logged in the agent's journal as the path refusals are.

The orchestrator's early check (`AccessPolicy.earlyRefusal`) does not look inside a description today beyond naming the
calls its kinds need, and this design does not change that: the agent's refusal is the one reported. Teaching the early
check to read the resources of a description is possible later, since the description is known before any node is called.

## Rollout

1. **L1, built-in refusals** (item 1 above): Go agent first, with tests, then the Scala agent. Nothing to configure. Check on a node that every existing
   lab description still applies as `admin`, and that a role with `apply-access` is refused a uid 0 user.
2. **L2, `limit` lines**: the shared parser in `Policy.scala`, the Go parser, `issue-policy` (writes the lines for the node,
   refuses an agent that predates them, as it does for `paths`), `access.yaml` keys, `policy-info`.
3. **L3, handlers**: `apply-access` and `apply-software` check the limits; a lab test on one node with a narrow
   role: allowed names pass, others are refused, and nothing is changed by a refused call.
4. **L4, the other apply kinds** (`apply-containers`, `-rabbit`, `-database`, `-keystone`, `-openstack`, `-ironic`): decide
   from use whether a limit on the names they act on (an image, a database, a user) is worth a kind of its own. Not
   planned until L1 to L3 are in use.

Version gating follows `MinAgentForKerberos`: a policy with `limit` lines is placed only on agents that know them.

## Tests

- Go and Scala, one shared case table: the built-in list, uid 0 in each of its spellings (`0`, `00`), a group list with
  one privileged name among several, patterns with and without `*`, a caller with two roles, a role with no `limit` line.
- Handler tests: a refused call changes nothing (no `useradd`, no package manager run), asserted in the test, and
  the refusal's text asserted too, so a provoked refusal does not show as an error in a passing run.
- Lab: a role with narrow limits on one node, tried by ticket and by certificate.

## What this does not do

- A role with `apply-files` and a wide `paths` can still write `/etc/sudoers.d`; `paths` is the control for that, and
  the lab's narrow roles show it works. This design does not change it.
- A package or unit on the allow-list is trusted: a package's maintainer scripts run as root, so the list must name
  packages you would let that role install as root.
- `run` and `all` remain root, as before.

## Open points (I would decide them as listed unless told otherwise)

1. The built-in group list: the names above, extended per distribution if a lab node needs it (Rocky and Ubuntu differ on
   `sudo`/`wheel`). It is a list in code, not in the policy.
2. Patterns: a trailing `*` only. No regular expressions in the policy; a name that needs more is listed in full.
3. `limit` for a kind a role has no operation for is an error in `issue-policy` (a typo guard), as `paths` for an undefined
   role is.
4. Whether L1 is a patch release by itself: it can change behaviour for a non-admin role that today creates a user in
   `docker` or `sudo`. I would ship it alone and note it in the changelog.
