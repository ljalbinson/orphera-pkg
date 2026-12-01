// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Undoes norun_sql_lab.scala: drops its database and both users (see there).
object norun_sql_lab_remove extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List("tst3")

  def describe(target: Node): List[ApplyResource] =
    List(
      absentSqlDatabase("norun database", List("norun_db"), "norun_owner"),
      absentSqlDatabase("norun monitor", List("norun_db"), "norun_mon")
    )
