// SPDX-License-Identifier: Apache-2.0

package orphera.listvms

import java.util.regex.Pattern

import scala.annotation.tailrec

import orphera.nativeutils.{ErrMode, Fmt, NodesArg, Out, Proc, Selection, Sources}

/** utils/list-vms.sh in Scala, for Scala Native: every VM on each hypervisor
  * with its state, vCPUs, memory and autostart, and a total of the running
  * ones per hypervisor. The same arguments (--nodes with hypervisor names; none means the
  * inventory group `hypervisors`, else HYPERVISORS, else gs1 gs2 gs3 st0;
  * --hypervisor is the same), output and exit code (1 if a hypervisor did not
  * answer). --node-groups and --exclude-nodes pick VMs, as for start-vm: only
  * those are shown, under the hypervisors that have them, and a VM that no
  * hypervisor that answered has is named at the end (exit code 1).
  */
object Main:

  def main(args: Array[String]): Unit =
    sys.exit(run(args.toList, Sources.load(rootIsCheckout = false)))

  private val NodeLine = Pattern.compile("^\\[([^\\]]+)\\] ")
  private val AwkNumber =
    Pattern.compile("^[ \t\n\r\f\\x0B]*[-+]?([0-9]+\\.?[0-9]*|\\.[0-9]+)([eE][-+]?[0-9]+)?")

  /** A string as awk reads it as a number: its numeric prefix, else 0. */
  private def awkNum(s: String): Double =
    val m = AwkNumber.matcher(s)
    if m.find() then m.group().trim.toDoubleOption.getOrElse(0.0) else 0.0

  /** awk's trim here: leading blanks, trailing blanks and carriage returns. */
  private def trim(s: String): String = s.replaceFirst("^[ \t]+", "").replaceFirst("[ \t\r]+$", "")

  /** awk `split(s, f, "|")`, 1-based: f(i) is "" past the end. */
  private final class Fields(s: String):
    private val parts = s.split("\\|", -1).toVector
    def apply(i: Int): String = parts.lift(i - 1).getOrElse("")

  private final case class Hv(
      rows: Vector[String] = Vector.empty,
      vms: Vector[String] = Vector.empty,
      running: Int = 0,
      cpu: Double = 0,
      mem: Double = 0
  )

  /** The hypervisors given with --nodes or --hypervisor and the VM selection of --node-groups and --exclude-nodes;
    * a bare argument is refused.
    */
  @tailrec
  private def parse(
      args: List[String],
      acc: Vector[String],
      sel: Selection,
      src: Sources
  ): (Vector[String], Selection) =
    args match
      case Nil => (acc, sel)
      case "--nodes" :: rest =>
        parse(rest.drop(1), acc ++ NodesArg.parse(rest.headOption), sel, src)
      case "--hypervisor" :: rest =>
        rest.headOption.filter(v => v.nonEmpty && !v.startsWith("-")) match
          case Some(v) => parse(rest.drop(1), acc ++ NodesArg.parse(Some(v)), sel, src)
          case None =>
            Out.err("--hypervisor needs a hypervisor name (or a comma-separated list)")
            sys.exit(2)
      case (opt @ ("--node-groups" | "--exclude-nodes")) :: rest =>
        sel.withOption(opt, rest.headOption) match
          case Some(s2) => parse(rest.drop(1), acc, s2, src)
          case None     => sys.exit(2)
      case ("-h" | "--help") :: _ =>
        src.usage("list-vms.sh", "Usage: list-vms [--nodes H1,H2]")
        sys.exit(0)
      case opt :: _ if opt.startsWith("-") =>
        Out.err(s"unknown option $opt")
        sys.exit(2)
      case n :: _ => NodesArg.unexpected(n)

  def run(args: List[String], src: Sources): Int =
    val (listed, sel) = parse(args, Vector.empty, Selection(), src)
    val wantedVms: Vector[String] =
      if !sel.wanted then Vector.empty
      else if sel.groups.isEmpty then
        Out.err("--exclude-nodes takes VMs out of --node-groups: give --node-groups as well")
        sys.exit(2)
      else sel.expand(src)
    val filter = sel.wanted
    val wantedSet = wantedVms.toSet
    val hvs = if listed.nonEmpty then listed.mkString(" ") else src.hypervisorList
    val nodes = hvs.replaceAll(" +", ",")
    val (_, raw) = Proc.capture(
      List("orphera", "run", "--nodes", nodes, "--quiet", "--", "sh", "-c", Scripts.remote),
      src.env,
      src.root,
      ErrMode.Merge
    )

    // What awk collects from the output: which hypervisors answered, and their VMs in virsh's order.
    val (up, byHv) = raw
      .split("\n", -1)
      .foldLeft((Set.empty[String], Map.empty[String, Hv])) { case ((seen, acc), line) =>
        val m = NodeLine.matcher(line)
        if !m.find() then (seen, acc)
        else
          val node = m.group(1)
          val rest = line.substring(m.end())
          if rest.startsWith("HV|up") then (seen + node, acc)
          else if rest.startsWith("VM|") && filter && !wantedSet.contains((new Fields(rest))(2)) then (seen, acc)
          else if rest.startsWith("VM|") then
            val f = new Fields(rest)
            val state = trim(f(3))
            val auto = trim(f(6)) match
              case "enable"  => "yes"
              case "disable" => "no"
              case _         => "?"
            val row = s"  ${Fmt.left(f(2), 22)} ${Fmt.left(state, 12)} ${Fmt.right(f(4), 5)} " +
              s"${Fmt.right(s"${f(5)} MiB", 9)}  $auto"
            val h = acc.getOrElse(node, Hv())
            val h2 =
              if state == "running" then
                h.copy(rows = h.rows :+ row, vms = h.vms :+ f(2), running = h.running + 1,
                  cpu = h.cpu + awkNum(f(4)), mem = h.mem + awkNum(f(5)))
              else h.copy(rows = h.rows :+ row, vms = h.vms :+ f(2))
            (seen, acc + (node -> h2))
          else (seen, acc)
      }

    val order = hvs.trim.split("[ \t\n]+").toVector.filter(_.nonEmpty)
    val shown = order.foldLeft(0) { (bad, h) =>
      if !up.contains(h) then
        Out.out(s"$h: no answer (agent down or host unreachable)")
        Out.out("")
        1
      else if filter && byHv.getOrElse(h, Hv()).rows.isEmpty then bad
      else
        val x = byHv.getOrElse(h, Hv())
        Out.out(
          s"$h  (${x.rows.size} VMs, ${x.running} running: ${x.cpu.toLong} vCPU, ${x.mem.toLong} MiB)"
        )
        Out.out(s"  ${Fmt.left("VM", 22)} ${Fmt.left("STATE", 12)} ${Fmt.right("VCPU", 5)} " +
          s"${Fmt.right("MEMORY", 13)}  AUTOSTART")
        // names are sorted by virsh already; keep its order
        x.rows.foreach(Out.out)
        Out.out("")
        bad
    }
    if !filter then shown
    else
      val found = byHv.values.flatMap(_.vms).toSet
      val missing = wantedVms.filterNot(found.contains)
      if missing.isEmpty then shown
      else
        Out.out(s"not found on any hypervisor that answered: ${missing.mkString(" ")}")
        1
