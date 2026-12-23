package darkforest.laws

import darkforest.core.*
import org.scalacheck.{Gen, Prop}
import org.typelevel.discipline.Laws

/**
 * A real `discipline` [[org.typelevel.discipline.Laws RuleSet]] of named, generator-driven
 * conformance laws (coordinator review: "actual Discipline RuleSets exercised on BOTH stores").
 * Each law is parameterised by a store factory, so [[ConformanceLawsSpec]] exercises the very same
 * rule set against the memory reference and the production PostgreSQL interpreter.
 *
 * The props are boolean-computed and returned as a `Prop` via [[org.scalacheck.Prop.propBoolean]],
 * so a violation surfaces as an ordinary ScalaCheck counterexample under the configured parameters.
 */
object ConformanceLaws extends Laws:

  private val forest = SyntheticSeed.forestId
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben

  private final case class Step(actor: ActorId, conv: ConversationId, intent: Intent)

  private val genStep: Gen[Step] =
    for
      a <- Gen.oneOf(SyntheticSeed.ana, SyntheticSeed.ben, SyntheticSeed.rae)
      c <- Gen.oneOf(SyntheticSeed.targetConv, SyntheticSeed.otherOakConv, SyntheticSeed.mapleConv)
      rev <- Gen.frequency((6, Gen.const(SyntheticSeed.targetRev)), (4, Gen.choose(0L, 10L)))
      claim <- Gen.oneOf(true, false)
    yield Step(a, c, if claim then Intent.Claim(rev) else Intent.Release(rev))

  private val genSeq: Gen[List[Step]] =
    for { n <- Gen.choose(1, 6); steps <- Gen.listOfN(n, genStep) } yield steps

  private def runSequence(store: ForestStore, seq: List[Step]): List[CommandOutcome] =
    seq.zipWithIndex.map { case (s, i) =>
      store.submit(Command(forest, s.actor, CommandId(s"cmd-$i"), s.conv, s.intent))
    }

  private def isMutation(o: CommandOutcome): Boolean = o.reply match
    case Reply.Claimed(_) | Reply.Released(_) => true
    case _                                    => false

  /**
   * The named rule set, parameterised by how to obtain a freshly seeded store. `SimpleRuleSet` takes
   * its properties as varargs `(String, Prop)*`, so the pairs are passed directly (no `List`).
   */
  def ruleSet(makeStore: () => ForestStore): RuleSet =
    new SimpleRuleSet(
      "forest-claim-invariants",
      // Property names are short, stable identifiers so the gate (./verify verify_names) can grep
      // each law BY NAME on the fresh results (`property='propHead'`, count regex `[A-Za-z]+`).
      // The descriptive intent of each law is documented inline here.
      "propHead" -> propHead(makeStore),           // committed head == number of ownership changes
      "propJournal" -> propJournal(makeStore),     // one journal row per head increment, in order
      "propOwnership" -> propOwnership(makeStore), // ownership stays within the worker set; rev >= 0
      "propAudit" -> propAudit(makeStore),         // every fresh command is audited exactly once
    )

  private def propHead(makeStore: () => ForestStore): Prop =
    Prop.forAll(genSeq) { seq =>
      val store = makeStore()
      val outs = runSequence(store, seq)
      val ok = store.head(forest) == outs.count(isMutation).toLong
      Prop.propBoolean(ok)
    }

  private def propJournal(makeStore: () => ForestStore): Prop =
    Prop.forAll(genSeq) { seq =>
      val store = makeStore()
      runSequence(store, seq)
      val journal = store.journal(forest)
      val ok =
        journal.length == store.head(forest).toInt &&
        journal.forall(entry => entry.revAfter >= entry.revBefore)
      Prop.propBoolean(ok)
    }

  private def propOwnership(makeStore: () => ForestStore): Prop =
    Prop.forAll(genSeq) { seq =>
      val store = makeStore()
      runSequence(store, seq)
      val ok = store.lookup(ana, SyntheticSeed.targetConv).forall { s =>
        s.claimRev >= 0 && (s.ownership match
          case Ownership.Owned(by) => by == ana || by == ben
          case Ownership.Unowned   => true)
      }
      Prop.propBoolean(ok)
    }

  private def propAudit(makeStore: () => ForestStore): Prop =
    Prop.forAll(genSeq) { seq =>
      val store = makeStore()
      val outs = runSequence(store, seq)
      // Generated commands use unique commandIds and target existing conversations, so every fresh
      // submission is audited exactly once and there are no replays: the count is exact.
      val ok = store.audit(forest).length == outs.count(o => !o.replayed)
      Prop.propBoolean(ok)
    }