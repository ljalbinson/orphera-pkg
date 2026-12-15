<!-- SPDX-License-Identifier: Apache-2.0 -->
# Tutorial: standalone Ironic with Orphera

Ironic is the OpenStack service that installs an operating system on a machine from scratch: it powers the machine on
through its BMC, boots it from the network into a small Linux (the deploy ramdisk), writes an OS image to its disk,
and reboots it into that OS. Orphera runs Ironic on its own, without the rest of OpenStack, and drives it from the
node configs: a config says which OS a machine should have (a key of `catalogues/os-images.yaml`), not which image
file, and Ironic does the rest.

This tutorial has two parts:

- **Part 1, setup**: the Ironic host, its database, VirtualBMC on the hypervisor, and the checks that it all works.
  You do this once.
- **Part 2, usage**: adding a VM, deploying an OS to it, bootstrapping it as an Orphera node, redeploying it and
  removing it. You do this for every machine.

It uses the lab's names: Ironic host `iro0` on hypervisor `gs9`, test VMs `irt0` (UEFI, Rocky 9) and `irt1` (BIOS,
Ubuntu 24.04), the lab network 10.10.1.0/24 and the provisioning network 10.10.4.0/24 (VLAN 104). Replace them with
yours. The reasons behind each choice are in [IRONIC-DESIGN.md](IRONIC-DESIGN.md); the decisions it names (D1 to D7)
are listed at its end.

**State of the work (2026-12-15).** Phases 0 to 3 (port tables, Ironic host, blank VMs and enrolment, deploying) are
done; phase 3's test passed in full for irt0 (UEFI, Rocky 9) and irt1 (BIOS, Ubuntu 24.04). Phase 4, one playbook
that does Part 2's steps 4 to 6 (`ironic_nodes.scala`, the `ironic_node` apply kind), is written and built, and
waiting for its run on the lab (branch `ironic-apply`). The steps by hand below stay, as what the playbook does and
for when something needs looking at. Physical machines (phase 5) are not covered yet.

## The idea in one minute

```
 scala0 (Orphera)                iro0                                   gs9 (hypervisor)
 ───────────────                 ────                                   ────────────────
 configs, catalogue ──apply──▶   ironic-api   :6385 (lab network)       VirtualBMC: one IPMI port per VM
 REST calls (curl)   ─────────▶  ironic-conductor ──IPMI (UDP 623x)──▶  powers the VM, sets its boot device
                                 dnsmasq  DHCP+TFTP ┐                   VM: pxe NIC on br-net104 (VLAN 104)
                                 nginx    :8080     ├─ provisioning ──▶      nic0 on br-net101 (lab network)
                                                    ┘  network 10.10.4.0/24
```

A deploy goes like this:

1. Ironic powers the VM on through VirtualBMC, with the boot device set to the network.
2. The VM's provisioning NIC asks for DHCP. dnsmasq on iro0 answers only MACs it has been told about, and hands out
   iPXE by TFTP. iPXE fetches its script and the deploy ramdisk from nginx on iro0.
3. The ramdisk (Ironic Python Agent) calls the API, downloads the OS image from nginx, checks its sha256, writes it
   to the disk, and writes a configdrive partition: hostname, network settings and the public SSH key.
4. Ironic sets the boot device back to the disk and reboots the VM. cloud-init in the OS reads the configdrive.
5. You run `orphera bootstrap` over SSH, and the machine is an ordinary Orphera node.

