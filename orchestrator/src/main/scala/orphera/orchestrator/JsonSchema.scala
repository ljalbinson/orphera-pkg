// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.net.InetAddress
import java.util.regex.Pattern

import io.circe.Json
import io.circe.yaml.parser

import scala.util.Try

/** One thing a document has that its schema does not allow. `path` says where
  * in the document (the keys and list positions from the top).
  */
final case class SchemaViolation(path: List[String], message: String)

/** A checker for JSON documents against a JSON Schema (draft 2020-12), for the
  * keywords the schemas in `schemas/` use. It is not a general implementation:
  * `JsonSchema.load` refuses a schema that uses a keyword, a format or a `$ref`
  * it does not know, so a document is never passed because a rule was silently
  * left out.
  *
  * Supported: `$schema`, `$id`, `$comment`, `title`, `description`, `default`,
  * `examples` and `deprecated` (ignored), `$defs`, `$ref` (to a place in the
  * same file, such as `#/$defs/name`), `type`, `properties`,
  * `patternProperties`, `additionalProperties`, `propertyNames`, `required`,
  * `items`, `anyOf`, `allOf`, `oneOf`, `not`, `if`/`then`/`else`,
  * `dependentSchemas`, `dependentRequired`, `const`, `enum`, `pattern`
  * (unanchored, as the standard says), `format` (`hostname`, `ipv4`, `ipv6`),
  * `minimum`, `maximum`, `exclusiveMinimum`, `exclusiveMaximum`, `minLength`,
  * `maxLength`, `minItems`, `maxItems`, `minProperties`, `maxProperties` and
  * `uniqueItems`. A keyword next to `$ref` is applied too.
  */
final class JsonSchema private (root: Json):

  /** Every violation of the schema in `doc`, ordered by where it is. */
  def validate(doc: Json): List[SchemaViolation] =
    JsonSchema.visit(root, root, doc, Nil, 0).sortBy(_.path.mkString("/"))

