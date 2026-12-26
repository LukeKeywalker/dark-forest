package darkforest.server

import darkforest.core.*
import darkforest.core.ingest.*
import darkforest.postgres.PgStore
import darkforest.screen.m4.M4Filters
import darkforest.wire.ingest.ProducerJson
import darkforest.server.M5Rehearsal.*
import M5RehearsalSupport.*
import java.sql.Connection
import scala.collection.mutable
import scala.util.control.NonFatal

/**
 * M5 rehearsal phase `shadow` (DIRECT EXECUTOR C; tools/migration/runtime.md §5).
 *
 * STRICTLY READ-ONLY against BOTH freshly imported databases (`darkforest` and `m5_shadow`,
 * loaded by the B importer between the bootstrap and this phase — never by this executable):
 * NO workers, NO effects, NO writes of any kind (the store is constructed WITHOUT
 * ensureSchema; every SQL statement is a SELECT).
 *
 * Scenario coverage per database:
 *   - s01 import presence + bounded counts derived from the A-fixture oracle (never hardcoded);
 *   - s02/s03 REAL runtime deserialization: every imported event payload round-trips through
 *     ProducerJson.decodeEvent/encodeEvent and every node record through decodeNode/encodeNode;
 *   - s04 winning field clocks vs the oracle node_clocks (t, tie-break clock key, value);
 *   - s05 canvas parity (conversation/workspace clocks, visibility flags, epsilon parent
 *     strip, unparented-session count, bounded parent-chain termination);
 *   - s06-s09 the real PgStore.window (authorized, frozen NOW, RunInfo enrichment) vs the
 *     oracle: IDs, birth millis, badges, parent/topLevelCanvas, run_seconds, registered
 *     workspace, ownership-unclaimed; BOTH order sets preserved (the legacy tree_order is
 *     re-checked against its own ORDER BY born,node rule on the PG nodes table; the PG
 *     projection order is re-derived from legacy facts with the PG rule; expected order
 *     differences are RECORDED with per-field reasons — NO wildcard ignoring);
 *   - s10 resolve parity + hidden-node Unavailable for every hidden pin;
 *   - s11-s13 readRichHistory vs the oracle sampled histories incl. the diagnostic/tool-detail
 *     merges, the public-surface redaction registry, the pending-job meta redaction, the
 *     hidden-history refusal for every actor and teammate (rae/ben) history parity;
 *   - s14 registered order counts, s15 quarantine + import audit, s16 no-effects watermark;
 *   - s18 the stored node_events public data re-derived with the SCALA authority
 *     (IngestProjection.publicEventData) — port-drift detection.
 *
 * Finally both databases are compared (s17 cross-DB parity of the whole read surface).
 */
