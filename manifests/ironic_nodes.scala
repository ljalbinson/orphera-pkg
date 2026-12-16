// SPDX-License-Identifier: Apache-2.0
//
// The machines built through Ironic, as their configs want them (docs/IRONIC-DESIGN.md, phase 4): for each VM
// config with provisioned: ironic, a node in the Ironic on iro0 with its IPMI settings (VirtualBMC on its
// hypervisor) and provisioning port, deployed with the image of its `os` (catalogues/os-images.yaml, the sha256
// checked by the deploy ramdisk) and a configdrive made from the config (`orphera ironic-configdrive`); then, for
// each machine that Ironic has deployed and whose agent does not answer yet, the agent installed over SSH, as
// `orphera bootstrap --forget-host-key` does. One apply takes a machine from its config to a managed node.
//
//   ORPHERA_CHECK=true orphera cluster-playbook ironic_nodes.scala      # what would be done, nothing done
//   orphera cluster-playbook ironic_nodes.scala
//
// The steps on iro0 are the `ironic_node` resource: the Go agent on iro0 reads each node and takes the steps
// IronicPlan decides, through Ironic's API (ApplyIronic, policy operation `apply-ironic`, agent 0.1.241 or later).
// Writing an OS destroys what is on the disk, so a deployed node is written again only when asked:
//   IRONIC_VMS=irt0,irt1    only these VMs (default: every VM config with provisioned: ironic)
//   IRONIC_REDEPLOY=yes     a node deployed with another image than its config's, or whose deploy failed, is
//                           undeployed and deployed again (without it: reported, left as it is)
//   IRONIC_DELETE=yes       a node in Ironic that no config names is undeployed and removed (without it: reported)
//   IRONIC_ENROLL_ONLY=yes  enrolled and made available, no OS written
// A node that is busy (deploying, cleaning, ...) or that a person put in maintenance is reported and left alone; a
// node Ironic put in maintenance after power failures (its BMC did not answer) is taken out of it.
//
// Before: the VM defined blank with its VirtualBMC endpoint (kvm_ironic_vm_define.scala), its MAC in dnsmasq's
// list (ironic_host.scala), its inventory entry and DNS. The secrets are ironic/api and vbmc/password (its first 16
// characters, as virtualbmc.scala sets them). The SSH key put on the machine is the operator's (the configdrive's).
// Test: manifests/test_ironic_nodes.sh.

import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import cats.effect.*
import cats.syntax.all.*
import io.circe.yaml.parser
import orphera.orchestrator.*
import orphera.orchestrator.ClusterPlaybookDsl.*

