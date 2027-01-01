# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [Unreleased]

### Added
- Tempest on the prod cloud: the object storage tests. `tempest.conf` has `swift = true` and `[object-storage-feature-enabled] container_sync = false` (the Ceph gateway's Swift API has no container sync); new verb `orphera-tempest swift` (Tempest's `tempest.api.object_storage` tests, one at a time) and `--verb swift` for `tempest-start.sh`, `tempest-progress.sh` and `tempest-check.sh`. `orphera-tempest smoke` now includes the object storage smoke tests. Seven tests are left out of the verb because the Ceph gateway answers differently from Swift (metadata limits missing from its capabilities, a default account quota header, the account list of another project's token, `X-Versions-Location`, container sync); the first whole run passed 130 of 140, and without them 130 of 133 passed and 3 skipped (1 min 43 s). Documented in `docs/PROD-TEMPEST.md`.
- Tempest on the prod cloud: the Magnum plugin (`magnum-tempest-plugin` 2.7.0, the 2025.1 release, and `python-magnumclient`). `manifests/prod_tempest_install.scala` installs them into the same virtualenv, adds `magnum = true` and, from the cluster template `orphera-k8s` that `prod_magnum_cluster.scala` makes, a `[magnum]` section (image, flavors, DNS server, network driver, external network, `cluster_template_id`, `cluster_creation_timeout = 45`, no log copying); the fixtures refuse to go on without that template. New verb `orphera-tempest magnum [part of a test name]` (the plugin's API tests, `etc-admin`, one at a time) and `--verb magnum` for `tempest-start.sh`, `tempest-progress.sh` and `tempest-check.sh`; `orphera-tempest smoke` leaves the plugin's tests out. Checks in `utils/test-tempest-manifests.py`, `utils/test-tempest-utils.sh` and `utils/test-completion.sh`. The first whole run: the verb makes `/tmp/magnum-nodes` (which the cluster test writes to) and leaves out `test_create_cluster_with_zero_nodes` (Magnum refuses a cluster of no nodes without a microversion the plugin does not send; the pattern matches ids that end in `[id-...]`); the verb deletes the key pair `magnum-test` of the tempest user first (the plugin alternates between deleting and creating it, so every second run found none); `kubectl` is installed in `/opt/orphera-tempest/bin` and linked from `/opt/stack/bin/kubectl`, where the plugin looks for it. Documented in `docs/PROD-TEMPEST.md`.
- Fixed: `utils/tempest-progress.sh` expected 21 tests for the `trove` verb; the verb lists 13.
- Tab completion (`orphera-completion.bash`) brought up to date. Missing options: `--verb` for `tempest-start.sh` and `tempest-progress.sh` (its values are read from the script's own check, so a new verb is offered without touching the file; today full, designate, octavia, trove) and `--retries` for `start-vm.sh`; `--help` for `scan-vm-sizes.sh`. Tools that had no completion: `utils/ilo-cert.sh` (`--yes --dry-run --out-dir --user`), `set-agent-token.sh`, `set-agent-kerberos.sh`, `rotate-lab-secrets.sh`, `vbmc-vm.sh` (the actions, then VM names, hypervisors, power states, boot devices), and the Python tools `ilo.py` and `os10.py` (the actions come from the tool's own `--help`, then the options, files and directories). `utils/test-completion.sh` has about 45 new checks, among them that every verb offered is one `tempest-start.sh` accepts and that every option of `ilo.py` and `os10.py` is completed.
- Tempest on the prod cloud: the Trove plugin (`trove-tempest-plugin` 2.5.0, the 2025.1 release). `manifests/prod_tempest_install.scala` installs it into the same virtualenv, adds `trove = true` and a `[database]` section to `tempest.conf` (the datastore `mysql` at the version `TROVE_MYSQL_VERSION` gives, as `prod_trove_datastore.scala` reads it; the guests' flavor `orphera-trove`; `__DEFAULT__` as the volume type; the project's network `tempest-net` for the instances; no Swift account removal), makes the flavor `tempest.trove-resize` (id `orphera-trove-resize`, 2 vCPUs, 3 GB, 10 GB) for the resize test, and adds `orphera-tempest trove [part of a test name]`: the plugin's scenario tests of the MySQL classes (basic, actions, update access), one at a time, with `workspace/etc-admin`. The backup, Cinder backup and replication classes are not run, because prod Trove has no Swift backups or replication yet. `utils/tempest-start.sh`, `utils/tempest-progress.sh` (21 tests expected) and `utils/tempest-check.sh` know the verb `trove`; the progress default for `octavia` is now 590, the count of the last run. `utils/test-tempest-manifests.py` (the `[database]` section, the flavor, the wrapper's verb and its exclusion against real test names) and `utils/test-tempest-utils.sh` (68 checks) test it. Run on the cloud on 2026-12-29: the whole verb lists 13 tests; the first run had 3 passed, 8 skipped, 2 failed (`test_resize`, because Nova had no SSH between the compute nodes, now fixed; `test_user_database`, which asks for the users 1 s after creating them and passed on the next run); the run after the SSH fix had 5 passed, 8 skipped, 0 failed, in 20 min 55 s. Results and skip reasons: `docs/PROD-TEMPEST.md`.
- Resize and cold migration on the prod cloud. They failed on every server (`Resize error: not able to execute ssh command` in nova-compute on the old node, the server back to active, found by the Trove Tempest test `test_resize`): the instances' disks are local files and Nova copies them to the other node with `ssh` and `scp`, and nothing set up SSH between prod3 and prod4. `utils/prod-nova-ssh-secrets.sh` makes one ed25519 key pair (`prod/nova/ssh-key`, `prod/nova/ssh-pub`; `utils/prod-build.sh` runs it in its `secrets` step). `manifests/prod_nova_compute.scala` puts the private key and an ssh config in `/var/lib/nova/.ssh` (the `nova` user's home in the container), gives the host account `nova-kolla` (uid 42436) that directory as its home and `/bin/sh` as its shell, and writes its `authorized_keys` as `from=<the compute nodes>,restrict <key>`; it also checks the image for `ssh` and `scp`, that the container's `nova` user has that home, and that the user can read the key and finds the account in its ssh config; `openssh-server` is in the host packages. `utils/test-prod-nova-ssh-secrets.sh` (13 checks, in `make check-prod-build`) tests the secrets script (a pair made once, the stored text restores a working private key that matches the public key, a second run changes nothing, a half pair stops the run); `utils/test-prod-build.sh` has two more checks (71). The login, `ssh mkdir` and `scp` with this account and key options were tried against a stand-in sshd; on the cloud, `ssh` from each node's nova-compute container to the other works and the Trove test `test_resize` passes (245 s; it failed after 947 s before). Docs: `docs/PROD-CLOUD.md`, *Resizing and moving servers*.
- `manifests/k8s_etcd_timeouts.scala` (cluster playbook `k8s-etcd-timeouts`) and `utils/test-etcd-timeouts.py`: etcd `heartbeat-interval` 500 ms and `election-timeout` 5000 ms (the defaults are 100 ms and 1000 ms) on a running kubeadm cluster, one control-plane node at a time. It edits the `etcd.local.extraArgs` of the `kubeadm-config` ConfigMap (the old one is saved), patches `/etc/kubernetes/manifests/etcd.yaml` on each node, waits for etcd and the API server to answer, and puts the old manifest back and stops if they do not; the last stage checks the command lines and that all three members are healthy. `manifests/k8s_cluster.scala` gives new clusters the same two values at `kubeadm init`. The reason: after the lab was started on 2026-12-27, Prometheus fired `KubeAPIErrorBudgetBurn` and `etcdHighNumberOfFailedGRPCRequests`, and etcd logged `leader failed to send out heartbeat on time; took too long, leader is overloaded likely from slow disk`. 300 synchronous 2 KiB writes took 2.2 s on gs1 and 2.4 s on gs2 (one NVMe each), 2.7 s on gs9, 1.3 s on st0 and 6.3 s on gs3 (a mirror of two SATA disks, 21 ms a write, with a scrub running after the boot). The timeouts stopped the errors on tst30 (gs1) and tst31 (gs2); tst32, on gs3, kept producing them until it was moved to st0 with `utils/move-vm.sh tst32 st0` (a cold move: shut down, ZFS send and receive, start). The warning `apply request took too long` has a fixed 100 ms threshold and is not changed by these settings.
- 20 checks in `utils/test-etcd-timeouts.py` (in `make check-prod-build`): the ConfigMap edit in its list and map forms and twice over, the manifest edit, the whole patch script with a stand-in `curl` for a healthy and an unhealthy node (the unhealthy one restores the manifest, with the error captured and asserted), the shell syntax of the other scripts, and the values in `k8s_cluster.scala`.
- Tempest on the prod cloud: the Octavia plugin (`octavia-tempest-plugin` 3.0.0, the 2025.1 release). `manifests/prod_tempest_install.scala` installs it into the same virtualenv, adds `load_balancer = true` and `[load_balancer] test_with_ipv6 = false` to `tempest.conf`, writes a third directory `workspace/etc-octavia` whose `accounts.yaml` has the seven credentials the plugin's classes ask for (`tempest` as primary, two members, two readers and an administrator, each in a project of its own, and `admin`), and adds `orphera-tempest octavia [part of a test name]`, which runs the plugin's API tests (about 600) one at a time. `manifests/prod_tempest_account.scala` now makes eight projects and ten users: `tempest-lb-member`, `tempest-lb-member2`, `tempest-lb-observer`, `tempest-lb-global-observer` and `tempest-lb-admin` are new, the last one an administrator of the whole cloud (the plugin asks for an administrator besides `admin`, and Tempest gives one account per request). Checked with Tempest's own allocation code under eight hash seeds. The scenario tests are not covered (they need validation over SSH). Not run yet.
- Octavia: `manifests/prod_octavia_cluster.scala` raises the quotas of the project `service` on the writer node, and `orphera-octavia-api plumbing-ok` checks them: security groups 200 (was 10), security group rules 4000, ports 1000, servers 200, cores 200, RAM 204,800 MB. Every load balancer is a security group, one or two servers and some ports in that project, so with the defaults the cloud could hold about 7 load balancers; found by the first long Octavia Tempest run, where the Octavia worker failed with `409 Quota exceeded for resources: ['security_group'...` and load balancers went to ERROR 11 s after being made. `utils/test-octavia-quotas.py` tests the new helper functions (13 checks; in `make check-prod-build`).
- `utils/tempest-start.sh` and `utils/tempest-progress.sh` take `--verb full|designate|octavia` (default `full`, as before): the run is the unit `orphera-tempest-VERB` with logs `VERB.log`, `VERB2.log`, ... and the default test count for the percentage is 764, 283 or 600; the start is refused while a unit of any verb is running, and `utils/tempest-check.sh` looks at the Designate and Octavia units too. Needed because the Octavia API run takes several hours (one load balancer: 464 s). Tested by `utils/test-tempest-utils.sh` (64 checks).
- Fixed: `orphera-tempest smoke` would since the Designate plugin was installed also run the plugins' own smoke-tagged tests (Designate's), which need accounts that `workspace/etc` does not have; it now excludes `designate_tempest_plugin` and `octavia_tempest_plugin` (`--exclude-regex`). `utils/test-tempest-manifests.py` now also tests the wrapper's verbs and the Octavia accounts.
- Tempest on the prod cloud: the Designate plugin (`designate-tempest-plugin` 0.25.0, the 2025.1 release, installed into the same virtualenv with the 2025.1 upper constraints). `manifests/prod_tempest_install.scala` adds `[service_available] designate = true` and a `[dns]` section with `nameservers` (the three BIND9 servers, from `PROD_CONTROL_NODES` and `PROD_PORT_DNS`; the section is left out when the variable `TEMPEST_DNS_NAMESERVERS` in the env file is empty), and `orphera-tempest designate` runs the plugin's API tests one at a time. First run on prod0 (2026-12-22): 72 tests, 26 passed, 46 skipped (every class that needs admin credentials), 0 failed, so `orphera-tempest designate` now runs with its own directory `workspace/etc-admin`, whose `accounts.yaml` also holds the admin account; `smoke` and `full` keep `workspace/etc` without it. Second run (2026-12-23, 19 minutes): 176 tests, 151 passed, 10 skipped (API or bugs the plugin names), 15 failed in setup with `Insufficient number of users provided` (the classes ask for a project member, a project reader and one more member besides primary and alt), so `prod_tempest_account.scala` now also makes `tempest-member`, `tempest-demo` (member) and `tempest-reader` (reader only) in the project `tempest`, and `etc-admin/accounts.yaml` lists them. Third run (2026-12-23, 30 minutes): 283 tests, 267 passed, 14 skipped, 2 failed: `tempest-demo` was in the project `tempest`, which owns the zone the shared-zone tests share with it (`Cannot share the zone with the zone owner`), so `tempest-demo` now has a project of its own. Fourth run (2026-12-23, 27 minutes): 283 tests, 266 passed, 14 skipped, 3 failed: the same two, and `TransferRequestTest.test_show_transfer_request_as_target` (403). Tempest picks an account among the matching ones in an order that changes with each run (string hashes differ per process), and the project member (role member, project scope) and `demo` (role member alone) match the same accounts, so they were swapped on about half of the runs. `etc-admin/accounts.yaml` now names `tempest-alt` and `tempest-demo` by project id, so they have no project scope and only the request for the role alone matches them; checked with Tempest's own allocation code under eight hash seeds (the old layout varied, the new one does not). Fifth run (2026-12-24, 30 minutes, with that change): 283 tests, 269 passed, 14 skipped, 0 failed. It left three `rand-...BaseRecordsetsTest...test.` zones in the project `tempest` (no failure in the log; cause not found), which were deleted by hand; `docs/PROD-TEMPEST.md` has the command that lists them. Tested: the rendering of both directories and of `[dns]`, the Keystone helper and the account allocation for the plugin's credential lists (`utils/test-tempest-manifests.py`). Octavia, Magnum and Trove follow, one at a time.
- Docs: `docs/PROD-TEMPEST.md` says that two of the three expected Tempest failures leave a server and an image behind in the project `tempest` after every full run (confirmed in the log of `full4.log`), and how to clear them. `utils/tempest-check.sh`, `utils/tempest-progress.sh` were run on prod0 for the first time on 2026-12-22 and worked: a full run of 764 tests, 556 passed, 205 skipped, 3 failed (the expected three), in 1 hour 5 minutes.
- Scala agent 0.1.250: the typed SQL user. `ApplyDatabase` has the action `EnsureUser` and `ObserveNode` the kind `sql_user`, the same as the Go agent since 0.1.234 (`TypedDatabase.scala`, `Observe.scala`; same statements, same list of privileges, the password masked in errors). Until now the Scala agent refused the action ("an action this agent does not know") and could not read the user, so the orchestrator ran the shell script, which needs the operation `run`: found by `manifests/test_database_limits.sh` on the Scala agent (21 of 22; the case of a global-privilege user with another name was refused for the missing `run`, not by the `sqlusers` limit). Tests: `AgentTypedCheck` has 11 new checks (262 in all) with the same cases as the Go tests (the statements, bad user, host, privilege and password refused before the client runs, the password not in an error, the observe answers). `manifests/test_database_limits.sh` passed 22 of 22 on tst3 with the Scala agent 0.1.250 (2026-12-22), as it did with the Go agent.
- Resource limits L4 for `apply-rabbit` (docs/RESOURCE-LIMITS-DESIGN.md, *L4, apply-rabbit*; agents 0.1.249, Go and Scala). A role without the operation `all` is refused the broker's own account `guest` (making it, which sets its password and gives it permissions, and removing it), whatever its limits. New `limits:` kinds `vhosts` and `rabbitusers`; a `/` is not a valid pattern, so a role with a `vhosts` limit cannot touch the default vhost. The version gate table has both at 0.1.249, and `issue-policy` warns for a role with `apply-rabbit` and no limit for the two kinds. New role `rmqlimitlab` in `access.yaml` (tst10) and `manifests/test_rabbit_limits.sh`, the lab test. Tests: Go `TestRabbitRisk`, `TestRabbitDeniedBy`, `TestRabbitNeeds`, `TestRabbitLimits`; `AgentTypedCheck` 251 (5 new) and `AccessPolicyCheck` 105 (2 new); lab test 27 of 27 on tst10 with the Go agent. `apply-containers` limits are lab-tested: `manifests/test_container_limits.sh` 15 of 15 on tst13.
- Resource limits L4 for `apply-containers` (docs/RESOURCE-LIMITS-DESIGN.md, *L4, apply-containers*; agents 0.1.248, Go and Scala). New `limits:` kinds `containers` (the containers `RemoveContainer` may remove) and `images` (the references `PullImage` and `RemoveImage` may take; a reference or a prefix ending in `*`, such as `quay.io/openstack.kolla/*`, and the only kind whose patterns take a `/`). An image the node pulls runs as root, and `RemoveContainer` removes any container, the database's and the broker's included. No built-in refusal. The version gate is now a table, `AccessPolicy.LimitKindMinAgent`: `issue-policy` names the kinds and the version when it refuses an older agent (it replaces `limitsDatabaseNames` and `agentCanLimitDatabaseNames`), and warns for a role with `apply-containers` and no limit for the two kinds. New role `ctrlimitlab` in `access.yaml` (tst13) and `manifests/test_container_limits.sh`, the lab test. Not run yet: new Go tests (`TestContainerNeeds`, `TestContainerLimitsParse`, `TestContainerLimits`), `AgentTypedCheck` 4 and `AccessPolicyCheck` 2.
- Resource limits L4 for `apply-database` (docs/RESOURCE-LIMITS-DESIGN.md, *L4, apply-database*; agents 0.1.247, Go and Scala). A role without the operation `all` is refused the system databases (`mysql`, `sys`, `performance_schema`, `information_schema`) and the server's own accounts (`root`, `mariadb.sys`, `mysql`, at any host): one such name is root on the database server (`Ensure` grants all privileges on each database it names; `Ensure` or `EnsureSqlUser` with the user `root` sets the administrator's password). New `limits:` kinds `databases` and `sqlusers` for a role with `apply-database`; `issue-policy` refuses an agent older than 0.1.247 for a policy with either (it would refuse every call) and warns for a role with `apply-database` and no limit for them. The refusals are in the agents' words, before the first action. New role `dblimitlab` in `access.yaml` (tst3) and `manifests/test_database_limits.sh`, the lab test. Tests: Go `TestDatabaseRisk`, `TestDatabaseDeniedBy`, `TestDatabaseNeeds`, `TestDatabaseLimits`; `AgentTypedCheck` 242 and `AccessPolicyCheck` 103 passed; `manifests/test_database_limits.sh` passed 22 of 22 on tst3 with the Go agent 0.1.247 on 2026-12-22 (the Scala agent's checks are unit checks only). The tests that provoke refusals now capture the agent's log (`captureRefusals`) and assert it, so a passing run shows no refusal as an error.
- The Keystone registration (`keystoneEntries`, `ApplyKeystone`, agents 0.1.246, Go and Scala, and the Python script used by an agent without the call) gives every service user the role `service` in its project besides `admin`, makes the role if it is missing, and the check fails with `<user> does not hold the role service in project <project>` when the grant is missing. Without it Cinder refuses Nova's detach of a server-owned attachment (409 `ConflictNovaUsingAttachment`); until now the grant for `nova` was made by hand. Heat's and Barbican's own `roles` are unchanged (they are created, not granted). New checks: Go `TestKeystoneServiceRole`, `AgentTypedCheck` 3, `ApplyCheck` 2. An agent older than 0.1.246 does not grant it and its check does not look: run `orphera deploy-agent` on the node that registers (prod0 for Nova) first.
- `utils/tempest-check.sh`, `utils/tempest-start.sh` and `utils/tempest-progress.sh`: check that the prod cloud is ready for a full Tempest run (units idle, services up in the numbers needed, both accounts, fixtures clean, both projects empty, no stuck backup or `tempest-test-*` image), start the run detached in the next free log (`full3.log`, ...), and show how far it is and, when it has finished, the Totals and the failing tests. Tests in `utils/test-tempest-utils.sh` (52 checks, in `make check-prod-build`) run the programs the scripts send to prod0 against stand-ins for the cloud; shell completion for them.
- Tempest on the prod cloud: a second pre-provisioned account. `ServersTestJSON` asks Tempest for a primary user and a project reader, which takes two accounts; with one, the class failed in `setUpClass` and none of its tests ran. `manifests/prod_tempest_account.scala` now makes the project and user `tempest-alt` as well (role `member`, the same password), and `manifests/prod_tempest_install.scala` gives each project its own quotas, network, subnet and router (the same names in both, so everything after the first lookup goes by id) and lists both in `accounts.yaml`. `utils/test-tempest-manifests.py` runs the two embedded programs against fakes of Keystone and of the openstack client (in `make check-prod-build`).
- `utils/ilo.py`: `cert` (shows the iLO's HTTPS certificate), `csr` (the iLO makes a key and a signing request, written to `<name>.csr`) and `install-cert --cert FILE` (imports the signed certificate; the iLO restarts its management processor, the server is not touched); Redfish and the older HP REST API; `ILO_CACERT` as the environment form of `--cacert`. Tests in `utils/test-ilo.py` against the mock iLO.
- `utils/ilo-cert.sh ILO-NAME`: gives an iLO a certificate signed by the FreeIPA CA in one run (request, signing on ipa0 with `ipa cert-request --principal host/<name>`, install, check against the CA certificate). Tests in `utils/test-ilo-cert.sh` (in `make check-ilo`). The final check is retried for two minutes: right after the import the iLO still serves its old certificate for a short while.

### Documentation
- `docs/VM-BALANCER-DESIGN.md`: design for placing and balancing VMs across the hypervisors (`orphera balance`, `orphera place`), through new typed agent calls. Nothing is built yet.
- `docs/PROD-TEMPEST.md`: the full run of 2027-01-01: 764 tests in 3,821 s, 554 passed, 205 skipped, 5 failed (the three expected failures and two snapshot tests that ran while the Ceph node tst0 was being restarted); the 25 snapshot tests passed when run again. Snapshots can fail with `RBD permission error` while a Ceph node restarts, although the caps are right: how to recognise it, and a look at `ceph -s` before a run.
- `docs/PROD-TEMPEST.md`: the Octavia plugin's results and what they found. The whole API suite on 2026-12-29: 590 tests in 5 h 8 min, 426 passed, 164 skipped (118 `SOURCE_IP_PORT` not in the amphora provider, 26 IPv6, 9 upstream bugs, 8 `TERMINATED_HTTPS`, 1 log offload, 2 availability zones), 0 failed; the run of 2026-12-27 had 16 failures, all the plugin's 120 s wait for a delete. The section *Why a delete took five minutes*: Nova could not clear the device of the VIP port in Neutron (`Unable to clear device ID ... disallowed by policy`, a 403 for the user `neutron`) because that user lacked the role `service` (services registered before 2026-12-22 have it only after their manifest is applied again), so the Octavia worker waited its 300 s; applying `prod_neutron_cluster.scala` and restarting `nova-compute` on prod4 brought a delete test from 6 min 54 s to 1 min 52 s, and applying the other eight service manifests (cinder, designate, glance, magnum, placement, rgw, skyline, trove) gave all eleven service users `admin,service`. Also: run the suite detached (a foreground `orphera run` is killed at its `--timeout`), the stale account locks in `/tmp/tempest-lock` and how to remove them, a load balancer stuck in `PENDING_DELETE` (set it to `ERROR` in the Octavia database, then delete it with `cascade`), and the networks and ports an Octavia run leaves behind.
- `docs/PROD-TEMPEST.md`: the result of the full run with the second account: 764 tests in 4,395 s, 556 passed, 205 skipped, 3 failed (the three expected failures, no others).
- `docs/PROD-TEMPEST.md`: the result of the second full run (751 tests in 3,572 s: 538 passed, 209 skipped, 4 failed), the three expected failures, the missing second account, and the two projects in the pre-checks, clean-up and removal.
- `docs/ILO-CERTIFICATES.md`: iLO certificates from FreeIPA: what has to exist first (DNS name, secret), the one-command run, the steps by hand, renewal, and what to do when a step fails.
- `docs/PROD-TEMPEST.md`: Tempest on the prod cloud: what the two descriptions make and where, who it runs as, running the smoke and the fuller API run (detached with `systemd-run`), reading a result, what each skipped test means, what to do when a test fails, and what is not covered yet. `orphera-tempest` gains `full` (the Nova, Glance, Neutron and Cinder API tests, one at a time), `last` and `failing`.
- `docs/PROD-COLD-START-INCIDENT.md`: what failed when the prod cloud was started after an unclean full shutdown and how it was fixed: Galera with `safe_to_bootstrap: 0` on every node (bootstrap by `--wsrep-recover` positions), and the Nova API answering 503 because the Designate BIND9 servers had not loaded the zone `prod.ljalbinson.com` (`rndc retransfer`). Linked from `docs/PROD-CLOUD.md`.
- `docs/PROD-OBJECT-STORAGE.md`: the prod object store (S3 and Swift on `https://prod.ljalbinson.com:8080`): what it is made of, setting up a shell (the AWS CLI in a virtualenv, EC2 credentials from the prod Keystone, the prod CA, path-style addressing), S3 commands (buckets, objects, multipart, presigned URLs), Swift with the `openstack` client, looking at it from the Ceph side, cleaning up, building and renewing the certificate, and what to look at when it does not work (the certificate config-key, refused specs, the default realm, Keystone, haproxy, the lab VMs). Linked from `docs/PROD-CLOUD.md`.

### Changed
- `config/tst32.yaml`: `hypervisor: st0` (the VM was moved from gs3 to st0 on 2026-12-27, see the etcd entry under Added).

### Fixed
- `manifests/cinder_single_node.scala` (the lab Cinder): `[nova] cafile = /etc/cinder/ssl/ca.crt`, as the prod Cinder already had. Without it cinder-api cannot verify Nova or Keystone over https when it removes the attachment of an in-use volume, and the detach fails with a 500. Not run in the lab: apply it and detach a volume (`manifests/test_cinder.sh` does not detach).
- Tab completion for `utils/shutdown-all.sh`: it was not registered, so Tab offered file names. It now offers `--yes --keep-ceph --allow-instances --allow-jobs --wait --help` (nothing after `--wait`). `prod-shutdown.sh` now also offers `--ceph`. Four checks added to `utils/test-completion.sh`.
- `utils/prod-shutdown.sh` and `utils/prod-startup.sh` did not know the new `cinder-backup` service: shutdown left it running while etcd and RabbitMQ stopped under it, and a cold start did not start it. Shutdown stops it before `cinder-volume`; startup starts it after.
- `manifests/prod_cinder_cluster.scala`: `[nova] cafile` in cinder.conf. cinder-api checks with Nova, over https through Keystone with the caller's token, before it deletes the attachment of an in-use volume; with no CA there the call failed with `CERTIFICATE_VERIFY_FAILED`, cinder-api answered HTTP 500, and no volume could be detached, so volumes stuck in `detaching` and `in-use` and every later volume test failed on the volume quota (the fuller Tempest run: 679 ran, 425 passed, 209 skipped, 45 failed). Found from the Tempest run. Applied on prod and re-tested: it also needed the `service` role for the `nova` Keystone user in project `service` (Nova sends a service token with its detach call, and Cinder answers 409 `ConflictNovaUsingAttachment` without it; granted by hand on the live cloud, not yet in the manifests). After both, the attach/detach test passes and the re-run of the failed tests went from 45 failures to 14.
- `manifests/prod_glance_cluster.scala`: `worker_self_reference_url` (`http://<node address>:<port>`) in glance-api.conf. A glance-direct import stages the image on the disk of the node that took the upload, and the import call can arrive at another node through the VIP; that node found no staged file (`FileNotFoundError` in `/var/lib/glance/os_glance_staging_store`) and the import failed (Tempest `test_image_glance_direct_import`). With the URL set, the nodes pass the import on to the node that holds the file.
- `manifests/prod_tempest_install.scala`: `accounts.yaml` lists the roles `member` and `reader` for the `tempest` account. Tempest matches test credentials by role, and tests that need `reader` failed with `No credentials matching role: reader`.
- `cephOrchService` (apply) marked a spec as applied when cephadm had refused it: Ceph 20's `ceph orch apply -i` can print `ServiceSpec: __init__() got an unexpected keyword argument ...` and still exit 0. The step now fails with cephadm's message unless `ceph orch ls` lists the service afterwards, and writes no state file then, so the next run tries again (ApplyCheck covers it).
- `utils/test-shell-sources.sh` (also in the GitLab pipeline) failed on four scripts: `test_kafka.sh`, `test_kafka_tls.sh` and `lab-startup.sh` named playbooks as `manifests/<file>` instead of by their bare name, and `test-bmc-port.sh` wrote its fixture configs through a literal `config/` path (now a variable for its own temporary directory).
- `utils/check-no-secrets.sh` (the first step of the GitLab pipeline) counted a PEM header alone as a private key: three prod manifests check that a stored secret starts with `-----BEGIN PRIVATE KEY-----`, and `test_kafka_tls.sh` counts that header in a keystore, so the pipeline failed before building. It now counts the header framed by dashes and followed by the end of the line or by key material, not one that ends a string. A pattern that begins with a dash is passed to `git grep` with `-e`, and an error from `git grep` fails the check instead of being read as no match.
- The release workflow cuts release notes over GitHub's limit (125000 characters) to the section's opening paragraph and a link to CHANGELOG.md. The section for 0.1.242, which covers 0.1.211 to 0.1.242, was 270000 characters, so the first run for v0.1.242 built the packages and then failed to publish them.

### Added
- `utils/shutdown-all.sh`: the whole shutdown in one script, run from scala0. Stages: the VMs that use the lab Ceph cluster (groups `k8s` and `openstack`, `stop-vm.sh --parallel 10`), `prod-shutdown.sh --yes --poweroff --ceph`, `lab-shutdown.sh --yes --poweroff`, `stop-vm.sh --parallel 10 --node-groups all` for what is still running, and a report of the VMs libvirt still lists as running. Dry run without `--yes` (prints the commands and the VMs each stop-vm stage would take); stops at the first stage that fails; no `--force`; the machine it runs on is left out of the VM stages (scala0 is in neither group, tst15 is in `all`). `--keep-ceph` keeps Ceph and the Ceph VMs, `--allow-instances`, `--allow-jobs` and `--wait` pass through. `utils/test-shutdown-all.sh` (19 checks, in `make check-prod-build`) runs it against stand-ins for the four scripts and `orphera nodes`: the dry run, the order, the self-exclusion, `--keep-ceph`, the pass-through options, a failing stage stopping the rest, the report. Not run on the real lab.
- `docs/PROD-TEMPEST.md`: the checks to make before a full run (services up, the project empty, no queued test images, no second run), what the first full run found with the cause and fix of each failure (Cinder's `[nova]` CA, the `service` role of the Nova user, the `reader` role in `accounts.yaml`, the backup service, the Glance staging area), the failures that are expected, and how to clear what a failed run leaves behind (volumes in `detaching`, snapshots in `backing-up`, backups in `error`). Records that the `service` role for the `nova` user was granted by hand and is not yet in the manifests.
- `utils/prod-shutdown.sh --ceph`: stops the lab Ceph cluster (PROD_CEPH_MONS) after the prod services, so that a planned power-off of everything is `--yes --poweroff --ceph`. Refused unless every placement group is active; sets any CephFS file system down, sets `noout`, `norecover`, `norebalance`, `nobackfill`, `nodown` and `pause`, records them in a marker file on the Ceph admin node, stops `ceph.target` on each Ceph host (the admin node last) and checks that no Ceph container is left; with `--poweroff` the Ceph VMs are powered off after the prod VMs. Not the default: that cluster also serves the lab. `utils/prod-startup.sh` clears exactly those flags once Ceph answers, when the marker is there (with `pause` left set no client could read or write). Checked in `utils/test-prod-startup.sh` (38 checks): the flags script and the unset script against a stand-in `cephadm`, the refusals captured, the order of the stages and of the power-offs.
- The prod cloud's block storage backup service. `manifests/prod_cinder_cluster.scala` runs `cinder-backup` (Kolla image, Ceph driver) on prod0, prod1 and prod2, active/active in the cluster `prod` like `cinder-volume`; the container holds the keyrings of both `client.prod-cinder` (it reads and restores the volumes through their RBD connection) and `client.prod-cinder-backup` (the backups pool). `manifests/prod_cinder_ceph.scala` makes the pool `prod-backups` and the cephx user `client.prod-cinder-backup` (caps `mon profile rbd`, `osd profile rbd pool=prod-backups`) from the secret `prod/cinder/backup-ceph-key`; `config/prod-site.env` has `PROD_CEPH_BACKUPS_POOL` and `PROD_CEPH_BACKUP_USER`; `utils/prod-build.sh` makes the secret and checks the pool. The check that all services report up now includes `cinder-backup`. Found from the Tempest run: five backup tests failed with `Service cinder-backup could not be found`. Applied on prod: the three `cinder-backup` services report up and the five failed backups from that run could be deleted; the backup tests are not re-run yet.
- `manifests/test_access_limits.sh`: lab test of the L1 refusals on one node (default tst39, the node of the role `applier`): with an operator certificate of role `applier` (made for the test, removed at the end) a user with uid 0 and a user in the group `sudo` are refused, in the agent's words, and are not made; an ordinary user is made and a second apply changes nothing; the default certificate (role `admin`, which has `all`) may make the `sudo` user. What the agent says is captured and asserted, not logged as an error. The test users (`limtest-*`) are removed at the end. Run on tst39 with the 0.1.244+go agent on 2026-12-20: 16 of 16 passed.
- `limits:` of a role in `access.yaml` (docs/RESOURCE-LIMITS-DESIGN.md, L2 and L3; agents 0.1.245, Go and Scala): the names `apply-access` and `apply-software` may act on. Kinds: `users` (create, change, delete, and the keys of the user), `groups`, `usergroups` (the groups given to a user), `packages` (install and remove), `units` (enable, disable, start, stop, restart); each a list of names, or names ending in `*`. `orphera issue-policy` writes one `limit <role> <kind> <names>` line per kind; the agent checks every action of a call before the first runs, so a refused call changes nothing: `refused: role 'deployer' may install or remove only the packages ceph-*, chrony; telnetd is not one of them`. A kind with no list is not limited; a caller with several roles may do what any role that may make the call allows (a role without the operation has no say). `issue-policy` refuses an agent older than 0.1.245 for a policy with `limit` lines (it would refuse every call), refuses a kind the role has no operation for, and warns for each role without `all` or `run` that has `apply-access` or `apply-software` and no limit for some kind. New role `limitlab` in `access.yaml` (tst39) and `manifests/test_name_limits.sh`, the lab test. `AgentTypedCheck` has 9 new checks, `AccessPolicyCheck` 6, and `limits_test.go` the Go cases. `make test` passed (AgentTypedCheck 234, AccessPolicyCheck 101, Go tests) and `manifests/test_name_limits.sh` passed 16 of 16 on tst39 with the 0.1.245+go agent on 2026-12-20. The Scala agent's checks are unit checks only (no Scala agent was run in the lab).
- Built-in refusals for `apply-access` (docs/RESOURCE-LIMITS-DESIGN.md, L1; agents 0.1.244, Go and Scala): on a node with an access policy, a role without the operation `all` is refused, before any action of the call runs, a change that is root by definition: a user created with uid 0 or given uid 0, a user created or changed into one of the groups `root`, `sudo`, `wheel`, `adm`, `shadow`, `disk`, `docker`, `lxd`, `libvirt` or `kvm` (or any group with gid 0, by name or number), a key added for a uid 0 user, a uid 0 user changed or deleted, a gid 0 group changed or deleted, or a group made with gid 0. The message is `refused: role 'R' may not make this change: it ... (a root-equivalent change; only a role with the operation all may make it)`. It needs no policy line and `paths` does not matter (these calls name no file); a role with `all`, and a node with no policy, are not limited, and a caller with several roles is limited only when none of them has `all`. Behaviour change for a role without `all` that today creates a user in `sudo` or `docker`. `AgentTypedCheck` has 7 new checks (one shared case table with the Go agent's `TestAccessRisk`); the Go tests (`accesslimits_test.go`) were run in isolation here. The Scala agent is not compiled where this was written.
- `manifests/prod_tempest_account.scala`: the Keystone project `tempest` and its user `tempest` (role `member`, password from the secret `prod/tempest/password`) on the prod cloud, made through the Keystone API from the first control node, for Tempest to run as; a second run changes nothing, and a changed secret sets the user's password on the next run. No quotas and no Tempest installation yet. Not compiled or run where this was written (the Python helper compiles).
- `manifests/prod_tempest_install.scala`: Tempest on the prod cloud, on the first control node: a Python virtualenv with Tempest 43.0.0 (the 2025.1 tag) and the OpenStack client, pinned by the 2025.1 upper constraints; `/usr/local/sbin/orphera-tempest-fixtures`, which as admin sets quotas for the project `tempest`, makes two flavors, two public cirros 0.6.3 images (checked against the published MD5SUMS) and the network `tempest-net` with a router to `provider`, and writes `tempest.conf` and `accounts.yaml` (pre-provisioned credentials, so Tempest itself never uses admin, one test at a time) from their ids; `/usr/local/sbin/orphera-tempest` (`smoke` or any `tempest` arguments). The fixtures script was run against a stand-in for the `openstack` client only. Apply `prod_tempest_account.scala` first.
- Object storage for the prod cloud, S3 and Swift: `manifests/prod_rgw_cluster.scala` (apply, on the Ceph admin node tst0) runs the Ceph RADOS Gateway as the cephadm service `rgw.prod`, one daemon on each Ceph host of the new `PROD_RGW_NODES` (tst0, tst1, tst2; placed by the orchestrator label `rgw-prod`), each serving HTTPS on `PROD_RGW_BACKEND_PORT` (7443). haproxy on the control nodes passes the VIP's new `PROD_PORT_RGW` (8080) through to them (`listen rgw_api` in `prod_mariadb_haproxy_keepalived.scala`), so clients use `https://prod.ljalbinson.com:8080` with the prod CA. The prod objects are kept apart from the lab RGW in a realm, zonegroup and zone of their own (`PROD_RGW_REALM`, `prod`; pools `prod.rgw.*`). Ceph makes the first realm of a cluster the default realm, which the lab RGW (no realm) would follow at its next start, so the description removes that default whenever it names the prod realm. The certificate (`prod/rgw/server-crt` and `server-key`, made by the new `utils/prod-rgw-secrets.sh` and signed by the prod CA; it names the VIP and the three hosts) is stored with its key, one PEM, in the mon config-key `rgw/cert/rgw.prod`, where the frontend cephadm gives the daemons (`beast ssl_port=7443 ssl_certificate=config://rgw/cert/rgw.prod`) reads it (Ceph 20.2.5 refuses `certificate_source` in the spec, and RGW does not read cephadm's certificate manager), the daemons are redeployed when it changes,, and the daemons get the prod CA as their CA bundle through the spec's `custom_configs` to verify Keystone on the VIP. Registered in the prod Keystone: user `rgw`, services `swift` (object-store) and `s3`. It ends with a Swift and an S3 round trip through the VIP. `utils/prod-build.sh` has a new step `rgw` after `skyline` (haproxy, the manifest, each control node reaching each daemon, the VIP's port, the two round trips) and makes `prod/rgw/service` and the certificate in its `secrets` step; `make check-prod-build` (`test-prod-build.sh`, 68 checks) covers the step, the order of the secrets and a half-made certificate. Six guarded `command`s (docs/commands-allowed.txt). The certificate script was run here against a stand-in secret store; the Scala was not compiled or run where this was written (no Maven access), and nothing has run on the lab.

## [0.1.242] - 2026-12-16

Versions 0.1.211 to 0.1.242 (no section of their own). The main lines: standalone Ironic, phases 0 to 4 (docs/IRONIC-DESIGN.md, docs/IRONIC-TUTORIAL.md); Kerberos and Keycloak; Scala agent parity with the Go agent (0.1.219).

### Fixed
- Scripts with `pipefail` (47 tests and utilities, and the three older ironic tests before them) no longer pipe into `grep -q`: grep stops at its first match, the writer dies of SIGPIPE, and `pipefail` turned a match found early in a long output into a failure (seen in `test_ironic_nodes.sh`). A variable is given to grep as a here-string; a command's output is read to the end (`grep … >/dev/null`). Remote scripts (quoted strings and heredocs run on other hosts) are unchanged.
- `virtualbmc.scala`: the unit `orphera-vbmcd` removes `/root/.vbmc/master.pid` before each start. After gs9 crashed, the file named a process number that another process had after the reboot, so vbmcd refused to start ("server PID #3262 still running", restarted 185 times) and Ironic lost its IPMI endpoints until the file was removed by hand. systemd already runs one vbmcd at most. `test_virtualbmc.sh` checks that vbmcd starts with such a file in place (`NO_STALE_PID=1` skips it, as it restarts vbmcd). Applying the playbook restarts vbmcd once, for the changed unit; it starts again the endpoints that were running.
- SchemaCheck (`make test`) uses the real `config/prod0.yaml` with its hypervisor set to gs9, the hypervisor of the test's own inventory: since prod0 moved to gs2, five of its checks failed with "hypervisor 'gs2' is not a node of the inventory".
- `utils/move-vm.sh` and `utils/move-vm` (Scala Native) call `stop-vm.sh --nodes <vm>`: they still gave the name as a bare argument, which `stop-vm.sh` refuses since it takes `--nodes`, so every move of a running VM stopped at the shutdown (and rolled back). The hints they print name `start-vm.sh --nodes <vm>` too. `test-move-vm.sh` stands in for the shutdown, so it did not see this.

### Added
- Ironic phase 4 (docs/IRONIC-DESIGN.md; agents 0.1.243): one playbook, `manifests/ironic_nodes.scala`, takes the machines with `provisioned: ironic` from their configs to managed nodes: enrolled in the Ironic on iro0 with their IPMI settings and provisioning port, deployed with the image of their `os` and a configdrive made from the config, then the agent installed over SSH on each deployed machine whose agent does not answer. A deployed machine is written again only with `IRONIC_REDEPLOY=yes` (a different image or a failed deploy is reported otherwise), a node no config names removed only with `IRONIC_DELETE=yes`, a busy node or one a person put in maintenance reported; `IRONIC_ENROLL_ONLY=yes`, `IRONIC_VMS`; check run with `ORPHERA_CHECK=true`. New: the apply resource `ironic_node` (`Resources.ironicNode`, `Resources.ironicOthers`), its rules `IronicPlan` (pure, `IronicPlanCheck` in `make test`, every row of the design's table), the agent call `ApplyIronic` and read kinds `ironic_node` and `ironic_others` (Go agent only, `applyironic.go` with tests against a fake Ironic; the Scala agent answers UNIMPLEMENTED; policy operation `apply-ironic`), `Env.applyIronic`, `NodeClient.applyIronic`. `ironic_image` needed nothing new: `ironic_host.scala` already serves the images with the typed `download`. Test: `manifests/test_ironic_nodes.sh` (a check run, the full cycle, a second run unchanged, drift and a stray node reported and asserted, removal and redeploy with the flags). No `command`s. Lab: `test_ironic_nodes.sh` 38/38 (irt0 UEFI Rocky 9, irt1 BIOS Ubuntu 24.04, the redeploys included).
- The MACs of a VM built through Ironic can be left out of its config, or left empty: reading the config works them out from nic0's address by the design's rule (`VmMacs` in `ConfigYaml.scala`: `52:54:00` and the last three octets in hex; the provisioning NIC's from the same last octet on 10.10.4.0/24). A written `mac:` wins. The schema accepts a missing or empty `mac:` for nic0 and `pxe`; `validate-schemas` checks the worked-out MACs for clashes like written ones, and refuses an Ironic VM with no `mac:` whose nic0 address is not IPv4. A VM not built through Ironic still gets libvirt's choice. `utils/orphera-sources.sh` has the same rule (`mac_of_ipv4`, `ironic_mac`) for the shell tests. `config/irt1.yaml` now leaves its MACs out (they are the same as before), and irt0 keeps them written, so both are tested. BmcPortsCheck: the rule, addresses that are not IPv4, a config without MACs, an empty `mac:`, a VM not built through Ironic, a refused IPv6-only Ironic VM, and a clash between a worked-out MAC and a written one.
- `docs/IRONIC-TUTORIAL.md`: a tutorial in two parts for the standalone Ironic, setup (the Ironic host, VirtualBMC and its port table, the database, the checks) and usage (a new VM from its config to a deployed, bootstrapped node through the REST API, redeploying and removing it), with the surprises met on the lab. Documentation only.
- Deploying through Ironic, phase 3 of docs/IRONIC-DESIGN.md. `orphera ironic-configdrive <vm> [--ssh-key FILE]` prints the configdrive of a VM with `provisioned: ironic` as the JSON Ironic's API takes with a deploy (`IronicConfigDrive`): `meta_data` (name, FQDN, public key), `user_data` (cloud-config: `localadmin` with sudo and the SSH key, password locked and no password login, `/etc/hosts`, apt timers off) and `network_data` (nic0 by MAC with its static address, default route and DNS servers; `nics:` entries with an address). No password, private key or agent certificate is in it; the agent is installed by `orphera bootstrap` afterwards (decision D7). `ironic_host.scala` writes `/etc/ironic-dnsmasq/hosts.d/orphera` from the configs, one line for each Ironic VM's provisioning MAC, so dnsmasq answers only those. `manifests/test_ironic_deploy.sh`: checks the conductor can build the ISO, and for irt0 (UEFI, rocky9) and irt1 (BIOS, noble) enrolls if needed, asserts that a deploy with a wrong image checksum fails with a checksum error, deploys the catalogue image (checked by Ironic against its sha256) with the configdrive, checks SSH, hostname, OS, firmware, addresses and the locked password, runs `orphera bootstrap`, `orphera run` and `gen_set_dns.scala`, undeploys, deploys again onto a fresh disk and bootstraps again. Tab completion for `ironic-configdrive`. No new `command`s. `ironic.conf` sets `[pxe]tftp_master_path` under the TFTP root: the default, `/tftpboot/master_images`, is outside the conductor's mounts, and the first deploy failed with `Permission denied: '/tftpboot'`. The provisioning NIC is left without an address on Rocky too: NetworkManager made a DHCP connection for it on its own (irt0 had 10.10.4.161), so the user data sets `no-auto-default=*` and deletes that connection at first boot. Run on the lab: irt0 (UEFI, rocky9) in full on 2026-12-14 after the NetworkManager fix; irt1 (BIOS, noble) 22/22 on 2026-12-15. The test also fails at once, with Ironic's answer, when Ironic refuses a provision request, and lifts the maintenance Ironic sets after power failures (a hypervisor down). The cloud-config was checked here as YAML; the Scala was formatted with scalafmt but not compiled or run where this was written.
- `utils/hv-memory.sh` (`hv-memory` on the `PATH`): the memory balance of each hypervisor, by default every member of the inventory group `hypervisors` (st0 included), or `--nodes hv,...`. One line each: RAM, the memory given to the running VMs and to all defined VMs (and each as a multiple of RAM), the ZFS cache's limit and present size, memory in use, swap, and the running VMs plus the cache limit against RAM, marked OVER above 1. `--vms` adds every VM, largest first, for choosing what to move. Read-only; exit 1 if a hypervisor did not answer. Written after gs9 stopped with about twice its RAM given to its VMs and ZFS allowed half of it. Tab completion. Tried here against a stand-in `orphera` and `virsh`, not on the lab.
- Blank VMs for Ironic and their enrolment, phase 2 of docs/IRONIC-DESIGN.md. VM configs take `provisioned: native|ironic` (absent is native), `boot_mode: uefi|bios`, `pxe: {mac, bridge}`, `bmc: {driver, address, port, username, password_secret}` (a VM leaves it out and uses its hypervisor's VirtualBMC), `root_device: {size}` and `nic0.mac`; `ConfigYaml` reads them (`VmParams.provisioned`, `bootMode`, `pxe`, `bmc`, `rootDeviceGb`, `Nic0.mac`), the schema requires `boot_mode`, `pxe` and nic0's `mac` with `provisioned: ironic`, and `orphera validate-schemas` checks that `os` is a key of `catalogues/os-images.yaml`, that each MAC is used once across the configs, and warns about an Ironic VM with no VirtualBMC port. They are stored in a new JSON column `vm_config.provisioning` (`schemas/mariadb/004-provisioning.sql` for an existing database; `001-tables.sql` for a new one), loaded, exported and compared by `orphera db`. `kvm_zfs_vm_provision.scala` and `kvm_native_vm_provision.scala` refuse a config with `provisioned: ironic`. `manifests/kvm_ironic_vm_define.scala` (apply, on the hypervisors): a blank qcow2 disk (ZFS dataset or the libvirt image area, as the provision playbooks choose), the domain defined and not started (q35; UEFI through libvirt's firmware selection with secure boot and enrolled keys off, or SeaBIOS; the provisioning NIC first, then nic0, each with its MAC), and its VirtualBMC endpoint on the port of the table; a domain that exists is left alone. `manifests/kvm_ironic_vm_teardown.scala` removes the endpoint, domain and disk of the VMs named in `IRONIC_VMS`. Test VMs `irt0` (UEFI, rocky9, 10.10.1.81) and `irt1` (BIOS, noble, 10.10.1.82) on gs9: configs, inventory entries (group `ironic-vms`) and ports 6230 and 6231 in `config/bmc-ports/gs9.yaml`. `manifests/test_ironic_enroll.sh`: defines them, checks the domains (state, NIC order and MACs, firmware) and endpoints, asserts that a node with a wrong IPMI password is not managed, enrolls each through the REST API with a port for its pxe MAC, `manage` and `provide`, powers it on and off through Ironic and compares with libvirt, sets the boot device to pxe and disk and compares with the domain, removes the node, and checks a second apply changes nothing. `BmcPortsCheck` has 9 new checks (reading the fields, the rules, the database round trip). Run on the lab (2026-12-14): `test_ironic_enroll.sh` 40/40 for irt0 (UEFI) and irt1 (BIOS); leftover nodes are removed with maintenance on and DELETE retried, since a node is locked while the conductor retries its BMC. Ironic reaches a hypervisor's VirtualBMC at the hypervisor's new inventory var `bmc_address` (gs9: 10.10.1.11, its address on iro0's network; through 192.168.1.76 the replies came back from 10.10.1.11 and ipmitool dropped them), and the wrong-password check runs after the right password has managed the node, so the password is the only difference. The schema rules were checked here with Python's jsonschema against the new and existing configs, and 001/004 on MariaDB 10.11 (fresh and upgraded, 004 twice, invalid JSON refused); the Scala was formatted with scalafmt but not compiled or run where this was written.
- The standalone Ironic host, phase 1 of docs/IRONIC-DESIGN.md. VM `iro0` (`config/iro0.yaml`: Ubuntu 24.04 on gs9, 10.10.1.80 on br-net101 and 10.10.4.10 on br-net104, the provisioning network, with its own routing table; inventory node and group `ironic`). `manifests/ironic_database.scala`: the `ironic` database and user on the lab Galera cluster (tst3, through the VIP; secret `ironic/db`). `manifests/ironic_host.scala` on iro0: ironic-api and ironic-conductor as Kolla 2025.1 containers (pulled through the Kolla caches as quay.io mirrors), HTTP basic auth (user `ironic`, secret `ironic/api`, bcrypt htpasswd), JSON-RPC between them on 127.0.0.1:8089, the `ipmi` hardware type, iPXE boot, `direct` deploy, no automated cleaning, `dhcp_provider = none`; `ironic-dbsync upgrade` guarded by a stamp and the `nodes` table; nginx on 10.10.4.10:8080 only serving `/var/lib/ironic/httpboot`; dnsmasq (DHCP and TFTP on enp2s0, no DNS, no router or DNS server handed out, only the MACs in `/etc/ironic-dnsmasq/hosts.d`, none yet; `undionly.kpxe` or `snponly.efi` by TFTP, then `boot.ipxe` over HTTP), its configuration written before the package so its first start does not collide with systemd-resolved; the deploy ramdisk (IPA, CentOS Stream 9, stable/2025.1) checked against the published `.sha256` files; and the OS images of the new `catalogues/os-images.yaml` (`rocky9`: Rocky 9.9 of 2026-11-12, `noble`: Ubuntu 24.04 of 2026-10-17, each pinned by file name and sha256). Three `command`s (the ramdisk, the htpasswd file, the db sync), listed in `docs/commands-allowed.txt`. `manifests/ironic_teardown.scala` undoes it (the downloads stay unless `IRONIC_PURGE=yes`; the database is dropped only with `IRONIC_DROP_DB=yes`). `manifests/test_ironic_host.sh`: the units, the API with and without the password (the 401 is asserted), the ipmi hardware type, the node list, JSON-RPC and nginx not reachable on the lab address (asserted), boot.ipxe, the ramdisk and image checksums, the TFTP files, dnsmasq on 67 and 69 and not 53, and a second run changing nothing. `virtualbmc.scala`, its teardown and test include gs9 by default. Run on the lab (2026-12-14): iro0 built with `mk-new-and-empty.sh`, VirtualBMC on gs9 and its (empty) port table, then `test_ironic_host.sh` 26/26 with a second apply changing nothing. Fixed on the way: UEFI machines get `snponly.efi` (Ubuntu's `ipxe.efi` is a symlink, which a typed copy refuses); `/var/lib/ironic/tmp` is mode 0700 (otherwise Kolla's start script tries `sudo chmod`, is refused, and the conductor never starts); the test reads the secret after the apply that makes it; and the apply waits for `boot.ipxe` (with `#!ipxe` in it) and for the ramdisk separately, since `alsoUrls` accepts either URL and so had let a stopped conductor through.
- VirtualBMC port tables, phase 0 of the standalone Ironic design (docs/IRONIC-DESIGN.md, section 5a, also on this branch). Each hypervisor's VirtualBMC ports are a file in git, `config/bmc-ports/<hypervisor>.yaml` (hypervisor, range, and a port per VM), instead of 6230 plus the VM's number, so a VM can have any name. `orphera bmc-port`: `allocate <vm>` (the lowest free port of the VM's hypervisor, a new table taking 6230-6999 or `--range`), `release <vm>`, `move <vm> <hypervisor>` (after the config names the new hypervisor), `list`, `port <vm>` (for scripts), `check` (each table against `vbmc list` on its hypervisor, through `orphera run`, and against the configs; read-only, exit 1 on a difference, a stopped endpoint included) and `import <hypervisor>` (a table from the endpoints running there now, ports unchanged, VMs whose config names another hypervisor or that have none left out with the reason). The changing actions write the file for you to commit and refuse while it has uncommitted changes, and refuse a result that breaks the rules. `schemas/bmc-ports.schema.json`; `orphera validate-schemas` checks the tables and the rules across them (a port once per hypervisor and inside the range, a VM in one table, its config naming that hypervisor, the hypervisor in the inventory), when it checks every config. `schemas/mariadb/003-bmc-ports.sql` (schema version 2): `bmc_port_range` and `bmc_port`, with keys that repeat the rules; `orphera db load` inserts the tables after the configs (only when no files are named), `--replace` deletes them first, and `orphera db export` reads, writes (`config/bmc-ports/`) and compares them. `utils/vbmc-vm.sh` takes the port from `orphera bmc-port port`, refuses a VM with no port for `add`, `power` and `bootdev`, and `add --all` adds the VMs in the tables. Tab completion for `bmc-port`. Tests: `BmcPortsCheck` (in `make test`), `utils/test-vbmc-vm.sh` (`make check-vbmc-vm`, stand-in orphera, 14 checks, run here), `utils/test-bmc-port.sh` (`make check-bmc-port`, the real orphera in a temporary git repository with a stand-in for `orphera run`), 6 new completion checks. The SQL was run here on MariaDB 10.11 (both files, 003 twice, a load, each key refusing its clash, the `--replace` delete order). Run on the lab (scala0, 2026-12-14): `make test` (`BmcPortsCheck` 48/48), `make check-vbmc-vm` 14/14; 003 applied to the Orphera database (on scala0); `import` of gs1, gs2, gs3 and st0 (no endpoints existed, so the tables are empty), `check` agrees, `db load --replace` and `db export --compare` equal. `bmc-port` exits 2 on a usage error (`Main` had mapped every failure to 1). `move-vm.sh` does not move a VM's entry yet.
- `docs/KERBEROS-TUTORIAL.md`: a step-by-step tutorial for the Kerberos features (IPA groups, turning ticket checking on, `orphera whoami`, `accept`, `required`, revoking, recovery, `test_kerberos.sh`). Documentation only; the commands in it are those used in the lab tests, except where it says a recipe is untried.
- `orphera whoami [--nodes ...]` (docs/KERBEROS-AUTHZ-DESIGN.md; agents 0.1.240, Go and Scala): each agent says who it took this caller to be and what it decided, in the words of its own log line (`operator=... role=... krb=alice@R.COM groups=a,b as viewer allowed`, or `REFUSED: why`). The agent puts those words in the response trailer `orphera-who` of every call it has accepted the token for, refused calls included (printable ASCII, at most 1000 characters; a caller sees only itself, and an unauthenticated call gets nothing); `whoami` makes a `GetVersion` call and reads the trailer with a client interceptor, so it works for a caller whose role may not read the version, which is the case it is for. It is not checked early by the orchestrator and not audited. An agent older than 0.1.240 answers without the trailer and `whoami` says so. Version 0.1.240. Not compiled where this was written; the Go text logic has tests (`whoami_test.go`, run in isolation here) and `AgentGuardCheck` and `AccessPolicyCheck` have new checks; the trailer itself is for the lab.
- Kerberos, step K5 (docs/KERBEROS-AUTHZ-DESIGN.md): a run that carries no ticket is refused at once by the orchestrator, before any node is contacted, when it names a node on Kerberos mode `required` ("this caller (no ticket) may not run commands (access.yaml); no node was contacted: bao1: this node requires a Kerberos ticket and this run carries none (kinit, then ORPHERA_KERBEROS=1)"), whoever holds the certificate. The check also runs for a caller with no operator and no ticket (it reads `access.yaml` for that), and says nothing about an `access.yaml` it cannot read unless the caller asked for access control. `manifests/test_kerberos.sh`: a lab test on one FreeIPA client node, with whichever agent it runs: tickets for a viewer and an administrator in temporary caches (the administrator's password from the secret store, the viewer's asked for), the node on `accept` and then on `required` through a temporary change to `access.yaml` that is put back however the test ends, with the agent's refusals asserted inside the test (13 checks), the policy removed at the end. The design document has a runbook for moving a node to `required` (a job with no person needs an IPA account and keytab of its own; the way back after a lockout goes over SSH). `AccessPolicyCheck` has 2 new checks. Not compiled where this was written; the script's logic was run against stand-ins here (13 passed), not against the lab.
- Kerberos, step K4 (docs/KERBEROS-AUTHZ-DESIGN.md): the Scala agent (0.1.239) does what the Go agent does. With `ORPHERA_KERBEROS=on` and `ORPHERA_KERBEROS_REALM` in `agent.env` (`ORPHERA_KEYTAB`, default `/etc/krb5.keytab`) it checks the ticket in the `orphera-krb` header with the JDK's own GSS-API acceptor (a JAAS login with the host keytab, `principal=*`; the JDK keeps the replay cache), once per call, takes the caller's groups from `id -Gn` (kept 60 seconds), and gives the call the roles of those groups by the policy's `kerberos_realm`, `kerberos_mode` and `kerberos_group` lines, with the same words and the same rules as the Go agent: `accept` (no ticket keeps the certificate's role; a ticket sent and not accepted is refused), `required`, several roles = any may, revoked principals, a realm other than the policy's refused, no start when the policy uses Kerberos and the agent does not (or is for another realm), or when `ORPHERA_KERBEROS` is set and the keytab cannot be used. The roles reach the path checks comma-separated in the role header (`PathLimits`; a path is allowed when any role allows it). The shared policy parser (`common/Policy.scala`) now reads the `kerberos_*` lines, so the orchestrator's early refusal reads the same file; `orphera issue-policy` places a Kerberos policy on a Go agent of 0.1.238 or later or a Scala agent of 0.1.239 or later. Version 0.1.239. Not compiled where this was written; `AgentGuardCheck` has new checks (the policy lines, tokens, principals, the group cache, the ticket handling with a stand-in verifier, and the decision table with certificates), `AgentTypedCheck` one (roles in the path header), `AccessPolicyCheck` two changed. The JDK acceptor against a real keytab is for the lab (a Scala agent on a node that is an IPA client).
- Kerberos, step K3 (docs/KERBEROS-AUTHZ-DESIGN.md): the orchestrator knows the caller by its ticket. With `ORPHERA_KERBEROS=on` and a ticket, the early refusal ("ktest (viewer) may not run commands (access.yaml); no node was contacted") uses the roles of the caller's IPA groups (`id -Gn` of the account in the principal, mapped by `kerberos: groups:` in `access.yaml`), node by node by the node's mode: `off` uses the certificate's role only, `accept` the groups' roles when there are any and else the certificate's, `required` the groups' roles only. A caller with several roles may do what any of them may. When this machine does not know the groups (a control host that is not an IPA client), or none of them is mapped, nothing is refused early and the agent's refusal is the one reported. `apply --check` and the read commands need only read operations, so a viewer can run them by ticket. The audit log gets `krb` (the principal) and `groups` next to `operator` and `role`. `ORPHERA_ACCESS_CHECK=off` still turns the early check off. Not compiled where this was written (needs `make fmt`, `make test`, `make orpheracli`); `AccessPolicyCheck` has 9 new checks.
- Kerberos, step K2 (docs/KERBEROS-AUTHZ-DESIGN.md): the role of a caller can come from its FreeIPA groups. A policy file may have `kerberos_realm`, `kerberos_mode off|accept|required` and `kerberos_group <ipa group> <role>` lines; the Go agent (0.1.238) then takes the roles of a call that carries a ticket from the groups `id -Gn <user>` gives on the node (a caller in several groups holds all their roles, and a call is allowed when any of them allows it, also for `paths`). `accept`: a call without a ticket keeps the certificate's role, and a ticket that was sent and not accepted is refused (it never falls back); `required`: a ticket is needed and the certificate's `OU` is not used (the certificate still has to be valid, and not revoked). The `revoked` file takes principals as well as serial numbers. The ticket is checked once per call (a replayed authenticator is refused), and the result is kept with the call for the path checks. The agent does not start when the policy uses Kerberos and `ORPHERA_KERBEROS` is not on or is for another realm, and refuses every call if the policy is changed to that afterwards. `ORPHERA_KERBEROS=on` is the value now (`log` is accepted as the same). `access.yaml` has a `kerberos:` section (realm, IPA group to role or roles, default mode, `nodes:` with `accept:` and `required:` lists) and `revoked:` takes principals; `orphera issue-policy` writes the lines for each node (a group's roles that do not apply on the node are left out; a node whose groups give it no role is an error) and refuses a node whose agent is not a Go agent of 0.1.238 or later. The Scala agent refuses a policy with Kerberos lines and says why (K4 will teach it). `manifests/ipa_orphera_roles.scala` makes the IPA groups orphera-viewers, orphera-deployers and orphera-admins and their members (IPA_ORPHERA_VIEWERS, _DEPLOYERS, _ADMINS). Version 0.1.238. Not compiled where this was written (Scala and the manifest); the Go logic around the policy has tests in `krb_policy_test.go` and `policy_test.go`, run in isolation here.
- Kerberos, step K1 (docs/KERBEROS-AUTHZ-DESIGN.md): an agent can check the Kerberos ticket a caller sends and name the caller in its journal, `krb=alice@LJALBINSON.COM groups=orphera-deployers,staff`; it refuses nothing on it. Go agent: `ORPHERA_KERBEROS=log` and `ORPHERA_KERBEROS_REALM` in `agent.env` (`ORPHERA_KEYTAB`, default `/etc/krb5.keytab`); the ticket is an AP-REQ for the node's `host/<fqdn>` principal, in the call metadata `orphera-krb`, checked with the host keytab (gokrb5, which also refuses a replayed authenticator); the groups come from `id -Gn <user>` (the agent is built without cgo, so Go's own lookup does not see SSSD) and are kept for 60 seconds; a principal of another realm or with an instance (`alice/admin`) is not looked up. A ticket that is not accepted is logged as `krb=REJECTED(reason)`; the call still goes through. The agent does not start if Kerberos is asked for and the keytab or realm is missing. The checking is built in only with `make GOTAGS=krb` in `agent-go` (needs `go get github.com/jcmturner/gokrb5/v8 && go mod tidy` once); without the tag the agent starts as before and refuses to start only if `ORPHERA_KERBEROS` is set. Orchestrator: with `ORPHERA_KERBEROS=1` every call carries a new ticket for `host/<node host>` from the operator's ticket cache (`kinit`; the JDK reads `FILE:` caches only); with none, one warning per node and the call goes without (the ticket cache is read with a JAAS login that never prompts, so a script does not wait for a password). `utils/set-agent-kerberos.sh --nodes ... --realm ...` (or `--off`) sets the two lines and restarts the agents. Not compiled where this was written: the Go ticket check (`krb_gokrb5.go`) and the Scala code need `go get`, `make GOTAGS=krb`, `make fmt`, `make test`, `make orpheracli`; the logic around them (token framing, account names, group cache, ticket handling in the call log) has tests in `agent-go/internal/agent/krb_test.go`, run in isolation here, and `OperatorCheck` has two new checks.
- `utils/lab-shutdown.sh` and `utils/lab-startup.sh` also stop and start OpenBao and FreeIPA (`--stacks slurm,kafka,lustre,postgres,ipa,openbao`; `LAB_OPENBAO_NODES`, `LAB_IPA_NODES`, `LAB_OPENBAO_UNSEAL` in `utils/lab-site.sh`). Going down: OpenBao one node at a time (the last first), then FreeIPA (replicas before the server, `ipa.service`), then Lustre. Coming up: FreeIPA first (the server, then each replica, each until `ipactl status` succeeds with no stopped service), Lustre, Kafka, PostgreSQL, then OpenBao: the service on every node, `orphera apply manifests/bao_unseal.scala --nodes <the nodes that answer>` (a started node is sealed; the keys are in the secret store of the control host) and a check that every node reports `sealed: false`. The VMs are powered off (OpenBao, FreeIPA after PostgreSQL) and started with `--start-vms` too. Tab completion offers the two new stack names. `utils/test-lab-power.sh` has 12 new checks (60 in all: the stages and their order in the dry runs and with `--yes`, a stopped OpenBao node left out, a failed unseal stopping the start, the IPA and OpenBao waits against stand-in `ipactl` and `bao`). Not run on the lab.
- README: a section on the lab stacks (Slurm, Kafka, PostgreSQL, FreeIPA and OpenBao: VMs, manifests, tests, the `pg-site.env` and `ipa-site.env` settings files, the lab stop and start scripts).
- `command(..., secrets = Some(SecretCapture...))`: a command whose output is kept as secrets, for what a node makes once and shows once (the init keys of OpenBao or Vault). `SecretCapture.Whole("name")` keeps the trimmed output as one secret; `SecretCapture.Fields(List("bao/root-token" -> "/root_token", ...))` reads the output as JSON and keeps the strings at those JSON pointers. The output is never printed or logged (a plan or check names the secrets only, "run, keeping ... as secrets"), is read through temporary files of mode 600 on the node (stdout when the command succeeded, stderr when it failed, so a failure never prints what was to be kept), is stored in one all-or-nothing save (`SecretStore.setAll`, `Secrets.putAll`) and is masked. The command is not run, and fails with a message saying so, when a secret it would store already exists, since an initialisation cannot be run twice; `replaceSecrets = true` allows replacing. A message about a bad output names the JSON pointers, never a value. A guard (`unless`, `onlyIf`, `creates`) works as for any command. It is a parameter of `command(` so `docs/commands-allowed.txt` still counts it. `ApplyTarget` gets `capture(label, script, timeout)` (the node target implements it; other targets refuse). `ApplyCheck` has 12 new checks and `SecretsCheck` 4. Not compiled or run where this was written: needs `make fmt`, `make test`, `make check-manifests` and `make orpheracli`. A key passed to a later command (an unseal) is still in that command's arguments on the node.
- `list-vms` (shell and Scala Native) takes `--node-groups G1,G2` and `--exclude-nodes`, as `start-vm` does: only the VMs of those inventory groups are shown, under the hypervisors that have them, after a `VMs: ...` line; a VM that no hypervisor that answered has is named at the end (exit code 1). `--hypervisor H1,H2` (repeatable) names the hypervisors, the same as `--nodes`. Tab completion for all three; `utils/test-vm-scripts.sh` compares the two versions on 13 new cases. The native version is not compiled where this was written.
- A PostgreSQL cluster with Patroni as a third large stack to exercise Orphera: VMs `pg0`-`pg2` (10.10.1.60-62, Rocky 9, gs9, `config/pg*.yaml`, inventory var `cluster_ip`, group `postgres`; the client address is the VIP 10.10.1.63), `manifests/pg_cluster.scala` (on each node: EPEL, CRB and the PGDG repository with the distribution's postgresql module switched off, PostgreSQL 16, Patroni, etcd as a three-node cluster from a release binary, `/etc/patroni/patroni.yml` as a secret template that shows no diff, firewalld ports; secrets `pg/postgres` and `pg/replicator` made on first use; a changed Patroni configuration is not applied by a restart, which would stop all three nodes at once), `manifests/pg_haproxy_keepalived.scala` (haproxy on every node, port 5000 the primary and 5001 the replicas, found by asking Patroni's REST API on 8008; keepalived holds the VIP, priorities 101, 100 and 99; the SELinux boolean `haproxy_connect_any`, firewalld ports and VRRP; secret `pg/vrrp`) and `manifests/test_pg.sh` (a second apply changes nothing, one leader and two replicas in sync, port 5000 reaches the primary and 5001 a replica, 1000 rows on every node, a switchover, a failover by stopping the leader's Patroni with the old leader coming back as a replica with every row, the VIP moving when its holder's keepalived stops). Settings in `config/pg-site.env` (the file `PG_SITE` names; the same names in the environment win, and a key left out takes the default in the manifest; the test reads the same file): `PG_NODES`, `PG_MAJOR`, `PG_CLUSTER`, `PG_NETWORK` (the network `pg_hba` allows and the VIP's mask, default 10.10.1.0/24), `PG_VIP`, `PG_VRID`, `PG_SHARED_BUFFERS`, `PG_SECRET_PREFIX` (the secrets `<prefix>/postgres`, `/replicator`, `/vrrp`) and `ETCD_VERSION`; the test reads the same ones. Six `command`s, listed in `docs/commands-allowed.txt`. Not compiled or run where this was written; the PGDG package names (`postgresql16-server`, `postgresql16-contrib`, `patroni`, `patroni-etcd`), the path `/usr/bin/patroni` and the repository RPM address are from the PGDG documentation and were not confirmed on a node.
- `fileTemplate(..., secret = true)`: a template that holds a password or key is shown in the plan as `content (secret: not shown)` with no diff, as `secretFile` is. The Galera configuration (`mariadb_galera_cluster.scala`, `prod_mariadb_galera_cluster.scala`) uses it: its diff printed the old SST password in the `-` line after a rotation, when the old value was no longer a registered secret and so was not masked. A template without `secret` is unchanged. `ApplyCheck` has 2 new checks (the secret template shows neither password, a plain template still shows its diff). Not compiled or run where this was written.
- Agent 0.1.237 (Go): signs certificates with `clientAuth` (see the next entry). Version bumped so `deploy-agent` replaces older agents: `make -C agent-go deb && orphera deploy-agent --nodes kf0,kf1,kf2`. `test_kafka_tls.sh` now stops before switching to TLS when a certificate lacks the client usage, which is what an older agent leaves.
- Mutual TLS for the Kafka cluster. `x509Sign` (Scala) and the signing in the Go agent get a `clientAuth` option (default off): the certificate then carries the extended key usage `serverAuth` and `clientAuth`, so it is good for TLS clients as well as servers. A certificate signed without it is not current when `clientAuth` is asked (the `unless` script and the Go `checkSigned` look for the client usage) and is signed again; with the default nothing changes. The option is a new field `client_auth = 11` of `SignCertificateRequest` in `Protocol.proto` (an agent that does not know it ignores it, so a Go agent from before this change signs a servers-only certificate and the Kafka cluster then refuses to start with `ssl.client.auth=required`: update the agents first); the probe for `x509_signed` carries it as `client_auth`. `kafka_tls.scala` signs with `clientAuth = true`, and `kafka_cluster.scala` with `KAFKA_TLS=on` sets `ssl.client.auth=required`, and `/etc/kafka/client.properties` now also names the node's keystore, so brokers, peers and the Kafka tools on a node all present a certificate. `test_kafka_tls.sh` also checks that each certificate has both usages and that a client that trusts the CA but presents no certificate is refused (captured inside the check). To move an existing TLS cluster: `orphera cluster-playbook manifests/kafka_tls.scala` (signs the certificates again), then stop Kafka on all nodes and `KAFKA_TLS=on orphera apply manifests/kafka_cluster.scala`. `ApplyCheck` has 6 new checks on the real `openssl` scripts and `certs_test.go` two new tests. `Protocol.pb.go` was updated by a script (descriptor bytes, struct field and getter) because `protoc` was not available where this was written: `agent-go/gen.sh` should produce no difference. Not compiled or run where this was written.
- `utils/lab-shutdown.sh` and `utils/lab-startup.sh`: an ordered stop and start for the lab stacks (Slurm, Kafka, PostgreSQL and Lustre), in the style of the prod scripts (dry run by default, `--yes`, `--poweroff` / `--start-vms`, `--stacks slurm,kafka,lustre,postgres`, `--allow-jobs`; the names are in `utils/lab-site.sh` and can be set with `LAB_*`). Shutdown: no running Slurm jobs, slurmd, then slurmctld, slurmdbd and MariaDB; Kafka one node at a time (controlled shutdown); PostgreSQL (`LAB_POSTGRES_NODES`, default pg0-pg2: keepalived and haproxy, Patroni on the replicas and then on the leader so that no failover happens on the way down, a check that no postgres process is left, then etcd); every Lustre client mount; then the targets found by their label (OSTs, every MDT but MDT0000, MDT0000, the MGS); then optionally the VMs. Nothing is wiped. Startup is the reverse: the VMs (Lustre servers first), then `lustre_cluster_script.scala` for the clients that answer (the Ubuntu client through `lustre_client.scala`), Kafka (until the broker answers and nothing is under-replicated, in either protocol), PostgreSQL (etcd until it answers, Patroni until there is one leader and every replica streams with no lag, then haproxy and keepalived), and Slurm (the mount checked first; munge, MariaDB, slurmdbd, slurmctld, slurmd; a compute node Slurm marked down is resumed once, a drained one is left alone). Lustre is not stopped while Slurm runs on the nodes that use it. `make check-lab-power` (`utils/test-lab-power.sh`, 48 checks) runs them against stand-in `orphera`, `findmnt`, `blkid`, `umount`, `sinfo`, `curl`, `systemctl`, `pgrep` and the Kafka tools. Tab completion offers their options and, for `--stacks`, the stack names as a comma list. Not run on the lab yet.
- TLS for the Kafka cluster. `manifests/kafka_tls.scala` (a cluster playbook, as `keycloak_tls.scala` is) makes a lab CA on kf0, a key and a request on every node, signs the requests on kf0 with the host name, short name and `cluster_ip` as names, and puts the certificate, the CA, the chain and a PEM keystore (key and chain in one file, owned by `kafka`, mode 0600) in `/etc/kafka/tls`; a second run changes nothing. `kafka_cluster.scala` gets `KAFKA_TLS=on` (default off): one SSL listener on 9092 for clients and brokers, SSL on the controller listener 9093, no PLAINTEXT port, the keystore and trust store as PEM files, and `/etc/kafka/client.properties` (written in both modes) for the Kafka tools; with TLS on it checks that the files exist before starting the service. The servers authenticate to clients and to each other; clients and peers do not present certificates (`ssl.client.auth=none`), because the certificate kinds sign with the extended key usage `serverAuth` only and Java refuses such a certificate as a client certificate: this is encryption and server authentication, mutual TLS needs a `clientAuth` option on `x509Sign` in the Scala code and the Go agent. Switching a running cluster between PLAINTEXT and TLS is a short outage (stop the service on all nodes, apply with `KAFKA_TLS=on`), not a rolling restart, since a node with an SSL controller listener cannot reach peers that still speak PLAINTEXT. `kafka_rolling_restart.scala` and `test_kafka.sh` pass `/etc/kafka/client.properties` to the Kafka tools (so they work in both modes, `KAFKA_TLS=on test_kafka.sh` against a TLS cluster), and `manifests/test_kafka_tls.sh` moves the cluster from PLAINTEXT to TLS and checks the certificates, the keystore, that a second run changes nothing, that a PLAINTEXT client and a client that does not trust the CA are refused, and then runs `test_kafka.sh` against the TLS cluster. One `command` (the keystore), listed in `docs/commands-allowed.txt`. Not compiled or run where this was written.
- An Apache Kafka cluster as a second large stack to exercise Orphera: VMs `kf0`-`kf2` (10.10.1.50-52, Rocky 9, gs9, `config/kf*.yaml`, inventory vars `cluster_ip` and `kafka_id`, group `kafka`), `manifests/kafka_cluster.scala` (three combined broker and KRaft controller nodes, Kafka 4.4.0 from Apache with its sha512 checked, Java 17, the `kafka` user, `server.properties` with replication factor 3 and min.insync.replicas 2, the systemd unit, the storage formatted once with a cluster id made from the secret `kafka/cluster-id`, ports in firewalld), `manifests/kafka_rolling_restart.scala` (one node at a time, each waited for until no partition is under-replicated; a changed config or unit is deliberately not restarted by the apply, since three nodes restarting at once would lose the quorum) and `manifests/test_kafka.sh` (second apply unchanged, quorum, a 3-replica topic in sync, 1000 messages through, one node stopped and the cluster still takes writes, the node back in sync, a rolling restart). PLAINTEXT listeners; TLS is the next step. Three `command`s, listed in `docs/commands-allowed.txt`. Not compiled or run where this was written; the Kafka version and the Java package (`KAFKA_VERSION`, `KAFKA_JAVA`) are as of the Apache downloads page, and the Java requirement of 4.4 was not confirmed.
- `manifests/demo_slurm.sh`: a one-minute demo of the Slurm cluster and its shared Lustre file system. It shows `sinfo` and `lfs df`, runs a 12-task job array that estimates pi on the compute nodes and writes the results to `/mnt/lfs0`, gathers them on the controller (combined estimate, tasks per node), writes a 256 MB file striped over every OST from a job on lu1 and reads it back from lu3 with the same checksum (`lfs getstripe`), and ends with `sacct`. It cleans up unless run with `--keep`. Not run where this was written (its command strings were checked with a stand-in `orphera`).
- Shared storage for Slurm: the lu nodes are Lustre clients of lfs0. `slurm_cluster.scala` mounts it on every node at `/mnt/lfs0` (`lnetConfig`, `kernelModule`, `lustreMount`; `SLURM_SHARED=none` leaves it out), after `lustre_cluster_script.scala`, whose default `LUSTRE_CLIENTS` (and `lustre_teardown.scala`'s) now include lu0-lu3: that playbook installs the Rocky client packages and kernel on them as it does for tst50. `test_slurm.sh` checks the mount on all four nodes and that a file a job writes on lu1 is read by a job on lu2 and by the controller. The lu nodes (10.10.1.x) reach the Lustre servers (10.10.5.x) over routed IP: port 988/tcp must pass between the two networks in both directions. Not compiled or run where this was written.
- `manifests/slurm_cluster.scala` and `manifests/test_slurm.sh`: a Slurm cluster on Rocky 9 as an apply description. lu0 (inventory `slurm_role: controller`) runs MariaDB with the `slurm_acct_db` database and `slurm` user (`sqlDatabase`), `slurmdbd` and `slurmctld`; lu1-lu3 (`compute`) run `slurmd`. Every node gets EPEL and CRB, `munge` and `slurm` users with fixed ids (980, 981), the packages, the munge key (the SHA-256 of the secret `slurm/munge-key`, mode 0400) and `slurm.conf` and `cgroup.conf`; a changed config restarts only the daemon that reads it; ports 6817-6819/tcp are opened when firewalld is active (two `command`s, listed in `docs/commands-allowed.txt`). Secrets `slurm/db` and `slurm/munge-key` are made on first use. Environment: `SLURM_NODES`, `SLURM_CLUSTER`, `SLURM_CPUS`, `SLURM_MEMORY` (default 7000 MB offered per 8 GB VM). `test_slurm.sh` applies it, checks a second apply changes nothing, a munge credential from lu0 decodes on the compute nodes, the three nodes become idle, the cluster is registered in accounting, `srun -N3 hostname` runs on all three and `sacct` lists a completed job. Not compiled or run where this was written. No shared file system yet (Lustre or NFS is the next decision).
- Slurm cluster nodes `lu0` (controller) to `lu3` (compute), Rocky 9, 10.10.1.40-43 on the prod network (br-net101, hypervisor gs9): `config/lu0.yaml` to `config/lu3.yaml`, inventory entries with `cluster_ip` and `slurm_role`, groups `slurm` and `slurm-compute`, and the four in `all`. Build the VMs with `manifests/par-mk-new-and-empty.sh lu0 lu1 lu2 lu3`. The Slurm manifest follows.
- The Lustre playbooks use the typed kinds, and the last two shell commands in them are gone (`docs/commands-allowed.txt` lowered by two). `lustre_cluster_script.scala`: "LNet on tcp0" is `lnetConfig` + `kernelModule`, the format and the three mount stages are `lustreTarget` (MGT and MDT0, then the other MDTs, then the OSTs), the client mount is `lustreMount`; a new read-only stage "check the target disks" runs first and stops the run, before anything is formatted, when a disk holds anything other than its own target. `lustre_teardown.scala` and `lustre_client.scala` are now scripts (`orphera playbook`, not `orphera cluster-playbook`): the teardown uses `absentLustreMount` and the new `absentLustreTarget` (unmounted, then `wipefs -a`; a disk mounted elsewhere or not a block device is refused), the client's LNet and mount stages use `lnetConfig` and `lustreMount`. `lnetConfig` now opens 988/tcp in an active ufw too (the Ubuntu client script did), read with `ufw status`. The shell stages that remain (checks, packages, kernel, recovery wait, verify, the client build) are unchanged. `manifests/test_lustre.sh` and `test_lustre_client.sh` call `orphera playbook` and read the apply lines (`lustre_target[...] unchanged`, `lustre_mount[...] unchanged`) instead of the old script output. ApplyCheck: 6 new checks (ufw, the absent target). Not compiled or run here.
- Apply kind `lustreTarget(role, device, fsName, mgsNid, path)` (`lustre_target[...]`) and `manifests/lustre_targets.scala`, which applies it to the Lustre servers (tst43-tst48 by default; `LUSTRE_FSNAME`, `LUSTRE_MGS`, `LUSTRE_SERVERS`) from each node's `lustre_targets` inventory var, in the order MGT, MDTs, OSTs. It does what the "format" and "mount" stages of `lustre_cluster_script.scala` do with scripts, but reads the device first: a blank device is formatted with `mkfs.lustre` and mounted; a device that already has the target's label (`MGS`, `lfs0-OST0003`, or `lfs0:OST0003` before registration) is only mounted if it is not; a device with any other file system signature or Lustre label is **refused, naming the device and what it holds, and nothing is formatted**; a path mounted from another device or by another kind of file system is reported and left alone. Format and mount are one step (a 1800 s timeout); the kind has no typed read (the Go agent runs its observe script). `ApplyCheck` has 14 new checks against a node that answers with given facts (blank, formatted, pre-registration label, mounted, each refusal, the labels, validation) and one on the real observe script (a device that does not exist). The existing playbooks are unchanged. Not compiled or run here: needs `make fmt`, `make test`, `make check-manifests`, `make orpheracli`, then `orphera apply manifests/lustre_targets.scala --check`, which should say `lustre_target unchanged` for all ten targets while the lab file system is mounted.
- Two apply kinds for Lustre nodes, `lnetConfig(net, ip)` (`lnet[...]`) and `lustreMount(path, mgsNid, fsName, options)` / `absentLustreMount(path)` (`lustre_mount[...]`), and `manifests/lustre_net_mount.scala`, which uses them on the Lustre clients (tst49, tst50 by default: `LUSTRE_FSNAME`, `LUSTRE_MGS`, `LUSTRE_CLIENTS`). They do what the "LNet on tcp0" and client "mount" stages of `lustre_client.scala` and `lustre_cluster_script.scala` do with scripts, but read the node first and change only what differs. `lnet`: the node's interface is found from its `cluster_ip` (a run fails, naming the address, when no interface has it), then the options file `/etc/modprobe.d/lustre.conf`, the NID in the running LNet (`lctl list_nids`), `/etc/lnet.conf`, `lnet.service` and, when firewalld runs, port 988/tcp are each compared and only what differs is changed. `lustre_mount`: not mounted is mounted (`mkdir -p`, `mount -t lustre`); a mount whose root does not answer within 15 s is detached with `umount -l` and mounted again; a path mounted from another MGS or file system, or by a non-Lustre mount, is reported by name and left alone (not unmounted); not in `/etc/fstab`, as before. Neither kind has a typed read: the Go agent runs their observe script like a command's guard. `ApplyCheck` has 22 checks (20 against a node that answers with given facts, 2 on the real observe scripts) (a bare node, a node that has it all, each single difference alone, no interface, a dead mount, another source, another file system, the absent forms, validation). The existing playbooks are unchanged; the targets (`mkfs.lustre` and the server mounts) are the next step. The saved-file check reads what `lnetctl export` writes (the line `net type: tcp` and the interface by name; the address is not in the file), found when the first run on tst50 saved the file again on every run. Not compiled or run here: needs `make fmt`, `make test`, `make check-manifests`, then `orphera apply manifests/lustre_net_mount.scala --check --nodes tst50`, which should say `lnet unchanged` and `lustre_mount unchanged` on a node that is already built.
- `utils/prod-nova-heal.sh`: makes sure the Nova API of every control node answers database calls, and restarts `orphera-nova-api.service` on a node where one worker does not. The API runs in Apache with mod_wsgi; a worker that fails while it starts (the database cut at that moment, as when the haproxy playbook restarts haproxy on all three nodes at once) answers HTTP 500 to every call from then on, while `GET /` still answers 200 and the other worker is fine, so the earlier check ("nova-api answers on its port") passed and keypair and flavor calls failed at random. The helper `orphera-nova-api` (written by `prod_nova_cluster.scala`) has two new commands: `probe` (six calls each to the flavor and server lists, which need the database; fails naming the calls that did not answer 200) and `heal` (probe; on a failure restart the service, wait for it and probe again). The script runs `heal` on each control node in turn, retrying for about a minute when Keystone behind the VIP has no token for it yet, and skips a node without the helper. `utils/prod-build.sh` runs it after every apply of the haproxy manifest (new `apply_haproxy`, used by the galera, horizon, skyline, trove, octavia and magnum steps) and `utils/prod-startup.sh` runs it before its checks. `utils/test-prod-nova-heal.sh` (14 checks, in `make check-prod-build`) renders the helper out of the manifest and runs it against a stand-in `curl` and `systemctl` (healthy, a broken worker, a restart that does not help, no token), then the script against a stand-in `orphera`; `utils/test-prod-build.sh` (now 56 checks) asserts the check follows each of the six haproxy applies and that a failure stops the build, and `utils/test-prod-startup.sh` (now 20) that the startup dry run lists it. Not compiled (`make check-manifests`) or run on the real prod nodes: apply `prod_nova_cluster.scala` to install the new helper, then `utils/prod-nova-heal.sh`.
- `utils/prod-openrc.sh`: writes `~/.config/openstack/prod-openrc.sh` (mode 600) and the prod Keystone CA (`prod-keystone-ca.crt`, from the secret `prod/keystone/ca-crt`), so `source ~/.config/openstack/prod-openrc.sh` gives the `openstack` client admin access to the prod cloud (address from `config/prod-site.env`; the password is read from `prod/keystone/admin` when the file is sourced and is not in the file; `deactivate-openstack` undoes it). It checks the CA is a certificate, then issues a token to prove it works, and refuses with a message when the client's virtualenv, a secret or the token request is missing. Until now `openstack` on scala0 only worked for the lab (`admin-openrc.sh`); on prod the client had to be set up by hand. `utils/test-prod-openrc.sh` (15 checks, in `make check-prod-build`) runs it against a stand-in `orphera` and `openstack`. Not run against the real prod cloud yet.
- Magnum (Kubernetes as a service, Cluster API Helm driver `magnum-capi-helm`) on the prod cloud, as a new `magnum` step of `utils/prod-build.sh` (after `capi`, before `e2e`). New manifests: `prod_magnum_database.scala`, `prod_magnum_rabbitmq.scala` and `prod_magnum_cluster.scala` (`magnum_single_node.scala` made into three nodes: api and conductor on each control node; the registration with the `magnum` trustee domain, database sync, flavor `orphera.k8s`, key pair, node image, template `orphera-k8s` and a test cluster on prod0 only, the other nodes waiting for the sync). haproxy has a `magnum_api` listener on the VIP's port 9511 (`PROD_PORT_MAGNUM`). `utils/prod-capi-kubeconfig.sh` (12 checks in `utils/test-prod-capi-kubeconfig.sh`) stores prod5's kubeconfig as `prod/capi/kubeconfig`; the build makes the secrets `prod/magnum/{db,service,rabbit,domain-admin}`. Startup and shutdown handle the Magnum units; `docs/PROD-CLOUD.md` has a section. Not compiled or run here: needs `make fmt`, `make test`, `make check-manifests`, then `utils/prod-build.sh --yes --only magnum`.
- `manifests/prod_galera_rotate_sst.scala` (an `orphera apply` description): rotates `prod/galera/sst` on the running prod cluster. `prod_mariadb_galera_cluster.scala` creates `sst_user` `IF NOT EXISTS` and writes the password into `60-galera.cnf`, so a new value in the store changed neither the account nor a running server. This sets the account's password on prod0 (replicated), rewrites only the `wsrep_sst_auth` line on each node, and sets the running `wsrep_sst_auth` (a stamp file holds the password's hash, as the server shows the value masked), with no MariaDB restart. Run on prod 2026-12-06: it compiled, the check before the rotation showed only the runtime step to run, the rotation changed all three nodes (MariaDB accepted `SET GLOBAL wsrep_sst_auth`, so no restart), a second run changed nothing and the cluster stayed at 3 nodes. Then a full state transfer was forced on prod2 (`grastate.dat` removed, donor prod1): the donor logged in as `sst_user` with the new password, `mariabackup SST completed` on both sides, all three nodes were Synced with cluster size 3 and prod0 and prod2 held the same 887 tables. `docs/PROD-CLOUD.md` has a section on rotating the two Galera secrets (the clustercheck rotation was done on prod 2026-12-06).
- Tab completion: `--retries` and `--retry-delay` are offered for the commands that take them (install, remove, autoremove, dist-upgrade, copy, write-file, network-apply, reboot, run) and complete to nothing instead of file names; `apply` offers `--exclude-nodes`; `copy --<TAB>` offers its options (it offered only file names before the first path was typed). `utils/test-completion.sh` also checks that every `--option` in the CLI's help text appears in the completion file, so a new option cannot be forgotten (this is how the missing ones were found).
- `manifests/demo_slurm.sh`: the stripe count is printed once. `lfs getstripe -c` can print an empty line after the number, and each line got the "stripe count: " prefix; now only the line that is a number is kept. Not run on the lab.
- FreeIPA on Rocky 9 as a fourth large stack: VMs `ipa0` and `ipa1` (10.10.1.64 and .65, gs9, `config/ipa*.yaml`, inventory var `cluster_ip`, group `ipa`), `manifests/ipa_server.scala` (the host name, a check that DNS has the forward and reverse records, `ipa-server` with the CA, firewalld services, `ipa-server-install --unattended`, the `ipa` service), `manifests/ipa_replica.scala` (the same, then `ipa-client-install` and `ipa-replica-install --setup-ca`), `manifests/ipa_client.scala` (the Rocky nodes in `IPA_CLIENTS` and the Ubuntu nodes in `IPA_UBUNTU_CLIENTS`, enrolled with every server named so that SSSD can move to the replica; default kf0 and tst49; a node counts as enrolled only when it is in the realm and the KDC accepts its host key, and a node enrolled to an earlier install of the servers is unenrolled and enrolled again, as is the replica before its install; the Ubuntu package is installed after `apt-get update`) and `manifests/test_ipa.sh` (a second apply changes nothing, `ipactl` and `ipa ping`, `ipa server-find` lists both servers, a user made on the server appears on the replica, every client resolves it and a login makes the home directory, the same with the server's `ipa` stopped, then clean-up). DNS is the lab's own, not FreeIPA's. Settings in `config/ipa-site.env` (the file `IPA_SITE` names; the same names in the environment win): `IPA_SERVER`, `IPA_REPLICAS`, `IPA_CLIENTS`, `IPA_UBUNTU_CLIENTS`, `IPA_DOMAIN` (ljalbinson.com), `IPA_REALM` (LJALBINSON.COM) and `IPA_SECRET_PREFIX` (the secrets `ipa/admin` and `ipa/dirsrv`, made on first use; the installers take them on the command line). Eleven `command`s, listed in `docs/commands-allowed.txt`. Run on the lab on 2026-12-11 (ipa0, ipa1, kf0, tst49): `test_ipa.sh` passed all 24 checks; the first install of server and replica takes about 40 minutes. The VMs `ipa2` and `ipa3` (10.10.1.66 and .67, `config/ipa2.yaml`, `ipa3.yaml`) are clients, and `config/ipa-site.env` lists `kf0 kf1 ipa2 ipa3` and `tst49` as clients (the manifest defaults are kf0 and tst49).
- OpenBao as a fourth lab stack: VMs `bao0`-`bao2` (10.10.1.70-72, Rocky 9, gs9, `config/bao*.yaml`, inventory var `cluster_ip`, group `openbao`; also FreeIPA clients, in `IPA_CLIENTS` of `config/ipa-site.env`), `manifests/bao_cluster.scala` (the upstream RPM at the pinned `BAO_VERSION`, downloaded and checked against `BAO_RPM_SHA256`, which is required; a certificate for each node from the FreeIPA CA through certmonger (`ipa-getcert`, renewed by certmonger, the service reloaded after a renewal); raft storage with `retry_join` to all three nodes; listener on 8200 and 8201 with TLS; firewalld; the service), `manifests/bao_init.scala` (once, on `BAO_FIRST`: `bao operator init`, its output kept as the secrets `bao/unseal-1`... and `bao/root-token` with `command(..., secrets = ...)`, never printed; refused when those secrets exist) and `manifests/bao_unseal.scala` (every sealed node is unsealed with `BAO_KEY_THRESHOLD` stored keys, waiting for a node that has not joined yet; run again after a node restarts; the keys are read with the new `Secrets.lookup`, which makes nothing, so the description is refused with a message when they are not stored), `manifests/test_bao.sh` (a second apply changes nothing, the keys are stored, every node initialised and unsealed, one leader and three voters, each certificate signed by the FreeIPA CA and tracked, a secret written through one node and read through the others, a failover with the leader stopped, the old leader coming back sealed and unsealed by `bao_unseal.scala`, `bao_init.scala` not run again). Settings in `config/bao-site.env` (`BAO_NODES`, `BAO_FIRST`, `BAO_VERSION`, `BAO_RPM_URL`, `BAO_RPM_SHA256`, `BAO_DOMAIN`, `BAO_KEY_SHARES`, `BAO_KEY_THRESHOLD`, `BAO_SECRET_PREFIX`). Five `command`s, listed in `docs/commands-allowed.txt`. `Secrets.lookup(name)` returns a stored secret without making one (`SecretsCheck` has a new check). `test_bao.sh` passed 34 checks on the lab on 2026-12-12 (OpenBao 2.7.3). Found while testing: the RPM is named `openbao_<version>_linux_amd64.rpm`; certmonger could not write the key in `/etc/openbao` (SELinux, status `NEED_KEY_GEN_PERMS`), so the certificate and key are in `/etc/pki/openbao`; a node that joins the cluster while the keys arrive can still be sealed, so `bao_unseal.scala` sends the keys again until the node reports unsealed. The unseal keys are in the command line of `bao operator unseal` on the node for a moment.

### Changed
- `make check-manifests` compiles all the manifests in one JVM. `utils/check-manifests.sh` started a new JVM and Scala compiler for each of the 244 manifests (4 min 51 s on scala0, 34 min of CPU, about 8.5 s of CPU each, mostly start-up); it now calls `orphera.scripting.CheckManifests` (new, in the scripting jar) once, which still gives each manifest a compiler run of its own with its own output directory, as `orphera apply` does, but loads the compiler and the orchestrator classpath once and lets the JIT warm up. `CHECK_MANIFESTS_JOBS` is now the number of compiler threads (default: the number of processors), `CHECK_MANIFESTS_JAVA_OPTS` passes JVM options (such as `-Xmx4g` if several compiles at once run short of heap). Output and exit codes are as before, plus exit 2 with the checker's output when it does not finish (such as a scripting jar older than the script). `utils/test-check-manifests.sh` has 9 new checks on the stand-in and, when the assembled jars are there, 6 with the real compiler (a manifest that compiles and one with a type error). On scala0 the check of 241 manifests now takes 20 s (2 min 19 s of CPU), and `make check-manifests-test` passes with the real compiler.
- `utils/prod-shutdown.sh` and `utils/prod-startup.sh` handle the Cluster API management cluster prod5 (`PROD_CAPI_NODE`; neither script mentions it when the site file has none). Shutdown: after Magnum, k3s on prod5 is stopped with `k3s-killall.sh` (so its SQLite state is closed cleanly), and `--poweroff` powers prod5 off first; a prod5 that does not answer is skipped. Startup: `--start-vms` starts prod5 with the other VMs, and a new stage after the compute nodes starts k3s if it is not running and waits for the node to be Ready and every deployment Available, then checks port 6443 from the first control node (a prod5 that does not answer is skipped with a note). `utils/test-prod-startup.sh` now has 19 checks (in `make check-prod-build`): the startup script against a stand-in `systemctl` and `k3s` (healthy, node not Ready, deployments not Available, no k3s, k3s stopped and started, k3s that does not start), both dry runs, a site file without prod5, and `prod-shutdown.sh --yes --poweroff` against a stand-in `orphera` (prod5 answering, not answering, the power-off order). Not run on the real nodes: try `utils/prod-startup.sh` and `utils/prod-shutdown.sh` as dry runs, then a real shutdown and startup.
- `docs/PROD-CLOUD.md`: the shutdown and the startup after it ran clean on the real prod nodes (2026-12-06), and the secondaries and the old `prod` A record for `prod.ljalbinson.com` are done; what is left on your side is Horizon and Skyline.
- `utils/prod-startup.sh`: a new stage waits (up to 15 minutes) for the lab Ceph cluster, which holds the prod volumes and images, before it starts Galera and the services: every monitor in `PROD_CEPH_MONS` in quorum and every placement group active. `--start-vms` now starts the Ceph VMs too, before the prod VMs. Without it, the script stops at once and names the Ceph nodes when the Ceph admin node does not answer. A cold start with the lab Ceph still off left Glance restarting every 5 minutes (`RADOS timed out`) and made Nova and Cinder answer in 7-10 s. `utils/test-prod-startup.sh` (6 checks, in `make check-prod-build`) runs the Ceph check against a stand-in `cephadm` for a healthy cluster, a monitor outside the quorum, a peering placement group, degraded but active groups and no answer. Not yet run on the real nodes: `utils/prod-startup.sh` (the dry run) shows the new stage.
- `utils/prod-build.sh`: the dry run now runs `orphera apply <manifest> --check` for each manifest it would apply, so it shows what each would change (the cluster playbooks say `would ...`, as `apply --check` no longer changes them). A check that fails, as it does when its nodes are not built yet, is reported and the dry run goes on. `utils/test-prod-build.sh` (now 38 checks) covers the check call, its output and a failing check; run here with a stand-in `orphera`. Not yet run against the real prod nodes: try `utils/prod-build.sh --only galera` first, and read the output, before `--yes`.

### Fixed
- `utils/prod-cloud-test.sh`: the volume step handles the volume by its ID, and the cleanup deletes every volume named `orphera-e2e`. It used `volume show orphera-e2e` (by name): on prod the step timed out twice after Cinder had logged the volume as created within a second, and a second volume of that name, left by an aborted run, would make that call fail for ever. A timeout now prints the volume's status and the volumes carrying the name. Not run against the real prod cloud yet.
- `orphera-trove-db` (prod): deleting an instance that Trove still shows as building (HTTP 422, which is where a create ends up when the node restarted under it) now clears the task with the management action `reset-task-status` and deletes it, instead of waiting 15 minutes and giving up. Every Trove call now waits up to 300 s instead of 60 s, a timed-out call no longer ends the helper with a traceback, and a refused delete prints its HTTP status. Run on prod: `instance-cleanup` removed the instance left stuck by a restart, and `instance-test` then passed (a MySQL 8.0.29 guest reached ACTIVE and HEALTHY, its container reported the version, and the instance was deleted).
- `prod_trove_cluster.scala`: prod1 and prod2 waited for prod0's database sync by looking for the `datastores` table, which exists after the first migration step, so they started their Trove services while prod0 was still migrating (found by the first real build, in which `trove-manage db_sync` also lost its MySQL connection, a separate problem still being looked into). prod0 now writes the table `orphera_trove_synced` with the sync's stamp once `db_sync` has succeeded, and the others (and prod0's own check of whether the sync is current) wait for that row. The sync itself now connects to prod0's own MariaDB instead of the VIP: in the first build, prod0's Galera health check answered 503 for 9 s during an ALTER TABLE, and haproxy closed all 149 sessions of the write backend on prod0, which cut the sync (error 2013) and the connections of every other service there; why the health check failed is not yet known. Not compiled or run here.
- `orphera apply --check` of a description whose `fileCopy` reads a file that an earlier step it needs would make (found by the Trove dry run on prod: the CA fetched by `serverCa` is not on a node yet, so the three `ca.crt` copies were reported `FAILED`, their services and everything after skipped, and the whole apply failed): such a copy is now reported `would change`. A copy with no changing step before it still fails in a check, as before. Checks: two in `ApplyCheck`. Not compiled or run here.
- `orphera apply --check` of a playbook with an `apply` task (found by the first dry run on prod: `write-keepalived-prod0` failed with "prod0 has no default route to name an interface from"): the reads Apply makes through the executor (a file's content, `{{default_interface}}`, the node when the agent has no ObserveNode) were reported as `would run` and read nothing. They now run, with `check` off for those calls only (Apply itself still makes no change in a check). A check run no longer shows an `sh -c` script, only `would run a script of N line(s)`, since a script can hold a password (the Galera script's SST user's did, and a health check's clustercheck password was in the first line). Checks: `checkReadsChecks` in `TaskExecutorCheck`. Not compiled or run here.
- `orphera apply <file> --check` is now a dry run for playbooks and cluster playbooks written as `.scala` files (`OrpheraPlaybook`, `OrpheraClusterPlaybook`). It used to be one only for an `OrpheraApply` description: a cluster playbook ignored `ORPHERA_CHECK` and ran for real (it rewrote haproxy.cfg and restarted haproxy on three nodes). Now a task that would change a node (install, remove, copy, write_file, distribute_file, run_command, network_apply, reboot, dist-upgrade) prints `[node] task: would ...` and does nothing; `set_fact`, `debug` and `dump_facts` still run, since they touch no node (a `run_command` with `register` sets that fact to empty, and says so); an `apply` task is observed and compared only; a stage's health check is not waited for; and no checkpoint or run log is written, so a check cannot spoil a later `--resume`. The facts are still gathered from the nodes (a read). A script written with `OrpheraScript` (steps chosen by results) is not covered: it decides by running. `TaskExecutor.Env` has a new `check` field; check `checkModeChecks` in `TaskExecutorCheck` runs every task kind on `.invalid` nodes, so one that called an agent would fail. Not compiled or run here (no Maven access): needs `make fmt`, `make test`; then, on a test cluster, `orphera apply <a cluster playbook>.scala --check`. `docs/PROD-CLOUD.md` and `utils/prod-build.sh` still keep the prod dry run read-only until that has been tried.

### Added
- The Cluster API management cluster on prod, as a new `capi` step of `utils/prod-build.sh` (after `octavia`, before `e2e`): the VM prod5 on gs9 (10.10.1.25, `config/prod5.yaml`, `PROD_CAPI_NODE` in `config/prod-site.env`, `inventory.yaml`; the `vms` step makes it too) and `prod_capi_management_cluster.scala`, `capi_management_cluster.scala` with the node and its address from the site file: a single-node k3s with Cluster API, CAPO, cert-manager, the addon provider and the janitor. `utils/prod-site.sh` sets `PROD_CAPI`, and `utils/prod-site-check.sh` checks prod5 like the other nodes. Magnum on prod is the next stage; shutdown and startup do not touch prod5 yet.
- Octavia (load balancers, Amphora provider) on the prod cloud, as a new `octavia` step of `utils/prod-build.sh` (after `trove`, before `e2e`). New manifests: `prod_octavia_database.scala`, `prod_octavia_rabbitmq.scala` and `prod_octavia_cluster.scala`, which is `octavia_single_node.scala` made into three nodes: the API, worker, health manager and housekeeping on prod0, prod1 and prod2, one health-manager port per node on `lb-mgmt-net` with a fixed address (`PROD_OCTAVIA_HM_NODES`, `PROD_OCTAVIA_NET_CIDR` and the pool in `config/prod-site.env`), every node's `controller_ip_port_list` naming all three, the registration, network, groups, flavor, amphora image, database sync and load balancer test on prod0 only, and the other nodes waiting for the sync. `utils/prod-octavia-secrets.sh` makes the two certificate authorities and the controller certificate once and puts them in the secret store, so that all nodes share them (the lab made them on the node). `prod_mariadb_haproxy_keepalived.scala` has a `listen octavia_api` on the VIP's port 9876 (`PROD_PORT_OCTAVIA`). `utils/prod-startup.sh` and `utils/prod-shutdown.sh` start and stop the Octavia units; `docs/PROD-CLOUD.md` has a section on it.
- `prod_mariadb_haproxy_keepalived.scala`: haproxy's global `maxconn` is 8192 (was 256). With all the OpenStack services on the prod VIP, 256 was reached: the listen queue of the VIP's port 5000 filled and every call through the VIP hung.
- `prod_mariadb_galera_cluster.scala`: `max_connections=2000` in `60-galera.cnf` (the default of 151 was exceeded on the node that takes the writes, and Nova answered HTTP 500 "Too many connections"). A running node takes it at once with `SET GLOBAL max_connections=2000`.
- `orphera-trove-api timings` (the helper of `prod_trove_cluster.scala`): the time of a token request and of one call to each service in the Keystone catalog (compute, network, volumev3, image, placement, dns, database), to find which service is slow when Trove's API answers slowly (the first real instance test saw a 63 s create and a 288 s delete). Run on prod: it showed Glance failing and the other services slow while the lab Ceph cluster was off.
- Trove (database as a service) on the prod cloud, as a new `trove` step of `utils/prod-build.sh` (after `skyline`, before `e2e`). New manifests: `prod_trove_database.scala` (database and user on Galera), `prod_trove_rabbitmq.scala` (the `trove` vhost and user on the prod RabbitMQ), `prod_trove_cluster.scala` (trove-api on each control node's address, port 8779, with taskmanager and conductor; the database sync, the registration in Keystone and the guest security group and key pair run on prod0 only and the other nodes wait for them), `prod_trove_guest_image.scala` (the same guest image the test cloud builds on tst21, uploaded to the prod Glance with the flavor `orphera.trove`) and `prod_trove_datastore.scala` (the mysql datastore, with the helper `orphera-trove-db instance-test` for a real database instance). haproxy has a `trove_api` listener on the VIP's port 8779 (`PROD_PORT_TROVE` in `config/prod-site.env`); `prod-startup.sh` and `prod-shutdown.sh` start and stop the three units; the build makes the secrets `prod/trove/db`, `prod/trove/service` and `prod/trove/rabbit`. The guests use their own RabbitMQ vhost and user rather than the `openstack` user of the `/` vhost, since a guest is a tenant's server and holds its bus credentials; both sides use quorum queues. The `docs/commands-allowed.txt` entries for these files, and for `check_demo.scala` (which `make check-commands` already lacked on `main`), are added. Assumptions to check: the provider network routes to the control nodes' addresses (RabbitMQ on port 5672) and to the Internet (Docker Hub, for the guests' MySQL image), and tst21 reaches the prod VIP. Not compiled or run here: needs `make fmt`, `make test`, `utils/prod-build.sh --only trove` as a dry run (read what `apply --check` says), then `--yes --only trove`, then `orphera run /usr/local/sbin/orphera-trove-db instance-test --nodes prod0` for a real database instance.
- Tab completion: the verbs `validate-schemas`, `db` (`load` and `export`, each with its options and file or directory arguments, `--from` offering `mariadb://`), `slim-catalogue` and `zfs-backup-sets` (`--pool` offers the pools `zfs list` shows; `utils/zfs-backup-sets.py` completes the same options) are completed, as are `nodes --protected` and `--unprotected`, and the scripts `utils/prod-build.sh` (`--from` and `--only` offer the steps read from the script, so a new step needs no change here), `prod-startup.sh` (`--bootstrap` offers the control nodes of `config/prod-site.env`, read as text and never run), `prod-shutdown.sh`, `prod-cloud-test.sh`, `sync-never-reboot.sh` and `fping-nodes.sh`. New `utils/test-completion.sh` (in `make check-shell-tools`, so in CI; 44 checks) runs the completion functions on command lines with stand-ins for the bash-completion helpers, so it needs neither that package nor `orphera`, ZFS or a lab, and fails if a verb of the CLI's help text is not completed. Bash only; the existing completion already covered node names, group names, secret names and playbook paths. Run here; not yet tried at a prompt: open a new shell after `make orpheracli` and try `orphera db <TAB>`, `utils/prod-build.sh --from <TAB>`.
- Post-quantum key exchange for the agent link, stage 2 (orchestrator): the first stage's log line on tst3 showed the orchestrator offering only classical groups (`X25519 CurveP256 CurveP384 CurveP521`): the `grpc-netty-shaded` 1.62.2 that the sbt plugin brings has a BoringSSL from early 2024 without ML-KEM. `build.sbt` now pins every gRPC library (`grpc-api`, `-context`, `-core`, `-netty-shaded`, `-protobuf`, `-protobuf-lite`, `-stub`, `-util`) to 1.83.0, the first release documented to offer the hybrid group X25519MLKEM768 in `grpc-netty-shaded`, which the Go 1.24 agent accepts. `NodeClient.clientContextBuilder` is the TLS starting point of every agent connection, and the new check program `TlsGroupsCheck` (in `make test`) makes the client's ClientHello in memory and reads its supported groups: it must offer X25519MLKEM768 before x25519, must use the native BoringSSL and not the JDK's TLS, and its parser is checked on hellos built byte by byte; nothing is connected. Affects the Scala agent too (same libraries). Not compiled or run here (no Maven access): needs `make fmt`, `make test`, then `orphera version --nodes tst3` and `sudo journalctl -u orphera-agent | grep 'tls:'` on tst3, which should now say `offers X25519MLKEM768: the key exchange is post-quantum hybrid`. If sbt cannot resolve 1.83.0, or `TlsGroupsCheck` fails with the list of groups offered, paste it: the version is the thing to change in `build.sbt`.
- Post-quantum key exchange for the agent link, stage 1 (Go agent 0.1.236): `agent-go/go.mod` now says `go 1.24`, so the agent (built by the release workflow from that file) offers and accepts the hybrid key exchange X25519MLKEM768 by default; with `go 1.22` it used plain x25519 (checked here: a server built each way, the group it chose read from its ServerHello). Needs Go 1.24 to build the agent (`agent-go/README.md`, README). The agent also logs, once and again only when it changes, whether the connecting client offers X25519MLKEM768 (`tls: <addr> offers X25519MLKEM768: the key exchange is post-quantum hybrid`, or `... does not offer ... : the key exchange is classical`), which shows whether the orchestrator's TLS library (the BoringSSL in `grpc-netty-shaded`) takes part; the handshake itself is unchanged. Test: `TestKeyExchangeNote`. Certificates stay RSA (signatures only matter during a live handshake) and the age secret store is unchanged. Not run here (the Go modules cannot be fetched in my sandbox); the logging function and its test were run on their own with the standard library only. Needs `make -C agent-go check` and, after the agent is deployed to a node, `journalctl -u orphera-agent` after one `orphera` call to that node. If it says classical, the fix is a newer `grpc-netty-shaded`.
- `utils/zfs-backup-sets.py` is back, beside `orphera zfs-backup-sets`, for machines such as router0 that do not have the `orphera` CLI. It is the unchanged script from before the port; the Scala tool has the same options and output. It will be removed again once router0 has the CLI.
- Python purge, stage 4 (the last: only `ilo.py`, `os10.py` and their tests remain, as agreed): `utils/zfs-backup-sets.py` is `orphera zfs-backup-sets [--pool P] [--keep N] [--live-root DATASET] [-v] [--delete [--yes]] [--input FILE]` (`ZfsBackupSets.scala`), with the same listing, the same `--delete` rules (exactly the sets marked OLDER, a dry run with `zfs destroy -r -n -v` unless `--yes`, the newest set of each host in any pool never deleted, names checked against `<pool>/kvm/<date>/<host>`, empty date datasets removed, exit 1 if a destroy failed) and the same exit codes. `zfs` is reached through a small trait so the check can stand in for it. The check program `ZfsBackupSetsCheck` (in `make test`) holds the output the Python script gave on the same data (a pasted `zfs list` with prompts, header and snapshots; `--delete` as a dry run, with `--yes`, with `--keep 1`, and with one destroy failing, using a stand-in `zfs`), so every line is compared with what the old script printed. Differences: `--flag=value` and `--help` work, abbreviated options (`--del`) do not, the usage text is shorter, and a size such as `1.2.3G` counts as 0 where the script stopped with an error. The tool must now run where `orphera` is installed (router0 had only the script in `/usr/local/sbin`). Not compiled or run here; needs `make fmt`, `make test`, then on router0 `orphera zfs-backup-sets` (the listing is the same as the script's) before `--delete` is trusted.
- Python purge, stage 3 (only `ilo.py`, `os10.py` and their tests remain): the MariaDB tools are Scala. `orphera db load [--replace] [config-file...]` writes the inventory and configs as SQL on standard output (`DbLoad.scala`; checks the files first with `validate-schemas` and writes nothing on an error; one transaction; a JSON column is ASCII-only), and `orphera db export --from mariadb://<user>@<host>[:<port>]/<database> [--out DIR [--force]] [--compare]` reads the tables over the verified TLS connection `-I mariadb://...` already uses (`MariaDbSource.allRows`, `DbExport.scala`, `DbTool.scala`) and writes them as files and/or prints one line per difference from the files. They replace `utils/yaml-to-sql.py` and `utils/sql-to-yaml.py`, and the `mariadb` command-line client with a password in its environment is no longer needed to read the database. `utils/test-sql-roundtrip.py` (SQLite) is replaced by the check program `DbRoundTripCheck` (in `make test`; `make check-roundtrip` runs it alone): files to `INSERT` statements to rows to documents to files, for the real inventory and configs and a fixture with the cases they lack, the exported files through `validate-schemas`, five kinds of changed or missing row, `pdisks`, and the SQL text; it also checks the readers' column lists against `001-tables.sql`. `utils/validate-schemas.py` is deleted, as its last users are gone; the CLI packages no longer recommend `python3-yaml` or `python3-jsonschema`. Differences: the export's YAML is written by the Scala YAML printer (same data, possibly different quoting and line folding than PyYAML), the differences from `--compare` print values as before (`'x'`, `[1, 2]`), and the SQL text is not run by any test (no database server): load a copy into a scratch database first (`orphera db load --replace | mariadb orphera_scratch`) before relying on it. Not compiled or run here: needs `make fmt`, `make test`, then on scala0 `orphera db export --from mariadb://orphera_ro@<host>/orphera --compare` against the real database, which should say the database equals the files.
- Python purge, stage 2 (`ilo.py`, `os10.py` and their tests stay): `utils/spdx.py`, `utils/count-lines.py`, `utils/sync-never-reboot.py` and `manifests/slim_catalogue.py` are gone. `utils/spdx.sh` (same options `--check`, `--dry-run`, `--apply [ID]`, same exempt list; also knows `.go`) and `utils/count-lines.sh` (same table; Python docstrings now count as code lines) are shell; `orphera nodes --protected` and `--unprotected` print the nodes the never-reboot rule protects or not (the rule `orphera reboot` uses), and `utils/sync-never-reboot.sh` builds on them (same options `--apply`, `--prune`, `-I`); `orphera slim-catalogue <dump.json> <out.json>` (`conf/SlimCatalogue.scala`) does what `slim_catalogue.py` did (two-space indent, sorted keys; non-ASCII text is written as is, where Python wrote `\uXXXX`). Tests: `utils/test-spdx.sh` and `utils/test-sync-never-reboot.sh` (`make check-shell-tools`, also a CI step), the check program `SlimCatalogueCheck` and two checks in `InventoryCheck`, both in `make test`. Fixes found on the way: `agent-go/internal/agent/certs_test.go` had no SPDX header (the check would have failed in CI) and now has one; `utils/prod-build.sh` had an error message that `utils/test-shell-sources.sh` took for a fixed path, reworded. Not compiled or run here for the Scala parts; the shell tools and their tests were run.
- `orphera validate-schemas [--schemas DIR] [config-file...]`: the Scala port of `utils/validate-schemas.py` (stage 1 of removing Python from the repository; `ilo.py` and `os10.py` stay). It checks the inventory and the config files against `schemas/`, then the rules a schema cannot state, with the same checks and messages as before (unique node and group names, group members, `cluster_ip`, hypervisors, `nic0` addresses, cidr/netmask/gateway, DNS nodes). New `JsonSchema.scala` (a checker for the JSON Schema keywords the four schemas use; a schema with a keyword, format or `$ref` it does not know is refused, so nothing is skipped silently), `ValidateSchemas.scala`, and the check program `SchemaCheck` (small schemas, the whole command on files made with one fault each, and the repository's own inventory and configs), added to `make test`; `make check-schemas` now runs it, with no Python modules needed. Differences from the Python version: `hostname` formats are checked (Python did so only when `fqdn` was installed); an empty config file and a missing config directory are errors (Python skipped the first silently and checked zero files for the second). `utils/validate-schemas.py` stays until `yaml-to-sql.py`, `sql-to-yaml.py` and `test-sql-roundtrip.py`, which import it, are ported (stage 3). Not compiled or run here: needs `make test`, `make check-schemas` (expect 0 errors, 0 warnings on the real files) and `make fmt` if the format check complains.
- `docs/PROD-CLOUD.md`: the prod cloud on one page: the site file and its readers, `prod-site-check.sh`, `prod-build.sh` (steps, dry run, resume), how to reach Horizon and Skyline, the shutdown order, and the cold-start procedure (VMs, Galera bootstrap from the `safe_to_bootstrap: 1` node or `--bootstrap`, then haproxy/keepalived, messaging, OpenStack services, Horizon and Skyline, compute, checks) with the known trouble spots (RabbitMQ `force_boot`, a Galera cluster with no safe node). Notes that `orphera apply --check` is not a dry run for cluster playbooks. Documentation only; the startup and shutdown order was written from the scripts and has not been run end to end.
- Skyline on the prod cloud: `manifests/prod_skyline_database.scala` (database and user on Galera, utf8) and `manifests/prod_skyline_cluster.scala`, the console on prod0-prod2 (the 99cloud/skyline image under podman, nginx with TLS on each node's address through the image's `LISTEN_ADDRESS`, port 9999, the same certificate as the Keystone nodes). The migrations and the registration of the `skyline` user in Keystone run on prod0 only; the other nodes wait until that user can get a token. Sessions are cookies signed with a key all nodes share (`prod/skyline/secret-key`); no Prometheus and no single sign-on. haproxy passes the VIP's port 9999 through (`listen skyline`). `PROD_PORT_SKYLINE=9999` in `config/prod-site.env`; `prod-build.sh` has a `skyline` step (and makes `prod/skyline/{db,service,secret-key}`); `prod-startup.sh` and `prod-shutdown.sh` start and stop `orphera-skyline`. Not compiled or run here; the image's behaviour with `LISTEN_ADDRESS` and `SSL_CERTFILE` is from its documentation.
- Horizon on the prod cloud: `manifests/prod_horizon_cluster.scala`, the dashboard on prod0-prod2 (Kolla image under podman, Apache and mod_wsgi with TLS on each node's address, port 443). The certificate is the one the Keystone nodes use (names the VIP, its DNS name and every node); sessions are in the three memcached servers, so a node can fail without signing users out; no single sign-on (prod has no Keycloak). haproxy passes the VIP's port 443 through (`listen horizon` in `prod_mariadb_haproxy_keepalived.scala`). `PROD_PORT_HORIZON=443` in `config/prod-site.env`; `prod-build.sh` has a `horizon` step (and makes `prod/horizon/secret-key`); `prod-startup.sh` and `prod-shutdown.sh` start and stop `orphera-horizon`. The apply stops with a message when the image has no `pymemcache`. Not compiled or run here.
- `utils/prod-build.sh`: builds the prod OpenStack cloud from nothing, from `config/prod-site.env`. Steps: `vms` (creates only the VMs whose agent does not answer, with `manifests/mk-new-and-empty.sh`; a VM that exists but does not answer is never replaced), `secrets` (every secret the prod manifests read that does not exist yet: random passwords, the Keystone CA and keys, the Designate secrets, the two cephx keys made in the shell), `ceph`, `galera` (with haproxy and keepalived), `messaging`, `keystone`, `placement`, `glance`, `cinder`, `designate`, `neutron`, `nova`, `compute`, `e2e` (`utils/prod-cloud-test.sh`). Each step is checked before the next (cluster size, the API ports on every node and on the VIP, the zone on every BIND9, the compute report). Without options it is a dry run that only reads (which VMs answer, which secrets exist) and prints what each step would do; `--yes` builds, `--from STEP` resumes, `--only STEP` runs one, `--list` shows the plan. It stops at the first failure and prints the resume command; it only applies, never tears down, so it can be run again on a built cloud. Not run on the lab: tested with a stand-in `orphera` by `utils/test-prod-build.sh` (`make check-prod-build`, 32 checks). Note: `orphera apply --check` on a cluster playbook changed the nodes in a real run, so the dry run does not use it.
- One place for the prod cloud's names and addresses: `config/prod-site.env` (VIP and its DNS name and prefix, control and compute nodes with their addresses, the one-writer node, provider NIC/bridge/physnet/network/CIDR/gateway/pool, DNS servers and zone secondaries, Kolla registry and cache, every service port, Ceph pools/users/monitors, the RBD secret UUID). The orchestrator has a generic reader for such files, `SiteFile` (format, typed getters; it knows nothing of OpenStack), and each prod manifest (`manifests/prod_*.scala`) holds a small private `ProdSite` object that names the keys it needs (a missing file or key stops the run naming both), the scripts `utils/prod-shutdown.sh`, `prod-startup.sh`, `prod-cloud-test.sh` and `prod-keystone-secrets.sh` source it through `utils/prod-site.sh`, and no manifest has a node name, address or port of the prod cloud left in code. The control-node count is no longer fixed at three: haproxy listeners, keepalived priorities (first node MASTER 101, then 100, 99, ...), stages and the Galera health check follow the list. The `DESIGNATE_TRANSFER_TO` and `NEUTRON_DNS_SERVERS` environment overrides are gone (edit the file). `utils/prod-site-check.sh` checks that the file agrees with `inventory.yaml` (`cluster_ip`) and `config/<node>.yaml` (`nic0` address), which still describe the same nodes for the tools that read them. `utils/prod-site-check.sh` also checks that every `PROD_*` key a manifest names is in the file. Check program `SiteFileCheck` (format, node lists, typed getters), added to `make test`. Not compiled or run here; needs `make test`, `make check-manifests` (which compiles only: a missing key shows when a manifest is applied) and `make fmt` if the format check complains.
- `orphera run-local [--nodes a,b | --node-groups g] [--parallel N] [--continue] [--timeout S] [--] <command> [args...]`: runs a command on the orchestrator once for each selected node, with `{node}`, `{host}` and `{ip}` replaced in the arguments and `ORPHERA_NODE`, `ORPHERA_HOST` and `ORPHERA_IP` in the environment. One node after another by default, or `--parallel N` at a time; output prefixed `[node]`; a failure, timeout, command that cannot start or host that does not resolve stops the nodes not yet started unless `--continue`; a summary table; exit 1 if any node failed. Audited; a command-line verb only (not a pipeline step, not for playbooks). New `RunLocal.scala` and check program `RunLocalCheck`, added to `make test`. Not compiled or run here; needs `make test` (and `make fmt` if the format check complains).
- Typed removal of a trusted CA (Go agent 0.1.235): `TrustCa` of `ApplyCerts` has a new field `absent` (the same `trusted_ca` read says whether the anchor is gone), and `absentTrustedCa(label, name)` in the apply DSL takes `<name>.crt` out of the system trust store and rebuilds it with `update-ca-certificates --fresh` (or `update-ca-trust`); an agent that does not know the field refuses the empty CA path, and the orchestrator then runs the same commands as a script. `keystone_teardown.scala` uses it for the test CA and has no `command` left (`docs/commands-allowed.txt` lowered); `norun_certs_lab_remove.scala` takes the lab CA out the same way. Not compiled or run here; needs `make -C agent-go gen`, `make test`, and the lab run below.
- Typed SQL users (Go agent 0.1.234): `ApplyDatabase` has a new action `EnsureSqlUser` (no new policy operation: `apply-database` covers it) that makes a user for each of its hosts with a password and server-wide privileges (USAGE, SELECT, PROCESS, REPLICATION CLIENT, REPLICATION SLAVE, SHOW DATABASES, SHOW VIEW), and `ObserveNode` has a new kind `sql_user` that checks the user, password and grants. `sqlUser(label, user, password, hosts, privileges)` in the apply DSL describes it; an agent that does not know the action gets the same statements as a script. The four last shell steps for MariaDB are typed: `wordpress_site` (`sqlDatabase`), `wordpress_teardown` (`absentSqlDatabase`), the exporter user of `observability_extended` and the clustercheck user of `mariadb_haproxy_keepalived` (`sqlUser`); `docs/commands-allowed.txt` is lowered. Lab: `norun_sql_lab.scala` (+ `_remove`) with the role `norunsql`. Not compiled or run here; needs `make -C agent-go gen`, `make test` and a lab run.
- Typed downloads and apt repositories (Go agent 0.1.233): a new call `ApplyFetch`, policy operation `apply-fetch`, fetches a file from a URL (checked by first bytes and sha256, moved into place only when it passes) and makes an apt repository with its signing key (fetched, unarmored, written, the source refreshed, the package checked), with the agent's own code: no curl, gpg or script on the node. `download` (without a `skipIf`) and `aptRepository` use it on an agent that has it and run their scripts as before on one that does not. Read kinds `download` and `apt_repository`. Lab manifest `norun_fetch_lab` (and `_remove`) and the role `norunfetch`.
- Typed certificates, stage 2: `serverCa`, `x509Ca`, `x509Certificate`, `x509Request`, `x509Sign`, `certificateChain` and `trustedCa` are read through `ObserveNode` and made through `ApplyCerts` on an agent that has them (Go 0.1.232), so a role needs `apply-certs` and not `run`. No manifest changes: the helpers keep their names and their openssl scripts, which an agent without the call runs as before (an agent that does not know the read kinds is read by script). New lab manifest `norun_certs_lab` (and `_remove`) on tst13 and the role `noruncerts` in `access.yaml`. `mutualTlsCertificates` stays a script.
- Typed certificates, stage 1 (Go agent 0.1.232): a new call `ApplyCerts`, policy operation `apply-certs`, makes a CA (`ca.key` + `ca.crt`), a server certificate signed by a CA on the node, a certificate request, a signed request (also as a sub-CA), a certificate chain, a trust-store entry, and fetches the CA a TLS server presents, all with the agent's own Go crypto (no openssl, no script, no key leaves the node). Seven read kinds for `observe` (`x509_ca`, `x509_server_cert`, `x509_request`, `x509_signed`, `x509_chain`, `trusted_ca`, `server_ca`) say whether the files are as wanted. Every path is checked against the role's `paths` and the agent's own directory is refused. The Scala agent answers UNIMPLEMENTED. The orchestrator side (the `serverCa`, `x509*`, `certificateChain` and `trustedCa` helpers using it) is stage 2.
- `docs/MODULES-PLAN.md`: a plan, not built, for a library of public apply modules: Scala composition modules and core primitives (no scripts on the agent), and how they are contained, pinned and stored.
- A ratchet on shell commands: `utils/check-commands.sh` counts, per file in `manifests/*.scala`, the `command(...)` resources and `Task.RunCommand(...)` steps (comments are not counted) and fails when a file has more than `docs/commands-allowed.txt` lists for it, or is not listed. Today 327 in 121 files, each with a reason. A new command needs a line in that file, which a reviewer sees; `--update` lowers the counts when one is replaced and never raises one. `utils/test-check-commands.sh` tests it (`make check-commands-test`, and a CI step).
- Group 4, `keycloakRealm(...)` and `keycloakPublicClient(...)` in the apply DSL: a Keycloak realm with its groups and users (each with exactly the group asked for and a proven password), and a public OpenID Connect client for command-line login (PKCE, password grant for tests). `k8s_oidc.scala` uses them instead of its 180-line Python helper; the discovery check stays a command (`check the issuer`). The step is now unchanged on a second run. The old helper `/usr/local/sbin/orphera-keycloak-k8s` on tst26 is no longer used; the new ones are `orphera-keycloak-realm-k8s` and `orphera-keycloak-kubernetes` (delete the old one by hand if you like). `keycloak_single_node.scala` and `keycloak_teardown.scala` stay as they are: their helper also federates Keystone with Keycloak.
- Group 4, `keycloakClient(label, keycloak, realm, clientId, name, secret, adminPassword, ca, rootUrl, baseUrl, redirectUris)` in the apply DSL makes (or corrects) an OpenID Connect client with its `groups` mapper in an existing Keycloak realm; `k8s_argocd.scala` and `k8s_monitoring.scala` each carried 70 lines of the same Python and now use it as a typed step. It reports unchanged when the client, its secret, URLs and mapper already match, which the old steps never did. Not yet run against the real Keycloak on tst26.
- Group 4, `libvirtAutostart(label, vms, enabled)` in the apply DSL turns libvirt autostart on or off for the named VMs, or for every VM on the hypervisor when none are named; `kvm_autostart.scala` runs it as a typed step (`Task.Apply`) instead of a shell script. A name that is not defined still fails the step, after the others are done. The playbook's output changes: the engine prints one line per step, followed by the step's own per-VM lines (`gs2: autostart turned on`); `vmctl autostart` still filters by the `[node]` prefix. Not yet run on a hypervisor. The other KVM playbooks (start, stop, reboot, shutdown-all, start-all, provisioning) are actions or large scripts and stay commands.
- Group 4, `addresslessNic(label, nic)` in the apply DSL: the address-less layer-2 port step that `neutron_single_node.scala` and `nova_compute.scala` each carried as a shell script and a Python helper, now one kind used by both. Its check is the stricter one of Neutron's (it also verifies that DHCP and link-local are off), so `nova_compute.scala` may report the step as changed once on a node that was set up before.
- Group 4, `absentCephPools(label, exact, prefixes)` in the apply DSL removes the pools whose names are given or start with a given prefix; `rgw_teardown.scala` uses it for `RGW_PURGE_POOLS=yes` instead of a shell loop. The old step matched `.rgw.root` as a prefix; the new one matches it whole. It also switches pool deletion back off, which the old loop did not. The RGW restart in `rgw_single_node.scala` stays a command (an action notified by the steps before it, not a state).
- `.gitlab-ci.yml`: a `pages` job builds the Scaladoc of `common`, `agent` and `orchestrator` on the default branch and publishes it with GitLab Pages (the same docs as the GitHub Pages workflow).
- `.gitlab-ci.yml`: the package and jar artifacts are kept for release tags only. `compile_and_test` and `go_agent` still run on every push (branches and merge requests) but keep nothing; a tag `v<digit>...` (such as `v0.1.220`) runs `compile_and_test_release` and `go_agent_release`, the same steps from hidden templates (`.compile_and_test`, `.go_agent`), and keeps the jars and packages as `orphera-<tag>` and `orphera-agent-go-<tag>`, with no expiry. The tag pipeline runs on tag push, so create the tag on the commit that passed on main. The size is still over GitLab's 100 MB default: raise Admin, Settings, CI/CD, Maximum artifacts size.
- **Scaladoc published with GitHub Pages** (`.github/workflows/docs.yml`): on every push to main the `common`, `agent` and `orchestrator` docs are built with `sbt doc` and deployed. One-time setting: Settings > Pages > Source "GitHub Actions". The apply DSL is under `orphera.orchestrator.Resources`.
- **Scaladoc for every `Resources` function** (`Apply.scala`): `file`, `absentFile`, `directory`, `absentDirectory`, `symlink`, `absentSymlink`, `absentPkg`, `user`, `absentUser`, `group`, `absentGroup`, `authorizedKey`, `absentAuthorizedKey`, `absentMount` and `command` had none, and `file`, `pkg` and `command` now describe their parameters. Comments only; no behaviour changes.
- **Node, VM and hypervisor lists are given after `--nodes`.** `vmctl` (start, stop, reboot, shutdown-all, start-all, list, autostart), `start-vm`, `stop-vm`, `reboot-vm`, `list-vms`, `scan-vm-sizes` and `set-agent-token` (shell and Scala Native versions) take their names as `--nodes tst7,tst8` (comma-separated; `--nodes` may be repeated, and groups still come from `--node-groups`). A bare name is refused with `unexpected argument 'tst7': names are given after --nodes ...` (exit 2), and `--nodes` without a list, or followed by another option, says so. Tab completion, README, docs and the "set the agent token" error messages use the new form. `move-vm` and `vbmc-vm` take one VM and are unchanged.
- Group 4, `libvirtSecret(label, uuid, usageType, usageName, value)` in the apply DSL describes a libvirt secret (`virsh secret-define`, `secret-set-value --base64`). It is unchanged while `virsh secret-get-value` returns the value, so a rotated key is put in again; the usage and uuid of an existing secret are not looked at. `nova_compute.scala` uses it for the client.cinder key (`cinder/ceph-key`) instead of its own script and check. The value is on the command line, so it shows in the process list while the step runs, as before.
- Group 4, `cephadm_install.scala` allows the `aes` cephx cipher alongside `aes256k` with an apply command whose check says "done" when the release has no `auth_allowed_ciphers` option or `ceph mon dump` already shows both ciphers on its line, so a run with nothing to do changes nothing. The comment about why (CVE-2025-30156, the Kolla clients) moves above the plan. The check reads the dump's text, whose exact format is not known here: if it does not recognise the line, the step runs again each time, which is harmless.
- Group 4, `cephHost` and `cephPlacement` in the apply DSL: `cephHost(label, hostName, address)` adds a host to the Ceph orchestrator (`ceph orch host add`) and is unchanged while `ceph orch host ls` lists it with that short name and address; `cephPlacement(label, serviceType, hosts)` sets where a cephadm service without an id (`mon`, `mgr`) runs (`ceph orch apply <type> --placement=...`) and is unchanged while `ceph orch ls` shows exactly those hosts and no count. `cephadm_add_mons.scala` uses them for tst1, tst2 and the monitor placement; the host addresses are the inventory's `cluster_ip`, read when the playbook is loaded (a plan is not rendered as a template), and a host with none stops the playbook with a message. The quorum wait and the YAML twin stay as they were.
- Group 4, `ceph_health_fixes.scala` refuses insecure global_id reclaim with `cephConfig` and enables msgr2 with an apply command whose check looks for a `v2:` address on every monitor in `ceph mon dump`, so a run with nothing to do changes nothing. Both go through `cephadm shell` on tst0 instead of the host's `ceph` command. `ceph -s` stays a command, now through `cephadm shell` too (tst0 has no `ceph` on its PATH, so the old step failed there). The YAML twin is unchanged. The file is renamed from `ceph-health-fixes.scala` to `ceph_health_fixes.scala`: `orphera cluster-playbook` takes the object name from the file name, so with hyphens it stopped with `Error: ceph-health-fixes` (class not found) before running anything.
- Group 4, `rgwUser` and `absentRgwUser` in the apply DSL describe an S3 user of the Ceph object gateway with a fixed access key and secret key (`radosgw-admin` through `cephadm shell`), checked by looking for that key pair in the user's keys. `k8s_etcd_backup.scala` uses it for the `etcd-backup` user, with the keys from the secrets `k8s/etcd-s3-access` and `k8s/etcd-s3-secret` (made at random on first use), and writes the credential file on tst30-tst32 as a typed `secretFile` instead of copying a file made on tst0. The first run on an existing cluster adds the new key pair to the existing user (its old key is left, and no longer used).
- Group 4, `k8s_ceph_csi.scala` makes the `k8s-rbd` pool and the `client.k8s` user with `cephPool` and `cephUser`, and writes the key file on tst30 with a typed `secretFile`, instead of one script on tst0 plus a `DistributeFile`. The key is now the secret `k8s/ceph-key` (a whole cephx key as it is, otherwise an old `aes` key derived from the text, as in `manila_ceph.scala`; made at random on first use) instead of a key generated on tst0. The first run on an existing cluster therefore rotates `client.k8s` to that key and, because the Helm values carry a fingerprint of the key, upgrades the release so the `csi-rbd-secret` follows; volumes that are already mapped keep working.
- Group 4, `k8s_cilium.scala` installs the Gateway API CRDs as a description: the release's `standard-install.yaml` is downloaded to the node (`download`) and applied with `kubectl apply --server-side` only while one of the five CRDs does not carry the wanted `bundle-version` annotation (`gatewayApiVersion`), so a run that has nothing to do neither downloads nor applies. A CRD deleted by hand, or an older release, is put right.
- Group 4, `k8s_kubeadm_config.scala` turns on the etcd, scheduler and controller-manager scrape jobs with `helmRelease` (`reuseValues`, the three `enabled` settings), so the step is `unchanged` once done instead of a Helm upgrade on every run. The old edit of a `monitoring-values.yaml` file is dropped: no playbook writes that file any more. The check that Prometheus sees the three jobs stays a command.
- Group 4, `k8s_ceph_csi.scala` makes ceph-rbd the default StorageClass through the chart's `storageClass.annotations` value instead of a `kubectl patch` step, so it is part of the Helm release description (it is set again if the release is changed). The test step now checks that ceph-rbd is the default. The release is upgraded once on the next run because its values changed.
- Group 4, `k8s_cluster.scala` labels the worker pools with an apply command whose check compares each pool's label selector with the nodes it should hold, so a node rebuilt without its labels is labelled again (the old step ran `kubectl label` on every run). The other steps of the file stay as they were.
- Group 4, `k8s_gateway.scala` makes the gateway namespace, the wildcard Certificate, the Gateway and the HTTP redirect route with `kubeObjects`. The waits (certificate Ready, Gateway Programmed, the address check) are their own task and stay commands. The step that restarts Cilium's operator when its Gateway controller gave up is moved to Group 6, like the same step in `k8s_network_policy.scala`: it checks and repairs, it does not describe a state.
- Group 4, `kubeObjects` makes the three OIDC ClusterRoleBindings (`k8s_oidc.scala`; the wait for the API server behind the VIP to be stable is its own task and stays a command) and the Cilium address pool and L2 announcement policy (`k8s_cilium.scala`).
- Group 4, `k8s_network_policy.scala` writes the `orphera-netpol` helper as a typed file (it is written again if it is changed or edited by hand); the check that it is valid shell and that Cilium has the policy CRD stays a command, its own task. The five "default deny for ..., then test it" steps (`k8s_network_lockdown*.scala`) are moved to Group 6: each applies the policies, tests the namespace and removes them again when the test fails, which is a procedure, not a state.
- Group 4, `k8s_cert_manager.scala` makes the sub-CA Secret (certificate, root, key, read from the node's files with `yamlFrom`) and the ClusterIssuer with `kubeObjects`, so a new sub-CA is applied again. The check that the certificate chains to the root and the key belongs to it, and the wait for the ClusterIssuer to be Ready, stay commands, each its own task. The helper no longer leaves `subca-chain.crt` in the state directory.
- `kubeObjects` takes `yamlFrom` (placeholder name to a file on the node, as `valuesFrom` does for `helmRelease`): a YAML line that holds only `@@NAME@@` is replaced by that file's lines with the placeholder's indentation, for a certificate in a ConfigMap. The helper's check now hashes the YAML after the replacement, so a changed file is applied again; a missing or empty file stops it with a message. Group 4, `k8s_monitoring.scala` makes its namespace, CA ConfigMap and OAuth Secret with it (the check that the CA file exists stays a command, now its own task). The state file of an earlier `kubeObjects` description holds a different hash, so such a description is applied once more on the next run.
- Group 4, the HTTPRoutes for Argo CD (`k8s_argocd.scala`) and Grafana (`k8s_monitoring.scala`) are made with `kubeObjects`. The wait for the Gateway to accept the route is its own task and stays a command.
- Group 4, `k8s_alertmanager.scala` makes the SMTP password Secret with `kubeObjects` (the password is quoted for YAML and stays hidden in plans; the Secret is made again if deleted). The check that the Alertmanager release is installed stays a command, now its own task.
- New kind `kubeObjects(label, name, yaml)`: Kubernetes objects as a description. The result is a root-only helper that holds the YAML (it may hold secrets) and the command that runs it; the command is `unchanged` while the hash of the YAML last applied is the description given and `kubectl get` finds every object (one deleted by hand is made again), otherwise it runs `kubectl apply`. `absentKubeObjects` deletes them again. Group 4, `k8s_external_dns.scala` makes its namespace and TSIG Secret with it; the annotation on the redirect route stays a command.
- Group 4, `k8s_cilium_metrics.scala` switches on the Cilium and Hubble metrics with `helmRelease` (`reuseValues`, variant `metrics`) and writes the same values to `cilium-metrics-values.yaml` as a typed file, which `k8s_cilium.scala` passes when it installs Cilium again. The ServiceMonitor CRD check and the DaemonSet rollout wait stay commands.
- Group 4, `k8s_alertmanager.scala` sets the receivers with `helmRelease` using two new options: `reuseValues` (the release must already be installed; the helper runs `helm upgrade --reuse-values` with the chart version the release has now and stops with a message when it is not there) and `variant` (a suffix for the helper's and the state file's names, so this description and the one that installed `kps` do not share a helper). The mail body's braces are written as they are, and the values are also written to `alertmanager-values.yaml` (a typed file) for `k8s_monitoring.scala`. The SMTP password Secret and the rollout wait stay commands.
- Group 4, `k8s_cilium.scala` installs Cilium with `helmRelease`. `helmRelease` now accepts a version range such as `~1.18.0` (Helm resolves it to the newest match when the helper installs; the check compares the description, so a new patch is not installed unasked). The metrics values written by `k8s_cilium_metrics.scala` are passed with `valuesFiles`, so installing Cilium again keeps the metrics settings (that playbook no longer has to be run again afterwards). The Gateway API CRDs step stays a command.
- Group 4, `k8s_ceph_csi.scala` installs ceph-csi-rbd with `helmRelease`: the Ceph user's key is put into the values from the key file on the node (`valuesFrom`, as a `|-` block so it has no newline), the monitor list is a templated file passed as a second values file (`valuesFiles`), and the install makes the namespace. Making `ceph-rbd` the default StorageClass stays a small command.
- Group 4, `k8s_monitoring.scala` installs kube-prometheus-stack with `helmRelease` (values in the description, 20 minute wait). New option `valuesFiles` on `helmRelease`: further values files on the node, passed with `-f` after the values when they exist and are not empty; it keeps the Alertmanager e-mail receiver that `k8s_alertmanager.scala` stores in `alertmanager-values.yaml`. The namespace, CA ConfigMap and OAuth Secret step stays a command and no longer writes `monitoring-values.yaml`.
- Group 4, `k8s_argocd.scala` installs Argo CD with `helmRelease`: the values are in the description and the namespace is made by the install, so the stage that wrote a values file is gone. New option `valuesFrom` on `helmRelease`: a line holding only `@@NAME@@` in the values is replaced, when the helper runs, by the lines of a file on the node, indented like the placeholder (used for the Keycloak CA as the OIDC `rootCA`); a missing file stops the install. A change to such a file is not noticed by the check.
- Group 4, `k8s_logging.scala` installs Loki and Alloy with `helmRelease`: the values are in the description (no values files written by a shell step, so the stage that made them is gone) and the install makes the `logging` namespace. A node that already has the releases records their hashes on the first run (one upgrade each, with the same values).
- Group 4, Helm installs of cert-manager and external-dns use `helmRelease`: cert-manager sets `crds.enabled`; external-dns takes its values from the description (no more values file written by a shell step), so a change to them installs again. The step that made the namespace and the TSIG secret stays a command and no longer writes the values file.
- Group 4, `helmRelease` and `absentHelmRelease`: a Helm chart as an apply description (chart from a repository URL, namespace, optional pinned version, values, `--set` pairs). The helper keeps the hash of what was last installed and the command is `unchanged` while it matches and the release is deployed, so `--check` reports it and a run that changes nothing never upgrades. `k8s_metrics_server.scala` is the first user; the other Helm steps follow.
- Group 4, Trove management resources: `trove_single_node.scala` makes the guest security group `trove-mgmt` (`openstackSecurityGroup`, project `service`) and the key pair `trove-mgmt` of the `trove` user (`openstackKeypair`, whose private half is still written to `/var/lib/orphera/trove/trove-mgmt.pem`); the helper's `mgmt-resources` is now `mgmt-state`, which only looks up the management network and the group and writes `mgmt.json`. `openstackKeypair` gained `owner` (a user and its password), `project` and `privateKeyFile`, and `absentOpenstackKeypair` takes the user. `trove_teardown.scala` removes the group and the pair with the absent kinds before the Keystone entries; the helper's `cleanup-mgmt` is gone. A node set up by the old description needs `trove_single_node.scala` applied once before the teardown, which installs the helpers the absent kinds use.
- Group 4, Octavia network, groups and flavor: `octavia_single_node.scala` makes the amphora network `lb-mgmt-net` with its subnet (`openstackNetwork`, project `service`), the two security groups (`openstackSecurityGroup`) and the flavor `orphera.amphora` (`openstackFlavor`); the helper's `plumbing` now only looks them up and makes the health manager port and `ids.env`. `octavia_teardown.scala` removes them with the absent kinds (the network with its ports first, then the groups) and the helper's `teardown` deletes only the amphorae and the image. A node set up by the old description needs `octavia_single_node.scala` applied once before the teardown, which installs the helpers the absent kinds use.
- Group 4, Neutron networks and security groups: `openstackNetwork(label, name, keystone, adminPassword, ca, project, flat, shared, external, subnet)` with `OpenstackSubnet`, `openstackSecurityGroup(label, name, description, rules, ...)` and their absent kinds (`absentOpenstackNetwork` also deletes the network's non-DHCP ports). Each writes a small helper `orphera-network-<project>-<name>` or `orphera-secgroup-<project>-<name>` and runs its `ensure` only while its `check` fails. `neutron_single_node.scala` makes the flat `provider` network with it; the helper `orphera-neutron-api` lost `provider-net` and `provider-net-ok`, and `test_neutron.sh` and `build_openstack_stack.sh` use the new helper. The helpers of the earlier OpenStack kinds change once, because the shared client now keeps the catalogue.
- Group 4, Magnum flavor and key pair: `openstackKeypair(label, name, keystone, adminPassword, ca)` and `absentOpenstackKeypair` (a Nova key pair of the admin user, with a small helper of its own, like `openstackFlavor`). `magnum_single_node.scala` makes the flavor `orphera.k8s` with `openstackFlavor` and the key pair `orphera-magnum` with `openstackKeypair`; the Magnum helper lost its `resources` and `resources-ok` commands and its `teardown` no longer deletes them. `magnum_teardown.scala` removes them with the absent kinds, which need the helpers, so a node that was set up by the old description should have `magnum_single_node.scala` applied once before the teardown. `test_magnum.sh` calls the new helpers' `check`.
- Group 4, Ceph options and orchestrator services: `cephConfig(label, who, options)` and `absentCephConfig(label, who, prefix)` for options in the monitors' configuration database (checked with `ceph config get`), and `cephOrchService(label, type, id, spec, hostIp, hostName)` and `absentCephOrchService` for a cephadm service from a spec (`@@HOST@@` stands for the orchestrator host; the hash of the applied spec is kept in `/var/lib/orphera/ceph-orch-<type>.<id>.sha`). `rgw_single_node.scala` and `rgw_teardown.scala` use them; the RGW daemon is restarted when an option changed or the Keystone entries changed, no longer on a hash of spec and options (cephadm redeploys a daemon whose spec changed). A new step waits for Swift to answer. Tested against a stand-in `cephadm`.
- Group 4, CephFS and NFS: `cephFilesystem`, `absentCephFilesystem`, `cephNfsCluster` and `absentCephNfsCluster` in the apply DSL. The filesystem is created only if `ceph fs ls` lacks it and the step waits for an active MDS; the NFS cluster is created on the orchestrator host with the given address (or short name) only if `ceph nfs cluster ls` lacks it and the step waits for the NFS port. `manila_ceph.scala` and the `MANILA_PURGE_CEPH=yes` steps of `manila_teardown.scala` use them; the two wait steps are now part of the create steps. The removals turn pool deletion back off afterwards. Tested against a stand-in `cephadm`.
- Group 4, Glance images and Nova flavors: `openstackImage(label, name, imageFile, keystone, adminPassword, ca, tags, properties, diskFormat, visibility, replace)` and `openstackFlavor(label, id, name, ram, vcpus, disk, ...)` in the apply DSL write a helper on the node (`orphera-image-<name>`, `orphera-flavor-<id>`) and a command that runs it, `unchanged` while an active image of that name with the tags, visibility, format and properties is in Glance, or the flavor has the wanted values; `absentOpenstackImage` and `absentOpenstackFlavor` remove them. The image upload runs under a heartbeat that prints a line every 20 seconds. `trove_guest_image.scala` (image and flavor), `trove_guest_image_teardown.scala` and the amphora image of `octavia_single_node.scala` use them; `orphera-trove-image` is gone (its checks are `orphera-image-trove-guest-ubuntu-noble check` and `orphera-flavor-orphera-trove check`) and `orphera-octavia-api` has lost `image-present` and `image-upload`. The teardown removes the old helper file too. `test_trove_guest.sh`, `test_octavia.sh` and `build_openstack_stack.sh` follow. 3 steps converted, 1 added.
- Group 4, RGW registration: `rgw_single_node.scala` and `rgw_teardown.scala` use `keystoneEntries` and `absentKeystoneEntries` for user `rgw`, the role `member` and the services `swift` (object-store) and `s3`; the hand-written `register`, `registered` and `unregister` of `orphera-rgw-api` are gone (it keeps `catalog`, `swift-cycle` and `s3-cycle`). `KeystoneService` has an optional `adminUrl` for a service whose admin endpoint differs from the others (Swift's has no project in it). The new step `restart RGW so it takes its new Keystone token` runs only when the Keystone entries were made or put right in the run; it replaces the `rgw-keystone-state` file that was mixed into the restart hash, so the first run of the new description restarts RGW once (the hash changed). 2 steps converted, 1 added.
- Group 4, Open vSwitch: `ovsBridge(label, bridge, ports)`, `absentOvsBridge(label, bridges)`, `absentOvsPort(label, bridge, port)` and `ovsManager(label, target)` in the apply DSL describe a bridge with its ports and its link up, the removal of bridges or one port, and the database manager (`ptcp:6640:127.0.0.1`). The `br-provider` step of `neutron_single_node.scala` and `nova_compute.scala`, the bridge removal of `neutron_teardown.scala` and the `o-hm0` removal of `octavia_teardown.scala` use them. In `nova_compute.scala` the bridge step no longer starts `openvswitch-switch` or sets the manager itself: the service and the new `let nova-compute reach Open vSwitch over loopback TCP` step do. Removals now fail on an error instead of continuing (the old scripts ended in `|| true`). The step that strips the address from the provider NIC and the `o-hm0` plug-in script stay commands. 4 steps converted, 1 added.
- Group 4, Keystone entries: `keystoneEntries` takes a `domain = Some(KeystoneDomain(name, description, adminUser, adminPassword))` for a service that owns a Keystone domain (Heat's stack domain, Magnum's trustee domain): the domain, its admin user and the admin role on the domain are made, the check needs the admin to get a token and to hold the role, and the removal deletes every user and project in the domain, disables it and deletes it. The registrations of `heat_single_node.scala` (two services, `orchestration` and `cloudformation`, the roles `heat_stack_owner` and `heat_stack_user`, and the `heat` domain), `magnum_single_node.scala` (`container-infra` and the `magnum` domain), `octavia_single_node.scala` (`load-balancer` and its five roles) and `trove_single_node.scala` (`database`) use it, and `heat_teardown.scala`, `magnum_teardown.scala`, `octavia_teardown.scala` and `trove_teardown.scala` use `absentKeystoneEntries`. The Python `register`, `registered` and `unregister` of the four API helpers are gone, with the helper functions only they used. What stays in those helpers runs before the Keystone removal: the OpenStack cleanup (`teardown` for Magnum and Octavia) and a new `cleanup-mgmt` for Trove's guest security group and keypair, which needs the `trove` user and so comes first. Rebuild order and the registered entries are unchanged. 3 steps converted and 3 teardown steps split in two (the OpenStack cleanup, and the Keystone removal).
- Group 4, Ceph pools and users: `cephPool`, `absentCephPool`, `cephUser` and `absentCephUser` in the apply DSL describe a pool and a cephx user with a fixed key and capabilities on a node with `cephadm`, and their removal. `cinder_ceph.scala`, `glance_ceph.scala`, the `client.manila` step of `manila_ceph.scala` and the Ceph steps of `cinder_teardown.scala`, `glance_teardown.scala` and `manila_teardown.scala` use them, so the pool and the user are two steps each instead of one script. The keyring file the import needs exists only while it runs (it is removed even if the import fails), and the guard now compares each capability exactly.
- Group 4, Keystone entries: `keystoneEntries` now accepts a user with no services (`services = Nil`), and the Keystone steps of `telemetry_single_node.scala` (Aodh with its `alarming` service and the `prometheus` entry, Ceilometer as a user only) and `skyline_single_node.scala` (the Skyline user), and their teardowns, use it and `absentKeystoneEntries`. The Python `register`, `registered` and `unregister` commands, their password constants and the helper functions nothing else used are gone from those helpers. RGW stays as it is: it tracks password changes itself.
- Group 4, Keystone entries: the `register ... in Keystone` and `remove ... from Keystone` steps of `barbican_single_node.scala`, `designate_single_node.scala`, `neutron_single_node.scala` and `manila_single_node.scala` and their teardowns now use `keystoneEntries` and `absentKeystoneEntries` (Barbican also makes its `creator`, `observer` and `audit` roles). The Python `register`, `registered` and `unregister` commands, the password constant and the `ensure` and `find` functions that nothing else used are gone from those helpers; the endpoint URLs are the ones the old helpers wrote.
- Group 3, `waitFor`: the "answers on its port" step of `barbican_single_node.scala`, `cinder_single_node.scala`, `magnum_single_node.scala`, `manila_single_node.scala`, `neutron_single_node.scala`, `octavia_single_node.scala`, `trove_single_node.scala` and `placement_single_node.scala` is a `waitForHttp` (HTTP 200 or 300; placement 200 only) with the same wait and the same hint as before, instead of a hand-written `healthy` and `waitHealthy` script pair.
- Fix: my last change to `glance_single_node.scala`, `nova_single_node.scala` and `keystone_single_node.scala` (the `waitForHttp` conversion) also dropped blank lines from the Python helper text embedded in them, so the helper file on the node reported `changed` once. The blank lines are restored; the three manifests now differ from before the conversion only in the wait step.
- Group 3, `waitFor`: `waitForHttp(label, url, status, ca, contains, timeout, interval, hint)` and `waitForPort(label, host, port, timeout, interval, hint)` in the apply DSL describe a wait for an HTTP(S) endpoint or a TCP port: the URL, the status codes that count, the CA, text the body must hold, the time to wait and a hint for where to look. They are a guarded `command` underneath (`unchanged (unless: true)` when it already answers, `ran` after a wait, and a failure that names the URL and the hint), generated and quoted in one place instead of repeated in each manifest. `ApplyCheck` runs the generated shell against a server on the test machine (a 200, a 300 listed or not, a 503, body text found or not, a closed port, giving up with the message). First users: `glance_single_node.scala`, `nova_single_node.scala` and `keystone_single_node.scala` (Keystone over TLS with its CA and a body check), which lose their hand-written `healthy` and `waitHealthy` scripts. Documented in `docs/APPLY-DESIGN.md`. Not compiled or run here; needs `make test` and a run of the three manifests (`answers` steps `unchanged (unless: true)`).
- Group 2, teardowns: the file and directory removal of `keycloak_teardown.scala` (its config, TLS files, readiness file and helper, and the certificate kept on tst6), `keystone_teardown.scala` (its config, keys, logs, admin token helper and the test CA), `kolla_build_teardown.scala` (the builder's installations, helper and config, and with `KOLLA_BUILD_PURGE=yes` its data), `octavia_teardown.scala` and `trove_guest_image_teardown.scala` is typed: `absentDirectory(recursive = true)`, `absentFile` and `absentSymlink` in place of `rm -rf` scripts, each reporting `unchanged` once gone. Two follow-ups that used to be inside the scripts are now guarded commands that run only when a removal changed something: rebuilding the system CA trust (Keystone) and reloading nginx (kolla-build). The stop scripts, the database and RabbitMQ drops and the helper calls are unchanged. `mariadb_galera_teardown.scala` is left as it is (its cleanup also edits sysctl and unit files). Not compiled or run here; needs `orphera apply <file> --check` for each (read only) and a live teardown where a rebuild is cheap.
- Group 2, teardowns: the data directory of `rabbitmq_teardown.scala` and the cached images of `kolla_cache_teardown.scala` are removed with `absentDirectory(recursive = true)`, and the leftover WordPress files of `wordpress_teardown.scala` (the site directory, its nginx site file and the link in sites-enabled) with `absentDirectory`, `absentFile` and `absentSymlink` in a `Task.Apply`, in place of `rm -rf` scripts. A second run reports each `unchanged`. Not compiled or run here; needs a teardown and rebuild of each on the lab (tst10, tst9, tst7).
- Group 2, copy on node: the Keystone CA copy in `nova_compute.scala` (nova-compute and the Open vSwitch agent) and `telemetry_compute.scala` is a `fileCopy` that notifies its unit, as in the other Kolla manifests, instead of a `cp` guarded by `cmp`. A status check of `docs/command-conversion-steps.csv` against the manifests found 34 more "recursive absent / copy on node" steps already typed (the `fileCopy` change of 2026-11-22 and the `absentDirectory` teardowns), so they are marked done: 37 in all. Not compiled or run here; needs `orphera apply manifests/nova_compute.scala` (CA copies `unchanged`, no restarts) and `telemetry_compute.scala`.
- Group 2, the package lock wait: the "wait for apt and dpkg to be idle" step is removed from `capi_management_cluster.scala`, `keycloak_tls.scala` and `virtualbmc.scala`, whose package install is now a `Task.Apply` of `pkg` resources (with `updateCache`); `pkg` waits for apt and dpkg itself (agent 0.1.221), so the 15-minute wait script and its task go. `p420_hba.scala` keeps its wait, because its `ssacli` install is a script that calls apt-get. Together with the 20 manifests changed on 2026-11-21 that is 22 of the 23 listed steps. Not compiled or run here; needs a run of the three playbooks (second run: packages `unchanged`).
- Docs: the manual Ceph path is marked done in `docs/command-conversion-steps.csv`, `docs/COMMAND-CONVERSION-PLAN.md` and `docs/command-conversion.xlsx`: 57 of the 69 group 1 steps done, 12 open (the YAML twins, the three rolling restarts, `rpm_cache_clients` and `apply_kinds_demo`).
- Group 1, the manual Ceph path (`ceph_mon_quorum.scala`, `ceph_mgr.scala`, `ceph_teardown.scala`): starting the mon and mgr units and the whole teardown are typed. A mon or mgr unit is a `service` (enabled and running; a guarded `systemctl reset-failed` before it when the unit failed earlier), so a second run changes nothing; before, `systemctl enable --now` ran every time. The teardown stops each mon's unit (`service`, not running), removes its data directory with `absentDirectory(recursive = true)` and its configuration files with `absentFile`, and removes `/var/lib/ceph` and `/var/log/ceph` the same way; `/var/run/ceph` and the contents of `/etc/ceph` stay a guarded command (a link, and files rather than a directory). A unit is named after its host and a description names its units outright, so each mon has its own stage (tst0, tst1, tst2) where one stage of three nodes was; the mons now start one after another instead of together. The `.yaml` twins have no apply tasks and are unchanged. Not compiled or run here, and not run on tst0-2, which now hold the cephadm cluster.
- Docs: `docs/command-conversion-steps.csv`, `docs/COMMAND-CONVERSION-PLAN.md` and `docs/command-conversion.xlsx` brought up to date: 54 of the 69 group 1 steps done, 15 open (the Octavia restart is done); the workbook's Steps sheet has a Status column and the Summary sheet counts done and open steps per group.
- Group 1, `octavia_single_node.scala`: the Octavia services are restarted by notification, as Manila's are. The service config copy, the CA copy, the certificate copy and `config.json` now notify their unit, as the unit file already did, and the five "restart <unit> when its configuration or CA changed" commands (a hash of the config directory kept in `<unit>.restart.stamp`) are removed. A unit is restarted when one of its own inputs changed and only then; a notification that could not be delivered is kept by the node and delivered by the next run. The first run on a node the old version built restarts nothing, where the old stamp made each unit restart once. The `*.restart.stamp` files in `/var/lib/orphera/octavia` are no longer used and can be deleted. Not compiled or run here; needs `make test`, `make orpheracli`, then `orphera playbook octavia_single_node.scala` twice, then a change of the CA or a config file to see only the affected unit restart.
- Group 1, `file_server.scala`: `/etc/samba/smb.conf` and the Avahi announcement are `file` resources (0644 root), `smbd` and `avahi-daemon` are `service` resources that their own file notifies, `testparm` is a guarded command that runs after smb.conf is written and stops before smbd is touched when the configuration is bad, the ufw rules are added only when ufw is active and one is missing, and a last check fails with the same messages when either service is not running; this replaces the two file writes and the script that ran `testparm`, `systemctl enable` and `systemctl restart smbd avahi-daemon` and slept 2 seconds on every run. smbd and avahi-daemon are now restarted only when their own file changed, so a second run no longer drops connected clients. The file contents are as before, so a server the old version built should report both files `unchanged` and both services `unchanged`. Not compiled or run here; needs `make test`, `make orpheracli`, then `orphera playbook file_server.scala` twice (fs0): the second run restarts nothing; then change `/etc/samba/smb.conf` by hand and run it again to see the file corrected and smbd restarted, and only smbd.
- Group 1, `k8s_node_prep.scala` (swap off) and `k8s_kubeadm_config.scala` (the kubelet resolver file, and recording it in kubelet-config with the CoreDNS restart): three steps are guarded commands in a `Task.Apply`, so a node that is already set up reports them `unchanged` (`unless: true`) instead of redoing them. The scripts are as they were; there is no typed kind for a selective fstab edit, a file generated from `/run/systemd/resolve/resolv.conf` or a ConfigMap edit. Swap: runs only while swap is on or fstab has an active swap line. Resolver file: runs only when what the script would write differs from `/etc/kubernetes/orphera/resolv.conf` (before: rewritten each run). kubelet-config: runs only while the ConfigMap does not contain the line `resolvConf: <that file>` (before: the ConfigMap was replaced and CoreDNS restarted on every run). A cluster that cannot be queried still fails the step with kubectl's message. If an earlier run replaced the ConfigMap and then failed while waiting for the CoreDNS rollout, the next run sees the ConfigMap as correct and does not restart CoreDNS again. Not compiled or run here; needs `make test`, `make orpheracli`, then `orphera cluster-playbook k8s_node_prep.scala` and `orphera cluster-playbook k8s_kubeadm_config.scala`, each twice (on a built cluster all three steps should report `unchanged` and CoreDNS should not restart).
- Apply engine: a notification that could not be delivered is no longer lost. When a file changed and the service (or `onChangeOnly` command) it notifies was skipped or failed because a step before it failed, the file was already written, so the next run saw it unchanged and never restarted the service. Now the run records the resource still owed (on the node, `/var/lib/orphera/apply-pending/<description name>`, one resource id per line, only when something is owed) and says `still owed a notification, delivered by the next run: ...`; the next run delivers it (`restarted (notified by an earlier run)`, or `ran (notified by an earlier run)` for a command), then clears the record. `--check` reads the record, shows the delivery and writes nothing. Nothing is written to a node when nothing is owed. Not compiled or run here; needs `make test` (new `owed:` checks in ApplyCheck) and `make orpheracli`.
- Group 1, `control_host_handover.scala`: "create the destination directories" on the new control host is a `Task.Apply` of four `directory` resources (`~/orphera-pkg/certs` 0755, `~/.config`, `~/.config/orphera` and `~/.ssh` 0700, all localadmin), in place of an `install -d` script; on a host that already has them each reports `unchanged`, and a directory with another mode or owner is corrected and reported. The copies of the CA, the secret store and the SSH key, the check from the new host and the OpenStack client setup are unchanged. Not compiled or run here; needs `make test`, `make orpheracli`, then `orphera cluster-playbook control_host_handover.scala --config tst15` twice (it overwrites the CA key, secret store and SSH key on the new host with scala0's; set `CONTROL_HOST_SKIP_OPENSTACK=1` to leave out the OpenStack clients).
- Group 1, `manila_teardown.scala`: the removal of a test mount left by a share round trip (`/mnt/orphera-manila-test`) is an `absentMount` (unmounts it when it is mounted) and an `absentDirectory` (removed when empty), in place of a command with `umount` and `rmdir` that ignored their failures; a mount that cannot be unmounted, or a directory with something in it, now fails the step. The rest stays as it was: removing Keystone entries, the containers and units, RabbitMQ, the database and the Ceph user are commands that belong to later groups, and the directories and helper were already typed. Not compiled or run here; needs `make test`, `make orpheracli`, then `orphera apply manifests/manila_teardown.scala --check` (it removes Manila if it is installed, so run the manila playbooks again afterwards to rebuild it).
- Group 1, `apt_cache_teardown.scala`: on the ten clients, the removal of `/etc/apt/apt.conf.d/02orphera-apt-proxy` and `/usr/local/sbin/orphera-apt-proxy` is two `absentFile` resources in a `Task.Apply`, in place of an `rm -f` script; a client that is already unpointed should report both `unchanged`. Removing apt-cacher-ng and its cache on tst11 stays a script: the typed package removal does not purge, and this step purges the package and its configuration. Not compiled or run here; needs `make test`, `make orpheracli`, then `orphera cluster-playbook apt_cache_teardown.scala` (it removes apt-cacher-ng and its cache on tst11, so run `apt_cache.scala` and `apt_cache_clients.scala` afterwards to put them back).
- Group 1, `cephadm_add_mons.scala` and `.yaml`: the cluster's public key is copied to `/root/.ssh/orphera-cephadm.pub` on tst1 and tst2 (a fixed file, was a temporary one) and added to root's `authorized_keys` only when its line is not there yet; the old step appended it on every run, so a second run added a duplicate line. The `.scala` form is a `Task.Apply` command with an `unless` check; the `.yaml` form has the check inside its shell command. No typed `authorizedKey` is used because the key is made on tst0 at run time. The key left in `/root/.ssh/authorized_keys` by earlier runs is not removed. Not compiled or run here; needs `make test`, `make orpheracli`, then `orphera cluster-playbook cephadm_add_mons.scala` twice (the Ceph cluster on tst0-tst2 must exist; `orphera registry` checks the YAML form).
- Group 1, `kvm_native_vm_provision.scala` and `kvm_zfs_vm_provision.scala`: "create the VM directory / filesystem and set ownership" is a `Task.Apply`: a `directory` resource (0755 localadmin:localadmin) for the native variant, in place of `mkdir -p`, `chown` and `chmod`; for the ZFS variant a command that runs `zfs create` only when the dataset is missing (`unless: zfs list`), then the same `directory` resource for its mount point (the old script ran `zfs create` unguarded). Not compiled or run here; needs `make test`, `make orpheracli`. Both playbooks destroy the VM named in the config and build it again, so run them only with a config for a VM you can lose (`orphera cluster-playbook kvm_native_vm_provision.scala --config config/<vm>-config.yaml`), and not twice expecting nothing to change: the destroy stage removes the directory first, so this step reports `created` each run.
- Group 1, `dashboard_tls.scala` and `keycloak_tls.scala`: "prepare /etc/kolla/keystone-ca/issued/<node>" on tst6 is a `Task.Apply`: a command that fails with the same message when `/etc/kolla/keystone-ca/ca.key` is missing (it only runs then, `unless`), and a `directory` resource for the signing directory (0700 root), in place of `mkdir -p` and `chmod 700` in a script. A directory the old version made should report `unchanged`. The signing, the file transfers and the installation stay as they were. Not compiled or run here; needs `make test`, `make orpheracli`, then `orphera cluster-playbook dashboard_tls.scala` and `orphera cluster-playbook keycloak_tls.scala`, each twice (the certificates are only signed when needed, so a second run changes nothing).
- Group 1, `rpm_cache_teardown.scala`: on the clients, the removal of `/etc/yum.repos.d/orphera-rpm-cache.repo` is an `absentFile` in a `Task.Apply`, the renaming back of the stock `*.repo.orphera-off` files is a command that only runs when some are set aside, and `dnf clean metadata` runs only when one of those changed something (before: every run). A client that was already unpointed should report everything `unchanged` and `dnf clean metadata` `not notified`. `rpm_cache_clients.scala` is unchanged: its rename of the stock files has no typed resource. Removing nginx and the cache on tst12 stays a script. Not compiled or run here; needs `make test`, `make orpheracli`, then `orphera cluster-playbook rpm_cache_teardown.scala` (it also removes nginx and the cache on tst12, so run `rpm_cache.scala` and `orphera apply rpm_cache_clients.scala` afterwards to put them back).
- Group 1, `file_server.scala`: the group `fileusers`, the users' membership of it, the share directories (`/srv/files` 2775 and, with `FILE_SERVER_TIMEMACHINE`, `/srv/timemachine` 2770, both root with group `fileusers`) and the copy `smb.conf.orig` are a `Task.Apply`, in place of a script that ran `useradd`, `usermod -aG`, `mkdir`, `chgrp`, `chmod` and `smbpasswd` for every user on every run. An account that is already on the node (`localadmin` by default) is left as it is, only added to the group; a missing one is made login-less (`useradd --no-create-home --shell /usr/sbin/nologin`) by a command that only runs when `id -u` fails. The Samba password of each user is set by a command that only runs when a login to the share with the stored password fails, so a second run sets nothing; the password is on the node's command line, as before, now also in the check. Not changed: smb.conf, the avahi file, the restart of smbd and avahi-daemon, and the check of the share. Not compiled or run here; needs `make test`, `make orpheracli`, then `orphera playbook file_server.scala` twice (node fs0 by default; the first run on a node the old version set up should report the group, the members and both directories `unchanged`, and no Samba password set).
- Group 1, `k8s_cluster.scala` and `k8s_registry_mirrors.scala`: the Orphera state directory `/etc/kubernetes/orphera` (0700 root, on all ten nodes) and the data directories of the registry mirrors (`/var/lib/orphera/k8s-mirror-<name>`, 0755 root) are `directory` resources in a `Task.Apply`, in place of `mkdir -p` (and `chmod 700`) scripts that ran every time and reported nothing. A directory the old version made should report `unchanged`; one with another mode or owner is corrected and reported. Not compiled or run here; needs `make test`, `make orpheracli`, then `orphera cluster-playbook k8s_registry_mirrors.scala` twice and `orphera cluster-playbook k8s_cluster.scala` once (a re-run of the cluster playbook skips the etcd disk, `kubeadm init` and the joins where they are done, as the comments in it say; the state directory stage should report `unchanged` on all ten nodes).
- Group 1, `k8s_ceph_csi.scala`: the `rbd` kernel module on the ten Kubernetes nodes is a `kernelModule("rbd")` in a `Task.Apply` (loaded now, and listed for boot in `/etc/modules-load.d/orphera-rbd.conf`), in place of `modprobe rbd` and `echo rbd > /etc/modules-load.d/rbd.conf` on every run. The hand-written `/etc/modules-load.d/rbd.conf` of the earlier version is removed (`absentFile`), so a node reports that file `removed` once and the new one `created` once; a second run changes nothing. Not compiled or run here; needs `make test`, `make orpheracli`, then `orphera cluster-playbook k8s_ceph_csi.scala` twice (it also installs the chart and runs the volume test, as before).
- Group 1, `iperf3_test.scala`: the install of iperf3 is a `pkg` and the servers on tst0 are a `Task.Apply`: for each client port a unit file `iperf3-server-<port>.service` and a `service` resource that runs it (not enabled, so it does not outlive a reboot), in place of a script that stopped, reset and re-made a transient `systemd-run` unit for every port on every run. A server is now started once and left running; it is restarted only if its unit file changes. A transient unit of the same name left by an older run is stopped first (a command that only runs when `/run/systemd/transient/<unit>.service` exists). The check that each server accepts a test is a command with `unless`, waiting up to 10 seconds. The clients stay a command (the measurement itself). `iperf3_test.yaml` is unchanged: the YAML form has no apply tasks, so it remains the command-form example. Not compiled or run here; needs `make test`, `make orpheracli`, then `orphera cluster-playbook iperf3_test.scala` twice (the first run reporting the old servers stopped and new ones started, the second nothing changed on tst0, and Mbps lines from tst1..tst7 both times).
- Group 1, `nova_compute.scala`: libvirtd's setup is no longer one shell script that stopped and restarted libvirtd on every change. The host user and group `nova-kolla` (uid/gid 42436, what the container's nova user maps to) are `user` and `group` resources, the socket mode is a drop-in file `/etc/systemd/system/libvirtd.socket.d/orphera.conf` (a `file` that restarts `libvirtd.socket` when it changes), `unix_sock_rw_perms`, `auth_unix_rw` and `auth_unix_ro` are `lineInFile` resources in `/etc/libvirt/libvirtd.conf` (a change restarts `libvirtd.service`), and the socket and service are `service` resources. Nothing is restarted when the files are already right (the old script stopped libvirtd and its sockets whenever its guard failed). Still a command, with a guard: waiting for libvirtd to answer, removing the default NAT network, and the check that the socket mode is 777. A node that already has a different user or group on uid/gid 42436 now fails at the user step, where the old script skipped it. A node the old version built should report every new resource `unchanged`. Not compiled or run here; needs `make test`, `make orpheracli`, then `orphera cluster-playbook nova_compute.scala` twice on the compute nodes (the second run all unchanged, `virsh -c qemu:///system list` still answering, running instances untouched).
- Group 1, `virtualbmc.scala`: `/etc/orphera-vbmc.conf` (a `secretFile`, 0600 root, holding the IPMI password), `orphera-vbmcd.service` (a `file` that notifies the service) and `service("orphera-vbmcd.service")` enabled and running are a `Task.Apply`, in place of two tasks and a script that ran `daemon-reload` and `enable --now` on every run. vbmcd is restarted only when the unit file changed (the apply executor reloads systemd when a unit file changes). The wait for vbmcd to answer `vbmc list` is a command with `unless`, so it only waits when vbmcd does not already answer, and still fails after 40 seconds with the same message. The file contents and modes are byte for byte what the tasks wrote, so a hypervisor built by the old version should report every resource `unchanged`. Packages, the virtualenv install and the apt wait stay as they are. Not compiled or run here; needs `make test`, `make orpheracli`, then `orphera cluster-playbook virtualbmc.scala` twice (`VBMC_HOSTS` narrows the hypervisors; `utils/vbmc-vm.sh list` still answers afterwards).
- Group 1, `disable_unattended_upgrades.scala`: `/etc/apt/apt.conf.d/20auto-upgrades` (a `file`), the stop and disable of `apt-daily.timer` and `apt-daily-upgrade.timer` (`service` with `enabled = Some(false)`, `running = Some(false)`) and the masking of those two timers and `unattended-upgrades.service` (a `symlink` to `/dev/null` in `/etc/systemd/system`, which is what `systemctl mask` makes) are a `Task.Apply`, in place of a script that ran the same `systemctl` calls, ignoring every error, on every run. A masked unit is left alone by the service step (it reports no change), the service unit is masked without being stopped as before, and a node that lacks a unit is no longer a silent failure that the script swallowed. The note about an upgrade still running moved into the verify task, which stays a command. A node the old script handled should report every resource `unchanged` (the settings file only if its text differs from what the provisioning scripts wrote at first boot). Not compiled or run here; needs `make test`, `make orpheracli`, then `orphera cluster-playbook disable_unattended_upgrades.scala` twice (17 nodes by default; `--config` with `nodes:` to narrow it).
- Group 1, `wordpress_site.scala`: `wp-config.php` is a `secretFile` in a `Task.Apply` (0640 www-data, content never shown: it holds the database password and the salts), the nginx site, its link and the removal of nginx's default site notify `service("nginx")`, which runs after an `nginx -t` check (a command with `unless`, so a bad configuration fails the step and nginx is left as it was, where the script checked it before every restart), and `service("php8.3-fpm")` is enabled and running; the `systemctl enable --now` / `restart` script with its active checks is gone, and neither service is restarted unless a file changed (php-fpm never is, since nothing here changes its configuration; the race with the package's own start, described in the old comment, cannot happen because a running unit is left alone). Decision on the salts: the eight authentication keys and salts are no longer fetched from api.wordpress.org on every run (which changed the file each time and logged every user out) but are random secrets in the orchestrator's secret store (`wordpress/salt-auth-key` and seven more, made on first use, 24 letters and digits each), so the file is the same on every run and needs no network access. A site the old version built shows `wp-config.php` `changed` once, for the new salts, and users must log in again once. Until the download step is converted (it still replaces `/var/www/wordpress` on every run) the file is written (`created`) on every run; nginx is not restarted by that, because none of its files change. Lab run on tst7, 2026-11-23 (twice): the nginx site, its link, the removal of the default site, `nginx -t`, php8.3-fpm and nginx all `unchanged`, no restart, and the site answered; `wp-config.php` `created` both times. Creating the database and downloading WordPress stay scripts. Not compiled or run here; needs `make test`, `make orpheracli`, then `orphera cluster-playbook wordpress_site.scala` twice (the site answering after each; `wp-config.php` created each time, the nginx files unchanged if the old script wrote them, no restart).
- Group 1, `k8s_etcd_backup.scala`: the backup directories (`/etc/etcd-backup`, `/var/backups/etcd`, 0700 root) are a `Task.Apply` of `directory` resources, and the helper `/usr/local/sbin/orphera-etcd-backup` (a `fileTemplate`, 0700 root, rendered on the node for the object gateway's address), the `orphera-etcd-backup.service` and `.timer` units and `service("orphera-etcd-backup.timer")` are an apply description per node (a stage each for tst30, tst31 and tst32, because the timer's minute is the node's own: 5, 25, 45). The script's content and the units are byte for byte what the heredocs wrote, so a node the old version built should report every file `unchanged`; the timer is restarted only when its file changed (before: `enable --now` and `systemctl list-timers` on every run). Two checks of the script are not repeated: `[ -s s3.cred ]` (the `DistributeFile` stage before it already creates the file at 0600 or fails) and `python3 -m py_compile` of the helper (a syntax error shows in the first backup stage). Creating the RGW user, the first backup and the final list and restore test stay scripts. Not compiled or run here; needs `make test`, `make orpheracli`, then `orphera cluster-playbook k8s_etcd_backup.scala` twice (the first run reporting the files `unchanged`, the second nothing, and the bucket still holding a snapshot and PKI archive of each node).
- Apply: `gate(label, onlyIf | unless | creates)`, a command that runs nothing and only asks the node a question. A gate whose answer is yes is `unchanged`; one whose answer is no is `skipped`, and so is everything made `after` it (and whatever that notifies) on that node, without the run failing. It lets one description hold two ways of doing a thing and each node take the one that fits. `ApplyCheck` gains the plan checks (a gate needs a guard) and run checks (yes, no, `unless`, notified service skipped, `check`). Group 1, `gen_set_dns.scala`: the DNS step is an apply description (`Task.Apply`) with gates for what the node decides at run time (systemd-resolved loaded or not, NetworkManager active, a resolv.conf Orphera wrote): the resolved drop-in (`directory`, `file`, `service("systemd-resolved")` restarted only when the drop-in changed, the stub symlink put back when the file is Orphera's), or the static `/etc/resolv.conf` (and, with NetworkManager active, its `dns=none` file and a reload only when that file changed), each ending in a check that every server is listed (a `command` with `unless`, so it also catches drift on a later run). Differences to the script: resolved is no longer restarted on every run; when a resolv.conf that is a symlink becomes a static file (round_robin on a resolved node) the link is removed and the file written in two steps, so the node has no resolv.conf for a moment, where the script replaced it atomically; and `--check` reports that file as failing ("is a symlink") instead of "would change", because a file resource does not replace a link. Not compiled or run here; needs `make test`, `make orpheracli`, then `orphera cluster-playbook gen_set_dns.scala --config config/dns.yaml` twice (the nodes the script configured should show every file `unchanged`, no restart; resolved nodes show the static-branch lines `skipped`, a node with no resolved the resolved-branch lines).
- Group 1, `mariadb_haproxy_keepalived.scala`: the clustercheck health-check endpoint (`/usr/local/bin/galera-clustercheck` as a `secretFile`, now 0700 root: it holds the clustercheck password and was 0755; the `clustercheck.socket` and `clustercheck@.service` units; the socket service) is an apply description. The haproxy.cfg it writes now carries haproxy's Prometheus metrics frontend (port 8404), because that playbook rewrites the file whole and removed the block `observability_extended.scala` used to append; `observability_extended.scala` now only confirms the endpoint answers.
- Group 1, `ceph_observability.scala`: the ceph scrape job is a file in `/etc/prometheus/scrape.d` (`fileTemplate` in a `Task.Apply`) instead of a rewrite of `prometheus.yml`, which removed the telemetry, haproxy and mysqld jobs; the monitoring node is tst7 (it said tst6, where observability_stack.scala no longer runs), and the health check counts only the ceph target. Enabling the mgr module stays a script.
- Group 1, `observability_extended.scala`: the haproxy and mysqld scrape jobs are a file in `/etc/prometheus/scrape.d` (`fileTemplate` in a `Task.Apply`) instead of a rewrite of `prometheus.yml`, so `observability_stack.scala` and this playbook no longer remove each other's jobs; the mysqld exporter's connection file (`secretFile`, 0640 root:prometheus, content never shown), its `/etc/default` file and its service are an apply description (restart only when a file changes); haproxy is rewritten and restarted only when the metrics frontend changed.
- Group 1, `observability_stack.scala`: `prometheus-node-exporter` is a `service` in a `Task.Apply` (no longer restarted on every run); Grafana's datasource file and `grafana-server` service are an apply description (restart only when the datasource file changes); the admin-credentials block in `grafana.ini` is rewritten, and Grafana restarted, only when it changed. The wait for Grafana and the admin password reset stay a script.
- Apply: `seedFile(path, content, mode, owner, group)`, a file that is written when it is not there and never again (its mode, owner and group are still kept); `ApplyCheck` covers both cases. Group 1, `kolla_build.scala`: `/etc/kolla-build/images.txt` is a `seedFile` instead of a `creates`-guarded command.
- Group 1, `k8s_node_prep.scala`: the containerd registry mirror files (`hosts.toml`, one per mirror), `/etc/crictl.yaml` and the containerd service are an apply description (`Task.Apply`), `/etc/default/kubelet` (`--node-ip`) and enabling kubelet likewise; containerd is no longer restarted on every run (only when `config.toml` changes). `apt-mark hold`, swap off and `config.toml` (generated by the installed containerd) stay scripts.
- Group 1, `k8s_kubeadm_config.scala`: the kubelet restart is no longer a script; the `lineInFile` that sets `resolvConf` notifies a `service("kubelet")`, so kubelet restarts only when its config changed (before: on every run). The resolver file itself stays a script because its content comes from `/run/systemd/resolve/resolv.conf` on the node, which a template cannot read.
- Group 1, `mariadb_galera_cluster.scala`: `60-galera.cnf` is a `fileTemplate` in a `Task.Apply` (`{{node_name}}`, `{{cluster_ip}}`; the SST password is in the text and masked as before) in place of a heredoc script that rewrote it every run. There is no service step, as before: the later stages start the nodes. One change on purpose: the script left the file world-readable (0644, with the SST password in it); it is now 0640 root:mysql, so a node built by the script shows the file `changed` once, for the mode only. Not compiled or run here; needs `make test`, then `orphera cluster-playbook mariadb_galera_cluster.scala` against the running cluster (the first run reporting only the mode change, the second nothing, MariaDB not restarted and the cluster still size 3).
- Group 1, two Kubernetes config files: `k8s_pod_security.scala` writes `admission.yaml` as a `file` in a `Task.Apply` (text with no placeholders; byte for byte what the heredoc wrote, mode 0644), and `k8s_oidc.scala` writes `encryption.yaml` as a `secretFile` (mode 0600; the secretbox key is masked in plans and output). Neither restarts anything: the API servers read the files when a later stage adds the flag, as before. `authn.yaml` in `k8s_oidc.scala` stays a script, because it embeds `ca.crt`, a file on the node, which a template cannot include. The next stages still copy the files to tst31 and tst32 with `DistributeFile`. Not compiled or run here; needs `make test`, then `orphera cluster-playbook k8s_pod_security.scala` and `k8s_oidc.scala` against the running cluster twice (the second run changing nothing, and the files `unchanged` the first time if the old scripts wrote them).
- Group 1, the etcd unit steps: `etcd_cluster.scala` (per node, tst0 to tst2), `etcd_grow_cluster.scala` (tst3, tst4) and `etcd_member_rejoin.scala` (tst2) write `/etc/systemd/system/etcd.service` as a `fileTemplate` in a `Task.Apply` with `service("etcd")` (enabled, running, restarted through `notifies` when the unit changed; `service` reloads systemd itself), in place of a heredoc script that rewrote the unit and ran `systemctl enable --now etcd` every time. ExecStart is one line with the spacing the heredoc produced, so a node the old script built should report the unit `unchanged` and etcd is not restarted. `--name` is `{{node_name}}`, a new template variable for the node's inventory name (the script took `hostname -s`; the two are the same in the lab). The three nodes stay in one stage: etcd is `Type=notify`, so `systemctl start` returns only when a quorum is up, and a first version with a stage per node timed out on tst0 in the lab run of 2026-11-23. Not compiled or run here; needs `make test` (manifests are compiled when loaded), then `orphera cluster-playbook etcd_cluster.scala` against nodes the old version built (the unit `unchanged`, no restart) and `etcd_grow_cluster.scala` and `etcd_member_rejoin.scala` on a fresh cluster.
- `.gitlab-ci.yml`: `compile_and_test` now builds the packages too (`make deb rpm cli-package`, after installing `make` and `rpm`, which the `eclipse-temurin` image lacks) and keeps them with the jars as job artifacts: the Scala agent's `.deb` and `.rpm`, and the command line's `.deb`, `.rpm` and tarball. The artifact is renamed `orphera-<commit>`. The size is well over GitLab's default limit of 100 MB, so raise Admin, Settings, CI/CD, Maximum artifacts size.
- `.gitlab-ci.yml`: the job `go_agent` on the Docker runner (image `golang:1.22`): `make -C agent-go deb rpm`, which runs `go vet` and `go test -race` first, then keeps the amd64 `.deb` and `.rpm` as job artifacts (two weeks, successful jobs only). Until now the Go agent's tests ran only on scala0.
- `.gitlab-ci.yml`: `compile_and_test` ends with `sbt agent/assembly orchestrator/assembly scripting/assembly` and keeps the three jars as job artifacts (named `orphera-jars-<commit>`, kept two weeks, successful jobs only), so a build that passed the checks can be downloaded from GitLab. The jars are the ones `make assembly` and `make orpheracli` build.
- `manifests/gitlab_runner_docker.scala`, `config/runner1.yaml` (4 CPUs, 8 GB, 60 GB, 10.10.8.21 on st0) and an inventory entry: a GitLab runner with the Docker executor on `runner1`, for the project's build job (`compile_and_test`, which had no runner to run on). It gets no operator certificate and no agent token. The token is the secret `gitlab/<hostname>-token`.
- `.gitlab-ci.yml`: the job `orphera-reachable`, which runs `orphera version --nodes tst0` on runner0 (tag `orphera`) on the main branch, as the first pipeline job of `docs/GITLAB-RUNNER.md`. The global image, cache and before_script are switched off for it, `needs: []` starts it without waiting for the build stage, and `-I "$CI_PROJECT_DIR/inventory.yaml"` (before the command) gives it the checkout's inventory; the first run on runner0 found none. The example in `docs/GITLAB-RUNNER.md` had `-I` after the command and is corrected.
- `access.yaml`: a `pipeline` role for the GitLab runner's `ci` certificate, read-only (facts, version, uptime, observe) on tst0, which is what the `gitlab_runner.scala` check uses. The first run of that playbook on runner0 stopped there with `role 'pipeline' is not in this node's access policy`.
- `manifests/gitlab_runner.scala`, `config/runner0.yaml` and an inventory entry (`runner0`, 10.10.8.20, in the `all` group): builds the GitLab runner VM of `docs/GITLAB-RUNNER.md`. After `mk-new-and-empty.sh runner0`, `GITLAB_URL=... orphera cluster-playbook gitlab_runner.scala --config runner0` installs Java, git and age, GitLab's apt repository and `gitlab-runner`, the `orphera` command-line package (from `orphera_<VERSION>_all.deb` or `ORPHERA_CLI_DEB`), the `ci` operator certificate and `ca.crt` for the `gitlab-runner` user, registers a shell-executor runner with the token in the secret `gitlab/runner-token` (`GITLAB_CA` names a private CA for GitLab), and checks `orphera version` as the runner. Nothing of the CA key, age identity or SSH key goes to the VM. Not compiled or run here.
- `docs/GITLAB-RUNNER.md`: how to build a GitLab Runner host that runs `orphera` from pipelines in the lab GitLab: a shell-executor runner on its own VM with the `orphera` package, an operator certificate (`issue-client-cert --operator ci --role pipeline`) and `ca.crt` but not the CA key, age identity or SSH key, the agent token as a masked and protected CI variable, the node side (`--client-auth`, a `pipeline` role in `access.yaml`, `issue-policy`), a first `.gitlab-ci.yml`, and what stays on scala0. Written from the code and README; not yet run on a runner.
- Group 1, the first `fileTemplate` conversions after the VIP playbooks: the `prometheus.yml` steps of `observability_stack.scala`, `observability_extended.scala` and `ceph_observability.scala` are a `Task.Apply` (the `scrape.d` directory in the first two, `fileTemplate`, and a `service` that restarts prometheus when the file changed) in place of a script that wrote the file and restarted prometheus every run; and the nginx site of `wordpress_site.scala` is a `Task.Apply` of `file`, `symlink` and `absentFile` for the stock default site. The `/-/healthy` check those scripts ran after the restart is not repeated: each playbook's own health stage (targets up) follows and covers it. `wp-config.php` is not converted: its salts come from api.wordpress.org on every run, so a file description would change it each time; it needs a decision (fetch the salts once and keep them). `wordpress_site.scala` still starts the services with its script (`nginx -t` before the restart). Not compiled or run here; needs `make test`, then `orphera cluster-playbook` of each of the four manifests twice (`observability_stack`, `observability_extended`, `ceph_observability`, `wordpress_site`; they need tst7 and the Galera nodes), the second run changing nothing.
- `fileTemplate(path, template, vars, mode, owner, group)`: a file whose content is text with `{{...}}` in it, rendered on the node with its facts and vars (and `vars`) when the plan reaches it, then compared and written like any other content, so a second run is `unchanged`. `{{default_interface}}` is the interface of the node's default route, read from the node with `ip -4 route show default` only when the text mentions it (a node with no default route fails the step with a message). `ApplyTarget` gains `render`. Used first by the haproxy and keepalived steps of `k8s_api_vip.scala` (haproxy once for the three nodes, keepalived per node) and `mariadb_haproxy_keepalived.scala`: each is a `Task.Apply` of the file plus a `service` that restarts when the file changed, in place of a script that wrote the file and restarted the service every run. Two differences to know: `haproxy -c` is no longer run before the restart (a bad file makes the service step fail), and a re-run no longer restarts haproxy or keepalived when nothing changed. The VRRP password is in the rendered text; it is registered as a secret as before, so it is masked in output. No agent change (still 0.1.222). ApplyCheck gains three `fileTemplate` cases. Run on scala0 on 2026-11-21 against nodes whose files the old scripts had written: `k8s_api_vip.scala` (twice) and `mariadb_haproxy_keepalived.scala` report every haproxy.cfg and keepalived.conf `unchanged` and no restart, so the rendered text (peer addresses, `{{default_interface}}`, the VRRP password) is byte for byte what the scripts wrote, and the VIP is still held by one node. That run did not change a file, so the restart on a changed file, through the `notifies` link, is covered by the unit tests only. The other group 1 steps that write a file and restart a service (prometheus, etcd units, wordpress configs and the rest) are not converted yet.
- Group 1 of `docs/COMMAND-CONVERSION-PLAN.md`, first three steps: `kolla_build.scala` removes nginx's default site with `absentFile` (it was a `rm -f` command), and the `wordpress_teardown.scala` and `mariadb_galera_teardown.scala` playbooks stop their services with `Task.Apply` and `service(unit, enabled = None, running = Some(false))` (nginx and php8.3-fpm; mariadb, haproxy, keepalived and clustercheck.socket) instead of `systemctl stop ... || true`. A unit that is missing or already stopped is left alone, and the task reports "Skipped: unchanged". The other group 1 steps are not converted: most write a file that has `{{...}}` in it (the apply engine does not render templates in file content) or a value worked out on the node (the default network interface, `$(hostname -s)` in a unit name), so they need a templated content kind first. Not compiled or run here; needs `make test` and a lab run (`test_teardowns.sh kolla_build`, `orphera cluster-playbook manifests/wordpress_teardown.scala`; the galera teardown destroys the cluster, so only its compile is checked).
- `fileCopy(path, from, mode, owner, group)`: a file whose content is another file on the same node. `ReplaceText` gains `source`: the agent reads the bytes of that regular file (an absolute path, not a link, not in the agent's own directory, at most 4 MiB, `content` empty) and writes them through the usual temporary file and rename, guarded by the hash of what it replaces; a role's `paths` apply to the source as to the destination. Nothing is sent to the orchestrator, so a key or a kubeconfig stays on the node. The plan looks at the source when the step is reached (an earlier step may have made it), compares hashes, and fails with "the source X is not on the node" if it is missing. An agent without `source` (older than 0.1.222) gets a `cp` script from the fallback. Used for the 19 `copy Keystone's CA to the X config`, rndc key, octavia.conf and management kubeconfig steps of the barbican, cinder, designate, glance, heat, horizon, magnum, manila, neutron, nova, octavia, placement, telemetry and trove manifests (the horizon certificate chain and key, and the octavia certificates, copy several files in one step and stay commands). Agent 0.1.222; `Protocol.proto` field `ReplaceText.source = 6`, `Protocol.pb.go` patched by hand again (run `make -C agent-go gen`; yours wins if it differs). Go `TestApplyReplaceFromSource` and `AgentTypedCheck` and `ApplyCheck` cover it. Run on scala0 and tst25 (agent 0.1.222) on 2026-11-21: `agent-go/gen.sh` gives no diff against the hand-patched descriptor, `go test -race` and `make test` pass (ApplyCheck 163, AgentTypedCheck 53), and `test_teardowns.sh trove` passes: the three `ca.crt` files are "created (copied from /etc/kolla/trove-ca/ca.crt)", the second apply is `0 changed`, and `test_trove.sh` (12 of 12) and `test_trove_guest.sh` (9 of 9) pass. The lab run covered the create and unchanged cases only; replacing a file whose hash differs, and the `cp` script for an older agent, are covered by the unit tests alone. The other 13 manifests have not been run since the change.
- A package install or removal waits for apt itself. Before `apt-get`, the Go and Scala agents wait (at most 15 minutes, looking every 5 s) until no `apt-get`, `apt`, `dpkg` or `unattended-upgrade` process is running, and say "apt or dpkg still busy after 15m0s" if one still is; a node without the typed call gets the same wait at the start of the script. `-o DPkg::Lock::Timeout=300` stays. The separate `wait for apt and dpkg to be idle` step is removed from the 20 `*_single_node`, `nova_compute`, `telemetry_compute`, `kolla_build` and `trove_guest_image` manifests (barbican, cinder, designate, heat, horizon, keycloak, magnum, manila, neutron, nova, octavia, rabbitmq, rgw, skyline, telemetry, trove); the playbooks `capi_management_cluster`, `keycloak_tls`, `p420_hba` and `virtualbmc` keep theirs. Agent 0.1.221: an older agent does not wait itself, so roll it out before applying these manifests to a node that is still running unattended-upgrades (a fresh VM). Go `TestWaitAptIdle`, `TestInstallWaitsForAptFirst` and `AgentTypedCheck` cover the wait. Run on scala0 and tst25 (agent 0.1.221) on 2026-11-21: `make test` passes (ApplyCheck 158, AgentTypedCheck 47), `go test -race` passes, and `test_teardowns.sh trove` passes with no wait step in `trove_single_node` and `trove_guest_image` (second teardown `0 changed`, rebuild, `test_trove.sh` 12 of 12, `test_trove_guest.sh` 9 of 9). Every package in that run was already installed, so the wait itself (apt busy) was not exercised on a node; only the unit tests cover it. A first build of a new VM that is still running unattended-upgrades is the real test.
- The `remove X files, state and the helper` steps of the barbican, cinder, designate, glance, heat, horizon, magnum, manila, neutron, nova, nova_compute, placement, telemetry (both node kinds) and trove teardowns are `absentDirectory(dir, recursive = true)` and `absentFile(helper)` resources, no longer a `rm -rf` script (the skyline teardown was the first). They need agent 0.1.220 or later on the node: an older agent does a plain `rmdir` and fails with "directory not empty". Run on the lab on 2026-11-21 with agent 0.1.220: `test_teardowns.sh trove` passes (the trove directories and helper are "removed (with its contents)", the second teardown is `0 changed`, the rebuild, `test_trove.sh` 12 of 12 and `test_trove_guest.sh` 9 of 9 pass). The other converted teardowns are compiled only by the first `test_teardowns.sh` run of their module (telemetry, magnum, manila and nova_compute are in it); barbican, cinder, designate, glance, heat, horizon, neutron, nova and placement have no teardown test yet. The keystone teardown keeps its script (it also refreshes the CA store), as do the teardowns of the other modules (ceph, etcd, galera, rabbitmq and the rest), whose steps are not only deletions.
- `absentDirectory(path, recursive = true)` removes a directory with everything in it through the typed `ApplyFiles` call, with no script (`RemovePath` gains `recursive`). The Go and Scala agents refuse before removing anything when the path is not absolute and clean or is fewer than two levels deep (`/srv` and `/` are refused, `/srv/x` is not), and when the directory or any directory below it is on another filesystem than its parent (a mount, so a share is never emptied); a symbolic link in the tree is removed, never followed. Gone is not an error. The orchestrator refuses a bad path when the description is read. The plan shows `rm -rf` for an agent without the call. `skyline_teardown.scala` now uses it for its three directories (the other 35 teardown steps in `docs/COMMAND-CONVERSION-PLAN.md` are unchanged). Built and run on scala0 and tst13 (agent 0.1.220) on 2026-11-21: `make test` passes (ApplyCheck 158, AgentTypedCheck 45), `agent-go/gen.sh` gives no diff against the hand-patched descriptor, `go test -race` passes, and `test_teardowns.sh skyline` passes: the three directories are removed "with its contents", the second teardown changes nothing, the rebuild and `test_skyline.sh` pass (10 of 10). An agent that predates 0.1.220 ignores `recursive` and does a plain `rmdir`, which fails with "directory not empty": roll 0.1.220 out to a node before using it there. The Scala agent was built and its checks pass; it was not run on a node. Version 0.1.220 so that `deploy-agent` replaces the 0.1.219 agents, which ignore `recursive` and would do a plain `rmdir`.
- `orphera secrets agent --cache` takes a time with a unit as well as minutes: `--cache 90`, `90m`, `48h` or `2d` (upper case also works; `0` keeps nothing; the default stays 10 minutes). Anything else (a sign, a fraction, a space, another unit, more than an Int of minutes) prints the usage and exits 1, as a bad number did before. The start-up line shows the time in days, hours and minutes (`kept for 2d 2h`). `AgeAgent.parseCacheMinutes` and `AgeAgent.minutesText` are checked in `SecretsCheck`. Not compiled or run here; needs a build on scala0.
- `utils/zfs-backup-sets.py` (the `zfs-backup-sets` lister kept in /usr/local/sbin on router0) now has `--delete`: it destroys exactly the sets the listing marks OLDER, that is everything except the newest `--keep` sets (default 3), with `zfs destroy -r`, then removes date datasets left empty. It is a dry run (`zfs destroy -r -n -v`, showing what would go including snapshots) unless `--yes` is given; the newest set of each host (across all pools) is never deleted whatever `--keep` is, names are checked against `<pool>/kvm/<date>/<host>` before destroying, `--keep` must be at least 1, and `--delete` cannot be combined with `--input`. Exit 1 if any destroy failed. Tested against a stand-in `zfs`; not yet run on router0.
- `manifests/test_teardowns.sh MODULE...` runs the teardown of the modules whose teardown the lab has not seen (keycloak, skyline, trove, telemetry, magnum, octavia, manila, rgw, nova_compute, kolla_cache, kolla_build), in the order given: it applies the teardown descriptions, checks that the module's systemd units (or the RGW daemon) are gone from its nodes and, when the OpenStack CLI works on scala0, that its service types are gone from the Keystone catalog, applies the teardown again and asserts that it changes nothing, then builds the module again (`build_openstack_stack.sh --only STEP`, or the description itself for the two caches) and runs its test script (`--no-rebuild` stops after the teardown checks; the purge variables of the teardowns are not set, so built images, RGW pools, the CephFS filesystem and the Trove guest image are kept). The purge variants (`RGW_PURGE_POOLS`, `MANILA_PURGE_CEPH`, `KOLLA_BUILD_PURGE`) were run through it on 2026-11-21 as well and pass. Run on the lab on 2026-11-20 and 21 for all eleven modules: each passed its teardown, the check that no unit is left, the second teardown (`0 changed`), the rebuild and its test script. It found three faults, fixed below (the skyline teardown, the HAProxy timeouts, the RGW options). The catalog check was skipped for manila and rgw because it looked for the `openstack` command before reading `admin-openrc.sh`, which is what puts it on `PATH` (the driver now reads the file first).
- `mariadb_haproxy_keepalived.scala`: the write listener (`:3306` on the VIP) keeps a connection for 30 minutes (`timeout client` and `timeout server`), where the defaults of 30 s applied. Keycloak's first schema migration on an empty database ran an `ALTER TABLE keycloak.REALM` that took more than 30 s; HAProxy closed the connection, the statement still finished in the cluster, and every later start failed with `Duplicate column name 'LOGIN_WITH_EMAIL_ALLOWED'` until the database was dropped (seen by `test_teardowns.sh keycloak`). Services that recycle pooled connections after 20 s (`db-pool-max-lifetime`) are unaffected. The read listener (`:3307`) is unchanged. Apply it with `orphera cluster-playbook manifests/mariadb_haproxy_keepalived.scala` (it restarts HAProxy on tst3, tst4 and tst5 in turn). Applied on the lab on 2026-11-20: Keycloak's first migration on an empty database then completed.
- `skyline_teardown.scala` removes the containers one at a time and fails if one is left: `podman rm -f skyline skyline_bootstrap` in one call left `skyline` behind when the second name did not exist, so a second run of the teardown removed it again (found by `test_teardowns.sh`). Verified on the lab on 2026-11-20: second teardown `0 changed`, rebuild, `test_skyline.sh` 10 of 10.
- `utils/fping-nodes.sh` pings every node of the given inventory groups at once with fping and prints one line per node, named and in selection order: `--node-groups`, `--exclude-nodes` and node names as in `stop-vm.sh`, `--count N` for packet loss and round-trip times, `--timeout MS`, `--alive` / `--unreachable` to filter, and `--cluster-ip` to ping the node's `cluster_ip` instead of its `host:` name. Exit code 0 if all answered, 1 if some did not, 2 for an unresolvable name or a usage error. Needs the fping package on scala0.
- The Scala agent is brought into line with the Go agent (0.1.218). It now implements `ObserveNode`, `ApplyFiles`, `ApplyAccess` and `ApplySoftware` (files `Observe`, `TypedFiles`, `TypedAccess` and `TypedSoftware` in `agent/`, with `Fixed` for the shared checks and fixed-program runs), with the same kinds, actions, argument checks and replies as the Go code (`observe.go`, `applyfiles.go`, `applyaccess.go`, `applysoftware.go`): hash-guarded text replacement, symlink replace, rmdir/rm only, no shell, the agent's own directory refused, stop at the first failed action. A role's `paths` are now read by the Scala policy parser (`Policy.parse` in `common`, which the orchestrator also uses for its early refusal, so a policy with `paths` is no longer silently skipped there) and enforced by the Scala agent on `CopyFile`, `CheckFile`, `RemoteFetchFile` and every typed call: the interceptor strips any `orphera-caller-role` header a caller sends and sets it to the role it found in the certificate, and the handlers refuse a path outside the role's prefixes with `PERMISSION_DENIED` before anything is read or changed (`CopyFile` reports it as a failed result). `issue-policy` accepts `paths` for a Scala agent of 0.1.218 or later (`AccessPolicy.MinScalaAgentForPaths`); older Scala agents still fail closed on the line. The orchestrator needs no change to use the typed calls: it sends them first and falls back to the script only on UNIMPLEMENTED. New `AgentTypedCheck` (run by `make test`) and `AccessPolicyCheck` cases cover it. Built and run on tst39 (agent 0.1.219): a role with no `run` applied the demos through the typed calls with no `ExecuteCommand`, `CopyFile` or `CheckFile`, and a role with `paths` was refused outside its prefix, for a `..` escape and for an apply outside it.
- Typed actions, phase 5 of `docs/TYPED-ACTIONS-PLAN.md`: policy, file content, docs. (1) A file's text (`file` with content or source, and the file `sysctl` and `kernel_module` persist a setting in) is now written through `ApplyFiles` as a replacement guarded by the hash of what was read (`ReplaceText` gains `overwrite` for the files the orchestrator owns), then its mode, owner and group, instead of `CopyFile`/`CheckFile`; text over 4 MiB, or an agent without the call, is copied as before. With this a role without `run` or `copy` can apply every kind except `command`. (2) The early refusal now reads a `.yaml` description and names the calls its kinds need: always `facts` and `observe`, then `apply-files`, `apply-access` and `apply-software` by kind, and `run` only for a `command` resource (in `--check` only for one with a guard); a description it cannot read (a Scala one) is taken to need `run`. (3) `orphera issue-policy` will not place a policy that names `observe`, `apply-files`, `apply-access` or `apply-software` on an agent older than 0.1.213, .214, .215 or .216, which would refuse the whole file and so every call. (4) `access.yaml` documents the operations and gains an `applier` role for tst39; `viewer` is not given `observe` yet, since the nodes run older agents. README and `docs/ACCESS-CONTROL-DESIGN.md` are corrected: `apply` is no longer `run`, except for a `command`. Go `TestApplyReplaceTextOverwrite`, `ApplyCheck` and `AccessPolicyCheck` cover it. Run on the lab (tst25, 2026-11-19): `test_trove.sh` 12 of 12. The first run stopped at the guest resources because the flat network `provider` was no longer in Neutron (`orphera-neutron-api provider-net` made it again); the next run made the security group and keypair, filled the ids into trove.conf, ran `db_sync` and restarted the three units once. The API answers, a protected path is refused without a token, the helper's check passes, the catalog lists `database`, and neither the taskmanager nor the conductor has RabbitMQ errors; second run 0 changed, 40 unchanged. The teardown has not been run, and no database instance was made after the migration (`test_trove_guest.sh` was not re-run). The Go protobuf code has to be regenerated with `make -C agent-go gen`.
- Typed actions, phase 4 of `docs/TYPED-ACTIONS-PLAN.md`: a new agent call `ApplySoftware` installs and removes packages and controls systemd units itself from a fixed list, with no script: install a package (at a version; another installed version is replaced, a lower one downgraded; apt or dnf, whichever the node has), remove one, enable, disable, start, stop, restart or try-restart a unit, reload systemd. It is its own policy operation, `apply-software`, because a package's own scripts run as root, so a role can hold it without `run` but it is a bigger grant than `apply-files`. Package and unit names and versions are checked (no option, path, space or `=`), the programs are run without a shell, and the call stops at the first failure and names the action. The Go agent (0.1.216) implements it; an agent that answers UNIMPLEMENTED gets the script it ran before. `orphera apply` uses it for the `package` and `service` kinds, so with phases 1 to 4 only the `command` kind and file content still need `run` (and `copy`). Go `TestApplySoftware*` and `ApplyCheck` cover it. Not yet run on the lab. The Go protobuf code has to be regenerated with `make -C agent-go gen`.
- Typed actions, phase 3 of `docs/TYPED-ACTIONS-PLAN.md`: a new agent call `ApplyAccess` makes account, key and mount changes itself from a fixed list, with no script: create, modify (add to groups, set uid, group, home, shell) and delete a user; create, change the gid of and delete a group; add or remove a line of a user's `~/.ssh/authorized_keys` (the file and `.ssh` made with the right owner and mode 0600/0700); replace `/etc/fstab`; mount, remount and unmount a path. It is its own policy operation, `apply-access`, so a role can be given it without `run`; a role's `paths` apply to the key file, `/etc/fstab` and the mount path. Every argument is checked (names, numbers, paths, no leading `-`) and the commands are run without a shell. The Go agent (0.1.215) implements it; an agent that answers UNIMPLEMENTED gets the same script as before. `orphera apply` uses it for the `user`, `group`, `authorized_key` and `mount` kinds. The new text of `/etc/fstab` is worked out in the orchestrator from the text `ObserveNode` now returns for a mount (up to 256 KiB) and sent guarded by its hash, so the awk edit is gone from that path; with no text read, the script is used. Go `TestApplyAccess*` and `ApplyCheck` cover it. Not yet run on the lab. The Go protobuf code has to be regenerated with `make -C agent-go gen`.
- Typed actions, phase 2 of `docs/TYPED-ACTIONS-PLAN.md`: a new agent call `ApplyFiles` makes file and kernel-setting changes itself from a fixed list, with no script: make a directory, set mode/owner/group, remove a file, link or empty directory (never a tree), make a symbolic link (replacing a file or link at once), `sysctl -w`, `modprobe`, and replace a file's text through a temporary file beside it keeping mode and owner, guarded by the hash of what was read so an edit cannot overwrite a change made since. It is its own policy operation, `apply-files`, so a role can be given it without `run`; a role's `paths` apply to every path an action names, and the agent's own directory is refused. The Go agent (0.1.214) implements it; an agent that answers UNIMPLEMENTED (the Scala agent, an older Go agent) gets the same change as the script it ran before, so nothing changes for those nodes. `orphera apply` uses it for the `file` (removal and mode/owner/group), `directory`, `symlink`, `sysctl` (live value), `kernel_module` (load) and `line` kinds; file content, packages, services, users, groups, keys, mounts and commands are unchanged (later phases). A line edit is now worked out in the orchestrator from the file's text and sent as a replacement guarded by its hash, where it was an awk script with the regular expression run by awk. Go `TestApply*` and `ApplyCheck` cover it. Not yet run on the lab. The Go protobuf code in `agent-go/internal/pb` has to be regenerated with `make -C agent-go gen`.
- Typed actions, phase 1 of `docs/TYPED-ACTIONS-PLAN.md`: a new agent call `ObserveNode` reads what `orphera apply` needs to know about a node (a path's type, mode, owner, group and hash; a package; a systemd unit; a user; a group; a sysctl key and the file it is persisted in; a kernel module; a file's text for a line edit; an authorized key; a mount) from a fixed list of kinds, and runs no script. It is its own policy operation, `observe`, so a role that may only look can use it. The Go agent (0.1.213) implements it; the Scala agent answers UNIMPLEMENTED and the orchestrator reads the node with its script as before, so nothing changes for a node on the Scala agent or an older Go agent. A command resource's guard is still a script (it needs `run`). Line edits are decided in the orchestrator from the file's text, not by an awk regular expression on the node. A role's `paths` apply to the paths an observation reads, and the agent's own directory is refused. `apply --check` now needs only `observe` at the orchestrator's early refusal (a real apply still needs `run`). Not yet in the live `access.yaml`: add `observe` to `viewer` when the nodes run 0.1.213. Go `TestObserve*` and `ApplyCheck` cover it. Not yet run on the lab. The Go protobuf code in `agent-go/internal/pb` has to be regenerated with `make -C agent-go gen`.
- Access control: roles limited to paths, and `orphera policy-info`. `paths: [/etc/ceph/, /srv/]` in a role of `access.yaml` limits `copy`, `check-file` and `fetch` to those prefixes (resolved with `..` and symlinks followed, so a link cannot lead out); it is refused for a role that can `run` (which reaches any path anyway) and for one that allows no file operation. `issue-policy` writes a `paths ROLE p1,p2` line after the role's line. The Go agent (0.1.212) enforces it on `CopyFile`, `CheckFile` and fetch, and refuses with the role and the allowed prefixes; the Scala agent cannot, so its policy parser refuses the whole file (fails closed) and `issue-policy` will not put a policy with paths on a node whose agent is not the Go agent 0.1.212 or later. `orphera policy-info [--nodes ...]` reads each node's policy and revoked list over SSH and says whether they are what `access.yaml` gives that node (exit 1 if any differ), so a node left on an old policy shows. Go `TestPolicyPaths`, `TestPolicyPathsParse`, `TestPathDeniedBy` and `AccessPolicyCheck` cover it. Not yet run on the lab.
- Access control, step 3 of `docs/ACCESS-CONTROL-DESIGN.md`: early refusal. With `ORPHERA_OPERATOR` set and an `access.yaml` beside the inventory, a command that makes agent calls (`run`, `install`, `remove`, `copy`, `write-file`, `network-apply`, `deploy-agent`, `fetch`, `facts`, `version`, `uptime`, `threads`, `reboot`, `shutdown`, `apply`) is checked against the operator's role before any node is contacted, and refused with the agent's own message for every node at once. Not applied to commands that go over SSH, to playbooks, or without an operator; `ORPHERA_ACCESS_CHECK=off` skips it; an unreadable `access.yaml` is a warning. The agent still enforces. `apply --check` needs `run` until typed actions exist. `AccessPolicyCheck` covers it. Not yet run on the lab.
- Access control, step 2 of `docs/ACCESS-CONTROL-DESIGN.md`: policy at the agent. `access.yaml` (beside `inventory.yaml`) says which operations each role may use and on which nodes; `orphera issue-policy [--nodes ...] [--policy file] [--dry-run | --remove]` places each node's part as `/etc/orphera-agent/policy` and `revoked` over SSH. The Scala and Go agents then allow a call only to a role that may make it (by the role in the client certificate; the orchestrator's own certificate gets `default_role`), refuse others with `PERMISSION_DENIED` naming the role and what it may do, log every call with who made it and whether it was allowed, and refuse revoked serial numbers. A node with no policy file behaves as before; an unreadable policy refuses everything; an agent with a policy but no `tls/ca.crt` will not start; `issue-policy` will not place a policy on a node without client certificates or with an agent older than 0.1.211 (which would ignore it). Roles cannot yet be limited to paths. Needs the new agents (0.1.211). Run on tst0: a viewer was refused `run` and allowed `uptime`, an admin was allowed, and every call was journalled with who made it and the verdict. A call the policy refuses is reported as `refused by the node's access policy: ...`, not as unreachable. `AccessPolicyCheck`, `AgentGuardCheck` and the Go `TestDecide` cover it.
- Operator identity, step 1 of `docs/ACCESS-CONTROL-DESIGN.md` (no enforcement). `orphera issue-client-cert --operator alice --role deployer [--days 30]` makes `certs/operators/alice.crt` and `.key` (subject `CN=alice, OU=deployer`, signed by the CA). With `ORPHERA_OPERATOR=alice` the orchestrator presents that certificate to the agents instead of `client.crt`, and refuses to run if the certificate is missing or is someone else's, rather than falling back to the shared one. The audit log records `operator` and `role` on every entry; the Scala and Go agents log each call they let through with the operator and role from the certificate (`client=<subject>` for any other, `no client certificate` on a node without `--client-auth`). Nothing is refused on it yet. `OperatorCheck`, `CaInitCheck`, `InstallationCheck`, `AgentGuardCheck` and the Go `TestDescribeCert` cover it. Not yet run on the lab.
- `lustre_cluster_script.scala`: the SELinux `sed` in the server packages script is now the same `lineInFile` description as in `lustre_cluster.scala`, in a stage of its own after the packages. Any `SELINUX=` line is replaced (the sed changed only `enforcing`), and a node already permissive is left alone.
- `cephadm_teardown.scala` ends with a reminder, and `ceph_teardown.scala` carries the same note: a rebuilt Ceph cluster has no `k8s-rbd` pool and no `client.k8s` user, so run `k8s_ceph_csi.scala` after rebuilding, and expect the old Kubernetes volumes to be gone. (Found when a rebuild left volumes failing to attach with `rados: ret=-13`.)
- `orphera nodes --groups g1,g2` lists only the named groups (`<group>: <members>`); an unknown name is an error. The bare `--groups` still lists every group, so the utilities that read it are unchanged. Typing a group after `--groups` used to fail with the usage text.
- `manifests/apply_demo_kinds.yaml` and `apply_demo_kinds_remove.yaml`: the new kinds (line, authorized key, mount, sysctl) on a node, touching only things of their own. Fixed on the way: removing the key of a user that no longer exists is no longer a failure; a key to add for a user that is created earlier in the same description is a change, not a failure, in `--check`; and a key's implicit wait for its user applies only when adding it (so a removal description can remove the key, then the user).

### Fixed
- `absentContainerUnits` with only `extraContainers` (no units) no longer adds the systemd reload step: nothing notified it, so the description was refused (`systemd_reload ... is only run when notified but nothing notifies it`). Found on the lab with `manifests/container_kinds_remove.scala` on tst6 (2026-11-30). New check in `ApplyCheck`.
- `manifests/container_kinds_pull.scala` and `manifests/container_kinds_remove.scala`: small lab tests of the typed container calls (pull, remove container, remove image of `quay.io/libpod/alpine:latest` on tst6).
- `neutron_single_node.scala` now makes the flat provider network `provider` (shared, external, 10.10.6.0/24 with DHCP, pool .200-.220) in its last step, `make the flat provider network with its subnet`, guarded by the new read-only `orphera-neutron-api provider-net-ok`. Before, only `build_openstack_stack.sh` made it, so after a Neutron rebuild Trove, Magnum and the compute boot test found no network named `provider` (Trove then failed to make a guest's management port). The step is still a command (1 step added); `test_neutron.sh` checks the network and skips its own second flat network, which cannot exist beside it.
- SPDX headers added to `access.yaml` and `utils/zfs-backup-sets.py`, which had none: `utils/spdx.py --check` in the `compile_and_test` job (the first time it ran, on runner1) reported them and failed.
- `apt-get update` in both agents (0.1.223) runs under a time limit of 180 s and is tried up to three times when it hits it; any other failure is returned at once, as before. Seen on the lab on 2026-11-22: seven nodes updating at the same second through the apt cache on tst11 collided on the same `InRelease` file (apt-cacher-ng names its temporary file from the time in seconds and fails the clients that collide: `Failure to move file ... out of the way ... errno: File exists`), and three of the seven `apt-get update`s then sat for 11 minutes with their `http` and `gpgv` helpers idle, holding the apt lists lock, so the stage never finished and a later run failed with `Could not get lock /var/lib/apt/lists/lock`. Applies to package installs with `update_cache`, `dist-upgrade` with an update, and the typed `package` kind. It is also tried again, after a 5 s pause (`APT_UPDATE_PAUSE`), when apt exits 0 but prints an `Err:` or `W: Failed to fetch` line, which is what the lab showed on 2026-11-22 when the cache answered `500 Remote or cache error` for `noble-updates` and `noble-backports` and the install went on with an old index; after three tries apt's own exit status stands. Both agents run the same small shell script (`aptUpdateScript` in `packages.go`, `AptInstaller.updateScript`; `APT_UPDATE_TIMEOUT` shortens the limit for the tests). Six new cases in AgentTypedCheck (the options reach apt-get, a stall is retried, three stalls give up, a real failure is not repeated, a failed fetch is retried, a persistent failed fetch keeps apt's status) and six Go tests (`aptupdate_test.go`); the Go tests were run here with the script alone (the agent package's dependencies could not be fetched), and the Scala ones were not compiled here. Agents need `orphera deploy-agent` to pick it up. The cache's own bug is not fixed by this: a collision now costs a retry, not a hang.
- The `apt-get update` inside the scripts of `observability_stack.scala` (Grafana's repository), `k8s_node_prep.scala` and `k8s_upgrade.scala` (the Kubernetes repository) runs as `for try in 1 2 3; do timeout -k 10 180 apt-get update ... && break; done`: the same limit and retry the agents now have for their own updates, for the same reason (the apt-cacher-ng collision on 2026-11-22, which also made the Grafana step time out at 120 s on a first run and pass on the next). A failure that is not a stall is tried three times and then returned as before. The tasks that hold them now allow for three tries: the Grafana step and the Kubernetes repository step of `k8s_node_prep.scala` go from 120 s and 180 s to 720 s (the Grafana step's 120 s limit is what it hit twice on 2026-11-22; `k8s_upgrade.scala`'s node step already has 1200 s). Not changed: the updates in `ceph_client_upgrade.scala` (inside a container build), `p420_hba.scala` (the HPE repository, with its own fallback) and `iperf3_test.scala` (a 120 s helper). Not compiled or run here.
- `rgw_teardown.scala` removes the RGW options from the monitors' configuration database: the loop took the second column of `ceph config dump` for the option name, which is the level (`advanced`, `basic`) when the row has no mask, so `ceph config rm client.rgw.orphera advanced` removed nothing, all eleven `rgw_keystone_*`, `rgw_s3_*` and `rgw_swift_*` options stayed, and every second run of the teardown ran its removal command again (found by `test_teardowns.sh rgw`: `FAIL: second run of rgw_teardown.scala changed something`). The name is now the field that starts with `rgw_`. Verified on the lab on 2026-11-21: the options are gone after the teardown, a second teardown changes nothing, `test_rgw.sh` 10 of 10 after the rebuild.
- `orphera secrets agent --cache` longer than a day: the cache itself lasted the full time, but the log line `request N: from the cache (until HH:MM:SS)` showed only a time of day, so an expiry tomorrow or later read as an expiry earlier today. It now shows `yyyy-MM-dd HH:mm:ss` when the expiry is not today (`AgeAgent.expiry`, checked in `SecretsCheck`). Checked on the lab on 2026-11-20 with `--cache 3000`: a cached answer logged `until 2026-11-22 21:55:41`.
- The age agent's log and `orphera secrets agent` print times as `HH:mm:ss`. A time with zero seconds was printed without them (`[15:16]`, `until 15:19`), which broke the column.
- `orphera fetch`: the mode in the result line is shown in octal (`mode=0644`, it printed `mode=420%o`), and an `--out` directory that does not exist is created (a missing one was reported for each node as `unreachable: <path>`); if it cannot be created, one error says so and nothing is fetched. Not yet run on the lab.
- `k8s_node_prep`: the second run failed on nodes already prepared, because installing kubelet, kubeadm, kubectl and cri-tools again with `-y` cannot change held packages and the repository had a newer cri-tools. The install is now skipped when all four are installed, so a re-run does not move the held versions.

### Changed
- Privilege split for `keystoneEntries`, stage 1 (agent 0.1.227): a new agent call `ApplyKeystone`, its own policy operation `apply-keystone`, registers what a service needs in Keystone, or removes it, by calling Keystone's HTTPS API itself as `admin` (the CA file and the admin password are in the request) in place of the Python helper `keystoneEntries` writes to the node and runs. Ensure makes the project in the Default domain, the user (the password set again each time) with the admin role in the project, each extra role, an optional domain with its admin user (who holds admin on it), and each service with its public, internal and admin endpoints (region RegionOne; the admin one at `admin_url` when it differs), putting a differing URL right; remove deletes the services of the given types, the user, and the domain with every user and project in it. The reads are `ObserveNode` kinds `keystone_entries` (the helper's `check`: the service user gets a token, the roles exist, the domain admin can log in and holds admin on the domain, every endpoint is at its URL; a Keystone that cannot be reached or refuses a login is `registered no` with the reason, as the script's failed check was) and `keystone_exists` (the user, the domain or a service of one of the types is still there). Names are letters, digits, `_`, `-` and `.`; an endpoint may be a template such as `/v1/%(tenant_id)s`; the passwords are replaced by `***` in an error. Both agents implement it (the Scala agent has a small JSON reader, `MiniJson`, so it needs no library); `orphera issue-policy` will not place a policy naming `apply-keystone` on an agent older than 0.1.227. The Go protobuf code has to be regenerated with `make -C agent-go gen`.
- Privilege split for `keystoneEntries`, stage 2: `keystoneEntries(...)` now returns one typed resource (it used to return a helper file and a command), and `absentKeystoneEntries(label, name, serviceTypes, keystone, adminPassword, ca, domain)` takes the same Keystone details so the agent can remove the entries without the helper. An agent with `ApplyKeystone` is asked through `ObserveNode` (`keystone_entries`, `keystone_exists`) and makes the change itself, so a role needs `apply-keystone` and not `run`; an agent that answers UNIMPLEMENTED gets the same Python as a script, carried in the command line, with no file left on the node. The 16 single-node manifests no longer list a helper file and the 16 teardowns name the Keystone URL, the admin secret, the CA and the service types (and the domain for Heat and Magnum); they still remove a helper file left by an earlier run. A removal that fails is now a failure of the teardown (the old helper printed "continuing"); a Keystone that cannot be reached is read as nothing to remove. Lab (agent 0.1.227 on tst6 and tst13, Placement): `placement_single_node --check` reads the entries as `unchanged`; `placement_teardown --check` says `would change: removed`; the real teardown removed them (`changed`), a second run was `unchanged`; `placement_database` and `placement_single_node` then recreated them (`registered or updated`, the reason shown being the token refusal of the user that was gone), and a final `--check` was `unchanged`. Role without `run` (role `norun` in access.yaml, operator `tester`, `manifests/norun_lab.scala` and `norun_lab_remove.scala`, agents 0.1.227 on tst3, tst6 and tst10): the database, RabbitMQ vhost and user, image pull and Keystone user and service were each would change, changed, unchanged, and removed the same way, with no `command` and no `run` in the policy. The early refusal in `orphera apply` guessed `run` on every node for a Scala description and refused this role before any node was contacted; it now leaves a Scala description to the agents. The other 15 services are not yet run. `make deploy-agents` passes `--agent`.
- Privilege split for `openstackFlavor` and `openstackKeypair`, stage 1 (agent 0.1.228): a new agent call `ApplyOpenstack`, its own policy operation `apply-openstack`, makes Nova flavors and key pairs, or removes them, by calling the cloud's own HTTPS API itself (a token from Keystone, then Nova's public endpoint from the catalogue; the CA file and the admin password are in the request) in place of the Python helpers the two kinds write to the node. A flavor is made public with its name, memory, vCPUs and disk; a flavor of that id with other values is deleted and made again (servers keep their own copy). A key pair is made by Nova for admin, or for the named user in the named project (the owner's password is in the request), and its private half is written root-only to `private_key_file` when one is given and the pair is made. The reads are `ObserveNode` kinds `openstack_flavor` (`exists` and `matches`) and `openstack_keypair` (`exists`); a cloud that cannot be reached or refuses a login is no, with the reason. Both agents implement it; `orphera issue-policy` will not place a policy naming `apply-openstack` on an agent older than 0.1.228.
- Privilege split for `openstackFlavor` and `openstackKeypair`, stage 2 (the orchestrator): each is now one typed resource (`openstack_flavor[label]`, `openstack_keypair[label]`) instead of a root-only helper file plus a command. The orchestrator reads it with the agent's `openstack_flavor` and `openstack_keypair` probes and makes or removes it through `ApplyOpenstack`, so a role needs `apply-openstack` and not `run`. An agent older than 0.1.228 gets the same Python as before, run from the command line with no file written. The two functions now return one resource, not a helper and a command. `absentOpenstackFlavor` and `absentOpenstackKeypair` take Keystone's URL, the admin password and the CA (a key pair of another user also its owner and project) and do nothing while Keystone cannot be reached. The Magnum, Octavia, Trove and Trove guest image manifests and teardowns use them; the teardowns still remove the old helper files.
- Privilege split for `openstackNetwork` and `openstackSecurityGroup`, stage 1 (agent 0.1.229): `ApplyOpenstack` (the same operation, `apply-openstack`) now also makes and removes Neutron networks and security groups, with the admin token and Neutron's public endpoint from the catalogue. A network (flat on a physical network or not, shared, external, with at most one IPv4 subnet with gateway, pool and DHCP) has its flags put right when it exists; another CIDR or a network that is not flat on the wanted physical network is an error. Removing one deletes its ports except the DHCP ones and retries for up to two minutes while Neutron holds it. A security group gets the ingress rules it lacks (from anywhere, IPv4, tcp, udp or icmp). New reads `openstack_network` and `openstack_security_group` (`exists`, `matches`). Stage 2 (the orchestrator and the manifests) follows below. The Go protobuf code has to be regenerated with `make -C agent-go gen`.
- Privilege split for `openstackNetwork` and `openstackSecurityGroup`, stage 2 (the orchestrator): each is now one typed resource (`openstack_network[label]`, `openstack_security_group[label]`) instead of a root-only helper file and a command, read by the `openstack_network` and `openstack_security_group` probes and changed through `ApplyOpenstack`. `openstackNetwork` and `openstackSecurityGroup` return one resource, and the absent kinds take the Keystone URL, the admin password and the CA (`absentOpenstackNetwork(label, name, keystone, adminPassword, ca, project)`, likewise for the group). An agent older than 0.1.229 gets the Python from the command line (`python3 - ensure <<...`), with the admin password on its command line; the agent needs 0.1.229 to read them typed. Removing a security group that is still in use now fails with Neutron's message where the helper reported it and went on. `neutron_single_node.scala`, `octavia_single_node.scala`, `trove_single_node.scala` and the two teardowns use the new forms; the teardowns still remove helper files that earlier versions wrote. The agents have to be redeployed (0.1.229) before the orchestrator reads these kinds.
- Privilege split for `openstackImage`, stage 1 (agent 0.1.230): `ApplyOpenstack` (the same operation, `apply-openstack`) now also makes and removes Glance images. `EnsureOpenstackImage` takes the name, an absolute file on the node, tags, properties, disk format, visibility and `replace`; the agent logs in as admin, finds Glance in the catalogue, leaves an active image of that name and tags with the wanted visibility, format and properties alone, and otherwise deletes the images of that name with those tags, creates the image and streams the file to it (never read whole, one hour at most), then waits up to ten minutes for it to become active. The file must exist and be a regular file, and a qcow2 file must begin with `QFI`; both are checked before anything is deleted. `RemoveOpenstackImage` deletes the images of a name that carry the tags. New read `openstack_image` (`exists`, `matches`). A role's `paths` now limit the image file of `ApplyOpenstack`, as they limit copy, and `access.yaml` accepts `paths` on a role that has `observe`, `apply-files`, `apply-access` or `apply-openstack` (it needed `copy`, `check-file` or `fetch` before). Stage 2 (the orchestrator and the manifests) follows. The Go protobuf code has to be regenerated with `make -C agent-go gen`.
- Privilege split for `openstackImage`, stage 2 (the orchestrator): `openstackImage` and `absentOpenstackImage` are one typed resource, read by the `openstack_image` probe and changed through `ApplyOpenstack`; no helper file `orphera-image-<name>` is written any more, and an agent older than 0.1.230 gets the Python from the command line (no heartbeat; the admin password is on its command line). `absentOpenstackImage` now takes the Keystone URL, admin password, CA and tags. A role's `paths` limit the image file, so `paths` now also applies to a role that has only `apply-openstack`. The file check before any deletion is new: a missing file, a non-regular file or a qcow2 without its magic fails before the old image is removed. `trove_guest_image.scala`, `trove_guest_image_teardown.scala` and `octavia_single_node.scala` use it; the octavia download no longer skips on an image already in Glance. Redeploy the 0.1.230 Go agent to the nodes involved first. Lab verified on tst23 with `manifests/norun_image_lab.scala` (the roles `norun` and `norunimage`).
- Privilege split, `waitForHttp` and `waitForPort` (agent 0.1.231): both are one typed resource (`wait[label]`) instead of a `command`. The agent reads one try (`http_answer`: status codes, CA, `resolve`, body text, several URLs, no redirects, only yes/no, the code and a reason come back; `tcp_port`), the orchestrator repeats it every `interval` seconds until it answers or `timeout` is up, with `consecutive` answers in a row; so a role with only `observe` can wait, and the 24 manifests that use them need no `run` for the wait. An agent older than 0.1.231 reports `FAILED: the node did not say` for these steps, so redeploy the Go agent first (an agent with no ObserveNode runs the old shell loop). `waitForHttp` now refuses a body text that is not printable ASCII. `waitForRabbitmq` is unchanged (it still runs `podman exec`). Not run in the lab yet.
- Privilege split for the container kinds, agent 0.1.226: a new agent call `ApplyContainers`, its own policy operation `apply-containers`, removes a container (`podman rm -f`), removes an image (`podman rmi -f`) and pulls an image (three tries, fifteen seconds apart, with the hint in the message of a failure) by running `podman` itself with fixed argument lists, no shell; what is not there, or a node without podman, is not an error for a removal, and an image the node already has is not pulled. The reads are `ObserveNode` kinds `container` and `container_images` (which of the images the node has and lacks). `absentContainerUnits`, `absentContainerImage` and `pullImages` are now the typed resources `ContainerAbsent` and `ContainerImages` instead of commands, and the `systemctl daemon-reload` after a removed unit file is the new typed resource `SystemdReload`, which runs, through the agent's `ApplySoftware`, only when something that notifies it changed. A name or image reference that starts with a hyphen or has a space or quote is refused when the description is built. An agent that answers UNIMPLEMENTED gets the scripts it ran before. Both agents implement it; `orphera issue-policy` will not place a policy naming `apply-containers` on an agent older than 0.1.226. `warmImageCache` is still a command. Run on the lab (tst6, agent 0.1.226+go, 2026-11-30): `keystone_teardown --check` reports the container, image and reload steps as would change through the typed probes; with `container_kinds_pull.scala` and `container_kinds_remove.scala` (a small image, `quay.io/libpod/alpine:latest`, and a created container `orphera-scratch`) the pull was would change, changed, then unchanged; the container and the image were each would change, changed (through `ApplyContainers`), then unchanged, and podman shows neither afterwards. Not yet run: the real `keystone_teardown` and a role with `apply-containers` and no `run`. The Go protobuf code has to be regenerated with `make -C agent-go gen`.
- Privilege split for `rabbitAccount`, agent 0.1.225: a new agent call `ApplyRabbit`, its own policy operation `apply-rabbit`, makes or removes a RabbitMQ vhost and its user on the broker that runs as the container `rabbitmq` by running `podman exec rabbitmq rabbitmqctl ...` itself with fixed argument lists (no shell); names are letters, digits, underscores, hyphens and dots and do not start with a hyphen, the default vhost `/` is never made or removed, and the password is never in an error message. The two reads are `ObserveNode` kinds `rabbit_account` (vhost there, user authenticates, full permissions) and `rabbit_exists` (a node with no running broker has neither). `rabbitAccount(...)` and `absentRabbitAccount(...)` are now a typed resource and no longer a `command`; an agent that answers UNIMPLEMENTED gets the script it ran before, and is read with the same guards as scripts. Both agents implement it; `orphera issue-policy` will not place a policy naming `apply-rabbit` on an agent older than 0.1.225. The password is an argument to `rabbitmqctl` inside the container, as it was in the script. Go `TestApplyRabbit*`, `TestObserveRabbit*`, `AgentTypedCheck`, `AccessPolicyCheck` and `ApplyCheck` cover it. Run on the lab (tst10, agent 0.1.225+go, 2026-11-29): `nova_rabbitmq --check` unchanged through the typed `rabbit_account` probe; after setting a wrong password with `rabbitmqctl change_password`, `--check` said it would change, the run changed it through `ApplyRabbit`, and the next check was unchanged. Not yet run: the removal side (`absentRabbitAccount`) and a role with `apply-rabbit` and no `run`. The Go protobuf code has to be regenerated with `make -C agent-go gen`.
- Privilege split for `sqlDatabase`, stage 2: `sqlDatabase(...)` and `absentSqlDatabase(...)` are now a typed resource (`SqlDatabase`) and no longer a `command`, so a role with `apply-database` (and `observe`, `facts`) can apply and check them without `run`. A present one is read by the agent's `sql_login` (a real login as the user through `via` to every database) and made by `ApplyDatabase`; a gone one is read by `sql_exists` and dropped by `ApplyDatabase`. An agent that answers UNIMPLEMENTED (older than 0.1.224) gets the same statements as the script it ran before, and is read with the same guards as scripts, so nodes that have not been upgraded behave as before. One difference: a server that cannot be queried when something is to be removed is now reported as a resource that could not be read, rather than running the drop to fail with MariaDB's own message. `ApplyCheck` covers the probes, the typed changes, both fallbacks and the names. Run on the lab (tst3, agent 0.1.224+go, 2026-11-29): `keystone_database --check` unchanged through the typed `sql_login` probe; after setting a wrong password on the node, `--check` said it would change, the run changed it through `ApplyDatabase`, and the next check was unchanged; `keystone_teardown --check` said the database and user would be removed (`sql_exists`). Not yet run: a role with `apply-database` and no `run`, and the real teardown.
- Privilege split for `sqlDatabase`, stage 1 (agent only, 0.1.224): a new agent call `ApplyDatabase`, its own policy operation `apply-database`, creates or drops the databases and the user of a MariaDB node by running the `mariadb` client itself as root over the unix socket with a fixed argument list and the SQL on its standard input, so no shell is involved; names are letters, digits and underscores, the user is `'user'@'%'`, the call stops at the first failure and a password is never in an error message. The two reads the shell guards made are now `ObserveNode` kinds: `sql_exists` (any of the databases or the user is there; a server that cannot be queried is an error, not "no") and `sql_login` (a real login through an address to every database; a failed login is "no"); `Observation` gains `args`, so the password travels in the request and in `MYSQL_PWD`, not in an argument list. Implemented in the Go and the Scala agent; `orphera issue-policy` will not place a policy naming `apply-database` on an agent older than 0.1.224. Go `TestApplyDatabase*`, `TestObserveSQL*`, `AgentTypedCheck` and `AccessPolicyCheck` cover it. The orchestrator does not use it yet (stage 2). The Go protobuf code has to be regenerated with `make -C agent-go gen`.
- Compile check for the manifests (it found `manifests/WebBaseline.scala` ending without `.build`, so it never made a playbook; fixed): `utils/check-manifests.sh` (`make check-manifests`) compiles every file in `manifests/` the way `orphera apply` does when it runs one, in parallel and one file per compiler run, and fails with the compiler's message for each that does not compile. A manifest is compiled only when it is run, so a mistake (a name defined twice in `kolla_build.scala`, fixed in fb04ed3) stayed hidden until someone ran it. `make check-manifests-test` tests the script with a stand-in compiler and runs in CI, where the real check follows the sbt tests. Not run here (no sbt); needs `make check-manifests` once on scala0.
- Group 3, certificates (4 of 4, rest): `mutualTlsCertificates(label, dir, passphrase)` makes Octavia's two passphrase-protected CAs and its client certificate (the key passphrase is passed to `openssl` in the environment, not on its command line), made again only when a file is missing, the passphrase no longer opens a CA key or the client certificate no longer verifies; `copyForImageUser(label, image, dir, files)` copies files into a directory owned by the user a container image runs as. `octavia_single_node.scala` and `skyline_single_node.scala` use them. That finishes the certificate group: no shell is left for certificates. Changed behaviour: the files are made under umask 077, so none is readable by others even while it is being written (it was made with the default umask and fixed afterwards), and the unchanged test also requires the client certificate to verify against the client CA. Not compiled or run here; needs `make fmt`, `make test` and a run of both playbooks.
- Group 3, certificates (4 of 4, first part; the allowed commands drop to 301): `contentStamp(label, stamp, paths)` keeps the `sha256sum` of some files and is `changed` when one differs, so a service that reads a certificate only at start is restarted when it is renewed; `bindRndcKey(label, path, name, algorithm)` makes the BIND/rndc key file once (mode 0600, random 256-bit secret, never remade while the file exists). `keycloak_single_node.scala` (the certificate stamp) and `designate_single_node.scala` (the rndc key) use them; the Keycloak stamp file keeps its old format, so an existing stamp stays current. Still shell: Octavia's passphrase-protected CAs and Skyline's copy of the certificate for the user the image runs as. Not compiled or run here; needs `make fmt`, `make test` and a run of both playbooks.
- Group 3, certificates (3 of 4): `x509Request(label, key, csr, commonName, ...)` makes a private key once and a certificate request for it (made again when missing or not for the key), and `x509Sign(label, csr, cert, caCert, caKey, dnsNames, ipAddresses, ..., subCa)` signs a request with a CA on the node, and signs again when the certificate is not for the request's key, no longer verifies, lacks a name or has less than `renewDays` left; with `subCa` it makes a sub-CA certificate (`pathlen:0`). `dashboard_tls.scala`, `keycloak_tls.scala` and `k8s_cert_manager.scala` use them in their request and sign stages, and `requirePaths` for the check that the CA key exists; the stages are descriptions run with `Task.Apply`. `x509Certificate` shares its name checks with them. Changed behaviour: the Kubernetes sub-CA certificate, which was kept whatever happened, is now signed again when the sub-CA key was remade, so the ClusterIssuer follows the new key; the request is kept while its key is, where a lost request used to remake the key too. The allowed commands drop to 303. Not compiled or run here; needs `make fmt`, `make test` and a run of the three playbooks, then again.
- Group 3, certificates (2 of 4): `x509Ca(label, dir, commonName)` makes a test CA (`ca.key` mode 0600 and `ca.crt`) once, and fails without touching anything when only one of the two files is there. `x509Certificate(label, key, cert, caCert, caKey, commonName, dnsNames, ipAddresses, days, renewDays)` makes a server key and a certificate signed by a CA on the same node, and makes them again when the certificate no longer verifies, is not for the key, lacks one of the names, or has less than `renewDays` left. `keystone_single_node.scala` uses both in place of its two scripts. The certificate is now checked on every run, so a changed node address or an expiring certificate is put right (it was made once and never looked at again); a new certificate changes the chain, which restarts Keystone. The CA is never changed. The allowed commands drop to 309. Not compiled or run here; needs `make fmt`, `make test` and a run of `keystone_single_node`, and then of `dashboard_tls`, `keycloak_tls` and the services that trust the CA, to see that nothing is reissued that should not be.
- Group 3, certificates (1 of 4): `certificateChain(label, cert, ca, chain, key, caCopy, chainMode)` writes a certificate followed by its CA as a chain, checks that the certificate verifies against the CA and, with `key`, that it is that key's certificate (a mismatch fails the step and leaves the old files), and `trustedCa(label, ca, name)` adds a CA to the system trust store on Debian-family and Red Hat-family hosts. `keystone_single_node.scala` (chain and trust store), `dashboard_tls.scala` and `keycloak_tls.scala` (the install stage, now a description run with `Task.Apply`, which also trusts the CA on Keycloak's host) use them in place of their scripts. The allowed commands drop to 311. Not compiled or run here; needs `make fmt`, `make test` and a run of `keystone_single_node`, `dashboard_tls` and `keycloak_tls`.
- Group 3, apt repository and download: four kinds in the apply DSL. `pythonVenv(label, path, packages, binary, upgrade, indexUrl, verify)` makes a virtualenv and installs packages into it (from a local index when given). `gitCheckout(label, url, path, branch)` makes a shallow clone of one branch, left alone once there. `requirePaths(label, paths, hint, directories)` fails naming the files or directories that are missing, and changes nothing. `pythonPackagesInImage(label, image, target, packages, module)` installs packages with a container image's own Python into a directory. Used by `kolla_build.scala` (devpi, and kolla-build through devpi, now after a `devpi answers` wait in place of the script's own loop), `trove_guest_image.scala` (diskimage-builder, the Trove source, and a check of the three elements, three steps in place of one script), and `skyline_single_node.scala` (PyMySQL, and the check that the certificate files are there). The allowed commands drop to 314. `magnum_single_node.scala`'s driver install and node image download stay commands: the first runs a script inside two images, the second chooses an image from a manifest. `horizon_single_node.scala` and `keycloak_single_node.scala` have the same certificate-files check and could use `requirePaths` next. Not compiled or run here; needs `make fmt`, `make test` and a run of the three descriptions.
- Group 3, waits: `waitForHttp` takes `alsoUrls` (any of the URLs answering counts) and `consecutive` (that many answers in a row, one `interval` apart), and `waitForRabbitmq(label, container, timeout, interval, hint)` waits for `rabbitmq-diagnostics -q check_running` in a container. `rabbitmq_single_node.scala` and `rgw_single_node.scala` use them in place of their wait scripts (RGW: `/info` or `/swift/info` three times in a row). The allowed commands drop to 319. `skyline_single_node.scala`'s `login-check` step stays a command: it runs a helper that logs in, which is not a wait. Not compiled or run here; needs `make fmt`, `make test` and a run of both descriptions.
- Group 3, container and unit absent: `absentContainerUnits` now accepts a unit with no container (an empty container name) and `extraContainers`, containers with no unit of their own. `kolla_build_teardown.scala` (registry and devpi), `octavia_teardown.scala` (four containers and the health manager port unit, whose helper file is now removed with `absentFile`) and `skyline_teardown.scala` (the skyline container and the bootstrap one) use it in place of their stop scripts. A container that cannot be removed now fails its own step. The allowed commands drop to 321. Not compiled or run here; needs `make fmt`, `make test` and a teardown and second run of the three.
- Group 3, container image: `warmImageCache(label, port, repositories, tag)` in the apply DSL fills a pull-through registry cache on the node: each repository is pulled at the tag through `localhost:<port>` and the node's own copy removed, only when the registry's catalog does not list all of them. `kolla_cache.scala` uses it in place of its own script. The allowed commands drop to 324. Not compiled or run here; needs `make fmt` and `make test`.
- Group 3, container image: `absentContainerImage(label, image)` in the apply DSL removes a container image with `podman rmi -f` only when podman is installed and has it. `glance_teardown.scala` and `keystone_teardown.scala` use it in place of their own `podman rmi` command and `imageExists` guard. The allowed commands drop from 327 to 325. Not compiled or run here; needs `make fmt` and `make test`.
- `docs/COMMAND-CONVERSION-PLAN.md` and `docs/command-conversion.xlsx`: the forecast of apply descriptions with no `command` left (35 after groups 1 to 3, 53 after group 4) is replaced by the measured figure, 1 of 84. The kinds built in groups 3 and 4 are helper scripts with guards, so they are still `command` resources and a description that uses one still needs `run`; the plan now says so and names the four kinds that would free the most descriptions if they were made agent actions.
- Groups 1 and 4 are closed: the last 11 steps of group 1 (YAML playbook steps, restarts in rolling upgrades, one `mv`, one demo step) are moved to group 6 as well, and the plan has no step open. Before that, group 4 was closed: the 35 steps that were left (guarded product helpers, the KVM actions and provisioning scripts, the YAML twins of converted Ceph playbooks, the RGW restart and the Octavia port plug-in) are moved to group 6, "stays a command", in `docs/COMMAND-CONVERSION-PLAN.md`, the CSV and the spreadsheet. The legacy `.yaml` Ceph playbooks are kept, since `ceph.sh`, `utils/cmd` and `ansible-compare/` refer to them and they show the YAML form.
- `k8s_alertmanager.scala` no longer sends a test alert (and so a mail) on every run. It now checks that Alertmanager runs the new configuration; set `ORPHERA_ALERT_TEST=1` to also send the test alert and check the e-mail counters.
- CI runs on pushes to `main` and on pull requests only, not on every branch push: branch pushes made without scalafmt failed the format check and sent a failure mail each time. A merge to `main` is still checked.
- `nova_compute_teardown.scala` removes the nova-compute and Open vSwitch agent containers and units with `absentContainerUnits` and the bridges `br-provider` and `br-int` with `absentOvsBridge`, in place of one shell script. The warning about libvirt domains that are still defined is its own step (`warn that libvirt domains are still defined`), which runs only before the first removal. Removing the bridges now fails the step on an error instead of continuing. The removal of the node's Nova service and Neutron agents stays a command. 2 steps converted, 1 added.
- `k8s_monitoring.scala` turns off the kube-prometheus-stack rule `KubeAggregatedAPIDown` (`defaultRules.disabled`), which sent a warning and its RESOLVED message each time metrics-server was briefly unavailable. `KubeAggregatedAPIErrors` stays. Roll it out with `orphera cluster-playbook manifests/k8s_monitoring.scala`.
- Designate moves to `orphera apply`, tenth after Keystone, Glance, Placement, Nova, Neutron, Cinder, Heat, Horizon and Barbican: `designate_database.scala` (tst3), `designate_rabbitmq.scala` (tst10) and `designate_single_node.scala` (tst16: the five services and BIND9), applied in that order, and `designate_teardown.scala`. Each service has its own `designate.conf` (a secret file), CA copy and `config.json` in its Kolla directory (the shared `/etc/kolla/designate` copy directory is gone); the API's Apache vhost and `config.json` and BIND9's `config.json` (path of `named`, name of its user) are generated into a temporary directory and compared with the installed files. The rndc key is made once in BIND9's directory and copied to the worker's when it differs, so a re-run never replaces it. `designate-manage database sync` is skipped while its stamp matches and the `pools` table can be read; the default pool is loaded by `pool update` once central is up (skipped while the stamp of `pools.yaml` matches and the pool is in the database), the worker and mdns start after it and are restarted when a later change of `pools.yaml` loads it again, which replaces the playbook's unconditional restart of both. Designate is registered in Keystone before the units start, skipped while the helper's new `registered` check passes. The last steps check that the API and BIND9 answer and that the API accepts an admin token; the zone and record cycle stays in `test_designate.sh`, which tears Designate down first and asserts that a second run changes nothing. Run on the lab (tst3, tst10, tst16, 2026-11-19): `test_designate.sh` 17 of 17. All six units active, the version document answers on 9001, a protected path refuses a request without a token, zones listed with an admin token, BIND9 answers on 10.10.5.28:53, rndc reaches BIND9 with the shared key, mdns listens on 5354, a zone and an A record made through the API reach ACTIVE and BIND9 answers for the record, no test zone left, the catalog lists dns; second run 0 changed, 60 unchanged, and a zone still goes through afterwards. The first check run on the node set up by the old playbook showed designate.conf changing mode 0600 to 0640 in each service directory (the description writes 0640 root:root, as for the other services).
- nova_compute moves to `orphera apply`, eleventh after Keystone, Glance, Placement, Nova, Neutron, Cinder, Heat, Horizon, Barbican and Designate: `nova_compute.scala` (tst17 and tst18, applied in parallel; each node's host name and management address come from the inventory's `cluster_ip`), `nova_compute_discover.scala` (tst14: `nova-manage cell_v2 discover_hosts`, skipped while `cell_v2 list_hosts` names both hosts, retried for a minute after the services register) and `nova_compute_teardown.scala`. Each guard tests what its step makes: libvirtd's socket mode and settings, the libvirt secret's value, enp2s0 having no address in the kernel or in netplan, br-provider with its port, the OVS manager and the bridge being up, Keystone's CA compared as a certificate and the images' tools. `nova.conf` and `neutron.conf` are secret files (0640 root:root), one per Kolla service directory, with the CA copy and `config.json`; a change restarts only that service. The agent starts before nova-compute. The helper `orphera-compute-api` gains `known <host>` and `unregister <host>`, which the teardown uses (best effort) to remove the node's nova-compute service and Neutron agents after the units stop. `ceph_key_rotation.scala` now runs `nova_compute` through `orphera apply`. Run on the lab (tst17, tst18, tst14, 2026-11-19): `test_nova_compute.sh` 29 of 29. Units and libvirtd active on both nodes, /dev/kvm, libvirt answers, enp2s0 address-less and a port of br-provider, enp1s0 keeps its address, both nova-compute services up and both OVS agents alive, both hypervisors listed and mapped into cell1, Nova and Neutron still healthy, a CirrOS instance booted on KVM and took 10.10.6.208 by DHCP; second run of both descriptions 0 changed (44 unchanged on each node). The first check run on the nodes set up by the old playbook showed, on each, the two configs and the helper changing, the OVS agent and nova-compute being restarted, and the steps for br-provider and Keystone's CA running; after that run the nodes were stable.
- kolla_build moves to `orphera apply`, twelfth after Keystone, Glance, Placement, Nova, Neutron, Cinder, Heat, Horizon, Barbican, Designate and nova_compute: `kolla_build.scala` (tst21) and `kolla_build_teardown.scala` are descriptions. Each step has a guard that tests what it makes: the packages, the registry image, the config files, the devpi and kolla-build installations (a path they create), the tarballs and base image being cached, and the three services answering; the registry, devpi and nginx are services restarted only when their unit or config changes. `/etc/kolla-build/images.txt` is written once and never again. The teardown keeps the cached data unless `KOLLA_BUILD_PURGE=yes` is set in the environment of the run. Run on the lab (tst21, 2026-11-19): `test_kolla_build.sh` 8 of 8, then `BUILD=1 test_kolla_build.sh` 11 of 11: the registry, devpi and the source server answer, the base image and the checksum list are cached, kolla-build is installed, a repeat of `sources refresh` downloads nothing, keystone was built from the cached sources (about 8 minutes) and pushed, a node pulled it from tst21, and a second run changed nothing (33 unchanged). tst21 had been set up by the earlier playbook, so the first check showed only two changes: the helper's project list, which now also has octavia, magnum, ceilometer, aodh and trove (the old helper stopped at manila), and the step that fetches the tarballs for them and ran on the apply.
- kolla_cache moves to `orphera apply`, thirteenth after Keystone, Glance, Placement, Nova, Neutron, Cinder, Heat, Horizon, Barbican, Designate, nova_compute and kolla_build: `kolla_cache.scala` (tst9: podman and curl, the registry image, the data directory, the unit, a wait for the API and the pre-pull of keystone through the cache) and `kolla_cache_teardown.scala` are descriptions, each step guarded by what it makes (the pre-pull is skipped while the registry's catalog lists the image). The new `test_kolla_cache.sh` did not exist before. Run on the lab (tst9, 2026-11-19): `test_kolla_cache.sh` 6 of 6. tst9 had the packages and the registry image but no cache directory or unit, so the first run created them from nothing: unit active, the registry answers, the catalog lists `openstack.kolla/keystone`, the cache holds data, tst6 pulled the Keystone image through the mirror, and a second run changed nothing (8 unchanged).
- Skyline moves to `orphera apply`, the first of the services outside the original list: `skyline_database.scala` (tst3, new: it was a stage), `skyline_single_node.scala` (tst13) and `skyline_teardown.scala`, applied in that order after `dashboard_tls.scala`. The node description no longer makes the TLS certificate when it is missing: it starts with a check that `dashboard_tls.scala`'s files are in `/etc/orphera/tls` and fails with that message otherwise, as Horizon does. Each step has a guard that tests what it makes: the image, Keystone's CA compared as a certificate each run (a changed one also updates the bundle the container mounts, so the service restarts), the copy of the certificate and key (compared with `/etc/orphera/tls` and owned by the image's user), the PyMySQL driver, the Keystone user (a token as `skyline`), the migrations (a stamp of the step and the image, and tables in the database read with the image's own Python), a restart when the catalog's public endpoints change, and the console and login checks. `skyline.yaml` is a secret file that notifies the service. The helper gains `registered`, and the teardown uses it to remove the Keystone user before stopping the container. Run on the lab (tst3, tst13, 2026-11-19): `test_skyline.sh` 10 of 10. The unit active, the console answers on 9999 over HTTPS with the certificate verified, Horizon still answers, the API docs answer, a protected path refuses a request without a session, the admin login works, the skyline database has tables, the container reads a CA bundle with the Keystone CA; second run 0 changed, 26 unchanged, and the login still works. The first check run on the node set up by the old playbook showed the steps for Keystone's CA, the certificate copy, the Keystone user and the migrations running and the helper changing; the service was restarted once for the CA and the copy.
- RGW moves to `orphera apply`: `rgw_single_node.scala` (tst0) and `rgw_teardown.scala` are descriptions. The restart decision keeps the playbook's hash of the service spec, the options and `/var/lib/orphera/rgw-keystone-state`, and the same text is now the guard of the step (the hash equals the one last applied and the orchestrator lists the daemon as running), so a repeated run neither restarts the daemon nor runs `ceph config set` again. The other steps are guarded too: Keystone's CA compared as a certificate, the registration (the helper gains `registered`, a read-only check of the user and the endpoints), and the Swift and S3 round trips, each skipped while it works. `RGW_PURGE_POOLS=yes` still deletes the pools in the teardown. Fixed on the way: `rgw_keystone_api_version` is no longer an RGW option in Ceph 20 (the cluster is on v20.2.5), and `ceph config set` refused it with `unrecognized config option`, so the playbook could not have run on this cluster as it stands; the option is gone from the list and the step clears an old copy from the configuration database. Run on the lab (tst0, 2026-11-19): `test_rgw.sh` 10 of 10. The orchestrator lists the daemon as running, RGW answers on 8080, the catalog lists object-store and s3, a Swift request with an invalid token is refused, a container and an object made with a Keystone token and a bucket and an object made with EC2 credentials are read back and deleted; second run 0 changed, 12 unchanged, and both APIs still work. The daemon was already running from the old playbook; the first run failed at the option above after the CA, helper and registration steps had run, and the run after the fix restarted the daemon once (the Keystone state had changed).
- Trove moves to `orphera apply`: `trove_database.scala` (tst3) and `trove_rabbitmq.scala` (tst10), both new (they were stages), `trove_single_node.scala` (tst25) and `trove_teardown.scala` (tst25, tst10, tst3) are descriptions, and `test_trove.sh` applies the three in that order and asserts that a second run of `trove_single_node.scala` changes nothing. The three units, their Kolla directories, the Keystone CA copies and the helper are declared; the helper gains `registered` and `mgmt-ready` (read-only checks) so the registration and the guest network, security group and keypair are skipped while they are in place. trove.conf holds the ids of the guest network and security group, so the file with placeholders is a secret file and a command fills them in from `/var/lib/orphera/trove/mgmt.json` and writes the result to `/etc/kolla/trove` (`trove_guest_image.scala` mounts it from there) and to each service directory, skipped while all of them already match. `trove-manage db_sync` is skipped while its stamp matches and the `datastores` table exists. The teardown removes the guest security group and keypair through the helper before it removes the helper. Not yet run on the lab.
- The Trove guest image moves to `orphera apply`: `trove_guest_image.scala` (tst21: the build tools, diskimage-builder and the Trove elements, Keystone's CA, the image build, the Glance upload and the flavor `orphera.trove`) and `trove_datastore.scala` (tst25, new: the helper and the registration of the mysql datastore) are descriptions, and so is `trove_guest_image_teardown.scala` (tst25, tst3, tst21). The build is skipped while the image file exists, the upload while an active image with the tags `trove` and `mysql` is in Glance, the flavor while it exists, and the datastore while the Trove API lists it with the chosen version as its default; the image helper gains `image-ok`, `flavor-ok` and `exists` (read-only). `TROVE_REBUILD_IMAGE=1` still builds and replaces the image, on every run for as long as it is set. `test_trove_guest.sh` applies both descriptions, makes a real database instance as before, and asserts that a second run of both changes nothing. Not yet run on the lab.
- Telemetry moves to `orphera apply`: five descriptions replace the cluster playbook, applied in this order: `telemetry_database.scala` (tst3), `telemetry_rabbitmq.scala` (tst10, the `aodh` and `ceilometer` vhosts and users), `telemetry_prometheus.scala` (tst7, the scrape job), `telemetry_compute.scala` (tst17 and tst18, the Ceilometer compute agent with its host name filled in per node) and `telemetry_single_node.scala` (tst24: ceilometer-central, aodh-evaluator, aodh-notifier and aodh-api behind Apache). `telemetry_teardown.scala` is a description over all six nodes, and `test_telemetry.sh` applies the five and asserts that a second run of each changes nothing. The helper gains `registered` and `exporters-up` (read-only checks), so the registration is skipped while it holds, and the last two steps (the three exporters up in Prometheus, and the two PromQL alarms reaching `alarm` and `ok`) run only when they do not already hold; the alarm round trip is its own guard. `aodh-dbsync` is skipped while its stamp matches and the `alarm` table exists. The Prometheus description writes the job file, adds the `scrape_config_files` line only when it is missing, has promtool check the configuration, and restarts Prometheus only when one of them changed. The step that printed where the evaluator looks for Prometheus is gone. Run on the lab (2026-11-19): `test_telemetry.sh` 22 of 22. The compute agents on tst17 and tst18 were restarted once (the new files are mode 0640 and the polling file differs from the playbook's), Prometheus was left alone, and the three exporters are up in Prometheus, two PromQL alarms reach `alarm` and `ok`, the catalog lists `alarming` and `prometheus`, and the second run of all five descriptions changed nothing (49 unchanged on tst24). The first run on tst24 failed at the image pull: podman's overlay store was corrupt (`overlay/l` was a symlink, not a directory), nothing ran in podman there, and after `podman system reset` (it fell back to deleting the store by hand) the pulls, `aodh-dbsync` and the four units went through. The instance metrics are still not seen (no VM runs on the compute nodes); `telemetry_teardown.scala` has not been run.
- Manila moves to `orphera apply`: four descriptions replace the cluster playbook, applied in this order: `manila_database.scala` (tst3), `manila_rabbitmq.scala` (tst10), `manila_ceph.scala` (tst0: the filesystem `cephfs`, the NFS cluster `manila`, waits for an active MDS and for NFS-Ganesha on 2049, and the cephx user `client.manila`) and `manila_single_node.scala` (tst22: scheduler, share service and API). `manila_teardown.scala` is a description over all four nodes (CephFS and the NFS cluster stay unless `MANILA_PURGE_CEPH=yes`), and `test_manila.sh` applies the four and asserts that a second run of each changes nothing. Each Ceph step asks the cluster before it acts, and `client.manila` is imported only when its key or capabilities differ, so a key rotated by `ceph_key_rotation.scala` is applied by running the description again (the rotation script now applies `manila_ceph` and `manila_single_node`). Each service has its own `manila.conf` (a secret file), CA copy and `config.json` in its Kolla directory; the API's Apache vhost and `config.json`, which depend on the image, are generated into a temporary directory and compared with the installed ones. `ceph.conf` of the share service takes the monitors' addresses from `inventory.yaml` and is a declared file together with the keyring. The helper gains `registered`, `services-up` and `share-type-ok` (read-only checks); the registration, the share type and the share round trip (a share made, mounted over NFS, written, read back and deleted) run only while they do not hold. `manila-manage db sync` is skipped while its stamp matches and the `shares` table exists. Lab result (2026-11-20): `test_manila.sh` passed 19 of its 20 checks on the first run (scheduler, share service and API active, the API answers and refuses a request without a token, both services report up, the share type exists, a share is made, mounted over NFS, written, read back and deleted, no test mount left, catalog, RabbitMQ vhost, CephFS, NFS cluster and the `client.manila` capability); the twentieth, a second run of `manila_ceph` changing nothing, failed because the guard of the NFS cluster step compared whole lines and never matched, so the step ran again each time (harmless). The guard now matches the name as a word, and two runs of `manila_ceph` then changed 0 and 0. The second runs of `manila_database`, `manila_rabbitmq` and `manila_single_node` changed nothing, and a share still round-tripped afterwards. The teardown has not been run.
- Magnum moves to `orphera apply`: `magnum_database.scala` (tst3) and `magnum_rabbitmq.scala` (tst10), both new (they were stages), `magnum_single_node.scala` (tst23) and `magnum_teardown.scala` (tst23, tst10, tst3) are descriptions, and `test_magnum.sh` applies the three in that order and asserts that a second run of each changes nothing. `capi_management_cluster.scala` stays a cluster playbook and is applied first. The two Kolla containers, their units, the Keystone CA copies, each service's `magnum.conf` (a secret file), kubeconfig copy and `config.json`, and the helper are declared; the Cluster API driver is installed again when its stamp (the install script, `MAGNUM_CAPI_HELM_SPEC` and the two images) changes or its import fails, and both services restart; `magnum-db-manage upgrade` is skipped while its stamp matches and the `cluster_template` table exists. The helper gains `registered`, `resources-ok` and `template-ok` (read-only checks), so the Keystone registration, the flavor and key pair, the node image (`image-present`) and the cluster template are skipped while they are in place. The test cluster, which takes 15 to 40 minutes, is made again only when a stamp of the configuration, the driver and the image choice changes (`/var/lib/orphera/magnum/cycle.stamp`); `test_magnum.sh` makes one more by hand. The image is fetched and uploaded in two steps (the download and its checksum, then the Glance upload), each printing a line every 20 seconds, so a resumed run continues from the file already downloaded and a long silent call does not lose its connection to the agent. The Kubernetes node image file is named by its version (`k8s-image-<version>.qcow2`), and a kept file that fails its checksum is downloaded again (the first lab run stopped on a file from an earlier version). Run on the lab (2026-11-20, after Octavia was applied): `test_magnum.sh` passed 17 of 17, including a cluster that was created, whose Kubernetes API answered with its version, and that was deleted (about 15 minutes); a second apply changed 0, 44 unchanged. The first test cluster could not finish before Octavia was registered, because Cluster API needs a `load-balancer` catalog entry even to delete a cluster. The teardown has not been run.
- Octavia moves to `orphera apply`: `octavia_database.scala` (tst3) and `octavia_rabbitmq.scala` (tst10), both new (they were stages), `octavia_single_node.scala` (tst19) and `octavia_teardown.scala` (tst19, tst10, tst3) are descriptions, and `test_octavia.sh` applies the three in that order and asserts that a second run of each changes nothing. The four Kolla containers, their units and Keystone's CA copies are declared; `octavia.conf.in` is a secret file and a command fills it in from `ids.env` (the ids of the amphora network and security group and the address of the health manager's port, which exist only after the Neutron plumbing), skipped while the result is the installed file, with each service's copy, the certificates and `config.json` compared with it. The o-hm0 plug-in script and unit are declared files and plugging is skipped while o-hm0 has the port's address and MAC on `br-int`. The helper gains `registered`, `plumbing-ok` and `hm-active` (read-only checks), so the Keystone registration, the amphora network, groups, flavor and port, and the wait for the port are skipped while they are in place. The amphora image is downloaded and uploaded in two steps with a heartbeat (a line every 20 seconds). `octavia-db-manage upgrade head` is skipped while its stamp matches and the `load_balancer` table exists. The load balancer test boots an amphora, so it is made again only when a stamp of the configuration, the plug-in script, the image address and the server CA changes (`/var/lib/orphera/octavia/cycle.stamp`). The Keystone CA copy on tst19 is refreshed when Keystone presents another CA. Run on the lab (2026-11-20): `test_octavia.sh` passed 18 of 18, including a load balancer that answered an HTTP request through its amphora and a second one after the second apply. The first run found two faults, both fixed: an `o-hm0` left from an earlier install had another port's `iface-id` and the Open vSwitch agent never wired it (the port stayed DOWN), so the plug script now recreates `o-hm0` in that case and flushes stale addresses; and a unit skipped after a failed step never restarted for the refreshed Keystone CA (a restart notified by a changed copy is lost when the unit is skipped), so each unit now has a restart command with a stamp of its configuration and unit file, written after the restart. The first apply of this version restarts each unit once. The teardown has not been run.
- Keycloak moves to `orphera apply`, in three parts applied in this order: `keycloak_tls.scala` stays a cluster playbook (it checks that Keystone is ready for federation, makes the key and request on tst26, signs the certificate on tst6 and brings it back, as `dashboard_tls.scala` does for the dashboards, because a description cannot move a file between nodes), then `keycloak_database.scala` (tst3) and `keycloak_single_node.scala` (tst26) are descriptions. In the description the certificate files are checked for, `keycloak.conf` (a secret file) and the unit are declared files, the container gets its argument `start` through `Container.args`, a stamp of the certificate chain and key restarts Keycloak when `keycloak_tls.scala` renews the certificate (it reads it only at start), and the helper gains two read-only checks, `realm-ok` (the realm, client, mapper, groups, and each test user in exactly its group and able to log in by password) and `federated-ok` (the domain, project, groups and roles, identity provider, mapping rules and protocol), which guard the realm and Keystone steps; the login check is its own guard. `keycloak_teardown.scala` is a description over tst3, tst6 and tst26, and `test_keycloak.sh` applies the three parts and asserts that a second run of each description changes nothing, with the single sign-on checks for Horizon and Skyline as before. Run on the lab (2026-11-20) with `test_keycloak.sh`: 16 of 17 on the first run, the failure being a second-run guard that never passed (`federated-ok` compared a protocol field Keystone does not return); after the fix the guard returns 0 and a second apply of `keycloak_single_node.scala` changes nothing (0 changed, 20 unchanged). That run also showed Keycloak had not been restarted when `keycloak_tls.scala` issued a new certificate, so a stamp of the certificate and key now restarts it. Single sign-on through Horizon and Skyline, the federated login, the discovery document, the certificate and the refusals passed. The teardown, a build of a fresh node and a renewed certificate reaching a running Keycloak after the first run were not run.
- Barbican moves to `orphera apply`, ninth after Keystone, Glance, Placement, Nova, Neutron, Cinder, Heat and Horizon: `barbican_database.scala` (tst3), `barbican_rabbitmq.scala` (tst10) and `barbican_single_node.scala` (tst20, the API and the worker), applied in that order, and `barbican_teardown.scala`. Each service has its own `barbican.conf` (a secret file; it holds the key-encrypting key), CA copy and `config.json` in its Kolla directory (the shared `/etc/kolla/barbican` copy directory is gone); the API's Apache vhost and `config.json` are generated into a temporary directory and compared with the installed files; Keystone's CA is compared as a certificate each run. `barbican-manage db upgrade` is skipped while its stamp matches and the `secrets` table can be read as the barbican user. Barbican is registered in Keystone before the units start, and the registration is skipped while the helper's new `registered` check passes. The playbook's secret store test moved out of the description (it creates and deletes a secret, so it cannot be guarded): the last step is a check that the API accepts an admin token and reaches its database, and `test_barbican.sh` does the secret and order cycles. Heat, which shares tst20, is untouched; the teardown leaves its containers, the roles creator, observer and audit, podman and the images. `build_openstack_stack.sh` and `test_barbican.sh` use the descriptions, and `test_barbican.sh` tears Barbican down first and asserts that a second run changes nothing. Run on the lab (tst3, tst10, tst20, 2026-11-19): `test_barbican.sh` 11 of 11. Both units active, the version document answers on 9311, a protected path refuses a request without a token, secrets listed with an admin token, a secret stored, read back and deleted, the worker makes a 256 bit AES key from an order, no test secret left, the catalog lists key-manager; second run 0 changed, 30 unchanged, and a secret still round-trips. The first check run on the node set up by the old playbook showed barbican.conf changing mode 0600 to 0640 (the description writes 0640 root:root, as for the other services) and Keystone's CA being fetched again.
- Horizon moves to `orphera apply`, eighth after Keystone, Glance, Placement, Nova, Neutron, Cinder and Heat: `horizon_single_node.scala` (tst13, one container) and `horizon_teardown.scala`. The TLS certificate for the dashboards (key on tst13, request signed on tst6, certificate returned) moved out of it into `dashboard_tls.scala`, which stays a cluster playbook because a description works on one node and cannot move a file between nodes; run it first (it changes nothing while the certificate is good). The description starts with a check that the certificate files are in `/etc/orphera/tls` and fails with that message when they are not. `local_settings.py` is a secret file (it holds the session key); the certificate chain and key are copied into the Kolla directory and compared with the ones in `/etc/orphera/tls`, so a renewed certificate reaches the container; the Apache vhost and `config.json` (site-packages directory, Apache flavour and module paths read from the image) are generated into a temporary directory and compared with the installed files; the Keystone CA is compared as a certificate each run. The last step signs in as admin like a browser would and is skipped while that works. The `/etc/kolla/horizon` copy directory is gone. The teardown leaves the certificate (Skyline uses it). `build_openstack_stack.sh` and `test_horizon.sh` use them, and `test_horizon.sh` tears Horizon down first and asserts that a second run changes nothing. Run on the lab (tst3, tst13, tst6, 2026-11-19): `test_horizon.sh` first run 7 of 8, the one failure being the check from scala0, which used a Keystone CA copy left from before the Keystone rebuild (`utils/openstack-client-setup.sh` refreshes it); with the CA refreshed, the checks with `NO_APPLY=1` passed 7 of 7. The unit is active, the root leads to the login page, a static file is served, admin signs in, the dashboard is reachable over HTTPS with the certificate verified, plain HTTP on 8080 gets no dashboard, and Glance and Placement on the same node still answer. Second run 0 changed.
- Heat moves to `orphera apply`, seventh after Keystone, Glance, Placement, Nova, Neutron and Cinder: `heat_database.scala` (tst3), `heat_rabbitmq.scala` (tst10) and `heat_single_node.scala` (tst20, three containers), applied in that order, and `heat_teardown.scala`. Each service has its own `heat.conf` (a secret file), CA copy and `config.json` in its Kolla directory (the shared `/etc/kolla/heat` copy directory is gone); a service restarts only when one of its files changes. The two APIs' Apache vhost and `config.json` depend on what the image has (the WSGI script, the Apache flavour), so they are generated into a temporary directory and compared with the installed files. `heat-manage db_sync` is skipped while its stamp matches and a query as the heat user finds the `stack` table. Registration (user, stack domain and its admin, roles, two services) comes before the units start and is skipped while the helper's new `registered` check passes: tokens for the heat user and the domain admin, the roles, the admin role on the domain, and the six endpoints. The teardown removes the stack domain with every user and project in it; the roles `heat_stack_owner` and `heat_stack_user` stay. `build_openstack_stack.sh` and `test_heat.sh` use them, and `test_heat.sh` tears Heat down first and asserts that a second run changes nothing. Run on the lab (2026-11-19): `test_heat.sh` passed 15 of 15 on the first run, including both stack cycles (the second through the Keystone trust and Nova) and a second run that changed nothing.
- Cinder moves to `orphera apply`, sixth after Keystone, Glance, Placement, Nova and Neutron: `cinder_database.scala` (tst3), `cinder_ceph.scala` (tst0: the `volumes` pool and `client.cinder` with the stored key, skipped while the pool exists and the key and capabilities match), `rabbitmq_single_node.scala` (tst10) and `cinder_single_node.scala` (tst10: three containers), applied in that order, and `cinder_teardown.scala`. The RabbitMQ broker is a description of its own now (it was part of the Cinder playbook): the container's unit holds the broker password, so it is a secret file, and a last step makes sure the `openstack` user has the stored password and full permissions on `/`. `rabbitmq_teardown.scala` removes it; `cinder_teardown.scala` no longer does, so tearing Cinder down leaves the `nova`, `neutron` and other vhosts in place. Each Cinder service has its own `cinder.conf` (a secret file), CA copy and `config.json` in its Kolla directory (the shared `/etc/kolla/cinder` copy directory is gone), and the volume service its Ceph client config and keyring; a service restarts only when one of its files changes. `cinder-manage db sync` is skipped while its stamp matches and a query as the cinder user finds the `volumes` table. Registration comes before the units start and is skipped while the helper's new `registered` check passes. The helper keeps its name and path, `/usr/local/sbin/orphera-openstack-api`, and gains `registered`, `unregister` and `catalog`. The messages and comments in the other services that said to run `cinder_single_node.scala` for RabbitMQ now name `rabbitmq_single_node.scala`. `ceph_key_rotation.scala` runs `cinder_ceph` and `cinder_single_node` with `orphera apply`. `build_openstack_stack.sh` and `test_cinder.sh` use them, and `test_cinder.sh` tears Cinder down first (dropping the cinder database and deleting the `volumes` pool, so every volume is lost) and asserts that a second run changes nothing. Run on the lab (2026-11-19): `test_cinder.sh` passed 13 of 13 and the second run changed nothing. The first run failed in `rabbitmq_single_node.scala`: the restart caused by the unit file's new mode 0600 was followed by `rabbitmqctl add_user` before the `rabbit` application was running, because the wait used `rabbitmq-diagnostics ping`; it now uses `check_running`.
- Neutron moves to `orphera apply`, fifth after Keystone, Glance, Placement and Nova: `neutron_database.scala` (tst3), `neutron_rabbitmq.scala` (tst10), `neutron_single_node.scala` (tst19, four containers) and `neutron_teardown.scala`, applied in that order. The provider NIC is "done" when the netplan file has nothing to strip for it and the kernel has no IPv4 address on it (the same Python edit, now with a `check` mode), the Open vSwitch service is a `service` resource, and `br-provider` is "done" when it exists, has the NIC as a port and is up. Each service has its own `neutron.conf` (a secret file), its own .ini, `config.json` and CA copy in its Kolla directory (the shared `/etc/kolla/neutron` copy directory is gone) and restarts only when one of those changes. `neutron-db-manage upgrade heads` is skipped while its stamp matches and a query as the neutron user finds the `networks` table. Registration comes before the units start, and is skipped while the helper's new `registered` check passes. A check that the images carry `neutron-server` and the rootwrap config replaces the checks inside the old Kolla config script. The teardown also deletes `br-provider` and `br-int`. `build_openstack_stack.sh` and `test_neutron.sh` use them, and `test_neutron.sh` tears Neutron down first (dropping the neutron database, so every network, router and port is lost) and asserts that a second run changes nothing. Run on the lab (2026-11-19): `test_neutron.sh` passed 21 of 21 and the second run changed nothing.
- Nova (control plane) moves to `orphera apply`, fourth after Keystone, Glance and Placement: `nova_database.scala` (the three databases and the user, tst3), `nova_rabbitmq.scala` (the `nova` vhost and user, tst10), `nova_single_node.scala` (tst14, the four containers) and `nova_teardown.scala`, applied in that order. Each service's `nova.conf` is a secret file in its own Kolla directory (the shared `/etc/kolla/nova` copy directory is gone); the API's Apache vhost and `config.json` are generated and compared, the other three `config.json` files are plain files; each service restarts only when its own files or Keystone's CA changed. The `nova-manage` steps are skipped while their stamp matches and a query as the nova user finds cell0 and cell1 in `cell_mappings` and the `instances` tables in `nova` and `nova_cell0`. Nova is registered in Keystone before the units start, as before, and the registration is skipped while the helper's `registered` check passes. The RabbitMQ step checks the vhost, the user's password (`rabbitmqctl authenticate_user`) and its permissions. `build_openstack_stack.sh` and `test_nova.sh` use them, and `test_nova.sh` tears Nova down first and asserts that a second run changes nothing. Run on the lab (2026-11-19): `test_nova.sh` passed 19 of 19 and the second run changed nothing (after fixing a spread argument in `after()` that did not compile).
- Placement moves to `orphera apply`, third after Keystone and Glance: `placement_database.scala` (database and user, tst3, applied first), `placement_single_node.scala` (tst13) and `placement_teardown.scala` are descriptions. The Apache vhost and `config.json` are generated into a temporary directory and compared with the installed files, so the service restarts only when they differ (the old `ORPHERA_CHECK=1` mode is `--check` now). The db_sync step is skipped while its stamp matches and a query as the placement user finds the `resource_providers` table (run with the image's own Python, since `placement-manage` has no schema check); the registration is skipped while the helper's `registered` check passes; Keystone's CA is compared as a certificate only. `build_openstack_stack.sh` and `test_placement.sh` use them, and `test_placement.sh` tears Placement down first and asserts that a second run changes nothing. Run on the lab (2026-11-19): `test_placement.sh` passed 10 of 10 and the second run changed nothing.
- Glance moves to `orphera apply`, second after Keystone: three descriptions, applied in this order: `glance_database.scala` (database and user, tst3), `glance_ceph.scala` (the `images` pool and `client.glance` with the stored key, tst0) and `glance_single_node.scala` (tst13: packages, registry mirror, image pull, Keystone's CA, config, Ceph keyring, unit, and the Keystone registration). `glance_teardown.scala` is a description too. Keystone's CA is compared with the installed copy on every run, so a rebuilt Keystone is trusted again; the db_sync step is skipped only while its stamp matches and `glance-manage db check` passes; the registration is skipped while the helper's new `registered` check (a real token for the glance user, the service and the three endpoint URLs) passes. The Kolla files are written straight into `/etc/kolla/glance-api` (the old `/etc/kolla/glance` copy directory is gone). `ceph_key_rotation.scala` runs `glance_ceph` and `glance_single_node` with `orphera apply`. `build_openstack_stack.sh` and `test_glance.sh` use them, and `test_glance.sh` now tears Glance down first (it deletes the `images` pool) and asserts that a second run changes nothing. The teardowns of Keystone and Glance fail, with MariaDB's message, when the database cannot be queried, instead of treating it as nothing to remove. Run on the lab: `test_glance.sh` passed 10 of 11; the second run still changed things because the CA comparison included text that differs on every handshake, fixed (only the certificate is kept), after which `test_glance.sh` passed 11 of 11.
- The JSON in `catalogues/` is laid out over multiple lines (two-space indent, keys sorted, as before), so it can be read and diffed; each file was one line. The content is unchanged. `manifests/slim_catalogue.py` now writes it that way.
- OpenStack manifests move to `orphera apply`, one module at a time; Keystone is first. `keystone_single_node.scala` is now a description of the Keystone node (packages, registry mirror, image pull, test CA and server certificate, config files, systemd unit, service, and checks that Keystone answers over TLS and the admin can authenticate), where the init step (db_sync, fernet and credential keys, bootstrap) runs only when its inputs changed, and the service restarts only when its config, vhost, certificate chain or unit changed. The database and user on Galera are a description of their own, `keystone_database.scala` (one description cannot order its nodes), which must be applied first. `keystone_teardown.scala` is a description too. Imperative steps are `command` resources with guards. `build_openstack_stack.sh` and `test_keystone.sh` use them, and `test_keystone.sh` asserts that a second run changes nothing. Written without a Scala toolchain: not yet compiled or run on the lab.
- A path-limit refusal now reads "role 'R' may reach files only under P; X is outside" (it said "may copy, check and fetch", which was wrong for an observe or an apply). Both agents and `Policy` say the same.
- `k8s_kubeadm_config`: kubelet's `resolvConf` line is set with an apply description (`lineInFile`) instead of `sed -i`/`echo >>`, as its own task between writing the resolver file and restarting kubelet. `lustre_cluster`: SELinux permissive in `/etc/selinux/config` is a `lineInFile` description (any `SELINUX=` line is replaced, where the script changed only `enforcing`). `lustre_cluster_script` still has its `sed`. Not yet run on the lab.

### Added
- `docs/ACCESS-CONTROL-DESIGN.md`: a proposal for limits on what an authenticated caller may do: per-operator client certificates carrying a role, a policy in `config/access.yaml` enforced at the agent (read-only, files and packages, reboot, run, per node group and path), operator and role in the audit log. Not built.
### Changed
- `k8s_node_prep`, `k8s_api_vip` and `mariadb_haproxy_keepalived` set their kernel modules and sysctls (overlay, br_netfilter, the bridge and forwarding settings, `ip_nonlocal_bind`) with apply descriptions (`kernelModule`, `sysctl`) instead of shell: a node that is already right is left alone. The persisted files are now `/etc/modules-load.d/orphera-<module>.conf` and `/etc/sysctl.d/60-orphera-<key>.conf`; the files the manifests used to write are removed. `mariadb_galera_teardown` removes the new sysctl file too. Swap stays a command. Not yet run on the lab.
- Apply: a `sysctl` whose key the node does not have yet is a change, not a failure (a module before it in the description may provide it). New `ApplyPlan.orFail` for manifests.
### Added
- Declarative apply, new kinds: `sysctl` (now and in `/etc/sysctl.d`), `kernelModule` (`modprobe` and `/etc/modules-load.d`), `lineInFile` / `absentLine` (replace the first line a regular expression matches, or append; remove), `authorizedKey` / `absentAuthorizedKey`, and `mount` / `absentMount` (fstab entry and mounted state, remount when options change). In YAML: `sysctl`, `kernel_module`, `line` (with `path`, `match`), `authorized_key` (with `key`), `mount` (`device`, `fstype`, `options`, `mounted`). Each is read by the one observe script per node and shown in `--check` like the others. `ApplyCheck`: plan problems, YAML, the line edits run for real on the CI machine (replace, append with a quote in the line, remove, create), and the other kinds read in check mode. Not yet run on the lab.

### Changed
- A forwarded agent socket with no agent at the far end (logged in with the `RemoteForward` while `orphera secrets agent` was not running on the Mac) now counts as no agent: orphera notes it and decrypts with the identity on the host, a YubiKey attached there, instead of stopping with `the agent on ...: Connection reset`. ssh accepts the connection and closes it, so a connection closed before the first byte of a reply is taken as nothing answering; once the agent has begun to answer, a failure still stops the run. The agent answers `PING` with `PONG`, and the README's login check for `~/.profile` uses it: it said the agent answered whenever the socket accepted a connection. `SecretsCheck`: the forwarded socket with nothing behind it, and `PING`.
- `SecretsCheck` no longer prints the age-agent fallback note (`(age agent: nothing answers on ...; decrypting here with ...)`) during the build, which sbt showed as `[error]` though every check passed; it now checks that note instead (`AgeCipher` takes where the note goes).

### Removed
- `manifests/lustre_cluster.scala`, the fluent playbook that builds the Lustre file system, is gone: `manifests/lustre_cluster_script.scala` (the same build written as a script, which has run cleanly on the lab) replaces it, and carries its header (layout, stages, settings). Run it with `orphera playbook manifests/lustre_cluster_script.scala` instead of `orphera cluster-playbook manifests/lustre_cluster.scala`; `manifests/test_lustre.sh`, the comments in `config/` and `inventory.yaml`, and the README say so too.


## [0.1.210] - 2026-11-16

New: declarative apply (`orphera apply`, in Scala or YAML: files, directories, symlinks, commands, packages, services, users and groups; the cache servers and clients now described this way), the secret store on YubiKeys with `orphera secrets agent` for a key on another machine, scripts as plain Cats Effect (`OrpheraScript`), the Ceph upgrade to Tentacle and the cephx key rotation to `aes256k`, `start-vm` retries and stale OVS port cleanup, and a formatting check in CI.

### Added
- `orphera secrets agent`: the YubiKey for the secret store can stay on the machine you work at (a Mac) while orphera runs on the control host. The agent listens on a Unix socket (`~/.config/orphera/agent.sock`, `ORPHERA_AGE_AGENT`) and decrypts with that machine's age identity, its PIN and touch prompts in its terminal; the SSH session forwards the socket (`ssh -R`), and on the control host `AgeCipher` sends what it has to decrypt through it when the socket is there. A socket nothing answers on falls back to decrypting locally if there is an identity; an agent that cannot decrypt stops the run with its reason. Encrypting stays local. `SecretsCheck`: through the socket, a refusal, a stale socket, a large store, and with age installed a store read through an agent with no identity on the host, and the fallback. README: setting it up (`utils/macos-setup.sh --yubikey` on the Mac, which installs age and builds age-plugin-yubikey without Homebrew, since Homebrew no longer supports Intel Macs; `StreamLocalBindUnlink` on the host). The agent will not start on an identity file with no identity in it (an empty one, from `age-plugin-yubikey --identity` run before the key was visible). An answer from the agent is waited for at most 120 s (`ORPHERA_AGE_AGENT_TIMEOUT`), then the run stops saying the YubiKey may be waiting for a PIN or a touch; Ctrl-C stops any `orphera secrets` command waiting on it. The agent keeps what it decrypted for 10 minutes (`--cache <minutes>`, 0 to keep nothing) and answers the same store from memory, so a series of commands asks for the PIN and touch once; a changed store is decrypted afresh. Ctrl-C stops the agent (it runs interruptibly: as a blocking call, IOApp waited for it and Ctrl-C did nothing). In use since 2026-11-16 between an Intel Mac (Ventura) and scala0.
- Secret store on YubiKeys (age-plugin-yubikey): a recipients file (`~/.config/orphera/recipients`, `ORPHERA_AGE_RECIPIENTS`), when present, lists the age recipients the store is encrypted to, so any one of their identities (each YubiKey's, a backup's) reads it; `orphera secrets recipients` shows them and `orphera secrets rekey` re-encrypts the store to them, keeping the old file as `secrets.age.before-rekey`. With a plugin identity (`AGE-PLUGIN-...`) age's PIN and touch prompts reach the terminal. The store is now decrypted once per process and kept while the file is unchanged (re-read when another process changed it), so a run asks a YubiKey once rather than for every secret. `SecretsCheck`: one decrypt for several reads, a file changed by another store read again and not overwritten, and with age installed, a store encrypted to two recipients read by each, and rekey. In use on scala0 since 2026-11-15: the store re-encrypted to two YubiKey 5C NFC (PIV slot 1, PIN once, touch cached) and the old file key, each key checked on its own, then the identity switched to a YubiKey. README: installing the plugin on Ubuntu 24.04, USB passthrough to a VM, and the polkit rule pcscd needs over SSH.
- Declarative apply, step 4: YAML descriptions. `orphera apply <file.yaml>` reads `name`, `nodes` and `resources` into the same resources as the Scala functions (`ApplyYaml`): one kind key per resource naming it (`file: /etc/x`, `package: chrony`), the options in snake case, `state: absent`, and `requires` / `notify` by id; `enabled` / `running` take `any` to leave a unit as it is. An unknown option, two kinds in one entry, an unquoted mode, `content` with `source`, or options on an absent resource are errors naming the resource, and the plan is checked before any node is read. `--check`, `--nodes` and `--stop-on-failure` work as for Scala; it runs in the orchestrator, with no compile step. Secret content stays Scala-only. `manifests/apply_demo.yaml` and `apply_demo_remove.yaml` (with `files/orphera-demo.service.mustache`) are the step-2 demo in YAML. `ApplyCheck`: every kind read into the resources the Scala functions give, the errors, the demos read and planned, and a YAML description applied twice on the fake node. Run on the lab 2026-11-13 (tst5): `--check`, a first run that installed `tree` and created the group, user, directory and unit and enabled and started it, a second that changed nothing, and `apply_demo_remove.yaml`.
- Declarative apply, step 2: `pkg` / `absentPkg` (apt or dnf, whichever the node has; an optional version, `apt-get update` first with `updateCache`), `service` (a systemd unit enabled and/or running; a resource that notifies it restarts it once, or `try-restart` if its running state is left alone, and not if this run starts it), `user` / `absentUser` (supplementary groups are added, never removed; removal keeps the home) and `group` / `absentGroup`. A user comes after the groups it names, and a file or directory after its owner and group, when described. Once anything has changed on a node, later resources are read again before their turn, so a unit a package brought or a user a file is chowned to is seen; in `--check` a unit that does not exist yet is reported, not failed. A masked unit fails. `ApplyCheck`: the four kinds on the fake node (install, enable and start, a second run unchanged, restart on a config change, versions, removal), and read on the CI machine by the real observe script. `manifests/apply_kinds_demo.scala` tries them. Run on the lab 2026-11-13 (tst5): `--check`, a first run that created the group, user, directory and unit and enabled and started it, a second that changed nothing, a unit-file change that restarted it, and removal. File diffs now list a removed line before the line that replaces it. The demo's removal no longer removes `tree`, which tst5 already had (it removed it on that run).
- Declarative apply, step 1 of `docs/APPLY-DESIGN.md`: `orphera apply <file.scala> [--nodes] [--check] [--stop-on-failure]` runs an `OrpheraApply` description, a list of resources (`file`, `secretFile`, `fileFrom`, `directory`, `symlink`, their `absent` forms, and guarded `command`) with `after` and `notifies`. Each node is read in one shell command, each resource compared, and only what differs changed; a second run changes nothing; `--check` changes nothing and shows the plan with file diffs (secrets never shown). Problems in a description (duplicates, bad paths or modes, unknown references, unguarded commands, cycles) are reported before anything runs; a failed resource skips what depends on it. Also `Task.Apply` in playbooks and `node.apply` in scripts (`ApplyReport`). `ApplyCheck` (in `make test`): a fake node, and the real shell side against a temporary directory. `manifests/apt_cache_clients_apply.scala` and `rpm_cache_clients_apply.scala` describe what the two cache-client playbooks write. Run on the lab 2026-11-13: `--check` on tst9 (set up by `apt_cache_clients.scala`) found both files unchanged; on tst5 the first run created them and the second changed nothing. `rpm_cache_clients_apply.scala` on tst8 (rebuilt, Rocky 10.2): the first run set the stock repository files aside, wrote the cache repo file and cleared dnf's metadata; the second changed nothing; `dnf repolist` then listed only the three repositories through the cache.
- `manifests/ceph_key_rotation.scala`: rotates `client.cinder`, `client.glance` and `client.manila` from `aes` to `aes256k` (`ceph auth rotate --key-type=aes256k`), stores the new keys in the secret store (backed up first; each key fetched through a one-time pad so that it is not in the output), re-runs the Cinder, Glance, Manila and nova-compute playbooks so the keyrings and the libvirt secret get them, checks each service connects, then sets `auth_allowed_ciphers` and `auth_preferred_cipher` to `aes256k` and waits for the AUTH_INSECURE_* warnings to clear, unless another client key is still `aes` (it names it and leaves `aes` allowed). Checks first that the services' Ceph client knows `aes256k` (run `ceph_client_upgrade.scala` first). Run on the lab 2026-11-13: the three keys on `aes256k`, the monitors on `aes256k` only, the AUTH_INSECURE_* warnings gone; under `--resume` it now runs the manifests in full (they had inherited `ORPHERA_RESUME` and skipped writing the new keys).
- `CephKeys` (orchestrator): a cephx key's type from its text; `allowCiphersFor(key, entity)` is the line a playbook runs before importing a key: allows `aes` for an `aes` key and otherwise leaves the setting alone.
- `manifests/ceph_client_upgrade.scala`: gives the OpenStack services that use Ceph a client that knows the `aes256k` key type, the first step to rotating `client.cinder`, `client.glance` and `client.manila` off `aes` and clearing the AUTH_INSECURE_* warnings (the Kolla 2025.1 noble images and the compute hosts have Ubuntu's Ceph 19.2.3, too old; Ubuntu has no fixed noble package yet). On tst21 it makes new images from the Kolla images (cinder-volume, glance-api, manila-share, nova-compute) copied into tst21's registry unchanged, with their manifests' layer labels made OCI throughout (the quay.io images have OCI manifests whose layers are labelled half OCI and half Docker, so building on them fails in podman and buildah alike, 'unsupported MIME type for compression') and built on those copies with buildah in a container (`quay.io/buildah/stable`, overlay storage kept in `/var/lib/orphera/buildah-storage` on tst21), with their Ceph client packages upgraded from download.ceph.com; the pushed image's user, entrypoint and command are checked against quay.io's (`CEPH_CLIENT_REPO`, default `debian-20.2.5`), checks the version and pushes them to tst21's registry under the same name and tag, which the nodes already try first; then on each node pulls, checks, restarts the unit and, for Cinder, Glance and Manila, connects to the cluster with the service's key from inside the container; then upgrades the same packages on the compute hosts (tst17, tst18) for QEMU's RBD driver. Changes no key or Ceph setting. Not yet run on the lab.
- `manifests/ceph_upgrade.scala`: upgrades the cephadm cluster (tst0-tst2) to a new Ceph release, by default the newest Tentacle (`CEPH_IMAGE`, default `quay.io/ceph/ceph:v20`), as an `OrpheraScript` driving cephadm's staged upgrade: managers, monitors, crash daemons (cephadm wants them everywhere before any OSD), the OSDs one host at a time, then everything else. The image is resolved once to its digest; each stage waits for cephadm to finish it and for HEALTH_OK (with `CEPH_ALLOW_WARN=yes`, every PG active+clean) before the next, and stops with cephadm's message if it pauses. Before starting it checks the health, that no other upgrade is running and that there is a standby manager; a run with nothing to upgrade changes nothing; `require-osd-release` is checked at the end. The upgrade status is read whether the manager answers in JSON (Squid) or, with no upgrade running, in words (Tentacle). `CEPH_IGNORE_HEALTH` names health checks to treat as healthy (mutes did not last through the monitor upgrade); a stage cephadm refuses shows cephadm's message. Run on the lab (2026-11-12): tst0-tst2 from Squid 19.2.7 to Tentacle 20.2.5, every daemon (mgr, mon, crash, OSDs, MDS, RGW, NFS), `require_osd_release tentacle`.
- Lustre (`lustre_cluster.scala`, `lustre_cluster_script.scala`): a stage before the client mounts waits, on each server, until every MDT and OST has finished recovery, printing the time left every 15 s (up to 20 minutes). After a restart the targets wait for the clients they knew and refuse new ones until then (`mds_connect ... rc = -16`), which left the client mount silent and then failed it at its 300 s timeout.
- Scripts: a Scala playbook can be an `OrpheraScript`, plain Cats Effect `IO` in which each step on a node (`sh`, `run`, `query`, `install`, `remove`, `copy`, `writeFile`, `reboot`, `networkApply`, `facts`) returns its result, so a value found during the run is used with `if`, `match` and interpolation instead of `register`, `{{...}}` and `.when`. `nodes.each` runs on nodes in parallel as a barrier and names the nodes that failed; `query` is never checkpointed and returns a non-zero exit as a value; a change step's name must be unique on a node; `orphera.secret` and `waitUntil`. Each step runs through the same task executor as a playbook task (output, run log, retries, change detection). `log-summary` finds a script's run log. Design: `docs/SCRIPT-DSL-DESIGN.md`; example: `manifests/script_demo.scala`; checks: `ScriptCheck` (in `make test`). `script_demo.scala` run on the lab (tst0, tst1).
- `manifests/lustre_cluster_script.scala`: `lustre_cluster.scala` as an `OrpheraScript`, with the same shell scripts, order, step names and timeouts. The reboot decision is a query and an `if` rather than a registered fact and `.when`; each node's `cluster_ip` and `lustre_targets` and the MGS NID are read from `inventory.yaml` in Scala, and a node missing them stops the run before anything changes. `lustre_cluster.scala` stays for now. Run on the lab (tst43-tst48, tst50).
- `RegistryCheck` (in `make test`): every `OrpheraPlaybook` object compiled into the orchestrator is in `PlaybookRegistry.all` under its own name; it names the line to add when one is missing.
- Handlers. A task's `notify:` (one name or a list) names handlers, listed under the playbook's `handlers:` (or a cluster-playbook stage's); a handler runs on a node after its tasks, once, in the order listed, if a task that changed something notified it, and not if one of the node's tasks failed (a line says which were left). Problems (an unknown name, two handlers with one name, a handler that notifies) stop the playbook before it starts. What counts as a change is worked out from what the task reports: a file task unless it was `Skipped: unchanged`, a package task unless apt's summary is all zeros (dnf: `Nothing to do.`), never for `set_fact`/`debug`/`dump_facts`, always for `run_command`/`reboot`/`network_apply`. The run log's `task_end` has `changed`. DSL: `.notifies(...)` and `.handler(name)(task)`.
- Includes. `- include: other.yaml` in a YAML playbook's or stage's `tasks:` is replaced by that file's tasks (a list, or `tasks:` with optional `handlers:`, which are added), relative to the including file, nested, with cycles reported. DSL: `.includeTasks(list)`. `manifests/handlers_test.yaml` tries both, and `manifests/handlers_demo.scala` is the same in the Scala DSL. Not yet run on the lab.
- Mutual TLS, per node and opt-in. `orphera issue-client-cert` makes this orchestrator's client certificate (`certs/client.crt` and `client.key`, signed by `ca.key`), which it then presents to every agent. `orphera issue-certs --client-auth` also puts the CA on the node as `/etc/orphera-agent/tls/ca.crt`; while that file is there, the agent (Scala and Go) requires a client certificate signed by it, as well as the token, and says so in its start line; a caller without the certificate gets `client certificate required: ...` (one from another CA: `client certificate rejected: ...`) instead of the TLS library's error. `--no-client-auth` removes it. `issue-certs --client-auth` refuses to run on an orchestrator without a client certificate. Nodes without `tls/ca.crt` work as before. Not yet run on the lab.
- `manifests/p420_hba.scala`: presents every disk behind an HP Smart Array P420 / P420i to the host as a plain disk. It puts the controller in
  HBA mode (`ssacli ctrl slot=N modify hbamode=on`, which takes effect after a reboot) and falls back to one single-drive RAID 0 logical drive
  per disk if the firmware refuses. It installs `ssacli` if it is missing (HPE repository, or a .deb in `/var/lib/orphera/ssacli/`). It only
  reports unless run with `P420_ERASE=yes`, because deleting logical drives destroys the data on the disks, and it refuses a controller whose
  logical drives are mounted unless `P420_ALLOW_MOUNTED=yes`. The target is named in a `--config` file (`nodes: [name]`); there is no default.
  Not yet run. (Merged on 2026-11-11 from the `p420-hba` branch of 2026-10-27, with the inventory group `dl380p` [tst23], which that branch had misnamed `dl280p`.)
- Retrying a task. A playbook or cluster-playbook task takes `retries: N` and `retry_delay: S` in YAML, or `.retry(N, delaySeconds = S)` in the Scala DSL, and the commands that change a node take `--retries N` and `--retry-delay S` (also in a `pipeline` step). A failed task is run again up to N more times, waiting S seconds (default 5) before the first retry and doubling after, at most 5 minutes; every failure is retried, `when:` is decided once. Each retry prints `attempt n failed (...); retry n of N in Ss` and writes a `task_retry` run-log event. It is in TaskExecutor, so it is the same for all three. New checks in `TaskExecutorCheck`. Not yet run on the lab.
- `utils/macos-setup.sh`: installs the build tools on a clean macOS, Intel or Apple Silicon, without Homebrew (which no longer supports Intel): the Xcode command line tools, then JDK 21 (Temurin), sbt 1.10.7, Go and the GitHub CLI unpacked under `~/.local` (no administrator password), with `JAVA_HOME` and the PATH set in `~/.zprofile`. The `.deb` and `.rpm` packages stay a Linux build (GitHub builds them on a tag). Run on an Intel Mac with Sonoma: `sbt compile` and `sbt test` pass.

### Fixed
- A command stopped at its timeout says so: the result line reads `Timed out after 300s (exit=124 success=false)` and the failure line `the command timed out after 300s`, where they said only `exit=124 success=false` and `the command reported failure`.
- Lustre (`lustre_cluster.scala`, `lustre_cluster_script.scala`): the LNet stage failed on every node after a reboot (`LNet NIDs are ''`), because `lnet.service` had already started LNet with no network and `lnetctl lnet configure --all` then did nothing. It now adds tcp0 with `lnetctl net add` and saves it to `/etc/lnet.conf` for the next boot.

### Changed
- CI checks the formatting (`make fmt-check`: `scalafmtCheckAll` over the sources, and `manifests/` formatted and compared), so unformatted code fails the build. `make fmt` now formats the test sources too (`scalafmtAll`; `scalafmt` formatted only the main sources). The sources were formatted on 2026-11-16.
- `start-vm` (`utils/start-vm.sh` and the native `utils/start-vm`) now does what `kvm_vm_start.scala` does before a start: it removes Open vSwitch ports named `vnetN` whose device no longer exists (libvirt leaves them when a VM stops uncleanly, and a later start fails with "vnetN is actually attached to bridge ..."), and it tries a failed start or resume again after 5 s, up to `--retries N` more times (default 3, 0 = never; an undefined domain is not retried). The report says which attempt succeeded and names any ports removed; the time allowed per VM grows with the retries (60 s an attempt). Both versions send the same script; `make check-vm-scripts` has six new cases. On the lab 2026-11-15: starting tst23 on gs2 removed 19 stale ports left by earlier VMs; afterwards gs2 had one Open vSwitch port for each of its 16 tap devices.
- `test_apt_cache.sh`: the ten-clients-at-once `apt-get update` is run with `orphera run --timeout 180`. It ran under `orphera run`'s default 60 s, which stopped a slow client before apt's own 150 s limit, so a client that was only slow while the cache logged its storage errors (tst7 on 2026-11-15, and one on 2026-11-13) was counted as hung. With the longer limit, `test_apt_cache.sh` passed 15 of 15 on 2026-11-15.
- `apt_cache.scala` (tst11) and `rpm_cache.scala` (tst12) are now declarative descriptions too: the package, the configuration file, and the service restarted only when that file changed (nginx only after `nginx -t` accepted it), so a second run changes nothing and restarts nothing; the old playbooks restarted the service every time. Their checks are guarded commands, unchanged while they hold: the cache answering (otherwise waited for, up to a minute), tunnelling through apt-cacher-ng, each Rocky repomd.xml served through the nginx mirror, and apt's indexes stored in an empty cache. `test_apt_cache.sh`, `test_rpm_cache.sh` and `build_openstack_stack.sh` run them with `orphera apply`, and the test scripts' idempotence pass now requires both descriptions to change nothing. Run on the lab 2026-11-15: `--check` on the existing caches reported all 15 resources unchanged; `test_rpm_cache.sh` passed 12 of 12 and `test_apt_cache.sh` 13 of 14 (the concurrency check, see above), each building its cache from nothing and then re-applying with nothing changed and no restart.
- `orphera apply` on several nodes prints each node's lines together when that node finishes (they were interleaved), then a total: `All 20 nodes: 10 changed, 10 unchanged`, naming any that failed. One node prints as before. Seen on the lab with 20 nodes (`All 20 nodes: 10 changed, 10 unchanged`).
- `apt_cache_clients.scala` and `rpm_cache_clients.scala` are now declarative descriptions (`orphera apply apt_cache_clients.scala`): the cluster playbooks of those names are gone and the descriptions (`*_apply.scala`, run on the lab on 20 Ubuntu nodes and on tst8) took their names. They write the same files. `build_k8s_stack.sh` and `build_openstack_stack.sh` run the apt one with `orphera apply` (an `apply_desc` helper beside `playbook`); `test_apt_cache.sh` and `test_rpm_cache.sh` apply the clients and, on the idempotence pass, fail if the second apply changed anything. `--node-groups` with `apply` works (it is expanded to `--nodes` before any command is parsed), now covered by two checks in `InventoryCheck`. Run on the lab 2026-11-13: `--check` under the new names reported every resource unchanged on the 20 apt nodes and on tst8, and `--node-groups k8s-workers` chose tst36-tst39. `test_rpm_cache.sh` passed 12 of 12 (teardown, cache, the client description applied, MISS then HIT, dnf with the cache down, and a second apply that changed nothing). `test_apt_cache.sh` passed 15 of 15 on its second run; on the first, one of the ten simultaneous `apt-get update`s ended with an error while the cache logged six storage errors (the known apt-cacher-ng race, not the description), and the test now prints which client failed and the end of its apt output. Not yet run in a full build.
- `tst8` moved from 10.10.5.20 to 10.10.5.39 (`inventory.yaml`, `config/tst8.yaml`, `docs/TESTS.md`): the hypervisor st0 has `.20` on every bridge, including 10.10.5.20 on br-net105, so while tst8 was shut off its name reached st0 (its agent refused the connection as `st0`, its certificate's name)..
- `cinder_single_node.scala`, `glance_single_node.scala`, `manila_single_node.scala`: allow the `aes` cephx cipher only while their key is an `aes` one, so a re-run after `ceph_key_rotation.scala` keeps the monitors on `aes256k` only. `manila_single_node.scala` uses `manila/ceph-key` as the key when it holds a whole cephx key (as after the rotation), and otherwise derives an `aes` key from it as before.
- `reboot --wait` (and a playbook's `reboot` with `wait: true`) confirms the host really rebooted: once the agent answers again, the host's uptime must be shorter than the time since the reboot was asked for, else it fails with `the agent answers again but the host did not reboot: ...`. Waiting past `--wait-timeout` now fails too (it printed a line and succeeded). An agent too old to report uptime gets a line saying the reboot is not confirmed.
- A `wait_for` command or quorum health check that times out prints its last attempt: the command's exit code and the last 10 lines of its output (per node, for a quorum), or why it could not run. The polls themselves stay quiet.
- `when:` looks its key up in the same variables as a template's `{{...}}`: this node's set facts and inventory or group vars by name, `facts.os_id` and the rest, and `nodes.<node>.<field>` for any node (`when: nodes.tst2.os_id == "ubuntu"`); `os_id`, `os_version`, `arch` and `hostname` still work. A key with no value makes the condition false for `==` and `!=` alike (`!=` on an unknown key was true), and the skip line names the key. A node whose facts could not be gathered no longer skips every task with a `when:`, only those that need its facts. Same in the Scala DSL's `.when(...)`. `manifests/when_test.yaml` shows each case on tst0 and tst1.
- A file that `copy` or `write_file` leaves as it was now shows `Skipped: unchanged` (in a playbook, `Skipped: unchanged (exit=0 success=true)`), instead of only `exit=0 success=true`, which looked the same as a write.
- `write_file` (the task and the `write-file` command with `--content`) checks the node first, as `copy` does, and leaves a file that already has the content, owner, group and mode alone (`Skipped: unchanged`).
- `copy`, `fetch` and the check before a copy refuse anything in `/etc/orphera-agent` (the agent's token in `agent.env`, its TLS key and CA), after resolving `..` and symbolic links, in both agents; the token and certificates are set over SSH. `run` is still a root shell, so this protects against reading or replacing them by accident, not against someone who holds the token.
- The orchestrator no longer falls back to the built-in development token when none is configured (every agent refuses it): a command, playbook or cluster playbook stops before contacting a node, with `no agent token is configured here: ...`.
- A rejected token is shown as `unauthenticated: the node rejected this orchestrator's token (...)` in playbook and cluster-playbook FAILED lines, `fetch` and `shutdown`, as the other commands already did. `fetch` and `shutdown` no longer stop every node when one cannot be reached, and exit 1 when one failed (`fetch` exited 0 even when a file was missing).
- `unreachable` lines name the connection error where the network library gave none: `(no route to host: tst2.ljalbinson.com/10.10.5.14:50051)` instead of `(null: tst2...)`.
- One task executor (`TaskExecutor`) for the commands that change a node, playbooks and cluster playbooks. `install`, `remove`, `autoremove`, `dist-upgrade`, `copy`, `write-file`, `network-apply`, `reboot` and `run` now run as a playbook of one task through it, instead of each having its own path in `Main`/`Orchestrator`, and `ClusterPlaybookRunner` no longer has its own copy of the executor; a change to how a task runs (such as a retry) now applies to all three. A command gathers no facts, does no templating and keeps no checkpoint or run log, and its output is as before. Differences: a command on several nodes no longer stops every node when one cannot be reached: that node prints one line (`[tst7] unreachable: ...`) and the others finish, with exit code 1; a cluster playbook's `copy` renders a `.mustache` source as a playbook's does (it sent it unrendered); a `distribute_file` task fails when the write on the target fails (it was counted a success). New check program `TaskExecutorCheck` (in `make test`). Not yet run on the lab.
- `make orpheracli` works on macOS: it creates `/usr/local/lib` and `/usr/local/bin` when they are missing, no longer uses `install -D` (which the BSD `install` lacks), and on a Mac puts `/opt/orphera/bin` on the PATH through `/etc/paths.d/orphera` instead of writing `/etc/profile.d` and the bash completion (Linux only). Run on an Intel Mac with Sonoma: the install works, `orphera help` and the utilities run from any directory.
- `make deb` and `make rpm` in `agent-go/` remove the packages of earlier versions (for the same architecture) before building, so the directory no longer collects old `.deb` and `.rpm` files.
- `Software-Hierarchy.svg` and `.html` redrawn for what exists now: device control (OS10, iLO) beside the transport, the Go agent beside the Scala one, the utilities and packaging as their own layer, MariaDB as a configuration source, node groups, certificate commands, and the Go, Scala Native and Python runtimes. The page text says that switches and iLOs are reached without an agent.

## [0.1.209] - 2026-11-11

New: `orphera os10` and `orphera ilo` (the OS10 switch and HPE iLO tools in Scala, beside their Python versions, with VLAN, port and power control), the hypervisor config files, one-line playbook errors, and `vmctl` and the other VM scripts as commands (`/opt/orphera/bin` from `make orpheracli`, `bin/` in the packages).

### Added
- The utility commands `vmctl`, `start-vm`, `stop-vm`, `reboot-vm`, `list-vms`, `move-vm`, `galera-cold-start`, `scan-vm-sizes` and `vbmc-vm` (the list is `packaging/cli/utilities`) are now commands on the PATH. `make orpheracli` installs them in `/opt/orphera/bin` (a launcher, `utils/orphera-utility`, that runs the checkout's `utils/<name>`, the native executable if built, else `<name>.sh`; `/etc/profile.d/orphera-utils.sh` adds the directory to the PATH of new login shells). The packages and `make install` put them in `bin/` beside `orphera`, each running `share/orphera/utils/<name>.sh` (`packaging/cli/utility`); native executables are not packaged. `make check-package` tests both launchers. Not yet run on scala0.
- Docs and tab completion for the VM scripts: the README has a section on the Scala Native versions (building, testing, what differs) and describes `--parallel`, `--node-groups` and `--exclude-nodes` for vmctl, start-vm, stop-vm and reboot-vm; `docs/TESTS.md` records the native checks (M1) and the `move-vm --dry-run` on the lab (M2). `orphera-completion.bash` now completes start-vm, stop-vm, reboot-vm, list-vms, move-vm, scan-vm-sizes and galera-cold-start as well as vmctl, each with and without `.sh` and `utils/`, with `--parallel`, and with comma-separated `--node-groups` and `--exclude-nodes` values completed one name at a time.
- `vmctl start|stop|reboot --parallel N` (shell and native): the playbook for up to N VMs at a time, as `start-vm --parallel` does: the VMs are looked up first, then each VM's steps and result are printed in command-line order as soon as it and those before it have finished; each keeps its own `/tmp/vmctl.<vm>.log`. Other actions refuse it. `make check-vmctl` has 11 more cases (76) and checks that four 1-second playbooks with `--parallel 4` take well under 4 s in each version; the rebuilt native vmctl passes all of it on scala0 (2026-11-11; four 1-second playbooks in about 1.0 s in each version).
- `start-vm`, `stop-vm` and `reboot-vm` (shell and native) take `--parallel N`: up to N VMs at a time instead of one after another (the default, 1). The VMs are all looked up first; each result is then printed in command-line order as soon as that VM and those before it have finished, so the output reads as before. Shared as `vm_run_all` in `vm-common.sh` (background jobs) and `VmCommon.runAll` (processes started without waiting; no threads). `make check-vm-scripts` has 9 more cases (62) and checks that four 1-second VMs with `--parallel 4` take well under 4 s in each version; the rebuilt native versions pass all of it on scala0 (2026-11-11; four 1-second VMs in about 1.0 s in each version).
- `start-vm`, `stop-vm` and `reboot-vm` (shell and native) take `--node-groups G1,G2` and `--exclude-nodes V1,V2`, as `vmctl.sh` does: the groups and VM names in the order given, each group as its members (`orphera nodes --groups`), checked and without repeats by `orphera nodes`, less the exclusions, and printed first (`VMs: ...`). The shell versions share it as `vm_select` in `vm-common.sh`, the native ones as `Selection` in `utils-native/shared`. Options may now come anywhere among the VM names (before, `stop-vm tst1 --force` took `--force` for a VM name), and `start-vm` has `-h`/`--help` and refuses unknown options. `make check-vm-scripts` has 18 more cases (53); the rebuilt native versions pass all of them on scala0 (2026-11-11).
- Scala Native versions of six more scripts of `utils/`, in `utils-native/` beside `vmctl` and `move-vm`, each installed in `utils/` under the shell version's name without `.sh` (the shell versions stay): `start-vm`, `stop-vm`, `reboot-vm`, `list-vms`, `galera-cold-start` and `scan-vm-sizes`. Same arguments, output, remote scripts (taken word for word from the shell versions) and exit codes. `make native-utils` now builds all eight in one sbt run (`utils/build-native.sh`), and each has its own target (`make galera-cold-start`, ...); the shared module gained `vm_run`/`vm_report`, printf widths, bash's reading of numbers (octal with a leading 0 in `$(( ))`) and the clock (from date(1)). Three comparison tests, like `check-vmctl`, with a stand-in `orphera` that records every command sent: `make check-vm-scripts` (35 cases), `make check-galera-cold-start` (28 cases: every branch of the decision, from nothing to do to split brain, all-down bootstrap by position or tie on safe_to_bootstrap, refusals, `--bootstrap`, failures; not the 3-minute health timeout) and `make check-scan-vm-sizes` (13 cases); `make check-native-utils` runs all five. Built on scala0 and all pass (2026-11-11), after a fix: start-vm, stop-vm and reboot-vm first sent their script with a trailing newline the shell versions drop. Known difference: where bash stops or skips on a value that is not a number in its arithmetic (a config `cpu:` of `4G`), the native version says so in its own words.
- `utils/move-vm`: `utils/move-vm.sh` in Scala Native, in the same build as `utils/vmctl`, now `utils-native/` (a module `shared` for what `orphera-sources.sh` and `vm-common.sh` give the scripts, and one project per executable). Same options, checks, rollback, messages, exit codes, saved XML and receiver log; the scripts it runs on the hypervisors are those of the shell version word for word (`Scripts.scala`, taken from its here-documents). Relative paths count from the working directory, as in the shell version. `make move-vm` installs it as `utils/move-vm` (`make native-utils` builds both); `make check-move-vm` (`utils/test-move-vm.sh`, about 40 s) runs both versions in 36 cases (argument errors, the plan, moves, and a failure at each step with its rollback) against a stand-in `orphera` that answers `orphera run` from the script it is sent, and compares output, exit code, the scripts sent to each host with their timeouts, the config file afterwards, the saved XML and the receiver log. Built on scala0 and all 36 cases pass (2026-11-10). Not yet used for a real move. The interactive confirmation (a terminal, no `--yes`) is not in the test. `move-vm.sh` stays.
- `utils/vmctl`: `utils/vmctl.sh` in Scala, compiled to a native executable with Scala Native (0.5.12), from a build of its own (`vmctl/`, now `utils-native/`) so the main build, `make test` and CI do not need the Scala Native toolchain. Same actions, options, messages, `/tmp/vmctl.*.log` files, playbook environment variables and exit codes; it finds the checkout from its own location, as the shell version does, and in an installation takes the site defaults from `orphera-env.sh` (sourced by bash). The usage text is read from the top of `utils/vmctl.sh`, which stays. `make vmctl` builds it and installs it as `utils/vmctl`; `make check-vmctl` (`utils/test-vmctl.sh`) runs both versions with the same arguments in 64 cases against a stand-in `orphera` and checks standard output, standard error and exit code are the same (only the playbook variables vmctl sets are shown, never `ORPHERA_TOKEN`). Built on scala0 with `make vmctl` (2026-11-10); `make check-vmctl` found one difference, the order of the hypervisor runs of `autostart add|remove <vm>...` (bash's associative array has no order), so both now run them in hypervisor name order; rebuilt, all 65 cases pass on scala0 (2026-11-10). Not yet run against the lab's real VMs.

### Fixed
- `utils/openstack-client-setup.sh` asked pip for `python-aodhclient`, which is not on PyPI (the Aodh client is published as `aodhclient`), so the `clients` step of `build_openstack_stack.sh` failed with `No matching distribution found`.
- `observability_stack.scala`, `observability_extended.scala` and `ceph_observability.scala` counted every Prometheus target on tst7 in their health checks, including jobs other playbooks add under `/etc/prometheus/scrape.d`. In a from-scratch OpenStack build tst7 is not rebuilt, so the ceilometer job from an earlier `telemetry_single_node.scala` run was still there, its exporters on the rebuilt tst17/tst18 were down until the telemetry step ran again, and the observability step (which comes before it) timed out. Each check now counts only its own jobs.
- A from-scratch OpenStack build stopped at Magnum (`no external network`): nothing made the persistent flat network that Magnum (its external network) and Trove (its guests' management network, by the name `provider`) need; on the old lab it had come from `utils/openstack-minimal-env.sh`. The Neutron helper has a new command `provider-net` that makes the network `provider` (flat, shared, external, 10.10.6.0/24 with DHCP, gateway .1, pool .200-.220) or marks an existing one shared and external, and `build_openstack_stack.sh` runs it at the end of the `neutron` step. The compute boot test (`orphera-compute-api boot-test`, used by the `boot` step and `test_nova_compute.sh`) now uses that network and leaves it in place instead of failing because a flat network already exists. Confirmed on the lab (2026-11-10): the from-scratch build finished with the `provider` network made in the `neutron` step, Magnum and Trove built on it, the smoke check's network create skipped, and the CirrOS boot test took 10.10.6.213 from the `provider` pool.

### Changed
- Ceph on tst0-tst2 has a separate cluster network: each node has a second NIC (`enp2s0`, 10.10.7.12-14/24 on `br-net107`, VLAN 107, MTU 9000) in `config/tst0-2.yaml`, and `cephadm_install.scala` and `cephadm_bootstrap.yaml` bootstrap with `--cluster-network 10.10.7.0/24`, so OSD replication and recovery traffic leaves the public network 10.10.5.0/24. The three VMs were rebuilt with the new NIC and full-size (9000) pings pass on it; `cephadm_install`, `cephadm_add_mons` and `cephadm_add_osds` then built the cluster with the split (2026-11-10): `cluster_network` is 10.10.7.0/24, all six OSDs have their front address on 10.10.5.x and their back address on 10.10.7.x, 3 mons in quorum, 1 pg active+clean. The only health warning is the one the deliberate `aes,aes256k` cipher setting causes.

### Fixed
- `orphera os10` prints JSON as `"name": "x"` (no space before the colon), like `utils/os10.py`.
- A playbook that cannot start (a `--config` file that does not load, a missing `--config`) or that fails now reports one line (`Error: ...`, or just the message for a failed stage) instead of a Java stack trace. `ORPHERA_DEBUG=1` brings the stack trace back for start-up errors. Playbook scripts are now started through `orphera.orchestrator.PlaybookLauncher`. Checked on the lab: a hypervisor config given to `kvm_vm_start.scala` prints the one `Error:` line, and `ORPHERA_DEBUG=1` the stack trace; the one-line report for a failed stage has not yet been seen on the lab.
- CI had failed on every push since 2026-11-03 morning: `k8s/argocd-test/configmap.yaml` had no SPDX header, and `test_lustre.sh` and `test_lustre_client.sh` named their playbooks by `manifests/` path instead of by bare name (which `utils/test-shell-sources.sh` requires, so they follow `-m` / `ORPHERA_MANIFESTS`).

## [0.1.208] - 2026-11-03

The agents' code (Scala and Go) is unchanged from 0.1.207, but the Go agent is now what `deploy-agent` and `bootstrap` install by default. The command-line package now installs in the standard directories (`/usr/bin`, `/usr/lib/orphera`, `/usr/share/orphera`) instead of `/opt/orphera`, with `make install`/`uninstall` for installs without a package. New: `orphera nodes`, node groups for `utils/vmctl.sh` and targeting groups in the inventory, VM power management playbooks, a Lustre file system with Rocky and Ubuntu clients, and the Kubernetes cluster on VMs (kubeadm, Cilium, Ceph storage, Keycloak login, monitoring, logging, Argo CD, Pod Security, network policies, upgrades).

### Added
- `orphera ilo <status|on|off|shutdown|reset|soft-reset> <ilo>...`: the iLO power tool of `utils/ilo.py` in Scala, with the same actions, options and output, and the client behind it (`Ilo`) for playbooks. It reads the password from the secret store itself. `IloCheck` tests it against a mock Redfish and HP REST iLO (40 checks, in `make test`). Run against a real iLO (gs9ilo): `status` and `reset --dry-run`; an actual reset has not been run. The Python tool and `make check-ilo` stay. The TLS context, HTTP client and password lookup that `orphera os10` and `orphera ilo` share are now in `DeviceAccess`.
- `orphera os10 <command> <switch> ...`: the OS10 switch tool of `utils/os10.py` in Scala, with the same commands, options and output, and the client behind it (`Os10Switch`, `Os10`) for playbooks. It reads the password from the secret store itself. `Os10Check` tests it against a mock switch (72 checks, in `make test`). Run against swt4: every read command, `set-description`, `set-mtu`, `set-speed`, `set-mode`, `vlan-create`, `vlan-delete`, `vlan-add` (tagged and untagged), `vlan-remove` and `save`. The Python tool stays alongside it.
- `utils/os10.py vlan-create|vlan-delete <switch> <vlan>` and `vlan-add|vlan-remove <switch> <vlan> <port> [--untagged]`: create and delete VLANs and put ports in and out of them on a Dell OS10 switch through RESTCONF (running configuration; `os10.py save` keeps it). Confirmation, `--dry-run` and read-back as for the port settings; a VLAN with ports is not deleted; an untagged add is asked of the switch directly and, if it refuses because the port is untagged elsewhere, retried after taking the port out of that VLAN (put back if the second step fails); `set-mode trunk|access` sets a port's mode (a port must be a trunk to carry tagged VLANs). `make check-os10` tests it against a mock switch. Run on swt4: create, delete, tagged and untagged add, remove, `set-mode`.
- `utils/os10.py interfaces|vlans|vlan|port|get|operations|backup <switch>`: read-only view of a Dell OS10 switch through its RESTCONF API (Python standard library only), plus `set-description|set-mtu|set-speed <switch> <port> <value>` to change a port in the running configuration (shows old -> new, asks for `yes` or takes `--yes`/`--dry-run`, reads the port back to check; not saved to startup until `os10.py save`, which sends `yuma-netconf:copy-config` running -> startup; `schema MODULE` prints a YANG module from the switch). Password from `OS10_PASSWORD`, `--password-file`, `--secret NAME` or the Orphera secret named after the switch; `--user`/`OS10_USER`, `--insecure`/`--cacert`, `--json`. `make check-os10` tests it against a mock switch (all pass). Run on swt4: every read command, `schema` and `save`.
- A hypervisor config: `config/<hostname>.yaml` with `is_hypervisor: true`, `hostname`, `domainname`, `dns1` and `dns2` (`config/gs1.yaml`, `gs2.yaml`, `gs3.yaml`, `st0.yaml`), with `schemas/hypervisor-config.schema.json`. `gen_set_dns.scala --config config/gs1.yaml` already reads it; `utils/validate-schemas.py` checks it, `yaml-to-sql.py` and `sql-to-yaml.py` carry it (kind `hypervisor` in `config_document`), `vmctl` tab completion no longer offers it as a VM, and `ConfigYaml.load` refuses it with a clear message when a VM playbook is given one (compiled, and checked on the lab: `kvm_vm_start.scala --config config/gs1.yaml` is refused). The DNS addresses in the four files are those of the VM configs: check them.
- `utils/ilo.py status|on|off|shutdown|reset|soft-reset <ilo>...`: power control of HPE ProLiant servers (DL385p and other iLO 4 servers) through the iLO's Redfish API, or its HP REST API on iLO 4 firmware without Redfish; Python standard library only. `off` and `reset` are hard; `shutdown` and `soft-reset` go through the OS (ACPI) and never cut the power; `soft-reset` shuts down and powers on again. The password of each iLO is the Orphera secret named after it as typed (`orphera secrets get ilo-tst50` for `ilo.py status ilo-tst50`; `ILO_PASSWORD`, `--password-file` and `--secret NAME` override it); `--insecure`/`--cacert` for the iLO certificate; confirmation for the destructive actions (`--yes`), `--dry-run`, waits for the new state. `make check-ilo` tests it against a mock iLO (all pass); run against a real iLO (DL385p).
- Node groups in `utils/vmctl.sh`: `start`, `stop`, `reboot` and `autostart add|remove` take `--node-groups g1,g2` and `--exclude-nodes a,b`, as the `orphera` commands do; VM names given as well are added, and `--exclude-nodes` needs a selection to take from (it never means every VM). The expansion is done by a new read-only command, `orphera nodes [--nodes] [--node-groups] [--exclude-nodes]`, which prints the selected node names one per line with the same code and errors as every other command; `orphera nodes --groups` lists the groups. New inventory groups, for targeting only (no vars, no `never-reboot`): `ceph`, `galera`, `caches`, `openstack`, `openstack-compute`, `k8s`, `k8s-control`, `k8s-infra`, `k8s-workers`, `k8s-dns`, `lustre`, `lustre-servers`, `lustre-clients`, `hypervisors`. Bash completion knows the new options and verb. The vmctl side was tested here against a stand-in for `orphera nodes`; the Scala was not compiled here (no sbt), so `make orpheracli` and the tests have not been run.
- Lustre: a Rocky 9 client with no targets. New VM tst50 (10.10.5.62, `config/tst50.yaml`), in `LUSTRE_CLIENTS` by default. `lustre_cluster.scala` gives such nodes Whamcloud's `lustre-client` and `kmod-lustre-client` (own preflight and packages stages) and runs the kernel, reboot and LNet stages on them too; the verify stage now runs on every client. The boot-kernel stage now prefers installed kernels and, when none has the Lustre modules, installs the kernel they were built for, from the Rocky vault if needed. `lustre_teardown.scala` unmounts tst50 too. `test_lustre.sh` adds tst50 checks: EL9, NID, version-locked client packages, 2 MDTs and 8 OSTs, files written on tst43 and tst50 read back on the other. Run on the lab 2026-11-03 with `lustre_cluster.scala`, then `test_lustre.sh` 23/23 (teardown, rebuild, all tst50 checks): tst50 (Rocky 9.8) got the 9.7 kernel `5.14.0-611.13.1.el9_7` from the Rocky vault and the client packages, rebooted into it, mounted lfs0 and sees 2 MDTs and 8 OSTs; the existing targets and data were left alone.
- Lustre: an Ubuntu 24.04 client. New VM tst49 (10.10.5.61, `config/tst49.yaml`). `manifests/lustre_client.scala` builds the Lustre 2.17.0 client on the node from Whamcloud's `lustre-source` package against the running kernel (no server parts, `--with-o2ib=no`, gcc-12), installs it under `/usr`, holds the kernel metapackages, brings up LNet, mounts `lfs0` at `/mnt/lfs0` and checks every MDT and OST is visible; it rebuilds only when the Lustre version or kernel changes. `manifests/test_lustre_client.sh`: OS, NID, held kernel, 2 MDTs and 8 OSTs, files written on tst49 read back on tst43 and the reverse, a directory on MDT1, re-run without rebuild. `lustre_teardown.scala` now unmounts tst49 first. Run on the lab 2026-11-03: the client built from source against the running kernel, `test_lustre_client.sh` 11/11 (2 MDTs and 8 OSTs seen from tst49, files written on tst49 and tst43 read back identically on the other, a directory on MDT1, re-run without rebuild).
- Lustre: a second metadata target (DNE). New Rocky 9 VM tst48 (10.10.5.60, `config/tst48.yaml`, one 128 GB data disk) holds MDT1; `lustre_cluster.scala` and `lustre_teardown.scala` include it by default, and MDT0 is now mounted in its own stage before the other MDTs. `test_lustre.sh` expects 2 MDTs and checks that a directory made on MDT1 keeps its files there and a directory striped over both MDTs spreads 64 files over both. Run on the lab 2026-11-03: `test_lustre.sh` 16/16 (2 MDTs and 8 OSTs seen by the client, a file in a directory on MDT1 has its metadata there, 64 files in a directory striped over both MDTs use both, re-run leaves all 11 targets alone).
- A Lustre file system `lfs0` on five new Rocky Linux 9 VMs, tst43-tst47 (10.10.5.55-59, two data disks each; `config/tst43.yaml`-`tst47.yaml` and inventory entries with a `lustre_targets` var per node): tst43 holds the MGT and MDT0 and is the test client, tst44-tst47 hold two OSTs each. `manifests/lustre_cluster.scala` checks the OS, disks and Whamcloud repositories first, installs the Lustre 2.17 server packages (ldiskfs; the repository's own kernel when it has one), sets the Lustre kernel as default and version-locks it with the Lustre packages, reboots only where needed, brings up LNet on tcp0, formats blank targets (a disk with any other signature stops the run), mounts MGT, MDTs, OSTs and the client in order, and checks the client sees every target. `manifests/lustre_teardown.scala` unmounts and wipes the target disks, keeping the packages; `manifests/test_lustre.sh` runs teardown, build, NID, target-count, striped write/read and idempotence checks. Rocky 9 because Lustre 2.17 servers are EL9-only. Run on the lab 2026-11-03: `test_lustre.sh` 13/13 (NIDs on all five servers, 1 MDT and 8 OSTs, about 1 TB, a 256 MB file striped over all 8 OSTs read back intact after dropping the cache, re-run formats nothing and leaves the file unchanged). `test_lustre.sh` now runs `orphera run --quiet`, keeps a log in `/tmp/test_lustre.<time>.log` and prints the output behind each failure.
- `make lines` prints one table of the Scala, Go, Python and shell source, by part (Scala framework, playbooks, tests; Go agent and tools, tests; Python tools, tests; shell scripts, tests; Python docstrings count as comments), with the raw line count and the count without comments and blank lines, from `utils/count-lines.py`.
- `manifests/k8s_upgrade.scala` upgrades the Kubernetes cluster with kubeadm, one node at a time (`ORPHERA_K8S_TARGET`, default 1.35; `ORPHERA_K8S_SCOPE` = `check` (default, changes nothing) | `first` | `controlplane` | `all`). The checks cover the version step, node state, PodDisruptionBudgets, deprecated APIs and the Cilium chart; the upgrade takes an etcd backup, then per node drains, upgrades kubeadm, kubelet and kubectl, uncordons and waits for the API server, Cilium and CoreDNS. Not compiled or run yet. The kubectl calls after a control-plane change retry (the API VIP can answer "EOF" for a few seconds after a kube-apiserver restarts) and the VIP must answer five times in a row before the next node. Run on the lab 2026-11-02: all 10 nodes upgraded from v1.34.13 to v1.35.10 with Cilium 1.18.16 unchanged, `test_k8s.sh` 13/13 after the control plane and after the workers. `k8s_node_prep.scala` now installs the v1.35 packages, so a rebuilt cluster or a new node matches.
- `manifests/k8s_cilium_metrics.scala` switches on Cilium agent, operator, Envoy and Hubble metrics (dns, drop, tcp, flow, port-distribution, icmp) with ServiceMonitors and Grafana dashboards, by `helm upgrade --reuse-values` of the release `cilium` (the agents roll one node at a time). It tests that every agent and Hubble target is up in Prometheus, the operator is up, Hubble counts flows and all nodes are Ready. Re-run it after `k8s_cilium.scala`. New build step `ciliummetrics` in `build_k8s_stack.sh`. Run on the lab 2026-11-02: all 10 agent and 10 Hubble targets up, operator up, flows counted, all nodes Ready.
- `manifests/k8s_alertmanager.scala` gives Alertmanager an e-mail receiver (relay mail.ljalbinson.com, from alert@ljalbinson.com to lawrence@ljalbinson.com; host, port, addresses and `ORPHERA_ALERT_REQUIRE_TLS` are environment variables). Alerts are grouped by name and namespace, Watchdog and InfoInhibitor are dropped, a critical alert silences the matching warning. It changes only the Alertmanager configuration (`helm upgrade --reuse-values`), sends a test alert and checks Alertmanager's e-mail counters (sent up, failed unchanged). New build step `alertmanager` in `build_k8s_stack.sh`. Run on the lab 2026-11-02: the receiver is configured, the test alert is delivered by e-mail (see the entries above for the later changes).
- Kubernetes cluster, step 19 (part 4): `manifests/k8s_network_lockdown_cert_manager.scala` gives the namespace cert-manager default-deny network policies (`orphera-netpol apply cert-manager api nodes`: the API server, and the API server's calls to the webhook), then tests that the deployments are available, a Certificate is admitted and issued by `orphera-ca` and verifies against the cluster CA, and the webhook still refuses an invalid Certificate; it removes the policies again if a check fails. New build step `lockdowncm` in `build_k8s_stack.sh`. Run on the lab 2026-11-02: all 7 checks passed.
- Tab completion of secret names after `orphera secrets get|set|rm|generate` (from `orphera secrets list`; names only, never values). Run on the lab 2026-11-02: completion lists the secret names.
- `orphera deploy-agent` skips a node that already runs the package's version (`[tst7] already running 0.1.207, skipped`) and installs on the rest; `--force` installs on every node anyway. At most `--parallel <n>` nodes (default 8) are sent the package at a time, so a 42 MB package no longer goes to every node at once. Not yet built or run.
- `orphera deploy-agent --go` installs the Go agent: it takes the newest `orphera-agent_*+go_amd64.deb` (apt nodes) or `orphera-agent-*+go-1.x86_64.rpm` (dnf nodes) from `agent-go/`, so the long `--agent agent-go/…` path is no longer needed. Not combinable with `--agent`; completion offers it. Not yet built or run.
- Tab completion for `utils/vmctl.sh`: the actions, the options of each action, VM names from the config directory and hypervisor names from the `hypervisor:` values in it (installed with the `orphera` completion).
- `utils/list-vms.sh` (and `vmctl.sh list`) shows an AUTOSTART column: whether libvirt starts the VM when the hypervisor boots.
- `manifests/kvm_autostart.scala` and `utils/vmctl.sh autostart add|remove`: turn libvirt autostart on or off for named VMs, for every VM on given hypervisors (`--hypervisor`, repeatable), or for every VM on every hypervisor (`--all`). Not yet run on the lab.
- `utils/vmctl.sh list [<hypervisor>...]`: runs `list-vms.sh` (every VM with its state, vCPUs and memory) for the named hypervisors, or for all of them when none is given.
- `manifests/kvm_shutdown_all.scala` and `utils/vmctl.sh shutdown-all <hypervisor>...`: shut down every running VM on the named hypervisors, gracefully, and wait. Lists
  only unless `--yes`; `--wait`, `--force` (power off the stragglers) and `--except`; the VM named like the orchestrating machine is never touched. Not yet run on the lab.
- `manifests/kvm_start_all.scala` and `utils/vmctl.sh start-all <hypervisor>...`: start the VMs that `shutdown-all` shut down (recorded in
  `/var/lib/orphera/shutdown-all.vms` on the hypervisor), or with `--all` every shut-off VM; retries, removes stale Open vSwitch ports first, `--dry-run`, `--except`. Not yet run on the lab.
- `kvm_vm_start.scala` and the hard mode of `kvm_vm_reboot.scala` remove stale Open vSwitch `vnetN` ports (ports whose network device no longer exists) on the hypervisor before
  starting a VM, so the "vnetN is actually attached to bridge ..." start failure no longer happens; the retry stays as a backstop. Not yet run.
- `utils/vmctl.sh start|stop|reboot <vm>...`: runs `kvm_vm_start.scala`, `kvm_vm_stop.scala` and `kvm_vm_reboot.scala` by VM name, with `--retries`, `--wait`,
  `--force`, `--hard`/`--soft` mapped to their environment variables, and prints one line per step instead of the echoed script text. Not yet run on the lab.
- `manifests/kvm_vm_start.scala` retries a failed start, resume or reset (5 s apart), 3 times by default; `ORPHERA_VM_RETRIES=<n>` sets the number, 0 turns it off.
  An undefined domain is not retried. The start step of `kvm_vm_reboot.scala` (hard mode) retries the same way. libvirt sometimes fails a start with an Open vSwitch port error that clears on the next attempt (seen on gs2 and st0).
- `manifests/kvm_vm_stop.scala` and `manifests/kvm_vm_reboot.scala`: playbook forms of `utils/stop-vm.sh` and `utils/reboot-vm.sh` (one VM per run,
  `--config config/<vm>.yaml`; options through `ORPHERA_VM_WAIT`, `ORPHERA_VM_FORCE`, `ORPHERA_VM_MODE`). Not yet run; the scripts stay.
- `Task.RunCommand` takes `register` (YAML `register:`): the command's output is stored as a fact on the node, readable by later tasks and
  stages, including other nodes' as `{{{nodes.<node>.<name>}}}`. This is what lets a playbook decide on one node from what another reported.
- `manifests/galera_cold_start.scala`: the playbook form of `utils/galera-cold-start.sh` (read each node's committed position, bootstrap from the
  highest, start the others, wait for size 3; refuses on split brain, no position or diverged UUIDs). Not yet run; the script stays.
- `manifests/build_k8s_stack.sh`: builds the whole Kubernetes stack in dependency order (DNS, registry mirrors, node preparation, API VIP, kubeadm cluster,
  Cilium, cert-manager, ceph-csi, metrics, OIDC, Gateway, etcd backups, monitoring, logging, kubeadm-config, external-dns, Argo CD, Pod Security,
  network policies and lockdowns) and ends with `test_k8s.sh`. Options `--with-vms`, `--from STEP`, `--only STEP`, `--list`. It only applies playbooks,
  stops at the first failure and prints the resume command. Not yet run.
- Kubernetes cluster, step 1: the VMs. `config/tst30.yaml` to `config/tst39.yaml` and `inventory.yaml` define ten VMs on VLAN 103 (10.10.3.0/24, bridge
  `br-net103`, gateway 10.10.3.1, addresses 10.10.3.30-39): three control-plane nodes (tst30-tst32: 4 vCPU, 8 GiB, 40 GB plus a separate 20 GB disk
  for etcd), three infra workers (tst33-tst35: 4 vCPU, 12 GiB, 80 GB) and four workload workers (tst36-tst39: 4 vCPU, 16 GiB, 80 GB), spread over
  gs1, gs2, gs3 and st0 so that no host holds more than one control-plane node. Design: kubeadm and containerd, Cilium, ceph-csi on the existing Ceph
  cluster, cert-manager, Keycloak login (a new realm). The playbooks come in the next steps. The DNS records for the nodes are not in this repository.
- Kubernetes cluster, step 2: node preparation. `manifests/k8s_registry_mirrors.scala` adds pull-through registry mirrors on tst9
  for registry.k8s.io (:5001), Docker Hub (:5002) and ghcr.io (:5003) beside the quay.io one (:5000). `manifests/k8s_node_prep.scala`
  prepares tst30-tst39: swap off, kernel modules and sysctls, containerd (systemd cgroups, the four mirrors with the upstream registries
  as fallback), kubeadm, kubelet and kubectl from pkgs.k8s.io held at one minor version, kubelet `--node-ip`. `apt_cache_clients.scala`
  now includes tst30-tst39.
- Kubernetes cluster, step 3: `manifests/k8s_api_vip.scala` puts haproxy and keepalived on tst30-tst32 and holds 10.10.3.20
  (`api.k8s.ljalbinson.com`), forwarding port 8443 to port 6443 of the three API servers (a different port, because the API servers listen
  on 6443 on the same hosts).
- Kubernetes cluster, step 4: `manifests/k8s_cluster.scala` runs kubeadm: the etcd disk of each control-plane node is mounted at
  /var/lib/etcd, `kubeadm init` on tst30 (endpoint `api.k8s.ljalbinson.com:8443`, kube-proxy skipped for Cilium, pod network
  10.244.0.0/16, service network 10.96.0.0/12), tst31 and tst32 join as control-plane nodes one after the other, the seven workers
  join and are labelled `pool=infra` or `pool=workload`. The join token and certificate key are the secrets `k8s/bootstrap-token`
  and `k8s/certificate-key`. `k8s_cluster_teardown.scala` resets all ten nodes.
- Kubernetes cluster, step 5: `manifests/k8s_cilium.scala` installs Cilium with Helm from tst30: kube-proxy replacement, VXLAN
  tunnels, pod addresses 10.244.0.0/16, LoadBalancer addresses 10.10.3.100-119 announced with ARP by the infra nodes, the
  Gateway API CRDs and GatewayClass `cilium`, Hubble. It ends by creating an nginx Service of type LoadBalancer and requesting it.
- Kubernetes cluster, steps 6 to 8: `k8s_cert_manager.scala` installs cert-manager and the ClusterIssuer `orphera-ca`, which signs
  with a sub-CA of the Orphera Test CA (key made on tst30, request signed on tst6); `k8s_ceph_csi.scala` installs ceph-csi (RBD)
  against the lab Ceph cluster with the pool `k8s-rbd`, the user `client.k8s` and the default StorageClass `ceph-rbd`;
  `k8s_metrics_server.scala` installs metrics-server. Each ends with a test that uses the feature (a certificate issued and
  verified, a pod writing to a volume, `kubectl top nodes`).
- Kubernetes cluster, step 9: `manifests/k8s_oidc.scala` creates the Keycloak realm `k8s` (client `kubernetes`, groups
  `k8s-admins`, `k8s-developers`, `k8s-viewers` in a `groups` claim, four test users), makes the API servers accept its ID tokens
  (`--authentication-config`, usernames and groups prefixed `oidc:`), binds the groups to `cluster-admin`, `edit` and `view`,
  and encrypts Secrets in etcd with secretbox (`--encryption-provider-config`). The API servers are changed one at a time and the
  old manifest is put back if one does not become healthy. The last stage logs in each test user and checks what they may do.
- Kubernetes cluster, step 10: `manifests/k8s_gateway.scala` creates the wildcard certificate for `*.k8s.ljalbinson.com`, the
  Gateway `public` (HTTP redirecting to HTTPS, HTTPS with that certificate) at 10.10.3.100 and tests it with a published
  application. `manifests/test_k8s.sh` checks the whole cluster from scala0: nodes, etcd, the API VIP, Cilium, storage,
  certificates, Secret encryption, the Gateway; `FAILOVER=1` also moves the API VIP.
- Kubernetes cluster, step 11: `manifests/k8s_etcd_backup.scala` installs `orphera-etcd-backup` and an hourly timer on tst30-tst32:
  an etcd snapshot (checked with `etcdutl snapshot status`) and an archive of `/etc/kubernetes/pki`, kept locally (48) and
  uploaded to the bucket `etcd-backups` on the Ceph object gateway (168 per node) with a native RGW user that does not depend on
  Keystone. It also runs a first backup on every node and a restore test of the newest snapshot.
- Kubernetes cluster, step 12: `manifests/k8s_monitoring.scala` installs kube-prometheus-stack (Prometheus, Alertmanager, Grafana,
  node-exporter, kube-state-metrics) on the infra nodes with Ceph volumes, publishes Grafana at `grafana.k8s.ljalbinson.com`
  through the Gateway with Keycloak login (client `grafana` in the realm `k8s`, the group decides the Grafana role), and checks
  Prometheus and Grafana. The etcd, scheduler and controller-manager metrics are not scraped yet.
- Kubernetes cluster, step 13: `manifests/k8s_logging.scala` installs Loki (single binary, 30 GiB Ceph volume, 7 days) and Alloy on
  every node, which sends container logs to Loki labelled by namespace, pod, container, node and app, and adds Loki to Grafana as
  a data source. It checks that logs from kube-system arrive from all 10 nodes.
- Kubernetes cluster, step 14: `manifests/k8s_kubeadm_config.scala` adds the hand-made API server settings (Keycloak login, Secret
  encryption) to the `kubeadm-config` ConfigMap so `kubeadm upgrade` keeps them, makes the controller manager, scheduler and etcd serve
  their metrics on the node address (one node at a time, with rollback), checks with `kubeadm upgrade diff`, and switches on their
  Prometheus scrape jobs. It also gives kubelet a resolver file with each DNS server once (systemd-resolved lists them twice, so pods warned
  "Nameserver limits were exceeded"). New clusters get the metrics settings from `k8s_cluster.scala`; `k8s_monitoring.scala` now scrapes the three.
- Kubernetes cluster, step 15: DNS for the zone `k8s.ljalbinson.com`. `config/tst40.yaml` and `config/tst41.yaml` define two small VMs
  (10.10.3.40 and 10.10.3.41, on st0 and gs2) and `manifests/k8s_dns.scala` runs BIND on them: tst40 primary, tst41 secondary, the zone
  seeded with `api` and the `*` wildcard, dynamic updates only with the TSIG key `external-dns`. The parent zone `ljalbinson.com` needs a
  delegation to them (the playbook says which records to add and which to remove).
  Resolvers that use `forwarders` also need a `forward` zone for `k8s.ljalbinson.com` pointing at the two servers.
- Kubernetes cluster, step 16: external-dns. `manifests/k8s_external_dns.scala` installs external-dns (RFC 2136, TSIG key `external-dns`) so
  HTTPRoute and annotated Service hostnames under `k8s.ljalbinson.com` are written to the BIND primary on tst40 and removed again when the
  object goes; it owns only records it created (TXT registry), so `api` and the wildcard stay. `k8s_dns.scala` now also lets the key transfer
  the zone, which external-dns needs to list it; run `k8s_dns` again first. The test creates a route, checks the record and its TXT
  record, deletes the route and checks both are gone.
- Kubernetes cluster, step 17: Argo CD. `manifests/k8s_argocd.scala` installs Argo CD (Helm chart argo/argo-cd, namespace `argocd`, infra nodes) at
  `https://argocd.k8s.ljalbinson.com`, signing in with Keycloak (client `argocd`; k8s-admins admin, k8s-developers view and sync, k8s-viewers
  read-only) and keeping the local `admin` account. The test syncs a one-ConfigMap Application from `k8s/argocd-test` in this repository and removes it again.
  Argo CD does not request an OIDC scope `groups` (the realm has none; the client's mapper supplies the claim).
- Kubernetes cluster, step 18: Pod Security. `manifests/k8s_pod_security.scala` gives the API servers a cluster-wide default (enforce `baseline`,
  audit and warn `restricted`, `kube-system` exempt; `ceph-csi-rbd` and `monitoring` labelled `privileged`), checks first that no running pod would be
  refused, changes the three kube-apiserver manifests one at a time, adds the flag to the kubeadm-config ConfigMap, and tests with server-side dry runs.
  `k8s_kubeadm_config.scala` also watches `admission-control-config-file` in its upgrade check.
  It also restarts the Cilium operator afterwards: the API server restarts make its Gateway controller give up, and new HTTPRoutes are then never accepted.
- Kubernetes cluster, step 19 (part 1): network policy tooling. `manifests/k8s_network_policy.scala` installs `/usr/local/sbin/orphera-netpol` on tst30
  (`apply NAMESPACE [api] [gateway] [world] [scrape]`, `remove`, `show`: default deny with the namespace's own pods and CoreDNS allowed, plus optional
  CiliumNetworkPolicies for the API server, the Gateway, the Internet and Prometheus) and tests it on two throw-away namespaces. No existing namespace is changed.
- Kubernetes cluster, step 19 (part 2): `manifests/k8s_network_lockdown.scala` gives external-dns, argocd and logging default-deny network
  policies (`orphera-netpol apply`, with only the access each needs), tests each end to end and removes a namespace's policies again if its test fails.
  `orphera-netpol` gained the option `nodes` (ingress from the nodes and the API server).
- Kubernetes cluster, step 19 (part 3): `manifests/k8s_network_lockdown_monitoring.scala` gives the namespace monitoring default-deny network policies
  (API server, Gateway, Keycloak, the nodes and the cluster allowed) and tests Prometheus targets, Grafana, the operator's webhook and Alertmanager,
  removing the policies again if a test fails. `orphera-netpol` gained the option `cluster` (egress to everything inside the cluster).
- README: the Kubernetes example now lists all steps, 1 to 17, with the notes on Keycloak groups, DNS delegation and the tests.
- README: the Kubernetes example also covers Pod Security (step 18) and the network policies (step 19).
- README: a table of the other playbooks in `manifests/` (teardowns, etcd and Galera maintenance, WordPress, the manual Ceph steps) that were not described anywhere in it.

### Changed
- `vmctl.sh` (`list`, `autostart ... --all`), `list-vms.sh` and `vmctl` tab completion take "every hypervisor" from the inventory group `hypervisors`; if there is no such group, from the environment variable `HYPERVISORS`; if that is empty, from `gs1 gs2 gs3 st0` (the new `hypervisor_list` in `utils/orphera-sources.sh`). Before, it was `$HYPERVISORS` or the static list, and completion used the `hypervisor:` values of the VM configs. While the group exists `HYPERVISORS` has no effect. `make check-scripts` covers the order. Not yet run on the lab.
- The command-line package installs in the standard (FHS) directories instead of `/opt/orphera`: `/usr/bin/orphera` (the launcher itself, not a link), `/usr/lib/orphera` (the jars and `orphera-env.sh`), `/usr/share/orphera` (manifests, utils, catalogues, schemas, files, examples), `/usr/share/doc/orphera` (README, CHANGELOG, LICENSE, docs) and `/usr/share/bash-completion/completions/orphera`. `ORPHERA_ROOT` is now `/usr/share/orphera`. The site (`~/.config/orphera`, `/etc/orphera`) and run state (`~/.local/state/orphera`) are unchanged, and upgrading over an `/opt/orphera` package needs nothing special. The tarball unpacks as `orphera-<version>/` with `bin/`, `lib/orphera/` and `share/` and still runs from anywhere. New `make install` / `make uninstall` (`PREFIX`, default `/usr/local`, and `DESTDIR`) install the same layout from jars already built, and refuse to overwrite the checkout launcher of `make orpheracli`. `make check-package` checks the new layout, `--prefix`, and that the rpm's `%files` and the staged tree match. Checked here with stand-in jars (`make check-package`, and `make install`/`uninstall` into a `DESTDIR`); built and installed on the lab 2026-11-03: the `.deb` on tst42 (Ubuntu, fresh install) and the `.rpm` on tst8 (Rocky 10, upgrade from the 0.1.202 `/opt` package, which left nothing in `/opt`); `orphera version` and the packaged scripts' defaults checked on both.
- Braceless syntax in the last places that still used braces for definitions and `match`: `CloudConfigTemplate`, `NetworkConfigTemplate` (and its `vlan match`) and `MetaConfigTemplate` in `kvm_zfs_vm_provision.scala` and `kvm_native_vm_provision.scala`, and a lambda in `SecretsCheck.scala`. No change in behaviour. Not compiled here (no sbt); `make fmt-manifests` parses the manifests, `make test` compiles `SecretsCheck`.
- `utils/vmctl.sh`: groups and VM names are now handled in the order they are given on the command line, so `start --node-groups lustre-servers 49 50` starts the Lustre servers before the clients (before, VM names always came before group members, which started the clients first). Options may now also come after the VM names (`start tst5 --retries 2`); before, an option after a name was taken for a VM name. Tested here against a stand-in for `orphera`; not yet run on the lab.
- `kvm_autostart.scala` (and so `utils/vmctl.sh autostart`) reports autostart as `on` or `off` ("tst41: autostart is already off", "tst40: autostart turned on") instead of virsh's raw `enable`/`disable` ("autostart is already disable"). Not yet run on the lab.
- `k8s_alertmanager.scala`: the alert mails have their own short HTML body (alert, severity, summary, labels) ending with a link to the alerts page in Grafana (`ORPHERA_ALERT_LINK`), instead of Alertmanager's default body whose "View in Alertmanager" link is an internal cluster address (`http://kps-alertmanager.monitoring:9093/...`). Run on the lab 2026-11-02: the new mail body renders.
- `k8s_alertmanager.scala` now logs in to the mail server (iRedMail submission: port 587, STARTTLS required) with the account named by `ORPHERA_ALERT_SMTP_USER` (default: the sender address). The password is the secret `alertmanager/smtp` (set it with `orphera secrets set` before the first run), kept in the Kubernetes Secret `alertmanager-smtp` and read by Alertmanager from a file, not from the Helm values. `ORPHERA_ALERT_AUTH=0` (with `ORPHERA_ALERT_SMTP_PORT=25`) gives the old unauthenticated behaviour; `ORPHERA_ALERT_INSECURE_TLS=1` skips the certificate check for a self-signed mail certificate. Run on the lab 2026-11-02: authenticated delivery to mail.ljalbinson.com works (attempts up, failed unchanged, mail received).
- `mk-new-and-empty.sh` and `par-mk-new-and-empty.sh` now reboot each VM (`orphera reboot --wait`) after `dist-upgrade`, so a new VM comes up on the kernel the upgrade installed instead of the one it was built with. Run on the lab 2026-11-02: a rebuilt tst42 came up after the reboot (uptime 2 minutes, kernel 6.8.0-147).
- `mk-new-and-empty.sh`, `par-mk-new-and-empty.sh` and `rebuild_openstack_from_scratch.sh` no longer look for a Scala `.deb` in the current directory: without `-a` they leave the choice to `orphera bootstrap`, which installs the Go agent from `agent-go/`. `-a <file>` still names a package (for the Scala agent, its `.deb`). Not yet run on the lab.
- `kvm_zfs_vm_provision.scala` and `kvm_native_vm_provision.scala` no longer mark a new VM for libvirt autostart; set `ORPHERA_VM_AUTOSTART=1` to get the old behaviour (or `utils/vmctl.sh autostart add <vm>` afterwards). Not yet run on the lab.
- The Go agent is now the default: `deploy-agent` and `bootstrap` install the newest package from `agent-go/` unless given `--agent <path>`; `deploy-agent --scala` uses the Scala agent's newest package in the current directory (`--go` is still accepted and changes nothing). `make release` now builds the Go packages too when Go is installed. If no Go package has been built, the commands say so and name `--scala`. Not yet built or run.

### Fixed
- `lustre_cluster.scala`, Rocky clients: `dnf install kmod-lustre-client` failed on tst50 with hundreds of "nothing provides kernel(...)" lines, because the package is built for the EL 9.7 kernel and dnf will only install it next to a kernel with the same symbol versions. The packages-clients stage now downloads the package, reads the kernel it is built for from its file list, and installs that kernel first (from the Rocky vault when it has left the current repositories).
- `lustre_client.scala` and `lustre_cluster.scala`: the client mount stage failed on a dead Lustre mount (the client evicted, or the file system rebuilt or force-unmounted under it): `mkdir` and `mountpoint` on it return "Cannot send after transport endpoint shutdown". A Lustre mount whose root cannot be read within 15 seconds is now detached (`umount -l`) and mounted again; `stat` on such a mount can block rather than fail, so it runs under `timeout`, and `umount -f` (which can block too) is not used. Seen on tst49 after a teardown and rebuild of the servers on 2026-11-03.
- `k8s_alertmanager.scala`: the custom mail body arrived empty because Orphera renders Mustache in any command text containing `{{`, which removed the `{{ }}` fields before the script ran. The script now writes the body with `@L@`/`@R@` placeholders and turns them into braces on the node; the test checks the loaded config for a template field. Run on the lab 2026-11-02: the mail arrives with the heading, severity, summary, labels and the Grafana link.
- `k8s_kubeadm_config.scala`: the host-network DNS probe pod now runs in `kube-system`; the `default` namespace enforces the `baseline` PodSecurity level, which rejects `hostNetwork`. Run on the lab 2026-11-02: the DNS check passes and the playbook completes (the Keycloak login, Secret encryption and metrics settings are kept by `kubeadm upgrade diff`; etcd, scheduler and controller manager scraped on all three nodes).
- `k8s_alertmanager.scala`: the mail relay refused every message (`554 5.7.1 Helo command rejected ... (localhost)`) because Alertmanager says HELO `localhost`; it now sets `smtp_hello` (default `alertmanager.k8s.ljalbinson.com`, `ORPHERA_ALERT_SMTP_HELO`). The test also counted delivery attempts as successes; it now requires attempts minus failures to rise and shows the relay's error from the log. Not run yet.
- `k8s_monitoring.scala` no longer drops the Alertmanager e-mail receiver when it is run again: `helm upgrade` without `--reuse-values` reset every setting not in its own values file, so the playbook now also passes `alertmanager-values.yaml` (written by `k8s_alertmanager.scala`) when that file exists. Not compiled or run yet.
- A command that first reads every node's facts (`deploy-agent`, `facts`) now says which node could not be reached, e.g. `[tst7] unreachable: UNAVAILABLE: io exception`, and lists every failed node, instead of printing a bare `Error: UNAVAILABLE: io exception`. Not yet built or run.
- `manifests/gen_set_dns.scala` drops repeated DNS servers and search domains (e.g. `dns1` equal to `dns2`) before writing, so `resolv.conf` and the resolved drop-in no longer get duplicate entries, and `round_robin` no longer counts a repeat towards its 2-3 server limit. Not yet run on the lab.

## [0.1.207] - 2026-10-30

The agent's code is unchanged from 0.1.206; the orchestrator's `Container` takes `args`. New playbooks: Keycloak with Keystone federation, single sign-on into Horizon and Skyline (both now on HTTPS) with Keycloak groups deciding roles, Trove, Telemetry, Skyline, Magnum, Octavia, tenant networking, the Kolla image builder, RGW, Manila, Barbican, Heat and Designate; VirtualBMC and `move-vm.sh`.

### Added
- Keycloak groups decide a federated user's access. The Keycloak client `keystone` puts a `groups` claim (group names) in its
  tokens; Keystone's vhost passes several values with `;` between them (`OIDCClaimDelimiter`), which is what the mapping splits on;
  the mapping puts users of `openstack-admins`, `openstack-members` and `openstack-readers` in the Keystone groups
  `keycloak-admins` (admin on project admin, Default: cloud admin), `keycloak-members` (member on keycloak-demo) and
  `keycloak-readers` (reader on keycloak-demo). A user in none of them is refused; the old catch-all group `keycloak-users` is
  removed. New test users `kcadmin`, `kcreader` and `kcnogroup` beside `kcdemo` (now in `openstack-members`), with the secrets
  `keycloak/kcadmin`, `keycloak/kcreader`, `keycloak/kcnogroup`. `check` logs each in and checks roles, that only `kcadmin` can list
  users, and that `kcnogroup` is refused; `openrc` takes a user name. Run `keystone_single_node.scala` (for the delimiter), then
  `keycloak_single_node.scala`. Run on the lab: `check` gives kcadmin admin (with the implied manager, member and reader) on
  Default/admin, kcdemo member and reader and kcreader reader on keycloak/keycloak-demo, refuses kcnogroup; `test_keycloak.sh` 13
  of 13.
- Horizon and Skyline on HTTPS (same ports, 8080 and 9999), so the WebSSO login stays on HTTPS: Safari refused, without a message,
  to post the token from Keystone's HTTPS page to the plain-HTTP dashboard and stopped at "Please wait...". tst13 gets one certificate
  from Keystone's test CA, in `/etc/orphera/tls` (key made on tst13, signed on tst6, as for Keycloak); horizon_single_node.scala and
  skyline_single_node.scala each make it when missing. Horizon: mod_ssl in its vhost, Secure cookies, `CSRF_TRUSTED_ORIGINS` on https,
  its check helper and health check on https. Skyline: the image's `SSL_CERTFILE` and `SSL_KEYFILE` with a copy of the key owned by the
  image's user, `ssl_enabled: true`, helper and health check on https. Keystone's `trusted_dashboard` addresses, the Keycloak helper's
  `sso-check`, `test_horizon.sh`, `test_skyline.sh` and `build_openstack_stack.sh` follow. Browsers must trust the test CA.
  Run on the lab: `test_horizon.sh` 7 of 7 and `test_keycloak.sh` 12 of 12 (with `NO_APPLY=1`); single sign-on into Horizon works
  from Chrome and Safari on a Mac that trusts the test CA. `sso-check` sends a `Referer` with Horizon's login form, as browsers do:
  Django refuses an HTTPS form post without one.
- Single sign-on (WebSSO) through Keycloak for Horizon and Skyline. `keystone_single_node.scala` makes mod_auth_openidc also an OpenID
  Connect client of Keycloak (client `keystone`, `/redirect_uri`, new secret `keystone/oidc-crypto`) on the two websso paths, writes its
  own `sso_callback_template.html`, and sets `[federation] remote_id_attribute`, `sso_callback_template` and two `trusted_dashboard` lines
  (the file is now written as text, so the multi-valued option can repeat; the first value is still checked by the catalogue; the vhost is
  now mode 600). `horizon_single_node.scala` offers "Keycloak (realm openstack)" (`WEBSSO_*`), and its own login check names the password
  method. `skyline_single_node.scala` sets `sso_enabled`, `sso_protocols: [openid]` and `sso_region`. The Keycloak helper's
  `sso-check [horizon|skyline|all]` does the browser flow end to end; `test_keycloak.sh` (unless `SKIP_SSO=1`) and the `keycloak` step of
  `build_openstack_stack.sh` run it. The dashboards must be opened by the names Keystone trusts, and the browser must trust the test CA.
  Run on the lab: `test_keycloak.sh` 12 of 12 with `NO_APPLY=1` (both dashboards sign `kcdemo` in). The check sends a browser's
  `Accept` and `User-Agent` headers: mod_auth_openidc answers a request that does not look like a browser with 401 instead of sending
  it to Keycloak.
- Keycloak with Keystone federation. `manifests/keycloak_single_node.scala` runs Keycloak (`quay.io/keycloak/keycloak:26.8.1`, `KEYCLOAK_IMAGE`
  overrides) as one container on a new VM, tst26 (`config/tst26.yaml`, 10.10.5.38, on gs1, 2 vCPU, 4096 MiB): HTTPS on 8443 with a certificate
  signed by Keystone's test CA on tst6 (the request travels to tst6 and the certificate back with `DistributeFile`), health on 9000, the database
  `keycloak` on Galera. The helper `orphera-keycloak-api` makes the realm `openstack`, the client `keystone` and the test user `kcdemo` in
  Keycloak, and the domain, project, group, identity provider, mapping and protocol in Keystone, and `check` logs the user in end to end.
  `keycloak_teardown.scala` undoes it and `test_keycloak.sh` checks it. New secrets: `keycloak/db`, `keycloak/admin`, `keycloak/keystone-client`,
  `keycloak/demo-user` (in `utils/rotate-lab-secrets.sh`). `build_openstack_stack.sh` has a `keycloak` step after `skyline`. The unit is written by the playbook with `start` added
  to the ExecStart line, because manifests compile against the installed orchestrator jar, which does not have `Container.args` until
  the next build. `openrc` prints the environment for the CLI, with the test CA and the client virtualenv. Run on the lab:
  `test_keycloak.sh` 12 of 12 (a wrong password is refused with HTTP 400 in Keycloak 26.8; the test accepts 400 or 401), and
  `openstack token issue` as `kcdemo`.
- `keystone_single_node.scala` loads mod_auth_openidc when the image has it (a warning and no federation when it does not), checks Keycloak
  bearer tokens on the federation path of identity provider `keycloak`, copies the CA into the container for that, and sets `[auth] methods =
  password,token,openid,application_credential`. Run it again before keycloak_single_node.scala. Nothing changes for password logins.
- `Container` takes `args`, the words after the image (Keycloak's entrypoint needs `start`); Kolla containers have none, so their units are
  unchanged. Checked in `ContainerCheck`.
- Trove (database as a service), part one: the service. `manifests/trove_single_node.scala` runs trove-api (8779), trove-taskmanager and
  trove-conductor as containers on a new VM, tst25 (`config/tst25.yaml`, 10.10.5.37, on gs3, 2 vCPU, 4096 MiB), with the `trove` database on Galera and
  the RabbitMQ vhost `trove` on tst10. The helper `orphera-trove-api` registers the user `trove` and the service type `database` in Keystone, makes
  the guests' security group `trove-mgmt` and keypair `trove-mgmt` in project `service`, finds the management network (the flat network
  `provider`; `TROVE_MGMT_NETWORK` overrides) and checks that an admin request to the API works. `trove_teardown.scala` undoes it and
  `test_trove.sh` checks it. New secrets: `trove/db`, `trove/service`, `trove/rabbit`. The images are in the Kolla build list and
  `python-troveclient` is in the client setup. `build_openstack_stack.sh` has a `trove` step after `telemetry`. The guest image and the MySQL datastore
  (part two) are in the next entry. Run on the lab: `test_trove.sh` 12 of 12, first run.
- Trove, part two: the guest image and the MySQL datastore. `manifests/trove_guest_image.scala` builds an Ubuntu noble guest image on tst21 with
  diskimage-builder, using the elements of the Trove `stable/2025.1` source (guest agent put into the image, Docker for the database container),
  uploads it to Glance (public, tags `trove` and `mysql`), makes the flavor `orphera.trove` and registers the datastore `mysql` version `8.0.29`
  (`TROVE_MYSQL_VERSION`) with `trove-manage` in a one-off container; `TROVE_REBUILD_IMAGE=1` builds the image again. The helpers
  `orphera-trove-image` (tst21) and `orphera-trove-db` (tst25) upload, check and test. `trove_guest_image_teardown.scala` undoes it
  (`TROVE_REMOVE_BUILD=1` also removes the built image). `test_trove_guest.sh` makes a real MySQL instance, waits for ACTIVE and HEALTHY, reads the
  version of mysqld in the guest's container over ssh (and reports whether port 3306 is reachable) and deletes the instance. `build_openstack_stack.sh` runs it in the `trove` step. Run on the lab: `test_trove_guest.sh` 9 of 9, after the Nova, Cinder, compute and Neutron fixes below (the first attempts failed on each).
- IPMI control of VMs through VirtualBMC. `manifests/virtualbmc.scala` installs it on the hypervisors (default gs1, gs2, gs3, st0; `VBMC_HOSTS`
  chooses): a virtualenv in `/opt/virtualbmc` (the libvirt bindings from apt), the unit `orphera-vbmcd.service`, and `/etc/orphera-vbmc.conf`
  (root only) with user `admin` and the first 16 characters of the new secret `vbmc/password` (IPMI 2.0 passwords are at most 20 bytes). `utils/vbmc-vm.sh` makes, starts, stops and removes the
  endpoint of each VM (UDP port 6230 plus the VM number, on its hypervisor), lists them, and runs `power` (on, off, soft, cycle, reset, status)
  and `bootdev` (pxe, disk, cdrom) with ipmitool, the way Ironic's ipmi driver reaches a VM. `virtualbmc_teardown.scala` undoes it and
  `test_virtualbmc.sh` checks it (`TEST_VM=tstN`, `POWER_CYCLE=1`). The secret does not travel in a command: the script reads the password
  from the file on the hypervisor. Run on the lab (gs3, tst24): `test_virtualbmc.sh` 6 of 6, including `ipmitool chassis power status` agreeing
  with libvirt; power cycling and `bootdev` are not tested yet.
- `utils/move-vm.sh <vm> <hypervisor>` moves a ZFS-provisioned VM between hypervisors (cold move). It checks the domain and dataset on the
  source (disks only inside `tank/kvm/<hypervisor>/<vm>`, no libvirt snapshots, no passthrough devices or NVRAM), the destination (no
  clashing domain or dataset, the bridges, free space, memory, a free port) and the CPU vendor, shuts the guest down, sends a ZFS snapshot with
  `zfs send | nc | zfs receive`, compares the file names and sizes on both sides, defines the domain on the destination from the source XML with
  the dataset path changed, undefines it on the source, sets `hypervisor:` in `config/<vm>.yaml`, starts the VM if it was running and waits for
  its agent. `--dry-run` prints the plan, `--delete-source` removes the source dataset afterwards. A failure before the source is undefined removes
  what was made on the destination and restarts the VM on the source. The stream is not encrypted. Not run on the lab yet; the checks and the
  dry run were exercised against stand-in `orphera`, `virsh` and `zfs` commands.
  Run on the lab (tst24, gs3 to gs2): the move worked. The first start failed because libvirt picked a tap name that a stale Open vSwitch
  port on another bridge still held; the script now tries the start twice.
- Skyline dashboard on tst13 beside Horizon (http://tst13:9999/). `manifests/skyline_single_node.scala` creates the `skyline` database on Galera and
  the Keystone user `skyline`, installs PyMySQL into a host directory with the image's own Python, writes `skyline.yaml`, runs the documented
  `skyline_bootstrap` migrations and runs one container from `docker.io/99cloud/skyline` (`SKYLINE_IMAGE` overrides), restarting it when the
  Keystone catalog changes because the image writes its nginx file from the catalog at start. The helper `orphera-skyline-api` registers the
  user and checks the console, the API docs and an admin login. `skyline_teardown.scala` undoes it and `test_skyline.sh` checks it. New secrets:
  `skyline/db`, `skyline/service`, `skyline/secret-key`. `build_openstack_stack.sh` has a `skyline` step after `telemetry`. Run on the lab: `test_skyline.sh` 10 of 10. The Monitor Center has no
  menu entry in this Skyline build, but `/monitor-center/physical-node-admin` works and shows the Prometheus data.
- `manifests/build_openstack_stack.sh` has two more steps: `observability` (observability_stack and observability_extended on tst7, before
  `telemetry`, which stores its metrics in that Prometheus) and `build` (kolla_build.scala on tst21, then `orphera-kolla-build sources refresh` and
  `build`; only with the new `--with-build`, or `--from build` / `--only build`; hours the first time, and an existing
  `/etc/kolla-build/images.txt` is not rewritten). Not run yet.
- Telemetry (Ceilometer and Aodh) on a new VM, tst24 (`config/tst24.yaml`, 10.10.5.36, on gs3, 2 vCPU, 4096 MiB), with the Prometheus on tst7 as the
  metrics store. `manifests/telemetry_single_node.scala` runs ceilometer-central, aodh-api (8042, Apache),
  aodh-evaluator and aodh-notifier as containers on tst24, and ceilometer-compute on tst17 and tst18 (libvirt through `/run/libvirt`). Each polling agent
  exposes its samples itself on port 9101 (`[polling] enable_prometheus_exporter`; no notification agent or pipeline.yaml); Prometheus scrapes the three exporters through `/etc/prometheus/scrape.d/openstack-telemetry.yml`. The helper
  `orphera-telemetry-api` registers Aodh (`alarming`), Prometheus (`prometheus`) and the users `aodh` and `ceilometer` in Keystone, and checks
  that Ceilometer series reach Prometheus and that two PromQL alarms reach the states alarm and ok. `telemetry_teardown.scala` undoes it and
  `test_telemetry.sh` checks it. New secrets: `aodh/db`, `aodh/service`, `aodh/rabbit`, `ceilometer/service`, `ceilometer/rabbit`. The images are
  in the Kolla build list. The notification agent and the Aodh listener are not run (no service publishes notifications yet). The playbook
  The Aodh configuration sets `[database] connection_recycle_time = 20`, because haproxy on the Galera VIP closes connections idle for 30 s
  and the evaluator's pooled connection otherwise dies between cycles (oslo.db then fails in its error handler and never reconnects).
  The Aodh containers get `PROMETHEUS_HOST` and `PROMETHEUS_PORT`: python-observabilityclient reads the Prometheus address only from those
  (or a `prometheus.yaml`), and without them the evaluator does not load its `prometheus` type and skips the alarms.
  and its test have not been run.
- `observability_stack.scala` and `observability_extended.scala` write `scrape_config_files: /etc/prometheus/scrape.d/*.yml` into
  `prometheus.yml` (and make the directory), so a scrape job kept in a separate file survives their whole-file rewrites; this needs Prometheus 2.43
  or later. `test_observability_stack.sh` ignores the `ceilometer` job.
- `utils/scan-vm-sizes.sh` compares every VM's CPU and memory three ways: the config file (`cpu:` and `memory:`), libvirt on the hypervisor
  (`virsh dominfo`, with the VM's state) and the running guest (`nproc` and `MemTotal`, accepted from `GUEST_MEM_MIN_PCT`, default 88, up to the
  configured size). It prints one row per VM with totals, lists VMs that libvirt has but no config file describes, and exits 1 on any
  difference or unreachable hypervisor. Read-only. Run on the lab: all 26 VMs agree (it found tst23 at 8192 MiB in libvirt against 6144 in its config, since corrected).
- Magnum (Kubernetes clusters as a service, Cluster API Helm driver), in two playbooks on tst23. Run on the lab: `test_magnum.sh` 12 of 12,
  and two complete cycles of a real cluster (one control-plane node, one worker) made through Magnum, queried at its API address and deleted.
  - `manifests/capi_management_cluster.scala` makes the Cluster API management cluster: single-node k3s, Cluster API, CAPO, ORC
    (`ORC_VERSION`, default v2.0.3; CAPO needs its CRDs and clusterctl does not install it), cert-manager, the Azimuth addon provider and
    OpenStack janitor, helm and clusterctl, and a kubeconfig for the driver. It checks that the CAPO webhook has an endpoint. Versions are
    recorded in `/var/lib/orphera/capi/versions.txt`; `K3S_VERSION`, `CAPI_VERSION`, `CAPO_VERSION`, `ADDON_PROVIDER_VERSION` and
    `JANITOR_VERSION` pin them. The addon provider defaults to 0.15.1: 0.16.x installs add-ons with Helm 4, which waits for custom resources to
    become ready, and the NVIDIA GPU operator's `ClusterPolicy` never does on a cluster without GPUs or a Prometheus `ServiceMonitor` CRD, so
    every Magnum cluster stayed in `CREATE_IN_PROGRESS`. `capi_management_cluster_teardown.scala` undoes it and
    `test_capi_management_cluster.sh` checks it (14 of 14).
  - `manifests/magnum_single_node.scala` runs magnum-api (9511) and magnum-conductor as Kolla containers with the database on Galera and a
    `magnum` vhost on RabbitMQ. It registers service type `container-infra`, the user `magnum` and the trustee domain `magnum` in Keystone,
    passes Keystone's CA to the driver, makes the flavor `orphera.k8s`, uploads a Kubernetes node image (Azimuth manifest; `K8S_VERSION`,
    `K8S_MINOR` or `K8S_IMAGE_URL` choose it), makes the template `orphera-k8s` and checks itself with a real cluster.
    `magnum-capi-helm` and helm are installed into a host directory that the containers mount, with `PYTHONPATH` set (`podman build` and
    `podman commit` both failed on the Kolla images). The Kolla image also contains the other Cluster API driver, `magnum_cluster_api`;
    it fails without a kubeconfig, so its five entry points are listed in `[drivers] disabled_drivers`. `MAGNUM_DNS` (default 192.168.1.70,
    the lab resolver) must resolve the Keystone name: with 1.1.1.1 the cluster's cloud controller could not reach Keystone and nodes never
    got a provider ID. `MAGNUM_CHART_VERSION` (default 0.26.0) and `MAGNUM_CAPI_HELM_SPEC` are overridable. `magnum_teardown.scala` undoes
    it and `test_magnum.sh` checks it.
  - Also: secrets `magnum/*` in `rotate-lab-secrets.sh`, `python-magnumclient` in the client setup, the Magnum images in `kolla_build.scala`,
    a `magnum` step in `build_openstack_stack.sh`, and `docs/orphera-lab-installed-items.xlsx`, an inventory of what is installed on every VM.
- Load balancing: `manifests/octavia_single_node.scala` runs Octavia (API on 9876, worker, health manager, housekeeping; the Amphora
  provider) as Kolla containers on tst19, with the database on Galera and an `octavia` vhost on RabbitMQ (tst10), and registers service type
  `load-balancer`, the user `octavia` and the five `load-balancer_*` roles in Keystone. It also makes, in project `service`, the VXLAN network
  `lb-mgmt-net` (192.168.200.0/24), two security groups, the flavor `orphera.amphora` and a Neutron port for the health manager that
  `orphera-octavia-hm-port.service` plugs into `br-int` as `o-hm0`; downloads the Octavia project's test amphora image
  (`test-only-amphora-x64-haproxy-ubuntu-noble.qcow2`) on the node and uploads it to Glance with the tag `amphora`; and makes its own server
  and client certificate authorities with openssl. `octavia_teardown.scala` undoes it, `test_octavia.sh` checks it, including a load
  balancer whose address answers an HTTP request through its amphora, and `build_openstack_stack.sh` has an `octavia` step after `rgw`. New
  secrets: `octavia/db`, `octavia/service`, `octavia/rabbit`, `octavia/ca-passphrase`, `octavia/heartbeat-key` (in `rotate-lab-secrets.sh`).
  `python-octaviaclient` is installed by `openstack-client-setup.sh`, and the Kolla builder's default list has the four Octavia images
  (append them to an existing `/etc/kolla-build/images.txt`, then `sources refresh`). The test image is for tests only. Not yet run: the
  first run on scala0 is the first compile.
- Tenant networking: `neutron_single_node.scala` now has the router service plugin, VXLAN tenant networks (VNI 1-1000, `l2population`, the
  node's management address as tunnel endpoint) and a fourth container, `neutron-l3-agent` (legacy routers, no metadata proxy), so routers
  and floating IPs work with the flat provider network as the external network. `nova_compute.scala` gives the compute nodes' Open vSwitch
  agents the matching tunnel settings, `neutron_teardown.scala` removes the L3 agent, the Kolla builder's default list includes
  `neutron-l3-agent` (append it to an existing `/etc/kolla-build/images.txt`), and `test_neutron.sh` checks that the L3 agent is alive and makes
  and removes a VXLAN network, a router with a gateway and a floating IP (`orphera-neutron-api tenant-cycle`). Existing labs: re-apply
  Neutron, then Nova compute, and mark the flat network external (`openstack network set --external <name>`). Not yet run: the first run
  on scala0 is the first compile.
- `utils/openstack-minimal-env.sh`: builds a minimum OpenStack environment and boots Ubuntu 26.04 in it (project and user `demo`, the
  Ubuntu 26.04 image from cloud-images.ubuntu.com with its checksum verified, a flavor, the flat provider network and subnet, a security
  group, a key pair and a server), checks that the guest booted, and removes it again with `down [--all]`. With the L3 agent it builds a VXLAN
  tenant network, a router and a floating IP (`NETWORKING=auto|tenant|flat`); without it the server sits on the flat provider network.
- Build the Kolla images from source: `manifests/kolla_build.scala` sets up tst21 (new in `inventory.yaml` and `config/tst21.yaml`) with
  kolla-build, a writable registry, a cache of the OpenStack source tarballs, a devpi pip cache, the apt cache and a local copy of the
  Ubuntu base image, and the `orphera-kolla-build` helper (`status`, `sources [refresh]`, `build [--refresh] [image ...]`). The OpenStack
  playbooks now try tst21's registry before tst9 and quay.io. `kolla_build_teardown.scala` undoes it (the caches are kept unless
  `KOLLA_BUILD_PURGE=yes`) and `test_kolla_build.sh` checks it (`BUILD=1` also builds keystone). Not yet run: the first run on scala0 is
  the first compile and the first build will need the kolla-build options checked.
- Object storage: `manifests/rgw_single_node.scala` runs the Ceph RADOS Gateway as a cephadm service (one daemon on tst0, port 8080) with the
  Swift and S3 APIs both authenticated by Keystone, and registers the service types `object-store` and `s3` and the user `rgw` in Keystone. The
  RGW options go into Ceph's configuration database, and the daemon is restarted only when they change. `rgw_teardown.scala` undoes it (the
  pools and their data are kept unless `RGW_PURGE_POOLS=yes`) and `test_rgw.sh` checks it, including an object made through Swift with a
  Keystone token and one through S3 with EC2 credentials. `build_openstack_stack.sh` has an `rgw` step after `manila`,
  `rebuild_openstack_from_scratch.sh` runs its test, `rotate-lab-secrets.sh` knows `rgw/service`, and `utils/openstack-client-setup.sh` installs
  `python-swiftclient`. Not yet run: the first run on scala0 is the first compile.
- Manila (shared file systems) on a new VM, tst22 (`config/tst22.yaml`, `inventory.yaml`): `manifests/manila_single_node.scala` runs the
  API, the scheduler and the share service as Kolla containers, with the database on Galera and a `manila` vhost on RabbitMQ (tst10), and
  registers service type `sharev2` and user `manila` in Keystone. The backend is CephFS exported over NFS-Ganesha: the playbook makes the
  filesystem `cephfs`, the NFS cluster `manila` and the cephx user `client.manila` (key derived from the stored secret `manila/ceph-key`)
  through cephadm on tst0, and makes the share type `default_share_type`. `manila_teardown.scala` undoes it (CephFS and the NFS cluster are
  kept unless `MANILA_PURGE_CEPH=yes`) and `test_manila.sh` checks it, including a share that is mounted over NFS, written, read back and
  deleted. `build_openstack_stack.sh` has a `manila` step after `barbican`, `rebuild_openstack_from_scratch.sh` builds tst22 and runs its
  test, `rotate-lab-secrets.sh` knows the four Manila secrets, and the Kolla builder's default list and sources include Manila.
  `utils/openstack-client-setup.sh` now also installs the Designate, Heat, Barbican and Manila clients. Not yet run: the first run on
  scala0 is the first compile.
- Barbican (key manager) on tst20, beside Heat: `manifests/barbican_single_node.scala` runs the API (behind Apache and mod_wsgi) and the worker
  as Kolla containers, with the database on Galera and a `barbican` vhost on RabbitMQ (tst10), and registers service type `key-manager`, user
  `barbican` and the roles `creator`, `observer` and `audit` in Keystone. Secrets use the `simple_crypto` plugin with a key-encrypting key
  derived from the stored secret `barbican/kek` (keep the secret store backed up). `barbican_teardown.scala` undoes it and `test_barbican.sh`
  checks it, including a key made by the worker from an order. `build_openstack_stack.sh` has a `barbican` step after `heat`,
  `rebuild_openstack_from_scratch.sh` runs its test, and `rotate-lab-secrets.sh` knows `barbican/db`, `barbican/service`, `barbican/rabbit` and
  `barbican/kek`. Not yet run: the first run on scala0 is the first compile.
- Heat (orchestration) on tst20: `manifests/heat_single_node.scala` runs the API, the CloudFormation compatible API and the engine as Kolla
  containers on one node, with the database on Galera and a `heat` vhost on RabbitMQ (tst10), and makes the stack user domain `heat`, its admin
  and the Heat roles in Keystone. `heat_teardown.scala` undoes it and `test_heat.sh` checks it, including a stack that makes a Nova flavor
  through a Keystone trust. `build_openstack_stack.sh` has a `heat` step after `designate`, `rebuild_openstack_from_scratch.sh` builds tst20, and
  `rotate-lab-secrets.sh` knows `heat/db`, `heat/service`, `heat/rabbit` and `heat/domain-admin`. Not yet run: the first run on scala0 is the first compile.
- Designate (DNS as a service) on tst16: `manifests/designate_single_node.scala` runs the API, central, worker, producer and mdns, and a BIND9
  name server, as Kolla containers on one node, with the database on Galera and a `designate` vhost on RabbitMQ (tst10). `designate_teardown.scala`
  undoes it and `test_designate.sh` checks it, including a zone and a record made through the API and answered by BIND9 on port 53.
  `build_openstack_stack.sh` has a `designate` step after `horizon`, `rebuild_openstack_from_scratch.sh` builds tst16, and
  `rotate-lab-secrets.sh` knows `designate/db`, `designate/service` and `designate/rabbit`. Neutron's DNS integration and the notification sink are
  not set up. Not yet run: the first run on scala0 is the first compile.

### Fixed
- Logging out of Horizon left the Keycloak session (and mod_auth_openidc's on Keystone), so the next single sign-on went straight
  through without the password. Horizon's vhost now rewrites its logout redirect (mod_headers, `Header edit Location` on
  `/auth/logout/`) to Keystone's `/redirect_uri?logout=<Horizon's login page>`; mod_auth_openidc ends its session and Keycloak's
  (end-session endpoint with the id token) and Keycloak returns the browser to Horizon. Keystone's vhost has
  `OIDCRedirectURLsAllowed` for tst13's dashboards, and the Keycloak client `post.logout.redirect.uris` for the same. `sso-check
  horizon` now logs out and checks that Horizon's session is gone and that the next single sign-on asks for the password. Skyline's
  logout still ends only Skyline's session. Run on the lab: `sso-check horizon` logs in, logs out, and the next single sign-on asks
  for the password. `test_keycloak.sh` checks the logout line on its own (it had passed on the login line alone), so it has 13 checks.
- Horizon kept its sessions in signed cookies; after a single sign-on login the session (the federated token and its project
  list) came to over 4096 bytes, browsers dropped the cookie without a message, and the user came straight back to the login
  page. Sessions are now files in the container's /tmp (`SESSION_ENGINE` file), shared by both WSGI processes; they do not
  outlive a restart of the container. The Keycloak helper's `sso-check` now fails on any cookie over 4096 bytes, as a browser
  would (Python keeps such a cookie, so the check had passed). Run on the lab: the browser login then reached Horizon.
- `build_openstack_stack.sh`: the telemetry step looked for the old Pushgateway wording ("ceilometer series in prometheus") and now looks for
  "ceilometer exporters up". The README's telemetry section no longer says Aodh finds Prometheus through the Keystone catalog.
- `nova_single_node.scala` and `nova_compute.scala` write a `[cinder]` section (`cafile`, `os_region_name`). Without it, a server with a Cinder volume
  stayed in `scheduling` for ever: the conductor's Cinder client fetches its service token through a session built from `[cinder]`, found no CA
  for Keystone's TLS certificate and failed in `attachment_get` (`CERTIFICATE_VERIFY_FAILED`). Found with Trove, the first service to attach a
  volume at boot. Re-run `nova_single_node.scala` and `nova_compute.scala` to apply it.
- Servers with a Cinder (Ceph RBD) volume could not start on the compute nodes: libvirt had no secret for the `client.cinder` key
  (`Secret not found: no secret with matching uuid`). `cinder_single_node.scala` now sets `rbd_secret_uuid` (a fixed UUID) in its `[ceph]`
  backend, and `nova_compute.scala` defines the libvirt secret under that UUID with the key, installs `qemu-block-extra` (QEMU's RBD driver)
  and sets `rbd_user` and `rbd_secret_uuid` in `[libvirt]`. Re-run `cinder_single_node.scala` (restarts cinder-volume) and `nova_compute.scala`.
- Guests on Neutron networks could not resolve outside names (a Trove guest could not reach Docker Hub: `lookup registry-1.docker.io ...
  server misbehaving`). The DHCP agent's dnsmasq runs in a network namespace with no resolver behind it. `neutron_single_node.scala` now sets
  `dnsmasq_dns_servers` in `dhcp_agent.ini` to the lab's resolvers, 192.168.1.70 and 192.168.1.71 (`NEUTRON_DNS_SERVERS` overrides). Re-run it to apply.

## [0.1.206] - 2026-10-25

The agent's code is unchanged from 0.1.205. The `orphera` command now keeps its site in the user's home, the launchers quieten newer JDKs, and there is a file server playbook.

### Fixed
- `make lines` counted the copies of the manifests in the package staging trees (`pkg-cli/`, `pkg/`) along with the real ones. It now counts
  the files git tracks plus new ones, never anything `.gitignore` excludes, and still leaves out the generated Go in `internal/pb/`.

### Added
- `manifests/file_server.scala`: a file server for Linux and macOS on one node. Samba shares `/srv/files` with `fruit` (Finder metadata and
  resource forks), Avahi announces it so Finder lists it, and `FILE_SERVER_TIMEMACHINE=yes` adds a Time Machine share. Users and their
  Samba passwords come from `FILE_SERVER_USERS` and the secret store (`fileserver/<user>`). The configuration is checked with `testparm` before
  the services restart, and the share is then used end to end. Run on one Ubuntu 24.04 node; a Mac and a Linux client have not yet used it.

### Changed
- A packaged `orphera` keeps its site (inventory, per-VM configs, certificate authority) in `~/.config/orphera`, beside the secret store, so two
  people using one machine no longer share a CA key or overwrite each other's inventory, and `orphera init-ca` needs no `sudo chown`. The
  system-wide `/etc/orphera` is still used when it holds an `inventory.yaml` or `certs/ca.crt` and the user has no site of their own, so an
  installation set up before this change keeps working, and a team can share one site there. `ORPHERA_SITE_DIR`, `-I`, `-c`, `-m` and the
  `ORPHERA_*` variables win as before. `docs/GETTING_STARTED.md` and the README follow.
- The `orphera` launchers pass `--enable-native-access=ALL-UNNAMED` (Java 22 and later) and `--sun-misc-unsafe-memory-access=allow`
  (Java 23 and later), so a newer JDK no longer prints its `WARNING: ... sun.misc.Unsafe` and native-access warnings on every command.
  Older JDKs get no extra options, as they would refuse them.
- `docs/GETTING_STARTED.md` says how to give the SSH user passwordless `sudo`, and lists the error that `bootstrap` gives without it.

## [0.1.205] - 2026-10-24

The agent's code is unchanged from 0.1.204. New: the Go agent's packages in the release, `orphera init-ca`, and the getting started guide.

### Added
- `docs/GETTING_STARTED.md`: from the release packages to a first command and a first playbook (install, inventory, `init-ca`, the
  token, `bootstrap`, `run`, a YAML playbook, upgrades, and what the common errors mean). It is in the command-line package under
  `/opt/orphera/docs`.
- The release workflow also builds and publishes the Go agent's packages, as `orphera-go-agent_<version>_amd64.deb` and
  `orphera-go-agent-<version>-1.x86_64.rpm`. The package inside is `orphera-agent` at version `<version>+go`; the file names avoid the `+`,
  which GitHub does not keep, and the `orphera-agent_*` / `orphera-agent-*` patterns that `deploy-agent` searches, so the Scala agent
  stays the default.
- `orphera init-ca [--days 3650] [--name "Orphera CA"]` makes the certificate authority (`ca.crt`, `ca.key`) in `ORPHERA_CERTS_DIR`, as `make certs`
  does, for an installation with no checkout to run `make` in. It prints the SHA-256 fingerprint and refuses to replace a CA that is there.
  `CaInitCheck` covers it, making a real CA when `openssl` is installed.

## [0.1.204] - 2026-10-23

The agent's code is unchanged from 0.1.203: the agent packages no longer contain the CA certificate, and the rest is changes to the `orphera` command, the shell scripts and the documentation.

### Added
- `.github/workflows/release.yml`: pushing a tag `vX.Y.Z` builds the agent package (`.deb`, `.rpm`) and the command-line package (`.deb`,
  `.rpm`, tarball) on GitHub and publishes them with a `SHA256SUMS` file as a GitHub Release, with that version's CHANGELOG section as its
  notes. It refuses a tag that does not match `VERSION`. The Go agent packages are not built there yet.
- `manifests/control_host.scala`: turns an empty test VM into a control and build host like scala0. It installs OpenJDK 21,
  sbt (scala-sbt apt repository), make, dpkg-dev, rpm, openssl, Go 1.22 with protobuf-compiler, protoc-gen-go v1.35.2,
  protoc-gen-go-grpc v1.5.1 and staticcheck 2024.1.1, age, mariadb-client, the Python modules the utils need, shellcheck
  and jq; clones the repository into `~localadmin/orphera-pkg` (only if it is not there); runs `make orpheracli` and the
  Go agent's `make`; then reports the versions. `--config tst15`.
- `manifests/control_host_handover.scala`: copies the CA (`certs/ca.crt`, `ca.key`), the age identity and secret store,
  and the SSH key pair from the machine running `orphera` to that host (all localadmin, mode 600 except the certificate
  and public key), checks `orphera secrets list` and `orphera version` from there, and sets up the OpenStack clients
  (`CONTROL_HOST_SKIP_OPENSTACK=1` leaves them out). Stops before copying anything if a source file is missing, or if the
  agent token comes from `ORPHERA_TOKEN` and the store's `orphera/agent-token` does not match it (the new host would be
  rejected by every agent). The check fails unless every node answers `orphera version` with a version.
- tst15 is the second control host: 4 CPUs and 8 GB in `config/tst15.yaml` (was 2 and 4 GB), for sbt builds. Built with
  both playbooks on 2026-10-23 (OpenStack clients skipped: OpenStack was down).
- README: [Building a second control host](README.md#building-a-second-control-host), the commands from an empty VM to a working
  second control host, what each playbook installs or copies, and what the two hosts do not share.

### Fixed — VM build scripts
- `mk-new-and-empty.sh` and `par-mk-new-and-empty.sh` take any node name (`scala1`, `gs2`), not only `tst...` names: a bare number
  still means `tst<number>`, and anything else is used as given. Before, `scala1` became `tstscala1`.

### Fixed — `orphera audit-log`
- A command that threw an error or was interrupted with Ctrl-C now writes its end record (exit 1 with the error message, or exit 130),
  instead of being listed as in progress for ever. Seen with `deploy-agent`, `bootstrap` and `dist-upgrade` on 2026-10-23.
- The start record now holds the process id and its start time, so a command with no end record shows as RUNNING while its process is
  alive and NO END RECORD once it is gone (killed with SIGKILL, say). Older records, which have neither, show NO END RECORD.
- The table no longer breaks up: a multi-line `run` script is put on one line, node lists are shown as runs (24 nodes become
  `tst0-7,tst9-20,gs1-3,st0`), Nodes is cut at 40 characters and Detail at 100, and the last column is not padded. `--full` shows both
  uncut. Durations of a second or more are in seconds (`89.2s`).
- Playbooks, which name no nodes on the command line, show `-` in Nodes instead of `?`.
- `deploy-agent` records `remote_path` only when `--remote-path` was given; the default shown before said `.deb` even for `.rpm` installs.

### Changed
- The agent packages (Scala and Go) no longer contain `certs/ca.crt` (`/etc/orphera-agent/certs/ca.crt`). The agent never read it: it presents the
  certificate `bootstrap` or `issue-certs` put in `/etc/orphera-agent/tls`, and only the orchestrator verifies it against its own CA. The
  package is now the same for every site, so it can be published, and `make deb` / `make rpm` no longer need `make certs` first. An
  upgrade removes the old file; nothing else changes on the node.
- The option that names the agent package is now `--agent`, not `--file`, in `deploy-agent`, `bootstrap` and `cluster-playbook` (its
  `@bootstrap` step): `orphera deploy-agent --agent orphera-agent_0.1.203_amd64.deb`. `--file` is still accepted, but is no longer shown
  in the help, the completion or this documentation. The scripts `mk-new-and-empty.sh`, `par-mk-new-and-empty.sh` and
  `rebuild_openstack_from_scratch.sh` take `-a` for the same thing, and still take `-f`. `--content-file` of `write-file` is unchanged, as
  it names a file whose contents are sent.

### Fixed
- A missing or unreadable CA certificate is reported as such (`no CA certificate: /etc/orphera/certs/ca.crt does not exist (put ca.crt
  there, or set ORPHERA_CERTS_DIR ...)`) instead of the TLS library's "File does not contain valid certificates", which it also gives for
  a file that is not there.

## [0.1.203] - 2026-10-22

The agent is unchanged from 0.1.202: these are changes to the `orphera` command and its packaging.

### Fixed
- A playbook's relative `src` (`files/motd`, `files/ready-sentinel.txt`) is read from the current directory when it exists there, as
  before, else from `ORPHERA_ROOT`, which the packaged launcher sets to `/opt/orphera`. The packaged `WebBaseline`, `mini-cluster` and
  other playbooks that push files now work from any directory. An absolute path and a missing file behave as before.
- A file that cannot be read now says why (`cannot read /etc/orphera/inventory.yaml: no such file`, or `permission denied`) instead of repeating
  the path, and the warning about a missing inventory says how to set its location.

## [0.1.202] - 2026-10-22

The agent is unchanged from 0.1.201: these are changes to the `orphera` command, its packaging and the shell scripts.

### Added
- The `orphera` command can be installed as a package: `make cli-package` builds `orphera_<version>_all.deb`, a tarball
  `orphera-<version>.tar.gz` and, when `rpmbuild` is installed, `orphera-<version>-1.noarch.rpm`. The program goes in the read-only
  `/opt/orphera` (jars, playbooks, helper scripts, catalogues, schemas, docs, examples), with `/usr/bin/orphera` and bash completion.
  Site data lives in `/etc/orphera` (`inventory.yaml`, `config/`, `certs/`) and run state per user under
  `${XDG_STATE_HOME:-~/.local/state}/orphera`. The packaged launcher sets these as defaults; the `ORPHERA_*` variables and
  `-I`/`-c`/`-m` still override. `ORPHERA_SITE_DIR` moves the three site paths together.
- `make check-package` (also run by CI) stages the package with stand-in jars and checks the layout, the launcher and that the shell
  scripts pick up the same defaults. Needs no build.
- `rebuild_openstack_from_scratch.sh -f` resolves a relative path against the directory the script was started from.

### Changed
- `make release` also builds the command-line package (`make cli-package`).

### Fixed
- Running a `.scala` playbook no longer leaves its compiled classes behind: the `orphera-script-classes*` directory the scripting jar
  creates in the temp directory is now removed when the playbook ends, whether it compiled, failed or ran.

## [0.1.201] - 2026-10-22

The agent is unchanged from 0.1.200: these are changes to the `orphera` command, the shell scripts and the documentation.

### Added
- A `.scala` playbook is compiled against the installed orchestrator jar (`/usr/local/lib/orphera-orchestrator.jar`, or
  `ORPHERA_ORCHESTRATOR_JAR`), not only one under `orchestrator/target/`, so `orphera playbook x.scala` works with no build tree.
- `ORPHERA_CERTS_DIR` (default `certs`) says where `ca.crt` and `ca.key` are, and `ORPHERA_STATE_DIR` (default the current directory) where
  `.orphera-state`, `.orphera-logs`, `.orphera-audit` and `.orphera-build-logs` are written; `make certs` honours the first. The `orphera`
  launcher no longer exits when `~/orphera-pkg` does not exist: it runs from `$ORPHERA_HOME` if set, else `~/orphera-pkg` if present, else
  the current directory. With nothing set, behaviour is unchanged. A step towards running without the repository underneath.
- `.scala` playbooks no longer need a build tree: `make orpheracli` also installs the scripting jar as
  `/usr/local/lib/orphera-scripting.jar`, and `orphera` uses, in order, `ORPHERA_SCRIPTING_JAR`, that installed jar, and the newest
  `scripting/target/` jar as before. With no jar at all the error says how to get one. `InstallationCheck` covers the choice.
- `-m` / `--manifests <dir>` (and `ORPHERA_MANIFESTS`, default `manifests`) says where the playbooks are. A playbook given as a bare
  file name (`orphera -m /usr/share/orphera/manifests cluster-playbook gen_set_dns.scala`) is looked for in that directory first, then
  taken as it is; a name with a `/`, `@bootstrap` and compiled playbook names are never looked up, so existing command lines are
  unchanged. The option reaches the playbook scripts `orphera` starts as `ORPHERA_MANIFESTS`. A first step towards running without
  the repository underneath.
- `--exclude-nodes a,b` takes nodes out of what `--nodes` / `--node-groups` selected (`orphera dist-upgrade --node-groups mons
  --exclude-nodes tst1`). Without `--nodes` or `--node-groups` it means every node except those, for the
  commands where no `--nodes` already means every node (`deploy-agent ... --exclude-nodes tst8`); for `reboot`, `shutdown`,
  `teardown`, `bootstrap`, pipelines and playbooks it is an error, so they still never default to every node. A name that was
  not selected, or an exclusion that leaves nothing, is an error.

### Changed
- The shell scripts in `manifests/` name their playbooks by bare file name instead of `manifests/<file>`, so they follow
  `ORPHERA_MANIFESTS` (and `-m`), and `rebuild_openstack_from_scratch.sh` calls its sibling scripts relative to its own location. They need
  an `orphera` with the `-m` option. `make check-scripts` fails if a script names a playbook by its `manifests/` path again.
- `manifests/rebuild_openstack_from_scratch.sh --tests` now runs the closing checks (`clients`, `smoke`, the CirrOS `boot`) again after
  the test scripts. `test_keystone.sh` tears Keystone down (new database, new CA), so the checks made before the tests did not show the
  finished cluster works. Its `--help` text no longer cuts off at a fixed line.
- Tab completion: offers `--exclude-nodes` with every verb that takes `--nodes`, completes node names (from the inventory, `-I` and
  `ORPHERA_INVENTORY` honoured) after `--nodes` and `--exclude-nodes` as a comma-separated list that leaves out names already given,
  and completes the config names after `show-config`.

### Removed
- `build` (an old script that ran a 0.1.0-SNAPSHOT jar) and `manifests/ceph-mgr.scala` (a copy of `ceph_mgr.scala`), with their SPDX exemptions.

## [0.1.200] - 2026-10-21

### Added
- `orphera show-config <name>...` prints each VM config as `orphera` reads it, from the `-c` / `ORPHERA_CONFIG_DIR` location (files or
  `mariadb://`), one line per config, so the two sources can be compared with `diff`. Read-only; runs on this machine.
- `mariadb://` locations for `-I` and `-c` (`MariaDbSource.scala`, `DbDocuments.scala`, mariadb-java-client): `orphera` reads the
  inventory and the per-VM configs from the MariaDB tables, read-only, with the server certificate and host name always
  verified against `certs/ca.crt` (or `ORPHERA_DB_CA`) and the password from the secret `orphera/inventory-db-reader`, which is
  never created on first use. The files stay the source of truth. `DbDocumentsCheck` covers the locations and the conversion.
  Run against the real server: the inventory it reads equals `inventory.yaml`. `slf4j-nop` silences the driver's logging notice.
- `utils/sql-to-yaml.py`, the reverse of `yaml-to-sql.py`: reads the MariaDB tables (through the `mariadb` client, `SELECT`
  only, password from the secret store) and either checks them against `inventory.yaml` and `config/*.yaml`
  (`--compare`, data not text, one line per difference) or writes them as files (`--out DIR`). `utils/test-sql-roundtrip.py`
  (`make check-roundtrip`) loads the real files into a SQLite copy of the tables and reads them back; it fails if the
  exporter's column lists drift from `001-tables.sql`. Run against the real server: the database equals `inventory.yaml` and `config/*.yaml`.

### Changed
- The shell scripts (`build_openstack_stack.sh`, `mk-new-and-empty.sh`, `par-mk-new-and-empty.sh`,
  `rebuild_openstack_from_scratch.sh`, and the VM scripts through `vm-common.sh`) read the VM configs from
  `ORPHERA_CONFIG_DIR` and the inventory from `ORPHERA_INVENTORY` (plain path or `file:` URI; defaults unchanged) through the
  new `utils/orphera-sources.sh`, so a rebuild can run from a copy exported from the database. `make check-scripts`
  (`utils/test-shell-sources.sh`) checks it, with no lab, and fails if a script opens a fixed `config/` path again.

### Fixed
- `utils/sql-to-yaml.py` accepts `--mariadb "-h host ..."` (a value starting with `-`); the documentation names the login account `orphera_ro`, not the role `orphera_reader`, and says an account is needed per client host. Run against the real server: the database equals `inventory.yaml` and `config/`.
- `utils/yaml-to-sql.py` refuses a config with a non-empty `pdisks` instead of dropping it silently (no table holds it).

### Documentation
- `docs/TESTS.md` K34-K37: the credential replacement and lab rebuild, the second duplicate-VIP conflict, the shutdown that
  reached a protected hypervisor, and the agent-side guard on tst20. `docs/ROTATING-LAB-SECRETS.md` now records the verified
  procedure. `docs/MARIADB.md` lists what is missing before the database can be the source for a rebuild.

## [0.1.199] - 2026-10-20

### Security — no passwords or keys in the repository
- Removed `manifests/seed_test_secrets.sh`, which held the lab's service passwords and two Ceph client keys
  (`glance/ceph-key`, `cinder/ceph-key`) in plain text in a public repository. They are still in git history: treat them
  as published, and replace them in the lab (see below). A new deployment needs no seeding, as Orphera makes random
  values on first use; an existing one loads its values with `orphera secrets set`.
- `utils/openstack-client-setup.sh` no longer writes the Keystone admin password into the rc file or the script: sourcing
  the rc file reads `keystone/admin` from the secret store.
- Grafana's admin password is the secret `observability/grafana-admin` instead of `admin`, and `observability_stack.scala`
  sets it with `grafana cli admin reset-admin-password` so an existing Grafana agrees. `test_observability_stack.sh`
  reads it from the store.
- `utils/rotate-lab-secrets.sh` replaces the lab's service passwords and Ceph keys in the secret store (dry run by default,
  `--yes` to apply; backs up the store first; never touches `orphera/agent-token` or `orphera/inventory-db-*`). The running
  lab keeps the old values until it is rebuilt: see `docs/ROTATING-LAB-SECRETS.md`.

### Added
- Agent-side `never-reboot`. An agent refuses `TriggerReboot` and `TriggerShutdown` (`FAILED_PRECONDITION`, naming the file)
  while its host has `/etc/orphera-agent/never-reboot`, or the path in `ORPHERA_NEVER_REBOOT_FILE`, so a stale or other
  client cannot reboot or power off a protected host. Checked on each request, no restart. `utils/sync-never-reboot.py`
  creates the file on every host the inventory protects (dry run unless `--apply`; `--prune` removes it elsewhere). New
  `AgentGuardCheck` (9), run by `make test`; it exercises only the refusal, never the real reboot path. Needs the agent
  deployed first.
- `orphera version` first prints the build of the command itself: version, commit, commit date, and "+uncommitted changes"
  when the tree was dirty. It makes a stale installed jar visible: it was how a shutdown reached a protected hypervisor.

### Fixed
- `never-reboot` now also protects against `orphera shutdown`. A protected node (or a member of a protected group) is
  skipped with a message and the rest are shut down; `NodeClient.shutdown` refuses it before opening any connection. Until
  now the property stopped only reboots, so `orphera shutdown --nodes gs1 --yes` would have powered off a hypervisor that
  cannot be powered back on remotely. `InventoryCheck` has two new checks (12 in all). `orphera run -- shutdown` is still not
  guarded, as before.

### Changed
- SPDX headers on every tracked source file, not only `.scala`: 101 files gained a `SPDX-License-Identifier: Apache-2.0` line
  (Scala, shell, YAML playbooks, sbt, proto, Makefile, the systemd unit, the packaging scripts). Nothing else in them
  changed; the header goes after a shebang or a `yaml-language-server` modeline. Data, documentation and formats without
  comments (JSON, configs, certificates, package control files) are listed in `utils/spdx-exempt.txt` and covered by
  `LICENSE`. `utils/spdx.py --check` (`make check-spdx`, and a CI step) fails if a file lacks a header and is not exempt.
  `utils/add-spdx-headers.sh` still works and now calls it. The GitLab pipeline runs this check and the credential check too.

### Security
- Removed `manifests/mariadb_galera_cluster.yaml`, a stale YAML copy of the Galera playbook that held the SST password as a
  literal. It targeted tst0-tst2 (now the Ceph nodes) and nothing referred to it; `mariadb_galera_cluster.scala` is the
  maintained version and takes the value from the secret store (`galera/sst`). It stays in git history.
- `utils/check-no-secrets.sh` (`make check-secrets`) fails if a tracked file holds a lab password in the old style, a quoted
  cephx key or a PEM private key.

### Fixed
- `mariadb_haproxy_keepalived.scala` checks that nothing outside tst3-tst5 answers ARP for the VIP before it configures
  haproxy and keepalived (new stage `check-vip-not-in-use`, on tst3). During a rebuild another host held 10.10.5.100, some
  clients reached it, and the failure showed only at the last check as a refused connection. The check names the MAC and
  compares it with the three nodes' own, so re-running while a node legitimately holds the VIP passes.
- The VRRP password of that playbook is the secret `galera/vrrp` instead of a literal in the repository.
  `utils/rotate-lab-secrets.sh` includes it.

### Added
- `utils/start-vm.sh`, `utils/stop-vm.sh` and `utils/reboot-vm.sh` (which read `ORPHERA_CONFIG_DIR`, file locations only): start, shut down, or reboot from the hypervisor
  (`--soft`: `virsh reboot`; `--hard`: shut down, then start) a VM, finding the hypervisor in its `config/<vm>.yaml`. They share
  `utils/vm-common.sh`.

### Added — the inventory and configs as MariaDB tables
- `schemas/mariadb/001-tables.sql` and `002-roles.sql`: the inventory and the per-VM configs as tables, with the rules a
  JSON Schema cannot state (unique names, group members and hypervisors exist, no shared addresses) as keys and
  checks; and two roles, with no accounts or passwords. Needs MariaDB 10.10 or later. See `docs/MARIADB.md`.
- `utils/yaml-to-sql.py` writes the existing YAML files as SQL for those tables (checked first; one transaction;
  `--replace` to make the database match the files). Orphera cannot yet read from MariaDB: that needs a
  `mariadb:` reader. Tested against a SQLite translation of the tables, not on MariaDB.

### Added — `-I` and `-c`: the inventory and the config directory as URIs
- `orphera -I <uri> -c <uri> <command>`, or `ORPHERA_INVENTORY` and the new `ORPHERA_CONFIG_DIR`. The option wins over the
  variable, the variable over the default (`inventory.yaml`, `config`). A plain path or a `file:` URI is read today;
  `Sources.register` adds another scheme (a database, a dynamic connector) without touching the code that uses the
  inventory. An unsupported scheme is refused naming those there are.
- With `-c`, `--config tst7` means `<config-dir>/tst7.yaml`; a value with a `/`, a scheme or a `.yaml` ending is used as
  given, as before. Playbook scripts and pipeline steps started by `orphera` are given the same locations.
- New check program `LocationsCheck` (25), run by `make test`.

### Added — schemas for the inventory and the config files
- `schemas/inventory.schema.json`, `schemas/vm-config.schema.json` and `schemas/dns-config.schema.json` (JSON Schema
  2020-12), described in `docs/SCHEMAS.md`. Unknown keys, bad addresses and ports, and names with odd characters are
  errors; `x-` keys are allowed in a config. A database or connector source has to produce documents that validate
  against them.
- `utils/validate-schemas.py` (`make check-schemas`) checks the files against the schemas, then the rules a schema cannot
  state (unique names, group members exist, a VM's hypervisor is in the inventory, `cidr`/`netmask`/`gateway` agree,
  no duplicate addresses). Needs python3-jsonschema and python3-yaml. Orphera itself does not validate yet.

### Added — `never-reboot`
- `never-reboot: true` on an inventory node or group. `orphera reboot` (and `make reboot-all`) skips such nodes, and a
  `reboot` task fails on them, so a hypervisor can be protected from any reboot Orphera would start. New check program
  `InventoryCheck` (10), run by `make test`.

### Changed
- `make reboot-all` refuses to run unless `ORPHERA_ALLOW_DESTRUCTIVE=1` is set, as the destructive test scripts already do.

### Documentation
- README, `docs/TESTS.md` and `Software-Hierarchy` brought up to date: certificates and the agent token, Rocky/dnf, the
  secret store, check mode, `thread-info`, release flow and the `Makefile` targets.
- `make orpheracli` (and so `make release`) also installs `orphera-completion.bash` as `/etc/bash_completion.d/orphera`.
- The CLI help text lists `secrets`; the bash completion knows `secrets` and its subcommands.

## [0.1.198] - 2026-10-19

### Added — `orphera thread-info`
- `orphera thread-info [--nodes ...] [--detail] [--reset-peak]` reports each agent process's threads: the OS thread count,
  the Java threads, the highest Java thread count since the agent started (the JVM's own peak, so it needs no sampling),
  CPUs, resident memory and heap. `--detail` adds the Java thread states and the threads grouped by name, from
  `/proc/self/task/*/comm`, which includes the JVM's own GC and compiler threads. `--reset-peak` starts the peak again
  after reading it. New gRPC call `GetThreadInfo`; an agent older than the orchestrator answers `unsupported` (the CLI
  maps `UNIMPLEMENTED` for this) and is fixed by `deploy-agent`. Needs agent 0.1.198 or later. Allowed as a pipeline step,
  not audited (read-only), added to the bash completion. New check program `ThreadInfoCheck` (16), run by `make test`.

## [0.1.197] - 2026-10-19

### Security — an agent refuses to start without a real token
- With `ORPHERA_TOKEN` unset (the packaged `agent.env` leaves it commented out) an agent accepted the built-in
  `dev-only-insecure-token`, which is in the source. It now logs why and exits, both when the token is unset or empty and
  when it is the built-in one (`Auth.requireToken`). The README's development example (`ORPHERA_TOKEN="dev-secret"`) still works.
  systemd retries every five seconds, as it does for a missing certificate. Before upgrading a node, make sure it has a token
  (`grep -c '^ORPHERA_TOKEN=' /etc/orphera-agent/agent.env` prints 1). `packaging/agent.env` is deliberately unchanged: it is a
  conffile, and changing its text would make `dpkg` ask about a conflict on every node that has a token.
- `bootstrap` and `deploy-agent` stop before touching any node when the orchestrator has only the built-in token
  (`AgentToken.requireConfigured`), since the node would be left unable to start.
- The agent compares the token without stopping at the first difference (`Auth.accepts`). `Auth.SharedToken` is gone; a
  `ORPHERA_TOKEN` set to the empty string no longer makes the orchestrator send an empty token.

### Changed — `version` and `uptime` say `unauthenticated` for a rejected token
- A node that answered and rejected the token now shows `unauthenticated: the node rejected this orchestrator's token`,
  and one that did not answer shows `unreachable: <gRPC status>`, as before. `uptime` used to print a bare `unreachable` and
  hide the reason. The gRPC status code decides (`NodeError`), not the message text.

### Security — the agent token comes from the secret store (`AgentToken.scala`, `utils/set-agent-token.sh`)
- The orchestrator sent, and the agents accepted, the built-in `dev-only-insecure-token` whenever `ORPHERA_TOKEN` was not set, and
  the packaged `agent.env` leaves it unset. The orchestrator now takes the token from `ORPHERA_TOKEN`, else from the secret store
  (`orphera secrets generate orphera/agent-token`), and warns on stderr when it has to use the built-in one.
  `utils/set-agent-token.sh <node>...` writes the stored token to each agent's `agent.env` (over ssh stdin, mode 600) and restarts
  the agent, for nodes that are already installed.
- `orphera bootstrap` now writes the same token (`AgentToken.current`) into the node's `agent.env`. It had used only the
  `ORPHERA_TOKEN` environment variable or the built-in default, so with the token in the secret store a bootstrapped node would
  have been given a token the orchestrator does not send, and every call to it would have failed.

## [0.1.196] - 2026-10-19

### Removed — the shared wildcard key is no longer in the agent package
- The `.deb` and `.rpm` carry only `certs/ca.crt`. Upgrading removes the old `certs/server.{crt,key}` from each node;
  agents use their own certificate in `/etc/orphera-agent/tls/` (`orphera cert-info` shows which certificate each presents).
- An agent with no certificate in `tls/` does not start and says why. `deploy-agent` refuses to upgrade such a node,
  because the new agent could not start and the RPC would be the only way back in: run `orphera issue-certs` for it first.
- `bootstrap` always issues the node its certificate, and stops at once if `certs/ca.key` is missing.
- `make certs` now makes only the CA (no `DOMAIN` needed). `make certs-server` and `buildcert`, which made the wildcard,
  are gone, as is the committed `certs/server.crt`. Package staging starts from an empty tree, so a file dropped from the
  package cannot survive from an earlier build.

### Added — `orphera cert-info`
- Shows the certificate each agent presents, read from the TLS handshake: per-node or wildcard, the names it covers,
  expiry and days left, serial and SHA-256 fingerprint. Flags a certificate that does not name the node's host, is not
  signed by `certs/ca.crt`, has expired or expires within 30 days, and exits non-zero if any node has a problem.

### Added — a certificate of its own for each agent (`orphera issue-certs`)
- Every agent package carried the same wildcard key, so one node's key would open them all. `orphera issue-certs --nodes ...`
  has each node generate its own key in `/etc/orphera-agent/tls/` (it never leaves the node), signs the node's request with
  `certs/ca.key` for exactly its inventory host, and installs the certificate once it is checked against the key. A failure
  changes nothing. `bootstrap` now does this too when `certs/ca.key` is present.
- The agent uses `tls/` when it holds a certificate and key and falls back to the packaged wildcard otherwise; its startup
  line names the certificate in use. Needs the new agent package. The wildcard leaves the package in a later release.
- `teardown --purge` on Ubuntu now also removes `/etc/orphera-agent/tls`.

### Fixed — `orphera bootstrap` gives the agent this orchestrator's token
- `agent.env` is a config file the package never overwrites, so a node kept whatever token it first had (often the built-in
  default) and every call failed with `UNAUTHENTICATED` once `ORPHERA_TOKEN` was set on the orchestrator. Bootstrap now
  writes `ORPHERA_TOKEN` into the node's `agent.env` (other lines kept, file mode 0600) and restarts the agent. The token is
  sent over ssh's stdin, not on a command line.

### Fixed — `orphera bootstrap` on dnf hosts redeploys a package of the same version
- `dnf install` skipped an rpm whose version and release were already installed ("Nothing to do"), so a rebuilt package at
  an unchanged `VERSION` (for example with new certificates) never reached Rocky nodes. Bootstrap now runs `dnf reinstall`
  in that case. `dpkg -i` already reinstalled, so Ubuntu nodes were not affected.

### Added — `make certs`, `make certs-server`, `make certs-clean`
- The README described `make certs` and `make certs-clean`, but the Makefile had no such targets. `make certs DOMAIN=...` makes
  a CA and a wildcard server certificate and refuses if a CA already exists; `make certs-server DOMAIN=...` reissues only the
  server pair; `make certs-clean` deletes them after you type `delete`.

### Fixed — `buildcert` no longer leaves a key that does not match its certificate
- It had no `#!` line, so `./buildcert` ran under `sh` (dash on Ubuntu), which wrote a new `server.key` and then failed on the
  signing line, leaving the old `server.crt`. It also wrote the new key before checking that `ca.crt` and `ca.key` match.
  It now runs under bash (also as `sh buildcert`), checks the CA pair first, and moves the new key and certificate into place
  only after the certificate is signed and verified, so a failure changes nothing. Takes the domain as an argument
  (default `ljalbinson.com`).

### Fixed — `orphera` runs the orchestrator `make orpheracli` installed last
- The launcher ran whichever `/usr/local/lib/orchestrator-assembly-*.jar` had the highest version, so a stray higher-numbered
  jar from an earlier `make release` silently won over a fresh build. `make orpheracli` now installs to one fixed name,
  `/usr/local/lib/orphera-orchestrator.jar`, and installs the launcher too. The old versioned jars are no longer used and
  can be deleted.

## [0.1.195] - 2026-10-19

_This release also covers 0.1.192 to 0.1.194, which were never released separately._

### Added — scalafix and wartremover in the build
- `sbt-scalafix` 0.14.9 with `.scalafix.conf` (OrganizeImports, RemoveUnused, DisableSyntax, LeakingImplicitClassVal,
  NoValInForComprehension, RedundantSyntax). `make lint` checks, `make fix` applies them and then runs `make fmt`.
  CI runs `scalafixAll --check` between compile and test.
- `sbt-wartremover` 3.6.1: casts, `return`, partial `Option`/`Try`/`Either`/collection calls and a few others are compile
  errors in main code (not tests). Generated gRPC and BuildInfo sources are excluded.
- `-Wunused:all` is on, so with `-Werror` an unused import or parameter fails the build; `sbt scalafixAll` removes most.
- `FactPrinter` and `AgeCipher` no longer use `asInstanceOf` or `List.head`, which the new checks reject.

### Security — private keys out of the repository, and no command lines in the agent's log
- `certs/ca.key`, `certs/server.key`, `certs/ca.srl` and `certs/server.csr` were committed (the README said they were ignored).
  They are no longer tracked and `certs/*.key`, `*.srl` and `*.csr` are in `.gitignore`. They remain in earlier commits, so
  any CA or server key made before this change must be replaced: `make certs`, rebuild the agent package, `orphera deploy-agent`.
- The agent no longer writes `[DEBUG-CMD]` lines: they put every command's arguments, passwords included, in the node's journal.
  Needs an agent rebuild and redeploy to take effect.

### Changed — every playbook holds its passwords as `Secret`, not `String`
- Keystone, Glance, Cinder, Nova, Neutron, Nova compute, Horizon, Galera, haproxy, WordPress and extended observability use
  `Secrets.secret(...)` and write `.reveal` where a password goes into a command or a file. No password prints by accident any more.
  `Secrets.get` (a `String`) remains for code that needs one.

### Added — `Secret`, a value that does not print (`Secret.scala`, `Secrets.secret`)
- `Secrets.secret("placement/db")` is like `Secrets.get` but returns a `Secret`: its `toString`, string interpolation and any log
  line give `<redacted>`, and the text is available only as `.reveal`, so each place a playbook puts a password into a command or a
  file is visible in the source. Forgetting `.reveal` writes `<redacted>` where the password goes, and the service refuses it,
  rather than leaking it. `placement_single_node.scala` is the pilot; the other manifests still use `Secrets.get` (a `String`).

### Changed — the WordPress and extended observability playbooks read their passwords from the secret store
- The WordPress database password (`wordpress/db`) and the MySQL exporter password (`observability/mysqld-exporter`) are
  `Secrets.get(...)` and hidden from the output. `manifests/seed_test_secrets.sh` seeds the lab's current values.
  Run end to end on a rebuilt tst7: `test_wordpress.sh` 11 passed, `test_observability_stack.sh` 13 passed, no password in either log.

### Changed — the Galera and haproxy playbooks read their passwords from the secret store
- The Galera SST password (`galera/sst`) and the clustercheck password (`galera/clustercheck`) are `Secrets.get(...)`, hidden from
  the output, and `test_vip_failover.sh` reads the clustercheck password from the store. A cluster built earlier keeps the
  old values in its database users: run `manifests/seed_test_secrets.sh` (lab) or `orphera secrets set` with the values in use
  before applying these playbooks to it. `mariadb_galera_cluster.yaml` is unchanged: it shows the YAML-only form.

### Changed — the Horizon and Nova compute playbooks read their passwords from the secret store
- Horizon's admin password and `SECRET_KEY`, and Nova compute's admin, service and RabbitMQ passwords, are
  `Secrets.get(...)`, the same names the control-plane playbooks use. These two did not hide their passwords from the
  output before; they now do.

### Changed — the Keystone, Glance, Cinder, Nova and Neutron playbooks read their passwords from the secret store
- Database, service, admin, RabbitMQ and Ceph key values are `Secrets.get("<service>/<name>")` (for example `glance/db`,
  `keystone/admin`, `cinder/ceph-key`), not literals in the manifest. A name with no value is made at random on first use,
  so a new deployment needs no setup; the lab's existing values come from `manifests/seed_test_secrets.sh`. Values are
  hidden from the output as soon as they are read.

### Added — encrypted secret store (`SecretStore.scala`, `orphera secrets ...`)
- A playbook asks for a password by name, `Secrets.get("placement/db")`. The value is made at random on first use, kept in one
  file encrypted with age (`~/.config/orphera/secrets.age`, identity in `~/.config/orphera/age.key`; `$ORPHERA_SECRETS` and
  `$ORPHERA_AGE_KEY` override), and hidden from the console and run log. `orphera secrets init|list|generate|set|get|rm`.
  Needs the `age` package on the machine that runs `orphera`. `placement_single_node.scala` is the first user; the lab's
  existing passwords are loaded with `manifests/seed_test_secrets.sh`. Phase 2 will make a secret a type that cannot be printed.

### Changed — typed configuration files in the Keystone, Glance, Cinder, Nova and Neutron playbooks
- The config files these playbooks write (`keystone.conf`, `glance-api.conf`, `cinder.conf`, `nova.conf`, and Neutron's
  `neutron.conf`, `ml2_conf.ini`, `openvswitch_agent.ini`, `dhcp_agent.ini`) are `ConfFile` values checked against
  `catalogues/<project>-2025.1-ubuntu-noble.json`, the image's own option list, when the manifest is built, and written (or
  checked with `ORPHERA_CHECK`-style `Resource.check`) from that one value. Their passwords are hidden from the output.
  `[keystone_authtoken]` and the backend groups `[ceph]` (Cinder, Glance) and `[service_user]` (Nova) are open sections.
  Not converted: Nova compute's `nova.conf` and `neutron.conf`, which take the host's name and address at run time.
- `Catalogues.load`, `ConfFile.text` (values as text, checked as the option's type reads it), and
  `manifests/slim_catalogue.py` (drops the help text from a dump: 11 MB down to 1.3 MB for six projects).

### Fixed — secrets no longer appear in check output or the run log
- A file check (`Resource.check`) no longer puts the expected text, passwords included, into the command it logs. It sends a
  SHA-256 of the whole file; only when that differs does it show a diff, with the values of secret keys replaced by
  `<redacted>` on both sides, and it says so when only a secret value differs. A `ConfFile` takes its secret keys from the
  catalogue (21 options in the Placement image) and from names such as `password`, `secret`, `token`.
- `Secrets.register` marks a value to hide. Everything received from a node passes through `Secrets.mask`, so a registered
  value echoed in a `Running: ...` line or in command output shows as `<redacted>` on the console and in the run log.
  `Resource.write` and `check` register their secret values; `placement_single_node.scala` registers its three passwords.
  Still visible: the node's own agent log (it logs every command it runs) and the arguments of a running command on the node.

### Added — check mode in `placement_single_node.scala`
- `ORPHERA_CHECK=1 orphera cluster-playbook manifests/placement_single_node.scala` changes nothing and fails with a diff if the
  `orphera-placement-api` unit on tst13 differs from what the playbook writes. Uses `Resource[Container]`.

### Changed — checked names and ports in `Container`
- `ContainerName` and `TcpPort` are opaque types (`kolla/Ids.scala`): a container name must be lowercase letters, digits and
  dashes, a port 1 to 65535, and neither can be built otherwise. `Container(name = ContainerName("nova-compute"), ...)`;
  `Port(8080, 80)` still takes plain numbers and checks them.

### Fixed — image pulls retry
- A pull from the Kolla cache or quay.io is tried three times, 15 s apart (`kolla/Pull.scala`), in every playbook that pulls
  images, and the error message now quotes podman's error instead of only pointing at the `Image(...)` values. A single
  HTTP 500 on one blob had stopped a full rebuild at the compute stage.

### Added — typed configuration files, spike (`orchestrator/.../conf/Conf.scala`)
- `Catalogue` (the options a service declares: section, name, type, default, allowed values, old names) and `ConfFile`
  (values checked against it). Unknown sections and keys, deprecated names, wrong types, out-of-range ports and values
  outside an allowed list are refused with a suggestion. A `ConfFile` is a `Resource`, so it has `write` and `check`.
  `manifests/dump_oslo_options.sh` dumps a Kolla image's options as JSON to build the real catalogue from. Not yet used by
  any manifest; `make test` runs `ConfCheck`.
- `OsloJson.load` turns that JSON into a `Catalogue` (types, defaults, allowed values, secrets, old names). `CatalogueReport`
  prints what a real dump contains.

### Changed — `placement_single_node.scala` builds placement.conf from the image's own option list
- Every section and key of `placement.conf` is checked against `catalogues/placement-api-2025.1-ubuntu-noble.json` (the
  image's `oslo-config-generator` output) when the manifest is built; an unknown key, a wrong type or a value outside an
  allowed list stops the run before any node is touched. `ORPHERA_CHECK=1` now also checks the file on the node.

### Added — `Resource` type class, prototype (`orchestrator/.../Resource.scala`)
- `Resource[A]` describes a file the playbook writes (path and exact content). `x.write` and `x.check` come from the one
  description; `check` changes nothing and fails with a diff if the node's file differs, or with MISSING if absent.
  `Container` has an instance for its systemd unit. Used by `placement_single_node.scala` check mode.

## [0.1.191] - 2026-10-14

### Added — typed Kolla containers (`orchestrator/.../kolla/Container.scala`)
- A `Container` value (name, `Image` of service, `Release`, `Base` and registry, `Mount`s with
  `ReadOnly`/`ReadWrite` access, environment, stop and start timings) renders the podman arguments,
  the systemd unit and the start-and-check task, so a wrong release, mount flag or unit name is a
  compile or construction error instead of a broken string found on a node. `ContainerCheck` covers
  the rendering. Converted so far: `placement_single_node.scala`, `glance_single_node.scala`,
  `nova_single_node.scala` (four containers), `neutron_single_node.scala` (server plus the two
  privileged agents), `keystone_single_node.scala` and `cinder_single_node.scala` (three services plus
  RabbitMQ) `horizon_single_node.scala` and `kolla_cache.scala` (a published-port registry, via the new `Network.Published` and `Port`) and `nova_compute.scala` (nova-compute and the Open vSwitch agent on each compute node; `Container` gained `wants`). To cover them `Container` gained `privileged`, `hostPid`, `capabilities`, `after`,
  `preStart`, an optional unit `description`, three more mount modes and `ExternalImage` for images
  that are not Kolla images. A failed start now also prints the last 40 journal lines.

### Added — `manifests/rebuild_openstack_from_scratch.sh` (not yet run)
- Destroys and re-creates the 13 OpenStack VMs (tst0-tst6, tst10, tst13, tst14, tst17-tst19), then runs
  the master build script; optional `--tests` and `--wordpress`. `--dry-run` prints the plan; the
  destructive run asks you to type `rebuild` unless `--yes`. Caches, tst7, tst8 and the hypervisors are
  not touched.
- Fixed: `mk-new-and-empty.sh` and `par-mk-new-and-empty.sh` still called `kvm_vm_provision.scala`, which
  was renamed to `kvm_zfs_vm_provision.scala` when the native variant was added, so they stopped at the
  first step. They now pick the ZFS or native playbook per hypervisor (dataset `tank/kvm/<hypervisor>`
  present or not; `PROVISION=zfs|native` overrides; no guess when the hypervisor does not answer).
### Fixed — Nova and Neutron register their Keystone user before the services start
- On a freshly built Keystone, `nova-conductor` (and the scheduler) authenticate as `nova` at
  startup and exited with HTTP 401 because the user was only created in the task after the start,
  so "start the Nova services" failed. `nova_single_node.scala` and `neutron_single_node.scala` now
  register in Keystone first and start the units after.
### Fixed — the `prep` step of `build_openstack_stack.sh` only touches the stack's own nodes
- `prep` ran `disable_unattended_upgrades.scala` on all 17 Ubuntu test VMs, including tst7, tst9,
  tst11 and tst12, which the stack does not create, so it failed when they were off or absent.
  The playbook now accepts `--config FILE` with an optional `nodes:` list (default unchanged when
  run on its own), and the master script passes the nodes it builds on (plus tst9 and tst11 with
  `--with-caches`).
- Preflight prints the `virsh start` command for each node that does not answer.

### Added — Galera cold start: `utils/galera-cold-start.sh`
- After a power-off of the whole fleet MariaDB is down on tst3-tst5 and every OpenStack service
  returns 500. The script reads each node's last committed position (`grastate.dat`, or
  `mariadbd --wsrep-recover` after an unclean stop), bootstraps from the node with the highest
  seqno, starts the others and waits for size 3. It restarts only the stopped nodes when part of the
  cluster is up, does nothing when Galera is healthy or not built yet, and refuses to guess when no
  node reports a position or the cluster UUIDs differ (`--bootstrap <node>` overrides, `--check`
  reports only). `build_openstack_stack.sh` runs it in its preflight. A shell script, not a playbook,
  because a playbook cannot pass one node's output to a decision about another (no capture of
  command output; `Task.SetFact` takes literals). Passed on the fleet (2026-10-13) after a clean stop and after a SIGKILL of
  all three nodes. The crash test found that systemd restarts a killed mariadb after 5 s, which raced
  with the first version and produced a split brain; the script now stops such units first (bounded),
  treats a node stuck after a failed join as down, and refuses to act on a split brain.

### Fixed — the CirrOS boot test no longer relies on the guest console for the DHCP lease
- The console cannot show the lease: CirrOS prints its network debug a second after dhcpcd starts and
  syslog never reaches the console, so a lease granted a moment later is missing. A cold-started stack
  failed the test although the guest had its address (the instance answered ARP for it and the OVS
  counters showed the DHCP exchange). `orphera-compute-api boot-test` now waits for the login prompt
  and for the Neutron port to go ACTIVE and prints `instance ready: ip=.. mac=.. network=..`;
  new `utils/check-guest-dhcp.sh` proves the lease from tst19 (the guest answers ARP for its address in
  the DHCP namespace). `test_nova_compute.sh` and `build_openstack_stack.sh` boot with `--keep`, run
  that check, then `boot-cleanup`. Needs `nova_compute.scala` re-applied to redeploy the helper.

### Changed — master build script covers all of OpenStack (steps compute to boot passed on the existing stack, 2026-10-13)
- `manifests/build_openstack_stack.sh`: new last step `boot` (downloads CirrOS if needed, boots an
  instance through the compute helper, checks the guest took its DHCP address, and
  deletes everything; `CIRROS_IMAGE=/path` avoids the download); the network create/delete check in
  `smoke` is skipped, not failed, when a flat provider network already exists; the header no longer
  says there is no compute node. Together with the earlier `compute` step the plan is now
  `prep ceph galera keystone cinder glance placement nova neutron compute horizon clients smoke boot`.
- `disable_unattended_upgrades.scala`: tst17 and tst18 added to the node list, so the `prep` step
  covers the compute nodes too.

### Added — nova-compute on tst17 and tst18 (passed 24/24, 2026-10-12)
- `manifests/nova_compute.scala`: nova-compute (Kolla image, podman/systemd) and the Neutron Open
  vSwitch agent on both compute VMs on gs2. libvirt and QEMU come from the host (apt); the
  container reaches libvirtd through /run/libvirt and shares /var/lib/nova at the same path.
  `virt_type = kvm` with `host-passthrough` (gs2 is AMD with nested KVM on); the playbook stops
  with an explanation when a node has no /dev/kvm. The second NIC `enp2s0` is turned into an
  address-less port of `br-provider`, as on tst19, with the same bridge mapping `provider`.
  Config drive is forced (no metadata agent). Per-node host name and IP are filled in at install
  time. A `nova-manage cell_v2 discover_hosts` stage on tst14 maps the new hosts, and a helper
  `orphera-compute-api` (compute-up, ovs-up, hypervisors, boot-test) is installed on each node.
- `manifests/nova_compute_teardown.scala`, `manifests/test_nova_compute.sh`: the test checks the
  units, /dev/kvm, libvirt, the NIC and bridge, both services and agents through the APIs, both
  hypervisors, and then boots a CirrOS instance (image upload, flat provider network with DHCP on
  10.10.6.0/24 pool .200-.220, config drive, console login prompt and a DHCP lease), deleting
  everything afterwards; `SKIP_BOOT=1` skips the boot.
- `manifests/build_openstack_stack.sh`: new step `compute` between `neutron` and `horizon`.
- `utils/trace-dhcp.sh`: captures DHCP on the provider NIC of tst17, tst18 and tst19 while a test
  instance boots, to show where packets get lost.
- `nova_single_node.scala`: `[glance] cafile` in nova.conf. Without it the Nova API cannot get a
  token for the Glance call during a server create (Keystone's self-signed CA is not trusted by
  that session) and returns HTTP 500 (DiscoveryFailure). Re-apply Nova once on tst14.

### Added — Neutron on tst19 (passed 18/18 on tst19, 2026-10-12)
- `manifests/neutron_single_node.scala`: neutron-server, neutron-openvswitch-agent and
  neutron-dhcp-agent from the Kolla images under podman/systemd on tst19, for flat provider
  networks only (ML2 with the openvswitch mechanism driver, no tenant networks, no L3, no
  metadata agent). Database `neutron` on Galera; its own RabbitMQ vhost/user on tst10; registered
  in Keystone (user `neutron`, service type `network`, 3 endpoints). The host runs Open vSwitch
  (apt): bridge `br-provider` with tst19's second NIC `enp2s0` as its port, mapped to the physical
  network `provider`. The playbook first removes the address, the table-2 route and the policy rule
  that provisioning had put on `enp2s0` (netplan edited, cloud-init network config disabled), so
  the VM does not need re-provisioning; tst19 stays reachable on 10.10.5.31. Agents run privileged
  with the OVS socket directory, /run/netns (shared mount) and /lib/modules.
- `manifests/neutron_teardown.scala`, `manifests/test_neutron.sh` (units, NIC has no address and is
  on br-provider, API and 401, agents alive, flat network + subnet create/delete, catalog, Nova and
  Glance still fine, idempotent re-apply).
- `nova_single_node.scala`: `[neutron]` section (service user `neutron`) in nova.conf. Re-apply
  Nova once after Neutron so a running Nova gets it.
- `config/tst19.yaml`: the second NIC is now layer 2 only (no address, gateway, table or priority),
  so a re-provisioned tst19 matches what the Neutron playbook leaves behind. `build_openstack_stack.sh`:
  new `neutron` step after `nova`; `tst19` added to the preflight and to
  `disable_unattended_upgrades.scala`; the smoke test also creates and deletes a provider network.
- Worked as written on the first run, including the idempotent re-apply: the `neutron-server`
  command, `rootwrap.conf` and the privileged agent containers needed no change. Not yet checked:
  a real instance on the provider network (needs nova-compute), and the `[neutron]` section in
  nova.conf on a running tst14 (re-apply `nova_single_node.scala`).

### Changed — Horizon opens on its default page again
- Removed the `user_home` override: with Neutron registered the Project Overview and Network pages
  load (checked in a browser), so Horizon's own default landing page works. Re-apply the playbook
  (or run `test_horizon.sh`) to take effect.

### Changed (superseded above) — Horizon lands on Project > Instances
- With Nova registered the Project dashboard works (Project > Compute checked in a browser), but its
  Overview page, which Horizon opens by default, returns a 500 (`Invalid service catalogue:
  network`) until Neutron is registered. `horizon_single_node.scala` therefore sets `user_home` to
  `/project/instances/` (replacing the earlier `/identity/` override). Drop it once Neutron exists.
  Re-apply the playbook (or run `test_horizon.sh`) to take effect.

### Added — extra NICs for new VMs (passed on tst19 with the ZFS script, 2026-10-12)
- `--config` files may list additional NICs under `nics:`, in the same shape as `nic0`
  (`config/tst19.yaml` is the specimen: `br-net106`, `10.10.6.31/24`, gateway, `table: 2`,
  `priority: 100`, `mtu: 9000`). `bridge` is required; `nic` (default enp2s0, enp3s0, ...), `mtu`,
  `ipaddress` + `cidr`/`netmask`, `gateway`, `table`, `priority` are optional. Without an
  `ipaddress` the interface is brought up with no address (layer 2 only).
- `kvm_native_vm_provision.scala` and `kvm_zfs_vm_provision.scala`: one extra `--network` argument
  per entry to `virt-install` (virtio, openvswitch virtualport, a fixed MAC derived from hostname
  and position, so it survives re-provisioning), and, when a VM has extra NICs, the cloud-init
  `network-config` switches to the netplan v2 form: nic0 as before, each extra NIC matched by
  its MAC and renamed. With `table` > 0 the subnet route and the gateway go into that table and a
  `from <address>` rule at `priority` is added, so there is no second default route in the main
  table. VMs without extra NICs get exactly the original v1 `network-config`.
- The destroy stage of both scripts now also removes Open vSwitch `vnet*` ports that have no
  device behind them. A leftover port record on another bridge made virt-install fail with
  "vnet8 is actually attached to bridge br-net105" (seen on st0 provisioning tst19).
- `ConfigYaml.scala` (orchestrator): `ExtraNic`, `VmParams.extraNics`. Needs a recompile.
- The hypervisor side of `mtu` is not set: a 9000 MTU only works if `br-net106` and its uplink
  already carry it.
- Checked on tst19 (`kvm_zfs_vm_provision.scala`): `enp1s0` 10.10.5.31/24, `enp2s0` 10.10.6.31/24
  with MTU 9000 on the fixed MAC, `from 10.10.6.31 lookup 2` rule, table 2 with the default via
  10.10.6.1. `kvm_native_vm_provision.scala` has the same code but has not been run.
- Existing VMs are untouched; adding a NIC to a defined VM means re-provisioning it (these scripts
  destroy and recreate) or `virsh attach-interface` by hand.

### Added — Nova control plane on tst14 (passed 19/19 on tst14, 2026-10-12)
- `manifests/nova_single_node.scala`: nova-api (Apache + mod_wsgi, 8774), nova-scheduler,
  nova-conductor and nova-novncproxy (6080) from the Kolla images under podman/systemd on tst14.
  Databases `nova_api`, `nova` and `nova_cell0` on Galera; its own RabbitMQ vhost `nova` and user
  `nova` on the broker Cinder runs on tst10; registered in Keystone (user `nova` in project
  `service`, service type `compute`, three endpoints). `nova-manage` runs `api_db sync`, maps cell0,
  creates cell1 and runs `db sync`, each step skipped when already done. Waits for apt to be idle
  first (see `disable_unattended_upgrades.scala`). A helper `orphera-nova-api` provides
  register/unregister/catalog/services/services-up/flavor-list/flavor-create/flavor-delete.
- `manifests/nova_teardown.scala`: Keystone cleanup, containers/units/config/state, the three
  databases and user, and the RabbitMQ vhost and user (the broker and Cinder are untouched).
- `manifests/test_nova.sh`: four units active, version document, 401 without a token, scheduler and
  conductor "up" through the API, flavor create/read/delete, cell0 and cell1 mapped, catalog,
  noVNC page, Placement and Glance reachable from tst14, idempotent re-apply; `NO_APPLY=1`.
- `build_openstack_stack.sh`: new `nova` step between `placement` and `horizon`; tst14 added to the
  preflight; the smoke test also creates and deletes a flavor. `disable_unattended_upgrades.scala`
  now includes tst14.
- No nova-compute and no Neutron: the API, scheduler and conductor work, but a server cannot be
  booted yet. Horizon's Project dashboard should now find a compute service in the catalog.
- The first run stopped on the RabbitMQ step: Orphera renders `{{...}}` in commands as a template,
  so `podman ps --format '{{.Names}}'` arrived empty on tst10. The check now filters by name
  (`--filter 'name=^rabbitmq$'`). No `{{ }}` belongs in a command unless a template is wanted.
  After that fix the playbook, the WSGI script, `api-paste.ini` and the noVNC page all worked as
  written, and the second run was idempotent.

## [0.1.184] - 2026-10-12

### Added — Horizon on tst13 (passed 7/7 on tst13, 2026-10-12)
- `manifests/horizon_single_node.scala`: the Horizon dashboard from the Kolla image under
  podman/systemd on tst13 (shared with Glance and Placement), Apache + mod_wsgi on 8080, plain
  HTTP, `http://tst13.ljalbinson.com:8080/`. No database (signed-cookie sessions), nothing to
  register in Keystone; `local_settings.py` points at Keystone over TLS with the test CA. Writes a
  small helper `orphera-horizon-check` that signs in as admin like a browser does.
- `manifests/horizon_teardown.scala`: removes the container, unit, config and helper; Glance and
  Placement are untouched.
- `manifests/test_horizon.sh`: unit active, root leads to the login page, a static file is
  served, a real admin login succeeds, the dashboard answers from scala0, Glance and Placement
  still answer, idempotent re-apply; `NO_APPLY=1`.
- `build_openstack_stack.sh`: new `horizon` step after `placement`.
- Found on the first runs: with no compute service in the Keystone catalog the Project dashboard's
  Overview panel is hidden, so Horizon's default landing page `/project/` is a 403 right after a
  successful login. `local_settings.py` therefore sets `user_home` to `/identity/` (the Identity
  dashboard needs only Keystone; checked in a browser). `/identity/projects/` is not a valid path.
  Revisit when Nova is registered, then drop the override.
- The `csrftoken`/`sessionid` cookies are explicitly non-Secure (plain HTTP), with
  `CSRF_TRUSTED_ORIGINS` set. On a login failure `orphera-horizon-check` prints the final URL, the
  cookie flags and the tail of Horizon's access and error logs.

### Added — turn off unattended upgrades (branch `no-auto-upgrades`, DRAFT, not yet run)
- Cause: on a freshly provisioned VM `unattended-upgrades` holds the dpkg lock for minutes and,
  when it finishes, needrestart restarts services including `orphera-agent`, killing the running
  task (exit 143). Seen on tst13 (302 pending packages) with the Placement re-apply and Horizon.
- `manifests/disable_unattended_upgrades.scala`: on the Ubuntu test VMs (tst0-tst7, tst9-tst13)
  writes `/etc/apt/apt.conf.d/20auto-upgrades` with both periodic settings at 0, and stops,
  disables and masks `apt-daily.timer`, `apt-daily-upgrade.timer` and `unattended-upgrades.service`
  (without interrupting an upgrade already running), then verifies. Revert steps are in its header.
- `kvm_native_vm_provision.scala` and `kvm_zfs_vm_provision.scala`: the cloud-init user-data now
  writes the same `20auto-upgrades` and masks the units on first boot, so new VMs never start one.
- `build_openstack_stack.sh`: new first step `prep` applies the playbook.

## [0.1.178] - 2026-10-11

### Changed — apt/dpkg lock wait raised from 60 s to 10 minutes
- `AptInstaller` (the agent) and `SshDeployer` now pass `-o DPkg::Lock::Timeout=600` instead of
  `60`, held in one constant in `AptInstaller`. On a freshly provisioned VM `unattended-upgrades`
  can hold the dpkg lock for several minutes (seen on tst13: an upgrade of 302 packages made a
  playbook's Install task fail with apt exit 100 after 60 s). Takes effect on a node once its agent
  is rebuilt and redeployed.

### Added — Placement on tst13 (branch `placement`; test_placement.sh passed 2026-10-11)
- `manifests/placement_single_node.scala`: placement-api from the Kolla image under podman/systemd
  on tst13 (shared with Glance; `node`/`fqdn`/`nodeIp` at the top move it), Apache + mod_wsgi on
  8780, plain HTTP. Creates the `placement` database on Galera, writes `placement.conf`, runs
  `placement-manage db sync`, registers service `placement` with three endpoints and user
  `placement` in Keystone. No Ceph, no message bus.
- `manifests/placement_teardown.scala`: unregisters from Keystone, removes the container, unit,
  config and state, drops the database; Glance on the node is untouched.
- `manifests/test_placement.sh`: unit active, version document 200, unauthenticated request 401,
  admin-token resource provider create/read/delete, catalog lists `placement`, Glance still
  answers, idempotent re-apply; `NO_APPLY=1`.
- `build_openstack_stack.sh`: new `placement` step after `glance`, plus a resource provider in
  the smoke test.
- `utils/openstack-client-setup.sh` also installs `osc-placement`, so `openstack resource provider
  list` works from scala0.
- Passed on the first run on scala0: all functional checks, and the idempotent re-apply once
  `unattended-upgrades` on tst13 had released the dpkg lock (the agent waits only 60 s; the first
  re-apply failed with apt exit 100 while an upgrade of 302 packages held it - environmental, see
  "apt/dpkg lock contention" in the README).

## [0.1.177] - 2026-10-11

### Fixed — Cinder: create a volume from a qcow2 image failed (`FailedToDropPrivileges`)
- `openstack volume create --image <qcow2 image>` went to `error`: the RBD driver can only clone
  raw images, so Cinder downloads other formats and inspects/converts them through its privsep
  helper, which cannot start in a podman container without CAP_SYS_ADMIN, CAP_NET_ADMIN and
  CAP_DAC_READ_SEARCH ("Privsep daemon failed to start"). `cinder_single_node.scala` now adds those
  capabilities to the orphera-cinder-volume unit only. Re-apply the playbook to pick it up.
  A raw image (`qemu-img convert -O raw`) skips the download and is cloned copy-on-write.
  Re-tested on scala0 (2026-10-11): the volume created from the image reached `available`.

### Added — master build script
- `manifests/build_openstack_stack.sh`: empty VMs with an agent to a working Ceph + Galera +
  Keystone + Cinder + Glance stack with the clients set up on scala0, in dependency order.
  Apply-only (no teardowns, so it cannot wipe a database), preflight that every node answers,
  an independent check after each step, `--from STEP` / `--only STEP` to resume, `--with-caches`
  for the apt and Kolla caches, `--list`, a final smoke test (real volume and image, confirmed as
  RBD images, then deleted) and a log in /tmp. Not yet run end to end.

### Added — Glance on tst13 (branch `glance`; test_glance.sh passed 11/11 on 2026-10-11)
- `manifests/glance_single_node.scala`: glance-api from the Kolla image under podman/systemd on
  tst13, plain HTTP on 9292, images stored as RBD images in a new Ceph pool `images` with a
  `client.glance` cephx user (fixed test key, same convention and cipher compromise as Cinder).
  Creates the `glance` database on Galera, writes `glance-api.conf` (multi-store `ceph:rbd`,
  `show_image_direct_url` on for later Cinder clone-from-image), runs `glance-manage db_sync`,
  and registers service `image` with three endpoints and user `glance` in Keystone. No RabbitMQ.
- `manifests/glance_teardown.scala`: unregisters from Keystone, removes the container, unit,
  config and state, drops the database, deletes the `images` pool and `client.glance`.
- `manifests/test_glance.sh`: unit active, API answers, image upload reaches `active` and exists
  as an RBD image, deletes cleanly, catalog lists `image`, idempotent re-apply; `NO_APPLY=1`.
- inventory.yaml: tst13 role comment; README fleet table and run order.
- Passed on the first run of the playbook on scala0 (after Keystone and Cinder were rebuilt
  following a Galera wipe by an earlier `test_mariadb_galera.sh` run): glance-api starts with the
  plain `glance-api` command, the RBD store works, and the second run is idempotent.
- Note: `test_mariadb_galera.sh` and `rebuild_galera_and_wordpress.sh` tear Galera down and wipe
  every database (Keystone, Cinder, Glance); rebuild order afterwards is test_keystone.sh,
  test_cinder.sh, openstack-client-setup.sh, test_glance.sh.

### Added — `orphera run --quiet`
- `orphera run <command> --nodes ... --quiet` prints only the command's own output (still
  prefixed `[node]`, so several nodes stay readable) and drops the `Running: ...` and
  `exit=0 success=true` lines. A failing command is not silent: its
  `[node] exit=N success=false` line (with any `FAILED: ...` reason) is still printed and the
  exit code is non-zero. Like `--nodes` and `--timeout` the flag is recognised anywhere in the
  arguments, so a remote command that needs its own literal `--quiet` cannot be run with it.
  Changes: `ConsoleRenderer.renderQuiet`, `Command.RunCommand.quiet`, `parseRunCommand`,
  `Orchestrator.executeCommand`, the usage text and bash completion. Built and tried on scala0
  (2026-10-11): output only, `[node]` prefixes kept, a failing command prints its exit line and
  exits non-zero.

## [0.1.173] - 2026-10-11

### Changed — test_wordpress.sh is now a non-destructive test
- The old `manifests/test_wordpress.sh` tore down and rebuilt Galera before applying WordPress,
  which wiped every database on the cluster (Keystone's and Cinder's included: Keystone then
  answered HTTP 500 and `cinder_single_node.scala` failed to register). It is now
  `manifests/rebuild_galera_and_wordpress.sh`, with a warning header. The new `test_wordpress.sh`
  applies `wordpress_site.scala` only and checks the Galera cluster and VIP, the `wordpress`
  database and user, nginx and php-fpm, and that the site answers 200 over HTTP and shows no
  database connection error; also checks idempotence. `NO_APPLY=1` checks without applying.
  Passed on the test fleet (2026-10-11).

## [0.1.172] - 2026-10-11

### Changed — test fleet roles reassigned
- tst0-tst2 Ceph only; MariaDB Galera + haproxy + keepalived moved to tst3-tst5
  (VIP unchanged); Keystone on tst6; WordPress and Prometheus/Grafana on tst7.
  `mariadb_*`, `wordpress_*`, `observability_*`, `keystone_*`, `cinder_*`, their
  tests and `inventory.yaml` are retargeted; see `docs/TESTS.md` section L for
  the move-over order. `etcd_grow_cluster.scala` is marked as not runnable
  against tst3/tst4 any more.

### Changed — `cephadm_install.scala` allows the legacy cephx cipher
- After bootstrap it runs `ceph mon set auth_allowed_ciphers aes,aes256k` (only
  on Ceph releases that have the option), so clients with older Ceph libraries,
  such as the OpenStack Kolla images, can authenticate against a patched
  (19.2.6+) cluster. A test-cluster compromise; enforce `aes256k` once the
  clients are upgraded.

### Changed — VM provisioning split into ZFS and native variants (native variant run on gs3)
- `manifests/kvm_vm_provision.scala` renamed to `kvm_zfs_vm_provision.scala` (the
  object and playbook name follow; behaviour unchanged). References in
  `kvm_vm_start.scala`, README, inventory and the CLI help were updated; older
  CHANGELOG entries keep the old name.
- New `manifests/kvm_native_vm_provision.scala`: the same playbook without ZFS.
  Each VM's files go in a plain directory, `/var/lib/libvirt/images/orphera/<vm>`
  by default (`ORPHERA_VM_DIR_ROOT` changes the parent), created with `mkdir` and
  removed with `rm -rf` on re-provisioning. Run on gs3 for tst13 (10.10.5.25): all six
  stages completed first time and the VM answered SSH ~10 s after start.

### Added — test_observability_stack.sh (ran clean, 2026-10-11)
- `manifests/test_observability_stack.sh` tests the Prometheus/Grafana stack on tst7
  end to end from the machine running it: applies `observability_stack.scala` and
  `observability_extended.scala`, then checks over HTTP that every target is up per job
  (node_exporter 7, haproxy 3, mysqld 3, prometheus 1), that real data arrives (CPU metrics
  from all 7 nodes, `wsrep_cluster_size` 3 on each Galera node, `mysql_up`, haproxy metrics),
  that Grafana is healthy and its Prometheus datasource answers a query through Grafana's own
  proxy API, and that re-applying both playbooks is idempotent. `NO_APPLY=1` checks without
  applying. (`test_observability.sh`, the run-log test, is separate and passed 26/26.)

### Fixed (symptom) — apt cache: concurrent Release-file requests make apt hang
- Cause of the hung `apt update` on tst5 and tst1: with many nodes asking for the same stale
  `InRelease` at once (any playbook installing on several nodes), apt-cacher-ng 3.7.4 logs
  `storage error [Checked size beyond EOF] ... File exists` / `Failure to move file ... out of
  the way` and drops one client's connection; apt then waits on a half-closed socket. The
  pipelining/timeout entry below did not fix it.
- Tried and reverted: `DontCacheRequested: /(In)?Release([.]gpg)?$` makes apt-cacher-ng answer
  `400 Bad Request` for every Release file, which broke `apt update` on all clients. Do not use.
- Now set: `VfileUseRangeOps: 0` in the drop-in (the documented way to stop Range-based
  revalidation of volatile files; the error is a size check during that revalidation).
  `test_apt_cache.sh` has a check that runs `apt-get update` on all ten clients at once and
  asserts none hang and no new storage errors are logged. First run with the fix (2026-10-11,
  cache freshly rebuilt): all 10 `apt update` runs completed, none hung, but the cache still
  logged 4 storage errors, so the race is not removed (test 13 passed, 1 failed). Whether the
  hang itself is gone needs repeated runs; see docs/TESTS.md K3.
- Five further rounds (Release files deleted from the cache each time, ten clients updating at
  once) all finished on all ten clients: 60 clean runs in total, where roughly 1 in 10 hung
  before. The cache still logs `Failure to move file ... File exists` (it renames the stale
  file to a name made from the current second, so same-second requests collide); apt recovers
  with the client settings, so the test now reports this as a warning.

### Fixed — apt clients could hang on a half-closed connection to the apt cache (did not help; see above)
- `apt_cache_clients.scala` now also writes `Acquire::http::Pipeline-Depth "0"`,
  `Acquire::http::Timeout "30"` and `Acquire::Retries "3"`. Seen on tst5: `apt-get update`
  stuck for 7 minutes, both sockets to tst11:3142 in CLOSE-WAIT, while the cache itself was
  healthy. Re-apply `apt_cache_clients.scala` to pick it up.

### Added — rpm package cache on tst12 (test_rpm_cache.sh 11/11)
- `manifests/rpm_cache.scala` (+ `rpm_cache_teardown.scala`, `test_rpm_cache.sh`):
  nginx caching mirror on a new node, tst12 (10.10.5.24), port 8080, for the
  Rocky and EPEL download hosts (verified HTTPS upstream; 30-day lifetime for
  files, 5 minutes for repomd.xml; 80 GB limit). `manifests/rpm_cache_clients.scala`
  writes a dnf repository file on tst8 with the cache first and the official
  Rocky host as the second baseurl, and sets the stock Rocky repo files aside
  (`*.orphera-off`; the teardown restores them). New `config/tst12.yaml` and
  inventory entry. Passed on the test fleet first time: `tree` was a MISS then a HIT in
  the cache log, and `dnf makecache` worked with nginx stopped (official-host fallback).

### Added — apt package cache on tst11 (test_apt_cache.sh 12/12)
- `manifests/apt_cache.scala` (+ `apt_cache_teardown.scala`, `test_apt_cache.sh`):
  apt-cacher-ng on a new node, tst11 (10.10.5.23), caching plain-HTTP Ubuntu
  repositories; it refreshes its own package indexes through the cache once up.
  `manifests/apt_cache_clients.scala` points apt on the Ubuntu test nodes at it
  with a proxy auto-detect script (`/usr/local/sbin/orphera-apt-proxy`), so a
  node uses the cache when it answers and fetches directly when it does not;
  HTTPS repositories are always fetched directly. New `config/tst11.yaml` (Ubuntu
  VM, 120 GB disk) and inventory entry. The test downloads a package from two
  nodes and checks the cache's own log for one fetch and two deliveries, then
  stops the cache to prove the fallback. Passed on the test fleet.

### Added — OpenStack command-line clients on scala0
- `utils/openstack-client-setup.sh`: creates a virtualenv with
  `python-openstackclient` outside the repository (`~/.venvs/openstack`), fetches
  Keystone's test CA (ssh, falling back to the TLS handshake) and writes an rc
  file (`~/.config/openstack/admin-openrc.sh`, mode 600). `source` it, then
  `openstack token issue`, `openstack volume list` and so on;
  `deactivate-openstack` undoes it. The credentials are the project's test
  values. Idempotent; checks itself by issuing a token. Passed on scala0 against the
  real fleet (needs the python3-venv package).

### Added — OpenStack Keystone, Kolla cache and Cinder from Kolla images (run on the test fleet 2026-10-10)

- `manifests/keystone_single_node.scala`: Keystone on one node (default tst7)
  using the Galera cluster behind the 10.10.5.100 VIP as its database. Runs the
  Kolla `keystone` container image under podman and a systemd unit; Orphera
  writes what kolla-ansible would (`keystone.conf`, the Apache vhost, Kolla
  `config.json`, with the WSGI script path and Apache flavour detected from the
  image), a private test CA and server certificate (reused on re-runs, CA added
  to the node's trust store), and runs `db_sync`, fernet/credential setup and
  `bootstrap` in one-off containers. API on https://<node>:5000/v3/. Confirms
  with a TLS health check and a real admin token. Written to work on Ubuntu or
  Rocky hosts. Passed on tst6 (Ubuntu): `test_keystone.sh` 11/11.
- `manifests/kolla_cache.scala` (+ `kolla_cache_teardown.scala`): a Kolla image
  cache on a new node, tst9 (10.10.5.21): the stock `registry:2` image as a
  pull-through mirror of quay.io under podman/systemd, with the Keystone image
  pre-pulled. `keystone_single_node.scala` points podman at it as a mirror and
  falls back to quay.io. New `config/tst9.yaml` (Ubuntu VM, 120 GB disk) and
  inventory entry. Passed on tst9; tst6 pulls through it.
- `manifests/cinder_single_node.scala` (+ `cinder_teardown.scala`,
  `test_cinder.sh`): Cinder on a new node, tst10 (10.10.5.22), from Kolla images
  under podman/systemd (cinder-api, cinder-scheduler, cinder-volume) with a
  RabbitMQ container, volumes stored as RBD images in the existing Ceph cluster
  (pool `volumes`, cephx user `client.cinder` with a fixed test key), database
  on Galera, identity from Keystone (the CA is taken from Keystone's TLS
  handshake). Registers the service and endpoints in Keystone through a small
  stdlib-Python helper. Keystone now serves leaf + CA (`server-chain.crt`).
  New `config/tst10.yaml` and inventory entry. Passed on tst10: `test_cinder.sh`
  12/12 (a volume becomes a real RBD image and is deleted cleanly). Note: the
  playbook runs `ceph mon set auth_allowed_ciphers aes,aes256k` because patched
  Ceph (19.2.6+) accepts only the new `aes256k` cipher by default and the Kolla
  images' Ceph 19.2.3 client only knows `aes`. This is a test-cluster
  compromise to remove once the images carry a newer client.
- `manifests/keystone_teardown.scala` and `manifests/test_keystone.sh`
  (lifecycle, independent checks, idempotence).

## [0.1.171] - 2026-10-09

### Added (branch `rocky-support`) — Rocky Linux / Red Hat-family hosts

Orphera now manages Rocky (tested on Rocky 10), and by design Alma, RHEL and
Fedora, alongside Debian/Ubuntu, with no extra command-line options: each
node's package manager and network backend are detected on the node.

- **Agent package tasks.** The agent picks apt or dnf by what the host has
  (`/usr/bin/apt-get`, else `/usr/bin/dnf`); a host with neither gets an
  immediate FAILED result. `DnfInstaller` / `RpmInstaller` implement install,
  remove, autoremove, dist-upgrade and install-package (`InstallDebPackage`
  RPC). `dist-upgrade` maps to `dnf upgrade`, `--update-cache` to a metadata
  refresh, `purge` is ignored and `name=version` becomes `name-version`. The
  process helpers moved from `AptInstaller` into `PackageSteps` unchanged.
- **RPM package.** `make rpm` builds `orphera-agent-<version>-1.noarch.rpm`
  from the same staged tree as the `.deb` (spec: `packaging/orphera-agent.spec.template`;
  needs `rpmbuild`). It requires `java-headless`, labels `run.sh` `bin_t` for
  SELinux and opens 50051/tcp in firewalld when they are present. `make release`
  now also builds it when `rpmbuild` is installed and skips it otherwise.
- **Mixed fleets.** `bootstrap`, `@bootstrap`, `teardown` and `deploy-agent`
  take the `.deb` and/or `.rpm` (`--file` picks one by extension; with no
  `--file` the newest of each is found). `bootstrap` and `teardown` ask the host
  over SSH which package manager it has; `deploy-agent` uses the node's
  reported OS. A failed package-manager probe now reports the ssh output and
  user (a missing `--ssh-user` shows as "Permission denied" for root).
- **`network-apply` on NetworkManager.** On a host with `nmcli` and no
  `networkctl` the agent backs up and restores
  `/etc/NetworkManager/system-connections/*.nmconnection`, applies with
  `nmcli connection reload` then `up` per profile. systemd-networkd hosts are
  unchanged.
- **`gen_set_dns.scala`** tells NetworkManager `dns=none`
  (`/etc/NetworkManager/conf.d/90-orphera-dns.conf`) before writing a static
  `/etc/resolv.conf` on hosts without systemd-resolved. `gen_dist_upgrade.scala`
  no longer says "apt" in its task label.
- **`kvm_vm_provision.scala`.** Derives `--os-variant` from the image name
  (`Rocky-10-...` -> `rocky10`, otherwise `ubuntu24.04`) and falls back to
  `generic` where `virt-install --osinfo list` lacks it. The define-and-start
  script runs under `set -e` (a failed virt-install used to report success).
  It passes `--machine q35`, a `virtio-scsi` controller (with the `generic`
  variant virt-install picks i440fx and an LSI controller, which a Rocky kernel
  cannot boot from) and the qemu guest-agent channel. The cloud-init template
  now also sets root's console password (same as localadmin's) and the
  `lock_passwd` typo (`oock_passwd`) is fixed.
- **Test node `tst8`** (Rocky 10, 10.10.5.20, on gs3): `config/tst8.yaml` and
  an inventory entry. Note that `config/tst*.yaml` globs now include it.
- **Tested on tst8:** provision, `@bootstrap` with the rpm, `dist-upgrade`
  (dnf), `install` and its failure exit code, `deploy-agent` upgrade from an
  rpm, `gen_set_dns`, SELinux enforcing. Ubuntu regression: cephadm
  lifecycle passes with this code. See `docs/TESTS.md` section I. Not yet
  exercised: `network-apply` on either backend since the rollback fix below,
  the firewalld rule, the manifests that still use Ubuntu package names (ceph,
  etcd, galera, observability, wordpress).

### Fixed — `network-apply` rollback never undid the change (both backends)

The backup was taken when `network-apply` ran, but the new files are pushed
(`copy` / `write-file`) before that, so the backup already contained the
change and a rollback restored the same broken config. The agent now keeps a
known-good snapshot (`/var/lib/orphera/network-backups/known-good`), taken the
first time the agent starts and refreshed after every confirmed apply, and
rolls back to that. Found on tst8 when a deliberately wrong address stayed in
place after the timeout. Needs the agent redeployed; the snapshot is taken from
whatever config exists when the new agent first starts, so make sure it is good
at that moment.

### Fixed — CLI output

- A failed RESULT's reason (`FAILED: Cannot run program ...`) is now printed
  before `exit=1 success=false`; before, a spawn failure looked like a command
  that merely returned non-zero.
- Multi-config `cluster-playbook`: the `@bootstrap` step's lines were printed
  as `[tst8] [tst8] ...`; the label is no longer repeated.

### Fixed — agent: a task that raises before sending a RESULT no longer hangs the stream

The agent ends each task's response stream only on a RESULT event, and runs
the task in a detached fiber, so an exception raised before the task had sent
one died silently in the fiber and left the orchestrator waiting forever (first
seen as the failed-`apt-get update` hang, fixed earlier for `install` and
`dist-upgrade` only). `AgentServiceImpl.streamTask` now wraps all seven
streaming handlers (install, remove, autoremove, dist-upgrade, copy-file,
install-deb, run-command): any error becomes a `FAILED` RESULT. Needs the agent
redeployed to take effect.

### Added — `pipeline` verb: a chain of verbs on each node, nodes in parallel

    orphera pipeline "install tree" "dist-upgrade" "reboot --wait" --node-groups mons

Each step is one quoted verb line (`install`, `remove`, `autoremove`,
`dist-upgrade`, `copy`, `write-file`, `network-apply`, `deploy-agent`, `run`,
`fetch`, `facts`, `version`, `uptime`, `reboot`, `shutdown`). Every node runs
the steps in order and a failed step stops that node only; the nodes run in
parallel (`--parallel N`, default min(4, nodes)). Targets must be given with
`--nodes` or `--node-groups`, and a step may not carry its own. Output is
prefixed `[node]`, saved to `.orphera-build-logs/<time>/<node>.log`, and ends
with the same summary table as multi-config `cluster-playbook`; exit 1 if any
node failed. `--quiet` shows only step headers and failures. Each step runs as
a child `orphera` process, so it is audited like a hand-typed command and
Ctrl-C kills it. Steps are validated before anything runs.

Also: a child's output that already starts with `[label]` is no longer prefixed
a second time (removes the doubled `[tst1] [tst1]` in `cluster-playbook`), and
`--quiet` now also shows `success=false` lines.

## [0.1.163] - 2026-10-08

### Fixed — ad-hoc verbs exit non-zero when a node reports failure

`install`, `remove`, `dist-upgrade`, `run`, `copy` and the other verbs that
act on nodes printed `success=false` for a failed task but still exited 0.
`ConsoleRenderer` now counts unsuccessful RESULT events and the CLI exits 1 if
any node failed, so scripts and `cluster-playbook` chains can rely on `$?`.

### Added — `@bootstrap` chain step and `manifests/gen_dist_upgrade.scala`

So one `cluster-playbook` command can take a VM from nothing to configured:
```bash
orphera cluster-playbook manifests/kvm_vm_provision.scala @bootstrap \
  manifests/gen_set_dns.scala manifests/gen_dist_upgrade.scala manifests/gen_packages.scala \
  --ssh-user localadmin --forget-host-key --config config/tst*.yaml --parallel 8 --quiet
```
- `@bootstrap` is a built-in step, not a file: it installs the agent on the config's
  `hostname` node (which must already be in `inventory.yaml`) over SSH, through the same
  code as `orphera bootstrap`. Its options are new `cluster-playbook` flags with
  `bootstrap`'s defaults: `--ssh-user` (default root), `--ssh-key`, `--file` (default:
  newest `orphera-agent_*_amd64.deb` here), `--forget-host-key`. It needs `--config`,
  works in a single run and in a parallel multi-config run, and its output goes to the
  config's prefixed output and log like a playbook's. A failure stops that config's chain.
  Any other `@name` is rejected up front.
- `manifests/gen_dist_upgrade.scala` (playbook `gen-dist-upgrade`): `apt-get update` and
  `dist-upgrade` on the config's `hostname` node, via `Task.DistUpgrade`.
- Internals: `Orchestrator.bootstrapAgent` takes an optional `onLine` sink (default
  unchanged); `Command.RunClusterPlaybook` gained a `BootstrapOpts` field.
- **Not compiled or run** (no Scala compiler here, build uses `-Werror`); shell
  completion updated and exercised against a stub.

### Added — `cluster-playbook` runs its chain for several `--config` files in parallel

`orphera cluster-playbook a.scala b.scala --config config/tst*.yaml [--parallel N] [--quiet]`
runs the whole chain (in order, stopping at the first failure) once per config, the
configs in parallel — at most `--parallel` at a time, default min(4, number of configs).
- `--config` takes several files (values run up to the next `--flag`, so a shell glob
  works; comma-separated lists and repeating the flag work too). With zero or one config
  nothing changes.
- A failure stops that config's chain only; the others carry on. Each config's output is
  prefixed `[tst3]`, appended to `.orphera-build-logs/<time>/<config>.log`, and the run
  ends with a per-config summary (status, time, where it stopped, log path, last lines
  of failed logs). Exit status is non-zero if any config failed. `--quiet` limits the
  terminal to stage headers, failures and the summary. Ctrl-C kills every child
  process tree.
- `.scala` playbooks only in this mode (a YAML playbook cannot read a config). Config
  file names (without extension) must be distinct, since they label the output.
- Each child gets `ORPHERA_RUN_TAG=<config name>`; `RunLog` and `Checkpoint` add it to
  their file names (`...-<timestamp>-<tag>.jsonl`, `...-<playbook>-<tag>.txt`) so
  parallel runs of the same playbook no longer share a file, and `--resume` resumes each
  config where it stopped. `log-summary <playbook>` still finds tagged logs. Untagged
  runs are named as before.
- Audit log records every config and the parallelism. Shell completion offers
  `--parallel`/`--quiet` and completes files after each `--config` value.
- **Not compiled or run**: this was written without access to a Scala compiler (and the
  build uses `-Werror`); only the shell completion was exercised. Needs `make` and a
  test with the playbook chain before relying on it. `bootstrap` and `dist-upgrade` are
  not playbooks, so they still need `par-mk-new-and-empty.sh`.

### Changed — `par-mk-new-and-empty.sh`: lock only the host-key removal; hypervisor lock off by default

Measured on scala0 (2026-10-08, 8 nodes): provisioning all eight VMs at once, two
per hypervisor, took 35-45 s each (a lone provision is about 33 s) with no
failures, so the per-hypervisor lock is now opt-in (`-H`; `-L` is accepted and
ignored). That alone did not help — a full run still took 16m37s — because the
whole of `bootstrap` was serialized on the `known_hosts` lock (60-90 s per node,
tst7 waited about 9.5 minutes). Only `ssh-keygen -R`, which rewrites
`~/.ssh/known_hosts`, needs the lock, so the script now runs that itself
(host read from `inventory.yaml`) under the lock and runs `bootstrap` unlocked,
without `--forget-host-key`; bootstrap's own ssh only appends the new key. A node
with no `host:` in `inventory.yaml` falls back to the old behaviour (bootstrap
`--forget-host-key`, locked). A concurrent rewrite can at worst drop another
node's just-appended key, which `accept-new` re-adds on the next connection.
Exercised against stubs only (overlapping bootstraps, locked `ssh-keygen`,
fallback); not yet run on the real nodes.

### Added — `manifests/par-mk-new-and-empty.sh`: parallel version of mk-new-and-empty.sh

Builds each node's pipeline (provision, bootstrap, DNS, dist-upgrade, packages) as
its own background job, `-j N` at a time (default 4; `-j 1` is sequential with
plain output). Options: `-f <deb>`, `-q` (banners and summary only on the
terminal), optional node arguments. Output is prefixed `[tst3]`, and every node's
full output is saved in `.orphera-build-logs/<time>/<node>.log`. A failed step
stops that node only; the summary lists status and time per node and the tail of
each failed log, and the exit code is non-zero if any node failed. Ctrl-C stops
all running nodes.
Two steps are serialized with `flock`: provisioning (one VM at a time per
hypervisor, read from the config) and `bootstrap` (it edits `~/.ssh/known_hosts`).
Launches are staggered by about a second so same-playbook run logs
(`.orphera-logs/<kind>-<playbook>-<second>.jsonl`) don't share a file. Don't combine
with `--resume`: checkpoint state is per playbook name. `mk-new-and-empty.sh`
itself is unchanged. Exercised only against a stubbed `orphera` (concurrency,
lock queueing, failure isolation, `-q`, `-j 1`, stop on TERM).

### Changed — `manifests/mk-new-and-empty.sh`

- The agent package is now the newest `orphera-agent_*_amd64.deb` in the current
  directory (or `-f <file>`), failing clearly if none exists; the old
  `orphera-agent_0.1.???_amd64.deb` glob passed the literal pattern, or several
  files, to `--file` when there was no single match.
- `bootstrap` gets `--forget-host-key`, since a rebuilt VM keeps its name but has a
  new SSH host key.
- A failing step now stops that node (the old script carried on, e.g. running
  `dist-upgrade` against a VM that never got an agent); the script moves to the
  next node, lists the failures at the end and exits non-zero.
- Optional node arguments (`3`, `tst3`) instead of always building tst0-tst7; every
  `config/<node>.yaml` is checked up front, before any VM is created.
- Timestamped step headers, printed in green when stdout is a colour-capable
  terminal (off when piped, with `NO_COLOR` set, or `TERM=dumb`). Exercised only
  against a stubbed `orphera`.

### Fixed — `cephadm_teardown.scala` removes the leftover download.ceph.com apt source

`cephadm add-repo` leaves `/etc/apt/sources.list.d/ceph.list` (and a signing key)
behind and `cephadm rm-cluster` doesn't touch them. On noble the `debian-squid`
repo has no Release file, so afterwards every `apt-get update` on that host
failed — which hung the MariaDB Galera install stage on tst0. The teardown's
cluster-removal step now deletes any `sources.list.d` file that references
`download.ceph.com`, plus the `ceph.release.gpg` key, only when such a source was
found. Installed packages are left alone. Not run against a host yet;
`cephadm_teardown.yaml` (the older YAML playbook) is unchanged.

### Fixed — agent hung when `apt-get update` failed during an install

`AptInstaller.install` chained `apt-get update` (via `runNoResult`, which raises
on a non-zero exit) before the install without catching the raise. The error died
in the detached fiber, no RESULT event was queued, and the orchestrator's stream
never ended — `Task.Install` on that node hung forever (seen on tst0 after a
`download.ceph.com/debian-squid noble` source 404'd). It now emits a FAILED
RESULT with the error, as `distUpgrade` already did. Not compiled or run here;
needs `make` and an agent redeploy on the affected nodes.

### Changed — `inventory.yaml`: tst0, tst1 and tst2 data disks use serial-based by-id paths

`osd_disks` / `zap_disks` for tst0, tst1 and tst2 now name the fixed QEMU serials
that `kvm_vm_provision.scala` assigns (`/dev/disk/by-id/scsi-0QEMU_QEMU_HARDDISK_<vm>-data1`
and `-data2`) instead of the old `drive-scsi0-0-0-N` names, which depended on
attach order. tst0 was confirmed against `ls -l /dev/disk/by-id` on the VM; tst1
and tst2 follow the same naming but must have been (re)provisioned with the
serials for the paths to exist. tst3/tst4 and the other nodes are unchanged.

### Fixed — shellcheck findings in `manifests/test_vip_failover.sh`

Three SC2029 and a set of SC2317 reports, all info-level:
- `holds_vip` no longer builds a remote `grep` command: it fetches `ip -4 addr
  show` over ssh and greps locally (also avoids `ssh | grep -q` under `pipefail`
  failing on SIGPIPE when grep exits early). Matching is now a fixed-string
  `$VIP/` instead of a regex where the dots matched anything.
- `ssh_cmd` and `vip_reachable` genuinely do send caller-built / script-constant
  strings to the node, so those carry a `shellcheck disable=SC2029` with the
  reason beside it.
- `cleanup` (trap) and the `check_moved_on` / `check_reclaimed` predicates (called
  via `"$check_fn"`) were flagged unreachable (SC2317) only because shellcheck
  can't follow indirect calls; annotated, and the predicates are now defined once
  at top level instead of three times inline.
- Dropped a stale comment saying `test_mariadb_galera.sh` still used the wrong
  SSH user.
Syntax-checked, and the new `holds_vip` logic was exercised against a stubbed
`ssh` (VIP present / absent / node down); shellcheck itself and the real drill
have not been rerun.

### Fixed — `manifests/test_mariadb_galera.sh` shellcheck SC2029

`mariadb_query` built its remote command as `sudo mariadb -N -e "$sql"`, which
expands `$sql` on the client and has the remote shell re-parse it (so a double
quote, backtick or `$` in a statement would break or expand on the node).
The SQL is now piped to `sudo mariadb -N` on stdin. Same output format (batch
mode); shellcheck is clean for that line. Not run against the cluster yet.

### Changed — `vm_packages.scala` renamed to `gen_packages.scala`

`manifests/vm_packages.scala` is now `manifests/gen_packages.scala` (object and
playbook name `gen-packages` follow, as with `gen_set_dns.scala`); earlier entries
use the new name. Run it as `orphera cluster-playbook manifests/gen_packages.scala
--config config/tst0.yaml`. Old `--resume` checkpoints for `vm-packages` don't
carry over. Not compiled or run yet.

### Fixed — agent's apt post-check executed every installed binary (halted tst0)

After an install, `AptInstaller.waitForBinariesVisible` listed each package's
files with `dpkg -L` and **ran every `/usr/bin` and `/usr/sbin` binary with no
arguments** to check it was "ready". For a package that ships `halt`,
`poweroff`, `reboot` or `shutdown` that halts or reboots the host: installing
(or even re-running install on) `molly-guard` — whose wrappers a non-SSH caller
like the agent passes straight through — halted tst0 at the end of the run,
twice (2026-10-07 13:23:29 and ~13:50 BST), with libvirt still reporting the VM
as `running`. It now only waits for the file to exist and be executable.
Affects every apt-based task, not just `gen_packages`. **Needs the agent rebuilt
and redeployed** (`make`, then `deploy-agent`); until a node runs the fixed
agent, do not install `molly-guard`, `systemd-sysv` or anything else shipping
those commands on it. Not compiled or run yet.

### Changed — `kvm_vm_start.scala` resets a "running" VM that is actually dead

libvirt reports a halted or hung guest as `running`, so the playbook used to say
"already running" and then time out on SSH (tst0, 2026-10-07: guest halted at
13:23:29 BST by something outside Orphera's audit log, still `running`). If the
domain is `running` but answers neither ping nor TCP 22 from the hypervisor for
24s, the playbook now hard-resets it (`virsh reset`) and continues to the SSH
wait. A VM it starts itself is never reset. Cause of that halt not found:
ruled out the audit log, shell history, gs1's journal and the cloud-init config.
Not compiled or run yet.

### Changed — `set_dns.scala` renamed to `gen_set_dns.scala`

`manifests/set_dns.scala` is now `manifests/gen_set_dns.scala` (object, playbook
name `gen-set-dns`, error prefix and the marker comment it writes all follow);
earlier entries below use the new name. Run it as
`orphera cluster-playbook manifests/gen_set_dns.scala --config config/dns.yaml`.
Resolv.conf files already written under the old marker
(`# Managed by Orphera (manifests/set_dns.scala)`) are still recognised when a
later run without `round_robin` restores the resolved stub. The playbook name
change means an old `--resume` checkpoint for `set-dns` won't carry over.
Not compiled or run yet.

### Changed — `gen_set_dns.scala` takes its target node from the config's `hostname`

With a per-VM config (`--config config/tst0.yaml`) the playbook ignored the file's
`hostname:` and fell through to the default list tst0-tst5, applying DNS to six
nodes. The target is now `nodes:` if present, otherwise the config's `hostname:`
(one node), and only with neither the old tst0-tst5 default. `config/dns.yaml`
(which has `nodes:`) behaves as before. Manifest only — `git pull` is enough.
Not compiled or run yet.

### Added — `manifests/gen_packages.scala`

`orphera cluster-playbook manifests/gen_packages.scala --config config/tst0.yaml`
installs `pre_basic_packages` then `basic_packages` from the per-VM config on
that VM (the config's `hostname`, as an inventory node), finally wiring up the two
lists `VmParams` has been parsing without using. Missing or empty lists are
skipped (both empty: a message and nothing else); blank and duplicate entries are
dropped, and a package in both lists is installed once, in the `pre` stage;
`apt-get update` runs once. The VM needs the Orphera agent and an `inventory.yaml`
entry first (`orphera bootstrap --forget-host-key`). `--config` is required. Not
compiled or run yet.

### Added — `manifests/kvm_vm_start.scala`

`orphera cluster-playbook manifests/kvm_vm_start.scala --config config/tst0.yaml`
starts the VM named by the config's `hostname` on the hypervisor named by its
`hypervisor`, using the same per-VM config file as `kvm_vm_provision.scala`
(also reads `nic0.ipaddress` to wait for SSH). `--config` is required, with no
hardcoded fallbacks. Idempotent: running is left alone, paused is resumed,
shut-off is started, an undefined domain fails (it never creates one). Waits up
to 180s for SSH on the guest. The counterpart to `orphera shutdown` for VMs.
Not compiled or run yet.

### Added — `orphera shutdown`

`orphera shutdown --nodes tst0,tst1 --yes [--delay 5]` (or `--node-groups`)
powers the hosts off. New `TriggerShutdown`/`ShutdownRequest`/`ShutdownAck` RPC;
the agent's `Shutdowner` runs `shutdown -P now` after the delay, detached via
`systemd-run` (same approach as `Rebooter`). Unlike most verbs it never defaults
to "all nodes": it refuses without explicit targets and without `--yes`, since
there is no remote way to power a host back on. Success means the agent
acknowledged scheduling it, not that the host has gone down. Audit-logged;
usage, completion and README updated. Needs `make orpheracli` **and** an agent
redeploy (protocol change). Not compiled or run yet. No playbook `shutdown:`
task yet.

### Changed — `kvm_vm_provision.scala` sets the VM to autostart

After `virt-install` the same task runs `virsh --connect qemu:///system
autostart <vm>`, so a VM this playbook creates comes back on its own when the
hypervisor reboots. Idempotent (re-running on an existing domain is harmless; the
playbook already destroys and recreates it). Applies to newly provisioned VMs; an
existing one needs `virsh autostart <vm>` once by hand. Not compiled or run yet.

## [v0.1.156] - 2026-10-06 — development baseline

First git tag (`v0.1.156`, commit `3dfb438`, matching `VERSION` 0.1.156 and
`orphera-agent_0.1.156_amd64.deb`). Marks a state that compiles; everything
listed below up to the previous entry was included in it, and not every item
has been exercised on real nodes (those say "not compiled or run yet", which
predates this tag compiling). Later changes go under [Unreleased] until the next
tag.

### Changed — `kvm_vm_provision.scala` gives every disk a fixed QEMU serial

`virt-install` now passes `serial=<vm>-root`, `<vm>-swap` and `<vm>-dataN` for
each disk, so the guest's `/dev/disk/by-id/scsi-0QEMU_QEMU_HARDDISK_<serial>`
path is chosen by us rather than derived from libvirt's slot-dependent
`drive-scsi0-0-0-N` alias (which moved once already). The final message prints
the by-id path of each extra data disk, ready for `osd_disks`/`zap_disks` in
`inventory.yaml`. Applies to newly provisioned VMs only. The exact by-id prefix
is not yet confirmed on real hardware — check once with `ls -l /dev/disk/by-id/`.
Not compiled or run yet.

### Fixed — `kvm_vm_provision.scala` ignored `disks:` from `--config`

The extra disks listed under `disks:` (e.g. `- disk: 128`) were parsed but never
created, so tst0 came up with only the root disk and swap. Each entry (a size in
GB) now becomes a blank qcow2 `<vm>-dataN.qcow2` in the VM's directory, created
in the stage-vm-image step and attached by `virt-install` after the swap disk.
A non-numeric or non-positive entry fails the run up front. `pdisks:` is still
not implemented and now prints a warning instead of being silently ignored.
Applies on the next provision; an already-built VM is not changed. Not compiled
or run yet.

### Changed — `VmConfigYaml` renamed to `ConfigYaml`

`VmConfigYaml.scala` / `object VmConfigYaml` is now `ConfigYaml`, since `--config`
is no longer VM-specific. Same API (`ConfigYaml.fromEnv()`, `load`); the
`VmParams`/`Nic0` case classes keep their names. References in the CLI help,
`kvm_vm_provision.scala`, README and earlier changelog entries were updated to
match. Manifests that call `VmConfigYaml.fromEnv()` must switch to
`ConfigYaml.fromEnv()`. Not compiled yet.

### Fixed — `--config` rejected `disks: [- disk: 128]`

`ConfigYaml` decoded `disks`/`pdisks` as `List[String]`, so a real config
with `disks: [{disk: 128}]` failed with "wrong type, expecting string". Entries
may now be a string, a number, or a one-key map (`disk: 128`), each reduced to
its value as a string. Needs `make orpheracli`. Not compiled or run yet.

### Added — `--node-groups` targeting

`--node-groups g1,g2` on any command that takes `--nodes`: expands to the
members of those `inventory.yaml` `groups:` entries (union with any `--nodes`,
duplicates dropped). Unknown group names fail with the list of defined groups.
Implemented as an argument rewrite in `Cli.expandNodeGroups` ahead of the
per-command parsers, so no command needed changes and the audit log shows the
expanded node list. Usage text, README and bash completion (group names read
from `inventory.yaml`) updated. Not compiled or run yet.

### Added — `orphera bootstrap --forget-host-key`

Opt-in flag that runs `ssh-keygen -R <host>` locally before bootstrap's first
SSH step, so a rebuilt VM (new host keys, reused IP/hostname) no longer fails
with "REMOTE HOST IDENTIFICATION HAS CHANGED". Without the flag a changed key
still stops the bootstrap. Recorded in the audit log as `forget_host_key`;
added to the completion file, usage text, and `kvm_vm_provision.scala`'s closing
message. Not compiled or run yet.

### Changed — `bootstrap` installs a JRE first

`orphera bootstrap` now runs `apt-get update` and `apt-get install -y
default-jre` over SSH before copying the agent `.deb` over and `dpkg -i`-ing
it. The package `Depends:` on `default-jre-headless (>= 17)`, but `dpkg -i`
doesn't resolve dependencies, so on a fresh node with no Java it left the
agent unconfigured. Both steps use the agent's apt options with
`DEBIAN_FRONTEND=noninteractive` (`SshDeployer.aptGet`); a failure at either
aborts that node's bootstrap before anything is pushed. Not compiled or run
yet.

### Fixed — `manifests/gen_set_dns.scala` treated a masked systemd-resolved as present

The per-node detection added for tst0 used `systemctl cat systemd-resolved.service`,
which succeeds for a *masked* unit. On gs2 and gs3 (resolved masked, static
resolv.conf) the script took the resolved path and failed at the restart
("Unit systemd-resolved.service is masked"); gs1, with resolved running,
worked. Detection now checks `systemctl show -p LoadState --value`, which is
`loaded` only for a usable unit (`masked`/`not-found` otherwise), so masked and
missing both take the static-resolv.conf path. Not compiled or run yet.

### Fixed — `manifests/gen_set_dns.scala` failed on nodes without systemd-resolved

A real run against tst0 failed at `systemctl restart systemd-resolved`
("Unit systemd-resolved.service not found"): tst0 has a plain static
`/etc/resolv.conf`, networkd only, and no resolved — the playbook had assumed
resolved everywhere. The apply step is now one script that detects resolved
per node at run time: with resolved it writes the drop-in and restarts it as
before; without it, it writes a static `/etc/resolv.conf` (same Orphera marker
line, `options rotate` only under `round_robin`) and checks it. WriteFile can't
express this since the target file depends on the node, so the script does its
own temp-file-then-rename write. `round_robin` is unchanged in effect (static
file always, drop-in removed). Verified only by rendering the generated shell
and running it locally against a scratch path, not by compiling or running the
playbook.

### Added — `dist-upgrade` CLI command

`orphera dist-upgrade [--nodes host1,host2] [--no-update-cache]` runs the new
`RunDistUpgrade` RPC (`apt-get update` unless `--no-update-cache`, then
`dist-upgrade`, keeping existing config files) on the targeted nodes in
parallel, same shape as `autoremove`. Unlike `install`'s opt-in
`--update-cache`, the update defaults on, matching `Task.DistUpgrade`. Audited
like the other mutating package commands (`dist-upgrade` with `nodes` and
`update_cache` fields), and added to bash completion. Not compiled or run yet.

### Added — `round_robin` option for `manifests/gen_set_dns.scala`

`round_robin: true` in the `--config` file (default `false`) spreads DNS
queries across the configured servers. systemd-resolved, which the playbook
normally drives via a drop-in, has no rotate option — it sticks to one server
and only fails over — so this mode writes a static `/etc/resolv.conf`
(replacing the resolved stub symlink) with glibc's `options rotate` instead,
and removes the resolved drop-in. Requires 2-3 `dns_servers` (glibc ignores
anything beyond 3; the playbook rejects other counts rather than silently
dropping some). Running again without `round_robin` restores the stub symlink,
but only when the file still carries Orphera's marker line — a hand-written
resolv.conf is left alone. Trade-off: on those nodes resolved's stub, caching
and per-link DNS are bypassed for anything reading resolv.conf.
Not compiled or run yet.

### Added — `dist_upgrade` task (`Task.DistUpgrade`)

A native `apt-get dist-upgrade` task, for playbooks that previously had to
hand-roll it through `run_command` (with `DEBIAN_FRONTEND`, apt lock timeout
and conffile options all spelled out per use — see the old
`manifests/apt-dist-upgrade.yaml`). `Task.DistUpgrade(updateCache = true)` /
YAML `dist_upgrade:` with `update_cache:` (default `true`). New `DistUpgrade`
proto message and `RunDistUpgrade` RPC; agent side is `AptInstaller.distUpgrade`
(runs `apt-get update` first when `updateCache`, then `dist-upgrade -y` with
`--force-confdef`/`--force-confold`). A failed update emits a FAILED result
event rather than raising inside the detached fiber — raising there would
leave the orchestrator's stream (which only ends on a RESULT) hanging.
Also exposed as the `dist-upgrade` CLI command (see below). Requires rebuilding and
redeploying the agent, since the new RPC is agent-side.

### Added — `--config` (per-VM YAML config files for `.scala` scripts)

A new `playbook`/`cluster-playbook` flag, `--config <path>`, for
reading real per-VM sizing/network values into a `.scala` script
instead of hardcoding one Scala val per field per VM. Motivated by
`manifests/kvm_vm_provision.scala`, which previously hardcoded
memory/cpu/disk/nic values and, once a real `testvm0-config.yml` was
seen, turned out to not match it in several places (wrong NIC name,
placeholder sizing).

New file `ConfigYaml.scala` parses the kayobe/kttb-virt-ansible
project's own per-VM config file shape (`params:` block with
`hypervisor`/`hostname`/`disk`/`memory`/`cpu`/`dns1`/`dns2`/
`host_type`/a nested `nic0:`/etc. — not a format invented here) into
`VmParams`/`Nic0` case classes. `ConfigYaml.fromEnv()` is what a
script calls — reads the path from `ORPHERA_CONFIG`, the same
environment-variable hand-off `--resume`/`ORPHERA_RESUME` already uses,
since `IOApp.Simple`'s `run: IO[Unit]` has no access to process args at
all.

`Command.RunPlaybook`/`RunClusterPlaybook` (`Cli.scala`) both gained a
`config: Option[String]` field; `Main.scala`'s `runScalaPlaybookScript`
sets `ORPHERA_CONFIG` on the subprocess when given. Has no effect on
a `.yaml` file or a compiled, registered playbook — neither has any
code of its own that could read the env var — `orphera` prints a note
rather than silently ignoring the flag in that case.

`kvm_vm_provision.scala` is now wired to `ConfigYaml.fromEnv()` end
to end — `hypervisorNode`, `vmName`, `baseImage`, `diskSizeGB`,
`memoryMB`, `vcpus`, `nicName`, `nicBridge`, `cpuMode`, `domainname`,
`dns1`/`dns2`, `ipAddress`, `gateway`, and `netmask` all read from the
parsed config when `--config` is given, falling back to testvm0's
own prior hardcoded values otherwise. `pre_basic_packages`/
`basic_packages` are parsed but still not wired in anywhere — no
command-execution primitive reaches an uninventoried node yet.

### Fixed — `confirm-vm-reachable` (`manifests/kvm_vm_provision.scala`) failing for three separate, real reasons

Three distinct bugs, each found by a real run against `gs1`/`testvm0`,
each of which independently made this stage fail:

1. **30s timeout too tight.** A real fresh boot's sshd started
   listening ~11s after boot, but the first successful pubkey auth
   didn't happen until ~47s after THAT (~60s after boot) —
   cloud-init's users/ssh module writes `authorized_keys` late in its
   "Final" stage, well after sshd itself comes up. Bumped
   `HealthCheck.Ssh`'s `timeoutSeconds` from 30 to 180.
2. **Stale host key on the IP, mistaken for a timeout.** `testvm0` is
   destroyed and recreated at the same IP across runs by design, and
   cloud-init regenerates a fresh host key every boot. Once the
   operator's own `known_hosts` recorded a key for that IP from an
   earlier run, every later run hit "REMOTE HOST IDENTIFICATION HAS
   CHANGED" / "Host key verification failed" on every poll —
   `SshDeployer.checkAlive`'s `.attempt.map(_.isRight)` swallowed the
   real reason, so it looked identical to a plain timeout. Fixed by
   adding a `persistHostKey` flag to `SshDeployer.sshRun`/
   `sshBaseArgs`; `checkAlive` now passes `persistHostKey = false`,
   adding `-o UserKnownHostsFile=/dev/null` for this one path — correct
   specifically because `HealthCheck.Ssh` exists only for a VM whose
   host key is expected to change across runs. `bootstrap`/`teardown`/
   `scp` (real, persistent nodes) are unaffected. `checkAlive` also no
   longer discards the real per-poll ssh output — it's now printed on
   each failed poll instead of silently swallowed.
3. **Hardcoded, stale authorized key.** `CloudConfigTemplate`'s
   cloud-init user-data baked in one hardcoded public-key literal
   (from an unrelated, long-gone machine) as the sole key in
   `testvm0`'s `authorized_keys`, regardless of what identity the
   operator/orphera actually connects with — so pubkey auth could fail
   even with the above two fixed. `kvm_vm_provision.scala` now reads a
   real public key off disk at provision time
   (`ORPHERA_SSH_PUBKEY_PATH` env var, else `~/.ssh/id_ed25519.pub`,
   else `~/.ssh/id_rsa.pub`) instead, throwing loudly if none is found
   rather than silently falling back to the stale key.

### Added — `HealthCheck.Ssh` (SSH-based health check)

A new `wait_for` health check variant that polls a node over plain SSH
(`SshDeployer.checkAlive`) instead of Orphera's own agent RPC. Added
after a real run of `manifests/kvm_vm_provision.scala` showed its
`confirm-vm-reachable` stage timing out every time: that stage used
`HealthCheck.Command`, which goes through `NodeClient` to an Orphera
agent — but a brand-new VM provisioned by that same playbook can't
possibly be running the agent yet, since cloud-init never installs
one. SSH (via the VM's own `ssh_authorized_keys`, set by cloud-init) is
the one thing a stock cloud image guarantees is reachable once boot
finishes, so it's the only honest liveness probe at that point in a
VM's life. Deliberately does not install or start the agent itself —
that stays a separate, explicit `orphera bootstrap` step run by hand
afterward.

Takes its own `host` directly rather than an `on_node:` resolved
through inventory.yaml like every other HealthCheck variant — on
further request, since the whole point is checking a VM nothing has
registered anywhere yet; requiring it to already be in inventory.yaml
first would have defeated that. `onNode` is kept as a display-only
label. A synthetic, never-looked-up `Node(onNode, host)` is built on
the fly in `ClusterPlaybookRunner.waitForHealthy` so the existing
`pollHealthy`/`checkOnce`/`SshDeployer.checkAlive` plumbing — all
written in terms of `Node` — didn't need its own parallel path. YAML:
`ssh_user:` (required to select this variant) + `host:` (required),
optional `ssh_key_path:`/`remote_command:` (default `"true"`).

### Added — `write-file` CLI command

A direct CLI command for the `write_file` task added just before this:
`orphera write-file <remote-path> (--content <string> | --content-file <local-path>) [--owner] [--group] [--mode] [--nodes ...]`.
Same dispatch-path shape as every other direct command (`Command.WriteFile`
in `Cli.scala` -> `Orchestrator.writeFile` -> `NodeClient.copyBytes`, the
same underlying call `copy` and `distribute_file` already use). Audited
like `copy` (mutating) — but the audit trail deliberately records only
whether the content came from `--content` or `--content-file` and the
file path in the latter case, never the literal string itself, since a
written string could easily be a credential.

### Added — `write_file` task (`Task.WriteFile` / YAML `write_file`)

A new base operation: writes a literal string straight to a file on
the agent, with no local source file required on the orchestrator's
own disk first — unlike `copy`, whose `src` has to name a file that
already exists there. Needed because most manifests in `manifests/`
currently reach for a `run_command` shell heredoc
(`cat > file <<EOF ... EOF`) every time they want to push an
already-in-hand string (a rendered config block, a small generated
script) rather than something that belongs in its own template file —
`haproxy.cfg`'s BEGIN/END-marker blocks, `prometheus.yml`, `grafana.ini`'s
appended credentials section, and `/etc/prometheus-mysqld-exporter.cnf`
are all examples of exactly that pattern across
`observability_stack.scala`/`observability_extended.scala`.

No new agent-side capability or proto change was needed — it reuses
the same `CopyFile` RPC / `FileChunk` streaming `copy` already uses
(`NodeClient.copyBytes`, which `Task.DistributeFile` already calls
too), just with the bytes coming from a rendered Scala/YAML string
instead of a node-to-node file fetch or a local path. `content` is
Mustache-rendered first if it contains `{{...}}`, the same treatment
`set_fact`/`debug`/`run_command` tokens already get, so
`{{nodes.tst0.cluster_ip}}`-style cross-node references work here too.

Not yet used by any manifest in this repo — existing heredoc-based
scripts weren't converted over as part of this change, to keep it a
pure addition rather than a mixed add-and-refactor commit.

### Added — `manifests/ceph_observability.scala` and `manifests/ceph_performance_test.scala`

Drafted, not yet run against real infrastructure.

`ceph_observability.scala` wires Ceph's own metrics into the existing
tst6 Prometheus/Grafana stack (`observability_stack.scala` /
`observability_extended.scala`) rather than standing up a second
monitoring stack: enables ceph mgr's built-in `prometheus` module
(`:9283/metrics`, no separate exporter package needed) on tst0, adds it
as a fifth Prometheus scrape job (14 targets total), and points at
Grafana dashboard ID 2842 ("Ceph - Cluster") to import. Flags the mgr
host's metrics-port reachability and single-mgr-no-failover assumptions
as unconfirmed, same as every other new mechanism in this project on
first draft.

`ceph_performance_test.scala` is an Orphera-playbook equivalent of the
existing `cephperf.sh`/`cephadmperf.sh` scripts — same `rados bench`
write/seq/rand workload against a disposable pool, but with real
timeouts, a check that each pass's "Bandwidth (MB/sec):" summary line
actually appeared (not just that the command exited 0), and automatic
pool cleanup so repeated runs start clean. Deliberately RADOS-only for
this first pass — no `rbd bench`/kernel client pass, which would need
host-level `ceph-common` and keyring assumptions this file doesn't make.
Meant to be run alongside `ceph_observability.scala` so the load shows
up as a real spike in Grafana.

### Confirmed — both observability manifests now run clean end-to-end on genuinely fresh VMs

After today's six real-run fixes across `observability_stack.scala` and
`observability_extended.scala` (Grafana's brute-force lockout, two
separate Grafana first-boot races, a wrong health-check address, the
mysqld_exporter config mechanism, and its package's own start-limit
lockout), a full run from genuinely fresh VMs — not `--resume`, not a
VM with leftover state from a prior run — passed every stage in both
files on the first try. Final state: 13 Prometheus targets (6
node_exporter, 3 haproxy, 3 mysqld_exporter, Prometheus itself), all
up, Grafana wired to the Prometheus datasource with no lockout.

Also worth remembering from today, not a code fix: most of the "still
failing after a rebuild" confusion mid-session turned out to be tst6's
`/var/lib/grafana/grafana.db` surviving from a much earlier run despite
repeated "virgin VM" claims — worth checking whatever rebuild process
is in use actually reaches every node's stateful service data, not just
reprovisions the OS.

### Fixed — `manifests/observability_extended.scala`: mysqld_exporter blocked by its own package's auto-start failures

Real run, genuinely fresh package install this time (earlier passing
runs had the package already installed from prior testing, which
skipped this entirely): `systemctl restart` reported success, but
journalctl kept showing the OLD "no user specified in section or
parent" / ".my.cnf" error the config-mechanism fix was supposed to have
already resolved — even though the files this script writes were
confirmed correct (`systemctl show`'s `ExecStart` had the right
`--config.my-cnf` flag).

Root cause: the package's own postinst auto-starts the service with no
config present yet (the same auto-start-on-install gotcha already
documented for nginx/php8.3-fpm/node_exporter/grafana-server elsewhere
in this project), and the binary's immediate exit plus systemd's
`Restart=on-failure` burns through the default 5-failures-per-10s
start-limit-burst in under a second, all before this script even runs.
This script's own `systemctl restart` afterward was then silently
blocked by that still-active rate limit ("Start request repeated too
quickly") and never actually launched the process with the correct
config — confirmed by `systemctl reset-failed` + a fresh restart
working immediately.

Fixed by running `systemctl reset-failed prometheus-mysqld-exporter`
immediately before enabling/restarting, so this script's own restart
is never starting from a rate-limited state it didn't create.

### Fixed — `manifests/observability_stack.scala`: compile error from a backslash line-continuation

The previous fix's `if` condition used a trailing `\` to continue onto a
second line inside a `s"""..."""` stripMargin string. Real compile
error: Scala 3 rejects a `\` immediately before a newline inside a
triple-quoted string as an invalid escape sequence — true even though
triple-quoted literals otherwise ignore backslash escapes entirely (the
established convention elsewhere in this project). Fixed by putting the
whole condition on one line instead of relying on shell line
continuation.

### Fixed — `manifests/observability_stack.scala`: a second Grafana race, uncovered by fixing the first one

Real run on a genuinely fresh `grafana.db`: no lockout this time, but
the one-shot datasource check still failed on its single attempt.
Confirmed via journalctl: `/api/health` can return success before
Grafana's own admin-account bootstrap migration ("Created default
admin") actually finishes — the retried auth check removed in the
lockout fix had been accidentally covering for this underlying race all
along. Fixed by having `provisionDatasourceScript`'s own poll (which
never authenticates, so it's safe to retry) wait for both `/api/health`
AND a "Created default admin" journal line before declaring ready, so
the one real login attempt downstream is no longer a coin flip.

Noted limitation: on a VM whose `grafana.db` survived from an earlier
run instead of a true fresh install, "Created default admin" is already
in journal history from that earlier run, so this check can't
distinguish "stale admin, wrong password" from "fresh admin, right
password". Hit for real mid-session: a "virgin" VM rebuild left tst6's
`/var/lib/grafana/grafana.db` intact from the previous day, so today's
credential fix never got the chance to apply until the file was wiped
by hand. Worth checking that a VM rebuild actually clears stateful
service data directories, not just reprovisions the OS.

### Fixed — `manifests/observability_extended.scala`: mysqld_exporter startup race on tst0

Real run, after the `--config.my-cnf` fix above: tst1/tst2 both passed
cleanly, tst0 alone failed with the same config. `journalctl` showed the
service was genuinely healthy (`Listening on [::]:9104`, scrapers
enabled, no errors) — a timing race, not a real fault: `systemctl
restart` returns once the process starts, but the exporter's own HTTP
listener binds a moment after that, the same class of race already
fixed for php-fpm/nginx and prometheus-node-exporter/grafana-server
elsewhere in this project, just not yet guarded here. Fixed with the
same short bounded poll (10 attempts, 1s apart) rather than a fixed
sleep — mysqld_exporter's scrape is synchronous per-request, so
`mysql_up` appears on the very first request once the listener is
actually up.

### Fixed — `manifests/observability_extended.scala`: mysqld_exporter never reads DATA_SOURCE_NAME on Ubuntu 24.04

Real run, after the haproxy fix above: `prometheus-mysqld-exporter`
reported active, but `/metrics` never showed `mysql_up`. Confirmed via
`journalctl -u prometheus-mysqld-exporter`: Ubuntu 24.04's packaged
exporter (0.15.0) doesn't read `DATA_SOURCE_NAME` at all — the flagged,
unconfirmed assumption in this file's header comment, now confirmed
wrong (`no user specified in section or parent` / `Error parsing host
config file=.my.cnf err="no configuration found"`). Its only
connection-config mechanism is `--config.my-cnf=<path>`, an ini-style
`[client]` file. The `EnvironmentFile`/`ARGS` mechanism itself, also
flagged as an assumption, was confirmed correct via a real
`systemctl cat` — only the variable inside that file was wrong.

Fixed by writing `/etc/prometheus-mysqld-exporter.cnf` (`0640
root:prometheus`, deliberately not under `/etc/prometheus/`, which only
exists on tst6) with a `[client]` section, and setting
`ARGS=--config.my-cnf=/etc/prometheus-mysqld-exporter.cnf` instead.

Also confirmed correct on this same run: haproxy's native Prometheus
exporter module IS compiled into Ubuntu 24.04's packaged haproxy
2.8 — the other flagged assumption in this file, no longer unconfirmed.

### Fixed — `manifests/observability_extended.scala`: haproxy metrics check probed the wrong address

Real run, first stage, all three nodes: `haproxy -c` passed and the
service restarted active, but the health check still failed —
`:8404/metrics didn't return haproxy_* series`. Not a race, a genuine
bug: the frontend is deliberately bound to `{{cluster_ip}}` specifically
(not the wildcard, per this file's own header comment on the colocated-
services bind lesson), but the check itself curled `localhost:8404` —
loopback, a different address than the one haproxy is actually
listening on. Fixed by curling `{{cluster_ip}}:8404` instead, matching
the bind.

### Noted — `--resume` checkpoints don't know their own script changed

Real-run discovery while rolling out the Grafana credential fix below: a
`--resume`'d run skips any task already checkpointed successful, with no
way to tell that the task's own script content changed since that
checkpoint was written. Concretely: `install-grafana`'s
`provisionDatasourceScript` task had already succeeded (and been
checkpointed) using the OLD script, before the `grafana.ini`
`admin_user`/`admin_password` fix below existed — so resuming after
pulling the fix skipped straight past it, and the new credential lines
never actually landed on the real VM. Not a bug in the fix itself, but a
sharp edge in `--resume` worth knowing: after changing a task that's
already checkpointed, either don't use `--resume` (rerun clean on a
genuinely fresh VM) or apply that one task's change by hand before
resuming, same as this project's own manual workaround for it. No code
change proposed for this yet — flagging it here since it's the kind of
gotcha worth not re-discovering blind next time.

### Fixed — `manifests/observability_stack.scala`: Grafana locked itself out of its own admin account on a real fresh-install run

After the earlier Grafana-startup poll fix (see entry further below), a
second real failure surfaced one stage later: `confirm-observability-healthy`
timed out at 60s even though Prometheus and Grafana were both genuinely
healthy.

Root cause, confirmed via real `journalctl -u grafana-server` output: the
health check polled `/api/datasources` with basic auth (`admin`/`admin`)
every 5 seconds as part of the retried script. A single early failure —
whether from the assumed-but-unconfirmed default credential being wrong,
or a startup race on a brand-new `grafana.db` — was enough to trigger
Grafana's own brute-force login protection ("too many consecutive
incorrect login attempts... login for user temporarily blocked"), which
then rejected every subsequent attempt regardless of correctness, for
several minutes — well past the stage's own 60s timeout. The repeated
polling was the amplifier, not a one-off flake.

Fixed two ways:
- `admin_user`/`admin_password` are now set explicitly in `grafana.ini`
  (idempotently, via the same BEGIN/END-marker `sed` pattern
  `observability_extended.scala` uses for haproxy.cfg) before
  grafana-server's first-ever start, replacing the undocumented-default
  assumption with a deterministic value — only effective on a true
  first start, same real Grafana behavior noted inline.
- The authenticated `/api/datasources` check was moved out of the
  retried health-check script entirely, into its own one-shot task that
  runs once after `confirm-observability-healthy`'s `waitFor` already
  passed. It can no longer hammer Grafana's login endpoint into locking
  itself out, and a genuinely wrong credential now surfaces as one clean
  401 instead of a masked, several-minutes-long self-inflicted lockout.
- Unblocking an already-locked real VM needs `grafana-cli
  admin reset-admin-password <password>` (operates on the DB directly,
  bypassing the login-API lockout) — config changes alone don't
  retroactively fix an admin account that already exists.

### Added — `manifests/observability_extended.scala`: haproxy + Galera metrics, closing the gap observability_stack.scala left open

Picks up the two scrape targets `observability_stack.scala`'s own header
comment explicitly scoped out of the first pass. Assumes that file is
already applied and healthy; does not repeat its stages.

- haproxy's own native Prometheus-format stats endpoint
  (`http-request use-service prometheus-exporter`), added via a small,
  idempotently-appended frontend block (BEGIN/END marker comments, `sed`
  to remove any previous block before every append) on tst0/tst1/tst2 —
  appended rather than a full rewrite, since this file doesn't own
  `mariadb_haproxy_keepalived.scala`'s haproxy.cfg and can't risk
  clobbering it. Bound to `{{cluster_ip}}:8404` specifically, not the
  wildcard — the same colocated-services bind lesson
  `mariadb_haproxy_keepalived.scala` already paid for once.
- `prometheus-mysqld-exporter` on tst0/tst1/tst2, one per node, each
  reading its own local mysqld over a unix socket for Galera/wsrep
  metrics — a dedicated, minimally-privileged `exporter`@`localhost`
  MariaDB user (PROCESS + REPLICATION CLIENT + SELECT, mysqld_exporter's
  own recommended grant set), created once on tst0 and replicated to
  tst1/tst2 by Galera, same pattern as `clustercheckUser`.
- `prometheus.yml` on tst6 rewritten with two new scrape jobs (`haproxy`,
  `mysqld`) alongside the existing `node_exporter`/`prometheus` jobs —
  13 targets total once this file is applied.
- Two flagged, unconfirmed assumptions (consistent with this project's
  practice of calling out guesses rather than hiding them): that Ubuntu's
  packaged haproxy 2.8 has the `prometheus-exporter` service compiled in
  (should fail loudly via `haproxy -c` if not), and that the Debian
  `prometheus-mysqld-exporter` package reads its connection string from
  `/etc/default/prometheus-mysqld-exporter`'s `DATA_SOURCE_NAME` (should
  fail loudly via the exporter not starting, or `/metrics` missing
  `mysql_up`, if not).
- **Not yet run.**

### Added — `manifests/observability_stack.scala`: Prometheus + Grafana scraping the whole fleet (tst0-tst6)

Seventh infrastructure exercise, and a genuinely different category from
everything before it: not another clustered service or an app on top of
one, but a cross-cutting exercise reaching across the entire fleet
(tst0-tst5 — six nodes spanning three unrelated earlier exercises) at
once, rather than building one more self-contained thing. New node tst6
(`10.10.5.18`, added to `inventory.yaml`) hosts Prometheus + Grafana,
deliberately not reusing tst5 — losing tst5 would mean losing WordPress
AND the ability to see anything was wrong, at the same time.

- `prometheus-node-exporter` installed on all six existing nodes
  (tst0-tst5) via plain apt — the one exercise so far needing zero
  per-node customization (no IPs, priorities, or peer lists to template
  in; it just exports whatever it finds on that host).
- Prometheus's `scrape_configs` built from the real inventory data (the
  same `{{nodes.<name>.cluster_ip}}` templating every other manifest in
  this project uses), looped across all six targets plus itself.
- **A genuinely new technique for this project**: Grafana has no official
  Ubuntu/Debian package at all, so installing it means adding Grafana's
  own apt repository (GPG key + a `signed-by` sources.list.d entry, the
  current non-deprecated approach, not `apt-key add`) before
  `apt-get install` can find it — written as a `RunCommand` script since
  `Task.Install` has no concept of "add this repo first". Every other
  package in this project so far came from Ubuntu's own repos.
- Grafana is pre-wired with a Prometheus datasource via its own
  provisioning directory (`/etc/grafana/provisioning/datasources/`,
  read only at startup) rather than left for someone to click through in
  the UI.
- Applies this session's now-established lessons proactively rather than
  waiting to hit them again: `systemctl restart`, not just
  `enable --now`, for both `prometheus-node-exporter` and
  `grafana-server` (the auto-start-on-install race from
  `wordpress_site.scala`'s php8.3-fpm bug); and the health check lives in
  its own `confirm-observability-healthy` stage, not tacked onto
  `install-grafana` (the stage-ordering bug from that same file).
- Confirm stage doesn't just check "is Prometheus/Grafana up": it checks
  Prometheus's own `/api/v1/targets` reports every node_exporter target
  healthy (0 down, all up) and Grafana's own `/api/datasources` reports
  the Prometheus datasource actually provisioned — same "prove the real
  thing" reasoning as `test_mariadb_galera.sh`'s replicated-row check.
- Grafana's default `admin`/`admin` login is assumed to still work
  against its API (not just the UI, which forces a password change) on a
  truly fresh install — unconfirmed, flagged the same way
  `mariadb_galera_cluster.scala` flags its own unix-socket-root
  assumption: an easy, loud 401 to spot if wrong, not a silent wrong
  result.
- Scope, deliberately: node-level fleet metrics only for this first pass.
  Not included: haproxy's own native Prometheus-format stats endpoint, or
  a mysqld_exporter for Galera-specific wsrep metrics — both natural
  follow-ups once this base layer is confirmed working.
- **Confirmed working end-to-end** after the fix below: all four stages
  passed on a real run — node_exporter on all six nodes, Prometheus
  scraping all six targets plus itself, Grafana up with the Prometheus
  datasource provisioned, `confirm-observability-healthy` passing in ~10s.

### Fixed — `manifests/observability_stack.scala`: Grafana health check failed on every fresh install

`provisionDatasourceScript`'s health check slept a fixed 3 seconds before a
single `curl -sf http://localhost:3000/api/health` attempt, then gave up.
On the real first run this failed every time, even though Grafana was
never actually broken.

Root cause, confirmed from real diagnostics (`systemctl status`,
`journalctl -xeu grafana-server`, `curl -v`, all pasted by the user): a
fresh `grafana-server` start kicks off a background download-and-install
of its ~13 bundled datasource plugins (elasticsearch, prometheus, mysql,
postgres, zipkin, and more), which took upward of 50 seconds — while
`systemctl is-active` reported the service active almost immediately
(it's listening on :3000 well before it's actually finished starting up).
3 seconds was never going to be enough.

Fixed by replacing the fixed sleep with a genuine poll: up to 30 attempts
at 3s apart (90s total) against `/api/health`, same "retry the real
thing, don't guess a sleep duration" principle `etcd_grow_cluster.scala`'s
`registerScript` and `test_mariadb_galera.sh`'s `poll_for_marker` already
use elsewhere in this project.

### Added — `manifests/test_vip_failover.sh`: chaos/failover drill for mariadb_haproxy_keepalived.scala

Closes a gap flagged (but never built) since that file's own CHANGELOG
entry: every earlier confirmation only ever proved the VIP works while
nothing is broken. This deliberately breaks something and watches the
cluster recover, against whatever's already running on tst0/tst1/tst2
(no teardown/rebuild).

- Stops haproxy (not keepalived) on whichever node currently holds the
  VIP — the realistic failure this setup is actually designed to survive
  via keepalived.conf's own `vrrp_script chk_haproxy` (`pgrep -x haproxy`,
  weight 4), not a simulated full node outage.
- Polls (bounded, not a blind sleep) for the VIP to move to a different
  node, confirms the original holder genuinely released it (catching a
  split-brain double-hold as its own distinct failure), and confirms the
  VIP is still reachable through the new holder — proving clients kept
  working through the handover, not just that an address moved.
- Restarts haproxy on the original node and asserts failback is
  deterministic, not just likely: keepalived.conf sets no `nopreempt`,
  and priorities are fixed (tst0=101 > tst1=100 > tst2=99), so the VIP
  must return to tst0 specifically once every node's haproxy is healthy
  again, whichever node was actually stopped.
- A `trap cleanup EXIT` always restarts haproxy on whatever node this
  script stopped it on, whether the run passes, fails, or is interrupted
  — a chaos test that can leave the cluster broken on exit is worse than
  not running it.
- Connectivity checks run from tst5 when reachable (a genuinely external
  client, matching the configuration this whole exercise serves) rather
  than from one of the three backend nodes, falling back to a backend
  node if tst5 isn't available so this doesn't hard-depend on
  `wordpress_site.scala`.
- **Real bug found and fixed along the way, in two existing test
  scripts, not this new one**: `test_mariadb_galera.sh` and
  `test_ceph_lifecycle.sh` both hardcoded `SSH_USER="ubuntu"`, an
  assumption that was apparently never actually confirmed against real
  infra — this session's own terminal transcripts against
  tst0/tst1/tst2/tst5 consistently showed `localadmin@tst0:~$` prompts.
  Both corrected to `localadmin`; neither script had been run for real
  before now, so this would have been the first thing to fail on an
  actual run of either.
- Not yet run.

### Fixed — `manifests/wordpress_site.scala`: health check rejected a perfectly healthy fresh install

Real run against tst5, after the php8.3-fpm restart fix above: the
database connection was fine and both services were stable, but
`curl http://localhost/` came back `302`, not `200` — `siteHealthScript`
treated that as a failure. The 302 is WordPress's own normal, correct
behavior on a fresh install with no tables yet: `wp-settings.php`
redirects `/` to `/wp-admin/install.php` to run the setup wizard. The
check only ever accepted a bare 200 on `/`, so it rejected a perfectly
healthy fresh install.

- Fixed by following the redirect (`curl -sL`) before judging the final
  page's status and body — a genuine DB-connection failure still won't
  produce a clean 200 after following redirects, so the existing
  "Error establishing a database connection" body check still holds.
- **Confirmed working** — with this fix applied, `wordpress_site.scala`
  ran end-to-end against tst0 (database) and tst5 (WordPress) with no
  further failures. Three real bugs found and fixed in sequence to get
  here (the health-check stage-ordering bug, the php8.3-fpm restart race,
  and this 302 check), each only visible once the previous one was
  actually fixed — same pattern `mariadb_haproxy_keepalived.scala`'s own
  three-bug chain followed earlier this session.

### Fixed — `manifests/wordpress_site.scala`: php8.3-fpm now gets an explicit restart, not just `enable --now`

Real run against tst5: once the health-check stage split (above) was
fixed, the first real re-run instead hit a transient startup race —
nginx logged a burst of "Address already in use" errors and php8.3-fpm
logged "Another FPM instance seems to already listen on
/run/php/php8.3-fpm.sock", both self-resolving within a few seconds, but
not reliably inside confirm-wordpress-healthy's 60s window. Root cause:
a fresh `nginx`/`php8.3-fpm` package install auto-starts both services as
a side effect of their own postinst scripts (the same class of gotcha
`mariadb_galera_cluster.scala`'s header comment already documents for
mariadb-server) — and `systemctl enable --now php8.3-fpm` only starts a
unit if it isn't already active, so it doesn't force a clean restart the
way `systemctl restart` does, leaving php8.3-fpm's final state dependent
on whatever timing the package's own auto-start left it in.

- `startServicesScript` now runs `systemctl restart php8.3-fpm` right
  after `enable --now`, the same explicit-restart pattern already used
  for nginx — both services now go through one guaranteed clean
  stop-then-start regardless of the auto-start race. Confirmed the
  database connection itself was never the problem on this run (`mariadb
  -h 10.10.5.100 ... SELECT 1` from tst5 succeeded throughout) — this was
  purely a tst5-local service-startup timing issue.

### Fixed — `manifests/wordpress_site.scala`: health check must be its own stage, not tacked onto install-wordpress

Real first run against tst5: `install-wordpress`'s health check timed out
after 60s every time, with no task output for that stage printed at all —
because `ClusterPlaybookRunner.runStage` checks a stage's `waitFor` BEFORE
running that stage's own tasks, not after (confirmed by reading the actual
runner, not assumed). The `siteHealthScript` curl check was sharing a stage
with the install/download/config/start tasks that actually bring the site
up, so it was being polled against tst5 before nginx or php8.3-fpm were
even installed.

- Split into a separate `confirm-wordpress-healthy` stage (`waitFor` + the
  "wordpress site confirmed" debug task), run strictly after
  `install-wordpress` completes — same shape
  `mariadb_galera_cluster.scala`'s own `confirm-cluster-healthy` stage
  already uses, which is exactly why this was easy to get wrong here
  without noticing until a real run caught it.

### Added — `manifests/wordpress_teardown.scala`: tears down wordpress_site.scala's database and tst5 install

Two stages, mirroring `wordpress_site.scala`'s own asymmetric shape:
`drop-wordpress-database` (tst0 — `DROP DATABASE`/`DROP USER IF EXISTS`,
replicated to tst1/tst2 by Galera the same way the original `CREATE` was)
and `teardown-tst5` (stops nginx/php8.3-fpm, purges them and the PHP
extensions, autoremoves now-unneeded dependencies, then explicitly removes
`/var/www/wordpress` and the nginx site config/symlink — neither is
package-owned, so purging nginx alone wouldn't reliably clean them up).
Same full-purge convention as `mariadb_galera_teardown.scala` (fast apt
packages, tst5 exists solely for this one exercise), not
`cephadm_teardown.scala`'s leave-the-packages-in-place approach. Not yet
run.

### Added — `manifests/wordpress_site.scala`: single-node WordPress on tst5, database on the existing Galera cluster via the HAProxy VIP — confirmed working (three real bugs found and fixed along the way, see entries above)

Sixth infrastructure exercise, and the first one that's an ordinary app
built on top of already-working infrastructure rather than infrastructure
itself: a single nginx + php8.3-fpm + WordPress node (tst5, new —
`10.10.5.17`, added to `inventory.yaml`, deliberately not one of
tst0/tst1/tst2) using `mariadb_galera_cluster.scala` +
`mariadb_haproxy_keepalived.scala`'s already-built 3-node Galera cluster as
its database, addressed only through the floating IP (`10.10.5.100:3306`,
the write listener, never the round-robin read listener — WordPress uses
one connection for both reads and writes throughout, not just at install
time).

- Two stages: `create-wordpress-database` (tst0 only — creates the
  `wordpress` database and `wordpress_user`@`%` locally via the same
  trusted unix-socket-root assumption `mariadb_galera_cluster.scala`
  itself depends on; Galera's synchronous replication makes this visible
  on tst1/tst2 immediately, no need to repeat it there) and
  `install-wordpress` (tst5 only).
- **Real gap found by reading `ClusterPlaybookRunner.scala`'s actual
  `Task.Copy` handling before using it, not assumed**: the cluster-playbook
  runner discards `Task.Copy`'s `vars` field entirely
  (`case Task.Copy(src, dest, owner, group, mode, _) =>`) — `.mustache`
  template rendering only works in the flat `PlaybookRunner.scala`, not
  `ClusterPlaybookRunner.scala`. Using `Task.Copy` with a `.mustache`
  template for wp-config.php or the nginx site config here would have
  silently shipped the literal `{{placeholders}}` unrendered. Written
  instead as `RunCommand` heredoc scripts with values already
  Scala-interpolated at build time, the same convention every other
  config file in this project already uses.
- `'wordpress_user'@'%'`, not a specific host: WordPress's traffic reaches
  whichever real node HAProxy is routing to as a plain TCP connection from
  that node's own address, not from tst5 directly — the identical reason
  `mariadb_haproxy_keepalived.scala`'s own clustercheck user needed `@'%'`
  rather than `@'localhost'`.
- Applies this session's own masked-failure lesson from
  `mariadb_haproxy_keepalived.scala`'s haproxy bug proactively: `nginx -t`
  is checked before reloading, and both nginx's and php8.3-fpm's actual
  active state are checked after starting, failing loudly rather than
  silently if either isn't running.
- Confirm stage doesn't just check HTTP 200: also greps the response body
  for "Error establishing a database connection", since a DB-connectivity
  failure through the VIP often still renders as a 200 OK page — same
  "prove the real thing, don't trust a status flag alone" reasoning as
  `test_mariadb_galera.sh`'s replicated-row check.
- Written and first delivered with no local Scala compiler available to
  check it against (unlike every other manifest so far this session) — see
  the three "Fixed" entries above for what a real run against tst0/tst5
  actually found: a stage-ordering bug in the health check, a php8.3-fpm
  startup race, and a 302-vs-200 check that rejected a healthy fresh
  install. **Confirmed working end-to-end** once all three were fixed.
- No YAML front-end yet — a natural follow-up now this is confirmed
  working, same order every other manifest this session followed.

### Added — `manifests/mariadb_galera_cluster.yaml`: YAML front-end for `mariadb_galera_cluster.scala`, and a real bug its first run found (fixed in both files)

Same five stages (`install-mariadb`, `write-galera-config`, `bootstrap-tst0`,
`join-others`, `confirm-cluster-healthy`), same scripts, same
`HealthCheck.Quorum`, translated against the real confirmed YAML schema
(`install`, `run_command` with block-scalar `|` command bodies, `wait_for`
with `required`/`poll_interval`/`timeout`, `debug`) rather than assumed —
checked against the actual `ClusterPlaybookYaml.scala`/`TaskYaml.scala`
parser source and cross-referenced against a real manifest already in the
repo (`manifests/ceph-mon-quorum.yaml`). Validated with
`python3 -c "import yaml; yaml.safe_load(...)"` before delivery.

- **One real, honest difference from the Scala DSL, stated in the file's
  own header comment**: the Scala version defines
  `sstPassword`/`clusterName`/`galeraPeers`/`wsrepClusterSizeScript` once as
  `val`s and reuses them across multiple scripts. YAML has no equivalent for
  reusing a text *fragment* embedded inside a larger multi-line block scalar
  (an anchor/alias can only substitute a whole node, not splice into the
  middle of a string) — so the `wsrep_cluster_size` lookup one-liner and the
  SST password are just typed out again everywhere they're needed, with
  nothing stopping the copies drifting apart by hand-editing one and not the
  others.
- **First real run, against tst0/tst1/tst2** — `install-mariadb` and
  `write-galera-config` both completed cleanly (confirmed the per-node
  `{{cluster_ip}}` templating rendered correctly: tst0=10.10.5.12,
  tst1=10.10.5.13, tst2=10.10.5.14, `bind-address` set to each node's own
  IP), then failed at `bootstrap-tst0` with a generic systemd failure and a
  downstream `ERROR 2002 (HY000): Can't connect to local server through
  socket '/run/mysqld/mysqld.sock' (111)` — and, same masking shape as the
  haproxy `systemctl restart` bug above, the script's own
  `echo "Bootstrapped a new Galera cluster on this node"` still printed even
  though `galera_new_cluster` had genuinely failed two lines earlier.
  - **Root cause, from the real `journalctl -xeu mariadb.service` output**:
    `[ERROR] WSREP: It may not be safe to bootstrap the cluster from this
    node. It was not the last one to leave the cluster and may not contain
    all the updates`, with `/var/lib/mysql/grastate.dat` showing
    `safe_to_bootstrap: 0` and `seqno: -1` — Galera's own safety check
    against bootstrapping from a copy of the data it can't prove is
    current, tripped here by leftover state on tst0 from an earlier test
    run that was never cleanly torn down first (not a fresh install: the
    `install-mariadb` stage reported packages "already the newest version"
    rather than newly installing them).
  - **Fixed in both `mariadb_galera_cluster.scala`'s `bootstrapScript` and
    this file's `bootstrap-tst0` task** (identical logic, since the two
    front-ends share the same underlying script): if `grastate.dat` shows
    `safe_to_bootstrap: 0`, rewrite it to `1` before calling
    `galera_new_cluster`, and check `galera_new_cluster`'s own exit code
    directly rather than letting a failure fall through to the unconditional
    `echo`. Documented in both files as a **test-cluster-only shortcut**: a
    real production cluster should instead run `mysqld --wsrep-recover` on
    every node and bootstrap from whichever one reports the highest seqno,
    since forcing the wrong node can silently discard committed data. Safe
    here specifically because this playbook always designates tst0 as the
    sole bootstrap node by design, and `mariadb_galera_teardown.scala`'s job
    is to wipe `/var/lib/mysql` clean between runs anyway — so a stale
    `safe_to_bootstrap: 0` on tst0 only ever means "this node's own leftover
    data from last time," never "some other node has newer data being
    discarded."
  - Not yet re-run against tst0/tst1/tst2 with the fix applied.

### Added — `manifests/mariadb_haproxy_keepalived.scala`: front the Galera cluster with a floating IP, confirmed working against tst0/tst1/tst2 (three real bugs found and fixed along the way)

Fifth infrastructure exercise: fronts `mariadb_galera_cluster.scala`'s
3-node cluster with haproxy + keepalived, colocated on tst0/tst1/tst2 (the
user's own choice when asked, over dedicated LB nodes), giving clients one
stable address (`10.10.5.100`, user-provided) with automatic failover
instead of needing to know which of tst0/tst1/tst2 to talk to. Researched
against a real guide before writing any of this, not assumed:
[computingforgeeks.com's MariaDB Galera + HAProxy + Keepalived guide](https://computingforgeeks.com/mariadb-high-availability-galera-haproxy-keepalived/).

- **Health check**: a small custom HTTP-over-raw-socket script
  (`galera-clustercheck`), exposed on `:9200` via a systemd socket unit
  (`Accept=yes` — one instance per connection, standing in for the
  xinetd-based approach some guides use; xinetd isn't a default Ubuntu
  24.04 dependency, systemd socket units always are). Checks
  `wsrep_local_state = 4` (Synced) specifically, not just `wsrep_ready` —
  a real, necessary distinction from `mariadb_galera_cluster.scala`'s own
  health check: a node can be `wsrep_ready` while still catching up via
  SST/IST, and haproxy routing a write there would be a correctness bug,
  not just a slow query.
- **Two haproxy listeners**, symmetric across all three nodes (same
  `{{nodes.<name>.cluster_ip}}` templating as Galera's own config, no
  `DistributeFile` needed): `:3306` (write) pins all traffic to tst0 with
  tst1/tst2 as `backup` — avoiding Galera's multi-writer
  certification-conflict problem under normal operation while still
  failing over if tst0 goes down; `:3307` (read) round-robins across all
  three, each gated on its own `:9200` Synced check.
- **A real port-binding conflict, fixed in `mariadb_galera_cluster.scala`
  itself rather than worked around here**: haproxy needs to bind `*:3306`
  on each node to serve both that node's own address and the floating VIP
  once it holds it — but that file's `bind-address=0.0.0.0` meant mysqld
  was already claiming every address on `:3306`, including the VIP the
  instant keepalived added it. Narrowed to `{{cluster_ip}}` — see that
  file's own entry above and updated header comment.
- **keepalived**, unlike haproxy's config, is genuinely asymmetric
  (priority/state differ per node — tst0 priority 101/`MASTER`, tst1 100,
  tst2 99, all `BACKUP` except tst0), so it's three separate per-host
  stages rather than one shared stage, same pattern as
  `mariadb_galera_cluster.scala`'s `bootstrap-tst0`/`join-others` split.
  `interface` is detected at runtime (`ip -4 route show default`) rather
  than hardcoded as e.g. `eth0` — guessing an OS device name instead of
  confirming it is exactly the class of bug behind this project's real
  `/dev/sdX` incident (see CHANGELOG history below), no reason to repeat
  it for a NIC name.
- **Honest limitation, stated in the file itself**: the confirm stage's
  `HealthCheck.Quorum(requiredCount = 1)` against "does any node hold the
  VIP" is a reasonable fit for `HealthCheck.Quorum`'s shape but does NOT
  detect a split-brain double-VIP (two nodes both reporting true would
  still pass) — a real anti-split-brain check would need to count VIP
  holders in one pass, which the per-node polling design here doesn't
  support as written.
- Final confirm stage also proves the whole path end-to-end — connects
  through the VIP itself (`mariadb -h 10.10.5.100 ...`, reusing the
  clustercheck user rather than adding a second test credential) from
  tst1, not trusting each piece's own status output in isolation.
- **First real run, and a real bug it caught**: `install-haproxy-keepalived`
  through `write-keepalived-tst2` all completed and reported success — but
  `write-haproxy-config`'s own output, read closely, showed `Job for
  haproxy.service failed because the control process exited with error
  code` on all three nodes, and the script's final `echo` still exited 0
  regardless, so the task reported `success=true` anyway. The
  `confirm-ha-frontend` stage's VIP-holder check still passed (keepalived
  had no problem electing tst0), but the actual connectivity task then
  failed for the real reason: `ERROR 2002 ... Can't connect to server on
  '10.10.5.100'` — nothing was listening, because haproxy wasn't actually
  running anywhere.
  - **Root cause**: the live cluster had been built *before* the
    bind-address fix above went into `mariadb_galera_cluster.scala` —
    mysqld was still bound to `0.0.0.0:3306` from its last real start, so
    haproxy's own `*:3306` bind collided with it. Simply re-running
    `mariadb_galera_cluster.scala` would rewrite `60-galera.cnf`'s
    content but NOT apply it: `bootstrapScript`/`joinScript`'s own
    idempotency check sees an already-healthy `wsrep_cluster_size` and
    skips restarting mariadb — a real, previously unrecognized gap
    between "config file matches what's intended" and "the running
    process has actually picked it up."
  - **Fixed two ways.** `haproxyConfigScript` now checks
    `systemctl is-active` after restarting and `exit 1` if it isn't, so a
    real failure is never silently reported as success again — this was
    the more important fix, since it's what let the first bug hide long
    enough to surface as a confusing downstream connection error instead
    of a clear "haproxy didn't start" at the point it actually happened.
    **`manifests/mariadb_galera_rolling_restart.scala`** (new) applies a
    config change like this one to an already-running cluster safely —
    restarting mariadb one node at a time, waiting for each to rejoin
    (`wsrep_ready=ON`, `wsrep_cluster_size=3`) before moving to the next,
    so the cluster never drops below 2-of-3 quorum mid-restart. Needs to
    be run once against the live tst0/tst1/tst2 cluster before re-running
    `mariadb_haproxy_keepalived.scala`, to actually apply the
    already-shipped bind-address fix.
  - **Second real run, and the real fix — the first diagnosis above was
    wrong.** With the masking bug fixed, the real `journalctl` output came
    back: `cannot bind socket (Address already in use) for [0.0.0.0:3306]`
    — but `ss` confirmed mysqld was already correctly bound to only
    `10.10.5.12:3306` (the bind-address fix HAD applied), not the
    wildcard. So narrowing mysqld's bind, while independently reasonable,
    was never what actually fixes this: on Linux, a wildcard bind
    (`0.0.0.0:PORT`) conflicts with ANY already-bound specific address on
    the same port — the wildcard side has to stop being wildcard, no
    matter how narrowly the other process binds. This is a genuine gap in
    the reference guide this file follows: it runs haproxy/keepalived on
    dedicated LB nodes, never colocated with a Galera backend on the same
    host, so this exact collision never comes up for it — colocating (the
    user's own choice when asked, over dedicated LB nodes) is what
    surfaces it here.
  - **Properly fixed**: `haproxyConfigScript` now binds the VIP address
    specifically (`10.10.5.100:3306`/`:3307`), never a wildcard, with
    `net.ipv4.ip_nonlocal_bind=1` set first (researched, not assumed —
    [cyberciti.biz's explainer](https://www.cyberciti.biz/faq/linux-bind-ip-that-doesnt-exist-with-net-ipv4-ip_nonlocal_bind/))
    so HAProxy can hold that bind on the two backup nodes too, before
    keepalived has ever attached the VIP to their interface — without it,
    they'd instead fail with "Cannot assign requested address." This also
    means clients only ever reach HAProxy via the VIP, which was the
    intended design anyway, rather than incidentally also being reachable
    on each node's own address.
  - **Third real run — the VIP-specific bind fix worked.** `install-haproxy-keepalived`
    through `write-keepalived-tst2` all completed cleanly this time, no
    bind errors anywhere, and `confirm-ha-frontend`'s VIP-holder check
    found tst0 correctly. The connectivity task then hit a *different*
    real failure, one layer further in: `ERROR 1698 (28000): Access
    denied for user 'clustercheck'@'10.10.5.12'` — proof the TCP
    connection genuinely reached a real mysqld through HAProxy (an auth
    rejection, not a timeout or connection-refused), so the bind fix
    itself is confirmed working.
  - **Root cause**: `createClustercheckUserScript` only ever granted
    `'clustercheck'@'localhost'`. MariaDB's `'localhost'` host-match is
    special-cased to genuine unix-socket connections — it never matches a
    TCP connection, even one originating from the same machine. The local
    `:9200` health-check script connects via socket, so `@'localhost'`
    correctly covers that path (which is why haproxy's own httpchk had
    been passing and routing traffic to tst0 in the first place) — but a
    client going through HAProxy arrives at mysqld as a real TCP
    connection, and HAProxy's plain `mode tcp` doesn't preserve the
    original client address for the backend leg, so mysqld saw it as
    coming from tst0's own address, which `'localhost'` doesn't match at
    all.
  - **Fixed** by also granting `'clustercheck'@'%'` under the same
    username — both grants are needed for the two genuinely different
    connection paths (local socket for health checks, proxied TCP for
    everything else), not a redundant belt-and-suspenders pair. Applies
    cleanly on a re-run against the already-partially-created user, since
    `CREATE USER IF NOT EXISTS` just adds the missing `@'%'` grant.
  - **Fourth real run — confirmed working end-to-end.** With the `@'%'`
    grant added, `confirm-ha-frontend` completed clean: tst0 holds the
    VIP, and `mariadb -h 10.10.5.100 -P 3306 ... "SELECT CONCAT('served
    by ', @@hostname)"` run from tst1 came back `served by tst0` —
    proving the full path (client -> VIP -> HAProxy -> Galera backend)
    works, not just each piece's own status output in isolation. Three
    real, independent bugs were found and fixed in sequence to get here
    (a masked restart failure, a wildcard-vs-specific-address bind
    conflict, and a `'localhost'`-only auth grant that TCP connections
    can't match), each only visible once the previous one was actually
    fixed — worth keeping in the record as a genuine example of what
    "not yet run" turning into "confirmed working" actually took, rather
    than compressing it into a single clean success. Not yet exercised:
    an actual failover (killing tst0's haproxy/keepalived and confirming
    the VIP migrates and traffic keeps flowing) — see the regression-test
    idea below, still not built.

### Added — `manifests/test_mariadb_galera.sh`: end-to-end regression test for the MariaDB Galera playbooks

Same shape as `test_ceph_lifecycle.sh`: runs the full lifecycle
(`mariadb_galera_teardown.scala` → `mariadb_galera_cluster.scala`) through
`orphera cluster-playbook`, then verifies the result independently over
SSH rather than trusting the playbook's own `confirm-cluster-healthy`
`HealthCheck` — same "don't let the thing being tested also grade itself"
reasoning.

- Checks `wsrep_cluster_size`/`wsrep_cluster_status`/`wsrep_ready`
  independently on **each** of tst0/tst1/tst2 (not just one node's
  report), the same per-node convention the playbook's own
  `HealthCheck.Quorum` uses, queried directly rather than trusted secondhand.
- Goes one step further than status flags: writes a uniquely-marked row on
  tst0, then polls tst1 and tst2 (bounded retry, not a blind sleep — same
  principle as `etcd_grow_cluster.scala`'s `registerScript`) until that
  exact row shows up, proving actual synchronous replication happened
  rather than three nodes that each merely believe they're in a healthy
  Primary component. Cleans up the test database afterward (best-effort,
  not asserted — `CREATE ... IF NOT EXISTS` makes a leftover from a failed
  run harmless to a later one).
- Same SSH convention as `test_ceph_lifecycle.sh`: connects as the
  `ubuntu` user (root SSH is blocked by cloud-init on these images) and
  runs `mariadb`/`sudo` on the far side — which also makes this the first
  real confirmation of `mariadb_galera_cluster.scala`'s own documented
  `unix_socket`-root-auth assumption, on all three nodes rather than just
  the one node the playbook itself queries.
- **Not yet run** — written and reasoned through, same as the two
  playbooks it exercises, but not yet executed against tst0/tst1/tst2.

### Fixed — `orphera-completion.bash`: `playbook`/`cluster-playbook` path completion now finds `manifests/` without typing it first

Real friction, not theoretical: every playbook in this project lives under
`manifests/`, but completion only ever matched names relative to the
current directory — and couldn't even tab-complete into `manifests/`
itself, since it's a directory rather than a `.yaml`/`.yml`/`.scala` file
and the existing extension filter (`-X`) excluded it too. So
`orphera playbook <TAB>` found nothing until `manifests/` was typed out by
hand first.

- New `_orphera_playbook_path_completions` helper additionally searches
  `manifests/` directly for anything matching the current prefix (skipped
  once the word being completed already names a directory, i.e. contains a
  `/`, since ordinary completion already handles that correctly) — so
  `orphera playbook etcd<TAB>` now finds `manifests/etcd_cluster.scala`
  etc. directly.
- Also now offers `--resume` itself once the current word starts with
  `--`, which this completion never did before (`cluster-playbook a.scala
  b.scala --<TAB>` now suggests it).
- `cluster-playbook`'s multiple-playbook-files support (above) already
  worked with this completion by coincidence — every non-flag position
  fell through to the same path-completion branch regardless of `prev` —
  and still does, now finding `manifests/` for every path in the list, not
  just the first.

### Updated — `manifests/mariadb_galera_teardown.scala`: now also tears down the haproxy/keepalived VIP frontend (not yet run against the combined state)

Originally only covered `mariadb_galera_cluster.scala`; extended once
`mariadb_haproxy_keepalived.scala` (above) existed and had real state on
tst0/tst1/tst2 to clean up — one combined teardown rather than two, since
the HA frontend can't meaningfully outlive the Galera cluster it fronts.
Deliberately different from `cephadm_teardown.scala`, the closest existing
precedent for a package-installed (not raw-binary) thing: cephadm/podman
are heavy and slow to reinstall, so that file leaves the packages in place
and only cleans up cluster state. `mariadb-server`, `haproxy` and
`keepalived` are all normal, fast apt packages, so this file fully purges
all of them (`Task.Remove(purge = true)`) rather than just stopping
services — giving every future build run a genuinely clean slate, instead
of tearing down into a half-cleaned state that would behave differently
from a true first run.

- One stage **per host**, same reasoning as `etcd_teardown.scala`: a
  cluster-playbook run aborts entirely on the first stage that fails, so
  per-host stages mean one broken node only blocks the teardown stages
  that run *after* it.
- Purge removes the packages and their own conffiles — including
  `/etc/haproxy/haproxy.cfg` and `/etc/keepalived/keepalived.conf`, since
  `mariadb_haproxy_keepalived.scala` only ever overwrote the *content* of
  those package-owned conffiles, never created new ones — but not:
  `/etc/mysql/mariadb.conf.d/60-galera.cnf` (never package-owned), `/var/lib/mysql`
  (Ubuntu's postrm only removes it on purge under interactive debconf,
  which this project never uses), or the four files
  `mariadb_haproxy_keepalived.scala` wrote directly and that no package
  owns at all: `/usr/local/bin/galera-clustercheck`, the
  `clustercheck.socket`/`clustercheck@.service` systemd units, and
  `/etc/sysctl.d/99-orphera-haproxy-vip.conf`. All of these are removed
  explicitly rather than trusted to purge's own behavior, plus a
  belt-and-suspenders `ip addr del` for the VIP itself in case
  keepalived's own shutdown didn't get to it in time, and resetting
  `net.ipv4.ip_nonlocal_bind` back to its default (`0`) at runtime, not
  just removing the sysctl file that sets it at boot.
- New `Task.AutoRemove(purge = true)` step cleans up the now-unneeded
  dependencies haproxy/keepalived pulled in (`ipvsadm`, `liblua5.4-0`,
  `libsnmp-base`, `libsnmp40t64`), rather than leaving them behind as
  orphaned packages.
- **Not yet run against the combined haproxy/keepalived + Galera state** —
  the original mariadb-only version of this file was never run either
  (the cluster was torn down manually / not at all before this session's
  HA-frontend work built directly on top of it), so this is genuinely
  untested, not just extended.

### Added — `manifests/mariadb_galera_cluster.scala`: 3-node MariaDB Galera cluster on tst0/tst1/tst2 (not yet run)

Fourth infrastructure exercise, and the one the original Keystone/Galera
side-discussion pointed at — built directly, same reasoning as picking
etcd first: isolate the orchestration questions from OpenStack's own
install-complexity, which has nothing to do with Orphera. Targets
tst0/tst1/tst2, the same three nodes `etcd_cluster.scala` used — reusing
them for a clean before/after was a deliberate choice, per the user's own
answer when asked, not a technical requirement. `manifests/etcd_teardown.scala`
should be run against those three nodes first; nothing in this file checks
for or removes etcd itself.

- A genuinely different bootstrap **shape** from both earlier cluster
  exercises, worth naming explicitly: `etcd_cluster.scala` is symmetric
  config *and* symmetric start (every node's `--initial-cluster` lists the
  same peers, all three start at once). `ceph_mon_quorum.scala` is
  asymmetric config *and* asymmetric start (fsid/monmap generated once on
  tst0, then distributed). This file is symmetric **config** (every node's
  `wsrep_cluster_address` lists the identical three-peer `gcomm://` list,
  rendered via the same `{{nodes.<name>.cluster_ip}}` templating as
  `etcd_cluster.scala` — no `Task.DistributeFile` needed) but asymmetric
  **start order**: exactly one node (tst0) must run `galera_new_cluster`
  (bootstraps a brand-new cluster, ignoring the peer list) strictly before
  the other two do a normal `systemctl start mariadb`, which makes them
  State-Snapshot-Transfer-join from whichever peer is reachable. Enforced
  as separate stages (`bootstrap-tst0` then `join-others`), not tasks
  within one stage, for the same parallel-tasks-within-a-stage reason
  documented in `etcd_member_rejoin.scala`.
- Config written to a new `/etc/mysql/mariadb.conf.d/60-galera.cnf` file
  rather than editing the packaged `50-server.cnf` — loads later via
  `!includedir`, so its `bind-address=0.0.0.0` correctly overrides the
  package default of `127.0.0.1`, which would otherwise block both
  cross-node replication and this playbook's own health-check queries.
- **A real gotcha, reasoned through before ever running this, not found by
  trial and error**: installing `mariadb-server` auto-starts a standalone
  (non-Galera, `wsrep_on=OFF`) instance as a side effect of the package's
  own postinst, before this playbook writes any Galera config at all. A
  naive "is mariadb already active?" idempotency check would mistake that
  for "already bootstrapped." Guarded against by checking
  `wsrep_cluster_size` specifically (empty/zero when wsrep is off) instead
  of service-active state, and by unconditionally `systemctl stop mariadb`
  before writing config and (re)starting either way, on every node.
- Health check, like `etcd_cluster.scala`'s, is per-node rather than
  trusting one node's cluster-wide view: each of the three nodes must
  independently report `wsrep_cluster_size=3`, `wsrep_cluster_status=Primary`
  (this node's own view of quorum, as opposed to a partitioned
  non-Primary component), and `wsrep_ready=ON` (this node's own readiness
  to serve queries — a node mid-SST can already see `cluster_size=3` while
  still catching up, so size alone isn't sufficient).
- **Caught before ever running this, not by trial and error**: an early
  draft of the config-writing script took the node's own name as a Scala
  function parameter, rendered via a nonexistent `{{node_name}}` template
  placeholder. Spawned an Explore subagent against the real DSL/runner
  source to check, prompted directly by having gotten bitten by a similar
  wrong assumption earlier in this project's etcd work — confirmed Orphera
  has no built-in `{{node_name}}`/`{{name}}` template var; `{{cluster_ip}}`
  only works because it's a literal per-node var in `inventory.yaml`. Fixed
  by resolving the node's own name shell-side via `$(hostname -s)`, the
  same convention `ceph_mon_quorum.scala`/`etcd_cluster.scala` already use
  — with the same assumption (hostname matches inventory name) those files
  make.
- **Correction, made while building `mariadb_haproxy_keepalived.scala`
  below:** `bind-address=0.0.0.0` (reasoned at the time as needed for
  "cross-node replication and this playbook's own client connections")
  overstated the requirement — Galera's own replication traffic never
  goes through mysqld's bind-address at all (it uses `wsrep_node_address`
  on separate ports 4567/4568/4444), and this playbook's own health
  queries run locally via unix socket, unaffected by bind-address either
  way. Narrowed to `{{cluster_ip}}` (this node's own static address only)
  once haproxy needed to bind `*:3306` on the same host to serve both
  that address and a floating VIP — two processes can't both bind the
  same address:port, and the wildcard bind was claiming the VIP the
  instant keepalived added it to the interface, ahead of haproxy.
- Root auth: Ubuntu's `mariadb-server` ships root with `unix_socket` auth
  by default, so every `mariadb -N -e "..."` call here (run as the OS root
  user, same as every other privileged command in this project) needs no
  `-u`/`-p`. Flagged as an assumption to confirm on first real run — if
  wrong, it's an easy, loud connection failure, not a silent wrong result.
- SST (State Snapshot Transfer) auth uses a hardcoded `sst_user`/test
  password, created idempotently (`CREATE USER IF NOT EXISTS`) as part of
  the bootstrap step — documented explicitly as a test-only credential,
  not a pattern to reuse anywhere real secrets matter (this project has no
  secrets management at all).
- **Not yet run** — written and reasoned through, including the
  package-auto-start gotcha and the root-auth assumption above, but not
  yet exercised against tst0/tst1/tst2.

### Added — audit log rotation

`.orphera-audit/audit.jsonl` no longer grows forever — closes the gap
flagged in its own doc comment since it was first added. Rotated by
size, classic logrotate-style numbering: `audit.jsonl` is always the
current file; `audit.jsonl.1` is the most recently rotated-out file, up
to `audit.jsonl.5` (both the 5MB-ish threshold and the 5-file retention
are simple fixed constants in `AuditLog.scala`, not configurable —
deliberately, for a small ops tool's audit trail rather than a
production log-shipping pipeline).

- Checked once per `append` call (`AuditLog.rotateIfNeeded`), before
  writing that call's line — a cheap `Files.size` check on the common
  path where no rotation is needed.
- **The real design question this raised**: a `command_start`/
  `command_end` pair is written as two separate `append` calls, one
  command's duration apart — so rotation genuinely can fall between the
  two, splitting one invocation's pair across `audit.jsonl` and
  `audit.jsonl.1`. Rather than trying to prevent that (not really
  possible without knowing a command's duration in advance), `orphera
  audit-log` was changed to read every audit file it finds — current
  plus all rotated ones, oldest to newest (`LogSummary.allAuditFiles`)
  — so correlation by `invocation_id` still works across a rotation
  boundary. Rotation bounds the size of any one file on disk; it was
  never meant to bound the correlation window, and now doesn't
  accidentally do so.
- `audit-log`'s header line now says `(+ N rotated file(s))` when more
  than the current file was read, so it's visible when a report spans a
  rotation.
- Not yet run against a file that's actually grown past the threshold
  (5MB of real audit lines is a lot to generate by hand) — the rotation
  and multi-file-read logic haven't been exercised against a real
  rotation event yet, only reasoned through.

### Added — `cluster-playbook` accepts multiple playbook files in one invocation

`orphera cluster-playbook a.scala b.scala c.scala` now runs each in
order, stopping at the first one that fails — same "don't press on past
a failure" convention as a single playbook's own stages, applied one
level up. Saves typing a separate invocation per file for a fixed
sequence (e.g. `etcd_teardown.scala` then `etcd_cluster.scala`) without
needing a wrapper shell script.

- `Command.RunClusterPlaybook`'s `path: String` is now `paths: List[String]`
  — CLI parsing takes every leading non-flag argument as a path, so
  `--resume` (the only flag) can still only appear once, at the end,
  applied independently to each playbook via its own checkpoint file,
  not to the sequence as a whole.
- Prints a `[N/M] <path>` header before each playbook, but only when more
  than one path is given — a normal single-playbook invocation's output
  is byte-for-byte unchanged.
- Audit log's `path` field for this command now records all the given
  paths, comma-separated, rather than just one.
- Not yet run against real infrastructure — untested, but a low-risk
  change: single-path invocations take the same code path as before
  (`total == 1` skips the new header), so this shouldn't affect anything
  already working.

### Added — `manifests/etcd_teardown.scala`: clean up everything the etcd exercises left behind (not yet run)

Tears down what `etcd_cluster.scala`, `etcd_member_rejoin.scala`, and
`etcd_grow_cluster.scala` installed: stops and disables the `etcd`
service, removes its unit file, wipes `/var/lib/etcd` and `/etc/etcd`,
removes the `etcd`/`etcdctl` binaries, and removes the `etcd` system
user. Much simpler than `cephadm_teardown.scala` — no LVM/device-mapper
state or raw disks involved, just a service, two directories, two
binaries and one user.

- One stage **per host** (`teardown-tst0`, `teardown-tst1`, ...), not one
  shared stage across all five nodes — deliberate, because a
  cluster-playbook run aborts entirely on the first stage that fails
  (confirmed by the real `etcd_grow_cluster.scala` run against tst4's
  unreachable agent). Per-host stages mean one unreachable node only
  blocks whatever teardown stage runs *after* it, not the ones before it.
- `tst4` is deliberately last in the host list for exactly that reason:
  its agent is currently unreachable and it never got past
  `etcd_grow_cluster.scala`'s first install task, so there's nothing on
  it to tear down anyway — every other host's cleanup completes before a
  still-unreachable tst4 is even attempted.
- Every command is written to tolerate partial/missing state (`|| true`,
  `2>/dev/null` throughout) — safe against a fully-built cluster, a
  partially-grown one (tst3's current state: binaries installed, never
  configured or started), or a host that never had etcd at all.
- **Not yet run.**

### Added — `manifests/etcd_cluster.scala`: 3-node etcd cluster, confirmed working against tst0/tst1/tst2

Follow-up to a side discussion on what a Keystone+Galera deployment would
teach about Orphera's orchestration model versus what it's actually worth
in effort: etcd was picked instead as a synthetic test that isolates the
same architectural questions (cross-node config templating, quorum
waiting, an operation scoped to one node rather than all of them) without
OpenStack's packaging/service-catalog overhead — see the reasoning
captured in this file's own header comment.

- Installs etcd from the official static Go binary release
  (`etcd-io/etcd`, pinned to `v3.5.21`) rather than a distro package —
  deliberately, so the exercise's effort goes into orchestration, not
  install-complexity.
- Bootstrap is symmetric, unlike `ceph_mon_quorum.scala`'s hand-rolled
  mon cluster: etcd's `--initial-cluster` just needs every peer's name
  and address, which is knowable upfront from inventory `cluster_ip`
  vars alone, so it's rendered identically on all three nodes via
  `{{nodes.<name>.cluster_ip}}` templating with **zero**
  `Task.DistributeFile` calls — no generate-once-on-one-node-then-push
  step at all. **Confirmed**: ran clean on the first attempt against
  tst0/tst1/tst2, all three nodes reaching `started` with no retries —
  real evidence the existing cross-node templating already covers this
  shape of problem on its own. Says nothing about the asymmetric case
  (Galera-style bootstrap, or etcd's own runtime membership changes),
  which is a different, harder shape not exercised here.
- `confirm-quorum`'s `HealthCheck.Quorum` here checks three independent
  per-node endpoints (`etcdctl endpoint health` against each node's own
  loopback client port, `requiredCount = 3`) rather than one node
  reporting a cluster-wide view like the Ceph examples' mon-quorum
  checks (`requiredCount = 1` against `ceph mon stat`/`mon_status`) —
  first real use of `HealthCheck.Quorum` in that shape.
- Documented in the file itself, not just here: an unquoted heredoc
  (`<<EOF`) silently drops every `\<newline>` it contains (same rule as
  inside a double-quoted string), so the `ExecStart=` line's
  readability-motivated `\` continuations never reach the written
  `etcd.service` — it lands there as one long single line. Confirmed
  harmless in the real run: `enable --now etcd` reported success and
  the quorum check passed, so the collapsed single-line `ExecStart`
  parsed and ran correctly.
- First real run (2026-09-30): all three stages completed with no
  retries needed, `Type=notify` didn't trip a systemd startup timeout,
  and `confirm-quorum` reached 3/3 in ~0s — all three nodes were
  already healthy by the check's first poll. Nothing in this design
  needed correcting; the open questions above (asymmetric bootstrap,
  runtime membership changes) remain the interesting unexercised
  ground for a follow-up.

### Added — `manifests/etcd_member_rejoin.scala`: remove/wipe/rejoin tst2 against a live cluster (not yet run)

Direct follow-up to `etcd_cluster.scala`, targeting the asymmetric
membership-change case that file's own commentary flagged as unexercised.
Assumes the healthy 3-node cluster `etcd_cluster.scala` builds already
exists; removes tst2 from it, wipes its data dir, then rejoins it under a
fresh member identity and confirms quorum is restored to 3/3.

- Exercises etcd's strict two-step membership-change ordering: `etcdctl
  member add` must be run against an *already-healthy existing* member
  (tst0) to register the rejoining node's identity in the cluster's
  membership list **before** the rejoining node (tst2) is allowed to
  start with `--initial-cluster-state existing` — starting it first just
  fails, since as far as the live cluster is concerned that peer doesn't
  exist yet.
- That ordering is expressed as two separate stages
  (`register-new-identity` on tst0, then `rejoin-tst2` on tst2), not two
  tasks in one stage — tasks within a single stage run in **parallel**
  across that stage's nodes (`ClusterPlaybookRunner.runStageTasks`), so
  combining them would race the two steps against each other, which is
  exactly the failure this split exists to avoid. Stages, unlike tasks
  within one stage, run strictly sequentially.
- `remove-member` and `register-new-identity` are both written
  idempotently (grep the current membership list first, act only if
  needed) — same "check first, act only if needed" convention used
  throughout the codebase — so a partially-completed run can be safely
  re-run from the top.
- The rejoin unit file is identical to `etcd_cluster.scala`'s, with
  exactly one change: `--initial-cluster-state existing` instead of
  `new` — `new` is only valid for a member starting cluster formation
  from scratch, and etcd refuses to start with it once other members
  (tst0, tst1) already exist.
- Confirms success the same way `etcd_cluster.scala` does
  (`HealthCheck.Quorum`, `requiredCount = 3`), then prints the roster
  again and prompts comparing tst2's member ID against the "before"
  roster — a removed-and-re-added member gets a fresh ID even though its
  name and address are unchanged, so an unchanged ID would mean this
  wasn't a real rejoin.
- Honest scope limit, stated in the file itself: tst2's peer address is
  still known statically from inventory the whole time, same as
  `etcd_cluster.scala` — so this does **not** exercise a harder gap
  identified alongside it (capturing a task's *output* on one node —
  e.g. a freshly assigned member ID, or a brand-new node's address
  nobody typed into inventory — and feeding it into a task on a
  different node). What this does prove, once run, is the narrower but
  still real "stage B must not start until stage A has truly finished
  on a different node" ordering requirement, plus whether a
  wipe-and-rejoin under a fresh identity actually works end-to-end
  against real infrastructure.
  **Correction, added while building `etcd_grow_cluster.scala` below:**
  the "Orphera has no mechanism for that" line originally here overstated
  the gap — checked against the real source this time rather than
  assumed. `Task.SetFact` writes into a shared, run-scoped store
  (`SetFacts`), and a later stage on any node *can* read another node's
  fact via `{{nodes.<name>.<key>}}`. The real, still-open gap is
  narrower: there's no mechanism to capture a `RunCommand`'s stdout
  (e.g. `member add`'s own printed member ID) into a fact automatically
  — `SetFact`'s value must be a literal or template expression, not
  "whatever the last command printed." Neither this file nor
  `etcd_grow_cluster.scala` exercises that narrower gap, since every
  address either uses comes from inventory, not from anything computed
  at runtime.
- **Not yet run** — written and reasoned through, but not yet exercised
  against tst0/tst1/tst2. Unlike `etcd_cluster.scala`'s entry above,
  nothing here is confirmed by a real pass yet.

### Added — `manifests/etcd_grow_cluster.scala` + `inventory.yaml`: grow the etcd cluster from 3 to 5 nodes with tst3/tst4, confirmed working against tst0-tst4

Third etcd exercise. Adds `tst3` (`10.10.5.15`) and `tst4` (`10.10.5.16`)
to `inventory.yaml` and grows the live cluster built by
`etcd_cluster.scala` to 5 members by registering and starting each one in
turn — a genuinely new member joining, not a rejoin of one that was
already part of the cluster's history like `etcd_member_rejoin.scala`.

- Adds tst3 and tst4 with `cluster_ip` inventory vars only — no
  `osd_disks`/`zap_disks`, since neither has been used for a Ceph
  exercise yet and nothing is guessed at (see the tst0 incident note in
  `inventory.yaml` for why guessing disk paths instead of confirming them
  bit before).
- Grows one member at a time — register tst3, start it, confirm 4/4
  healthy, *then* register tst4, start it, confirm 5/5 — rather than
  adding both together, following etcd's own operational guidance:
  changing membership by more than one node at once risks the cluster
  needing more simultaneous votes than are actually available, even when
  the arithmetic looks fine on paper.
- Same register-then-join two-stage split as `etcd_member_rejoin.scala`,
  applied twice (once per new node): `register-tst3`/`join-tst3`, then
  `register-tst4`/`join-tst4`, each pair on different nodes for the same
  parallel-tasks-within-a-stage reason.
- tst0/tst1/tst2's own unit files are never touched or restarted —
  `--initial-cluster` only governs a node's *own* first bootstrap against
  an empty data dir, so the existing three nodes don't care that the
  cluster's membership grew around them.
- Corrects an overstated claim in `etcd_member_rejoin.scala`'s header
  comment about cross-node output-passing being entirely unsupported —
  see the correction added to that file and to its entry above.
- **Caught in real use, fixed same day**: the first real attempt to run
  this failed at compile time — `manifests/etcd_grow_cluster.scala:94:38
  invalid escape '\<newline>' not one of [\b, \t, \n, \f, \r, \\, \", \',
  \uxxxx]`. Root cause: `joinScript` needs `$`-interpolation
  (`$name`/`$clusterIp`/`$initialCluster`) so it was written as
  `s"""..."""`, but unlike a bare, non-interpolated `"""..."""` (fully
  raw — what `etcd_cluster.scala`'s `configureAndStartScript` relies on
  for its own `\`-continued `ExecStart` line), an *interpolated*
  triple-quoted string still validates escape sequences the same as a
  normal string — a lone `\` before a newline isn't one of the
  recognized escapes, so it fails to compile. Fixed by switching
  `joinScript` to `raw"""..."""`, which keeps `$`-interpolation but skips
  escape validation entirely, same as the plain string. `registerScript`
  and `installEtcdScript` were unaffected — neither contains a literal
  `\`, only `$$`/`${...}`/`$name`-style interpolation, which every
  interpolator (`s`, `raw`) handles identically.
- **Caught in real use, fixed same day (second real attempt)**: with the
  compile error above fixed, the first end-to-end attempt got tst3 joined
  and `confirm-4-healthy` reported 4/4 in ~0s, but `register-tst4` failed
  immediately after with `rpc error: ... etcdserver: unhealthy cluster`.
  Traced properly rather than left as a guess:
  - etcd's `--strict-reconfig-check` (on by default) refuses a membership
    change unless it can confirm enough of the cluster is healthy to
    survive it — per etcd's own runtime-configuration docs, "etcd rejects
    reconfiguration requests if the number of started members will be
    less than a quorum of the reconfigured cluster." The specific
    server-side check producing the "unhealthy cluster" error string is
    `mayAddMember`'s `isConnectedToQuorumAfterAddingNewMemberSince` — it
    checks whether the node handling the request (tst0) currently has a
    *live peer-transport (rafthttp) connection* to a quorum of the
    cluster the change would create, counting the brand-new member as
    unavailable by definition.
  - That's a materially different signal from this file's own
    `HealthCheck.Quorum`, which only asks each node to answer its *own*
    local `etcdctl endpoint health` over loopback — tst3 could answer
    that within milliseconds of starting. Whether tst0 (the leader,
    handling `member add`) had already re-settled its own outbound
    rafthttp connection to tst3 well enough for etcd's internal check to
    count it as "connected" is a separate, slightly slower thing, with no
    CLI-visible signal — neither `member list` nor `endpoint health`
    exposes it.
  - An unmodified second run succeeded outright — the extra real time
    between attempts (re-running the install stage's package checks etc.)
    was, on its own, enough for that gap to close, which is exactly what
    a transport-reconnection race predicts, and rules out a deeper or
    permanent problem.
  - No etcd-published constant for how long this actually takes turned
    up (checked the docs and several real-world GitHub issues hitting
    the same error string).
  - **Revised same day**: the first fix was a blind `sleep 10` task
    between `confirm-4-healthy` and `register-tst4` — a fixed cost paid
    on every run whether or not it was actually needed, and still just a
    guess at the settle time. Replaced with a bounded retry (6 attempts,
    5s apart, 30s max) around the `member add` call itself, inside
    `registerScript`, so it retries the actual operation that's failing
    instead of guessing how long to wait before trying once. This also
    means registering tst3 (nothing to settle, since it's the first
    addition to an already-stable cluster) now costs zero added delay,
    where the blind sleep would have paid the same fixed cost for both
    registrations regardless of need. Still not a *guarantee* — 30s is
    itself an arbitrary ceiling, not a derived value — but it only waits
    as long as the real failure persists, rather than a fixed amount
    either way. A more rigorous fix would poll something that actually
    reflects rafthttp connection state, which `etcdctl` doesn't currently
    expose in scriptable form.
- **Confirmed** (2026-09-30, after the two fixes above): grew tst0/tst1/tst2
  to a full 5-node cluster (tst3, then tst4) end-to-end, `confirm-5-healthy`
  reaching 5/5 in ~0s.

### Fixed — `deploy-agent` now confirms the install actually completed, instead of just that it was launched

Closes a gap the README has flagged since the `version` RPC was added:
`deploy-agent`'s install runs fully detached from the agent's own
process (`systemd-run --no-block`), because the agent's own service
restart otherwise kills the `dpkg -i` it just spawned mid-unpack — so
the RPC call that launches the install can never itself wait for it to
finish. `success = true` on the install's `RESULT` event only ever
meant "the detached install was launched," never "the agent is now
running the new version," and nothing closed that gap until now.

- **`NodeClient.pollForVersion`** (new) — same shape as the existing
  `pollUntilBack` (used by `reboot --wait`): polls `getVersion` every
  5s until it reports the expected version or a timeout elapses,
  tolerating the few seconds of unreachability around the agent's own
  restart rather than treating them as failure.
- **`Orchestrator.deployDeb`** — now pushes and installs, then polls
  every target node via `pollForVersion` (60s default timeout) before
  returning, and returns `Map[String, Boolean]` (per-node confirmed)
  instead of `IO[Unit]`.
- **`Orchestrator.requireOrpheraAgentPackage`** — already ran
  `dpkg-deb -f <path> Package` to verify the `.deb` being pushed is
  actually `orphera-agent`; now also reads `Version` in the same call
  and returns it, so `deployDeb` has an expected version to poll for
  that can never drift from what's actually being installed — it's
  read from the exact file being pushed, not typed in separately
  anywhere.
  **Caught in real use, fixed same day**: the first version of this
  assumed `dpkg-deb -f <path> Package Version` prints two bare,
  unlabeled values like a single-field query does — it doesn't.
  Asking for more than one field switches `dpkg-deb` to labeled
  `Field: value` lines instead, so every real `.deb` was being rejected
  with "its Package field is 'Package: orphera-agent', not
  'orphera-agent'" — a correct package always reported as wrong.
  Fixed by parsing `Field: value` pairs into a map instead of assuming
  bare positional values. Second bug caught right after, from the same
  real run: a missing/typo'd `.deb` path also came back through
  `dpkg-deb exited 2`, which the code treated identically to "file
  exists but isn't a valid .deb" — "could not read its package
  metadata — is this a valid .deb?" for a file that was never there at
  all. Now checked explicitly with `Files.exists` before ever invoking
  `dpkg-deb`, so a bad path says "No such file" instead of implying a
  corrupt one; the remaining `dpkg-deb`-failed case now also echoes
  its actual output rather than just its exit code, for whatever's
  left that isn't a missing file or a wrong package.
- **`Main.scala`**'s `deploy-agent` dispatch no longer goes through
  `withTargets` (which always reports `ExitCode.Success` once its
  action runs, regardless of what that action actually did — fine for
  commands with no real per-node pass/fail signal, wrong for this
  one). It now prints a `N/M node(s) confirmed running the new
  version` summary naming any unconfirmed nodes, and the process exits
  non-zero if any node wasn't confirmed within the timeout.
- Deliberately unchanged: `bootstrap` (SSH-based first-time install, no
  existing agent to poll against — its own success is still only as
  good as the SSH session's exit code) and the agent-side
  `DebInstaller.verifyPackageName` check (a separate, independent
  package-name check — the real trust boundary on that path, per its
  own doc comment — not affected by this).
- README's CLI reference, Versioning section, and Known gaps entry for
  this updated to match (the gap entry struck through rather than
  deleted, to keep the "hit and fixed in practice" context around the
  detached-install design intact).

### Added — command audit trail (`.orphera-audit/audit.jsonl`) and `orphera audit-log` to view it

New `AuditLog.scala`: every mutating CLI invocation (`install`,
`remove`, `autoremove`, `copy`, `network-apply`, `deploy-agent`,
`bootstrap`, `teardown`, `playbook`, `reboot`, `cluster-playbook`,
`run`) now gets a `command_start`/`command_end` pair appended to
`.orphera-audit/audit.jsonl`, correlated by a random `invocation_id`,
recording what ran, against which nodes, when, and whether it
succeeded. Read-only/informational commands (`facts`, `version`,
`uptime`, `log-summary`, `audit-log`, `help`, `fetch`) are
deliberately excluded — this is a trail of changes, not a general
access log.

- `Main.scala`'s `dispatch` wraps only the commands
  `AuditLog.isAuditable` marks true — everything else goes straight to
  `dispatchCommand` unaudited. `args` gets parsed twice on the audited
  path (once to classify, once inside `dispatchCommand` to actually
  run), a deliberate trade to avoid restructuring the existing,
  already-verified command match.
- Own small JSON-Lines writer (`AuditLog.toJson`) rather than reusing
  `RunLog`'s — that one's tuned for one file per playbook run; this is
  one flat, always-growing file across every mutating command,
  including ones with nothing to do with playbooks at all. Deliberately
  a duplicate of `RunLog.toJson`'s encoding rather than a shared
  extraction, to avoid touching that already-tested file for this.
- Best-effort: a failure to write to the audit log never fails the
  command it's auditing (logged as a warning instead).
- Real limitation, worth being upfront about: no per-operator identity,
  only the shared `ORPHERA_TOKEN` — this records WHAT ran, WHEN,
  against WHICH nodes, and its OUTCOME, not reliably WHO ran it beyond
  "someone with the token from this control host." Also unrotated in
  this first version — `audit.jsonl` grows forever.
- **`orphera audit-log [--limit N]`** (new `Command.ShowAuditLog`,
  default `--limit 20`) — renders the trail as a table (time, command,
  nodes, status, duration, and any command-specific detail fields) by
  correlating `command_start`/`command_end` pairs from the file.
  Implemented in `LogSummary.scala` alongside `log-summary` rather
  than a third parallel JSON parser, since `AuditLog.toJson` emits the
  same flat-object grammar `RunLog.toJson` does — `log-summary` covers
  one playbook run's task-level detail, `audit-log` covers the flat
  trail across every mutating command ever run here. An invocation
  with no matching `command_end` (still running, or the process was
  killed before it could record one) is shown as `IN PROGRESS / NO END
  RECORD` rather than silently dropped.
- Bash completion (`orphera-completion.bash`) updated for both new
  verbs — `log-summary` (previously missing from the verb list
  entirely) and `audit-log`. Also fixed, found in the process:
  `deploy-agent` and `bootstrap` completion both still treated the
  `.deb` path as a bare positional argument, completing it right
  after the verb — stale since both commands moved that path behind
  `--file` (auto-discovered when omitted); `--file` was missing from
  both entirely. Both now complete `--file <path.deb>` correctly.

### Added — `manifests/test_observability.sh`: regression test for `RunLog.scala`'s structured event log

Verifies the `.orphera-logs/*.jsonl` output itself, not just the console
lines — the gap left after the logging feature below shipped without a
test of its own.

- Reuses `restartability_test.yaml`'s existing 3-run cycle (no
  `--resume` / no `--resume` / `--resume`) and, on top of the
  console-output assertions `test_restartability.sh` already makes,
  parses each run's own log segment and checks the structured events
  line up with what actually happened: exactly one `run_start`
  (`playbook`, `target_count`) and `run_end` (`success`, numeric
  `duration_ms`) per run; `task_start`/`task_end` with correct
  `success`/`duration_ms`/`error`; `task_skipped`
  (`reason=resume_checkpoint`) on the resumed run, with no
  `task_start` for that task; and that a task never reached after a
  failure (task3, in run 1/2) doesn't appear in the log at all.
- **`manifests/observability_condition_test.scala`** — a small new
  flat-`Playbook` fixture (built against the real `PlaybookDsl`, not a
  guessed YAML `when:` schema), added because `restartability_test.yaml`
  never exercises a `when:`-gated task and so never produces a
  `task_skipped`/`reason=condition_not_met` event. Its second task is
  gated on a fact condition that can never be true
  (`"facts.os_id" === "this-os-id-does-not-exist"`), which proves that
  reason code is emitted correctly, the gated task is never
  `task_start`'d, and — unlike a genuine task failure — execution
  carries on to the next task and the run still succeeds overall.
- Each run's log segment is located by finding the most-recently-modified
  file matching that manifest's log glob and reading from its *last*
  `run_start` to end of file, rather than assuming one file equals one
  run — `RunLog` filenames only have one-second resolution, so two runs
  launched inside the same second land in, and get appended to, the
  same file.
- **Bug caught and fixed while building this**: the first version piped
  each run's assertion output through a bash function
  (`... | apply_verdicts`) to tally pass/fail counts — every stage of a
  bash pipeline runs in its own subshell, so that function's counter
  increments were silently discarded the moment the pipe closed, and
  the script reported far fewer passes than it actually ran (5 instead
  of 25, in the first real run against tst0). Fixed by capturing each
  block's output via command substitution and feeding it to the
  tallying function through a herestring instead, which runs in the
  current shell.

### Added — `manifests/iperf3_test.yaml` / `manifests/iperf3_test.scala`: parallel network throughput test

New example manifests, in both front-ends, for a real non-Ceph use case:
tst1 and tst2 run `iperf3` clients simultaneously against a self-hosted
`iperf3` server on tst0 (star topology — tst0 isn't its own client,
and this isn't full mesh between every pair). Demonstrates staged
node-subset targeting (install on all three, start the server on tst0
only, run clients on tst1+tst2 only) and genuinely parallel task
execution within the client stage.

- A default `iperf3 -s` instance only serves one client connection at a
  time, so tst0 runs one server unit per client, each on its own port,
  rather than one shared server the two clients would otherwise queue
  behind.
- Per-node port selection is done with a shell `case` on the node's own
  hostname inside the task command — neither DSL front-end supports
  per-node task parameterization within a single stage/node-list, so
  the differentiation has to live in the command itself.

### Fixed — starting a long-lived daemon from a `RunCommand` task with `nohup ... &` hangs until timeout, then gets SIGTERM-killed

Found while building the iperf3 test above: starting the `iperf3`
server with `nohup iperf3 -s ... &` inside a `RunCommand` task
consistently failed with `exit=143` (SIGTERM) and no output from the
script at all — not a task-specific bug, a general hazard of
backgrounding a never-exiting process from inside an orchestration
task. `RunCommand` waits for the command's process tree/output to
fully close before considering the task done; a `nohup ... &` daemon
that's meant to run forever never lets that happen, so eventually the
task's own timeout fires and kills the whole thing, server included.

- Fixed by using `systemd-run --unit=<name> --collect -- <command>`
  instead: it hands the process off to systemd immediately and
  returns, so the task genuinely finishes right away and the daemon's
  lifecycle is no longer tied to the task's own process tracking.
  General pattern, not specific to iperf3 — worth reaching for
  `systemd-run` (or an installed systemd unit) any time a playbook
  needs to start something that's meant to keep running after the task
  that started it has finished.

### Changed — OSD disk selection moved into the shared inventory, out of two independently-hardcoded manifests

Direct follow-up to the by-id fix below: the first pass at that fix put
a hardcoded `Map[String, List[String]]` of by-id paths in
`cephadm_teardown.scala` AND a separately hardcoded copy in
`cephadm_add_osds.scala` — two independently-maintained lists, which is
exactly the shape of bug that caused the original `/dev/sdX` incident
(two things that need to agree, silently drifting apart). One of the
two by-id entries for tst0 was in fact wrong in the first pass, in only
one of the two files.

- Per-host disk paths now live in `manifests/inventory.yaml`, using
  Orphera's existing `Node.vars` mechanism (already used for
  `cluster_ip`, `ceph_role`, etc.) — two new comma-separated vars,
  `osd_disks` (what `cephadm_add_osds.scala` turns into OSDs) and
  `zap_disks` (the full set `cephadm_teardown.scala` wipes, deliberately
  broader than `osd_disks` for the same "broad zap" reasoning as
  before).
- Added `Inventory.csvVar(nodeName, key)` — reads a comma-separated
  list-valued var off a single node. Kept generic (not disk-specific)
  since `Node.vars` is otherwise String-valued only and any future var
  could reasonably want to be a list. Also added `Inventory.varsFor`,
  a single node's own vars (existing `groupVarsFor` only covered group
  vars).
- Both `cephadm_teardown.scala` and `cephadm_add_osds.scala` now read
  device lists via `Inventory.csvVar(host, ...)` instead of a literal
  `Map`, so there is exactly one place per host's disks are declared.
- `test_ceph_lifecycle.sh`'s `EXPECTED_OSD_COUNT` — already fixed once
  today to stop being a hand-maintained constant, by grepping by-id
  string literals out of `cephadm_add_osds.scala` — broke again the
  moment device selection moved into `inventory.yaml`'s comma-joined
  vars (a line-count grep can't see multiple devices on one YAML line).
  Replaced that static analysis entirely: it now reads the real number
  out of `cephadm_add_osds.scala`'s own run output (its confirm-osds
  stage's "All N specified OSD device(s) are up and in." message, which
  is `osdDevices.values.map(_.size).sum` computed live), rather than
  restating the config from any file a second time.

### Fixed — `test_ceph_lifecycle.sh`'s `EXPECTED_OSD_COUNT` was a stale hand-maintained constant

Surfaced immediately after the by-id device-identification fix below:
with disk identification actually correct, `cephadm_add_osds.scala`
created all 4 of its intended OSDs (2 on tst0 + 1 each on tst1/tst2) for
what may be the first time, and the test script failed 3 assertions —
not a regression, but its own `EXPECTED_OSD_COUNT=3` constant having
been wrong all along (masked by the disk-identification bug silently
capping tst0 at 1 successful OSD in every prior run, which made "3"
look correct by accident).

- `EXPECTED_OSD_COUNT` is no longer a hand-maintained constant. It's
  derived at test-run time by counting `/dev/disk/by-id/` entries
  directly in `cephadm_add_osds.scala`, so there's one source of truth
  and this can't silently drift out of sync with the manifest again.

### Fixed — `cephadm_add_osds.scala`/`cephadm_teardown.scala` identified disks by unstable `/dev/sdX` letters

Live incident on tst0 (2026-09-28), traced back from a `ceph orch daemon
add osd tst0:/dev/sdb` failure ("Device /dev/sdb has partitions"):
`/dev/sdX` letters are assigned by kernel enumeration order at boot and
are **not** guaranteed stable across a reboot. A reboot moved tst0's OS
disk onto `/dev/sdb` — the exact device `osdDevices`/`devicesToZap` had
hardcoded as a spare OSD disk — so `cephadm_add_osds.scala` was
attempting to add the running root filesystem's own disk as an OSD.
`ceph-volume`'s "has partitions" refusal is what actually prevented
damage here; it was luck that the disk was rejected before anything
destructive ran against it, not a property either playbook was designed
to guarantee. `cephadm_teardown.scala`'s zap script ran against the same
disk on every teardown for the same reason — harmless only because a
mounted filesystem generally refuses `wipefs`/`dd` without `-f`.

- Both manifests now identify disks by their `/dev/disk/by-id/...` path
  (tied to the underlying QEMU drive's SCSI address, fixed at
  VM-definition time) instead of `/dev/sdX`. This is also Ceph's own
  recommended practice for DriveGroup device specs, for the same reason.
  Per-host by-id mappings were confirmed via `lsblk` + `ls
  /dev/disk/by-id/` against all three hosts post-incident — note the
  mapping is **not** the same across hosts (each host's OS disk happens
  to sit at a different SCSI address).
- `cephadm_teardown.scala`'s zap script also gained a mounted-device
  guard (`lsblk -rno MOUNTPOINT`) that refuses to touch a device if it
  or any of its partitions is currently mounted, independent of whether
  the by-id device list is correct — defense in depth against this same
  class of bug recurring, rather than relying solely on getting the
  device identification right.
- **Correction, same day**: the first version of this fix mistranscribed
  tst0's own by-id mapping (swapped which SCSI slot was the OS disk vs.
  a data disk), so `tst0`'s entries pointed at the OS disk again under
  its by-id path instead of `/dev/sdb`. `ceph-volume` rejected it the
  same way for the same reason, and the mounted-device guard above is
  what should have kept the intervening teardown run from touching it.
  Corrected `tst0`'s two data-disk entries to the right SCSI slots.
  tst1/tst2's mappings were verified correct throughout.

### Fixed — `cephadm_teardown.scala` leaving a stale GPT backup header, resurfacing after a host reboot

Found via a real `cephadm-add-osds` run failing with `Device /dev/sdb
has partitions` on a host that had been torn down and — as far as any
command run at the time could tell — cleanly zapped.

- `zapDevicesScript`'s device wipe zeroed only the first 10MB of each
  disk. GPT keeps a second, backup partition table at the *end* of the
  disk by design, specifically so it survives damage to the front —
  zeroing just the front removes the primary header (so nothing sees
  partitions right after teardown) but leaves the backup header
  intact. The next full rescan of the disk from scratch — a host
  reboot, in particular — finds that backup GPT table and reconstructs
  `/dev/sdb1` etc., so a later `add osd` run fails even though nothing
  touched the disk in between the teardown and the failure.
- Fixed by running `sgdisk --zap-all` first (destroys both the primary
  and backup GPT structures, plus any MBR), and by additionally
  zeroing the last 10MB of the disk, not just the first. `wipefs`/`dd`
  (front)/`partprobe` stay as belt-and-suspenders for anything
  `sgdisk` doesn't recognize.

### Added — structured, machine-parseable event logging (`RunLog.scala`)

The other half of the gap flagged alongside restartability: output has
only ever been human-readable console lines
(`[tst2] install cephadm prerequisites: ...`), with nothing a script or
dashboard could parse without screen-scraping.

- Both `PlaybookRunner` and `ClusterPlaybookRunner` now write one JSON
  Lines file per run — `.orphera-logs/<kind>-<playbook-name>-<yyyyMMdd-HHmmss>.jsonl`
  — alongside (not instead of) the existing console output. Nothing
  about current behavior changes; this is purely additive.
- **Task/stage lifecycle only, deliberately** — `run_start`/`run_end`,
  `stage_start`/`stage_end` (cluster-playbook only), `task_start`,
  `task_end` (with `success`, `duration_ms`, and `error` on failure),
  and `task_skipped` (with `reason`: `condition_not_met` or
  `resume_checkpoint`). Not every streamed `PROGRESS`/`OUTPUT` line —
  that would make log files large for little benefit, since the
  console output (and, for Ceph specifically, `ceph -s` itself) already
  covers "what did this command print."
- **No new dependency**, same reasoning as `Checkpoint.scala`: this
  project's `orchestrator` module doesn't have `circe-parser`
  available, and a flat, dozen-or-so-key event object doesn't need a
  general JSON library. `RunLog.toJson` is a deliberately minimal,
  non-general encoder (flat objects, String/Boolean/Int/Long/Double/
  Option values only) — sufficient for every event this file emits.
- Always-on, no flag — it only ever appends a separate file and never
  touches stdout, so there was nothing to gate behind an opt-in.

### Added — `--resume`: checkpoint-based restart for `playbook`/`cluster-playbook`

Addresses a real, previously-open gap: a staged run (e.g.
`cephadm_add_osds.scala`'s `apply-osd-spec`, adding OSDs across 5
separate `host:device` pairs) that succeeds on some and fails on
another had no safe way to continue — re-running the whole playbook
replays the already-succeeded `ceph orch daemon add osd` commands,
which are not idempotent (the device already carries an OSD's LVM
signature by then, producing the same "device has a signature" class
of error this project already hit and fixed once in
`cephadm_teardown.scala`, for an unrelated reason).

- **`Checkpoint.scala`** — per-(node, task-name) completion tracking,
  shared by both `PlaybookRunner` and `ClusterPlaybookRunner`. State is
  a local JSON file on the control host (`.orphera-state/<kind>-<name>.json`,
  gitignored — add it to `.gitignore` if not already there), written
  atomically (temp file + `ATOMIC_MOVE`, matching `CopyFile`'s existing
  convention) and flushed after every single task completion, not
  batched, since a crash mid-run leaving an accurate checkpoint is the
  entire point.
- **Opt-in, not automatic.** An ordinary run (no `--resume`) always
  starts this playbook's checkpoint state fresh and immediately
  overwrites any existing file for that name — behavior for every
  existing invocation is unchanged. Passing `--resume` loads the
  previous run's recorded completions first and skips any (node, task)
  already marked done, printing `skipped (already completed in a
  previous run — resuming)` in place of running it. Every run — resumed
  or not — still records completions as it goes, so a *subsequent*
  `--resume` always has accurate state to work from.
- **`orphera playbook <file.yaml> --resume`** /
  **`orphera cluster-playbook <file.yaml> --resume`** — wired through
  `Cli.scala`/`Main.scala` for the YAML and registered-DSL-name paths.
- **The `.scala`-script path needed a different mechanism.** The actual
  motivating case (`cephadm_add_osds.scala`) runs via
  `runScalaPlaybookScript`, a separate `java` subprocess running an
  `OrpheraPlaybook`/`OrpheraClusterPlaybook` object — both
  `IOApp.Simple`, whose `run: IO[Unit]` has no access to process args at
  all. Rather than changing that trait's shape (which would ripple into
  `scripting/Main.scala`'s arg-forwarding, not touched here), `--resume`
  is passed to that subprocess as an `ORPHERA_RESUME=true` environment
  variable instead, which both traits read directly. Same checkpoint
  mechanism underneath either way.
- **Known limitation, accepted for a first version:** a task is
  identified only by `(node name, task name)` — renaming, reordering,
  or duplicating a task name between runs will confuse resumption. Same
  fragility as Ansible's `--start-at-task`; a content-hash-based task
  identity was considered and deferred as more machinery than this
  first version needs.
- **Also deliberately deferred:** state lives on the control host, not
  the target agent — resume only works from the same host/working
  directory that produced the checkpoint file. Revisit with an
  agent-side RPC if that portability becomes a real requirement.
- **`Checkpoint.scala` rewritten to drop a circe dependency that
  doesn't exist here.** The first version used `io.circe.parser.decode`
  to read the checkpoint file back, which failed to compile
  (`value parser is not a member of io.circe`) — `circe-parser` isn't
  actually a dependency of the `orchestrator` module (only whatever
  `circe-yaml` pulls in for `PlaybookYaml.scala`). Rather than guess at
  another circe API or add a new dependency blind, the format was
  dropped to plain tab-separated text (`<node>\t<task name>` per line)
  — zero library dependency beyond `java.nio.file`, appropriate for
  what is genuinely a small set of `(node, task)` pairs.
- **Verified end-to-end against real hosts, not just compiled.** Two
  new regression tests, both built the same way as this cycle's other
  test scripts: force a genuine partial failure deterministically (a
  task that fails until a marker file exists on the target), then prove
  three things — the checkpoint file records exactly the tasks that
  actually succeeded; a second run *without* `--resume` re-executes
  everything (default behavior provably unchanged); a run *with*
  `--resume` skips the already-completed task and actually executes the
  rest through to success.
  - `manifests/test_restartability.sh` (+ `restartability_test.yaml`)
    — the flat-`playbook`/YAML path, `--resume` as a direct CLI flag.
    Run against real hosts: **8/8 assertions passed.**
  - `manifests/test_restartability_cluster.sh` (+
    `restartability_cluster_test.scala`) — the staged
    `cluster-playbook`/`.scala`-script path, exercising `ORPHERA_RESUME`
    via the actual subprocess mechanism rather than trusting that the
    flat-playbook test's pass implies the cluster path also works. This
    is the path `cephadm_add_osds.scala` (the original motivating case)
    actually uses.

### Fixed — `orphera playbook`/`orphera cluster-playbook` always exiting 0, even on a genuine failure

Root cause, in both `PlaybookRunner.run` and `ClusterPlaybookRunner.run`:
a failed task, or a stage that failed/never became healthy, was only
ever **printed** (`"... FAILED — ..."` / `"... aborting remaining
stages."`) and then the enclosing `IO` completed normally as
`IO[Unit]` — nothing raised, nothing signaled failure upward. `Main.scala`'s
dispatch for both commands compounded this by hardcoding
`>> IO.pure(ExitCode.Success)` after calling `run(...)`, so the process
exit code was unconditionally 0 regardless of what actually happened.
This is exactly the behavior `test_ceph_lifecycle.sh`'s `run_playbook`
helper had to work around by grepping output for `"aborting remaining
stages"` instead of trusting `$?` — that workaround is no longer
strictly necessary, though it's harmless to leave in place.

Fixed by changing both runners' signatures from `IO[Unit]` to
`IO[Boolean]` (did everything succeed), threading that signal up
through every branch that previously only printed on failure
(`PlaybookRunner.runTasks`'s `Left(err)` case; `PlaybookRunner.run`'s
`parTraverse_` → `parTraverse` + `.forall(identity)`, since
`parTraverse_` discards per-node results entirely;
`ClusterPlaybookRunner.runStages`'s both branches), and updating
`Main.scala`'s two call sites to map that boolean to a real
`ExitCode.Success`/`ExitCode.Error` instead of hardcoding success.

Missed on the first pass and caught by the compiler on the next build:
**`OrpheraPlaybook`/`OrpheraClusterPlaybook`** — the traits that let a
DSL playbook run as its own standalone `IOApp.Simple` (the
`orphera playbook`/`cluster-playbook somefile.scala` path, via
`runScalaPlaybookScript`'s separate `java` process + `waitFor()`) also
call `PlaybookRunner.run`/`ClusterPlaybookRunner.run` directly and
require `IO[Unit]`, not `IO[Boolean]` — `sbt compile` failed with two
`Found: IO[Boolean] / Required: IO[Unit]` errors at
`OrpheraClusterPlaybook.scala:18` and `OrpheraPlaybook.scala:12` once
the runner signatures above changed. Since `IOApp.Simple` only exits
the process nonzero when its `IO` actually raises, both traits now
`flatMap` the runner's boolean and `IO.raiseError` on `false` rather
than trying to return it directly — this is also what makes the
standalone-script path's exit code correct, not just the ordinary
`Main.scala` dispatch path.

**Regression test added:** `manifests/test_exit_code_regression.sh`,
asserting `$?` directly (not grepping output, unlike
`test_ceph_lifecycle.sh`'s existing workaround for this exact bug) —
a deliberately-failing task/stage and a deliberately-succeeding control
for both the flat-playbook and staged-cluster-playbook paths
(`exit_code_{fail,pass}.yaml`, `cluster_exit_code_{fail,pass}.yaml`),
so the test can't pass by coincidence.

### Fixed — `cephadm_teardown.scala` leaving orphaned LVM/device-mapper state across repeated runs

Found via repeated end-to-end runs of `test_ceph_lifecycle.sh` against
the same VMs, not in theory. Three separate, causally-confirmed bugs,
each masking the next until the previous one was fixed:

1. **Fsid auto-inference broke on a host carrying more than one prior
   cluster's state.** The original teardown only picked
   `cephadm ls`'s first-listed fsid (`ls[0]["fsid"]`) and called
   `cephadm rm-cluster` for just that one, leaving any other
   `/var/lib/ceph/<fsid>` directory in place. A later `cephadm
   bootstrap`/`cephadm shell` on that host then failed outright with
   `Cannot infer an fsid, one must be specified`, since cephadm refuses
   to guess when more than one candidate directory exists. Fixed by
   enumerating **every** fsid `cephadm ls` reports and calling
   `rm-cluster --fsid <fsid> --force` for each, followed by an
   unconditional `rm -rf /var/lib/ceph/* /etc/ceph/* /var/log/ceph/*
   /var/run/ceph/*` sweep so no orphaned fsid directory (e.g. from a
   crashed/partial earlier run with nothing left to report it) can
   survive to confuse the next inference.
2. **A daemon can still be running, and holding a device open, while
   `cephadm ls` reports zero daemons for that host.** Confirmed
   directly: `apply-osd-spec` failed on a host that `cephadm ls` (and
   therefore the teardown's own rm-cluster loop) had just reported as
   having no daemons at all, with the exact same "device has a
   signature" / "Refusing to zap the mapper device" error a live OSD
   produces. Most likely cause: an earlier cleanup's directory sweep
   (bug 1's fix, or an even earlier ad hoc one) deleted a daemon's
   `/var/lib/ceph/<fsid>/<daemon>` metadata without stopping its
   container first, orphaning a still-running podman container that
   `cephadm ls` can no longer enumerate (it reads that metadata to know
   what exists) — permanently, since every future teardown's own
   metadata-based view has the same blind spot. Fixed by no longer
   relying on `cephadm ls`/`rm-cluster` as the only way containers get
   stopped: teardown now runs `podman stop -a; podman rm -fa`
   unconditionally, first, on every host — safe here since these are
   single-purpose Ceph test nodes with no other podman workload to
   protect.
3. **A device-mapper LV can outlive the LVM metadata that created it.**
   Even after fix 2, a *different* host still failed the same way on
   one specific disk, with the zap log showing the other disk's VG/LV
   being genuinely removed but silence for this one — meaning `pvs -o
   vg_name <dev>` found no VG to report, so the existing zap loop's
   `for vg in $(pvs ...)` simply skipped that device, while the kernel
   still had an active `/dev/mapper/ceph--<uuid>-osd--block--<uuid>`
   entry for it. Root cause: once a device's on-disk LVM signature has
   been wiped (by a prior, incomplete zap), `pvs`/`vgs` can no longer
   see the VG/LV, but device-mapper's own table entry is independent of
   that on-disk metadata and persists until explicitly torn down with
   `dmsetup remove` — no process needs to hold it open. Fixed with a
   host-wide `dmsetup ls | grep '^ceph-' | xargs -n1 dmsetup remove -f`
   sweep, run unconditionally ahead of and independent of the
   `pvs`-based per-device loop, since dm names aren't tied to a
   specific `/dev/sdX` path the way the existing loop is keyed.

### Ceph — manual mon/mgr/OSD bootstrap, hardening, and a second cephadm-based path

Built and debugged against real KVM VMs (`tst0`/`tst1`/`tst4`), not just
in theory. Two complete, working deployment paths now exist for
bringing up a Ceph cluster via Orphera:

**Manual path** (`manifests/ceph-*.yaml`) — `ceph-mon --mkfs`-based,
full control over every step: `ceph-mon-keyring.yaml` (mon secret,
generate-once/distribute-many), `ceph-mon-quorum.yaml` (fsid/ceph.conf/
monmap generation from live `cluster_ip` facts, `--mkfs`, systemd
start, quorum-of-N health gate), `ceph-admin-keyring.yaml`
(`client.admin` bootstrapped via an authenticated `mon.` connection —
`ceph auth import` over the mon admin socket does **not** work for
this, it must go through a real client auth path or the mon's own
local keyring), `ceph-mgr.yaml`, `ceph-health-fixes.yaml`
(clears `insecure global_id reclaim`/enables msgr2), `ceph-osd.yaml`
(bootstrap-osd keyring extraction — **not** `get-or-create`, since
`--mkfs` already auto-seeds standard bootstrap identities like
`client.bootstrap-osd`/`bootstrap-mds`/`bootstrap-rgw` and re-creating
one with different caps fails with `EINVAL`), and `ceph-teardown.yaml`
(full reset — deliberately leaves `/etc/ceph` itself in place, only
clears contents, since package reinstalls don't reliably recreate a
deleted directory). A `ceph-perf-test.yaml` benchmark playbook (`rados
bench` write/seq/rand across all mons concurrently) rounds out the set.
Every manual-path playbook exists in both YAML and Scala DSL
(`ceph_*.scala`) form, compiling to identical `ClusterPlaybook` values.

**cephadm path** (`manifests/cephadm_*.yaml`) — Ceph's own official
containerized orchestrator, as a genuinely separate deployment model
rather than a variant of the manual one; the two are not meant to be
run against the same hosts interchangeably. `cephadm_install.yaml`,
`cephadm_bootstrap.yaml` (mon **and** mgr both come up from one
`cephadm bootstrap` call — no separate mgr step needed, unlike the
manual path), `cephadm_add_mons.yaml` (SSH-key-based host registration
+ `ceph orch apply mon`, quorum confirmed via `ceph mon stat` rather
than per-node `mon_status`), `cephadm_add_osds.yaml` (supports optional
per-node `osd_devices` inventory/group vars — explicit
`ceph orch daemon add osd <host>:<dev1>,<dev2>` where set, falling
back to `ceph orch apply osd --all-available-devices` for any node
that doesn't specify), `cephadm_teardown.yaml`.

**Genuine deployment-blocker fixes hit along the way, not
theoretical:**
- `download.ceph.com` does not reliably publish a build for every
  Ubuntu codename (confirmed: no `noble` build under `debian-reef`) —
  switched to Ubuntu's own archive, which already carries a current,
  security-patched Ceph (`19.2.3`), pinned via `Task.Install`'s new
  `version` field (`pkg=version` apt pinning) and a `ceph_version`
  group var, rather than adding a third-party repo at all.
- `curl --remote-name` combined with `-o <path>` is contradictory and
  fails silently under `-fsSL` (no output, no error) — this class of
  silent-curl-failure is worth remembering generally, not just for
  cephadm.
- `cephadm.py` fetched as a raw single file (pre-`squid` style) fails
  with `ModuleNotFoundError: No module named 'cephadmlib'` on `squid`
  — the tool is packaged, not a standalone script, on current
  releases; install the distro `cephadm` package instead of
  hand-fetching the script from GitHub.
- `cephadm version` requires inspecting an actual Ceph container image
  and reports `UNKNOWN`/exits 1 before anything's been pulled — not a
  broken install; `cephadm --help` is the correct binary-readiness
  check instead.
- `cephadm bootstrap`'s dashboard-password flag differs by packaged
  version — this build has no noninteractive-autogenerate option and
  requires `--initial-dashboard-password` set explicitly (plus
  `--dashboard-password-noupdate` to skip the forced-change prompt);
  check `cephadm bootstrap --help` on the actual installed build
  rather than assuming flag availability.
- `ceph orch host add` on an additional host requires that host to
  independently pass cephadm's own `check-host` — including having a
  container runtime (`podman`) installed **on that host**, not just
  the bootstrap host. Missed once (`podman` only in
  `cephadm_install.yaml`'s prerequisites, not
  `cephadm_add_mons.yaml`'s) and produced a late, host-specific
  failure well into the sequence.

### Fixed — the real cause of the intermittent "binary not found immediately after install" failures

A long investigation (dpkg-lock timing, `PATH`, stray manifest
debugging leftovers, suspected concurrent invocations, virtualized
disk I/O/page-cache settling) before finding the two actual,
causally-confirmed bugs — neither of which was a timing race at all:

1. **The gRPC stream closed before the real install had finished.**
   `AgentServiceImpl`'s `install` RPC streams events with
   `takeThrough(_.kind != Event.Kind.RESULT)` — the stream ends the
   instant a `RESULT` event is queued. `AptInstaller.install`'s
   optional `apt-get update` sub-step (run when `updateCache: true`)
   was implemented using the same shared `run()` helper as every other
   command, which unconditionally emits a terminal `RESULT` event at
   the end of *any* process it runs. So when `updateCache: true`, that
   `RESULT` closed the stream right after `apt-get update` finished —
   the orchestrator saw `success=true` and moved on to the next task,
   while the real `apt-get install` (chained afterwards with `>>` on
   the same fiber) was still running invisibly in the background.
   Fixed by adding `runNoResult` — identical process-execution logic to
   `run`, but it never emits a `RESULT` event (raising instead on a
   non-zero exit) — and using it for the `update` sub-step, so only the
   install itself, via the (also new) `runInstallWithPostCheck`, is
   allowed to close the stream.
2. **The post-install binary-readiness probe false-failed on binaries
   that don't support `--version`.** Once the stream-closing bug above
   was fixed, a second, independent bug surfaced: the readiness check
   in `waitForBinariesVisible` validated each installed binary by
   spawning `<path> --version` and requiring exit code `0` or `1`. Two
   binaries shipped by `ceph-common`/`ceph-base` — `/usr/bin/crushdiff`
   and `/usr/bin/ceph-crash` — don't accept `--version` at all (it's an
   unrecognized argument for either), so they failed this probe every
   time regardless of timing, correctly triggering the newly-added
   failure path and reporting the whole install as failed. Fixed by
   replacing the `--version` probe with a plain launchability check:
   confirm the file exists, is executable, and a process can actually
   be started from it (stdin from `/dev/null`, output discarded, a
   2-second timeout, treating a successful *start* — not any
   particular exit behavior — as "ready").

Two of my own bytecode-based verification checks produced false
negatives while confirming these fixes were actually deployed:
`grep -c` against `javap` output for a closure-captured local variable
name (`allFailed`) and for a string-interpolation literal
(`"Command failed with exit"`) both returned 0 on correctly-deployed
code, because Scala mangles local names in nested lambdas and splits
interpolated strings across separate bytecode constant-pool fragments.
Checking for an intact **method name** instead (`javap -p | grep
runNoResult`) is the reliable way to confirm a given fix is present in
a deployed jar.

The debugging process itself is worth remembering: several rounds
chased plausible-sounding theories (dpkg lock state, `PATH` contents,
LXC/overlayfs caching — later corrected once it was confirmed these
are KVM VMs, not containers — and virtualized-disk I/O settling) that
turned out to be unrelated to either real bug. Both were found only by
reading the actual RPC streaming and process-execution code path
end-to-end, not by adding timing workarounds.

### Added — CLI and tooling

- `Task.Install` gained an optional `version` field (`packages`,
  `update_cache`, **`version`**), rendered through Mustache before
  use — enables `pkg=version` apt pinning driven by inventory/group
  vars (`{{ceph_version}}`), rather than always installing whatever's
  currently latest.
- `Task.DistributeFile` (`source_node`, `source_path`, `dest_path`,
  `owner`, `group`, `mode`) — fetches a file from one already-executed
  node and pushes it verbatim to others, entirely in memory on the
  orchestrator side (`NodeClient.fetchFileBytes`/`copyBytes`, no local
  temp file). The generate-once/distribute-identically pattern this
  enables is what makes the mon and admin keyrings — and any other
  cluster secret that must be byte-identical across nodes — correct.
- `HealthCheck.Quorum` (`nodes`, `command`, `requiredCount`,
  `poll_interval`, `timeout`) — a genuine quorum-of-N stage gate,
  alongside the existing single-node `Sentinel`/`Command` forms.
  Polls every listed node each round and proceeds once the healthy
  count reaches the threshold, without waiting on stragglers once
  quorum is already met.
- `ClusterPlaybookDsl`/`OrpheraClusterPlaybook` — the Scala DSL front-
  end extended to staged/cluster playbooks (previously DSL-only for
  flat `Playbook`s), mirroring `PlaybookDsl`/`OrpheraPlaybook`.
- A top-level `handleErrorWith` in `Main.run` — any exception escaping
  a CLI command handler now prints one clean `Error: <message>` line
  instead of a full JVM stack trace.
- A static bash completion script (`orphera-completion.bash`) covering
  every CLI verb and its known flags, with filesystem completion
  scoped appropriately (`.yaml`/`.yml`/`.scala` for `playbook`/
  `cluster-playbook`, `.deb` for `deploy-agent`/`bootstrap`).
  Deliberately does not attempt dynamic `--nodes` value completion
  against real inventory names, to avoid adding latency to every
  tab-press and because `inventory.yaml`'s path is itself configurable.

### Added (prior entries this cycle)

- **Cross-node coordination**, the structural piece flagged as missing
  when comparing Orphera against ceph-ansible-style multi-role
  deployments — up to this point every playbook treated nodes as
  fully independent:
  - **`ClusterContext`** — facts for every targeted node gathered
    once, up front, before any task runs on any node (previously
    per-node, lazy). This is what makes one node's template able to
    reference another node's data at all.
  - **`Stage`/`ClusterPlaybook`** (`Stage.scala`) and
    **`ClusterPlaybookRunner`** — an ordered list of named stages,
    each targeting its own node subset; nodes within one stage run in
    parallel, but the next stage never starts until the current one's
    tasks all succeed and its optional `wait_for` health gate passes.
    A failed or unhealthy stage aborts every remaining stage. Run via
    `cluster-playbook <file.yaml>` / `ClusterPlaybookYaml.scala`.
  - **`nodes.<name>.*` template/condition namespace** — every node's
    hostname/os_id/os_version/architecture, network-interface IPs
    (`ip_<interface-name>`, plus a best-effort `ip_secondary` for the
    common two-NIC case), inventory vars, group vars, and `set_fact`
    values are all merged per node under this one nested namespace, so
    `{{nodes.mon1.cluster_ip}}` resolves whichever of those actually
    set it, in a fixed precedence order (see Inventory below).
  - **`HealthCheck`** (`Stage.scala`) as a `wait_for` gate on a stage,
    in two forms: `Sentinel` (poll a remote file's content hash — the
    original, simpler form) and `Command` (poll an arbitrary remote
    command's exit code — see `run_command` below; this is what makes
    a real service-state check, e.g. `systemctl is-active nginx`,
    possible instead of only a file-hash proxy for one).
- **`Task.RunCommand`** / `ExecuteCommand` RPC — runs an arbitrary
  command on the agent, streaming stdout/stderr lines back as `Event`s
  and reporting the real exit code, with a configurable timeout
  (`process.waitFor(timeout, …)`, force-killing and reporting a
  `124` exit on expiry). CLI: `orphera run <command...> [--nodes] [--timeout]`,
  using `--` to separate flags from the target command's own
  arguments. YAML task key: `run_command`. This is the generic
  building block several earlier-flagged gaps depended on (real
  health checks in particular).
- **`Task.SetFact`** / **`Task.Debug`** / **`Task.DumpFacts`** —
  task-to-task (and, via stages, cross-node) data flow, previously a
  known gap:
  - `set_fact` stores a key/value per node for the rest of that run;
    its `value` is rendered through Mustache first if it contains
    `{{...}}`, so a later `set_fact`/template can build on an earlier
    one (`"{{base}}-{{facts.hostname}}"`).
  - `debug` prints a Mustache-rendered message — the direct way to
    inspect a specific fact/set_fact/template value without an
    external side effect.
  - `dump_facts` (`FactPrinter.scala`) pretty-prints the *entire*
    var tree a template would see for that node — own facts, every
    node's merged `nodes.*` entry — sorted and indented, for
    inspection when something isn't resolving as expected.
  - Cross-node set_fact reads (`{{nodes.other-node.some_key}}`) work
    via `SetFacts.snapshot`, a shared mutable per-run store — reliable
    across a stage boundary (the setting stage fully completes before
    the reading stage starts), but explicitly race-prone *within* one
    stage's parallel node set, since there's no ordering guarantee
    between nodes running concurrently.
- **Inventory externalized to `inventory.yaml`** (repo root, outside
  `orchestrator/src/`, loaded by `InventoryYaml.scala`; path
  overridable via `ORPHERA_INVENTORY`) — previously `Node`/`Group`
  definitions lived in Scala source under `orchestrator/src/`, meaning
  every inventory change needed a code edit and rebuild. A missing or
  malformed inventory file now fails loudly (a clear stderr warning
  and an empty inventory) rather than silently.
- **Per-node and group vars** — `Node.vars` (declared directly on a
  node) and `Group`/`Inventory.groupVarsFor` (declared once, inherited
  by every member node), both merged into the `nodes.<name>.*`
  namespace above. Precedence, lowest to highest: group vars → node's
  own vars → gathered facts → set-facts — a node-level var always
  overrides its group's default, and a live-gathered fact always wins
  over a static inventory value of the same name.
- **Run-time-compiled Scala DSL playbook scripts** — a new, separate
  `scripting` sbt module (`scripting/src/main/scala/orphera/scripting/Main.scala`)
  depends on `orchestrator` and bundles the Scala 3 compiler; invoking
  `orphera playbook somefile.scala` shells out to `scripting`'s own
  assembled jar, which compiles that standalone file against the
  already-built `orchestrator-assembly` jar and runs it. This
  deliberately keeps `scala3-compiler` out of `orchestrator`'s own
  runtime/jar entirely — `orchestrator` never depends on `scripting`.
  Standalone `.scala` playbook scripts must live outside every sbt
  module's source tree *and* outside the repo root itself (sbt treats
  a loose root-level `.scala` file as part of its own default build
  and will fail to compile it, since `orphera.orchestrator.*` isn't on
  that classpath) — `manifests/` is the established convention for
  these, alongside the `.yaml` playbooks already kept there.
- Registry-based compiled DSL playbooks (`PlaybookRegistry.scala`,
  `object <Name> extends OrpheraPlaybook`) remain the alternative for
  a playbook that should ship compiled into the orchestrator jar
  itself rather than compiled on demand — both forms produce the same
  `Playbook` value and run through the identical `PlaybookRunner`.
- `make orpheracli` — builds `orchestrator/assembly` and
  `scripting/assembly` together (both are required for the CLI's full
  feature set, since `.scala` playbook scripts need the latter) and
  prints, rather than runs, the `/usr/local/bin/orphera` install step.

### Fixed

- **`Cli.parseRunCommand`'s `--` handling double-appended every token
  after the separator** (`orphera run --nodes tst0 -- uptime -p` ran
  `uptime -p uptime -p`) — `--` now only marks "stop parsing flags"
  and does not itself append anything; the ordinary token-by-token
  recursion handles the rest.
- Several rounds of a now-familiar pattern recurred throughout this
  cycle's work: a method, case, or file described in one message
  didn't actually land before the next was built on top of it —
  `Task.Debug`/`Task.SetFact` missing from one of the two runners
  (each added independently, on different occasions), the group-vars
  consumption in `buildNestedNodeFacts` never actually calling
  `Inventory.groupVarsFor` despite `Group`/`groupVarsFor` existing
  correctly on the data side, `runScalaPlaybookScript`/`findLatestJar`
  referenced before being added to `Main.scala`. None of these are
  design problems — every fix was small once located — but this
  remains, by a wide margin, the single biggest source of wasted
  round-trips in this project's development, and is the standing case
  for CI (see [0.1.0]'s Known limitations) running `sbt clean compile test`
  on every push rather than relying on manual re-verification.
- **`.gitignore` was silently excluding `project/build.properties`,
  `project/plugins.sbt`, and `VERSION`** — none of them local/derived
  state, all essential, version-controlled build inputs. A broad
  `project/` ignore pattern caught the first two; `VERSION` was
  ignored outright. First surfaced as sbt falling back to a
  globally-installed sbt 2.x (incompatible with this project's
  plugins) after a fresh checkout/merge. Fixed to
  `project/target/` + `project/project/` only, and `VERSION` un-ignored.
- A cluster-work session separately overwrote `PlaybookRunner.scala`
  and `PlaybookYaml.scala` with what should have been new files
  (`ClusterPlaybookRunner.scala`, `ClusterPlaybookYaml.scala`) —
  caught via `sbt clean compile` reporting both objects missing
  despite the files existing on disk with content. Recovered by
  copying the misplaced content to the correct new filenames and
  restoring the originals.
- **`ClusterPlaybookRunner`'s stage health gate ran in the wrong
  order** on first implementation — a stage's own tasks ran to
  completion *before* its `wait_for` check, rather than being gated
  on it, defeating the entire purpose of the health check. Fixed so
  `wait_for` (if present) is evaluated first, and the stage's tasks
  only run once (and if) it passes.
- **`TaskYaml.scala`** extracted as a shared task/condition YAML
  decoder, consumed by both `PlaybookYaml` and `ClusterPlaybookYaml`,
  removing a near-complete duplication between the two that existed
  since the cluster front-end was first added.

### Known issues / not yet done

- Health checks only ever probe **one** designated node
  (`HealthCheck.onNode`) — there is no quorum-of-N gate (e.g. "wait
  until 2 of these 3 mons report healthy"), which a real multi-mon
  Ceph bootstrap would need.
- `Task.SetFact` has no way to target a specific node by name from
  within a shared, multi-node task list — the documented workaround
  is a per-node `when: hostname == "..."` guard on an otherwise
  identical task, repeated once per node (see inventory/group vars
  above for the better fit when the value is genuinely static:
  declare it directly in `inventory.yaml` instead).
- `run_command`'s health-check polling path
  (`ClusterPlaybookRunner.collectExitCode`) discards the command's
  stdout/stderr on every poll attempt to keep stage-progress logs
  readable — only usable as a pass/fail gate, not for inspecting
  output during polling.
- Real end-to-end Ceph mon bootstrap/quorum has not been attempted —
  the structural blockers identified when this thread of work started
  (no cross-node coordination, no fact sharing, no generic command
  execution) are now closed, but the actual Ceph-specific task
  sequence, secret/keyring distribution, and the quorum-of-N gate
  above remain unbuilt.

## [0.2.0]

### Added

- Group 4, Keystone entries (first four services): `keystoneEntries(label, name, password, services, keystone, adminPassword, ca, roles, project)` and `absentKeystoneEntries(label, name)` in the apply DSL describe the entries a service needs in Keystone: a user with the admin role in the `service` project, extra roles, and each service (found by type) with its public, internal and admin endpoints at a URL; and their removal. `keystoneEntries` returns the helper, a root-only script `/usr/local/sbin/orphera-keystone-<name>` that holds the admin password and the whole description, and the command that runs it; the command is `unchanged` while the service user can get a token in the project, the roles exist and every service has its three endpoints at the URL (a changed password, role or URL is put right by running it again). `absentKeystoneEntries` runs the helper's `remove` while the helper is on the node and an entry exists. The Placement, Glance, Cinder and Nova `_single_node` manifests and their teardowns use them; their own API helpers lost the `register`, `registered` and `unregister` commands and the service password. A node set up before this change has no new helper, so apply the manifest once before running its teardown (or the Keystone entries stay). `ApplyCheck` runs the helper's Python against a small Keystone written in Python (users, projects, roles, services, endpoints and tokens in memory). Not compiled here; needs `make test` and runs of the four manifests and teardowns. The remaining services (barbican, designate, neutron, octavia, manila, rgw, skyline, telemetry, trove, heat, magnum) follow the same pattern or need domains and extra roles, and are not converted yet.
- Groups 1 and 2, leftovers that need no new kind: `horizon_single_node.scala` copies its certificate chain and key with two `fileCopy` resources (the key `0600`), and `octavia_single_node.scala` copies its four certificate files into each container's config the same way, so each copy notifies its unit on its own; `apply_kinds_demo.scala` stops its service with `service` and removes its directory with `absentDirectory(recursive = true)`; `etcd_member_rejoin.scala` stops etcd, wipes `/var/lib/etcd` and makes it again as plan resources; `mariadb_galera_teardown.scala` removes the Galera config and `/var/lib/mysql` as typed resources, and the VIP-frontend cleanup is now typed file removals (a `daemon-reload` only when a clustercheck unit file was removed) plus two guarded commands for `net.ipv4.ip_nonlocal_bind` and a lingering VIP; a failing `sysctl -w` there now fails the step, where the script ignored it. Left as they are: one-off restarts (`mariadb_galera_rolling_restart`, `cephadm_mon_rolling_upgrade`), `rpm_cache_clients` (renames files by a glob), `p420_hba` (waits for the dpkg lock) and the Ceph yaml manifests. Not compiled or run here; needs `make test` and runs of the manifests.
- Group 3, download: `download(label, url, path, magic, sha256, skipIf)` and `archiveFiles(label, url, files, mode)` in the apply DSL. `download` fetches a file to `path.part` (printing a line every 20 seconds so a long download keeps its connection), checks it (`magic`: what it starts with, `sha256`: its checksum) and only then moves it into place, so a failed download leaves nothing; it is `unchanged` while the file is there and passes the checks (or `skipIf` succeeds), and a file that fails the checks is fetched again. `archiveFiles` installs named files from a `.tar.gz` and is `unchanged` while they all exist. `octavia_single_node.scala` uses `download` for the amphora image (as before it is skipped while Glance has the image), and `etcd_cluster.scala` and `etcd_grow_cluster.scala` use `archiveFiles` for the etcd binaries together with a typed `etcd` user and its two directories, where the script made them only when the binaries were missing. The Kubernetes node image (it reads a manifest and picks the image), helm (the upstream installer script), WordPress (replaced on every run, by design) and the pip and build installs stay scripts. `ApplyCheck` runs the generated shell against a stand-in `curl`. Not compiled here; needs `make test` and runs of the three manifests.
- Group 3, apt repository: `aptRepository(label, keyUrl, keyring, sourcesFile, repository, offers, update)` in the apply DSL describes an apt repository with its signing key: the key fetched and dearmored into the keyring, and the sources file holding the one line `deb [signed-by=<keyring>] <repository>`. It is `unchanged` while the keyring is there and the file holds exactly that line (and, with `offers`, apt offers that package from the repository's host); with `update` the run also refreshes the lists of that one source. `control_host.scala` (the scala-sbt repository), `k8s_node_prep.scala` (pkgs.k8s.io, with `offers = "kubeadm"`) and `observability_stack.scala` use it. For Grafana the step is now a plan of `curl`, `gpg` and `ca-certificates` packages, the repository and the `grafana` package, and no longer installs `apt-transport-https`, `software-properties-common` and `wget`, which it does not need. `p420_hba.scala` (the HPE repository with its fallback to a local .deb) stays a script. `ApplyCheck` runs the generated shell against stand-in `curl`, `gpg`, `apt-get` and `apt-cache`. Not compiled here; needs `make test` and runs of the three manifests.
- Group 3, x509 cert/CA: `serverCa(label, host, port, caFile, trust, hint)` in the apply DSL describes the CA behind a TLS server: the last certificate the server presents (trust on first use), which must be self-signed and must verify the server's own certificate. It is written to `caFile` and, unless `trust = false`, added to the system trust store; it is `unchanged` while `caFile` (and the trust store) hold the CA the server presents now, whatever text the handshake prints after the certificates. The 19 `fetch Keystone's CA from its TLS handshake` steps (the `_single_node` manifests of barbican, cinder, designate, glance, heat, horizon, magnum, manila, neutron, nova, octavia, placement, rgw, skyline, telemetry and trove, `nova_compute`, `telemetry_compute` and `trove_guest_image`) use it instead of the four scripts each file carried (about 750 lines fewer). `trove_guest_image` now also requires the CA to be self-signed, as the others did. `ApplyCheck` runs the generated shell against a stand-in `openssl` serving a generated chain. Not compiled here; needs `make test` and a run of the manifests. The certificate steps that make a CA or sign certificates (keystone, dashboard_tls, keycloak_tls, k8s_cert_manager, octavia, designate rndc key, skyline copy, keycloak note) stay as they are for now.
- Group 3, RabbitMQ vhost and user: `rabbitAccount(label, vhost, user, password)` and `absentRabbitAccount(label, vhost, user)` in the apply DSL describe a vhost and its user on the broker that runs as the `rabbitmq` container on a node, and their removal. `rabbitAccount` makes the vhost if missing, makes the user or sets its password, and gives it full permissions on the vhost; it is `unchanged` while the vhost exists, the user can authenticate with the password and has full permissions (with the vhost `/` only the user is made), and without a running `rabbitmq` container it fails and says to apply `rabbitmq_single_node.scala` first. `absentRabbitAccount` deletes the vhost and the user when either exists in a running broker. The `_rabbitmq.scala` manifests of `barbican`, `designate`, `heat`, `magnum`, `manila`, `neutron`, `nova`, `octavia` and `trove`, `telemetry_rabbitmq.scala` (now one step each for the `aodh` and `ceilometer` accounts instead of one for both), the user step of `rabbitmq_single_node.scala`, and the RabbitMQ step of the 10 matching teardowns use them instead of the scripts in each file. `ApplyCheck` runs the generated shell against a stand-in `podman`. Not compiled or run here; needs `make test`, and a run of the `_rabbitmq` manifests, `rabbitmq_single_node.scala` and the teardowns.
- Group 3, SQL database and user: `sqlDatabase(label, databases, user, password, via, charset, collation)` and `absentSqlDatabase(label, databases, user)` in the apply DSL describe databases and their owner on a MariaDB server (on a Galera node, where `mariadb` logs in as root), and their removal. `sqlDatabase` creates each database, creates the user as `'user'@'%'`, sets its password and grants it all privileges, and is `unchanged` while a real login as the user through `via` (the VIP) reaches every database; the password is escaped for SQL and the shell. `absentSqlDatabase` drops them when any of them or the user exists, and when MariaDB cannot be queried it runs and fails with MariaDB's own message. The 16 `_database.scala` manifests (`barbican`, `cinder`, `designate`, `glance`, `heat`, `keycloak`, `keystone`, `magnum`, `manila`, `neutron`, `nova` (three databases), `octavia`, `placement`, `skyline`, `telemetry` and `trove`) and the database step of the 16 matching `_teardown.scala` manifests (nova's with its three databases) use them instead of a `createDatabase`/`canLogIn` or `dropDatabaseScript`/`databaseExists` pair in each file. `ApplyCheck` runs the generated shell against a stand-in `mariadb`, including a password with a quote, a double quote and a dollar sign. `wordpress`, `mariadb_haproxy_keepalived` and `observability_extended` keep their `RunCommand`s. Not compiled or run here; needs `make test`, and a run of the 16 `_database` manifests and 16 teardowns (`unchanged` on a node that has them).
- Group 3, container and unit absent: `absentContainerUnits(List(unit -> container, ...))` in the apply DSL describes services gone from a node: each unit is stopped and disabled (nothing happens when it does not exist), its unit file under /etc/systemd/system is removed, the container is removed with `podman rm -f` when podman has it, and systemd reloads its units once, when a file went. The "stop and remove the containers and units" step of 17 teardowns (`barbican`, `cinder`, `designate`, `glance`, `heat`, `horizon`, `keycloak`, `keystone`, `magnum`, `manila`, `neutron`, `nova`, `placement`, `rabbitmq`, `trove`, `kolla_cache` and `telemetry` `_teardown.scala`, the last for both its node kinds) is now this, instead of a `stopScript` and an `anyUnit` check in each file; a second run shows nothing to do per unit rather than one skipped command. `skyline_teardown.scala`, `kolla_build_teardown.scala`, `nova_compute_teardown.scala` and `octavia_teardown.scala` keep their scripts (extra containers, a libvirt warning, a helper script). Not compiled or run here; needs `make test` and a teardown and second run of the 17.
- Group 3, container image: `pullImages(label, images, hint, timeout)` in the apply DSL describes that the node has the container images: each reference is pulled with `podman pull` (three tries, through `kolla.Pull`) unless the node already has it, and the guard is `podman image exists` for every one, so a run with all of them present changes nothing. The pull step of 22 manifests (`barbican`, `cinder`, `designate`, `glance`, `heat`, `horizon`, `keycloak`, `keystone`, `magnum`, `manila`, `neutron`, `nova`, `octavia`, `placement`, `rabbitmq`, `skyline`, `telemetry` and `trove` `_single_node.scala`, `nova_compute.scala`, `telemetry_compute.scala`, `kolla_build.scala` and the registry image of `kolla_cache.scala`) is now one `pullImages` instead of a `pullScript` and a presence check in each file. An image the node has is no longer pulled again when another of the list is missing. `ApplyCheck` runs the generated shell against a stand-in `podman`. Not compiled or run here; needs `make test` and a run of the 22 manifests (the pull steps `unchanged (unless: true)`).
- Group 3, `waitFor`: the wait steps of `heat_single_node.scala` (heat-api and heat-api-cfn), `designate_single_node.scala` (designate-api, and BIND9 as a TCP connection to port 53 of the node's address, where the script ran `dig`), `telemetry_single_node.scala` (the Aodh API and the exporter), `kolla_cache.scala` and `kolla_build.scala` (the registry, the source server and devpi; any status 200, 301 or 302 counts, as `curl -f` counted anything below 400) are now one `waitForHttp` or `waitForPort` per endpoint instead of a combined script, so a failure names the endpoint that did not answer. `rabbitmq_single_node.scala` keeps its wait because the check is `rabbitmq-diagnostics` inside the container, not a port or URL. Not compiled or run here; needs `make test` and a run of the five manifests (the wait steps `unchanged (unless: true)`).
- Group 3, `waitFor`: `waitForHttp` takes a `resolve` option (curl's `host:port:address`) to reach the name on a certificate at this node whatever DNS says; `ApplyCheck` covers it with a name that only resolves through the option. The wait steps of `horizon_single_node.scala`, `skyline_single_node.scala` and `keycloak_single_node.scala` (CA, resolve, and for Keycloak the `"UP"` body check, 420 s), `rpm_cache.scala` (body `ok`), `apt_cache.scala`, `telemetry_prometheus.scala` and `telemetry_compute.scala` are now `waitForHttp`, with the same waits and hints as before, instead of hand-written `healthy` and `waitHealthy` scripts. Not compiled or run here; needs `make test` and a run of the seven manifests (the wait steps `unchanged (unless: true)`).
- **`reboot` command/RPC** (`TriggerReboot`/`RebootRequest`/`RebootAck`).
  Runs fully detached from the agent's own process via `systemd-run
  --no-block`, for the same reason as `deploy-agent`'s fix below —
  systemd's `KillMode=control-group` would otherwise kill the reboot
  command itself as a side effect of the agent's own service being
  torn down. Supports `--delay`, `--wait` (poll the agent afterward
  and report when it's reachable again, or time out), and
  `--wait-timeout`.
- **`version` command/RPC** (`GetVersion`/`VersionRequest`/`VersionInfo`).
  Agent version is baked in at compile time from the top-level
  `VERSION` file via an sbt source generator (`BuildInfo.scala`), so
  a running agent's reported version reflects what `VERSION` held at
  build time, not the current state of the source tree. Exists
  specifically to make `deploy-agent`'s otherwise-unconfirmable
  outcome checkable after the fact (full automatic wiring into
  `deploy-agent` designed but not yet implemented).
- **`uptime` command/RPC** (`GetUptime`/`UptimeRequest`/`UptimeInfo`,
  reading `/proc/uptime`/`/proc/loadavg` directly rather than shelling
  out) — a concrete way to confirm a `reboot` genuinely rebooted the
  host, rather than only confirming the agent's gRPC service came
  back up.
- **Playbooks**, a full ordered, multi-task execution model, superseding
  the earlier (never fully implemented) declarative file-manifest idea:
  - Shared `Task`/`NamedTask`/`Playbook`/`FactCondition` ADT
    (`Task.scala`), covering `install`, `remove`, `autoremove`, `copy`,
    `network_apply`, `reboot`.
  - **YAML front-end** (`PlaybookYaml.scala`) — ordered task lists with
    `when:` fact-based conditions, run via `playbook <file.yaml>`.
  - **`copy` task templating** — `.mustache` sources rendered via
    Mustache before push, merging the task's own `vars:` with facts
    gathered for that node (`facts.hostname`, `facts.os_id`,
    `facts.os_version`, `facts.architecture`). The idempotent
    pre-check hashes rendered output, so re-applying an unchanged
    playbook stays a no-op even across template-source churn.
  - **`PlaybookRunner`** — executes one node's task sequence strictly
    in order; different nodes run in parallel with each other. A
    failed task stops that node's remaining tasks without affecting
    other nodes. Facts are gathered once per node, up front, and
    reused for every `when:` check in that node's sequence.
  - **Scala DSL front-end** (`PlaybookDsl.scala`) — a fluent
    `.task(name)(task).when(condition).build` builder, as an
    alternative to YAML for cases wanting compile-time checking and
    real Scala composability. `OrpheraPlaybook` (`OrpheraPlaybook.scala`)
    lets a DSL playbook extend it to become its own independently
    runnable `IOApp` (`sbt "orchestrator/runMain <fully.qualified.Name>"`),
    in addition to being runnable by name via `playbook <name>` once
    registered in `PlaybookRegistry.scala`.
  - `-o DPkg::Lock::Timeout=60` added to every `apt-get`/`dpkg`
    invocation on the agent, after hitting real lock contention
    (background `unattended-upgrades` or a concurrent task) in
    practice against real hosts.

### Fixed

- **`deploy-agent` self-disruption.** `dpkg -i` invoked by the agent
  to upgrade itself was being killed mid-unpack by its own service
  restart, since it ran as a child process inside the agent's systemd
  cgroup and `KillMode=control-group` (the default) sends `SIGTERM` to
  the whole cgroup on stop/restart — not just the agent JVM. Fixed by
  launching the install via `systemd-run --no-block`, fully detached
  from the agent's cgroup. As a direct consequence, `deploy-agent`'s
  `RESULT` event now explicitly only ever means "the install was
  launched," not "the install completed" — see the `version` RPC
  above for the intended path to closing that gap properly.
- **`postinst` simplified** back to a plain synchronous
  `systemctl restart` once the above fix meant there was no longer a
  race between `dpkg -i` and the service restart for `postinst` to
  work around; an earlier `setsid`-based delayed-restart workaround
  was solving the wrong problem and has been removed.

### Known issues / gotchas hit this cycle

- **`wait` cannot be used as a field name** on any Scala case
  class/`enum case`/parameter in this codebase — it collides with
  `java.lang.Object`'s `final wait()` method. Hit independently in
  both `Task.Reboot` and `Cli.Command.Reboot`; both use
  `waitForReturn` instead.
- Several rounds of "a file or method given in an earlier message
  never actually got saved/added" recurred throughout this feature's
  development (missing `OrpheraPlaybook.scala`, missing
  `NodeClient.reboot`, missing `Orchestrator.reboot`, a missing
  `package orphera.orchestrator` declaration causing a whole-file
  cascade of unrelated-looking "not found" errors). No code change
  results from this beyond what's already listed above, but it's the
  same pattern flagged earlier in this changelog's history and remains
  the strongest existing argument for CI (see [0.1.0]'s Known
  limitations).

## [0.1.0] - Initial build

### Added

**Core transport and protocol**
- Migrated from raw TCP sockets with hand-rolled JSON to gRPC, using
  `sbt-fs2-grpc` for Cats-Effect/fs2-native client and server stubs.
- Shared `common` module with protobuf-defined message and service
  types (`Protocol.proto`).

**Security**
- TLS between orchestrator and agent, verified against a private CA.
- Wildcard server certificate (`*.<domain>`) shared across the agent
  fleet, plus `localhost`/`127.0.0.1` for local development.
- Shared-secret bearer token (`ORPHERA_TOKEN`) checked via a gRPC
  `ServerInterceptor` on every agent call, as a second, independent
  auth factor alongside TLS.
- Startup warning when the agent is running with the built-in default
  token rather than an explicitly configured one.

**Agent capabilities (RPCs)**
- `Install` — `apt-get install`, with optional cache update.
- `Remove` — `apt-get remove`/`purge`.
- `RunAutoRemove` — `apt-get autoremove`, with optional purge.
- `CopyFile` — streamed file push with owner/group/mode, atomic
  write (temp file + `ATOMIC_MOVE`) so a partial transfer is never
  visible at the destination path.
- `CheckFile` — content hash and attribute comparison, used to make
  file pushes idempotent (skip when nothing would change).
- `ReloadNetwork` / `ConfirmNetwork` — safe `systemd-networkd`
  config application with automatic local rollback if not confirmed
  within a timeout (protects against an agent losing connectivity
  from a bad network config).
- `TriggerReboot` — host reboot, reporting success back to the
  orchestrator before the connection is severed by the actual reboot.
- `InstallDebPackage` — agent self-upgrade via `dpkg -i`.

**Orchestrator CLI**
- `install`, `remove`, `autoremove`, `copy`, `reboot`, `network-apply`,
  `deploy-agent` commands, each supporting `--nodes host1,host2` to
  target a subset of inventory (defaulting to all nodes where
  applicable).
- `apply <manifest.yaml>` — declarative multi-file push from a YAML
  manifest.
- Mustache-based templating for `.mustache` files referenced in
  manifests, with per-entry variable substitution.
- `bootstrap` — SSH-based first-time agent install (no existing agent
  required), using non-interactive key auth.
- `teardown` — SSH-based agent removal/purge, requiring explicit
  `--nodes` (no fleet-wide default) and an enforced `--yes`
  confirmation flag.
- Static, code-defined inventory (`Inventory.all`).

**Packaging and deployment**
- Hand-built `.deb` package for the agent: systemd unit
  (`Restart=on-failure`, runs as root), `postinst`/`prerm` lifecycle
  scripts, `conffiles` protection for `agent.env`.
- `Makefile` with `clean`, `test`, `assembly`, `deb`, `verify`,
  `certs`, and `certs-clean` targets, chaining the full pipeline via
  `make`/`make all`.
- `openssl`-based CA and wildcard-certificate generation
  (`make certs DOMAIN=...`), with a safety guard against accidental
  regeneration of an already-existing CA.

**Documentation and project administration**
- README covering architecture, build requirements (with exact
  version pins), running instructions, TLS/cert setup, full CLI
  reference, manifest format, network-config safety design,
  provisioning/decommissioning flows, and known gaps.
- Apache License 2.0 adopted; `LICENSE` file and per-file
  `SPDX-License-Identifier` convention, with `add-spdx-headers.sh` to
  apply the tag across all Scala sources idempotently.
- Development-notes disclosure in the README describing the role of
  AI-assisted development on this project.

### Known limitations

- No dynamic/cloud inventory source — static and hand-edited only.
- No task ordering or dependencies within or across file manifests.
- Single shared wildcard private key across the entire agent fleet
  (a deliberate simplicity trade-off; revisit with per-node certs if
  it stops being acceptable).
- No mutual TLS — the agent authenticates the orchestrator via shared
  token only, not certificate identity.
- No path allowlisting on `CopyFile`'s destination.
- No secrets management for manifest-pushed files.
- No reliable automated confirmation that `deploy-agent` succeeded
  (the RPC stream is expected to drop on a successful self-restart).
- Native binary compilation via GraalVM `native-image` is not
  functional — `grpc-netty-shaded`'s static initialization conflicts
  with native-image's build-time initialization in ways not yet
  resolved. The JVM assembly jar is the supported deployment artifact.
- Automated test coverage is minimal; a test plan has been proposed
  but is largely not yet implemented.
- No CI pipeline yet.
