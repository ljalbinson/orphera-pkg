# Tempest on the prod cloud

Tempest is the OpenStack project's own test suite: it uses the cloud's public APIs the way a user would, creating
servers, networks, volumes and images and deleting them again. This page says what Orphera sets up for it on the prod
cloud, how to run it, how to read the result, and what each skipped test means. The core services (Keystone, Glance,
Nova, Neutron, Cinder) and the Designate Octavia and Trove plugins' tests are covered (the Octavia ones are its API tests, the Trove ones its MySQL scenario tests); the Magnum plugin is not set up yet.

What was run on prod0:

- 2026-12-20, `smoke`: 81 tests, 57 passed, 24 skipped, 0 failed, about 5 minutes.
- 2027-01-01, `smoke`, with the object storage tests: 89 tests, 69 passed, 20 skipped, 0 failed, 4 min 41 s.
- 2026-12-20, `full`: 679 tests in 10,755 s (about three hours): 425 passed, 209 skipped, 45 failed. The failures were
  the cloud's, not the tests': see *What the first full run found*.
- 2026-12-20, a re-run of the failed groups after the first fixes: 310 tests, 215 passed, 81 skipped, 14 failed. The
  14 were the backup service that did not exist, a Glance import fault and two test-setup limits; those are fixed
  or explained below.
