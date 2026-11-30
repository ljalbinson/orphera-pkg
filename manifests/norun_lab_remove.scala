// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Undoes norun_lab.scala, again with no `command`: the scratch database, vhost,
// Keystone user and service, and image.
//
//   orphera apply manifests/norun_lab_remove.scala --check
//   orphera apply manifests/norun_lab_remove.scala
object norun_lab_remove extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List("tst3", "tst6", "tst10")

  def describe(target: Node): List[ApplyResource] =
    target.name match
      case "tst3" =>
        List(
          absentSqlDatabase(
            "drop the norun scratch database and user",
            List("norun"),
            "norun"
          )
        )
      case "tst10" =>
        List(
          absentRabbitAccount(
            "remove the norun scratch vhost and user",
            "norun",
            "norun"
          )
        )
      case _ =>
        val unregistered = absentKeystoneEntries(
          "remove the norun scratch user and service from Keystone",
          "norun",
          List("norun"),
          "https://tst6.ljalbinson.com:5000",
          Secrets.secret("keystone/admin"),
          "/etc/kolla/keystone-ca/ca.crt"
        )
        List(
          unregistered,
          absentContainerImage(
            "remove the scratch test image",
            "quay.io/libpod/alpine:latest"
          ).after(unregistered)
        )