object M5RehearsalShadow:

  /** Bounded cross-DB parity summary (ordered ids/closed tokens/numbers only). */
  final case class DbParity(
      windowIds: List[String],
      births: Map[String, Long],
      badges: Map[String, String],
      historyRows: Map[String, List[(Long, String)]],
      counts: Map[String, Long],
  )

  // A's fixture pins (tools/migration/legacy/events.py): hidden canvas CID_BETA (int 102)
  // and one of its descendant sessions; visible canvas CID_EPSILON (int 105).
  private val HiddenBetaCanvas = "canvas:00000000-0000-0000-0000-000000000066"
  private val HiddenBetaWork = "session:beta-work"
  private val EpsilonCanvas = "canvas:00000000-0000-0000-0000-000000000069"
  private val HiddenNodes: List[String] = List(HiddenBetaCanvas, HiddenBetaWork)

  def execute(ctx: PhaseContext): Unit =
    val checks = ctx.checks
    val mainParity = runDbSuite(ctx, BaseDb, ctx.env.url, "darkforest")
    val shadowParity = runDbSuite(ctx, ShadowDb, ctx.env.shadowUrl, "m5_shadow")

    // --- s17: cross-DB parity (the two fresh imports of the SAME source read identically) ---
    val idsOk = mainParity.windowIds == shadowParity.windowIds
    val birthsOk = mainParity.births == shadowParity.births
    val badgesOk = mainParity.badges == shadowParity.badges
    val historyOk = mainParity.historyRows == shadowParity.historyRows
    val countsOk = mainParity.counts == shadowParity.counts
    checks.add("s17-cross-db-parity",
      idsOk && birthsOk && badgesOk && historyOk && countsOk,
      s"ids=${bool(idsOk)} births=${bool(birthsOk)} badges=${bool(badgesOk)}" +
        s" history=${bool(historyOk)} counts=${bool(countsOk)}")
    if !(idsOk && birthsOk && badgesOk && historyOk && countsOk) then
      throw new M5Failure("cross-db-parity")

  private def bool(b: Boolean): String = if b then "1" else "0"

  // ------------------------------------------------------------------ per-DB suite

  private def runDbSuite(ctx: PhaseContext, dbLabel: String, url: String, db: String): DbParity =
    val checks = ctx.checks
    val oracle = ctx.oracle
    val exp = ctx.expectations
    // Dedup set for recorded expected differences (bounded; one entry per scope/reason).
    val recordedDiffs = mutable.Set.empty[(String, String)]
    def recordDiff(reason: String, scope: String, detail: String): Unit =
      if recordedDiffs.add((reason, scope)) then checks.recordDiff(reason, scope, detail)

    val store = new PgStore(url, ctx.env.user, ctx.env.password)
    // Read-only proof baseline: the routing-stamp singleton must be IDENTICAL after all
    // reads (V6 triggers fire on writes only; SELECTs never touch it).
    val stampBefore = withConn(url, ctx.env.user, ctx.env.password)(routingStampState)
    try
      withConn(url, ctx.env.user, ctx.env.password)(conn => verifyImportPresent(conn, ctx, dbLabel))

      // -- s02/s03: real runtime deserialization of EVERY imported row ----------------
      val decodedEvents = withConn(url, ctx.env.user, ctx.env.password) { conn =>
        queryList(conn,
          """SELECT event_id, node_id, source_time, kind, payload FROM ingest_events
             | WHERE forest_id = ? ORDER BY event_id""".stripMargin) { ps =>
          ps.setString(1, ForestMain.value)
        } { rs =>
          (rs.getString(1), rs.getString(2), rs.getDouble(3), rs.getString(4), rs.getString(5))
        }
      }
      var eventRoundtripOk = true
      decodedEvents.foreach { (eventId, nodeId, sourceTime, kind, payload) =>
        ProducerJson.decodeEvent(payload) match
          case Right(e) =>
            if e.id.value != eventId || e.node.value != nodeId || e.t != sourceTime ||
                IngestProjection.wireKind(e.kind) != kind ||
                ProducerJson.encodeEvent(e) != payload then
              eventRoundtripOk = false
          case Left(_) => eventRoundtripOk = false
      }
      val eventsExpected = oracle.totalCounts("events")
      checks.add(s"s02-event-payload-roundtrip/$dbLabel",
        eventRoundtripOk && decodedEvents.length == eventsExpected,
        s"rows=${decodedEvents.length}")
      if !eventRoundtripOk then throw new M5Failure("event-roundtrip")

      val decodedNodes = withConn(url, ctx.env.user, ctx.env.password) { conn =>
        queryList(conn,
          """SELECT r.node_id, n.birth, r.record FROM ingest_nodes r
             | JOIN nodes n ON n.node_id = r.node_id
             | WHERE r.forest_id = ? ORDER BY r.node_id""".stripMargin) { ps =>
          ps.setString(1, ForestMain.value)
        } { rs =>
          (rs.getString(1), rs.getLong(2), rs.getString(3))
        }
      }
      var nodeRoundtripOk = true
      val recordsById = mutable.Map.empty[String, NodeRecord]
      decodedNodes.foreach { (nodeId, birth, record) =>
        ProducerJson.decodeNode(record) match
          case Right(rec) =>
            recordsById.update(nodeId, rec)
            if ProducerJson.encodeNode(rec) != record ||
                IngestProjection.millisOf(rec.born) != birth then
              nodeRoundtripOk = false
          case Left(_) => nodeRoundtripOk = false
      }
      val nodesExpected = oracle.totalCounts("nodes")
      checks.add(s"s03-node-record-roundtrip/$dbLabel",
        nodeRoundtripOk && decodedNodes.length == nodesExpected, s"rows=${decodedNodes.length}")
      if !nodeRoundtripOk then throw new M5Failure("node-roundtrip")

      // -- s04: winning field clocks vs the oracle node_clocks --------------------------
      var clockOk = true
      var clockFields = 0
      oracle.nodeClocks.foreach { (nodeId, fields) =>
        recordsById.get(nodeId) match
          case Some(rec) =>
            fields.foreach { (fieldName, triple) =>
              if triple.length >= 3 then
                clockFields += 1
                val legacyT = triple(0).num
                val legacyClock = triple(1).str
                val pgClock = fieldName match
                  case "state" => rec.fields.get(FieldKey.State)
                  case "activity" => rec.fields.get(FieldKey.Activity)
                  case "summary" => rec.fields.get(FieldKey.Summary)
                  case "_turn" => rec.fields.get(FieldKey.TurnMarker)
                  case "_failed" => rec.fields.get(FieldKey.FailedMarker)
                  case _ => None
                pgClock match
                  case Some(c) =>
                    if c.t != legacyT || c.clockKey != legacyClock then clockOk = false
                    else
                      triple(2) match
                        case v if v.strOpt.isDefined =>
                          c.value match
                            case FieldValue.Text(tv) if tv == v.str => ()
                            case _ => clockOk = false
                        case v if v.boolOpt.isDefined =>
                          c.value match
                            case FieldValue.Flag(b) if b == v.bool => ()
                            case _ => clockOk = false
                        case _ => clockOk = false
                  case None => clockOk = false
              else clockOk = false
            }
          case None => clockOk = false
      }
      checks.add(s"s04-clock-parity/$dbLabel", clockOk, s"fields=$clockFields")
      if !clockOk then throw new M5Failure("clock-parity")

      // -- s05: canvas parity -----------------------------------------------------------
      var canvasOk = true
      val canvasIds = oracle.canvasMeta.keys.toList.sorted
      withConn(url, ctx.env.user, ctx.env.password) { conn =>
        canvasIds.foreach { canvasId =>
          val (ws, conv) = oracle.canvasMeta(canvasId)
          val convRow = queryOne(conn,
            """SELECT workspace_id, status, archived, hidden, owner_id, claim_rev
               | FROM conversations WHERE forest_id = ? AND conversation_id = ?""".stripMargin) { ps =>
              ps.setString(1, ForestMain.value)
              ps.setString(2, canvasId)
            } { rs =>
              (rs.getString(1), rs.getString(2), rs.getBoolean(3), rs.getBoolean(4),
                Option(rs.getString(5)), rs.getLong(6))
            }
          convRow match
            case Some((rowWs, status, archived, hidden, owner, rev)) =>
              if owner.isDefined || rev != 0L then canvasOk = false
              if ws.isDefined && rowWs != ws.get then canvasOk = false
              val rec = recordsById.get(canvasId)
              val stateWire = rec.flatMap(r => IngestProjection.stateText(r))
              val expectedStatus = IngestProjection.statusForState(stateWire).toString
              if status != expectedStatus then canvasOk = false
              // Hidden/archived exactly for the archived/tombstoned canvases (A's pins).
              val expectHidden = oracle.hiddenCanvases.contains(canvasId)
              if hidden != expectHidden || archived != expectHidden then canvasOk = false
              rec.foreach(r =>
                if conv.isDefined && !IngestProjection.conversationText(r).contains(conv.get) then
                  canvasOk = false)
            case None => canvasOk = false
        }
        // Epsilon strip: the visible canvas whose legacy parent was hidden has parent NULL.
        val stripped = queryOne(conn,
          """SELECT COUNT(*) FROM nodes WHERE forest_id = ? AND node_id = ?
             | AND parent_id IS NULL""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, EpsilonCanvas)
          }(_.getLong(1)).getOrElse(-1L)
        if stripped != 1L then canvasOk = false
        // Unparented session count parity (oracle independent read vs PG nodes).
        val pgUnparented = queryOne(conn,
          """SELECT COUNT(*) FROM nodes WHERE forest_id = ? AND node_id LIKE 'session:%'
             | AND parent_id IS NULL""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
          }(_.getLong(1)).getOrElse(-1L)
        if pgUnparented != oracle.unparentedSessions then canvasOk = false
        // Bounded parent-chain termination: every chain ends at a root (no dangling/cycles).
        val chains = queryList(conn,
          "SELECT node_id, parent_id FROM nodes WHERE forest_id = ? ORDER BY node_id".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
          }(rs => (rs.getString(1), Option(rs.getString(2))))
        val parentOf = chains.toMap
        chains.foreach { (nodeId, parentOpt) =>
          var current: Option[String] = parentOpt
          var steps = 0
          var okChain = true
          while current.isDefined do
            val next: Option[String] = parentOf.get(current.get) match
              case Some(p) => p
              case None =>
                okChain = false // dangling parent
                None
            current = next
            steps += 1
            if steps > 512 then
              okChain = false // bounded walk exceeded: corrupt chain
              current = None
          if !okChain then canvasOk = false
        }
      }
      checks.add(s"s05-canvas-parity/$dbLabel", canvasOk, s"canvases=${canvasIds.length}")
      if !canvasOk then throw new M5Failure("canvas-parity")

      // -- s06-s09: the authorized window (ana, frozen NOW, enriched) ---------------------
      val windowReq = WindowRequest(
        anchor = None,
        anchorOffset = 0,
        direction = WindowDirection.After,
        before = 0,
        after = 99,
        maxRows = 100,
        view = Some(M4Filters.State()),
        nowSeconds = Some(NowM5),
      )
      val anaPage = store.window(Ana, ForestMain, windowReq)
      val visibleIds = anaPage.nodes.map(_.id.value)
      val oracleVisibleIds = oracle.snapshotNodes.map(_.id)
      val setOk = visibleIds.sorted == oracleVisibleIds.sorted &&
        visibleIds.length == oracle.visibleCount.toInt
      val hiddenAbsent = oracle.hiddenNodeIds.forall(h => !visibleIds.contains(h))
      val unownedOk = anaPage.nodes.forall(n =>
        n.owner == Ownership.Unowned && n.claimRev == 0L && !n.archived)
      checks.add(s"s06-window-visible-set/$dbLabel", setOk && hiddenAbsent && unownedOk,
        s"rows=${visibleIds.length} expected=${oracle.visibleCount}")
      if !(setOk && hiddenAbsent && unownedOk) then throw new M5Failure("window-visible-set")

      // Birth + BOTH order sets.
      val oracleById = oracle.snapshotNodes.map(n => n.id -> n).toMap
      var birthOk = true
      anaPage.nodes.foreach(n =>
        oracleById.get(n.id.value).foreach(on =>
          if n.birth != IngestProjection.millisOf(on.born) then birthOk = false))
      exp.foreach { e =>
        e.bornOffsets.foreach { (nodeId, offset) =>
          oracleById.get(nodeId).foreach(on =>
            if on.born != NowM5 - offset.toDouble then birthOk = false)
        }
      }
      val pgTreeOrderOk = withConn(url, ctx.env.user, ctx.env.password) { conn =>
        val pgNodeOrder = queryList(conn,
          "SELECT node_id FROM nodes WHERE forest_id = ? ORDER BY birth, node_id".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
          }(_.getString(1))
        var treeOk = pgNodeOrder == oracle.treeOrder
        exp.foreach(e =>
          if e.treeOrder != oracle.treeOrder then treeOk = false)
        treeOk
      }
      val expectedPgOrder = expectedPgDfsOrder(oracle.snapshotNodes, oracle.hiddenNodeIds.toSet)
      val windowOrderOk = visibleIds == expectedPgOrder
      // BOTH order sets preserved with PER-NODE numeric positions for every moved node
      // (0-based): the A legacy UI order and the expected PG sibling order are pinned
      // exactly; expected drift is recorded per moved node, never as lengths only.
      positionDiff(oracle.treeOrder, visibleIds).foreach((nodeId, legacyPos, pgPos) =>
        recordDiff(DiffReasons.LegacyTreeVsPgProjection, nodeId, s"legacy=$legacyPos pg=$pgPos"))
      oracle.uiDfsOrder.foreach { ui =>
        positionDiff(ui, visibleIds).foreach((nodeId, uiPos, pgPos) =>
          recordDiff(DiffReasons.UiPriorityVsPgSibling, nodeId, s"ui=$uiPos pg=$pgPos"))
        exp.foreach(e =>
          checks.add(s"s07b-ui-order-pin/$dbLabel", e.uiDfsOrder == ui,
            s"pins=${e.uiDfsOrder.length}"))
      }
      checks.add(s"s07-window-birth-and-order/$dbLabel",
        birthOk && pgTreeOrderOk && windowOrderOk,
        s"birth=${bool(birthOk)} tree=${bool(pgTreeOrderOk)} order=${bool(windowOrderOk)}")
      if !(birthOk && pgTreeOrderOk && windowOrderOk) then throw new M5Failure("window-birth-order")

      // Badges / state / activity / run_seconds / registered workspace vs the oracle.
      var badgeOk = true
      var defaultStateNotes = 0
      anaPage.nodes.foreach { n =>
        oracleById.get(n.id.value).foreach { on =>
          n.info match
            case Some(info) =>
              if info.badge != on.badge then badgeOk = false
              val expectedState = on.state.getOrElse("idle")
              if on.state.isEmpty then
                defaultStateNotes += 1
                recordDiff(DiffReasons.DefaultStateIdle, n.id.value, "state absent legacy-side")
              if info.state != expectedState then badgeOk = false
              if info.activity != on.activity then badgeOk = false
              if n.id.value.startsWith("canvas:") then
                on.runSeconds.foreach(rs =>
                  if info.runSeconds != Some(rs) then badgeOk = false)
                on.workspace.foreach(ws =>
                  if info.workspace != ws then badgeOk = false)
              else
                // Sessions inherit the OWNING canvas's registered workspace (PG rule).
                owningCanvasOf(oracleById, n.id.value).flatMap(oracle.canvasMeta.get).foreach {
                  case (Some(ws), _) =>
                    if info.workspace != ws then badgeOk = false
                    recordDiff(DiffReasons.RegisteredWorkspace, n.id.value, s"workspace=$ws")
                  case _ => ()
                }
            case None => badgeOk = false
        }
      }
      checks.add(s"s08-window-badges/$dbLabel", badgeOk,
        s"rows=${anaPage.nodes.length} defaultState=$defaultStateNotes")
      if !badgeOk then throw new M5Failure("window-badges")

      // Ownership unclaimed (explicit conversations-table check).
      val unclaimed = withConn(url, ctx.env.user, ctx.env.password) { conn =>
        queryOne(conn,
          """SELECT COUNT(*) FROM conversations WHERE forest_id = ?
             | AND owner_id IS NULL AND claim_rev = 0""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
          }(_.getLong(1)).getOrElse(-1L)
      }
      val expectedConversations = oracle.canvasMeta.size.toLong
      checks.add(s"s09-ownership-unclaimed/$dbLabel", unclaimed == expectedConversations,
        s"rows=$unclaimed")
      if unclaimed != expectedConversations then throw new M5Failure("ownership-unclaimed")

      // -- s10: resolve parity -----------------------------------------------------------
      var resolveOk = true
      val canvasStatus = canvasIds.map { cid =>
        val stateWire = recordsById.get(cid).flatMap(r => IngestProjection.stateText(r))
        cid -> IngestProjection.statusForState(stateWire)
      }.toMap
      anaPage.nodes.foreach { n =>
        val expectedConv =
          if n.id.value.startsWith("canvas:") then n.id.value
          else owningCanvasOf(oracleById, n.id.value).getOrElse("")
        val rootId = owningCanvasOf(oracleById, n.id.value).getOrElse(n.id.value)
        val expectedStatus = canvasStatus.getOrElse(rootId, ConversationStatus.Growing)
        store.resolve(Ana, ForestMain, n.id) match
          case ResolveResult.Resolved(convId, rev, owner, status) =>
            if convId.value != expectedConv || rev != 0L || owner != Ownership.Unowned ||
                status != expectedStatus then
              resolveOk = false
          case ResolveResult.Unavailable => resolveOk = false
      }
      oracle.hiddenNodeIds.foreach { hiddenId =>
        if store.resolve(Ana, ForestMain, NodeId(hiddenId)) != ResolveResult.Unavailable then
          resolveOk = false
      }
      checks.add(s"s10-resolve-parity/$dbLabel", resolveOk, s"rows=${anaPage.nodes.length}")
      if !resolveOk then throw new M5Failure("resolve-parity")

      // Hidden conversations must NOT be discoverable through ANY read surface: lookup
      // yields None for hidden ids (no conversation/workspace leak via hidden ancestors).
      val hiddenIds = oracle.hiddenCanvases ++ oracle.hiddenNodeIds
      var leakOk = true
      hiddenIds.foreach { hid =>
        if store.lookup(Ana, ConversationId(hid)).isDefined then leakOk = false
      }
      checks.add(s"s10b-hidden-lookup-refusal/$dbLabel", leakOk, s"hidden=${hiddenIds.length}")
      if !leakOk then throw new M5Failure("hidden-workspace-leak")

      // -- s11/s12/s13: rich history vs the oracle sampled histories ----------------------
      val historyRows = mutable.Map.empty[String, List[(Long, String)]]
      var historyOk = true
      var redactionNotes = 0
      oracle.sampledHistories.foreach { (nodeId, legacyRows) =>
        // EVERY sampled node gets its own NAMED check; any mismatch fails closed.
        var nodeOk = true
        val page = store.readRichHistory(Ana, ForestMain, NodeId(nodeId), None, 100)
        if legacyRows.isEmpty then
          // Hidden refusal: an EMPTY page, never an error (both sides agree).
          if page.events.nonEmpty || page.hasMore then nodeOk = false
          historyRows.update(nodeId, Nil)
        else
          if page.events.length != legacyRows.length then nodeOk = false
          else
            legacyRows.zip(page.events).foreach { (legacy, pg) =>
              if legacy.kind != pg.kind then nodeOk = false
              else if pg.sourceTime != IngestProjection.millisOf(legacy.t) then nodeOk = false
              else if !compareHistoryData(legacy, pg, nodeId, checks, recordDiff) then
                nodeOk = false
            }
          historyRows.update(nodeId, page.events.map(e => (e.sourceTime, e.kind)))
          legacyRows.foreach(_.meta.foreach { _ =>
            redactionNotes += 1
            recordDiff(DiffReasons.PendingJobMeta, nodeId, "pending-job meta redacted")
          })
        checks.add(s"s11-node-history/$dbLabel/$nodeId", nodeOk, s"rows=${legacyRows.length}")
        if !nodeOk then historyOk = false
      }
      // Hidden-history refusal for EVERY actor (s12).
      var refusalOk = true
      HiddenNodes.foreach { nodeId =>
        List(Ana, Ben, Rae).foreach { actor =>
          val page = store.readRichHistory(actor, ForestMain, NodeId(nodeId), None, 100)
          if page.events.nonEmpty || page.hasMore then refusalOk = false
        }
      }
      checks.add(s"s12-hidden-history-refusal/$dbLabel", refusalOk, s"nodes=${HiddenNodes.length}")
      if !refusalOk then throw new M5Failure("hidden-history-refusal")

      // Teammate (rae/ben) history parity on a visible sampled node (s13).
      var teammateOk = true
      val anaEnrich = store.readRichHistory(Ana, ForestMain, NodeId("session:enrich"), None, 100)
      val anaShape = anaEnrich.events.map(e => (e.sourceTime, e.kind))
      List(Ben, Rae).foreach { actor =>
        val other = store.readRichHistory(actor, ForestMain, NodeId("session:enrich"), None, 100)
        if other.events.map(e => (e.sourceTime, e.kind)) != anaShape then teammateOk = false
      }
      checks.add(s"s11-rich-history-parity/$dbLabel", historyOk,
        s"nodes=${oracle.sampledHistories.size} redactions=$redactionNotes")
      checks.add(s"s13-teammate-history/$dbLabel", teammateOk, "actors=2")
      if !historyOk then throw new M5Failure("rich-history-parity")
      if !teammateOk then throw new M5Failure("teammate-history")

      // -- s14: registered order counts ----------------------------------------------------
      val counts = withConn(url, ctx.env.user, ctx.env.password) { conn =>
        val c = mutable.LinkedHashMap.empty[String, Long]
        c("conversations") = tableCount(conn, "conversations")
        c("nodes") = tableCount(conn, "nodes")
        c("node_events") = tableCount(conn, "node_events")
        c("node_flat") = tableCount(conn, "node_flat")
        c("ingest_events") = tableCount(conn, "ingest_events")
        c("ingest_nodes") = tableCount(conn, "ingest_nodes")
        c("ingest_managed") = tableCount(conn, "ingest_managed")
        c("m5_rehearsal.legacy_order") = tableCount(conn, "m5_rehearsal.legacy_order")
        c("m5_rehearsal.quarantine") = tableCount(conn, "m5_rehearsal.quarantine")
        c("m5_rehearsal.import_audit") = tableCount(conn, "m5_rehearsal.import_audit")
        c("node_flat_hidden") = queryOne(conn,
          "SELECT COUNT(*) FROM node_flat WHERE forest_id = ? AND hidden".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
          }(_.getLong(1)).getOrElse(-1L)
        c("node_events_bridged") = queryOne(conn,
          """SELECT COUNT(*) FROM node_events ne JOIN nodes n ON n.node_id = ne.node_id
             | WHERE n.forest_id = ? AND ne.ingest_event_id IS NOT NULL""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
          }(_.getLong(1)).getOrElse(-1L)
        c.toMap
      }
      val countsOk =
        counts("conversations") == oracle.canvasMeta.size.toLong &&
        counts("nodes") == nodesExpected &&
        counts("node_events") == eventsExpected &&
        counts("node_flat") == nodesExpected &&
        counts("ingest_events") == eventsExpected &&
        counts("ingest_nodes") == nodesExpected &&
        counts("ingest_managed") == oracle.totalCounts("managed") &&
        counts("m5_rehearsal.legacy_order") == eventsExpected &&
        counts("m5_rehearsal.quarantine") == oracle.totalCounts("explanations") &&
        counts("m5_rehearsal.import_audit") == 1L &&
        counts("node_flat_hidden") == oracle.hiddenNodeIds.length.toLong &&
        counts("node_events_bridged") == eventsExpected
      checks.add(s"s14-registered-order-counts/$dbLabel", countsOk,
        counts.map((k, v) => s"$k=$v").mkString(" "))
      counts.foreach((k, v) => checks.count(s"$dbLabel.$k", v))
      if !countsOk then throw new M5Failure("registered-counts")

      // -- s15: quarantine + import audit --------------------------------------------------
      var quarantineOk = true
      withConn(url, ctx.env.user, ctx.env.password) { conn =>
        val qRows = queryList(conn,
          """SELECT event_id, status, revision, dispatch FROM m5_rehearsal.quarantine
             | WHERE forest_id = ? ORDER BY event_id""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
          }(rs => (rs.getString(1), rs.getString(2), rs.getLong(3), rs.getString(4)))
        val jobEvents = oracle.jobs.map(_.obj("event").str).sorted
        if qRows.map(_._1).sorted != jobEvents then quarantineOk = false
        qRows.foreach { (eventId, status, revision, dispatch) =>
          oracle.jobs.find(_.obj("event").str == eventId).foreach { job =>
            if status != job.obj("status").str || revision != job.obj("revision").num.toLong then
              quarantineOk = false
          }
          if dispatch != "forbidden" then quarantineOk = false
        }
        val audit = queryOne(conn,
          """SELECT source_events, source_nodes, source_managed FROM m5_rehearsal.import_audit
             | WHERE forest_id = ?""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
          }(rs => (rs.getLong(1), rs.getLong(2), rs.getLong(3)))
        audit match
          case Some((se, sn, sm)) =>
            if se != eventsExpected || sn != nodesExpected ||
                sm != oracle.totalCounts("managed") then
              quarantineOk = false
          case None => quarantineOk = false
      }
      checks.add(s"s15-quarantine-audit/$dbLabel", quarantineOk, s"jobs=${oracle.jobs.length}")
      if !quarantineOk then throw new M5Failure("quarantine-audit")

      // -- s16: no effects (fresh watermark; nothing dispatched) ----------------------------
      val effects = withConn(url, ctx.env.user, ctx.env.password) { conn =>
        List("receipts", "audit", "journal", "creations", "creation_refusals", "managed_state",
          "manage_jobs", "manage_receipts", "manage_receipt_results", "explanation_jobs",
          "explanation_report_items", "explanation_refusals", "node_graves", "events")
          .map(t => t -> tableCount(conn, t))
      }
      val head = withConn(url, ctx.env.user, ctx.env.password) { conn =>
        queryOne(conn, "SELECT head FROM forests WHERE forest_id = ?".stripMargin) { ps =>
          ps.setString(1, ForestMain.value)
        }(_.getLong(1)).getOrElse(-1L)
      }
      val noEffects = effects.forall(_._2 == 0L) && head == 0L
      // READ-ONLY PROOF: the routing-stamp singleton must be byte-identical to the phase
      // baseline (V6 triggers fire on writes only — any movement means a read had a side
      // effect; SELECTs never touch routing_stamp).
      val stampAfter = withConn(url, ctx.env.user, ctx.env.password)(routingStampState)
      val stampOk = stampAfter == stampBefore
      checks.add(s"s16-no-effects/$dbLabel", noEffects && stampOk,
        s"head=$head tables=${effects.length} stamp=${bool(stampOk)}")
      if !(noEffects && stampOk) then throw new M5Failure("effects-present")

      // -- s18: stored public data re-derived with the SCALA authority ----------------------
      var publicOk = true
      var publicRows = 0
      withConn(url, ctx.env.user, ctx.env.password) { conn =>
        val rows = queryList(conn,
          """SELECT ne.source_time, ne.kind, ne.data, e.payload
             | FROM node_events ne
             | JOIN nodes n ON n.node_id = ne.node_id
             | JOIN ingest_events e ON e.forest_id = n.forest_id
             |   AND e.event_id = ne.ingest_event_id
             | WHERE n.forest_id = ? ORDER BY ne.seq""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
          } { rs =>
            (rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4))
          }
        rows.foreach { (sourceTime, kind, data, payload) =>
          publicRows += 1
          ProducerJson.decodeEvent(payload) match
            case Right(e) =>
              if IngestProjection.publicEventData(e) != data ||
                  IngestProjection.wireKind(e.kind) != kind ||
                  IngestProjection.millisOf(e.t) != sourceTime then
                publicOk = false
            case Left(_) => publicOk = false
        }
      }
      checks.add(s"s18-public-data-authority/$dbLabel",
        publicOk && publicRows == eventsExpected, s"rows=$publicRows")
      if !publicOk then throw new M5Failure("public-data-authority")

      DbParity(
        windowIds = visibleIds,
        births = anaPage.nodes.map(n => n.id.value -> n.birth).toMap,
        badges = anaPage.nodes.flatMap(n => n.info.map(i => n.id.value -> i.badge)).toMap,
        historyRows = historyRows.toMap,
        counts = counts,
      )
    finally store.close()

  // ------------------------------------------------------------------ helpers

  /** The import-presence gate: bounded counts derived from the oracle (never hardcoded). */
  private def verifyImportPresent(conn: Connection, ctx: PhaseContext, dbLabel: String): Unit =
    val oracle = ctx.oracle
    val head = queryOne(conn, "SELECT head FROM forests WHERE forest_id = ?".stripMargin) { ps =>
      ps.setString(1, ForestMain.value)
    }(_.getLong(1))
    val ingestEvents = tableCount(conn, "ingest_events")
    val ingestNodes = tableCount(conn, "ingest_nodes")
    val ingestManaged = tableCount(conn, "ingest_managed")
    val sourceRevision = queryOne(conn,
      "SELECT source_revision FROM ingest_meta WHERE forest_id = ?".stripMargin) { ps =>
      ps.setString(1, ForestMain.value)
    }(_.getLong(1)).getOrElse(-1L)
    val legacyOrder = tableCount(conn, "m5_rehearsal.legacy_order")
    val quarantine = tableCount(conn, "m5_rehearsal.quarantine")
    val audit = tableCount(conn, "m5_rehearsal.import_audit")
    val ok = head.contains(0L) &&
      ingestEvents == oracle.totalCounts("events") &&
      ingestNodes == oracle.totalCounts("nodes") &&
      ingestManaged == oracle.totalCounts("managed") &&
      sourceRevision == oracle.totalCounts("source_revision_version") &&
      legacyOrder == oracle.totalCounts("events") &&
      audit == 1L && quarantine >= 0L
    ctx.checks.add(s"s01-import-present/$dbLabel", ok,
      s"head=${head.getOrElse(-1L)} events=$ingestEvents nodes=$ingestNodes managed=$ingestManaged")
    if !ok then throw new M5Failure("import-missing")

  /** Field-level history comparison with the CLOSED redaction registry (no wildcards). */
  private def compareHistoryData(
      legacy: LegacyHistoryRow,
      pg: HistoryEvent,
      nodeId: String,
      checks: Checks,
      recordDiff: (String, String, String) => Unit,
  ): Boolean =
    val pgJson =
      try ujson.read(pg.data)
      catch case NonFatal(_) => return false
    pgJson.objOpt match
      case None => false
      case Some(pgObj) =>
        var ok = true
        legacy.data.obj.foreach { (key, legacyValue) =>
          RedactedLegacyKeys.get(key) match
            case Some(reason) =>
              // Closed redaction registry: record the expected difference AND VERIFY it —
              // the registry defines no permitted sanitized value, so the redacted key
              // MUST be ABSENT from the public surface; presence fails closed.
              recordDiff(DiffReasons.PublicSurface, s"$nodeId/$key", reason)
              if pgObj.contains(key) then ok = false
            case None =>
              pgObj.get(key) match
                case Some(pgValue) =>
                  if !jsonValuesEqual(legacyValue, pgValue) then ok = false
                case None => ok = false // unexplained missing key: fail closed
        }
        // PG-only keys: the public surface is the legacy data MINUS the closed redaction
        // registry — ANY PG-only key is unexplained drift: fail closed (no wildcards).
        pgObj.keys.toSet.diff(legacy.data.obj.keys.toSet).foreach { _ => ok = false }
        ok

  private def jsonValuesEqual(a: ujson.Value, b: ujson.Value): Boolean =
    (a.numOpt, b.numOpt) match
      case (Some(x), Some(y)) => x == y
      case _ =>
        (a.strOpt, b.strOpt) match
          case (Some(x), Some(y)) => x == y
          case _ =>
            (a.boolOpt, b.boolOpt) match
              case (Some(x), Some(y)) => x == y
              case _ => false

  /** Walk the ORACLE snapshot parent chain up to the owning canvas node id. */
  private def owningCanvasOf(oracleById: Map[String, OracleNode], nodeId: String): Option[String] =
    var current = oracleById.get(nodeId)
    var steps = 0
    while current.isDefined && !current.get.id.startsWith("canvas:") && steps < 512 do
      current = current.get.parent.flatMap(oracleById.get)
      steps += 1
    current.filter(_.id.startsWith("canvas:")).map(_.id)

end M5RehearsalShadow