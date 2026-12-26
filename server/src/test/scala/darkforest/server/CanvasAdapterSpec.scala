package darkforest.server

import cats.effect.unsafe.implicits.global
import cats.effect.IO
import darkforest.core.{CreationConfig, SyntheticSeed}

import java.io.{BufferedReader, InputStreamReader, OutputStreamWriter, PrintWriter}
import java.net.{InetAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.util.control.NonFatal

/**
 * M3 fake Canvas adapter tests (server/m3-outbox.md §3/§5/§6/§7). Synthetic-only:
 *   - the DEFAULT in-process [[FakeCanvasAdapter]] (deterministic registration checks for
 *     the `oak` workspace and the `gardener`/`scout` profiles; CAPPED lookup history);
 *   - the [[LoopbackCanvasAdapter]] against an IN-TEST JVM stub server speaking the EXACT §6
 *     protocol v2 (nonce-free hello; hello-ok carrying the per-run nonce; strict replies:
 *     protocol == 1, exact key sets, no duplicate keys, strict UTF-8, echoed workspaceId/
 *     profile on accepted/found). The stub binds 127.0.0.1 ONLY and tests NEVER probe
 *     unowned ports (every stub owns its ephemeral loopback port; connect-failure handling
 *     is covered at the WORKER level via a scripted adapter in CreationWorkerSpec);
 *   - [[ServerConfig]] env validation for the M3 fake-Canvas selection.
 * All waits are bounded; no test may hang. NOT run in this static-only slot.
 */
class CanvasAdapterSpec extends munit.FunSuite:

  private val Nonce = "0123456789abcdef0123456789abcdef" // 32 lowercase hex chars
  private val OtherNonce = "fedcba9876543210fedcba9876543210"
  private val U1 = "6f9c2b45-1e2a-4c73-9d81-0a5b6c7d8e9f"
  private val U2 = "1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081"
  private val AdapterTimeoutMs = 500L

  private def runIO[A](io: IO[A]): A = io.unsafeRunSync()

  private def createRequest(
      uuid: String,
      workspace: String = "oak",
      profile: String = "scout",
      conversationId: Option[String] = None,
  ): CanvasCreateRequest =
    CanvasCreateRequest("main", uuid, conversationId.getOrElse(s"canvas:$uuid"), workspace,
      profile)

  // ------------------------------------------------------------------ in-process fake

  test("fake adapter: registered oak + scout/gardener create; lookup is Found/NotFound") {
    val fake = new FakeCanvasAdapter()
    assertEquals(runIO(fake.create(createRequest(U1))), CanvasCreateReply.Accepted)
    assertEquals(runIO(fake.create(createRequest(U2, profile = "gardener"))),
      CanvasCreateReply.Accepted)
    assertEquals(runIO(fake.lookup(U1, "oak", "scout")), CanvasLookupReply.Found)
    assertEquals(runIO(fake.lookup(U2, "oak", "gardener")), CanvasLookupReply.Found)
    assertEquals(
      runIO(fake.lookup("ffffffff-ffff-4fff-8fff-ffffffffffff", "oak", "scout")),
      CanvasLookupReply.NotFound)
  }

  test("fake adapter: registration checks are DEFINITE refusals with the closed codes") {
    val fake = new FakeCanvasAdapter()
    assertEquals(runIO(fake.create(createRequest(U1, workspace = "maple"))),
      CanvasCreateReply.Refused(CanvasReasons.UnknownWorkspace))
    assertEquals(runIO(fake.create(createRequest(U1, profile = "painter"))),
      CanvasCreateReply.Refused(CanvasReasons.UnknownProfile))
    // Broken uuid <-> canonical-id binding.
    assertEquals(
      runIO(fake.create(createRequest(U1, conversationId = Some("canvas:other")))),
      CanvasCreateReply.Refused(CanvasReasons.UuidMismatch))
    assertEquals(
      runIO(fake.create(createRequest("uuid-0001"))),
      CanvasCreateReply.Refused(CanvasReasons.UuidMismatch))
    // A refused create is NEVER recorded: lookup stays NotFound.
    assertEquals(runIO(fake.lookup(U1, "oak", "scout")), CanvasLookupReply.NotFound)
  }

  test("fake adapter: a found answer whose recorded binding mismatches is AMBIGUOUS") {
    val fake = new FakeCanvasAdapter()
    runIO(fake.create(createRequest(U1, workspace = "oak", profile = "scout")))
    // Same uuid, DIFFERENT expected profile: the worker reacts with Uncertain, never Found.
    intercept[CanvasIoError](runIO(fake.lookup(U1, "oak", "gardener")))
  }

  test("fake adapter: lookup history is CAPPED (oldest evicted; synthetic bound only)") {
    val fake = new FakeCanvasAdapter(historyCap = 4)
    val uuids = List(
      "aaaaaaaa-0000-4000-8000-000000000001",
      "aaaaaaaa-0000-4000-8000-000000000002",
      "aaaaaaaa-0000-4000-8000-000000000003",
      "aaaaaaaa-0000-4000-8000-000000000004",
      "aaaaaaaa-0000-4000-8000-000000000005",
    )
    uuids.foreach(u => runIO(fake.create(createRequest(u))))
    // The OLDEST entry was evicted by the 5th insert; the newest four remain.
    assertEquals(runIO(fake.lookup(uuids.head, "oak", "scout")), CanvasLookupReply.NotFound)
    uuids.tail.foreach(u =>
      assertEquals(runIO(fake.lookup(u, "oak", "scout")), CanvasLookupReply.Found))
  }

  test("fake adapter: custom config restricts registration independently") {
    val restricted = new FakeCanvasAdapter(CreationConfig.Synthetic.copy(
      registeredWorkspaces = Set(SyntheticSeed.oak),
      registeredProfiles = Set("scout"), // gardener NOT registered here
    ))
    assertEquals(runIO(restricted.create(createRequest(U1, profile = "scout"))),
      CanvasCreateReply.Accepted)
    assertEquals(runIO(restricted.create(createRequest(U1, profile = "gardener"))),
      CanvasCreateReply.Refused(CanvasReasons.UnknownProfile))
  }

  // ------------------------------------------------------------------ loopback stub peer

  private enum HelloMode:
    case Normal
    case Silent
    case Garbage
    case Oversized

  private object StubCanvasServer:
    /** accepted: EXACT keys incl. the echoed binding (uuid + workspaceId + profile). */
    def accepted(uuid: String, ws: String, profile: String): String =
      s"""{"kind":"create-result","protocol":1,"uuid":"$uuid","result":"accepted",""" +
      s""""workspaceId":"$ws","profile":"$profile"}"""
    /** refused: EXACT keys incl. `code` — and ONLY here. */
    def refused(uuid: String, code: String): String =
      s"""{"kind":"create-result","protocol":1,"uuid":"$uuid","result":"refused","code":"$code"}"""
    /** found: echoes the RECORDED binding; anything else: not-found. */
    def found(uuid: String, recorded: Option[(String, String)]): String =
      recorded match
        case Some((ws, profile)) =>
          s"""{"kind":"lookup-result","protocol":1,"uuid":"$uuid","result":"found",""" +
          s""""workspaceId":"$ws","profile":"$profile"}"""
        case None =>
          s"""{"kind":"lookup-result","protocol":1,"uuid":"$uuid","result":"not-found"}"""

  /**
   * In-test stand-in for the e2e Node stub: binds 127.0.0.1 ONLY (owns its ephemeral port),
   * speaks the EXACT §6 protocol v2 — hello (no nonce) → hello-ok WITH the per-run nonce →
   * ONE action — records every action and the recorded creates, and supports the fault
   * knobs the specs inject. Bounded: daemon thread + join bound on stop.
   */
  private final class StubCanvasServer(
      helloOkNonce: Option[String] = Some(Nonce), // None ⇒ the nonce key is OMITTED
      helloMode: HelloMode = HelloMode.Normal,
      createResultFn: (String, String, String) => String = StubCanvasServer.accepted,
      lookupResultFn: (String, Option[(String, String)]) => String = StubCanvasServer.found,
      rawActionReply: Option[Array[Byte]] = None, // malformed-UTF-8 injection
      trickleActionReply: Boolean = false, // one byte per 20ms: wall-clock-bound probe
  ):
    private val serverSocket = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    val port: Int = serverSocket.getLocalPort
    val receivedActions = new ConcurrentLinkedQueue[String]()
    val receivedHello = new AtomicReference[String]("")
    private val recorded = new ConcurrentHashMap[String, (String, String)]()
    private val running = new AtomicBoolean(true)

    private val thread = new Thread(() => acceptLoop())
    thread.setDaemon(true)
    thread.start()

    def stop(): Unit =
      running.set(false)
      try serverSocket.close() catch case _: Throwable => ()
      thread.join(2000)
      ()

    private def acceptLoop(): Unit =
      while running.get() do
        try
          val socket = serverSocket.accept()
          try handle(socket)
          catch case _: Throwable => ()
          finally try socket.close() catch case _: Throwable => ()
        catch
          case _: Throwable =>
            if running.get() then () // close-driven exit; bounded

    private def handle(socket: Socket): Unit =
      val in = new BufferedReader(
        new InputStreamReader(socket.getInputStream, StandardCharsets.UTF_8))
      val out = new PrintWriter(
        new OutputStreamWriter(socket.getOutputStream, StandardCharsets.UTF_8), true)
      helloMode match
        case HelloMode.Silent => () // never reply: the client times out (handshake failure)
        case HelloMode.Garbage => out.print("this is not json\n"); out.flush()
        case HelloMode.Oversized => out.print("x" * 5000 + "\n"); out.flush()
        case HelloMode.Normal =>
          val helloLine = in.readLine()
          if helloLine == null then return
          receivedHello.set(helloLine)
          // hello-ok carries the per-run nonce (proof for the client that this peer is
          // THIS run's stub). helloOkNonce = None omits the key (malformed key set).
          // Built with ujson itself: valid JSON by construction; key order = insertion.
          val withNonce = helloOkNonce.fold(ujson.Obj(
            "kind" -> ujson.Str("hello-ok"),
            "protocol" -> ujson.Num(1),
            "synthetic" -> ujson.Bool(true),
          )) { n =>
            ujson.Obj(
              "kind" -> ujson.Str("hello-ok"),
              "protocol" -> ujson.Num(1),
              "synthetic" -> ujson.Bool(true),
              "nonce" -> ujson.Str(n),
            )
          }
          out.print(withNonce.render() + "\n")
          out.flush()
      // Action phase (only reached after a valid hello-ok in Normal mode).
      val actionLine = in.readLine()
      if actionLine != null then
        receivedActions.add(actionLine)
        val (kind, uuid, ws, profile) = parseAction(actionLine)
        rawActionReply match
          case Some(bytes) =>
            val raw = socket.getOutputStream
            raw.write(bytes)
            raw.write('\n'.toInt)
            raw.flush()
          case None =>
            val reply = kind match
              case "create" =>
                recorded.put(uuid, (ws, profile))
                createResultFn(uuid, ws, profile)
              case "lookup" => lookupResultFn(uuid, Option(recorded.get(uuid)))
              case _ => """{"kind":"error","protocol":1}"""
            if trickleActionReply then
              // Wall-clock probe: ONE byte per 20ms — SO_TIMEOUT never fires between bytes,
              // only the client's wall-clock deadline can bound this stream.
              val raw = socket.getOutputStream
              reply.getBytes(StandardCharsets.UTF_8).foreach { b =>
                try
                  raw.write(b)
                  raw.flush()
                  Thread.sleep(20)
                catch case _: Throwable => ()
              }
              try raw.write('\n'.toInt) catch case _: Throwable => ()
              try raw.flush() catch case _: Throwable => ()
            else
              out.print(reply + "\n")
              out.flush()

    private def parseAction(line: String): (String, String, String, String) =
      try
        ujson.read(line) match
          case obj: ujson.Obj =>
            def str(key: String): String =
              obj.value.get(key).collect { case ujson.Str(s) => s }.getOrElse("")
            (str("kind"), str("uuid"), str("workspaceId"), str("profile"))
          case _ => ("", "", "", "")
      catch case NonFatal(_) => ("", "", "", "")

  private def loopbackAdapter(port: Int, timeoutMs: Long = AdapterTimeoutMs): LoopbackCanvasAdapter =
    new LoopbackCanvasAdapter(port, Nonce, timeoutMs)

  test("loopback adapter: create + lookup round-trip; hello carries NO nonce; binding echoed") {
    val stub = new StubCanvasServer()
    try
      val adapter = loopbackAdapter(stub.port)
      assertEquals(runIO(adapter.create(createRequest(U1))), CanvasCreateReply.Accepted)
      assertEquals(runIO(adapter.lookup(U1, "oak", "scout")), CanvasLookupReply.Found)
      // The client NEVER sends the per-run nonce to the listener.
      assert(!stub.receivedHello.get().contains(Nonce),
        "client hello must not carry the nonce")
      // The stub recorded BOTH actions with the right payloads (one connection per action).
      assertEquals(stub.receivedActions.size(), 2)
      val createLine = stub.receivedActions.peek()
      assert(createLine.contains("\"kind\":\"create\""))
      assert(createLine.contains(U1))
      assert(createLine.contains("\"workspaceId\":\"oak\""))
      assert(createLine.contains("\"profile\":\"scout\""))
      assert(createLine.contains(s"\"conversationId\":\"canvas:$U1\""))
    finally stub.stop()
  }

  test("loopback adapter: lookup not-found round-trip (never-created uuid)") {
    val stub = new StubCanvasServer()
    try
      val adapter = loopbackAdapter(stub.port)
      assertEquals(runIO(adapter.lookup(U2, "oak", "scout")), CanvasLookupReply.NotFound)
    finally stub.stop()
  }

  test("loopback adapter: hello-ok WITHOUT the nonce → DEFINITE; no action sent") {
    val stub = new StubCanvasServer(helloOkNonce = None)
    try
      val adapter = loopbackAdapter(stub.port)
      intercept[CanvasHandshakeError](runIO(adapter.create(createRequest(U1))))
      assertEquals(stub.receivedActions.size(), 0) // the create was NEVER sent
    finally stub.stop()
  }

  test("loopback adapter: hello-ok with a FOREIGN nonce → DEFINITE; no action sent") {
    // The stub's hello-ok carries a nonce from ANOTHER run: the client must reject it
    // (it proves nothing about THIS run) and never send the action.
    val stub = new StubCanvasServer(helloOkNonce = Some(OtherNonce))
    try
      val adapter = loopbackAdapter(stub.port)
      intercept[CanvasHandshakeError](runIO(adapter.create(createRequest(U1))))
      assertEquals(stub.receivedActions.size(), 0)
    finally stub.stop()
  }

  test("loopback adapter: garbage / oversized / silent hello → DEFINITE handshake failure") {
    val garbage = new StubCanvasServer(helloMode = HelloMode.Garbage)
    try
      intercept[CanvasHandshakeError](
        runIO(loopbackAdapter(garbage.port).create(createRequest(U1))))
    finally garbage.stop()

    val oversized = new StubCanvasServer(helloMode = HelloMode.Oversized)
    try
      intercept[CanvasHandshakeError](
        runIO(loopbackAdapter(oversized.port).create(createRequest(U1))))
    finally oversized.stop()

    val silent = new StubCanvasServer(helloMode = HelloMode.Silent)
    try
      intercept[CanvasHandshakeError](
        runIO(loopbackAdapter(silent.port).create(createRequest(U1))))
    finally silent.stop()
  }

  test("loopback adapter: mismatched uuid / malformed / oversized ACTION replies are AMBIGUOUS") {
    // Mismatched uuid in the reply.
    val mismatched = new StubCanvasServer(
      createResultFn = (uuid, ws, profile) => StubCanvasServer.accepted(U2, ws, profile))
    try
      intercept[CanvasIoError](runIO(loopbackAdapter(mismatched.port).create(createRequest(U1))))
    finally mismatched.stop()

    // Malformed JSON.
    val malformed = new StubCanvasServer(createResultFn = (_, _, _) => "{not json")
    try
      intercept[CanvasIoError](runIO(loopbackAdapter(malformed.port).create(createRequest(U1))))
    finally malformed.stop()

    // Oversized reply (> the 4096-byte bound).
    val oversized = new StubCanvasServer(
      createResultFn = (uuid, ws, profile) =>
        StubCanvasServer.accepted(uuid, ws, profile) + "x" * 5000)
    try
      intercept[CanvasIoError](runIO(loopbackAdapter(oversized.port).create(createRequest(U1))))
    finally oversized.stop()
  }

  test("loopback adapter: reply protocol != 1 is AMBIGUOUS (every reply is checked)") {
    val wrongProtocol = new StubCanvasServer(
      createResultFn = (uuid, ws, profile) =>
        s"""{"kind":"create-result","protocol":2,"uuid":"$uuid","result":"accepted",""" +
        s""""workspaceId":"$ws","profile":"$profile"}""")
    try
      intercept[CanvasIoError](runIO(loopbackAdapter(wrongProtocol.port).create(createRequest(U1))))
    finally wrongProtocol.stop()
  }

  test("loopback adapter: duplicate top-level keys are rejected (AMBIGUOUS)") {
    val duplicateKeys = new StubCanvasServer(
      createResultFn = (uuid, ws, profile) =>
        s"""{"kind":"create-result","protocol":1,"uuid":"$uuid","result":"accepted",""" +
        s""""workspaceId":"$ws","profile":"$profile","uuid":"$uuid"}""")
    try
      intercept[CanvasIoError](runIO(loopbackAdapter(duplicateKeys.port).create(createRequest(U1))))
    finally duplicateKeys.stop()
  }

  test("loopback adapter: malformed UTF-8 in an action reply is AMBIGUOUS") {
    // 0xC3 0x28 is an invalid 2-byte UTF-8 sequence — strict decoding rejects it.
    val malformedUtf8 = new StubCanvasServer(
      rawActionReply = Some(Array(0xC3.toByte, 0x28.toByte)))
    try
      intercept[CanvasIoError](runIO(loopbackAdapter(malformedUtf8.port).create(createRequest(U1))))
    finally malformedUtf8.stop()
  }

  test("loopback adapter: unknown reply kind is AMBIGUOUS") {
    val weird = new StubCanvasServer(
      createResultFn = (_, _, _) => """{"kind":"shutdown","protocol":1}""")
    try
      intercept[CanvasIoError](runIO(loopbackAdapter(weird.port).create(createRequest(U1))))
    finally weird.stop()
  }

  test("loopback adapter: accepted/found with mismatched workspaceId or profile is AMBIGUOUS") {
    // accepted reply echoes a DIFFERENT workspace than the job.
    val wrongWorkspace = new StubCanvasServer(
      createResultFn = (uuid, _, profile) => StubCanvasServer.accepted(uuid, "maple", profile))
    try
      intercept[CanvasIoError](runIO(loopbackAdapter(wrongWorkspace.port).create(createRequest(U1))))
    finally wrongWorkspace.stop()

    // accepted reply echoes a DIFFERENT profile than the job.
    val wrongProfile = new StubCanvasServer(
      createResultFn = (uuid, ws, _) => StubCanvasServer.accepted(uuid, ws, "gardener"))
    try
      intercept[CanvasIoError](runIO(loopbackAdapter(wrongProfile.port).create(createRequest(U1))))
    finally wrongProfile.stop()

    // found reply echoes a DIFFERENT binding than the dispatched job expects.
    val wrongFound = new StubCanvasServer(
      lookupResultFn = (uuid, _) =>
        s"""{"kind":"lookup-result","protocol":1,"uuid":"$uuid","result":"found",""" +
        s""""workspaceId":"maple","profile":"gardener"}""")
    try
      intercept[CanvasIoError](runIO(loopbackAdapter(wrongFound.port).lookup(U1, "oak", "scout")))
    finally wrongFound.stop()
  }

  test("loopback adapter: refusal codes pass through the closed set; unknown codes collapse") {
    val known = new StubCanvasServer(
      createResultFn = (uuid, _, _) => StubCanvasServer.refused(uuid, "unknownWorkspace"))
    try
      assertEquals(runIO(loopbackAdapter(known.port).create(createRequest(U1))),
        CanvasCreateReply.Refused("unknownWorkspace"))
    finally known.stop()

    val unknown = new StubCanvasServer(
      createResultFn = (uuid, _, _) => StubCanvasServer.refused(uuid, "peer-internal-code"))
    try
      assertEquals(runIO(loopbackAdapter(unknown.port).create(createRequest(U1))),
        CanvasCreateReply.Refused(CanvasReasons.Refused))
    finally unknown.stop()
  }

  test("loopback adapter: a TRICKLE reply stream is bounded by the wall-clock budget") {
    // SO_TIMEOUT alone cannot bound a stream that trickles one byte under the timeout; the
    // client's per-phase WALL-CLOCK deadline must cut it. Stub: 20ms per byte (≈600ms for
    // the reply); client budget: 200ms. The abort must land well before the stream ends.
    val stub = new StubCanvasServer(trickleActionReply = true)
    try
      val adapter = loopbackAdapter(stub.port, timeoutMs = 200L)
      val start = System.nanoTime()
      intercept[CanvasIoError](runIO(adapter.create(createRequest(U1))))
      val elapsedMs = (System.nanoTime() - start) / 1000000L
      assert(elapsedMs < 500L, s"trickle stream was not cut by the wall-clock budget: ${elapsedMs}ms")
      assert(elapsedMs >= 150L, s"wall-clock cut fired suspiciously early: ${elapsedMs}ms")
    finally stub.stop()
  }

  test("loopback adapter: constructor refuses out-of-range ports (no dead-port probing)") {
    // Tests NEVER probe unowned ports; the port-range guard is validated structurally.
    intercept[IllegalArgumentException](new LoopbackCanvasAdapter(1023, Nonce, 500L))
    intercept[IllegalArgumentException](new LoopbackCanvasAdapter(65536, Nonce, 500L))
    intercept[IllegalArgumentException](new LoopbackCanvasAdapter(45678, "", 500L))
  }

  // ------------------------------------------------------------------ ServerConfig §5

  private val BaseEnv: Map[String, String] =
    Map("DF_PG_URL" -> "jdbc:postgresql://127.0.0.1:5432/darkforest-test")

  test("config: ABSENT fake-port env selects the in-process fake with valid defaults") {
    val config = ServerConfig.fromEnv(BaseEnv)
    assert(config.isRight, s"base config must parse: $config")
    assertEquals(config.map(_.m3FakeCanvasPort), Right(None))
    assertEquals(config.map(_.m3FakeCanvasNonce), Right(None))
    assertEquals(config.map(_.m3OutboxPollMs), Right(250L))
    assertEquals(config.map(_.m3OutboxBackoffMaxMs), Right(5000L))
    assertEquals(config.map(_.m3OutboxRecoverMs), Right(15000L))
    assertEquals(config.map(_.m3CanvasTimeoutMs), Right(2000L))
  }

  test("config: loopback fake requires port + synthetic activation + valid nonce") {
    val valid = BaseEnv ++ Map(
      "DF_M3_FAKE_CANVAS_PORT" -> "45678",
      "DF_M3_CANVAS_MODE" -> "synthetic",
      "DF_M3_FAKE_CANVAS_NONCE" -> Nonce,
    )
    val parsed = ServerConfig.fromEnv(valid)
    assert(parsed.isRight, s"valid loopback config must parse: $parsed")
    assertEquals(parsed.map(_.m3FakeCanvasPort), Right(Some(45678)))
    assertEquals(parsed.map(_.m3FakeCanvasNonce), Right(Some(Nonce)))

    // Port WITHOUT the explicit synthetic activation.
    assert(ServerConfig.fromEnv(valid - "DF_M3_CANVAS_MODE").isLeft)
    // WRONG activation value.
    assert(ServerConfig.fromEnv(valid + ("DF_M3_CANVAS_MODE" -> "production")).isLeft)
    // Port without a nonce.
    assert(ServerConfig.fromEnv(valid - "DF_M3_FAKE_CANVAS_NONCE").isLeft)
    // Malformed nonces: uppercase / too short / odd length.
    assert(ServerConfig.fromEnv(
      valid + ("DF_M3_FAKE_CANVAS_NONCE" -> Nonce.toUpperCase)).isLeft)
    assert(ServerConfig.fromEnv(
      valid + ("DF_M3_FAKE_CANVAS_NONCE" -> "abc")).isLeft)
    assert(ServerConfig.fromEnv(
      valid + ("DF_M3_FAKE_CANVAS_NONCE" -> ("ab" * 16 + "c"))).isLeft)
    // Out-of-range / non-numeric ports.
    assert(ServerConfig.fromEnv(valid + ("DF_M3_FAKE_CANVAS_PORT" -> "1023")).isLeft)
    assert(ServerConfig.fromEnv(valid + ("DF_M3_FAKE_CANVAS_PORT" -> "65536")).isLeft)
    assert(ServerConfig.fromEnv(valid + ("DF_M3_FAKE_CANVAS_PORT" -> "http://x")).isLeft)
  }

  test("config: mode/nonce WITHOUT a port is a configuration error (meaningless alone)") {
    assert(ServerConfig.fromEnv(BaseEnv + ("DF_M3_CANVAS_MODE" -> "synthetic")).isLeft)
    assert(ServerConfig.fromEnv(BaseEnv + ("DF_M3_FAKE_CANVAS_NONCE" -> Nonce)).isLeft)
  }

  test("config: outbox bounds are validated with fail-fast ranges") {
    assert(ServerConfig.fromEnv(BaseEnv + ("DF_M3_OUTBOX_POLL_MS" -> "10")).isLeft)
    assert(ServerConfig.fromEnv(BaseEnv + ("DF_M3_OUTBOX_BACKOFF_MAX_MS" -> "not-a-number")).isLeft)
    assert(ServerConfig.fromEnv(BaseEnv + ("DF_M3_OUTBOX_RECOVER_MS" -> "5")).isLeft)
    assert(ServerConfig.fromEnv(BaseEnv + ("DF_M3_CANVAS_TIMEOUT_MS" -> "0")).isLeft)
    val ok = ServerConfig.fromEnv(BaseEnv ++ Map(
      "DF_M3_OUTBOX_POLL_MS" -> "100",
      "DF_M3_OUTBOX_BACKOFF_MAX_MS" -> "1000",
      "DF_M3_OUTBOX_RECOVER_MS" -> "5000",
      "DF_M3_CANVAS_TIMEOUT_MS" -> "500",
    ))
    assert(ok.isRight)
    assertEquals(ok.map(_.m3OutboxPollMs), Right(100L))
  }

  test("config: the nonce is NEVER echoed in any configuration error message") {
    // A malformed nonce fails with the CATEGORY named only — never the value itself.
    val bad = ServerConfig.fromEnv(BaseEnv ++ Map(
      "DF_M3_FAKE_CANVAS_PORT" -> "45678",
      "DF_M3_CANVAS_MODE" -> "synthetic",
      "DF_M3_FAKE_CANVAS_NONCE" -> "SECRET-NOT-HEX",
    ))
    bad match
      case Left(message) => assert(!message.contains("SECRET-NOT-HEX"))
      case Right(_)      => fail("malformed nonce must be rejected")
  }
