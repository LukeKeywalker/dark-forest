package darkforest.postgres

import darkforest.core.*
import java.util.concurrent.CountDownLatch

/**
 * Real PostgreSQL interpreter tests over the M1 synthetic seed (contract.md §5). Mirrors the
 * memory interpreter's deterministic scenarios against the production JDBC store, and adds the
 * concurrency guarantees the coordinator review requires: same-command idempotency under
 * concurrent submission (advisory-lock serialisation) and no revision leak on refusal.
 *
 * Requires the isolated lifecycle to be running (`./verify laws` or `tools/engine/pg-lifecycle.sh
 * start`); connection settings come from [[darkforest.postgres.PgTestEnv]].
 */
class PgStoreSpec extends munit.FunSuite:

  private val cfg = PgTestEnv.get
  private val forest = SyntheticSeed.forestId
  private val target = SyntheticSeed.targetConv
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben
  private val rae = SyntheticSeed.rae

  /** Fresh migrated + seeded store. Seed fully resets mutable state, so tests are independent. */
  private def freshStore(): PgStore =
    val store = PgStore.create(cfg.url, cfg.user, cfg.password)
    Seed.seed(cfg.url, cfg.user, cfg.password)
    store

  private def cmd(actor: ActorId, commandId: String, intent: Intent, conv: ConversationId = target): Command =
    Command(forest, actor, CommandId(commandId), conv, intent)

  test("migration + seed: target is free at revision 7, Failed, with readable history for a reader") {
    val store = freshStore()
    val state = store.lookup(ana, target)
    assertEquals(state.map(_.claimRev), Some(7L))
    assertEquals(state.map(_.ownership), Some(Ownership.Unowned: Ownership))
    assertEquals(state.map(_.status), Some(ConversationStatus.Failed))
    assertEquals(store.history(rae, target, 10).map(_.length), Some(3))
  }

  test("lookup and history are unauthorized in a foreign workspace / without membership") {
    val store = freshStore()
    // rae has Read in oak (can read the target) but NO membership in maple.
    assertEquals(store.lookup(rae, SyntheticSeed.mapleConv), None)
    assertEquals(store.history(rae, SyntheticSeed.mapleConv, 5), None)
  }

  test("a fresh claim by a worker succeeds at rev 8 and is audited + journalled + heads") {
    val store = freshStore()
    val out = store.submit(cmd(ana, "c1", Intent.Claim(7)))
    assertEquals(out.reply, Reply.Claimed(8))
    assertEquals(out.replayed, false)
    assertEquals(out.revision, 8L)
    assertEquals(store.lookup(ana, target).map(_.ownership), Some(Ownership.Owned(ana): Ownership))
    assertEquals(store.audit(forest).map(_.outcomeKind), List("claimed"))
    assertEquals(store.journal(forest).map(_.op), List("claim"))
    assertEquals(store.head(forest), 1L)
  }

  test("race (plan §3): one wins, the stale contender Conflicts, a fresh attempt is AlreadyClaimed") {
    val store = freshStore()
    val first = store.submit(cmd(ana, "race-a", Intent.Claim(7)))
    assertEquals(first.reply, Reply.Claimed(8))
    val stale = store.submit(cmd(ben, "race-b", Intent.Claim(7)))
    assertEquals(stale.reply, Reply.Conflict(Ownership.Owned(ana), 8))
    val fresh = store.submit(cmd(ben, "race-c", Intent.Claim(8)))
    assertEquals(fresh.reply, Reply.AlreadyClaimed(ana, 8))
    assertEquals(store.lookup(ana, target).map(_.ownership), Some(Ownership.Owned(ana): Ownership))
    assertEquals(store.head(forest), 1L)
    assertEquals(store.journal(forest).length, 1)
  }

  test("idempotency: identical commandId+input replays the recorded outcome without re-applying") {
    val store = freshStore()
    val first = store.submit(cmd(ana, "idem", Intent.Claim(7)))
    val replay = store.submit(cmd(ana, "idem", Intent.Claim(7)))
    assertEquals(first.reply, Reply.Claimed(8))
    assertEquals(replay.reply, Reply.Claimed(8))
    assertEquals(replay.replayed, true)
    assertEquals(store.head(forest), 1L)
    assertEquals(store.journal(forest).length, 1)
    assertEquals(store.audit(forest).length, 1)
  }

  test("idempotency: reusing a commandId with different input is rejected, state untouched") {
    val store = freshStore()
    store.submit(cmd(ana, "reuse", Intent.Claim(7)))
    val before = store.lookup(ana, target)
    intercept[CommandIdReuse] {
      store.submit(cmd(ana, "reuse", Intent.Release(8)))
    }
    assertEquals(store.lookup(ana, target), before)
    assertEquals(store.head(forest), 1L)
  }

  test("owner release clears ownership and advances once; foreign release is refused") {
    val store = freshStore()
    store.submit(cmd(ana, "claim", Intent.Claim(7)))
    val foreign = store.submit(cmd(ben, "foreign-release", Intent.Release(8)))
    assertEquals(foreign.reply, Reply.NotOwner(8))
    val ownerRelease = store.submit(cmd(ana, "release", Intent.Release(8)))
    assertEquals(ownerRelease.reply, Reply.Released(9))
    assertEquals(store.lookup(ana, target).map(_.ownership), Some(Ownership.Unowned: Ownership))
    assertEquals(store.head(forest), 2L)
  }

  test("a read-only teammate cannot claim (Unauthorized) and changes nothing") {
    val store = freshStore()
    val out = store.submit(cmd(rae, "rae-claim", Intent.Claim(7)))
    assertEquals(out.reply, Reply.Unavailable)
    assertEquals(store.lookup(ana, target).map(_.claimRev), Some(7L))
    assertEquals(store.head(forest), 0L)
  }

  test("claiming a non-Failed conversation is Blocked; head untouched") {
    val store = freshStore()
    val out = store.submit(cmd(ana, "grow", Intent.Claim(0), SyntheticSeed.otherOakConv))
    assertEquals(out.reply, Reply.Blocked)
    assertEquals(store.head(forest), 0L)
  }

  test("a cross-forest command cannot target a conversation in another forest") {
    val store = freshStore()
    // maple conversation exists but nobody has maple membership; also wrong-forest scoping applies.
    val out = store.submit(Command(forest, ana, CommandId("x"), SyntheticSeed.mapleConv, Intent.Claim(0)))
    // maple is Failed and ana has no maple membership -> Unauthorized, not a leak of maple state.
    assertEquals(out.reply, Reply.Unavailable)
    assertEquals(store.head(forest), 0L)
  }

  test("concurrent same-command submissions execute exactly once (advisory-lock serialisation)") {
    val store = freshStore()
    val command = cmd(ana, "conc", Intent.Claim(7))
    val threads = 4
    val start = new CountDownLatch(1)
    val replies = new java.util.concurrent.ConcurrentLinkedQueue[CommandOutcome]()
    val workers = (1 to threads).toList.map { _ =>
      val runnable: Runnable = () =>
        start.await()
        replies.add(store.submit(command))
        ()
      val t = new Thread(runnable)
      t.start()
      t
    }
    start.countDown()
    workers.foreach(_.join())
    val buf = List.newBuilder[CommandOutcome]
    replies.forEach(o => buf += o)
    val outs = buf.result()
    assertEquals(outs.length, threads)
    // Every submission observes the single winning outcome; none re-applies the change.
    outs.foreach(o => assertEquals(o.reply, Reply.Claimed(8): Reply))
    assertEquals(store.head(forest), 1L)
    assertEquals(store.journal(forest).length, 1)
    assertEquals(store.audit(forest).length, 1)
    // Exactly one submission was the fresh execution; the rest are replays.
    assertEquals(outs.count(!_.replayed), 1)
  }

  test("refusal never leaks a hidden conversation's revision") {
    val store = freshStore()
    // Hide the target directly, then an outsider's claim must not reveal its revision.
    Seed.exec(cfg.url, cfg.user, cfg.password, "UPDATE conversations SET hidden = TRUE WHERE conversation_id = ?",
      ps => ps.setString(1, target.value))
    val out = store.submit(cmd(ana, "hidden-claim", Intent.Claim(7)))
    assertEquals(out.reply, Reply.Unavailable)
    assertEquals(out.revision, -1L) // sentinel: no real revision disclosed
  }