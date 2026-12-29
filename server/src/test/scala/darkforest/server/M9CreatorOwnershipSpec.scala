package darkforest.server

import darkforest.core.*
import munit.FunSuite
import M9TestSupport.*

/**
 * M9 integration-lane suite 2 — FIRST-VISIBLE CREATOR CLAIM and the ownership invariants
 * (M9 assignment: "first-visible creator claim", "per-conversation independence",
 * "teammate read", "release/reclaim", "replay without resurrection", "stale owner/revision
 * and delayed actions", "disconnect lifetime").
 *
 * Drives the REAL [[darkforest.memory.MemoryStore]] reference interpreter (the decision-2
 * auto-claim is the SHARED pure fact both interpreters fold — `CreationAutoClaim` — so the
 * same assertions hold for the PG interpreter under the store lane's own conformance suite).
 * Synthetic identities and frozen UUIDs only; count-only evidence; bounded waits.
 */
class M9CreatorOwnershipSpec extends FunSuite:

  // ------------------------------------------------------------------ 1. first-visible creator claim

  test("confirmation is BORN EXCLUSIVELY claimed by the persisted requester at rev 1") {
    val store = newStore()
    try
      val planted = plant(store, Ana, "m9-own-plant-1", uuid = U1)
      assert(planted.view.isDefined)
      val jobs = store.takeWork(Forest, 1, T1)
      assertEquals(jobs.map(_.uuid), List(U1))
      val settled = settle(store, U1, jobs.head.attempt, SettleOutcome.Confirmed, now = T2)
      assertEquals(settled, SettleReply.Settled(CreationPhase.Confirmed))

      // The conversation row is born OWNED by the persisted ORIGINAL requester at rev 1:
      // no intermediate unclaimed state is observable (single lock hold).
      val row = store.lookup(Ana, ConvU1).getOrElse(fail("expected the confirmed conversation row"))
      assertEquals(row.ownership, Ownership.Owned(Ana), "the creator owns from the first visible moment")
      assertEquals(row.claimRev, 1L, "the auto-claim lands on revision 1")
      assertEquals(row.status, ConversationStatus.Growing)

      // The ONE confirmed audit row reflects 0 -> 1; planted stays 0 -> 0; NO synthetic
      // claim submission (no claimed audit row, no M1 receipt for the plant command).
      assertEquals(auditCount(store, "confirmed", Some(ConvU1)), 1)
      val confirmedRow = store.audit(Forest)
        .find(_.outcomeKind == "confirmed").getOrElse(fail("expected the confirmed audit row"))
      assertEquals((confirmedRow.revBefore, confirmedRow.revAfter), (0L, 1L))
      assertEquals(auditCount(store, CreationAudit.Planted, Some(ConvU1)), 1)
      assertEquals(auditCount(store, "claimed", Some(ConvU1)), 0,
        "no synthetic claim audit row may ever exist")
      assertEquals(store.receipt(Ana, CommandId("m9-own-plant-1")), None,
        "no synthetic claim receipt may ever exist")

      // The single create journal row carries 0 -> 1 + owner_after the creator, ONE head bump.
      val journalRow = singleJournalRow(store, ConvU1)
        .getOrElse(fail("expected exactly ONE create journal row for the creation"))
      assertEquals(journalRow.op, "create")
      assertEquals((journalRow.revBefore, journalRow.revAfter), (0L, 1L))
      assertEquals(journalRow.ownerAfter, Some(Ana))
      assertEquals(journalRow.commitHead, store.head(Forest))
      assertEquals(store.head(Forest), 1L, "exactly ONE head bump for the confirmation")

      // The root tree node is visible in the shared forest at the canonical id.
      store.resolve(Ana, Forest, NodeId(s"canvas:$U1")) match
        case ResolveResult.Resolved(cid, rev, owner, _) =>
          assertEquals(cid, ConvU1)
          assertEquals(rev, 1L)
          assertEquals(owner, Ownership.Owned(Ana))
        case other => fail(s"expected the confirmed root to resolve, got $other")
    finally store.close()
  }

  // ------------------------------------------------------------------ 2. per-conversation independence

  test("per-conversation independence: separate creators, separate rows, no ancestor inheritance") {
    val store = newStore()
    try
      // Two independent creations by two different actors in the SAME workspace.
      assert(plant(store, Ana, "m9-ind-plant-a", uuid = U1).view.isDefined)
      assert(plant(store, Ben, "m9-ind-plant-b", uuid = U2).view.isDefined)
      val jobsA = store.takeWork(Forest, 1, T1)
      val jobsB = store.takeWork(Forest, 1, T2)
      assertEquals(settle(store, U1, jobsA.head.attempt, SettleOutcome.Confirmed, now = T2),
        SettleReply.Settled(CreationPhase.Confirmed))
      assertEquals(settle(store, U2, jobsB.head.attempt, SettleOutcome.Confirmed, now = T3),
        SettleReply.Settled(CreationPhase.Confirmed))

      // Each conversation is born owned by ITS OWN creator at rev 1 — independently.
      assertEquals(store.lookup(Ana, ConvU1).map(_.ownership), Some(Ownership.Owned(Ana)))
      assertEquals(store.lookup(Ana, ConvU1).map(_.claimRev), Some(1L))
      assertEquals(store.lookup(Ben, ConvU2).map(_.ownership), Some(Ownership.Owned(Ben)))
      assertEquals(store.lookup(Ben, ConvU2).map(_.claimRev), Some(1L))
      // NO ancestor/peer inheritance: ben does not inherit ana's row, ana does not inherit ben's.
      assertEquals(store.lookup(Ben, ConvU1).map(_.ownership), Some(Ownership.Owned(Ana)))
      assertEquals(store.lookup(Ana, ConvU2).map(_.ownership), Some(Ownership.Owned(Ben)))

      // A nested observer row under ConvU1 (observation-first staged child, projected at
      // confirmation) stays under ConvU1: it NEVER changes ownership of any conversation.
      val obs = store.accept(Forest, List(
        canvasRootEvent(U1, "m9-ind-obs-root", 1700000001.0),
        sessionEvent(U1, "m9-ind-session", "m9-ind-obs-child", 1700000002.0),
      ))
      assert(obs.isRight, "a valid observer batch must be accepted")
      assertEquals(store.lookup(Ben, ConvU2).map(_.ownership), Some(Ownership.Owned(Ben)),
        "observer data under ConvU1 must NOT touch ConvU2 ownership")

      // Release on ConvU1 leaves ConvU2 completely untouched (independence at release too).
      val released = release(store, Ana, "m9-ind-release-a", ConvU1, rev = 1L)
      assertEquals(released.reply, Reply.Released(2L))
      assertEquals(store.lookup(Ana, ConvU1).map(_.ownership), Some(Ownership.Unowned))
      assertEquals(store.lookup(Ben, ConvU2).map(_.ownership), Some(Ownership.Owned(Ben)))
      assertEquals(store.lookup(Ben, ConvU2).map(_.claimRev), Some(1L))
    finally store.close()
  }

  // ------------------------------------------------------------------ 3. teammate read

  test("teammate read: Read teammates view and open the creation; outsiders get nothing") {
    val store = newStore()
    try
      assert(plant(store, Ana, "m9-read-plant-1", uuid = U1).view.isDefined)
      val jobs = store.takeWork(Forest, 1, T1)
      assertEquals(settle(store, U1, jobs.head.attempt, SettleOutcome.Confirmed, now = T2),
        SettleReply.Settled(CreationPhase.Confirmed))

      // ben (worker: Read+Claim) and rae (READER: Read-only) BOTH see the row.
      assert(store.lookup(Ben, ConvU1).isDefined, "a Read teammate must view the creation")
      assert(store.lookup(Rae, ConvU1).isDefined, "a reader must view the creation")
      // maple (no membership anywhere) sees NOTHING — not even existence.
      assertEquals(store.lookup(Maple, ConvU1), None)
      // History is readable by every authorized reader (empty is still an authorized Some).
      assert(store.history(Ben, ConvU1, 10).isDefined)
      assert(store.history(Rae, ConvU1, 10).isDefined)
      assertEquals(store.history(Maple, ConvU1, 10), None)
      // Resolve (open) works for readers too — the M9 "teammate can open" requirement.
      store.resolve(Rae, Forest, NodeId(s"canvas:$U1")) match
        case ResolveResult.Resolved(ConvU1, 1L, Ownership.Owned(Ana), _) => () // expected
        case other => fail(s"expected a reader-resolved creation, got $other")
      // Choice sets: rae has NO plant membership => no choices; ben keeps his.
      assertEquals(store.plantChoices(Rae, Forest), Nil)
      assert(store.plantChoices(Ben, Forest).nonEmpty)
    finally store.close()
  }

  // ------------------------------------------------------------------ 4. release / reclaim

  test("release/reclaim: an owned creation refuses a teammate claim; after release the teammate claims fresh") {
    val store = newStore()
    try
      assert(plant(store, Ana, "m9-rel-plant-1", uuid = U1).view.isDefined)
      val jobs = store.takeWork(Forest, 1, T1)
      assertEquals(settle(store, U1, jobs.head.attempt, SettleOutcome.Confirmed, now = T2),
        SettleReply.Settled(CreationPhase.Confirmed))
      val auditBefore = auditCountFor(store, ConvU1)
      val journalBefore = journalCountFor(store, ConvU1)

      // A teammate CANNOT steal an owned creation: AlreadyClaimed with the fresh owner+rev.
      val steal = claim(store, Ben, "m9-rel-steal", ConvU1, rev = 1L)
      assertEquals(steal.reply, Reply.AlreadyClaimed(Ana, 1L))
      assertEquals(store.lookup(Ana, ConvU1).map(_.ownership), Some(Ownership.Owned(Ana)))
      // The refusal is audited (0-change) but NEVER journaled (no public mutation).
      assertEquals(auditCount(store, "alreadyClaimed", Some(ConvU1)), 1)
      assertEquals(journalCountFor(store, ConvU1), journalBefore)
      assertEquals(auditCountFor(store, ConvU1), auditBefore + 1)

      // The OWNER releases explicitly: rev 1 -> 2, Unowned (the ONLY release path).
      val released = release(store, Ana, "m9-rel-release", ConvU1, rev = 1L)
      assertEquals(released.reply, Reply.Released(2L))
      assertEquals(store.lookup(Ana, ConvU1).map(_.ownership), Some(Ownership.Unowned))
      assertEquals(store.lookup(Ana, ConvU1).map(_.claimRev), Some(2L))
      // A non-owner cannot release an UNOWNED row (NotOwner), and the original owner may
      // re-claim the released row at the FRESH revision (rev 2 -> 3).
      assertEquals(release(store, Ben, "m9-rel-notowner", ConvU1, rev = 2L).reply,
        Reply.NotOwner(2L))
      assertEquals(claim(store, Ana, "m9-rel-ana-reclaim", ConvU1, rev = 2L).reply,
        Reply.Claimed(3L))
      assertEquals(store.lookup(Ana, ConvU1).map(_.ownership), Some(Ownership.Owned(Ana)))
      // The teammate STILL cannot steal the re-claimed row: AlreadyClaimed(ana, 3).
      assertEquals(claim(store, Ben, "m9-rel-steal-2", ConvU1, rev = 3L).reply,
        Reply.AlreadyClaimed(Ana, 3L))
      // The owner releases again (rev 3 -> 4); NOW the teammate claims the fresh row (rev 4 -> 5).
      assertEquals(release(store, Ana, "m9-rel-release-2", ConvU1, rev = 3L).reply,
        Reply.Released(4L))
      val reclaimed = claim(store, Ben, "m9-rel-reclaim", ConvU1, rev = 4L)
      assertEquals(reclaimed.reply, Reply.Claimed(5L))
      assertEquals(store.lookup(Ben, ConvU1).map(_.ownership), Some(Ownership.Owned(Ben)))
      assertEquals(store.lookup(Ben, ConvU1).map(_.claimRev), Some(5L))
      // The original owner is now an outsider against the teammate's hold: AlreadyClaimed(ben, 5).
      assertEquals(claim(store, Ana, "m9-rel-ana-back", ConvU1, rev = 5L).reply,
        Reply.AlreadyClaimed(Ben, 5L))
    finally store.close()
  }

  // ------------------------------------------------------------------ 5. replay without resurrection

  test("replay without resurrection: a delayed duplicate settle is Stale and NEVER re-claims") {
    val store = newStore()
    try
      assert(plant(store, Ana, "m9-res-plant-1", uuid = U1).view.isDefined)
      val jobs = store.takeWork(Forest, 1, T1)
      val attempt = jobs.head.attempt
      assertEquals(settle(store, U1, attempt, SettleOutcome.Confirmed, now = T2),
        SettleReply.Settled(CreationPhase.Confirmed))
      val journalBefore = journalCountFor(store, ConvU1)
      val auditBefore = auditCountFor(store, ConvU1)

      // Scenario A: the owner releases (rev 2, Unowned); a DELAYED duplicate Confirmed
      // settle of the original dispatch arrives afterwards: Stale, NO resurrection.
      assertEquals(release(store, Ana, "m9-res-release", ConvU1, rev = 1L).reply,
        Reply.Released(2L))
      assertEquals(settle(store, U1, attempt, SettleOutcome.Confirmed, now = T3),
        SettleReply.Stale, "a delayed duplicate settle must be refused by the CAS guard")
      assertEquals(store.lookup(Ana, ConvU1).map(_.ownership), Some(Ownership.Unowned),
        "a replay must NEVER resurrect the creator's ownership")
      assertEquals(store.lookup(Ana, ConvU1).map(_.claimRev), Some(2L))

      // Scenario B: a teammate claims the released row (rev 3); the same delayed settle
      // still arrives: Stale, ownership stays the teammate's — NO re-claim to the creator.
      assertEquals(claim(store, Ben, "m9-res-reclaim", ConvU1, rev = 2L).reply,
        Reply.Claimed(3L))
      assertEquals(settle(store, U1, attempt, SettleOutcome.Confirmed, now = T3),
        SettleReply.Stale)
      assertEquals(settle(store, U1, attempt + 1, SettleOutcome.Confirmed, now = T3),
        SettleReply.Stale, "a never-assigned attempt token is Stale too")
      assertEquals(store.lookup(Ben, ConvU1).map(_.ownership), Some(Ownership.Owned(Ben)))
      assertEquals(store.lookup(Ben, ConvU1).map(_.claimRev), Some(3L))

      // Scenario C: delayed terminal settles AFTER confirmation are Stale (terminal phases).
      assertEquals(settle(store, U1, attempt, SettleOutcome.Failed("m9-late"), now = T3),
        SettleReply.Stale)
      assertEquals(settle(store, U1, attempt, SettleOutcome.Uncertain("m9-late"), now = T3),
        SettleReply.Stale)
      // The public projection moved ONLY through the real claim/release decisions: the
      // delayed settles added NO journal rows (create + release + claim = journalBefore + 2).
      assertEquals(journalCountFor(store, ConvU1), journalBefore + 2,
        "exactly create + release + claim journal rows — the delayed settles added NOTHING")
      // Audit gained exactly the release + teammate-claim rows; every Stale settle is
      // audited NOTHING (the CAS guard refuses before any state/audit change).
      assertEquals(auditCountFor(store, ConvU1), auditBefore + 2,
        "confirmed/planted before + released/claimed after; stale settles audit nothing")
    finally store.close()
  }

  // ------------------------------------------------------------------ 6. stale owner / revision

  test("stale owner/revision: a stale observed revision is refused with the fresh view, no effect") {
    val store = newStore()
    try
      assert(plant(store, Ana, "m9-stale-plant-1", uuid = U1).view.isDefined)
      val jobs = store.takeWork(Forest, 1, T1)
      assertEquals(settle(store, U1, jobs.head.attempt, SettleOutcome.Confirmed, now = T2),
        SettleReply.Settled(CreationPhase.Confirmed))
      val journalBefore = journalCountFor(store, ConvU1)

      // ben observes rev 0 (stale — the row is already at rev 1): Conflict carries the
      // FRESH authorized view (owner ana, rev 1) — never a mutation.
      val staleClaim = claim(store, Ben, "m9-stale-claim", ConvU1, rev = 0L)
      assertEquals(staleClaim.reply, Reply.Conflict(Ownership.Owned(Ana), 1L))
      assertEquals(staleClaim.revision, 1L, "the refusal discloses the FRESH revision, not the stale one")
      // A stale RELEASE is refused the same way (owner or not).
      assertEquals(release(store, Ana, "m9-stale-release", ConvU1, rev = 0L).reply,
        Reply.Conflict(Ownership.Owned(Ana), 1L))
      assertEquals(release(store, Ben, "m9-stale-release-ben", ConvU1, rev = 0L).reply,
        Reply.Conflict(Ownership.Owned(Ana), 1L))
      // NO public mutation from any stale refusal; ownership untouched.
      assertEquals(journalCountFor(store, ConvU1), journalBefore)
      assertEquals(store.lookup(Ana, ConvU1).map(_.ownership), Some(Ownership.Owned(Ana)))
      assertEquals(store.lookup(Ana, ConvU1).map(_.claimRev), Some(1L))
      // The stale decisions ARE audited (0-change rows) — audit is not the public projection.
      assertEquals(auditCount(store, "conflict", Some(ConvU1)), 3)
    finally store.close()
  }

  // ------------------------------------------------------------------ 7. delayed actions (M1 family)

  test("delayed actions: idempotent replay never double-applies; lost access replays Unavailable") {
    val store = newStore()
    try
      // ana claims the seeded free conversation at its seeded revision.
      val first = claim(store, Ana, "m9-delay-claim-1", SyntheticSeed.targetConv,
        rev = SyntheticSeed.targetRev)
      assertEquals(first.reply, Reply.Claimed(SyntheticSeed.targetRev + 1))
      assertEquals(first.replayed, false)
      val journalAfterFirst = journalCountFor(store, SyntheticSeed.targetConv)

      // A DELAYED duplicate of the SAME command (same id, same input) replays the recorded
      // outcome WITHOUT re-applying: no second journal row, revision unchanged.
      val replay = claim(store, Ana, "m9-delay-claim-1", SyntheticSeed.targetConv,
        rev = SyntheticSeed.targetRev)
      assertEquals(replay.reply, Reply.Claimed(SyntheticSeed.targetRev + 1))
      assertEquals(replay.replayed, true)
      assertEquals(journalCountFor(store, SyntheticSeed.targetConv), journalAfterFirst)
      assertEquals(store.lookup(Ana, SyntheticSeed.targetConv).map(_.claimRev),
        Some(SyntheticSeed.targetRev + 1))

      // A DIFFERENT intent under the same command id is a reuse violation.
      intercept[CommandIdReuse] {
        release(store, Ana, "m9-delay-claim-1", SyntheticSeed.targetConv,
          rev = SyntheticSeed.targetRev + 1)
      }

      // A stale observation AFTER the revision moved is refused with the fresh view.
      assertEquals(
        claim(store, Ben, "m9-delay-stale", SyntheticSeed.targetConv, rev = SyntheticSeed.targetRev).reply,
        Reply.Conflict(Ownership.Owned(Ana), SyntheticSeed.targetRev + 1))

      // ACCESS LOST after a decided command: the replay turns Unavailable (no revision leak)
      // — the recorded outcome is never replayed to an unauthorized actor.
      store.revokeGrant(Ana, Oak, StoreGrant.Read)
      val afterRevocation = claim(store, Ana, "m9-delay-claim-1", SyntheticSeed.targetConv,
        rev = SyntheticSeed.targetRev)
      assertEquals(afterRevocation.reply, Reply.Unavailable)
      assertEquals(afterRevocation.replayed, true)
      assertEquals(afterRevocation.revision, -1L, "an Unavailable replay must not leak the revision")
      // The ownership itself is untouched by the revocation (it is a durable row fact).
      assertEquals(store.lookup(Ben, SyntheticSeed.targetConv).map(_.ownership),
        Some(Ownership.Owned(Ana)))
    finally store.close()
  }

  // ------------------------------------------------------------------ 8. disconnect lifetime

  test("disconnect lifetime: ownership is NOT connection- or time-bound — no lease, no expiry") {
    val store = newStore()
    try
      assert(plant(store, Ana, "m9-disc-plant-1", uuid = U1).view.isDefined)
      val jobs = store.takeWork(Forest, 1, T1)
      assertEquals(settle(store, U1, jobs.head.attempt, SettleOutcome.Confirmed, now = T2),
        SettleReply.Settled(CreationPhase.Confirmed))

      // The creator "disconnects": ownership is a durable row fact with NO connection
      // binding — nothing to release, nothing to expire. A teammate reads meanwhile.
      assert(store.lookup(Ben, ConvU1).isDefined)
      assert(store.lookup(Rae, ConvU1).isDefined)

      // Time passes (a far-future clock on OTHER conversations) and more observer data
      // arrives: the creator's ownership is UNCHANGED — no lease, no expiry, no drift.
      assert(plant(store, Ben, "m9-disc-plant-2", uuid = U2).view.isDefined)
      val jobs2 = store.takeWork(Forest, 1, T3)
      assertEquals(settle(store, U2, jobs2.head.attempt, SettleOutcome.Confirmed, now = T3),
        SettleReply.Settled(CreationPhase.Confirmed))
      store.accept(Forest, List(
        canvasRootEvent(U1, "m9-disc-obs-root", 1700000005.0),
        agentEvent(U1, "m9-disc-agent", "m9-disc-obs-agent", 1700000006.0),
      ))
      // The creator reconnects: STILL the exclusive owner at rev 1.
      assertEquals(store.lookup(Ana, ConvU1).map(_.ownership), Some(Ownership.Owned(Ana)))
      assertEquals(store.lookup(Ana, ConvU1).map(_.claimRev), Some(1L))
      // An owner no-op claim at the current revision is Unchanged (rev 1) — the row neither
      // advances nor decays while the owner is merely away.
      assertEquals(claim(store, Ana, "m9-disc-unchanged", ConvU1, rev = 1L).reply,
        Reply.Unchanged(1L))
      assertEquals(store.lookup(Ana, ConvU1).map(_.claimRev), Some(1L))
      // The agent-node observation under ConvU1 changed NO ownership anywhere.
      assertEquals(store.lookup(Ben, ConvU2).map(_.ownership), Some(Ownership.Owned(Ben)))
      assertEquals(store.lookup(Ben, ConvU2).map(_.claimRev), Some(1L))
    finally store.close()
  }