// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Lab test of the typed container calls (apply-containers), pull half: pulls
// one small image onto tst6. Nothing else on the node is touched.
//
//   orphera apply container_kinds_pull.scala --check
//   orphera apply container_kinds_pull.scala
//
// A second run changes nothing, because the node already has the image.
// container_kinds_remove.scala undoes it.
object container_kinds_pull extends OrpheraApply:
  import Resources.*

  private val image = "quay.io/libpod/alpine:latest"

  override def nodes: List[String] = List("tst6")

  def describe(target: Node): List[ApplyResource] =
    List(
      pullImages(
        "pull the scratch test image",
        List(image),
        hint = "the image in container_kinds_pull.scala",
        timeout = 300
      )
    )
