# Tempest on the prod cloud

Tempest is the OpenStack project's own test suite: it uses the cloud's public APIs the way a user would, creating
servers, networks, volumes and images and deleting them again. This page says what Orphera sets up for it on the prod
cloud, how to run it, how to read the result, and what each skipped test means. The core services (Keystone, Glance,
Nova, Neutron, Cinder) are covered; the Octavia, Designate, Magnum and Trove plugins are not set up yet.

What was run: on 2026-12-20, `orphera-tempest smoke` on prod0 passed (81 tests, 57 passed, 24 skipped, 0 failed, about
5 minutes). The `full` run, `last` and `failing` described below had not been run when this was written.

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

    orphera apply manifests/prod_tempest_account.scala     # the Keystone project and user `tempest` (role member)
    orphera apply manifests/prod_tempest_install.scala     # the install, the fixtures and the configuration

Both are safe to run again; a second run changes nothing. The install description needs the secret
`prod/tempest/password` (`orphera secrets generate prod/tempest/password`, once) and reaches pypi.org,
releases.openstack.org and download.cirros-cloud.net from prod0.

## Who Tempest runs as

Tempest creates and deletes real resources, so it never runs as `admin`. It runs as the user `tempest` (role `member`)
in the project `tempest`, which has its own quotas. The only thing that uses admin is the fixtures script, once, when
it is applied.

The fixtures script makes, and the next apply puts back if anyone deletes them:

- quotas for the project `tempest`: 10 instances, 10 cores, 16 GB of RAM, 10 volumes (100 GB), 10 snapshots, 10
  backups, 10 floating IPs, 20 networks and subnets, 100 ports, 5 routers, 50 security groups, 500 security group
  rules. They keep a runaway test from using up the cloud.
- two public flavors, `tempest.nano` (1 vCPU, 256 MB, 1 GB) and `tempest.micro` (1 vCPU, 384 MB, 2 GB);
- two public copies of the cirros 0.6.3 image (`cirros-0.6.3-tempest` and `-alt`), downloaded once and checked against
  the MD5SUMS the cirros site publishes;
- in the project, the network `tempest-net` (10.99.0.0/24) with the router `tempest-router` to the external network
  `provider`;
- `tempest.conf` and `accounts.yaml`, made from the ids of all of the above, the Neutron extensions the cloud really has,
  and the volume service's catalog type (`volumev3`).

Tempest uses one pre-provisioned account (`accounts.yaml`) instead of making users and projects itself, so it can
only run one test class at a time: every run is `--concurrency 1`.

## Running it

From scala0, as the operator:

    orphera run --nodes prod0 --timeout 1800 -- /usr/local/sbin/orphera-tempest smoke

`smoke` runs the tests Tempest itself marks as smoke tests: about 80 across the five services, around five minutes.
Run it after anything that changes the cloud, and after a cold start (`PROD-CLOUD.md`, *Cold start*).

For the API tests of Nova, Glance, Neutron and Cinder (several hundred; expect an hour or more), start it detached
so that it survives a closed terminal, and look at it later:

    orphera run --nodes prod0 -- systemd-run --unit=orphera-tempest-full --collect \
        --property=StandardOutput=append:/var/lib/orphera-tempest/full.log \
        --property=StandardError=append:/var/lib/orphera-tempest/full.log \
        /usr/local/sbin/orphera-tempest full
    orphera run --nodes prod0 -- sh -c 'systemctl is-active orphera-tempest-full; tail -n 3 /var/lib/orphera-tempest/full.log'

It makes load on the cloud (servers, volumes and networks are created and deleted), so run it when nobody else
needs the cloud. Anything else goes to `tempest` as it is given, for example one group of tests:

    orphera run --nodes prod0 --timeout 1800 -- /usr/local/sbin/orphera-tempest run --concurrency 1 \
        --regex tempest.api.compute.servers.test_create_server

`orphera-tempest run --help` shows the other options.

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

A skip is not a failure; each says why in its line (`SKIPPED: ...`). The 24 in the smoke run are:

| Reason | What it means |
|---|---|
| `Missing Identity Admin API credentials in configuration` (the Identity admin tests and three scenario tests) | Tempest has no admin account, on purpose. These tests are not run against prod. |
| `IPv6 Tests are disabled` | The provider network is IPv4 only (`ipv6 = false`). |
| `Validation should be enabled ...` | Tests that log into the guest need `run_validation = true`: floating IPs that prod0 can reach, and an SSH key. Not set up. |
| `... skipped as swift is not available` | `swift = false` in the configuration. The object store (`PROD-OBJECT-STORAGE.md`) is tested by `manifests/test_rgw.sh`. |
| `Horizon support is required` | `horizon = false`. |

## When something fails

- **`EndpointNotFound ... No matching service found in the catalog`**: Tempest looks for a service type that the
  catalog does not have. `openstack catalog list` shows the types; the one for Cinder is `volumev3`, set in `[volume]
  catalog_type`. Other services take a `catalog_type` setting in their own section.
- **A test fails because a feature is not in this cloud** (like the `metering` Neutron extension): the configuration
  must say the cloud does not have it. The fixtures script already sets `api_extensions` from what Neutron reports.
- **Quota errors** (`... exceeded`): raise the number in `QUOTAS` at the top of the script in
  `manifests/prod_tempest_install.scala`, and apply again.
- **Resources left behind** by a run that was interrupted: they belong to the project `tempest`, so `openstack server
  list --project tempest`, `openstack volume list --project tempest` and the same for networks, as admin
  (`utils/prod-openrc.sh`), show them. Delete them with the matching `delete` command.
- **The cloud was changed** (an image or flavor deleted, the network renamed): apply `prod_tempest_install.scala`
  again; `orphera-tempest-fixtures check` says nothing and exits 1 when something differs, and `ensure` says what it
  made.
- **The password of the `tempest` user was changed** (`orphera secrets set prod/tempest/password ...`): apply both
  descriptions, the account first.

## Not covered yet

- the Octavia, Designate, Magnum and Trove plugins (`octavia-tempest-plugin` and the others, installed into the same
  virtualenv, each with a section of its own in `tempest.conf`);
- validation over SSH;
- running Tempest on a schedule, and keeping the results.

## Removing it

The project and user stay until you remove them as admin (`openstack user delete tempest`, `openstack project delete
tempest` after its resources are gone). The flavors, images, network and router the fixtures made are named
`tempest.*`, `cirros-0.6.3-tempest*` and `tempest-*`. `/opt/orphera-tempest`, `/var/lib/orphera-tempest`,
`/etc/orphera-tempest` and the two scripts in `/usr/local/sbin` can be deleted on prod0.
