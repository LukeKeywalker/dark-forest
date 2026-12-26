package darkforest.server

import cats.effect.unsafe.implicits.global
import java.nio.file.Files
import darkforest.core.*
import darkforest.core.ingest.*
import darkforest.postgres.PgStore
import darkforest.wire.ingest.ProducerJson
import darkforest.server.M5Rehearsal.*
import M5RehearsalSupport.*

/**
 * M5 rehearsal phase `write` (DIRECT EXECUTOR C; tools/migration/runtime.md §6).
 *
 * MAIN `darkforest` DATABASE ONLY (never `m5_shadow`, never `m5_restore`). Scenario
 * coverage, all against the REAL PgStore (no synthetic SQL substitutes for product paths):
 *
 *   - w01 preconditions: the import is present (head 0, bounded oracle counts), the
 *     run-private FAKE ledger does NOT exist yet (fresh-only), the queued recipe matches
 *     A's expectations pins;
 *   - w02/w03 resume A's queued.json through the REAL PgStore.accept TWICE: the first
 *     accept records EXACTLY ONE fresh event (the exact-duplicate `dup-1` and the plain
 *     `en-1` replay dedup to no-ops — no enrichment, no source-revision bump) and
 *     advances the head once; the second identical accept is a TOTAL no-op (dedup proven
 *     for the fresh event too);
 *   - w04 old tombstones preserved: the gamma delete tombstone stays terminal, beta
 *     stays archived, delta's local tie-win stays visible, and the queued batch
 *     resurrects nothing (ingest_managed compared against A's oracle managed rows);
 *   - w05 a REAL fresh ana claim rev 0→1 on the clean materialized legacy canvas with a
 *     durable receipt, audit row, journal batch and head;
 *   - w06 teammate (rae) read parity + an UNAVAILABLE foreign-claim refusal receipt;
 *   - w07 foreign conflict (ben) + foreign release (NotOwner) with NO automatic release
 *     (no leases anywhere);
 *   - w08 the ana claim command replays idempotently (durable receipt; no new effect);
 *   - w09-w12 a fake-only Plant through the real creation store: reserve (Pending),
 *     dispatch (takeWork), EXACTLY ONE create recorded in the durable run-private
 *     counting FAKE ledger, then INTERRUPT BEFORE SETTLE (pending dispatched); the
 *     read-only `abandoned` lookup rediscovers it without changing anything;
 *   - w13 durable summary (receipts/audit/journal/heads/ledger bounded counts).
 *
 * No worker fiber runs in this phase (the interrupt is deliberate); the real CreationWorker
 * startup recovery belongs to the `recover` phase against the RESTORED copy.
 */
