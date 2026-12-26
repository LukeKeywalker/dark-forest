package darkforest.core

/**
 * The ConversationCreation algebra (rewrite plan §3: "ConversationCreation — `Plant(workspace,
 * profile)`, `CreationStatus(commandId)`: Atomically reserve a stable ID and job. Confirm or
 * reconcile the remote effect separately.").
 *
 * Pure domain vocabulary shared by BOTH production interpreters (`darkforest.memory.MemoryStore`
 * and `darkforest.postgres.PgStore`), which implement [[CreationStore]] with the same atomic
 * guarantees. Normative spec + boundary review card + the later-ingest-writer contract:
 * `tools/engine/m3-creation.md`.
 *
 * JVM+JS-safe: only Scala-runtime constructs (no `java.*`, no third-party deps), like the rest
 * of `core`. NOT part of the Stainless-verified surface (same standing as `Policy.scala`).
 *
 * Key invariants (enforced by the interpreters, asserted here in the vocabulary):
 *   - One stable server-supplied CANONICAL LOWERCASE UUID per logical creation; the canonical
 *     conversation id is exactly `canvas:<uuid>` and is NEVER re-minted (reconciliation is by
 *     UUID lookup only; recovery of abandoned dispatches is [[CreationStore.abandoned]] +
 *     [[CreationStore.settle]] — a duplicate lookup is safe because settle is CAS-guarded).
 *   - `Pending` is unclaimable by anyone (including the author) and author-only via status;
 *     the public projection changes only at confirmation.
 *   - Confirmation happens exactly once; `Failed`/`Uncertain` are terminal and never
 *     claimable; no conversation row exists for them.
 *   - A CONFIRMED creation is born EXCLUSIVELY claimed by its persisted ORIGINAL requester at
 *     revision 1 ([[CreationAutoClaim]], decision 2 [M5-DEMO-CREATOR-20261224-0859], retained
 *     by [M5-CANVAS-OWNER-20261224-0901]): atomically with the conversation row in the same
 *     transaction/lock hold — no intermediate unclaimed row, no synthetic claim submission,
 *     no worker-as-owner, no retroactive/imported claims, and NO replay re-claim after an
 *     explicit owner release (rev 2) or a teammate's later claim (rev 3).
 *   - An UNAUTHORIZED plant is itself reserved: a private refusal receipt (+ audit) records
 *     the refusal, so the same input after a grant never silently becomes a plant, and the
 *     command ID is not reusable with different input (including across the Claim family).
 *   - Command IDs are globally unique per `(forest, actor)` across BOTH command families
 *     (claims, creations and refusal receipts share the receipt key space; violations are
 *     [[CommandIdReuse]]).
 */

/**
 * A plant request. `uuid` and `nowMillis` are SUPPLIED BY THE CALLER (the server mints the
 * reservation UUID — a canonical lowercase UUID string — and reads its clock); the store never
 * invents them, which keeps the interpreters deterministic under test.
 */
final case class Plant(
    forestId: ForestId,
    actor: ActorId,
    commandId: CommandId,
    workspaceId: WorkspaceId,
    profile: String,
)

object Plant:
  /**
   * Collision-free fingerprint of the plant input. Length-prefixed segments make the encoding
   * injective for arbitrary workspace/profile strings (a plain `|` separator is NOT safe:
   * workspace "w|a" + profile "b" would collide with workspace "w" + profile "a|b").
   * Interpreters additionally compare the STORED exact fields on replay; the fingerprint is
   * the durable recorded form.
   */
  def inputFingerprint(p: Plant): String =
    s"plant|${p.workspaceId.value.length}:${p.workspaceId.value}|${p.profile.length}:${p.profile}"

  /** Exact-input equality for idempotency (stored fields vs request). */
  def matches(p: Plant, workspaceId: WorkspaceId, profile: String): Boolean =
    p.workspaceId == workspaceId && p.profile == profile

/** Lifecycle phase of one reserved creation. Wire keys: pending/confirmed/failed/uncertain. */
enum CreationPhase:
  case Pending
  case Confirmed
  case Failed
  case Uncertain

