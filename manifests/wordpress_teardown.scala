// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*
import orphera.orchestrator.ClusterPlaybookDsl.*

// Tears down what wordpress_site.scala (above) builds: the wordpress
// database/user on the Galera cluster, and the nginx + php8.3-fpm +
// WordPress install on tst7. Two stages, mirroring that file's own
// asymmetric shape — one targets tst3 (the Galera cluster), the other
// targets tst7 (the standalone WordPress node) — rather than one shared
// stage, since they're two different machines doing two unrelated kinds
// of cleanup.
//
// Same full-purge convention as mariadb_galera_teardown.scala, not
// cephadm_teardown.scala's leave-packages-in-place approach: nginx,
// php8.3-fpm and friends are normal, fast apt packages (not
// slow-to-reinstall cephadm/podman), and tst7 exists solely for this one
// exercise (see inventory.yaml's own comment on tst7), so there's no
// reason to leave anything behind between runs.
object wordpress_teardown extends OrpheraClusterPlaybook:

  // Must match wordpress_site.scala's own dbName/dbUser exactly — not
  // imported from that file since manifests in this project are each
  // standalone-compiled scripts (see mariadb_galera_rolling_restart.scala's
  // own header comment for why duplicating rather than sharing a module is
  // the established convention here).
  private val dbName = "wordpress"
  private val dbUser = "wordpress_user"

  // tst3 only. `DROP ... IF EXISTS` is idempotent — safe to run again even
  // if wordpress_site.scala's create-wordpress-database stage never ran
  // (or already failed) on this cluster. Galera replicates this
  // synchronously to tst4/tst5 as well, same reasoning as the CREATE on
  // the way up.
  private val dropDatabasePlan: ApplyPlan =
    ApplyPlan.orFail(
      "wordpress-database-gone",
      List(Resources.absentSqlDatabase("wordpress", List(dbName), dbUser))
    )

  // Not package-owned, so purging nginx doesn't reliably clean these up:
  // /var/www/wordpress was never shipped by any package, and
  // sites-available/sites-enabled/wordpress are files this project wrote
  // directly, not packaged conffiles nginx's own postrm knows to remove —
  // same "don't trust purge's own behavior for anything this project
  // wrote itself" reasoning as mariadb_galera_teardown.scala's
  // haproxyKeepalivedCleanupPlan.
  private val wordpressCleanupPlan: ApplyPlan =
    import Resources.{absentDirectory, absentFile, absentSymlink}
    val link = absentSymlink("/etc/nginx/sites-enabled/wordpress")
    ApplyPlan.orFail(
      "wordpress-cleanup",
      List(
        link,
        absentFile("/etc/nginx/sites-available/wordpress").after(link),
        absentDirectory("/var/www/wordpress", recursive = true)
      )
    )

  // Stopped through the apply engine: nothing to do for a unit that is not there or is already stopped.
  private val stopWebPlan: ApplyPlan =
    import Resources.*
    ApplyPlan.orFail(
      "wordpress-stop-web",
      List(
        service("nginx", enabled = None, running = Some(false)),
        service("php8.3-fpm", enabled = None, running = Some(false))
      )
    )

  val playbook: ClusterPlaybook =
    clusterPlaybook("wordpress-teardown")(
      stage("drop-wordpress-database", "tst3")
        .task(s"drop $dbName database and $dbUser on the Galera cluster")(
          Task.Apply(dropDatabasePlan)
        )
        .build,

      stage("teardown-tst7", "tst7")
        .task("stop nginx and php8.3-fpm")(Task.Apply(stopWebPlan))
        .task("purge nginx, php8.3-fpm and PHP extensions")(
          Task.Remove(
            packages = List(
              "nginx",
              "php8.3-fpm",
              "php8.3-mysql",
              "php8.3-curl",
              "php8.3-gd",
              "php8.3-mbstring",
              "php8.3-xml",
              "php8.3-zip"
            ),
            purge = true
          )
        )
        .task("autoremove now-unneeded dependencies")(
          Task.AutoRemove(purge = true)
        )
        .task("remove leftover WordPress files and nginx site config")(
          Task.Apply(wordpressCleanupPlan)
        )
        .build
    )
