package darkforest.laws

import darkforest.core.*
import darkforest.core.ingest.*
import org.scalacheck.{Gen, Prop}
import org.typelevel.discipline.Laws

/**
 * M3 shared conformance laws (rewrite plan §3 ConversationCreation + RunIngest; e2e `plant`:
 * "Two distinct conversations. One UUID per logical creation. Input mismatch rejected. Pending
 * items cannot be claimed. Unknown outcomes reconcile by UUID or remain visibly uncertain.").
 *
 * A real `discipline` [[org.typelevel.discipline.Laws RuleSet]] of SEVEN named, generator-driven
 * laws over the M3 synthetic CreationStore + IngestStore surface, parameterised by a store
 * factory so [[M3ConformanceSpec]] exercises the very same rule set against the memory reference
 * AND the real PostgreSQL interpreter (both implement `ForestReadStore with CreationStore
 * with IngestStore`). Normative specs: `tools/engine/m3-creation.md` (B), `tools/engine/m3-ingest.md`
 * (A), `tools/engine/m3-store.md` (F); test/overhead documentation: `tools/engine/m3-laws.md` (J).
 *
 * Determinism + bounds (controller limits): fixed clock arguments everywhere (the stores never
 * read a clock), deterministic canonical-lowercase-UUID fixtures derived from the example number
 * (no generator can produce an invalid shape — ZERO discards are possible), bounded batches and
 * bounded creation counts per example, one fresh store per example (isolation without cross-
 * example key collisions). Props are boolean-computed via [[org.scalacheck.Prop.propBoolean]] so
 * violations surface as ordinary ScalaCheck counterexamples under the configured fixed seed, and
 * unexpected exceptions fail the law (never masked).
 */
