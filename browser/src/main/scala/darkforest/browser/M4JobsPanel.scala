package darkforest.browser

import com.raquo.laminar.api.L.{*, given}
import com.raquo.laminar.codecs.StringAsIsCodec
import com.raquo.laminar.nodes.ChildNode
import darkforest.core.{ManageAction, ManageOutcome}
import darkforest.screen.m4.M4JobsScreen
import darkforest.wire.{M4Capabilities, M4ClaimRow, M4ExplainOutcome}
import org.scalajs.dom

/**
 * M4 jobs surface (browser/m4-jobs.md, M4-K1): the management review /
 * results, my-claims and explanation panels on the progressive surface.
 *
 * Typed eDSL discipline: the section and announcement vocabularies are the
 * closed [[darkforest.screen.m4.M4JobsScreen]] set (every case has an
 * exhaustive translation here); all display bounds come from the same
 * closed object. Stable `data-*` selectors throughout; every control is an
 * accessible Laminar element with an aria label; the panel binds reactively
 * to the driver state (never re-created per patch, never drops focus).
 *
 * Type discipline (M4-K2 draft): the constructor parameters are ALREADY
 * Signals (and the availability helpers below are Signal-valued) — they are
 * bound DIRECTLY, never through a `.signal` member (only `review`, a Var,
 * has one). Collection-valued reactive blocks are built through TYPED
 * `Seq[ChildNode.Base]` block vals (the proven ForestApp discipline): an
 * if/else collection is never an inline argument expression, and a List is
 * never an element of a `Seq[ChildNode.Base]`.
 *
 * Guarded visibility:
 *  - the MANAGE section renders ONLY while `manageEnabled && manageGranted`
 *    (capabilities announcement; the server re-checks every guard per
 *    command — the announcement is informational). A denied actor never
 *    sees the review controls IN THE DOM at all (hidden is not a
 *    placeholder control);
 *  - the EXPLAIN section renders ONLY while `explainEnabled` (unconfigured
 *    = hidden, never a disabled placeholder);
 *  - the CLAIMS section rides the READ axis: it is independent of the
 *    manage switch (self-only active + archived rows; archived rows offer
 *    the explicit owner Release through the existing M1 claim path).
 */
