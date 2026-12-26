package darkforest.laws

import darkforest.core.*
import darkforest.memory.MemoryStore
import darkforest.postgres.{PgStore, PgTestEnv, Seed}
import org.scalacheck.Test

/**
 * Exercises the M2 [[ReadConformance]] rule set against BOTH interpreters with a fixed initial
 * seed (reproducible, auditable), and pins the hand-authored expected IDs for every change
 * class on both stores — including cross-store window equality, denials and hidden-ancestor
 * invisibility. Fail-closed: no skips, no filtered runs; a failure on either interpreter fails.
 */
class ReadConformanceSpec extends munit.FunSuite:

  // The PostgreSQL interpreter exercises the full named rule set (10 properties x 30 iterations,
  // fixed seed 20250102, zero discards) against REAL SQL, constructing a freshly seeded store per
  // iteration. On a shared machine that legitimately exceeds munit's 30s per-test default. This
  // raises only the timeout CEILING — the workload, seed, iteration counts and assertions are
  // unchanged. Production query performance is measured separately by PgReadsScaleSpec (real
  // EXPLAIN plans + warm p95 vs the 500ms budget), not by this conformance harness.
  override def munitTimeout: scala.concurrent.duration.Duration =
    import scala.concurrent.duration.*
    300.seconds

  private val cfg = PgTestEnv.get
  private val forest = SyntheticSeed.forestId
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben

  private val a = SyntheticForest.nodeA
  private val a1 = SyntheticForest.nodeA1
  private val a11 = SyntheticForest.nodeA11
  private val a2 = SyntheticForest.nodeA2
  private val b = SyntheticForest.nodeB
  private val b1 = SyntheticForest.nodeB1
  private val old = SyntheticForest.nodeOld
  private val newNode = NodeId("n-law-spec-new")

  /** Fixed initial seed: deterministic and auditable (M1 laws used 20250101; M2 reads use 20250102). */
  private val fixedSeed: Long = 20250102L

  private def parameters: Test.Parameters =
    Test.Parameters.default
      .withInitialSeed(fixedSeed)
      .withMinSuccessfulTests(30) // M2 Discipline: >= 30 runs per interpreter, zero discards
      .withMaxSize(20)
      .withMaxDiscardRatio(10f)

  private def freshMemory(): ForestReadStore = MemoryStore()

  private def freshPg(): ForestReadStore =
    val store = PgStore.create(cfg.url, cfg.user, cfg.password)
    Seed.seed(cfg.url, cfg.user, cfg.password)
    store

  private def exercise(makeStore: () => ForestReadStore, kind: String): Unit =
    val ruleSet = ReadConformance.ruleSet(makeStore)
    val results = Test.checkProperties(parameters, ruleSet.all)
    assert(results.nonEmpty, s"[$kind] the read rule set produced no properties")
    results.foreach { case (name, r) =>
      println(
        s"ReadConformance[$kind]: seed=$fixedSeed property='$name' " +
          s"passed=${r.passed} succeeded=${r.succeeded} discarded=${r.discarded}"
      )
    }
    val succeeded = results.count(_._2.passed)
    val discarded = results.map(_._2.discarded).sum
    println(s"ReadConformance[$kind]: seed=$fixedSeed properties=${results.length} " +
      s"succeeded=$succeeded discarded=$discarded")
    results.foreach { case (name, r) =>
      assert(r.passed, s"[$kind read law] '$name' failed (seed=$fixedSeed): $r")
    }

  private def ids(page: WindowPage): List[NodeId] = page.nodes.map(_.id)

  private def fullWindow(s: ForestReadStore): WindowPage =
    s.window(ana, forest, WindowRequest(anchor = None, after = 100))

  test("memory interpreter satisfies the M2 read rule set") {
    exercise(() => freshMemory(), "memory")
  }

  test("postgres interpreter satisfies the M2 read rule set") {
    exercise(() => freshPg(), "postgres")
  }

  test("hand-authored expected IDs: every change class on both stores, with cross-store equality") {
    val factories = List(("memory", () => freshMemory(): ForestReadStore),
      ("postgres", () => freshPg(): ForestReadStore))
    for (kind, make) <- factories do
      val s = make()
      // Baseline: the fixture's hand-authored DFS order (m2-reads.md §2).
      assertEquals(ids(fullWindow(s)), ReadConformance.fullOrder, s"[$kind] baseline order")
      // Failed && Unclaimed expands to exactly the failed unclaimed root.
      assertEquals(
        ids(s.window(ana, forest, WindowRequest(anchor = None, after = 100,
          predicates = Set(ReadPredicate.Failed, ReadPredicate.Unclaimed)))),
        List(a), s"[$kind] Failed&&Unclaimed")

    for (kind, make) <- factories do
      val s = make()
      s.submit(Command(forest, ana, CommandId("sp-c1"), SyntheticSeed.targetConv,
        Intent.Claim(SyntheticSeed.targetRev)))
      val page = fullWindow(s)
      assertEquals(ids(page), ReadConformance.fullOrder, s"[$kind] claim keeps order")
      val rowA = page.nodes.find(_.id == a).get
      assertEquals(rowA.owner, Ownership.Owned(ana))
      assertEquals(rowA.claimRev, 8L)

    for (kind, make) <- factories do
      val s = make()
      s.updateSeverity(a1, 30L)
      assertEquals(ids(fullWindow(s)), List(b, b1, a, a1, a11, a2, old), s"[$kind] severity reorder")

    for (kind, make) <- factories do
      val s = make()
      s.addNode(TreeNode(newNode, forest, SyntheticSeed.oak, SyntheticSeed.otherOakConv,
        NodeKind.Root, None, ConversationStatus.Growing, archived = false, hidden = false,
        birth = 500L, severity = 0L))
      assertEquals(ids(fullWindow(s)), newNode :: ReadConformance.fullOrder, s"[$kind] new root")

    for (kind, make) <- factories do
      val s = make()
      assertEquals(s.removeNode(a1), 2, s"[$kind] removed subtree size")
      assertEquals(ids(fullWindow(s)), List(b, b1, a, a2, old), s"[$kind] removal order")
      val fallback = s.window(ana, forest, WindowRequest(anchor = Some(a1), before = 2, after = 2))
      assertEquals(fallback.anchorHit, false, s"[$kind] removed anchor")
      assertEquals(fallback.anchorNeighbor, Some(a2), s"[$kind] neighbor fallback")

    // Cross-store window equality on identical requests over identical seeded state.
    val mem = freshMemory()
    val pg = freshPg()
    val requests = List(
      WindowRequest(anchor = None, after = 100),
      WindowRequest(anchor = Some(a), before = 2, after = 3),
      WindowRequest(anchor = None, after = 100, predicates = Set(ReadPredicate.Failed, ReadPredicate.Unclaimed)),
      WindowRequest(anchor = None, after = 100, folds = Set(a)),
      WindowRequest(anchor = Some(a11), before = 4, after = 0, minDepth = 0, maxDepth = Some(3)),
    )
    for (r, i) <- requests.zipWithIndex do
      assertEquals(ids(mem.window(ana, forest, r)), ids(pg.window(ana, forest, r)),
        s"cross-store window $i ids")
      assertEquals(mem.window(ana, forest, r).nodes, pg.window(ana, forest, r).nodes,
        s"cross-store window $i full rows")

    // Denials and hidden ancestors: identical on both stores, with no leaked data.
    for (kind, make) <- factories do
      val s = make()
      assertEquals(s.resolve(ana, forest, SyntheticForest.nodeSecret),
        ResolveResult.Unavailable: ResolveResult, s"[$kind] hidden resolve")
      assertEquals(s.resolve(ben, forest, SyntheticForest.nodeMaple),
        ResolveResult.Unavailable: ResolveResult, s"[$kind] foreign resolve")
      val scoped = s.window(ana, forest,
        WindowRequest(anchor = None, after = 100, workspaceScope = Some(SyntheticSeed.maple)))
      assertEquals(ids(scoped), Nil, s"[$kind] foreign scope")
  }

  test("keyed diff/apply equals the fresh authorized projection on both stores") {
    for (kind, make) <- List(("memory", () => freshMemory(): ForestReadStore),
      ("postgres", () => freshPg(): ForestReadStore)) do
      val s = make()
      val before = fullWindow(s)
      s.submit(Command(forest, ana, CommandId("sp-c2"), SyntheticSeed.targetConv,
        Intent.Claim(SyntheticSeed.targetRev)))
      s.updateSeverity(a1, 40L)
      s.addNode(TreeNode(newNode, forest, SyntheticSeed.oak, SyntheticSeed.otherOakConv,
        NodeKind.Root, None, ConversationStatus.Growing, archived = false, hidden = false,
        birth = 600L, severity = 0L))
      val fresh = fullWindow(s)
      val patch = Projection.diff(before, fresh).getOrElse(fail(s"[$kind] diff must exist"))
      val applied = Projection.apply(before.nodes, patch, before.planHash)
        .fold(e => fail(s"[$kind] apply: ${e.getMessage}"), identity)
      assertEquals(applied, fresh.nodes, s"[$kind] patch equivalence")
      // A plan change is a reset, never a silent patch.
      val other = s.window(ana, forest,
        WindowRequest(anchor = None, after = 100, predicates = Set(ReadPredicate.Archived)))
      assertEquals(Projection.diff(before, other), None, s"[$kind] cross-plan diff")
  }