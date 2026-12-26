package darkforest.server

import darkforest.core.*
import darkforest.core.ingest.*
import darkforest.wire.ingest.ProducerJson
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardOpenOption}
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.sql.{Connection, DriverManager, PreparedStatement, ResultSet}
import java.time.Instant
import java.util.Properties
import scala.collection.mutable
import scala.util.control.NonFatal

/**
 * M5 rehearsal support (DIRECT EXECUTOR C — tools/migration/runtime.md is the normative
 * contract). Shared, bounded, SYNTHETIC-ONLY building blocks for the `darkforest.server.M5Rehearsal`
 * executable: closed check vocabulary, the A-fixture oracle/queued/expectations parsers,
 * the expected-difference registry (per-field reasons — NO wildcard ignoring), the
 * run-private counting FAKE Canvas ledger adapter, deterministic SQL digest helpers and
 * the small comparison engine used by the shadow/write/recover phases.
 *
 * Nothing here opens a network connection, spawns a worker, reads secrets or prints row
 * content: diagnostics are closed tokens and bounded numbers only. Synthetic data only.
 */
object M5RehearsalSupport:

  // ------------------------------------------------------------------ pinned synthetic constants

  /** The A-fixture frozen clock (2026-01-01T00:00:00Z), pinned in tools/migration/legacy. */
  val NowM5: Double = 1767225600.0

  val ForestMain: ForestId = ForestId("main")
  val Ana: ActorId = ActorId("ana")
  val Ben: ActorId = ActorId("ben")
  val Rae: ActorId = ActorId("rae")
  val Oak: WorkspaceId = WorkspaceId("oak")
  val Maple: WorkspaceId = WorkspaceId("maple")

  /** Deterministic synthetic reservation uuid (UUID int 201) for the write-phase plant. */
  val PlantUuid: String = "00000000-0000-0000-0000-0000000000c9"
  val PlantConversationId: ConversationId = ConversationId(s"canvas:$PlantUuid")

  /** Fixed deterministic command ids (bounded, synthetic; never reused across phases). */
  val ClaimAnaCmd: CommandId = CommandId("m5-w-claim-ana-1")
  val ClaimBenCmd: CommandId = CommandId("m5-w-claim-ben-1")
  val RelBenCmd: CommandId = CommandId("m5-w-rel-ben-1")
  val ClaimRaeCmd: CommandId = CommandId("m5-w-claim-rae-1")
  val PlantAnaCmd: CommandId = CommandId("m5-w-plant-ana-1")
  val RelAnaRestoreCmd: CommandId = CommandId("m5-r-rel-ana-1")
  /** Explicit owner release of the RECOVERED creation on the restored copy (decision 2:
   *  the auto-claim is held until THIS explicit release; replay/stale settle never re-claim). */
  val RelAnaPlantRestoreCmd: CommandId = CommandId("m5-r-rel-ana-plant-1")

  /** Fixed deterministic millis clocks for the write-phase plant/dispatch (never wall clock). */
  val PlantNowMillis: Long = 1767225660000L // NOW + 60 s in millis
  val TakeNowMillis: Long = 1767225661000L  // NOW + 61 s in millis

  /** The claim target: the clean materialized legacy canvas `canvas:<CID_ALPHA>` (oak). */
  val ClaimTargetCanvas: String = "canvas:00000000-0000-0000-0000-000000000065" // CID_ALPHA (int 101)

  // ------------------------------------------------------------------ closed failures

  /** Invocation/environment failure: exit code 2. Carries a CLOSED code only. */
  final class M5Invocation(val code: String) extends RuntimeException(code)

  /** Phase precondition / scenario failure: exit code 1. Carries a CLOSED code only. */
  final class M5Failure(val code: String) extends RuntimeException(code)

  /** Closed public-table + m5_rehearsal digest allowlist for the recover-phase restore
   *  comparison: (table, deterministic ORDER BY column list). Schema identifiers only. */
  val DigestTables: List[(String, String)] = List(
    "forests" -> "forest_id",
    "workspaces" -> "forest_id, workspace_id",
    "membership_grants" -> "forest_id, actor_id, workspace_id, permission",
    "conversations" -> "conversation_id",
    "nodes" -> "node_id",
    "node_events" -> "seq",
    "node_flat" -> "node_id",
    "node_graves" -> "node_id",
    "events" -> "seq",
    "ingest_events" -> "event_id",
    "ingest_nodes" -> "node_id",
    "ingest_managed" -> "conversation_id",
    "ingest_meta" -> "forest_id",
    "receipts" -> "forest_id, actor_id, command_id",
    "audit" -> "seq",
    "journal" -> "seq",
    "creations" -> "uuid",
    "creation_refusals" -> "forest_id, actor_id, command_id",
    "managed_state" -> "conversation_id",
    "manage_jobs" -> "forest_id, actor_id, command_id, conversation_id",
    "manage_receipts" -> "forest_id, actor_id, command_id",
    "manage_receipt_results" -> "forest_id, actor_id, command_id, conversation_id",
    "explanation_jobs" -> "forest_id, actor_id, command_id",
    "explanation_report_items" -> "forest_id, actor_id, command_id, position",
    "explanation_refusals" -> "forest_id, actor_id, command_id",
    "routing_stamp" -> "id",
    "routing_stamp_queue" -> "txid",
    "m5_rehearsal.legacy_order" -> "forest_id, event_id",
    "m5_rehearsal.quarantine" -> "forest_id, event_id",
    "m5_rehearsal.import_audit" -> "forest_id",
    "schema_migrations" -> "version",
  )

  private val IdentifierPattern = "^[A-Za-z_][A-Za-z0-9_]*$".r

  /** Validate a schema identifier against the closed shape BEFORE any SQL interpolation. */
  def safeIdentifier(name: String): String =
    // NOTE: `.matches` — NOT `case IdentifierPattern(_)`: the pattern has NO capture
    // groups, so `unapplySeq` yields an EMPTY Seq and a one-slot `case` never matches
    // (every identifier would fail closed). Repo precedent: AssetServer SegmentPattern.
    if IdentifierPattern.matches(name) then name
    else throw new M5Invocation("identifier-invalid")

  // ------------------------------------------------------------------ check collector

  /** One bounded check result: closed id, pass flag, closed numeric/token note. */
  final case class CheckResult(id: String, ok: Boolean, note: String)

  /** Accumulates bounded check results + numeric counts + recorded expected differences.
   *  Never stores row content: notes are closed tokens/numbers, scopes are synthetic ids
   *  or closed vocabulary keys. NAMED checks: every id is non-empty and UNIQUE per phase
   *  run (duplicates/empties fail closed); all collections are BOUNDED. */
  final class Checks:
    val MaxChecks: Int = 4096
    val MaxCounts: Int = 512
    val MaxDiffs: Int = 1024

    private val results = mutable.ArrayBuffer.empty[CheckResult]
    private val ids = mutable.Set.empty[String]
    private val counts = mutable.LinkedHashMap.empty[String, Long]
    private val diffs = mutable.ArrayBuffer.empty[RecordedDiff]
    private val errors = mutable.ArrayBuffer.empty[String]

    /** Record a hard failure code (CLOSED vocabulary). CANNOT throw — the last-resort
     *  evidence path must never fail while recording a failure; bounded at 16 codes. */
    def recordError(code: String): Unit =
      if errors.size < 16 then errors += code

    /** One recorded EXPECTED difference with its per-field closed reason (never a wildcard). */
    def recordDiff(reason: String, scope: String, detail: String): Unit =
      if diffs.size >= MaxDiffs then throw new M5Failure("diffs-bound-exceeded")
      diffs += RecordedDiff(reason, scope, detail)

    def add(id: String, ok: Boolean, note: String = ""): Boolean =
      if id.isEmpty then throw new M5Failure("check-empty-id")
      if ids.contains(id) then throw new M5Failure("check-duplicate")
      if results.size >= MaxChecks then throw new M5Failure("checks-bound-exceeded")
      ids += id
      results += CheckResult(id, ok, note)
      ok

    def require(id: String, cond: Boolean, note: String = ""): Unit =
      if !add(id, cond, note) then () // the failure surfaces via failures below / exit code

    def count(name: String, n: Long): Unit =
      if name.isEmpty then throw new M5Failure("check-empty-id")
      if !counts.contains(name) && counts.size >= MaxCounts then
        throw new M5Failure("counts-bound-exceeded")
      counts.update(name, n)

    def addCount(name: String, n: Long): Unit =
      count(name, counts.getOrElse(name, 0L) + n)

    def resultsList: List[CheckResult] = results.toList
    def countsMap: Map[String, Long] = counts.toMap
    def diffsList: List[RecordedDiff] = diffs.toList
    def errorCodes: List[String] = errors.toList
    /** Failed closed check ids + hard error codes (bounded; closed tokens only). */
    def failures: List[String] =
      results.iterator.filterNot(_.ok).map(_.id).toList ++ errors.toList
    def passed: Boolean = failures.isEmpty && results.nonEmpty

  final case class RecordedDiff(reason: String, scope: String, detail: String)

  // ------------------------------------------------------------------ A-fixture document parsing

  /** One legacy snapshot node (oracle.json `snapshot.nodes` element). */
  final case class OracleNode(
      id: String,
      born: Double,
      badge: String,
      parent: Option[String],
      state: Option[String],
      activity: Option[String],
      conversation: Option[String],
      workspace: Option[String],
      runSeconds: Option[Double],
      topLevelCanvas: Option[Boolean],
  )

  /** One legacy history row: [t, kind, data, meta?]. */
  final case class LegacyHistoryRow(t: Double, kind: String, data: ujson.Value, meta: Option[ujson.Value])

  /** The parsed, bounded A-fixture oracle (schema_version 1, frozen NOW). */
  final case class OracleDoc(
      frozenNow: Double,
      snapshotNodes: List[OracleNode],
      sampledHistories: Map[String, List[LegacyHistoryRow]],
      treeOrder: List[String],
      uiDfsOrder: Option[List[String]],
      hiddenCanvases: List[String],
      hiddenNodeIds: List[String],
      visibleCount: Long,
      totalCounts: Map[String, Long],
      jobs: List[ujson.Value],
      visibilityManagedRows: List[ujson.Value],
      nodeClocks: Map[String, Map[String, List[ujson.Value]]],
      canvasMeta: Map[String, (Option[String], Option[String])],
      unparentedSessions: Long,
      versionRecompute: Long,
      selfcheckPassed: Boolean,
  )

  /** Parsed legacy queued.json event (producer shape; decoded on demand). */
  final case class QueuedEventSpec(id: String, node: String, t: Double, kind: String, raw: ujson.Value)

  private def reqNum(v: ujson.Value, key: String): Double =
    v.obj.get(key) match
      case Some(x) if x.numOpt.isDefined => x.num
      case _ => throw new M5Failure("oracle-schema")

  private def optNum(v: ujson.Value, key: String): Option[Double] =
    v.obj.get(key).flatMap(x => x.numOpt)

  private def reqStr(v: ujson.Value, key: String): String =
    v.obj.get(key) match
      case Some(x) if x.strOpt.isDefined => x.str
      case _ => throw new M5Failure("oracle-schema")

  private def optStr(v: ujson.Value, key: String): Option[String] =
    v.obj.get(key).flatMap(x => x.strOpt)

  private def reqBool(v: ujson.Value, key: String): Boolean =
    v.obj.get(key) match
      case Some(x) if x.boolOpt.isDefined => x.bool
      case _ => throw new M5Failure("oracle-schema")

  private def optBool(v: ujson.Value, key: String): Option[Boolean] =
    v.obj.get(key).flatMap(x => x.boolOpt)

  /** Parse oracle.json (bounded; closed failure on schema drift). Never echoes content. */
  def parseOracle(text: String): OracleDoc =
    val root =
      try ujson.read(text)
      catch case NonFatal(_) => throw new M5Failure("oracle-parse")
    if reqNum(root, "schema_version").toLong != 1L then throw new M5Failure("oracle-schema")
    val frozenNow = reqNum(root, "frozen_now")
    if frozenNow != NowM5 then throw new M5Failure("oracle-clock")
    val snapshot = root.obj("snapshot")
    val snapshotNodes = snapshot.obj("nodes").arr.toList.map { n =>
      OracleNode(
        id = reqStr(n, "id"),
        born = reqNum(n, "born"),
        badge = reqStr(n, "badge"),
        parent = optStr(n, "parent"),
        state = optStr(n, "state"),
        activity = optStr(n, "activity"),
        conversation = optStr(n, "conversation"),
        workspace = optStr(n, "workspace"),
        runSeconds = optNum(n, "run_seconds"),
        topLevelCanvas = optBool(n, "topLevelCanvas"),
      )
    }
    val sampled = objEntries(root.obj("sampled_histories")).map { (node, rows) =>
      node -> rows.arr.toList.map { r =>
        val a = r.arr
        if a.length < 3 then throw new M5Failure("oracle-schema")
        LegacyHistoryRow(
          t = a(0).num,
          kind = a(1).str,
          data = a(2),
          meta = if a.length >= 4 then Some(a(3)) else None,
        )
      }
    }.toMap
    val visibility = root.obj("visibility")
    val visCounts = visibility.obj("counts")
    OracleDoc(
      frozenNow = frozenNow,
      snapshotNodes = snapshotNodes,
      sampledHistories = sampled,
      treeOrder = root.obj("tree_order").arr.toList.map(_.str),
      uiDfsOrder = root.obj.get("ui_dfs_order").map(_.arr.toList.map(_.str)),
      hiddenCanvases = visibility.obj("hidden_canvases").arr.toList.map(_.str),
      hiddenNodeIds = visibility.obj("hidden_node_ids").arr.toList.map(_.str),
      visibleCount = reqNum(visCounts, "visible_nodes").toLong,
      totalCounts = objEntries(root.obj("counts")).map((k, v) => k -> v.num.toLong).toMap,
      jobs = root.obj("jobs").arr.toList,
      visibilityManagedRows = visibility.obj("managed_rows").arr.toList,
      nodeClocks = objEntries(root.obj("node_clocks")).map { (node, fields) =>
        node -> objEntries(fields.obj).map((k, v) => k -> v.arr.toList).toMap
      }.toMap,
      canvasMeta = objEntries(root.obj("canvas_meta")).map { (node, v) =>
        node -> (optStr(v, "workspace"), optStr(v, "conversation"))
      }.toMap,
      unparentedSessions = reqNum(root, "unparented_sessions").toLong,
      versionRecompute = reqNum(root, "version_recompute").toLong,
      selfcheckPassed = reqBool(root, "selfcheck_passed"),
    )

  /** Parse queued.json (bounded producer-shaped event array). */
  def parseQueued(text: String): List[QueuedEventSpec] =
    val root =
      try ujson.read(text)
      catch case NonFatal(_) => throw new M5Failure("queued-parse")
    root.arr.toList.map { e =>
      QueuedEventSpec(
        id = reqStr(e, "id"),
        node = reqStr(e, "node"),
        t = reqNum(e, "t"),
        kind = reqStr(e, "kind"),
        raw = e,
      )
    }

  /** Decode a queued.json event through the REAL runtime producer deserialization. */
  def decodeQueuedEvent(q: QueuedEventSpec): IngestEvent =
    ProducerJson.decodeEvent(ujson.write(q.raw)) match
      case Right(e) => e
      case Left(_) => throw new M5Failure("queued-event-decode")

  /** A's hand-authored expectations document — shape pinned EXACTLY against
   *  `tools/migration/legacy/expect.py::expectations_document()` (schema_version 1):
   *  counts, version, tree_order, badges, born_offsets, managed, hidden.{canvases,node_ids},
   *  run_seconds, workspaces (canvas -> workspace), ui_dfs_order, queued.{ids,fresh_id}.
   *  Used for oracle cross-checks when present (A's fixture writes it unconditionally). */
  final case class ExpectationsDoc(
      schemaVersion: Long,
      counts: Map[String, Long],
      version: Long,
      treeOrder: List[String],
      badges: Map[String, String],
      bornOffsets: Map[String, Long],
      managed: List[List[ujson.Value]],
      hiddenCanvases: List[String],
      hiddenNodeIds: List[String],
      runSeconds: Map[String, Double],
      workspaces: Map[String, String],
      uiDfsOrder: List[String],
      queuedIds: List[String],
      queuedFreshId: String,
      identitiesUsers: Map[String, List[String]],
      identitiesGrantedOn: List[String],
  )

  def parseExpectations(text: String): ExpectationsDoc =
    val root =
      try ujson.read(text)
      catch case NonFatal(_) => throw new M5Failure("expectations-parse")
    if root.obj.get("schema_version").flatMap(_.numOpt).getOrElse(-1.0).toLong != 1L then
      throw new M5Failure("expectations-schema")
    ExpectationsDoc(
      schemaVersion = 1L,
      counts = objEntries(root.obj("counts")).map((k, v) => k -> v.num.toLong).toMap,
      version = root.obj("version").num.toLong,
      treeOrder = root.obj("tree_order").arr.toList.map(_.str),
      badges = objEntries(root.obj("badges")).map((k, v) => k -> v.str).toMap,
      bornOffsets = objEntries(root.obj("born_offsets")).map((k, v) => k -> v.num.toLong).toMap,
      managed = root.obj("managed").arr.toList.map(_.arr.toList),
      hiddenCanvases = root.obj("hidden").obj("canvases").arr.toList.map(_.str),
      hiddenNodeIds = root.obj("hidden").obj("node_ids").arr.toList.map(_.str),
      runSeconds = objEntries(root.obj("run_seconds")).map((k, v) => k -> v.num).toMap,
      workspaces = objEntries(root.obj("workspaces")).map((k, v) => k -> v.str).toMap,
      uiDfsOrder = root.obj("ui_dfs_order").arr.toList.map(_.str),
      queuedIds = root.obj("queued").obj("ids").arr.toList.map(_.str),
      queuedFreshId = root.obj("queued").obj("fresh_id").str,
      identitiesUsers = objEntries(root.obj("identities").obj("users"))
        .map((k, v) => k -> v.arr.toList.map(_.str)).toMap,
      identitiesGrantedOn = root.obj("identities").obj("granted_on").arr.toList.map(_.str),
    )

  // ------------------------------------------------------------------ expected-difference registry

  /** Closed expected-difference reason codes (per-field reasons; NO wildcard ignoring). */
  object DiffReasons:
    val LegacyTreeVsPgProjection = "order.legacy-tree-vs-pg-projection"
    val UiPriorityVsPgSibling = "order.legacy-ui-priority-vs-pg-sibling"
    val HistoryTieBreakIdVsBridgeSeq = "order.history-same-tie-break-id-vs-bridge-seq"
    val PublicSurface = "redaction.public-surface"
    val PendingJobMeta = "redaction.pending-job-meta"
    val SourceEvidence = "redaction.source-evidence"
    val DefaultStateIdle = "projection.default-state-idle"
    val RegisteredWorkspace = "projection.registered-workspace-inheritance"
    val SecondsVsMillis = "time.seconds-vs-millis"

  /** Legacy history data keys that are UNREPRESENTABLE on the new public surface, with the
   *  per-key closed reason. Every legacy-only key must appear here or the comparison fails.
   *  The two bounded PUBLIC history labels (`activity_summary` / `tool_label` — m3-store.md
   *  §4.6, emitted by IngestProjection.publicEventData and imported verbatim by B) are NOT
   *  redacted: they fall through to exact-equality comparison against the PG public surface. */
  val RedactedLegacyKeys: Map[String, String] = Map(
    "parent" -> "linkable node identifier",
    "conversation" -> "linkable conversation identifier",
    "workspace" -> "metadata path detail",
    "profile" -> "private assignment detail",
    "assignment" -> "private assignment detail",
    "model" -> "metadata path detail",
    "branch" -> "metadata path detail",
    "worktree" -> "metadata path detail",
    "revision" -> "metadata path detail",
    "git_observed_at" -> "metadata path detail",
    "summary" -> "metadata path detail (public surface excludes metadata)",
    "call" -> "wait-timing call digest",
    "related" -> "wait-timing related digest",
    "tool_event_id" -> "tool event digest",
    "outcome_id" -> "outcome digest",
  )

  // ------------------------------------------------------------------ SQL helpers (bounded)

  def openConn(url: String, user: String, password: String): Connection =
    val p = new Properties()
    p.setProperty("user", user)
    p.setProperty("password", password)
    p.setProperty("connectTimeout", "10")
    p.setProperty("socketTimeout", "60")
    DriverManager.getConnection(url, p)

  def withConn[T](url: String, user: String, password: String)(f: Connection => T): T =
    val conn = openConn(url, user, password)
    try f(conn)
    finally conn.close()

  def queryList[T](conn: Connection, sql: String)(bind: PreparedStatement => Unit)(map: ResultSet => T): List[T] =
    val ps = conn.prepareStatement(sql)
    try
      bind(ps)
      val rs = ps.executeQuery()
      val b = List.newBuilder[T]
      var n = 0
      while rs.next() do
        b += map(rs)
        n += 1
        if n > 100000 then
          rs.close()
          throw new M5Failure("row-cap-exceeded")
      rs.close()
      b.result()
    finally ps.close()

  def queryOne[T](conn: Connection, sql: String)(bind: PreparedStatement => Unit)(map: ResultSet => T): Option[T] =
    queryList(conn, sql)(bind)(map) match
      case Nil => None
      case x :: _ => Some(x)

  /** Bounded COUNT over an allowlisted table identifier. */
  def tableCount(conn: Connection, table: String): Long =
    val t = if table.contains('.') then
      val Array(schema, name) = table.split('.'): @unchecked
      s"${safeIdentifier(schema)}.${safeIdentifier(name)}"
    else safeIdentifier(table)
    queryOne(conn, s"SELECT COUNT(*) FROM $t")(_ => ())(_.getLong(1)).getOrElse(0L)

  /** Column names of a table in ordinal order (catalog-driven; bounded). */
  def tableColumns(conn: Connection, table: String): List[String] =
    val Array(schema, name) =
      if table.contains('.') then table.split('.'): @unchecked else Array("public", table)
    val sql =
      """SELECT column_name FROM information_schema.columns
        | WHERE table_schema = ? AND table_name = ? ORDER BY ordinal_position""".stripMargin
    val s1 = safeIdentifier(schema)
    val s2 = safeIdentifier(name)
    queryList(conn, sql) { ps =>
        ps.setString(1, s1)
        ps.setString(2, s2)
      }(_.getString(1))

  /** Bounded iteration of a JSON object's (key, value) entries — the ONLY supported
   *  object-iteration surface (ujson.Value itself exposes no entry iteration). */
  def objEntries(v: ujson.Value): Iterator[(String, ujson.Value)] =
    v match
      case ujson.Obj(map) => map.iterator
      case _ => Iterator.empty

  /** NULL-safe optional BIGINT read (rs.wasNull after getLong). */
  def optLong(rs: ResultSet, idx: Int): Option[Long] =
    val v = rs.getLong(idx)
    if rs.wasNull() then None else Some(v)

  /** Validate a closed ORDER BY clause: comma-separated identifiers, trimmed, each
   *  identifier-validated BEFORE interpolation (defense in depth; callers pass closed
   *  constants only). */
  def safeOrderBy(orderBy: String): String =
    orderBy.split(',').map(_.trim).map(safeIdentifier).mkString(", ")

  /** Deterministic rendered content digest of one table: (rowCount, sha256Hex).
   *  Control-char encoding the synthetic fixture can never contain; content NEVER leaves. */
  def tableDigest(conn: Connection, table: String, orderBy: String): (Long, String) =
    val safeTable = if table.contains('.') then
      val Array(schema, name) = table.split('.')
      s"${safeIdentifier(schema)}.${safeIdentifier(name)}"
    else safeIdentifier(table)
    val safeOrder = safeOrderBy(orderBy)
    val cols = tableColumns(conn, table)
    if cols.isEmpty then throw new M5Failure("table-missing")
    val sel = cols.map(c => safeIdentifier(c)).mkString(", ")
    val rows = queryList(conn, s"SELECT $sel FROM $safeTable ORDER BY $safeOrder") { _ => () } { rs =>
      val b = new StringBuilder
      cols.indices.foreach { i =>
        if i > 0 then b.append('\u001F')
        val v = rs.getObject(i + 1)
        v match
          case null => b.append('N')
          case s: String => b.append('S').append(s.length).append(':').append(s)
          case x: java.lang.Boolean => b.append('B').append(if x then 1 else 0)
          case x: java.lang.Long => b.append('L').append(x)
          case x: java.lang.Integer => b.append('I').append(x)
          case x: java.lang.Double => b.append('D').append(x)
          case x: java.math.BigDecimal => b.append('D').append(x.doubleValue())
          case x: java.sql.Timestamp => b.append('T').append(x.getTime)
          case other =>
            // Closed type token only — never the value, never the class name of foreign types.
            b.append('U')
      }
      b.result()
    }
    val joined = rows.mkString("\u001E")
    val digest = MessageDigest.getInstance("SHA-256").digest(joined.getBytes(StandardCharsets.UTF_8))
    (rows.length.toLong, digest.map(b => f"${b & 0xff}%02x").mkString)

  /** Sequence inventory + states (catalog-driven; identifiers validated before use). */
  def sequenceStates(conn: Connection): List[(String, Long, Boolean)] =
    val names = queryList(conn,
      "SELECT relname FROM pg_class WHERE relkind = 'S' AND relnamespace = 'public'::regnamespace ORDER BY relname") { _ => () }(_.getString(1))
    names.map { n =>
      val safe = safeIdentifier(n)
      val (last, called) = queryOne(conn, s"SELECT last_value, is_called FROM public.$safe")(_ => ()) { rs =>
        (rs.getLong(1), rs.getBoolean(2))
      }.getOrElse((Long.MinValue, false))
      (safe, last, called)
    }

  /** Public base-table inventory (catalog; never the hardcoded list alone). */
  def publicTables(conn: Connection): List[String] =
    queryList(conn,
      """SELECT table_name FROM information_schema.tables
         | WHERE table_schema = 'public' AND table_type = 'BASE TABLE' ORDER BY table_name""".stripMargin) { _ => () }(_.getString(1))

  def rehearsalTables(conn: Connection): List[String] =
    queryList(conn,
      """SELECT table_name FROM information_schema.tables
         | WHERE table_schema = 'm5_rehearsal' AND table_type = 'BASE TABLE' ORDER BY table_name""".stripMargin) { _ => () }(_.getString(1))

  def pgServerVersionNum(conn: Connection): Long =
    queryOne(conn, "SHOW server_version_num")(_ => ())(_.getString(1).toLong).getOrElse(0L)

  /** The routing-stamp singleton state (view_epoch, claim_writes) — the READ-ONLY proof
   *  baseline: a read-only phase must leave it byte-identical (V6 triggers fire on WRITES
   *  only; SELECTs never touch it). Sentinel (-1, -1) if the singleton is absent. */
  def routingStampState(conn: Connection): (Long, Long) =
    queryOne(conn, "SELECT view_epoch, claim_writes FROM routing_stamp ORDER BY id") { _ => () } { rs =>
      (rs.getLong(1), rs.getLong(2))
    }.getOrElse((-1L, -1L))

  // ------------------------------------------------------------------ file helpers (run-private)

  /** Write a fresh-only 0600 file; refuses an existing path or symlink (never overwrites). */
  def writeFreshPrivate(path: Path, content: String): Unit =
    if Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) ||
        Files.isSymbolicLink(path) then
      throw new M5Invocation("output-exists")
    val opts: Seq[java.nio.file.OpenOption] =
      Seq(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
    val out = Files.newOutputStream(path, opts*)
    try out.write(content.getBytes(StandardCharsets.UTF_8))
    finally out.close()
    try Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
    catch case _: UnsupportedOperationException => ()

  /** Append one bounded JSON line to the run-private ledger (CREATE on first write). */
  def appendLedgerLine(path: Path, json: String): Unit =
    val opts: Seq[java.nio.file.OpenOption] =
      Seq(StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE)
    val out = Files.newOutputStream(path, opts*)
    try out.write((json + "\n").getBytes(StandardCharsets.UTF_8))
    finally out.close()

  def ledgerLineCount(path: Path): Long =
    if !Files.isRegularFile(path) || Files.isSymbolicLink(path) then -1L
    else
      val lines = Files.readAllLines(path, StandardCharsets.UTF_8)
      if lines.size() > 1024 then throw new M5Failure("ledger-bound-exceeded")
      var n = 0L
      var i = 0
      while i < lines.size() do
        if lines.get(i).trim.nonEmpty then n += 1
        i += 1
      n

  /** Bounded UTC timestamp for report metadata ONLY (never feeds an assertion). */
  def timestampUtc(): String =
    java.time.format.DateTimeFormatter.ISO_INSTANT.format(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS))

  // ------------------------------------------------------------------ JSON escaping (closed tokens)

  def escapeJson(s: String): String =
    val b = new StringBuilder
    s.foreach {
      case '"' => b.append("\\\"")
      case '\\' => b.append("\\\\")
      case '\n' => b.append("\\n")
      case '\r' => b.append("\\r")
      case '\t' => b.append("\\t")
      case c if c < ' ' => b.append(f"\\u${c.toInt}%04x")
      case c => b.append(c)
    }
    b.result()

  // ------------------------------------------------------------------ expected PG order derivation

  /** Independent re-derivation of the PG projection/window DFS order from the ORACLE node
   *  data, restricted to the VISIBLE set (`hidden` excluded; a node whose parent is hidden
   *  becomes a root — the epsilon-strip rule). Roots by birth DESC then id ASC
   *  (root_sort_key = -root birth millis); children by severity (all 0 in the fixture),
   *  birth ASC, id ASC; pre-order DFS (the PG path rule). This is the PG rule applied to
   *  legacy facts — the legacy orders are asserted against THEIR OWN rules separately
   *  (both order sets kept). */
  def expectedPgDfsOrder(nodes: List[OracleNode], hidden: Set[String]): List[String] =
    val visible = nodes.filterNot(n => hidden.contains(n.id))
    val visibleIds = visible.map(_.id).toSet
    def visibleParent(n: OracleNode): Option[String] = n.parent.filter(visibleIds.contains)
    val childrenOf = visible.groupBy(n => visibleParent(n).getOrElse(""))
    // Roots: visible nodes whose parent is absent OR not visible (stripped edges).
    val roots = visible.filter(n => visibleParent(n).isEmpty).sortBy(n => (-n.born, n.id))
    val out = List.newBuilder[String]
    def walk(n: OracleNode): Unit =
      out += n.id
      childrenOf.getOrElse(n.id, Nil).sortBy(c => (0L, c.born, c.id)).foreach(walk)
    roots.foreach(walk)
    out.result()

  /** Re-check the raw legacy tree_order rule independently: ORDER BY born, node over ALL
   *  nodes rows (pre-visibility). Returns the expected order derived from the node facts. */
  def expectedLegacyTreeOrder(nodes: List[OracleNode]): List[String] =
    nodes.sortBy(n => (n.born, n.id)).map(_.id)

  /** Per-node NUMERIC position difference between two orders (bounded; only nodes present
   *  in BOTH): (nodeId, positionInFirst, positionInSecond) — 0-based indexes — for every
   *  node whose position differs. Expected order differences are reported as EXPLICIT
   *  per-node positions, never lengths-only. */
  def positionDiff(first: List[String], second: List[String]): List[(String, Int, Int)] =
    if first.length > 10000 || second.length > 10000 then
      throw new M5Failure("order-bound-exceeded")
    val firstPos = first.zipWithIndex.toMap
    val secondPos = second.zipWithIndex.toMap
    firstPos.iterator
      .collect {
        case (node, fp) if secondPos.contains(node) && secondPos(node) != fp =>
          (node, fp, secondPos(node))
      }
      .toList
      .sortBy(_._2)

  // ------------------------------------------------------------------ fake Canvas ledger adapter

  /**
   * The run-private counting FAKE Canvas adapter: `create` appends ONE bounded deterministic
   * JSON line to the durable ledger (the only durable remote-effect record) and answers
   * Accepted; `lookup` answers Found iff the uuid is in the ledger (read-only — recovery
   * never creates). NO sockets, NO network, NO clock, NO randomness, NO secrets. The ledger
   * file lives in the rehearsal RUN_DIR (run-private, 0600).
   */
  final class LedgerCanvasAdapter(ledgerPath: Path) extends CanvasAdapter:
    private var nextSeq: Long = ledgerLineCount(ledgerPath).max(0L) + 1L

    /** Bounded structural view of the ledger for assertions (counts + binding shape only).
     *  FAILS CLOSED on a corrupt/unparseable line (never silently skips it). */
    def entries: List[(String, String, String)] =
      if !Files.isRegularFile(ledgerPath) then Nil
      else
        val lines = Files.readAllLines(ledgerPath, StandardCharsets.UTF_8)
        if lines.size() > LedgerCanvasAdapter.MaxLines then
          throw new M5Failure("ledger-bound-exceeded")
        val out = List.newBuilder[(String, String, String)]
        var i = 0
        while i < lines.size() do
          val line = lines.get(i)
          i += 1
          if line.trim.nonEmpty then
            val entry =
              try
                val v = ujson.read(line)
                (v.obj("uuid").str, v.obj("workspace_id").str, v.obj("profile").str)
              catch case NonFatal(_) => throw new M5Failure("ledger-line-corrupt")
            out += entry
        out.result()

    override def create(request: CanvasCreateRequest): cats.effect.IO[CanvasCreateReply] =
      cats.effect.IO {
        // Deterministic synthetic binding check (mirrors the fake adapter's registration rules).
        if request.workspaceId != Oak.value && request.workspaceId != Maple.value then
          throw new M5Failure("fake-binding-workspace")
        if request.profile != "scout" && request.profile != "gardener" then
          throw new M5Failure("fake-binding-profile")
        Creation.validateUuid(request.uuid)
        if nextSeq > LedgerCanvasAdapter.MaxLines then
          throw new M5Failure("ledger-bound-exceeded")
        val seq = nextSeq
        nextSeq += 1L
        val line = ujson.Obj.from(Seq(
          "seq" -> (ujson.Num(seq.toDouble): ujson.Value),
          "uuid" -> (ujson.Str(request.uuid): ujson.Value),
          "conversation_id" -> (ujson.Str(request.conversationId): ujson.Value),
          "workspace_id" -> (ujson.Str(request.workspaceId): ujson.Value),
          "profile" -> (ujson.Str(request.profile): ujson.Value))).render()
        appendLedgerLine(ledgerPath, line)
        CanvasCreateReply.Accepted
      }

    override def lookup(uuid: String, workspaceId: String, profile: String): cats.effect.IO[CanvasLookupReply] =
      cats.effect.IO {
        val found = entries.exists { case (u, w, p) => u == uuid && w == workspaceId && p == profile }
        if found then CanvasLookupReply.Found else CanvasLookupReply.NotFound
      }

    override def close(): Unit = ()

  object LedgerCanvasAdapter:
    /** Bounded synthetic ledger (one create per dispatch; the rehearsal creates at most a
     *  handful — anything beyond this bound is corruption or a runaway, failed closed). */
    val MaxLines: Int = 64

end M5RehearsalSupport