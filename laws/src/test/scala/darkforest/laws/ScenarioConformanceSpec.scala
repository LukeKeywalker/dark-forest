package darkforest.laws

import darkforest.core.*
import darkforest.memory.MemoryStore
import darkforest.postgres.{PgStore, PgTestEnv, Seed}
import java.sql.Types

/**
 * Named claim/release scenarios exercised against BOTH interpreters (contract §5): the memory
 * reference and the production PostgreSQL store must agree on every outcome. Each scenario
 * re-reads the persisted state after the command — the authorized [[ForestStore.lookup]] view
 * (owner + revision, confirming a successful claim independently of any audit/journal telemetry),
 * the idempotency [[Receipt]], the exact audit rows and the change journal — and checks that an
 * unrelated conversation's owner/revision is untouched.
 *
 * The ineligible-lifecycle case uses an explicit ARCHIVED fixture (not merely a growing one), and
 * the exhausted case uses a conversation parked at [[Decision.MaxClaimRev]].
 */
class ScenarioConformanceSpec extends munit.FunSuite:

  private val forest = SyntheticSeed.forestId
  private val target = SyntheticSeed.targetConv
  private val otherOak = SyntheticSeed.otherOakConv
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben
  private val rae = SyntheticSeed.rae
  private val seededRev = SyntheticSeed.targetRev // 7

  // Explicit ineligible + exhausted fixtures (added per store; not part of the shared seed).
  private val archivedConv = ConversationId("conv-oak-archived")
  private val archivedFixture = ConversationState(
    archivedConv, SyntheticSeed.oak, ConversationStatus.Failed,
    archived = true, hidden = false, ownership = Ownership.Unowned, claimRev = 0L)
  private val maxRevConv = ConversationId("conv-oak-maxrev")
  private val maxRevFixture = ConversationState(
    maxRevConv, SyntheticSeed.oak, ConversationStatus.Failed,
    archived = false, hidden = false, ownership = Ownership.Unowned, claimRev = Decision.MaxClaimRev)

  private def cmd(actor: ActorId, id: String, intent: Intent, conv: ConversationId = target): Command =
    Command(forest, actor, CommandId(id), conv, intent)

  private def insertConversationPostgres(c: ConversationState): Unit =
    val cfg = PgTestEnv.get
    Seed.exec(cfg.url, cfg.user, cfg.password,
      """INSERT INTO conversations
        | (conversation_id, forest_id, workspace_id, status, archived, hidden, owner_id, claim_rev)
        | VALUES (?, ?, ?, ?, ?, ?, ?, ?)""".stripMargin,
      ps =>
        ps.setString(1, c.id.value)
        ps.setString(2, SyntheticSeed.forestId.value)
        ps.setString(3, c.workspaceId.value)
        ps.setString(4, c.status.toString)
        ps.setBoolean(5, c.archived)
        ps.setBoolean(6, c.hidden)
        c.ownership match
          case Ownership.Owned(by) => ps.setString(7, by.value)
          case Ownership.Unowned   => ps.setNull(7, Types.VARCHAR)
        ps.setLong(8, c.claimRev))

  private def storeFor(kind: String, extra: List[ConversationState]): ForestStore =
    kind match
      case "memory" =>
        MemoryStore(initialConversations = SyntheticSeed.conversations ++ extra)
      case "postgres" =>
        val cfg = PgTestEnv.get
        val store = PgStore.create(cfg.url, cfg.user, cfg.password)
        Seed.seed(cfg.url, cfg.user, cfg.password)
        extra.foreach(insertConversationPostgres)
        store

  /** A scenario: a name, the extra fixtures it needs, and the assertions over a fresh store. */
  private final case class Scenario(name: String, extra: List[ConversationState], run: ForestStore => Unit)

  private val scenarios: List[Scenario] = List(
    Scenario(
      "fresh claim at the observed revision succeeds and is confirmed by lookup", Nil,
      store =>
        val out = store.submit(cmd(ana, "fresh", Intent.Claim(seededRev)))
        assertEquals(out.reply, Reply.Claimed(seededRev + 1): Reply)
        assertEquals(out.replayed, false)
        // Successful ownership confirmed independently of telemetry: the authorized read view.
        assertEquals(store.lookup(ana, target).map(_.ownership), Some(Ownership.Owned(ana): Ownership))
        assertEquals(store.lookup(ana, target).map(_.claimRev), Some(seededRev + 1))
        // Persisted receipt + exact audit + journal + head.
        assertEquals(store.receipt(ana, CommandId("fresh")).map(_.outcomeKind), Some("claimed"))
        assertEquals(store.audit(forest).map(_.outcomeKind), List("claimed"))
        assertEquals(store.journal(forest).map(_.op), List("claim"))
        assertEquals(store.head(forest), 1L)
        // Unrelated conversation in the same workspace is untouched.
        assertEquals(store.lookup(ana, otherOak).map(_.ownership), Some(Ownership.Unowned: Ownership))
        assertEquals(store.lookup(ana, otherOak).map(_.claimRev), Some(0L))),
    Scenario(
      "stale observed revision conflicts with the fresh authorized view", Nil,
      store =>
        store.submit(cmd(ana, "win", Intent.Claim(seededRev))) // ana -> 8
        val stale = store.submit(cmd(ben, "stale", Intent.Claim(seededRev))) // ben still saw 7
        assertEquals(stale.reply, Reply.Conflict(Ownership.Owned(ana), seededRev + 1): Reply)
        assertEquals(stale.replayed, false)
        assertEquals(store.lookup(ana, target).map(_.ownership), Some(Ownership.Owned(ana): Ownership))
        assertEquals(store.lookup(ana, target).map(_.claimRev), Some(seededRev + 1))
        assertEquals(store.audit(forest).map(_.outcomeKind), List("claimed", "conflict"))
        assertEquals(store.journal(forest).map(_.op), List("claim")) // only the win journalled
        assertEquals(store.head(forest), 1L)),
    Scenario(
      "ahead (future) observed revision conflicts without changing anything", Nil,
      store =>
        val out = store.submit(cmd(ben, "future", Intent.Claim(seededRev + 50)))
        assertEquals(out.reply, Reply.Conflict(Ownership.Unowned, seededRev): Reply)
        assertEquals(store.lookup(ana, target).map(_.ownership), Some(Ownership.Unowned: Ownership))
        assertEquals(store.lookup(ana, target).map(_.claimRev), Some(seededRev))
        assertEquals(store.audit(forest).map(_.outcomeKind), List("conflict"))
        assertEquals(store.journal(forest).length, 0)
        assertEquals(store.head(forest), 0L)),
    Scenario(
      "owner re-claim at the current revision is a no-op Unchanged", Nil,
      store =>
        store.submit(cmd(ana, "first", Intent.Claim(seededRev))) // ana -> 8
        val again = store.submit(cmd(ana, "again", Intent.Claim(seededRev + 1)))
        assertEquals(again.reply, Reply.Unchanged(seededRev + 1): Reply)
        assertEquals(again.replayed, false)
        assertEquals(store.lookup(ana, target).map(_.ownership), Some(Ownership.Owned(ana): Ownership))
        assertEquals(store.lookup(ana, target).map(_.claimRev), Some(seededRev + 1))
        assertEquals(store.audit(forest).map(_.outcomeKind), List("claimed", "unchanged"))
        assertEquals(store.journal(forest).length, 1) // no-op adds no journal row
        assertEquals(store.head(forest), 1L)),
    Scenario(
      "foreign claim while held is AlreadyClaimed (refused)", Nil,
      store =>
        store.submit(cmd(ana, "hold", Intent.Claim(seededRev))) // ana -> 8
        val foreign = store.submit(cmd(ben, "foreign", Intent.Claim(seededRev + 1)))
        assertEquals(foreign.reply, Reply.AlreadyClaimed(ana, seededRev + 1): Reply)
        assertEquals(store.lookup(ana, target).map(_.ownership), Some(Ownership.Owned(ana): Ownership))
        assertEquals(store.audit(forest).map(_.outcomeKind), List("claimed", "alreadyClaimed"))
        assertEquals(store.journal(forest).length, 1)
        assertEquals(store.head(forest), 1L)),
    Scenario(
      "read-only actor is refused Unavailable and leaks no revision", Nil,
      store =>
        val out = store.submit(cmd(rae, "readonly", Intent.Claim(seededRev)))
        assertEquals(out.reply, Reply.Unavailable: Reply)
        assertEquals(out.revision, -1L) // sentinel: no real revision disclosed
        assertEquals(store.lookup(ana, target).map(_.claimRev), Some(seededRev))
        assertEquals(store.audit(forest).map(_.outcomeKind), List("unavailable"))
        assertEquals(store.head(forest), 0L)),
    Scenario(
      "claim at the maximum revision is RevisionExhausted (no wrap, no change)",
      List(maxRevFixture),
      store =>
        val out = store.submit(cmd(ana, "exhaust", Intent.Claim(Decision.MaxClaimRev), maxRevConv))
        assertEquals(out.reply, Reply.RevisionExhausted(Decision.MaxClaimRev): Reply)
        assertEquals(store.lookup(ana, maxRevConv).map(_.ownership), Some(Ownership.Unowned: Ownership))
        assertEquals(store.lookup(ana, maxRevConv).map(_.claimRev), Some(Decision.MaxClaimRev))
        assertEquals(store.audit(forest).map(_.outcomeKind), List("revisionExhausted"))
        assertEquals(store.head(forest), 0L)),
    Scenario(
      "an explicitly archived conversation is Blocked as ineligible",
      List(archivedFixture),
      store =>
        val out = store.submit(cmd(ana, "archived", Intent.Claim(0L), archivedConv))
        assertEquals(out.reply, Reply.Blocked: Reply)
        assertEquals(store.lookup(ana, archivedConv).map(_.ownership), Some(Ownership.Unowned: Ownership))
        assertEquals(store.audit(forest).map(_.outcomeKind), List("blocked"))
        assertEquals(store.head(forest), 0L)),
    Scenario(
      "claim, release, re-claim changes ownership back to the original actor", Nil,
      store =>
        store.submit(cmd(ana, "c1", Intent.Claim(seededRev)))        // ana -> 8
        store.submit(cmd(ana, "r1", Intent.Release(seededRev + 1)))  // release -> 9, unowned
        val back = store.submit(cmd(ana, "c2", Intent.Claim(seededRev + 2))) // ana -> 10
        assertEquals(back.reply, Reply.Claimed(seededRev + 3): Reply)
        assertEquals(store.lookup(ana, target).map(_.ownership), Some(Ownership.Owned(ana): Ownership))
        assertEquals(store.lookup(ana, target).map(_.claimRev), Some(seededRev + 3))
        assertEquals(store.audit(forest).map(_.outcomeKind), List("claimed", "released", "claimed"))
        assertEquals(store.journal(forest).map(_.op), List("claim", "release", "claim"))
        assertEquals(store.head(forest), 3L)),
    Scenario(
      "idempotent replay returns the recorded outcome; a reused commandId with new input is refused", Nil,
      store =>
        val c = cmd(ana, "idem", Intent.Claim(seededRev))
        val first = store.submit(c)
        assertEquals(first.reply, Reply.Claimed(seededRev + 1): Reply)
        assertEquals(first.replayed, false)
        // The identical command replays the recorded outcome without re-applying it.
        val replay = store.submit(c)
        assertEquals(replay.reply, Reply.Claimed(seededRev + 1): Reply)
        assertEquals(replay.replayed, true)
        // The receipt records the outcome; the replay adds no extra audit/journal/head.
        assertEquals(store.receipt(ana, CommandId("idem")).map(_.outcomeKind), Some("claimed"))
        assertEquals(store.audit(forest).map(_.outcomeKind), List("claimed"))
        assertEquals(store.journal(forest).map(_.op), List("claim"))
        assertEquals(store.head(forest), 1L)
        // Reusing the commandId with DIFFERENT input is an idempotency violation; nothing changes.
        intercept[CommandIdReuse](store.submit(cmd(ana, "idem", Intent.Release(seededRev + 1))))
        assertEquals(store.lookup(ana, target).map(_.ownership), Some(Ownership.Owned(ana): Ownership))
        assertEquals(store.head(forest), 1L)),
    Scenario(
      "concurrent same-command submissions serialise to one fresh win and one replay", Nil,
      store =>
        val c = cmd(ana, "race", Intent.Claim(seededRev))
        val results = scala.collection.mutable.Queue.empty[CommandOutcome]
        val workers = (1 to 2).map { _ =>
          val t = new Thread(() => { val out = store.submit(c); results.synchronized { results.enqueue(out) }; () })
          t.start()
          t
        }
        workers.foreach(_.join())
        val outs = results.synchronized(results.toList)
        assertEquals(outs.length, 2)
        assert(outs.forall(o => o.reply == Reply.Claimed(seededRev + 1)))
        // The advisory/row lock admits exactly one fresh execution; the other is a receipt replay.
        assertEquals(outs.count(o => o.replayed), 1)
        assertEquals(store.head(forest), 1L)
        assertEquals(store.audit(forest).map(_.outcomeKind), List("claimed"))),
  )

  List("memory", "postgres").foreach { kind =>
    scenarios.foreach { scenario =>
      test(s"[$kind] ${scenario.name}") {
        val store = storeFor(kind, scenario.extra)
        scenario.run(store)
      }
    }
  }

  // Revoked-grant conformance is PostgreSQL-specific (it revokes a COMMITTED grant via SQL; the
  // memory reference fixes memberships at construction). The revoke runs in its own committed
  // transaction before the replayed command, serialising it against the grant change exactly the
  // way the store locks grant rows against revocation. No pre-existing resource is deleted here
  // beyond the targeted membership_grants rows for the one actor/workspace under test.
  test("[postgres] revoked grant: replay re-authorises against current access — no recorded outcome, no claim, no revision leak") {
    val cfg = PgTestEnv.get
    val store = PgStore.create(cfg.url, cfg.user, cfg.password)
    Seed.seed(cfg.url, cfg.user, cfg.password)
    try
      // ben holds Read+Claim+Plant on oak and claims the target while granted.
      val granted = store.submit(cmd(ben, "granted", Intent.Claim(seededRev)))
      assertEquals(granted.reply, Reply.Claimed(seededRev + 1): Reply)
      assertEquals(granted.replayed, false)
      // Revoke ALL of ben's oak grants in its own committed transaction (serialised before the replay).
      Seed.exec(cfg.url, cfg.user, cfg.password,
        "DELETE FROM membership_grants WHERE forest_id = ? AND actor_id = ? AND workspace_id = ?",
        ps =>
          ps.setString(1, forest.value)
          ps.setString(2, ben.value)
          ps.setString(3, SyntheticSeed.oak.value))
      // Replaying the SAME command after revocation must NOT return the recorded Claimed: the replay
      // is re-authorised against CURRENT access, so ben is refused and the real revision is not leaked.
      val replay = store.submit(cmd(ben, "granted", Intent.Claim(seededRev)))
      assertEquals(replay.reply, Reply.Unavailable: Reply)
      assertEquals(replay.replayed, true)
      assertEquals(replay.revision, -1L) // sentinel: a revoked actor learns no revision
      // Ownership is unchanged (still ben's at rev+1), confirmed by a still-authorized reader (ana).
      assertEquals(store.lookup(ana, target).map(_.ownership), Some(Ownership.Owned(ben): Ownership))
      assertEquals(store.lookup(ana, target).map(_.claimRev), Some(seededRev + 1))
      // The revocation and the refused replay added no new claim to the journal/head.
      assertEquals(store.journal(forest).map(_.op), List("claim"))
      assertEquals(store.head(forest), 1L)
      // The independent receipt lookup re-authorises against CURRENT access: ben (grant revoked)
      // learns nothing — his recorded outcome is not surfaced even though the receipt row exists.
      assert(store.receipt(ben, CommandId("granted")).isEmpty)
      // Receipts are per-actor: an unrelated actor reads no receipt for the same commandId.
      assert(store.receipt(rae, CommandId("granted")).isEmpty)
    finally store.close()
  }