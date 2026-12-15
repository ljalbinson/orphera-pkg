# Orphera: standalone Ironic for VMs, then physical machines (design)

Status: all decisions for phases 0 to 4 are taken (2026-12-13 and 2026-12-14; see "Decisions taken" at the end).
D6 (the DL380p disk layout) is deferred to before phase 5. Phase 0 (the port tables, section 5a) is built, tested and
merged (2026-12-14). Phase 1 (the Ironic host, sections 1, 2 and 4: `manifests/ironic_database.scala`,
`ironic_host.scala`, `ironic_teardown.scala`, `test_ironic_host.sh`) is built and tested on the lab (2026-12-14,
`test_ironic_host.sh` 26/26, a second apply changes nothing). Phase 2 (blank VMs and enrolment: `kvm_ironic_vm_define.scala`,
`kvm_ironic_vm_teardown.scala`, `test_ironic_enroll.sh`, the test VMs irt0 and irt1) is built and tested on the lab
(2026-12-14, `test_ironic_enroll.sh` 40/40: enrolment, manage and provide, power and boot device against libvirt, in
UEFI and BIOS). Phase 3 (the deploy: `orphera ironic-configdrive`, dnsmasq's MAC list from the configs,
`test_ironic_deploy.sh`) is done: on the lab, irt0 (UEFI, rocky9) passed in full on 2026-12-14 and irt1 (BIOS, noble)
22/22 on 2026-12-15, each deployed, checked, bootstrapped, undeployed and deployed again.

## Summary

Today a lab VM is made by `manifests/kvm_zfs_vm_provision.scala` (or `kvm_native_vm_provision.scala`): the
hypervisor copies a cloud image from `/var/lib/libvirt/boot/` (the file named by `os:` in `config/<vm>.yaml`), adds a
cloud-init ISO and starts the VM. Physical machines have no equivalent; the DL380p (tst23) was installed by hand.

This design adds a second way to make a machine, the same for a VM and a physical server:

- The node's config describes the **hardware and its identity** only: CPUs, memory, disk size, NICs with fixed MACs,
  addresses, and how its power is controlled. It **names the OS** (`os: rocky9`), but does not point at an image file.
- For a VM, Orphera defines the libvirt domain with a **blank disk** and does not start it.
- A **standalone Ironic** (no Nova, Neutron, Glance or Keystone) powers the machine on, PXE-boots it into the
  Ironic Python Agent (IPA) ramdisk, writes the OS image to its disk, attaches a configdrive and reboots it from disk.
- The configdrive (cloud-init) sets the static network, the host name and the `localadmin` SSH key. From there the
  node is bootstrapped and managed by Orphera like any other.
- Orphera drives Ironic through **typed apply kinds**, not `command` calls to the `baremetal` CLI, so the Ironic
  state of each node can be observed and compared with git.

The point, in Orphera's terms: what git says about a machine (its hardware, its OS, its addresses) is what the
machine is, from the first power-on, and a physical server is described and built the same way as a VM.

## What already exists and is reused

- **VirtualBMC** (`manifests/virtualbmc.scala`, `utils/vbmc-vm.sh`): an IPMI endpoint per VM on its hypervisor (UDP
  port 6230 plus the VM number). Ironic's `ipmi` hardware type drives it exactly as it drives a physical BMC. This
  replaces the sushy-tools (Redfish) emulator I suggested in conversation: it is already installed and tested, and it
  means the VMs and the DL380p use the **same Ironic driver (`ipmi`)**.
- **`utils/ilo.py`**: power control of iLO 4 servers over REST. Not used by Ironic, but useful for checking a physical
  node by hand when Ironic says something surprising.
- **`manifests/p420_hba.scala`**: the DL380p disk layout (see "Physical machines" for how it interacts with this).
- **Cloud-init rendering** (`CloudConfigTemplate`, used by the provision playbooks): the same user-data and
  network-config, delivered in a configdrive instead of a cidata ISO.
- **`HealthCheck.Ssh`**: waits for sshd on a node that has no agent yet.
- **Secrets store** (`orphera secrets`): the IPMI passwords and the Ironic API password.
- **FreeIPA CA and certmonger** (as for OpenBao): the Ironic API certificate, in a later phase.
- **Kolla images and the tst21 registry**: Ironic 2025.1 images, the same release as the rest of the lab.

