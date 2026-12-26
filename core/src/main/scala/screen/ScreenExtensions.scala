package darkforest.screen

/**
 * NAMED typed layout extensions (browser/m3-contract.md §5 — M3-G-R1).
 *
 * The base `workspace-v1` layout stays the honest M1 slice (M1 frozen
 * contract: no Plant/search/zoom in its toolbar; NO M1 fixture changes).
 * Extensions are ADDITIVE typed declarations the browser may render IN
 * ADDITION to the base layout — ONLY under negotiated support + authorization
 * (M3: an open session with authorized `m3.choices`). They are declared
 * through the SAME closed DSL (`ToolbarControl`), so rendering stays
 * exhaustive (`toolbarControl` fails the build on a missing case) instead of
 * a static placeholder outside the DSL.
 *
 * An extension NEVER carries SQL, callbacks, HTML, actor IDs or extra
 * permissions — same rules as the base layout (rewrite plan §2).
 */
object ScreenExtensions:

  /** The M3 typed toolbar extension for `workspace-v1`: the Plant control.
   *  Named (M3PlantToolbar) so the declaration is a first-class typed fact,
   *  not an ad-hoc control list. */
  val M3PlantToolbar: Toolbar = Toolbar(List(ToolbarControl.Plant))

  /** The named toolbar extension of a base layout name, if any. Unknown
   *  layouts have no extension (closed set — a new base layout must be
   *  declared here explicitly). */
  def toolbarExtension(layoutName: String): Option[Toolbar] = layoutName match
    case "workspace-v1" => Some(M3PlantToolbar)
    case _              => None
