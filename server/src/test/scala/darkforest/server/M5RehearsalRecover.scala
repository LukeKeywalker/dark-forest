package darkforest.server

import cats.effect.IO
import cats.effect.std.Semaphore
import cats.effect.unsafe.implicits.global
import darkforest.core.{ActorId, Command, CommandId, CreationConfig, CreationStore, CreationView, ConversationId, ForestId, Intent, OutboxJob, Ownership, Plant, PlantOutcome, Reply, SettleOutcome, SettleReply, WorkspaceId}
import darkforest.postgres.PgStore
import darkforest.server.M5Rehearsal.*
import M5RehearsalSupport.*
import java.nio.file.Files
import scala.concurrent.duration.*

/** Test-side counting decorator over the REAL [[darkforest.core.CreationStore]]: gives the
 *  rehearsal BOUNDED OBSERVABLE proof that the worker actually STARTED and ran its recovery
 *  and poll ticks — a NON-START is never counted as completion. Every call delegates to the
 *  real store; only `abandoned`/`takeWork` are counted. No production code is touched. */
private[server] final class CountingCreationStore(underlying: CreationStore) extends CreationStore {
  private val abandonedSeen = new java.util.concurrent.atomic.AtomicInteger(0)
  private val takeWorkSeen = new java.util.concurrent.atomic.AtomicInteger(0)
  def abandonedCount: Int = abandonedSeen.get
  def takeWorkCount: Int = takeWorkSeen.get
  def plant(p: Plant, uuid: String, nowMillis: Long): PlantOutcome =
    underlying.plant(p, uuid, nowMillis)
  def status(actor: ActorId, forestId: ForestId, commandId: CommandId): Option[CreationView] =
    underlying.status(actor, forestId, commandId)
  def reconcile(forestId: ForestId, uuid: String): Option[CreationView] =
    underlying.reconcile(forestId, uuid)
  def takeWork(forestId: ForestId, limit: Int, nowMillis: Long): List[OutboxJob] = {
    takeWorkSeen.incrementAndGet()
    underlying.takeWork(forestId, limit, nowMillis)
  }
  def abandoned(forestId: ForestId, dispatchedThroughMillis: Long, limit: Int): List[OutboxJob] = {
    abandonedSeen.incrementAndGet()
    underlying.abandoned(forestId, dispatchedThroughMillis, limit)
  }
  def plantChoices(actor: ActorId, forestId: ForestId): List[(WorkspaceId, String)] =
    underlying.plantChoices(actor, forestId)
  def settle(forestId: ForestId, uuid: String, expectedAttempt: Long, outcome: SettleOutcome,
      nowMillis: Long): SettleReply =
    underlying.settle(forestId, uuid, expectedAttempt, outcome, nowMillis)
  override def close(): Unit = underlying.close()
}

/**
 * M5 rehearsal phase `recover` (DIRECT EXECUTOR C; tools/migration/runtime.md §7).
 *
 * H has dumped the post-write `darkforest` and restored it into the FIXED `m5_restore`
 * database (H owns that lifecycle; this phase never dumps/restores). Scenario coverage:
 *
 *   - r01 run-private artifacts: the durable FAKE ledger carries EXACTLY ONE create line
 *     (the write-phase interrupt left the reservation pending-dispatched);
 *   - r02 the restored copy holds the post-write authoritative state (creation
 *     pending/dispatched/attempts 1, alpha owned by ana rev 1, bounded durable counts) and
 *     the authoritative `darkforest` is in the SAME end state; the planted conversation does
 *     NOT yet exist on EITHER copy (the write interrupted before settle);
 *   - r03 restore fidelity: deterministic content digests of EVERY allowlisted table are
 *     equal between the authoritative PG and the restored copy (row counts + sha256 only —
 *     never content);
 *   - r04 the REAL [[CreationWorker]] startup recovery runs against `m5_restore` with the
 *     SAME run-private FAKE ledger: the recovery tick rediscovers the abandoned dispatched
 *     job through the read-only `abandoned` path and reconciles it with a SAME-uuid
 *     LOOKUP-ONLY verdict — `Found` in the ledger settles Confirmed exactly once via the
 *     attempt CAS; recovery NEVER creates;
 *   - r05 confirm-once + decision-2 [M5-DEMO-CREATOR-20261224-0859] auto-claim evidence: the
 *     creation is confirmed exactly once (settled, attempts 1); the ORIGINAL requester (ana)
 *     holds owner rev 1 at the FIRST visible confirmation; EXACTLY ONE `confirmed` audit
 *     0->1 and ONE `create` journal 0->1 owner_after creator; NO synthetic claim
 *     receipt/audit/journal; head advances exactly ONCE; ledger STILL one create; teammate
 *     (rae) read parity; then a SECOND fresh store/worker startup on the restored copy proves
 *     the claim is held across restart with NO resend/reclaim/duplicate/lease-loss;
 *   - r06 the authoritative `darkforest` is untouched by recovery (its creation is still
 *     pending/dispatched);
 *   - r07 explicit owner release ONLY on the RESTORED copy: ana releases the RECOVERED
 *     creation (rev 1→2, owner NULL there); a same-command replay and a stale settle can NOT
 *     re-acquire; the existing alpha release test (ana releases alpha rev 1→2) is retained;
 *     the authoritative copy keeps ana/rev 1 with unchanged durable counts;
 *   - r08 final invariance: the authoritative digests are re-taken and equal to the r03
 *     snapshot — the recover phase wrote NOTHING to `darkforest`.
 *
 * No network, no real Canvas: the only "remote" record is the durable run-private ledger.
 */
