// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// A PostgreSQL cluster with Patroni on Rocky 9: pg0, pg1 and pg2 (inventory.yaml, group postgres). Each node runs
//   - etcd, the three of them one cluster (the store Patroni keeps the leader key and the cluster settings in),
//   - Patroni, which starts and stops PostgreSQL 16 and elects the primary,
//   - PostgreSQL 16 from the PGDG repository (never started by systemd itself: Patroni does that).
// One node is the primary and the other two stream from it. Clients reach the primary through haproxy and a
// floating address: manifests/pg_haproxy_keepalived.scala (port 5000 the primary, 5001 the replicas).
//
// What it makes on every node:
//   - EPEL and CRB, the PGDG repository (the packages postgresql16-server, postgresql16-contrib, patroni and
//     patroni-etcd), the distribution's own postgresql module switched off
//   - etcd (a release binary, as etcd_cluster.scala does) as a three-node cluster with static bootstrap, no TLS
//   - /etc/patroni/patroni.yml (owner postgres, mode 0600: it holds the database passwords) and the unit patroni.service
//   - firewalld: 5432 (PostgreSQL), 8008 (Patroni's REST API), 2379-2380 (etcd)
//   - the services etcd and patroni, enabled and running
// The three nodes are applied at the same time, which etcd needs (its first start waits for a quorum).
// The first Patroni to get the leader key makes the database (initdb) and the others copy it (pg_basebackup).
//
// Secrets (made on first use in the secret store, `orphera secrets init`): pg/postgres, the password of the database
// user postgres, and pg/replicator, the password of the replication user (the prefix pg can be changed with
// PG_SECRET_PREFIX). Neither appears in a plan or a diff.
//
// A changed Patroni configuration or unit is NOT applied by a restart (a restart of Patroni on every node at once
// would stop the cluster). Reload one node at a time: patronictl -c /etc/patroni/patroni.yml reload pgcluster
// (the settings in `bootstrap` are only read when the cluster is first made; change a running cluster with
// patronictl edit-config). The pg_hba rules are of that kind too.
//
//   orphera apply manifests/pg_cluster.scala --check
//   orphera apply manifests/pg_cluster.scala
//   orphera apply manifests/pg_cluster.scala        # a second run changes nothing
//   orphera apply manifests/pg_haproxy_keepalived.scala
//
// Test with manifests/test_pg.sh. Not compiled or run where this was written; the PGDG package names, the Patroni
// binary path (/usr/bin/patroni) and the repository RPM address are from the PGDG documentation, not confirmed
// on the nodes.
//
// Settings: config/pg-site.env (the file PG_SITE names), or the same names in the environment, which win:
// PG_NODES (default pg0 pg1 pg2), PG_MAJOR (default 16), PG_CLUSTER (the Patroni scope, default
// pgcluster), PG_NETWORK (the network that may connect, in pg_hba.conf, default 10.10.1.0/24), PG_SHARED_BUFFERS
// (default 1GB), PG_SECRET_PREFIX (default pg), ETCD_VERSION (default v3.5.21).
object pg_cluster extends OrpheraApply:
  import Resources.*

  // config/pg-site.env (or the file $PG_SITE names), shared with the other pg manifest and the test; a variable
  // of the same name in the environment wins, and a key the file does not have takes the default given here.
  private val site = SiteFile.load("pg-site.env", "PG_SITE")
  private def env(key: String, default: String): String =
    sys.env
      .get(key)
      .map(_.trim)
      .filter(_.nonEmpty)
      .orElse(site.get(key).map(_.trim).filter(_.nonEmpty))
      .getOrElse(default)

  private val allNodes =
    env("PG_NODES", "pg0 pg1 pg2").split("[ ,]+").toList.filter(_.nonEmpty)
  private val major = env("PG_MAJOR", "16")
  private val scope = env("PG_CLUSTER", "pgcluster")
  private val sharedBuffers = env("PG_SHARED_BUFFERS", "1GB")
  private val etcdVersion = env("ETCD_VERSION", "v3.5.21")
  private val network = env("PG_NETWORK", "10.10.1.0/24")
  private val secretPrefix = env("PG_SECRET_PREFIX", "pg")
  require(
    network.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}/[0-9]{1,2}"),
    s"PG_NETWORK must be an IPv4 network such as 10.10.1.0/24, not '$network'"
  )

  private val dataDir = s"/var/lib/pgsql/$major/data"
  private val binDir = s"/usr/pgsql-$major/bin"
  private val repoRpm =
    "https://download.postgresql.org/pub/repos/yum/reporpms/EL-9-x86_64/pgdg-redhat-repo-latest.noarch.rpm"

  override def nodes: List[String] = allNodes

  // The passwords go into a YAML file between double quotes: only characters that need no escaping.
  private def plain(name: String): Secret =
    val s = Secrets.secret(name)
    require(
      s.reveal.matches("[A-Za-z0-9_.-]+"),
      s"the secret $name has characters that Patroni's YAML file does not take unquoted; use letters, digits, _ . -"
    )
    s
  private val postgresPassword = plain(s"$secretPrefix/postgres")
  private val replicatorPassword = plain(s"$secretPrefix/replicator")

  private def nodeVar(node: String, key: String): String =
    Inventory.varsFor(node).getOrElse(key, "").trim

  // The etcd unit. Rendered on the node: {{node_name}} and {{cluster_ip}} are its own, the three addresses of the
  // initial cluster are the same text everywhere.
  private def etcdUnit: String =
    val cluster = allNodes
      .map(n => s"$n=http://{{nodes.$n.cluster_ip}}:2380")
      .mkString(",")
    s"""[Unit]
       |Description=etcd (the store of the Patroni cluster $scope)
       |After=network-online.target
       |Wants=network-online.target
       |
       |[Service]
       |Type=notify
       |User=etcd
       |ExecStart=/usr/local/bin/etcd --name {{node_name}} --data-dir /var/lib/etcd --listen-peer-urls http://{{cluster_ip}}:2380 --listen-client-urls http://{{cluster_ip}}:2379,http://127.0.0.1:2379 --advertise-client-urls http://{{cluster_ip}}:2379 --initial-advertise-peer-urls http://{{cluster_ip}}:2380 --initial-cluster $cluster --initial-cluster-state new --initial-cluster-token $scope
       |Restart=on-failure
       |RestartSec=5
       |LimitNOFILE=65536
       |
       |[Install]
       |WantedBy=multi-user.target
       |""".stripMargin

  private def patroniConfig: String =
    val etcdHosts =
      allNodes.map(n => s"{{nodes.$n.cluster_ip}}:2379").mkString(",")
    s"""# Managed by orphera (manifests/pg_cluster.scala): changes made here are undone.
       |scope: $scope
       |name: {{node_name}}
       |
       |restapi:
       |  listen: 0.0.0.0:8008
       |  connect_address: {{cluster_ip}}:8008
       |
       |etcd3:
       |  hosts: $etcdHosts
       |
       |bootstrap:
       |  dcs:
       |    ttl: 30
       |    loop_wait: 10
       |    retry_timeout: 10
       |    maximum_lag_on_failover: 1048576
       |    postgresql:
       |      use_pg_rewind: true
       |      use_slots: true
       |      parameters:
       |        wal_level: replica
       |        hot_standby: "on"
       |        max_wal_senders: 10
       |        max_replication_slots: 10
       |        wal_log_hints: "on"
       |        password_encryption: scram-sha-256
       |        shared_buffers: $sharedBuffers
       |  initdb:
       |    - encoding: UTF8
       |    - data-checksums
       |  pg_hba:
       |    - local all all peer
       |    - host replication replicator 127.0.0.1/32 scram-sha-256
       |    - host replication replicator $network scram-sha-256
       |    - host all all 127.0.0.1/32 scram-sha-256
       |    - host all all $network scram-sha-256
       |
       |postgresql:
       |  listen: 0.0.0.0:5432
       |  connect_address: {{cluster_ip}}:5432
       |  data_dir: $dataDir
       |  bin_dir: $binDir
       |  pgpass: /var/lib/pgsql/.pgpass-patroni
       |  authentication:
       |    superuser:
       |      username: postgres
       |      password: "${postgresPassword.reveal}"
       |    replication:
       |      username: replicator
       |      password: "${replicatorPassword.reveal}"
       |
       |tags:
       |  nofailover: false
       |  noloadbalance: false
       |  clonefrom: false
       |  nosync: false
       |""".stripMargin

  private val patroniUnit =
    s"""# Managed by orphera (manifests/pg_cluster.scala).
       |[Unit]
       |Description=Patroni (PostgreSQL high availability, cluster $scope)
       |After=network-online.target etcd.service
       |Wants=network-online.target
       |
       |[Service]
       |Type=simple
       |User=postgres
       |Group=postgres
       |ExecStart=/usr/bin/patroni /etc/patroni/patroni.yml
       |ExecReload=/bin/kill -s HUP $$MAINPID
       |KillMode=process
       |TimeoutSec=60
       |Restart=on-failure
       |RestartSec=10
       |
       |[Install]
       |WantedBy=multi-user.target
       |""".stripMargin

  def describe(target: Node): List[ApplyResource] =
    val ips = allNodes.map(nodeVar(_, "cluster_ip"))
    require(
      ips.forall(_.nonEmpty),
      "every PostgreSQL node needs a cluster_ip in inventory.yaml"
    )

    // Repositories and packages.
    val epel = pkg("epel-release")
    val crb = command(
      "enable the CRB repository",
      "crb enable",
      unless = "dnf repolist --enabled 2>/dev/null | grep -qE '^crb( |$)'",
      timeout = 180
    ).after(epel)
    val pgdg = command(
      "add the PGDG repository",
      s"dnf install -y $repoRpm",
      unless = "rpm -q pgdg-redhat-repo >/dev/null 2>&1",
      timeout = 300
    )
    // The distribution's own PostgreSQL module would hide the PGDG packages of the same names.
    val module = command(
      "switch off the distribution's postgresql module",
      "dnf -qy module disable postgresql",
      unless =
        "dnf -q module list --disabled postgresql 2>/dev/null | grep -q '^postgresql[[:space:]]'",
      timeout = 180
    ).after(pgdg)
    val server = pkg(s"postgresql$major-server").after(module)
    val contrib = pkg(s"postgresql$major-contrib").after(module)
    val patroniPkg = pkg("patroni").after(module, crb)
    val patroniEtcd = pkg("patroni-etcd").after(module, crb)
    val tools = pkg("tar")

    // etcd.
    val etcdUser = user("etcd", system = true, shell = "/sbin/nologin")
    val etcdBinaries = archiveFiles(
      "the etcd binaries",
      s"https://github.com/etcd-io/etcd/releases/download/$etcdVersion/etcd-$etcdVersion-linux-amd64.tar.gz",
      List(
        s"etcd-$etcdVersion-linux-amd64/etcd" -> "/usr/local/bin/etcd",
        s"etcd-$etcdVersion-linux-amd64/etcdctl" -> "/usr/local/bin/etcdctl"
      )
    ).after(tools)
    val etcdData =
      directory("/var/lib/etcd", "0700", "etcd", "etcd").after(etcdUser)
    val etcdUnitFile = fileTemplate(
      "/etc/systemd/system/etcd.service",
      etcdUnit,
      mode = "0644",
      owner = "root",
      group = "root"
    )

    // Patroni. The postgres user and its home come with the PostgreSQL package.
    val confDir =
      directory("/etc/patroni", "0750", "postgres", "postgres").after(server)
    val config = fileTemplate(
      "/etc/patroni/patroni.yml",
      patroniConfig,
      mode = "0600",
      owner = "postgres",
      group = "postgres",
      secret = true
    ).after(confDir)
    val unit = file(
      "/etc/systemd/system/patroni.service",
      patroniUnit,
      mode = "0644",
      owner = "root",
      group = "root"
    )
    val ports = command(
      "open the PostgreSQL, Patroni and etcd ports in firewalld",
      "firewall-cmd -q --permanent --add-port=5432/tcp --add-port=8008/tcp --add-port=2379-2380/tcp && firewall-cmd -q --reload",
      unless =
        "! systemctl is-active -q firewalld || { firewall-cmd --permanent --query-port=5432/tcp && firewall-cmd --permanent --query-port=8008/tcp && firewall-cmd --permanent --query-port=2379-2380/tcp; } >/dev/null 2>&1",
      timeout = 60
    )

    val etcd = service("etcd")
      .after(etcdBinaries, etcdData, etcdUnitFile, ports)
    val patroni = service("patroni")
      .after(etcd, server, contrib, patroniPkg, patroniEtcd, config, unit)

    List(
      epel,
      crb,
      pgdg,
      module,
      server,
      contrib,
      patroniPkg,
      patroniEtcd,
      tools,
      etcdUser,
      etcdBinaries,
      etcdData,
      etcdUnitFile,
      confDir,
      config,
      unit,
      ports,
      etcd,
      patroni
    )
