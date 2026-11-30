// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Lab test of a role with no `run` for the Glance kind (docs/TYPED-ACTIONS-PLAN.md):
// a small raw image uploaded from a file on the node, and no `command` anywhere.
//
//   tst23  the file /var/lib/orphera/norun-image/norun.img and the image
//          `norun-image` (raw, tags norun and lab) made from it
//
//   orphera apply manifests/norun_image_lab.scala --check
//   orphera apply manifests/norun_image_lab.scala
//   orphera apply manifests/norun_image_lab.scala            (again: unchanged)
//   NORUN_PROP=none orphera apply manifests/norun_image_lab.scala
//   NORUN_REPLACE=true orphera apply manifests/norun_image_lab.scala
//
// The third run is unchanged, the fourth replaces the image because a property
// differs, the fifth uploads again whatever Glance holds.
//
// With the role `norunimage` (apply-openstack only, `paths` limited to
// /var/lib/orphera/norun-image/), which cannot write the file:
//
//   NORUN_IMAGE_ONLY=true orphera apply manifests/norun_image_lab.scala
//   NORUN_IMAGE_ONLY=true NORUN_FILE=/etc/hostname orphera apply manifests/norun_image_lab.scala
//
// The first makes the image from the file already there; the second is refused
// (permission denied for the path) before anything is read or uploaded.
// norun_image_lab_remove.scala undoes it.
object norun_image_lab extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List("tst23")

  private val dir = "/var/lib/orphera/norun-image"
  private val imageFile = sys.env.getOrElse("NORUN_FILE", s"$dir/norun.img")
  private val prop = sys.env.getOrElse("NORUN_PROP", "virtio")
  private val replace = sys.env.get("NORUN_REPLACE").contains("true")
  private val imageOnly = sys.env.get("NORUN_IMAGE_ONLY").contains("true")

  def describe(target: Node): List[ApplyResource] =
    val keystone = "https://tst6.ljalbinson.com:5000"
    val admin = Secrets.secret("keystone/admin")
    val ca = "/etc/kolla/magnum-ca/ca.crt"
    val folder = directory(dir, mode = "0755")
    val source = file(s"$dir/norun.img", "orphera norun lab image\n", "0644")
    val image = openstackImage(
      "the norun scratch image",
      "norun-image",
      imageFile,
      keystone,
      admin,
      ca,
      tags = List("norun", "lab"),
      properties = Map("hw_rng_model" -> prop),
      diskFormat = "raw",
      replace = replace
    )
    if imageOnly then List(image)
    else List(folder, source, image.after(source))
