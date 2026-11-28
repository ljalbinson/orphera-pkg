# Command steps: which could be typed actions

Status: proposed 2026-11-20. Group 1 is built (progress 2026-11-24 below); groups 2 to 6 are not started. Follows
`docs/TYPED-ACTIONS-PLAN.md`, whose phases 1 to 5 are built.

## Progress (2026-11-24)

Group 1: 57 of its 69 listed steps are now typed (`Task.Apply` or an apply description with a typed resource); the
CHANGELOG records them under "Group 1". `docs/command-conversion-steps.csv` has a `status` column (`done`, `open`, or
`not started` for groups 2 to 6; `done` was worked out by checking whether the step is still a command, so it is
as good as that check). Change-path tests (something broken by hand,
the playbook run, the fix confirmed) have been done for `file_server`, `iperf3_test`, `virtualbmc`, `wordpress_site`,
`octavia_single_node`, `nova_compute`, the manual Ceph path (tst15 only), `rpm_cache_teardown`, the signing directory of `dashboard_tls`, the
containerd directories of `k8s_node_prep`, and swap off and the kubelet resolver file (`k8s_node_prep`,
`k8s_kubeadm_config`, tst35); the append-key path of `cephadm_add_mons` is only unit-tested, and the others were tested
only on the "already correct" path. The restart script of `file_server` (listed under group 6 as "check the
configuration and start the services") was converted too: smbd and avahi-daemon are `service` resources notified by
their files, so the row no longer matches a command. `docs/command-conversion.xlsx` now carries the status column. Swap off, the kubelet resolver file and the kubelet-config
step stay scripts (no typed kind for a selective fstab edit, a generated file or a ConfigMap edit) but are guarded
commands in a `Task.Apply`, so a node that is already set up reports them unchanged.

The 12 group 1 steps that were open on 2026-11-24 (now moved to group 6, see the status of group 4 below):

| Steps | Why open |
|---|---|
| `ceph-mgr.yaml`, `ceph-mon-quorum.yaml`, `ceph-teardown.yaml` (4), `cephadm_add_mons.yaml` (1), `iperf3_test.yaml` (1) | the YAML form has no apply tasks. The `.scala` twins of the Ceph ones are converted (2026-11-24): the mon and mgr units are `service` resources and the teardown is typed; tested on tst15 only, not on tst0-2, which hold the cephadm cluster |
| `cephadm_mon_rolling_upgrade` (2), `mariadb_galera_rolling_restart` (1) | a restart at a point in a rolling upgrade is an action, not a state (see the gap below). Assumed to stay commands |
| `rpm_cache_clients` (1) | renaming the stock repository files has no typed resource |
| `apply_kinds_demo` (2) | a demonstration of the kinds |

Counts of steps by group below are as proposed on 2026-11-20.

## Why

Typed actions split `apply` from `run`, but only for a description that has no `command` resource left: one `command`
still needs `run`, which is a root shell. Today 82 of the 84 apply descriptions have at least one. This document counts
the command steps in `manifests/`, sorts them by what could replace them, and proposes an order.

## What was counted

Every command step in `manifests/` at `08f5d24`:

| Form | Steps |
|---|---|
| `command(...)` resources in apply descriptions (`OrpheraApply`) | 387 |
| `Task.RunCommand` in Scala playbooks | 245 |
| `command:` / `shell:` in YAML playbooks | 52 |
| **Total** | **684** |

Each step was sorted by its label and the script it runs, by pattern, with a few corrections by hand. The counts are
good to a few steps either way, not exact. The list of every step, with its file, line, group and the proposed
replacement, is `docs/command-conversion-steps.csv`. The same, with a summary and counts by area, is the
workbook `docs/command-conversion.xlsx`.

## Summary

| Group | Steps | Share |
|---|---|---|
| 1. Existing kinds as they are | 70 | 10% |
| 2. Existing kinds with small additions | 82 | 12% |
| 3. New general kinds | 191 | 28% |
| 4. New product-specific kinds | 125 | 18% |
| 5. Checks that stay scripts | 52 | 8% |
| 6. Stays a command | 164 | 24% |

Groups 1 to 4, 468 steps (68%), could become typed actions. Groups 1 to 3 need nothing specific to a product and cover
343 (50%).

Effect on the `apply`/`run` split, as forecast on 2026-11-20: after groups 1 to 3, 35 of the 84 apply descriptions
would have no `command` left; after group 4, 53. **That forecast assumed the new kinds would be agent actions. They are
not (measured 2026-11-28, below).**

### The ratchet (2026-11-28)

`utils/check-commands.sh` keeps `command` a last resort: it counts the `command(...)` resources and `Task.RunCommand(...)`
steps per file in `manifests/*.scala` (327 in 121 files today) and fails when a file has more than
`docs/commands-allowed.txt` allows, or is not listed. The list gives a reason for each file, so adding a command is a
visible line in a review. Replacing a command lowers the count (`utils/check-commands.sh --update`). The reasons mark what
is debt: "typed kind designed but not built" (group 3, 29 steps) and "check or wait against an API or an image" (group 5)
are the ones to replace first; "migration, image-derived config, join or bootstrap, test, report or demo" is where a
command is the right tool.

### Measured, 2026-11-28

Counted from `Apply.scala` and the 84 `OrpheraApply` descriptions in `manifests/`: a resource is shell-backed when it is
a `command`, or a kind built on one. 56 of the DSL's names are (`sqlDatabase`, `rabbitAccount`, `keystoneEntries`,
`helmRelease`, `kubeObjects`, the Ceph, OpenStack, Keycloak and Open vSwitch kinds, `waitForHttp`, `pullImages`,
`serverCa` and others). They give a description a name, a guard and a `--check`, but each still runs a script on the
node, so a description that uses one still needs `run` (`docs/TYPED-ACTIONS-PLAN.md`).