## Pieces

### 1. The Ironic host

One new VM, **iro0** (decision D1): Ubuntu Noble, as the other hosts that run Kolla images, built the present way
(`provisioned` absent), on gs9, which carries the lab network 10.10.1.0/24 (br-net101) and will carry the
provisioning network (br-net104). Two NICs:

| NIC | Address | Bridge | Notes |
|---|---|---|---|
| `nic0` | 10.10.1.80 (`iro0.ljalbinson.com`, in DNS) | br-net101 | default route via 10.10.1.1; Orphera and the API for operators |
| second NIC (`nics:`) | 10.10.4.10 | br-net104 | provisioning: DHCP, TFTP, HTTP, the API for IPA; its own routing table with gateway 10.10.4.1, as for the second NICs of other lab VMs |

It runs:

| Service | Purpose |
|---|---|
| `ironic-api` | REST API, HTTP basic auth (no Keystone) |
| `ironic-conductor` | power, boot device, deploy, clean; JSON-RPC to the API (no RabbitMQ) |
| `dnsmasq` (package) | DHCP and TFTP on the provisioning network only, for known MACs only; no DNS (`port=0`) |
| nginx (package) | on 10.10.4.10:8080 only: iPXE scripts, the IPA kernel and ramdisk, the OS images |
| database | the database `ironic` on the lab Galera cluster (tst3-tst5), decision D3 |

Configured with `auth_strategy = http_basic`, `rpc_transport = json-rpc`, `enabled_hardware_types = ipmi`,
`enabled_deploy_interfaces = direct`, `enabled_boot_interfaces = ipxe`, `enabled_inspect_interfaces = agent,no-inspect`
(Ironic's built-in inspection, which replaces the separate ironic-inspector service), `dhcp_provider = none` (dnsmasq
is managed by Orphera, not by Ironic).

