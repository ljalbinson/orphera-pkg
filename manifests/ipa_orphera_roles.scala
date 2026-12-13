// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// The FreeIPA groups that give Orphera roles (docs/KERBEROS-AUTHZ-DESIGN.md): orphera-viewers, orphera-deployers and
// orphera-admins, made on the IPA server, and the users named in IPA_ORPHERA_VIEWERS, IPA_ORPHERA_DEPLOYERS and
// IPA_ORPHERA_ADMINS put in them (the last defaults to admin). The kerberos section of access.yaml says which role each
// group gives; this only makes the groups and their members. Users are not made here: `ipa user-add NAME --first=...
// --last=... --password` on the server first. A member on a node whose own account of that name exists in /etc/passwd
// (localadmin on the lab nodes) is looked up there, not in IPA, so its IPA groups do not show on that node; use an IPA
// user that has no local account for roles.
//
//   orphera apply manifests/ipa_orphera_roles.scala --check
//   orphera apply manifests/ipa_orphera_roles.scala        # a second run changes nothing
//
// The secret is the server's (ipa/admin): see ipa_server.scala. It goes on the command line of kinit, as in the
// installers. Not compiled or run where this was written.
//
// Settings: config/ipa-site.env (the file IPA_SITE names), or the same names in the environment, which win:
// IPA_SERVER, IPA_SECRET_PREFIX, IPA_ORPHERA_VIEWERS, IPA_ORPHERA_DEPLOYERS, IPA_ORPHERA_ADMINS.
object ipa_orphera_roles extends OrpheraApply:
  import Resources.*

  private val site = SiteFile.load("ipa-site.env", "IPA_SITE")
  private def env(key: String, default: String): String =
    sys.env
      .get(key)
      .map(_.trim)
      .filter(_.nonEmpty)
      .orElse(site.get(key).map(_.trim).filter(_.nonEmpty))
      .getOrElse(default)
  private def list(key: String, default: String): List[String] =
    env(key, default).split("[ ,]+").toList.filter(_.nonEmpty)

  private val server = env("IPA_SERVER", "ipa0")
  private val secretPrefix = env("IPA_SECRET_PREFIX", "ipa")

  // group, what it is for, the users to put in it
  private val roleGroups: List[(String, String, List[String])] = List(
    ("orphera-viewers", "Orphera role viewer", list("IPA_ORPHERA_VIEWERS", "")),
    (
      "orphera-deployers",
      "Orphera role deployer",
      list("IPA_ORPHERA_DEPLOYERS", "")
    ),
    (
      "orphera-admins",
      "Orphera role admin",
      list("IPA_ORPHERA_ADMINS", "admin")
    )
  )
  require(
    roleGroups.flatMap(_._3).forall(_.matches("[a-z_][a-z0-9_.-]{0,31}")),
    "the users in IPA_ORPHERA_* must be plain account names in lower case"
  )

  override def nodes: List[String] = List(server)

  private val adminPassword =
    val s = Secrets.secret(s"$secretPrefix/admin")
    require(
      s.reveal.matches("[A-Za-z0-9_.-]{8,}"),
      s"the secret $secretPrefix/admin must be at least 8 characters of letters, digits, _ . -"
    )
    s

  // Runs `what` as the IPA administrator, with a ticket cache of its own that is removed at the end.
  private def asAdmin(what: String): String =
    s"""c=$$(mktemp); trap 'rm -f $$c' EXIT; export KRB5CCNAME=FILE:$$c; """ +
      s"""echo '${adminPassword.reveal}' | kinit admin >/dev/null && $what"""

  def describe(target: Node): List[ApplyResource] =
    roleGroups.flatMap { case (group, purpose, users) =>
      val made = command(
        s"make the IPA group $group",
        asAdmin(s"ipa group-add $group --desc='$purpose'"),
        unless = asAdmin(s"ipa group-show $group"),
        timeout = 120
      )
      val members = users.map(user =>
        command(
          s"put $user in $group",
          asAdmin(s"ipa group-add-member $group --users=$user"),
          unless = asAdmin(
            s"ipa group-show $group --raw | grep -q '^ *member: uid=$user,'"
          ),
          timeout = 120
        ).after(made)
      )
      made :: members
    }
