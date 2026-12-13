# Orphera: standalone Ironic for VMs, then physical machines (design)

Status: design, for reading. No decisions taken yet beyond the outline agreed in conversation on 2026-12-13
(standalone Ironic, VMs first, physical machines later, a node config that names the OS but not an image file).
Nothing here is built. The open decisions are listed at the end.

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

One new VM (name and addresses supplied by the user), Rocky 9 or Ubuntu Noble, on a hypervisor that carries both the
lab network and the provisioning network. It runs:

| Service | Purpose |
|---|---|
| `ironic-api` | REST API, HTTP basic auth (no Keystone) |
| `ironic-conductor` | power, boot device, deploy, clean; JSON-RPC to the API (no RabbitMQ) |
| `dnsmasq` | DHCP and TFTP on the provisioning network only, for known MACs only |
| HTTP server (nginx) | iPXE scripts, the IPA kernel and ramdisk, the OS images |
| database | SQLite for a single conductor (see decision D3) |

Configured with `auth_strategy = http_basic`, `rpc_transport = json-rpc`, `enabled_hardware_types = ipmi`,
`enabled_deploy_interfaces = direct`, `enabled_boot_interfaces = ipxe`, `enabled_inspect_interfaces = agent,no-inspect`
(Ironic's built-in inspection, which replaces the separate ironic-inspector service), `dhcp_provider = none` (dnsmasq
is managed by Orphera, not by Ironic).

**dnsmasq answers only the MACs Orphera lists.** Its `dhcp-host` entries are written from the node configs that ask for
Ironic, and `dhcp-ignore=tag:!known` makes it ignore any other machine. So a machine that happens to PXE-boot on
VLAN 104 is not picked up and wiped. This is the main guard against the wrong machine being deployed.

### 2. The provisioning network

10.10.4.0/24 on VLAN 104, as planned in October. It carries only DHCP, TFTP/HTTP for the ramdisk and image, and IPA's
calls back to the Ironic API. No gateway is needed on it.

- The Ironic host has a NIC on it (for example 10.10.4.10) and a NIC on the lab network.
- Each hypervisor that will hold Ironic-built VMs needs a bridge on VLAN 104 (`br-net104`, like the other
  `br-netNNN` bridges).
- A physical node needs a switch port (or a VLAN on one of its 10G ports) on VLAN 104.

### 3. Node config

The existing `config/<node>.yaml` shape is kept. Additions, all optional, so existing configs are unchanged:

```yaml
params:
  hostname: tst60
  hypervisor: gs9                 # VMs only
  provision: ironic               # new. Absent or `image`: today's way (kvm_*_vm_provision)
  os: rocky9                      # with provision: ironic, a key in catalogues/os-images.yaml, not a file name
  boot_mode: uefi                 # new. uefi | bios
  disk: '64'
  memory: '4096'
  cpu: '2'
  nic0:                           # the lab address, set by cloud-init from the configdrive
    nic: eth0
    mac: '52:54:00:0a:01:3c'      # new: fixed MAC, needed so cloud-init matches the interface
    ipaddress: '10.10.1.60'
    bridge: br-net101
    ...
  pxe:                            # new: the provisioning NIC
    mac: '52:54:00:0a:04:3c'
    bridge: br-net104             # VMs only
  bmc:                            # new: how Ironic controls power
    driver: ipmi
    address: gs9                  # a VM: its hypervisor (VirtualBMC); a server: its iLO
    port: 6260                    # a VM: 6230 + N; a server: 623
    username: admin
    password_secret: vbmc/password
  root_device:                    # new, optional: Ironic's root device hint
    size: 64
```

For a VM, MACs are chosen by Orphera (a fixed prefix plus the address) and written into the config once, so the
domain, dnsmasq and cloud-init all agree. For a physical server they are read from the machine (inspection, or
by hand) and written into the config.

`provision: ironic` with a provision playbook (`kvm_*_vm_provision`) is refused, and the other way round, so the two
paths cannot both act on one node.

### 4. OS catalogue

`catalogues/os-images.yaml` maps an OS name to an image:

```yaml
rocky9:
  url: http://<ironic-host>:8080/images/Rocky-9-GenericCloud-Base-9.6-20250531.0.x86_64.qcow2
  checksum: sha256:...
  boot_modes: [uefi, bios]
  ssh_user: rocky
noble:
  url: http://<ironic-host>:8080/images/noble-server-cloudimg-amd64-20251201.img
  checksum: sha256:...
  boot_modes: [uefi, bios]
  ssh_user: ubuntu
```

- Images are pinned by file name and checksum: `latest` is not allowed, so a redeploy gives the same OS.
- Upstream cloud images are whole-disk images with cloud-init, which is what Ironic's `direct` deploy writes.
- A manifest on the Ironic host downloads each image once, checks the checksum and serves it over HTTP.

### 5. The VM side

A new playbook (`manifests/kvm_ironic_vm_define.scala`) on the hypervisor:

