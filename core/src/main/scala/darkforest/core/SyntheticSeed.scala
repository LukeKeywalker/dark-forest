package darkforest.core

/**
 * The M1 synthetic fixture (contract.md §5), defined once so the memory and PostgreSQL
 * interpreters seed byte-for-byte identical data. Synthetic only — no real users, no production
 * data. Mirrors the M0 characterization identities: two workers (ana, ben), one read-only
 * teammate (rae) and an unrelated workspace (maple). The main target is the free conversation
 * `conv-oak-target` in workspace `oak` at revision 7, with readable synthetic history.
 *
 * Pure data; not part of the Stainless-verified surface.
 */
object SyntheticSeed:

  val forestId: ForestId = ForestId("main")

  val oak: WorkspaceId    = WorkspaceId("oak")
  val maple: WorkspaceId  = WorkspaceId("maple")

  val ana: ActorId = ActorId("ana")
  val ben: ActorId = ActorId("ben")
  val rae: ActorId = ActorId("rae")

  val targetConv: ConversationId   = ConversationId("conv-oak-target")
  val otherOakConv: ConversationId = ConversationId("conv-oak-other")
  val mapleConv: ConversationId    = ConversationId("conv-maple-1")

  /** The main target starts free at revision 7 (contract.md §5). */
  val targetRev: Long = 7L

  // M4 (additive, spec tools/engine/m4-management.md §2.0): the management action grant joins
  // the worker grant set — the M4 reference interpreters require the ACTUAL Read+Manage
  // membership on the same (actor, workspace) pair. NO M1 policy logic changes.
  val workerGrants: Set[StoreGrant] =
    Set(StoreGrant.Read, StoreGrant.Claim, StoreGrant.Plant, StoreGrant.Manage)
  val readerGrants: Set[StoreGrant] = Set(StoreGrant.Read)

  def memberships: List[Membership] = List(
    Membership(forestId, ana, oak, workerGrants),
    Membership(forestId, ben, oak, workerGrants),
    Membership(forestId, rae, oak, readerGrants),
    // ana/ben/rae deliberately have NO membership in `maple` (unrelated workspace).
  )

  def conversations: List[ConversationState] = List(
    ConversationState(
      id = targetConv, workspaceId = oak, status = ConversationStatus.Failed,
      archived = false, hidden = false, ownership = Ownership.Unowned, claimRev = targetRev,
    ),
    ConversationState(
      id = otherOakConv, workspaceId = oak, status = ConversationStatus.Growing,
      archived = false, hidden = false, ownership = Ownership.Unowned, claimRev = 0L,
    ),
    ConversationState(
      id = mapleConv, workspaceId = maple, status = ConversationStatus.Failed,
      archived = false, hidden = false, ownership = Ownership.Unowned, claimRev = 0L,
    ),
  )

  /** Readable synthetic history for the target conversation (visible to oak readers). */
  def history(conversationId: ConversationId): List[HistoryEvent] =
    if conversationId == targetConv then
      List(
        HistoryEvent(1L, targetConv, 1000L, "observer", """{"event":"planted"}"""),
        HistoryEvent(2L, targetConv, 2000L, "observer", """{"event":"run","run":"r1"}"""),
        HistoryEvent(3L, targetConv, 3000L, "observer", """{"event":"failed","run":"r1"}"""),
      )
    else Nil