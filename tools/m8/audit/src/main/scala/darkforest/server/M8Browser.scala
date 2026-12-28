package darkforest.server

import cats.effect.{ExitCode, IO, IOApp}
import cats.syntax.all.*

import java.io.{ByteArrayOutputStream, File}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, LinkOption, Paths}
import java.sql.{Connection, DriverManager}
import java.util.concurrent.TimeUnit
import scala.util.Try
import scala.util.control.NonFatal

/**
 * M8 lane K — [M8-LIVE-READ-ONLY-FOREST] synthetic-only private UI integration check.
 *
 * FOREGROUND JVM child of the guarded fixture driver (never run by anyone else):
 *
 *   java -cp <m8Audit Runtime/fullClasspath> darkforest.server.M8Browser
 *
 * CONTRACT (fail closed; inputs via STDIN only, never argv):
 *
 *  - env (validated, never echoed): M8_AUDIT=fixture; DF_PG_URL matching
 *    jdbc:postgresql://127.0.0.1:<port>/darkforest; DF_PG_USER=darkforest;
 *    DF_PG_PASSWORD nonempty bounded; NODE_HOME optional (absolute + executable
 *    bin/node), else PATH "node".
 *  - stdin: ONE bounded (<= 8 MiB) JSON object, EXACTLY the keys
 *    {mode:"fixture", workspace:<exact absolute path>, events:[Mirror observer
 *    events], expected:[{id:<bare uuid>, parent:<bare uuid>|null}, ...]}.
 *    Events are the delivered tools/m8/feed Mirror shape
 *    {id, node:"canvas:<uuid>", t, kind, data}; parent links are read ONLY from
 *    canonical create/link data.parent; every expected id must be covered and
 *    every claimed parent must agree exactly. ANY deviation => stage "input".
 *  - Flow: provision the disposable fixture PG ONLY (private_auth.sessions
 *    digest row + ONE mirror Read grant, deleted on teardown) => start the
 *    private runtime via the SINGLE seam PrivateMain.allResources (readonly,
 *    https://forest.invalid, canvas https://canvas.invalid, fixture PG target,
 *    loopback, ephemeral port, assetRoot <root>/browser/web) with a SEPARATE
 *    ephemeral strong synthetic ingest token (SessionTokens.newToken(), passed
 *    to the runtime AND to the browser child via the bounded stdin JSON ONLY —
 *    never argv, never logged, never into the page context) => spawn
 *    `node tools/m8/audit/browser.mjs` foreground (payload via its stdin; stderr
 *    discarded) => report.
 *  - stdout: EXACTLY ONE JSON object and NOTHING else:
 *      success: {"checks":12}  (all twelve checks required and passed)
 *      failure: {"stage":"..."} (closed vocabulary: the top-level stages
 *              usage|env|input|workspace|assets|launch|provision|browser|
 *              counts|internal, OR the first failed m8- check id, OR its
 *              closed diagnostic stage: m8-list-toggle|m8-list-empty|
 *              m8-list-missing|m8-list-level|m8-list-extra|m8-link-click|
 *              m8-link-target|m8-zoom-value|m8-add-http|m8-archive-http|
 *              m8-archive-hide|m8-archive-restore)
 *    exit 0 on success, 1 on any failure. No secret/token/cookie/URL/path/env
 *    value is ever logged; no screenshots.
 */
