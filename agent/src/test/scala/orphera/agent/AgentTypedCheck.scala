// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import java.nio.charset.StandardCharsets
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.{Files, Path, Paths}

import io.grpc.Metadata

import orphera.common.*

import MiniJson.{Bool, Nul, Str, strings}

/** Checks the typed calls (ObserveNode, ApplyFiles, ApplyAccess, ApplySoftware,
  * ApplyDatabase, ApplyRabbit, ApplyContainers) and the role's path limits, as
  * the Go agent's tests do. Run with
  * `sbt "agent/Test/runMain orphera.agent.AgentTypedCheck"`. Nothing here needs
  * root: what would change users, mounts or packages is checked only through
  * its refusals.
  */
object AgentTypedCheck:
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

  private def files(actions: FileAction.Action*): ApplyReply =
    TypedFiles.apply(actions.toList.map(a => FileAction(a)))

  private def text(p: Path): String =
    new String(Files.readAllBytes(p), StandardCharsets.UTF_8)

  /** ApplyKeystone and its two reads, against a fake Keystone. */
  private def keystoneChecks(): Unit =
    def spec(
        url: String,
        name: String,
        password: String,
        services: List[KeystoneServiceSpec] = Nil,
        roles: List[String] = Nil,
        domain: Option[KeystoneDomainSpec] = None,
        admin: String = "adminpw"
    ): EnsureKeystoneEntries =
      EnsureKeystoneEntries(
        keystone = Some(KeystoneAccess(url = url, adminPassword = admin)),
        name = name,
        password = password,
        project = "service",
        roles = roles,
        services = services,
        domain = domain
      )
    def svc(name: String, kind: String, url: String): KeystoneServiceSpec =
      KeystoneServiceSpec(name = name, serviceType = kind, url = url)
    def run(actions: KeystoneAction.Action*): ApplyReply =
      TypedKeystone.apply(actions.toList.map(a => KeystoneAction(a)))
    def ens(e: EnsureKeystoneEntries): KeystoneAction.Action =
      KeystoneAction.Action.Ensure(e)
    def rm(r: RemoveKeystoneEntries): KeystoneAction.Action =
      KeystoneAction.Action.Remove(r)
    def registered(e: EnsureKeystoneEntries): Map[String, String] =
      val lines = e.services.map(s =>
        List(s.name, s.serviceType, s.url, s.adminUrl).mkString("\t")
      )
      val domainArgs = e.domain.toList.flatMap(d =>
        List(
          "domain" -> d.name,
          "domain_admin" -> d.admin,
          "domain_password" -> d.password
        )
      )
      TypedKeystone.observeEntries(
        e.keystone.fold("")(_.url),
        Map(
          "admin_password" -> e.keystone.fold("")(_.adminPassword),
          "name" -> e.name,
          "password" -> e.password,
          "project" -> e.project,
          "roles" -> e.roles.mkString(","),
          "services" -> lines.mkString("\n")
        ) ++ domainArgs
      )
    def exists(r: RemoveKeystoneEntries): Map[String, String] =
      TypedKeystone.observeExists(
        r.keystone.fold("")(_.url),
        Map(
          "admin_password" -> r.keystone.fold("")(_.adminPassword),
          "name" -> r.name,
          "service_types" -> r.serviceTypes.mkString(","),
          "domain" -> r.domain
        )
      )
    def withKeystone(body: FakeKeystone => Unit): Unit =
      val k = new FakeKeystone("adminpw")
      try body(k)
      finally k.stop()

    withKeystone { k =>
      val e = spec(
        k.url,
        "placement",
        "pw1",
        List(svc("placement", "placement", "http://tst13:8780")),
        List("reader")
      )
      val r = run(ens(e))
      check(
        "keystone: ensure makes the entries",
        r.error.isEmpty && r.completed == 1,
        r.toString
      )
      val project = k.idOf(k.projects, "name", "service")
      val user = k.idOf(k.users, "name", "placement")
      check(
        "keystone: the project, the user and its password",
        project.isDefined && user.exists(u =>
          k.users(u)("password") == "pw1" && k.users(u)(
            "domain_id"
          ) == "default"
        ),
        k.users.toString
      )
      check(
        "keystone: admin is granted in the project",
        (for p <- project; u <- user yield k.grants(s"project/$p/$u/r-admin"))
          .contains(true)
      )
      check(
        "keystone: the extra role is made",
        k.idOf(k.roles, "name", "reader").isDefined
      )
      val serviceRole = k.idOf(k.roles, "name", "service")
      check(
        "keystone: the role service is made and granted in the project",
        serviceRole.isDefined && (for p <- project; u <- user; r <- serviceRole
        yield k.grants.contains(s"project/$p/$u/$r")).contains(true),
        k.grants.toString
      )
      serviceRole.foreach { r =>
        for p <- project; u <- user do k.grants -= s"project/$p/$u/$r"
      }
      val withoutGrant = registered(e)
      check(
        "keystone: a registration without the grant of service is no",
        withoutGrant.get("registered").contains("no") &&
          withoutGrant.get("why").exists(_.contains("role service")),
        withoutGrant.toString
      )
      check(
        "keystone: ensure grants service again",
        run(ens(e)).error.isEmpty && registered(e) == Map(
          "registered" -> "yes"
        ),
        registered(e).toString
      )
      check(
        "keystone: the service has its three endpoints at the URL",
        k.services.size == 1 && k.endpoints.size == 3 &&
          k.endpoints.values.forall(ep =>
            ep("url") == "http://tst13:8780" && ep("region_id") == "RegionOne"
          ) &&
          k.endpoints.values.map(_("interface")).toSet ==
          Set("public", "internal", "admin"),
        k.endpoints.toString
      )
      check(
        "keystone: the check passes after ensure",
        registered(e) == Map("registered" -> "yes"),
        registered(e).toString
      )
      k.writes.clear()
      check(
        "keystone: a second ensure makes nothing",
        run(ens(e)).error.isEmpty && k.written("POST") == 0 &&
          k.written("DELETE") == 0 && k.written("PATCH /endpoints") == 0,
        k.writes.toString
      )
    }

    withKeystone { k =>
      val swift = KeystoneServiceSpec(
        name = "swift",
        serviceType = "object-store",
        url = "http://tst0:8080/v1/AUTH_%(tenant_id)s",
        adminUrl = "http://tst0:8080/v1"
      )
      val r = run(ens(spec(k.url, "rgw", "pw", List(swift))))
      val byInterface =
        k.endpoints.values.map(ep => ep("interface") -> ep("url")).toMap
      check(
        "keystone: the admin endpoint takes admin_url and a template URL is accepted",
        r.error.isEmpty && byInterface == Map(
          "public" -> swift.url,
          "internal" -> swift.url,
          "admin" -> swift.adminUrl
        ),
        s"${r.error} $byInterface"
      )
    }

    withKeystone { k =>
      val e = spec(
        k.url,
        "nova",
        "pw",
        List(svc("nova", "compute", "http://tst14:8774/v2.1"))
      )
      val before = registered(e)
      check(
        "keystone: nothing registered yet is no, with a reason",
        before.get("registered").contains("no") && before.contains("why"),
        before.toString
      )
      run(ens(e))
      k.users(k.idOf(k.users, "name", "nova").getOrElse(""))("password") =
        "other"
      check(
        "keystone: a changed password is no",
        registered(e).get("registered").contains("no")
      )
      run(ens(e))
      check(
        "keystone: ensure puts the password right",
        registered(e).get("registered").contains("yes")
      )
      k.endpoints.values
        .find(_("interface") == "internal")
        .foreach(ep => ep("url") = "http://old:1")
      val wrong = registered(e)
      check(
        "keystone: a wrong endpoint URL is no and names the interface",
        wrong.get("registered").contains("no") &&
          wrong.getOrElse("why", "").contains("internal"),
        wrong.toString
      )
      k.writes.clear()
      run(ens(e))
      check(
        "keystone: only the wrong endpoint is changed",
        k.written("PATCH /endpoints") == 1 && k.written("POST") == 0,
        k.writes.toString
      )
      k.endpoints.filterInPlace((_, ep) => ep("interface") != "admin")
      check(
        "keystone: a missing endpoint is no",
        registered(e).getOrElse("why", "").contains("admin")
      )
    }

    withKeystone { k =>
      val plain = spec(k.url, "magnum", "pw")
      run(ens(plain))
      val withRole = plain.copy(roles = List("heat_stack_owner"))
      check(
        "keystone: a missing role is no",
        registered(withRole).getOrElse("why", "").contains("heat_stack_owner")
      )
      run(ens(withRole))
      check(
        "keystone: the role is made",
        registered(withRole).get("registered").contains("yes")
      )
    }

    def heat(url: String): EnsureKeystoneEntries =
      spec(
        url,
        "heat",
        "pw",
        List(
          svc("heat", "orchestration", "http://tst20:8004/v1/%(tenant_id)s")
        ),
        domain = Some(
          KeystoneDomainSpec(
            name = "heat",
            description = "Stack projects and users",
            admin = "heat_domain_admin",
            password = "dpw"
          )
        )
      )
    withKeystone { k =>
      val e = heat(k.url)
      val r = run(ens(e))
      val domain = k.idOf(k.domains, "name", "heat")
      val admin = k.idOf(k.users, "name", "heat_domain_admin")
      check(
        "keystone: a domain, its admin and the admin role on it",
        r.error.isEmpty && domain.isDefined && admin.isDefined &&
          (for d <- domain; a <- admin
          yield k.users(a)("domain_id") == d &&
            k.grants.contains(s"domain/$d/$a/r-admin")).contains(true),
        s"${r.error} ${k.domains} ${k.users}"
      )
      check(
        "keystone: the check passes with a domain",
        registered(e).get("registered").contains("yes"),
        registered(e).toString
      )
      for d <- domain; a <- admin do k.grants -= s"domain/$d/$a/r-admin"
      check(
        "keystone: a domain admin without the role is no",
        registered(e).getOrElse("why", "").contains("does not hold admin")
      )
      run(ens(e))
      check(
        "keystone: ensure puts the domain admin right",
        registered(e).get("registered").contains("yes")
      )
      // The service made a user and a project of its own in its domain.
      for d <- domain do
        k.users("u-stack") = scala.collection.mutable.Map(
          "name" -> "stack_user",
          "domain_id" -> d
        )
        k.projects("p-stack") = scala.collection.mutable.Map(
          "name" -> "stack_project",
          "domain_id" -> d
        )
      val gone = RemoveKeystoneEntries(
        keystone = e.keystone,
        name = "heat",
        serviceTypes = List("orchestration", "cloudformation"),
        domain = "heat"
      )
      check(
        "keystone: exists says yes while the registration is there",
        exists(gone) == Map("exists" -> "yes"),
        exists(gone).toString
      )
      val removed = run(rm(gone))
      check(
        "keystone: remove deletes the services, the user and the domain with what is in it",
        removed.error.isEmpty && k.services.isEmpty && k.endpoints.isEmpty &&
          k.domains.size == 1 && k.projects.size == 2 &&
          k.users.values.forall(_("name") == "admin"),
        s"${removed.error} ${k.services} ${k.domains} ${k.projects} ${k.users}"
      )
      check(
        "keystone: exists says no afterwards",
        exists(gone) == Map("exists" -> "no")
      )
      k.writes.clear()
      check(
        "keystone: removing again does nothing",
        run(rm(gone)).error.isEmpty && k.written("DELETE") == 0,
        k.writes.toString
      )
    }

    withKeystone { k =>
      val e = spec(
        k.url,
        "glance",
        "pw",
        List(svc("glance", "image", "http://tst13:9292"))
      )
      run(ens(e))
      val r = run(
        rm(
          RemoveKeystoneEntries(
            keystone = e.keystone,
            name = "glance",
            serviceTypes = List("image")
          )
        )
      )
      check(
        "keystone: remove without a domain",
        r.error.isEmpty && k.idOf(k.users, "name", "glance").isEmpty &&
          k.services.isEmpty && k.endpoints.isEmpty &&
          k.idOf(k.projects, "name", "service").isDefined,
        r.toString
      )
    }

    withKeystone { k =>
      val bad =
        spec(k.url, "placement", "svc-secret", admin = "wrong-admin-secret")
      val r = run(ens(bad))
      check(
        "keystone: a refused admin login is an error that hides the passwords",
        r.error.contains("token request for admin failed: HTTP 401") &&
          !r.error.contains("wrong-admin-secret") &&
          !r.error.contains("svc-secret") && r.completed == 0,
        r.toString
      )
      val two = run(
        ens(spec(k.url, "a", "pw")),
        ens(spec(k.url, "b", "pw", admin = "nope")),
        ens(spec(k.url, "c", "pw"))
      )
      check(
        "keystone: it stops at the first action that fails",
        two.completed == 1 && two.error.contains(
          "ensure keystone entries of b"
        ),
        two.toString
      )
    }

    val closed =
      val k = new FakeKeystone("adminpw")
      val u = k.url
      k.stop()
      u
    val unreachable =
      spec(closed, "nova", "pw", List(svc("nova", "compute", "http://x:1")))
    check(
      "keystone: a Keystone that is not there is no, with a reason",
      registered(unreachable).get("registered").contains("no") &&
        registered(unreachable).contains("why") &&
        exists(
          RemoveKeystoneEntries(
            keystone = unreachable.keystone,
            name = "nova",
            serviceTypes = List("compute")
          )
        ).get("exists").contains("no") &&
        run(ens(unreachable)).error.nonEmpty
    )

    val tmp = Files.createTempDirectory("keystone-ca")
    val garbage = tmp.resolve("garbage.crt")
    Files.write(garbage, "not a certificate".getBytes(StandardCharsets.UTF_8))
    def withCa(ca: String): ApplyReply =
      val e = spec("https://127.0.0.1:9", "x", "pw")
      run(
        ens(
          e.copy(keystone = e.keystone.map(_.copy(ca = ca)))
        )
      )
    check(
      "keystone: a CA file that is missing or has no certificate is an error",
      withCa(tmp.resolve("missing.crt").toString).error
        .contains("cannot read the CA file") &&
        withCa(garbage.toString).error.contains("no certificate in the CA file")
    )

    val good = spec(
      "https://tst6:5000",
      "placement",
      "pw",
      List(svc("p", "placement", "http://tst13:8780"))
    )
    val refusals: Map[String, EnsureKeystoneEntries] = Map(
      "no Keystone" -> good.copy(keystone = None),
      "a Keystone URL" -> good.copy(keystone =
        good.keystone.map(_.copy(url = "ftp://x"))
      ),
      "a space in a URL" -> good.copy(keystone =
        good.keystone.map(_.copy(url = "https://a b:5000"))
      ),
      "a relative CA" -> good.copy(keystone =
        good.keystone.map(_.copy(ca = "ca.crt"))
      ),
      "an empty admin password" -> good.copy(keystone =
        good.keystone.map(_.copy(adminPassword = ""))
      ),
      "a user name" -> good.copy(name = "a b"),
      "a project" -> good.copy(project = ""),
      "an empty password" -> good.copy(password = ""),
      "a role" -> good.copy(roles = List("a/b")),
      "a service type" -> good.copy(services =
        List(svc("p", "x y", "http://h:1"))
      ),
      "an endpoint URL" -> good.copy(services =
        List(svc("p", "t", "tst13:8780"))
      ),
      "a domain name" -> good.copy(domain =
        Some(KeystoneDomainSpec(name = "a'b", admin = "x", password = "p"))
      ),
      "a domain admin password" -> good.copy(domain =
        Some(KeystoneDomainSpec(name = "a", admin = "x"))
      )
    )
    val notRefused = refusals
      .filter((_, e) =>
        val r = run(ens(e))
        r.error.isEmpty || r.completed != 0
      )
      .keys
      .toList
    check(
      "keystone: bad names, URLs and passwords are refused before any call",
      notRefused.isEmpty,
      notRefused.toString
    )
    check(
      "keystone: a bad name is refused on removal, and an empty action",
      run(
        rm(RemoveKeystoneEntries(keystone = good.keystone, name = "x y"))
      ).error.nonEmpty && TypedKeystone
        .apply(List(KeystoneAction()))
        .error
        .contains("does not know")
    )
    check(
      "keystone: bad probe arguments are refused",
      List(
        () =>
          TypedKeystone.observeEntries(
            "https://tst6:5000",
            Map(
              "name" -> "a b",
              "password" -> "p",
              "project" -> "service",
              "admin_password" -> "x"
            )
          ),
        () =>
          TypedKeystone.observeEntries(
            "https://tst6:5000",
            Map(
              "name" -> "a",
              "password" -> "p",
              "project" -> "service",
              "admin_password" -> "x",
              "services" -> "only\tthree\tfields"
            )
          ),
        () =>
          TypedKeystone.observeExists(
            "file:///etc",
            Map("name" -> "a", "admin_password" -> "x")
          )
      ).forall(f => scala.util.Try(f()).isFailure)
    )
    withKeystone { k =>
      val e = spec(
        k.url,
        "cinder",
        "pw",
        List(svc("cinder", "volumev3", "http://tst10:8776"))
      )
      run(ens(e))
      val item = Observe.item(
        Observation(
          id = 3,
          kind = "keystone_entries",
          target = k.url,
          args = Map(
            "admin_password" -> "adminpw",
            "name" -> "cinder",
            "password" -> "pw",
            "project" -> "service",
            "services" -> "cinder\tvolumev3\thttp://tst10:8776\t"
          )
        )
      )
      check(
        "keystone: the read is an ObserveNode kind",
        item.error.isEmpty && item.values.get("registered").contains("yes"),
        item.toString
      )
    }
    check(
      "keystone: its own policy operation",
      Policy.operationOf("ApplyKeystone").contains("apply-keystone")
    )

  /** ApplyOpenstack and its two reads, against a fake Keystone and Nova. */
  private def openstackChecks(): Unit =
    def access(url: String, admin: String = "adminpw"): Option[KeystoneAccess] =
      Some(KeystoneAccess(url = url, adminPassword = admin))
    def flavor(
        url: String,
        id: String,
        ram: Int,
        admin: String = "adminpw"
    ): EnsureOpenstackFlavor =
      EnsureOpenstackFlavor(
        keystone = access(url, admin),
        id = id,
        name = s"orphera.$id",
        ram = ram,
        vcpus = 2,
        disk = 30
      )
    def run(actions: OpenstackAction.Action*): ApplyReply =
      TypedOpenstack.apply(actions.toList.map(a => OpenstackAction(a)))
    def flavorProbe(
        url: String,
        e: EnsureOpenstackFlavor
    ): Map[String, String] =
      TypedOpenstack.observeFlavor(
        url,
        Map(
          "admin_password" -> "adminpw",
          "id" -> e.id,
          "name" -> e.name,
          "ram" -> e.ram.toString,
          "vcpus" -> e.vcpus.toString,
          "disk" -> e.disk.toString
        )
      )
    def pairProbe(url: String, args: (String, String)*): Map[String, String] =
      TypedOpenstack.observeKeypair(
        url,
        Map("admin_password" -> "adminpw") ++ args
      )
    def withCloud(body: FakeCloud => Unit): Unit =
      val c = new FakeCloud("adminpw")
      try body(c)
      finally c.stop()

    withCloud { c =>
      val e = flavor(c.url, "k8s", 3072)
      check(
        "openstack: a flavor that is not there reads as not there",
        flavorProbe(c.url, e) == Map("exists" -> "no", "matches" -> "no")
      )
      val r = run(OpenstackAction.Action.EnsureFlavor(e))
      check(
        "openstack: ensure makes the flavor",
        r.error.isEmpty && r.completed == 1 && c.written("POST /flavors") == 1,
        r.toString
      )
      check(
        "openstack: the flavor now reads as wanted",
        flavorProbe(c.url, e) == Map("exists" -> "yes", "matches" -> "yes")
      )
      run(OpenstackAction.Action.EnsureFlavor(e))
      check(
        "openstack: a second run changes nothing",
        c.written("POST /flavors") == 1 && c.written("DELETE") == 0
      )
      val bigger = flavor(c.url, "k8s", 4096)
      check(
        "openstack: other values read as existing but different",
        flavorProbe(c.url, bigger) == Map("exists" -> "yes", "matches" -> "no")
      )
      val again = run(OpenstackAction.Action.EnsureFlavor(bigger))
      check(
        "openstack: a different flavor is deleted and made again",
        again.error.isEmpty && c.written("DELETE /flavors/k8s") == 1 &&
          c.written("POST /flavors") == 2,
        c.writes.toString
      )
      val gone = run(
        OpenstackAction.Action.RemoveFlavor(
          RemoveOpenstackFlavor(keystone = access(c.url), id = "k8s")
        )
      )
      check(
        "openstack: remove deletes the flavor",
        gone.error.isEmpty && c.flavors.isEmpty,
        gone.toString
      )
      val before = c.writes.size
      run(
        OpenstackAction.Action.RemoveFlavor(
          RemoveOpenstackFlavor(keystone = access(c.url), id = "k8s")
        )
      )
      check(
        "openstack: removing what is not there writes nothing",
        c.writes.size == before
      )
    }

    withCloud { c =>
      val dir = Files.createTempDirectory("openstack-keys")
      val file = dir.resolve("keys").resolve("pair.pem")
      val e = EnsureOpenstackKeypair(
        keystone = access(c.url),
        name = "orphera-magnum",
        project = "admin",
        privateKeyFile = file.toString
      )
      val probe = List("name" -> "orphera-magnum", "project" -> "admin")
      check(
        "openstack: a key pair that is not there reads as not there",
        pairProbe(c.url, probe*) == Map("exists" -> "no")
      )
      val r = run(OpenstackAction.Action.EnsureKeypair(e))
      check(
        "openstack: ensure makes the key pair for admin",
        r.error.isEmpty && c.keypairs.get("admin").exists(_("orphera-magnum")),
        r.toString
      )
      check(
        "openstack: the private half is kept, readable by its owner only",
        text(file) == "-----PRIVATE orphera-magnum-----\n" && {
          val perms = Files.getPosixFilePermissions(file)
          perms.size == 2 && perms.contains(PosixFilePermission.OWNER_READ) &&
          perms.contains(PosixFilePermission.OWNER_WRITE)
        },
        Files.getPosixFilePermissions(file).toString
      )
      run(OpenstackAction.Action.EnsureKeypair(e))
      check(
        "openstack: a second run changes nothing",
        c.written("POST /os-keypairs") == 1 &&
          pairProbe(c.url, probe*) == Map("exists" -> "yes")
      )
      val rm = RemoveOpenstackKeypair(
        keystone = access(c.url),
        name = "orphera-magnum",
        project = "admin"
      )
      run(OpenstackAction.Action.RemoveKeypair(rm))
      check(
        "openstack: remove deletes the key pair, once",
        c.keypairs.get("admin").forall(_.isEmpty) &&
          {
            val n = c.writes.size
            run(OpenstackAction.Action.RemoveKeypair(rm))
            c.writes.size == n
          }
      )
    }

    withCloud { c =>
      c.users("trove") = "trovepw"
      c.scoped("trove") = "service"
      val e = EnsureOpenstackKeypair(
        keystone = access(c.url),
        name = "trove-mgmt",
        user = "trove",
        password = "trovepw",
        project = "service"
      )
      run(OpenstackAction.Action.EnsureKeypair(e))
      check(
        "openstack: a key pair of another user belongs to that user",
        c.keypairs.get("trove").exists(_("trove-mgmt")) &&
          c.keypairs.get("admin").forall(_.isEmpty)
      )
      val args = List(
        "name" -> "trove-mgmt",
        "user" -> "trove",
        "password" -> "trovepw",
        "project" -> "service"
      )
      check(
        "openstack: it reads as there for its owner",
        pairProbe(c.url, args*) == Map("exists" -> "yes")
      )
      val wrong =
        pairProbe(c.url, args.toMap.updated("password", "guess-secret").toList*)
      check(
        "openstack: a wrong password is no, with a reason that hides it",
        wrong.get("exists").contains("no") &&
          wrong
            .get("why")
            .exists(w => w.nonEmpty && !w.contains("guess-secret")),
        wrong.toString
      )
    }

    withCloud { c =>
      val bad = flavor(c.url, "b", 1024, admin = "wrong-admin-secret")
      val r = run(OpenstackAction.Action.EnsureFlavor(bad))
      check(
        "openstack: a refused login is an error that hides the password",
        r.error.contains("ensure flavor b") &&
          r.error.contains("token request for admin failed: HTTP 401") &&
          !r.error.contains("wrong-admin-secret") && r.completed == 0,
        r.toString
      )
      val two = run(
        OpenstackAction.Action.EnsureFlavor(flavor(c.url, "a", 1024)),
        OpenstackAction.Action.EnsureFlavor(bad),
        OpenstackAction.Action.EnsureFlavor(flavor(c.url, "c", 1024))
      )
      check(
        "openstack: it stops at the first action that fails",
        two.completed == 1 && two.error.contains("ensure flavor b") &&
          c.flavors.size == 1,
        two.toString
      )
    }

    val dead = new FakeCloud("adminpw")
    val deadUrl = dead.url
    dead.stop()
    val ghost = flavor(deadUrl, "k8s", 1024)
    val seen = flavorProbe(deadUrl, ghost)
    check(
      "openstack: a cloud that is not there is no, with a reason",
      seen.get("exists").contains("no") && seen.get("matches").contains("no") &&
        seen.get("why").exists(_.nonEmpty) &&
        run(OpenstackAction.Action.EnsureFlavor(ghost)).error.nonEmpty,
      seen.toString
    )

    val url = "http://127.0.0.1:1"
    val refused = List(
      "flavor id" -> OpenstackAction.Action.EnsureFlavor(
        flavor(url, "a b", 1)
      ),
      "memory" -> OpenstackAction.Action.EnsureFlavor(flavor(url, "a", 0)),
      "no cloud" -> OpenstackAction.Action.EnsureFlavor(
        EnsureOpenstackFlavor(id = "a", name = "n", ram = 1, vcpus = 1)
      ),
      "key pair name" -> OpenstackAction.Action.EnsureKeypair(
        EnsureOpenstackKeypair(
          keystone = access(url),
          name = "a/b",
          project = "admin"
        )
      ),
      "owner without a password" -> OpenstackAction.Action.EnsureKeypair(
        EnsureOpenstackKeypair(
          keystone = access(url),
          name = "a",
          user = "bob",
          project = "admin"
        )
      ),
      "relative key file" -> OpenstackAction.Action.EnsureKeypair(
        EnsureOpenstackKeypair(
          keystone = access(url),
          name = "a",
          project = "admin",
          privateKeyFile = "rel.pem"
        )
      ),
      "nothing" -> OpenstackAction.Action.Empty
    )
    check(
      "openstack: invalid requests are refused before any call",
      refused.forall((_, a) => run(a).error.nonEmpty),
      refused.filter((_, a) => run(a).error.isEmpty).map(_._1).toString
    )
    check(
      "openstack: its own policy operation",
      Policy.operationOf("ApplyOpenstack").contains("apply-openstack")
    )

  /** The reads of a wait: an HTTP endpoint that answers, a TCP port that
    * accepts. The TLS side is covered by the Go agent's tests.
    */
  private def netChecks(): Unit =
    val server = com.sun.net.httpserver.HttpServer
      .create(new java.net.InetSocketAddress("127.0.0.1", 0), 0)
    def reply(path: String, code: Int, text: String, location: String = "") =
      server.createContext(
        path,
        exchange =>
          val bytes = text.getBytes(StandardCharsets.UTF_8)
          if location.nonEmpty then
            exchange.getResponseHeaders.add("Location", location)
          exchange.sendResponseHeaders(code, bytes.length.toLong)
          exchange.getResponseBody.write(bytes)
          exchange.close()
      )
    reply("/ok", 200, "service is READY now")
    reply("/missing", 404, "no")
    reply("/moved", 302, "", "/ok")
    server.start()
    try
      val base = s"http://127.0.0.1:${server.getAddress.getPort}"
      def read(target: String, args: Map[String, String] = Map.empty) =
        Observe.item(
          Observation(
            id = 1,
            kind = "http_answer",
            target = target,
            args = args
          )
        )
      def answered(target: String, args: Map[String, String] = Map.empty) =
        read(target, args).values.get("answered")
      check(
        "net: an endpoint that answers 200 is answered",
        read(s"$base/ok").values ==
          Map("answered" -> "yes", "code" -> "200", "why" -> ""),
        read(s"$base/ok").toString
      )
      check(
        "net: 404 is no answer unless listed",
        read(s"$base/missing").values.get("code").contains("404") &&
          answered(s"$base/missing").contains("no") &&
          answered(s"$base/missing", Map("status" -> "200, 404"))
            .contains("yes")
      )
      check(
        "net: a redirect is not followed",
        read(s"$base/moved").values.get("code").contains("302") &&
          answered(s"$base/moved").contains("no") &&
          answered(s"$base/moved", Map("status" -> "302")).contains("yes")
      )
      check(
        "net: the body must hold the text",
        answered(s"$base/ok", Map("contains" -> "READY")).contains("yes") &&
          answered(s"$base/ok", Map("contains" -> "BROKEN")).contains("no")
      )
      check(
        "net: any of several URLs answering counts",
        answered(s"$base/missing", Map("also" -> s"$base/ok")).contains("yes")
      )
      check(
        "net: resolve sends a name to the address given",
        answered(
          s"http://svc.test:${server.getAddress.getPort}/ok",
          Map("resolve" -> s"svc.test:${server.getAddress.getPort}:127.0.0.1")
        ).contains("yes")
      )
      check(
        "net: a CA file that is not there is no answer, not an error",
        read(s"$base/ok", Map("ca" -> "/no/such/ca.crt")).values
          .get("answered")
          .contains("no")
      )
      check(
        "net: nothing listening is no answer",
        answered("http://127.0.0.1:1/").contains("no")
      )
      check(
        "net: a bad description is an error",
        List(
          read("ftp://x/"),
          read(s"$base/ok", Map("status" -> "ok")),
          read(s"$base/ok", Map("status" -> "99")),
          read(s"$base/ok", Map("contains" -> "p\u00e4")),
          read(s"$base/ok", Map("resolve" -> "a:b")),
          read(s"$base/ok", Map("resolve" -> "a:80:host"))
        ).forall(_.error.nonEmpty)
      )
      val listener = new java.net.ServerSocket(
        0,
        1,
        java.net.InetAddress.getByName("127.0.0.1")
      )
      val addr = s"127.0.0.1:${listener.getLocalPort}"
      def port(target: String) =
        Observe.item(Observation(id = 2, kind = "tcp_port", target = target))
      check(
        "net: a listening port is open",
        port(addr).values.get("open").contains("yes"),
        port(addr).toString
      )
      listener.close()
      check(
        "net: a closed port is not open",
        port(addr).values.get("open").contains("no")
      )
      check(
        "net: a bad host or port is an error",
        List("127.0.0.1", ":80", "a b:80", "h:0", "h:99999", "h:x", "h;rm:80")
          .forall(t => port(t).error.nonEmpty)
      )
    finally server.stop(0)

  private def glanceChecks(): Unit =
    def access(url: String, admin: String = "adminpw"): Option[KeystoneAccess] =
      Some(KeystoneAccess(url = url, adminPassword = admin))
    def run(actions: OpenstackAction.Action*): ApplyReply =
      TypedOpenstack.apply(actions.toList.map(a => OpenstackAction(a)))
    val tmp = Files.createTempDirectory("glance")
    def imageFile(text: String): String =
      val f = Files.createTempFile(tmp, "disk", ".img")
      Files.write(f, text.getBytes(StandardCharsets.UTF_8))
      f.toString
    def spec(url: String, file: String): EnsureOpenstackImage =
      EnsureOpenstackImage(
        keystone = access(url),
        name = "guest-image",
        file = file,
        tags = List("guest", "mysql"),
        properties = Map("hw_rng_model" -> "virtio"),
        diskFormat = "qcow2",
        visibility = "public"
      )
    def args(e: EnsureOpenstackImage): Map[String, String] = Map(
      "admin_password" -> "adminpw",
      "name" -> e.name,
      "tags" -> e.tags.mkString(","),
      "visibility" -> e.visibility,
      "disk_format" -> e.diskFormat,
      "properties" -> e.properties.map((k, v) => s"$k=$v").mkString("\n")
    )
    def remove(url: String): RemoveOpenstackImage =
      RemoveOpenstackImage(
        keystone = access(url),
        name = "guest-image",
        tags = List("guest")
      )
    def withCloud(body: FakeCloud => Unit): Unit =
      val c = new FakeCloud("adminpw")
      try body(c)
      finally c.stop()

    val oldEvery = TypedGlance.activeEveryMillis
    val oldFor = TypedGlance.activeForMillis
    TypedGlance.activeEveryMillis = 1L
    TypedGlance.activeForMillis = 200L
    try
      withCloud { c =>
        val file = imageFile("QFI" + "0" * 1000)
        val e = spec(c.url, file)
        check(
          "glance: an image that is not there reads as not there",
          TypedGlance.observeImage(c.url, args(e)) ==
            Map("exists" -> "no", "matches" -> "no")
        )
        val r = run(OpenstackAction.Action.EnsureImage(e))
        check(
          "glance: ensure makes the image and uploads the file",
          r.error.isEmpty && r.completed == 1 && c.images.size == 1 &&
            c.imageBytes.values.toList == List(1003),
          r.toString
        )
        check(
          "glance: the image is active, public, qcow2, tagged and has the property",
          c.images.values.forall(i =>
            i.get("status").contains(Str("active")) &&
              i.get("visibility").contains(Str("public")) &&
              i.get("disk_format").contains(Str("qcow2")) &&
              i.get("container_format").contains(Str("bare")) &&
              i.get("hw_rng_model").contains(Str("virtio")) &&
              i.get("tags").exists(_.items.size == 2)
          )
        )
        check(
          "glance: the image now reads as wanted",
          TypedGlance.observeImage(c.url, args(e)) ==
            Map("exists" -> "yes", "matches" -> "yes")
        )
        val n = c.writes.size
        run(OpenstackAction.Action.EnsureImage(e))
        check("glance: a second run changes nothing", c.writes.size == n)
        val more = e.copy(properties =
          Map("hw_rng_model" -> "virtio", "hw_vif_model" -> "e1000")
        )
        val differs = TypedGlance.observeImage(c.url, args(more))
        check(
          "glance: another property reads as existing but different",
          differs.get("exists").contains("yes") &&
            differs.get("matches").contains("no") &&
            differs.get("why").exists(_.contains("hw_vif_model")),
          differs.toString
        )
        run(OpenstackAction.Action.EnsureImage(more))
        check(
          "glance: the image is deleted and made again",
          c.images.size == 1 && c.written("DELETE /images/") == 1 &&
            c.written("POST /images") == 2
        )
        val puts = c.written("PUT ")
        run(OpenstackAction.Action.EnsureImage(more.copy(replace = true)))
        check(
          "glance: replace uploads again even when nothing differs",
          c.written("PUT ") == puts + 1 && c.images.size == 1
        )
        val gone = run(OpenstackAction.Action.RemoveImage(remove(c.url)))
        check(
          "glance: remove deletes the images of the name with the tags",
          gone.error.isEmpty && c.images.isEmpty,
          gone.toString
        )
        check(
          "glance: removing what is not there is no error",
          run(OpenstackAction.Action.RemoveImage(remove(c.url))).error.isEmpty
        )
      }

      withCloud { c =>
        val file = imageFile("QFI0")
        val other = spec(c.url, file).copy(tags = List("other"))
        run(OpenstackAction.Action.EnsureImage(other))
        val e = spec(c.url, file)
        check(
          "glance: an image without the tags is not the one",
          TypedGlance.observeImage(c.url, args(e)).get("exists").contains("no")
        )
        run(OpenstackAction.Action.EnsureImage(e))
        check(
          "glance: the other image is left alone",
          c.images.size == 2
        )
      }

      withCloud { c =>
        val e = spec(c.url, imageFile("QFI0"))
        run(OpenstackAction.Action.EnsureImage(e))
        val changed = e.copy(visibility = "private")
        val missing = run(
          OpenstackAction.Action.EnsureImage(
            changed.copy(file = "/no/such/file")
          )
        )
        val noMagic = run(
          OpenstackAction.Action.EnsureImage(
            changed.copy(file = imageFile("not an image"))
          )
        )
        check(
          "glance: a missing file, or a qcow2 without the magic, is an error",
          missing.error.contains("does not exist") &&
            noMagic.error.contains("not a qcow2 image"),
          s"${missing.error} / ${noMagic.error}"
        )
        check(
          "glance: a bad file changes nothing in the cloud",
          c.written("DELETE ") == 0 && c.images.size == 1
        )
        val raw = run(
          OpenstackAction.Action.EnsureImage(
            e.copy(
              name = "raw-image",
              diskFormat = "raw",
              file = imageFile("plain")
            )
          )
        )
        check(
          "glance: a raw image may hold anything",
          raw.error.isEmpty,
          raw.toString
        )
        val dir = run(
          OpenstackAction.Action.EnsureImage(
            e.copy(name = "dir-image", diskFormat = "raw", file = tmp.toString)
          )
        )
        check(
          "glance: a directory is no image",
          dir.error.contains("not a regular file"),
          dir.toString
        )
      }

      withCloud { c =>
        c.saving = 3
        val e = spec(c.url, imageFile("QFI0"))
        check(
          "glance: a slow image becomes active in time",
          run(OpenstackAction.Action.EnsureImage(e)).error.isEmpty
        )
        c.imageKilled = true
        val killed =
          run(OpenstackAction.Action.EnsureImage(e.copy(name = "dies")))
        check(
          "glance: an image that is killed is an error",
          killed.error.contains("did not become active (status killed)"),
          killed.toString
        )
        c.imageKilled = false
        c.saving = 100000
        val never =
          run(OpenstackAction.Action.EnsureImage(e.copy(name = "never")))
        check(
          "glance: an image that stays saving is an error",
          never.error.contains("did not become active (status saving)"),
          never.toString
        )
      }

      withCloud { c =>
        c.uploadRefused = true
        val e = spec(c.url, imageFile("QFI0"))
        val r = run(OpenstackAction.Action.EnsureImage(e))
        check(
          "glance: a refused upload is an error naming the action",
          r.error.contains("ensure image guest-image") &&
            r.error.contains("image upload failed: HTTP 409") &&
            r.completed == 0,
          r.toString
        )
      }

      withCloud { c =>
        val bad = spec(c.url, imageFile("QFI0")).copy(
          keystone = access(c.url, "wrong-secret")
        )
        val r = run(OpenstackAction.Action.EnsureImage(bad))
        check(
          "glance: a refused login is an error that hides the password",
          r.error.contains("token request for admin failed: HTTP 401") &&
            !r.error.contains("wrong-secret"),
          r.toString
        )
      }

      val dead = new FakeCloud("adminpw")
      val deadUrl = dead.url
      dead.stop()
      val seen = TypedGlance.observeImage(deadUrl, args(spec(deadUrl, "/x")))
      check(
        "glance: a cloud that is not there is no, with a reason",
        seen
          .get("exists")
          .contains("no") && seen.get("matches").contains("no") &&
          seen.get("why").exists(_.nonEmpty),
        seen.toString
      )

      val url = "http://127.0.0.1:1"
      val file = imageFile("QFI0")
      val refused = List(
        "name" -> spec(url, file).copy(name = "a b"),
        "tag" -> spec(url, file).copy(tags = List("a;b")),
        "property" -> spec(url, file).copy(properties = Map("a b" -> "c")),
        "value" -> spec(url, file).copy(properties = Map("a" -> "c\nd")),
        "value-utf8" -> spec(url, file).copy(properties = Map("a" -> "pä")),
        "format" -> spec(url, file).copy(diskFormat = "qcow 2"),
        "visibility" -> spec(url, file).copy(visibility = ""),
        "relative" -> spec(url, file).copy(file = "disk.qcow2"),
        "no keystone" -> spec(url, file).copy(keystone = None)
      )
      refused.foreach((what, e) =>
        check(
          s"glance: a bad $what is refused",
          run(OpenstackAction.Action.EnsureImage(e)).error.nonEmpty
        )
      )
      check(
        "glance: the files an action names are the ones a role's paths limit",
        TypedGlance.paths(
          List(
            OpenstackAction(
              OpenstackAction.Action.EnsureImage(spec(url, "/a/b"))
            ),
            OpenstackAction(OpenstackAction.Action.RemoveImage(remove(url)))
          )
        ) == List("/a/b")
      )
    finally
      TypedGlance.activeEveryMillis = oldEvery
      TypedGlance.activeForMillis = oldFor

  private def neutronChecks(): Unit =
    def access(url: String, admin: String = "adminpw"): Option[KeystoneAccess] =
      Some(KeystoneAccess(url = url, adminPassword = admin))
    def run(actions: OpenstackAction.Action*): ApplyReply =
      TypedOpenstack.apply(actions.toList.map(a => OpenstackAction(a)))
    def network(url: String): EnsureOpenstackNetwork =
      EnsureOpenstackNetwork(
        keystone = access(url),
        name = "provider",
        project = "admin",
        flat = "provider",
        shared = true,
        external = true,
        subnet = Some(
          OpenstackSubnet(
            name = "provider",
            cidr = "10.10.6.0/24",
            gateway = "10.10.6.1",
            poolStart = "10.10.6.200",
            poolEnd = "10.10.6.220",
            dhcp = true
          )
        )
      )
    def netArgs(e: EnsureOpenstackNetwork): Map[String, String] = Map(
      "admin_password" -> "adminpw",
      "name" -> e.name,
      "project" -> e.project,
      "flat" -> e.flat,
      "shared" -> e.shared.toString,
      "external" -> e.external.toString,
      "subnet_cidr" -> e.subnet.fold("")(_.cidr)
    )
    def group(url: String): EnsureOpenstackSecurityGroup =
      EnsureOpenstackSecurityGroup(
        keystone = access(url),
        name = "lb-mgmt",
        project = "service",
        description = "amphora management",
        rules = List(
          SecurityGroupRule("tcp", 9443),
          SecurityGroupRule("icmp", 0)
        )
      )
    def groupArgs(rules: String): Map[String, String] = Map(
      "admin_password" -> "adminpw",
      "name" -> "lb-mgmt",
      "project" -> "service",
      "rules" -> rules
    )
    def withCloud(body: FakeCloud => Unit): Unit =
      val c = new FakeCloud("adminpw")
      try body(c)
      finally c.stop()

    val oldEvery = TypedNeutron.retryEveryMillis
    val oldFor = TypedNeutron.retryForMillis
    TypedNeutron.retryEveryMillis = 1L
    TypedNeutron.retryForMillis = 200L
    try
      withCloud { c =>
        val e = network(c.url)
        val args = netArgs(e)
        check(
          "neutron: a network that is not there reads as not there",
          TypedNeutron.observeNetwork(c.url, args) ==
            Map("exists" -> "no", "matches" -> "no")
        )
        val r = run(OpenstackAction.Action.EnsureNetwork(e))
        check(
          "neutron: ensure makes the network and its subnet",
          r.error.isEmpty && r.completed == 1 && c.nets.size == 1 &&
            c.subnets.size == 1,
          r.toString
        )
        check(
          "neutron: the network is flat, shared, external and in the project",
          c.nets.values.forall(n =>
            n.get("provider:network_type").contains(Str("flat")) &&
              n.get("provider:physical_network").contains(Str("provider")) &&
              n.get("shared").contains(Bool(true)) &&
              n.get("router:external").contains(Bool(true)) &&
              n.get("project_id").contains(Str("pid-admin"))
          )
        )
        check(
          "neutron: the subnet has the gateway, the pool and DHCP",
          c.subnets.values.forall(s =>
            s.get("cidr").contains(Str("10.10.6.0/24")) &&
              s.get("gateway_ip").contains(Str("10.10.6.1")) &&
              s.get("allocation_pools").exists(_.items.size == 1) &&
              s.get("enable_dhcp").contains(Bool(true))
          )
        )
        check(
          "neutron: the network now reads as wanted",
          TypedNeutron.observeNetwork(c.url, args) ==
            Map("exists" -> "yes", "matches" -> "yes")
        )
        val n = c.writes.size
        run(OpenstackAction.Action.EnsureNetwork(e))
        check("neutron: a second run changes nothing", c.writes.size == n)
        val private_ = e.copy(shared = false)
        val differs = TypedNeutron.observeNetwork(c.url, netArgs(private_))
        check(
          "neutron: another flag reads as existing but different",
          differs.get("exists").contains("yes") &&
            differs.get("matches").contains("no") &&
            differs.get("why").exists(_.contains("shared")),
          differs.toString
        )
        run(OpenstackAction.Action.EnsureNetwork(private_))
        check(
          "neutron: the flag is put right in place",
          c.written("PUT /networks") == 1 && c.written("POST /networks") == 1
        )
        val other = e.copy(subnet = e.subnet.map(_.copy(cidr = "10.10.7.0/24")))
        val clash = run(OpenstackAction.Action.EnsureNetwork(other))
        check(
          "neutron: a subnet with another CIDR is an error",
          clash.error.contains(
            "has the subnet 10.10.6.0/24, not 10.10.7.0/24"
          ),
          clash.toString
        )
        val elsewhere =
          run(OpenstackAction.Action.EnsureNetwork(e.copy(flat = "other")))
        check(
          "neutron: a network that is not flat on the physical network is an error",
          elsewhere.error.contains("not flat on other"),
          elsewhere.toString
        )
      }

      withCloud { c =>
        val e = network(c.url).copy(
          flat = "",
          subnet = Some(OpenstackSubnet(name = "s", cidr = "192.168.0.0/24"))
        )
        run(OpenstackAction.Action.EnsureNetwork(e))
        check(
          "neutron: no gateway, no pool and no DHCP are as asked",
          c.subnets.values.forall(s =>
            s.get("gateway_ip").contains(Nul) &&
              !s.contains("allocation_pools") &&
              s.get("enable_dhcp").contains(Bool(false))
          )
        )
        val bare = e.copy(name = "bare", subnet = None)
        run(OpenstackAction.Action.EnsureNetwork(bare))
        check(
          "neutron: a network without a subnet makes none and reads as wanted",
          c.subnets.size == 1 &&
            TypedNeutron.observeNetwork(c.url, netArgs(bare)).get("matches") ==
            Some("yes")
        )
      }

      withCloud { c =>
        val e = network(c.url)
        run(OpenstackAction.Action.EnsureNetwork(e))
        val id = c.nets.keys.toList.headOption.getOrElse("")
        c.ports("p-dhcp") = strings(
          "id" -> "p-dhcp",
          "network_id" -> id,
          "device_owner" -> "network:dhcp"
        ).fields
        c.ports("p-vm") = strings(
          "id" -> "p-vm",
          "network_id" -> id,
          "device_owner" -> "compute:nova"
        ).fields
        c.busy = 2
        val rm = RemoveOpenstackNetwork(
          keystone = access(c.url),
          name = "provider",
          project = "admin"
        )
        val r = run(OpenstackAction.Action.RemoveNetwork(rm))
        check(
          "neutron: remove deletes the other ports, leaves the DHCP one and retries while busy",
          r.error.isEmpty && c.nets.isEmpty && !c.ports.contains("p-vm") &&
            c.ports.contains("p-dhcp") && c.written("DELETE /networks") == 3,
          s"$r ${c.writes}"
        )
        val n = c.writes.size
        run(OpenstackAction.Action.RemoveNetwork(rm))
        check(
          "neutron: removing what is not there writes nothing",
          c.writes.size == n
        )
        run(OpenstackAction.Action.EnsureNetwork(e))
        c.busy = Int.MaxValue
        val stuck = run(OpenstackAction.Action.RemoveNetwork(rm))
        check(
          "neutron: a network Neutron never lets go of fails after the wait",
          stuck.error.contains("could not be deleted: HTTP 409") &&
            stuck.error.contains("ports in use"),
          stuck.toString
        )
      }

      withCloud { c =>
        val e = group(c.url)
        check(
          "neutron: a group that is not there reads as not there",
          TypedNeutron.observeSecurityGroup(
            c.url,
            groupArgs("tcp:9443,icmp:")
          ) == Map("exists" -> "no", "matches" -> "no")
        )
        val r = run(OpenstackAction.Action.EnsureSecurityGroup(e))
        check(
          "neutron: ensure makes the group and its rules",
          r.error.isEmpty && c.groups.size == 1 &&
            c.written("POST /security-group-rules") == 2 &&
            c.groups.values.forall(g =>
              g.get("project_id").contains(Str("pid-service")) &&
                g.get("description").contains(Str("amphora management"))
            ),
          s"$r ${c.writes}"
        )
        check(
          "neutron: the group now reads as wanted",
          TypedNeutron.observeSecurityGroup(
            c.url,
            groupArgs("tcp:9443,icmp:")
          ) == Map("exists" -> "yes", "matches" -> "yes")
        )
        val n = c.writes.size
        run(OpenstackAction.Action.EnsureSecurityGroup(e))
        check("neutron: a second run changes nothing", c.writes.size == n)
        val more = e.copy(rules = e.rules :+ SecurityGroupRule("udp", 5555))
        val lacking = TypedNeutron.observeSecurityGroup(
          c.url,
          groupArgs("tcp:9443,icmp:,udp:5555")
        )
        check(
          "neutron: a missing rule reads as existing but different",
          lacking.get("matches").contains("no") &&
            lacking.get("why").exists(_.contains("udp:5555")),
          lacking.toString
        )
        run(OpenstackAction.Action.EnsureSecurityGroup(more))
        check(
          "neutron: only the missing rule is added",
          c.written("POST /security-group-rules") == 3 &&
            c.written("POST /security-groups") == 1
        )
        val rm = RemoveOpenstackSecurityGroup(
          keystone = access(c.url),
          name = "lb-mgmt",
          project = "service"
        )
        run(OpenstackAction.Action.RemoveSecurityGroup(rm))
        val m = c.writes.size
        run(OpenstackAction.Action.RemoveSecurityGroup(rm))
        check(
          "neutron: remove deletes the group, once",
          c.groups.isEmpty && c.writes.size == m
        )
        run(OpenstackAction.Action.EnsureSecurityGroup(e))
        c.groupInUse = true
        val busy = run(OpenstackAction.Action.RemoveSecurityGroup(rm))
        check(
          "neutron: a group still in use is an error that says why",
          busy.error.contains("HTTP 409") &&
            busy.error.contains("still in use"),
          busy.toString
        )
      }

      withCloud { c =>
        val bad = network(c.url).copy(keystone = access(c.url, "wrong-secret"))
        val r = run(OpenstackAction.Action.EnsureNetwork(bad))
        check(
          "neutron: a refused login is an error that hides the password",
          r.error.contains("ensure network provider") &&
            r.error.contains("token request for admin failed: HTTP 401") &&
            !r.error.contains("wrong-secret") && r.completed == 0,
          r.toString
        )
      }

      val dead = new FakeCloud("adminpw")
      val deadUrl = dead.url
      dead.stop()
      val seenNet = TypedNeutron.observeNetwork(
        deadUrl,
        netArgs(network(deadUrl))
      )
      val seenGroup =
        TypedNeutron.observeSecurityGroup(deadUrl, groupArgs("tcp:22"))
      check(
        "neutron: a cloud that is not there is no, with a reason",
        List(seenNet, seenGroup).forall(s =>
          s.get("exists").contains("no") && s.get("matches").contains("no") &&
            s.get("why").exists(_.nonEmpty)
        ),
        s"$seenNet $seenGroup"
      )

      val url = "http://127.0.0.1:1"
      def net(f: EnsureOpenstackNetwork => EnsureOpenstackNetwork) =
        OpenstackAction.Action.EnsureNetwork(f(network(url)))
      def sg(f: EnsureOpenstackSecurityGroup => EnsureOpenstackSecurityGroup) =
        OpenstackAction.Action.EnsureSecurityGroup(f(group(url)))
      val refused = List(
        "cidr" -> net(n =>
          n.copy(subnet = n.subnet.map(_.copy(cidr = "10.0.0.0/24; rm")))
        ),
        "gateway" -> net(n =>
          n.copy(subnet = n.subnet.map(_.copy(gateway = "gw")))
        ),
        "pool" -> net(n => n.copy(subnet = n.subnet.map(_.copy(poolEnd = "")))),
        "name" -> net(_.copy(name = "a b")),
        "flat" -> net(_.copy(flat = "x/y")),
        "project" -> net(_.copy(project = "")),
        "protocol" -> sg(_.copy(rules = List(SecurityGroupRule("gre", 1)))),
        "port" -> sg(_.copy(rules = List(SecurityGroupRule("tcp", 70000)))),
        "group" -> sg(_.copy(name = "a;b")),
        "remove network" -> OpenstackAction.Action.RemoveNetwork(
          RemoveOpenstackNetwork(
            keystone = access(url),
            name = "a b",
            project = "admin"
          )
        ),
        "remove group" -> OpenstackAction.Action.RemoveSecurityGroup(
          RemoveOpenstackSecurityGroup(
            keystone = access(url),
            name = "g",
            project = "a b"
          )
        )
      )
      check(
        "neutron: invalid requests are refused before any call",
        refused.forall((_, a) => run(a).error.nonEmpty),
        refused.filter((_, a) => run(a).error.isEmpty).map(_._1).toString
      )
      check(
        "neutron: reads refuse a CIDR or a port that is not one",
        scala.util
          .Try(
            TypedNeutron.observeNetwork(
              url,
              netArgs(network(url)).updated("subnet_cidr", "x")
            )
          )
          .isFailure &&
          scala.util
            .Try(
              TypedNeutron.observeSecurityGroup(url, groupArgs("tcp:ssh"))
            )
            .isFailure
      )
    finally
      TypedNeutron.retryEveryMillis = oldEvery
      TypedNeutron.retryForMillis = oldFor

  def main(args: Array[String]): Unit =
    val dir = Files.createTempDirectory("agent-typed-check")
    val d = dir.toString

    // ApplyFiles
    val made = files(
      FileAction.Action.MakeDirectory(MakeDirectory(s"$d/a/b", mode = "0750"))
    )
    check(
      "make directory with parents",
      made.error.isEmpty && Files.isDirectory(dir.resolve("a/b")),
      made.toString
    )
    check(
      "directory mode",
      Fixed.unixMode(dir.resolve("a/b")) % 4096 == Integer.parseInt("750", 8)
    )
    val created = files(
      FileAction.Action.ReplaceText(
        ReplaceText(s"$d/a/f", "one\n", createMode = "0600")
      )
    )
    check(
      "replace text creates a file with the mode",
      created.error.isEmpty && text(dir.resolve("a/f")) == "one\n" &&
        Fixed.unixMode(dir.resolve("a/f")) % 4096 == Integer.parseInt("600", 8),
      created.toString
    )
    val again = files(
      FileAction.Action.ReplaceText(ReplaceText(s"$d/a/f", "two\n"))
    )
    check(
      "replace text with no hash refuses an existing file",
      again.completed == 0 && again.error.contains("exists now") &&
        text(dir.resolve("a/f")) == "one\n",
      again.toString
    )
    val stale = files(
      FileAction.Action.ReplaceText(
        ReplaceText(s"$d/a/f", "two\n", expectedSha256 = "00" * 32)
      )
    )
    check(
      "replace text with a stale hash refuses",
      stale.error.contains("changed since") && text(
        dir.resolve("a/f")
      ) == "one\n",
      stale.toString
    )
    val good = files(
      FileAction.Action.ReplaceText(
        ReplaceText(
          s"$d/a/f",
          "two\n",
          expectedSha256 = Fixed.sha256Text("one\n")
        )
      )
    )
    check(
      "replace text with the right hash keeps the mode",
      good.error.isEmpty && text(dir.resolve("a/f")) == "two\n" &&
        Fixed.unixMode(dir.resolve("a/f")) % 4096 == Integer.parseInt("600", 8),
      good.toString
    )
    val over = files(
      FileAction.Action.ReplaceText(
        ReplaceText(s"$d/a/f", "three\n", overwrite = true)
      )
    )
    check(
      "overwrite replaces a file",
      over.error.isEmpty && text(dir.resolve("a/f")) == "three\n",
      over.toString
    )
    val gone = files(
      FileAction.Action.ReplaceText(
        ReplaceText(s"$d/a/none", "x", expectedSha256 = "ab")
      )
    )
    check(
      "a hash for a missing file refuses",
      gone.error.contains("is gone"),
      gone.toString
    )
    val attrs = files(
      FileAction.Action.SetAttributes(SetAttributes(s"$d/a/f", mode = "0644"))
    )
    check(
      "set attributes changes the mode",
      attrs.error.isEmpty && Fixed.unixMode(
        dir.resolve("a/f")
      ) % 4096 == Integer.parseInt("644", 8),
      attrs.toString
    )
    val link = files(
      FileAction.Action.MakeSymlink(MakeSymlink(s"$d/a/l", "f")),
      FileAction.Action.MakeSymlink(MakeSymlink(s"$d/a/l", "g"))
    )
    check(
      "symlink made and replaced",
      link.error.isEmpty && link.completed == 2 &&
        Files.readSymbolicLink(dir.resolve("a/l")).toString == "g",
      link.toString
    )
    val dirLink = files(
      FileAction.Action.MakeSymlink(MakeSymlink(s"$d/a/b", "f"))
    )
    check(
      "a symlink does not replace a directory",
      dirLink.error.contains("is a directory"),
      dirLink.toString
    )
    val rmDir = files(FileAction.Action.RemovePath(RemovePath(s"$d/a")))
    check(
      "remove of a directory without the flag refuses",
      rmDir.error.contains("is a directory"),
      rmDir.toString
    )
    val rmFull = files(
      FileAction.Action.RemovePath(RemovePath(s"$d/a", directory = true))
    )
    check(
      "rmdir of a non-empty directory fails",
      rmFull.error.nonEmpty && Files.exists(dir.resolve("a/f")),
      rmFull.toString
    )
    val rm = files(
      FileAction.Action.RemovePath(RemovePath(s"$d/a/l")),
      FileAction.Action.RemovePath(RemovePath(s"$d/a/l")),
      FileAction.Action.RemovePath(RemovePath(s"$d/a/f")),
      FileAction.Action.RemovePath(RemovePath(s"$d/a/b", directory = true))
    )
    check(
      "remove link, again (gone is fine), file, empty directory",
      rm.error.isEmpty && rm.completed == 4 && !Files.exists(
        dir.resolve("a/b")
      ),
      rm.toString
    )
    Files.createDirectories(dir.resolve("t/d1/d2"))
    Files.writeString(dir.resolve("t/d1/d2/g"), "x")
    Files.writeString(dir.resolve("keep"), "x")
    Files.createSymbolicLink(dir.resolve("t/link"), dir.resolve("keep"))
    val tree = files(
      FileAction.Action.RemovePath(
        RemovePath(s"$d/t", directory = true, recursive = true)
      ),
      FileAction.Action.RemovePath(
        RemovePath(s"$d/t", directory = true, recursive = true)
      )
    )
    check(
      "recursive remove takes the tree, not what a link points to; gone is fine",
      tree.error.isEmpty && tree.completed == 2 && !Files.exists(
        dir.resolve("t")
      ) &&
        Files.exists(dir.resolve("keep")),
      tree.toString
    )
    for (bad, why) <- List(
        ("/srv", "too near the root"),
        (s"$d/x/", "not a clean path"),
        (s"$d/x/../y", "not a clean path"),
        ("rel/x", "not an absolute path")
      )
    do
      val r = files(
        FileAction.Action.RemovePath(
          RemovePath(bad, directory = true, recursive = true)
        )
      )
      check(
        s"recursive remove refuses $bad",
        r.error.contains(why) || r.error.nonEmpty,
        r.toString
      )
    val notDir = files(
      FileAction.Action.RemovePath(RemovePath(s"$d/keep", recursive = true))
    )
    check(
      "recursive needs the directory flag",
      notDir.error.contains("only for a directory"),
      notDir.toString
    )
    val (oldBusy, oldPoll) = (TypedSoftware.aptBusy, TypedSoftware.aptPoll)
    TypedSoftware.aptPoll = scala.concurrent.duration.FiniteDuration(1, "ms")
    var looks = 0
    TypedSoftware.aptBusy = () => { looks += 1; looks <= 3 }
    TypedSoftware.waitAptIdle(scala.concurrent.duration.FiniteDuration(1, "s"))
    check(
      "waitAptIdle waits while busy, then goes on",
      looks == 4,
      looks.toString
    )
    TypedSoftware.aptBusy = () => true
    val timedOut = scala.util
      .Try(
        TypedSoftware.waitAptIdle(
          scala.concurrent.duration.FiniteDuration(20, "ms")
        )
      )
      .isFailure
    check("waitAptIdle gives up when apt stays busy", timedOut)
    TypedSoftware.aptBusy = oldBusy
    TypedSoftware.aptPoll = oldPoll
    // apt-get update under a time limit: a stall is retried, a real failure is not
    def aptUpdateWith(body: String): (Int, Int, String) =
      val bin = Files.createTempDirectory(dir, "fake-apt")
      val counter = bin.resolve("calls")
      Files.writeString(
        bin.resolve("apt-get"),
        s"#!/bin/sh\necho x >> $counter\nn=$$(wc -l < $counter)\n$body\n"
      )
      bin.resolve("apt-get").toFile.setExecutable(true)
      val pb = new ProcessBuilder(AptInstaller.updateCommand(List("-q"))*)
      pb.environment().put("PATH", s"$bin:${sys.env.getOrElse("PATH", "")}")
      pb.environment().put("APT_UPDATE_TIMEOUT", "1")
      pb.environment().put("APT_UPDATE_PAUSE", "0")
      pb.redirectErrorStream(true)
      val proc = pb.start()
      val out =
        new String(proc.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
      val code = proc.waitFor()
      val n =
        if Files.exists(counter) then Files.readAllLines(counter).size else 0
      (code, n, out)
    val (c1, n1, o1) = aptUpdateWith("""echo "args: $*"""")
    check(
      "apt update: the options reach apt-get, once",
      c1 == 0 && n1 == 1 && o1.contains("args: -q update"),
      s"$c1 $n1 $o1"
    )
    val (c2, n2, o2) = aptUpdateWith(
      """if [ "$n" -eq 1 ]; then sleep 30; fi; echo done"""
    )
    check(
      "apt update: a stall is tried again",
      c2 == 0 && n2 == 2 && o2.contains("try 1 of 3"),
      s"$c2 $n2 $o2"
    )
    val (c3, n3, _) = aptUpdateWith("sleep 30")
    check(
      "apt update: gives up after three stalls",
      (c3 == 124 || c3 == 137) && n3 == 3,
      s"$c3 $n3"
    )
    val (c4, n4, o4) = aptUpdateWith("""echo "E: broken" >&2; exit 100""")
    check(
      "apt update: a real failure is not repeated",
      c4 == 100 && n4 == 1 && o4.contains("E: broken"),
      s"$c4 $n4 $o4"
    )
    val (c5, n5, o5) = aptUpdateWith(
      """if [ "$n" -eq 1 ]; then echo "Err:4 http://x InRelease"; echo "W: Failed to fetch http://x/InRelease  500"; else echo "Hit:1 ok"; fi"""
    )
    check(
      "apt update: an index that fails to fetch is tried again",
      c5 == 0 && n5 == 2 && o5.contains("Hit:1 ok") && o5.contains(
        "could not fetch every index (try 1 of 3)"
      ),
      s"$c5 $n5 $o5"
    )
    val (c6, n6, _) = aptUpdateWith(
      """echo "W: Failed to fetch http://x/InRelease  500""""
    )
    check(
      "apt update: keeps apt's exit status after three failed fetches",
      c6 == 0 && n6 == 3,
      s"$c6 $n6"
    )
    Files.write(dir.resolve("src.crt"), Array[Byte](1, 2, -1, 0, 3))
    val copied = files(
      FileAction.Action.ReplaceText(
        ReplaceText(
          s"$d/copy.crt",
          "",
          "",
          "0644",
          false,
          source = s"$d/src.crt"
        )
      )
    )
    check(
      "a file replaced from a source on the node: the bytes, not text",
      copied.error.isEmpty &&
        Files.readAllBytes(dir.resolve("copy.crt")).toList == List[Byte](1, 2,
          -1, 0, 3),
      copied.toString
    )
    for (name, act) <- List(
        (
          "text and a source",
          ReplaceText(s"$d/c2", "x", "", "", true, source = s"$d/src.crt")
        ),
        (
          "a missing source",
          ReplaceText(s"$d/c3", "", "", "", false, source = s"$d/none")
        ),
        (
          "a directory as the source",
          ReplaceText(s"$d/c4", "", "", "", false, source = d)
        ),
        (
          "a relative source",
          ReplaceText(s"$d/c5", "", "", "", false, source = "rel")
        )
      )
    do
      val r = files(FileAction.Action.ReplaceText(act))
      check(s"a source refused: $name", r.error.nonEmpty, r.toString)
    check(
      "the role's paths include the source",
      TypedFiles.paths(
        FileAction(
          FileAction.Action.ReplaceText(
            ReplaceText("/a/b", "", "", "", false, source = "/c/d")
          )
        )
      ) == List("/a/b", "/c/d")
    )
    val stop = files(
      FileAction.Action.MakeDirectory(MakeDirectory(s"$d/s1")),
      FileAction.Action.RemovePath(RemovePath("relative")),
      FileAction.Action.MakeDirectory(MakeDirectory(s"$d/s2"))
    )
    check(
      "it stops at the first failure and says how far it got",
      stop.completed == 1 && stop.error.startsWith("remove relative") && !Files
        .exists(dir.resolve("s2")),
      stop.toString
    )
    val prot = files(
      FileAction.Action.ReplaceText(
        ReplaceText("/etc/orphera-agent/agent.env", "x", overwrite = true)
      )
    )
    check(
      "the agent's own directory is refused",
      prot.error.contains("protected path"),
      prot.toString
    )
    val badSysctl = files(FileAction.Action.SetSysctl(SetSysctl("-w", "1")))
    check(
      "an option is not a sysctl key",
      badSysctl.error.contains("not a valid sysctl key"),
      badSysctl.toString
    )
    val badModule = files(FileAction.Action.LoadModule(LoadModule("a b")))
    check(
      "a module name with a space is refused",
      badModule.error.contains("not a valid module name"),
      badModule.toString
    )
    check(
      "the paths of an action",
      TypedFiles
        .paths(FileAction(FileAction.Action.SetSysctl(SetSysctl("a", "1"))))
        .isEmpty &&
        TypedFiles.paths(
          FileAction(FileAction.Action.MakeDirectory(MakeDirectory("/x")))
        ) == List("/x")
    )

    // ObserveNode
    Files.write(dir.resolve("o"), "hello\n".getBytes(StandardCharsets.UTF_8))
    val o = Observe.observePath(s"$d/o")
    check(
      "observe path: file",
      o.get("type").contains("file") && o
        .get("sha256")
        .contains(Fixed.sha256Text("hello\n")) && o.contains("mode") && o
        .contains("owner"),
      o.toString
    )
    check(
      "observe path: absent",
      Observe.observePath(s"$d/nope") == Map("type" -> "absent")
    )
    Files.createSymbolicLink(dir.resolve("ln"), Paths.get("o"))
    check(
      "observe path: link",
      Observe.observePath(s"$d/ln") == Map("type" -> "link", "target" -> "o")
    )
    check(
      "observe path: directory",
      Observe.observePath(d).get("type").contains("directory")
    )
    check(
      "observe refuses a relative path and a protected one",
      scala.util.Try(Observe.observePath("o")).isFailure &&
        scala.util
          .Try(Observe.observePath("/etc/orphera-agent/agent.env"))
          .isFailure
    )
    check(
      "observe file_text",
      Observe.observeFileText(s"$d/o") == Map(
        "exists" -> "yes",
        "truncated" -> "no",
        "content" -> "hello\n"
      ) &&
        Observe.observeFileText(s"$d/nope") == Map("exists" -> "no")
    )
    val item =
      Observe.item(Observation(id = 7, kind = "nonsense", target = "x"))
    check(
      "an unknown kind is that item's error",
      item.id == 7 && item.error.contains("unknown kind"),
      item.toString
    )
    val bad = Observe.item(Observation(id = 8, kind = "package", target = "-x"))
    check(
      "an option is not a package name",
      bad.error.contains("not a valid package name"),
      bad.toString
    )
    check(
      "observed paths",
      Observe.paths(Observation(1, "path", "/a")) == List("/a") &&
        Observe.paths(Observation(1, "package", "p")).isEmpty &&
        Observe.paths(Observation(1, "sysctl", "k", "/etc/sysctl.d/x")) == List(
          "/etc/sysctl.d/x"
        ) &&
        Observe.paths(Observation(1, "module", "m")).isEmpty
    )
    check(
      "sysctl and module persisted files must be directly in their directory",
      scala.util
        .Try(Observe.observeSysctl("kernel.ostype", "/etc/passwd"))
        .isFailure &&
        scala.util
          .Try(Observe.observeModule("loop", "/etc/sysctl.d/x"))
          .isFailure
    )
    val fstab = dir.resolve("fstab")
    Files.write(
      fstab,
      "# c\n/dev/sda1 /data ext4 defaults 0 2\n".getBytes(
        StandardCharsets.UTF_8
      )
    )
    val mi = dir.resolve("mountinfo")
    Files.write(
      mi,
      "36 35 98:0 / /my\\040disk rw - ext4 /dev/x rw\n".getBytes(
        StandardCharsets.UTF_8
      )
    )
    val m1 = Observe.observeMount("/data", fstab, mi)
    check(
      "observe mount: in fstab, not mounted",
      m1.get("fstab").contains("yes") && m1.get("dev").contains("/dev/sda1") &&
        m1.get("fstype").contains("ext4") && m1
          .get("opts")
          .contains("defaults") &&
        m1.get("mounted").contains("no") && m1.contains("fstab_text"),
      m1.toString
    )
    val m2 = Observe.observeMount("/my disk", fstab, mi)
    check(
      "observe mount: mounted, with an escaped name",
      m2.get("mounted").contains("yes") && m2.get("fstab").contains("no"),
      m2.toString
    )
    check(
      "unescape of mountinfo",
      Observe.unescapeMountField("/a\\040b\\011c") == "/a b\tc"
    )

    // ApplyAccess and ApplySoftware: validation only
    def access(a: AccessAction.Action*): ApplyReply =
      TypedAccess.apply(a.toList.map(x => AccessAction(x)))
    def software(a: SoftwareAction.Action*): ApplyReply =
      TypedSoftware.apply(a.toList.map(x => SoftwareAction(x)))
    check(
      "access: bad names and numbers are refused before anything runs",
      access(AccessAction.Action.CreateUser(CreateUser(name = "-x"))).error
        .contains("not a valid user name") &&
        access(
          AccessAction.Action.CreateUser(CreateUser(name = "u", uid = "1x"))
        ).error.contains("not a uid") &&
        access(
          AccessAction.Action.CreateUser(
            CreateUser(name = "u", groups = Seq("a,b"))
          )
        ).error.contains("not a valid group") &&
        access(AccessAction.Action.ModifyUser(ModifyUser(name = "u"))).error
          .contains("nothing to change") &&
        access(AccessAction.Action.ModifyGroup(ModifyGroup("g", "x"))).error
          .contains("not a valid group or gid") &&
        access(AccessAction.Action.DeleteGroup(DeleteGroup("a b"))).error
          .contains("not a valid group name") &&
        access(AccessAction.Action.Unmount(Unmount("rel"))).error
          .contains("not an absolute path") &&
        access(
          AccessAction.Action.AddAuthorizedKey(
            AddAuthorizedKey("-r", "ssh-ed25519 AAA")
          )
        ).error.contains("not a valid user name")
    )
    check(
      "software: bad names, versions and verbs are refused",
      software(
        SoftwareAction.Action.PackageInstall(PackageInstall(name = "a=b"))
      ).error.contains("not a valid package name") &&
        software(
          SoftwareAction.Action.PackageInstall(
            PackageInstall(name = "a", version = "1/2")
          )
        ).error.contains("not a valid package version") &&
        software(SoftwareAction.Action.PackageRemove(PackageRemove("-y"))).error
          .contains("not a valid package name") &&
        software(
          SoftwareAction.Action.UnitControl(UnitControl("../x", "start"))
        ).error.contains("not a valid unit name") &&
        software(
          SoftwareAction.Action.UnitControl(UnitControl("ssh.service", "mask"))
        ).error.contains("not a unit action") &&
        software(
          SoftwareAction.Action.UnitControl(UnitControl("ssh.service", "mask"))
        ).completed == 0
    )

    // ApplyDatabase and its two reads, with the client replaced by a recorder
    val oldMariadb = TypedDatabase.mariadb
    var sqlCalls = List.empty[(String, Map[String, String], List[String])]
    def withClient(fail: String, out: String)(body: => Unit): Unit =
      sqlCalls = Nil
      TypedDatabase.mariadb = (_, stdin, env, args) =>
        sqlCalls = sqlCalls :+ ((stdin, env, args))
        if fail.nonEmpty && (stdin.contains(fail) || args
            .mkString(" ")
            .contains(fail))
        then (s"ERROR 1064 near $fail", 1)
        else (out, 0)
      try body
      finally TypedDatabase.mariadb = oldMariadb
    def database(a: DatabaseAction.Action*): ApplyReply =
      TypedDatabase.apply(a.toList.map(x => DatabaseAction(x)))
    def ensure(
        dbs: Seq[String],
        user: String,
        pw: String,
        charset: String = "",
        collation: String = ""
    ) = DatabaseAction.Action.Ensure(
      EnsureDatabases(dbs, charset, collation, user, pw)
    )
    withClient("", "") {
      val r = database(
        ensure(
          Seq("nova", "nova_api"),
          "nova",
          "p'w\\x",
          "utf8mb3",
          "utf8mb3_general_ci"
        )
      )
      val sql = sqlCalls.headOption.map(_._1).getOrElse("")
      check(
        "database: ensure runs mariadb -N with the SQL on stdin",
        r.error.isEmpty && r.completed == 1 && sqlCalls.size == 1 &&
          sqlCalls.headOption.exists(_._3 == List("-N")) &&
          sql.contains(
            "CREATE DATABASE IF NOT EXISTS `nova` DEFAULT CHARACTER SET utf8mb3 DEFAULT COLLATE utf8mb3_general_ci;"
          ) &&
          sql.contains(
            "CREATE USER IF NOT EXISTS 'nova'@'%' IDENTIFIED BY 'p\\'w\\\\x';"
          ) &&
          sql.contains("ALTER USER 'nova'@'%' IDENTIFIED BY") &&
          sql.contains("GRANT ALL PRIVILEGES ON `nova_api`.* TO 'nova'@'%';") &&
          sql.endsWith("FLUSH PRIVILEGES;\n"),
        sql
      )
      val d = database(
        DatabaseAction.Action.Drop(DropDatabases(Seq("a", "b"), "u"))
      )
      check(
        "database: drop removes the databases and the user",
        d.error.isEmpty && sqlCalls.lastOption.exists(
          _._1 == "DROP DATABASE IF EXISTS `a`;\nDROP DATABASE IF EXISTS `b`;\nDROP USER IF EXISTS 'u'@'%';\nFLUSH PRIVILEGES;\n"
        ),
        sqlCalls.lastOption.map(_._1).getOrElse("")
      )
    }
    withClient("", "") {
      val bad = List(
        ensure(Nil, "u", "p"),
        ensure(Seq("a b"), "u", "p"),
        ensure(Seq("a`;drop"), "u", "p"),
        ensure(Seq("a"), "u'; --", "p"),
        ensure(Seq("a"), "", "p"),
        ensure(Seq("a"), "u", "p", "utf8; x"),
        ensure(Seq("a"), "u", "p\u0000"),
        DatabaseAction.Action.Drop(DropDatabases(Nil, "u")),
        DatabaseAction.Action.Drop(DropDatabases(Seq("a-b"), "u")),
        DatabaseAction.Action.Drop(DropDatabases(Seq("a"), "u@%"))
      )
      check(
        "database: bad names are refused before mariadb runs",
        bad.forall(a => database(a).error.nonEmpty) && sqlCalls.isEmpty
      )
    }
    withClient("DROP USER", "") {
      val r = database(
        ensure(Seq("a"), "u", "pw"),
        DatabaseAction.Action.Drop(DropDatabases(Seq("a"), "u")),
        ensure(Seq("b"), "u", "pw")
      )
      check(
        "database: stops at the first failure and names it",
        r.completed == 1 && r.error.contains("drop databases a"),
        r.toString
      )
    }
    withClient("secret-pw", "") {
      val r = database(ensure(Seq("a"), "u", "secret-pw"))
      check(
        "database: the password is not in the error",
        r.error.nonEmpty && !r.error.contains("secret-pw") &&
          r.error.contains("***"),
        r.error
      )
    }
    withClient("", "1\n") {
      val v = TypedDatabase.observeExists("a,b", "u")
      check(
        "sql_exists: an answer is yes",
        v == Map("exists" -> "yes") && sqlCalls.headOption.exists(c =>
          c._1.contains("SCHEMA_NAME IN ('a','b')") &&
            c._1.contains("User='u'")
        )
      )
    }
    withClient("", "") {
      check(
        "sql_exists: no answer is no",
        TypedDatabase.observeExists("a", "u") == Map("exists" -> "no")
      )
    }
    withClient("SCHEMATA", "") {
      check(
        "sql_exists: a server that cannot be queried is an error, not no",
        scala.util.Try(TypedDatabase.observeExists("a", "u")).isFailure
      )
    }
    check(
      "sql_exists: bad names are refused",
      List(("a'b", "u"), ("a", "u'"), ("a", "")).forall((db, u) =>
        scala.util.Try(TypedDatabase.observeExists(db, u)).isFailure
      )
    )
    val loginArgs =
      Map("user" -> "u", "password" -> "pw", "databases" -> "a,b")
    withClient("", "1\n") {
      val v = TypedDatabase.observeLogin("10.0.0.5", loginArgs)
      check(
        "sql_login: logs in to each database, the password only in the environment",
        v == Map("login" -> "yes") && sqlCalls.size == 2 &&
          sqlCalls.lastOption.exists(c =>
            c._3.mkString(
              " "
            ) == "-N --connect-timeout=10 -h 10.0.0.5 -u u b -e SELECT 1" &&
              c._2 == Map("MYSQL_PWD" -> "pw")
          ),
        sqlCalls.toString
      )
    }
    withClient(" b ", "") {
      check(
        "sql_login: a failed login is no, not an error",
        TypedDatabase.observeLogin("10.0.0.5", loginArgs) == Map(
          "login" -> "no"
        )
      )
    }
    check(
      "sql_login: a bad address, user or database is refused",
      List(
        ("-h", loginArgs),
        ("a b", loginArgs),
        ("x", Map("user" -> "u;", "databases" -> "a")),
        ("x", Map("user" -> "u", "databases" -> "a b"))
      ).forall((via, a) =>
        scala.util.Try(TypedDatabase.observeLogin(via, a)).isFailure
      )
    )
    // The action EnsureUser and the observe kind sql_user: the same cases as the Go agent's TestSQLUserSQL,
    // TestSQLUserValidate, TestObserveSQLUser and TestApplyDatabaseEnsureUser.
    def ensureUser(
        user: String,
        hosts: Seq[String],
        pw: String,
        privs: String*
    ) = DatabaseAction.Action.EnsureUser(
      EnsureSqlUser(
        user = user,
        hosts = hosts,
        password = pw,
        privileges = privs
      )
    )
    // A fake server: accounts as "user@host" with a password and the grants SHOW GRANTS prints.
    def withServer(accounts: Map[String, (String, String)])(
        body: => Unit
    ): Unit =
      val old = TypedDatabase.mariadb
      def userOf(key: String) = key.split("@", 2)(0)
      def hostOf(key: String) = key.split("@", 2)(1)
      TypedDatabase.mariadb = (_, stdin, _, _) =>
        if stdin.startsWith("SELECT COUNT(*)") then
          val hit = accounts.exists { case (key, (pw, _)) =>
            stdin.contains(s"User='${userOf(key)}'") &&
            stdin.contains(s"Host='${hostOf(key)}'") &&
            stdin.contains(s"PASSWORD('$pw')")
          }
          (if hit then "1\n" else "0\n", 0)
        else if stdin.startsWith("SHOW GRANTS FOR") then
          accounts
            .collectFirst {
              case (key, (_, grants))
                  if stdin.contains(s"'${userOf(key)}'@'${hostOf(key)}'") =>
                (grants, 0)
            }
            .getOrElse(("ERROR 1141 There is no such grant", 1))
        else ("", 0)
      try body
      finally TypedDatabase.mariadb = old
    def userAnswer(args: Map[String, String]) =
      TypedDatabase.observeUser("exporter", args)
    val userArgs = Map(
      "hosts" -> "localhost",
      "password" -> "pw",
      "privileges" -> "PROCESS\nREPLICATION CLIENT\nSELECT"
    )
    val goodGrants =
      "GRANT SELECT, PROCESS, REPLICATION CLIENT ON *.* TO `exporter`@`localhost` IDENTIFIED BY PASSWORD '*ABC'\n"
    check(
      "sql user: the statements make the user at each host, set the password and grant the privileges", {
        val sql = TypedDatabase.ensureUserSql(
          TypedDatabase.SqlUserSpec(
            "clustercheck",
            List("localhost", "%"),
            "p'w\\x",
            List("usage")
          )
        )
        List(
          "CREATE USER IF NOT EXISTS 'clustercheck'@'localhost' IDENTIFIED BY 'p\\'w\\\\x';",
          "ALTER USER 'clustercheck'@'localhost' IDENTIFIED BY 'p\\'w\\\\x';",
          "GRANT USAGE ON *.* TO 'clustercheck'@'localhost';",
          "CREATE USER IF NOT EXISTS 'clustercheck'@'%' IDENTIFIED BY",
          "GRANT USAGE ON *.* TO 'clustercheck'@'%';",
          "FLUSH PRIVILEGES;"
        ).forall(w => sql.contains(w))
      }
    )
    withClient("", "") {
      val r = database(
        ensureUser("clustercheck", Seq("localhost", "%"), "pw", "USAGE")
      )
      check(
        "sql user: EnsureUser runs the statements once",
        r.error.isEmpty && r.completed == 1 && sqlCalls.size == 1 &&
          sqlCalls.head._1
            .contains("GRANT USAGE ON *.* TO 'clustercheck'@'%';"),
        r.error
      )
    }
    withClient("", "") {
      val bad = List(
        ensureUser("a'b", Seq("localhost"), "pw", "SELECT"),
        ensureUser("x", Nil, "pw", "SELECT"),
        ensureUser("x", Seq("a'; DROP"), "pw", "SELECT"),
        ensureUser("x", Seq("localhost"), "pw"),
        ensureUser("x", Seq("localhost"), "pw", "ALL PRIVILEGES"),
        ensureUser("x", Seq("localhost"), "pw", "SELECT WITH GRANT OPTION"),
        ensureUser("x", Seq("localhost"), "a\u0000b", "SELECT")
      )
      check(
        "sql user: a bad user, host, privilege or password is refused before the client runs",
        bad.forall(a => database(a).error.nonEmpty) && sqlCalls.isEmpty
      )
    }
    withClient("s3cret", "") {
      val r = database(ensureUser("x", Seq("localhost"), "s3cret", "SELECT"))
      check(
        "sql user: the password is not in the error",
        r.error.nonEmpty && !r.error.contains("s3cret") &&
          r.error.contains("***"),
        r.error
      )
    }
    withServer(Map("exporter@localhost" -> ("pw", goodGrants))) {
      check(
        "sql_user: the user with the password and the privileges is yes",
        userAnswer(userArgs) == Map("ok" -> "yes", "why" -> "")
      )
    }
    withServer(Map("exporter@localhost" -> ("old", goodGrants))) {
      val v = userAnswer(userArgs)
      check(
        "sql_user: another password is no, and says so",
        v("ok") == "no" && v("why").contains("not there with this password"),
        v.toString
      )
    }
    withServer(
      Map(
        "exporter@localhost" -> (
          "pw",
          "GRANT SELECT ON *.* TO `exporter`@`localhost`\n"
        )
      )
    ) {
      val v = userAnswer(userArgs)
      check(
        "sql_user: a missing privilege is no, and names it",
        v("ok") == "no" && v("why").contains("lacks PROCESS"),
        v.toString
      )
    }
    withServer(
      Map(
        "exporter@localhost" -> (
          "pw",
          "GRANT ALL PRIVILEGES ON *.* TO `exporter`@`localhost`\n"
        )
      )
    ) {
      check(
        "sql_user: ALL PRIVILEGES covers every privilege asked for",
        userAnswer(userArgs)("ok") == "yes"
      )
    }
    val twoHosts =
      Map(
        "hosts" -> "localhost\n%",
        "password" -> "pw",
        "privileges" -> "USAGE"
      )
    withServer(
      Map(
        "exporter@localhost" -> (
          "pw",
          "GRANT USAGE ON *.* TO `exporter`@`localhost`\n"
        )
      )
    ) {
      check(
        "sql_user: a user at only one of two hosts is no",
        userAnswer(twoHosts)("ok") == "no"
      )
    }
    withServer(
      Map(
        "exporter@localhost" -> (
          "pw",
          "GRANT USAGE ON *.* TO `exporter`@`localhost`\n"
        ),
        "exporter@%" -> ("pw", "GRANT USAGE ON *.* TO `exporter`@`%`\n")
      )
    ) {
      check(
        "sql_user: a user at both hosts is yes, and the observe kind is wired",
        userAnswer(twoHosts)("ok") == "yes" &&
          Observe
            .item(
              Observation(
                id = 1,
                kind = "sql_user",
                target = "exporter",
                args = twoHosts
              )
            )
            .values
            .get("ok")
            .contains("yes")
      )
    }
    locally {
      val old = TypedDatabase.mariadb
      TypedDatabase.mariadb =
        (_, _, _, _) => ("syntax error near PASSWORD('pw')", 1)
      val failure = scala.util.Try(userAnswer(userArgs)).failed.toOption
      TypedDatabase.mariadb = old
      check(
        "sql_user: a server that cannot be queried is an error, and the password is not in it",
        failure.exists(e =>
          !e.getMessage.contains("'pw'") && e.getMessage.contains("***")
        ),
        failure.map(_.getMessage).getOrElse("no error")
      )
    }
    check(
      "database: its own policy operation",
      Policy.operationOf("ApplyDatabase").contains("apply-database")
    )

    // ApplyRabbit and its two reads, with podman replaced by a small broker
    val oldPodman = TypedRabbit.podman
    final class Broker:
      var runningNow = true
      var vhosts = Set("/")
      var users = Map.empty[String, String]
      var perms = Set.empty[(String, String)]
      var calls = Vector.empty[String]
      var failOn = ""
    def withBroker(b: Broker)(body: => Unit): Unit =
      TypedRabbit.podman = (_, args, _) =>
        val line = args.mkString(" ")
        b.calls :+= line
        if b.failOn.nonEmpty && line.contains(b.failOn) then (s"boom $line", 1)
        else
          args match
            case "ps" :: _ => (if b.runningNow then "abc\n" else "", 0)
            case "exec" :: "rabbitmq" :: "rabbitmqctl" :: cmd :: rest =>
              (cmd, rest) match
                case ("list_vhosts", _) =>
                  (b.vhosts.toList.sorted.mkString("\n") + "\n", 0)
                case ("list_users", _) =>
                  (
                    b.users.keys.toList.sorted
                      .map(_ + "\t[]")
                      .mkString("\n") + "\n",
                    0
                  )
                case ("add_vhost", v :: _) => b.vhosts += v; ("", 0)
                case ("add_user" | "change_password", u :: p :: _) =>
                  b.users += (u -> p); ("", 0)
                case ("set_permissions", "-p" :: v :: u :: _) =>
                  b.perms += (v -> u); ("", 0)
                case ("authenticate_user", u :: p :: _) =>
                  if b.users.get(u).contains(p) then ("", 0)
                  else ("authentication failed", 1)
                case ("list_permissions", "-p" :: v :: _) =>
                  (
                    b.perms
                      .filter(_._1 == v)
                      .map(_._2 + "\t.*\t.*\t.*")
                      .mkString("\n") + "\n",
                    0
                  )
                case ("delete_vhost", v :: _) => b.vhosts -= v; ("", 0)
                case ("delete_user", u :: _)  => b.users -= u; ("", 0)
                case _                        => ("unknown", 1)
            case _ => ("unexpected", 1)
      try body
      finally TypedRabbit.podman = oldPodman
    def rabbit(a: RabbitAction.Action*): ApplyReply =
      TypedRabbit.apply(a.toList.map(x => RabbitAction(x)))
    def ensureR(v: String, u: String, p: String) =
      RabbitAction.Action.Ensure(EnsureRabbitAccount(v, u, p))
    def dropR(v: String, u: String) =
      RabbitAction.Action.Drop(DropRabbitAccount(v, u))
    val b1 = new Broker
    withBroker(b1) {
      val r = rabbit(ensureR("nova", "nova", "pw1"))
      check(
        "rabbit: ensure makes the vhost, the user and its permissions",
        r.error.isEmpty && r.completed == 1 && b1.vhosts("nova") &&
          b1.users.get("nova").contains("pw1") &&
          b1.perms(("nova", "nova")),
        r.toString
      )
      b1.calls = Vector.empty
      val r2 = rabbit(ensureR("nova", "nova", "pw2"))
      val joined = b1.calls.mkString("|")
      check(
        "rabbit: a repeat changes the password and makes nothing again",
        r2.error.isEmpty && b1.users.get("nova").contains("pw2") &&
          !joined.contains("add_vhost") && !joined.contains("add_user") &&
          joined.contains("change_password nova pw2"),
        joined
      )
      val r3 = rabbit(ensureR("/", "other", "pw"))
      check(
        "rabbit: the default vhost is not made",
        r3.error.isEmpty && b1.users.contains("other") &&
          !b1.calls.exists(_.contains("add_vhost /")) &&
          b1.perms(("/", "other"))
      )
      check(
        "rabbit: observe account is yes when made, no for a wrong password",
        TypedRabbit.observeAccount(
          "nova",
          Map("user" -> "nova", "password" -> "pw2")
        ) == Map("login" -> "yes") &&
          TypedRabbit.observeAccount(
            "nova",
            Map("user" -> "nova", "password" -> "x")
          ) == Map("login" -> "no")
      )
      check(
        "rabbit: observe exists sees the vhost or the user",
        TypedRabbit.observeExists("nova", "nova") == Map("exists" -> "yes") &&
          TypedRabbit.observeExists("zzz", "zzz") == Map("exists" -> "no")
      )
      val d = rabbit(dropR("nova", "nova"), dropR("nova", "nova"))
      check(
        "rabbit: drop removes the vhost and the user; removing again succeeds",
        d.error.isEmpty && d.completed == 2 && !b1.vhosts("nova") &&
          !b1.users.contains("nova")
      )
    }
    val b2 = new Broker
    b2.runningNow = false
    withBroker(b2) {
      check(
        "rabbit: no broker: ensure says so, drop and the reads are quiet",
        rabbit(ensureR("v", "u", "p")).error.contains(
          "no running 'rabbitmq' container"
        ) && rabbit(dropR("v", "u")).error.isEmpty &&
          TypedRabbit.observeExists("v", "u") == Map("exists" -> "no") &&
          TypedRabbit.observeAccount("v", Map("user" -> "u")) == Map(
            "login" -> "no"
          )
      )
    }
    val b3 = new Broker
    withBroker(b3) {
      val bad = List(
        ensureR("", "u", "p"),
        ensureR("v", "", "p"),
        ensureR("-p", "u", "p"),
        ensureR("v", "-u", "p"),
        ensureR("v w", "u", "p"),
        ensureR("v", "u;x", "p"),
        ensureR("v", "u", "p\u0000"),
        dropR("/", "u"),
        dropR("v", "u w")
      )
      check(
        "rabbit: bad names are refused before podman runs",
        bad.forall(a => rabbit(a).error.nonEmpty) && b3.calls.isEmpty
      )
    }
    val b4 = new Broker
    b4.failOn = "add_user"
    withBroker(b4) {
      val r = rabbit(ensureR("v", "u", "secret-pw"))
      check(
        "rabbit: the password is not in the error",
        r.error.nonEmpty && !r.error.contains("secret-pw") &&
          r.error.contains("***"),
        r.error
      )
    }
    check(
      "rabbit: its own policy operation",
      Policy.operationOf("ApplyRabbit").contains("apply-rabbit")
    )

    // ApplyContainers and its two reads, with podman replaced by a small node
    val oldPodman2 = TypedContainers.podman
    val oldHave = TypedContainers.havePodman
    val oldPause = TypedContainers.pullPause
    final class PodmanNode:
      var present = true
      var containers = Set.empty[String]
      var images = Set.empty[String]
      var pullFails = 0
      var calls = Vector.empty[String]
    def withPodman(n: PodmanNode)(body: => Unit): Unit =
      TypedContainers.havePodman = () => n.present
      TypedContainers.pullPause =
        scala.concurrent.duration.FiniteDuration(1, "ms")
      TypedContainers.podman = (_, args) =>
        n.calls :+= args.mkString(" ")
        args match
          case List("container", "exists", c) =>
            if n.containers(c) then ("", 0) else ("no such container", 1)
          case List("image", "exists", i) =>
            if n.images(i) then ("", 0) else ("no such image", 1)
          case List("rm", "-f", c)  => n.containers -= c; ("", 0)
          case List("rmi", "-f", i) => n.images -= i; ("", 0)
          case List("pull", i)      =>
            if n.pullFails > 0 then
              n.pullFails -= 1
              ("500 from the registry", 1)
            else
              n.images += i
              ("", 0)
          case _ => ("unexpected", 1)
      try body
      finally
        TypedContainers.podman = oldPodman2
        TypedContainers.havePodman = oldHave
        TypedContainers.pullPause = oldPause
    def containers(a: ContainerAction.Action*): ApplyReply =
      TypedContainers.apply(a.toList.map(x => ContainerAction(x)))
    def rmC(n: String) =
      ContainerAction.Action.RemoveContainer(RemoveContainer(n))
    def rmI(i: String) = ContainerAction.Action.RemoveImage(RemoveImage(i))
    def pullI(i: String) =
      ContainerAction.Action.PullImage(
        PullImage(image = i, hint = "the manifest")
      )
    val p1 = new PodmanNode
    p1.containers = Set("keystone")
    p1.images = Set("quay.io/x/keystone:1")
    withPodman(p1) {
      val r = containers(rmC("keystone"), rmI("quay.io/x/keystone:1"))
      check(
        "containers: a container and an image are removed",
        r.error.isEmpty && r.completed == 2 && p1.containers.isEmpty &&
          p1.images.isEmpty,
        r.toString
      )
      p1.calls = Vector.empty
      val r2 = containers(rmC("keystone"), rmI("quay.io/x/keystone:1"))
      check(
        "containers: what is gone is left alone",
        r2.error.isEmpty && !p1.calls.exists(_.startsWith("rm"))
      )
      p1.pullFails = 2
      val r3 = containers(pullI("quay.io/x/a:1"))
      check(
        "containers: a failed pull is tried again",
        r3.error.isEmpty && p1.images("quay.io/x/a:1"),
        r3.toString
      )
      p1.calls = Vector.empty
      containers(pullI("quay.io/x/a:1"))
      check(
        "containers: an image the node has is not pulled",
        !p1.calls.exists(_.startsWith("pull"))
      )
      p1.pullFails = 5
      val r4 = containers(rmC("a"), pullI("x/b:1"), rmC("c"))
      check(
        "containers: stops at the first failure, with the hint",
        r4.completed == 1 && r4.error.contains("pull image x/b:1") &&
          r4.error.contains("after 3 attempts") &&
          r4.error.contains("the manifest"),
        r4.toString
      )
      p1.containers = Set("k")
      p1.images = Set("a:1")
      check(
        "containers: the reads",
        TypedContainers.observeContainer("k") == Map("exists" -> "yes") &&
          TypedContainers.observeContainer("z") == Map("exists" -> "no") &&
          TypedContainers.observeImages("a:1,b:2,c:3") == Map(
            "missing" -> "b:2,c:3",
            "present" -> "a:1"
          )
      )
    }
    val p2 = new PodmanNode
    p2.present = false
    withPodman(p2) {
      check(
        "containers: no podman: nothing to remove, a pull says so, the reads say none",
        containers(rmC("a"), rmI("b")).error.isEmpty && p2.calls.isEmpty &&
          containers(pullI("q/x:1")).error
            .contains("podman is not installed") &&
          TypedContainers.observeImages("a:1") == Map(
            "missing" -> "a:1",
            "present" -> ""
          )
      )
    }
    val p3 = new PodmanNode
    withPodman(p3) {
      val bad = List(
        rmC(""),
        rmC("-f"),
        rmC("a b"),
        rmC("a/b"),
        rmI(""),
        rmI("-a"),
        rmI("a b"),
        rmI("a'b"),
        pullI(""),
        pullI("--tls-verify=false"),
        pullI("a;b")
      )
      check(
        "containers: bad names are refused before podman runs",
        bad.forall(a => containers(a).error.nonEmpty) && p3.calls.isEmpty
      )
    }
    check(
      "containers: its own policy operation",
      Policy.operationOf("ApplyContainers").contains("apply-containers")
    )

    keystoneChecks()
    openstackChecks()
    neutronChecks()
    glanceChecks()
    netChecks()

    // Path limits
    Files.createDirectories(dir.resolve("allowed"))
    val policy = dir.resolve("policy")
    Files.write(
      policy,
      s"""default_role admin
         |role deployer copy,apply-files
         |paths deployer $d/allowed/
         |role admin all
         |""".stripMargin.getBytes(StandardCharsets.UTF_8)
    )
    val revoked = dir.resolve("revoked")
    def headers(role: Option[String]): Metadata =
      val h = new Metadata()
      role.foreach(h.put(PathLimits.RoleKey, _))
      h
    def refused(role: Option[String], path: String): Boolean =
      PathLimits.refusal(headers(role), path, policy, revoked).isDefined
    check(
      "path limits: a limited role inside and outside its paths",
      !refused(Some("deployer"), s"$d/allowed/x") &&
        !refused(Some("deployer"), s"$d/allowed/new/dir/x") &&
        refused(Some("deployer"), s"$d/other/x") &&
        refused(Some("deployer"), s"$d/allowed/../other") &&
        refused(Some("deployer"), s"$d/allowed2/x")
    )
    check(
      "path limits: a caller with several roles may use what any of them may (comma-separated in the header)",
      !refused(Some("deployer,admin"), "/etc/passwd") &&
        !refused(Some("admin,deployer"), "/etc/passwd") &&
        refused(Some("deployer,deployer"), "/etc/passwd") &&
        !refused(Some("deployer,viewer"), s"$d/allowed/x")
    )
    check(
      "path limits: a role with no paths, and no role, are not limited",
      !refused(Some("admin"), "/etc/passwd") && !refused(None, "/etc/passwd")
    )
    Files.createSymbolicLink(dir.resolve("allowed/out"), Paths.get("/etc"))
    check(
      "path limits: a link out of the paths does not lead out",
      refused(Some("deployer"), s"$d/allowed/out/passwd")
    )
    check(
      "path limits: an unreadable policy limits nobody here (the interceptor refuses first)",
      !PathLimits
        .refusal(
          headers(Some("deployer")),
          "/x",
          dir.resolve("no-policy"),
          revoked
        )
        .isDefined
    )

    // Built-in refusals of ApplyAccess (docs/RESOURCE-LIMITS-DESIGN.md, L1): the same case table as the Go agent's
    // TestAccessRisk. root and toor have uid 0, svc has uid 1001; root and sysadm have gid 0, ops has gid 2001.
    val fakeAccounts = TypedAccess.Accounts(
      name => Map("root" -> "0", "toor" -> "00", "svc" -> "1001").get(name),
      name => Map("root" -> "0", "sysadm" -> "0", "ops" -> "2001").get(name)
    )
    def riskOf(a: AccessAction.Action): Option[String] =
      TypedAccess.risk(AccessAction(a), fakeAccounts)
    def riskIs(a: AccessAction.Action, part: String): Boolean =
      riskOf(a).exists(_.contains(part))
    check(
      "access limits: ordinary users and groups are not refused",
      List(
        AccessAction.Action.CreateUser(
          CreateUser(name = "deploy", uid = "1500", groups = Seq("ops", "ceph"))
        ),
        AccessAction.Action.ModifyUser(
          ModifyUser(name = "svc", shell = "/bin/false")
        ),
        AccessAction.Action.ModifyUser(
          ModifyUser(name = "svc", addGroups = Seq("ops"))
        ),
        AccessAction.Action.DeleteUser(DeleteUser(name = "svc")),
        AccessAction.Action.CreateGroup(CreateGroup(name = "g", gid = "2100")),
        AccessAction.Action.ModifyGroup(
          ModifyGroup(name = "ops", gid = "2002")
        ),
        AccessAction.Action.DeleteGroup(DeleteGroup(name = "ops")),
        AccessAction.Action.AddAuthorizedKey(
          AddAuthorizedKey(user = "svc", key = "ssh-ed25519 AAAA x")
        ),
        AccessAction.Action.AddAuthorizedKey(
          AddAuthorizedKey(user = "nobody-here", key = "ssh-ed25519 AAAA x")
        ),
        AccessAction.Action.RemoveAuthorizedKey(
          RemoveAuthorizedKey(user = "root", keyId = "ssh-ed25519 AAAA")
        )
      ).forall(a => riskOf(a).isEmpty)
    )
    check(
      "access limits: uid 0 in either spelling, on create and on modify",
      riskIs(
        AccessAction.Action.CreateUser(CreateUser(name = "r2", uid = "0")),
        "creates a user with uid 0"
      ) &&
        riskIs(
          AccessAction.Action.CreateUser(CreateUser(name = "r2", uid = "00")),
          "creates a user with uid 0"
        ) &&
        riskIs(
          AccessAction.Action.ModifyUser(ModifyUser(name = "svc", uid = "0")),
          "gives the user svc uid 0"
        )
    )
    check(
      "access limits: a privileged group among several, as primary group, by number, and by gid 0 under another name",
      riskIs(
        AccessAction.Action.CreateUser(
          CreateUser(name = "d", groups = Seq("ops", "sudo"))
        ),
        "group sudo"
      ) &&
        riskIs(
          AccessAction.Action.CreateUser(
            CreateUser(name = "d", group = "wheel")
          ),
          "group wheel"
        ) &&
        riskIs(
          AccessAction.Action.CreateUser(
            CreateUser(name = "d", groups = Seq("0"))
          ),
          "group 0"
        ) &&
        riskIs(
          AccessAction.Action.CreateUser(
            CreateUser(name = "d", groups = Seq("sysadm"))
          ),
          "group sysadm"
        ) &&
        riskIs(
          AccessAction.Action.CreateUser(
            CreateUser(name = "d", groups = Seq("docker"))
          ),
          "group docker"
        ) &&
        riskIs(
          AccessAction.Action.ModifyUser(
            ModifyUser(name = "svc", addGroups = Seq("adm"))
          ),
          "group adm"
        )
    )
    check(
      "access limits: changing or deleting the uid 0 user or the gid 0 group, and a key for the uid 0 user",
      riskIs(
        AccessAction.Action.ModifyUser(
          ModifyUser(name = "root", shell = "/bin/false")
        ),
        "changes the uid 0 user root"
      ) &&
        riskIs(
          AccessAction.Action.ModifyUser(
            ModifyUser(name = "toor", shell = "/bin/false")
          ),
          "changes the uid 0 user toor"
        ) &&
        riskIs(
          AccessAction.Action.DeleteUser(DeleteUser(name = "root")),
          "deletes the uid 0 user root"
        ) &&
        riskIs(
          AccessAction.Action.CreateGroup(CreateGroup(name = "g", gid = "0")),
          "gid 0"
        ) &&
        riskIs(
          AccessAction.Action.ModifyGroup(
            ModifyGroup(name = "root", gid = "5")
          ),
          "changes the gid 0 group root"
        ) &&
        riskIs(
          AccessAction.Action.ModifyGroup(ModifyGroup(name = "ops", gid = "0")),
          "gives the group ops gid 0"
        ) &&
        riskIs(
          AccessAction.Action.DeleteGroup(DeleteGroup(name = "sysadm")),
          "deletes the gid 0 group sysadm"
        ) &&
        riskIs(
          AccessAction.Action.AddAuthorizedKey(
            AddAuthorizedKey(user = "root", key = "ssh-ed25519 AAAA x")
          ),
          "adds a key for the uid 0 user root"
        )
    )
    val accessPolicy = dir.resolve("access-policy")
    Files.write(
      accessPolicy,
      """default_role admin
        |role applier facts,observe,apply-access
        |role boss all
        |role admin all
        |""".stripMargin.getBytes(StandardCharsets.UTF_8)
    )
    val riskyCall = List(
      AccessAction(
        AccessAction.Action.CreateUser(CreateUser(name = "ok", uid = "1500"))
      ),
      AccessAction(
        AccessAction.Action.CreateUser(CreateUser(name = "r2", uid = "0"))
      )
    )
    val safeCall = riskyCall.take(1)
    def accessRefusal(role: Option[String], call: List[AccessAction]) =
      AccessLimits.refusal(
        headers(role),
        call,
        fakeAccounts,
        accessPolicy,
        revoked
      )
    check(
      "access limits: a role without all is refused, in the agent's words, before anything is changed",
      accessRefusal(Some("applier"), riskyCall).contains(
        "role 'applier' may not make this change: it creates a user with uid 0 " +
          "(a root-equivalent change; only a role with the operation all may make it)"
      ) && accessRefusal(Some("applier"), safeCall).isEmpty
    )
    check(
      "access limits: a role with all, the default role, no role and no policy are not limited",
      accessRefusal(Some("boss"), riskyCall).isEmpty &&
        accessRefusal(Some("admin"), riskyCall).isEmpty &&
        accessRefusal(None, riskyCall).isEmpty &&
        AccessLimits
          .refusal(
            headers(Some("applier")),
            riskyCall,
            fakeAccounts,
            dir.resolve("no-policy"),
            revoked
          )
          .isEmpty
    )
    check(
      "access limits: a caller with several roles is limited only when none of them has all",
      accessRefusal(Some("applier,boss"), riskyCall).isEmpty &&
        accessRefusal(Some("applier,applier"), riskyCall).isDefined
    )

    // `limit` lines (L2/L3): the names a role may act on. The refusals are
    // asserted here, not logged as errors in a passing run.
    val limitPolicy = dir.resolve("limit-policy")
    Files.write(
      limitPolicy,
      """default_role admin
        |role deployer facts,observe,apply-access,apply-software
        |limit deployer packages ceph-*,chrony
        |limit deployer units ceph-*,chronyd.service
        |limit deployer users ceph,svc-*
        |limit deployer groups ceph
        |limit deployer usergroups ceph,svc
        |role other facts,observe
        |role open facts,apply-access,apply-software
        |role admin all
        |""".stripMargin.getBytes(StandardCharsets.UTF_8)
    )
    def limitRefusal(
        role: Option[String],
        method: String,
        needs: List[(String, String)]
    ) =
      NameLimits.refusal(headers(role), method, needs, limitPolicy, revoked)
    def pkg(n: String) = List("packages" -> n)
    check(
      "name limits: a listed package passes and an unlisted one is refused, in the agent's words",
      limitRefusal(
        Some("deployer"),
        "ApplySoftware",
        pkg("ceph-common")
      ).isEmpty &&
        limitRefusal(Some("deployer"), "ApplySoftware", pkg("openssh-server"))
          .contains(
            "role 'deployer' may install or remove only the packages ceph-*, chrony; " +
              "openssh-server is not one of them"
          ) &&
        limitRefusal(Some("deployer"), "ApplySoftware", pkg("ceph")).isDefined
    )
    check(
      "name limits: one unlisted name among several refuses the call",
      limitRefusal(
        Some("deployer"),
        "ApplySoftware",
        pkg("chrony") ++ pkg("telnetd")
      ).exists(_.contains("telnetd is not one of them"))
    )
    check(
      "name limits: units, users, groups and the groups of a user, each in its words",
      limitRefusal(
        Some("deployer"),
        "ApplySoftware",
        List("units" -> "ssh.service")
      ).contains(
        "role 'deployer' may control only the units ceph-*, chronyd.service; ssh.service is not one of them"
      ) &&
        limitRefusal(Some("deployer"), "ApplyAccess", List("users" -> "bob"))
          .contains(
            "role 'deployer' may change only the users ceph, svc-*; bob is not one of them"
          ) &&
        limitRefusal(Some("deployer"), "ApplyAccess", List("groups" -> "ops"))
          .contains(
            "role 'deployer' may change only the groups ceph; ops is not one of them"
          ) &&
        limitRefusal(
          Some("deployer"),
          "ApplyAccess",
          List("usergroups" -> "ops")
        ).contains(
          "role 'deployer' may give a user only the groups ceph, svc; ops is not one of them"
        ) &&
        limitRefusal(
          Some("deployer"),
          "ApplyAccess",
          List("users" -> "svc-web")
        ).isEmpty
    )
    check(
      "name limits: a role with no limit line for the kind, the default role, no role and no policy are not limited",
      limitRefusal(Some("open"), "ApplySoftware", pkg("anything")).isEmpty &&
        limitRefusal(Some("admin"), "ApplySoftware", pkg("anything")).isEmpty &&
        limitRefusal(None, "ApplySoftware", pkg("anything")).isEmpty &&
        NameLimits
          .refusal(
            headers(Some("deployer")),
            "ApplySoftware",
            pkg("anything"),
            dir.resolve("no-policy"),
            revoked
          )
          .isEmpty
    )
    check(
      "name limits: a role that may not make the call does not make it unlimited, and a second role that may, with no limit, does",
      limitRefusal(
        Some("deployer,other"),
        "ApplySoftware",
        pkg("telnetd")
      ).isDefined &&
        limitRefusal(
          Some("deployer,open"),
          "ApplySoftware",
          pkg("telnetd")
        ).isEmpty
    )
    def parseError(text: String): String =
      Policy.parse("default_role r\n" + text).left.getOrElse("")
    check(
      "name limits: the policy parser says what is wrong with a limit line",
      parseError("limit nobody users a\n").contains("not defined above it") &&
        parseError("role r facts\nlimit r colours red\n")
          .contains("unknown limit kind colours") &&
        parseError("role r facts\nlimit r users a\nlimit r users b\n")
          .contains("two limit lines for users") &&
        parseError("role r facts\nlimit r users *\n")
          .contains("not a usable limit pattern") &&
        parseError("role r facts\nlimit r users a*b\n")
          .contains("not a usable limit pattern") &&
        parseError("role r facts\nlimit r users ,\n")
          .contains("no patterns for users") &&
        parseError("role r facts\nlimit r users /etc/x\n")
          .contains("not a usable limit pattern")
    )
    check(
      "name limits: patterns match a whole name, or a prefix when they end in *",
      Policy.limitMatches("ceph-*", "ceph-common") &&
        Policy.limitMatches("ceph-*", "ceph-") &&
        !Policy.limitMatches("ceph-*", "ceph") &&
        !Policy.limitMatches("chrony", "chrony-extra") &&
        !Policy.limitMatches("chronyd.service", "chronyd") &&
        !Policy.limitMatches("ceph", "Ceph")
    )
    def needsOf(a: AccessAction.Action) =
      NameLimits.accessNeeds(AccessAction(a))
    check(
      "name limits: the names an access action acts on (a key counts as its user, a mount as nothing)",
      needsOf(
        AccessAction.Action.CreateUser(
          CreateUser(name = "u", group = "g", groups = Seq("a", "b"))
        )
      ) == List(
        "users" -> "u",
        "usergroups" -> "g",
        "usergroups" -> "a",
        "usergroups" -> "b"
      ) &&
        needsOf(
          AccessAction.Action.ModifyUser(
            ModifyUser(name = "u", addGroups = Seq("a"))
          )
        ) == List("users" -> "u", "usergroups" -> "a") &&
        needsOf(AccessAction.Action.DeleteUser(DeleteUser(name = "u"))) ==
        List("users" -> "u") &&
        needsOf(AccessAction.Action.ModifyGroup(ModifyGroup(name = "g"))) ==
        List("groups" -> "g") &&
        needsOf(
          AccessAction.Action.AddAuthorizedKey(
            AddAuthorizedKey(user = "u", key = "k")
          )
        ) == List("users" -> "u") &&
        needsOf(
          AccessAction.Action.RemoveAuthorizedKey(
            RemoveAuthorizedKey(user = "u", keyId = "k")
          )
        ) == List("users" -> "u") &&
        needsOf(AccessAction.Action.Unmount(Unmount(path = "/mnt"))) == Nil
    )
    def softNeedsOf(a: SoftwareAction.Action) =
      NameLimits.softwareNeeds(SoftwareAction(a))
    check(
      "name limits: the names a software action acts on (a systemd reload acts on none)",
      softNeedsOf(
        SoftwareAction.Action.PackageInstall(PackageInstall(name = "p"))
      ) == List("packages" -> "p") &&
        softNeedsOf(
          SoftwareAction.Action.PackageRemove(PackageRemove(name = "p"))
        ) == List("packages" -> "p") &&
        softNeedsOf(
          SoftwareAction.Action.UnitControl(
            UnitControl(unit = "u.service", verb = "start")
          )
        ) == List("units" -> "u.service") &&
        softNeedsOf(SoftwareAction.Action.ReloadUnits(ReloadUnits())) == Nil
    )

    // ApplyDatabase (docs/RESOURCE-LIMITS-DESIGN.md, L4): the same case table as the Go agent's TestDatabaseRisk,
    // TestDatabaseDeniedBy and TestDatabaseLimits.
    def ensureDb(dbs: Seq[String], user: String) =
      DatabaseAction(
        DatabaseAction.Action.Ensure(
          EnsureDatabases(databases = dbs, user = user, password = "pw")
        )
      )
    def dropDb(dbs: Seq[String], user: String) =
      DatabaseAction(
        DatabaseAction.Action.Drop(DropDatabases(databases = dbs, user = user))
      )
    def sqlUserDb(user: String) =
      DatabaseAction(
        DatabaseAction.Action.EnsureUser(
          EnsureSqlUser(
            user = user,
            hosts = Seq("%"),
            password = "pw",
            privileges = Seq("USAGE")
          )
        )
      )
    check(
      "database limits: the system databases and the server's own accounts are refused",
      DatabaseLimits.risk(ensureDb(Seq("nova"), "nova")).isEmpty &&
        DatabaseLimits
          .risk(ensureDb(Seq("nova", "mysql"), "nova"))
          .contains("makes or changes the system database mysql") &&
        DatabaseLimits
          .risk(ensureDb(Seq("Performance_Schema"), "x"))
          .contains(
            "makes or changes the system database Performance_Schema"
          ) &&
        DatabaseLimits.risk(ensureDb(Seq("sys"), "x")).isDefined &&
        DatabaseLimits
          .risk(ensureDb(Seq("information_schema"), "x"))
          .isDefined &&
        DatabaseLimits
          .risk(ensureDb(Seq("nova"), "root"))
          .contains("sets the password of the database account root") &&
        DatabaseLimits
          .risk(ensureDb(Seq("nova"), "ROOT"))
          .contains("sets the password of the database account ROOT") &&
        DatabaseLimits.risk(ensureDb(Seq("nova"), "mariadb.sys")).isDefined &&
        DatabaseLimits.risk(ensureDb(Seq("nova"), "mysql")).isDefined &&
        DatabaseLimits.risk(ensureDb(Seq("mysql_extra"), "rooty")).isEmpty &&
        DatabaseLimits.risk(dropDb(Seq("nova"), "nova")).isEmpty &&
        DatabaseLimits
          .risk(dropDb(Seq("mysql"), "nova"))
          .contains("drops the system database mysql") &&
        DatabaseLimits
          .risk(dropDb(Seq("nova"), "root"))
          .contains("drops the database account root") &&
        DatabaseLimits.risk(sqlUserDb("exporter")).isEmpty &&
        DatabaseLimits
          .risk(sqlUserDb("root"))
          .contains("sets the password of the database account root")
    )
    val dbPolicy = dir.resolve("db-policy")
    Files.write(
      dbPolicy,
      """default_role admin
        |role dbapplier facts,observe,apply-database
        |role dblimited facts,observe,apply-database
        |limit dblimited databases app_*,nova
        |limit dblimited sqlusers app_*,nova
        |role boss all
        |role admin all
        |""".stripMargin.getBytes(StandardCharsets.UTF_8)
    )
    val dbRisky =
      List(ensureDb(Seq("nova"), "nova"), dropDb(Seq("mysql"), "nova"))
    def dbRefusal(role: Option[String], call: List[DatabaseAction]) =
      DatabaseLimits.refusal(headers(role), call, dbPolicy, revoked)
    check(
      "database limits: a role without all is refused in the agent's words; all, the default role, no role and no policy are not limited",
      dbRefusal(Some("dbapplier"), dbRisky).exists(r =>
        r.startsWith(
          "role 'dbapplier' may not make this change: it drops the system database mysql"
        ) && r.endsWith("only a role with the operation all may make it)")
      ) &&
        dbRefusal(Some("dbapplier"), dbRisky.take(1)).isEmpty &&
        dbRefusal(Some("boss"), dbRisky).isEmpty &&
        dbRefusal(Some("admin"), dbRisky).isEmpty &&
        dbRefusal(None, dbRisky).isEmpty &&
        DatabaseLimits
          .refusal(
            headers(Some("dbapplier")),
            dbRisky,
            dir.resolve("no-policy"),
            revoked
          )
          .isEmpty &&
        dbRefusal(Some("dbapplier,boss"), dbRisky).isEmpty &&
        dbRefusal(Some("dbapplier,dbapplier"), dbRisky).isDefined
    )
    def dbLimit(role: String, a: DatabaseAction) =
      NameLimits.refusal(
        headers(Some(role)),
        "ApplyDatabase",
        NameLimits.databaseNeeds(a),
        dbPolicy,
        revoked
      )
    check(
      "database limits: the names an action acts on",
      NameLimits.databaseNeeds(ensureDb(Seq("a", "b"), "u")) ==
        List("databases" -> "a", "databases" -> "b", "sqlusers" -> "u") &&
        NameLimits.databaseNeeds(dropDb(Seq("a"), "u")) ==
        List("databases" -> "a", "sqlusers" -> "u") &&
        NameLimits.databaseNeeds(sqlUserDb("exporter")) ==
        List("sqlusers" -> "exporter")
    )
    check(
      "database limits: listed names pass and others are refused, in the agent's words",
      dbLimit(
        "dblimited",
        ensureDb(Seq("app_one", "nova"), "app_one")
      ).isEmpty &&
        dbLimit("dblimited", ensureDb(Seq("neutron"), "nova")).contains(
          "role 'dblimited' may change only the databases app_*, nova; neutron is not one of them"
        ) &&
        dbLimit("dblimited", ensureDb(Seq("nova"), "other")).contains(
          "role 'dblimited' may change only the database users app_*, nova; other is not one of them"
        ) &&
        dbLimit("dblimited", dropDb(Seq("zzz"), "nova")).isDefined &&
        dbLimit("dblimited", sqlUserDb("exporter")).isDefined &&
        dbLimit("dbapplier", ensureDb(Seq("anything"), "anyone")).isEmpty
    )
    check(
      "database limits: the kinds databases and sqlusers parse, another kind is said to be unknown",
      Policy
        .parse(Files.readString(dbPolicy))
        .exists(_.limits("dblimited")("databases") == List("app_*", "nova")) &&
        Policy
          .parse(
            "default_role r\nrole r facts,apply-database\nlimit r tables x\n"
          )
          .left
          .exists(_.contains("unknown limit kind tables"))
    )

    // ApplyContainers (docs/RESOURCE-LIMITS-DESIGN.md, L4): the same cases as the Go agent's TestContainerNeeds,
    // TestContainerLimitsParse and TestContainerLimits.
    def removeCtr(n: String) =
      ContainerAction(
        ContainerAction.Action.RemoveContainer(RemoveContainer(name = n))
      )
    def removeImg(i: String) =
      ContainerAction(
        ContainerAction.Action.RemoveImage(RemoveImage(image = i))
      )
    def pullImg(i: String) =
      ContainerAction(ContainerAction.Action.PullImage(PullImage(image = i)))
    val ctrPolicy = dir.resolve("ctr-policy")
    Files.write(
      ctrPolicy,
      """default_role admin
        |role ctrapplier facts,observe,apply-containers
        |role ctrlimited facts,observe,apply-containers
        |limit ctrlimited containers app-*,bootstrap
        |limit ctrlimited images quay.io/openstack.kolla/*,localhost/app:1
        |role admin all
        |""".stripMargin.getBytes(StandardCharsets.UTF_8)
    )
    def ctrLimit(role: String, a: ContainerAction) =
      NameLimits.refusal(
        headers(Some(role)),
        "ApplyContainers",
        NameLimits.containerNeeds(a),
        ctrPolicy,
        revoked
      )
    check(
      "container limits: the names an action acts on",
      NameLimits.containerNeeds(removeCtr("app-1")) ==
        List("containers" -> "app-1") &&
        NameLimits.containerNeeds(removeImg("quay.io/x/y:1")) ==
        List("images" -> "quay.io/x/y:1") &&
        NameLimits.containerNeeds(pullImg("quay.io/x/y:1")) ==
        List("images" -> "quay.io/x/y:1") &&
        NameLimits.containerNeeds(ContainerAction()) == Nil
    )
    check(
      "container limits: listed names and prefixes pass; others are refused in the agent's words",
      List(
        removeCtr("app-web"),
        removeCtr("bootstrap"),
        pullImg("quay.io/openstack.kolla/nova-api:2025.1-ubuntu-noble"),
        removeImg("quay.io/openstack.kolla/nova-api:2025.1-ubuntu-noble"),
        pullImg("localhost/app:1")
      ).forall(a => ctrLimit("ctrlimited", a).isEmpty) &&
        ctrLimit("ctrlimited", removeCtr("mariadb")).contains(
          "role 'ctrlimited' may remove only the containers app-*, bootstrap; mariadb is not one of them"
        ) &&
        ctrLimit("ctrlimited", pullImg("docker.io/evil/miner:latest")).contains(
          "role 'ctrlimited' may pull or remove only the images quay.io/openstack.kolla/*, localhost/app:1; " +
            "docker.io/evil/miner:latest is not one of them"
        )
    )
    check(
      "container limits: a reference must start with the prefix, and an exact reference matches only itself",
      List(
        "evil.io/quay.io/openstack.kolla/x",
        "quay.io/openstack.kollax/x",
        "localhost/app:2",
        "localhost/app"
      ).forall(i => ctrLimit("ctrlimited", removeImg(i)).isDefined) &&
        ctrLimit("ctrapplier", pullImg("docker.io/anything:1")).isEmpty
    )
    check(
      "container limits: an image pattern takes a /, a container or package pattern does not, and * alone is refused",
      Policy
        .parse(Files.readString(ctrPolicy))
        .exists(
          _.limits("ctrlimited")("images") ==
            List("quay.io/openstack.kolla/*", "localhost/app:1")
        ) &&
        parseError("role r facts\nlimit r images *\n")
          .contains("not a usable limit pattern") &&
        parseError("role r facts\nlimit r images /etc/x\n")
          .contains("not a usable limit pattern") &&
        parseError("role r facts\nlimit r containers quay.io/x\n")
          .contains("not a usable limit pattern") &&
        parseError("role r facts\nlimit r packages quay.io/x\n")
          .contains("not a usable limit pattern") &&
        Policy
          .parse(
            "default_role r\nrole r facts\nlimit r images quay.io/openstack.kolla/mariadb-server:2025.1@sha256:abc\n"
          )
          .isRight
    )

    // ApplyRabbit (docs/RESOURCE-LIMITS-DESIGN.md, L4): the same cases as the Go agent's TestRabbitRisk,
    // TestRabbitDeniedBy, TestRabbitNeeds and TestRabbitLimits.
    def ensureRmq(v: String, u: String) =
      RabbitAction(
        RabbitAction.Action.Ensure(
          EnsureRabbitAccount(vhost = v, user = u, password = "pw")
        )
      )
    def dropRmq(v: String, u: String) =
      RabbitAction(
        RabbitAction.Action.Drop(DropRabbitAccount(vhost = v, user = u))
      )
    check(
      "rabbit limits: the broker's own account guest is refused, by exact name",
      RabbitLimits.risk(ensureRmq("nova", "nova")).isEmpty &&
        RabbitLimits
          .risk(ensureRmq("nova", "guest"))
          .contains(
            "sets the password of the broker account guest and gives it permissions"
          ) &&
        RabbitLimits.risk(ensureRmq("/", "guest")).isDefined &&
        RabbitLimits
          .risk(dropRmq("nova", "guest"))
          .contains("drops the broker account guest") &&
        RabbitLimits.risk(dropRmq("nova", "nova")).isEmpty &&
        RabbitLimits.risk(ensureRmq("nova", "Guest")).isEmpty &&
        RabbitLimits.risk(ensureRmq("guest", "nova")).isEmpty &&
        RabbitLimits.risk(RabbitAction()).isEmpty
    )
    val rmqPolicy = dir.resolve("rmq-policy")
    Files.write(
      rmqPolicy,
      """default_role admin
        |role rmqapplier facts,observe,apply-rabbit
        |role rmqlimited facts,observe,apply-rabbit
        |limit rmqlimited vhosts app_*,nova
        |limit rmqlimited rabbitusers app_*,nova
        |role boss all
        |role admin all
        |""".stripMargin.getBytes(StandardCharsets.UTF_8)
    )
    val rmqRisky = List(ensureRmq("nova", "nova"), ensureRmq("nova", "guest"))
    def rmqRefusal(role: Option[String], call: List[RabbitAction]) =
      RabbitLimits.refusal(headers(role), call, rmqPolicy, revoked)
    check(
      "rabbit limits: a role without all is refused in the agent's words; all, the default role, no role and no policy are not limited",
      rmqRefusal(Some("rmqapplier"), rmqRisky).exists(r =>
        r.startsWith(
          "role 'rmqapplier' may not make this change: it sets the password of the broker account guest and gives it permissions"
        ) && r.endsWith("only a role with the operation all may make it)")
      ) &&
        rmqRefusal(Some("rmqapplier"), rmqRisky.take(1)).isEmpty &&
        rmqRefusal(Some("boss"), rmqRisky).isEmpty &&
        rmqRefusal(Some("admin"), rmqRisky).isEmpty &&
        rmqRefusal(None, rmqRisky).isEmpty &&
        RabbitLimits
          .refusal(
            headers(Some("rmqapplier")),
            rmqRisky,
            dir.resolve("no-policy"),
            revoked
          )
          .isEmpty &&
        rmqRefusal(Some("rmqapplier,boss"), rmqRisky).isEmpty
    )
    def rmqLimit(role: String, a: RabbitAction) =
      NameLimits.refusal(
        headers(Some(role)),
        "ApplyRabbit",
        NameLimits.rabbitNeeds(a),
        rmqPolicy,
        revoked
      )
    check(
      "rabbit limits: the names an action acts on",
      NameLimits.rabbitNeeds(ensureRmq("nova", "nova_user")) ==
        List("vhosts" -> "nova", "rabbitusers" -> "nova_user") &&
        NameLimits.rabbitNeeds(dropRmq("nova", "nova_user")) ==
        List("vhosts" -> "nova", "rabbitusers" -> "nova_user") &&
        NameLimits.rabbitNeeds(ensureRmq("/", "nova")) ==
        List("vhosts" -> "/", "rabbitusers" -> "nova") &&
        NameLimits.rabbitNeeds(RabbitAction()) == Nil
    )
    check(
      "rabbit limits: listed names pass; others, and the default vhost, are refused in the agent's words",
      List(
        ensureRmq("app_web", "app_web"),
        ensureRmq("nova", "nova"),
        dropRmq("app_x", "app_x")
      ).forall(a => rmqLimit("rmqlimited", a).isEmpty) &&
        rmqLimit("rmqlimited", ensureRmq("cinder", "nova")).contains(
          "role 'rmqlimited' may change only the RabbitMQ vhosts app_*, nova; cinder is not one of them"
        ) &&
        rmqLimit("rmqlimited", ensureRmq("nova", "cinder")).contains(
          "role 'rmqlimited' may change only the RabbitMQ users app_*, nova; cinder is not one of them"
        ) &&
        rmqLimit("rmqlimited", ensureRmq("/", "nova")).exists(
          _.contains("/ is not one of them")
        ) &&
        rmqLimit("rmqapplier", ensureRmq("anything", "anyone")).isEmpty
    )
    check(
      "rabbit limits: the kinds vhosts and rabbitusers parse; a slash and * alone are refused",
      Policy
        .parse(Files.readString(rmqPolicy))
        .exists(_.limits("rmqlimited")("vhosts") == List("app_*", "nova")) &&
        parseError("role r facts\nlimit r vhosts /\n")
          .contains("not a usable limit pattern") &&
        parseError("role r facts\nlimit r vhosts *\n")
          .contains("not a usable limit pattern") &&
        parseError("role r facts\nlimit r rabbitusers a/b\n")
          .contains("not a usable limit pattern")
    )

    // The interceptor puts the caller's role in the headers
    val decision: AuthInterceptor.Decision =
      AuthInterceptor.Decision.Allow("x", Some("deployer"))
    check(
      "the decision carries the role",
      decision match
        case AuthInterceptor.Decision.Allow(_, role) =>
          role.contains("deployer")
        case _ => false
    )

    if failures == 0 then println(s"AgentTypedCheck: all $passes checks pass")
    else
      println(s"AgentTypedCheck: $failures failed, $passes passed")
      sys.exit(1)
