package darkforest.browser

import org.scalajs.dom.Element
import darkforest.wire.M2NodeRecord

/**
 * M9 lane [DF-M9-LIVE-CREATE] — the INTEGRATED private Plant/New-tree
 * surface declaration + family gates. NO speculative protocol and NO
 * parallel driver: the M9 private flow RIDES the EXISTING families —
 *
 *  - negotiation: an `m2:m3:` client (NO `m4` segment) — the hello prefix
 *    is chosen ONCE at mount by [[clientIdPrefix]] from the declaration;
 *  - creation: the FROZEN M3 client frames (`m3.choices` / `m3.plant` /
 *    `m3.status`) and the frozen [[darkforest.wire.m3.M3Session]] machine —
 *    real pending, real uncertainty, status-LOOKUP-only retry/reconnect,
 *    never a blind resubmission (M3Session pins, unchanged);
 *  - claims: the STANDARD M1 claim path through the M7 controls — no `m4`
 *    frames on an M9 surface, ever;
 *  - capability = the server's authorized `m3.choices` PLUS this
 *    declaration: neither fact alone opens the flow.
 *
 * THE DECLARATION (same read-once bootstrap discipline as
 * [[M8ReadonlySurface]] / [[M7CanvasLinks.fromRoot]]): the private M9
 * runtime injects `data-m9-plant="true"` (with the trusted
 * `data-canvas-origin`) into the `#dark-forest-root` mount marker EXACTLY
 * ONCE. The surface is declared M9 ⇔ the attribute is PRESENT with the
 * EXACT declared value `"true"` AND `data-readonly` is NOT simultaneously
 * declared — the two declarations are NEVER simultaneous (a root carrying
 * both fails closed toward the frozen M8 readonly surface: no M9 gate is
 * derived from it). ABSENT — or ANY other value — is NOT a declaration:
 * the demo shell, the synthetic dev/test stack and every frozen surface
 * keep byte-identical behavior.
 *
 * The declaration is NEVER inferred from ids, rows, grants or the URL. The
 * server remains the ONLY enforcement (it re-checks the Plant grant, the
 * authorized choices and every claim guard per command); every gate here
 * is display-side defense in depth.
 */
object M9PlantSurface:

  /** The bootstrap attribute name (private M9 runtime index). */
  val AttributeName: String = "data-m9-plant"

  /** The ONLY value the private M9 runtime injects. */
  val DeclaredValue: String = "true"

  /** Reads the declaration EXACTLY ONCE (before mount). Fail-closed toward
   *  the frozen surfaces: absent, any other value, or a SIMULTANEOUS
   *  `data-readonly` declaration is NOT an M9 declaration. */
  def fromRoot(root: Element): Boolean =
    Option(root.getAttribute(AttributeName)).contains(DeclaredValue) &&
      !M8ReadonlySurface.fromRoot(root)

  // ------------------------------------------------------------------ family gates

  /** The hello clientId prefix (Main.newClientId): a DECLARED M9 surface
   *  negotiates `m2:m3:` ONLY — the M4 segment is DROPPED, so the server
   *  never announces `m4.capabilities` and NO `m4.*` frame can ride the
   *  connection. Every undeclared surface keeps the frozen
   *  `m2:m3:m4:` prefix byte-identically. */
  def clientIdPrefix(declared: Boolean): String =
    if declared then "m2:m3:" else "m2:m3:m4:"

  /** The M4 send-wrapper gate: a DECLARED M9 surface NEVER sends an `m4.*`
   *  frame (fail-closed backstop behind the dropped negotiation segment);
   *  a declared readonly surface keeps the frozen M8 drop. */
  def allowsM4(declared: Boolean, readonly: Boolean): Boolean =
    !readonly && !declared

  /** The M3 send-wrapper gate: the M9 flow RIDES M3 — a declared surface
   *  sends `m3.*` exactly like the frozen private runtime; a declared
   *  readonly surface keeps the frozen M8 drop. */
  def allowsM3(declared: Boolean, readonly: Boolean): Boolean = !readonly

  /** Capability = the server's authorized choices PLUS the declaration
   *  (plus the Plant seed grant, and never a readonly surface). This is
   *  the M9 surface's OWN closed statement of the conjunction — it is
   *  consulted ONLY on a declared surface; frozen (undeclared) surfaces
   *  never call it and keep the frozen M3 gate (grant + choices)
   *  byte-identically. The declaration ALONE grants nothing; choices
   *  ALONE open nothing on M9. */
  def plantCapability(
      declared: Boolean,
      readonly: Boolean,
      plantGrant: Boolean,
      choicesPresent: Boolean,
  ): Boolean =
    declared && !readonly && plantGrant && choicesPresent

  // ------------------------------------------------------------------ resolve/row mismatch (fail closed)

  /**
   * THE M9 RESOLVE/ROW MISMATCH GATE. The AUTHORITATIVE M9 store exposes
   * the exact child on resolve AND on the window; the client NEVER
   * silently substitutes a cached row badge or a root for a different
   * resolved conversation or a newer revision. When a DECLARED M9 surface
   * has a LOADED, non-aggregate row that owns its own canonical
   * conversation, and the resolved conversation of the current selection
   * is NOT that conversation (a different resolved conversation, a
   * missing resolution, or the legacy node-id fallback), the claim
   * actions FAIL CLOSED (the M7 `targetMismatch` ladder) — the explicit
   * Refresh ladder stays, and the revision check itself keeps riding the
   * frozen pin discipline (a newer revision is never substituted; a
   * stale pin is the server's genuine conflict/refresh decision).
   *
   * `false` on every undeclared surface (frozen behavior, byte-identical),
   * on an absent/offscreen row, on an aggregate row (never a claim target)
   * and on a row without its own conversation (nothing to mismatch).
   */
  def resolveMismatch(
      declared: Boolean,
      row: Option[M2NodeRecord],
      resolvedConversation: Option[String],
  ): Boolean =
    declared && row.exists { r =>
      r.aggregateRuns.isEmpty &&
      r.conversation.exists(conv => !resolvedConversation.contains(conv))
    }