package darkforest.laws

import darkforest.core.*
import darkforest.core.ingest.*
import darkforest.memory.MemoryStore
import darkforest.postgres.{PgStore, PgTestEnv, Seed}
import org.scalacheck.Test

/**
 * Exercises the M3 [[M3Conformance]] discipline rule set against BOTH interpreters with a fixed
 * recorded seed (20250103 — M1 laws used 20250101, M2 reads 20250102), printing per-property and
 * aggregate seed/succeeded/discarded counters for the gate audit (`./verify` greps them by exact
 * qualified name). Fail-closed: no skips, no filtered runs; a failure, a shortfall below 30
 * GENERATED examples or ANY discard on either interpreter fails the run.
 *
 * The PostgreSQL interpreter exercises the full named rule set (7 properties x >= 30 iterations,
 * zero discards) against REAL SQL. M3-J-R5: it reuses ONE migrated PgStore and applies a FULL
 * Seed.seed reset per generated example (isolation) instead of re-running migrations per example;
 * the laws use Prop.forAllNoShrink (bounded failure handling, deterministic original
 * counterexamples) and emit bounded per-example progress diagnostics. On a shared machine that
 * legitimately exceeds munit's 30s per-test default; this raises only the timeout CEILING — the
 * workload, seed, iteration counts and assertions are unchanged. Production query performance is
 * measured separately by the dedicated scale specs, not by this conformance harness.
 */
