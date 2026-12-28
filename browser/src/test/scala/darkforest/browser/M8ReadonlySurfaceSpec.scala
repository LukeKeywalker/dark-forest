package darkforest.browser

import org.scalajs.dom
import scala.scalajs.js

/**
 * M8 lane E — browser-module unit tests for the trusted read-only surface
 * declaration reader ([[M8ReadonlySurface]]).
 *
 * PINS THE M8 [M8-LIVE-READ-ONLY-FOREST] bootstrap contract (server:
 * `ServerApp.PrivateReadonlyIndex`): the readonly live index injects
 * `data-readonly="true"` (with `data-canvas-origin`) into `#dark-forest-root`
 * EXACTLY ONCE; the browser reads it EXACTLY ONCE before mount. The exact
 * declared value is the ONLY declaration — ABSENT or ANY other value keeps
 * the frozen surfaces byte-identical (demo shell, synthetic dev/test stack,
 * private shadow/serve modes). Synthetic fixtures ONLY; no real origin, no
 * credentials, no live system.
 *
 * The surface is exercised through the SAME synthetic Element double as
 * [[M7CanvasLinksSpec]] (a plain JS object with `getAttribute`): `fromRoot`
 * reads ONE attribute, so the double is a faithful, DOM-free stand-in.
 */
final class M8ReadonlySurfaceSpec extends munit.FunSuite:

  /** Synthetic `#dark-forest-root` double (getAttribute contract). */
  private def rootWith(attrs: (String, String)*): dom.Element =
    val table = attrs.toMap
    // Scala 3 SAM: a typed js.Function1 handler (the M6Inspector idiom).
    val getAttribute: js.Function1[String, String] =
      name => table.getOrElse(name, null)
    js.Dynamic.literal(getAttribute = getAttribute).asInstanceOf[dom.Element]

  test("the EXACT declared value is the readonly declaration") {
    assertEquals(M8ReadonlySurface.AttributeName, "data-readonly")
    assertEquals(M8ReadonlySurface.DeclaredValue, "true")
    assert(M8ReadonlySurface.fromRoot(rootWith("data-readonly" -> "true")))
  }

  test("an ABSENT attribute is NOT a declaration (frozen surfaces byte-identical)") {
    // No data-readonly at all: the demo shell, the synthetic stack and the
    // private shadow/serve modes never inject it.
    assert(!M8ReadonlySurface.fromRoot(rootWith()))
    // A similar-but-different attribute never triggers.
    assert(!M8ReadonlySurface.fromRoot(rootWith("data-readonlyx" -> "true")))
    assert(!M8ReadonlySurface.fromRoot(rootWith("data-readonly-mode" -> "true")))
    // The canvas-origin bootstrap alone is NOT a readonly declaration (it is
    // the Open-link surface; the M8 readonly index injects BOTH attributes).
    assert(!M8ReadonlySurface.fromRoot(
      rootWith("data-canvas-origin" -> "https://canvas.example.invalid")))
  }

  test("ANY other value is NOT a declaration (fail toward the frozen surfaces)") {
    val notDeclarations = List(
      "false", "TRUE", "True", "tRue", "yes", "1", "readonly", "read-only",
      "true ", " true", "", "  ", "true;script", "data-readonly",
    )
    notDeclarations.foreach { value =>
      assert(!M8ReadonlySurface.fromRoot(rootWith("data-readonly" -> value)),
        s"a non-exact value must NOT declare readonly: <$value>")
    }
  }

  test("the readonly declaration coexists with the injected canvas origin") {
    // The REAL M8 readonly shape: both attributes injected together. The
    // declaration gates the mutation/claims surfaces AND the strict link
    // path; the origin feeds the trusted Open links (M7CanvasLinks).
    val readonlyRoot = rootWith(
      "data-readonly" -> "true",
      "data-canvas-origin" -> "https://canvas.example.invalid",
    )
    assert(M8ReadonlySurface.fromRoot(readonlyRoot))
    // The SAME root resolves its trusted origin through the STRICT read-only
    // link path (M8 lane E): a canonical uuid resolves to the direct link,
    // a legacy/demo id is rejected (fail closed). The dedicated direct-only
    // coverage lives in M8ReadonlyDirectLinkSpec.
    val links = M7CanvasLinks.fromRoot(readonlyRoot)
    assert(links.isReadonly)
    assertEquals(links.target("conv-oak-target", demo = false), None)
    assertEquals(
      links.target("3f1a2b4c-5d6e-4f7a-8b9c-0d1e2f3a4b5c", demo = false),
      Some(("https://canvas.example.invalid/conversations/3f1a2b4c-5d6e-4f7a-8b9c-0d1e2f3a4b5c", false)),
    )
  }

  test("a NON-readonly root keeps the frozen link resolver behaviour") {
    // No declaration: the frozen path is untouched (direct resolution).
    val frozenRoot = rootWith("data-canvas-origin" -> "https://canvas.example.invalid")
    assert(!M8ReadonlySurface.fromRoot(frozenRoot))
    assertEquals(
      M7CanvasLinks.fromRoot(frozenRoot).target("conv-a", demo = false),
      Some(("https://canvas.example.invalid/conversations/conv-a", false)),
    )
  }