- 2026-12-21, `full`, after the fixes above (Cinder CA, the role `service` for `nova`, the `reader` role in
  `accounts.yaml`, the backup service, Glance's `worker_self_reference_url`): 751 tests in 3,572 s (about an hour): 538
  passed, 209 skipped, 4 failed. Three are expected (see *The failures that remain*); the fourth, a `setUpClass` error
  of `ServersTestJSON`, was a missing second account, which is now made (see *What the second full run found*). The
  volume, snapshot and backup tests all pass.
- 2026-12-21, `ServersTestJSON` and the other classes of `test_servers`, after the second account was made: 12 tests,
  7 passed, 5 skipped (microversions the cloud is not configured for), 0 failed, 187 s. These 7 had not run before.
- 2026-12-22, `full`, with the second account: **764 tests in 4,395 s (73 minutes): 556 passed, 205 skipped, 3
  failed**, and the three are the expected ones below. The earlier run had 751 tests and 538 passed; the extra tests
  are the ones that need the reader account, which now run. Nothing else fails: volumes, snapshots, backups, Glance
  imports, server actions and networks all pass.
- 2027-01-01, `full` (`full5.log`), after the `service` roles, the SSH between the compute nodes and the Octavia quotas:
  764 tests in 3,821 s (64 minutes): 554 passed, 205 skipped, 5 failed. Three are the expected ones; the other two were
  snapshot tests that ran while a Ceph node was being restarted (see *When something fails*).
- 2027-01-01, the snapshot tests again (`tempest.api.volume.test_volumes_snapshots`), with Ceph steady: 25 tests in 172 s,
  25 passed. So only the three expected failures remain.

## What is where

Everything is on the first control node (prod0).

| What | Where |
|---|---|
| Tempest 43.0.0 (the tag for OpenStack 2025.1) and the OpenStack client, in a Python virtualenv | `/opt/orphera-tempest/venv` |
| The command to run it | `/usr/local/sbin/orphera-tempest` |
| The script that prepares the cloud (admin) and writes the configuration | `/usr/local/sbin/orphera-tempest-fixtures` (`check` or `ensure`) |
| The workspace: configuration, logs, results of earlier runs | `/var/lib/orphera-tempest/workspace` |
| The configuration Tempest reads | `/var/lib/orphera-tempest/workspace/etc/tempest.conf` and `accounts.yaml` (both 0600) |
| The passwords (admin, for the fixtures script; the `tempest` user) | `/etc/orphera-tempest/env` (0600, root) |
| The prod Keystone CA | `/etc/orphera-tempest/ca.crt` |

It is made by two descriptions, applied in this order:

    orphera apply manifests/prod_tempest_account.scala     # the Keystone projects `tempest` and `tempest-alt` and their users (and the further users the Designate and Octavia plugins ask for)
    orphera apply manifests/prod_tempest_install.scala     # the install, the fixtures and the configuration

Both are safe to run again; a second run changes nothing. The install description needs the secret
`prod/tempest/password` (`orphera secrets generate prod/tempest/password`, once) and reaches pypi.org,
releases.openstack.org and download.cirros-cloud.net from prod0.

## Who Tempest runs as

Tempest creates and deletes real resources, so it never runs as `admin`. It runs as the user `tempest` (role `member`)
in the project `tempest`, which has its own quotas, and, for the test classes that ask for a second set of credentials,
as the user `tempest-alt` in the project `tempest-alt`, which is set up the same way. Both users have the one password,
the secret `prod/tempest/password`. The only thing that uses admin is the fixtures script, once, when it is applied.

The fixtures script makes, and the next apply puts back if anyone deletes them:

- quotas for each of the two projects: 10 instances, 10 cores, 16 GB of RAM, 10 volumes (100 GB), 10 snapshots, 10
  backups, 10 floating IPs, 20 networks and subnets, 100 ports, 5 routers, 50 security groups, 500 security group
  rules. They keep a runaway test from using up the cloud.
- two public flavors, `tempest.nano` (1 vCPU, 256 MB, 1 GB) and `tempest.micro` (1 vCPU, 384 MB, 2 GB);
- two public copies of the cirros 0.6.3 image (`cirros-0.6.3-tempest` and `-alt`), downloaded once and checked against
  the MD5SUMS the cirros site publishes;
- in each project, the network `tempest-net` (10.99.0.0/24) with the router `tempest-router` to the external network
  `provider` (the two projects have separate networks and routers of the same names);
- `tempest.conf` and `accounts.yaml`, made from the ids of all of the above, the Neutron extensions the cloud really has,
  and the volume service's catalog type (`volumev3`).

Tempest uses the two pre-provisioned accounts in `accounts.yaml` instead of making users and projects itself. A test
class takes one account for each set of credentials it asks for (`ServersTestJSON` asks for two: the primary user and
a project reader), so a class needs as many accounts as it asks for, and a second class cannot run at the same time:
every run is `--concurrency 1`.

## Running it

Three scripts in `utils/`, run from scala0, do the work of the sections below: `tempest-check.sh` says whether the
cloud is ready, `tempest-start.sh` starts a full run, `tempest-progress.sh` shows how far it is and, at the end, the
result.

    utils/tempest-check.sh       # READY or NOT READY, with each problem named; changes nothing
    utils/tempest-start.sh       # checks, asks, then starts the full run detached in a log of its own (full3.log, ...)
    utils/tempest-progress.sh    # tests done, failed so far, time left (a guess); at the end the Totals and the failing tests

`--verb designate`, `--verb octavia`, `--verb trove` or `--verb magnum` on `tempest-start.sh` and `tempest-progress.sh` runs and follows that plugin's API tests
instead (the unit `orphera-tempest-octavia`, the logs `octavia.log`, `octavia2.log`, ...). Only one run can go at a time, whatever
its verb: the start is refused while any of the units is running, and the check says so.

`tempest-start.sh` refuses to start when the check fails, when the run is already going, or when the log exists;
`--yes` skips the question, `--log NAME` chooses the log, `--skip-check` skips the check. `tempest-progress.sh --log
NAME` reads another log and `--expected N` sets the number of tests for the percentage (default 764, the last full run; 283 for
`designate`; about 600 for `octavia`). `--help` on each
shows the rest. The commands they run on prod0 are the ones written out below.

From scala0, as the operator:

    orphera run --nodes prod0 --timeout 1800 -- /usr/local/sbin/orphera-tempest smoke

`smoke` runs the tests Tempest itself marks as smoke tests: about 80 across the five services, around five minutes. The plugins
mark some of their own tests as smoke tests too (Designate's and Octavia's); `smoke` leaves them out, because they ask
for accounts that `workspace/etc` does not have and would fail there. (After the Designate plugin was installed and before this
was fixed, `smoke` would have included Designate's.)
Run it after anything that changes the cloud, and after a cold start (`PROD-CLOUD.md`, *Cold start*).

For the API tests of Nova, Glance, Neutron and Cinder (several hundred; expect an hour or more), start it detached
so that it survives a closed terminal, and look at it later:

    orphera run --nodes prod0 -- systemd-run --unit=orphera-tempest-full --collect \
        --property=StandardOutput=append:/var/lib/orphera-tempest/full.log \
        --property=StandardError=append:/var/lib/orphera-tempest/full.log \
        /usr/local/sbin/orphera-tempest full
    orphera run --nodes prod0 -- sh -c 'systemctl is-active orphera-tempest-full; tail -n 3 /var/lib/orphera-tempest/full.log'

The log is opened in append mode: give each run a log of its own (`full2.log`, ...), or the Totals of an earlier run
stay in the file. It makes load on the cloud (servers, volumes and networks are created and deleted), so run it when
nobody else needs the cloud. Anything else goes to `tempest` as it is given, for example one group of tests:

    orphera run --nodes prod0 --timeout 1800 -- /usr/local/sbin/orphera-tempest run --concurrency 1 \
        --regex tempest.api.compute.servers.test_create_server

Always give `--concurrency 1` to `run`. Without it Tempest starts one worker per CPU, each worker takes accounts from
`accounts.yaml` for itself, and the two accounts are used up at once: the other workers fail in `setUpClass` with
`Insufficient number of users provided` (`smoke` and `full` set it themselves). It is not a fault of the cloud.

`orphera-tempest run --help` shows the other options.

## Before a full run

`utils/tempest-check.sh` does all of this and prints READY or NOT READY. The commands by hand:

A run that starts on a cloud with a broken service, or with the last run's leftovers, fails for reasons that have
nothing to do with the tests: a project that still holds ten volumes gives `OverLimit` on the first volume test. So
look first (read-only; `orphera run` stops after 60 s unless `--timeout` says otherwise):

    orphera run --nodes prod0 --timeout 120 -- sh -c 'set -a; . /etc/orphera-tempest/env; set +a; \
      O=/opt/orphera-tempest/venv/bin/openstack; \
      systemctl is-active orphera-tempest-full orphera-tempest-rerun; \
      $O compute service list -c Binary -c Host -c Status -c State; \
      $O volume service list -c Binary -c Host -c Status -c State; \
      $O network agent list -c Binary -c Host -c Alive -c State; \
      for p in tempest tempest-alt; do echo "== $p"; $O server list --project $p -c ID -c Status; \
      $O volume list --project $p -c ID -c Status; $O volume snapshot list --project $p -c ID -c Status; done; \
      $O volume backup list --all-projects -c ID -c Status; \
      $O image list -c Name -c Status'

Go on only if:

- both units say `inactive` (a second run at the same time shares the one account and breaks both);
- every service and agent is `up` (`:-)` for the network agents): three `nova-scheduler` and `nova-conductor`, `nova-compute`
  on prod3 and prod4, three `cinder-scheduler`, three `cinder-volume`, three `cinder-backup`, and the Neutron agents;
- the lists for the projects `tempest` and `tempest-alt` (servers, volumes, snapshots) and the backup list are empty;
- no image named `tempest-test-...` is left in `queued` status. A failed import test leaves one; delete it with
  `openstack image delete <name>`.

`utils/tempest-check.sh` does not look at Ceph. Look at it as well, and do not restart a Ceph node (tst0 to tst2) during a run:

    orphera run --nodes tst0 --timeout 120 -- sh -c 'cephadm shell -- ceph -s 2>/dev/null'

It should show three monitors in quorum, all six OSDs up and every placement group `active+clean`.

If the project is not empty, see *Resources left behind* below.

## Reading the result

A run ends with a block like this:

    Totals
    Ran: 81 tests in 281.4926 sec.
     - Passed: 57
     - Skipped: 24
     - Failed: 0

`orphera-tempest last` shows the previous run again and `orphera-tempest failing` lists the tests that failed in it;
the full results are in `/var/lib/orphera-tempest/workspace/.stestr`, and Tempest's own log in
`/var/lib/orphera-tempest/workspace/logs/tempest.log`. A failed test prints its traceback and the API calls it made. Read
the exception at the bottom first.

## The skipped tests

A skip is not a failure; each says why in its line (`SKIPPED: ...`). The skips of the smoke run (24 on 2026-12-20, 20 on 2027-01-01, when `swift` was on) are:

| Reason | What it means |
|---|---|
| `Missing Identity Admin API credentials in configuration` (the Identity admin tests and three scenario tests) | Tempest has no admin account, on purpose. These tests are not run against prod. |
| `IPv6 Tests are disabled` | The provider network is IPv4 only (`ipv6 = false`). |
| `Validation should be enabled ...` | Tests that log into the guest need `run_validation = true`: floating IPs that prod0 can reach, and an SSH key. Not set up. |
| `... skipped as swift is not available` | `swift = false` in the configuration (it has been `true` since the object storage tests were added: see *The object storage tests*). |
| `Horizon support is required` | `horizon = false`. |
| `AccountQuotasTest skipped because the configured credential provider is not able to provide credentials with the ResellerAdmin role assigned` | The object storage account quota tests ask for an account with the role `ResellerAdmin`; there is none. |

## What the first full run found

The first `full` run (2026-12-20) failed 45 tests. They were 36 volume tests and a handful of others, and nearly all
had a cause in the cloud. In the order they were found:

| Symptom | Cause | Fix |
|---|---|---|
| Volume tests fail with `OverLimit`; `openstack volume list --project tempest` shows ten volumes, most in `detaching`, and a server still `ACTIVE` | Detaching a volume from a running server never finished, so every volume test leaked a volume until the quota of 10 was used | the next two rows |
| Nova's log: `DELETE /v3/attachments/<id>` to Cinder returns HTTP 500; the Cinder API log: `SSLError ... CERTIFICATE_VERIFY_FAILED: self-signed` calling `https://prod.ljalbinson.com:5000` | Before it deletes the attachment of an in-use volume, cinder-api asks Nova, with the caller's token and through Keystone, which is on https with the cloud's own CA. `cinder.conf` had no `[nova]` section and no CA | `[nova] cafile = /etc/cinder/ssl/ca.crt` in `manifests/prod_cinder_cluster.scala` (merged) |
| After that, the volume still stays in `detaching`; the Cinder API log: `ConflictNovaUsingAttachment: Detach volume from instance ... using the Compute API` (HTTP 409) | When the attachment belongs to a server, Cinder lets only Nova remove it, and recognises Nova by a service token whose user has the role `service`. Nova sent the token (`[service_user] send_service_user_token = true`), but the Keystone user `nova` had only `admin` in the project `service` | the user `nova` needs the role `service` in the project `service`; see the warning below |
| `InvalidCredentials: No credentials matching role: reader, scope: project specified in the accounts file` (`ServersTestJSON` setUpClass) | Tempest picks the account by role, and `accounts.yaml` listed none | `roles: member, reader` for the account in `manifests/prod_tempest_install.scala` (merged) |
| The five backup tests fail: `backup ... failed to build and is in ERROR status`, `Service cinder-backup could not be found` | the cloud had no backup service | `cinder-backup` (Ceph driver, pool `prod-backups`, cephx user `client.prod-cinder-backup`) on prod0 to prod2, in `manifests/prod_cinder_cluster.scala` and `manifests/prod_cinder_ceph.scala` (merged and applied). The pool and user are made on the Ceph node, from the secret `prod/cinder/backup-ceph-key` |
| Snapshot tests fail: `Invalid snapshot: Snapshot status must be available or error` and a 500 with `'NoneType' object has no attribute 'startswith'` in `_create_snapshot_in_db_validate` | fallout of the failed backups: a snapshot stuck in `backing-up` and a volume whose status was null (`openstack volume list` shows `None`) | see *Resources left behind*; not a separate fault |
| `test_image_glance_direct_import`: `Image ... failed to import on stores: ceph`; Glance log: `FileNotFoundError: ... /var/lib/glance/os_glance_staging_store/<id>` | `glance-direct` stages the image on the disk of the node that took the upload; the import call came through the VIP to another node, which had no file | `worker_self_reference_url = http://<node ip>:9292` in `manifests/prod_glance_cluster.scala` (merged), so the nodes pass the import on to the node that holds the file |

The role `service` for the user `nova` comes from the Keystone registration. The agent (0.1.246 or later, Go and
Scala) gives every service user it registers the role `service` in its project, besides `admin`, makes the role if it is
missing, and counts the registration as not in place while the grant is missing. It was first granted by hand
(`openstack role add --user nova --user-domain Default --project service --project-domain Default service`), which an
apply of `manifests/prod_nova_cluster.scala` now leaves as it is. The agent on the node that runs the registration (the
Nova init node, prod0) must be 0.1.246 or later (`orphera deploy-agent`); an older agent registers the user without the
role and its check says it is in place. Check with `openstack role assignment list --user nova --project service --names`.

Failures that are expected on this cloud and are not faults:

- `QuotasTestJSON.test_compare_tenant_quotas_with_default_quotas`: it compares the project's quotas with the cloud's
  defaults, and the fixtures script sets quotas of its own.
- `ServerActionsTestJSON.test_rebuild_server`: `KeyError: 'floating_ip'` inside Tempest. With `run_validation = false` it
  creates no validation resources, and this test uses them anyway. It needs the validation setup (*Not covered yet*).
- `ImportImagesNegativeTest.test_image_web_download_import_with_bad_url`: Glance answers 400 `URI for web-download does
  not pass filtering` where the test expects the import to be accepted and fail later. Not investigated further.

Two of these three failures leave a resource behind in the project `tempest` every time, so `utils/tempest-check.sh`
says NOT READY after each full run until they are removed (seen in two runs, 2026-12-22; in the second the log shows
both):

- `test_rebuild_server` makes a server (`tempest-tempest.common.compute-instance-<n>`, flavor `tempest.nano`) and fails
  before the test deletes it. `openstack server delete --wait <id>`.
- `test_image_web_download_import_with_bad_url` makes an image `tempest-test-<n>`; Glance refuses the import with 400 and
  the image stays `queued`. `openstack image delete <name>`.

The check names both (`the project tempest is empty: server <id> (ACTIVE)`, `no tempest-test image is left behind`).
Delete them before the next run; they are no fault of the cloud.

## The failures that remain

Three tests fail on every full run (2026-12-21, 2026-12-22 and 2027-01-01, the same three), and none is a fault of the cloud.
Each fails on something this site chose or on how the test is written, not on a service that does not work. They are
the result to expect: **a full run is good when exactly these three fail and nothing else does.**

| Test | What it reports | Why that is acceptable |
|---|---|---|
| `ServerActionsTestJSON.test_rebuild_server` | `KeyError: 'floating_ip'` in the test's own code | The test looks up the floating IP of the validation resources, which exist only when `run_validation = true`. We run with it off (no SSH into the guests yet), so the test stops on its own lookup, not on a rebuild that Nova got wrong. It should pass once SSH validation is switched on, which is a planned step. |
| `QuotasTestJSON.test_compare_tenant_quotas_with_default_quotas` | the project's quotas differ from the cloud's defaults | The test asserts that a project has the default quotas. The Tempest projects have quotas of their own on purpose (10 volumes, 10 snapshots, 10 backups, and so on, set by `prod_tempest_install.scala`) so that a run cannot use up the cloud. The difference is the setting working. |
| `ImportImagesNegativeTest.test_image_web_download_import_with_bad_url` | HTTP 400 `URI for web-download does not pass filtering` | The test sends a bad URL and expects Glance to accept the import and fail the task later. Glance checks the URL against its web-download filter when the request arrives and refuses it at once. The bad URL is refused either way, so the behaviour the test is after (no image from a bad URL) holds; only the point at which Glance refuses it differs. The filter that does this has not been looked at further. |

If a fourth test ever fails, or one of these three starts to pass or fails with a different message, treat that as a
change and look at it.

## What the second full run found

| Symptom | Cause | Fix |
|---|---|---|
| `setUpClass (tempest.api.compute.servers.test_servers.ServersTestJSON)`: `InvalidCredentials ... Insufficient number of users provided. ServersTestJSON have allocated all the credentials for this allocation request` | The class asks Tempest for two sets of credentials, the primary user and a project reader. Tempest gives out one pre-provisioned account for each request, and there was one account. The class failed in setup, so none of its tests ran | The second account `tempest-alt` (project and user, role `member`, which includes `reader`, with its own quotas, network and router). Apply `prod_tempest_account.scala`, then `prod_tempest_install.scala` |

## When something fails

- **`EndpointNotFound ... No matching service found in the catalog`**: Tempest looks for a service type that the
  catalog does not have. `openstack catalog list` shows the types; the one for Cinder is `volumev3`, set in `[volume]
  catalog_type`. Other services take a `catalog_type` setting in their own section.
- **A test fails because a feature is not in this cloud** (like the `metering` Neutron extension): the configuration
  must say the cloud does not have it. The fixtures script already sets `api_extensions` from what Neutron reports.
- **Quota errors** (`... exceeded`): raise the number in `QUOTAS` at the top of the script in
  `manifests/prod_tempest_install.scala`, and apply again.
- **Resources left behind** by a run that was interrupted or that failed: they belong to the project `tempest` (or
  `tempest-alt`), so `openstack server list --project tempest`, `openstack volume list --project tempest` and the same for snapshots and
  networks, as admin (`utils/prod-openrc.sh`, or the `/etc/orphera-tempest/env` file as in the commands above), show
  them. Delete the servers first (`openstack server delete --wait <id>`). A volume stuck in `detaching` or `in-use`
  with no server behind it: `openstack volume set --state available --detached <id>`, then `openstack volume delete
  --force <id>` (this client has no `--attach-status`). A snapshot stuck in `backing-up`: `openstack volume snapshot
  set --state error <id>`, `openstack volume snapshot delete <id>`, then the volume. A backup in `error`:
  `openstack volume backup delete <id>`, which needs a working `cinder-backup` service; `--force` is refused for
  backups (HTTP 405). Resources of other projects (the `admin` and `service` projects) are not Tempest's: look
  before you delete (`openstack volume list --all-projects`).
- **Snapshot tests fail with `snapshot ... failed to build and is in ERROR status`**, and `cinder-volume.log` on one of the
  control nodes has `rbd.PermissionError: [errno 1] RBD permission error (error creating snapshot ...`: look for a restart of a
  Ceph node before looking at the permissions. On 2027-01-01 tst0 was restarted at 17:28:20, during a full run, and two
  snapshots failed (17:28:24 and 17:28:59). Each time the monitor that had just become leader logged `got unmanaged-snap pool op
  from entity with insufficient privileges`, although the caps of `client.prod-cinder` were right and a snapshot of the same
  volume worked in between. Why a new leader answers so was not found. Any volume snapshot can fail this way while a Ceph node
  restarts, not only Tempest's. Wait until `ceph -s` is steady and run the tests again:
  `orphera-tempest run --concurrency 1 --regex tempest.api.volume.test_volumes_snapshots` (3 minutes). To see it, on the Ceph nodes:
  `journalctl --since ... | grep -E 'insufficient privileges|calling monitor election'`, and `uptime -s`. Use `grep -a` on the
  Cinder logs: grep took the one on prod2 for a binary file and hid the error.
- **The cloud was changed** (an image or flavor deleted, the network renamed): apply `prod_tempest_install.scala`
  again; `orphera-tempest-fixtures check` says nothing and exits 1 when something differs, and `ensure` says what it
  made.
- **The password of the `tempest` user was changed** (`orphera secrets set prod/tempest/password ...`): apply both
  descriptions, the account first.
- **`Insufficient number of users provided` at the start of a run, with no other Tempest running**: the run before was killed (an
  `orphera run` that reached its `--timeout`, a closed terminal) and its account allocations stayed in `/tmp/tempest-lock` on prod0.
  With no tempest process running, delete the files whose names are 32 hex characters (the locks of the accounts) and nothing else:
  `find /tmp/tempest-lock -maxdepth 1 -type f -regextype posix-extended -regex '.*/[0-9a-f]{32}' -print -delete`.
- **A load balancer stays in `PENDING_DELETE` for good** (a run killed in the middle of a delete; its amphora server may be `SHUTOFF`):
  the API refuses to change it. In the Octavia database, set `provisioning_status` of that one load balancer to `ERROR` (what Octavia
  does itself when a delete fails: `update load_balancer set provisioning_status='ERROR' where id='<id>' and provisioning_status=
  'PENDING_DELETE'`; the connection string is in `/etc/octavia/octavia.conf` inside the `octavia-worker` container on prod0, which has
  `pymysql` in `/var/lib/kolla/venv/bin/python`), then delete it through the API with `cascade` as admin
  (`c.load_balancer.delete_load_balancer(id, cascade=True)` with the SDK). Octavia then removes the amphora, its server and the VIP port itself.
  This was done on 2026-12-29 for one load balancer left by an earlier run: it was gone in 10 s, with its server.
- **Networks and ports left after an Octavia run** (`tempest-lb_member_vip_network-*`, ports in the project `tempest-lb-member2`):
  list them as admin (`openstack network list`, `openstack port list`; the project names start with `tempest-lb`), delete the ports that
  are not DHCP ports, then the networks. Check that no load balancer or server is left in those projects first.

## The Designate plugin

`designate-tempest-plugin` 0.25.0 (the release for 2025.1) is installed in the same virtualenv, with the same upper
constraints as Tempest. `tempest.conf` has `[service_available] designate = true` and a `[dns]` section whose
`nameservers` are the three BIND9 servers of the pool (`10.10.1.20:53`, `.21:53`, `.22:53`, made from
`PROD_CONTROL_NODES` and `PROD_PORT_DNS` in `config/prod-site.env`). Without `nameservers` the tests that wait for a
change to reach the servers are skipped. The names are also in `/etc/orphera-tempest/env` as
`TEMPEST_DNS_NAMESERVERS`.

    orphera run --nodes prod0 --timeout 1800 -- /usr/local/sbin/orphera-tempest designate

runs the plugin's API tests (`designate_tempest_plugin.tests.api`), one at a time. The scenario tests and the
`tempest.api.*` tests are not in it.

The plugin's tests ask Tempest for more accounts than the compute, network, image and volume tests do. A class lists
what it wants (`primary`, `alt`, `admin`, a project member, a project reader, and for the shared-zone tests one more
member) and Tempest hands out one pre-provisioned account for each request, so every request needs an account of its
own. Two things went wrong in turn:

| What the run showed | Why | What fixed it |
|---|---|---|
| 46 of 72 tests skipped: `Missing Identity Admin API credentials in configuration` | `accounts.yaml` had no account with the role `admin`, which the Designate classes ask for | An admin account, in a second directory used only by `orphera-tempest designate` |
| `setUpClass (...DesignateLimit)` and 14 other classes failed: `Insufficient number of users provided. DesignateLimit,DesignateLimit have allocated all the credentials for this allocation request` | The class asks for primary, alt, project member and project reader, and for the shared zones also one more member. `tempest` and `tempest-alt` were the only non-admin accounts, and both were already given out as primary and alt | Three more users, made by `prod_tempest_account.scala`: `tempest-member` (role member) and `tempest-reader` (role reader only) in the project `tempest`, and `tempest-demo` (role member) |
| `SharedZonesTest.test_list_zone_shares` (and any other test that shares the primary's zone with the `demo` project): `400 Cannot share the zone with the zone owner` | `tempest-demo` was a user of the project `tempest`, the project that owns the zone, and Designate does not share a zone with its own project | `tempest-demo` has a project of its own, `tempest-demo`. This alone was not enough: see the next row |
| The same two tests still failed, and `TransferRequestTest.test_show_transfer_request_as_target` failed with `403 forbidden` as well (it had passed before) | Tempest picks the account for a request from the matching ones in an order that changes with every run. A project member (role `member`, project scope) and the credential `demo` (role `member` alone) match the same accounts, so `tempest-member` and `tempest-demo` were swapped on about half of the runs, and sometimes the project member was `tempest-alt`. The transfer tests need the project member in the project of the primary user, and the shared-zone tests need `demo` in another one | `tempest-alt` and `tempest-demo` are written by project id, not by project name, in `etc-admin/accounts.yaml`. Tempest gives an account without a project name no project scope, so only the request for the role alone matches it, and the project member is always `tempest-member`, `demo` always `tempest-demo` |

`orphera-tempest designate` uses `workspace/etc-admin`, whose `tempest.conf` is the same and whose `accounts.yaml` has the
five non-admin accounts (in the three projects) and the admin account (passwords as in `/etc/orphera-tempest/env`, mode 0600, root only). In it
`tempest` and `tempest-alt` have the role `member` only, so the one project reader is always `tempest-reader` and never a
member. `smoke`, `full` and every other run use `workspace/etc`, which has two accounts and no admin, so their skips and
totals are as before. Both directories are made and checked by `orphera-tempest-fixtures ensure|check`.

If another plugin asks for more accounts than the two of `workspace/etc`, work out which requests match which accounts before adding any: one account can answer several requests, and Tempest does not say which. Check it with the real Tempest code and several values of `PYTHONHASHSEED` (the order depends on it) rather than a single try.

To set it up: `orphera apply manifests/prod_tempest_account.scala` (makes the three users and the project `tempest-demo`), then
`orphera apply manifests/prod_tempest_install.scala`.

Result with all of this in place (2026-12-24): 283 tests in 30 minutes, 269 passed, 14 skipped, 0 failed. The 14 skips are the
plugin's own: tests for the quotas API, which this cloud does not enable, and tests it skips for named bugs.

**Check for leftover zones after a run.** The run left three zones named `rand-...BaseRecordsetsTest...test.` in the project
`tempest`, although no test failed and the log shows no error for them; the cause was not found. Designate does not list another
project's zones without the admin header, so list them with the SDK in the virtualenv (the `openstack` client there has no
Designate commands):

    orphera run --nodes prod0 --timeout 180 -- sh -c "set -a; . /etc/orphera-tempest/env; set +a; /opt/orphera-tempest/venv/bin/python -c \"import openstack; c=openstack.connect(); [print(z['name'], z['project_id'], z['status']) for z in c.dns.get('/zones', headers={'X-Auth-All-Projects': 'true'}).json()['zones']]\""

Only `prod.ljalbinson.com.` and `100.51.198.in-addr.arpa.` should be there (the second is the PTR zone Designate keeps for floating
IPs, in the all-zero project). Zones named `rand-...` are the plugin's; delete them by replacing the `print` with
`c.dns.delete('/zones/' + z['id'], headers=H)` for the names that start with `rand-`, with `H={'X-Auth-All-Projects': 'true'}`.

A Designate run takes about 30 minutes (283 tests). Do not start a second Tempest run while one is going: the second cannot get
accounts and fails in setup, and a run killed half way can leave account locks in `/tmp/tempest-lock`.

## The Octavia plugin

`octavia-tempest-plugin` 3.0.0 (the release for 2025.1, 2025-03-25) is installed in the same virtualenv. `tempest.conf` has
`[service_available] load_balancer = true` and `[load_balancer] test_with_ipv6 = false` (the cloud has no IPv6; the plugin's other
settings are its defaults, which match the cloud: the provider `octavia` (an alias of `amphora`), the topology `SINGLE`, and the
Keystone default roles `admin`, `member` and `reader` for its RBAC tests).

    orphera run --nodes prod0 --timeout 3000 -- /usr/local/sbin/orphera-tempest octavia

runs its API tests (`octavia_tempest_plugin.tests.api`, about 600 tests), one at a time. A word after `octavia` keeps only the tests
whose names contain it: `orphera-tempest octavia test_flavor`, `... test_load_balancer`. The scenario tests (about 200, which send traffic
through an amphora to member servers) are not run: they need validation over SSH and the plugin's test web server on the member
servers, which are not set up (*Not covered yet*).

**Every load balancer the tests make is a real amphora**, a virtual machine that has to boot, so this run is much longer than
Designate's: the whole suite took 5 h 8 min on 2026-12-29 (590 tests). Start with the narrow runs (`test_flavor`, `test_flavor_profile`,
`test_provider` and `test_availability_zone` make no load balancer; `test_load_balancer` and `test_amphora` do) and read the times before
starting the whole run. Run the whole suite, and any class that makes load balancers, detached (the commands are at the end of this
section): `orphera run` kills the command at its `--timeout`, a foreground `test_load_balancer` was killed that way after 7 tests, and a
killed run leaves account locks behind (*When something fails*).

The accounts. Every class asks for seven credentials: `admin`, `primary`, an administrator, two readers (an observer and a global
observer) and two members, and Tempest gives each its own account. `workspace/etc-octavia/accounts.yaml` has:

| Request | Accounts that match it | Notes |
|---|---|---|
| `primary` | `tempest` (the first in the file) | the only account of the normal projects here: `tempest-alt` is not in this file, so every request below chooses among accounts of the same kind |
| `admin` and the plugin's administrator | the cloud's `admin` and `tempest-lb-admin` | two are needed: with one, the second request fails with `Insufficient number of users provided`. Which of the two answers which request changes from run to run, which does not matter: both are administrators |
| observer, global observer | `tempest-lb-observer`, `tempest-lb-global-observer` (role `reader` only) | each in a project of its own |
| member, second member | `tempest-lb-member`, `tempest-lb-member2` (role `member`) | each in a project of its own: the tests check that one member cannot see another's load balancers. Which is first changes from run to run, which does not matter |

`tempest-lb-admin` is an administrator of the whole cloud, because Keystone here does not limit the role `admin` to a project.
It is made by `prod_tempest_account.scala` with the one password of the other test users, and only `orphera-tempest octavia`
signs in as it; remove it with the commands in that file's header when the tests are no longer run. The plugin also makes projects
and users of its own through the `admin` account while it runs, and removes them again.

The allocation was checked as for Designate, with Tempest 43.0.0's own code and the plugin's list of credentials under eight values
of `PYTHONHASHSEED`: no run failed to get an account, and the only differences were the two harmless swaps in the table.

To set it up: `orphera apply manifests/prod_tempest_account.scala` (makes the five users and their projects), then
`orphera apply manifests/prod_tempest_install.scala`.

**The first long run found a limit of the cloud, not of the tests.** The run was stopped at 214 of about 600 tests: 154 passed, 42
skipped, 18 failed. Every load balancer that went to `ERROR` within 11 to 16 s of its creation did so because Neutron answered the
Octavia worker `409 Quota exceeded for resources: ['security_group'...`: the worker makes a security group for each load balancer
in the project `service`, and that project had Neutron's default limit of 10 (9 in use: the default group, the management group
and seven `lb-*`), so the cloud could hold about seven load balancers at a time. Nova's defaults for that project (10 servers,
20 cores) would have been the next limit. `manifests/prod_octavia_cluster.scala` now raises the quotas of `service` (security
groups 200, rules 4000, ports 1000, servers 200, cores 200, RAM 200 GB: 100 load balancers of two amphorae) on the writer node, and
`orphera-octavia-api plumbing-ok` checks them. The other failures were deletes that stayed in `PENDING_DELETE` for more than the
plugin's 120 s (the load balancer that was timed alone took 464 s to make and delete); they remained after the quota was raised, and
*Why a delete took five minutes* below has the cause. The log of this run is `octavia.log` on prod0.

