package darkforest.server

import cats.effect.{IO, Ref, Resource}
import cats.effect.std.Semaphore
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import darkforest.core.{
  Command, CommandId, CommandIdReuse, ConversationId, ConversationStatus, ForestId, ForestReadStore,
  Intent, NodeId, NodeKind, Ownership, Reply, SyntheticSeed, TreeNode,
}
import darkforest.core.ingest.{
  EventData, EventId, EventKind, FieldsData, HistoryLabels, IngestError, IngestEvent, IngestResult,
  IngestStore, ManagedRecord, RunState,
  NodeRecord => IngestNodeRecord,
}
import darkforest.screen.{ObservedClaim, RefusalCode}
import darkforest.wire.{
  ClientFrame, Counter, M2ClientFrame, M2Codec, M2ServerFrame, M3ClientFrame, M3Codec,
  M4ClientFrame, M4Codec, Outcome, ServerFrame, WireCodec, WireIntent,
}
import fs2.concurrent.SignallingRef
import munit.FunSuite
import org.http4s.Header
import org.typelevel.ci.CIString

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse => JHttpResponse, WebSocket}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.time.Duration
import java.time.Instant
import java.util.concurrent.{ArrayBlockingQueue, BlockingQueue, TimeUnit}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * M5 private-runtime tests (server/m5-private.md §8) — STATIC DRAFT2, worker D; written for
 * the coordinator's authorized build/test slot (NOT run in this round).
 *
 * Scope: config parsing (CLOSED no-echo refusals), the strict authority grammar, the strict
 * Host/Origin gate (incl. duplicate Host/Origin + forwarded-header refusal), the store write
 * fence (shadow/serve, incl. Plant/Manage/Explain wire fences and the M4-read guarantee), the
 * EXTERNAL gateway session resolver (digests only; the synthetic session table is NEVER
 * trusted), the readiness contract (EXACT V1–V9, bounded read-only SQL) and the private
 * route/upgrade surface on a REAL in-process Ember server.
 *
 * Synthetic-only: in-memory stores, injected env maps, injected readiness IOs, injected
 * gateway-session lookups, temp asset roots — NO PostgreSQL, NO environment read or mutation,
 * NO secret/fixture credential access, NO session creation, no ignored/skipped test names,
 * no gate word in any test name.
 */
