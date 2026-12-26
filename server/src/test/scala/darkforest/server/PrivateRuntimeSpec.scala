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
      if frozen then None else Some(PrivateRuntime(mode, authority, readiness))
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

  private final case class TestResponse(status: Int, body: String, setCookies: List[String])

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