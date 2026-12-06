// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Rotates the Galera SST password of the prod cluster (secret prod/galera/sst) on the running nodes, as a
// declarative description (OrpheraApply, docs/APPLY-DESIGN.md). The password is used only by a node that joins
// by a full state transfer (wsrep_sst_method=mariabackup), but three places hold it, and nothing else changes
// them once the cluster runs: the sst_user account (prod_mariadb_galera_cluster.scala only creates it IF NOT
// EXISTS), the wsrep_sst_auth line of /etc/mysql/mariadb.conf.d/60-galera.cnf, and the value the running
// server holds. This changes all three, without restarting MariaDB.
//
//   cp -p ~/.config/orphera/secrets.age ~/.config/orphera/secrets.age.bak-$(date +%Y%m%d-%H%M%S)
//   orphera secrets rm prod/galera/sst
//   orphera secrets generate prod/galera/sst
//   orphera apply manifests/prod_galera_rotate_sst.scala --check
//   orphera apply manifests/prod_galera_rotate_sst.scala
//
// On each control node, in this order:
//   1. prod0 only: ALTER USER 'sst_user'@'%' to the new password (Galera replicates it to the others). Done
//      when a login as sst_user with the new password, to the node's own address, already works.
//   2. every node: the wsrep_sst_auth line of 60-galera.cnf is the new one, so that a restart or a reboot
//      reads it. Nothing else in the file is touched.
//   3. every node: SET GLOBAL wsrep_sst_auth, so that the running server (the donor of a later state
//      transfer) uses it now. The server keeps no readable copy of this value, so the step notes the hash of
//      the password in /var/lib/orphera/galera-sst.stamp and is done when the stamp is the new one.
//
// The nodes run in parallel, so another node can reach step 2 or 3 a moment before prod0 has done step 1;
// that matters only if a node is joining by a state transfer at that very moment. Run it when none is. If
// step 3 fails (a MariaDB that does not allow the variable to be set at run time says so), the account and
// the files are already new: restart the nodes one at a time, with a full cluster in between
// (`systemctl restart mariadb`, then wait for wsrep_cluster_size 3 on prod0).
//
// The password is made of letters and digits, so it is safe in the shell and in SQL. It is a registered
// secret: masked in this tool's output and log, but in the arguments of the commands on the node while they
// run, as in the playbooks.
object prod_galera_rotate_sst extends OrpheraApply:
  /** The prod cloud's names, addresses and ports: config/prod-site.env, which
    * utils/prod-*.sh read too.
    */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def controlNodes: List[(String, String)] = site.nodes("PROD_CONTROL_NODES")
    def controlNames: List[String] = controlNodes.map(_._1)

    /** The node that does the one-writer steps. */
    def initNode: String =
      site
        .get("PROD_INIT_NODE")
        .getOrElse(controlNames.headOption.getOrElse(""))

  import Resources.*

  override def nodes: List[String] = ProdSite.controlNames

  private val initNode = ProdSite.initNode
  private val members = ProdSite.controlNodes.toMap
  private val sstPassword = Secrets.secret("prod/galera/sst")

  // Keep in step with prod_mariadb_galera_cluster.scala.
  private val galeraConfig = "/etc/mysql/mariadb.conf.d/60-galera.cnf"
  private val stampFile = "/var/lib/orphera/galera-sst.stamp"

  def describe(target: Node): List[ApplyResource] =
    val pw = sstPassword.reveal
    val ip = members.apply(target.name)
    val stamp = Resource.sha256(pw)
    val authLine = s"""wsrep_sst_auth="sst_user:$pw""""

    val account: Option[ApplyResource] =
      if target.name == initNode then
        Some(
          command(
            "set the sst_user password on the cluster (replicates to the other nodes)",
            s"""mariadb -N -e "ALTER USER 'sst_user'@'%' IDENTIFIED BY '$pw'; FLUSH PRIVILEGES;"""",
            unless =
              s"mariadb -h $ip -usst_user -p'$pw' -N -e 'SELECT 1' >/dev/null 2>&1",
            timeout = 60
          )
        )
      else None

    val configLine = command(
      s"the wsrep_sst_auth line of $galeraConfig",
      s"""sed -i 's/^wsrep_sst_auth=.*/$authLine/' $galeraConfig && grep -qxF '$authLine' $galeraConfig""",
      unless = s"grep -qxF '$authLine' $galeraConfig",
      timeout = 30
    ).after(account.toList*)

    val running = command(
      "load the new sst password into the running server",
      s"""mariadb -N -e "SET GLOBAL wsrep_sst_auth='sst_user:$pw'" && mkdir -p /var/lib/orphera && echo $stamp > $stampFile""",
      unless = s"""[ "$$(cat $stampFile 2>/dev/null)" = "$stamp" ]""",
      timeout = 60
    ).after(configLine)

    account.toList ++ List(configLine, running)
