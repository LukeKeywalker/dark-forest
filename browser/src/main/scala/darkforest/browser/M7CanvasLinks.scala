package darkforest.browser

import org.scalajs.dom.Element

import scala.scalajs.js
import scala.util.Try

// M7-REOPEN-OPEN-CONVERSATION (configuration B) — canvas conversation links.
//
// API: M7CanvasLinks.fromRoot(root).target(source, demo) ->
//   Option[(url, linkedDemoExample)] ; url = <trusted origin>/conversations/<id>.
//
// Bootstrap (read EXACTLY ONCE by fromRoot, before mount, on #dark-forest-root):
//   data-canvas-origin  trusted absolute browser-visible http(s) ORIGIN;
//                      invalid -> no origin -> every target is None.
//   data-canvas-links  OPTIONAL strict JSON object source -> target.
//                      ABSENT: normal direct resolution; an empty {}
//                      is a VALID map with no demo entries. PRESENT but
//                      malformed (non-object, empty attribute string,
//                      invalid key/value, non-string value, conflicting
//                      aliases): DISABLED — every target is None; never a
//                      silent fallback.
//
// Source normalization (exact canonical full checks ONLY — never a raw run
// id, a generic split or a suffix):
//   canvas:<canonical-lowercase-uuid> -> <uuid>
//   <canonical-lowercase-uuid>        -> <uuid>   (identical normalization)
//   other bare legacy-safe opaque id (conv-oak-target etc.) -> unchanged
//   anything else (empty, dots, ':'-bearing raw run/node ids, ...) -> reject.
// Map keys normalize identically; map VALUES must be bare legacy-safe ids
// (URL targets only bare legacy safe ids). Two keys normalizing to the same
// id with different values = conflicting aliases -> DISABLED.
//
// Resolution: links.get(normalized).orElse(if demo then None else
//   Some(normalized)) — non-demo: trusted mapping override if given, else
//   direct; demo: ONLY an explicit map entry. The boolean is true iff demo
//   and the resolved id differs from the normalized source.
//
// Origin validation (fail closed): raw authority regex PLUS the ACTUAL
// browser URL parser (js.Dynamic.newInstance(js.Dynamic.global.URL)(raw) in
// a Try) plus component checks — http(s) only, no credentials/path/query/
// fragment, hostname round-trip (rejects browser-normalized invalid IPv6 /
// numeric hosts even when the regex matches), port 1..65535, no control /
// whitespace / '?' / '#' / '\' / '@'. Normalized origin = browser url.origin.

final class M7CanvasLinks private (
    origin: Option[String],
    links: M7CanvasLinks.LinksState,
    readonly: Boolean,
):

  /** M8 lane E — true iff the trusted `data-readonly="true"` declaration was
   *  read on this root (EXACTLY ONCE, before mount). On a declared surface
   *  the ONLY link shape is the strict canonical direct link (see
   *  [[readonlyTarget]]); the frozen M7 resolution is never used. */
  def isReadonly: Boolean = readonly

  /** Resolves the trusted conversation URL for `source`; None on invalid
   *  source, missing origin, or a disabled (malformed) links map. On a
   *  declared read-only surface this dispatches to the strict canonical
   *  direct-link path (never an alias, never an inferred root claim id). */
  def target(source: String, demo: Boolean): Option[(String, Boolean)] =
    if readonly then readonlyTarget(source)
    else if links == M7CanvasLinks.LinksState.Malformed then None
    else
      origin.flatMap { base =>
        M7CanvasLinks.normalizeSource(source).flatMap { normalized =>
          val mapped = links match
            case M7CanvasLinks.LinksState.Valid(map) => map.get(normalized)
            case _ => None
          mapped
            .orElse(if demo then None else Some(normalized))
            .flatMap { id =>
              if M7CanvasLinks.LegacyIdPattern.matches(id) then
                Some((base + "/conversations/" + M7CanvasLinks.urlSegment(id),
                  demo && id != normalized))
              else None
            }
        }
      }

  /** M8 lane E — the READ-ONLY strict canonical direct link.
   *
   *  A declared read-only surface resolves a conversation URL ONLY from a
   *  STRICT canonical source: a bare canonical lowercase uuid, or
   *  `canvas:<canonical-lowercase-uuid>` (the canonical ConversationId
   *  encoding, core `Creation.CanonicalPrefix`). EVERYTHING else is
   *  REJECTED (None, fail closed):
   *   - demo ids (`dark-forest`, `dark-forest-clone`, `dark-forest-root`)
   *     and ANY other legacy-safe opaque id (conv-oak-target, ...) — these
   *     are NOT canonical uuids;
   *   - an EXPLICIT map — including an IDENTITY map: readonly is
   *     direct-only and NEVER follows an alias, so the PRESENCE of
   *     `data-canvas-links` (valid OR malformed) rejects the whole link
   *     surface;
   *   - malformed or non-UUID sources (run/node ids, `session:`/`agent:`
   *     prefixes, dots, empty).
   *
   *  There is NO inferred root claim id and NO selection-resolution
   *  fallback here: the source is the caller's row/ancestor value, validated
   *  strictly. The returned `linkedDemoExample` flag is ALWAYS false (a
   *  declared read-only surface is never a demo shell). */
  private def readonlyTarget(source: String): Option[(String, Boolean)] =
    if links != M7CanvasLinks.LinksState.Absent then None
    else
      origin.flatMap { base =>
        M7CanvasLinks.normalizeSourceReadonly(source).map { normalized =>
          (base + "/conversations/" + M7CanvasLinks.urlSegment(normalized), false)
        }
      }

