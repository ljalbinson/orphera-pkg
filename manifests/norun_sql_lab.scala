// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Lab test of a role with no `run` for MariaDB (docs/TYPED-ACTIONS-PLAN.md): a database
// with its owner and a user on its own (a monitoring account, as the exporter and
// clustercheck users are), made by the agent itself (agent 0.1.234), no `command`.
//
//   tst3  database norun_db, owner norun_owner, monitoring user norun_mon (SELECT, PROCESS)
//
//   orphera apply manifests/norun_sql_lab.scala --check
//   orphera apply manifests/norun_sql_lab.scala
//   orphera apply manifests/norun_sql_lab.scala            (again: unchanged)
//   NORUN_PRIV=SHOW\ VIEW orphera apply manifests/norun_sql_lab.scala
//
// The third run is unchanged. The fourth asks for other privileges for the monitoring
// user, so its grants differ and the user is made again with them.
//
// With the role `norunsql` (apply-database only):
//
//   export ORPHERA_OPERATOR=sqltester
//   orphera apply manifests/norun_sql_lab.scala
//
// norun_sql_lab_remove.scala undoes it.
object norun_sql_lab extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List("tst3")

  private val privilege = sys.env.getOrElse("NORUN_PRIV", "SELECT")

  def describe(target: Node): List[ApplyResource] =
    List(
      sqlDatabase(
        "norun database",
        List("norun_db"),
        "norun_owner",
        Secret("norun-owner-pw"),
        "10.10.5.100"
      ),
      sqlUser(
        "norun monitor",
        "norun_mon",
        Secret("norun-mon-pw"),
        List("%"),
        List("PROCESS", privilege)
      )
    )