object JsonSchema:

  private val annotations =
    Set(
      "$schema",
      "$id",
      "$comment",
      "title",
      "description",
      "default",
      "examples",
      "deprecated"
    )
  private val schemaKeywords =
    Set(
      "additionalProperties",
      "propertyNames",
      "items",
      "if",
      "then",
      "else",
      "not"
    )
  private val schemaListKeywords = Set("allOf", "anyOf", "oneOf")
  private val schemaMapKeywords =
    Set("properties", "patternProperties", "$defs", "dependentSchemas")
  private val numberKeywords =
    Set(
      "minimum",
      "maximum",
      "exclusiveMinimum",
      "exclusiveMaximum",
      "minLength",
      "maxLength",
      "minItems",
      "maxItems",
      "minProperties",
      "maxProperties"
    )
  private val typeNames =
    Set("string", "number", "integer", "boolean", "null", "object", "array")

  /** The formats that are checked. */
  val Formats: Set[String] = Set("hostname", "ipv4", "ipv6")

  /** Parses JSON text (with the YAML parser the project already has, as JSON is
    * YAML).
    */
  def parse(text: String): Either[String, Json] =
    parser.parse(text).left.map(_.getMessage)

  /** A schema ready to use, or what is wrong with it: a keyword, format or
    * `$ref` that is not supported, a pattern that does not compile.
    */
  def load(root: Json): Either[String, JsonSchema] =
    check(root, root, "#") match
      case Nil      => Right(new JsonSchema(root))
      case problems => Left(problems.mkString("; "))

  // ---- checking a schema itself ----

  private def check(root: Json, schema: Json, where: String): List[String] =
    if schema.isBoolean then Nil
    else
      schema.asObject match
        case None =>
          List(s"$where: a schema must be an object, true or false")
        case Some(obj) =>
          obj.toList.flatMap((key, value) =>
            checkKeyword(root, key, value, s"$where/$key")
          )

  private def checkKeyword(
      root: Json,
      key: String,
      value: Json,
      where: String
  ): List[String] =
    if annotations.contains(key) then Nil
    else if schemaKeywords.contains(key) then check(root, value, where)
    else if schemaListKeywords.contains(key) then
      value.asArray match
        case Some(items) =>
          items.toList.zipWithIndex.flatMap((s, i) =>
            check(root, s, s"$where/$i")
          )
        case None => List(s"$where: must be a list of schemas")
    else if schemaMapKeywords.contains(key) then
      value.asObject match
        case Some(map) =>
          map.toList.flatMap((name, s) =>
            check(root, s, s"$where/$name") ++
              (if key == "patternProperties" then regexProblem(name, where)
               else Nil)
          )
        case None => List(s"$where: must be an object of schemas")
    else if numberKeywords.contains(key) then
      if value.isNumber then Nil else List(s"$where: must be a number")
    else
      key match
        case "$ref" =>
          value.asString match
            case Some(ref) =>
              if resolve(root, ref).isDefined then Nil
              else List(s"$where: cannot find $ref in this file")
            case None => List(s"$where: must be a string")
        case "type" =>
          val names =
            value.asString.toList ++
              value.asArray.toList.flatMap(_.toList.flatMap(_.asString))
          if names.nonEmpty && names.forall(typeNames.contains) then Nil
          else List(s"$where: not a type or list of types")
        case "required" =>
          if value.asArray.exists(_.forall(_.isString)) then Nil
          else List(s"$where: must be a list of names")
        case "dependentRequired" =>
          val ok = value.asObject.exists(
            _.values.forall(v => v.asArray.exists(_.forall(_.isString)))
          )
          if ok then Nil else List(s"$where: must map names to lists of names")
        case "enum" =>
          if value.isArray then Nil else List(s"$where: must be a list")
        case "const"   => Nil
        case "pattern" =>
          value.asString match
            case Some(p) => regexProblem(p, where)
            case None    => List(s"$where: must be a string")
        case "format" =>
          if value.asString.exists(Formats.contains) then Nil
          else
            List(
              s"$where: format not supported here (only ${Formats.toList.sorted.mkString(", ")})"
            )
        case "uniqueItems" =>
          if value.isBoolean then Nil
          else List(s"$where: must be true or false")
        case other =>
          List(s"$where: the keyword '$other' is not supported")

  private def regexProblem(pattern: String, where: String): List[String] =
    if Try(Pattern.compile(pattern)).isSuccess then Nil
    else List(s"$where: '$pattern' is not a regular expression")

  /** The part of `root` a local reference such as `#/$defs/name` points to. */
  private def resolve(root: Json, ref: String): Option[Json] =
    if ref == "#" then Some(root)
    else if ref.startsWith("#/") then
      ref
        .drop(2)
        .split("/", -1)
        .toList
        .map(_.replace("~1", "/").replace("~0", "~"))
        .foldLeft(Option(root))((current, segment) =>
          current.flatMap(j =>
            j.asObject
              .flatMap(_(segment))
              .orElse(
                j.asArray.flatMap(a => segment.toIntOption.flatMap(a.lift))
              )
          )
        )
    else None

  // ---- checking a document ----

  /** A value as the messages show it: strings in single quotes. */
  private def show(j: Json): String =
    j.asString match
      case Some(s) => s"'$s'"
      case None    => j.noSpaces

  private def isType(doc: Json, name: String): Boolean =
    name match
      case "string"  => doc.isString
      case "number"  => doc.isNumber
      case "integer" => doc.asNumber.exists(_.toBigDecimal.exists(_.isWhole))
      case "boolean" => doc.isBoolean
      case "null"    => doc.isNull
      case "object"  => doc.isObject
      case "array"   => doc.isArray
      case _         => false

  private def matches(pattern: String, s: String): Boolean =
    Try(Pattern.compile(pattern)).toOption.exists(_.matcher(s).find())

  private def number(j: Json): Option[BigDecimal] =
    j.asNumber.flatMap(_.toBigDecimal)

  private def visit(
      root: Json,
      schema: Json,
      doc: Json,
      path: List[String],
      depth: Int
  ): List[SchemaViolation] =
    if depth > 64 then
      List(SchemaViolation(path, "the schema refers to itself without end"))
    else
      schema.asBoolean match
        case Some(true)  => Nil
        case Some(false) =>
          List(SchemaViolation(path, s"${show(doc)} is not allowed here"))
        case None =>
          schema.asObject match
            case None      => Nil
            case Some(obj) =>
              obj.toList.flatMap((key, value) =>
                keyword(root, obj, key, value, doc, path, depth)
              )

  private def valid(
      root: Json,
      schema: Json,
      doc: Json,
      path: List[String],
      depth: Int
  ): Boolean =
    visit(root, schema, doc, path, depth + 1).isEmpty

  private def keyword(
      root: Json,
      siblings: io.circe.JsonObject,
      key: String,
      value: Json,
      doc: Json,
      path: List[String],
      depth: Int
  ): List[SchemaViolation] =
    def bad(message: String): List[SchemaViolation] =
      List(SchemaViolation(path, message))

    def sub(schema: Json, d: Json, at: List[String]): List[SchemaViolation] =
      visit(root, schema, d, at, depth + 1)

    key match
      case "$ref" =>
        value.asString.flatMap(resolve(root, _)) match
          case Some(target) => sub(target, doc, path)
          case None         => Nil

      case "type" =>
        val names =
          value.asString.toList ++
            value.asArray.toList.flatMap(_.toList.flatMap(_.asString))
        if names.exists(isType(doc, _)) then Nil
        else
          bad(
            s"${show(doc)} is not of type ${names.map(n => s"'$n'").mkString(", ")}"
          )

      case "properties" =>
        (doc.asObject, value.asObject) match
          case (Some(d), Some(props)) =>
            props.toList.flatMap((name, s) =>
              d(name).toList.flatMap(v => sub(s, v, path :+ name))
            )
          case _ => Nil

      case "required" =>
        doc.asObject match
          case Some(d) =>
            value.asArray.toList
              .flatMap(_.toList.flatMap(_.asString))
              .filterNot(d.contains)
              .flatMap(name => bad(s"'$name' is a required property"))
          case None => Nil

      case "patternProperties" =>
        (doc.asObject, value.asObject) match
          case (Some(d), Some(props)) =>
            props.toList.flatMap((pattern, s) =>
              d.toList.flatMap((name, v) =>
                if matches(pattern, name) then sub(s, v, path :+ name)
                else Nil
              )
            )
          case _ => Nil

      case "additionalProperties" =>
        doc.asObject match
          case None    => Nil
          case Some(d) =>
            val declared =
              siblings("properties").flatMap(_.asObject).toList.flatMap(_.keys)
            val patterns =
              siblings("patternProperties")
                .flatMap(_.asObject)
                .toList
                .flatMap(_.keys)
            val extra = d.toList.filterNot((name, _) =>
              declared.contains(name) || patterns.exists(matches(_, name))
            )
            if extra.isEmpty then Nil
            else if value.asBoolean.contains(false) then
              val names = extra.map((name, _) => s"'$name'").mkString(", ")
              bad(
                if extra.sizeIs == 1 then
                  s"Additional properties are not allowed ($names was unexpected)"
                else
                  s"Additional properties are not allowed ($names were unexpected)"
              )
            else extra.flatMap((name, v) => sub(value, v, path :+ name))

      case "propertyNames" =>
        doc.asObject match
          case Some(d) =>
            d.keys.toList.flatMap(name =>
              sub(value, Json.fromString(name), path)
            )
          case None => Nil

      case "items" =>
        doc.asArray match
          case Some(items) =>
            items.toList.zipWithIndex.flatMap((v, i) =>
              sub(value, v, path :+ i.toString)
            )
          case None => Nil

      case "anyOf" =>
        val alternatives = value.asArray.toList.flatMap(_.toList)
        val results = alternatives.map(s => sub(s, doc, path))
        if results.exists(_.isEmpty) then Nil
        else
          val why =
            results.flatten.map(_.message).distinct.sorted.mkString("; ")
          bad(
            s"${show(doc)} is not valid under any of the given schemas ($why)"
          )

      case "allOf" =>
        value.asArray.toList.flatMap(_.toList.flatMap(s => sub(s, doc, path)))

      case "oneOf" =>
        val alternatives = value.asArray.toList.flatMap(_.toList)
        val count = alternatives.count(s => valid(root, s, doc, path, depth))
        if count == 1 then Nil
        else if count == 0 then
          bad(s"${show(doc)} is not valid under any of the given schemas")
        else
          bad(s"${show(doc)} is valid under more than one of the given schemas")

      case "not" =>
        if valid(root, value, doc, path, depth) then
          bad(s"${show(doc)} should not be valid under the given schema")
        else Nil

      case "if" =>
        if valid(root, value, doc, path, depth) then
          siblings("then").toList.flatMap(sub(_, doc, path))
        else siblings("else").toList.flatMap(sub(_, doc, path))

      case "dependentSchemas" =>
        (doc.asObject, value.asObject) match
          case (Some(d), Some(deps)) =>
            deps.toList.flatMap((name, s) =>
              if d.contains(name) then sub(s, doc, path) else Nil
            )
          case _ => Nil

      case "dependentRequired" =>
        (doc.asObject, value.asObject) match
          case (Some(d), Some(deps)) =>
            deps.toList.flatMap((name, needed) =>
              if d.contains(name) then
                needed.asArray.toList
                  .flatMap(_.toList.flatMap(_.asString))
                  .filterNot(d.contains)
                  .flatMap(n => bad(s"'$n' is a dependency of '$name'"))
              else Nil
            )
          case _ => Nil

      case "const" =>
        if doc == value then Nil else bad(s"${show(value)} was expected")

      case "enum" =>
        val options = value.asArray.toList.flatMap(_.toList)
        if options.contains(doc) then Nil
        else
          bad(
            s"${show(doc)} is not one of [${options.map(show).mkString(", ")}]"
          )

      case "pattern" =>
        (doc.asString, value.asString) match
          case (Some(s), Some(p)) if !matches(p, s) =>
            bad(s"'$s' does not match '$p'")
          case _ => Nil

      case "format" =>
        (doc.asString, value.asString) match
          case (Some(s), Some(f)) if !formatOk(f, s) =>
            bad(s"'$s' is not a '$f'")
          case _ => Nil

      case "minimum" =>
        bound(doc, value)((d, b) => d < b, "is less than the minimum of", bad)
      case "maximum" =>
        bound(doc, value)(
          (d, b) => d > b,
          "is greater than the maximum of",
          bad
        )
      case "exclusiveMinimum" =>
        bound(doc, value)(
          (d, b) => d <= b,
          "is less than or equal to the minimum of",
          bad
        )
      case "exclusiveMaximum" =>
        bound(doc, value)(
          (d, b) => d >= b,
          "is greater than or equal to the maximum of",
          bad
        )

      case "minLength" =>
        size(value).flatMap(n =>
          doc.asString.filter(s => s.codePointCount(0, s.length) < n)
        ) match
          case Some(_) => bad(s"${show(doc)} is too short")
          case None    => Nil
      case "maxLength" =>
        size(value).flatMap(n =>
          doc.asString.filter(s => s.codePointCount(0, s.length) > n)
        ) match
          case Some(_) => bad(s"${show(doc)} is too long")
          case None    => Nil
      case "minItems" =>
        if size(value).exists(n => doc.asArray.exists(_.size < n)) then
          bad(s"${show(doc)} is too short")
        else Nil
      case "maxItems" =>
        if size(value).exists(n => doc.asArray.exists(_.size > n)) then
          bad(s"${show(doc)} is too long")
        else Nil
      case "minProperties" =>
        if size(value).exists(n => doc.asObject.exists(_.size < n)) then
          bad(s"${show(doc)} does not have enough properties")
        else Nil
      case "maxProperties" =>
        if size(value).exists(n => doc.asObject.exists(_.size > n)) then
          bad(s"${show(doc)} has too many properties")
        else Nil

      case "uniqueItems" =>
        if value.asBoolean.contains(true) &&
          doc.asArray.exists(a => a.distinct.size != a.size)
        then bad(s"${show(doc)} has non-unique elements")
        else Nil

      // $defs, then, else and the annotations: nothing to check by themselves
      case _ => Nil

  private def size(limit: Json): Option[Int] =
    number(limit).flatMap(_.toBigIntExact).filter(_.isValidInt).map(_.toInt)

  private def bound(doc: Json, limit: Json)(
      outside: (BigDecimal, BigDecimal) => Boolean,
      what: String,
      bad: String => List[SchemaViolation]
  ): List[SchemaViolation] =
    (number(doc), number(limit)) match
      case (Some(d), Some(b)) if outside(d, b) =>
        bad(s"${doc.noSpaces} $what ${limit.noSpaces}")
      case _ => Nil

  // ---- formats ----

  private val Octet = "(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])"
  private val Ipv4 = Pattern.compile(s"$Octet(\\.$Octet){3}")
  private val HostLabel =
    Pattern.compile("[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?")

  private def formatOk(format: String, s: String): Boolean =
    format match
      case "ipv4"     => isIpv4(s)
      case "ipv6"     => isIpv6(s)
      case "hostname" => isHostname(s)
      case _          => true

  /** Four decimal numbers 0-255 with dots, no leading zeros. */
  def isIpv4(s: String): Boolean = Ipv4.matcher(s).matches()

  /** An IPv6 address as text: hex digits and colons (and a dotted IPv4 tail),
    * no brackets or zone. The check of the form is the JDK's; a string with a
    * colon is never looked up in the DNS.
    */
  def isIpv6(s: String): Boolean =
    s.contains(':') &&
      s.forall(c => "0123456789abcdefABCDEF:.".indexOf(c.toInt) >= 0) &&
      Try(InetAddress.getByName(s)).isSuccess

  /** Dot-separated labels of letters, digits and hyphens, none starting or
    * ending with a hyphen, each up to 63 characters, 253 in all; a final dot is
    * allowed.
    */
  def isHostname(s: String): Boolean =
    val name = if s.endsWith(".") then s.dropRight(1) else s
    name.nonEmpty && name.length <= 253 &&
    name.split("\\.", -1).forall(label => HostLabel.matcher(label).matches())
