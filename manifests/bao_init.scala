// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Initialises the OpenBao cluster, once, on BAO_FIRST (default bao0): `bao operator init` makes the unseal keys (Shamir
// shares) and the root token, which are shown once and never again. The command's output is not printed: it is kept
// in the secret store as <prefix>/unseal-1 to <prefix>/unseal-N (N = BAO_KEY_SHARES) and <prefix>/root-token
// (BAO_SECRET_PREFIX, default bao), in one save (see `command(..., secrets = ...)` in docs/APPLY-DESIGN.md). The other
// nodes join the first one by themselves (retry_join); bao_unseal.scala unseals them all.
//
// It runs only when OpenBao says it is not initialised, and it is refused when a secret of those names already
// exists: that means the cluster was initialised before. If the cluster was rebuilt and the old keys are no longer
// wanted, remove them first (`orphera secrets remove bao/root-token`, and the unseal-N ones).
//
//   orphera apply manifests/bao_init.scala --check
//   orphera apply manifests/bao_init.scala
//
// Back up the secret store (`~/.config/orphera`, see `orphera secrets`): the keys exist nowhere else, and a cluster
// whose keys are lost cannot be opened again.
//
// Settings: config/bao-site.env (the file BAO_SITE names), or the same names in the environment, which win:
// BAO_FIRST, BAO_DOMAIN, BAO_KEY_SHARES, BAO_KEY_THRESHOLD, BAO_SECRET_PREFIX.
object bao_init extends OrpheraApply:
  import Resources.*

  private val site = SiteFile.load("bao-site.env", "BAO_SITE")
  private def env(key: String, default: String): String =
    sys.env
      .get(key)
      .map(_.trim)
      .filter(_.nonEmpty)
      .orElse(site.get(key).map(_.trim).filter(_.nonEmpty))
      .getOrElse(default)

  private val first = env("BAO_FIRST", "bao0")
  private val domain = env("BAO_DOMAIN", "ljalbinson.com")
  private val prefix = env("BAO_SECRET_PREFIX", "bao")
  private val shares = env("BAO_KEY_SHARES", "5").toInt
  private val threshold = env("BAO_KEY_THRESHOLD", "3").toInt
  require(
    shares >= 1 && shares <= 10 && threshold >= 1 && threshold <= shares,
    s"BAO_KEY_SHARES (1 to 10) and BAO_KEY_THRESHOLD (1 to the shares) are $shares and $threshold"
  )

  override def nodes: List[String] = List(first)

  def describe(target: Node): List[ApplyResource] =
    val fqdn = s"${target.name}.$domain"
    val setup = s"export BAO_ADDR=https://$fqdn:8200 BAO_CACERT=/etc/ipa/ca.crt"
    val fields =
      (1 to shares).toList.map(i =>
        s"$prefix/unseal-$i" -> s"/unseal_keys_b64/${i - 1}"
      ) :+ (s"$prefix/root-token" -> "/root_token")
    List(
      command(
        "initialise OpenBao and keep its keys as secrets",
        s"$setup; bao operator init -key-shares=$shares -key-threshold=$threshold -format=json",
        unless =
          s"""$setup; bao status -format=json 2>/dev/null | grep -Eq '"initialized": *true'""",
        timeout = 120,
        secrets = Some(SecretCapture.Fields(fields))
      )
    )