Nothing secret goes into the configdrive: no password (the user's password is locked) and no agent certificate.
That is decision D7. The agent arrives afterwards over SSH, as on every other node.

---

# Part 1. Setup

## What you need

- A hypervisor with Open vSwitch bridges for the lab network and for a provisioning network. On gs9 these are
  `br-net101` and `br-net104`. The provisioning network is a VLAN of its own (104), with nothing else answering DHCP
  on it. Its gateway, 10.10.4.1, is never handed out to machines being deployed.
- The lab Galera cluster running (tst3 to tst5, VIP 10.10.5.100). Ironic's database lives there (decision D3).
- DNS records, forward and reverse, for the Ironic host and every VM you will deploy.
- On scala0: Orphera built and installed (`make orpheracli`), the secret store, and your SSH key in
  `~/.ssh/id_ed25519.pub` (or `id_rsa.pub`). That key is the one put on every deployed machine.

## Step 1. Make the Ironic host

iro0 is an ordinary VM, made the usual way. Its config, `config/iro0.yaml`, has two NICs:

- nic0 `10.10.1.80` on `br-net101`: the API, which scala0 calls;
- `enp2s0` `10.10.4.10` on `br-net104`, with its own routing table: DHCP, TFTP and HTTP for machines being
  deployed.

It is in `inventory.yaml` as the node `iro0` in the group `ironic`. Build it as any VM:

```
manifests/mk-new-and-empty.sh iro0
```

## Step 2. VirtualBMC on the hypervisor

VirtualBMC gives each libvirt VM an IPMI endpoint, so Ironic can power it on and off and set its boot device as it
would on a real server. Install it on gs9:

```
VBMC_HOSTS=gs9 orphera apply manifests/virtualbmc.scala
```

The IPMI user is `admin`. The password is the first 16 characters of the secret `vbmc/password`, kept on the
hypervisor in `/etc/orphera-vbmc.conf` (root only).

Each VM gets its own UDP port. The ports are kept in git, one file per hypervisor (`config/bmc-ports/gs9.yaml`), and
copied into the Orphera database by `orphera db load` (decision D5). Start the table for a hypervisor from what is
running there now:

```
orphera bmc-port import gs9        # writes config/bmc-ports/gs9.yaml
git add config/bmc-ports/gs9.yaml && git commit -m "VirtualBMC ports of gs9"
orphera bmc-port check             # each table against `vbmc list` on its hypervisor
```

Ironic must reach VirtualBMC at the hypervisor's address on iro0's network, not at its usual address. gs9 answers
IPMI from whichever address its route to iro0 uses (10.10.1.11, on `br-net101`), and IPMI tools drop a reply that
comes from an address they did not send to. So gs9 has an inventory var for it:

```yaml
  - name: gs9
    host: gs9.ljalbinson.com
    vars:
      bmc_address: "10.10.1.11"
```

To find the right value for another hypervisor, run `ip route get 10.10.1.80` on it and take the `src` address.

## Step 3. The database

```
orphera apply manifests/ironic_database.scala --check
orphera apply manifests/ironic_database.scala
```

This makes the `ironic` database and user on Galera, through the VIP. The password is the secret `ironic/db`, made on
first use. If Galera is down, this fails with a socket error; bring the cluster back first.

## Step 4. Ironic itself

```
orphera apply manifests/ironic_host.scala --check
orphera apply manifests/ironic_host.scala
```

On iro0 this sets up:

- **ironic-api and ironic-conductor**: Kolla 2025.1 containers, each run by a systemd unit
  (`orphera-ironic-api`, `orphera-ironic-conductor`). The API listens on port 6385 with HTTP basic auth: the user is
  `ironic`, and the password is the secret `ironic/api`. The two services talk to each other on 127.0.0.1 only.
- **dnsmasq**: DHCP and TFTP on the provisioning NIC only, with no DNS. It answers only the MACs in
  `/etc/ironic-dnsmasq/hosts.d/orphera`. The apply writes that file from the configs: one line for the `pxe` MAC of
  each config with `provisioned: ironic`.
- **nginx** on `10.10.4.10:8080`: serves iPXE's scripts, the deploy ramdisk (`ipa/`) and the OS images (`images/`).
- **The deploy ramdisk** (Ironic Python Agent, CentOS Stream 9), checked against the `.sha256` files published
  beside it.
- **The OS images** of `catalogues/os-images.yaml`, each checked against the sha256 pinned there. Each is a few
  hundred MB, so the first apply takes a while.

The first apply also runs Ironic's database migration. A second apply should report `0 changed`.

## Step 5. Check it

```
manifests/test_ironic_host.sh
```

It checks:
- the units are running;
- the API refuses a call without the password and accepts one with it;
- the `ipmi` driver is loaded;
- the internal port and nginx cannot be reached from the lab network;
- the files nginx serves have the right checksums;
- dnsmasq listens for DHCP and TFTP but not DNS;
- a second apply changes nothing.

On the lab it gave 26/26.

To talk to the API yourself, define this in your shell on scala0. It passes the password to curl on standard input,
so it never appears in a command line or in `ps`:

```
ironic_api() {  # ironic_api <method> <path> [json]
  local pw; pw=$(orphera secrets get ironic/api) || return 1
  printf 'user = "ironic:%s"\n' "$pw" | curl -s -K - -X "$1" \
    -H 'X-OpenStack-Ironic-API-Version: latest' -H 'Content-Type: application/json' \
    ${3:+--data-binary "$3"} "http://10.10.1.80:6385$2"
}
ironic_api GET /v1/nodes | python3 -m json.tool
```

Part 2 uses this function.

## Taking it down

```
orphera apply manifests/ironic_teardown.scala
```

This removes the containers, configuration, dnsmasq's setup and the nginx site from iro0. The downloaded ramdisk and
images stay unless you set `IRONIC_PURGE=yes`. The database stays unless you set `IRONIC_DROP_DB=yes`.

Dropping the database while machines are deployed leaves them running, but Ironic forgets them.

---

# Part 2. Usage

This part walks through one new VM, `irt2`, from nothing to a deployed, bootstrapped Orphera node. irt0 and irt1
were made exactly this way.

## Step 1. Write the config

A VM built through Ironic has `provisioned: ironic` in its config. Without it, or with `provisioned: native`, the
VM is made the usual way, and the usual provision playbooks refuse a config with `provisioned: ironic`.

`config/irt2.yaml`:

```yaml
params:
  provisioned: ironic
  boot_mode: uefi                   # or bios
  os: rocky9                        # a key of catalogues/os-images.yaml, not a file name
  pxe:                              # the provisioning NIC
    bridge: br-net104
  nic0:
    nic: enp2s0
    ipaddress: '10.10.1.83'
    gateway: '10.10.1.1'
    netmask: '255.255.255.0'
    bridge: br-net101
    table: 1
    priority: 101
    cidr: '10.10.1.0/24'
    mtu: 1500
  hypervisor: gs9
  hostname: irt2
  domainname: ljalbinson.com
  dns1: '192.168.1.70'
  dns2: '192.168.1.71'
  disk: '32'
  memory: '4096'
  cpu: '2'
  host_type: host-passthrough
  nics: []
  disks: []
  pdisks: []
```

**The MACs.** The config needs none: with `provisioned: ironic`, Orphera works both out from nic0's address, by a
fixed rule: `52:54:00` followed by the last three octets of an address, in hex.
- nic0's MAC is built from nic0's address: 10.10.1.83 gives `52:54:00:0a:01:53`.
- The provisioning MAC is built from the address the VM would have on 10.10.4.0/24, using the same last octet:
  10.10.4.83 gives `52:54:00:0a:04:53`.

  That address is only used to build the MAC: dnsmasq hands out an address of its own during a deploy.

A `mac:` written in the config (quoted) wins over the rule; an empty one (`mac:` or `mac: ''`) is the same as none. So
if you change nic0's address, the MACs follow it, unless they are written out. To see the MAC of an address:

```
. utils/orphera-sources.sh; mac_of_ipv4 10.10.1.83
```

## Step 2. Inventory, DNS and the IPMI port

Add the node to `inventory.yaml`, and to the group `ironic-vms`:

```yaml
  - name: irt2
    host: irt2.ljalbinson.com
    vars:
      cluster_ip: "10.10.1.83"
```

```yaml
  - name: ironic-vms
    members: [irt0, irt1, irt2]
```

Add forward and reverse DNS records for `irt2.ljalbinson.com` and 10.10.1.83.

Give it a VirtualBMC port, and commit the table:

```
orphera bmc-port allocate irt2
git add config/bmc-ports/gs9.yaml && git commit -m "irt2: VirtualBMC port"
```

Then check everything:

```
orphera validate-schemas
```

`validate-schemas` checks:
- `boot_mode` and `pxe` are there;
- `os` is a key of the catalogue;
- no MAC, written or worked out, is used by two configs.

It warns if an Ironic VM has no VirtualBMC port. If you keep the configs in the Orphera database, run
`orphera db load --replace` afterwards.

## Step 3. Tell dnsmasq, and define the blank VM

```
orphera apply manifests/ironic_host.scala
IRONIC_VMS=irt2 orphera apply manifests/kvm_ironic_vm_define.scala
```

The first command adds irt2's provisioning MAC to dnsmasq's list. Everything else on iro0 stays unchanged.

The second command makes the VM on gs9:
- a blank disk;
- a libvirt domain with the provisioning NIC first, then nic0, with the MACs of the config;
- UEFI with secure boot off, or SeaBIOS;
- its VirtualBMC endpoint on the allocated port.

The VM is defined but not started. From here on, only Ironic powers it on and off.

## Steps 4 to 6 in one apply

`ironic_nodes.scala` takes the machine from here to a managed node. It enrols it in Ironic, deploys the image of its
`os` with a configdrive made from its config, waits for SSH, and installs the agent. It needs iro0's agent to be the
Go agent, 0.1.241 or later (`orphera deploy-agent --nodes iro0`), and the Go agent package built (`make deb` in
`agent-go/`), which it installs on the machine.

```
ORPHERA_CHECK=true IRONIC_VMS=irt2 orphera cluster-playbook ironic_nodes.scala    # what it would do
IRONIC_VMS=irt2 orphera cluster-playbook ironic_nodes.scala
```

Without `IRONIC_VMS`, it takes every config with `provisioned: ironic`, one after the other. Running it again changes
nothing for a machine that is as its config says. It never writes a deployed machine's disk by itself:

- A machine deployed with another image than its config's (its `os` changed, or the catalogue's entry did) is
  reported and left alone. `IRONIC_REDEPLOY=yes` undeploys it and deploys the wanted image, which destroys what is
  on its disk. The same flag recovers a machine whose deploy failed.
