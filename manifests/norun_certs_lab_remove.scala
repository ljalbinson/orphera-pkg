// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Removes what norun_certs_lab.scala made, with no `command` either. A lab CA that was put in the
// system trust store (NORUN_TRUST=true) is removed from the anchors directory; the bundle is
// rebuilt by the next update-ca-certificates on the node.
object norun_certs_lab_remove extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List("tst13")

  def describe(target: Node): List[ApplyResource] =
    val dir = absentDirectory("/var/lib/orphera/norun-certs", recursive = true)
    val anchor = absentFile("/usr/local/share/ca-certificates/norun-lab-ca.crt")
    List(dir, anchor)
