// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.ClusterPlaybookDsl.*

/** A harmless cluster playbook for trying `orphera apply --check` on tst3 and
  * tst4.
  */
object check_demo extends OrpheraClusterPlaybook:

  val playbook: ClusterPlaybook =
    clusterPlaybook("check-demo")(
      stage("write-a-file", "tst3")
        .task("write the marker")(
          Task.WriteFile(
            "check demo\n",
            "/tmp/orphera-check-demo",
            "root",
            "root",
            420
          )
        )
        .task("remember the hostname")(
          Task.RunCommand(List("hostname"), 30, "demo_host")
        )
        .task("say it")(Task.Debug("host is {{demo_host}}"))
        .build,
      stage("second-node", "tst4")
        .task("run a command")(
          Task.RunCommand(List("sh", "-c", "touch /tmp/orphera-check-demo-2"))
        )
        .build
    )
