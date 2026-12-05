// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import scala.collection.mutable

/** Checks for `orphera zfs-backup-sets`. The expected text was produced by
  * running the Python script this tool replaced (utils/zfs-backup-sets.py,
  * removed with it) on the same data, with a stand-in `zfs` for --delete, so a
  * difference here is a change from what the script did. Needs no ZFS. Run with
  * `sbt "orchestrator/Test/runMain orphera.orchestrator.ZfsBackupSetsCheck"`.
  */
object ZfsBackupSetsCheck:
  private var failures = 0
  private var passes = 0
  private val verbose = sys.env.contains("CHECK_VERBOSE")

  private def check(name: String, ok: Boolean, detail: => String = ""): Unit =
    if ok then
      passes += 1
      if verbose then println(s"PASS: $name")
    else
      failures += 1
      println(s"FAIL: $name $detail")

  private def same(name: String, got: List[String], want: List[String]): Unit =
    check(
      name,
      got == want,
      s"\n--- got\n${got.mkString("\n")}\n--- want\n${want.mkString("\n")}"
    )

  /** `zfs list -H -p` output of the fixture: name TAB bytes. */
  private val rawList: List[String] =
    List(
      "tank\t5000000000000",
      "tank/kvm\t1000000000",
      "tank/kvm/hv1\t10000",
      "tank/kvm/hv1/vm1\t3221237817",
      "tank/kvm/hv1/vm2\t4294979641",
      "tank/kvm/hv1/vm3\t5368721465",
      "tank/kvm/hv2\t10000",
      "tank/kvm/hv2/vm4\t3221237817",
      "tank/kvm/hv2/vm5\t4294979641",
      "tank-backup-ext\t2000000000",
      "tank-backup-ext/kvm\t98304",
      "tank-backup-ext/kvm/2026-10-01\t98304",
      "tank-backup-ext/kvm/2026-10-01/hv1\t196608",
      "tank-backup-ext/kvm/2026-10-01/hv1/vm1\t733001001",
      "tank-backup-ext/kvm/2026-10-01/hv1/vm2\t1466002002",
      "tank-backup-ext/kvm/2026-10-01/hv1/vm3\t2199003003",
      "tank-backup-ext/kvm/2026-10-01/hv2\t196608",
      "tank-backup-ext/kvm/2026-10-01/hv2/vm4\t2932004004",
      "tank-backup-ext/kvm/2026-10-01/hv2/vm5\t3665005005",
      "tank-backup-ext/kvm/2026-10-15\t98304",
      "tank-backup-ext/kvm/2026-10-15/hv1\t196608",
      "tank-backup-ext/kvm/2026-10-15/hv1/vm1\t4398006006",
      "tank-backup-ext/kvm/2026-10-15/hv1/vm2\t5131007007",
      "tank-backup-ext/kvm/2026-10-15/hv1/vmOld\t5864008008",
      "tank-backup-ext/kvm/2026-10-15/hv2\t196608",
      "tank-backup-ext/kvm/2026-10-15/hv2/vm4\t6597009009",
      "tank-backup-ext/kvm/2026-10-15/hv2/vm5\t7330010010",
      "tank-backup-ext/kvm/2026-11-01\t98304",
      "tank-backup-ext/kvm/2026-11-01/hv1\t196608",
      "tank-backup-ext/kvm/2026-11-01/hv1/vm1\t8063011011",
      "tank-backup-ext/kvm/2026-11-01/hv1/vm2\t8796012012",
      "tank-backup-ext/kvm/2026-11-01/hv1/vm3\t9529013013",
      "tank-backup-ext/kvm/2026-11-01/hv2\t196608",
      "tank-backup-ext/kvm/2026-11-01/hv2/vm4\t10262014014",
      "tank-backup-ext/kvm/2026-11-01/hv2/vm5\t10995015015",
      "tank-backup-int\t2000000000",
      "tank-backup-int/kvm\t98304",
      "tank-backup-int/kvm/2026-11-20\t98304",
      "tank-backup-int/kvm/2026-11-20/hv1\t196608",
      "tank-backup-int/kvm/2026-11-20/hv1/vm1\t11728016016",
      "tank-backup-int/kvm/2026-11-20/hv1/vm2\t12461017017",
      "tank-backup-int/kvm/2026-11-20/hv1/vm3\t13194018018",
      "tank-backup-int/kvm/2026-11-20/hv3\t196608",
      "tank-backup-int/kvm/2026-11-20/hv3/vmx\t13927019019",
      "tank-backup-int/kvm/2026-10-01\t98304",
      "tank-backup-int/kvm/2026-10-01/hv3\t196608",
      "tank-backup-int/kvm/2026-10-01/hv3/vmx\t14660020020"
    )

  /** The same datasets as a pasted terminal session: prompts, a header,
    * snapshots, blank lines, human sizes.
    */
  private val noisy: String =
    "localadmin@router0:~$ zfs list -t filesystem\nNAME                                   USED  AVAIL  REFER  MOUNTPOINT\n\ntank  5000000000000  1.2T  96K  /tank\ntank@snap1  1.21K  -  96K  -\ntank/kvm  953.67M  1.2T  96K  /tank/kvm\ntank/kvm/hv1  9.77K  1.2T  96K  /tank/kvm/hv1\ntank/kvm/hv1/vm1  3221237817  1.2T  96K  /tank/kvm/hv1/vm1\ntank/kvm/hv1/vm2  4.00G  1.2T  96K  /tank/kvm/hv1/vm2\ntank/kvm/hv1/vm3  5.00G  1.2T  96K  /tank/kvm/hv1/vm3\ntank/kvm/hv2  10000  1.2T  96K  /tank/kvm/hv2\ntank/kvm/hv2/vm4  3.00G  1.2T  96K  /tank/kvm/hv2/vm4\ntank/kvm/hv2/vm4@snap1  1.21K  -  96K  -\ntank/kvm/hv2/vm5  4.00G  1.2T  96K  /tank/kvm/hv2/vm5\ntank-backup-ext  2000000000  1.2T  96K  /tank-backup-ext\ntank-backup-ext/kvm  96.00K  1.2T  96K  /tank-backup-ext/kvm\ntank-backup-ext/kvm/2026-10-01  96.00K  1.2T  96K  /tank-backup-ext/kvm/2026-10-01\ntank-backup-ext/kvm/2026-10-01/hv1  196608  1.2T  96K  /tank-backup-ext/kvm/2026-10-01/hv1\ntank-backup-ext/kvm/2026-10-01/hv1/vm1  699.04M  1.2T  96K  /tank-backup-ext/kvm/2026-10-01/hv1/vm1\ntank-backup-ext/kvm/2026-10-01/hv1/vm2  1.37G  1.2T  96K  /tank-backup-ext/kvm/2026-10-01/hv1/vm2\ntank-backup-ext/kvm/2026-10-01/hv1/vm2@snap1  1.21K  -  96K  -\ntank-backup-ext/kvm/2026-10-01/hv1/vm3  2199003003  1.2T  96K  /tank-backup-ext/kvm/2026-10-01/hv1/vm3\ntank-backup-ext/kvm/2026-10-01/hv2  192.00K  1.2T  96K  /tank-backup-ext/kvm/2026-10-01/hv2\ntank-backup-ext/kvm/2026-10-01/hv2/vm4  2.73G  1.2T  96K  /tank-backup-ext/kvm/2026-10-01/hv2/vm4\ntank-backup-ext/kvm/2026-10-01/hv2/vm5  3665005005  1.2T  96K  /tank-backup-ext/kvm/2026-10-01/hv2/vm5\ntank-backup-ext/kvm/2026-10-15  96.00K  1.2T  96K  /tank-backup-ext/kvm/2026-10-15\ntank-backup-ext/kvm/2026-10-15/hv1  192.00K  1.2T  96K  /tank-backup-ext/kvm/2026-10-15/hv1\ntank-backup-ext/kvm/2026-10-15/hv1/vm1  4398006006  1.2T  96K  /tank-backup-ext/kvm/2026-10-15/hv1/vm1\ntank-backup-ext/kvm/2026-10-15/hv1/vm1@snap1  1.21K  -  96K  -\ntank-backup-ext/kvm/2026-10-15/hv1/vm2  4.78G  1.2T  96K  /tank-backup-ext/kvm/2026-10-15/hv1/vm2\ntank-backup-ext/kvm/2026-10-15/hv1/vmOld  5.46G  1.2T  96K  /tank-backup-ext/kvm/2026-10-15/hv1/vmOld\ntank-backup-ext/kvm/2026-10-15/hv2  196608  1.2T  96K  /tank-backup-ext/kvm/2026-10-15/hv2\ntank-backup-ext/kvm/2026-10-15/hv2/vm4  6.14G  1.2T  96K  /tank-backup-ext/kvm/2026-10-15/hv2/vm4\ntank-backup-ext/kvm/2026-10-15/hv2/vm5  6.83G  1.2T  96K  /tank-backup-ext/kvm/2026-10-15/hv2/vm5\ntank-backup-ext/kvm/2026-11-01  98304  1.2T  96K  /tank-backup-ext/kvm/2026-11-01\ntank-backup-ext/kvm/2026-11-01/hv1  192.00K  1.2T  96K  /tank-backup-ext/kvm/2026-11-01/hv1\ntank-backup-ext/kvm/2026-11-01/hv1@snap1  1.21K  -  96K  -\ntank-backup-ext/kvm/2026-11-01/hv1/vm1  7.51G  1.2T  96K  /tank-backup-ext/kvm/2026-11-01/hv1/vm1\ntank-backup-ext/kvm/2026-11-01/hv1/vm2  8796012012  1.2T  96K  /tank-backup-ext/kvm/2026-11-01/hv1/vm2\ntank-backup-ext/kvm/2026-11-01/hv1/vm3  8.87G  1.2T  96K  /tank-backup-ext/kvm/2026-11-01/hv1/vm3\ntank-backup-ext/kvm/2026-11-01/hv2  192.00K  1.2T  96K  /tank-backup-ext/kvm/2026-11-01/hv2\ntank-backup-ext/kvm/2026-11-01/hv2/vm4  10262014014  1.2T  96K  /tank-backup-ext/kvm/2026-11-01/hv2/vm4\ntank-backup-ext/kvm/2026-11-01/hv2/vm5  10.24G  1.2T  96K  /tank-backup-ext/kvm/2026-11-01/hv2/vm5\ntank-backup-int  1.86G  1.2T  96K  /tank-backup-int\ntank-backup-int@snap1  1.21K  -  96K  -\ntank-backup-int/kvm  98304  1.2T  96K  /tank-backup-int/kvm\ntank-backup-int/kvm/2026-11-20  96.00K  1.2T  96K  /tank-backup-int/kvm/2026-11-20\ntank-backup-int/kvm/2026-11-20/hv1  192.00K  1.2T  96K  /tank-backup-int/kvm/2026-11-20/hv1\ntank-backup-int/kvm/2026-11-20/hv1/vm1  11728016016  1.2T  96K  /tank-backup-int/kvm/2026-11-20/hv1/vm1\ntank-backup-int/kvm/2026-11-20/hv1/vm2  11.61G  1.2T  96K  /tank-backup-int/kvm/2026-11-20/hv1/vm2\ntank-backup-int/kvm/2026-11-20/hv1/vm3  12.29G  1.2T  96K  /tank-backup-int/kvm/2026-11-20/hv1/vm3\ntank-backup-int/kvm/2026-11-20/hv3  196608  1.2T  96K  /tank-backup-int/kvm/2026-11-20/hv3\ntank-backup-int/kvm/2026-11-20/hv3@snap1  1.21K  -  96K  -\ntank-backup-int/kvm/2026-11-20/hv3/vmx  12.97G  1.2T  96K  /tank-backup-int/kvm/2026-11-20/hv3/vmx\ntank-backup-int/kvm/2026-10-01  96.00K  1.2T  96K  /tank-backup-int/kvm/2026-10-01\ntank-backup-int/kvm/2026-10-01/hv3  196608  1.2T  96K  /tank-backup-int/kvm/2026-10-01/hv3\ntank-backup-int/kvm/2026-10-01/hv3/vmx  13.65G  1.2T  96K  /tank-backup-int/kvm/2026-10-01/hv3/vmx\nlocaladmin@router0:~$\n"

  /** A stand-in `zfs`: serves `rawList`, records the destroy command lines, and
    * fails for the names in `busy`, as the stand-in used for the Python script.
    */
  private final class FakeZfs(
      busy: Set[String] = Set.empty,
      listing: Either[String, List[String]] = Right(rawList)
  ) extends ZfsBackupSets.Zfs:
    val calls = mutable.ListBuffer.empty[String]
    def list(): Either[String, List[String]] = listing
    def destroy(
        name: String,
        recursive: Boolean,
        execute: Boolean
    ): (Boolean, String) =
      calls += ZfsBackupSets
        .destroyCommand(name, recursive, execute)
        .drop(1)
        .mkString(" ")
      if busy.contains(name) then
        (false, s"cannot destroy '$name': dataset is busy")
      else if execute then (true, "")
      else (true, s"would destroy $name\nwould destroy $name@snap1")

  private final class Result(
      val code: Int,
      val out: List[String],
      val err: List[String],
      val calls: List[String]
  )

  private def run(args: List[String], zfs: FakeZfs = FakeZfs()): Result =
    val out = mutable.ListBuffer.empty[String]
    val err = mutable.ListBuffer.empty[String]
    val code = ZfsBackupSets.runWith(
      args,
      zfs,
      s => out ++= s.split("\n", -1).toList,
      s => err ++= s.split("\n", -1).toList
    )
    Result(code, out.toList, err.toList, zfs.calls.toList)

  def main(args: Array[String]): Unit =
    val dir = Files.createTempDirectory("zfs-backup-sets-check")
    val noisyFile = dir.resolve("noisy.txt")
    Files.write(noisyFile, noisy.getBytes(UTF_8))
    val emptyFile = dir.resolve("empty.txt")
    Files.write(emptyFile, Array.emptyByteArray)
    val input = List("--input", noisyFile.toString)

    // sizes
    check(
      "parseSize '8.08G'",
      ZfsBackupSets.parseSize("8.08G") == 8675833937L,
      ZfsBackupSets.parseSize("8.08G").toString
    )
    check(
      "parseSize '96K'",
      ZfsBackupSets.parseSize("96K") == 98304L,
      ZfsBackupSets.parseSize("96K").toString
    )
    check(
      "parseSize '123'",
      ZfsBackupSets.parseSize("123") == 123L,
      ZfsBackupSets.parseSize("123").toString
    )
    check(
      "parseSize '0'",
      ZfsBackupSets.parseSize("0") == 0L,
      ZfsBackupSets.parseSize("0").toString
    )
    check(
      "parseSize 'x'",
      ZfsBackupSets.parseSize("x") == 0L,
      ZfsBackupSets.parseSize("x").toString
    )
    check(
      "parseSize ''",
      ZfsBackupSets.parseSize("") == 0L,
      ZfsBackupSets.parseSize("").toString
    )
    check(
      "parseSize '1.5T'",
      ZfsBackupSets.parseSize("1.5T") == 1649267441664L,
      ZfsBackupSets.parseSize("1.5T").toString
    )
    check(
      "parseSize '2P'",
      ZfsBackupSets.parseSize("2P") == 2251799813685248L,
      ZfsBackupSets.parseSize("2P").toString
    )
    check(
      "parseSize '1023'",
      ZfsBackupSets.parseSize("1023") == 1023L,
      ZfsBackupSets.parseSize("1023").toString
    )
    check(
      "parseSize '1B'",
      ZfsBackupSets.parseSize("1B") == 1L,
      ZfsBackupSets.parseSize("1B").toString
    )
    check(
      "parseSize '  42K '",
      ZfsBackupSets.parseSize("  42K ") == 43008L,
      ZfsBackupSets.parseSize("  42K ").toString
    )
    check(
      "parseSize '3.99M'",
      ZfsBackupSets.parseSize("3.99M") == 4183818L,
      ZfsBackupSets.parseSize("3.99M").toString
    )
    check(
      "parseSize '10.5k'",
      ZfsBackupSets.parseSize("10.5k") == 0L,
      ZfsBackupSets.parseSize("10.5k").toString
    )

    // human
    check("human 0", ZfsBackupSets.human(0L) == "0B", ZfsBackupSets.human(0L))
    check("human 1", ZfsBackupSets.human(1L) == "1B", ZfsBackupSets.human(1L))
    check(
      "human 96",
      ZfsBackupSets.human(96L) == "96B",
      ZfsBackupSets.human(96L)
    )
    check(
      "human 1023",
      ZfsBackupSets.human(1023L) == "1023B",
      ZfsBackupSets.human(1023L)
    )
    check(
      "human 1024",
      ZfsBackupSets.human(1024L) == "1.0K",
      ZfsBackupSets.human(1024L)
    )
    check(
      "human 1280",
      ZfsBackupSets.human(1280L) == "1.2K",
      ZfsBackupSets.human(1280L)
    )
    check(
      "human 1536",
      ZfsBackupSets.human(1536L) == "1.5K",
      ZfsBackupSets.human(1536L)
    )
    check(
      "human 1792",
      ZfsBackupSets.human(1792L) == "1.8K",
      ZfsBackupSets.human(1792L)
    )
    check(
      "human 1408",
      ZfsBackupSets.human(1408L) == "1.4K",
      ZfsBackupSets.human(1408L)
    )
    check(
      "human 1048576",
      ZfsBackupSets.human(1048576L) == "1.0M",
      ZfsBackupSets.human(1048576L)
    )
    check(
      "human 5000000000",
      ZfsBackupSets.human(5000000000L) == "4.7G",
      ZfsBackupSets.human(5000000000L)
    )
    check(
      "human 8675309000",
      ZfsBackupSets.human(8675309000L) == "8.1G",
      ZfsBackupSets.human(8675309000L)
    )
    check(
      "human 1000000000000",
      ZfsBackupSets.human(1000000000000L) == "931.3G",
      ZfsBackupSets.human(1000000000000L)
    )
    check(
      "human 1000000000000000",
      ZfsBackupSets.human(1000000000000000L) == "909.5T",
      ZfsBackupSets.human(1000000000000000L)
    )
    check(
      "human 3000000000000000",
      ZfsBackupSets.human(3000000000000000L) == "2.7P",
      ZfsBackupSets.human(3000000000000000L)
    )
    check(
      "human 1688849860263936000",
      ZfsBackupSets.human(1688849860263936000L) == "1500.0P",
      ZfsBackupSets.human(1688849860263936000L)
    )

    // the zfs command lines
    check(
      "destroy recursive dry run",
      ZfsBackupSets.destroyCommand("p/kvm/2026-01-01/h", true, false) ==
        List("zfs", "destroy", "-r", "-n", "-v", "p/kvm/2026-01-01/h")
    )
    check(
      "destroy recursive",
      ZfsBackupSets.destroyCommand("p/kvm/2026-01-01/h", true, true) ==
        List("zfs", "destroy", "-r", "p/kvm/2026-01-01/h")
    )
    check(
      "destroy one dataset",
      ZfsBackupSets.destroyCommand("p/kvm/2026-01-01", false, true) ==
        List("zfs", "destroy", "p/kvm/2026-01-01")
    )

    // listings of a pasted `zfs list`
    locally {
      val r = run(input ++ List())
      check("list []: exit", r.code == 0, r.code.toString)
      same(
        "list []: output",
        r.out,
        List(
          "AGE    POOL               DATE        HOST           VMS     SIZE  STATUS",
          "-------------------------------------------------------------------------",
          "OLDER  tank-backup-ext    2026-10-01  hv1            3/3   192.0K  complete",
          "OLDER  tank-backup-ext    2026-10-01  hv2            2/2   192.0K  complete",
          "OLDER  tank-backup-int    2026-10-01  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "OLDER  tank-backup-ext    2026-10-15  hv1            3/3   192.0K  INCOMPLETE - missing: vm3  (not live now: vmOld)",
          "OLDER  tank-backup-ext    2026-10-15  hv2            2/2   192.0K  complete",
          "OLDER  tank-backup-ext    2026-11-01  hv1            3/3   192.0K  complete",
          "NEWEST tank-backup-ext    2026-11-01  hv2            2/2   192.0K  complete",
          "NEWEST tank-backup-int    2026-11-20  hv1            3/3   192.0K  complete",
          "NEWEST tank-backup-int    2026-11-20  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "",
          "6 set(s) older than the newest 3, using 1.1M:",
          "  tank-backup-ext/kvm/2026-10-01/hv1",
          "  tank-backup-ext/kvm/2026-10-01/hv2",
          "  tank-backup-int/kvm/2026-10-01/hv3",
          "  tank-backup-ext/kvm/2026-10-15/hv1",
          "  tank-backup-ext/kvm/2026-10-15/hv2",
          "  tank-backup-ext/kvm/2026-11-01/hv1",
          "",
          "tank-backup-ext    6 set(s), 1.1M",
          "tank-backup-int    3 set(s), 576.0K"
        )
      )
      check("list []: nothing destroyed", r.calls.isEmpty)
    }
    locally {
      val r = run(input ++ List("-v"))
      check("list ['-v']: exit", r.code == 0, r.code.toString)
      same(
        "list ['-v']: output",
        r.out,
        List(
          "AGE    POOL               DATE        HOST           VMS     SIZE  STATUS",
          "-------------------------------------------------------------------------",
          "OLDER  tank-backup-ext    2026-10-01  hv1            3/3   192.0K  complete",
          "                                                 vm1          699.0M",
          "                                                 vm2            1.4G",
          "                                                 vm3            2.0G",
          "OLDER  tank-backup-ext    2026-10-01  hv2            2/2   192.0K  complete",
          "                                                 vm4            2.7G",
          "                                                 vm5            3.4G",
          "OLDER  tank-backup-int    2026-10-01  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "                                                 vmx           13.6G",
          "OLDER  tank-backup-ext    2026-10-15  hv1            3/3   192.0K  INCOMPLETE - missing: vm3  (not live now: vmOld)",
          "                                                 vm1            4.1G",
          "                                                 vm2            4.8G",
          "                                                 vmOld          5.5G",
          "OLDER  tank-backup-ext    2026-10-15  hv2            2/2   192.0K  complete",
          "                                                 vm4            6.1G",
          "                                                 vm5            6.8G",
          "OLDER  tank-backup-ext    2026-11-01  hv1            3/3   192.0K  complete",
          "                                                 vm1            7.5G",
          "                                                 vm2            8.2G",
          "                                                 vm3            8.9G",
          "NEWEST tank-backup-ext    2026-11-01  hv2            2/2   192.0K  complete",
          "                                                 vm4            9.6G",
          "                                                 vm5           10.2G",
          "NEWEST tank-backup-int    2026-11-20  hv1            3/3   192.0K  complete",
          "                                                 vm1           10.9G",
          "                                                 vm2           11.6G",
          "                                                 vm3           12.3G",
          "NEWEST tank-backup-int    2026-11-20  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "                                                 vmx           13.0G",
          "",
          "6 set(s) older than the newest 3, using 1.1M:",
          "  tank-backup-ext/kvm/2026-10-01/hv1",
          "  tank-backup-ext/kvm/2026-10-01/hv2",
          "  tank-backup-int/kvm/2026-10-01/hv3",
          "  tank-backup-ext/kvm/2026-10-15/hv1",
          "  tank-backup-ext/kvm/2026-10-15/hv2",
          "  tank-backup-ext/kvm/2026-11-01/hv1",
          "",
          "tank-backup-ext    6 set(s), 1.1M",
          "tank-backup-int    3 set(s), 576.0K"
        )
      )
      check("list ['-v']: nothing destroyed", r.calls.isEmpty)
    }
    locally {
      val r = run(input ++ List("--pool", "tank-backup-int"))
      check(
        "list ['--pool', 'tank-backup-int']: exit",
        r.code == 0,
        r.code.toString
      )
      same(
        "list ['--pool', 'tank-backup-int']: output",
        r.out,
        List(
          "AGE    POOL               DATE        HOST           VMS     SIZE  STATUS",
          "-------------------------------------------------------------------------",
          "NEWEST tank-backup-int    2026-10-01  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "NEWEST tank-backup-int    2026-11-20  hv1            3/3   192.0K  complete",
          "NEWEST tank-backup-int    2026-11-20  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "",
          "No sets older than the newest 3.",
          "",
          "tank-backup-int    3 set(s), 576.0K"
        )
      )
      check(
        "list ['--pool', 'tank-backup-int']: nothing destroyed",
        r.calls.isEmpty
      )
    }
    locally {
      val r = run(input ++ List("--keep", "1"))
      check("list ['--keep', '1']: exit", r.code == 0, r.code.toString)
      same(
        "list ['--keep', '1']: output",
        r.out,
        List(
          "AGE    POOL               DATE        HOST           VMS     SIZE  STATUS",
          "-------------------------------------------------------------------------",
          "OLDER  tank-backup-ext    2026-10-01  hv1            3/3   192.0K  complete",
          "OLDER  tank-backup-ext    2026-10-01  hv2            2/2   192.0K  complete",
          "OLDER  tank-backup-int    2026-10-01  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "OLDER  tank-backup-ext    2026-10-15  hv1            3/3   192.0K  INCOMPLETE - missing: vm3  (not live now: vmOld)",
          "OLDER  tank-backup-ext    2026-10-15  hv2            2/2   192.0K  complete",
          "OLDER  tank-backup-ext    2026-11-01  hv1            3/3   192.0K  complete",
          "OLDER  tank-backup-ext    2026-11-01  hv2            2/2   192.0K  complete",
          "OLDER  tank-backup-int    2026-11-20  hv1            3/3   192.0K  complete",
          "NEWEST tank-backup-int    2026-11-20  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "",
          "8 set(s) older than the newest 1, using 1.5M:",
          "  tank-backup-ext/kvm/2026-10-01/hv1",
          "  tank-backup-ext/kvm/2026-10-01/hv2",
          "  tank-backup-int/kvm/2026-10-01/hv3",
          "  tank-backup-ext/kvm/2026-10-15/hv1",
          "  tank-backup-ext/kvm/2026-10-15/hv2",
          "  tank-backup-ext/kvm/2026-11-01/hv1",
          "  tank-backup-ext/kvm/2026-11-01/hv2",
          "  tank-backup-int/kvm/2026-11-20/hv1",
          "",
          "tank-backup-ext    6 set(s), 1.1M",
          "tank-backup-int    3 set(s), 576.0K"
        )
      )
      check("list ['--keep', '1']: nothing destroyed", r.calls.isEmpty)
    }
    locally {
      val r = run(input ++ List("--keep", "20"))
      check("list ['--keep', '20']: exit", r.code == 0, r.code.toString)
      same(
        "list ['--keep', '20']: output",
        r.out,
        List(
          "AGE    POOL               DATE        HOST           VMS     SIZE  STATUS",
          "-------------------------------------------------------------------------",
          "NEWEST tank-backup-ext    2026-10-01  hv1            3/3   192.0K  complete",
          "NEWEST tank-backup-ext    2026-10-01  hv2            2/2   192.0K  complete",
          "NEWEST tank-backup-int    2026-10-01  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "NEWEST tank-backup-ext    2026-10-15  hv1            3/3   192.0K  INCOMPLETE - missing: vm3  (not live now: vmOld)",
          "NEWEST tank-backup-ext    2026-10-15  hv2            2/2   192.0K  complete",
          "NEWEST tank-backup-ext    2026-11-01  hv1            3/3   192.0K  complete",
          "NEWEST tank-backup-ext    2026-11-01  hv2            2/2   192.0K  complete",
          "NEWEST tank-backup-int    2026-11-20  hv1            3/3   192.0K  complete",
          "NEWEST tank-backup-int    2026-11-20  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "",
          "No sets older than the newest 20.",
          "",
          "tank-backup-ext    6 set(s), 1.1M",
          "tank-backup-int    3 set(s), 576.0K"
        )
      )
      check("list ['--keep', '20']: nothing destroyed", r.calls.isEmpty)
    }
    locally {
      val r = run(input ++ List("--pool", "nope"))
      check("list ['--pool', 'nope']: exit", r.code == 0, r.code.toString)
      same(
        "list ['--pool', 'nope']: output",
        r.out,
        List(
          "No backup sets found."
        )
      )
      check("list ['--pool', 'nope']: nothing destroyed", r.calls.isEmpty)
    }
    locally {
      val r = run(input ++ List("--live-root", "tank/none"))
      check(
        "list ['--live-root', 'tank/none']: exit",
        r.code == 0,
        r.code.toString
      )
      same(
        "list ['--live-root', 'tank/none']: output",
        r.out,
        List(
          "AGE    POOL               DATE        HOST           VMS     SIZE  STATUS",
          "-------------------------------------------------------------------------",
          "OLDER  tank-backup-ext    2026-10-01  hv1              3   192.0K  no live host to compare  (not live now: vm1, vm2, vm3)",
          "OLDER  tank-backup-ext    2026-10-01  hv2              2   192.0K  no live host to compare  (not live now: vm4, vm5)",
          "OLDER  tank-backup-int    2026-10-01  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "OLDER  tank-backup-ext    2026-10-15  hv1              3   192.0K  no live host to compare  (not live now: vm1, vm2, vmOld)",
          "OLDER  tank-backup-ext    2026-10-15  hv2              2   192.0K  no live host to compare  (not live now: vm4, vm5)",
          "OLDER  tank-backup-ext    2026-11-01  hv1              3   192.0K  no live host to compare  (not live now: vm1, vm2, vm3)",
          "NEWEST tank-backup-ext    2026-11-01  hv2              2   192.0K  no live host to compare  (not live now: vm4, vm5)",
          "NEWEST tank-backup-int    2026-11-20  hv1              3   192.0K  no live host to compare  (not live now: vm1, vm2, vm3)",
          "NEWEST tank-backup-int    2026-11-20  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "",
          "6 set(s) older than the newest 3, using 1.1M:",
          "  tank-backup-ext/kvm/2026-10-01/hv1",
          "  tank-backup-ext/kvm/2026-10-01/hv2",
          "  tank-backup-int/kvm/2026-10-01/hv3",
          "  tank-backup-ext/kvm/2026-10-15/hv1",
          "  tank-backup-ext/kvm/2026-10-15/hv2",
          "  tank-backup-ext/kvm/2026-11-01/hv1",
          "",
          "tank-backup-ext    6 set(s), 1.1M",
          "tank-backup-int    3 set(s), 576.0K"
        )
      )
      check(
        "list ['--live-root', 'tank/none']: nothing destroyed",
        r.calls.isEmpty
      )
    }

    // the same listing from `zfs list -H -p` itself
    locally {
      val a = run(Nil)
      check("zfs list: exit", a.code == 0)
      same(
        "zfs list: output",
        a.out,
        List(
          "AGE    POOL               DATE        HOST           VMS     SIZE  STATUS",
          "-------------------------------------------------------------------------",
          "OLDER  tank-backup-ext    2026-10-01  hv1            3/3   192.0K  complete",
          "OLDER  tank-backup-ext    2026-10-01  hv2            2/2   192.0K  complete",
          "OLDER  tank-backup-int    2026-10-01  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "OLDER  tank-backup-ext    2026-10-15  hv1            3/3   192.0K  INCOMPLETE - missing: vm3  (not live now: vmOld)",
          "OLDER  tank-backup-ext    2026-10-15  hv2            2/2   192.0K  complete",
          "OLDER  tank-backup-ext    2026-11-01  hv1            3/3   192.0K  complete",
          "NEWEST tank-backup-ext    2026-11-01  hv2            2/2   192.0K  complete",
          "NEWEST tank-backup-int    2026-11-20  hv1            3/3   192.0K  complete",
          "NEWEST tank-backup-int    2026-11-20  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "",
          "6 set(s) older than the newest 3, using 1.1M:",
          "  tank-backup-ext/kvm/2026-10-01/hv1",
          "  tank-backup-ext/kvm/2026-10-01/hv2",
          "  tank-backup-int/kvm/2026-10-01/hv3",
          "  tank-backup-ext/kvm/2026-10-15/hv1",
          "  tank-backup-ext/kvm/2026-10-15/hv2",
          "  tank-backup-ext/kvm/2026-11-01/hv1",
          "",
          "tank-backup-ext    6 set(s), 1.1M",
          "tank-backup-int    3 set(s), 576.0K"
        )
      )
      val b = run(List("-v", "--keep", "2"))
      same(
        "zfs list -v --keep 2: output",
        b.out,
        List(
          "AGE    POOL               DATE        HOST           VMS     SIZE  STATUS",
          "-------------------------------------------------------------------------",
          "OLDER  tank-backup-ext    2026-10-01  hv1            3/3   192.0K  complete",
          "                                                 vm1          699.0M",
          "                                                 vm2            1.4G",
          "                                                 vm3            2.0G",
          "OLDER  tank-backup-ext    2026-10-01  hv2            2/2   192.0K  complete",
          "                                                 vm4            2.7G",
          "                                                 vm5            3.4G",
          "OLDER  tank-backup-int    2026-10-01  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "                                                 vmx           13.7G",
          "OLDER  tank-backup-ext    2026-10-15  hv1            3/3   192.0K  INCOMPLETE - missing: vm3  (not live now: vmOld)",
          "                                                 vm1            4.1G",
          "                                                 vm2            4.8G",
          "                                                 vmOld          5.5G",
          "OLDER  tank-backup-ext    2026-10-15  hv2            2/2   192.0K  complete",
          "                                                 vm4            6.1G",
          "                                                 vm5            6.8G",
          "OLDER  tank-backup-ext    2026-11-01  hv1            3/3   192.0K  complete",
          "                                                 vm1            7.5G",
          "                                                 vm2            8.2G",
          "                                                 vm3            8.9G",
          "OLDER  tank-backup-ext    2026-11-01  hv2            2/2   192.0K  complete",
          "                                                 vm4            9.6G",
          "                                                 vm5           10.2G",
          "NEWEST tank-backup-int    2026-11-20  hv1            3/3   192.0K  complete",
          "                                                 vm1           10.9G",
          "                                                 vm2           11.6G",
          "                                                 vm3           12.3G",
          "NEWEST tank-backup-int    2026-11-20  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "                                                 vmx           13.0G",
          "",
          "7 set(s) older than the newest 2, using 1.3M:",
          "  tank-backup-ext/kvm/2026-10-01/hv1",
          "  tank-backup-ext/kvm/2026-10-01/hv2",
          "  tank-backup-int/kvm/2026-10-01/hv3",
          "  tank-backup-ext/kvm/2026-10-15/hv1",
          "  tank-backup-ext/kvm/2026-10-15/hv2",
          "  tank-backup-ext/kvm/2026-11-01/hv1",
          "  tank-backup-ext/kvm/2026-11-01/hv2",
          "",
          "tank-backup-ext    6 set(s), 1.1M",
          "tank-backup-int    3 set(s), 576.0K"
        )
      )
    }

    // no datasets at all
    locally {
      val r = run(List("--input", emptyFile.toString))
      check("empty input: exit", r.code == 0)
      same("empty input", r.out, List("No backup sets found."))
    }

    // --delete
    locally {
      val r = run(List("--delete"), FakeZfs(busy = Set.empty[String]))
      check("delete ['--delete'] busy='': exit", r.code == 0, r.code.toString)
      same(
        "delete ['--delete'] busy='': output",
        r.out,
        List(
          "AGE    POOL               DATE        HOST           VMS     SIZE  STATUS",
          "-------------------------------------------------------------------------",
          "OLDER  tank-backup-ext    2026-10-01  hv1            3/3   192.0K  complete",
          "OLDER  tank-backup-ext    2026-10-01  hv2            2/2   192.0K  complete",
          "OLDER  tank-backup-int    2026-10-01  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "OLDER  tank-backup-ext    2026-10-15  hv1            3/3   192.0K  INCOMPLETE - missing: vm3  (not live now: vmOld)",
          "OLDER  tank-backup-ext    2026-10-15  hv2            2/2   192.0K  complete",
          "OLDER  tank-backup-ext    2026-11-01  hv1            3/3   192.0K  complete",
          "NEWEST tank-backup-ext    2026-11-01  hv2            2/2   192.0K  complete",
          "NEWEST tank-backup-int    2026-11-20  hv1            3/3   192.0K  complete",
          "NEWEST tank-backup-int    2026-11-20  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "",
          "6 set(s) older than the newest 3, using 1.1M:",
          "  tank-backup-ext/kvm/2026-10-01/hv1",
          "  tank-backup-ext/kvm/2026-10-01/hv2",
          "  tank-backup-int/kvm/2026-10-01/hv3",
          "  tank-backup-ext/kvm/2026-10-15/hv1",
          "  tank-backup-ext/kvm/2026-10-15/hv2",
          "  tank-backup-ext/kvm/2026-11-01/hv1",
          "",
          "tank-backup-ext    6 set(s), 1.1M",
          "tank-backup-int    3 set(s), 576.0K",
          "",
          "DRY RUN - would delete 6 set(s):",
          "  tank-backup-ext/kvm/2026-10-01/hv1: ok",
          "    would destroy tank-backup-ext/kvm/2026-10-01/hv1",
          "    would destroy tank-backup-ext/kvm/2026-10-01/hv1@snap1",
          "  tank-backup-ext/kvm/2026-10-01/hv2: ok",
          "    would destroy tank-backup-ext/kvm/2026-10-01/hv2",
          "    would destroy tank-backup-ext/kvm/2026-10-01/hv2@snap1",
          "  tank-backup-int/kvm/2026-10-01/hv3: ok",
          "    would destroy tank-backup-int/kvm/2026-10-01/hv3",
          "    would destroy tank-backup-int/kvm/2026-10-01/hv3@snap1",
          "  tank-backup-ext/kvm/2026-10-15/hv1: ok",
          "    would destroy tank-backup-ext/kvm/2026-10-15/hv1",
          "    would destroy tank-backup-ext/kvm/2026-10-15/hv1@snap1",
          "  tank-backup-ext/kvm/2026-10-15/hv2: ok",
          "    would destroy tank-backup-ext/kvm/2026-10-15/hv2",
          "    would destroy tank-backup-ext/kvm/2026-10-15/hv2@snap1",
          "  tank-backup-ext/kvm/2026-11-01/hv1: ok",
          "    would destroy tank-backup-ext/kvm/2026-11-01/hv1",
          "    would destroy tank-backup-ext/kvm/2026-11-01/hv1@snap1",
          "  tank-backup-ext/kvm/2026-10-01 would be removed too (empty afterwards)",
          "  tank-backup-ext/kvm/2026-10-15 would be removed too (empty afterwards)",
          "  tank-backup-int/kvm/2026-10-01 would be removed too (empty afterwards)",
          "",
          "Dry run only. Re-run with --yes to destroy."
        )
      )
      same(
        "delete ['--delete'] busy='': zfs calls",
        r.calls,
        List(
          "destroy -r -n -v tank-backup-ext/kvm/2026-10-01/hv1",
          "destroy -r -n -v tank-backup-ext/kvm/2026-10-01/hv2",
          "destroy -r -n -v tank-backup-int/kvm/2026-10-01/hv3",
          "destroy -r -n -v tank-backup-ext/kvm/2026-10-15/hv1",
          "destroy -r -n -v tank-backup-ext/kvm/2026-10-15/hv2",
          "destroy -r -n -v tank-backup-ext/kvm/2026-11-01/hv1"
        )
      )
    }
    locally {
      val r = run(List("--delete", "--yes"), FakeZfs(busy = Set.empty[String]))
      check(
        "delete ['--delete', '--yes'] busy='': exit",
        r.code == 0,
        r.code.toString
      )
      same(
        "delete ['--delete', '--yes'] busy='': output",
        r.out,
        List(
          "AGE    POOL               DATE        HOST           VMS     SIZE  STATUS",
          "-------------------------------------------------------------------------",
          "OLDER  tank-backup-ext    2026-10-01  hv1            3/3   192.0K  complete",
          "OLDER  tank-backup-ext    2026-10-01  hv2            2/2   192.0K  complete",
          "OLDER  tank-backup-int    2026-10-01  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "OLDER  tank-backup-ext    2026-10-15  hv1            3/3   192.0K  INCOMPLETE - missing: vm3  (not live now: vmOld)",
          "OLDER  tank-backup-ext    2026-10-15  hv2            2/2   192.0K  complete",
          "OLDER  tank-backup-ext    2026-11-01  hv1            3/3   192.0K  complete",
          "NEWEST tank-backup-ext    2026-11-01  hv2            2/2   192.0K  complete",
          "NEWEST tank-backup-int    2026-11-20  hv1            3/3   192.0K  complete",
          "NEWEST tank-backup-int    2026-11-20  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "",
          "6 set(s) older than the newest 3, using 1.1M:",
          "  tank-backup-ext/kvm/2026-10-01/hv1",
          "  tank-backup-ext/kvm/2026-10-01/hv2",
          "  tank-backup-int/kvm/2026-10-01/hv3",
          "  tank-backup-ext/kvm/2026-10-15/hv1",
          "  tank-backup-ext/kvm/2026-10-15/hv2",
          "  tank-backup-ext/kvm/2026-11-01/hv1",
          "",
          "tank-backup-ext    6 set(s), 1.1M",
          "tank-backup-int    3 set(s), 576.0K",
          "",
          "DELETING 6 set(s):",
          "  tank-backup-ext/kvm/2026-10-01/hv1: ok",
          "  tank-backup-ext/kvm/2026-10-01/hv2: ok",
          "  tank-backup-int/kvm/2026-10-01/hv3: ok",
          "  tank-backup-ext/kvm/2026-10-15/hv1: ok",
          "  tank-backup-ext/kvm/2026-10-15/hv2: ok",
          "  tank-backup-ext/kvm/2026-11-01/hv1: ok",
          "  tank-backup-ext/kvm/2026-10-01 (now empty): ok",
          "  tank-backup-ext/kvm/2026-10-15 (now empty): ok",
          "  tank-backup-int/kvm/2026-10-01 (now empty): ok"
        )
      )
      same(
        "delete ['--delete', '--yes'] busy='': zfs calls",
        r.calls,
        List(
          "destroy -r tank-backup-ext/kvm/2026-10-01/hv1",
          "destroy -r tank-backup-ext/kvm/2026-10-01/hv2",
          "destroy -r tank-backup-int/kvm/2026-10-01/hv3",
          "destroy -r tank-backup-ext/kvm/2026-10-15/hv1",
          "destroy -r tank-backup-ext/kvm/2026-10-15/hv2",
          "destroy -r tank-backup-ext/kvm/2026-11-01/hv1",
          "destroy tank-backup-ext/kvm/2026-10-01",
          "destroy tank-backup-ext/kvm/2026-10-15",
          "destroy tank-backup-int/kvm/2026-10-01"
        )
      )
    }
    locally {
      val r =
        run(List("--delete", "--keep", "1"), FakeZfs(busy = Set.empty[String]))
      check(
        "delete ['--delete', '--keep', '1'] busy='': exit",
        r.code == 0,
        r.code.toString
      )
      same(
        "delete ['--delete', '--keep', '1'] busy='': output",
        r.out,
        List(
          "AGE    POOL               DATE        HOST           VMS     SIZE  STATUS",
          "-------------------------------------------------------------------------",
          "OLDER  tank-backup-ext    2026-10-01  hv1            3/3   192.0K  complete",
          "OLDER  tank-backup-ext    2026-10-01  hv2            2/2   192.0K  complete",
          "OLDER  tank-backup-int    2026-10-01  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "OLDER  tank-backup-ext    2026-10-15  hv1            3/3   192.0K  INCOMPLETE - missing: vm3  (not live now: vmOld)",
          "OLDER  tank-backup-ext    2026-10-15  hv2            2/2   192.0K  complete",
          "OLDER  tank-backup-ext    2026-11-01  hv1            3/3   192.0K  complete",
          "OLDER  tank-backup-ext    2026-11-01  hv2            2/2   192.0K  complete",
          "OLDER  tank-backup-int    2026-11-20  hv1            3/3   192.0K  complete",
          "NEWEST tank-backup-int    2026-11-20  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "",
          "8 set(s) older than the newest 1, using 1.5M:",
          "  tank-backup-ext/kvm/2026-10-01/hv1",
          "  tank-backup-ext/kvm/2026-10-01/hv2",
          "  tank-backup-int/kvm/2026-10-01/hv3",
          "  tank-backup-ext/kvm/2026-10-15/hv1",
          "  tank-backup-ext/kvm/2026-10-15/hv2",
          "  tank-backup-ext/kvm/2026-11-01/hv1",
          "  tank-backup-ext/kvm/2026-11-01/hv2",
          "  tank-backup-int/kvm/2026-11-20/hv1",
          "",
          "tank-backup-ext    6 set(s), 1.1M",
          "tank-backup-int    3 set(s), 576.0K",
          "",
          "keeping tank-backup-ext/kvm/2026-11-01/hv2: newest set for that host",
          "keeping tank-backup-int/kvm/2026-11-20/hv1: newest set for that host",
          "DRY RUN - would delete 6 set(s):",
          "  tank-backup-ext/kvm/2026-10-01/hv1: ok",
          "    would destroy tank-backup-ext/kvm/2026-10-01/hv1",
          "    would destroy tank-backup-ext/kvm/2026-10-01/hv1@snap1",
          "  tank-backup-ext/kvm/2026-10-01/hv2: ok",
          "    would destroy tank-backup-ext/kvm/2026-10-01/hv2",
          "    would destroy tank-backup-ext/kvm/2026-10-01/hv2@snap1",
          "  tank-backup-int/kvm/2026-10-01/hv3: ok",
          "    would destroy tank-backup-int/kvm/2026-10-01/hv3",
          "    would destroy tank-backup-int/kvm/2026-10-01/hv3@snap1",
          "  tank-backup-ext/kvm/2026-10-15/hv1: ok",
          "    would destroy tank-backup-ext/kvm/2026-10-15/hv1",
          "    would destroy tank-backup-ext/kvm/2026-10-15/hv1@snap1",
          "  tank-backup-ext/kvm/2026-10-15/hv2: ok",
          "    would destroy tank-backup-ext/kvm/2026-10-15/hv2",
          "    would destroy tank-backup-ext/kvm/2026-10-15/hv2@snap1",
          "  tank-backup-ext/kvm/2026-11-01/hv1: ok",
          "    would destroy tank-backup-ext/kvm/2026-11-01/hv1",
          "    would destroy tank-backup-ext/kvm/2026-11-01/hv1@snap1",
          "  tank-backup-ext/kvm/2026-10-01 would be removed too (empty afterwards)",
          "  tank-backup-ext/kvm/2026-10-15 would be removed too (empty afterwards)",
          "  tank-backup-int/kvm/2026-10-01 would be removed too (empty afterwards)",
          "",
          "Dry run only. Re-run with --yes to destroy."
        )
      )
      same(
        "delete ['--delete', '--keep', '1'] busy='': zfs calls",
        r.calls,
        List(
          "destroy -r -n -v tank-backup-ext/kvm/2026-10-01/hv1",
          "destroy -r -n -v tank-backup-ext/kvm/2026-10-01/hv2",
          "destroy -r -n -v tank-backup-int/kvm/2026-10-01/hv3",
          "destroy -r -n -v tank-backup-ext/kvm/2026-10-15/hv1",
          "destroy -r -n -v tank-backup-ext/kvm/2026-10-15/hv2",
          "destroy -r -n -v tank-backup-ext/kvm/2026-11-01/hv1"
        )
      )
    }
    locally {
      val r = run(
        List("--delete", "--keep", "1", "--yes"),
        FakeZfs(busy = Set.empty[String])
      )
      check(
        "delete ['--delete', '--keep', '1', '--yes'] busy='': exit",
        r.code == 0,
        r.code.toString
      )
      same(
        "delete ['--delete', '--keep', '1', '--yes'] busy='': output",
        r.out,
        List(
          "AGE    POOL               DATE        HOST           VMS     SIZE  STATUS",
          "-------------------------------------------------------------------------",
          "OLDER  tank-backup-ext    2026-10-01  hv1            3/3   192.0K  complete",
          "OLDER  tank-backup-ext    2026-10-01  hv2            2/2   192.0K  complete",
          "OLDER  tank-backup-int    2026-10-01  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "OLDER  tank-backup-ext    2026-10-15  hv1            3/3   192.0K  INCOMPLETE - missing: vm3  (not live now: vmOld)",
          "OLDER  tank-backup-ext    2026-10-15  hv2            2/2   192.0K  complete",
          "OLDER  tank-backup-ext    2026-11-01  hv1            3/3   192.0K  complete",
          "OLDER  tank-backup-ext    2026-11-01  hv2            2/2   192.0K  complete",
          "OLDER  tank-backup-int    2026-11-20  hv1            3/3   192.0K  complete",
          "NEWEST tank-backup-int    2026-11-20  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "",
          "8 set(s) older than the newest 1, using 1.5M:",
          "  tank-backup-ext/kvm/2026-10-01/hv1",
          "  tank-backup-ext/kvm/2026-10-01/hv2",
          "  tank-backup-int/kvm/2026-10-01/hv3",
          "  tank-backup-ext/kvm/2026-10-15/hv1",
          "  tank-backup-ext/kvm/2026-10-15/hv2",
          "  tank-backup-ext/kvm/2026-11-01/hv1",
          "  tank-backup-ext/kvm/2026-11-01/hv2",
          "  tank-backup-int/kvm/2026-11-20/hv1",
          "",
          "tank-backup-ext    6 set(s), 1.1M",
          "tank-backup-int    3 set(s), 576.0K",
          "",
          "keeping tank-backup-ext/kvm/2026-11-01/hv2: newest set for that host",
          "keeping tank-backup-int/kvm/2026-11-20/hv1: newest set for that host",
          "DELETING 6 set(s):",
          "  tank-backup-ext/kvm/2026-10-01/hv1: ok",
          "  tank-backup-ext/kvm/2026-10-01/hv2: ok",
          "  tank-backup-int/kvm/2026-10-01/hv3: ok",
          "  tank-backup-ext/kvm/2026-10-15/hv1: ok",
          "  tank-backup-ext/kvm/2026-10-15/hv2: ok",
          "  tank-backup-ext/kvm/2026-11-01/hv1: ok",
          "  tank-backup-ext/kvm/2026-10-01 (now empty): ok",
          "  tank-backup-ext/kvm/2026-10-15 (now empty): ok",
          "  tank-backup-int/kvm/2026-10-01 (now empty): ok"
        )
      )
      same(
        "delete ['--delete', '--keep', '1', '--yes'] busy='': zfs calls",
        r.calls,
        List(
          "destroy -r tank-backup-ext/kvm/2026-10-01/hv1",
          "destroy -r tank-backup-ext/kvm/2026-10-01/hv2",
          "destroy -r tank-backup-int/kvm/2026-10-01/hv3",
          "destroy -r tank-backup-ext/kvm/2026-10-15/hv1",
          "destroy -r tank-backup-ext/kvm/2026-10-15/hv2",
          "destroy -r tank-backup-ext/kvm/2026-11-01/hv1",
          "destroy tank-backup-ext/kvm/2026-10-01",
          "destroy tank-backup-ext/kvm/2026-10-15",
          "destroy tank-backup-int/kvm/2026-10-01"
        )
      )
    }
    locally {
      val r = run(
        List("--delete", "--yes"),
        FakeZfs(busy = Set("tank-backup-ext/kvm/2026-10-15/hv1"))
      )
      check(
        "delete ['--delete', '--yes'] busy='tank-backup-ext/kvm/2026-10-15/hv1': exit",
        r.code == 1,
        r.code.toString
      )
      same(
        "delete ['--delete', '--yes'] busy='tank-backup-ext/kvm/2026-10-15/hv1': output",
        r.out,
        List(
          "AGE    POOL               DATE        HOST           VMS     SIZE  STATUS",
          "-------------------------------------------------------------------------",
          "OLDER  tank-backup-ext    2026-10-01  hv1            3/3   192.0K  complete",
          "OLDER  tank-backup-ext    2026-10-01  hv2            2/2   192.0K  complete",
          "OLDER  tank-backup-int    2026-10-01  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "OLDER  tank-backup-ext    2026-10-15  hv1            3/3   192.0K  INCOMPLETE - missing: vm3  (not live now: vmOld)",
          "OLDER  tank-backup-ext    2026-10-15  hv2            2/2   192.0K  complete",
          "OLDER  tank-backup-ext    2026-11-01  hv1            3/3   192.0K  complete",
          "NEWEST tank-backup-ext    2026-11-01  hv2            2/2   192.0K  complete",
          "NEWEST tank-backup-int    2026-11-20  hv1            3/3   192.0K  complete",
          "NEWEST tank-backup-int    2026-11-20  hv3              1   192.0K  no live host to compare  (not live now: vmx)",
          "",
          "6 set(s) older than the newest 3, using 1.1M:",
          "  tank-backup-ext/kvm/2026-10-01/hv1",
          "  tank-backup-ext/kvm/2026-10-01/hv2",
          "  tank-backup-int/kvm/2026-10-01/hv3",
          "  tank-backup-ext/kvm/2026-10-15/hv1",
          "  tank-backup-ext/kvm/2026-10-15/hv2",
          "  tank-backup-ext/kvm/2026-11-01/hv1",
          "",
          "tank-backup-ext    6 set(s), 1.1M",
          "tank-backup-int    3 set(s), 576.0K",
          "",
          "DELETING 6 set(s):",
          "  tank-backup-ext/kvm/2026-10-01/hv1: ok",
          "  tank-backup-ext/kvm/2026-10-01/hv2: ok",
          "  tank-backup-int/kvm/2026-10-01/hv3: ok",
          "  tank-backup-ext/kvm/2026-10-15/hv1: FAILED",
          "    cannot destroy 'tank-backup-ext/kvm/2026-10-15/hv1': dataset is busy",
          "  tank-backup-ext/kvm/2026-10-15/hv2: ok",
          "  tank-backup-ext/kvm/2026-11-01/hv1: ok",
          "  tank-backup-ext/kvm/2026-10-01 (now empty): ok",
          "  tank-backup-int/kvm/2026-10-01 (now empty): ok"
        )
      )
      same(
        "delete ['--delete', '--yes'] busy='tank-backup-ext/kvm/2026-10-15/hv1': zfs calls",
        r.calls,
        List(
          "destroy -r tank-backup-ext/kvm/2026-10-01/hv1",
          "destroy -r tank-backup-ext/kvm/2026-10-01/hv2",
          "destroy -r tank-backup-int/kvm/2026-10-01/hv3",
          "destroy -r tank-backup-ext/kvm/2026-10-15/hv1",
          "destroy -r tank-backup-ext/kvm/2026-10-15/hv2",
          "destroy -r tank-backup-ext/kvm/2026-11-01/hv1",
          "destroy tank-backup-ext/kvm/2026-10-01",
          "destroy tank-backup-int/kvm/2026-10-01"
        )
      )
    }
    locally {
      val r = run(
        List("--delete", "--pool", "tank-backup-ext"),
        FakeZfs(busy = Set.empty[String])
      )
      check(
        "delete ['--delete', '--pool', 'tank-backup-ext'] busy='': exit",
        r.code == 0,
        r.code.toString
      )
      same(
        "delete ['--delete', '--pool', 'tank-backup-ext'] busy='': output",
        r.out,
        List(
          "AGE    POOL               DATE        HOST           VMS     SIZE  STATUS",
          "-------------------------------------------------------------------------",
          "OLDER  tank-backup-ext    2026-10-01  hv1            3/3   192.0K  complete",
          "OLDER  tank-backup-ext    2026-10-01  hv2            2/2   192.0K  complete",
          "OLDER  tank-backup-ext    2026-10-15  hv1            3/3   192.0K  INCOMPLETE - missing: vm3  (not live now: vmOld)",
          "NEWEST tank-backup-ext    2026-10-15  hv2            2/2   192.0K  complete",
          "NEWEST tank-backup-ext    2026-11-01  hv1            3/3   192.0K  complete",
          "NEWEST tank-backup-ext    2026-11-01  hv2            2/2   192.0K  complete",
          "",
          "3 set(s) older than the newest 3, using 576.0K:",
          "  tank-backup-ext/kvm/2026-10-01/hv1",
          "  tank-backup-ext/kvm/2026-10-01/hv2",
          "  tank-backup-ext/kvm/2026-10-15/hv1",
          "",
          "tank-backup-ext    6 set(s), 1.1M",
          "",
          "DRY RUN - would delete 3 set(s):",
          "  tank-backup-ext/kvm/2026-10-01/hv1: ok",
          "    would destroy tank-backup-ext/kvm/2026-10-01/hv1",
          "    would destroy tank-backup-ext/kvm/2026-10-01/hv1@snap1",
          "  tank-backup-ext/kvm/2026-10-01/hv2: ok",
          "    would destroy tank-backup-ext/kvm/2026-10-01/hv2",
          "    would destroy tank-backup-ext/kvm/2026-10-01/hv2@snap1",
          "  tank-backup-ext/kvm/2026-10-15/hv1: ok",
          "    would destroy tank-backup-ext/kvm/2026-10-15/hv1",
          "    would destroy tank-backup-ext/kvm/2026-10-15/hv1@snap1",
          "  tank-backup-ext/kvm/2026-10-01 would be removed too (empty afterwards)",
          "",
          "Dry run only. Re-run with --yes to destroy."
        )
      )
      same(
        "delete ['--delete', '--pool', 'tank-backup-ext'] busy='': zfs calls",
        r.calls,
        List(
          "destroy -r -n -v tank-backup-ext/kvm/2026-10-01/hv1",
          "destroy -r -n -v tank-backup-ext/kvm/2026-10-01/hv2",
          "destroy -r -n -v tank-backup-ext/kvm/2026-10-15/hv1"
        )
      )
    }

    // command line errors: usage on standard error, exit 2, nothing destroyed
    locally {
      val r = run(List("--yes"))
      check("bad ['--yes']: exit", r.code == 2, r.code.toString)
      check(
        "bad ['--yes']: message",
        r.err.lastOption
          .exists(_.contains("--yes only makes sense with --delete")),
        r.err.toString
      )
      check(
        "bad ['--yes']: nothing destroyed",
        r.calls.isEmpty && r.out.isEmpty
      )
    }
    locally {
      val r = run(List("--delete", "--input", "x"))
      check(
        "bad ['--delete', '--input', 'x']: exit",
        r.code == 2,
        r.code.toString
      )
      check(
        "bad ['--delete', '--input', 'x']: message",
        r.err.lastOption.exists(
          _.contains(
            "--delete works on the live pool; it cannot be combined with --input"
          )
        ),
        r.err.toString
      )
      check(
        "bad ['--delete', '--input', 'x']: nothing destroyed",
        r.calls.isEmpty && r.out.isEmpty
      )
    }
    locally {
      val r = run(List("--keep", "0"))
      check("bad ['--keep', '0']: exit", r.code == 2, r.code.toString)
      check(
        "bad ['--keep', '0']: message",
        r.err.lastOption.exists(_.contains("--keep must be at least 1")),
        r.err.toString
      )
      check(
        "bad ['--keep', '0']: nothing destroyed",
        r.calls.isEmpty && r.out.isEmpty
      )
    }
    locally {
      val r = run(List("--keep", "abc"))
      check("bad ['--keep', 'abc']: exit", r.code == 2, r.code.toString)
      check(
        "bad ['--keep', 'abc']: message",
        r.err.lastOption
          .exists(_.contains("--keep: invalid integer value: 'abc'")),
        r.err.toString
      )
      check(
        "bad ['--keep', 'abc']: nothing destroyed",
        r.calls.isEmpty && r.out.isEmpty
      )
    }
    locally {
      val r = run(List("--keep"))
      check("bad ['--keep']: exit", r.code == 2, r.code.toString)
      check(
        "bad ['--keep']: message",
        r.err.lastOption.exists(_.contains("--keep needs a value")),
        r.err.toString
      )
      check(
        "bad ['--keep']: nothing destroyed",
        r.calls.isEmpty && r.out.isEmpty
      )
    }
    locally {
      val r = run(List("--keep=2", "--bogus"))
      check("bad ['--keep=2', '--bogus']: exit", r.code == 2, r.code.toString)
      check(
        "bad ['--keep=2', '--bogus']: message",
        r.err.lastOption.exists(_.contains("unrecognized argument: --bogus")),
        r.err.toString
      )
      check(
        "bad ['--keep=2', '--bogus']: nothing destroyed",
        r.calls.isEmpty && r.out.isEmpty
      )
    }
    locally {
      val r = run(List("extra"))
      check("bad ['extra']: exit", r.code == 2, r.code.toString)
      check(
        "bad ['extra']: message",
        r.err.lastOption.exists(_.contains("unrecognized argument: extra")),
        r.err.toString
      )
      check(
        "bad ['extra']: nothing destroyed",
        r.calls.isEmpty && r.out.isEmpty
      )
    }

    // --flag=value, and --help
    locally {
      val a = run(List("--keep=1") ++ input)
      val b = run(List("--keep", "1") ++ input)
      same("--keep=1 is --keep 1", a.out, b.out)
      check("--keep=1 gives the same exit", a.code == 0 && b.code == 0)
    }
    locally {
      val r = run(List("--help"))
      check("--help: exit", r.code == 0)
      check(
        "--help: usage",
        r.out.headOption.exists(_.startsWith("Usage: orphera zfs-backup-sets"))
      )
    }

    // errors reading
    locally {
      val r = run(List("--input", dir.resolve("missing.txt").toString))
      check("missing input file: exit", r.code == 1, r.code.toString)
      check(
        "missing input file: message",
        r.err.exists(_.startsWith("error reading datasets:")),
        r.err.toString
      )
    }
    locally {
      val r =
        run(Nil, FakeZfs(listing = Left("zfs list failed (exit status 1)")))
      check("zfs list failing: exit", r.code == 1, r.code.toString)
      check(
        "zfs list failing: message",
        r.err == List(
          "error reading datasets: zfs list failed (exit status 1)"
        ),
        r.err.toString
      )
    }

    // a name that is not <pool>/kvm/<date>/<host> is never destroyed: a host
    // name with an "@" cannot arise from `zfs list` (snapshots are skipped), so
    // the guard is checked through a dataset named with a space-free odd host
    locally {
      val odd = List(
        "p\t1",
        "p/kvm\t1",
        "p/kvm/2026-01-01\t1",
        "p/kvm/2026-01-01/a\t1",
        "p/kvm/2026-01-02\t1",
        "p/kvm/2026-01-02/a\t1"
      )
      val z = FakeZfs(listing = Right(odd))
      val r = run(List("--delete", "--yes", "--keep", "1"), z)
      check("one host, two sets: exit", r.code == 0, r.code.toString)
      check(
        "one host, two sets: the older is destroyed, then its empty date",
        r.calls == List(
          "destroy -r p/kvm/2026-01-01/a",
          "destroy p/kvm/2026-01-01"
        ),
        r.calls.toString
      )
    }

    println(s"$passes passed, $failures failed")
    if failures > 0 then sys.exit(1)