- A node in Ironic that no config names is reported and left alone. `IRONIC_DELETE=yes` undeploys and removes it.
- A node that is busy (deploying, cleaning) or that a person put in maintenance is reported. A node Ironic put in
  maintenance after power failures (its hypervisor was down) is taken out of it.
- `IRONIC_ENROLL_ONLY=yes` enrols the machine and makes it available, with no OS written.

A report fails the run, so that it is seen; the other machines are still done, and every machine Ironic has
deployed gets its agent.

The steps below are what the playbook does, by hand.

## Step 4. Enrol it

Enrolling tells Ironic about the machine: how to reach its BMC, how to boot it, and which MAC to expect.

```
pw=$(orphera secrets get vbmc/password | cut -c1-16)
port=$(orphera bmc-port port irt2)
ironic_api POST /v1/nodes "{\"name\": \"irt2\", \"driver\": \"ipmi\", \"boot_interface\": \"ipxe\",
  \"deploy_interface\": \"direct\",
  \"driver_info\": {\"ipmi_address\": \"10.10.1.11\", \"ipmi_port\": $port, \"ipmi_username\": \"admin\",
                    \"ipmi_password\": \"$pw\"},
  \"properties\": {\"capabilities\": \"boot_mode:uefi\"}}" | python3 -m json.tool | grep '"uuid"'
```