Runs of the API tests:

| Date | Run | Result |
|---|---|---|
| 2026-12-24 | `test_flavor`, `test_flavor_profile`, `test_flavor_capabilities` | 11 tests, 23 s, all passed |
| 2026-12-24 | `test_provider`; `test_availability_zone` | 1 passed; 3 tests, 1 passed and 2 skipped, 8 s |
| 2026-12-24 | `test_load_balancer_ipv4_create` | 1 test, passed, 464 s (one amphora booted, then deleted) |
| 2026-12-24 | whole suite, stopped at 214 tests | 154 passed, 42 skipped, 18 failed: the quota above |
| 2026-12-27 | whole suite, quota raised (`octavia2.log`) | 598 tests in 6 h 34 min: 418 passed, 164 skipped, **16 failed**, every one the 120 s wait for a delete |
| 2026-12-29 | whole suite, delete fixed (`octavia3.log`) | 590 tests in 5 h 8 min: **426 passed, 164 skipped, 0 failed** |

The 8 fewer tests of the last run are probably the class cleanups (`tearDownClass`), which the run before counted as failed tests; the
logs were not compared one by one. The 164 skips of the run of 2026-12-27 (the last run has the same number) all have a reason in the cloud or the plugin: 118 tests
need a load balancing algorithm (`SOURCE_IP_PORT`) that the amphora provider does not have, 26 need IPv6 (`test_with_ipv6 = false`), 9 are
skipped by the plugin for named upstream bugs, 8 use `TERMINATED_HTTPS` listeners, which need Barbican (the prod cloud has none), 1 needs log offloading, which is off, and 2 need availability zones, which are not configured. If the number of skips
changes, treat it as a change and look at it.

