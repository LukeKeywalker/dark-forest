package darkforest.server

import cats.effect.{IO, Resource}
import cats.effect.syntax.all.*
import darkforest.core.{ActorId, Command, CommandId, ForestReadStore, Intent, Ownership, Reply, SyntheticForest, SyntheticSeed, WindowRequest}
import darkforest.postgres.PgTestEnv
import java.sql.DriverManager
import munit.FunSuite

/**
 * Focused REAL-PG integration for A's opt-in live-window lane factory (`PgStore.createForServer`)
 * driven THROUGH the real server bootstrap path ([[PgIntegration.bootstrap]]) with an ACTUAL
 * [[JdbcPool]] + `Resource.make` release scope. Synthetic fixture only ([[PgTestEnv]] — loopback
 * disposable PG; fails LOUDLY, never silently skips).
 *
 * ISOLATION: the default PG is shared by the aggregate suites over the `public` schema and is NOT a
 * guaranteed baseline, so THIS spec alone gets a FRESH run-owned isolated schema PER TEST — each test
 * generates its OWN safe lower-case unique schema (`CREATE SCHEMA`, NO `IF NOT EXISTS` so a collision
 * fails loudly), scopes it via `?currentSchema=...` on BOTH the pool and the config, and asserts it is
 * ACTIVE (`SELECT current_schema()`) BEFORE bootstrap, so tests are ORDER-INDEPENDENT. NO `DROP`/reset
 * (the disposable container reclaims it); no pre-existing data is touched and there are NO production
 * schema/migration changes. The URL/secrets are never printed.
 *
 * PINS the SERVER-VISIBLE contract of the live-window lanes:
 *  1. READ-INTERFACE PARITY: `windowWithCoverage` serves the IDENTICAL page as `window` (ONE shared
 *     snapshot implementation) + a SAME-SNAPSHOT coverage verdict (forest/afterHead echoed;
 *     throughHead == the page's OWN head).
 *  2. REV CHANGE (claim): FULL parity BEFORE and AFTER against a plain `window`, the ACTUAL owner /
 *     revision, the ACTUAL `nodeA` window ROWS (exists, conversation, owner, claimRev) before/after,
 *     an exact stable FORWARD coverage `(beforeHead, beforeHead+1]` that is `covered` with
 *     `throughHead == the page's OWN head`, a routing-stamp delta (claimWrites +1), NON-replayed.
 *  3. VISIBILITY SWITCH (ONE lane): an authorized actor sees a POSITIVE window with fresh normal
 *     parity; an actor with NO access sees an EMPTY window (never data) on the SAME active store.
 *  4. WATCHER: the ACTUAL `openRoutingWatch` handle (used as a `Resource`) drives `routingUpdate` +
 *     `awaitJournalChange`; a no-change `await(false)` BEFORE the mutation, an actual mutation produces
 *     an ACTUAL detected advance (exact head + 1), the EXACT returned advancing proof row, and
 *     post-watch lane parity covering from the BEFORE head. FUNCTIONAL evidence only — NO
 *     independent-connection-count claim.
 *  5. TERMINAL CLOSE: a lane is explicitly populated via `windowWithCoverage` before close; `close`
 *     is idempotent; a `windowWithCoverage` lane read AFTER close FAILS CLOSED with an actual
 *     `SQLException`/shutdown (NOT merely any error) — no silent reopen.
 *
 * GROUNDING (the build is the API arbiter): `WindowRequest(anchor = None, after = 100)` (compiled
 * PgReadsSpec precedent); the claim mirrors the compiled M2InvalidationSpec precedent
 * (`Intent.Claim(7L)` -> `Reply.Claimed(8)`); window visibility is grant-filtered by the eligibility
 * SQL (`membership_grants`), so a no-access actor yields an EMPTY page; `routing_stamp(id=1)` is
 * seeded `(0,0)` and a claim increments `claim_writes` by exactly 1 at COMMIT; `awaitJournalChange`
 * uses a strictly-greater coverage authority (a timeout is never success); the watch handle is
 * synchronized + idempotent and fails closed after close.
 */
