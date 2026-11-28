# A library of public apply modules: plan

Status: a plan, nothing built. Written 2026-11-28 to decide the shape before any code.

## The problem

Everything `apply` does runs as root on nodes, and a description is compiled and
expanded on the orchestrator, which holds the inventory and the secrets. A public
library that anyone can contribute to is a supply-chain problem first and an
extensibility problem second. The design is therefore about what a contribution is
allowed to do, not about how it is loaded.

## Three kinds of contribution

1. **Scala composition modules** (the main route for public contributions).
   Source files that export functions returning `List[ApplyResource]`, built only
   from the core kinds (`file`, `directory`, `service`, `pkg`, and so on). They are
   compiled with the manifests, with `-Werror`, tested in the `ApplyCheck` style,
   and take parameters and branch like any Scala. They run in the orchestrator, so
   they are contained by rule (see below), not by a sandbox: the JVM has none.
2. **Script modules** (for logic that must run on the node and the core kinds
   cannot express). A directory with a manifest, a typed parameter schema, a
   `check` script and an `ensure` script, declared effects, and tests. The
   orchestrator generates the DSL function from the schema. This is the pattern
   the product kinds already follow (a root-only helper with `ensure | check`
   modes, run as `command(label, "<helper> ensure", unless = "<helper> check")`).
   `keycloakClient`, `rabbitAccount` and `sqlDatabase` are script modules in
   everything but packaging. Strictest review.
3. **Core kinds**: node-side Scala in the tree, tested by `ApplyCheck` and
   `AgentTypedCheck`. A module that proves widely useful graduates here.

No kind of contribution loads compiled code into the root agent, and none is
accepted as a binary.

## Trust

- Source only. No prebuilt jars, no Maven coordinates resolved at run time.
- Modules are vendored into the repository and pinned by content hash
  (`orphera module add name@sha256:...`). Nothing is fetched at run time, and
  nothing runs unless pinned. This works air-gapped.
- Publisher signatures are checked when a module is added. The agent checks the
  hash of a script module before it runs, so a compromised index cannot change
  what runs.
- Composition modules are contained by a compile-time rule (a scalafix rule run in
  CI): inside module packages, no `java.io`, `java.nio.file`, `sys.process`,
  networking, reflection or class loading. A module can only construct
  `ApplyResource` values.
- Script modules declare the paths they touch, the packages they need and the
  hosts they contact. `--check` shows these. Secrets reach a module only through
  declared parameters and are never logged.
- Parameter types (identifier, port, path, url, printable ASCII) are enforced
  centrally. The hand-written validators (`pyString`, `keystoneName`) become
  schema types.

## Conformance

`orphera module test` and CI check, for every module:

- `check` has no side effects;
- `ensure` run twice reports "unchanged" the second time;
- `check` passes after `ensure`;
- script modules run under `python3 -I` or POSIX `sh` only.

## How it serves the aim of getting rid of `command`

A local module becomes the sanctioned replacement for a one-off shell step: a
script that is really needed moves into a module with a schema and tests rather
than staying as an inline `command`. The ratchet (`docs/commands-allowed.txt`)
stays as it is; modules are what "last resort" turns into.

## To decide

- Script languages allowed: proposed `python3 -I` and POSIX `sh` only.
- A central index, or only git repositories listed in a file.
- Namespaces per publisher (`publisher/name`), with the core kinds reserved.
- Whether script modules run on the agent only, or also on the orchestrator.
- How the scalafix rule treats a module that needs to read a file at describe time
  (proposed: not allowed; use a parameter).

## First step, when decided

Repackage one existing kind, `keycloakClient`, as a script module and make the
generated DSL function behave identically, to test the format before anything
public exists. No new features.
