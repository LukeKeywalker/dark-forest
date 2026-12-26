package darkforest.server

import darkforest.core.{ActorId, Command, CommandId, ConversationId, ConversationStatus, ForestId, Intent, JournalEntry, JournalRangeProof, NodeId, NodeKind, ReadPredicate, Reply, RoutingStamp, StoreGrant, TreeNode, WindowCoverage, WindowRequest, WorkspaceId}
import darkforest.screen.m2.ZoomStage
import darkforest.wire.{ClaimOwner, Counter, M2ClientFrame, M2NodeRecord, M2PatchOp, M2ResetReason, M2ServerFrame}
import darkforest.wire.m2.M2Projection
import munit.FunSuite

import java.util.concurrent.{Callable, CountDownLatch, Executors, TimeUnit}
import scala.concurrent.duration.*

import M2TestSupport.*

/**
 * M2-INVALIDATION-1D-20261223-1212 (actor D).
 *
 * Pins the CONSERVATIVE M2 window-refresh routing contract (C's pure `M2Invalidation` + A's
 * `journalRange` store proof) and gates the real-server differential parity:
 *  - PART 1-3: PURE unit tests for `M2Invalidation.canSkip` — EVERY fail-closed branch, no
 *    timing, no store: None / non-exact slice / empty / Aggregate / safe-op / predicate gates.
 *  - PART 4:   `M2TestForest.journalRange` — exact head-ordered proof, bounded <=256, gap => None.
 *  - PART 5:   the real running-server DIFFERENTIAL parity gate on STAMPED forests
 *    (`authoritativeStamps = true` — the unstamped default can NEVER skip): two disjoint actors,
 *    a controlled claim with an exact `Reply` + a bounded ujson routing-metric delta barrier,
 *    a genuine concurrent claim/release race behind ready/release latches, strict per-patch chain
 *    validation (base == running projection, next == base+1, through >= watermark), and COMPLETE
 *    ordered live rows (slots, exact claims) equal to fresh same-request captures. Every wait is
 *    a bounded until-predicate barrier (never a sleep as the success criterion, never
 *    timeout-as-success).
 *
 * The differential spec is the PARITY GATE for the routing contract (C owns `M2Session` +
 * `M2ProtocolSpec`). Every wait is a bounded barrier (awaitM2 / drainUntil / awaitRoutingDelta /
 * awaitJournalChange / latches) — no fixed sleeps, never timeout-as-success.
 */
