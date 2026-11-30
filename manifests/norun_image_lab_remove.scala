// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Removes what norun_image_lab.scala made, with no `command` either.
object norun_image_lab_remove extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List("tst23")

  def describe(target: Node): List[ApplyResource] =
    val image = absentOpenstackImage(
      "the norun scratch image",
      "norun-image",
      "https://tst6.ljalbinson.com:5000",
      Secrets.secret("keystone/admin"),
      "/etc/kolla/magnum-ca/ca.crt",
      tags = List("norun", "lab")
    )
    List(
      image,
      absentDirectory("/var/lib/orphera/norun-image", recursive = true)
        .after(image)
    )
