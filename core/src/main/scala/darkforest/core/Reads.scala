package darkforest.core

/**
 * M2 progressive-forest read algebra (rewrite plan §3 `ForestRead[A]` and §4 "Window and
 * camera"): bounded stable-ID bidirectional windows, independent authorized resolve and bounded
 * paged history with a scoped stable cursor. Public contract: `tools/engine/m2-reads.md`.
 *
 * Additive to M1: the claim authority remains the M1 `conversations` row; these reads project
 * it live and never duplicate or advance it. Pure Scala-runtime constructs only (cross-built
 * JVM+JS, no wire dependency).
 */

/** Stable identifier of a forest tree node (root conversation node or run node). */
final case class NodeId(value: String)

enum NodeKind:
  /** Top-level conversation node; 1:1 with a `conversations` row (claim authority). */
  case Root
  /** Child node; belongs to its nearest Root ancestor's conversation. */
  case Run

enum WindowDirection:
  case Before, After

enum WindowLayout:
  case Indented, Compact

/** Semantic-zoom payload levels (plan §4.5). Advisory: thresholds are server/browser policy. */
enum WindowDetail:
  case Aggregate, Compact, Full

/** Meaningful predicates over the authorized forest (plan: `Failed && Unclaimed`). AND-combined. */
enum ReadPredicate:
  case Failed, Unclaimed, Growing, Settled, Archived

/**
 * A bounded window request. Rows live in DFS pre-order of the authorized, folded, filtered
 * forest; `before`/`after` are row budgets on either side of `anchor` (offset by `anchorOffset`).
 * Validated by [[ReadPolicy]]: budgets >= 0, `maxRows` in 1..500, depth range consistent.
 */
final case class WindowRequest(
    anchor: Option[NodeId],
    anchorOffset: Int = 0,
    direction: WindowDirection = WindowDirection.After,
    before: Int = 0,
    after: Int = 0,
    minDepth: Int = 0,
    maxDepth: Option[Int] = None,
    layout: WindowLayout = WindowLayout.Indented,
    detail: WindowDetail = WindowDetail.Full,
    workspaceScope: Option[WorkspaceId] = None,
    predicates: Set[ReadPredicate] = Set.empty,
    folds: Set[NodeId] = Set.empty,
    maxRows: Int = 100,
    /**
     * M4-G2 (additive trailing field; tools/engine/m4-history.md §6): the caller's filter
     * view state. Its PRESENCE (with a non-Aggregate detail) is the enrichment trigger: the
     * store fills each visible page row's trailing `info` with a bounded [[RunInfo]]. This
     * read path NEVER applies the filters themselves — forest-wide filter membership is a
     * separate downstream consumer of this same state.
     */
    view: Option[darkforest.screen.m4.M4Filters.State] = None,
    /**
     * M4-G2: the TRUSTED injected "now" (Unix seconds) for one projection sweep — a fixed
     * test clock when the caller is a test harness, otherwise the server's own reading. It is
     * NEVER client-supplied: the wire layer must not map a frame field onto it. `None` = the
     * reader takes a fresh system reading at the start of the sweep.
     */
    nowSeconds: Option[Double] = None,
)

