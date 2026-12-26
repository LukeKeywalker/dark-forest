package darkforest.server

import darkforest.core.ForestId
import darkforest.core.NodeId
import darkforest.core.ingest.EventData
import darkforest.core.ingest.EventId
import darkforest.core.ingest.EventKind
import darkforest.core.ingest.FieldsData
import darkforest.core.ingest.HistoryLabels
import darkforest.core.ingest.IngestError
import darkforest.core.ingest.IngestEvent
import darkforest.core.ingest.RunState
import darkforest.core.ingest.Transcript
import darkforest.core.ingest.TranscriptFinding
import darkforest.core.ingest.TranscriptWhere
import IngestTestHarness.*

import java.io.ByteArrayInputStream
import java.net.http.HttpRequest
import java.nio.charset.StandardCharsets

/**
 * Real Ember ingest boundary specs (server/m3-ingest.md §5/§6): auth-first gates, both mounts,
 * size bounds, strict-parse rejections, the atomic accept under dbPermits and the recorded
 * ACCEPT CALLBACK (HTTP bytes -> validated core events), plus the conflict/operational status
 * mapping. Synthetic data only; dedicated test store/runtime (IngestCapableForest) — never
 * PG, never lifecycle. The 501 non-IngestStore fallback stays asserted in HttpRoutesSpec.
 *
 * NOT RUN in this static-only slot; the build slot must run
 * `sbt "server/testOnly darkforest.server.IngestHttpSpec darkforest.server.HttpRoutesSpec"`.
 */
