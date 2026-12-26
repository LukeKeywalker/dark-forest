package darkforest.server

import cats.effect.syntax.all.*
import cats.effect.kernel.Outcome
import cats.effect.{Deferred, IO, Ref, Resource}
import cats.syntax.all.*
import darkforest.core.{ActorId, ForestId, ForestReadStore, JournalEntry, JournalRangeProof, RoutingStamp, RoutingUpdate, RoutingWatch, WindowPage, WindowRequest}
import fs2.concurrent.SignallingRef

import java.util.concurrent.{LinkedBlockingQueue, ThreadPoolExecutor, TimeUnit}
import scala.concurrent.duration.*
import scala.util.control.NonFatal

/**
 * The sampled state of the forest for ONE progressive watcher: the committed HEAD
 * (the authoritative watermark axis) and the journal COVERAGE (a wake hint only,
 * never a watermark — tools/engine/m2-reads.md §1.6/§5).
 *
 * `proof` is the OPTIONAL shared, immutable, head-bounded journal-range proof for the suffix
 * `(max(0, head - M2Runtime.ProofSuffixHeads), head]` (A's `journalRange`), queried ONCE per
 * ADVANCING head and carried to EVERY socket (no per-socket journal query). `None` means UNKNOWN
 * (store default / gap / pruned / oversize) so every subscription refreshes as normal — a
 * missing proof NEVER skips. The proof is NOT part of any coalescing key (`WindowReadKey`
 * carries `signalHead: Long`, never the whole signal). The proof rides the signal ONLY on an
 * ADVANCING head: a coverage-only or stamp-only move (or a failed/uncertain sample) republishes
 * WITHOUT a proof, so a stale proof is never reused for an interval it does not cover.
 *
 * `stamp` is the OPTIONAL [[RoutingStamp]] `(viewEpoch, claimWrites)` sampled in the SAME step
 * as head/coverage (A/C/D FIXED safety API — `store.routingSample` returns them consistently). It
 * is the GLOBAL-INVALIDATION axis a skip must also satisfy ([[M2Invalidation.stampsAgree]]);
 * `None` (store default) disables the stamp axis (no skip).
 */
final case class M2ForestSignal(
    head: Long,
    coverage: Long,
    proof: Option[List[JournalEntry]] = None,
    stamp: Option[RoutingStamp] = None,
)

/**
 * ONE change-signal reader for the whole server (coordinator: "Use ONE change signal
 * reader via PG notifications + bounded polling, fresh head as authoritative, avoid DB
 * per socket on idle ticks, immediate claim wake").
 *
 * A's read contract: `awaitJournalChange` is a HINT — PostgreSQL `NOTIFY` wake-up plus
 * bounded polling — and the reader MUST re-read coverage/head in a fresh consistent
 * snapshot before trusting anything. HEAD is authoritative; journal seq is coverage
 * only. The watcher therefore samples BOTH head and coverage every wake and publishes
 * the pair: a head advance with unchanged coverage (or coverage pruned to empty) is
 * still published, so no session can miss a gap. Claims journal atomically with the
 * head increment (M1 `submit` path), so a claim wakes this reader immediately through
 * the store's notify/condition mechanism.
 *
 * The runtime also runs the CLOCK-DRIVEN projection tick (`projectionTickMs`): a
 * bounded timer that lets every session with a live baseline re-read + diff WITHOUT
 * any head/coverage change (timer-driven stale-badge patching — the store carries no
 * clock; m2-reads.md §5 known-limits (4)). Idle per-socket timer ticks still cost
 * ZERO database reads: only this ONE fiber touches the journal/head.
 *
 * All blocking store work (head, coverage, awaitJournalChange, every session read)
 * runs on the bounded blocking pool below — never on the compute pool.
 */
