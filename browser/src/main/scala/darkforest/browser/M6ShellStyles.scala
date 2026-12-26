package darkforest.browser

import org.scalajs.dom

/**
 * M6 style updater (milestone 6, B2 integration).
 *
 * The desktop shell chrome CSS (`.m6-*` rules) is owned by G and lives in
 * `browser/web/style.css`; the brand logo is supplied there via the
 * `.m6-logo` background. This file NO LONGER carries any shell CSS — it is
 * a small updater that serves the inspector stylesheet
 * ([[M6Inspector]].css, owned by E) into a dedicated `<style>` element:
 *
 *  - the element is refreshed on EVERY mount/remount (idempotent: one
 *    element per document, `textContent` replaced each time — an HMR
 *    remount never duplicates it and always sees E's current CSS);
 *  - the element is appended to `<head>` AFTER the stylesheet link, so the
 *    inspector rules land after `style.css` (the additive
 *    `.history-row-*` / `.history-details*` rules win against equal
 *    specificity there);
 *  - the CSS is pure `--forest-*` token consumption (E's contract) — no
 *    hardcoded colors, so all six themes recolor the inspector too.
 *
 * The former draft shell stylesheet is preserved privately at
 * `target/verification/m6-B2-shell-draft/M6ShellStyles.scala` until G
 * confirms the migration into style.css.
 */
object M6ShellStyles:

  private val StyleId = "m6-inspector-styles"

  /** Refresh the inspector stylesheet on mount/remount (idempotent; a
   *  styling failure must never break the mount). */
  def refresh(): Unit =
    try
      val head = dom.document.head
      if head != null then
        val existing = head.querySelector(s"#${StyleId}")
        val style: dom.html.Style =
          if existing != null then existing.asInstanceOf[dom.html.Style]
          else
            val created = dom.document.createElement("style")
              .asInstanceOf[dom.html.Style]
            created.id = StyleId
            head.appendChild(created)
            created
        style.textContent = M6Inspector.css
    catch case _: Throwable => () // Styling must never break the mount.