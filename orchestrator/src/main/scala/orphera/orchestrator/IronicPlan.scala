// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

/** What to do with a node in Ironic, from what Ironic says of it and what its
  * config wants (docs/IRONIC-DESIGN.md, section 6): pure rules, no I/O. The Go
  * agent on the Ironic host reads the node (`ironic_node`, `ironic_others`) and
  * takes the steps (`ApplyIronic`); the `ironic_node` resource of Apply puts
  * the two together.
  *
  * Writing an OS to a disk destroys what was there, so the rules never do it to
  * a deployed node by themselves: a node deployed with another image, or whose
  * deploy failed, is reported and left alone unless `redeploy` is given
  * (IRONIC_REDEPLOY=yes), and a node no config names is reported and removed
  * only with `delete` (IRONIC_DELETE=yes). A node that is busy (deploying,
  * cleaning, ...) or that a person put in maintenance is reported too.
  */
object IronicPlan:

  /** How Ironic reaches the machine's BMC (IPMI): VirtualBMC on its hypervisor
    * for a VM.
    */
  final case class Bmc(
      address: String,
      port: Int,
      username: String,
      password: Secret
  )

  /** The image written to the disk: served by the Ironic host's HTTP server,
    * with the catalogue's sha256, which the deploy ramdisk checks.
    */
  final case class Image(url: String, sha256: String)

  /** What a config wants of its node. `deploy` false: enrolled and available,
    * with no OS written (enroll only).
    */
  final case class Wanted(
      name: String,
      bmc: Bmc,
      bootMode: String,
      pxeMac: String,
      image: Image,
      configdrive: String,
      deploy: Boolean = true
  )

  /** What Ironic says of a node (the `ironic_node` read). `macs`: its ports. */
  final case class Seen(
      provisionState: String,
      targetState: String,
      maintenance: Boolean,
      fault: String,
      lastError: String,
      imageSource: String,
      imageSha256: String,
      macs: Set[String],
      bmcAddress: String,
      bmcPort: Int,
      bmcUsername: String,
      bootMode: String
  )

  /** One step on the Ironic host, in order. The agent waits for each state
    * change before the next, and stops at the first that fails.
    */
  enum Step:
    case Create(wanted: Wanted)
    case AddPort(node: String, mac: String)

    /** The BMC address, port and user and the boot mode as wanted; the password
      * is set again with them (Ironic never shows it).
      */
    case SetBmc(wanted: Wanted)

    /** Ironic put the node in maintenance after power failures (its BMC did not
      * answer, as when the hypervisor was down); lifted, as the BMC is reached
      * again by the next step.
      */
    case ClearMaintenance(node: String)
    case Manage(node: String)
    case Provide(node: String)

    /** The image, its checksum and the configdrive, then `active`. */
    case Deploy(wanted: Wanted)

    /** Back to `available`; the disk is cleaned only as Ironic's cleaning
      * settings say (automated cleaning is off on the lab's host).
      */
    case Undeploy(node: String)

    /** Maintenance on, then the node is removed from Ironic. */
    case Delete(node: String)

    def summary: String = this match
      case Create(w)           => s"enroll ${w.name}"
      case AddPort(n, m)       => s"add the port $m to $n"
      case SetBmc(w)           => s"set the IPMI settings of ${w.name}"
      case ClearMaintenance(n) => s"take $n out of maintenance (power failure)"
      case Manage(n)           => s"manage $n"
      case Provide(n)          => s"provide $n"
      case Deploy(w)   => s"deploy ${w.name} with ${fileOf(w.image.url)}"
      case Undeploy(n) => s"undeploy $n (its disk is written again)"
      case Delete(n)   => s"remove $n from Ironic"

  private def fileOf(url: String): String =
    url.split('/').lastOption.getOrElse(url)

  /** The states in which Ironic is in the middle of something: come back when
    * it is done.
    */
  val Busy: Set[String] = Set(
    "deploying",
    "wait call-back",
    "deleting",
    "cleaning",
    "clean wait",
    "verifying",
    "inspecting",
    "inspect wait",
    "rescuing",
    "rescue wait",
    "unrescuing",
    "adopting",
    "servicing",
    "service wait"
  )

  /** Failures that a redeploy recovers from (with the flag). */
  val Failed: Set[String] = Set("deploy failed", "error")

  val RedeployFlag = "IRONIC_REDEPLOY=yes"
  val DeleteFlag = "IRONIC_DELETE=yes"

  /** The steps that bring the node `w.name` to what `w` wants, from `seen`
    * (None: Ironic has no node of that name), or why nothing is done.
    */
  def steps(
      w: Wanted,
      seen: Option[Seen],
      redeploy: Boolean
  ): Either[String, List[Step]] =
    seen match
      case None =>
        Right(
          List(
            Step.Create(w),
            Step.AddPort(w.name, w.pxeMac),
            Step.Manage(w.name),
            Step.Provide(w.name)
          ) ++
            Option.when(w.deploy)(Step.Deploy(w)).toList
        )
      case Some(s) => existing(w, s, redeploy)

  private def existing(
      w: Wanted,
      s: Seen,
      redeploy: Boolean
  ): Either[String, List[Step]] =
    val state = s.provisionState
    val powerFault = s.maintenance && s.fault == "power failure"
    if s.maintenance && !powerFault then
      Left(
        s"${w.name} is in maintenance${Option.when(s.fault.nonEmpty)(s" (${s.fault})").getOrElse("")}, " +
          "which a person set: leave it to them"
      )
    else if Busy.contains(state) then
      Left(
        s"${w.name} is busy: $state" +
          Option
            .when(s.targetState.nonEmpty)(s", heading for ${s.targetState}")
            .getOrElse("") +
          "; run again when it is done"
      )
    else
      // What can be put right on a node in any settled state, first.
      val repairs =
        Option.when(powerFault)(Step.ClearMaintenance(w.name)).toList ++
          Option
            .when(!s.macs.contains(w.pxeMac.toLowerCase))(
              Step.AddPort(w.name, w.pxeMac)
            )
            .toList ++
          Option.when(bmcDiffers(w, s))(Step.SetBmc(w)).toList
      val toAvailable: Either[String, List[Step]] = state match
        case "enroll" => Right(List(Step.Manage(w.name), Step.Provide(w.name)))
        case "manageable" => Right(List(Step.Provide(w.name)))
        case "available"  => Right(Nil)
        case other        => Left(other)
      state match
        case "active" if !w.deploy       => Right(repairs)
        case "active" if sameImage(w, s) => Right(repairs)
        case "active" if redeploy        =>
          Right(repairs ++ List(Step.Undeploy(w.name), Step.Deploy(w)))
        case "active" =>
          Left(
            s"${w.name} is deployed with ${describeImage(s)}, and its config wants ${fileOf(w.image.url)} " +
              s"(sha256 ${w.image.sha256.take(12)}...): left as it is. $RedeployFlag writes the wanted image, " +
              "which destroys what is on its disk"
          )
        case f if Failed.contains(f) && redeploy =>
          Right(
            repairs ++ List(Step.Undeploy(w.name)) ++ Option
              .when(w.deploy)(Step.Deploy(w))
              .toList
          )
        case f if Failed.contains(f) =>
          Left(
            s"${w.name}: $f" + Option
              .when(s.lastError.nonEmpty)(s" (${s.lastError.take(300)})")
              .getOrElse("") +
              s". Left as it is: $RedeployFlag undeploys it and deploys again"
          )
        case _ =>
          toAvailable match
            case Right(up) =>
              Right(
                repairs ++ up ++ Option.when(w.deploy)(Step.Deploy(w)).toList
              )
            case Left(other) =>
              Left(
                s"${w.name} is in the state '$other', which Orphera does not handle: leave it to a person"
              )

  private def bmcDiffers(w: Wanted, s: Seen): Boolean =
    s.bmcAddress != w.bmc.address || s.bmcPort != w.bmc.port ||
      s.bmcUsername != w.bmc.username || s.bootMode != w.bootMode

  /** The deployed image is the wanted one: the same file and checksum. */
  def sameImage(w: Wanted, s: Seen): Boolean =
    s.imageSource == w.image.url && s.imageSha256.equalsIgnoreCase(
      w.image.sha256
    )

  private def describeImage(s: Seen): String =
    if s.imageSource.isEmpty then "an image Ironic does not name"
    else
      s"${fileOf(s.imageSource)}" + Option
        .when(s.imageSha256.nonEmpty)(s" (sha256 ${s.imageSha256.take(12)}...)")
        .getOrElse("")

  /** The nodes in Ironic that no config names (`others`, with their states):
    * removed with `delete`, otherwise reported.
    */
  def others(
      found: List[(String, String)],
      delete: Boolean
  ): Either[String, List[Step]] =
    if found.isEmpty then Right(Nil)
    else if delete then
      Right(found.flatMap { (name, state) =>
        (if state == "active" || Failed.contains(state) then
           List(Step.Undeploy(name))
         else Nil) :+
          Step.Delete(name)
      })
    else
      Left(
        "in Ironic but in no config: " + found
          .map((n, st) => s"$n ($st)")
          .mkString(", ") +
          s". Left as they are: $DeleteFlag undeploys and removes them"
      )
