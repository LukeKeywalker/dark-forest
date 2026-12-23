package darkforest.laws

import darkforest.core.*
import darkforest.memory.MemoryStore
import darkforest.postgres.{PgStore, PgTestEnv, Seed}
import org.scalacheck.Test

/**
 * Exercises the [[ConformanceLaws]] discipline rule set against BOTH interpreters with explicit
 * ScalaCheck configuration (coordinator review: "report fixed seed/succeeded/discards"). The run
 * uses a FIXED initial seed so it is reproducible, and prints, per property and in aggregate, the
 * seed, the number of succeeded examples and the number of discards. ScalaCheck also reports its
 * RNG seed on any failure, so a counterexample stays reproducible. Every law must pass on the
 * memory reference and on PostgreSQL alike; a failure on either interpreter fails the run
 * (fail-closed, no skips, no filtered runs).
 */
class ConformanceLawsSpec extends munit.FunSuite:

  private val cfg = PgTestEnv.get

  /** Fixed initial seed: the discipline run is deterministic and auditable. */
  private val fixedSeed: Long = 20250101L

  private def parameters: Test.Parameters =
    Test.Parameters.default
      .withInitialSeed(fixedSeed) // fixed seed
      .withMinSuccessfulTests(30) // count
      .withMaxSize(30)
      .withMaxDiscardRatio(10f) // discards

  private def exercise(makeStore: () => ForestStore, kind: String): Unit =
    val ruleSet = ConformanceLaws.ruleSet(makeStore)
    val results = Test.checkProperties(parameters, ruleSet.all)
    assert(results.nonEmpty, s"[$kind] the discipline rule set produced no properties")

    // Report fixed seed / succeeded / discards for the gate audit (coordinator review).
    results.foreach { case (name, r) =>
      println(
        s"ConformanceLaws[$kind]: seed=$fixedSeed property='$name' " +
          s"passed=${r.passed} succeeded=${r.succeeded} discarded=${r.discarded}"
      )
    }
    val succeeded = results.count(_._2.passed)
    val discarded = results.map(_._2.discarded).sum
    println(
      s"ConformanceLaws[$kind]: seed=$fixedSeed properties=${results.length} " +
        s"succeeded=$succeeded discarded=$discarded"
    )

    results.foreach { case (name, r) =>
      assert(r.passed, s"[$kind discipline law] '$name' failed (seed=$fixedSeed): $r")
    }

  test("memory interpreter satisfies the discipline rule set") {
    exercise(() => MemoryStore(), "memory")
  }

  test("postgres interpreter satisfies the discipline rule set") {
    exercise(
      () =>
        val store = PgStore.create(cfg.url, cfg.user, cfg.password)
        Seed.seed(cfg.url, cfg.user, cfg.password)
        store,
      "postgres",
    )
  }