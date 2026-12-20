// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.ClusterPlaybookDsl.*

// PROD COPY of mariadb_haproxy_keepalived.scala for the separate prod cloud: haproxy and keepalived on
// prod0, prod1 and prod2 hold the VIP 10.10.1.10 (VRRP id 61, so it cannot meet the tst cluster's 51).
// Secrets, made first:  orphera secrets generate prod/galera/clustercheck ; orphera secrets generate prod/galera/vrrp
// It also fronts Keystone: haproxy passes the VIP's port 5000 to the three Keystone nodes (listen keystone_public) and Placement on 8780 (listen placement_api) and Glance on 9292 (listen glance_api), Cinder on 8776 (listen cinder_api), Neutron on 9696 (listen neutron_api), Nova on 8774 and 6080 (listen nova_api, nova_novncproxy), Designate on 9001 (listen designate_api), Horizon on 443 (listen horizon), Skyline on 9999 (listen skyline), etcd on 2379 (listen etcd_client), and the object store (S3 and Swift) on 8080 to the RGW daemons on the Ceph hosts (listen rgw_api).
// The comments below are the original's; the code is what counts.

// Fifth infrastructure exercise: fronts the mariadb_galera_cluster.scala
// 3-node cluster with a floating IP (10.10.1.10/24, user-provided) so a
// client talks to one stable address instead of needing to know which of
// prod0/prod1/prod2 to reach, with automatic failover if whichever node
// currently holds that address goes down.
//
// Colocated on prod0/prod1/prod2 — haproxy + keepalived run on the same
// three nodes as mariadb/galera itself, rather than on dedicated LB nodes
// (e.g. a separate pair of nodes) — the user's own choice when asked, and also the more
// common reference topology for a 3-node Galera cluster specifically:
// three LB instances gives keepalived's VRRP election three candidates
// instead of two, without standing up a separate node pair.
//
// Researched against a real guide before writing any of this, not
// assumed: https://computingforgeeks.com/mariadb-high-availability-galera-haproxy-keepalived/
// — the HAProxy health check against each Galera backend is a dedicated
// `clustercheck`-style HTTP endpoint on port 9200 (systemd socket
// activation here, rather than the older xinetd approach some guides
// still use — xinetd isn't a default-installed dependency on Ubuntu
// 24.04 the way systemd socket units always are), which queries
// `wsrep_local_state` and returns HTTP 200 only when the node is fully
// Synced (state 4). That's a real, necessary distinction from
// mariadb_galera_cluster.scala's own health check, which only checks
// wsrep_ready (this node can serve queries) — a node can be wsrep_ready
// while still catching up via SST/IST, and routing a write to it there
// would be a correctness bug, not just a slow query.
//
// HAProxy runs two listeners, same split the reference guide uses:
//   - :3306 (write) — one primary node (prod0) takes all traffic, the
//     other two are `backup` (only receiving traffic if prod0's own
//     health check fails). Pinning writes to one node at a time avoids
//     Galera's well-known multi-writer certification-conflict problem
//     (two nodes committing conflicting writes concurrently — one gets
//     rolled back by Galera's optimistic locking, surfacing to the
//     client as a deadlock-style error) under normal operation, while
//     still failing over automatically if prod0 goes down.
//   - :3307 (read) — round-robin across all three, safe for reads
//     regardless of which node serves them once that node's own :9200
//     check confirms it's Synced.
//
// A real port-binding conflict this surfaced, confirmed against a real
// run (journalctl: "cannot bind socket (Address already in use) for
// [0.0.0.0:3306]"): HAProxy originally bound `*:3306` (wildcard) on each
// node, same as the reference guide above — but that guide runs
// haproxy/keepalived on dedicated LB nodes, never colocated with a Galera
// backend on the same host, so it never hits this. On Linux, a wildcard
// bind conflicts with ANY already-bound specific address on the same
// port, regardless of how narrowly the OTHER process is bound — so even
// after narrowing mysqld's own bind-address to {{cluster_ip}} in
// mariadb_galera_cluster.scala (still worth doing, but not what actually
// fixes this), HAProxy's wildcard bind still collided with it. Properly
// fixed in `haproxyPlan` below: HAProxy now binds the VIP address
// specifically, never a wildcard, with `net.ipv4.ip_nonlocal_bind=1` set
// first so it can hold that bind on the backup nodes too, before
// keepalived has attached the VIP to their interface — see that val's own
// comment for the full story, including the first (masking-bug) fix that
// had to land before this second, real one could even be seen clearly.
object prod_mariadb_haproxy_keepalived extends OrpheraClusterPlaybook:
  /** The prod cloud's names, addresses and ports: config/prod-site.env, which
    * utils/prod-*.sh read too.
    */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def vip: String = site.str("PROD_VIP")
    def mysqlPort: Int = port("PROD_PORT_MYSQL")
    def mysqlReadPort: Int = port("PROD_PORT_MYSQL_READ")
    def keystonePort: Int = port("PROD_PORT_KEYSTONE")
    def placementPort: Int = port("PROD_PORT_PLACEMENT")
    def glancePort: Int = port("PROD_PORT_GLANCE")
    def cinderPort: Int = port("PROD_PORT_CINDER")
    def neutronPort: Int = port("PROD_PORT_NEUTRON")
    def novaPort: Int = port("PROD_PORT_NOVA")
    def novncPort: Int = port("PROD_PORT_NOVNC")
    def designatePort: Int = port("PROD_PORT_DESIGNATE")
    def horizonPort: Int = port("PROD_PORT_HORIZON")
    def trovePort: Int = port("PROD_PORT_TROVE")
    def octaviaPort: Int = port("PROD_PORT_OCTAVIA")
    def magnumPort: Int = port("PROD_PORT_MAGNUM")
    def skylinePort: Int = port("PROD_PORT_SKYLINE")
    def etcdClientPort: Int = port("PROD_PORT_ETCD_CLIENT")
    def rgwPort: Int = port("PROD_PORT_RGW")
    def rgwBackendPort: Int = port("PROD_RGW_BACKEND_PORT")
    def rgwNodes: List[(String, String)] = site.nodes("PROD_RGW_NODES")
    private def port(key: String): Int = site.int(key, 1, 65535)
    def vipPrefix: Int = site.int("PROD_VIP_PREFIX", 1, 32)
    def controlNodes: List[(String, String)] = site.nodes("PROD_CONTROL_NODES")
    def controlNames: List[String] = controlNodes.map(_._1)

    /** The node that does the one-writer steps. */
    def initNode: String =
      site
        .get("PROD_INIT_NODE")
        .getOrElse(controlNames.headOption.getOrElse(""))

  private val vip = ProdSite.vip

  // The `server` lines of one haproxy listener, one per control node, each
  // with the node's address filled in from the inventory (`{{nodes.X.cluster_ip}}`).
  // With backupAfterFirst the first node takes all traffic and the rest are `backup`.
  private def servers(port: Int, backupAfterFirst: Boolean = false): String =
    ProdSite.controlNames.zipWithIndex
      .map { (n, i) =>
        val backup = if backupAfterFirst && i > 0 then " backup" else ""
        s"server $n {{nodes.$n.cluster_ip}}:$port check$backup"
      }
      .mkString("\n         |    ")

  // The `server` lines of the object store's listener: the RGW daemons on the Ceph hosts of PROD_RGW_NODES,
  // at their addresses from the site file (they are not prod nodes, so not from the inventory).
  private val rgwServers: String =
    ProdSite.rgwNodes
      .map((n, ip) => s"server $n $ip:${ProdSite.rgwBackendPort} check")
      .mkString("\n         |    ")

  // Test-only credentials, same disclaimer as mariadb_galera_cluster.scala's
  // sstPassword — this project has no secrets management, fine for
  // disposable test infrastructure, not a pattern to reuse for anything
  // real. clustercheck gets USAGE only (just enough to connect and run
  // SHOW STATUS) — it never touches any actual data.
  private val clustercheckUser = "clustercheck"
  private val clustercheckPassword = Secrets.secret("prod/galera/clustercheck")
  // VRRP "PASS" authentication is plain text on the wire and keepalived uses
  // only the first 8 characters of it ("Truncating auth_pass to 8 characters"),
  // so it is a guard against a stray VRRP speaker on the segment, not a secret
  // in the cryptographic sense. It still comes from the secret store rather than
  // the repository. The 8-character slice is registered so it is masked in output.
  private val vrrpAuthPass =
    val v = Secrets.get("prod/galera/vrrp").take(8)
    Secrets.register(v)
    v

  // Created once, on prod0 only — like sst_user in mariadb_galera_cluster.scala,
  // CREATE USER/GRANT are ordinary DML/DDL that Galera replicates to every
  // node automatically, so this doesn't need repeating per-node.
  //
  // Caught in real use, fixed same day: the first version only created
  // 'clustercheck'@'localhost', which is all the LOCAL health-check
  // script needs (it connects via unix socket, and MariaDB's 'localhost'
  // host-match is special-cased to unix-socket connections specifically —
  // it never matches a TCP connection, even one that happens to
  // originate from the same machine). But a client connecting through
  // HAProxy arrives at mysqld as a genuine TCP connection, and HAProxy's
  // plain `mode tcp` doesn't preserve the original client's address for
  // the backend — mysqld sees it as coming from whichever address
  // HAProxy itself used to reach that backend (confirmed by the real
  // failure: `Access denied for user 'clustercheck'@'10.10.1.20'`, prod0's
  // own address, not 'localhost' and not the client's real origin
  // either). Fixed by also granting 'clustercheck'@'%' — both grants are
  // needed under the same username for the two genuinely different
  // connection paths (local socket for health checks, proxied TCP for
  // everything else), not a redundant belt-and-suspenders pair.
  private val clustercheckUserPlan: ApplyPlan =
    ApplyPlan.orFail(
      "clustercheck-user",
      List(
        Resources.sqlUser(
          "clustercheck",
          clustercheckUser,
          clustercheckPassword,
          List("localhost", "%"),
          List("USAGE")
        )
      )
    )

  // Plain HTTP-over-a-raw-socket responder (no framework/HTTP server
  // needed for one canned response) — reads and discards the request
  // headers a real HTTP client sends (HAProxy's own `option httpchk GET
  // /`), then answers 200 only when wsrep_local_state = 4 (Synced), 503
  // otherwise. Uses raw"""...""" rather than s"""...""" because it needs
  // BOTH `$`-interpolation (for $clustercheckUser/$clustercheckPassword)
  // AND a literal `\` line continuation in the mariadb command — the
  // exact s""" vs raw""" escape-validation distinction documented in
  // etcd_grow_cluster.scala's joinScript, hit and fixed there first.
  private val clustercheckScript =
    raw"""#!/bin/bash
         |# HTTP 200 when this node is Synced (wsrep_local_state = 4), 503 otherwise.
         |while read -t 1 -r line; do line=$${line%$$'\r'}; [ -z "$$line" ] && break; done
         |STATE=$$(mariadb --connect-timeout=2 -u$clustercheckUser -p${clustercheckPassword.reveal} -sN \
         |  -e "SHOW GLOBAL STATUS LIKE 'wsrep_local_state'" 2>/dev/null | awk '{print $$2}')
         |if [ "$$STATE" = "4" ]; then
         |  printf 'HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nConnection: close\r\n\r\nGalera node is synced.\n'
         |else
         |  printf 'HTTP/1.1 503 Service Unavailable\r\nContent-Type: text/plain\r\nConnection: close\r\n\r\nGalera node is not synced (state: %s).\n' "$${STATE:-down}"
         |fi
         |""".stripMargin

  // The script above, exposed on :9200 through a systemd socket unit
  // (Accept=yes: one short-lived service instance per connection, exactly
  // matching xinetd's traditional role, without needing xinetd installed at
  // all), as an apply description. The script holds the clustercheck password,
  // so it is a secretFile (never shown in a plan or diff) and readable by root
  // only: the service runs as root. (It was 0755, readable by every user.)
  // A change to the socket unit restarts the socket; the service template is
  // only read when a connection arrives, and service() reloads systemd first.
  private val clustercheckPlan: ApplyPlan =
    import Resources.*
    val socketUnit = service("clustercheck.socket")
    val script = secretFile(
      "/usr/local/bin/galera-clustercheck",
      Secret(clustercheckScript + "\n"),
      mode = "0700",
      owner = "root",
      group = "root"
    )
    val socketFile = file(
      "/etc/systemd/system/clustercheck.socket",
      """[Socket]
        |ListenStream=9200
        |Accept=yes
        |
        |[Install]
        |WantedBy=sockets.target
        |""".stripMargin,
      mode = "0644",
      owner = "root",
      group = "root"
    ).notifies(socketUnit)
    val serviceFile = file(
      "/etc/systemd/system/clustercheck@.service",
      """[Service]
        |ExecStart=/usr/local/bin/galera-clustercheck
        |StandardInput=socket
        |StandardOutput=socket
        |""".stripMargin,
      mode = "0644",
      owner = "root",
      group = "root"
    )
    ApplyPlan.orFail(
      "galera-clustercheck",
      List(
        script,
        socketFile,
        serviceFile,
        socketUnit.after(script, socketFile, serviceFile)
      )
    )

  // Symmetric across all three nodes — same reasoning as Galera's own
  // wsrep_cluster_address: every node's haproxy.cfg lists the identical
  // three backends via {{nodes.<name>.cluster_ip}} templating, so no
  // DistributeFile step is needed here either.
  //
  // Caught in real use, fixed same day, TWICE — worth being honest about
  // both rounds rather than just the final state:
  //
  // Round 1: the first version of this script ran `systemctl restart
  // haproxy` without checking whether it actually succeeded — a failed
  // restart ("control process exited with error code") was followed by
  // an unconditional `echo` that still exited 0, so the task reported
  // `success=true` while haproxy was, in fact, not running at all. Fixed
  // by checking `systemctl is-active` after restarting and `exit 1` if
  // not — that fix was correct and stayed; it's what turned the SECOND
  // real failure below into a loud, honest one instead of another silent
  // false-success.
  //
  // Round 2: with the masking bug fixed, the real error surfaced —
  // `journalctl` showed `cannot bind socket (Address already in use) for
  // [0.0.0.0:3306]`, even though `ss` confirmed mysqld was correctly
  // bound to only its own specific address (`10.10.1.20:3306`), not the
  // wildcard — meaning the bind-address fix in
  // mariadb_galera_cluster.scala, while independently reasonable, never
  // actually addressed this conflict. The real cause: on Linux, a
  // wildcard bind (`0.0.0.0:PORT`, what `bind *:3306` originally used
  // here) overlaps and conflicts with ANY already-bound specific address
  // on the same port — it's not narrowed away by the OTHER process
  // binding narrowly; the WILDCARD side is what needs to stop being
  // wildcard. This is a genuine gap in the reference guide this file was
  // built from (see header comment): that guide runs haproxy/keepalived
  // on dedicated LB nodes, never colocated with a Galera backend on the
  // same host, so this exact same-host port collision never comes up for
  // it — colocating (the user's own choice when asked) is what surfaces
  // it here.
  //
  // Fixed properly by having HAProxy bind the VIP address SPECIFICALLY
  // (`$vip:3306`/`$vip:3307`), never a wildcard — which also means
  // clients only reach HAProxy via the VIP, exactly the intended design,
  // rather than incidentally also being reachable on each node's own
  // address. Binding a specific address that isn't currently configured
  // on this node's interface (true for whichever two nodes DON'T
  // currently hold the VIP) needs the kernel's `net.ipv4.ip_nonlocal_bind`
  // — off by default — set first; without it, HAProxy would fail to
  // start on the backup nodes with "Cannot assign requested address"
  // instead. Researched before writing, not assumed:
  // https://www.cyberciti.biz/faq/linux-bind-ip-that-doesnt-exist-with-net-ipv4-ip_nonlocal_bind/
  // The sysctl is an apply description (kind sysctl), run as the task before
  // the one that writes haproxy.cfg; the file this manifest used to write
  // (99-orphera-haproxy-vip.conf) is removed once the new one is in place.
  private val nonlocalBindPlan: ApplyPlan =
    import Resources.*
    val bind = sysctl("net.ipv4.ip_nonlocal_bind", "1")
    ApplyPlan.orFail(
      "haproxy-vip-sysctl",
      List(
        bind,
        absentFile("/etc/sysctl.d/99-orphera-haproxy-vip.conf").after(bind)
      )
    )

  // The haproxy configuration, rendered on each node, as an apply description:
  // the file, then haproxy restarted if it changed (the enable and the start
  // are the service's own). It is no longer restarted when nothing changed.
  // The file also carries haproxy's Prometheus-format metrics frontend (port
  // 8404, on the node's address, the BEGIN/END block at the end): this playbook
  // writes haproxy.cfg whole, so a block that observability_extended.scala
  // appended would be removed by every re-run of this one. That playbook now
  // only checks that the endpoint answers and adds the scrape job.
  // scalafmt gives up on this template ("Search state exploded", too many interpolated parts), so it is left as written.
  // format: off
  private val haproxyPlan: ApplyPlan =
    import Resources.*
    val cfg = fileTemplate(
      "/etc/haproxy/haproxy.cfg",
      s"""global
         |    daemon
         |    # Every database and RabbitMQ connection of every OpenStack service passes through this haproxy,
         |    # each counted once here: with 256 the prod cloud filled it (Keystone's port stopped accepting and
         |    # every call through the VIP hung). Two file descriptors per session; haproxy sizes its limit itself.
         |    maxconn 8192
         |
         |defaults
         |    mode tcp
         |    timeout connect 5s
         |    timeout client 30s
         |    timeout server 30s
         |
         |listen galera_write
         |    bind $vip:${ProdSite.mysqlPort}
         |    mode tcp
         |    # A schema change on a Galera cluster can run for more than the 30 s of the defaults: HAProxy cut the
         |    # connection of Keycloak's first migration (ALTER TABLE keycloak.REALM) at 30 s, the statement still
         |    # finished in the cluster, and every later start failed with "Duplicate column name".
         |    timeout client 30m
         |    timeout server 30m
         |    option httpchk GET /
         |    http-check expect status 200
         |    default-server port 9200 inter 2s downinter 5s rise 3 fall 2 on-marked-down shutdown-sessions
         |    ${servers(ProdSite.mysqlPort, backupAfterFirst = true)}
         |
         |listen galera_read
         |    bind $vip:${ProdSite.mysqlReadPort}
         |    mode tcp
         |    balance roundrobin
         |    option httpchk GET /
         |    http-check expect status 200
         |    default-server port 9200 inter 2s downinter 5s rise 3 fall 2
         |    ${servers(ProdSite.mysqlPort)}
         |# Keystone (prod_keystone_cluster.scala): the VIP's port 5000 is passed on to the Apache of
         |# each node (its own address, port 5000), TLS untouched, so the certificate that answers is
         |# Keystone's own, valid for the VIP. Any node's Keystone can serve any request: the keys
         |# and the database are shared.
         |listen keystone_public
         |    bind $vip:${ProdSite.keystonePort}
         |    mode tcp
         |    balance roundrobin
         |    timeout client 60s
         |    timeout server 60s
         |    default-server inter 2s downinter 5s rise 3 fall 2
         |    ${servers(ProdSite.keystonePort)}
         |# Placement (prod_placement_cluster.scala): the VIP's port 8780 to the Apache of each node.
         |listen placement_api
         |    bind $vip:${ProdSite.placementPort}
         |    mode tcp
         |    balance roundrobin
         |    timeout client 60s
         |    timeout server 60s
         |    default-server inter 2s downinter 5s rise 3 fall 2
         |    ${servers(ProdSite.placementPort)}
         |# Glance (prod_glance_cluster.scala): the VIP's port 9292 to the glance-api of each node. An image
         |# upload can run for minutes, so the timeouts are long.
         |listen glance_api
         |    bind $vip:${ProdSite.glancePort}
         |    mode tcp
         |    balance roundrobin
         |    timeout client 30m
         |    timeout server 30m
         |    default-server inter 2s downinter 5s rise 3 fall 2
         |    ${servers(ProdSite.glancePort)}
         |# Cinder (prod_cinder_cluster.scala): the VIP's port 8776 to the Apache of each node.
         |listen cinder_api
         |    bind $vip:${ProdSite.cinderPort}
         |    mode tcp
         |    balance roundrobin
         |    timeout client 5m
         |    timeout server 5m
         |    default-server inter 2s downinter 5s rise 3 fall 2
         |    ${servers(ProdSite.cinderPort)}
         |# etcd (prod_etcd_cluster.scala): the VIP's port 2379 to the three members, for the locks of
         |# Cinder's volume services (tooz). A watch can sit idle, so the timeouts are long.
         |listen etcd_client
         |    bind $vip:${ProdSite.etcdClientPort}
         |    mode tcp
         |    balance roundrobin
         |    timeout client 1h
         |    timeout server 1h
         |    default-server inter 2s downinter 5s rise 3 fall 2
         |    ${servers(ProdSite.etcdClientPort)}
         |# Neutron (prod_neutron_cluster.scala): the VIP's port 9696 to the neutron-server of each node.
         |listen neutron_api
         |    bind $vip:${ProdSite.neutronPort}
         |    mode tcp
         |    balance roundrobin
         |    timeout client 5m
         |    timeout server 5m
         |    default-server inter 2s downinter 5s rise 3 fall 2
         |    ${servers(ProdSite.neutronPort)}
         |# Nova (prod_nova_cluster.scala): the VIP's port 8774 to the Apache of each node, and 6080 to the
         |# noVNC console proxy of each node (a console session is a long-lived connection).
         |listen nova_api
         |    bind $vip:${ProdSite.novaPort}
         |    mode tcp
         |    balance roundrobin
         |    timeout client 5m
         |    timeout server 5m
         |    default-server inter 2s downinter 5s rise 3 fall 2
         |    ${servers(ProdSite.novaPort)}
         |listen nova_novncproxy
         |    bind $vip:${ProdSite.novncPort}
         |    mode tcp
         |    balance source
         |    timeout client 1h
         |    timeout server 1h
         |    default-server inter 2s downinter 5s rise 3 fall 2
         |    ${servers(ProdSite.novncPort)}
         |# Designate (prod_designate_cluster.scala): the VIP's port 9001 to the designate-api of each node.
         |listen designate_api
         |    bind $vip:${ProdSite.designatePort}
         |    mode tcp
         |    balance roundrobin
         |    timeout client 5m
         |    timeout server 5m
         |    default-server inter 2s downinter 5s rise 3 fall 2
         |    ${servers(ProdSite.designatePort)}
         |# Horizon (prod_horizon_cluster.scala): the VIP's port 443 to the Apache of each node; the TLS is passed through.
         |listen horizon
         |    bind $vip:${ProdSite.horizonPort}
         |    mode tcp
         |    balance roundrobin
         |    timeout client 30m
         |    timeout server 30m
         |    default-server inter 2s downinter 5s rise 3 fall 2
         |    ${servers(ProdSite.horizonPort)}
         |# Skyline (prod_skyline_cluster.scala): the VIP's port 9999 to the nginx of each node; the TLS is passed through.
         |listen skyline
         |    bind $vip:${ProdSite.skylinePort}
         |    mode tcp
         |    balance roundrobin
         |    timeout client 30m
         |    timeout server 30m
         |    default-server inter 2s downinter 5s rise 3 fall 2
         |    ${servers(ProdSite.skylinePort)}
         |# Trove (prod_trove_cluster.scala): the VIP's port 8779 to the trove-api of each node.
         |listen trove_api
         |    bind $vip:${ProdSite.trovePort}
         |    mode tcp
         |    balance roundrobin
         |    timeout client 5m
         |    timeout server 5m
         |    default-server inter 2s downinter 5s rise 3 fall 2
         |    ${servers(ProdSite.trovePort)}
         |# Octavia (prod_octavia_cluster.scala): the VIP's port 9876 to the octavia-api of each node.
         |listen octavia_api
         |    bind $vip:${ProdSite.octaviaPort}
         |    mode tcp
         |    balance roundrobin
         |    timeout client 5m
         |    timeout server 5m
         |    default-server inter 2s downinter 5s rise 3 fall 2
         |    ${servers(ProdSite.octaviaPort)}
         |# Magnum (prod_magnum_cluster.scala): the VIP's port 9511 to the magnum-api of each node.
         |listen magnum_api
         |    bind $vip:${ProdSite.magnumPort}
         |    mode tcp
         |    balance roundrobin
         |    timeout client 5m
         |    timeout server 5m
         |    default-server inter 2s downinter 5s rise 3 fall 2
         |    ${servers(ProdSite.magnumPort)}
         |# Object storage, S3 and Swift (prod_rgw_cluster.scala): the VIP's port 8080 to the RGW daemons on the Ceph
         |# hosts (not the control nodes), TLS untouched, so the certificate that answers is RGW's own, valid for
         |# the VIP. An upload or download of a large object can run for minutes, so the timeouts are long.
         |listen rgw_api
         |    bind $vip:${ProdSite.rgwPort}
         |    mode tcp
         |    balance roundrobin
         |    timeout client 30m
         |    timeout server 30m
         |    default-server inter 2s downinter 5s rise 3 fall 2
         |    $rgwServers
         |# BEGIN orphera-prometheus-metrics
         |frontend prometheus_metrics
         |    bind {{cluster_ip}}:8404
         |    mode http
         |    http-request use-service prometheus-exporter if { path /metrics }
         |    no log
         |# END orphera-prometheus-metrics
""".stripMargin,
      mode = "0644"
    )
    val unit = service("haproxy")
    ApplyPlan.orFail("galera-haproxy", List(cfg.notifies(unit), unit))
  // format: on

  // NOT symmetric, unlike the two scripts above — priority/state differ
  // per node, so this is three separate per-host stages below rather than
  // one shared stage, same "asymmetric content needs asymmetric stages"
  // pattern as mariadb_galera_cluster.scala's bootstrap-prod0/join-others
  // split. `interface` is detected at runtime (`ip -4 route show
  // default`) rather than hardcoded as e.g. "eth0" — guessing OS-level
  // device names instead of confirming them is exactly the class of bug
  // that caused this project's real /dev/sdX incident (see CHANGELOG),
  // and there's no reason to repeat that mistake for a NIC name here when
  // detecting it is one line.
  //
  // `state MASTER` only on the highest-priority node (prod0), `BACKUP` on
  // the other two, matching the reference guide's own convention exactly
  // — some operators prefer `state BACKUP` on every node instead (letting
  // priority alone decide the election, avoiding a narrow startup-race
  // edge case where two simultaneously-booting MASTERs briefly both claim
  // the VIP), which is worth knowing about but not what this file does.
  // The first control node is MASTER with priority 101, the next 100, and so on
  // down (all BACKUP); the order is that of PROD_CONTROL_NODES.
  private def keepalivedPriorityAndState(host: String): (Int, String) =
    val i = ProdSite.controlNames.indexOf(host)
    (101 - i, if i == 0 then "MASTER" else "BACKUP")

  private def keepalivedPeers(host: String): List[String] =
    ProdSite.controlNames.filterNot(_ == host)

  private def keepalivedPlan(host: String): ApplyPlan =
    import Resources.*
    val (priority, state) = keepalivedPriorityAndState(host)
    val peerLines = keepalivedPeers(host)
      .map(p => s"        {{nodes.$p.cluster_ip}}")
      .mkString("\n")
    // `{{default_interface}}` is the interface of the node's default route, read
    // from the node; the file is rendered there with the addresses in it.
    val cfg = fileTemplate(
      "/etc/keepalived/keepalived.conf",
      s"""vrrp_script chk_haproxy {
         |    script "/usr/bin/pgrep -x haproxy"
         |    interval 2
         |    weight 4
         |}
         |
         |vrrp_instance GALERA_VIP {
         |    state $state
         |    interface {{default_interface}}
         |    virtual_router_id 61
         |    priority $priority
         |    advert_int 1
         |    unicast_src_ip {{cluster_ip}}
         |    unicast_peer {
         |$peerLines
         |    }
         |    authentication {
         |        auth_type PASS
         |        auth_pass $vrrpAuthPass
         |    }
         |    virtual_ipaddress {
         |        $vip/${ProdSite.vipPrefix}
         |    }
         |    track_script {
         |        chk_haproxy
         |    }
         |}
""".stripMargin,
      mode = "0644"
    )
    val unit = service("keepalived")
    ApplyPlan.orFail(s"galera-keepalived-$host", List(cfg.notifies(unit), unit))

  // Checked independently on EACH node (`requiredCount = 1` against three
  // candidates) — this isn't really a quorum in the usual sense (it's
  // "did keepalived's election settle on exactly one leader", not "do N
  // of M nodes agree"), but HealthCheck.Quorum's shape fits well enough:
  // it passes the moment any one node reports holding the VIP. Honest
  // limitation: this does NOT detect a split-brain double-VIP (two nodes
  // both reporting true) — it would still pass, since it only checks for
  // at least one healthy report, not exactly one. A real anti-split-brain
  // check would need to independently count how many nodes hold the VIP
  // in one pass rather than polling each node's own local view in
  // isolation, which HealthCheck.Quorum's per-node design doesn't support
  // as written.
  private val vipHeldScript = s"ip -4 addr show | grep -q '$vip/'"

  private val printVipHolderScript =
    s"""ip -4 addr show | grep -q '$vip/' && echo "this node currently holds the VIP ($vip)" || echo "VIP not held by this node""""

  // Proves the full client-facing path end-to-end — VIP -> haproxy ->
  // backend mariadb — from a node that's very likely NOT the one
  // currently holding the VIP or serving as haproxy's primary write
  // target, rather than just trusting each piece's own status output in
  // isolation. Reuses the clustercheck user (password auth, already
  // created) rather than adding a second test-only credential.
  private val vipConnectivityScript =
    s"""mariadb -h $vip -P ${ProdSite.mysqlPort} -u$clustercheckUser -p${clustercheckPassword.reveal} -N -e "SELECT CONCAT('served by ', @@hostname)""""

  // Refuses to go on if something outside the cluster already answers ARP for the
  // VIP. Seen twice in this lab: another host (kayobe1) held 10.10.1.10, so
  // some clients reached it and others reached the cluster, and the failure
  // surfaced only at the last check of this playbook as a refused connection.
  // Runs on prod0 before haproxy and keepalived are touched. The replies are
  // compared with the MACs of the three nodes' own interfaces (this node's from
  // sysfs, the other two resolved by arping their cluster addresses), so a re-run
  // while one of the nodes legitimately holds the VIP passes.
  private val nodeNamesText = ProdSite.controlNames.mkString(", ")
  // The other control nodes' addresses, for the arping (this node's own MAC comes from sysfs).
  private val peerIps =
    ProdSite.controlNames
      .drop(1)
      .map(n => s"{{nodes.$n.cluster_ip}}")
      .mkString(" ")

  private val vipFreeScript =
    s"""IFACE=$$(ip -4 route show default | awk '{print $$5; exit}')
       |MACRE='[0-9a-f]{2}(:[0-9a-f]{2}){5}'
       |ALLOWED=$$(cat /sys/class/net/$$IFACE/address)
       |for PEER in $peerIps; do
       |  ALLOWED="$$ALLOWED $$(arping -c 2 -w 4 -I $$IFACE $$PEER 2>/dev/null | grep -Eo "$$MACRE" | sort -u | xargs)"
       |done
       |FOUND=$$(arping -c 3 -w 6 -I $$IFACE $vip 2>/dev/null | grep -Eo "$$MACRE" | sort -u)
       |BAD=""
       |for M in $$FOUND; do
       |  case " $$ALLOWED " in *" $$M "*) ;; *) BAD="$$BAD $$M" ;; esac
       |done
       |if [ -n "$$BAD" ]; then
       |  echo "$vip is already answered by a device that is not one of $nodeNamesText (MAC:$$BAD; the cluster's own MACs: $$ALLOWED). Remove or re-address that device, then re-run." >&2
       |  exit 1
       |fi
       |echo "$vip is not answered by anything outside the cluster (replies from: $${FOUND:-none})"
       |""".stripMargin

  private val keepalivedStages: List[Stage] =
    ProdSite.controlNames.map { n =>
      stage(s"write-keepalived-$n", n)
        .task("write /etc/keepalived/keepalived.conf and (re)start keepalived")(
          Task.Apply(keepalivedPlan(n))
        )
        .build
    }

  private val beforeKeepalived: List[Stage] = List(
    stage("install-haproxy-keepalived", ProdSite.controlNames*)
      .task("install haproxy, keepalived")(
        Task.Install(
          packages = List("haproxy", "keepalived", "iputils-arping"),
          updateCache = true
        )
      )
      .build,

    stage("check-vip-not-in-use", ProdSite.initNode)
      .task(s"check that nothing outside the cluster answers for $vip")(
        Task.RunCommand(List("sh", "-c", vipFreeScript))
      )
      .build,

    // prod0 only — replicates to prod1/prod2 automatically via Galera, see
    // the comment above clustercheckUserPlan.
    stage("create-clustercheck-user", ProdSite.initNode)
      .task("create the clustercheck MariaDB user (replicates cluster-wide)")(
        Task.Apply(clustercheckUserPlan)
      )
      .build,

    stage("write-clustercheck-healthcheck", ProdSite.controlNames*)
      .task("install the :9200 clustercheck health-check endpoint")(
        Task.Apply(clustercheckPlan)
      )
      .build,

    stage("write-haproxy-config", ProdSite.controlNames*)
      .task("allow binding the VIP before this node holds it")(
        Task.Apply(nonlocalBindPlan)
      )
      .task("write /etc/haproxy/haproxy.cfg and (re)start haproxy")(
        Task.Apply(haproxyPlan)
      )
      .build

    // Three separate single-node stages — see keepalivedPlan's
    // own comment for why this can't be one shared stage like the two
    // above.
  )

  private val afterKeepalived: List[Stage] = List(
    stage(
      "confirm-ha-frontend",
      ProdSite.controlNames.drop(1).headOption.getOrElse(ProdSite.initNode)
    )
      .waitFor(
        HealthCheck.Quorum(
          nodes = ProdSite.controlNames,
          command = List("sh", "-c", vipHeldScript),
          requiredCount = 1,
          pollIntervalSeconds = 5,
          timeoutSeconds = 60
        )
      )
      .task("print which node currently holds the VIP")(
        Task.RunCommand(List("sh", "-c", printVipHolderScript))
      )
      .task(
        s"connect through the VIP ($vip:${ProdSite.mysqlPort}) and confirm a response"
      )(
        Task.RunCommand(List("sh", "-c", vipConnectivityScript))
      )
      .task("ha frontend confirmed")(
        Task.Debug(
          s"MariaDB Galera cluster is now fronted by haproxy+keepalived on $vip: " +
            "one node holds the VIP, haproxy routes writes to a single primary " +
            "and reads round-robin across all three, each gated on wsrep_local_state=4 (Synced)."
        )
      )
      .build
  )

  val playbook: ClusterPlaybook =
    clusterPlaybook("prod-mariadb-haproxy-keepalived")(
      (beforeKeepalived ++ keepalivedStages ++ afterKeepalived)*
    )
