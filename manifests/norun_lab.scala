// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Lab test of a role with no `run` (docs/TYPED-ACTIONS-PLAN.md): one scratch
// entry of each kind that is now a typed agent call, on the node that holds it,
// and no `command` anywhere, so the operator's role needs only
// apply-database, apply-rabbit, apply-containers and apply-keystone.
//
//   tst3   a database `norun` and its user (apply-database)
//   tst10  a vhost `norun` and its user (apply-rabbit)
//   tst6   an image (apply-containers); a Keystone user `norun` with a service
//          of type `norun` and its endpoints (apply-keystone)
//
//   orphera apply manifests/norun_lab.scala --check
//   orphera apply manifests/norun_lab.scala
//
// norun_lab_remove.scala undoes it. Test-only passwords, as in the other lab
// descriptions.
object norun_lab extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List("tst3", "tst6", "tst10")

  private val password = Secret("norun-test-password")

  def describe(target: Node): List[ApplyResource] =
    target.name match
      case "tst3" =>
        List(
          sqlDatabase(
            "the norun scratch database and user",
            List("norun"),
            "norun",
            password,
            "10.10.5.100"
          )
        )
      case "tst10" =>
        List(
          rabbitAccount(
            "the norun scratch vhost and user",
            "norun",
            "norun",
            password
          )
        )
      case _ =>
        List(
          pullImages(
            "pull the scratch test image",
            List("quay.io/libpod/alpine:latest"),
            hint = "the image in norun_lab.scala",
            timeout = 300
          ),
          keystoneEntries(
            "register the norun scratch user and service in Keystone",
            "norun",
            password,
            List(
              KeystoneService(
                "norun",
                "norun",
                "http://tst6.ljalbinson.com:9999/v1"
              )
            ),
            "https://tst6.ljalbinson.com:5000",
            Secrets.secret("keystone/admin"),
            "/etc/kolla/keystone-ca/ca.crt"
          )
        )
