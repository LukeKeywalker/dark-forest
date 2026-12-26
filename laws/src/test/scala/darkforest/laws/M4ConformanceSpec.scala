package darkforest.laws

import darkforest.core.*
import darkforest.core.ingest.*
import darkforest.core.management.*
import darkforest.memory.MemoryStore
import darkforest.postgres.{PgStore, PgTestEnv, Seed}
import org.scalacheck.Test

/**
 * Exercises the M4 [[M4Conformance]] discipline rule set against BOTH interpreters with a fixed
 * recorded seed (20250104 — M1 laws used 20250101, M2 reads 20250102, M3 20250103), printing
 * per-property and aggregate seed/succeeded/discarded counters under the NEW `M4Conformance[...]`
 * prefix for the gate audit (the M1–M3 counter formats are untouched; a later additive `./verify`
 * section will match the M4 names exactly). Fail-closed: no skips, no filtered runs; a failure,
 * a shortfall below 30 GENERATED examples or ANY discard on either interpreter fails the run.
 *
 * The PostgreSQL interpreter exercises the full named rule set (8 properties x >= 30 iterations,
 * zero discards) against REAL SQL, reusing ONE migrated PgStore (created ONCE with the explicit
 * synthetic feature switches) and applying a FULL Seed.seed reset per generated example instead
 * of re-running migrations per example (the M3-J-R5 discipline, extended to the M4 factory
 * overload `PgStore.create(url, user, password, manageConfig, explanationConfig)`). The laws use
 * Prop.forAllNoShrink (bounded failure handling, deterministic original counterexamples) and
 * emit bounded per-example progress diagnostics. On a shared machine that legitimately exceeds
 * munit's 30s per-test default; this raises only the timeout CEILING — the workload, seed,
 * iteration counts and assertions are unchanged. Production query performance is measured
 * separately by the dedicated scale specs, not by this conformance harness.
 *
 * Explicit synthetic switches: BOTH interpreters run the M4 laws with
 * `ManageConfig.Synthetic` / `ExplanationConfig.Synthetic` injected EXPLICITLY (the defaults
 * stay disabled and fail-closed; the hand-authored pin below exercises the disabled switches on
 * both stores). No production paths, no live services: synthetic fixtures only.
 */