/** One window row: the node plus the context/aggregate data the renderer needs. */
final case class WindowNode(
    id: NodeId,
    /** The owning conversation (Root: its own; Run: the nearest Root ancestor's). */
    conversationId: ConversationId,
    depth: Int,
    parentId: Option[NodeId],
    kind: NodeKind,
    status: ConversationStatus,
    archived: Boolean,
    birth: Long,
    severity: Long,
    /** Root: the live claim owner. Run: always `Unowned` (telemetry never claims). */
    owner: Ownership,
    /** Root: the live claim revision. Run: always 0. */
    claimRev: Long,
    /** Visible ancestors OUTSIDE the row set, nearest first (context for filtered hits). */
    ancestorIds: List[NodeId],
    /** True iff the node has a parent that lies outside the window (clipped edge endpoint). */
    edgeClipped: Boolean,
    /** Aggregate: visible descendants under the node (hidden-aware, grant-authorized; NOT
     *  per-view fold/predicate filtered — those are row-selection concerns). */
    descendantCount: Int,
    /** Aggregate: max source time over the node's VISIBLE subtree events (0 when none). */
    latestActivity: Long,
    /**
     * M4-G2 (additive trailing field): the bounded PUBLIC [[RunInfo]] summary row for this
     * row — filled by the store ONLY when the request carries a `view` and the detail is
     * non-Aggregate, in the SAME snapshot as the rest of the page (both `window` and
     * `windowWithCoverage`). `None` = enrichment did not run (aggregate detail, no view, or
     * a store/interpreter that has not opted in): consumers must treat it as absent, never
     * as a fabricated default.
     */
    info: Option[RunInfo] = None,
    /**
     * M6 REAL-2 (additive trailing field): the RESOLVED PUBLIC display title for this row —
     * the authoritative conversation heading per the original dashboard precedence
     * ([[darkforest.core.WindowTitle]]), filled by the store owner from AUTHORIZED ingest
     * records in the SAME window snapshot (the RunInfo enrichment precedent). It carries ONLY
     * the resolved public label — NEVER the raw assignment/summary field values, and never a
     * hidden/private/foreign ancestor's text. `None` = no title resolved (enrichment did not
     * run, no authorized title, or a store that has not opted in): consumers fall back to the
     * client `name(id)` UUID-suffix label, never a fabricated default. Aggregate rows carry
     * no title. The wire layer maps this through [[darkforest.server.M6RunTitle.label]] (the
     * defensive wire-boundary normalizer) — this field is the resolved source, not wire-safe.
     */
    displayTitle: Option[String] = None,
)

/**
 * A bounded window page. `head` is the committed watermark captured in the SAME snapshot as
 * `nodes` (REPEATABLE READ on PostgreSQL, one lock hold in memory) — never a sequence number.
 * `topRoot` is the newest VISIBLE root (grants + hidden resolved) even for deep windows, so a
 * camera can always navigate back to the top of the authorized forest.
 */
/**
 * Conservative transactional dependency stamp for server-side refresh routing (see
 * tools/engine/m2-reads.md A3). A COMPLETE journalRange proves which journal rows exist in a
 * suffix, but it CANNOT prove that view-affecting state OUTSIDE the journal is unchanged: an
 * unjournaled membership grant, conversation hide, node/topology edit, grave, or claim drift
 * coincident with an activity-head advance would leave a skip silently stale. This stamp closes
 * that hole at the storage boundary:
 *   - `viewEpoch` is bumped TRANSACTIONALLY (same tx, rolls back with it) by any view-affecting
 *     change the journal alone cannot prove (grants/workspaces/nodes/graves, conversation
 *     non-claim changes, node_flat structural changes, journal pruning).
 *   - `claimWrites` counts claim/release conversation row writes.
 * A skip requires viewEpoch UNCHANGED over the proven suffix AND claimWrites delta == the exact
 * journaled claim+release count over that suffix AND all retained filters/auth constraints.
 * Captured in the SAME consistent snapshot as the window page / head; NEVER serialized to the
 * wire (the wire frame is a separate explicitly-enumerated type). `None` = unknown => NEVER skip.
 */
final case class RoutingStamp(viewEpoch: Long, claimWrites: Long)

/**
 * ATOMIC single-snapshot routing-decision input — the successor to bracketing SEPARATE
 * `routingSample` + `journalRange` + `routingSample` calls (which pay three fresh physical
 * connections whose snapshots MAY DISAGREE under write churn — a plausible cause of the quick2
 * skip-rate collapse; hypothesis, NOT measured). Captures the CURRENT committed head, the journal
 * coverage (`MAX(seq)`), the transactional [[RoutingStamp]], AND the applicable journal suffix in
 * ONE consistent snapshot, so the head/stamp/coverage a caller compares against and the proof
 * rows it validates can NEVER disagree.
 *
 * CONTRACT (fail closed; never confer trust):
 *   - outer `None` = UNSUPPORTED or INVALID INPUT ONLY: out-of-range `suffixHeads`, negative
 *     `previousHead`, unknown forest, near-overflow head. The consumer MUST re-read.
 *   - a MISSING stamp still preserves the ATOMIC metadata: `Some(RoutingUpdate(head, coverage,
 *     None, None))` — `stamp = None` together with `proof = None` means NEVER skip.
 *   - `proof` is `Some(rows)` ONLY on an authoritative, COMPLETE [[JournalRangeProof]] over the
 *     exact suffix interval AND an advancing head; `None` = no proof exists (no advance / gap /
 *     pruned / malformed / duplicate / out-of-bounds) => safe re-read, NEVER a fuzzy/partial
 *     coverage claim. Internal dependency API for server-side refresh routing: NEVER serialized
 *     to the wire, never authorizes a read by itself.
 */
