package darkforest.memory

import darkforest.core.*

/** Deterministic reference-interpreter tests over the M1 synthetic seed. */
class MemoryStoreSpec extends munit.FunSuite:

  private val forest = SyntheticSeed.forestId
  private val target = SyntheticSeed.targetConv
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben
  private val rae = SyntheticSeed.rae

  private def cmd(actor: ActorId, commandId: String, intent: Intent, conv: ConversationId = target): Command =
    Command(forest, actor, CommandId(commandId), conv, intent)

  test("seed: target is free at revision 7 and readable history exists for a reader") {
    val store = MemoryStore()
    val state = store.lookup(ana, target)
    assertEquals(state.map(_.claimRev), Some(7L))
    assertEquals(state.map(_.ownership), Some(Ownership.Unowned: Ownership))
    assertEquals(state.map(_.status), Some(ConversationStatus.Failed))
    assertEquals(store.history(rae, target, 10).map(_.length), Some(3))
  }

  test("lookup and history are unauthorized in a foreign workspace / without membership") {
    val store = MemoryStore()
    // rae has Read in oak, so can read the target; but nobody has maple membership.
    assertEquals(store.lookup(rae, SyntheticSeed.mapleConv), None)
    assertEquals(store.history(rae, SyntheticSeed.mapleConv, 5), None)
  }

  test("a fresh claim by a worker succeeds at rev 8 and is audited + journalled + heads") {
    val store = MemoryStore()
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
    val store = MemoryStore()
    // Ana and Ben both see the free conversation at revision 7; Ana wins and advances to 8.
    val first = store.submit(cmd(ana, "race-a", Intent.Claim(7)))
    assertEquals(first.reply, Reply.Claimed(8))
    // Ben's command still observed 7: it now Conflicts with the fresh authorized view.
    val stale = store.submit(cmd(ben, "race-b", Intent.Claim(7)))
    assertEquals(stale.reply, Reply.Conflict(Ownership.Owned(ana), 8))
    // A fresh attempt observing the current revision 8 is AlreadyClaimed, never a second win.
    val fresh = store.submit(cmd(ben, "race-c", Intent.Claim(8)))
    assertEquals(fresh.reply, Reply.AlreadyClaimed(ana, 8))
    assertEquals(store.lookup(ana, target).map(_.ownership), Some(Ownership.Owned(ana): Ownership))
    // Only the winning change advanced the head and journal.
    assertEquals(store.head(forest), 1L)
    assertEquals(store.journal(forest).length, 1)
  }

  test("idempotency: identical commandId+input replays the recorded outcome without re-applying") {
    val store = MemoryStore()
    val first = store.submit(cmd(ana, "idem", Intent.Claim(7)))
    val replay = store.submit(cmd(ana, "idem", Intent.Claim(7)))
    assertEquals(first.reply, Reply.Claimed(8))
    assertEquals(replay.reply, Reply.Claimed(8))
    assertEquals(replay.replayed, true)
    assertEquals(store.head(forest), 1L) // not double-applied
    assertEquals(store.journal(forest).length, 1)
    assertEquals(store.audit(forest).length, 1)
  }

  test("idempotency: reusing a commandId with different input is rejected, state untouched") {
    val store = MemoryStore()
    store.submit(cmd(ana, "reuse", Intent.Claim(7)))
    val before = store.lookup(ana, target)
    intercept[CommandIdReuse] {
      store.submit(cmd(ana, "reuse", Intent.Release(8)))
    }
    assertEquals(store.lookup(ana, target), before)
    assertEquals(store.head(forest), 1L)
  }

  test("owner release clears ownership and advances once; foreign release is refused") {
    val store = MemoryStore()
    store.submit(cmd(ana, "claim", Intent.Claim(7)))
    val foreign = store.submit(cmd(ben, "foreign-release", Intent.Release(8)))
    assertEquals(foreign.reply, Reply.NotOwner(8))
    val ownerRelease = store.submit(cmd(ana, "release", Intent.Release(8)))
    assertEquals(ownerRelease.reply, Reply.Released(9))
    assertEquals(store.lookup(ana, target).map(_.ownership), Some(Ownership.Unowned: Ownership))
    assertEquals(store.head(forest), 2L)
  }

  test("a read-only teammate cannot claim (Unauthorized) and changes nothing") {
    val store = MemoryStore()
    val out = store.submit(cmd(rae, "rae-claim", Intent.Claim(7)))
    assertEquals(out.reply, Reply.Unavailable)
    assertEquals(store.lookup(ana, target).map(_.claimRev), Some(7L))
    assertEquals(store.head(forest), 0L)
  }

  test("claiming a non-Failed conversation is Blocked; head untouched") {
    val store = MemoryStore()
    val out = store.submit(cmd(ana, "grow", Intent.Claim(0), SyntheticSeed.otherOakConv))
    assertEquals(out.reply, Reply.Blocked)
    assertEquals(store.head(forest), 0L)
  }

  test("stale observation after a concurrent claim is a Conflict with a fresh view") {
    val store = MemoryStore()
    store.submit(cmd(ana, "a", Intent.Claim(7))) // now owned at 8
    val stale = store.submit(cmd(ben, "b", Intent.Claim(7))) // ben still saw 7
    assertEquals(stale.reply, Reply.Conflict(Ownership.Owned(ana), 8))
  }

  test("refusal never leaks a hidden conversation's revision") {
    val hiddenTarget = SyntheticSeed.conversations.map {
      case c if c.id == target => c.copy(hidden = true)
      case c                   => c
    }
    val store = MemoryStore(initialConversations = hiddenTarget)
    val out = store.submit(cmd(ana, "hidden-claim", Intent.Claim(7)))
    assertEquals(out.reply, Reply.Unavailable)
    assertEquals(out.revision, -1L) // sentinel: no real revision disclosed
    assertEquals(store.head(forest), 0L)
  }