package darkforest.postgres

import darkforest.core.*
import darkforest.core.ingest.*
import darkforest.core.management.*
import java.util.Properties
import scala.collection.mutable.ListBuffer

/**
 * M4-P isolated backup/restore evidence over the REAL PostgreSQL fixture (rewrite plan §4
 * "backup restore"; e2e.md "Rehearsal": "Rehearse restoring a backup ... After a new claim,
 * demonstrate recovery without losing it or resending an external action"). NOT the M5 SQLite
 * import — this spec proves the PostgreSQL `pg_dump | pg_restore` path only.
 *
 * PHASES (selected by `DF_M4_RESTORE_PHASE`; the gated driver is tools/engine/m4-restore.sh,
 * normative evidence contract tools/engine/m4-restore.md):
 *   - `default` (plain `sbt test` / `m4-slot.sh SLUG --pg postgres/testOnly <this>`): builds
 *     the fresh synthetic source state on the default fixture DB through the REAL PgStore and
 *     asserts the baseline invariants. REAL PG assertions, NO skips, NO bypass (PgTestEnv
 *     throws when no fixture is running — the house convention).
 *   - `seed`: the gated driver's SEED phase — the SAME build + baseline invariants against the
 *     default fixture DB; the state is left durable for the dump/restore phase.
 *   - `verify`: the gated driver's VERIFY phase. Connects to BOTH databases and asserts:
 *     catalog-exact table/sequence inventory + independent row counts + deterministic content
 *     equality (rendered SHA-256 digests — NEVER a raw dump diff, and NO row content in any
 *     failure message/diff/log) for ALL tables and identity sequences (last_value +
 *     is_called); owner/revision; history authorization; receipts/replay; NO duplicate effects
 *     / NO dispatch; source unchanged under isolated restore validation writes; and the
 *     recheck-after-explicit-Release — which happens ONLY in the restoration, never against
 *     the source.
 *
 * TRUSTED LOCATIONS ONLY (no alternate database locations, ever):
 *   * `DF_M4_RESTORE_URL` is REJECTED: if it is set the suite fails closed AT INITIALIZATION
 *     (its value is NEVER echoed). The wrapper never passes any database location.
 *   * The source URL from the trusted [[darkforest.postgres.PgTestEnv]] is validated BEFORE
 *     ANY JDBC use to be EXACTLY `jdbc:postgresql://127.0.0.1:<1024..65535>/darkforest` —
 *     no userinfo, no properties, no suffix.
 *   * The restoration target is DERIVED from the validated source: SAME host:port, the FIXED
 *     different database `df_m4_restore_probe` (the wrapper's template0 probe name). Nothing
 *     else is ever connected to.
 *
 * PHASE SEMANTICS FOR A NORMAL `sbt test`: a plain `sbt test` (no DF_M4_RESTORE_PHASE) runs
 * ONLY the `default` phase — build + baseline invariants against the default fixture DB.
 * It NEVER dumps/restores, REJECTS `DF_M4_RESTORE_URL` if set, and its JUnit XML carries the
 * `phase=default` testcase. The `seed`/`verify` phases exist ONLY under the gated driver
 * `tools/engine/m4-restore.sh` (which owns the container-local dump/restore and the per-phase
 * fresh-XML gate); there is no bypass and no silent phase absence.
 *
 * Determinism notes: every clock is caller-supplied; content equality renders every column of
 * every table in ordinal order (control-char encoding the synthetic fixture can never
 * contain) and compares SHA-256 DIGESTS — row content never reaches a diff/message/log;
 * identity-sequence inventory is catalog-verified (pg_class relkind='S'; PG16 pg_sequences
 * does NOT expose is_called) and last_value/is_called are read ONLY from the four fixed
 * allow-listed sequence relations, which pg_dump preserves with setval.
 *
 * Static-only slot: authored, NOT yet compiled or executed.
 */
