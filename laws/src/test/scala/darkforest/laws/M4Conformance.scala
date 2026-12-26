package darkforest.laws

import darkforest.core.*
import darkforest.core.ingest.*
import darkforest.core.management.*
import darkforest.screen.m4.M4Filters
import org.scalacheck.{Gen, Prop}
import org.typelevel.discipline.Laws

/**
 * M4 shared conformance laws (rewrite plan §3 Management + §6 "configured management and
 * explanation capabilities"; e2e `guarded`/`legacy` cases). A real `discipline` [[Laws RuleSet]]
 * of EIGHT named, generator-driven laws over the M4 ManagementStore + ExplanationStore + rich
 * read surface, parameterised by a store factory so [[M4ConformanceSpec]] exercises the very
 * same rule set against the memory reference AND the real PostgreSQL interpreter (both
 * implement `ForestReadStore with ManagementStore with ExplanationStore with IngestStore`).
 * Normative specs: `tools/engine/m4-management.md` (A1/A2), `tools/engine/m4-memory.md` (D),
 * `tools/engine/m4-pg.md` (C), `tools/engine/m4-history.md` (G), `tools/engine/m4-filters.md`
 * (I); test/overhead documentation: `tools/engine/m4-laws.md` (O).
 *
 * Determinism + bounds (controller limits): fixed clock arguments everywhere (the stores never
 * read a clock), deterministic canonical-lowercase-UUID fixtures derived from the example
 * number (no generator can produce an invalid shape — ZERO discards are possible), bounded
 * batches and bounded job counts per example, one fresh (or fully reset, on PostgreSQL) store
 * per example. Props are boolean-computed so violations surface as ordinary ScalaCheck
 * counterexamples under the configured fixed seed (20250104), and unexpected exceptions fail
 * the law (never masked). M1–M3 law counters are untouched: every printed line carries the
 * NEW `M4Conformance[...]` prefix and seed 20250104.
 */
