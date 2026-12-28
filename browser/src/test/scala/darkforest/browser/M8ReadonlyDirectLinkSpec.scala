package darkforest.browser

import org.scalajs.dom
import scala.scalajs.js

/**
 * M8 lane E — browser-module unit tests for the READ-ONLY STRICT CANONICAL
 * DIRECT LINK ([[M7CanvasLinks]]) behind the per-conversation trusted "Open
 * conversation" link on a DECLARED read-only surface (`data-readonly="true"`,
 * server `ServerApp.PrivateReadonlyIndex`).
 *
 * PINS THE M8 CONTRACT:
 *  - a read-only URL is a STRICT canonical direct link ONLY — a bare
 *    canonical lowercase uuid or `canvas:<canonical-lowercase-uuid>` (the
 *    canonical ConversationId encoding);
 *  - it NEVER follows an ALIAS (an explicit `data-canvas-links` map — even an
 *    IDENTITY map — rejects the whole link surface) and NEVER uses an
 *    INFERRED ROOT CLAIM ID (no selection-resolution fallback exists here);
 *  - REJECTED (None, fail closed): demo ids (`dark-forest`,
 *    `dark-forest-clone`, `dark-forest-root`), ANY legacy-safe opaque id
 *    (conv-oak-target), malformed / non-UUID sources (run/node ids,
 *    `session:`/`agent:` prefixes, uppercase uuids, empty, dots), a missing
 *    or invalid origin, and an explicit map (valid OR malformed);
 *  - the NON-read-only (frozen) resolution is UNCHANGED (legacy ids and the
 *    explicit map still resolve exactly as before).
 *
 * Synthetic fixtures ONLY: `.invalid` hosts and demo ids; no real data, no
 * credentials, no live origin. The bootstrap surface is exercised through a
 * SYNTHETIC Element double (the established M7CanvasLinksSpec idiom); the
 * origin validation runs the ACTUAL browser URL parser (Node.js 20+).
 */