final case class RoutingUpdate(
    head: Long,
    coverage: Long,
    stamp: Option[RoutingStamp],
    proof: Option[List[JournalEntry]],
)

/**
 * PRIVATE routing-watch handle (m2-reads.md A3.14): a serialized, forest-bound, sampler-side
 * view of [[ForestReadStore.routingUpdate]] + [[ForestReadStore.awaitJournalChange]] that a
 * store MAY back with AT MOST ONE owned connection across calls (PgStore does: one autoCommit
 * READ COMMITTED LISTEN connection — lazy-opened on first use, lazily REOPENED only after a
 * failure, never held in a transaction across waits).
 *
 * CONTRACT:
 *  - Used ONLY by the server-side sampler fiber for its runtime lifetime — never shared across
 *    fibers/sessions/commands, never cached, never serialized to the wire.
 *  - `routingUpdate`/`awaitJournalChange` mirror the standalone store APIs EXACTLY (same
 *    fail-closed gates and semantics: `None` = unknown ⇒ never skip; `false` = timeout ⇒ the
 *    caller re-checks coverage in a fresh snapshot). The backing connection is an
 *    implementation detail: a FRESH SNAPSHOT PER STATEMENT is guaranteed (unchanged heads,
 *    stamp-only bumps and pruning are all seen fresh; no hold transaction across waits).
 *  - Failure semantics: a failure invalidates the handle (owned := null) and closes the owned
 *    connection EXACTLY ONCE (including partial acquisition); the ORIGINAL failure propagates —
 *    never a silent/invisible retry. The NEXT operation MAY reopen after server backoff. If a
 *    close FAILS, ownership is UNCERTAIN: the handle refuses to reopen and later operations
 *    REPORT the failure (no spin). An interrupted atomic read NEVER returns `None` (that would
 *    route consumers to the legacy bracket): it invalidates, restores the interrupt flag, and
 *    throws a nonfatal SQLException carrying the cause; an interrupted WAIT keeps `false` +
 *    flag. `close()` is terminal, synchronized and idempotent: afterwards operations fail
 *    closed (`None`/`false`) and NEVER reconnect.
 *  - The default implementation ([[ForestReadStore.openRoutingWatch]]) is a lightweight
 *    FORWARDING wrapper over this exact store+forest: standalone behavior is preserved
 *    (unsupported `None` stays `None`; test overrides stay in effect; `close` is a no-op).
 */
trait RoutingWatch extends AutoCloseable:
  def routingUpdate(previousHead: Long, suffixHeads: Int): Option[RoutingUpdate]
  def awaitJournalChange(atLeastSeq: Long, timeoutMillis: Long): Boolean
  def close(): Unit

/**
 * Typed, same-snapshot coverage verdict for the interval `(afterHead, throughHead]`, computed by
 * [[ForestReadStore.windowWithCoverage]] INSIDE the IDENTICAL repeatable-read transaction that
 * produced the window page (no separate connection, no cache). `covered = true` ONLY for an
 * exact, complete, committed range (or the trivially-empty equal case) — a gap, pruned/legacy
 * row, overreach beyond the committed head, negative `afterHead`, or a REGRESSED interval
 * (`afterHead > throughHead`) is an explicit `false` (never a fabricated empty/regressed proof).
 * INTERNAL ONLY: rides the core page as a trailing default field and is NEVER serialized to the
 * wire; `None` on a page = not computed (unknown) => the consumer may call `covers` separately.
 */
final case class WindowCoverage(
    forestId: ForestId,
    afterHead: Long,
    throughHead: Long,
    covered: Boolean,
)