Run the suite detached, and look at it from time to time:

    utils/tempest-check.sh
    utils/tempest-start.sh --verb octavia
    utils/tempest-progress.sh --verb octavia

`utils/tempest-check.sh` says whether the cloud is ready (no Tempest unit running, services up in the numbers needed, the accounts
there). After the run, look for what it left: networks named `tempest-lb_member_vip_network-*` and ports in the project
`tempest-lb-member2` stayed behind after the full run of 2026-12-27 (8 networks and about 26 ports); whether the clean run of
2026-12-29 left any was not checked. Only the fixture networks, routers and ports of `tempest` and `tempest-alt` and the `default`
security groups should be left (*When something fails*).

## Why a delete took five minutes

Deleting a load balancer took about 5 minutes (a test that makes and deletes one took 6 min 54 s), and the plugin's cleanups wait 120 s
for the status to become `DELETED`, so every class and test that ended with a delete failed with `_show_object provisioning_status
failed to update to DELETED or become not found (404) within the required time 120. Current status of _show_object: PENDING_DELETE`.
The 16 failures of the run of 2026-12-27 were all this, and the delete tests themselves passed because they wait longer. At the usual
log level the worker says nothing for those 5 minutes. With `debug = True` under `[DEFAULT]` of `/etc/kolla/octavia-worker/octavia.conf`
(and `systemctl restart orphera-octavia-worker`) the worker log, `/var/log/kolla/octavia/octavia-worker.log` on the node that took the
delete, shows the wait, and the logs of the other services show why:

