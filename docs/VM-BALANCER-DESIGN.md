<!-- SPDX-License-Identifier: Apache-2.0 -->
# Orphera: placing and balancing VMs across the hypervisors (design)

Status: design, for reading (2027-01-01). Nothing is built. Agreed so far: keeping the members of a cluster apart comes
before an even load, and the work goes through the agents' gRPC calls, with new ones added where they are needed.

## What it is for

Each VM's hypervisor is chosen by hand and written in its config (`hypervisor:`). `utils/hv-memory.sh` shows the memory of
each hypervisor and `utils/move-vm.sh` moves one VM, but nothing says which VM should go where, or what stops working
when a hypervisor fails. The balancer adds:

1. `orphera balance`: reads the hypervisors, reports load and risk, and proposes a short list of moves with reasons.
2. `orphera place <vm>`: chooses the hypervisor for a new VM and writes it in the config.
3. `orphera balance --apply`: carries out a plan, one move at a time.

It is not a daemon and never moves a VM by itself. Live migration is not in this design (see *Later*).

## What the configs say today

Memory and vCPUs of every VM that has a config, running or not (`config/*.yaml` at `ffe4992`):

| Hypervisor | VMs | Memory (GB) | vCPUs | Bridges its VMs use (`br-net`) |
|---|---|---|---|---|
| gs0 | 1 | 32 | 4 | 105 |
| gs1 | 9 | 96 | 34 | 103, 105, 106, 107 |
| gs2 | 14 | 210 | 59 | 101, 103, 105, 106, 107 |
| gs3 | 12 | 112 | 42 | 103, 105 |
| gs9 | 26 | 256 | 88 | 101, 102, 104, 105 |
| st0 | 19 | 176 | 60 | 101, 103, 105, 106, 108 |

The physical memory, the running VMs and the bridges that exist are not in git. The agents have to be asked.

| Group | Members on | Lost with one hypervisor |
|---|---|---|
| `ceph` (monitors) | gs1, gs1, gs2 | quorum, with gs1 |
| `galera` (lab) | gs2, gs3, gs3 | quorum, with gs3 |
| `prod` controllers (prod0-prod2) | gs2, gs2, st0 | quorum, with gs2 |
| `kafka`, `postgres`, `openbao` | all on gs9 | everything, with gs9 |
| `ipa` | both on gs9 | everything, with gs9 |
| `prod-compute` | both on gs9 | everything, with gs9 |
| `openstack-compute` | both on gs2 | everything, with gs2 |
| `k8s-control`, `k8s-infra` | three hypervisors | nothing |
| `k8s-dns` | st0, gs2 | nothing |

Leaving out the two compute groups, ten moves are the fewest that separate every group: one each for `ceph`, `galera`,
`prod` and `ipa`, two each for `kafka`, `postgres` and `openbao`. The networks limit where they can go:

- Eight of the ten (all but `ceph` and `galera`) need `br-net101`, which the configs show only on gs2, gs9 and st0. That
  is just enough for groups of three, if those hypervisors have the memory.
- The Ceph monitors need `br-net107`, which the configs show only on gs1 and gs2. Unless another hypervisor already has
  that bridge, VLAN 107 must be carried to a third one before the monitors can be separated.

The report must name a missing bridge like this, not just fail to find a plan.

## The rules

The logic is a pure function in Scala, `(Fleet, Rules) => Plan`, with no I/O, so that it can be tested without a
hypervisor and gives the same plan for the same input.

**Hard rules.** A hypervisor is a candidate for a VM only if all hold:

| Rule | From |
|---|---|
| The agent answers and has the calls below | agent |
| Memory: running VMs + the ZFS cache limit + a reserve (4 GB) + this VM <= RAM | agent |
| Disk: the VM's dataset + 10% fits in the pool's free space, above a reserve (10% of the pool) | agent |
| Every bridge the VM uses exists | agent, config |
| Same CPU vendor, for a `host-passthrough` guest that is moved | agent |
| The VM is not pinned, and is one that can be moved | rules, agent |

The memory rule is the test `hv-memory.sh` marks `OVER`, with a reserve added. VMs that are shut off do not count
towards it, because autostart is off and the lab is not all started at once; the report also shows the total as if all
were started.

