# The prod OpenStack cloud

The prod cloud is an OpenStack cloud built with Orphera on five VMs on the hypervisor gs9: three control nodes
(prod0, prod1, prod2) and two compute nodes (prod3, prod4). Cinder and Glance use pools on the lab Ceph
cluster. This page says where its configuration lives, how it is built, how to stop it, and how to start it
again from cold.

Status: the build, shutdown and startup scripts are written to the site file below. The shutdown and the startup
after it ran clean on the real nodes on 2026-12-06. Horizon and Skyline are applied and working on the real
nodes.

## One site file

Every name, address and port is in `config/prod-site.env` (plain `KEY=VALUE`, `#` comments, no `$` or backticks):

- the VIP, its DNS name and prefix; the control and compute nodes with their addresses; the one-writer node
  (`PROD_INIT_NODE`, prod0) that runs database syncs, registrations and migrations;
- the provider network (NIC, bridge, physnet, CIDR, gateway, pool), DNS servers and zone secondaries;
- the Kolla registry and cache, every service port (`PROD_PORT_*`), Ceph monitors, pools, users and the RBD
  secret UUID.

Three kinds of reader use it: the manifests (`manifests/prod_*.scala`, each with a small private `ProdSite`
object over the generic `SiteFile` reader; a missing file or key stops the run naming both), the shell scripts
(`utils/prod-site.sh`, sourced), and the checker. `inventory.yaml` (`cluster_ip`) and `config/<node>.yaml`
(`nic0` address) still describe the same nodes for the other tools, so after any change run:

    utils/prod-site-check.sh

It compares the three, checks that the init node is a control node, that no address is used twice, that the VIP
is not a node address, and that every `PROD_*` key a manifest names is in the file. `make check-manifests` only
compiles, so a missing key would otherwise show at apply time.

## Building

    utils/prod-build.sh                 # dry run: only reads (which VMs answer, which secrets exist)
    utils/prod-build.sh --yes           # build; stops at the first failure and prints the resume command
    utils/prod-build.sh --yes --from nova
    utils/prod-build.sh --yes --only horizon
    utils/prod-build.sh --list

`--from` and `--only` cannot be combined. The steps, in order:

| Step | What it does |
|---|---|
| `vms` | creates the VMs whose agent does not answer (`manifests/mk-new-and-empty.sh`); an existing VM that does not answer is never replaced |
| `secrets` | every secret the manifests read that does not exist yet: random passwords, the Keystone CA, certificate and keys, the Designate secrets, the compute nodes' SSH key pair (`utils/prod-nova-ssh-secrets.sh`), the two cephx keys. Existing secrets are left alone |
| `ceph` | pools and users for Cinder and Glance |
| `galera` | MariaDB Galera, then haproxy and keepalived (the VIP) |
| `messaging` | etcd, memcached, RabbitMQ |
| `keystone`, `placement`, `glance`, `cinder`, `designate`, `neutron`, `nova` | database, then service on the control nodes; API ports checked on every node and on the VIP |
| `compute` | nova-compute and the Open vSwitch agent on prod3 and prod4, SSH between the two for resize, then host discovery |
| `horizon` | dashboard with Apache and TLS on each control node, sessions in memcached |
| `skyline` | its database, then the console with nginx and TLS on each control node |
| `trove` | database as a service: database, the `trove` vhost and user on RabbitMQ, trove-api, taskmanager and conductor on each control node (the VIP's port 8779 through haproxy), the guest image built on tst21 and uploaded to the prod Glance, and the mysql datastore |
| `octavia` | load balancers: database, the `octavia` vhost and user on RabbitMQ, octavia-api, worker, health manager and housekeeping on each control node (the VIP's port 9876 through haproxy), each node's health-manager port on the amphora network (`lb-mgmt-net`, 192.168.200.0/24), the amphora image and a test load balancer on prod0. The certificate authorities come from `utils/prod-octavia-secrets.sh` (run by the `secrets` step) |
| `capi` | the Cluster API management cluster for Magnum: the VM prod5 on gs9 (10.10.1.25, `config/prod5.yaml`; made here if its agent does not answer, and by the `vms` step too), then a single-node k3s on it with Cluster API, the OpenStack provider (CAPO), cert-manager, the addon provider and the janitor (`manifests/prod_capi_management_cluster.scala`). The port 6443 is checked from the control nodes. The next stage (Magnum) uses it |
| `magnum` | Kubernetes clusters as a service: database, the `magnum` vhost and user on RabbitMQ, magnum-api (VIP port 9511 through haproxy) and magnum-conductor on each control node with the `magnum-capi-helm` driver, which builds clusters through the management cluster on prod5. Before it applies, `utils/prod-capi-kubeconfig.sh` stores prod5's kubeconfig in the secret store (`prod/capi/kubeconfig`). On prod0 only: the registration (with the `magnum` trustee domain), database sync, flavor `orphera.k8s`, key pair `orphera-magnum`, the node image (downloaded on prod0), the template `orphera-k8s` and a test cluster that is created and deleted (15-40 minutes the first time) |
| `e2e` | `utils/prod-cloud-test.sh` |

It only applies and never tears down, and every manifest is idempotent, so running it on a built cloud shows no
changes. A `--yes` run logs to `/tmp/prod-build.<time>.log`. Needs the secret store (`orphera secrets init`),
the hypervisor's agent answering, the Ceph admin node, an image cache or registry reachable from the nodes, and
for `e2e` the OpenStack client (`utils/openstack-client-setup.sh`, then `utils/prod-openrc.sh`).

`orphera apply --check` on a cluster playbook (Galera, haproxy and keepalived) used to be no dry run at all: it
rewrote haproxy.cfg and restarted haproxy on all three nodes. It is now one: each task that would change a node
prints `would ...` and does nothing, an `apply` task inside it is only observed and compared, and health checks
are not waited for. The dry run of `prod-build.sh` now runs it on every manifest. On a cloud that is not built yet
a check can fail because its nodes do not exist; that is reported and the dry run goes on.

## Using it

- Horizon: `https://prod.ljalbinson.com/` (port 443 through the VIP).
- Skyline: `https://prod.ljalbinson.com:9999/`.
- Sign in as `admin`, domain `Default`, with the secret `prod/keystone/admin`
  (`orphera secrets get prod/keystone/admin`).
- The certificate is made by the Keystone CA (`orphera secrets get prod/keystone/ca-crt`); import it into the
  browser or accept the warning.
- Command line: run `utils/prod-openrc.sh` once (it needs the client from `utils/openstack-client-setup.sh`), then
  in any shell `source ~/.config/openstack/prod-openrc.sh` and use `openstack` as admin
  (`OS_AUTH_URL=https://<VIP name>:5000/v3`, `OS_CACERT` the prod Keystone CA, the password read from the secret
  store when you source it, never written to the file). `deactivate-openstack` leaves again. The lab's file
  (`admin-openrc.sh`) sets the same variables: source one or the other, not both in the same shell.
- Object storage (S3 and Swift): `https://prod.ljalbinson.com:8080`; how to use it is in
  [PROD-OBJECT-STORAGE.md](PROD-OBJECT-STORAGE.md).
- Tempest (the OpenStack test suite) is on prod0: [PROD-TEMPEST.md](PROD-TEMPEST.md).

## Stopping the cloud

    utils/prod-shutdown.sh                 # dry run
    utils/prod-shutdown.sh --yes           # stop the services, stage by stage
    utils/prod-shutdown.sh --yes --poweroff  # then power the VMs off (prod5 too)
    utils/prod-shutdown.sh --yes --poweroff --ceph  # and the lab Ceph cluster too, last

It refuses while a compute node runs guests (stop or shelve them first, or `--allow-instances` to kill them with
the node). The order is the reverse of the build:

1. check that no guests run on prod3 and prod4;
2. Magnum, then k3s on prod5 (the Cluster API management cluster, stopped with `k3s-killall.sh` so its state is closed cleanly; skipped when prod5 does not answer), then Octavia, Trove, Skyline and Horizon;
3. compute: nova-compute, then the Open vSwitch agent;
4. Nova (api, novncproxy, scheduler, conductor);
5. Neutron (server, then l3, dhcp, Open vSwitch agents);
6. Cinder (backup, then volume, before etcd, which holds their locks);
7. Designate;
8. Glance, Placement, Keystone;
9. etcd, memcached, RabbitMQ;
10. haproxy and keepalived, so the VIP is gone before the database;
11. Galera one node at a time: prod2, prod1, then prod0. prod0 stops last, holds the newest data, and its
    `grastate.dat` then says `safe_to_bootstrap: 1`; the script prints it.

The lab, the Ceph pools and gs9 are not touched unless `--ceph` is given. With `--poweroff` the VMs stay defined on
gs9 (compute first, then prod2, prod1, prod0).

**Everything at once.** `utils/shutdown-all.sh` runs the whole sequence from scala0: the VMs that use the lab Ceph
cluster (groups `k8s` and `openstack`), then `prod-shutdown.sh --yes --poweroff --ceph`, then
`lab-shutdown.sh --yes --poweroff`, then `stop-vm.sh --parallel 10 --node-groups all` for every VM still running, then
a report of what libvirt still lists as running. Without `--yes` it is a dry run. It stops at the first stage that
fails, never uses `--force`, and leaves out the machine it runs on. `--keep-ceph` leaves Ceph and its VMs up;
`--allow-instances`, `--allow-jobs` and `--wait SECONDS` pass through. Start again with
`utils/lab-startup.sh --yes --start-vms`, then `utils/prod-startup.sh --yes --start-vms`.

`--ceph` adds a last stage that stops the lab Ceph cluster (tst0, tst1, tst2) in the way Ceph's own documentation
gives for a power-down. It is not the default, because that cluster serves the lab too (its Cinder and Glance, CephFS,
the Kubernetes CSI); stop those first. The stage refuses unless every placement group is active, sets any CephFS file
system down, sets the flags `noout`, `norecover`, `norebalance`, `nobackfill`, `nodown` and `pause`, writes a marker
file (`/var/lib/orphera/prod-ceph-shutdown`) on the Ceph admin node, then stops `ceph.target` on tst2, tst1 and
tst0 (the admin node last) and checks that no Ceph container is left. With `--poweroff` the three Ceph VMs are
powered off after the prod VMs. A complete shutdown for a planned power-off is `--yes --poweroff --ceph`.

## Rotating a Galera secret

Orphera does not change a password on a running service by itself; a rotation is the new value in the store and a
run of the playbook that uses it. Copy the store first: `cp -p ~/.config/orphera/secrets.age
~/.config/orphera/secrets.age.bak-$(date +%Y%m%d-%H%M%S)`, and delete the copy afterwards, because it holds the old
values. `orphera secrets generate` leaves an existing secret alone, so remove it first.

- `prod/galera/clustercheck`: `orphera secrets rm`, `orphera secrets generate`, then
  `orphera apply manifests/prod_mariadb_haproxy_keepalived.scala` (`--check` first). It changes the `clustercheck`
  user and the check script on all three nodes. Run it when nothing is being built: for a moment the check can
  fail on every node, and haproxy then drops the database sessions. Done on prod 2026-12-06: the login through
  the VIP and `:9200` on all three nodes answered after it.
- `prod/galera/sst`: `orphera secrets rm`, `orphera secrets generate`, then
  `orphera apply manifests/prod_galera_rotate_sst.scala` (`--check` first). It changes the `sst_user` account,
  the `wsrep_sst_auth` line of `60-galera.cnf` and the running value, without restarting MariaDB. Run it when no
  node is joining the cluster. Done on prod 2026-12-06 with no restart, and a forced full state transfer to prod2
  (donor prod1) then worked with the new password.

## Cold start

After an unclean shutdown of all nodes, see [PROD-COLD-START-INCIDENT.md](PROD-COLD-START-INCIDENT.md) (Galera with no safe
node, and the Designate zone that is not loaded). After a shutdown (or a power loss), from scala0:

    utils/vmctl.sh start --nodes prod0,prod1,prod2,prod3,prod4,prod5   # only if the VMs are off
    utils/prod-startup.sh                                        # dry run
    utils/prod-startup.sh --yes [--start-vms] [--bootstrap <node>]

The prod volumes, images and backups are pools of the lab Ceph cluster (tst0, tst1, tst2), which `prod-shutdown.sh`
stops only with `--ceph`, so it is normally still running. After a power loss, or when the lab was stopped too, it has to
be up before Glance and Cinder can work. `--start-vms` does the first command for you (prod5 included), starts the Ceph VMs
first, and waits for the agents. The stages, stopping at the first that fails:

1. VMs started and the agent answering on each.
2. **Ceph.** Waits up to 15 minutes until all three monitors are in quorum and every placement group is active
   (`HEALTH_WARN` is accepted). Without `--start-vms` it stops at once, naming the Ceph nodes, when the Ceph
   admin node does not answer. If `prod-shutdown.sh --ceph` stopped the cluster (its marker file is on the admin
   node), the flags it set are cleared now, and the CephFS file systems brought up again; a flag you set by hand is
   left alone, because without the marker nothing is unset.
3. **Galera.** The bootstrap node is the one whose `grastate.dat` says `safe_to_bootstrap: 1` (prod0 after
   `prod-shutdown.sh`). The script refuses to guess when no node or several say so: then choose with
   `--bootstrap <node>`, the node with the newest data (highest `seqno`). A node that is up but in no cluster is
   stopped first. The bootstrap node runs `galera_new_cluster`, the others join; it waits for
   `wsrep_cluster_size` 3. A cluster that is already running is left alone and only missing nodes are started.
4. haproxy and keepalived (the VIP).
5. etcd, memcached, RabbitMQ (all three together; each waits for the others).
6. Keystone, Placement, Glance.
7. Cinder (api, scheduler, volume, backup).
8. Neutron (server, then the Open vSwitch, dhcp and l3 agents).
9. Nova (conductor, scheduler, api, novncproxy).
10. Designate.
11. Horizon and Skyline, then Trove (conductor, taskmanager, api), then Octavia (the health-manager port, then housekeeping, worker, health manager, api), then Magnum (conductor, api).
12. Compute (Open vSwitch agent, then nova-compute on prod3, prod4).
13. The Cluster API management cluster: k3s on prod5 is started if it is not running (it is enabled, so it starts
    with the VM, but then before the cloud is up and its OpenStack controller retries), and the script waits for the
    node to be Ready and every deployment Available, then checks port 6443 from prod0. A prod5 that does not answer
    is skipped with a note: Magnum cannot build clusters until it is up.
14. Checks: first `utils/prod-nova-heal.sh` (see below), then, each retried for up to 5 minutes, the Nova
    services, the Neutron agents (11 with both compute nodes) and the compute nodes' own report.

Units that already run are left alone; a unit that failed during boot (its database was not up) is reset and
started again; a unit that does not exist on a node is skipped.

If a stage fails, fix the cause and run the same command again: finished stages are no-ops.

Known trouble spots:

- **RabbitMQ**: if a node was the last to stop and the others cannot start it, run `rabbitmqctl force_boot` on
  it; the stage fails and says so.
- **Galera, all nodes crashed** (no node says `safe_to_bootstrap: 1`): compare `seqno` in
  `/var/lib/mysql/grastate.dat` (or `mysqld --wsrep-recover`), then use `--bootstrap` with the node that has the
  highest. `manifests/galera_cold_start.scala` and `utils/galera-cold-start.sh` are the lab's equivalent.
- **Glance restarting, Cinder and Nova slow**: the lab Ceph cluster is down or unreachable (Glance logs `RADOS timed out`). Start tst0, tst1 and tst2; the services recover by themselves.
- **Nova API answering HTTP 500 to some calls** (keypair or flavor calls fail, `GET /` still answers 200): an
  Apache worker of the API failed while it started, because the database was cut at that moment (haproxy
  restarting, Galera starting), and stays broken until `orphera-nova-api.service` is restarted. Run
  `utils/prod-nova-heal.sh`: on each control node it makes twelve database calls to the node's own API and, when
  one fails, restarts the service and calls again (`orphera-nova-api probe` only checks, `heal` also repairs).
  `utils/prod-build.sh` runs it after every apply of the haproxy manifest, which restarts haproxy on all three
  nodes at once, and `prod-startup.sh` before its checks.
- **VIP not answering**: check keepalived on the control nodes (first node MASTER 101, then 100, 99).

When it has finished, `utils/prod-cloud-test.sh` runs the full check (token, image, instance on the provider
network, Ceph-backed volume, cleanup).

## Resizing and moving servers (SSH between the compute nodes)

The instances' disks are files in `/var/lib/nova/instances` on the compute node, not on Ceph. To resize a server (or
cold-migrate it) onto the other compute node, Nova copies the disk: nova-compute, as the `nova` user in its container,
runs `ssh <the other node's IP> mkdir -p ...` and `scp` (which with OpenSSH 9 uses the SFTP subsystem). Without SSH
between the nodes the resize fails in a few seconds on the old node (`Resize error: not able to execute ssh command`),
Nova puts the server back to active, and the user only sees the flavor unchanged; a Trove resize waits for its 900 s
timeout first. A resize onto the same node does not use SSH.

`prod_nova_compute.scala` sets it up on prod3 and prod4 with one shared ed25519 key pair, made once by
`utils/prod-nova-ssh-secrets.sh` (run by `utils/prod-build.sh --only secrets`; it keeps `prod/nova/ssh-key` and
`prod/nova/ssh-pub` in the secret store and does nothing if both exist):

- in `/var/lib/nova/.ssh` (the `nova` user's home in the container, the same directory on the host): the private key
  `id_ed25519` and an ssh `config` that names the other nodes' addresses, the account `nova-kolla`, the key,
  `BatchMode yes` and `StrictHostKeyChecking accept-new`;
- the host account `nova-kolla` (uid 42436, the uid of `nova` in the container; it already existed for libvirt) now has
  `/var/lib/nova` as its home and `/bin/sh` as its shell (it was `nologin`); it has no password, and its
  `authorized_keys` holds only this public key, as `from="10.10.1.23,10.10.1.24",restrict ssh-ed25519 ...`, so that
  only the two compute nodes can use it and the login gets no terminal and no forwarding.

To set it up on a cloud that exists:

```
utils/prod-nova-ssh-secrets.sh
orphera apply manifests/prod_nova_compute.scala --check
orphera apply manifests/prod_nova_compute.scala
```

nova-compute is not restarted (no file it reads changes). The apply checks that the image has `ssh` and `scp` and that
the container's `nova` user has `/var/lib/nova` as its home, and that this user can read its key and finds the account
in its ssh config. The login itself depends on both nodes, so it is tried by hand, in both directions (the first
connection records the other node's host key in `/var/lib/nova/.ssh/known_hosts`):

```
orphera run --nodes prod3 --timeout 60 -- podman exec --user nova nova-compute ssh -n 10.10.1.24 'echo prod3 reaches prod4 as $(id -un)'
orphera run --nodes prod4 --timeout 60 -- podman exec --user nova nova-compute ssh -n 10.10.1.23 'echo prod4 reaches prod3 as $(id -un)'
```

Each prints `... as nova-kolla`. To try a resize itself, as admin: `openstack server resize --flavor <bigger flavor>
<server>` on a server that is running, wait for `VERIFY_RESIZE`, then `openstack server resize confirm <server>`;
`openstack server show -c OS-EXT-SRV-ATTR:host <server>` shows the node it moved to (Nova's default is to resize onto
the other node, `allow_resize_to_same_host` is off). Nova refuses to make a root disk smaller.

Tested on a stand-in sshd (`utils/test-prod-nova-ssh-secrets.sh` and a run of the same account, key options and
config against OpenSSH 9.6): the login of a password-less account with the `from=`/`restrict` key, `ssh ... mkdir -p`
and `scp` of a file work, and another source address is refused.

On the cloud (2026-12-29): the apply changed `nova-kolla` and made the four files on prod3 and prod4 without restarting
nova-compute; `ssh -n` from the nova-compute container of each node to the other printed `... as nova-kolla`; and the
Trove Tempest test `TestInstanceActionsMySQL.test_resize`, which had failed after 947 s with the old flavor, passed in
245 s.

## Load balancers (Octavia)

`utils/prod-build.sh --only octavia` (after `trove`) builds Octavia on prod0, prod1 and prod2. Every load
balancer is an amphora, a small VM (flavor `orphera.amphora`) that runs HAProxy; the controllers reach it over
the VXLAN network `lb-mgmt-net` (project `service`) through a port `o-hm0` that each control node plugs into
`br-int`. The addresses of those three ports are fixed in the site file (`PROD_OCTAVIA_HM_NODES`) so that every
node's `octavia.conf` can name all three health managers. The two certificate authorities and the controller
certificate are made once by `utils/prod-octavia-secrets.sh` and held in the secret store (`prod/octavia/*`); all
three nodes use the same ones, so a load balancer made by one node is managed by another after a failover. Do not
remove them while load balancers exist.

The amphora image is the Octavia project's test image, downloaded on prod0 from tarballs.opendev.org; if prod0
cannot reach it, put the file at `/var/lib/orphera/octavia/amphora.qcow2` on prod0 and run the step again. The
step ends with a real test on prod0: a load balancer is made, answers an HTTP request through its amphora and is
deleted (several minutes the first time; `/var/lib/orphera/octavia/cycle.stamp` on prod0 decides whether the next
run repeats it).

The amphorae are guests on the compute nodes, so `utils/prod-shutdown.sh` refuses while a load balancer exists
unless `--allow-instances` is given; after a cold start the load balancers come back with the compute nodes (the
health managers fail over an amphora that does not answer).

## Things to do on your side

Nothing is open.

## Cluster API management cluster (prod5)

prod5 is a VM on gs9 with 4 vCPU, 8 GB and a 60 GB disk, at 10.10.1.25 (`PROD_CAPI_NODE` in `config/prod-site.env`).
It is not an OpenStack node: it runs only k3s with Cluster API, which Magnum asks to build Kubernetes
clusters in this cloud. Build it with `utils/prod-build.sh --yes --only capi`. The kubeconfig is
`/var/lib/orphera/capi/kubeconfig` on prod5, with the server `https://prod5.ljalbinson.com:6443`, and the versions
installed are in `/var/lib/orphera/capi/versions.txt`. Pin versions with the environment variables named at the top of
`manifests/prod_capi_management_cluster.scala` before running it. prod5 needs internet access (get.k3s.io, GitHub,
ghcr.io, quay.io, registry.k8s.io). `utils/prod-shutdown.sh` stops its k3s cleanly after Magnum (and powers the VM off first with `--poweroff`), and
`utils/prod-startup.sh` starts k3s again after the compute nodes and waits for the controllers; either skips prod5
when it does not answer.

## Kubernetes clusters (Magnum)

`utils/prod-build.sh --yes --only magnum` (after `capi`) builds Magnum on prod0, prod1 and prod2. It first runs
`utils/prod-capi-kubeconfig.sh`, which reads `/var/lib/orphera/capi/kubeconfig` on prod5 and keeps it in the secret
store as `prod/capi/kubeconfig`; each control node gets it as `/var/lib/orphera/magnum/kubeconfig` (mode 0600). The
`helm` binary is installed on each node (`HELM_VERSION`, default v3.16.4), and the `magnum-capi-helm` driver is
installed with pip into `/var/lib/orphera/magnum/pylib`; run the step again to move all nodes to a newer driver, as
the nodes install it one after the other.

The registration, database sync, flavor, key pair, node image, template, route check and test cluster run on prod0
only; prod1 and prod2 wait for the sync. The test cluster is created from the template `orphera-k8s` and deleted
again: the first run takes 15-40 minutes (the image download, then the cluster). `/var/lib/orphera/magnum/cycle.stamp`
on prod0 decides whether the next run repeats it, and `/var/lib/orphera/magnum/cycle.log` has the output (the last
four lines are shown when it fails). The cluster's API is on a floating IP of the provider network
(`PROD_PROVIDER_POOL_START`), which prod0 and prod5 must be able to reach: the step checks the route from prod0 and
fails with a message when it is missing. The nodes of a cluster need internet access (registry, GitHub). Shutdown and
startup stop and start the Magnum units, and prod5's k3s (see above). Kubernetes clusters that Magnum built are
instances of this cloud: the shutdown refuses while they run (delete them, or `--allow-instances` kills them with
the node).