| Time after the delete | Where | What |
|---|---|---|
| +2 s | Octavia worker | asks Nova to detach the VIP port from the amphora (`DELETE /v2.1/servers/<id>/os-interface/<port>`); Nova answers 202 |
| +4 s | nova-compute (the compute node) | libvirt detached the device and Open vSwitch unplugged it |
| +4 s | nova-compute and the Neutron API | Nova asks Neutron to clear the port's `device_id`, owner and binding (`PUT /v2.0/ports/<port>`) as the user `neutron`, and Neutron answers **403**; nova-compute logs `Unable to clear device ID for port ...: nova.exception.Forbidden: ... is disallowed by policy` |
| +303 s | Octavia worker | `WARNING ... Ports (<port>) still attached to compute <server> after 300 seconds`; the port still says it belongs to the server |
| +304 s | Octavia worker | removes the security group, the VIP and the amphora server, and marks the load balancer `DELETED` (the rest takes 1 s) |

Nova clears the port with its own Neutron account, the user `neutron` of the section `[neutron]` of `nova.conf`, not with the token of
the caller. That user held `admin` in the project `service` but not the role `service`; `nova` and `octavia` held both. The role
is given by the Keystone registration (`keystoneEntries`) since 2026-12-22, and a service registered before that has it only when its
manifest is applied again. Neutron's default policy then refuses the update. The rule that failed was not identified (the message names five
rules for the fields together); that the role was missing follows from the fix below. The checks that find it:

    orphera apply manifests/prod_neutron_cluster.scala --check

