// SPDX-License-Identifier: Apache-2.0

import sbt._
import Keys._
import sbtassembly.AssemblyPlugin.autoImport._

ThisBuild / scalaVersion := "3.8.4"

// The gRPC libraries, all at one version and newer than the one the sbt plugin
// brings (1.62.2): from 1.83.0 the BoringSSL in grpc-netty-shaded offers the
// post-quantum hybrid key exchange X25519MLKEM768, which a Go agent built with
// Go 1.24 accepts (TlsGroupsCheck checks the client's offer). The modules must
// move together, so each one is pinned.
val grpcVersion = "1.83.0"
ThisBuild / dependencyOverrides ++= Seq(
  "grpc-api",
  "grpc-context",
  "grpc-core",
  "grpc-netty-shaded",
  "grpc-protobuf",
  "grpc-protobuf-lite",
  "grpc-stub",
  "grpc-util"
).map("io.grpc" % _ % grpcVersion)
ThisBuild / version := IO.read(file("VERSION")).trim
ThisBuild / scalacOptions ++= Seq(
  "-Werror",
  "-Wconf:src=src_managed/.*:silent",
  // Needed by scalafix RemoveUnused / OrganizeImports. With -Werror, any
  // unused import or parameter fails the build: `sbt scalafixAll` clears most.
  "-Wunused:all"
)

// scalafix: Scala 3 writes semanticdb itself, so no semanticdbVersion.
ThisBuild / semanticdbEnabled := true

// wartremover: errors for main code only (tests may use .get/.head). Var,
// Null, Throw, Any and NonUnitStatements are left off: the code has many
// legitimate uses (Java/Netty interop, Cats Effect).
lazy val wartSettings = Seq(
  Compile / compile / wartremoverErrors ++= Seq(
    Wart.AsInstanceOf,
    Wart.IsInstanceOf,
    Wart.Return,
    Wart.OptionPartial,
    Wart.TryPartial,
    Wart.EitherProjectionPartial,
    Wart.IterableOps,
    Wart.ArrayEquals,
    Wart.Enumeration,
    Wart.JavaConversions,
    Wart.StringPlusAny,
    Wart.FinalCaseClass
  ),
  // ScalaPB / fs2-grpc output and the generated BuildInfo
  wartremoverExcluded += (Compile / sourceManaged).value
)

lazy val common = project
  .settings(wartSettings)
  .enablePlugins(Fs2Grpc)
  .settings(
    scalapbCodeGeneratorOptions += CodeGeneratorOption.FlatPackage,
    libraryDependencies ++= Seq(
      "org.typelevel" %% "cats-effect" % "3.7.1",
      "io.grpc" % "grpc-netty-shaded" % grpcVersion
    )
  )

lazy val agent = project
  .settings(wartSettings)
  .dependsOn(common)
  .settings(
    Compile / run / fork := true,
    Compile / mainClass := Some("orphera.agent.Main"),
    assembly / mainClass := Some("orphera.agent.Main"),
    libraryDependencies += "co.fs2" %% "fs2-io" % "3.11.0",
    Compile / sourceGenerators += Def.task {
      val outFile =
        (Compile / sourceManaged).value / "orphera" / "agent" / "BuildInfo.scala"
      val versionString = IO.read(file("VERSION")).trim
      IO.write(
        outFile,
        s"""// SPDX-License-Identifier: Apache-2.0
           |package orphera.agent
           |
           |object BuildInfo:
           |  val version: String = "$versionString"
           |""".stripMargin
      )
      Seq(outFile)
    }
  )

lazy val orchestrator = project
  .settings(wartSettings)
  .dependsOn(common)
  .settings(
    Compile / run / fork := true,
    Compile / run / baseDirectory := (ThisBuild / baseDirectory).value,
    // Which build is this jar? `orphera version` prints it first, so an installed
    // jar older than the checkout is visible. Uses the commit's own date, not the
    // clock, so the file changes only when the commit does; "unknown" outside git.
    Compile / sourceGenerators += Def.task {
      val root = (ThisBuild / baseDirectory).value
      val outFile =
        (Compile / sourceManaged).value / "orphera" / "orchestrator" / "BuildInfo.scala"
      def git(args: String*): String =
        scala.util.Try(
          scala.sys.process
            .Process(Seq("git") ++ args, root)
            .!!(scala.sys.process.ProcessLogger((_: String) => ()))
            .trim
        ).getOrElse("")
      val commitRaw = git("rev-parse", "--short", "HEAD")
      val commit = if (commitRaw.isEmpty) "unknown" else commitRaw
      val commitDate = git("show", "-s", "--format=%cI", "HEAD")
      val dirty = git("status", "--porcelain", "--untracked-files=no").nonEmpty
      val suffix = if (dirty) "+uncommitted changes" else ""
      val versionString = IO.read(root / "VERSION").trim
      val summary =
        s"$versionString (commit $commit$suffix, committed $commitDate)"
      val content =
        s"""// SPDX-License-Identifier: Apache-2.0
           |package orphera.orchestrator
           |
           |object BuildInfo:
           |  val version: String = "$versionString"
           |  val commit: String = "$commit"
           |  val commitDate: String = "$commitDate"
           |  val dirty: Boolean = $dirty
           |  val summary: String = "$summary"
           |""".stripMargin
      if (!outFile.exists || IO.read(outFile) != content) IO.write(outFile, content)
      Seq(outFile)
    },
    libraryDependencies ++= Seq(
      "org.typelevel" %% "cats-effect" % "3.7.1",
      "co.fs2" %% "fs2-io" % "3.11.0",
      "io.circe" %% "circe-yaml" % "0.15.1",
      "io.circe" %% "circe-generic" % "0.14.10",
      "com.github.spullara.mustache.java" % "compiler" % "0.9.14",
      // Reads the inventory and configs from MariaDB (mariadb:// locations, MariaDbSource.scala)
      "org.mariadb.jdbc" % "mariadb-java-client" % "3.5.1",
      // The driver logs through SLF4J; without a backend every run prints "No SLF4J providers were found"
      "org.slf4j" % "slf4j-nop" % "2.0.7"
    )
  )

lazy val scripting = project
  .settings(wartSettings)
  .dependsOn(orchestrator)
  .settings(
    assembly / mainClass := Some("orphera.scripting.Main"),
    libraryDependencies += "org.scala-lang" %% "scala3-compiler" % scalaVersion.value
  )

ThisBuild / assemblyMergeStrategy := {
  case "module-info.class" => MergeStrategy.discard
  case _                   => MergeStrategy.first
}