class IngestHttpSpec extends munit.FunSuite:
  import ServerTestSupport.testConfig

  private val Token: String = "synthetic-ingest-token"
  private def bearer: Seq[(String, String)] = Seq("Authorization" -> s"Bearer $Token")
  private val digest64: String = "a" * 64

  // Hand-written wire JSON (independent of the codec under test where possible).

  private val heartbeatJson: String =
    """{"id":"evt-heartbeat-1","node":"session:s1","t":1700000000.5,"kind":"heartbeat",""" +
      """"data":{"contact":1.5,"state":"running"}}"""

  private val toolErrorJson: String =
    s"""{"id":"evt-tool-1","node":"session:s1","t":1700000001.25,"kind":"tool error",""" +
      s""""data":{"state":"failed"},"transcript":{"call_key":"$digest64","tool":"Bash",""" +
      """"input":"synthetic input","output":"synthetic output",""" +
      """"findings":[["access_token","input"]],"is_command":true}}"""

  // The same events as validated core values (expected accept-callback payloads).

  private val heartbeatEvent: IngestEvent = IngestEvent(
    EventId("evt-heartbeat-1"), NodeId("session:s1"), 1700000000.5, EventKind.Heartbeat,
    EventData.Fields(
      FieldsData(state = Some(RunState.Running), contact = Some(1.5)), HistoryLabels.empty))

  private val toolErrorEvent: IngestEvent = IngestEvent(
    EventId("evt-tool-1"), NodeId("session:s1"), 1700000001.25, EventKind.ToolError,
    EventData.Fields(FieldsData(state = Some(RunState.Failed)), HistoryLabels.empty),
    None,
    Some(Transcript(digest64, "Bash", "synthetic input", "synthetic output",
      List(TranscriptFinding("access_token", TranscriptWhere.Input)), isCommand = true)))

  private def minimalEventJson(i: Int): String =
    s"""{"id":"e$i","node":"session:s1","t":1.0,"kind":"heartbeat","data":{}}"""

  // ------------------------------------------------------------------ auth

  test("no token configured: every ingest attempt is 401 and the store is untouched") {
    withServer(testConfig(ingestToken = None)) { (port, client, store) =>
      val response = postJson(client, port, "/ingest", s"[$heartbeatJson]", bearer)
      assertEquals(response.status, 401)
      assertEquals(response.body, """{"error":"unauthorized"}""")
      assert(store.acceptedBatches.isEmpty)
    }
  }

  test("auth first: missing/wrong/duplicate Authorization => 401; cookies never authenticate") {
    withServer(testConfig(ingestToken = Some(Token))) { (port, client, store) =>
      val validBody = s"[$heartbeatJson]"
      // Missing header.
      assertEquals(postJson(client, port, "/ingest", validBody).status, 401)
      // Wrong bearer.
      assertEquals(
        postJson(client, port, "/ingest", validBody, Seq("Authorization" -> "Bearer wrong")).status,
        401)
      // Duplicate Authorization headers (one correct, one wrong): rejected, never guessed.
      assertEquals(
        postJson(client, port, "/ingest", validBody, bearer ++ Seq("Authorization" -> "Bearer wrong")).status,
        401)
      // A session cookie alone NEVER authenticates the producer path.
      assertEquals(
        postJson(client, port, "/ingest", validBody, Seq("Cookie" -> "df_session=fake")).status, 401)
      // Cookie + correct bearer: the cookie is simply ignored; the producer credential wins.
      assertEquals(
        postJson(client, port, "/ingest", validBody, Seq("Cookie" -> "df_session=fake") ++ bearer).status,
        204)
      assert(store.acceptedBatches.nonEmpty)
    }
  }

  // ------------------------------------------------------------------ mounts + accept callback

  test("both mounts: true accept => 204 empty and the accept callback carries the exact batch") {
    withServer(testConfig(ingestToken = Some(Token))) { (port, client, store) =>
      for path <- List("/ingest", "/dark-forest/ingest") do
        val response = postJson(client, port, path, s"[$heartbeatJson,$toolErrorJson]", bearer)
        assertEquals(response.status, 204, path)
        assertEquals(response.body, "", path) // true accepted ONLY 204 empty
        assertEquals(
          store.acceptedBatches.last,
          (ForestId("main"), List(heartbeatEvent, toolErrorEvent)),
          s"$path accept callback")
    }
  }

  // ------------------------------------------------------------------ size gates

  test("size gates: empty body => 413; declared size over 1 MiB => 413 (bounded drain; no storage)") {
    withServer(testConfig(ingestToken = Some(Token))) { (port, client, store) =>
      // Empty POST: the JDK client sends CL 0 or no CL — both map to 413 (Python size-0 parity).
      val empty = send(client, port, "POST", "/ingest", None, bearer)
      assertEquals(empty.status, 413)
      assertEquals(empty.body, """{"error":"bodyTooLarge"}""")
      // Declared size over the bound: the verdict is immediate and storage-free; a PLAUSIBLE
      // small overflow (<= 1 MiB + 64 KiB, server/m3-ingest.md §8.3) is DRAINED (bounded
      // bytes + bounded time, never parsed) FIRST so this REAL full oversized upload sees
      // the 413 in ONE shot — no retry, no masking. The whitespace padding keeps the
      // synthetic body just over 1 MiB (loopback-safe).
      val oversized = send(client, port, "POST", "/ingest",
        Some(("[" + " " * (ServerIngest.MaxBodyBytes + 6) + "]")
          .getBytes(java.nio.charset.StandardCharsets.UTF_8)),
        bearer)
      assertEquals(oversized.status, 413)
      assertEquals(oversized.body, """{"error":"bodyTooLarge"}""")
      assert(store.acceptedBatches.isEmpty)
    }
  }

  test("declared size exactly 1 MiB + 1 => 413 (minimal overflow; single-shot; no storage)") {
    withServer(testConfig(ingestToken = Some(Token))) { (port, client, store) =>
      // Exactly ONE byte over the bound: `[` + (1 MiB - 1) spaces + `]` = 1 MiB + 1 bytes.
      // Within the plausible-overflow drain bound ⇒ the single-shot send must see the 413.
      val bytes = ("[" + " " * (ServerIngest.MaxBodyBytes - 1) + "]")
        .getBytes(java.nio.charset.StandardCharsets.UTF_8)
      assert(bytes.length == ServerIngest.MaxBodyBytes + 1)
      val response = send(client, port, "POST", "/ingest", Some(bytes), bearer)
      assertEquals(response.status, 413)
      assertEquals(response.body, """{"error":"bodyTooLarge"}""")
      assert(store.acceptedBatches.isEmpty)
    }
  }

  test("exactly 1 MiB body (trailing JSON whitespace) is accepted 204") {
    withServer(testConfig(ingestToken = Some(Token))) { (port, client, store) =>
      val batch = s"[$heartbeatJson]"
      val padding = ServerIngest.MaxBodyBytes - batch.getBytes(StandardCharsets.UTF_8).length
      assert(padding > 0)
      val body = batch + (" " * padding) // trailing whitespace is legal JSON whitespace
      assertEquals(body.getBytes(StandardCharsets.UTF_8).length, ServerIngest.MaxBodyBytes)
      val response = postJson(client, port, "/ingest", body, bearer)
      assertEquals(response.status, 204)
      assertEquals(response.body, "")
      assertEquals(store.acceptedBatches.length, 1)
    }
  }

  test("no-Content-Length chunked bodies: exactly 1 MiB accepted; 1 MiB + 1 rejected 413") {
    withServer(testConfig(ingestToken = Some(Token))) { (port, client, store) =>
      val batch = s"[$heartbeatJson]"
      val exact = batch + (" " * (ServerIngest.MaxBodyBytes - batch.getBytes(StandardCharsets.UTF_8).length))
      // ofInputStream has an unknown length => the JDK client frames it without CL (chunked).
      val ok = sendPublisher(client, port, "POST", "/ingest",
        HttpRequest.BodyPublishers.ofInputStream(() =>
          new ByteArrayInputStream(exact.getBytes(StandardCharsets.UTF_8))), bearer)
      assertEquals(ok.status, 204)
      assertEquals(ok.body, "")
      val over = exact + " " // 1 MiB + 1 byte
      val rejected = sendPublisher(client, port, "POST", "/ingest",
        HttpRequest.BodyPublishers.ofInputStream(() =>
          new ByteArrayInputStream(over.getBytes(StandardCharsets.UTF_8))), bearer)
      assertEquals(rejected.status, 413)
      assertEquals(rejected.body, """{"error":"bodyTooLarge"}""")
      assertEquals(store.acceptedBatches.length, 1) // only the exact-size batch was accepted
    }
  }

  // ------------------------------------------------------------------ strict parse rejections

  test("malformed bodies => 400: syntax, shape, duplicate keys, unknown kind, bad UTF-8") {
    withServer(testConfig(ingestToken = Some(Token))) { (port, client, store) =>
      assertEquals(postJson(client, port, "/ingest", "not json", bearer).status, 400)
      assertEquals(postJson(client, port, "/ingest", "{}", bearer).status, 400) // not an array
      assertEquals(postJson(client, port, "/ingest", "[]", bearer).status, 400) // empty batch
      // Duplicate object keys (any depth).
      assertEquals(postJson(client, port, "/ingest",
        """[{"id":"e1","id":"e2","node":"session:s1","t":1.0,"kind":"heartbeat","data":{}}]""",
        bearer).status, 400)
      // Unknown kind member.
      assertEquals(postJson(client, port, "/ingest",
        """[{"id":"e1","node":"session:s1","t":1.0,"kind":"nonsense","data":{}}]""",
        bearer).status, 400)
      // Semantically invalid event (step without source_ref) => invalidEvent:StepShape => 400.
      assertEquals(postJson(client, port, "/ingest",
        """[{"id":"e1","node":"session:s1","t":1.0,"kind":"step","data":{"step":"user message"}}]""",
        bearer).status, 400)
      // Malformed UTF-8 (lone 0xC3) => strict decode rejects before parsing.
      val badUtf8 = Array[Byte]('[', 0xC3.toByte, ']')
      assertEquals(send(client, port, "POST", "/ingest", Some(badUtf8), bearer).status, 400)
      // Oversized container (65537 items > the 65536 per-container cap): tooManyItems => 400.
      // The cap fires without recursion, so a wide flat array can never stack-overflow.
      val huge = "[" + List.fill(65537)("1").mkString(",") + "]"
      assertEquals(postJson(client, port, "/ingest", huge, bearer).status, 400)
      assert(store.acceptedBatches.isEmpty)
    }
  }

  // ------------------------------------------------------------------ batch bounds

  test("batch bounds: 1 and 500 events accepted; 501 rejected 400") {
    withServer(testConfig(ingestToken = Some(Token))) { (port, client, store) =>
      assertEquals(postJson(client, port, "/ingest", s"[$heartbeatJson]", bearer).status, 204)
      val fiveHundred = (1 to 500).map(minimalEventJson).mkString("[", ",", "]")
      assertEquals(postJson(client, port, "/ingest", fiveHundred, bearer).status, 204)
      val fiveOhOne = (1 to 501).map(minimalEventJson).mkString("[", ",", "]")
      assertEquals(postJson(client, port, "/ingest", fiveOhOne, bearer).status, 400)
      assertEquals(store.acceptedBatches.length, 2) // 501-event batch never reached the store
    }
  }

  // ------------------------------------------------------------------ store result mapping

  test("store rejections: conflict/cycle => 400; scope/throw => 503 generic (no data echoed)") {
    withServer(testConfig(ingestToken = Some(Token))) { (port, client, store) =>
      val validBody = s"[$heartbeatJson]"

      store.nextResult = Left(IngestError.ReplayConflict(0, EventId("evt-heartbeat-1")))
      val conflict = postJson(client, port, "/ingest", validBody, bearer)
      assertEquals(conflict.status, 400)
      assertEquals(conflict.body, """{"error":"batchRejected"}""")

      store.nextResult =
        Left(IngestError.ParentCycle(0, EventId("evt-heartbeat-1"), NodeId("session:s1")))
      assertEquals(postJson(client, port, "/ingest", validBody, bearer).status, 400)

      store.nextResult = Left(IngestError.UnavailableScope)
      val scope = postJson(client, port, "/ingest", validBody, bearer)
      assertEquals(scope.status, 503)
      assertEquals(scope.body, """{"error":"ingestUnavailable"}""")

      // Operational throw: 503 generic + retryable; the throwable data is NEVER echoed/logged.
      store.nextThrow = Some(new RuntimeException("synthetic-secret-detail"))
      val boom = postJson(client, port, "/ingest", validBody, bearer)
      assertEquals(boom.status, 503)
      assertEquals(boom.body, """{"error":"ingestUnavailable"}""")
      assert(!boom.body.contains("synthetic-secret-detail"))

      // conflict + cycle + scope recorded; the thrown batch never reached recording.
      assertEquals(store.acceptedBatches.length, 3)
    }
  }