final case class WindowPage(
    forestId: ForestId,
    planHash: String,
    nodes: List[WindowNode],
    anchorHit: Boolean,
    /** Deterministic nearest visible neighbor (preceding row preferred) when the anchor is gone. */
    anchorNeighbor: Option[NodeId],
    hasMoreBefore: Boolean,
    hasMoreAfter: Boolean,
    head: Long,
    topRoot: Option[NodeId],
    /**
     * Conservative routing stamp read in the SAME snapshot as `head`/`nodes`; `None` = unknown
     * (never skip). NEVER sent on the wire -- the wire layer encodes its own explicitly-enumerated
     * frame fields, so this trailing field is structurally excluded from serialization.
     */
    routingStamp: Option[RoutingStamp] = None,
    /**
     * INTERNAL ONLY: the typed same-snapshot coverage verdict over `(afterHead, head]` computed
     * by [[ForestReadStore.windowWithCoverage]] in the SAME transaction as the page; `None` =
     * not computed (unknown) => the consumer may call `covers` separately. NEVER sent on the wire
     * (same structural exclusion rationale as `routingStamp`).
     */
    coverageProof: Option[WindowCoverage] = None,
)

/**
 * Independent authorized resolve (plan §3): ANY node resolves to its nearest owning conversation
 * and the pinned claim revision, or `Unavailable` without identifying the owner.
 */
enum ResolveResult:
  case Unavailable
  case Resolved(
      conversationId: ConversationId,
      claimRev: Long,
      owner: Ownership,
      status: ConversationStatus,
  )

/** Opaque, scope-bound history cursor; revalidated on use (never a server-side DB cursor). */
final case class HistoryCursor(value: String)

/** One bounded page of a node's readable history, ordered by seq ASC. */
final case class HistoryPage(
    events: List[HistoryEvent],
    nextCursor: Option[HistoryCursor],
    hasMore: Boolean,
    /** Same-snapshot committed watermark. */
    head: Long,
)

// ---- error vocabulary (server maps these to protocol resets, never partial data) ----

/** Invalid request budget/limit/depth (fail fast; never silently narrow a result). */
class ReadRequestError(message: String) extends RuntimeException(message)

/** A history cursor used outside its authorized scope (different node/forest/limit). */
class CursorScopeMismatch(cursor: HistoryCursor)
    extends RuntimeException(s"history cursor scope mismatch: ${cursor.value}")

/** A keyed patch base whose plan is no longer valid (scope changed). */
class StalePlanError(planHash: String)
    extends RuntimeException(s"stale projection plan: $planHash")

/** Positional memory of a removed node, for deterministic nearest-neighbor fallback. */
final case class NodeGrave(
    id: NodeId,
    forestId: ForestId,
    workspaceId: WorkspaceId,
    parentId: Option[NodeId],
    kind: NodeKind,
    birth: Long,
    severity: Long,
)

/**
 * The M2 read algebra, additive to M1 [[ForestStore]]. Synchronous/blocking: the server calls it
 * on its blocking executor. Implemented by `darkforest.memory.MemoryStore` (deterministic
 * reference) and `darkforest.postgres.PgStore` (production JDBC), sharing [[ReadPolicy]] and the
 * [[WindowEngine]] so ordering, predicates, folds and cursors are computed exactly once.
 */
