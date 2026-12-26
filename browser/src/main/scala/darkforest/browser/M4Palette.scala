package darkforest.browser

import darkforest.screen.m4.Palette
import org.scalajs.dom
import scala.scalajs.js
import scala.util.Try

/**
 * M4 palette application (milestone 4: "six actual original palettes").
 *
 * The six palettes are the CLOSED [[darkforest.screen.m4.Palette]]
 * declaration (the original darkforest/web/static CSS theme names). This
 * object is the ONLY place the browser touches theme state:
 *
 *  - the CSS side sets `document.documentElement[data-theme]` to the
 *    original theme name (the six complete `:root[data-theme=...]` blocks
 *    live in `browser/web/style.css` — owned since M4-B2);
 *  - the persistence key is the ORIGINAL one (`darkforest.theme` in
 *    localStorage, darkforest/web/static/js/preferences.js), so a user's
 *    saved choice carries across dashboards and survives HMR remounts;
 *  - the GL side ([[ProgressiveScene.setPalette]]) consumes
 *    [[Palette.glColors]] — the same declaration, no second color table.
 *
 * M6 ADDITION (desktop shell): the ORIGINAL dashboard-font preference
 * (`darkforest.font` in localStorage, `:root[data-font]` in the original
 * style.css) — the same persistence rules (the ORIGINAL key, storage
 * failures swallowed). The M6 shell CSS (M6ShellStyles) consumes the
 * `data-font` attribute through its `--m6-font` token.
 *
 * Storage failures are swallowed exactly like the original (a session
 * choice must never break the app).
 */
object M4Palette:

  /** The ORIGINAL persistence key (preferences.js: `darkforest.theme`). */
  private val StorageKey = "darkforest.theme"

  /** The ORIGINAL dashboard-font persistence key (preferences.js:
   *  `darkforest.font`) and its closed value vocabulary. */
  private val FontStorageKey = "darkforest.font"
  val FontProportional: String = "proportional"
  val FontMonospace: String = "monospace"
  val FontOptions: List[String] = List(FontProportional, FontMonospace)

  /** The saved palette, if any (invalid/absent => the default forest). */
  def saved(): Palette =
    readStored(StorageKey).flatMap(Palette.fromWire).getOrElse(Palette.Forest)

  /** Apply a palette: CSS data-theme attribute + persistence. Returns the
   *  applied palette (the saved one on a failed write is still applied). */
  def apply(p: Palette): Palette =
    try
      dom.document.documentElement.setAttribute("data-theme", Palette.wireKey(p))
    catch case _: Throwable => ()
    tryPersist(Palette.wireKey(p))
    p

  /** The GL colors for a palette (single source: the core declaration). */
  def glColors(p: Palette): Palette.GlColors = Palette.glColors(p)

  /** The saved dashboard font, if any (invalid/absent => proportional). */
  def savedFont(): String =
    readStored(FontStorageKey).filter(FontOptions.contains).getOrElse(FontProportional)

  /** Apply a dashboard font: `data-font` attribute + persistence.
   *  Returns the applied font (the saved/valid one on a failed write). */
  def applyFont(font: String): String =
    val f = if FontOptions.contains(font) then font else FontProportional
    try
      dom.document.documentElement.setAttribute("data-font", f)
    catch case _: Throwable => ()
    tryPersist(FontStorageKey, f)
    f

  private def readStored(key: String): Option[String] =
    Try(js.Dynamic.global.localStorage.getItem(key).asInstanceOf[String]).toOption
      .filter(s => s != null && s.nonEmpty && s.length <= 32)

  private def tryPersist(value: String): Unit =
    tryPersist(StorageKey, value)

  private def tryPersist(key: String, value: String): Unit =
    try js.Dynamic.global.localStorage.setItem(key, value)
    catch case _: Throwable => () // Storage is optional (original rule).