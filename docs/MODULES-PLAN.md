# A library of public apply modules: plan

Status: a plan, nothing built. Written 2026-11-28 to decide the shape before any code.

## The problem

Everything `apply` does runs as root on nodes, and a description is compiled and
expanded on the orchestrator, which holds the inventory and the secrets. A public
library that anyone can contribute to is a supply-chain problem first and an
extensibility problem second. The design is therefore about what a contribution is
allowed to do, not about how it is loaded.

## What a public contribution can be (decided 2026-11-28)

The agent runs a **closed set of typed operations**. No contribution of any kind
adds code that runs on a node, and no script runs on an agent because a module
asked for it.

1. **Scala composition modules** are the only public contribution. Source files
   that export functions returning `List[ApplyResource]`, built only from the
   agent's existing operations (`file`, `directory`, `service`, `pkg`, and so on).
   They are compiled with the manifests, with `-Werror`, tested in the
   `ApplyCheck` style, and take parameters and branch like any Scala. They run
   in the orchestrator, so they are contained by rule (see below), not by a
   sandbox: the JVM has none.
2. **Core primitives** are the way the agent's vocabulary grows. A new node-side
   operation is proposed by pull request, reviewed in the tree, and ships in the
   agent. It is never something a contributor can add alone.

Script modules (a `check` and an `ensure` script run on the node) were considered
and rejected: they are a root script run on the agent, which is what the typed
operations exist to avoid.

### What a new primitive has to meet

- Typed parameters, validated on the agent as well as on the orchestrator.
- A bounded effect, with the paths or services it can touch stated.
- No generic "run this" or "evaluate this" input: no shell string, SQL string or
  HTTP body is passed through.
- Tests in `AgentTypedCheck` style, including the cases it must refuse.

### The agent enforces the closed set

The orchestrator sends a per-run allowlist of kinds, and the agent refuses any
kind outside its built-in set. The surface a node exposes is then visible,
stated, and testable.

### The known gap: the shell-backed kinds

Today 56 kinds in `Resources` (`sqlDatabase`, `keystoneEntries`, `keycloakClient`,
the `ceph*`, `openstack*`, `ovs*` and `libvirt*` kinds, `waitForHttp` and so on)
are built on `command`: a script, often a root-only Python helper, run as root
through the agent. They are in the tree and reviewed, and that is the only reason
they are acceptable. The rule is:

- **No public contribution can be built on `command` or a shell-backed kind's
  helper**, and a composition module may not call `command`.
- **The shell-backed kinds shrink over time**, each becoming a typed agent-side
  operation. This is the privilege split. It is large (the Keycloak and Keystone
  helpers speak HTTP, and each would be rewritten in Scala with typed parameters)
  and is not started. The order proposed is by the number of descriptions freed
  from needing `run`: `sqlDatabase` (16), then `rabbitAccount` (26), the
  container-unit kinds (29), and `keystoneEntries` (34).

## Trust

- Source only. No prebuilt jars, no Maven coordinates resolved at run time.
- Modules are vendored into the repository and pinned by content hash
  (`orphera module add name@sha256:...`). Nothing is fetched at run time, and
  nothing runs unless pinned. This works air-gapped.
- Publisher signatures are checked when a module is added.
- Composition modules are contained by a compile-time rule (a scalafix rule run in
  CI): inside module packages, no `java.io`, `java.nio.file`, `sys.process`,
  networking, reflection or class loading. A module can only construct
  `ApplyResource` values.
- Parameter types (identifier, port, path, url, printable ASCII) are enforced
  centrally, on the orchestrator and again on the agent. The hand-written
  validators (`pyString`, `keystoneName`) become shared types.

## Conformance

`orphera module test` and CI check, for every module:

- the description is valid and uses no `command`;
- a second run of it against a fake node reports "unchanged";
- the containment lint passes.

## How it serves the aim of getting rid of `command`

The ratchet (`docs/commands-allowed.txt`) stays as it is. A step that needs
something the operations cannot do is not solved by a module with a script: it is
solved by a new core primitive, or it stays a counted `command` in the tree until
one exists.

## Where modules and their documentation live (decided 2026-11-28)

- **The index is Maven coordinates**, `group:name:version`, where the group is the
  publisher namespace. The group should be a reverse domain that is owned (or an
  `io.github.<name>` one), so the same coordinates can later be published to Maven
  Central, which verifies namespace ownership.
- **Nexus is the first and only artifact store.** A hosted Maven repository holds
  the modules, each a `-sources` jar of a Scala composition module. Consumers use
  one group repository URL with anonymous read access. A site that is offline
  proxies it with its own Nexus.
- **Only CI writes to Nexus.** Contributors send pull requests; CI builds the
  module, runs `orphera module test` and the containment lint, signs the artifact
  with the project key (Nexus does not enforce signatures, so `module add` verifies
  the signature, then pins the hash), and deploys it. Nobody else holds Nexus
  credentials, so review is the gate for every module.
- **Documentation lives in git, not in Nexus.** Each module has a `README.md` in
  its directory, at the path Maven's own layout gives, with the dots of the group
  turned into slashes:

  ```
  io.github.acme:keycloak-client:1.2.0
    Nexus:  io/github/acme/keycloak-client/1.2.0/keycloak-client-1.2.0.jar
    git:    modules/io/github/acme/keycloak-client/README.md  (at tag keycloak-client-1.2.0)
  ```

  A docs link always points at a tag named `<name>-<version>`, never a branch, so
  it does not rot and matches the pinned version. The manifest stores no docs URL;
  it is derived from the coordinates. The repository is mirrored to GitLab on every
  push, which renders the markdown; the paths and tags are the same on both hosts.
- **Drift between the two stores is checked.** `module test` verifies that the
  mapped `README.md` exists, and the signed artifact carries a hash of it.
- **A catalog**, `modules/INDEX.md`, lists every module with a one-line description
  and a link. A make target writes it and CI checks that it is up to date, as for
  the schemas and the command ratchet.
- **Namespaces** are the Maven groups: one per publisher, with the core kinds'
  group reserved to the project.
- **Open point:** a public library needs the Nexus to be reachable from outside
  the network. Until it is, the first users are inside it.

## To decide

- How the scalafix rule treats a module that needs to read a file at describe time
  (proposed: not allowed; use a parameter).
- Whether the per-run allowlist is signed by the orchestrator, and how the agent
  holds its built-in set (proposed: a list in the agent, checked by a test).

## First step, when decided

Not a module. Two small things first, neither adding features:

1. The per-run allowlist of kinds, enforced by the agent, with refusal tests.
2. The containment lint, run over a first composition module taken from an
   existing manifest (one built only from native kinds).
