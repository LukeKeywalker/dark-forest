package darkforest.screen

/**
 * Exhaustive layout translation for the wire (rewrite plan §2: "Fail builds on missing
 * enum cases and missing translations").
 *
 * The descriptor is a plain data tree with no JSON dependency (core allows only Scala
 * runtime dependencies); `wire` maps it to JSON frames.
 */
object LayoutTranslation:

  final case class ControlDescriptor(key: String)
  final case class LayerDescriptor(key: String)
  final case class PaneDescriptor(key: String)
  final case class LayoutDescriptor(
      name: String,
      toolbar: List[ControlDescriptor],
      viewport: List[LayerDescriptor],
      inspector: List[PaneDescriptor],
  )

  def descriptor(screen: Screen): LayoutDescriptor = LayoutDescriptor(
    name = screen.wireName,
    toolbar = screen.toolbar.controls.map(controlDescriptor),
    viewport = screen.viewport.layers.map(layerDescriptor),
    inspector = screen.inspector.panes.map(paneDescriptor),
  )

  private def controlDescriptor(control: ToolbarControl): ControlDescriptor =
    ControlDescriptor(control match
      case ToolbarControl.Search          => "search"
      case ToolbarControl.WorkspaceFilter => "workspaceFilter"
      case ToolbarControl.FailedOnly      => "failedOnly"
      case ToolbarControl.Plant           => "plant"
      case ToolbarControl.Zoom            => "zoom")

  private def layerDescriptor(layer: ViewLayer): LayerDescriptor =
    LayerDescriptor(layer match
      case ViewLayer.Edges       => "edges"
      case ViewLayer.Runs        => "runs"
      case ViewLayer.Activity    => "activity"
      case ViewLayer.ClaimBadges => "claimBadges")

  private def paneDescriptor(pane: InspectorPane): PaneDescriptor =
    PaneDescriptor(pane match
      case InspectorPane.Summary => "summary"
      case InspectorPane.History => "history"
      case InspectorPane.Claim   => "claim"
      case InspectorPane.Release => "release")