object ironic_nodes extends OrpheraClusterPlaybook:

  private val ironicHost = "iro0"
  private val apiUrl = "http://127.0.0.1:6385"
  private val apiUser = "ironic"
  private val imagesUrl = "http://10.10.4.10:8080/images"
  private val sshUser = "localadmin"

  private def flag(name: String): Boolean =
    sys.env.get(name).map(_.trim).contains("yes")

  private val redeploy = flag("IRONIC_REDEPLOY")
  private val delete = flag("IRONIC_DELETE")
  private val enrollOnly = flag("IRONIC_ENROLL_ONLY")

  // ---- the VMs -----------------------------------------------------------

  private val configDir: String =
    sys.env
      .get("ORPHERA_CONFIG_DIR")
      .map(_.trim.stripPrefix("file://"))
      .filter(_.nonEmpty)
      .getOrElse("config")

  /** Every VM config in the config directory with provisioned: ironic. */
  private val ironicVms: List[VmParams] =
    val paths = scala.util.Using
      .resource(Files.list(Paths.get(configDir)))(_.iterator().asScala.toList)
      .filter(p => Files.isRegularFile(p) && p.toString.endsWith(".yaml"))
      .map(_.toString)
      .sorted
    paths
      .flatMap(p => ConfigYaml.load(p).toOption)
      .filter(_.provisioned == "ironic")

  private val chosen: List[VmParams] =
    sys.env.get("IRONIC_VMS").map(_.trim).filter(_.nonEmpty) match
      case None       => ironicVms
      case Some(list) =>
        list
          .split(",")
          .map(_.trim)
          .filter(_.nonEmpty)
          .toList
          .map(n =>
            ironicVms
              .find(_.hostname == n)
              .getOrElse(
                sys.error(
                  s"IRONIC_VMS: $n has no config with provisioned: ironic in $configDir"
                )
              )
          )

  require(
    chosen.nonEmpty,
    s"no VM config in $configDir has provisioned: ironic"
  )

  /** The VirtualBMC port of each VM, from config/bmc-ports/. */
  private val ports: Map[String, Int] =
    val tables = BmcPortTool
      .readTables(configDir)
      .fold(why => sys.error(why), _.map(_._2))
    chosen.map { vm =>
      val table = BmcPorts
        .holding(tables, vm.hostname)
        .getOrElse(
          sys.error(
            s"${vm.hostname} has no VirtualBMC port: orphera bmc-port allocate ${vm.hostname}, commit, and run again"
          )
        )
      require(
        table.hypervisor == vm.hypervisor,
        s"${vm.hostname}'s port is in the table of ${table.hypervisor}, but its config says hypervisor: ${vm.hypervisor}"
      )
      vm.hostname -> table.portOf(vm.hostname).getOrElse(0)
    }.toMap

  /** Where Ironic reaches a hypervisor's VirtualBMC: its `bmc_address` (the
    * address on iro0's network that it answers from), else its host.
    */
  private def bmcAddress(hypervisor: String): String =
    Inventory
      .varsFor(hypervisor)
      .get("bmc_address")
      .orElse(Inventory.all.find(_.name == hypervisor).map(_.host))
      .getOrElse(sys.error(s"$hypervisor is not in the inventory"))

  // ---- the images --------------------------------------------------------

  private val catalogueFile: String =
    Paths
      .get(
        sys.env
          .get("ORPHERA_CATALOGUES")
          .map(_.trim)
          .filter(_.nonEmpty)
          .getOrElse("catalogues"),
        "os-images.yaml"
      )
      .toString

  /** The catalogue's images, by key: (file, sha256). */
  private val images: Map[String, (String, String)] =
    val doc = scala.util
      .Try(Files.readString(Paths.get(catalogueFile), UTF_8))
      .toEither
      .left
      .map(e => s"cannot read $catalogueFile: ${e.getMessage}")
      .flatMap(text =>
        parser.parse(text).left.map(e => s"$catalogueFile: ${e.getMessage}")
      )
      .fold(sys.error, identity)
    doc.asObject.toList
      .flatMap(_.toList)
      .map { (key, entry) =>
        def field(name: String): String =
          entry.hcursor
            .downField(name)
            .focus
            .flatMap(_.asString)
            .map(_.trim)
            .filter(_.nonEmpty)
            .getOrElse(sys.error(s"$catalogueFile: $key has no $name"))
        key -> (field("file"), field("sha256"))
      }
      .toMap

  // ---- what each node should be ------------------------------------------

  private val apiPassword = Secrets.secret("ironic/api")
  private val vbmcPassword =
    Secret(Secrets.secret("vbmc/password").reveal.take(16))

  private val sshKey: String =
    IronicConfigDrive.sshPublicKey(None).fold(sys.error, identity)

  private def wanted(vm: VmParams): IronicPlan.Wanted =
    val (file, sha) = images.getOrElse(
      vm.os,
      sys.error(s"${vm.hostname}: os '${vm.os}' is not a key of $catalogueFile")
    )
    IronicPlan.Wanted(
      name = vm.hostname,
      bmc = IronicPlan.Bmc(
        bmcAddress(vm.hypervisor),
        ports.getOrElse(vm.hostname, 0),
        "admin",
        vbmcPassword
      ),
      bootMode =
        vm.bootMode.getOrElse(sys.error(s"${vm.hostname} has no boot_mode")),
      pxeMac =
        vm.pxe.map(_.mac).getOrElse(sys.error(s"${vm.hostname} has no pxe:")),
      image = IronicPlan.Image(s"$imagesUrl/$file", sha),
      configdrive = IronicConfigDrive
        .render(vm, sshKey)
        .fold(why => sys.error(s"${vm.hostname}: $why"), _.noSpaces),
      deploy = !enrollOnly
    )

  private val plan: ApplyPlan =
    import Resources.*
    ApplyPlan.orFail(
      "ironic-nodes",
      chosen.map(vm =>
        ironicNode(wanted(vm), apiUrl, apiUser, apiPassword, redeploy)
      ) :+ ironicOthers(
        ironicVms.map(_.hostname),
        apiUrl,
        apiUser,
        apiPassword,
        delete
      )
    )

  val playbook: ClusterPlaybook =
    clusterPlaybook("ironic-nodes")(
      stage("ironic", ironicHost)
        .task("the nodes in Ironic")(Task.Apply(plan))
        .build
    )

  // ---- after the deploy: the agent ---------------------------------------

  private def say(text: String): IO[Unit] = IO.println(s"[ironic-nodes] $text")

  private def node(name: String): Node =
    Inventory.all
      .find(_.name == name)
      .getOrElse(
        sys.error(
          s"$name is not in the inventory: add it, and DNS, before deploying it"
        )
      )

  /** The chosen VMs Ironic says are deployed, read on iro0. */
  private def deployed: IO[List[VmParams]] =
    val probes = chosen.zipWithIndex.map((vm, i) =>
      i -> Apply.Probe(
        "ironic_node",
        vm.hostname,
        "",
        Map(
          "url" -> apiUrl,
          "user" -> apiUser,
          "password" -> apiPassword.reveal
        )
      )
    )
    NodeClient.observeNode(node(ironicHost), probes).map { (read, _) =>
      chosen.zipWithIndex.collect {
        case (vm, i)
            if read
              .get(i)
              .flatMap(_.get("provision_state"))
              .contains("active") =>
          vm
      }
    }

  private def agentAnswers(n: Node): IO[Boolean] =
    NodeClient.getVersion(n).timeout(20.seconds).attempt.map(_.isRight)

  private def sshOpen(host: String): IO[Boolean] =
    IO.blocking {
      val s = new Socket()
      try
        s.connect(new InetSocketAddress(host, 22), 3000)
        true
      catch case _: java.io.IOException => false
      finally s.close()
    }

  /** Waits up to 10 minutes for the machine's SSH (it reboots into the OS at
    * the end of the deploy, and cloud-init runs before sshd answers).
    */
  private def waitForSsh(n: Node): IO[Boolean] =
    def loop(left: Int): IO[Boolean] =
      sshOpen(n.host).flatMap {
        case true =>
          IO.sleep(10.seconds).as(true) // cloud-init writes the key just before
        case false if left > 0 => IO.sleep(5.seconds) >> loop(left - 1)
        case false             => IO.pure(false)
      }
    loop(120)

  /** The agent on each deployed machine whose agent does not answer. */
  private def bootstrapDeployed: IO[Boolean] =
    deployed
      .flatMap { vms =>
        vms.traverse { vm =>
          val n = node(vm.hostname)
          agentAnswers(n).flatMap {
            case true  => say(s"${n.name}: its agent answers").as(true)
            case false =>
              say(s"${n.name}: deployed, no agent yet: waiting for SSH") >>
                waitForSsh(n).flatMap {
                  case false =>
                    say(s"${n.name}: SSH did not answer in 10 minutes")
                      .as(false)
                  case true =>
                    AgentPackages.resolve(None) match
                      case Left(why)       => say(s"${n.name}: $why").as(false)
                      case Right(packages) =>
                        Orchestrator
                          .bootstrapAgent(
                            List(n),
                            packages,
                            sshUser,
                            None,
                            forgetHostKey = true
                          )
                          .flatMap(_ => agentAnswers(n))
                          .flatTap(ok =>
                            say(
                              if ok then
                                s"${n.name}: agent installed and answering"
                              else
                                s"${n.name}: the agent was installed but does not answer"
                            )
                          )
                          .handleErrorWith(e =>
                            say(s"${n.name}: bootstrap failed: ${e.getMessage}")
                              .as(false)
                          )
                }
          }
        }
      }
      .map(_.forall(identity))

  override def run: IO[Unit] =
    val check = sys.env.get("ORPHERA_CHECK").contains("true")
    val resume = sys.env.get("ORPHERA_RESUME").contains("true")
    for
      _ <- IO.println(s"Running cluster playbook '${playbook.name}'")
      applied <- ClusterPlaybookRunner.run(playbook, resume, check)
      // Even after a failure (one node reported), the machines that are deployed get their agent.
      agents <-
        if check || enrollOnly then IO.pure(true)
        else bootstrapDeployed
      _ <- IO.raiseUnless(applied && agents)(
        new PlaybookFailed(
          s"Cluster playbook '${playbook.name}' failed (see output above)"
        )
      )
    yield ()
