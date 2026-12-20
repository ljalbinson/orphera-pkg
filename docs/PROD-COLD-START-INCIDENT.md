# Prod cold start after an unclean full shutdown (2026-12-20)

What failed when the prod cloud was started after all three control nodes had been stopped without a clean
shutdown, how each fault was found, and how it was fixed. Read it next to the cold start section of
[PROD-CLOUD.md](PROD-CLOUD.md). Three separate faults showed up one after the other; each hid the next.

## Symptom

The first step of the Tempest work, `orphera apply manifests/prod_tempest_account.scala`, failed at the Keystone
token step: `admin token failed: HTTP 0 {'error': 'Remote end closed connection without response'}`. A second
run failed the same way. Keystone on the VIP (10.10.1.10:5000) accepted the TCP connection and never answered.

## Fault 1: Galera would not start (no node safe to bootstrap)

**Found by:** the Keystone error logs (`/var/log/kolla/keystone/keystone-apache-public-error.log`) showed
`Lost connection to MySQL server during query`; `systemctl is-active mariadb` was `failed` on prod0, prod1 and
prod2; `/var/lib/mysql/grastate.dat` held `seqno: -1` and `safe_to_bootstrap: 0` on all three, and the journal
showed the bootstrap attempts refused. After an unclean stop of the whole cluster no node knows it was the last
one, so none is marked safe, and `prod-startup.sh` correctly refused to guess.

**Check that any node could be chosen:** on each node,

    mariadbd --user=mysql --wsrep-recover

printed the same position on all three (`b3eb6747-ee6f-11f1-994a-ea0e702349dc:694452`). Equal positions mean no
node has newer data, so any one may bootstrap. (If the positions differ, bootstrap from the highest.)

**Fix:**

    orphera run --nodes prod0 -- sed -i 's/safe_to_bootstrap: 0/safe_to_bootstrap: 1/' /var/lib/mysql/grastate.dat
    orphera run --nodes prod0 -- grep safe_to_bootstrap /var/lib/mysql/grastate.dat
    utils/prod-startup.sh --yes --bootstrap prod0

Galera formed a cluster of three at 14:41 and every stage up to the compute nodes and the Cluster API VM
completed. Keystone recovered by itself: its workers reconnect once the database is back, no restart needed.

## Fault 2: the Nova API answered 503 (the cloud's own DNS zone was not loaded)

**Symptom:** the `checks` stage of `prod-startup.sh` ran `utils/prod-nova-heal.sh`, which restarted
`orphera-nova-api` six times and still got HTTP 503 on `GET flavors` and `GET servers` on every try. RabbitMQ was
healthy (three nodes, no partitions, no alarms, consumers on the queues), so it was not the message queue.

**Found by:** the last lines of `/var/log/kolla/nova/nova-apache-error.log`:
`Unable to establish connection to https://prod.ljalbinson.com:5000/v3/auth/tokens ... Name or service not
known`. Nova reaches Keystone by the VIP's name, and the name did not resolve:

- `resolvectl query prod.ljalbinson.com` on prod0: `SERVFAIL`. Other names (`scala0`, `ipa0`) resolved from the
  same servers, 192.168.1.70 and .71, so the lab DNS itself was fine.
- `dig @10.10.1.20 prod.ljalbinson.com A` (a prod BIND9) also gave `SERVFAIL`.
- `rndc zonestatus prod.ljalbinson.com` on prod0 said `zone not loaded`.

**Cause:** a circular dependency. The zone `prod.ljalbinson.com.` is served by the three Designate BIND9
containers, which hold it as a secondary of Designate's `mdns` (the zone comes from the database). The BIND9
containers started at 14:05, before Galera was back (14:41), could not get the zone, and nothing tried again
later. With the name unresolvable, Nova, which needs Keystone by name, failed. (The earlier heal checks used the
VIP's IP address, which is why Keystone looked healthy.) The two outside servers kept an old copy of the zone
but their answers for the record failed too.

Note that `rndc` must be pointed at the node's own address: BIND9 listens for it on the node address, port 953,
not on 127.0.0.1, so a plain `rndc` in the container says `connection refused`.

**Fix:** ask each prod BIND9 to fetch the zone again:

    orphera run --nodes prod0,prod1,prod2 -- sh -c \
      'podman exec designate-backend-bind9 rndc -s $(hostname -I | cut -d" " -f1) -p 953 retransfer prod.ljalbinson.com'

Then `dig @10.10.1.20`, `.21`, `.22` and `@192.168.1.70` for `prod.ljalbinson.com A` all returned
`10.10.1.10` with `aa` (authoritative). Re-running `utils/prod-startup.sh --yes` passed the Nova check at once
(the API answered on all three nodes), then Neutron (11 of 11 agents alive), the compute nodes, and it printed
`the prod cloud is up` at 15:04.

## What to do next time

1. Keystone not answering on the VIP: look at Galera first (`systemctl is-active mariadb` on the three
   control nodes). `grastate.dat` with `safe_to_bootstrap: 0` everywhere means an unclean stop.
2. Compare the positions with `mariadbd --user=mysql --wsrep-recover`; bootstrap from the highest (any, when
   equal) with `--bootstrap <node>`.
3. The Nova API answering 503 although Keystone is healthy: read the Nova error log; a name that does not
   resolve points at the Designate zone. `rndc ... zonestatus` and `retransfer` as above.

## Open points (not changed by this document)

- `utils/prod-startup.sh` could choose the Galera bootstrap node itself when every node says
  `safe_to_bootstrap: 0`, by comparing the `--wsrep-recover` positions, and refuse only when they differ.
- It could also retransfer the zone on the three BIND9 containers after the Designate stage and wait until
  `prod.ljalbinson.com` resolves, before the Nova stage.
- The lab DNS (192.168.1.70 and .71) depends on the cloud for this name. A static record for the VIP name on the
  outside servers would let the name resolve while the cloud is down.