says `neutron does not hold the role service in project service` for the service that lacks the role, and a list of the roles of the
users of the project `service` (as admin, with the SDK in the virtualenv) shows every service user with `admin,service`.

The fix is to apply the manifest of the service again (`orphera apply manifests/prod_<service>_cluster.scala`). Roles are part of a
token and nova-compute keeps its token until it expires, so restart `orphera-nova-compute` on each compute node (prod4) for the
change to count at once. On 2026-12-27 `prod_neutron_cluster.scala` was applied and `nova-compute` on prod4 restarted; the same test,
`test_load_balancer_delete_cascade`, then took 1 min 52 s instead of 6 min 54 s, the error was not logged again, and the whole suite of
2026-12-29 had no failure. On 2026-12-29 the manifests of the eight other services that lacked the role (cinder, designate, glance,
magnum, placement, rgw, skyline, trove) were applied too, and all eleven service users now hold `admin,service`. The plugin's
`check_timeout` (120 s) was not raised: the delay was the fault.

Two things to know when applying them again: `prod_rgw_cluster.scala` redeploys `rgw.prod` and `prod_skyline_cluster.scala` restarts
Skyline on each node, both when the registration changes; and the S3 test at the end of the rgw manifest failed once with
`SignatureDoesNotMatch` immediately after the redeploy and passed when the manifest was applied a second time.

## The Trove plugin

`trove-tempest-plugin` 2.5.0 (the release for 2025.1, 2025-03-21) is installed in the same virtualenv. `tempest.conf` has
`[service_available] trove = true` and a `[database]` section (written when `/etc/orphera-tempest/env` has
`TEMPEST_TROVE_MYSQL_VERSION`, which `prod_tempest_install.scala` writes):

