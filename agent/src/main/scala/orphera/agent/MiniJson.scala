// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import scala.annotation.tailrec

/** A JSON reader and writer small enough to need no library: the agent talks to
  * one API (Keystone's) and only has to read what it answers and write what it
  * asks. Numbers are kept as their text, since nothing here computes with them.
  */
object MiniJson:

  sealed trait Json:
    /** The field of an object, or None for anything else. */
    def field(key: String): Option[Json] = this match
      case Obj(fields) => fields.get(key)
      case _           => None

    /** The text of a string, or None for anything else. */
    def text: Option[String] = this match
      case Str(value) => Some(value)
      case _          => None

    /** The items of an array; empty for anything else. */
    def items: List[Json] = this match
      case Arr(values) => values
      case _           => Nil

  final case class Str(value: String) extends Json
  final case class Num(digits: String) extends Json
  final case class Bool(value: Boolean) extends Json
  case object Nul extends Json
  final case class Arr(values: List[Json]) extends Json
  final case class Obj(fields: Map[String, Json]) extends Json

  def obj(fields: (String, Json)*): Obj = Obj(fields.toMap)

  /** An object of strings. */
  def strings(fields: (String, String)*): Obj =
    Obj(fields.map((k, v) => k -> (Str(v): Json)).toMap)

  private final class Malformed extends RuntimeException

  /** The value in the text, or None when it is not JSON (or has more after it).
    */
  def parse(text: String): Option[Json] =
    val reader = new Reader(text)
    try
      val value = reader.value()
      reader.skipSpace()
      if reader.atEnd then Some(value) else None
    catch case _: Malformed => None

  private final class Reader(text: String):
    private var pos = 0

    def atEnd: Boolean = pos >= text.length

    def skipSpace(): Unit =
      while pos < text.length && " \t\r\n".indexOf(text.charAt(pos).toInt) >= 0
      do pos += 1

    private def peek: Char =
      if atEnd then throw new Malformed else text.charAt(pos)

    private def expect(c: Char): Unit =
      if peek != c then throw new Malformed
      pos += 1

    private def literal(word: String, result: Json): Json =
      if text.startsWith(word, pos) then
        pos += word.length
        result
      else throw new Malformed

    def value(): Json =
      skipSpace()
      peek match
        case '{'                        => objectValue()
        case '['                        => arrayValue()
        case '"'                        => Str(string())
        case 't'                        => literal("true", Bool(true))
        case 'f'                        => literal("false", Bool(false))
        case 'n'                        => literal("null", Nul)
        case c if c == '-' || c.isDigit => number()
        case _                          => throw new Malformed

    private def number(): Json =
      val start = pos
      while pos < text.length && "+-.eE0123456789".indexOf(
          text.charAt(pos).toInt
        ) >= 0
      do pos += 1
      Num(text.substring(start, pos))

    private def objectValue(): Json =
      expect('{')
      skipSpace()
      if peek == '}' then
        pos += 1
        Obj(Map.empty)
      else
        @tailrec def members(acc: Map[String, Json]): Map[String, Json] =
          skipSpace()
          val key = string()
          skipSpace()
          expect(':')
          val next = acc + (key -> value())
          skipSpace()
          peek match
            case ',' =>
              pos += 1
              members(next)
            case '}' =>
              pos += 1
              next
            case _ => throw new Malformed
        Obj(members(Map.empty))

    private def arrayValue(): Json =
      expect('[')
      skipSpace()
      if peek == ']' then
        pos += 1
        Arr(Nil)
      else
        @tailrec def elements(acc: List[Json]): List[Json] =
          val next = value() :: acc
          skipSpace()
          peek match
            case ',' =>
              pos += 1
              elements(next)
            case ']' =>
              pos += 1
              next.reverse
            case _ => throw new Malformed
        Arr(elements(Nil))

    private def string(): String =
      expect('"')
      val out = new StringBuilder
      @tailrec def loop(): Unit =
        val c = peek
        pos += 1
        if c != '"' then
          if c == '\\' then
            val e = peek
            pos += 1
            e match
              case '"'  => out.append('"')
              case '\\' => out.append('\\')
              case '/'  => out.append('/')
              case 'b'  => out.append('\b')
              case 'f'  => out.append('\f')
              case 'n'  => out.append('\n')
              case 'r'  => out.append('\r')
              case 't'  => out.append('\t')
              case 'u'  =>
                if pos + 4 > text.length then throw new Malformed
                val hex = text.substring(pos, pos + 4)
                val code =
                  try Integer.parseInt(hex, 16)
                  catch case _: NumberFormatException => throw new Malformed
                pos += 4
                out.append(code.toChar)
              case _ => throw new Malformed
          else out.append(c)
          loop()
      loop()
      out.toString

  /** The text of a JSON string literal for `s`. */
  def quote(s: String): String =
    val out = new StringBuilder("\"")
    s.foreach {
      case '"'          => out.append("\\\"")
      case '\\'         => out.append("\\\\")
      case '\n'         => out.append("\\n")
      case '\r'         => out.append("\\r")
      case '\t'         => out.append("\\t")
      case c if c < ' ' =>
        out.append("\\u").append("%04x".format(c.toInt))
      case c => out.append(c)
    }
    out.append('"').toString

  def render(json: Json): String = json match
    case Str(v)  => quote(v)
    case Num(d)  => d
    case Bool(b) => b.toString
    case Nul     => "null"
    case Arr(vs) => vs.map(render).mkString("[", ",", "]")
    case Obj(fs) =>
      fs.map((k, v) => s"${quote(k)}:${render(v)}").mkString("{", ",", "}")
