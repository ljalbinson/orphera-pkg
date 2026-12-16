# Orphera

Orphera is a distributed orchestration system for coordinating real,
multi-node infrastructure changes — not a package installer with a
prettier syntax. A central `orchestrator` directs persistent `agent`
daemons over authenticated gRPC/TLS, and can stage work across a fleet
with genuine cross-node awareness: one node's config can embed
another's address, a rollout can wait on a quorum of N healthy nodes
before proceeding, and a whole tier can gate on another tier's
readiness — the kind of coordination a flat list of per-host SSH tasks
can't express. It's been used to bring up a real 3-node Ceph cluster
end-to-end (mon quorum, mgr, OSDs), not just installed a few packages.

Where Ansible executes ad hoc, per-run scripts pushed over SSH, Orphera
runs long-lived agents that a coordinator drives directly, and gives you
three ways to describe what should happen: declarative YAML, a typed
Scala DSL with compile-time checking, or run-time-compiled Scala
scripts — all sharing the same staged, health-gated execution engine
underneath. It currently targets Debian/Ubuntu hosts (`apt`,
`systemd-networkd`) and Rocky/Red Hat-family hosts (`dnf`, NetworkManager), built for a small, deliberately understood feature
set rather than broad platform coverage first.

**Status: early / pre-production.** No automated test coverage yet beyond
what's described in [Testing](#testing). Not hardened for use against
untrusted networks or adversarial input.

## Index

New to Orphera? [docs/GETTING_STARTED.md](docs/GETTING_STARTED.md) takes you from the release packages to a first command and a first playbook.