**Keeping members apart.** For a quorum group of n members, a hypervisor may hold at most `n - (n/2 + 1)` (whole-number
division): 1 of 3, 2 of 5. For a redundant pair it is 1. This is a strong preference, not a hard rule: where it cannot be met the
plan gets as close as it can and says what stands in the way.

**Order of importance.** Plans are compared on these in turn, the first difference deciding:

1. fewest broken hard rules (an overfull hypervisor is relieved first);
2. fewest groups that lose quorum or all members with one hypervisor;
3. lowest memory use on the fullest hypervisor, as a share of its RAM, then the same for CPU;
4. least data copied.

So members are never brought together to even out the load, and a VM is moved for load alone only when the fullest hypervisor improves by at least 10
points. Without that threshold, runs would move VMs back and forth for nothing.

**Search.** The best single move or swap of two VMs is taken repeatedly until none helps, or until `--max-moves` (default
5). Every step must satisfy the hard rules by itself, and a swap is two moves, so a swap with no room for the first is not
offered. This does not promise the best possible plan. It gives a short one in which each move can be explained.

## The rules in git

`config/placement.yaml`, with a JSON schema beside the others. Groups are the inventory's own groups:

```yaml
spread:
  quorum: [ceph, galera, k8s-control, kafka, postgres, openbao]
  redundant: [k8s-infra, k8s-dns, ipa]
  sets:                            # where no inventory group has just these VMs
    prod-control: {kind: quorum, members: [prod0, prod1, prod2]}
pinned:
  scala0: control host             # the process that moves VMs cannot move its own
  scala1: control host
  prod3: runs OpenStack servers
  prod4: runs OpenStack servers
  tst17: runs OpenStack servers
  tst18: runs OpenStack servers
reserve: {memory_gb: 4, pool_percent: 10}
```

`hypervisor:` in the VM's config stays the source of truth. The balancer first compares it with what libvirt has defined
and refuses to plan for a VM where they differ. VMs with no config (scala0) count towards the load and are never moved.

## The agent calls

`move-vm.sh` and `hv-memory.sh` send shell scripts through `ExecuteCommand`, which needs `run`: root on the hypervisor.
The balancer uses typed calls only. What exists is reused: `GetVersion`; `GatherFacts` for memory, CPUs and interfaces;
`GetUptime` for load; `ObserveNode` for health checks (`tcp_port`, `http_answer`). Three things are added.

### 1. Reading: `ObserveHypervisor` (operation `observe`)

`ObserveNode` answers with a flat map of strings, which does not suit a list of VMs each with several disks and bridges.
This is a separate call in the same policy operation, so a viewer can run `orphera balance`.

```proto
message HypervisorRequest {
  uint32 sample_seconds = 1;       // CPU use is measured over this time; 0: not measured, at most 30
}

message DomainInfo {
  string name = 1;
  string uuid = 2;
  string state = 3;                // as libvirt names it: running, shut off, ...
  bool autostart = 4;
  uint64 memory_bytes = 5;
  uint32 vcpus = 6;
  double cpu_used = 7;             // host CPUs in use over the sample
  repeated string bridges = 8;
  string dataset = 9;              // empty: not one ZFS dataset holding every disk
  uint64 dataset_used_bytes = 10;
  repeated string immovable = 11;  // why it cannot be moved: UEFI NVRAM, passthrough, snapshots, ...
}

message HypervisorInfo {
  uint64 memory_total_bytes = 1;
  uint64 memory_available_bytes = 2;
  uint64 arc_max_bytes = 3;        // 0: no ZFS
  uint64 arc_size_bytes = 4;
  uint64 pool_size_bytes = 5;
  uint64 pool_available_bytes = 6;
  string cpu_vendor = 7;
  uint32 cpus = 8;
  repeated string bridges = 9;     // Linux and Open vSwitch
  repeated DomainInfo domains = 10;
}
```

### 2. Changing: `ApplyVm` (new operation `apply-vm`)

```proto
message VmName { string name = 1; }

message ShutDownVm {
  string name = 1;
  uint32 wait_seconds = 2;         // an error if it is still running then; it is never powered off
}

message VmSnapshot {
  string name = 1;                 // the VM; the agent works out the dataset
  string snapshot = 2;             // move-<id>
}

message DefineVm {
  string name = 1;
  string xml = 2;
  bool autostart = 3;
}

message VmAction {
  oneof action {
    ShutDownVm shut_down = 1;
    VmName start = 2;
    VmSnapshot snapshot = 3;
    VmSnapshot remove_snapshot = 4;
    DefineVm define = 5;
    VmName undefine = 6;           // refused while it is running
    VmSnapshot discard_received = 7; // a received dataset, only while no VM of that name is defined
  }
}

message ApplyVmRequest { repeated VmAction actions = 1; }   // answered with ApplyReply
```