As built (phase 1, `manifests/ironic_host.scala`): ironic-api and ironic-conductor are Kolla 2025.1 containers (D2);
dnsmasq and nginx are Ubuntu packages on iro0, since they need no OpenStack code and their configuration is two
plain files. The API listens on every address, port 6385 (the operators on the lab network, the ramdisk on the
provisioning network); its user is `ironic`, password the secret `ironic/api`, in a bcrypt htpasswd file. JSON-RPC
between the API and the conductor is on 127.0.0.1:8089 only, with the same basic auth, so the conductor's `host` is
127.0.0.1. Automated cleaning is off. A BIOS machine is given `undionly.kpxe` and a UEFI one `snponly.efi` by TFTP
(both from Ubuntu's `ipxe` package); iPXE then fetches `boot.ipxe` from nginx, which the conductor writes. The
deploy ramdisk is Ironic Python Agent, CentOS Stream 9, stable/2025.1, from tarballs.opendev.org, checked against
the `.sha256` files published beside it (they are rebuilt from time to time, so that checksum is not pinned).

**dnsmasq answers only the MACs Orphera lists.** Its `dhcp-host` entries are written from the node configs that ask for
Ironic, and `dhcp-ignore=tag:!known` makes it ignore any other machine. So a machine that happens to PXE-boot on
VLAN 104 is not picked up and wiped. This is the main guard against the wrong machine being deployed.

### 2. The provisioning network

10.10.4.0/24 on VLAN 104, as planned in October. It carries DHCP, TFTP/HTTP for the ramdisk and image, and IPA's
calls back to the Ironic API.

| Address | Use |
|---|---|
| 10.10.4.1 | the existing gateway (not touched by this design) |
| 10.10.4.10 | iro0 |
| 10.10.4.100-10.10.4.199 | handed out by dnsmasq to the known MACs while they run the IPA ramdisk |

dnsmasq hands out no default route (`dhcp-option=3` empty): a node in the ramdisk talks only to iro0 on this network,
so nothing it does there leaves VLAN 104 through the gateway. After deploy, a node's own addresses come from its
config through the configdrive, as before; the provisioning NIC is left unconfigured.

- iro0 has a NIC on it (10.10.4.10) and a NIC on the lab network (10.10.1.80).
- Each hypervisor that will hold Ironic-built VMs needs a bridge on VLAN 104 (`br-net104`, like the other
  `br-netNNN` bridges).
- A physical node needs a switch port (or a VLAN on one of its 10G ports) on VLAN 104.

### 3. Node config

The existing `config/<node>.yaml` shape is kept. Additions, all optional, so existing configs are unchanged:

```yaml
params:
  hostname: tst60
  hypervisor: gs9                 # VMs only
  provisioned: ironic             # new (D4). `native` or absent: today's way (kvm_*_vm_provision)
  os: rocky9                      # with provisioned: ironic, a key in catalogues/os-images.yaml, not a file name
  boot_mode: uefi                 # new. uefi | bios
  disk: '64'
  memory: '4096'
  cpu: '2'
  nic0:                           # the lab address, set by cloud-init from the configdrive
    nic: eth0
    mac: '52:54:00:0a:01:3c'      # new: fixed MAC, so cloud-init matches the interface (optional: see below)
    ipaddress: '10.10.1.60'
    bridge: br-net101
    ...
  pxe:                            # new: the provisioning NIC
    mac: '52:54:00:0a:04:3c'      # optional: see below
    bridge: br-net104             # VMs only
  bmc:                            # new: how Ironic controls power
    driver: ipmi
    address: gs9                  # a VM: its hypervisor (VirtualBMC); a server: its iLO
                                  # port: a VM's comes from config/bmc-ports/ (section 5a); a server: 623
    username: admin
    password_secret: vbmc/password
  root_device:                    # new, optional: Ironic's root device hint
    size: 64
```

For a VM, MACs are chosen by Orphera (a fixed prefix plus the address) and written into the config once, so the
domain, dnsmasq and cloud-init all agree. For a physical server they are read from the machine (inspection, or
by hand) and written into the config.

As built (phase 2): the fields are read by `ConfigYaml` (`VmParams.provisioned`, `bootMode`, `pxe`, `bmc`,
`rootDeviceGb`, `Nic0.mac`) and checked by `schemas/vm-config.schema.json` (with `provisioned: ironic`, `boot_mode`,
`pxe` and nic0's `mac` are required) and by `orphera validate-schemas` (the `os` is a key of the catalogue; every MAC
is used once across the configs; a VM without `bmc:` and without a port in `config/bmc-ports/` is a warning). A VM
leaves `bmc:` out: its hypervisor's VirtualBMC (the hypervisor's inventory var `bmc_address`, else its inventory
host; the port of the table; user `admin`; the first 16 characters of the secret `vbmc/password`). `bmc_address` is
the hypervisor's own address on iro0's network (gs9: 10.10.1.11 on br-net101): through any other address, the IPMI
replies leave by the interface on iro0's network with that interface's address, and ipmitool drops replies from an
address it did not send to (found in the first run of phase 2). The MACs follow the rule above: 52:54:00, then the
last three octets of the NIC's address in hex (for the pxe NIC, the same host number on 10.10.4.0/24). A config may
leave both `mac:` out, or empty: for a VM with `provisioned: ironic`, reading the config works them out by that rule
(`VmMacs` in `ConfigYaml.scala`; `mac_of_ipv4` and `ironic_mac` in `utils/orphera-sources.sh` for the shell
tests), and `validate-schemas` checks the worked-out MACs for clashes like written ones. A written `mac:` wins. The
database keeps what the file says, so a config without MACs has none there either. In the
database the fields are one JSON column, `vm_config.provisioning` (`schemas/mariadb/004-provisioning.sql` adds it).

`provisioned:` has two values. `ironic` selects this design. `native` means today's way, the same as leaving the
field out, so a config can say so explicitly. Any other value is refused when the config is read, so a typo cannot
fall back silently to today's way. A provision playbook (`kvm_*_vm_provision`) refuses a config with
`provisioned: ironic`, and the Ironic path refuses one without it, so the two paths cannot both act on one node.

### 4. OS catalogue

`catalogues/os-images.yaml` maps an OS name to an image (as built, phase 1):

