package darkforest.server

import darkforest.core.ingest.{FieldClock, FieldKey, FieldValue, NodeRecord}
import darkforest.core.{ConversationId, ConversationStatus, NodeId, NodeKind, Ownership, WindowNode, WindowTitle}
import darkforest.wire.Validate
import munit.FunSuite

/**
 * M6 REAL-2 tests — synthetic-only, REAL types, no DB/server/wire I/O:
 *  - the core PRECEDENCE ([[darkforest.core.WindowTitle]]) over synthetic
 *    ingest records (summary > agent assignment > nearest authorized canvas
 *    > missing), presence semantics and non-text safety;
 *  - the THIN server wire boundary ([[M6RunTitle.label]]): control/DEL
 *    normalization, trim, blank omission, missing, and the MIXED-UNICODE
 *    500-UTF-16 bound with surrogate-safe truncation (asserted against the
 *    real `Validate.bounded` wire rule).
 */
class M6RunTitleSpec extends FunSuite:

  // ------------------------------------------------------------- fixtures

  private def rec(entries: (FieldKey, String)*): NodeRecord =
    NodeRecord(born = 0.0, fields = entries.map { case (k, v) =>
      k -> FieldClock(0.0, k.toString, FieldValue.Text(v))
    }.toMap)

  private def node(title: Option[String], id: String = "session:s1"): WindowNode =
    WindowNode(
      id = NodeId(id),
      conversationId = ConversationId("conv-oak-target"),
      depth = 1,
      parentId = Some(NodeId("canvas:c1")),
      kind = NodeKind.Run,
      status = ConversationStatus.Growing,
      archived = false,
      birth = 0L,
      severity = 0L,
      owner = Ownership.Unowned,
      claimRev = 0L,
      ancestorIds = Nil,
      edgeClipped = false,
      descendantCount = 0,
      latestActivity = 0L,
      displayTitle = title,
    )

  private def labeled(title: String): Option[String] = M6RunTitle.label(node(Some(title)))

  /** Well-formedness: every surrogate pair complete, no lone surrogates. */
  private def wellFormed(s: String): Boolean =
    var i = 0
    var ok = true
    while i < s.length && ok do
      val c = s.charAt(i)
      if Character.isHighSurrogate(c) then
        ok = i + 1 < s.length && Character.isLowSurrogate(s.charAt(i + 1))
        i += 2
      else if Character.isLowSurrogate(c) then ok = false
      else i += 1
    ok

  private val emoji = "\uD83E\uDD14" // one code point, TWO UTF-16 units

  // ------------------------------------------------- WindowTitle precedence

  test("recorded summary outranks agent assignment and canvas title") {
    val r = WindowTitle.resolve(
      NodeId("agent:a1"),
      own = Some(rec(FieldKey.Summary -> "S", FieldKey.Assignment -> "A")),
      canvas = Some(rec(FieldKey.Assignment -> "C")),
    )
    assertEquals(r, Some("S"))
  }

  test("agent own assignment outranks the canvas title; agent-only rule") {
    assertEquals(
      WindowTitle.resolve(NodeId("agent:a1"),
        own = Some(rec(FieldKey.Assignment -> "A")),
        canvas = Some(rec(FieldKey.Assignment -> "C"))),
      Some("A"))
    // a SESSION's own assignment is never a heading source (original:
    // only type === "agent") — it falls through to the canvas title
    assertEquals(
      WindowTitle.resolve(NodeId("session:s1"),
        own = Some(rec(FieldKey.Assignment -> "A")),
        canvas = Some(rec(FieldKey.Assignment -> "C"))),
      Some("C"))
    // an agent without its own assignment takes the canvas title
    assertEquals(
      WindowTitle.resolve(NodeId("agent:a1"), own = None,
        canvas = Some(rec(FieldKey.Assignment -> "C"))),
      Some("C"))
  }

  test("canvas node's own assignment IS its title (owner = self)") {
    // canvas param irrelevant for a canvas row
    assertEquals(
      WindowTitle.resolve(NodeId("canvas:c1"),
        own = Some(rec(FieldKey.Assignment -> "T")), canvas = None),
      Some("T"))
    assertEquals(
      WindowTitle.resolve(NodeId("canvas:c1"),
        own = Some(rec(FieldKey.Assignment -> "T")),
        canvas = Some(rec(FieldKey.Assignment -> "Other"))),
      Some("T"))
    // a non-canvas with no canvas record has no title
    assertEquals(
      WindowTitle.resolve(NodeId("session:s1"), own = Some(rec(FieldKey.Assignment -> "A")),
        canvas = None),
      None)
  }

  test("missing, empty and blank semantics (JS truthiness parity)") {
    // nothing present -> None
    assertEquals(WindowTitle.resolve(NodeId("session:s1"), own = None, canvas = None), None)
    // empty strings are ABSENT (JS falsy)
    assertEquals(
      WindowTitle.resolve(NodeId("agent:a1"),
        own = Some(rec(FieldKey.Summary -> "", FieldKey.Assignment -> "")),
        canvas = Some(rec(FieldKey.Assignment -> ""))),
      None)
    // whitespace-only is PRESENT (JS truthy; wire blank-omission is the
    // boundary's job, not the resolver's)
    assertEquals(
      WindowTitle.resolve(NodeId("session:s1"), own = Some(rec(FieldKey.Summary -> " ")),
        canvas = None),
      Some(" "))
  }

  test("non-text field values never leak as a title") {
    val mixed = NodeRecord(0.0, Map(
      FieldKey.Assignment -> FieldClock(0.0, "k", FieldValue.Amount(1.0)),
      FieldKey.Summary -> FieldClock(0.0, "k", FieldValue.Flag(true)),
    ))
    assertEquals(WindowTitle.resolve(NodeId("canvas:c1"), own = Some(mixed), canvas = None), None)
  }

  test("resolution is deterministic across window shifts") {
    def resolve() = WindowTitle.resolve(NodeId("session:s1"),
      own = Some(rec(FieldKey.Assignment -> "A")),
      canvas = Some(rec(FieldKey.Assignment -> "T")))
    assertEquals(resolve(), resolve())
    assertEquals(resolve(), Some("T"))
  }

  // ------------------------------------------------- M6RunTitle.label bounds

  test("missing displayTitle and blank titles are omitted") {
    assertEquals(M6RunTitle.label(node(None)), None)
    assertEquals(M6RunTitle.label(node(Some(""))), None)
    assertEquals(M6RunTitle.label(node(Some("   \t\n "))), None)
  }

  test("C0 controls and DEL normalize to spaces; interior spaces kept") {
    val got = labeled("Ti\ntle\u0000X\u007fEnd  ")
    assertEquals(got, Some("Ti tle X End"))
    got.foreach { s =>
      assert(!s.exists(c => c < ' ' || c == '\u007f'))
      assert(Validate.bounded(s, M6RunTitle.MaxWireTitleChars).isDefined)
    }
  }

  test("short titles pass through untouched") {
    assertEquals(labeled("Canvas Title"), Some("Canvas Title"))
    assertEquals(labeled("  padded  "), Some("padded"))
  }

  test("MIXED UNICODE long bound: 500 UTF-16 units, surrogate-safe") {
    // 250 emoji (500 units) + ASCII tail: exact pair-boundary cut
    val exact = emoji * 250 + "x" * 50
    val a = M6RunTitle.label(node(Some(exact))).get
    assertEquals(a.length, 500)
    assert(Character.isLowSurrogate(a.charAt(a.length - 1))) // complete pair at the cut
    assert(wellFormed(a))
    assert(Validate.bounded(a, M6RunTitle.MaxWireTitleChars).isDefined)

    // 'x' + 300 emoji: unit 499 is a HIGH surrogate -> back off one unit
    val dangling = "x" + emoji * 300
    val b = M6RunTitle.label(node(Some(dangling))).get
    assertEquals(b.length, 499)
    assert(!Character.isHighSurrogate(b.charAt(b.length - 1)))
    assert(wellFormed(b))
    assert(Validate.bounded(b, M6RunTitle.MaxWireTitleChars).isDefined)

    // mixed BMP (CJK) + emoji + ASCII under the bound
    val mixedLong = ("\u6f22" * 200) + (emoji * 100) + ("y" * 300) // 200+200+300 units
    val c = M6RunTitle.label(node(Some(mixedLong))).get
    assert(c.length <= 500)
    assert(wellFormed(c))
    assert(Validate.bounded(c, M6RunTitle.MaxWireTitleChars).isDefined)

    // already-within-bound mixed text is NEVER shortened
    val within = emoji * 100 + "ok"
    assertEquals(M6RunTitle.label(node(Some(within))), Some(within))
  }

  test("wire bound matches Validate.bounded exactly") {
    val s = "z" * 501
    val got = M6RunTitle.label(node(Some(s))).get
    assertEquals(got.length, M6RunTitle.MaxWireTitleChars)
    assert(Validate.bounded(got, M6RunTitle.MaxWireTitleChars).isDefined)
    assertEquals(Validate.bounded(s, M6RunTitle.MaxWireTitleChars), None)
  }

end M6RunTitleSpec
