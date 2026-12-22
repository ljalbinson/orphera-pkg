// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

/** Checks for `orphera issue-policy`: reading access.yaml, which roles go to
  * which node, and the file each node gets. Run with
  * `sbt "orchestrator/Test/runMain orphera.orchestrator.AccessPolicyCheck"`.
  */
object AccessPolicyCheck:
  private var failures = 0
  private var passes = 0
  private val verbose = sys.env.contains("CHECK_VERBOSE")

  private def check(name: String, ok: Boolean, detail: => String = ""): Unit =
    if ok then
      passes += 1
      if verbose then println(s"PASS: $name")
    else
      failures += 1
      println(s"FAIL: $name${if detail.nonEmpty then s" — $detail" else ""}")

  private val groups = List(
    Group("ceph", List("tst0", "tst1", "tst2")),
    Group("galera", List("tst3", "tst4", "tst5"))
  )
  private val names = List("tst0", "tst1", "tst2", "tst3", "tst4", "tst5")

  private val good =
    """default_role: admin
      |roles:
      |  viewer:
      |    allow: [facts, version, uptime]
      |  deployer:
      |    allow: [facts, copy, packages]
      |    nodes: [group:ceph, tst3]
      |  admin:
      |    allow: all
      |revoked: ["1A2b", "0x0f"]
      |""".stripMargin

  private def rejects(text: String, part: String): Boolean =
    AccessPolicy.parse(text).left.exists(_.contains(part))

  def main(args: Array[String]): Unit =
    val spec = AccessPolicy.parse(good)
    check("a policy parses", spec.isRight, spec.toString)
    val s = spec.toOption.get
    check(
      "its roles, in order",
      s.roles.map(_.name) == List("viewer", "deployer", "admin") &&
        s.defaultRole == "admin"
    )
    check(
      "a role's nodes and operations",
      s.roles(1).nodes.contains(List("group:ceph", "tst3")) &&
        s.roles(1).allow == Set("facts", "copy", "packages")
    )
    check(
      "allow: all as a plain word",
      AccessPolicy
        .parse("roles:\n  admin:\n    allow: all\n")
        .exists(_.roles.head.allow == Set("all"))
    )
    check(
      "default_role defaults to admin",
      AccessPolicy
        .parse("roles:\n  admin:\n    allow: all\n")
        .exists(_.defaultRole == "admin")
    )
    check(
      "the default role must be a role",
      rejects(
        "default_role: boss\nroles:\n  admin:\n    allow: all\n",
        "not one of the roles"
      )
    )
    check(
      "an unknown operation is refused, naming the known ones",
      rejects(
        "roles:\n  admin:\n    allow: [all]\n  v:\n    allow: [lookatit]\n",
        "unknown operation(s) lookatit"
      )
    )
    check(
      "paths limit a role: parsed, and emitted as a paths line after its role line", {
        val text =
          "default_role: admin\nroles:\n  deployer:\n    allow: [copy, fetch]\n    paths: [/etc/ceph/, /srv/]\n  admin:\n    allow: all\n"
        AccessPolicy
          .parse(text)
          .flatMap(s => AccessPolicy.policyFor(s, "tst0", groups, names))
          .exists(p =>
            p.linesIterator.toList.containsSlice(
              List(
                "role deployer copy,fetch",
                "paths deployer /etc/ceph/,/srv/"
              )
            )
          )
      }
    )
    check(
      "paths limit a role that has only apply-openstack (the image file)", {
        val text =
          "default_role: admin\nroles:\n  builder:\n    allow: [apply-openstack]\n    paths: [/var/lib/orphera/]\n  admin:\n    allow: all\n"
        AccessPolicy
          .parse(text)
          .flatMap(s => AccessPolicy.policyFor(s, "tst0", groups, names))
          .exists(
            _.linesIterator.toList.containsSlice(
              List(
                "role builder apply-openstack",
                "paths builder /var/lib/orphera/"
              )
            )
          )
      }
    )
    check(
      "limits: parsed, and emitted as limit lines after the role line, in the order of the kinds", {
        val text =
          "default_role: admin\nroles:\n  deployer:\n    allow: [apply-access, apply-software]\n" +
            "    limits:\n      units: [ceph-*, chronyd.service]\n      packages: [ceph-*, chrony]\n      users: [ceph]\n" +
            "  admin:\n    allow: all\n"
        AccessPolicy
          .parse(text)
          .flatMap(s => AccessPolicy.policyFor(s, "tst0", groups, names))
          .exists(p =>
            p.linesIterator.toList.containsSlice(
              List(
                "role deployer apply-access,apply-software",
                "limit deployer users ceph",
                "limit deployer packages ceph-*,chrony",
                "limit deployer units ceph-*,chronyd.service"
              )
            ) &&
              orphera.common.Policy
                .parse(p)
                .exists(
                  _.limits("deployer") == Map(
                    "users" -> List("ceph"),
                    "packages" -> List("ceph-*", "chrony"),
                    "units" -> List("ceph-*", "chronyd.service")
                  )
                )
          )
      }
    )
    check(
      "limits: a kind the role has no operation for, an unknown kind, * alone, an empty list and a bad name are refused",
      rejects(
        "roles:\n  d:\n    allow: [facts]\n    limits:\n      packages: [a]\n",
        "limits the operation apply-software"
      ) &&
        rejects(
          "roles:\n  d:\n    allow: [apply-access]\n    limits:\n      users: [a]\n      colours: [b]\n",
          "unknown kind(s) colours"
        ) &&
        rejects(
          "roles:\n  d:\n    allow: [apply-access]\n    limits:\n      users: ['*']\n",
          "users: is a list of names"
        ) &&
        rejects(
          "roles:\n  d:\n    allow: [apply-access]\n    limits:\n      users: []\n",
          "users: is a list of names"
        ) &&
        rejects(
          "roles:\n  d:\n    allow: [apply-access]\n    limits:\n      users: ['a b']\n",
          "users: is a list of names"
        ) &&
        rejects(
          "roles:\n  d:\n    allow: [apply-access]\n    limits: [users]\n",
          "limits: is a mapping"
        )
    )
    check(
      "limits: a role with all may have them (they apply to it as paths do)",
      AccessPolicy
        .parse(
          "default_role: d\nroles:\n  d:\n    allow: all\n    limits:\n      packages: [a]\n"
        )
        .isRight
    )
    check(
      "unlimited: a role with apply-access or apply-software and no limit for a kind is warned about, a role with all or run is not", {
        val text =
          "default_role: admin\nroles:\n  a:\n    allow: [apply-access, apply-software]\n    limits:\n      users: [x]\n      packages: [y]\n" +
            "  b:\n    allow: [apply-software]\n    limits:\n      units: [z]\n      packages: [y]\n" +
            "  c:\n    allow: [facts]\n  r:\n    allow: [run, apply-access]\n  admin:\n    allow: all\n"
        AccessPolicy
          .parse(text)
          .map(AccessPolicy.unlimited)
          .exists(w =>
            w.size == 2 &&
              w.exists(
                _.startsWith(
                  "role a: apply-access with no limit for groups, usergroups"
                )
              ) &&
              w.exists(
                _.startsWith("role a: apply-software with no limit for units")
              )
          )
      }
    )
    check(
      "limitsNames sees a limit line, and agents from 0.1.245 (Go and Scala) can read them",
      AccessPolicy.limitsNames(
        "default_role a\nrole a all\nlimit a users x\n"
      ) &&
        !AccessPolicy.limitsNames("default_role a\nrole a all\n") &&
        AccessPolicy.agentCanLimitNames("0.1.245+go") &&
        AccessPolicy.agentCanLimitNames("0.1.245") &&
        !AccessPolicy.agentCanLimitNames("0.1.244+go") &&
        !AccessPolicy.agentCanLimitNames("0.1.244")
    )
    check(
      "database limits: emitted as limit lines, refused without apply-database, warned about when missing", {
        val text =
          "default_role: admin\nroles:\n  dbops:\n    allow: [apply-database]\n" +
            "    limits:\n      sqlusers: [app_*]\n      databases: [app_*, nova]\n" +
            "  open:\n    allow: [apply-database]\n  admin:\n    allow: all\n"
        val parsed = AccessPolicy.parse(text)
        parsed
          .flatMap(s => AccessPolicy.policyFor(s, "tst0", groups, names))
          .exists(p =>
            p.linesIterator.toList.containsSlice(
              List(
                "role dbops apply-database",
                "limit dbops databases app_*,nova",
                "limit dbops sqlusers app_*"
              )
            )
          ) &&
        parsed
          .map(AccessPolicy.unlimited)
          .exists(w =>
            w.size == 1 &&
              w.exists(
                _.startsWith(
                  "role open: apply-database with no limit for databases, sqlusers"
                )
              )
          ) &&
        rejects(
          "roles:\n  d:\n    allow: [apply-software]\n    limits:\n      databases: [a]\n",
          "limits the operation apply-database"
        )
      }
    )
    check(
      "limitMinAgent: the oldest agent a policy's limit kinds need, with the kinds",
      AccessPolicy.limitMinAgent("default_role a\nrole a all\n").isEmpty &&
        AccessPolicy
          .limitMinAgent(
            "default_role a\nrole a all\nlimit a users x\nlimit a packages y\n"
          )
          .isEmpty &&
        AccessPolicy
          .limitMinAgent("default_role a\nrole a all\nlimit a databases x\n")
          .contains("0.1.247" -> List("databases")) &&
        AccessPolicy
          .limitMinAgent(
            "default_role a\nrole a all\nlimit a sqlusers x\nlimit a databases y\nlimit a users z\n"
          )
          .contains("0.1.247" -> List("sqlusers", "databases")) &&
        AccessPolicy
          .limitMinAgent(
            "default_role a\nrole a all\nlimit a containers x\nlimit a databases y\n"
          )
          .contains("0.1.248" -> List("containers")) &&
        AccessPolicy
          .limitMinAgent("default_role a\nrole a all\nlimit a images q/x*\n")
          .contains("0.1.248" -> List("images")) &&
        AccessPolicy
          .limitMinAgent(
            "default_role a\nrole a all\nlimit a vhosts x\nlimit a rabbitusers y\nlimit a containers z\n"
          )
          .contains("0.1.249" -> List("vhosts", "rabbitusers")) &&
        AccessPolicy
          .limitMinAgent(
            "default_role a\nrole a all\nlimit a vhosts x\nlimit a containers z\n"
          )
          .contains("0.1.248" -> List("containers")) &&
        AccessPolicy.atLeast("0.1.247+go", "0.1.247") &&
        !AccessPolicy.atLeast("0.1.246+go", "0.1.247") &&
        !AccessPolicy.atLeast("0.1.247", "0.1.248")
    )
    check(
      "container limits: emitted as limit lines, an image pattern takes a /, other kinds do not, refused without apply-containers, warned about when missing", {
        val text =
          "default_role: admin\nroles:\n  ctr:\n    allow: [apply-containers]\n" +
            "    limits:\n      images: ['quay.io/openstack.kolla/*', 'localhost/app:1']\n      containers: [app-*]\n" +
            "  open:\n    allow: [apply-containers]\n  admin:\n    allow: all\n"
        val parsed = AccessPolicy.parse(text)
        parsed
          .flatMap(s => AccessPolicy.policyFor(s, "tst0", groups, names))
          .exists(p =>
            p.linesIterator.toList.containsSlice(
              List(
                "role ctr apply-containers",
                "limit ctr containers app-*",
                "limit ctr images quay.io/openstack.kolla/*,localhost/app:1"
              )
            )
          ) &&
        parsed
          .map(AccessPolicy.unlimited)
          .exists(w =>
            w.size == 1 &&
              w.exists(
                _.startsWith(
                  "role open: apply-containers with no limit for containers, images"
                )
              )
          ) &&
        rejects(
          "roles:\n  d:\n    allow: [apply-software]\n    limits:\n      images: [a]\n",
          "limits the operation apply-containers"
        ) &&
        rejects(
          "roles:\n  d:\n    allow: [apply-containers]\n    limits:\n      containers: ['quay.io/x']\n",
          "containers: is a list of names"
        ) &&
        rejects(
          "roles:\n  d:\n    allow: [apply-containers]\n    limits:\n      images: ['*']\n",
          "images: is a list of names"
        )
      }
    )
    check(
      "rabbit limits: emitted as limit lines, refused without apply-rabbit, warned about when missing", {
        val text =
          "default_role: admin\nroles:\n  rmq:\n    allow: [apply-rabbit]\n" +
            "    limits:\n      vhosts: [nova, app_*]\n      rabbitusers: [nova]\n" +
            "  open:\n    allow: [apply-rabbit]\n  admin:\n    allow: all\n"
        val parsed = AccessPolicy.parse(text)
        parsed
          .flatMap(s => AccessPolicy.policyFor(s, "tst0", groups, names))
          .exists(p =>
            p.linesIterator.toList.containsSlice(
              List(
                "role rmq apply-rabbit",
                "limit rmq vhosts nova,app_*",
                "limit rmq rabbitusers nova"
              )
            )
          ) &&
        parsed
          .map(AccessPolicy.unlimited)
          .exists(w =>
            w.size == 1 &&
              w.exists(
                _.startsWith(
                  "role open: apply-rabbit with no limit for vhosts, rabbitusers"
                )
              )
          ) &&
        rejects(
          "roles:\n  d:\n    allow: [apply-software]\n    limits:\n      vhosts: [a]\n",
          "limits the operation apply-rabbit"
        ) &&
        rejects(
          "roles:\n  d:\n    allow: [apply-rabbit]\n    limits:\n      vhosts: ['/']\n",
          "vhosts: is a list of names"
        )
      }
    )
    check(
      "the policy parser (common) reads limit lines and fails closed on a bad one",
      orphera.common.Policy
        .parse(
          "default_role a\nrole a facts\nlimit a users x,y*\nlimit a units u.service\n"
        )
        .exists(
          _.limits("a") == Map(
            "users" -> List("x", "y*"),
            "units" -> List("u.service")
          )
        ) &&
        orphera.common.Policy
          .parse("default_role a\nlimit a users x\n")
          .isLeft &&
        orphera.common.Policy
          .parse("default_role a\nrole a facts\nlimit a users *\n")
          .isLeft
    )
    check(
      "paths must be absolute",
      rejects(
        "roles:\n  d:\n    allow: [copy]\n    paths: [etc/]\n",
        "absolute paths"
      )
    )
    check(
      "paths are refused for a role that can run commands",
      rejects(
        "roles:\n  d:\n    allow: [run, copy]\n    paths: [/etc/]\n",
        "run"
      )
    )
    check(
      "paths are refused for a role that allows no file operation",
      rejects(
        "roles:\n  d:\n    allow: [facts]\n    paths: [/etc/]\n",
        "allows none of them"
      )
    )
    check(
      "a policy naming an operation the agent predates is not placed on it",
      AccessPolicy.unknownOperations(
        "default_role a\nrole a all\nrole v facts,observe\nrole f apply-files,apply-software\n",
        "0.1.213+go"
      ) == List("apply-files", "apply-software") &&
        AccessPolicy
          .unknownOperations("role v facts,observe\n", "0.1.212+go") == List(
          "observe"
        ) &&
        AccessPolicy.unknownOperations(
          "role a all\nrole f apply-access\n",
          "0.1.216"
        ) == Nil &&
        AccessPolicy.unknownOperations(
          "role a all\nrole d apply-database\n",
          "0.1.223+go"
        ) == List("apply-database") &&
        AccessPolicy.unknownOperations(
          "role d apply-database\n",
          "0.1.224+go"
        ) == Nil &&
        AccessPolicy.unknownOperations(
          "role d apply-rabbit\n",
          "0.1.224+go"
        ) == List("apply-rabbit") &&
        AccessPolicy.unknownOperations(
          "role d apply-containers\n",
          "0.1.225+go"
        ) == List("apply-containers") &&
        AccessPolicy.unknownOperations(
          "role d apply-keystone\n",
          "0.1.226+go"
        ) == List("apply-keystone") &&
        AccessPolicy.unknownOperations(
          "role d apply-keystone\n",
          "0.1.227+go"
        ) == Nil &&
        AccessPolicy.unknownOperations(
          "role d apply-openstack\n",
          "0.1.227+go"
        ) == List("apply-openstack") &&
        AccessPolicy.unknownOperations(
          "role d apply-openstack\n",
          "0.1.228+go"
        ) == Nil
    )
    check(
      "limitsPaths sees a paths line",
      AccessPolicy.limitsPaths(
        "default_role a\nrole a copy\npaths a /etc/\n"
      ) &&
        !AccessPolicy.limitsPaths("default_role a\nrole a all\n")
    )
    check(
      "the Go agent from 0.1.212 and the Scala agent from 0.1.218 can limit paths",
      AccessPolicy.agentCanLimitPaths("0.1.212+go") &&
        AccessPolicy.agentCanLimitPaths("0.1.230+go") &&
        !AccessPolicy.agentCanLimitPaths("0.1.211+go") &&
        !AccessPolicy.agentCanLimitPaths("0.1.212") &&
        !AccessPolicy.agentCanLimitPaths("0.1.217") &&
        AccessPolicy.agentCanLimitPaths("0.1.218") &&
        AccessPolicy.agentCanLimitPaths("0.1.230")
    )
    check(
      "the policy parser reads paths lines and fails closed on a bad one",
      orphera.common.Policy
        .parse("default_role a\nrole a copy\npaths a /etc/,/srv/\n")
        .exists(_.paths == Map("a" -> List("/etc/", "/srv/"))) &&
        orphera.common.Policy.parse("default_role a\npaths a /etc/\n").isLeft &&
        orphera.common.Policy
          .parse("default_role a\nrole a copy\npaths a etc\n")
          .isLeft &&
        orphera.common.Policy
          .parse(
            "default_role a\nrole a copy\npaths a /etc/\npaths a /srv/\n"
          )
          .isLeft
    )
    check(
      "pathRefusal: inside, outside, `..`, no paths, and /", {
        val p = orphera.common.Policy(
          "a",
          Map("a" -> Set("copy"), "b" -> Set("copy"), "c" -> Set("copy")),
          Map("a" -> List("/etc/ceph/"), "c" -> List("/"))
        )
        p.pathRefusal("a", "/etc/ceph/ceph.conf").isEmpty &&
        p.pathRefusal("a", "/etc/ceph/new/file").isEmpty &&
        p.pathRefusal("a", "/etc/passwd").isDefined &&
        p.pathRefusal("a", "/etc/ceph/../passwd").isDefined &&
        p.pathRefusal("a", "/etc/cephx/x").isDefined &&
        p.pathRefusal("b", "/etc/passwd").isEmpty &&
        p.pathRefusal("c", "/anything").isEmpty
      }
    )
    check(
      "parseHeld: no policy, a policy, and a cut-off answer",
      AccessPolicy.parseHeld(List("banner", "@@NONE@@")) == Right(None) &&
        AccessPolicy.parseHeld(
          List(
            "x",
            "@@POLICY@@",
            "default_role a",
            "@@REVOKED@@",
            "ab",
            "@@END@@"
          )
        ) == Right(Some(("default_role a\n", "ab\n"))) &&
        AccessPolicy.parseHeld(List("@@POLICY@@", "default_role a")).isLeft &&
        AccessPolicy.parseHeld(List("nothing useful")).isLeft
    )
    check(
      "compare: same, comments ignored; differing lines and revoked list named", {
        val want = "# made\ndefault_role a\nrole a all\n"
        AccessPolicy
          .compare(
            want,
            Set("ab"),
            Some(("default_role a\nrole a all # x\n", "ab\n"))
          )
          .isEmpty &&
        AccessPolicy
          .compare(want, Set.empty, None)
          .exists(_.contains("no policy")) &&
        AccessPolicy
          .compare(
            want,
            Set.empty,
            Some(("default_role a\nrole a facts\n", ""))
          )
          .exists(_.contains("missing: role a all")) &&
        AccessPolicy
          .compare(want, Set("ab"), Some((want, "")))
          .exists(_.contains("revoked list differs"))
      }
    )
    check(
      "an unknown key in a role is refused",
      rejects(
        "roles:\n  admin:\n    allow: all\n    colour: red\n",
        "unknown key"
      )
    )
    check(
      "an unknown top-level key is refused",
      rejects("rolez:\n  admin:\n    allow: all\n", "unknown key")
    )
    check(
      "a role with no allow is refused",
      rejects("roles:\n  admin: {}\n", "allow: is needed")
    )
    check(
      "a role with an empty allow is refused",
      rejects("roles:\n  admin:\n    allow: []\n", "allow: is empty")
    )
    check(
      "a role name must be safe",
      rejects("roles:\n  Admin:\n    allow: all\n", "not a usable name")
    )
    check(
      "a revoked entry must be a serial number",
      rejects(
        "roles:\n  admin:\n    allow: all\nrevoked: [nope!]\n",
        "not a serial number"
      )
    )
    check(
      "a serial written without quotes (YAML would make it a number) is refused",
      rejects(
        "roles:\n  admin:\n    allow: all\nrevoked: [0x0f]\n",
        "in quotes"
      )
    )
    check("not YAML", AccessPolicy.parse("a: [").isLeft)

    check(
      "node selectors are checked against the inventory",
      AccessPolicy.check(s, groups, names).isRight &&
        AccessPolicy
          .check(
            s.copy(roles =
              s.roles.map(r => r.copy(nodes = Some(List("group:cef"))))
            ),
            groups,
            names
          )
          .left
          .exists(_.contains("no node group 'cef'")) &&
        AccessPolicy
          .check(
            s.copy(roles =
              s.roles.map(r => r.copy(nodes = Some(List("tst99"))))
            ),
            groups,
            names
          )
          .left
          .exists(_.contains("no node 'tst99'"))
    )

    val onCeph = AccessPolicy.policyFor(s, "tst0", groups, names)
    check(
      "a node in the group gets the role limited to it",
      onCeph.exists(t =>
        t.contains("role deployer copy,facts,packages") &&
          t.contains("role viewer facts,uptime,version") &&
          t.contains("role admin all") &&
          t.contains("default_role admin")
      ),
      onCeph.toString
    )
    check(
      "a node named directly gets it too",
      AccessPolicy
        .policyFor(s, "tst3", groups, names)
        .exists(_.contains("role deployer"))
    )
    check(
      "another node does not get it, so there the role is refused",
      AccessPolicy
        .policyFor(s, "tst4", groups, names)
        .exists(t =>
          !t.contains("role deployer") && t.contains("role admin all")
        )
    )
    check(
      "the file is what the agent parses",
      names.forall(n =>
        AccessPolicy
          .policyFor(s, n, groups, names)
          .exists(t => orphera.common.Policy.parse(t).isRight)
      )
    )
    check(
      "the revoked list is normalised, sorted and commented",
      AccessPolicy.revokedText(s).linesIterator.toList.drop(1) == List(
        "1a2b",
        "f"
      ) &&
        orphera.common.Policy.parseRevoked(AccessPolicy.revokedText(s)) ==
        Set("1a2b", "f")
    )

    check(
      "agent versions: a plain and a Go one",
      AccessPolicy.versionOf("0.1.211") == Some((0, 1, 211)) &&
        AccessPolicy.versionOf("0.1.211+go") == Some((0, 1, 211)) &&
        AccessPolicy.versionOf("dev").isEmpty
    )
    check(
      "an agent older than the first to apply a policy is refused",
      !AccessPolicy.agentIsNewEnough("0.1.210+go") &&
        !AccessPolicy.agentIsNewEnough("0.1.210") &&
        !AccessPolicy.agentIsNewEnough("dev") &&
        AccessPolicy.agentIsNewEnough("0.1.211") &&
        AccessPolicy.agentIsNewEnough("0.1.211+go") &&
        AccessPolicy.agentIsNewEnough("0.2.0") &&
        AccessPolicy.agentIsNewEnough("0.1.1000")
    )

    check(
      "issue-policy parses",
      Cli.parse(
        List(
          "issue-policy",
          "--nodes",
          "tst0,tst1",
          "--ssh-user",
          "localadmin",
          "--dry-run"
        )
      ) ==
        Right(
          Command.IssuePolicy(
            Some(List("tst0", "tst1")),
            "localadmin",
            None,
            None,
            false,
            true
          )
        ) &&
        Cli.parse(List("issue-policy", "--remove", "--nodes", "tst0")) ==
        Right(
          Command.IssuePolicy(
            Some(List("tst0")),
            "root",
            None,
            None,
            true,
            false
          )
        )
    )
    check(
      "--remove and --dry-run, or --policy, do not go together",
      Cli.parse(List("issue-policy", "--remove", "--dry-run")).isLeft &&
        Cli
          .parse(List("issue-policy", "--remove", "--policy", "x.yaml"))
          .isLeft &&
        Cli.parse(List("issue-policy", "--bogus")).isLeft
    )
    check(
      "a placed policy is audited, a dry run is not",
      AuditLog.isAuditable(Command.IssuePolicy(None, "root", None)) &&
        !AuditLog.isAuditable(
          Command.IssuePolicy(None, "root", None, None, false, true)
        )
    )

    // Early refusals
    val op = orphera.common.Operator
    val early = AccessPolicy
      .parse(
        """roles:
        |  viewer:
        |    allow: [facts, version, uptime]
        |  deployer:
        |    allow: [facts, copy, packages]
        |    nodes: [group:ceph]
        |  admin:
        |    allow: all
        |""".stripMargin
      )
      .toOption
      .get
    def refusal(c: Command, who: orphera.common.Operator) =
      AccessPolicy.earlyRefusal(c, Some(who), None, early, groups, names)
    val viewer = op("alice", "viewer")
    val deployer = op("bob", "deployer")
    val boss = op("carol", "admin")
    val runOn = (n: List[String]) =>
      Command.RunCommand(List("true"), Some(n), 60)
    check(
      "a viewer may read",
      refusal(Command.Facts(None), viewer).isEmpty &&
        refusal(Command.Uptime(Some(List("tst0"))), viewer).isEmpty
    )
    check(
      "a viewer may not run, and the refusal names who, what and the nodes",
      refusal(runOn(List("tst0", "tst1")), viewer).exists(m =>
        m.contains("alice (viewer) may not run commands") &&
          m.contains("tst0, tst1:") &&
          m.contains("operation run") &&
          m.contains("no node was contacted")
      ),
      refusal(runOn(List("tst0", "tst1")), viewer).toString
    )
    check(
      "a viewer may not apply a YAML description, which runs commands on the node",
      refusal(Command.Apply("x.yaml", false, None, false), viewer).isDefined
    )
    check(
      "a Scala description is not guessed at before a node is contacted: the agent enforces",
      refusal(Command.Apply("x.scala", false, None, false), viewer).isEmpty &&
        AccessPolicy
          .callsOf(Command.Apply("x.scala", false, None, false))
          .isEmpty
    )
    check(
      "apply --check makes only the ObserveNode call; a real apply runs commands too",
      AccessPolicy
        .callsOf(Command.Apply("x.yaml", true, None, false))
        .map(_._1) == Some(List("GatherFacts", "ObserveNode")) &&
        AccessPolicy
          .callsOf(Command.Apply("x.yaml", false, None, false))
          .exists(_._1.contains("ExecuteCommand"))
    )
    val demo = java.nio.file.Files.createTempFile("orphera-apply", ".yaml")
    java.nio.file.Files.writeString(
      demo,
      """name: d
        |nodes: [tst0]
        |resources:
        |  - directory: /opt/d
        |  - package: tree
        |  - group: g
        |  - command: c
        |    run: "true"
        |    only_if: "test -d /opt/d"
        |""".stripMargin
    )
    check(
      "an apply makes the typed calls its kinds need, and runs only for a command",
      AccessPolicy.applyMethods(demo.toString, false) ==
        List(
          "GatherFacts",
          "ObserveNode",
          "ApplyFiles",
          "ApplyAccess",
          "ApplySoftware",
          "ExecuteCommand"
        ) &&
        AccessPolicy.applyMethods(demo.toString, true) ==
        List("GatherFacts", "ObserveNode", "ExecuteCommand")
    )
    java.nio.file.Files.writeString(
      demo,
      "name: d\nnodes: [tst0]\nresources:\n  - directory: /opt/d\n  - package: tree\n"
    )
    check(
      "a description with no command needs no ExecuteCommand: a role without run may apply it",
      AccessPolicy.applyMethods(demo.toString, false) ==
        List("GatherFacts", "ObserveNode", "ApplyFiles", "ApplySoftware")
    )
    java.nio.file.Files.deleteIfExists(demo)
    check(
      "a policy may name the observe operation",
      AccessPolicy
        .parse("roles:\n  v:\n    allow: [observe]\n  admin:\n    allow: all\n")
        .isRight &&
        orphera.common.Policy.allows(Set("observe"), "ObserveNode") &&
        !orphera.common.Policy.allows(Set("facts", "uptime"), "ObserveNode")
    )
    check(
      "a deployer may install on a Ceph node, not on a Galera node (where it has no role)",
      refusal(
        Command.Install(List("tree"), Some(List("tst0")), true),
        deployer
      ).isEmpty &&
        refusal(
          Command.Install(List("tree"), Some(List("tst3")), true),
          deployer
        )
          .exists(m =>
            m.contains("tst3:") && m.contains(
              "not in this node's access policy"
            )
          )
    )
    check(
      "a deployer may not run",
      refusal(runOn(List("tst0")), deployer).isDefined
    )
    check(
      "a command for every node is checked against every node",
      refusal(Command.Install(List("tree"), None, true), deployer).exists(m =>
        m.contains("tst3, tst4, tst5:") && !m.contains("tst0")
      )
    )
    check(
      "an admin may do all of it",
      refusal(runOn(names), boss).isEmpty &&
        refusal(Command.Reboot(None, 5, true, 300), boss).isEmpty
    )
    check(
      "a reboot that waits needs the calls it waits with",
      AccessPolicy
        .callsOf(Command.Reboot(None, 5, true, 300))
        .exists(_._1.contains("GetUptime")) &&
        AccessPolicy
          .callsOf(Command.Reboot(None, 5, false, 300))
          .exists(!_._1.contains("GetUptime"))
    )
    check(
      "commands over SSH, playbooks and reports are not checked early",
      List(
        Command.Bootstrap(None, None, "root", None, "/tmp/x.deb"),
        Command.IssueCerts(None, "root", None),
        Command.IssuePolicy(None, "root", None),
        Command.IssuePolicy(None, "root", None, check = true),
        Command.RunPlaybook("x.scala", false, None),
        Command.ShowAuditLog(20),
        Command.Help
      ).forall(c => AccessPolicy.callsOf(c).isEmpty)
    )
    check(
      "a node name that is not in the inventory is left to the normal error",
      refusal(runOn(List("nope")), viewer).isEmpty
    )

    // Kerberos (K2): roles from IPA groups, a mode for each node.
    val krbText = good +
      """kerberos:
        |  realm: R.COM
        |  groups:
        |    orphera-viewers: viewer
        |    orphera-deployers: [deployer, viewer]
        |    orphera-admins: admin
        |  nodes:
        |    accept: [tst3, tst4]
        |    required: [group:ceph]
        |""".stripMargin
    val krb = AccessPolicy.parse(krbText)
    check("a kerberos section parses", krb.isRight, krb.toString)
    val k = krb.toOption.get
    check(
      "its realm, groups, default mode and node lists",
      k.kerberos.exists(x =>
        x.realm == "R.COM" && x.mode == "off" &&
          x.groups == List(
            "orphera-viewers" -> List("viewer"),
            "orphera-deployers" -> List("deployer", "viewer"),
            "orphera-admins" -> List("admin")
          ) && x.accept == List("tst3", "tst4") &&
          x.required == List("group:ceph")
      )
    )
    check(
      "a policy with no kerberos section has none",
      s.kerberos.isEmpty &&
        AccessPolicy
          .policyFor(s, "tst0", groups, names)
          .exists(!_.contains("kerberos"))
    )
    check(
      "the nodes of the section are in the inventory",
      AccessPolicy.check(k, groups, names).isRight
    )
    check(
      "a node that is not in the inventory is an error",
      AccessPolicy
        .parse(krbText.replace("accept: [tst3, tst4]", "accept: [nope]"))
        .toOption
        .exists(sp =>
          AccessPolicy.check(sp, groups, names).left.exists(_.contains("nope"))
        )
    )
    check(
      "a node in both lists is an error",
      AccessPolicy
        .parse(krbText.replace("accept: [tst3, tst4]", "accept: [tst0]"))
        .toOption
        .exists(sp =>
          AccessPolicy.check(sp, groups, names).left.exists(_.contains("both"))
        )
    )
    val tst0 = AccessPolicy.policyFor(k, "tst0", groups, names).toOption.get
    check(
      "a node on required gets the realm, the mode and every group line",
      tst0.linesIterator.filter(_.startsWith("kerberos_")).toList == List(
        "kerberos_realm R.COM",
        "kerberos_mode required",
        "kerberos_group orphera-viewers viewer",
        "kerberos_group orphera-deployers deployer",
        "kerberos_group orphera-deployers viewer",
        "kerberos_group orphera-admins admin"
      ),
      tst0
    )
    val tst3 = AccessPolicy.policyFor(k, "tst3", groups, names).toOption.get
    check("a node on accept says so", tst3.contains("kerberos_mode accept"))
    val tst4 = AccessPolicy.policyFor(k, "tst4", groups, names).toOption.get
    check(
      "a group line for a role that does not apply on the node is left out",
      tst4.contains("kerberos_mode accept") &&
        !tst4.contains("kerberos_group orphera-deployers deployer") &&
        tst4.contains("kerberos_group orphera-deployers viewer"),
      tst4
    )
    check(
      "a node on the default mode off gets no kerberos line",
      AccessPolicy
        .policyFor(k, "tst5", groups, names)
        .exists(!_.contains("kerberos"))
    )
    check(
      "the policy file each node gets is a policy the agent reads (roles come before their groups)",
      tst0.indexOf("role admin") < tst0.indexOf("kerberos_group orphera-admins")
    )
    check(
      "a node whose Kerberos groups give it no role is an error",
      AccessPolicy
        .parse(
          krbText
            .replace("orphera-viewers: viewer", "orphera-viewers: deployer")
            .replace(
              "orphera-deployers: [deployer, viewer]",
              "orphera-deployers: deployer"
            )
            .replace("orphera-admins: admin", "orphera-admins: deployer")
        )
        .toOption
        .exists(sp =>
          AccessPolicy
            .policyFor(sp, "tst4", groups, names)
            .left
            .exists(_.contains("none of the roles"))
        )
    )
    // Kerberos (K3): the early refusal by ticket and groups, per node mode.
    def krbCaller(user: String, gs: String*) =
      CurrentOperator.KrbCaller(s"$user@R.COM", user, gs.toList)
    def early3(
        c: Command,
        cert: Option[orphera.common.Operator],
        krbWho: Option[CurrentOperator.KrbCaller]
    ) = AccessPolicy.earlyRefusal(c, cert, krbWho, k, groups, names)
    val ktest = krbCaller("ktest", "ktest", "orphera-viewers")
    val kadmin = krbCaller("kadmin", "orphera-admins")
    val kunmapped = krbCaller("nobody", "staff")
    check(
      "a ticket's groups give a viewer role; on a required node it may not run",
      early3(runOn(List("tst0")), None, Some(ktest)).exists(m =>
        m.contains("ktest (viewer) may not run commands") &&
          m.contains("tst0:") && m.contains("no node was contacted")
      ),
      early3(runOn(List("tst0")), None, Some(ktest)).toString
    )
    val observing = AccessPolicy
      .parse(
        krbText.replace(
          "allow: [facts, version, uptime]",
          "allow: [facts, version, uptime, observe]"
        )
      )
      .toOption
      .get
    val check1 = Command.Apply("x.yaml", true, None, false)
    check(
      "a viewer by ticket may read; apply --check needs the observe operation",
      early3(Command.Facts(None), None, Some(ktest)).isEmpty &&
        early3(check1, None, Some(ktest)).exists(_.contains("ObserveNode")) &&
        AccessPolicy
          .earlyRefusal(
            check1,
            None,
            Some(ktest),
            observing,
            groups,
            names
          )
          .isEmpty
    )
    check(
      "an admin by group may run anywhere",
      early3(runOn(List("tst0", "tst3", "tst5")), None, Some(kadmin)).isEmpty
    )
    check(
      "on an accept node the groups win over the certificate role",
      early3(runOn(List("tst3")), Some(boss), Some(ktest)).isDefined &&
        early3(runOn(List("tst3")), Some(viewer), Some(kadmin)).isEmpty
    )
    check(
      "on an accept node with no mapped group the certificate role stands",
      early3(runOn(List("tst3")), Some(viewer), Some(kunmapped)).exists(
        _.contains("alice (viewer)")
      ) && early3(runOn(List("tst3")), Some(boss), Some(kunmapped)).isEmpty
    )
    check(
      "on a required node the certificate role is not used",
      early3(runOn(List("tst0")), Some(boss), Some(ktest)).isDefined &&
        early3(runOn(List("tst0")), Some(boss), None).isEmpty
    )
    def noTicket(c: Command, cert: Option[orphera.common.Operator]) =
      AccessPolicy.earlyRefusal(
        c,
        cert,
        None,
        k,
        groups,
        names,
        hasTicket = false
      )
    check(
      "K5: a run with no ticket is refused at once for a node on required, certificate admin or not, naming the nodes",
      noTicket(Command.Facts(None), Some(boss)).exists(m =>
        m.contains("carol (no ticket) may not") &&
          m.contains("tst0, tst1, tst2:") &&
          m.contains("requires a Kerberos ticket") &&
          !m.contains("tst3") && !m.contains("tst5")
      ) &&
        noTicket(Command.Facts(None), None).exists(
          _.contains("this caller (no ticket)")
        ),
      noTicket(Command.Facts(None), Some(boss)).toString
    )
    check(
      "K5: nodes on accept or off are not refused for lack of a ticket, and a run with a ticket is unchanged",
      noTicket(
        Command.Facts(Some(List("tst3", "tst4", "tst5"))),
        Some(boss)
      ).isEmpty &&
        early3(Command.Facts(None), Some(boss), None).isEmpty
    )
    check(
      "a ticket with no mapped group is not guessed at (the agent decides)",
      early3(runOn(List("tst0")), None, Some(kunmapped)).isEmpty
    )
    check(
      "on a node with Kerberos off the ticket is ignored",
      early3(runOn(List("tst5")), None, Some(ktest)).isEmpty &&
        early3(runOn(List("tst5")), Some(viewer), Some(kadmin)).isDefined
    )
    check(
      "a principal gives its account name, lower-cased",
      CurrentOperator.userOf("Alice@R.COM").contains("alice") &&
        CurrentOperator.userOf("host/x@R.COM").isEmpty
    )
    check(
      "roles of groups: each once, in the order of the access.yaml",
      AccessPolicy.rolesForGroups(
        k.kerberos.get,
        List("orphera-admins", "orphera-deployers", "x")
      ) == List("deployer", "viewer", "admin")
    )

    List(
      krbText.replace("realm: R.COM", "realm: r.com") -> "realm",
      krbText.replace("  realm: R.COM\n", "") -> "realm",
      krbText.replace(
        "orphera-viewers: viewer",
        "orphera-viewers: nobody"
      ) -> "not one of the roles",
      krbText.replace(
        "accept: [tst3, tst4]",
        "accept: tst3"
      ) -> "list of node names",
      krbText.replace(
        "  nodes:\n    accept",
        "  nodes:\n    maybe: [tst1]\n    accept"
      ) -> "unknown key",
      krbText.replace("kerberos:\n", "kerberos:\n  mode: strict\n") -> "mode",
      krbText.replace(
        "kerberos:\n",
        "kerberos:\n  colour: red\n"
      ) -> "unknown key",
      good + "kerberos: yes\n" -> "kerberos:"
    ).foreach { case (bad, part) =>
      check(
        s"a bad kerberos section is refused ($part)",
        rejects(bad, part),
        bad
      )
    }
    check(
      "mode: off written without quotes (YAML reads it as false) means off",
      AccessPolicy
        .parse(
          krbText.replace("  realm: R.COM\n", "  realm: R.COM\n  mode: off\n")
        )
        .toOption
        .exists(_.kerberos.exists(_.mode == "off"))
    )
    check(
      "mode: on is not a mode",
      rejects(
        krbText.replace("  realm: R.COM\n", "  realm: R.COM\n  mode: on\n"),
        "mode"
      )
    )
    check(
      "the revoked list takes principals as well as serial numbers",
      AccessPolicy
        .parse(good.replace("\"0x0f\"", "\"0x0f\", \"Mallory@R.COM\""))
        .toOption
        .exists(sp =>
          AccessPolicy
            .revokedText(sp)
            .linesIterator
            .toList
            .contains("mallory@r.com") &&
            AccessPolicy.revokedText(sp).contains("1a2b")
        )
    )
    check(
      "a revoked entry that is neither is refused",
      rejects(good.replace("\"0x0f\"", "\"not a thing\""), "principal")
    )
    check(
      "a policy with kerberos lines is recognised",
      AccessPolicy.usesKerberos(tst0) && !AccessPolicy.usesKerberos(
        tst4.replace("kerberos_", "x_")
      )
    )
    check(
      "a Go agent of 0.1.238 or later and a Scala agent of 0.1.239 or later are given Kerberos",
      AccessPolicy.agentCanUseKerberos("0.1.238+go") &&
        AccessPolicy.agentCanUseKerberos("0.1.300+go") &&
        !AccessPolicy.agentCanUseKerberos("0.1.237+go") &&
        AccessPolicy.agentCanUseKerberos("0.1.239") &&
        AccessPolicy.agentCanUseKerberos("0.1.300") &&
        !AccessPolicy.agentCanUseKerberos("0.1.238")
    )
    check(
      "the shared policy parser reads a Kerberos policy (the Scala agent checks tickets since K4)",
      orphera.common.Policy
        .parse(tst0)
        .exists(p =>
          p.usesKerberos && p.krbRealm == "R.COM" && p.krbGroups.nonEmpty
        ),
      orphera.common.Policy.parse(tst0).toString
    )

    // whoami (what an agent says it sees)
    check(
      "whoami parses, with and without nodes, and refuses an unknown argument",
      Cli.parse(List("whoami")) == Right(Command.Whoami(None)) &&
        Cli.parse(List("whoami", "--nodes", "a, b")) ==
        Right(Command.Whoami(Some(List("a", "b")))) &&
        Cli.parse(List("whoami", "--x")).isLeft
    )
    check(
      "whoami is not checked early (a refused caller must still be able to ask) and is not audited",
      AccessPolicy.callsOf(Command.Whoami(None)).isEmpty &&
        !AuditLog.isAuditable(Command.Whoami(None))
    )
    check(
      "whoami prints the agent's words, or says why there are none",
      Whoami.line(
        "bao1",
        Whoami.Answer(Some("krb=a@R.COM as viewer REFUSED: x"), None)
      ) == "[bao1] krb=a@R.COM as viewer REFUSED: x" &&
        Whoami
          .line("bao1", Whoami.Answer(None, Some("unreachable")))
          .contains("no answer: unreachable") &&
        Whoami
          .line("bao1", Whoami.Answer(None, None))
          .contains("does not say who it sees")
    )

    if failures > 0 then
      println(s"$failures check(s) failed, $passes passed")
      sys.exit(1)
    else println(s"AccessPolicyCheck: all $passes checks passed")