object CreationPhase:
  /** Stable wire/audit key for the phase itself. */
  def wireKey(phase: CreationPhase): String = phase match
    case Pending   => "pending"
    case Confirmed => "confirmed"
    case Failed    => "failed"
    case Uncertain => "uncertain"

  def fromWireKey(key: String): CreationPhase = key match
    case "pending"   => Pending
    case "confirmed" => Confirmed
    case "failed"    => Failed
    case "uncertain" => Uncertain
    case other       => throw IllegalArgumentException(s"unknown creation phase: $other")

  /** Terminal phases are never claimable and never produce a conversation row (except confirmed). */
  def isTerminal(phase: CreationPhase): Boolean = phase != Pending

/** Stable audit outcome kinds for the creation family (failed/uncertain use the phase keys). */
object CreationAudit:
  val Planted: String  = "planted"
  val Refused: String  = "refused"
  val Confirmed: String = "confirmed"

/** What the requester sees for their own command (never public; re-authorised per lookup). */
final case class CreationView(
    forestId: ForestId,
    commandId: CommandId,
    uuid: String,
    conversationId: ConversationId, // canonical `canvas:<uuid>` — stable, never re-minted
    workspaceId: WorkspaceId,
    profile: String,
    plantedAt: Long,
    phase: CreationPhase,
    settledAt: Option[Long],
    reason: Option[String],
)

/** Result of [[CreationStore.plant]]. `view = None` means Unavailable — either an authorization
 *  refusal (a PRIVATE refusal receipt + audit was reserved; no uuid, no job, no disclosure) or a
 *  replay/refusal after access loss. Nothing in a `None` outcome leaks a phase, uuid or revision. */
final case class PlantOutcome(view: Option[CreationView], replayed: Boolean)

object PlantOutcome:
  val Unavailable: PlantOutcome = PlantOutcome(None, replayed = false)
  def unavailableReplayed: PlantOutcome = PlantOutcome(None, replayed = true)

/** One dequeued unit of worker dispatch (network happens OUTSIDE the store transaction). */
final case class OutboxJob(
    forestId: ForestId,
    uuid: String,
    conversationId: ConversationId,
    workspaceId: WorkspaceId,
    profile: String,
    plantedAt: Long,
    /** The attempt number of the CURRENT dispatch — the CAS token for [[CreationStore.settle]].
     *  For [[CreationStore.abandoned]] this is the ALREADY-ASSIGNED attempt (read-only). */
    attempt: Long,
)

/** The remote-effect outcome a worker reports after calling the Canvas adapter. */
enum SettleOutcome:
  case Confirmed
  case Failed(reason: String)
  case Uncertain(reason: String)

/** Result of [[CreationStore.settle]]: committed exactly once, stale (CAS guard), or unknown. */
enum SettleReply:
  case Settled(phase: CreationPhase)
  case Stale
  case Unknown

/**
 * Shared creation configuration: INDEPENDENT registered facts and PER-ACTOR profile grants.
 * All injected (deterministic synthetic defaults here; real identity-provider integration is
 * a later decision), and each can restrict the others: e.g. an injected config may restrict
 * `ben` to `scout` in `oak` even though `gardener` is registered and granted elsewhere.
 *
 * An actor may plant in a workspace iff: the workspace is a REGISTERED workspace
 * (`registeredWorkspaces`) AND the profile is a REGISTERED profile (`registeredProfiles`)
 * AND the actor holds the workspace membership with Read+Plant grants AND the
 * (actor, workspace) profile grant set contains the profile. Synthetic baseline: oak
 * registered; scout+gardener registered; ana & ben have oak scout+gardener; rae and maple
 * have NO choices.
 */
final case class CreationConfig(
    registeredWorkspaces: Set[WorkspaceId],
    registeredProfiles: Set[String],
    profileGrants: Map[ActorId, Map[WorkspaceId, Set[String]]],
)

object CreationConfig:
  /** Registered profiles of the synthetic world (independent of the per-actor grants). */
  val RegisteredProfiles: Set[String] = Set("scout", "gardener")

  /** Deterministic synthetic defaults (spec m3-creation.md): oak registered; ana/ben scout+gardener. */
  val Synthetic: CreationConfig = CreationConfig(
    registeredWorkspaces = Set(SyntheticSeed.oak),
    registeredProfiles = RegisteredProfiles,
    profileGrants = Map(
      SyntheticSeed.ana -> Map(SyntheticSeed.oak -> Set("scout", "gardener")),
      SyntheticSeed.ben -> Map(SyntheticSeed.oak -> Set("scout", "gardener")),
    ),
  )

