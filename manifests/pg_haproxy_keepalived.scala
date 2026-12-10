// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// How clients reach the PostgreSQL cluster of pg_cluster.scala: haproxy on each of the three nodes and a floating
// address (keepalived, VRRP) that one of them holds.
//
//   <VIP>:5000   the primary: haproxy asks Patroni's REST API on each node (GET /primary on 8008, which answers 200
//                only on the leader) and sends every connection to the node that does. After a switchover or a
//                failover the new leader is found within a few seconds and the connections to the old one are cut.
//   <VIP>:5001   the replicas, round robin (GET /replica answers 200 on a running replica); read-only use.
//
// The VIP follows haproxy, not the database: any node's haproxy reaches the primary, so the address only has to be
// somewhere a working haproxy is. keepalived runs a check (`pgrep -x haproxy`): a node whose haproxy stopped lowers
// its priority by the check's weight and gives the address to the next. The first node of PG_NODES has the highest
// priority (101), the next 100, the next 99; every node starts as BACKUP, so priority alone decides.
//
// What it makes on every node: the packages haproxy and keepalived, /etc/haproxy/haproxy.cfg,
// /etc/keepalived/keepalived.conf, the SELinux setting haproxy needs to reach the nodes' ports (haproxy_connect_any),
// the firewalld ports 5000-5001/tcp and the VRRP protocol, and the two services.
//
// The VRRP password (secret pg/vrrp, or <PG_SECRET_PREFIX>/vrrp; the first 8 characters are used) is only a guard against a stray VRRP speaker
// on the segment. A changed configuration restarts that node's haproxy or keepalived (one node's restart is
// covered by the others).
//
//   orphera apply manifests/pg_haproxy_keepalived.scala --check
//   orphera apply manifests/pg_haproxy_keepalived.scala
//
// Test with manifests/test_pg.sh. Not compiled or run where this was written.
//
// Settings: config/pg-site.env (the file PG_SITE names), or the same names in the environment, which win:
// PG_NODES (default pg0 pg1 pg2), PG_VIP (default 10.10.1.63), PG_NETWORK (the network the VIP is on,
// default 10.10.1.0/24: only its prefix length is used, for the VIP's mask), PG_VRID (the VRRP router id, default
// 63), PG_SECRET_PREFIX (default pg).
object pg_haproxy_keepalived extends OrpheraApply:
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
  private val vip = env("PG_VIP", "10.10.1.63")
  private val routerId = env("PG_VRID", "63")
  private val secretPrefix = env("PG_SECRET_PREFIX", "pg")
  private val network = env("PG_NETWORK", "10.10.1.0/24")
  require(
    network.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}/[0-9]{1,2}"),
    s"PG_NETWORK must be an IPv4 network such as 10.10.1.0/24, not '$network'"
  )
  private val prefixLength = network.substring(network.indexOf('/') + 1)

  // VRRP "PASS" authentication is plain text on the wire and keepalived uses only the first 8 characters of it.
  private val vrrpAuthPass =
    val v = Secrets.get(s"$secretPrefix/vrrp").take(8)
    Secrets.register(v)
    v

  override def nodes: List[String] = allNodes

  private def haproxyConfig: String =
    def servers: String =
      allNodes
        .map(n => s"    server $n {{nodes.$n.cluster_ip}}:5432 check port 8008")
        .mkString("\n")
    s"""# Managed by orphera (manifests/pg_haproxy_keepalived.scala): changes made here are undone.
       |global
       |    maxconn 1000
       |
       |defaults
       |    mode tcp
       |    timeout connect 5s
       |    timeout client 30m
       |    timeout server 30m
       |    timeout check 3s
       |
       |listen pg_primary
       |    bind *:5000
       |    option httpchk GET /primary
       |    http-check expect status 200
       |    default-server inter 2s fall 3 rise 2 on-marked-down shutdown-sessions
       |$servers
       |
       |listen pg_replicas
       |    bind *:5001
       |    balance roundrobin
       |    option httpchk GET /replica
       |    http-check expect status 200
       |    default-server inter 2s fall 3 rise 2 on-marked-down shutdown-sessions
       |$servers
       |""".stripMargin

  private def keepalivedConfig(node: String): String =
    val index = allNodes.indexOf(node)
    val priority = 101 - index
    val peers = allNodes
      .filterNot(_ == node)
      .map(n => s"        {{nodes.$n.cluster_ip}}")
      .mkString("\n")
    // {{default_interface}} is the interface of the node's default route, read from the node.
    s"""# Managed by orphera (manifests/pg_haproxy_keepalived.scala): changes made here are undone.
       |vrrp_script chk_haproxy {
       |    script "/usr/bin/pgrep -x haproxy"
       |    interval 2
       |    weight 4
       |}
       |
       |vrrp_instance PG_VIP {
       |    state BACKUP
       |    interface {{default_interface}}
       |    virtual_router_id $routerId
       |    priority $priority
       |    advert_int 1
       |    unicast_src_ip {{cluster_ip}}
       |    unicast_peer {
       |$peers
       |    }
       |    authentication {
       |        auth_type PASS
       |        auth_pass $vrrpAuthPass
       |    }
       |    virtual_ipaddress {
       |        $vip/$prefixLength
       |    }
       |    track_script {
       |        chk_haproxy
       |    }
       |}
       |""".stripMargin

  def describe(target: Node): List[ApplyResource] =
    require(
      allNodes.contains(target.name),
      s"${target.name} is not one of the PostgreSQL nodes ($allNodes)"
    )
    val haproxyPkg = pkg("haproxy")
    val keepalivedPkg = pkg("keepalived")
    // haproxy may connect to ports other than its own and bind the two it listens on.
    val selinux = command(
      "let haproxy use the PostgreSQL and Patroni ports (SELinux)",
      "setsebool -P haproxy_connect_any on",
      unless =
        "! command -v getsebool >/dev/null || ! selinuxenabled || getsebool haproxy_connect_any | grep -q 'on$'",
      timeout = 120
    ).after(haproxyPkg)
    val ports = command(
      "open the client ports and VRRP in firewalld",
      "firewall-cmd -q --permanent --add-port=5000-5001/tcp --add-protocol=vrrp && firewall-cmd -q --reload",
      unless =
        "! systemctl is-active -q firewalld || { firewall-cmd --permanent --query-port=5000-5001/tcp && firewall-cmd --permanent --query-protocol=vrrp; } >/dev/null 2>&1",
      timeout = 60
    )
    val haproxy = service("haproxy")
    val keepalived = service("keepalived")
    val haproxyConf = fileTemplate(
      "/etc/haproxy/haproxy.cfg",
      haproxyConfig,
      mode = "0644",
      owner = "root",
      group = "root"
    ).after(haproxyPkg).notifies(haproxy)
    val keepalivedConf = fileTemplate(
      "/etc/keepalived/keepalived.conf",
      keepalivedConfig(target.name),
      mode = "0644",
      owner = "root",
      group = "root"
    ).after(keepalivedPkg).notifies(keepalived)

    List(
      haproxyPkg,
      keepalivedPkg,
      selinux,
      ports,
      haproxyConf,
      keepalivedConf,
      haproxy.after(selinux, ports, haproxyConf),
      keepalived.after(ports, keepalivedConf, haproxy)
    )