class M2InvalidationSpec extends FunSuite:

  // ------------------------------------------------------------------ fixtures

  private val Forest = ForestId("main")
  private val OakTarget = ConversationId("conv-oak-target") // retained root (in-view)
  private val OakOther = ConversationId("conv-oak-other") // offscreen candidate
  private val Maple = ConversationId("conv-maple-1")
  private val Ana = ActorId("ana")
  private val Ben = ActorId("ben")

  /** A journal entry with an EXPLICIT commitHead (pure canSkip slice tests; M2TestForest does
    * not set this field, but canSkip keys its contiguity re-check on it). */
  private def je(
      seq: Long,
      head: Long,
      op: String,
      revBefore: Long,
      revAfter: Long,
      conv: ConversationId = OakOther,
      owner: Option[ActorId] = None,
  ): JournalEntry =
    JournalEntry(seq = seq, forestId = Forest, conversationId = conv, op = op,
      revBefore = revBefore, revAfter = revAfter, ownerAfter = owner, commitHead = head)

  /** A retained ROOT node carrying a conversation (feeds canSkip's retainedRootConvs). */
  private def retainedRoot(id: String, conv: String, slot: Int): M2NodeRecord =
    M2NodeRecord(
      id = id, born = 100.0, state = "Growing", parent = None,
      conversation = Some(conv), assignment = None, badge = "", depth = 0,
      severity = 0, slot = slot, folded = false, topLevelCanvas = None,
      aggregateRuns = None, aggregateActivity = None, claim = None,
    )

  private val retainedOak: List[M2NodeRecord] = List(retainedRoot("n-oak-a", "conv-oak-target", 0))

  /** Thin wrapper so each test reads as one assertion. */
  private def skip(
      after: Long,
      through: Long,
      entries: Option[List[JournalEntry]],
      stage: ZoomStage = ZoomStage.Full,
      preds: Set[ReadPredicate] = Set.empty,
      retained: List[M2NodeRecord] = retainedOak,
  ): Boolean =
    M2Invalidation.canSkip(Forest, after, through, entries, stage, preds, retained)

  // ===================== PART 1 — canSkip: the proof gate (fail-closed) =====================

  test("canSkip: no proof (None) => false; never a vacuous skip") {
    assertEquals(skip(0, 5, None), false)
  }

  test("canSkip: a NON-positive interval is never a skip — equal AND inverted both => false") {
    // C's canSkip requires a STRICTLY-POSITIVE interval: an equal interval (Some(Nil)) carries no
    // committed change that could justify skipping, and an inverted range (through < after) is a
    // caller error. NOTE the deliberate asymmetry pinned in PART 4: the STORE's journalRange
    // yields Some(Nil) for an equal interval, yet canSkip REJECTS that very same interval.
    assertEquals(skip(5, 5, Some(Nil)), false)
    assertEquals(skip(5, 4, Some(Nil)), false) // through < after: inverted
  }

  test("canSkip: a hole in the head sequence => false") {
    val slice = List(je(1, 1, "activity", 7, 7), je(2, 2, "activity", 7, 7), je(3, 4, "activity", 7, 7))
    assertEquals(skip(0, 4, Some(slice)), false) // heads 1,2,4 — hole at 3
  }

  test("canSkip: underrun (first head > afterHead+1) => false") {
    val slice = List(je(1, 2, "activity", 7, 7), je(2, 3, "activity", 7, 7))
    assertEquals(skip(0, 3, Some(slice)), false) // expects head 1 first
  }

  test("canSkip: wrong forest => false") {
    val slice = List(JournalEntry(1, ForestId("other"), OakOther, "activity", 7, 7, None, 1))
    assertEquals(skip(0, 1, Some(slice)), false)
  }

  test("canSkip: negative afterHead is a caller error => false") {
    assertEquals(skip(-1, 2, Some(Nil)), false)
  }

  test("canSkip: out-of-order heads => false") {
    val slice = List(je(1, 2, "activity", 7, 7), je(2, 1, "activity", 7, 7))
    assertEquals(skip(0, 2, Some(slice)), false)
  }

  test("canSkip: oversize interval (> MaxRange=256) => false; exactly 256 contiguous => true") {
    val over = (1 to 257).map(i => je(i.toLong, i.toLong, "activity", 7, 7)).toList
    assertEquals(skip(0, 257, Some(over)), false)
    val exact = (1 to 256).map(i => je(i.toLong, i.toLong, "activity", 7, 7)).toList
    assertEquals(skip(0, 256, Some(exact)), true)
  }

  // ===================== PART 2 — canSkip: safe-op classification (Full/Compact) =====================

  test("canSkip: activity-only same-rev interval is irrelevant in Full AND Compact => true") {
    val slice = List(je(1, 1, "activity", 7, 7, OakOther), je(2, 2, "activity", 8, 8, Maple))
    assertEquals(skip(0, 2, Some(slice), ZoomStage.Full), true)
    assertEquals(skip(0, 2, Some(slice), ZoomStage.Compact), true)
  }

  test("canSkip: activity that moves a revision => false (not the exclusive latestActivity effect)") {
    assertEquals(skip(0, 1, Some(List(je(1, 1, "activity", 7, 8, OakOther)))), false)
  }

  test("canSkip: activity with an empty conversation => false") {
    assertEquals(skip(0, 1, Some(List(je(1, 1, "activity", 7, 7, ConversationId(""))))), false)
  }

  test("canSkip: well-formed OFFSCREEN claim (+1 rev, owner set) => true") {
    assertEquals(skip(0, 1, Some(List(je(1, 1, "claim", 7, 8, OakOther, Some(Ana))))), true)
  }

  test("canSkip: well-formed OFFSCREEN release (+1 rev, owner cleared) => true") {
    assertEquals(skip(0, 1, Some(List(je(1, 1, "release", 8, 9, OakOther, None)))), true)
  }

  test("canSkip: claim on a RETAINED root conversation => false") {
    assertEquals(skip(0, 1, Some(List(je(1, 1, "claim", 7, 8, OakTarget, Some(Ana))))), false)
  }

  test("canSkip: claim/release without a +1 revision step => false") {
    assertEquals(skip(0, 1, Some(List(je(1, 1, "claim", 7, 9, OakOther, Some(Ana))))), false)
    assertEquals(skip(0, 1, Some(List(je(1, 1, "release", 8, 10, OakOther, None)))), false)
  }

  test("canSkip: claim that leaves no owner => false; release that leaves an owner => false") {
    assertEquals(skip(0, 1, Some(List(je(1, 1, "claim", 7, 8, OakOther, None)))), false)
    assertEquals(skip(0, 1, Some(List(je(1, 1, "release", 8, 9, OakOther, Some(Ana))))), false)
  }

  test("canSkip: an owner-dependent predicate (Unclaimed) disables the claim/release skip") {
    val slice = List(je(1, 1, "claim", 7, 8, OakOther, Some(Ana)))
    assertEquals(skip(0, 1, Some(slice), preds = Set(ReadPredicate.Unclaimed)), false)
    assertEquals(skip(0, 1, Some(slice), preds = Set(ReadPredicate.Failed, ReadPredicate.Growing)), true)
  }

  test("canSkip: a WHITESPACE-PADDED owner is not canonical => the claim never skips") {
    assertEquals(skip(0, 1, Some(List(je(1, 1, "claim", 7, 8, OakOther, Some(ActorId(" ana ")))))), false)
  }

  test("canSkip: a WHITESPACE-PADDED conversation id is not canonical => never skips") {
    val padded = ConversationId(" conv-oak-other ")
    assertEquals(skip(0, 1, Some(List(je(1, 1, "claim", 7, 8, padded, Some(Ana))))), false)
    assertEquals(skip(0, 1, Some(List(je(1, 1, "activity", 7, 7, padded)))), false)
  }

  test("canSkip: a retained root with a MISSING conversation poisons the set => claim/release never skip") {
    val noConvRoot = M2NodeRecord(
      id = "n-no-conv", born = 100.0, state = "Growing", parent = None,
      conversation = None, assignment = None, badge = "", depth = 0,
      severity = 0, slot = 0, folded = false, topLevelCanvas = None,
      aggregateRuns = None, aggregateActivity = None, claim = None)
    assertEquals(skip(0, 1, Some(List(je(1, 1, "claim", 7, 8, OakOther, Some(Ana)))),
      retained = List(noConvRoot)), false)
  }

  test("canSkip: structural / unknown ops always refresh") {
    for op <- List("node-upsert", "node-remove", "severity", "unknown", "") do
      assertEquals(skip(0, 1, Some(List(je(1, 1, op, 7, 7, OakOther)))), false, s"op=$op")
  }

  test("canSkip: one unsafe entry fails the whole interval") {
    val slice = List(
      je(1, 1, "activity", 7, 7, OakOther),
      je(2, 2, "node-upsert", 7, 7, OakOther),
      je(3, 3, "claim", 8, 9, OakOther, Some(Ana)),
    )
    assertEquals(skip(0, 3, Some(slice)), false)
  }

  test("canSkip: all-safe mixed interval => true") {
    val slice = List(
      je(1, 1, "activity", 7, 7, OakOther),
      je(2, 2, "claim", 7, 8, Maple, Some(Ben)),
      je(3, 3, "release", 8, 9, OakOther, None),
    )
    assertEquals(skip(0, 3, Some(slice)), true)
  }

  // ===================== PART 2b — canSkip: the STAMP axis (stampsAgree), the SECOND gate =====================
  //
  // A journal-proof skip is NECESSARY but NOT sufficient: a skip ALSO requires that NO global
  // invalidation (grant / revoke / prune / topology — Pg bumps `viewEpoch`) and NO unjournaled
  // claim write (Pg `claimWrites` counts affected claim rows INCLUDING unjournaled ones) happened
  // inside the interval. `stampsAgree` is the pure, deterministic test for that axis. BOTH axes
  // must hold before a subscription may skip its window refresh.

  private def stamp(epoch: Long, writes: Long): Option[RoutingStamp] = Some(RoutingStamp(epoch, writes))

  test("stampsAgree: equal viewEpoch + claimWrites delta == well-formed claim/release count => true") {
    val entries = Some(List(
      je(1, 1, "claim", 7, 8, OakOther, Some(Ana)),
      je(2, 2, "release", 0, 1, OakOther, None),
    ))
    assertEquals(M2Invalidation.stampsAgree(stamp(5, 10), stamp(5, 12), entries), true,
      "viewEpoch equal AND claimWrites delta (2) == 2 well-formed claim/release => agree")
  }

  test("stampsAgree: a viewEpoch mismatch (a GLOBAL invalidation the journal cannot see) => false") {
    val entries = Some(List(je(1, 1, "activity", 7, 7, OakOther)))
    assertEquals(M2Invalidation.stampsAgree(stamp(5, 3), stamp(6, 3), entries), false,
      "viewEpoch moved (grant/revoke/prune/topology) => refresh")
  }

  test("stampsAgree: an UNJOURNALLED claim write (delta EXCEEDS the journal count) => false") {
    // the interval journals ONE well-formed claim, but claimWrites moved by TWO => an unjournaled
    // claim effect the journal proof cannot see => the stamp delta must NOT match => refresh.
    val entries = Some(List(je(1, 1, "claim", 7, 8, OakOther, Some(Ana))))
    assertEquals(M2Invalidation.stampsAgree(stamp(5, 10), stamp(5, 12), entries), false,
      "claimWrites delta (2) != 1 well-formed claim => an unjournaled write => refresh")
    assertEquals(M2Invalidation.stampsAgree(stamp(5, 10), stamp(5, 11), entries), true,
      "delta (1) == 1 well-formed claim => agree")
  }

  test("stampsAgree: ANY missing / negative stamp => false (uncertainty never skips)") {
    val entries = Some(List(je(1, 1, "claim", 7, 8, OakOther, Some(Ana))))
    assertEquals(M2Invalidation.stampsAgree(None, stamp(5, 11), entries), false, "slot stamp absent")
    assertEquals(M2Invalidation.stampsAgree(stamp(5, 10), None, entries), false, "current stamp absent")
    assertEquals(M2Invalidation.stampsAgree(None, None, entries), false, "both absent")
    assertEquals(M2Invalidation.stampsAgree(stamp(-1, 10), stamp(-1, 10), entries), false, "negative epoch")
    assertEquals(M2Invalidation.stampsAgree(stamp(5, -1), stamp(5, -1), entries), false, "negative writes")
  }

  test("stampsAgree: NO entries (None) — only a ZERO claimWrites delta agrees (count is 0)") {
    assertEquals(M2Invalidation.stampsAgree(stamp(5, 10), stamp(5, 10), None), true, "delta 0 == count 0")
    assertEquals(M2Invalidation.stampsAgree(stamp(5, 10), stamp(5, 11), None), false, "delta 1 != count 0")
  }

  test("canSkip + stampsAgree: BOTH axes are required — a journal-safe interval with a moved stamp still refreshes") {
    val entries = Some(List(je(1, 1, "activity", 7, 7, OakOther)))
    // journal axis alone would skip (activity, same rev, offscreen conversation):
    assertEquals(M2Invalidation.canSkip(Forest, 0, 1, entries, ZoomStage.Full, Set.empty, retainedOak), true)
    // ... but the stamp axis rejects it (viewEpoch moved): a skip needs BOTH.
    assertEquals(M2Invalidation.stampsAgree(stamp(5, 0), stamp(6, 0), entries), false)
  }

  // ===================== PART 3 — canSkip: Aggregate ALWAYS defers =====================

  test("canSkip: Aggregate never skips an otherwise-safe activity interval") {
    assertEquals(skip(0, 1, Some(List(je(1, 1, "activity", 7, 7, OakOther))), ZoomStage.Aggregate), false)
  }

  test("canSkip: Aggregate never skips claim/release either") {
    assertEquals(skip(0, 1, Some(List(je(1, 1, "claim", 7, 8, OakOther, Some(Ana)))), ZoomStage.Aggregate), false)
  }

  test("canSkip: Aggregate NEVER skips — even an empty interval is false") {
    // Two independent reasons force false: the Aggregate band is a summary and ALWAYS defers, AND
    // a non-positive interval is rejected regardless of stage.
    assertEquals(skip(3, 3, Some(Nil), ZoomStage.Aggregate), false)
  }

  // ===================== PART 4 — M2TestForest.journalRange: exact head-ordered proof =====================

  test("journalRange: empty interval is trivially exact => Some(Nil)") {
    val f = new M2TestForest()
    assertEquals(f.journalRange(Forest, 0, 0), Some(Nil))
    assertEquals(f.journalRange(Forest, 7, 7), Some(Nil))
  }

  test("journalRange: negative afterHead => None (caller error, never a proof)") {
    val f = new M2TestForest()
    assertEquals(f.journalRange(Forest, -1, 5), None)
  }

  test("journalRange: oversize interval (> MaxRange=256) => None — width MaxRange+1 never proves") {
    val f = new M2TestForest()
    assertEquals(f.journalRange(Forest, 0, 257), None) // head-bound: width MaxRange+1 beyond head 0
    // Head pinned to 257 with NO rows: the head bound passes, so PROVE's oversize branch
    // (width > MaxRange) is what rejects the width-MaxRange+1 interval.
    f.injectHeadGap(257L)
    assertEquals(f.journalRange(Forest, 0, 257), None)
  }

  test("journalRange: an exact contiguous range proves head-ordered entries with real ops, revs, owners") {
    val f = new M2TestForest()
    // ana claims conv-oak-target (rev 7 -> 8): journals "claim" at head 1
    f.submit(Command(Forest, Ana, CommandId("cmd-c1"), OakTarget, Intent.Claim(7L)))
    // ana releases it (rev 8 -> 9): journals "release" at head 2
    f.submit(Command(Forest, Ana, CommandId("cmd-r1"), OakTarget, Intent.Release(8L)))
    assertEquals(f.head(Forest), 2L, "two appends must advance the head to 2")

    val proved = f.journalRange(Forest, 0, 2)
    assert(proved.isDefined, "exact (0,2] must be provable")
    val rows = proved.get
    assertEquals(rows.map(_.commitHead), List(1L, 2L)) // head populated from the commitHeads map
    assertEquals(rows.map(_.op), List("claim", "release"))
    assertEquals(rows.map(_.revBefore), List(7L, 8L))
    assertEquals(rows.map(_.revAfter), List(8L, 9L))
    assertEquals(rows.map(_.ownerAfter), List(Some(Ana), None))
    assertEquals(rows.map(_.forestId), List(Forest, Forest))
    // membership: EXACTLY the real journal (seq + conversation), in head order
    val real = f.journal(Forest)
    assertEquals(rows.map(_.seq), real.map(_.seq))
    assertEquals(rows.map(_.conversationId), real.map(_.conversationId))
  }

  test("journalRange: a contiguous sub-interval is provable on its own") {
    val f = new M2TestForest()
    f.submit(Command(Forest, Ana, CommandId("cmd-c1"), OakTarget, Intent.Claim(7L)))
    f.submit(Command(Forest, Ana, CommandId("cmd-r1"), OakTarget, Intent.Release(8L)))
    val sub = f.journalRange(Forest, 1, 2) // only head 2 (release)
    assert(sub.isDefined)
    assertEquals(sub.get.map(_.commitHead), List(2L))
    assertEquals(sub.get.map(_.op), List("release"))
  }

  test("journalRange: an injected head gap makes the straddling interval UNKNOWN => None") {
    val f = new M2TestForest()
    f.submit(Command(Forest, Ana, CommandId("cmd-c1"), OakTarget, Intent.Claim(7L))) // head 1
    f.injectHeadGap(5L) // advance the watermark to 5 with NO journal row (head/seq desync)
    assertEquals(f.journalRange(Forest, 0, 5), None) // expects heads 1..5, only head 1 has a row
    // the sub-gap interval is still exact (the gap is beyond it)
    assertEquals(f.journalRange(Forest, 0, 1).map(_.map(_.commitHead)), Some(List(1L)))
  }

  test("journalRange: forest-scoped — another forest's range is empty => None") {
    val f = new M2TestForest()
    f.submit(Command(Forest, Ana, CommandId("cmd-c1"), OakTarget, Intent.Claim(7L)))
    assertEquals(f.journalRange(ForestId("other"), 0, 1), None) // no "other" entries exist
  }

  test("journalRange: proving a range does NOT mutate the journal or the head") {
    val f = new M2TestForest()
    f.submit(Command(Forest, Ana, CommandId("cmd-c1"), OakTarget, Intent.Claim(7L)))
    val headBefore = f.head(Forest)
    val journalBefore = f.journal(Forest)
    f.journalRange(Forest, 0, 1)
    assertEquals(f.head(Forest), headBefore, "head must not move")
    assertEquals(f.journal(Forest), journalBefore, "journal rows must not mutate")
  }

  test("STORE-vs-canSkip asymmetry: journalRange yields Some(Nil) for an EQUAL interval; canSkip REJECTS it") {
    val f = new M2TestForest()
    // The STORE treats an equal interval (throughHead == afterHead) as the trivial EMPTY proof:
    assertEquals(f.journalRange(Forest, 7, 7), Some(Nil))
    assertEquals(f.journalRange(Forest, 0, 0), Some(Nil))
    // ... yet a SKIP requires a STRICTLY-POSITIVE interval, so canSkip rejects the very same
    // interval. This deliberate asymmetry IS the contract: an empty proof is never a skip reason.
    assertEquals(skip(7, 7, Some(Nil)), false)
    assertEquals(skip(0, 0, Some(Nil)), false)
  }

  // ===================== PART 4a — M2TestForest fixture: awaitJournalChange + covers =====================

  test("awaitJournalChange: NO advancement within the bound => false (timeout is never success)") {
    val f = new M2TestForest()
    val cov0 = f.journalCoverage(Forest)
    assertEquals(f.awaitJournalChange(Forest, cov0, 150L), false,
      "no journal change within the bound => false; a timeout must never read as success")
  }

  test("awaitJournalChange: an actual journal advance => true (coverage strictly past the captured seq)") {
    val f = new M2TestForest()
    val cov0 = f.journalCoverage(Forest)
    f.submit(Command(Forest, Ana, CommandId("cmd-adv"), OakTarget, Intent.Claim(7L)))
    assert(f.awaitJournalChange(Forest, cov0, 2000L), "a real journal advance must return true")
    assert(f.journalCoverage(Forest) > cov0, "coverage must have strictly advanced")
  }

  test("covers: normal contiguous flow — exact/sub-interval/empty true, missing head false") {
    val f = new M2TestForest()
    f.submit(Command(Forest, Ana, CommandId("cmd-c1"), OakTarget, Intent.Claim(7L))) // seq 1, head 1
    f.submit(Command(Forest, Ana, CommandId("cmd-r1"), OakTarget, Intent.Release(8L))) // seq 2, head 2
    assertEquals(f.covers(Forest, 0L, 2L), true, "the exact contiguous interval must be covered")
    assertEquals(f.covers(Forest, 1L, 2L), true, "a sub-interval must be covered")
    assertEquals(f.covers(Forest, 2L, 2L), true, "an empty interval is trivially covered")
    assertEquals(f.covers(Forest, 0L, 3L), false, "head 3 has no row and is beyond the committed head")
  }

  test("covers: injectHeadGap desync — straddling false, actual singleton true, beyond committed false") {
    val f = new M2TestForest()
    f.injectHeadGap(5L) // head 5 with NO journal row (deliberate head/seq desync)
    // An authorized real claim: its seq (1) and its commit head (6) now DIFFER — covers must
    // resolve the actual commit head through the commitHeads map, never assume seq == head.
    f.submit(Command(Forest, Ana, CommandId("cmd-cv"), OakTarget, Intent.Claim(7L)))
    assertEquals(f.covers(Forest, 0L, 6L), false, "straddling the gap (heads 1..5 have no row) must NOT be covered")
    assertEquals(f.covers(Forest, 5L, 6L), true, "the singleton carrying the one real commit head must be covered")
    assertEquals(f.covers(Forest, 6L, 10L), false, "beyond the committed head must NOT be covered")
  }

  // ===================== PART 4b — M2TestForest routing-stamp mechanics (opt-in authoritative) =====================
  //
  // The stand-in forest is the differential's clock for the GLOBAL-invalidation axis. By DEFAULT
  // (authoritativeStamps=false) it reports NO stamp (UNKNOWN => a consumer can NEVER skip); with the
  // opt-in it reports the transactional (viewEpoch, claimWrites) snapshot captured UNDER THE SAME
  // store lock as the mutation it describes.

  private def stampOf(f: M2TestForest): (Long, Long) =
    f.routingSample(Forest)._3 match
      case Some(s) => (s.viewEpoch, s.claimWrites)
      case None    => (-1L, -1L)

  test("routingSample: DEFAULT (authoritativeStamps=false) is UNKNOWN — no stamp is ever fabricated") {
    val f = new M2TestForest()
    val (head, coverage, stamp) = f.routingSample(Forest)
    assertEquals(head, 0L, "empty forest head")
    assertEquals(coverage, 0L, "empty journal coverage")
    assertEquals(stamp, None, "the default stand-in must NOT fabricate an authoritative stamp")
  }

  test("routingSample: the authoritative stand-in reports (viewEpoch, claimWrites) under the store lock") {
    val f = new M2TestForest(authoritativeStamps = true)
    assertEquals(stampOf(f), (0L, 0L), "a fresh forest starts at epoch 0 / writes 0")
  }

  test("routing stamps: GRANT / REVOKE / PRUNE are GLOBAL invalidations — each bumps viewEpoch only") {
    val f = new M2TestForest(authoritativeStamps = true)
    val (e0, w0) = stampOf(f)
    f.grantWorkspace(Ben, WorkspaceId("maple"), Set(StoreGrant.Read))
    val (e1, w1) = stampOf(f)
    assertEquals(e1, e0 + 1L, "grant bumps viewEpoch"); assertEquals(w1, w0, "grant leaves claimWrites")
    f.revokeRead(Ana, WorkspaceId("oak"))
    val (e2, w2) = stampOf(f)
    assertEquals(e2, e1 + 1L, "revoke bumps viewEpoch"); assertEquals(w2, w1, "revoke leaves claimWrites")
    f.pruneJournalUpTo(0L)
    val (e3, w3) = stampOf(f)
    assertEquals(e3, e2 + 1L, "prune bumps viewEpoch"); assertEquals(w3, w2, "prune leaves claimWrites")
  }

  test("routing stamps: a journalled CLAIM bumps claimWrites (viewEpoch untouched)") {
    val f = new M2TestForest(authoritativeStamps = true)
    val (e0, w0) = stampOf(f)
    f.submit(Command(Forest, Ana, CommandId("cmd-stamp-c1"), OakTarget, Intent.Claim(7L)))
    val (e1, w1) = stampOf(f)
    assertEquals(w1, w0 + 1L, "a successful claim is a claim write"); assertEquals(e1, e0, "claim leaves viewEpoch")
  }

  test("routing stamps: an UNJOURNALLED claim mutation STILL bumps claimWrites (the journal cannot see it)") {
    val f = new M2TestForest(authoritativeStamps = true)
    val (e0, w0) = stampOf(f)
    f.mutateClaimWithoutJournal(OakOther, Some(Ana), 3L)
    val (e1, w1) = stampOf(f)
    assertEquals(w1, w0 + 1L, "an unjournaled claim write is counted by the stamp ...")
    assertEquals(e1, e0, "... but is NOT a journal row => the stamp delta would EXCEED the journal's claim count")
  }

  test("routing stamps: a TOPOLOGY change (branch severity) bumps viewEpoch") {
    val f = new M2TestForest(authoritativeStamps = true)
    val (e0, w0) = stampOf(f)
    f.updateSeverity(NodeId("n-oak-a-1"), 7L)
    val (e1, w1) = stampOf(f)
    assertEquals(e1, e0 + 1L, "a topology change is a global invalidation"); assertEquals(w1, w0, "severity leaves claimWrites")
  }

  // ===================== PART 5 — real running-server differential parity (the gate; run at build) =====================

  /** ONE authorized window capture: the folded REAL projection (Live after Ready), the
    * arrival-ordered frames, the patches, and the Ready watermark. captureWindow FAILS CLOSED
    * (abort) on Reset / AnchorLost / wrong slot / any unexpected frame — no anomaly value to carry. */
  private final case class Capture(
      projection: M2Projection.State,
      frames: List[M2ServerFrame],
      patches: List[M2ServerFrame.Patch],
      readyWatermark: Option[Counter],
  ):
    /** The projected records in server DFS order (placed by `slot`, NEVER re-sorted). */
    def rows: List[M2NodeRecord] = projection.rows

    /** The (subId, generation) window slot this capture belongs to. */
    def windowSlot: (String, Counter) =
      projection.window.getOrElse(abort("capture has no active window slot"))

  // NB: deliberately NOT named `fail` — munit.Assertions already defines `fail`, and a private
  // same-signature method cannot override a public inherited one.
  private def abort(msg: String): Nothing = throw new AssertionError(msg)

  /** SHARED fixture (both live parity cases): 100 UNIQUE consented conversations (targetConv
    * template: Failed / oak / Unowned / rev 0 — Growing conversations BLOCK claims, so OakOther
    * is NOT reused), each carrying its own brand-new root at birth ABOVE every seed root. The
    * fillers push the seed's n-oak-a past DFS row 68, so an anchored range and a TOP range are
    * disjoint INCLUDING overscan. Returns the conversation ids in filler order. */
  private def seedFillerForest(f: M2TestForest): List[ConversationId] =
    val fillConvs = (0 until 100).toList.map(i => ConversationId(s"conv-fill-$i"))
    f.seedTestConversations(fillConvs)
    f.addNodesBatch(fillConvs.zipWithIndex.map { case (conv, i) =>
      TreeNode(
        id = NodeId(s"n-fill-$i"),
        forestId = Forest,
        workspaceId = WorkspaceId("oak"),
        conversationId = conv,
        kind = NodeKind.Root, parentId = None,
        status = ConversationStatus.Failed, archived = false, hidden = false,
        birth = 100000L + i.toLong, severity = 0L,
      )
    })
    fillConvs

  /** The (subId, generation) a window frame belongs to — for the wrong-slot fail-closed check. */
  private def frameSlot(f: M2ServerFrame): Option[(String, Counter)] = f match
    case o: M2ServerFrame.Opened     => Some((o.subId, o.generation))
    case c: M2ServerFrame.Chunk      => Some((c.subId, c.generation))
    case r: M2ServerFrame.Ready      => Some((r.subId, r.generation))
    case p: M2ServerFrame.Patch      => Some((p.subId, p.generation))
    case a: M2ServerFrame.AnchorLost => Some((a.subId, a.generation))
    case rs: M2ServerFrame.Reset     => Some((rs.subId, rs.generation))
    case _                           => None

  /** Drain the projection's strict-FIFO window ACKs ONE BY ONE (never a summed cross-frame total —
    * the server's exact-byte credit ledger releases credit per consumed frame). */
  private def ackWindow(client: M2WsClient, subId: String, gen: Counter, p0: M2Projection.State): M2Projection.State =
    var p = p0
    var more = true
    while more do
      val (next, ack) = M2Projection.takeWindowAck(p)
      p = next
      ack.foreach { case (through, bytes) => client.sendM2(M2ClientFrame.Applied(subId, gen, through, bytes)) }
      more = ack.isDefined
    p

  /**
   * Watch + fold ONE authorized window through the REAL M2Projection. `beginWindow` is applied
   * FIRST — a bare `State()` is Idle with `window = None`, so `apply` would SILENTLY DROP every
   * frame — then each inbound frame is applied in RECEIVE order with its ACTUAL byte count and
   * ACKed ONE BY ONE via `takeWindowAck`. NO predicate filter (`awaitM2WithBytes(_ => true, ..)`):
   * ANY unexpected frame, Reset, AnchorLost or wrong (subId, generation) FAILS CLOSED via abort.
   *
   * `Ready` IS applied WITH its bytes — `onReady` is what ACTIVATES `Phase.Live`, resets the
   * baseline projection counter to ZERO and installs the watermark (a pre-ready queued chain is
   * replayed there, each patch credited its own bytes) — and the pending per-frame ACKs are then
   * drained. The activation is ASSERTED: Live phase, ZERO projection, Ready watermark, no
   * resnapshotNeeded, nonempty rows. Timeout is NEVER success: a capture that never reaches Ready
   * within `boundMs` aborts.
   */
  private def captureWindow(
      client: M2WsClient,
      subId: String,
      generation: String,
      anchor: Option[String],
      before: Int,
      after: Int,
      stage: ZoomStage = ZoomStage.Full,
      boundMs: Long = 8000L,
  ): Capture =
    client.sendM2(watchFrame(subId = subId, generation = generation, anchor = anchor,
      before = before, after = after, depth = 8, stage = stage))
    val gen = Counter.of(generation).get
    val zero = Counter.of("0").get
    var proj = M2Projection.beginWindow(M2Projection.State(), subId, gen)
    var frames = List.empty[M2ServerFrame]
    var patches = List.empty[M2ServerFrame.Patch]
    var readyW: Option[Counter] = None
    var done = false
    val deadline = System.currentTimeMillis() + boundMs
    while !done && System.currentTimeMillis() < deadline do
      val remaining = math.max(1L, deadline - System.currentTimeMillis())
      client.awaitM2WithBytes(_ => true, FiniteDuration(remaining, MILLISECONDS)) match
        case Some((frame, bytes)) =>
          frameSlot(frame) match
            case Some((s, g)) if s != subId || g != gen =>
              abort(s"frame for the wrong window slot $s/$g (expected $subId/$generation)")
            case _ =>
              frame match
                case o: M2ServerFrame.Opened =>
                  frames = frames :+ o
                  proj = ackWindow(client, subId, gen, M2Projection.apply(proj, o, bytes))
                case c: M2ServerFrame.Chunk =>
                  frames = frames :+ c
                  proj = ackWindow(client, subId, gen, M2Projection.apply(proj, c, bytes))
                case p: M2ServerFrame.Patch =>
                  assertPatchChain(proj, p)
                  frames = frames :+ p
                  patches = patches :+ p
                  proj = ackWindow(client, subId, gen, M2Projection.apply(proj, p, bytes))
                case r: M2ServerFrame.Ready =>
                  frames = frames :+ r
                  readyW = Some(r.watermark)
                  // READY ACTIVATES Phase.Live — apply it WITH its bytes, then drain the pending
                  // per-frame ACKs (any pre-ready queued chain is replayed at ready, each patch
                  // credited its own exact bytes).
                  proj = ackWindow(client, subId, gen, M2Projection.apply(proj, r, bytes))
                  if proj.phase != M2Projection.Phase.Live then
                    abort(s"Ready did not activate Phase.Live (phase=${proj.phase})")
                  if !proj.projection.exists(c => Counter.compare(c, zero) == 0) then
                    abort("baseline projection must be ZERO after Ready")
                  if !proj.watermark.exists(w => Counter.compare(w, r.watermark) == 0) then
                    abort("projection watermark must equal the Ready watermark")
                  if proj.resnapshotNeeded.isDefined then
                    abort(s"Ready demanded a resnapshot: ${proj.resnapshotNeeded}")
                  if proj.rows.isEmpty then abort("a captured Live window must be nonempty")
                  done = true
                case _: M2ServerFrame.Reset =>
                  abort("Reset on the covered baseline path")
                case _: M2ServerFrame.AnchorLost =>
                  abort("AnchorLost on the covered baseline path")
                case other =>
                  abort(s"unexpected frame on the window path: $other")
        case None => () // bound elapsed — the loop re-checks the deadline; NEVER success
    if !done then abort(s"window $subId/$generation never reached Ready within ${boundMs}ms")
    Capture(proj, frames, patches, readyW)

  /** STRICT live-patch chain validation, for EVERY actor and EVERY patch: `base` == the RUNNING
    * projection counter, `next` == base + 1, and `through` >= the projection watermark (installed
    * by Ready). Any violation aborts — a patch is never applied on a broken chain. */
  private def assertPatchChain(proj: M2Projection.State, p: M2ServerFrame.Patch): Unit =
    val cur = proj.projection.getOrElse(abort("patch arrived without a defined projection counter"))
    if Counter.compare(p.base, cur) != 0 then
      abort("patch base != running projection counter (strict +1 chain violated)")
    if Counter.compare(p.next, Counter.next(p.base)) != 0 then
      abort("patch next != base + 1 (strict +1 chain violated)")
    val w = proj.watermark.getOrElse(abort("patch arrived without a watermark"))
    if Counter.compare(p.through, w) < 0 then
      abort("patch through < projection watermark (journal gap on the covered path)")

  /**
   * Continue a capture's projection with the LIVE frames, bounded until a PREDICATE on the running
   * projection + collected frames holds — NEVER timeout-as-success: if the predicate never holds
   * within `boundMs`, abort. Every frame is applied with its ACTUAL byte count and ACKed ONE BY
   * ONE; every Patch passes the strict chain validation; Reset / AnchorLost / wrong-slot / any
   * non-Patch live frame aborts; a resnapshot demand aborts (there is no resync on this path).
   */
  private def drainUntil(
      client: M2WsClient,
      base: Capture,
      boundMs: Long,
      satisfied: (M2Projection.State, List[M2ServerFrame]) => Boolean,
      maxFrames: Int = 64,
  ): Capture =
    val (subId, gen) = base.windowSlot
    var proj = base.projection
    var liveFrames = List.empty[M2ServerFrame]
    var count = 0
    val deadline = System.currentTimeMillis() + boundMs
    var ok = satisfied(proj, liveFrames)
    while !ok && count < maxFrames && System.currentTimeMillis() < deadline do
      val remaining = math.max(1L, deadline - System.currentTimeMillis())
      client.awaitM2WithBytes(_ => true, FiniteDuration(remaining, MILLISECONDS)) match
        case Some((frame, bytes)) =>
          frame match
            case _: M2ServerFrame.Reset      => abort("live drain must never observe a Reset")
            case _: M2ServerFrame.AnchorLost => abort("live drain must never observe an AnchorLost on the covered path")
            case f =>
              frameSlot(f) match
                case Some((s, g)) if s != subId || g != gen =>
                  abort(s"live frame for the wrong window slot $s/$g (expected $subId/$gen)")
                case _ =>
                  f match
                    case p: M2ServerFrame.Patch => assertPatchChain(proj, p)
                    case other => abort(s"unexpected non-patch live frame: $other")
                  liveFrames = liveFrames :+ f
                  proj = ackWindow(client, subId, gen, M2Projection.apply(proj, f, bytes))
                  count += 1
                  if proj.resnapshotNeeded.isDefined then
                    abort(s"live drain demanded a resnapshot: ${proj.resnapshotNeeded}")
                  ok = satisfied(proj, liveFrames)
        case None => () // bound elapsed — the loop re-checks the predicate; NEVER success
    if !ok then abort(s"live drain predicate never satisfied within ${boundMs}ms")
    Capture(proj, base.frames ++ liveFrames,
      base.patches ++ liveFrames.collect { case p: M2ServerFrame.Patch => p }, base.readyWatermark)

  /** The exact routing-metric key set (C's contract) — parsed STRICTLY: a missing or non-numeric
    * key is a FAILURE, never a defaulted zero (no vacuous zero metrics). */
  private val routingMetricKeys: List[String] = List(
    "routingDecisions", "routingSkips", "routingRefreshes", "windowReadsAvoided",
    "journalProofQueries", "windowReads", "forcedRefreshes", "readWaitCount", "readWaitNanos",
    "windowReadNanos",
  )

  /** STRICT metric value: ujson `.num` is a DOUBLE (ujson 4.3.2 — `Num` wraps a Double, and a
    * missing key or non-`Num` value throws fail-closed). Reject non-finite, negative,
    * above-2^53-1 and non-integral values BEFORE converting; then `.toLong`. Never a defaulted
    * zero, never a blind truncation. */
  private def strictMetric(json: ujson.Value, k: String): Long =
    val n = json(k).num // Double; throws (fail-closed) if the key is missing or not a ujson.Num
    if !java.lang.Double.isFinite(n) then abort(s"metric $k is not finite: $n")
    if n < 0.0 then abort(s"metric $k is negative: $n")
    if n > 9007199254740991.0 then abort(s"metric $k exceeds the safe integral range: $n")
    if n != math.floor(n) then abort(s"metric $k is not integral: $n")
    n.toLong

  /** ONE consistent STRICT snapshot of /dark-forest/m2-routing-metrics: the key set must be
    * EXACTLY the contract keys, every value strictly validated, and BOTH accounting invariants
    * checked (they hold by construction — C derives decisions = skips + refreshes and
    * avoided = skips from the SAME snapshot reads). */
  private def routingMetrics(server: StartedM2Server): Map[String, Long] =
    val (status, body) = httpGet(server, "/dark-forest/m2-routing-metrics")
    assertEquals(status, 200, "routing metrics endpoint must respond 200")
    val json = ujson.read(body)
    assertEquals(json.obj.keySet.toSet, routingMetricKeys.toSet,
      "routing metrics key set must be EXACTLY the contract keys")
    val m = routingMetricKeys.map(k => k -> strictMetric(json, k)).toMap
    assertEquals(m("routingDecisions"), m("routingSkips") + m("routingRefreshes"),
      "routingDecisions == routingSkips + routingRefreshes")
    assertEquals(m("windowReadsAvoided"), m("routingSkips"),
      "windowReadsAvoided == routingSkips")
    m

  /** ONE strictly-validated metric from any metrics endpoint (e.g. /dark-forest/m2-metrics). */
  private def endpointMetric(server: StartedM2Server, path: String, key: String): Long =
    val (status, body) = httpGet(server, path)
    assertEquals(status, 200, s"$path must respond 200")
    strictMetric(ujson.read(body), key)

  private def deltas(before: Map[String, Long], after: Map[String, Long]): Map[String, Long] =
    after.map { case (k, v) => k -> (v - before(k)) }

  /** Bounded routing-metric barrier: poll until the predicate on the DELTAS holds — the predicate
    * decides success, the deadline only bounds the wait; expiry aborts (never a false pass). */
  private def awaitRoutingDelta(
      server: StartedM2Server,
      before: Map[String, Long],
      boundMs: Long,
      satisfied: Map[String, Long] => Boolean,
  ): Map[String, Long] =
    val deadline = System.currentTimeMillis() + boundMs
    var after = routingMetrics(server)
    while !satisfied(deltas(before, after)) && System.currentTimeMillis() < deadline do
      Thread.sleep(50L) // poll interval ONLY — the predicate decides success
      after = routingMetrics(server)
    val d = deltas(before, after)
    assert(satisfied(d), s"routing delta barrier never satisfied: before=$before after=$after deltas=$d")
    d

  test("differential: live patches are strict +1 from zero, through >= ready and nondecreasing, NO reset") {
    // STAMPED forest: the unstamped default can NEVER skip — every live decision must be
    // observable only with authoritative stamps.
    val f = new M2TestForest(authoritativeStamps = true)
    withM2Server(forest = f) { server =>
      val ana = M2WsClient.connected(server, "ana")
      try
        ana.sendM1(helloM2("m2:diff-1"))
        assert(ana.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false }).isDefined,
          "Supported must arrive")
        val base = captureWindow(ana, "w-1", "1", None, 0, 6)
        val ready = base.readyWatermark.getOrElse(abort("baseline must reach Ready"))
        assert(base.projection.phase == M2Projection.Phase.Live, "Ready must activate Phase.Live")
        assert(base.rows.nonEmpty, "a nonempty window must yield a nonempty projected baseline")
        // An independent in-view change: ana claims the oak target conversation — the ACTUAL
        // Reply is asserted, not just "a journal change happened".
        val cov1 = f.journalCoverage(Forest) // await baseline: ACTUAL coverage captured BEFORE the mutation
        assertEquals(f.submit(Command(Forest, Ana, CommandId("cmd-d1"), OakTarget, Intent.Claim(7L))).reply,
          Reply.Claimed(8L), "the controlled claim must actually succeed at rev 8")
        assert(f.awaitJournalChange(Forest, cov1, 5000L), "journal must advance past the baseline")
        // Bounded until-predicate drain (at least one live patch); the STRICT chain is validated
        // for EVERY patch inside drainUntil (base == running projection, next == base+1,
        // through >= watermark). `through` is bounded BELOW by the Ready watermark.
        val live = drainUntil(ana, base, 8000L,
          (_, fs) => fs.exists { case _: M2ServerFrame.Patch => true; case _ => false })
        assert(live.patches.nonEmpty, "an in-view claim must produce at least one live patch")
        var expectedBase = Counter.of("0").get
        var prevThrough = ready
        for p <- live.patches do
          assertEquals(p.base, expectedBase, "projection base must be strictly sequential from 0")
          assertEquals(p.next, Counter.next(expectedBase), "next must be base + 1")
          assert(Counter.compare(p.through, prevThrough) >= 0,
            "through must be nondecreasing and >= the Ready watermark")
          expectedBase = p.next
          prevThrough = p.through
        assert(live.projection.projection.isDefined, "the projection counter must be defined after a patch")
      finally ana.close()
    }
  }

  test("differential: replay of window+patches EQUALS a fresh authorized window (projected rows, in order)") {
    val f = new M2TestForest(authoritativeStamps = true)
    withM2Server(forest = f) { server =>
      val ana = M2WsClient.connected(server, "ana")
      try
        ana.sendM1(helloM2("m2:diff-2"))
        assert(ana.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false }).isDefined,
          "Supported must arrive")
        val base = captureWindow(ana, "w-2", "1", None, 0, 8)
        assert(base.rows.nonEmpty, "baseline must be nonempty")
        val cov2 = f.journalCoverage(Forest) // await baseline: ACTUAL coverage captured BEFORE the mutation
        assertEquals(f.submit(Command(Forest, Ana, CommandId("cmd-d2"), OakTarget, Intent.Claim(7L))).reply,
          Reply.Claimed(8L), "the controlled claim must actually succeed at rev 8")
        assert(f.awaitJournalChange(Forest, cov2, 5000L), "journal must advance past the baseline")
        // Continue the BASELINE projection with the live delta — bounded until the SPECIFIC
        // ana-owned rev-8 badge is observable; strict chain + exact-byte per-frame ACKs inside
        // drainUntil. Compare PROJECTED ROWS on BOTH sides — never a raw node concatenation.
        val eight = Counter.of("8").get
        val live = drainUntil(ana, base, 8000L, (p, _) =>
          p.rows.exists(r => r.conversation.contains(OakTarget.value) &&
            r.claim.exists(b => b.owner.contains(Ana.value) && Counter.compare(b.claimRev, eight) == 0)))
        // Ground truth: a FRESH authorized window for the SAME actor/request.
        val fresh = captureWindow(ana, "w-2f", "2", None, 0, 8)
        assert(fresh.rows.nonEmpty, "fresh window must be nonempty")
        assertEquals(live.rows, fresh.rows,
          "replay (baseline window + live patches) must equal the fresh authorized window EXACTLY, in order")
      finally ana.close()
    }
  }

  test("differential: STAMPED disjoint actors — controlled claim + routing barrier + genuine concurrent race + full-row parity") {
    // STAMPED forest: the unstamped default can NEVER skip, so every skip/refresh decision below
    // is observable only with authoritative stamps.
    val f = new M2TestForest(authoritativeStamps = true)
    val fillConvs = seedFillerForest(f)
    // A 60s projection tick: every patch below must arrive EVENT-DRIVEN, never by tick timing.
    withM2Server(m2TestConfig(projectionTickMs = 60000L), forest = f) { server =>
      val ana = M2WsClient.connected(server, "ana")
      val ben = M2WsClient.connected(server, "ben")
      try
        ana.sendM1(helloM2("m2:race-a"))
        assert(ana.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false }).isDefined,
          "Supported must arrive")
        ben.sendM1(helloM2("m2:race-b"))
        assert(ben.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false }).isDefined,
          "Supported must arrive")
        // Ana anchored at the seed's oak target; ben TOP (anchor None — C allows a TOP no-hint skip).
        val anaCap = captureWindow(ana, "w-ra", "1", Some("n-oak-a"), 2, 2)
        val benCap = captureWindow(ben, "w-rb", "1", None, 0, 8)
        assert(anaCap.rows.nonEmpty && benCap.rows.nonEmpty, "both windows must be nonempty")
        val anaIds = anaCap.rows.map(_.id).toSet
        val benIds = benCap.rows.map(_.id).toSet
        assert(anaIds.intersect(benIds).isEmpty,
          s"retained ranges must be DISJOINT including overscan; overlap at: ${anaIds.intersect(benIds)}")
        assert(anaCap.rows.exists(_.conversation.contains(OakTarget.value)), "ana retains conv-oak-target")
        assert(!benCap.rows.exists(_.conversation.contains(OakTarget.value)), "ben's TOP range excludes conv-oak-target")
        // PRE-RACE baseline facts: ben retains n-fill-99 unowned at rev 0; ana does NOT retain it;
        // ana's n-oak-a shows the seed's rev-7 unowned pre-state (the claim badge carries rev even
        // when unowned — M2SessionState maps roots to ClaimBadge(owner, claimRev)).
        val zero = Counter.of("0").get
        val seven = Counter.of("7").get
        assert(benCap.rows.exists(r => r.id == "n-fill-99" && r.claim.exists(b =>
          b.owner.isEmpty && Counter.compare(b.claimRev, zero) == 0)),
          "ben's TOP window must retain n-fill-99 unowned at rev 0")
        assert(!anaCap.rows.exists(_.id == "n-fill-99"), "ana must NOT retain n-fill-99")
        assert(anaCap.rows.exists(r => r.id == "n-oak-a" && r.claim.exists(b =>
          b.owner.isEmpty && Counter.compare(b.claimRev, seven) == 0)),
          "ana's n-oak-a must show the rev-7 unowned pre-state")
        // Baselines measured BEFORE any fresh read (fresh captures would pollute windowReads).
        val m0 = routingMetrics(server)
        // NOT zero: addNodesBatch journalled one topology row. The await baseline is the ACTUAL
        // journal coverage captured BEFORE the mutation (coverage is the honest seq the await
        // compares against; head0 is retained for the head assertions below).
        val head0 = f.head(Forest)
        val cov0 = f.journalCoverage(Forest)
        // ---- controlled claim: ana claims conv-oak-target 7 -> 8; the ACTUAL Reply is asserted ----
        assertEquals(f.submit(Command(Forest, Ana, CommandId("cmd-rc-1"), OakTarget, Intent.Claim(7L))).reply,
          Reply.Claimed(8L), "the controlled claim must actually succeed at rev 8")
        assert(f.awaitJournalChange(Forest, cov0, 5000L), "journal must advance past the baseline")
        // Ana's live patch: bounded until the SPECIFIC ana-owned rev-8 claim patch is observed;
        // the strict chain is validated for every patch inside drainUntil.
        val eight = Counter.of("8").get
        val anaAfterClaim = drainUntil(ana, anaCap, 8000L, (_, fs) => fs.exists {
          case p: M2ServerFrame.Patch => p.operations.exists {
            case M2PatchOp.Claim(nid, ClaimOwner.Owned(by), rev) =>
              nid == "n-oak-a" && by == Ana.value && Counter.compare(rev, eight) == 0
            case _ => false
          }
          case _ => false
        })
        // Routing barrier — TWO decisions for one in-view claim: ana REFRESHES (retained-root
        // conversation), ben SKIPS (offscreen, well-formed, stamps agree): decisions == 2,
        // skips >= 1, avoided == skips, refreshes >= 1, proof queries >= 1, and the PHYSICAL
        // windowReads delta is EXACTLY 1 (the refresh) for those two decisions. NO forced refresh.
        awaitRoutingDelta(server, m0, 10000L, d =>
          d("routingDecisions") == 2L &&
            d("routingSkips") >= 1L &&
            d("routingRefreshes") >= 1L &&
            d("routingDecisions") == d("routingSkips") + d("routingRefreshes") &&
            d("windowReadsAvoided") == d("routingSkips") &&
            d("journalProofQueries") >= 1L &&
            d("windowReads") == 1L &&
            d("forcedRefreshes") == 0L)
        // ---- GENUINE concurrent race: ana releases the target; ben claims a DISTINCT TOP root ----
        // The real ackMismatch counter must NOT move across the race (strict-FIFO exact-byte ACKs).
        val ackBefore = endpointMetric(server, "/dark-forest/m2-metrics", "ackMismatch")
        val benTopConv = fillConvs.last // n-fill-99: highest birth => TOP DFS row 0
        val headAfterClaim = f.head(Forest)
        assertEquals(headAfterClaim, head0 + 1L, "the controlled claim must advance the head by exactly 1")
        val readyA = new CountDownLatch(1)
        val readyB = new CountDownLatch(1)
        val go = new CountDownLatch(1)
        def racerTask(cmd: Command, ready: CountDownLatch): Callable[Reply] = () =>
          ready.countDown()
          if !go.await(10L, TimeUnit.SECONDS) then throw new AssertionError("race release latch timed out")
          f.submit(cmd).reply
        val pool = Executors.newFixedThreadPool(2)
        try
          val fa = pool.submit(racerTask(Command(Forest, Ana, CommandId("cmd-rc-rel"), OakTarget, Intent.Release(8L)), readyA))
          val fb = pool.submit(racerTask(Command(Forest, Ben, CommandId("cmd-rc-claim"), benTopConv, Intent.Claim(0L)), readyB))
          assert(readyA.await(10L, TimeUnit.SECONDS), "ana racer must be ready")
          assert(readyB.await(10L, TimeUnit.SECONDS), "ben racer must be ready")
          go.countDown() // release BOTH racers together (every wait has a checked timeout)
          val replyA = try fa.get(15L, TimeUnit.SECONDS) catch case e: Throwable => abort(s"ana racer threw: $e")
          val replyB = try fb.get(15L, TimeUnit.SECONDS) catch case e: Throwable => abort(s"ben racer threw: $e")
          assertEquals(replyA, Reply.Released(9L), "ana's release must land at rev 9")
          assertEquals(replyB, Reply.Claimed(1L), "ben's claim of a distinct TOP root must land at rev 1")
        finally
          pool.shutdownNow()
          assert(pool.awaitTermination(10L, TimeUnit.SECONDS), "racer pool must terminate")
        // EXACT head delta +2 for the race (two independent conversations, both committed).
        assertEquals(f.head(Forest), headAfterClaim + 2L, "the race must advance the head by EXACTLY 2")
        // ---- ORDERED convergence: bounded until each projection contains the expected target
        // owner/revision; strict continuity from the prior counters inside drainUntil; no reset,
        // no resync, no unexpected frames. Ben's clean continuity ALSO proves his view was
        // undisturbed by ana's in-view claim (his range excludes it). ----
        val nine = Counter.of("9").get
        val one = Counter.of("1").get
        val anaFinal = drainUntil(ana, anaAfterClaim, 8000L, (p, _) =>
          p.rows.find(_.conversation.contains(OakTarget.value)).exists(_.claim.exists(b =>
            b.owner.isEmpty && Counter.compare(b.claimRev, nine) == 0)))
        val benFinal = drainUntil(ben, benCap, 8000L, (p, _) =>
          p.rows.exists(r => r.conversation.contains(benTopConv.value) && r.claim.exists(b =>
            b.owner.contains(Ben.value) && Counter.compare(b.claimRev, one) == 0)))
        assert(anaFinal.projection.phase == M2Projection.Phase.Live && anaFinal.projection.resnapshotNeeded.isEmpty,
          "ana must stay Live with no resnapshot demand")
        assert(benFinal.projection.phase == M2Projection.Phase.Live && benFinal.projection.resnapshotNeeded.isEmpty,
          "ben must stay Live with no resnapshot demand")
        val ackAfter = endpointMetric(server, "/dark-forest/m2-metrics", "ackMismatch")
        assertEquals(ackAfter - ackBefore, 0L, "no ACK mismatch may occur across the race")
        // ---- COMPLETE ordered LIVE rows vs the fresh SAME request for BOTH actors: slots and
        // EXACT claims included — full-record list equality, never sorted/filtered/tuple subsets. ----
        val anaFresh = captureWindow(ana, "w-rf-a", "2", Some("n-oak-a"), 2, 2)
        val benFresh = captureWindow(ben, "w-rf-b", "2", None, 0, 8)
        assertEquals(anaFinal.rows, anaFresh.rows,
          "ana: complete ordered live rows (slots, exact claims) must equal the fresh same request")
        assertEquals(benFinal.rows, benFresh.rows,
          "ben: complete ordered live rows (slots, exact claims) must equal the fresh same request")
      finally { ana.close(); ben.close() }
    }
  }

  test("differential: a STRUCTURAL severity REORDER on a retained branch forces refresh — never a skip") {
    val f = new M2TestForest(authoritativeStamps = true)
    withM2Server(m2TestConfig(projectionTickMs = 60000L), forest = f) { server =>
      val ana = M2WsClient.connected(server, "ana")
      try
        ana.sendM1(helloM2("m2:struct"))
        assert(ana.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false }).isDefined,
          "Supported must arrive")
        val cap = captureWindow(ana, "w-s", "1", Some("n-oak-a"), 2, 2)
        // OLD positions: n-oak-a-2 (seed severity 9) precedes n-oak-a-1 (severity 5) — child
        // order is severity DESC (ReadPolicy).
        val baseRows = cap.rows.map(_.id)
        assert(baseRows.contains("n-oak-a-2") && baseRows.contains("n-oak-a-1"),
          "both sibling IDs must be present in the baseline before any position comparison")
        assert(baseRows.indexOf("n-oak-a-2") < baseRows.indexOf("n-oak-a-1"),
          "baseline: n-oak-a-2 (severity 9) must precede n-oak-a-1 (severity 5)")
        val m0 = routingMetrics(server)
        val cov0 = f.journalCoverage(Forest) // await baseline: ACTUAL coverage captured BEFORE the mutation
        // A REAL reorder: severity 9 -> 1 drops n-oak-a-2 BELOW n-oak-a-1 (5). Structural op +
        // GLOBAL viewEpoch bump — the journal proof alone can never authorise a skip.
        f.updateSeverity(NodeId("n-oak-a-2"), 1L)
        assert(f.awaitJournalChange(Forest, cov0, 5000L), "the severity change must journal")
        // BOTH sibling IDs must be present BEFORE any relative order is compared — a missing id
        // (-1 from indexOf) must never masquerade as a reorder.
        def reorderObserved(ids: List[String]): Boolean =
          ids.contains("n-oak-a-2") && ids.contains("n-oak-a-1") &&
            ids.indexOf("n-oak-a-2") > ids.indexOf("n-oak-a-1")
        val finalCap = drainUntil(ana, cap, 8000L, (p, _) => reorderObserved(p.rows.map(_.id)))
        // NEW positions: the reorder is real (n-oak-a-2 now follows n-oak-a-1).
        val newRows = finalCap.rows.map(_.id)
        assert(newRows.contains("n-oak-a-2") && newRows.contains("n-oak-a-1"),
          "both sibling IDs must be present after the reorder before any position comparison")
        assert(newRows.indexOf("n-oak-a-2") > newRows.indexOf("n-oak-a-1"),
          "after 9->1: n-oak-a-2 must follow n-oak-a-1 (severity DESC reorder)")
        assert(newRows != baseRows, "the reorder must change the row order")
        // COMPLETE ordered fresh parity.
        val fresh = captureWindow(ana, "w-sf", "2", Some("n-oak-a"), 2, 2)
        assertEquals(finalCap.rows, fresh.rows,
          "reordered live rows must equal the fresh same request exactly")
        awaitRoutingDelta(server, m0, 10000L,
          d => d("routingSkips") == 0L && d("routingRefreshes") >= 1L && d("forcedRefreshes") == 0L)
      finally ana.close()
    }
  }

  test("differential: an UNJOURNALLED RETAINED-root claim write breaks stamp agreement => refresh delivers it, never skip") {
    val f = new M2TestForest(authoritativeStamps = true)
    val fillConvs = seedFillerForest(f)
    withM2Server(m2TestConfig(projectionTickMs = 60000L), forest = f) { server =>
      val ben = M2WsClient.connected(server, "ben")
      try
        ben.sendM1(helloM2("m2:unj-b"))
        assert(ben.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false }).isDefined,
          "Supported must arrive")
        val benCap = captureWindow(ben, "w-uj", "1", None, 0, 8)
        // ACTUAL inclusion/exclusion: ben's TOP retains the newest filler (n-fill-99, unowned at
        // rev 0) and EXCLUDES ana's deep target conversation — so the journaled claim below is
        // offscreen for ben and would otherwise be skip-eligible.
        val zero = Counter.of("0").get
        assert(benCap.rows.exists(r => r.id == "n-fill-99" && r.claim.exists(b =>
          b.owner.isEmpty && Counter.compare(b.claimRev, zero) == 0)),
          "ben's TOP window must retain n-fill-99 unowned at rev 0")
        assert(!benCap.rows.exists(_.conversation.contains(OakTarget.value)),
          "ben's TOP window must EXCLUDE conv-oak-target")
        val m0 = routingMetrics(server)
        val (head0, cov0, stamp0) = f.routingSample(Forest) // head + ACTUAL coverage + stamp, atomically
        val topConv = fillConvs.last // n-fill-99's conversation: ben-retained, the UNJOURNALLED target
        // ATOMIC (ONE lock hold — the watcher can NEVER sample between the two writes): an
        // UNJOURNALLED mutation on ben's RETAINED n-fill-99 (valid +1 rev, owner set) AND ana's
        // REAL journalled claim on the EXCLUDED OakTarget (7 -> 8).
        val outcome = f.atomicUnjournaledClaimPlusJournalled(
          topConv, Some(Ben), 1L,
          Command(Forest, Ana, CommandId("cmd-unj"), OakTarget, Intent.Claim(7L)))
        assertEquals(outcome.reply, Reply.Claimed(8L), "the journaled claim must actually succeed at rev 8")
        // Stamp delta EXACTLY 2 claimWrites (unjournaled + journaled), viewEpoch UNTOUCHED,
        // head +1 ONLY (the unjournaled write never journals).
        val (head1, _, stamp1) = f.routingSample(Forest)
        val s0 = stamp0.getOrElse(abort("stamped forest must report a stamp"))
        val s1 = stamp1.getOrElse(abort("stamped forest must report a stamp"))
        assertEquals(s1.claimWrites - s0.claimWrites, 2L, "claimWrites delta must be EXACTLY 2")
        assertEquals(s1.viewEpoch, s0.viewEpoch, "viewEpoch must be untouched by claim writes")
        assertEquals(head1, head0 + 1L, "only the journaled claim advances the head")
        assert(f.awaitJournalChange(Forest, cov0, 5000L), "journal must advance")
        // ben's stamp axis now MISMATCHES (claimWrites delta 2 vs the journal's well-formed count
        // 1) => refresh (NEVER skip) => the RETAINED unjournaled change must arrive as a real
        // patch and land in ben's live projection.
        val one = Counter.of("1").get
        val benFinal = drainUntil(ben, benCap, 8000L, (p, _) =>
          p.rows.exists(r => r.id == "n-fill-99" && r.claim.exists(b =>
            b.owner.contains(Ben.value) && Counter.compare(b.claimRev, one) == 0)))
        assert(benFinal.projection.phase == M2Projection.Phase.Live && benFinal.projection.resnapshotNeeded.isEmpty,
          "ben must stay Live with no resync")
        awaitRoutingDelta(server, m0, 10000L,
          d => d("routingSkips") == 0L && d("routingRefreshes") >= 1L && d("forcedRefreshes") == 0L)
        // COMPLETE ordered fresh parity.
        val benFresh = captureWindow(ben, "w-ujf", "2", None, 0, 8)
        assertEquals(benFinal.rows, benFresh.rows,
          "ben: live rows must equal the fresh same request exactly")
      finally ben.close()
    }
  }

  test("differential: a boundary DISPLACEMENT (newest root enters, previous last leaves) converges to fresh parity") {
    val f = new M2TestForest(authoritativeStamps = true)
    seedFillerForest(f)
    withM2Server(m2TestConfig(projectionTickMs = 60000L), forest = f) { server =>
      val ben = M2WsClient.connected(server, "ben")
      try
        ben.sendM1(helloM2("m2:disp-b"))
        assert(ben.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false }).isDefined,
          "Supported must arrive")
        val benCap = captureWindow(ben, "w-d", "1", None, 0, 8)
        assert(benCap.rows.nonEmpty, "ben's TOP window must be nonempty")
        val prevLast = benCap.rows.last.id // the deepest retained row BEFORE displacement
        // A unique NEWEST root on a newly added conversation: it must ENTER the TOP window and
        // push the previous last row OUT (the window retains a fixed bounded row budget).
        val boundaryConv = ConversationId("conv-fill-boundary")
        f.seedTestConversations(List(boundaryConv))
        val cov0 = f.journalCoverage(Forest) // await baseline: ACTUAL coverage captured BEFORE the insert
        f.addNode(TreeNode(
          id = NodeId("n-fill-boundary"),
          forestId = Forest,
          workspaceId = WorkspaceId("oak"),
          conversationId = boundaryConv,
          kind = NodeKind.Root, parentId = None,
          status = ConversationStatus.Failed, archived = false, hidden = false,
          birth = 200000L, severity = 0L))
        assert(f.awaitJournalChange(Forest, cov0, 5000L), "the insert must journal")
        val benFinal = drainUntil(ben, benCap, 8000L, (p, _) =>
          p.rows.exists(_.id == "n-fill-boundary"))
        assert(!benFinal.rows.exists(_.id == prevLast),
          s"the previous last row $prevLast must LEAVE the window")
        assert(benFinal.rows.exists(_.id == "n-fill-boundary"), "the newest root must ENTER")
        val benFresh = captureWindow(ben, "w-df", "2", None, 0, 8)
        assertEquals(benFinal.rows, benFresh.rows,
          "displaced live rows must equal the fresh same request exactly")
      finally ben.close()
    }
  }

  // ======================================================================================================================
  // PART 6 — M2-D-atomic-1451: the ATOMIC refresh-routing path (`ForestReadStore.routingUpdate`
  // => `RoutingUpdate`). ADDITIVE controls over the opt-in `atomicRouting` test double: the
  // watcher's atomic path must be the ONE consistent snapshot (head + coverage + stamp + exact
  // validated suffix proof) with NO old-bracket `journalRange` query. Every wait is a bounded
  // until-predicate barrier — no fixed sleeps, never timeout-as-success.
  // ======================================================================================================================

  test("atomic routing: counters prove the atomic path was used, NO extra bracket, POSITIVE journalProofQueries") {
    val f = new M2TestForest(authoritativeStamps = true, atomicRouting = true)
    withM2Server(m2TestConfig(projectionTickMs = 60000L), forest = f) { server =>
      val ana = M2WsClient.connected(server, "ana")
      try
        ana.sendM1(helloM2("m2:atomic-counters"))
        assert(ana.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false }).isDefined,
          "Supported must arrive")
        val base = captureWindow(ana, "w-ac", "1", None, 0, 8)
        assert(base.rows.nonEmpty, "baseline must be nonempty")
        // Baselines BEFORE the mutation; reset the instrumentation so the delta is attributable to
        // THIS mutation (the watcher samples routingUpdate on EVERY poll/wake — a hint notify or
        // the bounded await timeout; only an ADVANCING head is proof-eligible, so a non-advancing
        // sample carries no suffix proof and republishes without one).
        val m0 = routingMetrics(server)
        f.resetRoutingCounters()
        val cov0 = f.journalCoverage(Forest)
        // An ACTIVITY-only change (offscreen conversation, SAME revision): provably irrelevant.
        f.journalActivity(OakOther)
        assert(f.awaitJournalChange(Forest, cov0, 5000L), "journal must advance past the baseline")
        val d = awaitRoutingDelta(server, m0, 10000L, dd =>
          dd("routingDecisions") >= 1L &&
            dd("routingSkips") >= 1L &&
            dd("windowReadsAvoided") == dd("routingSkips") &&
            dd("journalProofQueries") >= 1L)
        // COUNTERS: the atomic path WAS used and the OLD bracket was NOT exercised.
        assert(f.routingUpdateCalls > 0,
          s"the watcher MUST use the atomic routingUpdate snapshot (calls=${f.routingUpdateCalls})")
        assert(f.journalRangeCalls == 0,
          s"the OLD bracket journalRange proof query MUST NOT run while atomic (calls=${f.journalRangeCalls})")
        // session sampleNow is a LEGITIMATE SESSION read (routingSample), NEVER a watcher call:
        // routingUpdateCalls is WATCHER-ONLY (a session never calls routingUpdate), so it cannot
        // count sampleNow; journalRangeCalls == 0 proves the atomic path needs NO bracket sample.
        assert(d("journalProofQueries") >= 1L, "the atomic proof query MUST be counted (positive)")
      finally ana.close()
    }
  }

  test("atomic routing: SUSTAINED activity-only irrelevant skips WITHOUT any physical re-read") {
    val f = new M2TestForest(authoritativeStamps = true, atomicRouting = true)
    withM2Server(m2TestConfig(projectionTickMs = 60000L), forest = f) { server =>
      val ana = M2WsClient.connected(server, "ana")
      try
        ana.sendM1(helloM2("m2:atomic-sustained"))
        assert(ana.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false }).isDefined,
          "Supported must arrive")
        val base = captureWindow(ana, "w-as", "1", None, 0, 8)
        assert(base.rows.nonEmpty, "baseline must be nonempty")
        val m0 = routingMetrics(server)
        f.resetRoutingCounters()
        var cov = f.journalCoverage(Forest)
        // THREE sustained activity-only changes; EACH interval must SKIP (a bounded barrier per
        // change — the predicate decides, the deadline only bounds; expiry aborts, never passes).
        (0 until 3).foreach { i =>
          f.journalActivity(OakOther)
          assert(f.awaitJournalChange(Forest, cov, 5000L), s"activity $i must advance the journal")
          cov = f.journalCoverage(Forest)
          awaitRoutingDelta(server, m0, 10000L, dd =>
            dd("routingSkips") >= (i + 1).toLong && dd("windowReads") == 0L)
        }
        val d = deltas(m0, routingMetrics(server))
        assert(d("routingSkips") >= 3L, s"each sustained activity interval must SKIP: ${d("routingSkips")}")
        assert(d("windowReads") == 0L, s"a skip must NOT physically re-read the window: ${d("windowReads")}")
        assert(d("windowReadsAvoided") == d("routingSkips"), "windowReadsAvoided == routingSkips")
        assert(f.journalRangeCalls == 0, s"NO bracket journalRange while atomic: ${f.journalRangeCalls}")
        assert(f.routingUpdateCalls > 0, s"the atomic snapshot WAS used: ${f.routingUpdateCalls}")
      finally ana.close()
    }
  }

  test("atomic routing: a RETAINED-root claim forces a refresh delivering a REAL patch, converging to fresh parity") {
    val f = new M2TestForest(authoritativeStamps = true, atomicRouting = true)
    withM2Server(m2TestConfig(projectionTickMs = 60000L), forest = f) { server =>
      val ana = M2WsClient.connected(server, "ana")
      try
        ana.sendM1(helloM2("m2:atomic-retained"))
        assert(ana.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false }).isDefined,
          "Supported must arrive")
        val base = captureWindow(ana, "w-ar", "1", None, 0, 8)
        assert(base.rows.nonEmpty, "baseline must be nonempty")
        val m0 = routingMetrics(server)
        f.resetRoutingCounters()
        val cov0 = f.journalCoverage(Forest)
        // A RETAINED-root claim (ana claims conv-oak-target, an IN-VIEW conversation): the claim
        // CANNOT skip (retained-root conversation) => a REAL refresh delivers a patch (ACKed).
        assertEquals(f.submit(Command(Forest, Ana, CommandId("cmd-atomic-retained"), OakTarget, Intent.Claim(7L))).reply,
          Reply.Claimed(8L), "the controlled claim must actually succeed at rev 8")
        assert(f.awaitJournalChange(Forest, cov0, 5000L), "journal must advance past the baseline")
        val eight = Counter.of("8").get
        val live = drainUntil(ana, base, 8000L, (p, _) =>
          p.rows.exists(r => r.conversation.contains(OakTarget.value) &&
            r.claim.exists(b => b.owner.contains(Ana.value) && Counter.compare(b.claimRev, eight) == 0)))
        assert(live.patches.nonEmpty, "a retained-root claim MUST deliver at least one live patch")
        // Routing: the retained claim REFRESHES (never skips); the atomic path was used, NO bracket.
        awaitRoutingDelta(server, m0, 10000L, dd => dd("routingRefreshes") >= 1L)
        assert(f.journalRangeCalls == 0, s"NO bracket journalRange while atomic: ${f.journalRangeCalls}")
        assert(f.routingUpdateCalls > 0, s"the atomic snapshot WAS used: ${f.routingUpdateCalls}")
        // FULL projection fresh parity: the live rows EQUAL a fresh authorized window (same request).
        val fresh = captureWindow(ana, "w-arf", "2", None, 0, 8)
        assert(fresh.rows.nonEmpty, "fresh window must be nonempty")
        assertEquals(live.rows, fresh.rows,
          "retained-claim live rows (with the real patch) must equal the fresh window EXACTLY")
      finally ana.close()
    }
  }

  test("atomic routing: a SAME-HEAD stamp change (viewEpoch bump, no head advance) forces refresh — NEVER a skip") {
    val f = new M2TestForest(authoritativeStamps = true, atomicRouting = true)
    withM2Server(m2TestConfig(projectionTickMs = 60000L), forest = f) { server =>
      val ana = M2WsClient.connected(server, "ana")
      try
        ana.sendM1(helloM2("m2:atomic-stamp"))
        assert(ana.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false }).isDefined,
          "Supported must arrive")
        val base = captureWindow(ana, "w-ast", "1", None, 0, 8)
        assert(base.rows.nonEmpty, "baseline must be nonempty")
        val head0 = f.head(Forest)
        val m0 = routingMetrics(server)
        f.resetRoutingCounters()
        // A GLOBAL invalidation that does NOT journal and does NOT advance the head: ana already
        // holds Read in oak, so re-granting is access-neutral but bumps viewEpoch under the lock.
        // The watcher sees head UNCHANGED but the stamp MOVED => STAMP-ONLY move => the EMPTY
        // routing interval can NEVER skip => refresh. (No journal notify, so the watcher re-samples
        // on its poll bound — awaitRoutingDelta's bound covers it.)
        f.grantWorkspace(Ana, WorkspaceId("oak"), Set(StoreGrant.Read))
        awaitRoutingDelta(server, m0, 10000L, dd =>
          dd("routingRefreshes") >= 1L && dd("routingSkips") == 0L)
        assertEquals(f.head(Forest), head0, "a grant change must NOT advance the head (same-head stamp change)")
        assert(f.journalRangeCalls == 0, s"NO bracket journalRange while atomic: ${f.journalRangeCalls}")
        assert(f.routingUpdateCalls > 0, s"the atomic snapshot WAS used: ${f.routingUpdateCalls}")
      finally ana.close()
    }
  }

  test("atomic routing: an UNKNOWN stamp NEVER skips — refresh even on a provably-irrelevant interval") {
    // authoritativeStamps = false => the stamp is None (UNKNOWN) => stampsAgree is ALWAYS false.
    // Even a provably-irrelevant activity interval (journal axis safe) must REFRESH (never skip).
    val f = new M2TestForest(authoritativeStamps = false, atomicRouting = true)
    withM2Server(m2TestConfig(projectionTickMs = 60000L), forest = f) { server =>
      val ana = M2WsClient.connected(server, "ana")
      try
        ana.sendM1(helloM2("m2:atomic-unknown"))
        assert(ana.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false }).isDefined,
          "Supported must arrive")
        val base = captureWindow(ana, "w-au", "1", None, 0, 8)
        assert(base.rows.nonEmpty, "baseline must be nonempty")
        val m0 = routingMetrics(server)
        f.resetRoutingCounters()
        val cov0 = f.journalCoverage(Forest)
        f.journalActivity(OakOther) // the journal axis ALONE would be SAFE (same-rev activity)...
        assert(f.awaitJournalChange(Forest, cov0, 5000L), "journal must advance")
        // ...but the UNKNOWN stamp forces a refresh (stampsAgree false). NEVER a skip.
        awaitRoutingDelta(server, m0, 10000L, dd =>
          dd("routingRefreshes") >= 1L && dd("routingSkips") == 0L)
        assert(f.journalRangeCalls == 0, s"NO bracket journalRange while atomic: ${f.journalRangeCalls}")
      finally ana.close()
    }
  }

  test("atomic routing: a MALFORMED (moved-rev) activity proof NEVER skips — refresh") {
    // A stamped forest, but the activity entry MOVES the revision (revDelta = 1): canSkip REJECTS
    // it (not the exclusive latestActivity effect) => refresh, even though stampsAgree holds.
    val f = new M2TestForest(authoritativeStamps = true, atomicRouting = true)
    withM2Server(m2TestConfig(projectionTickMs = 60000L), forest = f) { server =>
      val ana = M2WsClient.connected(server, "ana")
      try
        ana.sendM1(helloM2("m2:atomic-malformed"))
        assert(ana.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false }).isDefined,
          "Supported must arrive")
        val base = captureWindow(ana, "w-am", "1", None, 0, 8)
        assert(base.rows.nonEmpty, "baseline must be nonempty")
        val m0 = routingMetrics(server)
        f.resetRoutingCounters()
        val cov0 = f.journalCoverage(Forest)
        f.journalActivity(OakOther, revDelta = 1L) // MOVED revision => UNSAFE activity op
        assert(f.awaitJournalChange(Forest, cov0, 5000L), "journal must advance")
        awaitRoutingDelta(server, m0, 10000L, dd =>
          dd("routingRefreshes") >= 1L && dd("routingSkips") == 0L)
        assert(f.journalRangeCalls == 0, s"NO bracket journalRange while atomic: ${f.journalRangeCalls}")
      finally ana.close()
    }
  }

  test("atomic routing: a journal GAP => NO proof => refresh (NOT skip), then journalGap reset") {
    val f = new M2TestForest(authoritativeStamps = true, atomicRouting = true)
    withM2Server(m2TestConfig(projectionTickMs = 60000L), forest = f) { server =>
      val ana = M2WsClient.connected(server, "ana")
      try
        ana.sendM1(helloM2("m2:atomic-gap"))
        assert(ana.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false }).isDefined,
          "Supported must arrive")
        val base = captureWindow(ana, "w-ag", "1", None, 0, 8)
        assert(base.rows.nonEmpty, "baseline must be nonempty")
        val m0 = routingMetrics(server)
        f.resetRoutingCounters()
        // Advance the head watermark WITHOUT journal coverage => the suffix proof is UNKNOWN
        // (None) => the interval can NEVER skip => refresh; the refresh's covers-check then FAILS
        // => journalGap reset (m2.reset reason JournalGap).
        val target = f.head(Forest) + 5L
        f.injectHeadGap(target)
        // (1) NO proof => refresh, NEVER a skip.
        awaitRoutingDelta(server, m0, 10000L, dd =>
          dd("routingRefreshes") >= 1L && dd("routingSkips") == 0L)
        // (2) The gap reset: take the FIRST ACTUAL UNFILTERED M2 arrival (a predicate-filtered
        //     awaitM2 would DROP earlier frames), then match it EXACTLY. Non-reset or absence
        //     FAILS (no `case _ => ()`).
        val arrival = ana.awaitM2WithBytes(_ => true, FiniteDuration(8, "seconds"))
        assert(arrival.isDefined, "a journal gap MUST reset the window with m2.reset")
        val one = Counter.of("1").get
        arrival.foreach { case (frame, _) =>
          frame match
            case r: M2ServerFrame.Reset =>
              assertEquals(r.reason, M2ResetReason.JournalGap, "the reset reason must be JournalGap")
              assertEquals(r.subId, "w-ag", "the reset must target the captured window slot")
              assert(Counter.compare(r.generation, one) == 0,
                s"the reset must carry the slot's EXACT generation: ${r.generation}")
            case other =>
              abort(s"the first unfiltered M2 arrival must be the exact JournalGap reset, got: $other")
        }
        assert(f.journalRangeCalls == 0, s"NO bracket journalRange while atomic: ${f.journalRangeCalls}")
      finally ana.close()
    }
  }

  test("atomic routing test double: DEFAULT unsupported; opt-in ONE consistent snapshot, EXACT suffix, coverage(seq) distinct from head, only-advancing proof") {
    // DEFAULT (opt-out): UNSUPPORTED => None (the watcher keeps the OLD bracket path).
    val plain = new M2TestForest(authoritativeStamps = true, atomicRouting = false)
    assert(plain.routingUpdate(Forest, 0L, 64).isEmpty,
      "default (opt-out) routingUpdate is UNSUPPORTED (None)")

    val f = new M2TestForest(authoritativeStamps = true, atomicRouting = true)
    seedFillerForest(f) // ONE journalled topology append (head 0 -> 1) + unique-conversation seeding
    // Advance the head with SAME-rev activity appends so the suffix window is meaningful:
    // 10 more journalled appends => head 11, journal commit_heads 1..11 (contiguous).
    (0 until 10).foreach(_ => f.journalActivity(OakOther))
    val headNow = f.head(Forest)
    val covNow = f.journalCoverage(Forest)
    assertEquals(headNow, 11L, "the controlled setup must reach head 11")
    // Opt-in: ONE consistent snapshot.
    val upd = f.routingUpdate(Forest, headNow - 1L, 5)
    assert(upd.isDefined, "opt-in routingUpdate must return Some")
    val u = upd.get
    assertEquals(u.head, headNow, "snapshot head == the store head")
    assertEquals(u.coverage, covNow, "snapshot coverage == journal coverage (MAX seq)")
    assert(u.stamp.isDefined, "a stamped forest reports Some(viewEpoch, claimWrites)")
    // EXACT suffix (suffixHeads = 5): the proof covers EXACTLY (max(0, 11 - 5), 11] = (6, 11].
    val suffixStart = math.max(0L, headNow - 5)
    assertEquals(suffixStart, 6L, "the suffix start is max(0, head - suffixHeads)")
    val proof = u.proof
    assert(proof.isDefined, "an ADVANCING head yields a proof")
    assertEquals(proof.get.map(_.commitHead), (suffixStart + 1L to headNow).toList,
      "the proof is EXACTLY the contiguous commit heads (suffixStart, head] — no hole, no overrun")
    // "only advancing": head NOT advancing past previousHead => NO new interval => proof None.
    val noAdvance = f.routingUpdate(Forest, headNow, 5)
    assert(noAdvance.isDefined && noAdvance.get.proof.isEmpty,
      "a non-advancing head reports head/coverage/stamp but NO proof")
    // seq != head: injectHeadGap advances the head WITHOUT coverage => head != coverage(seq).
    val target = headNow + 7L
    f.injectHeadGap(target)
    val gapped = f.routingUpdate(Forest, headNow - 1L, 5)
    assert(gapped.isDefined, "the gapped snapshot is still a consistent read")
    gapped.foreach { g =>
      assertEquals(g.head, target, "the gapped snapshot reports the ADVANCED head")
      assert(g.head != g.coverage,
        s"coverage is the journal SEQ (${g.coverage}), DISTINCT from the head (${g.head}) — seq != head")
    }
  }

  // ======================================================================================================================
  // PART 7 — M2-D-atomic-1451 ITERATION 2: the COMBINED single-snapshot cursor coverage read
  // (`ForestReadStore.windowWithCoverage` => `WindowPage.coverageProof: Option[WindowCoverage]`).
  // The opt-in double implements ONE locked page + stamp + verdict snapshot with the
  // PreCapture/PostCapture gates OUTSIDE the store lock and the window read counter EXACTLY
  // once; the instrumentation DISTINGUISHES the captured cursor(s) from separate `covers`
  // calls. Every check below is a bounded until-predicate barrier — no time-based success.
  // ======================================================================================================================

  test("atomic coverage: the delivered retained claim after an activity skip reads LAST THROUGH (never the eval cursor) — complete combined true proof, real patch + ACK, NO separate covers") {
    val f = new M2TestForest(authoritativeStamps = true, atomicRouting = true, cursorCoverage = true)
    withM2Server(m2TestConfig(projectionTickMs = 60000L), forest = f) { server =>
      val ana = M2WsClient.connected(server, "ana")
      try
        ana.sendM1(helloM2("m2:atomic-cov-lastthrough"))
        assert(ana.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false }).isDefined,
          "Supported must arrive")
        val base = captureWindow(ana, "w-cl", "1", None, 0, 8)
        assert(base.rows.nonEmpty, "baseline must be nonempty")
        val m0 = routingMetrics(server)
        f.resetReadCounters()
        f.resetRoutingCounters()
        f.resetWindowCoverageCounters()
        val cov0 = f.journalCoverage(Forest)
        // (1) An activity-only change ROUTES AS A SKIP: the eval cursor advances, the DELIVERED
        //     watermark (lastThrough) does NOT move, and NO window read happens.
        f.journalActivity(OakOther)
        assert(f.awaitJournalChange(Forest, cov0, 5000L), "activity must advance the journal")
        awaitRoutingDelta(server, m0, 10000L, dd =>
          dd("routingSkips") >= 1L && dd("windowReads") == 0L)
        // The REAL coverage captured AFTER the skip barrier and JUST BEFORE the claim (never an
        // assumed delta): the prior activity MUST have advanced it.
        val covAfterSkip = f.journalCoverage(Forest)
        assert(covAfterSkip > cov0,
          s"the prior activity must have advanced coverage: $cov0 -> $covAfterSkip")
        // (2) A RETAINED-root claim => a REAL refresh delivering a patch (ACKed by drainUntil),
        //     and the claim MUST advance coverage past the captured value afterwards.
        assertEquals(
          f.submit(Command(Forest, Ana, CommandId("cmd-cov-lt"), OakTarget, Intent.Claim(7L))).reply,
          Reply.Claimed(8L), "the controlled claim must actually succeed at rev 8")
        assert(f.awaitJournalChange(Forest, covAfterSkip, 5000L),
          "the claim must advance coverage past the captured value")
        val eight = Counter.of("8").get
        val live = drainUntil(ana, base, 8000L, (p, _) =>
          p.rows.exists(r => r.conversation.contains(OakTarget.value) &&
            r.claim.exists(b => b.owner.contains(Ana.value) && Counter.compare(b.claimRev, eight) == 0)))
        assert(live.patches.nonEmpty, "a retained-root claim MUST deliver at least one live patch")
        awaitRoutingDelta(server, m0, 10000L, dd => dd("routingRefreshes") >= 1L)
        // (3) The refresh's combined read asked for the DELIVERED watermark (lastThrough = 0) —
        //     NEVER the eval cursor (journalEvalHead = 1 after the skip): the recorded cursors
        //     DISTINGUISH the captured cursor(s) from any separate covers call.
        assert(f.windowCoverageCursors.nonEmpty, "the combined read WAS used")
        assert(f.windowCoverageCursors.forall(_ == 0L),
          s"every captured cursor must be LAST THROUGH (0), never the eval cursor (1): ${f.windowCoverageCursors}")
        // (4) The verdict on the page is the COMPLETE TRUE over (0, page.head = 2].
        assert(f.windowCoverageVerdicts.nonEmpty && f.windowCoverageVerdicts.forall(v =>
            v.forestId == Forest && v.afterHead == 0L && v.throughHead == 2L && v.covered),
          s"the combined verdict must be the complete true (Forest, 0, 2]: ${f.windowCoverageVerdicts}")
        // (5) A trusted combined verdict pays NO separate covers; the atomic path is unchanged;
        //     the combined read counted the window read EXACTLY ONCE.
        assert(f.coversReads == 0, s"a trusted combined proof must pay NO separate covers: ${f.coversReads}")
        assert(f.journalRangeCalls == 0, s"NO bracket journalRange while atomic: ${f.journalRangeCalls}")
        assert(f.windowReads == 1, s"the combined read must count EXACTLY ONE window read: ${f.windowReads}")
        // (6) Full-projection fresh parity.
        val fresh = captureWindow(ana, "w-clf", "2", None, 0, 8)
        assert(fresh.rows.nonEmpty, "fresh window must be nonempty")
        assertEquals(live.rows, fresh.rows,
          "retained-claim live rows (with the real patch) must equal the fresh window EXACTLY")
      finally ana.close()
    }
  }

  test("atomic coverage: a true journal gap yields a scoped FALSE verdict in-snapshot => exact JournalGap reset (reason, slot, generation) with NO separate covers read") {
    val f = new M2TestForest(authoritativeStamps = true, atomicRouting = true, cursorCoverage = true)
    withM2Server(m2TestConfig(projectionTickMs = 60000L), forest = f) { server =>
      val ana = M2WsClient.connected(server, "ana")
      try
        ana.sendM1(helloM2("m2:atomic-cov-gap"))
        assert(ana.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false }).isDefined,
          "Supported must arrive")
        val base = captureWindow(ana, "w-cg", "1", None, 0, 8)
        assert(base.rows.nonEmpty, "baseline must be nonempty")
        val m0 = routingMetrics(server)
        f.resetReadCounters()
        f.resetRoutingCounters()
        f.resetWindowCoverageCounters()
        // The head advances WITHOUT coverage => the in-snapshot verdict over (0, 5] is scoped FALSE.
        f.injectHeadGap(f.head(Forest) + 5L)
        awaitRoutingDelta(server, m0, 10000L, dd =>
          dd("routingRefreshes") >= 1L && dd("routingSkips") == 0L)
        // UNFILTERED arrival: take the FIRST ACTUAL M2 arrival (a predicate-filtered awaitM2
        // would DROP earlier frames), then match it EXACTLY. Non-reset or absence FAILS.
        val arrival = ana.awaitM2WithBytes(_ => true, FiniteDuration(8, "seconds"))
        assert(arrival.isDefined, "a true gap MUST reset the window with m2.reset")
        val one = Counter.of("1").get
        arrival.foreach { case (frame, _) =>
          frame match
            case r: M2ServerFrame.Reset =>
              assertEquals(r.reason, M2ResetReason.JournalGap, "the reset reason must be JournalGap")
              assertEquals(r.subId, "w-cg", "the reset must target the captured window slot")
              assert(Counter.compare(r.generation, one) == 0,
                s"the reset must carry the slot's EXACT generation: ${r.generation}")
            case other =>
              abort(s"the first unfiltered M2 arrival must be the exact JournalGap reset, got: $other")
        }
        // The scoped FALSE verdict was consumed IN THE PAGE SNAPSHOT: the captured cursor was the
        // delivered watermark (0), the verdict is the exact false over (0, 5], and NO separate
        // authoritative covers read was paid.
        assert(f.windowCoverageCursors == List(0L),
          s"the combined read must capture the delivered cursor (0) exactly once: ${f.windowCoverageCursors}")
        assertEquals(f.windowCoverageVerdicts, List(WindowCoverage(Forest, 0L, 5L, covered = false)),
          "the in-snapshot verdict must be the exact scoped FALSE over (0, 5]")
        assert(f.coversReads == 0, s"a trusted scoped FALSE proof must pay NO separate covers: ${f.coversReads}")
        assert(f.journalRangeCalls == 0, s"NO bracket journalRange while atomic: ${f.journalRangeCalls}")
      finally ana.close()
    }
  }

  test("atomic coverage: a malformed proof (wrong cursor claiming TRUE under a true gap) must pay the authoritative separate covers and still reset exactly") {
    val f = new M2TestForest(authoritativeStamps = true, atomicRouting = true,
      cursorCoverage = true, malformedCoverage = true)
    withM2Server(m2TestConfig(projectionTickMs = 60000L), forest = f) { server =>
      val ana = M2WsClient.connected(server, "ana")
      try
        ana.sendM1(helloM2("m2:atomic-cov-malformed"))
        assert(ana.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false }).isDefined,
          "Supported must arrive")
        val base = captureWindow(ana, "w-cm", "1", None, 0, 8)
        assert(base.rows.nonEmpty, "baseline must be nonempty")
        val m0 = routingMetrics(server)
        f.resetReadCounters()
        f.resetRoutingCounters()
        f.resetWindowCoverageCounters()
        f.injectHeadGap(f.head(Forest) + 5L)
        awaitRoutingDelta(server, m0, 10000L, dd =>
          dd("routingRefreshes") >= 1L && dd("routingSkips") == 0L)
        // UNFILTERED arrival FIRST: take the FIRST ACTUAL M2 arrival (routingRefreshes increments
        // BEFORE the actual read, so asserting the verdict before this barrier would RACE), then
        // match it EXACTLY. Non-reset or absence FAILS.
        val arrival = ana.awaitM2WithBytes(_ => true, FiniteDuration(8, "seconds"))
        assert(arrival.isDefined, "a malformed proof must NEVER mask the gap: the reset must arrive")
        val one = Counter.of("1").get
        arrival.foreach { case (frame, _) =>
          frame match
            case r: M2ServerFrame.Reset =>
              assertEquals(r.reason, M2ResetReason.JournalGap, "the reset reason must be JournalGap")
              assertEquals(r.subId, "w-cm", "the reset must target the captured window slot")
              assert(Counter.compare(r.generation, one) == 0,
                s"the reset must carry the slot's EXACT generation: ${r.generation}")
            case other =>
              abort(s"the first unfiltered M2 arrival must be the exact JournalGap reset, got: $other")
        }
        // AFTER the exact reset barrier: the page CARRIED the malformed proof — wrong cursor
        // (1, never the requested 0) AND an unfounded TRUE although the gap is real. (The reset
        // is emitted only after the coverage resolution, so the verdict is recorded by now.)
        assertEquals(f.windowCoverageVerdicts, List(WindowCoverage(Forest, 1L, 5L, covered = true)),
          "the double must have emitted the malformed proof (wrong cursor + unfounded TRUE)")
        // The server REFUSED the malformed proof (scope mismatch) and PAID the authoritative
        // separate covers over EXACTLY (lastThrough = 0, page.head = 5): the covers cursors
        // DISTINGUISH that fallback call from the captured cursor(s).
        assert(f.coversReads >= 1, s"the malformed proof must force the authoritative covers read: ${f.coversReads}")
        assert(f.coversCursors.nonEmpty && f.coversCursors.forall(_ == (0L, 5L)),
          s"the fallback covers must use LAST THROUGH and the page head: ${f.coversCursors}")
        assert(f.journalRangeCalls == 0, s"NO bracket journalRange while atomic: ${f.journalRangeCalls}")
      finally ana.close()
    }
  }

  test("atomic coverage double: DEFAULT disabled delegates to window — identical page, NO verdict, window read counter exactly once") {
    val f = new M2TestForest() // every flag DEFAULT false
    f.journalActivity(OakOther) // one journal row (head 1) so the read has movement
    val req = WindowRequest(anchor = None, after = 8)
    val before = f.windowReads
    val viaCombined = f.windowWithCoverage(Ana, Forest, req, 0L)
    assert(f.windowReads == before + 1,
      s"the DEFAULT delegation must count EXACTLY ONE window read: $before -> ${f.windowReads}")
    val viaPlain = f.window(Ana, Forest, req)
    assertEquals(viaCombined, viaPlain, "the DEFAULT delegation must return the IDENTICAL window page")
    assert(viaCombined.coverageProof.isEmpty, "DEFAULT disabled => NO coverage verdict (None = unknown)")
    assert(f.windowCoverageCursors.isEmpty && f.windowCoverageVerdicts.isEmpty,
      "the DEFAULT path must record NO combined cursor or verdict")
  }

  test("atomic coverage: the default store preserves the separate-covers path end to end — delivery and fresh parity intact") {
    val f = new M2TestForest() // DEFAULT: routingUpdate UNSUPPORTED, combined coverage DISABLED
    withM2Server(m2TestConfig(projectionTickMs = 60000L), forest = f) { server =>
      val ana = M2WsClient.connected(server, "ana")
      try
        ana.sendM1(helloM2("m2:atomic-cov-default"))
        assert(ana.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false }).isDefined,
          "Supported must arrive")
        val base = captureWindow(ana, "w-cd", "1", None, 0, 8)
        assert(base.rows.nonEmpty, "baseline must be nonempty")
        val m0 = routingMetrics(server)
        f.resetReadCounters()
        f.resetRoutingCounters()
        f.resetWindowCoverageCounters()
        val cov0 = f.journalCoverage(Forest)
        assertEquals(
          f.submit(Command(Forest, Ana, CommandId("cmd-cov-def"), OakTarget, Intent.Claim(7L))).reply,
          Reply.Claimed(8L), "the controlled claim must actually succeed at rev 8")
        assert(f.awaitJournalChange(Forest, cov0, 5000L), "the claim must advance the journal")
        val eight = Counter.of("8").get
        val live = drainUntil(ana, base, 8000L, (p, _) =>
          p.rows.exists(r => r.conversation.contains(OakTarget.value) &&
            r.claim.exists(b => b.owner.contains(Ana.value) && Counter.compare(b.claimRev, eight) == 0)))
        assert(live.patches.nonEmpty, "the default store must still deliver the real patch")
        awaitRoutingDelta(server, m0, 10000L, dd => dd("routingRefreshes") >= 1L)
        // The bridge DID call windowWithCoverage (delegation), but the DEFAULT double returned
        // NO verdict => the server paid the authoritative separate covers over (0, 1] and the
        // delivery is unchanged.
        assert(f.windowCoverageCalls >= 1, s"the bridge must call windowWithCoverage: ${f.windowCoverageCalls}")
        assert(f.windowCoverageCursors.isEmpty,
          s"the DEFAULT double must record NO combined cursor: ${f.windowCoverageCursors}")
        assert(f.coversReads >= 1, s"the missing verdict must force the separate covers read: ${f.coversReads}")
        assert(f.coversCursors.nonEmpty && f.coversCursors.forall(_ == (0L, 1L)),
          s"the separate covers must use the delivered cursor and the page head: ${f.coversCursors}")
        val fresh = captureWindow(ana, "w-cdf", "2", None, 0, 8)
        assert(fresh.rows.nonEmpty, "fresh window must be nonempty")
        assertEquals(live.rows, fresh.rows,
          "the default store's live rows must equal the fresh window EXACTLY")
      finally ana.close()
    }
  }

  test("atomic routing stub: out-of-range suffix widths and negative previousHead fail closed, valid boundary controls still produce the snapshot") {
    val f = new M2TestForest(authoritativeStamps = true, atomicRouting = true)
    f.journalActivity(OakOther) // head 1, one journal row
    // A's PG outer-None contract for INVALID INPUT (mirrored by the stub):
    assert(f.routingUpdate(Forest, 0L, 0).isEmpty, "suffixHeads < 1 must fail closed")
    assert(f.routingUpdate(Forest, 0L, -5).isEmpty, "a negative suffixHeads must fail closed")
    assert(f.routingUpdate(Forest, 0L, JournalRangeProof.MaxRange + 1).isEmpty,
      "a suffixHeads above MaxRange must fail closed")
    assert(f.routingUpdate(Forest, -1L, 64).isEmpty, "a negative previousHead must fail closed")
    // CONTROLS: the boundary widths and a valid watermark still produce the atomic snapshot.
    assert(f.routingUpdate(Forest, 0L, 1).isDefined, "the minimum valid width must still work")
    assert(f.routingUpdate(Forest, 0L, JournalRangeProof.MaxRange).isDefined,
      "the maximum valid width must still work")
    assert(f.routingUpdate(Forest, 0L, 64).isDefined, "a valid watermark must still work")
  }