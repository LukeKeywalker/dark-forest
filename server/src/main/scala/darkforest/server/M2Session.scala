package darkforest.server

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import darkforest.core.{ActorId, CursorScopeMismatch, ForestId, ForestReadStore, ReadPolicy, ResolveResult, RoutingStamp, WindowPage}
import darkforest.screen.m2.{BandKind, ZoomStage}
import darkforest.wire.{Counter, M2ClientFrame, M2Codec, M2NodeRecord, M2PatchOp, M2Protocol, M2ResetReason, M2ServerFrame, ResolveStatus}
import fs2.Stream

import java.nio.charset.StandardCharsets
import java.time.Instant
import scala.concurrent.duration.*
import scala.util.control.NonFatal

/**
 * One authenticated connection's M2 progressive controller (browser/m2-contract.md,
 * AMENDED; server/m2-contract.md).
 *
 * ONE window subscription slot + ONE independent history slot per connection (each its
 * own subId/generation; exact-generation frames only; a newer generation cancels
 * superseded work AND drops its queued content; late frames are discarded before
 * state changes).
 *
 * Snapshot: ONE short REPEATABLE READ (a single bounded [[ForestReadStore.window]] call
 * with the extended request) partitioned by stable absolute slot into geometry (anchor
 * area + ~one screen, NO labels), labels (the SAME slots enriched — the client places by
 * slot, so no row is duplicated) and overscan (the remaining surrounding rows, including
 * before/after — never appended off-order). The ENTIRE bounded snapshot (incl. overscan)
 * is the diff base; every refresh re-reads with the SAME exact request. No polling runs
 * until the baseline is complete; ready installs the snapshot ATOMICALLY with
 * `page.head` as the cursor and the coverage sampled WITH the read — never a coverage
 * read after sending (that would drop commits between read and delivery).
 *
 * Credit: every ACKed frame (window parts/patches, history pages) has its ACTUAL encoded
 * UTF-8 bytes reserved atomically BEFORE enqueue against the per-socket bound (1 MiB
 * class INCLUDING the M1 command reserve), released by strict FIFO ACK matching (one
 * entry per bytes+through+subId+generation; history ACKs use through="0"). A no-ACK
 * reader is disconnected EXPLICITLY after the stall timeout — even when under budget;
 * healthy ACKers never are (the watchdog dies with the ledger). Superseded/unwatched/
 * purged slots release their credit and drop queued content.
 *
 * Change signals: ONE shared watcher ([[M2Runtime]]) samples (head, coverage) and
 * publishes them; per-connection pollers merge signal wakes, the server-wide CLOCK tick
 * (timer-driven stale-badge re-reads — head may be unchanged) and a local idle timer
 * that costs ZERO database reads. Journal gaps (coverage regression, head regression,
 * `covers` failure, empty coverage after pruning) reset BOTH slots with `journalGap`.
 * Grant/session revalidation purges scoped state, cancels work and drops queued content.
 *
 * Mutations stay on the M1 family: this class never executes claims; M1 `command`
 * frames are handled by [[WsSession]] and wake the shared journal watcher, which in
 * turn wakes every progressive connection through the signal bus.
 *
 * Threading: client frames are processed SEQUENTIALLY by the receive pipe, so frame
 * handlers never race each other; only the snapshot/stall/poller fibers share the
 * state Ref, and every fiber re-checks exact generation/subId before emitting or
 * updating state (no stale concurrent writes, no resurrected subscriptions). All
 * blocking store work runs on the runtime's bounded blocking pool.
 */