object Creation:
  /** Upper bound on one [[CreationStore.takeWork]] / [[CreationStore.abandoned]] batch. */
  val MaxTakeBatch: Int = 128

  /** Canonical prefix of a creation's conversation id: `canvas:<uuid>` (7 chars). */
  val CanonicalPrefix: String = "canvas:"

  /** Length of the canonical prefix — the uuid starts at SQL `substring(id, 8)`. */
  val CanonicalPrefixLength: Int = CanonicalPrefix.length

  /** A canonical java.util.UUID string is exactly 36 chars (8-4-4-4-12 lowercase hex). */
  val CanonicalUuidLength: Int = 36

  /** The canonical, stable conversation id of a reserved creation. Never re-minted. */
  def canonicalId(uuid: String): ConversationId = ConversationId(s"$CanonicalPrefix$uuid")

  /**
   * Validate the server-supplied reservation uuid at the production store entry: it MUST be a
   * canonical lowercase UUID string — exactly 36 chars, groups 8-4-4-4-12 of lowercase hex
   * (`[0-9a-f]`), hyphen-separated (the `java.util.UUID.toString()` shape). Uppercase, other
   * lengths, other delimiters and non-hex characters are refused: `/` would corrupt
   * `node_flat.path_ids` (and the V5 node-id CHECK), `:` would make the canonical id
   * ambiguous, and only one exact shape keeps ids lossless across store/wire boundaries.
   * Violations throw [[CreationUuidInvalid]].
   *
   * The shape check REUSES the canonical ingest validator (`darkforest.core.ingest.Validate.
   * isCanonicalUuid`) so creation and ingest agree on ONE exact definition — note for the
   * mutation script: it copies the `ingest/` subdir later, and this file depends on it.
   */
  def validateUuid(uuid: String): Unit =
    if !ingest.Validate.isCanonicalUuid(uuid) then throw new CreationUuidInvalid(uuid)

  /** Validate a [[CreationStore.takeWork]] / [[CreationStore.abandoned]] limit; out-of-range is a caller error. */
  def validateTakeLimit(limit: Int): Int =
    if limit < 1 || limit > MaxTakeBatch then
      throw new ReadRequestError(s"take limit out of 1..$MaxTakeBatch: $limit")
    limit

  /**
   * Shared plant authorization policy (BOTH interpreters): the workspace must be a REGISTERED
   * plant workspace, the profile a REGISTERED profile, the actor must hold the workspace
   * membership ("registration") with BOTH `Read` and `Plant` grants, AND the per-
   * (actor, workspace) profile grant set must contain the profile. Registration and per-actor
   * grants stay INDEPENDENT (either can restrict the other).
   */
  def plantAllowed(
      config: CreationConfig,
      membership: Option[Membership],
      actor: ActorId,
      workspaceId: WorkspaceId,
      profile: String,
  ): Boolean =
    membership.exists { m =>
      m.grants.contains(StoreGrant.Read) && m.grants.contains(StoreGrant.Plant)
    } && config.registeredWorkspaces.contains(workspaceId) &&
      config.registeredProfiles.contains(profile) &&
      config.profileGrants.get(actor).flatMap(_.get(workspaceId))
        .exists(_.contains(profile))

  /** Shared status/replay authorization: current `Read` access in the creation's workspace. */
  def statusAllowed(membership: Option[Membership]): Boolean =
    membership.exists(_.grants.contains(StoreGrant.Read))

  /**
   * The authorized plant choices of one actor in one forest: every (workspace, profile) pair
   * the actor may plant right now. DETERMINISTIC order: workspace id, then profile. Derived
   * from the actor's memberships (Read+Plant) intersected with the injected config — never
   * from stored state, so it is safe to call before any plant.
   */
  def plantChoices(
      config: CreationConfig,
      memberships: List[Membership],
  ): List[(WorkspaceId, String)] =
    memberships
      .filter(m =>
        m.grants.contains(StoreGrant.Read) && m.grants.contains(StoreGrant.Plant) &&
        config.registeredWorkspaces.contains(m.workspaceId))
      .flatMap { m =>
        config.profileGrants.get(m.actor).flatMap(_.get(m.workspaceId))
          .toList.flatMap(_.toList)
          .filter(config.registeredProfiles.contains)
          .map(p => (m.workspaceId, p))
      }
      .distinct
      .sortBy { case (ws, profile) => (ws.value, profile) }