final class M2Runtime private (
    val store: ForestReadStore,
    val forestId: ForestId,
    val signalBus: SignallingRef[IO, M2ForestSignal],
    val tickBus: SignallingRef[IO, Long],
    val blocking: M2BlockingPool,
    watch: RoutingWatch,
    windowInFlight: Ref[IO, Map[M2Runtime.WindowReadKey, Deferred[IO, Either[Throwable, WindowPage]]]],
    windowFlightJoins: Ref[IO, Long],
):

  /** Latest known (head, coverage) — free to read; refreshed by the watcher only. */
  def currentSignal: IO[M2ForestSignal] = signalBus.get

  /**
   * Fresh (head, coverage) sampled ON DEMAND from the store — sessions use this to
   * VERIFY a regression-hypothesis published signal before resetting: the published
   * signal may simply LAG a refresh/snapshot that read a newer watermark (the store
   * advanced between the sampler's sample and the session's pass). Runs on the bounded
   * blocking pool, never the compute pool.
   */
  def sampleNow: IO[M2ForestSignal] = blocking.sample(store, forestId)

  /**
   * Scoped IN-FLIGHT-ONLY coalescing (singleflight) for IDENTICAL live-refresh WINDOW reads
   * ONLY (never commands, never revalidation, never history/resolve). Two CONCURRENT reads
   * with the SAME [[M2Runtime.WindowReadKey]] share ONE underlying store read: the FIRST
   * caller becomes the LEADER (it ALONE owns the DB permit + the per-connection read permit
   * and runs the read); later callers with the same key are WAITERS that receive the
   * leader's result (or failure) WITHOUT taking a permit of their own.
   *
   * SAFETY (coordinator scope — every clause enforced):
   *  - IN-FLIGHT ONLY / NO CACHE AFTER COMPLETION: the registry entry is removed the moment
   *    the leader finishes (success, failure OR cancellation, via `guaranteeCase`), so a
   *    COMPLETED read is NEVER cached — a later read with the same key is a fresh, fully
   *    independent store read.
   *  - FULL SCOPE KEY: the key carries the exact actor (its authorized workspace/grant
   *    context), the forest, the ENTIRE WindowRequest (incl. folds + workspace scope) and
   *    the requested signal/watermark head, so reads across different actors / forests /
   *    requests / signal epochs — or a SUPERSEDED scope — are NEVER shared.
   *  - INDEPENDENT PER-SLOT GATES: only the raw window READ is shared. Every waiter STILL
   *    runs its OWN generation / coverage / current / auth gates + its forced stale-badge
   *    freshness decision — per-slot decisions stay INDEPENDENT. The journal-gap `covers`
   *    proof is NO LONGER an unconditional separate read: a shared page may carry an atomic
   *    `coverageProof` valid for every sharer (same `coverageAfter` cursor = same page
   *    snapshot), so the coverage verdict is SHARED when the proof is exactly scoped; a
   *    separate `covers` read is paid ONLY when the proof is absent / malformed / mismatched.
   *  - NO HANGING FOLLOWERS: the leader ALWAYS completes the shared result — on success, on
   *    failure, AND on cancellation (a canceled leader completes it with a cancellation error
   *    so waiters fail fast; their caller then skips the tick and retries on the next wake).
   *  - SAFE SATURATION: the registry is BOUNDED ([[M2Runtime.MaxInFlightWindowFlights]]); at
   *    the cap a new identical read proceeds UNCOALESCED (its own permit + read) — never
   *    unbounded growth, never a dropped or hung read.
   *  - WAITER CANCELLATION: a waiter canceled while awaiting simply stops; the leader (and
   *    its registry cleanup) is unaffected.
   */
  def windowSingleFlight(key: M2Runtime.WindowReadKey, read: IO[WindowPage]): IO[WindowPage] =
    // ATOMICITY (review blocker): registration (the `modify`) AND finalizer arming
    // (guaranteeCase) BOTH happen inside this ONE uncancelable region — there is NO
    // cancellable gap between "key registered" and "finalizer armed" that could strand
    // every follower. ONLY the reader (leader) and the wait (follower) are `poll`ed;
    // followers stay independently cancelable. The leader's uncancelable finalizer ALWAYS
    // runs on Success / Error / Cancel: it removes the EXACT registry entry BEFORE
    // completing the shared Deferred (a completed flight is NEVER joined again) and so
    // releases waiters with the shared result (or a cancellation error — never a hang).
    IO.uncancelable { poll =>
      Deferred[IO, Either[Throwable, WindowPage]].flatMap { myDeferred =>
        windowInFlight.modify {
          m => m.get(key) match
            case Some(existing) => (m, M2Runtime.WindowFlightRole.Waiter(existing))
            case None if m.size >= M2Runtime.MaxInFlightWindowFlights =>
              (m, M2Runtime.WindowFlightRole.Saturated)
            case None => (m + (key -> myDeferred), M2Runtime.WindowFlightRole.Leader)
        }.flatMap {
          case M2Runtime.WindowFlightRole.Waiter(existing) =>
            // The join count is a deterministic test barrier; ONLY the wait is polled, so a
            // canceled follower never disturbs the leader and is released independently.
            windowFlightJoins.update(_ + 1L) *>
              poll(existing.get.flatMap {
                case Right(page) => IO.pure(page)
                case Left(err)   => IO.raiseError(err)
              })
          case M2Runtime.WindowFlightRole.Saturated =>
            // No registration => nothing to clean up; the read proceeds UNCOALESCED.
            poll(read)
          case M2Runtime.WindowFlightRole.Leader =>
            poll(read).guaranteeCase { outcome =>
              // cats-effect Outcome WRAPS its result in F[A]: Succeeded(fa: IO[WindowPage])
              // is built as IO.pure(result) (binding it performs NO effect), Errored(e), and
              // Canceled() is a CASE CLASS (matched WITH parens). Compute the shared result
              // as IO, then remove-then-complete inside ONE uncancelable region.
              val finished: IO[Either[Throwable, WindowPage]] = outcome match
                case Outcome.Succeeded(pageIO) => pageIO.map(p => Right(p))
                case Outcome.Errored(err)      => IO.pure(Left(err))
                case Outcome.Canceled()        =>
                  IO.pure(Left(new java.util.concurrent.CancellationException("window read leader canceled")))
              // Uncancelable: remove the EXACT entry FIRST, then complete the shared
              // Deferred — this always runs, so a canceled/failed leader can NEVER strand a
              // follower and a completed flight is never observable as an in-flight join.
              IO.uncancelable { _ =>
                finished.flatMap { result =>
                  windowInFlight.update(_ - key) *> myDeferred.complete(result).void
                }
              }
            }
        }
      }
    }

  /**
   * Observability / test-support accessor: the count of coalesced WAITER joins since this
   * runtime started. Deliberately NOT part of [[M2Metrics.snapshotJson]] (the metrics key
   * set is contractually fixed); a regression test uses it as a DETERMINISTIC BARRIER that a
   * waiter HAS coalesced before the leader's gated read is released.
   */
  private[server] def windowFlightJoinsForTests: IO[Long] = windowFlightJoins.get

  /** ONE sampler fiber: sample (head, coverage), publish on change, await the hint, loop. */
  private def watcherSampleFiber(pollMs: Long): IO[Unit] =
    val awaitTimeoutMs = math.max(250L, math.min(pollMs, 5000L))
    def loop(last: M2ForestSignal): IO[Unit] =
      // ONE ATOMIC routing update THROUGH the per-runtime RoutingWatch handle (A's `routingUpdate`)
      // REPLACES the former THREE separate store calls (sample + journalRange proof + bracket
      // sample) per ADVANCING head: head, coverage, stamp AND the bounded validated suffix proof
      // come from ONE consistent read on the handle's DEDICATED connection (PgStore: NO per-update
      // reopen — the quick3 churn fix), so the bracket race-guard is unnecessary on this path.
      // `None` (unsupported) => the LEGACY bracket path (legacySampleLoop) is retained. No extra
      // sample/await call, no new poll loop.
      blocking.routingUpdate(watch, last.head, M2Runtime.ProofSuffixHeads.toInt).attempt.flatMap {
        case Left(error) =>
          // Transient store failure: back off briefly and retry; never tear the server down.
          // IO.defer: the right side of `*>` is strict — an eager `*> loop(last)` would
          // recurse at IO-construction time (StackOverflow).
          M2Runtime.logWatcherError(error) *>
            IO.sleep(M2Runtime.ErrorBackoffMs.millis) *> IO.defer(loop(last))
        case Right(None) =>
          // Unsupported store (the core default): retain the former sample + proof + BRACKET
          // path unchanged (bracket behaviour preserved on outer `None` = unsupported).
          legacySampleLoop(last)
        case Right(Some(update)) =>
          atomicUpdateLoop(update, last)
      }
    // ATOMIC path (store supports `routingUpdate`): the update is ONE consistent snapshot — head,
    // coverage, stamp and proof agree BY CONSTRUCTION, so NO bracket re-sample is needed. Count the
    // proof query ONCE per advancing atomic attempt (no fake counts) and RE-CHECK the suffix proof;
    // an absent or invalid proof degrades to a safe no-proof refresh (never a stale skip).
    def atomicUpdateLoop(update: RoutingUpdate, last: M2ForestSignal): IO[Unit] =
      val head = update.head
      val coverage = update.coverage
      val stamp = update.stamp
      if head == last.head && coverage == last.coverage && stamp == last.stamp then
        // No change: await the hint and loop WITHOUT republishing (no spin, no re-query).
        awaitOnlyLoop(last, coverage)
      else if head > last.head then
        // ADVANCING head: the atomic read already carried the proof — count the proof query ONCE
        // (per advancing atomic attempt). ADMIT the skip proof ONLY under a VALID PRESENT
        // NON-NEGATIVE stamp (no stale-metadata overclaim); an admitted proof is still RE-CHECKED
        // (exact ordered suffix, forest, heads, validity). Absent/invalid => no proof.
        IO(M2RoutingMetrics.journalProofQuery()) *>
          publishAndLoop(
            M2ForestSignal(head, coverage,
              if M2Runtime.validRoutingStamp(stamp) then recheckedSuffixProof(update.proof, head)
              else None,
              stamp),
            coverage)
      else if head < last.head then
        // REGRESSED head (store anomaly): never carry a skip proof; no re-query.
        publishAndLoop(M2ForestSignal(head, coverage, None, stamp), coverage)
      else
        // Head unchanged, coverage and/or stamp moved: no new journal interval to prove —
        // republish WITHOUT the stale proof and WITHOUT a re-query.
        publishAndLoop(last.copy(coverage = coverage, proof = None, stamp = stamp), coverage)
    // RE-CHECK the suffix proof: it must be EXACTLY the contiguous ordered forest-scoped
    // commit_head sequence over `(max(0, head - ProofSuffixHeads), head]`
    // ([[JournalRangeProof.prove]] — forest, heads, validity, no gap/duplicate/extra). Absent
    // (`None`) or invalid => `None` => a safe no-proof refresh. NEVER cached/reused after a change.
    def recheckedSuffixProof(
        proof: Option[List[JournalEntry]],
        head: Long,
    ): Option[List[JournalEntry]] =
      proof.flatMap { entries =>
        JournalRangeProof.prove(
          entries,
          forestId,
          math.max(0L, head - M2Runtime.ProofSuffixHeads),
          head,
        )
      }
    // LEGACY path (store does NOT support `routingUpdate`): the former sample + proof + BRACKET
    // logic, retained UNCHANGED so outer `None` keeps the bracket race-guard behaviour.
    def legacySampleLoop(last: M2ForestSignal): IO[Unit] =
      blocking.sample(store, forestId).attempt.flatMap {
        case Left(error) =>
          // Transient store failure: back off briefly and retry; never tear the server down.
          // IO.defer: the right side of `*>` is strict — an eager `*> loop(last)` would
          // recurse at IO-construction time (StackOverflow).
          M2Runtime.logWatcherError(error) *>
            IO.sleep(M2Runtime.ErrorBackoffMs.millis) *> IO.defer(loop(last))
        case Right(sampled) =>
          val head = sampled.head
          val coverage = sampled.coverage
          val stamp = sampled.stamp
          // Change detection is on (head, coverage, stamp): a STAMP-ONLY move (head+coverage
          // unchanged) still republishes (no stale proof), and an identical triple never spins.
          if head == last.head && coverage == last.coverage && stamp == last.stamp then
            // No change: await the hint and loop WITHOUT republishing (no spin, no re-query).
            awaitOnlyLoop(last, coverage)
          else if head > last.head then
            // ADVANCING head: ONE shared bounded proof query (immutable suffix up to `head`).
            IO(M2RoutingMetrics.journalProofQuery()) *>
              blocking
                .journalRange(store, forestId, math.max(0L, head - M2Runtime.ProofSuffixHeads), head)
                .attempt
                .flatMap {
                  case Right(proof) =>
                    // BRACKET: ONE more shared routingSample around the proof query. An
                    // unjournaled journal UPDATE/DELETE between the first sample and the query
                    // could have CHANGED the proof contents, so the proof is kept ONLY when the
                    // bracketing sample reports the IDENTICAL head AND stamp (viewEpoch included).
                    // `proof` is ALREADY Option[List[JournalEntry]] (journalRange's own result)
                    // — never re-wrapped in Some.
                    blocking.sample(store, forestId).attempt.flatMap {
                      case Right(bracket) if bracket.head == head && bracket.stamp == stamp =>
                        // Bracket IDENTICAL on head+stamp: the proof contents are trustworthy;
                        // publish with the LATEST coverage (the interval is head-defined).
                        publishAndLoop(M2ForestSignal(head, bracket.coverage, proof, stamp),
                          bracket.coverage)
                      case Right(bracket) =>
                        // Head/stamp moved under the query: DROP the proof and publish the
                        // LATEST sample WITHOUT proof (safe: every socket refreshes; the next
                        // sweep re-proves — never a per-socket query storm).
                        publishAndLoop(
                          M2ForestSignal(bracket.head, bracket.coverage, None, bracket.stamp),
                          bracket.coverage)
                      case Left(error) =>
                        // Bracket sample failed: DROP the proof (conservative).
                        M2Runtime.logWatcherError(error) *>
                          publishAndLoop(M2ForestSignal(head, coverage, None, stamp), coverage)
                    }
                  case Left(error) =>
                    // Proof unavailable: publish WITHOUT proof (conservative — every socket
                    // refreshes; a missing proof NEVER skips).
                    M2Runtime.logWatcherError(error) *>
                      publishAndLoop(M2ForestSignal(head, coverage, None, stamp), coverage)
                }
          else if head < last.head then
            // REGRESSED head (a store anomaly — head is monotonic): publish WITHOUT a proof and
            // WITHOUT a proof query (a regressed head must NEVER carry a skip proof; the session's
            // regression guard owns fresh verification / reset). NO re-query beyond this publish.
            publishAndLoop(M2ForestSignal(head, coverage, None, stamp), coverage)
          else
            // Head unchanged but coverage and/or stamp moved: republish WITHOUT the stale proof
            // (a coverage-only / stamp-only move has NO new journal interval to prove) carrying
            // the fresh stamp. NO re-query, NO spin.
            publishAndLoop(last.copy(coverage = coverage, proof = None, stamp = stamp), coverage)
      }
    /** Publish `next` (wakeup), await the hint, loop with `next`. */
    def publishAndLoop(next: M2ForestSignal, coverage: Long): IO[Unit] =
      signalBus.set(next) *> IO(M2Metrics.journalWakeup()) *>
        blocking.awaitJournalChange(watch, coverage, awaitTimeoutMs).attempt.flatMap {
          case Right(_) => IO.defer(loop(next))
          case Left(error) =>
            M2Runtime.logWatcherError(error) *>
              IO.sleep(M2Runtime.ErrorBackoffMs.millis) *> IO.defer(loop(next))
        }
    /** Await the hint WITHOUT publishing (unchanged head+coverage), loop with `last`. */
    def awaitOnlyLoop(last: M2ForestSignal, coverage: Long): IO[Unit] =
      blocking.awaitJournalChange(watch, coverage, awaitTimeoutMs).attempt.flatMap {
        case Right(_) => IO.defer(loop(last))
        case Left(error) =>
          M2Runtime.logWatcherError(error) *>
            IO.sleep(M2Runtime.ErrorBackoffMs.millis) *> IO.defer(loop(last))
      }
    loop(M2ForestSignal(0L, 0L))

  /** Clock fiber: the projection tick (timer-driven staleness; bounded, server-wide). */
  private def watcherTickFiber(projectionTickMs: Long): IO[Unit] =
    def loop(counter: Long): IO[Unit] =
      IO.sleep(projectionTickMs.millis) *> tickBus.set(counter + 1L) *>
        IO(M2Metrics.projectionTick()) *> IO.defer(loop(counter + 1L))
    loop(0L)

