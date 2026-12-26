package darkforest.laws

import darkforest.core.*
import org.scalacheck.{Gen, Prop}
import org.typelevel.discipline.Laws

/**
 * M2 read-algebra conformance laws (plan §5: "Read and projection laws — hand-authored expected
 * IDs for small trees, named predicate equals expansion, no hidden ancestors leaked, adjacent
 * windows agree on overlap, incremental patches yield the same result as a fresh authorized
 * projection"). Parameterised by a store factory so [[ReadConformanceSpec]] exercises the very
 * same rule set against the memory reference AND real PostgreSQL.
 *
 * Props are boolean-computed via [[org.scalacheck.Prop.propBoolean]] so violations surface as
 * ordinary ScalaCheck counterexamples under the configured fixed seed.
 */
object ReadConformance extends Laws:

  private val forest = SyntheticSeed.forestId
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben
  private val rae = SyntheticSeed.rae

  private val a = SyntheticForest.nodeA
  private val a1 = SyntheticForest.nodeA1
  private val a11 = SyntheticForest.nodeA11
  private val a2 = SyntheticForest.nodeA2
  private val b = SyntheticForest.nodeB
  private val b1 = SyntheticForest.nodeB1
  private val old = SyntheticForest.nodeOld
  private val secret = SyntheticForest.nodeSecret
  private val maple = SyntheticForest.nodeMaple

  /** IDs that must NEVER leak to any seeded actor (hidden conversation/node, foreign workspace). */
  private val forbiddenIds: Set[NodeId] = Set(secret, maple)

  /** The hand-authored full DFS order (m2-reads.md §2) — the independent expectation. */
  val fullOrder: List[NodeId] = List(b, b1, a, a2, a1, a11, old)

  // Hand-authored per-row expectations for the fixture (m2-reads.md §2). descendantCount and
  // latestActivity are STRUCTURAL aggregates: hidden-aware and grant-authorized, but NOT
  // per-view fold/predicate filtered — identical across every view of the fixture.
  private val expectedConv: Map[NodeId, ConversationId] = Map(
    b -> SyntheticSeed.otherOakConv, b1 -> SyntheticSeed.otherOakConv,
    a -> SyntheticSeed.targetConv, a2 -> SyntheticSeed.targetConv,
    a1 -> SyntheticSeed.targetConv, a11 -> SyntheticSeed.targetConv,
    old -> SyntheticForest.oldConv,
  )
  private val expectedVdc: Map[NodeId, Int] = Map(
    b -> 1, b1 -> 0, a -> 3, a2 -> 0, a1 -> 1, a11 -> 0, old -> 0,
  )
  // latestActivity is the subtree maximum (hidden-aware, grant-authorized): b's own event is
  // 4100 but its run b1 carries 4200, so the aggregate at b is 4200 (m2-reads.md §2).
  private val expectedAct: Map[NodeId, Long] = Map(
    b -> 4200L, b1 -> 4200L, a -> 3000L, a2 -> 0L, a1 -> 0L, a11 -> 0L, old -> 0L,
  )
  /** Newest VISIBLE root of the authorized scope (b: birth 200; secret is hidden, maple is foreign). */
  private def expectedTopRoot(scope: Option[WorkspaceId]): Option[NodeId] =
    scope match
      case Some(ws) if ws == SyntheticSeed.maple => None // no maple grants for ana
      case _                                     => Some(b)

  private def ids(page: WindowPage): List[NodeId] = page.nodes.map(_.id)

  // ---- generators -------------------------------------------------------------

  private val genAnchor: Gen[Option[NodeId]] =
    Gen.oneOf(
      Option.empty[NodeId], Some(a), Some(a1), Some(a11), Some(a2), Some(b), Some(b1), Some(old),
      Some(secret), Some(maple), Some(NodeId("n-never-was")),
    )

  private val allPredicates: List[ReadPredicate] =
    List(ReadPredicate.Failed, ReadPredicate.Unclaimed, ReadPredicate.Growing,
      ReadPredicate.Settled, ReadPredicate.Archived)

  private val allDirections: List[WindowDirection] =
    List(WindowDirection.Before, WindowDirection.After)

  private val genPredicates: Gen[Set[ReadPredicate]] =
    Gen.listOf(Gen.oneOf(allPredicates)).map(_.toSet)

  private val genFolds: Gen[Set[NodeId]] =
    Gen.listOf(Gen.oneOf(List(a, a1, b, a11))).map(_.toSet)

  private val genRequest: Gen[WindowRequest] =
    for
      anchor <- genAnchor
      offset <- Gen.choose(0, 2)
      direction <- Gen.oneOf(allDirections)
      before <- Gen.choose(0, 8)
      after <- Gen.choose(0, 8)
      minDepth <- Gen.choose(0, 2)
      maxDepth <- Gen.oneOf(Option.empty[Int], Some(0), Some(2), Some(4))
      scope <- Gen.oneOf(Option.empty[WorkspaceId], Some(SyntheticSeed.oak), Some(SyntheticSeed.maple))
      predicates <- genPredicates
      folds <- genFolds
      maxRows <- Gen.choose(5, 60)
    yield WindowRequest(
      anchor = anchor, anchorOffset = offset, direction = direction,
      before = before, after = after, minDepth = minDepth, maxDepth = maxDepth,
      workspaceScope = scope, predicates = predicates, folds = folds, maxRows = maxRows,
    )

  // ---- named laws ---------------------------------------------------------------

  def ruleSet(makeStore: () => ForestReadStore): RuleSet =
    new SimpleRuleSet(
      "forest-read-invariants",
      "propWindowShape" -> propWindowShape(makeStore),
      "propNoLeak" -> propNoLeak(makeStore),
      "propOverlap" -> propOverlap(makeStore),
      "propPatchEquivalence" -> propPatchEquivalence(makeStore),
      "propResolve" -> propResolve(makeStore),
      "propHistoryPaging" -> propHistoryPaging(makeStore),
      // Round-1 security laws (tools/engine/m2-reads.md A1.3): fail-closed pins. These stay red
      // until the round-2 production patch lands; they must NOT be weakened or removed.
      "propResolveUntrusted" -> propResolveUntrusted(makeStore),
      "propUntrustedAnchorEqualsUnknown" -> propUntrustedAnchorEqualsUnknown(makeStore, WindowDetail.Full),
      "propUntrustedAnchorAggregateEqualsUnknown" -> propUntrustedAnchorEqualsUnknown(makeStore, WindowDetail.Aggregate),
      // Round-3 security law (A1.4): a REMOVED HIDDEN anchor must be unknown-equivalent —
      // graves never retain hidden nodes. Removed-VISIBLE neighbor semantics are a PRESERVATION
      // requirement, pinned by the concrete interpreter specs, not here.
      "propRemovedHiddenAnchorEqualsUnknown" -> propRemovedHiddenAnchorEqualsUnknown(makeStore),
    )

  // ---- round-1 security laws (A1): untrusted anchors and untrusted resolve ----

  /** Anchors no actor may trust: hidden (secret), foreign workspace (maple), missing (never-was). */
  private val untrustedAnchorIds: List[NodeId] = List(secret, maple, NodeId("n-never-was"))

  /** The equality surface of a window page for the no-oracle contract. */
  private def windowShape(p: WindowPage)
      : (List[NodeId], Boolean, Option[NodeId], Boolean, Boolean, Option[NodeId]) =
    (ids(p), p.anchorHit, p.anchorNeighbor, p.hasMoreBefore, p.hasMoreAfter, p.topRoot)

  /**
   * Untrusted anchors (hidden / foreign / missing) must be SHAPE-IDENTICAL to a never-was
   * anchor: window-start rows, no neighbor, no positional flags. A difference is a position
   * oracle (A1.F4/F5). Authorized-but-not-row anchors (folded/filtered) and removed (grave)
   * anchors are NOT covered here — their neighbor semantics are pinned by the other laws.
   */
  private def propUntrustedAnchorEqualsUnknown(makeStore: () => ForestReadStore, detail: WindowDetail): Prop =
    Prop.forAll(genRequest) { request =>
      val store = makeStore()
      val baseReq = request.copy(anchor = None, detail = detail)
      val base =
        try Some(windowShape(store.window(ana, forest, baseReq)))
        catch case _: ReadRequestError => None // validation refusals are legal outcomes
      base match
        case None => Prop.propBoolean(true)
        case Some(baseShape) =>
          val leaked = untrustedAnchorIds.filter { u =>
            try windowShape(store.window(ana, forest, request.copy(anchor = Some(u), detail = detail))) != baseShape
            catch case _: ReadRequestError => false // a refusal is also fail-closed
          }
          Prop.propBoolean(leaked.isEmpty)
    }

  /** Resolve of an untrusted id is Unavailable; a visible control still resolves (no vacuity). */
  private def propResolveUntrusted(makeStore: () => ForestReadStore): Prop =
    Prop.forAll(Gen.oneOf(secret, maple, NodeId("n-never-was"))) { id =>
      val store = makeStore()
      val denied = store.resolve(ana, forest, id) == ResolveResult.Unavailable
      val control = store.resolve(ana, forest, a) match
        case ResolveResult.Resolved(_, _, _, _) => true
        case _                                  => false
      Prop.propBoolean(denied && control)
    }

  /**
   * A removed HIDDEN anchor (A1.F9 + round-2/3 grant "never retain hidden graves"): the grave
   * must not disclose a position — the page shape is identical to a never-was anchor (the store
   * degraded to window-start). A refusal is also fail-closed. This law must NOT be weakened:
   * an interpreter that retains hidden graves fails it.
   */
  private def propRemovedHiddenAnchorEqualsUnknown(makeStore: () => ForestReadStore): Prop =
    Prop.forAll(genRequest) { request =>
      val store = makeStore()
      val removedHidden = NodeId("n-law-hidden-removed")
      store.addNode(TreeNode(removedHidden, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
        NodeKind.Run, Some(a), ConversationStatus.Growing, archived = false, hidden = true,
        birth = 130L, severity = 99L))
      store.removeNode(removedHidden)
      val base =
        try Some(windowShape(store.window(ana, forest, request.copy(anchor = None))))
        catch case _: ReadRequestError => None // validation refusals are legal outcomes
      base match
        case None => Prop.propBoolean(true)
        case Some(baseShape) =>
          val anchored =
            try Some(windowShape(store.window(ana, forest, request.copy(anchor = Some(removedHidden)))))
            catch case _: ReadRequestError => None // a refusal is also fail-closed
          Prop.propBoolean(anchored.forall(_ == baseShape))
    }

  /** Window shape: unique ids, consistent clipped edges/ancestor context, anchorHit soundness. */
  private def propWindowShape(makeStore: () => ForestReadStore): Prop =
    Prop.forAll(genRequest) { request =>
      val store = makeStore()
      val pageOpt =
        try Some(store.window(ana, forest, request))
        catch case _: ReadRequestError => None // validation refusals are legal outcomes
      pageOpt match
        case None => Prop.propBoolean(true)
        case Some(page) =>
          val list = ids(page)
          val unique = list.distinct.length == list.length
          val idSet = list.toSet
          val contextOk = page.nodes.forall { n =>
            n.edgeClipped == n.parentId.exists(p => !idSet.contains(p)) &&
            n.ancestorIds.forall(p => !idSet.contains(p)) // ancestors listed are context, not rows
          }
          val anchorSound = page.anchorHit == request.anchor.exists(id => idSet.contains(id))
          // New-interface invariants: conversation pinning, structural aggregates, topRoot.
          val contextRowsOk = page.nodes.forall { n =>
            expectedConv.get(n.id).contains(n.conversationId) &&
            expectedVdc.get(n.id).contains(n.descendantCount) &&
            expectedAct.get(n.id).contains(n.latestActivity)
          }
          val topRootOk = page.topRoot == expectedTopRoot(request.workspaceScope)
          Prop.propBoolean(unique && contextOk && anchorSound && contextRowsOk && topRootOk)
    }

  /** No hidden node/ancestor data: forbidden ids never appear — rows, context or neighbor. */
  private def propNoLeak(makeStore: () => ForestReadStore): Prop =
    Prop.forAll(genRequest) { request =>
      val store = makeStore()
      val pageOpt =
        try Some(store.window(ana, forest, request))
        catch case _: ReadRequestError => None
      pageOpt match
        case None => Prop.propBoolean(true)
        case Some(page) =>
          val leaked =
            ids(page).exists(forbiddenIds.contains) ||
            page.nodes.exists(n => n.ancestorIds.exists(forbiddenIds.contains)) ||
            page.anchorNeighbor.exists(forbiddenIds.contains)
          // Resolve denial agrees with window invisibility.
          val resolveLeak = forbiddenIds.exists(id =>
            store.resolve(ana, forest, id) match
              case ResolveResult.Resolved(_, _, _, _) => true
              case ResolveResult.Unavailable          => false)
          Prop.propBoolean(!leaked && !resolveLeak)
    }

  /** Adjacent windows agree on overlap (hand-authored fixture order). */
  private def propOverlap(makeStore: () => ForestReadStore): Prop =
    Prop.forAll(Gen.choose(0, fullOrder.length - 2)) { i =>
      val store = makeStore()
      val x = fullOrder(i)
      val y = fullOrder(i + 1)
      val w1 = store.window(ana, forest, WindowRequest(anchor = Some(x), before = 2, after = 0))
      val w2 = store.window(ana, forest, WindowRequest(anchor = Some(y), before = 2, after = 0))
      val k = math.min(2, math.min(w1.nodes.length, w2.nodes.length - 1))
      val overlap1 = w1.nodes.takeRight(k).map(_.id)
      val overlap2 = w2.nodes.dropRight(1).take(k).map(_.id)
      Prop.propBoolean(overlap1 == overlap2)
    }

  /** Incremental patch equivalence: apply(old, diff(old, fresh)) == fresh for every change class,
   *  including a reordered anchor (an anchored window over a severity reorder) and journal
   *  coverage after every change (no pruned/missing/gapped commit positions). */
  private def propPatchEquivalence(makeStore: () => ForestReadStore): Prop =
    Prop.forAll(Gen.oneOf("claim", "severity", "severityAnchored", "addNode", "addRun", "removeNode")) { change =>
      val store = makeStore()
      val anchored = change == "severityAnchored"
      val request =
        if anchored then WindowRequest(anchor = Some(a11), before = 2, after = 2)
        else WindowRequest(anchor = None, after = 100)
      val before = store.window(ana, forest, request)
      val headBefore = store.head(forest)
      change match
        case "claim" =>
          store.submit(Command(forest, ana, CommandId("law-c1"), SyntheticSeed.targetConv,
            Intent.Claim(SyntheticSeed.targetRev)))
        case "severity" | "severityAnchored" =>
          store.updateSeverity(a1, 30L) // reorders a1 above a2 within the anchor's tree
        case "addNode" =>
          store.addNode(TreeNode(NodeId("n-law-new"), forest, SyntheticSeed.oak,
            SyntheticSeed.otherOakConv, NodeKind.Root, None, ConversationStatus.Growing,
            archived = false, hidden = false, birth = 500L, severity = 0L))
        case "addRun" =>
          store.addNode(TreeNode(NodeId("n-law-run"), forest, SyntheticSeed.oak,
            SyntheticSeed.otherOakConv, NodeKind.Run, Some(b), ConversationStatus.Growing,
            archived = false, hidden = false, birth = 220L, severity = 42L),
            List(HistoryEvent(9L, SyntheticSeed.otherOakConv, 4300L, "observer", "{}")))
        case "removeNode" =>
          store.removeNode(a1)
      val fresh = store.window(ana, forest, request)
      val headAfter = store.head(forest)
      // Journal coverage: every committed head in (0, headAfter] is present; beyond it, never.
      val coversOk = store.covers(forest, 0L, headAfter) &&
        store.covers(forest, headBefore, headAfter) &&
        !store.covers(forest, 0L, headAfter + 1L)
      val patched =
        Projection.diff(before, fresh) match
          case None => None // same plan must always diff
          case Some(patch) =>
            Projection.apply(before.nodes, patch, before.planHash) match
              case Right(applied) => Some(applied == fresh.nodes)
              case Left(_)        => Some(false)
      Prop.propBoolean(coversOk && patched.contains(true))
    }

  /** Resolve: runs pin their nearest conversation; claims advance the pinned revision once. */
  private def propResolve(makeStore: () => ForestReadStore): Prop =
    Prop.forAll(Gen.oneOf(true, false)) { claimFirst =>
      val store = makeStore()
      if claimFirst then
        store.submit(Command(forest, ana, CommandId("law-r1"), SyntheticSeed.targetConv,
          Intent.Claim(SyntheticSeed.targetRev)))
      val expectedRev = if claimFirst then SyntheticSeed.targetRev + 1 else SyntheticSeed.targetRev
      val expectedOwner: Ownership =
        if claimFirst then Ownership.Owned(ana) else Ownership.Unowned
      val viaRun = store.resolve(rae, forest, a11)
      val viaRoot = store.resolve(ben, forest, a)
      val consistent = viaRun == viaRoot && viaRun ==
        ResolveResult.Resolved(SyntheticSeed.targetConv, expectedRev, expectedOwner,
          ConversationStatus.Failed)
      // Topology never advances the claim revision.
      store.updateSeverity(a1, 77L)
      val afterTopology = store.resolve(rae, forest, a11)
      Prop.propBoolean(consistent && afterTopology == viaRun)
    }

  /** History: paged traversal reproduces the fixture history; scope drift is refused; denial is empty. */
  private def propHistoryPaging(makeStore: () => ForestReadStore): Prop =
    Prop.forAll(Gen.choose(1, 3)) { limit =>
      val store = makeStore()
      // Page through n-oak-a until exhausted.
      var cursor: Option[HistoryCursor] = None
      val collected = scala.collection.mutable.Buffer.empty[(Long, String, String)]
      var pages = 0
      var ok = true
      var done = false
      while !done && pages < 10 do
        val page =
          try store.readHistory(rae, forest, a, cursor, limit)
          catch
            case _: CursorScopeMismatch =>
              ok = false
              HistoryPage(Nil, None, hasMore = false, head = 0L)
        collected ++= page.events.map(e => (e.sourceTime, e.kind, e.data))
        cursor = page.nextCursor
        done = !page.hasMore
        pages += 1
      val expected = List((3000L, "observer", """{"event":"failed","run":"r1"}"""),
        (2000L, "observer", """{"event":"run","run":"r1"}"""),
        (1000L, "observer", """{"event":"planted"}""")) // NEWEST-FIRST by (source_time, seq) DESC
      val pagingOk = ok && collected.toList == expected
      // Scope drift: a cursor taken at one limit must not be reused at another.
      val first = store.readHistory(rae, forest, a, None, 2)
      val driftRefused =
        try { store.readHistory(rae, forest, a, first.nextCursor, 3); false }
        catch case _: CursorScopeMismatch => true
      // Oversized cursors are refused outright (never silently truncated).
      val oversizedRefused =
        try
          store.readHistory(rae, forest, a,
            Some(HistoryCursor("x" * (ReadPolicy.MaxCursorLength + 1))), 2)
          false
        catch case _: ReadRequestError => true
      // Denial: foreign workspace node yields an empty page, never data.
      val denied = store.readHistory(ana, forest, maple, None, 10)
      val denialOk = denied.events.isEmpty && !denied.hasMore
      Prop.propBoolean(pagingOk && driftRefused && oversizedRefused && denialOk)
    }