| Apply descriptions (84) | Number |
|---|---|
| with a direct `command(...)` | 40 |
| with no direct `command`, but a shell-backed kind | 43 |
| with neither (`apt_cache_clients`) | 1 |

So the split is reached for 1 description, not 53. What the conversion did give: steps that report unchanged on a
second run, a real `--check`, a description by name instead of a pasted script, and tests. What it did not give is the
privilege split, which needs the kinds themselves to be agent actions.

If the split is wanted, the kinds to make agent actions first, by descriptions freed (cumulative, assuming no direct
`command` is left): `sqlDatabase` 16, then `rabbitAccount` 26, `containerUnits` 29, `keystoneEntries` 34. Each needs a
client in the agent (a database or RabbitMQ connection and its credentials), so it is a design of its own and the
decision whether it is wanted at all is still open.

## 1. Existing kinds as they are (70)

| What | Steps | Replacement |
|---|---|---|
| Write a config file and (re)start: keepalived, haproxy, `prometheus.yml`, `60-galera.cnf`, the nginx site, `wp-config.php`, the etcd unit, admission and encryption config | 30 | `file`/`fileFrom` and `service`, the restart by `notifies` |
| Start, stop, enable services; turn off unattended-upgrades | 21 | `service` |
| Directories, `authorized_keys`, the rbd module, the apt and rpm cache client settings, accounts and groups | 19 | `directory`, `file`, `absentFile`, `authorizedKey`, `kernelModule`, `user`, `group` |

Almost all of these (55) are in Scala playbooks, as `Task.RunCommand` with a script that writes a file and restarts. They
become `Task.Apply` with a small plan, which also gives them `--check` and no restart when nothing changed.

Gap: a playbook step that restarts a service once, at a given point in a rolling upgrade (`restart mon on $host`,
`restart mariadb on $host`), is an action, not a state. `service` cannot say it. Either keep those as commands or add a
`restart` action to the playbook tasks (not to apply).

## 2. Existing kinds with small additions (82)

| Addition | Steps | Where |
|---|---|---|
| `absentDirectory(path, recursive = true)` (done on branch `absent-directory-recursive`, 36 steps still to convert; skyline's teardown is the first): today it removes only an empty directory | 36 | the `remove X files, state and the helper` steps in every teardown, leftover config and data |
| A file whose content is copied from a path on the same node (done on branch `file-copy-local` as `fileCopy`: 19 steps converted; the horizon chain and key and the octavia certificates, which copy several files in one step, are left) | 23 | `copy Keystone's CA to the X config`, the rndc key, the certificate chain, the management kubeconfig |
| `pkg` waits for apt and dpkg to be idle itself (done on branch `pkg-lock-wait`; 20 apply manifests converted, the 4 playbooks keep theirs) | 23 | `wait for apt and dpkg to be idle`, before package steps |

Each is a small change to an existing kind in the Go and Scala agents and the shared case table. The recursive delete
must stay inside the `paths` limit, like every typed action that names a path.

## 3. New general kinds (191)

| Kind | Steps | What it replaces |
|---|---|---|
| `containerImage` (present or absent, pulled through a mirror) | 27 | `pull the X images`, `podman rmi` |
| `container` absent, with its unit | 22 | `stop and remove the X containers and units` in every teardown |
| `sqlDatabase`, `sqlUser`, grant (present or absent) | 35 | `the $dbName database and the $dbUser user on the Galera cluster` and its drop |
| `waitFor` (TCP port, or HTTP(S) status with a CA) | 34 | `X answers on its port`, `keystone answers over TLS` |
| Certificates: CA, key and signed certificate, chain, trusted CA, CA fetched from a TLS endpoint | 34 | `create the test CA`, `create the server certificate`, `sign the certificate`, `add the test CA to the system trust store`, `fetch Keystone's CA from its TLS handshake` |
| `rabbitmqVhost`, `rabbitmqUser` with permissions | 21 | the RabbitMQ vhost and user steps and their removal |
| `aptRepository` (key and source), and an archive kind (URL, checksum, unpack) | 18 | `add the pkgs.k8s.io repository`, Grafana and sbt repositories, `download and install etcd binaries`, helm, WordPress |

These are where most of the gain is, because each one replaces the same step repeated across many services: 25 image
pulls, 22 container teardowns, 31 database steps and 21 RabbitMQ steps in the apply descriptions alone.

Notes:
- The SQL and RabbitMQ kinds run against a service, not the node's files. They connect locally (the `mariadb` socket,
  `rabbitmqctl` in the container) as the scripts do now. They need their own policy operation, since creating a database
  user is not `apply-files`.
