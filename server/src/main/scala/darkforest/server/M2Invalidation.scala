package darkforest.server

import darkforest.core.{ForestId, JournalEntry, JournalRangeProof, ReadPredicate, RoutingStamp}
import darkforest.screen.m2.ZoomStage
import darkforest.screen.m4.M4Filters
import darkforest.wire.M2NodeRecord

/**
 * CONSERVATIVE candidate routing for M2 window refresh (milestone M2; server-side).
 *
 * This object answers TWO pure, deterministic questions (no store, no clock, no fiber) so the
 * differential spec can pin every branch without timing:
 *
 *  1. [[canSkip]] — given an immutable, head-bounded journal proof for the interval
 *     `(afterHead, throughHead]`, may this authorized subscription SKIP its window refresh
 *     because the interval carries NO change relevant to its view?
 *  2. [[stampsAgree]] — do the slot's and the CURRENT [[RoutingStamp]] agree so that NO global
 *     invalidation (grants / visibility / topology / pruning — Pg bumps `viewEpoch`) and NO
 *     unjournaled claim write (Pg `claimWrites` atomically counts affected claim rows INCLUDING
 *     unjournaled ones) happened inside the interval? A skip requires BOTH to hold.
 *
 * FAIL-CLOSED CONTRACT (canSkip):
 *  - a PRESENT view ([[M2WindowParams.view]], M4-J1)                 => false ALWAYS
 *    (the filter membership AND the bounded run-info enrichment both ride THIS read; the
 *    journal-safe op classes below cannot prove their stability — the store-side filter and
 *    the clock-driven info ladder are view/clock-private facts the journal never carries.
 *    An ABSENT view keeps the frozen default fast path, UNCHANGED);
 *  - `stage == Aggregate`                       => false ALWAYS (aggregate always refreshes).
 *  - `entries == None` (no proof)               => false (refresh as normal).
 *  - the interval is NOT strictly positive (empty `throughHead == afterHead` or inverted
 *    `throughHead < afterHead` or negative `afterHead`) => false.
 *  - the slice is NOT the EXACT contiguous forest-scoped `commit_head` sequence over
 *    `(afterHead, throughHead]` (validated by the real core [[JournalRangeProof.prove]]:
 *    holes / overrun / underrun / wrong forest / wrong order / oversize / near-`Long.MaxValue`
 *    heads are all UNKNOWN) => false.
 *  - in Full/Compact ONLY these are "safe" (EVERY entry must be one to skip):
 *      * `activity` with a NON-NEGATIVE SAME revision (revBefore == revAfter >= 0), an EXACT
 *        CANONICAL conversation, and — WHEN PRESENT — a canonical owner: the actual writer's
 *        exclusive effect is `latest_activity` (GREATEST over the visible subtree), which is NOT
 *        projected in ANY Full/Compact field and drives NO filter and NO ordering key. Provably
 *        irrelevant; NO node-level scope needed.
 *      * `claim` / `release` that are WELL-FORMED (non-negative revs, `revAfter - revBefore == 1`
 *        overflow-safe, claim => a canonical `ownerAfter`, release => `ownerAfter` empty,
 *        canonical conversation), whose conversation is NOT any retained (incl. overscan) ROOT
 *        conversation, with NO owner-dependent (`Unclaimed`) predicate, AND with a TRUSTED
 *        retained-root set (see below).
 *  - EVERYTHING else — `node-upsert` / `node-remove` / `severity` / any unknown op, any malformed
 *    entry, a claimed root that IS retained, an UNTRUSTED retained root, an owner-dependent
 *    filter => false (refresh).
 *
 * RETAINED-ROOT RULE (conservative): a retained record counts as a ROOT candidate when it is
 * top-level (`depth == 0`) OR carries a claim badge. ANY such root that is UNTRUSTED — a
 * non-canonical id, a missing / non-canonical conversation, or a non-canonical claim owner —
 * makes the WHOLE retained-root set untrustworthy: an "offscreen" claim can then no longer be
 * proven to miss every retained root, so claim/release NEVER skip.
 *
 * The journal is conversation-granular with NO node ids, so node/closure intersection is
 * impossible today; that is WHY activity is safe via "not projected in Full/Compact" and claim
 * ONLY via "offscreen root + no owner filter". No node-level change data is required.
 *
 * CANONICAL ID: a value is EXACTLY canonical when it is non-empty AND its trimmed form EQUALS
 * the original (no leading / trailing whitespace). Non-blank-but-padded ids/owners/conversations
 * are NOT canonical and fail closed.
 */