/**
 * Decision-2 exclusive auto-claim of the FIRST VISIBLE CONFIRMED creation
 * ([M5-DEMO-CREATOR-20261224-0859] decision 2, retained by [M5-CANVAS-OWNER-20261224-0901]).
 *
 * The shared PURE facts BOTH interpreters fold into the ONE confirmation transaction, so the
 * durable record is IDENTICAL on every store and every path — fresh settle, worker retries,
 * delayed confirmation, lookup-only recovery ([[CreationStore.abandoned]] +
 * [[CreationStore.settle]]) and staged early observer data ([M3-INGEST-HOOK]):
 *   - the conversation row `canvas:<uuid>` is born OWNED by the persisted ORIGINAL requester
 *     (the creation record's actor — never the worker, never a client-supplied label) at
 *     claim_rev 1; there is NEVER an intermediate unclaimed row and NO synthetic claim
 *     submission (no receipt, no `claimed` audit row, no claim journal row);
 *   - the ONE `confirmed` audit row reflects the 0 -> 1 change; every other audit row is
 *     unchanged (`planted`/`refused`/`failed`/`uncertain` stay 0 -> 0);
 *   - the single `create` journal row carries rev_before 0, rev_after 1 and owner_after the
 *     creator, committed with the SAME single head bump + wake-up as any other create;
 *   - scope limits (unchanged): only NEW confirmed creations; no retroactive or imported
 *     changes; pending/failed/uncertain are never claimed; explicit owner release only —
 *     after a release (rev 2) or a teammate's later claim (rev 3) no replay ever re-claims
 *     (settle's attempt CAS answers [[SettleReply.Stale]]); no takeover; no unconfirmed
 *     claims. Permissions beyond the normal rules are never granted by the auto-claim: it
 *     records ownership only; every later claim/release/management follows the ordinary
 *     [[Decision]]/[[ManageDecision]] rules at the fresh revision.
 *
 * The fresh baseline 0 -> 1 can never overflow [[Decision.MaxClaimRev]] (the row is new; the
 * maximum revision is `Long.MaxValue`), so no [[Reply.RevisionExhausted]] case exists here.
 */
object CreationAutoClaim:
  /** The fresh shared baseline revision a confirmed row would have had if left unclaimed. */
  val BaselineRev: Long = 0L

  /** The revision the original requester's exclusive claim lands on at confirmation. */
  val ClaimedRev: Long = 1L

  /** (revBefore, revAfter) of the ONE `confirmed` audit row: the 0 -> 1 auto-claim. */
  val AuditRevisions: (Long, Long) = (BaselineRev, ClaimedRev)

  /** The durable auto-claim record for the original requester (owner + revision pair). */
  def recordFor(owner: ActorId): AutoClaimRecord = AutoClaimRecord(owner, BaselineRev, ClaimedRev)

/** The durable auto-claim record written by the confirmation transaction (pure, shared):
 *  `owner` is the persisted ORIGINAL requester; `revBefore`/`revAfter` feed BOTH the single
 *  `confirmed` audit row and the single `create` journal row identically in both interpreters. */
final case class AutoClaimRecord(owner: ActorId, revBefore: Long, revAfter: Long)

/** Thrown when a server-supplied reservation uuid is not a canonical lowercase UUID (spec §2.1). */
final class CreationUuidInvalid(uuid: String)
    extends RuntimeException(s"invalid creation uuid (canonical lowercase UUID required): '$uuid'")

/** Thrown when a reservation uuid is already reserved or already a conversation id (spec §2.1).
 *  A second UUID for the same logical creation is NEVER invented; reconcile by UUID lookup. */
final class CreationUuidConflict(uuid: String)
    extends RuntimeException(s"creation uuid already reserved or in use: $uuid")

