// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Removes what norun_fetch_lab.scala made, with no `command` either.
object norun_fetch_lab_remove extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List("tst13")

  def describe(target: Node): List[ApplyResource] =
    List(
      absentDirectory("/var/lib/orphera/norun-fetch", recursive = true),
      absentFile("/etc/apt/sources.list.d/norun-grafana.list"),
      absentFile("/etc/apt/keyrings/norun-grafana.gpg")
    )
