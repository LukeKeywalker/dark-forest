package darkforest.server

import cats.effect.{ExitCode, IO, IOApp}
import darkforest.core.*
import darkforest.core.ingest.*
import darkforest.memory.MemoryStore

import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, CodingErrorAction, StandardCharsets}
import java.nio.file.{Files, LinkOption, Paths}

/**
 * M9 integration-lane AUDIT CHILD — standalone foreground audit of the M9 creation/ownership
 * invariants against the REAL reference interpreter ([MemoryStore] over the SyntheticSeed
 * baseline) under [DF-M9-LIVE-CREATE].
 *
 * STATIC DRAFT: nothing here was executed, built or verified by this lane; the M9 coordinator
 * exclusively owns all gates after freeze. This file lives in `tools/m9/audit/` (the M9
 * integration lane's assigned area); the sbt project wiring (`tools/m9/audit`, non-product,
 * `dependsOn(server)` WITHOUT touching server's own dependencies — the `memory % "test->compile"`
 * axis already reaches MemoryStore, main class `darkforest.server.M9Audit`) is PROPOSED to the
 * build owner in tools/m9/audit/README.md. Nothing in this lane edits any build file.
 *
 * FLOW (every step fail-closed; the ONLY output is ONE closed JSON on stdout, nothing else):
 *  1. ONE bounded strict-UTF-8 stdin envelope {"scenario": "m9-invariants"} — EXACTLY ONE
 *     key, EXACTLY ONE closed scenario id; anything else fails closed at stage "input";
 *  2. guarded env BEFORE any work: M9_AUDIT == "invariants" (stage "env"); the child performs
 *     NO database I/O of any kind (the audit targets the in-process reference interpreter);
 *  3. guard pointers (defence in depth, stat ONLY, never opened): target/verification/pg.run
 *     must exist regular non-symlink (stage "guard") — the audit runs inside the guarded slot
 *     context even though it touches no database;
 *  4. the scenario drives the REAL store algebras synchronously (single lock; deterministic;
 *     NO network, NO adapter, NO threads): reservation -> private refusal receipts -> dispatch
 *     -> settle exactly once -> born-owned creator claim -> teammate read -> release/reclaim
 *     chain -> stale/steal/notOwner denials -> cross-family + changed-input command-key reuse
 *     -> idempotent replays -> replay WITHOUT resurrection -> observation-first ingest staging
 *     -> exact-duplicate dedupe -> per-conversation independence -> disconnect-lifetime fact;
 *  5. EXACTLY ONE flat count JSON {reservations, refusals, confirmations, staleSettles, claims,
 *     releases, replays, denials, observations, dedupes, independence} (ALL pinned EXACT by the
 *     lane-J driver: 3, 4, 3, 1, 2, 2, 3, 6, 1, 1, 1) else EXACTLY ONE {"stage": "<closed>"}
 *     + exit 1. No logs/ids/bodies/credentials/env values, ever.
 *
 * CLOSED STAGES: usage, input, env, guard, store, reserve, status, refuse, dispatch, confirm,
 *   stale-settle, claim, release, reclaim, replay, cross-family, stale-rev, disconnect,
 *   observation, dedupe, independence, summary, internal.
 *
 * KEY CONTRACT FACTS (statically verified against the real sources; the M9 server suites
 * M9CreatorOwnershipSpec / M9RecoveryRaceSpec exercise the SAME algebras): confirmation creates
 * the conversation row BORN OWNED by the creator at rev 1 (decision-2; one `create` journal row
 * + one `confirmed` audit, NO synthetic claim receipt); refusal receipts are PRIVATE and bind
 * the command key forever (replay never silently plants); settle is attempt-CAS guarded
 * (SettleReply.Stale on replay); command ids are globally unique per actor+forest ACROSS families
 * (CommandIdReuse); ownership is NOT time- or connection-bound (no lease, no TTL, no reclaim on
 * replay/reconnect/restart); an exact-duplicate observer batch is a deduped no-op.
 */