/**
 * The creation store algebra, implemented by BOTH production interpreters with identical
 * atomic semantics (spec `tools/engine/m3-creation.md`). Synchronous/blocking like
 * [[ForestStore]]; the server wraps it on its blocking executor. The worker driver (a later
 * milestone) calls `takeWork`, performs the Canvas network effect OUTSIDE any transaction,
 * and reports back through `settle`.
 *
 * Recovery of an abandoned dispatch (worker crash after take, before settle): the worker has
 * lost its job ids, so it calls [[abandoned]] (bounded, indexed, READ-ONLY, ordered by
 * dispatch age) to rediscover the reserved uuids, looks each one up on the Canvas adapter,
 * and settles the real outcome. A DUPLICATE lookup is safe: `abandoned` changes nothing and
 * `settle` is CAS-guarded on the exact attempt token, so only one settle of a given dispatch
 * can ever commit an effect; every other concurrent/duplicate settle answers `Stale`.
 */
trait CreationStore extends AutoCloseable:

  /**
   * Atomically reserve one creation: durable receipt (phase `Pending`) + audit row, under the
   * shared `(forest, actor, commandId)` command key. An unauthorized plant is ALSO reserved —
   * as a private refusal receipt (+ audit), never as a uuid/job, with no disclosure: the same
   * input replayed after a grant never silently becomes a plant. Replays the recorded outcome
   * for identical input after re-checking access; throws [[CommandIdReuse]] when the command
   * ID was used with different input or by a claim command. `uuid`/`nowMillis` are
   * server-supplied; `uuid` must be a canonical lowercase UUID.
   */
  def plant(p: Plant, uuid: String, nowMillis: Long): PlantOutcome

  /**
   * Requester-only status lookup: the recorded view for `(actor, forestId, commandId)`, iff the
   * actor STILL has `Read` access in the creation's workspace. `None` never leaks a phase,
   * uuid or revision (spec §2.3).
   */
  def status(actor: ActorId, forestId: ForestId, commandId: CommandId): Option[CreationView]

  /**
   * UUID-only recovery lookup for the server/worker side (no actor scoping — the recovery path
   * for abandoned dispatches). `None` means the reservation never happened; callers must NOT
   * invent a second creation (spec §2.6).
   */
  def reconcile(forestId: ForestId, uuid: String): Option[CreationView]

  /**
   * Bounded ordered dequeue of dispatchable jobs (`ORDER BY plantedAt, uuid`), marking them
   * dispatched and returning the attempt CAS tokens. Grants (and the workspace registration)
   * are rechecked JUST BEFORE the effect is handed out, serialized against membership
   * revokes: a job whose requester lost `Read`+`Plant` is cancelled (`Failed`/
   * `accessRevoked`) in the same transaction and NOT returned (spec §2.4).
   */
  def takeWork(forestId: ForestId, limit: Int, nowMillis: Long): List[OutboxJob]

  /**
   * Bounded, indexed, READ-ONLY recovery lookup: the jobs that were dispatched at or before
   * `dispatchedThroughMillis` and are still `Pending` (never queued ones), ordered by dispatch
   * age (`dispatchedAt`), then uuid. Returns the ALREADY-ASSIGNED attempt tokens — the worker
   * recovers one-at-a-time (lookup on the adapter by uuid, then `settle`); it never creates
   * anything again. Safe to call repeatedly/concurrently: it changes no state, and `settle`'s
   * CAS admits exactly one effect per dispatch.
   */
  def abandoned(forestId: ForestId, dispatchedThroughMillis: Long, limit: Int): List[OutboxJob]

  /**
   * The actor's authorized plant choices in the forest, deterministically ordered
   * (workspace id, then profile) — derived from current memberships + the injected config.
   */
  def plantChoices(actor: ActorId, forestId: ForestId): List[(WorkspaceId, String)]

  /**
   * Guarded CAS settle of one dispatched job: applies the outcome EXACTLY once (a duplicate
   * or stale settle answers [[SettleReply.Stale]] with no state change). `Confirmed` creates
   * the durable conversation EXCLUSIVELY claimed by the persisted ORIGINAL requester at
   * revision 1 ([[CreationAutoClaim]]) + Root node + node_flat projection + the single
   * `confirmed` audit (0 -> 1) + the single `create` journal/head/wake-up in one transaction
   * — no intermediate unclaimed row, no synthetic claim submission; a replay after an explicit
   * owner release or a teammate's later claim is Stale and never re-claims. `Failed`/
   * `Uncertain` are terminal and never claimable (spec §2.5).
   */
  def settle(
      forestId: ForestId,
      uuid: String,
      expectedAttempt: Long,
      outcome: SettleOutcome,
      nowMillis: Long,
  ): SettleReply

  override def close(): Unit