object M7CanvasLinks:

  private enum LinksState:
    case Absent, Malformed
    case Valid(map: Map[String, String])

  /** Reads the bootstrap attributes ONCE (before mount). The trusted
   *  `data-readonly` declaration is read here with the SAME read-once
   *  discipline (M8ReadonlySurface) — never re-inferred per frame. */
  def fromRoot(root: Element): M7CanvasLinks =
    val origin =
      Option(root.getAttribute("data-canvas-origin")).flatMap(validateOrigin)
    val links = Option(root.getAttribute("data-canvas-links")) match
      case None => LinksState.Absent
      case Some(raw) => parseLinks(raw)
    val readonly = M8ReadonlySurface.fromRoot(root)
    new M7CanvasLinks(origin, links, readonly)

  // --- validation (JS-regex-safe: no inline (?i) modifier) ----------------

  /** Legacy-safe conversation id (state.js conversationUrl convention). */
  private val LegacyIdPattern = """^[A-Za-z0-9_-]+$""".r

  /** Canonical lowercase uuid (core Validate.isCanonicalUuid shape). */
  private val CanonicalUuid =
    """^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$""".r

  private val CanvasPrefix = "canvas:"

  /** Control/whitespace, query, fragment, backslash, credentials sign. */
  private val UnsafeInOrigin = """[\x00-\x20\x7f?#\\@]""".r

  private val OriginPattern =
    """^(https?)://([A-Za-z0-9.-]+|\[[0-9A-Fa-f:]+\])(:[0-9]+)?(/?)$""".r

  /** Exact canonical normalization; never run-id inference/split/suffix. */
  private def normalizeSource(source: String): Option[String] =
    if CanonicalUuid.matches(source) then Some(source)
    else if source.startsWith(CanvasPrefix) then
      val rest = source.substring(CanvasPrefix.length)
      if CanonicalUuid.matches(rest) then Some(rest) else None
    else if LegacyIdPattern.matches(source) then Some(source)
    else None

  /** M8 lane E — READ-ONLY STRICT canonical normalization: ONLY a bare
   *  canonical lowercase uuid, or `canvas:<canonical-lowercase-uuid>` (the
   *  canonical ConversationId encoding). EVERY other shape is rejected:
   *  legacy/demo ids (dark-forest, conv-oak-target), non-uuid prefixes
   *  (session:/agent:/canvas:not-a-uuid), uppercase uuids, run/node ids,
   *  dots, empty. No legacy-safe pass-through — a read-only surface links
   *  ONLY to a canonical uuid conversation. */
  private def normalizeSourceReadonly(source: String): Option[String] =
    if CanonicalUuid.matches(source) then Some(source)
    else if source.startsWith(CanvasPrefix) then
      val rest = source.substring(CanvasPrefix.length)
      if CanonicalUuid.matches(rest) then Some(rest) else None
    else None

  private def validateOrigin(raw: String): Option[String] =
    if raw.isEmpty then None
    else if UnsafeInOrigin.findFirstIn(raw).isDefined then None
    else
      OriginPattern.findFirstMatchIn(raw.toLowerCase).flatMap { m =>
        val host = m.group(2)
        val portOk = Option(m.group(3)).forall(p =>
          Try(p.substring(1).toInt).toOption.exists(v => v >= 1 && v <= 65535))
        if !portOk then None
        else
          // ACTUAL browser URL parser: rejects invalid IPv6/ports/syntax.
          Try(js.Dynamic.newInstance(js.Dynamic.global.URL)(raw)).toOption
            .flatMap { url =>
              def s(name: String): String =
                url.selectDynamic(name).asInstanceOf[String]
              val ok =
                (s("protocol") == "http:" || s("protocol") == "https:")
                  && s("username").isEmpty && s("password").isEmpty
                  && (s("pathname").isEmpty || s("pathname") == "/")
                  && s("search").isEmpty && s("hash").isEmpty
                  && s("hostname").nonEmpty && s("hostname") == host
              if ok then Some(s("origin")) else None
            }
      }

  /** Strict JSON object; ANY invalidity disables (never a silent fallback). */
  private def parseLinks(raw: String): LinksState =
    Try(js.JSON.parse(raw).asInstanceOf[js.Dynamic]).toOption match
      case None => LinksState.Malformed
      case Some(obj) =>
        val any = obj.asInstanceOf[js.Any]
        val notPlainObject =
          any == null || js.Array.isArray(any) || js.typeOf(obj) != "object"
        if notPlainObject then LinksState.Malformed
        else
          val keys = js.Object.keys(obj.asInstanceOf[js.Object]).toList
          val parsed = keys.map { key =>
            val value = obj.asInstanceOf[js.Dynamic].selectDynamic(key)
            if js.typeOf(value) != "string" then None
            else
              val v = value.asInstanceOf[String]
              normalizeSource(key).flatMap { nk =>
                if LegacyIdPattern.matches(v) then Some((nk, v)) else None
              }
          }
          if parsed.exists(_.isEmpty) then LinksState.Malformed
          else
            val pairs = parsed.flatten
            val conflicting = pairs
              .groupBy(_._1)
              .exists((_, vs) => vs.map(_._2).distinct.length > 1)
            if conflicting then LinksState.Malformed
            else LinksState.Valid(pairs.toMap)

  /** Proper segment encoding (identity for the validated safe alphabet). */
  private def urlSegment(id: String): String =
    js.URIUtils.encodeURIComponent(id)