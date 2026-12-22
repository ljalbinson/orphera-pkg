# Typed actions: plan for step 4 of the access-control rollout

Status: proposed 2026-11-18. Nothing built. Follows `docs/ACCESS-CONTROL-DESIGN.md` (rollout step 4) and
`docs/APPLY-DESIGN.md`. Steps 1 to 3, path limits and `policy-info` are merged and verified on the lab.

## What it is for

Today `orphera apply` observes a node with one shell script and changes it with `Action.Shell` (a script string run by
`ExecuteCommand`) or `Action.Write` (a file through `CopyFile`). So a role that may `apply` must hold `run`, which is a
root shell, and `apply --check` needs `run` too. Typed actions replace the scripts with messages the agent interprets
itself. A role can then hold `apply` without `run`, and a viewer can run `--check`.

## What it does not give

It separates "may run an arbitrary script" from "may bring a node to a declared state". It does not make `apply` safe to
hand to anyone, because several kinds are privileged by nature: an `authorized_key` for root is a root login, a `file`
under `/etc/cron.d` or `/etc/sudoers.d` is a root shell, a package's maintainer scripts run as root, a `mount` or a
`user` with a shell likewise. Two things limit this, and the plan uses both:

1. The `paths` limit (built) applies to every typed action that names a path, not only `copy` and `fetch`, so an `apply`
   role can be confined to, say, `/etc/ceph/` and `/srv/`.
2. Kinds that give a login or run code (`authorized_key`, `user`, `package`, `service`, `mount`) are separate operations
   in the policy table, so a role can hold `apply-files` without them.

The design document should say this plainly where it now says the roles separate the two.

## Design

