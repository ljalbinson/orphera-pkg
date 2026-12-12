// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Unseals every OpenBao node that is sealed, with the keys bao_init.scala kept in the secret store (BAO_KEY_THRESHOLD
// of them: <prefix>/unseal-1 and on). A node that is unsealed is left alone, so run it again whenever a node was
// restarted (a restart seals it). A node that has not joined the cluster yet is waited for, up to two minutes: unseal
// the first node (it is first in BAO_NODES) and the others join and are unsealed in the same run.
//
// The keys are read, not made: if one is not in the secret store the description is refused, saying so
// (run bao_init.scala first). Each key is in the command line of `bao operator unseal` for a moment on the node, as
// the passwords in the other manifests' installers are; only root can read that there.
//
//   orphera apply manifests/bao_unseal.scala --check
//   orphera apply manifests/bao_unseal.scala
//
// Settings: config/bao-site.env (the file BAO_SITE names), or the same names in the environment, which win:
// BAO_NODES, BAO_DOMAIN, BAO_KEY_THRESHOLD, BAO_SECRET_PREFIX.
object bao_unseal extends OrpheraApply:
  import Resources.*

  private val site = SiteFile.load("bao-site.env", "BAO_SITE")
  private def env(key: String, default: String): String =
    sys.env
      .get(key)
      .map(_.trim)
      .filter(_.nonEmpty)
      .orElse(site.get(key).map(_.trim).filter(_.nonEmpty))
      .getOrElse(default)

  private val allNodes =
    env("BAO_NODES", "bao0 bao1 bao2").split("[ ,]+").toList.filter(_.nonEmpty)
  private val domain = env("BAO_DOMAIN", "ljalbinson.com")
  private val prefix = env("BAO_SECRET_PREFIX", "bao")
  private val threshold = env("BAO_KEY_THRESHOLD", "3").toInt
  require(threshold >= 1 && threshold <= 10, "BAO_KEY_THRESHOLD is 1 to 10")

  // Not Secrets.secret: that would make a random value for a name that has none.
  private val keys: List[Secret] =
    (1 to threshold).toList.map(i =>
      Secrets
        .lookup(s"$prefix/unseal-$i")
        .getOrElse(
          throw new IllegalArgumentException(
            s"the secret $prefix/unseal-$i is not in the secret store: run manifests/bao_init.scala first"
          )
        )
    )

  override def nodes: List[String] = allNodes

  def describe(target: Node): List[ApplyResource] =
    val fqdn = s"${target.name}.$domain"
    val setup = s"export BAO_ADDR=https://$fqdn:8200 BAO_CACERT=/etc/ipa/ca.crt"
    val unsealed =
      """bao status -format=json 2>/dev/null | grep -Eq '"sealed": *false'"""
    val initialised =
      """bao status -format=json 2>/dev/null | grep -Eq '"initialized": *true'"""
    // The keys are sent again until the node says it is unsealed: a node that joins the cluster while the keys are
    // arriving forgets the ones it had, and the first run on bao1 and bao2 found them still sealed.
    val unseal = keys
      .map(k => s"bao operator unseal ${k.reveal} >/dev/null 2>&1")
      .mkString("; ")
    List(
      command(
        "unseal OpenBao",
        s"""$setup
           |i=0
           |until $initialised; do
           |  i=$$((i + 1))
           |  if [ $$i -gt 60 ]; then echo "OpenBao on ${target.name} is not initialised (has it joined the cluster?)" >&2; exit 1; fi
           |  sleep 2
           |done
           |n=0
           |until $unsealed; do
           |  n=$$((n + 1))
           |  if [ $$n -gt 10 ]; then echo "${target.name} is still sealed: $$(bao status 2>&1 | grep -E 'Sealed|Progress|Initialized' | tr -s ' ' | tr '\\n' ';')" >&2; exit 1; fi
           |  $unseal
           |  sleep 3
           |done
           |""".stripMargin,
        unless = s"$setup; $unsealed",
        timeout = 240
      )
    )