object M8Browser extends IOApp:

  private val Stages =
    Set("usage", "env", "input", "workspace", "assets", "launch", "provision",
      "browser", "counts", "internal")

  /** The fixed check inventory; a failure stages with the FIRST failed id. */
  private val CheckIds: Set[String] = Set(
    "m8-readonly-bootstrap", "m8-connected", "m8-no-picker", "m8-no-write-controls",
    "m8-list-nested", "m8-deep-child-link", "m8-parent-nav",
    "m8-live-add", "m8-leaf-link", "m8-live-archive",
    "m8-zoom", "m8-unauth-no-fallback",
    // Closed diagnostic stages (browser.mjs refinements of the base ids).
    "m8-list-toggle", "m8-list-empty", "m8-list-missing", "m8-list-level",
    "m8-list-extra", "m8-link-click", "m8-link-target", "m8-zoom-value",
    "m8-add-http", "m8-archive-http", "m8-archive-hide", "m8-archive-restore")

  private val CheckCount = 12

  private val BareUuid = """^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$""".r

  private val MaxStdinBytes = 8 * 1024 * 1024
  private val MaxSummaryBytes = 4096
  private val BrowserTimeoutSeconds = 240L
  private val SessionTtlSeconds = 1800L
  private val SyntheticActor = "m8.synthetic.viewer"
  private val CookieName = "df_session"

  /** ONE closed JSON line on stdout; fixed tokens only — nothing user-controlled. */
  private def stageOut(stage: String): IO[ExitCode] =
    val safe = if Stages.contains(stage) || CheckIds.contains(stage) then stage else "internal"
    IO(println(ujson.Obj("stage" -> safe).render())) *> IO.pure(ExitCode.Error)

  def run(args: List[String]): IO[ExitCode] =
    if args.nonEmpty then stageOut("usage") else pipeline

  private def pipeline: IO[ExitCode] =
    readEnv.flatMap {
      case Left(_) => stageOut("env")
      case Right((pgUrl, pgUser, pgPassword)) =>
        readStdin().flatMap { input =>
          parseInput(input) match
            case Left(_) => stageOut("input")
            case Right((workspace, expected)) =>
              projectRoot().flatMap {
                case Left(_) => stageOut("workspace")
                case Right(root) =>
                  assetRootCheck(root).flatMap {
                    case Left(_) => stageOut("assets")
                    case Right(assetRoot) =>
                      resolveNode().flatMap {
                        case Left(_) => stageOut("launch")
                        case Right(nodeBin) =>
                          browserScript(root).flatMap {
                            case Left(_) => stageOut("launch")
                            case Right(script) =>
                              val token = SessionTokens.newToken()
                              val digest = SessionTokens.sha256Hex(token)
                              // SEPARATE ephemeral strong synthetic ingest token:
                              // the runtime's mirror-ingest bearer ONLY (never the
                              // session cookie; stdin to the child only).
                              val ingestToken = SessionTokens.newToken()
                              withProvision(pgUrl, pgUser, pgPassword, digest) {
                                PrivateMain
                                  .allResources(
                                    readonlyConfig(workspace, pgUrl, pgUser, assetRoot),
                                    pgPassword, Some(ingestToken))
                                  .use { port =>
                                    runBrowser(nodeBin, script, root, port, token, ingestToken,
                                      expected)
                                  }
                              }
                          }
                      }
                  }
              }
        }
    }

  // ---------------------------------------------------------------- environment

  private def readEnv: IO[Either[String, (String, String, String)]] = IO {
    val env = sys.env
    if env.get("M8_AUDIT") != Some("fixture") then Left("env")
    else if !env.getOrElse("DF_PG_URL", "")
        .matches("""jdbc:postgresql://127\.0\.0\.1:[0-9]{1,5}/darkforest""")
    then Left("env")
    else if env.get("DF_PG_USER") != Some("darkforest") then Left("env")
    else
      val password = env.getOrElse("DF_PG_PASSWORD", "")
      if password.isEmpty || password.length > 4096 then Left("env")
      else Right((env("DF_PG_URL"), env("DF_PG_USER"), password))
  }

  // ---------------------------------------------------------------- stdin input

  private def readStdin(): IO[String] = IO.blocking {
    val in = System.in
    val out = new ByteArrayOutputStream()
    val chunk = new Array[Byte](8192)
    var count = in.read(chunk)
    while count > 0 && out.size() <= MaxStdinBytes do
      out.write(chunk, 0, count)
      count = in.read(chunk)
    if out.size() > MaxStdinBytes then throw new IllegalArgumentException("oversized")
    new String(out.toByteArray, StandardCharsets.UTF_8)
  }

  private def parseInput(text: String): Either[String, (String, List[(String, Option[String])])] =
    Try(ujson.read(text)) match
      case scala.util.Success(root: ujson.Obj) =>
        val fields = root.value
        if fields.keySet != Set("mode", "workspace", "events", "expected") then Left("input")
        else if fields.get("mode").flatMap(_.strOpt) != Some("fixture") then Left("input")
        else
          for
            workspace <- fields.get("workspace").flatMap(_.strOpt)
              .filter(isExactAbsolutePath).toRight("input")
            claims <- parseMirrorEvents(fields.get("events"))
            expected <- parseExpected(fields.get("expected"), claims)
          yield (workspace, expected)
      case _ => Left("input")

  /** Canonical conversation id from a Mirror `node` value, or None (inert). */
  private def nodeUuid(value: Option[String]): Option[String] =
    value.flatMap { node =>
      if node.startsWith("canvas:") then Some(node.drop(7)).filter(BareUuid.matches)
      else Some(node).filter(BareUuid.matches)
    }

  /** Canonical parent from a create/link `data.parent` value. */
  private def dataParent(value: Option[ujson.Value]): Either[String, Option[String]] =
    value match
      case None => Right(None)
      case Some(ujson.Null) => Right(None)
      case Some(other) =>
        other.strOpt match
          case Some(parent) if parent.startsWith("canvas:") && BareUuid.matches(parent.drop(7)) =>
            Right(Some(parent.drop(7)))
          case Some(parent) if BareUuid.matches(parent) => Right(Some(parent))
          case _ => Left("input")

  /**
   * Per-conversation parent claims from the Mirror observer events. `link`
   * events MUST carry a canonical data.parent; `create` events carry an
   * optional parent (absent = root claim None); all other kinds are coverage
   * only. Latest claim per node wins by strictly greater `t` (ties: later
   * index). Events lacking id/node/t/kind fail closed.
   */
  private def parseMirrorEvents(
      value: Option[ujson.Value],
  ): Either[String, Map[String, (Double, Option[String])]] =
    value match
      case Some(arr: ujson.Arr) =>
        arr.value.toList.foldLeft(
          Right(Map.empty[String, (Double, Option[String])])
            : Either[String, Map[String, (Double, Option[String])]]) { (acc, item) =>
          for
            claims <- acc
            claim <- mirrorClaim(item)
          yield claim match
            case None => claims
            case Some((uuid, t, parent)) =>
              // Per-node times strictly advance (Mirror invariant); a claim
              // never moves backwards.
              claims.get(uuid) match
                case Some((existingT, _)) if existingT > t => claims
                case _ => claims + (uuid -> (t, parent))
        }
      case _ => Left("input")

  private def mirrorClaim(item: ujson.Value): Either[String, Option[(String, Double, Option[String])]] =
    item match
      case obj: ujson.Obj =>
        val fields = obj.value
        val id = fields.get("id").flatMap(_.strOpt).filter(_.nonEmpty)
        val t = fields.get("t").flatMap(_.numOpt)
        val kind = fields.get("kind").flatMap(_.strOpt)
        if id.isEmpty || t.isEmpty || kind.isEmpty then Left("input")
        else
          nodeUuid(fields.get("node").flatMap(_.strOpt)) match
            case None => Right(None) // inert: no canonical id attested
            case Some(uuid) =>
              kind match
                case Some("link") =>
                  dataParent(fields.get("data").flatMap {
                    case d: ujson.Obj => Some(d.value.get("parent"))
                    case _ => None
                  }.flatten).flatMap {
                    case Some(parent) => Right(Some((uuid, t.get, Some(parent))))
                    case None => Left("input") // a link event without a canonical parent
                  }
                case Some("create") =>
                  dataParent(fields.get("data").flatMap {
                    case d: ujson.Obj => Some(d.value.get("parent"))
                    case _ => None
                  }.flatten).map(parent => Some((uuid, t.get, parent)))
                case _ => Right(None) // metadata/status: coverage only
      case _ => Left("input")

  private def parseExpected(
      value: Option[ujson.Value],
      claims: Map[String, (Double, Option[String])],
  ): Either[String, List[(String, Option[String])]] =
    value match
      case Some(arr: ujson.Arr) if arr.value.nonEmpty =>
        val parsed = arr.value.toList.traverse {
          case obj: ujson.Obj if obj.value.keySet == Set("id", "parent") =>
            for
              id <- obj.value.get("id").flatMap(_.strOpt).filter(BareUuid.matches).toRight("input")
              parent <- obj.value.get("parent") match
                case Some(ujson.Null) => Right(None)
                case Some(other) => other.strOpt.filter(BareUuid.matches).map(Some(_)).toRight("input")
                case None => Left("input")
            yield (id, parent)
          case _ => Left("input")
        }
        parsed.flatMap { list =>
          val byId = list.map { case (id, parent) => id -> parent }.toMap
          if byId.size != list.size then Left("input") // duplicate ids
          else if !list.forall { case (id, parent) =>
            // Coverage is REQUIRED; a claimed parent must agree EXACTLY; a
            // claimed root must agree with an expected root; an unclaimed id
            // may only be an expected root.
            val covered = claims.contains(id)
            claims.get(id) match
              case Some((_, Some(claimed))) => covered && parent == Some(claimed)
              case Some((_, None)) => covered && parent.isEmpty
              // An id with NO attesting create/link event is NEVER covered —
              // coverage is required (fail closed, never vacuously true).
              case None => false
          } then Left("input")
          else if !acyclic(list, byId) then Left("input")
          else if depths(list, byId).exists(_._2 > 40) then Left("input")
          else Right(list)
        }
      case _ => Left("input")

  private def acyclic(
      list: List[(String, Option[String])],
      byId: Map[String, Option[String]],
  ): Boolean =
    list.forall { case (id, _) =>
      var current = byId(id)
      val seen = scala.collection.mutable.Set.empty[String]
      var steps = 0
      var ok = true
      while current.isDefined && ok do
        val node = current.get
        if !byId.contains(node) || seen.contains(node) || steps > 64 then ok = false
        else
          seen.add(node)
          current = byId(node)
          steps += 1
      ok
    }

  private def depths(
      list: List[(String, Option[String])],
      byId: Map[String, Option[String]],
  ): List[(String, Int)] =
    val memo = scala.collection.mutable.Map.empty[String, Int]
    def depth(id: String): Int =
      memo.getOrElseUpdate(id, byId(id) match
        case None => 0
        case Some(parent) => depth(parent) + 1)
    list.map { case (id, _) => (id, depth(id)) }

  private def isExactAbsolutePath(value: String): Boolean =
    value.nonEmpty && value.startsWith("/") &&
      !value.exists(c => c.isWhitespace || c.isControl) &&
      value.split("/", -1).toList.drop(1).forall(segment =>
        segment.nonEmpty && segment != "." && segment != "..")

  // ---------------------------------------------------------------- paths / node

  private def projectRoot(): IO[Either[String, java.nio.file.Path]] = IO {
    val root = Paths.get("").toAbsolutePath
    if Files.isDirectory(root) then Right(root) else Left("workspace")
  }

  private def assetRootCheck(root: java.nio.file.Path): IO[Either[String, java.nio.file.Path]] = IO {
    val assets = root.resolve("browser").resolve("web")
    if Files.isDirectory(assets) then Right(assets) else Left("assets")
  }

  private def browserScript(root: java.nio.file.Path): IO[Either[String, File]] = IO {
    val script = root.resolve("tools").resolve("m8").resolve("audit")
      .resolve("browser.mjs").toFile
    if script.isFile then Right(script) else Left("launch")
  }

  private def resolveNode(): IO[Either[String, String]] = IO {
    val nodeHome = sys.env.get("NODE_HOME").map(_.trim).filter(_.nonEmpty)
    nodeHome match
      case None => Right("node")
      case Some(home) =>
        val candidate = Paths.get(home).resolve("bin").resolve("node")
        if home.startsWith("/") &&
            Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS) &&
            candidate.toFile.canExecute then Right(candidate.toString)
        else Left("launch")
  }

  // ---------------------------------------------------------------- config

  private def readonlyConfig(
      workspace: String,
      pgUrl: String,
      pgUser: String,
      assetRoot: java.nio.file.Path,
  ): PrivateConfig =
    PrivateConfig.fromEnv(Map(
      "DF_PRIVATE_MODE" -> "readonly",
      "DF_PRIVATE_ORIGIN" -> "https://forest.invalid",
      "DF_PRIVATE_CANVAS_ORIGIN" -> "https://canvas.invalid",
      "DF_PRIVATE_WORKSPACE" -> workspace,
    )) match
      case Right(config) =>
        config.copy(
          pgUrl = pgUrl,
          pgUser = pgUser,
          bindHost = "127.0.0.1",
          port = 0,
          assetRoot = assetRoot,
        )
      case Left(_) => throw new IllegalStateException("env")

  // ---------------------------------------------------------------- provisioning

  /**
   * Synthetic fixture rows ONLY (one bounded JDBC connection; disposable PG):
   * private_auth.sessions (CREATE IF NOT MISSING) + ONE digest row + ONE mirror
   * Read grant; teardown deletes exactly those rows. The password is used ONLY
   * here and in PrivateMain.allResources; never logged.
   */
  private def withProvision(
      pgUrl: String,
      pgUser: String,
      pgPassword: String,
      digest: String,
  )(action: IO[ExitCode]): IO[ExitCode] =
    IO.blocking(openConnection(pgUrl, pgUser, pgPassword)).attempt.flatMap {
      case Left(_) => stageOut("provision")
      case Right(connection) =>
        provision(connection, digest).attempt.flatMap {
          case Left(_) =>
            IO.blocking(closeQuietly(connection)) *> stageOut("provision")
          case Right(_) =>
            action
              .handleErrorWith(_ => IO.blocking(closeQuietly(connection)) *> stageOut("internal"))
              .flatMap { exit =>
                IO.blocking {
                  cleanup(connection, digest)
                  closeQuietly(connection)
                }.handleErrorWith(_ => IO.unit).as(exit)
              }
        }
    }

  private def openConnection(pgUrl: String, pgUser: String, pgPassword: String): Connection =
    DriverManager.setLoginTimeout(10)
    val connection = DriverManager.getConnection(pgUrl, pgUser, pgPassword)
    connection.setAutoCommit(false)
    connection

  private def provision(connection: Connection, digest: String): IO[Unit] = IO.blocking {
    val statement = connection.createStatement()
    try
      statement.executeUpdate("CREATE SCHEMA IF NOT EXISTS private_auth")
      statement.executeUpdate(
        """CREATE TABLE IF NOT EXISTS private_auth.sessions (
          |  token_digest TEXT PRIMARY KEY,
          |  actor TEXT NOT NULL,
          |  expires_at TIMESTAMPTZ NOT NULL,
          |  revoked_at TIMESTAMPTZ
          |)""".stripMargin)
    finally statement.close()
    val sessionInsert = connection.prepareStatement(
      "INSERT INTO private_auth.sessions (token_digest, actor, expires_at, revoked_at) " +
        s"VALUES (?, ?, NOW() + INTERVAL '$SessionTtlSeconds seconds', NULL)")
    try
      sessionInsert.setString(1, digest)
      sessionInsert.setString(2, SyntheticActor)
      sessionInsert.executeUpdate()
    finally sessionInsert.close()
    // The mirror Read grant ONLY (the forest id stays "main"; no "main"
    // workspace grant is ever inserted).
    val grantInsert = connection.prepareStatement(
      "INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission) " +
        "VALUES ('main', ?, 'mirror', 'Read') ON CONFLICT DO NOTHING")
    try
      grantInsert.setString(1, SyntheticActor)
      grantInsert.executeUpdate()
    finally grantInsert.close()
    connection.commit()
  }

  private def cleanup(connection: Connection, digest: String): Unit =
    val sessionDelete = connection.prepareStatement(
      "DELETE FROM private_auth.sessions WHERE token_digest = ?")
    try
      sessionDelete.setString(1, digest)
      sessionDelete.executeUpdate()
    finally sessionDelete.close()
    val grantDelete = connection.prepareStatement(
      "DELETE FROM membership_grants WHERE forest_id = 'main' AND actor_id = ?")
    try
      grantDelete.setString(1, SyntheticActor)
      grantDelete.executeUpdate()
    finally grantDelete.close()
    connection.commit()

  private def closeQuietly(connection: Connection): Unit =
    try connection.close()
    catch case NonFatal(_) => ()

  // ---------------------------------------------------------------- browser child

  /**
   * Foreground node child; the payload (ephemeral port + synthetic cookie ONLY)
   * rides its stdin, never argv; stderr is discarded. Every exit path destroys
   * the child (timeout, error, completion). The child reports {"checks":12} on
   * success or {"stage":"<first failed check id>"} on failure; anything else is
   * stage "browser".
   */
  private def runBrowser(
      nodeBin: String,
      script: File,
      root: java.nio.file.Path,
      port: Int,
      token: String,
      ingestToken: String,
      expected: List[(String, Option[String])],
  ): IO[ExitCode] =
    val payload = ujson.Obj(
      "serverPort" -> port,
      "cookieName" -> CookieName,
      "cookieValue" -> token,
      "ingestToken" -> ingestToken,
      "canvasOrigin" -> "https://canvas.invalid",
      "expected" -> ujson.Arr(expected.map { case (id, parent) =>
        ujson.Obj(
          "id" -> id,
          "parent" -> parent.fold(ujson.Null: ujson.Value)(ujson.Str(_)),
        )
      }*),
    ).render()
    IO.blocking(spawn(nodeBin, script, root, payload)).attempt.flatMap {
      case Left(_) => stageOut("launch")
      case Right(process) =>
        // waitFor FIRST (the child emits <= 1 short line; the pipe buffer holds
        // it), then the bounded read; the timeout path kills AND reaps.
        val childPipeline = for
          finished <- IO.blocking(process.waitFor(BrowserTimeoutSeconds, TimeUnit.SECONDS))
          _ <- IO.blocking {
            if !finished then
              process.destroyForcibly()
              process.waitFor(BrowserTimeoutSeconds, TimeUnit.SECONDS)
          }
          output <- IO.blocking(readBounded(process.getInputStream))
          exit <-
            if !finished then stageOut("browser")
            else summarize(output, process.exitValue())
        yield exit
        childPipeline
          .handleErrorWith(_ => stageOut("internal"))
          .guarantee(IO.blocking {
            process.destroyForcibly()
            process.waitFor(BrowserTimeoutSeconds, TimeUnit.SECONDS)
          })
    }

  private def spawn(nodeBin: String, script: File, root: java.nio.file.Path, payload: String)
      : Process =
    val builder = new ProcessBuilder(nodeBin, script.getAbsolutePath)
    builder.directory(root.toFile)
    val env = builder.environment()
    env.clear()
    env.put("LANG", "C.UTF-8")
    env.put("DF_NO_GIT", "1")
    env.put("M8_AUDIT", "fixture")
    sys.env.get("PATH").foreach(value => env.put("PATH", value))
    sys.env.get("HOME").foreach(value => env.put("HOME", value))
    sys.env.get("TMPDIR").foreach(value => env.put("TMPDIR", value))
    builder.redirectError(ProcessBuilder.Redirect.DISCARD)
    val process = builder.start()
    val out = process.getOutputStream
    try
      out.write(payload.getBytes(StandardCharsets.UTF_8))
      out.flush()
    finally out.close()
    process

  private def readBounded(in: java.io.InputStream): String =
    val captured = new ByteArrayOutputStream()
    val chunk = new Array[Byte](4096)
    var count = in.read(chunk)
    while count > 0 && captured.size() <= MaxSummaryBytes do
      captured.write(chunk, 0, count)
      count = in.read(chunk)
    new String(captured.toByteArray, StandardCharsets.UTF_8)

  // ---------------------------------------------------------------- report

  /** rc != 0: honour a valid child stage id, else "browser". rc == 0: require
   *  EXACTLY {"checks":12}; anything else is "browser". */
  private def summarize(text: String, rc: Int): IO[ExitCode] =
    val parsed = Try(ujson.read(text)).toOption
    val childStage = parsed match
      case Some(obj: ujson.Obj) if obj.value.keySet == Set("stage") =>
        obj.value.get("stage").flatMap(_.strOpt)
          .filter(stage => CheckIds.contains(stage) || stage == "internal")
      case _ => None
    if rc != 0 then stageOut(childStage.getOrElse("browser"))
    else
      parsed match
        case Some(obj: ujson.Obj) if obj.value.keySet == Set("checks") =>
          obj.value.get("checks").flatMap(_.numOpt) match
            case Some(n) if n == CheckCount.toDouble =>
              IO(println(ujson.Obj("checks" -> CheckCount).render())) *> IO.pure(ExitCode.Success)
            case _ => stageOut("browser")
        case _ => stageOut("browser")

end M8Browser