final class M2Session private (
    connId: String,
    actor: ActorId,
    deps: ServerDeps,
    readStore: ForestReadStore,
    runtime: M2Runtime,
    forestId: ForestId,
    sessionExpiry: Option[Instant],
    emitRaw: (String, Option[SlotTag], Int) => IO[Boolean],
    dropQueued: SlotTag => IO[Unit],
    onProtocolViolation: IO[Unit],
    onTerminate: Int => IO[Unit],
    /** M3-aware scope hook (M3-H-R2/R6): fired on EVERY VERIFIED scope check that did NOT
     *  purge for lostRead/lostWorkspace — changed OR unchanged grants — carrying `scopeChanged`
     *  so the negotiated M3 session can (R6) close a post-probe-marked socket once even on an
     *  unchanged scope, and (R2) re-check its announced choices on a changed one. `None` on
     *  stacks without an M3 session — the M1/M2 behavior of EVERY connection is byte-unchanged. */
    onScopeChange: Option[Boolean => IO[Unit]],
    /**
     * M4-J1 gate (wire/m4-contract.md §8.3, server/m4-reads.md §1): `true` ONLY for a
     * connection whose hello negotiated the `m2:m3:m4:` prefix (computed by [[WsSession]]).
     * When `false`, the optional additive read-extension frame keys (`Watch.view`,
     * `History.rich`) are treated as ABSENT — every M1–M3 behavior stays byte-identical
     * regardless of what the client sent. When `true`, the view state routes onto the
     * window request, `rich` routes the history slot through `readRichHistory`, and the
     * explicit synthetic `DF_M4_NOW_SECONDS` sweep clock (when configured) rides the read.
     */
    m4ReadsEnabled: Boolean,
    state: Ref[IO, M2SessionState],
    grantsCheckedAt: Ref[IO, Long],
    readPermits: cats.effect.std.Semaphore[IO],
    /** Serializes the ACTUAL scope checks: ONE auth query at a time per session, so
     *  concurrent idle/signal/request paths cannot interleave queries or overwrite each
     *  other's epoch result. */
    authGate: cats.effect.std.Semaphore[IO],
    /** Serializes the poller's REFRESH branches (signal / sweep / forced clock) so that at
     *  most ONE refresh runs per socket at a time. Replaces the old `tickBusy` Ref that
     *  DROPPED a wake arriving while a refresh ran: a wake finding the gate held now WAITS
     *  (serialized behind at most ONE outstanding branch — cancellation-safe) instead of
     *  being dropped to the next sweep. */
    tickGate: cats.effect.std.Semaphore[IO],
    stalledFired: Ref[IO, Boolean],
):

  private val budgetBytes: Int =
    // The 1 MiB-class socket bound INCLUDES the command-result reserve (M1 results ride
    // the same outbound buffer); for tiny test budgets the reserve shrinks proportionally
    // so the bound stays meaningful.
    val configured = deps.config.m2PayloadBudgetBytes
    val reserve = math.min(M2Session.CommandReserveBytes, configured / 4)
    math.max(1024, configured - reserve)
  private val stallTimeout: FiniteDuration = FiniteDuration(deps.config.m2StallTimeoutMs, MILLISECONDS)
  private val revalidateNanos: Long = deps.config.m2RevalidateMs.max(50L) * 1000000L

  // ------------------------------------------------------------------ session/expiry gate

  /** Cheap expiry check before any request/change (no DB); prompt idle checks ride ticks. */
  private def checkSession: IO[Boolean] =
    // CLOSED-SESSION GUARD: once shutdown began, no handler may act (and NEVER install a
    // new slot — shutdown is once-only, so a post-shutdown install would leak its gauge
    // increment and run work on a dead session). The install paths ALSO re-check INSIDE
    // their state modify (this guard is the cheap early exit, not the race fix).
    state.get.flatMap { st =>
      if st.shuttingDown then IO.pure(false)
      else sessionExpiry match
        case Some(expiry) if !Instant.now().isBefore(expiry) =>
          logClose("sessionExpired") *>
            accessRevokedPurge *> onTerminate(CloseCodes.Normal).as(false)
        case _ => IO.pure(true)
    }

  // ------------------------------------------------------------------ frame handlers

  def emitSupported: IO[Unit] =
    val frame = M2ServerFrame.Supported(
      stages = List(ZoomStage.Aggregate, ZoomStage.Compact, ZoomStage.Full),
      maxRows = M2Protocol.Limits.MaxWindowRows,
      historyLimit = M2Protocol.Limits.MaxHistoryLimit,
      budgetBytes = M2Protocol.Limits.RetainedBudgetBytes,
    )
    // Control frames (never ACKed) bypass the credit ledger; the buffer depth still bounds.
    emitControl(frame)

  def onWatch(frame: M2ClientFrame.Watch): IO[Unit] =
    // GATES FIRST: expiry checked NOW (never throttled by the revalidation interval) + the
    // scope determination (FORCED when the published stamp's viewEpoch moved). After the
    // gates succeed, EVERYTHING below reads the CURRENT state — a revalidation may have
    // purged or adopted between the gate and the read.
    sessionGates.flatMap {
      case false => IO.unit
      case true =>
        darkforest.wire.M2WindowRequest
          .validate(frame.anchor, frame.before, frame.after, frame.depth, frame.layout, frame.stage, frame.folds)
          .fold(onProtocolViolation) { _ =>
            {
              val params = M2WindowParams(frame.subId, frame.generation, frame.anchor,
                frame.before, frame.after, frame.depth, frame.layout, frame.stage, frame.folds,
                // M4-J1 gate: the additive view/clock keys are HONORED only for a negotiated
                // `m2:m3:m4:` client — every other client sees the frozen default (None),
                // byte-identical regardless of the frame's optional keys.
                view = if m4ReadsEnabled then frame.view else None,
                nowSeconds = if m4ReadsEnabled then deps.config.m4NowSeconds else None)
              state.get.flatMap { st =>
                st.window match
                  case Some(old) if Counter.compare(old.params.generation, frame.generation) >= 0 =>
                    IO.unit // superseded or stale generation: ignore (no frames, no state change)
                  case old =>
                    // Generation-safe supersede: cancel the in-flight snapshot, DROP the
                    // superseded queued content (not just state) and release its credit.
                    val oldTag = old.map(w => SlotTag(w.params.subId, w.params.generation))
                    val supersededInflight = st.snapshotFiber.isDefined
                    // ONE uncancelable supersede: the mutation AND its owed follow-up ride
                    // the SAME block (a cancellation can never split them, and the flip is
                    // never orphaned). The first-install gauge increment is derived from the
                    // ACTUAL pre-flip state INSIDE the modify and is ALWAYS owed exactly once
                    // on a first install — even when a concurrent revocation purge captured
                    // the slot and owes its OWN decrement (both execute; neither is skipped,
                    // so the gauge can never leak or undercount). The supersede metric and
                    // the old-tag queued drop + credit release are discharged in the same
                    // block. A post-shutdown flip is rejected inside the same modify (no
                    // slot installed, nothing owed).
                    IO.uncancelable { _ =>
                      st.snapshotFiber.traverse_(_.cancel) *>
                        state.modify { s =>
                          if s.shuttingDown then (s, (false, false))
                          else
                            val firstWindowSlot = s.window.isEmpty // ACTUAL pre-flip state
                            (s.copy(
                              window = Some(M2WindowSlot(
                                params = params,
                                extended = M2Records.extendedParams(params),
                                snapshot = Nil,
                                newRootsHighWater = None,
                                snapshotPending = true,
                                projCounter = 0L,
                                lastThrough = 0L,
                                lastCoverage = 0L,
                                journalEvalHead = 0L,
                                slotStamp = None,
                                lastTopRoot = None,
                                purged = false,
                                probeDelayed = false,
                              )),
                              snapshotFiber = None,
                            ), (true, firstWindowSlot))
                        }.flatMap {
                          case (false, _) => IO.unit
                          case (true, firstWindowSlot) =>
                            (if firstWindowSlot then
                              IO(M2Metrics.windowSubStarted()) else IO.unit) *>
                              (if supersededInflight then
                                IO(M2Metrics.droppedGeneration()) else IO.unit) *>
                              oldTag.traverse_(t => dropQueued(t) *> releaseCreditFor(t))
                        }
                    } *>
                      runSnapshotFiber(params)
              }
            }
          }
    }

  def onUnwatch(frame: M2ClientFrame.Unwatch): IO[Unit] =
    // Generation-safe + ATOMIC: the removal decision AND the state mutation happen in ONE
    // state.modify — the old get-then-update pair let a concurrent shutdown/supersede race
    // the stale captured flags (a double gauge decrement, or a cleared successor handle).
    // A STALE unwatch (older generation than the live slot) never ends a newer slot: the
    // OTHER slot/generation is retained untouched. Drops and credit releases are EXACT-TAG
    // scoped — a surviving slot sharing the subId (e.g. a newer-generation history slot)
    // keeps its queued content AND its credit (a subId-wide release used to desync its
    // FIFO ledger: emitted-but-unACKed entries vanished => its later ACKs could only
    // mismatch). The captured WINDOW snapshot fiber is CANCELLED too (its handle used to
    // be cleared WITHOUT a cancel, orphaning the fiber until its guard noticed).
    // ONE uncancelable block for the mutation AND its owed follow-up (cancel, queued drop,
    // credit release, gauge decrement): a cancellation can never split the removal from the
    // cleanup it decided (a half-done unwatch would leak queued content / credit / gauge).
    IO.uncancelable { _ =>
      state.modify { s =>
        val windowGone = s.window.exists(w => w.params.subId == frame.subId &&
          Counter.compare(frame.generation, w.params.generation) >= 0)
        val historyGone = s.history.exists(h => h.subId == frame.subId &&
          Counter.compare(frame.generation, h.generation) >= 0)
        val removed = windowGone || historyGone
        val removedWindowTag =
          if windowGone then s.window.map(w => SlotTag(w.params.subId, w.params.generation))
          else None
        val removedHistoryTag =
          if historyGone then s.history.map(h => SlotTag(h.subId, h.generation)) else None
        val capturedSnapshotFiber = if windowGone then s.snapshotFiber else None
        val capturedHistoryFiber = if historyGone then s.historyFiber else None
        // The modify result is ALWAYS a TUPLE (never Option): the result type stays
        // unambiguous (no None/Some LUB inference hazard) and the flatMap match is TOTAL.
        (s.copy(
          window = if windowGone then None else s.window,
          history = if historyGone then None else s.history,
          snapshotFiber = if windowGone then None else s.snapshotFiber,
          historyFiber = if historyGone then None else s.historyFiber,
        ), (removed, windowGone, historyGone, removedWindowTag, removedHistoryTag,
             capturedSnapshotFiber, capturedHistoryFiber))
      }.flatMap {
        case (removed, windowGone, historyGone, removedWindowTag, removedHistoryTag,
              capturedSnapshotFiber, capturedHistoryFiber) =>
          if !removed then IO.unit // a stale unwatch: nothing ended, nothing to clean up
          else
            // Cancel BOTH captured work fibers — each ONLY when its own slot is actually being
            // ended (a WINDOW-only removal must NOT cancel the surviving history read, and vice
            // versa — the two slots are INDEPENDENT).
            capturedSnapshotFiber.traverse_(_.cancel) *>
              capturedHistoryFiber.traverse_(_.cancel) *>
              removedWindowTag.traverse_(dropQueued) *>
              removedHistoryTag.traverse_(dropQueued) *>
              removedWindowTag.traverse_(releaseCreditFor) *>
              removedHistoryTag.traverse_(releaseCreditFor) *>
              (if windowGone then IO(M2Metrics.windowSubStopped()) else IO.unit) *>
              (if historyGone then IO(M2Metrics.historySubStopped()) else IO.unit) *>
              touchStallDeadline
      }
    }

  def onHistory(frame: M2ClientFrame.History): IO[Unit] =
    // GATES FIRST (expiry NOW + scope determination): a lost scope must NEVER leave a
    // history subscription installable/visible — the gate purges BEFORE this frame is
    // processed, and the request itself is then dropped (no slot, no frames).
    sessionGates.flatMap {
      case false => IO.unit
      case true =>
        val slot = M2HistorySlot(frame.subId, frame.generation, frame.nodeId, frame.cursor,
          frame.limit, 0L, 0L, None, purged = false,
          // M4-J1 gate: `rich` routes the slot through `readRichHistory` ONLY for a
          // negotiated `m2:m3:m4:` client; every other client keeps the frozen plain page.
          rich = m4ReadsEnabled && frame.rich)
        state.get.flatMap { st =>
          // Generation-safe replace: a STRICTLY older history generation is ignored; a
          // newer (or same) one drops the old slot's queued content and releases its
          // credit (no leak when the client pages forward).
          val stale = st.history.exists { h =>
            h.subId == frame.subId && {
              val cmp = Counter.compare(frame.generation, h.generation)
              // Strictly older: ignore. A re-watch at the SAME generation as a PURGED slot
              // is a DEAD generation (its Reset was already delivered) — it must NOT
              // resurrect the slot (the client advances to generation + 1 per the reset
              // contract). A SAME-generation request against a LIVE slot is legitimate
              // pagination (cursor advance) and stays supported.
              cmp < 0 || (h.purged && cmp == 0)
            }
          }
          if stale then IO.unit
          else
            // The OLD slot's ACTUAL tag: dropped/released EVEN WHEN the new subId differs
            // (the superseded subscription's queued content and unACKed credit must not
            // survive). The release is tag-scoped: the WINDOW slot's credit is untouched.
            val oldTag = st.history.map(h => SlotTag(h.subId, h.generation))
            // ONE uncancelable supersede (symmetry with onWatch): the mutation AND its owed
            // follow-up ride the SAME block (a cancellation can never split them). The
            // first-install gauge increment is derived from the ACTUAL pre-flip state INSIDE
            // the modify and is ALWAYS owed exactly once on a first install — even when a
            // concurrent purge captured the slot and owes its OWN decrement (both execute;
            // the gauge can never leak or undercount).
            IO.uncancelable { _ =>
              st.historyFiber.traverse_(_.cancel) *>
                state.modify { s =>
                  if s.shuttingDown then (s, (false, false))
                  else
                    val firstHistorySlot = s.history.isEmpty // ACTUAL pre-flip state
                    (s.copy(history = Some(slot)), (true, firstHistorySlot))
                }.flatMap {
                  case (false, _) => IO.unit
                  case (true, firstHistorySlot) =>
                    (if firstHistorySlot then
                      IO(M2Metrics.historySubStarted()) else IO.unit) *>
                      oldTag.traverse_(t => dropQueued(t) *> releaseCreditFor(t))
                }
            } *>
              // Read + emit run on a FIBER: the credit wait must NEVER run on the
              // inbound stream (it would block the very ACKs that release the credit).
              runHistoryFiber(slot)
        }
    }

  /** History read + emit on its own fiber (generation-guarded emission). */
  private def runHistoryFiber(slot: M2HistorySlot): IO[Unit] =
    val work = runtime.currentSignal.flatMap { signal =>
      readHistoryPage(slot).attempt.flatMap {
        case Right(Right(page)) => emitHistoryPage(slot, page, signal)
        case Right(Left(_)) =>
          // Stale/cross-scope cursor: a server-side stale base — reset the slot. The purge
          // runs with cancelFiber = FALSE: this code IS the history fiber, which ends on
          // its own right after the durable purge (a self-cancellation would deadlock).
          IO(M2Metrics.resetSent(M2ResetReason.StaleBase)) *>
            emitControl(M2ServerFrame.Reset(slot.subId, slot.generation, M2ResetReason.StaleBase)) *>
            purgeHistorySlot(slot, cancelFiber = false)
        case Left(err) =>
          logError("m2History", err) *> onTerminate(CloseCodes.InternalError)
      }
    }
    // ONE uncancelable block (symmetry with runSnapshotFiber): the pre-start liveness check,
    // the START, the registration and the cancel-on-reject ride the SAME block. A session
    // that is ALREADY dead (or whose target slot moved/was purged) NEVER launches worker I/O;
    // a REJECTED registration cancels the launched fiber FROM THE PARENT (never self-await).
    IO.uncancelable { _ =>
      state.get.flatMap { st =>
        val slotLive = st.history.exists(h =>
          h.subId == slot.subId && h.generation == slot.generation && !h.purged)
        if st.shuttingDown || !slotLive then IO.unit
        else
          work.start.flatMap { fiber =>
            state.modify { s =>
              if s.shuttingDown then (s, false)
              else
                s.history match
                  case Some(h) if h.subId == slot.subId && h.generation == slot.generation && !h.purged =>
                    (s.copy(historyFiber = Some(fiber)), true)
                  case _ => (s, false)
            }.flatMap {
              case true  => IO.unit
              case false => fiber.cancel
            }
          }
      }
    }

  def onResolve(frame: M2ClientFrame.Resolve): IO[Unit] =
    checkSession.flatMap {
      case false => IO.unit
      case true =>
        readResolveThrottled(frame.nodeId).attempt.flatMap {
          case Right(ResolveResult.Resolved(conversationId, claimRev, owner, _)) =>
            val badge = darkforest.wire.ClaimBadge(
              owner = owner match
                case darkforest.core.Ownership.Owned(by) => Some(by.value)
                case darkforest.core.Ownership.Unowned   => None,
              claimRev = WsSession.counterOf(claimRev),
            )
            emitControl(M2ServerFrame.ResolveResult(frame.commandId, ResolveStatus.Resolved,
              frame.nodeId, Some(conversationId.value), Some(badge)))
          case Right(ResolveResult.Unavailable) =>
            // Never identifies an owner or revision (m2-contract.md §4, decode-enforced).
            emitControl(M2ServerFrame.ResolveResult(frame.commandId, ResolveStatus.Unavailable,
              frame.nodeId, None, None))
          case Left(err) =>
            logError("m2Resolve", err) *> onTerminate(CloseCodes.InternalError)
        }
    }

  /**
   * Strict FIFO ACK: ONE outstanding entry released per ACK — the FIRST outstanding entry
   * for that exact slot/tag (window and history are INDEPENDENT ordered ledgers) must match
   * the ACK EXACTLY: the frame's `through` (history pages ride through="0", and a history
   * ACK with any other through is a mismatch) AND the encoded byte count. A later entry with
   * the same bytes NEVER matches out of order; a future/incorrect through never matches; a
   * foreign or superseded slot releases NOTHING. No match => stale/foreign ACK: ignored and
   * counted, never a credit leak, never an over-release. Matched bytes are counted ONLY on a
   * successful match (never before validation).
   */
  def onApplied(frame: M2ClientFrame.Applied): IO[Unit] =
    state.modify { st =>
      val throughLong = Counter.toLong(frame.through)
      val windowMatch = st.window.exists(w => !w.purged && w.params.subId == frame.subId &&
        w.params.generation == frame.generation)
      val historyMatch = st.history.exists(h => !h.purged && h.subId == frame.subId &&
        h.generation == frame.generation)
      val kind = if windowMatch then CreditKind.Window
        else if historyMatch then CreditKind.History
        else null // foreign/stale slot ACK: nothing to release
      if kind == null then (st, false)
      else
        // FIRST outstanding entry for this exact slot/tag (independent FIFO order).
        val index = st.creditLedger.indexWhere { entry =>
          entry.kind == kind && entry.tag.subId == frame.subId &&
            entry.tag.generation == frame.generation
        }
        if index < 0 then (st, false) // no outstanding entry for this slot/tag
        else
          val entry = st.creditLedger(index)
          // EXACT through (history rides 0) AND exact encoded bytes — no loose/partial match.
          if entry.through == throughLong && entry.bytes == frame.bytes then
            val kept = st.creditLedger.patch(index, Nil, 1)
            (st.copy(creditLedger = kept, reservedBytes = st.reservedBytes - entry.bytes.toLong), true)
          else (st, false) // out-of-order / future through / wrong bytes: release NOTHING
    }.flatMap {
      case true =>
        // A matched ACK is forward progress: the stall deadline resets (a continuously
        // ACKing client is NEVER cut) AND the MATCHED bytes are counted — only now.
        resetStallDeadline *> IO(M2Metrics.ackBytesRecorded(frame.bytes))
      case false => IO(M2Metrics.ackMismatch())
    }
  // ------------------------------------------------------------------ outbound credit

  /** Control frame (never ACKed): buffered without credit; depth bound still applies. */
  private def emitControl(frame: M2ServerFrame): IO[Unit] =
    val text = M2Codec.encodeServer(frame)
    val bytes = text.getBytes(StandardCharsets.UTF_8).length
    emitRaw(text, None, bytes).flatMap {
      case true => IO.unit
      case false => logClose("outboundFull") *> onTerminate(CloseCodes.PolicyViolation)
    }

  /** Reserve outcome: queued / slot died under the reservation / bound saturated. */
  private enum CreditAcquire:
    case Reserved, SlotGone, Saturated, Stale

  /**
   * ACKed frame: reserve the ACTUAL encoded UTF-8 bytes atomically BEFORE enqueue, then
   * buffer. Returns true when the frame is queued (credit held until the strict-FIFO ACK).
   * A saturated bound does NOT disconnect here: the stall watchdog (armed by the first
   * outstanding entry) owns the explicit disconnected-reader decision.
   */
  private def emitCredited(frame: M2ServerFrame, tag: SlotTag, kind: CreditKind, through: Long,
      eligible: IO[Boolean]): IO[Boolean] =
    val text = M2Codec.encodeServer(frame)
    val bytes = text.getBytes(StandardCharsets.UTF_8).length
    acquireCredit(bytes, tag, kind, through, eligible).flatMap {
      case CreditAcquire.Reserved =>
        emitRaw(text, Some(tag), bytes).flatMap {
          case true => IO(M2Metrics.recordPartBytes(bytes.toLong)) *> IO.pure(true)
          case false =>
            // Outbound buffer full: release the reservation and cut the stalled reader.
            releaseEntryFor(tag, kind) *>
              logClose("outboundFull") *> onTerminate(CloseCodes.PolicyViolation).as(false)
        }
      case CreditAcquire.SlotGone =>
        // The slot was superseded/unwatched/purged under the reservation: the frame is
        // dropped, never queued, and the credit was never taken.
        IO.pure(false)
      case CreditAcquire.Stale =>
        // Eligibility was LOST during a credit wait: nothing was reserved or published.
        // The caller routes this (stale live => discard; pending baseline/history => exact
        // reset) — NEVER as oversize/saturation.
        IO.pure(false)
      case CreditAcquire.Saturated =>
        // Bound saturated and no ACK credit within the stall timeout: stop emitting for
        // this slot; the watchdog cuts a reader that ACKs nothing.
        IO.pure(false)
    }

  /**
   * Atomic reserve-before-enqueue: the entry is appended (bytes counted against the bound,
   * parts capped, slot still live) in ONE state step — a frame can never be reserved for a
   * dead slot. When the bound is momentarily full the caller WAITS for ACK credit up to
   * the stall timeout — a healthy ACKer drains and proceeds; a no-ACK reader exhausts the
   * wait and the watchdog cuts it.
   */
  private def acquireCredit(bytes: Int, tag: SlotTag, kind: CreditKind, through: Long,
      eligible: IO[Boolean]): IO[CreditAcquire] =
    val deadline = System.nanoTime() + stallTimeout.toNanos
    def loop: IO[CreditAcquire] =
      // RE-EVALUATE eligibility at the TOP of EACH reservation iteration (BEFORE the
      // state.modify): acquireCredit can WAIT for ACK credit up to the stall timeout, and
      // eligibility checked before the call does NOT survive that wait. The check is CHEAP
      // (no store IO). If no longer eligible, do NOT reserve/publish — return Stale (NEVER
      // conflated with Saturated, so a stale emission is never mistaken for oversize).
      eligible.flatMap {
        case false => IO.pure(CreditAcquire.Stale)
        case true =>
          state.modify { st =>
            if st.shuttingDown then (st, CreditAcquire.Saturated)
            else if !slotLive(st, tag, kind) then (st, CreditAcquire.SlotGone)
            else if st.reservedBytes + bytes.toLong <= budgetBytes.toLong &&
              st.creditLedger.length < M2Session.MaxOutstandingParts then
              val updated = st.copy(
                reservedBytes = st.reservedBytes + bytes.toLong,
                creditLedger = st.creditLedger :+ CreditEntry(tag, kind, through, bytes),
              )
              (updated, CreditAcquire.Reserved)
            else (st, CreditAcquire.Saturated)
          }.flatMap {
            case CreditAcquire.Reserved =>
              state.get.map(_.reservedBytes).flatMap { reserved =>
                IO(M2Metrics.recordOutstanding(reserved)) *> armStallDeadline.as(CreditAcquire.Reserved)
              }
            case CreditAcquire.Saturated if System.nanoTime() < deadline =>
              IO.sleep(M2Session.CreditPollMs.millis) *> loop
            case other => IO.pure(other)
          }
      }
    loop

  /** The slot an entry is emitted for must still be live AT the reserve step. */
  private def slotLive(st: M2SessionState, tag: SlotTag, kind: CreditKind): Boolean =
    kind match
      case CreditKind.Window =>
        st.window.exists(w => w.params.subId == tag.subId &&
          w.params.generation == tag.generation && !w.purged)
      case CreditKind.History =>
        st.history.exists(h => h.subId == tag.subId &&
          h.generation == tag.generation && !h.purged)

  /** Drop one ledger entry (buffer-full rollback): subtract its bytes, never more. */
  private def releaseEntryFor(tag: SlotTag, kind: CreditKind): IO[Unit] =
    state.modify { st =>
      st.creditLedger.indexWhere(e => e.tag == tag && e.kind == kind) match
        case -1 => (st, ())
        case index =>
          val entry = st.creditLedger(index)
          (st.copy(
            creditLedger = st.creditLedger.patch(index, Nil, 1),
            reservedBytes = st.reservedBytes - entry.bytes.toLong,
          ), ())
    }.void *> touchStallDeadline

  /** Release every ledger entry of one exact slot (supersede/reset purge): no credit leak. */
  private def releaseCreditFor(tag: SlotTag): IO[Unit] =
    state.modify { st =>
      // partition(p) yields (MATCHES, non-matches): the TARGET slot's entries are the
      // FIRST tuple element and are the ones DROPPED. Destructuring as (kept, dropped)
      // kept the target's credit (a leak) and subtracted the OTHER slots' bytes.
      val (dropped, kept) = st.creditLedger.partition(e => e.tag == tag)
      (st.copy(
        creditLedger = kept,
        reservedBytes = st.reservedBytes - dropped.map(_.bytes.toLong).sum,
      ), ())
    }.void *> touchStallDeadline

  // The three stall-deadline transitions DELEGATE to ONE shared pure decision
  // ([[M2Session.m2StallDeadlineDecision]]) so the live behavior and the unit-testable
  // model CANNOT drift: each def maps the pure action onto the state. Semantics (mirrored
  // exactly by the pure function):
  //  - Touch (server-side cleanup: release / purge / supersede / unwatch / reset): the
  //    deadline is CLEARED only when the ledger is now EMPTY (or the session is shutting
  //    down); otherwise it is LEFT UNCHANGED. It must NOT be re-armed here — a
  //    reservation- or purge-driven re-arm would push the deadline out and MASK a no-ACK
  //    reader (including one stalled on a DIFFERENT slot while an unrelated slot is purged).
  //  - Arm (reservation / acquireCredit): ARM the deadline on the FIRST outstanding entry
  //    only (ledger was empty => deadline None). A LATER reservation never re-arms, so a
  //    server that keeps shipping to a reader that ACKs NOTHING can no longer mask the
  //    stall — the watchdog still cuts it after the full timeout from the first un-acked
  //    frame.
  //  - Reset (a MATCHED strict-FIFO reader ACK): genuine forward progress, so the deadline
  //    RESETS (is pushed out). A continuously ACKing client is NEVER cut. Stale/foreign/
  //    mismatched ACKs never reach here (onApplied only calls this on an exact FIFO match),
  //    so they cannot re-arm it.
  private def applyStallDeadlineAction(transition: M2Session.M2StallDeadlineTransition): IO[Unit] =
    state.modify { st =>
      M2Session.m2StallDeadlineDecision(transition, st.stallDeadline.isDefined,
        st.creditLedger.isEmpty, st.shuttingDown) match
        case M2Session.M2StallDeadlineAction.Clear =>
          (st.copy(stallDeadline = None), ())
        case M2Session.M2StallDeadlineAction.Arm | M2Session.M2StallDeadlineAction.Reset =>
          (st.copy(stallDeadline = Some(System.nanoTime() + stallTimeout.toNanos)), ())
        case M2Session.M2StallDeadlineAction.Keep =>
          (st, ())
    }

  private def touchStallDeadline: IO[Unit] =
    applyStallDeadlineAction(M2Session.M2StallDeadlineTransition.Touch)

  private def armStallDeadline: IO[Unit] =
    applyStallDeadlineAction(M2Session.M2StallDeadlineTransition.Arm)

  private def resetStallDeadline: IO[Unit] =
    applyStallDeadlineAction(M2Session.M2StallDeadlineTransition.Reset)

  /**
   * The persistent watchdog (one fiber per socket, started with the poller): fires the
   * explicit stalled-reader disconnect once the deadline passes with credit still
   * unACKed — even when under budget (a reader that ACKs nothing is stalled by
   * definition). Deduplicated: it can never double-disconnect or double-count.
   */
  private def checkStalled: IO[Unit] =
    state.get.flatMap { st =>
      val now = System.nanoTime()
      if st.shuttingDown then IO.unit
      else if st.creditLedger.nonEmpty && st.stallDeadline.exists(_ <= now) then
        stalledFired.modify { fired => (true, !fired) }.flatMap {
          case false => IO.unit
          case true =>
            // Re-check AFTER winning the once-only flip: the connection may have closed
            // under us (transport finalizer / another close path) — never count a stall
            // disconnect or terminate an already-closed session.
            state.get.flatMap { st2 =>
              if st2.shuttingDown then IO.unit
              else
                logClose("stalledNoAck") *>
                  IO(M2Metrics.stalledDisconnect()) *>
                  onTerminate(CloseCodes.PolicyViolation)
            }
        }
      else IO.unit
    }

  /**
   * After a SATURATED emission attempt: an empty ledger means the frame can never fit
   * the bound => explicit oversize recovery (reset + purge; never a silent drop, never
   * a state advance); a non-empty ledger means the stall watchdog owns the decision.
   */
  private def saturatedRecovery(slotTag: SlotTag, kind: CreditKind): IO[Unit] =
    state.get.flatMap { st =>
      if st.creditLedger.nonEmpty then IO.unit
      else
        kind match
          case CreditKind.Window =>
            st.window.filter(w => w.params.subId == slotTag.subId &&
              w.params.generation == slotTag.generation && !w.purged)
              .traverse_ { w =>
                IO(M2Metrics.resetSent(M2ResetReason.Oversize)) *>
                  emitControl(M2ServerFrame.Reset(w.params.subId, w.params.generation,
                    M2ResetReason.Oversize)) *>
                  // cancelFiber = FALSE: saturatedRecovery can run ON the snapshot fiber
                  // itself (runSnapshot -> sendParts -> saturated); a self-cancel would
                  // deadlock. The fiber is stillCurrentWindow-guarded (sendParts discards
                  // once purged) and ends on its own after its bounded read.
                  purgeWindowSlot(w, cancelFiber = false)
              }
          case CreditKind.History =>
            st.history.filter(h => h.subId == slotTag.subId &&
              h.generation == slotTag.generation && !h.purged)
              .traverse_ { h =>
                IO(M2Metrics.resetSent(M2ResetReason.Oversize)) *>
                  emitControl(M2ServerFrame.Reset(h.subId, h.generation, M2ResetReason.Oversize)) *>
                  // cancelFiber = FALSE: saturatedRecovery can run ON the history fiber
                  // itself (runHistoryFiber -> emitHistoryPage -> saturated). A self-cancel
                  // would deadlock; the fiber is stillCurrentHistory-guarded (it emits
                  // NOTHING after the purge) and ends on its own after its bounded read, so
                  // the permit is never held past that read.
                  purgeHistorySlot(h, cancelFiber = false)
              }
    }

  // ------------------------------------------------------------------ snapshot (single read)

  private def runSnapshotFiber(params: M2WindowParams): IO[Unit] =
    // ONE uncancelable block: the pre-start liveness check, the START, the registration and
    // the cancel-on-reject ALL ride the SAME block. A session that is ALREADY dead (or whose
    // target slot moved/was purged) NEVER launches worker I/O; a REJECTED registration
    // cancels the launched fiber FROM THE PARENT (never self-await).
    IO.uncancelable { _ =>
      state.get.flatMap { st =>
        val slotLive = st.window.exists(w =>
          w.params.subId == params.subId &&
            w.params.generation == params.generation && !w.purged)
        if st.shuttingDown || !slotLive then IO.unit
        else
          for
            fiber <- runSnapshot(params).start
            installed <- state.modify { s =>
              if s.shuttingDown then (s, false)
              else
                s.window match
                  case Some(w) if w.params.subId == params.subId &&
                      w.params.generation == params.generation && !w.purged =>
                    (s.copy(snapshotFiber = Some(fiber)), true)
                  case _ => (s, false)
            }
            _ <- if installed then IO.unit else fiber.cancel
          yield ()
      }
    }

  private def stillCurrentWindow(subId: String, generation: Counter): IO[Boolean] =
    // A worker handle must NEVER install/emit after shutdown began (the slot may still exist
    // mid-transition) or after the slot was replaced/purged: shutdown flag + exact identity +
    // liveness, all in ONE read.
    state.get.map(st => !st.shuttingDown && st.window.exists(s => s.params.subId == subId &&
      s.params.generation == generation && !s.purged))

  /**
   * ONE short REPEATABLE READ (single bounded window call) with the extended request; the
   * returned rows are partitioned by stable absolute slot — no mixing across reads (one
   * read per emitted snapshot), no off-order appends. Coverage is sampled WITH the read
   * (before it): the atomic ready-install uses
   * `page.head` as the cursor and that sampled coverage, so a commit between read and
   * delivery is still caught by the next wake (never a post-send coverage read).
   * B REAL-7: ONE emitted snapshot comes from ONE consistent short read — NEVER mixed
   * across reads. The ONLY exception is the explicit single replacement of an ENTIRE
   * UNPUBLISHED attempt on a claim-only same-epoch conflict BEFORE any publication
   * (snapshotAttempt's `replacementAllowed`: ONE fresh bounded read, same
   * fiber/generation, signal re-sampled, guards/roots/partition anew; the allowance is
   * spent once, never reset per checkpoint, and NEVER after sendParts starts).
   */
  private def runSnapshot(params: M2WindowParams): IO[Unit] =
    snapshotAttempt(params, replacementAllowed = true)

  private def snapshotAttempt(params: M2WindowParams, replacementAllowed: Boolean): IO[Unit] =
    val subId = params.subId
    val generation = generationOf(params)
    val extended = M2Records.extendedParams(params)
    def guard: IO[Boolean] = stillCurrentWindow(subId, generation)
    runtime.currentSignal.flatMap { signalBefore =>
      readWindowThrottled(extended).attempt.flatMap {
        case Left(err) =>
          logError("m2Snapshot", err) *> onTerminate(CloseCodes.InternalError)
        case Right(page) =>
          // BASELINE ELIGIBILITY — checked AFTER the read, BEFORE any publication: a baseline
          // whose viewEpoch LAGS the latest published stamp crossed a revoke/visibility change
          // (which bumps viewEpoch) and is NEVER delivered blind; a SAME-epoch claimWrites lag
          // is a claim/release delta versus the latest publication — NOT a scope revoke — and
          // may be replaced once before any publication (B REAL-7 verdict below). The
          // snapshot fiber must NEVER initiate the scope-loss purge (it would cancel ITSELF),
          // so a stale baseline resets the EXACT still-live window tag instead: the purge marks
          // it purged (polling skips a purged slot — snapshotPending can never stay silently
          // stuck) and the client resnapshots at generation + 1.
          // CHEAP post-await eligibility (NO store IO) gates EVERY publication point: after
          // the read, after the roots probe, before EACH frame and before the Ready install.
          // A stale/uncertain/expired baseline takes the BOUNDED staleBaselineReset (the
          // exact-tag claim) — never a silent pending slot, never an oversize recovery.
          // FRESHNESS (reset) vs SUPERSESSION (discard) vs TRUE SATURATION (oversize
          // recovery) stay SEPARATE in the false-path routing below.
          // B REAL-7: an initial pending STAMPED baseline that is ineligible BEFORE
          // any publication EXCLUSIVELY on the claimWrites axis (same valid checked
          // viewEpoch, lower claimWrites than the latest published stamp) discards
          // the ENTIRE unpublished attempt and re-runs ONCE a fresh bounded read in
          // the SAME fiber/generation (snapshotAttempt's `replacementAllowed`); every
          // other cause — and any second crossing — still resets exactly.
          def eligible: IO[Boolean] =
            windowEligiblePostRead(subId, generation, page.routingStamp, page.head,
              liveRefresh = false)
          // The per-frame guard folds eligibility into the send loop: a frame ships ONLY
          // while the EXACT slot is live AND the post-read world still qualifies.
          def frameGuard: IO[Boolean] = guard.flatMap(g => if g then eligible else IO.pure(false))
          // B REAL-7: the TWO pre-publication checkpoints branch on ONE verdict sample
          // (snapshotVerdict — the failure reason is NEVER re-sampled): ONLY
          // UnpublishedClaimLag with the allowance remaining discards the ENTIRE
          // unpublished attempt and re-runs ONE fresh bounded read (one read per emitted
          // snapshot — no mixing); every other cause takes the existing EXACT
          // staleBaselineReset.
          snapshotVerdict(subId, generation, page.routingStamp, page.head,
            liveRefresh = false).flatMap {
            case SnapshotVerdict.Eligible =>
              val partitioned = M2SnapshotPartition.partition(page, params)
              for
                // Anchor the new-root high-water key at baseline for DEEP windows: a roots-only
                // ordered probe yields the newest authorized root's immutable birth, so
                // pre-existing offscreen roots are NEVER announced as new on the first insert.
                // Best-effort: a failed probe leaves it None (detection delayed, never guessed).
                initialHighWater <-
                  if params.anchor.isDefined then newestAuthorizedRootBirth(extended)
                  else IO.pure(None)
                // RE-CHECK after the async roots probe, BEFORE any publication work —
                // ONE verdict sample (the failure reason is never re-sampled).
                verdict <- snapshotVerdict(subId, generation, page.routingStamp, page.head,
                  liveRefresh = false)
                _ <-
                  if verdict == SnapshotVerdict.Eligible then
                    IO(M2Metrics.resnapshot()) *>
                      buildParts(params, partitioned, page.head).flatMap { parts =>
                        sendParts(parts, frameGuard, eligible).flatMap {
                          case true =>
                            // RE-CHECK before the Ready install: the last frames may have
                            // crossed a publication/epoch move — install ONLY while eligible.
                            eligible.flatMap {
                              case false => staleBaselineReset(subId, generation)
                              case true =>
                                installSnapshot(params, extended, partitioned, page,
                                  signalBefore, initialHighWater)
                            }
                          case false =>
                            // Never silently drop an unsent snapshot — and never confuse the
                            // three stop reasons: generation moved => SUPERSESSION discard;
                            // eligibility lost => FRESHNESS reset; bound saturated => explicit
                            // oversize recovery (never a state advance).
                            guard.flatMap {
                              case false => IO(M2Metrics.discardedLateFrame())
                              case true =>
                                eligible.flatMap {
                                  case false => staleBaselineReset(subId, generation)
                                  case true =>
                                    saturatedRecovery(SlotTag(subId, generation),
                                      CreditKind.Window)
                                }
                            }
                        }
                      }
                  else if verdict == SnapshotVerdict.UnpublishedClaimLag && replacementAllowed then
                    // ONE read per emitted snapshot: the discarded attempt never publishes.
                    snapshotAttempt(params, replacementAllowed = false)
                  else
                    staleBaselineReset(subId, generation)
              yield ()
            case SnapshotVerdict.UnpublishedClaimLag if replacementAllowed =>
              // ONE read per emitted snapshot: the discarded attempt never publishes.
              snapshotAttempt(params, replacementAllowed = false)
            case _ =>
              staleBaselineReset(subId, generation)
          }
      }
    }

  /**
   * Reset the EXACT still-live window tag after a stale/uncertain BASELINE read. ONE
   * uncancelable state.modify CLAIMS the exact (subId, generation) transition (mark purged +
   * clear pending/snapshot/handle) BEFORE any effect: only the WINNER drops the exact tag's
   * queued work + credit, touches the deadline and sends ONE StaleBase; an already-purged or
   * superseded slot is a loser no-op (a successor's tag is NEVER reset). The winner effects
   * ride INSIDE the uncancelable region (atomic with the claim — a cancellation can never
   * leave the slot purged WITHOUT the Reset) and NO authGate is taken: this runs ON the snapshot
   * fiber, which ends on its own (a self-cancel would deadlock), and a revoke purge could
   * cancel this worker while it holds the gate. The claim marks the slot purged, so polling
   * skips it and snapshotPending can never stay silently stuck; the client resnapshots at
   * generation + 1.
   */
  private def staleBaselineReset(subId: String, generation: Counter): IO[Unit] =
    val tag = SlotTag(subId, generation)
    // ONE uncancelable CLAIM + WINNER EFFECTS as a SINGLE atomic region: the state.modify
    // marks the EXACT (subId, generation) slot purged and clears pending/snapshot/handle,
    // and ONLY the winner then drops the exact tag's queued work + credit, touches the
    // deadline and sends ONE StaleBase — ALL INSIDE the uncancelable boundary, so a
    // cancellation can NEVER leave the slot purged WITHOUT the Reset. A superseded/purged
    // slot is a loser no-op: a successor's tag is NEVER reset, dropped or credit-touched.
    IO.uncancelable { _ =>
      state.modify { st =>
        st.window match
          case Some(w) if w.params.subId == subId && w.params.generation == generation && !w.purged =>
            (st.copy(
              window = Some(w.copy(purged = true, snapshotPending = false,
                snapshot = Nil, newRootsHighWater = None)),
              snapshotFiber = None, // the EXACT target IS the live slot: clear its handle
            ), true)
          case _ => (st, false)
      }.flatMap {
        case false => IO.unit
        case true =>
          // WINNER effects (INSIDE the uncancelable region — atomic with the claim).
          dropQueued(tag) *> releaseCreditFor(tag) *> touchStallDeadline *>
            IO(M2Metrics.resetSent(M2ResetReason.StaleBase)) *>
            emitControl(M2ServerFrame.Reset(subId, generation, M2ResetReason.StaleBase))
      }
    }

  /**
   * Exact-tag HISTORY reset after a stale INITIAL history read: the same uncancelable claim
   * shape as staleBaselineReset (mark purged + clear the fingerprint/handle atomically; only
   * the winner drops the tag's queued work + credit, touches the deadline and sends ONE
   * StaleBase). Runs ON the history worker, which ends on its own (no self-cancel); no
   * authGate is taken here (a revoke purge could cancel this worker while it holds the gate).
   */
  private def staleHistoryReset(slot: M2HistorySlot): IO[Unit] =
    val tag = SlotTag(slot.subId, slot.generation)
    // Claim + winner effects as ONE atomic uncancelable region (see staleBaselineReset): a
    // cancellation can NEVER leave the slot purged WITHOUT the Reset. No self-cancel; no
    // authGate (runs ON the history worker, which ends on its own).
    IO.uncancelable { _ =>
      state.modify { st =>
        st.history match
          case Some(h) if h.subId == slot.subId && h.generation == slot.generation && !h.purged =>
            (st.copy(
              history = Some(h.copy(purged = true, lastFingerprint = None)),
              historyFiber = None, // the EXACT target IS the live slot: clear its handle
            ), true)
          case _ => (st, false)
      }.flatMap {
        case false => IO.unit
        case true =>
          dropQueued(tag) *> releaseCreditFor(tag) *> touchStallDeadline *>
            IO(M2Metrics.resetSent(M2ResetReason.StaleBase)) *>
            emitControl(M2ServerFrame.Reset(slot.subId, slot.generation, M2ResetReason.StaleBase))
      }
    }

  private def generationOf(params: M2WindowParams): Counter = params.generation

  /** Send parts in order; once the generation moved, discard everything late (counted). */
  private def sendParts(parts: List[(M2ServerFrame, SlotTag, Long)], guard: IO[Boolean],
      eligible: IO[Boolean]): IO[Boolean] =
    parts match
      case Nil => IO.pure(true)
      case (frame, tag, through) :: rest =>
        guard.flatMap {
          case false => IO(M2Metrics.discardedLateFrame()) *> IO.pure(false)
          case true =>
            // eligible is re-checked INSIDE acquireCredit at the top of EACH reservation
            // iteration (a credit wait can outrun the pre-call guard).
            emitCredited(frame, tag, CreditKind.Window, through, eligible).flatMap {
              case true => sendParts(rest, guard, eligible)
              case false => IO.pure(false) // bound/stall/stale policy already handled
            }
        }

  /** geometry first (≤256 KiB parts), labels overlay the SAME slots, overscan surrounds. */
  private def buildParts(
      params: M2WindowParams,
      partitioned: M2SnapshotPartition.Result,
      head: Long,
  ): IO[List[(M2ServerFrame, SlotTag, Long)]] =
    val tag = SlotTag(params.subId, params.generation)
    // Part byte budget: the first-geometry contract bound (256 KiB), narrowed further
    // when the per-socket credit bound is smaller — a part must FIT the bound, or a
    // tiny-budget client could never drain even a healthy snapshot.
    val partBudget = math.min(M2Session.GeometryBudgetBytes, budgetBytes)
    val geometryChunks = M2Records.chunk(partitioned.geometry, M2Session.MaxNodesPerPart, partBudget)
    val overscanChunks = M2Records.chunk(partitioned.overscan, M2Session.MaxNodesPerPart, partBudget)
    // Geometry band carries NO labels; the labels band overlays the SAME slots with the
    // full records (the client places by slot — the labels record replaces the geometry
    // row of the same id, so no row is duplicated in the projection).
    val all: List[(BandKind, List[M2NodeRecord])] =
      geometryChunks.flatMap { geo =>
        List((BandKind.Geometry, geo.map(M2Records.toGeometryRecord)), (BandKind.Labels, geo))
      } ++ overscanChunks.map(records => (BandKind.Overscan, records))
    val ordered =
      if all.isEmpty then List((BandKind.Geometry, Nil)) else all
    val total = math.max(1, ordered.length)
    IO.pure(ordered.zipWithIndex.map { case ((band, records), index) =>
      val watermark = WsSession.counterOf(head)
      val frame: M2ServerFrame =
        if index == 0 then M2ServerFrame.Opened(params.subId, params.generation, index,
          total, params.stage, band, watermark, records)
        else M2ServerFrame.Chunk(params.subId, params.generation, index,
          total, params.stage, band, watermark, records)
      (frame, tag, head)
    })

  /**
   * Ready + ATOMIC baseline install: `page.head` becomes the cursor and the coverage
   * sampled WITH the read becomes lastCoverage — one state step, so a commit between
   * read and delivery is still caught by the next wake. Ready itself is a control frame
   * (never ACKed, per contract §3).
   */
  private def installSnapshot(
      params: M2WindowParams,
      extended: M2WindowParams,
      partitioned: M2SnapshotPartition.Result,
      page: WindowPage,
      signalBefore: M2ForestSignal,
      initialHighWater: Option[Long],
  ): IO[Unit] =
    val subId = params.subId
    val generation = params.generation
    val head = page.head
    for
      readyOk <- stillCurrentWindow(subId, generation)
      _ <-
        if readyOk then
          emitControl(M2ServerFrame.Ready(subId, generation, params.stage,
            WsSession.counterOf(head),
            anchorHit = page.anchorHit || params.anchor.isEmpty,
            anchorNeighbor = page.anchorNeighbor.map(_.value),
            hasMoreBefore = page.hasMoreBefore,
            hasMoreAfter = page.hasMoreAfter))
        else IO(M2Metrics.discardedLateFrame())
      _ <-
        if readyOk then
          state.update(s => s.copy(window = s.window.map(w =>
            if w.params.subId == subId && w.params.generation == generation && !w.purged then
              w.copy(
                extended = extended,
                // The diff base is the ENTIRE bounded snapshot (incl. overscan) in DFS
                // order — refreshes diff against exactly this list.
                snapshot = partitioned.all,
                // Anchor the bounded high-water key at baseline (deep windows): pre-existing
                // offscreen roots are NEVER announced as new. None => detection delayed.
                newRootsHighWater = initialHighWater,
                snapshotPending = false,
                // ZERO projection baseline, independent of the DB watermark.
                projCounter = 0L,
                lastThrough = head,
                lastCoverage = signalBefore.coverage,
                // INDEPENDENT eval cursor: the baseline read EVALUATED this head against the
                // journal (advance it on EVERY real read, skip or not).
                journalEvalHead = head,
                // Stamp axis: the baseline read's ACTUAL page stamp (never the lagging signal).
                slotStamp = page.routingStamp,
                lastTopRoot = M2CoreBridge.topRootOf(page),
              )
            else w)))
        else IO.unit
    yield ()

  // ------------------------------------------------------------------ bounded reads

  /**
   * Throttled blocking read: global DB semaphore (JDBC concurrency bound) + per-connection
   * read permits (cap on outstanding reads/requests) + pool-wait metrics. Every store call
   * runs on the runtime's bounded blocking pool; the connection is released before any
   * socket write (rewrite plan §3).
   */
  private def withReads[A](io: IO[A]): IO[A] =
    IO.monotonic.flatMap(start =>
      deps.dbPermits.permit.use { _ =>
        readPermits.permit.use { _ =>
          IO.monotonic.map(_ - start).flatMap { waited =>
            IO(M2Metrics.recordPoolWait(waited.toNanos)) *>
              IO(M2RoutingMetrics.recordReadWait(waited.toNanos)) *>
              IO(M2Metrics.readPerformed()) *>
              io
          }
        }
      }
    )

  private def readWindowThrottled(params: M2WindowParams, coverageAfter: Option[Long] = None): IO[WindowPage] =
    // M4-J1 observability: a view-carrying read (filter + enrichment) is counted on a
    // server-internal axis — deliberately NOT in the fixed 24-key snapshotJson (pinned by
    // M2ProtocolSpec); exposed to tests via [[M2Metrics.m4ViewWindowReadsForTests]].
    IO(M2Metrics.m4ViewWindowRead()).whenA(params.view.isDefined) *>
    // The PHYSICAL read counter + elapsed time are recorded INSIDE the blocking task, around
    // the ACTUAL store call ONLY: NO pool-queue time and NO permit time contaminate the sum
    // (permit waits ride the SEPARATE readWait axis in [[withReads]]), and the recording is
    // NEVER omitted by the failure path — a failed physical read still cost an attempt, so
    // BOTH outcomes are counted + timed. `windowReads` counts every PHYSICAL window read
    // (the leader of a coalesced flight, the baseline read, and root probes alike).
    withReads(runtime.blocking.run {
      val start = System.nanoTime()
      try
        val page = coverageAfter match
          case Some(afterHead) =>
            // LIVE refresh (incl. forced): the store pays the EXACT per-cursor covers check for
            // (afterHead, page.head] INSIDE the identical repeatable-read page snapshot — the
            // timing below ENCOMPASSES that actual store call (covers included).
            M2CoreBridge.windowWithCoverage(readStore, actor, forestId,
              M2Records.toWindowRequest(params), afterHead)
          case None =>
            readStore.window(actor, forestId, M2Records.toWindowRequest(params))
        M2RoutingMetrics.recordWindowRead(System.nanoTime() - start)
        page
      catch case NonFatal(error) =>
        M2RoutingMetrics.recordWindowRead(System.nanoTime() - start)
        throw error
    })

  /**
   * The live-refresh WINDOW read, COALESCED (singleflight) across CONCURRENT identical reads
   * by the SAME actor. The scope key is the exact actor + forest + the FULL extended
   * WindowRequest (incl. folds + workspace scope) + the requested signal/watermark head. The
   * LEADER alone owns the DB + per-connection read permits; identical concurrent waiters
   * share its result (IN-FLIGHT ONLY — never cached after completion) and STILL run their own
   * independent per-slot gates (generation/coverage/current/auth, forced stale-badge
   * freshness, the UNCONDITIONAL journal-gap `covers` proof) on the shared page. The baseline
   * snapshot read, the roots-only probe, history/resolve and revalidation are NOT coalesced.
   */
  private def windowReadCoalesced(slot: M2WindowSlot, signal: M2ForestSignal): IO[WindowPage] =
    // The key carries the session's CURRENT authorized workspace + grant scope (canonical
    // distinct+sorted forms), read from state AT CALL TIME: a window read is shared ONLY with
    // another read by the SAME actor under the SAME scope + forest + request + signal head.
    // Revalidation may have updated the scope between two reads — then the keys DIFFER and the
    // reads are NEVER shared. Every per-slot coverage/generation/auth gate stays independent.
    state.get.map { st =>
      M2Runtime.WindowReadKey(actor, forestId,
        M2Records.toWindowRequest(slot.extended), signal.head,
        M2Runtime.canonicalScope(st.workspacesAtWelcome),
        M2Runtime.canonicalScope(st.grantsAtWelcome),
        // The dependency stamp of the CHECKED signal: reads sampled under DIFFERENT stamps
        // are NEVER shared — an unjournaled hide / claim / grant at the SAME head changes it,
        // and joining a stale leader's flight would adopt a page from the wrong epoch.
        signal.stamp,
        // The COMBINED live-read coverage cursor: the per-cursor coverage proof is read for
        // (slot.lastThrough, page.head] INSIDE the page snapshot, so reads with DIFFERENT
        // cursors are NEVER shared (their coverage proofs differ). Every other key dimension
        // (actor/forest/request/signalHead/scope/stamp) is preserved.
        Some(slot.lastThrough))
    }.flatMap { key =>
      runtime.windowSingleFlight(key, readWindowThrottled(slot.extended, Some(slot.lastThrough)))
    }

  private def coversThrottled(afterHead: Long, throughHead: Long): IO[Boolean] =
    withReads(runtime.blocking.run(
      M2CoreBridge.covers(readStore, forestId, afterHead, throughHead)))

  private def readHistoryThrottled(
      slot: M2HistorySlot,
  ): IO[Either[CursorScopeMismatch, darkforest.core.HistoryPage]] =
    withReads(runtime.blocking.run {
      val node = darkforest.core.NodeId(slot.nodeId)
      val cursor = slot.cursor.map(darkforest.core.HistoryCursor(_))
      // M4-J1: the rich slot routes through `readRichHistory` (bounded public projection);
      // the plain slot keeps `readHistory` byte-identical. A store WITHOUT the rich path
      // (default delegation) serves the identical plain page — the M2 behavior is preserved
      // for every non-rich consumer.
      if slot.rich then readStore.readRichHistory(actor, forestId, node, cursor, slot.limit)
      else readStore.readHistory(actor, forestId, node, cursor, slot.limit)
    }).attempt.flatMap {
      case Right(page) => IO.pure(Right(page))
      case Left(mismatch: CursorScopeMismatch) => IO.pure(Left(mismatch))
      // Any other failure propagates: the caller decides (reset / terminate / skip tick).
      case Left(other) => IO.raiseError(other)
    }

  private def readResolveThrottled(nodeId: String): IO[ResolveResult] =
    withReads(runtime.blocking.run(
      readStore.resolve(actor, forestId, darkforest.core.NodeId(nodeId))))

  private def readHistoryPage(
      slot: M2HistorySlot,
  ): IO[Either[CursorScopeMismatch, darkforest.core.HistoryPage]] = readHistoryThrottled(slot)

  /**
   * Newest-first (source time desc, then seq desc) event/ROW pairs — the pairs stay
   * aligned so the cursor can be reconstructed for the LAST RETURNED row; malformed
   * data rows are skipped (never forwarded).
   *
   * M4-J1 (server/m4-reads.md §3): on a RICH slot only, the approved diagnostic rows
   * (tool errors and failed outcomes) additionally carry the opaque bridge `eventSeq` as a
   * JSON STRING inside the row data (the shape the explanation API keys on) — appended
   * ONLY when the data does not already carry one. The PLAIN slot is byte-identical.
   */
  private def newestFirstPairs(
      events: List[darkforest.core.HistoryEvent],
      rich: Boolean,
  ): List[(darkforest.core.HistoryEvent, darkforest.wire.HistoryRow)] =
    events
      .sortBy(event => (-event.sourceTime, -event.seq))
      .flatMap { event =>
        scala.util.Try(ujson.read(event.data)) match
          case scala.util.Success(obj: ujson.Obj) =>
            val data =
              if rich then M2Session.richHistoryData(event.kind, event.seq, obj)
              else obj.render()
            Some((event,
              darkforest.wire.HistoryRow(event.sourceTime.toDouble, event.kind, data)))
          case _ => None
      }

  /**
   * Emit one history page with credit (history ACKs ride through="0"). An UNCHANGED
   * re-read is never re-emitted (fingerprint on rows+cursor+hasMore): only the cursor
   * state is adopted. `coverage` is the shared signal's journal coverage (the HEAD axis
   * is page.head — never confused).
   */
  private def emitHistoryPage(
      slot: M2HistorySlot,
      page: darkforest.core.HistoryPage,
      signal: M2ForestSignal,
  ): IO[Unit] =
    val pairs = newestFirstPairs(page.events, slot.rich)
    val (kept, truncated) = M2Session.truncatePairsToBudget(pairs, budgetBytes)
    val rows = kept.map(_._2)
    val hasMore = page.hasMore || truncated
    // BOUND HONESTY: when truncated, the cursor is RE-POINTED at the LAST RETURNED row
    // (A's opaque scoped cursor, encoded with the SAME scope every store uses —
    // ReadPolicy.historyScope): the next request continues exactly where this page
    // ended. Truncating while keeping the ORIGINAL page-end cursor would silently
    // lose rows — that never happens.
    val cursor =
      if truncated then
        kept.lastOption.map { case (event, _) =>
          ReadPolicy.encodeHistoryCursor(
            ReadPolicy.historyScope(forestId, darkforest.core.NodeId(slot.nodeId), slot.limit),
            event.sourceTime, event.seq).value
        }
      else page.nextCursor.map(_.value)
    val fingerprint = M2Records.historyFingerprint(rows, cursor, hasMore)
    val unchanged = slot.lastFingerprint.contains(fingerprint)
    // POST-AWAIT ELIGIBILITY (shared initial/live; CHEAP, NO store IO): recheck the CAPTURED
    // signal's viewEpoch against the LATEST publication + the successfully-checked epoch +
    // live state/expiry IMMEDIATELY before the page emission or the unchanged adoption — a
    // same-head move can HIDE the subject between the read and the emission.
    val elig = historyEligiblePostRead(slot, signal)
    elig.flatMap {
      case false =>
        if slot.lastFingerprint.isEmpty then
          // STALE INITIAL history: it may NEVER remain silently pending — an exact-tag safe
          // reset from THIS worker (the fiber ends on its own; a self-cancel would deadlock).
          staleHistoryReset(slot)
        else
          // Live refresh: discard for retry (the next wake re-reads the current world);
          // NO state/counter advances.
          IO(M2Metrics.discardedLateFrame())
      case true =>
        if unchanged then
          // Never re-emit an unchanged page (coordinator): adopt the fresh cursor state only.
          updateHistoryIfCurrent(slot, _.copy(lastCoverage = signal.coverage, lastHead = page.head,
            lastFingerprint = Some(fingerprint), lastViewEpoch = signal.stamp.map(_.viewEpoch)))
        else
          stillCurrentHistory(slot).flatMap {
            case false => IO(M2Metrics.discardedLateFrame())
            case true =>
              emitCredited(M2ServerFrame.HistoryPage(slot.subId, slot.generation, slot.nodeId,
                cursor, rows, hasMore),
                SlotTag(slot.subId, slot.generation), CreditKind.History, 0L, elig).flatMap {
                case true =>
                  // M4-J1: an EMITTED rich page is counted on the server-internal axis
                  // (not the fixed endpoint key set).
                  IO(M2Metrics.m4RichHistoryPage()).whenA(slot.rich) *>
                  updateHistoryIfCurrent(slot, _.copy(lastCoverage = signal.coverage, lastHead = page.head,
                    lastFingerprint = Some(fingerprint), lastViewEpoch = signal.stamp.map(_.viewEpoch)))
                case false =>
                  // NOT published: separate STALE from SATURATION. Re-check eligibility
                  // (cheap): stale initial => exact reset; stale live => discard; genuinely
                  // saturated => explicit oversize recovery (never a false positive).
                  elig.flatMap {
                    case false =>
                      if slot.lastFingerprint.isEmpty then staleHistoryReset(slot)
                      else IO(M2Metrics.discardedLateFrame())
                    case true =>
                      saturatedRecovery(SlotTag(slot.subId, slot.generation), CreditKind.History)
                  }
              }
          }
    }

  // ------------------------------------------------------------------ signals / tick

  def startPoller: IO[Unit] =
    // FOUR merged sources, one reader per socket: the shared change-signal bus (free,
    // immediate), a periodic SIGNAL SWEEP (cheap safety net: a wake that WAITS under a
    // running refresh is ALSO re-seen here — never lost), the server-wide CLOCK tick
    // (timer-driven re-reads; head may be unchanged) and the local idle timer (ZERO
    // database reads — only the rate-limited revalidation gate). The three refresh-
    // producing branches (signal / sweep / clock) serialize on ONE tick gate; the idle
    // branch stays independent.
    val checkInterval = math.max(50L, math.min(stallTimeout.toMillis / 2L, 500L))
    // BOTH worker streams TERMINATE on shuttingDown (a fresh liveness read per element,
    // takeWhile): the merged poller and the stall watchdog finish on their OWN when the
    // session closes, so shutdown never has to cancel the very fiber it runs on
    // (self-cancellation would interrupt teardown). Each ends within one tick / sleep
    // interval — bounded, no orphan.
    def isLive: IO[Boolean] = state.get.map(st => !st.shuttingDown)
    // ONE uncancelable block: the pre-start liveness check, BOTH starts, the SINGLE atomic
    // registration (BOTH handles in ONE state.modify — the SAME live-state shuttingDown gate
    // finalizeWorkers reads) and the cancel-on-reject all ride the SAME block. A session that
    // is ALREADY dead never launches worker I/O; a REJECTED registration cancels BOTH launched
    // fibers FROM THE PARENT (never self-await). Because registration and finalization share
    // the same live-state modify gate, a poller/watchdog can NEVER install after
    // finalizeWorkers has run (it would be rejected and cancelled from the parent).
    IO.uncancelable { _ =>
      state.get.flatMap { st =>
        if st.shuttingDown then IO.unit
        else
          for
            fiber <-
              (runtime.signalBus.discrete.evalMap(_ => onSignalTick)
                .merge(Stream.awakeEvery[IO](deps.config.windowPollMs.millis).evalMap(_ => onSignalTick))
                .merge(runtime.tickBus.discrete.evalMap(_ => onProjectionTick))
                .merge(Stream.awakeEvery[IO](deps.config.windowPollMs.millis).evalMap(_ => onIdleTick)))
                .evalMap(_ => isLive)
                .takeWhile(live => live)
                .compile
                .drain
                .start
            // ONE persistent watchdog fiber per socket: checks the stall deadline (forward
            // progress resets it) — never a one-shot arm/drain race. Terminates on shutdown.
            watchdog <- Stream.repeatEval(checkStalled *> IO.sleep(checkInterval.millis) *> isLive)
              .takeWhile(live => live)
              .compile.drain.start
            installed <- state.modify { s =>
              if s.shuttingDown then (s, false)
              else (s.copy(pollerFiber = Some(fiber), stallFiber = Some(watchdog)), true)
            }
            _ <- if installed then IO.unit else fiber.cancel *> watchdog.cancel
          yield ()
      }
    }

  private def onIdleTick: IO[Unit] =
    state.get.flatMap { st =>
      // Idle ticks NEVER reach the DB within the interval; the expiry check stays on the
      // REQUEST/signal/forced paths (expiry NOW there). The determination remains bounded
      // by the interval; its result is ignored here (no skip routing on the idle path).
      if st.shuttingDown then IO.unit
      else IO(M2Metrics.idleTick()) *> revalidateGate(forced = false, triggerEpoch = None).void
    }

  /**
   * The poller's merged branches run CONCURRENTLY (signal + sweep + clock tick + idle
   * timer); a second concurrent refresh of the same slot would double-emit with the same
   * base counter. ONE in-flight refresh per socket, enforced by a BOUNDED, cancellation-
   * safe SEMAPHORE (not a drop): a wake finding the gate held WAITS for the running
   * refresh, then runs — so a discrete signal or forced tick published behind a held
   * refresh is SERIALIZED (delivered as soon as the gate frees) instead of being dropped
   * to the next ~sweep. Signals COALESCE TO LATEST via the SignallingRef: each waiting
   * wake reads `runtime.currentSignal` AFTER taking the permit, so it acts on the newest
   * published signal (rapid changes collapse into the latest state; the periodic sweep
   * stays a cheap safety net, never the only delivery path).
   */
  private def withTickLock(action: => IO[Unit]): IO[Unit] =
    // ONE-flight serialization: `Semaphore[IO](1L)` + `permit.use` bounds OUTSTANDING
    // BRANCHES (at most ONE in-flight refresh per socket — NOT a wall-clock wait bound: a
    // waiter's wait depends on the holder's store work) and is CANCELLATION-SAFE (a waiter
    // cancelled before acquisition takes NO permit; the permit is released on normal exit,
    // error AND cancellation of the body — no leaked lock). The body is constructed LAZILY
    // (`IO.defer`) and runs AFTER the permit, so its `state` / `currentSignal` /
    // `revalidateGate` (authorization) reads happen UNDER the gate — never before it. NO
    // new fiber / queue / poll and NO recursive spin: each branch keeps its SINGLE existing
    // `evalMap` (one outstanding eval per branch) and wakes coalesce to the latest via the
    // SignallingRef. The idle branch (`onIdleTick`) and the stall watchdog do NOT take this
    // gate — they stay independent.
    tickGate.permit.use(_ => IO.defer(action))

  /**
   * One signal-processing pass. The DISCRETE wake is immediate; under contention it is
   * SERIALIZED by the tick gate (a wake arriving while a refresh runs WAITS for it, then
   * runs — it is NOT dropped). Each pass reads the CURRENT published signal (free — an
   * in-memory SignallingRef read, so rapid wakes coalesce to the latest) and every slot
   * re-checks its own cursor state, so an unchanged signal costs ZERO database reads. The
   * periodic sweep still re-runs this pass every `windowPollMs` as a cheap SAFETY NET — a
   * change is never lost, but delivery no longer DEPENDS on the sweep.
   */
  private def onSignalTick: IO[Unit] =
    withTickLock {
      // GATES FIRST (expiry NOW + scope determination; the published stamp's viewEpoch is the
      // epoch trigger — a moved epoch FORCES a real check, same-head included): a slot list
      // captured BEFORE the gates would be STALE — revalidation may have purged or adopted —
      // so the slots are read from the state AFTER the gates succeeded. An expired / uncertain /
      // lost-progress session makes NO progress this tick.
      runtime.currentSignal.flatMap { signal =>
        revalidateGate(forced = false, triggerEpoch = signal.stamp.map(_.viewEpoch)).flatMap {
          case false => IO.unit
          case true =>
            state.get.flatMap { st =>
              if st.shuttingDown then IO.unit
              else
                // The CHECKED signal is passed THROUGH to the slot handlers (a handler that
                // re-fetched would act on an UNCHECKED newer signal): a newer signal is
                // re-seen by the next sweep and gated THERE — never acted on unchecked.
                st.window.filterNot(_.purged).filterNot(_.snapshotPending).traverse_(w => onWindowSignal(w, signal)) *>
                  st.history.filterNot(_.purged).traverse_(h => onHistorySignal(h, signal))
            }
        }
      }
    }

  /**
   * CLOCK-driven projection tick: every live baseline re-reads + diffs WITHOUT any
   * head/coverage change (timer-driven stale-badge patching — the store carries no
   * clock; m2-reads.md §5 known-limits (4)). One bounded read per tick per connection:
   * the tick is ONE server-wide timer, never a per-client polling loop.
   */
  private def onProjectionTick: IO[Unit] =
    // The slot MUST be read INSIDE the tick lock (same as onSignalTick): capturing it
    // before the lock can grab a stale snapshot/projection counter, and a forced re-read
    // would then re-emit an already-applied patch and double-advance the counter (the
    // frame would carry the stale base/next while the state advanced the live one).
    withTickLock {
      // GATES FIRST — the forced path revalidates TOO (expiry NOW, never throttled), with the
      // epoch trigger from the published stamp: a slot list captured BEFORE the gates would be
      // stale after a revalidation purge.
      runtime.currentSignal.flatMap { signal =>
        revalidateGate(forced = false, triggerEpoch = signal.stamp.map(_.viewEpoch)).flatMap {
          case false => IO.unit
          case true =>
            state.get.flatMap { st =>
              if st.shuttingDown then IO.unit
              else
                st.window.filterNot(_.purged).filterNot(_.snapshotPending).traverse_(w =>
                  // The CLOCK-driven forced path is NEVER skip-routed: staleness here is
                  // timer-driven (not journal-provable), so it always re-reads + diffs. The
                  // CHECKED signal is passed through (no unchecked re-fetch inside the tick).
                  IO(M2RoutingMetrics.forcedRefresh()) *>
                    refreshWindowSlot(w, signal, forced = true))
            }
        }
      }
    }

  private def onWindowSignal(slot: M2WindowSlot, published: M2ForestSignal): IO[Unit] =
    // The CHECKED signal (the caller gated THIS signal's stamp): never re-fetch an
    // unchecked newer signal here — the next sweep re-sees a moved signal and gates it.
    if published.coverage < slot.lastCoverage || published.head < slot.lastThrough ||
      published.head < slot.journalEvalHead then
      // Regression HYPOTHESIS: the published signal may simply LAG a refresh/snapshot
      // that read a newer watermark (the store advanced between the sampler's sample
      // and this pass). Verify against a FRESH watermark/coverage read before
      // resetting — a delayed sampler must never tear down a healthy projection.
      runtime.sampleNow.attempt.flatMap {
        case Left(err) =>
          // Uncertain: never reset on a failed verification; the next wake retries.
          logError("m2SignalVerify", err) *> IO.unit
        case Right(fresh) =>
          if fresh.head < slot.lastThrough || fresh.head < slot.journalEvalHead ||
            fresh.coverage < slot.lastCoverage then
            // CONFIRMED regression (true head regression, or journal pruned /
            // emptied below the cursor): reset BOTH slots, never partial data.
            journalGapReset(slot)
          else
            // Sampler was stale: the FRESH signal proceeds ONLY after ITS stamp is gated
            // (a moved stamp forces a real check; never act on an unchecked signal).
            revalidateGate(forced = false, triggerEpoch = fresh.stamp.map(_.viewEpoch)).flatMap {
              case false => IO.unit
              case true  => onWindowSignalFresh(slot, fresh)
            }
      }
    else
      onWindowSignalFresh(slot, published)

  /** Non-regression signal handling for one window slot (published or verified-fresh). */
  private def onWindowSignalFresh(slot: M2WindowSlot, signal: M2ForestSignal): IO[Unit] =
    // Gate on the INDEPENDENT eval cursor (journalEvalHead) AND the stamp. lastThrough stays the
    // honest client-delivered watermark (advanced ONLY by a patch/baseline); a skip advances
    // journalEvalHead WITHOUT delivering anything. The caller's regression guard has already
    // ensured signal.head >= journalEvalHead (a stale signal is verified/reset there).
    if signal.head > slot.journalEvalHead then
      // A NEW forward head range to evaluate => conservative candidate routing (skip ONLY on
      // positive proof; otherwise refresh).
      routeOrRefresh(slot, signal)
    else if signal.head == slot.journalEvalHead then
      if signal.coverage == slot.lastCoverage && signal.stamp == slot.slotStamp then
        IO(M2Metrics.idleTick()) // truly idle: zero database reads
      else if signal.coverage != slot.lastCoverage && signal.stamp == slot.slotStamp then
        // Coverage-only move (head + stamp unchanged): adopt the fresh coverage hint, no read.
        updateWindowIfCurrent(slot, _.copy(lastCoverage = signal.coverage))
      else
        // STAMP-ONLY move (head unchanged, stamp moved — e.g. a viewEpoch bump at the same
        // head/coverage): NO new journal interval to prove, but the global-invalidation axis
        // moved => force the safe auth check / refresh. routeOrRefresh's interval is EMPTY here
        // (throughHead == afterHead) so it can NEVER skip; the refresh re-reads (fresh auth) +
        // covers-checks (a journal-prune coverage gap resets it).
        routeOrRefresh(slot, signal)
    else
      // Defensive: the signal lags the eval cursor (a stale sampler slipped past the guard).
      // NEVER refresh on a stale head — the next fresh sweep re-evaluates. Zero reads.
      IO.unit

  /**
   * CONSERVATIVE CANDIDATE ROUTING for ONE window slot's forward head range
   * `(journalEvalHead, signal.head]`. Skip the refresh ONLY on a POSITIVE, exact, contiguous
   * journal proof that the interval carries NO change relevant to this slot's view
   * ([[M2Invalidation.canSkip]]); ANY doubt => refresh. The skip advances the INDEPENDENT eval
   * cursor (`journalEvalHead`) to the proven `throughHead` WITHOUT touching `lastThrough` (the
   * honest delivered watermark), WITHOUT emitting any patch/ACK, and WITHOUT changing any
   * client-visible counter or credit/hint state.
   *
   * The shared suffix proof (`signal.proof` — the watcher's ONE query per advancing head) is
   * filtered IN-MEMORY to this slot's interval (never a per-socket DB query); if the eval
   * cursor lags beyond the suffix window, the filtered slice no longer starts at
   * `afterHead + 1`, [[M2Invalidation.canSkip]] rejects it, and the slot refreshes (which
   * re-anchors `journalEvalHead` to the current head) — pruning before the active sub thus
   * conservatively suppresses skips. The atomic guard RE-CHECKS the LIVE slot (purged /
   * superseded / pending / hint-unresolved / cursor-moved => NO skip) INSIDE the state update,
   * and the skip counter is bumped ONLY after the state actually installed.
   *
   * TWO independent axes must BOTH prove "unchanged" before a skip: (1) the JOURNAL interval
   * carries no relevant op ([[M2Invalidation.canSkip]]); (2) the STAMP is policy-identical
   * (viewEpoch equal — Pg bumps it on grants / visibility / topology / pruning) and the
   * claimWrites delta is EXACTLY the interval's well-formed claim/release count
   * ([[M2Invalidation.stampsAgree]]). ANY doubt on EITHER axis => refresh (never a skip).
   */
  private def routeOrRefresh(slot: M2WindowSlot, signal: M2ForestSignal): IO[Unit] =
    val afterHead = slot.journalEvalHead
    val throughHead = signal.head
    val subId = slot.params.subId
    val generation = slot.params.generation
    // Filter the SHARED suffix proof to this slot's exact interval (in-memory; no per-socket DB
    // query). A lagging eval cursor beyond the suffix window makes the slice miss its start, so
    // the validator rejects it and the slot refreshes (re-anchoring the cursor).
    val proofSlice = signal.proof.map(_.filter(_.commitHead > afterHead))
    // The predicates are the ACTUAL request's: the constructed extended WindowRequest IS the
    // read the skip stands in for (M2Records.toWindowRequest maps the watch frame — today the
    // frame carries no predicates field so the set is empty, but the SOURCE of truth is the
    // request itself, never a hard-coded guess).
    val journalOk = M2Invalidation.canSkip(forestId, afterHead, throughHead, proofSlice,
      slot.params.stage, M2Records.toWindowRequest(slot.extended).predicates, slot.snapshot,
      // M4-J1: a view-carrying slot NEVER takes the journal-safe skip — the filter
      // membership and the run-info enrichment ride this very read and the journal's safe
      // op classes cannot prove their stability. An absent view keeps the frozen routing.
      slot.params.view)
    // Stamp axis: policy-identical viewEpoch + claimWrites delta == the interval's well-formed
    // claim/release count. An UNJOURNALED claim write (Pg counts affected claim rows including
    // them) => the delta mismatches => NO skip.
    val stampOk = M2Invalidation.stampsAgree(slot.slotStamp, signal.stamp, proofSlice)
    // Session expiry checked NOW: an expired session never skips (revalidateGate owns the
    // purge + terminate). A lost scope would have purged this slot => the live recheck fails.
    val sessionLive = !sessionExpiry.exists(expiry => !Instant.now().isBefore(expiry))
    if journalOk && stampOk && sessionLive then
      // ATOMIC skip: RE-CHECK the LIVE slot (the captured one may be stale / purged / superseded
      // / pending / hint-unresolved / cursor-moved) INSIDE the state update, and advance the eval
      // cursor + adopt the FRESH coverage + stamp ONLY if every guard still holds. lastThrough
      // (the honest delivered watermark), the client credit ledger and projCounter are NEVER
      // touched by a skip; journalEvalHead stays independent of page.head.
      state.modify { s =>
        s.window.find(w => w.params.subId == subId && w.params.generation == generation) match
          case Some(w)
            if !s.shuttingDown && !s.scopeUncertain && !w.purged && !w.snapshotPending &&
              !w.probeDelayed &&
              // TOP-level requests NEVER carry a high-water key (by design: no hint is
              // requested and offscreen detection yields zero), so requiring it would block
              // EVERY top skip. Anchor-carrying (deep) slots skip ONLY with an ANCHORED key;
              // a pending / delayed probe NEVER skips (uncertain anchoring).
              (w.params.anchor.isEmpty || w.newRootsHighWater.isDefined) &&
              w.journalEvalHead == afterHead &&
              w.slotStamp == slot.slotStamp =>
            (s.copy(window = s.window.map(w2 =>
              if w2.params.subId == subId && w2.params.generation == generation then
                w2.copy(journalEvalHead = throughHead,
                  lastCoverage = signal.coverage,
                  slotStamp = signal.stamp)
              else w2)), true)
          case _ => (s, false)
      }.flatMap { applied =>
        if applied then IO(M2RoutingMetrics.routingSkip())
        else
          // The live slot was purged / superseded / pending / hint-unresolved / its cursor moved:
          // the skip did NOT install => refresh instead (the counter reflects the refresh).
          IO(M2RoutingMetrics.routingRefresh()) *>
            refreshWindowSlot(slot, signal, forced = false)
      }
    else
      IO(M2RoutingMetrics.routingRefresh()) *>
        refreshWindowSlot(slot, signal, forced = false)

  /**
   * Live window update: ONE fresh bounded re-read with the SAME exact extended request +
   * keyed diff => at most one coalesced patch. Journal gap => `journalGap` reset.
   * Oversize (>256 ops or >256 KiB) => `oversize` reset — never a truncated patch.
   */
  private def refreshWindowSlot(slot: M2WindowSlot, signal: M2ForestSignal, forced: Boolean): IO[Unit] =
    // The window read is singleflight-coalesced across concurrent identical same-actor reads
    // (see windowReadCoalesced); every per-slot decision below stays INDEPENDENT per slot.
    windowReadCoalesced(slot, signal).attempt.flatMap {
      case Left(err) =>
        // Transient read failure: skip this tick; the next wake retries.
        logError("m2WindowRefresh", err) *> IO.unit
      case Right(page) =>
        // STALE-PAGE GUARDS — never adopt / emit a page that no longer matches the checked
        // world: (a) the page's OWN stamp epoch DIFFERS from the CHECKED signal's => the read
        // crossed a global invalidation => force a REAL authorization determination against
        // the ACTUAL PAGE epoch (not the stale signal) BEFORE any adoption/emission (lost /
        // uncertain => NO emission this tick; the next wake retries); (b) the page epoch is
        // BEHIND the checked/published epoch => an OLDER page: NEVER emit it (an epoch behind
        // the authorized/published state must not ship; the next sweep re-reads the current
        // world); (c) the page lags the eval cursor => a stale coalesced page => discard
        // (never a false regression reset).
        val pageEpoch = page.routingStamp.map(_.viewEpoch)
        val checkedEpoch = signal.stamp.map(_.viewEpoch)
        val epochMoved = (pageEpoch, checkedEpoch) match
          case (Some(p), Some(c)) => p != c
          case _                  => false
        val pageStale = (pageEpoch, checkedEpoch) match
          case (Some(p), Some(c)) => p < c
          case _                  => false
        val staleVsEval = page.head < slot.journalEvalHead
        val authorized: IO[Boolean] =
          if pageStale then IO.pure(false) // never emit an older page behind authorized state
          else if epochMoved then
            revalidateGate(forced = true, triggerEpoch = pageEpoch)
          else
            // RE-FETCH the LATEST published stamp AFTER the read await: the epoch may have
            // advanced DURING a held read, so comparing only the captured signal could emit a
            // known-stale page. A page lagging the latest published stamp (same-head
            // claimWrites included) OR the slot's OWN adopted stamp is known-stale: NEVER emit
            // it; the next sweep re-reads the current world (no state advance).
            runtime.currentSignal.map { published =>
              !lagsStamp(page.routingStamp, published.stamp) &&
                !lagsStamp(page.routingStamp, slot.slotStamp)
            }
        // Covers-skip is for EQUAL heads ONLY (see M2Session.m2CoverageClass): an EMPTY range
        // (equal heads) is trivially covered => skip the redundant DB read; a REGRESSED page
        // head is NEVER covered => fail CLOSED with a reset (never ship a regressed `through`);
        // a FORWARD non-empty range pays the covers read UNCONDITIONALLY (journal-gap proof).
        val coverageOutcome: IO[Boolean] =
          M2Session.m2CoverageClass(page.head, slot.lastThrough) match
            case M2Session.M2CoverageClass.Empty     => IO.pure(true)
            case M2Session.M2CoverageClass.Regressed => IO.pure(false)
            case M2Session.M2CoverageClass.Forward   =>
              // LIVE refresh: trust the page's atomic coverage proof ONLY under EXACT scope
              // matching — requested forest = page forest = proof forest; exact non-negative
              // cursor (proof.afterHead == slot.lastThrough AND slot.lastThrough >= 0); exact
              // page.head == proof.throughHead; and a VALID present stamp. A correctly scoped
              // FALSE proof FAILS CLOSED (coverageOutcome=false => journalGapReset); a
              // malformed/mismatched/absent proof is NEVER construed as covered — pay the
              // authoritative separate covers read. NEVER substitute the eval head. Stamps and
              // coverage are NOT authorization: the independent `authorized` + post-read
              // eligibility gates still apply unchanged.
              M2Session.trustedCoverageVerdict(page, forestId, slot.lastThrough) match
                case Some(covered) => IO.pure(covered)
                case None => coversThrottled(slot.lastThrough, page.head)
        (authorized, coverageOutcome).tupled.flatMap { case (ok, covered) =>
          if !ok || staleVsEval then IO(M2Metrics.discardedLateFrame())
          else if !covered then journalGapReset(slot)
          else
            val subId = slot.params.subId
            val generation = slot.params.generation
            val partitioned = M2SnapshotPartition.partition(page, slot.params)
            val newTopRoot = M2CoreBridge.topRootOf(page)
            val plan = M2Diff.diff(slot.snapshot, partitioned.all, slot.params.anchor,
              page.anchorNeighbor.map(_.value), slot.params.stage)
            for
              probe <- offscreenNewRoots(slot, partitioned, newTopRoot, page.head)
              // RE-CHECK eligibility after the covers + roots probes and BEFORE even
              // adopting anchorNow / emitting no-op / patch / AnchorLost: a stale refresh
              // is DISCARDED for retry (the next wake re-reads) — NO counter advances.
              eligible <- windowEligiblePostRead(subId, generation, page.routingStamp,
                page.head, liveRefresh = true)
              // Anchor an unanchored high-water key (no hint; just set the key atomically).
              _ <-
                if !eligible then IO(M2Metrics.discardedLateFrame())
                else if probe.anchorNow then
                  probe.highWater.traverse_(hw =>
                    updateWindowIfCurrent(slot, _.copy(newRootsHighWater = Some(hw))))
                else IO.unit
              // The hint ships ONLY when there are new OFFSCREEN roots; the key advances
              // with the emitted patch (oversize/saturated => re-announce next refresh).
              // IN-PAGE absorption: new roots INSIDE the retained window are announced by
              // their UPSERT (never the hint), but the key MUST still absorb their birth —
              // otherwise a later DISPLACEMENT of that root (newer insertions push it out
              // of the bounded page) would re-announce it as an offscreen new root: a
              // double count of one and the same root. The key NEVER regresses: a
              // deletion/reorder lowers the newest birth BELOW the key => no absorption
              // (case `_`), and the unanchored case is handled by `anchorNow` above.
              absorbHighWater =
                if probe.count > 0 then probe.highWater
                else probe.highWater.filter(hv => slot.newRootsHighWater.exists(hwk => hv > hwk))
              operations =
                (if probe.count > 0 then List(M2PatchOp.NewRoots(probe.count)) else Nil) ++
                  plan.operations
              current <- stillCurrentWindow(subId, generation)
              _ <-
                if !current then IO(M2Metrics.discardedLateFrame())
                else if !eligible then IO.unit // stale: counted at the probe gate above
                else if operations.nonEmpty then
                  emitPatchOrOversizeReset(slot, page.head, signal, partitioned, newTopRoot,
                    plan, operations, absorbHighWater, probe.delayed, page.routingStamp)
                else
                  // No projection change: announce anchor loss (if any) and adopt the
                  // fresh cursor state WITHOUT advancing the projection counter.
                  plan.anchorLost.traverse_ { case (anchorId, neighbor) =>
                    emitControl(M2ServerFrame.AnchorLost(subId, generation, anchorId, neighbor))
                  } *>
                    updateWindowIfCurrent(slot, w => w.copy(
                      snapshot = partitioned.all,
                      // lastThrough is NOT advanced here: a no-op delivers NO patch, so the
                      // honest delivered watermark stays put. ONLY an emitted patch or the
                      // baseline advances lastThrough (a skip never touches it either).
                      lastCoverage = signal.coverage,
                      // The eval cursor advances on EVERY real read (no-op included): this
                      // head was EVALUATED against the journal even though no patch shipped.
                      journalEvalHead = page.head,
                      // Stamp axis: recorded from the ACTUAL read page (never the lagging signal).
                      slotStamp = page.routingStamp,
                      lastTopRoot = newTopRoot,
                      // A DELAYED probe arms the retry flag; a consistent probe clears it.
                      probeDelayed = probe.delayed,
                    ))
            yield ()
        }
    }

  /**
   * Emit one coalesced patch (+ anchor-loss announcement) and atomically install the
   * fresh baseline with the projection counter advanced strictly +1. Oversize (>256 ops
   * or >256 KiB encoded) resets with `oversize` — never a truncated patch.
   */
  private def emitPatchOrOversizeReset(
      slot: M2WindowSlot,
      head: Long,
      signal: M2ForestSignal,
      partitioned: M2SnapshotPartition.Result,
      newTopRoot: Option[String],
      plan: M2Diff.PatchPlan,
      operations: List[M2PatchOp],
      absorbHighWater: Option[Long],
      probeDelayed: Boolean,
      pageStamp: Option[RoutingStamp],
  ): IO[Unit] =
    val subId = slot.params.subId
    val generation = slot.params.generation
    val tag = SlotTag(subId, generation)
    val patchFrame = M2ServerFrame.Patch(subId, generation,
      WsSession.counterOf(slot.projCounter), WsSession.counterOf(slot.projCounter + 1L),
      WsSession.counterOf(head), slot.params.stage, operations)
    val text = M2Codec.encodeServer(patchFrame)
    val bytes = text.getBytes(StandardCharsets.UTF_8).length
    if operations.length > M2Protocol.Limits.MaxPatchOps ||
      bytes > M2Session.MaxPatchBytes || bytes > budgetBytes then
      IO(M2Metrics.resetSent(M2ResetReason.Oversize)) *>
        emitControl(M2ServerFrame.Reset(subId, generation, M2ResetReason.Oversize)) *>
        // This oversize path runs on the signal/tick fiber (refreshWindowSlot), NEVER on the
        // snapshot fiber: cancelling a still-in-flight STALE snapshot fiber is safe here and
        // is identity-guarded (isLiveTarget) so a SUCCESSOR's fiber is never touched.
        purgeWindowSlot(slot, cancelFiber = true)
    else
      // RE-CHECK eligibility before the ACTUAL emitCredited call: a stale refresh is
      // DISCARDED for retry — NO emission, NO counter advance (state stays put). The SAME
      // cheap check is passed to acquireCredit and re-evaluated at the top of EACH
      // reservation iteration (a credit wait can outrun this pre-call check).
      val elig = windowEligiblePostRead(subId, generation, pageStamp, head, liveRefresh = true)
      elig.flatMap {
        case false => IO(M2Metrics.discardedLateFrame())
        case true =>
          emitCredited(patchFrame, tag, CreditKind.Window, head, elig).flatMap {
            case false =>
              // NOT published: separate STALE from SATURATION. Re-check eligibility (cheap):
              // stale live refresh => discard for retry; genuinely saturated => explicit
              // oversize recovery. State NEVER advances for an unsent patch.
              elig.flatMap {
                case false => IO(M2Metrics.discardedLateFrame())
                case true => saturatedRecovery(tag, CreditKind.Window)
              }
            case true =>
              IO(M2Metrics.patchEmitted()) *>
                plan.anchorLost.traverse_ { case (anchorId, neighbor) =>
                  emitControl(M2ServerFrame.AnchorLost(subId, generation, anchorId, neighbor))
                } *>
                state.update(s => s.copy(window = s.window.map(w =>
                  if w.params.subId == subId && w.params.generation == generation && !w.purged then
                    w.copy(
                      snapshot = partitioned.all,
                      // Advance the high-water key ONLY when a patch actually shipped
                      // (oversize/saturated => keep the key => re-announce next refresh).
                      // absorbHighWater covers BOTH a shipped hint AND in-page absorption
                      // (an emitted upsert patch accounts for the in-page new roots).
                      newRootsHighWater = absorbHighWater.orElse(w.newRootsHighWater),
                      // The projection counter advances ONLY with an emitted patch: the
                      // client's counter and the server's stay in lockstep, strictly +1.
                      projCounter = w.projCounter + 1L,
                      lastThrough = head,
                      lastCoverage = signal.coverage,
                      // The eval cursor advances with the delivered patch (this head was evaluated).
                      journalEvalHead = head,
                      // Stamp axis: the patch read's ACTUAL page stamp (never the lagging signal).
                      slotStamp = pageStamp,
                      lastTopRoot = newTopRoot,
                      // A shipped patch clears/arms the delayed-probe retry flag in lockstep
                      // with the rest of the advanced slot state.
                      probeDelayed = probeDelayed,
                    )
                  else w)))
          }
      }

  /**
   * Roots-only ordered probe parameters (aggregate high-water source): from the TOP
   * (anchor=None), depth 1 (roots only). The engine orders roots by immutable birth DESC
   * (id ASC tiebreak), so the first depth-0 row is the newest authorized root.
   */
  private def rootProbeParams(base: M2WindowParams): M2WindowParams =
    base.copy(anchor = None, before = 0, after = M2Session.MaxOverscanRows, depth = 1)

  /**
   * The immutable birth of the newest authorized root (a roots-only ordered probe), used to
   * ANCHOR the high-water key at baseline. Best-effort: None on failure — the key stays
   * unanchored and new-root detection is delayed until a probe succeeds (never a guess).
   */
  private def newestAuthorizedRootBirth(base: M2WindowParams): IO[Option[Long]] =
    readWindowThrottled(rootProbeParams(base)).attempt.flatMap {
      case Right(probePage) => IO.pure(probePage.nodes.find(_.depth == 0).map(_.birth))
      case Left(err) => logError("m2RootProbe", err) *> IO.pure(None)
    }

  /**
   * Offscreen NewRoots (plan §4.5) via a BOUNDED newest-authorized-root HIGH-WATER KEY.
   * A roots-only ordered probe (newest-first, immutable birth/id) yields the newest root;
   * a root counts as NEW only when its birth is STRICTLY greater than the slot's
   * `newRootsHighWater` (anchored at baseline, advanced when a hint patch ships OR when
   * in-page new roots absorb their birth into an emitted upsert patch — never regressed).
   *
   *  - pre-existing offscreen roots are NEVER announced (their birth <= the anchored key);
   *  - deleting the newest root CANNOT produce a hint: the fresh newest birth falls BELOW
   *    the key even as OLD roots enter the probe (a single simple insertion yields exactly 1);
   *  - a rescan is idempotent (birth == key is not new);
   *  - if the probe fails OR STRADDLES the window read (a commit landed between the two
   *    reads: probe head ahead of the window read's head), detection is DELAYED (no hint,
   *    no absorption, no state change) — never a wrong count, never a double count of an
   *    in-page root the stale visible-page subtraction would miss;
   *  - roots already visible in the fresh page are announced by their upsert, not the hint.
   */
  private def offscreenNewRoots(
      slot: M2WindowSlot,
      partitioned: M2SnapshotPartition.Result,
      newTopRoot: Option[String],
      windowHead: Long,
  ): IO[OffscreenNewRoots] =
    slot.params.anchor match
      case None => IO.pure(OffscreenNewRoots(0, None, anchorNow = false, delayed = false)) // top: in-page upserts
      case Some(_) if newTopRoot == slot.lastTopRoot && !slot.probeDelayed =>
        // Newest root unchanged AND no pending retry: skip the probe (bounded cost). When a
        // PRIOR pass DELAYED (probeDelayed), the guard must NOT skip — the retry runs even
        // though the top root is unchanged, so a delayed detection is never dropped.
        IO.pure(OffscreenNewRoots(0, None, anchorNow = false, delayed = false))
      case Some(_) =>
        readWindowThrottled(rootProbeParams(slot.extended)).attempt.flatMap {
          case Left(_) => IO.pure(OffscreenNewRoots(0, None, anchorNow = false, delayed = true)) // DELAY, never guess
          case Right(probePage) =>
            // CONSISTENCY GATE (snapshot/watermark race): the probe is a SEPARATE read
            // AFTER the window read. A commit landing BETWEEN the two (probe head ahead
            // of the window read's head) makes the visible-page subtraction STALE: a root
            // inserted in between would be miscounted as offscreen-new even though it
            // sits INSIDE the retained window — it would ride its upsert on the next
            // consistent read, so a hint NOW would double-count one and the same root.
            // DELAY instead of guessing (same philosophy as a failed probe): no hint and
            // no absorption this pass; the next consistent refresh re-probes exactly.
            if probePage.head != windowHead then IO.pure(OffscreenNewRoots(0, None, anchorNow = false, delayed = true))
            else
              // Roots in DFS order = birth DESC, id ASC: the first depth-0 row is the newest.
              val rootKeys = probePage.nodes.collect { case n if n.depth == 0 => (n.birth, n.id.value) }
              val newestBirth = rootKeys.headOption.map(_._1)
              val freshWindowIds = partitioned.all.map(_.id).toSet
              slot.newRootsHighWater match
                case None =>
                  // Unanchored: anchor to the newest birth, announce NOTHING this pass.
                  IO.pure(OffscreenNewRoots(0, newestBirth, anchorNow = true, delayed = false))
                case Some(hwk) =>
                  // NEW = strictly greater birth than the key (never previously-existing roots).
                  val newRootIds = rootKeys.collect { case (birth, id) if birth > hwk => id }.toSet
                  val offscreenNew = newRootIds -- freshWindowIds
                  IO.pure(OffscreenNewRoots(offscreenNew.size, newestBirth, anchorNow = false, delayed = false))
        }

  // ------------------------------------------------------------------ history signal

  private def onHistorySignal(slot: M2HistorySlot, published: M2ForestSignal): IO[Unit] =
    // The CHECKED signal (the caller gated THIS signal's stamp) — passed through, never
    // re-fetched unchecked.
    if published.coverage < slot.lastCoverage || published.head < slot.lastHead then
      // Regression HYPOTHESIS — same stale-sampler rule as the window slot: verify
      // against a FRESH sample before resetting. A persistent journal loss (prune)
      // still resets; a merely delayed sampler does not.
      runtime.sampleNow.attempt.flatMap {
        case Left(err) =>
          logError("m2SignalVerify", err) *> IO.unit // uncertain: retry next wake
        case Right(fresh) =>
          if fresh.head < slot.lastHead || fresh.coverage < slot.lastCoverage then
            // CONFIRMED: true head regression or pruned journal — reset BOTH slots.
            journalGapResetHistory(slot)
          else
            // The FRESH signal proceeds ONLY after ITS stamp is gated (never unchecked).
            revalidateGate(forced = false, triggerEpoch = fresh.stamp.map(_.viewEpoch)).flatMap {
              case false => IO.unit
              case true  => onHistorySignalFresh(slot, fresh)
            }
      }
    else
      onHistorySignalFresh(slot, published)

  /** Non-regression signal handling for one history slot (published or verified-fresh). */
  private def onHistorySignalFresh(slot: M2HistorySlot, signal: M2ForestSignal): IO[Unit] =
    // A same-head viewEpoch move can HIDE a history subject WITHOUT changing workspaces/grants/
    // head — so an epoch move (vs the slot's last EMITTED epoch) also forces a re-read. An
    // UNESTABLISHED epoch (None) re-reads too: the initial-snapshot race. The re-read goes
    // through the normal authorized path; the auth clock is untouched.
    val epochMoved = signal.stamp.map(_.viewEpoch) != slot.lastViewEpoch
    if signal.coverage == slot.lastCoverage && signal.head == slot.lastHead && !epochMoved then
      IO.unit // nothing moved: zero reads
    else
      readHistoryThrottled(slot).attempt.flatMap {
        case Right(Right(page)) => emitHistoryPage(slot, page, signal)
        case Right(Left(_)) =>
          // Stale base from the POLLER path: an external reset — cancel the (possibly still
          // running) history fiber, guarded by exact live-slot identity inside.
          IO(M2Metrics.resetSent(M2ResetReason.StaleBase)) *>
            emitControl(M2ServerFrame.Reset(slot.subId, slot.generation, M2ResetReason.StaleBase)) *>
            purgeHistorySlot(slot, cancelFiber = true)
        case Left(err) =>
          // Transient poll failure: skip this tick; the next wake retries.
          logError("m2HistoryRefresh", err) *> IO.unit
      }

  private def stillCurrentHistory(slot: M2HistorySlot): IO[Boolean] =
    state.get.map(_.history.exists(h => h.subId == slot.subId &&
      h.generation == slot.generation && !h.purged))

  private def updateHistoryIfCurrent(
      slot: M2HistorySlot,
      f: M2HistorySlot => M2HistorySlot,
  ): IO[Unit] =
    state.update(s => s.copy(history = s.history.map(h =>
      if h.subId == slot.subId && h.generation == slot.generation && !h.purged then f(h) else h)))

  private def updateWindowIfCurrent(
      slot: M2WindowSlot,
      f: M2WindowSlot => M2WindowSlot,
  ): IO[Unit] =
    state.update(s => s.copy(window = s.window.map(w =>
      if w.params.subId == slot.params.subId && w.params.generation == slot.params.generation &&
        !w.purged then f(w) else w)))

  // ------------------------------------------------------------------ resets and purges

  /**
   * Journal gap (coverage regression, head regression, `covers` failure, empty coverage
   * after pruning): reset BOTH slots — never partial data. Queued content is dropped and
   * credit released; the client resnapshots at generation + 1.
   */
  private def journalGapReset(slot: M2WindowSlot): IO[Unit] =
    state.get.flatMap { st =>
      val windowTag = SlotTag(slot.params.subId, slot.params.generation)
      // EXACTLY-ONCE resets: a slot already PURGED has already received its Reset for
      // this exact generation — re-emitting would be a stale duplicate that breaks the
      // strictly-monotone reset/generation discipline (the history-signal pass can run
      // AFTER the window pass purged the history slot within the SAME signal tick).
      // The in-flight history read is cancelled here (symmetry with the snapshot
      // fiber): a purged slot must never keep occupying a read permit.
      val windowLive = st.window.exists(w => w.params.subId == slot.params.subId &&
        w.params.generation == slot.params.generation && !w.purged)
      val liveHistory = st.history.filterNot(_.purged)
      val historyTags = liveHistory.map(h => SlotTag(h.subId, h.generation)).toList
      // FIBER GUARD (identity-scoped, correction): a SUPERSEDED slot's reset must NEVER
      // cancel a SUCCESSOR generation's in-flight fiber. Cancel the snapshot fiber ONLY
      // while the window slot is STILL the live current one, and the history fiber ONLY
      // when a live history slot is actually being reset by this pass (never an unrelated
      // successor's read).
      (if windowLive then st.snapshotFiber.traverse_(_.cancel) else IO.unit) *>
        (if liveHistory.isDefined then st.historyFiber.traverse_(_.cancel) else IO.unit) *>
        IO(M2Metrics.resetSent(M2ResetReason.JournalGap)) *>
        (if windowLive then
          emitControl(M2ServerFrame.Reset(slot.params.subId, slot.params.generation,
            M2ResetReason.JournalGap))
        else IO.unit) *>
        liveHistory.traverse_(h =>
          emitControl(M2ServerFrame.Reset(h.subId, h.generation, M2ResetReason.JournalGap))) *>
        // Purge state FIRST (stray reservations then see dead slots), then drop queued
        // content and release credit for the exact purged tags.
        // The EXACT window target is RE-COMPUTED INSIDE this update — NOT the `windowLive`
        // captured before the asynchronous Reset emission above. That emission is an async
        // gap during which a successor generation can supersede this slot; the captured
        // flag would then be STALE by the time the Ref is written, clearing the SUCCESSOR's
        // in-flight snapshotFiber handle (a later reset of the successor could no longer
        // cancel its read => a leaked read permit). Only the slot that is STILL the exact
        // live current target at update time has its handle cleared.
        state.update { s =>
          val windowStillCurrent = s.window.exists(w =>
            w.params.subId == slot.params.subId &&
            w.params.generation == slot.params.generation && !w.purged)
          s.copy(
            window = s.window.map(w =>
              if w.params.subId == slot.params.subId && w.params.generation == slot.params.generation then
                w.copy(purged = true, snapshot = Nil, newRootsHighWater = None)
              else w),
            // Purge ONLY the CAPTURED live history slot (EXACT subId + generation): a newer
            // generation that superseded it between capture and this update must NOT be
            // purged (never clobber a successor); an already-purged slot is left as-is.
            history = s.history.map(h =>
              if liveHistory.exists(lh => lh.subId == h.subId && lh.generation == h.generation) then
                h.copy(purged = true, lastFingerprint = None)
              else h),
            // Clear the snapshot handle ONLY when the exact window target is STILL the live
            // current slot at this update; a stale reset NEVER clears a successor's handle.
            snapshotFiber = if windowStillCurrent then None else s.snapshotFiber,
          )
        } *>
        dropQueued(windowTag) *>
        historyTags.traverse_(t => dropQueued(t)) *>
        releaseCreditFor(windowTag) *>
        historyTags.traverse_(t => releaseCreditFor(t)) *>
        touchStallDeadline
    }

  private def journalGapResetHistory(slot: M2HistorySlot): IO[Unit] =
    // EXACTLY-ONCE + RACE-SAFE: act ONLY when the captured slot is STILL the live current
    // history slot (EXACT subId + generation, not purged). If it was already PURGED (the
    // window pass's journalGapReset won the same signal tick) OR SUPERSEDED by a newer
    // generation (an onHistory re-watch raced in), there is nothing to reset here — never
    // a stale/duplicate Reset for a dead generation, never clobbering a successor.
    state.get.flatMap { st =>
      val stillCurrent = st.history.exists(h => h.subId == slot.subId &&
        h.generation == slot.generation && !h.purged)
      if stillCurrent then
        IO(M2Metrics.resetSent(M2ResetReason.JournalGap)) *>
          emitControl(M2ServerFrame.Reset(slot.subId, slot.generation, M2ResetReason.JournalGap)) *>
          purgeHistorySlot(slot, cancelFiber = true)
      else IO.unit
    }

  /**
   * Oversize reset: purge the window slot (client resnapshots at generation + 1).
   * IDENTITY-SCOPED and self-cancel-safe (mirrors purgeHistorySlot / journalGapReset):
   *  - acts ONLY on the EXACT live current slot (subId + generation, not purged): purging a
   *    SUPERSEDED generation NEVER cancels/clobbers a SUCCESSOR's fiber or credit;
   *  - `cancelFiber = false` on the snapshot path (saturatedRecovery can run ON the snapshot
   *    fiber via runSnapshot): a self-cancel would deadlock. That fiber is stillCurrentWindow-
   *    guarded (sendParts discards once purged) and ends on its own after its bounded read, so
   *    the permit is never held past that read;
   *  - the snapshotFiber handle is cleared ONLY when the EXACT target is STILL the live current
   *    slot at update time (RE-COMPUTED INSIDE the update — never a stale captured flag that
   *    would clear a SUCCESSOR's in-flight handle and leak its read permit).
   */
  private def purgeWindowSlot(slot: M2WindowSlot, cancelFiber: Boolean): IO[Unit] =
    val tag = SlotTag(slot.params.subId, slot.params.generation)
    state.get.flatMap { st =>
      val isLiveTarget = st.window.exists(w => w.params.subId == slot.params.subId &&
        w.params.generation == slot.params.generation && !w.purged)
      val fiber = if cancelFiber && isLiveTarget then st.snapshotFiber else None
      // Purge state FIRST (stray reservations then see dead slots), then drop/release.
      state.update { s =>
        val windowStillCurrent = s.window.exists(w =>
          w.params.subId == slot.params.subId &&
          w.params.generation == slot.params.generation && !w.purged)
        s.copy(
          window = s.window.map(w =>
            if w.params.subId == slot.params.subId && w.params.generation == slot.params.generation then
              w.copy(purged = true, snapshot = Nil, newRootsHighWater = None)
            else w),
          // Clear the handle ONLY while the EXACT target is STILL the live current slot; a
          // stale/superseded purge NEVER clears a successor's in-flight snapshotFiber handle.
          snapshotFiber = if windowStillCurrent then None else s.snapshotFiber,
        )
      } *>
        dropQueued(tag) *>
        releaseCreditFor(tag) *>
        touchStallDeadline *>
        // Cancel LAST (mirrors purgeHistorySlot): the durable purge + credit release must
        // complete even when an external caller races the fiber — a cancel after the durable
        // purge can only end the fiber, never interrupt the purge or leak its reserved credit.
        fiber.traverse_(_.cancel)
    }

  private def purgeHistorySlot(slot: M2HistorySlot, cancelFiber: Boolean): IO[Unit] =
    val tag = SlotTag(slot.subId, slot.generation)
    state.get.flatMap { st =>
      // Cancel the fiber ONLY when (a) the caller asks AND (b) the purged slot is the LIVE
      // current slot — EXACT (subId, generation) identity. This never cancels a SUCCESSOR's
      // fiber (a stale/unrelated generation's reset must not kill a newer generation's
      // in-flight read) and never SELF-cancels (the StaleBase reset runs INSIDE the history
      // fiber, which then ends on its own — a cancel-waits-for-itself would deadlock).
      val isLiveTarget = st.history.exists(h =>
        h.subId == slot.subId && h.generation == slot.generation && !h.purged)
      val fiber = if cancelFiber && isLiveTarget then st.historyFiber else None
      state.update(s => s.copy(
        history = s.history.map(h =>
          if h.subId == slot.subId && h.generation == slot.generation then
            h.copy(purged = true, lastFingerprint = None)
          else h),
      )) *>
        dropQueued(tag) *>
        releaseCreditFor(tag) *>
        touchStallDeadline *>
        // Cancel LAST: the durable purge (state + credit release) must complete even when
        // an external caller races the fiber — a cancellation after the durable purge can
        // only ever end the fiber, never interrupt the purge or leak its reserved credit.
        fiber.traverse_(_.cancel)
    }

  // ------------------------------------------------------------------ revalidation

  /**
   * Bounded authorization revalidation (coordinator: "check auth and expiry before
   * request/change and promptly on idle ... cancel and purge queued on revocation").
   *
   * GATE SEMANTICS (round 3):
   *  - EXPIRY is checked NOW on EVERY gate call — never throttled by the interval.
   *  - The scope determination runs at most one small indexed workspace + grants query pair
   *    per connection per `m2RevalidateMs` — UNLESS forced (a moved `viewEpoch` on the
   *    published stamp, same-head included, forces a real check).
   *  - The auth clock (`grantsCheckedAt`) and the recorded scope epoch are stamped ONLY on a
   *    SUCCESSFUL check. A FAILED check leaves them untouched (retriable) and marks the
   *    session UNCERTAIN: no progress (no skip, no emission) until a check succeeds.
   *  - The check uses the ACTUAL current `workspacesFor(actor)` set (handshake scope passed
   *    from [[WsSession]]): ANY lost workspace — even with other Read remaining — or a lost
   *    Read grant cancels BOTH work fibers, atomically invalidates, drops queued
   *    data/credit for BOTH slots, purges them and announces `accessRevoked`. A transient
   *    read failure NEVER purges (bounded retry; the session is simply uncertain meanwhile).
   *  - Session expiry closes the socket for fresh authorization.
   */
  private def sessionGates: IO[Boolean] =
    // Cheap CLOSED-SESSION guard first; then the scope determination keyed on the CURRENT
    // published signal's stamp (a moved viewEpoch forces a real check even within the
    // interval — watch/history requests ride the epoch axis too, never a hard-coded None).
    checkSession.flatMap {
      case false => IO.pure(false)
      case true =>
        runtime.currentSignal.flatMap(sig =>
          revalidateGate(forced = false, triggerEpoch = sig.stamp.map(_.viewEpoch)))
    }

  /**
   * The scope-determination gate: `true` iff the session may make progress (verified scope,
   * not expired, not uncertain). `triggerEpoch` (when the caller has a published stamp) is the
   * `viewEpoch` the check must confirm; it is recorded ONLY on success and ONLY when defined
   * (an interval/idle check never clobbers the recorded epoch — the epoch axis is driven by
   * the signal path alone).
   */
  private def revalidateGate(forced: Boolean, triggerEpoch: Option[Long]): IO[Boolean] =
    // (1) EXPIRY NOW — never throttled, on ANY path.
    sessionExpiry match {
      case Some(expiry) if !Instant.now().isBefore(expiry) =>
        logClose("sessionExpired") *>
          accessRevokedPurge *>
          onTerminate(CloseCodes.Normal).as(false)
      case _ =>
        // (2) Determination — FORCED on ANY of:
        //     (a) the caller forces (the projection-tick path),
        //     (b) the session is UNCERTAIN (a failed check left the scope unverified: NO
        //         progress until a check succeeds),
        //     (c) the trigger epoch DIFFERS from the last successfully checked epoch (the
        //         published stamp moved — same-head included; an ABSENT recorded epoch is a
        //         mismatch too, so the first checked signal always verifies),
        //     (d) the revalidation interval expired.
        val now = System.nanoTime()
        grantsCheckedAt.get.flatMap { last =>
          state.get.flatMap { st =>
            val epochMoved = triggerEpoch.exists(t => st.scopeEpochChecked != Some(t))
            if forced || st.scopeUncertain || epochMoved || now - last >= revalidateNanos then
              doScopeCheck(forced, triggerEpoch)
            else
              // Within the interval, verified, epoch confirmed: ride the interval (no DB).
              IO.pure(true)
          }
        }
    }

  /**
   * ONE small indexed workspace + grants query pair (the SAME queries the M1 handshake runs).
   * Success stamps the auth clock + records the epoch + adopts the scope; failure marks the
   * session uncertain and leaves everything retriable (never a success stamp, never a purge).
   */
  private def doScopeCheck(forced: Boolean, triggerEpoch: Option[Long]): IO[Boolean] =
    // SERIALIZED: ONE auth check at a time per session (authGate) — concurrent idle/signal/
    // request paths can no longer interleave queries or overwrite each other's epoch result.
    // The gate state is RE-EVALUATED under the permit: expiry is checked NOW (IO.defer, a
    // FRESH read), and a re-query is skipped ONLY when nothing is forced, the scope is not
    // uncertain, the interval is not due and the epoch is confirmed. A DELAYED check can
    // NEVER regress the recorded epoch below a newer successful one (mergeScopeEpoch).
    authGate.permit.use { _ =>
      IO.defer {
        sessionExpiry match {
          case Some(expiry) if !Instant.now().isBefore(expiry) =>
            logClose("sessionExpired") *>
              accessRevokedPurge *>
              onTerminate(CloseCodes.Normal).as(false)
          case _ =>
            val now = System.nanoTime()
            (grantsCheckedAt.get, state.get).tupled.flatMap { case (last, st) =>
              // RE-EVALUATE under the permit with FRESH state: skip the re-query ONLY when
              // nothing is forced, the scope is NOT uncertain, the interval is NOT due, the
              // epoch IS confirmed and the session is live. An EQUAL triggerEpoch alone NEVER
              // skips — an UNCERTAIN scope, a DUE interval, a FORCED path or a DEAD session all
              // re-query (the prior shape accepted any equal epoch and dropped the interval).
              val epochMoved = triggerEpoch.exists(t => st.scopeEpochChecked != Some(t))
              val intervalDue = now - last >= revalidateNanos
              if st.shuttingDown then IO.pure(false)
              else if !forced && !st.scopeUncertain && !intervalDue && !epochMoved then IO.pure(true)
              else
                (deps.reads.workspacesFor(actor), deps.reads.grantsFor(actor)).tupled.attempt.flatMap {
                  case Left(err) =>
                    // FAILED check: NEVER stamp the auth clock, NEVER record the epoch — mark
                    // the session UNCERTAIN (no progress) and leave it retriable.
                    logError("revalidate", err) *>
                      state.update(s => s.copy(scopeUncertain = true)).as(false)
                  case Right((currentWorkspaces, grants)) =>
                    // Compare against the CURRENT reference (the handshake set on the first
                    // pass, then the adopted set): ANY lost workspace — even with other Read
                    // remaining — revokes the session; cached pages may be unauthorized.
                    state.get.flatMap { st =>
                      val lostWorkspace =
                        st.workspacesAtWelcome.exists(ws => !currentWorkspaces.contains(ws))
                      val lostRead = st.grantsAtWelcome.contains("Read") && !grants.contains("Read")
                      val mergedEpoch = mergeScopeEpoch(st.scopeEpochChecked, triggerEpoch)
                      if lostWorkspace || lostRead then
                        logClose("scopeRevoked") *>
                          accessRevokedPurge *>
                          // Adopt the post-revocation scope so the purge does not repeat.
                          state.update(s => s.copy(
                            workspacesAtWelcome = currentWorkspaces,
                            grantsAtWelcome = grants,
                            scopeEpochChecked = mergedEpoch,
                            scopeUncertain = false))
                            .as(false)
                      else
                        // SUCCESS: stamp the auth clock NOW (only on success), record the
                        // merged epoch, clear uncertainty and adopt the scope.
                        // M3-aware scope hook (M3-H-R2/R6): EVERY verified check that did NOT
                        // purge above fires the hook with `scopeChanged` (R6: a post-probe-marked
                        // socket must close once even when the grants are UNCHANGED, and an
                        // unchanged UNMARKED scope must cost ZERO database work — the hook
                        // decides from in-memory flags alone). On a CHANGED scope the negotiated
                        // M3 re-check runs — a Plant-grant-ONLY loss never reaches the
                        // lostRead/lostWorkspace purge above, so WITHOUT this hook a revoked
                        // socket could keep a stale announced choice set (and mutate again
                        // after a regrant) until its next m3 frame. The changed-scope re-check
                        // is one bounded access probe (lazy-gated store path) under authGate by
                        // design: no dbPermits -> authGate lock order exists on ANY path, and
                        // neither terminate nor the M3 purge gate takes authGate, so no deadlock
                        // is possible against termination. M1/M2 semantics: UNCHANGED (the hook
                        // is `None` on non-negotiated stacks and inert without an M3 session).
                        val scopeChanged =
                          currentWorkspaces != st.workspacesAtWelcome ||
                            grants != st.grantsAtWelcome
                        grantsCheckedAt.set(System.nanoTime()) *>
                          state.update(s => s.copy(
                            workspacesAtWelcome = currentWorkspaces,
                            grantsAtWelcome = grants,
                            scopeEpochChecked = mergedEpoch,
                            scopeUncertain = false)) *>
                          onScopeChange.map(f => f(scopeChanged)).getOrElse(IO.unit).as(true)
                    }
                }
            }
        }
      }
    }

  /**
   * Max-merge of the recorded scope epoch with a check's trigger epoch: a DELAYED check
   * (older viewEpoch) can NEVER regress the recorded epoch below a newer successful one.
   * `viewEpoch` is a monotonic store counter, so the max is the correct merge.
   */
  private def mergeScopeEpoch(existing: Option[Long], trigger: Option[Long]): Option[Long] =
    (existing, trigger) match
      case (Some(e), Some(t)) => Some(math.max(e, t))
      case (None, t)          => t
      case (e, None)          => e

  /** True when `page`'s stamp STRICTLY LAGS `ref` (an older viewEpoch, or the SAME viewEpoch
   *  with FEWER claimWrites). `None` on either side disables the comparison (fail-safe: a
   *  stampless page/signal never trips the stale guard — the unstamped fallback is kept). */
  private def lagsStamp(page: Option[RoutingStamp], ref: Option[RoutingStamp]): Boolean =
    (page, ref) match
      case (Some(p), Some(r)) =>
        p.viewEpoch < r.viewEpoch ||
          (p.viewEpoch == r.viewEpoch && p.claimWrites < r.claimWrites)
      case _ => false

  /** B REAL-7 verdict for ONE post-read world sample (ONE runtime.currentSignal +
   *  state.get + expiry read — the failure reason is NEVER re-sampled):
   *  Eligible / UnpublishedClaimLag (the EXACT live initial pending stamped
   *  baseline whose ONLY failing axis is a same-epoch claimWrites lag versus the
   *  LATEST publication — replaceable ONCE before any publication) / Ineligible
   *  (every other cause). The success predicate itself is unchanged:
   *  windowEligiblePostRead = (verdict == Eligible). */
  private enum SnapshotVerdict:
    case Eligible, UnpublishedClaimLag, Ineligible

  /**
   * CHEAP post-await eligibility for a WINDOW page (NO store IO: one SignallingRef read +
   * one state read + a fresh clock read via IO.defer). An expired / uncertain /
   * shutting-down session or a dead/superseded slot may NEVER deliver data read before the
   * await. Axes: the page stamp is not older than the LATEST publication or the slot's
   * ADOPTED stamp (same-head claimWrites included), the successfully-checked epoch EQUALS
   * the page's viewEpoch, and (LIVE refresh only) the page head is not behind the slot's
   * adopted eval cursor. ALL-None (unstamped) works; a KNOWN stamp against a MISSING one
   * is NOT safe (fail closed). The INITIAL pending slot has no adopted stamp BY DESIGN (that
   * axis stays disabled until the baseline installs). The published head is NEVER compared
   * against the page head (irrelevant activity advances must not invalidate anything).
   */
  private def windowEligiblePostRead(
      subId: String,
      generation: Counter,
      pageStamp: Option[RoutingStamp],
      pageHead: Long,
      liveRefresh: Boolean,
  ): IO[Boolean] =
    snapshotVerdict(subId, generation, pageStamp, pageHead, liveRefresh)
      .map(_ == SnapshotVerdict.Eligible)

  /** B REAL-7: the SINGLE sample behind windowEligiblePostRead and the two
   *  pre-publication checkpoints. UnpublishedClaimLag requires ALL existing
   *  eligibility conditions EXCEPT vsPublished (session guards, adopted-stamp axis,
   *  epochOk, headOk all hold), the EXACT live initial pending stamped slot
   *  (snapshotPending + empty slotStamp), !liveRefresh, VALID nonnegative known page
   *  AND published stamps with EQUAL viewEpoch and the page claimWrites strictly
   *  lower — so the claim lag is the SOLE failing axis; gates are never weakened. */
  private def snapshotVerdict(
      subId: String,
      generation: Counter,
      pageStamp: Option[RoutingStamp],
      pageHead: Long,
      liveRefresh: Boolean,
  ): IO[SnapshotVerdict] =
    IO.defer {
      runtime.currentSignal.flatMap { published =>
        state.get.map { st =>
          val expired = sessionExpiry.exists(e => !Instant.now().isBefore(e))
          val live = st.window.filter(w =>
            w.params.subId == subId && w.params.generation == generation && !w.purged)
          val vsPublished = (pageStamp, published.stamp) match
            case (None, None)       => true // unstamped fallback works
            case (Some(_), None)    => false // known page vs missing publication: NOT safe
            case (None, Some(_))    => false // missing page vs known publication: NOT safe
            case (Some(p), Some(r)) => !lagsStamp(Some(p), Some(r))
          val vsAdopted = live.flatMap(_.slotStamp) match
            // Adopted-stamp None is ONLY safe on an INITIAL PENDING slot (baseline not yet
            // installed) or an UNSTAMPED live page (store carries no stamps); a stamped live
            // page with no adopted stamp is NOT safe.
            case None => !liveRefresh || pageStamp.isEmpty
            case Some(a) => (pageStamp, Some(a)) match
              case (None, _)    => false // missing page vs known adopted: NOT safe
              case (Some(p), _) => !lagsStamp(Some(p), Some(a))
          // DIRECT Option equality against scopeEpochChecked: both None allowed; a MIXED
          // scope stamp (one known, one missing) is NOT safe.
          val epochOk = st.scopeEpochChecked == pageStamp.map(_.viewEpoch)
          val headOk =
            if liveRefresh then live.exists(w => pageHead >= w.journalEvalHead) else true
          val sessionGuards =
            !st.shuttingDown && !st.scopeUncertain && !expired && live.isDefined
          if sessionGuards && vsPublished && vsAdopted && epochOk && headOk then
            SnapshotVerdict.Eligible
          else if !liveRefresh && sessionGuards && vsAdopted && epochOk && headOk &&
                  !vsPublished &&
                  live.exists(w => w.snapshotPending && w.slotStamp.isEmpty) &&
                  ((pageStamp, published.stamp) match
                    case (Some(p), Some(r)) =>
                      p.viewEpoch >= 0L && p.claimWrites >= 0L &&
                        r.viewEpoch >= 0L && r.claimWrites >= 0L &&
                        p.viewEpoch == r.viewEpoch && p.claimWrites < r.claimWrites
                    case _ => false)
            then SnapshotVerdict.UnpublishedClaimLag
          else SnapshotVerdict.Ineligible
        }
      }
    }

  /**
   * CHEAP post-await eligibility for one HISTORY page (shared initial/live; NO store IO):
   * the CAPTURED signal's viewEpoch must EQUAL the latest publication's and the
   * successfully-checked epoch (a same-head move can HIDE the subject), the session must be
   * live / not uncertain / unexpired and the EXACT slot still live and non-purged. ALL-None
   * (unstamped) works; known vs missing is NOT safe.
   */
  private def historyEligiblePostRead(slot: M2HistorySlot, captured: M2ForestSignal): IO[Boolean] =
    IO.defer {
      runtime.currentSignal.flatMap { published =>
        state.get.map { st =>
          val expired = sessionExpiry.exists(e => !Instant.now().isBefore(e))
          val slotOk = st.history.exists(h =>
            h.subId == slot.subId && h.generation == slot.generation && !h.purged)
          val capturedEpoch = captured.stamp.map(_.viewEpoch)
          val epochVsPublished = (capturedEpoch, published.stamp.map(_.viewEpoch)) match
            case (Some(c), Some(p)) => c == p
            case (None, None)       => true
            case _ => false // known vs missing: NOT safe
          // DIRECT Option equality against scopeEpochChecked: both None allowed; a MIXED
          // scope stamp is NOT safe.
          val epochVsChecked = st.scopeEpochChecked == capturedEpoch
          !st.shuttingDown && !st.scopeUncertain && !expired && slotOk &&
            epochVsPublished && epochVsChecked
        }
      }
    }

  /** Scoped purge on grant loss / expiry: cancel work, drop queued content, release credit. */
  private def accessRevokedPurge: IO[Unit] =
    // ATOMIC capture-and-clear in ONE modify: the captured slots decide the Reset emissions
    // and the gauge decrements — a concurrent shutdown can no longer interleave between a
    // stale read and the clear. GAUGE EXACTLY ONCE PER EXISTING SLOT: any slot that exists
    // at purge time still holds its install increment (the purges themselves NEVER
    // decrement; unwatch REMOVES the slot; shutdown is once-only) — so EVERY captured slot
    // is decremented, purged or not. The old `!purged` filter skipped exactly the slots
    // whose increment would otherwise LEAK (a purged slot cleared here was never released).
    // A purged slot ALSO never receives a duplicate Reset (it already got its own) and its
    // resetSent is not counted.
    // ONE uncancelable block: the atomic capture-and-clear AND the ENTIRE owed cleanup
    // (fiber cancels, queued drops, resets, gauge decrements) ride the SAME block — a
    // cancellation can NEVER split them. (The prior shape ran the capture modify OUTSIDE the
    // block, so a cancel between the clear and the cleanup skipped the drops/resets/decrements
    // the capture had already decided.)
    IO.uncancelable { _ =>
      state.modify { s =>
        (s.copy(
          window = None,
          history = None,
          snapshotFiber = None,
          historyFiber = None,
          creditLedger = Nil,
          reservedBytes = 0L,
        ), (s.window, s.history, s.snapshotFiber, s.historyFiber))
      }.flatMap { case (windowSlot, historySlot, snapshotFiber, historyFiber) =>
        // Cancel BOTH pending work fibers (window snapshot + history) as part of the atomic
        // invalidate: no in-flight read may land after the purge.
        snapshotFiber.traverse_(_.cancel) *>
          historyFiber.traverse_(_.cancel) *>
          // DROP the queued content for BOTH slots BEFORE the resets: a lost scope must
          // NEVER leave queued window/history frames visible in the transport buffer.
          windowSlot.traverse_(w => dropQueued(SlotTag(w.params.subId, w.params.generation))) *>
          historySlot.traverse_(h => dropQueued(SlotTag(h.subId, h.generation))) *>
          // M3 (narrow M3-slot addition, server/m3-session.md §4): a revoked scope must NEVER
          // leave queued creation frames visible either. The reserved M3 tag (a NUL-prefixed
          // subId no client can forge) routes through WsSession's dropQueued to the M3
          // revocation hook (WsSession.purgeM3Scoped => M3Session.onScopeRevoked): it sets the
          // per-connection revoked flag AND drops the queued scoped frames, serialized against
          // M3 emission through the M3 session's own small gate — so an in-flight creation
          // reply can NEVER land as stale scoped data after this purge, and scoped M3 is never
          // re-opened on this connection. Idempotent on progressive stacks without an M3
          // session (the plain tag drop is inert). M1/M2 slot handling is byte-unchanged.
          dropQueued(M3Session.QueuedTag) *>
          // M4 (narrow M4-slot addition, server/m4-contract.md §6): the SAME revoked scope
          // must NEVER leave queued management/explanation frames visible either. The
          // reserved M4 tag routes through WsSession's dropQueued to the M4 revocation hook
          // (WsSession.purgeM4Scoped => M4Session.onM2Purge): per-connection revoked flag +
          // queued scoped drop, serialized against M4 emission through the M4 session's own
          // gate — an in-flight M4 reply can NEVER land as stale scoped data after this
          // purge. Idempotent without an M4 session (plain tag drop is inert); the M2
          // pending-purge semantics and the M3 scope-termination path above are UNCHANGED.
          dropQueued(M4Session.QueuedTag) *>
          windowSlot.traverse_ { slot =>
            IO(M2Metrics.resetSent(M2ResetReason.AccessRevoked)).whenA(!slot.purged) *>
              (if !slot.purged then
                emitControl(M2ServerFrame.Reset(slot.params.subId, slot.params.generation,
                  M2ResetReason.AccessRevoked))
              else IO.unit)
          } *>
          historySlot.traverse_ { slot =>
            if !slot.purged then
              emitControl(M2ServerFrame.Reset(slot.subId, slot.generation,
                M2ResetReason.AccessRevoked))
            else IO.unit
          } *>
          windowSlot.traverse_(_ => IO(M2Metrics.windowSubStopped())) *>
          historySlot.traverse_(_ => IO(M2Metrics.historySubStopped())) *>
          touchStallDeadline
      }
    }

  // ------------------------------------------------------------------ lifecycle

  def shutdown: IO[Unit] =
    // ONCE-ONLY + CANCELLATION-SAFE + SHORT close transition: the atomic shuttingDown flip,
    // the state/credit capture-and-clear and the gauge transitions happen in ONE uncancelable
    // step with NO fiber cancels, NO joins and NO self-await ANYWHERE — so ANY fiber may run
    // it (the stall watchdog on stallFiber, revalidation on pollerFiber, the transport
    // finalizer) without ever awaiting/cancelling itself. (The previous version's trailing
    // cancel phase ran ON the worker: `stallFiber.cancel` from the watchdog ITSELF — a
    // self-cancel no takeWhile can save — interrupting the phase mid-way and skipping the
    // remaining cancels.) The worker fibers are cancelled AND joined by the transport-owned
    // finalizer (WsSession.onConnectionEnd => [[finalizeWorkers]]), which ALWAYS runs when
    // the connection stream ends — even when `closed` was already flipped here — so no
    // async orphan survives. No gauge decrements twice: clearing window/history here makes
    // every LATER decrement path (unwatch / access-revoked / reset purge) see no live slot,
    // and shutdown itself is gated by the once-only flip.
    IO.uncancelable { _ =>
      state.modify { st =>
        if st.shuttingDown then (st, (false, false, false))
        else
          val windowDefined = st.window.isDefined
          val historyDefined = st.history.isDefined
          // The result is ALWAYS a TUPLE (never Option): no None/Some LUB inference hazard,
          // and the flatMap match is total.
          (st.copy(
            shuttingDown = true,
            window = None, history = None,
            creditLedger = Nil, reservedBytes = 0L,
          ), (true, windowDefined, historyDefined))
      }.flatMap { case (first, windowDefined, historyDefined) =>
        if !first then IO.unit // already closing/closed: exactly-once, never a double gauge
        else
          (if windowDefined then IO(M2Metrics.windowSubStopped()) else IO.unit) *>
            (if historyDefined then IO(M2Metrics.historySubStopped()) else IO.unit) *>
            IO(M2Metrics.connectionStopped())
      }
    }

  /**
   * Worker cancellation + JOIN — TRANSPORT-OWNED lifecycle: called ONLY from
   * WsSession.onConnectionEnd (the receive-stream finalizer), NEVER from a worker fiber, so
   * nothing ever waits on itself. Cancel ALL work fibers FIRST, then join them: no async
   * orphan outlives the connection's finalization. Idempotent — cancelling/joining an
   * already-ended fiber is inert, so a worker that self-terminated (the shuttingDown
   * takeWhile) or a second call is harmless. [[shutdown]] deliberately leaves the fiber
   * handles intact (it only clears slots/credit) so this phase can still reach them.
   */
  def finalizeWorkers: IO[Unit] =
    state.get.flatMap { st =>
      val fibers = st.snapshotFiber.toList ++ st.historyFiber.toList ++
        st.stallFiber.toList ++ st.pollerFiber.toList
      fibers.traverse_(_.cancel) *> fibers.traverse_(_.join.void)
    }

  // ------------------------------------------------------------------ logging (no untrusted payloads)

  private def logClose(reason: String): IO[Unit] =
    IO(Console.err.println(s"[darkforest m2 ws] conn=$connId actor=$logActor close=$reason"))

  private def logError(where: String, err: Throwable): IO[Unit] =
    IO(Console.err.println(s"[darkforest m2 ws] conn=$connId actor=$logActor $where failed: ${err.getClass.getSimpleName}"))

  /** M9 private-path logging discipline (plant mode ONLY): the session actor is NEVER
   *  rendered — no user data in logs on the M9 path; every other stack keeps the frozen
   *  format byte-identical. */
  private def logActor: String =
    if deps.privateRuntime.exists(_.mode == PrivateMode.Plant) then "<redacted>" else actor.value

