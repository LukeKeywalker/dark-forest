package darkforest.wire

import darkforest.core.RunInfo
import darkforest.screen.m4.M4Filters

/**
 * Runnable wire tests for the M4-F2 additive READ shapes (wire/m4-contract.md
 * §8): the optional `m2.watch` filter `view` ([[M4ViewCodec]] /
 * [[darkforest.screen.m4.M4Filters.State]]), the optional `m2.history`
 * `rich` flag and the optional [[darkforest.core.RunInfo]] node `info`.
 * Same strictness standard as [[M2WireSpec]] — exact keys, duplicate
 * rejection (the M2 family pre-scan, nested included), bounded identifiers,
 * frozen-shape byte compatibility when the additive keys are absent/default.
 * SYNTHETIC fixtures only. Shared tree: runs under wireJVM AND wireJS.
 */
final class M4ViewCodecSpec extends munit.FunSuite:

  private val sub = "s-m4f2"
  private val gen = Counter.of("1").get

  private def watchJson(view: String): String =
    """{"v":1,"type":"m2.watch","subId":"s-m4f2","generation":"1","anchor":null,""" +
    s""""before":10,"after":5,"depth":8,"layout":"workspace-v1","stage":"full","folds":[]$view}"""

  private val lastTime = """"time":{"kind":"last","seconds":3600}"""

  private val fullView: String =
    s""","view":{"search":"err","excludedWorkspaces":["piny"],""" +
    s""""excludedOutcomes":["finished"],"excludedActions":["idle"],""" +
    s""""failedOnly":true,"unclaimedOnly":false,""" + lastTime + "}"

  private val info = RunInfo(
    workspace = "oak", state = "running", activity = Some("tool"), badge = "",
    used = Some(12.5), capacity = Some(100.0), input = Some(3.0), output = Some(7.5),
    runSeconds = Some(42.0), waitUntil = None,
  )

  private def nodeJson(info: String): String =
    s"""{"id":"n-oak-a-1","born":1700000000.5,"state":"failed","parent":"n-oak-a",""" +
    s""""conversation":"conv-oak-target","assignment":"oak target","badge":"failed",""" +
    s""""depth":1,"severity":2,"slot":3$info}"""

  private def infoJson(value: String): String = s""","info":$value"""

  private def openedWith(node: String): String =
    s"""{"v":1,"type":"m2.opened","subId":"$sub","generation":"1","seq":0,"total":1,""" +
    s""""stage":"full","band":"geometry","watermark":"1","nodes":[$node]}"""

  private def decodeWatch(view: String): Either[WireError, M2ClientFrame] =
    M2Codec.decodeClient(watchJson(view))

  // ------------------------------------------------------------------ frozen-shape compatibility

  test("frozen watch/history/node JSON is byte-identical when the additive keys are absent") {
    // No view: the encoded frame carries NO "view" key (frozen shape).
    val frozen = M2ClientFrame.Watch(sub, gen, None, 0, 249, 8, "workspace-v1",
      darkforest.screen.m2.ZoomStage.Compact, Nil)
    val frozenJson = M2Codec.encodeClient(frozen)
    assert(!frozenJson.contains("\"view\""))
    assertEquals(M2Codec.decodeClient(frozenJson), Right(frozen))
    // Hand-written frozen-era JSON (no view key) still decodes to view = None.
    val legacy = decodeWatch("")
    assert(legacy.exists {
      case M2ClientFrame.Watch(_, _, _, _, _, _, _, _, _, v) => v.isEmpty
      case _ => false
    })
    // No rich: the encoded history frame carries NO "rich" key.
    val hist = M2ClientFrame.History(sub, gen, "n-oak-a", None, 5)
    val histJson = M2Codec.encodeClient(hist)
    assert(!histJson.contains("\"rich\""))
    assertEquals(M2Codec.decodeClient(histJson), Right(hist))
    // No info: a node frame without the key decodes to info = None and the
    // re-encoded frame carries NO "info" key (frozen record shape).
    val part = M2Codec.decodeServer(openedWith(nodeJson("")))
    assert(part.isRight)
    assert(part.exists {
      case M2ServerFrame.Opened(_, _, _, _, _, _, _, nodes) => nodes.head.info.isEmpty
      case _ => false
    })
    assert(!M2Codec.encodeServer(part.getOrElse(
      throw IllegalArgumentException("fixture"))).contains("\"info\""))
  }

  // ------------------------------------------------------------------ view round-trips

  test("m2.watch round-trips with every filter field and time kind") {
    val view = M4Filters.State(
      search = "err",
      excludedWorkspaces = Set("piny"),
      excludedOutcomes = Set("finished"),
      excludedActions = Set("idle"),
      failedOnly = true,
      unclaimedOnly = false,
      time = M4Filters.TimeRange.Last(3600L),
    )
    val frame = M2ClientFrame.Watch(sub, gen, Some("conv-oak-target"), 100, 50, 8,
      "workspace-v1", darkforest.screen.m2.ZoomStage.Full, Nil, Some(view))
    assertEquals(M2Codec.decodeClient(M2Codec.encodeClient(frame)), Right(frame))
    // Every time kind round-trips.
    for time <- List(M4Filters.TimeRange.All, M4Filters.TimeRange.Last(604800L),
        M4Filters.TimeRange.Custom(0.0, 1700000000.5)) do
      val f = M2ClientFrame.Watch(sub, gen, Some("conv-oak-target"), 100, 50, 8,
        "workspace-v1", darkforest.screen.m2.ZoomStage.Full, Nil,
        Some(view.copy(time = time)))
      assertEquals(M2Codec.decodeClient(M2Codec.encodeClient(f)), Right(f))
    // A default (empty) view round-trips too; the key is still emitted.
    val emptyView = M2ClientFrame.Watch(sub, gen, None, 0, 249, 8, "workspace-v1",
      darkforest.screen.m2.ZoomStage.Compact, Nil, Some(M4Filters.State()))
    val emptyJson = M2Codec.encodeClient(emptyView)
    assert(emptyJson.contains("\"view\""))
    assertEquals(M2Codec.decodeClient(emptyJson), Right(emptyView))
    // "view": null is the frozen default (None).
    assert(decodeWatch(""","view":null""").isRight)
    // The raw hand-written view fixture decodes to the exact State.
    assert(decodeWatch(fullView).exists {
      case M2ClientFrame.Watch(_, _, _, _, _, _, _, _, _, v) => v.contains(view)
      case _ => false
    })
  }

  test("view bounds: search, exclusion sets and seconds ranges") {
    // Search at the 180-char bound accepted; one over refused.
    val okSearch = "s" * M4Filters.MaxSearchLength
    val badSearch = "s" * (M4Filters.MaxSearchLength + 1)
    assert(decodeWatch(fullView.replace("err", okSearch)).isRight)
    assert(decodeWatch(fullView.replace("err", badSearch)).isLeft)
    // Exclusion sets: 64 entries accepted, 65 refused; empty entry refused;
    // entry over 64 chars refused.
    def setJson(n: Int): String =
      (1 to n).map(i => s""""x$i"""").mkString("[", ",", "]")
    assert(decodeWatch(fullView.replace("""["piny"]""", setJson(64))).isRight)
    assert(decodeWatch(fullView.replace("""["piny"]""", setJson(65))).isLeft)
    assert(decodeWatch(fullView.replace("""["piny"]""", """[""]""")).isLeft)
    assert(decodeWatch(fullView.replace("""["piny"]""", s"""["${"x" * 65}"]""")).isLeft)
    // last seconds: 0, negative, float and above the one-year bound refused.
    for seconds <- List("0", "-5", "1.5", s"${M4ViewCodec.Limits.MaxDurationSeconds + 1}", "1e999") do
      assert(decodeWatch(fullView.replace(lastTime,
        s""""time":{"kind":"last","seconds":$seconds}""")).isLeft)
    // The exact bound and 1 are accepted.
    assert(decodeWatch(fullView.replace(lastTime,
      s""""time":{"kind":"last","seconds":${M4ViewCodec.Limits.MaxDurationSeconds}}""")).isRight)
    assert(decodeWatch(fullView.replace(lastTime,
      """"time":{"kind":"last","seconds":1}""")).isRight)
    // custom: from > to, negative refused; equality accepted.
    assert(decodeWatch(fullView.replace(lastTime,
      """"time":{"kind":"custom","from":10.0,"to":5.0}""")).isLeft)
    assert(decodeWatch(fullView.replace(lastTime,
      """"time":{"kind":"custom","from":-1.0,"to":5.0}""")).isLeft)
    assert(decodeWatch(fullView.replace(lastTime,
      """"time":{"kind":"custom","from":5.0,"to":5.0}""")).isRight)
  }

  test("view refuses unknown keys (no client time source) and malformed shapes") {
    // A client-supplied clock/`now` is an unknown key by construction — both
    // inside the time object and at the view level.
    assert(decodeWatch(fullView.replace(lastTime,
      """"time":{"kind":"last","seconds":3600,"now":1700000000.0}""")).isLeft)
    assert(decodeWatch(fullView.replace("\"time\":", "\"now\":1700000000.0,\"time\":")).isLeft)
    // Unknown time kind and mixed-kind keys refused.
    assert(decodeWatch(fullView.replace("\"kind\":\"last\"", "\"kind\":\"rolling\"")).isLeft)
    assert(decodeWatch(fullView.replace(lastTime,
      """"time":{"kind":"all","seconds":3600}""")).isLeft)
    // Every State field is required inside the view object.
    assert(decodeWatch(fullView.replace("," + lastTime, "")).isLeft)
    assert(decodeWatch(fullView.replace("\"failedOnly\":true,", "")).isLeft)
    // Wrong types refused.
    assert(decodeWatch(fullView.replace("\"search\":\"err\"", "\"search\":5")).isLeft)
    assert(decodeWatch(fullView.replace("\"failedOnly\":true", "\"failedOnly\":\"yes\"")).isLeft)
    assert(decodeWatch(fullView.replace("""["piny"]""", "\"piny\"")).isLeft)
    // The view must be an object.
    assert(decodeWatch(""","view":3""").isLeft)
    // Duplicate keys at ANY depth are refused (the M2 family frame pre-scan).
    assert(decodeWatch(fullView.replace("\"search\":\"err\"",
      "\"search\":\"err\",\"search\":\"err\"")).isLeft)
  }

  // ------------------------------------------------------------------ rich flag

  test("m2.history transports rich; the default keeps the frozen shape") {
    val rich = M2ClientFrame.History(sub, gen, "n-oak-a", Some("cursor-1"), 5, rich = true)
    val json = M2Codec.encodeClient(rich)
    assert(json.contains("\"rich\":true"))
    assertEquals(M2Codec.decodeClient(json), Right(rich))
    // Absent / null decode to the frozen default; a non-boolean is refused.
    assert(M2Codec.decodeClient(M2Codec.encodeClient(
      M2ClientFrame.History(sub, gen, "n-oak-a", None, 5))).isRight)
    assert(M2Codec.decodeClient(
      s"""{"v":1,"type":"m2.history","subId":"$sub","generation":"1","nodeId":"n-oak-a","cursor":null,"limit":5,"rich":null}""").isRight)
    assert(M2Codec.decodeClient(
      s"""{"v":1,"type":"m2.history","subId":"$sub","generation":"1","nodeId":"n-oak-a","cursor":null,"limit":5,"rich":"true"}""").isLeft)
    assert(M2Codec.decodeClient(
      s"""{"v":1,"type":"m2.history","subId":"$sub","generation":"1","nodeId":"n-oak-a","cursor":null,"limit":5,"actor":"ana"}""").isLeft)
  }

  // ------------------------------------------------------------------ node info

  test("m2 node info round-trips with null optionals and bounded numerics") {
    // Full record with info, inside a real opened frame.
    val opened = M2ServerFrame.Opened(sub, gen, 0, 1, darkforest.screen.m2.ZoomStage.Full,
      darkforest.screen.m2.BandKind.Geometry, Counter.of("1").get,
      List(M2NodeRecord("n-oak-a-1", 1700000000.5, "failed", Some("n-oak-a"),
        Some("conv-oak-target"), Some("oak target"), "failed", 1, 2, 3, false,
        Some(false), None, None, None, Some(info))))
    val json = M2Codec.encodeServer(opened)
    assert(json.contains("\"info\""))
    assertEquals(M2Codec.decodeServer(json), Right(opened))
    // All-null numerics and the empty default workspace/badge round-trip.
    val bare = info.copy(workspace = "", badge = RunInfo.BadgeNone, activity = None,
      used = None, capacity = None, input = None, output = None, runSeconds = None,
      waitUntil = Some(0.0))
    val barePart = M2Codec.decodeServer(openedWith(nodeJson(infoJson(M4ViewCodec.encodeInfo(bare).render()))))
    assert(barePart.isRight)
    assert(barePart.exists {
      case M2ServerFrame.Opened(_, _, _, _, _, _, _, nodes) => nodes.head.info.contains(bare)
      case _ => false
    })
    // Negative, non-finite and over-2^53 numerics refused; a string refused.
    // (2^53+1 is NOT usable here: it rounds DOWN to exactly 2^53 as a Double,
    // the exact JS-number semantics the bound accepts; 2^53+2 is the smallest
    // representable value strictly over the bound.)
    for bad <- List("-1.0", "1e999", "9007199254740994.0", "\"7\"") do
      assert(M2Codec.decodeServer(openedWith(nodeJson(infoJson(
        s"""{"workspace":"oak","state":"running","activity":null,"badge":"","used":$bad,""" +
        """"capacity":null,"input":null,"output":null,"runSeconds":null,"waitUntil":null}""")))).isLeft)
    // Zero and the exact 2^53 bound accepted.
    assert(M2Codec.decodeServer(openedWith(nodeJson(infoJson(
      s"""{"workspace":"oak","state":"running","activity":null,"badge":"","used":0,""" +
      """"capacity":9007199254740992.0,"input":null,"output":null,"runSeconds":null,"waitUntil":null}""")))).isRight)
  }

  test("info refuses unknown, missing and malformed keys (no producer data surface)") {
    // Parent/transcript/producer-id keys are unrepresentable: refused.
    for extra <- List(""","parent":"n-oak-a"""", ""","transcript":"secret"""", ""","producerId":"p1"""") do
      assert(M4ViewCodec.decodeInfo(ujson.read(
        s"""{"workspace":"oak","state":"running","activity":null,"badge":"","used":null,""" +
        s""""capacity":null,"input":null,"output":null,"runSeconds":null,"waitUntil":null$extra}""")).isLeft)
    // Every one of the ten fields is required.
    for drop <- List("workspace", "state", "activity", "badge", "used", "capacity",
        "input", "output", "runSeconds", "waitUntil") do
      val all = s"""{"workspace":"oak","state":"running","activity":"tool","badge":"b",""" +
        s""""used":1.0,"capacity":2.0,"input":3.0,"output":4.0,"runSeconds":5.0,"waitUntil":6.0}"""
      val obj = ujson.read(all).obj
      obj.remove(drop)
      assert(M4ViewCodec.decodeInfo(obj).isLeft)
    // Empty activity refused (null is the only empty form); over-bound text refused.
    assert(M4ViewCodec.decodeInfo(ujson.read(
      s"""{"workspace":"oak","state":"running","activity":"","badge":"","used":null,""" +
      """"capacity":null,"input":null,"output":null,"runSeconds":null,"waitUntil":null}""")).isLeft)
    assert(M4ViewCodec.decodeInfo(ujson.read(
      s"""{"workspace":"${"w" * 65}","state":"running","activity":null,"badge":"","used":null,""" +
      """"capacity":null,"input":null,"output":null,"runSeconds":null,"waitUntil":null}""")).isLeft)
    // A non-object info is refused; duplicate keys inside info are refused.
    assert(M4ViewCodec.decodeInfo(ujson.read("3")).isLeft)
    assert(M2Codec.decodeServer(openedWith(nodeJson(
      """{"workspace":"oak","workspace":"oak","state":"running","activity":null,"badge":"",""" +
      """"used":null,"capacity":null,"input":null,"output":null,"runSeconds":null,"waitUntil":null}"""))).isLeft)
  }