class M4ConformanceSpec extends munit.FunSuite:

  // The M4 laws construct a fresh seeded store per generated example (isolation without
  // cross-example key collisions). Bounded by design: 8 laws x >= 30 examples x 2 interpreters,
  // small batches, small job counts and small creation counts per example, explicit clocks
  // everywhere. Runtime target: < 120 s for this spec (the whole bounded sbt slot is 570 s).
  override def munitTimeout: scala.concurrent.duration.Duration =
    import scala.concurrent.duration.*
    300.seconds

  private val cfg = PgTestEnv.get
  private val forest = SyntheticSeed.forestId

  /** Fixed recorded seed: deterministic and auditable (M1 20250101; M2 20250102; M3 20250103;
   *  M4 20250104). */
  private val fixedSeed: Long = 20250104L

  // The laws register the rule set 'm4-management-explain-view-invariants'
  // (M4Conformance.RuleSetName); discipline qualifies each law with it, and the later additive
  // ./verify section matches the qualified names.

  private def parameters: Test.Parameters =
    Test.Parameters.default
      .withInitialSeed(fixedSeed) // fixed seed
      .withMinSuccessfulTests(30) // M4 Discipline: >= 30 GENERATED runs per law per interpreter
      .withMaxSize(20)
      .withMaxDiscardRatio(10f) // safety net only: the generators are total (zero discards possible)

  private def freshMemory(): M4Conformance.M4Store =
    // EXPLICIT synthetic switches; the defaults stay disabled (fail-closed) and are pinned
    // separately below.
    MemoryStore(
      manageConfig = ManageConfig.Synthetic,
      explanationConfig = ExplanationConfig.Synthetic)

  // M4-O: reuse ONE migrated REAL PgStore across generated examples (the M3-J-R5 discipline):
  // PgStore.create applies migrations (idempotent, but not free) and re-running it per example
  // multiplies the PG cost; the shared store holds NO cached rows (every op opens a fresh
  // connection) and per-example isolation comes from a FULL Seed.seed reset before each example
  // (the existing M1/M2/M3 reset mechanism, extended by the V9 tables) — a real store, real
  // SQL, no mocks/shortcuts. The laws' per-example close() is a harmless no-op on this default
  // store; afterAll closes the shared stores exactly once. Memory keeps a fresh MemoryStore per
  // example, so isolation is unchanged on both interpreters.
  private var sharedPgStore: Option[PgStore] = None
  private def freshPg(): M4Conformance.M4Store =
    val store = sharedPgStore.getOrElse {
      val s = PgStore.create(cfg.url, cfg.user, cfg.password,
        ManageConfig.Synthetic, ExplanationConfig.Synthetic)
      sharedPgStore = Some(s)
      s
    }
    Seed.seed(cfg.url, cfg.user, cfg.password) // full fresh reset per example (isolation)
    store

  // The hand-authored pin below needs the DISABLED (default) feature switches on the PG side
  // too: ONE more shared store, created ONCE with the default (disabled) configs.
  private var sharedPgDisabled: Option[PgStore] = None
  private def freshPgDisabled(): PgStore =
    val store = sharedPgDisabled.getOrElse {
      val s = PgStore.create(cfg.url, cfg.user, cfg.password)
      sharedPgDisabled = Some(s)
      s
    }
    Seed.seed(cfg.url, cfg.user, cfg.password)
    store

  override def afterAll(): Unit =
    sharedPgStore.foreach(_.close())
    sharedPgDisabled.foreach(_.close())

  // M4-O3-R5: the PG bridge assigns node_events.seq as a GLOBAL BIGSERIAL (Seed.seed never
  // restarts the sequence), while the memory bridge assigns a per-node max+1. The laws read the
  // ASSIGNED seq back through this resolver (the PgExplanationSpec.eventSeqOf discipline) instead
  // of assuming one; the memory interpreter needs NO resolver (its fixture seqs are
  // deterministic per-node).
  private def pgEventSeq(node: NodeId, kind: String, state: Option[String]): String =
    val props = new java.util.Properties()
    props.setProperty("user", cfg.user)
    props.setProperty("password", cfg.password)
    val conn = java.sql.DriverManager.getConnection(cfg.url, props)
    try
      val sql =
        if state.isDefined then
          "SELECT MIN(seq)::text FROM node_events WHERE node_id = ? AND kind = ? " +
            "AND data::jsonb ->> 'state' = ?"
        else
          "SELECT MIN(seq)::text FROM node_events WHERE node_id = ? AND kind = ?"
      val st = conn.prepareStatement(sql)
      try
        st.setString(1, node.value)
        st.setString(2, kind)
        if state.isDefined then st.setString(3, state.get)
        val rs = st.executeQuery()
        val v = if rs.next() then rs.getString(1) else fail(s"no event $kind/$state on $node")
        rs.close()
        v
      finally st.close()
    finally conn.close()

  private def exercise(makeStore: () => M4Conformance.M4Store, kind: String): Unit =
    val resolver: Option[M4Conformance.SeqResolver] =
      if kind == "postgres" then Some(pgEventSeq) else None
    val ruleSet = M4Conformance.ruleSet(makeStore, kind, resolver)
    // Bounded run timing (sanitized; no secrets). The per-property counter lines below carry
    // the NEW M4 prefix and seed 20250104, so the M1–M3 gate greps are unaffected.
    val runT0 = System.nanoTime()
    println(s"M4Conformance[$kind]: seed=$fixedSeed run-start")
    val results = Test.checkProperties(parameters, ruleSet.all)
    println(s"M4Conformance[$kind]: seed=$fixedSeed run-end elapsedMs=${(System.nanoTime() - runT0) / 1000000L}")
    assert(results.nonEmpty, s"[$kind] the M4 rule set produced no properties")

    // Report the fixed seed / succeeded / discarded counters per property and in aggregate for
    // the gate audit (the later additive ./verify section matches the exact qualified names).
    results.foreach { case (name, r) =>
      println(
        s"M4Conformance[$kind]: seed=$fixedSeed property='$name' " +
          s"passed=${r.passed} succeeded=${r.succeeded} discarded=${r.discarded}"
      )
    }
    val succeeded = results.count(_._2.passed)
    val discarded = results.map(_._2.discarded).sum
    println(
      s"M4Conformance[$kind]: seed=$fixedSeed properties=${results.length} " +
        s"succeeded=$succeeded discarded=$discarded"
    )

    // Fail closed: every law must pass, run >= 30 GENERATED examples and discard NOTHING.
    results.foreach { case (name, r) =>
      assert(r.passed, s"[$kind M4 law] '$name' failed (seed=$fixedSeed): $r")
      assert(r.succeeded >= 30,
        s"[$kind M4 law] '$name' ran fewer than 30 generated examples (seed=$fixedSeed): $r")
      assert(r.discarded == 0, s"[$kind M4 law] '$name' discarded examples (seed=$fixedSeed): $r")
    }
    assertEquals(results.length, 8, s"[$kind] the M4 rule set must expose exactly 8 laws")
    assertEquals(succeeded, 8, s"[$kind] all 8 M4 laws must pass (seed=$fixedSeed)")
    assertEquals(discarded, 0, s"[$kind] the M4 discipline run must have zero discards")

  test("memory interpreter satisfies the M4 management+explanation+view rule set") {
    exercise(() => freshMemory(), "memory")
  }

  test("postgres interpreter satisfies the M4 management+explanation+view rule set") {
    exercise(() => freshPg(), "postgres")
  }

  test("hand-authored disabled-switch pin: identical private refusals on both stores") {
    // A small hand-authored scenario (NOT generated): the DEFAULT (disabled) feature switches
    // refuse EVERY request fail-closed BEFORE any reservation, on BOTH interpreters — the
    // switches are independent of the ACTUAL Read+Manage grant fold, and the refusal receipts
    // are private and idempotent. (Pre-reservation shape validation is pinned by the generated
    // laws on the ENABLED stores, where the validation order is unambiguous.)
    val target = SyntheticSeed.targetConv
    val ana = SyntheticSeed.ana
    val stranger = ActorId("zed-law")
    val uuid = "00000000-0000-4000-8000-000000020251"
    val cid = Creation.canonicalId(uuid)
    val node = NodeId("session:law-pin-20251")
    def disabledStore(): M4Conformance.M4Store =
      MemoryStore(manageConfig = ManageConfig.Disabled, explanationConfig = ExplanationConfig.Disabled)
    for (kind, make) <- List(
        ("memory", () => disabledStore()),
        ("postgres", () => freshPgDisabled(): M4Conformance.M4Store),
      ) do
      val s = make()
      try
        // --- management: disabled refuses before any reservation (nothing stored, key free) ---
        assertEquals(
          s.submit(Command(forest, ana, CommandId("pin-claim"), target, Intent.Claim(7L))).reply,
          Reply.Claimed(8L), s"[$kind] pin claim fixture")
        val refused = s.submitManage(
          ManageRequest(forest, ana, CommandId("pin-mg"), ManageAction.Archive,
            List(ManageTarget(target, 8L))), 1000L)
        assertEquals(refused.results.map(_.outcome),
          List[ManageOutcome](ManageOutcome.Unavailable), s"[$kind] disabled manage refuses")
        assertEquals(refused.replayed, false, s"[$kind] disabled manage reserved nothing")
        assertEquals(s.manageReceipt(ana, forest, CommandId("pin-mg")), None,
          s"[$kind] disabled manage left no receipt")
        assertEquals(s.takeManageWork(forest, 10, 2000L), List(),
          s"[$kind] disabled manage queued no job")
        // A second identical request is still a plain refusal (nothing was reserved).
        val again = s.submitManage(
          ManageRequest(forest, ana, CommandId("pin-mg"), ManageAction.Archive,
            List(ManageTarget(target, 8L))), 3000L)
        assertEquals(again.replayed, false, s"[$kind] disabled manage replay stays unreserved")

        // --- explanation: disabled wins over EVERY other guard; private idempotent receipt ---
        // Materialize a real visible conversation + failure event so ONLY the disabled switch
        // can refuse (the guard fold would otherwise answer Unauthorized/EventNotFound).
        assertEquals(
          s.accept(forest, List(
            IngestEvent(EventId("pin-create"), NodeId("canvas:" + uuid), 1700000000.0,
              EventKind.Create, EventData.fields(FieldsData(
                conversation = Some(uuid),
                metadata = Map(MetadataField.Workspace -> "oak")))),
            IngestEvent(EventId("pin-link"), node, 1700000001.0, EventKind.Activity,
              EventData.fields(FieldsData(parent = Some(NodeId("canvas:" + uuid)),
                activity = Some(RunActivity.Tool)))),
            IngestEvent(EventId("pin-err"), node, 1700000002.0, EventKind.ToolError,
              EventData.fields(FieldsData())),
          )).isRight, true, s"[$kind] pin explanation fixture")
        val journalBase = s.journal(forest).length
        val first = s.requestExplanation(
          ExplanationRequest(forest, ana, CommandId("pin-ex"), cid, node, EventId("2")), 5000L)
        assertEquals(first,
          ExplanationViewOrRefusal.Refused(ExplanationRefusal.Disabled, replayed = false),
          s"[$kind] disabled explanation refuses")
        // Disabled wins over EVERY other guard: even a stranger is Disabled (not Unauthorized).
        assertEquals(
          s.requestExplanation(
            ExplanationRequest(forest, stranger, CommandId("pin-ex2"), cid, node, EventId("2")), 6000L),
          ExplanationViewOrRefusal.Refused(ExplanationRefusal.Disabled, replayed = false),
          s"[$kind] disabled wins over unauthorized")
        // Identical input replays the private refusal (idempotent, re-authorised).
        assertEquals(
          s.requestExplanation(
            ExplanationRequest(forest, ana, CommandId("pin-ex"), cid, node, EventId("2")), 7000L),
          ExplanationViewOrRefusal.Refused(ExplanationRefusal.Disabled, replayed = true),
          s"[$kind] disabled refusal replays privately")
        assertEquals(s.takeExplanationWork(forest, 10, 8000L), List(),
          s"[$kind] disabled explanation scheduled nothing")
        // Neither family ever writes the public projection while disabled.
        assertEquals(s.journal(forest).length, journalBase,
          s"[$kind] disabled features wrote no journal rows")
        assertEquals(s.journal(forest).map(_.op).exists(op => op == "archive" || op == "delete"),
          false, s"[$kind] disabled features wrote no manage effect")
      finally s.close()
  }