class PgLiveWindowIntegrationSpec extends FunSuite:

  private val env = PgTestEnv.get
  private val forest = SyntheticSeed.forestId // ForestId("main")
  private val actor = SyntheticSeed.ana // worker grant in the oak workspace (can claim)
  private val request = WindowRequest(anchor = None, after = 100) // PgReadsSpec compiled precedent
  private val standardDbConcurrency = 4

  // ---- fresh run-owned ISOLATED schema PER TEST (this spec ONLY) so tests are ORDER-INDEPENDENT.
  // ---- Each withBootstrappedStore call generates a NEW safe lower-case schema, creates it, scopes
  // ---- the URL ONCE into `url`, and asserts the private schema is ACTIVE before bootstrap. Only the
  // ---- generated SAFE name is ever used; the URL/credentials are never printed.
  private def generateSafeSchemaName(): String =
    "livewindow_" + java.util.UUID.randomUUID().toString.replace("-", "").take(16)

  private def createIsolatedSchema(schema: String): Unit =
    val conn = DriverManager.getConnection(env.url, env.user, env.password)
    try
      val stmt = conn.createStatement()
      try stmt.execute(s"CREATE SCHEMA $schema") // safe generated lower-case name; collision => loud failure
      finally stmt.close()
    finally conn.close()

  private def scopedUrl(schema: String): String =
    val sep = if env.url.contains("?") then "&" else "?" // handle an existing query delimiter
    s"${env.url}${sep}currentSchema=$schema"

  private def currentSchema(pool: JdbcPool): IO[String] =
    pool.use { conn =>
      IO.blocking {
        val stmt = conn.createStatement()
        try
          val rs = stmt.executeQuery("SELECT current_schema()")
          try
            if rs.next() then rs.getString(1) else ""
          finally rs.close()
        finally stmt.close()
      }
    }

  /**
   * Real [[JdbcPool]] (sized `dbConcurrency`) + [[PgIntegration.bootstrap]] under `Resource.make`
   * (release == `IO.blocking(store.close())`, mirroring Main). A FRESH isolated schema is generated +
   * created + scoped PER TEST; the private schema is asserted ACTIVE (`SELECT current_schema()`) BEFORE
   * bootstrap. The bootstrapped store is ALWAYS released afterwards; `createForServer`'s close is
   * idempotent.
   */
  private def withBootstrappedStore[A](dbConcurrency: Int)(f: ForestReadStore => IO[A]): A =
    val schema = generateSafeSchemaName() // FRESH per test (order-independent)
    createIsolatedSchema(schema)
    val url = scopedUrl(schema) // scoped ONCE per test
    val config = ServerConfig(
      bindHost = "127.0.0.1",
      port = 0,
      pgUrl = url,
      pgUser = env.user,
      pgPassword = env.password,
      assetRoot = None,
      sessionTtlSeconds = 3600L,
      dbConcurrency = dbConcurrency,
      windowPollMs = 250L,
      ingestToken = None,
      allowedHosts = Set.empty,
      forestId = SyntheticSeed.forestId.value,
    )
    ServerTestSupport.runIO(
      JdbcPool.make(dbConcurrency, url, env.user, env.password).use { pool =>
        for
          active <- currentSchema(pool)
          _ <- IO(assert(active == schema, "the scoped JDBC URL must activate the generated private schema"))
          result <- Resource
            .make(PgIntegration.bootstrap(pool, config))(s => IO.blocking(s.close()))
            .use {
              case store: ForestReadStore => f(store)
              case other =>
                IO.raiseError(
                  new IllegalStateException(s"bootstrap did not yield a ForestReadStore: ${other.getClass.getName}")
                )
            }
        yield result
      }
    )

  test("live-window lanes: windowWithCoverage PARITY with window + SAME-SNAPSHOT coverage verdict") {
    withBootstrappedStore(standardDbConcurrency) { store =>
      for
        page <- IO.blocking(store.window(actor, forest, request))
        covPage <- IO.blocking(store.windowWithCoverage(actor, forest, request, page.head))
      yield
        // PARITY: the coverage variant serves the IDENTICAL page (ONE shared snapshot impl).
        assertEquals(
          covPage.copy(coverageProof = None),
          page,
          "windowWithCoverage must serve the IDENTICAL page as window (same snapshot)",
        )
        // SAME-SNAPSHOT coverage: present, forest + afterHead echoed, throughHead == the page's OWN head.
        val coverage = covPage.coverageProof.getOrElse(fail("windowWithCoverage must carry a coverage verdict"))
        assertEquals(coverage.forestId, forest, "coverage must echo the forest id")
        assertEquals(coverage.afterHead, page.head, "afterHead must echo the requested head (equal case)")
        assertEquals(coverage.throughHead, covPage.head, "SAME-SNAPSHOT: throughHead == the page's OWN head")
        assert(coverage.covered, "the equal case (afterHead == throughHead) is covered")
        // Equal-head: the coverage-variant page serves the SAME head as the plain window.
        assertEquals(covPage.head, page.head, "equal-head: the coverage-variant head == the plain window head")
    }
  }

  test("live-window lanes: claim — FULL parity before+after, actual owner/revs, exact forward coverage, stamp delta, not replayed") {
    withBootstrappedStore(standardDbConcurrency) { store =>
      val claim = Command(
        forestId = forest,
        actor = actor,
        commandId = CommandId("cmd-livewindow-claim-1"),
        conversationId = SyntheticSeed.targetConv,
        intent = Intent.Claim(7L),
      )
      for
        // FULL window state BEFORE the claim (plain window + coverage variant)
        pageBefore <- IO.blocking(store.window(actor, forest, request))
        covBefore <- IO.blocking(store.windowWithCoverage(actor, forest, request, pageBefore.head))
        before <- IO.blocking(store.lookup(actor, SyntheticSeed.targetConv))
        outcome <- IO.blocking(store.submit(claim))
        after <- IO.blocking(store.lookup(actor, SyntheticSeed.targetConv))
        // FULL window state AFTER the claim; forward coverage measured from the ACTUAL before head
        pageAfter <- IO.blocking(store.window(actor, forest, request))
        covAfter <- IO.blocking(store.windowWithCoverage(actor, forest, request, pageBefore.head))
      yield
        // Positive baseline evidence + FULL parity BEFORE.
        val pre = before.getOrElse(fail("conv-oak-target must be readable in the seeded baseline"))
        assertEquals(pre.ownership, Ownership.Unowned, "seeded baseline: conv-oak-target Unowned")
        assertEquals(pre.claimRev, 7L, "seeded baseline: conv-oak-target claimRev 7")
        assertEquals(covBefore.copy(coverageProof = None), pageBefore, "FULL parity BEFORE the claim (vs plain window)")
        // The ACTUAL nodeA window ROW exists in the coverage page BEFORE the claim (root of conv-oak-target).
        val rowBefore = covBefore.nodes
          .find(_.id == SyntheticForest.nodeA)
          .getOrElse(fail("nodeA (conv-oak-target root) must be an ACTUAL row in covBefore.nodes"))
        assertEquals(rowBefore.conversationId, SyntheticSeed.targetConv, "nodeA belongs to conv-oak-target (before)")
        assertEquals(rowBefore.owner, Ownership.Unowned, "nodeA owner BEFORE the claim = Unowned")
        assertEquals(rowBefore.claimRev, 7L, "nodeA claimRev BEFORE the claim = 7")
        // The rev change: not a replay; the ACTUAL owner / revision.
        assert(!outcome.replayed, "the claim must NOT be a replay")
        assertEquals(outcome.reply, Reply.Claimed(8L), "Claim(7) on Unowned rev 7 yields Claimed(8)")
        val claimed = after.getOrElse(fail("the claimed conversation must be readable"))
        assertEquals(claimed.ownership, Ownership.Owned(actor), "actual owner after the claim = ana")
        assertEquals(claimed.claimRev, 8L, "actual rev after the claim = 8")
        // FULL parity AFTER.
        assertEquals(covAfter.copy(coverageProof = None), pageAfter, "FULL parity AFTER the claim (vs plain window)")
        // The ACTUAL nodeA window ROW exists in the coverage page AFTER the claim (owner/rev advanced).
        val rowAfter = covAfter.nodes
          .find(_.id == SyntheticForest.nodeA)
          .getOrElse(fail("nodeA (conv-oak-target root) must be an ACTUAL row in covAfter.nodes"))
        assertEquals(rowAfter.conversationId, SyntheticSeed.targetConv, "nodeA belongs to conv-oak-target (after)")
        assertEquals(rowAfter.owner, Ownership.Owned(actor), "nodeA owner AFTER the claim = ana")
        assertEquals(rowAfter.claimRev, 8L, "nodeA claimRev AFTER the claim = 8")
        // Stable exact FORWARD coverage from the ACTUAL before head: (beforeHead, beforeHead+1], covered.
        val cov = covAfter.coverageProof.getOrElse(fail("coverage verdict required"))
        assertEquals(cov.afterHead, pageBefore.head, "forward coverage starts at the ACTUAL before head")
        assertEquals(cov.throughHead, covAfter.head, "SAME-SNAPSHOT: throughHead == the page's OWN head")
        assertEquals(cov.throughHead, pageBefore.head + 1, "the claim advances head by exactly 1 (before + 1)")
        assert(cov.covered, "the forward interval (beforeHead, beforeHead+1] is covered")
        // Stamp delta: the claim increments claimWrites by exactly 1.
        val stampBefore = pageBefore.routingStamp.getOrElse(fail("routing stamp must be present before the claim"))
        val stampAfter = pageAfter.routingStamp.getOrElse(fail("routing stamp must be present after the claim"))
        assert(
          stampAfter.claimWrites == stampBefore.claimWrites + 1,
          s"claim must increment claimWrites by exactly 1 (${stampBefore.claimWrites} -> ${stampAfter.claimWrites})",
        )
    }
  }

  test("live-window lanes (ONE lane): an authorized actor sees data; an actor with no access sees an EMPTY window") {
    val stranger = ActorId("nobody") // no membership/grant anywhere in the forest
    withBootstrappedStore(1) { store =>
      for
        // ana positive lane read (BEFORE)
        anaPage <- IO.blocking(store.window(actor, forest, request))
        anaCov <- IO.blocking(store.windowWithCoverage(actor, forest, request, anaPage.head))
        // SAME LANE: stranger windowWithCoverage BETWEEN the ana reads (plain window for parity)
        strangerPage <- IO.blocking(store.window(stranger, forest, request))
        strangerCov <- IO.blocking(store.windowWithCoverage(stranger, forest, request, strangerPage.head))
        // ana positive lane read AGAIN (AFTER the stranger lane read)
        anaPage2 <- IO.blocking(store.window(actor, forest, request))
        anaCov2 <- IO.blocking(store.windowWithCoverage(actor, forest, request, anaPage2.head))
      yield
        // Authorized (oak worker): POSITIVE window + fresh normal parity (BEFORE).
        assert(anaPage.nodes.nonEmpty, "the authorized actor must see a POSITIVE (non-empty) window")
        assertEquals(anaCov.copy(coverageProof = None), anaPage, "fresh normal parity for the authorized actor")
        assert(anaCov.coverageProof.isDefined, "the authorized lane read carries a coverage verdict")
        // No access: EMPTY window (never data) on the SAME active LANE + fresh parity.
        assert(strangerCov.nodes.isEmpty, "an actor with NO access must see an EMPTY window on the SAME lane")
        assertEquals(strangerCov.copy(coverageProof = None), strangerPage, "stranger fresh parity (windowWithCoverage == window)")
        // Authorized (oak worker): POSITIVE window AGAIN on the SAME lane (AFTER the stranger read).
        assert(anaPage2.nodes.nonEmpty, "the authorized actor must STILL see a POSITIVE window on the SAME lane")
        assertEquals(anaCov2.copy(coverageProof = None), anaPage2, "fresh normal parity for the authorized actor (again)")
    }
  }

  test("live-window lanes: the RoutingWatch handle detects an actual advance on mutation; lane parity survives") {
    val claim = Command(
      forestId = forest,
      actor = actor,
      commandId = CommandId("cmd-livewindow-watch-1"),
      conversationId = SyntheticSeed.targetConv, // targetConv (claimable); NOT otherOakConv (Growing => ineligible)
      intent = Intent.Claim(7L),
    )
    withBootstrappedStore(standardDbConcurrency) { store =>
      Resource
        .make(IO.blocking(store.openRoutingWatch(forest)))(w => IO.blocking(w.close()))
        .use { watch =>
          for
            // initial watch snapshot via the HANDLE (FRESH isolated schema; head as seeded)
            initial <- IO.blocking(watch.routingUpdate(0L, 64))
            init <- IO(initial.getOrElse(fail("the watch routingUpdate must report an initial snapshot")))
            // iter1 NO-CHANGE await(false) BEFORE the mutation (kept; via the HANDLE)
            noChange <- IO.blocking(watch.awaitJournalChange(init.coverage, 50L))
            // lane parity BEFORE the mutation
            pageBefore <- IO.blocking(store.window(actor, forest, request))
            covBefore <- IO.blocking(store.windowWithCoverage(actor, forest, request, pageBefore.head))
            // the mutation: claim targetConv (Unowned rev 7) => Claimed(8), NOT a replay
            outcome <- IO.blocking(store.submit(claim))
            // ACTUAL advance detected via the HANDLE (functional evidence; NOT a connection-count claim)
            awaited <- IO.blocking(watch.awaitJournalChange(init.coverage, 500L))
            updated <- IO.blocking(watch.routingUpdate(init.head, 64))
            // AFTER the actual advance, cover from the BEFORE head (not the after head)
            pageAfter <- IO.blocking(store.window(actor, forest, request))
            covAfter <- IO.blocking(store.windowWithCoverage(actor, forest, request, pageBefore.head))
          yield
            // the mutation is NOT a replay; Claim(7) on Unowned rev 7 yields Claimed(8)
            assertEquals(outcome.reply, Reply.Claimed(8L), "claim of conv-oak-target (Unowned rev 7) yields Claimed(8)")
            assert(!outcome.replayed, "the watch mutation must NOT be a replay")
            // iter1 NO-CHANGE await(false) BEFORE the mutation
            assertEquals(noChange, false, "the watch await with NO journal change must return false")
            // ACTUAL advance detected + exact head + 1
            assert(awaited, "the watch await must report the journal advance caused by the mutation")
            val upd = updated.getOrElse(fail("the watch routingUpdate must report a post-mutation snapshot"))
            assertEquals(upd.head, init.head + 1, "the claim advances the head by exactly 1")
            // require the EXACT returned advancing proof row (the claim row in the advancing suffix)
            val rows = upd.proof.getOrElse(fail("the advancing routingUpdate must carry a proof"))
            assert(rows.nonEmpty, "the advancing suffix must carry at least the claim row")
            val row = rows
              .find(r => r.conversationId == SyntheticSeed.targetConv && r.op == "claim")
              .getOrElse(fail("the advancing proof must contain the conv-oak-target claim row"))
            assertEquals(row.forestId, forest, "proof row forest id")
            assertEquals(row.conversationId, SyntheticSeed.targetConv, "proof row conversation")
            assertEquals(row.op, "claim", "proof row op")
            assertEquals(row.revBefore, 7L, "proof row revBefore")
            assertEquals(row.revAfter, 8L, "proof row revAfter")
            assertEquals(row.ownerAfter, Some(actor), "proof row ownerAfter = ana")
            assertEquals(row.commitHead, upd.head, "proof row commitHead == the advancing head")
            // lane parity before + after the watch ops + mutation
            assertEquals(covBefore.copy(coverageProof = None), pageBefore, "lane parity before the mutation")
            assertEquals(covAfter.copy(coverageProof = None), pageAfter, "lane parity survives the watch ops + mutation")
            // post-advance coverage starts from the BEFORE head (not the after head)
            val cov = covAfter.coverageProof.getOrElse(fail("coverage verdict required"))
            assertEquals(cov.afterHead, pageBefore.head, "post-advance coverage starts from the BEFORE head")
            assertEquals(cov.throughHead, covAfter.head, "SAME-SNAPSHOT: throughHead == the page's OWN head")
            assert(cov.covered, "the forward interval (beforeHead, afterHead] is covered")
        }
    }
  }

  test("live-window lanes: terminal close is idempotent; a lane read after close FAILS CLOSED with SQLException (no reopen)") {
    withBootstrappedStore(standardDbConcurrency) { store =>
      for
        // EXPLICITLY populate/use a lane via a REAL windowWithCoverage read BEFORE close.
        seeded <- IO.blocking(store.windowWithCoverage(actor, forest, request, 0L))
        _ <- IO.blocking(store.close()) // first close (drain + shut down the lanes)
        secondClose <- IO.blocking(store.close()).attempt // idempotence proof: a second close must NOT error
        afterClose <- IO.blocking(store.windowWithCoverage(actor, forest, request, 0L)).attempt // lane read AFTER close
      yield
        assert(seeded.coverageProof.isDefined, "the pre-close lane read must carry a coverage verdict")
        assert(secondClose.isRight, "close must be IDEMPOTENT (a second close must not error)")
        val err = afterClose.swap.getOrElse(fail("a windowWithCoverage (lane read) after terminal close must FAIL CLOSED"))
        assert(
          err.isInstanceOf[java.sql.SQLException],
          s"the post-close lane read must raise an actual SQLException/shutdown, got ${err.getClass.getName}",
        )
    }
  }