`ipmi_address` is the hypervisor's `bmc_address` from Part 1, step 2. `boot_mode` must match the config.

Then add the provisioning NIC as the node's port, using the uuid just printed:

```
ironic_api POST /v1/ports '{"node_uuid": "<uuid>", "address": "52:54:00:0a:04:53", "pxe_enabled": true}'
```

Now move it to `manageable`: Ironic checks that it can reach the BMC. Then move it to `available`:

```
ironic_api PUT /v1/nodes/irt2/states/provision '{"target": "manage"}'
ironic_api GET /v1/nodes/irt2 | python3 -m json.tool | grep -E '"(provision_state|last_error)"'
ironic_api PUT /v1/nodes/irt2/states/provision '{"target": "provide"}'
```

If `manage` fails with an IPMI error, check the port, the password and `bmc_address` first. A wrong password and a
reply from the wrong address give the same error.

## Step 5. Deploy it

Tell Ironic which image to write. The URL points at nginx on iro0. The checksum comes from the catalogue, and the
deploy ramdisk checks it after downloading:

```
ironic_api PATCH /v1/nodes/irt2 '[{"op": "add", "path": "/instance_info", "value": {
  "image_source": "http://10.10.4.10:8080/images/Rocky-9-GenericCloud-Base-9.9-20261112.0.x86_64.qcow2",
  "image_os_hash_algo": "sha256",
  "image_os_hash_value": "4f88f4209de50813d8054ab97309e7169a580206a0c4ea04f375d36c4846d50e"}}]'
```