object M2Runtime:

  private val ErrorBackoffMs: Long = 500L

  /**
   * The watcher's bounded journal-proof suffix window: on an ADVANCING head it queries
   * `(max(0, head - ProofSuffixHeads), head]` ONCE per sample and shares the immutable proof
   * with every socket. Bounded (≤64 rows) — never an unbounded cache. A subscription whose
   * independent eval cursor lags beyond this suffix simply receives `None` (UNKNOWN) and
   * refreshes as normal; pruning before the active sub conservatively suppresses skips.
   */
  private[server] val ProofSuffixHeads: Long = 64L

  /**
   * The FULL scope key of one in-flight window-read coalescing flight. Two reads share a
   * flight ONLY when EVERY field matches: the exact actor (its authorized workspace/grant
   * context), the forest, the ENTIRE WindowRequest (anchor/before/after/depth/layout/detail/
   * workspace scope/predicates/folds/maxRows — INCLUDING the M4-J1 additive `view` and the
   * trusted injected `nowSeconds`, so a different view state or a different sweep clock is a
   * DIFFERENT key and the exact view is preserved in the coalescing identity) and the
   * requested signal/watermark HEAD. A superseded or otherwise different scope is a
   * DIFFERENT key => never shared.
   */
  private[server] final case class WindowReadKey(
      actor: ActorId,
      forestId: ForestId,
      request: WindowRequest,
      signalHead: Long,
      // FULL authorization scope (review blocker): the session's authorized workspace set and
      // grant set AT THE TIME OF THE READ. Two reads by the SAME actor are NEVER shared once
      // their workspace/grant scope differs (e.g. one session was revalidated/revoked between
      // the two) — the canonical (distinct+sorted) forms make the key order-insensitive.
      workspaces: List[String],
      grants: List[String],
      // The dependency stamp of the CHECKED signal (A/C/D FIXED safety API). Reads sampled
      // under DIFFERENT stamps are NEVER shared: an unjournaled hide / claim / grant at the
      // SAME head changes the stamp, and a same-head read joining a stale leader's flight
      // would adopt a page from the wrong epoch. `None` (no stamp sampled) shares only with
      // `None` — never blindly across stamp presence.
      stamp: Option[RoutingStamp] = None,
      // The COMBINED live-read coverage cursor (A's `windowWithCoverage`, post-QUICK2 iter 2):
      // the exact per-cursor coverage proof is read for `(coverageAfter, page.head]` INSIDE the
      // page snapshot, so reads with DIFFERENT cursors are NEVER shared (their proofs differ).
      // `None` = no coverage cursor. NOTE: baseline + root probes NEVER share — they call
      // `readWindowThrottled` DIRECTLY and bypass this coalescing entirely; only the LIVE
      // refresh path supplies a cursor. Shared reads carry the SAME cursor (same key), so a
      // shared page's `coverageProof` is valid for every sharer (same snapshot).
      coverageAfter: Option[Long] = None,
  )

  /** Canonical (distinct + sorted) form of an authorization scope for the immutable key. */
  private[server] def canonicalScope(scope: List[String]): List[String] = scope.distinct.sorted

  /**
   * A VALID PRESENT NON-NEGATIVE routing stamp: `Some` with `viewEpoch >= 0` AND `claimWrites >= 0`.
   * `None` (unknown) or a negative counter is INVALID. The watcher ADMITS an atomic skip proof
   * ONLY under a valid stamp (no stale-metadata overclaim); the live-coverage trust gate reuses
   * this predicate. Mirrors the non-negative checks inside [[M2Invalidation.stampsAgree]].
   */
  private[server] def validRoutingStamp(stamp: Option[RoutingStamp]): Boolean = stamp match
    case Some(s) => s.viewEpoch >= 0L && s.claimWrites >= 0L
    case None    => false

  /** Registry bound: at the cap a new identical read proceeds UNCOALESCED (safe saturation). */
  private[server] val MaxInFlightWindowFlights: Int = 512

  /** Outcome of the atomic registry decision inside [[M2Runtime.windowSingleFlight]]. */
  private[server] sealed trait WindowFlightRole
  private[server] object WindowFlightRole:
    case object Leader extends WindowFlightRole
    case object Saturated extends WindowFlightRole
    final case class Waiter(deferred: Deferred[IO, Either[Throwable, WindowPage]])
        extends WindowFlightRole

  private def logWatcherError(error: Throwable): IO[Unit] =
    IO(Console.err.println(s"[darkforest m2] journal watcher failed: ${error.getClass.getSimpleName}"))

  /**
   * Scoped resource: creates the bounded blocking pool, opens the ONE resource-scoped
   * RoutingWatch handle, then starts the TWO watcher fibers. EACH fiber is installed via
   * its OWN `Resource.make(...start)(_.cancel)` IMMEDIATELY after its start, so a partial
   * startup can NEVER strand a launched fiber without a finalizer. Reverse-order release:
   * tick cancel -> sampler cancel (its cancel WAITS for any in-flight handle call's async
   * CALLBACK to fire — the blocking call itself is NOT interruptible and there is NO
   * absolute driver deadline; see [[M2BlockingPool]]) -> handle close -> pool shutdown. Acquired
   * BEFORE the listener binds (ServerApp.start) so no socket can observe a half-wired bus,
   * and released AFTER the hub has closed every socket.
   */
  def resource(
      store: ForestReadStore,
      forestId: ForestId,
      pollMs: Long,
      projectionTickMs: Long,
      poolThreads: Int,
  ): Resource[IO, M2Runtime] =
    for
      pool <- M2BlockingPool.resource(poolThreads)
      // EXACTLY ONE resource-scoped RoutingWatch handle per runtime: acquired AFTER the bounded
      // pool, BEFORE BOTH watcher fibers. PgStore lazily owns ONE serialized dedicated
      // fresh-autocommit LISTEN conn for the sampler ONLY (no per-wait / per-update reopen); the
      // default store forwards over the existing virtual methods (no-op close). The open AND the
      // close both run via IO.blocking (the GLOBAL blocking dispatcher) — NEVER on the bounded
      // M2BlockingPool — so the open is safe even when a store's open is NOT lightweight, and
      // closure is never lost on pool saturation/rejection.
      watch <- Resource.make(IO.blocking(store.openRoutingWatch(forestId)))(w => IO.blocking(w.close()))
      signalBus <- Resource.eval(SignallingRef.of[IO, M2ForestSignal](M2ForestSignal(0L, 0L)))
      tickBus <- Resource.eval(SignallingRef.of[IO, Long](0L))
      windowInFlight <- Resource.eval(Ref.of[IO,
        Map[M2Runtime.WindowReadKey, Deferred[IO, Either[Throwable, WindowPage]]]](Map.empty))
      windowFlightJoins <- Resource.eval(Ref.of[IO, Long](0L))
      runtime = new M2Runtime(store, forestId, signalBus, tickBus, pool, watch, windowInFlight,
        windowFlightJoins)
      // EACH fiber is installed via its OWN Resource.make IMMEDIATELY after its start — there
      // is NO window where a started fiber lacks a finalizer (the former grouped startFibers
      // could leak a launched sampler when the SECOND start failed before the single finalizer
      // was registered). Reverse-order release: tick cancel FIRST, then the sampler — its
      // cancel WAITS for any in-flight handle call's async CALLBACK to fire (the blocking call
      // is NOT interruptible and there is NO absolute driver deadline; the usual bound is the
      // store method's own internal wait, never a busy loop), so the handle close can NEVER
      // overlap a submitted await — then the handle close, then the pool shutdown. NO extra fibers.
      samplerFiber <- Resource.make(runtime.watcherSampleFiber(pollMs).start)(_.cancel)
      tickFiber <- Resource.make(runtime.watcherTickFiber(projectionTickMs).start)(_.cancel)
    yield runtime