- A certificate's private key never leaves the node: the agent makes it, and the orchestrator compares only the
  certificate's subject, issuer and expiry.
- `waitFor` is a check with a retry and a timeout, not a state. It is still worth typing, because it needs only
  `observe` and it replaces 34 copies of the same `curl` loop.

## 4. New product-specific kinds (125)

| Kind | Steps |
|---|---|
| Keystone and other OpenStack entries: service, endpoint, user, role, domain, identity provider, flavor, image | 49 |
| Ceph: pool, cephx key, config option, orchestrator spec | 28 |
| Helm release, Kubernetes object | 26 |
| libvirt VM: defined, running, autostart | 15 |
| Open vSwitch bridge and port | 7 |

29 of the 49 OpenStack steps are `register X in Keystone` and `remove X from Keystone`, one per service description,
through the same `$helperPath register` and `unregisterScript` pattern, so one Keystone kind replaces all of them. These kinds talk to an API with credentials, so they belong in the
orchestrator or a helper container more than in the agent. Whether Orphera should carry product-specific kinds at all is
a separate decision; until then these stay commands with guards, as now.

## 5. Checks that stay scripts (52)

Steps that ask a service's API whether something is ready: `scheduler and volume services report up through the API`,
`the amphora provider is listed`, `confirm-quorum`, checks that an image carries a command. They could share a generic
check-with-retry, but they would still run a script, so they still need `run`.

## 6. Stays a command (164)

- Database migrations with their hash stamps (`db_sync`, `manage db upgrade`), 14.
- The Kolla `config.json` and Apache vhost, worked out from the image (see `keystone_single_node.scala`).
- Joining and bootstrapping clusters: `kubeadm init` and `join`, Galera SST, etcd membership, the Ceph monmap and
  keyrings.
- End-to-end tests: share, load balancer and S3 round trips, `rados bench`, network-policy tests.
- Status and report steps (`print member roster`), and the YAML test playbooks (`exit 0`, `exit 1`).

These are where a command is the right tool. The aim is not to remove them but to keep them out of descriptions that
otherwise need only typed actions, so that those descriptions can run without `run`.

## Order

1. Group 1, mostly playbooks: replace the write-and-restart scripts with `Task.Apply`. No agent change. Started on branch `group1-playbooks` with three steps; the 30 write-and-restart steps are held up by `{{...}}` in the file text (`Task.Apply` does not render content) and by values worked out on the node (the default interface in keepalived), so they need a templated content kind and an interface fact first.
2. Group 2: recursive `absentDirectory`, a file copied from a path on the node, and the dpkg lock wait in `pkg`.
3. Group 3, in order of steps saved: `containerImage` and `container`, `sqlDatabase`/`sqlUser`, `waitFor`,
   `rabbitmqVhost`/`rabbitmqUser`, certificates, `aptRepository` and archive.
4. Group 4, only if product-specific kinds are wanted.

Status of group 4 (2026-11-28): done, with 113 steps converted to typed kinds (Ceph, Helm and Kubernetes objects,
OpenStack entries, Keycloak realm, clients and users, Open vSwitch, libvirt autostart and others). The 35 steps that
were left are moved to group 6 and stay commands:

- 12 `apply command` steps that already run a guarded, idempotent helper script of one product (the Keycloak to Keystone
  federation, the Magnum node image and cluster template, the Manila share type, the Nova compute and Trove datastore
  removals, the Octavia health manager port and the three teardowns that delete a service's API objects). A typed kind
  would need a new API client that only one manifest uses.
- 14 KVM steps: start, stop, reboot, shut down all, start all, and the provisioning scripts. These are actions or large
  scripts, not states.
- 7 steps of the YAML playbooks `ceph-health-fixes`, `cephadm_add_mons`, `cephadm_add_osds` and `ceph-osd`. Each has a
  Scala twin that is converted; the YAML form is kept on purpose (it shows that playbooks can be written in YAML, it is
  what `orphera registry` and `ansible-compare/` compare against, and `manifests/ceph.sh` and `utils/cmd` call it).
- 1 RGW restart, an action notified by the steps before it, and 1 Octavia plug-in step for `br-int`.

Group 1 is closed the same way (2026-11-28). Its last 11 steps are moved to group 6: 6 steps of YAML playbooks (their
Scala twins are converted), 3 restarts inside rolling upgrades (`cephadm_mon_rolling_upgrade`,
`mariadb_galera_rolling_restart`: actions, not states), the `mv` of the stock repository files in `rpm_cache_clients`
(its description keeps a `dnf clean` command whatever is done to it) and the `daemon-reload` of `apply_kinds_demo`.
Nothing in the plan is open any more: every step is converted, or stays a command for a reason given above.

Each step as in the typed-actions plan: its own branch, the Go agent and the Scala agent together, cases in the shared
table, verified on the lab with the descriptions it converts (for example `glance_database.scala` and
`glance_teardown.scala` for the SQL and container kinds), then merged.