final class M8ReadonlyDirectLinkSpec extends munit.FunSuite:

  // ---------------------------------------------------------------- helpers

  /** Synthetic `#dark-forest-root` double (the M7CanvasLinksSpec idiom). */
  private def rootWith(attrs: (String, String)*): dom.Element =
    val table = attrs.toMap
    val getAttribute: js.Function1[String, String] =
      name => table.getOrElse(name, null)
    js.Dynamic.literal(getAttribute = getAttribute).asInstanceOf[dom.Element]

  private val Origin = "https://canvas.example.invalid"
  private val Uuid = "3f1a2b4c-5d6e-4f7a-8b9c-0d1e2f3a4b5c"
  private val ExpectedUrl = Origin + "/conversations/" + Uuid

  /** A declared read-only root with a VALID trusted origin. */
  private def readonlyRoot(extra: (String, String)*): dom.Element =
    rootWith((Seq("data-readonly" -> "true", "data-canvas-origin" -> Origin) ++ extra)*)

  private def readonlyLinks(extra: (String, String)*): M7CanvasLinks =
    M7CanvasLinks.fromRoot(readonlyRoot(extra*))

  // ---------------------------------------------------------------- declaration flag

  test("isReadonly is true ONLY for the exact declared value") {
    assertEquals(readonlyLinks().isReadonly, true)
    assertEquals(M7CanvasLinks.fromRoot(rootWith(
      "data-readonly" -> "true", "data-canvas-origin" -> Origin)).isReadonly, true)
    // Absent / other values are NOT a declaration (frozen surfaces).
    assertEquals(M7CanvasLinks.fromRoot(rootWith(
      "data-canvas-origin" -> Origin)).isReadonly, false)
    assertEquals(M7CanvasLinks.fromRoot(rootWith(
      "data-readonly" -> "TRUE", "data-canvas-origin" -> Origin)).isReadonly, false)
    assertEquals(M7CanvasLinks.fromRoot(rootWith(
      "data-readonly" -> "yes", "data-canvas-origin" -> Origin)).isReadonly, false)
    assertEquals(M7CanvasLinks.fromRoot(rootWith(
      "data-readonly" -> "", "data-canvas-origin" -> Origin)).isReadonly, false)
  }

  // ---------------------------------------------------------------- the strict canonical direct link

  test("a bare canonical uuid resolves to the direct link (never a demo flag)") {
    assertEquals(readonlyLinks().target(Uuid, demo = false), Some((ExpectedUrl, false)))
    // The demo flag is IGNORED on a read-only surface: it is never a demo
    // shell, and linkedDemoExample is always false.
    assertEquals(readonlyLinks().target(Uuid, demo = true), Some((ExpectedUrl, false)))
  }

  test("the canvas:<canonical-uuid> ConversationId encoding resolves to the same direct link") {
    assertEquals(readonlyLinks().target("canvas:" + Uuid, demo = false),
      Some((ExpectedUrl, false)))
  }

  // ---------------------------------------------------------------- rejected sources (fail closed)

  test("demo ids are REJECTED on a read-only surface") {
    val links = readonlyLinks()
    assertEquals(links.target("dark-forest", demo = false), None)
    assertEquals(links.target("dark-forest-clone", demo = false), None)
    assertEquals(links.target("dark-forest-root", demo = false), None)
  }

  test("legacy-safe opaque ids are REJECTED (strict canonical ONLY)") {
    val links = readonlyLinks()
    assertEquals(links.target("conv-oak-target", demo = false), None)
    assertEquals(links.target("conv-a", demo = false), None)
    assertEquals(links.target("conv-z", demo = false), None)
  }

  test("malformed / non-UUID sources are REJECTED") {
    val links = readonlyLinks()
    // run/node ids, other prefixes, uppercase uuid, empty, dots, whitespace.
    assertEquals(links.target("n-oak-old", demo = false), None)
    assertEquals(links.target("session:abc", demo = false), None)
    assertEquals(links.target("agent:x", demo = false), None)
    assertEquals(links.target("canvas:not-a-uuid", demo = false), None)
    assertEquals(links.target(Uuid.toUpperCase, demo = false), None)
    assertEquals(links.target("", demo = false), None)
    assertEquals(links.target("a.b.c", demo = false), None)
    assertEquals(links.target(" " + Uuid, demo = false), None)
  }

  // ---------------------------------------------------------------- rejected alias maps

  test("an EXPLICIT map (valid) is REJECTED on a read-only surface — never an alias") {
    // Even a well-formed map that WOULD resolve the source is rejected: a
    // read-only surface is direct-only.
    assertEquals(
      readonlyLinks("data-canvas-links" -> s"""{"$Uuid":"$Uuid"}""").target(Uuid, demo = false),
      None)
    // A map aliasing the source to a DIFFERENT id is likewise rejected.
    assertEquals(
      readonlyLinks("data-canvas-links" -> """{"conv-a":"conv-z"}""").target("conv-a", demo = false),
      None)
  }

  test("an IDENTITY map is REJECTED on a read-only surface (no special case)") {
    assertEquals(
      readonlyLinks("data-canvas-links" -> s"""{"$Uuid":"$Uuid"}""").target(Uuid, demo = false),
      None)
  }

  test("a MALFORMED map is REJECTED on a read-only surface (and never rescues)") {
    assertEquals(
      readonlyLinks("data-canvas-links" -> "not json").target(Uuid, demo = false),
      None)
    assertEquals(
      readonlyLinks("data-canvas-links" -> """["a"]""").target(Uuid, demo = false),
      None)
  }

  // ---------------------------------------------------------------- origin fail-closed

  test("a missing or invalid origin disables EVERY read-only link") {
    // No origin attribute.
    assertEquals(M7CanvasLinks.fromRoot(rootWith("data-readonly" -> "true"))
      .target(Uuid, demo = false), None)
    // An invalid origin.
    assertEquals(M7CanvasLinks.fromRoot(rootWith(
      "data-readonly" -> "true", "data-canvas-origin" -> "not a url"))
      .target(Uuid, demo = false), None)
    // An explicit map NEVER rescues a missing origin.
    assertEquals(readonlyLinks("data-canvas-links" -> s"""{"$Uuid":"$Uuid"}""")
      .target(Uuid, demo = false), None)
  }

  // ---------------------------------------------------------------- frozen (non-readonly) unchanged

  test("the NON-read-only resolution is UNCHANGED (legacy ids + explicit map still resolve)") {
    val frozen = M7CanvasLinks.fromRoot(rootWith("data-canvas-origin" -> Origin))
    assertEquals(frozen.isReadonly, false)
    // Legacy ids still resolve on a frozen surface.
    assertEquals(frozen.target("conv-a", demo = false),
      Some((Origin + "/conversations/conv-a", false)))
    // The explicit map is still honoured on a frozen surface.
    val mapped = M7CanvasLinks.fromRoot(rootWith(
      "data-canvas-origin" -> Origin,
      "data-canvas-links" -> """{"conv-a":"conv-z"}"""))
    assertEquals(mapped.target("conv-a", demo = false),
      Some((Origin + "/conversations/conv-z", false)))
  }

  test("a read-only declaration does NOT leak into the frozen target path when absent") {
    // Same source, same origin: frozen resolves the legacy id, read-only rejects it.
    val source = "conv-oak-target"
    val frozen = M7CanvasLinks.fromRoot(rootWith("data-canvas-origin" -> Origin))
    val ro = readonlyLinks()
    assert(frozen.target(source, demo = false).isDefined)
    assertEquals(ro.target(source, demo = false), None)
  }