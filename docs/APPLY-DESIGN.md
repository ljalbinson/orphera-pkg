# Orphera: declarative apply (design)

Status: step 1 built 2026-11-12 (core, files, directories, symlinks, commands, check mode, `orphera
apply`, `Task.Apply`, `node.apply`; the types are `ApplyResource` and `ApplyOutcome`, since `Resource` and
`Outcome` were taken), with the two cache-client descriptions of step 3 (run on the lab, and since
2026-11-13 they have replaced the cluster playbooks under the same names); step 2 (packages, services,
users, groups, service restart on notification, reading a resource again after a change) built
2026-11-13; step 4 (YAML descriptions, `ApplyYaml`) built 2026-11-13. Proposed
2026-11-12. Closes the "No standalone declarative file-manifest mechanism (`apply`)"
entry in the README's known gaps, and most of "check mode covers Placement only".

## Summary

Orphera has two ways to change nodes today. A **playbook** is a fixed list of steps run in order. A
**script** (`OrpheraScript`, `docs/SCRIPT-DSL-DESIGN.md`) is steps whose next move depends on what the last
one returned. Both say *what to do*. Much of what the manifests do is really *how a node should be*: this
file with this content, this package installed, this service enabled and running, and a restart if the
file changed. Written as steps, that is a shell heredoc that rewrites the file every run, and "would
anything change?" cannot be answered without running it.

`apply` is the third mode: a description of the desired state of a node, as a set of **resources**.
Orphera reads what is on the node, works out what differs, and changes only that, in a sound order.
Running it again on a node that is already right changes nothing and says so. Because reading and
changing are separate steps for every resource, **check mode comes for free**: `--check` reads and
compares, shows what would change (with a diff for files), and changes nothing.

It is not a replacement for playbooks or scripts. A description can be applied on its own, as one task
in a playbook, or from a script (`node.apply(...)`), so a script can bring a node to a known state and
then decide what to do next.

## Before and after

`rpm_cache_clients.scala` today: one shell step that renames the stock repository files, writes the
cache repository file with a heredoc, and clears dnf's metadata, every time.

```scala
stage("point-dnf-at-the-cache", clients*)
  .task("write the cache repository file and set the stock repos aside")(
    Task.RunCommand(List("sh", "-c", setupScript), timeoutSeconds = 180)   // mv, cat > file <<REPO, dnf clean
  )
```

As a description:

```scala
object rpm_cache_clients extends OrpheraApply:
  def nodes = List("tst8")

  def describe(node: NodeFacts) =
    val setAside = command(
      "set aside the stock Rocky repository files",
      run = """for f in /etc/yum.repos.d/rocky*.repo; do mv "$f" "$f.orphera-off"; done""",
      onlyIf = "ls /etc/yum.repos.d/rocky*.repo"
    )
    val clean = command("clear dnf's metadata", run = "dnf clean metadata -q", onChangeOnly = true)
    val repo = file("/etc/yum.repos.d/orphera-rpm-cache.repo", content = repoFile, mode = "0644")
      .after(setAside)
      .notifies(clean)
    List(setAside, repo, clean)
```

`orphera apply manifests/rpm_cache_clients.scala --check` on a node that is already set up:

```
[tst8] command[set aside the stock Rocky repository files]  unchanged (onlyIf: no match)
[tst8] file[/etc/yum.repos.d/orphera-rpm-cache.repo]      unchanged
[tst8] command[clear dnf's metadata]                       not notified
[tst8] 0 to change, 3 unchanged
```

and on one where the cache host has moved:

```
[tst8] file[/etc/yum.repos.d/orphera-rpm-cache.repo]  would change: content
[tst8]   --- /etc/yum.repos.d/orphera-rpm-cache.repo (now)
[tst8]   +++ /etc/yum.repos.d/orphera-rpm-cache.repo (wanted)
[tst8]   -baseurl=http://tst12.ljalbinson.com:8080/rocky/$releasever/BaseOS/$basearch/os/
[tst8]   +baseurl=http://tst13.ljalbinson.com:8080/rocky/$releasever/BaseOS/$basearch/os/
[tst8] command[clear dnf's metadata]  would run (notified by file[/etc/yum.repos.d/orphera-rpm-cache.repo])
[tst8] 2 to change, 1 unchanged (check: nothing changed)
```

## The model

A **resource** is one thing on one node, named by its kind and a name that is unique on the node:
`file[/etc/chrony.conf]`, `package[chrony]`, `service[chronyd]`. Every kind has the same three steps:

1. **observe**: read the current state from the node (nothing changes);
2. **compare**: the differences between that and the wanted state, as a list a person can read;
3. **change**: make exactly those differences true.

Each resource is `present` (the default) or `absent`. Only what is described is managed: a description
never removes a file, package or user just because it is not listed. That keeps a description safe to
write for part of a node.

### Resource kinds, first version

| Kind | Name | Wanted state | Observed with |
|---|---|---|---|
| `file` | path | content (text, a template rendered with the node's facts, or a local source file), mode, owner, group | the agent's existing `CheckFile` (hash, owner, group, mode); the current content only when a diff is shown |
| `directory` | path | mode, owner, group | `stat` |
| `symlink` | path | target | `readlink` |
| `package` | name | installed (any version, or a version), or absent | `dpkg-query` / `rpm -q`, by the node's `os_id` fact (Debian and Ubuntu, or Rocky and the RHEL family) |
| `service` | unit | enabled or not, running or not | `systemctl is-enabled`, `is-active` |
| `user`, `group` | name | uid/gid, groups, home, shell, system or not | `getent` |
| `sysctl` | key | value, now and persisted | `sysctl -n`, the `sysctl.d` file |
| `kernel_module` | name | loaded, and listed to load at boot | `/sys/module`, the `modules-load.d` file |
| `line` | path and line | a line present (replacing the first match of a pattern) or absent | `awk` counts of equal and matching lines |
| `authorized_key` | user and key | a public key present or absent | `awk` on the user's `authorized_keys` |
| `mount` | path | the fstab entry, mounted or not | `/etc/fstab`, `mountpoint` |
| `lnet` | network and address | the TCP network on the interface that holds the address: the modprobe options file, the network in the running LNet, `/etc/lnet.conf`, `lnet.service` enabled, port 988/tcp open when firewalld or ufw is active | the observe script: `ip`, `lctl list_nids`, the files, `systemctl`, `firewall-cmd` |
| `lustre_mount` | path | a Lustre client mount of `<MGS NID>:/<fsname>`, not in fstab; a dead mount (root unreadable in 15 s) is detached with `umount -l` and mounted again; another source or another file system at the path is reported and left alone. Absent: unmounted | the observe script: `/proc/mounts`, `stat` with a timeout, `mountpoint` |
| `lustre_target` | role and device | a Lustre server target (`mgt`, `mdtN`, `ostN`): a blank device is formatted with `mkfs.lustre` and mounted at `/lustre/mgs` or `/lustre/<fsname>-<role>`; a device with this target's label (`MGS`, `<fs>-MDT0001`, or `<fs>:MDT0001` before registration) is only mounted; **any other signature or label is refused, naming the device, and nothing is formatted**; a path mounted from another device is reported and left alone. Absent (`absentLustreTarget`): unmounted, then `wipefs -a`; a device mounted elsewhere or not a block device is refused | the observe script: `readlink -f`, `blkid -p`, `wipefs -O TYPE`, `/proc/mounts` |
| `command` | a label | a shell command, guarded by `onlyIf` / `unless` (a command whose exit code decides) or `creates` (a path), or run only when notified (`onChangeOnly`); with `secretsOut`, what it prints is stored as secrets (below) | runs the guard |

`command` is the way out for anything without a kind of its own, but it must say when it is needed: an
unguarded command would run every time and make the description never settle, so a command with no
guard and not `onChangeOnly` is refused when the description is built.

`gate` is a `command` that runs nothing: it only asks the node a question (`onlyIf`, `unless` or `creates`,
as for any command). A gate that answers yes is `unchanged`; one that answers no is `skipped`, and so is
every resource made `after` it (and whatever those notify), on that node only. This is how one description
holds two ways of doing a thing and lets each node take the one that fits it (`gen_set_dns.scala`: a
systemd-resolved drop-in on a node that has resolved, a static `resolv.conf` on one that does not). A skipped
resource is not a failure; the summary counts it (`3 skipped`).

`waitForHttp` and `waitForPort` describe a wait instead of a script: the URL (or host and port), the status
codes that count as an answer (`status = List(200, 300)`), the CA that signs it (`ca`), text the body must hold
(`contains`), how long to wait (`timeout`, in seconds, polled every `interval`) and where to look when it does
not come up (`hint`). They are a typed resource (`wait[label]`): the agent answers one try (the ObserveNode reads `http_answer` and `tcp_port`, so a role with only `observe` can wait) and the orchestrator asks again every `interval` seconds until it answers or `timeout` is up; an agent older than 0.1.231 cannot read them, so redeploy it first (an agent with no ObserveNode at all runs the old shell loop). They report `unchanged` when
the endpoint already answers, `changed: waited` after a wait, and a failure that names the URL and carries the hint when the
time is up. Nothing is changed on the node. The generated shell is run against a local server by `ApplyCheck`.

`pullImages(label, images, hint, timeout)` does the same for container images: the references to have on the node, a hint for where to look when one is wrong, and the time to allow. The guard is `podman image exists` for each reference; the run pulls only the missing ones, with the retry in `kolla.Pull`.

`absentContainerUnits(List(unit -> container))` is the removal of services that run in containers: stop and disable each unit, remove its file, remove the container if podman has it, and reload systemd once if a file went. It returns the resources in order; what must follow takes them all with `.after(stopped*)`. A unit that runs no container takes an empty container name, and `extraContainers` lists containers with no unit of their own.

`absentContainerImage(label, image)` removes an image with `podman rmi -f` when podman has it; order the container's removal before it.

`warmImageCache(label, port, repositories, tag)` fills the pull-through registry on this node: it pulls each repository through `localhost:<port>`, removes the local copy, and runs only when the registry catalog lacks one.

`waitForHttp(..., alsoUrls, consecutive)` waits for any of several URLs and, with `consecutive` above one, for that many answers in a row; `waitForRabbitmq(label, container)` waits for RabbitMQ in a container to report it is running. Both change nothing and report `unchanged` when the service already answers.

`pythonVenv` (a virtualenv with packages), `gitCheckout` (a shallow clone of one branch), `requirePaths` (fail naming missing files or directories) and `pythonPackagesInImage` (packages installed with an image's own Python into a directory) are the install steps of the tools a node needs. Each is guarded by the file it makes, so a second run changes nothing.

`certificateChain` (certificate plus CA as a chain, checked against the CA and the key) and `trustedCa` (a CA in the system trust store) are the install end of the certificate steps. The CA's private key stays on the Keystone node; the kinds that sign with it come later and run there. `absentTrustedCa(label, name)` is the reverse: it removes the CA's file from the trust store and rebuilds the store (the agent's `ApplyCerts`, from 0.1.235), so `keystone_teardown` needs no `run`.

`x509Ca` makes a test CA once; `x509Certificate` makes a server key and a certificate signed by it and reissues the pair when the certificate stops fitting (no longer verifies, not for the key, a name missing, near its end). Both are for a lab: the CA's key sits on the node that signs.

`x509Request` (a key kept once and a request for it) and `x509Sign` (a request signed by a CA on the node, signed again when it stops fitting; `subCa` for a sub-CA, `clientAuth` for a certificate that is also good for TLS clients, as mutual TLS needs) are the two ends of the cross-node flow: the request is made on the target node, moved by `DistributeFile` to the CA node, signed there, and moved back. The CA's key never leaves its node.

`contentStamp` notes the hashes of files a service reads only at start (a certificate and key, say) and reports `changed` when they differ, which is what a `notifies` restart needs; `bindRndcKey` makes the key BIND and `rndc` share, once.

`mutualTlsCertificates` makes the two CAs and the client certificate Octavia's amphorae need (the CA keys protected by a passphrase); `copyForImageUser` copies files into a directory owned by the user a container image runs as, for services whose container refuses files it does not own.

`sqlDatabase(label, databases, user, password, via)` and `absentSqlDatabase(label, databases, user)` describe MariaDB databases and their owner (and their removal) for a node where the `mariadb` client logs in as root. The guard of `sqlDatabase` is a real login as the user through `via`, so a dropped database or a changed password is put right by running it again; `absentSqlDatabase` runs when a database or the user exists, and also when MariaDB cannot be queried, so that a database that is down is not taken for "nothing to remove".

`sqlUser(label, user, password, hosts, privileges)` describes a MariaDB user on its own, for each host (`%`, a name or an address), with the given server-wide privileges (USAGE, SELECT, PROCESS, REPLICATION CLIENT, REPLICATION SLAVE, SHOW DATABASES, SHOW VIEW): the exporter and health-check accounts. It is read by the agent (`sql_user`: the user, the password and the grants) and made through `ApplyDatabase` (agent 0.1.234), so `apply-database` is enough; an agent without the action gets the same statements as a script.

`rabbitAccount(label, vhost, user, password)` and `absentRabbitAccount(label, vhost, user)` do the same for RabbitMQ: a vhost and its user with full permissions (and their removal), on the broker that runs as the `rabbitmq` container on the node. The guard is the vhost, a real authentication with the password and the permissions, so a rotated password is put right by running it again.

`serverCa(label, host, port, caFile, trust, hint)` fetches the CA of a TLS server the way the services did by script: the last certificate in the chain the server presents, accepted on first use, which must be self-signed and verify the server's certificate. The guard compares the certificates only, since the text a handshake prints after them differs every time; `update-ca-certificates` also puts the CA in `/etc/ssl/certs/ca-certificates.crt`, which the containers mount.

`aptRepository(label, keyUrl, keyring, sourcesFile, repository, offers, update)` puts a repository's key in a keyring of its own and a one-line sources file beside it (`signed-by`, not `apt-key`). The guard is the keyring and the exact line, so a changed repository (a new Kubernetes minor, say) is rewritten by running it again; the key itself is not fetched again while the keyring is there.

`download(label, url, path, magic, sha256, skipIf)` and `archiveFiles(label, url, files, mode)` fetch what a step needs from the network. The download is made beside its destination and checked before it is moved, so an interrupted or wrong download never looks like the real file; the guard is the checked file itself. `archiveFiles` does not check a version: it is `unchanged` while its targets exist, so a new release means removing the old files or naming them differently.

`keystoneEntries(...)` and `absentKeystoneEntries(...)` make the Keystone entries of a service as one typed resource. The agent on the node that runs the service calls Keystone's REST API itself (`ApplyKeystone`, policy operation `apply-keystone`; the admin password and the CA file are in the request), because Keystone is reached over the network from that node, not from the orchestrator; `ObserveNode` reads whether the entries are in place. An agent that does not have the call is given the same description as a Python script on its command line (standard library only), which keeps no file on the node; its passwords are in that command, so use the typed call (an agent of 0.1.227 or later) where they matter. `services` may be empty for a service that only has a user (Ceilometer, Skyline); a service with two users (Telemetry) calls it once per user. A service that owns a Keystone domain (Heat's stack domain, Magnum's trustee domain) passes `domain = Some(KeystoneDomain(...))`: the helper then also makes the domain, its admin user and the admin role on the domain, its check needs that admin to get a token and hold the role, and its removal deletes every user and project the service made in the domain before it disables and deletes the domain. A service with several services in the catalogue (Heat's `orchestration` and `cloudformation`) lists them all. A service whose admin endpoint has another URL than the other two (Swift's has no project in it) gives `KeystoneService` an `adminUrl`. A daemon that keeps the admin token it got at start-up (RGW) restarts through an `onChangeOnly` command that the registration notifies, because making or correcting the entries sets the user's password, and Keystone then revokes the tokens that user holds.

`openstackImage(...)` (with `absentOpenstackImage`) is typed in the same way for Glance: the agent streams a file on the node to Glance itself (`ApplyOpenstack`, operation `apply-openstack`), and a role's `paths` limit which file it may read. Before anything is deleted the agent checks the file exists, is a regular file and, for qcow2, begins with the qcow2 magic. An agent without the call is given the same Python from the command line, with no helper file and no heartbeat. `absentOpenstackImage` takes the Keystone URL, admin password, CA and the tags the image was made with. `openstackFlavor(...)` and `absentOpenstackFlavor(...)` are typed resources for Nova: the agent calls Nova itself (`ApplyOpenstack`, operation `apply-openstack`), and an agent without the call is given the same Python from the command line, with no helper file. An image is found by its name and tags; it is `unchanged` while an active one has the wanted visibility, disk format and properties, otherwise the images of that name are deleted and the file is uploaded again. `replace = true` (a rebuilt image) always uploads. A flavor cannot be edited, so one with other values is deleted and made again, which is safe because servers keep their own copy. The file of an image is made by an earlier step, so the caller orders the upload after it.

`openstackKeypair(...)` and `absentOpenstackKeypair(...)` are typed in the same way for a Nova key pair of the admin user; Nova makes the pair and keeps the public half, and the private half is not kept, which is enough for clusters that only name it. With `owner = Some((user, password))` the pair belongs to that user and is made in `project`, which is where a service that looks it up as itself finds it (Trove's guests use the `trove` user's `trove-mgmt`); with `privateKeyFile` the private half is written there, root only, when the pair is made (Trove keeps it for troubleshooting). `absentOpenstackKeypair` takes the owner and project the pair was made with, and the URL, admin password and CA of Keystone. Magnum's Kubernetes node image and cluster template stay commands: the image name and version come from a manifest that is read while the step runs, and the template refers to the image Glance holds at that moment.

`helmRelease(label, release, chart, repoUrl, namespace, version, values, set, ...)` is a Helm chart as a description: the result is a root-only helper (it holds the values, which may be secret) and the command that runs it. The command is `unchanged` while the hash of the chart, version, values and `set` pairs last installed (kept in `/var/lib/orphera/helm/<namespace>-<release>.sha`) is the description given and `helm status` lists the release as deployed; otherwise it runs `helm upgrade --install --wait`. A `version` may be a range such as `~1.18.0`, which Helm resolves to the newest match when the helper installs (the check compares the description, not the match). Without a `version` the newest chart is installed the first time and again only when the description changes, so a run that changes nothing never upgrades a release (the old shell steps took the newest chart on every run). A change made to the release by hand is not noticed unless it stops being deployed. `reuseValues` is for adding settings to a release another description installed: the release must already be installed, and the helper runs `helm upgrade --reuse-values` with the chart version it has now; a `variant` gives that second description its own helper and state file. `absentHelmRelease` uninstalls it while the helper and the release are there. `valuesFrom` pairs a placeholder name with a file on the node: a values line holding only `@@NAME@@` is replaced, when the helper runs, by that file's lines with the placeholder's indentation (a certificate inside a YAML block); a missing file stops the install, and a change to the file is not noticed by the check. `valuesFiles` lists further values files on the node that are passed with `-f` after the values when they exist and are not empty (settings another playbook keeps there, such as the Alertmanager receiver); the check does not see them.

`kubeObjects(label, name, yaml, kubeconfig, stateDir)` is a set of Kubernetes objects as a description (a namespace, a Secret, a ConfigMap, a route, a policy): the result is a root-only helper at `/usr/local/sbin/orphera-kube-<name>` that holds the YAML (which may hold secrets, so it is never shown in a plan) and the command that runs it. The command is `unchanged` while the hash of the YAML last applied (kept in `/var/lib/orphera/kube/<name>.sha`) is the description given and `kubectl get -f` finds every object, so an object deleted by hand is made again; otherwise it runs `kubectl apply -f`. A change to an object's fields made by hand is not noticed, and `apply` does not remove an object that was dropped from the YAML (use `absentKubeObjects` for the whole set). Mustache `{{ }}` is not rendered in the YAML. `yamlFrom` pairs a placeholder name with a file on the node: a YAML line holding only `@@NAME@@` is replaced, when the helper runs, by that file's lines with the placeholder's indentation (a certificate inside a ConfigMap's `|` block); the check hashes the YAML after the replacement, so a changed file is applied again, and a missing or empty file stops the helper with a message.

`openstackNetwork(...)` and `openstackSecurityGroup(...)` (with the absent kinds) are typed resources in the same way for Neutron, in a project (default `admin`; the project is looked up by name). A network is checked for its flat type and physical network, its `shared` and `router:external` flags and the CIDR of its subnet; ensure puts flags right, creates what is missing and refuses to change a network of the wrong kind or a subnet of another CIDR (delete and make again). A security group has ingress rules from anywhere, given as protocol and port; missing rules are added and other rules are left alone. Ports, health manager ports and anything bound to a host stay in the service's own helper, which looks the network and groups up by name. The agent calls Neutron itself (`ApplyOpenstack`, operation `apply-openstack`, agent 0.1.229), and an agent without the call gets the Python from the command line. The absent kinds take the Keystone URL, the admin password and the CA, and removing a group that is still in use fails with Neutron's message.

`ovsBridge(...)`, `absentOvsBridge(...)`, `absentOvsPort(...)` and `ovsManager(...)` describe Open vSwitch on a node that has `openvswitch-switch` (declare the package and the service before them). A bridge is wanted with its ports and its link up; the check looks at all three, so a lost port or a downed link is put right by running it again, and a port the bridge already has is left alone. The removals run only while the bridge or port exists (or while Open vSwitch is not installed they do nothing), and a failing `ovs-vsctl` fails the step. `ovsManager` sets the database manager so that a container can reach ovsdb over loopback TCP.

`cephPool(...)` and `cephUser(...)` (and `absentCephPool`, `absentCephUser`) describe a Ceph pool and a cephx user for a node that has `cephadm`, through `cephadm shell`. The pool is initialised for RBD (or another application) when it is made, and left alone when it exists. The user has a fixed whole cephx key and its capabilities; the check compares the key in Ceph and each capability line, so a rotated key or a changed capability is put right by running it again. An old `aes` key makes the step allow `aes` on the monitors first (CVE-2025-30156), as `CephKeys.allowCiphersFor` always did. The removal steps run when the pool or user is listed or when Ceph cannot be queried, so a cluster that is down fails with its own message.

`absentCephPools(label, exact, prefixes)` removes every pool whose name is one of `exact` or starts with one of `prefixes`, for a service that makes pools of its own whose list is not fixed (the object gateway's `.rgw.root` and `default.rgw.*`, as in `rgw_teardown.scala` with `RGW_PURGE_POOLS=yes`). Names are matched whole or as a beginning, never as patterns, so `.rgw.root2` and `default.rgwx` stay. Pool deletion is switched on for the monitors only while it runs and back off afterwards. It is wanted while a pool matches or when Ceph cannot be queried, does nothing when no pool matches, and fails when the pools cannot be listed.

`addresslessNic(label, nic)` makes a NIC plain layer 2 for use as a port of an Open vSwitch bridge: it tells cloud-init to leave the network config alone, strips the address, routes, routing policy, nameservers and DHCP of that NIC from the netplan file (name and MAC match are kept), applies netplan, and clears the kernel's address, the priority-100 rule and routing table 2. Other interfaces are untouched. The check is that cloud-init is told to leave the network alone, netplan has nothing left to strip for the NIC and the kernel has no IPv4 address on it; it needs PyYAML on the node (cloud-init depends on it). `netplanFile` and `cloudInitFile` default to the usual paths and are parameters so the step can be tested.

`libvirtAutostart(label, vms, enabled)` turns libvirt autostart (start the VM when the hypervisor boots) on or off for the named domains, or for every domain defined on the node when `vms` is empty. It reads each domain's `Autostart:` line from `virsh dominfo` and calls `virsh autostart [--disable]` only where it differs; running state is not touched. A domain that is not defined, or that virsh refuses (a transient one), fails the step after the others are done. The check is that every named domain already has the asked setting.

`keycloakClient(label, keycloak, realm, clientId, name, secret, adminPassword, ca, rootUrl, baseUrl, redirectUris)` makes a confidential OpenID Connect client (standard flow only) in a Keycloak realm that already exists, with the client secret, root and base URL, redirect URIs, web origins (default: the root URL), a post-logout redirect to `rootUrl/*` and, unless `groupsMapper = false`, a mapper that puts the user's group names in the `groups` claim. Like `keystoneEntries` it returns a root-only helper file (it holds the client secret and the master realm's admin password) and the command that runs it. The command is unchanged while the client, its secret, URLs and mapper already match; a missing realm fails it. Realms, groups and users are not covered (k8s_oidc and keycloak_single_node).

`keycloakPublicClient(label, keycloak, realm, clientId, name, adminPassword, ca, redirectUris)` is the same for a public client: no secret, optional web origins, `pkce` (S256) and `directGrants` (the password grant, for tests).

`keycloakRealm(label, keycloak, realm, displayName, groups, users, adminPassword, ca)` makes a realm (an existing one is kept as it is), its groups, and users (`KeycloakUser`: name, password, group or none, first and last name, e-mail) with exactly the group asked for. Its helper holds the passwords and is root-only. The command is unchanged while the realm, the groups and the users (enabled, names, address, group) exist as described; with `loginClient` it also logs in as each user (the client must exist and allow the password grant, so make it after the realm), which proves the passwords and puts a changed one right.

`rgwUser(...)` (and `absentRgwUser`) describe an S3 user of the Ceph object gateway with a fixed access key and secret key, through `radosgw-admin` in `cephadm shell`. The check is that the user exists and holds that key pair; the user is made when missing, and a user that exists without that pair gets it added (other keys are left). `radosgw-admin` takes the keys as arguments, so they are visible in the process list of the Ceph node while the step runs. The removal runs when the user is listed or when the gateway cannot be queried.

`cephHost(label, hostName, address)` adds a host to the Ceph orchestrator (`ceph orch host add`) through `cephadm shell`; it is unchanged while `ceph orch host ls` lists a host with that short name and address, so a host added again with a new address is put right. `cephPlacement(label, serviceType, hosts)` is where a cephadm service without an id (`mon`, `mgr`) runs: unchanged while `ceph orch ls` shows exactly those hosts (in any order) and no `count`, otherwise `ceph orch apply <type> --placement=a,b,c`. A cluster that cannot be queried counts as not done, so the step runs and fails with Ceph's message. The hosts must be known to the orchestrator first, and have the cluster key in root's authorized_keys.

`libvirtSecret(label, uuid, usageType, usageName, value)` is a libvirt secret on a node with libvirtd running (for example the cephx key for the Ceph volumes, usage type `ceph`). The check is that `virsh secret-get-value` returns the value (base64 text), so a changed key is applied again; the secret is defined (not ephemeral, not private) and given the value otherwise. The usage name and uuid of a secret that exists are not compared. `virsh` takes the value as an argument, so it is visible in the process list of the node while the step runs.

`cephFilesystem(...)` and `cephNfsCluster(...)` (and `absentCephFilesystem`, `absentCephNfsCluster`) cover the CephFS filesystem and the NFS-Ganesha cluster. Each create step includes its wait (an active MDS; the NFS port answering on the given address), and its check needs both the listing and the wait to hold, so a filesystem that exists without an MDS, or a cluster whose daemon is down, is waited for again rather than treated as done. The NFS host is found in `ceph orch host ls` by address, then by short name. The filesystem removal allows pool deletion on the monitors for the removal only and sets it back afterwards.

`cephConfig(...)` and `absentCephConfig(...)` describe options of one configuration section (`client.rgw.orphera`, `mon`): unchanged while `ceph config get` returns every value given, and the removal takes every option of the section whose name starts with a prefix. `cephOrchService(...)` and `absentCephOrchService(...)` apply and remove a cephadm service from a spec; the unchanged test is the hash of the last applied spec, kept in a state file, together with the service being listed, because `ceph orch ls` output is normalised by cephadm and cannot be compared to the spec. A daemon that must restart when an option changes is a separate `onChangeOnly` command notified by the `cephConfig` resource (resources are immutable, so the notifying copy is the one in the returned list).

Files with secret content (`Secret` values) never show their content: the diff line says
`content (secret: not shown)`.

A `command` with `secretsOut = List(names)` makes secrets on the node and stores them on the machine that runs
`orphera` (`NodeSecrets.scala`): the keys a vault prints when it is initialised, a token a service makes. The command
prints one line `<name>=<value>` per name; those lines go into the secret store and are never printed, and the values
are masked in everything printed after. It must have a guard (it makes something that cannot be made twice), and:

- the store is opened before the command runs (the YubiKey is asked then), and the command is not run when it
  cannot be;
- a name already in the store stops it before it runs (`replaceSecrets = true` overwrites instead): the values of
  an earlier install are not lost to a second run;
- the values are stored together, all or none;
- when they cannot be stored, or the command printed some and failed, what it printed is kept in a file only its
  owner can read, `unstored/` beside the store, and the step fails naming it.

A description reads such a secret with `Secrets.find(name)` (an `Option[Secret]`), which makes nothing: `get` would
make a random value on first use, and the command would then stop at "already in the store".

## Order and notifications

- **Declaration order** is the default order on a node: a list is applied top to bottom, which is what a
  reader expects.
- **`after(r)`** (`requires` in YAML) says a resource needs another one first, wherever it stands in the
  list. A resource whose prerequisite failed is skipped, and says so.
- **`notifies(r)`** says that when this resource changes, `r` runs (a `command` with `onChangeOnly`) or
  restarts (a `service`), once, after everything it depends on, however many resources notify it. This is
  the handler mechanism of playbooks (`notify:`), applied to resources.

The order is worked out when the description is built, before any node is touched: a reference to a
resource that is not in the description, a name used twice on a node, and a cycle are all errors
there, with the resources named.

## Where it is used

- **Command line:** `orphera apply <file.scala|file.yaml> [--nodes ...] [--check]`. Nodes come from the
  description's `nodes` (as in `rpm_cache_clients`) or from `--nodes` / `--node-groups`, as for `run`.
  Nodes are applied in parallel; resources within a node in order. The exit code is 0 when every node
  ended as described (or, with `--check`, every node could be read), and non-zero when something failed.
- **In a playbook:** `Task.Apply(description)` is one task; it counts as changed if any resource
  changed, so `notify:` and `when:` on it work as for any task.
- **In a script:** `node.apply(description)` returns an `ApplyReport` (per resource: unchanged,
  changed, skipped, failed, with the differences), so a script can act on it:
  `node.apply(chrony).flatMap(r => IO.whenA(r.changed("file[/etc/chrony.conf]"))(...))`.

### Scala first, YAML after

The description is a Scala value (`List[Resource]`), built with the functions above (`file`, `package`,
`service`, ...), so it can use loops, functions and the inventory, and references between resources are
values, checked by the compiler. YAML reads into the same values, for simple cases:

```yaml
name: rpm-cache-clients
nodes: [tst8]
resources:
  - command: set aside the stock Rocky repository files
    run: for f in /etc/yum.repos.d/rocky*.repo; do mv "$f" "$f.orphera-off"; done
    only_if: ls /etc/yum.repos.d/rocky*.repo
  - file: /etc/yum.repos.d/orphera-rpm-cache.repo
    source: files/orphera-rpm-cache.repo.mustache
    mode: "0644"
    requires: ["command[set aside the stock Rocky repository files]"]
    notify: ["command[clear dnf's metadata]"]
  - command: clear dnf's metadata
    run: dnf clean metadata -q
    on_change_only: true
```

## How it runs

On each node:

1. **Observe everything first**, in one call where possible: one shell command reports the state of every
   non-file resource (`stat`, `readlink`, `dpkg-query`, `systemctl`, `getent`, the guards), and files use
   `CheckFile`. A node with forty resources costs a handful of round trips, not eighty.
2. **Compare**, and print the plan.
3. **Change** in order (check mode stops before this): each change uses an existing task where there is
   one (`WriteFile` / `Copy` for files, `Install` / `Remove` for packages), so permissions, `ProtectedPaths`
   and the run log behave as they do now. Then the notified resources, once each.
4. **Report** per resource, and a summary line.

**When a resource fails**, the ones that depend on it (by `after` or by notification) are skipped, the
others still run, and the node is reported failed at the end. That leaves the node as close to the
description as possible and names everything that did not happen. A strict mode (`--stop-on-failure`)
stops the node at the first failure instead.

**A notification that could not be delivered is kept.** A file that changed has been written; if what it
notifies (a service, an `onChangeOnly` command) is skipped or fails because something before it failed, the
next run would see the file unchanged and never notify. So the run records the resources still owed a
notification on the node (`/var/lib/orphera/apply-pending/<description name>`, one resource id per line;
nothing is written when nothing is owed), says so, and the next run delivers them as if the file had just
changed (`notified by an earlier run`), then clears the record. `--check` shows the delivery and writes
nothing.

**No checkpoints.** A description is its own resume: running it again does only what is still
different. The run log (`apply-<name>.jsonl`, read by `log-summary`) records each resource's outcome.

## What it gives up, and the alternatives

- **No purging.** A description does not remove what it does not mention. Removing things is explicit
  (`absent`). Puppet-style purging of whole directories is easy to get wrong and can come later, per
  directory, if needed.
- **One node at a time.** A description is per node; there is no ordering across nodes ("tst3 before
  tst4"). That is what playbook stages and scripts are for, and both can call `apply`.
- **Observing by commands.** The first version reads state with shell commands through `run`, not new
  agent calls: no agent change, and it works with both agents today. If observing becomes slow (many
  files), a batched `Observe` call in the agents is the obvious next step.
- **Alternatives considered.** (a) Making playbook tasks idempotent one by one: every task would need its
  own "is it already so?" logic, and the order would still be fixed steps. (b) A separate tool (Puppet,
  Salt states): a second language and agent, which is what Orphera exists to avoid. (c) Templates of
  whole files only (`copy` with `.mustache`): covers files but not packages, services or users, and has no
  plan or diff.

## Plan and decisions

1. **Core and files** (the bulk of the work): `Resource`, observe/compare/change, order and notifications
   with build-time checks, `file`, `directory`, `symlink`, `command`; check mode and the plan output;
   `orphera apply <file.scala>`; `Task.Apply` and `node.apply`. Checks (`ApplyCheck`) against a fake node,
   in `make test`.
2. **Packages, services, users, groups**, by the node's `os_id` (the Debian and RHEL families).
3. **Proof:** `rpm_cache_clients.scala` and `apt_cache_clients.scala` as descriptions (small, mostly files,
   with a notified command), run on the lab with `--check` first, then for real; the old versions stay
   until they have.
4. **YAML**, reading into the same values.

Decisions, with a recommendation each:

- **Name:** `apply` on the command line, `OrpheraApply` for a description object, `Resource` for its
  parts. Recommended.
- **On a failure:** skip what depends on it, carry on with the rest, fail the node at the end
  (`--stop-on-failure` for strict). Recommended, over stopping the node at once by default.
- **YAML:** after the Scala API and the proof (step 4), not in the first version, so that the model is
  settled by real use before a second syntax is fixed. Recommended.
- **First conversions:** the rpm and apt cache clients. Recommended: small, real, and each has the
  file-then-notify shape that shows the difference from a heredoc.
- **Observation:** shell commands through `run` first, agent calls later only if needed. Recommended.
