// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

/** A site file: the names, addresses, ports and devices of one installation,
  * kept in one plain `KEY=VALUE` file so that the manifests and the scripts
  * that need them cannot disagree. This class knows the format and nothing
  * about what the keys mean; a manifest (or a script, which sources the same
  * file) asks for the keys it needs by name.
  *
  * Format: `KEY=VALUE` lines (keys in capitals, digits and `_`); `#` comments
  * and blank lines are ignored; a value may be in double quotes; a value has no
  * `$` or backtick, since a shell reads the same file. A list is a
  * space-separated value, and a list of nodes is `name=address` words.
  *
  * A missing file or key, or a value of the wrong kind, stops the run at the
  * place it is asked for, with a message that names the file and the key.
  */
final class SiteFile private (
    val location: String,
    values: Map[String, String]
):

  private def fail(message: String): Nothing =
    throw new IllegalStateException(s"site file $location: $message")

  /** The value of `key`, if the file has it. */
  def get(key: String): Option[String] = values.get(key)

  /** The value of `key`; the run stops if it is not there. */
  def str(key: String): String =
    values.getOrElse(key, fail(s"$key is not set"))

  /** The value of `key` as a whole number from `min` to `max`. */
  def int(key: String, min: Int, max: Int): Int =
    str(key).toIntOption
      .filter(n => n >= min && n <= max)
      .getOrElse(fail(s"$key is not a number from $min to $max: ${str(key)}"))

  /** The words of the list value of `key`. */
  def words(key: String): List[String] = SiteFile.words(str(key))

  /** The `name=address` words of `key`, in order. */
  def nodes(key: String): List[(String, String)] =
    SiteFile.nodeList(key, str(key)).fold(e => fail(e), identity)

object SiteFile:

  /** The file called `name` in the config directory (`-c`, ORPHERA_CONFIG_DIR),
    * or the location the environment variable `envVar` holds when it is set.
    */
  def load(name: String, envVar: String = ""): SiteFile =
    val location = sys.env
      .get(envVar)
      .map(_.trim)
      .filter(_.nonEmpty)
      .getOrElse(s"${Locations.configDir.stripSuffix("/")}/$name")
    Sources
      .read(location)
      .flatMap(fromText(location, _))
      .fold(
        err => throw new IllegalStateException(s"site file $location: $err"),
        identity
      )

  /** A site file from its text. */
  def fromText(location: String, text: String): Either[String, SiteFile] =
    parse(text).map(new SiteFile(location, _))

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
                else if m.contains(key) then
                  Left(s"line $n: $key is given twice")
                else Right(m + (key -> value.trim))
              case _ =>
                Left(s"line $n is not KEY=VALUE: $line")
          }
      }

  /** The words of a list value. */
  def words(value: String): List[String] =
    value.split("\\s+").toList.filter(_.nonEmpty)

  /** The `name=address` words of a nodes value, in order. */
  def nodeList(
      key: String,
      value: String
  ): Either[String, List[(String, String)]] =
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