private[server] object M2Invalidation:

  /** The only owner-dependent read predicate (a claim flips `Unclaimed` membership). */
  private val OwnerDependentPredicates: Set[ReadPredicate] = Set(ReadPredicate.Unclaimed)

  /**
   * TRUE iff the subscription MAY skip its refresh on the JOURNAL axis: the interval is a
   * strictly-positive, bounded, EXACT contiguous proof AND every entry is a provably-irrelevant
   * safe op for `(stage, predicates, retained)`. ANY doubt => false. The caller must ALSO check
   * [[stampsAgree]] (the global-invalidation axis) before skipping.
   */
  def canSkip(
      forest: ForestId,
      afterHead: Long,
      throughHead: Long,
      entries: Option[List[JournalEntry]],
      stage: ZoomStage,
      predicates: Set[ReadPredicate],
      retained: List[M2NodeRecord],
      /**
       * M4-J1: the slot's view state (`Some` = the read carries filter/enrichment). PRESENT
       * (even a default [[M4Filters.State]] — its presence is the enrichment trigger) =>
       * NEVER skip: safe routing forces the re-read. `None` = the frozen default, unchanged.
       */
      view: Option[M4Filters.State] = None,
  ): Boolean =
    if view.isDefined then false // M4-J1: filters/enrichment may change => never skip
    else if stage == ZoomStage.Aggregate then false // aggregate ALWAYS refreshes (defer)
    else
      entries match
        case None => false // no proof at all => refresh as normal (never a vacuous skip)
        case Some(list) =>
          // The REAL core validator: strictly-positive, bounded, exact, contiguous, forest-scoped.
          // `Some(Nil)` (the only empty case, throughHead == afterHead) is REJECTED — a skip
          // requires a strictly positive interval; `None` (inverted / negative / oversize /
          // near-overflow / hole / overrun / foreign) is UNKNOWN => refresh.
          JournalRangeProof.prove(list, forest, afterHead, throughHead) match
            case Some(validated) if validated.nonEmpty =>
              // RETAINED-ROOT SET (conservative): top-level (depth == 0) OR claim-carrying.
              // ANY untrusted member (non-canonical id / missing-or-non-canonical conversation /
              // non-canonical claim owner) poisons the WHOLE set => claim/release never skip.
              val retainedRoots = retained.filter(n => n.depth == 0 || n.claim.isDefined)
              val untrustedRetainedRoot = retainedRoots.exists { n =>
                !isCanonical(n.id) ||
                  !n.conversation.exists(isCanonical) ||
                  n.claim.exists(_.owner.exists(o => !isCanonical(o)))
              }
              val retainedRootConvs = retainedRoots.flatMap(_.conversation).toSet
              val ownerDependent = predicates.exists(OwnerDependentPredicates.contains)
              validated.forall(e => safeOp(e, retainedRootConvs, untrustedRetainedRoot, ownerDependent))
            case _ => false // empty (not strictly positive) or unknown

  /**
   * TRUE iff the slot stamp and the CURRENT stamp agree on the GLOBAL-INVALIDATION axis: BOTH
   * present and non-negative, `viewEpoch` IDENTICAL (grants / visibility / topology / pruning
   * bumped nothing inside the interval), and the `claimWrites` delta EXACTLY equals the number of
   * well-formed `claim` + `release` entries in the verified interval (Pg counts affected claim
   * rows atomically INCLUDING unjournaled writes — a mismatch means an unjournaled claim effect
   * the journal proof cannot see). ANY doubt => false.
   */
  def stampsAgree(
      slotStamp: Option[RoutingStamp],
      currentStamp: Option[RoutingStamp],
      entries: Option[List[JournalEntry]],
  ): Boolean =
    (for
      s <- slotStamp
      c <- currentStamp
      if s.viewEpoch >= 0L && s.claimWrites >= 0L
      if c.viewEpoch >= 0L && c.claimWrites >= 0L
      if s.viewEpoch == c.viewEpoch
    yield c.claimWrites - s.claimWrites == wellFormedClaimReleaseCount(entries)).getOrElse(false)

  /** Count of WELL-FORMED `claim` + `release` entries in `entries` (the journal axis count). */
  private def wellFormedClaimReleaseCount(entries: Option[List[JournalEntry]]): Long =
    entries.getOrElse(Nil).count(isWellFormedClaimOrRelease)

  /**
   * One entry is SAFE (provably irrelevant to a Full/Compact view) iff it is a well-formed
   * activity-only change (canonical conversation; a canonical owner WHEN PRESENT), or a
   * well-formed offscreen claim/release with no owner-dependent filter and a TRUSTED
   * retained-root set. Everything else is unsafe => refresh.
   */
  private def safeOp(
      entry: JournalEntry,
      retainedRootConvs: Set[String],
      untrustedRetainedRoot: Boolean,
      ownerDependent: Boolean,
  ): Boolean =
    entry.op match
      case "activity" =>
        // The writer's exclusive effect (latest_activity) is NOT projected in Full/Compact and
        // drives no filter/order. Non-negative SAME revision + canonical conversation; an owner,
        // WHEN PRESENT, must itself be canonical (an invalid owner is untrusted data => refresh).
        entry.revBefore >= 0L && entry.revAfter >= 0L && entry.revBefore == entry.revAfter &&
          isCanonical(entry.conversationId.value) &&
          entry.ownerAfter.forall(o => isCanonical(o.value))
      case "claim" | "release" =>
        isWellFormedClaimOrRelease(entry) &&
          !untrustedRetainedRoot &&
          !retainedRootConvs.contains(entry.conversationId.value) &&
          !ownerDependent
      case _ =>
        false // node-upsert / node-remove / severity / unknown / anything else => refresh

  /**
   * WELL-FORMED claim/release: canonical conversation, non-negative revisions, an EXACTLY +1
   * revision step computed by SUBTRACTION (overflow-safe — never `revBefore + 1`), and a valid
   * owner transition (claim leaves a canonical owner; release leaves `None`).
   */
  private def isWellFormedClaimOrRelease(entry: JournalEntry): Boolean =
    isCanonical(entry.conversationId.value) &&
      entry.revBefore >= 0L && entry.revAfter >= 0L && entry.revAfter - entry.revBefore == 1L &&
      (entry.op match
        case "claim"   => entry.ownerAfter.exists(o => isCanonical(o.value))
        case "release" => entry.ownerAfter.isEmpty
        case _         => false)

  /**
   * EXACT canonical id: non-empty AND the trimmed form EQUALS the original (no leading / trailing
   * whitespace). A non-blank-but-padded value is NOT canonical (fail closed).
   */
  private def isCanonical(value: String): Boolean =
    val trimmed = value.trim
    trimmed.nonEmpty && trimmed == value