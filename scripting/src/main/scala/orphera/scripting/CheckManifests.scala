// SPDX-License-Identifier: Apache-2.0

package orphera.scripting

import java.io.{
  BufferedReader,
  ByteArrayOutputStream,
  OutputStreamWriter,
  PrintWriter,
  StringReader
}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{Executors, ThreadFactory, TimeUnit}

import dotty.tools.dotc.Driver
import dotty.tools.dotc.reporting.ConsoleReporter

/** Compiles many manifests in one JVM, for `utils/check-manifests.sh`.
  *
  * Each manifest still gets a compiler run of its own (a new `Driver`, with the
  * orchestrator jar as the classpath and its own output directory), as
  * `orphera apply` compiles it, so a name two manifests share cannot hide an
  * error. What is shared is the JVM: started once, with the compiler's classes
  * loaded and compiled by the JIT once, instead of once per manifest. Several
  * runs go at once on threads of their own.
  *
  * For a manifest `<dir>/<name>.scala` it writes `<out>/<name>.log` (the
  * compiler's output, or the exception if the compiler failed) and, when it
  * compiled, `<out>/<name>.ok`; the classes go to `<out>/<name>/`. When every
  * manifest has been tried it writes `<out>/.done`, so the script can tell a
  * finished run from one that never started (a scripting jar older than the
  * script, which does not have this class).
  *
  * Arguments: the orchestrator jar, the output directory, the number of
  * compiles at once, then the manifests.
  *
  * Exit 0 when all were tried (whether or not they compiled: the files say
  * which), 2 for wrong arguments.
  */
object CheckManifests:

  // The compiler recurses deeply on large expressions; a pool thread's default
  // stack is smaller than the main thread's, so each gets this much.
  private val stackBytes: Long = 64L * 1024 * 1024

  def main(args: Array[String]): Unit =
    args.toList match
      case orch :: out :: jobs :: files if files.nonEmpty =>
        jobs.toIntOption.filter(_ > 0) match
          case Some(n) =>
            run(orch, Paths.get(out), n, files)
            sys.exit(0)
          case None => usage()
      case _ => usage()

  private def usage(): Unit =
    val args = "<orchestrator.jar> <out-dir> <jobs> <manifest.scala>..."
    System.err.println(s"Usage: orphera.scripting.CheckManifests $args")
    sys.exit(2)

  private def run(orch: String, out: Path, jobs: Int, files: List[String]) =
    val counter = new AtomicInteger(0)
    val factory: ThreadFactory = r =>
      val name = s"check-manifests-${counter.incrementAndGet()}"
      val t = new Thread(null, r, name, stackBytes)
      t.setDaemon(true)
      t
    val pool = Executors.newFixedThreadPool(jobs, factory)
    files.foreach(f => pool.execute(() => compileOne(orch, out, f)))
    pool.shutdown()
    pool.awaitTermination(Long.MaxValue, TimeUnit.NANOSECONDS)
    Files.write(out.resolve(".done"), Array.emptyByteArray)
    ()

  private def compileOne(orch: String, out: Path, file: String): Unit =
    val name = Paths.get(file).getFileName.toString.stripSuffix(".scala")
    val classes = out.resolve(name)
    val buffer = new ByteArrayOutputStream
    val log = new PrintWriter(new OutputStreamWriter(buffer, UTF_8))
    // Anything the compiler throws, even an OutOfMemoryError, is this
    // manifest's failure and goes into its log: the other manifests go on.
    val ok =
      try
        Files.createDirectories(classes)
        val input = new BufferedReader(new StringReader(""))
        val reporter = new ConsoleReporter(input, log, log)
        val args = Array("-classpath", orch, "-d", classes.toString, file)
        val result = new Driver().process(args, reporter)
        !result.hasErrors
      catch
        case e: Throwable =>
          e.printStackTrace(log)
          false
    log.flush()
    Files.write(out.resolve(s"$name.log"), buffer.toByteArray)
    if ok then Files.write(out.resolve(s"$name.ok"), Array.emptyByteArray)