**Two new calls, not one.** The agent's access check works on the method name, so what a call may do must follow from its
name. `ApplyActions` carries typed actions only. `ApplyShell` carries the scripts that remain (a `command` resource) and
maps to the existing `run` operation. A description that uses a `command` resource therefore still needs `run`.
`ObserveNode` carries a fixed list of reads (stat, readlink, hash, package state, service state, getent, sysctl, module,
mount, the file's content for a diff) and maps to a read-only operation, so a viewer can run `--check`.

**Operations.** New policy operations: `observe`, `apply-files` (file, directory, symlink, line, sysctl, kernel module),
`apply-access` (authorized key, user, group, mount), `apply-software` (package, service). `apply` means all of them;
`all` still means everything. `orphera apply` needs `observe` for `--check` and the operations for the kinds in the
description for a real run, and says which are missing before it contacts a node (the early refusal already does this
for other commands).

**The rules stay in Scala.** The orchestrator observes, compares with the pure `compare` functions and produces a
`Difference` as today. Only the carrying out changes. To keep regular expressions out of the agent (the Scala and Go
engines differ in syntax), a line edit or an fstab edit is resolved in the orchestrator: it has the observed content, it
computes the new content, and it sends a `WriteFile` with the hash of the old content as a precondition. The agent writes
only if the file still has that hash, so the edit cannot overwrite a change made in between. This is also what makes the
Scala and Go agents behave the same.

**Capabilities.** `GetVersion` reports the typed calls the agent knows. An agent without them (the Scala agent, or a Go
agent before the change) gets the shell path, which needs `run`, so nothing breaks while nodes are upgraded one group at a
time. `policy-info` already shows who is on what.

**Go agent first.** The Go agent is the default for `deploy-agent`. The Scala agent was left on the shell path at first;
it has had the same typed calls and path limits since 0.1.218 (see Status), so a node on either agent behaves the same.

## Where it stands (2026-11-28)

The native kinds (file, directory, symlink, line, sysctl, kernel module, authorized key, user, group, mount, package,
service) are typed actions. The product kinds built since (`sqlDatabase`, `keystoneEntries`, `helmRelease` and the rest,
see `docs/COMMAND-CONVERSION-PLAN.md`) are shell-backed: a description that uses one still needs `run`. Of the 84 apply
descriptions, 1 has none; making `sqlDatabase`, `rabbitAccount`, `containerUnits` and `keystoneEntries` agent actions
would free 34.

## Phases

Each phase is its own branch, is verified on the lab, and is merged before the next.

1. **Protocol, capabilities, `ObserveNode`.** (Built as: no separate capability list yet; an agent without the call answers
   UNIMPLEMENTED and the orchestrator falls back to its script.) The messages, the capability list in `GetVersion`, `ObserveNode` in the Go
   agent, the orchestrator reading it in place of the observe script, the `observe` operation. `--check` works for a
   viewer. Verify: every manifest's `--check` gives the same plan with the script and with `ObserveNode`.
2. **File kinds.** (Built as one call, `ApplyFiles`, with the operation `apply-files`; line edits are `ReplaceText` with a hash guard; fstab edits go with mounts in phase 3.) `ApplyActions` for directory, symlink, mode/owner/group, write with a hash precondition (which carries
   line and fstab edits), sysctl, kernel module; `paths` applied to each. `apply-files`. Verify with `k8s_node_prep`,
   `k8s_api_vip`, `k8s_kubeadm_config`, `mariadb_haproxy_keepalived`.
3. **Access kinds.** Authorized key, user, group, mount. Verify with `apply_demo_kinds.yaml` and its removal form.
4. **Software kinds.** Package and service. Verify with a manifest that installs, holds and starts something.
5. **Policy, tests, docs, rollout.** The operations in `access.yaml` and the policy files, the early refusal, the
   design document corrected, `policy-info` showing which nodes lack the calls, then a role that holds `apply-files`
   but not `run`, tested on tst0: it can apply a file description and is refused a `command` resource and `run`.

Tests throughout: one table of cases (JSON, in the repository) that the Go interpreter and the Scala reference both run,
so the two cannot drift; the policy cases of `AccessPolicyCheck` and `TestDecide`; the lab runs above.

## Before it starts

- The kinds from the declarative-apply work must have been run on the lab. Lab-verified so far: file, sysctl, kernel
  module and line edits (through the Kubernetes and MariaDB manifests). Authorized key and mount (`apply_demo_kinds.yaml`)
  are not recorded as run; do that first.
- Decision: whether this is wanted at all. If "may run" is the line that matters, steps 1 to 3 and path limits already
  give a viewer role, a role limited to files and packages, and per-node scoping, and typed actions add the `--check`
  for a viewer and the `apply`/`run` split at the cost of the five phases.

## Size

Phase 1 is the largest single piece (a protocol change, a new read path in the agent and the orchestrator). Phases 2 to 4
are each smaller and alike. Phase 5 is policy and documentation. Roughly: five branches, each built, then verified by
you on the lab as path limits were.

## Status

- Phase 3 (users, groups, authorized keys, mounts, fstab): built as `ApplyAccess` (operation `apply-access`), agent 0.1.215. The fstab text is computed in the orchestrator from the text `ObserveNode` returns for a mount and sent with the hash of what was read.
- Phase 4 (packages, services): built as `ApplySoftware` (operation `apply-software`), agent 0.1.216.
- Privilege split, stage 1 (agent 0.1.224): `ApplyDatabase` (operation `apply-database`) creates or drops the databases and the user of a MariaDB node by running `mariadb` itself as root over the unix socket, with a fixed argument list and the SQL on stdin (no shell); the two reads the shell guards did are `ObserveNode` kinds `sql_exists` and `sql_login` (new `Observation.args`, so a password is not in an argument list). Both agents. Stage 2: `sqlDatabase` and `absentSqlDatabase` are the typed resource `SqlDatabase` (read by the probes, made by `ApplyDatabase`, the old script as the fallback for an agent that answers UNIMPLEMENTED); `apply` needs `apply-database` for it and `run` for nothing.
- Privilege split, SQL remaining cases (agent 0.1.234): `ApplyDatabase` gets the action `EnsureSqlUser` and `ObserveNode` the kind `sql_user` (a user on its own, for each host, with a password and server-wide privileges); `sqlUser(...)` is a `SqlDatabase` with no databases. `wordpress_site`, `wordpress_teardown`, the exporter user and the clustercheck user no longer use `RunCommand`. An older agent refuses the action with "an action this agent does not know" and the orchestrator then runs the script. The Scala agent had neither until 0.1.250, so a role without `run` could not make such a user through it; it has both now, with the same cases as the Go agent's tests.
- Privilege split, `absentTrustedCa` (agent 0.1.235): `TrustCa.absent` in `ApplyCerts`; `keystone_teardown` has no `command` left. Lab: `norun_certs_lab` with `NORUN_TRUST=true`, then `norun_certs_lab_remove`.
- Privilege split, `rabbitAccount` (agent 0.1.225): `ApplyRabbit` (operation `apply-rabbit`) runs `podman exec rabbitmq rabbitmqctl` with fixed arguments; probes `rabbit_account` and `rabbit_exists`; the resource is `RabbitAccount`, with the script as the fallback.
- Privilege split, container kinds (agent 0.1.226): `ApplyContainers` (operation `apply-containers`) removes containers and images and pulls images with `podman` and fixed arguments; probes `container` and `container_images`; resources `ContainerAbsent`, `ContainerImages` and the notified `SystemdReload` (which uses `ApplySoftware`'s `ReloadUnits`).
- Privilege split, `keystoneEntries` (agent 0.1.227, stage 1: the agents): `ApplyKeystone` (operation `apply-keystone`) calls Keystone's HTTPS API itself as `admin` with the CA file and the admin password in the request, in place of the Python helper that was written to each node; ensure (project, user with its password and the admin role, extra roles, an optional domain with its admin, each service with its three endpoints) and remove (services, user, domain with everything in it) are one call; probes `keystone_entries` (the old `check`) and `keystone_exists`. Stage 2 (the orchestrator): `keystoneEntries` returns one typed resource read with those probes and applied with `ApplyKeystone`; the old Python is only the fallback for an agent without the call, run from the command line so no helper file is written; the manifests and teardowns carry the Keystone URL, secret, CA and service types.
- Privilege split, `openstackFlavor` and `openstackKeypair` (agent 0.1.228, stage 1: the agents): `ApplyOpenstack` (operation `apply-openstack`) logs in to Keystone as `admin` (or, for a key pair of another user, as that user in its project), takes Nova's public endpoint from the catalogue and makes or removes a flavor (public; other values: deleted and made again) or a key pair (Nova makes the key; the private half goes root-only to a file when asked); probes `openstack_flavor` and `openstack_keypair`. The network, security group and image kinds stay on helpers for a later round: they need Neutron and Glance, and the image upload reads a file on the node.
- Privilege split, `openstackFlavor` and `openstackKeypair` (stage 2: the orchestrator): both are one typed resource each, read by the `openstack_flavor` and `openstack_keypair` probes and changed through `ApplyOpenstack`; an agent older than 0.1.228 gets the Python from the command line. Magnum, Octavia, Trove and the Trove guest image use them.
- Privilege split, `openstackNetwork` and `openstackSecurityGroup` (agent 0.1.229, stage 1: the agents): `ApplyOpenstack` also makes or removes Neutron networks (with a subnet) and security groups with their ingress rules; reads `openstack_network` and `openstack_security_group`. The image kind stays on its helper: the upload reads a file on the node.
- Privilege split, `openstackNetwork` and `openstackSecurityGroup` (stage 2: the orchestrator): one typed resource each (`OpenstackNetwork`, `OpenstackSecurityGroup`), read by `openstack_network` and `openstack_security_group` and changed through `ApplyOpenstack`; an agent older than 0.1.229 gets the Python from the command line. Neutron, Octavia and Trove manifests converted.
- Privilege split, `openstackImage` (agent 0.1.230, stage 1: the agents): `ApplyOpenstack` also makes or removes Glance images, streaming a file on the node; the file is limited by the role's `paths`; read `openstack_image`. The last OpenStack kind with a helper file.
- Privilege split, `openstackImage` (stage 2: the orchestrator): one typed resource read by `openstack_image` and changed through `ApplyOpenstack`; `trove_guest_image`, `trove_guest_image_teardown` and `octavia_single_node` converted; older agents get the script. Lab verified (tst19, tst21, tst23, tst25 on 0.1.230): the read, a first upload, unchanged, replace on a property difference and `replace = true`, all with the role `norun` and no `run`; with the role `norunimage` (apply-openstack only, `paths` /var/lib/orphera/norun-image/) a replace from that directory worked and one from /etc/hostname was refused by the agent, leaving the image in place; `norun_image_lab.scala` and `norun_image_lab_remove.scala`.
- Privilege split, `waitForHttp` and `waitForPort` (agent 0.1.231): `wait[label]`, read by the observe kinds `http_answer` and `tcp_port` and repeated by the orchestrator; no new operation, `observe` is enough. Pending: a lab run.
- Privilege split, certificates (agent 0.1.232): `serverCa`, `x509Ca`, `x509Certificate`, `x509Request`, `x509Sign`, `certificateChain` and `trustedCa` keep their names and still return a `command` with its openssl script, which an agent without `ApplyCerts` (the Scala agent, or Go before 0.1.232) runs as before; the command also carries a `CertSpec`. Read by the observe kinds `x509_ca`, `x509_server_cert`, `x509_request`, `x509_signed`, `x509_chain`, `trusted_ca`, `server_ca` (`ok` yes/no and why) and made by `ApplyCerts` (policy operation `apply-certs`) with Go crypto: no openssl, no script, the key never leaves the node. An agent that does not know a read kind is read by the script instead. Not converted: `mutualTlsCertificates` (passphrase-protected keys). Pending: a lab run (`norun_certs_lab`, role `noruncerts`).
- Privilege split, `download` and `aptRepository` (agent 0.1.233): as for certificates, the helpers keep their names and scripts and carry a `FetchSpec`; read by the observe kinds `download` and `apt_repository`, made by `ApplyFetch` (policy operation `apply-fetch`): the file is fetched to `path.part`, checked (not empty, first bytes, sha256) and moved into place; the key is fetched over https, unarmored and written to the keyring, the sources file written, the lists of that source refreshed (three tries) and the package checked to be offered. A `download` with a `skipIf` test of its own stays a script. Pending: a lab run (`norun_fetch_lab`, role `norunfetch`).
- Phase 5 (policy, file content, docs): file text through `ApplyFiles` (`ReplaceText.overwrite`), early refusal by resource kind, issue-policy refuses a policy naming operations the agent predates, docs corrected; agent 0.1.217.
- Scala agent parity: `ObserveNode`, `ApplyFiles`, `ApplyAccess`, `ApplySoftware` and `paths` enforcement ported to the Scala agent, 0.1.218 (`Observe`, `TypedFiles`, `TypedAccess`, `TypedSoftware`, `PathLimits`). Built, checked by `AgentTypedCheck` and run on tst39.