The agent runs `virsh` and `zfs` with fixed argument lists and no shell, as `ApplyContainers` runs `podman`. Names are
checked against a pattern, and the dataset is always `tank/kvm/<this hypervisor>/<vm>`, never a path from the caller.

`DefineVm` needs care: whoever may define any domain can attach any file or device of the host, which is root. The agent
therefore parses the XML and accepts only what a VM built by Orphera has: disks that are files in the VM's own dataset,
interfaces on bridges that exist, and a listed set of other elements. It refuses `hostdev`, `filesystem`, block devices,
`qemu:commandline` and any element not on the list.

The policy gets a limit kind `vms` (as in `docs/RESOURCE-LIMITS-DESIGN.md`), so that a role can hold `apply-vm` for
`kf*` alone. It applies to the transfer calls too. There is no call to destroy a source dataset: the source copy is kept,
and the command to remove it is printed, as `move-vm.sh` does without `--delete-source`.

### 3. Copying the disks: agent to agent

Today the copy is `zfs send | nc`, unencrypted and open to whoever connects to the port first. Two ways to replace it:

| | Direct, from agent to agent | Through the control host |
|---|---|---|
| Path | source to destination | source to scala0 to destination |
| Load | one network crossing | two, both through scala0, itself a VM on gs1 |
| New trust | a one-time ticket | none |
| New parts | a short-lived second listener in the agent | none |

**Recommended: direct.** Disk images are large, and scala0 would be the slowest part of every move.

```proto
message PrepareReceiveRequest { string name = 1; string snapshot = 2; uint64 expected_bytes = 3; }
message ReceiveTicket {
  uint32 port = 1;
  bytes ticket = 2;                // 32 random bytes, good for one stream
  string cert_sha256 = 3;          // the certificate the listener will present
}
message SendVmRequest {
  string name = 1; string snapshot = 2;
  string host = 3; ReceiveTicket ticket = 4;
}

message VmChunk {
  oneof payload { bytes ticket = 1; bytes content = 2; }   // the ticket first, then the zfs stream
}
message ReceiveResult { uint64 bytes = 1; string error = 2; }

// On its own short-lived listener, not part of the service Agent
service VmTransfer {
  rpc Receive(stream VmChunk) returns (ReceiveResult);
}
```

In the service `Agent`, both in the operation `apply-vm`:

```proto
  rpc PrepareReceive(PrepareReceiveRequest) returns (ReceiveTicket);
  rpc SendVm(SendVmRequest) returns (stream Event);          // progress, then the result
```

1. The orchestrator calls `PrepareReceive` on the destination. Its agent opens a listener that serves only `VmTransfer`.
2. The orchestrator passes the ticket to the source in `SendVm`.
3. The source connects with TLS, accepts only the certificate with that SHA-256, sends the ticket, then the stream.
4. The listener closes after one stream, or after 60 seconds with none.

The listener is separate for two reasons. Nodes with mutual TLS refuse a caller with no client certificate, and a
hypervisor should not be given one. And the ticket then opens nothing but one receive, for one VM: a hypervisor never
becomes a caller of another hypervisor's `Agent` service. gRPC's flow control holds the source back to the speed at which
the destination writes. If the orchestrator goes away, the call is cancelled and both ends stop.

### Agents and versions

The Go agent first. An agent without the calls answers `UNIMPLEMENTED`. That hypervisor is then shown as not readable and
takes no part in a plan. There is **no fallback to a script**: it would need `run` and would be a second version of the
move to keep right. The Scala agent can follow if a hypervisor is to run it, as with `ApplyIronic`.

## One move