```yaml
rocky9:
  source: https://dl.rockylinux.org/pub/rocky/9/images/x86_64/Rocky-9-GenericCloud-Base-9.9-20261112.0.x86_64.qcow2
  file: Rocky-9-GenericCloud-Base-9.9-20261112.0.x86_64.qcow2
  sha256: 4f88f4209de50813d8054ab97309e7169a580206a0c4ea04f375d36c4846d50e
  format: qcow2
  boot_modes: [uefi, bios]
  ssh_user: rocky
noble:
  source: https://cloud-images.ubuntu.com/releases/noble/release-20261017/ubuntu-24.04-server-cloudimg-amd64.img
  file: ubuntu-24.04-server-cloudimg-amd64-20261017.img
  sha256: 04e8f2461a16a44e78a370284471f29616cdd9baf1893df25807b71f985b6c94
  ...
```

`source` is where iro0 fetches the file once; Ironic is given `http://10.10.4.10:8080/images/<file>` and the
`sha256`.

- Images are pinned by file name and checksum: `latest` is not allowed, so a redeploy gives the same OS.
- Upstream cloud images are whole-disk images with cloud-init, which is what Ironic's `direct` deploy writes.
- A manifest on the Ironic host downloads each image once, checks the checksum and serves it over HTTP.

### 5. The VM side

A new playbook (`manifests/kvm_ironic_vm_define.scala`) on the hypervisor:

- defines the domain with `virt-install --print-xml` and `virsh define`: q35, the firmware for `boot_mode`
  (OVMF for UEFI), a **blank** qcow2 root disk of `disk` GB, the provisioning NIC **first** and `nic0` second (both
  with their fixed MACs), the guest agent channel; no cidata ISO; **not started**;
- adds the VirtualBMC endpoint (`utils/vbmc-vm.sh add`).

From then on, only Ironic powers the VM on and off. `vmctl.sh start/stop` should refuse a `provisioned: ironic` VM (or
go through Ironic) so the two do not fight over its power state.

Two VirtualBMC limits to deal with:

- `vbmc-vm.sh` computes the port from `tstN` names only (6230 plus N). That is replaced by the per-hypervisor port
  tables of section 5a, so a VM can have any name.
- VirtualBMC's `bootdev` rewrites the domain's boot order. With Ironic setting `pxe` then `disk` on each deploy, that is
  what it is meant to do, but **UEFI boot-device changes through VirtualBMC are the first thing to test** (phase 2).

### 5a. VirtualBMC port tables (decision D5)

