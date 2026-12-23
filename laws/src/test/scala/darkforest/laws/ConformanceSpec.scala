package darkforest.laws

import darkforest.core.*
import darkforest.memory.MemoryStore
import darkforest.postgres.{PgStore, PgTestEnv, Seed}
import org.scalacheck.{Gen, Prop}

/**
 * Named conformance properties (rewrite plan §3: "Test every interpreter independently"; contract
 * §5). The two interpreters — the deterministic memory reference and the production PostgreSQL
 * store — must reach byte-identical decisions on arbitrary command sequences, and both must
 * preserve the invariant set (single owner, head == committed changes, journal/audit alignment,
 * idempotent replay). Random sequences are generated with ScalaCheck; the PostgreSQL side is
 * re-seeded per example so examples are independent.
 */
class ConformanceSpec extends munit.ScalaCheckSuite:

  private val cfg = PgTestEnv.get
  private val forest = SyntheticSeed.forestId
  private val target = SyntheticSeed.targetConv
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben
  private val rae = SyntheticSeed.rae

  /** Final observable summary of a store after a sequence, for cross-interpreter comparison. */
  private final case class Summary(
      head: Long,
      journalOps: List[String],
      auditKinds: List[String],
      targetOwnership: Ownership,
      targetRev: Long,
  )

  private def outcomeKey(o: CommandOutcome): (Reply, Long, Boolean) = (o.reply, o.revision, o.replayed)

  /** True when a reply commits an ownership change (the only mutating replies). */
  private def isOwnershipChange(o: CommandOutcome): Boolean = o.reply match
    case Reply.Claimed(_) | Reply.Released(_) => true
    case _                                    => false

  private def summaryOf(store: ForestStore): Summary =
    Summary(
      head = store.head(forest),
      journalOps = store.journal(forest).map(_.op),
      auditKinds = store.audit(forest).map(_.outcomeKind),
      targetOwnership = store.lookup(ana, target).map(_.ownership).getOrElse(Ownership.Unowned),
      targetRev = store.lookup(ana, target).map(_.claimRev).getOrElse(-1L),
    )

  private def freshMemory(): ForestStore = MemoryStore()

  private def freshPostgres(): ForestStore =
    val store = PgStore.create(cfg.url, cfg.user, cfg.password)
    Seed.seed(cfg.url, cfg.user, cfg.password)
    store

  private def runSequence(store: ForestStore, steps: List[Step]): List[CommandOutcome] =
    steps.zipWithIndex.map { case (s, i) =>
      store.submit(Command(forest, s.actor, CommandId(s"cmd-$i"), s.conv, s.intent))
    }

  // ---- generators ------------------------------------------------------------

  private final case class Step(actor: ActorId, conv: ConversationId, intent: Intent)

  private val genActor: Gen[ActorId] = Gen.oneOf(ana, ben, rae)
  private val genConv: Gen[ConversationId] =
    Gen.oneOf(target, SyntheticSeed.otherOakConv, SyntheticSeed.mapleConv)
  private val genIntent: Gen[Intent] =
    for
      rev <- Gen.frequency((6, Gen.const(7L)), (4, Gen.choose(0L, 10L))) // bias toward the seeded rev
      claim <- Gen.oneOf(true, false)
    yield if claim then Intent.Claim(rev) else Intent.Release(rev)
  private val genStep: Gen[Step] = for { a <- genActor; c <- genConv; i <- genIntent } yield Step(a, c, i)
  private val genSteps: Gen[List[Step]] =
    for { n <- Gen.choose(1, 6); steps <- Gen.listOfN(n, genStep) } yield steps

  // ---- named properties ------------------------------------------------------

  property("memory and postgres reach identical outcomes on arbitrary command sequences") {
    Prop.forAll(genSteps) { steps =>
      val mem = freshMemory()
      val pg = freshPostgres()
      val memOut = runSequence(mem, steps)
      val pgOut = runSequence(pg, steps)
      assertEquals(pgOut.map(outcomeKey), memOut.map(outcomeKey))
      assertEquals(summaryOf(pg), summaryOf(mem))
      Prop.passed
    }
  }

  property("the committed head equals the number of accepted ownership changes") {
    Prop.forAll(genSteps) { steps =>
      val store = freshMemory()
      val outs = runSequence(store, steps)
      val changes = outs.count(isOwnershipChange)
      assertEquals(store.head(forest), changes.toLong)
      Prop.passed
    }
  }

  property("the change journal has exactly one row per head increment, in commit order") {
    Prop.forAll(genSteps) { steps =>
      val store = freshMemory()
      runSequence(store, steps)
      val journal = store.journal(forest)
      assertEquals(journal.length, store.head(forest).toInt)
      journal.foreach(entry => assert(entry.revAfter >= entry.revBefore, s"journal went backwards: $entry"))
      Prop.passed
    }
  }

  property("every fresh decided command is audited exactly once; replays are not re-audited") {
    Prop.forAll(genSteps) { steps =>
      val store = freshMemory()
      val outs = runSequence(store, steps)
      val fresh = outs.count(!_.replayed)
      // Every generated command targets an existing seeded conversation, so each fresh (non-replay)
      // submission is audited exactly once and replays add no audit row: the count is exact.
      assertEquals(store.audit(forest).length, fresh)
      assertEquals(store.head(forest), outs.count(isOwnershipChange).toLong)
      Prop.passed
    }
  }

  property("a conversation never has two owners; ownership stays within the worker set") {
    Prop.forAll(genSteps) { steps =>
      val store = freshMemory()
      runSequence(store, steps)
      val state = store.lookup(ana, target)
      state.foreach { s =>
        assert(s.claimRev >= 0, s"negative revision leaked: $s")
        s.ownership match
          case Ownership.Owned(by) => assert(by == ana || by == ben, s"unexpected owner $by")
          case Ownership.Unowned   => ()
      }
      Prop.passed
    }
  }

  property("replaying an identical command is a no-op replay; reusing its id with new input is refused") {
    Prop.forAll(genSteps) { steps =>
      val store = freshMemory()
      val first = steps.head
      val cmdA = Command(forest, first.actor, CommandId("dup"), first.conv, first.intent)
      val a1 = store.submit(cmdA)
      val headAfterFirst = store.head(forest)
      val a2 = store.submit(cmdA) // identical replay
      assertEquals(a2.reply, a1.reply)
      assertEquals(a2.replayed, true)
      assertEquals(store.head(forest), headAfterFirst) // not re-applied
      // Reusing the id with different input must be refused and leave state untouched.
      val differentIntent = first.intent match
        case Intent.Claim(rev)   => Intent.Release(rev)
        case Intent.Release(rev) => Intent.Claim(rev)
      intercept[CommandIdReuse] {
        store.submit(Command(forest, first.actor, CommandId("dup"), first.conv, differentIntent))
      }
      assertEquals(store.head(forest), headAfterFirst)
      Prop.passed
    }
  }