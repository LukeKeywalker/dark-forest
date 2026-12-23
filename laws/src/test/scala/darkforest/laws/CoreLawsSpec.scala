package darkforest.laws

import darkforest.core.*
import org.scalacheck.{Arbitrary, Gen, Prop}

/**
 * Named laws over the pure decision surface and the idempotency receipts (contract §5), run with
 * ScalaCheck via munit. These complement the store-level [[ConformanceSpec]]: they pin the
 * properties every interpreter and the proof harness rely on —
 *
 *   - receipt capture/reconstruct round-trips every decided reply (idempotent replay depends on it),
 *   - only [[Reply.Claimed]]/[[Reply.Released]] mutate; every refusal/no-op is [[Effect.NoChange]],
 *   - a mutating reply advances the revision by exactly one,
 *   - an unauthorized actor never observes a mutation or an owner identity.
 *
 * `discipline-core` is wired into the test stack for typeclass-law extension; the named laws here
 * are expressed as ScalaCheck properties.
 */
class CoreLawsSpec extends munit.ScalaCheckSuite:

  private val genActorId: Gen[ActorId] = Gen.oneOf("ana", "ben", "rae", "zed").map(ActorId.apply)
  private val genRev: Gen[Long] = Gen.choose(0L, 100000L)

  private val genStatus: Gen[ConversationStatus] =
    Gen.oneOf(ConversationStatus.values.toSeq)

  private val genOwnership: Gen[Ownership] =
    Gen.frequency(
      (3, genActorId.map(a => Ownership.Owned(a): Ownership)),
      (1, Gen.const(Ownership.Unowned: Ownership)),
    )

  private val genEligibility: Gen[Eligibility] =
    Gen.oneOf(Eligibility.values.toSeq)

  private val genIntent: Gen[Intent] =
    Gen.frequency(
      (1, genRev.map(r => Intent.Claim(r): Intent)),
      (1, genRev.map(r => Intent.Release(r): Intent)),
    )

  private val genState: Gen[ConversationState] =
    for
      id <- Gen.oneOf(SyntheticSeed.conversations.map(_.id))
      ws <- Gen.oneOf(SyntheticSeed.oak, SyntheticSeed.maple)
      status <- genStatus
      archived <- Arbitrary.arbitrary[Boolean]
      hidden <- Arbitrary.arbitrary[Boolean]
      ownership <- genOwnership
      rev <- genRev
    yield ConversationState(id, ws, status, archived, hidden, ownership, rev)

  private val genReply: Gen[Reply] =
    Gen.frequency(
      (1, Gen.const(Reply.Unavailable: Reply)),
      (1, Gen.const(Reply.Blocked: Reply)),
      (1, (for { o <- genOwnership; r <- genRev } yield Reply.Conflict(o, r): Reply)),
      (1, (genRev.map(r => Reply.Unchanged(r): Reply))),
      (1, (for { a <- genActorId; r <- genRev } yield Reply.AlreadyClaimed(a, r): Reply)),
      (1, (genRev.map(r => Reply.NotOwner(r): Reply))),
      (1, (genRev.map(r => Reply.RevisionExhausted(r): Reply))),
      (1, (genRev.map(r => Reply.Claimed(r): Reply))),
      (1, (genRev.map(r => Reply.Released(r): Reply))),
    )

  /** A bundled decision input so the laws stay single-parameter (ScalaCheck-friendly). */
  private final case class Input(
      state: ConversationState,
      actor: ActorId,
      eligibility: Eligibility,
      intent: Intent,
  )

  private val genInput: Gen[Input] =
    for
      s <- genState
      a <- genActorId
      e <- genEligibility
      i <- genIntent
    yield Input(s, a, e, i)

  private given arbReply: Arbitrary[Reply] = Arbitrary(genReply)
  private given arbInput: Arbitrary[Input] = Arbitrary(genInput)

  property("receipt capture/reconstruct round-trips every decided reply") {
    Prop.forAll { (reply: Reply) =>
      val receipt = Receipt.from(CommandId("cmd"), "fingerprint", reply)
      assertEquals(Receipt.toReply(receipt), reply)
      assertEquals(receipt.outcomeKind, ReplyKind.of(reply))
      Prop.passed
    }
  }

  property("only Claimed/Released mutate; every refusal and no-op is NoChange") {
    Prop.forAll { (input: Input) =>
      val reply = Decision.decide(input.state, input.actor, input.eligibility, input.intent)
      val effect = Decision.effect(reply)
      val mutating = reply match
        case Reply.Claimed(_) | Reply.Released(_) => true
        case _                                    => false
      assertEquals(effect != Effect.NoChange, mutating)
      Prop.passed
    }
  }

  property("a mutating reply advances the revision by exactly one") {
    Prop.forAll { (input: Input) =>
      Decision.decide(input.state, input.actor, input.eligibility, input.intent) match
        case Reply.Claimed(rev)  => assertEquals(rev, input.state.claimRev + 1)
        case Reply.Released(rev) => assertEquals(rev, input.state.claimRev + 1)
        case _                   => ()
      Prop.passed
    }
  }

  property("an unauthorized actor never observes a mutation or an owner identity") {
    Prop.forAll { (input: Input) =>
      val reply = Decision.decide(input.state, input.actor, Eligibility.Unauthorized, input.intent)
      assertEquals(reply, Reply.Unavailable: Reply)
      assertEquals(Decision.effect(reply), Effect.NoChange: Effect)
      assertEquals(ReplyKind.observedOwner(reply), None)
      Prop.passed
    }
  }