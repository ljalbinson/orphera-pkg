// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

/** The prod OpenStack cloud's names, addresses, ports and devices, read from
  * one file (`config/prod-site.env`, or the file `PROD_SITE` names) so that the
  * manifests (`manifests/prod_*.scala`) and the scripts (`utils/prod-*.sh`,
  * which source the same file through `utils/prod-site.sh`) cannot disagree.
  *
  * The file is plain `KEY=VALUE` lines (`#` comments and blank lines are
  * ignored); a value may be in double quotes, and has no `$` or backtick, since
  * the shell reads the same file. A list is a space-separated value, and a list
  * of nodes is `name=address` words.
  *
  * It is read the first time a value is asked for, and a missing file or key
  * stops the run there with a message that names the file and the key.
  */
object ProdSite:

  val DefaultFile = "prod-site.env"

  /** The file: `PROD_SITE` if set, else the config directory's. */
  def location: String =
    sys.env
      .get("PROD_SITE")
      .map(_.trim)
      .filter(_.nonEmpty)
      .getOrElse(s"${Locations.configDir.stripSuffix("/")}/$DefaultFile")

  /** The values of a file's text, or what is wrong with it. */
  def parse(text: String): Either[String, Map[String, String]] =
    val Line = """([A-Z][A-Z0-9_]*)=(.*)""".r
    text.linesIterator.zipWithIndex
      .map((l, i) => (l.trim, i + 1))
      .filter((l, _) => l.nonEmpty && !l.startsWith("#"))
      .foldLeft[Either[String, Map[String, String]]](Right(Map.empty)) {
        case (acc, (line, n)) =>
          acc.flatMap { m =>
            line match
              case Line(key, raw) =>
                val value =
                  if raw.length >= 2 && raw.startsWith("\"") && raw.endsWith(
                      "\""
                    )
                  then raw.substring(1, raw.length - 1)
                  else raw
                if value.contains("$") || value.contains("`") then
                  Left(s"line $n: $key has a $$ or a backtick in its value")
                else if m.contains(key) then Left(s"line $n: $key is given twice")
                else Right(m + (key -> value.trim))
              case _ =>
                Left(s"line $n is not KEY=VALUE: $line")
          }
      }

  /** The words of a list value. */
  def words(value: String): List[String] =
    value.split("\\s+").toList.filter(_.nonEmpty)

  /** The `name=address` words of a nodes value, in order. */
  def nodeList(key: String, value: String): Either[String, List[(String, String)]] =
    val pairs = words(value).map { w =>
      w.split("=", -1).toList match
        case n :: ip :: Nil if n.nonEmpty && ip.nonEmpty => Right((n, ip))
        case _ => Left(s"$key: '$w' is not name=address")
      }
    pairs.collectFirst { case Left(e) => e } match
      case Some(e) => Left(e)
      case None    =>
        val ok = pairs.collect { case Right(p) => p }
        if ok.isEmpty then Left(s"$key has no nodes")
        else if ok.map(_._1).distinct.size != ok.size then
          Left(s"$key: a node name is given twice")
        else Right(ok)

  private lazy val values: Map[String, String] =
    val file = location
    Locations
      .read(file)
      .flatMap(parse)
      .fold(
        err => throw new IllegalStateException(s"prod site file $file: $err"),
        identity
      )

  private def str(key: String): String =
    values.getOrElse(
      key,
      throw new IllegalStateException(s"prod site file $location: $key is not set")
    )

  private def nodes(key: String): List[(String, String)] =
    nodeList(key, str(key)).fold(
      err => throw new IllegalStateException(s"prod site file $location: $err"),
      identity
    )

  private def port(name: String): Int =
    val key = s"PROD_PORT_$name"
    str(key).toIntOption.filter(p => p > 0 && p < 65536).getOrElse(
      throw new IllegalStateException(
        s"prod site file $location: $key is not a port number: ${str(key)}"
      )
    )

  // The cloud
  def vip: String = str("PROD_VIP")
  def vipName: String = str("PROD_VIP_NAME")

  /** The prefix length of the VIP's network (the 24 of 10.10.1.10/24). */
  def vipPrefix: Int =
    str("PROD_VIP_PREFIX").toIntOption.filter(p => p > 0 && p <= 32).getOrElse(
      throw new IllegalStateException(
        s"prod site file $location: PROD_VIP_PREFIX is not a prefix length: ${str("PROD_VIP_PREFIX")}"
      )
    )
  def domain: String = str("PROD_DOMAIN")

  /** The cloud's DNS zone, with the final dot. */
  def zone: String = s"$vipName."

  // The nodes
  def controlNodes: List[(String, String)] = nodes("PROD_CONTROL_NODES")
  def computeNodes: List[(String, String)] = nodes("PROD_COMPUTE_NODES")
  def controlNames: List[String] = controlNodes.map(_._1)
  def computeNames: List[String] = computeNodes.map(_._1)
  def controlIps: List[String] = controlNodes.map(_._2)

  /** The node that does the one-writer steps. */
  def initNode: String =
    values.getOrElse("PROD_INIT_NODE", controlNames.headOption.getOrElse(""))

  /** The address of a control or compute node. */
  def ip(node: String): String =
    (controlNodes ++ computeNodes)
      .collectFirst { case (n, a) if n == node => a }
      .getOrElse(
        throw new IllegalStateException(
          s"prod site file $location: $node is not a prod node"
        )
      )

  // The provider network
  def controlProviderNic: String = str("PROD_CONTROL_PROVIDER_NIC")
  def computeProviderNic: String = str("PROD_COMPUTE_PROVIDER_NIC")
  def providerBridge: String = str("PROD_PROVIDER_BRIDGE")
  def physnet: String = str("PROD_PHYSNET")
  def providerNetwork: String = str("PROD_PROVIDER_NETWORK")
  def providerCidr: String = str("PROD_PROVIDER_CIDR")
  def providerGateway: String = str("PROD_PROVIDER_GATEWAY")

  /** The first and last address of the range the external subnet hands out. */
  def providerPool: (String, String) =
    (str("PROD_PROVIDER_POOL_START"), str("PROD_PROVIDER_POOL_END"))

  // DNS
  def dnsServers: List[String] = words(str("PROD_DNS_SERVERS"))
  def zoneSecondaries: List[String] = words(str("PROD_ZONE_SECONDARIES"))
  def zoneEmail: String = str("PROD_ZONE_EMAIL")

  // Images
  def kollaRegistry: String = str("PROD_KOLLA_REGISTRY")
  def kollaCache: String = str("PROD_KOLLA_CACHE")

  // Ports
  def mysqlPort: Int = port("MYSQL")

  /** The haproxy listener on the VIP that spreads reads over all nodes. */
  def mysqlReadPort: Int = port("MYSQL_READ")
  def keystonePort: Int = port("KEYSTONE")
  def placementPort: Int = port("PLACEMENT")
  def glancePort: Int = port("GLANCE")
  def cinderPort: Int = port("CINDER")
  def neutronPort: Int = port("NEUTRON")
  def novaPort: Int = port("NOVA")
  def novncPort: Int = port("NOVNC")
  def designatePort: Int = port("DESIGNATE")
  def etcdClientPort: Int = port("ETCD_CLIENT")
  def etcdPeerPort: Int = port("ETCD_PEER")
  def memcachedPort: Int = port("MEMCACHED")
  def rabbitPort: Int = port("RABBIT")
  def dnsPort: Int = port("DNS")
  def mdnsPort: Int = port("MDNS")
  def rndcPort: Int = port("RNDC")

  /** Keystone as the services reach it: the VIP, with the TLS the prod CA signs. */
  def keystoneUrl: String = s"https://$vip:$keystonePort"

  // Messaging and database
  def rabbitUser: String = str("PROD_RABBIT_USER")
  def galeraCluster: String = str("PROD_GALERA_CLUSTER")

  // Ceph
  def cephAdminNode: String = str("PROD_CEPH_ADMIN_NODE")
  def cephMons: List[String] = words(str("PROD_CEPH_MONS"))
  def cephVolumesPool: String = str("PROD_CEPH_VOLUMES_POOL")
  def cephImagesPool: String = str("PROD_CEPH_IMAGES_POOL")
  def cephCinderUser: String = str("PROD_CEPH_CINDER_USER")
  def cephGlanceUser: String = str("PROD_CEPH_GLANCE_USER")
  def rbdSecretUuid: String = str("PROD_RBD_SECRET_UUID")
