package darkforest.screen

/**
 * Claim targets and workspace declarations (rewrite plan §2/§3).
 *
 * A claim always names the conversation the person actually saw and the exact revision
 * they saw. The observed revision is immutable until the person explicitly refreshes it;
 * nothing here performs I/O or retries.
 */
final case class ObservedClaim(conversationId: String, observedRev: Long):
  require(observedRev >= 0, "observed revision must be non-negative")

/** What the person intends to do with an observed target. */
enum ClaimIntent:
  case Claim(target: ObservedClaim)
  case Release(target: ObservedClaim)

/** The M1 layout: the single closed declaration the server selects at subscription time. */
object WorkspaceV1:
  /**
   * Honest M1 slice (no future placeholders): no Plant/search/zoom controls yet,
   * no edge/activity layers yet. The closed enums still carry every future case, so
   * adding a control or layer to a layout forces the Laminar and wire translations
   * to grow a case (compile error on missing cases).
   */
  val layout: Screen = Screen(
    toolbar = Toolbar(Nil),
    viewport = ForestView(List(
      ViewLayer.Runs,
      ViewLayer.ClaimBadges,
    )),
    inspector = Inspector(List(
      InspectorPane.Summary,
      InspectorPane.History,
      InspectorPane.Claim,
      InspectorPane.Release,
    )),
    wireName = "workspace-v1",
  )

  /** Synthetic M1 grants, aligned with the seed vocabulary (tools/engine/contract.md §5). */
  enum Grant:
    case Read, Claim, Plant

  object Grant:
    val workers: Set[Grant] = Set(Read, Claim, Plant)
    val readers: Set[Grant] = Set(Read)