trait ForestReadStore extends ForestStore:

  /** Bounded, authorized, stable-ID window; `head` captured in the same snapshot. */
  def window(actor: ActorId, forestId: ForestId, request: WindowRequest): WindowPage

  /**
   * Bounded, authorized window PLUS the typed coverage verdict over `(afterHead, page.head]`
   * computed IN THE SAME transaction and snapshot as the page (PG: the exact forward `count(*)`
   * over `journal.commit_head`, bounded to the committed head of that SAME snapshot — no separate
   * connection, no cache, ONE shared implementation with `window`/`covers`). The page itself is
   * EXACTLY `window`'s page (same validation, authorization, keyset, budgets). Default delegates
   * to `window` (coverageProof stays `None` = unknown). Consumer contract (C): the singleflight
   * key includes `lastThrough` (passed as `afterHead`); the caller CANNOT know `page.head`
   * before the read, so equal/regressed classification happens AFTER the read and BEFORE the
   * verdict is used — the typed verdict already reports it (equal => trivially covered;
   * regressed => explicit `false`); an unknown/`None` verdict falls back to a separate `covers`
   * call.
   */
  def windowWithCoverage(actor: ActorId, forestId: ForestId, request: WindowRequest, afterHead: Long): WindowPage =
    window(actor, forestId, request)

  /** Nearest owning conversation + pinned claim revision, or `Unavailable` (no leak). */
  def resolve(actor: ActorId, forestId: ForestId, nodeId: NodeId): ResolveResult

  /** Bounded paged history with a scoped stable cursor; denial yields an empty page. */
  def readHistory(
      actor: ActorId,
      forestId: ForestId,
      nodeId: NodeId,
      cursor: Option[HistoryCursor],
      limit: Int,
  ): HistoryPage

  /**
   * M4-G2 (tools/engine/m4-history.md §6): the RICH public history for one node — the same
   * parameters, types and cursor discipline as [[readHistory]], but rows for MATERIALIZED
   * INGEST nodes carry the bounded safe projected detail of `darkforest.core.ingest.
   * RichHistory` (joined closed-vocabulary keys, derived opaque bridge `seq`, source times
   * in millis, newest first by source clock with a deterministic tie-break). A node WITHOUT
   * materialized ingest state (M1/M2 seeds, plain `addNode` fixtures) falls back to EXACTLY
   * [[readHistory]]'s page — the original method is never altered, so M2 semantics are
   * preserved byte-for-byte. Authorization is identical to [[readHistory]] (same snapshot,
   * full ancestor chain, hidden/archived denial). The DEFAULT delegates to [[readHistory]]
   * so existing test mocks/overrides keep working untouched.
   */
  def readRichHistory(
      actor: ActorId,
      forestId: ForestId,
      nodeId: NodeId,
      cursor: Option[HistoryCursor],
      limit: Int,
  ): HistoryPage =
    readHistory(actor, forestId, nodeId, cursor, limit)

  /** Highest committed journal seq for the forest (coverage probe; NOT a watermark). */
  def journalCoverage(forestId: ForestId): Long

  /** Journal rows with seq > `afterSeq`, in seq order, bounded (limit validated 1..5000). */
  def journalSince(forestId: ForestId, afterSeq: Long, limit: Int): List[JournalEntry]

  /**
   * Blocks until journal coverage exceeds `atLeastSeq` or `timeoutMillis` elapse. The wake is a
   * HINT only: readers must re-read coverage/head in a fresh consistent snapshot before trusting
   * anything (plan §4: NOTIFY as wake-up plus periodic polling; never sequence-as-watermark).
   */
  def awaitJournalChange(forestId: ForestId, atLeastSeq: Long, timeoutMillis: Long): Boolean

  /**
   * Journal coverage verification (m2-reads.md §1.6): true iff EVERY committed head value in
   * `(afterHead, throughHead]` has a journal row carrying it as `commit_head` — no pruned row,
   * no missing commit, no gap. `throughHead` beyond the committed head is never covered. The
   * range is empty when `throughHead <= afterHead` (trivially covered). HEAD remains the
   * watermark; `commit_head` is the per-forest journal position of each commit, filled under
   * the head lock at commit time (never a sequence number).
   */
  def covers(forestId: ForestId, afterHead: Long, throughHead: Long): Boolean

  /**
   * CHEAP, BOUNDED, HEAD-INDEXED atomic proof that the journal is EXACTLY contiguous over
   * `(afterHead, throughHead]` at a single consistent snapshot: exactly ONE row per committed
   * head value in the range, ordered by `commit_head` (never a sequence number), validated by
   * [[JournalRangeProof.prove]], and REQUIREING `throughHead <= committed forest head` in the
   * SAME snapshot (a stray row ahead of the committed head can never cover). `Some(rows)` =
   * positive proof; the range is EMPTY only when `throughHead == afterHead` (yields `Some(Nil)`).
   * `None` = UNKNOWN — inverted (`throughHead < afterHead`), negative `afterHead`, oversize
   * (> [[JournalRangeProof.MaxRange]]), beyond the committed head, gap, pruned/legacy row,
   * foreign/invalid data, anything unprovable — callers MUST treat `None` as "no proof exists"
   * and fall back to a safe re-read (never a fuzzy/partial coverage claim). Internal dependency
   * API for server-side refresh routing: the consumer
   * routes on the RAW validated rows; NEVER serialized to the wire, never authorizes a read by
   * itself. Default `None` (unknown): implementations that cannot prove may leave it.
   */
  def journalRange(forestId: ForestId, afterHead: Long, throughHead: Long): Option[List[JournalEntry]] = None

  /**
   * Conservative refresh-routing sample for server-side skip decisions (see A3): the forest head,
   * the journal coverage (`MAX(seq)` or 0), and the transactional [[RoutingStamp]] -- captured as
   * ONE consistent snapshot on ONE connection by stores that can provide it.
   *
   * The default returns a `None` stamp = UNKNOWN => a consumer must NEVER skip on an unknown stamp
   * (fail-safe refresh). Stores override only when the stamp is authoritatively transactional
   * (PostgreSQL via the V6 routing-stamp triggers); the in-memory interpreter keeps the default
   * because it has no separate transactional stamp authority and over-claiming would be unsafe.
   */
  def routingSample(forestId: ForestId): (Long, Long, Option[RoutingStamp]) =
    (head(forestId), journalCoverage(forestId), None)

  /**
   * ATOMIC refresh-routing UPDATE — the successor to bracketing SEPARATE [[routingSample]] +
   * [[journalRange]] + [[routingSample]] calls (which pay three fresh physical connections whose
   * snapshots MAY DISAGREE under write churn — a plausible cause of the quick2 skip-rate collapse;
   * hypothesis, NOT measured). Captures the current committed head, the journal coverage, the
   * transactional [[RoutingStamp]], AND the applicable journal suffix `(max(0, head - suffixHeads),
   * head]` in ONE consistent snapshot on ONE connection via ONE read-only statement — so the
   * head/stamp/coverage a caller compares against and the proof rows it validates can NEVER
   * disagree (no second snapshot, no bracket).
   *
   * `suffixHeads` bounds the suffix width and MUST be within `1..[[JournalRangeProof.MaxRange]]`.
   * The suffix rows are gated IN SQL on an advancing head (`head > previousHead`): a non-advancing
   * head returns NO suffix rows at all, while the metadata (head/coverage/stamp) is unchanged and
   * the LEFT JOIN shape is preserved. `proof` is `Some(rows)` ONLY on an authoritative, COMPLETE
   * [[JournalRangeProof.prove]] over exactly `(max(0, head - suffixHeads), head]` (committed rows
   * only, ordered by `commit_head`, forest-scoped, no gap/prune/legacy/duplicate/foreign row).
   *
   * CONTRACT (fail closed; never confer trust):
   *   - outer `None` = UNSUPPORTED or INVALID INPUT ONLY: out-of-range `suffixHeads`, negative
   *     `previousHead`, unknown forest, near-overflow head.
   *   - a MISSING stamp preserves the ATOMIC metadata: `Some(RoutingUpdate(head, coverage, None,
   *     None))` — stamp/proof `None` together mean NEVER skip.
   *   - `proof = None` (no advance / unprovable suffix) => safe re-read; NEVER a fuzzy/partial
   *     coverage claim. Default `None` (unsupported): stores that cannot provide an atomic update
   *     may leave it (callers retain their bracket fallback).
   */
  def routingUpdate(forestId: ForestId, previousHead: Long, suffixHeads: Int)
      : Option[RoutingUpdate] = None

  /**
   * Opens a PRIVATE routing-watch handle for THIS store+forest (m2-reads.md A3.14): the default
   * is a FRESH lightweight FORWARDING wrapper over this exact store's virtual routingUpdate /
   * awaitJournalChange — unsupported `None` stays `None`, test overrides stay in effect, and
   * `close` is a no-op. PgStore overrides with a single-owned-connection handle. Used ONLY by
   * the server-side sampler fiber for its runtime lifetime; never serialized, never shared,
   * never cached.
   */
  def openRoutingWatch(forestId: ForestId): RoutingWatch =
    new RoutingWatch:
      def routingUpdate(previousHead: Long, suffixHeads: Int): Option[RoutingUpdate] =
        ForestReadStore.this.routingUpdate(forestId, previousHead, suffixHeads)
      def awaitJournalChange(atLeastSeq: Long, timeoutMillis: Long): Boolean =
        ForestReadStore.this.awaitJournalChange(forestId, atLeastSeq, timeoutMillis)
      def close(): Unit = () // no-op: the forwarding wrapper owns no connection

  // ---- topology hooks (synthetic-fixture support; M3 ingest replaces the write path) ----

  /** Insert one node plus its readable events; journals `node-upsert` and advances head. */
  def addNode(node: TreeNode, events: List[HistoryEvent] = Nil): Unit

  /** Remove a node and its subtree (recording graves); returns the removed node count. */
  def removeNode(nodeId: NodeId): Int

  /** Branch-severity reorder of one Run node; journals `severity` and advances head. */
  def updateSeverity(nodeId: NodeId, severity: Long): Unit