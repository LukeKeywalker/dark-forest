package darkforest.wire.m2

import darkforest.wire.*
import darkforest.screen.m2.{BandKind, ZoomStage}

/**
 * Pure-logic regression tests for the M2 projection state machine
 * (browser/m2-contract.md, AMENDED). Covers the mandatory integration
 * decisions: exact generations, readiness validation (incl. missing final
 * chunk), projection counter ZERO baseline, slot-ordered DFS preservation,
 * stale-claim non-regression, history slot independence/purge, ACK byte
 * accounting and late-generation discard.
 * Shared tree: runs under wireJVM AND wireJS. No socket, no DOM.
 */
final class M2ProjectionSpec extends munit.FunSuite:

  private val winSub = "win-1"
  private val histSub = "hist-1"
  private val gen = Counter.of("1").get
  private val gen2 = Counter.of("2").get
  private val zero = Counter.of("0").get

  // `assignment` defaults to the per-id "assign <id>" label; the `geo` helper
  // overrides it to None (geometry strips labels) via `.copy`.
  private def node(id: String, depth: Int = 0, severity: Int = 0, born: Double = 1.0,
                   slot: Int = 0, conversation: Option[String] = None,
                   claim: Option[ClaimBadge] = None, folded: Boolean = false,
                   assignment: Option[String] = None) =
    M2NodeRecord(id, born, "active", None, conversation,
      assignment.orElse(Some(s"assign $id")), "",
      depth, severity, slot, folded, None, None, None, claim)

  private def started: M2Projection.State =
    M2Projection.beginWindow(M2Projection.State(), winSub, gen)

  // Snapshot-part helper: emits GEOMETRY chunks (the server's geometry band —
  // each node in exactly one chunk). The labels band (overlaying the SAME
  // ids/slots) and overscan are exercised with EXPLICIT frames in the band-
  // order / overlay tests, because a labels record with an id the geometry
  // band never placed is an alien overlay and is rejected (validatePart).
  private def part(seq: Int, total: Int, nodes: List[M2NodeRecord],
                   stage: ZoomStage = ZoomStage.Full, watermark: Counter = Counter.of("10").get)
      : M2ServerFrame =
    if seq == 0 then M2ServerFrame.Opened(winSub, gen, seq, total, stage, BandKind.Geometry, watermark, nodes)
    else M2ServerFrame.Chunk(winSub, gen, seq, total, stage, BandKind.Geometry, watermark, nodes)

  // ------------------------------------------------------------------ capability + begin

  test("supported does not touch projection state; beginWindow resets bookkeeping") {
    val s0 = M2Projection.State()
    val s1 = M2Projection.apply(s0, M2ServerFrame.Supported(List(ZoomStage.Full), 499, 200, 1024))
    assertEquals(s1, s0)
    val s2 = M2Projection.beginWindow(s1, winSub, gen)
    assertEquals(s2.phase, M2Projection.Phase.Snapshot)
    assertEquals(s2.expectedSeq, 0)
    assertEquals(s2.window, Some((winSub, gen)))
    // Re-beginning at a newer generation cancels superseded work.
    val s3 = M2Projection.beginWindow(s2, winSub, gen2)
    assertEquals(s3.window, Some((winSub, gen2)))
    assertEquals(s3.expectedSeq, 0)
    assertEquals(s3.rows, Nil)
  }

  // ------------------------------------------------------------------ snapshot readiness

  test("ordered snapshot parts accumulate; ready makes Live with projection counter ZERO") {
    var s = started
    s = M2Projection.apply(s, part(0, 3, List(node("a", slot = 0))))
    assertEquals(s.expectedSeq, 1)
    s = M2Projection.apply(s, part(1, 3, List(node("b", slot = 1, depth = 1))))
    assertEquals(s.rows.map(_.id), List("a", "b"))
    s = M2Projection.apply(s, part(2, 3, List(node("c", slot = 2, depth = 1))))
    s = M2Projection.apply(s, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("10").get, anchorHit = true, anchorNeighbor = None,
      hasMoreBefore = false, hasMoreAfter = true))
    assertEquals(s.phase, M2Projection.Phase.Live)
    assertEquals(s.rows.size, 3)
    // Projection counters: ZERO on baseline, INDEPENDENT of the DB watermark.
    assertEquals(s.projection, Some(zero))
    assertEquals(s.watermark, Some(Counter.of("10").get))
  }

  test("a missing FINAL chunk never becomes ready") {
    var s = started
    s = M2Projection.apply(s, part(0, 3, List(node("a", slot = 0))))
    s = M2Projection.apply(s, part(1, 3, List(node("b", slot = 1))))
    // seq 2 never arrives: ready must not be accepted.
    s = M2Projection.apply(s, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("10").get, anchorHit = true, None, false, false))
    assertEquals(M2Projection.resnapshotReason(s), Some("incompleteSnapshot"))
    assertEquals(s.phase, M2Projection.Phase.Snapshot)
  }

  test("seq gaps, duplicates, changed totals and inconsistent stage/watermark resnapshot") {
    // Gap: seq 2 without seq 1.
    var s = started
    s = M2Projection.apply(s, part(0, 3, List(node("a"))))
    s = M2Projection.apply(s, part(2, 3, List(node("c"))))
    assertEquals(M2Projection.resnapshotReason(s), Some("seqGap"))
    assert(!s.rows.exists(_.id == "c"))
    // Duplicate: a CHUNK with seq 0 again when 1 is expected.
    var s2 = started
    s2 = M2Projection.apply(s2, part(0, 2, List(node("a"))))
    s2 = M2Projection.apply(s2, M2ServerFrame.Chunk(winSub, gen, 0, 2, ZoomStage.Full,
      BandKind.Geometry, Counter.of("10").get, List(node("a"))))
    assertEquals(M2Projection.resnapshotReason(s2), Some("seqGap"))
    // Changed total mid-snapshot.
    var s3 = started
    s3 = M2Projection.apply(s3, part(0, 3, List(node("a"))))
    s3 = M2Projection.apply(s3, part(1, 4, List(node("b"))))
    assertEquals(M2Projection.resnapshotReason(s3), Some("inconsistentSnapshot"))
    // Changed watermark mid-snapshot.
    var s4 = started
    s4 = M2Projection.apply(s4, part(0, 2, List(node("a")), watermark = Counter.of("10").get))
    s4 = M2Projection.apply(s4, part(1, 2, List(node("b")), watermark = Counter.of("11").get))
    assertEquals(M2Projection.resnapshotReason(s4), Some("inconsistentSnapshot"))
    // Second open in one generation.
    var s5 = started
    s5 = M2Projection.apply(s5, part(0, 2, List(node("a"))))
    s5 = M2Projection.apply(s5, part(0, 2, List(node("a"))))
    assertEquals(M2Projection.resnapshotReason(s5), Some("doubleOpen"))
  }

  test("ready without an open is never accepted") {
    val s = M2Projection.apply(started, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("1").get, true, None, false, false))
    assertEquals(M2Projection.resnapshotReason(s), Some("readyWithoutOpen"))
  }

  // ------------------------------------------------------------------ generation discard

  test("older, newer and foreign-subId frames are discarded before touching state") {
    val old = Counter.of("0").get
    var s = started
    s = M2Projection.apply(s, M2ServerFrame.Ready(winSub, old, ZoomStage.Full,
      Counter.of("1").get, true, None, false, false))
    assertEquals(s.phase, M2Projection.Phase.Snapshot)
    var s2 = started
    s2 = M2Projection.apply(s2, M2ServerFrame.Ready("other-sub", gen, ZoomStage.Full,
      Counter.of("1").get, true, None, false, false))
    assertEquals(s2.phase, M2Projection.Phase.Snapshot)
    // A reset for a stale generation is discarded too (never accepted).
    var s3 = started
    s3 = M2Projection.apply(s3, M2ServerFrame.Reset(winSub, old, M2ResetReason.StaleBase))
    assertEquals(M2Projection.resnapshotReason(s3), None)
    assertEquals(s3.phase, M2Projection.Phase.Snapshot)
    // A NEWER generation is not current either: the client must re-begin first.
    var s4 = started
    s4 = M2Projection.apply(s4, M2ServerFrame.Ready(winSub, gen2, ZoomStage.Full,
      Counter.of("1").get, true, None, false, false))
    assertEquals(s4.phase, M2Projection.Phase.Snapshot)
  }

  test("nothing is current before a subscription is recorded") {
    val s = M2Projection.apply(M2Projection.State(),
      M2ServerFrame.Ready(winSub, gen, ZoomStage.Full, Counter.of("1").get, true, None, false, false))
    assertEquals(s.phase, M2Projection.Phase.Idle)
  }

  // ------------------------------------------------------------------ deltas: counter ZERO baseline

  private def live: M2Projection.State =
    var s = started
    s = M2Projection.apply(s, part(0, 1, List(node("a", depth = 1, slot = 0,
      conversation = Some("conv-a"), claim = Some(ClaimBadge(None, Counter.of("7").get))))))
    M2Projection.apply(s, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("10").get, anchorHit = true, None, false, false))

  private def patch(base: String, next: String, through: String, ops: List[M2PatchOp], bytes: Int = 0) =
    M2ServerFrame.Patch(winSub, gen, Counter.of(base).get, Counter.of(next).get,
      Counter.of(through).get, ZoomStage.Full, ops)

  test("a patch with base ZERO applies and advances the projection (watermark is NOT the base)") {
    val s = live
    val patched = M2Projection.apply(s, patch("0", "1", "11",
      List(M2PatchOp.Upsert(node("b", conversation = Some("conv-b"))))), 512)
    assert(patched.node("b").isDefined)
    assertEquals(patched.projection, Some(Counter.of("1").get))
    assertEquals(patched.watermark, Some(Counter.of("11").get))
    // PER-FRAME ACK: the patch is credited its OWN exact bytes (through=11),
    // never a summed cross-frame total (the server's exact-byte FIFO would
    // not match a total). The fixture part's 0-byte ACK may ride first.
    val (pAck1, ackA) = M2Projection.takeWindowAck(patched)
    val (_, ackB) = M2Projection.takeWindowAck(pAck1)
    assert(List(ackA, ackB).flatten.map(_._2).contains(512))
    // base == the DB watermark (10) is NOT the baseline: it must be rejected.
    val wrongBase = M2Projection.apply(s, patch("10", "11", "11",
      List(M2PatchOp.Upsert(node("b")))))
    assertEquals(M2Projection.resnapshotReason(wrongBase), Some("staleBase"))
  }

  test("next must be strictly greater than base") {
    val s = live
    val patched = M2Projection.apply(s, patch("0", "0", "11", List(M2PatchOp.Upsert(node("b")))))
    assertEquals(M2Projection.resnapshotReason(patched), Some("invalidPatch"))
    assert(patched.node("b").isEmpty)
  }

  test("through must be nondecreasing against the watermark") {
    val s = live // watermark is 10
    val patched = M2Projection.apply(s, patch("0", "1", "9", List(M2PatchOp.Upsert(node("b")))))
    assertEquals(M2Projection.resnapshotReason(patched), Some("journalGap"))
    assert(patched.node("b").isEmpty)
  }

  test("patches before ready are buffered with a bound, then applied at ready") {
    var s = started
    s = M2Projection.apply(s, part(0, 1, List(node("a"))), 50)
    s = M2Projection.apply(s, patch("0", "1", "10", List(M2PatchOp.Upsert(node("b")))), 100)
    // Buffered, not applied, not yet counted as consumed: only the opened
    // part's 50 bytes are pending; the patch's 100 bytes ride with the
    // queued frame for the exact per-frame ACK at ready.
    assert(s.node("b").isEmpty)
    assertEquals(s.queuedPatches.size, 1)
    val (sPart, partAck) = M2Projection.takeWindowAck(s)
    assertEquals(partAck, Some((Counter.of("10").get, 50))) // only the part so far
    s = M2Projection.apply(sPart, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("10").get, true, None, false, false))
    assertEquals(s.phase, M2Projection.Phase.Live)
    assert(s.node("b").isDefined) // applied under the ZERO baseline
    assertEquals(s.projection, Some(Counter.of("1").get))
    // FALSIFIER (wire main): the queued patch is credited its OWN 100 bytes
    // WHEN APPLIED (per-frame). The pre-correction main never credits queued
    // patches (countAck = false), so this ACK is absent there.
    val (_, patchAck) = M2Projection.takeWindowAck(s)
    assertEquals(patchAck, Some((Counter.of("10").get, 100)))
  }

  test("a queued patch whose base is not ZERO forces a resnapshot at ready") {
    var s = started
    s = M2Projection.apply(s, part(0, 1, List(node("a"))))
    s = M2Projection.apply(s, patch("5", "6", "10", List(M2PatchOp.Upsert(node("b")))), 10)
    s = M2Projection.apply(s, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("10").get, true, None, false, false))
    assertEquals(M2Projection.resnapshotReason(s), Some("staleBase"))
  }

  test("pre-ready overflow (ops or bytes) resyncs instead of growing") {
    var s = started
    s = M2Projection.apply(s, part(0, 1, List(node("a"))))
    val manyOps = List.fill(300)(M2PatchOp.NewRoots(1))
    s = M2Projection.apply(s, patch("0", "1", "10", manyOps), 10)
    assertEquals(M2Projection.resnapshotReason(s), Some("queuedOverflow"))
    var s2 = started
    s2 = M2Projection.apply(s2, part(0, 1, List(node("a"))))
    s2 = M2Projection.apply(s2, patch("0", "1", "10", List(M2PatchOp.NewRoots(1))), 300 * 1024)
    assertEquals(M2Projection.resnapshotReason(s2), Some("queuedOverflow"))
  }

  // ------------------------------------------------------------------ order: slot DFS preservation

  test("the server DFS order is preserved by slot; no global re-sort ever happens") {
    var s = started
    // Parts arrive in DFS order: root, child, grandchild, second root.
    s = M2Projection.apply(s, part(0, 2, List(
      node("r1", depth = 0, slot = 0, born = 5.0),
      node("r1a", depth = 1, slot = 1),
    )))
    s = M2Projection.apply(s, part(1, 2, List(
      node("r1a1", depth = 2, slot = 2),
      node("r2", depth = 0, slot = 3, born = 9.0),
    )))
    // born order would put r2 first — DFS/slot order must NOT re-sort.
    assertEquals(s.rows.map(_.id), List("r1", "r1a", "r1a1", "r2"))
    s = M2Projection.apply(s, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("10").get, true, None, false, false))
    // An upsert whose slot changed MOVES the row.
    s = M2Projection.apply(s, patch("0", "1", "11",
      List(M2PatchOp.Upsert(node("r2", depth = 0, slot = 0, born = 9.0)))))
    assertEquals(s.rows.map(_.id), List("r2", "r1", "r1a", "r1a1"))
  }

  test("aggregate stage renders roots only (stage switch via an ADVANCED generation)") {
    var s = started
    s = M2Projection.apply(s, part(0, 1, List(
      node("r", depth = 0, slot = 0),
      node("c", depth = 1, slot = 1),
    )))
    s = M2Projection.apply(s, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("10").get, true, None, false, false))
    assertEquals(M2Projection.renderedRows(s).map(_.id), List("r", "c"))
    // Stage changes REPLACE the window via an advanced generation — a patch
    // carrying a different stage fails closed (see the stage-change
    // falsifier), so the aggregate stage is reached through a fresh-
    // generation snapshot carrying the aggregate rows (roots only server-
    // side; the client filter is the second line of defense).
    s = M2Projection.beginWindow(s, winSub, gen2)
    s = M2Projection.apply(s, M2ServerFrame.Opened(winSub, gen2, 0, 1, ZoomStage.Aggregate,
      BandKind.Geometry, Counter.of("10").get,
      List(node("r", depth = 0, slot = 0), node("c", depth = 1, slot = 1))))
    s = M2Projection.apply(s, M2ServerFrame.Ready(winSub, gen2, ZoomStage.Aggregate,
      Counter.of("10").get, true, None, false, false))
    assertEquals(s.stage, Some(ZoomStage.Aggregate))
    assertEquals(M2Projection.renderedRows(s).map(_.id), List("r")) // roots only
  }

  // ------------------------------------------------------------------ stale claims

  test("a stale upsert updates the max but NEVER writes a stale badge") {
    var s = live // conv-a observed at rev 7
    s = M2Projection.apply(s, patch("0", "1", "11",
      List(M2PatchOp.Claim("a", ClaimOwner.Owned("ana"), Counter.of("8").get))))
    assertEquals(s.node("a").flatMap(_.claim).map(_.claimRev.toString), Some("8"))
    assertEquals(s.maxClaimRev.get("conv-a"), Some(Counter.of("8").get))
    // A historical upsert at rev 7 (older observation): max stays, badge stays at 8.
    s = M2Projection.apply(s, patch("1", "2", "12",
      List(M2PatchOp.Upsert(node("a", depth = 1, slot = 0, conversation = Some("conv-a"),
        claim = Some(ClaimBadge(Some("bo"), Counter.of("7").get)))))))
    assertEquals(s.node("a").flatMap(_.claim).map(_.claimRev.toString), Some("8"))
    assertEquals(s.node("a").flatMap(_.claim).flatMap(_.owner), Some("ana"))
    assertEquals(s.maxClaimRev.get("conv-a"), Some(Counter.of("8").get))
    // A newer observation wins normally.
    s = M2Projection.apply(s, patch("2", "3", "13",
      List(M2PatchOp.Upsert(node("a", depth = 1, slot = 0, conversation = Some("conv-a"),
        claim = Some(ClaimBadge(Some("cy"), Counter.of("9").get)))))))
    assertEquals(s.node("a").flatMap(_.claim).flatMap(_.owner), Some("cy"))
  }

  test("a stale claim op writes no badge and does not move the max") {
    var s = live
    s = M2Projection.apply(s, patch("0", "1", "11",
      List(M2PatchOp.Claim("a", ClaimOwner.Owned("ana"), Counter.of("8").get))))
    s = M2Projection.apply(s, patch("1", "2", "12",
      List(M2PatchOp.Claim("a", ClaimOwner.Owned("late"), Counter.of("6").get))))
    assertEquals(s.node("a").flatMap(_.claim).flatMap(_.owner), Some("ana"))
    assertEquals(s.maxClaimRev.get("conv-a"), Some(Counter.of("8").get))
  }

  // ------------------------------------------------------------------ history slot

  test("history pages are independent, bounded, and purge on history reset") {
    var s = M2Projection.beginHistory(M2Projection.State(), histSub, Counter.of("1").get)
    s = M2Projection.apply(s, M2ServerFrame.HistoryPage(histSub, Counter.of("1").get, "conv-a",
      Some("c1"), List(HistoryRow(2.0, "event", "{}"), HistoryRow(1.0, "event", "{}")), true))
    assert(M2Projection.historyPage(s, "conv-a").isDefined)
    assertEquals(M2Projection.historyPage(s, "conv-a").map(_.rows.size), Some(2))
    // Window frames do not leak into history state and vice versa.
    val stray = M2Projection.apply(s, M2ServerFrame.HistoryPage(winSub, Counter.of("1").get,
      "conv-a", None, Nil, false))
    assertEquals(stray, s)
    // History-side reset purges pages and asks for a re-watch.
    val reset = M2Projection.apply(s, M2ServerFrame.Reset(histSub, Counter.of("1").get, M2ResetReason.JournalGap))
    assert(reset.historyResubscribe)
    assert(M2Projection.historyPage(reset, "conv-a").isEmpty)
    // Re-begin purges too.
    val rebegun = M2Projection.beginHistory(s, histSub, Counter.of("2").get)
    assert(M2Projection.historyPage(rebegun, "conv-a").isEmpty)
    assertEquals(rebegun.history, Some((histSub, Counter.of("2").get)))
  }

  test("history pages stay bounded (≤4 nodes, newest kept)") {
    var s = M2Projection.beginHistory(M2Projection.State(), histSub, Counter.of("1").get)
    for (i <- 1 to 6)
      s = M2Projection.apply(s, M2ServerFrame.HistoryPage(histSub, Counter.of("1").get, s"s$i",
        None, List(HistoryRow(i.toDouble, "event", "{}")), false))
    assertEquals(s.historyPages.size, 4)
    assert(s.historyPages.contains("s6"))
    assert(s.historyPages.contains("s3"))
    assert(!s.historyPages.contains("s1"))
  }

  test("history ACKs use the history slot with through=0; window ACKs are PER FRAME (exact bytes)") {
    var s = M2Projection.beginHistory(M2Projection.State(), histSub, Counter.of("1").get)
    s = M2Projection.apply(s, M2ServerFrame.HistoryPage(histSub, Counter.of("1").get, "conv-a",
      None, List(HistoryRow(1.0, "event", "{}")), false), wireBytes = 200)
    val (afterHist, histAck) = M2Projection.takeHistoryAck(s)
    assertEquals(histAck, Some((histSub, Counter.of("1").get, zero, 200)))
    val (_, histNone) = M2Projection.takeHistoryAck(afterHist)
    assertEquals(histNone, None) // drained
    // Window ACK: each consumed opened/chunk/patch is credited its OWN exact
    // bytes in FIFO order (NOT ready — a control frame). A summed cross-frame
    // total matches NOTHING in the server's strict-FIFO exact-byte ledger.
    var w = started
    w = M2Projection.apply(w, part(0, 1, List(node("a"))), wireBytes = 120)
    w = M2Projection.apply(w, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("10").get, true, None, false, false), wireBytes = 64)
    // ready (control) credits NOTHING: only the opened part's 120 bytes ride.
    val (afterWin0, winAck0) = M2Projection.takeWindowAck(w)
    assertEquals(winAck0, Some((Counter.of("10").get, 120)))
    // A live patch is credited its OWN 80 bytes (through=11), FIFO order.
    w = M2Projection.apply(afterWin0, patch("0", "1", "11", List(M2PatchOp.Upsert(node("b")))), 80)
    val (afterWin1, winAck1) = M2Projection.takeWindowAck(w)
    assertEquals(winAck1, Some((Counter.of("11").get, 80)))
    val (_, none) = M2Projection.takeWindowAck(afterWin1)
    assertEquals(none, None)
  }

  // ------------------------------------------------------------------ resets, resolves, newRoots

  test("window reset triggers resync; accessRevoked purges everything") {
    var s = live
    s = M2Projection.apply(s, M2ServerFrame.Reset(winSub, gen, M2ResetReason.StaleBase))
    assertEquals(s.phase, M2Projection.Phase.Resyncing)
    assertEquals(M2Projection.resnapshotReason(s), Some("staleBase"))
    val purged = M2Projection.apply(live, M2ServerFrame.Reset(winSub, gen, M2ResetReason.AccessRevoked))
    assertEquals(purged, M2Projection.State())
  }

  test("re-beginning the window keeps history pages but clears the resnapshot request") {
    var s = live
    s = M2Projection.apply(s, M2ServerFrame.Reset(winSub, gen, M2ResetReason.JournalGap))
    assert(M2Projection.resnapshotReason(s).isDefined)
    val rebegun = M2Projection.beginWindow(s, winSub, gen2)
    assertEquals(M2Projection.resnapshotReason(rebegun), None)
    assertEquals(rebegun.window, Some((winSub, gen2)))
  }

  test("resolve outcomes are recorded independently of the window generation and bounded") {
    var s = live
    s = M2Projection.apply(s, M2ServerFrame.ResolveResult("cmd-9", ResolveStatus.Resolved,
      "run-child", Some("conv-a"), Some(ClaimBadge(Some("ana"), Counter.of("8").get))))
    val outcome = M2Projection.resolveOutcome(s, "cmd-9")
    assertEquals(outcome.map(_.conversationId), Some(Some("conv-a")))
    // A resubscribe does not drop recorded outcomes.
    val rebegun = M2Projection.beginWindow(s, winSub, gen2)
    assert(M2Projection.resolveOutcome(rebegun, "cmd-9").isDefined)
    // Bounded: at most 64 outcomes are retained.
    var big = live
    for (i <- 1 to 70)
      big = M2Projection.apply(big, M2ServerFrame.ResolveResult(s"c$i", ResolveStatus.Unavailable, s"n$i", None, None))
    assertEquals(big.resolves.size, 64)
  }

  test("anchor loss is announced once and cleared") {
    var s = live
    s = M2Projection.apply(s, M2ServerFrame.AnchorLost(winSub, gen, "n-gone", Some("n-near")))
    val (after, lost) = M2Projection.takeAnchorLost(s)
    assertEquals(lost, Some(("n-gone", Some("n-near"))))
    val (_, lost2) = M2Projection.takeAnchorLost(after)
    assertEquals(lost2, None)
  }

  test("newRoots accumulates for the offscreen indicator and clears on take") {
    var s = live
    s = M2Projection.apply(s, patch("0", "1", "11", List(M2PatchOp.NewRoots(2), M2PatchOp.NewRoots(1))))
    assertEquals(s.offscreenRoots, 3)
    val (after, count) = M2Projection.takeOffscreenRoots(s)
    assertEquals(count, 3)
    assertEquals(after.offscreenRoots, 0)
  }

  test("an in-window Upsert of a NEWLY ARRIVED root is a new-root hint; re-Upsert/non-root/delete are not, and take clears") {
    var s = live // rows: [a (depth 1, slot 0)]
    // A root (depth 0) NOT previously retained arrives via an in-window Upsert.
    s = M2Projection.apply(s, patch("0", "1", "11",
      List(M2PatchOp.Upsert(node("r1", depth = 0, slot = 1)))))
    assert(s.inWindowNewRoots.contains("r1"), "a newly arrived root must be an in-window hint")
    assertEquals(s.offscreenRoots, 0, "an in-window Upsert must NOT inflate the server offscreen count")
    // Re-Upsert of the now-retained root: ADDITIONS only — no second hint.
    s = M2Projection.apply(s, patch("1", "2", "12",
      List(M2PatchOp.Upsert(node("r1", depth = 0, slot = 1)))))
    assertEquals(s.inWindowNewRoots.count(_ == "r1"), 1, "a re-Upsert must not duplicate the hint")
    // A NEW non-root (depth > 0) is NOT a root hint.
    s = M2Projection.apply(s, patch("2", "3", "13",
      List(M2PatchOp.Upsert(node("c1", depth = 2, slot = 2)))))
    assert(!s.inWindowNewRoots.contains("c1"), "a non-root Upsert must not be a root hint")
    // The pre-existing row 'a' re-Upserted is NOT new (already retained).
    s = M2Projection.apply(s, patch("3", "4", "14",
      List(M2PatchOp.Upsert(node("a", depth = 1, slot = 0)))))
    assert(!s.inWindowNewRoots.contains("a"), "an existing row re-Upsert is not new")
    // A server NewRoots op is DISJOINT: it moves offscreenRoots, never hints.
    s = M2Projection.apply(s, patch("4", "5", "15", List(M2PatchOp.NewRoots(3))))
    assertEquals(s.offscreenRoots, 3)
    assertEquals(s.inWindowNewRoots.count(_ == "r1"), 1, "NewRoots must not touch in-window hints")
    // A Remove never inflates the hint set (delete-idempotent).
    s = M2Projection.apply(s, patch("5", "6", "16", List(M2PatchOp.Remove("c1"))))
    assertEquals(s.inWindowNewRoots.count(_ == "r1"), 1)
    // take returns the hints + clears the accumulator.
    val (after, taken) = M2Projection.takeInWindowNewRoots(s)
    assert(taken.contains("r1"))
    assert(!taken.contains("c1"))
    assert(after.inWindowNewRoots.isEmpty)
  }

  test("a DISPLACED pre-existing root (server-diff slot re-Upsert) is never an arrival; hints never leak across beginWindow") {
    var s = live // rows: [a (depth 1, slot 0)]
    // A genuinely NEW root arrives (hint).
    s = M2Projection.apply(s, patch("0", "1", "11",
      List(M2PatchOp.Upsert(node("r1", depth = 0, slot = 1)))))
    assertEquals(s.inWindowNewRoots, Set("r1"))
    // DRAIN the hint once (the stream consumes hints every frame).
    val (drained, taken) = M2Projection.takeInWindowNewRoots(s)
    assertEquals(taken, Set("r1"))
    s = drained
    assertEquals(s.inWindowNewRoots, Set.empty[String])
    // The server's M2Diff re-Upserts SURVIVING rows whose slot/shape changed
    // (a DISPLACEMENT): pre-existing rows are NEVER spurious arrivals.
    s = M2Projection.apply(s, patch("1", "2", "12",
      List(M2PatchOp.Upsert(node("a", depth = 1, slot = 6)))))
    assertEquals(s.inWindowNewRoots, Set.empty[String],
      "displacement of a pre-existing row is not an arrival")
    // Displace the EXISTING DEPTH-0 row 'r1' ITSELF (slot moved): prior
    // retention — not row movement — decides; still NEVER an arrival.
    s = M2Projection.apply(s, patch("2", "3", "13",
      List(M2PatchOp.Upsert(node("r1", depth = 0, slot = 7)))))
    assertEquals(s.inWindowNewRoots, Set.empty[String],
      "displacement of a pre-existing depth-0 root is not an arrival")
    // A Reorder of that same pre-existing depth-0 root also never hints.
    s = M2Projection.apply(s, patch("3", "4", "14",
      List(M2PatchOp.Reorder("r1", None, None, 3))))
    assertEquals(s.inWindowNewRoots, Set.empty[String])
    // A genuinely NEW root now leaves a REAL pending hint ...
    s = M2Projection.apply(s, patch("4", "5", "15",
      List(M2PatchOp.Upsert(node("r2", depth = 0, slot = 8)))))
    assertEquals(s.inWindowNewRoots, Set("r2"))
    // ... and a replacement window (beginWindow) clears it: NO cross-gen leak.
    val begun = M2Projection.beginWindow(s, winSub, Counter.of("99").get)
    assertEquals(begun.inWindowNewRoots, Set.empty[String],
      "beginWindow must clear a real pending hint")
  }

  test("fold, summary and reorder ops update the retained rows") {
    var s = live
    s = M2Projection.apply(s, patch("0", "1", "11", List(
      M2PatchOp.Reorder("a", Some("root-x"), None, 5),
      M2PatchOp.Fold("a", true),
      M2PatchOp.Summary("a", 12, 3),
    )))
    val n = s.node("a").get
    assertEquals(n.parent, Some("root-x"))
    assertEquals(n.severity, 5)
    assert(n.folded)
    assertEquals(n.aggregateRuns, Some(12))
    assertEquals(n.aggregateActivity, Some(3))
    // remove drops the row
    val removed = M2Projection.apply(s, patch("1", "2", "12", List(M2PatchOp.Remove("a"))))
    assert(removed.node("a").isEmpty)
  }

  // ================================================================== role
  //
  // INDEPENDENT FALSIFIERS (coordinator grant: "static targeted wire
  // tests first"). These tests pin the CONTRACT behavior against the
  // CURRENT public API (M2Projection/M2ServerFrame/M2PatchOp shapes are
  // unchanged); tests marked FALSIFIER encode behavior the current
  // wire/src/main does NOT yet implement — they fail until the planned
  // wire corrections land, and they must NOT be weakened to pass.
  // Every comparison below uses ONE shared fixture tree per test: no test
  // compares outputs derived from different fixtures/seeds (never a
  // vacuous cross-seed comparison).
  //
  // Verified against the ACTUAL server output shapes (read-only check of
  // server/M2Session.scala + M2SnapshotPartition + M2Diff, 2026-12-23):
  //  - parts: geometry chunks (labels STRIPPED) at the nonzero-centered
  //    visible slots, then the labels band overlaying the SAME slots with
  //    full records, then overscan rows on BOTH edges (disjoint, absolute
  //    slots, DFS order, never appended off-order);
  //  - Ready: `anchorHit = page.anchorHit || anchor.isEmpty` (a control
  //    frame — NEVER ACKed); watermark = the snapshot page head (equal to
  //    the parts' watermark by the atomic install);
  //  - Reorder: `before` = the id of the FOLLOWING row in the NEW DFS
  //    order (None = last); the client inserts the row immediately before
  //    the record whose ID equals `before` — keyed by id, never by record
  //    identity (reversed siblings included).

  private def partAt(g: Counter, seq: Int, total: Int, nodes: List[M2NodeRecord],
                     stage: ZoomStage = ZoomStage.Full,
                     watermark: Counter = Counter.of("10").get): M2ServerFrame =
    if seq == 0 then M2ServerFrame.Opened(winSub, g, seq, total, stage, BandKind.Geometry, watermark, nodes)
    else M2ServerFrame.Chunk(winSub, g, seq, total, stage, BandKind.Geometry, watermark, nodes)

  private def patchAt(g: Counter, base: String, next: String, through: String,
                      ops: List[M2PatchOp], bytes: Int = 0): M2ServerFrame =
    M2ServerFrame.Patch(winSub, g, Counter.of(base).get, Counter.of(next).get,
      Counter.of(through).get, ZoomStage.Full, ops)

  private def geo(id: String, slot: Int): M2NodeRecord =
    node(id, slot = slot).copy(assignment = None)

  private def liveRows(ids: List[(String, Int)]): M2Projection.State =
    var s = M2Projection.beginWindow(M2Projection.State(), winSub, gen)
    s = M2Projection.apply(s, part(0, 1, ids.map { case (id, slot) => node(id, slot = slot) }))
    M2Projection.apply(s, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("10").get, true, None, false, false))

  private def liveFive: M2Projection.State =
    liveRows(List("a" -> 0, "b" -> 1, "c" -> 2, "d" -> 3, "e" -> 4))

  private def liveRows4: M2Projection.State =
    liveRows(List("a" -> 0, "b" -> 1, "c" -> 2, "d" -> 3))

  private def live3: M2Projection.State =
    liveRows(List("x" -> 0, "a" -> 1, "b" -> 2))

  private def liveWithHistory: M2Projection.State =
    var s = live
    s = M2Projection.beginHistory(s, histSub, Counter.of("1").get)
    M2Projection.apply(s, M2ServerFrame.HistoryPage(histSub, Counter.of("1").get, "conv-a",
      None, List(HistoryRow(1.0, "event", "{}")), false), 50)

  // ------------------------------------------------- generation switching

  test("generation switch 1->2 retains the previous scene until the replacement geometry completes, then Ready admits NO old ids") {
    var s = liveFive
    assertEquals(s.rows.map(_.id), List("a", "b", "c", "d", "e"))
    // The switch RETAINS the previous scene (no blank seam while the
    // replacement window is in flight).
    val switched = M2Projection.beginWindow(s, winSub, gen2)
    assertEquals(switched.rows.map(_.id), List("a", "b", "c", "d", "e"))
    assertEquals(switched.phase, M2Projection.Phase.Snapshot)
    // The replacement: a SMALLER window (a single row) at gen 2.
    var g2 = switched
    g2 = M2Projection.apply(g2, partAt(gen2, 0, 1, List(node("x", slot = 0))))
    g2 = M2Projection.apply(g2, M2ServerFrame.Ready(winSub, gen2, ZoomStage.Full,
      Counter.of("10").get, true, None, false, false))
    assertEquals(g2.phase, M2Projection.Phase.Live)
    // FALSIFIER (wire main): AFTER Ready the projection holds EXACTLY the
    // replacement records — the previous generation's ids are gone even
    // though the new window is smaller; the rendered row bounds match the
    // new window exactly.
    assertEquals(g2.rows.map(_.id), List("x"))
    assertEquals(M2Projection.renderedRows(g2).map(_.id), List("x"))
  }

  test("many replacements + in-generation removes/upserts never grow rows, maxClaimRev or the side maps") {
    var s = liveFive
    var gens = gen
    for (i <- 1 to 10) {
      gens = Counter.next(gens)
      s = M2Projection.beginWindow(s, winSub, gens)
      s = M2Projection.apply(s, partAt(gens, 0, 1, List(
        node(s"n$i", slot = 0, conversation = Some("conv-shared"),
          claim = Some(ClaimBadge(Some("ana"), Counter.of("1").get))),
        node(s"m$i", slot = 1))))
      s = M2Projection.apply(s, M2ServerFrame.Ready(winSub, gens, ZoomStage.Full,
        Counter.of("10").get, true, None, false, false))
      // In-generation churn: a remove + a re-upsert of the SAME conversation
      // claim at the SAME rev: the maps must never grow.
      s = M2Projection.apply(s, patchAt(gens, "0", "1", "11", List(
        M2PatchOp.Remove(s"m$i"),
        M2PatchOp.Upsert(node(s"n$i", slot = 0, conversation = Some("conv-shared"),
          claim = Some(ClaimBadge(Some("ana"), Counter.of("1").get)))))))
      // BOUNDS test (passes under current main — the replacement slots
      // collide, masking retention; the generation-switch falsifier above
      // is the one that fails): rows stay bounded by the CURRENT window.
      assertEquals(s.rows.size, 1, s"generation $i")
    }
    // maxClaimRev: one conversation seen — identical re-upserts never grow it.
    assertEquals(s.maxClaimRev.size, 1)
    assertEquals(s.maxClaimRev.get("conv-shared"), Some(Counter.of("1").get))
    // Side maps stay bounded; the queue is drained at every ready.
    assert(s.resolves.size <= 64)
    assert(s.queuedPatches.isEmpty)
  }

  test("a SMALLER replacement window drops the stale tail rows (falsifier: retained rows grow)") {
    // Under current main beginWindow RETAINS the previous rows and the new
    // (smaller) window only overwrites the slots it covers — the stale tail
    // survives ready. The projection must hold EXACTLY the replacement.
    var s = liveRows(List("a" -> 0, "b" -> 1, "c" -> 2, "d" -> 3, "e" -> 4))
    s = M2Projection.beginWindow(s, winSub, gen2)
    s = M2Projection.apply(s, partAt(gen2, 0, 1, List(node("p", slot = 0), node("q", slot = 1))))
    s = M2Projection.apply(s, M2ServerFrame.Ready(winSub, gen2, ZoomStage.Full,
      Counter.of("10").get, true, None, false, false))
    // FALSIFIER (wire main): rows == [p, q]; the stale tail [c, d, e] is gone.
    assertEquals(s.rows.map(_.id), List("p", "q"))
  }

  test("server band order (geometry at nonzero slots, labels overlay, overscan BOTH edges) yields stable slot-sorted rows") {
    // Mirrors the server's buildParts shape exactly (see the section note):
    // geometry (labels stripped) at slots 40..42, the labels band overlaying
    // the SAME slots, then overscan on BOTH edges (slots 0..39 and 43..45).
    var s = M2Projection.beginWindow(M2Projection.State(), winSub, gen)
    s = M2Projection.apply(s, M2ServerFrame.Opened(winSub, gen, 0, 3, ZoomStage.Full,
      BandKind.Geometry, Counter.of("10").get,
      List(geo("g40", 40), geo("g41", 41), geo("g42", 42))))
    s = M2Projection.apply(s, M2ServerFrame.Chunk(winSub, gen, 1, 3, ZoomStage.Full,
      BandKind.Labels, Counter.of("10").get,
      List(node("g40", slot = 40, assignment = Some("labelled 40")),
           node("g41", slot = 41, assignment = Some("labelled 41")),
           node("g42", slot = 42, assignment = Some("labelled 42")))))
    val below = (0 until 40).toList.map(i => node(s"o$i", slot = i))
    val above = (43 until 46).toList.map(i => node(s"o$i", slot = i))
    s = M2Projection.apply(s, M2ServerFrame.Chunk(winSub, gen, 2, 3, ZoomStage.Full,
      BandKind.Overscan, Counter.of("10").get, below ++ above))
    s = M2Projection.apply(s, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("10").get, true, None, false, false))
    // Stable slot order across the WHOLE page; the labels band REPLACED
    // (never duplicated) the geometry rows of the same ids.
    assertEquals(s.rows.size, 46)
    assertEquals(s.rows.map(_.slot), (0 until 46).toList)
    assertEquals(s.rows.map(_.id).distinct.size, 46)
    assertEquals(s.node("g40").flatMap(_.assignment), Some("labelled 40"))
  }

  // ------------------------------------------------------- fail-closed

  test("excess, duplicate and negative seq fail closed without mutating rows") {
    // Excess: seq jumps PAST the expected value.
    var s = started
    s = M2Projection.apply(s, part(0, 5, List(node("a"))))
    s = M2Projection.apply(s, part(2, 5, List(node("c")))) // seq 1 skipped
    assertEquals(M2Projection.resnapshotReason(s), Some("seqGap"))
    assert(!s.rows.exists(_.id == "c"))
    // A negative seq on the opened frame is not 0.
    var s2 = started
    s2 = M2Projection.apply(s2, M2ServerFrame.Opened(winSub, gen, -1, 1, ZoomStage.Full,
      BandKind.Geometry, Counter.of("10").get, List(node("a"))))
    assertEquals(M2Projection.resnapshotReason(s2), Some("seqGap"))
    assert(s2.rows.isEmpty) // the rejected part placed NOTHING
  }

  test("READY stage/watermark mismatch fails closed and never adopts the mismatched values") {
    // The snapshot was read at watermark 10; ready claims 99. (The server
    // installs the baseline atomically: ready's watermark EQUALS the parts'
    // by construction — a mismatch is a protocol violation.)
    var s = started
    s = M2Projection.apply(s, part(0, 1, List(node("a")), watermark = Counter.of("10").get))
    s = M2Projection.apply(s, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("99").get, true, None, false, false))
    // FALSIFIER (wire main): ready is accepted and adopts watermark 99.
    assert(M2Projection.resnapshotReason(s).isDefined)
    assertEquals(s.watermark, Some(Counter.of("10").get)) // NOT adopted
    // Stage mismatch: snapshot Full, ready Compact.
    var s2 = started
    s2 = M2Projection.apply(s2, part(0, 1, List(node("a")), stage = ZoomStage.Full))
    s2 = M2Projection.apply(s2, M2ServerFrame.Ready(winSub, gen, ZoomStage.Compact,
      Counter.of("10").get, true, None, false, false))
    assert(M2Projection.resnapshotReason(s2).isDefined)
    assertEquals(s2.stage, Some(ZoomStage.Full)) // NOT switched
    assertEquals(s2.phase, M2Projection.Phase.Snapshot) // never Live
  }

  test("a part after Ready fails closed without mutating the live rows") {
    var s = live
    val rowsBefore = s.rows
    s = M2Projection.apply(s, M2ServerFrame.Chunk(winSub, gen, 5, 9, ZoomStage.Full,
      BandKind.Geometry, Counter.of("11").get, List(node("late"))))
    assertEquals(M2Projection.resnapshotReason(s), Some("unexpectedPart"))
    assertEquals(s.rows, rowsBefore)
    assert(s.node("late").isEmpty)
  }

  test("out-of-range slots are REJECTED (never silently clamped)") {
    // Defense in depth: the codec already rejects slots outside 0..499, but
    // the projection must FAIL CLOSED rather than clamp (a clamped slot would
    // silently misplace the row). Concrete example: slot 9999 clamped to 499
    // would append the row at the wrong DFS position.
    var s = started
    s = M2Projection.apply(s, part(0, 1, List(node("hi", slot = 9999), node("lo", slot = -5))))
    assertEquals(M2Projection.resnapshotReason(s), Some("slotOutOfRange"))
    assertEquals(s.rows, Nil) // NOTHING placed
    // A single out-of-range slot in an otherwise valid part is still rejected.
    var s2 = started
    s2 = M2Projection.apply(s2, part(0, 1, List(node("ok", slot = 0), node("bad", slot = 500))))
    assertEquals(M2Projection.resnapshotReason(s2), Some("slotOutOfRange"))
    assertEquals(s2.rows, Nil)
  }

  test("duplicate ids or slots WITHIN one part are rejected (inconsistent)") {
    // The server emits unique ids AND unique slots per part; a duplicate is
    // corrupt. Concrete example: two records sharing slot 0 would collide in
    // the slot-ordered placement.
    var s = started
    s = M2Projection.apply(s, part(0, 1, List(
      node("dup", slot = 0, severity = 1), node("dup", slot = 0, severity = 7))))
    assertEquals(M2Projection.resnapshotReason(s), Some("duplicateRecord"))
    assertEquals(s.rows, Nil)
    // Two DIFFERENT ids sharing one slot: also inconsistent.
    var s2 = started
    s2 = M2Projection.apply(s2, part(0, 1, List(node("a", slot = 3), node("b", slot = 3))))
    assertEquals(M2Projection.resnapshotReason(s2), Some("duplicateRecord"))
    assertEquals(s2.rows, Nil)
    // The labels band overlaying the SAME id/slot ACROSS parts is NOT a
    // duplicate (place replaces by id) — verified in the band-order test.
  }

  test("degenerate but well-formed frames never corrupt state") {
    // Empty patch ops: counters advance, rows untouched.
    var s = live
    val rowsBefore = s.rows
    s = M2Projection.apply(s, patch("0", "1", "11", Nil))
    assertEquals(s.projection, Some(Counter.of("1").get))
    assertEquals(s.rows, rowsBefore)
    // An empty opened part is bookkeeping-only.
    var s2 = started
    s2 = M2Projection.apply(s2, part(0, 1, Nil))
    assertEquals(s2.rows, Nil)
    assert(s2.openedThisGeneration)
    assertEquals(s2.expectedSeq, 1)
  }

  // ------------------------------------------------------------- reorder

  test("Reorder inserts the row immediately before the record with id `before` (server M2Diff keyed output)") {
    // Server M2Diff emits `before` = the id of the FOLLOWING row in the NEW
    // DFS order (None = last). The client must place the reordered row
    // immediately before the record whose ID equals `before` — keyed by id,
    // NEVER by record identity. FALSIFIER (wire main): the implementation
    // does `without.indexOf(b)` with b: String against M2NodeRecord records
    // — always -1 — so the row is appended LAST instead of inserted at its
    // keyed position.
    var s = liveRows4
    s = M2Projection.apply(s, patch("0", "1", "11", List(M2PatchOp.Reorder("d", None, Some("b"), 5))))
    // `before` = b (d's FOLLOWER in the new order) ⇒ d is inserted IMMEDIATELY
    // BEFORE b: [a, b, c, d] -> drop d -> [a, d, b, c]. (The old `indexOf(b)`
    // bug appended d LAST -> [a, b, c, d]; this expectation still falsifies it.)
    assertEquals(s.rows.map(_.id), List("a", "d", "b", "c"))
    assertEquals(s.node("d").map(_.severity), Some(5))
    // before = None appends last.
    var s2 = liveRows4
    s2 = M2Projection.apply(s2, patch("0", "1", "11", List(M2PatchOp.Reorder("a", None, None, 5))))
    assertEquals(s2.rows.map(_.id), List("b", "c", "d", "a"))
    // An unknown `before` id: append last (defensive).
    var s3 = liveRows4
    s3 = M2Projection.apply(s3, patch("0", "1", "11", List(M2PatchOp.Reorder("a", None, Some("zzz"), 5))))
    assertEquals(s3.rows.map(_.id), List("b", "c", "d", "a"))
    // Reorder of a missing node is a no-op.
    var s4 = liveRows4
    s4 = M2Projection.apply(s4, patch("0", "1", "11", List(M2PatchOp.Reorder("ghost", None, Some("b"), 5))))
    assertEquals(s4.rows.map(_.id), List("a", "b", "c", "d"))
  }

  test("reversed siblings: reorders emitted in the NEW DFS order reproduce the new order exactly") {
    // Server M2Diff on [x, a, b] -> [x, b, a] with severity changes on a
    // and b emits (in the NEW DFS order):
    //   Reorder(b, parent, Some("a"), sevB) — b's follower in the NEW order
    //   Reorder(a, parent, None,    sevA) — a is last in the NEW order
    // Applied sequentially the client must end at EXACTLY [x, b, a].
    var s = live3
    s = M2Projection.apply(s, patch("0", "1", "11", List(
      M2PatchOp.Reorder("b", Some("x"), Some("a"), 2),
      M2PatchOp.Reorder("a", Some("x"), None, 3),
    )))
    assertEquals(s.rows.map(_.id), List("x", "b", "a"))
    assertEquals(s.rows.map(_.severity), List(0, 2, 3))
  }

  // ---------------------------------------------- stale claims & stages

  test("a stale claim on a REPLACEMENT record never regresses the observed badge") {
    // gen 1 observes conv-a at rev 8.
    var s = M2Projection.beginWindow(M2Projection.State(), winSub, gen)
    s = M2Projection.apply(s, part(0, 1, List(node("a", slot = 0, conversation = Some("conv-a"),
      claim = Some(ClaimBadge(Some("ana"), Counter.of("8").get))))))
    s = M2Projection.apply(s, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("10").get, true, None, false, false))
    assertEquals(s.maxClaimRev.get("conv-a"), Some(Counter.of("8").get))
    // gen 2's replacement carries a STALE observation (rev 7) for conv-a.
    s = M2Projection.beginWindow(s, winSub, gen2)
    s = M2Projection.apply(s, partAt(gen2, 0, 1, List(node("a", slot = 0,
      conversation = Some("conv-a"),
      claim = Some(ClaimBadge(Some("late"), Counter.of("7").get))))))
    s = M2Projection.apply(s, M2ServerFrame.Ready(winSub, gen2, ZoomStage.Full,
      Counter.of("10").get, true, None, false, false))
    // The stale badge NEVER wins; the max never regresses. FALSIFIER (wire
    // main): `place` (snapshot parts) updates maxClaimRev non-regressively
    // but writes the STALE badge to the row verbatim — unlike the Upsert op
    // handler, which suppresses stale badges. Replacement must match.
    assertEquals(s.node("a").flatMap(_.claim).map(_.claimRev.toString), Some("8"))
    assertEquals(s.node("a").flatMap(_.claim).flatMap(_.owner), Some("ana"))
    assertEquals(s.maxClaimRev.get("conv-a").map(_.toString), Some("8"))
  }

  test("a stage change without a new generation fails closed (no silent stage switch)") {
    // Stage changes REPLACE the window via an advanced generation — a patch
    // carrying a DIFFERENT stage is a protocol violation. FALSIFIER (wire
    // main): the patch applies and silently switches the stage.
    var s = live // stage Full
    val rowsBefore = s.rows
    s = M2Projection.apply(s, M2ServerFrame.Patch(winSub, gen, Counter.of("0").get,
      Counter.of("1").get, Counter.of("11").get, ZoomStage.Compact,
      List(M2PatchOp.Upsert(node("z")))))
    assert(M2Projection.resnapshotReason(s).isDefined)
    assertEquals(s.stage, Some(ZoomStage.Full)) // NOT switched
    assert(s.node("z").isEmpty) // ops NOT applied
    assertEquals(s.rows, rowsBefore)
  }

  // ------------------------------------------------------ queued chains

  test("a pre-ready queued chain 0->1->2 applies IN SEQUENCE with per-frame validation") {
    var s = started
    s = M2Projection.apply(s, part(0, 1, List(node("a"))))
    s = M2Projection.apply(s, patch("0", "1", "10", List(M2PatchOp.Upsert(node("b")))), 100)
    s = M2Projection.apply(s, patch("1", "2", "11", List(M2PatchOp.Upsert(node("c")))), 80)
    s = M2Projection.apply(s, patch("2", "3", "12", List(M2PatchOp.Upsert(node("d")))), 60)
    s = M2Projection.apply(s, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("10").get, true, None, false, false))
    // FALSIFIER (wire main): every queued base is compared against ZERO —
    // the second link (base 1) wrongly forces a resnapshot.
    assertEquals(M2Projection.resnapshotReason(s), None)
    assertEquals(s.phase, M2Projection.Phase.Live)
    assertEquals(s.projection, Some(Counter.of("3").get))
    assertEquals(s.watermark, Some(Counter.of("12").get))
    assert(s.node("b").isDefined && s.node("c").isDefined && s.node("d").isDefined)
    // FALSIFIER (wire main): the queued patches' consumed bytes are credited
    // WHEN APPLIED (at ready) — PER FRAME (each patch its OWN exact bytes and
    // through), never a summed cross-frame total. The opened part's 0 bytes
    // ride first; a summed "240" ACK matches NOTHING in the server's
    // strict-FIFO exact-byte ledger. Drain the FIFO in order.
    val (q1, a1) = M2Projection.takeWindowAck(s)
    val (q2, a2) = M2Projection.takeWindowAck(q1)
    val (q3, a3) = M2Projection.takeWindowAck(q2)
    val (q4, a4) = M2Projection.takeWindowAck(q3)
    val (_, a5) = M2Projection.takeWindowAck(q4)
    assertEquals(List(a1, a2, a3, a4, a5).flatten, List(
      (Counter.of("10").get, 0),    // the opened part (0 wire bytes in test)
      (Counter.of("10").get, 100),  // patch 0->1, through=10
      (Counter.of("11").get, 80),   // patch 1->2, through=11
      (Counter.of("12").get, 60),   // patch 2->3, through=12
    ))
  }

  test("queued patches validate base/next/through per frame, exactly like live patches") {
    // base != the RUNNING projection (not zero-relative): staleBase.
    var s = started
    s = M2Projection.apply(s, part(0, 1, List(node("a"))))
    s = M2Projection.apply(s, patch("0", "1", "10", List(M2PatchOp.Upsert(node("b")))), 10)
    s = M2Projection.apply(s, patch("5", "6", "11", List(M2PatchOp.Upsert(node("c")))), 10)
    s = M2Projection.apply(s, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("10").get, true, None, false, false))
    assertEquals(M2Projection.resnapshotReason(s), Some("staleBase"))
    // next <= base within the queue: invalidPatch.
    var s2 = started
    s2 = M2Projection.apply(s2, part(0, 1, List(node("a"))))
    s2 = M2Projection.apply(s2, patch("0", "1", "10", List(M2PatchOp.Upsert(node("b")))), 10)
    s2 = M2Projection.apply(s2, patch("1", "1", "11", List(M2PatchOp.Upsert(node("c")))), 10)
    s2 = M2Projection.apply(s2, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("10").get, true, None, false, false))
    assertEquals(M2Projection.resnapshotReason(s2), Some("invalidPatch"))
    // through decreasing within the queue: journalGap.
    var s3 = started
    s3 = M2Projection.apply(s3, part(0, 1, List(node("a"))))
    s3 = M2Projection.apply(s3, patch("0", "1", "12", List(M2PatchOp.Upsert(node("b")))), 10)
    s3 = M2Projection.apply(s3, patch("1", "2", "11", List(M2PatchOp.Upsert(node("c")))), 10)
    s3 = M2Projection.apply(s3, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("10").get, true, None, false, false))
    assertEquals(M2Projection.resnapshotReason(s3), Some("journalGap"))
    // Once one queued link fails validation the REST of the queue is dropped
    // (no partial application after a protocol violation).
    var s4 = started
    s4 = M2Projection.apply(s4, part(0, 1, List(node("a"))))
    s4 = M2Projection.apply(s4, patch("0", "1", "10", List(M2PatchOp.Upsert(node("b")))), 10)
    s4 = M2Projection.apply(s4, patch("5", "6", "11", List(M2PatchOp.Upsert(node("c")))), 10)
    s4 = M2Projection.apply(s4, patch("1", "2", "12", List(M2PatchOp.Upsert(node("d")))), 10)
    s4 = M2Projection.apply(s4, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("10").get, true, None, false, false))
    assertEquals(M2Projection.resnapshotReason(s4), Some("staleBase"))
    assert(s4.node("c").isEmpty) // the failed link applied NOTHING
    assert(s4.node("d").isEmpty) // and the queue STOPPED at the failure
  }

  // ------------------------------------------- stale frames & revocation

  test("stale-generation and foreign frames never mutate state or request a reload") {
    var s = live
    val before = s
    // Foreign subId.
    s = M2Projection.apply(s, M2ServerFrame.Patch("other-sub", gen, Counter.of("0").get,
      Counter.of("1").get, Counter.of("11").get, ZoomStage.Full, List(M2PatchOp.Remove("a"))))
    assertEquals(s, before)
    // Stale generation (older).
    s = M2Projection.apply(s, M2ServerFrame.Patch(winSub, Counter.of("0").get, Counter.of("0").get,
      Counter.of("1").get, Counter.of("99").get, ZoomStage.Full, List(M2PatchOp.Remove("a"))))
    assertEquals(s, before)
    // A STALE revocation reset is discarded — NO purge, NO reload request.
    s = M2Projection.apply(s, M2ServerFrame.Reset(winSub, Counter.of("0").get, M2ResetReason.AccessRevoked))
    assertEquals(s, before)
    assertEquals(M2Projection.resnapshotReason(s), None)
    assert(s.node("a").isDefined)
  }

  test("access revocation on ANY current slot purges everything (incl. history); a stale one does not") {
    var s = liveWithHistory
    assert(s.history.isDefined && s.window.isDefined)
    // Window-slot revocation: full purge (preserved behavior).
    assertEquals(M2Projection.apply(s, M2ServerFrame.Reset(winSub, gen, M2ResetReason.AccessRevoked)),
      M2Projection.State())
    // FALSIFIER (wire main): history-slot revocation purges HISTORY ONLY —
    // access is revoked for the WHOLE session: ANY current slot's
    // accessRevoked must purge EVERYTHING (window rows, history pages,
    // resolves, both subscriptions).
    val purged = M2Projection.apply(s, M2ServerFrame.Reset(histSub, Counter.of("1").get,
      M2ResetReason.AccessRevoked))
    assertEquals(purged, M2Projection.State())
    // A NON-revocation history reset keeps the slot semantics (purge pages +
    // re-watch) — preserved from the prior checks: the window survives.
    val gap = M2Projection.apply(s, M2ServerFrame.Reset(histSub, Counter.of("1").get,
      M2ResetReason.JournalGap))
    assert(gap.historyResubscribe)
    assert(gap.window.isDefined)
  }

  // ------------------------------------------------- ready flags & ACKs

  test("Ready exposes anchorHit/anchorNeighbor/hasMore verbatim (server: anchorHit OR anchor.isEmpty) and is never ACKed") {
    // Server (M2Session.installSnapshot): anchorHit = page.anchorHit ||
    // anchor.isEmpty. The client stores the flags VERBATIM; anchorHit=false
    // + neighbor drives the deterministic nearest fallback (app-level),
    // never a silent re-anchor. m2.ready is a control frame: NEVER ACKed.
    var s = started
    s = M2Projection.apply(s, part(0, 1, List(node("a"))), wireBytes = 50)
    s = M2Projection.apply(s, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("10").get, anchorHit = false, anchorNeighbor = Some("n-near"),
      hasMoreBefore = true, hasMoreAfter = false), 64)
    assertEquals(s.anchorHit, Some(false))
    assertEquals(s.anchorNeighbor, Some("n-near"))
    assertEquals(s.hasMoreBefore, Some(true))
    assertEquals(s.hasMoreAfter, Some(false))
    assertEquals(s.phase, M2Projection.Phase.Live)
    // ready is a control frame: it credits NOTHING. Only the opened part's
    // own 50 bytes are pending (ready's 64 bytes are absent).
    val (sAck, partAck) = M2Projection.takeWindowAck(s)
    assertEquals(partAck, Some((Counter.of("10").get, 50)))
    val (_, readyAck) = M2Projection.takeWindowAck(sAck)
    assertEquals(readyAck, None)
  }

  test("window ACKs are per credited frame with exact bytes; history ACKs ride the history slot with through=0") {
    // Per-frame accounting: each consumed opened/chunk/patch is ACKed with
    // its OWN exact byte count immediately (no batching across frames).
    var s = started
    s = M2Projection.apply(s, part(0, 2, List(node("a"))), wireBytes = 120)
    val (afterFirst, ackFirst) = M2Projection.takeWindowAck(s)
    assertEquals(ackFirst, Some((Counter.of("10").get, 120)))
    val (_, drainedFirst) = M2Projection.takeWindowAck(afterFirst)
    assertEquals(drainedFirst, None) // drained
    s = M2Projection.apply(afterFirst, part(1, 2, List(node("b"))), wireBytes = 80)
    val (afterSecond, ackSecond) = M2Projection.takeWindowAck(s)
    assertEquals(ackSecond, Some((Counter.of("10").get, 80)))
    // History: the page credits the HISTORY slot; the window ACK never sees it.
    var h = M2Projection.beginHistory(M2Projection.State(), histSub, Counter.of("1").get)
    h = M2Projection.apply(h, M2ServerFrame.HistoryPage(histSub, Counter.of("1").get, "conv-a",
      None, List(HistoryRow(1.0, "event", "{}")), false), wireBytes = 200)
    val (afterHist, histAck) = M2Projection.takeHistoryAck(h)
    assertEquals(histAck, Some((histSub, Counter.of("1").get, zero, 200)))
    val (_, histDrained) = M2Projection.takeHistoryAck(afterHist)
    assertEquals(histDrained, None)
    // The window slot never sees the history page's bytes.
    val (_, winNone) = M2Projection.takeWindowAck(h)
    assertEquals(winNone, None)
  }

  // ============================================== NEW corrections (grant 2)
  //
  // Falsifiers for the wire corrections prepared in the scratch
  // M2Projection.scala. Each cites a CONCRETE actual example (server shape
  // verified read-only against M2Session/M2SnapshotPartition/M2Diff).

  test("excess parts beyond the declared total are rejected") {
    // total=1 declared; a second part (seq=1 >= total) is excess — the
    // server's buildParts emits exactly `total` parts.
    var s = started
    s = M2Projection.apply(s, part(0, 1, List(node("a"))))
    s = M2Projection.apply(s, M2ServerFrame.Chunk(winSub, gen, 1, 1, ZoomStage.Full,
      BandKind.Geometry, Counter.of("10").get, List(node("b"))))
    assertEquals(M2Projection.resnapshotReason(s), Some("excessPart"))
    assert(s.node("b").isEmpty) // the excess part placed NOTHING
  }

  test("non-contiguous final slots fail closed at ready") {
    // The server's DFS read is contiguous 0..n-1 (zipWithIndex). A gap
    // (geometry slot 0 then slot 2, no slot 1) is corrupt — concrete example
    // of a hole in the window that would misplace every later row.
    var s = started
    s = M2Projection.apply(s, part(0, 2, List(node("a", slot = 0))))
    s = M2Projection.apply(s, part(1, 2, List(node("c", slot = 2)))) // gap at 1
    s = M2Projection.apply(s, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("10").get, true, None, false, false))
    assertEquals(M2Projection.resnapshotReason(s), Some("nonContiguousSlots"))
    assertEquals(s.phase, M2Projection.Phase.Snapshot) // never Live
  }

  test("a labels-band record overlaying a DIFFERENT slot fails closed") {
    // Geometry places "g" at slot 5; the labels band MUST overlay the SAME
    // slot (server: toGeometryRecord/labels share slots). A label at slot 6
    // would split the row (geometry at 5, label at 6).
    var s = started
    s = M2Projection.apply(s, part(0, 2, List(node("g", slot = 5)))) // Geometry
    s = M2Projection.apply(s, M2ServerFrame.Chunk(winSub, gen, 1, 2, ZoomStage.Full,
      BandKind.Labels, Counter.of("10").get, List(node("g", slot = 6))))
    assertEquals(M2Projection.resnapshotReason(s), Some("labelMismatch"))
    assertEquals(s.node("g").map(_.slot), Some(5)) // geometry slot intact
  }

  test("maxClaimRev is bounded across 1000 windows (pruned to the replaced rows)") {
    // Each window introduces a FRESH conversation; at ready maxClaimRev is
    // pruned to the replaced rows' conversations, so it cannot accumulate
    // across 1000 generations.
    var s = M2Projection.State()
    var gens = Counter.of("0").get
    for (i <- 1 to 1000) {
      gens = Counter.next(gens)
      s = M2Projection.beginWindow(s, winSub, gens)
      s = M2Projection.apply(s, partAt(gens, 0, 1, List(
        node(s"w$i", slot = 0, conversation = Some(s"conv-$i"),
          claim = Some(ClaimBadge(Some("ana"), Counter.of("1").get))))))
      s = M2Projection.apply(s, M2ServerFrame.Ready(winSub, gens, ZoomStage.Full,
        Counter.of("10").get, true, None, false, false))
    }
    assertEquals(s.maxClaimRev.size, 1)
    assert(s.maxClaimRev.contains("conv-1000"))
    assert(!s.maxClaimRev.contains("conv-1"))
  }

  test("rows are bounded in-generation after a patch (upsert flood rejected)") {
    // The row list is bounded by MaxSlot+1 (500 distinct slots). An upsert
    // flood past the bound is rejected rather than growing without limit.
    var s = live // 1 row
    val flood = (0 to (M2Protocol.Limits.MaxSlot + 1)).toList.map(i =>
      M2PatchOp.Upsert(node(s"flood-$i", slot = i % (M2Protocol.Limits.MaxSlot + 1))))
    s = M2Projection.apply(s, patch("0", "1", "11", flood))
    assertEquals(M2Projection.resnapshotReason(s), Some("rowOverflow"))
  }

  test("a patch combining removal and keyed reorder yields the exact new ordered set") {
    // [a, b, c, d] -> remove "b", reorder "d" immediately before "a".
    // Server M2Diff emits removals first, then ops in the NEW DFS order;
    // the client ends at EXACTLY [d, a, c] (keyed by id, not record identity).
    var s = liveRows4 // [a, b, c, d]
    s = M2Projection.apply(s, patch("0", "1", "11", List(
      M2PatchOp.Remove("b"),
      M2PatchOp.Reorder("d", None, Some("a"), 7),
    )))
    assertEquals(s.rows.map(_.id), List("d", "a", "c"))
    assertEquals(s.node("d").map(_.severity), Some(7))
    assert(s.node("b").isEmpty)
  }

  // ------------------------------------------- review corrections (grant 3)

  test("a geometry id reused by a LATER geometry chunk of the same generation is rejected") {
    // The server emits each node in EXACTLY one geometry chunk. Concrete
    // example: geometry chunk 0 places "g" (slot 5); a LATER geometry chunk
    // re-using "g" is a cross-chunk duplicate (corrupt) — never a silent
    // replace, and the first placement stays intact.
    var s = started
    s = M2Projection.apply(s, part(0, 2, List(node("g", slot = 5)))) // geometry chunk 0
    s = M2Projection.apply(s, part(1, 2, List(node("g", slot = 6)))) // chunk 1 re-uses "g"
    assertEquals(M2Projection.resnapshotReason(s), Some("duplicateRecord"))
    assertEquals(s.node("g").map(_.slot), Some(5))
  }

  test("a labels-band record with NO matching geometry (alien id) is rejected") {
    // The labels band overlays geometry of the SAME generation. A label whose
    // id the geometry band never placed is an alien/forged overlay. Concrete
    // example: geometry places "g" (slot 5); a labels record for "alien"
    // (never placed by geometry) at slot 7 is rejected and places NOTHING.
    var s = started
    s = M2Projection.apply(s, part(0, 2, List(node("g", slot = 5)))) // Geometry
    s = M2Projection.apply(s, M2ServerFrame.Chunk(winSub, gen, 1, 2, ZoomStage.Full,
      BandKind.Labels, Counter.of("10").get,
      List(node("alien", slot = 7))))
    assertEquals(M2Projection.resnapshotReason(s), Some("labelMismatch"))
    assert(s.node("alien").isEmpty)
    assertEquals(s.node("g").map(_.slot), Some(5))
  }

  test("a labels overlay must match geometry placed in the SAME generation") {
    // A generation's labels band may only overlay ITS OWN geometry. Concrete
    // example: gen 1 places "g"; gen 2 (fresh geometry bookkeeping) sends a
    // labels record for "g" WITHOUT gen-2 geometry — the gen-1 geometry does
    // NOT satisfy gen 2, so the overlay is an alien and fails closed.
    var s = M2Projection.beginWindow(M2Projection.State(), winSub, gen)
    s = M2Projection.apply(s, part(0, 1, List(node("g", slot = 5))))
    s = M2Projection.apply(s, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("10").get, true, None, false, false))
    // gen 2: begin a NEW generation (fresh geometry bookkeeping). Its geometry
    // places "h"; a labels overlay for "g" is alien to gen 2 even though gen 1
    // placed "g" — the previous generation's geometry must NOT satisfy it.
    s = M2Projection.beginWindow(s, winSub, gen2)
    s = M2Projection.apply(s, partAt(gen2, 0, 2, List(node("h", slot = 0)))) // gen-2 geometry "h"
    s = M2Projection.apply(s, M2ServerFrame.Chunk(winSub, gen2, 1, 2, ZoomStage.Full,
      BandKind.Labels, Counter.of("10").get, List(node("g", slot = 5)))) // alien to gen 2
    assertEquals(M2Projection.resnapshotReason(s), Some("labelMismatch"))
  }

  test("rapid 1000 incomplete generation switches (NO Ready) keep rows and maxClaimRev bounded") {
    // genPlacedIds only replaces retained rows AT ready; a generation that
    // never reaches Ready must not accumulate. beginWindow DROPS an
    // incomplete (non-Live) previous generation's partial rows and prunes
    // maxClaimRev to the retained conversations, so 1000 rapid switches stay
    // bounded to the LAST generation's single row / conversation.
    var s = M2Projection.State()
    var gens = Counter.of("0").get
    for (i <- 1 to 1000) {
      gens = Counter.next(gens)
      s = M2Projection.beginWindow(s, winSub, gens)
      s = M2Projection.apply(s, partAt(gens, 0, 1, List(
        node(s"w$i", slot = 0, conversation = Some(s"conv-$i"),
          claim = Some(ClaimBadge(Some("ana"), Counter.of("1").get))))))
      // NO Ready — the generation stays incomplete.
    }
    assertEquals(s.rows.size, 1)
    assertEquals(s.rows.map(_.id), List("w1000"))
    assertEquals(s.maxClaimRev.size, 1)
    assert(s.maxClaimRev.contains("conv-1000"))
    assert(!s.maxClaimRev.contains("conv-1"))
  }

  test("rows are ACTUALLY sorted by slot after Ready (list order, not just a contiguous multiset)") {
    // Geometry at nonzero slots + labels overlay + overscan on BOTH edges:
    // the final row LIST must be in ascending slot order (server DFS order),
    // verified by reading the list directly — not a `.sorted` multiset.
    var s = M2Projection.beginWindow(M2Projection.State(), winSub, gen)
    s = M2Projection.apply(s, M2ServerFrame.Opened(winSub, gen, 0, 3, ZoomStage.Full,
      BandKind.Geometry, Counter.of("10").get,
      List(geo("g40", 40), geo("g41", 41), geo("g42", 42))))
    s = M2Projection.apply(s, M2ServerFrame.Chunk(winSub, gen, 1, 3, ZoomStage.Full,
      BandKind.Labels, Counter.of("10").get,
      List(node("g40", slot = 40, assignment = Some("l40")),
           node("g41", slot = 41, assignment = Some("l41")),
           node("g42", slot = 42, assignment = Some("l42")))))
    val below = (0 until 40).toList.map(i => node(s"o$i", slot = i))
    val above = (43 until 46).toList.map(i => node(s"o$i", slot = i))
    s = M2Projection.apply(s, M2ServerFrame.Chunk(winSub, gen, 2, 3, ZoomStage.Full,
      BandKind.Overscan, Counter.of("10").get, below ++ above))
    s = M2Projection.apply(s, M2ServerFrame.Ready(winSub, gen, ZoomStage.Full,
      Counter.of("10").get, true, None, false, false))
    // The LIST order is exactly the ascending slot run (non-decreasing at all).
    val slots = s.rows.map(_.slot)
    assertEquals(slots, slots.sorted)
    assertEquals(slots, (0 until 46).toList)
    // geometry at nonzero slots painted, labels overlay replaced (not duplicated).
    assertEquals(s.rows.size, 46)
    assertEquals(s.rows.count(_.id.startsWith("g")), 3)
    assertEquals(s.node("g41").flatMap(_.assignment), Some("l41"))
  }