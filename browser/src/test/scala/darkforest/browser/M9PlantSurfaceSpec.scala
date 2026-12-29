package darkforest.browser

import org.scalajs.dom
import scala.scalajs.js
import darkforest.wire.{ClaimBadge, Counter, M2NodeRecord}

/**
 * M9 lane [DF-M9-LIVE-CREATE] — browser-module unit tests for the
 * INTEGRATED private surface declaration and family gates
 * ([[M9PlantSurface]]).
 *
 * PINS the bootstrap contract: the private M9 runtime injects
 * `data-m9-plant="true"` (with the trusted `data-canvas-origin`) into
 * `#dark-forest-root` EXACTLY ONCE; the browser reads it EXACTLY ONCE
 * before mount; the declaration is NEVER simultaneous with
 * `data-readonly="true"` (a both-declared root fails closed toward the
 * frozen M8 readonly surface). ABSENT — or ANY other value — is NOT a
 * declaration: the demo shell, the synthetic dev/test stack and every
 * frozen surface stay byte-identical.
 *
 * Synthetic fixtures ONLY (the SAME synthetic Element double as
 * [[M8ReadonlySurfaceSpec]]); no real origin, no credentials, no live
 * system.
 */
final class M9PlantSurfaceSpec extends munit.FunSuite:

  /** Synthetic `#dark-forest-root` double (getAttribute contract). */
  private def rootWith(attrs: (String, String)*): dom.Element =
    val table = attrs.toMap
    val getAttribute: js.Function1[String, String] = name => table.getOrElse(name, null)
    js.Dynamic.literal(getAttribute = getAttribute).asInstanceOf[dom.Element]

  // ------------------------------------------------------------------ declaration

  test("the EXACT declared value on a non-readonly root IS the M9 declaration") {
    assertEquals(M9PlantSurface.AttributeName, "data-m9-plant")
    assertEquals(M9PlantSurface.DeclaredValue, "true")
    assert(M9PlantSurface.fromRoot(
      rootWith("data-m9-plant" -> "true",
        "data-canvas-origin" -> "https://canvas.example.invalid")))
  }

  test("an ABSENT attribute is NOT a declaration (frozen surfaces byte-identical)") {
    assert(!M9PlantSurface.fromRoot(rootWith()))
    assert(!M9PlantSurface.fromRoot(
      rootWith("data-canvas-origin" -> "https://canvas.example.invalid")))
    assert(!M9PlantSurface.fromRoot(rootWith("data-m9-plantx" -> "true")))
    assert(!M9PlantSurface.fromRoot(rootWith("data-m9-plant-mode" -> "true")))
    // The readonly declaration ALONE is the M8 surface, never M9.
    assert(!M9PlantSurface.fromRoot(rootWith("data-readonly" -> "true")))
  }

  test("ANY other value is NOT a declaration (fail toward the frozen surfaces)") {
    List("false", "TRUE", "True", "yes", "1", "m9", "true ", "", " true", "true;script")
      .foreach { value =>
        assert(!M9PlantSurface.fromRoot(rootWith("data-m9-plant" -> value)),
          s"a non-exact value must NOT declare M9: <$value>")
      }
  }

  test("NEVER simultaneous with data-readonly: a both-declared root fails closed") {
    // The M8 readonly declaration has priority; NO M9 gate is derived.
    assert(!M9PlantSurface.fromRoot(rootWith(
      "data-m9-plant" -> "true",
      "data-readonly" -> "true",
      "data-canvas-origin" -> "https://canvas.example.invalid")))
    // A NON-exact readonly value is NOT a readonly declaration, so the M9
    // declaration stands (the frozen M8 reader stays fail-closed itself).
    assert(M9PlantSurface.fromRoot(rootWith(
      "data-m9-plant" -> "true",
      "data-readonly" -> "false")))
  }

  // ------------------------------------------------------------------ family gates

  test("the hello prefix carries NO m4 segment on a declared M9 surface") {
    assertEquals(M9PlantSurface.clientIdPrefix(declared = true), "m2:m3:")
    // Every undeclared surface keeps the frozen prefix byte-identically.
    assertEquals(M9PlantSurface.clientIdPrefix(declared = false), "m2:m3:m4:")
    // NO M4 frames on M9: the negotiation segment is dropped AND the
    // send-wrapper backstop drops any m4 frame on a declared surface.
    assert(!M9PlantSurface.allowsM4(declared = true, readonly = false))
    assert(M9PlantSurface.allowsM4(declared = false, readonly = false),
      "frozen surfaces keep the M4 family")
    assert(!M9PlantSurface.allowsM4(declared = false, readonly = true),
      "the frozen M8 readonly drop is preserved")
    assert(!M9PlantSurface.allowsM4(declared = true, readonly = true))
  }

  test("the M9 flow RIDES the frozen M3 family (never a parallel protocol)") {
    assert(M9PlantSurface.allowsM3(declared = true, readonly = false))
    assert(M9PlantSurface.allowsM3(declared = false, readonly = false))
    assert(!M9PlantSurface.allowsM3(declared = false, readonly = true),
      "the frozen M8 readonly drop is preserved")
  }

  test("capability = server choices PLUS the declaration (plus the Plant grant)") {
    assert(M9PlantSurface.plantCapability(
      declared = true, readonly = false, plantGrant = true, choicesPresent = true))
    // The declaration ALONE grants nothing.
    assert(!M9PlantSurface.plantCapability(
      declared = true, readonly = false, plantGrant = true, choicesPresent = false))
    // Choices ALONE open nothing on the M9 surface.
    assert(!M9PlantSurface.plantCapability(
      declared = false, readonly = false, plantGrant = true, choicesPresent = true))
    assert(!M9PlantSurface.plantCapability(
      declared = true, readonly = false, plantGrant = false, choicesPresent = true))
    assert(!M9PlantSurface.plantCapability(
      declared = true, readonly = true, plantGrant = true, choicesPresent = true))
  }

  // ------------------------------------------------------------------ resolve/row mismatch (fail closed)

  private def row(
      conversation: Option[String],
      claim: Option[ClaimBadge] = Some(ClaimBadge(Some("actor-alpha-synthetic"), Counter.of("3").get)),
      aggregateRuns: Option[Int] = None,
  ): M2NodeRecord =
    M2NodeRecord(
      id = "node-synth-1",
      born = 0.0,
      state = "running",
      parent = Some("node-synth-root"),
      conversation = conversation,
      assignment = None,
      badge = "Run",
      depth = 2,
      severity = 0,
      slot = 0,
      folded = false,
      topLevelCanvas = None,
      aggregateRuns = aggregateRuns,
      aggregateActivity = None,
      claim = claim,
    )

  test("a different resolved conversation FAILS CLOSED on a declared surface") {
    val child = row(conversation = Some("conv-synth-child"))
    // The authoritative M9 store exposes the EXACT child on resolve => match.
    assert(!M9PlantSurface.resolveMismatch(declared = true,
      row = Some(child), resolvedConversation = Some("conv-synth-child")))
    // A DIFFERENT resolved conversation (the root) => mismatch: fail closed.
    assert(M9PlantSurface.resolveMismatch(declared = true,
      row = Some(child), resolvedConversation = Some("conv-synth-root")))
    // A missing resolution (or the legacy node-id fallback shape) => mismatch.
    assert(M9PlantSurface.resolveMismatch(declared = true,
      row = Some(child), resolvedConversation = None))
    assert(M9PlantSurface.resolveMismatch(declared = true,
      row = Some(child), resolvedConversation = Some("node-synth-1")))
  }

  test("the mismatch gate never fires on frozen surfaces, aggregates or conversation-less rows") {
    val child = row(conversation = Some("conv-synth-child"))
    // UNDECLARED surfaces: the frozen behavior, byte-identically.
    assert(!M9PlantSurface.resolveMismatch(declared = false,
      row = Some(child), resolvedConversation = Some("conv-synth-root")))
    // Aggregate rows are never a claim target — never a mismatch source.
    val agg = row(conversation = Some("conv-synth-child"), aggregateRuns = Some(4))
    assert(!M9PlantSurface.resolveMismatch(declared = true,
      row = Some(agg), resolvedConversation = Some("conv-other")))
    // A row without its own conversation has nothing to mismatch.
    val noConv = row(conversation = None)
    assert(!M9PlantSurface.resolveMismatch(declared = true,
      row = Some(noConv), resolvedConversation = None))
    // An absent/offscreen row: nothing to mismatch.
    assert(!M9PlantSurface.resolveMismatch(declared = true, row = None,
      resolvedConversation = None))
  }
