package darkforest.server

import cats.effect.{ExitCode, IO, IOApp, Ref, Resource}
import cats.effect.std.Semaphore
import cats.syntax.all.*
import darkforest.core.{
  ActorId, Command, CommandId, ConversationId, ForestId, Intent, NodeId, Reply, ResolveResult,
  WindowDetail, WindowDirection, WindowLayout, WindowNode, WindowPage, WindowRequest,
}
import darkforest.core.ingest.Validate
import darkforest.postgres.{Migrations, PgStore}
import fs2.Stream
import fs2.concurrent.SignallingRef
import org.http4s.{Header, Headers, HttpVersion, Method, Request, Status, Uri}
import org.typelevel.ci.CIString

import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, CodingErrorAction, StandardCharsets}
import java.nio.file.{Files, LinkOption, Paths}
import java.security.SecureRandom
import java.sql.DriverManager

/**
 * M8 lane-I AUDIT CHILD — standalone foreground parity audit for the private run-owned
 * PostgreSQL mirror ([M8-LIVE-READ-ONLY-FOREST]).
 *
 * STATIC DRAFT: nothing here was executed, built or verified by this lane; the M8 coordinator
 * exclusively owns all gates after freeze. This is the ONLY file lane I owns; the sbt project
 * wiring (`tools/m8/audit`, non-product, `dependsOn(server)`, main class
 * `darkforest.server.M8Audit`) belongs to the build owner (see the lane-I freeze note).
 *
 * FLOW (every step fail-closed; the ONLY output is ONE closed JSON on stdout, nothing else):
 *  1. ONE bounded strict-UTF-8 stdin envelope {mode, workspace, events, expected} —
 *     <= 512 expected entries (closed id/parent set, cycle-safe depths), <= 100000 events fed
 *     to the boundary in <= 100-event batches (lane-A parity);
 *  2. guarded env BEFORE any DB I/O: M8_AUDIT == mode; DF_PG_URL exactly
 *     jdbc:postgresql://127.0.0.1:<port>/darkforest; DF_PG_USER == darkforest;
 *     DF_PG_PASSWORD present/bounded (guard-provided; never echoed); guard pointers
 *     target/verification/pg.run|pg.env regular non-symlink (stat only, never read);
 *  3. REFUSE a non-empty DB (zero public tables; NEVER reset/drop/truncate — teardown belongs
 *     to the guarded lifecycle, so the DB is always left committed for the synthetic UI
 *     phase); REAL migrations verified EXACT (Migrations.Versions), drift fails closed; ONE
 *     transaction inserts EXACTLY forest `main`, workspace `mirror`, verifier `Read` grant;
 *  4. store via the lane-C contract PgStore.createForMirror(url, user, password, 2, workspace)
 *     (positional; no seed) behind PrivateStoreFence(PrivateMode.Readonly);
 *  5. REAL ServerIngest.boundary + ServerDeps driven IN PROCESS (no listener) under a random
 *     bearer: 401 wrong/missing/cookie-only; 204 batches; 204 replay with unchanged head;
 *     bounded window traversal matching ALL expected ids/parent edges/depths; REAL M2 link
 *     verification per page (M2SnapshotPartition: equal size, no duplicates, every record's
 *     linkConversation.orElse(conversation) == its own canvas id) incl. a clipped deep-anchor
 *     probe; ungranted actor zero-leak; revoke/regrant recovery; write + topology refusal;
 *     close/reopen persistence;
 *  6. EXACTLY ONE flat count JSON {nodes, edges, maxDepth, links, replay, restart, denied,
 *     recovered, clipped} (links == nodes incl. ROOT; positive on success), else EXACTLY ONE
 *     {"stage": "<closed>"} + exit 1. No logs/ids/bodies/credentials/env values, ever.
 *
 * CLOSED STAGES: usage, mode-env, db-env, guard, workspace, input, database, store, ingest,
 *   auth, anonymous, replay, restart, window, depth, links, ungranted, revoke, recovery,
 *   writes, internal (a strict subset of the lane-J driver's closed set).
 *
 * KEY CONTRACT FACTS (statically verified; details in the lane-I freeze note): the lane-C
 * mirror store nests canvas nodes for real and maps the raw workspace to the registered
 * `mirror` id ONLY on exact equality with the configured absolute path (the feed stamps the
 * same path); window depth is root 0 (WindowEngine.path excludes the node); the driver
 * allowlists the guarded PG env to this child and pins links == nodes, maxDepth == expected
 * depth, all counts positive.
 */
