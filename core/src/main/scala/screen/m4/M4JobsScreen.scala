package darkforest.screen.m4

/**
 * Closed M4 jobs screen vocabulary and display bounds
 * (browser/m4-jobs.md — M4-K1). Same discipline as [[M4Screen]]: every case
 * has an exhaustive translation in the browser (`M4JobsPanel` / `M4Jobs`), so
 * adding a case fails the build instead of being ignored. Pure: no DOM, no
 * wire, no I/O — JVM + JS shared sources.
 *
 * The M4 jobs surface is the management / explanation / my-claims UI riding
 * the ONE `m2:m3:m4:` socket (wire/m4-contract.md). This file owns the CLOSED
 * presentation vocabulary (sections, announcement kinds) and the client-side
 * display bounds (bounded jobs list, bounded claim page stack, bounded poll
 * cadence/count, bounded report rendering). The wire and core bounds stay the
 * server-enforced source of truth; the client bounds here are strictly
 * tighter or equal — never wider.
 */
object M4JobsScreen:

  /** CLOSED section vocabulary of the M4 jobs surface (DOM `data-region`
   *  values under `[data-region="m4-jobs"]`). */
  enum Section:
    case Manage, Jobs, Claims, Explain

  val SectionOrder: List[Section] =
    List(Section.Manage, Section.Jobs, Section.Claims, Section.Explain)

  def sectionWireKey(s: Section): String = s match
    case Section.Manage  => "manage"
    case Section.Jobs    => "jobs"
    case Section.Claims  => "claims"
    case Section.Explain => "explain"

  def sectionFromWireKey(s: String): Option[Section] =
    SectionOrder.find(sectionWireKey(_) == s)

  /** CLOSED announcement kinds of the M4 jobs notice area (role=status;
   *  separate from the M4 controls notice area — browser/m4-controls.md §3
   *  kinds stay frozen, the jobs surface never displaces them). */
  enum Notice:
    case Manage, Jobs, Claims, Explain

  val NoticeOrder: List[Notice] =
    List(Notice.Manage, Notice.Jobs, Notice.Claims, Notice.Explain)

  def noticeKey(n: Notice): String = n match
    case Notice.Manage  => "manage"
    case Notice.Jobs    => "jobs"
    case Notice.Claims  => "claims"
    case Notice.Explain => "explain"

  def noticeFromWireKey(s: String): Option[Notice] =
    NoticeOrder.find(noticeKey(_) == s)

  // ---------------------------------------------------------------- bounds
  // Client-side DISPLAY bounds only. The wire bounds (M4Protocol.Limits) and
  // the core algebra bounds stay the enforcement source; these never exceed
  // them.

  /** Bounded shown management job records (oldest evicted first). */
  val MaxJobsShown: Int = 8

  /** Maximum simultaneously OUTSTANDING (unsettled) management batches the
   *  client tracks — the server counts at most `M4Session.MaxInFlightCommands`
   *  (4) outstanding M4 commands per connection and the tracked explanation
   *  takes one slot, so the manage side stays at 3 (polling lookups are
   *  transient and settle immediately). */
  val MaxActiveJobs: Int = 3

  /** Claim page size requested per `m4.myClaims` (wire bound 1..100; the
   *  client page stays comfortably bounded). */
  val ClaimPageLimit: Int = 50

  /** Bounded received claim page stack for back/forward navigation
   *  (keyset pages are never re-requested backwards). */
  val MaxClaimsPages: Int = 8

  /** Bounded status-poll cadence (ms) — the ONE poll timer exists only while
   *  a tracked command is non-terminal. */
  val StatusPollMillis: Int = 2000

  /** Bounded poll COUNT per tracked command: after the cap the client stops
   *  polling and shows the last known state honestly (never an infinite
   *  timer, never a mutation replay). */
  val MaxStatusPolls: Int = 45

  /** Bounded report rendering: warnings and evidence items shown per report
   *  (the wire caps the payload; the DOM stays a bounded list). */
  val MaxWarningsShown: Int = 32
  val MaxEvidenceShown: Int = 16

  /** Per-item display text cap for report rendering (bounded safe text; the
   *  wire bounds are the payload truth). */
  val MaxReportItemChars: Int = 2048

  /** Validate a claim page limit against the wire bound (1..100). */
  def claimLimitValid(limit: Int): Boolean = limit >= 1 && limit <= 100
