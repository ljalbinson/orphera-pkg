// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import scala.util.Try

/** Checks for the prod site file reader (`ProdSite`): the file format, the node
  * lists, and that the repository's own `config/prod-site.env` has every value
  * the manifests ask for (a missing key would otherwise show only when a
  * manifest is applied). Run with
  * `sbt "orchestrator/Test/runMain orphera.orchestrator.ProdSiteCheck"`.
  */
object ProdSiteCheck:
  private var failures = 0
  private var passes = 0
  private val verbose = sys.env.contains("CHECK_VERBOSE")

  private def check(name: String, ok: Boolean, detail: => String = ""): Unit =
    if ok then
      passes += 1
      if verbose then println(s"PASS: $name")
    else
      failures += 1
      println(s"FAIL: $name $detail")

  def main(args: Array[String]): Unit =
    val text =
      """# a comment
        |
        |PROD_VIP=10.10.1.10
        |PROD_NAME="quoted value"
        |PROD_LIST="a b  c"
        |""".stripMargin
    val parsed = ProdSite.parse(text)
    check(
      "plain, quoted and list values parse",
      parsed == Right(
        Map(
          "PROD_VIP" -> "10.10.1.10",
          "PROD_NAME" -> "quoted value",
          "PROD_LIST" -> "a b  c"
        )
      ),
      parsed.toString
    )
    check(
      "a list value is split into words",
      ProdSite.words("a b  c") == List("a", "b", "c")
    )
    check(
      "comments and blank lines are ignored",
      ProdSite.parse("# x\n\n  # y\n") == Right(Map.empty)
    )
    check(
      "a duplicate key is an error",
      ProdSite.parse("PROD_A=1\nPROD_A=2\n").left.exists(_.contains("twice"))
    )
    check(
      "a line that is not KEY=VALUE is an error",
      ProdSite.parse("PROD_A=1\nnot a line\n").left.exists(_.contains("line 2"))
    )
    check(
      "a $ in a value is an error",
      ProdSite.parse("PROD_A=$HOME\n").isLeft
    )
    check(
      "a backtick in a value is an error",
      ProdSite.parse("PROD_A=`id`\n").isLeft
    )
    check(
      "a lower-case key is an error",
      ProdSite.parse("prod_a=1\n").isLeft
    )

    check(
      "a node list keeps its order",
      ProdSite.nodeList("K", "b=10.0.0.2 a=10.0.0.1") ==
        Right(List(("b", "10.0.0.2"), ("a", "10.0.0.1")))
    )
    check(
      "a node without an address is an error",
      ProdSite.nodeList("K", "a=10.0.0.1 b").isLeft
    )
    check(
      "a node with an empty address is an error",
      ProdSite.nodeList("K", "a=").isLeft
    )
    check(
      "an empty node list is an error",
      ProdSite.nodeList("K", "  ").isLeft
    )
    check(
      "a node named twice is an error",
      ProdSite.nodeList("K", "a=1.1.1.1 a=2.2.2.2").isLeft
    )

    // The repository's own file: every value the manifests read is there and sane.
    val repoFile = java.nio.file.Paths.get("config", ProdSite.DefaultFile)
    if java.nio.file.Files.isReadable(repoFile) then
      val repo = Try(java.nio.file.Files.readString(repoFile)).toOption
        .map(ProdSite.parse)
      check(
        "config/prod-site.env parses",
        repo.exists(_.isRight),
        repo.toString
      )
      val values: Map[String, String] = repo.flatMap(_.toOption).getOrElse(Map.empty)
      val portKeys = values.keys.filter(_.startsWith("PROD_PORT_")).toList
      check("the site file has ports", portKeys.size >= 10, portKeys.toString)
      check(
        "every port is a port number",
        portKeys.forall(k =>
          values(k).toIntOption.exists(p => p > 0 && p < 65536)
        ),
        portKeys.filterNot(k => values(k).toIntOption.exists(_ > 0)).toString
      )
      val nodeKeys = List("PROD_CONTROL_NODES", "PROD_COMPUTE_NODES")
      check(
        "control and compute node lists are valid and share no node",
        nodeKeys.forall(k =>
          values.get(k).exists(v => ProdSite.nodeList(k, v).isRight)
        ) && {
          val all = nodeKeys.flatMap(k =>
            values.get(k).toList.flatMap(v => ProdSite.nodeList(k, v).toOption.toList.flatten)
          )
          all.map(_._1).distinct.size == all.size &&
          all.map(_._2).distinct.size == all.size
        }
      )
      check(
        "the init node is a control node",
        values
          .get("PROD_INIT_NODE")
          .exists(n =>
            values
              .get("PROD_CONTROL_NODES")
              .exists(v => ProdSite.words(v).exists(_.startsWith(n + "=")))
          )
      )
      // Reading through the accessors, as a manifest does: a missing key throws here.
      val accessors: List[(String, () => Any)] = List(
        "vip" -> (() => ProdSite.vip),
        "vipName" -> (() => ProdSite.vipName),
        "vipPrefix" -> (() => ProdSite.vipPrefix),
        "domain" -> (() => ProdSite.domain),
        "zone" -> (() => ProdSite.zone),
        "controlNodes" -> (() => ProdSite.controlNodes),
        "computeNodes" -> (() => ProdSite.computeNodes),
        "initNode" -> (() => ProdSite.initNode),
        "controlProviderNic" -> (() => ProdSite.controlProviderNic),
        "computeProviderNic" -> (() => ProdSite.computeProviderNic),
        "providerBridge" -> (() => ProdSite.providerBridge),
        "physnet" -> (() => ProdSite.physnet),
        "providerNetwork" -> (() => ProdSite.providerNetwork),
        "providerCidr" -> (() => ProdSite.providerCidr),
        "providerGateway" -> (() => ProdSite.providerGateway),
        "providerPool" -> (() => ProdSite.providerPool),
        "dnsServers" -> (() => ProdSite.dnsServers),
        "zoneSecondaries" -> (() => ProdSite.zoneSecondaries),
        "zoneEmail" -> (() => ProdSite.zoneEmail),
        "kollaRegistry" -> (() => ProdSite.kollaRegistry),
        "kollaCache" -> (() => ProdSite.kollaCache),
        "mysqlPort" -> (() => ProdSite.mysqlPort),
        "mysqlReadPort" -> (() => ProdSite.mysqlReadPort),
        "keystonePort" -> (() => ProdSite.keystonePort),
        "placementPort" -> (() => ProdSite.placementPort),
        "glancePort" -> (() => ProdSite.glancePort),
        "cinderPort" -> (() => ProdSite.cinderPort),
        "neutronPort" -> (() => ProdSite.neutronPort),
        "novaPort" -> (() => ProdSite.novaPort),
        "novncPort" -> (() => ProdSite.novncPort),
        "designatePort" -> (() => ProdSite.designatePort),
        "etcdClientPort" -> (() => ProdSite.etcdClientPort),
        "etcdPeerPort" -> (() => ProdSite.etcdPeerPort),
        "memcachedPort" -> (() => ProdSite.memcachedPort),
        "rabbitPort" -> (() => ProdSite.rabbitPort),
        "dnsPort" -> (() => ProdSite.dnsPort),
        "mdnsPort" -> (() => ProdSite.mdnsPort),
        "rndcPort" -> (() => ProdSite.rndcPort),
        "keystoneUrl" -> (() => ProdSite.keystoneUrl),
        "rabbitUser" -> (() => ProdSite.rabbitUser),
        "galeraCluster" -> (() => ProdSite.galeraCluster),
        "cephAdminNode" -> (() => ProdSite.cephAdminNode),
        "cephMons" -> (() => ProdSite.cephMons),
        "cephVolumesPool" -> (() => ProdSite.cephVolumesPool),
        "cephImagesPool" -> (() => ProdSite.cephImagesPool),
        "cephCinderUser" -> (() => ProdSite.cephCinderUser),
        "cephGlanceUser" -> (() => ProdSite.cephGlanceUser),
        "rbdSecretUuid" -> (() => ProdSite.rbdSecretUuid)
      )
      accessors.foreach { (name, get) =>
        val r = Try(get())
        check(s"ProdSite.$name reads", r.isSuccess, r.failed.toOption.map(_.getMessage).getOrElse(""))
      }
      check(
        "the zone ends with a dot and the keystone URL has the VIP",
        Try(ProdSite.zone.endsWith(".") && ProdSite.keystoneUrl.contains(ProdSite.vip)).getOrElse(false)
      )
    else println("note: config/prod-site.env not found from here; the repository file was not checked")

    if failures > 0 then
      println(s"ProdSiteCheck: $failures FAILED, $passes passed")
      sys.exit(1)
    else println(s"ProdSiteCheck: all $passes checks passed")