Each hypervisor has a table of the VirtualBMC ports in use on it. **The table is a file in git**, as every other
piece of Orphera data is, and `orphera db load` copies it into the Orphera database (docs/MARIADB.md) like the
inventory and configs. Nothing writes to the database directly. (That database is the one the inventory copy is in: by
docs/MARIADB.md, a separate server, not the Galera cluster, so that the inventory does not depend on the cluster it
describes. Ironic's own database, D3, is on Galera.)

**File:** `config/bmc-ports/<hypervisor>.yaml`, one per hypervisor in the `hypervisors` group:

```yaml
# VirtualBMC (IPMI) ports on gs9: one endpoint per VM (utils/vbmc-vm.sh), and the
# ipmi_port Ironic uses for that VM. Kept by `orphera bmc-port`; docs/IRONIC-DESIGN.md, section 5a.
# yaml-language-server: $schema=../../schemas/bmc-ports.schema.json
hypervisor: gs9
range: [6230, 6999]
ports:
  - port: 6260
    node: tst30
  - port: 6261
    node: ironic-vm-a
```

Rules (`schemas/bmc-ports.schema.json`, then `BmcPorts.problems`), checked by `orphera validate-schemas` and
`orphera db load` when they read every config, by `check`, and before any action writes a file: the range is ports from
1024 up; a port is inside the range and used once per hypervisor; a node appears once across all the tables; the node
has a VM config whose `hypervisor:` is this hypervisor; the hypervisor is in the inventory; the file is named after its
hypervisor. (A VM moved by `move-vm.sh` must have its entry moved too, see below.)

**Database tables** (`schemas/mariadb/003-bmc-ports.sql`, beside the inventory and config tables; schema version 2),
loaded by `orphera db load` (after the configs, and only when every config is loaded), deleted first by `--replace`,
written back by `orphera db export --out` and compared by `orphera db export --compare`:
`bmc_port_range (hypervisor, first_port, last_port)` and `bmc_port (hypervisor, port, node)`. The keys repeat the file
rules, so a bad file cannot be loaded: primary key (hypervisor, port), unique node, the hypervisor a node of the
inventory, and (node, hypervisor) a VM config (a unique key on `vm_config (hostname, hypervisor)` is added for it).
That a port is inside its range is checked by the loader, since a CHECK cannot look at another table.

**Actions** (`orphera bmc-port ...`, run on the control host in orphera-pkg; they change the files, and you commit):

| Action | What it does |
|---|---|
| `allocate <vm>` | the lowest free port in the range of the VM's hypervisor; writes the entry. If the VM already has one, prints it and changes nothing |
| `release <vm>` | removes the VM's entry |
| `move <vm> <hypervisor>` | releases on the old hypervisor and allocates on the new one (for `move-vm.sh`) |
| `list [hypervisor...]` | the tables, one line per port (tab-separated: hypervisor, port, VM) |
| `port <vm>` | the VM's port alone on a line, for scripts; fails if it has none or its table is not its config's hypervisor |
| `check [hypervisor...]` | compares each table with what VirtualBMC actually runs on that hypervisor (`vbmc list`, through `orphera run`) and with the configs: entries with no endpoint, endpoints with no entry, a different port, an endpoint that is not running, a VM no longer on that hypervisor. Read-only; exit 1 on any difference |
| `import <hypervisor>` | writes a table from the endpoints VirtualBMC runs there now: used once to bring in the existing `tstN` endpoints with their current ports, so none of them changes. An endpoint whose VM config names another hypervisor, or that has no config, is left out and named. Refuses if the table exists |

`allocate`, `release`, `move` and `import` refuse to run when the file has uncommitted changes, so that each change is
one commit and two edits cannot be mixed, and refuse a result that breaks the rules for that hypervisor. A hypervisor
with no table gets one on its first `allocate`, with the range 6230-6999 or `--range FIRST-LAST`. After the commit,
`orphera db load` brings the database up to date, as for any config change.

**Who reads the table:**

- `utils/vbmc-vm.sh` (`add`, `power`, `bootdev`) takes the port from the table (`orphera bmc-port port`) instead of
  computing 6230 plus N, and refuses a VM with no entry; `add --all` adds the VMs in the tables. `remove`, `start` and
  `stop` need no port.
- `kvm_ironic_vm_define.scala` refuses a VM with no entry, and creates the endpoint on that port.
- The `ironic_node` apply kind takes `driver_info.ipmi_port` from the table. So `bmc.port` is **not** written in the
  node's config for a VM; the table is the one place it lives. (A physical server keeps `bmc.port`, normally 623,
  in its config: its port belongs to its iLO, not to a hypervisor.)
- `vmctl.sh`, `start-vm.sh` and the provision playbooks are unchanged.

A VM moved with `move-vm.sh` keeps working only if its endpoint moves too: `move-vm.sh` will call
`orphera bmc-port move` and `vbmc-vm.sh add` on the new hypervisor when the VM has an entry, and print the files to
commit. Not in phase 0: until then, after a move run `orphera bmc-port move <vm> <hypervisor>`, commit, and
`utils/vbmc-vm.sh add <vm>` by hand (and `remove` the old endpoint before the move).

### 6. Typed apply kinds

Following the stance that `command` is a last resort, Ironic is driven by typed actions in the agent on the Ironic
host, which call the local Ironic API. Go agent first, as for the other typed kinds; the rules (what to do, given
the desired and observed state) stay pure in Scala in the orchestrator.

**`ironic_node`** (one per Ironic-built node), desired state from the config:

| Field | From |
|---|---|
| name, driver, driver_info (address, port, username, password) | `hostname`, `bmc` (password from the secret) |
| boot_mode, root_device, ports (the `pxe` MAC) | config |
| target state: `available` or `active` | `provisioned: ironic` (`active`) or an explicit `enroll-only` |
| image (url, checksum) when `active` | `os` through the catalogue |
| configdrive when `active` | rendered by Orphera: user-data, meta-data, network data for `nic0` and `nics` |

Observe: `GET /v1/nodes/<name>`: provision state, power state, maintenance, last error, the deployed image.
The steps apply takes:

