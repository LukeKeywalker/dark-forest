package darkforest.core

import darkforest.core.ingest.{FieldKey, FieldValue, NodeRecord}

/**
 * M6 REAL-2: the AUTHORITATIVE conversation-title precedence for the real
 * server path — the pure port of the ORIGINAL dashboard's card-heading
 * rule (`darkforest/web/static/js/state.js` `context(n)` + `forest.js`
 * heading), so the rewritten forest shows the SAME titles as legacy.
 *
 * PRECEDENCE (faithful to the original):
 *   1. the node's own RECORDED SUMMARY (producer transcript `summary` field);
 *   2. otherwise, for AGENT nodes ONLY, the node's own assignment
 *      (producer meta `description[:500]`);
 *   3. otherwise, the assignment of the NEAREST AUTHORIZED CANVAS
 *      (producer meta `title[:500]`, re-emitted on title change) — for a
 *      canvas node the nearest canvas IS the node itself (original
 *      `owner(n)` returns the node when `type(n) === "canvas"`), so its
 *      OWN assignment is its title;
 *   4. otherwise NO title (the original `["Summary", "Unavailable"]`) —
 *      the consumer falls back to the `name(id)` UUID-suffix label.
 *
 * PRESENCE semantics (JS truthiness + ingestion.py validation): `None` and
 * the EMPTY string are absent; any other string (including whitespace-only)
 * is present. The WIRE boundary (control-char normalization, blank omission,
 * the 500-UTF-16 bound) is the SERVER's defensive job
 * (`darkforest.server.M6RunTitle.label`) — this pure resolver never truncates
 * or rewrites producer text.
 *
 * CALLER CONTRACT (the store owner): BOTH records passed here must be
 * grant-AUTHORIZED and VISIBLE — `own` is the row's own ingest record,
 * `canvas` the nearest authorized canvas ancestor's record (for a canvas
 * row, its own record or none — the resolver uses the row's own assignment
 * for canvas rows regardless). This helper does NO ancestor walking: the
 * caller supplies the already-resolved nearest canvas (hidden/private/
 * foreign ancestors must never reach it — the window read already strips
 * them, mirroring snapshot.py's invisible-subtree removal). No DB, no I/O,
 * no logging: the resolved text is a display label and must never be
 * captured into public history or logs.
 */
object WindowTitle:

  /** Original `type(n)`: the id prefix before the first colon (the whole
   *  id when there is none) — "canvas" / "session" / "agent" / ... */
  private def nodeType(id: NodeId): String =
    val v = id.value
    val i = v.indexOf(':')
    if i < 0 then v else v.substring(0, i)

  /** The winning TEXT value of one field (non-text field values never
   *  surface as a title — same extraction discipline as RunInfo). */
  private def textOf(record: Option[NodeRecord], key: FieldKey): Option[String] =
    record.flatMap(_.fields.get(key)).flatMap(_.value match
      case FieldValue.Text(v) => Some(v)
      case _                  => None)

  /**
   * Resolve the effective display title for one row. Returns the resolved
   * producer text ("" is never returned: absent means `None`), or `None`
   * when no authorized title exists.
   */
  def resolve(
      id: NodeId,
      own: Option[NodeRecord],
      canvas: Option[NodeRecord],
  ): Option[String] =
    val t = nodeType(id)
    val ownSummary = textOf(own, FieldKey.Summary)
    val ownAssignment = textOf(own, FieldKey.Assignment)
    // Rule 3's canvas title: a canvas node IS its own nearest canvas
    // (original `owner`); any other node takes the caller-supplied nearest
    // authorized canvas record's assignment.
    val canvasTitle =
      if t == "canvas" then ownAssignment
      else canvas.flatMap(r => textOf(Some(r), FieldKey.Assignment))
    ownSummary.filter(_.nonEmpty) match
      case Some(s) => Some(s)
      case None =>
        if t == "agent" then ownAssignment.filter(_.nonEmpty)
          .orElse(canvasTitle.filter(_.nonEmpty))
        else canvasTitle.filter(_.nonEmpty)

end WindowTitle