/**
 * Mutable holder so [[ServerDeps]] keeps its M1 construction sites source-compatible (the
 * field has a default). `ServerApp.start` populates it before binding; `WsSession` reads it
 * at `hello` time to decide whether an `m2:`-prefix client can be served progressively.
 */
final class M2RuntimeHolder:
  @volatile private var current: Option[M2Runtime] = None
  def set(runtime: M2Runtime): Unit = current = Some(runtime)
  def get: Option[M2Runtime] = current

/**
 * Bounded blocking executor for ALL store work (JDBC in production, the stand-in in
 * tests): a fixed thread pool — never the compute pool, never unbounded. Work submitted
 * here is synchronous/blocking by contract (ForestReadStore is "synchronous/blocking:
 * the server calls it on its blocking executor" — core/Reads.scala).
 */
final class M2BlockingPool private (val executor: java.util.concurrent.ExecutorService):

  def shutdown(): Unit = executor.shutdownNow()

  def run[A](work: => A): IO[A] =
    IO.async[A] { callback =>
      try
        executor.execute(() =>
          try callback(Right(work))
          catch case NonFatal(error) => callback(Left(error))
        )
      catch case NonFatal(error) => callback(Left(error))
      // cats-effect 3.5 `IO.async` registration returns `IO[Option[IO[Unit]]]` (the
      // optional cancel/finalizer hook): the blocking task completes on its own —
      // no finalizer needed.
      IO.pure(None)
    }

  /**
   * The watcher's ONE-STEP sample (A/C/D FIXED safety API): head, coverage AND stamp come from a
   * SINGLE `store.routingSample` call, so they are consistent BY CONSTRUCTION (Pg overrides it
   * with ONE atomic SQL). The proof is NOT queried here — the watcher queries it ONCE per
   * ADVANCING head, so `sample` always carries `proof = None`.
   */
  def sample(store: ForestReadStore, forestId: ForestId): IO[M2ForestSignal] =
    run {
      val (head, coverage, stamp) = M2CoreBridge.routingSample(store, forestId)
      M2ForestSignal(head, coverage, None, stamp)
    }

  /**
   * The sampler's journal-change await THROUGH the per-runtime [[RoutingWatch]] handle. PgStore
   * backs it with the SAME serialized dedicated LISTEN connection (a NOTIFY wake plus bounded
   * poll), so a watcher wait REUSES the connection instead of REOPENING per wait; the default
   * store's handle forwards over `ForestReadStore.awaitJournalChange`. Routed through
   * [[M2CoreBridge.awaitJournalChange]] so the core dependency stays in the single seam.
   *
   * CANCELLATION SAFETY: `run` is an `IO.async` with NO cancellation hook — once submitted,
   * the blocking call CANNOT be interrupted. This effect is therefore wrapped in
   * `IO.uncancelable`: cancelling the sampler fiber DEFERS until this in-flight call's async
   * CALLBACK fires — the blocking call itself is NOT interruptible and there is NO absolute
   * driver deadline; the usual bound is the store method's own internal wait (e.g.
   * `timeoutMillis`), never a busy loop. So the handle finalizer can NEVER close over a
   * still-running submitted await. The mask covers ONLY this ONE submitted call: the
   * sampler's error backoff (`IO.sleep`) and loop recursion stay OUTSIDE it. NO broad
   * Task-level masking.
   */
  def awaitJournalChange(
      watch: RoutingWatch,
      atLeastSeq: Long,
      timeoutMillis: Long,
  ): IO[Boolean] =
    IO.uncancelable { _ =>
      run(M2CoreBridge.awaitJournalChange(watch, atLeastSeq, timeoutMillis))
    }

  /**
   * The watcher's ONE shared journal-range proof query per advancing head (bounded suffix,
   * [[M2Runtime.ProofSuffixHeads]]). Routed through [[M2CoreBridge.journalRange]] so the core
   * dependency stays in the single seam; `None` (store default / gap / pruned / oversize) is
   * UNKNOWN and the caller refreshes conservatively.
   */
  def journalRange(
      store: ForestReadStore,
      forestId: ForestId,
      afterHead: Long,
      throughHead: Long,
  ): IO[Option[List[JournalEntry]]] =
    run(M2CoreBridge.journalRange(store, forestId, afterHead, throughHead))

  /**
   * The sampler's ONE atomic routing update THROUGH the per-runtime [[RoutingWatch]] handle (A's
   * `routingUpdate`): head/coverage/stamp AND the bounded validated suffix proof (when the head
   * ADVANCES over `previousHead`) from ONE consistent read on the handle's DEDICATED connection
   * (PgStore: NO per-update reopen — the quick3 churn fix). Routed through
   * [[M2CoreBridge.routingUpdate]] so the core dependency stays in the single seam. `None`
   * (unsupported) => the watcher retains its legacy bracket path.
   *
   * CANCELLATION SAFETY: same as [[M2BlockingPool.awaitJournalChange]] — the submitted handle
   * call is wrapped in `IO.uncancelable`, so fiber cancellation DEFERS until this in-flight
   * call's async CALLBACK fires (the blocking call is NOT interruptible; NO absolute driver
   * deadline); the handle finalizer can NEVER close over a still-running submitted call.
   */
  def routingUpdate(
      watch: RoutingWatch,
      previousHead: Long,
      suffixHeads: Int,
  ): IO[Option[RoutingUpdate]] =
    IO.uncancelable { _ =>
      run(M2CoreBridge.routingUpdate(watch, previousHead, suffixHeads))
    }

object M2BlockingPool:

  /** Bounded queue: submission never grows unboundedly; a full pool surfaces as a
   *  rejected task (the caller sees the failure and backs off), never silent loss. */
  def resource(threads: Int): Resource[IO, M2BlockingPool] =
    Resource.make(
      IO {
        val bounded = math.max(1, threads)
        val pool = new ThreadPoolExecutor(
          bounded, bounded, 30L, TimeUnit.SECONDS,
          new LinkedBlockingQueue[Runnable](64),
          (runnable: Runnable) =>
            val thread = new Thread(runnable, "darkforest-m2-blocking")
            thread.setDaemon(true)
            thread,
        )
        new M2BlockingPool(pool)
      }
    )(pool => IO(pool.shutdown()))