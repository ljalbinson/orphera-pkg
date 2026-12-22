// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

import scala.util.Try

import cats.effect.{IO, Ref}
import cats.syntax.all.*

/** Declarative apply (docs/APPLY-DESIGN.md): a description of how a node should
  * be, as resources. Each resource is observed (read from the node), compared
  * with what is wanted, and changed only where it differs; with `check`, only
  * observed and compared.
  *
  * A resource is named by its kind and a name unique on the node
  * (`file[/etc/chrony.conf]`). `after` makes it wait for others (and be skipped
  * if one of them fails); `notifies` makes a change to it run a command marked
  * `onChangeOnly`, once, after everything that notifies it.
  */
sealed trait ApplyResource:
  def id: String

  /** Ids of the resources this one comes after. */
  def needs: List[String]

  /** Ids of the commands a change to this one runs. */
  def triggers: List[String]
  protected def relinked(
      needs: List[String],
      triggers: List[String]
  ): ApplyResource

  /** This resource after `others` (wherever they stand in the list). */
  def after(others: ApplyResource*): ApplyResource =
    relinked(needs ++ others.map(_.id), triggers)

  /** As `after`, by id (`"file[/etc/x]"`). */
  def afterIds(ids: String*): ApplyResource = relinked(needs ++ ids, triggers)

  /** When this resource changes, `commands` (each `onChangeOnly`) run. */
  def notifies(commands: ApplyResource*): ApplyResource =
    relinked(needs, triggers ++ commands.map(_.id))

  def notifiesIds(ids: String*): ApplyResource =
    relinked(needs, triggers ++ ids)

object ApplyResource:

  /** A file's wanted content: text, secret text (never shown), or a local file
    * (a `.mustache` one rendered with `vars` and the node's facts and vars, as
    * `copy` does).
    */
  enum Content:
    case Text(text: String)
    case Hidden(secret: Secret)
    case Source(path: String, vars: Map[String, String])

    /** Text with `{{...}}` in it, rendered on this node with its facts and vars
      * (and `vars`) when the file is compared: `{{cluster_ip}}`,
      * `{{nodes.tst4.cluster_ip}}`, `{{node_name}}` (the node's inventory
      * name), `{{default_interface}}` (the interface of the node's default
      * route).
      */
    case Template(text: String, vars: Map[String, String], secret: Boolean)

    /** The bytes of a file on the node itself. They are copied there by the
      * agent and never come here, so it suits a key or a kubeconfig.
      */
    case OnNode(path: String)

  final case class File(
      path: String,
      content: Option[Content],
      mode: String,
      owner: String,
      group: String,
      present: Boolean,
      needs: List[String] = Nil,
      triggers: List[String] = Nil,
      onlyIfMissing: Boolean = false
  ) extends ApplyResource:
    def id: String = s"file[$path]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  final case class Directory(
      path: String,
      mode: String,
      owner: String,
      group: String,
      present: Boolean,
      needs: List[String] = Nil,
      triggers: List[String] = Nil,
      recursive: Boolean = false
  ) extends ApplyResource:
    def id: String = s"directory[$path]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  final case class Symlink(
      path: String,
      target: String,
      present: Boolean,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"symlink[$path]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** A shell command (`sh -c`). It runs when its guard says it is needed
    * (`onlyIf` exits 0, `unless` exits non-zero, `creates` does not exist) and,
    * with `onChangeOnly`, only when a resource that notifies it changed.
    *
    * A `gate` runs nothing: it is a question about the node (its guard). When
    * the guard says no, the gate is skipped and so is everything that comes
    * after it (`after`), which is how a description says "only on a node that
    * has systemd-resolved". When the guard says yes, the gate is unchanged.
    */
  final case class Command(
      label: String,
      run: String,
      onlyIf: String = "",
      unless: String = "",
      creates: String = "",
      onChangeOnly: Boolean = false,
      timeout: Int = 300,
      gate: Boolean = false,
      needs: List[String] = Nil,
      triggers: List[String] = Nil,
      certs: Option[CertSpec] = None,
      fetch: Option[FetchSpec] = None,
      capture: Option[SecretCapture] = None,
      replaceSecrets: Boolean = false
  ) extends ApplyResource:
    def id: String = s"command[$label]"
    def guarded: Boolean =
      onlyIf.nonEmpty || unless.nonEmpty || creates.nonEmpty
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** A package, through apt (Debian, Ubuntu) or dnf (Rocky, RHEL), whichever
    * the node has. `version`, if given, is the version as the package manager
    * names it, and the installed one must equal it. `updateCache` runs
    * `apt-get update` before installing (dnf refreshes by itself).
    */
  final case class Package(
      name: String,
      version: String,
      updateCache: Boolean,
      present: Boolean,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"package[$name]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** A systemd unit, enabled or not and running or not (None: left as it is). A
    * resource that notifies it restarts it, once, unless this run starts it
    * anyway.
    */
  final case class Service(
      unit: String,
      enabled: Option[Boolean],
      running: Option[Boolean],
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"service[$unit]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** A local user. `uid` -1, and an empty `group`, `home` or `shell`, are left
    * as they are; `groups` are supplementary groups it must be in (others it is
    * in are left alone). Removing it leaves its home directory.
    */
  final case class User(
      name: String,
      uid: Int,
      group: String,
      groups: List[String],
      home: String,
      shell: String,
      system: Boolean,
      present: Boolean,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"user[$name]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** A local group (`gid` -1: any). */
  final case class Group(
      name: String,
      gid: Int,
      system: Boolean,
      present: Boolean,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"group[$name]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** A kernel parameter: set now (`sysctl -w`) and, with `persist`, in
    * /etc/sysctl.d/60-orphera-<key>.conf so that it survives a reboot.
    */
  final case class Sysctl(
      key: String,
      value: String,
      persist: Boolean,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"sysctl[$key]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** A kernel module, loaded now (`modprobe`) and, with `persist`, listed in
    * /etc/modules-load.d/orphera-<name>.conf so that it is loaded at boot.
    */
  final case class KernelModule(
      name: String,
      persist: Boolean,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"kernel_module[$name]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** One line in a text file. Present: the line is there (with `match`, a
    * regular expression (awk ERE): the first line it matches is replaced by
    * `line` and other matches are dropped; with none, `line` is appended; the
    * file is created if missing). Absent: lines equal to `line`, or matching
    * `match`, are removed.
    */
  final case class LineInFile(
      path: String,
      line: String,
      matching: String,
      present: Boolean,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"line[$path: ${LineInFile.shown(line)}]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  object LineInFile:
    def shown(s: String): String =
      if s.length > 40 then s.take(37) + "..." else s

  /** A public key in a user's ~/.ssh/authorized_keys, found by its type and key
    * (the comment may differ).
    */
  final case class AuthorizedKey(
      user: String,
      key: String,
      present: Boolean,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"authorized_key[$user: ${AuthorizedKey.shown(key)}]"
    def keyId: String = key.trim.split("\\s+").take(2).mkString(" ")
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  object AuthorizedKey:
    def shown(key: String): String =
      val f = key.trim.split("\\s+").toList
      f match
        case t :: b :: rest =>
          s"$t ...${b.takeRight(8)}${rest.headOption.fold("")(" " + _)}"
        case _ => key

  /** A mount: its /etc/fstab entry (device, type, options) and whether it is
    * mounted now (`mounted` None: left as it is). Absent: unmounted and removed
    * from fstab; the directory stays.
    */
  final case class Mount(
      path: String,
      device: String,
      fstype: String,
      options: String,
      mounted: Option[Boolean],
      present: Boolean,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"mount[$path]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** LNet on a Lustre node: the TCP network `net` (`tcp0`) on the interface
    * that holds `ip`, so that `<ip>@tcp` is one of the node's NIDs. Read: the
    * interface, the NIDs `lctl list_nids` shows, /etc/modprobe.d/lustre.conf,
    * whether /etc/lnet.conf holds the NID, whether lnet.service is enabled and,
    * with `openPort` and firewalld (or an active ufw) running, whether port
    * 988/tcp is open. Changed: the modprobe options written, the network added
    * to the running LNet (`lnetctl net add`), the running configuration saved
    * to /etc/lnet.conf, the unit enabled and the port opened. The Lustre
    * packages and kernel are not this resource's concern.
    */
  final case class LnetConfig(
      net: String,
      ip: String,
      openPort: Boolean,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"lnet[$net $ip]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** A Lustre client mount of `mgsNid:/fsName` at `path`, present or gone. It
    * is not in /etc/fstab (the file system is mounted by the playbook that
    * builds it, in an order a boot-time mount cannot keep). A mount whose root
    * cannot be read within 15 s is dead (the client was evicted, or the file
    * system was rebuilt under it) and is detached with `umount -l` and mounted
    * again. A path that is mounted from another source, or is another kind of
    * mount, is reported and left alone.
    */
  final case class LustreMount(
      path: String,
      mgsNid: String,
      fsName: String,
      options: String,
      present: Boolean,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"lustre_mount[$path]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** A Lustre server target: the device formatted with `mkfs.lustre` and
    * mounted. `role` is `mgt`, `mdtN` or `ostN` (N the index); the mount point
    * is `/lustre/mgs` or `/lustre/<fsName>-<role>` unless `path` says
    * otherwise. A blank device is formatted; a device that already has this
    * target's label (`MGS`, `<fs>-MDT0001`, or the pre-registration form
    * `<fs>:MDT0001`) is left alone; a device with any other file system
    * signature or Lustre label is never formatted: the run fails naming the
    * device and what it holds. A target is not in /etc/fstab (the playbook that
    * builds the file system mounts them in an order a boot-time mount cannot
    * keep). Absent (`absentLustreTarget`): unmounted and its signatures wiped
    * (`wipefs -a`); a device that is mounted from somewhere else, or at another
    * path than the target's, is never touched.
    */
  final case class LustreTarget(
      role: String,
      device: String,
      fsName: String,
      mgsNid: String,
      path: String,
      present: Boolean = true,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"lustre_target[$role $device]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** A RabbitMQ vhost and its user on the broker that runs as the container
    * `rabbitmq` on the node, present (the vhost made, the user given `password`
    * and full permissions on it) or gone. The agent runs `rabbitmqctl` itself
    * (ApplyRabbit), so a role needs `apply-rabbit` and not `run`; an agent
    * without it gets the same steps as a script.
    */
  final case class RabbitAccount(
      label: String,
      vhost: String,
      user: String,
      password: Secret,
      present: Boolean,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"rabbit_account[$label]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** The Keystone entries a service needs, present or gone: the user (with
    * `password` and the admin role in `project`), the extra `roles`, an
    * optional domain with its admin, and each service of `services` with its
    * three endpoints. For a gone one only `name`, the service types and the
    * domain's name are used. The agent calls Keystone's API itself
    * (ApplyKeystone), so a role needs `apply-keystone` and not `run`; an agent
    * without it gets the Python script the helper used to be, run from the
    * command line.
    */
  final case class KeystoneEntries(
      label: String,
      name: String,
      password: Secret,
      services: List[Resources.KeystoneService],
      keystone: String,
      adminPassword: Secret,
      ca: String,
      roles: List[String],
      project: String,
      domain: Option[Resources.KeystoneDomain],
      present: Boolean,
      timeout: Int = 120,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"keystone_entries[$label]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** A Nova flavor, present or gone: the flavor `flavorId` with the `name`,
    * `ram` (MB), `vcpus` and `disk` (GB), public. The agent calls Nova itself
    * (ApplyOpenstack), so a role needs `apply-openstack` and not `run`; an
    * agent without it gets the Python script the helper used to be, run from
    * the command line. A flavor with other values is deleted and made again
    * (servers keep their own copy). For a gone one only `flavorId` matters.
    */
  final case class OpenstackFlavor(
      label: String,
      flavorId: String,
      name: String,
      ram: Int,
      vcpus: Int,
      disk: Int,
      keystone: String,
      adminPassword: Secret,
      ca: String,
      present: Boolean,
      timeout: Int = 120,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"openstack_flavor[$label]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** A Nova key pair, present or gone. `user` owns it (`admin` unless another
    * user is named, whose `password` is then used) and `project` is where it is
    * made. The private half is written to `privateKeyFile` (root only, when the
    * pair is made) if one is named. The agent calls Nova itself
    * (ApplyOpenstack); an agent without it gets the Python script, run from the
    * command line.
    */
  final case class OpenstackKeypair(
      label: String,
      name: String,
      keystone: String,
      adminPassword: Secret,
      ca: String,
      user: String,
      password: Secret,
      project: String,
      privateKeyFile: Option[String],
      present: Boolean,
      timeout: Int = 120,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"openstack_keypair[$label]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** A Glance image, present or gone. Present: the image `name` made from the
    * file `file` on the node (public, or as `visibility` says, in `diskFormat`,
    * with `tags` and the extra `properties`). With `replace` it is uploaded
    * again every time (for a rebuilt image). Gone: the images of that name that
    * carry the tags (`file` is empty). The agent calls Glance itself
    * (ApplyOpenstack), streaming the file; an agent without it gets the Python
    * script, run from the command line.
    */
  final case class OpenstackImage(
      label: String,
      name: String,
      file: String,
      tags: List[String],
      properties: Map[String, String],
      diskFormat: String,
      visibility: String,
      replace: Boolean,
      keystone: String,
      adminPassword: Secret,
      ca: String,
      present: Boolean,
      timeout: Int = 1800,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"openstack_image[$label]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** A node of a standalone Ironic (docs/IRONIC-DESIGN.md), as its config wants
    * it (`wanted`), or, with `wanted` None, the nodes that no config names
    * (`keep` are the ones that are named). The Go agent on the Ironic host
    * reads it (`ironic_node`, `ironic_others`) and takes the steps IronicPlan
    * decides (ApplyIronic, `apply-ironic`); there is no script for an agent
    * without them. A deployed node is written again only with `redeploy`, a
    * node no config names removed only with `delete`; `timeout` is for each
    * wait.
    */
  final case class IronicNode(
      label: String,
      url: String,
      user: String,
      password: Secret,
      wanted: Option[IronicPlan.Wanted],
      keep: List[String],
      redeploy: Boolean,
      delete: Boolean,
      timeout: Int,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"ironic_node[$label]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** A wait for an HTTP(S) endpoint or a TCP port. The agent answers one try
    * (`http_answer` or `tcp_port`, an ObserveNode read, so a role that may only
    * look can wait) and the orchestrator repeats it every `interval` seconds
    * for up to `timeout`; with `consecutive` above one the answer must come
    * that many times in a row. It changes nothing: an endpoint that already
    * answers is `unchanged`. `fallback` is the shell loop an agent without
    * ObserveNode runs.
    */
  final case class WaitFor(
      label: String,
      what: String,
      kind: String,
      target: String,
      args: Map[String, String],
      timeout: Int,
      interval: Int,
      hint: String,
      consecutive: Int,
      fallback: Command,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"wait[$label]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** A Neutron network of `project`, present or gone, with at most one IPv4
    * subnet. The agent calls Neutron itself (ApplyOpenstack,
    * `apply-openstack`); an agent without it gets the Python script, run from
    * the command line. For a gone one only `name` and `project` matter.
    */
  final case class OpenstackNetwork(
      label: String,
      name: String,
      project: String,
      flat: Option[String],
      shared: Boolean,
      external: Boolean,
      subnet: Option[Resources.OpenstackSubnet],
      keystone: String,
      adminPassword: Secret,
      ca: String,
      present: Boolean,
      timeout: Int = 180,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"openstack_network[$label]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** A Neutron security group of `project`, present or gone, with ingress rules
    * from anywhere (IPv4): pairs of protocol and port (None for none).
    */
  final case class OpenstackSecurityGroup(
      label: String,
      name: String,
      description: String,
      rules: List[(String, Option[Int])],
      project: String,
      keystone: String,
      adminPassword: Secret,
      ca: String,
      present: Boolean,
      timeout: Int = 120,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"openstack_security_group[$label]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** A container gone from the node: `podman rm -f` when podman has one of that
    * name. The agent runs podman itself (ApplyContainers, policy operation
    * `apply-containers`); an agent without it gets the same as a script.
    */
  final case class ContainerAbsent(
      label: String,
      container: String,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"container_absent[$label]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** Container images on the node, present (each missing one pulled, with
    * retries, through `ApplyContainers`) or gone (`podman rmi -f`). `hint` is
    * part of the message of a pull that fails.
    */
  final case class ContainerImages(
      label: String,
      images: List[String],
      hint: String,
      present: Boolean,
      timeout: Int,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"container_images[$label]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** Reloads systemd's units (`daemon-reload`), only when a resource that
    * notifies it changed, as the agent's `ApplySoftware` does it.
    */
  final case class SystemdReload(
      label: String,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    def id: String = s"systemd_reload[$label]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

  /** MariaDB databases and the user who owns them, present (the databases made,
    * the user given `password` and all privileges on each) or gone. `via` is
    * the address clients use, such as the VIP, for the real login that proves a
    * present one. The agent runs the `mariadb` client itself (ApplyDatabase),
    * so a role needs `apply-database` and not `run`; an agent without it gets
    * the same statements as a script.
    */
  final case class SqlDatabase(
      label: String,
      databases: List[String],
      user: String,
      password: Secret,
      via: String,
      charset: String,
      collation: String,
      present: Boolean,
      hosts: List[String] = Nil,
      privileges: List[String] = Nil,
      needs: List[String] = Nil,
      triggers: List[String] = Nil
  ) extends ApplyResource:
    /** A user on its own (no databases): `hosts` and the server-wide
      * `privileges`, as for a monitoring or health-check account.
      */
    def userOnly: Boolean = databases.isEmpty
    def id: String = s"sql_database[$label]"
    protected def relinked(n: List[String], t: List[String]): ApplyResource =
      copy(needs = n, triggers = t)

/** The functions a description is written with. `mode` is octal text ("0644");
  * an empty `mode`, `owner` or `group` is left as it is.
  */
object Resources:
  import ApplyResource.*

  /** A file with this text. It is written when it is missing or differs, with
    * the `mode`, `owner` and `group` given. The agent replaces it in one step,
    * guarded by the hash of what was read, so a change made meanwhile fails the
    * resource instead of being overwritten.
    *
    * @param path
    *   absolute path of the file
    * @param content
    *   the whole text it must hold
    * @param mode
    *   octal text such as "0644"; empty leaves the mode as it is
    * @param owner
    *   owning user; empty leaves it as it is
    * @param group
    *   owning group; empty leaves it as it is
    */
  def file(
      path: String,
      content: String,
      mode: String = "",
      owner: String = "",
      group: String = ""
  ): ApplyResource =
    File(path, Some(Content.Text(content)), mode, owner, group, present = true)

  /** A file that is written when it is not there and never again: what it holds
    * afterwards is the user's. Its mode, owner and group are still kept.
    */
  def seedFile(
      path: String,
      content: String,
      mode: String = "",
      owner: String = "",
      group: String = ""
  ): ApplyResource =
    File(
      path,
      Some(Content.Text(content)),
      mode,
      owner,
      group,
      present = true,
      onlyIfMissing = true
    )

  /** A file whose content is secret: it is never shown in a plan or diff. */
  def secretFile(
      path: String,
      content: Secret,
      mode: String = "0600",
      owner: String = "",
      group: String = ""
  ): ApplyResource =
    File(
      path,
      Some(Content.Hidden(content)),
      mode,
      owner,
      group,
      present = true
    )

  /** A file whose content is this text, rendered with the node's facts and vars
    * first (see `Content.Template`). With `secret` the text holds a password or
    * key: the plan says only that the content changes, and no diff is shown (a
    * diff would print the old value, which is no longer a registered secret
    * once it has been rotated).
    */
  def fileTemplate(
      path: String,
      template: String,
      vars: Map[String, String] = Map.empty,
      mode: String = "",
      owner: String = "",
      group: String = "",
      secret: Boolean = false
  ): ApplyResource =
    File(
      path,
      Some(Content.Template(template, vars, secret)),
      mode,
      owner,
      group,
      present = true
    )

  /** A file whose content is a local file (`.mustache`: rendered). */
  def fileFrom(
      path: String,
      source: String,
      vars: Map[String, String] = Map.empty,
      mode: String = "",
      owner: String = "",
      group: String = ""
  ): ApplyResource =
    File(
      path,
      Some(Content.Source(source, vars)),
      mode,
      owner,
      group,
      present = true
    )

  /** A file whose content is another file on the same node: a certificate
    * copied into a service's config, a key, a kubeconfig. The agent copies the
    * bytes (nothing is sent here, so a secret stays on the node); it is
    * unchanged when the two have the same hash, and fails if `from` is not
    * there, so make the step that creates `from` come first (`after`).
    */
  def fileCopy(
      path: String,
      from: String,
      mode: String = "",
      owner: String = "",
      group: String = ""
  ): ApplyResource =
    File(path, Some(Content.OnNode(from)), mode, owner, group, present = true)

  /** The file gone. Nothing happens while it does not exist. */
  def absentFile(path: String): ApplyResource =
    File(path, None, "", "", "", present = false)

  /** A directory that exists, with the `mode`, `owner` and `group` given (empty
    * leaves them as they are).
    */
  def directory(
      path: String,
      mode: String = "",
      owner: String = "",
      group: String = ""
  ): ApplyResource =
    Directory(path, mode, owner, group, present = true)

  /** The directory gone. Without `recursive` it is removed if empty, and a
    * directory with something in it fails. With `recursive`, the directory goes
    * with everything in it (never across a link or a mount; the agent checks).
    * The path must then be absolute and clean and at least two components deep,
    * so `/srv` or `/` cannot be written by mistake.
    */
  def absentDirectory(path: String, recursive: Boolean = false): ApplyResource =
    if recursive then
      require(
        path.startsWith("/") && path.split('/').count(_.nonEmpty) >= 2 &&
          !path.endsWith("/") && !path.contains("//") &&
          !path.split('/').exists(c => c == "." || c == ".."),
        s"absentDirectory(recursive = true) needs an absolute, clean path at least two levels deep, not '$path'"
      )
    Directory(path, "", "", "", present = false, recursive = recursive)

  /** A symbolic link at `path` pointing to `target`; a link that points
    * elsewhere is replaced.
    */
  def symlink(path: String, target: String): ApplyResource =
    Symlink(path, target, present = true)

  /** The symbolic link gone. Nothing happens while there is none. */
  def absentSymlink(path: String): ApplyResource =
    Symlink(path, "", present = false)

  /** A package installed (`package` is a word Scala keeps for itself), through
    * apt or dnf, whichever the node has.
    *
    * @param version
    *   the version wanted; empty accepts any installed version
    * @param updateCache
    *   refresh the package index before installing
    */
  def pkg(
      name: String,
      version: String = "",
      updateCache: Boolean = false
  ): ApplyResource =
    Package(name, version, updateCache, present = true)

  /** The package removed (apt or dnf). Nothing happens while it is not
    * installed.
    */
  def absentPkg(name: String): ApplyResource =
    Package(name, "", updateCache = false, present = false)

  /** A systemd unit: by default enabled and running; None leaves either as it
    * is.
    */
  def service(
      unit: String,
      enabled: Option[Boolean] = Some(true),
      running: Option[Boolean] = Some(true)
  ): ApplyResource =
    Service(unit, enabled, running)

  /** A local user. `uid` -1, and an empty `group`, `home` or `shell`, are left
    * as they are (or the system's default for a new user). `groups` are the
    * supplementary groups, `system` makes a system account.
    */
  def user(
      name: String,
      uid: Int = -1,
      group: String = "",
      groups: List[String] = Nil,
      home: String = "",
      shell: String = "",
      system: Boolean = false
  ): ApplyResource =
    User(name, uid, group, groups, home, shell, system, present = true)

  /** The user gone. Nothing happens while there is none. */
  def absentUser(name: String): ApplyResource =
    User(name, -1, "", Nil, "", "", system = false, present = false)

  /** A local group; `gid` -1 accepts any, `system` makes a system group. */
  def group(
      name: String,
      gid: Int = -1,
      system: Boolean = false
  ): ApplyResource =
    Group(name, gid, system, present = true)

  /** The group gone. Nothing happens while there is none. */
  def absentGroup(name: String): ApplyResource =
    Group(name, -1, system = false, present = false)

  /** A kernel parameter, set now and (`persist`) at boot. */
  def sysctl(
      key: String,
      value: String,
      persist: Boolean = true
  ): ApplyResource =
    Sysctl(key, value, persist)

  /** A kernel module, loaded now and (`persist`) at boot. */
  def kernelModule(name: String, persist: Boolean = true): ApplyResource =
    KernelModule(name, persist)

  /** `line` is in the file; `matching` (a regular expression) names the line it
    * replaces.
    */
  def lineInFile(
      path: String,
      line: String,
      matching: String = ""
  ): ApplyResource =
    LineInFile(path, line, matching, present = true)

  /** Lines equal to `line`, or matching `matching`, are not in the file. */
  def absentLine(
      path: String,
      line: String,
      matching: String = ""
  ): ApplyResource =
    LineInFile(path, line, matching, present = false)

  /** A public key (`type key [comment]`) in the user's
    * `~/.ssh/authorized_keys`. It is found by its type and key, so a changed
    * comment is not a change.
    */
  def authorizedKey(user: String, key: String): ApplyResource =
    AuthorizedKey(user, key, present = true)

  /** The key gone from the user's `authorized_keys`. */
  def absentAuthorizedKey(user: String, key: String): ApplyResource =
    AuthorizedKey(user, key, present = false)

  /** An fstab entry, mounted by default; `mounted = None` leaves that alone. */
  def mount(
      path: String,
      device: String,
      fstype: String,
      options: String = "defaults",
      mounted: Option[Boolean] = Some(true)
  ): ApplyResource =
    Mount(path, device, fstype, options, mounted, present = true)

  /** The mount unmounted and its fstab entry removed. */
  def absentMount(path: String): ApplyResource =
    Mount(path, "", "", "", None, present = false)

  /** LNet on `net` (`tcp0`) on the interface that holds `ip`; `openPort` opens
    * 988/tcp when firewalld runs.
    */
  def lnetConfig(
      net: String,
      ip: String,
      openPort: Boolean = true
  ): ApplyResource =
    LnetConfig(net, ip, openPort)

  /** The Lustre file system `fsName` of the MGS `mgsNid` (`10.0.0.1@tcp`)
    * mounted at `path`; a dead mount is detached and mounted again.
    */
  def lustreMount(
      path: String,
      mgsNid: String,
      fsName: String,
      options: String = ""
  ): ApplyResource =
    LustreMount(path, mgsNid, fsName, options, present = true)

  /** The Lustre target `role` (`mgt`, `mdt0`, `ost3`) of the file system
    * `fsName` on `device`, formatted if blank and mounted at `path` (default
    * `/lustre/mgs`, `/lustre/<fsName>-<role>`). `mgsNid` is the MGS the MDTs
    * and OSTs register with (`10.0.0.1@tcp`).
    */
  def lustreTarget(
      role: String,
      device: String,
      fsName: String,
      mgsNid: String,
      path: String = ""
  ): ApplyResource =
    val mp =
      if path.nonEmpty then path
      else if role == "mgt" then "/lustre/mgs"
      else s"/lustre/$fsName-$role"
    LustreTarget(role, device, fsName, mgsNid, mp)

  /** The target `role` on `device` unmounted and its signatures wiped (all data
    * on it is lost). `fsName` names the default mount point. The device is only
    * wiped when it is a block device that is not mounted anywhere else.
    */
  def absentLustreTarget(
      role: String,
      device: String,
      fsName: String,
      path: String = ""
  ): ApplyResource =
    val mp =
      if path.nonEmpty then path
      else if role == "mgt" then "/lustre/mgs"
      else s"/lustre/$fsName-$role"
    LustreTarget(role, device, fsName, "", mp, present = false)

  /** The Lustre mount at `path` unmounted (a dead one detached). */
  def absentLustreMount(path: String): ApplyResource =
    LustreMount(path, "", "", "", present = false)

  /** A shell command (`sh -c`), made by `Command`. `label` names it in the plan
    * and in `after`/`notifies`, so it must be unique within a description.
    *
    * @param run
    *   the script
    * @param onlyIf
    *   a guard script: the command runs only when it exits 0
    * @param unless
    *   a guard script: the command runs only when it exits non-zero
    * @param creates
    *   a path: the command runs only when it does not exist
    * @param onChangeOnly
    *   run only when a resource that notifies this command changed
    * @param timeout
    *   seconds the command may take
    * @param secrets
    *   what to keep of the command's output, as secrets (see `SecretCapture`):
    *   the output is never printed, and a run stores it in the secret store
    * @param replaceSecrets
    *   with `secrets`: replace secrets that already have a value (without it,
    *   the command is not run when one has)
    */
  def command(
      label: String,
      run: String,
      onlyIf: String = "",
      unless: String = "",
      creates: String = "",
      onChangeOnly: Boolean = false,
      timeout: Int = 300,
      secrets: Option[SecretCapture] = None,
      replaceSecrets: Boolean = false
  ): ApplyResource =
    Command(
      label,
      run,
      onlyIf,
      unless,
      creates,
      onChangeOnly,
      timeout,
      capture = secrets,
      replaceSecrets = replaceSecrets
    )

  /** A `command` that also carries what the agent's `ApplyCerts` would do. */
  private def certCommand(spec: CertSpec)(
      label: String,
      run: String,
      unless: String,
      timeout: Int
  ): ApplyResource =
    Command(
      label,
      run,
      unless = unless,
      timeout = timeout,
      certs = Some(spec)
    )

  /** A `command` that also carries what the agent's `ApplyFetch` would do. */
  private def fetchCommand(spec: FetchSpec)(
      label: String,
      run: String,
      unless: String,
      timeout: Int
  ): ApplyResource =
    Command(
      label,
      run,
      unless = unless,
      timeout = timeout,
      fetch = Some(spec)
    )

  private def rabbitName(what: String, text: String): Unit =
    require(
      text.nonEmpty && !text.startsWith("-") && text.forall(c =>
        c.isLetterOrDigit || c == '_' || c == '-' || c == '.'
      ),
      s"$what must be letters, digits, underscores, hyphens and dots (not starting with a hyphen), not '$text'"
    )

  /** A vhost and its user on a RabbitMQ broker that runs as the container
    * `rabbitmq` on the node, as a description. The user has the password and
    * full permissions on the vhost, so a rotated password is applied by running
    * it again. It is `unchanged` while the vhost exists, the user can
    * authenticate with the password and has full permissions on it. With the
    * vhost `/` (always there) only the user is made. The broker is not touched
    * otherwise; with no running `rabbitmq` container the step fails and says
    * so. The agent runs `rabbitmqctl` itself (`ApplyRabbit`, policy operation
    * `apply-rabbit`); an agent without it gets the same steps as a script.
    */
  def rabbitAccount(
      label: String,
      vhost: String,
      user: String,
      password: Secret
  ): ApplyResource =
    rabbitName("a vhost", if vhost == "/" then "default" else vhost)
    rabbitName("a user", user)
    RabbitAccount(label, vhost, user, password, present = true)

  /** The vhost and the user gone from the broker, as a description: removed
    * when either exists in a running broker. With no running broker there is
    * nothing to remove.
    */
  def absentRabbitAccount(
      label: String,
      vhost: String,
      user: String
  ): ApplyResource =
    require(
      vhost != "/",
      "absentRabbitAccount does not remove the default vhost"
    )
    rabbitName("a vhost", vhost)
    rabbitName("a user", user)
    RabbitAccount(label, vhost, user, Secret(""), present = false)

  /** The CA behind a TLS server, as a description: the last certificate the
    * server presents (trust on first use), which must be self-signed and must
    * verify the server's own certificate. It is written to `caFile` (its
    * directory is made) and, unless `trust` is false, added to the system trust
    * store (a file in `anchorsDeb` where `update-ca-certificates` exists,
    * otherwise in `anchorsRpm`, followed by the matching refresh). It is
    * `unchanged` while `caFile` equals the CA the server presents now (and the
    * trust store holds it). The server must present at least the leaf and the
    * CA; `hint` is appended to the message when it does not.
    */
  def serverCa(
      label: String,
      host: String,
      port: Int,
      caFile: String,
      trust: Boolean = true,
      hint: String = "",
      anchorsDeb: String = "/usr/local/share/ca-certificates",
      anchorsRpm: String = "/etc/pki/ca-trust/source/anchors"
  ): ApplyResource =
    require(
      host.nonEmpty && host.forall(c =>
        c.isLetterOrDigit || c == '.' || c == '-'
      ),
      s"not a host name: '$host'"
    )
    require(port >= 1 && port <= 65535, s"not a port: $port")
    require(
      caFile.startsWith("/") && !caFile.endsWith("/"),
      s"caFile must be an absolute file path: '$caFile'"
    )
    require(
      !hint.exists(c => c == '"' || c == '$' || c == '`' || c == '\\'),
      "hint must not hold \" $ ` or \\"
    )
    val cf = Apply.quote(caFile)
    val parent = caFile.substring(0, caFile.lastIndexOf('/'))
    val dir = Apply.quote(if parent.isEmpty then "/" else parent)
    val chainTo =
      s"""chainTo() { openssl s_client -connect $host:$port -servername $host -showcerts </dev/null 2>/dev/null | awk -v d="$$1" '/-----BEGIN CERTIFICATE-----/{n++; p=1} p{print > (d "/c" n ".pem")} /-----END CERTIFICATE-----/{p=0}'; }"""
    val trustTarget =
      s"""if command -v update-ca-certificates >/dev/null 2>&1; then t=${Apply
          .quote(s"$anchorsDeb/orphera-test-ca.crt")}; else t=${Apply.quote(
          s"$anchorsRpm/orphera-test-ca.crt"
        )}; fi"""
    val current =
      if trust then s"""  $trustTarget
         |  cmp -s "$$D/c$$N.pem" $cf && cmp -s $cf "$$t" && R=0""".stripMargin
      else s"""  cmp -s "$$D/c$$N.pem" $cf && R=0"""
    val unless =
      s"""$chainTo
         |D=$$(mktemp -d)
         |chainTo "$$D"
         |N=$$(ls "$$D"/c*.pem 2>/dev/null | wc -l)
         |R=1
         |if [ "$$N" -ge 2 ]; then
         |$current
         |fi
         |rm -rf "$$D"
         |exit $$R""".stripMargin
    val more = if hint.isEmpty then "" else s" - $hint"
    val install =
      if trust then
        s"""$trustTarget
           |cp $cf "$$t"
           |if command -v update-ca-certificates >/dev/null 2>&1; then update-ca-certificates; else update-ca-trust; fi
           |""".stripMargin
      else ""
    val run =
      s"""set -e
         |$chainTo
         |mkdir -p $dir
         |D=$$(mktemp -d)
         |trap 'rm -rf "$$D"' EXIT
         |chainTo "$$D"
         |COUNT=$$(ls "$$D"/c*.pem 2>/dev/null | wc -l)
         |if [ "$$COUNT" -lt 2 ]; then
         |  echo "$host:$port presented $$COUNT certificate(s); expected leaf + CA$more" >&2
         |  exit 1
         |fi
         |cp "$$D/c$$COUNT.pem" $cf
         |openssl verify -CAfile $cf "$$D/c1.pem"
         |SUBJ=$$(openssl x509 -in $cf -noout -subject | sed 's/^subject=//')
         |ISS=$$(openssl x509 -in $cf -noout -issuer | sed 's/^issuer=//')
         |if [ "$$SUBJ" != "$$ISS" ]; then echo "last certificate is not self-signed: $$SUBJ / $$ISS" >&2; exit 1; fi
         |${install}echo "CA of $host:$port installed: $$SUBJ"""".stripMargin
    certCommand(
      CertSpec.ServerCa(host, port, caFile, trust, hint, anchorsDeb, anchorsRpm)
    )(label, run, unless = unless, timeout = 60)

  /** An apt repository with its signing key, as a description: the key fetched
    * from `keyUrl` and dearmored into `keyring`, and `sourcesFile` holding the
    * one line `deb [signed-by=<keyring>] <repository>` (`repository` is what
    * follows, such as `https://apt.example.com stable main`). It is `unchanged`
    * while the keyring is there and the sources file holds exactly that line
    * (and, when `offers` names a package, apt offers that package from the
    * repository's host). With `update` the run also refreshes the package lists
    * of this source alone (with up to three tries), so a package installed
    * right after sees it. The node needs `curl` and `gpg`.
    */
  def aptRepository(
      label: String,
      keyUrl: String,
      keyring: String,
      sourcesFile: String,
      repository: String,
      offers: String = "",
      update: Boolean = false,
      timeout: Int = 720
  ): ApplyResource =
    def absolute(what: String, path: String): Unit =
      require(
        path.startsWith("/") && !path.endsWith("/") && path.forall(c =>
          c.isLetterOrDigit || "/._-".contains(c)
        ),
        s"$what must be an absolute file path of letters, digits and / . _ -: '$path'"
      )
    absolute("keyring", keyring)
    absolute("sourcesFile", sourcesFile)
    require(
      keyUrl.startsWith("https://") && !keyUrl.exists(c =>
        c.isWhitespace || c == '\''
      ),
      s"keyUrl must be an https URL: '$keyUrl'"
    )
    require(
      repository.startsWith("https://") && repository.forall(c =>
        c.isLetterOrDigit || ":/._+~- ".contains(c)
      ),
      s"repository must start with https:// and hold letters, digits and : / . _ + ~ - and spaces: '$repository'"
    )
    require(
      offers.forall(c => c.isLetterOrDigit || "._+-".contains(c)),
      s"not a package name: '$offers'"
    )
    val line = s"deb [signed-by=$keyring] $repository"
    val host =
      repository.stripPrefix("https://").takeWhile(c => c != '/' && c != ' ')
    val offered = if offers.isEmpty then ""
    else
      s" && apt-cache policy ${Apply.quote(offers)} 2>/dev/null | grep -qF ${Apply.quote(host)}"
    val unless =
      s"""[ -s ${Apply.quote(keyring)} ] && [ "$$(cat ${Apply.quote(
          sourcesFile
        )} 2>/dev/null)" = ${Apply.quote(line)} ]$offered"""
    def parent(path: String): String =
      Apply.quote(if path.lastIndexOf('/') == 0 then "/"
      else path.substring(0, path.lastIndexOf('/')))
    val refresh =
      if update then
        s"""for try in 1 2 3; do timeout -k 10 180 apt-get update -o Dir::Etc::sourcelist=${Apply
            .quote(
              sourcesFile
            )} -o Dir::Etc::sourceparts=- -o APT::Get::List-Cleanup=0 && break; done
           |""".stripMargin
      else ""
    val check =
      if offers.isEmpty then ""
      else
        s"""apt-cache policy ${Apply.quote(offers)} | grep -qF ${Apply.quote(
            host
          )} || { echo "$offers is not offered by $host" >&2; exit 1; }
              |""".stripMargin
    val run =
      s"""set -e
         |install -d -m 755 ${parent(keyring)} ${parent(sourcesFile)}
         |curl -fsSL --retry 3 ${Apply.quote(
          keyUrl
        )} | gpg --dearmor --yes -o ${Apply.quote(keyring)}
         |[ -s ${Apply.quote(
          keyring
        )} ] || { echo "no key came from $keyUrl" >&2; exit 1; }
         |chmod 644 ${Apply.quote(keyring)}
         |printf '%s\\n' ${Apply.quote(line)} > ${Apply.quote(sourcesFile)}
         |$refresh$check""".stripMargin + s"""echo "apt repository $host configured""""
    fetchCommand(
      FetchSpec.AptRepository(
        keyUrl,
        keyring,
        sourcesFile,
        repository,
        offers,
        update
      )
    )(label, run, unless = unless, timeout = timeout)

  private def absoluteClean(what: String, path: String): Unit =
    require(
      path.startsWith("/") && !path.endsWith("/") && !path.contains(
        "//"
      ) && !path.split('/').contains("..") &&
        path.forall(c => c.isLetterOrDigit || "/._+-".contains(c)),
      s"$what must be a clean absolute file path of letters, digits and / . _ + -: '$path'"
    )

  private def plainUrl(url: String): Unit =
    require(
      (url.startsWith("https://") || url.startsWith("http://")) && !url.exists(
        c => c.isWhitespace || "'\"`$\\".contains(c)
      ),
      s"not a plain http(s) URL: '$url'"
    )

  /** A file downloaded to `path`, as a description. It is fetched to
    * `path.part` (with a line printed every 20 seconds, so that a long download
    * does not lose its connection to the agent), checked, and only then moved
    * into place; a failed download leaves nothing at `path`. `magic` is what
    * the file must start with (such as `QFI` for qcow2) and `sha256` its
    * checksum, each checked when given. It is `unchanged` while `path` is not
    * empty and passes the checks, or while `skipIf` (a shell test, such as "the
    * image is already in Glance") succeeds. A file that fails the checks is
    * fetched again.
    */
  def download(
      label: String,
      url: String,
      path: String,
      magic: String = "",
      sha256: String = "",
      skipIf: String = "",
      timeout: Int = 1800
  ): ApplyResource =
    plainUrl(url)
    absoluteClean("path", path)
    require(
      magic.length <= 8 && magic.forall(c => c.isLetterOrDigit),
      s"magic must be up to 8 letters or digits: '$magic'"
    )
    require(
      sha256.isEmpty || (sha256.length == 64 && sha256
        .forall(c => "0123456789abcdef".contains(c))),
      "sha256 must be 64 lower-case hex digits"
    )
    def ok(file: String): String =
      val f = Apply.quote(file)
      val tests =
        List(s"[ -s $f ]") :::
          (if magic.isEmpty then Nil
           else
             List(s"""[ "$$(head -c ${magic.length} $f 2>/dev/null)" = ${Apply
                 .quote(magic)} ]""")
          ) :::
          (if sha256.isEmpty then Nil
           else
             List(
               s"""[ "$$(sha256sum $f 2>/dev/null | cut -d' ' -f1)" = "$sha256" ]"""
             ))
      tests.mkString(" && ")
    val unless =
      if skipIf.isEmpty then ok(path) else s"$skipIf || { ${ok(path)}; }"
    val dir = Apply.quote(if path.lastIndexOf('/') == 0 then "/"
    else path.substring(0, path.lastIndexOf('/')))
    val run =
      s"""set -e
         |heartbeat() { "$$@" & P=$$!; N=0; while kill -0 $$P 2>/dev/null; do sleep 1; N=$$((N+1)); if [ $$((N % 20)) -eq 0 ]; then echo "still working ($$(date +%H:%M:%S))"; fi; done; wait $$P; }
         |mkdir -p $dir
         |rm -f ${Apply.quote(path + ".part")}
         |if ! heartbeat curl -fsSL --retry 3 --connect-timeout 30 -o ${Apply
          .quote(path + ".part")} ${Apply.quote(url)}; then
         |  rm -f ${Apply.quote(path + ".part")}
         |  echo "cannot download $url - put the file at $path and run again" >&2
         |  exit 1
         |fi
         |if ! { ${ok(path + ".part")}; }; then
         |  rm -f ${Apply.quote(path + ".part")}
         |  echo "the file from $url is not what was expected (magic '$magic', sha256 '$sha256')" >&2
         |  exit 1
         |fi
         |mv ${Apply.quote(path + ".part")} ${Apply.quote(path)}
         |ls -l ${Apply.quote(path)}""".stripMargin
    // A test of the caller's own (`skipIf`) is a script; only a download with
    // none is made by the agent.
    if skipIf.isEmpty then
      fetchCommand(FetchSpec.Download(url, path, magic, sha256))(
        label,
        run,
        unless = unless,
        timeout = timeout
      )
    else command(label, run, unless = unless, timeout = timeout)

  /** A Python virtual environment with packages installed, as a description:
    * `python3 -m venv path`, then (when `upgrade` is not empty) those packages
    * upgraded, then `packages` installed with pip, from `indexUrl` when given
    * (a local PyPI cache, say; its host is trusted). `verify` is a command to
    * run afterwards, its first word a file in the environment's `bin` (such as
    * `List("kolla-build", "--version")`). It is `unchanged` while
    * `path/bin/<binary>` exists. The node needs python3 with venv and pip.
    */
  def pythonVenv(
      label: String,
      path: String,
      packages: List[String],
      binary: String,
      upgrade: List[String] = Nil,
      indexUrl: String = "",
      verify: List[String] = Nil,
      timeout: Int = 900
  ): ApplyResource =
    absoluteClean("path", path)
    val spec = "[A-Za-z0-9._<>=!~,\\[\\]-]+"
    require(packages.nonEmpty, "pythonVenv needs at least one package")
    require(
      (packages ++ upgrade).forall(_.matches(spec)),
      s"pythonVenv: a package with other characters than letters, digits and . _ < > = ! ~ , [ ] - in ${packages ++ upgrade}"
    )
    require(
      binary.matches("[A-Za-z0-9._-]+"),
      s"pythonVenv: not a plain file name: '$binary'"
    )
    require(
      verify.forall(_.matches("[A-Za-z0-9._=/-]+")),
      s"pythonVenv: a verify word with other characters than letters, digits and . _ = / - in $verify"
    )
    require(
      verify.headOption.forall(_.matches("[A-Za-z0-9._-]+")),
      s"pythonVenv: the first word of verify must be a plain file name in bin: $verify"
    )
    val q = Apply.quote(path)
    val pip = Apply.quote(s"$path/bin/pip")
    val index =
      if indexUrl.isEmpty then ""
      else
        plainUrl(indexUrl)
        val host = java.net.URI(indexUrl).getHost
        require(host != null, s"pythonVenv: no host in '$indexUrl'")
        s"--index-url ${Apply.quote(indexUrl)} --trusted-host ${Apply.quote(host)} "
    val upgradeWords = upgrade.map(Apply.quote).mkString(" ")
    val upgrading =
      if upgrade.isEmpty then ""
      else s"$pip install --quiet --upgrade $upgradeWords\n"
    val verifyBinary =
      Apply.quote(s"$path/bin/${verify.headOption.getOrElse("")}")
    val verifyWords = verify.drop(1).map(Apply.quote).mkString(" ")
    val verifying =
      if verify.isEmpty then "" else s"$verifyBinary $verifyWords\n"
    val packageWords = packages.map(Apply.quote).mkString(" ")
    val done = Apply.quote(s"$label: installed in $path")
    val run =
      s"""set -e
         |python3 -m venv $q
         |$upgrading$pip install --quiet $index$packageWords
         |$verifying""".stripMargin + s"echo $done"
    command(label, run, creates = s"$path/bin/$binary", timeout = timeout)

  /** A shallow clone of one branch of a git repository, as a description:
    * `git clone --depth 1 -b branch url path`. It is `unchanged` while
    * `path/.git` exists; an existing clone is left as it is, never updated.
    */
  def gitCheckout(
      label: String,
      url: String,
      path: String,
      branch: String,
      timeout: Int = 600
  ): ApplyResource =
    plainUrl(url)
    absoluteClean("path", path)
    require(
      branch.matches("[A-Za-z0-9._/-]+"),
      s"gitCheckout: a branch name with other characters than letters, digits and . _ / - in '$branch'"
    )
    command(
      label,
      s"git clone -q --depth 1 -b ${Apply.quote(branch)} ${Apply.quote(url)} ${Apply.quote(path)}",
      creates = s"$path/.git",
      timeout = timeout
    )

  /** A check that files (or, with `directories`, directories) are there, as a
    * description: it changes nothing, reports `unchanged` while every path
    * exists, and otherwise fails naming the ones that are missing, with `hint`
    * (what to run to make them).
    */
  def requirePaths(
      label: String,
      paths: List[String],
      hint: String = "",
      directories: Boolean = false
  ): ApplyResource =
    require(paths.nonEmpty, "requirePaths needs at least one path")
    paths.foreach(absoluteClean("path", _))
    val test = if directories then "-d" else "-f"
    val unless =
      paths.map(p => s"[ $test ${Apply.quote(p)} ]").mkString(" && ")
    val kind = if directories then "directory" else "file"
    val tail = if hint.isEmpty then "" else s" - $hint"
    def report(p: String): String =
      val message = s"$label: the $kind $p is missing$tail"
      s"[ $test ${Apply.quote(p)} ] || { echo ${Apply.quote(message)} >&2; missing=1; }"
    val reports = paths.map(report).mkString("\n")
    val run = s"missing=0\n$reports\nexit $$missing"
    command(label, run, unless = unless)

  // The extensions of a server certificate: the names it is good for, no CA, for a TLS server (and, with
  // `clientAuth`, for a TLS client too).
  private def serverExtensions(
      dnsNames: List[String],
      ipAddresses: List[String],
      clientAuth: Boolean = false
  ): String =
    val names = dnsNames.map(d => s"DNS:$d") ++ ipAddresses.map(i => s"IP:$i")
    val usage = if clientAuth then "serverAuth,clientAuth" else "serverAuth"
    s"subjectAltName=${names.mkString(",")}\nbasicConstraints=CA:FALSE\nkeyUsage=digitalSignature,keyEncipherment\nextendedKeyUsage=$usage"

  // Shell tests that the certificate at `quotedCert` names every one of the given names (and no name only by its start).
  private def namesCovered(
      quotedCert: String,
      dnsNames: List[String],
      ipAddresses: List[String]
  ): List[String] =
    def literal(text: String): String =
      text.flatMap(ch => if "*.".contains(ch) then s"\\$ch" else ch.toString)
    (dnsNames.map(d => s"DNS:${literal(d)}") ++ ipAddresses.map(i =>
      s"IP Address:${literal(i)}"
    )).map(n =>
      s"""openssl x509 -in $quotedCert -noout -text | grep -qE ${Apply.quote(
          s"(^|[[:space:]])$n(,|$$)"
        )}"""
    )

  private def checkNames(
      what: String,
      dnsNames: List[String],
      ipAddresses: List[String]
  ): Unit =
    require(
      dnsNames.forall(_.matches("[A-Za-z0-9*.-]+")),
      s"$what: a DNS name with other characters than letters, digits and * . - in $dnsNames"
    )
    require(
      ipAddresses.forall(_.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")),
      s"$what: not an IPv4 address in $ipAddresses"
    )

  /** A certificate authority for a test or lab, as a description: a private key
    * `dir/ca.key` (mode 0600) and a self-signed certificate `dir/ca.crt`, made
    * with `openssl` when neither is there. The CA is made once and then reused,
    * so the CA that clients already trust never changes under them. It is
    * `unchanged` while both files exist. If only one exists the step fails and
    * touches neither: the other is to be restored or the survivor removed by
    * hand. The directory must exist (make it with `directory`, mode 0700). It
    * is not a CA for production: its key sits on the node that signs.
    */
  def x509Ca(
      label: String,
      dir: String,
      commonName: String,
      days: Int = 3650,
      keyBits: Int = 4096
  ): ApplyResource =
    absoluteClean("dir", dir)
    require(
      commonName.matches("[A-Za-z0-9 ._-]+"),
      s"x509Ca: a common name with other characters than letters, digits, spaces and . _ - : '$commonName'"
    )
    require(days >= 1 && days <= 36500, s"x509Ca: days out of range: $days")
    require(
      Set(2048, 3072, 4096).contains(keyBits),
      s"x509Ca: key bits must be 2048, 3072 or 4096, not $keyBits"
    )
    val key = Apply.quote(s"$dir/ca.key")
    val crt = Apply.quote(s"$dir/ca.crt")
    val half =
      Apply.quote(
        s"$label: only one of ca.key and ca.crt is in $dir - restore the other, or remove this one and run again"
      )
    val run =
      s"""set -e
         |if [ -e $key ] || [ -e $crt ]; then echo $half >&2; exit 1; fi
         |openssl req -x509 -newkey rsa:$keyBits -nodes -keyout $key -out $crt -days $days -subj ${Apply
          .quote(s"/CN=$commonName")} >/dev/null 2>&1
         |chmod 600 $key
         |echo ${Apply.quote(s"test CA made in $dir")}""".stripMargin
    certCommand(CertSpec.Ca(dir, commonName, days, keyBits))(
      label,
      run,
      unless = s"[ -f $key ] && [ -f $crt ]",
      timeout = 120
    )

  /** A server key and a certificate for it signed by a CA on the same node (one
    * made with `x509Ca`), as a description. The key is made on the spot (mode
    * 0600), a request for `commonName` with the subject alternative names
    * `dnsNames` and `ipAddresses` is signed with the CA's key for `days`, and
    * both files go in place together. It is `unchanged` while the key and
    * certificate exist, the certificate verifies against the CA, belongs to the
    * key, names every one of the given names, and is good for at least
    * `renewDays` more; otherwise a new key and certificate are made, so a
    * changed address, an expired certificate or a key that does not fit is put
    * right. The CA's certificate and key must be there.
    */
  def x509Certificate(
      label: String,
      key: String,
      cert: String,
      caCert: String,
      caKey: String,
      commonName: String,
      dnsNames: List[String] = Nil,
      ipAddresses: List[String] = Nil,
      days: Int = 825,
      renewDays: Int = 30,
      keyBits: Int = 2048
  ): ApplyResource =
    List(key, cert, caCert, caKey).foreach(absoluteClean("path", _))
    require(
      commonName.matches("[A-Za-z0-9 ._-]+"),
      s"x509Certificate: a common name with other characters than letters, digits, spaces and . _ - : '$commonName'"
    )
    require(
      dnsNames.nonEmpty || ipAddresses.nonEmpty,
      "x509Certificate needs at least one DNS name or IP address"
    )
    require(
      dnsNames.forall(_.matches("[A-Za-z0-9*.-]+")),
      s"x509Certificate: a DNS name with other characters than letters, digits and * . - in $dnsNames"
    )
    require(
      ipAddresses.forall(_.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")),
      s"x509Certificate: not an IPv4 address in $ipAddresses"
    )
    require(
      days >= 1 && days <= 3650 && renewDays >= 0 && renewDays < days,
      s"x509Certificate: days $days and renewDays $renewDays out of range"
    )
    require(
      Set(2048, 3072, 4096).contains(keyBits),
      s"x509Certificate: key bits must be 2048, 3072 or 4096, not $keyBits"
    )
    val k = Apply.quote(key)
    val c = Apply.quote(cert)
    val ca = Apply.quote(caCert)
    val cak = Apply.quote(caKey)
    val ext = serverExtensions(dnsNames, ipAddresses)
    val covers = namesCovered(c, dnsNames, ipAddresses)
    val unless = (List(
      s"[ -f $k ]",
      s"[ -f $c ]",
      s"openssl verify -CAfile $ca $c >/dev/null 2>&1",
      s"""[ "$$(openssl x509 -in $c -noout -pubkey)" = "$$(openssl pkey -in $k -pubout)" ]""",
      s"openssl x509 -in $c -noout -checkend ${renewDays * 86400} >/dev/null"
    ) ++ covers).mkString(" && ")
    val tmpBase = Apply.quote(s"$cert.work")
    val run =
      s"""set -e
         |[ -f $ca ] && [ -f $cak ] || { echo ${Apply.quote(
          s"$label: the CA certificate $caCert or its key $caKey is missing"
        )} >&2; exit 1; }
         |W=$tmpBase
         |rm -rf "$$W"; mkdir -m 700 "$$W"
         |trap 'rm -rf "$$W"' EXIT
         |cat > "$$W/ext" <<'EXT'
         |$ext
         |EXT
         |openssl req -newkey rsa:$keyBits -nodes -keyout "$$W/key" -out "$$W/csr" -subj ${Apply
          .quote(s"/CN=$commonName")} >/dev/null 2>&1
         |openssl x509 -req -in "$$W/csr" -CA $ca -CAkey $cak -CAcreateserial -out "$$W/crt" -days $days -extfile "$$W/ext" >/dev/null 2>&1
         |chmod 600 "$$W/key"
         |chmod 644 "$$W/crt"
         |mv "$$W/key" $k
         |mv "$$W/crt" $c
         |echo ${Apply.quote(
          s"certificate made for $commonName"
        )}""".stripMargin
    certCommand(
      CertSpec.ServerCertificate(
        key,
        cert,
        caCert,
        caKey,
        commonName,
        dnsNames,
        ipAddresses,
        days,
        renewDays,
        keyBits
      )
    )(label, run, unless = unless, timeout = 120)

  /** A private key and a certificate request for it, as a description, to be
    * signed elsewhere (see `x509Sign`). The key is made once, with the mode
    * `keyMode`, and kept; the request (`commonName`, mode `csrMode`) is made
    * from it when it is missing or is not for that key. It is `unchanged` while
    * both exist and belong together. The directory must exist.
    */
  def x509Request(
      label: String,
      key: String,
      csr: String,
      commonName: String,
      keyBits: Int = 2048,
      keyMode: String = "0600",
      csrMode: String = "0644"
  ): ApplyResource =
    List(key, csr).foreach(absoluteClean("path", _))
    require(
      commonName.matches("[A-Za-z0-9 ._-]+"),
      s"x509Request: a common name with other characters than letters, digits, spaces and . _ - : '$commonName'"
    )
    require(
      Set(2048, 3072, 4096).contains(keyBits),
      s"x509Request: key bits must be 2048, 3072 or 4096, not $keyBits"
    )
    require(
      keyMode.matches("0[0-7]{3}") && csrMode.matches("0[0-7]{3}"),
      s"x509Request: not file modes: '$keyMode', '$csrMode'"
    )
    val k = Apply.quote(key)
    val r = Apply.quote(csr)
    val unless =
      s"""[ -f $k ] && [ -f $r ] && openssl req -in $r -noout -verify >/dev/null 2>&1 && [ "$$(openssl req -in $r -noout -pubkey)" = "$$(openssl pkey -in $k -pubout)" ]"""
    val run =
      s"""set -e
         |if [ ! -f $k ]; then ( umask 077; openssl genrsa -out $k $keyBits >/dev/null 2>&1 ); fi
         |chmod ${keyMode.drop(1)} $k
         |openssl req -new -key $k -out $r -subj ${Apply.quote(
          s"/CN=$commonName"
        )}
         |chmod ${csrMode.drop(1)} $r
         |echo ${Apply.quote(
          s"key and certificate request ready: $csr"
        )}""".stripMargin
    certCommand(
      CertSpec.Request(key, csr, commonName, keyBits, keyMode, csrMode)
    )(label, run, unless = unless, timeout = 120)

  /** A certificate request signed with a CA on this node, as a description: the
    * request in `csr` (made elsewhere with `x509Request`) is signed with the
    * CA's key and the certificate written to `cert`, for `days`. By default it
    * is a server certificate naming `dnsNames` and `ipAddresses`; with `subCa`
    * it is a sub-CA certificate (a CA that may sign only end certificates,
    * `pathlen:0`) and needs no names. `caCopy`, when given, is a copy of the CA
    * certificate at that path. It is `unchanged` while the certificate belongs
    * to the key in the request, verifies against the CA, names every name, has
    * at least `renewDays` left and the copy is the CA certificate; otherwise a
    * new certificate is signed for the request. A request that does not verify
    * fails the step. With `clientAuth` the certificate is good for TLS clients
    * as well as servers (extended key usage serverAuth and clientAuth), as
    * mutual TLS needs; a certificate signed without it is then not current and
    * is signed again.
    */
  def x509Sign(
      label: String,
      csr: String,
      cert: String,
      caCert: String,
      caKey: String,
      dnsNames: List[String] = Nil,
      ipAddresses: List[String] = Nil,
      days: Int = 825,
      renewDays: Int = 30,
      caCopy: String = "",
      subCa: Boolean = false,
      clientAuth: Boolean = false
  ): ApplyResource =
    (List(csr, cert, caCert, caKey) ++ List(caCopy).filter(_.nonEmpty))
      .foreach(absoluteClean("path", _))
    checkNames("x509Sign", dnsNames, ipAddresses)
    require(
      subCa || dnsNames.nonEmpty || ipAddresses.nonEmpty,
      "x509Sign needs at least one DNS name or IP address, or subCa"
    )
    require(
      !subCa || (dnsNames.isEmpty && ipAddresses.isEmpty),
      "x509Sign: a sub-CA certificate has no names"
    )
    require(
      !(subCa && clientAuth),
      "x509Sign: a sub-CA certificate has no clientAuth"
    )
    require(
      days >= 1 && days <= 36500 && renewDays >= 0 && renewDays < days,
      s"x509Sign: days $days and renewDays $renewDays out of range"
    )
    val r = Apply.quote(csr)
    val c = Apply.quote(cert)
    val ca = Apply.quote(caCert)
    val cak = Apply.quote(caKey)
    val ext =
      if subCa then
        "basicConstraints = critical, CA:TRUE, pathlen:0\nkeyUsage = critical, keyCertSign, cRLSign\nsubjectKeyIdentifier = hash\nauthorityKeyIdentifier = keyid,issuer"
      else serverExtensions(dnsNames, ipAddresses, clientAuth)
    val clientTest =
      if clientAuth then
        List(
          s"""openssl x509 -in $c -noout -text | grep -q "TLS Web Client Authentication""""
        )
      else Nil
    val copyTest =
      if caCopy.isEmpty then Nil
      else List(s"cmp -s $ca ${Apply.quote(caCopy)}")
    val unless = (List(
      s"[ -f $c ]",
      s"""[ "$$(openssl x509 -in $c -noout -pubkey)" = "$$(openssl req -in $r -noout -pubkey)" ]""",
      s"openssl verify -CAfile $ca $c >/dev/null 2>&1",
      s"openssl x509 -in $c -noout -checkend ${renewDays * 86400} >/dev/null"
    ) ++ namesCovered(c, dnsNames, ipAddresses) ++ clientTest ++ copyTest)
      .mkString(" && ")
    val work = Apply.quote(s"$cert.work")
    val copy =
      if caCopy.isEmpty then "" else s"cp $ca ${Apply.quote(caCopy)}\n"
    val run =
      s"""set -e
         |[ -f $ca ] && [ -f $cak ] || { echo ${Apply.quote(
          s"$label: the CA certificate $caCert or its key $caKey is missing"
        )} >&2; exit 1; }
         |openssl req -in $r -noout -verify
         |W=$work
         |rm -rf "$$W"; mkdir -m 700 "$$W"
         |trap 'rm -rf "$$W"' EXIT
         |cat > "$$W/ext" <<'EXT'
         |$ext
         |EXT
         |openssl x509 -req -in $r -CA $ca -CAkey $cak -CAcreateserial -out "$$W/crt" -days $days -sha256 -extfile "$$W/ext" >/dev/null 2>&1
         |openssl verify -CAfile $ca "$$W/crt" >/dev/null
         |chmod 644 "$$W/crt"
         |mv "$$W/crt" $c
         |${copy}echo ${Apply.quote(
          s"signed a certificate for $csr"
        )}""".stripMargin
    certCommand(
      CertSpec.Sign(
        csr,
        cert,
        caCert,
        caKey,
        caCopy,
        dnsNames,
        ipAddresses,
        days,
        renewDays,
        subCa,
        clientAuth
      )
    )(label, run, unless = unless, timeout = 120)

  /** A certificate chain written beside its certificate, as a description:
    * `chain` is the certificate followed by the CA certificate, with mode
    * `chainMode` (owned by whoever runs the agent, which is root). `caCopy`,
    * when given, is a copy of the CA certificate at that path. `key`, when
    * given, must be the private key of the certificate. The certificate must
    * verify against the CA. It is `unchanged` while the chain (and the copy)
    * are as they should be and the checks pass; a certificate that is not for
    * the key, or does not verify, fails the step and leaves the old files.
    * Needs `openssl` on the node.
    */
  def certificateChain(
      label: String,
      cert: String,
      ca: String,
      chain: String,
      key: String = "",
      caCopy: String = "",
      chainMode: String = "0644"
  ): ApplyResource =
    (List(cert, ca, chain) ++ List(key, caCopy).filter(_.nonEmpty))
      .foreach(absoluteClean("path", _))
    require(
      chainMode.matches("0[0-7]{3}"),
      s"certificateChain: not a file mode: '$chainMode'"
    )
    val c = Apply.quote(cert)
    val a = Apply.quote(ca)
    val ch = Apply.quote(chain)
    val keyTest =
      if key.isEmpty then ""
      else
        s"""[ "$$(openssl x509 -in $c -noout -pubkey)" = "$$(openssl pkey -in ${Apply
            .quote(key)} -pubout)" ] && """
    val copyTest =
      if caCopy.isEmpty then "" else s"cmp -s $a ${Apply.quote(caCopy)} && "
    val unless =
      s"""${keyTest}${copyTest}openssl verify -CAfile $a $c >/dev/null 2>&1 && [ -f $ch ] && cat $c $a | cmp -s - $ch"""
    val mismatch =
      Apply.quote(s"$label: the certificate $cert is not for the key $key")
    val keyCheck =
      if key.isEmpty then ""
      else
        s"""if [ "$$(openssl x509 -in $c -noout -pubkey)" != "$$(openssl pkey -in ${Apply
            .quote(key)} -pubout)" ]; then echo $mismatch >&2; exit 1; fi
           |""".stripMargin
    val copy =
      if caCopy.isEmpty then ""
      else s"cp $a ${Apply.quote(caCopy)}\n"
    val run =
      s"""set -e
         |${keyCheck}openssl verify -CAfile $a $c
         |${copy}cat $c $a > $ch.new
         |chmod ${chainMode.drop(1)} $ch.new
         |mv $ch.new $ch""".stripMargin
    certCommand(CertSpec.Chain(cert, ca, chain, key, caCopy, chainMode))(
      label,
      run,
      unless = unless,
      timeout = 120
    )

  /** A CA certificate trusted by the whole system, as a description: it is
    * copied to the CA directory of the distribution (under
    * `/usr/local/share/ca-certificates` on Debian-family hosts, under
    * `/etc/pki/ca-trust/source/anchors` on Red Hat-family ones) as `<name>.crt`
    * and the system's trust store is rebuilt. It is `unchanged` while the copy
    * is the same as the certificate.
    */
  def trustedCa(
      label: String,
      ca: String,
      name: String = "orphera-test-ca"
  ): ApplyResource =
    absoluteClean("ca", ca)
    require(
      name.matches("[A-Za-z0-9._-]+"),
      s"trustedCa: not a plain file name: '$name'"
    )
    val a = Apply.quote(ca)
    val target =
      s"""if command -v update-ca-certificates >/dev/null 2>&1; then t=/usr/local/share/ca-certificates/$name.crt; else t=/etc/pki/ca-trust/source/anchors/$name.crt; fi"""
    val unless = s"""$target; cmp -s $a "$$t""""
    val run =
      s"""set -e
         |$target
         |cp $a "$$t"
         |if command -v update-ca-certificates >/dev/null 2>&1; then update-ca-certificates; else update-ca-trust; fi""".stripMargin
    certCommand(CertSpec.Trust(ca, name))(
      label,
      run,
      unless = unless,
      timeout = 120
    )

  /** A CA certificate taken out of the system's trust store, as a description:
    * `<name>.crt` is removed from the CA directory of the distribution (both
    * the Debian-family and the Red Hat-family one) and the store is rebuilt
    * from scratch. It is `unchanged` while the file is not there.
    */
  def absentTrustedCa(
      label: String,
      name: String = "orphera-test-ca"
  ): ApplyResource =
    require(
      name.matches("[A-Za-z0-9._-]+"),
      s"absentTrustedCa: not a plain file name: '$name'"
    )
    val deb = s"/usr/local/share/ca-certificates/$name.crt"
    val rpm = s"/etc/pki/ca-trust/source/anchors/$name.crt"
    val unless = s"[ ! -e $deb ] && [ ! -e $rpm ]"
    val run =
      s"""set -e
         |rm -f $deb $rpm
         |if command -v update-ca-certificates >/dev/null 2>&1; then update-ca-certificates --fresh; elif command -v update-ca-trust >/dev/null 2>&1; then update-ca-trust; fi""".stripMargin
    certCommand(CertSpec.TrustGone(name))(
      label,
      run,
      unless = unless,
      timeout = 120
    )

  /** A note of what some files held, as a description, so a service that reads
    * them only at start can be restarted when they change: the `sha256sum` of
    * every one of `paths` is kept in `stamp` (a file in an existing directory;
    * no secret is in it, only hashes). It is `unchanged` while the files still
    * give the same hashes, and `changed` on the first run and whenever one of
    * them differs, so `notifies(service)` restarts the service exactly then. It
    * fails, and keeps the old note, when one of the files is missing.
    */
  def contentStamp(
      label: String,
      stamp: String,
      paths: List[String]
  ): ApplyResource =
    absoluteClean("stamp", stamp)
    require(paths.nonEmpty, "contentStamp: no files to note")
    paths.foreach(p => absoluteClean("path", p))
    val files = paths.map(Apply.quote).mkString(" ")
    val st = Apply.quote(stamp)
    val tmp = Apply.quote(s"$stamp.new")
    command(
      label,
      s"""set -e
         |sha256sum $files > $tmp
         |mv $tmp $st
         |echo ${Apply.quote(
          s"noted the contents of ${paths.size} file(s)"
        )}""".stripMargin,
      unless = s"sha256sum $files 2>/dev/null | cmp -s - $st",
      timeout = 60
    )

  /** The key `rndc` and BIND9 share, as a description: a file `path` (mode
    * 0600) in BIND's `key "name" { algorithm ...; secret "..."; };` form with a
    * random 256-bit secret, made once with `openssl rand`. It is `unchanged`
    * while the file exists and is not empty, so the key never changes under the
    * servers and tools that already hold it. The directory must exist.
    */
  def bindRndcKey(
      label: String,
      path: String,
      name: String = "designate",
      algorithm: String = "hmac-sha256"
  ): ApplyResource =
    absoluteClean("path", path)
    require(
      name.matches("[A-Za-z0-9._-]+"),
      s"bindRndcKey: not a plain key name: '$name'"
    )
    require(
      Set("hmac-sha256", "hmac-sha384", "hmac-sha512").contains(algorithm),
      s"bindRndcKey: unknown algorithm: '$algorithm'"
    )
    val p = Apply.quote(path)
    val tmp = Apply.quote(s"$path.new")
    command(
      label,
      s"""set -e
         |umask 077
         |SECRET=$$(openssl rand -base64 32)
         |printf 'key "%s" {\n    algorithm %s;\n    secret "%s";\n};\n' ${Apply
          .quote(name)} ${Apply.quote(algorithm)} "$$SECRET" > $tmp
         |mv $tmp $p
         |echo ${Apply.quote("rndc key made")}""".stripMargin,
      unless = s"[ -s $p ]",
      timeout = 60
    )

  /** Two certificate authorities and a client certificate for mutual TLS, as a
    * description, in `dir` (made with mode 0700 if missing): `server_ca` and
    * `client_ca`, each a private key protected by `passphrase` (AES-256) and a
    * self-signed CA certificate (`.key.pem`, `.cert.pem`), and a client key and
    * certificate (CN `octavia-controller`, client authentication only) signed
    * by the client CA, which are also kept as `client.cert-and-key.pem`, the
    * certificate followed by the key. All files are mode 0600. It is made for
    * Octavia: the amphorae trust the client CA for the controller, the
    * controller trusts the server CA for the amphorae. It is `unchanged` while
    * every file exists, the passphrase opens both CA keys and the client
    * certificate verifies against the client CA; otherwise all of it is made
    * again, so a changed passphrase gives new authorities. Needs `openssl`.
    */
  def mutualTlsCertificates(
      label: String,
      dir: String,
      passphrase: Secret,
      days: Int = 3650
  ): ApplyResource =
    absoluteClean("dir", dir)
    require(days >= 1 && days <= 36500, s"mutualTlsCertificates: days $days")
    require(
      passphrase.reveal.nonEmpty,
      "mutualTlsCertificates: an empty passphrase"
    )
    val files = List(
      "server_ca.key.pem",
      "server_ca.cert.pem",
      "client_ca.key.pem",
      "client_ca.cert.pem",
      "client.cert-and-key.pem"
    )
    def fill(text: String): String =
      text
        .replace("@@DAYS@@", days.toString)
        .replace("@@D@@", Apply.quote(dir))
        .replace("@@P@@", Apply.quote(passphrase.reveal))
    val unless = fill(
      "D=@@D@@; P=@@P@@; export P\n" +
        files.map(f => s"""[ -s "$$D/$f" ] || exit 1""").mkString("\n") +
        """
          |openssl rsa -in "$D/server_ca.key.pem" -passin env:P -noout 2>/dev/null || exit 1
          |openssl rsa -in "$D/client_ca.key.pem" -passin env:P -noout 2>/dev/null || exit 1
          |openssl verify -CAfile "$D/client_ca.cert.pem" "$D/client.cert.pem" >/dev/null 2>&1 || exit 1
          |exit 0""".stripMargin
    )
    val run = fill(
      """set -e
        |D=@@D@@
        |P=@@P@@; export P
        |umask 077
        |mkdir -p "$D"
        |chmod 700 "$D"
        |cd "$D"
        |rm -f server_ca.key.pem server_ca.cert.pem client_ca.key.pem client_ca.cert.pem client.key.pem client.cert.pem client.cert-and-key.pem client.csr.pem client.ext client_ca.cert.srl
        |for ca in server client; do
        |  openssl genrsa -aes256 -passout env:P -out ${ca}_ca.key.pem 2048 >/dev/null 2>&1
        |  openssl req -x509 -new -key ${ca}_ca.key.pem -passin env:P -days @@DAYS@@ -sha256 -subj "/O=Orphera/CN=Orphera Octavia $ca CA" -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign" -out ${ca}_ca.cert.pem
        |done
        |openssl genrsa -out client.key.pem 2048 >/dev/null 2>&1
        |openssl req -new -key client.key.pem -subj "/O=Orphera/CN=octavia-controller" -out client.csr.pem
        |printf 'basicConstraints=CA:FALSE\nkeyUsage=digitalSignature,keyEncipherment\nextendedKeyUsage=clientAuth\n' > client.ext
        |openssl x509 -req -in client.csr.pem -CA client_ca.cert.pem -CAkey client_ca.key.pem -passin env:P -CAcreateserial -days @@DAYS@@ -sha256 -extfile client.ext -out client.cert.pem >/dev/null 2>&1
        |cat client.cert.pem client.key.pem > client.cert-and-key.pem
        |rm -f client.ext client.csr.pem client_ca.cert.srl
        |chmod 600 ./*
        |openssl verify -CAfile client_ca.cert.pem client.cert.pem >/dev/null
        |echo "certificates made"
        |""".stripMargin
    )
    command(label, run, unless = unless, timeout = 180)

  /** Files copied from the node into a directory of their own, owned by the
    * user a container image runs as, as a description. `dir` is made with
    * `dirMode`; each of `files` (a source path and a mode) is copied into it
    * under its own name with its mode, and the directory and files are given to
    * the uid and gid `id -u` and `id -g` print in `podman run` of `image`
    * (whoever that is, so the container can read what it was given). It is
    * `unchanged` while the image is there, every copy equals its source and has
    * that owner. Needs `podman` on the node.
    */
  def copyForImageUser(
      label: String,
      image: String,
      dir: String,
      files: List[(String, String)],
      dirMode: String = "0750"
  ): ApplyResource =
    absoluteClean("dir", dir)
    require(
      image.nonEmpty && !image.exists(c => c.isWhitespace || c == '\''),
      s"copyForImageUser: an image reference with a space or a quote in '$image'"
    )
    require(files.nonEmpty, "copyForImageUser: no files")
    require(
      dirMode.matches("0[0-7]{3}"),
      s"copyForImageUser: not a mode: '$dirMode'"
    )
    files.foreach { (src, mode) =>
      absoluteClean("source", src)
      require(
        mode.matches("0[0-7]{3}"),
        s"copyForImageUser: not a mode: '$mode'"
      )
    }
    val img = Apply.quote(image)
    val d = Apply.quote(dir)
    def target(src: String): String =
      Apply.quote(s"$dir/${src.substring(src.lastIndexOf('/') + 1)}")
    val who =
      s"""U=$$(podman run --rm --entrypoint id $img -u); G=$$(podman run --rm --entrypoint id $img -g)"""
    val unless =
      s"""podman image exists $img && $who && """ +
        files
          .map((src, _) =>
            s"""cmp -s ${Apply.quote(src)} ${target(
                src
              )} && [ "$$(stat -c %u:%g ${target(
                src
              )})" = "$$U:$$G" ]"""
          )
          .mkString(" && ")
    val run =
      s"""set -e
         |$who
         |mkdir -p $d
         |chmod ${dirMode.drop(1)} $d
         |${files
          .map((src, mode) =>
            s"cp ${Apply.quote(src)} ${target(src)}\nchmod ${mode.drop(1)} ${target(src)}"
          )
          .mkString("\n")}
         |chown $$U:$$G $d ${files.map((src, _) => target(src)).mkString(" ")}
         |echo ${Apply.quote(
          s"files for the image user in $dir"
        )}""".stripMargin
    command(label, run, unless = unless, timeout = 120)

  /** Python packages installed with the Python of a container image, as a
    * description, so they match the Python in that image: `podman run` of
    * `image` runs `pip install --no-deps --upgrade --target /out packages` with
    * `target` mounted as `/out`, makes it world-readable and checks that
    * `module` can be imported from there. It is `unchanged` while
    * `target/<module>/__init__.py` exists. The image's own
    * `/var/lib/kolla/venv/bin/python` is used when it has one, python3
    * otherwise.
    */
  def pythonPackagesInImage(
      label: String,
      image: String,
      target: String,
      packages: List[String],
      module: String,
      timeout: Int = 300
  ): ApplyResource =
    absoluteClean("target", target)
    require(
      image.nonEmpty && !image.exists(c => c.isWhitespace || c == '\''),
      s"pythonPackagesInImage: an image reference with a space or a quote in '$image'"
    )
    require(
      packages.nonEmpty && packages.forall(_.matches("[A-Za-z0-9._<>=!~,-]+")),
      s"pythonPackagesInImage: no packages, or a package with other characters than letters, digits and . _ < > = ! ~ , - in $packages"
    )
    require(
      module.matches("[A-Za-z_][A-Za-z0-9_]*"),
      s"pythonPackagesInImage: not a module name: '$module'"
    )
    val pkgs = packages.mkString(" ")
    val mount = Apply.quote(s"$target:/out:z")
    val img = Apply.quote(image)
    val run =
      s"""set -e
         |podman run --rm --user root --entrypoint sh -v $mount $img -c '
         |PY=/var/lib/kolla/venv/bin/python; [ -x "$$PY" ] || PY=$$(command -v python3)
         |"$$PY" -m pip install --no-deps --upgrade --target /out $pkgs || { echo "pip is not usable in the image" >&2; exit 1; }
         |chmod -R a+rX /out
         |PYTHONPATH=/out "$$PY" -c "import $module; print(\\"$module\\", \\"installed\\")"'""".stripMargin
    command(
      label,
      run,
      creates = s"$target/$module/__init__.py",
      timeout = timeout
    )

  /** Files taken out of a `.tar.gz` archive from `url` and installed with
    * `mode`, as a description: each pair is the path inside the archive and the
    * file to make (its directory is made). It is `unchanged` while every target
    * exists (and is executable when `mode` makes it so for its owner). The node
    * needs `curl` and `tar`.
    */
  def archiveFiles(
      label: String,
      url: String,
      files: List[(String, String)],
      mode: String = "0755",
      timeout: Int = 300
  ): ApplyResource =
    plainUrl(url)
    require(files.nonEmpty, "archiveFiles needs at least one file")
    require(
      mode.length == 4 && mode.forall(c => c >= '0' && c <= '7'),
      s"mode must be four octal digits: '$mode'"
    )
    files.foreach { (inside, target) =>
      require(
        inside.nonEmpty && !inside
          .startsWith("/") && !inside.split('/').contains("..") &&
          inside.forall(c => c.isLetterOrDigit || "/._+-".contains(c)),
        s"not a path inside an archive: '$inside'"
      )
      absoluteClean("target", target)
    }
    val executable = ((mode(1) - '0') & 1) == 1
    val unless = files
      .map((_, target) =>
        s"[ ${if executable then "-x" else "-f"} ${Apply.quote(target)} ]"
      )
      .mkString(" && ")
    val installs = files
      .map { (inside, target) =>
        s"""[ -f "$$T/$inside" ] || { echo "${inside} is not in the archive from $url" >&2; exit 1; }
         |install -m $mode -D "$$T/$inside" ${Apply.quote(
            target
          )}""".stripMargin
      }
      .mkString("\n")
    val run =
      s"""set -e
         |T=$$(mktemp -d)
         |trap 'rm -rf "$$T"' EXIT
         |curl -fsSL --retry 3 --connect-timeout 30 -o "$$T/archive.tar.gz" ${Apply
          .quote(url)}
         |tar xzf "$$T/archive.tar.gz" -C "$$T"
         |$installs
         |echo "installed ${files.map(_._2).mkString(", ")}"""".stripMargin
    command(label, run, unless = unless, timeout = timeout)

  /** One Keystone service of a registration: its name, its type and the URL of
    * its public, internal and admin endpoints. `adminUrl` is the URL of the
    * admin endpoint when that differs from `url` (Swift's admin endpoint has no
    * project in it).
    */
  final case class KeystoneService(
      name: String,
      serviceType: String,
      url: String,
      adminUrl: Option[String] = None
  )

  /** A Keystone domain a service owns (Heat's stack domain, Magnum's trustee
    * domain): its `name` and `description`, and its admin user `adminUser`, who
    * has `adminPassword` and the admin role on the domain.
    */
  final case class KeystoneDomain(
      name: String,
      description: String,
      adminUser: String,
      adminPassword: Secret
  )

  private val keystoneHelperPython: String =
    """#!/usr/bin/python3
# Makes, checks and removes the Keystone entries one service needs (written by Orphera).
#   ensure | check | exists | remove
import ssl, sys, urllib.request, urllib.error
import json

KS = @@KS@@
ADMIN_PW = @@ADMINPW@@
SPEC = @@SPEC@@
CTX = ssl.create_default_context(cafile=@@CA@@) if KS.startswith('https') else None
IFACES = ('public', 'internal', 'admin')


def url_for(svc, iface):
    return svc.get('admin_url', svc['url']) if iface == 'admin' else svc['url']


def call(method, url, body=None, token=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header('Content-Type', 'application/json')
    if token:
        req.add_header('X-Auth-Token', token)
    try:
        r = urllib.request.urlopen(req, context=CTX, timeout=60)
        status, text, headers = r.status, r.read().decode(), r.headers
    except urllib.error.HTTPError as e:
        status, text, headers = e.code, e.read().decode(), e.headers
    try:
        parsed = json.loads(text) if text else {}
    except ValueError:
        parsed = {}
    return status, parsed, headers


def die(msg):
    sys.stderr.write(msg + '\n')
    sys.exit(1)


def get_token(user, password, project, domain='Default'):
    body = {'auth': {'identity': {'methods': ['password'], 'password': {'user': {'name': user, 'domain': {'name': 'Default'}, 'password': password}}}, 'scope': {'project': {'name': project, 'domain': {'name': domain}}}}}
    status, parsed, headers = call('POST', KS + '/auth/tokens', body)
    if status != 201:
        die('token request for %s failed: HTTP %s %s' % (user, status, parsed))
    return headers['X-Subject-Token']


def find(token, path, key):
    status, parsed, _ = call('GET', KS + path, token=token)
    items = parsed.get(key, [])
    return items[0] if items else None


def ensure_one(token, what, path, key, body, create_key):
    found = find(token, path, key)
    if found is not None:
        return found
    s, p, _ = call('POST', KS + '/' + what, body, token)
    if s != 201:
        die('creating %s failed: HTTP %s %s' % (what, s, p))
    return p[create_key]


def ensure(spec):
    token = get_token('admin', ADMIN_PW, 'admin')
    project = ensure_one(token, 'projects', '/projects?name=' + spec['project'], 'projects', {'project': {'name': spec['project'], 'domain_id': 'default'}}, 'project')
    user = find(token, '/users?name=' + spec['name'], 'users')
    if user is None:
        s, p, _ = call('POST', KS + '/users', {'user': {'name': spec['name'], 'domain_id': 'default', 'password': spec['password']}}, token)
        if s != 201:
            die('creating user %s failed: HTTP %s %s' % (spec['name'], s, p))
        user = p['user']
    else:
        call('PATCH', KS + '/users/' + user['id'], {'user': {'password': spec['password']}}, token)
    admin_role = find(token, '/roles?name=admin', 'roles')
    if admin_role is None:
        die('role admin not found')
    s, p, _ = call('PUT', KS + '/projects/%s/users/%s/roles/%s' % (project['id'], user['id'], admin_role['id']), None, token)
    if s not in (200, 204):
        die('granting admin to %s failed: HTTP %s %s' % (spec['name'], s, p))
    # The role service: a service that passes a token of its own along with the user's (Nova to Cinder) is accepted
    # by the other service only when that token's user holds it.
    service_role = ensure_one(token, 'roles', '/roles?name=service', 'roles', {'role': {'name': 'service'}}, 'role')
    s, p, _ = call('PUT', KS + '/projects/%s/users/%s/roles/%s' % (project['id'], user['id'], service_role['id']), None, token)
    if s not in (200, 204):
        die('granting service to %s failed: HTTP %s %s' % (spec['name'], s, p))
    for role in spec.get('roles', []):
        ensure_one(token, 'roles', '/roles?name=' + role, 'roles', {'role': {'name': role}}, 'role')
    dom = spec.get('domain')
    if dom:
        domain = ensure_one(token, 'domains', '/domains?name=' + dom['name'], 'domains', {'domain': {'name': dom['name'], 'description': dom['description']}}, 'domain')
        dadmin = find(token, '/users?name=%s&domain_id=%s' % (dom['admin'], domain['id']), 'users')
        if dadmin is None:
            s, p, _ = call('POST', KS + '/users', {'user': {'name': dom['admin'], 'domain_id': domain['id'], 'password': dom['password']}}, token)
            if s != 201:
                die('creating user %s failed: HTTP %s %s' % (dom['admin'], s, p))
            dadmin = p['user']
        else:
            call('PATCH', KS + '/users/' + dadmin['id'], {'user': {'password': dom['password']}}, token)
        s, p, _ = call('PUT', KS + '/domains/%s/users/%s/roles/%s' % (domain['id'], dadmin['id'], admin_role['id']), None, token)
        if s not in (200, 204):
            die('granting admin on domain %s to %s failed: HTTP %s %s' % (dom['name'], dom['admin'], s, p))
    for svc in spec['services']:
        service = ensure_one(token, 'services', '/services?type=' + svc['type'], 'services', {'service': {'name': svc['name'], 'type': svc['type']}}, 'service')
        for iface in IFACES:
            ep = find(token, '/endpoints?service_id=%s&interface=%s' % (service['id'], iface), 'endpoints')
            want = url_for(svc, iface)
            if ep is None:
                s, p, _ = call('POST', KS + '/endpoints', {'endpoint': {'interface': iface, 'url': want, 'service_id': service['id'], 'region_id': 'RegionOne'}}, token)
                if s != 201:
                    die('creating %s endpoint of %s failed: HTTP %s %s' % (iface, svc['type'], s, p))
            elif ep['url'] != want:
                call('PATCH', KS + '/endpoints/' + ep['id'], {'endpoint': {'url': want}}, token)
    print('registered %s in keystone (project %s, user %s, domain %s, services %s)' % (spec['name'], spec['project'], spec['name'], dom['name'] if dom else 'none', ' '.join(s['type'] for s in spec['services']) or 'none'))


def check(spec):
    # Exit 0 only when everything ensure() makes is in place. Makes no change.
    get_token(spec['name'], spec['password'], spec['project'])
    token = get_token('admin', ADMIN_PW, 'admin')
    project = find(token, '/projects?name=' + spec['project'], 'projects')
    user = find(token, '/users?name=%s&domain_id=default' % spec['name'], 'users')
    service_role = find(token, '/roles?name=service', 'roles')
    if project is None or user is None or service_role is None:
        die('role service is not given to %s' % spec['name'])
    s, p, _ = call('HEAD', KS + '/projects/%s/users/%s/roles/%s' % (project['id'], user['id'], service_role['id']), None, token)
    if s != 204:
        die('%s does not hold the role service in project %s: HTTP %s' % (spec['name'], spec['project'], s))
    for role in spec.get('roles', []):
        if find(token, '/roles?name=' + role, 'roles') is None:
            die('role %s missing' % role)
    dom = spec.get('domain')
    if dom:
        domain = find(token, '/domains?name=' + dom['name'], 'domains')
        if domain is None:
            die('no domain ' + dom['name'])
        dadmin = find(token, '/users?name=%s&domain_id=%s' % (dom['admin'], domain['id']), 'users')
        if dadmin is None:
            die('no user ' + dom['admin'])
        body = {'auth': {'identity': {'methods': ['password'], 'password': {'user': {'name': dom['admin'], 'domain': {'name': dom['name']}, 'password': dom['password']}}}}}
        s, p, _ = call('POST', KS + '/auth/tokens', body)
        if s != 201:
            die('%s cannot get a token: HTTP %s %s' % (dom['admin'], s, p))
        admin_role = find(token, '/roles?name=admin', 'roles')
        s, p, _ = call('HEAD', KS + '/domains/%s/users/%s/roles/%s' % (domain['id'], dadmin['id'], admin_role['id']), None, token)
        if s != 204:
            die('%s does not hold admin on domain %s: HTTP %s' % (dom['admin'], dom['name'], s))
    for svc in spec['services']:
        service = find(token, '/services?type=' + svc['type'], 'services')
        if service is None:
            die('no service of type %s' % svc['type'])
        for iface in IFACES:
            ep = find(token, '/endpoints?service_id=%s&interface=%s' % (service['id'], iface), 'endpoints')
            if ep is None or ep['url'] != url_for(svc, iface):
                die('endpoint %s of %s missing or wrong' % (iface, svc['type']))
    print('%s is registered in keystone' % spec['name'])


def exists(spec):
    # Exit 0 when anything ensure() makes is still there: the user, the domain, or a service of one of the types.
    token = get_token('admin', ADMIN_PW, 'admin')
    if find(token, '/users?name=' + spec['name'], 'users') is not None:
        return
    if spec.get('domain') and find(token, '/domains?name=' + spec['domain']['name'], 'domains') is not None:
        return
    for svc in spec['services']:
        if find(token, '/services?type=' + svc['type'], 'services') is not None:
            return
    die('nothing of %s is in keystone' % spec['name'])


def remove(spec):
    token = get_token('admin', ADMIN_PW, 'admin')
    for svc in spec['services']:
        service = find(token, '/services?type=' + svc['type'], 'services')
        if service is not None:
            call('DELETE', KS + '/services/' + service['id'], None, token)
    user = find(token, '/users?name=' + spec['name'], 'users')
    if user is not None:
        call('DELETE', KS + '/users/' + user['id'], None, token)
    dom = spec.get('domain')
    domain = find(token, '/domains?name=' + dom['name'], 'domains') if dom else None
    if domain is not None:
        # The service makes users and projects in its domain: remove them all, disable the domain, then delete it.
        s, p, _ = call('GET', KS + '/users?domain_id=' + domain['id'], None, token)
        for u in p.get('users', []):
            call('DELETE', KS + '/users/' + u['id'], None, token)
        s, p, _ = call('GET', KS + '/projects?domain_id=' + domain['id'], None, token)
        for pr in p.get('projects', []):
            call('DELETE', KS + '/projects/' + pr['id'], None, token)
        call('PATCH', KS + '/domains/' + domain['id'], {'domain': {'enabled': False}}, token)
        call('DELETE', KS + '/domains/' + domain['id'], None, token)
    print('removed %s from keystone (services %s, their endpoints, user %s, domain %s)' % (spec['name'], ' '.join(s['type'] for s in spec['services']) or 'none', spec['name'], dom['name'] if dom else 'none'))


if __name__ == '__main__':
    if len(sys.argv) != 2 or sys.argv[1] not in ('ensure', 'check', 'exists', 'remove'):
        die('usage: ensure | check | exists | remove')
    {'ensure': ensure, 'check': check, 'exists': exists, 'remove': remove}[sys.argv[1]](SPEC)
"""

  /** A string as a Python (and JSON) literal; printable ASCII only. */
  private def pyString(what: String, text: String): String =
    require(
      text.forall(c => c >= ' ' && c <= '~'),
      s"$what must be printable ASCII"
    )
    "\"" + text.flatMap {
      case '"'  => "\\\""
      case '\\' => "\\\\"
      case c    => c.toString
    } + "\""

  private def keystoneName(what: String, text: String): Unit =
    require(
      text.nonEmpty && text.forall(c => c.isLetterOrDigit || "_-.".contains(c)),
      s"$what must be letters, digits and _ - . , not '$text'"
    )

  /** The path of the helper older versions of `keystoneEntries` wrote for the
    * entries of `name`; a teardown still removes it.
    */
  def keystoneHelperPath(name: String): String =
    s"/usr/local/sbin/orphera-keystone-$name"

  /** The Python script an agent without `ApplyKeystone` runs (`ensure`,
    * `check`, `exists` or `remove`, given as its argument): the same steps as
    * the agent takes, with the passwords as literals.
    */
  private[orchestrator] def keystoneScript(
      e: ApplyResource.KeystoneEntries
  ): String =
    def field(key: String, value: String): String =
      pyString(key, key) + ": " + value
    val serviceSpecs = e.services.map { sv =>
      "{" + (List(
        field("name", pyString("a service name", sv.name)),
        field("type", pyString("a service type", sv.serviceType)),
        field("url", pyString("a URL", sv.url))
      ) ::: sv.adminUrl.toList.map(u =>
        field("admin_url", pyString("a URL", u))
      )).mkString(", ") + "}"
    }
    val domainSpec = e.domain.fold("") { d =>
      ", " + field(
        "domain",
        "{" + List(
          field("name", pyString("the domain name", d.name)),
          field(
            "description",
            pyString("the domain description", d.description)
          ),
          field("admin", pyString("the domain admin", d.adminUser)),
          field(
            "password",
            pyString("the domain admin password", d.adminPassword.reveal)
          )
        ).mkString(", ") + "}"
      )
    }
    val spec = "{" + List(
      field("name", pyString("name", e.name)),
      field("password", pyString("password", e.password.reveal)),
      field("project", pyString("project", e.project)),
      field(
        "roles",
        e.roles.map(pyString("a role", _)).mkString("[", ", ", "]")
      ),
      field("services", serviceSpecs.mkString("[", ", ", "]"))
    ).mkString(", ") + domainSpec + "}"
    keystoneHelperPython
      .replace(
        "@@KS@@",
        pyString("keystone", e.keystone.stripSuffix("/") + "/v3")
      )
      .replace(
        "@@ADMINPW@@",
        pyString("the admin password", e.adminPassword.reveal)
      )
      .replace("@@CA@@", pyString("ca", e.ca))
      .replace("@@SPEC@@", spec)

  /** The script run from the command line with the verb as its argument. */
  private[orchestrator] def keystoneCommandLine(
      e: ApplyResource.KeystoneEntries,
      verb: String,
      redirect: String = ""
  ): String =
    s"python3 - $verb$redirect <<'ORPHERA_KEYSTONE'\n${keystoneScript(e)}\nORPHERA_KEYSTONE"

  /** The Keystone entries a service needs, as a description: a user `name` with
    * `password` and the admin role in `project`, the extra `roles` made if
    * missing, and each service of `services` (found by its type) with its
    * public, internal and admin endpoints at the given URL (`services` may be
    * empty: a user only; `domain` adds a domain with its admin, who holds the
    * admin role on it). `keystone` is the base URL such as
    * `https://tst6.example.com:5000`, and `ca` the CA file on the node that
    * verifies it. It is `unchanged` while the user can get a token in the
    * project, the roles exist, the domain admin can get a token and holds admin
    * on the domain, and every service has its three endpoints at the URL, so a
    * changed password, role or URL is put right by running it again. The agent
    * calls Keystone itself (`ApplyKeystone`, policy operation
    * `apply-keystone`); an agent without it gets a Python script, run from the
    * command line.
    */
  def keystoneEntries(
      label: String,
      name: String,
      password: Secret,
      services: List[KeystoneService],
      keystone: String,
      adminPassword: Secret,
      ca: String,
      roles: List[String] = Nil,
      project: String = "service",
      domain: Option[KeystoneDomain] = None,
      timeout: Int = 120
  ): ApplyResource =
    keystoneName("name", name)
    domain.foreach { d =>
      keystoneName("the domain name", d.name)
      keystoneName("the domain admin", d.adminUser)
    }
    keystoneName("project", project)
    roles.foreach(keystoneName("a role", _))
    services.foreach { sv =>
      keystoneName("a service name", sv.name)
      keystoneName("a service type", sv.serviceType)
      (sv.url :: sv.adminUrl.toList).foreach(u =>
        require(
          u.startsWith("http://") || u.startsWith("https://"),
          s"not an endpoint URL: '$u'"
        )
      )
    }
    require(
      keystone.startsWith("https://") || keystone.startsWith("http://"),
      s"not a Keystone URL: '$keystone'"
    )
    val entries = ApplyResource.KeystoneEntries(
      label,
      name,
      password,
      services,
      keystone,
      adminPassword,
      ca,
      roles,
      project,
      domain,
      present = true,
      timeout = timeout
    )
    // The script of an agent without the call holds the text as Python
    // literals, which take printable ASCII only: refuse the rest here, not on
    // the node.
    keystoneScript(entries)
    entries

  private val keycloakClientPython: String =
    """#!/usr/bin/python3
# Makes and checks one OpenID Connect client in a Keycloak realm (written by Orphera).
#   ensure | check
import json, ssl, sys, urllib.error, urllib.parse, urllib.request

KC = @@KC@@
REALM = @@REALM@@
ADMIN_PW = @@ADMINPW@@
SPEC = @@SPEC@@
CTX = None
if KC.startswith('https'):
    CTX = ssl.create_default_context(cafile=@@CA@@)
    CTX.verify_flags &= ~getattr(ssl, 'VERIFY_X509_STRICT', 0)
MAPPER = {'name': 'groups', 'protocol': 'openid-connect', 'protocolMapper': 'oidc-group-membership-mapper',
          'config': {'claim.name': 'groups', 'full.path': 'false', 'id.token.claim': 'true',
                     'access.token.claim': 'true', 'userinfo.token.claim': 'true'}}


def die(msg):
    sys.stderr.write(msg + '\n')
    sys.exit(1)


def call(method, url, body=None, headers=None, form=None):
    hdrs = dict(headers or {})
    data = None
    if form is not None:
        data = urllib.parse.urlencode(form).encode()
        hdrs['Content-Type'] = 'application/x-www-form-urlencoded'
    elif body is not None:
        data = json.dumps(body).encode()
        hdrs['Content-Type'] = 'application/json'
    elif method in ('POST', 'PUT', 'PATCH'):
        data = b''
    req = urllib.request.Request(url, data=data, method=method, headers=hdrs)
    try:
        r = urllib.request.urlopen(req, context=CTX, timeout=60)
        status, text = r.status, r.read().decode()
    except urllib.error.HTTPError as e:
        status, text = e.code, e.read().decode()
    try:
        parsed = json.loads(text) if text else {}
    except ValueError:
        parsed = {'raw': text[:300]}
    return status, parsed


s, p = call('POST', KC + '/realms/master/protocol/openid-connect/token',
            form={'grant_type': 'password', 'client_id': 'admin-cli', 'username': 'admin', 'password': ADMIN_PW})
if s != 200 or 'access_token' not in p:
    die('Keycloak admin token: HTTP %s %s' % (s, p))
H = {'Authorization': 'Bearer ' + p['access_token']}


def kc(method, path, body=None):
    return call(method, KC + '/admin/realms' + path, body, H)


def find_client():
    s, found = kc('GET', '/%s/clients?clientId=%s' % (REALM, urllib.parse.quote(SPEC['clientId'])))
    if s != 200:
        die('listing clients: HTTP %s %s' % (s, found))
    return found[0] if found else None


def wanted():
    if SPEC['public']:
        client = {'clientId': SPEC['clientId'], 'name': SPEC['name'], 'protocol': 'openid-connect', 'enabled': True,
                  'publicClient': True, 'standardFlowEnabled': True,
                  'directAccessGrantsEnabled': SPEC['directGrants'],
                  'redirectUris': SPEC['redirectUris'], 'webOrigins': SPEC['webOrigins']}
        if SPEC['pkce']:
            client['attributes'] = {'pkce.code.challenge.method': 'S256'}
        return client
    client = {'clientId': SPEC['clientId'], 'name': SPEC['name'], 'protocol': 'openid-connect', 'enabled': True,
              'publicClient': False, 'clientAuthenticatorType': 'client-secret',
              'standardFlowEnabled': True, 'directAccessGrantsEnabled': False, 'serviceAccountsEnabled': False,
              'rootUrl': SPEC['rootUrl'], 'baseUrl': SPEC['baseUrl'],
              'redirectUris': SPEC['redirectUris'], 'webOrigins': SPEC['webOrigins'],
              'attributes': {'post.logout.redirect.uris': SPEC['rootUrl'] + '/*'}}
    return client


def same(client, mappers, secret):
    want = wanted()
    for k, v in want.items():
        if k == 'attributes':
            for ak, av in v.items():
                if client.get('attributes', {}).get(ak) != av:
                    return False
        elif client.get(k) != v:
            return False
    if not SPEC['public'] and secret != SPEC['secret']:
        return False
    if SPEC['groupsMapper']:
        old = [m for m in mappers if m.get('name') == 'groups']
        if not old or old[0].get('protocolMapper') != MAPPER['protocolMapper'] or \
                any(old[0].get('config', {}).get(k) != v for k, v in MAPPER['config'].items()):
            return False
    return True


s, p = kc('GET', '/' + REALM)
if s != 200:
    if sys.argv[1:] == ['check']:
        sys.exit(1)
    die('realm %s not found (HTTP %s)' % (REALM, s))

if sys.argv[1:] == ['check']:
    client = find_client()
    if client is None:
        sys.exit(1)
    s, mappers = kc('GET', '/%s/clients/%s/protocol-mappers/models' % (REALM, client['id']))
    if s != 200:
        sys.exit(1)
    sec = {}
    if not SPEC['public']:
        s, sec = kc('GET', '/%s/clients/%s/client-secret' % (REALM, client['id']))
        if s != 200:
            sys.exit(1)
    sys.exit(0 if same(client, mappers, sec.get('value')) else 1)

client = wanted()
if not SPEC['public']:
    client['secret'] = SPEC['secret']
found = find_client()
if found:
    s, p = kc('PUT', '/%s/clients/%s' % (REALM, found['id']), client)
    if s != 204:
        die('updating client: HTTP %s %s' % (s, p))
else:
    s, p = kc('POST', '/%s/clients' % REALM, client)
    if s != 201:
        die('creating client: HTTP %s %s' % (s, p))
    found = find_client()
cid = found['id']
if SPEC['groupsMapper']:
    s, mappers = kc('GET', '/%s/clients/%s/protocol-mappers/models' % (REALM, cid))
    if s != 200:
        die('listing mappers: HTTP %s %s' % (s, mappers))
    old = [m for m in mappers if m.get('name') == 'groups']
    if old:
        s, p = kc('PUT', '/%s/clients/%s/protocol-mappers/models/%s' % (REALM, cid, old[0]['id']), dict(MAPPER, id=old[0]['id']))
        ok = 204
    else:
        s, p = kc('POST', '/%s/clients/%s/protocol-mappers/models' % (REALM, cid), MAPPER)
        ok = 201
    if s != ok:
        die('groups mapper: HTTP %s %s' % (s, p))
print('client %s in realm %s ready' % (SPEC['clientId'], REALM))
"""

  /** The path of the helper `keycloakClient` writes for `clientId`. */
  def keycloakClientHelperPath(clientId: String): String =
    s"/usr/local/sbin/orphera-keycloak-$clientId"

  /** An OpenID Connect client in a Keycloak realm that already exists (made by
    * the Keycloak playbooks), as a description: the confidential client
    * `clientId` called `name`, with the standard flow only, `secret` as its
    * secret, `rootUrl` and `baseUrl`, the given redirect URIs and web origins
    * (by default the root URL), a post-logout redirect to any path under the
    * root URL, and, with `groupsMapper`, a mapper that puts the user's groups
    * in the `groups` claim (names, not paths). `keycloak` is the base URL such
    * as `https://tst26.example.com:8443`, `ca` the CA file that verifies it,
    * and `adminPassword` the password of the master realm's `admin`. The result
    * is the helper (a root-only script that holds both secrets) and the command
    * that runs it. The command is `unchanged` while the client, its secret and
    * the mapper already are as described; a missing realm fails it.
    */
  def keycloakClient(
      label: String,
      keycloak: String,
      realm: String,
      clientId: String,
      name: String,
      secret: Secret,
      adminPassword: Secret,
      ca: String,
      rootUrl: String,
      baseUrl: String,
      redirectUris: List[String],
      webOrigins: Option[List[String]] = None,
      groupsMapper: Boolean = true,
      timeout: Int = 120
  ): (ApplyResource, ApplyResource) =
    List(rootUrl, baseUrl).foreach(urlCheck)
    keycloakClientPair(
      label,
      keycloak,
      realm,
      clientId,
      adminPassword,
      ca,
      redirectUris,
      webOrigins.getOrElse(List(rootUrl)),
      groupsMapper,
      timeout,
      List(
        "\"name\": " + pyString("name", name),
        "\"secret\": " + pyString("secret", secret.reveal),
        "\"rootUrl\": " + pyString("rootUrl", rootUrl),
        "\"baseUrl\": " + pyString("baseUrl", baseUrl),
        "\"public\": False"
      )
    )

  /** A public OpenID Connect client (no secret; for command-line tools that log
    * in with the authorization code flow), as `keycloakClient` makes a
    * confidential one: `redirectUris` (a trailing `*` is allowed), `webOrigins`
    * (default none), `pkce` (S256 required) and `directGrants` (the password
    * grant, which tests use to log in as a user).
    */
  def keycloakPublicClient(
      label: String,
      keycloak: String,
      realm: String,
      clientId: String,
      name: String,
      adminPassword: Secret,
      ca: String,
      redirectUris: List[String],
      webOrigins: List[String] = Nil,
      pkce: Boolean = false,
      directGrants: Boolean = false,
      groupsMapper: Boolean = true,
      timeout: Int = 120
  ): (ApplyResource, ApplyResource) =
    keycloakClientPair(
      label,
      keycloak,
      realm,
      clientId,
      adminPassword,
      ca,
      redirectUris,
      webOrigins,
      groupsMapper,
      timeout,
      List(
        "\"name\": " + pyString("name", name),
        "\"public\": True",
        "\"pkce\": " + (if pkce then "True" else "False"),
        "\"directGrants\": " + (if directGrants then "True" else "False")
      )
    )

  private def urlCheck(u: String): Unit =
    require(
      u.startsWith("http://") || u.startsWith("https://"),
      s"not a URL: '$u'"
    )

  private def keycloakClientPair(
      label: String,
      keycloak: String,
      realm: String,
      clientId: String,
      adminPassword: Secret,
      ca: String,
      redirectUris: List[String],
      webOrigins: List[String],
      groupsMapper: Boolean,
      timeout: Int,
      kind: List[String]
  ): (ApplyResource, ApplyResource) =
    keystoneName("realm", realm)
    keystoneName("clientId", clientId)
    (keycloak :: redirectUris ::: webOrigins).foreach(urlCheck)
    require(redirectUris.nonEmpty, "a client needs a redirect URI")
    def list(what: String, items: List[String]): String =
      items.map(pyString(what, _)).mkString("[", ", ", "]")
    val spec = "{" + (List(
      "\"clientId\": " + pyString("clientId", clientId),
      "\"redirectUris\": " + list("a redirect URI", redirectUris),
      "\"webOrigins\": " + list("a web origin", webOrigins),
      "\"groupsMapper\": " + (if groupsMapper then "True" else "False")
    ) ::: kind).mkString(", ") + "}"
    val script = keycloakClientPython
      .replace("@@KC@@", pyString("keycloak", keycloak.stripSuffix("/")))
      .replace("@@REALM@@", pyString("realm", realm))
      .replace(
        "@@ADMINPW@@",
        pyString("the admin password", adminPassword.reveal)
      )
      .replace("@@CA@@", pyString("ca", ca))
      .replace("@@SPEC@@", spec)
    val path = keycloakClientHelperPath(clientId)
    val helper = secretFile(
      path,
      Secret(script),
      mode = "0700",
      owner = "root",
      group = "root"
    )
    val ensure = command(
      label,
      s"${Apply.quote(path)} ensure",
      unless = s"${Apply.quote(path)} check >/dev/null 2>&1",
      timeout = timeout
    ).after(helper)
    (helper, ensure)

  private val keycloakRealmPython: String =
    """#!/usr/bin/python3
# Makes and checks a Keycloak realm with its groups and users (written by Orphera).
#   ensure | check
import json, ssl, sys, urllib.error, urllib.parse, urllib.request

KC = @@KC@@
REALM = @@REALM@@
ADMIN_PW = @@ADMINPW@@
SPEC = @@SPEC@@
CTX = None
if KC.startswith('https'):
    CTX = ssl.create_default_context(cafile=@@CA@@)
    CTX.verify_flags &= ~getattr(ssl, 'VERIFY_X509_STRICT', 0)


def die(msg):
    sys.stderr.write(msg + '\n')
    sys.exit(1)


def call(method, url, body=None, headers=None, form=None):
    hdrs = dict(headers or {})
    data = None
    if form is not None:
        data = urllib.parse.urlencode(form).encode()
        hdrs['Content-Type'] = 'application/x-www-form-urlencoded'
    elif body is not None:
        data = json.dumps(body).encode()
        hdrs['Content-Type'] = 'application/json'
    elif method in ('POST', 'PUT', 'PATCH'):
        data = b''
    req = urllib.request.Request(url, data=data, method=method, headers=hdrs)
    try:
        r = urllib.request.urlopen(req, context=CTX, timeout=60)
        status, text, rh = r.status, r.read().decode(), r.headers
    except urllib.error.HTTPError as e:
        status, text, rh = e.code, e.read().decode(), e.headers
    try:
        parsed = json.loads(text) if text else {}
    except ValueError:
        parsed = {'raw': text[:300]}
    return status, parsed, rh


s, p, _ = call('POST', KC + '/realms/master/protocol/openid-connect/token',
               form={'grant_type': 'password', 'client_id': 'admin-cli', 'username': 'admin', 'password': ADMIN_PW})
if s != 200 or 'access_token' not in p:
    die('Keycloak admin token: HTTP %s %s' % (s, p))
H = {'Authorization': 'Bearer ' + p['access_token']}


def kc(method, path, body=None):
    return call(method, KC + '/admin/realms' + path, body, H)


def find_group(name):
    s, found, _ = kc('GET', '/%s/groups?search=%s&exact=true' % (REALM, urllib.parse.quote(name)))
    if s != 200:
        die('listing groups: HTTP %s %s' % (s, found))
    for g in found:
        if g.get('name') == name:
            return g['id']
    return None


def find_user(name):
    s, found, _ = kc('GET', '/%s/users?username=%s&exact=true' % (REALM, urllib.parse.quote(name)))
    if s != 200:
        die('listing users: HTTP %s %s' % (s, found))
    return found[0] if found else None


def membership(uid):
    s, cur, _ = kc('GET', '/%s/users/%s/groups' % (REALM, uid))
    return set(g['id'] for g in cur) if s == 200 else set()


def wanted_user(u):
    return {'username': u['username'], 'enabled': True, 'email': u['email'], 'emailVerified': True,
            'firstName': u['firstName'], 'lastName': u['lastName'], 'requiredActions': []}


def can_log_in(u):
    s, p, _ = call('POST', KC + '/realms/%s/protocol/openid-connect/token' % REALM,
                   form={'grant_type': 'password', 'client_id': SPEC['loginClient'],
                         'username': u['username'], 'password': u['password']})
    return s == 200


def check():
    s, p, _ = kc('GET', '/' + REALM)
    if s != 200:
        return False
    ids = {}
    for g in SPEC['groups']:
        ids[g] = find_group(g)
        if ids[g] is None:
            return False
    for u in SPEC['users']:
        found = find_user(u['username'])
        if found is None:
            return False
        for k, v in wanted_user(u).items():
            if k != 'requiredActions' and found.get(k) != v:
                return False
        if membership(found['id']) != set([ids[u['group']]] if u['group'] else []):
            return False
        if SPEC['loginClient'] and not can_log_in(u):
            return False
    return True


def ensure_group(name):
    gid = find_group(name)
    if gid:
        return gid
    s, p, h = kc('POST', '/%s/groups' % REALM, {'name': name})
    if s != 201:
        die('creating group %s: HTTP %s %s' % (name, s, p))
    return h['Location'].rstrip('/').rsplit('/', 1)[1]


def ensure_user(u, group_ids):
    user = wanted_user(u)
    found = find_user(u['username'])
    if found:
        uid = found['id']
        s, p, _ = kc('PUT', '/%s/users/%s' % (REALM, uid), user)
        if s != 204:
            die('updating user %s: HTTP %s %s' % (u['username'], s, p))
    else:
        s, p, h = kc('POST', '/%s/users' % REALM, user)
        if s != 201:
            die('creating user %s: HTTP %s %s' % (u['username'], s, p))
        uid = h['Location'].rstrip('/').rsplit('/', 1)[1]
    s, p, _ = kc('PUT', '/%s/users/%s/reset-password' % (REALM, uid),
                 {'type': 'password', 'value': u['password'], 'temporary': False})
    if s != 204:
        die('setting the password of %s: HTTP %s %s' % (u['username'], s, p))
    have = membership(uid)
    want = set(group_ids)
    for gid in have - want:
        kc('DELETE', '/%s/users/%s/groups/%s' % (REALM, uid, gid))
    for gid in want - have:
        s, p, _ = kc('PUT', '/%s/users/%s/groups/%s' % (REALM, uid, gid))
        if s != 204:
            die('adding %s to a group: HTTP %s %s' % (u['username'], s, p))


def ensure():
    s, p, _ = kc('GET', '/' + REALM)
    if s == 404:
        s, p, _ = kc('POST', '', {'realm': REALM, 'enabled': True, 'displayName': SPEC['displayName']})
        if s != 201:
            die('creating realm %s: HTTP %s %s' % (REALM, s, p))
        print('realm %s created' % REALM)
    elif s != 200:
        die('reading realm %s: HTTP %s %s' % (REALM, s, p))
    ids = dict((g, ensure_group(g)) for g in SPEC['groups'])
    for u in SPEC['users']:
        ensure_user(u, [ids[u['group']]] if u['group'] else [])
    print('realm %s: groups %s, users %s' % (REALM, ', '.join(SPEC['groups']), ', '.join(u['username'] for u in SPEC['users'])))


if sys.argv[1:] == ['check']:
    sys.exit(0 if check() else 1)
elif sys.argv[1:] == ['ensure']:
    ensure()
else:
    die('usage: ensure | check')
"""

  /** A user `keycloakRealm` makes: `username` with `password` (not temporary),
    * a name and an e-mail address, in `group` (none: in no group).
    */
  final case class KeycloakUser(
      username: String,
      password: Secret,
      group: Option[String],
      firstName: String,
      lastName: String,
      email: String
  )

  /** The path of the helper `keycloakRealm` writes for `realm`. */
  def keycloakRealmHelperPath(realm: String): String =
    s"/usr/local/sbin/orphera-keycloak-realm-$realm"

  /** A Keycloak realm with its groups and users, as a description: the realm
    * `realm` (made with `displayName` if missing; an existing one is kept as it
    * is), each of `groups`, and each user with exactly the group asked for and
    * the password given. `keycloak`, `adminPassword` and `ca` are as for
    * `keycloakClient`. The result is the helper (root-only, it holds the
    * passwords) and the command that runs it. The command is `unchanged` while
    * the realm, the groups and the users (enabled, name, address, group) exist
    * as described; with `loginClient` (a client of the realm that allows the
    * password grant, made after this step) it also logs in as each user to
    * prove the password, so a changed password is put right. Without
    * `loginClient` passwords are only set when something else is missing.
    */
  def keycloakRealm(
      label: String,
      keycloak: String,
      realm: String,
      displayName: String,
      groups: List[String],
      users: List[KeycloakUser],
      adminPassword: Secret,
      ca: String,
      loginClient: Option[String] = None,
      timeout: Int = 180
  ): (ApplyResource, ApplyResource) =
    keystoneName("realm", realm)
    groups.foreach(keystoneName("a group", _))
    loginClient.foreach(keystoneName("the login client", _))
    urlCheck(keycloak)
    users.foreach { u =>
      keystoneName("a user name", u.username)
      require(
        u.group.forall(groups.contains),
        s"${u.username} is in a group that is not made: ${u.group.getOrElse("")}"
      )
    }
    def userSpec(u: KeycloakUser): String =
      "{" + List(
        "\"username\": " + pyString("a user name", u.username),
        "\"password\": " + pyString("a password", u.password.reveal),
        "\"group\": " + u.group.fold("None")(pyString("a group", _)),
        "\"firstName\": " + pyString("a first name", u.firstName),
        "\"lastName\": " + pyString("a last name", u.lastName),
        "\"email\": " + pyString("an e-mail address", u.email)
      ).mkString(", ") + "}"
    val spec = "{" + List(
      "\"displayName\": " + pyString("displayName", displayName),
      "\"groups\": " + groups
        .map(pyString("a group", _))
        .mkString("[", ", ", "]"),
      "\"users\": " + users.map(userSpec).mkString("[", ", ", "]"),
      "\"loginClient\": " + loginClient.fold("None")(pyString("a client", _))
    ).mkString(", ") + "}"
    val script = keycloakRealmPython
      .replace("@@KC@@", pyString("keycloak", keycloak.stripSuffix("/")))
      .replace("@@REALM@@", pyString("realm", realm))
      .replace(
        "@@ADMINPW@@",
        pyString("the admin password", adminPassword.reveal)
      )
      .replace("@@CA@@", pyString("ca", ca))
      .replace("@@SPEC@@", spec)
    val path = keycloakRealmHelperPath(realm)
    val helper = secretFile(
      path,
      Secret(script),
      mode = "0700",
      owner = "root",
      group = "root"
    )
    val ensure = command(
      label,
      s"${Apply.quote(path)} ensure",
      unless = s"${Apply.quote(path)} check >/dev/null 2>&1",
      timeout = timeout
    ).after(helper)
    (helper, ensure)

  /** What `keystoneEntries` made, removed again: the service of each of
    * `serviceTypes` with its endpoints, the user, and the domain `domain` with
    * every user and project in it. It does nothing while none of them is there,
    * or while Keystone cannot be reached (the node is being torn down).
    * `keystone`, `adminPassword` and `ca` are as for `keystoneEntries`. The
    * agent calls Keystone itself (`ApplyKeystone`).
    */
  def absentKeystoneEntries(
      label: String,
      name: String,
      serviceTypes: List[String],
      keystone: String,
      adminPassword: Secret,
      ca: String,
      domain: Option[String] = None,
      timeout: Int = 120
  ): ApplyResource =
    keystoneName("name", name)
    serviceTypes.foreach(keystoneName("a service type", _))
    domain.foreach(keystoneName("the domain name", _))
    require(
      keystone.startsWith("https://") || keystone.startsWith("http://"),
      s"not a Keystone URL: '$keystone'"
    )
    ApplyResource.KeystoneEntries(
      label,
      name,
      Secret(""),
      serviceTypes.map(t => KeystoneService(t, t, keystone)),
      keystone,
      adminPassword,
      ca,
      Nil,
      "service",
      domain.map(d => KeystoneDomain(d, "", "", Secret(""))),
      present = false,
      timeout = timeout
    )

  // The start of the helpers of `openstackImage` and `openstackFlavor`: a token for the admin user and the public
  // endpoints of Glance and Nova from the catalogue.
  private val openstackClientPython: String =
    """#!/usr/bin/python3
import json, os, ssl, sys, time, urllib.request, urllib.error

KS = @@KS@@
ADMIN_PW = @@ADMINPW@@
SPEC = @@SPEC@@
CTX = ssl.create_default_context(cafile=@@CA@@) if KS.startswith('https') else None


def call(method, url, body=None, token=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header('Content-Type', 'application/json')
    if token:
        req.add_header('X-Auth-Token', token)
    try:
        r = urllib.request.urlopen(req, context=CTX if url.startswith('https') else None, timeout=60)
        status, text, headers = r.status, r.read().decode(), r.headers
    except urllib.error.HTTPError as e:
        status, text, headers = e.code, e.read().decode(), e.headers
    try:
        parsed = json.loads(text) if text else {}
    except ValueError:
        parsed = {}
    return status, parsed, headers


def die(msg):
    sys.stderr.write(msg + '\n')
    sys.exit(1)


def endpoint(parsed, svc_type):
    for c in parsed['token']['catalog']:
        if c['type'] == svc_type:
            for e in c['endpoints']:
                if e['interface'] == 'public':
                    return e['url'].rstrip('/')
    die('no %s service in the catalog' % svc_type)


def versioned(url, suffix):
    return url if url.endswith(suffix) else url + suffix


class Clients(object):
    def __init__(self):
        body = {'auth': {'identity': {'methods': ['password'], 'password': {'user': {'name': 'admin', 'domain': {'name': 'Default'}, 'password': ADMIN_PW}}}, 'scope': {'project': {'name': 'admin', 'domain': {'name': 'Default'}}}}}
        status, parsed, headers = call('POST', KS + '/auth/tokens', body)
        if status != 201:
            die('token request for admin failed: HTTP %s %s' % (status, parsed))
        self.token = headers['X-Subject-Token']
        self.doc = parsed
        self.nova = versioned(endpoint(parsed, 'compute'), '/v2.1')
        self.glance = versioned(endpoint(parsed, 'image'), '/v2')

    def c(self, method, path, body=None):
        return call(method, self.nova + path, body, self.token)

    def g(self, method, path, body=None):
        return call(method, self.glance + path, body, self.token)
"""

  private val openstackImagePython: String = openstackClientPython +
    """

def images(cl):
    # The images of this name that carry every wanted tag.
    s, p, _ = cl.g('GET', '/images?name=' + SPEC['name'])
    if s != 200:
        die('image list failed: HTTP %s %s' % (s, p))
    return [i for i in p.get('images', []) if i.get('name') == SPEC['name'] and all(t in i.get('tags', []) for t in SPEC['tags'])]


def good(i):
    if i.get('status') != 'active' or i.get('visibility') != SPEC['visibility'] or i.get('disk_format') != SPEC['disk_format']:
        return False
    return all(str(i.get(k)) == v for k, v in SPEC['properties'].items())


def ensure(replace):
    cl = Clients()
    existing = images(cl)
    ok = [i for i in existing if good(i)]
    if ok and not replace:
        print('image %s (%s) is already active in Glance' % (SPEC['name'], ok[0]['id']))
        return
    path = SPEC['file']
    if not os.path.isfile(path):
        die('the image file %s does not exist' % path)
    for i in existing:
        cl.g('DELETE', '/images/' + i['id'])
    body = {'name': SPEC['name'], 'disk_format': SPEC['disk_format'], 'container_format': 'bare', 'visibility': SPEC['visibility'], 'tags': SPEC['tags']}
    body.update(SPEC['properties'])
    s, p, _ = cl.g('POST', '/images', body)
    if s != 201:
        die('image create failed: HTTP %s %s' % (s, p))
    iid = p['id']
    size = os.path.getsize(path)
    with open(path, 'rb') as fh:
        req = urllib.request.Request(cl.glance + '/images/%s/file' % iid, data=fh, method='PUT')
        req.add_header('Content-Type', 'application/octet-stream')
        req.add_header('Content-Length', str(size))
        req.add_header('X-Auth-Token', cl.token)
        try:
            urllib.request.urlopen(req, context=CTX if req.full_url.startswith('https') else None, timeout=3600).read()
        except urllib.error.HTTPError as e:
            die('image upload failed: HTTP %s %s' % (e.code, e.read().decode()[:300]))
    end = time.time() + 600
    status = None
    while time.time() < end:
        s, p, _ = cl.g('GET', '/images/' + iid)
        status = p.get('status')
        if status == 'active':
            print('image uploaded: %s (%s), %d bytes' % (SPEC['name'], iid, size))
            return
        if status in ('killed', 'deleted'):
            break
        time.sleep(3)
    die('image %s did not become active (status %s)' % (iid, status))


def check():
    # Exit 0 only when an active image of this name has the tags, the visibility, the format and the properties.
    ok = [i for i in images(Clients()) if good(i)]
    if not ok:
        die('no active Glance image %s with the wanted tags and properties' % SPEC['name'])
    print('image %s (%s) is active' % (SPEC['name'], ok[0]['id']))


def exists():
    # Exit 0 when an image of this name with the tags is there in any state.
    if not images(Clients()):
        die('no image %s' % SPEC['name'])


def remove():
    cl = Clients()
    found = images(cl)
    for i in found:
        cl.g('DELETE', '/images/' + i['id'])
    print('removed %d image(s) %s' % (len(found), SPEC['name']))


if __name__ == '__main__':
    cmd = sys.argv[1] if len(sys.argv) > 1 else ''
    if cmd == 'ensure':
        ensure('--replace' in sys.argv[2:])
    elif cmd == 'check':
        check()
    elif cmd == 'exists':
        exists()
    elif cmd == 'remove':
        remove()
    else:
        die('usage: ensure [--replace] | check | exists | remove')
"""

  private val openstackFlavorPython: String = openstackClientPython +
    """

def current(cl):
    s, p, _ = cl.c('GET', '/flavors/' + SPEC['id'])
    if s == 200:
        return p['flavor']
    if s == 404:
        return None
    die('flavor lookup failed: HTTP %s %s' % (s, p))


def same(f):
    return f.get('name') == SPEC['name'] and f.get('ram') == SPEC['ram'] and f.get('vcpus') == SPEC['vcpus'] and f.get('disk') == SPEC['disk']


def ensure():
    cl = Clients()
    f = current(cl)
    if f is not None and same(f):
        print('flavor %s exists' % SPEC['id'])
        return
    if f is not None:
        # A flavor cannot be changed. Servers keep their own copy, so replacing it is safe.
        cl.c('DELETE', '/flavors/' + SPEC['id'])
    s, p, _ = cl.c('POST', '/flavors', {'flavor': {'id': SPEC['id'], 'name': SPEC['name'], 'ram': SPEC['ram'], 'vcpus': SPEC['vcpus'], 'disk': SPEC['disk'], 'os-flavor-access:is_public': True}})
    if s not in (200, 201):
        die('creating flavor %s failed: HTTP %s %s' % (SPEC['id'], s, p))
    print('flavor %s made (%d vCPU, %d MB, %d GB)' % (SPEC['id'], SPEC['vcpus'], SPEC['ram'], SPEC['disk']))


def check():
    f = current(Clients())
    if f is None:
        die('flavor %s does not exist' % SPEC['id'])
    if not same(f):
        die('flavor %s differs: %s' % (SPEC['id'], f))
    print('flavor %s is as wanted' % SPEC['id'])


def exists():
    if current(Clients()) is None:
        die('no flavor %s' % SPEC['id'])


def remove():
    s, _, _ = Clients().c('DELETE', '/flavors/' + SPEC['id'])
    print('flavor %s: HTTP %s' % (SPEC['id'], s))


if __name__ == '__main__':
    cmd = sys.argv[1] if len(sys.argv) > 1 else ''
    if cmd == 'ensure':
        ensure()
    elif cmd == 'check':
        check()
    elif cmd == 'exists':
        exists()
    elif cmd == 'remove':
        remove()
    else:
        die('usage: ensure | check | exists | remove')
"""

  private val openstackKeypairPython: String = openstackClientPython +
    """

class KClients(Clients):
    # The key pair belongs to the user in SPEC (the admin user unless another one is named).
    def __init__(self):
        body = {'auth': {'identity': {'methods': ['password'], 'password': {'user': {'name': SPEC['user'], 'domain': {'name': 'Default'}, 'password': SPEC['password']}}}, 'scope': {'project': {'name': SPEC['project'], 'domain': {'name': 'Default'}}}}}
        status, parsed, headers = call('POST', KS + '/auth/tokens', body)
        if status != 201:
            die('token request for %s failed: HTTP %s %s' % (SPEC['user'], status, parsed))
        self.token = headers['X-Subject-Token']
        self.doc = parsed
        self.nova = versioned(endpoint(parsed, 'compute'), '/v2.1')
        self.glance = versioned(endpoint(parsed, 'image'), '/v2')


def exists_now(cl):
    s, p, _ = cl.c('GET', '/os-keypairs/' + SPEC['name'])
    if s == 200:
        return True
    if s == 404:
        return False
    die('key pair lookup failed: HTTP %s %s' % (s, p))


def ensure():
    cl = KClients()
    if exists_now(cl):
        print('key pair %s exists' % SPEC['name'])
        return
    # No public key is given, so Nova makes a pair and keeps the public half. The private half is written to
    # SPEC['keyfile'] (root only) when one is named, and is otherwise not kept.
    s, p, _ = cl.c('POST', '/os-keypairs', {'keypair': {'name': SPEC['name']}})
    if s not in (200, 201):
        die('creating key pair %s failed: HTTP %s %s' % (SPEC['name'], s, p))
    if SPEC['keyfile']:
        os.makedirs(os.path.dirname(SPEC['keyfile']), exist_ok=True)
        fd = os.open(SPEC['keyfile'], os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, 'w') as f:
            f.write(p['keypair']['private_key'])
    print('key pair %s made' % SPEC['name'])


def check():
    if not exists_now(KClients()):
        die('key pair %s does not exist' % SPEC['name'])
    print('key pair %s exists' % SPEC['name'])


def exists():
    if not exists_now(KClients()):
        die('no key pair %s' % SPEC['name'])


def remove():
    s, _, _ = KClients().c('DELETE', '/os-keypairs/' + SPEC['name'])
    print('key pair %s: HTTP %s' % (SPEC['name'], s))


if __name__ == '__main__':
    cmd = sys.argv[1] if len(sys.argv) > 1 else ''
    if cmd == 'ensure':
        ensure()
    elif cmd == 'check':
        check()
    elif cmd == 'exists':
        exists()
    elif cmd == 'remove':
        remove()
    else:
        die('usage: ensure | check | exists | remove')
"""

  /** The path of the helper older versions of `openstackKeypair` wrote for the
    * key pair `name`; a teardown still removes it.
    */
  def openstackKeypairHelperPath(name: String, user: String = "admin"): String =
    if user == "admin" then s"/usr/local/sbin/orphera-keypair-$name"
    else s"/usr/local/sbin/orphera-keypair-$name-$user"

  // The helpers of `openstackNetwork` and `openstackSecurityGroup`: the base plus Neutron and the project lookup.
  private val openstackNeutronClientPython: String = openstackClientPython +
    """

class NClients(Clients):
    def n(self, method, path, body=None):
        return call(method, versioned(endpoint(self.doc, 'network'), '/v2.0') + path, body, self.token)

    def project_id(self, name):
        s, p, _ = call('GET', KS + '/projects?name=' + name, None, self.token)
        if s != 200 or not p.get('projects'):
            die('project %s not found (HTTP %s)' % (name, s))
        return p['projects'][0]['id']

    def one(self, path, key, what):
        s, p, _ = self.n('GET', path)
        if s != 200:
            die('%s lookup failed: HTTP %s %s' % (what, s, p))
        items = p.get(key, [])
        return items[0] if items else None
"""

  private val openstackNetworkPython: String = openstackNeutronClientPython +
    """

def find_net(cl):
    pid = cl.project_id(SPEC['project'])
    return pid, cl.one('/networks?name=%s&project_id=%s' % (SPEC['name'], pid), 'networks', 'network')


def problems(cl, net):
    # What differs from the description; an empty list means nothing to do.
    if net is None:
        return ['network %s is missing' % SPEC['name']]
    out = []
    if SPEC['flat'] and (net.get('provider:network_type') != 'flat' or net.get('provider:physical_network') != SPEC['flat']):
        out.append('network %s is not flat on %s' % (SPEC['name'], SPEC['flat']))
    if bool(net.get('shared')) != SPEC['shared']:
        out.append('network %s: shared is %s' % (SPEC['name'], net.get('shared')))
    if bool(net.get('router:external')) != SPEC['external']:
        out.append('network %s: external is %s' % (SPEC['name'], net.get('router:external')))
    sub = SPEC['subnet']
    if sub:
        subs = cl.one('/subnets?network_id=' + net['id'], 'subnets', 'subnet')
        if subs is None:
            out.append('network %s has no subnet' % SPEC['name'])
        elif subs.get('cidr') != sub['cidr']:
            out.append('subnet of %s is %s, not %s' % (SPEC['name'], subs.get('cidr'), sub['cidr']))
    return out


def ensure():
    cl = NClients()
    pid, net = find_net(cl)
    if net is None:
        body = {'name': SPEC['name'], 'project_id': pid, 'shared': SPEC['shared'], 'router:external': SPEC['external']}
        if SPEC['flat']:
            body['provider:network_type'] = 'flat'
            body['provider:physical_network'] = SPEC['flat']
        s, p, _ = cl.n('POST', '/networks', {'network': body})
        if s not in (200, 201):
            die('creating network %s failed: HTTP %s %s' % (SPEC['name'], s, p))
        net = p['network']
    elif SPEC['flat'] and (net.get('provider:network_type') != 'flat' or net.get('provider:physical_network') != SPEC['flat']):
        die('network %s exists but is %s on %s, not flat on %s' % (SPEC['name'], net.get('provider:network_type'), net.get('provider:physical_network'), SPEC['flat']))
    else:
        change = {}
        if bool(net.get('shared')) != SPEC['shared']:
            change['shared'] = SPEC['shared']
        if bool(net.get('router:external')) != SPEC['external']:
            change['router:external'] = SPEC['external']
        if change:
            s, p, _ = cl.n('PUT', '/networks/' + net['id'], {'network': change})
            if s != 200:
                die('updating network %s failed: HTTP %s %s' % (SPEC['name'], s, p))
    sub = SPEC['subnet']
    if sub:
        have = cl.one('/subnets?network_id=' + net['id'], 'subnets', 'subnet')
        if have is None:
            body = {'network_id': net['id'], 'ip_version': 4, 'name': sub['name'], 'cidr': sub['cidr'], 'project_id': pid, 'enable_dhcp': sub['dhcp'], 'gateway_ip': sub['gateway']}
            if sub['pool']:
                body['allocation_pools'] = [{'start': sub['pool'][0], 'end': sub['pool'][1]}]
            s, p, _ = cl.n('POST', '/subnets', {'subnet': body})
            if s not in (200, 201):
                die('creating subnet %s failed: HTTP %s %s' % (sub['name'], s, p))
        elif have.get('cidr') != sub['cidr']:
            die('network %s has the subnet %s, not %s; delete the network and run again' % (SPEC['name'], have.get('cidr'), sub['cidr']))
    print('network %s ready (%s)' % (SPEC['name'], net['id']))


def check():
    cl = NClients()
    pid, net = find_net(cl)
    bad = problems(cl, net)
    if bad:
        die('; '.join(bad))
    print('network %s is as wanted (%s)' % (SPEC['name'], net['id']))


def exists():
    if find_net(NClients())[1] is None:
        die('no network %s' % SPEC['name'])


def remove():
    cl = NClients()
    pid, net = find_net(cl)
    if net is None:
        print('network %s: not there' % SPEC['name'])
        return
    s, p, _ = cl.n('GET', '/ports?network_id=' + net['id'])
    for port in p.get('ports', []) if s == 200 else []:
        if port.get('device_owner') != 'network:dhcp':
            cl.n('DELETE', '/ports/' + port['id'])
    end = time.time() + 120
    while True:
        s, _, _ = cl.n('DELETE', '/networks/' + net['id'])
        if s in (204, 404):
            print('network %s removed' % SPEC['name'])
            return
        if time.time() > end:
            die('network %s could not be deleted: HTTP %s' % (SPEC['name'], s))
        time.sleep(5)


if __name__ == '__main__':
    cmd = sys.argv[1] if len(sys.argv) > 1 else ''
    if cmd == 'ensure':
        ensure()
    elif cmd == 'check':
        check()
    elif cmd == 'exists':
        exists()
    elif cmd == 'remove':
        remove()
    else:
        die('usage: ensure | check | exists | remove')
"""

  private val openstackSecurityGroupPython: String =
    openstackNeutronClientPython +
      """

def find_sg(cl):
    pid = cl.project_id(SPEC['project'])
    return pid, cl.one('/security-groups?name=%s&project_id=%s' % (SPEC['name'], pid), 'security_groups', 'security group')


def missing_rules(sg):
    have = set((r.get('direction'), r.get('protocol'), r.get('port_range_min')) for r in sg.get('security_group_rules', []))
    return [r for r in SPEC['rules'] if ('ingress', r[0], r[1]) not in have]


def ensure():
    cl = NClients()
    pid, sg = find_sg(cl)
    if sg is None:
        s, p, _ = cl.n('POST', '/security-groups', {'security_group': {'name': SPEC['name'], 'description': SPEC['description'], 'project_id': pid}})
        if s not in (200, 201):
            die('creating security group %s failed: HTTP %s %s' % (SPEC['name'], s, p))
        sg = p['security_group']
    for proto, port in missing_rules(sg):
        rule = {'security_group_id': sg['id'], 'direction': 'ingress', 'ethertype': 'IPv4', 'protocol': proto, 'remote_ip_prefix': '0.0.0.0/0'}
        if port is not None:
            rule['port_range_min'] = port
            rule['port_range_max'] = port
        s, p, _ = cl.n('POST', '/security-group-rules', {'security_group_rule': rule})
        if s not in (200, 201):
            die('creating a rule in %s failed: HTTP %s %s' % (SPEC['name'], s, p))
    print('security group %s ready (%s)' % (SPEC['name'], sg['id']))


def check():
    cl = NClients()
    sg = find_sg(cl)[1]
    if sg is None:
        die('security group %s does not exist' % SPEC['name'])
    bad = missing_rules(sg)
    if bad:
        die('security group %s lacks the rules %s' % (SPEC['name'], bad))
    print('security group %s is as wanted (%s)' % (SPEC['name'], sg['id']))


def exists():
    if find_sg(NClients())[1] is None:
        die('no security group %s' % SPEC['name'])


def remove():
    cl = NClients()
    sg = find_sg(cl)[1]
    if sg is None:
        print('security group %s: not there' % SPEC['name'])
        return
    s, _, _ = cl.n('DELETE', '/security-groups/' + sg['id'])
    print('security group %s: HTTP %s' % (SPEC['name'], s))


if __name__ == '__main__':
    cmd = sys.argv[1] if len(sys.argv) > 1 else ''
    if cmd == 'ensure':
        ensure()
    elif cmd == 'check':
        check()
    elif cmd == 'exists':
        exists()
    elif cmd == 'remove':
        remove()
    else:
        die('usage: ensure | check | exists | remove')
"""

  /** The path of the helper older versions of `openstackNetwork` wrote for the
    * network `name` in `project`; a teardown still removes it.
    */
  def openstackNetworkHelperPath(
      name: String,
      project: String = "admin"
  ): String =
    s"/usr/local/sbin/orphera-network-$project-$name"

  /** The path of the helper older versions of `openstackSecurityGroup` wrote
    * for the group `name` in `project`; a teardown still removes it.
    */
  def openstackSecurityGroupHelperPath(
      name: String,
      project: String = "admin"
  ): String =
    s"/usr/local/sbin/orphera-secgroup-$project-$name"

  /** The path of the helper older versions of `openstackImage` wrote for the
    * image `name`; a teardown still removes it.
    */
  def openstackImageHelperPath(name: String): String =
    s"/usr/local/sbin/orphera-image-$name"

  /** The path of the helper older versions of `openstackFlavor` wrote for the
    * flavor `id`; a teardown still removes it.
    */
  def openstackFlavorHelperPath(id: String): String =
    s"/usr/local/sbin/orphera-flavor-$id"

  private def openstackScript(
      template: String,
      keystone: String,
      adminPassword: Secret,
      ca: String,
      spec: String
  ): String =
    require(
      keystone.startsWith("https://") || keystone.startsWith("http://"),
      s"not a Keystone URL: '$keystone'"
    )
    template
      .replace(
        "@@KS@@",
        pyString("keystone", keystone.stripSuffix("/") + "/v3")
      )
      .replace(
        "@@ADMINPW@@",
        pyString("the admin password", adminPassword.reveal)
      )
      .replace("@@CA@@", pyString("ca", ca))
      .replace("@@SPEC@@", spec)

  /** A Glance image as a description: the image `name` made from the file
    * `imageFile` on the node, public (or as `visibility` says), in
    * `diskFormat`, with `tags` and the extra `properties`. `keystone` is the
    * base URL such as `https://tst6.example.com:5000` and `ca` the file that
    * verifies it. It is `unchanged` while an active image of that name with the
    * tags, the visibility, the format and the properties is in Glance;
    * otherwise the images of that name with the tags are deleted and the file
    * is uploaded. With `replace` it uploads again every time (for a rebuilt
    * image). The file must exist when it runs, so the caller orders it after
    * whatever makes the file; a qcow2 file must begin with `QFI`. The agent
    * calls Glance itself (`ApplyOpenstack`, policy operation `apply-openstack`)
    * and the role's `paths` limit the file; an agent without the call gets a
    * Python script, run from the command line.
    */
  def openstackImage(
      label: String,
      name: String,
      imageFile: String,
      keystone: String,
      adminPassword: Secret,
      ca: String,
      tags: List[String] = Nil,
      properties: Map[String, String] = Map.empty,
      diskFormat: String = "qcow2",
      visibility: String = "public",
      replace: Boolean = false,
      timeout: Int = 1800
  ): ApplyResource =
    keystoneName("image name", name)
    keystoneName("disk format", diskFormat)
    keystoneName("visibility", visibility)
    tags.foreach(keystoneName("an image tag", _))
    properties.keys.foreach(keystoneName("an image property", _))
    require(
      imageFile.startsWith("/"),
      s"the image file must be an absolute path: '$imageFile'"
    )
    requireKeystoneUrl(keystone)
    val image = ApplyResource.OpenstackImage(
      label,
      name,
      imageFile,
      tags,
      properties,
      diskFormat,
      visibility,
      replace,
      keystone,
      adminPassword,
      ca,
      present = true,
      timeout = timeout
    )
    // The script of an agent without the call, and the agent's read, take
    // printable ASCII only: refuse the rest here.
    openstackImageScript(image)
    image

  private val IronicName = "[A-Za-z0-9][A-Za-z0-9._-]{0,62}".r
  private val IronicMac = "[0-9a-f]{2}(:[0-9a-f]{2}){5}".r
  private val IronicSha = "[0-9a-f]{64}".r

  private def ironicAccessOk(url: String, user: String): Unit =
    require(
      url.matches("https?://[A-Za-z0-9.:\\[\\]-]+(/[A-Za-z0-9._/-]*)?"),
      s"Ironic's URL must be a plain http(s) URL: '$url'"
    )
    require(
      user.nonEmpty && user.forall(c => c > ' ' && c <= '~' && c != ':'),
      s"Ironic's user must be printable ASCII without ':': '$user'"
    )

  /** A node of a standalone Ironic as its config wants it: enrolled with its
    * BMC and provisioning port and, unless `wanted.deploy` is false, deployed
    * with the image and the configdrive (docs/IRONIC-DESIGN.md, section 6).
    * `url`, `user` and `password` reach Ironic's API from the node the
    * description is applied to (the Ironic host). A node deployed with another
    * image, or whose deploy failed, is reported and left alone unless
    * `redeploy`; a busy node, or one a person put in maintenance, is reported.
    */
  def ironicNode(
      wanted: IronicPlan.Wanted,
      url: String,
      user: String,
      password: Secret,
      redeploy: Boolean = false,
      timeout: Int = 3600
  ): ApplyResource =
    ironicAccessOk(url, user)
    require(
      IronicName.matches(wanted.name),
      s"not a plain node name: '${wanted.name}'"
    )
    require(
      IronicMac.matches(wanted.pxeMac.toLowerCase),
      s"${wanted.name}: not a MAC address: '${wanted.pxeMac}'"
    )
    require(
      wanted.bootMode == "uefi" || wanted.bootMode == "bios",
      s"${wanted.name}: the boot mode must be uefi or bios: '${wanted.bootMode}'"
    )
    require(
      wanted.bmc.port >= 1 && wanted.bmc.port <= 65535,
      s"${wanted.name}: the IPMI port must be 1-65535: ${wanted.bmc.port}"
    )
    require(
      wanted.image.url.matches("https?://\\S+") &&
        IronicSha.matches(wanted.image.sha256.toLowerCase),
      s"${wanted.name}: the image needs an http(s) URL and a sha256"
    )
    ApplyResource.IronicNode(
      wanted.name,
      url,
      user,
      password,
      Some(wanted),
      Nil,
      redeploy,
      delete = false,
      timeout
    )

  /** The nodes in Ironic that none of `keep` names (the nodes of the configs):
    * reported, and undeployed and removed only with `delete`.
    */
  def ironicOthers(
      keep: List[String],
      url: String,
      user: String,
      password: Secret,
      delete: Boolean = false,
      timeout: Int = 1800
  ): ApplyResource =
    ironicAccessOk(url, user)
    keep.foreach(k =>
      require(IronicName.matches(k), s"not a plain node name: '$k'")
    )
    ApplyResource.IronicNode(
      "others",
      url,
      user,
      password,
      None,
      keep,
      redeploy = false,
      delete,
      timeout
    )

  /** What `openstackImage` made, removed again: the images of that name that
    * carry the `tags`. It does nothing while no such image is there, or while
    * the cloud cannot be reached.
    */
  def absentOpenstackImage(
      label: String,
      name: String,
      keystone: String,
      adminPassword: Secret,
      ca: String,
      tags: List[String] = Nil,
      timeout: Int = 300
  ): ApplyResource =
    keystoneName("image name", name)
    tags.foreach(keystoneName("an image tag", _))
    requireKeystoneUrl(keystone)
    ApplyResource.OpenstackImage(
      label,
      name,
      "",
      tags,
      Map.empty,
      "raw",
      "public",
      replace = false,
      keystone,
      adminPassword,
      ca,
      present = false,
      timeout = timeout
    )

  /** The Python script an agent without `ApplyOpenstack` runs for an image
    * (`ensure [--replace]`, `check`, `exists` or `remove`, given as its
    * arguments).
    */
  private[orchestrator] def openstackImageScript(
      i: ApplyResource.OpenstackImage
  ): String =
    val props = i.properties.toList
      .sortBy(_._1)
      .map((k, v) =>
        pyString("property", k) + ": " + pyString("a property value", v)
      )
    val spec = "{" + List(
      "'name': " + pyString("name", i.name),
      "'file': " + pyString("file", i.file),
      "'disk_format': " + pyString("disk format", i.diskFormat),
      "'visibility': " + pyString("visibility", i.visibility),
      "'tags': " + i.tags.map(pyString("a tag", _)).mkString("[", ", ", "]"),
      "'properties': " + props.mkString("{", ", ", "}")
    ).mkString(", ") + "}"
    openstackScript(
      openstackImagePython,
      i.keystone,
      i.adminPassword,
      i.ca,
      spec
    )

  private def requireKeystoneUrl(keystone: String): Unit =
    require(
      keystone.startsWith("https://") || keystone.startsWith("http://"),
      s"not a Keystone URL: '$keystone'"
    )

  /** A Nova flavor as a description: the flavor `id` with the `name`, `ram`
    * (MB), `vcpus` and `disk` (GB), public. It is `unchanged` while the flavor
    * is as wanted; a flavor with other values is deleted and made again
    * (servers keep their own copy). The agent calls Nova itself
    * (`ApplyOpenstack`, policy operation `apply-openstack`); an agent without
    * it gets a Python script, run from the command line.
    */
  def openstackFlavor(
      label: String,
      id: String,
      name: String,
      ram: Int,
      vcpus: Int,
      disk: Int,
      keystone: String,
      adminPassword: Secret,
      ca: String,
      timeout: Int = 120
  ): ApplyResource =
    keystoneName("flavor id", id)
    keystoneName("flavor name", name)
    require(
      ram > 0 && vcpus > 0 && disk >= 0,
      "a flavor needs positive memory and vCPUs, and a disk of 0 or more"
    )
    requireKeystoneUrl(keystone)
    ApplyResource.OpenstackFlavor(
      label,
      id,
      name,
      ram,
      vcpus,
      disk,
      keystone,
      adminPassword,
      ca,
      present = true,
      timeout = timeout
    )

  /** What `openstackFlavor` made, removed again. It does nothing while the
    * flavor is not there, or while the cloud cannot be reached (it is being
    * torn down).
    */
  def absentOpenstackFlavor(
      label: String,
      id: String,
      keystone: String,
      adminPassword: Secret,
      ca: String,
      timeout: Int = 120
  ): ApplyResource =
    keystoneName("flavor id", id)
    requireKeystoneUrl(keystone)
    // Only the id says what to remove; the rest is what the read wants to see.
    ApplyResource.OpenstackFlavor(
      label,
      id,
      id,
      1,
      1,
      0,
      keystone,
      adminPassword,
      ca,
      present = false,
      timeout = timeout
    )

  /** A Nova key pair as a description: the pair `name`, made by Nova with no
    * public key given. By default it belongs to the admin user; with `owner` (a
    * user name and its password) it belongs to that user and is made in
    * `project`, which is where a service looks it up as itself. The private
    * half is written to `privateKeyFile` (root only, when the pair is made) if
    * one is named, and is otherwise not kept. It is `unchanged` while the key
    * pair exists. The agent calls Nova itself (`ApplyOpenstack`); an agent
    * without it gets a Python script, run from the command line.
    */
  def openstackKeypair(
      label: String,
      name: String,
      keystone: String,
      adminPassword: Secret,
      ca: String,
      owner: Option[(String, Secret)] = None,
      project: String = "admin",
      privateKeyFile: Option[String] = None,
      timeout: Int = 120
  ): ApplyResource =
    keystoneName("key pair name", name)
    keystoneName("project", project)
    owner.foreach((user, _) => keystoneName("key pair owner", user))
    privateKeyFile.foreach(f =>
      require(
        f.startsWith("/"),
        s"the private key file must be an absolute path: '$f'"
      )
    )
    requireKeystoneUrl(keystone)
    val entry = ApplyResource.OpenstackKeypair(
      label,
      name,
      keystone,
      adminPassword,
      ca,
      owner.fold("admin")(_._1),
      owner.fold(adminPassword)(_._2),
      project,
      privateKeyFile,
      present = true,
      timeout = timeout
    )
    // The script of an agent without the call holds the text as Python
    // literals, which take printable ASCII only: refuse the rest here.
    openstackKeypairScript(entry)
    entry

  /** What `openstackKeypair` made, removed again (`owner` and `project` are
    * those it was made with). It does nothing while the key pair is not there,
    * or while the cloud cannot be reached.
    */
  def absentOpenstackKeypair(
      label: String,
      name: String,
      keystone: String,
      adminPassword: Secret,
      ca: String,
      owner: Option[(String, Secret)] = None,
      project: String = "admin",
      timeout: Int = 120
  ): ApplyResource =
    keystoneName("key pair name", name)
    keystoneName("project", project)
    owner.foreach((user, _) => keystoneName("key pair owner", user))
    requireKeystoneUrl(keystone)
    val entry = ApplyResource.OpenstackKeypair(
      label,
      name,
      keystone,
      adminPassword,
      ca,
      owner.fold("admin")(_._1),
      owner.fold(adminPassword)(_._2),
      project,
      None,
      present = false,
      timeout = timeout
    )
    openstackKeypairScript(entry)
    entry

  /** The Python script an agent without `ApplyOpenstack` runs for a flavor
    * (`ensure`, `check`, `exists` or `remove`, given as its argument).
    */
  private[orchestrator] def openstackFlavorScript(
      f: ApplyResource.OpenstackFlavor
  ): String =
    val spec = "{" + List(
      "'id': " + pyString("id", f.flavorId),
      "'name': " + pyString("name", f.name),
      s"'ram': ${f.ram}",
      s"'vcpus': ${f.vcpus}",
      s"'disk': ${f.disk}"
    ).mkString(", ") + "}"
    openstackScript(
      openstackFlavorPython,
      f.keystone,
      f.adminPassword,
      f.ca,
      spec
    )

  /** The same for a key pair. */
  private[orchestrator] def openstackKeypairScript(
      k: ApplyResource.OpenstackKeypair
  ): String =
    val spec = "{" + List(
      "'name': " + pyString("name", k.name),
      "'user': " + pyString("user", k.user),
      "'password': " +
        (if k.user == "admin" then "ADMIN_PW"
         else pyString("the owner's password", k.password.reveal)),
      "'project': " + pyString("project", k.project),
      "'keyfile': " + k.privateKeyFile
        .map(pyString("private key file", _))
        .getOrElse("None")
    ).mkString(", ") + "}"
    openstackScript(
      openstackKeypairPython,
      k.keystone,
      k.adminPassword,
      k.ca,
      spec
    )

  /** A script run from the command line with the verb as its argument. */
  private[orchestrator] def openstackCommandLine(
      script: String,
      verb: String,
      redirect: String = ""
  ): String =
    s"python3 - $verb$redirect <<'ORPHERA_OPENSTACK'\n$script\nORPHERA_OPENSTACK"

  /** The subnet of an `openstackNetwork`: IPv4 `cidr`, the `gateway` (None for
    * none), an optional allocation `pool` (first, last address) and whether
    * DHCP is on.
    */
  final case class OpenstackSubnet(
      name: String,
      cidr: String,
      gateway: Option[String] = None,
      pool: Option[(String, String)] = None,
      dhcp: Boolean = true
  )

  private def requireAddress(what: String, text: String): Unit =
    require(
      text.nonEmpty && text.forall(c => c.isDigit || "./".contains(c)),
      s"$what is not an IPv4 address or network: '$text'"
    )

  /** A Neutron network (with at most one IPv4 subnet) of `project` as a
    * description. `flat = Some(physnet)` makes a flat provider network on that
    * physical network; without it the network is a tenant network of whatever
    * type Neutron chooses. `shared` and `external` are set as given. It is
    * `unchanged` while the network, its flags and its subnet's CIDR are as
    * described. An existing network of that name in the project has its flags
    * put right; one that is not flat on `flat` is an error, and so is a subnet
    * with another CIDR. The agent calls Neutron itself (`ApplyOpenstack`,
    * policy operation `apply-openstack`); an agent without it gets a Python
    * script, run from the command line.
    */
  def openstackNetwork(
      label: String,
      name: String,
      keystone: String,
      adminPassword: Secret,
      ca: String,
      project: String = "admin",
      flat: Option[String] = None,
      shared: Boolean = false,
      external: Boolean = false,
      subnet: Option[OpenstackSubnet] = None,
      timeout: Int = 180
  ): ApplyResource =
    keystoneName("network name", name)
    keystoneName("project", project)
    flat.foreach(keystoneName("physical network", _))
    subnet.foreach { sn =>
      keystoneName("subnet name", sn.name)
      requireAddress("a CIDR", sn.cidr)
      sn.gateway.foreach(requireAddress("a gateway", _))
      sn.pool.foreach((a, b) => {
        requireAddress("a pool address", a); requireAddress("a pool address", b)
      })
    }
    requireKeystoneUrl(keystone)
    ApplyResource.OpenstackNetwork(
      label,
      name,
      project,
      flat,
      shared,
      external,
      subnet,
      keystone,
      adminPassword,
      ca,
      present = true,
      timeout = timeout
    )

  /** What `openstackNetwork` made, removed again: the network's ports (except
    * the DHCP ones) and the network, which Neutron may hold for a while. It
    * does nothing while the network is not there, or while the cloud cannot be
    * reached.
    */
  def absentOpenstackNetwork(
      label: String,
      name: String,
      keystone: String,
      adminPassword: Secret,
      ca: String,
      project: String = "admin",
      timeout: Int = 300
  ): ApplyResource =
    keystoneName("network name", name)
    keystoneName("project", project)
    requireKeystoneUrl(keystone)
    ApplyResource.OpenstackNetwork(
      label,
      name,
      project,
      None,
      shared = false,
      external = false,
      None,
      keystone,
      adminPassword,
      ca,
      present = false,
      timeout = timeout
    )

  /** A Neutron security group of `project` with ingress rules from anywhere
    * (IPv4) as a description. `rules` are pairs of protocol and port,
    * `("tcp", Some(9443))` or `("icmp", None)`. It is `unchanged` while the
    * group exists with every rule; missing rules are added and other rules are
    * left alone. The agent calls Neutron itself (`ApplyOpenstack`); an agent
    * without it gets a Python script, run from the command line.
    */
  def openstackSecurityGroup(
      label: String,
      name: String,
      description: String,
      rules: List[(String, Option[Int])],
      keystone: String,
      adminPassword: Secret,
      ca: String,
      project: String = "admin",
      timeout: Int = 120
  ): ApplyResource =
    keystoneName("security group name", name)
    keystoneName("project", project)
    rules.foreach { (proto, port) =>
      require(
        Set("tcp", "udp", "icmp").contains(proto),
        s"not a protocol: '$proto'"
      )
      require(port.forall(p => p > 0 && p < 65536), s"not a port: $port")
    }
    requireKeystoneUrl(keystone)
    val group = ApplyResource.OpenstackSecurityGroup(
      label,
      name,
      description,
      rules,
      project,
      keystone,
      adminPassword,
      ca,
      present = true,
      timeout = timeout
    )
    // The script of an agent without the call holds the text as Python
    // literals, which take printable ASCII only: refuse the rest here.
    openstackSecurityGroupScript(group)
    group

  /** What `openstackSecurityGroup` made, removed again. It does nothing while
    * the group is not there, or while the cloud cannot be reached; a group that
    * is still in use is an error.
    */
  def absentOpenstackSecurityGroup(
      label: String,
      name: String,
      keystone: String,
      adminPassword: Secret,
      ca: String,
      project: String = "admin",
      timeout: Int = 120
  ): ApplyResource =
    keystoneName("security group name", name)
    keystoneName("project", project)
    requireKeystoneUrl(keystone)
    ApplyResource.OpenstackSecurityGroup(
      label,
      name,
      "",
      Nil,
      project,
      keystone,
      adminPassword,
      ca,
      present = false,
      timeout = timeout
    )

  /** The Python script an agent without `ApplyOpenstack` runs for a network
    * (`ensure`, `check`, `exists` or `remove`, given as its argument).
    */
  private[orchestrator] def openstackNetworkScript(
      n: ApplyResource.OpenstackNetwork
  ): String =
    def py(b: Boolean) = if b then "True" else "False"
    val subnetSpec = n.subnet match
      case None     => "None"
      case Some(sn) =>
        "{" + List(
          "'name': " + pyString("subnet name", sn.name),
          "'cidr': " + pyString("cidr", sn.cidr),
          "'gateway': " + sn.gateway
            .map(pyString("gateway", _))
            .getOrElse("None"),
          "'pool': " + sn.pool
            .map((a, b) => s"(${pyString("pool", a)}, ${pyString("pool", b)})")
            .getOrElse("None"),
          "'dhcp': " + py(sn.dhcp)
        ).mkString(", ") + "}"
    val spec = "{" + List(
      "'name': " + pyString("name", n.name),
      "'project': " + pyString("project", n.project),
      "'flat': " + n.flat
        .map(pyString("physical network", _))
        .getOrElse("None"),
      "'shared': " + py(n.shared),
      "'external': " + py(n.external),
      "'subnet': " + subnetSpec
    ).mkString(", ") + "}"
    openstackScript(
      openstackNetworkPython,
      n.keystone,
      n.adminPassword,
      n.ca,
      spec
    )

  /** The same for a security group. */
  private[orchestrator] def openstackSecurityGroupScript(
      g: ApplyResource.OpenstackSecurityGroup
  ): String =
    val ruleText = g.rules
      .map((proto, port) =>
        s"(${pyString("protocol", proto)}, ${port.map(_.toString).getOrElse("None")})"
      )
      .mkString("[", ", ", "]")
    val spec = "{" + List(
      "'name': " + pyString("name", g.name),
      "'project': " + pyString("project", g.project),
      "'description': " + pyString("description", g.description),
      "'rules': " + ruleText
    ).mkString(", ") + "}"
    openstackScript(
      openstackSecurityGroupPython,
      g.keystone,
      g.adminPassword,
      g.ca,
      spec
    )

  // The helper of `helmRelease`: a root-only shell script (it may hold secret values) with the whole description
  // in it. check = the hash of the description last installed is the one given and Helm lists the release as
  // deployed; ensure = (re)install with `helm upgrade --install`; exists/remove for the absent kind.
  private val helmReleaseScript: String =
    """#!/bin/sh
set -e
export KUBECONFIG=@@KUBECONFIG@@
REL=@@REL@@
NS=@@NS@@
CHART=@@CHART@@
REPO=@@REPO@@
URL=@@URL@@
VERSION=@@VERSION@@
STATE=@@STATE@@
WANT=@@WANT@@
REUSE=@@REUSE@@
CHARTNAME=@@CHARTNAME@@

deployed() {
  helm status "$REL" -n "$NS" -o json 2>/dev/null | grep -Eq '"status": ?"deployed"'
}

case "$1" in
  check)
    [ "$(cat "$STATE" 2>/dev/null)" = "$WANT" ] && deployed
    ;;
  exists)
    deployed
    ;;
  ensure)
    helm repo add "$REPO" "$URL" --force-update >/dev/null
    helm repo update >/dev/null
    if [ "$REUSE" = 1 ]; then
      CUR=$(helm list -n "$NS" --filter "^${REL}\$" -o json | python3 -c 'import sys,json; r=json.load(sys.stdin); print(r[0]["chart"] if r else "")')
      if [ -z "$CUR" ]; then echo "the release $REL is not installed in $NS" >&2; exit 1; fi
      V="${CUR#"$CHARTNAME"-}"
    elif [ -n "$VERSION" ]; then
      V=$(helm show chart "$CHART" --version "$VERSION" | awk '/^version:/{print $2}')
    else
      V=$(helm show chart "$CHART" | awk '/^version:/{print $2}')
    fi
    if [ -z "$V" ]; then echo "cannot find a version of $CHART" >&2; exit 1; fi
    echo "installing $CHART $V as $REL in $NS"
@@VALUES@@
    EXTRA=""
@@EXTRA@@
    helm upgrade --install "$REL" "$CHART" --version "$V" --namespace "$NS" @@NSARG@@@@VALUESARG@@@@SETS@@$EXTRA @@WAIT@@
    mkdir -p "$(dirname "$STATE")"
    echo "$WANT" > "$STATE"
    echo "$REL $V installed"
    ;;
  remove)
    helm uninstall "$REL" -n "$NS" || true
    rm -f "$STATE"
    ;;
  *)
    echo "usage: ensure | check | exists | remove" >&2
    exit 1
    ;;
esac
"""

  /** The helper `helmRelease` writes for the release `release` in `namespace`.
    */
  def helmReleaseHelperPath(
      namespace: String,
      release: String,
      variant: String = ""
  ): String =
    s"/usr/local/sbin/orphera-helm-$namespace-$release" +
      (if variant.isEmpty then "" else s"-$variant")

  /** The state file of a release made by `helmRelease` (the hash of the
    * description last installed).
    */
  def helmReleaseStatePath(
      namespace: String,
      release: String,
      stateDir: String = "/var/lib/orphera/helm",
      variant: String = ""
  ): String =
    s"$stateDir/$namespace-$release" +
      (if variant.isEmpty then "" else s"-$variant") + ".sha"

  private def helmName(what: String, text: String): Unit =
    require(
      text.nonEmpty && text.forall(c => c.isLetterOrDigit || "_-.".contains(c)),
      s"$what must be letters, digits and _ - . , not '$text'"
    )

  /** A Helm release as a description: `chart` (`repo/name`) from the repository
    * at `repoUrl`, installed as `release` in `namespace` (made if missing) with
    * the YAML `values` and the `set` pairs, on the cluster the `kubeconfig`
    * names. The result is the helper (a root-only script that holds the values,
    * which may be secret) and the command that runs it. The command is
    * `unchanged` while the hash of the chart, version, values and set pairs
    * last installed (kept in `helmReleaseStatePath`) is the description given
    * and Helm lists the release as deployed; otherwise it runs
    * `helm upgrade --install --wait`. With a `version` that chart version is
    * installed (a range such as `~1.18.0` is resolved by Helm to the newest
    * match when the helper installs, and the description, not the match, is
    * what the check compares); without one the newest is installed the first
    * time and again whenever the description changes, and a run that changes
    * nothing never upgrades. A change made to the release outside this
    * description is not noticed unless the release stops being deployed.
    * `valuesFrom` pairs a placeholder name with a file on the node: a line of
    * the values that holds only `@@NAME@@` is replaced, when the helper runs,
    * by the lines of that file with the placeholder's indentation (for a
    * certificate inside a YAML block). A change to such a file is not noticed
    * by the check. `valuesFiles` are further values files on the node that are
    * passed with `-f` after the values, in the order given, when they exist and
    * are not empty (settings another playbook keeps there); the check does not
    * see them either. With `reuseValues` the release must already be installed:
    * the helper runs `helm upgrade --reuse-values` with the chart version the
    * release has now (the values given are laid over the release's own, which
    * is how a playbook adds settings to a release another one installed), and
    * stops with a message when the release is not there. A `variant` is added
    * to the helper's and the state file's names, for a second description of
    * the same release (the one that installs it and the one that adds to it).
    */
  def helmRelease(
      label: String,
      release: String,
      chart: String,
      repoUrl: String,
      namespace: String,
      version: Option[String] = None,
      values: Option[Secret] = None,
      set: List[(String, String)] = Nil,
      kubeconfig: String = "/etc/kubernetes/admin.conf",
      wait: Boolean = true,
      minutes: Int = 10,
      stateDir: String = "/var/lib/orphera/helm",
      valuesFrom: List[(String, String)] = Nil,
      valuesFiles: List[String] = Nil,
      reuseValues: Boolean = false,
      variant: String = ""
  ): (ApplyResource, ApplyResource) =
    helmName("a release name", release)
    helmName("a namespace", namespace)
    if variant.nonEmpty then helmName("a variant", variant)
    val parts = chart.split("/", -1)
    require(parts.length == 2, s"the chart must be repo/name, not '$chart'")
    parts.foreach(helmName("a chart or repository name", _))
    require(
      repoUrl.startsWith("https://") || repoUrl.startsWith("http://"),
      s"not a repository URL: '$repoUrl'"
    )
    version.foreach(v =>
      require(
        v.nonEmpty && v.forall(c =>
          c.isLetterOrDigit || "._-+~^<>=*,".contains(c)
        ),
        s"not a chart version or version range: '$v'"
      )
    )
    require(
      kubeconfig.startsWith("/"),
      s"the kubeconfig must be an absolute path: '$kubeconfig'"
    )
    require(minutes > 0, "minutes must be positive")
    valuesFrom.foreach { (tag, file) =>
      require(
        tag.nonEmpty && tag.forall(c => c.isUpper || c.isDigit || c == '_'),
        s"a placeholder name must be capitals, digits and _, not '$tag'"
      )
      require(
        file.startsWith("/"),
        s"a values file must be an absolute path: '$file'"
      )
    }
    valuesFiles.foreach(f =>
      require(
        f.startsWith("/") && f.forall(c =>
          c.isLetterOrDigit || "/_-.".contains(c)
        ),
        s"a values file must be an absolute path of letters, digits and / _ - . , not '$f'"
      )
    )
    set.foreach { (k, v) =>
      require(
        k.nonEmpty && k.forall(c => c >= ' ' && c <= '~'),
        s"not a value name: '$k'"
      )
      require(
        v.forall(c => c >= ' ' && c <= '~'),
        s"a set value must be printable ASCII: '$v'"
      )
    }
    val text = values.map(_.reveal)
    text.foreach(t =>
      require(
        !t.linesIterator.exists(_ == "ORPHERA_VALUES_END"),
        "the values must not contain a line ORPHERA_VALUES_END"
      )
    )
    val want = cephSpecSha(
      List(
        chart,
        version.getOrElse(""),
        text.getOrElse(""),
        set.map((k, v) => s"$k=$v").mkString("\n"),
        valuesFrom.map((t, f) => s"$t=$f").mkString("\n")
      ).++(if reuseValues then List("reuse") else Nil).mkString("\u0000")
    )
    // Built without stripMargin: a line of the values may itself start with `|` (a YAML block scalar).
    val valuesBlock = text match
      case Some(t) =>
        List(
          "    VALS=$(mktemp)",
          "    trap 'rm -f \"$VALS\"' EXIT",
          "    cat > \"$VALS\" <<'ORPHERA_VALUES_END'",
          t,
          "ORPHERA_VALUES_END"
        ).mkString("\n") + valuesFrom
          .map((tag, file) =>
            List(
              s"    [ -s ${Apply.quote(file)} ] || { echo ${Apply.quote(file + " is missing")} >&2; exit 1; }",
              "    awk -v tag=" + Apply.quote(
                "@@" + tag + "@@"
              ) + " -v file=" + Apply.quote(file) +
                " '{ t = $0; sub(/^ +/, \"\", t); if (t == tag) { ind = substr($0, 1, length($0) - length(t)); while ((getline l < file) > 0) print ind l; close(file) } else print }' \"$VALS\" > \"$VALS.new\"",
              "    mv \"$VALS.new\" \"$VALS\""
            ).mkString("\n", "\n", "")
          )
          .mkString
      case None => ""
    val script = helmReleaseScript
      .replace("@@KUBECONFIG@@", Apply.quote(kubeconfig))
      .replace("@@REL@@", Apply.quote(release))
      .replace("@@NS@@", Apply.quote(namespace))
      .replace("@@CHART@@", Apply.quote(chart))
      .replace("@@REPO@@", Apply.quote(parts(0)))
      .replace("@@URL@@", Apply.quote(repoUrl))
      .replace("@@VERSION@@", Apply.quote(version.getOrElse("")))
      .replace(
        "@@STATE@@",
        Apply.quote(
          helmReleaseStatePath(namespace, release, stateDir, variant)
        )
      )
      .replace("@@WANT@@", Apply.quote(want))
      .replace("@@REUSE@@", if reuseValues then "1" else "0")
      .replace("@@CHARTNAME@@", Apply.quote(parts(1)))
      .replace(
        "@@NSARG@@",
        if reuseValues then "--reuse-values " else "--create-namespace "
      )
      .replace("@@VALUES@@", valuesBlock)
      .replace(
        "@@EXTRA@@",
        valuesFiles
          .map(f => s"    if [ -s $f ]; then EXTRA=\"$$EXTRA -f $f\"; fi")
          .mkString("\n")
      )
      .replace("@@VALUESARG@@", if text.isDefined then "-f \"$VALS\" " else "")
      .replace(
        "@@SETS@@",
        set.map((k, v) => s"--set ${Apply.quote(s"$k=$v")} ").mkString
      )
      .replace("@@WAIT@@", if wait then s"--wait --timeout ${minutes}m" else "")
    val path = helmReleaseHelperPath(namespace, release, variant)
    val helper = secretFile(
      path,
      Secret(script),
      mode = "0700",
      owner = "root",
      group = "root"
    )
    val ensure = command(
      label,
      s"${Apply.quote(path)} ensure",
      unless = s"${Apply.quote(path)} check >/dev/null 2>&1",
      timeout = minutes * 60 + 120
    ).after(helper)
    (helper, ensure)

  /** What `helmRelease` made, removed again. It does nothing without the helper
    * or while the release is not deployed.
    */
  def absentHelmRelease(
      label: String,
      release: String,
      namespace: String,
      timeout: Int = 300
  ): ApplyResource =
    helmName("a release name", release)
    helmName("a namespace", namespace)
    val path = Apply.quote(helmReleaseHelperPath(namespace, release))
    command(
      label,
      s"""$path remove || echo "helm uninstall failed (continuing)"""",
      onlyIf = s"[ -x $path ] && $path exists >/dev/null 2>&1",
      timeout = timeout
    )

  // The helper of `kubeObjects`: a root-only shell script (the YAML may hold secrets) with the objects in it.
  // check = the hash of the YAML last applied is the one given and every object is still there;
  // ensure = `kubectl apply`; exists/remove for the absent kind.
  private val kubeObjectsScript: String =
    """#!/bin/sh
set -e
export KUBECONFIG=@@KUBECONFIG@@
STATE=@@STATE@@
TMP=$(mktemp)
trap 'rm -f "$TMP" "$TMP.new"' EXIT
cat > "$TMP" <<'ORPHERA_KUBE_EOF'
@@YAML@@
ORPHERA_KUBE_EOF
@@RENDER@@

present() {
  kubectl get -f "$TMP" -o name >/dev/null 2>&1
}

want() {
  sha256sum "$TMP" | cut -d' ' -f1
}

case "$1" in
  check)
    [ "$(cat "$STATE" 2>/dev/null)" = "$(want)" ] && present
    ;;
  exists)
    present
    ;;
  ensure)
    kubectl apply -f "$TMP"
    mkdir -p "$(dirname "$STATE")"
    want > "$STATE"
    ;;
  remove)
    kubectl delete -f "$TMP" --ignore-not-found
    rm -f "$STATE"
    ;;
  *)
    echo "usage: ensure | check | exists | remove" >&2
    exit 1
    ;;
esac
"""

  /** The helper `kubeObjects` writes under the name `name`. */
  def kubeObjectsHelperPath(name: String): String =
    s"/usr/local/sbin/orphera-kube-$name"

  /** The state file of `kubeObjects` (the hash of the YAML last applied). */
  def kubeObjectsStatePath(
      name: String,
      stateDir: String = "/var/lib/orphera/kube"
  ): String =
    s"$stateDir/$name.sha"

  /** Kubernetes objects as a description: the YAML in `yaml` (one or more
    * documents, each with its namespace where it has one) applied to the
    * cluster the `kubeconfig` names. The result is the helper (a root-only
    * script that holds the YAML, which may hold secrets) and the command that
    * runs it. The command is `unchanged` while the hash of the YAML last
    * applied (kept in `kubeObjectsStatePath`) is the description given and
    * `kubectl get` finds every object, so an object deleted by hand is made
    * again; otherwise it runs `kubectl apply`. A change made to an object's
    * fields by hand is not noticed. `name` names the helper and the state file.
    * `yamlFrom` pairs a placeholder name with a file on the node: a line of the
    * YAML that holds only `@@NAME@@` is replaced, when the helper runs, by the
    * lines of that file with the placeholder's indentation (a certificate in a
    * ConfigMap's `|` block). The check looks at the YAML after that, so a
    * change to the file is applied; a missing or empty file stops the helper
    * with a message.
    */
  def kubeObjects(
      label: String,
      name: String,
      yaml: Secret,
      kubeconfig: String = "/etc/kubernetes/admin.conf",
      stateDir: String = "/var/lib/orphera/kube",
      timeout: Int = 180,
      yamlFrom: List[(String, String)] = Nil
  ): (ApplyResource, ApplyResource) =
    helmName("a name", name)
    yamlFrom.foreach { (tag, file) =>
      require(
        tag.nonEmpty && tag.forall(c => c.isUpper || c.isDigit || c == '_'),
        s"a placeholder name must be capitals, digits and _, not '$tag'"
      )
      require(
        file.startsWith("/"),
        s"a file must be an absolute path: '$file'"
      )
    }
    val text = yaml.reveal.replaceAll("\\n+$", "")
    require(text.nonEmpty, "the YAML is empty")
    require(
      !text.linesIterator.exists(_ == "ORPHERA_KUBE_EOF"),
      "the YAML holds the line ORPHERA_KUBE_EOF"
    )
    val script = kubeObjectsScript
      .replace("@@KUBECONFIG@@", Apply.quote(kubeconfig))
      .replace("@@STATE@@", Apply.quote(kubeObjectsStatePath(name, stateDir)))
      .replace(
        "@@RENDER@@",
        yamlFrom
          .map((tag, file) =>
            List(
              s"[ -s ${Apply.quote(file)} ] || { echo ${Apply.quote(file + " is missing")} >&2; exit 1; }",
              "awk -v tag=" + Apply.quote(
                "@@" + tag + "@@"
              ) + " -v file=" + Apply.quote(file) +
                " '{ t = $0; sub(/^ +/, \"\", t); if (t == tag) { ind = substr($0, 1, length($0) - length(t)); while ((getline l < file) > 0) print ind l; close(file) } else print }' \"$TMP\" > \"$TMP.new\"",
              "mv \"$TMP.new\" \"$TMP\""
            ).mkString("\n")
          )
          .mkString("\n")
      )
      .replace("@@YAML@@", text)
    val path = kubeObjectsHelperPath(name)
    val helper = secretFile(
      path,
      Secret(script),
      mode = "0700",
      owner = "root",
      group = "root"
    )
    val ensure = command(
      label,
      s"${Apply.quote(path)} ensure",
      unless = s"${Apply.quote(path)} check >/dev/null 2>&1",
      timeout = timeout
    ).after(helper)
    (helper, ensure)

  /** What `kubeObjects` made, deleted again. It does nothing without the helper
    * or while the objects are not there.
    */
  def absentKubeObjects(
      label: String,
      name: String,
      timeout: Int = 180
  ): ApplyResource =
    helmName("a name", name)
    val path = Apply.quote(kubeObjectsHelperPath(name))
    command(
      label,
      s"""$path remove || echo "kubectl delete failed (continuing)"""",
      onlyIf = s"[ -x $path ] && $path exists >/dev/null 2>&1",
      timeout = timeout
    )

  private def cephName(what: String, text: String): Unit =
    require(
      text.nonEmpty && text.forall(c => c.isLetterOrDigit || "_-.".contains(c)),
      s"$what must be letters, digits and _ - . , not '$text'"
    )

  private def cephEntity(entity: String): Unit =
    val parts = entity.split("\\.", 2)
    require(
      parts.length == 2 && parts(0).nonEmpty && parts(0).forall(
        _.isLower
      ) && parts(1).nonEmpty &&
        parts(1).forall(c => c.isLetterOrDigit || "_-.".contains(c)),
      s"a cephx user is TYPE.NAME such as client.cinder, not '$entity'"
    )

  /** A pool on a Ceph cluster, as a description, for a node that has `cephadm`
    * (the commands run in `cephadm shell`). It is `unchanged` while the pool is
    * listed; otherwise it is created (an existing pool is never touched) and
    * initialised for `application`: `rbd pool init` for `rbd`, and
    * `ceph osd pool application enable` for any other.
    */
  def cephPool(
      label: String,
      pool: String,
      application: String = "rbd",
      timeout: Int = 180
  ): ApplyResource =
    cephName("a pool name", pool)
    cephName("an application", application)
    val init =
      if application == "rbd" then s"cephadm shell -- rbd pool init $pool"
      else
        s"cephadm shell -- ceph osd pool application enable $pool $application"
    command(
      label,
      s"""set -e
         |cephadm shell -- ceph osd pool create $pool
         |$init
         |echo "pool $pool ready"""".stripMargin,
      unless =
        s"cephadm shell -- ceph osd pool ls 2>/dev/null | grep -qx $pool",
      timeout = timeout
    )

  /** The pool gone, with every object in it: the monitors are allowed to delete
    * pools for the removal only. It does nothing while the pool is not listed.
    * When Ceph cannot be queried the guard says yes, so the removal runs and
    * fails with Ceph's own message: a cluster that is down is not "nothing to
    * remove".
    */
  def absentCephPool(
      label: String,
      pool: String,
      timeout: Int = 180
  ): ApplyResource =
    cephName("a pool name", pool)
    command(
      label,
      s"""R=0
         |cephadm shell -- ceph config set mon mon_allow_pool_delete true || R=1
         |cephadm shell -- ceph osd pool delete $pool $pool --yes-i-really-really-mean-it || R=1
         |cephadm shell -- ceph config set mon mon_allow_pool_delete false || R=1
         |[ "$$R" = 0 ] || exit 1
         |echo "pool $pool removed"""".stripMargin,
      onlyIf =
        s"""OUT=$$(cephadm shell -- ceph osd pool ls 2>/dev/null) || exit 0
           |echo "$$OUT" | tr -d '\\r' | grep -qx $pool""".stripMargin,
      timeout = timeout
    )

  /** Every pool whose name is one of `exact` or starts with one of `prefixes`
    * gone, with all the objects in them, as a description: for a service that
    * makes pools of its own whose list is not fixed (the object gateway's
    * `.rgw.root` and `default.rgw.*`). A name is matched whole, or as the
    * beginning of the pool name, never as a pattern. The monitors are allowed
    * to delete pools only while it runs. It is wanted while a pool matches or
    * when Ceph cannot be queried, and does nothing when none matches.
    */
  def absentCephPools(
      label: String,
      exact: List[String] = Nil,
      prefixes: List[String] = Nil,
      timeout: Int = 600
  ): ApplyResource =
    require(
      exact.nonEmpty || prefixes.nonEmpty,
      "absentCephPools needs at least one pool name or prefix"
    )
    exact.foreach(cephName("a pool name", _))
    prefixes.foreach(cephName("a pool name prefix", _))
    def literal(name: String): String = name.replace(".", "\\.")
    val pattern =
      (exact.map(literal(_) + "$") ++ prefixes.map(literal)).mkString("|")
    command(
      label,
      s"""OUT=$$(cephadm shell -- ceph osd pool ls 2>/dev/null) || { echo "cannot list the pools" >&2; exit 1; }
         |POOLS=$$(echo "$$OUT" | tr -d '\\r' | grep -E '^($pattern)' || true)
         |if [ -z "$$POOLS" ]; then echo "no matching pools"; exit 0; fi
         |R=0
         |cephadm shell -- ceph config set mon mon_allow_pool_delete true || R=1
         |for p in $$POOLS; do
         |  cephadm shell -- ceph osd pool delete $$p $$p --yes-i-really-really-mean-it || R=1
         |done
         |cephadm shell -- ceph config set mon mon_allow_pool_delete false || R=1
         |[ "$$R" = 0 ] || exit 1
         |echo "pools removed:" $$POOLS""".stripMargin,
      onlyIf =
        s"""OUT=$$(cephadm shell -- ceph osd pool ls 2>/dev/null) || exit 0
           |echo "$$OUT" | tr -d '\\r' | grep -Eq '^($pattern)'""".stripMargin,
      timeout = timeout
    )

  /** A cephx user (`client.cinder`) with a fixed key and capabilities, as a
    * description, for a node with `cephadm`. `caps` are pairs such as
    * `"mon" -> "profile rbd"` and `"osd" -> "profile rbd pool=volumes"`. It is
    * `unchanged` while the key in Ceph is the one given and every capability is
    * there, so a rotated key is applied by running it again; otherwise the user
    * is imported from a keyring file that exists only for the import. The key
    * must be a whole cephx key. For an old `aes` key the monitors are first
    * allowed to accept `aes` (CVE-2025-30156), and for an `aes256k` key their
    * setting is left as it is. Other capabilities the user has are not looked
    * at: an import sets exactly the ones given.
    */
  def cephUser(
      label: String,
      entity: String,
      key: Secret,
      caps: List[(String, String)],
      timeout: Int = 180
  ): ApplyResource =
    cephEntity(entity)
    require(caps.nonEmpty, "cephUser needs at least one capability")
    caps.foreach { (kind, value) =>
      require(
        Set("mon", "osd", "mgr", "mds").contains(kind),
        s"not a capability type: '$kind'"
      )
      require(
        value.nonEmpty && value.forall(c =>
          c >= ' ' && c <= '~' && !"\"'\\$`".contains(c)
        ),
        s"a capability must be printable ASCII without quotes, backslashes, $$ or backticks: '$value'"
      )
    }
    require(CephKeys.isKey(key.reveal), "cephUser: not a cephx key")
    val capLines =
      caps.map((kind, value) => s"    caps $kind = \"$value\"").mkString("\n")
    val file = s"orphera-$entity.keyring"
    val matches = caps
      .map((kind, value) =>
        s"""echo "$$CAPS" | grep -qF 'caps $kind = "$value"'"""
      )
      .mkString(" && ")
    command(
      label,
      s"""set -e
         |${CephKeys.allowCiphersFor(key.reveal, entity)}
         |umask 077
         |KEYRING=/tmp/$file
         |trap 'rm -f "$$KEYRING"' EXIT
         |cat > "$$KEYRING" <<'KEYRING_END'
         |[$entity]
         |    key = ${key.reveal}
         |$capLines
         |KEYRING_END
         |cephadm shell --mount "$$KEYRING" -- ceph auth import -i /mnt/$file
         |cephadm shell -- ceph auth get $entity >/dev/null
         |echo "$entity ready"""".stripMargin,
      unless =
        s"""[ "$$(cephadm shell -- ceph auth get-key $entity 2>/dev/null)" = "${key.reveal}" ] && CAPS=$$(cephadm shell -- ceph auth get $entity 2>/dev/null) && $matches""",
      timeout = timeout
    )

  /** The cephx user gone, as a description; nothing happens while it is not
    * listed. When Ceph cannot be queried the guard says yes, so the removal
    * runs and fails with Ceph's own message.
    */
  def absentCephUser(
      label: String,
      entity: String,
      timeout: Int = 180
  ): ApplyResource =
    cephEntity(entity)
    command(
      label,
      s"""set -e
         |cephadm shell -- ceph auth del $entity
         |echo "$entity removed"""".stripMargin,
      onlyIf = s"""OUT=$$(cephadm shell -- ceph auth ls 2>/dev/null) || exit 0
           |echo "$$OUT" | tr -d '\\r' | grep -qx '$entity'""".stripMargin,
      timeout = timeout
    )

  private def rgwKeyText(what: String, text: String): Unit =
    require(
      text.length >= 4 && text.length <= 128 && text.forall(c =>
        c.isLetterOrDigit || "_-".contains(c)
      ),
      s"$what must be 4 to 128 letters, digits, _ or -"
    )

  /** An S3 user of the Ceph object gateway (`radosgw-admin`) with a fixed
    * access key and secret key, as a description, for a node with `cephadm`. It
    * is `unchanged` while the user exists and holds that key pair; the user is
    * made when it is missing, and a user that exists without that key pair gets
    * it added (its other keys are left alone). The keys are arguments of
    * `radosgw-admin` while the command runs, since it takes no file: on the
    * Ceph node, in the process list, for that moment.
    */
  def rgwUser(
      label: String,
      uid: String,
      displayName: String,
      accessKey: String,
      secretKey: Secret,
      timeout: Int = 180
  ): ApplyResource =
    cephName("a user id", uid)
    require(
      displayName.nonEmpty && displayName.forall(c =>
        c.isLetterOrDigit || " _-.".contains(c)
      ),
      s"a display name is letters, digits, space and _ - . , not '$displayName'"
    )
    rgwKeyText("an access key", accessKey)
    rgwKeyText("a secret key", secretKey.reveal)
    val secret = secretKey.reveal
    val info = s"cephadm shell -- radosgw-admin user info --uid=$uid"
    command(
      label,
      s"""set -e
         |if ! $info >/dev/null 2>&1; then
         |  cephadm shell -- radosgw-admin user create --uid=$uid --display-name="$displayName" --access-key=$accessKey --secret-key=$secret >/dev/null
         |  echo "RGW user $uid created"
         |else
         |  cephadm shell -- radosgw-admin key create --uid=$uid --key-type=s3 --access-key=$accessKey --secret-key=$secret >/dev/null
         |  echo "RGW user $uid given the key $accessKey"
         |fi
         |$info >/dev/null""".stripMargin,
      unless =
        s"""$info 2>/dev/null | python3 -c 'import sys,json; k=json.load(sys.stdin)["keys"]; sys.exit(0 if any(x["access_key"]=="$accessKey" and x["secret_key"]=="$secret" for x in k) else 1)'""",
      timeout = timeout
    )

  /** The S3 user gone, with its keys; nothing happens while it is not found.
    * When the gateway cannot be queried the guard says yes, so the removal runs
    * and fails with its own message.
    */
  def absentRgwUser(
      label: String,
      uid: String,
      timeout: Int = 180
  ): ApplyResource =
    cephName("a user id", uid)
    command(
      label,
      s"""set -e
         |cephadm shell -- radosgw-admin user rm --uid=$uid
         |echo "RGW user $uid removed"""".stripMargin,
      onlyIf =
        s"""OUT=$$(cephadm shell -- radosgw-admin user list 2>/dev/null) || exit 0
           |echo "$$OUT" | tr -d '\\r' | grep -q '"$uid"'""".stripMargin,
      timeout = timeout
    )

  /** A CephFS filesystem, as a description, for a node with `cephadm`. It is
    * `unchanged` while `ceph fs ls` lists it and an MDS is active; otherwise it
    * is created if missing (`ceph fs volume create`, which also starts the MDS
    * daemons) and the run waits up to five minutes for an active MDS, failing
    * with a message if none comes.
    */
  def cephFilesystem(
      label: String,
      name: String,
      timeout: Int = 660
  ): ApplyResource =
    cephName("a filesystem name", name)
    val listed =
      s"""cephadm shell -- ceph fs ls 2>/dev/null | tr -d '\\r' | grep -q '^name: $name,'"""
    val active =
      """cephadm shell -- ceph mds stat 2>/dev/null | grep -q 'up:active'"""
    command(
      label,
      s"""set -e
         |if ! $listed; then
         |  cephadm shell -- ceph fs volume create $name
         |  echo "filesystem $name created"
         |fi
         |for i in $$(seq 1 60); do
         |  if $active; then echo "an MDS is active for $name"; exit 0; fi
         |  sleep 5
         |done
         |echo "no active MDS for $name after 5 minutes - check 'ceph fs status'" >&2
         |exit 1""".stripMargin,
      unless = s"$listed && $active",
      timeout = timeout
    )

  /** The filesystem gone with ALL its data (and its pools): the monitors are
    * allowed to delete pools for the removal only. It does nothing while
    * `ceph fs ls` does not list it; when Ceph cannot be queried the guard says
    * yes, so the removal fails with Ceph's own message.
    */
  def absentCephFilesystem(
      label: String,
      name: String,
      timeout: Int = 600
  ): ApplyResource =
    cephName("a filesystem name", name)
    command(
      label,
      s"""R=0
         |cephadm shell -- ceph config set mon mon_allow_pool_delete true || R=1
         |cephadm shell -- ceph fs volume rm $name --yes-i-really-mean-it || R=1
         |cephadm shell -- ceph config set mon mon_allow_pool_delete false || R=1
         |[ "$$R" = 0 ] || exit 1
         |echo "filesystem $name removed"""".stripMargin,
      onlyIf = s"""OUT=$$(cephadm shell -- ceph fs ls 2>/dev/null) || exit 0
           |echo "$$OUT" | tr -d '\\r' | grep -q '^name: $name,'""".stripMargin,
      timeout = timeout
    )

  /** An NFS-Ganesha cluster, as a description, with one daemon on the Ceph
    * orchestrator host that has the address `ip` (or the short name
    * `hostName`). It is `unchanged` while `ceph nfs cluster ls` lists it and
    * `ip`:`port` answers; otherwise it is created if missing and the run waits
    * up to five minutes for the port.
    */
  def cephNfsCluster(
      label: String,
      cluster: String,
      ip: String,
      hostName: String,
      port: Int = 2049,
      timeout: Int = 660
  ): ApplyResource =
    cephName("an NFS cluster name", cluster)
    cephName("a host name", hostName)
    require(
      ip.nonEmpty && ip.forall(c => c.isDigit || ".:".contains(c) || c.isLower),
      s"not an address: '$ip'"
    )
    require(port > 0 && port < 65536, s"not a port: $port")
    val listed =
      s"""cephadm shell -- ceph nfs cluster ls 2>/dev/null | tr -d '\\r' | grep -qw '$cluster'"""
    val up =
      s"""python3 -c "import socket; socket.create_connection(('$ip', $port), 3).close()" 2>/dev/null"""
    command(
      label,
      s"""set -e
         |if ! $listed; then
         |  HOST=$$(cephadm shell -- ceph orch host ls --format json 2>/dev/null | python3 -c "import sys, json
         |for h in json.load(sys.stdin):
         |    if h.get('addr') == '$ip' or h.get('hostname', '').split('.')[0] == '$hostName':
         |        print(h['hostname'])
         |        break")
         |  if [ -z "$$HOST" ]; then
         |    echo "no Ceph orchestrator host with address $ip or name $hostName (ceph orch host ls)" >&2
         |    exit 1
         |  fi
         |  cephadm shell -- ceph nfs cluster create $cluster "$$HOST"
         |  echo "NFS cluster $cluster created on $$HOST"
         |fi
         |for i in $$(seq 1 60); do
         |  if $up; then echo "NFS-Ganesha answers on $ip:$port"; exit 0; fi
         |  sleep 5
         |done
         |echo "NFS-Ganesha does not answer on $ip:$port after 5 minutes - check 'ceph nfs cluster info $cluster'" >&2
         |exit 1""".stripMargin,
      unless = s"$listed && $up",
      timeout = timeout
    )

  /** The NFS cluster gone; nothing happens while it is not listed, and a
    * cluster that cannot be queried is not "nothing to remove" (the guard says
    * yes and the removal fails with Ceph's message).
    */
  def absentCephNfsCluster(
      label: String,
      cluster: String,
      timeout: Int = 300
  ): ApplyResource =
    cephName("an NFS cluster name", cluster)
    command(
      label,
      s"""set -e
         |cephadm shell -- ceph nfs cluster rm $cluster
         |echo "NFS cluster $cluster removed"""".stripMargin,
      onlyIf =
        s"""OUT=$$(cephadm shell -- ceph nfs cluster ls 2>/dev/null) || exit 0
           |echo "$$OUT" | tr -d '\\r' | grep -qw '$cluster'""".stripMargin,
      timeout = timeout
    )

  private def cephOptionValue(what: String, text: String): Unit =
    require(
      text.forall(c => c >= ' ' && c <= '~' && c != '\''),
      s"$what must be printable ASCII without a single quote"
    )

  /** Ceph configuration options for one section (`who`, such as
    * `client.rgw.orphera` or `mon`), as a description, for a node with
    * `cephadm`. It is `unchanged` while `ceph config get` returns every value
    * given; otherwise each option is set (setting an option to its value is
    * harmless). Other options of the section are not looked at. A step that
    * depends on a changed option (restarting a daemon) can be notified.
    */
  def cephConfig(
      label: String,
      who: String,
      options: List[(String, String)],
      timeout: Int = 180
  ): ApplyResource =
    cephName("a configuration section", who)
    require(options.nonEmpty, "cephConfig needs at least one option")
    options.foreach { (k, v) =>
      cephName("an option name", k)
      cephOptionValue(s"the value of $k", v)
    }
    val sets = options
      .map((k, v) =>
        s"cephadm shell -- ceph config set $who $k ${Apply.quote(v)}"
      )
      .mkString("\n")
    val checks = options
      .map((k, v) =>
        s"""[ "$$(cephadm shell -- ceph config get $who $k 2>/dev/null | tr -d '\\r')" = ${Apply
            .quote(v)} ]"""
      )
      .mkString(" && ")
    command(
      label,
      s"""set -e
         |$sets
         |echo "${options.size} option(s) set for $who"""".stripMargin,
      unless = checks,
      timeout = timeout
    )

  /** Options of one section gone, as a description: every option of `who` whose
    * name starts with `prefix` (found in `ceph config dump`, where with no mask
    * the option is the first word that starts with the prefix) is removed.
    * Nothing happens while there is none; when Ceph cannot be queried the guard
    * says yes, so the removal fails with Ceph's own message.
    */
  def absentCephConfig(
      label: String,
      who: String,
      prefix: String,
      timeout: Int = 180
  ): ApplyResource =
    cephName("a configuration section", who)
    cephName("an option prefix", prefix)
    val listOptions =
      s"""cephadm shell -- ceph config dump 2>/dev/null | tr -d '\\r' | awk '$$1 == "$who" {for (i = 2; i <= NF; i++) if ($$i ~ /^$prefix/) { print $$i; break }}'"""
    command(
      label,
      s"""set -e
         |for o in $$($listOptions); do
         |  cephadm shell -- ceph config rm $who $$o
         |done
         |echo "options of $who starting with $prefix removed"""".stripMargin,
      onlyIf =
        s"""OUT=$$(cephadm shell -- ceph config dump 2>/dev/null) || exit 0
           |[ -n "$$(echo "$$OUT" | tr -d '\\r' | awk '$$1 == "$who" {for (i = 2; i <= NF; i++) if ($$i ~ /^$prefix/) { print $$i; break }}')" ]""".stripMargin,
      timeout = timeout
    )

  private def cephAddress(address: String): Unit =
    require(
      address.nonEmpty && address.forall(c =>
        c.isDigit || ".:".contains(c) || c.isLower
      ),
      s"not an address: '$address'"
    )

  /** A host known to the Ceph orchestrator (`ceph orch host add`), as a
    * description, for a node with `cephadm` that is already in the cluster. It
    * is `unchanged` while `ceph orch host ls` lists a host whose short name is
    * `hostName` and whose address is `address`; otherwise the host is added
    * (adding a host again with a new address changes its address). The host
    * needs the cluster's key in root's authorized_keys first. A cluster that
    * cannot be queried counts as "not done", so the step fails with Ceph's
    * message.
    */
  def cephHost(
      label: String,
      hostName: String,
      address: String,
      timeout: Int = 180
  ): ApplyResource =
    cephName("a host name", hostName)
    cephAddress(address)
    command(
      label,
      s"""set -e
         |cephadm shell -- ceph orch host add $hostName $address
         |echo "host $hostName ($address) added"""".stripMargin,
      unless =
        s"""OUT=$$(cephadm shell -- ceph orch host ls --format json 2>/dev/null) || exit 1
           |echo "$$OUT" | python3 -c "import sys, json
           |for h in json.load(sys.stdin):
           |    if h.get('hostname', '').split('.')[0] == '$hostName' and h.get('addr') == '$address':
           |        sys.exit(0)
           |sys.exit(1)"""".stripMargin,
      timeout = timeout
    )

  /** The hosts a cephadm service of a type with no id (`mon`, `mgr`) runs on
    * (`ceph orch apply <type> --placement=a,b,c`), as a description. It is
    * `unchanged` while `ceph orch ls` shows that service placed on exactly
    * these hosts, with no count; otherwise the placement is applied (cephadm
    * itself starts and stops the daemons). The hosts must be known to the
    * orchestrator first (`cephHost`).
    */
  def cephPlacement(
      label: String,
      serviceType: String,
      hosts: List[String],
      timeout: Int = 300
  ): ApplyResource =
    cephName("a service type", serviceType)
    require(hosts.nonEmpty, "cephPlacement needs at least one host")
    hosts.foreach(cephName("a host name", _))
    val list = hosts.map(h => s"'$h'").mkString(", ")
    val csv = hosts.mkString(",")
    command(
      label,
      s"""set -e
         |cephadm shell -- ceph orch apply $serviceType --placement='$csv'
         |echo "$serviceType placed on $csv"""".stripMargin,
      unless =
        s"""OUT=$$(cephadm shell -- ceph orch ls --service-type $serviceType --format json 2>/dev/null) || exit 1
           |echo "$$OUT" | python3 -c "import sys, json
           |want = sorted([$list])
           |for s in json.load(sys.stdin):
           |    if s.get('service_type') == '$serviceType':
           |        p = s.get('placement') or {}
           |        got = sorted(h if isinstance(h, str) else h.get('hostname', '') for h in p.get('hosts', []))
           |        sys.exit(0 if got == want and not p.get('count') else 1)
           |sys.exit(1)"""".stripMargin,
      timeout = timeout
    )

  /** A libvirt secret (`virsh secret-define` and `secret-set-value`), as a
    * description, for a node with libvirtd running, such as the secret that
    * holds a cephx key for the Ceph volumes (`usageType` `ceph`, a name for
    * `usageName`). It is `unchanged` while `virsh secret-get-value` returns
    * `value`; otherwise the secret is defined (not ephemeral, not private) and
    * given the value, a base64 text. The usage and the uuid of a secret that
    * already exists are not looked at, only its value. The value is in the
    * command line, so it is visible in the process list while the step runs.
    */
  def libvirtSecret(
      label: String,
      uuid: String,
      usageType: String,
      usageName: String,
      value: Secret,
      timeout: Int = 60
  ): ApplyResource =
    require(
      uuid.length == 36 && uuid.forall(c =>
        c == '-' || (c.isDigit || ('a' to 'f').contains(c))
      ),
      s"not a lower-case uuid: '$uuid'"
    )
    require(
      Set("ceph", "volume", "iscsi", "tls", "vtpm").contains(usageType),
      s"not a libvirt secret usage type: '$usageType'"
    )
    require(
      usageName.nonEmpty && usageName.forall(c =>
        c.isLetterOrDigit || " ._-".contains(c)
      ),
      s"the usage name must be letters, digits, spaces and . _ - , not '$usageName'"
    )
    val v = value.reveal
    require(
      v.nonEmpty && v.forall(c => c.isLetterOrDigit || "+/=".contains(c)),
      "the value of a libvirt secret must be base64 text"
    )
    command(
      label,
      s"""set -e
         |XML=$$(mktemp)
         |trap 'rm -f "$$XML"' EXIT
         |cat > "$$XML" <<'XML_END'
         |<secret ephemeral='no' private='no'>
         |  <uuid>$uuid</uuid>
         |  <usage type='$usageType'><name>$usageName</name></usage>
         |</secret>
         |XML_END
         |virsh -c qemu:///system secret-define --file "$$XML"
         |virsh -c qemu:///system secret-set-value --secret $uuid --base64 '$v'
         |echo "libvirt secret $uuid set"""".stripMargin,
      unless =
        s"""virsh -c qemu:///system secret-get-value $uuid 2>/dev/null | grep -qx '$v'""",
      timeout = timeout
    )

  /** Libvirt's autostart (start the VM when the hypervisor boots) for the named
    * domains, or for every domain defined on the node when `vms` is empty.
    * Running state is not changed. A name that is not defined on the node fails
    * the step. Unchanged when every domain already has the asked setting.
    *
    * @param vms
    *   libvirt domain names (letters, digits, `.`, `_`, `-`)
    * @param enabled
    *   true to turn autostart on, false to turn it off
    */
  def libvirtAutostart(
      label: String,
      vms: List[String],
      enabled: Boolean,
      timeout: Int = 120
  ): ApplyResource =
    require(
      vms.forall(_.matches("[A-Za-z0-9._-]+")),
      s"unusual characters in the VM names: ${vms.mkString(" ")}"
    )
    val want = if enabled then "enable" else "disable"
    val word = if enabled then "on" else "off"
    val head =
      s"""V="virsh -c qemu:///system"
         |names="${vms.distinct.mkString(" ")}"
         |if [ -z "$$names" ]; then names=$$($$V list --all --name 2>/dev/null | tr -s '\n ' ' '); fi
         |names=$$(echo $$names)
         |want=$want""".stripMargin
    command(
      label,
      s"""$head
         |if [ -z "$$names" ]; then echo "no VMs defined on this hypervisor"; exit 0; fi
         |failed=""
         |for d in $$names; do
         |  cur=$$($$V dominfo "$$d" 2>/dev/null | awk '/^Autostart:/ {print $$2}')
         |  if [ -z "$$cur" ]; then echo "$$d is not defined on this hypervisor" >&2; failed="$$failed $$d"; continue; fi
         |  if [ "$$cur" = "$$want" ]; then echo "$$d: autostart is already $word"; continue; fi
         |  if [ "$$want" = "enable" ]; then out=$$($$V autostart "$$d" 2>&1); else out=$$($$V autostart --disable "$$d" 2>&1); fi
         |  if [ $$? -eq 0 ]; then echo "$$d: autostart turned $word"; else echo "$$d: $$out" >&2; failed="$$failed $$d"; fi
         |done
         |if [ -n "$$failed" ]; then echo "failed:$$failed" >&2; exit 1; fi
         |""".stripMargin,
      unless = s"""$head
         |for d in $$names; do
         |  [ "$$($$V dominfo "$$d" 2>/dev/null | awk '/^Autostart:/ {print $$2}')" = "$$want" ] || exit 1
         |done
         |exit 0""".stripMargin,
      timeout = timeout
    )

  private def cephSpecSha(spec: String): String =
    MessageDigest
      .getInstance("SHA-256")
      .digest(spec.getBytes(StandardCharsets.UTF_8))
      .map(b => f"${b & 0xff}%02x")
      .mkString

  /** The state file of a cephadm service made by `cephOrchService` (the hash of
    * the spec last applied).
    */
  def cephOrchStatePath(
      serviceType: String,
      serviceId: String,
      stateDir: String = "/var/lib/orphera"
  ): String =
    s"$stateDir/ceph-orch-$serviceType.$serviceId.sha"

  /** A cephadm service from a spec file (`ceph orch apply -i`), as a
    * description. It is `unchanged` while the hash of the spec last applied
    * (kept in `cephOrchStatePath`) is the spec given and `ceph orch ls` lists
    * the service; otherwise the spec is applied (cephadm itself redeploys the
    * daemons whose spec changed). `@@HOST@@` in the spec stands for the
    * hostname of the orchestrator host that has the address `hostIp` or the
    * short name `hostName`; a run with no such host fails with a message. The
    * spec must not contain a line `SPEC_END`.
    */
  def cephOrchService(
      label: String,
      serviceType: String,
      serviceId: String,
      spec: String,
      hostIp: String,
      hostName: String,
      stateDir: String = "/var/lib/orphera",
      timeout: Int = 300
  ): ApplyResource =
    cephName("a service type", serviceType)
    cephName("a service id", serviceId)
    cephName("a host name", hostName)
    require(
      hostIp.nonEmpty && hostIp.forall(c =>
        c.isDigit || ".:".contains(c) || c.isLower
      ),
      s"not an address: '$hostIp'"
    )
    require(
      !spec.linesIterator.exists(_.trim == "SPEC_END"),
      "the spec must not contain a line SPEC_END"
    )
    require(!spec.contains("$"), "the spec must not contain $")
    require(
      stateDir.startsWith("/") && !stateDir.exists(c =>
        c.isWhitespace || "'\"$`\\".contains(c)
      ),
      s"not a directory: '$stateDir'"
    )
    require(
      !spec.linesIterator.exists(_.trim.startsWith("|")),
      "a line of the spec must not start with |"
    )
    val state = cephOrchStatePath(serviceType, serviceId, stateDir)
    val sha = cephSpecSha(spec)
    val file = s"orphera-$serviceType-$serviceId.yaml"
    val listed =
      s"""cephadm shell -- ceph orch ls --service-type $serviceType 2>/dev/null | tr -d '\\r' | grep -q '^$serviceType.$serviceId '"""
    command(
      label,
      s"""set -e
         |HOST=$$(cephadm shell -- ceph orch host ls --format json 2>/dev/null | python3 -c "import sys, json
         |for h in json.load(sys.stdin):
         |    if h.get('addr') == '$hostIp' or h.get('hostname', '').split('.')[0] == '$hostName':
         |        print(h['hostname'])
         |        break")
         |if [ -z "$$HOST" ]; then
         |  echo "no Ceph orchestrator host with address $hostIp or name $hostName (ceph orch host ls)" >&2
         |  exit 1
         |fi
         |umask 077
         |SPECFILE=/tmp/$file
         |trap 'rm -f "$$SPECFILE"' EXIT
         |cat <<'SPEC_END' | sed "s/@@HOST@@/$$HOST/g" > "$$SPECFILE"
         |$spec
         |SPEC_END
         |# `ceph orch apply -i` can refuse a spec and still exit 0 (Ceph 20: "ServiceSpec: __init__() got an
         |# unexpected keyword argument ..."), so the service must be listed afterwards.
         |if ! OUT=$$(cephadm shell --mount "$$SPECFILE" -- ceph orch apply -i /mnt/$file 2>&1); then
         |  echo "$$OUT" >&2
         |  exit 1
         |fi
         |echo "$$OUT"
         |if ! $listed; then
         |  echo "cephadm did not take the spec of $serviceType.$serviceId (it is not in ceph orch ls); it said:" >&2
         |  echo "$$OUT" >&2
         |  exit 1
         |fi
         |mkdir -p $stateDir
         |echo "$sha" > $state
         |echo "$serviceType.$serviceId applied"""".stripMargin,
      unless = s"""[ -f $state ] && [ "$$(cat $state)" = "$sha" ] && $listed""",
      timeout = timeout
    )

  /** The cephadm service gone (its daemons stop) and its state file removed, as
    * a description. Nothing happens while the service is not listed and the
    * state file is not there.
    */
  def absentCephOrchService(
      label: String,
      serviceType: String,
      serviceId: String,
      stateDir: String = "/var/lib/orphera",
      timeout: Int = 300
  ): ApplyResource =
    cephName("a service type", serviceType)
    cephName("a service id", serviceId)
    val state = cephOrchStatePath(serviceType, serviceId, stateDir)
    val listed =
      s"""cephadm shell -- ceph orch ls --service-type $serviceType 2>/dev/null | tr -d '\\r' | grep -q '^$serviceType.$serviceId '"""
    command(
      label,
      s"""set -e
         |if $listed; then
         |  cephadm shell -- ceph orch rm $serviceType.$serviceId
         |fi
         |rm -f $state
         |echo "$serviceType.$serviceId removed"""".stripMargin,
      onlyIf = s"""$listed && exit 0
                  |[ -e $state ]""".stripMargin,
      timeout = timeout
    )

  /** A network interface with no address, as a description: plain layer 2, for
    * a NIC that becomes a port of an Open vSwitch bridge (Neutron's provider
    * network). A node provisioned by cloud-init has netplan give the NIC an
    * address, a route and a routing-policy rule. The step stops cloud-init
    * regenerating the network config (`cloudInitFile`), strips the address,
    * routes, routing policy, nameservers and DHCP from the NIC's entry in
    * `netplanFile` (the name and MAC match are kept), applies netplan, and
    * clears what is left in the kernel (the address, the priority-100 rule and
    * routing table 2). Other interfaces are not touched. It is wanted until
    * cloud-init is told to leave the network alone, netplan has nothing left to
    * strip and the kernel has no IPv4 address on the NIC. Needs PyYAML, which
    * cloud-init depends on.
    */
  def addresslessNic(
      label: String,
      nic: String,
      netplanFile: String = "/etc/netplan/50-cloud-init.yaml",
      cloudInitFile: String =
        "/etc/cloud/cloud.cfg.d/99-orphera-disable-network-config.cfg",
      timeout: Int = 120
  ): ApplyResource =
    require(
      nic.nonEmpty && nic.forall(c => c.isLetterOrDigit || "_-.".contains(c)),
      s"an interface name must be letters, digits and _ - . , not '$nic'"
    )
    def plain(what: String, path: String): Unit =
      require(
        path.startsWith("/") && !path.endsWith("/") && path.forall(c =>
          c.isLetterOrDigit || "/._-".contains(c)
        ),
        s"$what must be an absolute file path of letters, digits and / . _ - : '$path'"
      )
    plain("netplanFile", netplanFile)
    plain("cloudInitFile", cloudInitFile)
    val strip =
      s"""import sys, yaml
         |path = '$netplanFile'
         |nic = '$nic'
         |check = len(sys.argv) > 1 and sys.argv[1] == 'check'
         |try:
         |    doc = yaml.safe_load(open(path))
         |except FileNotFoundError:
         |    print('no %s - nothing to strip' % path); sys.exit(0)
         |changed = False
         |for name, cfg in (doc.get('network', {}).get('ethernets', {}) or {}).items():
         |    if name == nic or cfg.get('set-name') == nic:
         |        for key in ('addresses', 'routes', 'routing-policy', 'nameservers', 'gateway4', 'gateway6'):
         |            if key in cfg:
         |                if not check:
         |                    del cfg[key]
         |                changed = True
         |        if cfg.get('dhcp4') is not False or cfg.get('dhcp6') is not False or cfg.get('link-local') != []:
         |            if not check:
         |                cfg['dhcp4'] = False
         |                cfg['dhcp6'] = False
         |                cfg['link-local'] = []
         |            changed = True
         |if check:
         |    sys.exit(1 if changed else 0)
         |if changed:
         |    yaml.safe_dump(doc, open(path, 'w'), default_flow_style=False)
         |    print('removed the address and policy routing of %s from %s' % (nic, path))
         |else:
         |    print('%s already has no address in %s' % (nic, path))""".stripMargin
    val cloudInit = Apply.quote(cloudInitFile)
    val netplan = Apply.quote(netplanFile)
    command(
      label,
      s"""set -e
         |mkdir -p "$$(dirname $cloudInit)"
         |printf 'network: {config: disabled}\\n' > $cloudInit
         |python3 - <<'PY'
         |$strip
         |PY
         |chmod 600 $netplan
         |netplan apply
         |ip addr flush dev $nic || true
         |while ip rule del priority 100 2>/dev/null; do :; done
         |ip route flush table 2 2>/dev/null || true
         |ip -4 -br addr show $nic
         |echo "$nic is an address-less layer-2 port"""".stripMargin,
      unless =
        s"""[ -f $cloudInit ] && python3 - check <<'PY' && ! ip -4 -o addr show dev $nic | grep -q inet
           |$strip
           |PY""".stripMargin,
      timeout = timeout
    )

  private def ovsName(what: String, text: String): Unit =
    require(
      text.nonEmpty && text.length <= 15 && text.forall(c =>
        c.isLetterOrDigit || "_-.".contains(c)
      ),
      s"$what must be 1 to 15 letters, digits and _ - . , not '$text'"
    )

  /** An Open vSwitch bridge with the given physical (or other) ports, up.
    * Nothing happens while the bridge exists, has every port and its link is
    * up; a missing bridge or port is added, and a port the bridge already has
    * is left alone. Needs Open vSwitch on the node (declare the
    * `openvswitch-switch` package and service before it).
    */
  def ovsBridge(
      label: String,
      bridge: String,
      ports: List[String] = Nil,
      timeout: Int = 60
  ): ApplyResource =
    ovsName("the bridge", bridge)
    ports.foreach(ovsName("a port", _))
    val portCommands =
      ports.map(p => s"ovs-vsctl --may-exist add-port $bridge $p")
    val portChecks =
      ports.map(p => s"ovs-vsctl list-ports $bridge | grep -qx $p")
    val portText = if ports.isEmpty then "no ports" else ports.mkString(" ")
    command(
      label,
      (List(
        "set -e",
        s"ovs-vsctl --may-exist add-br $bridge"
      ) ++ portCommands ++
        List(
          s"ip link set $bridge up",
          s"""echo "$bridge has $portText""""
        )).mkString("\n"),
      unless = (List(s"ovs-vsctl br-exists $bridge") ++ portChecks ++
        List(s"""ip -o link show $bridge | grep -q '<[^>]*UP'"""))
        .mkString(" && "),
      timeout = timeout
    )

  /** Open vSwitch's database manager set to `target` (such as
    * `ptcp:6640:127.0.0.1`, which lets a container reach ovsdb over loopback
    * TCP). Nothing happens while it already is that.
    */
  def ovsManager(
      label: String,
      target: String,
      timeout: Int = 60
  ): ApplyResource =
    require(
      target.nonEmpty && target.forall(c =>
        c.isLetterOrDigit || ":._-".contains(c)
      ),
      s"the manager target must be letters, digits and : . _ - , not '$target'"
    )
    command(
      label,
      s"""set -e
         |ovs-vsctl set-manager $target
         |echo "the Open vSwitch manager is $target"""".stripMargin,
      unless = s"ovs-vsctl get-manager | grep -qx '$target'",
      timeout = timeout
    )

  /** The Open vSwitch bridges gone, with their ports. Nothing happens while
    * none of them exists, or while Open vSwitch is not installed.
    */
  def absentOvsBridge(
      label: String,
      bridges: List[String],
      timeout: Int = 60
  ): ApplyResource =
    require(bridges.nonEmpty, "absentOvsBridge needs a bridge")
    bridges.foreach(ovsName("a bridge", _))
    val bridgeText = bridges.mkString(" ")
    command(
      label,
      (List("set -e") ++ bridges.map(b => s"ovs-vsctl --if-exists del-br $b") ++
        List(s"""echo "$bridgeText removed"""")).mkString("\n"),
      onlyIf = "command -v ovs-vsctl >/dev/null 2>&1 && { " +
        bridges.map(b => s"ovs-vsctl br-exists $b").mkString(" || ") + "; }",
      timeout = timeout
    )

  /** One port gone from a bridge. Nothing happens while the bridge does not
    * have it, or while Open vSwitch is not installed.
    */
  def absentOvsPort(
      label: String,
      bridge: String,
      port: String,
      timeout: Int = 60
  ): ApplyResource =
    ovsName("the bridge", bridge)
    ovsName("the port", port)
    command(
      label,
      s"""set -e
         |ovs-vsctl --if-exists del-port $bridge $port
         |echo "$port removed from $bridge"""".stripMargin,
      onlyIf =
        s"command -v ovs-vsctl >/dev/null 2>&1 && ovs-vsctl list-ports $bridge 2>/dev/null | grep -qx $port",
      timeout = timeout
    )

  private def sqlName(what: String, text: String): Unit =
    require(
      text.nonEmpty && text.forall(c => c.isLetterOrDigit || c == '_'),
      s"$what must be letters, digits and underscores, not '$text'"
    )

  /** Databases and the user who own them on a MariaDB server, as a description,
    * for a node where the `mariadb` client logs in as root (the unix socket, as
    * on a Galera node). The user (`'user'@'%'`, since a proxy hides the
    * client's address) gets all privileges on each database and the given
    * password, so a rotated password is applied by running it again. It is
    * `unchanged` while a real login as the user through `via` (the address
    * clients use, such as the VIP) reaches every database with that password.
    * `charset` and `collation` apply to databases the run creates. The agent
    * runs `mariadb` itself (`ApplyDatabase`, policy operation
    * `apply-database`); an agent without it gets the same statements as a
    * script.
    */
  def sqlDatabase(
      label: String,
      databases: List[String],
      user: String,
      password: Secret,
      via: String,
      charset: String = "",
      collation: String = ""
  ): ApplyResource =
    require(databases.nonEmpty, "sqlDatabase needs at least one database")
    databases.foreach(sqlName("a database name", _))
    sqlName("a user name", user)
    require(
      via.nonEmpty && via.forall(c =>
        c.isLetterOrDigit || c == '.' || c == '-'
      ),
      s"sqlDatabase: not an address: '$via'"
    )
    List(charset, collation).foreach(w =>
      require(
        w.forall(c => c.isLetterOrDigit || c == '_'),
        s"sqlDatabase: not a character set or collation: '$w'"
      )
    )
    SqlDatabase(
      label,
      databases,
      user,
      password,
      via,
      charset,
      collation,
      present = true
    )

  private val sqlPrivileges = Set(
    "USAGE",
    "SELECT",
    "PROCESS",
    "REPLICATION CLIENT",
    "REPLICATION SLAVE",
    "SHOW DATABASES",
    "SHOW VIEW"
  )

  /** A MariaDB user on its own, as a description: it exists for each of `hosts`
    * (`%`, a name or an address) with `password` and the server-wide
    * `privileges` (USAGE, SELECT, PROCESS, REPLICATION CLIENT, REPLICATION
    * SLAVE, SHOW DATABASES, SHOW VIEW), for a monitoring or health-check
    * account. It is `unchanged` while a login check as root finds each host
    * with that password and those grants. The agent runs `mariadb` itself
    * (`ApplyDatabase`, policy operation `apply-database`); an agent that does
    * not know the action gets the same statements as a script.
    */
  def sqlUser(
      label: String,
      user: String,
      password: Secret,
      hosts: List[String],
      privileges: List[String]
  ): ApplyResource =
    sqlName("a user name", user)
    require(hosts.nonEmpty, "sqlUser needs at least one host")
    hosts.foreach(h =>
      require(
        h == "%" || (h.nonEmpty && h.head.isLetterOrDigit && h.forall(c =>
          c.isLetterOrDigit || c == '.' || c == '_' || c == '%' || c == '-'
        )),
        s"sqlUser: not a host: '$h'"
      )
    )
    require(privileges.nonEmpty, "sqlUser needs at least one privilege")
    privileges.foreach(p =>
      require(sqlPrivileges.contains(p), s"sqlUser: not a privilege: '$p'")
    )
    SqlDatabase(
      label,
      Nil,
      user,
      password,
      "",
      "",
      "",
      present = true,
      hosts = hosts,
      privileges = privileges
    )

  /** The same databases and user gone, as a description: dropped when either
    * exists. When MariaDB cannot be queried the resource is reported as one
    * that could not be read (with an agent, the agent's own message), so a
    * database that is down is not "nothing to remove".
    */
  def absentSqlDatabase(
      label: String,
      databases: List[String],
      user: String
  ): ApplyResource =
    require(databases.nonEmpty, "absentSqlDatabase needs at least one database")
    databases.foreach(sqlName("a database name", _))
    sqlName("a user name", user)
    SqlDatabase(
      label,
      databases,
      user,
      Secret(""),
      "",
      "",
      "",
      present = false
    )

  /** Services gone from the node, as a description. Each pair is a systemd unit
    * (its name without `.service`) and the container it runs; an empty
    * container name means a unit that runs none. The unit is stopped and
    * disabled (nothing happens when it does not exist), its file under
    * /etc/systemd/system is removed, and the container is removed with
    * `podman rm -f` when podman has it. `extraContainers` are containers with
    * no unit of their own (a bootstrap container, say), removed the same way,
    * one name at a time. systemd reloads its units once, when a file went (not
    * at all when only containers are given). The resources are returned in the
    * order they run, and what must follow the removal is made `.after` all of
    * them.
    */
  def absentContainerUnits(
      units: List[(String, String)],
      extraContainers: List[String] = Nil
  ): List[ApplyResource] =
    require(
      units.nonEmpty || extraContainers.nonEmpty,
      "absentContainerUnits needs at least one unit or container"
    )
    require(
      units.forall((u, c) =>
        u.nonEmpty && !u.exists(ch => ch.isWhitespace || ch == '/') &&
          !c.exists(_.isWhitespace)
      ) && extraContainers.forall(c =>
        c.nonEmpty && !c.exists(_.isWhitespace)
      ) &&
        (units.map(_._2) ++ extraContainers).forall(c =>
          c.isEmpty || c.matches("[A-Za-z0-9][A-Za-z0-9_.-]*")
        ),
      s"absentContainerUnits: a unit or container name with a space or a slash in $units $extraContainers"
    )
    def removal(container: String): ApplyResource =
      ContainerAbsent(s"remove the $container container", container)
    val reload =
      SystemdReload("reload systemd after the unit files were removed")
    val each = units.flatMap { (unit, container) =>
      val stopped = service(unit, Some(false), Some(false))
      val file = absentFile(s"/etc/systemd/system/$unit.service")
        .after(stopped)
        .notifies(reload)
      if container.isEmpty then List(stopped, file)
      else List(stopped, file, removal(container).after(stopped))
    }
    val extra = extraContainers.map(removal)
    // No unit file goes without units, so nothing would notify the reload.
    if units.isEmpty then extra else (each ++ extra) :+ reload

  /** Removes a container image from the node, as a description: `podman rmi -f`
    * runs only when podman is installed and has the image, so a node without
    * podman, or without the image, is left as it is and nothing changes. Any
    * container still using the image is removed with it (`-f`), so order the
    * container's own removal first.
    */
  def absentContainerImage(label: String, image: String): ApplyResource =
    require(
      image.matches("[A-Za-z0-9][A-Za-z0-9._/:@+-]*"),
      s"absentContainerImage: not an image reference: '$image'"
    )
    ContainerImages(label, List(image), "", present = false, timeout = 120)

  /** Has the container images on the node, as a description: every reference in
    * `images` is pulled with `podman pull` (three tries, with a pause, through
    * `kolla.Pull`) unless the node already has it, so a run with all of them
    * present changes nothing. `hint` says where to look if a reference is
    * wrong, and appears in the message of a failed pull. The images the node
    * already has are left as they are.
    */
  def pullImages(
      label: String,
      images: List[String],
      hint: String = "",
      timeout: Int = 1800
  ): ApplyResource =
    require(images.nonEmpty, "pullImages needs at least one image")
    require(
      images.forall(_.matches("[A-Za-z0-9][A-Za-z0-9._/:@+-]*")),
      s"pullImages: not an image reference in $images"
    )
    ContainerImages(label, images, hint, present = true, timeout = timeout)

  /** Fills a pull-through registry cache that runs on this node, as a
    * description: each repository in `repositories` (for example
    * `openstack.kolla/keystone`) is pulled at `tag` through `localhost:<port>`,
    * so the registry fetches it from upstream and keeps the layers, and the
    * node's own copy is then removed. It runs only when the registry's catalog
    * does not list every repository, so a run with the cache warm changes
    * nothing. The registry must already answer on the port.
    */
  def warmImageCache(
      label: String,
      port: Int,
      repositories: List[String],
      tag: String,
      hint: String = "",
      timeout: Int = 3600
  ): ApplyResource =
    require(
      repositories.nonEmpty,
      "warmImageCache needs at least one repository"
    )
    require(port > 0 && port < 65536, s"warmImageCache: bad port $port")
    require(
      repositories.forall(_.matches("[A-Za-z0-9._/-]+")),
      s"warmImageCache: a repository name with other characters than letters, digits and . _ / - in $repositories"
    )
    require(
      tag.matches("[A-Za-z0-9._-]+"),
      s"warmImageCache: a tag with other characters than letters, digits and . _ - in '$tag'"
    )
    val repos = repositories.mkString(" ")
    val where = if hint.isEmpty then "the image names in the manifest" else hint
    val warm =
      s"""C=$$(curl -s http://localhost:$port/v2/_catalog)
         |for repo in $repos; do printf '%s' "$$C" | grep -q "$$repo" || exit 1; done""".stripMargin
    val run =
      s"""set -e
         |${kolla.Pull.shellFunction(where)}
         |for repo in $repos; do
         |  pull_retry --tls-verify=false localhost:$port/$$repo:$tag
         |  podman rmi -f localhost:$port/$$repo:$tag
         |  echo "cached $$repo:$tag"
         |done""".stripMargin
    command(label, run, unless = warm, timeout = timeout)

  /** Waits until an HTTP(S) endpoint answers, as a description: the URL, the
    * status codes that count as an answer, the CA that signs it, and text the
    * body must hold. It changes nothing: when the endpoint already answers it
    * reports `unchanged`, otherwise it waits (every `interval` seconds, for up
    * to `timeout`) and fails with a message that names the URL and carries
    * `hint` (where to look). `resolve` is curl's `host:port:address`, to reach
    * a name on the certificate at an address of this node whatever DNS says.
    * The check runs on the node, with curl.
    */
  def waitForHttp(
      label: String,
      url: String,
      status: List[Int] = List(200),
      ca: String = "",
      contains: String = "",
      resolve: String = "",
      timeout: Int = 120,
      interval: Int = 5,
      hint: String = "",
      alsoUrls: List[String] = Nil,
      consecutive: Int = 1
  ): ApplyResource =
    require(
      consecutive >= 1,
      s"waitForHttp needs consecutive >= 1, not $consecutive"
    )
    require(
      status.nonEmpty && status.forall(c => c >= 100 && c <= 599),
      s"waitForHttp needs status codes between 100 and 599, not $status"
    )
    require(
      interval > 0 && timeout >= interval,
      s"waitForHttp needs 0 < interval <= timeout, not $interval and $timeout"
    )
    val caOption =
      (if ca.isEmpty then "" else s"--cacert ${Apply.quote(ca)} ") +
        (if resolve.isEmpty then ""
         else s"--resolve ${Apply.quote(resolve)} ")
    val body =
      if contains.isEmpty then ""
      else s"""printf '%s' "$$OUT" | grep -qF -- ${Apply.quote(contains)} && """
    val codes = status.mkString("|")
    def probe(u: String): String =
      s"""OUT=$$(curl -s --max-time 10 ${caOption}-w '\\n%{http_code}' ${Apply
          .quote(
            u
          )}); CODE=$$(printf '%s' "$$OUT" | tail -n 1); ${body}case "$$CODE" in $codes) true;; *) false;; esac"""
    require(
      contains.forall(c => c >= ' ' && c <= '~'),
      s"waitForHttp needs printable ASCII for the text of the body, not '$contains'"
    )
    val urls = url :: alsoUrls
    val check =
      if alsoUrls.isEmpty then probe(url)
      else urls.map(u => s"{ ${probe(u)}; }").mkString(" || ")
    val what =
      if alsoUrls.isEmpty then url else urls.mkString(" or ")
    val args = List(
      "also" -> alsoUrls.mkString("\n"),
      "status" -> status.mkString(","),
      "ca" -> ca,
      "resolve" -> resolve,
      "contains" -> contains
    ).filter(_._2.nonEmpty).toMap
    waiting(
      label,
      check,
      what,
      timeout,
      interval,
      hint,
      consecutive,
      "http_answer",
      url,
      args
    )

  /** Waits until RabbitMQ in a container reports that it is running, as a
    * description: `podman exec <container> rabbitmq-diagnostics -q
    * check_running` is tried every `interval` seconds, for up to `timeout`, and
    * the step fails with `hint` (where to look) when it never passes. It
    * changes nothing; when RabbitMQ already runs it reports `unchanged`.
    */
  def waitForRabbitmq(
      label: String,
      container: String,
      timeout: Int = 90,
      interval: Int = 3,
      hint: String = ""
  ): ApplyResource =
    require(
      container.matches("[A-Za-z0-9_.-]+"),
      s"waitForRabbitmq needs a plain container name, not '$container'"
    )
    require(
      interval > 0 && timeout >= interval,
      s"waitForRabbitmq needs 0 < interval <= timeout, not $interval and $timeout"
    )
    val check =
      s"podman exec $container rabbitmq-diagnostics -q check_running >/dev/null 2>&1"
    waitingCommand(
      label,
      check,
      s"RabbitMQ in $container",
      timeout,
      interval,
      hint
    )

  /** Waits until a TCP port accepts a connection, as a description (see
    * `waitForHttp`).
    */
  def waitForPort(
      label: String,
      host: String,
      port: Int,
      timeout: Int = 120,
      interval: Int = 5,
      hint: String = ""
  ): ApplyResource =
    require(
      host.nonEmpty && host.forall(c =>
        c.isLetterOrDigit || ".-_:".contains(c)
      ),
      s"waitForPort needs a plain host name or address, not '$host'"
    )
    require(port >= 1 && port <= 65535, s"waitForPort needs a port, not $port")
    require(
      interval > 0 && timeout >= interval,
      s"waitForPort needs 0 < interval <= timeout, not $interval and $timeout"
    )
    val probe = s"exec 3<>/dev/tcp/$host/$port"
    val check = s"timeout 3 bash -c ${Apply.quote(probe)} >/dev/null 2>&1"
    val where = if host.contains(":") then s"[$host]:$port" else s"$host:$port"
    waiting(
      label,
      check,
      s"$host:$port",
      timeout,
      interval,
      hint,
      1,
      "tcp_port",
      where,
      Map.empty
    )

  private def waiting(
      label: String,
      check: String,
      what: String,
      timeout: Int,
      interval: Int,
      hint: String,
      consecutive: Int,
      kind: String,
      target: String,
      args: Map[String, String]
  ): ApplyResource =
    ApplyResource.WaitFor(
      label,
      what,
      kind,
      target,
      args,
      timeout,
      interval,
      hint,
      consecutive,
      waitingCommand(label, check, what, timeout, interval, hint, consecutive)
    )

  /** The shell loop of a wait: what an agent without ObserveNode runs. */
  private def waitingCommand(
      label: String,
      check: String,
      what: String,
      timeout: Int,
      interval: Int,
      hint: String,
      consecutive: Int = 1
  ): ApplyResource.Command =
    val tries = (timeout + interval - 1) / interval
    val failure =
      s"$label: no answer from $what after $timeout s" +
        (if hint.isEmpty then "" else s" - $hint")
    // With `consecutive` above one, the endpoint must answer that many times in a row (a service that answers
    // while it starts or stops is not yet up).
    val run =
      if consecutive == 1 then s"""for i in $$(seq 1 $tries); do
         |  { $check; } && exit 0
         |  sleep $interval
         |done
         |echo ${Apply.quote(failure)} >&2
         |exit 1""".stripMargin
      else s"""OK=0
         |for i in $$(seq 1 $tries); do
         |  if { $check; }; then OK=$$((OK + 1)); else OK=0; fi
         |  [ "$$OK" -ge $consecutive ] && exit 0
         |  sleep $interval
         |done
         |echo ${Apply.quote(failure)} >&2
         |exit 1""".stripMargin
    // Each try may take its 10 s of curl or 3 s of connect on top of the pause.
    ApplyResource.Command(
      label,
      run,
      onlyIf = "",
      unless = check,
      creates = "",
      onChangeOnly = false,
      timeout = tries * (interval + 10) + 30
    )

  /** A question about the node, for resources that apply on some nodes only:
    * give one of `onlyIf` (a shell test that exits 0 when the resources apply),
    * `unless` (exits non-zero when they apply) or `creates` (a path that does
    * not exist). Resources made `after` the gate are skipped on a node where
    * the answer is no, and applied where it is yes. The gate itself changes
    * nothing.
    */
  def gate(
      label: String,
      onlyIf: String = "",
      unless: String = "",
      creates: String = ""
  ): ApplyResource =
    Command(
      label,
      run = "",
      onlyIf = onlyIf,
      unless = unless,
      creates = creates,
      gate = true
    )

/** A checked description: its resources and the order to apply them in. */
final case class ApplyPlan private (
    name: String,
    resources: Vector[ApplyResource],
    order: Vector[Int],
    // index -> the indices it comes after (by `after`)
    needs: Map[Int, Set[Int]],
    // index -> the indices that notify it
    notifiers: Map[Int, Set[Int]]
):
  def index(id: String): Option[Int] = resources.indexWhere(_.id == id) match
    case -1 => None
    case i  => Some(i)

object ApplyPlan:

  /** For a manifest: the plan, or an exception naming every problem when the
    * manifest is loaded, so a mistake in a description is reported before any
    * node is touched.
    */
  def orFail(name: String, resources: List[ApplyResource]): ApplyPlan =
    apply(name, resources) match
      case Right(plan) => plan
      case Left(ps)    =>
        sys.error(s"description '$name': ${ps.mkString("; ")}")

  /** Checks a description and works out its order, or lists every problem: a
    * name used twice, a relative path, a bad mode, a command with no guard and
    * not `onChangeOnly`, a reference to a resource that is not described, a
    * notification of something that is not an `onChangeOnly` command, a cycle.
    */
  def apply(
      name: String,
      resources: List[ApplyResource]
  ): Either[List[String], ApplyPlan] =
    val rs = resources.toVector
    val ids = rs.map(_.id)
    val byId = ids.zipWithIndex.toMap
    val problems = List.newBuilder[String]

    ids
      .groupBy(identity)
      .collect { case (id, xs) if xs.size > 1 => id }
      .toList
      .sorted
      .foreach(id =>
        problems += s"$id is described ${ids.count(_ == id)} times"
      )
    def checkPath(id: String, path: String): Unit =
      if !path.startsWith("/") then
        problems += s"$id: the path must be absolute"
    def checkMode(id: String, mode: String): Unit =
      if mode.nonEmpty && !mode.matches("[0-7]{3,4}") then
        problems += s"$id: mode '$mode' is not an octal mode such as \"0644\""
    rs.foreach {
      case c: ApplyResource.Command if c.capture.exists(_.problem.isDefined) =>
        problems += s"${c.id}: secrets: ${c.capture.flatMap(_.problem).getOrElse("")}"
      case f: ApplyResource.File =>
        checkPath(f.id, f.path); checkMode(f.id, f.mode)
      case d: ApplyResource.Directory =>
        checkPath(d.id, d.path); checkMode(d.id, d.mode)
      case s: ApplyResource.Symlink =>
        checkPath(s.id, s.path)
        if s.present && s.target.isEmpty then problems += s"${s.id}: no target"
      case p: ApplyResource.Package =>
        if !p.name.matches("[A-Za-z0-9][A-Za-z0-9.+_:-]*") then
          problems += s"${p.id}: not a package name"
      case u: ApplyResource.Service =>
        if !u.unit.matches("[A-Za-z0-9@._:-]+") then
          problems += s"${u.id}: not a unit name"
        if u.enabled.isEmpty && u.running.isEmpty && !rs.exists(
            _.triggers.contains(u.id)
          )
        then
          problems += s"${u.id}: says nothing about it (enabled, running) and nothing notifies it"
      case u: ApplyResource.User =>
        if !u.name.matches("[a-z_][a-z0-9_-]*[$]?") then
          problems += s"${u.id}: not a user name"
        if u.home.nonEmpty && !u.home.startsWith("/") then
          problems += s"${u.id}: home must be an absolute path"
      case g: ApplyResource.Group =>
        if !g.name.matches("[a-z_][a-z0-9_-]*[$]?") then
          problems += s"${g.id}: not a group name"
      case s: ApplyResource.Sysctl =>
        if !s.key.matches("[A-Za-z0-9_-]+([./][A-Za-z0-9_-]+)*") then
          problems += s"${s.id}: not a sysctl key"
        if s.value.trim.isEmpty || s.value.exists(_ < ' ') then
          problems += s"${s.id}: the value must be one line of text"
      case m: ApplyResource.KernelModule =>
        if !m.name.matches("[A-Za-z0-9_-]+") then
          problems += s"${m.id}: not a module name"
      case l: ApplyResource.LineInFile =>
        checkPath(l.id, l.path)
        if l.line.contains('\n') then
          problems += s"${l.id}: a line has no newline"
        if l.present && l.line.isEmpty then
          problems += s"${l.id}: the line is empty"
        if !l.present && l.line.isEmpty && l.matching.isEmpty then
          problems += s"${l.id}: give the line or a match"
      case k: ApplyResource.AuthorizedKey =>
        if !k.user.matches("[a-z_][a-z0-9_-]*[$]?") then
          problems += s"${k.id}: not a user name"
        if k.key.contains('\n') || k.key.trim.split("\\s+").length < 2 then
          problems += s"${k.id}: a key is one line: type, key, optional comment"
      case m: ApplyResource.Mount =>
        checkPath(m.id, m.path)
        if m.present && (m.device.isEmpty || m.fstype.isEmpty || m.options.isEmpty)
        then problems += s"${m.id}: device, fstype and options are needed"
        if List(m.path, m.device, m.fstype, m.options).exists(
            _.exists(_.isWhitespace)
          )
        then problems += s"${m.id}: no whitespace in an fstab field"
      case n: ApplyResource.LnetConfig =>
        if !n.net.matches("tcp[0-9]*") then
          problems += s"${n.id}: the network must be tcp or tcpN (LNet here is TCP only)"
        if !n.ip.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}") then
          problems += s"${n.id}: the address must be an IPv4 address"
      case t: ApplyResource.LustreTarget =>
        checkPath(t.id, t.path)
        if !t.role.matches("mgt|mdt[0-9]{1,4}|ost[0-9]{1,4}") then
          problems += s"${t.id}: the role is mgt, mdtN or ostN (N the index)"
        if !t.fsName.matches("[A-Za-z0-9_]{1,8}") then
          problems += s"${t.id}: a file system name is 1 to 8 letters, digits or _"
        if t.present && t.role != "mgt" && !t.mgsNid.contains("@") then
          problems += s"${t.id}: the MGS NID is like 10.0.0.1@tcp"
        if !t.device.startsWith("/dev/") then
          problems += s"${t.id}: the device is a path under /dev"
        if List(t.device, t.mgsNid, t.path).exists(
            _.exists(c => c.isWhitespace || c == '\'' || c == '"')
          )
        then
          problems += s"${t.id}: no whitespace or quotes in the device, NID or path"
      case m: ApplyResource.LustreMount =>
        checkPath(m.id, m.path)
        if m.present then
          if m.mgsNid.isEmpty || !m.mgsNid.contains("@") then
            problems += s"${m.id}: the MGS NID is like 10.0.0.1@tcp"
          if !m.fsName.matches("[A-Za-z0-9_-]{1,8}") then
            problems += s"${m.id}: a file system name is 1 to 8 letters, digits, - or _"
        if List(m.path, m.mgsNid, m.options).exists(
            _.exists(c => c.isWhitespace || c == '\'' || c == '"')
          )
        then
          problems += s"${m.id}: no whitespace or quotes in the path, NID or options"
      case c: ApplyResource.ContainerAbsent =>
        if c.container.isEmpty then problems += s"${c.id}: no container"
      case c: ApplyResource.ContainerImages =>
        if c.images.isEmpty then problems += s"${c.id}: no images"
      case _: ApplyResource.SystemdReload => ()
      case a: ApplyResource.RabbitAccount =>
        if a.label.trim.isEmpty then problems += "a rabbit account has no label"
      case k: ApplyResource.KeystoneEntries =>
        if k.label.trim.isEmpty then
          problems += "keystone entries have no label"
      case f: ApplyResource.OpenstackFlavor =>
        if f.label.trim.isEmpty then problems += "a flavor has no label"
      case k: ApplyResource.OpenstackKeypair =>
        if k.label.trim.isEmpty then problems += "a key pair has no label"
      case i: ApplyResource.OpenstackImage =>
        if i.label.trim.isEmpty then problems += "an image has no label"
      case w: ApplyResource.WaitFor =>
        if w.label.trim.isEmpty then problems += "a wait has no label"
      case n: ApplyResource.IronicNode =>
        if n.label.trim.isEmpty then problems += "an Ironic node has no label"
      case n: ApplyResource.OpenstackNetwork =>
        if n.label.trim.isEmpty then problems += "a network has no label"
      case g: ApplyResource.OpenstackSecurityGroup =>
        if g.label.trim.isEmpty then problems += "a security group has no label"
      case d: ApplyResource.SqlDatabase =>
        if d.databases.isEmpty && (d.hosts.isEmpty || !d.present) then
          problems += s"${d.id}: no databases"
        if d.label.trim.isEmpty then problems += "a sql database has no label"
      case c: ApplyResource.Command =>
        if c.label.trim.isEmpty then problems += "a command has no label"
        if c.run.trim.isEmpty && !c.gate then
          problems += s"${c.id}: nothing to run"
        if List(c.onlyIf, c.unless, c.creates).count(_.nonEmpty) > 1 then
          problems += s"${c.id}: give one of onlyIf, unless and creates"
        if c.gate && !c.guarded then
          problems += s"${c.id}: a gate needs onlyIf, unless or creates"
        if !c.guarded && !c.onChangeOnly && !c.gate then
          problems += s"${c.id}: says neither when it is needed (onlyIf, unless, creates) nor onChangeOnly, " +
            "so it would run every time"
        if c.creates.nonEmpty && !c.creates.startsWith("/") then
          problems += s"${c.id}: creates must be an absolute path"
    }
    rs.foreach { r =>
      r.needs.foreach(n =>
        if !byId.contains(n) then
          problems += s"${r.id} comes after $n, which is not described"
        else if n == r.id then problems += s"${r.id} comes after itself"
      )
      r.triggers.foreach(t =>
        byId.get(t).map(rs(_)) match
          case None =>
            problems += s"${r.id} notifies $t, which is not described"
          case Some(c: ApplyResource.Command) if c.onChangeOnly => ()
          case Some(_: ApplyResource.SystemdReload)             => ()
          case Some(_: ApplyResource.Service)                   => ()
          case Some(_)                                          =>
            problems += s"${r.id} notifies $t, which is not a service or an onChangeOnly command"
      )
    }
    rs.collect { case c: ApplyResource.Command if c.onChangeOnly => c }
      .foreach(c =>
        if !rs.exists(_.triggers.contains(c.id)) then
          problems += s"${c.id} is onChangeOnly but nothing notifies it"
      )
    rs.collect { case c: ApplyResource.SystemdReload => c }
      .foreach(c =>
        if !rs.exists(_.triggers.contains(c.id)) then
          problems += s"${c.id} is only run when notified but nothing notifies it"
      )

    val found = problems.result()
    if found.nonEmpty then Left(found)
    else
      // Besides `after`: a user comes after the groups it names, and a file or directory after the user
      // and group that own it, when those are described too.
      def implied(r: ApplyResource): List[String] = r match
        case u: ApplyResource.User =>
          (u.group :: u.groups).filter(_.nonEmpty).map(g => s"group[$g]")
        case f: ApplyResource.File =>
          List(f.owner).filter(_.nonEmpty).map(o => s"user[$o]") ++ List(
            f.group
          ).filter(_.nonEmpty).map(g => s"group[$g]")
        case d: ApplyResource.Directory =>
          List(d.owner).filter(_.nonEmpty).map(o => s"user[$o]") ++ List(
            d.group
          ).filter(_.nonEmpty).map(g => s"group[$g]")
        case k: ApplyResource.AuthorizedKey if k.present =>
          List(s"user[${k.user}]")
        case _ => Nil
      val needs: Map[Int, Set[Int]] =
        rs.indices
          .map(i =>
            i -> (rs(i).needs ++ implied(rs(i)).filter(id =>
              byId.get(id).exists(_ != i)
            )).flatMap(byId.get).toSet
          )
          .toMap
      val notifiers: Map[Int, Set[Int]] =
        rs.indices
          .map(i =>
            i -> rs.indices.filter(j => rs(j).triggers.contains(rs(i).id)).toSet
          )
          .toMap
      // Before i: what it needs and what notifies it. Declaration order otherwise.
      val before: Map[Int, Set[Int]] =
        rs.indices.map(i => i -> (needs(i) ++ notifiers(i))).toMap
      @annotation.tailrec
      def sort(
          done: Vector[Int],
          left: Set[Int]
      ): Either[List[String], Vector[Int]] =
        if left.isEmpty then Right(done)
        else
          left.filter(i => before(i).forall(done.contains)).minOption match
            case Some(next) => sort(done :+ next, left - next)
            case None       =>
              Left(
                List(
                  s"these resources wait for each other: ${left.toList.sorted.map(rs(_).id).mkString(", ")}"
                )
              )
      sort(Vector.empty, rs.indices.toSet).map(order =>
        new ApplyPlan(name, rs, order, needs, notifiers)
      )

/** What a resource's observation found on the node. */
enum Observed:
  case Absent
  case RegularFile(mode: Int, owner: String, group: String, sha256: String)
  case Dir(mode: Int, owner: String, group: String)
  case Link(target: String)
  case OtherType

  /** A command's guard: whether the command is needed. */
  case Guard(needed: Boolean, note: String)

  /** A package: the node's package manager ("apt", "dnf", "none"), and the
    * installed versions.
    */
  case Pkg(manager: String, installed: Boolean, versions: List[String])

  /** A systemd unit, as `systemctl is-enabled` and `is-active` name it. */
  case ServiceState(enabled: String, active: String)

  /** A user that exists. */
  case Account(
      uid: Int,
      group: String,
      groups: List[String],
      home: String,
      shell: String
  )

  /** A group that exists. */
  case GroupEntry(gid: Int)

  /** What a resource's observe snippet printed, as it printed it (key=value).
    */
  case Facts(values: Map[String, String])
  case Unreadable(text: String)

/** How a resource ended. */
enum ApplyOutcome:
  case Unchanged(note: String)
  case NotNotified
  case WouldChange(changes: List[String], detail: List[String])
  case Changed(changes: List[String], detail: List[String])
  case Skipped(reason: String)
  case Failed(error: String)

final case class ResourceResult(id: String, outcome: ApplyOutcome):
  def changed: Boolean = outcome match
    case _: ApplyOutcome.Changed | _: ApplyOutcome.WouldChange => true
    case _                                                     => false
  def failed: Boolean = outcome match
    case _: ApplyOutcome.Failed => true
    case _                      => false
  def skipped: Boolean = outcome match
    case _: ApplyOutcome.Skipped => true
    case _                       => false
  def unchanged: Boolean = outcome match
    case _: ApplyOutcome.Unchanged | ApplyOutcome.NotNotified => true
    case _                                                    => false

/** What applying a description to one node did (or, with `check`, would do). */
final case class ApplyReport(
    node: String,
    name: String,
    check: Boolean,
    results: List[ResourceResult]
):
  /** Whether anything changed (with `check`: would change). */
  def changed: Boolean = results.exists(_.changed)
  def changed(id: String): Boolean =
    results.exists(r => r.id == id && r.changed)
  def failed: Boolean = results.exists(_.failed)
  def failures: List[String] = results.collect {
    case ResourceResult(id, ApplyOutcome.Failed(e)) => s"$id: $e"
  }

  def summary: String =
    val skipped = results.count(_.skipped)
    val failed = results.count(_.failed)
    val parts = List(
      s"${results
          .count(_.changed)} ${if check then "to change" else "changed"}",
      s"${results.count(_.unchanged)} unchanged"
    ) ++ Option.when(skipped > 0)(s"$skipped skipped") ++ Option.when(
      failed > 0
    )(s"$failed failed")
    if check then s"${parts.mkString(", ")} (check: nothing changed)"
    else parts.mkString(", ")

/** A change the agent's `ApplyFiles` makes itself, with no script (see
  * Protocol.proto). Strings that name a mode are octal; empty is "leave it".
  */
enum FileChange:
  case MakeDirectory(path: String, mode: String, owner: String, group: String)
  case SetAttributes(path: String, mode: String, owner: String, group: String)
  case RemovePath(path: String, directory: Boolean, recursive: Boolean = false)
  case MakeSymlink(path: String, target: String)
  case SetSysctl(key: String, value: String)
  case LoadModule(name: String)

  /** `expectedSha256` empty: the file must not exist yet. */
  case ReplaceText(
      path: String,
      content: String,
      expectedSha256: String,
      createMode: String,
      overwrite: Boolean = false,
      source: String = "" // a file on the node to take the bytes from
  )

/** A change the agent's `ApplyAccess` makes itself: accounts, authorized keys
  * and mounts (see Protocol.proto). Strings that name a number are decimal;
  * empty is "leave it".
  */
enum AccessChange:
  case CreateUser(
      name: String,
      uid: String,
      group: String,
      groups: List[String],
      home: String,
      shell: String,
      system: Boolean,
      createHome: Boolean
  )
  case ModifyUser(
      name: String,
      uid: String,
      group: String,
      addGroups: List[String],
      home: String,
      shell: String
  )
  case DeleteUser(name: String)
  case CreateGroup(name: String, gid: String, system: Boolean)
  case ModifyGroup(name: String, gid: String)
  case DeleteGroup(name: String)
  case AddAuthorizedKey(user: String, key: String)
  case RemoveAuthorizedKey(user: String, keyId: String)

  /** `expectedSha256`: the hash of the /etc/fstab the new text was made from.
    */
  case ReplaceFstab(content: String, expectedSha256: String)
  case MountPath(path: String, makeDirectory: Boolean)
  case Remount(path: String)
  case Unmount(path: String)

/** A change the agent's `ApplySoftware` makes itself: packages and systemd
  * units (see Protocol.proto). `verb` is enable, disable, start, stop, restart
  * or try-restart.
  */
enum SoftwareChange:
  case InstallPackage(name: String, version: String, updateCache: Boolean)
  case RemovePackage(name: String)
  case ControlUnit(unit: String, verb: String)
  case ReloadUnits

/** A change the agent's `ApplyDatabase` makes itself: MariaDB databases and
  * their user (see Protocol.proto).
  */
enum SqlChange:
  case Ensure(
      databases: List[String],
      charset: String,
      collation: String,
      user: String,
      password: String
  )
  case Drop(databases: List[String], user: String)
  case EnsureUser(
      user: String,
      hosts: List[String],
      password: String,
      privileges: List[String]
  )

/** A change the agent's `ApplyRabbit` makes itself (see Protocol.proto). */
enum RabbitChange:
  case Ensure(vhost: String, user: String, password: String)
  case Drop(vhost: String, user: String)

/** A change the agent's `ApplyKeystone` makes itself (see Protocol.proto): the
  * resource says what to make or to remove.
  */
enum KeystoneChange:
  case Ensure(entries: ApplyResource.KeystoneEntries)
  case Remove(entries: ApplyResource.KeystoneEntries)

/** What the agent's `ApplyFetch` makes itself (see Protocol.proto): a file
  * fetched from a URL, and an apt repository with its key, with no curl, gpg or
  * script on the node. A `command` made by `download` or `aptRepository`
  * carries its spec in `fetch`; its `run` and `unless` are the scripts an agent
  * without `ApplyFetch` runs instead.
  */
/** What a `command` keeps of its output, as secrets in the secret store. The
  * output is not printed, not logged and not shown in a plan or a check (which
  * name the secrets only); it is read here, stored in one save, and masked.
  * `Whole` keeps all of the output (trimmed) as one secret; `Fields` reads the
  * output as JSON and keeps the strings at these pointers (like
  * `/unseal_keys_b64/0` or `/root_token`), each as the secret named with it.
  */
enum SecretCapture:
  case Whole(name: String)
  case Fields(fields: List[(String, String)])

  def names: List[String] = this match
    case Whole(n)   => List(n)
    case Fields(fs) => fs.map(_._1)

  /** Why this cannot be used, if so. */
  def problem: Option[String] =
    val dup = names.diff(names.distinct).distinct
    names
      .map(SecretStore.validName)
      .collectFirst { case Left(m) => m }
      .orElse(Option.when(names.isEmpty)("no secret is named"))
      .orElse(
        Option.when(dup.nonEmpty)(s"named twice: ${dup.mkString(", ")}")
      )

  /** The secrets in this output. The messages say what is wrong, never what the
    * output holds.
    */
  def parse(output: String): Either[String, Map[String, String]] = this match
    case Whole(n) =>
      val v = output.trim
      Either.cond(v.nonEmpty, Map(n -> v), "the command printed nothing")
    case Fields(fs) =>
      io.circe.yaml.parser.parse(output) match
        case Left(_)     => Left("the output is not JSON")
        case Right(json) =>
          val found = fs.map { (name, pointer) =>
            val v = SecretCapture.at(json, pointer).filter(_.nonEmpty)
            (name, pointer, v)
          }
          found.collect { case (_, ptr, None) => ptr } match
            case Nil =>
              Right(found.collect { case (n, _, Some(v)) => n -> v }.toMap)
            case missing =>
              Left(
                s"no text at ${missing.mkString(", ")} in the output"
              )

object SecretCapture:
  /** The string at a JSON pointer (`/a/0/b`), if there is one. */
  def at(json: io.circe.Json, pointer: String): Option[String] =
    pointer
      .split("/", -1)
      .toList
      .drop(1)
      .foldLeft(Option(json)) { (j, part) =>
        val key = part.replace("~1", "/").replace("~0", "~")
        j.flatMap(x =>
          x.asObject
            .flatMap(_(key))
            .orElse(
              key.toIntOption.flatMap(i =>
                x.asArray.flatMap(a => if i >= 0 then a.lift(i) else None)
              )
            )
        )
      }
      .flatMap(_.asString)

enum FetchSpec:
  case Download(url: String, path: String, magic: String, sha256: String)
  case AptRepository(
      keyUrl: String,
      keyring: String,
      sourcesFile: String,
      repository: String,
      offers: String,
      update: Boolean
  )

/** What the agent's `ApplyCerts` makes itself (see Protocol.proto): keys,
  * certificate authorities and certificates with the agent's own crypto, no
  * openssl and no script. A `command` made by one of the certificate helpers
  * (`x509Ca`, `serverCa` and the rest) carries its spec in `certs`; its `run`
  * and `unless` are the scripts an agent without `ApplyCerts` (or without the
  * read) runs instead.
  */
enum CertSpec:
  case Ca(dir: String, commonName: String, days: Int, keyBits: Int)
  case ServerCertificate(
      key: String,
      cert: String,
      caCert: String,
      caKey: String,
      commonName: String,
      dnsNames: List[String],
      ipAddresses: List[String],
      days: Int,
      renewDays: Int,
      keyBits: Int
  )
  case Request(
      key: String,
      csr: String,
      commonName: String,
      keyBits: Int,
      keyMode: String,
      csrMode: String
  )
  case Sign(
      csr: String,
      cert: String,
      caCert: String,
      caKey: String,
      caCopy: String,
      dnsNames: List[String],
      ipAddresses: List[String],
      days: Int,
      renewDays: Int,
      subCa: Boolean,
      clientAuth: Boolean
  )
  case Chain(
      cert: String,
      ca: String,
      chain: String,
      key: String,
      caCopy: String,
      chainMode: String
  )
  case Trust(ca: String, name: String)
  case TrustGone(name: String)
  case ServerCa(
      host: String,
      port: Int,
      caFile: String,
      trust: Boolean,
      hint: String,
      anchorsDeb: String,
      anchorsRpm: String
  )

/** A change the agent's `ApplyOpenstack` makes itself (see Protocol.proto): the
  * resource says what to make or to remove.
  */
enum OpenstackChange:
  case EnsureFlavor(flavor: ApplyResource.OpenstackFlavor)
  case RemoveFlavor(flavor: ApplyResource.OpenstackFlavor)
  case EnsureKeypair(keypair: ApplyResource.OpenstackKeypair)
  case RemoveKeypair(keypair: ApplyResource.OpenstackKeypair)
  case EnsureImage(image: ApplyResource.OpenstackImage)
  case RemoveImage(image: ApplyResource.OpenstackImage)
  case EnsureNetwork(network: ApplyResource.OpenstackNetwork)
  case RemoveNetwork(network: ApplyResource.OpenstackNetwork)
  case EnsureSecurityGroup(group: ApplyResource.OpenstackSecurityGroup)
  case RemoveSecurityGroup(group: ApplyResource.OpenstackSecurityGroup)

/** A change the agent's `ApplyContainers` makes itself (see Protocol.proto). */
enum ContainerChange:
  case RemoveContainer(name: String)
  case RemoveImage(image: String)
  case Pull(image: String, hint: String)

/** One node, as the engine sees it: how to read it and change it. The real one
  * runs shell commands and writes files through the agent; checks use a fake.
  */
trait ApplyTarget:
  def node: String

  /** The state of these resources (keyed by index); a resource missing from the
    * answer could not be read.
    */
  def observe(resources: List[(Int, ApplyResource)]): IO[Map[Int, Observed]]

  /** A file's text, for a diff (None: cannot be shown). */
  def readText(path: String): IO[Option[String]]

  /** A `fileFrom` source as text, rendered if it is a `.mustache` file. */
  def source(path: String, vars: Map[String, String]): IO[String]

  /** Text with `{{...}}` rendered with the node's facts and vars and `vars`. */
  def render(text: String, vars: Map[String, String]): IO[String]
  def write(
      path: String,
      content: String,
      owner: String,
      group: String,
      mode: Int
  ): IO[Unit]

  /** The same through the agent's `ApplyFiles` (a replacement guarded by the
    * hash of what was read), on an agent that has it; otherwise `write`.
    */
  def writeText(
      path: String,
      content: String,
      owner: String,
      group: String,
      mode: Int,
      @scala.annotation.unused expectedSha: String,
      @scala.annotation.unused overwrite: Boolean
  ): IO[Unit] = write(path, content, owner, group, mode)

  /** Runs a change; raises, with what it printed, when it fails. */
  def shell(label: String, script: String, timeout: Int): IO[Unit]

  /** Runs a script and returns what it printed to stdout (nothing of it is
    * shown). Raises when it fails, saying what it printed to stderr. For
    * `command(..., secrets = ...)`.
    */
  def capture(
      label: String,
      @scala.annotation.unused script: String,
      @scala.annotation.unused timeout: Int
  ): IO[String] =
    IO.raiseError(
      new RuntimeException(s"$label: this target cannot capture output")
    )

  /** Makes these changes in order through the agent's typed call, or, on an
    * agent that does not have it, runs `fallback` (the same changes as a
    * script). Raises when it fails. A target that only runs scripts need not
    * override it.
    */
  def typed(
      label: String,
      @scala.annotation.unused changes: List[FileChange],
      fallback: String,
      timeout: Int
  ): IO[Unit] = shell(label, fallback, timeout)

  /** The same for packages and units (`ApplySoftware`). */
  def software(
      label: String,
      @scala.annotation.unused changes: List[SoftwareChange],
      fallback: String,
      timeout: Int
  ): IO[Unit] = shell(label, fallback, timeout)

  /** The same for containers and images (`ApplyContainers`). */
  def containers(
      label: String,
      @scala.annotation.unused changes: List[ContainerChange],
      fallback: String,
      timeout: Int
  ): IO[Unit] = shell(label, fallback, timeout)

  /** The same for Keystone entries (`ApplyKeystone`). */
  def keystone(
      label: String,
      @scala.annotation.unused changes: List[KeystoneChange],
      fallback: String,
      timeout: Int
  ): IO[Unit] = shell(label, fallback, timeout)

  /** Waits for what `spec` describes: the agent is asked every `interval`
    * seconds (`ObserveNode`) until it answers; with no `ObserveNode` the shell
    * loop of `spec.fallback` runs.
    */
  def waitFor(
      label: String,
      spec: ApplyResource.WaitFor
  ): IO[Unit] = shell(label, spec.fallback.run, spec.fallback.timeout)

  /** The same for fetched files and apt repositories (`ApplyFetch`). */
  def fetch(
      label: String,
      @scala.annotation.unused specs: List[FetchSpec],
      fallback: String,
      timeout: Int
  ): IO[Unit] = shell(label, fallback, timeout)

  /** The same for keys and certificates (`ApplyCerts`). */
  def certs(
      label: String,
      @scala.annotation.unused specs: List[CertSpec],
      fallback: String,
      timeout: Int
  ): IO[Unit] = shell(label, fallback, timeout)

  /** The same for Nova flavors and key pairs (`ApplyOpenstack`). */
  def openstack(
      label: String,
      @scala.annotation.unused changes: List[OpenstackChange],
      fallback: String,
      timeout: Int
  ): IO[Unit] = shell(label, fallback, timeout)

  /** Steps on a standalone Ironic's nodes (`ApplyIronic`). Only the Go agent
    * takes them: there is no script, so a target without the call fails.
    */
  def ironic(
      label: String,
      @scala.annotation.unused node: ApplyResource.IronicNode,
      @scala.annotation.unused steps: List[IronicPlan.Step],
      @scala.annotation.unused timeout: Int
  ): IO[Unit] =
    IO.raiseError(
      new RuntimeException(
        s"$label: Ironic's nodes are changed by the Go agent only (0.1.241 or later)"
      )
    )

  /** The same for RabbitMQ vhosts and users (`ApplyRabbit`). */
  def rabbit(
      label: String,
      @scala.annotation.unused changes: List[RabbitChange],
      fallback: String,
      timeout: Int
  ): IO[Unit] = shell(label, fallback, timeout)

  /** The same for MariaDB databases and users (`ApplyDatabase`). */
  def database(
      label: String,
      @scala.annotation.unused changes: List[SqlChange],
      fallback: String,
      timeout: Int
  ): IO[Unit] = shell(label, fallback, timeout)

  /** The same for accounts, keys and mounts (`ApplyAccess`). */
  def access(
      label: String,
      @scala.annotation.unused changes: List[AccessChange],
      fallback: String,
      timeout: Int
  ): IO[Unit] = shell(label, fallback, timeout)

  /** The resources (by id) that an earlier run of this description owed a
    * notification and did not deliver, because what they depend on failed. A
    * target that keeps nothing says none.
    */
  def pendingNotices(
      @scala.annotation.unused plan: String
  ): IO[Set[String]] = IO.pure(Set.empty)

  /** Records which resources are still owed a notification (replacing the
    * earlier record; empty clears it).
    */
  def keepPendingNotices(
      @scala.annotation.unused plan: String,
      @scala.annotation.unused ids: Set[String]
  ): IO[Unit] = IO.unit

object Apply:

  /** The checked plan for `resources`, or an error naming every problem. */
  def plan(name: String, resources: List[ApplyResource]): IO[ApplyPlan] =
    IO.fromEither(
      ApplyPlan(name, resources).left.map(problems =>
        new IllegalArgumentException(
          s"description '$name': ${problems.mkString("; ")}"
        )
      )
    )

  private def sha256(text: String): String =
    MessageDigest
      .getInstance("SHA-256")
      .digest(text.getBytes(StandardCharsets.UTF_8))
      .map(b => f"${b & 0xff}%02x")
      .mkString

  /** The typed changes that write a file's text: the replacement, then its
    * mode, owner and group when they are given.
    */
  private[orchestrator] def writeChanges(
      path: String,
      text: String,
      owner: String,
      group: String,
      mode: Int,
      expectedSha: String,
      overwrite: Boolean,
      source: String = ""
  ): List[FileChange] =
    val create = if mode > 0 then "0" + Integer.toOctalString(mode) else "0644"
    FileChange.ReplaceText(
      path,
      text,
      expectedSha,
      create,
      overwrite,
      source
    ) ::
      (if mode > 0 || owner.nonEmpty || group.nonEmpty then
         List(
           FileChange.SetAttributes(
             path,
             if mode > 0 then "0" + Integer.toOctalString(mode) else "",
             owner,
             group
           )
         )
       else Nil)

  private[orchestrator] def octal(mode: String): Int =
    if mode.isEmpty then 0 else Integer.parseInt(mode, 8)

  private def modeText(m: Int): String =
    if m < 0 then "?" else "0" + Integer.toOctalString(m)

  def quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

  // A change: a file written through the agent, or a shell command.
  private enum Action:
    /** A file's whole text. `expectedSha` is the hash of what was read ("":
      * there was no file); `overwrite` replaces a file whatever it holds.
      */
    case Write(
        path: String,
        content: String,
        owner: String,
        group: String,
        mode: Int,
        expectedSha: String,
        overwrite: Boolean
    )
    case Shell(script: String)

    /** Runs a script and keeps its output as secrets. */
    case Capture(script: String, spec: SecretCapture, replace: Boolean)

    /** Changes the agent makes itself, with `fallback` as the script for an
      * agent that cannot.
      */
    case Typed(changes: List[FileChange], fallback: String)

    /** The same through `ApplyAccess`. */
    case Access(changes: List[AccessChange], fallback: String)

    /** The same through `ApplySoftware`. */
    case Software(changes: List[SoftwareChange], fallback: String)

    /** The same through `ApplyContainers`. */
    case Containers(changes: List[ContainerChange], fallback: String)

    /** The same through `ApplyRabbit`. */
    case Rabbit(changes: List[RabbitChange], fallback: String)

    /** The same through `ApplyKeystone`. */
    case Keystone(changes: List[KeystoneChange], fallback: String)

    /** The same through `ApplyOpenstack`. */
    case Openstack(changes: List[OpenstackChange], fallback: String)

    /** Steps on a standalone Ironic's nodes through `ApplyIronic` (Go agent
      * only: there is no script).
      */
    case Ironic(node: ApplyResource.IronicNode, steps: List[IronicPlan.Step])

    /** A wait: the agent is asked until it answers (`ObserveNode`), or the
      * shell loop of the resource runs on an agent without it.
      */
    case Wait(spec: ApplyResource.WaitFor)

    /** Keys and certificates through `ApplyCerts`; the script of the helper
      * (`fallback`) runs on an agent that does not have it.
      */
    case Certs(specs: List[CertSpec], fallback: String, timeout: Int)

    /** Files fetched and apt repositories through `ApplyFetch`; the script of
      * the helper (`fallback`) runs on an agent that does not have it.
      */
    case Fetch(specs: List[FetchSpec], fallback: String, timeout: Int)

    /** The same through `ApplyDatabase`. */
    case Database(changes: List[SqlChange], fallback: String)

  // What it takes to bring a resource to its wanted state: what differs (for
  // the plan), the actions, and the lines of a content diff.
  private final case class Difference(
      changes: List[String],
      actions: List[Action],
      detail: List[String]
  )

  private val NoDifference = Difference(Nil, Nil, Nil)

  /** The script a node without the typed call runs first: waits (up to 15
    * minutes) until no apt, dpkg or unattended-upgrades is running, as the
    * agent does itself. The dpkg lock alone is not enough: unattended-upgrades
    * can be between two locks, and when it ends needrestart restarts the agent
    * in the middle of the task.
    */
  private val AptIdleWait: String =
    "i=0; while { pgrep -x apt-get || pgrep -x apt || pgrep -x dpkg || pgrep -f '^/usr/bin/python3 /usr/bin/unattended-upgrade$'; } >/dev/null 2>&1; do i=$((i+1)); [ $i -ge 180 ] && { echo 'apt/dpkg still busy after 15 minutes' >&2; exit 1; }; sleep 5; done; "

  // What differs in a path's mode, owner and group, and the commands that fix it.
  private final case class Attrs(
      changes: List[String],
      commands: List[String],
      set: FileChange.SetAttributes
  ):
    /** The change that makes them right, none when they already are. */
    def actions: List[Action] =
      if commands.isEmpty then Nil
      else List(Action.Typed(List(set), commands.mkString(" && ")))

  private def attrs(
      path: String,
      mode: String,
      owner: String,
      group: String,
      m: Int,
      o: String,
      g: String
  ): Attrs =
    val modeWrong = mode.nonEmpty && octal(mode) != m
    val ownerWrong = owner.nonEmpty && owner != o
    val groupWrong = group.nonEmpty && group != g
    val wanted = List(
      Option.when(modeWrong)(
        s"mode ${modeText(m)} -> ${modeText(octal(mode))}" -> s"chmod $mode ${quote(path)}"
      ),
      Option.when(ownerWrong)(
        s"owner $o -> $owner" -> s"chown ${quote(owner)} ${quote(path)}"
      ),
      Option.when(groupWrong)(
        s"group $g -> $group" -> s"chgrp ${quote(group)} ${quote(path)}"
      )
    ).flatten
    Attrs(
      wanted.map(_._1),
      wanted.map(_._2),
      FileChange.SetAttributes(
        path,
        if modeWrong then mode else "",
        if ownerWrong then owner else "",
        if groupWrong then group else ""
      )
    )

  private def onNodeSource(f: ApplyResource.File): Option[String] =
    f.content match
      case Some(ApplyResource.Content.OnNode(p)) => Some(p)
      case _                                     => None

  /** A file that is to hold the bytes of another file on the node. The source
    * is looked at now, not at the start of the run, since an earlier step may
    * have made it.
    */
  private def compareCopy(
      f: ApplyResource.File,
      src: String,
      seen: Observed,
      target: ApplyTarget
  ): IO[Either[String, Difference]] =
    def copy(expected: String): Action =
      val fallback = (s"cp -- ${quote(src)} ${quote(f.path)}" ::
        attrs(f.path, f.mode, f.owner, f.group, -1, "", "").commands)
        .mkString(" && ")
      Action.Typed(
        writeChanges(
          f.path,
          "",
          f.owner,
          f.group,
          octal(f.mode),
          expected,
          false,
          src
        ),
        fallback
      )
    target
      .observe(
        List(0 -> ApplyResource.File(src, None, "", "", "", present = true))
      )
      .map(_.get(0))
      .map {
        case Some(Observed.RegularFile(_, _, _, srcSum)) =>
          seen match
            case Observed.Absent =>
              Right(
                Difference(
                  List(s"created (copied from $src)"),
                  List(copy("")),
                  Nil
                )
              )
            case Observed.RegularFile(m, o, g, sum) =>
              val fix = attrs(f.path, f.mode, f.owner, f.group, m, o, g)
              if sum != srcSum then
                Right(
                  Difference(
                    s"content (copied from $src)" :: fix.changes,
                    List(copy(sum)),
                    Nil
                  )
                )
              else Right(Difference(fix.changes, fix.actions, Nil))
            case Observed.Dir(_, _, _) =>
              Left(s"${f.path} is a directory: not replaced by a file")
            case Observed.Link(t) =>
              Left(s"${f.path} is a symlink (to $t): not replaced by a file")
            case _ => Left(s"${f.path} is not a regular file: not replaced")
        case Some(Observed.Absent) | None =>
          Left(s"the source $src is not on the node")
        case Some(Observed.Unreadable(text)) =>
          Left(s"could not read the source $src: $text")
        case Some(_) => Left(s"the source $src is not a regular file")
      }

  // The difference for one resource, or why it cannot be brought there.
  private def compare(
      r: ApplyResource,
      seen: Observed,
      content: Option[
        (String, Boolean)
      ], // the wanted text, and whether it is secret
      target: ApplyTarget,
      check: Boolean,
      notifiedBy: List[String]
  ): IO[Either[String, Difference]] =
    import ApplyResource.*
    val path = r match
      case f: File      => f.path
      case d: Directory => d.path
      case s: Symlink   => s.path
      case _            => ""
    val q = quote(path)
    seen match
      case Observed.Unreadable(text) =>
        IO.pure(Left(s"could not read it on the node: $text"))
      case _ =>
        r match
          case f: File if !f.present =>
            IO.pure(seen match
              case Observed.Absent => Right(NoDifference)
              case _: Observed.RegularFile | _: Observed.Link =>
                Right(
                  Difference(
                    List("removed"),
                    List(
                      Action.Typed(
                        List(FileChange.RemovePath(path, false)),
                        s"rm -f -- $q"
                      )
                    ),
                    Nil
                  )
                )
              case Observed.Dir(_, _, _) =>
                Left(s"$path is a directory: not removed")
              case _ => Left(s"$path is not a file: not removed"))
          case f: File if f.present && onNodeSource(f).isDefined =>
            compareCopy(f, onNodeSource(f).getOrElse(""), seen, target)
          case f: File =>
            val wanted = content.getOrElse(("", false))
            val text = wanted._1
            val secret = wanted._2
            def write(sha: String) =
              Action.Write(
                f.path,
                text,
                f.owner,
                f.group,
                octal(f.mode),
                sha,
                false
              )
            seen match
              case Observed.Absent =>
                IO.pure(
                  Right(Difference(List("created"), List(write("")), Nil))
                )
              case Observed.RegularFile(m, o, g, sum) =>
                val fix = attrs(f.path, f.mode, f.owner, f.group, m, o, g)
                if f.content.nonEmpty && !f.onlyIfMissing && sum != sha256(text)
                then
                  val diff =
                    if secret then IO.pure(List("(secret: not shown)"))
                    else
                      target
                        .readText(f.path)
                        .map(
                          _.fold(List("(cannot be shown)"))(now =>
                            TextDiff.unified(now, text, f.path)
                          )
                        )
                  diff.map(d =>
                    Right(
                      Difference(
                        List(if secret then "content (secret: not shown)"
                        else "content") ++ fix.changes,
                        List(write(sum)),
                        if secret then Nil else d
                      )
                    )
                  )
                else
                  IO.pure(
                    Right(Difference(fix.changes, fix.actions, Nil))
                  )
              case Observed.Dir(_, _, _) =>
                IO.pure(Left(s"$path is a directory: not replaced by a file"))
              case Observed.Link(t) =>
                IO.pure(
                  Left(s"$path is a symlink (to $t): not replaced by a file")
                )
              case _ =>
                IO.pure(Left(s"$path is not a regular file: not replaced"))
          case d: Directory if !d.present =>
            IO.pure(
              seen match
                case Observed.Absent       => Right(NoDifference)
                case Observed.Dir(_, _, _) =>
                  Right(
                    Difference(
                      List(
                        if d.recursive then "removed (with its contents)"
                        else "removed"
                      ),
                      List(
                        Action.Typed(
                          List(FileChange.RemovePath(path, true, d.recursive)),
                          if d.recursive then s"rm -rf -- $q"
                          else s"rmdir -- $q"
                        )
                      ),
                      Nil
                    )
                  )
                case _ => Left(s"$path is not a directory: not removed")
            )
          case d: Directory =>
            IO.pure(seen match
              case Observed.Absent =>
                val fix = attrs(d.path, d.mode, d.owner, d.group, -1, "", "")
                Right(
                  Difference(
                    List("created"),
                    List(
                      Action.Typed(
                        List(
                          FileChange.MakeDirectory(
                            d.path,
                            d.mode,
                            d.owner,
                            d.group
                          )
                        ),
                        (s"mkdir -p -- $q" :: fix.commands).mkString(" && ")
                      )
                    ),
                    Nil
                  )
                )
              case Observed.Dir(m, o, g) =>
                val fix = attrs(d.path, d.mode, d.owner, d.group, m, o, g)
                Right(Difference(fix.changes, fix.actions, Nil))
              case _ =>
                Left(s"$path exists and is not a directory: not replaced"))
          case s: Symlink if !s.present =>
            IO.pure(
              seen match
                case Observed.Absent  => Right(NoDifference)
                case Observed.Link(_) =>
                  Right(
                    Difference(
                      List("removed"),
                      List(
                        Action.Typed(
                          List(FileChange.RemovePath(path, false)),
                          s"rm -f -- $q"
                        )
                      ),
                      Nil
                    )
                  )
                case _ => Left(s"$path is not a symlink: not removed")
            )
          case s: Symlink =>
            val link = Action.Typed(
              List(FileChange.MakeSymlink(s.path, s.target)),
              s"ln -sfn -- ${quote(s.target)} $q"
            )
            IO.pure(seen match
              case Observed.Absent =>
                Right(
                  Difference(List(s"created -> ${s.target}"), List(link), Nil)
                )
              case Observed.Link(t) if t == s.target => Right(NoDifference)
              case Observed.Link(t)                  =>
                Right(
                  Difference(List(s"target $t -> ${s.target}"), List(link), Nil)
                )
              case _: Observed.RegularFile =>
                Right(
                  Difference(
                    List(s"a file replaced by a link to ${s.target}"),
                    List(link),
                    Nil
                  )
                )
              case _ =>
                Left(
                  s"$path is a directory or other: not replaced by a symlink"
                ))
          case c: Command if c.certs.isDefined =>
            IO.pure(compareCerts(c, seen))
          case c: Command if c.fetch.isDefined =>
            IO.pure(compareFetch(c, seen))
          case c: Command if c.capture.isDefined =>
            IO.pure(compareCapture(c))
          case c: Command =>
            IO.pure(
              Right(Difference(List("run"), List(Action.Shell(c.run)), Nil))
            )
          case p: Package => IO.pure(comparePackage(p, seen))
          case u: Service => IO.pure(compareService(u, seen, check, notifiedBy))
          case u: User    => IO.pure(compareUser(u, seen))
          case g: Group   => IO.pure(compareGroup(g, seen))
          case v: Sysctl  => IO.pure(compareSysctl(v, seen))
          case m: KernelModule     => IO.pure(compareModule(m, seen))
          case l: LineInFile       => IO.pure(compareLine(l, seen))
          case k: AuthorizedKey    => IO.pure(compareKey(k, seen))
          case m: Mount            => IO.pure(compareMount(m, seen))
          case n: LnetConfig       => IO.pure(compareLnet(n, seen))
          case m: LustreMount      => IO.pure(compareLustreMount(m, seen))
          case t: LustreTarget     => IO.pure(compareLustreTarget(t, seen))
          case d: SqlDatabase      => IO.pure(compareSql(d, seen))
          case a: RabbitAccount    => IO.pure(compareRabbit(a, seen))
          case k: KeystoneEntries  => IO.pure(compareKeystone(k, seen))
          case f: OpenstackFlavor  => IO.pure(compareFlavor(f, seen))
          case k: OpenstackKeypair => IO.pure(compareKeypair(k, seen))
          case i: OpenstackImage   => IO.pure(compareImage(i, seen))
          case n: IronicNode       => IO.pure(compareIronic(n, seen))
          case w: WaitFor          => IO.pure(compareWait(w, seen))
          case n: OpenstackNetwork => IO.pure(compareNetwork(n, seen))
          case g: OpenstackSecurityGroup =>
            IO.pure(compareSecurityGroup(g, seen))
          case c: ContainerAbsent => IO.pure(compareContainer(c, seen))
          case c: ContainerImages => IO.pure(compareImages(c, seen))
          case _: SystemdReload   =>
            IO.pure(
              Right(
                Difference(
                  List("reloaded"),
                  List(
                    Action.Software(
                      List(SoftwareChange.ReloadUnits),
                      "systemctl daemon-reload"
                    )
                  ),
                  Nil
                )
              )
            )

  private def shellOf(
      changes: List[String],
      script: String
  ): Either[String, Difference] =
    Right(Difference(changes, List(Action.Shell(script)), Nil))

  /** Whether an installed `version` is the wanted one: equal, or the wanted one
    * without its release part ("1.2.3" matches "1.2.3-1.el9").
    */
  private[orchestrator] def versionMatches(
      installed: String,
      wanted: String
  ): Boolean =
    installed == wanted || installed.startsWith(wanted + "-")

  private def comparePackage(
      p: ApplyResource.Package,
      seen: Observed
  ): Either[String, Difference] =
    val n = quote(p.name)
    val installChange =
      SoftwareChange.InstallPackage(p.name, p.version, p.updateCache)
    seen match
      case Observed.Pkg("none", _, _) =>
        Left("neither apt nor dnf on this node")
      case Observed.Pkg(manager, installed, versions) =>
        val apt = manager == "apt"
        val spec = if p.version.isEmpty then n
        else if apt then quote(s"${p.name}=${p.version}")
        else quote(s"${p.name}-${p.version}")
        val install =
          if apt then
            val update = if p.updateCache then "apt-get update -q && " else ""
            s"$AptIdleWait${update}DEBIAN_FRONTEND=noninteractive apt-get install -y -q -o DPkg::Lock::Timeout=300 --allow-downgrades $spec"
          else s"dnf -y -q install $spec || dnf -y -q downgrade $spec"
        if !p.present then
          if !installed then Right(NoDifference)
          else if apt then
            softwareOf(
              List("removed"),
              List(
                List(SoftwareChange.RemovePackage(p.name)) ->
                  s"${AptIdleWait}DEBIAN_FRONTEND=noninteractive apt-get remove -y -q -o DPkg::Lock::Timeout=300 $n"
              )
            )
          else
            softwareOf(
              List("removed"),
              List(
                List(
                  SoftwareChange.RemovePackage(p.name)
                ) -> s"dnf -y -q remove $n"
              )
            )
        else if !installed then
          softwareOf(
            List(if p.version.isEmpty then "installed"
            else s"installed ${p.version}"),
            List(List(installChange) -> install)
          )
        else if p.version.nonEmpty && !versions.exists(
            versionMatches(_, p.version)
          )
        then
          softwareOf(
            List(s"version ${versions.mkString(",")} -> ${p.version}"),
            List(List(installChange) -> install)
          )
        else Right(NoDifference)
      case other => Left(s"unexpected state: $other")

  private val Enabledish = Set(
    "enabled",
    "enabled-runtime",
    "static",
    "indirect",
    "generated",
    "transient",
    "alias",
    "linked",
    "linked-runtime"
  )
  private val Activeish = Set("active", "activating", "reloading")

  private def compareService(
      u: ApplyResource.Service,
      seen: Observed,
      check: Boolean,
      notifiedBy: List[String]
  ): Either[String, Difference] =
    val n = quote(u.unit)
    seen match
      case Observed.ServiceState(enabled, active) =>
        val missing = enabled == "not-found" || enabled.isEmpty
        val masked = enabled.startsWith("masked")
        val enable: Option[Either[String, (String, String)]] =
          u.enabled.flatMap {
            case true if missing => Some(Left("no such unit"))
            case true if masked  => Some(Left("the unit is masked"))
            case true if !Enabledish(enabled) =>
              Some(Right("enabled" -> "enable"))
            case false
                if enabled == "enabled" || enabled == "enabled-runtime" =>
              Some(Right("disabled" -> "disable"))
            case _ => None
          }
        val running = Activeish(active)
        val run: Option[Either[String, (String, String)]] = u.running.flatMap {
          case true if missing  => Some(Left("no such unit"))
          case true if masked   => Some(Left("the unit is masked"))
          case true if !running =>
            Some(Right("started" -> "start"))
          case false if running =>
            Some(Right("stopped" -> "stop"))
          case _ => None
        }
        val starting = run.exists(_.exists(_._1 == "started"))
        val restart: Option[Either[String, (String, String)]] =
          if notifiedBy.isEmpty || starting || u.running.contains(false) then
            None
          else
            val by = s"(notified by ${notifiedBy.mkString(", ")})"
            u.running match
              case Some(true) =>
                Some(Right(s"restarted $by" -> "restart"))
              case _ =>
                Option.when(running)(
                  Right(s"restarted $by" -> "try-restart")
                )
        val steps = List(enable, run, restart).flatten
        steps.collectFirst { case Left(e) => e } match
          case Some(e) if check && e == "no such unit" =>
            // An earlier resource (a package, a unit file) may yet bring it.
            Right(Difference(List("the unit does not exist yet"), Nil, Nil))
          case Some(e) => Left(e)
          case None    =>
            val ok = steps.collect { case Right(x) => x }
            if ok.isEmpty then Right(NoDifference)
            else
              softwareOf(
                ok.map(_._1),
                List(
                  (SoftwareChange.ReloadUnits ::
                    ok.map((_, verb) =>
                      SoftwareChange.ControlUnit(u.unit, verb)
                    )) ->
                    ("systemctl daemon-reload" :: ok.map((_, verb) =>
                      s"systemctl $verb $n"
                    )).mkString(" && ")
                )
              )
      case other => Left(s"unexpected state: $other")

  // One typed software change, with its script as the fallback.
  private def softwareOf(
      labels: List[String],
      parts: List[(List[SoftwareChange], String)]
  ): Either[String, Difference] =
    Right(
      Difference(
        labels,
        parts.map((c, script) => Action.Software(c, script)),
        Nil
      )
    )

  // One typed access change, with its script as the fallback.
  private def accessOf(
      labels: List[String],
      parts: List[(List[AccessChange], String)],
      detail: List[String] = Nil
  ): Either[String, Difference] =
    Right(
      Difference(
        labels,
        parts.map((c, script) => Action.Access(c, script)),
        detail
      )
    )

  private def imageList(images: List[String]): String =
    images.map(quote).mkString(" ")

  /** What an agent without `ApplyContainers` runs to pull the images: the ones
    * the node lacks, each tried `kolla.Pull.Attempts` times.
    */
  private[orchestrator] def pullScript(
      images: List[String],
      hint: String
  ): String =
    val where = if hint.isEmpty then "the image names in the manifest" else hint
    s"""${kolla.Pull.shellFunction(where)}
       |for img in ${imageList(images)}; do
       |  podman image exists "$$img" || pull_retry "$$img" || exit 1
       |done""".stripMargin

  private def compareContainer(
      c: ApplyResource.ContainerAbsent,
      seen: Observed
  ): Either[String, Difference] =
    seen match
      case Observed.Facts(kv) =>
        kv.get("exists") match
          case Some("no")  => Right(NoDifference)
          case Some("yes") =>
            Right(
              Difference(
                List("removed"),
                List(
                  Action.Containers(
                    List(ContainerChange.RemoveContainer(c.container)),
                    s"podman rm -f ${quote(c.container)}"
                  )
                ),
                Nil
              )
            )
          case _ => Left(s"unexpected state: ${kv.mkString(" ")}")
      case other => Left(s"unexpected state: $other")

  private def compareImages(
      c: ApplyResource.ContainerImages,
      seen: Observed
  ): Either[String, Difference] =
    def names(kv: Map[String, String], k: String): List[String] =
      kv.getOrElse(k, "").split(",").toList.filter(_.nonEmpty)
    seen match
      case Observed.Facts(kv) if c.present =>
        val missing = names(kv, "missing")
        if missing.isEmpty then Right(NoDifference)
        else
          Right(
            Difference(
              List(s"pulled ${missing.size} image(s)"),
              List(
                Action.Containers(
                  missing.map(ContainerChange.Pull(_, c.hint)),
                  pullScript(c.images, c.hint)
                )
              ),
              missing.map(m => s"pull $m")
            )
          )
      case Observed.Facts(kv) =>
        val there = names(kv, "present")
        if there.isEmpty then Right(NoDifference)
        else
          Right(
            Difference(
              List("removed"),
              List(
                Action.Containers(
                  there.map(ContainerChange.RemoveImage(_)),
                  there.map(i => s"podman rmi -f ${quote(i)}").mkString("\n")
                )
              ),
              Nil
            )
          )
      case other => Left(s"unexpected state: $other")

  private val RabbitUp =
    "podman ps -q --filter 'name=^rabbitmq$' 2>/dev/null | grep -q ."

  /** What an agent without `ApplyRabbit` runs: `run` makes (or removes) the
    * account, and `guard` is the test of whether that is needed: for a present
    * account, "all in place" (the old `unless`); for a gone one, "something is
    * there" (the old `onlyIf`).
    */
  private[orchestrator] final case class RabbitScripts(
      run: String,
      guard: String
  )

  private[orchestrator] def rabbitScripts(
      a: ApplyResource.RabbitAccount
  ): RabbitScripts =
    val vh = quote(a.vhost)
    val u = quote(a.user)
    if !a.present then
      RabbitScripts(
        s"""podman exec rabbitmq rabbitmqctl delete_vhost $vh || true
           |podman exec rabbitmq rabbitmqctl delete_user $u || true""".stripMargin,
        s"""$RabbitUp && { podman exec rabbitmq rabbitmqctl list_vhosts -q | grep -qx $vh || podman exec rabbitmq rabbitmqctl list_users -q | awk '{print $$1}' | grep -qx $u; }"""
      )
    else
      val pw = quote(a.password.reveal)
      val vhostCheck =
        s"podman exec rabbitmq rabbitmqctl list_vhosts -q | grep -qx $vh"
      val makeVhost =
        if a.vhost == "/" then ""
        else s"""if ! $vhostCheck; then
             |  podman exec rabbitmq rabbitmqctl add_vhost $vh
             |fi
             |""".stripMargin
      val run =
        s"""set -e
           |if ! podman ps -q --filter 'name=^rabbitmq$$' | grep -q .; then
           |  echo "no running 'rabbitmq' container on this node - apply rabbitmq_single_node.scala first" >&2
           |  exit 1
           |fi
           |$makeVhost""".stripMargin +
          s"""if podman exec rabbitmq rabbitmqctl list_users -q | awk '{print $$1}' | grep -qx $u; then
             |  podman exec rabbitmq rabbitmqctl change_password $u $pw
             |else
             |  podman exec rabbitmq rabbitmqctl add_user $u $pw
             |fi
             |podman exec rabbitmq rabbitmqctl set_permissions -p $vh $u '.*' '.*' '.*'""".stripMargin
      val canAuthenticate =
        s"podman exec rabbitmq rabbitmqctl authenticate_user $u $pw >/dev/null 2>&1"
      val hasFullPermissions =
        s"""podman exec rabbitmq rabbitmqctl list_permissions -p $vh -q | awk -F'\t' '$$1=="${a.user}" && $$2==".*" && $$3==".*" && $$4==".*" {found=1} END {exit !found}'"""
      val inPlace =
        (if a.vhost == "/" then Nil else List(vhostCheck)) ::: List(
          canAuthenticate,
          hasFullPermissions
        )
      RabbitScripts(run, inPlace.mkString(" && "))

  private def compareRabbit(
      a: ApplyResource.RabbitAccount,
      seen: Observed
  ): Either[String, Difference] =
    def change(label: String, c: RabbitChange) =
      Right(
        Difference(
          List(label),
          List(Action.Rabbit(List(c), rabbitScripts(a).run)),
          Nil
        )
      )
    seen match
      case Observed.Facts(kv) if a.present =>
        kv.get("login") match
          case Some("yes") => Right(NoDifference)
          case Some("no")  =>
            change(
              "created or updated",
              RabbitChange.Ensure(a.vhost, a.user, a.password.reveal)
            )
          case _ => Left(s"unexpected state: ${kv.mkString(" ")}")
      case Observed.Facts(kv) =>
        kv.get("exists") match
          case Some("no")  => Right(NoDifference)
          case Some("yes") =>
            change("removed", RabbitChange.Drop(a.vhost, a.user))
          case _ => Left(s"unexpected state: ${kv.mkString(" ")}")
      case other => Left(s"unexpected state: $other")

  private def compareKeystone(
      e: ApplyResource.KeystoneEntries,
      seen: Observed
  ): Either[String, Difference] =
    def change(
        label: String,
        c: KeystoneChange,
        fallback: String,
        why: Option[String]
    ) =
      Right(
        Difference(
          List(label),
          List(Action.Keystone(List(c), fallback)),
          why.toList.map(w => s"not in place: $w")
        )
      )
    seen match
      case Observed.Facts(kv) if e.present =>
        kv.get("registered") match
          case Some("yes") => Right(NoDifference)
          case Some("no")  =>
            change(
              "registered or updated",
              KeystoneChange.Ensure(e),
              Resources.keystoneCommandLine(e, "ensure"),
              kv.get("why")
            )
          case _ => Left(s"unexpected state: ${kv.mkString(" ")}")
      case Observed.Facts(kv) =>
        kv.get("exists") match
          case Some("no")  => Right(NoDifference)
          case Some("yes") =>
            change(
              "removed",
              KeystoneChange.Remove(e),
              Resources.keystoneCommandLine(
                e,
                "remove",
                """ || echo "keystone cleanup failed (continuing)""""
              ),
              None
            )
          case _ => Left(s"unexpected state: ${kv.mkString(" ")}")
      case other => Left(s"unexpected state: $other")

  private def compareFlavor(
      f: ApplyResource.OpenstackFlavor,
      seen: Observed
  ): Either[String, Difference] =
    def change(
        label: String,
        c: OpenstackChange,
        fallback: String,
        why: Option[String]
    ) =
      Right(
        Difference(
          List(label),
          List(Action.Openstack(List(c), fallback)),
          why.toList.map(w => s"not in place: $w")
        )
      )
    seen match
      case Observed.Facts(kv) if f.present =>
        (kv.get("exists"), kv.get("matches")) match
          case (_, Some("yes"))          => Right(NoDifference)
          case (Some("yes"), Some("no")) =>
            change(
              "replaced",
              OpenstackChange.EnsureFlavor(f),
              Resources.openstackCommandLine(
                Resources.openstackFlavorScript(f),
                "ensure"
              ),
              Some("the flavor differs")
            )
          case (Some("no"), Some("no")) =>
            change(
              "made",
              OpenstackChange.EnsureFlavor(f),
              Resources.openstackCommandLine(
                Resources.openstackFlavorScript(f),
                "ensure"
              ),
              kv.get("why")
            )
          case _ => Left(s"unexpected state: ${kv.mkString(" ")}")
      case Observed.Facts(kv) =>
        kv.get("exists") match
          case Some("no")  => Right(NoDifference)
          case Some("yes") =>
            change(
              "removed",
              OpenstackChange.RemoveFlavor(f),
              Resources.openstackCommandLine(
                Resources.openstackFlavorScript(f),
                "remove",
                """ || echo "Nova cleanup failed (continuing)""""
              ),
              None
            )
          case _ => Left(s"unexpected state: ${kv.mkString(" ")}")
      case other => Left(s"unexpected state: $other")

  private def compareKeypair(
      k: ApplyResource.OpenstackKeypair,
      seen: Observed
  ): Either[String, Difference] =
    def change(
        label: String,
        c: OpenstackChange,
        fallback: String,
        why: Option[String]
    ) =
      Right(
        Difference(
          List(label),
          List(Action.Openstack(List(c), fallback)),
          why.toList.map(w => s"not in place: $w")
        )
      )
    seen match
      case Observed.Facts(kv) if k.present =>
        kv.get("exists") match
          case Some("yes") => Right(NoDifference)
          case Some("no")  =>
            change(
              "made",
              OpenstackChange.EnsureKeypair(k),
              Resources.openstackCommandLine(
                Resources.openstackKeypairScript(k),
                "ensure"
              ),
              kv.get("why")
            )
          case _ => Left(s"unexpected state: ${kv.mkString(" ")}")
      case Observed.Facts(kv) =>
        kv.get("exists") match
          case Some("no")  => Right(NoDifference)
          case Some("yes") =>
            change(
              "removed",
              OpenstackChange.RemoveKeypair(k),
              Resources.openstackCommandLine(
                Resources.openstackKeypairScript(k),
                "remove",
                """ || echo "Nova cleanup failed (continuing)""""
              ),
              None
            )
          case _ => Left(s"unexpected state: ${kv.mkString(" ")}")
      case other => Left(s"unexpected state: $other")

  private def openstackChange(
      label: String,
      c: OpenstackChange,
      fallback: String,
      why: Option[String]
  ): Either[String, Difference] =
    Right(
      Difference(
        List(label),
        List(Action.Openstack(List(c), fallback)),
        why.toList.map(w => s"not in place: $w")
      )
    )

  /** What Ironic said of a node (`ironic_node`), as IronicPlan reads it. */
  private[orchestrator] def ironicSeen(
      kv: Map[String, String]
  ): Either[String, Option[IronicPlan.Seen]] =
    kv.get("exists") match
      case Some("no")  => Right(None)
      case Some("yes") =>
        Right(
          Some(
            IronicPlan.Seen(
              provisionState = kv.getOrElse("provision_state", ""),
              targetState = kv.getOrElse("target_provision_state", ""),
              maintenance = kv.get("maintenance").contains("true"),
              fault = kv.getOrElse("fault", ""),
              lastError = kv.getOrElse("last_error", ""),
              imageSource = kv.getOrElse("image_source", ""),
              imageSha256 = kv.getOrElse("image_sha256", ""),
              macs = kv
                .getOrElse("macs", "")
                .split(",")
                .map(_.trim.toLowerCase)
                .filter(_.nonEmpty)
                .toSet,
              bmcAddress = kv.getOrElse("ipmi_address", ""),
              bmcPort = kv.get("ipmi_port").flatMap(_.toIntOption).getOrElse(0),
              bmcUsername = kv.getOrElse("ipmi_username", ""),
              bootMode = kv.getOrElse("boot_mode", "")
            )
          )
        )
      case _ => Left("Ironic's answer says neither yes nor no")

  /** The other nodes of an `ironic_others` read (`name:state,...`). */
  private[orchestrator] def ironicOthersSeen(
      text: String
  ): List[(String, String)] =
    text
      .split(",")
      .toList
      .map(_.trim)
      .filter(_.nonEmpty)
      .map(e =>
        e.split(":", 2) match
          case Array(n, st) => (n, st)
          case _            => (e, "")
      )

  private def compareIronic(
      n: ApplyResource.IronicNode,
      seen: Observed
  ): Either[String, Difference] =
    seen match
      case Observed.Facts(kv) if kv.contains("error") =>
        Left(s"Ironic: ${kv.getOrElse("error", "")}")
      case Observed.Facts(kv) =>
        val steps = n.wanted match
          case Some(w) =>
            ironicSeen(kv).flatMap(IronicPlan.steps(w, _, n.redeploy))
          case None =>
            IronicPlan.others(
              ironicOthersSeen(kv.getOrElse("others", "")),
              n.delete
            )
        steps.map(st =>
          if st.isEmpty then NoDifference
          else Difference(st.map(_.summary), List(Action.Ironic(n, st)), Nil)
        )
      case other => Left(s"unexpected state: $other")

  private def compareImage(
      i: ApplyResource.OpenstackImage,
      seen: Observed
  ): Either[String, Difference] =
    def ensure =
      Resources.openstackCommandLine(
        Resources.openstackImageScript(i),
        if i.replace then "ensure --replace" else "ensure"
      )
    seen match
      case Observed.Facts(kv) if i.present =>
        (kv.get("exists"), kv.get("matches")) match
          case _ if i.replace =>
            openstackChange(
              "replaced",
              OpenstackChange.EnsureImage(i),
              ensure,
              Some("it is uploaded again")
            )
          case (_, Some("yes"))          => Right(NoDifference)
          case (Some("yes"), Some("no")) =>
            openstackChange(
              "replaced",
              OpenstackChange.EnsureImage(i),
              ensure,
              kv.get("why")
            )
          case (Some("no"), Some("no")) =>
            openstackChange(
              "made",
              OpenstackChange.EnsureImage(i),
              ensure,
              kv.get("why")
            )
          case _ => Left(s"unexpected state: ${kv.mkString(" ")}")
      case Observed.Facts(kv) =>
        kv.get("exists") match
          case Some("no")  => Right(NoDifference)
          case Some("yes") =>
            openstackChange(
              "removed",
              OpenstackChange.RemoveImage(i),
              Resources.openstackCommandLine(
                Resources.openstackImageScript(i),
                "remove",
                """ || echo "Glance cleanup failed (continuing)""""
              ),
              None
            )
          case _ => Left(s"unexpected state: ${kv.mkString(" ")}")
      case other => Left(s"unexpected state: $other")

  /** A certificate helper: the agent's read says `ok` yes or no; a script read
    * (an agent without the typed read) says whether the guard is needed.
    */
  private def compareCerts(
      c: ApplyResource.Command,
      seen: Observed
  ): Either[String, Difference] =
    def make(why: Option[String]) =
      Right(
        Difference(
          List(c.certs.fold("made")(certChange)),
          List(Action.Certs(c.certs.toList, c.run, c.timeout)),
          why.filter(_.nonEmpty).toList.map(w => s"not in place: $w")
        )
      )
    seen match
      case Observed.Facts(kv) =>
        kv.get("ok") match
          case Some("yes") => Right(NoDifference)
          case Some("no")  => make(kv.get("why"))
          case _           => Left(s"unexpected state: ${kv.mkString(" ")}")
      case Observed.Guard(needed, _) =>
        if needed then make(None) else Right(NoDifference)
      case other => Left(s"unexpected state: $other")

  /** A command that keeps its output as secrets: the plan names them. */
  private def compareCapture(
      c: ApplyResource.Command
  ): Either[String, Difference] =
    c.capture match
      case Some(spec) =>
        Right(
          Difference(
            List(s"run, keeping ${spec.names.mkString(", ")} as secrets"),
            List(Action.Capture(c.run, spec, c.replaceSecrets)),
            Nil
          )
        )
      case None => Left("not a capturing command")

  /** Runs the command and stores what the spec keeps of its output. Refuses to
    * run when a secret it would store has a value already (unless `replace`),
    * because a command like an initialisation cannot be run twice. Nothing of
    * the output is printed or put in an error.
    */
  private def captureSecrets(
      target: ApplyTarget,
      label: String,
      script: String,
      spec: SecretCapture,
      replace: Boolean,
      timeout: Int
  ): IO[Unit] =
    def fail[A](why: String): IO[A] =
      IO.raiseError(new RuntimeException(s"$label: $why"))
    for
      have <- IO(Secrets.existing(spec.names))
      _ <- have match
        case Left(m)                            => fail[Unit](s"secrets: $m")
        case Right(h) if h.nonEmpty && !replace =>
          fail[Unit](
            s"not run: ${h.mkString(", ")} already stored (the command was run before; " +
              "remove them with `orphera secrets` if the node was reset)"
          )
        case Right(_) => IO.unit
      out <- target.capture(label, script, timeout)
      kept <- spec.parse(out) match
        case Left(m) =>
          fail[Map[String, String]](
            s"the command ran, but its output was not stored: $m"
          )
        case Right(v) => IO.pure(v)
      stored <- IO(Secrets.putAll(kept, replace))
      _ <- stored match
        case Left(m) =>
          fail[Unit](s"the command ran, but its output was not stored: $m")
        case Right(_) => IO.unit
    yield ()

  /** `download` and `aptRepository`: as `compareCerts`, for the agent's
    * `ApplyFetch`.
    */
  private def compareFetch(
      c: ApplyResource.Command,
      seen: Observed
  ): Either[String, Difference] =
    def make(why: Option[String]) =
      Right(
        Difference(
          List(c.fetch.fold("fetched") {
            case _: FetchSpec.Download      => "downloaded"
            case _: FetchSpec.AptRepository => "configured"
          }),
          List(Action.Fetch(c.fetch.toList, c.run, c.timeout)),
          why.filter(_.nonEmpty).toList.map(w => s"not in place: $w")
        )
      )
    seen match
      case Observed.Facts(kv) =>
        kv.get("ok") match
          case Some("yes") => Right(NoDifference)
          case Some("no")  => make(kv.get("why"))
          case _           => Left(s"unexpected state: ${kv.mkString(" ")}")
      case Observed.Guard(needed, _) =>
        if needed then make(None) else Right(NoDifference)
      case other => Left(s"unexpected state: $other")

  private def certChange(spec: CertSpec): String = spec match
    case _: CertSpec.Ca                => "made"
    case _: CertSpec.ServerCertificate => "issued"
    case _: CertSpec.Request           => "made"
    case _: CertSpec.Sign              => "signed"
    case _: CertSpec.Chain             => "written"
    case _: CertSpec.Trust             => "trusted"
    case _: CertSpec.TrustGone         => "removed"
    case _: CertSpec.ServerCa          => "installed"

  private def compareWait(
      w: ApplyResource.WaitFor,
      seen: Observed
  ): Either[String, Difference] =
    seen match
      case Observed.Facts(kv) =>
        if kv.get("answered").orElse(kv.get("open")).contains("yes") then
          Right(NoDifference)
        else
          Right(
            Difference(
              List("waited"),
              List(Action.Wait(w)),
              kv.get("why")
                .filter(_.nonEmpty)
                .toList
                .map(x => s"no answer yet: $x")
            )
          )
      case other => Left(s"unexpected state: $other")

  private def compareNetwork(
      n: ApplyResource.OpenstackNetwork,
      seen: Observed
  ): Either[String, Difference] =
    seen match
      case Observed.Facts(kv) if n.present =>
        (kv.get("exists"), kv.get("matches")) match
          case (_, Some("yes"))          => Right(NoDifference)
          case (Some("yes"), Some("no")) =>
            openstackChange(
              "changed",
              OpenstackChange.EnsureNetwork(n),
              Resources.openstackCommandLine(
                Resources.openstackNetworkScript(n),
                "ensure"
              ),
              kv.get("why")
            )
          case (Some("no"), Some("no")) =>
            openstackChange(
              "made",
              OpenstackChange.EnsureNetwork(n),
              Resources.openstackCommandLine(
                Resources.openstackNetworkScript(n),
                "ensure"
              ),
              kv.get("why")
            )
          case _ => Left(s"unexpected state: ${kv.mkString(" ")}")
      case Observed.Facts(kv) =>
        kv.get("exists") match
          case Some("no")  => Right(NoDifference)
          case Some("yes") =>
            openstackChange(
              "removed",
              OpenstackChange.RemoveNetwork(n),
              Resources.openstackCommandLine(
                Resources.openstackNetworkScript(n),
                "remove",
                """ || echo "Neutron cleanup failed (continuing)""""
              ),
              None
            )
          case _ => Left(s"unexpected state: ${kv.mkString(" ")}")
      case other => Left(s"unexpected state: $other")

  private def compareSecurityGroup(
      g: ApplyResource.OpenstackSecurityGroup,
      seen: Observed
  ): Either[String, Difference] =
    seen match
      case Observed.Facts(kv) if g.present =>
        (kv.get("exists"), kv.get("matches")) match
          case (_, Some("yes")) => Right(NoDifference)
          case (Some(e), Some("no")) if e == "yes" || e == "no" =>
            openstackChange(
              if e == "yes" then "changed" else "made",
              OpenstackChange.EnsureSecurityGroup(g),
              Resources.openstackCommandLine(
                Resources.openstackSecurityGroupScript(g),
                "ensure"
              ),
              kv.get("why")
            )
          case _ => Left(s"unexpected state: ${kv.mkString(" ")}")
      case Observed.Facts(kv) =>
        kv.get("exists") match
          case Some("no")  => Right(NoDifference)
          case Some("yes") =>
            openstackChange(
              "removed",
              OpenstackChange.RemoveSecurityGroup(g),
              Resources.openstackCommandLine(
                Resources.openstackSecurityGroupScript(g),
                "remove",
                """ || echo "Neutron cleanup failed (continuing)""""
              ),
              None
            )
          case _ => Left(s"unexpected state: ${kv.mkString(" ")}")
      case other => Left(s"unexpected state: $other")

  /** The password as SQL text between single quotes, inside a shell string
    * between double quotes.
    */
  private def sqlPassword(password: Secret): String =
    password.reveal
      .replace("\\", "\\\\")
      .replace("'", "\\'")
      .flatMap {
        case c @ ('\\' | '"' | '$' | '`') => s"\\$c"
        case c                            => c.toString
      }

  /** What an agent without `ApplyDatabase` runs to make the databases and the
    * user: the same statements as the agent's, through `mariadb -N -e`.
    */
  private[orchestrator] def sqlEnsureScript(
      d: ApplyResource.SqlDatabase
  ): String =
    val settings =
      (if d.charset.isEmpty then ""
       else s" DEFAULT CHARACTER SET ${d.charset}") +
        (if d.collation.isEmpty then "" else s" DEFAULT COLLATE ${d.collation}")
    val pw = sqlPassword(d.password)
    val statements =
      d.databases
        .map(n => s"CREATE DATABASE IF NOT EXISTS $n$settings; ")
        .mkString +
        s"CREATE USER IF NOT EXISTS '${d.user}'@'%' IDENTIFIED BY '$pw'; " +
        s"ALTER USER '${d.user}'@'%' IDENTIFIED BY '$pw'; " +
        d.databases
          .map(n => s"GRANT ALL PRIVILEGES ON $n.* TO '${d.user}'@'%'; ")
          .mkString +
        "FLUSH PRIVILEGES;"
    s"""mariadb -N -e "$statements""""

  /** The statements the agent's EnsureUser runs, as a script. */
  private[orchestrator] def sqlUserScript(
      d: ApplyResource.SqlDatabase
  ): String =
    val pw = sqlPassword(d.password)
    val privs = d.privileges.mkString(", ")
    val statements =
      d.hosts
        .map(h =>
          s"CREATE USER IF NOT EXISTS '${d.user}'@'$h' IDENTIFIED BY '$pw'; " +
            s"ALTER USER '${d.user}'@'$h' IDENTIFIED BY '$pw'; " +
            s"GRANT $privs ON *.* TO '${d.user}'@'$h'; "
        )
        .mkString + "FLUSH PRIVILEGES;"
    s"""mariadb -N -e "$statements"""

  private[orchestrator] def sqlDropScript(
      d: ApplyResource.SqlDatabase
  ): String =
    val drops = d.databases.map(n => s"DROP DATABASE IF EXISTS $n; ").mkString
    s"""mariadb -N -e "${drops}DROP USER IF EXISTS '${d.user}'@'%'; FLUSH PRIVILEGES;""""

  private def compareSql(
      d: ApplyResource.SqlDatabase,
      seen: Observed
  ): Either[String, Difference] =
    seen match
      case Observed.Facts(kv) if d.userOnly && d.present =>
        kv.get("ok") match
          case Some("yes") => Right(NoDifference)
          case Some("no")  =>
            Right(
              Difference(
                List(kv.getOrElse("why", "created or updated")),
                List(
                  Action.Database(
                    List(
                      SqlChange.EnsureUser(
                        d.user,
                        d.hosts,
                        d.password.reveal,
                        d.privileges
                      )
                    ),
                    sqlUserScript(d)
                  )
                ),
                Nil
              )
            )
          case _ => Left(s"unexpected state: ${kv.mkString(" ")}")
      case Observed.Facts(kv) if d.present =>
        kv.get("login") match
          case Some("yes") => Right(NoDifference)
          case Some("no")  =>
            Right(
              Difference(
                List("created or updated"),
                List(
                  Action.Database(
                    List(
                      SqlChange.Ensure(
                        d.databases,
                        d.charset,
                        d.collation,
                        d.user,
                        d.password.reveal
                      )
                    ),
                    sqlEnsureScript(d)
                  )
                ),
                Nil
              )
            )
          case _ => Left(s"unexpected state: ${kv.mkString(" ")}")
      case Observed.Facts(kv) =>
        kv.get("exists") match
          case Some("no")  => Right(NoDifference)
          case Some("yes") =>
            Right(
              Difference(
                List("removed"),
                List(
                  Action.Database(
                    List(SqlChange.Drop(d.databases, d.user)),
                    sqlDropScript(d)
                  )
                ),
                Nil
              )
            )
          case _ => Left("MariaDB cannot be queried on this node")
      case other => Left(s"unexpected state: $other")

  private def compareUser(
      u: ApplyResource.User,
      seen: Observed
  ): Either[String, Difference] =
    val n = quote(u.name)
    seen match
      case Observed.Absent if !u.present => Right(NoDifference)
      case Observed.Absent               =>
        val flags = List(
          Option.when(u.uid >= 0)(s"-u ${u.uid}"),
          Option.when(u.group.nonEmpty)(s"-g ${quote(u.group)}"),
          Option.when(u.groups.nonEmpty)(
            s"-G ${quote(u.groups.mkString(","))}"
          ),
          Option.when(u.home.nonEmpty)(s"-d ${quote(u.home)}"),
          Option.when(!u.system || u.home.nonEmpty)("-m"),
          Option.when(u.shell.nonEmpty)(s"-s ${quote(u.shell)}"),
          Option.when(u.system)("-r")
        ).flatten
        accessOf(
          List("created"),
          List(
            List(
              AccessChange.CreateUser(
                u.name,
                if u.uid >= 0 then u.uid.toString else "",
                u.group,
                u.groups,
                u.home,
                u.shell,
                u.system,
                !u.system || u.home.nonEmpty
              )
            ) -> (("useradd" :: flags) :+ n).mkString(" ")
          )
        )
      case _: Observed.Account if !u.present =>
        accessOf(
          List("removed"),
          List(List(AccessChange.DeleteUser(u.name)) -> s"userdel $n")
        )
      case Observed.Account(uid, group, groups, home, shell) =>
        val missing = u.groups.filterNot(groups.contains)
        val wanted = List(
          Option.when(u.uid >= 0 && u.uid != uid)(
            s"uid $uid -> ${u.uid}" -> s"-u ${u.uid}"
          ),
          Option.when(u.group.nonEmpty && u.group != group)(
            s"group $group -> ${u.group}" -> s"-g ${quote(u.group)}"
          ),
          Option.when(missing.nonEmpty)(
            s"added to ${missing.mkString(", ")}" -> s"-a -G ${quote(missing.mkString(","))}"
          ),
          Option.when(u.home.nonEmpty && u.home != home)(
            s"home $home -> ${u.home}" -> s"-d ${quote(u.home)}"
          ),
          Option.when(u.shell.nonEmpty && u.shell != shell)(
            s"shell $shell -> ${u.shell}" -> s"-s ${quote(u.shell)}"
          )
        ).flatten
        if wanted.isEmpty then Right(NoDifference)
        else
          accessOf(
            wanted.map(_._1),
            List(
              List(
                AccessChange.ModifyUser(
                  u.name,
                  if u.uid >= 0 && u.uid != uid then u.uid.toString else "",
                  if u.group.nonEmpty && u.group != group then u.group else "",
                  missing,
                  if u.home.nonEmpty && u.home != home then u.home else "",
                  if u.shell.nonEmpty && u.shell != shell then u.shell else ""
                )
              ) -> (("usermod" :: wanted.map(_._2)) :+ n).mkString(" ")
            )
          )
      case other => Left(s"unexpected state: $other")

  private def compareGroup(
      g: ApplyResource.Group,
      seen: Observed
  ): Either[String, Difference] =
    val n = quote(g.name)
    seen match
      case Observed.Absent if !g.present => Right(NoDifference)
      case Observed.Absent               =>
        val flags = List(
          Option.when(g.gid >= 0)(s"-g ${g.gid}"),
          Option.when(g.system)("-r")
        ).flatten
        accessOf(
          List("created"),
          List(
            List(
              AccessChange.CreateGroup(
                g.name,
                if g.gid >= 0 then g.gid.toString else "",
                g.system
              )
            ) -> (("groupadd" :: flags) :+ n).mkString(" ")
          )
        )
      case _: Observed.GroupEntry if !g.present =>
        accessOf(
          List("removed"),
          List(List(AccessChange.DeleteGroup(g.name)) -> s"groupdel $n")
        )
      case Observed.GroupEntry(gid) if g.gid >= 0 && g.gid != gid =>
        accessOf(
          List(s"gid $gid -> ${g.gid}"),
          List(
            List(AccessChange.ModifyGroup(g.name, g.gid.toString)) ->
              s"groupmod -g ${g.gid} $n"
          )
        )
      case _: Observed.GroupEntry => Right(NoDifference)
      case other                  => Left(s"unexpected state: $other")

  // ---- sysctl, kernel modules, lines, keys, mounts --------------------------

  private val Mode0644 = Integer.parseInt("644", 8)

  private def squash(s: String): String = s.trim.split("\\s+").mkString(" ")

  private def sysctlFile(key: String): String =
    s"/etc/sysctl.d/60-orphera-${key.replace('/', '.')}.conf"

  private def compareSysctl(
      v: ApplyResource.Sysctl,
      seen: Observed
  ): Either[String, Difference] =
    seen match
      case Observed.Facts(kv) =>
        // A key the node does not have yet (its module is not loaded) is a
        // change to make, not a failure: the module resource before it may
        // provide it, and if nothing does, `sysctl -w` fails when it runs.
        val present = kv.get("found").contains("yes")
        val now = if present then kv.getOrElse("runtime", "") else "(absent)"
        val text = s"${v.key} = ${squash(v.value)}"
        val live = !present || squash(now) != squash(v.value)
        val stored = v.persist && kv.getOrElse("persisted", "") != text
        val actions = List(
          Option.when(live)(
            Action.Typed(
              List(FileChange.SetSysctl(v.key, squash(v.value))),
              s"sysctl -w ${quote(s"${v.key}=${squash(v.value)}")}"
            )
          ),
          Option.when(stored)(
            Action.Write(
              sysctlFile(v.key),
              text + "\n",
              "",
              "",
              Mode0644,
              "",
              true
            )
          )
        ).flatten
        val changes = List(
          Option.when(live)(s"$now -> ${squash(v.value)}"),
          Option.when(stored)(s"persisted in ${sysctlFile(v.key)}")
        ).flatten
        if actions.isEmpty then Right(NoDifference)
        else Right(Difference(changes, actions, Nil))
      case other => Left(s"unexpected state: $other")

  private def compareModule(
      m: ApplyResource.KernelModule,
      seen: Observed
  ): Either[String, Difference] =
    seen match
      case Observed.Facts(kv) =>
        val file = s"/etc/modules-load.d/orphera-${m.name}.conf"
        val live = !kv.get("loaded").contains("yes")
        val stored = m.persist && kv.getOrElse("persisted", "") != m.name
        val actions = List(
          Option.when(live)(
            Action.Typed(
              List(FileChange.LoadModule(m.name)),
              s"modprobe ${quote(m.name)}"
            )
          ),
          Option.when(stored)(
            Action.Write(file, m.name + "\n", "", "", Mode0644, "", true)
          )
        ).flatten
        val changes = List(
          Option.when(live)("loaded"),
          Option.when(stored)(s"listed in $file")
        ).flatten
        if actions.isEmpty then Right(NoDifference)
        else Right(Difference(changes, actions, Nil))
      case other => Left(s"unexpected state: $other")

  // awk reads the line and pattern from the environment, so no quoting reaches the awk program.
  private def awkEdit(
      path: String,
      line: String,
      re: String,
      program: String
  ): String =
    val p = quote(path)
    s"t=$$(mktemp) && LN=${quote(line)} RE=${quote(re)} awk ${quote(program)} $p > \"$$t\" && cat \"$$t\" > $p; rc=$$?; rm -f \"$$t\"; [ $$rc -eq 0 ]"

  private val AwkPut =
    "BEGIN{l=ENVIRON[\"LN\"];r=ENVIRON[\"RE\"]} r!=\"\" && $0~r {if(!d){print l;d=1};next} {print} END{if(!d)print l}"
  private val AwkDrop =
    "BEGIN{l=ENVIRON[\"LN\"];r=ENVIRON[\"RE\"]} $0==l || (r!=\"\" && $0~r) {next} {print}"

  /** The lines of a file as awk reads them: split on newline only, the last one
    * with or without a newline after it.
    */
  private[orchestrator] def records(text: String): List[String] =
    if text.isEmpty then Nil
    else
      val parts = text.split("\n", -1).toList
      if text.endsWith("\n") then parts.dropRight(1) else parts

  /** The text a line resource makes of `content`, as the awk programs do: with
    * `present`, the line replaces the first line that matches (the other
    * matches go) or is added at the end; otherwise the line and every match are
    * dropped.
    */
  private[orchestrator] def editedText(
      l: ApplyResource.LineInFile,
      content: String
  ): String =
    val re = Option.when(l.matching.nonEmpty)(
      java.util.regex.Pattern.compile(l.matching)
    )
    def hit(x: String): Boolean = re.exists(_.matcher(x).find())
    val lines = records(content)
    val out =
      if l.present then
        val (done, kept) =
          lines.foldLeft((false, List.empty[String])) { case ((d, acc), x) =>
            if hit(x) then (true, if d then acc else acc :+ l.line)
            else (d, acc :+ x)
          }
        if done then kept else kept :+ l.line
      else lines.filterNot(x => x == l.line || hit(x))
    if out.isEmpty then "" else out.mkString("", "\n", "\n")

  // The agent read the file's text: the edit is made there as a typed change
  // (guarded by the hash of what was read), with the awk script as the
  // fallback for an agent that cannot. Without the text, only the script.
  private def lineEdit(
      l: ApplyResource.LineInFile,
      kv: Map[String, String],
      changes: List[String],
      script: String
  ): Either[String, Difference] =
    kv.get("content") match
      case Some(content) =>
        val expected =
          if kv.get("exists").contains("yes") then sha256(content) else ""
        Right(
          Difference(
            changes,
            List(
              Action.Typed(
                List(
                  FileChange.ReplaceText(
                    l.path,
                    editedText(l, content),
                    expected,
                    "0644"
                  )
                ),
                script
              )
            ),
            Nil
          )
        )
      case None => shellOf(changes, script)

  private def compareLine(
      l: ApplyResource.LineInFile,
      seen: Observed
  ): Either[String, Difference] =
    seen match
      case Observed.Facts(kv) =>
        val exists = kv.get("exists").contains("yes")
        val exact = kv.get("exact").flatMap(_.toIntOption).getOrElse(0)
        val matches = kv.get("matches").flatMap(_.toIntOption).getOrElse(0)
        if l.present then
          if exact >= 1 && matches <= exact then Right(NoDifference)
          else
            val create = if exists then "" else s"touch -- ${quote(l.path)} && "
            val what =
              if matches > 0 && l.matching.nonEmpty then "replaced" else "added"
            lineEdit(
              l,
              kv,
              List(s"line $what"),
              create + awkEdit(l.path, l.line, l.matching, AwkPut)
            )
        else if !exists || exact + matches == 0 then Right(NoDifference)
        else
          lineEdit(
            l,
            kv,
            List(s"${math.max(exact, matches)} line(s) removed"),
            awkEdit(l.path, l.line, l.matching, AwkDrop)
          )
      case other => Left(s"unexpected state: $other")

  private def compareKey(
      k: ApplyResource.AuthorizedKey,
      seen: Observed
  ): Either[String, Difference] =
    seen match
      case Observed.Facts(kv)
          if !kv.get("exists").contains("yes") && !k.present =>
        Right(NoDifference)
      case Observed.Facts(kv) =>
        // A user that does not exist yet is not a failure when the key is to
        // be added: the user resource before it makes it (check mode reads
        // before that happens), and if nothing does, the script says so.
        val count = kv.get("count").flatMap(_.toIntOption).getOrElse(0)
        val u = quote(k.user)
        val file = "\"$h/.ssh/authorized_keys\""
        val home = s"h=$$(getent passwd $u | cut -d: -f6); g=$$(id -gn $u)"
        if k.present then
          if count >= 1 then Right(NoDifference)
          else
            accessOf(
              List("key added"),
              List(
                List(AccessChange.AddAuthorizedKey(k.user, k.key.trim)) ->
                  (s"""$home; [ -n "$$h" ] || { echo "user ${k.user} does not exist" >&2; exit 1; }; """ +
                    s"""mkdir -p "$$h/.ssh" && chmod 700 "$$h/.ssh" && touch $file && chmod 600 $file && """ +
                    s"""{ [ -z "$$(tail -c1 $file)" ] || echo >> $file; } && printf '%s\\n' ${quote(
                        k.key.trim
                      )} >> $file && """ +
                    s"""chown $u:"$$g" "$$h/.ssh" $file""")
              )
            )
        else if count == 0 || !kv.get("exists").contains("yes") then
          Right(NoDifference)
        else
          accessOf(
            List("key removed"),
            List(
              List(AccessChange.RemoveAuthorizedKey(k.user, k.keyId)) ->
                s"""$home; f=$file; t=$$(mktemp) && K=${quote(
                    k.keyId
                  )} awk ${quote(
                    "$1\" \"$2==ENVIRON[\"K\"]{next}{print}"
                  )} "$$f" > "$$t" && cat "$$t" > "$$f"; rc=$$?; rm -f "$$t"; [ $$rc -eq 0 ]"""
            )
          )
      case other => Left(s"unexpected state: $other")

  // The lines of an /etc/fstab text, as awk reads them.
  private def fstabLines(text: String): List[String] =
    if text.isEmpty then Nil else text.stripSuffix("\n").split("\n", -1).toList

  private def fstabMatches(line: String, path: String): Boolean =
    val f = line.trim.split("\\s+").toList
    f.size >= 2 && !f.lift(0).exists(_.startsWith("#")) && f
      .lift(1)
      .contains(path)

  /** The fstab with `path`'s entry set to `entry` (the first match replaced,
    * any others dropped, or appended when there is none), or, with `entry`
    * None, without it: what the awk programs of the script do.
    */
  private[orchestrator] def fstabEdited(
      text: String,
      path: String,
      entry: Option[String]
  ): String =
    val lines = fstabLines(text)
    val kept = entry match
      case None    => lines.filterNot(fstabMatches(_, path))
      case Some(e) =>
        val (before, rest) = lines.span(!fstabMatches(_, path))
        if rest.isEmpty then before :+ e
        else (before :+ e) ++ rest.drop(1).filterNot(fstabMatches(_, path))
    if kept.isEmpty then "" else kept.mkString("", "\n", "\n")

  private def compareMount(
      m: ApplyResource.Mount,
      seen: Observed
  ): Either[String, Difference] =
    seen match
      case Observed.Facts(kv) =>
        val inFstab = kv.get("fstab").contains("yes")
        val isMounted = kv.get("mounted").contains("yes")
        val fstabText = kv.get("fstab_text").filter(_.nonEmpty)
        val p = quote(m.path)
        val entry = s"${m.device} ${m.path} ${m.fstype} ${m.options} 0 0"
        val awkSet =
          "BEGIN{p=ENVIRON[\"P\"];l=ENVIRON[\"LN\"]} $1!~/^#/ && $2==p {if(!d){print l;d=1};next} {print} END{if(!d)print l}"
        val awkDel = "BEGIN{p=ENVIRON[\"P\"]} $1!~/^#/ && $2==p {next} {print}"
        def fstabEdit(program: String): String =
          s"t=$$(mktemp) && P=$p LN=${quote(entry)} awk ${quote(program)} /etc/fstab > \"$$t\" && cat \"$$t\" > /etc/fstab; rc=$$?; rm -f \"$$t\"; [ $$rc -eq 0 ]"
        // The agent replaces the file only if it is still the text read; with
        // no text read (a Scala agent, a large file) the script edits it.
        def fstabAction(wanted: Option[String], program: String): Action =
          fstabText match
            case Some(text) =>
              Action.Access(
                List(
                  AccessChange.ReplaceFstab(
                    fstabEdited(text, m.path, wanted),
                    sha256(text)
                  )
                ),
                fstabEdit(program)
              )
            case None => Action.Shell(fstabEdit(program))
        def done(parts: List[(String, Action)]) =
          if parts.isEmpty then Right(NoDifference)
          else Right(Difference(parts.map(_._1), parts.map(_._2), Nil))
        if !m.present then
          done(
            List(
              Option.when(isMounted)(
                (
                  "unmounted",
                  Action.Access(
                    List(AccessChange.Unmount(m.path)),
                    s"umount $p"
                  )
                )
              ),
              Option.when(inFstab)(
                ("removed from fstab", fstabAction(None, awkDel))
              )
            ).flatten
          )
        else
          val same =
            kv.getOrElse("dev", "") == m.device &&
              kv.getOrElse("fstype", "") == m.fstype &&
              kv.getOrElse("opts", "") == m.options
          val fstabPart =
            Option.when(!inFstab || !same)(
              (
                if inFstab then "fstab entry changed" else "added to fstab",
                fstabAction(Some(entry), awkSet)
              )
            )
          val mountPart = m.mounted match
            case Some(true) if !isMounted =>
              Some(
                (
                  "mounted",
                  Action.Access(
                    List(AccessChange.MountPath(m.path, true)),
                    s"mkdir -p -- $p && mount $p"
                  )
                )
              )
            case Some(true) if isMounted && inFstab && !same =>
              Some(
                (
                  "remounted",
                  Action.Access(
                    List(AccessChange.Remount(m.path)),
                    s"mount -o remount $p"
                  )
                )
              )
            case Some(false) if isMounted =>
              Some(
                (
                  "unmounted",
                  Action.Access(
                    List(AccessChange.Unmount(m.path)),
                    s"umount $p"
                  )
                )
              )
            case _ => None
          done(List(fstabPart, mountPart).flatten)
      case other => Left(s"unexpected state: $other")

  /** The NID suffix of a network: `tcp0` is `@tcp`, `tcp1` is `@tcp1`. */
  private[orchestrator] def nidOf(net: String, ip: String): String =
    s"$ip@${
        if net.endsWith("0") && net.length == 4 then net.dropRight(1) else net
      }"

  private val LnetModprobeFile = "/etc/modprobe.d/lustre.conf"
  private val LnetPort = 988

  private def compareLnet(
      n: ApplyResource.LnetConfig,
      seen: Observed
  ): Either[String, Difference] =
    seen match
      case Observed.Facts(kv) =>
        val iface = kv.getOrElse("iface", "")
        if iface.isEmpty then Left(s"no interface has ${n.ip}")
        else if !iface.matches("[A-Za-z0-9_.:@-]+") then
          Left(s"the interface name '$iface' is not one this resource accepts")
        else
          val nid = nidOf(n.net, n.ip)
          val wantedOptions = s"""options lnet networks="${n.net}($iface)""""
          val optionsOk = kv.get("options").contains("yes")
          val running = kv.getOrElse("nids", "").split(",").contains(nid)
          val saved = kv.get("saved").contains("yes")
          val enabled = kv.getOrElse("enabled", "na")
          val fw = kv.getOrElse("firewall", "na")
          val ufw = kv.getOrElse("ufw", "na")
          val parts = List(
            Option.when(!optionsOk)(
              (
                s"options written to $LnetModprobeFile",
                Action.Write(
                  LnetModprobeFile,
                  wantedOptions + "\n",
                  "",
                  "",
                  Mode0644,
                  "",
                  true
                )
              )
            ),
            Option.when(!running)(
              (
                s"$nid added on $iface",
                Action.Shell(
                  s"""set -e
                     |modprobe lnet
                     |lnetctl lnet configure 2>/dev/null || true
                     |lnetctl net del --net ${quote(n.net)} 2>/dev/null || true
                     |lnetctl net add --net ${quote(n.net)} --if ${quote(iface)}
                     |lctl list_nids | grep -qx ${quote(nid)}""".stripMargin
                )
              )
            ),
            Option.when(!running || !saved)(
              (
                "running configuration saved to /etc/lnet.conf",
                Action.Shell(
                  "set -e; lnetctl export --backup > /etc/lnet.conf.new && mv /etc/lnet.conf.new /etc/lnet.conf"
                )
              )
            ),
            Option.when(enabled == "no")(
              (
                "lnet.service enabled",
                Action.Shell("systemctl enable -q lnet.service")
              )
            ),
            Option.when(n.openPort && fw == "no")(
              (
                s"port $LnetPort/tcp opened in firewalld",
                Action.Shell(
                  s"firewall-cmd -q --permanent --add-port=$LnetPort/tcp && firewall-cmd -q --reload"
                )
              )
            ),
            Option.when(n.openPort && ufw == "no")(
              (
                s"port $LnetPort/tcp opened in ufw",
                Action.Shell(s"ufw allow $LnetPort/tcp >/dev/null")
              )
            )
          ).flatten
          if parts.isEmpty then Right(NoDifference)
          else Right(Difference(parts.map(_._1), parts.map(_._2), Nil))
      case other => Left(s"unexpected state: $other")

  private def compareLustreMount(
      m: ApplyResource.LustreMount,
      seen: Observed
  ): Either[String, Difference] =
    seen match
      case Observed.Facts(kv) =>
        val state = kv.getOrElse("mounted", "")
        val alive = kv.get("alive").contains("yes")
        val p = quote(m.path)
        val detach = s"umount -l $p"
        if !m.present then
          state match
            case "yes" =>
              Right(
                Difference(
                  List(if alive then "unmounted" else "dead mount detached"),
                  List(Action.Shell(if alive then s"umount $p" else detach)),
                  Nil
                )
              )
            case "no" | "other" => Right(NoDifference)
            case _ => Left(s"unexpected state: ${kv.mkString(" ")}")
        else
          val source = s"${m.mgsNid}:/${m.fsName}"
          val opts =
            if m.options.isEmpty then "" else s"-o ${quote(m.options)} "
          val mountIt =
            s"mkdir -p -- $p && mount -t lustre $opts${quote(source)} $p"
          state match
            case "other" =>
              Left(
                s"${m.path} is a mount point of something that is not Lustre: not changed"
              )
            case "yes" if kv.getOrElse("source", "") != source =>
              Left(
                s"${m.path} is mounted from ${kv.getOrElse("source", "")}, not $source: not changed (unmount it first)"
              )
            case "yes" if alive => Right(NoDifference)
            case "yes"          =>
              Right(
                Difference(
                  List("dead mount detached and mounted again"),
                  List(Action.Shell(s"$detach && $mountIt")),
                  Nil
                )
              )
            case "no" =>
              Right(
                Difference(List("mounted"), List(Action.Shell(mountIt)), Nil)
              )
            case _ => Left(s"unexpected state: ${kv.mkString(" ")}")
      case other => Left(s"unexpected state: $other")

  /** The label `mkfs.lustre` gives a target, and the form it has before the
    * target has registered with the MGS.
    */
  private[orchestrator] def targetLabels(
      t: ApplyResource.LustreTarget
  ): List[String] =
    if t.role == "mgt" then List("MGS")
    else
      val kind = if t.role.startsWith("mdt") then "MDT" else "OST"
      val n = f"${t.role.drop(3).toInt}%04x"
      List(s"${t.fsName}-$kind$n", s"${t.fsName}:$kind$n")

  private def wantLabel(t: ApplyResource.LustreTarget): String =
    targetLabels(t).headOption.getOrElse("")

  private[orchestrator] def mkfsArgs(t: ApplyResource.LustreTarget): String =
    if t.role == "mgt" then "--mgs"
    else
      val kind = if t.role.startsWith("mdt") then "--mdt" else "--ost"
      s"--fsname=${t.fsName} $kind --index=${t.role.drop(3).toInt} --mgsnode=${quote(t.mgsNid)}"

  private def compareLustreTarget(
      t: ApplyResource.LustreTarget,
      seen: Observed
  ): Either[String, Difference] =
    seen match
      case Observed.Facts(kv) =>
        val dev = quote(t.device)
        val mp = quote(t.path)
        val label = kv.getOrElse("label", "-")
        val sigs = kv.getOrElse("sigs", "-")
        val mountIt = s"mkdir -p -- $mp && mount -t lustre $dev $mp"
        val mounted = kv.getOrElse("mounted", "")
        val resolved = kv.getOrElse("resolved", "")
        val wipe = s"wipefs -a -q $dev; rmdir -- $mp 2>/dev/null || true"
        if kv.get("device").contains("no") then
          Left(s"${t.device} is not a block device: nothing done")
        else if !t.present then
          if mounted == "other" then
            Left(
              s"${t.path} is a mount point of something that is not Lustre: not changed"
            )
          else if mounted == "yes" && kv.getOrElse("source", "") != resolved
          then
            Left(
              s"${t.path} is mounted from ${kv.getOrElse("source", "")}, not ${t.device} ($resolved): not changed"
            )
          else if mounted == "yes" then
            Right(
              Difference(
                List("unmounted", "wiped"),
                List(
                  Action.Shell(
                    s"(umount $mp || umount -f $mp) && $wipe"
                  )
                ),
                Nil
              )
            )
          else if mounted != "no" then
            Left(s"unexpected state: ${kv.mkString(" ")}")
          else if kv.get("busy").contains("yes") then
            Left(
              s"${t.device} ($resolved) is mounted elsewhere: not wiped"
            )
          else if sigs == "-" then Right(NoDifference)
          else Right(Difference(List("wiped"), List(Action.Shell(wipe)), Nil))
        else if mounted == "other" then
          Left(
            s"${t.path} is a mount point of something that is not Lustre: not changed"
          )
        else if mounted == "yes" && kv.getOrElse("source", "") != resolved then
          Left(
            s"${t.path} is mounted from ${kv.getOrElse("source", "")}, not ${t.device} ($resolved): not changed"
          )
        else if mounted == "yes" then
          if targetLabels(t).contains(label) then Right(NoDifference)
          else
            Left(
              s"${t.device} is mounted at ${t.path} but is labelled '$label', not ${wantLabel(t)}: not changed"
            )
        else if mounted != "no" then
          Left(s"unexpected state: ${kv.mkString(" ")}")
        else if targetLabels(t).contains(label) then
          Right(Difference(List("mounted"), List(Action.Shell(mountIt)), Nil))
        else if sigs != "-" then
          Left(
            s"${t.device} already holds ${sigs.stripSuffix(",")} (label '${
                if label == "-" then "" else label
              }'), not ${wantLabel(t)}: not formatted. Wipe it first (lustre_teardown.scala wipes the listed disks)"
          )
        else
          Right(
            Difference(
              List(s"formatted (${wantLabel(t)})", "mounted"),
              List(
                Action.Shell(
                  s"mkfs.lustre ${mkfsArgs(t)} $dev && $mountIt"
                )
              ),
              Nil
            )
          )
      case other => Left(s"unexpected state: $other")

  /** Applies `plan` to `target` (with `check`: only reads and compares),
    * printing each resource's line through `say`, and returns the report. A
    * resource whose `after` or notifying resource failed is skipped; with
    * `stopOnFailure`, everything after the first failure is.
    */
  def run(
      plan: ApplyPlan,
      target: ApplyTarget,
      check: Boolean,
      say: String => IO[Unit],
      stopOnFailure: Boolean = false
  ): IO[ApplyReport] =
    val rs = plan.resources
    val width = rs.map(_.id.length).foldLeft(0)(_ max _) min 60
    def line(id: String, text: String): IO[Unit] = say(
      s"${id.padTo(width, ' ')}  $text"
    )

    for
      // The wanted content of each file: (text, secret), or why it cannot be had.
      contents <- rs.zipWithIndex.toList
        .traverse {
          case (f: ApplyResource.File, i) =>
            (f.content match
              case Some(ApplyResource.Content.Text(t))   => IO.pure((t, false))
              case Some(ApplyResource.Content.Hidden(s)) =>
                IO.pure((s.reveal, true))
              case Some(ApplyResource.Content.Source(p, vars)) =>
                target.source(p, vars).map((_, false))
              case Some(ApplyResource.Content.Template(t, vars, hidden)) =>
                target.render(t, vars).map((_, hidden))
              case Some(ApplyResource.Content.OnNode(_)) =>
                IO.pure(("", false)) // read on the node, never here
              case None => IO.pure(("", false))
            ).attempt.map(e =>
              i -> e
                .leftMap(err => Option(err.getMessage).getOrElse(err.toString))
            )
          case (_, i) => IO.pure(i -> Right(("", false)))
        }
        .map(_.toMap)
      observable = rs.zipWithIndex.toList
        .filter {
          case (c: ApplyResource.Command, _) => c.guarded
          case _                             => true
        }
        .map(_.swap)
      observableIds = observable.map(_._1).toSet
      seenOrError <- target.observe(observable).attempt
      // Notifications an earlier run owed and did not deliver (a file changed, but the unit it
      // restarts was skipped because something before it failed): delivered now, so a change
      // that is already on the node is not left without its restart.
      before <- target
        .pendingNotices(plan.name)
        .attempt
        .map(_.getOrElse(Set.empty[String]))
      owedEarlier = (i: Int) =>
        plan.notifiers(i).nonEmpty && before.contains(rs(i).id)
      outcomes <- Ref.of[IO, Map[Int, ApplyOutcome]](Map.empty)
      _ <- plan.order.toList.traverse_ { i =>
        val r = rs(i)
        def finish(o: ApplyOutcome): IO[Unit] =
          outcomes.update(_ + (i -> o)) >> (o match
            case ApplyOutcome.Unchanged(note) =>
              line(
                r.id,
                if note.isEmpty then "unchanged" else s"unchanged ($note)"
              )
            case ApplyOutcome.NotNotified          => line(r.id, "not notified")
            case ApplyOutcome.WouldChange(ch, det) =>
              line(
                r.id,
                describe(r, ch, would = true, plan, i, owedEarlier(i))
              ) >> det
                .traverse_(d => say(s"  $d"))
            case ApplyOutcome.Changed(ch, det) =>
              line(
                r.id,
                describe(r, ch, would = false, plan, i, owedEarlier(i))
              ) >> det
                .traverse_(d => say(s"  $d"))
            case ApplyOutcome.Skipped(reason) => line(r.id, s"skipped: $reason")
            case ApplyOutcome.Failed(error)   => line(r.id, s"FAILED: $error"))
        outcomes.get.flatMap { done =>
          def badly(j: Int): Boolean = done.get(j).exists {
            case _: ApplyOutcome.Failed  => true
            case ApplyOutcome.Skipped(_) => true
            case _                       => false
          }
          val firstFailure = done.collectFirst {
            case (j, _: ApplyOutcome.Failed) => rs(j).id
          }
          val blocker =
            (plan.needs(i) ++ plan.notifiers(i)).toList.sorted.find(badly)
          if stopOnFailure && firstFailure.isDefined then
            finish(
              ApplyOutcome.Skipped(
                s"stopped after ${firstFailure.getOrElse("")} failed"
              )
            )
          else
            blocker match
              case Some(j) =>
                val why = done(j) match
                  case _: ApplyOutcome.Failed => "failed"
                  case _                      => "was skipped"
                finish(ApplyOutcome.Skipped(s"${rs(j).id} $why"))
              case None =>
                val notifiedBy = plan
                  .notifiers(i)
                  .toList
                  .sorted
                  .filter(j =>
                    done.get(j).exists {
                      case _: ApplyOutcome.Changed |
                          _: ApplyOutcome.WouldChange =>
                        true
                      case _ => false
                    }
                  )
                val notifiedIds =
                  notifiedBy.map(rs(_).id) ++
                    Option.when(owedEarlier(i))(EarlierRun)
                r match
                  case c: ApplyResource.Command
                      if c.onChangeOnly && notifiedIds.isEmpty =>
                    finish(ApplyOutcome.NotNotified)
                  case _: ApplyResource.SystemdReload if notifiedIds.isEmpty =>
                    finish(ApplyOutcome.NotNotified)
                  case _ =>
                    // After a real change, what the node holds may have moved (a package brings a unit,
                    // a user owns a file): read this resource again rather than trust the first read.
                    val again =
                      !check && observableIds(i) && done.values.exists {
                        case _: ApplyOutcome.Changed => true
                        case _                       => false
                      }
                    def from(
                        m: Either[Throwable, Map[Int, Observed]]
                    ): Either[String, Observed] = m match
                      case Left(err) =>
                        Left(
                          s"could not read the node: ${Option(err.getMessage).getOrElse(err.toString)}"
                        )
                      case Right(found) =>
                        found.get(i).toRight("the node did not say")
                    val isGate = r match
                      case c: ApplyResource.Command => c.gate
                      case _                        => false
                    val seenIO: IO[Either[String, Observed]] = r match
                      case c: ApplyResource.Command if !c.guarded =>
                        IO.pure(Right(Observed.Guard(needed = true, "")))
                      case _: ApplyResource.SystemdReload =>
                        IO.pure(Right(Observed.Facts(Map.empty)))
                      case _ if again =>
                        target.observe(List(i -> r)).attempt.map(from)
                      case _ => IO.pure(from(seenOrError))
                    seenIO.flatMap(seen =>
                      (seen, contents(i)) match
                        case (Left(e), _) => finish(ApplyOutcome.Failed(e))
                        case (_, Left(e)) =>
                          finish(ApplyOutcome.Failed(s"its content: $e"))
                        case (Right(Observed.Guard(needed, note)), _)
                            if isGate =>
                          finish(
                            if needed then ApplyOutcome.Unchanged("")
                            else
                              ApplyOutcome.Skipped(
                                s"not for this node (${note.trim})"
                              )
                          )
                        case (Right(Observed.Guard(false, note)), _) =>
                          finish(ApplyOutcome.Unchanged(note))
                        case (Right(s), Right(content)) =>
                          val wanted = r match
                            case f: ApplyResource.File if f.content.nonEmpty =>
                              Some(content)
                            case _ => None
                          compare(
                            r,
                            s,
                            wanted,
                            target,
                            check,
                            notifiedIds
                          ).attempt.flatMap {
                            case Left(err) =>
                              finish(
                                ApplyOutcome.Failed(
                                  Option(err.getMessage).getOrElse(err.toString)
                                )
                              )
                            // A check cannot see what an earlier step will make: a copy whose source one of
                            // the resources it needs would change is reported as to be made, not as failed.
                            case Right(Left(e)) if check && (r match
                                  case f: ApplyResource.File =>
                                    onNodeSource(f).exists(p =>
                                      e == s"the source $p is not on the node"
                                    ) && plan
                                      .needs(i)
                                      .exists(j =>
                                        done.get(j).exists {
                                          case _: ApplyOutcome.WouldChange =>
                                            true
                                          case _ => false
                                        }
                                      )
                                  case _ => false) =>
                              finish(
                                ApplyOutcome.WouldChange(
                                  List(
                                    "created or updated (copied from a file an earlier step makes)"
                                  ),
                                  Nil
                                )
                              )
                            case Right(Left(e)) =>
                              finish(ApplyOutcome.Failed(e))
                            case Right(Right(d)) if d.changes.isEmpty =>
                              finish(ApplyOutcome.Unchanged(""))
                            case Right(Right(d)) if check =>
                              finish(
                                ApplyOutcome.WouldChange(d.changes, d.detail)
                              )
                            case Right(Right(d)) =>
                              val timeout =
                                r match
                                  case c: ApplyResource.Command     => c.timeout
                                  case _: ApplyResource.Package     => 900
                                  case _: ApplyResource.SqlDatabase => 300
                                  case _: ApplyResource.LustreMount => 300
                                  case _: ApplyResource.LustreTarget    => 1800
                                  case c: ApplyResource.ContainerImages =>
                                    c.timeout
                                  case k: ApplyResource.KeystoneEntries =>
                                    k.timeout
                                  case f: ApplyResource.OpenstackFlavor =>
                                    f.timeout
                                  case k: ApplyResource.OpenstackKeypair =>
                                    k.timeout
                                  case i: ApplyResource.OpenstackImage =>
                                    i.timeout
                                  case n: ApplyResource.IronicNode =>
                                    n.timeout
                                  case w: ApplyResource.WaitFor =>
                                    w.fallback.timeout
                                  case n: ApplyResource.OpenstackNetwork =>
                                    n.timeout
                                  case g: ApplyResource.OpenstackSecurityGroup =>
                                    g.timeout
                                  case _ => 120
                              d.actions
                                .traverse_ {
                                  case Action.Write(p, t, o, g, m, h, ow) =>
                                    target.writeText(p, t, o, g, m, h, ow)
                                  case Action.Shell(script) =>
                                    target.shell(r.id, script, timeout)
                                  case Action.Capture(script, spec, replace) =>
                                    captureSecrets(
                                      target,
                                      r.id,
                                      script,
                                      spec,
                                      replace,
                                      timeout
                                    )
                                  case Action.Typed(changes, fallback) =>
                                    target.typed(
                                      r.id,
                                      changes,
                                      fallback,
                                      timeout
                                    )
                                  case Action.Software(changes, fallback) =>
                                    target.software(
                                      r.id,
                                      changes,
                                      fallback,
                                      timeout
                                    )
                                  case Action.Containers(changes, fallback) =>
                                    target.containers(
                                      r.id,
                                      changes,
                                      fallback,
                                      timeout
                                    )
                                  case Action.Rabbit(changes, fallback) =>
                                    target.rabbit(
                                      r.id,
                                      changes,
                                      fallback,
                                      timeout
                                    )
                                  case Action.Keystone(changes, fallback) =>
                                    target.keystone(
                                      r.id,
                                      changes,
                                      fallback,
                                      timeout
                                    )
                                  case Action.Openstack(changes, fallback) =>
                                    target.openstack(
                                      r.id,
                                      changes,
                                      fallback,
                                      timeout
                                    )
                                  case Action.Ironic(node, steps) =>
                                    target.ironic(r.id, node, steps, timeout)
                                  case Action.Wait(w) =>
                                    target.waitFor(r.id, w)
                                  case Action.Certs(specs, fallback, t) =>
                                    target.certs(r.id, specs, fallback, t)
                                  case Action.Fetch(specs, fallback, t) =>
                                    target.fetch(r.id, specs, fallback, t)
                                  case Action.Database(changes, fallback) =>
                                    target.database(
                                      r.id,
                                      changes,
                                      fallback,
                                      timeout
                                    )
                                  case Action.Access(changes, fallback) =>
                                    target.access(
                                      r.id,
                                      changes,
                                      fallback,
                                      timeout
                                    )
                                }
                                .attempt
                                .flatMap {
                                  case Right(()) =>
                                    finish(
                                      ApplyOutcome.Changed(d.changes, d.detail)
                                    )
                                  case Left(err) =>
                                    finish(
                                      ApplyOutcome.Failed(
                                        Option(err.getMessage)
                                          .getOrElse(err.toString)
                                      )
                                    )
                                }
                          }
                    )
        }
      }
      done <- outcomes.get
      // Still owed: notified (by a change now, or by an earlier run) and not delivered.
      owed = plan.order.toList
        .filter { i =>
          val skippedOrFailed = done(i) match
            case ApplyOutcome.Skipped(_) | _: ApplyOutcome.Failed => true
            case _                                                => false
          skippedOrFailed && plan.notifiers(i).nonEmpty && (
            before.contains(rs(i).id) ||
              plan
                .notifiers(i)
                .exists(j =>
                  done.get(j).exists {
                    case _: ApplyOutcome.Changed => true
                    case _                       => false
                  }
                )
          )
        }
        .map(rs(_).id)
        .toSet
      _ <-
        if check || owed == before then IO.unit
        else
          target
            .keepPendingNotices(plan.name, owed)
            .handleErrorWith(e =>
              say(
                s"could not record the notifications still owed: ${Option(e.getMessage).getOrElse(e.toString)}"
              )
            )
      _ <-
        if check || owed.isEmpty then IO.unit
        else
          say(
            s"still owed a notification, delivered by the next run: ${owed.toList.sorted.mkString(", ")}"
          )
      report = ApplyReport(
        target.node,
        plan.name,
        check,
        plan.order.toList.map(i => ResourceResult(rs(i).id, done(i)))
      )
      _ <- say(report.summary)
    yield report

  /** What the lines say when the notification is one an earlier run owed. */
  private val EarlierRun = "an earlier run"

  private def describe(
      r: ApplyResource,
      changes: List[String],
      would: Boolean,
      plan: ApplyPlan,
      i: Int,
      earlier: Boolean
  ): String =
    r match
      case _: ApplyResource.Command =>
        val by = plan.notifiers(i).toList.sorted.map(plan.resources(_).id) ++
          Option.when(earlier)(EarlierRun)
        val verb = if would then "would run" else "ran"
        if by.isEmpty then verb else s"$verb (notified by ${by.mkString(", ")})"
      case _ =>
        s"${if would then "would change" else "changed"}: ${changes.mkString(", ")}"

  // ---- the shell side of a real node --------------------------------------

  private val Marker = "@@orphera-apply "

  /** One shell script that reports every resource's state, each after a marker
    * line, so that a node is read in one call.
    */
  def observeScript(resources: List[(Int, ApplyResource)]): String =
    def pathState(i: Int, path: String): String =
      s"""echo '$Marker$i'
         |p=${quote(path)}
         |if [ -L "$$p" ]; then echo type=link; echo "target=$$(readlink "$$p")"
         |elif [ -f "$$p" ]; then echo type=file; stat -c 'mode=%a owner=%U group=%G' "$$p"; echo "sha256=$$(sha256sum "$$p" | cut -d' ' -f1)"
         |elif [ -d "$$p" ]; then echo type=directory; stat -c 'mode=%a owner=%U group=%G' "$$p"
         |elif [ -e "$$p" ]; then echo type=other
         |else echo type=absent; fi""".stripMargin
    def guard(i: Int, c: ApplyResource.Command): String =
      val test =
        if c.onlyIf.nonEmpty then s"sh -c ${quote(c.onlyIf)} >/dev/null 2>&1"
        else if c.unless.nonEmpty then
          s"! sh -c ${quote(c.unless)} >/dev/null 2>&1"
        else s"[ ! -e ${quote(c.creates)} ]"
      s"""echo '$Marker$i'
         |if $test; then echo guard=yes; else echo guard=no; fi""".stripMargin
    def pkg(i: Int, p: ApplyResource.Package): String =
      val n = quote(p.name)
      s"""echo '$Marker$i'
         |if command -v dpkg-query >/dev/null 2>&1 && command -v apt-get >/dev/null 2>&1; then echo manager=apt
         |  s=$$(dpkg-query -W -f='$${db:Status-Abbrev}|$${Version}' $n 2>/dev/null)
         |  case "$$s" in ?i*) echo installed=yes; echo "versions=$${s#*|}";; *) echo installed=no;; esac
         |elif command -v rpm >/dev/null 2>&1; then echo manager=dnf
         |  if v=$$(rpm -q --qf '%{VERSION}-%{RELEASE} ' $n 2>/dev/null); then echo installed=yes; echo "versions=$$(echo $$v | tr ' ' ',')"; else echo installed=no; fi
         |else echo manager=none; fi""".stripMargin
    def unit(i: Int, u: ApplyResource.Service): String =
      val n = quote(u.unit)
      s"""echo '$Marker$i'
         |e=$$(systemctl is-enabled $n 2>/dev/null); [ -n "$$e" ] || e=not-found
         |if [ "$$e" = not-found ] && systemctl cat $n >/dev/null 2>&1; then e=static; fi
         |echo "enabled=$$e"; echo "active=$$(systemctl is-active $n 2>/dev/null)"""".stripMargin
    def user(i: Int, u: ApplyResource.User): String =
      val n = quote(u.name)
      s"""echo '$Marker$i'
         |if e=$$(getent passwd $n); then echo exists=yes
         |  echo "uid=$$(echo "$$e" | cut -d: -f3)"; echo "home=$$(echo "$$e" | cut -d: -f6)"; echo "shell=$$(echo "$$e" | cut -d: -f7)"
         |  echo "group=$$(id -gn $n)"; echo "groups=$$(id -Gn $n | tr ' ' ',')"
         |else echo exists=no; fi""".stripMargin
    def group(i: Int, g: ApplyResource.Group): String =
      val n = quote(g.name)
      s"""echo '$Marker$i'
         |if e=$$(getent group $n); then echo exists=yes; echo "gid=$$(echo "$$e" | cut -d: -f3)"; else echo exists=no; fi""".stripMargin
    def sysctlObs(i: Int, v: ApplyResource.Sysctl): String =
      val k = quote(v.key)
      s"""echo '$Marker$i'
         |if x=$$(sysctl -n $k 2>/dev/null); then echo found=yes; echo "runtime=$$(echo $$x | tr -s '[:space:]' ' ')"; else echo found=no; fi
         |echo "persisted=$$(head -n1 ${quote(
          sysctlFile(v.key)
        )} 2>/dev/null)"""".stripMargin
    def moduleObs(i: Int, m: ApplyResource.KernelModule): String =
      val sys = quote(s"/sys/module/${m.name.replace('-', '_')}")
      s"""echo '$Marker$i'
         |if [ -d $sys ]; then echo loaded=yes; else echo loaded=no; fi
         |echo "persisted=$$(head -n1 ${quote(
          s"/etc/modules-load.d/orphera-${m.name}.conf"
        )} 2>/dev/null)"""".stripMargin
    def lineObs(i: Int, l: ApplyResource.LineInFile): String =
      s"""echo '$Marker$i'
         |if [ -f ${quote(l.path)} ]; then echo exists=yes
         |  LN=${quote(l.line)} RE=${quote(
          l.matching
        )} awk 'BEGIN{l=ENVIRON["LN"];r=ENVIRON["RE"]} $$0==l{e++} r!="" && $$0~r{m++} END{print "exact=" (e+0); print "matches=" (m+0)}' ${quote(
          l.path
        )}
         |else echo exists=no; fi""".stripMargin
    def keyObs(i: Int, k: ApplyResource.AuthorizedKey): String =
      val u = quote(k.user)
      s"""echo '$Marker$i'
         |if e=$$(getent passwd $u); then echo exists=yes; h=$$(echo "$$e" | cut -d: -f6)
         |  if [ -f "$$h/.ssh/authorized_keys" ]; then K=${quote(
          k.keyId
        )} awk '$$1" "$$2==ENVIRON["K"]{c++} END{print "count=" (c+0)}' "$$h/.ssh/authorized_keys"; else echo count=0; fi
         |else echo exists=no; fi""".stripMargin
    def mountObs(i: Int, m: ApplyResource.Mount): String =
      s"""echo '$Marker$i'
         |echo fstab=no
         |P=${quote(
          m.path
        )} awk '$$1!~/^#/ && $$2==ENVIRON["P"]{print "fstab=yes"; print "dev=" $$1; print "fstype=" $$3; print "opts=" $$4; exit}' /etc/fstab 2>/dev/null
         |if mountpoint -q ${quote(
          m.path
        )} 2>/dev/null; then echo mounted=yes; else echo mounted=no; fi""".stripMargin
    // What lnetctl export writes for a network is `net type: tcp` (`tcp1` for tcp1) and its interfaces by
    // name, not the address, so the saved file is read for those two lines.
    def lnetObs(i: Int, n: ApplyResource.LnetConfig): String =
      val nidType = nidOf(n.net, n.ip).dropWhile(_ != '@').drop(1)
      s"""echo '$Marker$i'
         |IF=$$(ip -o -4 addr show 2>/dev/null | awk -v ip=${quote(
          n.ip
        )} '{ split($$4, a, "/"); if (a[1] == ip) print $$2 }' | head -1)
         |echo "iface=$$IF"
         |echo "nids=$$(lctl list_nids 2>/dev/null | tr '\\n' ',')"
         |W=$$(printf 'options lnet networks="%s(%s)"' ${quote(n.net)} "$$IF")
         |if [ -n "$$IF" ] && [ "$$(cat $LnetModprobeFile 2>/dev/null)" = "$$W" ]; then echo options=yes; else echo options=no; fi
         |if [ -n "$$IF" ] && grep -qE ${quote(
          s"net type: $nidType *$$"
        )} /etc/lnet.conf 2>/dev/null && grep -qE "^ +[0-9]+: $$IF *$$" /etc/lnet.conf 2>/dev/null; then echo saved=yes; else echo saved=no; fi
         |if ! systemctl cat lnet.service >/dev/null 2>&1; then echo enabled=na
         |elif systemctl is-enabled -q lnet.service 2>/dev/null; then echo enabled=yes; else echo enabled=no; fi
         |if systemctl is-active -q firewalld 2>/dev/null; then
         |  if firewall-cmd --permanent --query-port=$LnetPort/tcp >/dev/null 2>&1; then echo firewall=yes; else echo firewall=no; fi
         |else echo firewall=na; fi
         |if command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | grep -q '^Status: active'; then
         |  if ufw status | grep -qE '^$LnetPort/tcp +ALLOW'; then echo ufw=yes; else echo ufw=no; fi
         |else echo ufw=na; fi""".stripMargin
    def lustreMountObs(i: Int, m: ApplyResource.LustreMount): String =
      val p = quote(m.path)
      s"""echo '$Marker$i'
         |P=$p
         |M=$$(grep -F " $$P lustre " /proc/mounts 2>/dev/null | head -1)
         |if [ -n "$$M" ]; then
         |  echo mounted=yes
         |  echo "source=$${M%% *}"
         |  if timeout 15 stat -t "$$P" >/dev/null 2>&1; then echo alive=yes; else echo alive=no; fi
         |elif mountpoint -q "$$P" 2>/dev/null; then echo mounted=other
         |else echo mounted=no; fi""".stripMargin
    def lustreTargetObs(i: Int, t: ApplyResource.LustreTarget): String =
      val d = quote(t.device)
      val p = quote(t.path)
      s"""echo '$Marker$i'
         |D=$d
         |P=$p
         |R=$$(readlink -f "$$D" 2>/dev/null)
         |echo "resolved=$$R"
         |if [ -b "$$R" ]; then echo device=yes; else echo device=no; fi
         |L=$$(blkid -p -s LABEL -o value "$$D" 2>/dev/null || true)
         |echo "label=$${L:--}"
         |S=$$(wipefs --noheadings -O TYPE "$$D" 2>/dev/null | tr -d ' ' | tr '\\n' ',' || true)
         |echo "sigs=$${S:--}"
         |M=$$(grep -F " $$P lustre " /proc/mounts 2>/dev/null | head -1)
         |if [ -n "$$M" ]; then
         |  echo mounted=yes
         |  echo "source=$$(readlink -f "$${M%% *}")"
         |elif mountpoint -q "$$P" 2>/dev/null; then echo mounted=other
         |else
         |  echo mounted=no
         |  if [ -n "$$R" ] && grep -q "^$$R " /proc/mounts 2>/dev/null; then echo busy=yes; else echo busy=no; fi
         |fi""".stripMargin
    def sqlObs(i: Int, d: ApplyResource.SqlDatabase): String =
      if d.userOnly && d.present then
        val checks = d.hosts
          .map(h =>
            s"""[ "$$(mariadb -N -e "SELECT COUNT(*) FROM mysql.user WHERE User='${d.user}' AND Host='$h' AND Password=PASSWORD('${sqlPassword(
                d.password
              )}')" 2>/dev/null)" = 1 ]"""
          )
          .mkString(" && ")
        s"""echo '$Marker$i'
           |if $checks; then echo ok=yes; else echo ok=no; echo why=user or password differs; fi""".stripMargin
      else if d.present then
        val login = d.databases
          .map(n =>
            s"MYSQL_PWD=${quote(d.password.reveal)} mariadb -N -h ${d.via} -u ${d.user} $n -e 'SELECT 1' >/dev/null 2>&1"
          )
          .mkString(" && ")
        s"""echo '$Marker$i'
           |if $login; then echo login=yes; else echo login=no; fi""".stripMargin
      else
        val names = d.databases.map(n => s"'$n'").mkString(",")
        s"""echo '$Marker$i'
           |if OUT=$$(mariadb -N -e "SELECT 1 FROM information_schema.SCHEMATA WHERE SCHEMA_NAME IN ($names) UNION SELECT 1 FROM mysql.user WHERE User='${d.user}'" 2>/dev/null); then
           |  if [ -n "$$OUT" ]; then echo exists=yes; else echo exists=no; fi
           |else echo error=cannot-query; fi""".stripMargin
    def containerObs(i: Int, c: ApplyResource.ContainerAbsent): String =
      s"""echo '$Marker$i'
         |if command -v podman >/dev/null 2>&1 && podman container exists ${quote(
          c.container
        )}; then echo exists=yes; else echo exists=no; fi""".stripMargin
    def imagesObs(i: Int, c: ApplyResource.ContainerImages): String =
      val all = c.images.mkString(",")
      s"""echo '$Marker$i'
         |if command -v podman >/dev/null 2>&1; then
         |  missing=""; present=""
         |  for img in ${imageList(c.images)}; do
         |    if podman image exists "$$img"; then present="$$present,$$img"; else missing="$$missing,$$img"; fi
         |  done
         |  echo "missing=$${missing#,}"; echo "present=$${present#,}"
         |else echo "missing=${quote(all)
          .stripPrefix("'")
          .stripSuffix("'")}"; echo present=; fi""".stripMargin
    def rabbitObs(i: Int, a: ApplyResource.RabbitAccount): String =
      val g = rabbitScripts(a).guard
      val (yes, no) =
        if a.present then ("login=yes", "login=no")
        else ("exists=yes", "exists=no")
      s"""echo '$Marker$i'
         |if $g; then echo $yes; else echo $no; fi""".stripMargin
    def keystoneObs(i: Int, e: ApplyResource.KeystoneEntries): String =
      val (verb, yes, no) =
        if e.present then ("check", "registered=yes", "registered=no")
        else ("exists", "exists=yes", "exists=no")
      s"""echo '$Marker$i'
         |if ${Resources.keystoneCommandLine(e, verb, " >/dev/null 2>&1")}
         |then echo $yes; else echo $no; fi""".stripMargin
    def flavorObs(i: Int, f: ApplyResource.OpenstackFlavor): String =
      val script = Resources.openstackFlavorScript(f)
      // An agent without the typed read cannot tell a flavor that differs from
      // one that is not there, and both are put right by `ensure`.
      val (verb, yes, no) =
        if f.present then
          ("check", "exists=yes matches=yes", "exists=no matches=no")
        else ("exists", "exists=yes", "exists=no")
      s"""echo '$Marker$i'
         |if ${Resources.openstackCommandLine(script, verb, " >/dev/null 2>&1")}
         |then echo $yes; else echo $no; fi""".stripMargin
    def keypairObs(i: Int, k: ApplyResource.OpenstackKeypair): String =
      val script = Resources.openstackKeypairScript(k)
      val verb = if k.present then "check" else "exists"
      s"""echo '$Marker$i'
         |if ${Resources.openstackCommandLine(script, verb, " >/dev/null 2>&1")}
         |then echo exists=yes; else echo exists=no; fi""".stripMargin
    // Only the Go agent reads Ironic: an agent without the kind says so.
    def ironicObs(i: Int): String =
      s"""echo '$Marker$i'
         |echo 'error=reading Ironic needs the Go agent, 0.1.241 or later'""".stripMargin
    def imageObs(i: Int, img: ApplyResource.OpenstackImage): String =
      val script = Resources.openstackImageScript(img)
      // As for a flavor: an agent without the typed read cannot tell an image
      // that differs from one that is not there.
      val (verb, yes, no) =
        if img.present then
          ("check", "exists=yes matches=yes", "exists=no matches=no")
        else ("exists", "exists=yes", "exists=no")
      s"""echo '$Marker$i'
         |if ${Resources.openstackCommandLine(script, verb, " >/dev/null 2>&1")}
         |then echo $yes; else echo $no; fi""".stripMargin
    def waitObs(i: Int, w: ApplyResource.WaitFor): String =
      s"""echo '$Marker$i'
         |if { ${w.fallback.unless}; } >/dev/null 2>&1
         |then echo answered=yes; else echo answered=no; fi""".stripMargin
    def networkObs(i: Int, n: ApplyResource.OpenstackNetwork): String =
      val script = Resources.openstackNetworkScript(n)
      // As for a flavor: an agent without the typed read cannot tell a
      // network that differs from one that is not there.
      val (verb, yes, no) =
        if n.present then
          ("check", "exists=yes matches=yes", "exists=no matches=no")
        else ("exists", "exists=yes", "exists=no")
      s"""echo '$Marker$i'
         |if ${Resources.openstackCommandLine(script, verb, " >/dev/null 2>&1")}
         |then echo $yes; else echo $no; fi""".stripMargin
    def securityGroupObs(
        i: Int,
        g: ApplyResource.OpenstackSecurityGroup
    ): String =
      val script = Resources.openstackSecurityGroupScript(g)
      val (verb, yes, no) =
        if g.present then
          ("check", "exists=yes matches=yes", "exists=no matches=no")
        else ("exists", "exists=yes", "exists=no")
      s"""echo '$Marker$i'
         |if ${Resources.openstackCommandLine(script, verb, " >/dev/null 2>&1")}
         |then echo $yes; else echo $no; fi""".stripMargin
    ("set +e" :: resources.map {
      case (i, f: ApplyResource.File)                   => pathState(i, f.path)
      case (i, d: ApplyResource.Directory)              => pathState(i, d.path)
      case (i, s: ApplyResource.Symlink)                => pathState(i, s.path)
      case (i, c: ApplyResource.Command)                => guard(i, c)
      case (i, p: ApplyResource.Package)                => pkg(i, p)
      case (i, u: ApplyResource.Service)                => unit(i, u)
      case (i, u: ApplyResource.User)                   => user(i, u)
      case (i, g: ApplyResource.Group)                  => group(i, g)
      case (i, v: ApplyResource.Sysctl)                 => sysctlObs(i, v)
      case (i, m: ApplyResource.KernelModule)           => moduleObs(i, m)
      case (i, l: ApplyResource.LineInFile)             => lineObs(i, l)
      case (i, k: ApplyResource.AuthorizedKey)          => keyObs(i, k)
      case (i, m: ApplyResource.Mount)                  => mountObs(i, m)
      case (i, n: ApplyResource.LnetConfig)             => lnetObs(i, n)
      case (i, m: ApplyResource.LustreMount)            => lustreMountObs(i, m)
      case (i, t: ApplyResource.LustreTarget)           => lustreTargetObs(i, t)
      case (i, d: ApplyResource.SqlDatabase)            => sqlObs(i, d)
      case (i, a: ApplyResource.RabbitAccount)          => rabbitObs(i, a)
      case (i, k: ApplyResource.KeystoneEntries)        => keystoneObs(i, k)
      case (i, f: ApplyResource.OpenstackFlavor)        => flavorObs(i, f)
      case (i, k: ApplyResource.OpenstackKeypair)       => keypairObs(i, k)
      case (i, img: ApplyResource.OpenstackImage)       => imageObs(i, img)
      case (i, _: ApplyResource.IronicNode)             => ironicObs(i)
      case (i, w: ApplyResource.WaitFor)                => waitObs(i, w)
      case (i, n: ApplyResource.OpenstackNetwork)       => networkObs(i, n)
      case (i, g: ApplyResource.OpenstackSecurityGroup) =>
        securityGroupObs(i, g)
      case (i, c: ApplyResource.ContainerAbsent) => containerObs(i, c)
      case (i, c: ApplyResource.ContainerImages) => imagesObs(i, c)
      case (i, _: ApplyResource.SystemdReload)   => s"echo '$Marker$i'"
    }).mkString("\n")

  /** The states in `observeScript`'s output. */
  def parseObserved(
      resources: List[(Int, ApplyResource)],
      lines: Seq[String]
  ): Map[Int, Observed] =
    val blocks: Map[Int, Map[String, String]] =
      lines
        .foldLeft((Option.empty[Int], Map.empty[Int, Map[String, String]])) {
          case ((current, acc), raw) =>
            val l = raw.stripLineEnd
            if l.startsWith(Marker) then
              val i = l.drop(Marker.length).trim.toIntOption
              (i, i.fold(acc)(n => acc + (n -> Map.empty)))
            else
              current match
                case Some(i) =>
                  val kvs =
                    l.trim.split("\\s+(?=[a-z0-9]+=)").toList.flatMap { kv =>
                      kv.split("=", 2) match
                        case Array(k, v) => Some(k -> v)
                        case _           => None
                    }
                  (current, acc.updated(i, acc(i) ++ kvs))
                case None => (current, acc)
        }
        ._2
    observedFrom(resources, blocks)

  /** One thing to read on a node by the agent's `ObserveNode`, with no script:
    * `kind` is one of path, package, unit, user, group, sysctl, module,
    * file_text, key, mount (see Protocol.proto).
    */
  final case class Probe(
      kind: String,
      target: String,
      extra: String = "",
      args: Map[String, String] = Map.empty
  )

  /** What `ObserveNode` reads for a resource, or None for one that has no typed
    * read (a command's guard is a script, so it is read by `observeScript`).
    */
  /** The read of `download` and `aptRepository`: the agent says `ok` yes or no,
    * and why, for the files the spec names (the agent's `download` and
    * `apt_repository` kinds).
    */
  private def fetchProbe(spec: FetchSpec): Probe = spec match
    case FetchSpec.Download(_, path, magic, sha256) =>
      Probe("download", path, "", Map("magic" -> magic, "sha256" -> sha256))
    case FetchSpec.AptRepository(_, keyring, sources, repository, offers, _) =>
      Probe(
        "apt_repository",
        sources,
        "",
        Map(
          "keyring" -> keyring,
          "repository" -> repository,
          "offers" -> offers
        )
      )

  /** The read of a certificate helper: the agent says `ok` yes or no, and why,
    * for the files the spec names (the agent's `x509_*`, `trusted_ca` and
    * `server_ca` kinds).
    */
  private def certProbe(spec: CertSpec): Probe =
    def lines(l: List[String]) = l.mkString("\n")
    spec match
      case CertSpec.Ca(dir, _, _, _) => Probe("x509_ca", dir)
      case CertSpec.ServerCertificate(
            key,
            cert,
            caCert,
            caKey,
            _,
            dns,
            ips,
            _,
            renew,
            _
          ) =>
        Probe(
          "x509_server_cert",
          cert,
          "",
          Map(
            "key" -> key,
            "ca_cert" -> caCert,
            "ca_key" -> caKey,
            "dns_names" -> lines(dns),
            "ip_addresses" -> lines(ips),
            "renew_days" -> renew.toString
          )
        )
      case CertSpec.Request(key, csr, _, _, _, _) =>
        Probe("x509_request", csr, "", Map("key" -> key))
      case CertSpec.Sign(
            csr,
            cert,
            caCert,
            _,
            caCopy,
            dns,
            ips,
            _,
            renew,
            _,
            clientAuth
          ) =>
        Probe(
          "x509_signed",
          cert,
          "",
          Map(
            "csr" -> csr,
            "ca_cert" -> caCert,
            "ca_copy" -> caCopy,
            "dns_names" -> lines(dns),
            "ip_addresses" -> lines(ips),
            "renew_days" -> renew.toString,
            "client_auth" -> (if clientAuth then "yes" else "no")
          )
        )
      case CertSpec.Chain(cert, ca, chain, key, caCopy, _) =>
        Probe(
          "x509_chain",
          chain,
          "",
          Map("cert" -> cert, "ca" -> ca, "key" -> key, "ca_copy" -> caCopy)
        )
      case CertSpec.Trust(ca, name) =>
        Probe("trusted_ca", ca, "", Map("name" -> name))
      case CertSpec.TrustGone(name) =>
        Probe("trusted_ca", "", "", Map("name" -> name, "absent" -> "yes"))
      case CertSpec.ServerCa(host, port, caFile, trust, _, deb, rpm) =>
        Probe(
          "server_ca",
          s"$host:$port",
          "",
          Map(
            "ca_file" -> caFile,
            "trust" -> (if trust then "yes" else "no"),
            "anchors_deb" -> deb,
            "anchors_rpm" -> rpm
          )
        )

  def probe(r: ApplyResource): Option[Probe] = r match
    case c: ApplyResource.Command if c.certs.isDefined =>
      c.certs.map(certProbe)
    case c: ApplyResource.Command if c.fetch.isDefined =>
      c.fetch.map(fetchProbe)
    case f: ApplyResource.File      => Some(Probe("path", f.path))
    case d: ApplyResource.Directory => Some(Probe("path", d.path))
    case s: ApplyResource.Symlink   => Some(Probe("path", s.path))
    case p: ApplyResource.Package   => Some(Probe("package", p.name))
    case u: ApplyResource.Service   => Some(Probe("unit", u.unit))
    case u: ApplyResource.User      => Some(Probe("user", u.name))
    case g: ApplyResource.Group     => Some(Probe("group", g.name))
    case v: ApplyResource.Sysctl    =>
      Some(Probe("sysctl", v.key, sysctlFile(v.key)))
    case m: ApplyResource.KernelModule =>
      Some(
        Probe("module", m.name, s"/etc/modules-load.d/orphera-${m.name}.conf")
      )
    case l: ApplyResource.LineInFile    => Some(Probe("file_text", l.path))
    case k: ApplyResource.AuthorizedKey =>
      Some(Probe("key", k.user, k.keyId))
    case m: ApplyResource.Mount           => Some(Probe("mount", m.path))
    case c: ApplyResource.ContainerAbsent =>
      Some(Probe("container", c.container))
    case c: ApplyResource.ContainerImages =>
      Some(Probe("container_images", c.images.mkString(",")))
    case _: ApplyResource.SystemdReload => None
    case _: ApplyResource.LnetConfig | _: ApplyResource.LustreMount |
        _: ApplyResource.LustreTarget =>
      None
    case k: ApplyResource.KeystoneEntries =>
      Some(
        if k.present then
          Probe(
            "keystone_entries",
            k.keystone,
            "",
            Map(
              "ca" -> k.ca,
              "admin_password" -> k.adminPassword.reveal,
              "name" -> k.name,
              "password" -> k.password.reveal,
              "project" -> k.project,
              "roles" -> k.roles.mkString(","),
              "services" -> k.services
                .map(sv =>
                  List(
                    sv.name,
                    sv.serviceType,
                    sv.url,
                    sv.adminUrl.getOrElse("")
                  ).mkString("\t")
                )
                .mkString("\n")
            ) ++ k.domain.toList.flatMap(d =>
              List(
                "domain" -> d.name,
                "domain_admin" -> d.adminUser,
                "domain_password" -> d.adminPassword.reveal
              )
            )
          )
        else
          Probe(
            "keystone_exists",
            k.keystone,
            "",
            Map(
              "ca" -> k.ca,
              "admin_password" -> k.adminPassword.reveal,
              "name" -> k.name,
              "service_types" -> k.services.map(_.serviceType).mkString(","),
              "domain" -> k.domain.fold("")(_.name)
            )
          )
      )
    case f: ApplyResource.OpenstackFlavor =>
      Some(
        Probe(
          "openstack_flavor",
          f.keystone,
          "",
          Map(
            "ca" -> f.ca,
            "admin_password" -> f.adminPassword.reveal,
            "id" -> f.flavorId,
            "name" -> f.name,
            "ram" -> f.ram.toString,
            "vcpus" -> f.vcpus.toString,
            "disk" -> f.disk.toString
          )
        )
      )
    case k: ApplyResource.OpenstackKeypair =>
      Some(
        Probe(
          "openstack_keypair",
          k.keystone,
          "",
          Map(
            "ca" -> k.ca,
            "admin_password" -> k.adminPassword.reveal,
            "name" -> k.name,
            "project" -> k.project
          ) ++ Option
            .when(k.user != "admin")(
              List("user" -> k.user, "password" -> k.password.reveal)
            )
            .toList
            .flatten
        )
      )
    case w: ApplyResource.WaitFor =>
      Some(Probe(w.kind, w.target, "", w.args))
    case n: ApplyResource.IronicNode =>
      val access =
        Map("url" -> n.url, "user" -> n.user, "password" -> n.password.reveal)
      Some(n.wanted match
        case Some(w) => Probe("ironic_node", w.name, "", access)
        case None => Probe("ironic_others", n.keep.mkString(","), "", access))
    case i: ApplyResource.OpenstackImage =>
      Some(
        Probe(
          "openstack_image",
          i.keystone,
          "",
          Map(
            "ca" -> i.ca,
            "admin_password" -> i.adminPassword.reveal,
            "name" -> i.name,
            "tags" -> i.tags.mkString(","),
            "visibility" -> i.visibility,
            "disk_format" -> i.diskFormat,
            "properties" -> i.properties.toList
              .sortBy(_._1)
              .map((k, v) => s"$k=$v")
              .mkString("\n")
          )
        )
      )
    case n: ApplyResource.OpenstackNetwork =>
      Some(
        Probe(
          "openstack_network",
          n.keystone,
          "",
          Map(
            "ca" -> n.ca,
            "admin_password" -> n.adminPassword.reveal,
            "name" -> n.name,
            "project" -> n.project,
            "flat" -> n.flat.getOrElse(""),
            "shared" -> n.shared.toString,
            "external" -> n.external.toString,
            "subnet_cidr" -> n.subnet.fold("")(_.cidr)
          )
        )
      )
    case g: ApplyResource.OpenstackSecurityGroup =>
      Some(
        Probe(
          "openstack_security_group",
          g.keystone,
          "",
          Map(
            "ca" -> g.ca,
            "admin_password" -> g.adminPassword.reveal,
            "name" -> g.name,
            "project" -> g.project,
            "rules" -> g.rules
              .map((proto, port) => s"$proto:${port.fold("")(_.toString)}")
              .mkString(",")
          )
        )
      )
    case a: ApplyResource.RabbitAccount =>
      Some(
        if a.present then
          Probe(
            "rabbit_account",
            a.vhost,
            "",
            Map("user" -> a.user, "password" -> a.password.reveal)
          )
        else Probe("rabbit_exists", a.vhost, "", Map("user" -> a.user))
      )
    case d: ApplyResource.SqlDatabase =>
      Some(
        if d.userOnly && d.present then
          Probe(
            "sql_user",
            d.user,
            "",
            Map(
              "password" -> d.password.reveal,
              "hosts" -> d.hosts.mkString("\n"),
              "privileges" -> d.privileges.mkString("\n")
            )
          )
        else if d.present then
          Probe(
            "sql_login",
            d.via,
            "",
            Map(
              "user" -> d.user,
              "password" -> d.password.reveal,
              "databases" -> d.databases.mkString(",")
            )
          )
        else
          Probe(
            "sql_exists",
            d.databases.mkString(","),
            "",
            Map("user" -> d.user)
          )
      )
    case _: ApplyResource.Command => None

  /** What the agent read for a line resource, as the lines `observeScript`
    * counts: how many are exactly the wanted line and how many match.
    */
  private def lineValues(
      l: ApplyResource.LineInFile,
      values: Map[String, String]
  ): Either[String, Map[String, String]] =
    if !values.get("exists").contains("yes") then
      Right(Map("exists" -> "no", "content" -> ""))
    else if values.get("truncated").contains("yes") then
      Left(s"${l.path} is too large to read here")
    else
      val content = values.getOrElse("content", "")
      val lines = records(content)
      Try(
        if l.matching.isEmpty then None
        else Some(java.util.regex.Pattern.compile(l.matching))
      ).toEither.left
        .map(e => s"match: not a regular expression: ${e.getMessage}")
        .map { re =>
          Map(
            "exists" -> "yes",
            "exact" -> lines.count(_ == l.line).toString,
            "matches" -> re
              .fold(0)(p => lines.count(x => p.matcher(x).find()))
              .toString,
            "content" -> content
          )
        }

  /** The states for what `ObserveNode` read: values by resource index, as the
    * script's lines come out. A resource whose read failed is left out of
    * `read`, which the engine reports as one that could not be read.
    */
  def observedFromAgent(
      resources: List[(Int, ApplyResource)],
      read: Map[Int, Map[String, String]]
  ): Map[Int, Observed] =
    val values = resources.flatMap { (i, r) =>
      read.get(i).flatMap { kv =>
        r match
          case l: ApplyResource.LineInFile =>
            lineValues(l, kv).toOption.map(i -> _)
          case _ => Some(i -> kv)
      }
    }.toMap
    observedFrom(resources, values)

  private def observedFrom(
      resources: List[(Int, ApplyResource)],
      blocks: Map[Int, Map[String, String]]
  ): Map[Int, Observed] =
    resources.flatMap { (i, r) =>
      blocks.get(i).map { kv =>
        def mode = kv
          .get("mode")
          .flatMap(m => Try(Integer.parseInt(m, 8)).toOption)
          .getOrElse(-1)
        val seen = r match
          case c: ApplyResource.Command
              if (c.certs.isDefined || c.fetch.isDefined) && kv.contains(
                "ok"
              ) =>
            Observed.Facts(kv)
          case c: ApplyResource.Command =>
            val note =
              if c.onlyIf.nonEmpty then "onlyIf: false"
              else if c.unless.nonEmpty then "unless: true"
              else s"${c.creates} exists"
            kv.get("guard") match
              case Some("yes") => Observed.Guard(needed = true, "")
              case Some("no")  => Observed.Guard(needed = false, note)
              case _           => Observed.Unreadable(kv.mkString(" "))
          case _: ApplyResource.Package =>
            kv.get("manager") match
              case Some(m) =>
                Observed.Pkg(
                  m,
                  kv.get("installed").contains("yes"),
                  kv.getOrElse("versions", "")
                    .split(",")
                    .toList
                    .filter(_.nonEmpty)
                )
              case None => Observed.Unreadable(kv.mkString(" "))
          case _: ApplyResource.Service =>
            kv.get("enabled") match
              case Some(e) =>
                Observed.ServiceState(e, kv.getOrElse("active", ""))
              case None => Observed.Unreadable(kv.mkString(" "))
          case _: ApplyResource.User =>
            kv.get("exists") match
              case Some("no")  => Observed.Absent
              case Some("yes") =>
                Observed.Account(
                  kv.get("uid").flatMap(_.toIntOption).getOrElse(-1),
                  kv.getOrElse("group", ""),
                  kv.getOrElse("groups", "")
                    .split(",")
                    .toList
                    .filter(_.nonEmpty),
                  kv.getOrElse("home", ""),
                  kv.getOrElse("shell", "")
                )
              case _ => Observed.Unreadable(kv.mkString(" "))
          case _: ApplyResource.Group =>
            kv.get("exists") match
              case Some("no")  => Observed.Absent
              case Some("yes") =>
                Observed.GroupEntry(
                  kv.get("gid").flatMap(_.toIntOption).getOrElse(-1)
                )
              case _ => Observed.Unreadable(kv.mkString(" "))
          case _: ApplyResource.Sysctl | _: ApplyResource.KernelModule |
              _: ApplyResource.LineInFile | _: ApplyResource.AuthorizedKey |
              _: ApplyResource.Mount | _: ApplyResource.SqlDatabase |
              _: ApplyResource.LnetConfig | _: ApplyResource.LustreMount |
              _: ApplyResource.LustreTarget | _: ApplyResource.RabbitAccount |
              _: ApplyResource.KeystoneEntries |
              _: ApplyResource.OpenstackFlavor |
              _: ApplyResource.OpenstackKeypair |
              _: ApplyResource.OpenstackImage | _: ApplyResource.WaitFor |
              _: ApplyResource.IronicNode | _: ApplyResource.OpenstackNetwork |
              _: ApplyResource.OpenstackSecurityGroup |
              _: ApplyResource.ContainerAbsent |
              _: ApplyResource.ContainerImages =>
            Observed.Facts(kv)
          case _ =>
            kv.get("type") match
              case Some("absent") => Observed.Absent
              case Some("file")   =>
                Observed.RegularFile(
                  mode,
                  kv.getOrElse("owner", ""),
                  kv.getOrElse("group", ""),
                  kv.getOrElse("sha256", "")
                )
              case Some("directory") =>
                Observed.Dir(
                  mode,
                  kv.getOrElse("owner", ""),
                  kv.getOrElse("group", "")
                )
              case Some("link")  => Observed.Link(kv.getOrElse("target", ""))
              case Some("other") => Observed.OtherType
              case _             => Observed.Unreadable(kv.mkString(" "))
        i -> seen
      }
    }.toMap

/** A unified-style line diff, for showing a file's change. */
object TextDiff:
  private val MaxLines = 4000
  private val MaxShown = 200

  /** `---`/`+++` header and the removed (`-`) and added (`+`) lines, with up to
    * two unchanged lines of context around each change.
    */
  def unified(before: String, after: String, path: String): List[String] =
    val a = before.linesIterator.toVector
    val b = after.linesIterator.toVector
    if a.size > MaxLines || b.size > MaxLines then
      List(s"(too long to show: ${a.size} -> ${b.size} lines)")
    else
      // LCS table, then walk it.
      val lcs = Array.ofDim[Int](a.size + 1, b.size + 1)
      for i <- a.indices.reverse; j <- b.indices.reverse do
        lcs(i)(j) = if a(i) == b(j) then lcs(i + 1)(j + 1) + 1
        else lcs(i + 1)(j) max lcs(i)(j + 1)
      val ops = Vector.newBuilder[(Char, String)]
      var i = 0
      var j = 0
      while i < a.size || j < b.size do
        if i < a.size && j < b.size && a(i) == b(j) then {
          ops += (' ' -> a(i)); i += 1; j += 1
        }
        // On a tie the removed line comes first, as in diff -u.
        else if i < a.size && (j == b.size || lcs(i + 1)(j) >= lcs(i)(j + 1))
        then { ops += ('-' -> a(i)); i += 1 }
        else { ops += ('+' -> b(j)); j += 1 }
      val all = ops.result()
      val near = all.indices
        .filter(k => all(k)._1 != ' ')
        .flatMap(k => (k - 2) to (k + 2))
        .toSet
      val shown = all.indices
        .filter(near.contains)
        .map(k => s"${all(k)._1}${all(k)._2}")
        .toList
      val body = if shown.size > MaxShown then
        shown.take(MaxShown) :+ s"... (${shown.size - MaxShown} more lines)"
      else shown
      s"--- $path (now)" :: s"+++ $path (wanted)" :: body
