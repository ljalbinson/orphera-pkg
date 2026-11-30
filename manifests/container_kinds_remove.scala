// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Lab test of the typed container calls (apply-containers), remove half:
// removes the container `orphera-scratch` and then the image
// container_kinds_pull.scala pulled, on tst6. Nothing else on the node is
// touched.
//
//   orphera apply container_kinds_remove.scala --check
//   orphera apply container_kinds_remove.scala
//
// Each step does something only while the container or the image is there, so
// a second run changes nothing.
object container_kinds_remove extends OrpheraApply:
  import Resources.*

  private val image = "quay.io/libpod/alpine:latest"
  private val scratch = "orphera-scratch"

  override def nodes: List[String] = List("tst6")

  def describe(target: Node): List[ApplyResource] =
    val stopped = absentContainerUnits(Nil, List(scratch))
    stopped ++ List(
      absentContainerImage("remove the scratch test image", image)
        .after(stopped*)
    )