class PrivateRuntimeSpec extends FunSuite:

  // ------------------------------------------------------------------ helpers

  private def headers(pairs: (String, String)*): org.http4s.Headers =
    org.http4s.Headers(pairs.map { case (k, v) => Header.Raw(CIString(k), v) }*)

  private val Forest = ForestId("main")

  private def claimCommand(actor: darkforest.core.ActorId, commandId: String, rev: Long): Command =
    Command(Forest, actor, CommandId(commandId), SyntheticSeed.targetConv, Intent.Claim(rev))

  private def releaseCommand(actor: darkforest.core.ActorId, commandId: String, rev: Long): Command =
    Command(Forest, actor, CommandId(commandId), SyntheticSeed.targetConv, Intent.Release(rev))

  private def ownershipOf(forest: M2TestForest, actor: darkforest.core.ActorId)
      : Option[Ownership] =
    forest.lookup(actor, SyntheticSeed.targetConv).map(_.ownership)

  private val syntheticIngestEvent: IngestEvent = IngestEvent(
    EventId("evt-private-fence-1"), NodeId("session:s1"), 1700000000.5, EventKind.Heartbeat,
    EventData.Fields(FieldsData(state = Some(RunState.Running)), HistoryLabels.empty))

  private val syntheticTreeNode: TreeNode = TreeNode(
    id = NodeId("synthetic-private-node"),
    forestId = Forest,
    workspaceId = SyntheticSeed.oak,
    // Hangs off the SEEDED conversation: a node referencing a missing conversation is a
    // ReadRequestError by design (the rich-history read must resolve its conversation).
    conversationId = SyntheticSeed.targetConv,
    kind = NodeKind.Root,
    parentId = None,
    status = ConversationStatus.Failed,
    archived = false,
    hidden = false,
    birth = 0L,
    severity = 0L,
  )

  /** A synthetic IngestStore recording accept calls (no persistence, no fixtures). */
  private final class SyntheticIngest extends IngestStore:
    var accepts: Int = 0
    var lastBatch: Option[List[IngestEvent]] = None
    def accept(forestId: ForestId, batch: List[IngestEvent]): Either[IngestError, IngestResult] =
      accepts += 1
      lastBatch = Some(batch)
      Right(IngestResult(Nil, Nil, Nil, Nil, Nil, Nil, Nil))
    def ingestEvent(forestId: ForestId, id: EventId): Option[IngestEvent] = None
    def ingestNode(forestId: ForestId, node: NodeId): Option[IngestNodeRecord] = None
    def ingestManaged(forestId: ForestId, conversation: ConversationId)
        : Option[ManagedRecord] = None

  /**
   * A SYNTHETIC gateway-session cookie token (fixed test value — NOT a real credential, NOT
   * read from any fixture). The gateway lookup below stands in for the EXTERNAL
   * `private_auth.sessions` table WITHOUT creating or provisioning anything: the resolver
   * receives the SHA-256 DIGEST of this token and answers (actor, expiry) only for it.
   */
  private val GatewayToken: String = "synthetic-private-gateway-token"

  /** Build a digest-keyed gateway lookup double from (rawToken, actor, expiresAt) entries. */
  private def gatewayLookup(entries: (String, String, Instant)*)
      : String => IO[Option[(String, Instant)]] =
    val byDigest = entries.map { case (raw, actor, expires) =>
      SessionTokens.sha256Hex(raw) -> (actor, expires)
    }.toMap
    digest => IO.pure(byDigest.get(digest))

  /** ana authenticated through the (synthetic) external gateway table. */
  private def anaGatewayLookup: String => IO[Option[(String, Instant)]] =
    gatewayLookup((GatewayToken, "ana", Instant.now().plusSeconds(3600)))

  // ------------------------------------------------------------------ 1. PrivateConfig

  private val BasePrivateEnv: Map[String, String] =
    Map("DF_PRIVATE_ORIGIN" -> "https://forest.invalid")

  /** M8 D2: the COMPLETE readonly env surface — the REQUIRED exact absolute mirror
   *  workspace path and the DISTINCT trusted canvas origin (synthetic fixed values). */
  private val ReadonlyPrivateEnv: Map[String, String] = BasePrivateEnv +
    ("DF_PRIVATE_MODE" -> "readonly") +
    ("DF_PRIVATE_WORKSPACE" -> "/srv/darkforest-mirror-workspace") +
    ("DF_PRIVATE_CANVAS_ORIGIN" -> "https://canvas.invalid")

  test("private config: absent mode is shadow (fail-closed default)"):
    val config = PrivateConfig.fromEnv(BasePrivateEnv)
    assert(config.isRight, s"base private config must parse: $config")
    assertEquals(config.map(_.mode), Right(PrivateMode.Shadow))
    assertEquals(PrivateConfig.fromEnv(BasePrivateEnv + ("DF_PRIVATE_MODE" -> "shadow"))
      .map(_.mode), Right(PrivateMode.Shadow))
    assertEquals(PrivateConfig.fromEnv(BasePrivateEnv + ("DF_PRIVATE_MODE" -> "  "))
      .map(_.mode), Right(PrivateMode.Shadow))
    assertEquals(PrivateConfig.fromEnv(BasePrivateEnv + ("DF_PRIVATE_MODE" -> "serve"))
      .map(_.mode), Right(PrivateMode.Serve))
    for bad <- List("true", "1", "production", "SHADOW", "Serve", "yes") do
      val parsed = PrivateConfig.fromEnv(BasePrivateEnv + ("DF_PRIVATE_MODE" -> bad))
      assert(parsed.isLeft, s"DF_PRIVATE_MODE=$bad must be refused")

  test("private config: origin is required and strictly validated (no raw echo)"):
    assert(PrivateConfig.fromEnv(Map.empty).isLeft, "DF_PRIVATE_ORIGIN is required")
    assert(PrivateConfig.fromEnv(Map("DF_PRIVATE_ORIGIN" -> "  ")).isLeft)
    val sentinel = "zz-never-echoed-secret-ish"
    val invalidOrigins = List(
      "http://forest.invalid", "ftp://forest.invalid", "forest.invalid",
      s"https://$sentinel.invalid/path", s"https://$sentinel.invalid/",
      s"https://user@$sentinel.invalid", s"https://$sentinel.invalid?x=1",
      s"https://$sentinel.invalid#frag", "https://", "https://-bad.invalid",
      "https://bad..invalid", "https://bad-.invalid", "https://forest.invalid.",
      "https://forest.invalid:0", "https://forest.invalid:99999",
      "https://forest.invalid:0443", "https://forest.invalid:abc",
      s" https://$sentinel.invalid", s"https://$sentinel.invalid ",
      "https://*.invalid", "https://for_est.invalid",
    )
    for bad <- invalidOrigins do
      val parsed = PrivateConfig.fromEnv(Map("DF_PRIVATE_ORIGIN" -> bad))
      assert(parsed.isLeft, s"origin '$bad' must be refused")
      parsed.left.foreach(message =>
        assert(!message.contains(sentinel), s"failure must never echo the raw value: $message"))
    val valid = PrivateConfig.fromEnv(BasePrivateEnv + ("DF_PRIVATE_ORIGIN" -> "https://forest.invalid:8443"))
    assertEquals(valid.map(_.authority.port), Right(8443))
    assertEquals(valid.map(_.authority.host), Right("forest.invalid"))

  test("private config: inherited dev/synthetic environment controls refuse startup (CLOSED refusal, no echo)"):
    val inherited = List("DF_BIND_HOST", "DF_PORT", "DF_PG_URL", "DF_PG_USER", "DF_PG_PASSWORD",
      "DF_ASSET_ROOT", "DF_SESSION_TTL_SECONDS", "DF_DB_CONCURRENCY", "DF_WINDOW_POLL_MS",
      "DF_INGEST_TOKEN", "DF_ALLOWED_HOSTS", "DF_M2_PAYLOAD_BUDGET_BYTES",
      "DF_M2_STALL_TIMEOUT_MS", "DF_M2_REVALIDATE_MS", "DF_M2_PROJECTION_TICK_MS",
      "DF_M2_WS_KEEPALIVE_MS", "DF_M3_OUTBOX_POLL_MS", "DF_M3_CANVAS_MODE",
      "DF_M3_FAKE_CANVAS_PORT", "DF_M3_FAKE_CANVAS_NONCE", "DF_M4_MANAGE", "DF_M4_EXPLAIN",
      "DF_M4_NOW_SECONDS", "DF_FUTURE_CONTROL")
    val valueSentinel = "zz-never-echoed-value"
    for name <- inherited do
      val parsed = PrivateConfig.fromEnv(BasePrivateEnv + (name -> valueSentinel))
      assert(parsed.isLeft, s"$name must be refused in the private runtime")
      parsed.left.foreach { message =>
        // M5-D2: the refusal is CLOSED — user-controlled key NAMES and ALL values are never echoed.
        assert(!message.contains(name), s"the refusal must never echo the refused control name: $message")
        assert(!message.contains(valueSentinel), s"the refusal must never echo a value: $message")
      }
    // The two private keys alone parse; non-DF keys are irrelevant.
    assert(PrivateConfig.fromEnv(BasePrivateEnv + ("PATH" -> "/usr/bin")).isRight)

  test("private config: fixed constants (no configurable database/asset/listener input)"):
    val config = PrivateConfig.fromEnv(BasePrivateEnv).getOrElse(fail("must parse"))
    assertEquals(config.pgUrl, "jdbc:postgresql://db:5432/darkforest")
    assertEquals(config.pgUser, "darkforest_app")
    assertEquals(config.pgPasswordPath, "/run/secrets/pg_app_password")
    assertEquals(config.ingestTokenPath, "/run/secrets/ingest_token")
    assertEquals(config.assetRoot.toString, "/app/web")
    assertEquals(config.bindHost, "0.0.0.0")
    assertEquals(config.port, 8080)
    assertEquals(config.forestId, "main")
    assertEquals(config.dbConcurrency, 4)
    val serverConfig = config.toServerConfig("injected-synthetic-password", None)
    assertEquals(serverConfig.pgPassword, "injected-synthetic-password")
    assertEquals(serverConfig.assetRoot, Some(java.nio.file.Paths.get("/app/web")))
    assertEquals(serverConfig.allowedHosts, Set.empty[String])

  test("private config: the frozen M1–M4 ServerConfig.fromEnv behavior is unchanged"):
    val frozen = ServerConfig.fromEnv(Map("DF_PG_URL" -> "jdbc:postgresql://127.0.0.1:5432/darkforest-test"))
    assert(frozen.isRight, s"frozen M1 parsing must be untouched: $frozen")
    assertEquals(frozen.map(_.bindHost), Right("127.0.0.1"))
    assertEquals(frozen.map(_.m4ManageEnabled), Right(false))

  // ------------------------------------------------------------------ 2. PrivateAuthority

  test("private authority: exact valid forms parse"):
    assertEquals(PrivateAuthority.parse("https://forest.invalid"),
      Some(PrivateAuthority("forest.invalid", 443)))
    assertEquals(PrivateAuthority.parse("https://forest.invalid:8443"),
      Some(PrivateAuthority("forest.invalid", 8443)))
    assertEquals(PrivateAuthority.parse("https://FOREST.Invalid:8443"),
      Some(PrivateAuthority("forest.invalid", 8443)))
    assertEquals(PrivateAuthority.parse("https://127.0.0.1:8080"),
      Some(PrivateAuthority("127.0.0.1", 8080)))
    assertEquals(PrivateAuthority.parse("https://[::1]"),
      Some(PrivateAuthority("[::1]", 443)))
    assertEquals(PrivateAuthority.parse("https://a.b-c.d.example.com").map(_.host),
      Some("a.b-c.d.example.com"))
    assertEquals(PrivateAuthority.parse("https://forest.invalid").map(_.origin),
      Some("https://forest.invalid"))
    assertEquals(PrivateAuthority.parse("https://forest.invalid:8443").map(_.origin),
      Some("https://forest.invalid:8443"))

  test("private authority: invalid forms are refused"):
    val invalid = List(
      "", "https://", "http://forest.invalid", "https:///path", "https://:8443",
      "https://forest.invalid/a/b", "https://forest.invalid?x", "https://forest.invalid#f",
      "https://u@forest.invalid", "https://forest.invalid:0", "https://forest.invalid:65536",
      "https://forest.invalid:0443", "https://forest.invalid:", "https://1.2.3",
      "https://256.1.1.1", "https://1.2.3.04", "https://[::1", "https://]::1[",
      "https://forest..invalid", "https://-forest.invalid", "https://forest-.invalid",
      "https://forest.invalid.", "https://for est.invalid", "https://forest\n.invalid",
      "https://*.invalid", "https://[fe80::1%25eth0]",
    )
    for bad <- invalid do
      assertEquals(PrivateAuthority.parse(bad), None, s"'$bad' must be refused")

  // ------------------------------------------------------------------ 3. OriginGuard.checkPrivate

  private val Authority443 = PrivateAuthority("forest.invalid", 443)
  private val Authority8443 = PrivateAuthority("forest.invalid", 8443)

  test("strict gate: exact Host match (case-insensitive; implicit 443 only)"):
    assertEquals(OriginGuard.checkPrivate(headers("Host" -> "forest.invalid"), Authority443, false), Right(()))
    assertEquals(OriginGuard.checkPrivate(headers("Host" -> "forest.invalid:443"), Authority443, false), Right(()))
    assertEquals(OriginGuard.checkPrivate(headers("Host" -> "FOREST.Invalid"), Authority443, false), Right(()))
    assertEquals(OriginGuard.checkPrivate(headers("Host" -> "evil.example"), Authority443, false),
      Left(PrivateOriginRejection.HostMismatch))
    // Explicit port must equal the authority's effective port.
    assertEquals(OriginGuard.checkPrivate(headers("Host" -> "forest.invalid:8443"), Authority8443, false), Right(()))
    assertEquals(OriginGuard.checkPrivate(headers("Host" -> "forest.invalid:8443"), Authority443, false),
      Left(PrivateOriginRejection.HostMismatch))
    assertEquals(OriginGuard.checkPrivate(headers("Host" -> "forest.invalid"), Authority8443, false),
      Left(PrivateOriginRejection.HostMismatch))
    // IPv6 brackets are kept on both sides.
    assertEquals(OriginGuard.checkPrivate(headers("Host" -> "[::1]"), PrivateAuthority("[::1]", 443), false), Right(()))
    // Malformed Host values are refused, never echoed.
    assertEquals(OriginGuard.checkPrivate(headers("Host" -> "forest invalid"), Authority443, false),
      Left(PrivateOriginRejection.HostMismatch))
    assertEquals(OriginGuard.checkPrivate(headers("Host" -> ""), Authority443, false),
      Left(PrivateOriginRejection.HostMismatch))

  test("strict gate: forwarded headers are rejected outright by PRESENCE (even empty values)"):
    for name <- List("Forwarded", "X-Forwarded-For", "X-Forwarded-Host", "X-Forwarded-Proto") do
      assertEquals(
        OriginGuard.checkPrivate(headers("Host" -> "forest.invalid", name -> "1.2.3.4"), Authority443, false),
        Left(PrivateOriginRejection.ForwardedHeaders), name)
      // M5-D2: presence-based — an EMPTY forwarded header is still a forwarded header.
      assertEquals(
        OriginGuard.checkPrivate(headers("Host" -> "forest.invalid", name -> ""), Authority443, false),
        Left(PrivateOriginRejection.ForwardedHeaders), s"$name (empty)")

  test("strict gate: missing Host is refused"):
    assertEquals(OriginGuard.checkPrivate(headers(), Authority443, false),
      Left(PrivateOriginRejection.MissingHost))

  test("strict gate: duplicate Host/Origin headers are rejected outright (no ambiguity resolution)"):
    // M5-D2: a request carrying two Host values is refused EVEN when both are individually valid.
    val dupHost = org.http4s.Headers(
      Header.Raw(CIString("Host"), "forest.invalid"),
      Header.Raw(CIString("Host"), "evil.example"))
    assertEquals(OriginGuard.checkPrivate(dupHost, Authority443, false),
      Left(PrivateOriginRejection.DuplicateHost))
    val dupHostIdentical = org.http4s.Headers(
      Header.Raw(CIString("Host"), "forest.invalid"),
      Header.Raw(CIString("Host"), "forest.invalid"))
    assertEquals(OriginGuard.checkPrivate(dupHostIdentical, Authority443, false),
      Left(PrivateOriginRejection.DuplicateHost))
    val dupOrigin = org.http4s.Headers(
      Header.Raw(CIString("Host"), "forest.invalid"),
      Header.Raw(CIString("Origin"), "https://forest.invalid"),
      Header.Raw(CIString("Origin"), "https://evil.example"))
    assertEquals(OriginGuard.checkPrivate(dupOrigin, Authority443, requiredOrigin = true),
      Left(PrivateOriginRejection.DuplicateOrigin))

  test("strict gate: upgrade requires an exact same-origin https Origin"):
    val upgrade = (h: org.http4s.Headers) => OriginGuard.checkPrivate(h, Authority443, requiredOrigin = true)
    assertEquals(upgrade(headers("Host" -> "forest.invalid", "Origin" -> "https://forest.invalid")), Right(()))
    assertEquals(upgrade(headers("Host" -> "forest.invalid")), Left(PrivateOriginRejection.MissingOrigin))
    assertEquals(upgrade(headers("Host" -> "forest.invalid", "Origin" -> "http://forest.invalid")),
      Left(PrivateOriginRejection.OriginMismatch))
    assertEquals(upgrade(headers("Host" -> "forest.invalid", "Origin" -> "https://forest.invalid/path")),
      Left(PrivateOriginRejection.OriginMismatch))
    assertEquals(upgrade(headers("Host" -> "forest.invalid", "Origin" -> "https://evil.example")),
      Left(PrivateOriginRejection.OriginMismatch))
    // Explicit-port pair must agree exactly.
    assertEquals(OriginGuard.checkPrivate(
      headers("Host" -> "forest.invalid:8443", "Origin" -> "https://forest.invalid:8443"),
      Authority8443, requiredOrigin = true), Right(()))
    assertEquals(OriginGuard.checkPrivate(
      headers("Host" -> "forest.invalid:8443", "Origin" -> "https://forest.invalid"),
      Authority8443, requiredOrigin = true), Left(PrivateOriginRejection.OriginMismatch))
    // Non-upgrade: Origin optional, but a present one must still match exactly.
    assertEquals(OriginGuard.checkPrivate(headers("Host" -> "forest.invalid"), Authority443, false), Right(()))
    assertEquals(OriginGuard.checkPrivate(
      headers("Host" -> "forest.invalid", "Origin" -> "https://forest.invalid"), Authority443, false), Right(()))
    assertEquals(OriginGuard.checkPrivate(
      headers("Host" -> "forest.invalid", "Origin" -> "https://evil.example"), Authority443, false),
      Left(PrivateOriginRejection.OriginMismatch))

  // ------------------------------------------------------------------ 4. Store write fence

  test("fence shadow: claim refusal leaves ZERO durable effect (no receipt/audit/journal/state)"):
    val forest = new M2TestForest()
    val fence = new PrivateStoreFence(forest, None, PrivateMode.Shadow)
    val auditBefore = forest.audit(Forest).length
    val journalBefore = forest.journal(Forest).length
    val outcome = fence.submit(claimCommand(SyntheticSeed.ana, "cmd-shadow-1", 7L))
    assertEquals(outcome.reply, Reply.Unavailable)
    assertEquals(outcome.replayed, false)
    assertEquals(outcome.revision, -1L)
    // Nothing was persisted: the wrapped store was never touched.
    assertEquals(ownershipOf(forest, SyntheticSeed.ana), Some(Ownership.Unowned))
    assertEquals(forest.receipt(SyntheticSeed.ana, CommandId("cmd-shadow-1")), None)
    assertEquals(forest.audit(Forest).length, auditBefore)
    assertEquals(forest.journal(Forest).length, journalBefore)
    // A later serve run can still use the SAME commandId (no receipt was consumed).
    val serveFence = new PrivateStoreFence(forest, None, PrivateMode.Serve)
    assertEquals(serveFence.submit(claimCommand(SyntheticSeed.ana, "cmd-shadow-1", 7L)).reply,
      Reply.Claimed(8L))

  test("fence serve: claims/releases follow the ORIGINAL store policy (grants/lifecycle/idempotency)"):
    val forest = new M2TestForest()
    val fence = new PrivateStoreFence(forest, None, PrivateMode.Serve)
    // ana (oak Read+Claim) claims the free target at revision 7 => Claimed, revision advances once.
    assertEquals(fence.submit(claimCommand(SyntheticSeed.ana, "cmd-serve-1", 7L)).reply, Reply.Claimed(8L))
    assertEquals(ownershipOf(forest, SyntheticSeed.ana), Some(Ownership.Owned(SyntheticSeed.ana)))
    assert(forest.receipt(SyntheticSeed.ana, CommandId("cmd-serve-1")).isDefined)
    // Identical repeat: replayed receipt outcome, NO second state change.
    val replay = fence.submit(claimCommand(SyntheticSeed.ana, "cmd-serve-1", 7L))
    assertEquals(replay.replayed, true)
    assertEquals(ownershipOf(forest, SyntheticSeed.ana), Some(Ownership.Owned(SyntheticSeed.ana)))
    // Different input under the SAME commandId: the original idempotency guard fires.
    intercept[CommandIdReuse](fence.submit(releaseCommand(SyntheticSeed.ana, "cmd-serve-1", 8L)))
    // A non-owner release is refused by the original policy (ben holds Claim but not ownership).
    assertEquals(fence.submit(releaseCommand(SyntheticSeed.ben, "cmd-serve-2", 8L)).reply,
      Reply.NotOwner(8L))
    // The owner releases: revision advances once more.
    assertEquals(fence.submit(releaseCommand(SyntheticSeed.ana, "cmd-serve-3", 8L)).reply,
      Reply.Released(9L))
    assertEquals(ownershipOf(forest, SyntheticSeed.ana), Some(Ownership.Unowned))

  test("fence: reads delegate; fixture topology hooks are refused (defense in depth)"):
    val forest = new M2TestForest()
    val fence = new PrivateStoreFence(forest, None, PrivateMode.Shadow)
    // Reads delegate even in shadow mode.
    assert(fence.lookup(SyntheticSeed.ana, SyntheticSeed.targetConv).isDefined)
    assert(fence.history(SyntheticSeed.ana, SyntheticSeed.targetConv, 10).isDefined)
    assertEquals(fence.head(Forest), forest.head(Forest))
    // The M4 RICH history read delegates EXACTLY (M5-D2: negotiated M4 reads stay enabled).
    assertEquals(
      fence.readRichHistory(SyntheticSeed.ana, Forest, NodeId("conv-oak-target"), None, 10),
      forest.readRichHistory(SyntheticSeed.ana, Forest, NodeId("conv-oak-target"), None, 10))
    // Topology hooks (never a server production path) are refused in BOTH modes.
    for mode <- List(PrivateMode.Shadow, PrivateMode.Serve) do
      val fenced = new PrivateStoreFence(new M2TestForest(), None, mode)
      intercept[PrivateWriteRefused](fenced.removeNode(NodeId("conv-oak-target")))
      intercept[PrivateWriteRefused](fenced.updateSeverity(NodeId("conv-oak-target"), 1L))
      intercept[PrivateWriteRefused](fenced.addNode(syntheticTreeNode))

  test("fence: the Plant/Manage/Explain algebras are ABSENT by construction (both modes)"):
    // The fence implements ForestReadStore + IngestStore ONLY — no CreationStore, no
    // ManagementStore, no ExplanationStore — so M3/M4 sessions can NEVER be constructed on
    // it and their wire frames are protocol violations (WsSession router, unchanged).
    for mode <- List(PrivateMode.Shadow, PrivateMode.Serve) do
      val fence: PrivateStoreFence = new PrivateStoreFence(new M2TestForest(), None, mode)
      assert(fence.isInstanceOf[ForestReadStore], "the read surface must remain (reads are allowed)")
      assert(!fence.isInstanceOf[darkforest.core.CreationStore], s"no CreationStore in $mode")
      assert(!fence.isInstanceOf[darkforest.core.ManagementStore], s"no ManagementStore in $mode")
      assert(!fence.isInstanceOf[darkforest.core.management.ExplanationStore], s"no ExplanationStore in $mode")

  test("fence ingest: shadow refuses even with the hook present; serve delegates"):
    val forest = new M2TestForest()
    val ingest = new SyntheticIngest()
    val batch = List(syntheticIngestEvent)
    val shadow = new PrivateStoreFence(forest, Some(ingest), PrivateMode.Shadow)
    assertEquals(shadow.accept(Forest, batch), Left(IngestError.UnavailableScope))
    assertEquals(ingest.accepts, 0, "shadow must never reach the ingest hook")
    val serve = new PrivateStoreFence(forest, Some(ingest), PrivateMode.Serve)
    assert(serve.accept(Forest, batch).isRight)
    assertEquals(ingest.accepts, 1)
    assertEquals(ingest.lastBatch, Some(batch))
    // Serve WITHOUT a mounted hook (no token file) => fail-closed 503 mapping.
    val noHook = new PrivateStoreFence(new M2TestForest(), None, PrivateMode.Serve)
    assertEquals(noHook.accept(Forest, batch), Left(IngestError.UnavailableScope))
    // The ingest READ hooks delegate (reads are allowed in both modes).
    assertEquals(shadow.ingestEvent(Forest, EventId("evt-private-fence-1")), None)

  test("fence: close() is a no-op (the fence never owns the wrapped store)"):
    val forest = new M2TestForest()
    val fence = new PrivateStoreFence(forest, None, PrivateMode.Shadow)
    fence.close()
    // The wrapped store survives: a read still works after the fence "closed".
    assert(fence.lookup(SyntheticSeed.ana, SyntheticSeed.targetConv).isDefined)

  // ------------------------------------------------------------------ 5. Gateway session resolver

  test("gateway resolver: tokens are digested before lookup; the raw token never leaves the module"):
    var seenDigests = List.empty[String]
    val resolver = new PrivateGatewaySessionResolver(digest => {
      seenDigests = digest :: seenDigests
      IO.pure(None)
    })
    assertEquals(resolver.resolve(GatewayToken).unsafeRunSync(), None)
    assertEquals(resolver.expiresAt(GatewayToken).unsafeRunSync(), None)
    // BOTH lookups reached the seam with the DIGEST only (two calls, the digest each time);
    // the raw token never appears in any seam input.
    assertEquals(seenDigests.length, 2)
    assert(seenDigests.forall(_ == SessionTokens.sha256Hex(GatewayToken)))
    assert(!seenDigests.exists(_.contains(GatewayToken)), "the raw token must never appear")

  test("gateway resolver: bounded individual actor; malformed or expired rows are anonymous"):
    def resolverWith(actor: String, expiresAt: Instant) =
      new PrivateGatewaySessionResolver(_ => IO.pure(Some((actor, expiresAt))))
    val future = Instant.now().plusSeconds(300)
    assertEquals(resolverWith("ana", future).resolve("t").unsafeRunSync(), Some("ana"))
    assertEquals(resolverWith("ana.b+cx_1@x", future).resolve("t").unsafeRunSync(), Some("ana.b+cx_1@x"))
    assertEquals(resolverWith("a" * 128, future).resolve("t").unsafeRunSync(), Some("a" * 128))
    assertEquals(resolverWith("a" * 129, future).resolve("t").unsafeRunSync(), None, "oversize actor")
    assertEquals(resolverWith("", future).resolve("t").unsafeRunSync(), None, "empty actor")
    for bad <- List("ana\nroot", "ana;drop", "ana x", "ana/root", "ana\\x", "ana\t") do
      assertEquals(resolverWith(bad, future).resolve("t").unsafeRunSync(), None,
        s"actor '$bad' must be anonymous")
    // Expired row => anonymous even though the SQL filter should already have caught it.
    assertEquals(resolverWith("ana", Instant.now().minusSeconds(60)).resolve("t").unsafeRunSync(), None)
    assertEquals(resolverWith("ana", Instant.now().minusSeconds(60)).expiresAt("t").unsafeRunSync(), None)
    // Valid row: expiresAt returns the expiry (the WS upgrade consumes it).
    assert(resolverWith("ana", future).expiresAt("t").unsafeRunSync().isDefined)

  test("gateway resolver: ANY lookup error fails closed; oversize/empty tokens never reach the seam; no issuer"):
    val failing = new PrivateGatewaySessionResolver(_ => IO.raiseError(new RuntimeException("boom")))
    assertEquals(failing.resolve("some-token").unsafeRunSync(), None)
    assertEquals(failing.expiresAt("some-token").unsafeRunSync(), None)
    var lookups = 0
    val counting = new PrivateGatewaySessionResolver(digest => {
      lookups += 1
      IO.pure(Some(("ana", Instant.now().plusSeconds(300))))
    })
    assertEquals(counting.resolve("").unsafeRunSync(), None)
    assertEquals(counting.resolve("t" * 257).unsafeRunSync(), None)
    assertEquals(lookups, 0, "the token guard must refuse before the lookup seam")
    assertEquals(counting.resolve("t" * 256).unsafeRunSync(), Some("ana"))
    assertEquals(lookups, 1)
    // NO issuer: issue is impossible (defense in depth; the route does not exist anyway).
    intercept[UnsupportedOperationException](counting.issue("ana", 60.seconds).unsafeRunSync())
    assertEquals(counting.liveCount.unsafeRunSync(), 0)

  test("gateway session interface: read-only SELECT over the external private_auth table only"):
    // The EXACT contract (server/m5-private.md §3.1): schema-qualified OUTSIDE public,
    // digests only, expiry + revocation enforced, app role SELECT-only. NOTHING is created
    // or provisioned here — the table is owned by the external gateway/IdP.
    assertEquals(PrivateGatewaySessions.Schema, "private_auth")
    assertEquals(PrivateGatewaySessions.Table, "private_auth.sessions")
    val sql = PrivateGatewaySessions.SelectActiveSql
    assert(sql.trim.toUpperCase.startsWith("SELECT"), s"the query must be a SELECT: $sql")
    assert(sql.contains("private_auth.sessions"), s"schema-qualified table reference: $sql")
    assert(sql.contains("token_digest"), s"digest-only lookup: $sql")
    assert(sql.contains("expires_at"), s"expiry filter: $sql")
    assert(sql.contains("revoked_at IS NULL"), s"revocation filter: $sql")
    // M5-D2: the synthetic session table is referenced NOWHERE in the private runtime.
    assert(!sql.contains("df_server_test_sessions"), s"the synthetic table must never appear: $sql")
    for keyword <- List("INSERT", "UPDATE", "DELETE", "CREATE", "ALTER", "DROP", "GRANT", "TRUNCATE") do
      assert(!sql.toUpperCase.contains(keyword), s"the query must never $keyword: $sql")

  test("M8 D5 gateway SQL invariants: the mirror variant extends the active SELECT atomically"):
    // BOTH variants share the EXACT active-digest predicates and the SAME two parameters
    // (token_digest = ?, expires_at > ?) — the mirror variant adds NO extra parameter.
    val plain = PrivateGatewaySessions.SelectActiveSql
    val mirror = PrivateGatewaySessions.SelectActiveMirrorSql
    for sql <- List(plain, mirror) do
      assert(sql.trim.toUpperCase.startsWith("SELECT"), s"the query must be a SELECT: $sql")
      assert(sql.contains("token_digest = ?"), s"digest parameter: $sql")
      assert(sql.contains("expires_at > ?"), s"expiry parameter: $sql")
      assert(sql.contains("revoked_at IS NULL"), s"revocation filter: $sql")
      assertEquals(sql.count(_ == '?'), 2, s"EXACTLY two parameters: $sql")
      // SQL-TOKEN comparison (NOT a naive substring): split the uppercased text on
      // non-identifier characters — `membership_grants` is ONE token (the underscore is
      // a word character), so it can never match the GRANT keyword.
      val tokens = sql.toUpperCase.split("[^A-Z0-9_]+")
      for keyword <- List("INSERT", "UPDATE", "DELETE", "CREATE", "ALTER", "DROP", "GRANT",
            "TRUNCATE") do
        assert(!tokens.contains(keyword), s"the query must never $keyword: $sql")
      assert(!sql.contains(";"), s"a single statement only: $sql")
    // Positive control for the token helper: a REAL GRANT keyword token is caught, while
    // the membership_grants identifier is NOT (all prohibitions stay intact).
    val grantProbe = "GRANT SELECT ON private_auth.sessions TO darkforest_app"
    assert(grantProbe.toUpperCase.split("[^A-Z0-9_]+").contains("GRANT"),
      "the token helper must reject a real GRANT token")
    assert(!"SELECT 1 FROM membership_grants mg".toUpperCase.split("[^A-Z0-9_]+").contains("GRANT"),
      "membership_grants must NOT match the GRANT keyword token")
    // The FROZEN variant carries NO membership/workspace predicates (unchanged).
    assert(!plain.contains("EXISTS") && !plain.contains("membership_grants") &&
      !plain.contains("workspaces"), s"the frozen SELECT must stay unextended: $plain")
    // The MIRROR variant: atomic EXISTS against the CURRENT membership_grants Read row
    // for forest 'main' / workspace 'mirror', keyed on the session row's actor...
    assert(mirror.contains("EXISTS"), s"atomic membership check: $mirror")
    assert(mirror.contains("membership_grants"), s"grant table: $mirror")
    assert(mirror.contains("forest_id = 'main'") && mirror.contains("workspace_id = 'mirror'"),
      s"fixed private forest/workspace: $mirror")
    assert(mirror.contains("permission = 'Read'"), s"Read-only grant vocabulary: $mirror")
    assert(mirror.contains("actor_id = s.actor"), s"keyed on the session actor: $mirror")
    // ...AND the workspaces registration of the SAME forest/workspace — ONE SELECT sees
    // ONE consistent snapshot (no second lookup that could race between the two).
    assert(mirror.contains("workspaces"), s"workspace registration: $mirror")
    assert(mirror.contains("w.forest_id = 'main'") && mirror.contains("w.workspace_id = 'mirror'"),
      s"workspace registration scope: $mirror")
    // The synthetic session table is referenced NOWHERE in the mirror variant either.
    assert(!mirror.contains("df_server_test_sessions"), s"the synthetic table must never appear: $mirror")

  // ------------------------------------------------------------------ 6. Readiness contract

  test("readiness contract: EXACT V1–V9 bookkeeping, read-only SQL constants, bounded probe"):
    // No migration drift: the KNOWN set is EXACTLY V1–V9 (the probe requires EXACT set
    // equality — a missing version is not ready, an extra (drift) version is not ready).
    assertEquals(darkforest.postgres.Migrations.Versions, List(
      "V1__initial", "V2__reads", "V3__projection_and_commit_head", "V4__grave_trust",
      "V5__conversation_visibility_trust", "V6__routing_stamp", "V7__creation", "V8__ingest",
      "V9__management"))
    assertEquals(PrivateReadiness.SelectOne, "SELECT 1")
    assertEquals(PrivateReadiness.SelectVersions, "SELECT version FROM schema_migrations")
    assert(PrivateRuntime.ReadinessTimeout <= 5.seconds, "the probe bound must stay bounded")
    // Behavioral 200/503 from the INJECTED probe is covered by the route test below; the
    // connection semantics (ONE pooled connection per probe, closed result sets, no
    // connection-state mutation) are a code contract (server/m5-private.md §6).

  // ------------------------------------------------------------------ 7. Route/upgrade surface

  private final case class PrivateStarted(
      port: Int,
      deps: ServerDeps,
      hub: Hub,
      forest: M2TestForest,
      httpClient: HttpClient,
  ):
    def baseUri: String = s"http://127.0.0.1:$port"

  /**
   * Boot a REAL in-process Ember app with (by default) the private runtime wired: fenced
   * synthetic store, the EXTERNAL-gateway session resolver over an INJECTED digest lookup
   * (default: fail-closed anonymous — no gateway rows exist), injected readiness/ingest/token.
   * `frozen = true` passes `privateRuntime = None` and wires the M1–M4 `InMemorySessionStore`
   * — exercising the FROZEN M1–M4 branch of the edited ServerApp. All waits bounded; no test
   * may hang.
   */
  private def withPrivateServer[A](
      mode: PrivateMode = PrivateMode.Shadow,
      readiness: IO[Boolean] = IO.pure(true),
      ingest: Option[IngestStore] = None,
      ingestToken: Option[String] = None,
      assetRoot: Option[Path] = None,
      sessionLookup: String => IO[Option[(String, Instant)]] = _ => IO.pure(None),
      frozen: Boolean = false,
      // M8 D2: the trusted canvas origin carried into the runtime (readonly injection).
      canvasOrigin: Option[PrivateAuthority] = None,
  )(use: PrivateStarted => A): A =
    // Pre-selected free port: the strict gate needs the authority to match the bound port.
    // M5-D4: the ephemeral probe binds LOOPBACK ONLY (never the wildcard), even momentarily.
    val socket = bindLoopbackEphemeral()
    val port = socket.getLocalPort
    socket.close()
    val authority = PrivateAuthority("127.0.0.1", port)
    val config = ServerConfig(
      bindHost = "127.0.0.1",
      port = port,
      pgUrl = "jdbc:postgresql://127.0.0.1:1/unused-by-tests",
      pgUser = "",
      pgPassword = "",
      assetRoot = assetRoot,
      sessionTtlSeconds = 3600,
      dbConcurrency = 4,
      windowPollMs = 50,
      ingestToken = ingestToken,
      allowedHosts = Set.empty,
      forestId = "main",
    )
    val forest = new M2TestForest()
    val fenced = new PrivateStoreFence(forest, ingest, mode)
    // M5-D2: the PRIVATE stack resolves sessions ONLY through the external-gateway resolver
    // (injected digest lookup; default fail-closed). The frozen branch keeps the M1–M4
    // in-memory store (its own synthetic contract — never used by the private runtime).
    val sessions: SessionStore =
      if frozen then new InMemorySessionStore()
      else new PrivateGatewaySessionResolver(sessionLookup)
    val runtimeOption: Option[PrivateRuntime] =
      if frozen then None else Some(PrivateRuntime(mode, authority, readiness, canvasOrigin))
    (for
      hub <- Hub.resource
      dbPermits <- Resource.eval(Semaphore[IO](config.dbConcurrency))
      changeSignal <- Resource.eval(SignallingRef.of[IO, Long](0L))
      ready <- Resource.eval(Ref.of[IO, Boolean](false))
      peerBuckets <- Resource.eval(PeerBucketRegistry.create(4096))
      deps = ServerDeps(fenced, forest, sessions, config, dbPermits, changeSignal, ready, hub,
        peerBuckets, privateRuntime = runtimeOption)
      _ <- ServerApp.start(deps, hub)
      client <- Resource.eval(IO.blocking(HttpClient.newHttpClient()))
    yield PrivateStarted(port, deps, hub, forest, client))
      .use(started => IO.blocking(use(started)))
      .unsafeRunSync()

  private final case class TestResponse(status: Int, body: String, setCookies: List[String],
      cacheControl: Option[String] = None)

  private def httpSend(started: PrivateStarted, method: String, path: String,
      body: Option[String] = None, headers: Map[String, String] = Map.empty): TestResponse =
    val builder = HttpRequest.newBuilder(URI.create(started.baseUri + path))
      .timeout(Duration.ofSeconds(5))
    headers.foreach { case (k, v) => builder.header(k, v) }
    body match
      case Some(text) =>
        builder.method(method, HttpRequest.BodyPublishers.ofString(text, StandardCharsets.UTF_8))
      case None =>
        builder.method(method, HttpRequest.BodyPublishers.noBody())
    val response = started.httpClient.send(builder.build(), JHttpResponse.BodyHandlers.ofString())
    TestResponse(
      response.statusCode(),
      response.body(),
      response.headers().allValues("set-cookie").asScala.toList,
      // java.util.Optional -> Option (the JDK HttpHeaders.firstValue returns Optional).
      Option(response.headers().firstValue("cache-control").orElse(null)),
    )

  private def httpGet(started: PrivateStarted, path: String, headers: Map[String, String] = Map.empty)
      : TestResponse =
    httpSend(started, "GET", path, None, headers)

  private def httpPost(started: PrivateStarted, path: String, body: String,
      headers: Map[String, String] = Map.empty): TestResponse =
    httpSend(started, "POST", path, Some(body), headers + ("Content-Type" -> "application/json"))

  private object WsCloseSentinel

  /**
   * Minimal bounded WS client over the JDK socket client (same pattern as the M1–M4 support).
   * Frame decoding routes by the codec families: `m2.` texts decode as M2ServerFrame, all
   * others as the M1 ServerFrame (M3/M4 server frames are never emitted on a fenced stack —
   * a decode failure there would itself be a finding).
   */
  private final class TestWs(val ws: WebSocket, frames: BlockingQueue[Any],
      val closedFlag: java.util.concurrent.atomic.AtomicBoolean):
    def isClosed: Boolean = closedFlag.get()
    def sendClient(frame: ClientFrame): Unit = ws.sendText(WireCodec.encodeClient(frame), true)
    def sendM2(frame: M2ClientFrame): Unit = ws.sendText(M2Codec.encodeClient(frame), true)
    def sendM3(frame: M3ClientFrame): Unit = ws.sendText(M3Codec.encodeClient(frame), true)
    def sendM4(frame: M4ClientFrame): Unit = ws.sendText(M4Codec.encodeClient(frame), true)
    def awaitServerFrame(timeout: FiniteDuration = FiniteDuration(5, "seconds")): Option[Any] =
      frames.poll(timeout.toMillis, TimeUnit.MILLISECONDS) match
        case WsCloseSentinel => None
        case text: String =>
          if M2Codec.routesToM2(text) then M2Codec.decodeServer(text).toOption
          else WireCodec.decodeServer(text).toOption
        case _ => None
    def close(): Unit =
      try ws.sendClose(WebSocket.NORMAL_CLOSURE, "test done") catch case _: Throwable => ()

  private def connectWs(started: PrivateStarted, origin: Option[String],
      cookie: Option[String], extraHeaders: Map[String, String] = Map.empty): TestWs =
    val queue = new ArrayBlockingQueue[Any](64)
    val closedFlag = new java.util.concurrent.atomic.AtomicBoolean(false)
    val listener = new WebSocket.Listener:
      private val builder = new StringBuilder
      override def onOpen(ws: WebSocket): Unit = ws.request(1)
      override def onText(ws: WebSocket, data: CharSequence, last: Boolean)
          : java.util.concurrent.CompletionStage[_] =
        builder.synchronized {
          builder.append(data)
          if last then
            queue.put(builder.toString)
            builder.setLength(0)
        }
        ws.request(1)
        null
      override def onClose(ws: WebSocket, status: Int, reason: String)
          : java.util.concurrent.CompletionStage[_] =
        queue.put(WsCloseSentinel)
        closedFlag.set(true)
        null
      override def onError(ws: WebSocket, error: Throwable): Unit =
        queue.put(WsCloseSentinel)
        closedFlag.set(true)
    val builder = started.httpClient.newWebSocketBuilder()
    origin.foreach(o => builder.header("Origin", o))
    cookie.foreach(c => builder.header("Cookie", s"df_session=$c"))
    extraHeaders.foreach { case (k, v) => builder.header(k, v) }
    val uri = URI.create(started.baseUri.replaceFirst("^http", "ws") + "/dark-forest/stream")
    val ws = try
      builder.buildAsync(uri, listener).get(5, TimeUnit.SECONDS)
    catch
      case error: Throwable =>
        throw new IllegalStateException(s"WebSocket handshake failed: ${error.getMessage}", error)
    new TestWs(ws, queue, closedFlag)

  private val ValidIngestBody =
    """[{"id":"evt-private-1","node":"session:s1","t":1700000000.5,"kind":"heartbeat","data":{}}]"""

  test("private routes: liveness stays 200; readiness answers the INJECTED bounded probe"):
    withPrivateServer() { started =>
      val live = httpGet(started, "/dark-forest/live")
      assertEquals(live.status, 200)
      assertEquals(live.body, """{"status":"live"}""")
      val ready = httpGet(started, "/dark-forest/ready")
      assertEquals(ready.status, 200)
      assertEquals(ready.body, """{"status":"ready"}""")
    }
    withPrivateServer(readiness = IO.pure(false)) { started =>
      val ready = httpGet(started, "/dark-forest/ready")
      assertEquals(ready.status, 503)
      assertEquals(ready.body, """{"status":"unavailable"}""")
    }

  test("private routes: dev/synthetic routes are removed (404 for every method)"):
    withPrivateServer() { started =>
      for path <- List("/dark-forest/test-session", "/dark-forest/login",
          "/dark-forest/m2-metrics", "/dark-forest/m2-routing-metrics") do
        assertEquals(httpGet(started, path).status, 404, s"GET $path")
        assertEquals(httpPost(started, path, "{}").status, 404, s"POST $path")
      // Known private paths keep the 405 discipline for wrong methods.
      assertEquals(httpSend(started, "POST", "/dark-forest/live").status, 405)
      assertEquals(httpGet(started, "/ingest").status, 405)
      // Unknown NON-asset paths: 404. An unknown ASSET path answers the auth gate FIRST
      // (401 — asset resolution is never touched unauthenticated; no path-existence
      // disclosure); the authenticated unknown-asset 404 is covered in the asset test.
      assertEquals(httpGet(started, "/dark-forest/no-such-thing").status, 401)
      assertEquals(httpGet(started, "/etc/passwd").status, 404)
    }

  test("private routes: test-session issuance is impossible even with a synthetic actor body"):
    withPrivateServer() { started =>
      val response = httpPost(started, "/dark-forest/test-session", """{"actor":"ana"}""")
      assertEquals(response.status, 404)
      assertEquals(response.setCookies, Nil, "no session cookie may ever be issued here")
    }

  test("private routes: index and assets require a GATEWAY-verified session cookie"):
    val assetRoot = Files.createTempDirectory("df-private-runtime-assets")
    try
      Files.writeString(assetRoot.resolve("index.html"), "<!doctype html>")
      Files.writeString(assetRoot.resolve("app.js"), "// synthetic")
      withPrivateServer(assetRoot = Some(assetRoot), sessionLookup = anaGatewayLookup) { started =>
        assertEquals(httpGet(started, "/dark-forest").status, 401)
        assertEquals(httpGet(started, "/dark-forest/app.js").status, 401)
        assertEquals(httpGet(started, "/dark-forest").body, """{"error":"unauthorized"}""")
        val cookie = Map("Cookie" -> s"df_session=$GatewayToken")
        assertEquals(httpGet(started, "/dark-forest", cookie).status, 200)
        assertEquals(httpGet(started, "/dark-forest/app.js", cookie).status, 200)
        assertEquals(httpGet(started, "/dark-forest/nope.js", cookie).status, 404)
        // M5-D2: a token that is NOT an external gateway row is anonymous — no leak, no
        // issuer fallback, closed 401 body (the synthetic session table is never consulted).
        val forged = httpGet(started, "/dark-forest", Map("Cookie" -> "df_session=forged-token"))
        assertEquals(forged.status, 401)
        assertEquals(forged.body, """{"error":"unauthorized"}""")
        assertEquals(forged.setCookies, Nil)
      }
    finally deleteTree(assetRoot)

  test("private routes: strict Host/Origin gate on app routes (no echo, forwarded refused)"):
    withPrivateServer() { started =>
      // The JDK client always sends Host: 127.0.0.1:<port> — the configured authority.
      // A foreign Origin on a gated app route is refused; forwarded headers are refused.
      val foreignOrigin = httpGet(started, "/dark-forest",
        Map("Origin" -> "https://evil.example"))
      assertEquals(foreignOrigin.status, 403)
      assertEquals(foreignOrigin.body,
        """{"error":"forbiddenOrigin","reason":"OriginMismatch"}""")
      val forwarded = httpGet(started, "/dark-forest",
        Map("X-Forwarded-For" -> "1.2.3.4"))
      assertEquals(forwarded.status, 403)
      assertEquals(forwarded.body,
        """{"error":"forbiddenOrigin","reason":"ForwardedHeaders"}""")
      // A same-origin https Origin PASSES the gate (then auth refuses: no cookie).
      val sameOrigin = httpGet(started, "/dark-forest",
        Map("Origin" -> s"https://127.0.0.1:${started.port}"))
      assertEquals(sameOrigin.status, 401)
      // Health probes are PUBLIC INSIDE the network: the gate does not apply to them.
      val liveForeignOrigin = httpGet(started, "/dark-forest/live",
        Map("Origin" -> "https://evil.example"))
      assertEquals(liveForeignOrigin.status, 200)
      val readyForeignOrigin = httpGet(started, "/dark-forest/ready",
        Map("Origin" -> "https://evil.example"))
      assertEquals(readyForeignOrigin.status, 200)
    }

  test("private ingest: shadow refuses WITH a valid bearer (503, hook untouched)"):
    val ingest = new SyntheticIngest()
    withPrivateServer(mode = PrivateMode.Shadow, ingest = Some(ingest),
      ingestToken = Some("synthetic-private-token")) { started =>
      val response = httpPost(started, "/dark-forest/ingest", ValidIngestBody,
        Map("Authorization" -> "Bearer synthetic-private-token"))
      assertEquals(response.status, 503)
      assertEquals(response.body, """{"error":"ingestUnavailable"}""")
      assertEquals(ingest.accepts, 0, "shadow must never reach the store boundary accept")
    }

  test("private ingest: serve accepts ONLY with the mounted token; absent token stays 401"):
    val ingest = new SyntheticIngest()
    withPrivateServer(mode = PrivateMode.Serve, ingest = Some(ingest),
      ingestToken = Some("synthetic-private-token")) { started =>
      assertEquals(httpPost(started, "/ingest", ValidIngestBody,
        Map("Authorization" -> "Bearer wrong")).status, 401)
      val accepted = httpPost(started, "/ingest", ValidIngestBody,
        Map("Authorization" -> "Bearer synthetic-private-token"))
      assertEquals(accepted.status, 204)
      assertEquals(ingest.accepts, 1)
      assertEquals(ingest.lastBatch.map(_.length), Some(1))
    }
    withPrivateServer(mode = PrivateMode.Serve, ingest = Some(new SyntheticIngest()),
      ingestToken = None) { started =>
      assertEquals(httpPost(started, "/dark-forest/ingest", ValidIngestBody,
        Map("Authorization" -> "Bearer anything")).status, 401)
    }

  test("private upgrade: strict origin gate + clean anonymous denial (no issuer, no leak)"):
    withPrivateServer() { started =>
      val correctOrigin = Some(s"https://127.0.0.1:${started.port}")
      // Foreign origin: the handshake is refused (403 at the strict gate).
      intercept[IllegalStateException](connectWs(started, Some("https://evil.example"), None))
      // Wrong scheme: refused.
      intercept[IllegalStateException](
        connectWs(started, Some(s"http://127.0.0.1:${started.port}"), None))
      // FORWARDED headers on the upgrade: refused outright.
      intercept[IllegalStateException](connectWs(started, correctOrigin, None,
        extraHeaders = Map("X-Forwarded-For" -> "1.2.3.4")))
      // Correct origin, NO cookie: the upgrade completes and the session is refused + closed.
      val anonymous = connectWs(started, correctOrigin, None)
      try
        assertEquals(anonymous.awaitServerFrame(),
          Some(ServerFrame.Refuse(RefusalCode.Unauthenticated)))
      finally anonymous.close()
      // M5-D2: a cookie whose token is NOT an external gateway row is refused the SAME way
      // (clean denial; the synthetic session table is never consulted; nothing is issued).
      val unknownCookie = connectWs(started, correctOrigin, Some("not-a-gateway-row"))
      try
        assertEquals(unknownCookie.awaitServerFrame(),
          Some(ServerFrame.Refuse(RefusalCode.Unauthenticated)))
      finally unknownCookie.close()
    }

  test("private upgrade: gateway-verified session gets the welcome (HTTP/WS share validation)"):
    withPrivateServer(sessionLookup = anaGatewayLookup) { started =>
      val client = connectWs(started, Some(s"https://127.0.0.1:${started.port}"),
        Some(GatewayToken))
      try
        client.sendClient(ClientFrame.Hello("private-m1"))
        client.awaitServerFrame() match
          case Some(ServerFrame.Welcome(actor, workspaces, _, _)) =>
            assertEquals(actor, "ana")
            assertEquals(workspaces, List("oak"))
          case other => fail(s"expected the welcome frame, got: $other")
      finally client.close()
    }

  test("private WS claim: shadow refuses with the closed Unavailable outcome; state untouched"):
    withPrivateServer(mode = PrivateMode.Shadow, sessionLookup = anaGatewayLookup) { started =>
      val client = connectWs(started, Some(s"https://127.0.0.1:${started.port}"),
        Some(GatewayToken))
      try
        client.sendClient(ClientFrame.Hello("private-m1"))
        client.awaitServerFrame()
        client.sendClient(ClientFrame.Command("cmd-ws-shadow-1", None,
          WireIntent.ClaimConversation(ObservedClaim(SyntheticSeed.targetConv.value, 7L))))
        client.awaitServerFrame() match
          case Some(ServerFrame.Result(commandId, conversationId, outcome, observed)) =>
            assertEquals(commandId, "cmd-ws-shadow-1")
            assertEquals(conversationId, SyntheticSeed.targetConv.value)
            assertEquals(outcome, Outcome.Unavailable)
            assertEquals(observed.owner, None, "a refusal never identifies an owner")
          case other => fail(s"expected a result frame, got: $other")
        // ZERO durable effect: the underlying store was never touched.
        assertEquals(ownershipOf(started.forest, SyntheticSeed.ana), Some(Ownership.Unowned))
        assertEquals(started.forest.receipt(SyntheticSeed.ana, CommandId("cmd-ws-shadow-1")), None)
      finally client.close()
    }

  test("private WS claim: serve follows the original policy (claim wins, owner badge visible)"):
    withPrivateServer(mode = PrivateMode.Serve, sessionLookup = anaGatewayLookup) { started =>
      val client = connectWs(started, Some(s"https://127.0.0.1:${started.port}"),
        Some(GatewayToken))
      try
        client.sendClient(ClientFrame.Hello("private-m1"))
        client.awaitServerFrame()
        client.sendClient(ClientFrame.Command("cmd-ws-serve-1", None,
          WireIntent.ClaimConversation(ObservedClaim(SyntheticSeed.targetConv.value, 7L))))
        client.awaitServerFrame() match
          case Some(ServerFrame.Result(_, _, outcome, observed)) =>
            assertEquals(outcome, Outcome.Claimed)
            assertEquals(observed.owner, Some("ana"))
          case other => fail(s"expected a result frame, got: $other")
        assertEquals(ownershipOf(started.forest, SyntheticSeed.ana),
          Some(Ownership.Owned(SyntheticSeed.ana)))
      finally client.close()
    }

  test("private WS mode fences: Plant/Manage/Explain frames are protocol violations with ZERO effect"):
    // The negotiated m2:m3:m4 hello on the fenced stack yields welcome + m2.supported ONLY
    // (no m3.choices, no m4.capabilities — the algebras are absent by construction). Every
    // M3/M4 frame is then a protocol violation: it NEVER reaches any store.
    val auditBefore = new M2TestForest().audit(Forest).length
    withPrivateServer(sessionLookup = anaGatewayLookup) { started =>
      val client = connectWs(started, Some(s"https://127.0.0.1:${started.port}"),
        Some(GatewayToken))
      try
        client.sendClient(ClientFrame.Hello("m2:m3:m4:private-d2"))
        client.awaitServerFrame() match
          case Some(ServerFrame.Welcome("ana", workspaces, _, _)) =>
            assertEquals(workspaces, List("oak"))
          case other => fail(s"expected the welcome frame, got: $other")
        client.awaitServerFrame() match
          case Some(M2ServerFrame.Supported(_, _, _, _)) => () // stages/maxRows/historyLimit/budget
          case other => fail(s"expected m2.supported, got: $other")
        // M3 Plant: no CreationStore on the fence => refusal, never a bypass.
        client.sendM3(M3ClientFrame.Plant("cmd-plant-d2", "oak", "synthetic-private-profile"))
        client.awaitServerFrame() match
          case Some(ServerFrame.Refuse(RefusalCode.BadRequest)) => ()
          case other => fail(s"expected the Plant refusal, got: $other")
      finally client.close()
      // ZERO durable effect: no receipt was reserved for the plant commandId.
      assertEquals(started.forest.receipt(SyntheticSeed.ana, CommandId("cmd-plant-d2")), None)
      assertEquals(started.forest.audit(Forest).length, auditBefore)
    }
    withPrivateServer(sessionLookup = anaGatewayLookup) { started =>
      val client = connectWs(started, Some(s"https://127.0.0.1:${started.port}"),
        Some(GatewayToken))
      try
        client.sendClient(ClientFrame.Hello("m2:m3:m4:private-d2"))
        client.awaitServerFrame() // welcome
        client.awaitServerFrame() // m2.supported
        // M4 ManageStatus: no Management/Explanation algebras on the fence => refusal.
        client.sendM4(M4ClientFrame.ManageStatus("cmd-m4status-d2"))
        client.awaitServerFrame() match
          case Some(ServerFrame.Refuse(RefusalCode.BadRequest)) => ()
          case other => fail(s"expected the Manage refusal, got: $other")
      finally client.close()
      assertEquals(started.forest.receipt(SyntheticSeed.ana, CommandId("cmd-m4status-d2")), None)
    }

  test("private WS M4 reads: negotiated History.rich stays ALIVE on the fenced stack"):
    // M5-D2 check: the M4-J1 read gate is the HELLO PREFIX (independent of the algebras) —
    // the fence DELEGATES readRichHistory, so negotiated M4 reads (incl. history) are NOT
    // accidentally disabled by the mode fences.
    withPrivateServer(sessionLookup = anaGatewayLookup) { started =>
      // Seed ONE synthetic topology node off the seeded conversation (in-memory fixture
      // hook; no durable effect).
      started.forest.addNodesBatch(List(syntheticTreeNode))
      val client = connectWs(started, Some(s"https://127.0.0.1:${started.port}"),
        Some(GatewayToken))
      try
        client.sendClient(ClientFrame.Hello("m2:m3:m4:private-d2-reads"))
        client.awaitServerFrame() // welcome
        client.awaitServerFrame() // m2.supported
        client.sendM2(M2ClientFrame.History("h-d2", Counter.of("1").get,
          "synthetic-private-node", None, 5, rich = true))
        client.awaitServerFrame() match
          case Some(M2ServerFrame.HistoryPage(_, _, nodeId, _, _, _)) =>
            assertEquals(nodeId, "synthetic-private-node")
          case other => fail(s"expected a history page (M4 reads must stay enabled), got: $other")
      finally client.close()
    }

  test("frozen behavior: without a private runtime the M1–M4 route table is unchanged"):
    // frozen = true exercises the FROZEN branch of the edited ServerApp (with the M1–M4
    // in-memory session store — the synthetic contract belongs to that branch ONLY).
    withPrivateServer(frozen = true) { started =>
      val issued = httpPost(started, "/dark-forest/test-session", """{"actor":"ana"}""")
      assertEquals(issued.status, 200)
      assert(issued.setCookies.exists(_.startsWith("df_session=")))
      assertEquals(httpGet(started, "/dark-forest/login").status, 200)
      assertEquals(httpGet(started, "/dark-forest/m2-metrics").status, 200)
      assertEquals(httpGet(started, "/dark-forest/ready").status, 200)
    }

  // ============================================================ M5-D4 fail-open corrections

  test("test port finder: the ephemeral probe binds LOOPBACK only (never wildcard)"):
    val socket = bindLoopbackEphemeral()
    try
      assert(socket.isBound, "the probe must actually bind")
      assert(socket.getInetAddress.isLoopbackAddress,
        s"the probe must bind loopback only: ${socket.getInetAddress}")
    finally socket.close()

  test("gateway resolver verify: ONE atomic call yields (actor, MANDATORY unexpired expiry)"):
    var calls = 0
    val future = Instant.now().plusSeconds(300)
    val resolver = new PrivateGatewaySessionResolver(digest => {
      calls += 1
      IO.pure(Some(("ana", future)))
    })
    assertEquals(resolver.verify(GatewayToken).unsafeRunSync(), Some(("ana", future)))
    assertEquals(calls, 1, "verify must be a SINGLE bounded lookup")
    // The trait surface rides the SAME single validated call (no second lookup path).
    calls = 0
    assertEquals(resolver.resolve(GatewayToken).unsafeRunSync(), Some("ana"))
    assertEquals(calls, 1)
    calls = 0
    assertEquals(resolver.expiresAt(GatewayToken).unsafeRunSync(), Some(future))
    assertEquals(calls, 1)
    // Expired and failed lookups NEVER yield a session: expiry is mandatory, errors closed.
    val expired = new PrivateGatewaySessionResolver(
      _ => IO.pure(Some(("ana", Instant.now().minusSeconds(60)))))
    assertEquals(expired.verify(GatewayToken).unsafeRunSync(), None)
    val failing = new PrivateGatewaySessionResolver(_ => IO.raiseError(new RuntimeException("boom")))
    assertEquals(failing.verify(GatewayToken).unsafeRunSync(), None)

  test("private upgrade: the expiry is ATTACHED — the session-bounded socket closes at expiry"):
    val shortExpiry = Instant.now().plusMillis(800)
    val lookup = gatewayLookup((GatewayToken, "ana", shortExpiry))
    withPrivateServer(sessionLookup = lookup) { started =>
      val client = connectWs(started, Some(s"https://127.0.0.1:${started.port}"), Some(GatewayToken))
      try
        client.sendClient(ClientFrame.Hello("private-m1"))
        client.awaitServerFrame() match
          case Some(ServerFrame.Welcome("ana", _, _, _)) => ()
          case other => fail(s"expected the welcome frame, got: $other")
        // Wait PAST the (attached) expiry, then send a command: the frozen lazy
        // sessionLiveGate must terminate the socket WITHOUT emitting a result frame.
        Thread.sleep(1200)
        client.sendClient(ClientFrame.Command("cmd-expired-1", None,
          WireIntent.ClaimConversation(ObservedClaim(SyntheticSeed.targetConv.value, 7L))))
        val closed = waitUntilClosed(client, FiniteDuration(3, "seconds"))
        assert(closed, "the session-bounded socket must close at expiry on the next command")
        assertEquals(client.awaitServerFrame(FiniteDuration(500, "millis")), None,
          "no authenticated/result frame may follow the expired command")
      finally client.close()
    }

  test("private routes: failed or expired gateway lookups never authenticate (HTTP + WS)"):
    val failingLookup: String => IO[Option[(String, Instant)]] =
      _ => IO.raiseError(new RuntimeException("boom"))
    withPrivateServer(sessionLookup = failingLookup) { started =>
      assertEquals(httpGet(started, "/dark-forest", Map("Cookie" -> s"df_session=$GatewayToken")).status, 401)
      val client = connectWs(started, Some(s"https://127.0.0.1:${started.port}"), Some(GatewayToken))
      try
        assertEquals(client.awaitServerFrame(), Some(ServerFrame.Refuse(RefusalCode.Unauthenticated)),
          "a failed lookup must yield the anonymous refusal — no authenticated frames")
      finally client.close()
    }
    val expiredLookup = gatewayLookup((GatewayToken, "ana", Instant.now().minusSeconds(60)))
    withPrivateServer(sessionLookup = expiredLookup) { started =>
      assertEquals(httpGet(started, "/dark-forest", Map("Cookie" -> s"df_session=$GatewayToken")).status, 401)
      val client = connectWs(started, Some(s"https://127.0.0.1:${started.port}"), Some(GatewayToken))
      try
        assertEquals(client.awaitServerFrame(), Some(ServerFrame.Refuse(RefusalCode.Unauthenticated)),
          "an expired session must yield the anonymous refusal — no authenticated frames")
      finally client.close()
    }

  test("private routes: duplicate/ambiguous df_session cookies are refused (HTTP + WS)"):
    val assetRoot = Files.createTempDirectory("df-private-dup-cookies")
    try
      Files.writeString(assetRoot.resolve("index.html"), "<!doctype html><p>synthetic</p>")
      withPrivateServer(assetRoot = Some(assetRoot),
        sessionLookup = gatewayLookup((GatewayToken, "ana", Instant.now().plusSeconds(3600)))) { started =>
        // TWO Cookie header fields carrying two different df_session values: malformed
        // (the request must not combine multiple Cookie headers) => anonymous 401.
        val builder = HttpRequest
          .newBuilder(URI.create(started.baseUri + "/dark-forest"))
          .timeout(Duration.ofSeconds(5))
          .header("Cookie", s"df_session=$GatewayToken")
          .header("Cookie", "df_session=synthetic-second")
        assertEquals(started.httpClient.send(builder.build(), JHttpResponse.BodyHandlers.ofString()).statusCode(), 401)
        // ONE Cookie header carrying TWO df_session pairs: ambiguous => anonymous 401.
        assertEquals(httpGet(started, "/dark-forest",
          Map("Cookie" -> s"df_session=$GatewayToken; df_session=synthetic-second")).status, 401)
        // WS: the same ambiguity => the frozen unauthenticated refusal (no auth frames).
        val client = connectWs(started, Some(s"https://127.0.0.1:${started.port}"), None,
          extraHeaders = Map("Cookie" -> s"df_session=$GatewayToken; df_session=synthetic-second"))
        try
          assertEquals(client.awaitServerFrame(), Some(ServerFrame.Refuse(RefusalCode.Unauthenticated)))
        finally client.close()
      }
    finally deleteTree(assetRoot)

  test("private secrets: regular-file NOFOLLOW gate, strict line ends, strict UTF-8, closed failures"):
    val dir = Files.createTempDirectory("df-private-secrets")
    try
      def write(name: String, bytes: Array[Byte]): String =
        val path = dir.resolve(name)
        Files.write(path, bytes)
        path.toString
      // VALID: exactly one trailing LF / CRLF is stripped; content survives.
      assertEquals(PrivateSecrets.readRequired(write("ok-lf", "synthetic-value\n".getBytes)).unsafeRunSync(),
        "synthetic-value")
      assertEquals(PrivateSecrets.readRequired(write("ok-crlf", "synthetic-value\r\n".getBytes)).unsafeRunSync(),
        "synthetic-value")
      // STANDALONE trailing CR is NEVER stripped => line-break refusal (fail closed).
      intercept[PrivateSecretError](
        PrivateSecrets.readRequired(write("cr", "synthetic-value\r".getBytes)).unsafeRunSync())
      // INVALID UTF-8 fails closed (no U+FFFD substitution).
      intercept[PrivateSecretError](
        PrivateSecrets.readRequired(write("utf8", Array[Byte]('s'.toByte, 0xFF.toByte, 0xFE.toByte))).unsafeRunSync())
      // EMPTY and OVERSIZE fail closed (bounded).
      intercept[PrivateSecretError](
        PrivateSecrets.readRequired(write("empty", Array[Byte]())).unsafeRunSync())
      intercept[PrivateSecretError](
        PrivateSecrets.readRequired(write("big", Array.fill(PrivateSecrets.MaxSecretBytes + 1)('x'.toByte))).unsafeRunSync())
      // NON-REGULAR present mounts fail closed: a symlink (NEVER followed) and a directory.
      val linkPath = dir.resolve("link-to-value")
      Files.createSymbolicLink(linkPath, dir.resolve("ok-lf"))
      intercept[PrivateSecretError](PrivateSecrets.readRequired(linkPath.toString).unsafeRunSync())
      intercept[PrivateSecretError](PrivateSecrets.readOptional(dir.toString).unsafeRunSync())
      // MISSING: required => failure; optional => None (ingest stays 401).
      intercept[PrivateSecretError](
        PrivateSecrets.readRequired(dir.resolve("missing").toString).unsafeRunSync())
      assertEquals(PrivateSecrets.readOptional(dir.resolve("missing").toString).unsafeRunSync(), None)
      // Failure messages NEVER carry content: fixed mount path + closed category only.
      val err = intercept[PrivateSecretError](
        PrivateSecrets.readRequired(dir.resolve("empty").toString).unsafeRunSync())
      assert(!err.getMessage.contains("synthetic-value"), s"no content may leak: ${err.getMessage}")
    finally deleteTree(dir)

  // ============================================================ M8 lane D — readonly live mode
  //
  // M8 [M8-LIVE-READ-ONLY-FOREST]: the explicit `readonly` mode is the TRUE read-only LIVE
  // mode. Contract: the EXACT shadow WRITE semantics are PRESERVED (every user mutation —
  // claims, releases, control — is refused at the store boundary with ZERO durable effect;
  // topology hooks refused; Plant/Manage/Explain algebras absent); reads delegate; mirror
  // ingest is permitted ONLY through the separately authenticated producer gate (bounded
  // constant-time Bearer; cookies never consulted) and ONLY with the privately mounted
  // ingest token. Synthetic-only; NO PostgreSQL, NO environment read/mutation.

  test("M8 readonly config: the explicit readonly mode parses; case/grammar variants refuse"):
    assertEquals(PrivateConfig.fromEnv(ReadonlyPrivateEnv).map(_.mode), Right(PrivateMode.Readonly))
    // The fail-closed default and the frozen modes are UNCHANGED.
    assertEquals(PrivateConfig.fromEnv(BasePrivateEnv).map(_.mode), Right(PrivateMode.Shadow))
    assertEquals(PrivateConfig.fromEnv(BasePrivateEnv + ("DF_PRIVATE_MODE" -> "shadow"))
      .map(_.mode), Right(PrivateMode.Shadow))
    assertEquals(PrivateConfig.fromEnv(BasePrivateEnv + ("DF_PRIVATE_MODE" -> "serve"))
      .map(_.mode), Right(PrivateMode.Serve))
    for bad <- List("Readonly", "READONLY", "read-only", "readonly-live", "live", "ro") do
      assert(PrivateConfig.fromEnv(BasePrivateEnv + ("DF_PRIVATE_MODE" -> bad)).isLeft,
        s"DF_PRIVATE_MODE=$bad must be refused")

  test("M8 D2 readonly config: workspace + canvas origin are REQUIRED (closed, no echo)"):
    assert(PrivateConfig.fromEnv(BasePrivateEnv + ("DF_PRIVATE_MODE" -> "readonly")).isLeft,
      "both readonly-only keys are required in readonly mode")
    assert(PrivateConfig.fromEnv(ReadonlyPrivateEnv - "DF_PRIVATE_WORKSPACE").isLeft)
    assert(PrivateConfig.fromEnv(ReadonlyPrivateEnv - "DF_PRIVATE_CANVAS_ORIGIN").isLeft)
    val parsed = PrivateConfig.fromEnv(ReadonlyPrivateEnv)
    assertEquals(parsed.map(_.mode), Right(PrivateMode.Readonly))
    assertEquals(parsed.toOption.flatMap(_.mirrorWorkspace), Some("/srv/darkforest-mirror-workspace"))
    assertEquals(parsed.toOption.flatMap(_.canvasOrigin.map(_.origin)), Some("https://canvas.invalid"))
    // shadow/serve parse WITHOUT the readonly-only keys; the fields stay None.
    val shadowParsed = PrivateConfig.fromEnv(BasePrivateEnv)
    // VALID shadowParsed FIRST — otherwise `.toOption.flatMap` would be vacuously None
    // (a parse failure must never hide behind the None assertions).
    assertEquals(shadowParsed.map(_.mode), Right(PrivateMode.Shadow))
    assertEquals(shadowParsed.toOption.flatMap(_.mirrorWorkspace), None)
    assertEquals(shadowParsed.toOption.flatMap(_.canvasOrigin), None)

  test("M8 D2 readonly config: DF_PRIVATE_WORKSPACE is an EXACT nonempty absolute path"):
    val sentinel = "zz-never-echoed-path"
    val invalid = List(
      "web", "/web ", " /web", s"/$sentinel ", s"/$sentinel/x ", "/web\n", "/web\t",
      "//web", "/./web", "/../web", "/", "", s"/$sentinel//x",
    )
    for bad <- invalid do
      val parsed = PrivateConfig.fromEnv(ReadonlyPrivateEnv + ("DF_PRIVATE_WORKSPACE" -> bad))
      assert(parsed.isLeft, s"workspace '$bad' must be refused")
      parsed.left.foreach(message =>
        assert(!message.contains(sentinel), s"the refusal must never echo the value: $message"))
    // A valid absolute path parses EXACTLY (no trimming of interior characters).
    assertEquals(
      PrivateConfig.fromEnv(ReadonlyPrivateEnv + ("DF_PRIVATE_WORKSPACE" -> "/srv/mirror-1"))
        .toOption.flatMap(_.mirrorWorkspace),
      Some("/srv/mirror-1"))

  test("M8 D2 readonly config: DF_PRIVATE_CANVAS_ORIGIN is strict and DISTINCT (no echo)"):
    val sentinel = "zz-never-echoed-origin"
    // A DISTINCT valid authority parses (strict PrivateAuthority grammar).
    assertEquals(
      PrivateConfig.fromEnv(ReadonlyPrivateEnv + ("DF_PRIVATE_CANVAS_ORIGIN" -> "https://canvas.invalid:8443"))
        .toOption.flatMap(_.canvasOrigin.map(_.origin)),
      Some("https://canvas.invalid:8443"))
    // The SAME authority as DF_PRIVATE_ORIGIN is REFUSED (distinct trusted origin).
    assert(PrivateConfig.fromEnv(
      ReadonlyPrivateEnv + ("DF_PRIVATE_CANVAS_ORIGIN" -> "https://forest.invalid")).isLeft)
    // Strict grammar — the SAME rules as DF_PRIVATE_ORIGIN (no trimming).
    for bad <- List("http://canvas.invalid", "canvas.invalid",
        s"https://$sentinel.invalid/path", s"https://$sentinel.invalid?x",
        s" https://$sentinel.invalid", s"https://$sentinel.invalid ",
        "https://*.invalid", s"https://user@$sentinel.invalid") do
      val parsed = PrivateConfig.fromEnv(
        ReadonlyPrivateEnv + ("DF_PRIVATE_CANVAS_ORIGIN" -> bad))
      assert(parsed.isLeft, s"canvas origin '$bad' must be refused")
      parsed.left.foreach(message =>
        assert(!message.contains(sentinel), s"the refusal must never echo the value: $message"))
    // A BLANK value counts as missing => the required refusal.
    assert(PrivateConfig.fromEnv(
      ReadonlyPrivateEnv + ("DF_PRIVATE_CANVAS_ORIGIN" -> "  ")).isLeft)

  test("M8 D2 readonly-only keys are REFUSED in shadow and serve (closed, no echo)"):
    val sentinel = "zz-never-echoed-value"
    val bases = List(BasePrivateEnv,
      BasePrivateEnv + ("DF_PRIVATE_MODE" -> "shadow"),
      BasePrivateEnv + ("DF_PRIVATE_MODE" -> "serve"))
    for base <- bases; key <- List("DF_PRIVATE_WORKSPACE", "DF_PRIVATE_CANVAS_ORIGIN") do
      val parsed = PrivateConfig.fromEnv(base + (key -> sentinel))
      assert(parsed.isLeft, s"$key must be refused outside readonly mode")
      parsed.left.foreach(message =>
        assert(!message.contains(sentinel), s"the refusal must never echo the value: $message"))
    // PRESENT-OR-BLANK: an empty value still counts as present (fail closed).
    assert(PrivateConfig.fromEnv(BasePrivateEnv + ("DF_PRIVATE_WORKSPACE" -> "")).isLeft)
    assert(PrivateConfig.fromEnv(BasePrivateEnv + ("DF_PRIVATE_CANVAS_ORIGIN" -> "")).isLeft)

  test("M8 readonly fence: user writes are refused with the EXACT shadow semantics (ZERO durable effect)"):
    val forest = new M2TestForest()
    val fence = new PrivateStoreFence(forest, None, PrivateMode.Readonly)
    val auditBefore = forest.audit(Forest).length
    val journalBefore = forest.journal(Forest).length
    val outcome = fence.submit(claimCommand(SyntheticSeed.ana, "cmd-readonly-1", 7L))
    assertEquals(outcome.reply, Reply.Unavailable)
    assertEquals(outcome.replayed, false)
    assertEquals(outcome.revision, -1L)
    // ZERO durable effect: the wrapped store was never touched (no owner, no receipt,
    // no audit/journal growth) — no user writes/claims/control in the readonly mode.
    assertEquals(ownershipOf(forest, SyntheticSeed.ana), Some(Ownership.Unowned))
    assertEquals(forest.receipt(SyntheticSeed.ana, CommandId("cmd-readonly-1")), None)
    assertEquals(forest.audit(Forest).length, auditBefore)
    assertEquals(forest.journal(Forest).length, journalBefore)
    // A release under the SAME semantics is refused identically (no owner could exist).
    assertEquals(fence.submit(releaseCommand(SyntheticSeed.ana, "cmd-readonly-2", 7L)).reply,
      Reply.Unavailable)
    assertEquals(forest.receipt(SyntheticSeed.ana, CommandId("cmd-readonly-2")), None)
    // The commandId was NOT consumed: a later serve run can still use it.
    val serveFence = new PrivateStoreFence(forest, None, PrivateMode.Serve)
    assertEquals(serveFence.submit(claimCommand(SyntheticSeed.ana, "cmd-readonly-1", 7L)).reply,
      Reply.Claimed(8L))

  test("M8 readonly fence: mirror ingest delegates ONLY through the mounted hook; shadow stays closed"):
    val forest = new M2TestForest()
    val ingest = new SyntheticIngest()
    val batch = List(syntheticIngestEvent)
    val readonly = new PrivateStoreFence(forest, Some(ingest), PrivateMode.Readonly)
    assert(readonly.accept(Forest, batch).isRight)
    assertEquals(ingest.accepts, 1)
    assertEquals(ingest.lastBatch, Some(batch))
    // NO mounted hook (no token file) => fail-closed retryable 503 mapping.
    val noHook = new PrivateStoreFence(new M2TestForest(), None, PrivateMode.Readonly)
    assertEquals(noHook.accept(Forest, batch), Left(IngestError.UnavailableScope))
    // Existing shadow semantics PRESERVED: shadow NEVER reaches the hook even with it
    // present (the accept count must not grow).
    val shadow = new PrivateStoreFence(forest, Some(ingest), PrivateMode.Shadow)
    assertEquals(shadow.accept(Forest, batch), Left(IngestError.UnavailableScope))
    assertEquals(ingest.accepts, 1, "shadow must never add another accept")
    // The ingest READ hooks delegate in readonly too (reads are allowed).
    assertEquals(readonly.ingestEvent(Forest, EventId("evt-private-fence-1")), None)

  test("M8 readonly: topology hooks refused and Plant/Manage/Explain algebras absent"):
    val fence: PrivateStoreFence =
      new PrivateStoreFence(new M2TestForest(), None, PrivateMode.Readonly)
    intercept[PrivateWriteRefused](fence.removeNode(NodeId("conv-oak-target")))
    intercept[PrivateWriteRefused](fence.updateSeverity(NodeId("conv-oak-target"), 1L))
    intercept[PrivateWriteRefused](fence.addNode(syntheticTreeNode))
    // Reads stay available; the write algebras are absent by construction.
    assert(fence.isInstanceOf[ForestReadStore], "the read surface must remain")
    assert(!fence.isInstanceOf[darkforest.core.CreationStore], "no CreationStore in readonly")
    assert(!fence.isInstanceOf[darkforest.core.ManagementStore], "no ManagementStore in readonly")
    assert(!fence.isInstanceOf[darkforest.core.management.ExplanationStore], "no ExplanationStore in readonly")

  test("M8 readonly routes: mirror ingest accepted ONLY with the mounted token"):
    val ingest = new SyntheticIngest()
    withPrivateServer(mode = PrivateMode.Readonly, ingest = Some(ingest),
      ingestToken = Some("synthetic-private-token")) { started =>
      // Wrong bearer => 401 (the separately authenticated producer gate; cookies never
      // consulted — a gateway session cookie is NOT an ingest credential).
      assertEquals(httpPost(started, "/ingest", ValidIngestBody,
        Map("Authorization" -> "Bearer wrong")).status, 401)
      assertEquals(httpPost(started, "/ingest", ValidIngestBody,
        Map("Cookie" -> s"df_session=$GatewayToken")).status, 401)
      val accepted = httpPost(started, "/dark-forest/ingest", ValidIngestBody,
        Map("Authorization" -> "Bearer synthetic-private-token"))
      assertEquals(accepted.status, 204)
      assertEquals(ingest.accepts, 1)
      assertEquals(ingest.lastBatch.map(_.length), Some(1))
    }
    // No token configured => ingest stays permanently 401 even with a bearer presented.
    withPrivateServer(mode = PrivateMode.Readonly, ingest = Some(new SyntheticIngest()),
      ingestToken = None) { started =>
      assertEquals(httpPost(started, "/dark-forest/ingest", ValidIngestBody,
        Map("Authorization" -> "Bearer anything")).status, 401)
    }

  test("M8 readonly routes: reads stay gateway-gated (no mock/picker, no anonymous surface)"):
    val assetRoot = Files.createTempDirectory("df-m8-readonly-assets")
    try
      Files.writeString(assetRoot.resolve("index.html"),
        """<!doctype html><div id="dark-forest-root"></div>""")
      withPrivateServer(mode = PrivateMode.Readonly, assetRoot = Some(assetRoot),
        canvasOrigin = Some(PrivateAuthority("canvas.invalid", 443)),
        sessionLookup = anaGatewayLookup) { started =>
        // Unauthenticated: 401 (no login HTML, no picker fallback).
        assertEquals(httpGet(started, "/dark-forest").status, 401)
        assertEquals(httpGet(started, "/dark-forest/test-session").status, 404)
        assertEquals(httpGet(started, "/dark-forest/login").status, 404)
        assertEquals(httpGet(started, "/dark-forest/demo").status, 404)
        // Gateway-verified individual session: authenticated reads work.
        val cookie = Map("Cookie" -> s"df_session=$GatewayToken")
        assertEquals(httpGet(started, "/dark-forest", cookie).status, 200)
        // Health probes remain PUBLIC INSIDE the isolated network.
        assertEquals(httpGet(started, "/dark-forest/live").status, 200)
        assertEquals(httpGet(started, "/dark-forest/ready").status, 200)
      }
    finally deleteTree(assetRoot)

  test("M8 readonly WS claim: closed Unavailable outcome; state untouched"):
    withPrivateServer(mode = PrivateMode.Readonly, sessionLookup = anaGatewayLookup) { started =>
      val client = connectWs(started, Some(s"https://127.0.0.1:${started.port}"),
        Some(GatewayToken))
      try
        client.sendClient(ClientFrame.Hello("private-m1"))
        client.awaitServerFrame()
        client.sendClient(ClientFrame.Command("cmd-ws-readonly-1", None,
          WireIntent.ClaimConversation(ObservedClaim(SyntheticSeed.targetConv.value, 7L))))
        client.awaitServerFrame() match
          case Some(ServerFrame.Result(commandId, conversationId, outcome, observed)) =>
            assertEquals(commandId, "cmd-ws-readonly-1")
            assertEquals(conversationId, SyntheticSeed.targetConv.value)
            assertEquals(outcome, Outcome.Unavailable)
            assertEquals(observed.owner, None, "a refusal never identifies an owner")
          case other => fail(s"expected a result frame, got: $other")
        // ZERO durable effect: the underlying store was never touched.
        assertEquals(ownershipOf(started.forest, SyntheticSeed.ana), Some(Ownership.Unowned))
        assertEquals(started.forest.receipt(SyntheticSeed.ana, CommandId("cmd-ws-readonly-1")), None)
      finally client.close()
    }

  // ============================================================ M8 D2 — readonly boot surfaces

  test("M8 D2 readonly index: authenticated injection of the trusted bootstrap attributes"):
    val assetRoot = Files.createTempDirectory("df-m8-readonly-index")
    try
      // D3: the markup mirrors the REAL browser/web/index.html mount (relative asset
      // references included; NO backslash anywhere).
      Files.writeString(assetRoot.resolve("index.html"),
        """<!doctype html><html><head><link rel="stylesheet" href="./style.css" /></head>""" +
        """<body><div id="dark-forest-root"></div>""" +
        """<script type="module" src="./main.js"></script></body></html>""")
      withPrivateServer(mode = PrivateMode.Readonly, assetRoot = Some(assetRoot),
        canvasOrigin = Some(PrivateAuthority("canvas.invalid", 443)),
        sessionLookup = anaGatewayLookup) { started =>
        // Unauthenticated: 401 — the injection surface never discloses without verification.
        assertEquals(httpGet(started, "/dark-forest").status, 401)
        assertEquals(httpGet(started, "/dark-forest/index.html").status, 401)
        val cookie = Map("Cookie" -> s"df_session=$GatewayToken")
        // The SAME injected surface for the root, the slash form and the explicit asset.
        for path <- List("/dark-forest", "/dark-forest/", "/dark-forest/index.html") do
          val response = httpGet(started, path, cookie)
          assertEquals(response.status, 200, s"GET $path")
          // (The trailing """" trick keeps the CLOSING quote inside the searched string.)
          assert(response.body.contains("""data-readonly="true""""),
            s"$path: data-readonly")
          assert(response.body.contains("""data-canvas-origin="https://canvas.invalid""""),
            s"$path: data-canvas-origin")
          assert(response.body.contains("""<div id="dark-forest-root" data-readonly="true""""),
            s"$path: the attributes ride the mount marker")
          // D3: NO stray backslash may ever be injected (the triple-quote bug class).
          assert(!response.body.contains("\\"), s"$path: no stray backslash")
          // D3: relative asset references become ABSOLUTE /dark-forest/ paths.
          assert(response.body.contains("href=\"/dark-forest/style.css\""),
            s"$path: absolute stylesheet path")
          assert(response.body.contains("src=\"/dark-forest/main.js\""),
            s"$path: absolute script path")
          assert(!response.body.contains("href=\"./") && !response.body.contains("src=\"./"),
            s"$path: no relative asset reference may remain")
          assertEquals(response.cacheControl, Some("no-store"), s"$path: no-store required")
        // The RAW file is never served as-is in readonly.
        assert(!httpGet(started, "/dark-forest", cookie).body
          .contains("""<div id="dark-forest-root"></div>"""),
          "the raw un-injected mount must never be served")
      }
    finally deleteTree(assetRoot)

  test("M8 D2 readonly index: EVERY injection anomaly fails closed (503, no raw asset)"):
    val assetRoot = Files.createTempDirectory("df-m8-readonly-index-fail")
    try
      val cookie = Map("Cookie" -> s"df_session=$GatewayToken")
      val canvas = Some(PrivateAuthority("canvas.invalid", 443))
      // MISSING mount marker => fail closed (NO raw asset, NO partial injection).
      Files.writeString(assetRoot.resolve("index.html"), "<!doctype html><html></html>")
      withPrivateServer(mode = PrivateMode.Readonly, assetRoot = Some(assetRoot),
        canvasOrigin = canvas, sessionLookup = anaGatewayLookup) { started =>
        val response = httpGet(started, "/dark-forest", cookie)
        assertEquals(response.status, 503)
        assertEquals(response.body, """{"error":"readonlyIndexRefused"}""")
      }
      // DUPLICATE mount marker => fail closed (ambiguous, never guessed).
      Files.writeString(assetRoot.resolve("index.html"),
        """<div id="dark-forest-root"></div><div id="dark-forest-root"></div>""")
      withPrivateServer(mode = PrivateMode.Readonly, assetRoot = Some(assetRoot),
        canvasOrigin = canvas, sessionLookup = anaGatewayLookup) { started =>
        assertEquals(httpGet(started, "/dark-forest", cookie).status, 503)
      }
      // readonly runtime WITHOUT a canvas origin (inconsistent wiring) => fail closed.
      withPrivateServer(mode = PrivateMode.Readonly, assetRoot = Some(assetRoot),
        canvasOrigin = None, sessionLookup = anaGatewayLookup) { started =>
        assertEquals(httpGet(started, "/dark-forest", cookie).status, 503)
      }
      // Missing asset root => fail closed.
      withPrivateServer(mode = PrivateMode.Readonly, assetRoot = None,
        canvasOrigin = canvas, sessionLookup = anaGatewayLookup) { started =>
        assertEquals(httpGet(started, "/dark-forest", cookie).status, 503)
      }
    finally deleteTree(assetRoot)

  test("M8 D2 readonly index: shadow/serve keep the frozen RAW index behavior (no injection)"):
    val assetRoot = Files.createTempDirectory("df-m8-readonly-index-shadow")
    try
      val raw = """<!doctype html><html><body><div id="dark-forest-root"></div></body></html>"""
      Files.writeString(assetRoot.resolve("index.html"), raw)
      withPrivateServer(mode = PrivateMode.Shadow, assetRoot = Some(assetRoot),
        sessionLookup = anaGatewayLookup) { started =>
        val cookie = Map("Cookie" -> s"df_session=$GatewayToken")
        val response = httpGet(started, "/dark-forest", cookie)
        assertEquals(response.status, 200)
        assertEquals(response.body, raw, "shadow must serve the raw asset byte-identically")
        assertEquals(response.cacheControl, Some("no-store"))
      }
    finally deleteTree(assetRoot)

  test("M8 D2 readonly reads wrapper: Read-only grants, ZERO snapshot rows, authorization delegated"):
    val stubRow = darkforest.wire.NodeRecord(
      id = "conv-stub", born = 0.0, state = "Live", parent = None,
      conversation = Some("conv-stub"), assignment = None, badge = "",
      topLevelCanvas = None,
      claim = Some(darkforest.wire.ClaimBadge(None, Counter.of("0").get)))
    val stub = new ForestReads:
      def workspacesFor(actor: darkforest.core.ActorId): IO[List[String]] =
        IO.pure(List("oak", "willow"))
      def grantsFor(actor: darkforest.core.ActorId): IO[List[String]] =
        IO.pure(List("Read", "Claim", "Plant"))
      def snapshot(actor: darkforest.core.ActorId, rowLimit: Int): IO[WindowSnapshot] =
        IO.pure(WindowSnapshot(42L, List(stubRow)))
      override def manageWorkspacesFor(actor: darkforest.core.ActorId): IO[Set[String]] =
        IO.pure(Set("oak"))
      override def manageTargetsAuthorized(actor: darkforest.core.ActorId,
          conversationIds: List[String]): IO[Boolean] = IO.pure(true)
    val wrapped = new PrivateReadonlyReads(stub)
    // Authorization surfaces delegate EXACTLY (workspacesFor unchanged; M4 probes delegate).
    assertEquals(wrapped.workspacesFor(SyntheticSeed.ana).unsafeRunSync(),
      List("oak", "willow"))
    assertEquals(wrapped.manageWorkspacesFor(SyntheticSeed.ana).unsafeRunSync(), Set("oak"))
    assertEquals(wrapped.manageTargetsAuthorized(SyntheticSeed.ana, List("conv-stub"))
      .unsafeRunSync(), true)
    // NO M1 flat snapshot disclosure: ZERO rows, watermark 0 (fail closed).
    assertEquals(wrapped.snapshot(SyntheticSeed.ana, 10).unsafeRunSync(),
      WindowSnapshot(0L, Nil))
    // The announced grant vocabulary is restricted to Read ONLY.
    assertEquals(wrapped.grantsFor(SyntheticSeed.ana).unsafeRunSync(), List("Read"))

  test("M8 D2 gateway resolver: a MISSING identity (null actor row) fails closed (anonymous)"):
    val resolver = new PrivateGatewaySessionResolver(
      _ => IO.pure(Some((null, Instant.now().plusSeconds(300)))))
    assertEquals(resolver.verify(GatewayToken).unsafeRunSync(), None)
    assertEquals(resolver.resolve(GatewayToken).unsafeRunSync(), None)
    assertEquals(resolver.expiresAt(GatewayToken).unsafeRunSync(), None)

  test("M8 D3 PrivateReadonlyIndex: the ACTUAL browser marker (no backslash) injects exactly"):
    // The REAL mount markup of browser/web/index.html (relative asset references
    // included; NO backslash anywhere — the D2 triple-quoted literals carried a
    // LITERAL backslash and could never match this).
    val actual =
      """<!doctype html>
        |<html lang="en">
        |  <head>
        |    <link rel="stylesheet" href="./style.css" />
        |  </head>
        |  <body>
        |    <div id="dark-forest-root"></div>
        |    <script type="module" src="./main.js"></script>
        |  </body>
        |</html>""".stripMargin
    val rendered = PrivateReadonlyIndex.render(
      actual.getBytes(StandardCharsets.UTF_8), "https://canvas.invalid")
    assert(rendered.isDefined, "the real marker must inject")
    val html = rendered.get
    assert(html.contains("data-readonly=\"true\""), s"no backslash corruption: $html")
    assert(html.contains("data-canvas-origin=\"https://canvas.invalid\""),
      s"the origin value must be intact: $html")
    assert(!html.contains("\\"), "NO stray backslash may ever be injected")
    // D3: relative asset references become ABSOLUTE /dark-forest/ paths.
    assert(html.contains("href=\"/dark-forest/style.css\""), s"$html")
    assert(html.contains("src=\"/dark-forest/main.js\""), s"$html")
    assert(!html.contains("href=\"./") && !html.contains("src=\"./"), s"$html")
    // Fail closed: missing marker; duplicate marker.
    assertEquals(
      PrivateReadonlyIndex.render("<html></html>".getBytes(StandardCharsets.UTF_8),
        "https://c.invalid"), None)
    assertEquals(
      PrivateReadonlyIndex.render(
        "<div id=\"dark-forest-root\"></div><div id=\"dark-forest-root\"></div>"
          .getBytes(StandardCharsets.UTF_8),
        "https://c.invalid"), None)
    // Malformed UTF-8 fails closed.
    assertEquals(
      PrivateReadonlyIndex.render(Array[Byte]('d'.toByte, 0xFF.toByte, 0xFE.toByte),
        "https://c.invalid"), None)

  test("M8 D3 readonly revocation: a flipped gateway lookup cuts the live socket"):
    // A SYNTHETIC mutable gateway row: valid at upgrade, REVOKED mid-session. The
    // private READONLY WS upgrade wires the revalidation callback (shadow/serve keep
    // the frozen None composition — guarded by the D4 test below). The fixture
    // models a FIXED expiry (`future` is computed ONCE — the D4 gate requires STRICT
    // expiry EQUALITY with the value attached at upgrade, never mere non-expiry).
    // The NEXT gated outbound dequeue fails: the terminal refusal rides the socket
    // INSTEAD of the application result, the session is cut once and no queued
    // application frame leaks.
    val revoked = new java.util.concurrent.atomic.AtomicBoolean(false)
    val future = Instant.now().plusSeconds(3600)
    val lookup: String => IO[Option[(String, Instant)]] =
      _ => IO.pure(if revoked.get() then None else Some(("ana", future)))
    withPrivateServer(mode = PrivateMode.Readonly, sessionLookup = lookup) { started =>
      val client = connectWs(started, Some(s"https://127.0.0.1:${started.port}"),
        Some(GatewayToken))
      try
        client.sendClient(ClientFrame.Hello("private-m1"))
        client.awaitServerFrame() match
          case Some(ServerFrame.Welcome("ana", _, _, _)) => ()
          case other => fail(s"expected the welcome frame, got: $other")
        // The session is valid: the closed readonly claim result flows through the gate.
        client.sendClient(ClientFrame.Command("cmd-d3-live-1", None,
          WireIntent.ClaimConversation(ObservedClaim(SyntheticSeed.targetConv.value, 7L))))
        client.awaitServerFrame() match
          case Some(ServerFrame.Result(_, _, Outcome.Unavailable, _)) => ()
          case other => fail(s"expected the closed result, got: $other")
        // FLIP the external gateway row to revoked/missing MID-SESSION.
        revoked.set(true)
        // The next outbound dequeue fails the fresh gateway check: the TERMINAL refusal
        // replaces the application result and the socket ends (close handshake intact).
        client.sendClient(ClientFrame.Command("cmd-d3-live-2", None,
          WireIntent.ClaimConversation(ObservedClaim(SyntheticSeed.targetConv.value, 7L))))
        client.awaitServerFrame() match
          case Some(ServerFrame.Refuse(RefusalCode.Unauthenticated)) => ()
          case other => fail(s"expected the terminal refusal, got: $other")
        assert(waitUntilClosed(client, FiniteDuration(5, "seconds")),
          "the revoked socket must end after the terminal refusal")
        assertEquals(client.awaitServerFrame(FiniteDuration(500, "millis")), None,
          "no frame may follow the terminal refusal (no queued-frame leak)")
      finally client.close()
    }

  test("M8 D4: shadow/serve private upgrades keep the frozen un-gated composition"):
    // A mutable gateway row flipped AFTER upgrade: in shadow the frozen None composition
    // has NO revalidation gate — the session-bounded socket is governed ONLY by the
    // frozen attached expiry (a far-future expiry keeps the socket alive past the flip;
    // the closed readonly-style claim refusal still rides the frozen path).
    val revoked = new java.util.concurrent.atomic.AtomicBoolean(false)
    val future = Instant.now().plusSeconds(3600)
    val lookup: String => IO[Option[(String, Instant)]] =
      _ => IO.pure(if revoked.get() then None else Some(("ana", future)))
    withPrivateServer(mode = PrivateMode.Shadow, sessionLookup = lookup) { started =>
      val client = connectWs(started, Some(s"https://127.0.0.1:${started.port}"),
        Some(GatewayToken))
      try
        client.sendClient(ClientFrame.Hello("private-m1"))
        client.awaitServerFrame() match
          case Some(ServerFrame.Welcome("ana", _, _, _)) => ()
          case other => fail(s"expected the welcome frame, got: $other")
        revoked.set(true) // flip AFTER upgrade — shadow has NO gate: nothing is cut
        client.sendClient(ClientFrame.Command("cmd-d4-shadow-1", None,
          WireIntent.ClaimConversation(ObservedClaim(SyntheticSeed.targetConv.value, 7L))))
        client.awaitServerFrame() match
          case Some(ServerFrame.Result(_, _, Outcome.Unavailable, _)) => ()
          case other => fail(s"expected the frozen closed result, got: $other")
        // The socket is still alive (frozen composition; the far-future expiry governs).
        assert(!waitUntilClosed(client, FiniteDuration(300, "millis")),
          "shadow must keep the frozen un-gated composition")
      finally client.close()
    }

  test("M8 D4 readonly fence: the legacy flat lookup/history paths refuse (no orphan leak)"):
    val forest = new M2TestForest()
    val fence = new PrivateStoreFence(forest, None, PrivateMode.Readonly)
    // The legacy flat direct-conversation paths return None in readonly ONLY — the old
    // M1 surface can never leak orphan/descendant information.
    assertEquals(fence.lookup(SyntheticSeed.ana, SyntheticSeed.targetConv), None)
    assertEquals(fence.history(SyntheticSeed.ana, SyntheticSeed.targetConv, 10), None)
    // shadow/serve delegate EXACTLY (frozen behavior preserved).
    val shadow = new PrivateStoreFence(forest, None, PrivateMode.Shadow)
    assertEquals(shadow.lookup(SyntheticSeed.ana, SyntheticSeed.targetConv),
      forest.lookup(SyntheticSeed.ana, SyntheticSeed.targetConv))
    assertEquals(shadow.history(SyntheticSeed.ana, SyntheticSeed.targetConv, 10),
      forest.history(SyntheticSeed.ana, SyntheticSeed.targetConv, 10))
    // The M2 read surface is UNCHANGED: readHistory/resolve/window still delegate in readonly.
    assertEquals(
      fence.readHistory(SyntheticSeed.ana, Forest, NodeId("conv-oak-target"), None, 10),
      forest.readHistory(SyntheticSeed.ana, Forest, NodeId("conv-oak-target"), None, 10))
    assertEquals(
      fence.resolve(SyntheticSeed.ana, Forest, NodeId("conv-oak-target")),
      forest.resolve(SyntheticSeed.ana, Forest, NodeId("conv-oak-target")))

  private def bindLoopbackEphemeral(): java.net.ServerSocket =
    // M5-D4: the test port finder binds ONLY loopback — never the wildcard — even
    // momentarily (an ephemeral bind on the wildcard would briefly expose the probe).
    new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress)

  private def waitUntilClosed(client: TestWs, within: FiniteDuration): Boolean =
    val deadline = System.currentTimeMillis() + within.toMillis
    var done = false
    while !done && System.currentTimeMillis() < deadline do
      done = client.isClosed
      if !done then Thread.sleep(25)
    done

  private def deleteTree(root: Path): Unit =
    // Bounded recursive delete of the TEST TEMP tree only.
    try
      Files.walk(root).sorted(java.util.Comparator.reverseOrder()).forEach { path =>
        Files.deleteIfExists(path)
        ()
      }
    catch case _: Throwable => ()