Build the configdrive from the config, and look at it before it is used:

```
orphera ironic-configdrive irt2 | python3 -m json.tool
```

It has three parts:
- `meta_data`: the name, the FQDN and your public key.
- `user_data`, a cloud-config:
  - the user `localadmin`, with sudo and your key, password locked and no SSH password login;
  - `/etc/hosts`, and the apt timers turned off;
  - on NetworkManager systems, removing the DHCP connection NetworkManager would otherwise give the provisioning NIC.
- `network_data`: nic0's address, netmask, gateway and DNS servers, matched by MAC.

The key is `~/.ssh/id_ed25519.pub`, unless `--ssh-key FILE` or `ORPHERA_SSH_PUBKEY_PATH` names another.

Deploy, with the configdrive in the same call:

```
ironic_api PUT /v1/nodes/irt2/states/provision "{\"target\": \"active\", \"configdrive\": $(orphera ironic-configdrive irt2)}"
```

Watch the state (Ctrl-C to stop):

```
while sleep 15; do ironic_api GET /v1/nodes/irt2 | python3 -c 'import json,sys; n=json.load(sys.stdin); print(n["provision_state"], n.get("last_error") or "")'; done
```

The states go `deploying`, `wait call-back` (the ramdisk is booting and writing the disk, which is most of the
time), `deploying` again, then `active`. On the lab a deploy takes 6 to 8 minutes.

If the state becomes `deploy failed`, `last_error` says why.

## Step 6. Log in and bootstrap

The VM comes up with a new SSH host key, so clear any old one first:

```
ssh-keygen -R irt2; ssh-keygen -R irt2.ljalbinson.com; ssh-keygen -R 10.10.1.83
ssh localadmin@irt2 'hostname -f; cat /etc/os-release | head -2; ip -4 -o addr show'
```

The output should show:
- the FQDN, `irt2.ljalbinson.com`;
- the OS from the catalogue;
- 10.10.1.83 on nic0, and no 10.10.4.x address.

There is no password login, on SSH or on the console: only your key.

Install the agent, and from then on it is an ordinary node:

```
orphera bootstrap --ssh-user localadmin --nodes irt2 --forget-host-key
orphera run sh -c 'uptime' --nodes irt2
orphera cluster-playbook gen_set_dns.scala --config config/irt2.yaml
```

## Step 7. Redeploy, or take it out

To wipe the VM and install again, undeploy it, which powers it off, then repeat step 5 and step 6:

```
ironic_api PUT /v1/nodes/irt2/states/provision '{"target": "deleted"}'
```

The disk is written from the image again, so nothing from before survives. The machine gets new SSH host keys, so
clear the old ones, and it needs `orphera bootstrap` again.

To remove the VM completely:

```
ironic_api PUT /v1/nodes/irt2/states/provision '{"target": "deleted"}'     # wait for "available"
ironic_api PATCH /v1/nodes/irt2 '[{"op": "replace", "path": "/maintenance", "value": true}]'
ironic_api DELETE /v1/nodes/irt2
IRONIC_VMS=irt2 orphera apply manifests/kvm_ironic_vm_teardown.scala
orphera bmc-port release irt2                                               # and commit config/bmc-ports/gs9.yaml
```

