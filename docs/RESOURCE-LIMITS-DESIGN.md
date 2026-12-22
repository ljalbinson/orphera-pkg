<!-- SPDX-License-Identifier: Apache-2.0 -->
# Orphera: limits on what a role may change with `apply-*` (design)

Status: design, agreed. L1 (the built-in refusals, agents 0.1.244, Go and Scala) is built and lab-tested (`manifests/test_access_limits.sh`, 16 of 16 on tst39). L2 and L3 (the `limits:` of a role, agents 0.1.245) are built together, since a limit that is parsed but not enforced would give a false sense of safety, and lab-tested (`manifests/test_name_limits.sh`, 16 of 16 on tst39 with the Go agent). L4 is built for `apply-database` (agents 0.1.247, Go and Scala; see *L4, apply-database*) `apply-containers` (agents 0.1.248; see *L4, apply-containers*, lab-tested, `manifests/test_container_limits.sh`, 15 of 15 on tst13 with the Go agent, 2026-12-22) and `apply-rabbit` (agents 0.1.249; see *L4, apply-rabbit*, lab-tested, `manifests/test_rabbit_limits.sh`, 27 of 27 on tst10 with the Go agent, 2026-12-22). `apply-database` is lab-tested (`manifests/test_database_limits.sh`, 22 of 22 on tst3 with the Go agent, 2026-12-22); the other kinds are still the survey below. It extends `docs/ACCESS-CONTROL-DESIGN.md` (roles, operations, `paths`) and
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

where `kind` is one of `users`, `groups`, `usergroups`, `packages`, `units`, `databases`, `sqlusers`, `containers`, `images` (the last four are L4), and a pattern is a name, or a name with `*`
at the end (`deploy-*`). Meaning:

| Kind | Limits |
|---|---|
| `users` | the account names `apply-access` may create, change or delete |
| `groups` | the group names it may create, change or delete |
| `usergroups` | the supplementary groups it may give a user (always minus the built-in list above) |
| `packages` | the package names `apply-software` may install or remove |
| `units` | the systemd units it may enable, disable, start, stop or restart |
| `databases` | the databases `apply-database` may make or drop (the `databases` of an `Ensure` or a `Drop`) |
| `sqlusers` | the database users it may make, set the password of or drop (the `user` of an `Ensure`, a `Drop` or an `EnsureSqlUser`) |
| `containers` | the containers `apply-containers` may remove |
| `images` | the image references it may pull or remove; the only kind whose patterns take a `/` |

As with `paths`, a role with no `limit` line for a kind is not limited for that kind. What the agent does with several
roles, and the other rules (decided while building L2 and L3, so these are the behaviour):

- A caller with several roles may do what any role **that may make the call** allows. A role without the operation
  (`apply-software` for an `ApplySoftware` call) has no say, so it cannot make the call unlimited by having no line.
- The limits apply to every role that has them, `all` included (as `paths` does). The built-in refusals of L1 are the
  ones a role with `all` is exempt from. A role that has `all` and a `limits:` is allowed by `issue-policy`.
- `users` covers every action on the account: create, change, delete, and adding or removing an authorized key (a key is
  a way to log in as that user). `usergroups` covers the primary `group` and the supplementary groups of a created or
  changed user. Mount actions are not covered (`paths` limits them), nor `daemon-reload`.
- A pattern is a name made of letters, digits and `_ . @ : + ~ -`, with `*` allowed once, at the end. `*` alone is
  refused (it limits nothing), as are a second `*`, a `/`, a space, an empty list and a second line for the same role and
  kind. A name must match exactly (case-sensitive): the pattern `chronyd.service` does not allow the unit `chronyd`.
- `limit` for a kind the role has no operation for (`packages` with no `apply-software`, say) is an error in
  `orphera issue-policy`, not in the agent's parser (which accepts what it is given).
- `orphera issue-policy` prints a warning for each role without `all` or `run` that has `apply-access` or
  `apply-software` and no limit for some kind of them, and `policy-info` shows the `limit` lines a node holds.

`access.yaml` gets a matching key:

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

which `issue-policy` writes as one line per kind after the role's line:

```
limit deployer users ceph
limit deployer usergroups ceph
limit deployer packages ceph-*,chrony
limit deployer units ceph-*,chronyd.service
```

## Where it is checked

The agent, before any action of the call runs, as `ApplyAccess` already does for paths: every action is checked first,
and a refusal refuses the whole call, so a description is never half-applied for a policy reason. The Go agent
(`policy.go`, `applyaccess.go`, `applysoftware.go`) and the Scala agent (`Policy.scala`, its apply handlers) take the same
rules from the shared case table, as for Kerberos.

The refusal says the role, the limit and the name, one wording per kind (the same in both agents): `role 'deployer' may install or remove only the packages ceph-*, chrony; openssh-server is not one of them`, `... may control only the units ...`, `... may change only the users ...`, `... may change only the groups ...`, `... may give a user only the groups ...`. When the caller has several roles that may make the call, each role's refusal is named, joined with `; `. It is logged in the agent's journal as the path refusals are.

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

