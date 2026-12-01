// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Lab test of a role with no `run` for downloads and apt repositories
// (docs/TYPED-ACTIONS-PLAN.md): a file fetched from a URL and an apt repository with
// its signing key, made by the agent itself (agent 0.1.233), no `command`.
//
//   tst13  /var/lib/orphera/norun-fetch/cirros.img (a qcow2 image, checked by its
//          first bytes) and Grafana's apt repository under the names norun-grafana
//
//   orphera apply manifests/norun_fetch_lab.scala --check
//   orphera apply manifests/norun_fetch_lab.scala
//   orphera apply manifests/norun_fetch_lab.scala            (again: unchanged)
//   NORUN_MAGIC=XYZ orphera apply manifests/norun_fetch_lab.scala
//
// The third run is unchanged. The fourth expects another first four bytes, so the
// file on the node no longer passes and is fetched again, and the new file fails the
// same check: the step fails and nothing is put in place.
//
// With the role `norunfetch` (apply-fetch and apply-files, `paths` limited to the
// directory below and the apt key and sources directories):
//
//   export ORPHERA_OPERATOR=fetchtester
//   orphera apply manifests/norun_fetch_lab.scala
//   NORUN_DIR=/etc/orphera-agent orphera apply manifests/norun_fetch_lab.scala
//
// The second is refused (outside the role's paths). norun_fetch_lab_remove.scala undoes it.
object norun_fetch_lab extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List("tst13")

  private val dir =
    sys.env.getOrElse("NORUN_DIR", "/var/lib/orphera/norun-fetch")
  private val magic = sys.env.getOrElse("NORUN_MAGIC", "QFI")

  def describe(target: Node): List[ApplyResource] =
    val top = directory(dir, mode = "0755")
    val image = download(
      "the cirros image",
      "https://download.cirros-cloud.net/0.6.2/cirros-0.6.2-x86_64-disk.img",
      s"$dir/cirros.img",
      magic = magic,
      timeout = 600
    ).after(top)
    val repository = aptRepository(
      "Grafana's apt repository",
      "https://apt.grafana.com/gpg.key",
      "/etc/apt/keyrings/norun-grafana.gpg",
      "/etc/apt/sources.list.d/norun-grafana.list",
      "https://apt.grafana.com stable main",
      offers = "grafana",
      update = true
    )
    List(top, image, repository)
