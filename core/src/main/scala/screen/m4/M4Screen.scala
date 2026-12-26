package darkforest.screen.m4

import darkforest.screen.{Toolbar, ToolbarControl}

/**
 * NAMED typed M4 declarations (milestone 4; same discipline as
 * `darkforest.screen.ScreenExtensions.M3PlantToolbar`): the base
 * `workspace-v1` layout stays the honest M1 slice (frozen contract — no
 * fixture changes), so the M4 controls are an ADDITIVE named toolbar
 * extension rendered through the SAME exhaustive `ToolbarControl` match for
 * the cases the closed enum already carries, plus a closed M4 vocabulary
 * (`M4Control`) for the cases the M1 enum does not have yet. Adding a case
 * fails every exhaustive translation — no placeholder HTML, ever.
 *
 * An extension NEVER carries SQL, callbacks, HTML, actor IDs or extra
 * permissions — same rules as the base layout (rewrite plan §2).
 */
object M4Screen:

  /** The M4 typed toolbar extension for `workspace-v1`: search, workspace
   *  filter and failed-only ride the CLOSED `ToolbarControl` enum. */
  val M4Toolbar: Toolbar = Toolbar(List(
    ToolbarControl.Search, ToolbarControl.WorkspaceFilter, ToolbarControl.FailedOnly,
  ))

  /** Named toolbar extension of a base layout name, if any. Unknown layouts
   *  have no extension (closed set). */
  def toolbarExtension(layoutName: String): Option[Toolbar] = layoutName match
    case "workspace-v1" => Some(M4Toolbar)
    case _              => None

  /** CLOSED M4 control vocabulary for cases the M1 `ToolbarControl` enum does
   *  not carry yet (extending that frozen enum is a separate coordinator
   *  decision — see browser/m4-controls.md relay note). Every case has an
   *  exhaustive translation in the browser `M4Controls`; adding a case fails
   *  the build instead of being ignored. */
  enum M4Control:
    case UnclaimedOnly, TimeRange, Palette

  val M4ControlOrder: List[M4Control] =
    List(M4Control.UnclaimedOnly, M4Control.TimeRange, M4Control.Palette)

  /** Wire keys for the closed M4 vocabulary (DOM `data-action` values). */
  def wireKey(c: M4Control): String = c match
    case M4Control.UnclaimedOnly => "unclaimed-only"
    case M4Control.TimeRange     => "time-range"
    case M4Control.Palette       => "palette"

  def fromWireKey(s: String): Option[M4Control] =
    M4ControlOrder.find(wireKey(_) == s)

  /** Indented narrow-screen mode (milestone 4: "indented mobile"). The
   *  original dashboard switched to the indented narrow layout below its
   *  mobile breakpoint; the progressive surface applies the same rule to the
   *  accessible band list and the GL card width. Pure threshold. */
  val NarrowBreakpointPx: Double = 640.0

  def isNarrow(widthPx: Double): Boolean =
    require(widthPx >= 0, s"negative width: $widthPx")
    widthPx < NarrowBreakpointPx

  /** Announcements (role=status) the M4 surface makes. Pure keys; the app
   *  owns the text. */
  enum Announcement:
    case FiltersChanged, SelectionCount, SelectionHidden, MarqueeResult,
         PaletteChanged, FocusMoved

  def announcementKey(a: Announcement): String = a match
    case Announcement.FiltersChanged  => "filters"
    case Announcement.SelectionCount  => "selection"
    case Announcement.SelectionHidden => "selection-hidden"
    case Announcement.MarqueeResult   => "marquee"
    case Announcement.PaletteChanged  => "palette"
    case Announcement.FocusMoved      => "focus"