Version gating follows `MinAgentForKerberos`: a policy with `limit` lines is placed only on agents that know them (`AccessPolicy.MinAgentForLimits`, 0.1.245 for Go and Scala). An older agent cannot parse the line and refuses every call, so `issue-policy` stops with a message before placing it.

## L4 survey: the other apply kinds (proposal, not built)

What each remaining kind can act on, what that reaches, and what I would add. "Built-in" means a refusal for any role
without `all`, as L1 does for users; "limit" means a new kind of `limits:` list, as L3 does for packages.

| Operation | Acts on | What a role can reach today | Proposal |
|---|---|---|---|
| `apply-database` | databases, the user of a database, global-privilege SQL users | `EnsureDatabases` gives the named user all privileges on each database named, and `DropDatabases` drops any: `mysql` is a name it accepts. `EnsureSqlUser` sets a password for any user at any host: `root` at `localhost` is a name it accepts. Either is root on the database server, and with it every service's data. | Built-in: refuse the system databases (`mysql`, `sys`, `performance_schema`, `information_schema`) and the users `root`, `mariadb.sys` and `mysql`. Limit: `databases`, `sqlusers`. |
| `apply-containers` | containers to remove, images to remove or pull | `PullImage` takes any reference on any registry, and an image the node pulls runs as root when a container uses it; `RemoveContainer` removes any container, `mariadb` and `rabbitmq` included. | Limit: `containers` (names), `images` (references; a trailing `*` makes a registry or repository prefix, `quay.io/openstack.kolla/*`). No built-in. |
| `apply-rabbit` | a vhost and its user | Makes any vhost and any user with full permissions on it, with a password the caller gives; the broker's `guest` is a name it accepts. | Limit: `vhosts`, `rabbitusers`. Built-in: refuse the user `guest`. |
| `apply-keystone` | a service user, its project, roles, services and endpoints, a domain | `Ensure` sets the password of the named user again each time and gives it the admin role in its project: with the name `admin` that is the cloud's administrator. `Remove` deletes a user, services, or a whole domain. The request carries the Keystone admin password, so the caller must hold it. | Built-in: refuse the user `admin` and the project `admin`. Limit: `keystoneusers`, `services` (service types). |
| `apply-openstack` | flavors, key pairs, networks, security groups, images | Any flavor id and name, any network or group; images only from files under the role's `paths`. Needs the Keystone admin password in the request. | Limit: `flavors`, `networks`, `securitygroups`, `images` (names). Lower value: what each does is fixed and cloud-level. |
| `apply-ironic` | nodes of a standalone Ironic | Any node name; `deploy` takes any `image_url` and any `configdrive` (code that runs as root on the deployed machine). | Limit: `ironicnodes`, `imageurls` (prefixes). Lower value, and the Go agent only. |

What I would build first, in order, each its own branch, version bump and lab test, as L1 and L2/L3 were:

1. **Database** (built-in refusals and the two limits): the only kind where one name, `mysql` or `root`, gives root on the
   server, and the cheapest to protect.
2. **Containers** (`containers` and `images`): stops a role pulling an arbitrary image and removing the database or
   broker container.
3. **RabbitMQ** (`vhosts`, `rabbitusers`, no `guest`): built, agents 0.1.249.
4. **Keystone, OpenStack, Ironic**: only when a role that holds those operations without `all` exists. Today none does,
   and each needs the cloud's admin password in the request, which is a barrier of its own.

Open points for L4: whether limits on `keystoneusers` and the OpenStack names are worth their parser and test cost before such a
role exists (I would leave them out), and whether the built-in database and Keystone lists belong in the agent as for
groups in L1 (I would put them there: they are the same in both agents and no site will want a role to touch `mysql`).

## L4, apply-database (built, agents 0.1.247)

What the survey proposed, as built (`databaselimits.go` in the Go agent, `DatabaseLimits.scala` and `NameLimits.scala` in the Scala agent, the case table the same in both):

- **Built-in refusals**, for every role without the operation `all`, whatever its limits: a database named `mysql`, `sys`,
  `performance_schema` or `information_schema` (compared without regard to case) in an `Ensure` or a `Drop`, and the
  user `root`, `mariadb.sys` or `mysql` (at any host) in an `Ensure`, a `Drop` or an `EnsureSqlUser`. The lists are in the
  agents, not in the policy: no site wants a role to touch `mysql`. The refusal reads `role 'dbops' may not make this
  change: it makes or changes the system database mysql (a database or account of the server itself; only a role with the
  operation all may make it)`; the other verbs are `drops the system database X`, `sets the password of the database
  account X` and `drops the database account X`.