/**
 * Snapshot partitioning (coordinator: "partition list by stable absolute slot into
 * visible geometry (anchor area + ~one screen), same slots enriched with labels,
 * remaining surrounding rows as overscan including before/after, NO appending
 * off-order"). ONE read, ONE DFS order; slots are absolute page indexes; geometry and
 * overscan are disjoint; `all` is the ENTIRE bounded baseline (diff base, incl.
 * overscan).
 */
private[server] object M2SnapshotPartition:

  final case class Result(
      /** Visible geometry rows (full records — the labels band overlays the same slots). */
      geometry: List[M2NodeRecord],
      /** Remaining surrounding rows (before/after of the core window + extended margin). */
      overscan: List[M2NodeRecord],
      /** The ENTIRE bounded snapshot in DFS order (the diff base). */
      all: List[M2NodeRecord],
      /** Root ids of the baseline (offscreen NewRoots set difference). */
      rootIds: Set[String],
  )

  def partition(page: darkforest.core.WindowPage, params: M2WindowParams): Result =
    val rows = M2Records.coreRows(page, params.stage)
    // M7 REOPEN-OPEN-CONVERSATION: a REAL (non-Root, non-Aggregate) child whose OWN
    // authorized conversation differs from its IN-PAGE parent's is an override the client
    // cannot infer (ordinary inheritance resolves through the visible parent). Compare the
    // grant-authorized rows WITHIN this same bounded page — never a non-authorized id.
    // `edgeClipped` rows (parent off-page) are already linked by toRecord and left untouched
    // here; in-page rows whose conversation equals their parent's are NOT emitted.
    val convById = rows.map(n => n.id.value -> n.conversationId.value).toMap
    val aggregateStage = params.stage == ZoomStage.Aggregate
    val full = rows.zipWithIndex.map { case (node, index) =>
      val record = M2Records.toRecord(node, index, params)
      val parentConv = node.parentId.flatMap(pid => convById.get(pid.value))
      val distinct = !aggregateStage && node.kind != darkforest.core.NodeKind.Root && !node.edgeClipped && parentConv.exists(_ != node.conversationId.value)
      if distinct then record.copy(linkConversation = Some(node.conversationId.value)) else record
    }
    val anchorIndex = params.anchor.flatMap { id =>
      val idx = full.indexWhere(_.id == id)
      if idx < 0 then None else Some(idx)
    }
    val focus = anchorIndex.getOrElse(0) // anchor=null (top) or a missing anchor: top area
    val coreStart = math.max(0, focus - params.before)
    val coreEnd = if full.isEmpty then -1 else math.min(full.length - 1, focus + params.after)
    // Geometry region: the anchor area plus ~one screen (server paint policy,
    // server/m2-contract.md §3). The rest of the bounded read is overscan.
    val geoStart = math.max(coreStart, focus - M2Session.ScreenRows / 2)
    val geoEnd = math.min(coreEnd, geoStart + M2Session.ScreenRows)
    val geometry = full.filter(r => r.slot >= geoStart && r.slot <= geoEnd)
    val overscan = full.filterNot(r => r.slot >= geoStart && r.slot <= geoEnd)
    Result(
      geometry = geometry,
      overscan = overscan,
      all = full,
      rootIds = rows.collect { case n if n.kind == darkforest.core.NodeKind.Root => n.id.value }.toSet,
    )