object M8Audit extends IOApp:

  // ------------------------------------------------------------------ pinned constants

  /** The fixed forest, DB workspace and internal actors (synthetic; NEVER real identities). */
  private val Forest: String = "main"
  private val MirrorWorkspace: String = "mirror"
  private val VerifierActor: String = "m8-audit-verifier"
  private val OutsiderActor: String = "m8-audit-outsider"

  /** C contract lane count for `createForMirror` (bounded 1..16; 2 pinned by the assignment). */
  private val MirrorLanes: Int = 2

  /** Input bounds (fail closed; never silently truncated). */
  private val MaxInputBytes: Int = 32 * 1024 * 1024
  private val MaxEvents: Int = 100000
  private val BatchLimit: Int = 100 // lane-A mirror BATCH_LIMIT parity — SMALL batches
  private val MaxExpected: Int = 512 // "strictly max 512 visible expected"
  private val MaxWorkspaceChars: Int = 4096
  private val MaxPasswordChars: Int = 4096

  /** Window-read bounds (engine caps; never raised). */
  private val PageAfter: Int = 499
  private val PageMaxRows: Int = 500
  private val MaxPages: Int = 8

  /** The fixed synthetic ingest URI (in-process ONLY; no listener, no live URL). */
  private val IngestUri: String = "/ingest"

  /** Guard run-tracking pointers (cwd-relative; existence/type checked, NEVER read). */
  private val GuardRunPointer: String = "target/verification/pg.run"
  private val GuardEnvPointer: String = "target/verification/pg.env"

  /** `DF_PG_URL` exact shape: loopback-only, fixed database name, nothing else. */
  private val PgUrlShape = """^jdbc:postgresql://127\.0\.0\.1:([0-9]{1,5})/darkforest$""".r

  /** The canonical served node id of a bare conversation uuid (M2 wire form). */
  private def servedId(bareUuid: String): String = "canvas:" + bareUuid

  /** One bounded top-of-tree page (the request shape reused by every single-page probe). */
  private val SinglePageRequest: WindowRequest = WindowRequest(
    anchor = None,
    anchorOffset = 0,
    direction = WindowDirection.After,
    before = 0,
    after = PageAfter,
    minDepth = 0,
    maxDepth = None,
    layout = WindowLayout.Indented,
    detail = WindowDetail.Full,
    maxRows = PageMaxRows,
  )

  // ------------------------------------------------------------------ entry point

  def run(args: List[String]): IO[ExitCode] =
    pipeline(args).attempt.flatMap {
      case Right(counts) => safeEmit(summaryJson(counts)) *> IO.pure(ExitCode.Success)
      case Left(failure: AuditFailure) => safeEmit(stageJson(failure.stage)) *> IO.pure(ExitCode.Error)
      // ANY other throwable: the CLOSED internal stage only — never a message, never a stack.
      case Left(_) => safeEmit(stageJson("internal")) *> IO.pure(ExitCode.Error)
    }.handleErrorWith(_ => safeEmit(stageJson("internal")) *> IO.pure(ExitCode.Error))

  /** Exactly-one-JSON guarantee: emission failure is swallowed into a silent non-zero exit. */
  private def safeEmit(line: String): IO[Unit] = IO(println(line)).handleError(_ => ())

  private def summaryJson(c: Counts): String =
    s"""{"nodes":${c.nodes},"edges":${c.edges},"maxDepth":${c.maxDepth},"links":${c.links},""" +
      s""""replay":${c.replay},"restart":${c.restart},"denied":${c.denied},""" +
      s""""recovered":${c.recovered},"clipped":${c.clipped}}"""

  private def stageJson(stage: String): String = s"""{"stage":"$stage"}"""

  /** Closed-stage failure carrying ONLY the fixed stage string (never content). */
  private final class AuditFailure(val stage: String) extends RuntimeException(stage)

  private def raise(stage: String): IO[Nothing] = IO.raiseError(new AuditFailure(stage))

  private final case class Counts(
      nodes: Int, edges: Int, maxDepth: Int, links: Int,
      replay: Int, restart: Int, denied: Int, recovered: Int, clipped: Int,
  )

  /** Mutable observation counters (single fiber; surface ONLY via the closed summary). */
  private final class Counter:
    var denied: Int = 0
    var replay: Int = 0
    var restart: Int = 0
    var recovered: Int = 0
    var clipped: Int = 0

  // ------------------------------------------------------------------ pipeline

  private def pipeline(args: List[String]): IO[Counts] =
    if args.nonEmpty then raise("usage")
    else
      for
        text <- readStdin()
        input <- parseInput(text)
        _ <- checkModeEnv(input.mode)
        env <- checkDbEnv()
        _ <- checkGuardPointers()
        _ <- checkWorkspacePath(input.workspace)
        _ <- checkEmptyDatabase(env)
        counters <- IO(new Counter)
        matchResult <- Resource
          .make(openMirrorStore(env, input.workspace))(s => IO.blocking(s.close()))
          .use { store =>
            for
              _ <- ensureMigrationsAndRegister(env)
              result <- JdbcPool
                .make(MirrorLanes, env.url, env.user, env.password)
                .use { pool => runChecks(env, pool, store, input, counters) }
            yield result
          }
      yield Counts(
        nodes = matchResult.nodes,
        edges = matchResult.edges,
        maxDepth = matchResult.maxDepth,
        links = matchResult.links,
        replay = counters.replay,
        restart = counters.restart,
        denied = counters.denied,
        recovered = counters.recovered,
        clipped = counters.clipped,
      )

  // ------------------------------------------------------------------ stdin (bounded)

  private def readStdin(): IO[String] = IO.blocking {
    val in = System.in
    val buffer = new java.io.ByteArrayOutputStream(1 << 16)
    val chunk = new Array[Byte](1 << 16)
    var total = 0
    var read = in.read(chunk)
    while read > 0 do
      total += read
      // BOUNDED: one byte past the cap proves overflow without accumulating it.
      if total > MaxInputBytes then throw new AuditFailure("input")
      buffer.write(chunk, 0, read)
      read = in.read(chunk)
    // STRICT UTF-8 (REPORT): malformed input fails closed, never substitutes.
    try
      StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(buffer.toByteArray))
        .toString
    catch case _: CharacterCodingException => throw new AuditFailure("input")
  }

  // ------------------------------------------------------------------ envelope schema

  private final case class Input(
      mode: String,
      workspace: String,
      events: Vector[ujson.Value],
      expected: List[ExpectedEntry],
      depths: Map[String, Int],
  )

  private final case class ExpectedEntry(id: String, parent: Option[String])

  private def parseInput(text: String): IO[Input] = IO.blocking {
    val root =
      try ujson.read(text)
      catch case _: Throwable => throw new AuditFailure("input")
    val obj = root match
      case o: ujson.Obj => o
      case _ => throw new AuditFailure("input")
    // CLOSED key set: exactly mode/workspace/events/expected — nothing else is ever honored.
    val fields = obj.value
    if fields.keySet != Set("mode", "workspace", "events", "expected") then
      throw new AuditFailure("input")
    val mode = fields("mode") match
      case ujson.Str("source") => "source"
      case ujson.Str("fixture") => "fixture"
      case _ => throw new AuditFailure("input")
    val workspace = fields("workspace") match
      case ujson.Str(v) => v
      case _ => throw new AuditFailure("input")
    val events = fields("events") match
      case arr: ujson.Arr if arr.value.length >= 1 && arr.value.length <= MaxEvents =>
        val items = arr.value.toVector
        // Per-item type gate ONLY: event CONTENT is validated by the real boundary
        // (ProducerJson) at ingest time; a bad batch is a 400 => stage "ingest", nothing stored.
        if items.exists(item => !item.isInstanceOf[ujson.Obj]) then
          throw new AuditFailure("input")
        items
      case _ => throw new AuditFailure("input")
    val expectedArr = fields("expected") match
      case arr: ujson.Arr if arr.value.length >= 1 && arr.value.length <= MaxExpected => arr.value
      case _ => throw new AuditFailure("input")
    val expected = expectedArr.toVector.map { item =>
      item match
        case o: ujson.Obj if o.value.keySet == Set("id", "parent") =>
          val id = o.value("id") match
            case ujson.Str(v) if Validate.isCanonicalUuid(v) => v
            case _ => throw new AuditFailure("input")
          val parent = o.value("parent") match
            case ujson.Null => None
            case ujson.Str(v) if Validate.isCanonicalUuid(v) => Some(v)
            case _ => throw new AuditFailure("input")
          ExpectedEntry(id, parent)
        case _ => throw new AuditFailure("input")
    }
    // Closed id set: unique ids; every parent resolves INSIDE the set (never guess a parent).
    val ids = expected.map(_.id)
    if ids.distinct.length != ids.length then throw new AuditFailure("input")
    val idSet = ids.toSet
    if expected.exists(e => e.parent.exists(p => !idSet.contains(p))) then
      throw new AuditFailure("input")
    val depths = computeDepths(expected, idSet)
    Input(mode, workspace, events, expected.toList, depths)
  }

  /** Root depth 0; cycle-safe; bounded by the 512-entry cap (a cycle fails closed). */
  private def computeDepths(
      expected: Iterable[ExpectedEntry],
      idSet: Set[String],
  ): Map[String, Int] =
    val byId = expected.map(e => e.id -> e).toMap
    val memo = scala.collection.mutable.Map.empty[String, Int]
    def depthOf(id: String, visiting: Set[String]): Int =
      memo.get(id) match
        case Some(d) => d
        case None =>
          if visiting.contains(id) then throw new AuditFailure("input")
          val d = byId(id).parent match
            case None => 0
            case Some(p) =>
              if !idSet.contains(p) then throw new AuditFailure("input")
              1 + depthOf(p, visiting + id)
          memo(id) = d
          d
    expected.foreach(e => depthOf(e.id, Set.empty))
    memo.toMap

  // ------------------------------------------------------------------ guarded environment

  private def checkModeEnv(mode: String): IO[Unit] =
    if sys.env.get("M8_AUDIT").contains(mode) then IO.unit else raise("mode-env")

  private final case class DbEnv(url: String, user: String, password: String)

  private def checkDbEnv(): IO[DbEnv] = IO.blocking {
    val url = sys.env.getOrElse("DF_PG_URL", "")
    url match
      case PgUrlShape(portRaw) =>
        val port = portRaw.toInt
        if port < 1 || port > 65535 then throw new AuditFailure("db-env")
      case _ => throw new AuditFailure("db-env")
    if sys.env.getOrElse("DF_PG_USER", "") != "darkforest" then
      throw new AuditFailure("db-env")
    val password = sys.env.getOrElse("DF_PG_PASSWORD", "")
    // Guard-provided ONLY: present, nonempty, bounded; NEVER echoed or written anywhere.
    if password.isEmpty || password.length > MaxPasswordChars then
      throw new AuditFailure("db-env")
    DbEnv(url, "darkforest", password)
  }

  /**
   * Guard-presence gate: BOTH run-tracking pointers must be REGULAR NON-SYMLINK files
   * (existence/type stat ONLY — contents are NEVER read: the guard contract forbids it).
   * A missing/symlinked/irregular pair proves no recorded run-owned lifecycle => refuse.
   */
  private def checkGuardPointers(): IO[Unit] = IO.blocking {
    val run = Paths.get(GuardRunPointer)
    val envFile = Paths.get(GuardEnvPointer)
    if !Files.isRegularFile(run, LinkOption.NOFOLLOW_LINKS) ||
        !Files.isRegularFile(envFile, LinkOption.NOFOLLOW_LINKS)
    then throw new AuditFailure("guard")
  }

  /** EXACT absolute-path grammar (PrivateMain parity): no whitespace/control, no dot segments. */
  private def checkWorkspacePath(value: String): IO[Unit] = IO.blocking {
    val ok = value.nonEmpty && value.length <= MaxWorkspaceChars && value.startsWith("/") &&
      !value.exists(c => c.isWhitespace || c.isControl) &&
      value.split("/", -1).toList.drop(1).forall(s => s.nonEmpty && s != "." && s != "..")
    if !ok then throw new AuditFailure("workspace")
  }

  // ------------------------------------------------------------------ database setup

  private def openConnection(env: DbEnv): java.sql.Connection =
    val props = new java.util.Properties
    props.setProperty("user", env.user)
    props.setProperty("password", env.password)
    DriverManager.getConnection(env.url, props)

  /** REFUSE a non-empty database (NEVER reset): zero public-schema tables required. */
  private def checkEmptyDatabase(env: DbEnv): IO[Unit] = IO.blocking {
    val conn = openConnection(env)
    try
      val statement = conn.createStatement()
      try
        val result = statement.executeQuery(
          "SELECT count(*) FROM pg_tables WHERE schemaname = 'public'")
        try
          if result.next() && result.getLong(1) != 0L then throw new AuditFailure("database")
        finally result.close()
      finally statement.close()
    catch
      case failure: AuditFailure =>
        try conn.close() catch case _: Throwable => ()
        throw failure
    conn.close()
  }

  /** The C contract: positional args, bounded lanes, workspace-bounded, NO seed. */
  private def openMirrorStore(env: DbEnv, workspace: String): IO[PgStore] =
    IO.blocking(PgStore.createForMirror(env.url, env.user, env.password, MirrorLanes, workspace))
      .attempt.flatMap {
        case Left(_) => raise("store")
        case Right(store) => IO.pure(store)
      }

  /**
   * Real migrations, verified EXACT (missing => run the public idempotent runner; any
   * remaining drift => refuse), then the CLOSED registration insert set: forest `main`,
   * workspace `mirror`, verifier `Read` membership — ONE transaction, nothing else.
   */
  private def ensureMigrationsAndRegister(env: DbEnv): IO[Unit] = IO.blocking {
    val conn = openConnection(env)
    try
      if Migrations.applied(conn) != Migrations.Versions.toSet then
        try Migrations.migrate(conn)
        catch case _: Throwable => throw new AuditFailure("database")
      if Migrations.applied(conn) != Migrations.Versions.toSet then
        throw new AuditFailure("database")
      conn.setAutoCommit(false)
      try
        insertRegistration(conn)
        conn.commit()
      catch
        case _: Throwable =>
          try conn.rollback() catch case _: Throwable => ()
          throw new AuditFailure("database")
      finally conn.setAutoCommit(true)
    finally conn.close()
  }

  private def insertRegistration(conn: java.sql.Connection): Unit =
    using(conn.prepareStatement("INSERT INTO forests (forest_id, head) VALUES (?, 0)")) { ps =>
      ps.setString(1, Forest)
      ps.executeUpdate()
      ()
    }
    using(conn.prepareStatement(
      "INSERT INTO workspaces (forest_id, workspace_id) VALUES (?, ?)")) { ps =>
      ps.setString(1, Forest)
      ps.setString(2, MirrorWorkspace)
      ps.executeUpdate()
      ()
    }
    insertVerifierGrant(conn)

  /** The verifier `Read` membership (shared by registration and the regrant recovery step). */
  private def insertVerifierGrant(conn: java.sql.Connection): Int =
    using(conn.prepareStatement(
      """INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission)
        | VALUES (?, ?, ?, 'Read')""".stripMargin)) { ps =>
      ps.setString(1, Forest)
      ps.setString(2, VerifierActor)
      ps.setString(3, MirrorWorkspace)
      ps.executeUpdate()
    }

  private def using[A, B](resource: A)(f: A => B): B =
    try f(resource)
    finally resource match
      case c: AutoCloseable => c.close()
      case _                => ()

  // ------------------------------------------------------------------ in-process boundary

  private def randomBearer(): String =
    val bytes = new Array[Byte](32)
    SecureRandom().nextBytes(bytes)
    bytes.map(b => f"${b & 0xff}%02x").mkString

  private def ingestRequest(body: String, bearer: Option[String], cookie: Option[String]): Request[IO] =
    val bytes = body.getBytes(StandardCharsets.UTF_8)
    val extra =
      bearer.map(t => Header.Raw(CIString("Authorization"), s"Bearer $t")).toList ++
        cookie.map(c => Header.Raw(CIString("Cookie"), c)).toList
    Request[IO](
      method = Method.POST,
      uri = Uri.unsafeFromString(IngestUri),
      httpVersion = HttpVersion.`HTTP/1.1`,
      headers = Headers(
        List(Header.Raw(CIString("Content-Length"), bytes.length.toLong.toString)) ++ extra),
      body = Stream.emits(bytes.toSeq),
    )

  private def batchBody(chunk: Vector[ujson.Value]): String = ujson.Arr(chunk*).render()

  // ------------------------------------------------------------------ checks

  private def runChecks(
      env: DbEnv,
      pool: JdbcPool,
      store: PgStore,
      input: Input,
      counters: Counter,
  ): IO[MatchResult] =
    for
      token <- IO(randomBearer())
      reads = new JdbcForestReads(pool, ForestId(Forest))
      sessions = PrivateGatewaySessionResolver.fromPool(pool)
      dbPermits <- Semaphore[IO](MirrorLanes)
      changeSignal <- SignallingRef.of[IO, Long](0L)
      ready <- Ref.of[IO, Boolean](false)
      peerBuckets <- PeerBucketRegistry.create(4096)
      config = ServerConfig(
        bindHost = "127.0.0.1",
        port = 0, // NEVER bound: the boundary is driven in process; no listener exists.
        pgUrl = env.url,
        pgUser = env.user,
        pgPassword = env.password,
        assetRoot = None,
        sessionTtlSeconds = 3600,
        dbConcurrency = MirrorLanes,
        windowPollMs = 250,
        ingestToken = Some(token),
        allowedHosts = Set.empty,
        forestId = Forest,
      )
      // The REAL private fence at the REAL store boundary (readonly mode).
      fence = new PrivateStoreFence(store, Some(store), PrivateMode.Readonly)
      chunks = input.events.grouped(BatchLimit).toVector
      matchResult <- Hub.resource.use { hub =>
        val deps = ServerDeps(
          store = fence,
          reads = reads,
          sessions = sessions,
          config = config,
          dbPermits = dbPermits,
          changeSignal = changeSignal,
          ready = ready,
          hub = hub,
          peerBuckets = peerBuckets,
        )
        for
          _ <- authChecks(deps, counters)
          _ <- ingestBatches(deps, chunks, token)
          _ <- replayCheck(deps, fence, token, chunks, counters)
          result <- matchStage(fence, input)
          _ <- clippedProbe(fence, input, counters)
          _ <- ungrantedCheck(fence, input, counters)
          _ <- revokeCheck(env, fence, input, counters)
          _ <- writesCheck(fence, input, counters)
          _ <- restartCheck(env, input, counters, fence, store)
        yield result
      }
    yield matchResult

  private final case class MatchResult(nodes: Int, edges: Int, maxDepth: Int, links: Int)

  /** 401 wrong bearer; 401 missing header; 401 cookie-only (cookies NEVER authenticate). */
  private def authChecks(deps: ServerDeps, counters: Counter): IO[Unit] =
    val wrong = ServerIngest
      .boundary(ingestRequest("[]", bearer = Some("m8-audit-wrong-bearer"), cookie = None), deps)
      .flatMap(r => IO.pure(r.status))
      .flatMap {
        case Status.Unauthorized => counters.denied += 1; IO.unit
        case _ => raise("auth")
      }
    val anonymous = ServerIngest
      .boundary(ingestRequest("[]", bearer = None, cookie = None), deps)
      .flatMap(r => IO.pure(r.status))
      .flatMap {
        case Status.Unauthorized => counters.denied += 1; IO.unit
        case _ => raise("anonymous")
      }
    val cookieOnly = ServerIngest
      .boundary(ingestRequest("[]", bearer = None, cookie = Some("df_session=synthetic")), deps)
      .flatMap(r => IO.pure(r.status))
      .flatMap {
        case Status.Unauthorized => counters.denied += 1; IO.unit
        case _ => raise("anonymous")
      }
    wrong *> anonymous *> cookieOnly

  /** Every accepted batch answers 204 (anything else fails closed; nothing is retried). */
  private def ingestBatches(
      deps: ServerDeps,
      chunks: Vector[Vector[ujson.Value]],
      token: String,
  ): IO[Unit] =
    chunks.toList.traverse_ { chunk =>
      ServerIngest
        .boundary(ingestRequest(batchBody(chunk), bearer = Some(token), cookie = None), deps)
        .flatMap(r => IO.pure(r.status))
        .flatMap {
          case Status.NoContent => IO.unit
          case _ => raise("ingest")
        }
    }

  /** Re-presenting the FIRST batch: 204 with an UNCHANGED head (replay dedupe, zero effect). */
  private def replayCheck(
      deps: ServerDeps,
      fence: PrivateStoreFence,
      token: String,
      chunks: Vector[Vector[ujson.Value]],
      counters: Counter,
  ): IO[Unit] =
    if chunks.isEmpty then IO.unit // unreachable: the envelope requires >= 1 event
    else
      for
        headBefore <- IO.blocking(fence.head(ForestId(Forest)))
        status <- ServerIngest
          .boundary(ingestRequest(batchBody(chunks.head), bearer = Some(token), cookie = None), deps)
          .flatMap(r => IO.pure(r.status))
        headAfter <- IO.blocking(fence.head(ForestId(Forest)))
        _ <-
          if status == Status.NoContent && headBefore == headAfter then
            counters.replay += 1
            IO.unit
          else raise("replay")
      yield ()

  /**
   * REAL M2 link verification for ONE served page: the REAL
   * [[darkforest.server.M2SnapshotPartition.partition]] under the pinned audit params must
   * return EXACTLY the page's rows (equal size, no duplicate ids), and EVERY record's
   * effective authorized conversation — the M2 child-link override where present, else the
   * record's own conversation — must be the record's OWN served canvas id (the mirror keeps
   * every node's conversation_id its own canvas:<uuid>). Any deviation fails the CLOSED
   * `links` stage; nothing partial ever passes.
   */
  private def verifyM2Links(page: WindowPage, request: WindowRequest): Unit =
    val params = M2WindowParams(
      "audit",
      darkforest.wire.Counter.of("1").get,
      request.anchor.map(_.value),
      0,
      PageAfter,
      64,
      "indented",
      darkforest.screen.m2.ZoomStage.Full,
      Nil,
    )
    val records = M2SnapshotPartition.partition(page, params).all
    if records.length != page.nodes.length then throw new AuditFailure("links")
    val ids = records.map(_.id)
    if ids.distinct.length != ids.length then throw new AuditFailure("links")
    records.foreach { record =>
      if record.linkConversation.orElse(record.conversation) != Some(record.id) then
        throw new AuditFailure("links")
    }

  /**
   * Full window tree traversal for the verifier actor: bounded DFS paging (anchor = last row,
   * direction After), duplicate-id and page-cap fail closed; EVERY page is additionally
   * verified through the REAL M2 partition (verifyM2Links).
   */
  private def traverse(fence: PrivateStoreFence, actor: String): IO[Map[String, WindowNode]] =
    def loop(
        anchor: Option[NodeId],
        acc: Map[String, WindowNode],
        pages: Int,
    ): IO[Map[String, WindowNode]] =
      if pages >= MaxPages then raise("window")
      else
        val request = WindowRequest(
          anchor = anchor,
          anchorOffset = 0,
          direction = WindowDirection.After,
          before = 0,
          after = PageAfter,
          minDepth = 0,
          maxDepth = None,
          layout = WindowLayout.Indented,
          detail = WindowDetail.Full,
          maxRows = PageMaxRows,
        )
        IO.blocking(fence.window(ActorId(actor), ForestId(Forest), request)).flatMap { page =>
          IO(verifyM2Links(page, request)) *> {
            val fresh = page.nodes.filterNot(n => acc.contains(n.id.value))
            if page.nodes.nonEmpty && fresh.isEmpty then raise("window") // paging stall
            else if !page.hasMoreAfter then IO.pure(acc ++ fresh.map(n => n.id.value -> n))
            else
              page.nodes.lastOption match
                case Some(last) => loop(Some(last.id), acc ++ fresh.map(n => n.id.value -> n), pages + 1)
                case None => raise("window")
          }
        }
    loop(None, Map.empty, 0)

  /** Traversal + full expectation match (ids, parent edges, depth, conversation bindings). */
  private def matchStage(fence: PrivateStoreFence, input: Input): IO[MatchResult] =
    traverse(fence, VerifierActor).flatMap(collected => IO(matchForest(collected, input)))

  /**
   * Pure expectation match — throws the CLOSED stage on the FIRST mismatch (fail closed):
   *  - served id set == expected visible set (mapped to `canvas:<uuid>`; no missing, no extra);
   *  - per row: OWN authorized conversation binding (`conversationId` == the row's own canvas
   *    id — the source data of the M2 child-link override);
   *  - per expected edge: served `parentId` == the mapped parent; depth == expected depth
   *    (root 0);
   *  - links: every visible node whose own conversation binding is verified counts as ONE M2
   *    link-override observation (lane C: a node's conversation_id is ALWAYS its own
   *    canvas:<uuid>; the lane-J driver pins links == nodes INCLUDING the ROOT).
   */
  private def matchForest(collected: Map[String, WindowNode], input: Input): MatchResult =
    val expected = input.expected
    val idSet = expected.map(_.id).toSet
    collected.keysIterator.foreach { sid =>
      if !sid.startsWith("canvas:") then throw new AuditFailure("window")
      val uuid = sid.substring("canvas:".length)
      if !Validate.isCanonicalUuid(uuid) || !idSet.contains(uuid) then
        throw new AuditFailure("window")
    }
    expected.foreach(e =>
      if !collected.contains(servedId(e.id)) then throw new AuditFailure("window"))
    var edges = 0
    var maxDepth = 0
    expected.foreach { e =>
      val row = collected(servedId(e.id))
      // M2 link override: the row's OWN authorized conversation binding (lane C keeps a
      // node's conversation_id its OWN canvas:<uuid>; navigation links ride WindowNode.
      // conversationId — each node's own conversation).
      if row.conversationId.value != row.id.value then throw new AuditFailure("links")
      val expectedDepth = input.depths(e.id)
      if row.depth != expectedDepth then throw new AuditFailure("depth")
      if row.depth > maxDepth then maxDepth = row.depth
      e.parent match
        case Some(p) =>
          if row.parentId != Some(NodeId(servedId(p))) then throw new AuditFailure("window")
          edges += 1
        case None =>
          if row.parentId.isDefined then throw new AuditFailure("window")
    }
    // The lane-J driver pins links == nodes: EVERY visible node (INCLUDING the ROOT) whose
    // own authorized conversation binding is verified is one link-override observation.
    MatchResult(nodes = collected.size, edges = edges, maxDepth = maxDepth, links = collected.size)

  /**
   * Clipped deep-anchor probe: an anchor-only window (before=0, after=0, maxRows=1) at the
   * deepest expected row — the parent edge is necessarily off-page, so `edgeClipped` MUST be
   * true and the row's OWN authorized conversation binding MUST be intact.
   */
  private def clippedProbe(fence: PrivateStoreFence, input: Input, counters: Counter): IO[Unit] =
    val deepest = input.expected.sortBy(e => (input.depths(e.id), e.id)).lastOption
    deepest match
      case None => IO.unit
      case Some(e) if input.depths(e.id) < 1 => IO.unit // no parented row: nothing can clip
      case Some(e) =>
        val request = WindowRequest(
          anchor = Some(NodeId(servedId(e.id))),
          anchorOffset = 0,
          direction = WindowDirection.After,
          before = 0,
          after = 0,
          minDepth = 0,
          maxDepth = None,
          layout = WindowLayout.Indented,
          detail = WindowDetail.Full,
          maxRows = 1,
        )
        for
          page <- IO.blocking(fence.window(ActorId(VerifierActor), ForestId(Forest), request))
          _ <- IO(verifyM2Links(page, request))
          _ <- IO.blocking {
            page.nodes.find(_.id.value == servedId(e.id)) match
              case None => throw new AuditFailure("window")
              case Some(row) =>
                if !row.edgeClipped then throw new AuditFailure("window")
                if row.conversationId.value != row.id.value then throw new AuditFailure("links")
          }
          _ <- IO(counters.clipped += 1)
        yield ()

  /** Ungranted actor: ZERO rows, NO resolve, NO history — any leak or refusal anomaly fails. */
  private def ungrantedCheck(fence: PrivateStoreFence, input: Input, counters: Counter): IO[Unit] =
    input.expected.find(_.parent.isEmpty) match
      case None => raise("input") // unreachable: an acyclic non-empty forest always has a root
      case Some(root) =>
        val outsider = ActorId(OutsiderActor)
        val rootId = NodeId(servedId(root.id))
        for
          page <- IO.blocking(fence.window(outsider, ForestId(Forest), SinglePageRequest)).attempt
          _ <- page match
            case Left(_) => raise("ungranted")
            case Right(p) => IO.blocking(if p.nodes.nonEmpty then throw new AuditFailure("ungranted"))
          resolved <- IO.blocking(fence.resolve(outsider, ForestId(Forest), rootId)).attempt
          _ <- resolved match
            case Left(_) => raise("ungranted")
            case Right(r) =>
              IO.blocking(if r != ResolveResult.Unavailable then throw new AuditFailure("ungranted"))
          history <- IO.blocking(
            fence.readHistory(outsider, ForestId(Forest), rootId, None, 10)).attempt
          _ <- history match
            case Left(_) => raise("ungranted")
            case Right(h) =>
              IO.blocking(if h.events.nonEmpty then throw new AuditFailure("ungranted"))
          _ <- IO(counters.denied += 1)
        yield ()

  /** Internal-read revoke => refusal (ZERO rows, NO resolve); regrant => full recovery. */
  private def revokeCheck(
      env: DbEnv,
      fence: PrivateStoreFence,
      input: Input,
      counters: Counter,
  ): IO[Unit] =
    val verifier = ActorId(VerifierActor)
    input.expected.find(_.parent.isEmpty) match
      case None => raise("input")
      case Some(root) =>
        val rootId = NodeId(servedId(root.id))
        for
          revoked <- IO.blocking {
            val conn = openConnection(env)
            try
              val deleted = using(conn.prepareStatement(
                """DELETE FROM membership_grants
                  | WHERE forest_id = ? AND actor_id = ? AND workspace_id = ?""".stripMargin)) { ps =>
                ps.setString(1, Forest)
                ps.setString(2, VerifierActor)
                ps.setString(3, MirrorWorkspace)
                ps.executeUpdate()
              }
              if deleted != 1 then throw new AuditFailure("revoke")
            finally conn.close()
          }
          _ <- IO(revoked)
          page <- IO.blocking(fence.window(verifier, ForestId(Forest), SinglePageRequest))
          _ <- IO.blocking(if page.nodes.nonEmpty then throw new AuditFailure("revoke"))
          resolved <- IO.blocking(fence.resolve(verifier, ForestId(Forest), rootId))
          _ <- IO.blocking(if resolved != ResolveResult.Unavailable then throw new AuditFailure("revoke"))
          _ <- IO(counters.denied += 1)
          regranter <- IO.blocking {
            val conn = openConnection(env)
            try
              if insertVerifierGrant(conn) != 1 then throw new AuditFailure("recovery")
            finally conn.close()
          }
          _ <- IO(regranter)
          collected <- traverse(fence, VerifierActor)
          _ <- IO(matchForest(collected, input)) // full recovery re-match; any mismatch fails
          _ <- IO(counters.recovered += 1)
        yield ()

  /** User writes + topology hooks fail closed at the fence with ZERO durable effect. */
  private def writesCheck(fence: PrivateStoreFence, input: Input, counters: Counter): IO[Unit] =
    input.expected.find(_.parent.isEmpty) match
      case None => raise("input")
      case Some(root) =>
        val commandId = CommandId("m8-audit-write-refusal")
        val headBefore0 = IO.blocking(fence.head(ForestId(Forest)))
        val auditBefore0 = IO.blocking(fence.audit(ForestId(Forest)).length)
        for
          headBefore <- headBefore0
          auditBefore <- auditBefore0
          outcome <- IO.blocking(fence.submit(Command(
            forestId = ForestId(Forest),
            actor = ActorId(VerifierActor),
            commandId = commandId,
            conversationId = ConversationId(servedId(root.id)),
            intent = Intent.Claim(0L),
          )))
          _ <- IO.blocking {
            if outcome.reply != Reply.Unavailable then throw new AuditFailure("writes")
            if outcome.revision != -1L then throw new AuditFailure("writes")
            if outcome.replayed then throw new AuditFailure("writes")
          }
          headAfter <- IO.blocking(fence.head(ForestId(Forest)))
          auditAfter <- IO.blocking(fence.audit(ForestId(Forest)).length)
          receipt <- IO.blocking(fence.receipt(ActorId(VerifierActor), commandId))
          _ <- IO.blocking {
            if headBefore != headAfter then throw new AuditFailure("writes")
            if auditBefore != auditAfter then throw new AuditFailure("writes")
            if receipt.isDefined then throw new AuditFailure("writes")
          }
          topology <- IO.blocking(fence.removeNode(NodeId(servedId(root.id)))).attempt
          _ <- topology match
            case Left(_: PrivateWriteRefused) => IO.unit
            case _ => raise("writes")
          // user-write refusal + topology-hook refusal (two denial observations)
          _ <- IO(counters.denied += 2)
        yield ()

  /**
   * Close/reopen persistence: the head and the FULL matched tree survive a store restart
   * (the reopened store is closed again here; the pipeline finalizer's second close of the
   * ORIGINAL store is an idempotent lane drain).
   */
  private def restartCheck(
      env: DbEnv,
      input: Input,
      counters: Counter,
      fence: PrivateStoreFence,
      store: PgStore,
  ): IO[Unit] =
    for
      headBefore <- IO.blocking(fence.head(ForestId(Forest)))
      _ <- IO.blocking(store.close())
      reopened <- IO
        .blocking(PgStore.createForMirror(env.url, env.user, env.password, MirrorLanes, input.workspace))
        .attempt.flatMap {
          case Left(_) => raise("restart")
          case Right(s) => IO.pure(s)
        }
      fence2 = new PrivateStoreFence(reopened, Some(reopened), PrivateMode.Readonly)
      headAfter <- IO.blocking(fence2.head(ForestId(Forest)))
      _ <- IO.blocking(if headBefore != headAfter then throw new AuditFailure("restart"))
      collected <- traverse(fence2, VerifierActor)
      _ <- IO(matchForest(collected, input)) // full re-match; any mismatch fails closed
      _ <- IO.blocking(reopened.close())
      _ <- IO(counters.restart += 1)
    yield ()
