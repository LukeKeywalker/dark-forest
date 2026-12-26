package darkforest.screen.m2

/**
 * M2 semantic zoom stages and the closed M2 window vocabulary
 * (browser/m2-contract.md §4–§6; rewrite plan §4.4–4.5).
 *
 * Pure, dependency-free logic shared by JVM and JS so both platforms run the
 * same tests (`core/src/test/scala/screen/m2/`). No wire dependency: the wire
 * codec maps these to wire keys with its own exhaustive matches.
 */
enum ZoomStage:
  /** Far: aggregate bands with run counts and activity. */
  case Aggregate
  /** Middle: compact individual nodes. */
  case Compact
  /** Near: full cards with labels. */
  case Full

object ZoomStage:
  /** Exhaustive wire mapping (mirrored by M2Codec). */
  def wireKey(stage: ZoomStage): String = stage match
    case ZoomStage.Aggregate => "aggregate"
    case ZoomStage.Compact   => "compact"
    case ZoomStage.Full      => "full"

  def fromWire(wire: String): Option[ZoomStage] = wire match
    case "aggregate" => Some(Aggregate)
    case "compact"   => Some(Compact)
    case "full"      => Some(Full)
    case _           => None

  // Hysteresis thresholds (browser/m2-contract.md §4). Entering and leaving a
  // level use DIFFERENT thresholds so a scale oscillating on a boundary can
  // never flicker between stages:
  //   full    -> compact   when scale < 0.55 ;  compact -> full    when scale > 0.65
  //   compact -> aggregate when scale < 0.22 ;  aggregate -> compact when scale > 0.28
  val FullToCompactBelow: Double = 0.55
  val CompactToFullAbove: Double = 0.65
  val CompactToAggregateBelow: Double = 0.22
  val AggregateToCompactAbove: Double = 0.28

  /**
   * The settled stage for a scale, given the stage currently displayed.
   * A scale inside the hysteresis band keeps the current stage (no change).
   */
  def stageFor(scale: Double, current: ZoomStage): ZoomStage =
    val clamped = Camera.clampScale(scale)
    // One settled level per evaluation: camera input is continuous, so a single
    // event never skips a level; a scale inside a hysteresis band keeps the
    // current stage.
    current match
      case ZoomStage.Full =>
        if clamped < FullToCompactBelow then ZoomStage.Compact
        else ZoomStage.Full
      case ZoomStage.Compact =>
        if clamped < CompactToAggregateBelow then ZoomStage.Aggregate
        else if clamped > CompactToFullAbove then ZoomStage.Full
        else ZoomStage.Compact
      case ZoomStage.Aggregate =>
        if clamped > AggregateToCompactAbove then ZoomStage.Compact
        else ZoomStage.Aggregate

  /** Whether a stage change at this scale is a *settled* transition (for
   *  subscription notifications). True exactly when stageFor differs. */
  def transitions(scale: Double, current: ZoomStage): Boolean =
    stageFor(scale, current) != current

/** Staged snapshot painting order (browser/m2-contract.md §3, §5). */
enum BandKind:
  case Geometry, Labels, Overscan

object BandKind:
  def wireKey(kind: BandKind): String = kind match
    case BandKind.Geometry => "geometry"
    case BandKind.Labels   => "labels"
    case BandKind.Overscan => "overscan"

  def fromWire(wire: String): Option[BandKind] = wire match
    case "geometry" => Some(Geometry)
    case "labels"   => Some(Labels)
    case "overscan" => Some(Overscan)
    case _          => None

  /** Painting order: visible geometry first, then readable labels, then bands. */
  val paintingOrder: List[BandKind] = List(Geometry, Labels, Overscan)

/**
 * Validated M2 window request vocabulary (browser/m2-contract.md §2, §7).
 * Construction is total: out-of-range values are rejected, never clamped
 * silently, so a bad request can never narrow a result unnoticed.
 */
final case class WindowSpec(
    anchor: Option[String],
    before: Int,
    after: Int,
    depth: Int,
    layout: String,
    stage: ZoomStage,
):
  require(before >= 0, s"before must be non-negative: $before")
  require(after >= 0, s"after must be non-negative: $after")
  require(before + after <= WindowSpec.MaxRows,
    s"window rows exceed ${WindowSpec.MaxRows}: $before + $after")
  require(depth >= 1 && depth <= WindowSpec.MaxDepth,
    s"depth out of range 1..${WindowSpec.MaxDepth}: $depth")
  require(WindowSpec.KnownLayouts.contains(layout), s"unknown layout name: $layout")

object WindowSpec:
  val MaxRows: Int = 512
  val MaxDepth: Int = 64
  /** Closed M2 layout names (browser/m2-contract.md §6). */
  val KnownLayouts: Set[String] = Set("workspace-v1")

  def of(
      anchor: Option[String],
      before: Int,
      after: Int,
      depth: Int,
      layout: String,
      stage: ZoomStage,
  ): Option[WindowSpec] =
    try Some(WindowSpec(anchor, before, after, depth, layout, stage))
    catch case _: IllegalArgumentException => None