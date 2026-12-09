// SPDX-License-Identifier: Apache-2.0

import cats.effect.IO

import orphera.orchestrator.*

// A rolling restart of the Kafka cluster that kafka_cluster.scala builds: one node at a time, in the order of
// KAFKA_NODES, each restarted and then waited for until it answers on 9092 and no partition in the cluster is
// under-replicated, before the next node is touched. This is how a changed server.properties or unit file
// (which `orphera apply manifests/kafka_cluster.scala` writes but does not restart for) takes effect without
// losing the quorum or a partition's min.insync.replicas. (It is not how a cluster is switched between PLAINTEXT
// and TLS: see kafka_cluster.scala.) The Kafka tools get /etc/kafka/client.properties, which says which protocol. A node that does not come back in time stops the run,
// naming it, with the nodes after it untouched.
//
//   orphera apply manifests/kafka_cluster.scala
//   orphera playbook manifests/kafka_rolling_restart.scala
//
// Environment: KAFKA_NODES (default kf0 kf1 kf2).
//
// Not compiled or run where this was written.
object kafka_rolling_restart extends OrpheraScript:

  private val allNodes =
    sys.env
      .get("KAFKA_NODES")
      .map(_.trim)
      .filter(_.nonEmpty)
      .getOrElse("kf0 kf1 kf2")
      .split("[ ,]+")
      .toList
      .filter(_.nonEmpty)

  private def nodeVar(node: String, key: String): String =
    Inventory.varsFor(node).getOrElse(key, "").trim

  // Waits for this node's broker to answer, then for no under-replicated partitions anywhere.
  private def waitScript(ip: String): String =
    s"""fail() { echo "FAILED: $$(hostname -s): $$*"; exit 1; }
       |B=/opt/kafka/bin
       |C=/etc/kafka/client.properties
       |for i in $$(seq 1 60); do
       |  timeout 15 $$B/kafka-broker-api-versions.sh --bootstrap-server $ip:9092 --command-config $$C >/dev/null 2>&1 && break
       |  [ "$$i" = 60 ] && fail "the broker does not answer on $ip:9092 after 5 minutes"
       |  sleep 5
       |done
       |for i in $$(seq 1 60); do
       |  n=$$(timeout 30 $$B/kafka-topics.sh --bootstrap-server $ip:9092 --command-config $$C --describe --under-replicated-partitions 2>/dev/null | grep -c 'Partition:')
       |  [ "$$n" = 0 ] && { echo "$$(hostname -s): back, no under-replicated partitions"; exit 0; }
       |  echo "$$(hostname -s): $$n partition(s) still under-replicated"
       |  sleep 5
       |done
       |fail "partitions are still under-replicated after 5 minutes"""".stripMargin

  def script(using orphera: Orphera): IO[Unit] =
    val missing = allNodes.filter(nodeVar(_, "cluster_ip").isEmpty)
    for
      _ <- IO.raiseUnless(missing.isEmpty)(
        new IllegalStateException(
          s"inventory.yaml: no cluster_ip for ${missing.mkString(", ")}"
        )
      )
      // One node at a time: the next starts only when the one before is back and in sync.
      _ <- allNodes.foldLeft(IO.unit) { (before, name) =>
        before >> orphera
          .nodes(name)
          .each { node =>
            node.sh(
              s"restart kafka on $name",
              "systemctl restart kafka",
              300
            ) >>
              node.sh(
                s"wait for $name to be back and in sync",
                waitScript(nodeVar(name, "cluster_ip")),
                400
              )
          }
          .void
      }
    yield ()
