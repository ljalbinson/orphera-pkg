// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import scala.concurrent.duration.*

import orphera.common.*

import Fixed.*

/** ApplyDatabase: creates or drops the databases and the user of a MariaDB
  * server on this node, by running the `mariadb` client itself as root over the
  * unix socket with a fixed argument list and the SQL on its standard input: no
  * shell. It is its own policy operation, `apply-database`, since root on the
  * database server can read and change everything in it. The same as the Go
  * agent (`applydatabase.go`, `sqluser.go`); keep the two the same. The three
  * reads (`sql_exists`, `sql_login`, `sql_user`) are ObserveNode kinds. The
  * action EnsureUser makes a user with global privileges and no database of its
  * own, at each of its hosts.
  */
object TypedDatabase:

  /** A database, user, character set or collation name: letters, digits and
    * underscores, as the orchestrator checks it.
    */
  private val SqlWord = "^[A-Za-z0-9_]+$".r

  /** An address for a client to log in to: a name or an IPv4 address. */
  private val SqlAddress = "^[A-Za-z0-9][A-Za-z0-9.-]*$".r

  /** A host a user may connect from: `%`, or a name or address that may hold
    * `%`.
    */
  private val SqlHost = "^(%|[A-Za-z0-9][A-Za-z0-9._%-]*)$".r

  /** The privileges EnsureUser may grant: only these, never `ALL PRIVILEGES`
    * and never a grant option.
    */
  private val SqlPrivileges = Set(
    "USAGE",
    "SELECT",
    "PROCESS",
    "REPLICATION CLIENT",
    "REPLICATION SLAVE",
    "SHOW DATABASES",
    "SHOW VIEW"
  )

  /** A user with global privileges: what EnsureUser makes and `sql_user` reads.
    */
  private[agent] final case class SqlUserSpec(
      user: String,
      hosts: List[String],
      password: String,
      privileges: List[String]
  ):
    def validate(): Unit =
      needNames("user name", List(user))
      if hosts.isEmpty then fail("no host")
      hosts.foreach(h =>
        if !SqlHost.matches(h) then fail(s"not a valid host: '$h'")
      )
      if privileges.isEmpty then fail("no privileges")
      privileges.foreach(p =>
        if !SqlPrivileges.contains(p.toUpperCase) then
          fail(s"not a privilege this agent grants: '$p'")
      )
      if password.contains('\u0000') then fail("not a valid password")

    def privs: String = privileges.map(_.toUpperCase).mkString(", ")

  /** What runs the client (the checks replace it): the SQL on its standard
    * input, extra environment, its arguments, and what it printed with its exit
    * code.
    */
  @volatile private[agent] var mariadb
      : (FiniteDuration, String, Map[String, String], List[String]) => (
          String,
          Int
      ) =
    (timeout, stdin, env, args) =>
      execute("mariadb", args, timeout, env, mergeStderr = true, stdin)

  private def runMariadb(
      timeout: FiniteDuration,
      stdin: String,
      env: Map[String, String],
      args: List[String]
  ): String =
    val (out, code) = mariadb(timeout, stdin, env, args)
    if code != 0 then
      val said = out.trim
      val tail = if said.length > 2000 then said.takeRight(2000) else said
      fail(if tail.isEmpty then s"mariadb: exit status $code"
      else s"mariadb: $tail")
    out

  def describe(a: DatabaseAction): String = a.action match
    case DatabaseAction.Action.Ensure(x) =>
      s"ensure databases ${x.databases.mkString(",")}"
    case DatabaseAction.Action.Drop(x) =>
      s"drop databases ${x.databases.mkString(",")}"
    case DatabaseAction.Action.EnsureUser(x) => s"ensure user ${x.user}"
    case _                                   => "unknown action"

  def apply(actions: List[DatabaseAction]): ApplyReply =
    sequence(actions)(describe)(applyOne)

  private def needNames(what: String, names: Seq[String]): Unit =
    if names.isEmpty then fail(s"no $what")
    names.foreach(n =>
      if !SqlWord.matches(n) then fail(s"not a valid $what: '$n'")
    )

  /** Text as a MariaDB string between single quotes. */
  private def sqlString(s: String): String =
    "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'"

  private def applyOne(a: DatabaseAction): Unit = a.action match
    case DatabaseAction.Action.Ensure(e) =>
      needNames("database name", e.databases)
      needNames("user name", List(e.user))
      List(e.charset, e.collation).foreach(w =>
        if w.nonEmpty && !SqlWord.matches(w) then
          fail(s"not a character set or collation: '$w'")
      )
      if e.password.contains('\u0000') then fail("not a valid password")
      // A syntax error can quote the statement, password and all.
      try runMariadb(2.minutes, ensureSql(e), Map.empty, List("-N"))
      catch
        case f: ApplyFailure if e.password.nonEmpty =>
          fail(f.getMessage.replace(e.password, "***"))
    case DatabaseAction.Action.Drop(d) =>
      needNames("database name", d.databases)
      needNames("user name", List(d.user))
      runMariadb(2.minutes, dropSql(d), Map.empty, List("-N"))
    case DatabaseAction.Action.EnsureUser(x) =>
      val u =
        SqlUserSpec(x.user, x.hosts.toList, x.password, x.privileges.toList)
      u.validate()
      // A syntax error can quote the statement, password and all.
      try runMariadb(2.minutes, ensureUserSql(u), Map.empty, List("-N"))
      catch
        case f: ApplyFailure if u.password.nonEmpty =>
          fail(f.getMessage.replace(u.password, "***"))
    case _ => fail("an action this agent does not know")

  /** The statements that make the databases, the user and its grants; running
    * them again sets the password again.
    */
  private[agent] def ensureSql(e: EnsureDatabases): String =
    val settings =
      (if e.charset.isEmpty then ""
       else s" DEFAULT CHARACTER SET ${e.charset}") +
        (if e.collation.isEmpty then "" else s" DEFAULT COLLATE ${e.collation}")
    val user = s"'${e.user}'@'%'"
    val pw = sqlString(e.password)
    e.databases
      .map(d => s"CREATE DATABASE IF NOT EXISTS `$d`$settings;\n")
      .mkString +
      s"CREATE USER IF NOT EXISTS $user IDENTIFIED BY $pw;\n" +
      s"ALTER USER $user IDENTIFIED BY $pw;\n" +
      e.databases
        .map(d => s"GRANT ALL PRIVILEGES ON `$d`.* TO $user;\n")
        .mkString +
      "FLUSH PRIVILEGES;\n"

  /** The statements that make the user at each host, set its password and grant
    * the privileges on every database; running them again sets the password
    * again. Privileges are granted, never revoked.
    */
  private[agent] def ensureUserSql(u: SqlUserSpec): String =
    val pw = sqlString(u.password)
    u.hosts.map { h =>
      val acct = s"'${u.user}'@${sqlString(h)}"
      s"CREATE USER IF NOT EXISTS $acct IDENTIFIED BY $pw;\n" +
        s"ALTER USER $acct IDENTIFIED BY $pw;\n" +
        s"GRANT ${u.privs} ON *.* TO $acct;\n"
    }.mkString + "FLUSH PRIVILEGES;\n"

  private[agent] def dropSql(d: DropDatabases): String =
    d.databases.map(n => s"DROP DATABASE IF EXISTS `$n`;\n").mkString +
      s"DROP USER IF EXISTS '${d.user}'@'%';\n" +
      "FLUSH PRIVILEGES;\n"

  /** Whether any of the databases (comma separated) or the user exists, as root
    * over the unix socket. A server that cannot be queried is an error of the
    * item, not "no".
    */
  def observeExists(databases: String, user: String): Map[String, String] =
    val names = databases.split(",", -1).toList
    needNames("database name", names)
    needNames("user name", List(user))
    val sql =
      "SELECT 1 FROM information_schema.SCHEMATA WHERE SCHEMA_NAME IN (" +
        names.map(n => s"'$n'").mkString(",") +
        s") UNION SELECT 1 FROM mysql.user WHERE User='$user';\n"
    val out = runMariadb(20.seconds, sql, Map.empty, List("-N"))
    Map("exists" -> (if out.trim.nonEmpty then "yes" else "no"))

  /** Whether a real login as the user, with the password, through the address
    * reaches every one of the databases. A login that fails is "no", not an
    * error: it is how a password still to be set looks.
    */
  def observeLogin(
      via: String,
      args: scala.collection.Map[String, String]
  ): Map[String, String] =
    if !SqlAddress.matches(via) then fail(s"not an address: '$via'")
    val user = args.getOrElse("user", "")
    needNames("user name", List(user))
    val names = args.getOrElse("databases", "").split(",", -1).toList
    needNames("database name", names)
    val env = Map("MYSQL_PWD" -> args.getOrElse("password", ""))
    val ok = names.forall(d =>
      try
        runMariadb(
          30.seconds,
          "",
          env,
          List(
            "-N",
            "--connect-timeout=10",
            "-h",
            via,
            "-u",
            user,
            d,
            "-e",
            "SELECT 1"
          )
        )
        true
      catch case _: ApplyFailure => false
    )
    Map("login" -> (if ok then "yes" else "no"))

  /** The privileges a SHOW GRANTS output gives on all databases, or None when
    * it has no such line.
    */
  private[agent] def globalPrivileges(out: String): Option[Set[String]] =
    out.linesIterator.map(_.trim).collectFirst {
      case line
          if line.startsWith("GRANT ") &&
            line.indexOf(" ON *.* TO ") >= "GRANT ".length =>
        line
          .substring("GRANT ".length, line.indexOf(" ON *.* TO "))
          .split(",")
          .map(_.trim.toUpperCase)
          .toSet
    }

  /** Why the user is not as asked, or None when it exists at every host with
    * the password and at least the privileges. A server that cannot be queried
    * is an error, not a reason.
    */
  private def whyNotUser(u: SqlUserSpec): Option[String] =
    def atHost(h: String): Option[String] =
      val sql =
        s"SELECT COUNT(*) FROM mysql.user WHERE User='${u.user}' AND Host=${sqlString(h)} " +
          s"AND Password=PASSWORD(${sqlString(u.password)});\n"
      val out =
        try runMariadb(20.seconds, sql, Map.empty, List("-N"))
        catch
          case f: ApplyFailure if u.password.nonEmpty =>
            fail(f.getMessage.replace(u.password, "***"))
      if out.trim != "1" then
        Some(s"'${u.user}'@'$h' is not there with this password")
      else
        val grants = runMariadb(
          20.seconds,
          s"SHOW GRANTS FOR '${u.user}'@${sqlString(h)};\n",
          Map.empty,
          List("-N")
        )
        globalPrivileges(grants) match
          case None =>
            Some(s"'${u.user}'@'$h' has no grants on all databases")
          case Some(have) if have.contains("ALL PRIVILEGES") => None
          case Some(have)                                    =>
            u.privileges
              .find(p =>
                !have.contains(p.toUpperCase) && p.toUpperCase != "USAGE"
              )
              .map(p => s"'${u.user}'@'$h' lacks ${p.toUpperCase}")
    u.hosts.iterator.map(atHost).collectFirst { case Some(why) => why }

  /** The observe kind `sql_user`: target the user; args hosts and privileges
    * (one per line) and password. Answers ok yes or no, and why.
    */
  def observeUser(
      user: String,
      args: scala.collection.Map[String, String]
  ): Map[String, String] =
    def lines(name: String): List[String] =
      args.getOrElse(name, "").split("\n").toList.filter(_.nonEmpty)
    val u = SqlUserSpec(
      user,
      lines("hosts"),
      args.getOrElse("password", ""),
      lines("privileges")
    )
    u.validate()
    whyNotUser(u) match
      case None      => Map("ok" -> "yes", "why" -> "")
      case Some(why) => Map("ok" -> "no", "why" -> why)
