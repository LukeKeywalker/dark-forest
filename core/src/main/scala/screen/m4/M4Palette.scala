package darkforest.screen.m4

/**
 * The six ORIGINAL DarkForest palettes as a closed, typed vocabulary
 * (rewrite plan §4 milestone 4: "six palettes"; darkforest/web/static/style.css
 * `:root[data-theme=...]` blocks are the reference values).
 *
 * Pure: wire keys, CSS theme names and the WebGL color set for each palette.
 * No DOM, no wire, no I/O — the browser applies the CSS attribute and pushes
 * the GL colors; both come from this single declaration so a new palette is a
 * compile error everywhere else until translated.
 */
enum Palette:
  case Forest, GruvLight, GruvDark, Paper, Ink, Crt

object Palette:

  /** Closed declaration order — also the picker order. */
  val all: List[Palette] =
    List(Forest, GruvLight, GruvDark, Paper, Ink, Crt)

  /** CSS `[data-theme]` value AND wire key (identical; the original CSS uses
   *  these exact names, `forest` being the implicit default theme). */
  def wireKey(p: Palette): String = p match
    case Forest    => "forest"
    case GruvLight => "gruv-light"
    case GruvDark  => "gruv-dark"
    case Paper     => "paper"
    case Ink       => "ink"
    case Crt       => "crt"

  def fromWire(s: String): Option[Palette] = all.find(wireKey(_) == s)

  /** Human-readable picker label (accessible names). */
  def label(p: Palette): String = p match
    case Forest    => "Forest"
    case GruvLight => "Gruvbox light"
    case GruvDark  => "Gruvbox dark"
    case Paper     => "Paper"
    case Ink       => "Ink"
    case Crt       => "CRT"

  /** RGB channels 0..1 for the WebGL scene of one palette.
   *
   *  [[Forest]] reproduces the M2 renderer's ORIGINAL shader constants
   *  exactly (clear 0.04,0.07,0.05; base 0.09,0.16,0.12; failed/active/
   *  finished tints; owner 0.85,0.68,0.20; selection 0.55,0.85,0.95; edge
   *  0.35,0.55,0.42; glyph ink 0.91,0.94,0.91) — palette work is additive
   *  and must not change default rendering. The other palettes derive their
   *  roles from the original CSS palette variables of the same names:
   *  clear=canvas, cardBase=surface, failed=failure, active=theme accent,
   *  finished=muted, owner=warning, selection=accent, edge=line, ink=text. */
  final case class GlColors(
      clear: (Float, Float, Float),
      cardBase: (Float, Float, Float),
      failedTint: (Float, Float, Float),
      activeTint: (Float, Float, Float),
      finishedTint: (Float, Float, Float),
      ownerBorder: (Float, Float, Float),
      selectionRing: (Float, Float, Float),
      edge: (Float, Float, Float),
      glyphInk: (Float, Float, Float),
  )

  private def rgb(hex: String): (Float, Float, Float) =
    val v = Integer.parseUnsignedInt(hex, 16)
    (
      ((v >> 16) & 0xff) / 255.0f,
      ((v >> 8) & 0xff) / 255.0f,
      (v & 0xff) / 255.0f,
    )

  def glColors(p: Palette): GlColors = p match
    case Forest => GlColors(
      clear = (0.04f, 0.07f, 0.05f),
      cardBase = (0.09f, 0.16f, 0.12f),
      failedTint = (0.34f, 0.13f, 0.10f),
      activeTint = (0.10f, 0.20f, 0.30f),
      finishedTint = (0.12f, 0.24f, 0.14f),
      ownerBorder = (0.85f, 0.68f, 0.20f),
      selectionRing = (0.55f, 0.85f, 0.95f),
      edge = (0.35f, 0.55f, 0.42f),
      glyphInk = (0.91f, 0.94f, 0.91f),
    )
    case GruvLight => GlColors(
      clear = rgb("fbf1c7"), cardBase = rgb("f2e5bc"),
      failedTint = rgb("9d0006"), activeTint = rgb("076678"),
      finishedTint = rgb("504945"), ownerBorder = rgb("af3a03"),
      selectionRing = rgb("427b58"), edge = rgb("928374"), glyphInk = rgb("282828"),
    )
    case GruvDark => GlColors(
      clear = rgb("282828"), cardBase = rgb("32302f"),
      failedTint = rgb("fb4934"), activeTint = rgb("83a598"),
      finishedTint = rgb("bdae93"), ownerBorder = rgb("fabd2f"),
      selectionRing = rgb("b8bb26"), edge = rgb("665c54"), glyphInk = rgb("ebdbb2"),
    )
    case Paper => GlColors(
      clear = rgb("ffffff"), cardBase = rgb("ffffff"),
      failedTint = rgb("000000"), activeTint = rgb("555555"),
      finishedTint = rgb("555555"), ownerBorder = rgb("000000"),
      selectionRing = rgb("000000"), edge = rgb("555555"), glyphInk = rgb("000000"),
    )
    case Ink => GlColors(
      clear = rgb("000000"), cardBase = rgb("000000"),
      failedTint = rgb("ffffff"), activeTint = rgb("aaaaaa"),
      finishedTint = rgb("aaaaaa"), ownerBorder = rgb("ffffff"),
      selectionRing = rgb("ffffff"), edge = rgb("555555"), glyphInk = rgb("ffffff"),
    )
    case Crt => GlColors(
      clear = rgb("061009"), cardBase = rgb("061009"),
      failedTint = rgb("9dfb85"), activeTint = rgb("72bd66"),
      finishedTint = rgb("72bd66"), ownerBorder = rgb("9dfb85"),
      selectionRing = rgb("9dfb85"), edge = rgb("345733"), glyphInk = rgb("9dfb85"),
    )