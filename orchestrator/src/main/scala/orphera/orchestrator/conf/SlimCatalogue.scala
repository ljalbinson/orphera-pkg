// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator.conf

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

import io.circe.yaml.parser
import io.circe.{Json, JsonObject, Printer}

import scala.util.Try

/** `orphera slim-catalogue <dump.json> <out.json>`: shrinks an
  * `oslo-config-generator --format json` dump (manifests/dump_oslo_options.sh)
  * to what the catalogue loader (`OsloJson`) reads: for each option its name,
  * type, default, choices, min/max, required, secret and old names. The help
  * text, which is most of the file, is dropped (11 MB down to 1.3 MB for six
  * projects). The result is what is kept in `catalogues/`: two-space indent,
  * keys sorted. It reads and writes files here and contacts no node.
  */
object SlimCatalogue:

  val Usage: String = "Usage: orphera slim-catalogue <dump.json> <out.json>"

  /** The keys of an option the loader reads. */
  private val keep: Set[String] =
    Set(
      "name",
      "dest",
      "type",
      "default",
      "choices",
      "min",
      "max",
      "required",
      "secret",
      "deprecated_opts",
      "deprecated_for_removal"
    )

  /** The slim document and the number of options and sections in it, or why the
    * dump is not an oslo-config-generator dump.
    */
  def slim(doc: Json): Either[String, (Json, Int, Int)] =
    doc.hcursor
      .downField("options")
      .as[JsonObject]
      .left
      .map(_ =>
        "no \"options\" object: is this oslo-config-generator --format json output?"
      )
      .map { sections =>
        val slimmed = sections.toList.map { (section, body) =>
          val opts =
            body.hcursor
              .downField("opts")
              .as[List[JsonObject]]
              .getOrElse(Nil)
              .map(o => Json.fromJsonObject(o.filterKeys(keep.contains)))
          section -> Json.obj("opts" -> Json.arr(opts*))
        }
        val count = slimmed.map((_, body) =>
          body.hcursor.downField("opts").as[List[Json]].map(_.size).getOrElse(0)
        )
        val deprecated =
          doc.hcursor
            .downField("deprecated_options")
            .focus
            .getOrElse(Json.obj())
        (
          Json.obj(
            "deprecated_options" -> deprecated,
            "options" -> Json.fromFields(slimmed)
          ),
          count.sum,
          slimmed.size
        )
      }

  def run(args: List[String]): Int =
    args match
      case List(in, out) =>
        val result =
          for
            text <- Try(Files.readString(Paths.get(in), UTF_8)).toEither.left
              .map(e => s"cannot read $in: ${e.getMessage}")
            doc <- parser.parse(text).left.map(e => s"$in: ${e.getMessage}")
            slimmed <- slim(doc).left.map(e => s"$in: $e")
            written <- Try(
              Files.writeString(
                Paths.get(out),
                Printer.spaces2SortKeys.print(slimmed._1) + "\n",
                UTF_8
              )
            ).toEither.left.map(e => s"cannot write $out: ${e.getMessage}")
          yield (slimmed._2, slimmed._3, written)
        result match
          case Right((options, sections, _)) =>
            println(s"$out: $options options in $sections sections")
            0
          case Left(why) =>
            System.err.println(s"Error: $why")
            1
      case _ =>
        System.err.println(Usage)
        2