final class M4JobsPanel(
    /** Published driver state (bounded jobs / claims pages / explanation). */
    jobsState: Signal[M4Jobs.State],
    /** The ONE capability announcement per negotiated connection. */
    caps: Signal[Option[M4Capabilities]],
    /** Progressive surface active (the panel is a progressive-only mount). */
    progressive: Signal[Boolean],
    /** M8 lane E: the surface is DECLARED read-only (the `data-readonly`
     *  bootstrap attribute on `#dark-forest-root`, read EXACTLY ONCE before
     *  mount — [[M8ReadonlySurface]]). A declared surface NEVER offers the
     *  my-claims section (its buttons would emit `m4.myClaims` — the M8
     *  readonly runtime has NO Plant/Manage/Explain algebras and treats
     *  their frames as protocol violations — and its archived-row Release
     *  button is a claim mutation control). ABSENT declaration => false =>
     *  the byte-identical frozen panel (demo shell, synthetic stack and the
     *  private shadow/serve modes never inject the attribute). */
    readonly: Boolean,
    /** Eligible management targets of the CURRENT pinned selection
     *  (top-level canonical roots owned by the actor, captured revisions)
     *  + honest exclusion notes. */
    manageEligible: Signal[(List[M4JobsPanel.ReviewTarget], List[String])],
    /** The open review (explicit confirmation list) — owned by the app. */
    review: Var[Option[M4JobsPanel.ReviewState]],
    /** Conversation ids with an in-flight M1 release receipt. */
    releasePending: Signal[Set[String]],
    onReview: ManageAction => Unit,
    onConfirmReview: () => Unit,
    onCancelReview: () => Unit,
    onReReview: M4Jobs.JobRecord => Unit,
    onLoadClaims: () => Unit,
    onClaimsMore: () => Unit,
    onClaimsPrev: () => Unit,
    onReleaseArchived: M4ClaimRow => Unit,
):
  import M4JobsPanel.*

  private def dataAttr(name: String) = htmlAttr(name, StringAsIsCodec)
  private def ariaText(name: String) = aria.ariaAttr(name, StringAsIsCodec)

  private def manageAvailable: Signal[Boolean] =
    caps.map(_.exists(c => c.manageEnabled && c.manageGranted))

  private def explainAvailable: Signal[Boolean] =
    caps.map(_.exists(_.explainEnabled))

  val view: Div = div(
    cls := "m4-jobs",
    dataAttr("data-region") := "m4-jobs",
    // M8 lane E: a DECLARED read-only surface hides the WHOLE panel (its
    // manage/jobs/claims/explain sections are the mutation + claims surfaces;
    // on the readonly runtime none of them is ever available — no capability
    // announcement, and the my-claims read axis is gated per-section below).
    // ABSENT declaration => `!p || false` === `!p` => byte-identical.
    hidden <-- progressive.map(p => !p || readonly),
    manageSection,
    jobsSection,
    claimsSection,
    explainSection,
  )

  // ------------------------------------------------------------------ manage

  /** Manage section: the explicit review buttons (top-level pinned
   *  canonical roots owned by the actor only) + the confirmation review
   *  list with the EXACT displayed claim revisions. The controls EXIST IN
   *  THE DOM only while the manage axis is available (a denied actor never
   *  sees a hidden placeholder control — e2e guarded phase 18). */
  private def manageSection: Div = div(
    cls := "m4-jobs-section m4-manage",
    dataAttr("data-region") := "manage",
    hidden <-- manageAvailable.map(!_),
    div(cls := "m4-jobs-heading", "Manage selected runs"),
    children <-- manageAvailable.map { available =>
      val controls: Seq[ChildNode.Base] =
        if !available then Nil
        else Seq[ChildNode.Base](manageControls, manageExcludedNotes, reviewList)
      controls
    },
  )

  /** The explicit review buttons (the review NEVER submits anything by
   *  itself — it only opens the confirmation list). */
  private def manageControls: Div = div(
    cls := "m4-manage-buttons",
    button(
      cls := "control m4-manage-review",
      dataAttr("data-action") := "manage-review-archive",
      ariaText("label") := "Review selected runs for archive",
      title := "Open the confirmation review list for archiving the selected top-level runs",
      disabled <-- manageEligible.map(_._1.isEmpty),
      "Review archive…",
      onClick --> ((_: dom.MouseEvent) => onReview(ManageAction.Archive)),
    ),
    button(
      cls := "control m4-manage-delete",
      dataAttr("data-action") := "manage-review-delete",
      ariaText("label") := "Review selected runs for delete",
      title := "Open the confirmation review list for deleting the selected top-level runs",
      disabled <-- manageEligible.map(_._1.isEmpty),
      "Review delete…",
      onClick --> ((_: dom.MouseEvent) => onReview(ManageAction.Delete)),
    ),
  )

  /** Honest exclusion notes (bounded): pins that are NOT eligible and why. */
  private def manageExcludedNotes: Div = div(
    cls := "m4-manage-excluded",
    dataAttr("data-indicator") := "manage-excluded",
    children <-- manageEligible.map { eligible =>
      val notes: Seq[ChildNode.Base] = eligible._2.map(note =>
        div(cls := "m4-manage-note", note))
      notes
    },
  )

  /** The explicit confirmation review: target ids + the EXACT captured
   *  displayed claim revisions, then Confirm / Cancel. Confirming submits
   *  ONE new explicit command (never a retry of anything). */
  private def reviewList: Div = div(
    cls := "m4-manage-review-list",
    dataAttr("data-region") := "m4-manage-review",
    hidden <-- review.signal.map(_.isEmpty),
    children <-- review.signal.map { rsOpt =>
      val nodes: Seq[ChildNode.Base] = rsOpt match
        case None => Nil
        case Some(rs) => reviewHeader(rs)
      nodes
    },
  )

  /** The review header: the target list (ids + the EXACT captured
   *  revisions) + the honest notes + Confirm / Cancel. Built as TYPED
   *  `Seq[ChildNode.Base]` concatenations (a List is never an element of
   *  the section Seq). */
  private def reviewHeader(rs: ReviewState): Seq[ChildNode.Base] =
    val action = ManageAction.wireKey(rs.action)
    val noteNodes: Seq[ChildNode.Base] =
      rs.notes.map(note => div(cls := "m4-manage-note", note))
    Seq[ChildNode.Base](
      div(cls := "m4-manage-review-heading",
        s"Confirm $action for ${rs.targets.length} target(s):"),
      ul(
        cls := "m4-manage-targets",
        rs.targets.map { t =>
          li(
            cls := "m4-manage-target",
            dataAttr("data-manage-target") := t.nodeId,
            dataAttr("data-conversation-id") := t.conversationId,
            dataAttr("data-observed-rev") := t.observedRev,
            span(cls := "m4-manage-target-id", t.conversationId),
            span(cls := "m4-manage-target-rev", s"revision ${t.observedRev}"),
          )
        },
      ),
    ) ++ noteNodes ++ Seq[ChildNode.Base](
      div(
        cls := "m4-manage-confirm-buttons",
        button(
          cls := "control m4-manage-confirm",
          dataAttr("data-action") := "manage-confirm",
          ariaText("label") := s"Confirm $action",
          title := s"Submit the confirmed $action batch (one explicit command)",
          s"Confirm $action",
          onClick --> ((_: dom.MouseEvent) => onConfirmReview()),
        ),
        button(
          cls := "control m4-manage-cancel",
          dataAttr("data-action") := "manage-cancel",
          ariaText("label") := "Cancel the management review",
          title := "Close the review without submitting",
          "Cancel",
          onClick --> ((_: dom.MouseEvent) => onCancelReview()),
        ),
      ),
    )

  // ------------------------------------------------------------------ jobs

  /** Tracked management batches: per-target results (outcome + revision +
   *  job state incl. queued / applied / uncertain / cancelled), the replay
   *  marker and the explicit re-review control on conflicts. Status polls
   *  are lookups only — nothing here ever replays a mutation. */
  private def jobsSection: Div = div(
    cls := "m4-jobs-section m4-jobs-list",
    dataAttr("data-region") := "jobs",
    hidden <-- manageAvailable.map(!_),
    div(cls := "m4-jobs-heading", "Management batches"),
    div(
      cls := "m4-jobs-status",
      dataAttr("data-indicator") := "m4-jobs-status",
      child.text <-- jobsState.map { s =>
        if s.jobs.isEmpty then "No management batch submitted."
        else s"${s.jobs.length} batch record(s)."
      },
    ),
    children <-- jobsState.map { s =>
      val records: Seq[ChildNode.Base] = s.jobs.reverse.map(jobRecord)
      records
    },
  )

  private def jobRecord(job: M4Jobs.JobRecord): Div =
    // Typed block val (the codebase discipline): the re-review control is
    // never an inline if/else collection argument.
    val rereview: Seq[ChildNode.Base] =
      if !job.hasConflict then Nil
      else Seq(div(
        cls := "m4-job-rereview",
        button(
          cls := "control m4-job-rereview-button",
          dataAttr("data-action") := "manage-rereview",
          ariaText("label") := "Re-review this batch with freshly captured revisions",
          title := "Open a fresh review with the current displayed revisions (an explicit re-pin; submitting is a NEW command)",
          "Re-review",
          onClick --> ((_: dom.MouseEvent) => onReReview(job)),
        ),
      ))
    div(
      cls := "m4-job",
      dataAttr("data-m4-job") := job.commandId,
      dataAttr("data-command-id") := job.commandId,
      dataAttr("data-manage-action") := ManageAction.wireKey(job.action),
      dataAttr("data-replayed") := (if job.replayed then "true" else "false"),
      div(
        cls := "m4-job-head",
        span(cls := "m4-job-action", ManageAction.wireKey(job.action)),
        span(cls := "m4-job-targets", s"${job.results.length} target(s)"),
        span(cls := "m4-job-replayed",
          if job.replayed then "replayed receipt" else ""),
        job.refusedCode.map(code =>
          span(cls := "m4-job-refused",
            s"refused: ${darkforest.wire.M4RejectionCode.wireKey(code)}")).toList,
      ),
      ul(
        cls := "m4-job-results",
        job.results.map { t =>
          li(
            cls := "m4-job-target",
            dataAttr("data-m4-job-target") := t.conversationId,
            dataAttr("data-conversation-id") := t.conversationId,
            dataAttr("data-observed-rev") := t.observedRev.getOrElse(""),
            dataAttr("data-outcome") := t.outcome.map(ManageOutcome.wireKey).getOrElse(""),
            dataAttr("data-revision") := t.revision.map(_.toString).getOrElse(""),
            dataAttr("data-job-state") := t.jobState.map(darkforest.core.ManageJobState.wireKey).getOrElse(""),
            span(cls := "m4-job-target-id", t.conversationId),
            span(cls := "m4-job-target-rev",
              "observed " + t.observedRev.getOrElse("none")),
            span(cls := "m4-job-target-outcome",
              t.outcome.map(ManageOutcome.wireKey).getOrElse("pending") +
                t.revision.map(v => s" (rev $v)").getOrElse("")),
            t.jobState.map { js =>
              span(cls := "m4-job-target-jobstate", darkforest.core.ManageJobState.wireKey(js))
            }.toList,
          )
        },
      ),
      rereview,
    )

  // ------------------------------------------------------------------ claims

  /** My claims (self-only, active + archived): explicit load, bounded
   *  keyset pages, and the explicit owner Release on ARCHIVED rows through
   *  the existing M1 claim path (proper receipt tracking). No history, no
   *  deleted disclosures, no other actors — the page is self-only by
   *  construction. RIDES THE READ AXIS: independent of the manage switch. */
  private def claimsSection: Div = div(
    cls := "m4-jobs-section m4-claims",
    dataAttr("data-region") := "claims",
    // M8 lane E (defense in depth under the panel-level gate): the my-claims
    // section is NEVER offered on a DECLARED read-only surface — its
    // load/next/prev buttons emit `m4.myClaims` (a protocol violation on the
    // readonly runtime: refused + CLOSED connection) and the archived-row
    // Release button is a claim mutation control. ABSENT declaration =>
    // `hidden = false` => byte-identical frozen section.
    hidden := readonly,
    div(cls := "m4-jobs-heading", "My claims"),
    div(
      cls := "m4-claims-controls",
      button(
        cls := "control m4-claims-load",
        dataAttr("data-action") := "my-claims",
        ariaText("label") := "Load my claims",
        title := "Load your own active and archived claims (self-only page)",
        "My claims",
        onClick --> ((_: dom.MouseEvent) => onLoadClaims()),
      ),
      button(
        cls := "control m4-claims-prev",
        dataAttr("data-action") := "my-claims-prev",
        ariaText("label") := "Previous claims page",
        title := "Back one received page (keyset pages are never re-requested backwards)",
        disabled <-- jobsState.map(s => s.claims.pos <= 0),
        "Previous",
        onClick --> ((_: dom.MouseEvent) => onClaimsPrev()),
      ),
      button(
        cls := "control m4-claims-more",
        dataAttr("data-action") := "my-claims-more",
        ariaText("label") := "Next claims page",
        title := "Load the next keyset page (cursor = last delivered conversation id)",
        disabled <-- jobsState.map(s => !s.claims.hasMore || s.claims.loading),
        "Next page",
        onClick --> ((_: dom.MouseEvent) => onClaimsMore()),
      ),
    ),
    div(
      cls := "m4-claims-status",
      dataAttr("data-indicator") := "m4-claims-status",
      child.text <-- jobsState.map { s =>
        if s.claims.loading then "Loading…"
        else if s.claims.pages.isEmpty then "No claims page loaded."
        else s"Page ${s.claims.pos + 1} of ${s.claims.pages.length}."
      },
    ),
    children <-- jobsState.map { s =>
      val pageNodes: Seq[ChildNode.Base] =
        s.claims.pages.drop(s.claims.pos).headOption match
          case None => Nil
          case Some(page) => Seq(claimList(page))
      pageNodes
    },
  )

  /** One received claim page: bounded rows with the stable selectors and
   *  the explicit owner Release on ARCHIVED rows ONLY. */
  private def claimList(page: M4Jobs.ClaimsPage): Div = div(
    cls := "m4-claim-list",
    page.rows.map { row =>
      // Typed block val: the release button exists ONLY on archived rows.
      val releaseBtn: Seq[ChildNode.Base] =
        if row.state != darkforest.core.MyClaimState.Archived then Nil
        else Seq(button(
          cls := "control m4-claim-release",
          dataAttr("data-action") := "claim-release",
          ariaText("label") := s"Release your archived claim on ${row.conversationId}",
          title := "Explicitly release your archived claim (the existing claim path; receipt-tracked)",
          disabled <-- releasePending.map(_.contains(row.conversationId)),
          "Release",
          onClick --> ((_: dom.MouseEvent) => onReleaseArchived(row)),
        ))
      li(
        cls := "m4-claim",
        dataAttr("data-m4-claim") := row.conversationId,
        dataAttr("data-conversation-id") := row.conversationId,
        dataAttr("data-workspace") := row.workspace,
        dataAttr("data-claim-rev") := row.claimRev.toString,
        dataAttr("data-claim-state") := darkforest.core.MyClaimState.wireKey(row.state),
        span(cls := "m4-claim-id", row.conversationId),
        span(cls := "m4-claim-workspace", row.workspace),
        span(cls := "m4-claim-rev", s"rev ${row.claimRev}"),
        span(cls := "m4-claim-state",
          darkforest.core.MyClaimState.wireKey(row.state)),
        releaseBtn,
      )
    },
  )

  // ------------------------------------------------------------------ explain

  /** Explanation section: visible ONLY while `explainEnabled` (unconfigured
   *  = hidden). Bounded safe text only: status / refusal / report summary +
   *  warnings + evidence (opaque seq + bounded excerpt) — never raw data,
   *  never an automatic external call (the request is explicit). */
  private def explainSection: Div = div(
    cls := "m4-jobs-section m4-explain",
    dataAttr("data-region") := "explain",
    hidden <-- explainAvailable.map(!_),
    div(cls := "m4-jobs-heading", "Explanation"),
    div(
      cls := "m4-explain-status",
      dataAttr("data-indicator") := "m4-explain-status",
      child.text <-- jobsState.map { s =>
        s.explain match
          case None => "No explanation requested. Use Explain on an eligible failed or tool-error history row."
          case Some(e) =>
            e.outcome match
              case Some(M4ExplainOutcome.Unavailable) => "The explanation command is not available."
              case _ => e.refusal match
                case Some(r) => s"Refused: ${darkforest.core.management.ExplanationRefusal.wireKey(r)}"
                case None => e.state match
                  case Some(st) =>
                    darkforest.core.management.ExplanationState.wireKey(st) +
                      (if e.report.isDefined then " — report ready" else "")
                  case None => "requested"
      },
    ),
    children <-- jobsState.map { s =>
      val nodes: Seq[ChildNode.Base] = s.explain match
        case None => Nil
        case Some(e) => reportNodes(e)
      nodes
    },
  )

  /** Bounded SAFE report rendering: summary + capped warnings + capped
   *  evidence (plain escaped text children; never innerHTML, never a raw
   *  dump, never evidence beyond the closed bounds). Every optional block
   *  is a TYPED `Seq[ChildNode.Base]` block val (never an inline if/else
   *  collection argument). */
  private def reportNodes(e: M4Jobs.ExplainRecord): Seq[ChildNode.Base] =
    e.report match
      case None => Nil
      case Some(report) =>
        val summary: Seq[ChildNode.Base] = Seq(
          div(cls := "m4-explain-summary", dataAttr("data-explain-report") := "summary",
            bounded(report.summary)),
        )
        val warningItems: Seq[ChildNode.Base] =
          report.warnings.zipWithIndex.take(M4JobsScreen.MaxWarningsShown)
            .map { case (w, i) =>
              li(cls := "m4-explain-warning", dataAttr("data-explain-warning") := i.toString,
                bounded(w))
            }
        val warningMore: Seq[ChildNode.Base] =
          if report.warnings.length > M4JobsScreen.MaxWarningsShown then
            Seq(div(cls := "m4-explain-more",
              s"${report.warnings.length - M4JobsScreen.MaxWarningsShown} more warning(s) not shown."))
          else Nil
        val warningBlock: Seq[ChildNode.Base] =
          if warningItems.isEmpty then Nil
          else Seq(div(cls := "m4-explain-warnings",
            div(cls := "m4-explain-warnings-heading", "Warnings"),
            ul(cls := "m4-explain-warning-list", warningItems),
            warningMore))
        val evidenceItems: Seq[ChildNode.Base] =
          report.evidence.zipWithIndex.take(M4JobsScreen.MaxEvidenceShown)
            .map { case (item, _) =>
              li(cls := "m4-explain-evidence",
                dataAttr("data-explain-evidence") := item.eventSeq,
                dataAttr("data-event-seq") := item.eventSeq,
                s"event ${item.eventSeq}: ${bounded(item.excerpt)}")
            }
        val evidenceMore: Seq[ChildNode.Base] =
          if report.evidence.length > M4JobsScreen.MaxEvidenceShown then
            Seq(div(cls := "m4-explain-more",
              s"${report.evidence.length - M4JobsScreen.MaxEvidenceShown} more evidence item(s) not shown."))
          else Nil
        val evidenceBlock: Seq[ChildNode.Base] =
          if evidenceItems.isEmpty then Nil
          else Seq(div(cls := "m4-explain-evidence-block",
            div(cls := "m4-explain-evidence-heading", "Evidence"),
            ul(cls := "m4-explain-evidence-list", evidenceItems),
            evidenceMore))
        Seq(
          div(cls := "m4-explain-report",
            div(cls := "m4-explain-report-heading", "Report"),
            summary,
            warningBlock,
            evidenceBlock,
          ),
        )

  /** Bounded safe display text: collapse control characters, cap length. */
  private def bounded(s: String): String =
    val cleaned = s.filterNot(c => c < ' ' && c != '\n' && c != '\t')
    if cleaned.length <= M4JobsScreen.MaxReportItemChars then cleaned
    else cleaned.take(M4JobsScreen.MaxReportItemChars) + "…"

object M4JobsPanel:

  /** One reviewed management target: the pinned canonical conversation and
   *  the EXACT displayed claim revision captured at review time. */
  final case class ReviewTarget(
      nodeId: String,
      conversationId: String,
      observedRev: String,
      owner: Option[String],
  )

  /** The open confirmation review: the chosen action, the exact target
   *  list (ids + displayed revisions) and the honest exclusion notes. */
  final case class ReviewState(
      action: ManageAction,
      targets: List[ReviewTarget],
      notes: List[String],
  )