package darkforest.server

import munit.FunSuite
import cats.effect.unsafe.implicits.global
import scala.concurrent.duration.{FiniteDuration, MILLISECONDS}
import scala.jdk.CollectionConverters.*

/**
 * M5 ISOLATED DEMO binding/allowlist units (server/m5-demo.md §2/§3.4) — worker L1.
 * The strict subprotocol grammar, the bounded in-memory registry semantics (issue /
 * resolve / mandatory expiry / capacity eviction / tab independence) and the exact
 * account allowlist. Synthetic-only; no server, no network.
 */
class DemoBindingsSpec extends FunSuite:

  test("allowlist is exact and case-sensitive; no normalization, no injection surface") {
    assertEquals(DemoAccounts.resolve("ana").map(_.actor.value), Some("ana"))
    assertEquals(DemoAccounts.resolve("ben").map(_.actor.value), Some("ben"))
    assertEquals(DemoAccounts.resolve("rae").map(_.actor.value), Some("rae"))
    for bad <- List("ANA", "Ana", " ana", "ana ", "root", "", "ana\n", "aa") do
      assertEquals(DemoAccounts.resolve(bad), None, s"$bad must not resolve")
    // The three choices are the ONLY account values; actors match the SyntheticSeed.
    assertEquals(DemoAccounts.All.map(_.choice).sorted, List("ana", "ben", "rae"))
    assertEquals(
      DemoAccounts.Ana.actor,
      darkforest.core.SyntheticSeed.ana,
    )
    assertEquals(DemoAccounts.Rae.actor, darkforest.core.SyntheticSeed.rae)
  }

  test("subprotocol grammar: dfdemo- + 32 lowercase hex, STRICT") {
    val valid = "dfdemo-" + ("0123456789abcdef" * 2)
    assertEquals(DemoBinding.parseSubprotocol(valid), Some("0123456789abcdef" * 2))
    for bad <- List(
        "0123456789abcdef0123456789abcdef", // no prefix
        "dfdemo-0123456789ABCDEF0123456789ABCDEF", // upper-case
        "dfdemo-0123456789abcde", // short
        "dfdemo-0123456789abcdef0123456789abcdef0", // long
        "dfdemo-", // empty body
        "dfdemo-0123456789abcdeg0123456789abcdef", // non-hex
        "demo-0123456789abcdef0123456789abcdef", // foreign prefix
        "DFDEMO-0123456789abcdef0123456789abcdef", // case-folded prefix
        "", // empty
        "dfdemo-0123456789abcdef0123456789abcde ", // trailing space
      ) do
        assertEquals(DemoBinding.parseSubprotocol(bad), None, s"$bad must be malformed")
  }

  test("issued tokens always match the strict grammar (namespace + bound length)") {
    val registry = new DemoBindingRegistry()
    for account <- DemoAccounts.All do
      val binding = registry.issue(account).unsafeRunSync()
      assertEquals(DemoBinding.parseSubprotocol(binding.rawToken).map(_ => ()), Some(()))
      assertEquals(binding.account, account)
      assert(binding.expiresAt.isAfter(java.time.Instant.now()), "mandatory expiry")
      assertEquals(binding.ttlSecondsRemaining > 0, true)
  }

  test("registry: resolve round-trips; unknown tokens are None (fail closed)") {
    val registry = new DemoBindingRegistry()
    val ana = registry.issue(DemoAccounts.Ana).unsafeRunSync()
    assertEquals(registry.resolve(ana.rawToken).unsafeRunSync().map(_.account), Some(DemoAccounts.Ana))
    // Well-formed but never issued.
    assertEquals(registry.resolve("dfdemo-" + ("a" * 32)).unsafeRunSync(), None)
    // Malformed / oversized / empty.
    assertEquals(registry.resolve("dfdemo-" + ("A" * 32)).unsafeRunSync(), None)
    assertEquals(registry.resolve("").unsafeRunSync(), None)
    assertEquals(registry.resolve("x" * 100).unsafeRunSync(), None)
  }

  test("registry: MANDATORY expiry — an expired binding never resolves") {
    val registry = new DemoBindingRegistry(ttl = FiniteDuration(120, MILLISECONDS))
    val binding = registry.issue(DemoAccounts.Ben).unsafeRunSync()
    assert(registry.resolve(binding.rawToken).unsafeRunSync().isDefined, "live at issue")
    Thread.sleep(300L)
    assertEquals(registry.resolve(binding.rawToken).unsafeRunSync(), None, "expired => None")
  }

  test("registry: tab independence — concurrent bindings never invalidate each other") {
    val registry = new DemoBindingRegistry()
    // Two tabs of the SAME account AND a second account: all four bindings coexist.
    val anaTab1 = registry.issue(DemoAccounts.Ana).unsafeRunSync()
    val anaTab2 = registry.issue(DemoAccounts.Ana).unsafeRunSync()
    val rae = registry.issue(DemoAccounts.Rae).unsafeRunSync()
    assert(anaTab1.rawToken != anaTab2.rawToken, "a fresh exchange is a FRESH binding")
    for binding <- List(anaTab1, anaTab2, rae) do
      assertEquals(registry.resolve(binding.rawToken).unsafeRunSync().map(_.account),
        Some(binding.account), s"${binding.account.choice} binding must survive")
  }

  test("registry: bounded capacity — the oldest entry is evicted, never a refusal") {
    val registry = new DemoBindingRegistry(maxBindings = 2)
    val first = registry.issue(DemoAccounts.Ana).unsafeRunSync()
    val second = registry.issue(DemoAccounts.Ben).unsafeRunSync()
    val third = registry.issue(DemoAccounts.Rae).unsafeRunSync()
    assertEquals(registry.resolve(first.rawToken).unsafeRunSync(), None, "oldest evicted at capacity")
    assert(registry.resolve(second.rawToken).unsafeRunSync().isDefined)
    assert(registry.resolve(third.rawToken).unsafeRunSync().isDefined)
  }

  test("registry: CONCURRENT issuance never exceeds the capacity bound (atomic size+evict+insert)") {
    // L2 hardening: purge + capacity eviction + insert run under ONE mutation lock, so
    // N concurrent issuers can never transiently overshoot the bound. 32 threads over
    // a capacity-8 registry: after all joins the live size is EXACTLY the bound (every
    // issue evicts down below it, then inserts).
    val capacity = 8
    val issuers = 32
    val registry = new DemoBindingRegistry(maxBindings = capacity)
    val issued = java.util.Collections.synchronizedList(new java.util.ArrayList[DemoBinding]())
    val threads = (1 to issuers).map { i =>
      val account = if i % 2 == 0 then DemoAccounts.Ana else DemoAccounts.Rae
      // Explicit `()`: the Runnable SAM needs a `() => Unit` lambda (the List add
      // result must NOT become the lambda's result type).
      val t = new Thread(() => {
        issued.add(registry.issue(account).unsafeRunSync())
        ()
      })
      t.start()
      t
    }
    threads.foreach(_.join(10000L))
    assertEquals(issued.size(), issuers)
    assertEquals(registry.size.unsafeRunSync(), capacity,
      "the live size must sit exactly at the bound after concurrent issuance")
    // Every issued token is either live or legitimately evicted — never a crash, and
    // the account of every LIVE entry is an allowlisted choice.
    issued.asScala.toList.foreach { binding =>
      registry.resolve(binding.rawToken).unsafeRunSync().foreach { live =>
        assert(DemoAccounts.All.contains(live.account), s"live account ${live.account.choice}")
      }
    }
  }

  test("duplicate-key guard: ujson-collapsible bodies are refused at the raw level") {
    // Duplicates of the SAME member name anywhere: refused.
    assert(DemoBodyGuard.hasDuplicateObjectKeys("""{"account":"ana","account":"ben"}"""))
    assert(DemoBodyGuard.hasDuplicateObjectKeys("""{ "account" : "ana" , "account" : "rae" }"""))
    assert(DemoBodyGuard.hasDuplicateObjectKeys("""{"account":"a\"b","account":"c"}"""),
      "escaped quotes must not break the string-aware scan")
    assert(DemoBodyGuard.hasDuplicateObjectKeys("""{"account":{"account":"x"}}"""),
      "nested duplicates are refused too (the contract is flat anyway)")
    // NOT duplicates: distinct keys, value strings containing key-like text, junk.
    assert(!DemoBodyGuard.hasDuplicateObjectKeys("""{"account":"ana"}"""))
    assert(!DemoBodyGuard.hasDuplicateObjectKeys("""{"account":"ana","role":"worker"}"""))
    assert(!DemoBodyGuard.hasDuplicateObjectKeys("""{"account":"account: x"}"""),
      "a value string carrying 'account:' is a VALUE, not a second key")
    assert(!DemoBodyGuard.hasDuplicateObjectKeys("""[]"""))
    assert(!DemoBodyGuard.hasDuplicateObjectKeys(""""str"""))
    assert(!DemoBodyGuard.hasDuplicateObjectKeys(""))
  }