/** Full per-connection M2 state (frames are processed sequentially; fibers guard writes). */
private[server] final case class M2SessionState(
    window: Option[M2WindowSlot],
    history: Option[M2HistorySlot],
    /** FIFO credit ledger (oldest first): reserved-before-enqueue, strict-FIFO-ACK released. */
    creditLedger: List[CreditEntry],
    /** Sum of reserved (unACKed) bytes across the ledger — the actual queued+inflight bound. */
    reservedBytes: Long,
    snapshotFiber: Option[cats.effect.Fiber[IO, Throwable, Unit]],
    historyFiber: Option[cats.effect.Fiber[IO, Throwable, Unit]],
    stallFiber: Option[cats.effect.Fiber[IO, Throwable, Unit]],
    /** Session-level poller fiber (merged signal/clock/idle sources): stored IN state so
     *  finalizeWorkers reaches it through the SAME live-state gate startPoller registers
     *  under — a poller can never install after finalization has run. */
    pollerFiber: Option[cats.effect.Fiber[IO, Throwable, Unit]],
    /** Stall deadline (nanoTime): set by forward progress, checked by the watchdog. */
    stallDeadline: Option[Long],
    grantsAtWelcome: List[String],
    /**
     * The actor's ACTUAL workspace scope at handshake (Read-granted workspaces, passed from
     * [[WsSession]]). Revalidation re-reads `workspacesFor(actor)` and compares: ANY lost
     * workspace (even with other Read remaining) revokes the session — cached pages may
     * reference now-unauthorized scope.
     */
    workspacesAtWelcome: List[String],
    /**
     * The `viewEpoch` a SUCCESSFUL scope determination last confirmed (the signal path's
     * epoch trigger; an interval/idle check never clobbers it). A published stamp whose
     * `viewEpoch` DIFFERS forces a real re-check (same-head included).
     */
    scopeEpochChecked: Option[Long],
    /**
     * A FAILED scope check left the session's authorization UNVERIFIED: no progress (no skip,
     * no emission) until a check succeeds. Never set by a successful check; a lost-scope
     * revocation clears it (the scope IS verified — as lost).
     */
    scopeUncertain: Boolean,
    shuttingDown: Boolean,
)