object M4Conformance extends Laws:

  /** The store surface every M4 law exercises (implemented identically by BOTH interpreters).
   *  Same standing as M3-R3: the real stores do not extend (and must not be edited to extend,
   *  nor cast to) any laws-scope trait. */
  type M4Store = ForestReadStore with ManagementStore
    with darkforest.core.management.ExplanationStore with darkforest.core.ingest.IngestStore

  /**
   * The grant-revocation probe (dispatch-time guard recheck laws). `revokeGrant` is a
   * MemoryStore-only test seam; the PostgreSQL interpreter's revocation is the committed SQL
   * write the real server path performs (the PgManagementSpec revocation discipline). The ONE
   * probe therefore pattern-matches the CONCRETE registered interpreters (no store edits, no
   * casts); anything else fails explicitly as an unregistered interpreter — the M3
   * `sourceRevision` precedent.
   */
  private def revokeOn(s: M4Store, actor: ActorId, ws: WorkspaceId, permission: String): Unit =
    s match
      case m: darkforest.memory.MemoryStore =>
        val grant = if permission == "Manage" then StoreGrant.Manage else StoreGrant.Read
        assert(m.revokeGrant(actor, ws, grant), "revoke seam reported no membership change")
      case p: darkforest.postgres.PgStore =>
        darkforest.postgres.Seed.exec(p.url, p.user, p.password,
          "DELETE FROM membership_grants WHERE forest_id = ? AND actor_id = ? " +
            "AND workspace_id = ? AND permission = ?",
          ps =>
            ps.setString(1, forest.value)
            ps.setString(2, actor.value)
            ps.setString(3, ws.value)
            ps.setString(4, permission))
      case other =>
        throw new AssertionError(
          s"M4Conformance: unregistered interpreter for the revoke probe: ${other.getClass.getName}")

  private val forest = SyntheticSeed.forestId
  private val oak = SyntheticSeed.oak
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben
  private val rae = SyntheticSeed.rae
  private val stranger = ActorId("zed-law")
  private val target = SyntheticSeed.targetConv
  private val otherOak = SyntheticSeed.otherOakConv
  private val mapleConv = SyntheticSeed.mapleConv
  private val secret = SyntheticForest.secretConv
  private val nodeA = SyntheticForest.nodeA
  private val nodeB = SyntheticForest.nodeB
  private val nodeB1 = SyntheticForest.nodeB1
  private val nodeMaple = SyntheticForest.nodeMaple

  /** Producer clock base (Unix seconds), identical to the concrete interpreter specs. */
  private val T0 = 1700000000.0

  /** The trusted injected window "now" (Unix seconds) for ONE law sweep — a fixed test clock,
   *  never wall-clock and never client-supplied (m4-filters.md §1). */
  private val NOW = 1000.0

  /** Deterministic CANONICAL LOWERCASE UUID fixtures: exactly 8-4-4-4-12 lowercase hex (36
   *  chars) — the M3-J-R2 shape, reused so distinct (i, n, h) yield distinct VALID uuids. */
  private def lawUuid(i: Int, n: Int, h: Int): String =
    f"$h%08x-0000-4000-8000-$i%04x$n%08d"

  private val genN: Gen[Int] = Gen.choose(0, 9999)

  /**
   * M4-O3-R5: resolution of the ASSIGNED opaque event seq. The memory bridge assigns a
   * PER-NODE max+1 seq (deterministic for the law fixtures — the `fallback` literal below),
   * while the PG bridge assigns a GLOBAL `node_events.seq` BIGSERIAL (Seed.seed never restarts
   * the sequence), so the spec supplies a resolver that reads the assigned seq back through a
   * real query (the `PgExplanationSpec.eventSeqOf` discipline). The laws NEVER assume one.
   */
  type SeqResolver = (NodeId, String, Option[String]) => String

  private def exSeq(
      resolver: Option[SeqResolver],
      node: NodeId,
      kind: String,
      state: Option[String],
      fallback: String,
  ): String =
    resolver match
      case Some(f) => f(node, kind, state)
      case None    => fallback

  // ---- event/record builders (mirroring the concrete interpreter specs) ----------------

  private def ev(
      id: String,
      node: NodeId,
      t: Double,
      kind: EventKind,
      data: EventData,
  ): IngestEvent = IngestEvent(EventId(id), node, t, kind, data)

  /** True when `body` throws an exception of class `E` (expected refusals; anything else fails). */
  private def throws[E <: Throwable](body: => Unit)(using tag: scala.reflect.ClassTag[E]): Boolean =
    try
      body
      false
    catch
      case e: Throwable => tag.runtimeClass.isInstance(e)

  private def mreq(
      actor: ActorId,
      cmd: String,
      action: ManageAction,
      targets: List[ManageTarget],
  ): ManageRequest =
    ManageRequest(forest, actor, CommandId(cmd), action, targets)

  private def ereq(
      actor: ActorId,
      cmd: String,
      conv: ConversationId,
      node: NodeId,
      seq: String,
  ): ExplanationRequest =
    ExplanationRequest(forest, actor, CommandId(cmd), conv, node, EventId(seq))

  /** ana claims the free M1 target at revision 7 -> owner ana, revision 8. */
  private def claimTarget(s: M4Store, n: Int): Boolean =
    s.submit(Command(forest, ana, CommandId(s"law-claim-$n"), target, Intent.Claim(7L))).reply ==
      Reply.Claimed(8L)

  /**
   * The explanation fixture: a materialized legacy canvas in oak (unowned, visible) with one
   * session node carrying a TOOL ERROR, one session node carrying a HEALTHY outcome (no failure
   * signal), and a SECOND canvas + session node (the cross-conversation mismatch target: its
   * event exists and is visible but binds to the OTHER conversation). Mirrors
   * `MemoryExplanationSpec.fixtureStore`, generated-uuid variant. The event SEQs are never
   * assumed: the interpreters assign them differently (memory per-node max+1; PG a global
   * BIGSERIAL) — see [[SeqResolver]] / [[exSeq]].
   */
  private def explFixture(s: M4Store, n: Int): (ConversationId, ConversationId, NodeId, NodeId, NodeId) =
    val uuid = lawUuid(14, n, 7)
    val canvas = NodeId("canvas:" + uuid)
    val cid = Creation.canonicalId(uuid)
    val uuid2 = lawUuid(14, n, 8)
    val canvas2 = NodeId("canvas:" + uuid2)
    val cid2 = Creation.canonicalId(uuid2)
    val sFail = NodeId(s"session:law-fail-$n")
    val sOk = NodeId(s"session:law-ok-$n")
    val sOther = NodeId(s"session:law-other-$n")
    val batch = List(
      ev(s"e-create-$n", canvas, T0 + 1000, EventKind.Create,
        EventData.fields(FieldsData(
          conversation = Some(uuid),
          metadata = Map(MetadataField.Workspace -> "oak")))),
      ev(s"e-link-fail-$n", sFail, T0 + 1001, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvas), activity = Some(RunActivity.Tool)))),
      ev(s"e-link-ok-$n", sOk, T0 + 1002, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvas)))),
      ev(s"e-create2-$n", canvas2, T0 + 1003, EventKind.Create,
        EventData.fields(FieldsData(
          conversation = Some(uuid2),
          metadata = Map(MetadataField.Workspace -> "oak")))),
      ev(s"e-link-other-$n", sOther, T0 + 1004, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvas2)))),
      ev(s"e-toolerr-$n", sFail, T0 + 1005, EventKind.ToolError, EventData.fields(FieldsData())),
      ev(s"e-healthy-$n", sOk, T0 + 1008, EventKind.Outcome,
        EventData.fields(FieldsData(state = Some(RunState.Finished)))),
    )
    assert(s.accept(forest, batch).isRight, "law explanation fixture batch must be accepted")
    (cid, cid2, sFail, sOk, sOther)

  /** A within-bounds report for settle paths (bounds: summary 1024 / 32x512 / 8x2048 / 4096). */
  private def okReport(): ExplanationReport =
    ExplanationReport(
      "The run failed on a tool error.",
      List("A bounded warning."),
      List(ExplanationEvidence(EventId("2"), "tool error at step two")))

  // ---- bounded per-example diagnostics (BOUNDED; synthetic law names + timing ONLY — never
  // credentials, env, or store bodies). Mirrors the M3-J-R5 pattern with the NEW M4 prefix.
  private val runT0Nanos: Long = System.nanoTime()
  private def diagProgress(label: String, law: String, n: Int): Unit =
    val ms = (System.nanoTime() - runT0Nanos) / 1000000L
    println(s"M4Conformance[$label] law=$law example=$n elapsedMs=$ms")

  /** Accumulates named boolean checks; prints ONLY the failed names (bounded, on failure). */
  private final class Checks(label: String, law: String, n: Int):
    private var ok = true
    def chk(name: String, cond: Boolean): Unit =
      if !cond then
        ok = false
        println(s"M4Conformance[$label] law=$law example=$n failed-check=$name")
    def result: Boolean = ok

  // ---- named laws ---------------------------------------------------------------------

  /** Stable rule-set name; discipline qualifies each law as `<name>.<law>` on the fresh results. */
  val RuleSetName: String = "m4-management-explain-view-invariants"

  def ruleSet(makeStore: () => M4Store, label: String,
      seqResolver: Option[SeqResolver] = None): RuleSet =
    new SimpleRuleSet(
      RuleSetName,
      "propManageGrantScope" -> propManageGrantScope(makeStore, label),
      "propManageOwnershipPins" -> propManageOwnershipPins(makeStore, label),
      "propManageIdempotencyReplays" -> propManageIdempotencyReplays(makeStore, label),
      "propManageDispatchCas" -> propManageDispatchCas(makeStore, label),
      "propManageTransferBlocking" -> propManageTransferBlocking(makeStore, label),
      "propExplanationGuardFold" -> propExplanationGuardFold(makeStore, label, seqResolver),
      "propExplanationDispatchBounds" -> propExplanationDispatchBounds(makeStore, label, seqResolver),
      "propViewFilterRichHistory" -> propViewFilterRichHistory(makeStore, label),
    )

  // ---- law 1: grants, hidden rows and unrelated scope ----------------------------------

  /**
   * The grant is the ACTUAL Read+Manage membership on the same (actor, workspace): a reader
   * (Read only) and a stranger (no membership) both answer `Unavailable` with NO jobState,
   * hidden targets and unrelated-workspace targets refuse the same private way, NOTHING is
   * queued or audited as accepted, no receipt is disclosed for a refusal, and unrelated rows,
   * ownership, revision, head and journal are untouched.
   */
  private def propManageGrantScope(makeStore: () => M4Store, label: String): Prop =
    Prop.forAllNoShrink(genN) { n =>
      diagProgress(label, "propManageGrantScope", n)
      val s = makeStore()
      try
        val c = new Checks(label, "propManageGrantScope", n)
        c.chk("claim", claimTarget(s, n))
        c.chk("claim-journal", s.journal(forest).map(_.op) == List("claim"))
        c.chk("claim-head", s.head(forest) == 1L)
        for (actor, tag) <- List((rae, "reader"), (stranger, "stranger")) do
          val r = s.submitManage(
            mreq(actor, s"law1-$tag-$n", ManageAction.Archive, List(ManageTarget(target, 8L))),
            1000L)
          c.chk(s"$tag-unavailable",
            r.results.map(_.outcome) == List[ManageOutcome](ManageOutcome.Unavailable))
          c.chk(s"$tag-no-jobstate", r.results.map(_.jobState) == List(Option.empty[ManageJobState]))
        val hiddenReq = s.submitManage(
          mreq(ana, s"law1-hidden-$n", ManageAction.Archive, List(ManageTarget(secret, 0L))), 2000L)
        c.chk("hidden-unavailable",
          hiddenReq.results.map(_.outcome) == List[ManageOutcome](ManageOutcome.Unavailable))
        val mapleReq = s.submitManage(
          mreq(ana, s"law1-maple-$n", ManageAction.Archive, List(ManageTarget(mapleConv, 0L))), 3000L)
        c.chk("maple-unavailable",
          mapleReq.results.map(_.outcome) == List[ManageOutcome](ManageOutcome.Unavailable))
        c.chk("no-jobs", s.takeManageWork(forest, 10, 4000L) == List())
        c.chk("no-accepted-audit", !s.audit(forest).map(_.outcomeKind).contains("accepted"))
        // A refusal never discloses an owner, a revision-bearing outcome or a job state
        // (whether or not the refusal itself is reserved under the command key).
        val refusalReceipt = s.manageReceipt(rae, forest, CommandId(s"law1-reader-$n"))
        c.chk("no-refusal-disclosure",
          refusalReceipt.forall(r =>
            r.results.forall(x =>
              x.outcome == (ManageOutcome.Unavailable: ManageOutcome) && x.jobState.isEmpty)))
        // Unrelated rows and grants untouched: ownership, revision, head, journal stable.
        c.chk("ownership-kept",
          s.lookup(ana, target).map(_.ownership) == Some(Ownership.Owned(ana): Ownership))
        c.chk("rev-kept", s.lookup(ana, target).map(_.claimRev) == Some(8L))
        c.chk("journal-stable", s.journal(forest).map(_.op) == List("claim"))
        c.chk("head-stable", s.head(forest) == 1L)
        c.chk("myclaims-ana", s.myClaims(ana, forest, None, 10).map(_.conversationId) == List(target))
        c.chk("myclaims-rae", s.myClaims(rae, forest, None, 10) == List())
        c.result
      finally s.close()
    }

  // ---- law 2: ownership and the pinned revision ----------------------------------------

  /**
   * A stale pin by the owner is `Conflict(freshRev)` (explicit re-pin, never a silent refresh,
   * never auto-retried); a non-owner with a valid pin is `NotOwner(rev)` with NO owner identity
   * disclosed; the corrected attempt is a NEW explicit command that accepts. Management never
   * touches ownership/revision/projection; the receipt re-reads the recorded outcome with the
   * current job state.
   */
  private def propManageOwnershipPins(makeStore: () => M4Store, label: String): Prop =
    Prop.forAllNoShrink(genN) { n =>
      diagProgress(label, "propManageOwnershipPins", n)
      val s = makeStore()
      try
        val c = new Checks(label, "propManageOwnershipPins", n)
        c.chk("claim", claimTarget(s, n))
        val stale = s.submitManage(
          mreq(ana, s"law2-stale-$n", ManageAction.Archive, List(ManageTarget(target, 7L))), 1000L)
        c.chk("stale-conflict",
          stale.results.map(_.outcome) == List[ManageOutcome](ManageOutcome.Conflict(8L)))
        c.chk("stale-no-job", stale.results.map(_.jobState) == List(Option.empty[ManageJobState]))
        val foreign = s.submitManage(
          mreq(ben, s"law2-foreign-$n", ManageAction.Archive, List(ManageTarget(target, 8L))), 2000L)
        c.chk("foreign-notowner",
          foreign.results.map(_.outcome) == List[ManageOutcome](ManageOutcome.NotOwner(8L)))
        val fresh = s.submitManage(
          mreq(ana, s"law2-fresh-$n", ManageAction.Archive, List(ManageTarget(target, 8L))), 3000L)
        c.chk("fresh-accepted",
          fresh.results.map(_.outcome) == List[ManageOutcome](ManageOutcome.Accepted(8L)))
        c.chk("fresh-queued",
          fresh.results.map(_.jobState) == List(Option(ManageJobState.Queued)))
        // Management NEVER changes ownership and NEVER advances claim_rev.
        c.chk("ownership-untouched",
          s.lookup(ana, target).map(_.ownership) == Some(Ownership.Owned(ana): Ownership))
        c.chk("rev-untouched", s.lookup(ana, target).map(_.claimRev) == Some(8L))
        c.chk("journal-stable", s.journal(forest).map(_.op) == List("claim"))
        c.chk("head-stable", s.head(forest) == 1L)
        // Receipt re-read: recorded outcomes + the CURRENT job state (no journal yet).
        val receipt = s.manageReceipt(ana, forest, CommandId(s"law2-fresh-$n"))
        c.chk("receipt-outcomes",
          receipt.map(_.results.map(_.outcome)) ==
            Some(List[ManageOutcome](ManageOutcome.Accepted(8L))))
        c.chk("receipt-jobstate",
          receipt.map(_.results.map(_.jobState)) == Some(List(Option(ManageJobState.Queued))))
        c.result
      finally s.close()
    }

  // ---- law 3: idempotency, replays, mixed targets, myClaims ----------------------------

  /**
   * Identical input replays the RECORDED reply (`replayed = true`); a REORDERED batch under the
   * one command id is a reuse violation (order-sensitive); a mixed batch decides EVERY unique
   * target in request order; an archive of an already-archived row is an idempotent `Noop` with
   * NO job; batch shape violations refuse BEFORE any reservation; and `myClaims` is minimal,
   * keyset-paginated by conversation id ascending, never disclosing hidden or deleted rows.
   */
  private def propManageIdempotencyReplays(makeStore: () => M4Store, label: String): Prop =
    // M4-O3-R3: multi-line for-comprehension tuple generation (the M3 precedent) — the
    // generated domain and zero-discard construction are UNCHANGED.
    Prop.forAllNoShrink(
      for
        n <- genN
        v <- Gen.choose(0, 2)
      yield (n, v)
    ) { case (n, variant) =>
      diagProgress(label, "propManageIdempotencyReplays", n)
      val s = makeStore()
      try
        val c = new Checks(label, "propManageIdempotencyReplays", n)
        c.chk("claim-target", claimTarget(s, n))
        // M4-O3-R5: the second claimable conversation is a LEGACY-MATERIALIZED canvas (ingest
        // Create): a Growing seed conversation is NOT claimable (M1 eligibility is Failed-only —
        // `Policy.eligibility`), while a materialized canvas IS eligible at rev 0 on BOTH
        // interpreters (the MemoryManageSpec / PgManagementSpec "legacy-materialized eligible"
        // precedent).
        val canvasUuid = lawUuid(3, n, 11)
        val canvasCid = Creation.canonicalId(canvasUuid)
        assert(
          s.accept(forest, List(
            ev(s"e-law3-create-$n", NodeId("canvas:" + canvasUuid), T0 + 1000, EventKind.Create,
              EventData.fields(FieldsData(
                conversation = Some(canvasUuid),
                metadata = Map(MetadataField.Workspace -> "oak")))))).isRight,
          "law3 materialize batch must be accepted")
        c.chk("claim-other",
          s.submit(
            Command(forest, ana, CommandId(s"law3-claim2-$n"), canvasCid, Intent.Claim(0L))).reply ==
            Reply.Claimed(1L))
        // Minimal keyset pagination over ana's OWN active claims (conversation id ASC:
        // "canvas:..." sorts before "conv-..."). NOTE (M4-O3-R6): the cursor check below
        // FAILS on PG because of a PRODUCT bug in PgStore.myClaims (the bound-parameter order
        // swaps the cursor and the membership-actor placeholders whenever a cursor is defined,
        // so every cursor query answers empty). The law pins the INTENDED keyset semantics
        // (MemoryManageSpec "strictly AFTER the cursor id"); the product bug is reported, never
        // masked by weakening this check.
        c.chk("myclaims-order",
          s.myClaims(ana, forest, None, 10).map(_.conversationId) == List(canvasCid, target))
        c.chk("myclaims-cursor",
          s.myClaims(ana, forest, Some(canvasCid), 10).map(_.conversationId) == List(target))
        c.chk("myclaims-past", s.myClaims(ana, forest, Some(target), 10) == List())
        c.chk("myclaims-limit-low", throws[ReadRequestError](s.myClaims(ana, forest, None, 0)))
        c.chk("myclaims-limit-high", throws[ReadRequestError](s.myClaims(ana, forest, None, 101)))
        // Post-fixture projection baseline: the fixture writes (materialize + claims) are
        // absorbed; the variants below pin the EXACT DELTA of the management effects.
        val journalBase = s.journal(forest).length
        val headBase = s.head(forest)
        variant match
          case 0 => // mixed batch + exact replay + reorder reuse + bounded ordered dispatch
            val targets = List(ManageTarget(target, 8L), ManageTarget(canvasCid, 1L))
            val cmd = s"law3-mix-$n"
            val first = s.submitManage(mreq(ana, cmd, ManageAction.Archive, targets), 1000L)
            c.chk("mixed-outcomes",
              first.results.map(_.outcome) ==
                List[ManageOutcome](ManageOutcome.Accepted(8L), ManageOutcome.Accepted(1L)))
            c.chk("mixed-jobstates",
              first.results.map(_.jobState) ==
                List(Option(ManageJobState.Queued), Option(ManageJobState.Queued)))
            val replay = s.submitManage(mreq(ana, cmd, ManageAction.Archive, targets), 2000L)
            c.chk("replay-flag", replay.replayed)
            c.chk("replay-outcomes", replay.results.map(_.outcome) == first.results.map(_.outcome))
            c.chk("reorder-reuse",
              throws[CommandIdReuse](
                s.submitManage(mreq(ana, cmd, ManageAction.Archive, targets.reverse), 3000L)))
            // ONE job per Accepted target (the job key carries the conversation id), ordered by
            // queuedAt then conversationId: BOTH jobs carry the one command id, and "canvas:..."
            // sorts before "conv-...".
            val jobs = s.takeManageWork(forest, 10, 4000L)
            c.chk("dispatch-once",
              jobs.map(_.commandId) == List(CommandId(cmd), CommandId(cmd)))
            c.chk("dispatch-order", jobs.map(_.conversationId) == List(canvasCid, target))
            c.chk("dispatched",
              jobs.map(_.state) ==
                List(ManageJobState.Dispatched, ManageJobState.Dispatched))
          case 1 => // idempotent repeat: Noop with NO job and NO effect
            val m1 = s"law3-a-$n"
            s.submitManage(mreq(ana, m1, ManageAction.Archive, List(ManageTarget(target, 8L))), 1000L)
            s.takeManageWork(forest, 10, 2000L)
            c.chk("settle-applied",
              s.settleManage(forest, ana, CommandId(m1), target, 1L,
                ManageSettleOutcome.Applied, 3000L) ==
                ManageSettleReply.Applied(ManageAction.Archive))
            val again = s.submitManage(
              mreq(ana, s"law3-a2-$n", ManageAction.Archive, List(ManageTarget(target, 8L))), 4000L)
            c.chk("noop", again.results.map(_.outcome) == List[ManageOutcome](ManageOutcome.Noop(8L)))
            c.chk("noop-no-job", again.results.map(_.jobState) == List(Option.empty[ManageJobState]))
            c.chk("noop-nothing-queued", s.takeManageWork(forest, 10, 5000L) == List())
            c.chk("archived-shown",
              s.myClaims(ana, forest, None, 10).map(_.state) ==
                List(MyClaimState.Active, MyClaimState.Archived))
            c.chk("journal-exact",
              s.journal(forest).drop(journalBase).map(_.op) == List("archive"))
            c.chk("head-exact", s.head(forest) == headBase + 1L)
          case _ => // batch shape violations refuse BEFORE any reservation
            val shapeCmd = s"law3-shape-$n"
            c.chk("empty-refused",
              throws[ManageRequestError](
                s.submitManage(mreq(ana, shapeCmd, ManageAction.Archive, Nil), 1000L)))
            c.chk("duplicate-refused",
              throws[ManageRequestError](s.submitManage(
                mreq(ana, shapeCmd, ManageAction.Archive,
                  List(ManageTarget(target, 8L), ManageTarget(target, 8L))), 2000L)))
            c.chk("negative-refused",
              throws[ManageRequestError](s.submitManage(
                mreq(ana, shapeCmd, ManageAction.Archive, List(ManageTarget(target, -1L))), 3000L)))
            c.chk("nothing-reserved", s.manageReceipt(ana, forest, CommandId(shapeCmd)) == None)
            c.chk("nothing-queued", s.takeManageWork(forest, 10, 4000L) == List())
            c.chk("no-accepted-audit", !s.audit(forest).map(_.outcomeKind).contains("accepted"))
        c.result
      finally s.close()
    }

  // ---- law 4: the worker CAS protocol and terminal deletes ------------------------------

  /**
   * Bounded ordered dispatch with attempt-1 CAS tokens; wrong attempt / unknown key answer
   * `Stale` / `Unknown` with NO state change; `Applied` commits the effect + audit + journal +
   * head EXACTLY once (duplicate settle `Stale`); archive hides history while preserving
   * owner/rev; delete of the archived row is a real transition to the TERMINAL tombstone (never
   * disclosed through myClaims; archive of a tombstone refuses); `Rejected` cancels with NO
   * effect and NO journal and the corrected attempt is a NEW explicit command.
   */
  private def propManageDispatchCas(makeStore: () => M4Store, label: String): Prop =
    Prop.forAllNoShrink(genN) { n =>
      diagProgress(label, "propManageDispatchCas", n)
      val s = makeStore()
      try
        val c = new Checks(label, "propManageDispatchCas", n)
        c.chk("claim", claimTarget(s, n))
        // M4-O3-R5: the reject-flow target is a LEGACY-MATERIALIZED canvas claimed by ben at
        // rev 0 (a Growing seed conversation is not claimable — M1 eligibility is Failed-only;
        // materialized canvases are eligible on BOTH interpreters).
        val canvasUuid = lawUuid(4, n, 13)
        val canvasCid = Creation.canonicalId(canvasUuid)
        assert(
          s.accept(forest, List(
            ev(s"e-law4-create-$n", NodeId("canvas:" + canvasUuid), T0 + 1000, EventKind.Create,
              EventData.fields(FieldsData(
                conversation = Some(canvasUuid),
                metadata = Map(MetadataField.Workspace -> "oak")))))).isRight,
          "law4 materialize batch must be accepted")
        c.chk("claim-other-ben",
          s.submit(
            Command(forest, ben, CommandId(s"law4-claim2-$n"), canvasCid, Intent.Claim(0L))).reply ==
            Reply.Claimed(1L))
        // Post-fixture projection baseline (materialize + claims absorbed): every effect
        // assertion below pins the EXACT DELTA.
        val journalBase = s.journal(forest).length
        val headBase = s.head(forest)
        val cmd = s"law4-d-$n"
        val first = s.submitManage(
          mreq(ana, cmd, ManageAction.Archive, List(ManageTarget(target, 8L))), 1000L)
        c.chk("accepted", first.results.map(_.outcome) == List[ManageOutcome](ManageOutcome.Accepted(8L)))
        val jobs = s.takeManageWork(forest, 10, 2000L)
        c.chk("dispatched",
          jobs.map(_.state) == List(ManageJobState.Dispatched) &&
            jobs.map(_.attempt) == List(1L) &&
            jobs.map(_.action) == List(ManageAction.Archive) &&
            jobs.map(_.commandId) == List(CommandId(cmd)) &&
            jobs.map(_.observedRev) == List(8L))
        // CAS discipline: wrong attempt and unknown key change NOTHING.
        c.chk("wrong-attempt",
          s.settleManage(forest, ana, CommandId(cmd), target, 2L,
            ManageSettleOutcome.Applied, 3000L) == ManageSettleReply.Stale)
        c.chk("unknown-key",
          s.settleManage(forest, ana, CommandId("law4-nope"), target, 1L,
            ManageSettleOutcome.Applied, 4000L) == ManageSettleReply.Unknown)
        c.chk("no-effect-yet", s.lookup(ana, target).map(_.archived) == Some(false))
        // Applied commits EXACTLY once: effect + audit + journal + head together.
        c.chk("settle-applied",
          s.settleManage(forest, ana, CommandId(cmd), target, 1L,
            ManageSettleOutcome.Applied, 5000L) ==
            ManageSettleReply.Applied(ManageAction.Archive))
        c.chk("duplicate-stale",
          s.settleManage(forest, ana, CommandId(cmd), target, 1L,
            ManageSettleOutcome.Applied, 6000L) == ManageSettleReply.Stale)
        c.chk("history-hidden", s.history(ana, target, 10) == None)
        c.chk("journal-exact",
          s.journal(forest).drop(journalBase).map(_.op) == List("archive"))
        val archiveRow = s.journal(forest).last
        c.chk("rev-preserved",
          archiveRow.revBefore == 8L && archiveRow.revAfter == 8L &&
            archiveRow.ownerAfter == Some(ana))
        c.chk("head-exact", s.head(forest) == headBase + 1L)
        c.chk("audit-exact",
          s.audit(forest).count(_.outcomeKind == "accepted") == 1 &&
            s.audit(forest).count(_.outcomeKind == "applied") == 1)
        // M4-S1/C3 receipt parity: while the row is ARCHIVED-HIDDEN (owner/rev preserved),
        // the owner's accepted receipt KEEPS disclosing the scoped record (owner +
        // Read+Manage) until the next transition — hidden reads stay hidden.
        val archReceipt = s.manageReceipt(ana, forest, CommandId(cmd))
        c.chk("archived-receipt-scoped",
          archReceipt.map(_.results.map(_.outcome)) ==
            Some(List[ManageOutcome](ManageOutcome.Accepted(8L))) &&
          archReceipt.map(_.results.map(_.jobState)) == Some(List(Option(ManageJobState.Applied))))
        // Delete of the ARCHIVED row: a real transition to the terminal tombstone.
        val dcmd = s"law4-del-$n"
        val del = s.submitManage(
          mreq(ana, dcmd, ManageAction.Delete, List(ManageTarget(target, 8L))), 7000L)
        c.chk("delete-accepted",
          del.results.map(_.outcome) == List[ManageOutcome](ManageOutcome.Accepted(8L)))
        c.chk("delete-dispatched", s.takeManageWork(forest, 10, 8000L).map(_.attempt) == List(1L))
        c.chk("delete-applied",
          s.settleManage(forest, ana, CommandId(dcmd), target, 1L,
            ManageSettleOutcome.Applied, 9000L) ==
            ManageSettleReply.Applied(ManageAction.Delete))
        c.chk("tombstone-journal",
          s.journal(forest).drop(journalBase).map(_.op) == List("archive", "delete"))
        c.chk("tombstone-head", s.head(forest) == headBase + 2L)
        c.chk("tombstone-hidden", s.lookup(ana, target) == None)
        c.chk("tombstone-no-myclaims", s.myClaims(ana, forest, None, 10) == List())
        // M4-C3 receipt parity: the applied delete discloses ONLY through the EXACT original
        // receipt (requester-only key); the superseded archive receipt stops disclosing.
        val delReceipt = s.manageReceipt(ana, forest, CommandId(dcmd))
        c.chk("delete-receipt-discloses",
          delReceipt.map(_.results.map(_.outcome)) ==
            Some(List[ManageOutcome](ManageOutcome.Accepted(8L))) &&
          delReceipt.map(_.results.map(_.jobState)) == Some(List(Option(ManageJobState.Applied))))
        c.chk("archive-receipt-superseded",
          s.manageReceipt(ana, forest, CommandId(cmd)) == None)
        // Read-only disclosure: an identical-input replay re-discloses the SAME scoped record
        // and increases NOTHING (journal/audit/head stable — C3 pins this exactly).
        val journalR = s.journal(forest)
        val auditR = s.audit(forest)
        val headR = s.head(forest)
        val replay = s.submitManage(
          mreq(ana, dcmd, ManageAction.Delete, List(ManageTarget(target, 8L))), 10500L)
        c.chk("delete-replay",
          replay.replayed &&
            replay.results.map(_.outcome) == List[ManageOutcome](ManageOutcome.Accepted(8L)) &&
            replay.results.map(_.jobState) == List(Option(ManageJobState.Applied)))
        c.chk("disclosure-read-only",
          s.journal(forest) == journalR && s.audit(forest) == auditR &&
            s.head(forest) == headR)
        // A foreign requester never sees the receipt (requester-only key space).
        c.chk("foreign-receipt-none",
          s.manageReceipt(ben, forest, CommandId(dcmd)) == None)
        // Archive of the tombstone refuses (hidden precedes the terminal check: no disclosure).
        val afterDelete = s.submitManage(
          mreq(ana, s"law4-arch-$n", ManageAction.Archive, List(ManageTarget(target, 8L))), 10000L)
        c.chk("tombstone-archive-refused",
          afterDelete.results.map(_.outcome) == List[ManageOutcome](ManageOutcome.Unavailable))
        // M4-C3: a FRESH Delete on the hidden Deleted target is Unavailable too (either
        // action; the tombstone is never disclosed as a manageable state).
        val freshDelete = s.submitManage(
          mreq(ana, s"law4-del2-$n", ManageAction.Delete, List(ManageTarget(target, 8L))), 10600L)
        c.chk("tombstone-fresh-delete-refused",
          freshDelete.results.map(_.outcome) == List[ManageOutcome](ManageOutcome.Unavailable))
        // Rejected settle: terminal cancel, NO effect, NO journal; corrected attempt is NEW.
        val rcmd = s"law4-rej-$n"
        s.submitManage(mreq(ben, rcmd, ManageAction.Archive, List(ManageTarget(canvasCid, 1L))), 11000L)
        c.chk("reject-dispatched", s.takeManageWork(forest, 10, 12000L).map(_.attempt) == List(1L))
        c.chk("reject-committed",
          s.settleManage(forest, ben, CommandId(rcmd), canvasCid, 1L,
            ManageSettleOutcome.Rejected("law adapter refused"), 13000L) ==
            ManageSettleReply.Applied(ManageAction.Archive))
        c.chk("reject-no-effect", s.lookup(ben, canvasCid).map(_.archived) == Some(false))
        c.chk("reject-no-journal",
          s.journal(forest).drop(journalBase).map(_.op) == List("archive", "delete"))
        c.chk("reject-audited", s.audit(forest).map(_.outcomeKind).last == "cancelled")
        val corrected = s.submitManage(
          mreq(ben, s"law4-rej2-$n", ManageAction.Archive, List(ManageTarget(canvasCid, 1L))), 14000L)
        c.chk("corrected-accepted",
          corrected.results.map(_.outcome) == List[ManageOutcome](ManageOutcome.Accepted(1L)))
        // Take-limit bounds are caller errors.
        c.chk("take-limit-low", throws[ReadRequestError](s.takeManageWork(forest, 0, 15000L)))
        c.chk("take-limit-high", throws[ReadRequestError](s.takeManageWork(forest, 129, 16000L)))
        c.result
      finally s.close()
    }

  // ---- law 5: transfer blocking, queued cancellation, archived owner release ------------

  /**
   * QUEUED work does not block the claim family; an explicit owner release while queued is
   * allowed and CANCELS the queued job at dispatch (never reaches the adapter). DISPATCHED and
   * UNCERTAIN work blocks the CLAIM family: claim AND release answer `Blocked` via
   * PendingProtectedAction (the fold precedes ownership for the claim family — `Decision.decide`
   * answers Blocked BEFORE any ownership check), while a NON-owner MANAGE submit still answers
   * `NotOwner` (ownership decided BEFORE the in-flight block, spec §2.2 #4). Read-only
   * `manageAbandoned` rediscovers with the already-assigned attempt token; the guarded re-settle
   * on the SAME attempt commits; and the archived row's owner keeps the explicit pinned Release
   * (the scoped M4-D2 exception).
   */
  private def propManageTransferBlocking(makeStore: () => M4Store, label: String): Prop =
    Prop.forAllNoShrink(genN) { n =>
      diagProgress(label, "propManageTransferBlocking", n)
      val s = makeStore()
      try
        val c = new Checks(label, "propManageTransferBlocking", n)
        c.chk("claim", claimTarget(s, n))
        val acmd = s"law5-a-$n"
        s.submitManage(mreq(ana, acmd, ManageAction.Archive, List(ManageTarget(target, 8L))), 1000L)
        // QUEUED does not block: a foreign claim reaches the ordinary claim decision.
        c.chk("queued-foreign-claim",
          s.submit(Command(forest, ben, CommandId(s"law5-f-$n"), target, Intent.Claim(8L))).reply ==
            Reply.AlreadyClaimed(ana, 8L))
        // The owner's explicit release while queued is allowed (plan §3 confirmed rule).
        c.chk("queued-owner-release",
          s.submit(Command(forest, ana, CommandId(s"law5-rel-$n"), target, Intent.Release(8L))).reply ==
            Reply.Released(9L))
        // At dispatch the ownership guard no longer holds: cancelled, never dispatched.
        c.chk("cancel-at-dispatch", s.takeManageWork(forest, 10, 2000L) == List())
        c.chk("cancel-audited", s.audit(forest).map(_.outcomeKind).last == "cancelled")
        c.chk("cancel-no-effect", s.journal(forest).map(_.op) == List("claim", "release"))
        // Dispatched work blocks transfers; ownership precedes the block for non-owners.
        c.chk("ben-claims",
          s.submit(Command(forest, ben, CommandId(s"law5-b-$n"), target, Intent.Claim(9L))).reply ==
            Reply.Claimed(10L))
        val bcmd = s"law5-b-arch-$n"
        s.submitManage(mreq(ben, bcmd, ManageAction.Archive, List(ManageTarget(target, 10L))), 3000L)
        c.chk("dispatched", s.takeManageWork(forest, 10, 4000L).map(_.attempt) == List(1L))
        c.chk("owner-blocked",
          s.submit(Command(forest, ben, CommandId(s"law5-rel2-$n"), target, Intent.Release(10L))).reply ==
            Reply.Blocked)
        // M4-O3-R5: the CLAIM family folds PendingProtectedAction BEFORE ownership
        // (Decision.decide): a non-owner RELEASE during flight is Blocked, not NotOwner.
        c.chk("foreign-release-during-flight-blocked",
          s.submit(Command(forest, ana, CommandId(s"law5-rel3-$n"), target, Intent.Release(10L))).reply ==
            Reply.Blocked)
        // MANAGEMENT decides ownership BEFORE the in-flight block (spec §2.2 #4; the
        // MemoryManageSpec "ownership precedes the in-flight block" precedent): the non-owner's
        // manage submit still answers NotOwner while the job flies.
        c.chk("manage-foreign-notowner-during-flight",
          s.submitManage(
            mreq(ana, s"law5-m-no-$n", ManageAction.Archive, List(ManageTarget(target, 10L))),
            4500L).results.map(_.outcome) ==
            List[ManageOutcome](ManageOutcome.NotOwner(10L)))
        // Uncertain keeps transfers blocked; read-only recovery + guarded re-settle commit.
        c.chk("uncertain-committed",
          s.settleManage(forest, ben, CommandId(bcmd), target, 1L,
            ManageSettleOutcome.Uncertain("law adapter timeout"), 5000L) ==
            ManageSettleReply.Applied(ManageAction.Archive))
        c.chk("still-blocked",
          s.submit(Command(forest, ben, CommandId(s"law5-rel4-$n"), target, Intent.Release(10L))).reply ==
            Reply.Blocked)
        c.chk("abandoned-token",
          s.manageAbandoned(forest, 4000L, 10).map(_.attempt) == List(1L))
        c.chk("abandoned-readonly",
          s.manageAbandoned(forest, 4000L, 10).map(_.attempt) == List(1L))
        c.chk("resettle-applied",
          s.settleManage(forest, ben, CommandId(bcmd), target, 1L,
            ManageSettleOutcome.Applied, 6000L) ==
            ManageSettleReply.Applied(ManageAction.Archive))
        // M4-S1/C3: the archived owner keeps the accepted command visible (scoped receipt)
        // until the explicit release.
        c.chk("archived-receipt-visible",
          s.manageReceipt(ben, forest, CommandId(bcmd)).map(_.results.map(_.jobState)) ==
            Some(List(Option(ManageJobState.Applied))))
        // The ARCHIVED row's owner keeps the explicit pinned Release (scoped exception).
        c.chk("archived-owner-release",
          s.submit(Command(forest, ben, CommandId(s"law5-rel5-$n"), target, Intent.Release(10L))).reply ==
            Reply.Released(11L))
        // After the owner release the scoped receipt discloses NOTHING (owner check fails).
        c.chk("receipt-after-release",
          s.manageReceipt(ben, forest, CommandId(bcmd)) == None)
        c.chk("released-leaves-myclaims", s.myClaims(ben, forest, None, 10) == List())
        // M4-O3-R5: the FINAL owner release journals its own effect row (claim-family
        // discipline — every Applied effect journals exactly once): the full sequence is
        // claim, release, claim, archive, release.
        c.chk("journal-exact",
          s.journal(forest).map(_.op) == List("claim", "release", "claim", "archive", "release"))
        c.chk("head-exact", s.head(forest) == 5L)
        val archiveRow = s.journal(forest).find(_.op == "archive").get
        c.chk("archive-preserved",
          archiveRow.revBefore == 10L && archiveRow.revAfter == 10L &&
            archiveRow.ownerAfter == Some(ben))
        c.result
      finally s.close()
    }

  // ---- law 6: explanation guards, refusals and requester-only status --------------------

  /**
   * The configured explanation capability is REQUEST-ONLY and guarded at acceptance: a stranger
   * is `Unauthorized` (reserved as a PRIVATE refusal receipt — the same input after a grant
   * never silently becomes a job, different input is reuse); a hidden conversation is
   * `ConversationUnavailable`; a missing event is `EventNotFound` (before the mismatch check);
   * an event of ANOTHER conversation is `EventMismatch`; a healthy event is `NotAFailure`; the
   * allowed path reserves exactly one PENDING job visible ONLY to the requester; and a
   * corrected attempt after a failure is ALWAYS a new explicit command (no retry channel).
   */
  private def propExplanationGuardFold(makeStore: () => M4Store, label: String,
      seqResolver: Option[SeqResolver]): Prop =
    Prop.forAllNoShrink(
      for
        n <- genN
        v <- Gen.choose(0, 6)
      yield (n, v)
    ) { case (n, variant) =>
      diagProgress(label, "propExplanationGuardFold", n)
      val s = makeStore()
      try
        val c = new Checks(label, "propExplanationGuardFold", n)
        val (cid, _, sFail, sOk, sOther) = explFixture(s, n)
        val headBase = s.head(forest)
        val journalBase = s.journal(forest).length
        variant match
          case 0 => // allowed: one pending job, requester-only status
            s.requestExplanation(
              ereq(ana, s"ex-a-$n", cid, sFail,
                exSeq(seqResolver, sFail, "tool error", None, "2")), 1000L) match
              case ExplanationViewOrRefusal.Job(view) =>
                c.chk("job-pending", view.state == ExplanationState.Pending)
                c.chk("job-attempt", view.attempt == 0L)
                c.chk("job-requester", view.requestedBy == ana)
                c.chk("job-conversation", view.conversationId == cid)
                c.chk("job-no-report", view.report.isEmpty)
              case other => c.chk("job-expected", false)
            c.chk("status-requester",
              s.explanationStatus(ana, forest, CommandId(s"ex-a-$n")).map(_.state) ==
                Some(ExplanationState.Pending))
            c.chk("status-foreign-ben",
              s.explanationStatus(ben, forest, CommandId(s"ex-a-$n")) == None)
            c.chk("status-foreign-rae",
              s.explanationStatus(rae, forest, CommandId(s"ex-a-$n")) == None)
            c.chk("take-once", s.takeExplanationWork(forest, 10, 2000L).map(_.attempt) == List(1L))
            c.chk("take-no-repeat", s.takeExplanationWork(forest, 10, 3000L) == List())
          case 1 => // stranger: private refusal receipt survives; reuse is order/field-exact
            val first = s.requestExplanation(ereq(stranger, s"ex-z-$n", cid, sFail, "2"), 1000L)
            c.chk("stranger-refused",
              first == ExplanationViewOrRefusal.Refused(ExplanationRefusal.Unauthorized, replayed = false))
            val replay = s.requestExplanation(ereq(stranger, s"ex-z-$n", cid, sFail, "2"), 2000L)
            c.chk("refusal-replayed",
              replay == ExplanationViewOrRefusal.Refused(ExplanationRefusal.Unauthorized, replayed = true))
            c.chk("refusal-reuse",
              throws[CommandIdReuse](
                s.requestExplanation(ereq(stranger, s"ex-z-$n", cid, sFail, "1"), 3000L)))
            c.chk("refusal-no-job", s.takeExplanationWork(forest, 10, 4000L) == List())
          case 2 => // hidden conversation: no hidden leak, even though the actor holds Read
            c.chk("hidden-refused",
              s.requestExplanation(
                ereq(ana, s"ex-h-$n", secret, SyntheticForest.nodeSecret, "1"), 1000L) ==
                ExplanationViewOrRefusal.Refused(ExplanationRefusal.ConversationUnavailable, replayed = false))
          case 3 => // missing event: EventNotFound BEFORE the mismatch check (a seq no bridge
            // row can carry: the PG sequence is global and this spec run stays far below it)
            c.chk("missing-event",
              s.requestExplanation(ereq(ana, s"ex-m-$n", cid, sFail, "999999999"), 1000L) ==
                ExplanationViewOrRefusal.Refused(ExplanationRefusal.EventNotFound, replayed = false))
          case 4 => // an event of ANOTHER conversation: no cross-conversation evidence leak
            // (sOther belongs to the SECOND fixture canvas: the event exists and is visible, but
            // its conversation binding is cid2, never cid.)
            c.chk("wrong-conversation",
              s.requestExplanation(
                ereq(ana, s"ex-x-$n", cid, sOther,
                  exSeq(seqResolver, sOther, "activity", None, "1")), 1000L) ==
                ExplanationViewOrRefusal.Refused(ExplanationRefusal.EventMismatch, replayed = false))
          case 5 => // a healthy outcome carries no failure signal
            c.chk("healthy-refused",
              s.requestExplanation(
                ereq(ana, s"ex-d-$n", cid, sOk,
                  exSeq(seqResolver, sOk, "outcome", Some("finished"), "2")), 1000L) ==
                ExplanationViewOrRefusal.Refused(ExplanationRefusal.NotAFailure, replayed = false))
          case _ => // explicit-only: a corrected attempt after a failure is a NEW command
            s.requestExplanation(
              ereq(ana, s"ex-a-$n", cid, sFail,
                exSeq(seqResolver, sFail, "tool error", None, "2")), 1000L)
            s.takeExplanationWork(forest, 10, 2000L)
            c.chk("failed-settle",
              s.settleExplanation(forest, ana, CommandId(s"ex-a-$n"), 1L,
                ExplanationSettleOutcome.Failed("law adapter error"), 3000L) ==
                ExplanationSettleReply.Settled(ExplanationState.Failed))
            c.chk("failed-status",
              s.explanationStatus(ana, forest, CommandId(s"ex-a-$n")).map(_.state) ==
                Some(ExplanationState.Failed))
            val corrected = s.requestExplanation(
              ereq(ana, s"ex-b-$n", cid, sFail,
                exSeq(seqResolver, sFail, "tool error", None, "2")), 4000L)
            c.chk("corrected-job", corrected.isInstanceOf[ExplanationViewOrRefusal.Job])
            c.chk("corrected-take",
              s.takeExplanationWork(forest, 10, 5000L).map(_.commandId) ==
                List(CommandId(s"ex-b-$n")))
        // Refusals/explanations never write the public projection (no journal, no head).
        c.chk("no-journal", s.journal(forest).length == journalBase)
        c.chk("no-head", s.head(forest) == headBase)
        // Pre-reservation opaque seq shape validation (ENABLED store: unambiguous order):
        // a raw producer id and a leading-zero seq are refused before anything is reserved.
        c.chk("seq-shape-raw",
          throws[ExplanationRequestError](
            s.requestExplanation(ereq(ana, s"ex-seq1-$n", cid, sFail, "e-raw"), 8000L)))
        c.chk("seq-shape-leading-zero",
          throws[ExplanationRequestError](
            s.requestExplanation(ereq(ana, s"ex-seq2-$n", cid, sFail, "02"), 9000L)))
        c.chk("seq-shape-nothing-reserved",
          s.takeExplanationWork(forest, 10, 10000L).isEmpty)
        c.chk("take-limits",
          throws[ReadRequestError](s.takeExplanationWork(forest, 0, 6000L)) &&
            throws[ReadRequestError](s.takeExplanationWork(forest, 129, 7000L)))
        c.result
      finally s.close()
    }

  // ---- law 7: explanation dispatch bounds, CAS and read-only recovery -------------------

  /**
   * Dispatch carries the SAFE CLOSED diagnostic (bounded fields, validated, never raw producer
   * data); an over-bounded report (any cap INCLUDING the TOTAL, with individually-bounded
   * pieces) is recorded as a bounded `Failed` — never truncated, never stored whole; the settle
   * CAS admits exactly one effect (wrong attempt `Stale`, unknown key `Unknown`, duplicate
   * `Stale`); `explanationAbandoned` is READ-ONLY recovery with the already-assigned attempt
   * token and terminal absorption; and a second explicit command after any failure is always
   * allowed (no retry channel anywhere).
   */
  private def propExplanationDispatchBounds(makeStore: () => M4Store, label: String,
      seqResolver: Option[SeqResolver]): Prop =
    Prop.forAllNoShrink(genN) { n =>
      diagProgress(label, "propExplanationDispatchBounds", n)
      val s = makeStore()
      try
        val c = new Checks(label, "propExplanationDispatchBounds", n)
        val (cid, _, sFail, _, _) = explFixture(s, n)
        val headBase = s.head(forest)
        val journalBase = s.journal(forest).length
        val a = s"ex-a-$n"
        s.requestExplanation(
          ereq(ana, a, cid, sFail, exSeq(seqResolver, sFail, "tool error", None, "2")), 1000L)
        val jobs = s.takeExplanationWork(forest, 10, 2000L)
        c.chk("dispatched", jobs.map(_.attempt) == List(1L))
        c.chk("diagnostic-safe",
          jobs.headOption.exists(j =>
            j.diagnostic.kind == DiagnosticKind.ToolError &&
              j.diagnostic.activity.contains("tool")))
        c.chk("diagnostic-validated",
          jobs.headOption.forall(j =>
            try
              ExplanationDiagnostic.validate(j.diagnostic)
              true
            catch case _: Throwable => false))
        // Over-bounded summary (cap 1024): bounded Failed, never truncated, never stored whole.
        c.chk("summary-bound",
          s.settleExplanation(forest, ana, CommandId(a), 1L,
            ExplanationSettleOutcome.Ready(ExplanationReport("x" * 2000, Nil, Nil)), 3000L) ==
            ExplanationSettleReply.Settled(ExplanationState.Failed))
        val v1 = s.explanationStatus(ana, forest, CommandId(a))
        c.chk("summary-failed", v1.map(_.state) == Some(ExplanationState.Failed))
        c.chk("summary-reason", v1.flatMap(_.reason) == Some(Explanation.BoundsExceededReason))
        c.chk("summary-not-stored", v1.flatMap(_.report).isEmpty)
        // CAS discipline: wrong attempt, unknown key, terminal absorption.
        c.chk("wrong-attempt",
          s.settleExplanation(forest, ana, CommandId(a), 2L,
            ExplanationSettleOutcome.Ready(okReport()), 4000L) == ExplanationSettleReply.Stale)
        c.chk("unknown-key",
          s.settleExplanation(forest, ben, CommandId("law7-nope"), 1L,
            ExplanationSettleOutcome.Ready(okReport()), 5000L) == ExplanationSettleReply.Unknown)
        c.chk("duplicate-stale",
          s.settleExplanation(forest, ana, CommandId(a), 1L,
            ExplanationSettleOutcome.Ready(okReport()), 6000L) == ExplanationSettleReply.Stale)
        // Individually-bounded pieces can still overflow the TOTAL cap (600 + 8x512 > 4096).
        val b = s"ex-b-$n"
        s.requestExplanation(
          ereq(ana, b, cid, sFail, exSeq(seqResolver, sFail, "tool error", None, "2")), 7000L)
        s.takeExplanationWork(forest, 10, 8000L)
        c.chk("total-bound",
          s.settleExplanation(forest, ana, CommandId(b), 1L,
            ExplanationSettleOutcome.Ready(
              ExplanationReport("x" * 600, List.fill(8)("w" * 512), Nil)), 9000L) ==
            ExplanationSettleReply.Settled(ExplanationState.Failed))
        c.chk("total-reason",
          s.explanationStatus(ana, forest, CommandId(b)).flatMap(_.reason) ==
            Some(Explanation.BoundsExceededReason))
        // Read-only abandoned recovery with the already-assigned token; terminal absorption.
        val d = s"ex-d-$n"
        s.requestExplanation(
          ereq(ana, d, cid, sFail, exSeq(seqResolver, sFail, "tool error", None, "2")), 10000L)
        s.takeExplanationWork(forest, 10, 11000L)
        c.chk("abandoned-token",
          s.explanationAbandoned(forest, 11000L, 10).map(_.attempt) == List(1L))
        c.chk("abandoned-readonly",
          s.explanationAbandoned(forest, 11000L, 10).map(_.attempt) == List(1L))
        c.chk("failed-settle",
          s.settleExplanation(forest, ana, CommandId(d), 1L,
            ExplanationSettleOutcome.Failed("law adapter error"), 12000L) ==
            ExplanationSettleReply.Settled(ExplanationState.Failed))
        c.chk("failed-duplicate",
          s.settleExplanation(forest, ana, CommandId(d), 1L,
            ExplanationSettleOutcome.Ready(okReport()), 13000L) == ExplanationSettleReply.Stale)
        c.chk("abandoned-terminal-empty", s.explanationAbandoned(forest, 13000L, 10) == List())
        // Explanations never write the public projection (requester-only, not public).
        c.chk("no-journal", s.journal(forest).length == journalBase)
        c.chk("no-head", s.head(forest) == headBase)
        c.result
      finally s.close()
    }

  // ---- law 8: view filters (context ancestors) + rich history + enrichment gating -------

  /**
   * The server-side view filter over the authorized forest: search over the CLOSED public
   * labels with the hit's visible ancestors served as CONTEXT ROWS in DFS order (hits are never
   * orphaned; every chain row IS a row), true-workspace
   * exclusion, failed-only, rolling/custom time over the OWNING root start, unclaimed-only by
   * the ROOT owner; hidden and unauthorized rows never leak (no counts, order or parents);
   * filter reads are read-only (head/journal/audit stable). Rich history: a materialized
   * ingest node serves the bounded rich page, a NON-materialized node falls back to EXACTLY
   * readHistory's page, denial is identical on both methods, and window `info` enrichment
   * runs ONLY with a view at non-Aggregate detail.
   */
  private def propViewFilterRichHistory(makeStore: () => M4Store, label: String): Prop =
    Prop.forAllNoShrink(
      for
        n <- genN
        v <- Gen.choose(0, 6)
      yield (n, v)
    ) { case (n, variant) =>
      diagProgress(label, "propViewFilterRichHistory", n)
      val s = makeStore()
      try
        val c = new Checks(label, "propViewFilterRichHistory", n)
        val ids = (p: WindowPage) => p.nodes.map(_.id)
        // The unclaimed-only variant needs the owner claim FIRST (a write); every other
        // variant is read-only from the seeded baseline. Baselines are captured AFTER any
        // law-internal write so the read-only checks below measure the FILTER reads only.
        if variant == 6 then c.chk("claim-for-unclaimed", claimTarget(s, n))
        val headBase = s.head(forest)
        val journalBase = s.journal(forest).length
        val auditBase = s.audit(forest).length
        // The unfiltered baseline: the documented deterministic DFS row order (M2 fixture).
        val plain = s.window(ana, forest, WindowRequest(anchor = None, after = 100))
        c.chk("baseline-order",
          ids(plain) == List(nodeB, nodeB1, nodeA, SyntheticForest.nodeA2,
            SyntheticForest.nodeA1, SyntheticForest.nodeA11, SyntheticForest.nodeOld))
        c.chk("baseline-no-info", plain.nodes.forall(_.info.isEmpty))
        c.chk("baseline-no-leak",
          !ids(plain).contains(SyntheticForest.nodeSecret) && !ids(plain).contains(nodeMaple))
        val view = (v: M4Filters.State, detail: WindowDetail) =>
          s.window(ana, forest,
            WindowRequest(anchor = None, after = 100, view = Some(v),
              nowSeconds = Some(NOW), detail = detail))
        variant match
          case 0 => // search over the canonical OWNING conversation label
            val page = view(M4Filters.State(search = "conv-oak-target"), WindowDetail.Full)
            c.chk("search-rows",
              ids(page) == List(nodeA, SyntheticForest.nodeA2, SyntheticForest.nodeA1,
                SyntheticForest.nodeA11))
            c.chk("search-ancestors-inline", page.nodes.forall(_.ancestorIds.isEmpty))
          case 1 => // M4-O3-R5: the hit's visible ancestors are served as CONTEXT ROWS in DFS
            // order (I2 — hits are never orphaned); every chain row IS a row => ancestorIds
            // EMPTY and edges unclipped (MemoryViewFilterSpec "ancestor CONTEXT ROWS" pin).
            val page = view(M4Filters.State(search = "n-oak-b-1"), WindowDetail.Full)
            c.chk("context-rows", ids(page) == List(nodeB, nodeB1))
            c.chk("context-ancestor-inline",
              page.nodes.forall(nd => nd.ancestorIds.isEmpty && !nd.edgeClipped))
          case 2 => // a needle that matches nothing hides everything (never silently narrows)
            c.chk("nomatch-empty", ids(view(M4Filters.State(search = "zzz-law-no-match"), WindowDetail.Full)) == Nil)
          case 3 => // TRUE registered-workspace exclusion
            c.chk("workspace-excluded",
              ids(view(M4Filters.State(excludedWorkspaces = Set("oak")), WindowDetail.Full)) == Nil)
          case 4 => // failed-only keeps ONLY failed outcomes (root lifecycle mirror)
            c.chk("failed-only", ids(view(M4Filters.State(failedOnly = true), WindowDetail.Full)) == List(nodeA))
          case 5 => // custom time over the OWNING root START (millis => seconds)
            c.chk("time-window",
              ids(view(M4Filters.State(time = M4Filters.TimeRange.Custom(0.15, 0.25)), WindowDetail.Full)) ==
                List(nodeB, nodeB1))
          case _ => // unclaimed-only by the ROOT owner (the claim ran before the baselines)
            c.chk("unclaimed-only",
              ids(view(M4Filters.State(unclaimedOnly = true), WindowDetail.Full)) ==
                List(nodeB, nodeB1, SyntheticForest.nodeOld))
        // Filter reads are read-only: head, journal and audit stable; no hidden/unrelated leak.
        c.chk("read-only-head", s.head(forest) == headBase)
        c.chk("read-only-journal", s.journal(forest).length == journalBase)
        c.chk("read-only-audit", s.audit(forest).length == auditBase)
        c.chk("no-leak-filtered",
          view(M4Filters.State(), WindowDetail.Full).nodes.forall(node =>
            node.id != SyntheticForest.nodeSecret && node.id != nodeMaple))
        // Enrichment gating: `info` runs ONLY with a view at non-Aggregate detail; the
        // aggregate detail never enriches (documented WindowNode.info contract).
        c.chk("aggregate-no-enrich",
          view(M4Filters.State(search = "conv-oak-target"), WindowDetail.Aggregate)
            .nodes.forall(_.info.isEmpty))
        // Rich history: materialized ingest node rich page; non-materialized fallback equals
        // readHistory EXACTLY; denial is identical on both methods.
        val uuid = lawUuid(15, n, 9)
        val canvas = NodeId("canvas:" + uuid)
        val session = NodeId(s"session:law-rich-$n")
        val batch = List(
          ev(s"e-rich-create-$n", canvas, T0 + 2000, EventKind.Create,
            EventData.fields(FieldsData(
              conversation = Some(uuid),
              metadata = Map(MetadataField.Workspace -> "oak")))),
          ev(s"e-rich-link-$n", session, T0 + 2001, EventKind.Activity,
            EventData.fields(FieldsData(parent = Some(canvas), activity = Some(RunActivity.Tool)))),
          ev(s"e-rich-fail-$n", session, T0 + 2002, EventKind.Outcome,
            EventData.fields(FieldsData(state = Some(RunState.Failed)))),
        )
        c.chk("rich-fixture", s.accept(forest, batch).isRight)
        val rich = s.readRichHistory(ana, forest, session, None, 10)
        c.chk("rich-nonempty", rich.events.nonEmpty)
        c.chk("fallback-equal",
          s.readRichHistory(ana, forest, nodeA, None, 10) ==
            s.readHistory(ana, forest, nodeA, None, 10))
        c.chk("denial-equal",
          s.readRichHistory(rae, forest, nodeMaple, None, 10) ==
            s.readHistory(rae, forest, nodeMaple, None, 10))
        c.result
      finally s.close()
    }