| Observed | Desired | Action |
|---|---|---|
| absent | any | create the node and its port, `manage`, then `provide` |
| `enroll` / `manageable` | `available` or `active` | `manage` / `provide` |
| `available` | `active` | set instance_info (image, checksum), `deploy` with the configdrive, wait for `active` |
| `active`, same image | `active` | nothing |
| `active`, **different image or OS** | `active` | **report drift, do nothing** unless `IRONIC_REDEPLOY=yes` (then `rebuild`) |
| `deploy failed` / `clean failed` | any | report the last error; leave it for a person |
| any | absent (node removed from git) | report; `undeploy` and delete only with `IRONIC_DELETE=yes` |

Redeploying and deleting destroy the node's disk, so they need an explicit flag, as `p420_hba.scala` does with
`P420_ERASE=yes`. Apply in check mode shows these as planned changes without making them.

**`ironic_image`** on the Ironic host: an image from the catalogue is present in the HTTP directory with the right
checksum (download if missing, refuse to serve a mismatch).

### 7. After deploy

Ironic reports `active` when the image is written and the node reboots from disk. Then:

1. `HealthCheck.Ssh` waits for sshd (cloud-init's `localadmin` key).
2. `orphera bootstrap` installs the Go agent over SSH, as for every other node (decision D7). The `ironic_node`
   apply kind runs it itself once SSH answers, so a deploy ends with a managed node and no step by hand. The
   configdrive carries only the public SSH key: no agent certificate, private key or token, which would otherwise
   stay on the node's disk and in Ironic's database.
3. From there, the node's own manifests apply as usual.

## Physical machines (the DL380p, tst23)

The same flow, with these differences:

- **Power:** `ipmi` against the iLO 4 (IPMI over LAN must be enabled in the iLO, user and password in the secrets
  store). Ironic's `ilo` hardware type also supports iLO 4 through proliantutils, but its support for Gen8 has been
  winding down; check the 2025.1 release before choosing it. `ipmi` is enough for power, boot device and deploy.
- **Discovery:** the MACs and disks are not known in advance. Enroll the node, run inspection (`inspect`), and write
  the MACs and the root disk into `config/tst23.yaml`. After that the config is the source, as for a VM.
- **Boot mode: to check first.** The memory of the October plan says UEFI, but ProLiant **Gen8** servers boot in
  legacy BIOS mode only (UEFI arrived with Gen9). If tst23 is a Gen8, it is `boot_mode: bios`, and the VMs should
  test BIOS PXE as well as UEFI.
- **Disks: a conflict with `p420_hba.scala`.** In HBA mode the P420 offers no boot volume, and that playbook says so:
  boot from another controller or from the network. But Ironic's `direct` deploy writes the OS to a local disk and
  boots from it. So for an Ironic-built DL380p, the controller needs **one bootable logical drive for the OS** (RAID 1
  of two drives, or RAID 0 on one), with the other drives left as single-drive RAID 0 or unused. HBA mode for all
  drives only works with a separate boot disk (an internal SD card or USB, if the server has one). This needs a
  decision (D6) before phase 5.
- **Cleaning:** automated cleaning is off for VMs (nothing to protect). For physical servers, metadata cleaning only
  (erase partition tables), not a full disk wipe, which takes hours on spinning disks.
- **Network:** the switch port for the 10G NIC that PXE-boots must carry VLAN 104 untagged (PXE has no VLAN tag),
  with the lab VLAN tagged on the same port or on the second port.

## Security

- The Ironic API is the power switch and the disk eraser for every node it knows. It listens on the provisioning
  network (IPA must reach it) and on the lab network for Orphera; HTTP basic auth with a generated password in the
  secrets store.
- Phase 1 runs plain HTTP, relying on VLAN 104 being isolated. A later phase adds TLS from the FreeIPA CA; the IPA
  ramdisk then needs that CA (passed as a kernel parameter or built into the ramdisk).
- The IPMI passwords are in the secrets store and reach Ironic through the API (Ironic stores them in its database).
  The `ironic` database on Galera is therefore as sensitive as the secrets store: its own database user (password in
  the secrets store) with rights on that database only, over TLS as for the other Galera clients.
- The configdrive holds the SSH public key only, no private keys or agent certificates (phase 3).
- dnsmasq ignores unknown MACs (section 1), and destructive actions need explicit flags (section 6).

## Phases

Each phase is a branch, tested on the lab and merged before the next one starts.

0. **Port tables.** `config/bmc-ports/`, the database tables (003-bmc-ports.sql), `orphera bmc-port` with `import` of the existing
   endpoints, `vbmc-vm.sh` reading the table. Test: `import` then `check` reports no difference on every hypervisor;
   `allocate` and `release` round trip; a clash (a duplicate port, a node on two hypervisors) is refused on load,
   captured and asserted in the test.
1. **Ironic host.** The VM, `br-net104` on its hypervisor (it was already there, and the switch carries VLAN 104),
   VirtualBMC on gs9 (`virtualbmc.scala` now includes gs9), the `ironic` database and user on Galera, the services
   (Kolla 2025.1 images), dnsmasq for known MACs, the HTTP server, the IPA kernel and ramdisk, the OS catalogue with
   `rocky9` and `noble`. Test: the API answers with auth and refuses without it; the images are served with the right
   checksums.
2. **Blank VM and enroll.** `kvm_ironic_vm_define.scala`, VirtualBMC endpoint, the node enrolled by hand with the
   `baremetal` CLI (just for this phase), `manage`, `provide`, power on and off through Ironic. Test: Ironic's power
   state agrees with libvirt; `bootdev pxe` then `disk` in UEFI and BIOS.
3. **Deploy.** Deploy `rocky9` and `noble` to a blank VM with a configdrive; SSH up at the right address; `orphera
   bootstrap`; one ordinary manifest applied. Undeploy and deploy again. Test: `manifests/test_ironic_deploy.sh`.
   As built:
   - `ironic_host.scala` writes `/etc/ironic-dnsmasq/hosts.d/orphera`, one `<pxe mac>,<vm>` line for each config
     with `provisioned: ironic`, so dnsmasq answers exactly those machines. It is rewritten on every apply from the
     configs; dnsmasq rereads the directory when it changes.
   - `orphera ironic-configdrive <vm>` prints the configdrive as the JSON Ironic takes with a deploy, and Ironic
     builds the ISO. `meta_data`: name, FQDN, the public key. `user_data`: cloud-config with `localadmin` (sudo,
     the key, password locked, no `chpasswd`, no SSH password login), `/etc/hosts`, the apt timers off as in the
     provision playbooks. `network_data`: nic0 by MAC with its address, netmask, default route and the two DNS
     servers; `nics:` with an address get it, without a route. The provisioning NIC is not listed. Netplan
     (Ubuntu) then leaves it alone, but NetworkManager (Rocky) gives it a DHCP connection of its own, which
     dnsmasq answers (seen on irt0: 10.10.4.161). So `user_data` also writes `no-auto-default=*` for
     NetworkManager and deletes the connection on the NIC with the pxe MAC at first boot. The key is the one the provision playbooks use (`--ssh-key`, else
     `ORPHERA_SSH_PUBKEY_PATH`, else `~/.ssh/id_ed25519.pub`, else `id_rsa.pub`).
   - The image is given to Ironic as `instance_info.image_source` on iro0's HTTP server, with
     `image_os_hash_algo: sha256` and the catalogue's checksum, which Ironic's agent checks after download.
   - The test checks the conductor's image has an ISO tool, then per VM: enrolled and available, a deploy with a
     wrong checksum failing with a checksum error (asserted; `SKIP_BAD_CHECKSUM=1` skips it), the deploy, SSH,
     hostname, OS, firmware, nic0's address and none on 10.10.4.0/24, the password locked, `orphera bootstrap`,
     `orphera run`, `gen_set_dns.scala`, undeploy (libvirt shows the domain shut off), a second deploy giving a
     fresh disk, and bootstrap again. It leaves the VMs deployed unless `CLEANUP=1`.
4. **Apply kinds.** `ironic_node` and `ironic_image` (Go agent first), replacing the CLI of phase 2; check mode;
   drift report on a changed `os:`; the redeploy and delete flags. As built (agent 0.1.241):
   - `ironic_image` needed nothing new: `ironic_host.scala` already serves each catalogue image with the typed
     `download` (sha256 checked, a mismatch refused).
   - `IronicPlan` (orchestrator): the table of section 6 as pure rules, from what Ironic says of a node and what its
     config wants to a list of steps or a reason to do nothing. Rows as designed, plus: a port or IPMI setting that
     differs is put right in any settled state, without a redeploy; maintenance set by Ironic after power failures
     (`fault: power failure`) is lifted, maintenance a person set is reported; `deploy failed` and `error` are
     reported, and redeployed with `IRONIC_REDEPLOY=yes`; `clean failed` and unknown states are left to a person.
     `IronicPlanCheck` covers every row.
   - The Go agent on iro0: the read kinds `ironic_node` (a node's states, image, ports, IPMI settings) and
     `ironic_others` (the nodes not named), and the call `ApplyIronic` (policy operation `apply-ironic`): create,
     add port, set the IPMI settings, lift maintenance, manage, provide, deploy (instance_info, then active with the
     configdrive), undeploy, remove (maintenance on, DELETE retried while the conductor holds the node). Each state
     change is waited for; a failure says Ironic's last_error; passwords are hidden in what comes back. Ironic not
     answering is the value `error` of a read, so that the reason reaches the operator. The Scala agent answers
     UNIMPLEMENTED, and there is no script: the apply fails saying so.
   - The resource `ironic_node` (Apply): one per machine, and one more, `ironic_node[others]`, for the nodes no
     config names. `manifests/ironic_nodes.scala`, a cluster playbook, applies them on iro0 one after the other, then
     installs the agent on each machine Ironic has deployed whose agent does not answer (SSH waited for, as
     `orphera bootstrap --forget-host-key`). Flags: `IRONIC_VMS`, `IRONIC_REDEPLOY=yes`, `IRONIC_DELETE=yes`,
     `IRONIC_ENROLL_ONLY=yes`; check with `ORPHERA_CHECK=true`.
   - Test: `manifests/test_ironic_nodes.sh`.
5. **The DL380p.** iLO IPMI, VLAN 104 on the switch port, the boot-mode and disk decisions, inspection, deploy.

Tests follow the lab rule: a deliberately provoked failure (a wrong IPMI password, an unknown MAC asking for DHCP, a
redeploy without the flag) is captured and asserted inside the test, and does not show as an error in a passing run.

## Out of scope

Nova and Neutron integration, multiple conductors or high availability, Redfish virtual media, RAID configuration
through Ironic, secure boot, multi-tenant networking, and changing the existing `kvm_*_vm_provision` path (it stays
as it is, beside this one).

## Decisions taken

- **D3.** Ironic's database is the database `ironic` on the lab Galera cluster.
- **D5.** VirtualBMC ports are kept in a table per hypervisor, in git (`config/bmc-ports/`), copied to the database by
  `orphera db load`, and maintained with `orphera bmc-port` (section 5a). Any VM name is allowed.
- **D4.** A node is built through Ironic when its config has `provisioned: ironic`; with `provisioned: native` or
  the field absent, it is built as now. The other new fields are named `pxe`, `bmc` and `boot_mode`, as in section 3.
  With `provisioned: ironic`, `os:` is a key in `catalogues/os-images.yaml` (for example `rocky9`), not a file name;
  a key that is not in the catalogue is refused when the config is read. Without it, `os:` keeps its present meaning
  (a file in `/var/lib/libvirt/boot/` on the hypervisor). `ConfigYaml` (`VmParams`), the MariaDB config tables and
  `orphera db load`/`export` gain the new fields.
- **D1.** The Ironic host is **iro0**, on gs9: 10.10.1.80 on the lab network (br-net101), 10.10.4.10 on the
  provisioning network (br-net104, VLAN 104, gateway 10.10.4.1), Ubuntu Noble, built the present way (section 1).
- **D2.** Ironic runs from Kolla 2025.1 images, from the tst21 registry, as the rest of the lab's OpenStack does.
- **D7.** The agent is installed by `orphera bootstrap` over SSH after the deploy, run by the apply kind (section 7).
  Later, as separate framework work with its own design: a one-time enrolment token in the configdrive, with which
  the agent makes its own key at first boot and has its certificate signed by the control host, so no long-lived
  secret is ever in a configdrive.
- **D6 (deferred).** The DL380p disk layout is decided before phase 5, not now.

## Open decisions

None for phases 0 to 4. D6 is to be decided before phase 5.