object M2Session:

  /**
   * Pure classification of the journal-coverage range `(lastThrough, page.head]` for a live
   * window refresh — the covers-skip correction. EXTRACTED as a PURE function so the
   * fail-closed regression branch is DIRECTLY unit-testable: a session-path regression is
   * caught (and thus masked) by the signal path's own `sampleNow` verification, so an
   * integration test of THIS branch alone would be vacuous.
   *  - `Empty`:     page.head == lastThrough — the range contains NO journal heads to verify,
   *                 so it is trivially covered and the redundant `covers` DB read is skipped.
   *  - `Regressed`: page.head <  lastThrough — NEVER "covered": the caller MUST fail CLOSED
   *                 (journal-gap reset). Treating a regression as covered would ship a
   *                 regressed `through` to the client.
   *  - `Forward`:   page.head >  lastThrough — a NON-EMPTY range; the `covers` read is paid
   *                 UNCONDITIONALLY (journal-gap detection preserved exactly).
   */
  private[server] enum M2CoverageClass:
    case Empty, Regressed, Forward

  /** See [[M2Session.M2CoverageClass]]. */
  private[server] def m2CoverageClass(pageHead: Long, lastThrough: Long): M2CoverageClass =
    if pageHead == lastThrough then M2CoverageClass.Empty
    else if pageHead < lastThrough then M2CoverageClass.Regressed
    else M2CoverageClass.Forward

  /**
   * The PURE, fail-closed trust gate for a live page's atomic coverage proof (A's
   * `WindowPage.coverageProof`). `Some(covered)` ONLY when EVERY scope condition holds EXACTLY:
   * session forest == page forest == proof forest; `lastThrough >= 0` AND `proof.afterHead ==
   * lastThrough`; `proof.throughHead == page.head`; and a VALID present stamp on the page.
   * `None` (absent / malformed / mismatched / unknown stamp) => the caller pays the authoritative
   * separate covers read — a malformed proof is NEVER construed as covered. Stamps and coverage
   * are NOT authorization (the independent auth/eligibility gates are unaffected). EXTRACTED as a
   * pure predicate so the exact/malformed scoped-proof decisions are unit-testable.
   */
  private[server] def trustedCoverageVerdict(
      page: WindowPage,
      sessionForestId: ForestId,
      lastThrough: Long,
  ): Option[Boolean] =
    page.coverageProof.flatMap { proof =>
      val trusted = sessionForestId == page.forestId && sessionForestId == proof.forestId &&
        lastThrough >= 0L && proof.afterHead == lastThrough &&
        proof.throughHead == page.head &&
        M2Runtime.validRoutingStamp(page.routingStamp)
      if trusted then Some(proof.covered) else None
    }

  /**
   * Pure model of the three stall-deadline transitions — EXTRACTED (and the live
   * touch/arm/reset defs DELEGATE to this same function) so the masking-resistance
   * semantics are DIRECTLY unit-testable without timing or fiber scheduling, and the model
   * CANNOT drift from the live behavior. Inputs describe the ledger/session state AT the
   * transition:
   *  - `deadlineSet`:  whether a stall deadline currently exists.
   *  - `ledgerEmpty`:  whether the credit ledger is EMPTY at the transition (for Arm this is
   *                    AFTER the reservation is added; for Touch/Reset AFTER the cleanup/ACK
   *                    consumed entries).
   *  - `shuttingDown`: whether the session is closing (any transition then CLEARS).
   * The returned action is exactly what the live def applies to the state.
   */
  private[server] enum M2StallDeadlineTransition:
    case Touch, Arm, Reset

  private[server] enum M2StallDeadlineAction:
    case Clear, Arm, Reset, Keep

  /** See [[M2Session.M2StallDeadlineTransition]]. */
  private[server] def m2StallDeadlineDecision(
    transition: M2StallDeadlineTransition,
    deadlineSet: Boolean,
    ledgerEmpty: Boolean,
    shuttingDown: Boolean,
  ): M2StallDeadlineAction =
    if shuttingDown || ledgerEmpty then M2StallDeadlineAction.Clear
    else transition match
      case M2StallDeadlineTransition.Touch => M2StallDeadlineAction.Keep
      case M2StallDeadlineTransition.Arm =>
        if !deadlineSet then M2StallDeadlineAction.Arm else M2StallDeadlineAction.Keep
      case M2StallDeadlineTransition.Reset => M2StallDeadlineAction.Reset

  /** Hard engine bound (ReadPolicy.MaxPageLimit); requests are validated ≤499+1. */
  val MaxWindowReadRows: Int = 500

  /** m2-contract.md §3: ≤128 nodes per part; the geometry bound stays under 256 KiB. */
  val MaxNodesPerPart: Int = 128

  /** Safety margin under the 256 KiB first-geometry contract bound (estimate-based). */
  val GeometryBudgetBytes: Int = 200 * 1024

  /** Overscan prefetch depth per side (bounded; the extended read stays ≤500 rows). */
  val MaxOverscanRows: Int = 32

  /** Visible geometry height (~one screen): the anchor area plus this many rows. */
  val ScreenRows: Int = 32

  /** Per-socket patch bound: >256 ops or >256 KiB encoded => reset{oversize}, never truncate. */
  val MaxPatchBytes: Int = 256 * 1024

  /** Reserved headroom for M1 command results/receipts inside the 1 MiB socket bound. */
  val CommandReserveBytes: Int = 256 * 1024

  /** Per-connection cap on outstanding concurrent reads (throttle). */
  val ReadPermits: Int = 2

  /** Per-connection cap on outstanding (unACKed) frames — bounds the ledger itself. */
  val MaxOutstandingParts: Int = 128

  /** Credit-wait poll interval while a frame momentarily exceeds the bound. */
  val CreditPollMs: Long = 20L

  /**
   * Truncate event/ROW pairs so one page frame fits the per-socket bound (order kept;
   * `hasMore` stays honest; the cursor is re-pointed at the LAST RETURNED row by the
   * caller — never kept at the original page end). Conservative per-row estimate for
   * {t, kind, data}; the ACTUAL bound is still the byte credit at emit time.
   */
  def truncatePairsToBudget(
      pairs: List[(darkforest.core.HistoryEvent, darkforest.wire.HistoryRow)],
      budgetBytes: Int,
  ): (List[(darkforest.core.HistoryEvent, darkforest.wire.HistoryRow)], Boolean) =
    val perRow = 160
    val maxRows = math.max(1, (budgetBytes - 256) / perRow)
    if pairs.length <= maxRows then (pairs, false)
    else (pairs.take(maxRows), true)

  /**
   * M4-J1 rich-history eventSeq relay (server/m4-reads.md §3). PURE: splices the opaque
   * bridge `eventSeq` (the derived `node_events.seq` — NEVER a raw producer id) into ONE
   * history row's bounded public JSON data as a JSON STRING, under ALL of:
   *  - the row is an APPROVED diagnostic row: wire kind `"tool error"`, or wire kind
   *    `"outcome"` whose data state is the closed `"failed"` label (the failure-marker
   *    rows the explanation API keys on);
   *  - the data does NOT already carry an `eventSeq` key (an existing one is never
   *    overwritten — the store's own value wins);
   *  - `seq` is a positive decimal (a non-positive seq is never relayed).
   * Every other row renders UNCHANGED. The input `obj` is mutated in place (the caller
   * parsed it fresh for this row) and its render returned; no private field is ever
   * representable here — the row data is already the bounded public projection.
   */
  private[server] def richHistoryData(
      kind: String,
      seq: Long,
      obj: ujson.Obj,
  ): String =
    val approved =
      kind == "tool error" ||
        (kind == "outcome" && obj.value.get("state").exists {
          case ujson.Str(value) => value == "failed"
          case _                => false
        })
    if !approved || seq <= 0L || obj.value.get("eventSeq").isDefined then obj.render()
    else
      obj.value.update("eventSeq", ujson.Str(seq.toString))
      obj.render()

  def create(
      connId: String,
      actor: ActorId,
      deps: ServerDeps,
      readStore: ForestReadStore,
      runtime: M2Runtime,
      forestId: ForestId,
      sessionExpiry: Option[Instant],
      grantsAtWelcome: List[String],
      workspacesAtWelcome: List[String],
      emitRaw: (String, Option[SlotTag], Int) => IO[Boolean],
      dropQueued: SlotTag => IO[Unit],
      onProtocolViolation: IO[Unit],
      onTerminate: Int => IO[Unit],
      onScopeChange: Option[Boolean => IO[Unit]] = None,
      /** M4-J1 gate: `true` ONLY for a negotiated `m2:m3:m4:` hello (see the class
       *  parameter doc). Default `false` = the frozen M2 behavior for every existing
       *  construction site. */
      m4ReadsEnabled: Boolean = false,
  ): IO[M2Session] =
    for
      state <- Ref.of[IO, M2SessionState](M2SessionState(
        window = None, history = None, creditLedger = Nil, reservedBytes = 0L,
        snapshotFiber = None, historyFiber = None, stallFiber = None, pollerFiber = None,
        stallDeadline = None,
        grantsAtWelcome = grantsAtWelcome, workspacesAtWelcome = workspacesAtWelcome,
        scopeEpochChecked = None, scopeUncertain = false,
        shuttingDown = false,
      ))
      grantsCheckedAt <- Ref.of[IO, Long](System.nanoTime())
      readPermits <- cats.effect.std.Semaphore[IO](ReadPermits)
      authGate <- cats.effect.std.Semaphore[IO](1)
      tickGate <- cats.effect.std.Semaphore[IO](1L)
      stalledFired <- Ref.of[IO, Boolean](false)
    yield new M2Session(connId, actor, deps, readStore, runtime, forestId, sessionExpiry,
      emitRaw, dropQueued, onProtocolViolation, onTerminate, onScopeChange, m4ReadsEnabled,
      state, grantsCheckedAt, readPermits, authGate, tickGate, stalledFired)
