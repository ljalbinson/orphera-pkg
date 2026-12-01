// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Removes what norun_certs_lab.scala made, with no `command` either. A lab CA that was put in the
// system trust store (NORUN_TRUST=true) is taken out of it by the agent (absentTrustedCa,
// agent 0.1.235): the anchor is removed and the bundle is rebuilt fresh.
object norun_certs_lab_remove extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List("tst13")

  def describe(target: Node): List[ApplyResource] =
    val dir = absentDirectory("/var/lib/orphera/norun-certs", recursive = true)
    val anchor =
      absentTrustedCa("the lab CA is not trusted", name = "norun-lab-ca")
    List(dir, anchor)
