package darkforest.browser

import org.scalajs.dom.Element

/**
 * M8 lane E [M8-LIVE-READ-ONLY-FOREST] — the trusted READ-ONLY surface
 * declaration.
 *
 * The M8 readonly private runtime (server: `ServerApp.PrivateReadonlyIndex`)
 * serves the authenticated index with the trusted bootstrap attributes
 * injected into the `#dark-forest-root` mount marker EXACTLY ONCE:
 *
 *   data-readonly="true"
 *   data-canvas-origin="<the configured trusted canvas authority>"
 *
 * This helper reads the `data-readonly` declaration EXACTLY ONCE (before
 * mount — the same bootstrap discipline as [[M7CanvasLinks.fromRoot]]): the
 * surface is declared read-only ⇔ the attribute is PRESENT with the EXACT
 * declared value `"true"`. ABSENT — or ANY other value — is NOT a
 * declaration: the frozen surfaces stay byte-identical (the demo shell, the
 * synthetic dev/test stack and the private shadow/serve modes never inject
 * the attribute).
 *
 * WHAT THE DECLARATION GATES (browser-side, defense in depth ONLY — the
 * server is the ONLY enforcement):
 *  - the my-claims section of the M4 jobs panel is never offered: its
 *    load/next/prev buttons would emit `m4.myClaims`, and on the M8 readonly
 *    runtime the Plant/Manage/Explain algebras are ABSENT (their `m3.*` /
 *    `m4.*` frames are protocol violations — a refused-and-CLOSED
 *    connection); the archived-row Release button is a claim mutation
 *    control;
 *  - the M3/M4 socket send wrappers drop every `m3.*` / `m4.*` frame on a
 *    declared surface, so an unreachable surface can never regress into a
 *    protocol violation.
 *
 * The declaration is NEVER inferred from ids, rows, grants or the URL. The
 * mutation policy is closed INDEPENDENTLY by the welcome grants (the
 * readonly runtime announces Read-only), and the server re-checks every
 * guard. Read access, the M2 window, rich history, nested conversation
 * zoom, clipping, window navigation and the trusted "Open conversation"
 * links (data-canvas-origin) are UNAFFECTED.
 */
object M8ReadonlySurface:

  /** The bootstrap attribute name (server: `PrivateReadonlyIndex`). */
  val AttributeName: String = "data-readonly"

  /** The ONLY value the M8 readonly runtime injects. */
  val DeclaredValue: String = "true"

  /** Reads the declaration EXACTLY ONCE (before mount). Fail-closed toward
   *  the frozen surfaces: absent or any other value is NOT a declaration. */
  def fromRoot(root: Element): Boolean =
    Option(root.getAttribute(AttributeName)).contains(DeclaredValue)