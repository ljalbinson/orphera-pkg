// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Lab test of a role with no `run` for the certificate kinds (docs/TYPED-ACTIONS-PLAN.md):
// a CA, a server certificate, a request signed into a leaf certificate, a chain, and the CA
// that Keystone presents, all made by the agent's own crypto (agent 0.1.232), no `command`.
//
//   tst13  everything under /var/lib/orphera/norun-certs/
//
//   orphera apply manifests/norun_certs_lab.scala --check
//   orphera apply manifests/norun_certs_lab.scala
//   orphera apply manifests/norun_certs_lab.scala            (again: unchanged)
//   NORUN_NAME=extra.norun.lab orphera apply manifests/norun_certs_lab.scala
//   NORUN_TRUST=true orphera apply manifests/norun_certs_lab.scala
//
// The third run is unchanged; the fourth issues the web certificate and the chain again,
// because the certificate does not name the extra name; the fifth puts the lab CA in the
// system trust store.
//
// With the role `noruncerts` (apply-certs and apply-files, `paths` limited to
// /var/lib/orphera/norun-certs/ and the trust store directory):
//
//   export ORPHERA_OPERATOR=certtester
//   orphera apply manifests/norun_certs_lab.scala
//   NORUN_DIR=/etc/orphera-agent orphera apply manifests/norun_certs_lab.scala
//
// The second is refused: a path outside the role's paths, or inside the agent's own directory.
// norun_certs_lab_remove.scala undoes it.
object norun_certs_lab extends OrpheraApply:
  import Resources.*

  override def nodes: List[String] = List("tst13")

  private val dir =
    sys.env.getOrElse("NORUN_DIR", "/var/lib/orphera/norun-certs")
  private val extra = sys.env.get("NORUN_NAME").toList
  private val trust = sys.env.get("NORUN_TRUST").contains("true")

  def describe(target: Node): List[ApplyResource] =
    val top = directory(dir, mode = "0755")
    val caDir = directory(s"$dir/ca", mode = "0700").after(top)
    val ca = x509Ca(
      "the lab CA",
      s"$dir/ca",
      "Norun Lab CA",
      days = 3000,
      keyBits = 2048
    )
      .after(caDir)
    val caCrt = s"$dir/ca/ca.crt"
    val caKey = s"$dir/ca/ca.key"
    val web = x509Certificate(
      "the web certificate",
      s"$dir/web.key",
      s"$dir/web.crt",
      caCrt,
      caKey,
      "web.norun.lab",
      dnsNames = List("web.norun.lab", "www.norun.lab") ++ extra,
      ipAddresses = List("10.1.2.3"),
      days = 1100
    ).after(ca)
    val chain = certificateChain(
      "the web chain",
      s"$dir/web.crt",
      caCrt,
      s"$dir/web-chain.pem",
      key = s"$dir/web.key",
      caCopy = s"$dir/web-ca.crt"
    ).after(web)
    val req = x509Request(
      "the leaf request",
      s"$dir/leaf.key",
      s"$dir/leaf.csr",
      "leaf.norun.lab"
    )
      .after(top)
    val leaf = x509Sign(
      "the leaf certificate",
      s"$dir/leaf.csr",
      s"$dir/leaf.crt",
      caCrt,
      caKey,
      dnsNames = List("leaf.norun.lab"),
      days = 1100
    ).after(req, ca)
    val keystone = serverCa(
      "the CA of Keystone",
      "tst6.ljalbinson.com",
      5000,
      s"$dir/keystone-ca.crt",
      trust = false
    ).after(top)
    val trusted =
      if trust then
        List(
          trustedCa("the lab CA is trusted", caCrt, name = "norun-lab-ca")
            .after(ca)
        )
      else Nil
    List(top, caDir, ca, web, chain, req, leaf, keystone) ++ trusted
