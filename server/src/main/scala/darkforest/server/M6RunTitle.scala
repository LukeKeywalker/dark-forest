package darkforest.server

import darkforest.core.WindowNode

/**
 * M6 REAL-2: THIN defensive WIRE-LABEL boundary for the resolved conversation
 * title — the ONLY member this module keeps (the precedence resolution itself
 * lives in the pure core helper [[darkforest.core.WindowTitle]], filled by
 * the store owner into [[WindowNode.displayTitle]]; there are NO duplicate
 * helpers here).
 *
 * `label(node)` takes the row's resolved public `displayTitle` and makes it
 * safe for the M2 wire record's `assignment` field, mirroring EXACTLY the
 * bound enforced by `darkforest.wire.Validate.bounded` (the wire
 * contract for bounded strings):
 *   - non-empty, UTF-16 length ≤ [[MaxWireTitleChars]] (500 UTF-16 UNITS —
 *     NOT codepoints),
 *   - NO C0 control characters (`c < ' '`) and NO DEL (`\u007f`): each
 *     unsafe character is NORMALIZED TO A SPACE (never dropped — dropping
 *     would splice words together),
 *   - leading/trailing whitespace trimmed; a whitespace-only ("blank")
 *     title is OMITTED (`None` — the client then falls back to its
 *     `name(id)` UUID-suffix label),
 *   - truncation NEVER splits a UTF-16 surrogate pair: a take that would end
 *     on a dangling high surrogate backs off one unit (the result stays a
 *     well-formed string AND within the bound).
 *
 * CALLER CONTRACT (B, the server mapping owner): call `M6RunTitle.label(node)`
 * ONLY for NON-AGGREGATE, enriched rows to fill the record's `assignment`
 * (`None` result => keep the record's assignment absent). Labels only — the
 * resolved title is display data: never capture it into public history,
 * logs or any other wire surface (the M3 public history exclusion stays
 * intact).
 */
object M6RunTitle:

  /** The wire bound: `Validate.bounded(candidate, 500)` — UTF-16
   *  units, C0/DEL rejected. */
  val MaxWireTitleChars: Int = 500

  /**
   * The wire-safe label for one window row: normalized, trimmed, blank-
   * omitted and ≤ 500 UTF-16 units (surrogate-safe), or `None` when the row
   * carries no usable resolved title.
   */
  def label(node: WindowNode): Option[String] =
    node.displayTitle match
      case None => None
      case Some(raw) =>
        // Normalize unsafe controls (C0 + DEL) to spaces.
        val sb = new StringBuilder(raw.length)
        var i = 0
        while i < raw.length do
          val c = raw.charAt(i)
          sb.append(if c < ' ' || c == '\u007f' then ' ' else c)
          i += 1
        val trimmed = trimWhitespace(sb.toString)
        if trimmed.isEmpty then None
        else Some(safeTake(trimmed, MaxWireTitleChars))

  // ------------------------------------------------------------- internals

  private def isWs(c: Char): Boolean = c <= ' ' || Character.isWhitespace(c)

  /** Leading/trailing whitespace trim WITHOUT `String.trimEnd` (not
   *  available on every cross-build target); interior text is untouched. */
  private def trimWhitespace(s: String): String =
    var start = 0
    while start < s.length && isWs(s.charAt(start)) do start += 1
    var end = s.length
    while end > start && isWs(s.charAt(end - 1)) do end -= 1
    s.substring(start, end)

  /** Take at most `max` UTF-16 units WITHOUT splitting a surrogate pair:
   *  a take ending on a dangling HIGH surrogate (its low half would fall
   *  outside) backs off one unit. Never uses `sb.append(Int)`-style
   *  accidental decimal conversions — plain substring only. */
  private def safeTake(s: String, max: Int): String =
    if s.length <= max then s
    else
      var end = max
      if Character.isHighSurrogate(s.charAt(end - 1)) then end -= 1
      s.substring(0, end)

end M6RunTitle