| Setting | Value | Why |
|---|---|---|
| `enabled_datastores` | `mysql` | the one datastore prod has; the plugin's MariaDB and PostgreSQL classes skip themselves (`Datastore ... is not enabled`) |
| `default_datastore_versions` | `mysql:8.0.29` | the version `prod_trove_datastore.scala` registers; both read `TROVE_MYSQL_VERSION`, so set it the same for both manifests |
| `flavor_id` | `orphera-trove` | the guests' flavor (1 vCPU, 2 GB, 10 GB), made by `prod_trove_guest_image.scala` |
| `resize_flavor_id` | `orphera-trove-resize` | a second flavor for the resize test (2 vCPUs, 3 GB, the same disk), made by the fixtures script (named `tempest.trove-resize`) |
| `volume_type` | `__DEFAULT__` | the volume type every Cinder has |
| `shared_network` | `tempest-net` | the network of the project `tempest`, which has a router to the provider network; without it the plugin makes a network and a router for every class |
| `remove_swift_account` | `false` | no Swift account is removed after a test: the classes that use Swift are not run |

    orphera run --nodes prod0 --timeout 3000 -- /usr/local/sbin/orphera-tempest trove test_user_database

runs the plugin's scenario tests (`trove_tempest_plugin.tests.scenario`), one at a time, with `workspace/etc-admin` (the classes
ask for the admin account as well as the primary user): the three MySQL classes `TestInstanceBasicMySQL` (database access, users
and databases, configuration groups), `TestInstanceActionsMySQL` (resize; the upgrade and rebuild tests skip themselves unless the
plugin is given an older datastore version and a new guest image, which it is not) and `TestInstanceUpdateAccessMySQL` (public
access off and on). The word after `trove` keeps only the tests whose names contain it. The whole verb lists 13 tests, 8 of them
skipped (see below); run it detached, as the Octavia suite (about 21 minutes):

    utils/tempest-check.sh
    utils/tempest-start.sh --verb trove
    utils/tempest-progress.sh --verb trove