class M3ConformanceSpec extends munit.FunSuite:

  // The M3 laws construct a fresh seeded store per generated example (isolation without
  // cross-example key collisions). Bounded by design: 7 laws x >= 30 examples x 2 interpreters,
  // small batches and small creation counts per example, explicit clocks everywhere.
  override def munitTimeout: scala.concurrent.duration.Duration =
    import scala.concurrent.duration.*
    300.seconds

  private val cfg = PgTestEnv.get
  private val forest = SyntheticSeed.forestId

  /** Fixed recorded seed: deterministic and auditable (M1 20250101; M2 reads 20250102; M3 20250103). */
  private val fixedSeed: Long = 20250103L

  // The laws register the rule set 'm3-creation-ingest-invariants' (M3Conformance.RuleSetName);
  // discipline qualifies each law with it, and ./verify section (g) matches the qualified names.

  private def parameters: Test.Parameters =
    Test.Parameters.default
      .withInitialSeed(fixedSeed) // fixed seed
      .withMinSuccessfulTests(30) // M3 Discipline: >= 30 GENERATED runs per law per interpreter
      .withMaxSize(20)
      .withMaxDiscardRatio(10f) // safety net only: the generators are total (zero discards possible)

  private def freshMemory(): M3Conformance.M3Store = MemoryStore()

  // M3-J-R5: reuse ONE migrated REAL PgStore across generated examples. PgStore.create applies
  // migrations (idempotent, but not free) and re-running it per example multiplied the PG cost
  // that drove the R3 timeout; the shared store holds NO cached rows (every op opens a fresh
  // connection) and the default close() is a no-op, so per-example isolation comes from a FULL
  // Seed.seed reset before each example (the existing M1/M2 reset mechanism) — a real store, real
  // SQL, no mocks/shortcuts. The laws' per-example close() is a harmless no-op on this default
  // store; afterAll closes the shared store exactly once. Memory keeps a fresh MemoryStore per
  // example (its close is a no-op too), so isolation is unchanged on both interpreters.
  private var sharedPgStore: Option[PgStore] = None
  private def freshPg(): M3Conformance.M3Store =
    val store = sharedPgStore.getOrElse {
      val s = PgStore.create(cfg.url, cfg.user, cfg.password)
      sharedPgStore = Some(s)
      s
    }
    Seed.seed(cfg.url, cfg.user, cfg.password) // full fresh reset per example (isolation)
    store

  override def afterAll(): Unit = sharedPgStore.foreach(_.close())

  private def exercise(makeStore: () => M3Conformance.M3Store, kind: String): Unit =
    val ruleSet = M3Conformance.ruleSet(makeStore, kind)
    // M3-J-R5: bounded run timing (sanitized; no secrets). The per-property counter lines below
    // are UNCHANGED (./verify matches them exactly, anchored at discarded=0), so these only ADD
    // start/end markers around the run.
    val runT0 = System.nanoTime()
    println(s"M3Conformance[$kind]: seed=$fixedSeed run-start")
    val results = Test.checkProperties(parameters, ruleSet.all)
    println(s"M3Conformance[$kind]: seed=$fixedSeed run-end elapsedMs=${(System.nanoTime() - runT0) / 1000000L}")
    assert(results.nonEmpty, s"[$kind] the M3 rule set produced no properties")

    // Report the fixed seed / succeeded / discarded counters per property and in aggregate for
    // the gate audit (./verify matches the exact qualified names below).
    results.foreach { case (name, r) =>
      println(
        s"M3Conformance[$kind]: seed=$fixedSeed property='$name' " +
          s"passed=${r.passed} succeeded=${r.succeeded} discarded=${r.discarded}"
      )
    }
    val succeeded = results.count(_._2.passed)
    val discarded = results.map(_._2.discarded).sum
    println(
      s"M3Conformance[$kind]: seed=$fixedSeed properties=${results.length} " +
        s"succeeded=$succeeded discarded=$discarded"
    )

    // Fail closed: every law must pass, run >= 30 GENERATED examples and discard NOTHING.
    results.foreach { case (name, r) =>
      assert(r.passed, s"[$kind M3 law] '$name' failed (seed=$fixedSeed): $r")
      assert(r.succeeded >= 30,
        s"[$kind M3 law] '$name' ran fewer than 30 generated examples (seed=$fixedSeed): $r")
      assert(r.discarded == 0, s"[$kind M3 law] '$name' discarded examples (seed=$fixedSeed): $r")
    }
    assertEquals(results.length, 7, s"[$kind] the M3 rule set must expose exactly 7 laws")
    assertEquals(succeeded, 7, s"[$kind] all 7 M3 laws must pass (seed=$fixedSeed)")
    assertEquals(discarded, 0, s"[$kind] the M3 discipline run must have zero discards")

  test("memory interpreter satisfies the M3 creation+ingest rule set") {
    exercise(() => freshMemory(), "memory")
  }

  test("postgres interpreter satisfies the M3 creation+ingest rule set") {
    exercise(() => freshPg(), "postgres")
  }

  test("hand-authored observer-first pin: identical durable outcome on both stores") {
    // A small hand-authored scenario (NOT generated): plant + staged observer batch + confirm,
    // pinned byte-for-byte on BOTH interpreters — the same canonical id, journal ops, head,
    // audit trail, rev/ownership and child visibility the laws assert per generated example.
    // M3-J-R2: the hand fixture must itself be CANONICAL 8-4-4-4-12 lowercase hex (exactly 36
    // chars; the earlier fixture carried a spurious fifth group).
    val uuid = "00000000-0000-4000-8000-000000020250"
    val cid = Creation.canonicalId(uuid)
    val conv = ConversationId(cid.value)
    val root = NodeId(cid.value)
    val child = NodeId("session:law-pin-1")
    val t0 = 1700000000.0
    for (kind, make) <- List(("memory", () => freshMemory(): M3Conformance.M3Store),
      ("postgres", () => freshPg(): M3Conformance.M3Store)) do
      val s = make()
      try
        val plant = s.plant(Plant(forest, SyntheticSeed.ana, CommandId("law-pin-p"),
          SyntheticSeed.oak, "scout"), uuid, 1000L)
        assertEquals(plant.view.map(_.phase), Some(CreationPhase.Pending), s"[$kind] plant pending")
        // M3-J-R2: UUID validation pinned at the spec level too — a malformed shape is rejected
        // fail-closed on BOTH interpreters before any receipt or reservation.
        intercept[CreationUuidInvalid] {
          s.plant(Plant(forest, SyntheticSeed.ana, CommandId("law-pin-bad"),
            SyntheticSeed.oak, "scout"), uuid.dropRight(1), 1001L)
        }
        val staged = List(
          IngestEvent(EventId("law-pin-root"), root, t0 + 1000, EventKind.Create,
            EventData.fields(FieldsData(conversation = Some(uuid),
              metadata = Map(MetadataField.Workspace -> "oak")))),
          IngestEvent(EventId("law-pin-child"), child, t0 + 1001, EventKind.Activity,
            EventData.fields(FieldsData(parent = Some(root)))),
        )
        assertEquals(s.accept(forest, staged).isRight, true, s"[$kind] staged batch accepted")
        // Pending: staged rows exist but nothing is public and the journal hint stays blind.
        assertEquals(s.lookup(SyntheticSeed.ana, conv), None, s"[$kind] pending is private")
        assertEquals(s.journal(forest).map(_.op), List("ingest"), s"[$kind] staged journal hint")
        assertEquals(s.journal(forest).map(_.conversationId), List(ConversationId("")),
          s"[$kind] pending hint never discloses")
        assertEquals(s.head(forest), 1L, s"[$kind] staged head")
        assertEquals(s.takeWork(forest, 8, 2000L).map(_.uuid), List(uuid), s"[$kind] dispatch")
        assertEquals(s.settle(forest, uuid, 1L, SettleOutcome.Confirmed, 5000L),
          (SettleReply.Settled(CreationPhase.Confirmed): SettleReply), s"[$kind] settle once")
        assertEquals(s.settle(forest, uuid, 1L, SettleOutcome.Confirmed, 6000L),
          (SettleReply.Stale: SettleReply), s"[$kind] duplicate settle is stale")
        // The ONE authorized outcome: root + child visible, history backfilled, no second head.
        // Decision 2 ([M5-DEMO-CREATOR-20261224-0859]): the confirmed conversation is born
        // EXCLUSIVELY claimed by its persisted ORIGINAL requester (ana) at rev 1 — atomically
        // with creation+Root+node_flat+projection: ONE `confirmed` audit 0 -> 1, the single
        // `create` journal rev 0 -> 1 owner_after = creator, same single head bump/notify; no
        // intermediate unclaimed row, no synthetic claim submission.
        assertEquals(s.journal(forest).map(_.op), List("ingest", "create"), s"[$kind] journal ops")
        assertEquals(s.head(forest), 2L, s"[$kind] head after confirm")
        assertEquals(s.audit(forest).map(_.outcomeKind),
          List(CreationAudit.Planted, CreationAudit.Confirmed), s"[$kind] audit trail")
        assertEquals(s.audit(forest).find(_.outcomeKind == CreationAudit.Confirmed)
          .map(a => (a.revBefore, a.revAfter)),
          Some((CreationAutoClaim.BaselineRev, CreationAutoClaim.ClaimedRev)),
          s"[$kind] confirmed audit reflects 0 -> 1")
        assert(s.audit(forest).forall(_.outcomeKind != "claimed"),
          s"[$kind] no synthetic claim audit")
        assertEquals(s.journal(forest).find(_.op == "create")
          .map(j => (j.revBefore, j.revAfter, j.ownerAfter)),
          Some((CreationAutoClaim.BaselineRev, CreationAutoClaim.ClaimedRev,
            Some(SyntheticSeed.ana))), s"[$kind] create journal carries the auto-claim")
        assertEquals(s.lookup(SyntheticSeed.ana, conv).map(_.claimRev),
          Some(CreationAutoClaim.ClaimedRev), s"[$kind] rev 1")
        assertEquals(s.lookup(SyntheticSeed.ana, conv).map(_.ownership),
          Some(Ownership.Owned(SyntheticSeed.ana): Ownership), s"[$kind] owned by the creator")
        assertEquals(s.resolve(SyntheticSeed.ana, forest, child),
          (ResolveResult.Resolved(conv, CreationAutoClaim.ClaimedRev,
            Ownership.Owned(SyntheticSeed.ana), ConversationStatus.Growing): ResolveResult),
          s"[$kind] child resolves to the creation")
        assert(s.readHistory(SyntheticSeed.ana, forest, child, None, 50).events.nonEmpty,
          s"[$kind] child history backfilled")
        // Telemetry never claims: a late batch still leaves the auto-claim untouched.
        assertEquals(s.accept(forest, List(IngestEvent(EventId("law-pin-late"), child, t0 + 1002,
          EventKind.Activity, EventData.fields(FieldsData(state = Some(RunState.Waiting)))))).isRight,
          true, s"[$kind] late batch accepted")
        assertEquals(s.lookup(SyntheticSeed.ana, conv).map(_.claimRev),
          Some(CreationAutoClaim.ClaimedRev), s"[$kind] telemetry never claims")
        assertEquals(s.lookup(SyntheticSeed.ana, conv).map(_.ownership),
          Some(Ownership.Owned(SyntheticSeed.ana): Ownership), s"[$kind] owner preserved")
      finally
        s.close()
  }