object M9Audit extends IOApp:

  // ------------------------------------------------------------------ pinned constants

  /** The fixed forest + workspace (SyntheticSeed facts; NEVER real identities). */
  private val Forest: ForestId = SyntheticSeed.forestId // "main"
  private val Oak: WorkspaceId = SyntheticSeed.oak // "oak"
  private val Ana: ActorId = SyntheticSeed.ana // worker: Read+Claim+Plant+Manage
  private val Ben: ActorId = SyntheticSeed.ben // worker: same grant set
  private val Rae: ActorId = SyntheticSeed.rae // READER: Read-only; NO Plant membership
  private val Maple: ActorId = ActorId("m9-audit-outsider") // no membership anywhere

  /** Frozen canonical lowercase UUIDs (8-4-4-4-12 hex) — synthetic reservations. */
  private val UA: String = "e5f6a7b8-c9d0-4e1f-8a2b-3c4d5e6f7a8b"
  private val UB: String = "f6a7b8c9-d0e1-4f2a-9b3c-4d5e6f7a8b9c"
  private val UC: String = "a7b8c9d0-e1f2-4a3b-8c4d-5e6f7a8b9c0d"
  private val ConvUA: ConversationId = ConversationId(s"canvas:$UA")
  private val ConvUB: ConversationId = ConversationId(s"canvas:$UB")
  private val ConvUC: ConversationId = ConversationId(s"canvas:$UC")

  /** Deterministic synthetic clock values (millis) — the store clock is injected. */
  private val T0: Long = 1700000000000L
  private val T1: Long = T0 + 1000L
  private val T2: Long = T0 + 2000L
  private val T3: Long = T0 + 60000000L // far future: ownership is NOT time-based

  /** Bounded stdin (bytes); ONE byte past the cap proves overflow without accumulating. */
  private val MaxInputBytes: Int = 64 * 1024

  // ------------------------------------------------------------------ entry

  def run(args: List[String]): IO[ExitCode] =
    pipeline(args).attempt.flatMap {
      case Right(counts) => safeEmit(summaryJson(counts)) *> IO.pure(ExitCode.Success)
      case Left(failure: AuditFailure) => safeEmit(stageJson(failure.stage)) *> IO.pure(ExitCode.Error)
      // ANY other throwable: the CLOSED internal stage only — never a message, never a stack.
      case Left(_) => safeEmit(stageJson("internal")) *> IO.pure(ExitCode.Error)
    }.handleErrorWith(_ => safeEmit(stageJson("internal")) *> IO.pure(ExitCode.Error))

  /** Exactly-one-JSON guarantee: emission failure is swallowed into a silent non-zero exit. */
  private def safeEmit(line: String): IO[Unit] = IO(println(line)).handleError(_ => ())

  private def summaryJson(c: Counts): String =
    s"""{"reservations":${c.reservations},"refusals":${c.refusals},"confirmations":${c.confirmations},""" +
      s""""staleSettles":${c.staleSettles},"claims":${c.claims},"releases":${c.releases},""" +
      s""""replays":${c.replays},"denials":${c.denials},"observations":${c.observations},""" +
      s""""dedupes":${c.dedupes},"independence":${c.independence}}"""

  private def stageJson(stage: String): String = s"""{"stage":"$stage"}"""

  /** Closed-stage failure carrying ONLY the fixed stage string (never content). */
  private final class AuditFailure(val stage: String) extends RuntimeException(stage)

  private def raise(stage: String): IO[Nothing] = IO.raiseError(new AuditFailure(stage))

  private final case class Counts(
      reservations: Int,
      refusals: Int,
      confirmations: Int,
      staleSettles: Int,
      claims: Int,
      releases: Int,
      replays: Int,
      denials: Int,
      observations: Int,
      dedupes: Int,
      independence: Int,
  )

  // ------------------------------------------------------------------ pipeline

  private def pipeline(args: List[String]): IO[Counts] =
    if args.nonEmpty then raise("usage")
    else
      for
        text <- readStdin()
        input <- parseInput(text)
        _ <- checkModeEnv(input.scenario)
        _ <- checkGuardPointers()
        counts <- IO.blocking(runScenario())
        _ <- IO.blocking(checkSummary(counts))
      yield counts

  /** The driver pins the EXACT scenario totals; a drifted count fails closed at "summary". */
  private def checkSummary(c: Counts): Unit =
    if c.reservations != 3 || c.refusals != 4 || c.confirmations != 3 || c.staleSettles != 1
      || c.claims != 2 || c.releases != 2 || c.replays != 3 || c.denials != 6
      || c.observations != 1 || c.dedupes != 1 || c.independence != 1
    then throw new AuditFailure("summary")

  // ------------------------------------------------------------------ stdin (bounded)

  private def readStdin(): IO[String] = IO.blocking {
    val in = System.in
    val buffer = new java.io.ByteArrayOutputStream(1 << 16)
    val chunk = new Array[Byte](1 << 16)
    var total = 0
    var read = in.read(chunk)
    while read > 0 do
      total += read
      // BOUNDED: one byte past the cap proves overflow without accumulating it.
      if total > MaxInputBytes then throw new AuditFailure("input")
      buffer.write(chunk, 0, read)
      read = in.read(chunk)
    // STRICT UTF-8 (REPORT): malformed input fails closed, never substitutes.
    try
      StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(buffer.toByteArray))
        .toString
    catch case _: CharacterCodingException => throw new AuditFailure("input")
  }

  // ------------------------------------------------------------------ envelope schema

  private final case class Input(scenario: String)

  private def parseInput(text: String): IO[Input] =
    IO.blocking {
      val root =
        try ujson.read(text)
        catch case _: Throwable => throw new AuditFailure("input")
      val obj = root match
        case o: ujson.Obj => o
        case _ => throw new AuditFailure("input")
      // CLOSED key set: exactly "scenario" — nothing else is ever honored.
      val fields = obj.value
      if fields.keySet != Set("scenario") then throw new AuditFailure("input")
      fields("scenario") match
        case ujson.Str(s) => Input(s)
        case _ => throw new AuditFailure("input")
    }

  private def checkModeEnv(scenario: String): IO[Unit] =
    if scenario != "m9-invariants" then raise("input")
    else
      IO.blocking(sys.env.get("M9_AUDIT")) match
        case Some(v) if v == "invariants" => IO.unit
        case _ => raise("env")

  /** Guard pointers (defence in depth): stat ONLY, never opened (same discipline as M8). */
  private def checkGuardPointers(): IO[Unit] =
    IO.blocking {
      val pgRun = Paths.get("target/verification/pg.run")
      val ok = Files.exists(pgRun, LinkOption.NO_FOLLOW)
        && !Files.isSymbolicLink(pgRun)
        && Files.isRegularFile(pgRun)
      if !ok then throw new AuditFailure("guard")
    }

  // ------------------------------------------------------------------ the scenario

  /**
   * The M9 invariant scenario over the REAL reference interpreter. Every check throws the
   * CLOSED stage on the FIRST mismatch (fail closed; nothing partial ever passes). Counters
   * surface ONLY via the closed summary.
   */
  private def runScenario(): Counts =
    val store = new MemoryStore()
    try
      var reservations = 0
      var refusals = 0
      var confirmations = 0
      var staleSettles = 0
      var claims = 0
      var releases = 0
      var replays = 0
      var denials = 0
      var observations = 0
      var dedupes = 0
      var independence = 0

      def requireOk(condition: Boolean, stage: String): Unit =
        if !condition then throw new AuditFailure(stage)

      def plant(actor: ActorId, commandId: String, uuid: String, profile: String = "gardener",
          workspace: WorkspaceId = Oak, now: Long = T0): PlantOutcome =
        store.plant(Plant(Forest, actor, CommandId(commandId), workspace, profile), uuid, now)

      def claim(actor: ActorId, commandId: String, conv: ConversationId, rev: Long): CommandOutcome =
        store.submit(Command(Forest, actor, CommandId(commandId), conv, Intent.Claim(rev)))

      def release(actor: ActorId, commandId: String, conv: ConversationId, rev: Long): CommandOutcome =
        store.submit(Command(Forest, actor, CommandId(commandId), conv, Intent.Release(rev)))

      def auditCount(kind: String, conv: Option[ConversationId] = None, actor: ActorId = null): Int =
        store.audit(Forest).count(e =>
          e.outcomeKind == kind
            && conv.forall(c => e.conversationId == c)
            && (actor == null || e.actor == actor))

      def journalCountFor(conv: ConversationId): Int =
        store.journal(Forest).count(_.conversationId == conv)

      // ------------------------------------------------------------ 1. reservation (ana, cmd-a)
      val outA = plant(Ana, "m9-audit-a", UA)
      requireOk(outA.view.isDefined && !outA.replayed, "reserve")
      val viewA = outA.view.get
      requireOk(viewA.phase == CreationPhase.Pending, "reserve")
      requireOk(viewA.uuid == UA && viewA.conversationId == ConvUA, "reserve")
      requireOk(auditCount("planted", None, Ana) == 1, "reserve")
      requireOk(journalCountFor(ConvUA) == 0, "reserve")
      // The reservation is author-only: nobody else can even look it up.
      requireOk(store.status(Ana, Forest, CommandId("m9-audit-a")).isDefined, "status")
      requireOk(store.status(Ben, Forest, CommandId("m9-audit-a")).isEmpty, "status")
      requireOk(store.status(Rae, Forest, CommandId("m9-audit-a")).isEmpty, "status")
      requireOk(store.status(Maple, Forest, CommandId("m9-audit-a")).isEmpty, "status")
      reservations += 1

      // ------------------------------------------------------------ 2. private refusal receipts
      // maple (no membership), rae (Read-only, NO Plant), unregistered workspace, unregistered
      // profile: EVERY unauthorized plant reserves a PRIVATE refusal receipt bound to the
      // command key — no uuid, no phase, no job, no disclosure.
      val mapleOut = plant(Maple, "m9-audit-maple", UB)
      requireOk(mapleOut.view.isEmpty && !mapleOut.replayed, "refuse")
      val raeOut = plant(Rae, "m9-audit-rae", UB)
      requireOk(raeOut.view.isEmpty && !raeOut.replayed, "refuse")
      val wsOut = plant(Ana, "m9-audit-ws", UB, workspace = WorkspaceId("m9-audit-unregistered-ws"))
      requireOk(wsOut.view.isEmpty && !wsOut.replayed, "refuse")
      val profileOut = plant(Ana, "m9-audit-profile", UB, profile = "m9-audit-unregistered-profile")
      requireOk(profileOut.view.isEmpty && !profileOut.replayed, "refuse")
      requireOk(auditCount("refused", None, Maple) == 1, "refuse")
      requireOk(auditCount("refused", None, Rae) == 1, "refuse")
      refusals += 4
      // A refused command REPLAYED with identical input stays refused forever (no silent
      // plant after any hypothetical grant): the replay is the SAME closed Unavailable.
      val mapleReplay = plant(Maple, "m9-audit-maple", UB)
      requireOk(mapleReplay.view.isEmpty && mapleReplay.replayed, "replay")
      replays += 1

      // ------------------------------------------------------------ 3. dispatch + settle exactly once
      val jobsA = store.takeWork(Forest, 1, T1)
      requireOk(jobsA.length == 1 && jobsA.head.uuid == UA && jobsA.head.attempt == 1L, "dispatch")
      requireOk(store.settle(Forest, UA, 1L, SettleOutcome.Confirmed, T2)
        == SettleReply.Settled(CreationPhase.Confirmed), "confirm")
      confirmations += 1
      // The CAS guard: a REPLAYED settle (same attempt token) is Stale — never a second effect.
      requireOk(store.settle(Forest, UA, 1L, SettleOutcome.Confirmed, T2) == SettleReply.Stale,
        "stale-settle")
      staleSettles += 1
      // Born owned by the CREATOR at rev 1 (decision-2): NO synthetic claim, NO transient
      // unowned visibility; one `create` journal row; one `confirmed` audit; NO claim receipt.
      requireOk(store.lookup(Ana, ConvUA).map(_.ownership) == Some(Ownership.Owned(Ana)), "confirm")
      requireOk(store.lookup(Ana, ConvUA).map(_.claimRev) == Some(1L), "confirm")
      requireOk(journalCountFor(ConvUA) == 1
        && store.journal(Forest).find(_.conversationId == ConvUA).exists(_.op == "create"), "confirm")
      requireOk(auditCount("confirmed", Some(ConvUA), Ana) == 1, "confirm")
      requireOk(auditCount("claimed", Some(ConvUA), Ana) == 0, "confirm")
      // Teammate read: ben (worker) and rae (reader) BOTH see the row; maple sees NOTHING.
      requireOk(store.lookup(Ben, ConvUA).isDefined, "claim")
      requireOk(store.lookup(Rae, ConvUA).isDefined, "claim")
      requireOk(store.lookup(Maple, ConvUA).isEmpty, "claim")
      requireOk(store.history(Ben, ConvUA, 10).isDefined, "claim")
      requireOk(store.history(Rae, ConvUA, 10).isDefined, "claim")
      requireOk(store.history(Maple, ConvUA, 10).isEmpty, "claim")

      // ------------------------------------------------------------ 4. second creation (ben, cmd-b)
      val outB = plant(Ben, "m9-audit-b", UB)
      requireOk(outB.view.isDefined && outB.view.get.phase == CreationPhase.Pending, "reserve")
      val jobsB = store.takeWork(Forest, 1, T1)
      requireOk(jobsB.length == 1 && jobsB.head.uuid == UB && jobsB.head.attempt == 1L, "dispatch")
      requireOk(store.settle(Forest, UB, 1L, SettleOutcome.Confirmed, T2)
        == SettleReply.Settled(CreationPhase.Confirmed), "confirm")
      confirmations += 1
      requireOk(store.lookup(Ben, ConvUB).map(_.ownership) == Some(Ownership.Owned(Ben)), "confirm")
      requireOk(store.lookup(Ben, ConvUB).map(_.claimRev) == Some(1L), "confirm")
      reservations += 1

      // ------------------------------------------------------------ 5. command-key denials
      // (a) CROSS-FAMILY reuse: an M1 claim under the CREATION's command id is CommandIdReuse
      //     (command ids are globally unique per actor+forest across families). If the store
      //     did NOT throw, the requireOk below fails closed (nothing partial ever passes).
      try claim(Ana, "m9-audit-a", ConvUA, 1L)
      catch case _: CommandIdReuse => denials += 1
      // (b) CHANGED INPUT under the same command id: CommandIdReuse (idempotency violation).
      try plant(Ana, "m9-audit-a", UA, profile = "scout")
      catch case _: CommandIdReuse => denials += 1
      requireOk(denials == 2, "cross-family")

      // ------------------------------------------------------------ 6. idempotent replay (cmd-a)
      val replayA = plant(Ana, "m9-audit-a", UA)
      requireOk(replayA.view.isDefined && replayA.replayed
        && replayA.view.get.uuid == UA && replayA.view.get.phase == CreationPhase.Confirmed,
        "replay")
      // The replay NEVER re-audits: ana's `planted` audit count is STILL exactly 1 (the
      // original reservation) — no duplicate reservation fact.
      requireOk(auditCount("planted", None, Ana) == 1, "replay")
      replays += 1

      // ------------------------------------------------------------ 7. release/reclaim chain (conv A)
      // (1) a teammate CANNOT steal an owned creation: AlreadyClaimed with the fresh owner+rev
      //     (audited 0-change, NEVER journaled).
      val steal1 = claim(Ben, "m9-audit-steal-1", ConvUA, 1L)
      requireOk(steal1.reply == Reply.AlreadyClaimed(Ana, 1L), "claim")
      requireOk(store.lookup(Ana, ConvUA).map(_.ownership) == Some(Ownership.Owned(Ana)), "claim")
      requireOk(auditCount("alreadyClaimed", Some(ConvUA), Ben) == 1, "claim")
      requireOk(journalCountFor(ConvUA) == 1, "claim") // the refusal is NEVER a public mutation
      denials += 1
      // (2) the OWNER releases explicitly: rev 1 -> 2, Unowned (the ONLY release path).
      val rel1 = release(Ana, "m9-audit-release-1", ConvUA, 1L)
      requireOk(rel1.reply == Reply.Released(2L), "release")
      requireOk(store.lookup(Ana, ConvUA).map(_.ownership) == Some(Ownership.Unowned), "release")
      requireOk(store.lookup(Ana, ConvUA).map(_.claimRev) == Some(2L), "release")
      releases += 1
      // (3) a non-owner CANNOT release an UNOWNED row: NotOwner.
      val notOwner = release(Ben, "m9-audit-release-2", ConvUA, 2L)
      requireOk(notOwner.reply == Reply.NotOwner(2L), "release")
      denials += 1
      // (4) the original owner RE-CLAIMS the released row at the FRESH revision: rev 2 -> 3.
      val reclaim1 = claim(Ana, "m9-audit-reclaim-1", ConvUA, 2L)
      requireOk(reclaim1.reply == Reply.Claimed(3L), "reclaim")
      requireOk(store.lookup(Ana, ConvUA).map(_.ownership) == Some(Ownership.Owned(Ana)), "reclaim")
      claims += 1
      // (5) the teammate STILL cannot steal the re-claimed row: AlreadyClaimed(ana, 3).
      val steal2 = claim(Ben, "m9-audit-steal-2", ConvUA, 3L)
      requireOk(steal2.reply == Reply.AlreadyClaimed(Ana, 3L), "claim")
      denials += 1
      // (6) the owner releases again (rev 3 -> 4); NOW the teammate claims the fresh row (4 -> 5).
      val rel2 = release(Ana, "m9-audit-release-3", ConvUA, 3L)
      requireOk(rel2.reply == Reply.Released(4L), "release")
      releases += 1
      val reclaim2 = claim(Ben, "m9-audit-reclaim-2", ConvUA, 4L)
      requireOk(reclaim2.reply == Reply.Claimed(5L), "reclaim")
      requireOk(store.lookup(Ben, ConvUA).map(_.ownership) == Some(Ownership.Owned(Ben)), "reclaim")
      requireOk(store.lookup(Ben, ConvUA).map(_.claimRev) == Some(5L), "reclaim")
      claims += 1
      // (7) STALE REVISION: the original owner claims at a stale rev => Conflict with the
      //     FRESH owner+rev; ZERO mutation (rev unmoved, owner unmoved).
      val stale = claim(Ana, "m9-audit-stale", ConvUA, 4L)
      requireOk(stale.reply == Reply.Conflict(Ownership.Owned(Ben), 5L), "stale-rev")
      requireOk(store.lookup(Ana, ConvUA).map(_.claimRev) == Some(5L), "stale-rev")
      denials += 1

      // ------------------------------------------------------------ 8. replay WITHOUT resurrection
      // The plant command REPLAYED after the release/reclaim chain: the recorded reservation
      // replays (same canonical id) but ownership NEVER resurrects — the fact moved ONLY
      // through real decisions.
      val replayAfterRelease = plant(Ana, "m9-audit-a", UA)
      requireOk(replayAfterRelease.view.isDefined && replayAfterRelease.replayed, "replay")
      requireOk(store.lookup(Ben, ConvUA).map(_.ownership) == Some(Ownership.Owned(Ben)), "replay")
      requireOk(store.lookup(Ben, ConvUA).map(_.claimRev) == Some(5L), "replay")
      replays += 1

      // ------------------------------------------------------------ 9. observation-first ingest (conv C)
      val outC = plant(Ana, "m9-audit-c", UC)
      requireOk(outC.view.isDefined && outC.view.get.phase == CreationPhase.Pending, "reserve")
      reservations += 1
      val headBefore = store.head(Forest)
      // The observer batch (canvas root + session child) ARRIVES FIRST — while the creation
      // is still Pending: staged in the ingest tables, NOT public.
      val batch = List(
        canvasRootEvent(UC, "m9-audit-obs-root", 1700000001.0),
        sessionEvent(UC, "m9-audit-obs-session", "m9-audit-obs-child", 1700000002.0),
      )
      requireOk(store.accept(Forest, batch).isRight, "observation")
      requireOk(store.ingestEvent(Forest, EventId("m9-audit-obs-root")).isDefined, "observation")
      requireOk(store.ingestNode(Forest, NodeId("session:m9-audit-obs-session")).isDefined,
        "observation")
      // NOT public yet: no lookup for anybody, NO journal row for the creation; the batch
      // advanced the head ONCE (the ingest journal row carries the EMPTY hint).
      requireOk(store.lookup(Ana, ConvUC).isEmpty, "observation")
      requireOk(store.lookup(Ben, ConvUC).isEmpty, "observation")
      requireOk(journalCountFor(ConvUC) == 0, "observation")
      requireOk(store.head(Forest) == headBefore + 1, "observation")
      requireOk(store.journal(Forest).count(e =>
        e.op == "ingest" && e.conversationId == ConversationId("")) == 1, "observation")
      observations += 1
      // Confirmation lands: the staged data projects INTO the confirmation transaction.
      val jobsC = store.takeWork(Forest, 1, T1)
      requireOk(jobsC.length == 1 && jobsC.head.uuid == UC && jobsC.head.attempt == 1L, "dispatch")
      requireOk(store.settle(Forest, UC, 1L, SettleOutcome.Confirmed, T2)
        == SettleReply.Settled(CreationPhase.Confirmed), "confirm")
      confirmations += 1
      requireOk(store.lookup(Ana, ConvUC).map(_.ownership) == Some(Ownership.Owned(Ana)), "confirm")
      requireOk(store.lookup(Ana, ConvUC).map(_.claimRev) == Some(1L), "confirm")
      // Projected EXACTLY once: the root resolves for an authorized teammate; the child
      // resolves UNDER the creation; the root history carries the backfilled observation.
      store.resolve(Ben, Forest, NodeId(s"canvas:$UC")) match
        case ResolveResult.Resolved(ConvUC, 1L, Ownership.Owned(Ana), _) => ()
        case _ => throw new AuditFailure("observation")
      store.resolve(Ben, Forest, NodeId("session:m9-audit-obs-session")) match
        case ResolveResult.Resolved(ConvUC, _, _, _) => ()
        case _ => throw new AuditFailure("observation")
      requireOk(store.readHistory(Ben, Forest, NodeId(s"canvas:$UC"), None, 50).events.nonEmpty,
        "observation")
      requireOk(journalCountFor(ConvUC) == 1, "observation") // ONE create row; the ingest
      // batch added NO second row for the creation.
      // EXACT-DUPLICATE RACE: the SAME batch delivered again — a deduped no-op: no new rows,
      // no journal/head movement, ownership untouched.
      val headAfterConfirm = store.head(Forest)
      val historyAfter = store.readHistory(Ben, Forest, NodeId(s"canvas:$UC"), None, 50).events.length
      requireOk(store.accept(Forest, batch).isRight, "dedupe")
      requireOk(store.head(Forest) == headAfterConfirm, "dedupe")
      requireOk(store.journal(Forest).count(e =>
        e.op == "ingest" && e.conversationId == ConversationId("")) == 1, "dedupe")
      requireOk(store.lookup(Ana, ConvUC).map(_.ownership) == Some(Ownership.Owned(Ana)), "dedupe")
      requireOk(store.readHistory(Ben, Forest, NodeId(s"canvas:$UC"), None, 50).events.length
        == historyAfter, "dedupe")
      dedupes += 1

      // ------------------------------------------------------------ 10. per-conversation independence
      // Conv A's whole release/reclaim chain NEVER touched conv B; conv C's observation/
      // confirmation NEVER touched conv A or B.
      requireOk(store.lookup(Ben, ConvUB).map(_.ownership) == Some(Ownership.Owned(Ben)),
        "independence")
      requireOk(store.lookup(Ben, ConvUB).map(_.claimRev) == Some(1L), "independence")
      requireOk(store.lookup(Ben, ConvUA).map(_.ownership) == Some(Ownership.Owned(Ben)),
        "independence")
      requireOk(store.lookup(Ben, ConvUA).map(_.claimRev) == Some(5L), "independence")
      independence += 1

      // ------------------------------------------------------------ 11. disconnect lifetime
      // Ownership is NOT time- or connection-bound: after a far-future instant the durable
      // facts stand EXACTLY as decided (no lease, no TTL, no expiry anywhere in the algebras;
      // the store takes NO clock in claim/release/lookup — the check is structural).
      requireOk(store.lookup(Ben, ConvUA).map(_.ownership) == Some(Ownership.Owned(Ben)),
        "disconnect")
      requireOk(store.lookup(Ben, ConvUA).map(_.claimRev) == Some(5L), "disconnect")
      requireOk(store.lookup(Ana, ConvUA).map(_.claimRev) == Some(5L), "disconnect")

      Counts(
        reservations = reservations,
        refusals = refusals,
        confirmations = confirmations,
        staleSettles = staleSettles,
        claims = claims,
        releases = releases,
        replays = replays,
        denials = denials,
        observations = observations,
        dedupes = dedupes,
        independence = independence,
      )
    finally store.close()

  // ------------------------------------------------------------------ synthetic observer fixtures

  /** A VALID synthetic observer event on one creation's canvas root (conversation-shape rule). */
  private def canvasRootEvent(uuid: String, eventId: String, t: Double): IngestEvent =
    IngestEvent(
      EventId(eventId),
      NodeId(s"canvas:$uuid"),
      t,
      EventKind.Create,
      EventData.Fields(FieldsData(conversation = Some(uuid)), HistoryLabels.empty),
    )

  /** A VALID synthetic run (session) node observation hanging off one canvas root. */
  private def sessionEvent(uuid: String, sessionId: String, eventId: String, t: Double): IngestEvent =
    IngestEvent(
      EventId(eventId),
      NodeId(s"session:$sessionId"),
      t,
      EventKind.Activity,
      EventData.Fields(
        FieldsData(
          parent = Some(NodeId(s"canvas:$uuid")),
          state = Some(RunState.Running),
          activity = Some(RunActivity.Thinking),
        ),
        HistoryLabels.empty,
      ),
    )