Then remove its config, its inventory entry and its DNS records.

Maintenance mode before `DELETE` stops the conductor from trying to reach the BMC while the node is removed. A node
whose BMC does not answer can otherwise stay locked and refuse the delete.

## Testing it end to end

| Script | Phase | What it shows |
|---|---|---|
| `manifests/test_ironic_host.sh` | 1 | The Ironic host is set up and secured (Part 1) |
| `manifests/test_ironic_enroll.sh` | 2 | Blank VMs defined; enrolled; power and boot device through Ironic agree with libvirt, in UEFI and BIOS |
| `manifests/test_ironic_deploy.sh` | 3 | Part 2 steps 4 to 7 for each VM, by hand |
| `manifests/test_ironic_nodes.sh` | 4 | The same through `ironic_nodes.scala`: a check run, enrol and deploy and bootstrap, a second run that changes nothing, a drifted image reported, a node no config names reported and removed with the flag, a redeploy there and back with the flag |

`test_ironic_deploy.sh` also checks that a deploy with a wrong image checksum fails with a checksum error. That
failure is expected, and is checked inside the test, not reported as an error.

Its settings:
- `IRONIC_VMS=irt0,irt1` chooses the VMs.
- `NO_APPLY=1` skips the apply of `ironic_host.scala`.
- `SKIP_BAD_CHECKSUM=1` leaves out the wrong-checksum deploy, which costs a ramdisk boot.
- `CLEANUP=1` undeploys and removes the nodes at the end.

A node left in a half-done state by an earlier run is brought back to `available` before the test starts.

Each deploy is several minutes, so a full run for two VMs takes about 40 minutes.

## Things that surprise people

- **The hypervisor's memory.** During a deploy the VM runs the ramdisk with its full memory, on the same hypervisor
  as iro0 and any other VM. gs9 crashed during the phase 3 runs, with iro0 and two 4 GB test VMs running; the cause
  is not yet known. Until it is, deploy one VM at a time on a crowded hypervisor (`IRONIC_VMS=irt0`, and so on), and
  leave room for ZFS's cache if the hypervisor uses ZFS.
- **IPMI replies from the wrong address.** Ironic reported `IPMI call failed: power status` with the right password,
  because gs9 answered from 10.10.1.11 instead of the address it was asked on. That is what the `bmc_address`
  inventory var is for (Part 1, step 2).
- **The provisioning NIC getting an address on Rocky.** NetworkManager gives every NIC nobody configured a DHCP
  connection of its own, and dnsmasq answers it. The configdrive turns that off (`no-auto-default=*`) and removes
  the connection at first boot. Ubuntu's netplan leaves the NIC alone anyway. The test checks that no 10.10.4.x
  address is left.
- **A node stuck in `error`.** A failed undeploy leaves the node in `error`. An undeploy (`target: deleted`) brings
  it back once the cause is fixed.
- **Host keys change on every deploy.** `ssh` will warn about this after a redeploy. Clear the old keys
  (Part 2, step 6).
- **UEFI secure boot is off** on the VMs. iPXE and the deploy ramdisk are not signed for it.
- **dnsmasq answers only listed MACs.** A VM whose config does not have `provisioned: ironic`, or that was added
  without applying `ironic_host.scala` afterwards, gets no answer at all. Its console shows the network boot timing
  out.
- **The images are pinned.** `catalogues/os-images.yaml` names a file and its sha256, never "latest", so a redeploy
  gives the same OS. To move to a newer build, change `source`, `file` and `sha256` together, or add a new key.

## Where to look next

- [IRONIC-DESIGN.md](IRONIC-DESIGN.md): the design, the decisions, and what was found while building each phase.
- The comments at the top of each manifest named here, for every setting they take.
- `manifests/ironic_nodes.scala` and `orchestrator/.../IronicPlan.scala`: the steps the playbook takes for each
  state a node can be in.