- [Architecture](#architecture)
- [Requirements](#requirements)
- [Building](#building)
- [Certificates](#certificates)
- [Running (development)](#running-development)
- [Inventory](#inventory)
- [CLI reference](#cli-reference)
- [Playbooks](#playbooks)
- [Cross-node coordination and staged playbooks](#cross-node-coordination-and-staged-playbooks)
- [Cross-node data and vars](#cross-node-data-and-vars)
- [Network config safety](#network-config-safety)
- [Fact gathering](#fact-gathering)
- [File retrieval](#file-retrieval)
- [Restartability](#restartability)
- [Observability](#observability)
- [Versioning](#versioning)
- [Authentication and security notes](#authentication-and-security-notes)
- [Secrets](#secrets)
- [Typed configuration files and check mode](#typed-configuration-files-and-check-mode)
- [Provisioning a new host](#provisioning-a-new-host)
- [Decommissioning a host](#decommissioning-a-host)
- [Installing the command line](#installing-the-command-line)
- [Building a second control host](#building-a-second-control-host)
- [A GitLab runner that can run Orphera](docs/GITLAB-RUNNER.md)
- [Makefile targets](#makefile-targets)
- [Testing](#testing)
- [Development notes](#development-notes)
- [Example: a real Ceph cluster deployment](#example-a-real-ceph-cluster-deployment)
- [Example: OpenStack Keystone and Cinder from Kolla images](#example-openstack-keystone-and-cinder-from-kolla-images)
- [Scala Native versions of the VM scripts](#scala-native-versions-of-the-vm-scripts)
- [Example: parallel network throughput test (iperf3)](#example-parallel-network-throughput-test-iperf3)
- [Example: a file server for Linux and macOS](#example-a-file-server-for-linux-and-macos)
- [Example: a Lustre file system (tst43-tst50)](#example-a-lustre-file-system-tst43-tst50)
- [Example: a Kubernetes cluster on VMs (tst30-tst41)](#example-a-kubernetes-cluster-on-vms-tst30-tst41)
- [The lab stacks: Slurm, Kafka, PostgreSQL, FreeIPA and OpenBao](#the-lab-stacks-slurm-kafka-postgresql-freeipa-and-openbao)
- [More playbooks in `manifests/`](#more-playbooks-in-manifests)
- [Known gaps / not yet built](#known-gaps--not-yet-built)

## Architecture

```
orchestrator (CLI)  --gRPC/TLS-->  agent (daemon, runs as root on managed host)
      |
      +-- also drives SSH directly for first-time agent bootstrap/teardown
```

- **`agent`** — a small daemon, one per managed host, listening on
  `50051`. Executes commands locally (`apt-get` or `dnf`, file writes,
  `networkctl reload` or `nmcli`, `dpkg` or `rpm`, `shutdown`) and streams progress back.
  There are two implementations of it: `agent/` in Scala, which the
  top-level build packages, and `agent-go/` in Go (see [Go agent](#go-agent)).
- **`orchestrator`** — a CLI you run from your workstation or a control
  host. Reads a static inventory, dispatches commands to one or more
  agents in parallel, and renders their event streams to the console.
- **`common`** — shared protobuf-defined message/service types
  (`Protocol.proto`), compiled via `sbt-fs2-grpc` into fs2/Cats Effect
  streaming clients and server stubs.

The agent RPCs that change a host are server-streaming (or bidi, for
file transfer) and report progress via a shared `Event` type
(`PROGRESS` / `OUTPUT` / `RESULT`), so the console output for every
command follows the same shape. The read-only queries (`facts`,
`version`, `uptime`, `thread-info`) are plain request/response calls.

## Requirements

**Build machine:**

(On a clean Mac, `utils/macos-setup.sh` installs JDK 21, sbt, Go and the GitHub CLI under `~/.local`, with no Homebrew.
After it, `sbt compile`, `sbt test` and `make orpheracli` work on macOS (run on an Intel Mac with Sonoma); the `.deb` and
`.rpm` packages stay a Linux build, and GitHub builds them when a `v*` tag is pushed.)

- **JDK 21.** Developed and tested against Oracle GraalVM 21.0.9
  (`21.0.9+7-LTS`) — any standard JDK 21 distribution should compile
  and run the JVM assembly jars fine; GraalVM is only actually needed
  if you intend to attempt `native-image` (currently non-functional,
  see below).
- **sbt 1.10.7**, pinned via `project/build.properties`. This is a hard
  requirement, not a suggestion — the project does **not** build on
  sbt 2.x. `sbt-fs2-grpc` (and several of its transitive plugin
  dependencies) are not published for sbt 2's plugin toolchain as of
  this writing; attempting to build under sbt 2 fails at the
  dependency-resolution stage before any code compiles. If your
  machine has sbt installed globally at a different version, the
  `project/build.properties` pin overrides it for this project only —
  no global sbt downgrade needed.
- **`protoc`** is *not* a separate manual install — `sbt-protoc`
  (pulled in transitively via the `Fs2Grpc` sbt plugin) fetches a
  matching `protoc` binary automatically on first build. No action
  needed unless your network blocks Maven Central, in which case the
  first `sbt compile` will fail trying to download it.
- **`openssl`**, for certificate generation (`make certs`).
- **`rpmbuild`** (optional; Ubuntu: `sudo apt install rpm`), for the Rocky/Red Hat
  `.rpm` package (`make rpm`). `make release` builds it when present and skips it
  otherwise.
- **`dpkg-deb`**, for building the `.deb` package (`make deb`). This
  effectively means the `.deb` must be built on a Debian/Ubuntu-family
  machine (or a container thereof) — it is not cross-buildable from,
  e.g., macOS without a Linux toolchain available.
- Internet access to Maven Central / repo1.maven.org for dependency
  resolution on first build (and after any `build.sbt`/`plugins.sbt`
  change). Builds are otherwise fully offline once the local
  `~/.ivy2`/`~/.cache/coursier` caches are warm.

**Target (managed) hosts:**

- Debian/Ubuntu with `systemd` and `apt`, or a Red Hat-family host (tested: Rocky 10)
  with `systemd` and `dnf`. The agent chooses the package manager on the host, so
  one command can serve a mixed fleet.
- `systemd-networkd` or `NetworkManager` if using `network-apply`: the agent
  uses networkd (`networkctl reload`, `/etc/systemd/network/*.{network,netdev,link}`)
  unless the host has `nmcli` and no `networkctl` (Rocky/RHEL), in which case it
  uses NetworkManager keyfiles.
- A JRE (`default-jre-headless` or equivalent) — pulled in
  automatically as a `.deb` dependency (`java-headless` for the `.rpm`); no manual install needed if
  installing via the package.
- Root privileges for the agent process itself (package management,
  file ownership changes, network reconfiguration, and reboot all
  require it) — the systemd unit runs it as `User=root`.

**Orchestrator/control host** (may be the same machine as the build
machine, or different):

- JDK 21, to run the orchestrator's assembly jar (or `sbt run` it
  directly from source).
- [`age`](https://age-encryption.org) (Ubuntu: `sudo apt install age`,
  which also provides `age-keygen`), for the encrypted secret store used
  by `orphera secrets` and by playbooks that need a password. Nothing
  else needs it; see [Secrets](#secrets).
- SSH client (`ssh`, `scp`) with non-interactive key-based auth
  configured to target hosts, for `bootstrap`/`teardown` specifically.
  Password or passphrase-prompting auth will hang rather than fail
  cleanly — see [Provisioning a new host](#provisioning-a-new-host).

**Known-working combination**, as actually built and run over the
course of this project: Ubuntu (build/target hosts), Oracle GraalVM
21.0.9, sbt 1.10.7, Scala 3.8.4. Other JDK 21 distributions and recent
Debian/Ubuntu releases are expected to work but haven't been
specifically verified.

## Building

```bash
sbt clean compile      # compiles common (protobuf codegen), agent, orchestrator
sbt test               # runs unit tests (see Testing)
sbt agent/assembly      # produces agent/target/scala-3.8.4/agent-assembly-<version>-SNAPSHOT.jar
sbt orchestrator/assembly
```

Or, for the full pipeline (test → assembly → `.deb`):

```bash
make            # clean, test, assembly, deb
make deb        # just stage + build the .deb (implies assembly)
make verify     # build and print package contents/metadata
```

See [Makefile targets](#makefile-targets) below for the full list.

### A note on native-image

We evaluated compiling the agent/orchestrator to native binaries via
GraalVM `native-image` for faster startup and no JRE dependency. This is
**not currently working** — `grpc-netty-shaded`'s static initialization
order conflicts with native-image's build-time class initialization in
ways that persist even after explicitly marking the relevant classes
`--initialize-at-run-time`; the binary can build "successfully" and then
crash at runtime on the first real TLS handshake (missing reflection
metadata for internal Netty classes).

The `.deb` package therefore ships the JVM assembly jar and depends on
`default-jre-headless`. Revisiting native-image would mean either (a)
generating full reflection/resource config via GraalVM's tracing agent
run against a real end-to-end exercise of every RPC path, or (b)
swapping the transport away from `grpc-netty-shaded` to a native-image-
friendly alternative (e.g. `http4s-grpc`). Neither has been attempted
yet. The Go agent below is the other route to an agent with no JRE.

### Go agent

`agent-go/` is a second implementation of the agent, in Go. It serves the
same gRPC protocol (generated from the same `Protocol.proto`) on the same
port, with the same token, certificates and never-reboot marker, so the
orchestrator works with either. It builds to a single static binary with no
Java runtime; `orphera thread-info` shows it at about 15 MB resident and 8
threads, against roughly 170 to 200 MB and 30 threads for the JVM agent.

It has its own Makefile and is not part of the sbt build or `make release`:

```bash
cd agent-go
make            # lint (gofmt, go vet, staticcheck), tests, binaries
make deb        # orphera-agent_<version>+go_amd64.deb
make rpm        # orphera-agent-<version>+go-1.x86_64.rpm
cd ..
orphera deploy-agent --nodes tst0
```

`deploy-agent` skips a node that already reports the package's version (it prints `already running …, skipped`),
so a repeat run costs a version query per node; `--force` installs on every node regardless, which a rebuilt agent
with an unchanged version number needs. It sends the package to at most 8 nodes at a time (`--parallel <n>`).

The Go agent is the default for `deploy-agent` and `bootstrap`: they take the newest Go package in `agent-go/`
(`.deb` for Ubuntu nodes, `.rpm` for Rocky), so run them from the repository directory. `--scala` (deploy-agent)
uses the Scala agent's newest package in the current directory instead; `--agent <path>` names a file explicitly
and cannot be combined with `--scala`. `make release` builds the Go packages after the Scala ones.

The packages are the same `orphera-agent` package as the Scala ones, with the
Go binary in place of the jar, so either replaces the other with
`deploy-agent`. Their version is `VERSION` with `+go` added, which the agent
also reports, so `orphera version` shows which agent a node runs.

The Go agent is what `deploy-agent` and `bootstrap` install unless you pass `--scala`
(deploy-agent) or `--agent <path>`. `make release` builds the Go packages too, if Go is installed.

[`agent-go/README.md`](agent-go/README.md) has the details: layout,
differences from the Scala agent, how its facts match the JVM's, and trying
it on a node by hand.

### Versions and tags

`VERSION` is bumped by `make release` (`make bump-patch`), which does not
commit the change or tag it: commit `VERSION` with a message such as
`Release 0.1.198`, and tag by hand (`git tag -a v0.1.198 -m "Release
0.1.198"`, then `git push origin v0.1.198`) when a version is worth
marking. Tags exist only for some versions (the first is `v0.1.156`, a
development baseline that compiles), so to find
the code a given `.deb` was built from, look for its `Release <version>`
commit with `git log --grep "Release 0.1.198"`. See
[CHANGELOG.md](CHANGELOG.md) for what each version contains.

### Releases

Pushing a tag `vX.Y.Z` (as above) starts `.github/workflows/release.yml`, which checks the tag against
`VERSION`, builds the packages and publishes a GitHub Release with these files and a `SHA256SUMS`:

| File | What |
|---|---|
| `orphera-agent_<version>_amd64.deb`, `orphera-agent-<version>-1.noarch.rpm` | the agent, for Debian/Ubuntu and Rocky/Red Hat hosts |
| `orphera-go-agent_<version>_amd64.deb`, `orphera-go-agent-<version>-1.x86_64.rpm` | the [Go agent](#go-agent): the same `orphera-agent` package with a Go binary instead of the JVM, no Java needed (the package version is `<version>+go`) |
| `orphera_<version>_all.deb`, `orphera-<version>-1.noarch.rpm`, `orphera-<version>.tar.gz` | the `orphera` command line (see [Installing the command line](#installing-the-command-line)) |

None contains a certificate, so the same files serve every site; each node gets its own certificate from `orphera bootstrap`.
The prod OpenStack cloud (build, shutdown, cold start) is described in [docs/PROD-CLOUD.md](docs/PROD-CLOUD.md).

A cold start on a new control host:

```sh
curl -LO https://github.com/ljalbinson/orphera-pkg/releases/download/v<version>/orphera_<version>_all.deb
curl -LO https://github.com/ljalbinson/orphera-pkg/releases/download/v<version>/orphera-agent_<version>_amd64.deb
curl -LO https://github.com/ljalbinson/orphera-pkg/releases/download/v<version>/SHA256SUMS
sha256sum --ignore-missing -c SHA256SUMS
sudo apt install ./orphera_<version>_all.deb
# put inventory.yaml (and config/) in ~/.config/orphera, then make the CA (or copy yours into ~/.config/orphera/certs):
orphera init-ca
orphera bootstrap --agent orphera-agent_<version>_amd64.deb --nodes ... --ssh-user localadmin
```

## Certificates

Orphera uses TLS between orchestrator and agent, verified against a
private CA, plus a shared-secret token (`ORPHERA_TOKEN`) checked on
every RPC as a second, independent auth factor.

Make the CA once:

```bash
make certs        # in a checkout
orphera init-ca   # anywhere: the same CA, made in ORPHERA_CERTS_DIR (~/.config/orphera/certs for the package)
```

This produces `certs/ca.{crt,key}`. The orchestrator trusts `ca.crt`;
`ca.key` signs each node's own certificate and must stay private.

### Per-node certificates

Every agent has a certificate and key of its own; the agent package ships
none, and not the CA certificate either (the agent reads it only for mutual TLS, see below), so the same
package serves every site and building it needs no `make certs`. `orphera bootstrap` issues one to each node it installs, and
`orphera issue-certs [--nodes ...] --ssh-user localadmin` issues (or
renews) them for nodes already running. Over SSH, each node generates a
new key in `/etc/orphera-agent/tls/` (mode 0600; the key never leaves the
node) and sends back a signing request; the orchestrator signs it with
`certs/ca.key`, naming exactly the node's inventory `host` (a DNS name or
an IP address), and sends the certificate back. The node checks that the
certificate matches the new key before replacing anything and restarting
the agent, so a failure leaves the current pair in place. Certificates
are valid for 825 days; rerun `issue-certs` to renew.

No package owns `tls/`, so installing or upgrading the agent never
removes it. An agent with no certificate in `tls/` will not start, and
says so in its journal; `deploy-agent` refuses to upgrade such a node,
since the upgraded agent could not start and there would be no SSH
session to recover with — run `issue-certs` for it first.

### Mutual TLS

By default an agent accepts any TLS client that holds the token. Mutual TLS adds a second key: the agent also requires
the caller to present a client certificate signed by the CA, so a copy of the token alone no longer gets in. It is
turned on per node, so it can be rolled out a few nodes at a time:

```bash
orphera issue-client-cert                                         # once per orchestrator: certs/client.crt and client.key
orphera issue-certs --nodes tst0,tst1 --ssh-user localadmin --client-auth
```

`issue-client-cert` makes this orchestrator's certificate and key in `certs/` (or `ORPHERA_CERTS_DIR`), signed by
`certs/ca.key` (valid 825 days, `--days N`; `--force` replaces it). From then on the orchestrator presents it to every
agent; an agent that does not ask for one ignores it. Each orchestrator needs one: on scala1, either run it there (it
needs `ca.key`) or copy `client.crt` and `client.key` from scala0. Keep `client.key` as private as `ca.key`: with the
token, it is what gets into a node.

**Who is acting.** A certificate can also name a person: `orphera issue-client-cert --operator alice --role deployer`
makes `certs/operators/alice.crt` and `.key` (subject `CN=alice, OU=deployer`, valid 30 days, `--days N`). Give them to
alice, who sets `ORPHERA_OPERATOR=alice`; the orchestrator then presents that certificate in place of `client.crt`
(and stops with an error if it is missing, rather than falling back to the shared one). The audit log (`orphera
audit-log`) shows `operator=alice role=deployer` on each entry, and an agent that requires client certificates logs
every call with the same name and role (`journalctl -u orphera-agent`). Names and roles are lower-case letters, digits,
`.`, `_` and `-`. This records who.

**What each role may do.** `access.yaml` (beside `inventory.yaml`) says which operations each role may use, and on
which nodes; `orphera issue-policy --nodes tst0` puts the part for that node on it as `/etc/orphera-agent/policy`
(`--dry-run` only prints it, `--remove` takes it off again, which allows every call as before). The agent then refuses
a call, with `PERMISSION_DENIED` and a message naming the role and what it may do, unless the role in the caller's
certificate may make it; the orchestrator's own `client.crt` has the policy's `default_role`. Operations are `facts`,
`version`, `uptime`, `thread-info`, `check-file`, `observe`, `apply-files`, `apply-access`, `apply-software`, `apply-database`, `apply-rabbit`, `apply-containers`, `apply-keystone`, `apply-openstack`, `apply-certs`, `apply-fetch`, `apply-ironic`, `fetch`,
`copy`, `packages`, `run`, `reboot`, `shutdown`, `network`, or `all`; a call that no operation lists is refused to every
role but one with `all`. A role with `run` is root on the node. `orphera apply` reads with `observe` and `facts` and
changes with `apply-files` (files, directories, links, lines, sysctl, modules), `apply-access` (users, groups, keys,
mounts), `apply-software` (packages, services) and `apply-database` (the databases and user of a MariaDB node, from agent
0.1.224, and a user on its own with server-wide privileges, from 0.1.234), which the Go agent performs itself from a fixed list of actions, so a role can apply descriptions without `run`; only a `command` resource, or a guard on one, needs `run`.
`orphera issue-policy` will not place a policy that names one of these operations on an agent that predates it (it would
refuse every call). `revoked:` lists serial
numbers (in quotes, hexadecimal; `openssl x509 -noout -serial -in certs/operators/alice.crt`) to refuse before the
certificate expires. A node must already require client certificates, and run an agent from 0.1.211 on, before
`issue-policy` will place a policy on it. A policy the agent cannot read refuses everything, and says why in its
journal. `paths: [/etc/ceph/, /srv/]` in a role limits `copy`, `check-file` and `fetch` to those prefixes (the Go agent
0.1.212 or later only; `issue-policy` refuses a node with another agent, and a role that can `run` cannot have paths).
`orphera policy-info [--nodes ...]` shows whether each node holds the policy `access.yaml` gives it.

**Early refusal.** With `ORPHERA_OPERATOR` set and an `access.yaml` beside the inventory, the orchestrator checks the
command against the operator's role before it contacts any node, and refuses with the agent's own words for every node
at once (`alice (viewer) may not run commands (access.yaml); no node was contacted: tst3, tst4: role 'viewer' may not
make the call ExecuteCommand (operation run); ...`). It covers the commands that make agent calls (`run`, `install`,
`copy`, `reboot`, `facts`, `apply`, ...), not those that go over SSH (`bootstrap`, `issue-certs`, `issue-policy`,
`teardown`) or a playbook, whose calls are known only as it runs: for those the agent's refusal is still the real one.
It is advice, not enforcement: a node may hold an older policy than `access.yaml`, so `ORPHERA_ACCESS_CHECK=off` skips
it, and the agent decides either way. For a `.yaml` description the check names the calls its resource kinds need, so a
role with `observe`, `facts` and `apply-files` is allowed to apply a description of directories and lines and refused one
with a `command`; a viewer with `facts` and `observe` can use `apply --check`.

**Kerberos (FreeIPA).** A step-by-step guide is in [`docs/KERBEROS-TUTORIAL.md`](docs/KERBEROS-TUTORIAL.md). With the Go agent built with `make GOTAGS=krb` in `agent-go` (or the Scala agent, 0.1.239 or later, which needs no special build: it uses the JDK's own Kerberos and the node's `/etc/krb5.conf`) and `ORPHERA_KERBEROS=on` on the node
(`utils/set-agent-kerberos.sh --nodes ... --realm LJALBINSON.COM`), an agent checks the Kerberos ticket a caller sends
(`kinit`, then `ORPHERA_KERBEROS=1 orphera ...`; the ticket is for `host/<node>` and is checked with the node's host
keytab) and names the caller and the groups it has on the node in its journal. What a ticket is worth is set per node in
the `kerberos:` section of `access.yaml` (a realm, which IPA group gives which role, and a mode): `off` (a ticket decides
nothing), `accept` (a call with a ticket takes its roles from the caller's groups; one without a ticket keeps the role of
its certificate; a ticket that is sent and not accepted is refused, never ignored) or `required` (a ticket is needed and
the certificate's role is not used). A caller in several groups holds all of their roles, and a call is allowed when any
of them allows it. A node with Kerberos in its policy also needs client certificates (`issue-certs --client-auth`), and
an agent that does not check tickets refuses to start with such a policy. `manifests/ipa_orphera_roles.scala` makes the
three IPA groups. The roles come from `id -Gn <user>` on the node, so an IPA user with a local account of the same name
(`localadmin` on the lab nodes) shows only its local groups there. `revoked:` takes principals (`"name@REALM"`) as well as
serial numbers. `manifests/test_kerberos.sh` tests `accept` and `required` on one IPA client node end to end (see the design document for moving a node to `required`). On the control host, `ORPHERA_KERBEROS=1` sends the ticket, and the early refusal (before any node is
contacted) and the audit log (`krb`, `groups`) use it too; the early refusal needs the host to resolve the caller's IPA
groups (`id -Gn <user>`), else the agent's own refusal is the one you see. Design: `docs/KERBEROS-AUTHZ-DESIGN.md`.

`issue-certs --client-auth` renews the node's certificate as usual and also puts `certs/ca.crt` on the node as
`/etc/orphera-agent/tls/ca.crt`. While that file is there, the agent (Scala or Go) refuses a caller without a client
certificate from that CA, and its start line says `client certificates required`. It refuses to run if this
orchestrator has no client certificate yet, since it could not reach the node afterwards. `issue-certs
--no-client-auth` takes the file off again; `issue-certs` without either leaves it as it is. A node whose agent is
older than this ignores `tls/ca.crt`, so upgrade it (`deploy-agent`) first. A caller without the certificate sees
`client certificate required: the node requires mutual TLS, and this orchestrator has no client certificate (...)`,
and one whose certificate is from another CA `client certificate rejected: ...`; the TLS handshake fails before the
token is looked at.

`orphera cert-info [--nodes ...]` shows which certificate each agent
actually presents, read from the TLS handshake (no SSH or token needed):

```
[tst8] per-node tst8.ljalbinson.com  expires 2029-01-21 (825d)  serial 5f3a9c001122  sha256 AB:CD:...
```

A line ending `!! ...` names a problem: the certificate does not name the
node's host, is not signed by `certs/ca.crt`, has expired, or expires
within 30 days. The command exits non-zero if any node has a problem or
cannot be reached.

`certs/*.key`, `certs/*.srl` and `certs/*.csr` are git-ignored; never
commit private keys. The orchestrator reads `ca.crt` from `ORPHERA_CERTS_DIR`
(default `certs`, relative to where `orphera` runs): the `orphera` wrapper (`utils/orphera`) changes into
`$ORPHERA_HOME` (default `~/orphera-pkg`, if that exists) first, whatever directory you
run it from. The agent reads its own certificate and key from
`/etc/orphera-agent/tls/`.

### Replacing the CA

Do this if the CA key has been committed, copied somewhere it should not
be, or otherwise exposed. Every node's certificate was signed by the old
CA, so every node needs a new one, and the orchestrator trusts one CA at a
time:

1. Move the old directory away (`mv certs ~/certs-old`) and run
   `make certs`. Keep `certs/ca.key` private.
2. `orphera issue-certs --ssh-user <user>` (all nodes, or `--nodes ...`).
   It works over SSH, so it does not need the old certificate to be
   trusted, which is why it is used and not a gRPC command. Do one node
   first: `orphera version --nodes <node>` fails before it has a
   certificate from the new CA and succeeds afterwards.
3. `orphera cert-info` should show every node's certificate as signed by
   the new CA. A node that was down during the rollout keeps its old
   certificate and cannot be reached until `issue-certs` has been run for
   it. `bootstrap` also issues a certificate, for nodes being installed
   or reinstalled.
4. To confirm the old CA is rejected, make a directory that holds only the
   old `certs/ca.crt` and the inventory, and run from it:

   ```bash
   mkdir -p /tmp/catest/certs
   cp inventory.yaml /tmp/catest/
   cp ~/certs-old/ca.crt /tmp/catest/certs/
   ORPHERA_HOME=/tmp/catest orphera version --nodes <node>
   ```

   It must print `unreachable`. `ORPHERA_HOME` has to be a directory
   because the `orphera` wrapper changes into it before it starts, so
   running the command from another directory proves nothing.
5. Delete the old directory, including backups.

Git history keeps any key that was ever committed, so a key that has
been public is replaced, not just removed from the tree.

## Running (development)

```bash
# terminal 1 — start an agent locally
export ORPHERA_TOKEN="dev-secret"
sbt "agent/run"

# terminal 2 — drive it
export ORPHERA_TOKEN="dev-secret"
sbt "orchestrator/run install curl vim"
```

`Compile / run / fork := true` is set on both projects — required so
cats-effect's `IOApp` runtime and Netty's threads get a real, separate
JVM rather than sharing sbt's own, which otherwise causes spurious
mid-request `RST_STREAM CANCEL` errors.

## Inventory

Hosts, groups, and their variables are defined in `inventory.yaml` at
the repo root, loaded once at startup by `InventoryYaml.scala`. Its
location is a path or a URI, chosen with `-I <uri>` before the command or
`ORPHERA_INVENTORY` (see [Where the inventory and configs are](#where-the-inventory-and-configs-are)):

```yaml
nodes:
  - name: tst0
    host: tst0.yourdomain.com
    vars:
      cluster_ip: "10.0.5.11"
      ceph_role: mon-leader

  - name: tst1
    host: tst1.yourdomain.com
    vars:
      cluster_ip: "10.0.5.12"

groups:
  - name: mons
    members: [tst0, tst1]
    vars:
      ceph_role: mon
```

**`never-reboot: true`** on a node, or on a group (which covers its members), marks a host that must not be
rebooted, such as a hypervisor:

```yaml
nodes:
  - name: gs1
    host: gs1.yourdomain.com
    never-reboot: true
groups:
  - name: hypervisors
    members: [gs2, gs3]
    never-reboot: true
```

`orphera reboot` and `orphera shutdown` skip such nodes and say so, and still act on the others. A `reboot` task in a
playbook, or a `reboot` pipeline step, fails on such a node with a message naming the property. Only the value `true`
or `false` is accepted. The name says reboot, but it also stops `orphera shutdown`: a host that must stay up must not be
powered off either. It guards Orphera's own reboot and shutdown paths: it does not stop a command that reboots or powers
off the host itself (run with `orphera run -- shutdown`), nor the VM scripts in `utils/`, which act on a guest, not the
host the property is usually set on.

The inventory is read by the `orphera` command, so only a current `orphera` obeys it: an older build sends the shutdown
straight to the host. For a host that must stay up, the agent can refuse as well. An agent whose host has the file
`/etc/orphera-agent/never-reboot` (or the path in `ORPHERA_NEVER_REBOOT_FILE`) answers a reboot or shutdown request with
`FAILED_PRECONDITION`, whichever `orphera` sent it. It checks the file on every request, so creating or removing it
needs no restart. `utils/sync-never-reboot.sh` creates the file on every host the inventory protects (same rule: the
node, or a group it is in); it shows what it would do unless given `--apply`, and `--prune` also removes the file from
hosts that are no longer protected. The agent must be a build that has the check: deploy it first, then run the script.
An older agent ignores the file.

`orphera version` prints the build of `orphera` itself first (version, commit, commit date, and whether the tree had
uncommitted changes), then each node's agent version. Compare the commit with `git log -1` in the checkout to see whether the
installed jar is older than the code.

A missing or malformed `inventory.yaml` fails loudly — a clear stderr
warning at startup, then an empty inventory (so every subsequent "no
matching nodes" error traces back to it) — rather than failing
silently.

**Node and group vars** are available in every playbook task's
templates and `when:`-style lookups, nested under
`nodes.<node-name>.*` alongside gathered facts and `set_fact` values
— see [Cross-node data and vars](#cross-node-data-and-vars) for the
full merge and precedence rules.

**Targeting groups.** Any command that takes `--nodes` also takes
`--node-groups g1,g2`, which expands to the members of those `groups:`
entries. Combined with `--nodes` it is a union (duplicates dropped).
An unknown group name is an error listing the defined groups, rather
than quietly targeting fewer nodes. The expansion happens before the
command is parsed, so it also works for `bootstrap` and `teardown`
(which require explicit targeting) and the audit log records the
resulting node list:

```
orphera dist-upgrade --node-groups mons
orphera run --node-groups mons --nodes tst5 -- uptime
```

**Leaving nodes out.** `--exclude-nodes a,b` takes nodes out of what `--nodes` and `--node-groups` selected, so a group
can be used with some members left out:

```
orphera dist-upgrade --node-groups mons --exclude-nodes tst1
orphera reboot --node-groups ceph --exclude-nodes tst0 --yes
```

With neither `--nodes` nor `--node-groups` it means every node except those, for the commands where no `--nodes` already
means every node (`install`, `remove`, `autoremove`, `dist-upgrade`, `copy`, `write-file`, `network-apply`, `deploy-agent`,
`run`, `fetch`, `facts`, `version`, `uptime`, `thread-info`):

```
orphera deploy-agent --agent orphera-agent_0.1.200_amd64.deb --exclude-nodes tst8
```

For `reboot`, `shutdown`, `teardown`, `bootstrap`, a pipeline and the playbook commands it is an error, so leaving one node
out can never point them at the whole fleet. A name that was not selected is an error (a typo would otherwise leave the node in), as is an exclusion that leaves no nodes. It is applied with
the group expansion, so the audit log records the nodes that were actually targeted. A pipeline's steps cannot give it;
put it on the pipeline itself.

**The groups defined.** `orphera nodes --groups` lists every group with its members, and `orphera nodes` with the
same `--nodes`, `--node-groups` and `--exclude-nodes` prints the nodes a selection stands for, one per line, without
contacting any of them (scripts such as `utils/vmctl.sh` use it). Besides `mons` (which carries the Ceph vars), the
inventory has groups for targeting only, with no vars and no `never-reboot`: `ceph`, `galera`, `caches`, `openstack`,
`openstack-compute`, `k8s`, `k8s-control`, `k8s-infra`, `k8s-workers`, `k8s-dns`, `lustre`, `lustre-servers`,
`lustre-clients` and `hypervisors`.

```
orphera nodes --node-groups k8s-workers --exclude-nodes tst39
```

There is no dynamic inventory source (cloud provider API, etc.) —
static and hand-edited only, for now.

## CLI reference

### Where the inventory, configs and playbooks are

Three global options go **before** the command:

| Option | Environment variable | Default | What it locates |
|---|---|---|---|
| `-I`, `--inventory <uri>` | `ORPHERA_INVENTORY` | `inventory.yaml` | the inventory |
| `-c`, `--config-dir <uri>` | `ORPHERA_CONFIG_DIR` | `config` | the directory of per-VM config files |
| `-m`, `--manifests <dir>` | `ORPHERA_MANIFESTS` | `manifests` | the directory of playbooks |

```
orphera -I file:///etc/orphera/inventory.yaml -c file:///etc/orphera/config version
orphera -c /srv/vms cluster-playbook manifests/gen_set_dns.scala --config tst7
orphera -m /usr/share/orphera/manifests cluster-playbook gen_set_dns.scala gen_packages.scala --config tst7
```

A playbook that cannot start (a `--config` file that does not load, such as a hypervisor config given to a VM playbook, or a
missing `--config`) prints one line, `Error: ...`, and exits 1; a failed stage ends with `Cluster playbook '...' failed (see
output above)`. `ORPHERA_DEBUG=1` prints the full Java stack trace for a start-up error.

A playbook given as a bare file name ending in `.scala`, `.yaml` or `.yml` is looked for in the manifests directory first and,
if it is not there, taken as it is (so a file in the current directory still works). A name with a `/`
(`manifests/gen_set_dns.scala`, `/srv/pb/x.yaml`), the `@bootstrap` step and the name of a compiled playbook are never looked
up, so every command line that worked before still means the same. The manifests directory is a plain path or a `file:`
URI: a `.scala` playbook is compiled from a file.

The option wins over the environment variable, which wins over the default. A location is a plain path or a URI;
`file:` URIs (`file:///path`), plain paths and `mariadb://` can be read. A `mariadb://user@host/database/inventory` or
`.../database/config` location reads the tables read-only, over TLS verified against `certs/ca.crt`, with the password from the
secret `orphera/inventory-db-reader` ([docs/MARIADB.md](docs/MARIADB.md)). Another source is added in one place
(`Sources.register`, `Locations.scala`) and nothing that reads the inventory changes. A scheme with no reader is
refused with the list of those there are. Relative paths are relative to `ORPHERA_HOME`, as the launcher changes into
it first. The options also reach the playbook scripts and pipeline steps that `orphera` starts. They go before the
command because after it `-c` would be ambiguous (`orphera run sh -c ...`). The files have JSON Schemas, in
[`schemas/`](schemas/) and described in [docs/SCHEMAS.md](docs/SCHEMAS.md); `make check-schemas` checks them.

**The shell scripts follow the environment variables, not the options.** `manifests/build_openstack_stack.sh`,
`mk-new-and-empty.sh`, `par-mk-new-and-empty.sh`, `rebuild_openstack_from_scratch.sh` and the VM scripts in `utils/`
find `config/<vm>.yaml` and `inventory.yaml` through `utils/orphera-sources.sh`, which reads `ORPHERA_CONFIG_DIR` and
`ORPHERA_INVENTORY` (a plain path or a `file:` URI; any other scheme is refused with a message). They do not read `-I` and
`-c`, because those are options of the `orphera` command, so set the variables, which `orphera` itself also reads. For a
database, export it first (`orphera db export --from mariadb://... --out DIR`) and point both variables at `DIR`. `make check-scripts` checks
this without a lab. See [docs/MARIADB.md](docs/MARIADB.md).

The scripts name playbooks by bare file name (`orphera cluster-playbook gen_set_dns.scala`), not `manifests/gen_set_dns.scala`, so
`orphera` finds them in `-m` / `ORPHERA_MANIFESTS` (default `manifests`), and a script run with `ORPHERA_MANIFESTS=/usr/share/orphera/manifests`
applies the playbooks from there. The scripts call each other relative to their own location. They need an `orphera` that has the
`-m` option: 0.1.201 or later (0.1.200 does not have it).

With `-c` set, `--config tst7` means `<config-dir>/tst7.yaml`. A `--config` value that has a `/`, a scheme or a
`.yaml`/`.yml` ending (`config/tst7.yaml`, `/x/y.yaml`) is used exactly as given, as before.

**Running without a checkout of the repository.** `orphera` needs five things, each with a place you can set:

| What | Setting | Default |
|---|---|---|
| inventory | `-I` / `ORPHERA_INVENTORY` | `inventory.yaml` |
| per-VM configs | `-c` / `ORPHERA_CONFIG_DIR` | `config` |
| playbooks | `-m` / `ORPHERA_MANIFESTS` | `manifests` |
| the CA certificate and key (`ca.crt`, `ca.key`) | `ORPHERA_CERTS_DIR` | `certs` |
| run state: `.orphera-state`, `.orphera-logs`, `.orphera-audit`, `.orphera-build-logs` | `ORPHERA_STATE_DIR` | the current directory |

The jars that compile and run `.scala` playbooks are installed by `make orpheracli` as `/usr/local/lib/orphera-scripting.jar`
and `/usr/local/lib/orphera-orchestrator.jar` (`ORPHERA_SCRIPTING_JAR` and `ORPHERA_ORCHESTRATOR_JAR` name others; each falls
back to the build tree under `scripting/target/` or `orchestrator/target/`). The `orphera` launcher runs from `$ORPHERA_HOME` if that is set (it must exist), else
from `~/orphera-pkg` if that exists, else from the current directory, so on a machine with no checkout the relative defaults
above apply to wherever you run it, and the settings move them. Playbook scripts started by `orphera` inherit the
environment variables. `make certs` honours `ORPHERA_CERTS_DIR` too.

Run `sbt "orchestrator/run help"` for the live version of this. Every
command accepts `--nodes host1,host2` (and/or `--node-groups g1,g2`) to target a
subset of inventory;
omitted, it targets everything (**except** `teardown`, which requires
explicit targeting — see below).

Verbs that act on nodes (`install`, `remove`, `dist-upgrade`, `run`, `copy`, `write-file`, ...) exit non-zero if any node reports `success=false`, so `$?` can be relied on in scripts.

| Command | Purpose |
|---|---|
| `install <pkg...> [--update-cache]` | `apt-get install` (`dnf install` on Red Hat-family hosts) |
| `remove <pkg...> [--purge]` | `apt-get remove`/`purge` (`dnf remove`; `--purge` ignored) |
| `autoremove [--purge]` | `apt-get autoremove` (`dnf autoremove`) |
| `dist-upgrade [--no-update-cache]` | `apt-get update` then `apt-get dist-upgrade`, keeping existing config files and never prompting; `--no-update-cache` skips the update. On Red Hat-family hosts it is `dnf upgrade` (with a metadata refresh unless `--no-update-cache`). Also available as the `dist_upgrade` playbook task |
| `copy <local> <remote> [--owner] [--group] [--mode]` | Push a file, with an idempotent pre-check (content hash + owner/group/mode) so unchanged files are skipped |
| `write-file <remote> (--content <string> \| --content-file <local>) [--owner] [--group] [--mode]` | Write a literal string straight to a file on the agent — no local source file required first, unlike `copy`. `--content-file` is for when the string is awkward to pass inline (multi-line, shell-quoting-sensitive); it still just reads that local file and sends its bytes, same mechanism as `copy` |
| `network-apply [--timeout 60]` | Apply pushed `.network`/`.netdev`/`.link` files (or, on NetworkManager hosts, `.nmconnection` keyfiles) with automatic rollback if not confirmed within the timeout — see [Network config safety](#network-config-safety) |
| `reboot [--delay 5] [--wait] [--wait-timeout 300]` | Reboot a host. Runs fully detached from the agent's own process (`systemd-run`), for the same reason as `deploy-agent` below — the agent's own systemd unit would otherwise be killed by the reboot before it can schedule it. `--wait` polls the agent afterward until it answers again, then checks the host's uptime: it must be shorter than the time since the reboot was asked for (`Rebooted: up 31s, 52s after the reboot was asked for`), so an agent that only restarted is a failure (`the agent answers again but the host did not reboot: ...`), as is a host that does not come back within `--wait-timeout`. An agent too old to report uptime is said to be back, with the reboot not confirmed. The same holds for a playbook's `reboot` task with `wait: true` |
| `version [--nodes ...]` | Print the build of `orphera` itself first (version, commit, commit date, "+uncommitted changes" if the tree was dirty), then each agent's running version, baked in at build time from the `VERSION` file — see [Versioning](#versioning) |
| `deploy-agent [--agent <local.deb\|.rpm>] [--remote-path]` | Push and install an updated agent package (`.deb` or `.rpm`, chosen per node; found automatically when `--agent` is omitted) on a host **that already has an agent running**. It refuses to start if the orchestrator has no agent token configured, since an upgraded agent would not start without one, and `deploy-agent` could not repair it. The install runs fully detached from the agent's own process (`systemd-run`), since the agent's own service restart would otherwise kill its own upgrade mid-unpack, so the RPC call that launches it can't itself confirm completion — instead, each node is polled afterward via the `version` RPC (60s default timeout) until it reports the `.deb`'s own version or the timeout elapses; the command's exit code and printed summary reflect that confirmation, not just that the install was launched — see [Versioning](#versioning) |
| `bootstrap [--agent <local.deb\|.rpm>] --nodes ... [--ssh-user] [--ssh-key] [--forget-host-key]` | First-time agent install via SSH, for a host with **no agent yet**. The host's package manager decides whether the `.deb` or `.rpm` is used. `--ssh-user` defaults to `root`; the cloud images used here block root login, so pass `--ssh-user localadmin`. It then issues the node its own certificate (as `issue-certs`; needs `certs/ca.key`) and sets `ORPHERA_TOKEN` in the node's `/etc/orphera-agent/agent.env` to this orchestrator's token (keeping any other lines), restarting the agent. It stops before touching any node if the CA key is missing or if the orchestrator has no agent token configured, because an agent without a token does not start. On a dnf host a package of the same version and release is reinstalled rather than skipped, so a rebuild at an unchanged `VERSION` (new certificates, say) still reaches the node |
| `teardown --nodes ... --yes [--purge]` | Uninstall the agent via SSH. Requires explicit `--nodes` and `--yes` — no fleet-wide default, given the host becomes unmanageable via gRPC afterward. `--purge` also removes the agent's configuration, including its certificate and key in `/etc/orphera-agent/tls` |
| `fetch <remote-path> [--out ./dir]` | Pull a file back from one or more agents into a local directory, one file per node (named `<node>-<filename>`) |
| `facts [--nodes ...]` | Gather and print basic host facts (OS, kernel, CPU/memory, disks, interfaces) from one or more agents |
| `shutdown --nodes ... --yes [--delay 5]` | Power hosts **off** (`shutdown -P now`, detached via `systemd-run` like `reboot`). Refuses to run without `--yes` or without explicit `--nodes`/`--node-groups` (never defaults to everything), because nothing here can power a host back on. Returns once the agent acknowledges scheduling it — it does not confirm the host actually went down |
| `whoami [--nodes ...]` | Say, for each agent (0.1.240 or later), who it takes you to be (client certificate, Kerberos ticket, groups, roles) and whether it would allow a call, in the words of its own log line. Works when your calls are refused, which is when to run it |
| `uptime [--nodes ...]` | Report each agent's host uptime and 1-minute load average — the concrete way to confirm a `reboot` genuinely rebooted the host, not just that the agent came back |
| `nodes [--nodes ...] [--node-groups ...] [--exclude-nodes ...]` | Print the node names a selection stands for, one per line (every node when none is given), expanded exactly as for every other command; `nodes --groups` prints each group with its members, and `nodes --groups g1,g2` only those groups. Reads the inventory only and contacts no node; `utils/vmctl.sh` uses it for `--node-groups` |
| `show-config <name>...` | Print each per-VM config as Orphera reads it, one line per config, from the `-c` / `ORPHERA_CONFIG_DIR` location (a directory or a `mariadb://` location), to compare two sources; read-only, contacts no node |
| `validate-schemas [--schemas DIR] [config-file...]` | Check the inventory and the config files (`-I`, `-c`) against the JSON schemas in `schemas/`, then the rules a schema cannot state (unique names, group members, hypervisors, addresses); read-only, contacts no node; exit 1 on an error, 2 if it could not run |
| `cert-info [--nodes ...]` | Show the TLS certificate each agent presents, read from the TLS handshake (no SSH or token needed): per-node or wildcard, the names it covers, whether it names the host and is signed by `certs/ca.crt`, expiry and days left, serial, SHA-256 fingerprint. Exits non-zero if any node has a problem or cannot be reached — see [Per-node certificates](#per-node-certificates) |
| `issue-certs [--nodes ...] [--ssh-user] [--ssh-key] [--client-auth \| --no-client-auth]` | Give each node a TLS certificate of its own over SSH: the node generates its key (it never leaves the node), the orchestrator signs the request with `certs/ca.key`, and the agent is restarted. A failure changes nothing. Also the way to renew (825 days) or to re-issue after replacing the CA — see [Replacing the CA](#replacing-the-ca). `--client-auth` also puts the CA on the node, which then requires a client certificate; `--no-client-auth` removes it — see [Mutual TLS](#mutual-tls) |
| `issue-client-cert [--days 825] [--force]`, `issue-client-cert --operator <name> --role <role> [--days 30]` | Make this orchestrator's client certificate (`certs/client.crt` and `client.key`, signed by `certs/ca.key`), which it presents to every agent; needed before `issue-certs --client-auth`. Runs on this machine only — see [Mutual TLS](#mutual-tls) |
| `audit-log [--limit 20] [--full]` | List recent invocations of mutating commands (install, copy, bootstrap, teardown, playbooks, ...) from `.orphera-audit/audit.jsonl`: the command, its nodes, outcome and duration. Node lists are shown as runs (`tst0-7,tst9-20`), and a `run` script is put on one line; both are cut at 40 and 100 characters unless `--full`. The status is OK, FAILED (exit n, with the error when the command threw), INTERRUPTED (Ctrl-C), RUNNING (its process is still alive), or NO END RECORD (the process ended without writing one: killed, or a record from before 0.1.204). Read-only commands are not recorded, and there is no per-operator identity — only that someone holding the token ran it from this host. The file rotates by size |
| `thread-info [--nodes ...] [--detail] [--reset-peak]` | Report each agent process's thread count: all OS threads, the Java threads and the most there have been since the agent started, CPUs, resident memory and heap. `--detail` adds the Java thread states and the threads grouped by name (`ioapp-compute`, `grpc-default-ex`, `GC Thread`, ...); `--reset-peak` starts the peak again after reading it, so the next call shows the highest count for one piece of work. An agent older than the orchestrator answers `unsupported` |
| `pipeline <step>... (--nodes ... \| --node-groups ...) [--parallel N] [--quiet]` | Run a chain of verbs on each node, the nodes in parallel. Each step is one quoted verb line, e.g. `orphera pipeline "install tree" "dist-upgrade" "reboot --wait" --node-groups mons`. Steps run in order per node and a failure stops that node only; output is prefixed `[node]`, logged to `.orphera-build-logs/<time>/<node>.log`, and followed by a summary table; exit 1 if any node failed. A step may be any node verb (`install`, `remove`, `autoremove`, `dist-upgrade`, `copy`, `write-file`, `network-apply`, `deploy-agent`, `run`, `fetch`, `facts`, `version`, `uptime`, `thread-info`, `reboot`, `shutdown`) but may not give its own `--nodes` |
| `run-local [--nodes a,b \| --node-groups g] [--parallel N] [--continue] [--timeout S] [--] <command> [args...]` | Run a command on **this machine** (the orchestrator), once per selected node, with the node put in: `{node}` (inventory name), `{host}` (its `host:`) and `{ip}` (the address that resolves to) in any argument, and `ORPHERA_NODE`, `ORPHERA_HOST`, `ORPHERA_IP` in the environment; other braces (`{1..3}`, `${HOME}`) are left alone. The command is run as given, not through a shell (use `sh -c '...'` for pipes), with output (stdout and stderr) printed line by line as `[node] ...`. The nodes run one after the other in the order given (default) or `--parallel N` at a time; a failure (non-zero exit, `--timeout` seconds, default 60, a command that cannot start, a host that does not resolve) stops the nodes not yet started, which the summary shows as skipped, unless `--continue`. A summary table follows and the exit code is 1 if any node failed. It is audited, and it is a command-line verb only: not a pipeline step and not for a playbook. The access policy (`access.yaml`) governs what is done to a node, not what runs here, so `run-local` is for whoever may log in to the orchestrator. Example: `orphera run-local --node-groups prod -- ping -c1 {ip}` |
| `run <command...> [--nodes] [--timeout 60] [--quiet]` | Run an arbitrary command on one or more agents, streaming stdout/stderr and reporting the real exit code. `--quiet` prints only the command's output (still prefixed `[node]`); a failure still prints its exit line and sets the exit code. Use `--` before the command to separate it from `run`'s own flags, e.g. `orphera run --nodes tst0 -- systemctl status nginx` |
| `playbook <file.yaml \| file.scala \| compiled-name> [--resume] [--config <path>]` | Run an ordered, multi-task playbook — from a YAML file, a run-time-compiled Scala script, or a compiled DSL playbook by registered name — see [Playbooks](#playbooks). `--resume` skips tasks already completed in a previous run — see [Restartability](#restartability). `--config` points a `.scala` script at a per-VM YAML config file (`ConfigYaml.fromEnv()`, see [Per-VM config files](#per-vm-config-files---config)); has no effect on a `.yaml`/compiled playbook, which has no code of its own to read it |
| `cluster-playbook <file.yaml \| file.scala> [<file2> ...] [--resume] [--config <path>]` | Run a staged, cross-node-coordinated playbook — see [Cross-node coordination](#cross-node-coordination-and-staged-playbooks). Same `--resume`/`--config` support as `playbook`, applied independently to each file. One or more files run in the order given, stopping at the first one that fails — a shorthand for a fixed sequence (e.g. tear down, then rebuild) without a wrapper script |
| `log-summary <playbook-name \| file.jsonl>` | Print a human-readable table (per-task status/duration, failures called out) from a run's `.orphera-logs` output. A playbook name resolves to that playbook's most recently modified log file — see [Observability](#observability) |
| `init-ca [--days 3650] [--name "Orphera CA"]` | Make the certificate authority (`ca.crt`, `ca.key`) in `ORPHERA_CERTS_DIR` (default `certs`), as `make certs` does but without a checkout. It prints the certificate's SHA-256 fingerprint, and refuses if a CA is already there, since replacing it leaves every node with a certificate nobody trusts. Needs `openssl`; runs on this machine only |
| `secrets init \| list \| generate <name> \| set <name> \| get <name> \| rm <name>` | Manage the encrypted secret store on the machine that runs `orphera` — see [Secrets](#secrets). Does not contact any node. `set` reads the value from one line of standard input; `get` prints the value, so use it only where that is wanted |

There is no `apply <manifest.yaml>` command — the standalone
declarative-file-manifest idea (independent, parallel file pushes, no
task ordering) was designed but superseded before being built;
[Playbooks](#playbooks) is the actual, implemented mechanism for
declarative, ordered multi-step execution, including file pushes as
one task type among several.

**One execution engine.** The commands that change a node (`install`, `remove`, `autoremove`, `dist-upgrade`, `copy`,
`write-file`, `network-apply`, `reboot` and `run`) run as a playbook of one task, named after the command, through the
same executor (`TaskExecutor`) as playbooks and each stage of a cluster playbook. A change to how a task runs therefore
applies to all three. A command differs from a playbook run only in that it gathers no facts, sends `{{...}}` as typed
(no templating), keeps no checkpoint or run log (`audit-log` records it), and shows its output as
`[node] ...` without a task name. The nodes run in parallel and independently: a node that fails, or cannot be reached,
prints one line (`[tst7] unreachable: ...`) and the others carry on; the exit code is 1 if the command failed on any
node. `reboot` skips a `never-reboot` node and says so, where a playbook's `reboot` task fails on it.

**Retries.** These commands take `--retries N` (and optionally `--retry-delay S`): a node where the command failed is
tried again up to N more times, as a playbook task with `retries:` is (see [Retrying a task](#retrying-a-task)). Each
retry prints one line and the exit code is that of the last attempt:

```
$ orphera install tree --nodes tst0,tst2 --retries 2 --retry-delay 10
[tst0] Installing packages
...
[tst0] exit=0 success=true
[tst2] attempt 1 failed (unreachable: UNAVAILABLE: io exception (no route to host: tst2.ljalbinson.com/10.10.5.14:50051)); retry 1 of 2 in 10s
```

They also work in a `pipeline` step (`"install tree --retries 2"`).

## Playbooks

A playbook is an ordered list of tasks, run per node — unlike a
manifest's files (which are independent and pushed in parallel),
tasks within one node's playbook run strictly in sequence, so "install
nginx, then push its config, then remove the old package" is
expressible directly. Different nodes still run their full task
sequences in parallel with each other.

```yaml
name: web-server-baseline

nodes:
  - web1
  - web2

tasks:
  - name: install nginx
    install:
      packages: [nginx]
      update_cache: true

  - name: push nginx config
    copy:
      src: files/nginx.conf
      dest: /etc/nginx/nginx.conf
      owner: root
      group: root
      mode: "0644"

  - name: remove old apache
    remove:
      packages: [apache2]
      purge: true
    when: os_id == "ubuntu"
```

Run with:

```bash
sbt "orchestrator/run playbook manifests/web-server-baseline.yaml"
```

**Available task types:** `install`, `remove`, `autoremove`,
`dist_upgrade`, `copy`, `write_file`, `network_apply`, `reboot`,
`run_command`, `set_fact`, `debug`, `dump_facts` — most of the first
seven map directly onto the corresponding CLI command's underlying RPC
(`dist_upgrade` ↔ `dist-upgrade`), so anything the CLI can
do (except `bootstrap`/`teardown`/`deploy-agent`/`facts`/`version`,
which are intentionally excluded — see below), a playbook task can do
as one step in a sequence. The `reboot` task's fields mirror the CLI
command: `delay`, `wait`, `wait_timeout` in YAML.

- `dist_upgrade` (`update_cache:`, default `true`) runs
  `apt-get dist-upgrade` on the agent, preceded by `apt-get update`
  unless `update_cache: false`. Existing config files are kept
  (`--force-confdef`/`--force-confold`) rather than stalling on a
  conffile prompt. In Scala: `Task.DistUpgrade(updateCache = true)`.
  Follow it with `autoremove` to clear packages the upgrade orphaned.

- `write_file` (`content:`, `dest:`, `owner:`, `group:`, `mode:`)
  writes a literal string straight to a file on the agent — no source
  file has to exist on the orchestrator's own disk first, unlike
  `copy`. `content` is rendered through Mustache first if it contains
  `{{...}}`, same as `set_fact`/`debug`. Reuses the same underlying
  file-transfer RPC `copy` does; it's the task-level equivalent of the
  `cat > file <<EOF ... EOF` heredoc pattern most `run_command` scripts
  in `manifests/` reach for today — useful when the content is a
  short, already-in-hand string (a rendered config block, say) rather
  than something that belongs in its own template file on disk.

- `run_command` runs an arbitrary command on the agent (`command:` as
  a YAML list, `timeout:` in seconds), streaming stdout/stderr and
  reporting the real exit code — no shell interpretation (pipes,
  redirects) unless the command list itself is `["sh", "-c", "..."]`.
  A command still running at its timeout is stopped and fails with
  `Timed out after 300s (exit=124 success=false)` and `the command timed out
  after 300s`, not a bare exit code.
  `register:` (a name) stores the command's output (stdout and stderr
  lines, joined, trailing whitespace removed) as that fact on the node once
  the command has succeeded; later tasks read it as `{{{name}}}` on the same
  node and any later stage reads it as `{{{nodes.<node>.name}}}`. Use triple
  braces: plain `{{ }}` HTML-escapes `=`, quotes and `<`. In Scala:
  `Task.RunCommand(cmd, timeoutSeconds = 60, register = "name")`. Nodes of
  one stage run in parallel, so another node's value is only reliable from a
  later stage. `manifests/galera_cold_start.scala` is the example.
- `set_fact` (`key:`, `value:`) stores a value for the rest of that
  node's run. `value` is rendered through Mustache first if it
  contains `{{...}}`, so a later task can build on an earlier
  `set_fact` or on a real fact.
- `debug` (`message:`) prints a Mustache-rendered message — for
  inspecting one specific value.
- `dump_facts` (no fields — write it as `dump_facts: {}`) pretty-prints
  the entire var tree available to that node's templates: its own
  `facts.*`, and every targeted node's merged `nodes.<name>.*` entry.
  The most direct way to check why a `{{...}}` reference isn't
  resolving as expected.

**`copy` templating:** if `src` ends in `.mustache`, it is rendered via
[Mustache](https://mustache.github.io/) before being pushed, using the
task's own `vars:` map merged with facts gathered for that node
(`facts.hostname`, `facts.os_id`, `facts.os_version`,
`facts.architecture`, the same names `when:` uses). The same holds in a cluster playbook (before 0.1.210 its `copy` sent a `.mustache` source unrendered),
but not for the `copy` command, which sends the file as it is. Non-`.mustache` sources are pushed verbatim. The idempotent
pre-check (content hash) runs against the *rendered* output, so
re-applying an unchanged playbook is a no-op even if the template
source itself changed in a way that doesn't affect the rendered
result.

**`when:` conditions** are simple `key == "value"` / `key != "value"`
checks, not a general expression language. The key is looked up in the
same variables as a template's `{{...}}` (see [Cross-node data and
vars](#cross-node-data-and-vars)), as the task is about to run:

| Key | Value |
|---|---|
| a name, e.g. `role`, `needs_reboot` | this node's `set_fact` of that name, else its inventory or group var |
| `facts.hostname`, `facts.os_id`, `facts.os_version`, `facts.architecture` | gathered from this node (see [Fact gathering](#fact-gathering)) |
| `nodes.<node>.<field>`, e.g. `nodes.tst2.os_id`, `nodes.tst2.ip_eth0` | any node's gathered facts (`hostname`, `os_id`, `os_version`, `architecture`, `ip_<interface>`, `ip_secondary`), inventory and group vars, and set facts |
| `os_id`, `os_version`, `arch`, `hostname` | the older names, the same as `facts.*` (unless a var of that name exists) |

```yaml
- name: join the mon quorum
  when: nodes.tst2.os_id == "ubuntu"      # another node's fact
  run_command: { command: [sh, -c, "..."] }
```

A key with no value (no such var, a node whose facts could not be
gathered, a list) makes the condition false, `==` and `!=` alike, and
the skip line says so: `skipped (condition not met: nodes.tst9.os_id
has no value)`. (Before 0.1.210, `!=` on an unknown key was true, and
only `os_id`, `os_version`, `arch`, `hostname` and set facts could be
used.) In the Scala DSL, `.when("nodes.tst2.os_id" === "ubuntu")`
works the same. `manifests/when_test.yaml` shows each kind of key on
tst0 and tst1, with debug tasks only.

**Failure behavior:** if a task fails, that node's remaining tasks are
skipped, but other nodes' playbooks continue independently — one
node's failure doesn't block or slow down the rest of the fleet.
Confirmed in practice: `apt-get`/`dpkg` lock contention (see below)
produces exactly this behavior — one node's `remove`/`autoremove` task
failing with exit 100 does not affect other nodes' progress.

#### Handlers

A handler is a task that runs only when another task changed something, such as restarting a service after its
configuration file was rewritten:

```yaml
name: web
nodes: [tst0, tst1]
tasks:
  - name: push nginx.conf
    copy:
      src: files/nginx.conf
      dest: /etc/nginx/nginx.conf
    notify: restart nginx          # one name, or a list: [restart nginx, reload haproxy]
handlers:
  - name: restart nginx
    run_command:
      command: [systemctl, restart, nginx]
```

On each node, the handlers that a changed task notified run after that node's tasks, each once however many tasks
notified it, in the order of `handlers:`. They are shown and logged as `restart nginx (handler)`, and the task that
notified prints `[tst0] push nginx.conf: changed; notifies restart nginx`. If one of the node's tasks fails, its
handlers do not run, and a line says which were left (`[tst0] handlers: not run, because a task failed: restart
nginx`); a handler that fails fails the node. A handler is an ordinary task (`when:`, `retries:` and templating work)
but cannot itself notify. A `notify:` with no handler of that name, two handlers with one name, or a handler with
`notify:` stops the playbook before it starts. In a cluster playbook, each stage has its own `handlers:`, run on each
of its nodes after that stage's tasks.

What counts as a change, from what the task reports (the agents send no separate "changed" flag):

| Task | Changed when |
|---|---|
| `copy`, `write_file`, `distribute_file` | the file was written, i.e. it did not already have this content, owner, group and mode; an unchanged file shows `Skipped: unchanged (exit=0 success=true)` |
| `install`, `remove`, `autoremove`, `dist_upgrade` | apt's summary line has a count above 0 (`1 upgraded, 0 newly installed, ...`); for dnf, anything but `Nothing to do.` |
| `set_fact`, `debug`, `dump_facts` | never |
| `run_command`, `reboot`, `network_apply` | always (nothing says otherwise) |

`write_file` now checks the node first, as `copy` always has, and leaves an unchanged file alone. The run log's
`task_end` events have `changed`. With `--resume`, a handler that already ran is skipped like a task, but a
notification from a task that the resumed run skips is not remembered, so a handler it would have run does not run.

In the Scala DSL: `.notifies("restart nginx")` after `.task(...)`, and `.handler("restart nginx")(Task.RunCommand(...))`,
on a playbook or a cluster-playbook stage.

#### Includes

A task entry `- include: <file>` is replaced by the tasks of that file, where the include is:

```yaml
tasks:
  - include: common/base_packages.yaml
  - name: site config
    copy: { src: files/site.conf, dest: /etc/site.conf }
```

The file is either a list of tasks, or a mapping with `tasks:` and, optionally, `handlers:` (added to the
playbook's). Its path is relative to the file that includes it, and it may include others; a file that ends up
including itself is an error (`include cycle: a.yaml -> b.yaml -> a.yaml`), and so is an include entry with any key
but `include:` (put `when:` and the rest on the included tasks). Includes work in a playbook's `tasks:` and in a
cluster-playbook stage's. They are expanded when the playbook is read, so a run (and its output, run log and
checkpoint) sees only the tasks. In the Scala DSL, tasks are ordinary values: build a `List[NamedTask]` once and add
it with `.includeTasks(list)`.

`manifests/handlers_test.yaml` (with `handlers_test_common.yaml`) tries both on tst0 and tst1, touching only `/tmp`
and the `tree` package; its header says what each run should show. `manifests/handlers_demo.scala` is the same in the
Scala DSL (with its own files in `/tmp`, so the two do not undo each other's change).

#### Retrying a task

A task can be tried again when it fails, before its node gives up:

```yaml
- name: install ceph packages
  retries: 3          # up to 3 more attempts (default 0: none)
  retry_delay: 10     # seconds before the first retry (default 5)
  install:
    packages: [cephadm]
```

The pause doubles after each failed attempt (10, 20, 40 s here), up to 5 minutes. Every failure is retried, whether
the remote command reported failure or the node could not be reached, so it is for tasks that are safe to run again
(installing a package, writing a file, a command that checks before it changes). `when:` is decided once, before the
first attempt. Each failed attempt but the last prints `[node] task: attempt 1 failed (...); retry 1 of 3 in 10s` and
writes a `task_retry` event (`attempt`, `error`, `delay_s`) to the run log; the task's `task_end` is that of the last
attempt. In the Scala DSL, `.retry(3, delaySeconds = 10)` after `.task(...)` does the same for that task, in a playbook
or a cluster playbook stage. The commands that change a node take `--retries` and `--retry-delay` ([CLI
reference](#cli-reference)).

**Facts-unavailable behavior:** if fact-gathering fails for a node
(agent unreachable, etc.), its `facts.*` (and `nodes.<it>.os_id` and the
rest) have no value, so a `when:` on them is false and the task is
skipped, with `has no value` in the skip line, rather than the whole
playbook aborting; a `when:` on a set fact or an inventory var is still
decided, and tasks with no condition run normally.

**`apt`/`dpkg` lock contention:** every `apt-get`/`dpkg` invocation on
the agent passes `-o DPkg::Lock::Timeout=600`, so a task that hits the
lock (background unattended-upgrades, another concurrent Orphera task,
etc.) waits up to 10 minutes and retries automatically rather than
failing immediately with exit 100. This was added after hitting the
failure directly in practice. For other transient failures, see
[Retrying a task](#retrying-a-task).

### Scala DSL front-end

As an alternative to YAML, a playbook can be written directly in
Scala and compiled as part of the `orchestrator` build:

```scala
// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import orphera.orchestrator.PlaybookDsl.*

object WebBaseline extends OrpheraPlaybook:

  val playbook: Playbook =
    PlaybookDsl.playbook("web-baseline", "tst0", "tst1", "tst2")
      .task("install curl")(Task.Install(packages = List("curl"), updateCache = true))
      .task("push motd")(
        Task.Copy(src = "files/motd", dest = "/etc/motd", owner = "root", group = "root", mode = 420)
      )
      .task("remove telnet if present")(Task.Remove(packages = List("telnet"), purge = true))
      .when("os_id" === "ubuntu")
      .build
```

Every DSL playbook compiled into the orchestrator needs an entry in
`PlaybookRegistry.scala`'s `all` map (`"web-baseline" ->
WebBaseline.playbook`) to be reachable by name. `RegistryCheck` (in
`make test`) finds every `object` in the orchestrator that extends
`OrpheraPlaybook` and fails, naming the line to add, if one is missing
or registered under a name other than its own. (It cannot be a compile
error: Scala cannot list a trait's objects at compile time, and the
`manifests/*.scala` scripts, which are not registered but run by path,
extend the same trait.)

Run a registered DSL playbook the same way as a YAML one, by name
instead of file path:

```bash
orphera playbook web-baseline
```

Or, since `extends OrpheraPlaybook` makes it a real, independent
`IOApp`, run it directly — bypassing the CLI and registry entirely:

```bash
sbt "orchestrator/runMain orphera.orchestrator.WebBaseline"
```

`.task(name)(task)` and `.when(condition)` (attaching a condition to
the immediately preceding task) are the only two builder methods —
this is a plain, chainable builder, not a monadic/for-comprehension
structure. `===`/`=!=` (used in `.when(...)`) are extension methods
defined in `PlaybookDsl` and need `import orphera.orchestrator.PlaybookDsl.*`
in scope to resolve — a real, easy-to-hit compile error
(`value === is not a member of String`) if that import is missing.

### Run-time-compiled Scala scripts

A third front-end: `orphera playbook somefile.scala` compiles a
**standalone** `.scala` file at command time and runs it, without
needing it registered anywhere or built into the `orchestrator` jar
first. This is handled by a separate `scripting` sbt module
(`scripting/src/main/scala/orphera/scripting/Main.scala`), which
depends on `orchestrator` and bundles the Scala 3 compiler; `orphera`
shells out to `scripting`'s own assembled jar, which compiles the
script against the already-built `orchestrator-assembly` jar. This
keeps `scala3-compiler` entirely out of `orchestrator`'s own
runtime/jar — `orchestrator` has no dependency on `scripting`, only
the reverse.

```scala
import orphera.orchestrator.*
import orphera.orchestrator.PlaybookDsl.*

object arithmetic_demo extends OrpheraPlaybook:

  private val basePort = 9000
  private val replicas = 3
  private val targetPort = basePort + replicas * 10

  val playbook: Playbook =
    PlaybookDsl
      .playbook("arithmetic-demo", "tst0")
      .task("show computed port")(Task.Debug(s"computed target_port = $targetPort"))
      .build
```

```bash
sbt orchestrator/assembly
sbt scripting/assembly
orphera playbook manifests/arithmetic_demo.scala
```

Two hard requirements, both real, both hit in practice:

- **The object name must exactly match the script's filename** —
  `arithmetic_demo.scala` must define `object arithmetic_demo`.
- **The script must live outside every sbt module's source tree, and
  outside the repo root itself.** A loose `.scala` file at the repo
  root gets silently picked up by sbt's own default build as part of
  its own source set — `sbt test`/`sbt compile` will then fail trying
  to compile it there, with no `orphera.orchestrator.*` on that
  classpath, and no connection to the actual `orphera playbook`
  command at all. `manifests/` is the established place for these
  scripts, alongside the `.yaml` playbooks already kept there.

Ordinary Scala arithmetic/computation works directly (`basePort +
replicas * 10` above is genuine, not templated) — but only using
values known when the script's `object` initializes (literals,
environment variables). It cannot incorporate a value gathered from a
live agent (a `Fact`, or another task's `set_fact` result), since
that data only exists later, inside `PlaybookRunner.run`, after the
script's `Playbook` value has already been built.

**Native Scala or `.when(...)`.** Decide by when the value is known:

- **Known before the run** (the inventory, config files, environment
  variables, anything computed from them): use ordinary Scala, such as
  `if`, `match`, `filter`, or building a different task list. The
  compiler checks it, and the playbook says plainly which tasks each
  node gets. Prefer this whenever the value allows it.
- **Known only during the run** (a gathered fact such as
  `facts.os_id` or `nodes.tst2.ip_eth0`, or a value an earlier task
  set with `set_fact`, often from a command's output): use
  `.when("key" === "value")`, since the decision has to be made after
  the playbook was built. It takes the same keys as YAML's `when:`
  (see `when:` conditions above). An example is a reboot that depends on
  what an earlier task finds on the node: it sets `lustre_reboot`, and
  `.when("lustre_reboot" === "yes")` decides whether the reboot runs.

```scala
// Known before the run: plain Scala.
val webNodes = Inventory.all.filter(_.vars.get("role").contains("web")).map(_.name)
val builder = PlaybookDsl.playbook("web", webNodes*)
val withTls = if sys.env.contains("WEB_TLS") then builder.task("tls")(tlsTask) else builder

// Known only during the run: .when.
withTls
  .task("check the kernel")(Task.RunCommand(List("sh", "-c", "..."), register = "needs_reboot"))
  .task("reboot")(Task.Reboot(waitForReturn = true))
  .when("needs_reboot" === "yes")
```

A script (next) lets a run-time value be used with ordinary `if` and
`match` too, with no `.when`.

### Scripts: `OrpheraScript`

A Scala playbook can also be a script in plain Cats Effect `IO`, where
each step on a node returns its result, so a value found during the run
is used directly (the design, and why: `docs/SCRIPT-DSL-DESIGN.md`):

```scala
import cats.effect.IO
import orphera.orchestrator.*

object lustre_boot extends OrpheraScript:
  def script(using orphera: Orphera): IO[Unit] =
    val nodes = orphera.nodes("tst40", "tst41", "tst42")
    for
      _ <- nodes.each(_.sh("default to the Lustre kernel", bootKernelScript, timeout = 300))
      _ <- nodes.each { node =>
        node.query("is a reboot needed", needsRebootScript).flatMap { answer =>
          if answer.stdout.trim == "yes" then node.reboot("reboot into the Lustre kernel", waitTimeout = 600).void
          else IO.unit
        }
      }
    yield ()
```

It runs like any Scala playbook, `orphera playbook manifests/lustre_boot.scala`
(`--resume` and `--config` as for the others), and each step goes through the
same task executor as a playbook task: the same output (`[tst0] step: ...`),
run log (`log-summary lustre_boot`), retries and change detection.

| | |
|---|---|
| `orphera.node("tst0")`, `nodes(...)`, `group("lustre")` | nodes of the inventory; an unknown name fails the script |
| `node.sh(name, script)`, `node.run(name, command)` | run a shell script (`sh -c`) or a command list; a non-zero exit fails the step |
| `node.query(name, script or command)` | a command that only reads: never checkpointed, so it runs again on `--resume`; a non-zero exit is its `exitCode`, not a failure |
| `node.install`, `remove`, `copy`, `writeFile`, `reboot`, `networkApply` | as the tasks of the same names; modes as octal strings (`"0644"`); a `.mustache` `copy` is rendered with its `vars` and the node's facts |
| `node.facts` | the node's gathered facts, gathered once per run |
| `nodes.each(f)` | `f` on every node in parallel, returning their results in order; a barrier, as a stage is. If any node failed, it fails after all have finished, naming them, and the script stops |
| `orphera.secret(value)` | masks the value in output and logs; `reveal` gives it where needed |
| `orphera.waitUntil(name, timeout, every)(check)` | polls an `IO[Boolean]` until true, or fails saying what the last attempt was |

Each step returns a `StepResult`: `changed`, `exitCode`, `output` (lines)
and `stdout` (joined). A failed step raises, so the rest of that node's
`for` does not run. A handler is plain code:
`IO.whenA(result.changed)(node.sh("restart nginx", ...).void)`.

Two rules come with `--resume`. A change step already done is skipped and
returns `skipped = true` with no output, so **read values with `query`**,
which always runs. And a change step's name must be unique on a node within
a run, since it is how the checkpoint knows what was done: in a loop, put
the item in the name (`s"zap $disk"`); a repeated name fails at once.
`{{...}}` in a step's strings is sent as typed: use Scala interpolation.

A short primer for the Cats Effect involved: a step is an `IO`, a
description of work that runs only when the script runs. `for ... yield ()`
runs steps one after another, each `x <- step` giving the step's result to
what follows; `flatMap` does the same for one step; `IO.unit` is a step
that does nothing (the `else` of an `if`); `.void` drops a result;
`traverse_` runs a step for each item of a list, in turn; `parTraverse`, in
parallel.

`manifests/script_demo.scala` tries it on tst0 and tst1 (only `/tmp` and
the `tree` package). `manifests/lustre_cluster_script.scala` is
the Lustre build as a script: the reboot decision is a query and an
`if`, and each node's `cluster_ip` and `lustre_targets` are read from
`inventory.yaml` in Scala and checked before anything runs. The fluent DSL stays for playbooks whose steps do not
depend on what is found: a script's later steps are known only by running
it, and there is no check mode for scripts yet.

### Declarative apply: `OrpheraApply`

A third way to change nodes, beside playbooks (steps in order) and scripts (steps chosen by results): a
**description** of how a node should be, as resources. Orphera reads each resource on the node, compares it
with what is wanted, and changes only what differs, so a second run changes nothing and says so. `--check`
reads and compares only, and shows what would change, with a diff for files. `--check` on a `.scala` playbook or cluster playbook
changes nothing either: each task that would change a node prints `would ...` instead. Design:
[docs/APPLY-DESIGN.md](docs/APPLY-DESIGN.md). A walk-through of one description, `kolla_cache.scala`:
[docs/TUTORIAL-APPLY-KOLLA-CACHE.md](docs/TUTORIAL-APPLY-KOLLA-CACHE.md).

A plan for a library of public apply modules (not built): [docs/MODULES-PLAN.md](docs/MODULES-PLAN.md).

```scala
object chrony extends OrpheraApply:
  import Resources.*
  override def nodes = List("tst8")
  def describe(node: Node) =
    val restart = command("restart chronyd", "systemctl restart chronyd", onChangeOnly = true)
    List(file("/etc/chrony.conf", chronyConf, mode = "0644").notifies(restart), restart)
```

    orphera apply manifests/chrony.scala --check          # what would change, nothing changed
    orphera apply manifests/chrony.scala --nodes tst8     # apply (default: the description's nodes)

```
[tst8] apply chrony: file[/etc/chrony.conf]       would change: content
[tst8] apply chrony:   --- /etc/chrony.conf (now)
[tst8] apply chrony:   +++ /etc/chrony.conf (wanted)
[tst8] apply chrony:   -pool 2.rocky.pool.ntp.org iburst
[tst8] apply chrony:   +server ntp.ljalbinson.com iburst
[tst8] apply chrony: command[restart chronyd]   would run (notified by file[/etc/chrony.conf])
[tst8] apply chrony: 2 to change, 0 unchanged (check: nothing changed)
```

Resources (`import Resources.*`), each named by kind and path or label (`file[/etc/chrony.conf]`):

| Function | Wanted state |
|---|---|
| `file(path, content, mode, owner, group)` | the content, and the mode, owner and group if given |
| `secretFile(path, secret, ...)` | the same, never shown in a plan or diff |
| `fileFrom(path, source, vars, ...)` | the content of a local file; a `.mustache` one rendered with `vars` and the node's facts and vars |
| `fileCopy(path, from, mode, owner, group)` | the content of another file on the same node (a certificate, a key, a kubeconfig): the agent copies the bytes and nothing is sent to the orchestrator; unchanged when the hashes match; fails if `from` is not there, so order the step that makes it first (`after`). Needs agent 0.1.222; one that predates it gets a `cp` script |
| `fileTemplate(path, template, vars, mode, owner, group)` | text with `{{...}}` in it, rendered on the node with its facts and vars (`{{cluster_ip}}`, `{{nodes.tst4.cluster_ip}}`, and `{{default_interface}}`, the interface of its default route) when the plan reaches the file; unchanged when the rendered text matches. Pair it with `service(...)` and `.notifies(unit)` to restart on change |
| `directory(path, mode, owner, group)` | a directory |
| `symlink(path, target)` | a symbolic link |
| `absentFile`, `absentDirectory`, `absentSymlink` | removed; `absentDirectory(path)` only if empty, `absentDirectory(path, recursive = true)` with everything in it (never across a symbolic link or a mount, and the path must be absolute, clean and at least two levels deep: `/srv/x` yes, `/srv` no) |
| `pkg(name, version, updateCache)`, `absentPkg(name)` | a package installed (apt or dnf, whichever the node has), at `version` if given (`"2.0"` matches `2.0-1.el9`); `updateCache` runs `apt-get update` before installing |
| `service(unit, enabled, running)` | a systemd unit enabled and running (each `Some(true)`, `Some(false)`, or `None` to leave it); a resource that notifies it restarts it once, unless this run starts it anyway |
| `user(name, uid, group, groups, home, shell, system)`, `absentUser(name)` | a local user; `groups` are added to, never taken from; removing one leaves its home |
| `group(name, gid, system)`, `absentGroup(name)` | a local group |
| `sysctl(key, value, persist = true)` | a kernel parameter, set now (`sysctl -w`) and kept in `/etc/sysctl.d/60-orphera-<key>.conf`; a key the node does not have fails (load its module first) |
| `kernelModule(name, persist = true)` | a module loaded now (`modprobe`) and listed in `/etc/modules-load.d/orphera-<name>.conf` |
| `lineInFile(path, line, matching = "")`, `absentLine(path, line, matching = "")` | one line in a text file: the first line `matching` (an awk regular expression) matches is replaced by `line` and other matches dropped, else `line` is appended; the file is created if missing; the absent form removes lines equal to `line` or matching |
| `authorizedKey(user, key)`, `absentAuthorizedKey(user, key)` | a public key in the user's `~/.ssh/authorized_keys`, found by type and key (the comment may differ) |
| `mount(path, device, fstype, options = "defaults", mounted = Some(true))`, `absentMount(path)` | an `/etc/fstab` entry and whether it is mounted (`None`: leave that alone); the absent form unmounts and removes the entry, and leaves the directory |
| `command(label, run, onlyIf / unless / creates, onChangeOnly)` | a shell command, run when its guard says it is needed or, with `onChangeOnly`, when a resource that notifies it changed; one with neither is refused, since it would run every time |
| `command(..., secrets = Some(SecretCapture.Fields(List("bao/root-token" -> "/root_token"))))` | the same command, whose output is kept as secrets instead of being shown: `Whole(name)` keeps all of it, `Fields` reads JSON pointers. A plan shows the secret names only; the command is not run when one of them is already stored (`replaceSecrets = true` allows it) |

**Templates in file content.** `file(path, content)` writes its text as it is, so `{{...}}` and `$` in it
reach the node untouched. `fileTemplate(path, template, vars, mode, owner, group)` renders the text first, on
the node, with that node's facts and vars and the extra `vars`; `fileFrom(path, "x.mustache", vars)` does the
same for a local template file. The text is compared after rendering, so a second run is `unchanged`. A template
is Mustache (`{{name}}`, `{{nodes.tst4.cluster_ip}}`); a name that is not known renders as empty text, so check
the file once. `{{x}}` escapes HTML characters in the value (`&`, `<`, `>`, `"`, `'`, `=`); use `{{{x}}}` for
a value that has them, a password or a URL with `&` for one.

| Placeholder | Value |
|---|---|
| `{{cluster_ip}}`, any other inventory or group var | this node's own |
| `{{nodes.<name>.cluster_ip}}` (also `hostname`, `os_id`, and the node's other vars) | another node's |
| `{{facts.hostname}}`, `{{facts.os_id}}`, `{{facts.os_version}}`, `{{facts.architecture}}` | this node's gathered facts |
| `{{default_interface}}` | the interface of this node's default route (`ip -4 route show default`), read from the node only when the text mentions it; a node with no default route fails the step |
| a key of `vars` | its value, over the others |

Scala's own `$name` interpolation is a second, earlier step: it fills in what is the same on every node or
known when the manifest is read (a priority, a VIP, a list of peers built in a loop), and `{{...}}` is left
for the node. This keepalived configuration, one plan per node, uses both:

```scala
private def keepalivedPlan(host: String): ApplyPlan =
  import Resources.*
  val (priority, state) = priorityAndState(host)               // differs per host: Scala
  val peerLines =
    peers(host).map(p => s"        {{nodes.$p.cluster_ip}}").mkString("\n")
  val cfg = fileTemplate(
    "/etc/keepalived/keepalived.conf",
    s"""vrrp_instance K8S_API_VIP {
       |    state $state
       |    interface {{default_interface}}                      // read from the node
       |    priority $priority
       |    unicast_src_ip {{cluster_ip}}                        // this node's own address
       |    unicast_peer {
       |$peerLines                                              // the other nodes' addresses
       |    }
       |    virtual_ipaddress {
       |        $vip/24
       |    }
       |}
       |""".stripMargin,
    mode = "0644"
  )
  val unit = service("keepalived")
  ApplyPlan.orFail(s"k8s-keepalived-$host", List(cfg.notifies(unit), unit))
```

On tst30 that renders `interface <its default-route interface>`, `unicast_src_ip 10.10.3.30` and the
addresses of tst31 and tst32 under `unicast_peer`. The last line of the plan is what makes it a description
and not a script: the service restarts only when the file changed, so a repeat run restarts nothing. Used in
`manifests/k8s_api_vip.scala`, `mariadb_haproxy_keepalived.scala` and the `prometheus.yml` steps of
`observability_stack.scala`. In a YAML description, use `source: x.mustache` with `vars:`; inline `content:`
is not rendered. A secret in a template (a password) is in the rendered text, so register it with
`Secrets.register` so that output masks it, or use `secretFile` where the file has no placeholders.

- **Order:** as listed, except that `r.after(other)` puts `r` after `other` wherever it stands, a command or
  service comes after everything that notifies it (`r.notifies(command)`), a user after the groups it names,
  and a file or directory after the user and group that own it, when those are described.
- **Read again after a change:** once something has changed on a node, each later resource is read again just
  before its turn, so a unit that a package installed, or a user that a file is chowned to, is seen. In
  `--check` nothing changes, so a unit that does not exist yet is reported as such rather than failed.
- **Checked before anything runs:** a name used twice, a relative path, a bad mode, a bad package, unit,
  user or group name, an unknown reference, a notification of anything but a service or an `onChangeOnly`
  command, a cycle.
- **Failures:** what comes after or is notified by a failed resource is skipped, the rest still runs, and
  the node fails at the end (`--stop-on-failure` stops at the first). There is no checkpoint: running it
  again does only what is still different.
- **Output:** with one node, each resource's line is printed as it finishes; with several, applied in
  parallel, each node's lines are printed together when that node finishes, and a last line totals them
  (`All 20 nodes: 10 changed, 10 unchanged`, with the failed nodes named).
- **Elsewhere:** `node.apply(plan)` in a script returns an `ApplyReport` (`report.changed("file[/etc/x]")`),
  and `Task.Apply(plan)` is a task in a playbook. Reading a node is one shell command per node.
- **YAML:** `orphera apply <file.yaml>` takes the same resources without Scala, for descriptions that need
  no code (`manifests/apply_demo.yaml`):

  ```yaml
  name: chrony
  nodes: [tst8]
  resources:
    - package: chrony
    - file: /etc/chrony.conf
      source: files/chrony.conf.mustache   # or content: |, with vars: {...} for a template
      mode: "0644"
      notify: ["service[chronyd]"]
    - service: chronyd                     # enabled and running: true (default), false or any
  ```

  Each resource has one kind key (`file`, `directory`, `symlink`, `package`, `service`, `user`, `group`,
  `command`) whose value names it, the options of the Scala function in snake case (`update_cache`,
  `only_if`, `on_change_only`), `state: absent` to remove, and `requires` / `notify` with resource ids.
  Quote modes (`"0644"`; unquoted, YAML may read a number) and ids in `[...]` lists (`["file[/etc/x]"]`).
  An unknown option is an error. A `source` path is relative to the directory orphera runs in. Secret
  content needs Scala (`secretFile`).

`manifests/apt_cache_clients.scala` and `rpm_cache_clients.scala` are descriptions (they replaced two
cluster playbooks of the same names, which wrote the same files, so on nodes those set up `--check`
reports every resource unchanged): `orphera apply apt_cache_clients.scala`.

## Cross-node coordination and staged playbooks

A flat `playbook` treats every target node as fully independent — no
node can see another's data, and there's no ordering between nodes.
`cluster-playbook <file.yaml>` is a second, staged execution model
for when that's not enough — e.g. mon hosts needing each other's IP
addresses to render a shared config file, or a dependent service that
must not start installing until an earlier tier is confirmed healthy.

```yaml
name: mini-cluster

stages:
  - name: primary
    nodes: [tst0]
    tasks:
      - name: write readiness sentinel
        copy:
          src: files/ready-sentinel.txt
          dest: /tmp/orphera-ready
          owner: root
          group: root
          mode: "0644"

  - name: secondaries
    nodes: [tst1, tst4, tst5]
    wait_for:
      on_node: tst0
      sentinel_path: /tmp/orphera-ready
      expected_sha256: "<sha256 of files/ready-sentinel.txt>"
      timeout: 60
    tasks:
      - name: install curl
        install:
          packages: [curl]
```

```bash
orphera cluster-playbook manifests/mini-cluster.yaml
```

`cluster-playbook` also accepts more than one file, run in the order
given:

```bash
orphera cluster-playbook manifests/etcd_teardown.scala manifests/etcd_cluster.scala
```

This runs the whole sequence in one invocation rather than one command
per file — useful for a fixed sequence you find yourself typing
repeatedly (tear down, then rebuild; or rebuild, then a follow-up
exercise). It stops at the first playbook that fails, the same way a
single playbook stops at its first failed stage; playbooks before the
failure are unaffected, and `--resume` (if given) applies independently
to each one via its own checkpoint file, not to the sequence as a whole.

**Stages run strictly in order.** Nodes *within* one stage run fully
in parallel with each other, same as a flat playbook — but the next
stage does not start until every node in the current stage has
finished its tasks successfully *and* the stage's optional `wait_for`
health check (if any) has passed. A failed task, or a health check
that times out, aborts every remaining stage; other already-completed
stages are unaffected.

**`wait_for` health checks** come in two forms, both polling one
designated node (`on_node:`) at `poll_interval` seconds until
`timeout`:
- **Sentinel** (`sentinel_path:`, `expected_sha256:`) — waits for a
  remote file's content hash to match, reusing the same idempotent
  hash-check machinery `copy` uses. Simple, cheap, but only ever a
  proxy for real readiness (something else has to actually write that
  file with that exact content).
- **Command** (`command:` as a YAML list) — waits for an arbitrary
  remote command to exit `0`, e.g. `["systemctl", "is-active",
  "--quiet", "nginx"]`. This is a real service-state check, not a
  proxy — use it whenever the target has a meaningful way to report
  its own readiness. The polls are quiet, but if the check times out,
  the last attempt's exit code and the last 10 lines of its output are
  printed (`[stage]   ceph health: exit 1`, `[stage]   | HEALTH_WARN
  ...`), so the log says why it never became healthy; a quorum check
  prints the same for each node that was not healthy.
- **Ssh** (`host:`, `ssh_user:`, optional `ssh_key_path:`/`remote_command:`,
  default `true`) — like Command, but polls over plain SSH instead of
  Orphera's own agent RPC, and against `host` directly rather than an
  `on_node:` looked up in inventory.yaml. The one case for this:
  confirming a brand-new VM (e.g. one `virt-install`ed by a playbook —
  see `manifests/kvm_zfs_vm_provision.scala`) is alive, when by definition
  it can't be running the Orphera agent yet and usually isn't in
  inventory.yaml yet either. Deliberately does not install or start
  the agent itself; that stays a separate, explicit `orphera bootstrap`
  step afterward. Deliberately does **not** pin or persist the remote
  host key (`UserKnownHostsFile=/dev/null`) — this check exists only
  for a VM expected to be destroyed and recreated at the same address
  across runs, and cloud-init regenerates a fresh host key on every
  boot; pinning it would make every run after the first fail with
  "REMOTE HOST IDENTIFICATION HAS CHANGED" instead of actually probing
  liveness. A failed poll's real ssh output (host-key/auth/connection
  errors, not just "not ready yet") is printed, not swallowed.

Only single-node `Sentinel`/`Command`/`Ssh` checks probe one designated node.
`HealthCheck.Quorum` (`nodes`, `command`, `requiredCount`) is a genuine
quorum-of-N gate — polls every listed node each round and proceeds
once the healthy count reaches the threshold, without waiting on
stragglers. Used in practice to bring up a real 3-node Ceph mon
cluster — see [Example: a real Ceph cluster deployment](#example-a-real-ceph-cluster-deployment).

## Cross-node data and vars

Every playbook task (in both the flat and staged/cluster runners) has
access to a `nodes.<node-name>.*` namespace in its templates and
`set_fact` values, covering **every node targeted by that run** — not
just the node the task happens to be executing on. This is what lets
one node's config template embed another node's address.

For a given node, `nodes.<that-node>.*` is the merge of four sources,
in this precedence order (each layer overrides the one before it on a
key collision):

1. **Group vars** — from every `Group` (declared in `inventory.yaml`)
   the node is a member of, merged in group-declaration order.
2. **The node's own inventory vars** — its `vars:` block in
   `inventory.yaml`. Always wins over a group default of the same key.
3. **Gathered facts** — `hostname`, `os_id`, `os_version`,
   `architecture`, and network-interface IPs (`ip_<interface-name>`
   for each interface by name, plus a best-effort `ip_secondary` —
   whichever non-loopback interface enumerates second, which is
   convenient for a quick look but not guaranteed stable; prefer
   `ip_<name>` for anything you're actually building config around).
4. **`set_fact` values** — set by a task that already ran on that
   node in this run. Always wins over a same-named fact or inventory
   var.

A node's own facts are additionally available unqualified, as
`facts.hostname` etc. (not `nodes.<own-name>.hostname`) — both forms
work for a node referencing itself; only `nodes.<name>.*` works for
referencing a *different* node.

**Cross-node `set_fact` reads are only reliable across a stage
boundary.** Within one stage, nodes run in parallel with no ordering
guarantee — if node B's template reads `nodes.A.some_key` while A's
`set_fact` task hasn't run yet, the key is simply absent (the
containing Mustache section renders as skipped, same graceful
degradation as a node whose facts failed to gather). Put the setter
in an earlier *stage* and the reader in a later one to get a real
ordering guarantee.

## Network config safety

`network-apply` exists because a bad `.network` file can permanently
sever the connection you're managing a host over. The design:

1. The agent keeps a *known-good* snapshot of the network config
   (`/etc/systemd/network/*.{network,netdev,link}`, or on NetworkManager
   hosts `/etc/NetworkManager/system-connections/*.nmconnection`). It is
   taken the first time the agent starts, before anything is pushed, and
   refreshed after every confirmed apply. (Files are pushed with `copy` /
   `write-file` *before* `network-apply`, so a backup taken at apply time
   would already contain the change.)
2. Agent reloads (`networkctl reload`, or `nmcli connection reload` + `up`)
   and arms a rollback timer, entirely locally — it does not depend on the
   orchestrator being reachable to trigger the rollback.
3. Orchestrator waits briefly, probes connectivity itself, and only
   sends an explicit confirm if the probe succeeds; the agent then makes
   the applied config the new known-good snapshot.
4. If confirm never arrives (because the reload broke connectivity),
   the agent's own timer restores the known-good snapshot and reloads again.

This protects against **immediate, detectable** breakage on **this**
host. It does not protect against config that's valid and confirms
successfully but causes problems elsewhere (a different host's
routing, an issue that only appears later) — test on non-critical
hosts first.

## Fact gathering

`facts [--nodes ...]` retrieves basic host facts via a unary RPC:
hostname, OS id/version, kernel version, architecture, CPU count,
memory total, disk mounts (with total/available space), and network
interfaces (name, IP addresses, MAC).

```bash
sbt "orchestrator/run facts --nodes web1"
```

Facts are always read live from the agent — there is no caching or
TTL on the agent side. `playbook` runs gather facts once per node,
at the start of that node's task sequence, and reuse the result for
every `when:` check in that sequence; they are not re-fetched per
task, and are not persisted anywhere beyond the single orchestrator
invocation that gathered them.

## File retrieval

`fetch <remote-path> [--out ./dir] [--nodes ...]` pulls a file back
from one or more agents, writing `<node-name>-<filename>` into the
output directory (default: current directory) per node, so fetching
the same path from multiple nodes doesn't collide.

```bash
sbt "orchestrator/run fetch /etc/nginx/nginx.conf --out /tmp/fetched --nodes web1,web2"
```

There is currently no path restriction on either `fetch` or `copy` —
an authenticated orchestrator can read or write any path the agent's
root user can reach. See [Known gaps](#known-gaps--not-yet-built).

## Restartability

`playbook`/`cluster-playbook` both accept `--resume`, which skips any
task already recorded as completed by a previous run of that same
playbook, instead of replaying it. This exists because many tasks are
**not** safely re-runnable once partially applied — `ceph orch daemon
add osd host:/dev/sdb`, for instance, fails on a second attempt because
the device already carries an OSD's LVM signature by then. Without
`--resume`, a staged rollout that fails 4 hosts into a 5-host stage has
no safe way to continue except a full teardown and restart.

State is a local JSON file on the control host
(`.orphera-state/<kind>-<playbook-name>.json`, gitignored), tracking
completion per `(node, task name)` pair, written atomically after every
task. An ordinary run (no `--resume`) always starts fresh and
overwrites this file — existing behavior is unchanged unless you pass
the flag. `--resume` loads the previous run's completions and skips
anything already marked done, printing `skipped (already completed in
a previous run — resuming)` in its place.

```bash
orphera cluster-playbook manifests/cephadm_add_osds.scala   # fails partway through
orphera cluster-playbook manifests/cephadm_add_osds.scala --resume   # picks up where it left off
```

**Known limitations:**
- A task is identified only by `(node name, task name)` — renaming,
  reordering, or duplicating a task name between runs will confuse
  resumption (the same fragility Ansible's `--start-at-task` has).
- State lives on the control host, not the target agent — resume only
  works from the same host and working directory that produced the
  checkpoint file.

**Verified, not just compiled:** `manifests/test_restartability.sh`
(flat `playbook`, `--resume` as a CLI flag) and
`manifests/test_restartability_cluster.sh` (staged `cluster-playbook`,
run as a `.scala` script — the actual path `cephadm_add_osds.scala`
uses — exercising `ORPHERA_RESUME` via the real subprocess mechanism
rather than assuming it from the flat-playbook test alone) both force a
genuine partial failure against real hosts, then assert the checkpoint
file, a second non-`--resume` run's unchanged behavior, and a
`--resume` run's actual skip-and-continue — see either script's header
comment for the exact mechanism.

## Per-VM config files (`--config`)

`playbook`/`cluster-playbook` also accept `--config <path>`, for a
`.scala` script that needs real per-VM sizing/network values instead of
hardcoded Scala vals — the motivating case is
`manifests/kvm_zfs_vm_provision.scala`, which provisions a brand-new KVM VM
and previously had to hardcode memory/cpu/disk/nic values one Scala val
at a time per VM.

`--config` doesn't change what gets compiled or run — same as
`--resume`, it's handed to the running script as an environment
variable (`ORPHERA_CONFIG`), since `OrpheraPlaybook`/
`OrpheraClusterPlaybook` extend `IOApp.Simple`, whose `run: IO[Unit]`
has no access to process args at all. A script reads it with:

```scala
ConfigYaml.fromEnv() match
  case Some(Right(params)) => // --config was given and parsed; params: VmParams
  case Some(Left(err))     => // --config was given but failed to load/parse
  case None                 => // --config wasn't given at all
```

The file itself is **not** an Orphera-invented format — it's the same
shape as the kayobe/kttb-virt-ansible project's own per-VM config files
(`playbooks/config/<hostname>-config.yml` there), a top-level `params:`
block with `hypervisor`, `hostname`, `domainname`, `os`, `disk`,
`memory`, `cpu`, `dns1`/`dns2`, `host_type`, a nested `nic0:` block
(`nic`, `ipaddress`, `gateway`, `bridge`, `netmask`, `cidr`, `table`,
`priority`, `mtu`), and `disks`/`pdisks`/`nics`/`pre_basic_packages`/
`basic_packages` lists — parsed into `VmParams`/`Nic0` case classes by
`ConfigYaml.scala`. Has no effect on a `.yaml` or compiled playbook,
which has no code of its own to read an env var; `orphera` prints a
note rather than silently ignoring the flag in that case.

```bash
orphera cluster-playbook manifests/kvm_zfs_vm_provision.scala --config config/testvm0-config.yml
```

`kvm_zfs_vm_provision.scala` is wired to `ConfigYaml.fromEnv()` end to
end — every sizing/network val (`hypervisorNode`, `vmName`, `baseImage`,
`diskSizeGB`, `memoryMB`, `vcpus`, `nicName`, `nicBridge`, `cpuMode`,
`domainname`, `dns1`/`dns2`, `ipAddress`, `gateway`, `netmask`) reads
from the parsed config when `--config` is given, falling back to
testvm0's own real hardcoded values (from `config/testvm0-config.yaml`)
when it isn't. `pre_basic_packages`/`basic_packages` are not used by provisioning (a VM
with no agent yet can't be told to install anything); `gen_packages.scala`
installs them once the VM has been bootstrapped.

Each `disks:` entry (a size in GB, as a bare number, a string, or a one-key
`- disk: 128` map) becomes a blank `<vm>-dataN.qcow2` attached to the VM; `pdisks`
is ignored with a warning. Every disk gets a fixed QEMU serial (`<vm>-root`,
`<vm>-swap`, `<vm>-dataN`), so inside the guest it appears at the stable path
`/dev/disk/by-id/scsi-0QEMU_QEMU_HARDDISK_<serial>`, which provisioning prints
for use in `inventory.yaml` (`osd_disks`/`zap_disks`). The VM is not marked
**autostart** on the hypervisor unless `ORPHERA_VM_AUTOSTART=1` is set (or
`utils/vmctl.sh autostart add --nodes <vm>` afterwards). After provisioning, run
`orphera bootstrap --forget-host-key` to clear a stale `known_hosts` entry for a
rebuilt host.

There are two provisioning scripts, with identical behaviour apart from storage:
`manifests/kvm_zfs_vm_provision.scala` keeps each VM in its own ZFS filesystem
(`tank/kvm/<hypervisor>/<vm>`, mounted under `/exports/kvm`), and
`manifests/kvm_native_vm_provision.scala` uses a plain directory
(`/var/lib/libvirt/images/orphera/<vm>`, or under `$ORPHERA_VM_DIR_ROOT`) on any
hypervisor, with no ZFS needed. Both take the same `--config` file.

`manifests/kvm_vm_start.scala` takes the same file and starts that VM on its
`hypervisor` (paused is resumed, an undefined domain fails; a domain libvirt
calls running but that is unreachable for ~24 s is hard-reset, since a halted guest
still reports `running`) and waits for SSH; `--config` is mandatory there, with no fallbacks:

```bash
orphera cluster-playbook manifests/kvm_vm_start.scala --config config/tst0.yaml
```

A failed start, resume or reset is tried again after 5 s, up to 3 more times by default;
`ORPHERA_VM_RETRIES=<n>` sets the number (0 turns it off). An undefined domain is not retried.
Before a start it also removes stale Open vSwitch `vnetN` ports (no network device behind them) from the hypervisor's bridges: libvirt leaves them behind after an unclean stop and then fails a start with "vnetN is actually attached to bridge ...".

`utils/vmctl.sh start|stop|reboot --nodes <vm>,...` runs these three playbooks without the playbook path and
`--config`, and prints one line per step instead of the echoed script (`--retries N` for start, `--wait S` and
`--force` for stop and reboot, `--hard` / `--soft` for reboot; the full output of a failed VM is kept in
`/tmp/vmctl.<vm>.log`):

```bash
utils/vmctl.sh start --nodes <vm>
utils/vmctl.sh start --retries 5 --nodes <vm1>,<vm2>,<vm3>
```

`start`, `stop`, `reboot` and `autostart add|remove` also take `--node-groups g1,g2` and `--exclude-nodes a,b`, which
work as they do for the `orphera` commands ([Targeting groups](#inventory)). Groups and VM names are handled one after
another in the order they are given on the command line (a VM named twice keeps its first place), so
`--node-groups lustre-servers --nodes 49,50` starts the servers before the clients and `--nodes 49,50 --node-groups lustre-servers`
the reverse. VM names are always given after `--nodes`, as a comma-separated list; a bare name is refused with an error.
`--exclude-nodes` needs `--node-groups` or `--nodes` with it; it never means every VM.

```bash
utils/vmctl.sh stop --node-groups k8s --wait 300
utils/vmctl.sh start --node-groups ceph,galera
utils/vmctl.sh reboot --node-groups k8s-workers --exclude-nodes tst39
```

`start`, `stop` and `reboot` take `--parallel N` to run the playbook for up to N VMs at a time instead of one after
another (the default). The VMs are all looked up first; each VM's steps and result are then printed in command-line
order as soon as that VM and those before it have finished, so the output reads as it does without the option, and
each VM keeps its own `/tmp/vmctl.<vm>.log`. `start` waits for every guest to answer SSH, so a large N boots that many
guests at once on their hypervisors; 4 to 8 is gentler than a whole group.

```bash
utils/vmctl.sh stop --parallel 8 --node-groups k8s
utils/vmctl.sh start --parallel 4 --node-groups ceph,galera
```

`utils/vmctl` (no `.sh`) is the same front end compiled to a native executable; see [Scala Native versions of the VM
scripts](#scala-native-versions-of-the-vm-scripts).

`utils/vmctl.sh shutdown-all --nodes <hypervisor>,...` empties hypervisors before maintenance
(`manifests/kvm_shutdown_all.scala`; hypervisors are given by name, none is assumed). Without `--yes` it
only lists the running VMs on each. With `--yes` it asks them all to shut down (`virsh shutdown`), waits
(`--wait S`, default 120) and fails if any is still running, or powers those off with `--force`. The VM
named like the machine you run it on is never touched, and `--except <vm>[,<vm>]` leaves others running.
VMs that depend on each other go down together. The names of the VMs it shuts down are recorded on the
hypervisor (`/var/lib/orphera/shutdown-all.vms`).

`utils/vmctl.sh autostart add|remove` (`manifests/kvm_autostart.scala`) turns libvirt's autostart (start the VM when
its hypervisor boots) on or off for the VMs named, for every VM on the `--hypervisor`s given (repeat the option), or
for every VM on every hypervisor with `--all`. Running VMs are not started or stopped by it, and a VM already as asked
is left alone. `vmctl.sh list` shows the AUTOSTART column (`yes`, `no`, or `?` if libvirt did not say).

`utils/vmctl.sh start-all --nodes <hypervisor>,...` (`manifests/kvm_start_all.scala`) starts exactly those VMs again, so a VM
that was off before stays off, and drops each from the record once it is running (`--all`: every shut-off VM on
the hypervisor instead; `--dry-run` to only list; `--retries N`, default 3; `--except`). It removes stale Open
vSwitch ports first, as `kvm_vm_start.scala` does, and does not wait for the guests to boot. VMs that depend on each
other across hypervisors are not ordered: run it for one hypervisor at a time, in the order you need (Ceph first),
and use `galera_cold_start.scala` for Galera.

```bash
utils/vmctl.sh shutdown-all --nodes gs2,st0    # list only
utils/vmctl.sh shutdown-all --yes --nodes gs2   # shut them down
utils/vmctl.sh start-all --nodes gs2           # start them again
utils/vmctl.sh list                           # every VM on every hypervisor: state, vCPUs, memory, autostart
utils/vmctl.sh list --nodes gs2,st0            # just those hypervisors
utils/vmctl.sh autostart add --nodes <vm>,...  # libvirt starts the VM when its hypervisor boots
utils/vmctl.sh autostart remove --hypervisor gs2   # turn it off for every VM on gs2
utils/vmctl.sh autostart add --all            # every VM on every hypervisor
```

"Every hypervisor" (in `list` and `autostart ... --all`) is the members of the inventory group named `hypervisors`
(`orphera nodes --groups`, so a database inventory works too). If the inventory has no such group, or it is empty, the
environment variable `HYPERVISORS` (names separated by spaces) is used, and if that is empty too, `gs1 gs2 gs3 st0`. The
group comes first: while it exists, `HYPERVISORS` has no effect, and a hypervisor not in the group (add `gs9` to it) is
left out of `list` and `--all`; name hypervisors on the command line (`list gs9`, `--hypervisor gs9`) to pick them
yourself. Tab completion offers the same names, reading the group from the inventory file.

`manifests/gen_packages.scala` installs the config's `pre_basic_packages`, then
`basic_packages`, on that VM once it has the agent and an `inventory.yaml`
entry (either list may be absent or empty):

```bash
orphera cluster-playbook manifests/gen_packages.scala --config config/tst0.yaml
```

`manifests/gen_set_dns.scala` writes the resolver config on the node named by
the config's `nodes:` list, else its `hostname:` (with no config at all it falls
back to tst0-tst5):

```bash
orphera cluster-playbook manifests/gen_set_dns.scala --config config/tst0.yaml
```

### Hypervisor configs

A hypervisor has a config file of its own, much shorter than a VM's: `config/<hostname>.yaml` with `is_hypervisor: true`
and the keys `hostname`, `domainname`, `dns1` and `dns2` (see `config/gs1.yaml`, and
[`schemas/hypervisor-config.schema.json`](schemas/hypervisor-config.schema.json)):

```yaml
params:
  is_hypervisor: true
  hostname: gs1
  domainname: ljalbinson.com
  dns1: '192.168.1.70'
  dns2: '192.168.1.71'
```

`is_hypervisor` is how Orphera tells it from the other kinds (a VM config has `hypervisor:`, the DNS config `dns_servers:`).
`gen_set_dns.scala` takes it as `--config`, as it does a VM's (`orphera cluster-playbook manifests/gen_set_dns.scala --config
config/gs1.yaml`: the node is `hostname`, the resolvers `dns1` and `dns2`, the search domain `domainname`). A playbook that
provisions or configures a VM refuses a hypervisor config with a message saying so, the VM scripts that scan `config/` skip it
(they look for `hypervisor:`), and `vmctl` tab completion does not offer it as a VM. `orphera validate-schemas` checks it
(the `hostname` must be a node of the inventory); `orphera db load` and `orphera db export` carry it as a `config_document` of kind
`hypervisor`. More keys (the NICs and bridges, the storage) can be added to the schema as playbooks need them.

### One chain, many configs, in parallel

`cluster-playbook` already runs several playbooks in order. Give `--config` several
files and it runs that whole chain once per config, the configs in parallel:

```bash
orphera cluster-playbook manifests/kvm_zfs_vm_provision.scala manifests/gen_set_dns.scala \
  manifests/gen_packages.scala --config config/tst*.yaml --parallel 8 --quiet
```

`--parallel N` limits how many configs run at once (default: 4, or fewer if there are
fewer configs); `--quiet` shows only stage headers, failures and the summary on the
terminal. Output is prefixed with the config's name (`[tst3]`) and saved in
`.orphera-build-logs/<time>/<config>.log`. A failure stops that config's chain only; the
run ends with a summary table and exits non-zero if any config failed. Only `.scala`
playbooks (a YAML playbook cannot read the config), and config file names must be
distinct. Parallel runs get their own run-log and checkpoint files (the config's name is
added to them), so `--resume` resumes each config where it stopped. `bootstrap` is not a playbook, so the chain has a
built-in step for it: `@bootstrap` installs the agent on the config's `hostname` node over SSH
(it must be in `inventory.yaml`), using the `--ssh-user` (default root), `--ssh-key`, `--agent`
and `--forget-host-key` options that `orphera bootstrap` has. `gen_dist_upgrade.scala` covers
`dist-upgrade`, so a whole build is one command:

```bash
orphera cluster-playbook manifests/kvm_zfs_vm_provision.scala @bootstrap \
  manifests/gen_set_dns.scala manifests/gen_dist_upgrade.scala manifests/gen_packages.scala \
  --ssh-user localadmin --forget-host-key --config config/tst*.yaml --parallel 8 --quiet
```

The shell script below does the same with more locking and a different output layout.

### Building a set of new VMs end to end

`manifests/mk-new-and-empty.sh` chains the steps above for tst0-tst7 (or the nodes
named on the command line: a name such as `tst3` or `scala1`, or a bare number, `3`
meaning `tst3`; a name needs `config/<name>.yaml` and an inventory entry): provision, `bootstrap --forget-host-key`,
`gen_set_dns.scala`, `dist-upgrade`, `gen_packages.scala`. A failed step stops
that node and the script moves on, listing failures and exiting non-zero.
`manifests/par-mk-new-and-empty.sh` does the same with the nodes built in
parallel (`-j N`, default 4; `-q` for banners only; `-a <deb>`; `-H` to
provision one VM at a time per hypervisor): output is prefixed per node and
saved under `.orphera-build-logs/<time>/<node>.log`. Only the removal of a node's
old SSH host key (`ssh-keygen -R`, which rewrites `known_hosts`) is serialized;
everything else, including the rest of `bootstrap`, runs in parallel. Ctrl-C
stops every node. Don't use `--resume` with it —
checkpoint state is per playbook name. Both install the Go agent (the newest package in
`agent-go/`, as `orphera bootstrap` does) unless given `-a <file>`, e.g. the Scala agent's `.deb`.

Both scripts choose the provisioning playbook per hypervisor: `kvm_zfs_vm_provision.scala` when the
dataset `tank/kvm/<hypervisor>` exists there, otherwise `kvm_native_vm_provision.scala`
(`PROVISION=zfs|native` overrides it for every node; a hypervisor that does not answer stops that node
rather than guessing).

`manifests/rebuild_openstack_from_scratch.sh` is the whole OpenStack stack from nothing: it destroys
and re-creates the 13 OpenStack VMs (tst0-tst6, tst10, tst13, tst14, tst17-tst19) with
`par-mk-new-and-empty.sh`, then runs `build_openstack_stack.sh`. `--dry-run` shows the plan,
`--yes` skips the "type rebuild" confirmation, `--tests` runs the per-service test scripts afterwards,
then the closing checks again (CLI, smoke objects, a CirrOS boot), because `test_keystone.sh` tears Keystone down, and
 `--wordpress` rebuilds WordPress on tst7, whose database lives on Galera. It leaves the caches
(tst9, tst11, tst12), tst7, tst8 and the hypervisors alone.

The one value this file does **not** read from `--config` is the SSH
key authorized on the new VM — there's no field for that in the
kttb-virt-ansible config shape. Instead it reads a real public key off
disk at provision time (`ORPHERA_SSH_PUBKEY_PATH` env var if set, else
`~/.ssh/id_ed25519.pub`, else `~/.ssh/id_rsa.pub`) and bakes that into
cloud-init's `authorized_keys`, rather than a hardcoded literal — so
whichever identity actually connects (interactively, or via
`HealthCheck.Ssh` above) is the one the new VM trusts.

## Observability

`playbook`/`cluster-playbook` both write one JSON Lines file per run —
`.orphera-logs/<kind>-<playbook-name>-<yyyyMMdd-HHmmss>.jsonl` —
alongside the existing human-readable console output, not instead of
it. Task/stage lifecycle only: `run_start`/`run_end`,
`stage_start`/`stage_end` (cluster-playbook), `task_start`, `task_end`
(`success`, `changed`, `duration_ms`, `error` on failure), `task_skipped`
(`reason`: `condition_not_met` or `resume_checkpoint`), `task_retry`
(`attempt`, `error`, `delay_s`; see [Retrying a task](#retrying-a-task)). Not every
streamed command-output line — the console already has that.

```bash
$ orphera cluster-playbook manifests/cephadm_add_osds.scala
...
$ tail -3 .orphera-logs/cluster-cephadm-add-osds-20260928-145112.jsonl
{"event":"task_end","stage":"apply-osd-spec","node":"tst1","task":"add osd on tst1:/dev/sdb","success":false,"duration_ms":3182,"error":"Remote command reported failure (see output above)","ts":"2026-09-28T14:51:15.482Z"}
{"event":"stage_end","stage":"apply-osd-spec","success":false,"duration_ms":9107,"ts":"2026-09-28T14:51:15.483Z"}
{"event":"run_end","playbook":"cephadm-add-osds","success":false,"duration_ms":9110,"ts":"2026-09-28T14:51:15.483Z"}
```

Always on, no flag — it only ever appends a separate file and never
touches stdout, so anything that already greps console output (or the
existing test scripts) is unaffected.

**`orphera log-summary <playbook-name | file.jsonl>`** renders a run's
log as a table instead of leaving you to read the raw JSON Lines —
one row per task (stage, if the log has one, node, task, status,
duration), failures with their error message inline, and a run-level
header/totals line. A playbook name resolves to that playbook's most
recently modified log file under `.orphera-logs/` (a direct `.jsonl`
path also works); if a file happens to hold more than one run's events
(two runs launched inside the same second, since `RunLog` filenames
only have one-second resolution), only the most recent run's events
are shown.

```bash
$ orphera log-summary cephadm-add-osds
Run: cephadm-add-osds  (3 targets)
Log file: .orphera-logs/cluster-cephadm-add-osds-20260928-145112.jsonl
Status: FAILED   Duration: 9110ms

Stage            Node   Task                                 Status  Duration
---------------  -----  -----------------------------------  ------  --------
apply-osd-spec   tst0   add osd on tst0:/dev/disk/by-id/...   OK      3421ms
apply-osd-spec   tst1   add osd on tst1:/dev/sdb              FAILED  3182ms
    error: Remote command reported failure (see output above)

1 succeeded, 1 failed, 0 skipped
```

No new dependency: it parses `.jsonl` with a small hand-rolled reader
tailored to exactly what `RunLog.toJson` emits (same reasoning as
`RunLog`/`Checkpoint` — no `circe-parser` available in this module),
not a general-purpose JSON library.

**Verified, not just compiled:** `manifests/test_observability.sh`
parses the actual `.orphera-logs/*.jsonl` output of a real run against
tst0 (reusing `restartability_test.yaml`'s existing 3-run
no-`--resume`/no-`--resume`/`--resume` cycle) and asserts the structured
events themselves — correct `run_start`/`run_end`, `task_start`/
`task_end` with the right `success`/`duration_ms`/`error`, and
`task_skipped` with `reason=resume_checkpoint` on the resumed run — not
just that a file gets written. `manifests/observability_condition_test.scala`
is a second, small fixture with a `when:`-gated task whose condition can
never be true, added because the restartability fixture never produces
a `reason=condition_not_met` skip; it confirms that reason is logged
correctly and that a condition skip (unlike a task failure) lets the
rest of the run continue and still succeed.

## Versioning

Each built agent binary carries its own version number, generated at
compile time from the top-level `VERSION` file (the same file
`make release` bumps — see [Makefile targets](#makefile-targets)) via
an sbt source generator that writes `agent/.../BuildInfo.scala`. This
means the version reported by a running agent reflects whatever
`VERSION` held when that specific `.deb`/jar was built — not
necessarily what's in `VERSION` on your current dev machine, if you
haven't rebuilt and redeployed since the last bump.

```bash
sbt "orchestrator/run version --nodes tst0"
```

This exists specifically to make `deploy-agent`'s otherwise-ambiguous
outcome checkable, and `deploy-agent` now polls it automatically:
after pushing and installing the `.deb` on every target node, it polls
each node's `version` RPC (every 5s, 60s default timeout) until it
reports the version baked into that same `.deb` — read once via
`dpkg-deb -f <path> Package Version`, so the expected version can
never drift from what's actually being pushed. A node's install is
only reported confirmed once its agent is reachable again and running
that exact version; the command's own exit code is non-zero if any
node isn't confirmed within the timeout, and it prints which ones.

## Authentication and security notes

- **Transport:** TLS, agent cert verified against a private CA
  (`certs/ca.crt`) on the orchestrator side.
- **Application auth:** a shared bearer token, checked via gRPC
  interceptor on every call. Every agent and every orchestrator
  invocation must hold the same token. The agent reads it from
  `ORPHERA_TOKEN` (in `/etc/orphera-agent/agent.env`, which the package
  ships with the line commented out). **An agent will not start without
  a token of its own, or with the built-in development token** (which is
  in the source code and protects nothing): it logs why and exits, and
  systemd retries every five seconds until the token is set. The
  orchestrator takes its token from `ORPHERA_TOKEN`, else from the
  secret store entry `orphera/agent-token` (`AgentToken.scala`); with
  neither, every command that contacts a node stops before it does, with
  `no agent token is configured here: ...` (it used to fall back to the
  built-in token, which every agent refuses). Set a real one:

  ```bash
  orphera secrets generate orphera/agent-token     # once
  utils/set-agent-token.sh --nodes tst0,tst1,...  # every node, over SSH
  ```

  `utils/set-agent-token.sh` sends the token on SSH's standard input
  (never on a command line), writes it to `agent.env` (root only, mode
  600, other lines kept) and restarts the agent. The package keeps a
  changed `agent.env` when it is upgraded. `bootstrap` writes the same
  token to a node it installs; the script is for nodes that are already
  installed.
- **What a failed call looks like:** every command, playbook and cluster
  playbook prints `unauthenticated` when the node answered and rejected this
  orchestrator's token (fix it with `utils/set-agent-token.sh`),
  `unsupported` (thread-info) when the agent is too old to know the call, and
  `unreachable: <status>` when nothing usable came back (no route, no
  listener, a certificate the orchestrator does not trust), and
  `client certificate required` or `client certificate rejected` when the
  node requires mutual TLS and this orchestrator has no certificate, or one
  the node does not trust.
- **Mutual TLS:** optional, per node; see [Mutual TLS](#mutual-tls).
- **The agent's own files:** `copy`, `fetch` and the check before a copy
  refuse anything in `/etc/orphera-agent` (the token in `agent.env`, the TLS
  key and CA in `tls/`), after resolving `..` and symbolic links, so the token
  and key cannot be read back or replaced through the agent; they are set over
  SSH. This is not a sandbox: `run` executes any command as root, so the token
  (and, with mutual TLS, the client certificate) is the boundary, not a list of
  paths.
- **Agent logs:** the agent no longer writes the arguments of the
  commands it runs to its journal. A command's arguments are still
  visible in the process list on the node while it runs, so a command
  that embeds a password exposes it for that time; `Resource.checkTask`
  avoids this for file checks by sending a hash.
- **Secrets in playbooks:** see [Secrets](#secrets).
- **Not implemented:** per-node tokens, and limits on what an
  authenticated caller may do (`run` is a root shell).

## Secrets

Passwords and keys that a playbook needs are kept in one encrypted file on
the machine that runs `orphera`, not in the manifests. The file is
encrypted with [age](https://age-encryption.org) (`sudo apt install age`
on Ubuntu); it holds a JSON object of name to value, is written through a
temporary file with mode 600, and is replaced atomically.

```bash
orphera secrets init                      # once: makes the age identity
orphera secrets list                      # names only
orphera secrets generate placement/db     # 24 random letters and digits
printf '%s\n' 'value' | orphera secrets set placement/db
orphera secrets get placement/db          # prints the value
orphera secrets rm placement/db
```

| Where | Default | Override |
|---|---|---|
| encrypted store | `~/.config/orphera/secrets.age` | `ORPHERA_SECRETS` |
| age identity | `~/.config/orphera/age.key` | `ORPHERA_AGE_KEY` |

**Back up both files.** Without the identity the store cannot be read, and
every generated password is lost with it. Names are letters, digits, `_`,
`.`, `/` and `-`, starting with a letter or digit; by convention
`<service>/<what>`.

In a playbook:

```scala
private val dbPassword = Secrets.secret("placement/db")        // a Secret
...
s"... IDENTIFIED BY '${dbPassword.reveal}' ..."
```

- `Secrets.secret(name)` returns the stored value, **making a random one
  and storing it the first time the name is asked for**. A new deployment
  therefore needs no setup. An existing deployment does: seed the store
  with the passwords already in use *before* applying a playbook that
  reads from it, or the playbook will generate new values that do not
  match the database users and service accounts that exist. For the test
  lab, put the values in use into the store with `orphera secrets set`.
- A `Secret` does not print: `toString`, string interpolation and any log
  line give `<redacted>`, and the text is available only through
  `.reveal`, so each place a secret goes into a command or a file is
  visible in the source (`grep -n reveal manifests/`). Forgetting
  `.reveal` writes `<redacted>` where the password should be and the
  service refuses it, instead of leaking it. `Secrets.get(name)` returns a
  plain `String` for code that needs one.
- Every value read this way is also registered for masking: every event
  that arrives from a node passes through `Secrets.mask`, so a value that
  a command echoes shows as `<redacted>` on the console and in the
  `.orphera-logs` run log. Values shorter than six characters are not
  masked.
- The bundled playbooks use these names: `keystone/admin`, `keystone/db`,
  `placement/db`, `placement/service`, `glance/db`, `glance/service`,
  `glance/ceph-key`, `cinder/db`, `cinder/service`, `cinder/rabbit`,
  `cinder/ceph-key`, `nova/db`, `nova/service`, `nova/rabbit`,
  `neutron/db`, `neutron/service`, `neutron/rabbit`, `designate/db`,
  `designate/service`, `designate/rabbit`, `heat/db`, `heat/service`, `heat/rabbit`,
  `heat/domain-admin`, `barbican/db`, `barbican/service`, `barbican/rabbit`,
  `barbican/kek`, `horizon/secret-key`,
  `galera/sst`, `galera/clustercheck`, `wordpress/db`,
  `observability/mysqld-exporter`, and `orphera/agent-token` (see
  [Authentication](#authentication-and-security-notes)).

What this does not do: masking hides a value from the orchestrator's own
output only. A command that contains a password still has it in its
arguments on the node while it runs. The store is a single file on one
machine, there is no rotation command, and the Ceph and database
passwords are not changed on the nodes when a stored value changes.

### Keeping the store on YubiKeys

The store can be encrypted to age identities held on YubiKeys
([age-plugin-yubikey](https://github.com/str4d/age-plugin-yubikey)), so
that reading it needs a key plugged in (and its PIN and touch, as the key
was set up), instead of the plain `age.key` file.

- `~/.config/orphera/recipients` (`ORPHERA_AGE_RECIPIENTS`), one age
  recipient per line, `#` for comments: when it exists, the store is
  encrypted to every recipient in it, so any one of their identities reads
  it. List each YubiKey's `age1yubikey1...` recipient there, and a backup
  recipient if you keep one.
- `~/.config/orphera/age.key` (`ORPHERA_AGE_KEY`) holds the identity used to
  read: for a YubiKey, its stub (`AGE-PLUGIN-YUBIKEY-1...`). With a plugin
  identity, age's PIN and touch prompts go to the terminal.
- `orphera secrets recipients` shows who the store is encrypted to;
  `orphera secrets rekey` re-encrypts it to the recipients file (the old file
  is kept as `secrets.age.before-rekey`).
- The store is decrypted once per run and kept while the file is unchanged,
  so a run asks the key once, not for every secret.
- `ORPHERA_TOKEN` in the environment is used before the store, so ordinary
  commands do not need the key; only the token kept in the store does.

Setting it up on Ubuntu 24.04 (as on scala0):

1. **The plugin.** There is no Ubuntu package and the release page may have
   no `.deb`; build it with a current Rust (`rustup`: Ubuntu's Cargo 1.75 is
   too old for its dependencies) and the PC/SC headers:
   `sudo apt-get install -y pcscd libpcsclite-dev pkg-config`, then
   `cargo install --locked age-plugin-yubikey` and
   `sudo install -m 755 ~/.cargo/bin/age-plugin-yubikey /usr/local/bin/`.
2. **pcscd over SSH.** pcscd asks polkit, which allows only a local active
   session; over SSH every call fails with "Access was denied because of a
   security violation". Allow the admin user in
   `/etc/polkit-1/rules.d/50-orphera-pcscd.rules`:

   ```js
   polkit.addRule(function(action, subject) {
       if ((action.id == "org.debian.pcsc-lite.access_pcsc" ||
            action.id == "org.debian.pcsc-lite.access_card") &&
           subject.user == "localadmin") {
           return polkit.Result.YES;
       }
   });
   ```

   then `sudo systemctl restart polkit pcscd`.
3. **A VM.** Pass the key through from the hypervisor (one key plugged in at a
   time: both have the same USB ids), with
   `virsh attach-device <vm> yubikey.xml --live --config` and
   `<hostdev mode='subsystem' type='usb' managed='yes'><source><vendor id='0x1050'/><product id='0x0407'/></source></hostdev>`.
4. **Each key.** `ykman piv reset` (a new key; clears only PIV), set a PIN and
   PUK (`ykman piv access change-pin` / `change-puk`; three wrong PINs block
   it), then `age-plugin-yubikey`: slot 1, PIN policy once, touch policy
   cached. Keep its identity file (`yubikey-a.identity`) and append its
   recipient to `recipients` (`age-plugin-yubikey --list --serial S --slot 1`).
5. **The store.** Add the old key's recipient too (`age-keygen -y age.key`),
   `orphera secrets rekey`, check each identity reads it
   (`ORPHERA_AGE_KEY=<identity> orphera secrets list`), then replace `age.key`
   with a YubiKey identity and move the old key offline.

#### The YubiKey on another machine (`orphera secrets agent`)

The key can stay plugged into the machine you work at (a Mac, say) while
orphera runs on the control host, as with `ssh -A` for SSH keys: on the Mac,
`orphera secrets agent` listens on a Unix socket and decrypts with the key
there, the SSH session forwards that socket to the control host, and orphera
there sends what it has to decrypt through it instead of running `age -d`.
Encrypting (`secrets set`, `rekey`) needs only the recipients' public keys and
stays on the control host.

- **On the Mac, once:** `utils/macos-setup.sh --yubikey` (no Homebrew, which
  no longer supports Intel Macs: it adds age's release build and builds
  age-plugin-yubikey with Rust), then in the checkout `make orpheracli` for the
  orphera command line, and with the key plugged in,
  `age-plugin-yubikey --identity > ~/.config/orphera/age.key` (the key's
  identity stub, as on the control host).
- **On the control host, once:** let sshd replace a socket a previous session
  left behind, or the next forward fails ("remote port forwarding failed"):
  `echo 'StreamLocalBindUnlink yes' | sudo tee /etc/ssh/sshd_config.d/orphera-agent.conf`
  and `sudo systemctl reload ssh`.
- **Each time:** in one terminal on the Mac, `orphera secrets agent` (it says
  where it listens; the PIN and touch prompts appear there); in another,
  `ssh -R /home/localadmin/.config/orphera/agent.sock:$HOME/.config/orphera/agent.sock scala0`
  (or a `RemoteForward` line with the same two paths in `~/.ssh/config`).
  On the control host every orphera run, playbooks and scripts included, then
  decrypts through the Mac; the agent's terminal lists each request.
- Where orphera looks: `$ORPHERA_AGE_AGENT`, by default
  `~/.config/orphera/agent.sock`. If a socket is there but nothing answers (the
  session has ended, or the session forwards the socket and no agent is
  running at the far end, so ssh closes the connection), orphera says so and
  decrypts locally with its own identity, if that works (a key attached
  there); if the agent answers but cannot decrypt (a wrong PIN, no touch), the
  run stops with its reason.
- **Making it routine** (as on the Mac used with scala0): in the Mac's
  `~/.ssh/config`, a `Host scala0` block with the `RemoteForward` line and
  `ExitOnForwardFailure yes` (so a failed forward stops the login rather than
  passing unnoticed; then only the newest session's forward works); in
  `~/.zprofile`, a function that starts the agent in a window of its own when
  none is running (`pgrep -f 'secrets agent'`; with iTerm2,
  `osascript -e 'tell application "iTerm"' -e 'create window with profile "Orphera agent"' -e 'activate' -e 'end tell'`,
  the profile running a login shell with *Send text at start*
  `orphera secrets agent`) and then runs `ssh scala0`; and in the control
  host's `~/.profile`, a check that says at login which way secrets will be
  read. A forwarded socket accepts a connection even with no agent at the far
  end, so it sends `PING` (an agent answers `PONG`; one older than this
  answers `ERR`, which also shows it is there), and it removes a socket file
  nothing listens on:

  ```sh
  python3 - <<'EOF' 2>/dev/null
  import os, socket, sys
  s = socket.socket(socket.AF_UNIX)
  s.settimeout(2)
  try:
      s.connect(os.path.expanduser("~/.config/orphera/agent.sock"))
  except OSError:
      sys.exit(2)
  try:
      s.sendall(b"PING\n")
      sys.exit(0 if s.recv(16) else 1)
  except OSError:
      sys.exit(1)
  EOF
  case $? in
    0) echo "orphera secrets: through the YubiKey agent on the Mac" ;;
    1) echo "orphera secrets: forwarded, but no agent answers on the Mac (start it there)" ;;
    *) rm -f ~/.config/orphera/agent.sock
       if lsusb -d 1050: >/dev/null 2>&1; then
         echo "orphera secrets: through the YubiKey on this machine"
       else
         echo "orphera secrets: no YubiKey here and no agent forwarded"
       fi ;;
  esac
  ```
- What the agent decrypted is kept in its memory for 10 minutes
  (`--cache <time>`: minutes, or a number with `m`, `h` or `d`, so `--cache 90`,
  `--cache 48h` and `--cache 2d` all work; `--cache 0` keeps nothing), so a series of runs asks
  for the PIN and touch once rather than at each command; a changed store is
  decrypted afresh.
- While the session is open, anything on the control host that can open the
  socket (your user, root) can ask for a decrypt; the touch policy is the
  guard, except while the agent holds the store: then it answers without one.
  `--cache 0` makes every request need the key.

## Typed configuration files and check mode

OpenStack services read INI files with hundreds of options, and a
misspelt one is silently ignored. Instead of a heredoc, a playbook can
describe such a file as a `ConfFile`, checked against the list of options
the image itself declares:

- `catalogues/<project>-2025.1-ubuntu-noble.json` is the output of
  `oslo-config-generator --format json` run inside the Kolla image
  (`manifests/dump_oslo_options.sh <image> [tag] [outdir]`, then
  `orphera slim-catalogue in out` to drop the help text). Catalogues
  exist for placement-api, keystone, glance, cinder, nova and neutron.
  `ORPHERA_CATALOGUES` names another directory.
- `Catalogues.load("glance", Set("ceph"))` loads one; `ConfFile.text(path,
  catalogue)(("section", "key", "value"), ...)` builds a file from
  settings and **throws when the manifest is built**, before any task
  runs, listing every error: an unknown section or option (with
  suggestions), an old name that has been renamed, or a value of the
  wrong type. Option names with `-` and `_` are the same, as in oslo.
- Some sections take options the image does not list, such as the
  authentication-plugin options in `[keystone_authtoken]`. These are
  *open sections* (`keystone_authtoken` always; `ceph` for Glance and
  Cinder; `service_user` for Nova). They accept other names, but refuse
  one that is within two edits of a known option, so a typo is still
  caught.
- Typed so far: Placement, Keystone, Glance, Cinder and Nova (control
  plane) and Neutron's four files. Nova compute's files are not, because
  they take the host's name and address at run time.
- Options marked secret in the catalogue, and keys named like `password`,
  `secret` or `token`, are treated as secret values: they are never shown
  in a drift diff.

**Check mode.** The same description gives a task that writes the file and
a task that checks it (the `Resource` type class). For the Placement
playbook:

```bash
ORPHERA_CHECK=1 orphera cluster-playbook manifests/placement_single_node.scala
```

changes nothing. Each checked file is compared by SHA-256 on the node;
`in sync` exits 0, a difference prints a unified diff and exits 1, a
missing file exits 2. Secret values are replaced by `<redacted>` on both
sides, and the output says when only a secret value differs. Only the
Placement unit and `placement.conf` are checked so far.

## Provisioning a new host

```bash
make certs                                     # once: the CA
orphera secrets init                           # once: the secret store
orphera secrets generate orphera/agent-token   # once: the token every agent accepts
make release                                   # builds the .deb, and the .rpm when rpmbuild is installed

orphera bootstrap --nodes newhost --ssh-user localadmin --ssh-key ~/.ssh/id_ed25519
```

Besides installing the package, `bootstrap` gives the node a certificate of
its own (see [Per-node certificates](#per-node-certificates)) and this
orchestrator's token (see [Authentication and security
notes](#authentication-and-security-notes)). Without a certificate or a
token the agent does not start, so `bootstrap` stops before touching the
node when `certs/ca.key` is missing or no token is configured.

`bootstrap` requires non-interactive SSH key auth (`BatchMode=yes`) —
an unlocked key or agent-forwarded key, no passphrase prompts, and if
`--ssh-user` isn't root, passwordless `sudo` for `dpkg` (`dnf` on Red Hat-family hosts). Once bootstrap
succeeds and the systemd service is running, all future updates go
through `deploy-agent` (gRPC), not `bootstrap` again.

`cephadm_teardown.scala` also removes a leftover `download.ceph.com` apt source
(left behind by `cephadm add-repo`; on noble its 404 makes every later
`apt-get update` fail on that host). If `apt-get update` does fail during a
`Task.Install`, the agent now ends the task with a FAILED result and the apt
error rather than leaving the run waiting.

Before pushing the `.deb`, `bootstrap` runs `apt-get update` and
`apt-get install -y default-jre` on each node over SSH. The agent needs
a Java runtime (the package `Depends:` on `default-jre-headless >= 17`),
and `dpkg -i` doesn't resolve dependencies — on a fresh node it would
leave the agent unconfigured. If either step fails, that node's
bootstrap stops there. Needs the same passwordless `sudo` as the
`dpkg` step, and the node must be able to reach its apt mirrors.

On a Red Hat-family host `bootstrap` copies the `.rpm`, checks its package name
with `rpm -qp`, and runs `sudo dnf -y install` on it; dnf pulls in the Java
runtime itself (`java-headless`), so there is no separate Java step. Which
branch runs is decided by asking the host over SSH whether it has `apt-get` or
`dnf`.

`--forget-host-key` runs `ssh-keygen -R <host>` against your own
`known_hosts` before connecting. Use it when the node was just rebuilt (cloud-init
regenerates host keys on every boot, so a reused IP/hostname otherwise fails
with "REMOTE HOST IDENTIFICATION HAS CHANGED"). It is opt-in: without it a
changed host key still stops the bootstrap. The new key is then trusted on first
connect (`StrictHostKeyChecking=accept-new`).

## Decommissioning a host

```bash
sbt "orchestrator/run teardown --nodes oldhost --yes --purge"
```

After teardown, the host is no longer reachable via gRPC — re-run
`bootstrap` if it needs to be managed again (it issues a new certificate and
sets the token again). `Inventory.all` is not
auto-updated; remove the entry manually.

## Installing the command line

`make cli-package` builds a package of the `orphera` command, separate from the agent package. It needs the same tools as
`make release` (`sbt`, `dpkg-deb`; `rpmbuild` for the `.rpm`). It installs in the standard (FHS) directories:

| Where | What |
|---|---|
| `/usr/bin/orphera` | the command |
| `/usr/bin/vmctl`, `start-vm`, ... | the utility commands (see *Utility commands* below) |
| `/usr/lib/orphera` | the two jars and `orphera-env.sh` (the defaults below) |
| `/usr/share/orphera` | read-only: `manifests/` (playbooks and their scripts), `utils/`, `catalogues/`, `schemas/`, `files/`, `examples/` |
| `/usr/share/doc/orphera` | `README.md`, `CHANGELOG.md`, `LICENSE`, `docs/` |
| `/usr/share/bash-completion/completions/orphera` | bash completion |
| `~/.config/orphera` | your site, one per user: `inventory.yaml`, `config/` (per-VM configs) and `certs/` (`ca.crt`, `ca.key`), beside the secret store (`secrets.age`, `age.key`). `orphera init-ca` creates `certs/` here |
| `/etc/orphera` | a site shared by everyone on the machine, used only when the user has none of their own (see below). The package creates the directories empty and never overwrites what is in them |
| `~/.local/state/orphera` | run state per user (`.orphera-state`, `.orphera-logs`, `.orphera-audit`, `.orphera-build-logs`); `$XDG_STATE_HOME` moves it |

```sh
sudo apt install ./orphera_<version>_all.deb         # or: sudo dnf install ./orphera-<version>-1.noarch.rpm
mkdir -p ~/.config/orphera/config
cp /usr/share/orphera/examples/inventory.yaml ~/.config/orphera/      # starting points: edit both
cp -r /usr/share/orphera/examples/config/. ~/.config/orphera/config/
${EDITOR:-nano} ~/.config/orphera/inventory.yaml
orphera version
```

Upgrading from a package of 0.1.207 or earlier, which installed under `/opt/orphera`, needs nothing special: the package
manager removes the old files, and the site and run state were never under `/opt`.

The launcher works out the installation from where it is (`bin/..`), and sets `ORPHERA_INVENTORY`, `ORPHERA_CONFIG_DIR`,
`ORPHERA_CERTS_DIR`, `ORPHERA_MANIFESTS`, `ORPHERA_CATALOGUES`, `ORPHERA_STATE_DIR`, `ORPHERA_ROOT` and the two jar variables
to those places only when they are not already set, so the environment, `-I`, `-c` and `-m` all still win. Set
`ORPHERA_SITE_DIR` to move the three site paths together. Without it the site directory is `~/.config/orphera` when that
holds an `inventory.yaml`, a `config/` or a `certs/`; otherwise `/etc/orphera` when that holds an `inventory.yaml` or
`certs/ca.crt`; otherwise `~/.config/orphera` again (a new user, whose `orphera init-ca` creates it). To share one inventory
and one CA on a machine, put them in `/etc/orphera` (group-readable for the people who use them) and give those users no
site of their own. The shell scripts in `/usr/share/orphera/manifests` read the same defaults, and `orphera` is on their
`PATH`.

**Without a package.** `make install` puts the same layout under `PREFIX` (default `/usr/local`) from jars already built:
build as yourself first, then install. `DESTDIR` stages it for a distribution's own packaging, and `make uninstall` removes
it (never `/etc/orphera` or anyone's `~/.config/orphera`). `make install` refuses to overwrite the checkout launcher that
`make orpheracli` puts in `/usr/local/bin`; on a development machine like scala0 use one or the other, not both.

```sh
make cli-stage                       # builds the jars (and stages the package tree)
sudo make install                    # /usr/local/bin/orphera, /usr/local/lib/orphera, /usr/local/share/orphera
make install PREFIX=$HOME/.local     # no root; add ~/.local/bin to PATH
```

The tarball unpacks as `orphera-<version>/` with `bin/`, `lib/orphera/` and `share/orphera/` in it. Without root, unpack it
anywhere, set `ORPHERA_SITE_DIR` to a directory of your own, and run `<dir>/bin/orphera`.

**Utility commands.** `vmctl`, `start-vm`, `stop-vm`, `reboot-vm`, `list-vms`, `move-vm`, `galera-cold-start`,
`scan-vm-sizes`, `vbmc-vm` and `hv-memory` (the list is `packaging/cli/utilities`) are commands on the `PATH`, so `vmctl start --nodes 30` works
from any directory as `utils/vmctl.sh start --nodes 30` does in the checkout. Where they come from depends on how `orphera` was
installed:

| Installed by | Where | What each one runs |
|---|---|---|
| the packages, `make install` | `bin/` beside `orphera` (`/usr/bin` in the package) | `share/orphera/utils/<name>.sh` of that installation (`packaging/cli/utility`); native executables are not packaged |
| `make orpheracli` | `/opt/orphera/bin` | the checkout's `utils/<name>` (the native executable, if `make native-utils` built it), else `utils/<name>.sh` (`utils/orphera-utility`). The checkout is `$ORPHERA_HOME`, else `~/orphera-pkg` |

`make orpheracli` puts `/opt/orphera/bin` on the `PATH` of new login shells: through `/etc/profile.d/orphera-utils.sh` on
Linux, and `/etc/paths.d/orphera` on macOS. `orphera` itself stays in `/usr/local/bin`.

**On macOS.** `make orpheracli` works on a Mac (after `utils/macos-setup.sh`): it creates `/usr/local/lib` and
`/usr/local/bin` when they are missing and does not use `install -D`, which the BSD `install` lacks. It writes neither
`/etc/profile.d` nor the bash completion, which are Linux only. Run on an Intel Mac with Sonoma: `orphera help` and the
utility commands run from any directory.

A file a playbook names with a relative path (`src = "files/motd"`) is read from the current directory when it is there, as before,
and otherwise from `$ORPHERA_ROOT` (`/usr/share/orphera` in the package), so the packaged playbooks work from any directory.

Known limit: `rebuild_openstack_from_scratch.sh` needs the agent `.deb` named with `-a` (or in the directory you run it from), as the
command-line package does not contain it.

## Building a second control host

A second control and build host, equivalent to scala0, is built with Orphera itself, from an empty test VM. tst15 is that host
(4 CPUs and 8 GB, in `config/tst15.yaml`); any VM with a config file and an inventory entry can be used the same way. Run everything
on the existing control host, as localadmin, from `~/orphera-pkg`:

```bash
cd ~/orphera-pkg
git checkout main && git pull origin main
make orpheracli                                       # an up-to-date orphera on this host first

manifests/mk-new-and-empty.sh 15                      # destroy and recreate the VM; agent, DNS, dist-upgrade, base packages
orphera cluster-playbook control_host.scala --config tst15
CONTROL_HOST_SKIP_OPENSTACK=1 orphera cluster-playbook control_host_handover.scala --config tst15

orphera audit-log --limit 10                          # every step OK
ssh localadmin@tst15 'cd ~/orphera-pkg && orphera version --nodes tst0,tst15'
```

`mk-new-and-empty.sh` destroys any existing VM of that name and its disk first. Nothing on the new host is its own: the checkout comes
from GitHub and the keys from this host, so rebuilding it loses nothing. The whole run takes about 12 minutes, half of it the
dist-upgrade. If the script stops at the dist-upgrade, run its last two steps by hand and carry on with `control_host.scala`:

```bash
orphera dist-upgrade --nodes tst15
orphera cluster-playbook gen_packages.scala --config tst15
```

**`control_host.scala`** installs the toolchain, clones the repository into `~localadmin/orphera-pkg` (only if it is not there, so
local work is never overwritten), runs `make orpheracli` and the Go agent's `make`, and prints the tool versions. Safe to re-run.

| For | Installed |
|---|---|
| the Scala build | OpenJDK 21 (Ubuntu's; GraalVM is only needed for native-image), sbt from the scala-sbt apt repository |
| packages | make, dpkg-dev, rpm, openssl |
| the Go agent | Go 1.24, protobuf-compiler, protoc-gen-go v1.35.2, protoc-gen-go-grpc v1.5.1, staticcheck 2024.1.1 |
| running orphera | age, openssh-client, git |
| `utils/` | python3-venv, mariadb-client, jq, shellcheck |

apt installs sbt 2.x; that is fine, because the launcher reads `project/build.properties` and runs the pinned sbt 1.10.7.

**`control_host_handover.scala`** gives the new host the keys to the fleet, copied from the host running it: `certs/ca.crt` and
`ca.key`, the age identity and secret store (`~/.config/orphera/age.key`, `secrets.age`), and the SSH key pair (`~/.ssh/id_ed25519`,
else `id_rsa`). All are owned by localadmin, mode 600 except the certificate and the public key. It then checks, as localadmin on the
new host, that `orphera secrets list` opens the store and that the new host and tst0 both answer `orphera version`; and, unless
`CONTROL_HOST_SKIP_OPENSTACK=1`, sets up the OpenStack clients (`utils/openstack-client-setup.sh`), which needs Keystone up. It is kept
separate from `control_host.scala` so that building a host and trusting it are two decisions. Re-running it overwrites the copies.

It stops before copying anything if a source file is missing, or if this host's agent token comes from `ORPHERA_TOKEN` and the
store's `orphera/agent-token` is missing or different: only the store is copied, so the new host would be rejected by every agent.
The fix it prints:

```bash
printf '%s\n' "$ORPHERA_TOKEN" | orphera secrets set orphera/agent-token
```

Afterwards both hosts hold the same CA key, secret store and SSH key, and either can do anything the other can. Not shared:

- **Secrets added later.** A secret generated on one host reaches the other only when the handover is run again.
- **Run state.** Each host has its own `.orphera-state`, `.orphera-logs` and audit log.
- **The database.** Read access to the MariaDB copy needs an `orphera_ro` account for the new host (see [docs/MARIADB.md](docs/MARIADB.md)).
- **GitHub.** The new host has no push credentials; add them before committing from it.
- **OpenStack clients** when the handover ran with `CONTROL_HOST_SKIP_OPENSTACK=1`: run `utils/openstack-client-setup.sh` there once
  Keystone is up.

A GitLab runner that runs `orphera` from pipelines is not a second control host: it gets an operator certificate and the token, not the CA key or your SSH key. See [docs/GITLAB-RUNNER.md](docs/GITLAB-RUNNER.md).

## Makefile targets

| Target | Does |
|---|---|
| `make` / `make all` | clean → test → assembly → deb |
| `make clean` | `sbt clean`, removes `pkg/` and any built `.deb` / `.rpm` |
| `make test` | `sbt test`, then the check programs `ContainerCheck`, `ConfCheck`, `SecretsCheck`, `ThreadInfoCheck`, `RunLocalCheck`, `SiteFileCheck`, `InventoryCheck`, `TaskExecutorCheck`, `LocationsCheck`, `InstallationCheck`, `CaInitCheck`, `DbDocumentsCheck`, `Os10Check` and `IloCheck` (set `CHECK_VERBOSE=1` to print every passing check) |
| `make check-commands`, `make check-commands-test` | the ratchet on shell commands: fails when a file in `manifests/` has more `command(...)` resources or `Task.RunCommand(...)` steps than `docs/commands-allowed.txt` allows (no lab needed) |
| `make check-manifests`, `make check-manifests-test` | compiles every manifest in `manifests/` the way `orphera apply` does when it runs one (builds the two assembled jars first; runs nothing, needs no lab), so a mistake in a manifest nobody has run lately shows up before it is needed; `-test` tests the script with a stand-in compiler |
| `make check-ilo`, `make check-os10` | `utils/ilo.py` and `utils/os10.py` against a mock iLO and a mock OS10 switch on localhost (no hardware needed) |
| `make assembly` | `sbt agent/assembly` |
| `make deb` | stages package contents, runs `dpkg-deb --build` |
| `make rpm` | stages the same contents, runs `rpmbuild` to produce `orphera-agent-<version>-1.noarch.rpm` for Rocky/Red Hat hosts. Needs `rpmbuild` |
| `make verify` | builds, then prints `.deb` contents/metadata |
| `make certs` | generates the CA (`certs/ca.{crt,key}`) that signs each node's certificate. Refuses to run if `certs/ca.crt` already exists. `orphera init-ca` does the same without a checkout |
| `orphera issue-certs --nodes ...` | issues each node its own certificate over SSH (see *Per-node certificates*) |
| `orphera issue-client-cert` | makes this orchestrator's client certificate in `certs/` (see *Mutual TLS*) |
| `make certs-clean` | deletes the CA in `certs/` — you must type `delete` to confirm; every node then needs a certificate from a new CA (`make certs`, `orphera issue-certs`) |
| `make orpheracli` | builds the orchestrator and the scripting jar and installs them as `/usr/local/lib/orphera-orchestrator.jar` and `/usr/local/lib/orphera-scripting.jar`, with the `orphera` launcher in `/usr/local/bin`, the utility commands (`vmctl`, `start-vm`, ...) in `/opt/orphera/bin` (on the `PATH` of new login shells) and, on Linux, the bash completion in `/etc/bash_completion.d/orphera` (effective in new shells). Also works on macOS; see [Installing the command line](#installing-the-command-line) |
| `make release` | bumps the patch version in `VERSION`, then runs the full clean/test/assembly/deb chain (plus the `.rpm` when `rpmbuild` is installed) and the command-line package (`make cli-package`) at the new version, and installs the new orchestrator on this machine as `make orpheracli` does. It does not commit `VERSION` or tag; see [Versions and tags](#versions-and-tags) |
| `make fmt` | `scalafmt` over the sources, main and test (`scalafmtAll`), then over `manifests/` (`make fmt-manifests`) |
| `make fmt-check` | checks that the sources and `manifests/` are formatted; CI runs the same check. A manifest that was not is formatted in passing |
| `make lint` | the `scalafix` rules in `.scalafix.conf` in check mode; CI runs the same check |
| `make fix` | applies the `scalafix` rules, then runs `make fmt` |
| `make fmt-manifests` | `scalafmt` over the files in `manifests/` only |
| `make scripting` | `sbt scripting/assembly`: the jar that compiles and runs `.scala` playbooks at run time (`make orpheracli` builds and installs it too) |
| `make cli-package` | builds the `orphera` command-line package (see [Installing the command line](#installing-the-command-line)): `.deb` and `.tar.gz`, plus `.rpm` when `rpmbuild` is installed. Individual targets: `cli-stage`, `cli-deb`, `cli-rpm`, `cli-tar` |
| `make check-package` | stages the command-line package with stand-in jars and checks its layout and launcher; needs no build |
| `make lines` | counts the lines of Scala source |
| `make reload` | `sbt reload` |
| `make check-versions`, `make check-uptimes` | `orphera version` / `orphera uptime` over the whole inventory, through `sbt` |
| `make deploy-agents` | `deploy-agent` of `orphera-agent_$(VERSION)_amd64.deb` to the whole inventory |
| `make reboot-all` | **reboots every node in the inventory**, hypervisors included; refuses to run unless `ORPHERA_ALLOW_DESTRUCTIVE=1` is set |

`certs`, `certs-clean`, and `release` are intentionally **not** part of
the default `all` chain. Cert (re)generation is a deliberate,
infrequent action with fleet-wide trust implications; version bumping
is likewise something that should be an explicit choice, not a side
effect of every routine rebuild while iterating. Plain `make`/`make
all` rebuilds at whatever version `VERSION` currently holds, with no
change to it.

The version lives in a single `VERSION` file at the repo root, read by
`build.sbt` (`ThisBuild / version := IO.read(file("VERSION")).trim`)
so the jar filename, `.deb` filename, and `DEBIAN/control` version all
stay in sync automatically. Minor/major bumps are manual — edit
`VERSION` directly when a batch of patch releases constitutes an
actual feature milestone; `make release` only ever increments the
patch number.

## Testing

**What runs today.** `make test` runs `sbt test` and these check programs, which need no cluster; each prints how
many checks passed and exits non-zero on a failure:

- `ContainerCheck`: typed containers and `Resource`
- `ConfCheck`: typed configuration files and catalogues
- `SecretsCheck`: the secret store, `Secret`, masking, the agent token and when an agent will start, how a failed
  call is labelled (the checks that use real `age` are skipped when it is not installed)
- `ThreadInfoCheck`: `thread-info`'s counting, report and command line
- `SiteFileCheck`: the site file format (values, quotes, lists of nodes, errors) and its typed getters
- `RunLocalCheck`: `run-local`'s command line, the node put into the command, and real runs of `sh` (one at a time, several at a time, a failure, `--continue`, a timeout, a command that cannot start)
- `AuditLogCheck`: how `audit-log` shortens its Nodes and Detail columns
- `InventoryCheck`: reading `never-reboot`, which nodes it protects, that `shutdown` refuses and skips them,
  `--node-groups` and `--exclude-nodes`, `orphera nodes`, and the `deploy-agent`/`bootstrap` agent options
- `ScriptCheck`: scripts (`OrpheraScript`) against a stand-in agent: a value from one step used by the next and on
  another node, a query's non-zero exit as a value, `each` naming the node that failed and stopping the script, step
  names unique on a node, `--resume` skipping done changes but running queries, `secret`, `waitUntil`
- `RegistryCheck`: every `OrpheraPlaybook` object compiled into the orchestrator is in `PlaybookRegistry.all`, under
  its own name
- `TaskExecutorCheck`: the task executor that commands, playbooks and cluster playbooks share: templating on and off,
  `reboot --wait`'s uptime verdict, a timed-out health check's last attempt, `when:` (the same names as templates, `nodes.<node>.<field>`, a key with no value), what counts as a change, handlers (notified once, in order, not after a failure, problems found before a run), YAML
  includes (nested, relative paths, handlers, cycles, cluster stages) and the DSL's `notifies`/`handler`/`includeTasks`,
  a failure stopping only that node's remaining tasks, `when:` with no facts, how a failure is described (a connection
  error with no message is named, not shown as `null`), retries (`retries:`/`retry_delay:`, `.retry`, `--retries`)
- `LocationsCheck`: `-I`/`-c`, the environment variables, config names, reading through a URI
- `InstallationCheck`: where the scripting jar is looked for
- `CaInitCheck`: `init-ca`; `issue-client-cert` (made, verified by openssl as a TLS client certificate from the CA,
  loaded by the gRPC client as `NodeClient` loads it, not replaced without `--force`); `issue-certs --client-auth` parsing; operator certificates (name and role in the subject, read back, signed by the CA, not replaced without `--force`)
- `OperatorCheck`: which operator names and roles are usable, and how a certificate subject becomes an operator and role
- `DbDocumentsCheck`: the `mariadb://` locations and the rows-to-documents conversion, with no database
- `AgentGuardCheck`: the agent refuses a reboot and a shutdown on a host with the marker; it never calls the
  unprotected path, which would really reboot the test machine. Also that `copy`, `fetch` and the check before a copy
  refuse `/etc/orphera-agent`, including through `..` and symbolic links
- `AgentTypedCheck`: the Scala agent's typed calls (`ObserveNode`, `ApplyFiles`, and the refusals of `ApplyAccess` and
  `ApplySoftware`) in a temporary directory, and a role's path limits (inside, outside, `..`, a link out); needs no root
- In `agent-go/` (`go test ./...`), `TestProtectedPaths` is the same for the Go agent, and `TestServerTLSConfigMutual`
  runs TLS handshakes against it with `tls/ca.crt`: no client certificate and one from another CA are refused, one from
  the CA is accepted, and a `ca.crt` with no certificate in it is an error rather than an open door

The scripts `manifests/test_*.sh` apply a playbook to the lab and check the
result independently of the playbook's own health check. They print a
summary line, either `passed=N failed=M` or `=== Results: N passed, M
failed ===`; the exit code is the result. Run them from the repository
root on the machine that runs `orphera`. The log of each run is a good
place to check that no password was printed:
`grep -cE 'orphera-test-[a-z-]*-(password|key)' <log>` should print 0.

**`manifests/test_mariadb_galera.sh` is destructive.** It tears the Galera
cluster down first, so every database on it (Keystone's, Glance's and so
on) is lost, and haproxy and keepalived are purged. It refuses to run
unless `ORPHERA_ALLOW_DESTRUCTIVE=1` is set. To rebuild the stack
afterwards, run `manifests/build_openstack_stack.sh --from galera`; that
script only applies playbooks and tears nothing down. The records of what
was run, and what it found, are in `docs/TESTS.md`.

**Not yet done.** Test infrastructure (munit + munit-cats-effect) and a
proposed test plan exist but are only partially implemented. Priority
areas, roughly in order of value already identified:

1. `Cli` argument parsing (pure, no I/O — highest value for effort)
2. `FileTransfer` permission bit conversion and hash/attribute-mismatch
   logic (pure)
3. `AptInstaller`/`DebInstaller` process execution, once extracted
   behind a fake `CommandRunner` so tests don't require root or a real
   Debian host
4. `NetworkReloader` confirm/rollback race behavior, using
   `cats-effect-testkit`'s `TestControl` for deterministic virtual-time
   testing rather than real sleeps
5. In-process gRPC integration tests (auth interceptor accept/reject,
   full event-stream shape for each RPC)

See prior design discussion for the full proposed test list; not all
of it is reflected in code yet.

## Development notes

This project was developed with AI pair-programming assistance (Claude)
for code generation, debugging, and drafting documentation. Architecture
decisions, design trade-offs (e.g. the move from a shared wildcard
certificate to per-node ones, the
SSH-based bootstrap/teardown split from gRPC-based day-to-day management,
the network-config rollback design), review, and testing direction are
the author's.

## Example: a real Ceph cluster deployment

`manifests/ceph-*.yaml`/`ceph_*.scala` and `manifests/cephadm_*.yaml`
are two complete, independently-working example playbook sets that
bring up a real 3-node Ceph cluster (mon quorum, mgr, OSDs) — built as
both a genuine capability test for staged/cross-node coordination and
as the most substantial worked example in this repo. See
`manifests/ceph-playbooks-usage.md` for the full run sequence,
teardown, and known host/environment assumptions.

**Manual path** (`ceph-*`) uses `ceph-mon --mkfs` directly — full
control, more steps, a real demonstration of `Task.DistributeFile`
(generate a secret once, push it identically everywhere) and
`HealthCheck.Quorum` (proceed once 2-of-3 mons report healthy, not
waiting on a straggler).

**cephadm path** (`cephadm_*`) drives Ceph's own official containerized
orchestrator instead — `cephadm bootstrap` brings up mon and mgr
together in one step; additional hosts are registered via SSH key
distribution and `ceph orch host add`; OSDs can be placed on specific,
per-node devices (`osd_devices` inventory/group var) or left to
`--all-available-devices`.

The two paths are not meant to be run against the same hosts — pick
one per cluster.

## Example: OpenStack Keystone and Cinder from Kolla images

A larger worked example that builds a small OpenStack control plane on the test
fleet out of the pieces above. It uses the upstream **Kolla container images**
(`quay.io/openstack.kolla/<service>:2025.1-ubuntu-noble`) under rootful `podman`
and `systemd`, not distribution packages: Orphera writes what kolla-ansible
would (service config, Apache vhost, Kolla `config.json`), runs the one-off
`*-manage` commands in containers, and manages the long-running containers as
`orphera-<name>.service` units.

Fleet layout used by these manifests (see `inventory.yaml`):

| Nodes | Role |
|---|---|
| tst0-tst2 | Ceph (cephadm); tst0 also runs the object storage gateway (RGW, port 8080), the NFS-Ganesha daemon for Manila (2049) and the CephFS filesystem |
| tst3-tst5 | MariaDB Galera + haproxy + keepalived, VIP 10.10.5.100 |
| tst6 | Keystone (TLS, test CA) |
| tst7 | WordPress, Prometheus/Grafana |
| tst9 | Kolla image cache (`registry:2` pull-through proxy of quay.io) |
| tst10 | Cinder (API, scheduler, volume, RabbitMQ) |
| tst11 | apt cache (apt-cacher-ng) for the Ubuntu nodes |
| tst12 | rpm cache (nginx caching mirror of Rocky/EPEL) for the Rocky nodes |
| tst13 | Glance (glance-api, images in Ceph pool `images`) Placement (port 8780), Horizon (port 8080) and Skyline (port 9999) |
| tst19 | Neutron (server, Open vSwitch, DHCP and L3 agents): VXLAN tenant networks, routers and floating IPs, and the flat provider network on its second NIC (br-net106, no address); also Octavia (API on 9876, worker, health manager, housekeeping) with the port `o-hm0` on br-int |
| tst14 | Nova control plane (API on 8774, scheduler, conductor, noVNC proxy on 6080); RabbitMQ vhost `nova` on tst10 |
| tst20 | Heat (API on 8004, CloudFormation API on 8000, engine) and Barbican (API on 9311, worker); RabbitMQ vhosts `heat` and `barbican` on tst10 |
| tst16 | Designate (API on 9001, central, worker, producer, mdns on 5354) and a BIND9 name server on port 53; RabbitMQ vhost `designate` on tst10 |
| tst22 | Manila (API on 8786, scheduler, share service) with CephFS exported over NFS-Ganesha (on tst0) as the backend; RabbitMQ vhost `manila` on tst10 |
| tst25 | Trove (database as a service): API on 8779, taskmanager and conductor; the guests are Nova servers on the `provider` network; RabbitMQ vhost `trove` on tst10 |
| tst26 | Keycloak (OpenID Connect identity provider, HTTPS on 8443, health on 9000); Keystone on tst6 federates its realm `openstack` |
| tst24 | Telemetry: Ceilometer central agent (exporter on 9101) and Aodh (API on 8042, evaluator, notifier); the compute agents run on tst17 and tst18; metrics are stored by the Prometheus on tst7; RabbitMQ vhosts `aodh` and `ceilometer` on tst10 |
| tst21 | Kolla image builder: builds the images from source, with a source tarball cache, a pip cache, and a writable registry on port 5000 |
| tst43-tst50 | Lustre file system `lfs0` on Rocky Linux 9: tst43 MGS + MDS (and the test client, `/mnt/lfs0`), tst44-tst47 OSS with two OSTs each, tst48 second MDS (MDT1); tst49 an Ubuntu 24.04 client, tst50 a Rocky 9 client |
| tst17, tst18 | Compute nodes (nova-compute on KVM, Neutron Open vSwitch agent; second NIC is the provider port); VMs on gs2 with nested KVM |

Run order, each with its own teardown and an end-to-end test that checks the
result independently of the playbook's own health checks:

    orphera cluster-playbook manifests/cephadm_install.scala  # ... then mons and OSDs
    orphera cluster-playbook manifests/mariadb_galera_cluster.scala
    orphera cluster-playbook manifests/mariadb_haproxy_keepalived.scala
    orphera apply manifests/kolla_cache.scala                   # optional, speeds up pulls; manifests/test_kolla_cache.sh checks it
    manifests/test_keystone.sh                                  # applies keystone_single_node.scala
    manifests/test_cinder.sh                                    # applies cinder_*.scala, rabbitmq_single_node.scala
    manifests/test_glance.sh                                    # applies glance_single_node.scala
    manifests/test_placement.sh                                 # applies placement_single_node.scala
    manifests/test_nova.sh                                      # applies nova_single_node.scala
    manifests/test_neutron.sh                                   # applies neutron_single_node.scala
    manifests/test_nova_compute.sh                              # applies nova_compute*.scala, boots a CirrOS instance
    manifests/test_horizon.sh                                   # applies dashboard_tls.scala, horizon_single_node.scala
    manifests/test_designate.sh                                 # applies designate_*.scala
    manifests/test_heat.sh                                      # applies heat_*.scala
    manifests/test_barbican.sh                                  # applies barbican_*.scala
    utils/openstack-client-setup.sh                             # CLI on the machine you run orphera from

To build the whole stack in one go from freshly provisioned VMs that only have the agent, run
`manifests/build_openstack_stack.sh` (Ceph, Galera + VIP, Keystone, Cinder, Glance, Placement, Nova, Neutron, the compute nodes, Horizon, Designate, Heat, Barbican, the clients
on scala0, then a smoke test that creates and deletes a real volume, image, flavor and network, and finally boots a CirrOS instance on KVM, checks its DHCP lease and deletes it). It only applies
playbooks, never tears anything down, checks each step independently before the next, and on a
failure prints the `--from STEP` command to resume. `--with-caches` builds the apt and Kolla
caches first; `--list` shows the plan.

**Designate** (`manifests/designate_single_node.scala`, undone by `designate_teardown.scala`, checked by `test_designate.sh`) puts DNS as
a service on tst16: the API (9001), central, worker, producer and mdns (5354) as Kolla containers, and a BIND9 name server that answers on
port 53 of the node's address and takes its zones from mdns. One pool, `default`, has that BIND9 as its only target. After it is up:

    source ~/.config/openstack/admin-openrc.sh
    openstack zone create --email hostmaster@example.org example.org.
    openstack recordset create example.org. www --type A --record 192.0.2.10
    dig +short @10.10.5.28 www.example.org A

(the CLI needs `python-designateclient`.) Neutron's DNS integration and the notification sink, which create records for ports and
instances, are not set up yet. The descriptions and their test have not been run.

**Heat** (`manifests/heat_single_node.scala`, undone by `heat_teardown.scala`, checked by `test_heat.sh`) puts orchestration on tst20: the API
(8004), the CloudFormation compatible API (8000) and the engine as Kolla containers. It makes the stack user domain `heat` and its admin in
Keystone. After it is up, with the CLI (`python-heatclient`):

    source ~/.config/openstack/admin-openrc.sh
    openstack stack create -t mystack.yaml mystack
    openstack stack list
    openstack stack delete --yes mystack

The test stack that `test_heat.sh` uses needs only Nova (it makes a flavor); a stack with servers needs the compute nodes and a network
too. The playbook and its test have not been run.

**Barbican** (`manifests/barbican_single_node.scala`, undone by `barbican_teardown.scala`, checked by `test_barbican.sh`) puts a key manager
on tst20 beside Heat: the API (9311) and the worker as Kolla containers. Secrets are encrypted with a key-encrypting key derived from the
secret `barbican/kek` and kept in the database (the `simple_crypto` plugin, for a lab). **Back up the secret store: without `barbican/kek`
every stored secret is unreadable.** After it is up, with the CLI (`python-barbicanclient`):

    source ~/.config/openstack/admin-openrc.sh
    openstack secret store --name demo --payload 'hello'
    openstack secret list
    openstack secret order create --name k --algorithm aes --bit-length 256 --mode cbc --payload-content-type application/octet-stream key

Nothing else uses Barbican yet (Cinder volume encryption and Octavia certificates are the usual first users). The Keystone listener that
removes a deleted project's secrets is not run. The descriptions and their test have not been run.

**Manila** (descriptions applied with `orphera apply` in this order: `manifests/manila_database.scala` on tst3, `manila_rabbitmq.scala` on tst10, `manila_ceph.scala` on tst0, `manila_single_node.scala` on tst22; undone by `manila_teardown.scala`, checked by `test_manila.sh`) provides shared file systems
(NFS shares) on a new VM, tst22 (`config/tst22.yaml`, 10.10.5.34): the API (8786), the scheduler and the share service as Kolla containers.
The backend is CephFS on the existing Ceph cluster, exported over NFS by NFS-Ganesha, so clients need only an NFS client and a route to the
Ganesha host (tst0, 10.10.5.12, port 2049), no Ceph software and no key. `manila_ceph.scala` creates, on tst0, the filesystem `cephfs`, the NFS
cluster `manila` and the cephx user `client.manila` (its key is the secret `manila/ceph-key`, or derived from it while that is not a whole key). The share type `default_share_type`
is made for you. Access is by client IP. After it is up, with the CLI (`python-manilaclient`):

    source ~/.config/openstack/admin-openrc.sh
    openstack share create --name demo NFS 1
    openstack share list
    openstack share access create demo ip 10.10.5.50 --access-level rw
    openstack share show demo        # export_locations: 10.10.5.12:/volumes/_nogroup/...
    sudo mount -t nfs -o nfsvers=4.1 <export location> /mnt

`manila_teardown.scala` keeps CephFS and the NFS cluster (shares live there); `MANILA_PURGE_CEPH=yes` removes them and all data in them. The
Manila images need `orphera-kolla-build sources refresh` and a build of `manila-api manila-scheduler manila-share` on tst21 (an existing
`/etc/kolla-build/images.txt` is not rewritten; add the three names), or they come from quay.io. Share migration and backups (the data
service) and shares with their own network (driver-handled share servers) are not set up. The descriptions replaced the cluster playbook, which was run on the lab (2026-11-13) before the key rotation; the four descriptions were run on the lab on 2026-11-20 (`test_manila.sh`: a share made, mounted over NFS, written, read back and deleted; a second run of each changes nothing). The teardown has not been run.

**Load balancing** (`orphera apply` of `manifests/octavia_database.scala` on tst3, `octavia_rabbitmq.scala` on tst10 and `octavia_single_node.scala` on tst19, in that order; undone by `octavia_teardown.scala`, checked by `test_octavia.sh`) is Octavia with the
Amphora provider on tst19: the API (9876), the worker, the health manager and housekeeping as Kolla containers. Each load balancer is a small VM
running HAProxy, booted by Nova from an image tagged `amphora`. The controller reaches the amphorae on the VXLAN network `lb-mgmt-net`
(192.168.200.0/24, project `service`) through a port, `o-hm0`, that the playbook plugs into `br-int` on tst19; the amphorae send their
heartbeats to the health manager at that port's address. The playbook downloads the Octavia project's **test** amphora image on tst19 (if
tst19 cannot reach tarballs.opendev.org, put the file at `/var/lib/orphera/octavia/amphora.qcow2`), makes the certificate authorities with
openssl (kept in `/etc/kolla/octavia/certs`; the passphrase is the secret `octavia/ca-passphrase`) and checks itself with a real load balancer, made again only when its stamp changes. The descriptions replaced the cluster playbook and have been run on the lab (`test_octavia.sh` 18 of 18; the teardown has not).
After it is up, with the CLI (`python-octaviaclient`), on a tenant network with a subnet:

    source ~/.config/openstack/admin-openrc.sh
    openstack loadbalancer create --name lb1 --vip-subnet-id <subnet>
    openstack loadbalancer show lb1          # wait for provisioning_status ACTIVE (a few minutes: it boots a VM)
    openstack loadbalancer listener create --name l1 --protocol HTTP --protocol-port 80 lb1
    openstack loadbalancer pool create --name p1 --lb-algorithm ROUND_ROBIN --listener l1 --protocol HTTP
    openstack loadbalancer member create --subnet-id <subnet> --address <backend ip> --protocol-port 80 p1

Users other than admin need the role `load-balancer_member` in their project (the playbook creates the roles). A floating IP can be
attached to the load balancer's VIP port. The Octavia images need `orphera-kolla-build sources refresh` and a build of `octavia-api
octavia-worker octavia-health-manager octavia-housekeeping` on tst21 (an existing `/etc/kolla-build/images.txt` is not rewritten; add the
four names), or they come from quay.io. Not set up: the Horizon dashboard for Octavia, TLS-terminated listeners (Barbican), active-standby
topology, availability zones. The playbook and its test have not been run.

**Kubernetes as a service** (`manifests/capi_management_cluster.scala`, a cluster playbook, then `orphera apply` of `magnum_database.scala` on tst3,
`magnum_rabbitmq.scala` on tst10 and `magnum_single_node.scala` on tst23; undone by `magnum_teardown.scala` and `capi_management_cluster_teardown.scala`,
checked by `test_magnum.sh`) is Magnum with the Cluster API Helm driver. The first playbook makes a
single-node k3s management cluster with Cluster API and the OpenStack provider; the Magnum description runs magnum-api and magnum-conductor, registers them in
Keystone, uploads a Kubernetes node image, and makes the flavor `orphera.k8s` and the template `orphera-k8s`. It makes a test cluster only when its stamp
changes (the configuration, the driver or the image choice), so a repeated run does not build one; the descriptions have been run on the lab (`test_magnum.sh` 17 of 17; the teardown has not). It needs Octavia (every cluster's API
load balancer is an amphora) and compute capacity for a control-plane node, a worker and an amphora. With the CLI (`python-magnumclient`):
`openstack coe cluster create demo --cluster-template orphera-k8s --master-count 1 --node-count 1 --keypair orphera-magnum`; when it is
`CREATE_COMPLETE`, `openstack coe cluster config demo` writes a kubeconfig. Two settings matter in this lab: the template's DNS server
(`MAGNUM_DNS`, default 192.168.1.70) has to resolve the Keystone name, and the addon provider is pinned to 0.15.1 (see the CHANGELOG).

**Telemetry** (descriptions applied with `orphera apply` in this order: `manifests/telemetry_database.scala` on tst3, `telemetry_rabbitmq.scala` on tst10, `telemetry_prometheus.scala` on tst7, `telemetry_compute.scala` on tst17 and tst18, `telemetry_single_node.scala` on tst24; undone by `telemetry_teardown.scala`, checked by `test_telemetry.sh`) is Ceilometer and Aodh
on a new VM, tst24 (`config/tst24.yaml`, 10.10.5.36), with the existing Prometheus on tst7 as the metrics store; Gnocchi is not used. The Ceilometer
central agent (tst24) and the compute agents (tst17, tst18, reading libvirt) poll every 60 s and expose what they collect themselves in Prometheus format on port 9101 (`[polling] enable_prometheus_exporter`; no
notification agent, no pipeline.yaml). Prometheus scrapes the three exporters as `job="ceilometer"`, with a target per node, through `/etc/prometheus/scrape.d/openstack-telemetry.yml`, which `scrape_config_files` in `prometheus.yml` names (needs Prometheus 2.43 or later;
`observability_stack.scala` and `observability_extended.scala` now write that line, so re-running them keeps the job). The series names are Ceilometer's own; the playbook prints the names it finds. Aodh runs
PromQL alarms against that Prometheus, whose address the Aodh containers get in `PROMETHEUS_HOST` and `PROMETHEUS_PORT` (the library the
evaluator uses reads it from nowhere else; the playbook also registers it in the Keystone catalog as service type `prometheus`). Run on the lab: `test_telemetry.sh` 22 of 22 (the descriptions); the teardown has not been run; only the image and volume
metrics (`ceilometer_image_size`, `ceilometer_volume_size`) have been seen so far, the instance metrics appear once a VM runs on tst17 or tst18:

    source ~/.config/openstack/admin-openrc.sh
    openstack alarm create --name mem-high --type prometheus --query 'ceilometer_image_size > 1000000000' \
      --comparison-operator gt --threshold 0
    openstack alarm list

Not set up: the Ceilometer notification agent and the Aodh listener, which
need the services to publish notifications (`[oslo_messaging_notifications] driver = messagingv2` in each service), so there are no event alarms
and no event data yet; billing (the Prometheus publisher sends no timestamps). The Ceilometer and Aodh images need `orphera-kolla-build sources
refresh` and a build of `ceilometer-central ceilometer-compute aodh-api aodh-evaluator aodh-notifier` on tst21, or they come from quay.io. The
playbook and its test have not been run.

**Trove** (`manifests/trove_database.scala` on tst3, `trove_rabbitmq.scala` on tst10 and `trove_single_node.scala` on tst25, descriptions applied with `orphera apply` in that order, undone by `trove_teardown.scala`, checked by `test_trove.sh`) is database as a service on a new VM,
tst25 (`config/tst25.yaml`, 10.10.5.37): the API (8779), the taskmanager and the conductor as Kolla containers, a `trove` database on Galera and
the RabbitMQ vhost `trove` on tst10. A database instance is a Nova server (booted from the Trove guest image) whose guest agent runs MySQL as a
container; the guests reach RabbitMQ and Docker Hub over the `provider` network (`TROVE_MGMT_NETWORK` names another network). The playbook makes the
user `trove` and the service type `database` in Keystone, and, in project `service`, the security group `trove-mgmt` and the keypair `trove-mgmt`
(its private key is in `/var/lib/orphera/trove/trove-mgmt.pem` on tst25). This is part one: it installs the service and checks it through the API
(`sudo orphera-trove-api check` on tst25). The second part, `manifests/trove_guest_image.scala` (tst21) and `manifests/trove_datastore.scala` (tst25), descriptions applied with `orphera apply` in that order (undone by `trove_guest_image_teardown.scala`, checked
by `test_trove_guest.sh`), builds the guest image on tst21 with diskimage-builder (an Ubuntu noble image with the guest agent and Docker; `trovestack`'s
elements from the Trove `stable/2025.1` source, `DEV_MODE=false`), uploads it to Glance with the tags `trove` and `mysql`, makes the flavor
`orphera.trove` (1 vCPU, 2048 MB, 10 GB) and registers the datastore `mysql` with `trove-manage`. The version is `8.0.29` (`TROVE_MYSQL_VERSION`
chooses another MySQL 8.0 version; the name is also the tag of the Docker image the guests pull). The image is built once;
`TROVE_REBUILD_IMAGE=1` builds it again. A database is then `openstack database instance create NAME orphera-trove --size 1 --datastore mysql
--datastore-version 8.0.29`. Backups to Swift, replication and the dashboard are not set up. The Trove images need `orphera-kolla-build sources refresh` and a build of
`trove-api trove-conductor trove-taskmanager` on tst21 (an existing `/etc/kolla-build/images.txt` is not rewritten; add them by hand), or they come
from quay.io. `python-troveclient` is in `utils/openstack-client-setup.sh`. Run on the lab: `test_trove.sh` 12 of 12 (the descriptions); `test_trove_guest.sh` 9 of 9 (run before this part was migrated; the descriptions have not been run on the lab yet); the teardown has not been run.

**Keycloak** (three parts, in this order: `manifests/keycloak_tls.scala`, a cluster playbook that signs the certificate on tst6; then `orphera apply` of `keycloak_database.scala` on tst3 and `keycloak_single_node.scala` on tst26; undone by `keycloak_teardown.scala`, checked by `test_keycloak.sh`) is an OpenID Connect
identity provider on a new VM, tst26 (`config/tst26.yaml`, 10.10.5.38), with Keystone federated to it: a user in Keycloak's realm `openstack` gets
an OpenStack token. One container from `quay.io/keycloak/keycloak:26.8.1` (`KEYCLOAK_IMAGE` sets another reference; it is pulled through the
Kolla cache), HTTPS on 8443 with a certificate signed by Keystone's test CA (the request goes to tst6 and the certificate comes back; the key stays
on tst26), the management interface with `/health/ready` on 9000, plain HTTP off, the database `keycloak` on Galera (`db-pool-max-lifetime` 20 s,
below haproxy's 30 s idle timeout). It runs `kc.sh start`, which rebuilds for MariaDB at each start (about half a minute; no image build).
Admin console: `https://tst26.ljalbinson.com:8443/admin/`, user `admin`, password `orphera secrets get keycloak/admin` (Keycloak calls it a
temporary admin; it is made only on an empty database, so rotating the secret later does not change it).

The Keystone half is in `keystone_single_node.scala`: its vhost loads mod_auth_openidc from the Kolla image and checks bearer tokens on
`/v3/OS-FEDERATION/identity_providers/keycloak/protocols/openid/auth` against the realm's keys, and `[auth] methods` includes `openid`. Run it
again before the first Keycloak build (`keycloak_tls.scala`'s first stage stops, saying so, if tst6 does not have it yet). The helper
`orphera-keycloak-api` on tst26 makes the rest: in Keycloak the confidential client `keystone` (direct access grants on, a `groups` claim),
the three groups and the test users below; in Keystone the domain `keycloak`, the project `keycloak-demo`, the groups the mapping uses,
the identity provider `keycloak` (remote id = the realm's issuer), the mapping `keycloak-mapping` (`preferred_username` becomes the user
name; the Keycloak groups decide the Keystone groups, see below) and the protocol `openid`. `sudo orphera-keycloak-api check` logs every
test user in end to end; `sudo orphera-keycloak-api openrc [kcdemo|kcadmin|kcreader]` prints the environment for the CLI's
`v3oidcpassword` plugin.

Single sign-on (WebSSO): Horizon's login page offers "Keycloak (realm openstack)" beside Keystone credentials, and Skyline's offers
OpenID. The dashboard sends the browser to Keystone's websso path; mod_auth_openidc in Keystone's vhost (an OpenID Connect client of
Keycloak, client `keystone`, `OIDCRedirectURI https://tst6.ljalbinson.com:5000/redirect_uri`, the new secret `keystone/oidc-crypto`)
sends it to Keycloak's login page and back, and Keystone posts the token to the dashboard, but only to an address in
`[federation] trusted_dashboard`: `https://tst13.ljalbinson.com:8080/auth/websso/` and
`https://tst13.ljalbinson.com:9999/api/openstack/skyline/api/v1/websso`. Both dashboards are on HTTPS for this: the page Keystone
answers with is HTTPS, and browsers refuse to post a form from it to a plain-HTTP address (Safari stops at "Please wait..." without
saying why). So open the dashboards by those names (not by address or short
name), and make the browser trust the test CA (`~/.config/openstack/keystone-ca.crt` on scala0), since it now visits tst6 and tst26 over
HTTPS. Keystone writes its own `sso_callback_template.html`. Skyline 8.x uses the protocol-wide websso path, for which Keystone finds the
identity provider from `[federation] remote_id_attribute`. `sudo orphera-keycloak-api sso-check [horizon|skyline|all]` on tst26 does
the whole browser flow (a fresh cookie jar, the redirects, Keycloak's login form, the token post) and asks the dashboard who is signed in.
Order: keystone_single_node, horizon_single_node, skyline_single_node, then keycloak_tls, keycloak_database and keycloak_single_node (for the helper), then test_keycloak.sh. The description keeps `keycloak.conf` and the unit as declared files and runs the realm, the Keystone objects and the login check only while their read-only checks (`realm-ok`, `federated-ok`, `check`) fail, so a second run changes nothing. It was a cluster playbook; the descriptions passed `test_keycloak.sh` on the lab on 2026-11-20 (16 of 17 on the first run; the one failing guard was fixed and a second apply changes nothing). The teardown has not been run.
Run on the lab: both dashboards sign `kcdemo` in through Keycloak (`sso-check all`, and from Chrome and Safari on a Mac that
trusts the test CA). Horizon keeps its sessions in files on the server: a single sign-on session is too big for a cookie. mod_auth_openidc sends only browser-like
requests (`Accept: text/html`) on to Keycloak and answers others with 401, so a script that follows the flow must send those headers.
Keycloak groups decide what a federated user may do: the token carries a `groups` claim (group names), mod_auth_openidc
passes it to Keystone as `OIDC-groups` with `;` between values (`OIDCClaimDelimiter`, as Keystone's mapping splits on it), and the
mapping puts the user in the matching Keystone groups of domain `keycloak`:

| Keycloak group | Keystone group | Role |
|---|---|---|
| `openstack-admins` | `keycloak-admins` | `admin` on project `admin` (domain Default): cloud admin |
| `openstack-members` | `keycloak-members` | `member` on `keycloak-demo` |
| `openstack-readers` | `keycloak-readers` | `reader` on `keycloak-demo` |

A user in none of them is not mapped and Keystone refuses them. Add a user to a group in Keycloak's admin console (realm
`openstack`, Users, Groups) and their next login has the access; a change to the table is `GROUP_MAP` in the helper, then the
playbook again. Test users: `kcadmin`, `kcdemo`, `kcreader` and `kcnogroup` (secrets `keycloak/kcadmin`, `keycloak/demo-user`,
`keycloak/kcreader`, `keycloak/kcnogroup`); `sudo orphera-keycloak-api openrc kcadmin` gives the CLI environment for one of them.
`check` logs each in and checks the roles, that only `kcadmin` may list users, and that `kcnogroup` is refused.

Logging out of Horizon ends the Keycloak session too: Horizon's Apache sends the browser from its logout to
`https://tst6.ljalbinson.com:5000/redirect_uri?logout=<Horizon's login page>`, where mod_auth_openidc ends its own session and then
Keycloak's (its end-session endpoint, with the id token), and Keycloak returns the browser to the login page, so the next single
sign-on asks for the password again. Keystone accepts only tst13's dashboard addresses there (`OIDCRedirectURLsAllowed`), and the
Keycloak client lists them as `post.logout.redirect.uris`. Skyline's logout ends only Skyline's session (its console logs out in the
browser's script, which has no place to send the browser on). Not set up: Skyline's logout of Keycloak, mapping Keycloak groups to projects made on demand from Keycloak claims, and a second Keycloak node. Run on the lab: `test_keycloak.sh` 12 of 12, and
`openstack token issue` as `kcdemo` from scala0 with the rc file from `openrc` (`ssh localadmin@tst26 sudo /usr/local/sbin/orphera-keycloak-api
openrc > ~/keycloak-openrc.sh`, mode 600). Keycloak 26.8 refuses a wrong password with HTTP 400 and `invalid_grant`, not 401. A federated
user's id in Keystone is a 64-character hash of the identity provider and the user name, not a UUID.

**Skyline** (`manifests/skyline_database.scala` then `manifests/skyline_single_node.scala`, descriptions applied with `orphera apply` after `dashboard_tls.scala`, undone by `skyline_teardown.scala`, checked by `test_skyline.sh`) is the Skyline dashboard on tst13,
beside Horizon: `https://tst13.ljalbinson.com:9999/`, log in as `admin` with domain `Default`. It is one container from the image the Skyline project
documents (`docker.io/99cloud/skyline:latest`; `SKYLINE_IMAGE` sets another reference), not a Kolla image, so tst21 does not build it and tst13 needs
Docker Hub. The image runs the API server and the nginx in front of it, and writes nginx's configuration from the Keystone catalog each time it starts,
so apply the description again after registering a new service (it restarts the container when the catalog's public endpoints changed). The database
`skyline` is on Galera, the Keystone user `skyline` (role admin, project `service`) is made for you, and the monitoring pages read the Prometheus on
tst7. The image has no MySQL driver, so PyMySQL is installed into `/var/lib/orphera/skyline/pylib` with the image's own Python. The console is served
over HTTPS by the image's own nginx (`SSL_CERTFILE`, `SSL_KEYFILE`) with the node's certificate, which Horizon shares, so `ssl_enabled` is
true in `skyline.yaml` (over plain HTTP it would drop the session cookie). Run on the lab: `test_skyline.sh` 10 of 10. In this build
(skyline-console 8.1.0.dev39) the Monitor Center has no entry in the left menu, but its pages work when opened by address, with the Administrator
view on: `https://tst13.ljalbinson.com:9999/monitor-center/physical-node-admin` shows the node_exporter data from tst7 (CPU, memory, disk and
file systems per node); `/monitor-center/overview-admin` expects other exporters and shows zeros here.

**Object storage** (`manifests/rgw_single_node.scala`, a description applied with `orphera apply`, undone by `rgw_teardown.scala`, checked by `test_rgw.sh`) is the Ceph RADOS Gateway with
Keystone as its identity service. It is a cephadm service on the existing Ceph cluster (one daemon on tst0, `http://10.10.5.12:8080`), so it needs
no new VM and no Kolla image. Both APIs authenticate against Keystone: **Swift** with an ordinary token (the catalog lists service type
`object-store`; users need the role `member` or `admin` in their project), and **S3** with the EC2 credentials Keystone issues (service type `s3`;
use path-style addressing and region `us-east-1`). After it is up, with the CLIs (`python-openstackclient` and `python-swiftclient`):

    source ~/.config/openstack/admin-openrc.sh
    openstack container create demo
    openstack object create demo hello.txt
    openstack object list demo
    openstack ec2 credentials create        # access key and secret for an S3 client
    aws --endpoint-url http://10.10.5.12:8080 s3 ls   # with those keys

Each project gets its own namespace (implicit tenants). The RGW options and the service password are kept in Ceph's configuration database (set with
`ceph config set client.rgw.orphera`), and the daemon is restarted only when they change. `rgw_teardown.scala` keeps the RGW pools and their data;
`RGW_PURGE_POOLS=yes` deletes them. Not set up: a second daemon or a load balancer, TLS on the gateway, quotas, multisite, and the use of object
storage by Glance or Cinder backup. Run on the lab: `test_rgw.sh` 10 of 10; the teardown has not been run.

**Building the images from source** (`manifests/kolla_build.scala`, a description applied with `orphera apply`, undone by `kolla_build_teardown.scala`, checked by `test_kolla_build.sh`)
sets up tst21 as a builder, so the OpenStack containers do not have to come from quay.io. It keeps four caches: the OpenStack source
tarballs for each project (`stable-2025.1`, from tarballs.opendev.org, served on port 8081), a devpi mirror of PyPI (3141), the apt cache on
tst11, and the Ubuntu base image in its own registry (5000). A rebuild downloads only what changed. On tst21:

    orphera-kolla-build status                   # what is cached and built
    orphera-kolla-build sources refresh          # fetch newer source tarballs (only changed ones download)
    orphera-kolla-build build [--refresh] [image ...]   # build and push; no names = /etc/kolla-build/images.txt

From scala0: `orphera run sudo orphera-kolla-build build --nodes tst21`. A build uses the tarballs in the cache and nothing newer
until you refresh; `/srv/kolla-sources/MANIFEST` and `/var/lib/orphera/kolla-build/last-build.txt` record their checksums. Built images
are pushed as `tst21.ljalbinson.com:5000/openstack.kolla/<name>:2025.1-ubuntu-noble`, the same name the playbooks pull from quay.io; the
playbooks point podman at tst21 first, then tst9, then quay.io, so an image that has not been built is taken from quay.io as before. The
description and its test pass on the lab, including a build of keystone from the cached sources that a node then pulled; the
rest of the image list has not been built yet, so it may still need adjustments to the kolla-build options (see the header of
the description).

Separately, `manifests/apt_cache.scala`, a description (`orphera apply apt_cache.scala`), builds an apt package cache
(apt-cacher-ng on tst11) and `manifests/apt_cache_clients.scala`, a description
(`orphera apply apt_cache_clients.scala`), points the Ubuntu nodes at it. Nodes check the cache with a small auto-detect script and
fetch directly when it is down, so nothing depends on it. `test_apt_cache.sh`
proves a package is fetched from the mirror once and served from the cache to a
second node.

Likewise `manifests/rpm_cache.scala` (also a description) builds an rpm package cache on tst12: an
nginx caching mirror (port 8080) of the Rocky and EPEL download hosts. A mirror
rather than a proxy, because Rocky repositories are fetched over HTTPS, which a
plain proxy cannot cache. `manifests/rpm_cache_clients.scala`, a description
(`orphera apply rpm_cache_clients.scala`), gives the Rocky node (tst8) a repository file listing the cache first and the official host
second, so dnf falls back to the internet when tst12 is down; package signatures
are still checked. `test_rpm_cache.sh` proves a package is fetched once (MISS) and
then served from the cache (HIT) and that dnf works with the cache stopped.

`test_mariadb_galera.sh` and `test_vip_failover.sh` cover the database layer
(including a forced VIP failover). `test_cinder.sh` creates a real volume and
checks that it appears, and is removed, as an RBD image in the Ceph `volumes`
pool. `test_glance.sh` does the same for an image in the `images` pool.

`utils/openstack-client-setup.sh` creates a virtualenv with
`python-openstackclient` outside the repository (`~/.venvs/openstack`), fetches
Keystone's test CA, and writes `~/.config/openstack/admin-openrc.sh`:

    source ~/.config/openstack/admin-openrc.sh
    openstack token issue
    openstack volume service list
    deactivate-openstack

`utils/openstack-minimal-env.sh` then builds a small working environment with those clients and boots Ubuntu 26.04 in it:
a project and user (`demo`, password in the secret store as `demo/user-password`), the Ubuntu 26.04 cloud image
(downloaded, checksum verified, uploaded to Glance), a flavor, the flat provider network and its subnet, a security group
for SSH and ping, a key pair and a server. With the L3 agent present (the default) the server is on a VXLAN tenant
network behind a router, with a floating IP from the provider network, which the script marks external;
`NETWORKING=flat` puts the server straight on the provider network instead. It is safe to re-run, and
`utils/openstack-minimal-env.sh down [--all]` removes it (switching modes needs `down` first). While the provider
network exists, the CirrOS boot test cannot make its own flat network.

Worth knowing:

- **Test credentials are hard-coded** in the manifests (admin, database,
  RabbitMQ, the Ceph `client.cinder` key) by project convention. This is test
  infrastructure; do not reuse any of it for anything real.
- **Ceph cipher compromise.** Ceph 19.2.6 and later (CVE-2025-30156) accepts
  only the new `aes256k` cephx cipher by default, but the Kolla images carry
  Ubuntu's Ceph 19.2.3 client, which only knows the older `aes`. The
  `cephadm_install.scala` playbook therefore runs
  `ceph mon set auth_allowed_ciphers aes,aes256k`, and `cinder_single_node.scala`,
  `glance_single_node.scala` and `manila_ceph.scala` do so while their
  own key is an `aes` one (`CephKeys.allowCiphersFor`). To end the compromise:
  `ceph_client_upgrade.scala` gives the services and the compute hosts Ceph's
  20.2.5 client, then `ceph_key_rotation.scala` rotates `client.cinder`,
  `client.glance` and `client.manila` to `aes256k`, re-applies their descriptions and
  `nova_compute.scala`, and sets the monitors to `aes256k` only, unless another
  client (such as `client.k8s`, whose kernel RBD client needs `aes` before
  Linux 7.0) still has an `aes` key.
- **Kolla specifics learned the hard way:** `keystone-manage fernet_setup`
  switches to the image's `keystone` user, so the host key directories must be
  owned by that uid; the image's Apache has `mod_ssl` but does not load it;
  `kolla_start` adds `-DFOREGROUND` itself; and services configured with
  `log_dir` log only to files unless `use_stderr = true` is also set.
- **Glance** (tst13) is a single `glance-api` container with the RBD store; it needs no
  message bus. Its teardown also removes it from Keystone.
- **Placement** shares tst13 with Glance (a small stateless Apache + mod_wsgi API with its own
  database); `test_placement.sh` creates and deletes a resource provider.
- **Horizon** (the dashboard) is at `https://tst13.ljalbinson.com:8080/` after
  `manifests/test_horizon.sh` (HTTPS with a certificate for tst13 from Keystone's test CA, in `/etc/orphera/tls` there,
  shared with Skyline; the browser must trust that CA); sign in as `admin` (domain Default) with the Keystone admin
  password. It keeps no database; sessions are signed cookies. The test performs a real login.
  The Project dashboard needs a compute service in the Keystone catalog, so it works once Nova
  (`test_nova.sh`) is registered, and Overview and Network need Neutron (`test_neutron.sh`).
- **Nova** (control plane only) is at `http://tst14.ljalbinson.com:8774` after
  `manifests/test_nova.sh`: API (Apache + mod_wsgi), scheduler, conductor and the noVNC proxy, with
  databases `nova_api`, `nova`, `nova_cell0` on Galera and its own vhost on the RabbitMQ on tst10.
  Servers are booted on the compute nodes below; the Nova test itself only creates and deletes a
  flavor. nova.conf carries `[glance] cafile` (Keystone's CA), so after upgrading from an older
  copy re-apply `nova_single_node.scala` once, or server creates fail with HTTP 500.
- **Neutron** is at `http://tst19.ljalbinson.com:9696` after `manifests/test_neutron.sh`:
  neutron-server, the Open vSwitch agent, the DHCP agent and the L3 agent on one node. Tenant
  networks are VXLAN (VNI 1-1000); the tunnel endpoints are the nodes' management addresses
  (UDP 4789 between tst19, tst17 and tst18), so tenant ports have an MTU of 1450. The flat network
  on the physical network `provider` (OVS bridge `br-provider`, whose port is tst19's second NIC;
  the playbook removes the address that NIC had) is the external network: routers get their
  gateway address and floating IPs from it, and the L3 agent on tst19 does the NAT. It must be
  marked external. There is no metadata agent: instances use a config drive. After applying it,
  re-apply `nova_compute.scala` (a description, as is `nova_compute_discover.scala`) so the compute nodes get the VXLAN settings, and `nova_single_node.scala`
  once so Nova's config gets the `[neutron]` section. The external network: `openstack network create
  --external --share --provider-network-type flat --provider-physical-network provider provider`, then
  a subnet on it (or `openstack network set --external <name>` for one that exists). A tenant
  network with a router and a floating IP: `utils/openstack-minimal-env.sh` builds one.
- **Compute nodes** tst17 and tst18 (`manifests/test_nova_compute.sh`): nova-compute with
  `virt_type = kvm` (needs nested virtualization on gs2 and `host_type: host-passthrough`),
  libvirt/QEMU from apt, and the Neutron Open vSwitch agent; the second NIC becomes the provider
  port as on tst19. Instances use a config drive (no metadata agent). The test boots a CirrOS
  instance on a temporary flat network with DHCP (10.10.6.0/24, pool .200-.220) and removes it.
  The node helper `orphera-compute-api` (`compute-up`, `ovs-up`, `hypervisors`, `boot-test`,
  `boot-cleanup`) is installed on both nodes; `KEEP_BOOT=1` leaves the test instance behind for
  inspection. Two descriptions, applied in this order: `nova_compute.scala` (tst17 and tst18, in parallel;
  each node's name and management address come from the inventory) and `nova_compute_discover.scala` (tst14,
  maps the hosts into cell1). Teardown: `nova_compute_teardown.scala`, which also removes the node's
  nova-compute service and Neutron agents. The test passed 29 of 29 on the lab; the teardown has not been run.
- **Utilities** in `utils/`: `list-vms.sh [--nodes|--hypervisor hv,...] [--node-groups g,...] [--exclude-nodes vm,...]` lists every VM on each hypervisor (or the hypervisors named, or just the VMs of the inventory groups, under the hypervisors that have them) with state,
  vCPUs and memory; `scan-vm-sizes.sh [vm...]` compares each VM's CPU and memory in its config file, in libvirt
  and inside the running guest, and exits 1 on a difference; `hv-memory.sh [--nodes hv,...] [--vms]` shows each
  hypervisor's RAM against the memory given to its running VMs and to all its defined VMs, the ZFS cache's limit and
  size, what is in use and swap, marks OVER a hypervisor whose running VMs and cache limit together exceed its RAM,
  and with `--vms` lists every VM largest first (default: the inventory group `hypervisors`); `start-vm.sh <vm>...` starts VMs, finding each one's hypervisor and domain name in
  its `config/<vm>.yaml` (a shut-off VM is started, a paused one resumed, a running one left alone; a
  failed start is tried again after 5 s, up to `--retries N` more times, default 3, and before each start
  stale Open vSwitch `vnetN` ports with no device are removed, as `kvm_vm_start.scala` does; it
  does not wait for the guest, `manifests/kvm_vm_start.scala` does); `stop-vm.sh [--wait s] [--force] <vm>...`
  shuts a VM down with `virsh shutdown` and waits until it is off (`--force` powers it off if it has not
  shut down in time); `reboot-vm.sh [--soft | --hard] <vm>...` reboots a VM from the hypervisor, for a
  guest whose agent or SSH is not answering (`--soft`, the default, is `virsh reboot`; `--hard` shuts the VM down,
  waits, and starts it again, with `--wait` and `--force` as for `stop-vm.sh`). All three take
  `--node-groups g1,g2` and `--exclude-nodes a,b` as `vmctl.sh` does (`stop-vm.sh --node-groups k8s --exclude-nodes
  tst39`), and `--parallel N` to work on up to N VMs at a time, printing the results in command-line order; options
  may come anywhere among the VM names;
  `orphera zfs-backup-sets [--pool P] [--keep N] [-v] [--delete [--yes]]` (run on the machine with the backup pools, router0; it runs `zfs` there and needs no inventory; `utils/zfs-backup-sets.py` is the same tool in Python, kept for machines without the `orphera` CLI) lists the KVM backup sets `<pool>/kvm/<date>/<host>` and marks all but the newest N as OLDER; `--delete` shows what destroying those would do, `--yes` does it (the newest set of each host, in any pool, is always kept);
  `fping-nodes.sh --node-groups k8s [--exclude-nodes a,b] [--count N] [--alive | --unreachable] [--cluster-ip]` pings the nodes of
  those groups at once with fping (apt install fping) and prints one line per node in selection order;
  `manifests/kvm_vm_stop.scala` and `manifests/kvm_vm_reboot.scala` do the same as playbooks, for one VM per run
  (`--config config/<vm>.yaml`; `ORPHERA_VM_WAIT`, `ORPHERA_VM_FORCE=1`, and `ORPHERA_VM_MODE=soft|hard` for the
  reboot); the scripts stay, and are the way to do several VMs in one command;
  `vbmc-vm.sh add|remove|start|stop|list|power|bootdev` gives each VM an IPMI endpoint through VirtualBMC
  (installed on the hypervisors by `manifests/virtualbmc.scala`, undone by `virtualbmc_teardown.scala`, checked by `test_virtualbmc.sh`):
  the hypervisor's address, the VM's UDP port from the port table of its hypervisor, user `admin`, password in the secret `vbmc/password`. `vbmc-vm.sh
  power tst17 off` and `ipmitool -I lanplus -H gs2.ljalbinson.com -p 6247 -U admin -E chassis power status` (password in
  `IPMI_PASSWORD`) work the same way, and so does OpenStack Ironic's ipmi driver; power, reset and boot device only, no serial-over-LAN.
  The port tables are `config/bmc-ports/<hypervisor>.yaml`, one per hypervisor, kept in git with `orphera bmc-port`:
  `allocate <vm>` (the lowest free port of the VM's hypervisor, 6230-6999 by default), `release <vm>`, `move <vm> <hypervisor>`,
  `list`, `port <vm>`, `check` (each table against the endpoints VirtualBMC runs and the configs; read-only) and `import <hypervisor>`
  (a table from the endpoints running there now, ports unchanged). The actions that change a file leave it for you to commit and
  refuse while it has uncommitted changes; `orphera validate-schemas` checks the tables (`schemas/bmc-ports.schema.json`, a port once
  per hypervisor, a VM in one table, its config naming that hypervisor) and `orphera db load` copies them into the database
  (`schemas/mariadb/003-bmc-ports.sql`). `vbmc-vm.sh add`, `power` and `bootdev` refuse a VM with no port; `add --all` adds every VM in
  the tables. See docs/IRONIC-DESIGN.md, section 5a;
  `ilo.py status|on|off|shutdown|reset|soft-reset <ilo>...` powers a physical HPE ProLiant (DL385p and other iLO 4 servers) on and
  off, and resets it, through its iLO, with nothing to install (Python standard library, the iLO's Redfish API, or its older
  HP REST API on iLO 4 firmware that has no Redfish). `off` and `reset` are the hard ones (power cut, restart at once);
  `shutdown` and `soft-reset` ask the OS to shut down (ACPI), `soft-reset` then powering the server on again, and neither
  ever cuts the power if the OS does not answer. Login: `--user` (default `Administrator`); the password of each iLO is the Orphera secret
  named after it as typed (`ilo.py status ilo-tst50` reads the secret `ilo-tst50`; store it with `echo 'password' | orphera secrets set
  ilo-tst50`), or `ILO_PASSWORD`, `--password-file` or `--secret NAME` instead; an iLO's self-signed certificate needs `--insecure` or `--cacert`. The destructive
  actions ask for `yes` (`--yes` skips it); `--dry-run` shows the request and sends nothing; it waits for the new state
  (`--timeout`, `--no-wait`). `make check-ilo` tests it against a mock iLO. The same tool is in the command line as `orphera ilo <action> <ilo>...` (`orphera ilo --help`), built on a Scala client that playbooks can use; `make test` runs its `IloCheck`;
  `os10.py` reads and changes a Dell OS10 switch (S5148F-ON and others) through its RESTCONF API, with nothing to install (and as `orphera os10 <command> <switch> ...` in the command line, built on a Scala client that playbooks can use):
  `interfaces`, `vlans`, `vlan`, `port`, `get`, `operations`, `schema` and `backup` only read; `set-description`, `set-mtu`,
  `set-speed`, `set-mode`, `vlan-create`, `vlan-delete`, `vlan-add`, `vlan-remove` change the running configuration (each shows
  old and new, asks for `yes`, has `--dry-run` and reads the result back) and `save` copies it to the startup configuration.
  The password is the Orphera secret named after the switch as typed. How to enable RESTCONF, every command, login,
  certificate options and what was learned on a real switch: [docs/OS10.md](docs/OS10.md). `make check-os10` tests it against a mock switch.
  `move-vm.sh [--dry-run] [--yes] [--delete-source] <vm> <hypervisor>` moves a VM that was provisioned on ZFS
  (`kvm_zfs_vm_provision.scala`) to another hypervisor: it checks both ends, shuts the guest down, sends a ZFS snapshot of
  `tank/kvm/<hypervisor>/<vm>` with `zfs send | nc | zfs receive`, compares file names and sizes, defines the domain on the
  destination (same UUID and MACs), undefines it on the source, changes `hypervisor:` in the VM's config file, starts it
  and waits for its agent; a failure before the source is undefined is rolled back; Scala Native versions of
  the VM scripts are described [below](#scala-native-versions-of-the-vm-scripts);
  `trace-dhcp.sh` captures DHCP on the provider NICs of tst17, tst18 and tst19
  while a test instance boots, to show where packets are lost; `check-guest-dhcp.sh <ip> <mac>
  <network-id>` proves a guest took its address (it answers ARP from the DHCP namespace on tst19;
  the guest console cannot show a late lease); `galera-cold-start.sh` brings the Galera cluster back
  after every node was stopped, bootstrapping from the node with the highest committed seqno
  (`--check` to see what it would do, `--bootstrap <node>` to override). The master build script
  runs it in its preflight.
  `manifests/galera_cold_start.scala` does the same as a playbook (`ORPHERA_GALERA_CHECK=1` to only
  report the plan, `ORPHERA_GALERA_BOOTSTRAP=<node>` to override), using `register:` on `run_command`
  to carry each node's state to the decision; the script stays until the playbook has been run on
  the lab.

## Example: upgrading the Ceph cluster (cephadm)

`manifests/ceph_upgrade.scala` is an `OrpheraScript` that upgrades the cephadm cluster on tst0-tst2 to a new
release (Squid 19.2 to Tentacle 20.2 on the lab, 2026-11-12) with cephadm's staged upgrade, deciding each next
step from what the cluster reports:

1. It resolves the image once to its digest (every stage uses that build), says how many daemons need it, and
   changes nothing if none do. Before the first stage the cluster must be healthy, no other upgrade may be
   running, and there must be a standby manager.
2. Stages, in the order cephadm enforces: managers, monitors, crash daemons on every host, the OSDs one host at a
   time, then everything else (MDS, RGW, NFS, exporters).
3. After each stage it waits until cephadm has finished it and the cluster is healthy again, printing cephadm's
   progress as it changes; if cephadm pauses (an image it cannot pull, a daemon that will not start), or refuses
   a stage, it stops with cephadm's own message.
4. At the end it checks `require_osd_release` names the new release, and sets it if cephadm has not.

| Setting | Meaning | Default |
|---|---|---|
| `CEPH_IMAGE` | image to upgrade to (a tag such as `:v20.2.5` pins a release) | `quay.io/ceph/ceph:v20` |
| `CEPH_ADMIN` | node that runs the `ceph` commands | `tst0` |
| `CEPH_IGNORE_HEALTH` | health checks treated as healthy, comma-separated; muted checks count as healthy too | none |
| `CEPH_ALLOW_WARN` | `yes`: start from HEALTH_WARN, and between stages wait for every PG to be active+clean instead | no |

    cephadm shell -- ceph orch upgrade check --image quay.io/ceph/ceph:v20 | grep target_version   # what v20 is now
    CEPH_IMAGE=quay.io/ceph/ceph:v20.2.5 orphera playbook manifests/ceph_upgrade.scala            # --resume after a failure

Health mutes did not last through the monitor upgrade, so name warnings that are known and accepted in
`CEPH_IGNORE_HEALTH` rather than muting them. The `cephadm` package on the hosts is not upgraded; `cephadm
shell` works with the new image. `cephadm_mon_rolling_upgrade.scala` is the older package-based monitor
upgrade and does not suit a cephadm cluster.

After an upgrade past 19.2.6 / 20.2.4, the OpenStack clients' `aes` cephx keys are reported as insecure
(the CVE-2025-30156 fix; see "Ceph cipher compromise" above). Two scripts end that:
`ceph_client_upgrade.scala` gives Cinder, Glance, Manila and nova-compute, and the compute hosts' QEMU, Ceph's
own client of the cluster's release (images built on tst21 with buildah and pushed to its registry under the
Kolla names and tags, which the nodes already try first), and then `ceph_key_rotation.scala` rotates their
keys to `aes256k` and sets the monitors to `aes256k` only. Run from the repository directory:

    orphera playbook manifests/ceph_client_upgrade.scala    # run on the lab 2026-11-12
    orphera playbook manifests/ceph_key_rotation.scala      # run on the lab 2026-11-13; Cinder, Glance, Manila off Ceph for a few minutes

After an upgrade, check NFS (Ganesha) left its grace period. The upgrade renamed Ganesha's member in its
grace database (`nfs.manila.0` before, `0` after on the lab, 2026-11-13), and the stale member, still marked
as needing grace, kept the server in grace: NFS clients could mount but every open for writing waited for
ever, and Manila's share test hung. Ganesha's log repeats `nfs_try_lift_grace` (or
`Attempt to lift grace failed`) instead of `NFS Server Now NOT IN GRACE`. The database should list only
the running daemon's member (`nodeid` in `RADOS_KV` in its `ganesha.conf`):

    cephadm shell -- ganesha-rados-grace --pool .nfs --ns manila dump
    cephadm shell -- ganesha-rados-grace --pool .nfs --ns manila remove <stale member>
    cephadm shell -- ganesha-rados-grace --pool .nfs --ns manila add <the daemon's nodeid>   # if it is missing

## Scala Native versions of the VM scripts

`vmctl.sh`, `start-vm.sh`, `stop-vm.sh`, `reboot-vm.sh`, `list-vms.sh`, `move-vm.sh`, `scan-vm-sizes.sh` and
`galera-cold-start.sh` also exist in Scala, compiled to native executables with Scala Native: `utils/vmctl`,
`utils/start-vm` and so on, the same name without `.sh`. They take the same arguments, print the same, send the same
scripts to the hypervisors and exit with the same codes, and start at once with no JVM. The shell versions stay and
are not changed by them. After `make orpheracli` both are reached by the plain name (`stop-vm --parallel 8 ...`), which
runs the native executable when it has been built and the shell script otherwise (see *Utility commands* in
[Installing the command line](#installing-the-command-line)).

```bash
make native-utils             # all eight, in one sbt run (needs sbt and clang); installed in utils/
make move-vm                  # just one (each has its own target)
make check-native-utils       # each against its shell version, with a stand-in orphera; no lab needed
utils/stop-vm --parallel 8 --node-groups k8s
```

The sources are a build of their own in `utils-native/` (a `shared` module for what `orphera-sources.sh` and
`vm-common.sh` give the scripts, and one project per executable), so the main build, `make test` and CI never need
the native toolchain. Each executable finds the checkout from its own location, so it must stay in `utils/`.
`make check-vmctl`, `check-move-vm`, `check-vm-scripts`, `check-galera-cold-start` and `check-scan-vm-sizes` run both
versions with the same arguments and compare standard output, standard error, exit code and every command sent to
the hypervisors. Where bash stops on a value that is not a number in its arithmetic (a config's `cpu: 4G`), a native
version says so in its own words.

Tab completion (`orphera-completion.bash`) covers these scripts under both names, with and without `utils/`: the
actions and options, VM names from the config files, hypervisor names, and group names for `--node-groups` (a
comma-separated list completes one name at a time). Installed by `make orpheracli` in `/etc/bash_completion.d` (Linux only) it is
read by every new shell; installed by the package as bash-completion's file for `orphera`, it is read the first time
`orphera` itself is completed in a shell, and only then completes these scripts.

The completion also covers `validate-schemas`, `db` (`load` and `export` with their options), `slim-catalogue`,
`zfs-backup-sets` (the pool names come from `zfs list`; `utils/zfs-backup-sets.py` completes the same options),
`nodes --protected` and `--unprotected`, and the prod scripts: `utils/prod-build.sh --from` and `--only` offer the
steps read from the script itself, `utils/prod-startup.sh --bootstrap` the control nodes of `config/prod-site.env`
(read as text, never run), and `prod-shutdown.sh`, `prod-cloud-test.sh`, `sync-never-reboot.sh` and `fping-nodes.sh`
their options. `utils/test-completion.sh` (`make check-shell-tools`) runs the completion functions on command lines,
and fails if a verb of the help text is not completed. It is for bash only; zsh is not covered.

## Example: parallel network throughput test (iperf3)

`manifests/iperf3_test.yaml` / `manifests/iperf3_test.scala` — a
smaller, non-Ceph example: tst1 and tst2 run `iperf3` clients
simultaneously against a self-hosted `iperf3` server on tst0 (star
topology, not full mesh between every pair). Demonstrates staged
node-subset targeting (install on all three, start the server on tst0
only, run clients on tst1+tst2 only) and genuinely parallel execution
within a stage.

Two things worth knowing if adapting this to a different target:

- A default `iperf3 -s` instance only serves one client at a time, so
  the server stage starts one instance per client, each on its own
  port — otherwise the second client just queues behind the first.
- The server is started with `systemd-run --unit=<name> --collect --
  <command>`, not `nohup ... &`. Backgrounding a never-exiting daemon
  with `nohup` inside a `RunCommand` task hangs the task until its own
  timeout kills it (`RunCommand` waits for the process tree/output to
  fully close, which a daemon that's meant to run forever never does)
  — `systemd-run` hands the process to systemd and returns immediately
  instead. This is a general pattern, not iperf3-specific: reach for
  `systemd-run` any time a playbook needs to start something meant to
  outlive the task that started it.

## Example: a file server for Linux and macOS

`manifests/file_server.scala` turns one Ubuntu or Debian node into a file server that Linux and macOS machines both use. It installs
Samba and sets up one share (`files`, in `/srv/files`) that the members of a `fileusers` group can read and write. macOS gets
Samba's `fruit` module, so Finder metadata and resource forks survive a copy, and Avahi, so the server shows up in Finder's
Network sidebar. It can also be a Time Machine destination.

```bash
FILE_SERVER_NODE=fs0 FILE_SERVER_USERS="alice bob" FILE_SERVER_TIMEMACHINE=yes orphera playbook file_server.scala
```

| Setting | Meaning | Default |
|---|---|---|
| `FILE_SERVER_NODE` | inventory name of the node | `fs0` |
| `FILE_SERVER_USERS` | who may use the share (space or comma separated) | `localadmin` |
| `FILE_SERVER_TIMEMACHINE` | `yes` adds a Time Machine share, `timemachine` in `/srv/timemachine` | no |

A user who has no account on the node gets one that cannot log in. Each Samba password is the secret `fileserver/<user>`, made at
random the first time (`orphera secrets get fileserver/alice` prints it; `orphera secrets set` before the first run chooses
one). The playbook checks the configuration with `testparm` before it restarts anything, then uses the share the way a client does:
it lists it, writes a file, reads it back and deletes it. Running it again changes nothing that is already right.

Clients: on macOS, Finder, *Go*, *Connect to Server* (Cmd-K), `smb://fs0.example.com/files`; for Time Machine, *System Settings*,
*Time Machine*, *Add Backup Disk*. On Linux, `sudo mount -t cifs //fs0.example.com/files /mnt/files -o username=alice,vers=3.0,uid=$USER`,
or `smb://fs0.example.com/files` in the file manager.

Not done: the disk (`/srv` is on the root filesystem unless a volume is mounted there first), quotas, backup of the share itself, and
hosts that use `dnf` (the package and service names differ).

## Example: a Lustre file system (tst43-tst50)

A Lustre file system `lfs0` (ldiskfs targets, LNet over TCP) on six Rocky Linux 9 VMs on 10.10.5.0/24:

| Node | Role | Targets |
|---|---|---|
| tst43 (10.10.5.55) | MGS + MDS, and the test client (`/mnt/lfs0`) | MGT, MDT0 (128 GB each) |
| tst44-tst47 (10.10.5.56-59) | OSS | two OSTs each, OST0000-OST0007 (128 GB each) |
| tst48 (10.10.5.60) | MDS | MDT1 (128 GB) |
| tst49 (10.10.5.61) | Ubuntu 24.04 client (`/mnt/lfs0`), `lustre_client.scala` | none |
| tst50 (10.10.5.62) | Rocky 9 client (`/mnt/lfs0`), built by `lustre_cluster_script.scala` | none |

Rocky 9, not 10: Lustre 2.17 builds its servers for EL9 only; EL10 servers come with Lustre 2.18. Which
disk holds which target is the `lustre_targets` var of each node in `inventory.yaml` (`<role>:<by-id path>`,
role `mgt`, `mdtN` or `ostN`), so adding an OSS is a config file, an inventory entry and a re-run.

With two MDTs (DNE), new directories go on MDT0 unless placed otherwise: `lfs mkdir -i 1 <dir>` puts a
directory on MDT1, and `lfs mkdir -c 2 <dir>` stripes one over both, spreading its files' metadata. Both
need root on the client. MDT0 is mounted before the other MDTs.

A Rocky 9 node in `LUSTRE_CLIENTS` that has no targets (tst50) gets Whamcloud's client packages
(`lustre-client`, `kmod-lustre-client`) instead of the server ones, and the same kernel, reboot and LNet
stages as the servers: the newest installed kernel with the Lustre modules becomes the default and is
version-locked with them; if no installed kernel has them, the kernel they were built for is installed,
from the Rocky vault when it has left the current repositories. SELinux is left as it is on clients.

    # once: the Rocky 9 cloud image on the hypervisors the VMs go on
    orphera run sh -c 'cd /var/lib/libvirt/boot && { [ -e Rocky-9-GenericCloud-Base.latest.x86_64.qcow2 ] || curl -fsSLO https://dl.rockylinux.org/pub/rocky/9/images/x86_64/Rocky-9-GenericCloud-Base.latest.x86_64.qcow2; }' --nodes gs1,gs2,gs3,st0
    manifests/par-mk-new-and-empty.sh -q -j 7 tst43 tst44 tst45 tst46 tst47 tst48 tst50
    orphera playbook manifests/lustre_cluster_script.scala      # build (repeatable)
    manifests/test_lustre.sh                                     # teardown, build, checks (wipes the disks)
    orphera playbook manifests/lustre_teardown.scala            # unmount and wipe; packages stay

    # Ubuntu client, once the servers are built
    manifests/par-mk-new-and-empty.sh -q tst49
    orphera playbook manifests/lustre_client.scala              # build the client, mount (repeatable)
    manifests/test_lustre_client.sh                              # client checks; servers left alone

Whamcloud's Ubuntu client modules are built for one Ubuntu kernel, not the one an up-to-date VM runs, so
`lustre_client.scala` builds the client on the node from Whamcloud's `lustre-source` package against the
running kernel (TCP only, no server parts, gcc-12; a few minutes, log in `/var/log/lustre-client-build.log`)
and installs it under `/usr`. It then holds the kernel metapackages with `apt-mark hold`; if the kernel changes
anyway, re-running the playbook rebuilds. Settings: `LUSTRE_UBUNTU_CLIENTS` (default `tst49`) and
`LUSTRE_VERSION` (default `2.17.0`, keep it equal to the servers'), plus `LUSTRE_FSNAME`, `LUSTRE_MGS` and
`LUSTRE_SERVERS` as below. `lustre_teardown.scala` unmounts tst49 first (`LUSTRE_UBUNTU_CLIENTS=""` when it
is down); after a teardown and rebuild of the servers, run `lustre_client.scala` again to remount it.

`lustre_cluster_script.scala` installs the Lustre server packages from Whamcloud's repository (and its kernel, when
the repository has one), makes the kernel that has the Lustre modules the default and version-locks it with
the Lustre packages, reboots only the nodes not already on it, brings up LNet, formats the blank targets and
mounts them in order: MGT, MDT0, the other MDTs, OSTs, then the client. A disk that already carries the expected Lustre label
is left alone; a disk with any other signature stops the run. Nothing goes into `/etc/fstab`: after the VMs
have been off, run `lustre_cluster_script.scala` again, which mounts everything in the right order. SELinux is set
to permissive on the servers.

After a restart, two stages matter. `lnet.service` (enabled by the LNet stage) starts LNet at boot from
`/etc/lnet.conf`, so the LNet stage adds tcp0 itself with `lnetctl net add` when it is missing and saves the
configuration there for the next boot. And each MDT and OST, once mounted again, waits for the clients it knew
(Lustre recovery, up to 15 minutes) and refuses new ones until then (`mds_connect ... rc = -16` on the client),
so a stage before the client mounts waits on every server until recovery is complete, printing each target's
status and time left.

`lustre_cluster_script.scala` is the same build written as an `OrpheraScript` (same stages, scripts and
settings; the reboot decision is a query and an `if`, and each node's `cluster_ip` and `lustre_targets` are read
from `inventory.yaml` and checked before anything runs). Both ran on the lab on 2026-11-12:

    orphera playbook manifests/lustre_cluster_script.scala     # --resume after a failure

| Setting | Meaning | Default |
|---|---|---|
| `LUSTRE_FSNAME` | file system name (at most 8 characters) | `lfs0` |
| `LUSTRE_MGS` | node with the MGT | `tst43` |
| `LUSTRE_SERVERS` | nodes with targets | `tst43 tst44 tst45 tst46 tst47 tst48` |
| `LUSTRE_CLIENTS` | nodes that mount it: servers, or Rocky 9 nodes with no targets | `tst43 tst50` |
| `LUSTRE_RELEASE`, `LUSTRE_EL` | Whamcloud repository path, `.../public/lustre/<release>/<el>/server/` | `lustre-2.17.0`, `el9.7` |

The servers need outbound HTTPS to downloads.whamcloud.com (the rpm cache on tst12 mirrors only Rocky and EPEL);
the preflight stage checks this before anything is changed.


### Lustre client commands

Run on a client (tst43, tst49, tst50). Commands marked `sudo` need root; the rest work as a normal user.

Space and health:

```bash
lfs df -h /mnt/lfs0              # space on each MDT and OST, and the total
lfs df -i /mnt/lfs0              # inodes (number of files) on each target
sudo lfs check servers           # every MDT and OST reports "active"
lctl get_param version           # Lustre version on this node
lctl list_nids                   # this node's LNet address
sudo lctl ping 10.10.5.55@tcp    # reach the MGS over LNet
lctl dl                          # the client's connections to each target
```

File layout (striping over OSTs). `setstripe` on a directory only affects files created after it;
`lfs migrate` re-stripes an existing file:

```bash
lfs getstripe /mnt/lfs0/dir/file       # which OSTs hold the file, stripe count and size
lfs getstripe -d /mnt/lfs0/dir         # the default layout new files in dir get
lfs setstripe -c 4 -S 4M /mnt/lfs0/dir # new files in dir: 4 OSTs, 4 MB stripes
lfs setstripe -c -1 /mnt/lfs0/dir      # new files: all OSTs (large sequential files)
lfs setstripe -c 1 /mnt/lfs0/dir       # new files: one OST (many small files)
lfs migrate -c 2 /mnt/lfs0/dir/file    # re-stripe an existing file
```

Metadata placement (the two MDTs):

```bash
lfs getstripe -m /mnt/lfs0/dir/file     # the MDT that holds the file's metadata (0 or 1)
lfs getdirstripe /mnt/lfs0/dir          # the MDT(s) a directory is on
sudo lfs mkdir -i 1 /mnt/lfs0/projects  # new directory on MDT1
sudo lfs mkdir -c 2 /mnt/lfs0/shared    # directory spread over both MDTs
```

Finding files (`lfs find` reads only metadata, so it is much faster than `find` on large trees):

```bash
lfs find /mnt/lfs0 -size +1G              # files over 1 GB
lfs find /mnt/lfs0 --ost 3                # files with data on OST0003
lfs find /mnt/lfs0 --mdt 1 -type f        # files whose metadata is on MDT1
lfs find /mnt/lfs0 --stripe-count 1       # files on a single OST
lfs path2fid /mnt/lfs0/dir/file           # the file's Lustre ID (FID)
sudo lfs fid2path /mnt/lfs0 '[0x200000401:0x1:0x0]'   # FID back to a path
```

Mounting by hand (the playbooks normally do this):

```bash
sudo mount -t lustre 10.10.5.55@tcp:/lfs0 /mnt/lfs0
sudo umount /mnt/lfs0
sudo lustre_rmmod                # unload the Lustre and LNet modules after unmounting
```

Client statistics:

```bash
lctl get_param llite.*.stats             # this client's file operations (reads, writes, opens)
lctl get_param osc.*.stats               # traffic to each OST
sudo lctl set_param llite.*.stats=clear  # reset the counters before a test
```

Not done yet: failover
pairs, quotas, and monitoring.

## Example: a Kubernetes cluster on VMs (tst30-tst41)

A kubeadm cluster with no OpenStack underneath: three control-plane nodes
(tst30-tst32), three infra workers (tst33-tst35) and four workload workers
(tst36-tst39) on 10.10.3.0/24, API address 10.10.3.20
(`api.k8s.ljalbinson.com`, port 8443 through haproxy and keepalived),
load-balancer pool 10.10.3.100-119, and two DNS servers (tst40, tst41) for the
zone `k8s.ljalbinson.com`. Built in steps; each is one playbook and can be
repeated:

    manifests/par-mk-new-and-empty.sh -q -j 5 tst30 tst31 tst32 tst33 tst34 tst35 tst36 tst37 tst38 tst39
    orphera cluster-playbook manifests/k8s_registry_mirrors.scala   # 1  tst9: registry.k8s.io, Docker Hub, ghcr.io caches
    orphera apply manifests/apt_cache_clients.scala                 #    includes tst30-tst39
    orphera cluster-playbook manifests/k8s_node_prep.scala          # 2  swap, sysctls, containerd, kubeadm packages
    orphera cluster-playbook manifests/k8s_api_vip.scala            # 3  haproxy + keepalived, 10.10.3.20
    orphera cluster-playbook manifests/k8s_cluster.scala            # 4  kubeadm init and join, stacked etcd on its own disk
    orphera cluster-playbook manifests/k8s_cilium.scala             # 5  Cilium (kube-proxy replacement, L2 announcements, Gateway API, Hubble)
    orphera cluster-playbook manifests/k8s_cert_manager.scala       # 6  cert-manager with a sub-CA of the lab's test CA
    orphera cluster-playbook manifests/k8s_ceph_csi.scala           # 7  ceph-csi RBD, default StorageClass ceph-rbd
    orphera cluster-playbook manifests/k8s_metrics_server.scala     # 8  kubectl top, autoscaling
    orphera cluster-playbook manifests/k8s_oidc.scala               # 9  Keycloak sign-in to the API, RBAC by group, secrets encrypted at rest
    orphera cluster-playbook manifests/k8s_gateway.scala            # 10 Gateway `public`: wildcard certificate, HTTP to HTTPS redirect
    orphera cluster-playbook manifests/k8s_etcd_backup.scala        # 11 hourly etcd snapshots and PKI archives to the Ceph object store
    orphera cluster-playbook manifests/k8s_monitoring.scala         # 12 Prometheus, Alertmanager, Grafana (Keycloak sign-in)
    orphera cluster-playbook manifests/k8s_logging.scala            # 13 Loki and Alloy, 7 days of logs
    orphera cluster-playbook manifests/k8s_kubeadm_config.scala     # 14 kubeadm's records match the hand changes; control-plane metrics
    manifests/par-mk-new-and-empty.sh -q -j 2 tst40 tst41           # 15 two small VMs for DNS ...
    orphera cluster-playbook manifests/k8s_dns.scala                #    ... BIND primary and secondary for k8s.ljalbinson.com
    orphera cluster-playbook manifests/k8s_external_dns.scala       # 16 hostnames of HTTPRoutes and Services appear in the zone
    orphera cluster-playbook manifests/k8s_argocd.scala             # 17 Argo CD at https://argocd.k8s.ljalbinson.com (Keycloak sign-in)
    orphera cluster-playbook manifests/k8s_pod_security.scala       # 18 Pod Security: baseline enforced, restricted warned, cluster-wide
    orphera cluster-playbook manifests/k8s_network_policy.scala     # 19 the orphera-netpol helper, tested on throw-away namespaces
    orphera cluster-playbook manifests/k8s_network_lockdown.scala   #    default-deny for external-dns, argocd, logging
    orphera cluster-playbook manifests/k8s_network_lockdown_monitoring.scala   #    default-deny for monitoring
    orphera cluster-playbook manifests/k8s_network_lockdown_cert_manager.scala #    default-deny for cert-manager
    orphera cluster-playbook manifests/k8s_alertmanager.scala        #    Alertmanager sends alerts by e-mail (one test mail)
    orphera cluster-playbook manifests/k8s_cilium_metrics.scala     #    Cilium and Hubble metrics in Prometheus, dashboards in Grafana

Notes:

- The Keycloak realm is `k8s`; the groups `k8s-admins`, `k8s-developers` and
  `k8s-viewers` decide the role in the API (cluster-admin, edit, view), Grafana
  (Admin, Editor, Viewer) and Argo CD (admin, view and sync, read-only). Passwords
  are in the secret store (`orphera secrets get keycloak/k8sadmin`).
- DNS needs the parent zone `ljalbinson.com` to delegate: `k8s IN NS
  tst40.ljalbinson.com.` and `tst41`, plus A records for both. A resolver that has
  `forwarders` also needs a `forward` zone for `k8s.ljalbinson.com` pointing at
  10.10.3.40 and 10.10.3.41, otherwise its answers for the zone are NXDOMAIN.
  external-dns owns only the records it creates (TXT registry); `api` and the `*`
  wildcard stay.
- Pod Security is set for the whole cluster in the kube-apiserver (an admission
  configuration file, kept in the kubeadm-config ConfigMap so `kubeadm upgrade`
  keeps it): pods that use privileged mode, host namespaces or host paths are
  refused outside `kube-system`; `ceph-csi-rbd` and `monitoring` are labelled
  `privileged`. A namespace label overrides the default. The API server restarts
  make the Cilium operator's Gateway controller give up, so the playbook restarts
  the operator afterwards.
- Network policies are Cilium policies applied with
  `/usr/local/sbin/orphera-netpol apply NAMESPACE [api] [gateway] [world] [scrape] [nodes] [cluster]`
  on tst30 (`remove` and `show` as well): a namespace may talk to itself and to
  CoreDNS, plus what the options add. external-dns, argocd, logging and monitoring are
  locked down; a lockdown playbook removes a namespace's policies again if its test
  fails. New namespaces are open until someone runs the helper on them.
- `manifests/test_k8s.sh` checks the whole cluster (13 checks; `NO_APPLY=1` skips
  the changes, `FAILOVER=1` also stops the VIP holder and checks the API
  still answers).
- `manifests/build_k8s_stack.sh` builds all of the above in dependency order, from the
  DNS servers to the network lockdown, and ends with `test_k8s.sh`. `--with-vms`
  provisions the 12 VMs first, `--from STEP` resumes after a failure, `--only STEP`
  runs one step, `--list` shows the plan. It only applies playbooks, so it can be
  re-run on a built cluster. The parent-zone delegation and the Ceph, Keycloak
  and test CA hosts must exist beforehand (the header lists them).
- `manifests/k8s_cluster_teardown.scala` removes the cluster again (the VMs stay).
- `manifests/k8s_upgrade.scala` upgrades the cluster with kubeadm, one node at a time (drain,
  packages, `kubeadm upgrade apply` on tst30 and `upgrade node` elsewhere, kubelet, uncordon,
  wait for health). `ORPHERA_K8S_TARGET` is `1.35` (newest patch) or `1.35.4`; kubeadm cannot
  skip a minor, so it is the current minor or the next. `ORPHERA_K8S_SCOPE` is `check` (the
  default: checks only, nothing changes), `first` (tst30), `controlplane` (tst30-32) or `all`.
  Run it again with a wider scope to carry on; nodes already at the target are skipped. It
  takes an etcd backup first. Cilium, cert-manager and the other components are not upgraded
  by it: check that Cilium supports the target before going on.
- Every playbook says in its header what it needs and what it does not do.

## The lab stacks: Slurm, Kafka, PostgreSQL, FreeIPA and OpenBao

Five larger stacks, each an `orphera apply` description (or two) with an end-to-end test, run on the lab VMs on the prod
network (br-net101, 10.10.1.0/24, hypervisor gs9). They show how a whole service is described, applied, checked and
operated; each manifest's header comment says what it needs and what it changes. A second apply of each changes
nothing, which the test checks.

| Stack | VMs | Manifests | Test | Settings |
|---|---|---|---|---|
| Slurm on shared Lustre | `lu0` (controller), `lu1`-`lu3` (compute), 10.10.1.40-43, Rocky 9; Lustre file system `lfs0` | `slurm_cluster.scala`, `lustre_client.scala` | `test_slurm.sh`, `demo_slurm.sh` | inventory vars (`slurm_role`) |
| Apache Kafka (KRaft) | `kf0`-`kf2`, 10.10.1.50-52, Rocky 9 | `kafka_cluster.scala`, `kafka_tls.scala` (TLS and mutual TLS from a lab CA), `kafka_rolling_restart.scala` | `test_kafka.sh`, `test_kafka_tls.sh` | environment |
| PostgreSQL 16 with Patroni | `pg0`-`pg2`, 10.10.1.60-62, VIP 10.10.1.63 (ports 5000 primary, 5001 replicas); etcd, Patroni, haproxy and keepalived on each | `pg_cluster.scala`, `pg_haproxy_keepalived.scala` | `test_pg.sh` (switchover, failover, VIP move) | `config/pg-site.env` |
| FreeIPA | `ipa0` (server), `ipa1` (replica), clients `kf0`, `kf1`, `ipa2`, `ipa3`, `tst49` (Ubuntu); realm LJALBINSON.COM; DNS is the lab's own | `ipa_server.scala`, `ipa_replica.scala`, `ipa_client.scala` | `test_ipa.sh` (replication, SSSD login, failover) | `config/ipa-site.env` |
| OpenBao (raft) | `bao0`-`bao2`, 10.10.1.70-72, Rocky 9; FreeIPA clients; TLS certificates from the FreeIPA CA through certmonger; upstream RPM at a pinned version | `bao_cluster.scala`, `bao_init.scala` (once; keeps the unseal keys and root token as secrets), `bao_unseal.scala` (after a restart) | `test_bao.sh` (raft, certificates, failover, unseal) | `config/bao-site.env` |
| Standalone Ironic (bare-metal deploy; docs/IRONIC-DESIGN.md, tutorial docs/IRONIC-TUTORIAL.md) | `iro0`, 10.10.1.80 and 10.10.4.10 on the provisioning network (VLAN 104), Ubuntu 24.04; database on the lab Galera | `ironic_database.scala`, `ironic_host.scala`, `ironic_teardown.scala`; OS images in `catalogues/os-images.yaml`; blank VMs `irt0`, `irt1` (`provisioned: ironic`) by `kvm_ironic_vm_define.scala`, `kvm_ironic_vm_teardown.scala`; deployed and bootstrapped from their configs by `ironic_nodes.scala` | `test_ironic_host.sh` (auth, drivers, checksums, dnsmasq), `test_ironic_enroll.sh` (enrol, power and boot device against libvirt), `test_ironic_deploy.sh` (deploy with `orphera ironic-configdrive`, bootstrap, redeploy), `test_ironic_nodes.sh` (the same through `ironic_nodes.scala`, with drift, a stray node and the flags) | in the manifest |

**Settings files.** `config/pg-site.env`, `config/ipa-site.env` and `config/bao-site.env` are plain `KEY=VALUE` files (the same format as
`config/prod-site.env`) read by the manifests and by the test of the stack. The file is looked up in the config
directory (`-c`, `ORPHERA_CONFIG_DIR`, default `config/`) or at the path in `PG_SITE`, `IPA_SITE` or `BAO_SITE`; a variable of the same
name in the environment wins, and a key left out takes the default written in the manifest. Node addresses are not in
them: each node's `cluster_ip` is in `inventory.yaml`.

**Secrets.** Passwords are made on first use in the secret store (for example `pg/postgres`, `pg/replicator`,
`ipa/admin`, `ipa/dirsrv`) and are not shown in plans or diffs; a template that holds one is applied with
`fileTemplate(..., secret = true)`. The Kafka, PostgreSQL and FreeIPA tests are the only places the lab passwords are
read back. OpenBao's unseal keys and root token are made by the server, not by Orphera: `bao_init.scala` keeps them
as `bao/unseal-1`... and `bao/root-token` (`command(..., secrets = ...)`), and `bao_unseal.scala` reads them. Back up the
secret store: without those keys the cluster cannot be opened again.

**Stopping and starting the lab.** `utils/lab-shutdown.sh` and `utils/lab-startup.sh` stop and start Slurm, Kafka,
PostgreSQL, OpenBao, FreeIPA and Lustre in a safe order (`--stacks slurm,kafka,lustre,postgres,ipa,openbao` to choose; no option is a dry run, `--yes`
does it, `--poweroff` and `--start-vms` also stop and start the VMs). PostgreSQL goes down as keepalived and haproxy,
Patroni on the replicas then on the leader, a check that no postgres is left, then etcd; it comes up as etcd, Patroni
(until one leader and every replica in sync), then haproxy and keepalived. `make check-lab-power` tests the scripts
against stand-in commands. OpenBao is stopped one node at a time and, when the lab starts again, unsealed with `manifests/bao_unseal.scala` (the keys are in the secret store on the control host, so the start must run there); FreeIPA is stopped last of the services (replicas before the server) and started first (server, then replicas, each until `ipactl status` shows every service running). `utils/list-vms.sh --node-groups postgres` shows just the VMs
of an inventory group, under the hypervisors that have them.

Run a stack's test from scala0 in `orphera-pkg`, for example `manifests/test_pg.sh`; the VMs must exist with an agent
(`manifests/par-mk-new-and-empty.sh pg0 pg1 pg2`), and for FreeIPA the DNS needs forward and reverse records for the
servers first (and for OpenBao, for bao0-bao2, which are also FreeIPA clients).

## More playbooks in `manifests/`

Playbooks that are not described elsewhere in this file. Each has a header
comment saying what it needs, what it changes and what it leaves alone; the
playbooks marked DRAFT there have been written but not all run on the lab.

| Playbook | What it does |
|---|---|
| `disable_unattended_upgrades.scala` | Turns off automatic package upgrades on the Ubuntu test VMs (they hold the dpkg lock for minutes after first boot, so package tasks fail or wait) |
| `etcd_member_rejoin.scala` | Removes, wipes and re-adds a member of the 3-node etcd cluster (run `etcd_cluster.scala` first) |
| `etcd_grow_cluster.scala` | Grows that etcd cluster from 3 to 5 members by adding tst3 and tst4 as new members |
| `mariadb_galera_rolling_restart.scala` | Applies a config change to the running Galera cluster one node at a time, waiting for each node to rejoin so quorum is never lost |
| `mariadb_galera_teardown.scala` | Removes the Galera cluster and the haproxy and keepalived front end on tst3-tst5 |
| `wordpress_site.scala`, `wordpress_teardown.scala` | A WordPress site (nginx, php-fpm) on tst7 with its database on the Galera cluster, and its removal |
| `ceph_observability.scala` | Adds Ceph's own metrics to the Prometheus and Grafana stack on tst6 (see `manifests/Ceph-Observability-Lifecycle-Howto.md`) |
| `ceph_performance_test.scala` | A `rados bench` run as a playbook, with pass or fail checks and cleanup |
| `ceph_mon_keyring.scala`, `ceph_mon_quorum.scala`, `ceph_mgr.scala`, `ceph_admin_keyring.scala`, `ceph-osd.scala`, `ceph_health_fixes.scala`, `ceph_teardown.scala` | The steps of the manual Ceph path, in the order in `manifests/Ceph-Playbook-Usage.md`, and its teardown |
| `cephadm_add_mons.scala`, `cephadm_mon_rolling_upgrade.scala` | The cephadm path: adding monitors on tst1 and tst2, and a package-based rolling monitor upgrade with tst0 first (for a cephadm cluster, use `ceph_upgrade.scala`) |
| `ceph_upgrade.scala` | Staged cephadm upgrade of the whole cluster to a new release, health-checked between stages (see [upgrading the Ceph cluster](#example-upgrading-the-ceph-cluster-cephadm)) |
| `ceph_client_upgrade.scala`, `ceph_key_rotation.scala` | Ceph's own client for the OpenStack services and compute hosts, then their keys rotated to `aes256k` and the monitors set to `aes256k` only |
| `lustre_cluster_script.scala` | the Lustre build as an `OrpheraScript` (replaces `lustre_cluster.scala`) |
| `apt_cache_teardown.scala`, `rpm_cache_teardown.scala`, `kolla_cache_teardown.scala` (a description) | Undo the apt cache (tst11) and its clients, the RPM cache (tst12) and its clients, and the Kolla image cache (tst9) |
| `keystone_teardown.scala`, `glance_teardown.scala`, `placement_teardown.scala`, `cinder_teardown.scala`, `rabbitmq_teardown.scala`, `heat_teardown.scala`, `nova_teardown.scala`, `neutron_teardown.scala`, `horizon_teardown.scala`, `barbican_teardown.scala`, `designate_teardown.scala`, `nova_compute_teardown.scala`, `skyline_teardown.scala`, `rgw_teardown.scala`, `trove_teardown.scala`, `trove_guest_image_teardown.scala`, `telemetry_teardown.scala`, `manila_teardown.scala` | Undo the matching `*_single_node.scala` playbook (see the OpenStack example below) |

## Known gaps / not yet built

- No dynamic/cloud inventory source
- Declarative apply (`orphera apply`, see [Declarative
  apply](#declarative-apply-orpheraapply)) has no secret file content in
  YAML descriptions (use Scala's `secretFile`)
- Mutual TLS is per node and opt-in (`issue-certs --client-auth`); nodes
  without it accept any TLS client that has the token
- No limits on what an authenticated caller may do: `run` is a root
  shell, so the only paths protected are the agent's own
  (`/etc/orphera-agent`, see [Authentication and security
  notes](#authentication-and-security-notes))
- Secrets: one encrypted file on the orchestrator machine, no rotation,
  and values are visible in a command's arguments on the node while it
  runs (see [Secrets](#secrets))
- Typed configuration (see [Typed configuration files and check
  mode](#typed-configuration-files-and-check-mode)) covers the OpenStack
  control plane only; check mode covers Placement only; the
  authentication-plugin options of `[keystone_authtoken]` are not in any
  catalogue
- ~~No automated verification that `deploy-agent` actually
  succeeded~~ — **closed**: `deploy-agent` now polls each node's
  `version` RPC after installing (see [Versioning](#versioning)) and
  its exit code/summary reflect actual confirmed-running-the-new-version,
  not just "the detached install was launched." The install itself
  still has to run fully detached from the agent's own process (via
  `systemd-run --no-block`), because the agent's own service restart
  otherwise kills the `dpkg -i` it just spawned mid-unpack (systemd's
  default `KillMode=control-group` sends `SIGTERM` to every process in
  the service's cgroup, including its own children) — this was hit and
  fixed in practice, not theoretical — so the RPC call that launches
  the install still can't itself wait for it to finish; polling
  afterward is how that gets closed instead. `bootstrap` (SSH-based,
  no existing agent to poll against) isn't covered by this — its own
  success is still only as good as the SSH session's exit code
- `set_fact` has no way to target a specific node by name from a task
  list shared across many nodes — the workaround is a per-node
  `when: hostname == "..."` guard repeated once per node. For a
  genuinely static value, declaring it directly in `inventory.yaml`
  (node or group vars) is usually the better fit — see
  [Inventory](#inventory) and [Cross-node data and vars](#cross-node-data-and-vars)
- Test coverage incomplete (see [Testing](#testing))
- Native-image build not working (see [A note on native-image](#a-note-on-native-image))
- `-Werror`/`-Wconf` are now enabled in `build.sbt`, which has already
  caught at least one real bug (a `Command.Fetch` case parsed by `Cli`
  but never handled in `Main.scala`) as a hard compile failure instead
  of a silent runtime crash. CI (`.github/workflows/ci.yml`,
  `.gitlab-ci.yml`) runs `sbt clean compile "scalafixAll --check" test` on
  every push, which catches compile and lint failures. It does not run the
  check programs (`make test` does) or any of the lab tests under
  `manifests/test_*.sh`, which need the cluster.
- **`wait` cannot be used as a case class/`enum case`/parameter name
  anywhere in this codebase.** `java.lang.Object` declares a `final`
  `wait()` method, inherited by every class; a Scala class or enum
  case with a field literally named `wait` fails to compile
  (`error overriding method wait in class Object`). Hit independently
  in both `Task.Reboot` and `Cli.Command.Reboot` while building the
  reboot feature — both use `waitForReturn` instead. Worth remembering
  before naming any future field `wait` anywhere in this project.

**Teardown tests.** `manifests/test_teardowns.sh MODULE...` (modules: `--list`) applies each module's teardown, checks that nothing of it is left, applies it again (it must change nothing), builds the module again and runs its test script. Take modules in dependency order (keycloak, skyline, trove, telemetry, magnum, octavia, manila, rgw, nova_compute, kolla_cache, kolla_build). The teardowns delete data: databases, instance disks on the compute nodes, and so on; see each teardown's header for what is kept. All eleven have been run on the lab (2026-11-20 and 21) and pass; the results are in `docs/lab-status-manifests.csv`. The catalog check needs the OpenStack client set up by `utils/openstack-client-setup.sh`; without it the driver says so (`SKIP`) and carries on.