| Step | Where | If it fails |
|---|---|---|
| 1. Read both hypervisors again and check the hard rules | both | stop, nothing changed |
| 2. Check the health of the VM's groups | members | stop, nothing changed |
| 3. Shut the VM down | source | stop; start it again if it did go down |
| 4. Snapshot, send, receive | both | discard what was received, remove the snapshot, start on the source |
| 5. Compare the snapshot's ZFS `guid` on both sides | both | as 4 |
| 6. Define on the destination, not started | destination | undefine there, then as 4 |
| 7. Undefine on the source | source | as 6 |
| 8. Write `hypervisor:` in the config; move the VM's `bmc-port` entry if it has one | git checkout | report; the move goes on |
| 9. Start, and wait for its agent | destination | stop; the source copy is still there |
| 10. Wait until its groups are healthy | members | stop the plan |

The VM is never startable in two places: it is started on the destination only after it is undefined on the source, since
two running copies of a database node would damage the cluster. The moves are Cats Effect programs with the undo steps
attached to each step, so cancelling with Ctrl-C undoes them too. Each completed step is recorded in `.orphera-state/`,
and after a crash of the control host `orphera balance --resume` reads both hypervisors and finishes or undoes the move.

The moves are always one at a time. The plan is shown and confirmed once. After every move the fleet is read again, and
the run stops if the remaining moves no longer satisfy the rules.

**Health.** A group with no health check is not moved by `--apply` unless named with `--allow-unchecked`. Kubernetes,
OpenBao and Patroni answer over HTTP and Kafka over TCP, which `ObserveNode` already reads, although an open Kafka port
does not show that its partitions are in sync. Galera and Ceph need two new kinds, `galera_status` and `ceph_status`, and
Kafka needs one for under-replicated partitions.

## The commands

```
orphera balance [--max-moves N] [--json]        # read only
orphera balance --without gs2                   # the plan to empty gs2, for maintenance
orphera balance --apply [--yes]                 # asks first; --yes for a run with no terminal
orphera place <vm> [--write]                    # the candidates in order and why the others are not; --write sets hypervisor:
```

The output has three parts: each hypervisor's load, what fails with each hypervisor, and the moves. Each move has its
reason, the data to copy and what was rejected. Illustrative:

```
1. tst5  gs3 -> gs1   galera keeps quorum if gs3 fails (now: lost)
```

## Code and tests

Everything in the orchestrator is Scala (`Placement.scala` pure, `HypervisorReader.scala`, `VmMover.scala`,
`BalanceTool.scala`), and the agent side is Go. There is no Python and no embedded script.

- `PlacementCheck.scala`: fixed fleets with the expected plan, and properties checked over generated fleets: no step breaks
  a hard rule, no plan leaves a group worse off, a balanced fleet gives no moves, the same input gives the same plan.
- `VmMoverCheck.scala`: fake agents, with a failure at each step in turn. The state afterwards must be one defined,
  startable copy. The provoked errors are captured and asserted, and do not show in a passing run.
- Go: the XML check (every refused element), names, the ticket (wrong, reused, expired), a stream that is cut off.
- Lab: a throwaway VM moved there and back, before any VM of a cluster.

`utils/hv-memory.sh` and `utils/move-vm.sh` stay as they are.

## Stages

Each is its own branch, tested on the lab and merged before the next.

| Stage | Contents | Changes anything |
|---|---|---|
| B1 | `ObserveHypervisor`, `placement.yaml` and its schema, the rules, `orphera balance` | no |
| B2 | `orphera place` | the config, with `--write` |
| B3 | `ApplyVm`, the limit `vms`, the transfer, moving one VM | one VM at a time |
| B4 | `balance --apply`, the health kinds, `--resume` | yes |

B1 is useful alone: its moves can be made with `move-vm.sh`.

## To decide

1. The copy: direct between agents (recommended) or through the control host. Needed before B3, not before B1.
2. The OpenStack compute nodes: pinned (proposed), since moving one stops every server on it. The cost is that each pair
   stays on one hypervisor until one of them is moved by hand.
3. Whether `kafka`, `postgres`, `openbao` and `ipa` should be separated at all. They were put on gs9 on purpose. Leaving
   them out of `spread:` leaves three moves to separate the rest (`ceph`, `galera`, `prod`).

## Later

- Live migration. The disks are local to each hypervisor, so libvirt would have to copy them while the VM runs, and
  `host-passthrough` guests need nearly identical CPUs.
- VMs with UEFI (an NVRAM file outside the dataset), which neither `move-vm.sh` nor this design moves.
- Use over time instead of a sample, from the lab's Prometheus.
