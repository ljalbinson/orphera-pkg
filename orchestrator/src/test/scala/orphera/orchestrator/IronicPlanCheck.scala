// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import IronicPlan.{Bmc, Image, Seen, Step, Wanted}

/** Checks the rules of IronicPlan against the table of docs/IRONIC-DESIGN.md,
  * section 6: every observed state, with and without the flags. Pure: nothing
  * is reached. Run with
  * `sbt "orchestrator/Test/runMain orphera.orchestrator.IronicPlanCheck"`.
  */
object IronicPlanCheck:
  private var failures = 0
  private var passes = 0

  private def check(name: String, ok: Boolean, detail: => String = ""): Unit =
    if ok then passes += 1
    else
      failures += 1
      println(s"FAIL: $name $detail")

  private val bmc = Bmc("10.10.1.11", 6230, "admin", Secret("pw"))
  private val image = Image(
    "http://10.10.4.10:8080/images/rocky.qcow2",
    "4f88f4209de50813d8054ab97309e7169a580206a0c4ea04f375d36c4846d50e"
  )
  private val w = Wanted("irt0", bmc, "uefi", "52:54:00:0a:04:51", image, "{}")

  /** A node of `w`, settled in `state`, as Ironic shows one Orphera made. */
  private def seen(state: String): Seen =
    Seen(
      provisionState = state,
      targetState = "",
      maintenance = false,
      fault = "",
      lastError = "",
      imageSource = if state == "active" then image.url else "",
      imageSha256 = if state == "active" then image.sha256 else "",
      macs = Set("52:54:00:0a:04:51"),
      bmcAddress = "10.10.1.11",
      bmcPort = 6230,
      bmcUsername = "admin",
      bootMode = "uefi"
    )

  private def names(r: Either[String, List[Step]]): String =
    r.fold(e => s"Left($e)", _.map(_.summary).mkString("; "))

  private def is(r: Either[String, List[Step]], want: List[Step]): Boolean =
    r == Right(want)

  private def refused(r: Either[String, List[Step]], part: String): Boolean =
    r.left.exists(_.contains(part))

  def main(args: Array[String]): Unit =
    // absent -> create, port, manage, provide (and deploy)
    val fresh = IronicPlan.steps(w, None, redeploy = false)
    check(
      "a node Ironic does not have is enrolled, made available and deployed",
      is(
        fresh,
        List(
          Step.Create(w),
          Step.AddPort("irt0", w.pxeMac),
          Step.Manage("irt0"),
          Step.Provide("irt0"),
          Step.Deploy(w)
        )
      ),
      names(fresh)
    )
    val enrollOnly =
      IronicPlan.steps(w.copy(deploy = false), None, redeploy = false)
    check(
      "enroll only: no deploy",
      enrollOnly.exists(s =>
        !s.exists { case _: Step.Deploy => true; case _ => false }
      ) &&
        enrollOnly.exists(_.lastOption.contains(Step.Provide("irt0"))),
      names(enrollOnly)
    )
    // enroll / manageable / available
    check(
      "enroll: manage, provide, deploy",
      is(
        IronicPlan.steps(w, Some(seen("enroll")), false),
        List(Step.Manage("irt0"), Step.Provide("irt0"), Step.Deploy(w))
      ),
      names(IronicPlan.steps(w, Some(seen("enroll")), false))
    )
    check(
      "manageable: provide, deploy",
      is(
        IronicPlan.steps(w, Some(seen("manageable")), false),
        List(Step.Provide("irt0"), Step.Deploy(w))
      )
    )
    check(
      "available: deploy",
      is(
        IronicPlan.steps(w, Some(seen("available")), false),
        List(Step.Deploy(w))
      )
    )
    check(
      "available, enroll only: nothing",
      is(
        IronicPlan
          .steps(w.copy(deploy = false), Some(seen("available")), false),
        Nil
      )
    )
    // active, same image -> nothing
    check(
      "active with the wanted image: nothing",
      is(IronicPlan.steps(w, Some(seen("active")), false), Nil)
    )
    check(
      "the checksum compares without regard to case",
      is(
        IronicPlan.steps(
          w,
          Some(seen("active").copy(imageSha256 = image.sha256.toUpperCase)),
          false
        ),
        Nil
      )
    )
    // active, different image -> drift, nothing done; with the flag, undeploy and deploy
    val other = seen("active").copy(
      imageSource = "http://10.10.4.10:8080/images/noble.img",
      imageSha256 =
        "04e8f2461a16a44e78a370284471f29616cdd9baf1893df25807b71f985b6c94"
    )
    val drift = IronicPlan.steps(w, Some(other), redeploy = false)
    check(
      "active with another image: drift reported, nothing done",
      refused(drift, "is deployed with noble.img") && refused(
        drift,
        IronicPlan.RedeployFlag
      ),
      names(drift)
    )
    check(
      "active with the same file but another checksum is drift too",
      refused(
        IronicPlan
          .steps(w, Some(seen("active").copy(imageSha256 = "0" * 64)), false),
        "is deployed with"
      )
    )
    check(
      "active with another image and the flag: undeploy, deploy",
      is(
        IronicPlan.steps(w, Some(other), redeploy = true),
        List(Step.Undeploy("irt0"), Step.Deploy(w))
      )
    )
    check(
      "active, enroll only: left deployed",
      is(IronicPlan.steps(w.copy(deploy = false), Some(other), false), Nil)
    )
    // deploy failed / error -> reported; with the flag, undeploy and deploy
    val failed =
      seen("deploy failed").copy(lastError = "Image checksum mismatch")
    val leftFailed = IronicPlan.steps(w, Some(failed), false)
    check(
      "deploy failed: reported with Ironic's error, nothing done",
      refused(leftFailed, "deploy failed") && refused(
        leftFailed,
        "Image checksum mismatch"
      ),
      names(leftFailed)
    )
    check(
      "deploy failed with the flag: undeploy, deploy",
      is(
        IronicPlan.steps(w, Some(failed), true),
        List(Step.Undeploy("irt0"), Step.Deploy(w))
      )
    )
    check(
      "error with the flag: undeploy, deploy",
      is(
        IronicPlan.steps(w, Some(seen("error")), true),
        List(Step.Undeploy("irt0"), Step.Deploy(w))
      )
    )
    check(
      "clean failed: left to a person, even with the flag",
      refused(
        IronicPlan.steps(w, Some(seen("clean failed")), true),
        "does not handle"
      )
    )
    // busy -> reported
    val busy = IronicPlan.steps(
      w,
      Some(seen("wait call-back").copy(targetState = "active")),
      true
    )
    check(
      "busy: reported, nothing done, even with the flag",
      refused(busy, "is busy: wait call-back, heading for active"),
      names(busy)
    )
    // maintenance
    val powerFault =
      seen("active").copy(maintenance = true, fault = "power failure")
    check(
      "maintenance after power failures is lifted",
      is(
        IronicPlan.steps(w, Some(powerFault), false),
        List(Step.ClearMaintenance("irt0"))
      )
    )
    check(
      "maintenance after power failures, available: lifted, then deploy",
      is(
        IronicPlan.steps(
          w,
          Some(
            seen("available").copy(maintenance = true, fault = "power failure")
          ),
          false
        ),
        List(Step.ClearMaintenance("irt0"), Step.Deploy(w))
      )
    )
    check(
      "maintenance a person set: left to them",
      refused(
        IronicPlan
          .steps(w, Some(seen("active").copy(maintenance = true)), true),
        "which a person set"
      )
    )
    // repairs
    check(
      "a missing port is added",
      is(
        IronicPlan.steps(w, Some(seen("active").copy(macs = Set.empty)), false),
        List(Step.AddPort("irt0", w.pxeMac))
      )
    )
    check(
      "a port MAC in upper case is the same port",
      is(
        IronicPlan.steps(
          w.copy(pxeMac = "52:54:00:0A:04:51"),
          Some(seen("active")),
          false
        ),
        Nil
      )
    )
    check(
      "a changed BMC port is set again, without a redeploy",
      is(
        IronicPlan.steps(w, Some(seen("active").copy(bmcPort = 6231)), false),
        List(Step.SetBmc(w))
      )
    )
    check(
      "a changed boot mode is set again",
      is(
        IronicPlan
          .steps(w, Some(seen("available").copy(bootMode = "bios")), false),
        List(Step.SetBmc(w), Step.Deploy(w))
      )
    )
    check(
      "an unknown state is left to a person",
      refused(IronicPlan.steps(w, Some(seen("rescue")), true), "'rescue'")
    )
    // nodes no config names
    check("no other nodes: nothing", is(IronicPlan.others(Nil, false), Nil))
    val strays = List("old0" -> "active", "old1" -> "available")
    check(
      "other nodes: reported, nothing done",
      refused(
        IronicPlan.others(strays, false),
        "old0 (active), old1 (available)"
      ) &&
        refused(IronicPlan.others(strays, false), IronicPlan.DeleteFlag)
    )
    check(
      "other nodes with the flag: a deployed one is undeployed, then each removed",
      is(
        IronicPlan.others(strays, true),
        List(Step.Undeploy("old0"), Step.Delete("old0"), Step.Delete("old1"))
      )
    )
    check(
      "a step's summary names the image file, not its URL",
      Step.Deploy(w).summary == "deploy irt0 with rocky.qcow2"
    )
    // What the agent reads, as the apply engine takes it.
    val read = Map(
      "exists" -> "yes",
      "provision_state" -> "active",
      "target_provision_state" -> "",
      "maintenance" -> "false",
      "image_source" -> image.url,
      "image_sha256" -> image.sha256,
      "macs" -> "52:54:00:0a:04:51, 52:54:00:0a:04:99",
      "ipmi_address" -> "10.10.1.11",
      "ipmi_port" -> "6230",
      "ipmi_username" -> "admin",
      "boot_mode" -> "uefi"
    )
    val parsed = Apply.ironicSeen(read)
    check(
      "a read node is parsed, its MACs split and trimmed",
      parsed.exists(
        _.exists(s =>
          s.macs == Set(
            "52:54:00:0a:04:51",
            "52:54:00:0a:04:99"
          ) && s.bmcPort == 6230
        )
      ),
      parsed.toString
    )
    check(
      "a parsed node that is as wanted needs nothing",
      parsed.flatMap(IronicPlan.steps(w, _, false)) == Right(Nil)
    )
    check(
      "exists=no is no node",
      Apply.ironicSeen(Map("exists" -> "no")) == Right(None)
    )
    check(
      "a read without exists is refused",
      Apply.ironicSeen(Map.empty).isLeft
    )
    check(
      "the others are parsed",
      Apply.ironicOthersSeen("old0:active, old1:enroll,") == List(
        "old0" -> "active",
        "old1" -> "enroll"
      )
    )
    // The resource and its read.
    val node =
      Resources.ironicNode(w, "http://127.0.0.1:6385", "ironic", Secret("api"))
    check(
      "an ironic_node is read by the agent with the node's name and Ironic's access",
      Apply
        .probe(node)
        .contains(
          Apply.Probe(
            "ironic_node",
            "irt0",
            "",
            Map(
              "url" -> "http://127.0.0.1:6385",
              "user" -> "ironic",
              "password" -> "api"
            )
          )
        ),
      Apply.probe(node).toString
    )
    val others = Resources.ironicOthers(
      List("irt0", "irt1"),
      "http://127.0.0.1:6385",
      "ironic",
      Secret("api")
    )
    check(
      "the others are read with the names to leave out",
      Apply
        .probe(others)
        .exists(p => p.kind == "ironic_others" && p.target == "irt0,irt1")
    )
    def refusedBuild(f: => Any): Boolean =
      scala.util.Try(f).isFailure
    check(
      "a resource with a malformed MAC, boot mode or image is refused when it is made",
      refusedBuild(
        Resources.ironicNode(
          w.copy(pxeMac = "52:54:00"),
          "http://127.0.0.1:6385",
          "ironic",
          Secret("a")
        )
      ) &&
        refusedBuild(
          Resources.ironicNode(
            w.copy(bootMode = "efi"),
            "http://127.0.0.1:6385",
            "ironic",
            Secret("a")
          )
        ) &&
        refusedBuild(
          Resources.ironicNode(
            w.copy(image = Image("ftp://x", image.sha256)),
            "http://127.0.0.1:6385",
            "ironic",
            Secret("a")
          )
        ) &&
        refusedBuild(
          Resources.ironicNode(
            w,
            "http://127.0.0.1:6385",
            "iro:nic",
            Secret("a")
          )
        )
    )
    check(
      "the plan of a description with an Ironic node is accepted",
      ApplyPlan("ironic-nodes", List(node, others)).isRight
    )
    if failures > 0 then
      println(s"IronicPlanCheck: $failures FAILED, $passes passed")
      sys.exit(1)
    else println(s"IronicPlanCheck: all $passes checks passed")