class M4RestoreSpec extends munit.FunSuite:

  private val cfg = PgTestEnv.get

  private val phase: String = sys.env.getOrElse("DF_M4_RESTORE_PHASE", "default")
  if !Set("default", "seed", "verify").contains(phase) then
    throw new IllegalStateException(s"unknown DF_M4_RESTORE_PHASE '$phase'")

  // ---- trusted-location gate (BEFORE any JDBC use; fail closed) --------------------------
  // An alternate database location is NEVER accepted: DF_M4_RESTORE_URL is rejected if set
  // (its value is never echoed), and the fixture URL must be EXACTLY
  // jdbc:postgresql://127.0.0.1:<1024..65535>/darkforest — no userinfo, no properties,
  // no suffix. The restoration target is derived ONLY from the validated source: same
  // host:port, the FIXED different database `df_m4_restore_probe`.
  private val ProbeDb = "df_m4_restore_probe"
  if sys.env.contains("DF_M4_RESTORE_URL") then
    throw new IllegalStateException(
      "DF_M4_RESTORE_URL is no longer accepted: alternate database locations are forbidden — " +
        "the restoration target is derived ONLY from the validated PgTestEnv fixture URL")
  private val SourceUrlPattern = """^jdbc:postgresql://127\.0\.0\.1:(\d{4,5})/darkforest$""".r
  private val (trustedSourceUrl, sourcePort): (String, Int) = cfg.url match
    case SourceUrlPattern(portStr) if portStr.toInt >= 1024 && portStr.toInt <= 65535 =>
      (cfg.url, portStr.toInt)
    case _ =>
      throw new IllegalStateException(
        "PgTestEnv fixture URL rejected: expected EXACTLY " +
          "jdbc:postgresql://127.0.0.1:<1024..65535>/darkforest " +
          "(no userinfo, no properties, no suffix) — halting before any JDBC use")
  private val trustedTargetUrl: String =
    if phase != "verify" then "" else s"jdbc:postgresql://127.0.0.1:$sourcePort/$ProbeDb"

  private val forest = SyntheticSeed.forestId
  private val oak = SyntheticSeed.oak
  private val maple = SyntheticSeed.maple
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben
  private val rae = SyntheticSeed.rae
  private val target = SyntheticSeed.targetConv

  // ---- synthetic fixture identities (canonical lowercase uuids; never re-minted) ----
  private val U1 = "00000000-0000-4000-8000-0000000000a1" // ingested legacy canvas -> ARCHIVED
  private val U2 = "00000000-0000-4000-8000-0000000000a2" // ingested legacy canvas -> DELETE tombstone
  private val UC1 = "00000000-0000-4000-8000-0000000000c1" // plant (ana) QUEUED, never dispatched
  private val UC2 = "00000000-0000-4000-8000-0000000000c2" // plant (ben) DISPATCHED, still PENDING
  private val UC3 = "00000000-0000-4000-8000-0000000000c3" // unauthorized plant (rae/maple) refusal
  private val cid1 = ConversationId("canvas:" + U1)
  private val cid2 = ConversationId("canvas:" + U2)
  private val s1 = NodeId("session:m4-s1")
  private val T0 = 1700000000.0

  /** Every public table of the migrated fixture (V1..V9) — ALL are compared, no exemptions. */
  private val Tables: List[String] = List(
    "schema_migrations", "forests", "workspaces", "membership_grants", "conversations",
    "events", "receipts", "audit", "journal", "nodes", "node_events", "node_graves",
    "node_flat", "routing_stamp", "routing_stamp_queue", "creations", "creation_refusals",
    "ingest_events", "ingest_nodes", "ingest_managed", "ingest_meta", "managed_state",
    "manage_jobs", "manage_receipts", "manage_receipt_results", "explanation_jobs",
    "explanation_report_items", "explanation_refusals",
  )

  /** The BIGSERIAL identity sequences the fixture owns. BIGSERIAL on `<table>.seq` names the
   *  sequence `<table>_seq_seq` (table_column_seq) — the exact PG16 relation names. Values
   *  (last_value/is_called) are read ONLY from these fixed allow-listed relations: pg_sequences
   *  in PG16 does NOT expose is_called, so the inventory is catalog-verified (pg_class
   *  relkind='S') and the values come from direct relation reads. */
  private val IdentitySequences: Set[String] =
    Set("events_seq_seq", "audit_seq_seq", "journal_seq_seq", "node_events_seq_seq")

  // ---- connection helpers (independent evidence; never a second production path) ----

  private def props: Properties =
    val p = new Properties()
    p.setProperty("user", cfg.user)
    p.setProperty("password", cfg.password)
    p

  private def withConn[A](url: String)(f: java.sql.Connection => A): A =
    val conn = java.sql.DriverManager.getConnection(url, props)
    try f(conn)
    finally conn.close()

  private def countAt(url: String, sql: String): Long =
    withConn(url) { conn =>
      val st = conn.createStatement()
      try
        val rs = st.executeQuery(sql)
        val n = if rs.next() then rs.getLong(1) else -1L
        rs.close()
        n
      finally st.close()
    }

  private def rowFlags(url: String, convId: ConversationId): (Boolean, Boolean, Option[String], Long) =
    withConn(url) { conn =>
      val ps = conn.prepareStatement(
        "SELECT archived, hidden, owner_id, claim_rev FROM conversations WHERE conversation_id = ?")
      try
        ps.setString(1, convId.value)
        val rs = ps.executeQuery()
        val r =
          if !rs.next() then (false, false, None, -1L)
          else (rs.getBoolean(1), rs.getBoolean(2), Option(rs.getString(3)), rs.getLong(4))
        rs.close()
        r
      finally ps.close()
    }

  /** Opaque decimal node_events.seq of one bridged event (read back; never assumed). */
  private def eventSeqOf(url: String, node: NodeId, kind: String): String =
    withConn(url) { conn =>
      val ps = conn.prepareStatement(
        "SELECT MIN(seq)::text FROM node_events WHERE node_id = ? AND kind = ?")
      try
        ps.setString(1, node.value); ps.setString(2, kind)
        val rs = ps.executeQuery()
        val v = if rs.next() then rs.getString(1) else fail(s"no $kind event on $node")
        rs.close()
        v
      finally ps.close()
    }

  // ---- deterministic content equality (ALL tables, ordinal column order) ----------------

  private def columnCount(url: String, table: String): Int =
    withConn(url) { conn =>
      val ps = conn.prepareStatement(
        "SELECT count(*) FROM information_schema.columns " +
          "WHERE table_schema = 'public' AND table_name = ?")
      try
        ps.setString(1, table)
        val rs = ps.executeQuery()
        val n = if rs.next() then rs.getInt(1) else 0
        rs.close()
        n
      finally ps.close()
    }

  private def cell(rs: java.sql.ResultSet, i: Int): String =
    val v = rs.getObject(i)
    // Control-char framing: the synthetic fixture can never contain \u0001/\u0002/\u0003.
    if v == null then "\u0001NULL\u0001" else v.toString

  private def sha256Hex(s: String): String =
    val d = java.security.MessageDigest.getInstance("SHA-256")
    d.digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8))
      .map(b => f"$b%02x").mkString

  /** (row count, SHA-256 DIGEST of the canonical ordered rendering of EVERY column).
   *  The rendered content itself NEVER leaves this method: only the digest is compared or
   *  reported, so no failure message/diff/log can ever carry row content. */
  private def fingerprint(url: String, table: String): (Long, String) =
    val n = columnCount(url, table)
    assert(n > 0, s"table $table has no columns")
    val order = (1 to n).mkString(", ")
    withConn(url) { conn =>
      val st = conn.createStatement()
      try
        val rs = st.executeQuery(s"SELECT * FROM $table ORDER BY $order")
        val rows = ListBuffer.newBuilder[String]
        var count = 0L
        while rs.next() do
          count += 1
          rows += (1 to n).map(i => cell(rs, i)).mkString("\u0003")
        val out = (count, sha256Hex(rows.result().mkString("\n")))
        rs.close()
        out
      finally st.close()
    }

  private def sourceSnapshot(): Map[String, (Long, String)] =
    Tables.map(t => t -> fingerprint(trustedSourceUrl, t)).toMap

  /** LIVE catalog inventory of public base tables (never the hardcoded list alone). */
  private def catalogTables(url: String): Set[String] =
    withConn(url) { conn =>
      val st = conn.createStatement()
      try
        val rs = st.executeQuery(
          "SELECT table_name FROM information_schema.tables " +
            "WHERE table_schema = 'public' AND table_type = 'BASE TABLE'")
        val b = Set.newBuilder[String]
        while rs.next() do b += rs.getString(1)
        val out = b.result()
        rs.close()
        out
      finally st.close()
    }

  /** Applied-migration inventory (schema_migrations, ordered). */
  private def migrationVersions(url: String): List[String] =
    withConn(url) { conn =>
      val st = conn.createStatement()
      try
        val rs = st.executeQuery("SELECT version FROM schema_migrations ORDER BY version")
        val b = List.newBuilder[String]
        while rs.next() do b += rs.getString(1)
        val out = b.result()
        rs.close()
        out
      finally st.close()
    }

  /** Catalog sequence inventory (pg_class relkind='S'). PG16 pg_sequences does NOT expose
   *  is_called, so the inventory is catalog-verified here and the VALUES are read only from
   *  the fixed allow-listed relations below. */
  private def catalogSequences(url: String): Set[String] =
    withConn(url) { conn =>
      val st = conn.createStatement()
      try
        val rs = st.executeQuery(
          "SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace " +
            "WHERE c.relkind = 'S' AND n.nspname = 'public'")
        val b = Set.newBuilder[String]
        while rs.next() do b += rs.getString(1)
        val out = b.result()
        rs.close()
        out
      finally st.close()
    }

  /** (last_value, is_called) read ONLY from the four FIXED allow-listed sequence relations
   *  (the names come from the hardcoded [[IdentitySequences]] set — never from any input). */
  private def sequenceStates(url: String): Map[String, (Long, Boolean)] =
    IdentitySequences.toList.sorted.map { name =>
      name -> withConn(url) { conn =>
        val st = conn.createStatement()
        try
          val rs = st.executeQuery(s"SELECT last_value, is_called FROM public.$name")
          val v = if rs.next() then (rs.getLong(1), rs.getBoolean(2))
                  else fail(s"missing sequence relation $name")
          rs.close()
          v
        finally st.close()
      }
    }.toMap

  // ---- the source build (default + seed phases) -------------------------------------------

  private def buildSource(): PgStore =
    val store = new PgStore(trustedSourceUrl, cfg.user, cfg.password,
      manageConfig = ManageConfig.Synthetic, explanationConfig = ExplanationConfig.Synthetic)
    store.ensureSchema()
    Seed.seed(trustedSourceUrl, cfg.user, cfg.password)

    // 1) claim family: receipt + audit + journal + head (ana claims the free M1 target 7 -> 8).
    assertEquals(
      store.submit(Command(forest, ana, CommandId("restore-claim"), target, Intent.Claim(7L))).reply,
      Reply.Claimed(8L))

    // 2) ingest batch A: materialized legacy canvas U1 in oak + a linked session node whose
    //    winning tool error later backs the explanation request.
    assert(store.accept(forest, List(
      IngestEvent(EventId("e-m4-create1"), NodeId("canvas:" + U1), T0 + 10, EventKind.Create,
        EventData.fields(FieldsData(
          conversation = Some(U1), metadata = Map(MetadataField.Workspace -> "oak")))),
      IngestEvent(EventId("e-m4-link1"), s1, T0 + 11, EventKind.Activity,
        EventData.fields(FieldsData(
          parent = Some(NodeId("canvas:" + U1)), activity = Some(RunActivity.Tool)))),
      IngestEvent(EventId("e-m4-err1"), s1, T0 + 12, EventKind.ToolError,
        EventData.fields(FieldsData())),
    )).isRight)

    // 3) legacy-materialized eligibility: ana claims U1 at rev 0 -> 1.
    assertEquals(
      store.submit(Command(forest, ana, CommandId("restore-claim1"), cid1, Intent.Claim(0L))).reply,
      Reply.Claimed(1L))

    // 4) explanation ex-1: request -> dispatch -> Ready settle (BEFORE the archive hides U1).
    val seq1 = eventSeqOf(trustedSourceUrl, s1, "tool error")
    val exReq = ExplanationRequest(forest, ana, CommandId("restore-ex1"), cid1, s1, EventId(seq1))
    store.requestExplanation(exReq, 1200L) match
      case ExplanationViewOrRefusal.Job(view) => assertEquals(view.state, ExplanationState.Pending)
      case other => fail(s"expected an explanation job, got $other")
    val exJobs = store.takeExplanationWork(forest, 10, 1300L)
    assertEquals(exJobs.map(_.commandId.value), List("restore-ex1"))
    assertEquals(store.settleExplanation(forest, ana, CommandId("restore-ex1"), exJobs.head.attempt,
      ExplanationSettleOutcome.Ready(ExplanationReport(
        "The run failed on a tool error.",
        List("A bounded warning."),
        List(ExplanationEvidence(EventId(seq1), "tool error at step one")))), 1400L),
      ExplanationSettleReply.Settled(ExplanationState.Ready))
    // ex-2 stays QUEUED (never dispatched): an outbox job awaiting reconciliation.
    store.requestExplanation(
      ExplanationRequest(forest, ana, CommandId("restore-ex2"), cid1, s1, EventId(seq1)), 1500L) match
      case ExplanationViewOrRefusal.Job(view) => assertEquals(view.state, ExplanationState.Pending)
      case other => fail(s"expected an explanation job, got $other")

    // 5) creation outbox: UC2 (ben, planted EARLIER) is the ONLY job takeWork(limit=1) may
    //    dispatch; UC1 (ana, planted later) stays QUEUED with attempts 0 forever.
    assertEquals(
      store.plant(Plant(forest, ben, CommandId("restore-plant2"), oak, "gardener"), UC2, 2000L).view
        .map(_.phase), Some(CreationPhase.Pending))
    assertEquals(
      store.plant(Plant(forest, ana, CommandId("restore-plant1"), oak, "scout"), UC1, 2100L).view
        .map(_.phase), Some(CreationPhase.Pending))
    assertEquals(store.takeWork(forest, 1, 2200L).map(_.uuid), List(UC2))
    // 6) unauthorized plant in an ungranted workspace: a PRIVATE refusal receipt, no disclosure.
    assertEquals(
      store.plant(Plant(forest, rae, CommandId("restore-plant3"), maple, "scout"), UC3, 2300L),
      PlantOutcome.Unavailable)

    // 7) management: archive U1 (owner rev 1), then delete U2 -> terminal tombstone.
    val archReply = store.submitManage(ManageRequest(forest, ana, CommandId("restore-mg-arch"),
      ManageAction.Archive, List(ManageTarget(cid1, 1L))), 2500L)
    assertEquals(archReply.results.map(_.outcome), List(ManageOutcome.Accepted(1L): ManageOutcome))
    val archJob = store.takeManageWork(forest, 10, 2600L).head
    assertEquals(store.settleManage(archJob.forestId, archJob.actor, archJob.commandId,
      archJob.conversationId, archJob.attempt, ManageSettleOutcome.Applied, 2700L),
      ManageSettleReply.Applied(ManageAction.Archive))

    assert(store.accept(forest, List(
      IngestEvent(EventId("e-m4-create2"), NodeId("canvas:" + U2), T0 + 20, EventKind.Create,
        EventData.fields(FieldsData(
          conversation = Some(U2), metadata = Map(MetadataField.Workspace -> "oak")))),
    )).isRight)
    assertEquals(
      store.submit(Command(forest, ana, CommandId("restore-claim2"), cid2, Intent.Claim(0L))).reply,
      Reply.Claimed(1L))
    val delReply = store.submitManage(ManageRequest(forest, ana, CommandId("restore-mg-del"),
      ManageAction.Delete, List(ManageTarget(cid2, 1L))), 2800L)
    assertEquals(delReply.results.map(_.outcome), List(ManageOutcome.Accepted(1L): ManageOutcome))
    val delJob = store.takeManageWork(forest, 10, 2900L).head
    assertEquals(store.settleManage(delJob.forestId, delJob.actor, delJob.commandId,
      delJob.conversationId, delJob.attempt, ManageSettleOutcome.Applied, 3000L),
      ManageSettleReply.Applied(ManageAction.Delete))
    store
  end buildSource

  // ---- baseline invariants (default/seed on the source; verify on BOTH) -------------------

  private def assertInvariants(store: PgStore, url: String): Unit =
    // owner/revision facts
    assertEquals(store.lookup(ana, target).map(_.ownership), Some(Ownership.Owned(ana): Ownership))
    assertEquals(store.lookup(ana, target).map(_.claimRev), Some(8L))
    assertEquals(rowFlags(url, cid1), (true, true, Some(ana.value), 1L)) // archived + hidden
    assertEquals(rowFlags(url, cid2), (true, true, Some(ana.value), 1L)) // terminal tombstone
    assertEquals(countAt(url, "SELECT count(*) FROM managed_state " +
      "WHERE state = 'deleted' AND action = 'delete'"), 1L)
    // max revision maintained
    assertEquals(countAt(url, "SELECT max(claim_rev) FROM conversations"), 8L)
    // history authorization: rae reads the target history; NO maple access anywhere; hidden secret.
    assertEquals(store.history(rae, target, 10).map(_.length), Some(3))
    assertEquals(store.lookup(rae, SyntheticSeed.mapleConv), None)
    assertEquals(store.history(rae, SyntheticSeed.mapleConv, 5), None)
    assertEquals(store.lookup(ana, SyntheticForest.secretConv), None)
    // receipts + replay records
    assert(store.receipt(ana, CommandId("restore-claim")).isDefined)
    assertEquals(store.receipt(rae, CommandId("restore-claim")), None)
    // creation outbox awaiting reconciliation: UC1 queued/never dispatched; UC2 dispatched/pending.
    assertEquals(countAt(url, "SELECT count(*) FROM creations " +
      "WHERE dispatch_state = 'queued' AND attempts = 0"), 1L)
    assertEquals(countAt(url, "SELECT count(*) FROM creations " +
      "WHERE dispatch_state = 'dispatched' AND phase = 'pending'"), 1L)
    assertEquals(store.status(ben, forest, CommandId("restore-plant2")).map(_.phase),
      Some(CreationPhase.Pending))
    assertEquals(store.status(ana, forest, CommandId("restore-plant1")).map(_.phase),
      Some(CreationPhase.Pending))
    // private refusal receipt (rae/maple), no uuid disclosure
    assertEquals(countAt(url, "SELECT count(*) FROM creation_refusals"), 1L)
    assertEquals(countAt(url, "SELECT count(*) FROM creations WHERE uuid = '" + UC3 + "'"), 0L)
    // management + explanation durable state
    assertEquals(countAt(url, "SELECT count(*) FROM manage_jobs"), 2L)
    assert(countAt(url, "SELECT count(*) FROM manage_receipts") >= 1L)
    // ex-1 settled Ready (DURABLE job fact); ex-2 queued and NEVER dispatched. The
    // requester-only status lookup re-authorises against CURRENT visibility: after the
    // archive hid U1 it answers None for BOTH jobs (no state/report leak).
    assertEquals(countAt(url, "SELECT count(*) FROM explanation_jobs WHERE state = 'ready'"), 1L)
    assertEquals(countAt(url, "SELECT count(*) FROM explanation_jobs WHERE state = 'pending'"), 1L)
    assertEquals(countAt(url, "SELECT count(*) FROM explanation_jobs " +
      "WHERE state = 'dispatched'"), 0L)
    assertEquals(store.explanationStatus(ana, forest, CommandId("restore-ex1")), None)
    assertEquals(store.explanationStatus(ana, forest, CommandId("restore-ex2")), None)
    // grants survived (M1 memberships: ana 4 + ben 4 + rae 1 permission rows)
    assertEquals(countAt(url, "SELECT count(*) FROM membership_grants"), 9L)
    // ingest + projection facts
    assert(countAt(url, "SELECT count(*) FROM ingest_events") >= 4L)
    assert(store.head(forest) > 0L)
    assert(store.audit(forest).nonEmpty)
    // read-only abandoned-dispatch recovery: the dispatched-pending job is rediscoverable and a
    // duplicate lookup is safe (NEVER a state change).
    val ab1 = store.abandoned(forest, 2500L, 10)
    assertEquals(ab1.map(_.uuid), List(UC2))
    assertEquals(ab1.map(_.attempt), List(1L))
    assertEquals(store.abandoned(forest, 2500L, 10), ab1)
  end assertInvariants

  // ---- phases ------------------------------------------------------------------------------

  test(s"M4 restore evidence case (phase=$phase; real PG assertions)") {
    // Known inventory pinned by the fixture contract — drift is a loud failure, never a skip.
    assertEquals(Tables.size, 28)
    assertEquals(IdentitySequences.size, 4)
    assertEquals(Migrations.Versions.size, 9)
    if phase == "verify" then
      // The verify phase NEVER re-seeds or re-builds: the seed phase left the source durable.
      val sourceStore = new PgStore(trustedSourceUrl, cfg.user, cfg.password,
        manageConfig = ManageConfig.Synthetic, explanationConfig = ExplanationConfig.Synthetic)
      val targetStore = new PgStore(trustedTargetUrl, cfg.user, cfg.password,
        manageConfig = ManageConfig.Synthetic, explanationConfig = ExplanationConfig.Synthetic)

      // (0) source snapshot BEFORE any restore-validation write (source-unchanged baseline).
      //     The verify phase NEVER mutates the source to achieve restoration.
      val srcBefore = sourceSnapshot()
      val seqBefore = sequenceStates(trustedSourceUrl)

      // (0a) CATALOG inventory (never the hardcoded list alone): the LIVE catalog must carry
      //      EXACTLY the known table set — no missing table, no unexpected extra — on BOTH
      //      databases, plus the exact applied-migration inventory and the EXACT sequence
      //      inventory (the four fixture identities, catalog-verified, and nothing else).
      for url <- List(trustedSourceUrl, trustedTargetUrl) do
        assertEquals(catalogTables(url), Tables.toSet,
          "public base-table inventory mismatch (catalog vs known inventory)")
        assertEquals(migrationVersions(url), Migrations.Versions,
          "schema_migrations inventory mismatch")
        assertEquals(catalogSequences(url), IdentitySequences,
          "public sequence inventory mismatch (catalog)")

      // (1) independent row counts + deterministic content equality for ALL tables
      //     (rendered content + sequence last_value/is_called below — NEVER a raw dump diff).
      for t <- Tables do
        val (sc, sf) = srcBefore(t)
        val (tc, tf) = fingerprint(trustedTargetUrl, t)
        assertEquals(tc, sc, s"row count mismatch for table $t (target vs source)")
        assertEquals(tf, sf, s"content digest mismatch for table $t (target vs source)")

      // (2) identity sequences: EXACT four-name catalog inventory on BOTH databases (checked
      //     in (0a)); last_value/is_called read ONLY from the fixed allow-listed relations.
      val seqAfter = sequenceStates(trustedTargetUrl)
      assertEquals(seqAfter.keySet, seqBefore.keySet, "sequence set mismatch")
      for (name, state) <- seqBefore do
        assertEquals(seqAfter(name), state, s"sequence $name state mismatch (last_value/is_called)")

      // (3) owner/revision + history authorization + receipts on the RESTORATION.
      assertInvariants(targetStore, trustedTargetUrl)

      // (4) NO duplicate effects / NO dispatch: replays + stale settles change nothing.
      val journalBefore = countAt(trustedTargetUrl, "SELECT count(*) FROM journal")
      val auditBefore = countAt(trustedTargetUrl, "SELECT count(*) FROM audit")
      val creationsBefore = fingerprint(trustedTargetUrl, "creations")
      val headBefore = countAt(trustedTargetUrl, "SELECT head FROM forests WHERE forest_id = 'main'")
      // exact-input replays replay the recorded outcome without re-applying.
      val replayClaim = targetStore.submit(
        Command(forest, ana, CommandId("restore-claim"), target, Intent.Claim(7L)))
      assertEquals(replayClaim.replayed, true)
      assertEquals(replayClaim.reply, Reply.Claimed(8L))
      val replayPlant = targetStore.plant(
        Plant(forest, ana, CommandId("restore-plant1"), oak, "scout"), UC1, 9999L)
      assertEquals(replayPlant.replayed, true)
      // stale CAS settles are absorbed (never a second effect).
      assertEquals(targetStore.settle(forest, UC2, 999L, SettleOutcome.Confirmed, 9999L),
        SettleReply.Stale)
      assertEquals(targetStore.settleManage(forest, ana, CommandId("restore-mg-arch"), cid1,
        999L, ManageSettleOutcome.Applied, 9999L), ManageSettleReply.Stale)
      assertEquals(targetStore.settleExplanation(forest, ana, CommandId("restore-ex1"), 999L,
        ExplanationSettleOutcome.Failed("stale"), 9999L), ExplanationSettleReply.Stale)
      assertEquals(countAt(trustedTargetUrl, "SELECT count(*) FROM journal"), journalBefore)
      assertEquals(countAt(trustedTargetUrl, "SELECT count(*) FROM audit"), auditBefore)
      assertEquals(countAt(trustedTargetUrl, "SELECT head FROM forests WHERE forest_id = 'main'"), headBefore)
      assertEquals(fingerprint(trustedTargetUrl, "creations"), creationsBefore)

      // (5) recheck after explicit Release — ONLY in the restoration, never on the source.
      //     Release is OWNER-EXPLICIT: only the exact owner at the CURRENT revision releases.
      assertEquals(
        targetStore.submit(Command(forest, ana, CommandId("restore-release"), target,
          Intent.Release(8L))).reply,
        Reply.Released(9L))
      assertEquals(targetStore.lookup(ana, target).map(_.ownership),
        Some(Ownership.Unowned: Ownership))
      assertEquals(targetStore.lookup(ana, target).map(_.claimRev), Some(9L))
      // Claim-family recheck (Decision.decide: the revision check PRECEDES ownership, so the
      // two foreign attempts have EXACT, distinct replies — no OR of conflicting responses):
      //   * a foreign STALE release (observed rev 8 != current 9) is exactly Conflict(Unowned, 9);
      //   * a foreign release at the CURRENT revision is exactly NotOwner(current rev).
      val foreignStale = targetStore.submit(Command(forest, ben, CommandId("restore-rel-bad"),
        target, Intent.Release(8L)))
      assertEquals(foreignStale.reply, Reply.Conflict(Ownership.Unowned, 9L))
      val foreignCurrent = targetStore.submit(Command(forest, ben, CommandId("restore-rel-cur"),
        target, Intent.Release(9L)))
      assertEquals(foreignCurrent.reply, Reply.NotOwner(9L))

      // (6) source UNCHANGED under the isolated restore validation writes (digests only).
      val srcAfter = sourceSnapshot()
      assertEquals(srcAfter.keySet, srcBefore.keySet)
      for t <- Tables do
        assertEquals(srcAfter(t), srcBefore(t), s"SOURCE table $t digest changed during verify writes")
      assertEquals(sequenceStates(trustedSourceUrl), seqBefore)
      // the source still shows ana owning the target at rev 8 (the Release lived only in the probe).
      assertEquals(sourceStore.lookup(ana, target).map(_.ownership),
        Some(Ownership.Owned(ana): Ownership))
      assertEquals(sourceStore.lookup(ana, target).map(_.claimRev), Some(8L))
    else
      // default / seed: build the source through the REAL PgStore and assert the baseline.
      // (A plain `sbt test` runs ONLY this path — no dump/restore; DF_M4_RESTORE_URL is rejected.)
      val store = buildSource()
      // Catalog inventory on the source too: exact known table set + migration inventory +
      // exact sequence inventory (a missing table fails via the catalog, not just the list).
      assertEquals(catalogTables(trustedSourceUrl), Tables.toSet,
        "public base-table inventory mismatch (catalog vs known inventory)")
      assertEquals(migrationVersions(trustedSourceUrl), Migrations.Versions,
        "schema_migrations inventory mismatch")
      assertEquals(catalogSequences(trustedSourceUrl), IdentitySequences,
        "public sequence inventory mismatch (catalog)")
      assertInvariants(store, trustedSourceUrl)
  }