object M5RehearsalRecover:

  /** Bounded confirm-wait budget: 400 polls × 25 ms = 10 s (recovery runs at startup). */
  private val ConfirmPolls = 400
  private val ConfirmSleepMs = 25L

  def execute(ctx: PhaseContext): Unit =
    val checks = ctx.checks
    val oracle = ctx.oracle

    // -- r01: run-private ledger carries EXACTLY ONE create ----------------------------
    val ledgerCount0 = ledgerLineCount(ctx.ledgerPath)
    val ledgerBindings0 = new LedgerCanvasAdapter(ctx.ledgerPath).entries
    val r01Ok = ledgerCount0 == 1L &&
      ledgerBindings0 == List((PlantUuid, Oak.value, "scout"))
    checks.add("r01-ledger-exactly-one", r01Ok, s"lines=$ledgerCount0")
    if !r01Ok then throw new M5Failure("ledger-precondition")

    val restoreStore = new PgStore(ctx.env.restoreUrl, ctx.env.user, ctx.env.password)
    try
      // -- r02: restored copy + authoritative end state ---------------------------------
      val restoredState = withConn(ctx.env.restoreUrl, ctx.env.user, ctx.env.password) { conn =>
        val creation = queryOne(conn,
          """SELECT phase, dispatch_state, attempts, dispatched_at, settled_at FROM creations
             | WHERE forest_id = ? AND uuid = ?""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, PlantUuid)
          } { rs =>
            (rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4), optLong(rs, 5))
          }
        val owner = queryOne(conn,
          """SELECT owner_id, claim_rev FROM conversations
             | WHERE forest_id = ? AND conversation_id = ?""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, ClaimTargetCanvas)
          } { rs => (Option(rs.getString(1)), rs.getLong(2)) }
        val head = queryOne(conn, "SELECT head FROM forests WHERE forest_id = ?".stripMargin) { ps =>
          ps.setString(1, ForestMain.value)
        }(_.getLong(1)).getOrElse(-1L)
        // NO planted conversation before confirmation (the write interrupted before settle).
        val planted = queryOne(conn,
          "SELECT 1 FROM conversations WHERE forest_id = ? AND conversation_id = ?".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, PlantConversationId.value)
          }(_ => ()).isDefined
        (creation, owner, head, planted,
          tableCount(conn, "receipts"), tableCount(conn, "audit"), tableCount(conn, "journal"))
      }
      val authoritativeState = withConn(ctx.env.url, ctx.env.user, ctx.env.password) { conn =>
        val creation = queryOne(conn,
          """SELECT phase, dispatch_state, attempts FROM creations
             | WHERE forest_id = ? AND uuid = ?""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, PlantUuid)
          } { rs => (rs.getString(1), rs.getString(2), rs.getLong(3)) }
        val owner = queryOne(conn,
          """SELECT owner_id, claim_rev FROM conversations
             | WHERE forest_id = ? AND conversation_id = ?""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, ClaimTargetCanvas)
          } { rs => (Option(rs.getString(1)), rs.getLong(2)) }
        val planted = queryOne(conn,
          "SELECT 1 FROM conversations WHERE forest_id = ? AND conversation_id = ?".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, PlantConversationId.value)
          }(_ => ()).isDefined
        (creation, owner, planted)
      }
      val (rc, ro, rhead, rplanted, rreceipts, raudit, rjournal) = restoredState
      val r02Ok =
        rc.exists((phase, dispatch, attempts, dispatchedAt, settled) =>
          phase == "pending" && dispatch == "dispatched" && attempts == 1L &&
          dispatchedAt == TakeNowMillis && settled.isEmpty) &&
        ro.exists((o, rev) => o.contains("ana") && rev == 1L) &&
        !rplanted &&
        rhead == 2L && rreceipts == 4L && raudit == 5L && rjournal == 2L &&
        authoritativeState._1.exists((p, d, a) => p == "pending" && d == "dispatched" && a == 1L) &&
        authoritativeState._2.exists((o, rev) => o.contains("ana") && rev == 1L) &&
        !authoritativeState._3
      checks.add("r02-restored-end-state", r02Ok,
        s"head=$rhead receipts=$rreceipts audit=$raudit journal=$rjournal planted=0")
      if !r02Ok then throw new M5Failure("restored-state")

      // -- r03: restore fidelity (digests; counts + sha256 only, never content) ----------
      val digestSnapshot = DigestTables.map { (table, orderBy) =>
        val base = withConn(ctx.env.url, ctx.env.user, ctx.env.password) { conn =>
          tableDigest(conn, table, safeOrderBy(orderBy))
        }
        val restored = withConn(ctx.env.restoreUrl, ctx.env.user, ctx.env.password) { conn =>
          tableDigest(conn, table, safeOrderBy(orderBy))
        }
        table -> (base, restored)
      }.toMap
      val digestOk = digestSnapshot.forall { case (_, (base, restored)) => base == restored }
      val digestMismatch = digestSnapshot.collect { case (t, (b, r)) if b != r => t }.toList.sorted
      checks.add("r03-restore-digest-parity", digestOk,
        s"tables=${DigestTables.length} mismatches=${digestMismatch.length}")
      if !digestOk then throw new M5Failure("restore-digest-mismatch")

      // -- r04: REAL CreationWorker startup recovery against m5_restore -------------------
      // The SAME run-private FAKE ledger: lookup-only recovery; Found settles Confirmed
      // exactly once via the attempt CAS. The worker fiber is scoped: it is CANCELLED when
      // the confirm-wait completes (production resource semantics).
      val ledgerAdapter = new LedgerCanvasAdapter(ctx.ledgerPath)
      val workerCtx = CreationWorker.WorkerContext(
        forestId = ForestMain,
        store = restoreStore,
        adapter = ledgerAdapter,
        dbPermits = Semaphore[IO](1L).unsafeRunSync(),
        pollMs = 50L,
        backoffMaxMs = 200L,
        recoverMs = 100L,
        callTimeoutMs = 5000L,
        plantConfig = CreationConfig.Synthetic,
      )
      CreationWorker.resource(workerCtx).use { _ =>
        waitUntilConfirmed(ctx)
      }.unsafeRunSync()
      checks.add("r04-worker-startup-recovery", true, "phase=started+recovered")

      // -- r05: confirm-once + decision-2 auto-claim evidence -----------------------------
      // First visible confirmation (incl. the recovered job): the persisted ORIGINAL requester
      // (ana) holds owner rev 1; EXACTLY ONE `confirmed` audit 0->1 and ONE `create` journal
      // 0->1 owner_after creator; NO synthetic claim receipt/audit/journal; head advances
      // exactly ONCE; ledger STILL one create; teammate (rae) read parity.
      val confirmedState = withConn(ctx.env.restoreUrl, ctx.env.user, ctx.env.password) { conn =>
        val creation = queryOne(conn,
          """SELECT phase, dispatch_state, attempts, settled_at, actor_id FROM creations
             | WHERE forest_id = ? AND uuid = ?""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, PlantUuid)
          } { rs => (rs.getString(1), rs.getString(2), rs.getLong(3), optLong(rs, 4),
            rs.getString(5)) }
        val conversation = queryOne(conn,
          """SELECT status, archived, hidden, owner_id, claim_rev FROM conversations
             | WHERE forest_id = ? AND conversation_id = ?""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, PlantConversationId.value)
          } { rs =>
            (rs.getString(1), rs.getBoolean(2), rs.getBoolean(3),
              Option(rs.getString(4)), rs.getLong(5))
          }
        val auditConfirmed = queryList(conn,
          """SELECT actor_id, rev_before, rev_after FROM audit
             | WHERE forest_id = ? AND conversation_id = ? AND outcome_kind = 'confirmed'""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, PlantConversationId.value)
          }(rs => (rs.getString(1), rs.getLong(2), rs.getLong(3)))
        val journalCreate = queryList(conn,
          """SELECT rev_before, rev_after, owner_after, commit_head FROM journal
             | WHERE forest_id = ? AND conversation_id = ? AND op = 'create'""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, PlantConversationId.value)
          }(rs => (rs.getLong(1), rs.getLong(2), Option(rs.getString(3)), rs.getLong(4)))
        val rootNode = queryOne(conn,
          """SELECT COUNT(*) FROM nodes
             | WHERE forest_id = ? AND node_id = ? AND kind = 'Root' AND parent_id IS NULL""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, PlantConversationId.value)
          }(_.getLong(1)).getOrElse(-1L)
        val flatRow = queryOne(conn,
          "SELECT COUNT(*) FROM node_flat WHERE forest_id = ? AND node_id = ?".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, PlantConversationId.value)
          }(_.getLong(1)).getOrElse(-1L)
        val head = queryOne(conn, "SELECT head FROM forests WHERE forest_id = ?".stripMargin) { ps =>
          ps.setString(1, ForestMain.value)
        }(_.getLong(1)).getOrElse(-1L)
        (creation, conversation, auditConfirmed, journalCreate, rootNode, flatRow, head,
          tableCount(conn, "receipts"), tableCount(conn, "creations"))
      }
      val ledgerCount1 = ledgerLineCount(ctx.ledgerPath)
      // Teammate read parity: the PUBLIC view carries the SAME exact owner/rev, not merely a
      // defined result (ownership == Owned(ana) at claimRev 1).
      val teammateRead = restoreStore.lookup(Rae, PlantConversationId).exists { st =>
        st.ownership == Ownership.Owned(Ana) && st.claimRev == 1L
      }
      val (cc, cv, auditRows, journalRows, rootNode, flatRow, head1, receipts1, creations1) =
        confirmedState
      val confirmOnceOk =
        cc.exists((phase, dispatch, attempts, settled, actorId1) =>
          phase == "confirmed" && dispatch == "settled" && attempts == 1L && settled.isDefined &&
          actorId1 == Ana.value) &&
        cv.exists((status, archived, hidden, owner, rev) =>
          status == "Growing" && !archived && !hidden &&
          owner.contains(Ana.value) && rev == 1L) &&
        auditRows == List(("ana", 0L, 1L)) &&
        journalRows == List((0L, 1L, Some("ana"), head1)) &&
        rootNode == 1L && flatRow == 1L &&
        head1 == 3L && receipts1 == 4L && creations1 == 1L &&
        ledgerCount1 == 1L && teammateRead
      // Decision 2: the claim is held until explicit owner release, EVEN ACROSS RESTART. Force
      // a SECOND fresh store/worker startup on the restored copy: NO resend (ledger 1), NO
      // reclaim/duplicate (audit/journal/receipts unchanged), NO lease loss (attempts 1,
      // settled), owner STILL the original requester at rev 1.
      val secondStore = new PgStore(ctx.env.restoreUrl, ctx.env.user, ctx.env.password)
      // Counting decorator over the REAL store: the bounded wait below observes the worker's
      // OWN recovery+poll ticks, so a NON-START can never masquerade as completion.
      val countingStore = new CountingCreationStore(secondStore)
      var workerStarted = false
      val restartOk =
        try
          val secondCtx = CreationWorker.WorkerContext(
            forestId = ForestMain,
            store = countingStore,
            adapter = new LedgerCanvasAdapter(ctx.ledgerPath),
            dbPermits = Semaphore[IO](1L).unsafeRunSync(),
            pollMs = 50L,
            backoffMaxMs = 200L,
            recoverMs = 100L,
            callTimeoutMs = 5000L,
            plantConfig = CreationConfig.Synthetic,
          )
          // BOUNDED OBSERVABLE completion: wait (<= ~2s) until the REAL worker has provably
          // run at least one full recovery+poll step. Replaces the arbitrary sleep(300ms);
          // a NON-START leaves the counters at 0 and FAILS closed.
          workerStarted = CreationWorker.resource(secondCtx).use { _ =>
            def poll(remaining: Int): IO[Boolean] =
              if countingStore.abandonedCount >= 1 && countingStore.takeWorkCount >= 1 then
                IO.pure(true)
              else if remaining <= 0 then IO.pure(false)
              else IO.sleep(20.millis) >> poll(remaining - 1)
            poll(100)
          }.unsafeRunSync()
          val abandoned2 = secondStore.abandoned(ForestMain, TakeNowMillis, 32).length
          withConn(ctx.env.restoreUrl, ctx.env.user, ctx.env.password) { conn =>
            val creation = queryOne(conn,
              """SELECT phase, dispatch_state, attempts, settled_at, actor_id FROM creations
                 | WHERE forest_id = ? AND uuid = ?""".stripMargin) { ps =>
                ps.setString(1, ForestMain.value)
                ps.setString(2, PlantUuid)
              } { rs => (rs.getString(1), rs.getString(2), rs.getLong(3), optLong(rs, 4),
                rs.getString(5)) }
            val owner = queryOne(conn,
              """SELECT owner_id, claim_rev FROM conversations
                 | WHERE forest_id = ? AND conversation_id = ?""".stripMargin) { ps =>
                ps.setString(1, ForestMain.value)
                ps.setString(2, PlantConversationId.value)
              } { rs => (Option(rs.getString(1)), rs.getLong(2)) }
            val head = queryOne(conn, "SELECT head FROM forests WHERE forest_id = ?".stripMargin) { ps =>
              ps.setString(1, ForestMain.value)
            }(_.getLong(1)).getOrElse(-1L)
            (creation, owner, head, abandoned2,
              tableCount(conn, "receipts"), tableCount(conn, "audit"), tableCount(conn, "journal"),
              ledgerLineCount(ctx.ledgerPath))
          }
        finally secondStore.close()
      val (rc2, ro2, head2, abandoned2, receipts2, audit2, journal2, ledger2) = restartOk
      val restartSurvivalOk =
        rc2.exists((phase, dispatch, attempts, settled, actorId2) =>
          phase == "confirmed" && dispatch == "settled" && attempts == 1L && settled.isDefined &&
          actorId2 == Ana.value) &&
        ro2.exists((o, rev) => o.contains(Ana.value) && rev == 1L) &&
        workerStarted &&
        head2 == 3L && abandoned2 == 0 && receipts2 == 4L && audit2 == 6L && journal2 == 3L &&
        ledger2 == 1L
      checks.add("r05-confirm-once", confirmOnceOk && restartSurvivalOk,
        s"head=$head1 receipts=$receipts1 ledger=$ledgerCount1 restartHead=$head2")
      if !(confirmOnceOk && restartSurvivalOk) then throw new M5Failure("confirm-once")

      // -- r06: the authoritative copy was NOT touched by recovery -------------------------
      val authoritativeAfter = withConn(ctx.env.url, ctx.env.user, ctx.env.password) { conn =>
        queryOne(conn,
          """SELECT phase, dispatch_state, attempts FROM creations
             | WHERE forest_id = ? AND uuid = ?""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, PlantUuid)
          } { rs => (rs.getString(1), rs.getString(2), rs.getLong(3)) }
      }
      val r06Ok = authoritativeAfter.exists((p, d, a) =>
        p == "pending" && d == "dispatched" && a == 1L)
      checks.add("r06-authoritative-untouched", r06Ok, "authoritative=pending-dispatched")
      if !r06Ok then throw new M5Failure("authoritative-mutated")

      // -- r07: explicit owner release ONLY on the RESTORED copy (recovered creation) --------
      // Decision 2: the auto-claim is held until explicit owner release. ana releases the
      // RECOVERED creation (rev 1→2, owner NULL there); a same-command replay and a stale
      // settle can NOT re-acquire. The existing alpha release test is retained; the
      // authoritative copy is untouched.
      val plantRelease = restoreStore.submit(Command(
        ForestMain, Ana, RelAnaPlantRestoreCmd,
        PlantConversationId, Intent.Release(1L)))
      val afterPlantRelease = withConn(ctx.env.restoreUrl, ctx.env.user, ctx.env.password) { conn =>
        val owner = queryOne(conn,
          """SELECT owner_id, claim_rev FROM conversations
             | WHERE forest_id = ? AND conversation_id = ?""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, PlantConversationId.value)
          } { rs => (Option(rs.getString(1)), rs.getLong(2)) }
        val head = queryOne(conn, "SELECT head FROM forests WHERE forest_id = ?".stripMargin) { ps =>
          ps.setString(1, ForestMain.value)
        }(_.getLong(1)).getOrElse(-1L)
        (owner, head, tableCount(conn, "receipts"), tableCount(conn, "audit"),
          tableCount(conn, "journal"))
      }
      // Same-command replay: recorded outcome, ZERO new effect, no re-acquire.
      val plantReplay = restoreStore.submit(Command(
        ForestMain, Ana, RelAnaPlantRestoreCmd,
        PlantConversationId, Intent.Release(1L)))
      // Stale settlement: the creation is already confirmed/settled; the attempt CAS refuses
      // and NO re-claim ever happens (decision 2: replay after release is terminal).
      val staleSettle = restoreStore.settle(
        ForestMain, PlantUuid, 1L, SettleOutcome.Confirmed, TakeNowMillis)
      val afterStale = withConn(ctx.env.restoreUrl, ctx.env.user, ctx.env.password) { conn =>
        val owner = queryOne(conn,
          """SELECT owner_id, claim_rev FROM conversations
             | WHERE forest_id = ? AND conversation_id = ?""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, PlantConversationId.value)
          } { rs => (Option(rs.getString(1)), rs.getLong(2)) }
        val head = queryOne(conn, "SELECT head FROM forests WHERE forest_id = ?".stripMargin) { ps =>
          ps.setString(1, ForestMain.value)
        }(_.getLong(1)).getOrElse(-1L)
        (owner, head, tableCount(conn, "receipts"), tableCount(conn, "audit"),
          tableCount(conn, "journal"))
      }
      // Retained existing alpha release test: ana releases alpha on the restored copy only.
      val alphaRelease = restoreStore.submit(Command(
        ForestMain, Ana, RelAnaRestoreCmd,
        ConversationId(ClaimTargetCanvas), Intent.Release(1L)))
      val afterAlphaRelease = withConn(ctx.env.restoreUrl, ctx.env.user, ctx.env.password) { conn =>
        val owner = queryOne(conn,
          """SELECT owner_id, claim_rev FROM conversations
             | WHERE forest_id = ? AND conversation_id = ?""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, ClaimTargetCanvas)
          } { rs => (Option(rs.getString(1)), rs.getLong(2)) }
        val head = queryOne(conn, "SELECT head FROM forests WHERE forest_id = ?".stripMargin) { ps =>
          ps.setString(1, ForestMain.value)
        }(_.getLong(1)).getOrElse(-1L)
        (owner, head)
      }
      val authoritativeUnchanged = withConn(ctx.env.url, ctx.env.user, ctx.env.password) { conn =>
        val owner = queryOne(conn,
          """SELECT owner_id, claim_rev FROM conversations
             | WHERE forest_id = ? AND conversation_id = ?""".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, ClaimTargetCanvas)
          } { rs => (Option(rs.getString(1)), rs.getLong(2)) }
        val head = queryOne(conn, "SELECT head FROM forests WHERE forest_id = ?".stripMargin) { ps =>
          ps.setString(1, ForestMain.value)
        }(_.getLong(1)).getOrElse(-1L)
        (owner, head, tableCount(conn, "receipts"), tableCount(conn, "audit"),
          tableCount(conn, "journal"))
      }
      val (aOwner, aHead, aReceipts, aAudit, aJournal) = authoritativeUnchanged
      val (prOwner, prHead, prReceipts, prAudit, prJournal) = afterPlantRelease
      val (ssOwner, ssHead, ssReceipts, ssAudit, ssJournal) = afterStale
      val (arOwner, arHead) = afterAlphaRelease
      val r07Ok =
        plantRelease.reply == Reply.Released(2L) && !plantRelease.replayed &&
        plantRelease.revision == 2L &&
        prOwner.exists((o, rev) => o.isEmpty && rev == 2L) && prHead == 4L &&
        prReceipts == 5L && prAudit == 7L && prJournal == 4L &&
        plantReplay.replayed && plantReplay.reply == Reply.Released(2L) &&
        ssOwner.exists((o, rev) => o.isEmpty && rev == 2L) && ssHead == 4L &&
        ssReceipts == 5L && ssAudit == 7L && ssJournal == 4L &&
        staleSettle == SettleReply.Stale &&
        alphaRelease.reply == Reply.Released(2L) && !alphaRelease.replayed &&
        alphaRelease.revision == 2L &&
        arOwner.exists((o, rev) => o.isEmpty && rev == 2L) && arHead == 5L &&
        aOwner.exists((o, rev) => o.contains("ana") && rev == 1L) &&
        aHead == 2L && aReceipts == 4L && aAudit == 5L && aJournal == 2L
      checks.add("r07-release-restored-only", r07Ok,
        s"plant=${plantRelease.reply.toString} replayed=${plantReplay.replayed} " +
        s"stale=${staleSettle.toString} alpha=${alphaRelease.reply.toString} head=$arHead")
      if !r07Ok then throw new M5Failure("release-scope")

      // -- r08: final invariance — authoritative digests AND exact counts are unchanged -----
      val finalState = withConn(ctx.env.url, ctx.env.user, ctx.env.password) { conn =>
        val head = queryOne(conn, "SELECT head FROM forests WHERE forest_id = ?".stripMargin) { ps =>
          ps.setString(1, ForestMain.value)
        }(_.getLong(1)).getOrElse(-1L)
        val planted = queryOne(conn,
          "SELECT 1 FROM conversations WHERE forest_id = ? AND conversation_id = ?".stripMargin) { ps =>
            ps.setString(1, ForestMain.value)
            ps.setString(2, PlantConversationId.value)
          }(_ => ()).isDefined
        (head, planted, tableCount(conn, "receipts"), tableCount(conn, "audit"),
          tableCount(conn, "journal"))
      }
      val (fHead, fPlanted, fReceipts, fAudit, fJournal) = finalState
      val finalDigests = DigestTables.map { (table, orderBy) =>
        table -> withConn(ctx.env.url, ctx.env.user, ctx.env.password) { conn =>
          tableDigest(conn, table, safeOrderBy(orderBy))
        }
      }.toMap
      val countsUnchanged =
        fHead == 2L && !fPlanted && fReceipts == 4L && fAudit == 5L && fJournal == 2L
      val invariantOk = countsUnchanged && DigestTables.forall { (table, _) =>
        finalDigests(table) == digestSnapshot(table)._1
      }
      checks.add("r08-authoritative-invariant", invariantOk,
        s"tables=${DigestTables.length} head=$fHead receipts=$fReceipts audit=$fAudit journal=$fJournal")
      if !invariantOk then throw new M5Failure("authoritative-not-invariant")
    finally
      restoreStore.close()

  /** Bounded wait until the restored creation is confirmed (recovery runs at startup). */
  private def waitUntilConfirmed(ctx: PhaseContext): IO[Unit] =
    def poll(remaining: Int): IO[Unit] =
      IO.blocking {
        withConn(ctx.env.restoreUrl, ctx.env.user, ctx.env.password) { conn =>
          queryOne(conn,
            "SELECT phase FROM creations WHERE forest_id = ? AND uuid = ?".stripMargin) { ps =>
              ps.setString(1, ForestMain.value)
              ps.setString(2, PlantUuid)
            }(_.getString(1))
        }
      }.flatMap {
        case Some("confirmed") => IO.unit
        case _ =>
          if remaining <= 0 then
            IO.raiseError(new M5Failure("recover-confirm-timeout"))
          else IO.sleep(ConfirmSleepMs.millis) *> poll(remaining - 1)
      }
    poll(ConfirmPolls)

end M5RehearsalRecover