object M5RehearsalWrite:

  def execute(ctx: PhaseContext): Unit =
    val checks = ctx.checks
    val oracle = ctx.oracle
    val eventsExpected = oracle.totalCounts("events")
    val nodesExpected = oracle.totalCounts("nodes")
    val managedExpected = oracle.totalCounts("managed")

    // -- w01: preconditions ---------------------------------------------------------
    if Files.isRegularFile(ctx.ledgerPath) || Files.isSymbolicLink(ctx.ledgerPath) then
      throw new M5Failure("ledger-exists") // fresh-only: the ledger is created by THIS phase
    val store = new PgStore(ctx.env.url, ctx.env.user, ctx.env.password)
    try
      withConn(ctx.env.url, ctx.env.user, ctx.env.password) { conn =>
        val head = queryOne(conn, "SELECT head FROM forests WHERE forest_id = ?".stripMargin) { ps =>
          ps.setString(1, ForestMain.value)
        }(_.getLong(1)).getOrElse(-1L)
        val ok = head == 0L &&
          tableCount(conn, "ingest_events") == eventsExpected &&
          tableCount(conn, "ingest_nodes") == nodesExpected &&
          tableCount(conn, "journal") == 0L &&
          tableCount(conn, "receipts") == 0L &&
          tableCount(conn, "creations") == 0L
        checks.add("w01-preconditions", ok, s"head=$head events=$eventsExpected")
        if !ok then throw new M5Failure("write-preconditions")
      }
      ctx.expectations.foreach { e =>
        val ids = ctx.queued.map(_.id)
        checks.add("w01b-queued-recipe", ids == e.queuedIds, s"ids=${ids.length}")
        if ids != e.queuedIds then throw new M5Failure("queued-recipe")
      }

      // -- decode the queued recipe through the REAL producer deserialization ----------
      val batch = ctx.queued.map(decodeQueuedEvent)
      val freshId =
        withConn(ctx.env.url, ctx.env.user, ctx.env.password) { conn =>
          val present = ctx.queued.map(q =>
            q.id -> queryOne(conn,
              "SELECT 1 FROM ingest_events WHERE forest_id = ? AND event_id = ?".stripMargin) { ps =>
              ps.setString(1, ForestMain.value)
              ps.setString(2, q.id)
            }(_ => ()).isDefined)
          val fresh = present.filter((_, existed) => !existed).map(_._1)
          if fresh.length != 1 then throw new M5Failure("queued-fresh-ambiguous")
          fresh.head
        }
      val freshOk = ctx.queued.exists(_.id == freshId)
      checks.add("w01c-fresh-id-resolved", freshOk, s"ids=${ctx.queued.length}")
      ctx.expectations.foreach { e =>
        checks.add("w01d-fresh-id-pin", freshId == e.queuedFreshId, "pinned=1")
        if freshId != e.queuedFreshId then throw new M5Failure("queued-fresh-pin")
      }

      // -- w02: FIRST accept (exact duplicates dedup; the fresh event lands exactly once)
      val result1 = store.accept(ForestMain, batch) match
        case Right(r) => r
        case Left(_) => throw new M5Failure("queued-accept-rejected")
      val insertedIds = result1.insertedEvents.map(_.id.value)
      val w02Ok = insertedIds == List(freshId) &&
        result1.enrichedEvents.isEmpty &&
        result1.changedManaged.isEmpty
      val after1 = withConn(ctx.env.url, ctx.env.user, ctx.env.password) { conn =>
        val head = queryOne(conn, "SELECT head FROM forests WHERE forest_id = ?".stripMargin) { ps =>
          ps.setString(1, ForestMain.value)
        }(_.getLong(1)).getOrElse(-1L)
        val sourceRev = queryOne(conn,
          "SELECT source_revision FROM ingest_meta WHERE forest_id = ?".stripMargin) { ps =>
          ps.setString(1, ForestMain.value)
        }(_.getLong(1)).getOrElse(-1L)
        val bridge = queryOne(conn,
          """SELECT COUNT(*) FROM node_events WHERE ingest_event_id = ?""".stripMargin) { ps =>
            ps.setString(1, freshId)
          }(_.getLong(1)).getOrElse(-1L)
        val dupBirth = queryOne(conn,
          """SELECT birth FROM nodes WHERE forest_id = ? AND node_id = ?""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, "session:dup")
          }(_.getLong(1)).getOrElse(-1L)
        (head, sourceRev, bridge, dupBirth,
          tableCount(conn, "ingest_events"), tableCount(conn, "journal"))
      }
      val (head1, sourceRev1, bridge1, dupBirth1, events1, journal1) = after1
      val expectedDupBirth = IngestProjection.millisOf(NowM5 - 450.0)
      checks.add("w02-queued-dedup-first-accept",
        w02Ok && head1 == 1L && sourceRev1 == oracle.totalCounts("source_revision_version") &&
        bridge1 == 1L && dupBirth1 == expectedDupBirth &&
        events1 == eventsExpected + 1L && journal1 == 1L,
        s"inserted=${insertedIds.length} head=$head1 rev=$sourceRev1 bridge=$bridge1")
      if !checks.resultsList.last.ok then throw new M5Failure("queued-first-accept")

      // -- w03: SECOND identical accept (total dedup no-op) -----------------------------
      val result2 = store.accept(ForestMain, batch) match
        case Right(r) => r
        case Left(_) => throw new M5Failure("queued-accept-rejected")
      val after2 = withConn(ctx.env.url, ctx.env.user, ctx.env.password) { conn =>
        val head = queryOne(conn, "SELECT head FROM forests WHERE forest_id = ?".stripMargin) { ps =>
          ps.setString(1, ForestMain.value)
        }(_.getLong(1)).getOrElse(-1L)
        (head, tableCount(conn, "ingest_events"), tableCount(conn, "journal"))
      }
      val (head2, events2, journal2) = after2
      val w03Ok = result2.insertedEvents.isEmpty && result2.enrichedEvents.isEmpty &&
        result2.changedNodes.isEmpty && result2.changedManaged.isEmpty &&
        head2 == head1 && events2 == events1 && journal2 == journal1
      checks.add("w03-queued-dedup-second-accept", w03Ok,
        s"inserted=${result2.insertedEvents.length} head=$head2")
      if !w03Ok then throw new M5Failure("queued-second-accept")

      // -- w04: old tombstones preserved (oracle managed rows vs ingest_managed) --------
      var tombstoneOk = true
      withConn(ctx.env.url, ctx.env.user, ctx.env.password) { conn =>
        oracle.visibilityManagedRows.foreach { row =>
          val conv = row.obj("conversation").str
          val action = row.obj("action").str
          val changed = row.obj("changed").num
          val eventId = row.obj.get("event_id").flatMap(_.strOpt)
          val pgRow = queryOne(conn,
            """SELECT action, changed, event_id FROM ingest_managed
               | WHERE forest_id = ? AND conversation_id = ?""".stripMargin) { ps =>
              ps.setString(1, ForestMain.value)
              ps.setString(2, conv)
            } { rs =>
              (rs.getString(1), rs.getDouble(2), Option(rs.getString(3)))
            }
          pgRow match
            case Some((pgAction, pgChanged, pgEventId)) =>
              if pgAction != action then tombstoneOk = false
              if math.abs(pgChanged - changed) > 1e-9 then tombstoneOk = false
              if pgEventId != eventId then
                tombstoneOk = false
            case None => tombstoneOk = false
        }
        // Visibility: beta archived+hidden; gamma delete TERMINAL (archived+hidden);
        // delta/alpha/epsilon visible.
        val visRow = queryList(conn,
          """SELECT conversation_id, archived, hidden FROM conversations
             | WHERE forest_id = ? ORDER BY conversation_id""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
          }(rs => (rs.getString(1), rs.getBoolean(2), rs.getBoolean(3)))
        val beta = "canvas:00000000-0000-0000-0000-000000000066"
        val gamma = "canvas:00000000-0000-0000-0000-000000000067"
        val delta = "canvas:00000000-0000-0000-0000-000000000068"
        visRow.foreach { (cid, archived, hidden) =>
          val expectHidden = cid == beta || cid == gamma
          if archived != expectHidden || hidden != expectHidden then tombstoneOk = false
        }
        if !visRow.exists(_._1 == delta) then tombstoneOk = false
        // The delete tombstone row itself: gamma action must be 'delete' (terminal).
        val gammaAction = queryOne(conn,
          "SELECT action FROM ingest_managed WHERE forest_id = ? AND conversation_id = ?".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, gamma.drop("canvas:".length))
          }(_.getString(1))
        if gammaAction != Some("delete") then tombstoneOk = false
      }
      checks.add("w04-tombstones-preserved", tombstoneOk, s"managed=${oracle.totalCounts("managed")}")
      if !tombstoneOk then throw new M5Failure("tombstones")

      // -- w05: REAL fresh ana claim rev 0→1 --------------------------------------------
      val target = ConversationId(ClaimTargetCanvas)
      val claim = store.submit(Command(ForestMain, Ana, ClaimAnaCmd, target, Intent.Claim(0L)))
      val w05Ok = claim.reply == Reply.Claimed(1L) && !claim.replayed && claim.revision == 1L
      val afterClaim = withConn(ctx.env.url, ctx.env.user, ctx.env.password) { conn =>
        val owner = queryOne(conn,
          """SELECT owner_id, claim_rev FROM conversations
             | WHERE forest_id = ? AND conversation_id = ?""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, target.value)
          } { rs => (Option(rs.getString(1)), rs.getLong(2)) }
        val head = queryOne(conn, "SELECT head FROM forests WHERE forest_id = ?".stripMargin) { ps =>
          ps.setString(1, ForestMain.value)
        }(_.getLong(1)).getOrElse(-1L)
        (owner, head, tableCount(conn, "audit"), tableCount(conn, "journal"),
          tableCount(conn, "receipts"))
      }
      val (ownerRow, headClaim, auditClaim, journalClaim, receiptsClaim) = afterClaim
      val w05StateOk = ownerRow.exists((o, r) => o.contains("ana") && r == 1L) &&
        headClaim == 2L && auditClaim == 1L && journalClaim == 2L && receiptsClaim == 1L
      val anaReceipt = store.receipt(Ana, ClaimAnaCmd)
      val w05ReceiptOk = anaReceipt.exists(r =>
        r.outcomeKind == "claimed" && r.observedRev == 1L && r.observedOwner.isEmpty)
      checks.add("w05-claim-ana-rev0-to-1",
        w05Ok && w05StateOk && w05ReceiptOk,
        s"reply=${claim.reply.toString} head=$headClaim")
      if !(w05Ok && w05StateOk && w05ReceiptOk) then throw new M5Failure("claim-ana")

      // -- w06: teammate read + unavailable foreign-claim refusal ------------------------
      val raeLookup = store.lookup(Rae, target)
      val raeHistory = store.readRichHistory(Rae, ForestMain, NodeId("session:alpha-work"), None, 100)
      val raeClaim = store.submit(
        Command(ForestMain, Rae, ClaimRaeCmd, target, Intent.Claim(0L)))
      val raeReceipt = store.receipt(Rae, ClaimRaeCmd)
      val w06Ok = raeLookup.isDefined && raeHistory.events.nonEmpty &&
        raeClaim.reply == Reply.Unavailable && raeClaim.revision == -1L &&
        raeReceipt.exists(_.outcomeKind == "unavailable")
      checks.add("w06-teammate-read-and-unavailable", w06Ok,
        s"lookup=${bool(raeLookup.isDefined)} history=${raeHistory.events.length}")
      if !w06Ok then throw new M5Failure("teammate-read")

      // -- w07: foreign conflict + foreign release, NO automatic release ------------------
      val benClaim = store.submit(
        Command(ForestMain, Ben, ClaimBenCmd, target, Intent.Claim(0L)))
      val benRelease = store.submit(
        Command(ForestMain, Ben, RelBenCmd, target, Intent.Release(1L)))
      val afterForeign = withConn(ctx.env.url, ctx.env.user, ctx.env.password) { conn =>
        val owner = queryOne(conn,
          """SELECT owner_id, claim_rev FROM conversations
             | WHERE forest_id = ? AND conversation_id = ?""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, target.value)
          } { rs => (Option(rs.getString(1)), rs.getLong(2)) }
        val head = queryOne(conn, "SELECT head FROM forests WHERE forest_id = ?".stripMargin) { ps =>
          ps.setString(1, ForestMain.value)
        }(_.getLong(1)).getOrElse(-1L)
        (owner, head, tableCount(conn, "audit"), tableCount(conn, "journal"))
      }
      val (ownerAfterForeign, headForeign, auditForeign, journalForeign) = afterForeign
      val w07Ok =
        benClaim.reply == Reply.Conflict(Ownership.Owned(Ana), 1L) &&
        benRelease.reply == Reply.NotOwner(1L) &&
        ownerAfterForeign.exists((ownerId, rev) => ownerId.contains("ana") && rev == 1L) &&
        headForeign == 2L && auditForeign == 4L && journalForeign == 2L
      checks.add("w07-foreign-conflict-no-auto-release", w07Ok,
        s"conflict=${benClaim.reply.toString} release=${benRelease.reply.toString}")
      if !w07Ok then throw new M5Failure("foreign-conflict")

      // -- w08: the ana claim replays idempotently (durable receipt; no new effect) --------
      val replay = store.submit(Command(ForestMain, Ana, ClaimAnaCmd, target, Intent.Claim(0L)))
      val afterReplay = withConn(ctx.env.url, ctx.env.user, ctx.env.password) { conn =>
        (tableCount(conn, "receipts"), tableCount(conn, "audit"),
          tableCount(conn, "journal"),
          queryOne(conn, "SELECT head FROM forests WHERE forest_id = ?".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
          }(_.getLong(1)).getOrElse(-1L))
      }
      val (receiptsReplay, auditReplay, journalReplay, headReplay) = afterReplay
      val w08Ok = replay.replayed && replay.reply == Reply.Claimed(1L) && replay.revision == 1L &&
        receiptsReplay == receiptsClaim + 3L && // rae + ben conflict + ben release added since
        auditReplay == auditForeign && journalReplay == journalForeign && headReplay == headForeign
      checks.add("w08-claim-replay-idempotent", w08Ok,
        s"replayed=${replay.replayed} receipts=$receiptsReplay")
      if !w08Ok then throw new M5Failure("claim-replay")

      // -- w09: fake-only Plant reserved through the REAL creation store -------------------
      val plantOutcome = store.plant(
        Plant(ForestMain, Ana, PlantAnaCmd, Oak, "scout"), PlantUuid, PlantNowMillis)
      val plantView = plantOutcome.view
      val w09Ok = plantView.isDefined && plantView.get.phase == CreationPhase.Pending &&
        !plantOutcome.replayed && plantView.get.uuid == PlantUuid &&
        plantView.get.conversationId == PlantConversationId
      val afterPlant = withConn(ctx.env.url, ctx.env.user, ctx.env.password) { conn =>
        val creation = queryOne(conn,
          """SELECT phase, dispatch_state, attempts, planted_at FROM creations
             | WHERE forest_id = ? AND uuid = ?""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, PlantUuid)
          } { rs =>
            (rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4))
          }
        val convExists = queryOne(conn,
          "SELECT 1 FROM conversations WHERE forest_id = ? AND conversation_id = ?".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, PlantConversationId.value)
          }(_ => ()).isDefined
        (creation, convExists, tableCount(conn, "audit"), tableCount(conn, "creation_refusals"))
      }
      val (creationRow, convExists, auditPlant, refusals) = afterPlant
      val w09StateOk = creationRow.exists { (phase, dispatch, attempts, plantedAt) =>
        phase == "pending" && dispatch == "queued" && attempts == 0L && plantedAt == PlantNowMillis
      } && !convExists && auditPlant == auditForeign + 1L && refusals == 0L
      checks.add("w09-plant-pending-reserved", w09Ok && w09StateOk,
        s"phase=${creationRow.map(_._1).getOrElse("?")}")
      if !(w09Ok && w09StateOk) then throw new M5Failure("plant-reserve")

      // -- w10: dispatch via the REAL takeWork (CAS attempt token) --------------------------
      val jobs = store.takeWork(ForestMain, 1, TakeNowMillis)
      val w10Ok = jobs.length == 1 && jobs.head.uuid == PlantUuid && jobs.head.attempt == 1L &&
        jobs.head.conversationId == PlantConversationId && jobs.head.workspaceId == Oak
      val dispatched = withConn(ctx.env.url, ctx.env.user, ctx.env.password) { conn =>
        queryOne(conn,
          """SELECT dispatch_state, attempts, dispatched_at FROM creations
             | WHERE forest_id = ? AND uuid = ?""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, PlantUuid)
          } { rs => (rs.getString(1), rs.getLong(2), rs.getLong(3)) }
      }
      val w10StateOk = dispatched.exists((d, a, t) =>
        d == "dispatched" && a == 1L && t == TakeNowMillis)
      checks.add("w10-plant-dispatched-takework", w10Ok && w10StateOk,
        s"jobs=${jobs.length}")
      if !(w10Ok && w10StateOk) then throw new M5Failure("plant-dispatch")

      // -- w11: EXACTLY ONE create in the durable run-private FAKE ledger, NO settle --------
      val adapter = new LedgerCanvasAdapter(ctx.ledgerPath)
      val createReply = adapter.create(CanvasCreateRequest(
        forestId = ForestMain.value,
        uuid = PlantUuid,
        conversationId = PlantConversationId.value,
        workspaceId = Oak.value,
        profile = "scout",
      )).unsafeRunSync()
      val ledgerCount = ledgerLineCount(ctx.ledgerPath)
      val ledgerBindings = adapter.entries
      val afterCreate = withConn(ctx.env.url, ctx.env.user, ctx.env.password) { conn =>
        queryOne(conn,
          """SELECT phase, dispatch_state, attempts, settled_at FROM creations
             | WHERE forest_id = ? AND uuid = ?""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, PlantUuid)
          } { rs => (rs.getString(1), rs.getString(2), rs.getLong(3), optLong(rs, 4)) }
      }
      val w11Ok = createReply == CanvasCreateReply.Accepted && ledgerCount == 1L &&
        ledgerBindings.toList == List((PlantUuid, Oak.value, "scout")) &&
        afterCreate.exists((phase, dispatch, attempts, settled) =>
          phase == "pending" && dispatch == "dispatched" && attempts == 1L && settled.isEmpty)
      checks.add("w11-ledger-exactly-one-create", w11Ok,
        s"ledger=$ledgerCount reply=${createReply.toString}")
      if !w11Ok then throw new M5Failure("ledger-create")

      // -- w12: read-only abandoned rediscovery (state unchanged; still one create) ---------
      val abandoned = store.abandoned(ForestMain, TakeNowMillis, 32)
      val afterAbandoned = withConn(ctx.env.url, ctx.env.user, ctx.env.password) { conn =>
        queryOne(conn,
          """SELECT phase, dispatch_state, attempts FROM creations
             | WHERE forest_id = ? AND uuid = ?""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, PlantUuid)
          } { rs => (rs.getString(1), rs.getString(2), rs.getLong(3)) }
      }
      val w12Ok = abandoned.length == 1 && abandoned.head.attempt == 1L &&
        abandoned.head.uuid == PlantUuid &&
        afterAbandoned.exists((phase, dispatch, attempts) =>
          phase == "pending" && dispatch == "dispatched" && attempts == 1L) &&
        ledgerLineCount(ctx.ledgerPath) == 1L
      checks.add("w12-abandoned-rediscovery-readonly", w12Ok, s"found=${abandoned.length}")
      if !w12Ok then throw new M5Failure("abandoned-rediscovery")

      // -- w13: durable summary (bounded counts only) ---------------------------------------
      val summary = withConn(ctx.env.url, ctx.env.user, ctx.env.password) { conn =>
        Map(
          "receipts" -> tableCount(conn, "receipts"),
          "audit" -> tableCount(conn, "audit"),
          "journal" -> tableCount(conn, "journal"),
          "creations" -> tableCount(conn, "creations"),
          "creation_refusals" -> tableCount(conn, "creation_refusals"),
          "ingest_events" -> tableCount(conn, "ingest_events"),
          "node_events" -> tableCount(conn, "node_events"),
          "head" -> queryOne(conn, "SELECT head FROM forests WHERE forest_id = ?".stripMargin) { ps =>
              ps.setString(1, ForestMain.value)
            }(_.getLong(1)).getOrElse(-1L),
        )
      }
      val w13Ok = summary("receipts") == 4L && summary("audit") == 5L &&
        summary("journal") == 2L && summary("creations") == 1L &&
        summary("creation_refusals") == 0L && summary("ingest_events") == eventsExpected + 1L &&
        summary("node_events") == eventsExpected + 1L && summary("head") == 2L &&
        ledgerLineCount(ctx.ledgerPath) == 1L
      checks.add("w13-durable-summary", w13Ok,
        summary.map((k, v) => s"$k=$v").mkString(" "))
      summary.foreach((k, v) => checks.count(s"write.$k", v))
      if !w13Ok then throw new M5Failure("durable-summary")
    finally
      store.close()

  private def bool(b: Boolean): String = if b then "1" else "0"

end M5RehearsalWrite