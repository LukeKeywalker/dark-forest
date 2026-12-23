package darkforest.screen

/**
 * Closed, typed layout DSL for DarkForest screens (rewrite plan §2).
 *
 * A layout declares only allowed controls, layers and panes. It can never carry SQL,
 * Scala callbacks, HTML, actor IDs or extra permissions. Adding a new control or layer
 * forces every exhaustive translation below (and in `wire`) to grow a case: the compiler
 * fails on missing cases instead of silently dropping UI.
 */
enum ToolbarControl:
  case Search, WorkspaceFilter, FailedOnly, Plant, Zoom

/** Rendered viewport layers. M1 renders exactly one real WebGL2 card. */
enum ViewLayer:
  case Edges, Runs, Activity, ClaimBadges

/** Inspector panes. M1 wires Summary/History/Claim/Release. */
enum InspectorPane:
  case Summary, History, Claim, Release

final case class Toolbar(controls: List[ToolbarControl]):
  require(controls.distinct == controls, "duplicate toolbar control")

final case class ForestView(layers: List[ViewLayer]):
  require(layers.distinct == layers, "duplicate viewport layer")

final case class Inspector(panes: List[InspectorPane]):
  require(panes.distinct == panes, "duplicate inspector pane")

final case class Screen(
    toolbar: Toolbar,
    viewport: ForestView,
    inspector: Inspector,
    wireName: String,
):
  require(Screen.KnownNames.contains(wireName), s"unknown layout name $wireName")

object Screen:
  /** Closed set of layout names the server may select and send at subscription time.
   *  Kept as a literal so constructing a layout never re-enters this object. */
  private val knownNames: Set[String] = Set("workspace-v1")

  def KnownNames: Set[String] = knownNames

  def resolve(name: String): Option[Screen] =
    if !knownNames.contains(name) then None
    else name match
      case "workspace-v1" => Some(WorkspaceV1.layout)
      case _ => None