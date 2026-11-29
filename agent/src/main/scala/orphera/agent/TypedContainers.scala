// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import scala.concurrent.duration.*

import orphera.common.*

import Fixed.*

/** ApplyContainers: removes containers and images and pulls images, by running
  * `podman` itself with fixed argument lists: no shell. It is its own policy
  * operation, `apply-containers`, since an image the node pulls runs as root.
  * The same as the Go agent (`applycontainers.go`); keep the two the same. The
  * two reads (`container`, `container_images`) are ObserveNode kinds.
  */
object TypedContainers:

  /** A container name as podman takes it. */
  private val ContainerWord = "^[A-Za-z0-9][A-Za-z0-9_.-]*$".r

  /** An image reference: a name, a registry with a port, a tag or a digest. No
    * space, quote or option.
    */
  private val ImageWord = "^[A-Za-z0-9][A-Za-z0-9._/:@+-]*$".r

  /** What runs podman (the checks replace it): the arguments, and what it
    * printed (the error output too) with its exit code.
    */
  @volatile private[agent] var podman
      : (FiniteDuration, List[String]) => (String, Int) =
    (timeout, args) =>
      execute("podman", args, timeout, Map.empty, mergeStderr = true)

  /** Whether the node has podman; the checks replace it. */
  @volatile private[agent] var havePodman: () => Boolean = () => have("podman")

  /** How long a pull waits between tries; the checks shorten it. */
  @volatile private[agent] var pullPause: FiniteDuration = 15.seconds

  private def exists(kind: String, name: String): Boolean =
    havePodman() && podman(30.seconds, List(kind, "exists", name))._2 == 0

  private def runPodman(timeout: FiniteDuration, args: List[String]): Unit =
    val (out, code) = podman(timeout, args)
    if code != 0 then
      val said = out.trim.takeRight(2000)
      fail(
        if said.isEmpty then s"podman: exit status $code" else s"podman: $said"
      )

  private def needContainer(s: String): Unit =
    if !ContainerWord.matches(s) then fail(s"not a valid container name: '$s'")

  private def needImage(s: String): Unit =
    if !ImageWord.matches(s) then fail(s"not a valid image reference: '$s'")

  def describe(a: ContainerAction): String = a.action match
    case ContainerAction.Action.RemoveContainer(x) =>
      s"remove container ${x.name}"
    case ContainerAction.Action.RemoveImage(x) => s"remove image ${x.image}"
    case ContainerAction.Action.PullImage(x)   => s"pull image ${x.image}"
    case _                                     => "unknown action"

  def apply(actions: List[ContainerAction]): ApplyReply =
    sequence(actions)(describe)(applyOne)

  private def applyOne(a: ContainerAction): Unit = a.action match
    case ContainerAction.Action.RemoveContainer(x) =>
      needContainer(x.name)
      if exists("container", x.name) then
        runPodman(2.minutes, List("rm", "-f", x.name))
    case ContainerAction.Action.RemoveImage(x) =>
      needImage(x.image)
      if exists("image", x.image) then
        runPodman(2.minutes, List("rmi", "-f", x.image))
    case ContainerAction.Action.PullImage(x) => pull(x)
    case _ => fail("an action this agent does not know")

  private def pull(p: PullImage): Unit =
    needImage(p.image)
    if !havePodman() then fail("podman is not installed on this node")
    if !exists("image", p.image) then
      val attempts = if p.attempts <= 0 then 3 else p.attempts
      val pause =
        if p.pauseSeconds <= 0 then pullPause else p.pauseSeconds.seconds
      val where =
        if p.hint.isEmpty then "the image names in the manifest" else p.hint
      def go(n: Int): Unit =
        val (out, code) = podman(30.minutes, List("pull", p.image))
        if code != 0 then
          if n < attempts then
            Thread.sleep(pause.toMillis)
            go(n + 1)
          else
            fail(
              s"could not pull ${p.image} after $attempts attempts - a registry or network failure, or a wrong image (check $where): podman: ${out.trim.takeRight(2000)}"
            )
      go(1)

  /** Whether a container of that name exists; a node with no podman has none.
    */
  def observeContainer(name: String): Map[String, String] =
    needContainer(name)
    Map("exists" -> (if exists("container", name) then "yes" else "no"))

  /** Which of the images (comma separated) the node has and which it lacks. */
  def observeImages(images: String): Map[String, String] =
    val refs = images.split(",", -1).toList
    refs.foreach(needImage)
    val (present, missing) = refs.partition(exists("image", _))
    Map("missing" -> missing.mkString(","), "present" -> present.mkString(","))
