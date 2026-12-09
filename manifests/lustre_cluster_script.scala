// SPDX-License-Identifier: Apache-2.0

import cats.effect.IO

import orphera.orchestrator.*

// A Lustre file system (ldiskfs backend, LNet over TCP) on Rocky Linux 9, written as a
// script (OrpheraScript, docs/SCRIPT-DSL-DESIGN.md). It replaces lustre_cluster.scala,
// the fluent playbook it was converted from (see CHANGELOG.md).
//
// Layout (inventory.yaml, var `lustre_targets` on each server):
//   tst43        MGS + MDS: MGT on data1, MDT0 on data2; also the test client
//   tst44-tst47  OSS: two OSTs each (OST0000-OST0007)
//   tst48        MDS: MDT1, the second metadata target (DNE)
// The client mount is /mnt/<fsname> on the client nodes (default tst43 and
// tst50). A client that is not a server (tst50, Rocky 9, no targets) gets the
// Lustre client packages instead of the server ones, and the same kernel,
// reboot and LNet stages. Ubuntu clients: lustre_client.scala.
//
// Run:   orphera playbook manifests/lustre_cluster_script.scala
//        (--resume picks up after a failure: the steps done are skipped;
//        "is a reboot needed" is a query and always runs again)
//
// Stages, in order. Each is a `nodes.each`, a barrier: every node finishes it before
// any starts the next, and a node that fails stops the run, named.
//   check OS, target disks and repositories   every server: EL9, its target disks
//                    exist, the Lustre and e2fsprogs repositories answer. Nothing is changed.
//   check OS and the client repository   every client that is not a server: EL9, the
//                    Lustre client repository answers. Nothing is changed.
//   Lustre repositories, kernel and server packages   repository file, the Lustre
//                    server packages and, when the Lustre repository has one, its own
//                    kernel; SELinux set to permissive (Lustre servers are not run enforcing)
//   Lustre client repository and packages   the client repository, the kernel
//                    kmod-lustre-client is built for (from the Rocky vault if it has left
//                    the current repositories), lustre-client and kmod-lustre-client
//                    (SELinux left as it is: the client supports enforcing)
//   default to the Lustre kernel and lock the packages   makes the newest installed
//                    kernel that has the Lustre modules the default (when none has,
//                    installs the kernel the modules were built for, from the Rocky
//                    vault if it is no longer in the current repositories), and locks
//                    the kernel and Lustre packages with dnf versionlock so a later
//                    `dnf upgrade` cannot move them apart
//   reboot           only the nodes not already running that kernel; "is a reboot
//                    needed" is a query whose answer decides, with an `if`
//   LNet on tcp0     an apply description (LnetConfig, docs/APPLY-DESIGN.md): on the
//                    interface that holds cluster_ip; port 988/tcp opened when firewalld
//                    or ufw is active; only what differs is changed
//   reach the MGS over LNet   every node reaches the MGS
//   check the target disks   every target read (LustreTarget in check mode): a disk that
//                    holds anything other than its own target stops the run, before
//                    anything is formatted
//   format and mount the MGT and MDT0; the other MDTs (MDT0 first, so they register
//                    behind it); the OSTs   apply descriptions (LustreTarget): mkfs.lustre
//                    of a blank disk, then the mount
//   wait for MDT and OST recovery, then the client mount (LustreMount)
//   every MDT and OST is visible to the client   the client sees every target in the inventory
//
// Repeatable. A target whose disk already carries the expected Lustre label is
// left alone; a disk with any other signature stops the run instead of being
// formatted (lustre_teardown.scala wipes the listed disks). A mounted target is
// left mounted. Nothing goes into /etc/fstab: after the VMs have been off,
// running this script again (utils/lab-startup.sh does) mounts everything in the right order (MGS, MDTs,
// OSTs, clients), which a boot-time mount on each node cannot guarantee.
//
// Each node's cluster_ip and lustre_targets, and the MGS NID, are read from
// inventory.yaml in Scala and put into the scripts; a node without them stops the
// run before anything is changed.
//
// Settings (environment variables):
//   LUSTRE_FSNAME    file system name, at most 8 characters      default lfs0
//   LUSTRE_MGS       the node with the MGT                        default tst43
//   LUSTRE_SERVERS   every node with targets (space separated)    default tst43-tst48
//   LUSTRE_CLIENTS   nodes that mount the file system: servers, or Rocky 9
//                    nodes with no targets                       default tst43 tst50 lu0 lu1 lu2 lu3
//   LUSTRE_RELEASE   directory under .../public/lustre/           default lustre-2.17.0
//   LUSTRE_EL        EL build directory of that release            default el9.7
//
// Needs outbound HTTPS from the servers to downloads.whamcloud.com (the rpm
// cache on tst12 mirrors only Rocky and EPEL). Whamcloud's packages are not
// GPG-signed, so the repository file has gpgcheck=0; the download is over HTTPS.
//
// Nodes (the defaults): tst43-tst48 (servers), tst50 (Rocky client), and
// tst12 (the rpm cache the Rocky nodes use for Rocky and EPEL packages).
object lustre_cluster_script extends OrpheraScript:

  private def envList(name: String, default: String): List[String] =
    sys.env
      .getOrElse(name, default)
      .split("[ ,]+")
      .map(_.trim)
      .filter(_.nonEmpty)
      .toList

  private val fsName = sys.env.getOrElse("LUSTRE_FSNAME", "lfs0")
  private val mgs = sys.env.getOrElse("LUSTRE_MGS", "tst43")
  private val servers =
    envList("LUSTRE_SERVERS", "tst43 tst44 tst45 tst46 tst47 tst48")
  private val clients = envList("LUSTRE_CLIENTS", "tst43 tst50 lu0 lu1 lu2 lu3")
  private val release = sys.env.getOrElse("LUSTRE_RELEASE", "lustre-2.17.0")
  private val el = sys.env.getOrElse("LUSTRE_EL", "el9.7")

  require(
    fsName.matches("[A-Za-z0-9_]{1,8}"),
    s"LUSTRE_FSNAME '$fsName': 1-8 letters, digits or _"
  )
  require(servers.contains(mgs), s"LUSTRE_MGS $mgs is not in LUSTRE_SERVERS")
  require(clients.nonEmpty, "LUSTRE_CLIENTS is empty")

  // Clients that are not servers: they get the client packages.
  private val clientOnly = clients.filterNot(servers.contains)
  // Every node that needs the Lustre kernel, a reboot check and LNet.
  private val allNodes = servers ++ clientOnly

  private val serverRepo =
    s"https://downloads.whamcloud.com/public/lustre/$release/$el/server/"
  private val clientRepo =
    s"https://downloads.whamcloud.com/public/lustre/$release/$el/client/"
  private val e2fsRepo =
    "https://downloads.whamcloud.com/public/e2fsprogs/latest/el9/"

  // Each node's own vars from inventory.yaml, read here rather than rendered
  // by the orchestrator: a script's strings are sent as written.
  private def nodeVar(node: String, key: String): String =
    Inventory.varsFor(node).getOrElse(key, "").trim

  // What inventory.yaml must give for this run; checked before anything runs.
  private val missingVars: List[String] =
    allNodes
      .filter(nodeVar(_, "cluster_ip").isEmpty)
      .map(n => s"$n has no cluster_ip") ++
      servers
        .filter(nodeVar(_, "lustre_targets").isEmpty)
        .map(n => s"$n has no lustre_targets")

  // The MGS NID. tcp0 is written `@tcp`.
  private val mgsNid = s"${nodeVar(mgs, "cluster_ip")}@tcp"

  // Every server's lustre_targets joined, for counting the expected MDTs and OSTs.
  private val allTargets =
    servers.map(nodeVar(_, "lustre_targets")).mkString(",")

  private def fill(script: String): String =
    script
      .replace("@FSNAME@", fsName)
      .replace("@MGSNID@", mgsNid)
      .replace("@SERVER_REPO@", serverRepo)
      .replace("@CLIENT_REPO@", clientRepo)
      .replace("@E2FS_REPO@", e2fsRepo)
      .replace("@RELEASE@", release)
      .replace("@EL@", el)
      .replace("@ALL_TARGETS@", allTargets)

  // Shared shell helpers. `targets` prints this node's lustre_targets one per
  // line as "<role> <disk>".
  private val helpers =
    """fail() { echo "FAILED: $(hostname -s): $*"; exit 1; }
      |targets() { printf '%s\n' '@TARGETS@' | tr ',' '\n' | sed -n 's/^\([a-z0-9]*\):\(.*\)$/\1 \2/p'; }
      |""".stripMargin

  private val preflightScript = fill(
    helpers +
      """set -e
      |. /etc/os-release
      |case "$ID" in rocky|almalinux|rhel) ;; *) fail "runs $ID; the servers must be Rocky, Alma or RHEL 9" ;; esac
      |[ "${VERSION_ID%%.*}" = 9 ] || fail "is EL $VERSION_ID; Lustre @RELEASE@ servers are built for EL9"
      |[ -n "$(targets)" ] || fail "no lustre_targets var in inventory.yaml"
      |targets | while read -r role dev; do
      |  case "$role" in mgt|mdt[0-9]*|ost[0-9]*) ;; *) fail "unknown target role '$role' (mgt, mdtN, ostN)" ;; esac
      |  [ -b "$dev" ] || fail "$dev (for $role) is not a block device"
      |  echo "$role: $dev ($(lsblk -dno SIZE "$dev" | tr -d ' '))"
      |done
      |for u in @SERVER_REPO@ @E2FS_REPO@; do
      |  curl -fsS -o /dev/null --max-time 30 "${u}repodata/repomd.xml" ||
      |    fail "cannot read ${u}repodata/repomd.xml (wrong LUSTRE_RELEASE/LUSTRE_EL, or no route to downloads.whamcloud.com)"
      |done
      |echo "$(hostname -s): EL $VERSION_ID, repositories reachable"""".stripMargin
  )

  private val clientPreflightScript = fill(
    helpers +
      """set -e
      |. /etc/os-release
      |case "$ID" in rocky|almalinux|rhel) ;; *) fail "runs $ID; use lustre_client.scala for Ubuntu clients" ;; esac
      |[ "${VERSION_ID%%.*}" = 9 ] || fail "is EL $VERSION_ID; the Lustre @RELEASE@ @EL@ client is built for EL9"
      |curl -fsS -o /dev/null --max-time 30 "@CLIENT_REPO@repodata/repomd.xml" ||
      |  fail "cannot read @CLIENT_REPO@repodata/repomd.xml (wrong LUSTRE_RELEASE/LUSTRE_EL, or no route to downloads.whamcloud.com)"
      |echo "$(hostname -s): EL $VERSION_ID, client repository reachable"""".stripMargin
  )

  private val clientPackagesScript = fill(
    helpers +
      """set -e
      |cat > /etc/yum.repos.d/orphera-lustre.repo <<'REPO'
      |# Managed by Orphera (lustre_cluster_script.scala).
      |[orphera-lustre-client]
      |name=Lustre @RELEASE@ client (@EL@)
      |baseurl=@CLIENT_REPO@
      |enabled=1
      |gpgcheck=0
      |REPO
      |dnf -y -q makecache
      |dnf -y -q install python3-dnf-plugin-versionlock dnf-plugins-core
      |# kmod-lustre-client is built for one EL9 kernel, and dnf installs it only next
      |# to a kernel with the same symbol versions (kernel(...) requires). Find that
      |# kernel from the package's own file list and install it first: from the
      |# enabled repositories, else from the Rocky vault for @EL@.
      |D=$(mktemp -d)
      |trap 'rm -rf "$D"' EXIT
      |dnf -q download --repo orphera-lustre-client --destdir "$D" kmod-lustre-client >/dev/null
      |BK=$(rpm -qlp "$D"/kmod-lustre-client-*.rpm 2>/dev/null | sed -n 's|^/lib/modules/\([^/]*\)/.*|\1|p' | head -1)
      |[ -n "$BK" ] || fail "cannot tell which kernel kmod-lustre-client is built for"
      |echo "kmod-lustre-client is built for kernel $BK"
      |if [ ! -e "/boot/vmlinuz-$BK" ]; then
      |  M=$(rpm -E %rhel)
      |  V=@EL@; V=${V#el}
      |  echo "installing kernel $BK (about 100 MB; from the Rocky vault if it is no longer current)"
      |  dnf -y -q install "kernel-$BK" 2>/dev/null ||
      |    dnf -y --repofrompath="orphera-rocky-vault,https://dl.rockylinux.org/vault/rocky/$V/BaseOS/x86_64/os/" \
      |      --setopt=orphera-rocky-vault.gpgcheck=1 --setopt="orphera-rocky-vault.gpgkey=file:///etc/pki/rpm-gpg/RPM-GPG-KEY-Rocky-$M" \
      |      install "kernel-$BK" ||
      |    fail "kernel $BK is in neither the enabled repositories nor the Rocky $V vault"
      |  echo "installed kernel $BK"
      |fi
      |dnf -y install lustre-client kmod-lustre-client
      |echo "installed: $(rpm -q lustre-client kmod-lustre-client | tr '\n' ' ')"""".stripMargin
  )

  private val packagesScript = fill(
    helpers +
      """set -e
      |cat > /etc/yum.repos.d/orphera-lustre.repo <<'REPO'
      |# Managed by Orphera (lustre_cluster_script.scala).
      |[orphera-lustre-server]
      |name=Lustre @RELEASE@ server (@EL@)
      |baseurl=@SERVER_REPO@
      |enabled=1
      |gpgcheck=0
      |
      |[orphera-e2fsprogs-wc]
      |name=e2fsprogs with the Lustre ldiskfs changes
      |baseurl=@E2FS_REPO@
      |enabled=1
      |gpgcheck=0
      |REPO
      |dnf -y -q makecache
      |dnf -y -q install python3-dnf-plugin-versionlock
      |KV=$(dnf -q repoquery --repo orphera-lustre-server --latest-limit 1 --qf '%{version}-%{release}' kernel 2>/dev/null | tail -1)
      |if [ -n "$KV" ]; then
      |  echo "the Lustre repository has its own kernel: $KV"
      |  rpm -q "kernel-$KV" >/dev/null 2>&1 || dnf -y install "kernel-$KV"
      |else
      |  echo "the Lustre repository has no kernel: patchless server on a stock kernel"
      |fi
      |dnf -y install lustre kmod-lustre kmod-lustre-osd-ldiskfs lustre-osd-ldiskfs-mount e2fsprogs
      |dnf -y upgrade --repo orphera-e2fsprogs-wc e2fsprogs e2fsprogs-libs libcom_err libss || true
      |rpm -q e2fsprogs | grep -q wc || fail "e2fsprogs is $(rpm -q e2fsprogs), not the Lustre (wc) build"
      |setenforce 0 2>/dev/null || true
      |echo "installed: $(rpm -q lustre kmod-lustre e2fsprogs | tr '\n' ' ')"""".stripMargin
  )

  private val bootKernelScript = fill(
    helpers +
      """set -e
      |# Kernels with the Lustre module (built for them, or linked in by weak-modules).
      |cands=$(for d in /lib/modules/*; do
      |  find "$d" -name 'lustre.ko*' -print -quit 2>/dev/null | grep -q . && echo "${d##*/}"
      |done | sort -rV)
      |[ -n "$cands" ] || fail "no kernel directory under /lib/modules has the Lustre module"
      |# Prefer kernels that are installed (a kmod package leaves its modules under the
      |# kernel it was built for even when that kernel is not installed).
      |inst=$(printf '%s\n' "$cands" | while read -r k; do [ -e "/boot/vmlinuz-$k" ] && echo "$k"; done)
      |K=$(printf '%s\n' "$inst" | grep _lustre | head -1)
      |[ -n "$K" ] || K=$(printf '%s\n' "$inst" | head -1)
      |if [ -z "$K" ]; then
      |  K=$(printf '%s\n' "$cands" | head -1)
      |  echo "the Lustre modules are built for $K, which is not installed: installing it"
      |  M=$(rpm -E %rhel)
      |  V=@EL@; V=${V#el}
      |  dnf -y -q install "kernel-$K" 2>/dev/null ||
      |    dnf -y -q --repofrompath="orphera-rocky-vault,https://dl.rockylinux.org/vault/rocky/$V/BaseOS/x86_64/os/" \
      |      --setopt=orphera-rocky-vault.gpgcheck=1 --setopt="orphera-rocky-vault.gpgkey=file:///etc/pki/rpm-gpg/RPM-GPG-KEY-Rocky-$M" \
      |      install "kernel-$K" ||
      |    fail "kernel $K is in neither the enabled repositories nor the Rocky $V vault"
      |  depmod -a "$K"
      |  [ -e "/boot/vmlinuz-$K" ] || fail "/boot/vmlinuz-$K is missing after installing kernel-$K"
      |fi
      |grubby --set-default "/boot/vmlinuz-$K" >/dev/null
      |# Lock the kernel packages of K and the Lustre packages at what is installed.
      |N=$(rpm -qf "/boot/vmlinuz-$K" --qf '%{version}-%{release}\n' | head -1)
      |dnf -q versionlock delete 'kernel*' 'kmod-lustre*' 'lustre*' >/dev/null 2>&1 || true
      |locks=$(rpm -qa 'kernel*' --qf '%{name}-%{version}-%{release}\n' | grep -F -- "-$N")
      |locks="$locks $(rpm -qa 'kmod-lustre*' 'lustre*' --qf '%{name}-%{version}-%{release}\n')"
      |dnf -q versionlock add $locks >/dev/null
      |echo "default kernel: $K (running $(uname -r)); kernel and Lustre packages version-locked"""".stripMargin
  )

  // Registered as `lustre_reboot`: exactly "yes" or "no", nothing else.
  private val needsRebootScript =
    """[ "$(grubby --default-kernel 2>/dev/null)" = "/boot/vmlinuz-$(uname -r)" ] && echo no || echo yes"""

  private val lnetPingScript = fill(
    helpers +
      """for i in 1 2 3 4 5 6; do
      |  lctl ping @MGSNID@ >/dev/null 2>&1 && { echo "$(hostname -s) reaches the MGS at @MGSNID@"; exit 0; }
      |  sleep 5
      |done
      |fail "lctl ping @MGSNID@ failed (LNet down on the MGS, or port 988/tcp blocked)"""".stripMargin
  )

  // After a restart, each MDT and OST waits for the clients it knew to come
  // back (Lustre recovery, up to 15 minutes), and refuses new clients until then
  // (mds_connect rc = -16). Wait for that here, showing the time left, rather
  // than inside the client mount.
  private val recoveryScript = fill(
    helpers +
      """set -e
      |for p in $(lctl list_param 'mdt.*.recovery_status' 'obdfilter.*.recovery_status' 2>/dev/null); do
      |  t=${p#*.}; t=${t%.recovery_status}
      |  while :; do
      |    s=$(lctl get_param -n "$p")
      |    st=$(printf '%s\n' "$s" | awk '$1 == "status:" { print $2 }')
      |    case "$st" in
      |      COMPLETE|INACTIVE) echo "$t: recovery ${st}"; break ;;
      |    esac
      |    left=$(printf '%s\n' "$s" | awk '$1 == "time_remaining:" { print $2 }')
      |    echo "$t: recovery ${st:-unknown}, ${left:-?}s left"
      |    sleep 15
      |  done
      |done""".stripMargin
  )

  // Waits up to two minutes for every inventory target to show in `lfs df`.
  private val verifyScript = fill(
    helpers +
      """ALL='@ALL_TARGETS@'
      |want_mdt=$(printf '%s\n' "$ALL" | tr ',' '\n' | grep -c '^mdt')
      |want_ost=$(printf '%s\n' "$ALL" | tr ',' '\n' | grep -c '^ost')
      |for i in $(seq 1 24); do
      |  out=$(lfs df /mnt/@FSNAME@ 2>/dev/null)
      |  mdt=$(printf '%s\n' "$out" | grep -c '\[MDT:')
      |  ost=$(printf '%s\n' "$out" | grep -c '\[OST:')
      |  [ "$mdt" = "$want_mdt" ] && [ "$ost" = "$want_ost" ] && break
      |  sleep 5
      |done
      |lfs df -h /mnt/@FSNAME@
      |[ "$mdt" = "$want_mdt" ] && [ "$ost" = "$want_ost" ] ||
      |  fail "the client sees $mdt MDT(s) and $ost OST(s); inventory has $want_mdt and $want_ost"
      |echo "@FSNAME@: $mdt MDT(s), $ost OST(s), mounted at /mnt/@FSNAME@ on $(hostname -s)"""".stripMargin
  )

  // LNet on tcp0 and the Lustre module, as apply resources (LnetConfig reads the
  // node and changes only what differs; port 988/tcp is opened when firewalld
  // or ufw is active). The module is loaded for this run only, as before.
  private def lnetResources(node: String): List[ApplyResource] =
    val lnet = Resources.lnetConfig("tcp0", nodeVar(node, "cluster_ip"))
    List(lnet, Resources.kernelModule("lustre", persist = false).after(lnet))

  // The node's `<role>:<disk>` pairs.
  private def rolesOf(node: String): List[(String, String)] =
    nodeVar(node, "lustre_targets")
      .split(",")
      .toList
      .map(_.trim)
      .filter(_.nonEmpty)
      .flatMap { p =>
        val i = p.indexOf(':')
        if i > 0 then Some((p.take(i), p.drop(i + 1))) else None
      }

  // The node's targets whose role `wanted` accepts, as apply resources: formatted
  // if blank and mounted, each after the one before (MGT, MDTs, OSTs, by index).
  private def targetResources(
      node: String,
      wanted: String => Boolean
  ): List[ApplyResource] =
    def order(role: String): (Int, Int) =
      val n = role.drop(3).toIntOption.getOrElse(0)
      if role == "mgt" then (0, 0)
      else if role.startsWith("mdt") then (1, n)
      else (2, n)
    val built = rolesOf(node)
      .filter((role, _) => wanted(role))
      .sortBy((role, _) => order(role))
      .map((role, disk) => Resources.lustreTarget(role, disk, fsName, mgsNid))
    built.zip(None :: built.map(Some(_))).map {
      case (t, Some(prev)) => t.after(prev)
      case (t, None)       => t
    }

  // A node's script, with its own values put in.
  private def forNode(script: String, node: String): String =
    script
      .replace("@CLUSTER_IP@", nodeVar(node, "cluster_ip"))
      .replace("@TARGETS@", nodeVar(node, "lustre_targets"))

  def script(using orphera: Orphera): IO[Unit] =
    val serverNodes = orphera.nodes(servers*)
    val clientOnlyNodes = orphera.nodes(clientOnly*)
    val everyNode = orphera.nodes(allNodes*)
    val clientNodes = orphera.nodes(clients*)

    // A stage: one shell script on each of `nodes`.
    def stage(
        nodes: Nodes,
        name: String,
        script: String,
        timeout: Int
    ): IO[Unit] =
      nodes
        .each(node => node.sh(name, forNode(script, node.name), timeout))
        .void

    // The targets of `roles` on every node that has any: formatted if blank, mounted.
    def targets(
        nodes: Nodes,
        name: String,
        roles: String => Boolean
    ): IO[Unit] =
      nodes.each { node =>
        val rs = targetResources(node.name, roles)
        if rs.isEmpty then IO.unit
        else node.apply(s"format and mount $name", rs).void
      }.void

    for
      _ <- IO.raiseUnless(missingVars.isEmpty)(
        new IllegalStateException(
          s"inventory.yaml: ${missingVars.mkString("; ")}"
        )
      )
      _ <- stage(
        serverNodes,
        "check OS, target disks and repositories",
        preflightScript,
        120
      )
      _ <- stage(
        serverNodes,
        "Lustre repositories, kernel and server packages",
        packagesScript,
        1800
      )
      // SELinux permissive on the servers (setenforce 0 in packagesScript does
      // it for the running system): an apply description, kind lineInFile. Any
      // SELINUX= line is replaced; the old sed changed only `enforcing`.
      _ <- serverNodes
        .each(node =>
          node.apply(
            "selinux-permissive",
            List(
              Resources.lineInFile(
                "/etc/selinux/config",
                "SELINUX=permissive",
                "^SELINUX="
              )
            )
          )
        )
        .void
      _ <- IO.whenA(clientOnly.nonEmpty)(
        stage(
          clientOnlyNodes,
          "check OS and the client repository",
          clientPreflightScript,
          120
        ) >>
          stage(
            clientOnlyNodes,
            "Lustre client repository and packages",
            clientPackagesScript,
            1800
          )
      )
      _ <- stage(
        everyNode,
        "default to the Lustre kernel and lock the packages",
        bootKernelScript,
        300
      )
      _ <- everyNode.each { node =>
        node.query("is a reboot needed", needsRebootScript).flatMap { answer =>
          if answer.stdout.trim == "yes" then
            node.reboot("reboot into the Lustre kernel", waitTimeout = 600).void
          else IO.unit
        }
      }
      _ <- everyNode
        .each(node => node.apply("LNet on tcp0", lnetResources(node.name)))
        .void
      _ <- stage(everyNode, "reach the MGS over LNet", lnetPingScript, 120)
      // Before anything is formatted: read every target and stop if a disk holds
      // something that is not this target (nothing is changed by this stage).
      _ <- serverNodes
        .each(node =>
          Apply
            .plan(
              "check the target disks",
              targetResources(node.name, _ => true)
            )
            .flatMap(plan => node.apply(plan, check = true))
        )
        .void
      // MGT and MDT0 first (the other MDTs register behind MDT0), then the other
      // MDTs, then the OSTs: each formatted if blank, then mounted.
      _ <- targets(
        serverNodes,
        "the MGT and MDT0",
        r => r == "mgt" || r == "mdt0"
      )
      _ <- targets(
        serverNodes,
        "the other MDTs",
        r => r.startsWith("mdt") && r != "mdt0"
      )
      _ <- targets(serverNodes, "the OSTs", _.startsWith("ost"))
      _ <- stage(
        serverNodes,
        "wait for MDT and OST recovery",
        recoveryScript,
        1200
      )
      _ <- clientNodes
        .each(node =>
          node.apply(
            s"mount $fsName at /mnt/$fsName",
            List(
              Resources.lustreMount(s"/mnt/$fsName", mgsNid, fsName)
            )
          )
        )
        .void
      _ <- stage(
        clientNodes,
        "every MDT and OST is visible to the client",
        verifyScript,
        300
      )
    yield ()