**What a class does.** Every class makes one database instance through the Trove API as the user `tempest`, on `tempest-net`
with public access, waits for it to be `ACTIVE` and `HEALTHY` (up to `database_build_timeout`, 30 minutes; the guest boots, pulls
the MySQL image from Docker Hub and starts it), and its tests then log in to the database at the instance's address with SQL
from prod0. Trove makes the guest in the project `service`, on the management network, and gives the instance's own port on
`tempest-net` a floating IP from the provider network; the floating IPs come from the pool `10.10.2.200-220` that the whole cloud shares.
So the run needs three things from the cloud, which nothing here checks and which are the first places to look if the first class
fails: prod0 must reach the floating addresses (and so the database port), the guests must reach RabbitMQ and Docker Hub (as in
`prod_trove_cluster.scala`), and Nova must be able to resize a server, which needs SSH between the compute nodes (see
*Resizing and moving servers* in `docs/PROD-CLOUD.md`; without it `test_resize` fails after Trove's 900 s timeout). All three
held on 2026-12-29.

**What is not run.** The backup, Cinder backup and replication classes (`test_backup`, `test_cinder_backup`, `test_replication`)
are left out of the verb: `prod_trove_cluster.scala` says that prod Trove has no backups to Swift and no replication yet, so
they would fail for that reason alone. Add them back (delete the `--exclude-regex` of the `trove` verb in
`prod_tempest_install.scala`) when Trove is given those.

**Results of runs.**

| Run | Tests | Passed | Skipped | Failed | Time |
|---|---|---|---|---|---|
| 2026-12-29, one test (`test_database_access`) | 3 | 1 | 2 | 0 | 8 min |
| 2026-12-29, the whole verb, first | 13 | 3 | 8 | 2 | 33 min 40 s |
| 2026-12-29, the whole verb, after the SSH between the compute nodes | 13 | 5 | 8 | 0 | 20 min 55 s |

The 8 skips are the MariaDB and PostgreSQL classes (6: `Datastore mariadb is not enabled`, `Datastore postgresql is not
enabled`), `test_instance_upgrade` (`Datastore upgrade is disabled`: the plugin is given no older datastore version) and
`test_rebuild` (`Image for rebuild not configured`). The five that pass are `test_database_access`, `test_user_database` and
`test_configuration` (`TestInstanceBasicMySQL`), `test_resize` (`TestInstanceActionsMySQL`) and `test_instance_update_access`.

The first whole run failed two tests:

- `test_resize` (947 s, then `'orphera-trove-resize' != 'orphera-trove'`): Nova's resize failed in a few seconds on prod3
  (`Resize error: not able to execute ssh command`, the server put back to active), Trove did not hear of it, waited its 900 s
  `resize_time_out`, logged `Failed to resize instance` and `Restarting instance`, and the instance still had the old flavor.
  Nothing set up SSH between the compute nodes. Fixed by `prod_nova_compute.scala` (`utils/prod-nova-ssh-secrets.sh`); the test
  then passed in 245 s.
- `test_user_database`: the plugin asks for the instance's users 1 s after the request that creates two of them (`202`) and
  asserts that both are listed; the list had `foo_user` but not `bar_user` yet (`base_basic.py`, line 207, no wait in between).
  The test passed in the next run, with nothing changed, so it is a timing problem of the plugin's test, not of Trove. If it
  fails again, run it alone (`orphera-tempest trove test_user_database`) before looking for a cause.

To set it up: `orphera apply manifests/prod_tempest_install.scala`; it installs the plugin, makes the resize flavor and writes the
configuration in all three directories.

## The Magnum plugin

`magnum-tempest-plugin` 2.7.0 (the release for 2025.1, 2025-03-21) and `python-magnumclient` are installed in the same
virtualenv. The plugin has API tests only; `orphera-tempest magnum [part of a test name]` runs them with the accounts of
`etc-admin`, one test at a time. `tempest.conf` has `[service_available] magnum = true` in every case. The `[magnum]` section is
written when `/etc/orphera-tempest/env` has `TEMPEST_MAGNUM_TEMPLATE` (`orphera-k8s`, written by `prod_tempest_install.scala`);
the fixtures read the cluster template of that name, which `prod_magnum_cluster.scala` makes, and refuse to go on (`check` says no,
`ensure` names the template) when it does not exist. Apply `prod_magnum_cluster.scala` first.

| Setting | Value | Why |
|---|---|---|
| `image_id`, `flavor_id`, `master_flavor_id`, `dns_nameserver`, `coe`, `network_driver` | those of the template `orphera-k8s` | the combination that builds a cluster on this cloud (CAPI Helm driver) |
| `nic_id` | the template's `external_network_id` | the plugin uses it as the external network of the templates it makes |
| `cluster_template_id` | the template's id | the cluster test then uses that template and does not make one |
| `cluster_creation_timeout` | 45 (minutes) | the manifest's own test cluster takes 15 to 40 minutes |
| `copy_logs`, `copy_logs_success` | `false` | copying logs needs SSH to the cluster nodes |

The classes: `ClusterTemplateTest` (19 tests: create, show, list, update and delete templates), `ClusterTemplateAdminTest` (2),
`MagnumServiceTest` (2: the list of Magnum services) and `ClusterTest` (7). Four classes of RBAC tests skip themselves, as prod
Magnum does not enforce scope. Six of the `ClusterTest` tests ask for clusters that must be refused or a cluster that is not there;
`test_create_list_sign_delete_clusters` builds a real Kubernetes cluster in the project `tempest` (two servers and a load balancer),
waits for it, signs a certificate, lists the nodes and pods through the Kubernetes API, runs `kubectl` on it, and deletes it. The
cluster takes about 24 minutes to come up on prod, and the plugin then waits 5 minutes for the pods to start. Run it detached:

    utils/tempest-start.sh --verb magnum
    utils/tempest-progress.sh --verb magnum

Narrow runs, for the API tests that make no cluster (a few minutes):

    orphera run --nodes prod0 --timeout 900 -- /usr/local/sbin/orphera-tempest magnum ClusterTemplateTest
    orphera run --nodes prod0 --timeout 300 -- /usr/local/sbin/orphera-tempest magnum MagnumServiceTest

What the first whole run showed, and what was done about it:

- `test_create_cluster_with_zero_nodes` fails with `400 Resizing a nodegroup to zero is not supported in the provided
  microversion`: the plugin asks for a cluster of no nodes without a microversion header, and Magnum refuses that. The test
  cannot pass against this Magnum, so the `magnum` verb leaves it out (`--exclude-regex`).
- `test_create_list_sign_delete_clusters` built the cluster and reached its Kubernetes API from prod0, then failed with
  `FileNotFoundError: /tmp/magnum-nodes/api-list-nodes`: plugin 2.7.0 expects the directory to be there (the plugin's own gate
  makes it). The verb now makes it. The plugin then runs `/opt/stack/bin/kubectl` (the path of the plugin's gate), so
  `prod_tempest_install.scala` installs the current stable `kubectl` into `/opt/orphera-tempest/bin` and links it from there;
  and its helper script fails the test when any pod of the cluster is in a state other than Running (a pod that has finished,
  such as a completed Job, counts).

- The second run failed the cluster test in 4 s with `404 Unable to find keypair magnum-test`: the plugin's `ClusterTest` deletes
  the key pair `magnum-test` of the tempest user when it finds one and creates it when it does not, and never deletes it at the
  end, so every second run finds none for its cluster. The verb deletes the key pair first (as the tempest user; no error if
  there is none). The plugin makes it again for that run.
- The exclusion of the zero-nodes test must match test ids that end in `[id-...,positive,slow]`; the first version, anchored at
  the end of the name, matched nothing and the test ran again.

Results of runs:

| Run | Tests | Passed | Skipped | Failed | Time |
|---|---|---|---|---|---|
| 2026-12-30, `ClusterTemplateTest` | 20 | 19 | 1 | 0 | 57 s |
| 2026-12-30, `MagnumServiceTest` | 3 | 2 | 1 | 0 | 3 s |
| 2026-12-30, the whole verb, first | 34 | 28 | 4 | 2 | 25 min 50 s |
| 2026-12-30, the whole verb, second (key pair missing) | 34 | 28 | 4 | 2 | 1 min 32 s |
| 2026-12-30, the whole verb, third (after the fixes above) | 33 | 29 | 4 | 0 | 26 min 22 s |

To set it up: `orphera apply manifests/prod_tempest_install.scala`.

## The object storage tests

`swift = true` is in `tempest.conf` (every directory) and `[object-storage-feature-enabled] container_sync = false`: the object
store is the Ceph RADOS Gateway's Swift API (`prod_rgw_cluster.scala`, `PROD-OBJECT-STORAGE.md`), which has no container sync.
`orphera-tempest swift [part of a test name]` runs Tempest's own `tempest.api.object_storage` tests, one at a time, with the
normal configuration (`etc`: the accounts `tempest` and `tempest-alt` have the role `member`, which is what the tests ask for as
the operator). `utils/tempest-start.sh --verb swift` and `utils/tempest-progress.sh --verb swift` run and follow them detached.
The smoke run (`orphera-tempest smoke`) now includes the object storage tests that Tempest marks as smoke tests.

The first whole run (140 tests, 11 min 56 s) passed 130, skipped 3 and failed 7. All seven are differences between the Ceph
gateway and Swift, and the verb leaves them out (`--exclude-regex`):

| Test | What happens | Why |
|---|---|---|
| `test_create_container_metadata_exceeds_overall_metadata_count`, `..._name_exceeds_max_length`, `..._value_exceeds_max_length` | `KeyError: 'max_meta_count'` (and the name and value lengths) | the tests read the limits from the gateway's capabilities (`/swift/info`), which does not list them; the gateway enforces limits of its own |
| `test_list_no_account_metadata` | the account's HEAD has `X-Account-Meta-Quota-Containers: 1000` | the gateway's default container quota is shown as account metadata |
| `test_list_containers_with_non_authorized_user` | 200 where the test expects 403 | the gateway ignores the project in the URL for the account list and answers with the account of the token. Checked by hand on 2026-12-30: with the `tempest-alt` token and the `tempest` URL the list showed `tempest-alt`'s own container, creating a container in the other project's account gave 403, and so did reading one of its containers |
| `test_versioned_container` | 412 on creating a container with `X-Versions-Location` | the gateway has no Swift object versioning by that header |
| `ContainerSyncMiddlewareTest.test_container_synchronization` | waits 10 minutes, then the two containers differ | the gateway has no container sync (the older `ContainerSyncTest` skips itself: `container_sync = false`) |

The account quota tests (they ask for the role `ResellerAdmin`) are not among the failures. Results of runs:

| Run | Tests | Passed | Skipped | Failed | Time |
|---|---|---|---|---|---|
| 2026-12-30, `test_container_services` | 34 | 31 | 0 | 3 | 12 s |
| 2026-12-30, the whole verb, first | 140 | 130 | 3 | 7 | 11 min 56 s |
| 2026-12-30, the whole verb, without those seven | 133 | 130 | 3 | 0 | 1 min 43 s |

To set it up: `orphera apply manifests/prod_tempest_install.scala`.

## Not covered yet

- the Trove backup, replication, upgrade and rebuild tests (the last two need an older datastore version and a second guest
  image), and the Octavia scenario tests;
- validation over SSH;
- running Tempest on a schedule, and keeping the results.

## Removing it

The project and user stay until you remove them as admin (`openstack user delete tempest tempest-alt`, `openstack project
delete tempest tempest-alt` after their resources are gone). The flavors, images, network and router the fixtures made are named
`tempest.*`, `cirros-0.6.3-tempest*` and `tempest-*`. `/opt/orphera-tempest`, `/var/lib/orphera-tempest`,
`/etc/orphera-tempest` and the two scripts in `/usr/local/sbin` can be deleted on prod0.
