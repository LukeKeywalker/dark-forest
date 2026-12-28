package darkforest.browser

import org.scalajs.dom
import scala.scalajs.js

/**
 * M8 lane E — browser-module unit tests for the per-conversation trusted
 * "Open conversation" link resolver ([[M7CanvasLinks]]).
 *
 * PINS THE FROZEN CONTRACT (docs/m7-open-conversation.md + browser
 * M7-REOPEN-OPEN-CONVERSATION header): every no-link condition FAILS CLOSED
 * (None) — never a silent fallback, never an id invented from a run/node id.
 * Synthetic fixtures ONLY: `.invalid` hosts and demo ids; no real data,
 * no credentials, no live origin.
 *
 * The bootstrap surface is exercised through a SYNTHETIC Element double
 * (a plain JS object with `getAttribute`): `fromRoot` reads the two
 * attributes EXACTLY ONCE before mount, so the double is a faithful and
 * dependency-free stand-in for `#dark-forest-root`. The origin validation
 * additionally runs the ACTUAL browser URL parser (available as the global
 * `URL` on the Node.js 20+ test runtime) — no DOM is required.
 */
final class M7CanvasLinksSpec extends munit.FunSuite:

  // ---------------------------------------------------------------- helpers

  /** Synthetic `#dark-forest-root` double: `getAttribute` reads the given
   *  attribute table and returns null for anything absent (the real DOM
   *  contract). No other Element API is touched by `fromRoot`. */
  private def rootWith(attrs: (String, String)*): dom.Element =
    val table = attrs.toMap
    // Scala 3 SAM: a typed js.Function1 handler (the M6Inspector idiom — no
    // js.Any.fromFunction).
    val getAttribute: js.Function1[String, String] =
      name => table.getOrElse(name, null)
    js.Dynamic.literal(getAttribute = getAttribute).asInstanceOf[dom.Element]

  private val Origin = "https://canvas.example.invalid"

  private val Uuid = "3f1a2b4c-5d6e-4f7a-8b9c-0d1e2f3a4b5c"

  private def linksWithOrigin(origin: String): M7CanvasLinks =
    M7CanvasLinks.fromRoot(rootWith("data-canvas-origin" -> origin))

  // ---------------------------------------------------------------- origin (fail closed)

  test("missing origin disables EVERY link in every mode") {
    val noAttr = M7CanvasLinks.fromRoot(rootWith())
    assertEquals(noAttr.target("conv-oak-target", demo = false), None)
    assertEquals(noAttr.target("conv-oak-target", demo = true), None)
    // An explicit map NEVER rescues a missing/invalid origin.
    val withMap = M7CanvasLinks.fromRoot(rootWith(
      "data-canvas-links" -> """{"conv-oak-target":"conv-oak-linked"}""",
    ))
    assertEquals(withMap.target("conv-oak-target", demo = false), None)
  }

  test("valid http(s) origins resolve (scheme, port, IPv6, case, loopback)") {
    assertEquals(
      linksWithOrigin("https://canvas.example.invalid").target("conv-a", demo = false),
      Some((s"$Origin/conversations/conv-a", false)),
    )
    assertEquals(
      linksWithOrigin("http://canvas.example.invalid:8443").target("conv-a", demo = false),
      Some(("http://canvas.example.invalid:8443/conversations/conv-a", false)),
    )
    // Default port is normalized away by the browser URL parser.
    assertEquals(
      linksWithOrigin("https://canvas.example.invalid:443").target("conv-a", demo = false),
      Some((s"$Origin/conversations/conv-a", false)),
    )
    // Uppercase authority is accepted and normalized by the parser.
    assertEquals(
      linksWithOrigin("HTTPS://Canvas.Example.Invalid").target("conv-a", demo = false),
      Some((s"$Origin/conversations/conv-a", false)),
    )
    assertEquals(
      linksWithOrigin("https://127.0.0.1:8080").target("conv-a", demo = false),
      Some(("https://127.0.0.1:8080/conversations/conv-a", false)),
    )
    assertEquals(
      linksWithOrigin("https://[::1]").target("conv-a", demo = false),
      Some(("https://[::1]/conversations/conv-a", false)),
    )
    // A bare trailing slash is tolerated (origin-only).
    assertEquals(
      linksWithOrigin(s"$Origin/").target("conv-a", demo = false),
      Some((s"$Origin/conversations/conv-a", false)),
    )
  }

  test("origin grammar rejects credentials, path, query, fragment, whitespace, scheme, port bounds") {
    val invalid = List(
      "", // empty
      "https://user:pass@canvas.example.invalid", // credentials (@)
      "https://canvas.example.invalid/path", // path content
      "https://canvas.example.invalid/?q=1", // query
      "https://canvas.example.invalid/#frag", // fragment
      "https://canvas.example.invalid ", // trailing whitespace
      " https://canvas.example.invalid", // leading whitespace
      "https://canvas.example.invalid\n", // control character
      "https://canvas.example.invalid\\path", // backslash
      "ftp://canvas.example.invalid", // non-http(s) scheme
      "//canvas.example.invalid", // scheme-less
      "canvas.example.invalid", // bare host
      "https://canvas.example.invalid:0", // port below range
      "https://canvas.example.invalid:65536", // port above range
    )
    invalid.foreach { raw =>
      assertEquals(linksWithOrigin(raw).target("conv-a", demo = false), None, s"origin must fail closed: <$raw>")
      assertEquals(linksWithOrigin(raw).target("conv-a", demo = true), None, s"origin must fail closed (demo): <$raw>")
    }
  }

  // ---------------------------------------------------------------- source normalization

  test("canonical source ids resolve; anything else fails closed") {
    val links = linksWithOrigin(Origin)
    // Legacy-safe opaque id: unchanged, direct resolution (non-demo).
    assertEquals(
      links.target("conv-oak-target", demo = false),
      Some((s"$Origin/conversations/conv-oak-target", false)),
    )
    // Canonical lowercase uuid, bare and with the canvas: prefix.
    assertEquals(
      links.target(Uuid, demo = false),
      Some((s"$Origin/conversations/$Uuid", false)),
    )
    assertEquals(
      links.target(s"canvas:$Uuid", demo = false),
      Some((s"$Origin/conversations/$Uuid", false)),
    )
    // An UPPERCASE uuid is NOT canonical (normalization is exact-canonical
    // ONLY) — but it IS a legacy-safe opaque id, so it resolves UNCHANGED
    // (never rewritten, never rejected by a generic uuid check).
    assertEquals(
      links.target(Uuid.toUpperCase, demo = false),
      Some((s"$Origin/conversations/${Uuid.toUpperCase}", false)),
    )
    // NOT resolvable: ':'-bearing raw run/node ids, dots, spaces, empty,
    // percent tricks, generic splits/suffixes — all fail closed (never a
    // fallback to another id).
    val invalid = List(
      "run:node-1",
      "canvas:RUN-1",
      "canvas:",
      "",
      "conv.oak",
      "conv oak",
      "conv-oak-target/extra",
      "conv%2Doak",
    )
    invalid.foreach { source =>
      assertEquals(links.target(source, demo = false), None, s"source must fail closed: <$source>")
    }
  }

  // ---------------------------------------------------------------- links map state

  test("ABSENT map: non-demo direct resolution; demo requires an explicit entry") {
    val links = linksWithOrigin(Origin)
    assertEquals(
      links.target("conv-a", demo = false),
      Some((s"$Origin/conversations/conv-a", false)),
    )
    // Demo: a miss fails closed for that source (no direct fallback).
    assertEquals(links.target("conv-a", demo = true), None)
  }

  test("empty {} is a VALID map: non-demo stays direct; demo stays closed") {
    val links = M7CanvasLinks.fromRoot(rootWith(
      "data-canvas-origin" -> Origin,
      "data-canvas-links" -> "{}",
    ))
    assertEquals(links.target("conv-a", demo = false), Some((s"$Origin/conversations/conv-a", false)))
    assertEquals(links.target("conv-a", demo = true), None)
  }

  test("explicit entry takes precedence EVEN outside demo; non-mapped sources stay direct") {
    val links = M7CanvasLinks.fromRoot(rootWith(
      "data-canvas-origin" -> Origin,
      "data-canvas-links" -> """{"conv-a":"conv-z"}""",
    ))
    // Mapped source: the explicit target wins (non-demo).
    assertEquals(
      links.target("conv-a", demo = false),
      Some((s"$Origin/conversations/conv-z", false)),
    )
    // Demo: the resolved id DIFFERS from the source -> "Linked demo example".
    assertEquals(
      links.target("conv-a", demo = true),
      Some((s"$Origin/conversations/conv-z", true)),
    )
    // Unmapped source: direct resolution (non-demo), closed (demo).
    assertEquals(
      links.target("conv-b", demo = false),
      Some((s"$Origin/conversations/conv-b", false)),
    )
    assertEquals(links.target("conv-b", demo = true), None)
  }

  test("demo identity mapping is allowed and is NOT a linked example") {
    val links = M7CanvasLinks.fromRoot(rootWith(
      "data-canvas-origin" -> Origin,
      "data-canvas-links" -> s"""{"conv-a":"conv-a"}""",
    ))
    assertEquals(
      links.target("conv-a", demo = true),
      Some((s"$Origin/conversations/conv-a", false)),
    )
  }

  test("map keys normalize identically (canvas:<uuid> key matches bare uuid source)") {
    val links = M7CanvasLinks.fromRoot(rootWith(
      "data-canvas-origin" -> Origin,
      "data-canvas-links" -> s"""{"canvas:$Uuid":"conv-linked"}""",
    ))
    assertEquals(
      links.target(Uuid, demo = false),
      Some((s"$Origin/conversations/conv-linked", false)),
    )
    assertEquals(
      links.target(s"canvas:$Uuid", demo = false),
      Some((s"$Origin/conversations/conv-linked", false)),
    )
  }

  test("ANY map invalidity DISABLES linking entirely — never a silent fallback") {
    val malformed = List(
      "", // empty attribute string
      "not json",
      "null",
      "5",
      "[1,2]", // non-object
      """{"conv-a":5}""", // non-string value
      """{"bad key":"conv-x"}""", // invalid key
      """{"conv-a":"bad id"}""", // invalid value (space)
      """{"conv-a":"conv.b"}""", // invalid value (dot)
      // Conflicting aliases: the same canonical id via two keys, different values.
      s"""{"$Uuid":"conv-x","canvas:$Uuid":"conv-y"}""",
    )
    malformed.foreach { raw =>
      val links = M7CanvasLinks.fromRoot(rootWith(
        "data-canvas-origin" -> Origin,
        "data-canvas-links" -> raw,
      ))
      // Disabled for EVERY source, including ones a direct resolution would
      // have answered: the map never falls back.
      assertEquals(links.target("conv-a", demo = false), None, s"malformed map must disable: <$raw>")
      assertEquals(links.target(Uuid, demo = false), None, s"malformed map must disable (uuid): <$raw>")
    }
  }

  test("consistent duplicate normalization (same key form twice) stays valid only when values agree") {
    // Two DIFFERENT keys normalizing to the same id with the SAME value are
    // consistent (not conflicting aliases).
    val links = M7CanvasLinks.fromRoot(rootWith(
      "data-canvas-origin" -> Origin,
      "data-canvas-links" -> s"""{"$Uuid":"conv-x","canvas:$Uuid":"conv-x"}""",
    ))
    assertEquals(
      links.target(Uuid, demo = false),
      Some((s"$Origin/conversations/conv-x", false)),
    )
  }