object M3Conformance extends Laws:

  /** The store surface every M3 law exercises (implemented identically by BOTH interpreters).
   *  M3-R3: kept EXACTLY the three core traits — the real stores do not extend (and must not be
   *  edited to extend, nor cast to) any laws-scope trait. */
  type M3Store = ForestReadStore with CreationStore with darkforest.core.ingest.IngestStore

  /** M3-R3: `ingestSourceRevision` is implemented by BOTH M3 interpreters but is NOT declared on
   *  the core `IngestStore` trait. The ONE extra probe therefore pattern-matches the CONCRETE
   *  registered interpreters (no store edits, no casts); anything else fails explicitly as an
   *  unregistered interpreter. */
  private def sourceRevision(s: M3Store, forestId: ForestId): Long = s match
    case m: darkforest.memory.MemoryStore => m.ingestSourceRevision(forestId)
    case p: darkforest.postgres.PgStore => p.ingestSourceRevision(forestId)
    case other =>
      throw new AssertionError(
        s"M3Conformance: unregistered interpreter for the source-revision probe: ${other.getClass.getName}")

  private val forest = SyntheticSeed.forestId
  private val otherForest = ForestId("law-other")
  private val oak = SyntheticSeed.oak
  private val maple = SyntheticSeed.maple
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben
  private val rae = SyntheticSeed.rae

  /** Producer clock base (Unix seconds), identical to the concrete interpreter specs. */
  private val T0 = 1700000000.0

  /** Deterministic CANONICAL LOWERCASE UUID fixtures: exactly 8-4-4-4-12 lowercase hex (36
   *  chars; M3-J-R2 removed the spurious fifth group that made the old fixture 37 chars).
   *  `h` varies the first group (shrink-safe `Gen.choose` bound); `i` (4 hex) and `n` (8
   *  digits) fill the final 12 chars, so distinct (h, i, n) yield distinct VALID uuids — actual
   *  generator variation that can never produce an invalid shape. A fresh store per example
   *  keeps examples isolated. */
  private def lawUuid(i: Int, n: Int, h: Int): String =
    f"$h%08x-0000-4000-8000-$i%04x$n%08d"

  /** Deterministic session-node ids (the ingest node shape allows `[a-zA-Z0-9._:-]{1,180}`). */
  private def lawSession(n: Int, i: Int): NodeId = NodeId(s"session:law-$n-$i")

  private val genN: Gen[Int] = Gen.choose(0, 9999)

  // ---- event/record builders (mirroring the concrete interpreter specs) ----------------

  private def ev(
      id: String,
      node: NodeId,
      t: Double,
      kind: EventKind,
      data: EventData,
      source: Option[SourceRef] = None,
      transcript: Option[Transcript] = None,
  ): IngestEvent = IngestEvent(EventId(id), node, t, kind, data, source, transcript)

  private def createEv(
      id: String,
      node: NodeId,
      t: Double,
      uuid: String,
      ws: String,
      state: Option[RunState] = None,
  ): IngestEvent =
    ev(id, node, t, EventKind.Create, EventData.fields(FieldsData(
      conversation = Some(uuid),
      metadata = Map(MetadataField.Workspace -> ws),
      state = state)))

  private def activityEv(
      id: String,
      node: NodeId,
      t: Double,
      parent: Option[NodeId] = None,
      state: Option[RunState] = None,
  ): IngestEvent =
    ev(id, node, t, EventKind.Activity,
      EventData.fields(FieldsData(parent = parent, state = state)))

  /** True when `body` throws an exception of class `E` (expected refusals; anything else fails). */
  private def throws[E <: Throwable](body: => Unit)(using tag: scala.reflect.ClassTag[E]): Boolean =
    try
      body
      false
    catch
      case e: Throwable => tag.runtimeClass.isInstance(e)

  private def plantReq(actor: ActorId, cmd: String, ws: WorkspaceId, profile: String): Plant =
    Plant(forest, actor, CommandId(cmd), ws, profile)

  // ---- M3-J-R5 diagnostics (BOUNDED; synthetic law names + timing ONLY — never credentials,
  // env, or store bodies). One progress line per generated example so a timeout or failure shows
  // exactly which interpreter/law/example was in flight and how long the run has been going;
  // `stages` additionally reports WHICH named structural assertions of an example failed
  // (printed only on failure). Neither line carries 'property=', 'passed=false' or 'discarded='
  // tokens, so ./verify's M3 counters are unaffected.
  private val runT0Nanos: Long = System.nanoTime()
  private def diagProgress(label: String, law: String, n: Int, detail: String = ""): Unit =
    val ms = (System.nanoTime() - runT0Nanos) / 1000000L
    val d = if detail.isEmpty then "" else s" $detail"
    println(s"M3Conformance[$label] law=$law example=$n$d elapsedMs=$ms")
  private def stages(label: String, law: String, n: Int)(checks: (String, Boolean)*): Boolean =
    val failed = checks.collect { case (name, false) => name }
    if failed.nonEmpty then
      println(s"M3Conformance[$label] law=$law example=$n failed-stages=[${failed.mkString(",")}]")
    failed.isEmpty

  // ---- named laws ---------------------------------------------------------------------

  /** Stable rule-set name; discipline qualifies each law as `<name>.<law>` on the fresh results. */
  val RuleSetName: String = "m3-creation-ingest-invariants"

  def ruleSet(makeStore: () => M3Store, label: String): RuleSet =
    new SimpleRuleSet(
      RuleSetName,
      "propPlantIdempotency" -> propPlantIdempotency(makeStore, label),
      "propCreationAccessScope" -> propCreationAccessScope(makeStore, label),
      "propDispatchRecovery" -> propDispatchRecovery(makeStore, label),
      "propConfirmProjection" -> propConfirmProjection(makeStore, label),
      "propIngestAtomicity" -> propIngestAtomicity(makeStore, label),
      "propArchiveLifecycle" -> propArchiveLifecycle(makeStore, label),
      "propIngestScope" -> propIngestScope(makeStore, label),
    )

  // ---- law 1: durable idempotency/reuse, distinct creations, cross-family command keys ---

  /**
   * Fresh plants reserve durable receipts (audit; NO journal/head — pending is not public);
   * identical input replays the RECORDED outcome (plantedAt is the recorded clock, never the
   * replay clock); k distinct command ids yield k pairwise-distinct canonical creations,
   * reconcilable by UUID only; status is author-only and forest-scoped; command IDs are shared
   * across BOTH families (claim-under-creation and plant-under-claim are reuse violations);
   * different input under one id is reuse; a reserved UUID is never re-minted.
   */
  private def propPlantIdempotency(makeStore: () => M3Store, label: String): Prop =
    Prop.forAllNoShrink(
      for
        n <- genN
        h <- Gen.choose(0, 4095) // M3-J-R2: first-group variation (shrink-safe bound)
        k <- Gen.choose(2, 3)
        actor <- Gen.oneOf(ana, ben)
        prof <- Gen.oneOf("scout", "gardener")
      yield (n, h, k, actor, prof)
    ) { case (n, h, k, actor, prof) =>
      diagProgress(label, "propPlantIdempotency", n)
      val s = makeStore()
      try
        val uuids = (0 until k).map(i => lawUuid(i, n, h))
        val cmdIds = (0 until k).map(i => CommandId(s"law1-c$i-$n"))
        val reqs = (0 until k).map(i => plantReq(actor, s"law1-c$i-$n", oak, prof))
        // Fresh reservations: durable receipt + audit; NO journal/head while pending.
        val firsts = reqs.zip(uuids).zipWithIndex.map { case ((p, u), i) => s.plant(p, u, 1000L + i) }
        val freshOk = firsts.zipWithIndex.forall { case (o, i) =>
          !o.replayed && o.view.exists(v =>
            v.phase == CreationPhase.Pending && v.uuid == uuids(i) &&
            v.conversationId == Creation.canonicalId(uuids(i)) &&
            v.plantedAt == 1000L + i && v.workspaceId == oak && v.profile == prof &&
            v.settledAt.isEmpty && v.reason.isEmpty)
        }
        // Replays under a DIFFERENT clock return the recorded outcome (nothing new is durable).
        val replaysOk = reqs.zip(uuids).zipWithIndex.zip(firsts).forall { case (((p, u), i), o) =>
          val r = s.plant(p, u, 9000L + i)
          r.replayed && r.view == o.view
        }
        // Backing rows: exactly k planted audits, no journal, no head (pending is not public).
        val rowsOk = s.audit(forest).map(_.outcomeKind) == List.fill(k)(CreationAudit.Planted) &&
          s.journal(forest).isEmpty && s.head(forest) == 0L
        // Distinct creations: pairwise-distinct canonical ids; UUID-only reconcile; unknown None.
        val cids = uuids.map(Creation.canonicalId)
        val distinctOk = cids.distinct.length == k &&
          uuids.zip(cids).forall { case (u, c) =>
            c.value == s"canvas:$u" && s.reconcile(forest, u).exists(_.conversationId == c)
          } &&
          s.reconcile(forest, lawUuid(9, n, h)).isEmpty &&
          s.reconcile(otherForest, uuids(0)).isEmpty
        // Status: author-only, forest-scoped — a foreign actor or foreign forest never sees a view.
        val otherActor = if actor == ana then ben else ana
        val statusOk = cmdIds.indices.forall { i =>
          s.status(actor, forest, cmdIds(i)).isDefined &&
          s.status(otherActor, forest, cmdIds(i)).isEmpty &&
          s.status(actor, otherForest, cmdIds(i)).isEmpty
        }
        // Cross-family command keys: a claim under a creation id and a plant under a claim id
        // are BOTH reuse violations; neither attempt mutates anything.
        val claimId = CommandId(s"law1-claim-$n")
        val claim = s.submit(
          Command(forest, actor, claimId, SyntheticSeed.targetConv, Intent.Claim(SyntheticSeed.targetRev)))
        val crossOk = claim.reply == Reply.Claimed(SyntheticSeed.targetRev + 1) &&
          throws[CommandIdReuse](s.submit(Command(forest, actor, cmdIds(0),
            SyntheticSeed.targetConv, Intent.Claim(SyntheticSeed.targetRev)))) &&
          throws[CommandIdReuse](
            s.plant(plantReq(actor, s"law1-claim-$n", oak, prof), lawUuid(8, n, h), 5000L)) &&
          s.head(forest) == 1L && s.audit(forest).length == k + 1
        // Different input under one command id (profile AND workspace variants) is reuse.
        val otherProf = if prof == "scout" then "gardener" else "scout"
        val reuseOk = throws[CommandIdReuse](
            s.plant(plantReq(actor, s"law1-c0-$n", oak, otherProf), uuids(0), 7000L)) &&
          throws[CommandIdReuse](
            s.plant(plantReq(actor, s"law1-c0-$n", maple, prof), uuids(0), 7000L)) &&
          s.audit(forest).length == k + 1
        // A reserved UUID is never re-minted: a second creation under a NEW command id conflicts.
        val reuseCmd = CommandId(s"law1-reuse-$n")
        val uuidOk = throws[CreationUuidConflict](
            s.plant(plantReq(actor, s"law1-reuse-$n", oak, prof), uuids(0), 8000L)) &&
          s.status(actor, forest, reuseCmd).isEmpty &&
          s.audit(forest).length == k + 1
        // M3-J-R2: UUID validation PINNED at store entry (fail-closed BEFORE any receipt or
        // reservation): non-canonical shapes are rejected identically on both interpreters and
        // leave audit/head untouched. M3-J-R5: the uppercase fixture MUST genuinely differ from
        // its lowercase original — uuids(0) is ALL-DIGIT whenever the first hex group carries no
        // a-f (about a quarter of h values), so its toUpperCase was IDENTICAL (a BOGUS "invalid"
        // id that in fact plants). lawUuid(10, ...) embeds i=10 => group "000a" (a guaranteed
        // lowercase ALPHA char), so its toUpperCase genuinely differs AND is invalid. Plus an
        // explicit valid ALL-DIGIT positive: digits are lowercase hex, so Creation.validateUuid
        // (the exact predicate both stores invoke FIRST at plant entry) must ACCEPT it — pinning
        // that the uppercase fixture's invalidity is due to CASE, not to digits.
        val alphaLower = lawUuid(10, n, h) // contains 'a' => uppercase variant genuinely differs
        val allDigitUuid = lawUuid(0, n, 0) // h=0, i=0, n digits => every hex char is a digit
        val digitsAreValid =
          try { Creation.validateUuid(allDigitUuid); true }
          catch { case _: CreationUuidInvalid => false }
        val badUuids = List("", "uuid-0001", alphaLower.toUpperCase, "a/b", uuids(0).dropRight(1),
          uuids(0) + "0", "00000000-0000-4000-8000-00000000000g")
        val invalidUuidOk = badUuids.forall { b =>
          throws[CreationUuidInvalid](s.plant(plantReq(actor, s"law1-bad-$n", oak, prof), b, 6000L))
        } && digitsAreValid &&
          s.audit(forest).length == k + 1 &&
          s.head(forest) == 1L

        Prop.propBoolean(stages(label, "propPlantIdempotency", n)(
          "fresh" -> freshOk, "replays" -> replaysOk, "rows" -> rowsOk, "distinct" -> distinctOk,
          "status" -> statusOk, "cross" -> crossOk, "reuse" -> reuseOk, "uuid" -> uuidOk,
          "invalidUuid" -> invalidUuidOk))
      finally
        s.close()
    }

  // ---- law 2: forbidden access / current scope (refusal receipts, invisibility, choices) --

  /**
   * An unauthorized plant is RESERVED as a private refusal receipt (+ `refused` audit with the
   * empty-conversation sentinel): no uuid, no job, no disclosure, no journal/head. The refused
   * key is bound to its exact input forever (identical replay re-refuses; different input or a
   * claim under it is reuse). A corrected retry under a NEW command id by an authorized actor
   * succeeds; the pending creation stays unclaimable and invisible to every read.
   * `plantChoices` is derived from CURRENT memberships + injected config in deterministic order.
   */
  private def propCreationAccessScope(makeStore: () => M3Store, label: String): Prop =
    Prop.forAllNoShrink(
      for
        n <- genN
        h <- Gen.choose(0, 4095)
        kind <- Gen.oneOf(0, 1, 2, 3)
      yield (n, h, kind)
    ) { case (n, h, kind) =>
      diagProgress(label, "propCreationAccessScope", n, s"kind=$kind")
      val s = makeStore()
      try
        val (actor, ws, profile) = kind match
          case 0 => (ana, oak, "ranger") // profile not registered
          case 1 => (ana, maple, "scout") // workspace not registered (unrelated workspace)
          case 2 => (rae, oak, "scout") // actor lacks the Read+Plant grants
          case _ => (ActorId("law-zed"), oak, "scout") // unknown actor: no membership at all
        val cmd = CommandId(s"law2-c-$n-$kind")
        val uuid = lawUuid(0, n, h)
        val out = s.plant(plantReq(actor, s"law2-c-$n-$kind", ws, profile), uuid, 1000L)
        // Refusal is reserved privately: no view, no uuid, no disclosure, no public trace.
        val refusedOk = out == PlantOutcome.Unavailable &&
          s.status(actor, forest, cmd).isEmpty &&
          s.reconcile(forest, uuid).isEmpty &&
          s.journal(forest).isEmpty && s.head(forest) == 0L
        val auditOk = s.audit(forest).map(_.outcomeKind) == List(CreationAudit.Refused) &&
          s.audit(forest).head.conversationId == ConversationId("") &&
          s.audit(forest).head.commandId == cmd
        // The refused key is bound to its exact input forever.
        val otherProfile = if profile == "scout" then "gardener" else "scout"
        val boundOk =
          s.plant(plantReq(actor, s"law2-c-$n-$kind", ws, profile), uuid, 2000L) ==
            PlantOutcome.unavailableReplayed &&
          throws[CommandIdReuse](
            s.plant(plantReq(actor, s"law2-c-$n-$kind", ws, otherProfile), uuid, 3000L)) &&
          throws[CommandIdReuse](s.submit(
            Command(forest, actor, cmd, SyntheticSeed.targetConv, Intent.Claim(SyntheticSeed.targetRev)))) &&
          s.audit(forest).length == 1
        // A corrected retry under a NEW command id by an authorized actor succeeds.
        val fixed = s.plant(plantReq(ana, s"law2-fix-$n", oak, "scout"), lawUuid(1, n, h), 4000L)
        val retryOk = fixed.view.exists(_.phase == CreationPhase.Pending) &&
          s.audit(forest).map(_.outcomeKind) == List(CreationAudit.Refused, CreationAudit.Planted)
        // Pending is unclaimable by anyone and invisible to every read; nothing became public.
        val cid = Creation.canonicalId(lawUuid(1, n, h))
        val pendingConv = ConversationId(cid.value)
        val hiddenOk = s.lookup(ben, pendingConv).isEmpty &&
          s.submit(Command(forest, ben, CommandId(s"law2-claim-$n"), pendingConv,
            Intent.Claim(0))).reply == Reply.Unavailable &&
          !s.window(ana, forest, WindowRequest(anchor = None, after = 100))
            .nodes.exists(_.id == NodeId(cid.value)) &&
          s.head(forest) == 0L && s.journal(forest).isEmpty &&
          s.audit(forest).length == 2
        // plantChoices: deterministic (workspace, profile) ASC from CURRENT memberships + config.
        val choicesOk = s.plantChoices(ana, forest) == List((oak, "gardener"), (oak, "scout")) &&
          s.plantChoices(ben, forest) == List((oak, "gardener"), (oak, "scout")) &&
          s.plantChoices(rae, forest).isEmpty
        Prop.propBoolean(stages(label, "propCreationAccessScope", n)(
          "refused" -> refusedOk, "audit" -> auditOk, "bound" -> boundOk, "retry" -> retryOk,
          "hidden" -> hiddenOk, "choices" -> choicesOk))
      finally
        s.close()
    }

  // ---- law 3: delayed-worker ambiguity/recovery (lookup-only; CAS settles exactly once) ---

  /**
   * `takeWork` dequeues bounded and ordered by (plantedAt, uuid) with attempt CAS tokens;
   * `abandoned` is a READ-ONLY rediscovery (repeated lookups change nothing and return the same
   * already-assigned tokens; queued jobs never appear; a too-early threshold excludes all).
   * `settle` commits EXACTLY once (duplicate/stale settles are Stale; an unknown uuid is
   * Unknown). Pending/Failed/Uncertain are NEVER claimable and never public; a Confirmed
   * creation is born EXCLUSIVELY claimed by its persisted ORIGINAL requester at revision 1
   * (decision 2 [M5-DEMO-CREATOR-20261224-0859]: ONE `confirmed` audit 0 -> 1, the single
   * `create` journal rev 0 -> 1 owner_after = creator, same single head bump/notify — no
   * intermediate unclaimed row, no synthetic claim submission); non-owner claim/release are
   * denied, the owner releases explicitly (rev 2), the teammate re-claims by the normal rules
   * (rev 3), and NO replay (duplicate settle / plant replay) ever re-claims afterwards;
   * terminal phases keep their reason on the requester's status.
   */
  private def propDispatchRecovery(makeStore: () => M3Store, label: String): Prop =
    Prop.forAllNoShrink(
      for
        n <- genN
        h <- Gen.choose(0, 4095)
        m <- Gen.choose(1, 3)
        outcomes <- Gen.listOfN(m, Gen.oneOf("confirmed", "failed", "uncertain"))
        limit <- Gen.oneOf(1, 2, Creation.MaxTakeBatch)
      yield (n, h, m, outcomes, limit)
    ) { case (n, h, m, outcomes, limit) =>
      diagProgress(label, "propDispatchRecovery", n)
      val s = makeStore()
      try
        val uuids = (0 until m).map(i => lawUuid(i, n, h))
        val reqs = (0 until m).map(i => plantReq(ana, s"law3-c$i-$n", oak,
          if i % 2 == 0 then "scout" else "gardener"))
        reqs.zip(uuids).zipWithIndex.foreach { case ((p, u), i) => s.plant(p, u, 1000L + i) }
        // Bounded, ordered dequeue: (plantedAt, uuid) — plantedAt is distinct per creation.
        // limit < m exercises PARTIAL dispatch; limit >= m exercises FULL dispatch.
        val dispatchedCount = math.min(limit, m)
        val jobs = s.takeWork(forest, limit, 2000L)
        val takeOk = jobs.map(_.uuid) == uuids.take(dispatchedCount) &&
          jobs.forall(_.attempt == 1L) &&
          jobs.zip(uuids.take(dispatchedCount)).forall { case (j, u) =>
            j.conversationId == Creation.canonicalId(u) && j.plantedAt == 1000L + uuids.indexOf(u)
          }
        // Invalid limits are caller errors on BOTH interpreters.
        val limitOk = throws[ReadRequestError](s.takeWork(forest, 0, 2000L)) &&
          throws[ReadRequestError](s.takeWork(forest, Creation.MaxTakeBatch + 1, 2000L)) &&
          throws[ReadRequestError](s.abandoned(forest, 2000L, 0))
        // Pending is unclaimable by anyone and leaves no public trace (no audit for a refusal).
        val pendingOk = uuids.forall(u => s.lookup(ana, Creation.canonicalId(u)).isEmpty) &&
          s.submit(Command(forest, ben, CommandId(s"law3-claim0-$n"),
            Creation.canonicalId(uuids(0)), Intent.Claim(0))).reply == Reply.Unavailable &&
          s.head(forest) == 0L && s.journal(forest).isEmpty &&
          s.audit(forest).map(_.outcomeKind) == List.fill(m)(CreationAudit.Planted)
        // READ-ONLY recovery: repeated lookups return the SAME dispatched-pending jobs with the
        // ALREADY-ASSIGNED tokens, age-ordered (all dispatched at 2000 => uuid tie-break); queued
        // jobs never appear; a too-early threshold excludes everything; nothing changes.
        val found1 = s.abandoned(forest, 2000L, Creation.MaxTakeBatch)
        val found2 = s.abandoned(forest, 2000L, Creation.MaxTakeBatch)
        val abandonedOk = found1 == found2 &&
          found1.map(_.uuid) == uuids.take(dispatchedCount) &&
          found1.forall(_.attempt == 1L) &&
          s.abandoned(forest, 1999L, Creation.MaxTakeBatch).isEmpty &&
          s.head(forest) == 0L && s.journal(forest).isEmpty &&
          s.audit(forest).length == m &&
          uuids.forall(u => s.reconcile(forest, u).forall(_.phase == CreationPhase.Pending))
        // CAS settle: exactly one effect per dispatch; duplicates/stale are Stale; unknown is Unknown.
        val settledOk = uuids.take(dispatchedCount).zipWithIndex.forall { case (u, i) =>
          val phase = outcomes(i) match
            case "confirmed" => CreationPhase.Confirmed
            case "failed"    => CreationPhase.Failed
            case _           => CreationPhase.Uncertain
          val reason = s"law3-$i"
          val outcome: SettleOutcome = phase match
            case CreationPhase.Confirmed => SettleOutcome.Confirmed
            case CreationPhase.Failed    => SettleOutcome.Failed(reason)
            case _                       => SettleOutcome.Uncertain(reason)
          val first = s.settle(forest, u, 1L, outcome, 3000L)
          first == (SettleReply.Settled(phase): SettleReply) &&
            s.settle(forest, u, 1L, outcome, 4000L) == (SettleReply.Stale: SettleReply) &&
            s.settle(forest, u, 2L, outcome, 4000L) == (SettleReply.Stale: SettleReply)
        } &&
          s.settle(forest, lawUuid(15, n, h), 1L, SettleOutcome.Confirmed, 4000L) == (SettleReply.Unknown: SettleReply)
        // Confirmed: the conversation exists exactly once, born EXCLUSIVELY claimed by its
        // persisted ORIGINAL requester (ana) at rev 1 (decision 2); terminal phases are NEVER
        // claimable and never public. M3-J-R5: the create-journal pin is PER-ID (exactly one
        // `create` row for THIS conversation) PLUS the correct GLOBAL count (confirmedUuids.length
        // rows in total). The earlier `count(_.op == "create") == 1` sat inside the forall and
        // was simply wrong whenever MULTIPLE creations confirmed (the global count is then > 1).
        val confirmedUuids = uuids.take(dispatchedCount).zip(outcomes).filter(_._2 == "confirmed").map(_._1)
        val confirmedOk = confirmedUuids.forall { u =>
          val cid = Creation.canonicalId(u)
          s.lookup(ana, cid).exists(c =>
            c.status == ConversationStatus.Growing &&
            c.ownership == (Ownership.Owned(ana): Ownership) &&
            c.claimRev == CreationAutoClaim.ClaimedRev) &&
            s.resolve(ana, forest, NodeId(cid.value)) ==
              (ResolveResult.Resolved(cid, CreationAutoClaim.ClaimedRev, Ownership.Owned(ana),
                ConversationStatus.Growing): ResolveResult) &&
            s.journal(forest).count(j => j.op == "create" && j.conversationId == cid) == 1 &&
            // the single create row carries the decision-2 auto-claim: rev 0 -> 1, owner ana
            s.journal(forest).exists(j => j.op == "create" && j.conversationId == cid &&
              j.revBefore == CreationAutoClaim.BaselineRev &&
              j.revAfter == CreationAutoClaim.ClaimedRev &&
              j.ownerAfter == Some(ana))
        } &&
          s.journal(forest).count(_.op == "create") == confirmedUuids.length.toLong &&
          s.head(forest) == confirmedUuids.length.toLong
        val terminalOk = uuids.take(dispatchedCount).zipWithIndex
          .filter { case (_, i) => outcomes(i) != "confirmed" }
          .forall { case (u, i) =>
            val cid = Creation.canonicalId(u)
            s.lookup(ana, cid).isEmpty &&
              s.submit(Command(forest, ben, CommandId(s"law3-claimT-$i"), cid,
                Intent.Claim(0))).reply == Reply.Unavailable
          }
        // Terminal reasons live on the REQUESTER's status (author-only), never on reads.
        val reasonOk = uuids.take(dispatchedCount).zip(outcomes).forall { case (u, o) =>
          val i = uuids.indexOf(u)
          val st = s.status(ana, forest, CommandId(s"law3-c$i-$n"))
          o match
            case "confirmed" => st.exists(_.phase == CreationPhase.Confirmed)
            case "failed"    => st.exists(v => v.phase == CreationPhase.Failed && v.reason == Some(s"law3-$i"))
            case _           => st.exists(v => v.phase == CreationPhase.Uncertain && v.reason == Some(s"law3-$i"))
        }
        // The settle audit trail: m planted rows, then one settle row per dispatched job in order.
        // Decision 2: the ONE `confirmed` audit row reflects 0 -> 1; every OTHER row
        // (planted/failed/uncertain) stays 0 -> 0, and NO synthetic claim audit exists.
        val auditOk = s.audit(forest).map(_.outcomeKind) ==
          List.fill(m)(CreationAudit.Planted) ++ uuids.take(dispatchedCount).map { u =>
            CreationPhase.wireKey(outcomes(uuids.indexOf(u)) match
              case "confirmed" => CreationPhase.Confirmed
              case "failed"    => CreationPhase.Failed
              case _           => CreationPhase.Uncertain)
          } &&
          s.audit(forest).forall(a =>
            if a.outcomeKind == CreationAudit.Confirmed then
              a.revBefore == CreationAutoClaim.BaselineRev &&
              a.revAfter == CreationAutoClaim.ClaimedRev
            else a.revBefore == 0L && a.revAfter == 0L) &&
          s.audit(forest).forall(_.outcomeKind != "claimed")
        // Queued (never-dispatched) jobs stay recoverable: they are still dispatchable afterwards.
        val queuedOk = uuids.drop(dispatchedCount).forall(u =>
          s.reconcile(forest, u).exists(_.phase == CreationPhase.Pending)) &&
          (if dispatchedCount < m then
             s.takeWork(forest, 8, 5000L).map(_.uuid) == uuids.drop(dispatchedCount)
           else true)
        // Decision-2 lifecycle on the first confirmed creation: the creator owns at rev 1;
        // non-owner claim/release are denied; the owner's re-claim is Unchanged; EXPLICIT owner
        // release (rev 2) lets the TEAMMATE claim by the NORMAL rules (rev 3); and NO replay
        // (duplicate settle / plant replay) ever re-claims after the release or the later claim.
        val lifecycleOk = confirmedUuids.headOption.forall { u =>
          val cid = Creation.canonicalId(u)
          val i = uuids.indexOf(u)
          val nonOwnerDenials =
            s.submit(Command(forest, ben, CommandId(s"law3-claimC-$n"), cid,
              Intent.Claim(CreationAutoClaim.ClaimedRev))).reply ==
              (Reply.AlreadyClaimed(ana, CreationAutoClaim.ClaimedRev): Reply) &&
            s.submit(Command(forest, ben, CommandId(s"law3-relN-$n"), cid,
              Intent.Release(CreationAutoClaim.ClaimedRev))).reply ==
              (Reply.NotOwner(CreationAutoClaim.ClaimedRev): Reply) &&
            s.submit(Command(forest, ana, CommandId(s"law3-claimO-$n"), cid,
              Intent.Claim(CreationAutoClaim.ClaimedRev))).reply ==
              (Reply.Unchanged(CreationAutoClaim.ClaimedRev): Reply)
          val releaseThenTeammate =
            s.submit(Command(forest, ana, CommandId(s"law3-relO-$n"), cid,
              Intent.Release(CreationAutoClaim.ClaimedRev))).reply ==
              (Reply.Released(CreationAutoClaim.ClaimedRev + 1): Reply) &&
            s.submit(Command(forest, ben, CommandId(s"law3-claimT2-$n"), cid,
              Intent.Claim(CreationAutoClaim.ClaimedRev + 1))).reply ==
              (Reply.Claimed(CreationAutoClaim.ClaimedRev + 2): Reply)
          // NO RE-CLAIM ON REPLAY: the delayed/duplicate settle of the ORIGINAL dispatch (the
          // already-assigned attempt token) is Stale after the release (rev 2) and the
          // teammate's claim (rev 3); the plant replay returns the recorded view and touches
          // nothing — the owner is never reverted to the creator.
          val noReclaim =
            s.settle(forest, u, 1L, SettleOutcome.Confirmed, 9000L) == (SettleReply.Stale: SettleReply) &&
            s.plant(plantReq(ana, s"law3-c$i-$n", oak,
              if i % 2 == 0 then "scout" else "gardener"), u, 9500L).replayed &&
            s.lookup(ben, cid).exists(c =>
              c.ownership == (Ownership.Owned(ben): Ownership) &&
              c.claimRev == CreationAutoClaim.ClaimedRev + 2)
          nonOwnerDenials && releaseThenTeammate && noReclaim
        }
        // Unrelated seed state is untouched by the whole dispatch/recovery cycle.
        val unrelatedOk = s.lookup(ana, SyntheticSeed.targetConv).exists(c =>
          c.claimRev == SyntheticSeed.targetRev && c.ownership == (Ownership.Unowned: Ownership))
        Prop.propBoolean(stages(label, "propDispatchRecovery", n)(
          "take" -> takeOk, "limit" -> limitOk, "pending" -> pendingOk, "abandoned" -> abandonedOk,
          "settled" -> settledOk, "confirmed" -> confirmedOk, "terminal" -> terminalOk,
          "reason" -> reasonOk, "audit" -> auditOk, "queued" -> queuedOk, "lifecycle" -> lifecycleOk,
          "unrelated" -> unrelatedOk))
      finally
        s.close()
    }

  // ---- law 4: observer-first AND response-first — one authorized root, no second head ----

  /**
   * The SAME staged observer data (canonical create event + children) delivered BEFORE
   * confirmation (observer-first: staged rows stay private until the V7 confirm hook projects
   * them) or AFTER confirmation (response-first: the batch materializes normally) yields the
   * IDENTICAL authorized outcome: one conversation (canonical id, born EXCLUSIVELY claimed by
   * its persisted ORIGINAL requester at rev 1 — decision 2 [M5-DEMO-CREATOR-20261224-0859]:
   * ONE `confirmed` audit 0 -> 1, the single `create` journal rev 0 -> 1 owner_after = creator,
   * same single head bump/notify; no intermediate unclaimed row, no synthetic claim
   * submission), the root AND every child visible with backfilled history, the journal carrying
   * exactly one `ingest` row and exactly one `create` row (never a second head/claim revision
   * for staging), a duplicate settle Stale, a redelivered batch inert, and a late batch that
   * still never claims or overwrites the auto-claim. The pending reservation itself is never
   * disclosed by the journal hint.
   */
  private def propConfirmProjection(makeStore: () => M3Store, label: String): Prop =
    Prop.forAllNoShrink(
      for
        n <- genN
        h <- Gen.choose(0, 4095)
        mode <- Gen.oneOf("observerFirst", "responseFirst")
        children <- Gen.choose(1, 2)
      yield (n, h, mode, children)
    ) { case (n, h, mode, children) =>
      diagProgress(label, "propConfirmProjection", n)
      val s = makeStore()
      try
        val uuid = lawUuid(0, n, h)
        val cid = Creation.canonicalId(uuid)
        val conv = ConversationId(cid.value)
        val root = NodeId(cid.value)
        val plant = s.plant(plantReq(ana, s"law4-p-$n", oak, "scout"), uuid, 1000L)
        val plantedOk = plant.view.exists(_.phase == CreationPhase.Pending)
        val staged = createEv(s"law4-root-$n", root, T0 + 1000, uuid, "oak") ::
          (1 to children).map(c =>
            activityEv(s"law4-child$c-$n", lawSession(n, 10 + c), T0 + 1000.0 + c, parent = Some(root))).toList
        val observerFirst = mode == "observerFirst"
        // Stage the observer data BEFORE confirmation (observer-first) or AFTER (response-first).
        val stagedOk =
          if observerFirst then
            // Pending reservation: staged rows exist but NOTHING is public and the hint stays blind.
            val privateOk = s.accept(forest, staged).isRight &&
              s.ingestEvent(forest, EventId(s"law4-root-$n")).isDefined &&
              s.lookup(ana, conv).isEmpty &&
              !s.window(ana, forest, WindowRequest(anchor = None, after = 100))
                .nodes.exists(nd => nd.id == root || nd.id == lawSession(n, 11)) &&
              s.journal(forest).map(_.conversationId) == List(ConversationId("")) &&
              s.journal(forest).map(_.op) == List("ingest") &&
              s.head(forest) == 1L
            // Confirmation now: the V7 hook projects the staged data WITHOUT a second head.
            val settleRes = s.takeWork(forest, 8, 2000L).map(_.uuid) == List(uuid) &&
              s.settle(forest, uuid, 1L, SettleOutcome.Confirmed, 5000L) ==
                (SettleReply.Settled(CreationPhase.Confirmed): SettleReply) &&
              s.settle(forest, uuid, 1L, SettleOutcome.Confirmed, 6000L) == (SettleReply.Stale: SettleReply)
            privateOk && settleRes
          else
            // Response-first: the worker effect completes BEFORE any observer data lands.
            val pre = s.takeWork(forest, 8, 1500L).map(_.uuid) == List(uuid) &&
              s.settle(forest, uuid, 1L, SettleOutcome.Confirmed, 2000L) ==
                (SettleReply.Settled(CreationPhase.Confirmed): SettleReply) &&
              s.settle(forest, uuid, 1L, SettleOutcome.Confirmed, 2500L) == (SettleReply.Stale: SettleReply)
            pre && s.accept(forest, staged).isRight
        // The ONE authorized outcome, identical in both delivery orders.
        val expectedOps = if observerFirst then List("ingest", "create") else List("create", "ingest")
        val outcomeOk = s.lookup(ana, conv).exists(c =>
            c.status == ConversationStatus.Growing &&
            c.ownership == (Ownership.Owned(ana): Ownership) &&
            c.claimRev == CreationAutoClaim.ClaimedRev) &&
          s.resolve(ana, forest, root) ==
            (ResolveResult.Resolved(conv, CreationAutoClaim.ClaimedRev, Ownership.Owned(ana),
              ConversationStatus.Growing): ResolveResult) &&
          s.journal(forest).map(_.op) == expectedOps &&
          // the single create row carries the decision-2 auto-claim: rev 0 -> 1, owner ana
          s.journal(forest).exists(j => j.op == "create" &&
            j.revBefore == CreationAutoClaim.BaselineRev &&
            j.revAfter == CreationAutoClaim.ClaimedRev &&
            j.ownerAfter == Some(ana)) &&
          s.head(forest) == 2L &&
          s.audit(forest).map(_.outcomeKind) == List(CreationAudit.Planted, CreationAudit.Confirmed) &&
          // the ONE confirmed audit reflects 0 -> 1; no synthetic claim audit exists
          s.audit(forest).find(_.outcomeKind == CreationAudit.Confirmed).exists(a =>
            a.revBefore == CreationAutoClaim.BaselineRev &&
            a.revAfter == CreationAutoClaim.ClaimedRev) &&
          s.audit(forest).forall(_.outcomeKind != "claimed") &&
          s.window(ana, forest, WindowRequest(anchor = None, after = 100)).nodes.exists(_.id == root) &&
          (1 to children).forall(c =>
            s.window(ana, forest, WindowRequest(anchor = None, after = 100))
              .nodes.exists(_.id == lawSession(n, 10 + c))) &&
          s.readHistory(ana, forest, root, None, 50).events.nonEmpty &&
          (1 to children).forall(c =>
            s.readHistory(ana, forest, lawSession(n, 10 + c), None, 50).events.nonEmpty)
        // Redelivery of the staged batch is inert (one row per event; no second head).
        val redeliveryOk = s.accept(forest, staged).isRight &&
          s.head(forest) == 2L && s.journal(forest).map(_.op) == expectedOps
        // A LATE observer batch merges normally and still NEVER claims or overwrites the
        // decision-2 auto-claim (owner ana, rev 1 preserved).
        val lateOk = s.accept(forest, List(activityEv(s"law4-late-$n", lawSession(n, 11),
          T0 + 1002.0, state = Some(RunState.Waiting)))).isRight &&
          s.head(forest) == 3L &&
          s.lookup(ana, conv).exists(c =>
            c.claimRev == CreationAutoClaim.ClaimedRev &&
            c.ownership == (Ownership.Owned(ana): Ownership)) &&
          s.journal(forest).count(_.op == "create") == 1
        Prop.propBoolean(stages(label, "propConfirmProjection", n)(
          "planted" -> plantedOk, "staged" -> stagedOk, "outcome" -> outcomeOk,
          "redelivery" -> redeliveryOk, "late" -> lateOk))
      finally
        s.close()
    }

  // ---- law 5: atomic invalid/cycle conflicts, replay enrichment, duplicates, clocks ------

  /**
   * An invalid event ANYWHERE fails the WHOLE batch atomically (nothing persisted, no head
   * move); a parent cycle is refused atomically at the closing event in either order; an exact
   * duplicate is a true no-op; a replay enrichment updates ONE row (source filled, transcript
   * input filled, FIRST labels win, source revision bumps; a differing source later conflicts);
   * field clocks follow (time, then code-point key) precedence: a later clock wins over an
   * earlier one in EITHER arrival order, an exact tie is decided by the event id, and
   * coordination replaces the clock set under its "z:" key (beating a plain activity on a tie).
   */
  private def propIngestAtomicity(makeStore: () => M3Store, label: String): Prop =
    Prop.forAllNoShrink(
      for
        n <- genN
        h <- Gen.choose(0, 4095)
        scenario <- Gen.oneOf("invalid", "cycle", "duplicate", "enrich", "clockLate", "clockTie", "coordTie")
        flip <- Gen.oneOf(true, false)
      yield (n, h, scenario, flip)
    ) { case (n, h, scenario, flip) =>
      diagProgress(label, "propIngestAtomicity", n, s"scenario=$scenario")
      val s = makeStore()
      try
        val headBefore = s.head(forest)
        scenario match
          case "invalid" =>
            // A history label on `create` is invalid (LabelKind); the WHOLE batch is atomic.
            val good = createEv(s"law5-ok-$n", NodeId(s"canvas:${lawUuid(1, n, h)}"), T0 + 1,
              lawUuid(1, n, h), "oak")
            val bad = ev(s"law5-bad-$n", lawSession(n, 2), T0, EventKind.Create,
              EventData.fields(FieldsData(), HistoryLabels(activitySummary = Some("x"))))
            val batch = if flip then List(bad, good) else List(good, bad)
            val badIdx = if flip then 0 else 1
            val res = s.accept(forest, batch)
            Prop.propBoolean(
              res == (Left(IngestError.Invalid(badIdx, InvalidReason.LabelKind)): Either[IngestError, IngestResult]) &&
              s.ingestEvent(forest, EventId(s"law5-ok-$n")).isEmpty &&
              s.ingestNode(forest, lawSession(n, 1)).isEmpty &&
              s.head(forest) == headBefore && s.journal(forest).isEmpty)
          case "cycle" =>
            // x -> y -> x: the cycle closes at the SECOND event in either order (overlay walk).
            val x = lawSession(n, 1)
            val y = lawSession(n, 2)
            val ex = activityEv(s"law5-x-$n", x, T0 + 1, parent = Some(y))
            val ey = activityEv(s"law5-y-$n", y, T0 + 2, parent = Some(x))
            val batch = if flip then List(ey, ex) else List(ex, ey)
            val closing = if flip then ex else ey
            val res = s.accept(forest, batch)
            Prop.propBoolean(
              res == (Left(IngestError.ParentCycle(1, closing.id, closing.node)): Either[IngestError, IngestResult]) &&
              s.ingestEvent(forest, closing.id).isEmpty &&
              s.ingestNode(forest, x).isEmpty && s.ingestNode(forest, y).isEmpty &&
              s.head(forest) == headBefore)
          case "duplicate" =>
            // An exact duplicate batch carries empty result lists: NOTHING advances.
            val batch = List(createEv(s"law5-dup-$n", NodeId(s"canvas:${lawUuid(1, n, h)}"), T0 + 10,
              lawUuid(1, n, h), "oak"))
            val first = s.accept(forest, batch)
            val headAfterFirst = s.head(forest)
            val again = s.accept(forest, batch)
            Prop.propBoolean(first.isRight && again.isRight &&
              headAfterFirst == headBefore + 1 && s.head(forest) == headAfterFirst &&
              s.journal(forest).map(_.op) == List("ingest") &&
              s.ingestEvent(forest, EventId(s"law5-dup-$n")).isDefined &&
              sourceRevision(s, forest) == 0L)
          case "enrich" =>
            // One row per event: source/transcript filled, FIRST labels win, revision bumps;
            // a differing source on a later replay is an atomic conflict.
            val node = lawSession(n, 1)
            val eid = EventId(s"law5-enr-$n")
            val first = ev(s"law5-enr-$n", node, T0 + 5, EventKind.ToolError,
              EventData.fields(FieldsData(), HistoryLabels(activitySummary = Some("first"))),
              transcript = Some(Transcript("a" * 64, "Bash", "", "out", Nil, isCommand = false)))
            val ok1 = s.accept(forest, List(first)).isRight &&
              sourceRevision(s, forest) == 0L
            val again = ev(s"law5-enr-$n", node, T0 + 5, EventKind.ToolError,
              EventData.fields(FieldsData(), HistoryLabels(
                activitySummary = Some("second"), toolLabel = Some("Read"))),
              source = Some(SourceRef.Call(CallScope.Tool, "b" * 64, None)),
              transcript = Some(Transcript("a" * 64, "Bash", "in", "out", Nil, isCommand = false)))
            val ok2 = s.accept(forest, List(again)).isRight &&
              sourceRevision(s, forest) == 1L
            val stored = s.ingestEvent(forest, eid)
            val mergedOk = stored.exists { e =>
              e.source.isDefined && e.transcript.exists(_.input == "in") &&
              (e.data match
                case EventData.Fields(_, labels) =>
                  labels.activitySummary == Some("first") && labels.toolLabel == Some("Read")
                case _ => false)
            } &&
              s.ingestNode(forest, node).map(_.born) == Some(T0 + 5)
            val conflict = ev(s"law5-enr-$n", node, T0 + 5, EventKind.ToolError,
              EventData.fields(FieldsData(), HistoryLabels(
                activitySummary = Some("first"), toolLabel = Some("Read"))),
              source = Some(SourceRef.Call(CallScope.Tool, "c" * 64, None)))
            val conflictOk =
              s.accept(forest, List(conflict)) ==
                (Left(IngestError.SourceConflict(0, eid)): Either[IngestError, IngestResult]) &&
              sourceRevision(s, forest) == 1L
            Prop.propBoolean(ok1 && ok2 && mergedOk && conflictOk)
          case "clockLate" =>
            // The LATER clock wins regardless of arrival order; born is the MIN source time.
            val node = lawSession(n, 1)
            val older = activityEv(s"law5-b-$n", node, T0 + 10, state = Some(RunState.Running))
            val newer = activityEv(s"law5-a-$n", node, T0 + 20, state = Some(RunState.Paused))
            val batch = if flip then List(newer, older) else List(older, newer)
            val ok = s.accept(forest, batch).isRight
            val clock = s.ingestNode(forest, node).flatMap(_.fields.get(FieldKey.State))
            Prop.propBoolean(ok &&
              clock.exists(c => c.t == T0 + 20 && c.clockKey == s"law5-a-$n" &&
                c.value == (FieldValue.Text("paused"): FieldValue)) &&
              s.ingestNode(forest, node).map(_.born) == Some(T0 + 10))
          case "clockTie" =>
            // Exact time tie: the code-point-HIGHER event id decides, in BOTH batch orders.
            val node = lawSession(n, 1)
            val x = activityEv(s"law5-x-$n", node, T0 + 7, state = Some(RunState.Running))
            val y = activityEv(s"law5-y-$n", node, T0 + 7, state = Some(RunState.Paused))
            val batch = if flip then List(y, x) else List(x, y)
            val ok = s.accept(forest, batch).isRight
            val clock = s.ingestNode(forest, node).flatMap(_.fields.get(FieldKey.State))
            Prop.propBoolean(ok &&
              clock.exists(c => c.t == T0 + 7 && c.clockKey == s"law5-y-$n" &&
                c.value == (FieldValue.Text("paused"): FieldValue)))
          case _ =>
            // Coordination replaces the clock set under its "z:" key: structured coordination
            // beats a plain tool activity on an exact time tie (in BOTH batch orders).
            val node = lawSession(n, 1)
            val plain = ev(s"law5-p-$n", node, T0 + 9, EventKind.Activity,
              EventData.fields(FieldsData(activity = Some(RunActivity.Thinking))))
            val coord = ev(s"law5-q-$n", node, T0 + 9, EventKind.Coordination,
              EventData.Coordination(CoordOperation.Wait, "law-sub", CoordPhase.InProgress))
            val batch = if flip then List(coord, plain) else List(plain, coord)
            val ok = s.accept(forest, batch).isRight
            val clock = s.ingestNode(forest, node).flatMap(_.fields.get(FieldKey.Activity))
            Prop.propBoolean(ok &&
              clock.exists(c => c.t == T0 + 9 && c.clockKey == s"z:law5-q-$n" &&
                c.value == (FieldValue.Text("subagent wait"): FieldValue)))
      finally
        s.close()
    }

  // ---- law 6: telemetry archive/reactivate, hidden/no stale reads, owner+rev, unrelated ---

  /**
   * A validated legacy canvas root materializes (rev 0, unowned) and is claimable like any
   * conversation. A telemetry ARCHIVE hides the root AND its subtree from every read (window,
   * resolve, history) and refuses claims while hidden; a later REACTIVATE restores visibility
   * with the owner and revision PRESERVED untouched by telemetry. Telemetry never touches claim
   * state, receipts or command audit; unrelated seed state is untouched; the journal carries
   * exactly one row per changed batch and the head equals the journal length.
   */
  private def propArchiveLifecycle(makeStore: () => M3Store, label: String): Prop =
    Prop.forAllNoShrink(
      for
        n <- genN
        h <- Gen.choose(0, 4095)
        claimFirst <- Gen.oneOf(true, false)
        withChild <- Gen.oneOf(true, false)
        reactivate <- Gen.oneOf(true, false)
      yield (n, h, claimFirst, withChild, reactivate)
    ) { case (n, h, claimFirst, withChild, reactivate) =>
      diagProgress(label, "propArchiveLifecycle", n)
      val s = makeStore()
      try
        val uuid = lawUuid(0, n, h)
        val conv = ConversationId(s"canvas:$uuid")
        val root = NodeId(s"canvas:$uuid")
        val child = lawSession(n, 1)
        // Materialize the legacy root (state=failed: the M1 Failed-only eligibility path).
        val materialize = createEv(s"law6-root-$n", root, T0 + 1000, uuid, "oak",
          state = Some(RunState.Failed)) ::
          (if withChild then List(activityEv(s"law6-child-$n", child, T0 + 1001, parent = Some(root)))
           else Nil)
        val ok1 = s.accept(forest, materialize).isRight &&
          s.lookup(ana, conv).exists(c =>
            c.claimRev == 0L && c.ownership == (Ownership.Unowned: Ownership))
        // Claim FIRST so the rev/owner invariance is observable across the archive cycle.
        val claimedRev = if claimFirst then 1L else 0L
        val claimedOwner = if claimFirst then Ownership.Owned(ana) else Ownership.Unowned
        val ok2 =
          if !claimFirst then true
          else
            s.submit(Command(forest, ana, CommandId(s"law6-claim-$n"), conv,
              Intent.Claim(0))).reply == (Reply.Claimed(1): Reply)
        // Archive: managed record + subtree hidden from EVERY read; claims refused while hidden.
        val ok3 = s.accept(forest, List(ev(s"law6-arch-$n", root, T0 + 1100, EventKind.Metadata,
          EventData.fields(FieldsData(archived = Some(true)))))).isRight &&
          s.ingestManaged(forest, ConversationId(uuid)).exists(_.action == ManagedAction.Archive) &&
          !s.window(ana, forest, WindowRequest(anchor = None, after = 100))
            .nodes.exists(nd => nd.id == root || (withChild && nd.id == child)) &&
          s.resolve(ana, forest, root) == (ResolveResult.Unavailable: ResolveResult) &&
          (if withChild then s.resolve(ana, forest, child) == (ResolveResult.Unavailable: ResolveResult)
           else true) &&
          s.readHistory(ana, forest, root, None, 10).events.isEmpty &&
          s.submit(Command(forest, ben, CommandId(s"law6-claimH-$n"), conv,
            Intent.Claim(0))).reply == (Reply.Unavailable: Reply)
        // Reactivate (later clock wins): visible again; owner + revision PRESERVED.
        val ok4 =
          if !reactivate then
            !s.window(ana, forest, WindowRequest(anchor = None, after = 100))
              .nodes.exists(_.id == root)
          else
            s.accept(forest, List(ev(s"law6-react-$n", root, T0 + 1110, EventKind.Metadata,
              EventData.fields(FieldsData(archived = Some(false)))))).isRight &&
              s.window(ana, forest, WindowRequest(anchor = None, after = 100))
                .nodes.exists(_.id == root) &&
              (if withChild then
                 s.window(ana, forest, WindowRequest(anchor = None, after = 100))
                   .nodes.exists(_.id == child)
               else true)
        // Telemetry invariance: claim state, receipts and command audit untouched by ALL batches.
        // (While archived the conversation is HIDDEN: lookup fails closed; the preservation is
        // observable only AFTER restore. The hidden claim attempt above is AUDITED as a decided
        // refusal, so the audit count includes it.)
        val visible = reactivate
        val ok5 =
          (if visible then
             s.lookup(ana, conv).exists(c =>
               c.claimRev == claimedRev && c.ownership == (claimedOwner: Ownership))
           else s.lookup(ana, conv).isEmpty) &&
          s.audit(forest).length == (if claimFirst then 1 else 0) + 1 &&
          s.receipt(ana, CommandId(s"law6-none-$n")).isEmpty
        // Journal/head: exactly one row per changed batch; head == journal length; unrelated state
        // (the seed target conversation) is untouched.
        val opsAfter = s.journal(forest).map(_.op)
        val ok6 = opsAfter.count(_ == "ingest") == 2 + (if reactivate then 1 else 0) &&
          opsAfter.count(_ == "claim") == (if claimFirst then 1 else 0) &&
          s.head(forest) == opsAfter.length.toLong &&
          s.lookup(ana, SyntheticSeed.targetConv).exists(c =>
            c.claimRev == SyntheticSeed.targetRev && c.ownership == (Ownership.Unowned: Ownership))
        Prop.propBoolean(stages(label, "propArchiveLifecycle", n)(
          "ok1" -> ok1, "ok2" -> ok2, "ok3" -> ok3, "ok4" -> ok4, "ok5" -> ok5, "ok6" -> ok6))
      finally
        s.close()
    }

  // ---- law 7: scoped fail-closed reads + V7 reservation collision coverage ---------------

  /**
   * An unserviceable forest scope is refused with NOTHING persisted and the read hooks answer
   * None (never partial/foreign data); an unmapped workspace stays stored-only (rows safe, no
   * legacy conversation, never claimable); a reserved UUID is TAKEN by staged ingest state even
   * HISTORY-ONLY (a diagnostic event, a stored node record or a managed record) — the plant is
   * rejected BEFORE any reservation (no refusal receipt, no audit side effects), grants/owner
   * untouched, and an untouched uuid still plants fine.
   */
  private def propIngestScope(makeStore: () => M3Store, label: String): Prop =
    Prop.forAllNoShrink(
      for
        n <- genN
        h <- Gen.choose(0, 4095)
        kind <- Gen.oneOf("unknownForest", "unmappedWs", "stagedHistory", "stagedNode", "stagedManaged", "uuidReuse")
      yield (n, h, kind)
    ) { case (n, h, kind) =>
      diagProgress(label, "propIngestScope", n, s"kind=$kind")
      val s = makeStore()
      try
        val headBefore = s.head(forest)
        kind match
          case "unknownForest" =>
            val batch = List(createEv(s"law7-scope-$n", NodeId(s"canvas:${lawUuid(1, n, h)}"), T0 + 10,
              lawUuid(1, n, h), "oak"))
            val refused = s.accept(otherForest, batch)
            Prop.propBoolean(
              refused == (Left(IngestError.UnavailableScope): Either[IngestError, IngestResult]) &&
              s.ingestEvent(forest, EventId(s"law7-scope-$n")).isEmpty &&
              s.ingestNode(forest, lawSession(n, 1)).isEmpty &&
              s.ingestEvent(otherForest, EventId(s"law7-scope-$n")).isEmpty &&
              s.ingestNode(otherForest, lawSession(n, 1)).isEmpty &&
              s.ingestManaged(otherForest, ConversationId(lawUuid(1, n, h))).isEmpty &&
              s.head(forest) == headBefore && s.journal(forest).isEmpty)
          case "unmappedWs" =>
            // An unmapped workspace: rows stored safely, NO legacy conversation, never claimable.
            val node = NodeId(s"canvas:${lawUuid(1, n, h)}")
            val ok = s.accept(forest, List(
              createEv(s"law7-un-$n", node, T0 + 10, lawUuid(1, n, h), "/synthetic/pine"))).isRight &&
              s.ingestEvent(forest, EventId(s"law7-un-$n")).isDefined &&
              s.ingestNode(forest, node).isDefined &&
              s.lookup(ana, ConversationId(s"canvas:${lawUuid(1, n, h)}")).isEmpty &&
              !s.window(ana, forest, WindowRequest(anchor = None, after = 100))
                .nodes.exists(_.id == node) &&
              s.submit(Command(forest, ana, CommandId(s"law7-unclaim-$n"),
                ConversationId(s"canvas:${lawUuid(1, n, h)}"),
                Intent.Claim(0))).reply == (Reply.Unavailable: Reply)
            Prop.propBoolean(ok)
          case "stagedHistory" =>
            // HISTORY-ONLY staged state TAKES the uuid: the plant is rejected pre-reservation.
            val uuid = lawUuid(1, n, h)
            val staged = s.accept(forest, List(ev(s"law7-hist-$n", NodeId(s"canvas:$uuid"), T0,
              EventKind.Diagnostic, EventData.DiagnosticFailureOnly(FailureCode.Connection.text))))
            // The staged batch itself advanced the head once (it persisted); nothing else may.
            val headAfterStaged = s.head(forest)
            val conflict = throws[CreationUuidConflict](
              s.plant(plantReq(ana, s"law7-ph-$n", oak, "scout"), uuid, 1000L))
            val cleanOk = s.audit(forest).map(_.outcomeKind).count(_ == CreationAudit.Refused) == 0 &&
              s.reconcile(forest, uuid).isEmpty &&
              s.head(forest) == headAfterStaged &&
              s.lookup(ana, ConversationId(s"canvas:$uuid")).isEmpty
            // Grants/owner untouched: an UNTOUCHED uuid still plants.
            val fresh = s.plant(plantReq(ana, s"law7-ok-$n", oak, "scout"), lawUuid(2, n, h), 2000L)
            Prop.propBoolean(staged.isRight && conflict && cleanOk &&
              fresh.view.exists(_.phase == CreationPhase.Pending) &&
              s.audit(forest).map(_.outcomeKind) == List(CreationAudit.Planted))
          case "stagedNode" =>
            // A stored-only node record (unmapped workspace) TAKES the uuid too.
            val uuid = lawUuid(1, n, h)
            val staged = s.accept(forest, List(
              createEv(s"law7-node-$n", NodeId(s"canvas:$uuid"), T0 + 1, uuid, "/synthetic/pine")))
            val headAfterStaged = s.head(forest)
            val conflict = throws[CreationUuidConflict](
              s.plant(plantReq(ana, s"law7-pn-$n", oak, "scout"), uuid, 1000L))
            Prop.propBoolean(staged.isRight && conflict &&
              s.reconcile(forest, uuid).isEmpty &&
              s.head(forest) == headAfterStaged)
          case "stagedManaged" =>
            // A managed record (archive) on a canvas TAKES the uuid too.
            val uuid = lawUuid(1, n, h)
            val root = NodeId(s"canvas:$uuid")
            val staged = s.accept(forest, List(
              createEv(s"law7-man-$n", root, T0 + 1, uuid, "/synthetic/pine"),
              ev(s"law7-manA-$n", root, T0 + 2, EventKind.Metadata,
                EventData.fields(FieldsData(archived = Some(true))))))
            val headAfterStaged = s.head(forest)
            val conflict = throws[CreationUuidConflict](
              s.plant(plantReq(ana, s"law7-pm-$n", oak, "scout"), uuid, 1000L))
            Prop.propBoolean(staged.isRight && conflict &&
              s.ingestManaged(forest, ConversationId(uuid)).isDefined &&
              s.reconcile(forest, uuid).isEmpty &&
              s.head(forest) == headAfterStaged)
          case _ =>
            // A reserved UUID is never re-minted: a second creation under a NEW command id is a
            // conflict; the reservation itself stays Pending and untouched.
            val uuid = lawUuid(1, n, h)
            val first = s.plant(plantReq(ana, s"law7-pr1-$n", oak, "scout"), uuid, 1000L)
            val conflict = throws[CreationUuidConflict](
              s.plant(plantReq(ana, s"law7-pr2-$n", oak, "scout"), uuid, 2000L))
            Prop.propBoolean(first.view.exists(_.phase == CreationPhase.Pending) && conflict &&
              s.status(ana, forest, CommandId(s"law7-pr2-$n")).isEmpty &&
              s.reconcile(forest, uuid).exists(_.phase == CreationPhase.Pending) &&
              s.audit(forest).map(_.outcomeKind) == List(CreationAudit.Planted) &&
              s.head(forest) == headBefore && s.journal(forest).isEmpty)
      finally
        s.close()
    }