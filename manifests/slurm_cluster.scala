// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// A Slurm cluster on Rocky Linux 9, as an `orphera apply` description (docs/APPLY-DESIGN.md):
//
//   lu0        controller: slurmctld, slurmdbd and its MariaDB (the accounting database)
//   lu1-lu3    compute nodes: slurmd
//
// Each node's role is its `slurm_role` var in inventory.yaml (controller or compute); the nodes are
// SLURM_NODES (default lu0 lu1 lu2 lu3). Every node gets the same munge key and the same slurm.conf.
//
//   - EPEL (epel-release) and the CRB repository, the slurm and munge users with fixed ids (the same
//     on every node), the packages
//   - munge: /etc/munge/munge.key (secret, 0400) and the service
//   - /etc/slurm/slurm.conf and cgroup.conf, and the directories and log files
//   - the controller: MariaDB with the slurm_acct_db database and the `slurm` user (sqlDatabase),
//     slurmdbd.conf (secret, 0600), slurmdbd, then slurmctld
//   - the compute nodes: slurmd
//   - ports 6817-6819/tcp opened when firewalld is active
//
// A change to a config file restarts only the service that reads it.
//
// Secrets (`orphera secrets`; made on first use): slurm/db (the database password) and
// slurm/munge-key (the munge key is its SHA-256, 64 hex characters: munge needs at least 32 bytes).
//
//   orphera apply manifests/slurm_cluster.scala --check
//   orphera apply manifests/slurm_cluster.scala
//   orphera apply manifests/slurm_cluster.scala        # a second run changes nothing
//
// Test with manifests/test_slurm.sh. Not compiled or run where this was written.
//
// Shared storage: every node mounts the Lustre file system (LNet on tcp0 on the interface that holds
// its cluster_ip, the lustre module, `lustreMount`) at /mnt/<fsname>, so a job sees the same paths on
// every node. The Lustre client packages and kernel are not installed here: run
// `orphera playbook manifests/lustre_cluster_script.scala` first (the lu nodes are in its default
// LUSTRE_CLIENTS). SLURM_SHARED=none leaves Lustre out.
//
// Environment: SLURM_NODES (nodes of the cluster), SLURM_CLUSTER (name, default lu),
// SLURM_CPUS (default 4) and SLURM_MEMORY (MB the compute nodes offer, default 7000: a VM with
// 8192 MB has less than that to give, and a node that offers more than it has is drained),
// SLURM_SHARED (default lfs0, the Lustre file system to mount; none for no shared storage) and
// LUSTRE_MGS (the node with the MGT, default tst43).
object slurm_cluster extends OrpheraApply:
  import Resources.*

  private def env(key: String, default: String): String =
    sys.env.get(key).map(_.trim).filter(_.nonEmpty).getOrElse(default)

  private val allNodes =
    env("SLURM_NODES", "lu0 lu1 lu2 lu3")
      .split("[ ,]+")
      .toList
      .filter(_.nonEmpty)
  private val cluster = env("SLURM_CLUSTER", "lu")
  private val cpus = env("SLURM_CPUS", "4")
  private val memory = env("SLURM_MEMORY", "7000")
  private val shared = env("SLURM_SHARED", "lfs0")
  private val mgs = env("LUSTRE_MGS", "tst43")

  override def nodes: List[String] = allNodes

  private def nodeVar(node: String, key: String): String =
    Inventory.varsFor(node).getOrElse(key, "").trim

  private def withRole(role: String): List[String] =
    allNodes.filter(nodeVar(_, "slurm_role") == role)

  private val dbPassword = Secrets.secret("slurm/db")
  private val mungeKey: Secret =
    val digest = java.security.MessageDigest
      .getInstance("SHA-256")
      .digest(Secrets.get("slurm/munge-key").getBytes("UTF-8"))
    val key = Secret(digest.map(b => f"${b & 0xff}%02x").mkString)
    Secrets.register(key.reveal)
    key

  // The same on every node.
  private def slurmConf(controller: String, compute: List[String]): String =
    val names = compute.mkString(",")
    s"""# Managed by orphera (manifests/slurm_cluster.scala): changes made here are undone.
       |ClusterName=$cluster
       |SlurmctldHost=$controller
       |AuthType=auth/munge
       |MpiDefault=none
       |ProctrackType=proctrack/cgroup
       |TaskPlugin=task/cgroup,task/affinity
       |ReturnToService=1
       |SlurmUser=slurm
       |SlurmctldPidFile=/run/slurmctld.pid
       |SlurmdPidFile=/run/slurmd.pid
       |SlurmdSpoolDir=/var/spool/slurmd
       |StateSaveLocation=/var/spool/slurmctld
       |SlurmctldLogFile=/var/log/slurm/slurmctld.log
       |SlurmdLogFile=/var/log/slurm/slurmd.log
       |SchedulerType=sched/backfill
       |SelectType=select/cons_tres
       |SelectTypeParameters=CR_Core_Memory
       |AccountingStorageType=accounting_storage/slurmdbd
       |AccountingStorageHost=$controller
       |JobAcctGatherType=jobacct_gather/cgroup
       |NodeName=$names CPUs=$cpus RealMemory=$memory State=UNKNOWN
       |PartitionName=main Nodes=$names Default=YES MaxTime=INFINITE State=UP
       |""".stripMargin

  private val cgroupConf =
    """# Managed by orphera (manifests/slurm_cluster.scala).
      |ConstrainCores=yes
      |ConstrainRAMSpace=yes
      |""".stripMargin

  private val slurmdbdConf = (password: Secret) =>
    Secret(s"""# Managed by orphera (manifests/slurm_cluster.scala).
              |AuthType=auth/munge
              |DbdHost=localhost
              |SlurmUser=slurm
              |LogFile=/var/log/slurm/slurmdbd.log
              |PidFile=/run/slurmdbd.pid
              |StorageType=accounting_storage/mysql
              |StorageHost=localhost
              |StorageUser=slurm
              |StoragePass=${password.reveal}
              |StorageLoc=slurm_acct_db
              |""".stripMargin)

  // What slurmdbd wants of the database server (it refuses to start with smaller values).
  private val mariadbConf =
    """# Managed by orphera (manifests/slurm_cluster.scala): the settings slurmdbd asks for.
      |[mysqld]
      |innodb_buffer_pool_size=1024M
      |innodb_log_file_size=64M
      |innodb_lock_wait_timeout=900
      |""".stripMargin

  def describe(target: Node): List[ApplyResource] =
    val controllers = withRole("controller")
    val compute = withRole("compute")
    require(
      controllers.size == 1,
      s"exactly one node must have slurm_role controller, found: ${controllers.mkString(", ")}"
    )
    require(compute.nonEmpty, "no node has slurm_role compute")
    val role = nodeVar(target.name, "slurm_role")
    require(
      role == "controller" || role == "compute",
      s"${target.name}: slurm_role must be controller or compute, not '$role'"
    )
    val controller = controllers.headOption.getOrElse("")

    // Repositories, users and the packages every node has. Resources are immutable, so each is
    // built once here, with what it waits for and notifies, and the list at the end holds that copy.
    val epel = pkg("epel-release")
    val crb = command(
      "enable the CRB repository",
      "crb enable",
      unless = "dnf repolist --enabled 2>/dev/null | grep -qE '^crb( |$)'",
      timeout = 180
    ).after(epel)
    val mungeGroup = group("munge", gid = 980, system = true)
    val slurmGroup = group("slurm", gid = 981, system = true)
    val mungeUser = user(
      "munge",
      uid = 980,
      group = "munge",
      home = "/var/lib/munge",
      shell = "/sbin/nologin",
      system = true
    ).after(mungeGroup)
    val slurmUser = user(
      "slurm",
      uid = 981,
      group = "slurm",
      home = "/var/lib/slurm",
      shell = "/sbin/nologin",
      system = true
    ).after(slurmGroup)
    val mungePkg = pkg("munge").after(mungeUser, crb)
    val slurmPkg = pkg("slurm").after(slurmUser, mungePkg)

    val mungeService = service("munge")
    val key = secretFile(
      "/etc/munge/munge.key",
      mungeKey,
      mode = "0400",
      owner = "munge",
      group = "munge"
    ).after(mungePkg).notifies(mungeService)
    val mungeRunning = mungeService.after(key)

    val logDir =
      directory("/var/log/slurm", "0755", "slurm", "slurm").after(slurmPkg)
    val ports = command(
      "open the Slurm ports in firewalld",
      "firewall-cmd -q --permanent --add-port=6817-6819/tcp && firewall-cmd -q --reload",
      // Nothing to do without firewalld, or when the ports are already open.
      unless =
        "! systemctl is-active -q firewalld || firewall-cmd --permanent --query-port=6817-6819/tcp >/dev/null 2>&1",
      timeout = 60
    )

    // The two config files every node reads, notifying the daemon that reads them.
    def confFiles(daemon: ApplyResource): List[ApplyResource] =
      List(
        file(
          "/etc/slurm/slurm.conf",
          slurmConf(controller, compute),
          mode = "0644",
          owner = "root",
          group = "root"
        ).after(slurmPkg).notifies(daemon),
        file(
          "/etc/slurm/cgroup.conf",
          cgroupConf,
          mode = "0644",
          owner = "root",
          group = "root"
        ).after(slurmPkg).notifies(daemon)
      )

    // The shared Lustre file system: LNet, the module, the mount.
    val sharedStorage: List[ApplyResource] =
      if shared == "none" then Nil
      else
        val ip = nodeVar(target.name, "cluster_ip")
        val mgsIp = nodeVar(mgs, "cluster_ip")
        require(
          ip.nonEmpty,
          s"${target.name} has no cluster_ip in inventory.yaml"
        )
        require(
          mgsIp.nonEmpty,
          s"$mgs (LUSTRE_MGS) has no cluster_ip in inventory.yaml"
        )
        val lnet = lnetConfig("tcp0", ip)
        val module = kernelModule("lustre", persist = false).after(lnet)
        val mount =
          lustreMount(s"/mnt/$shared", s"$mgsIp@tcp", shared).after(module)
        List(lnet, module, mount)

    val common = sharedStorage ++ List(
      epel,
      crb,
      mungeGroup,
      slurmGroup,
      mungeUser,
      slurmUser,
      mungePkg,
      slurmPkg,
      key,
      mungeRunning,
      logDir,
      ports
    )

    if role == "controller" then
      val mariadbPkg = pkg("mariadb-server").after(crb)
      val mariadbService = service("mariadb")
      val dbConf = file(
        "/etc/my.cnf.d/slurm.cnf",
        mariadbConf,
        mode = "0644",
        owner = "root",
        group = "root"
      ).after(mariadbPkg).notifies(mariadbService)
      val mariadbRunning = mariadbService.after(mariadbPkg, dbConf)
      val db = sqlDatabase(
        "the slurm_acct_db database and the slurm user",
        List("slurm_acct_db"),
        "slurm",
        dbPassword,
        "127.0.0.1"
      ).after(mariadbRunning)

      val dbdPkg = pkg("slurm-slurmdbd").after(slurmPkg)
      val dbdService = service("slurmdbd")
      val dbdConfFile = secretFile(
        "/etc/slurm/slurmdbd.conf",
        slurmdbdConf(dbPassword),
        mode = "0600",
        owner = "slurm",
        group = "slurm"
      ).after(dbdPkg).notifies(dbdService)
      val dbdRunning =
        dbdService.after(dbdPkg, dbdConfFile, db, logDir, mungeRunning)

      val ctldPkg = pkg("slurm-slurmctld").after(slurmPkg)
      val ctldService = service("slurmctld")
      val ctldConf = confFiles(ctldService)
      val stateDir = directory("/var/spool/slurmctld", "0755", "slurm", "slurm")
        .after(slurmPkg)
      val ctldRunning = ctldService.after(
        (List(ctldPkg, stateDir, logDir, dbdRunning, mungeRunning) ++ ctldConf)*
      )
      common ++ List(
        mariadbPkg,
        dbConf,
        mariadbRunning,
        db,
        dbdPkg,
        dbdConfFile,
        dbdRunning,
        ctldPkg,
        stateDir
      ) ++ ctldConf :+ ctldRunning
    else
      val slurmdPkg = pkg("slurm-slurmd").after(slurmPkg)
      val slurmdService = service("slurmd")
      val slurmdConf = confFiles(slurmdService)
      val spool = directory("/var/spool/slurmd", "0755", "root", "root")
        .after(slurmPkg)
      val slurmdRunning = slurmdService.after(
        (List(slurmdPkg, spool, logDir, mungeRunning) ++ slurmdConf)*
      )
      common ++ List(slurmdPkg, spool) ++ slurmdConf :+ slurmdRunning