- **Limits** `databases` and `sqlusers` on a role that has `apply-database`, as `packages` and `units` are for
  `apply-software`: `role 'dbops' may change only the databases app_*, nova; neutron is not one of them` and `... may change
  only the database users app_*, nova; other is not one of them`. An `Ensure` or a `Drop` is checked for each database and
  for its user; an `EnsureSqlUser` for its user only (its privileges are already from a short fixed list). The Scala agent
  has the same action from 0.1.250 (before that it checked the names and then said the action was unknown).
- The order is the built-in check, then the limits, then the call: both before the first action, so a refused call
  changes nothing.
- `issue-policy` refuses an agent older than 0.1.247 for a policy with a `databases` or `sqlusers` line (an older agent
  reads the line as an error and would refuse every call), and warns for a role that has `apply-database`, not `all` or
  `run`, and no limit for those two kinds.
- Open points answered as recommended: no limits on Keystone or OpenStack names yet, and the built-in lists in the agents.
- Lab test: role `dblimitlab` in `access.yaml` on tst3 and `manifests/test_database_limits.sh`. It passed 22 of 22 on tst3 (a Galera node) with the Go agent 0.1.247: a database and user named `dblim_*` made and unchanged on a second apply; `mysql` and `root` refused in the built-in wording; another database name, another user name and an `EnsureSqlUser` refused in the limit's wording, with nothing made; the default role (`all`) not limited. The Scala agent was tried on 2026-12-22 (0.1.249): 21 of 22, the failure being the `EnsureSqlUser` case, which the Scala agent could not do at all then (no typed action and no `sql_user` read, so the orchestrator fell back to a script that needs `run`); it has both from 0.1.250, and the test passed 22 of 22 on the Scala agent 0.1.250 the same day. The containers (15 of 15) and rabbit (27 of 27) tests passed on the Scala agent.

## L4, apply-containers (built, agents 0.1.248)

Limits only, as the survey proposed: no container or image name is root by itself, so there is no built-in refusal.
Code: `containerlimits.go` in the Go agent, `NameLimits.containerNeeds` in the Scala agent.

- `containers` limits `RemoveContainer`; `images` limits `PullImage` and `RemoveImage`. A refusal reads `role 'ctr' may
  remove only the containers app-*, bootstrap; mariadb is not one of them` and `role 'ctr' may pull or remove only the
  images quay.io/openstack.kolla/*, localhost/app:1; docker.io/evil/miner:latest is not one of them`.
- An `images` pattern is a reference, or the start of one with `*` at the end (`quay.io/openstack.kolla/*`), made of the
  characters of a reference (letters, digits and `. _ / : @ + -`, starting with a letter or digit). A `containers`
  pattern is a name as for the other kinds, so a `/` in it is refused.
- The reference is matched as it is written in the call, whole or by prefix: a short name such as `mariadb:11` is not
  expanded to a registry before it is compared, and `localhost/app` does not match the pattern `localhost/app:1`
  (write `localhost/app*`, or both). Use fully qualified references in `images` and in the manifests of a role that has them.
- The version gate is now a table (`AccessPolicy.LimitKindMinAgent`): `databases` and `sqlusers` need 0.1.247,
  `containers` and `images` 0.1.248, and `issue-policy` names the kinds and the version when it refuses an older agent.
- Lab test: role `ctrlimitlab` in `access.yaml` on tst13 and `manifests/test_container_limits.sh`. An allowed pull is
  covered by the unit tests only: the lab test needs no registry.

## L4, apply-rabbit (built, agents 0.1.249)

A built-in refusal and two limits. Code: `rabbitlimits.go` in the Go agent, `RabbitLimits.scala` and
`NameLimits.rabbitNeeds` in the Scala agent.

- Built in: a role without the operation `all` is refused the broker's own account `guest`, for `EnsureRabbitAccount`
  (it sets the password, and gives the account full permissions on a vhost) and for `DropRabbitAccount`, whatever its
  limits. The comparison is exact: RabbitMQ names are case-sensitive, so `Guest` is another user. The refusal reads
  `role 'rmq' may not make this change: it sets the password of the broker account guest and gives it permissions
  (an account of the broker itself; only a role with the operation all may make it)`. It comes before the limits are
  read and before anything is changed.
- `vhosts` and `rabbitusers` limit both actions. A refusal reads `role 'rmq' may change only the RabbitMQ vhosts app_*,
  nova; cinder is not one of them` (and `... the RabbitMQ users ...`). The patterns are names as for the users and
  groups kinds, so a `/` is refused in a pattern: the default vhost `/` can never be matched, and a role with a
  `vhosts` limit cannot touch it. A role with no `vhosts` line is not limited for vhosts, `/` included.
- The version gate: `vhosts` and `rabbitusers` need 0.1.249 (`AccessPolicy.LimitKindMinAgent`). The built-in refusal of
  `guest` is in the agent from 0.1.249 and applies to every role without `all`, with or without `limits:`; an older
  agent does not have it.
- Lab test: role `rmqlimitlab` in `access.yaml` on tst10 and `manifests/test_rabbit_limits.sh`. The test never sends
  `guest` to the broker as the administrator.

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