- defines the domain with `virt-install --print-xml` and `virsh define`: q35, the firmware for `boot_mode`
  (OVMF for UEFI), a **blank** qcow2 root disk of `disk` GB, the provisioning NIC **first** and `nic0` second (both
  with their fixed MACs), the guest agent channel; no cidata ISO; **not started**;
- adds the VirtualBMC endpoint (`utils/vbmc-vm.sh add`).

From then on, only Ironic powers the VM on and off. `vmctl.sh start/stop` should refuse a `provision: ironic` VM (or
go through Ironic) so the two do not fight over its power state.

Two VirtualBMC limits to deal with:

- `vbmc-vm.sh` computes the port from `tstN` names only. Either Ironic-built VMs are named `tstN`, or the port comes
  from `bmc.port` in the config.
- VirtualBMC's `bootdev` rewrites the domain's boot order. With Ironic setting `pxe` then `disk` on each deploy, that is
  what it is meant to do, but **UEFI boot-device changes through VirtualBMC are the first thing to test** (phase 2).

### 6. Typed apply kinds

Following the stance that `command` is a last resort, Ironic is driven by typed actions in the agent on the Ironic
host, which call the local Ironic API. Go agent first, as for the other typed kinds; the rules (what to do, given
the desired and observed state) stay pure in Scala in the orchestrator.

**`ironic_node`** (one per Ironic-built node), desired state from the config:

| Field | From |
|---|---|
| name, driver, driver_info (address, port, username, password) | `hostname`, `bmc` (password from the secret) |
| boot_mode, root_device, ports (the `pxe` MAC) | config |
| target state: `available` or `active` | `provision: ironic` (`active`) or an explicit `enroll-only` |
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
2. `orphera bootstrap` installs the Go agent, as for every other node. Phase 3 keeps this a separate step, as the
   provision playbooks do; folding it into the configdrive (the agent and its certificate in user-data) is a later
   choice, since it puts a credential in the configdrive.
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
  The SQLite file (or database) is therefore as sensitive as the secrets store and is root-only on the Ironic host.
- The configdrive holds the SSH public key only, no private keys or agent certificates (phase 3).
- dnsmasq ignores unknown MACs (section 1), and destructive actions need explicit flags (section 6).

## Phases

Each phase is a branch, tested on the lab and merged before the next one starts.

1. **Ironic host.** The VM, `br-net104` on its hypervisor, the services (Kolla 2025.1 images), dnsmasq for known
   MACs, the HTTP server, the IPA kernel and ramdisk, the OS catalogue with `rocky9` and `noble`. Test: the API
   answers with auth and refuses without it; the images are served with the right checksums.
2. **Blank VM and enroll.** `kvm_ironic_vm_define.scala`, VirtualBMC endpoint, the node enrolled by hand with the
   `baremetal` CLI (just for this phase), `manage`, `provide`, power on and off through Ironic. Test: Ironic's power
   state agrees with libvirt; `bootdev pxe` then `disk` in UEFI and BIOS.
3. **Deploy.** Deploy `rocky9` and `noble` to a blank VM with a configdrive; SSH up at the right address; `orphera
   bootstrap`; one ordinary manifest applied. Undeploy and deploy again. Test: `manifests/test_ironic.sh`.
4. **Apply kinds.** `ironic_node` and `ironic_image` (Go agent first), replacing the CLI of phase 2; check mode;
   drift report on a changed `os:`; the redeploy and delete flags.
5. **The DL380p.** iLO IPMI, VLAN 104 on the switch port, the boot-mode and disk decisions, inspection, deploy.

Tests follow the lab rule: a deliberately provoked failure (a wrong IPMI password, an unknown MAC asking for DHCP, a
redeploy without the flag) is captured and asserted inside the test, and does not show as an error in a passing run.

## Out of scope

Nova and Neutron integration, multiple conductors or high availability, Redfish virtual media, RAID configuration
through Ironic, secure boot, multi-tenant networking, and changing the existing `kvm_*_vm_provision` path (it stays
as it is, beside this one).

## Open decisions

- **D1.** The Ironic host: its name, hypervisor and addresses (lab network and 10.10.4.0/24).
- **D2.** Container images (Kolla 2025.1 from the tst21 registry) or distribution packages for Ironic.
- **D3.** Database: SQLite (simplest, single conductor) or the existing Galera cluster.
- **D4.** The field names in the config (`provision`, `pxe`, `bmc`, `boot_mode`), and whether `os:` changes meaning
  with `provision: ironic` or a new field (`os_name:`) is used instead.
- **D5.** VM names for Ironic-built VMs: `tstN` (VirtualBMC ports as today) or any name with `bmc.port` in the config.
- **D6.** The DL380p disk layout under Ironic: a bootable logical drive for the OS, or a separate boot device with
  all drives in HBA mode.
- **D7.** Whether the Orphera agent bootstrap stays a separate step or goes into the configdrive later.
