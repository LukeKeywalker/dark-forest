# M5 demo-creator design addendum — [M5-DEMO-CREATOR-20261224-0859]

> **DEFINITIVE SUPERSEDING DESIGN ADDENDUM.** New explicit user decisions
> (ID `[M5-DEMO-CREATOR-20261224-0859]`, recorded 2026-12-24 ~08:00 UTC)
> **supersede prior design defaults** wherever they conflict.
> **Status: FINAL (A11 closeout, 2026-12-24 11:21 UTC — supersedes A10;
> full history in §5 + ledger):** repository synthetic release **PASSED**
> (F13→F14→F15 checkpoint chain, ONE summary.json `19fd5f0210ae936a`,
> 10:23:18–11:14:33 UTC); M5 overall **BLOCKED / NOT ACCEPTED**; Abacus
> deployment **NO-GO** (no smoke; no operational change; no
> live/cutover/deploy trials; no publishing; chain ends with NO successor).
> K creator-claim landed (K2 184/184), L demo picker landed (L3 77/77),
> M STATIC drafts only (M2 stopped), P2 plant 26/26 GREEN, E6/J10 130/130
> (SEPARATE rehearsals, not part of the five gates), N remains **BLOCKED
> (required, not waived)** — integrated agent-canvas purely synthetic,
> **not actual/waived**; **NO status claims Agent Canvas enforcement
> delivered**; demo opt-in is **NOT authentication**. **M5 NOT accepted,
> NOT deployed.** Worker IDs recorded in the ledger identity table (all
> direct children of M5, Qwen4 High). Older results recorded anywhere in
> M5 are **historical only** and do NOT constitute acceptance of these
> decisions; the fresh affected isolated gates were revalidated via the
> F13→F14→F15 chain and the separate E6/J10 rehearsals — **no proof of
> real Canvas**. Authoritative decision: top of [m5.md](m5.md).
>
> **Base plan files: A6 preservation SUPERSEDED for targeted paragraphs by
> A7.** Per the original (A6) instruction the plan files were preserved
> unedited; **A7 [M5-CANVAS-OWNER-20261224-0901] — authorized by the later
> explicit current-design request — makes targeted edits ONLY** to the
> impacted paragraphs of `docs/dark-forest-rewrite.md` (§3 creation default
> + enforcement limit; §7 open decisions) and the relevant obsolete lines of
> `docs/dark-forest-e2e.md` (accepted plant; direct Canvas evidence limit).
> Everything unrelated is preserved. **Historical supersession note:** A7
> explicitly supersedes the A6 decision-2 scope statement that direct Canvas
> edits are outside Dark Forest checks and unresolved; A6 decisions 1 and 2
> are otherwise KEPT (see §2b).
>
> This file + the cross-link in `docs/milestones/m5.md` (ledger, worker A)
> are the recorded design surfaces.

## 1. Decision 1 — External IdP DEFERRED; isolated mock demo identity only

Verbatim-in-meaning record of the user decision:

- **External IdP DEFERRED for now.** An explicit **isolated mock demo only**.
- **Per-tab `sessionStorage` "Demo account"** — a **Laminar dropdown** with
  **predefined names/roles**.
- **Switching clears/disposes** the view, commands and subscriptions, then
  **reload/rebind**.
- **Server-recognized predefined identities/grants** — **no client
  role/actor trust** anywhere.
- **Tests:** concurrent two tabs two users, and switching.
- This is **NOT authentication**.
- **Private deployment stays fail-closed; NO picker fallback.**

## 2. Decision 2 — Exclusive claim on the first visible confirmed conversation

Verbatim-in-meaning record of the user decision:

- The **first visible confirmed** new Dark Forest conversation is **ALWAYS
  exclusively claimed by the original requesting actor** — incl.
  **retries / reconciliation / delayed completion**, **regardless of worker**.
- **Teammates with read can view**; **nonowner writes denied**.
- **Claims held until explicit owner release, even across restart**;
  **no reclaim after release by replay**.
- **No retroactive changes** to preexisting/imported state or normal rules;
  **no claims on pending/failed**.
- **Atomic projection/journal & revision and audit once.**
- ~~**Direct Canvas edits are OUTSIDE Dark Forest checks and unresolved** —
  **no permission to change** them.~~ **(SUPERSEDED by A7
  [M5-CANVAS-OWNER-20261224-0901] — Canvas-side ownership enforcement is
  now REQUIRED; see §2b. Historical A6 scope statement preserved as
  superseded.)**
- **Revalidate affected acceptance gates incl. actual full release; rehearse
  rollback.**
- **No live actions / authorization / smoke.** The **existing M5 chain ends
  here.**

## 2b. NEW binding decision [M5-CANVAS-OWNER-20261224-0901] — Canvas-side ownership enforcement (A7, 2026-12-24 ~08:02 UTC)

**A6 decisions 1 and 2 are KEPT** (decision 1: dCFO-style tab-scoped demo
picker only — external IdP deferred, NOT real authentication, private
deployment fail-closed with no picker fallback; decision 2: automatic
exclusive claim by the original creator on first confirmed visible new
creation, revision 1, no retroactive or reacquire replay). **NEW binding
decision — verbatim-in-meaning:**

- Ownership **MUST ALSO be enforced INSIDE Agent Canvas itself**, using the
  **SAME authoritative claim as Dark Forest**.
- Server-side normal permissions **AND** the current individual owner for:
  direct API/transport writes, message sends/edits, interrupt/resume, queued
  jobs/retries.
- **Non-owner Canvas UI read-only**; authorized teammate viewing intact.
- **Individual server-resolved actor required** — no shared service
  credential, no client-provided label.
- **Race-safe fencing through execution**; recheck grants/session and claim
  revision incl. release/reclaim; **no stale sessions/replays**.
- **Explicit release only. No operational change.**
- **This decision is CLOSED; actual enforcement is REQUIRED, not optional.**

**BLOCKED (required, not waived).** Coordinator workspace inspection: there
is **no actual Agent Canvas source/direct server/UI or submodule** — only
Dark Forest host clients and server adapters/test doubles — and **no
approved per-user Canvas identity binding**. Required before unblocking:
isolated genuine Agent Canvas source + sanctioned user mapping +
cross-product direct-path integration + two-user direct
write/view/denial/revocation/session/race/retry evidence. **Mock tests do
NOT satisfy.** A dedicated **N** workstream will independently inspect and
specify/test the isolated contract.

**(A8 update):** N = `ec04ddbe-e2f1-59c7-a5a6-326dec65a1af`,
`integrations/agent-canvas/` isolated reference only. [M5-CANVAS-REF-
20261224-0905] OpenHands Agent Server 1.69.0 read-only four authorized
files; **N disclosed additional api.py wiring grep and dist-info version
listing outside assigned scope; coordinator informed user, closed further
external access**; no runtime imports, code execution/changes or live
requests. N2 58 mock tests (failures preserved), N3 static fixes; N4
`m5-N4-20261224T084509Z` first two attempts failed then **89/89**
(08:45:21), isolated fake DB-API only. Owner REQUIRED: server-bound
individual generation + finite expiry, membership + conversation locks and
revision, normal Canvas operation authorizer additionally required (default
deny), fenced cooperative synchronous effect under lock, limited
process-local fail-closed replay fences. **NOT integrated.** Actual
enforcement REQUIRED/BLOCKED: no genuine isolated source, sanctioned
binding, operation auth wiring, real Canvas transport/UI checks, real PG
proof for this adapter or durable fence sink. Direct-path two-user evidence
required; mock does NOT count.

**(A9 update):** N's external interface scope exception disclosure
**remains**. The integrated agent-canvas adapter is **purely synthetic —
not actual, not waived**. **NO proof of Agent Canvas enforcement** exists
yet; deployment stays NO-GO until the §2b evidence set is met on genuine
isolated source.

**(A11 closeout):** N blockers remain; enforcement **NOT delivered**;
NO-GO stands.

## 3. Impacted plan sections (A6 read-only listing; A7 targeted edits landed ~08:02 UTC)

### `docs/dark-forest-rewrite.md`

- **§3 Algebra boundaries → "Adding conversations and the Canvas boundary"**
  (the "§3 Adding conversations" section; subsection at line 124 as of this
  recording): conversation creation/confirmation now carries the decision-2
  exclusive-claim semantics (original requesting actor; incl. retries /
  reconciliation / delayed completion; no claims on pending/failed).
- **§3 Algebra boundaries → "Claim policy and PostgreSQL implementation"**
  (subsection at line 101): claim holder = original requesting actor; claim
  held until explicit owner release across restart; no reclaim by replay;
  atomic projection/journal & revision, audit once; server-recognized
  identities only (decision 1: no client role/actor trust).
- **§7 Data migration and Abacus deployment → "Decisions still open before
  rollout"** (§7 at line 192; open-decisions paragraph at ~line 204):
  - "Which identity provider supplies individual users and workspace
    grants?" → **resolved for demo scope by decision 1**: IdP deferred;
    isolated mock demo only; NOT authentication; private deployment stays
    fail-closed with no picker fallback.
  - "Should a newly planted conversation be immediately claimed by its
    creator?" → **resolved by decision 2**: the first visible confirmed
    conversation is ALWAYS exclusively claimed by the original requesting
    actor (scope: new conversations; no retroactive changes).
  - "Can Canvas enforce the same owner check on direct edits?" → **resolved
    by A7 [M5-CANVAS-OWNER-20261224-0901] (CLOSED): YES, REQUIRED** —
    enforcement inside Agent Canvas itself using the same authoritative
    claim (§2b); **BLOCKED (required, not waived)** pending the genuine
    source/N workstream. (Supersedes the A6 "still UNRESOLVED / outside
    Dark Forest checks" record, preserved as historical.)

### `docs/dark-forest-e2e.md`

- **§Functional cases** (line 26): the claim-bearing cases `claim-race`
  (line 30), `claim-lifetime` (line 31), `stale-owner` (line 32) and `plant`
  (line 33) must be **revalidated against decision 2** (exclusive claim by
  the original requesting actor incl. delayed completion; pending items
  cannot be claimed; claim persists until explicit release; foreign release
  and non-owner actions denied; read allowed). New decision-1 surfaces
  (two-tab two-user concurrency, account switching, no client trust) are new
  test surfaces coordinated by **M** after contracts land.
- **§Harness lifecycle** (line 18): boot currently starts "the fake identity
  provider" — demo mode must use the isolated predefined mock identities
  (decision 1), while the private path stays fail-closed (no picker
  fallback).
- **§Reload, migration and deployment** (line 51): the migration case
  (line 54) "After a new claim, demonstrate recovery without losing it or
  resending an external action" is revalidated under decision 2 (claim held
  across restart; no reclaim by replay; imported/preexisting state untouched
  retroactively); **rollback rehearsal** and **acceptance-gate
  revalidation incl. actual full release** are required by decision 2.
- **§Entry points** (line 5): per-case entry points (`./verify e2e --case …`)
  are where new isolated demo/claim cases register when M lands the surfaces.
- **A7 targeted edits landed (~08:02 UTC):** e2e §Functional cases `plant`
  acceptance now includes the auto-exclusive-claim revision-1 evidence
  (decision 2, retained); the e2e header now records the evidence limit —
  fake Canvas stub evidence does NOT satisfy the Canvas-side ownership
  enforcement evidence (BLOCKED, N workstream). A7 authorizes these
  targeted edits; everything else in the plan files is preserved.

## 4. Delegated work and final status

- **K (new)** — `03a16290-ada6-5e1f-85e6-8d329652c32e` (stores/core/laws):
  confirmed creation atomically initializes owner = original requester
  rev 1; ONE audit confirmed 0→1 + journal create same owner/rev
  transition/head bump; no interim unclaimed, synthetic claim receipt,
  pending/failed/import retroactive change, replay reclamation or worker
  attribution. **K2 `m4-M5-K2-r1` 08:16:02–08:18:35 UTC: 184/184** (9 fresh
  XML reports); M3 laws seven named per interpreter seed 20250103, 30
  passes 0 discards each. K2/L3 XML + manifests independently checked.
- **L (new)** — `dfc33796-552e-5b6c-9d63-c4725c8437e4`: opt-in isolated
  loopback demo + UI/copy. **L2 r1–7 FAILED (retained):** incl. compile +
  WS prefix-stripping bug; extra temporary raw-response diagnostic tests
  during r4–7 unsatisfactory (401 refusal, no credential-echo evidence; no
  logs to inspect) — removed, redaction strengthened. **L3
  `m4-M5-L3-r1` 08:39:05–08:40:26 UTC: fresh 77/77** (34 new demo + 43
  private); Laminar per-tab dropdown with placeholder + current-account
  bar; authorized synthetic grants via server allowlist + opaque memory
  binding; teardown→clear→reload; no normal/private fallback; private
  gateway/IdP deferred.
- **M (new)** — `3e0647d9-8deb-53a5-ae60-c9ef3b1b7d2f`: e2e **STATIC drafts
  only**; M2 stopped reporting, execution_status error by 09:00; draft
  preserved; no checkout ownership or acceptance. **PENDING.**
- **N (new)** — `ec04ddbe-e2f1-59c7-a5a6-326dec65a1af` (§2b A8 update):
  **BLOCKED (required, not waived)**.
- **P (new)** — `7db3add8-8f8d-57ac-8e57-b0b74313b291`: e2e integration +
  actual guarded tests on stable copy; inventory v5 12 cases/221 required
  (plant 26, demo 17). P1 (A8, history): exclusive owner of the running
  guarded e2e; two demo failures retained; `m4-gate-M5-P1-demo-r3`
  08:56:26–08:57:08 **17/17**; plant r1 FAILED (lock-barrier interference,
  retained); plant r1 `distinctWaitersSeen=3` legitimate M4 worker; r2
  green but baseline/timeout not rigorous (retained). **A9: P2 plant
  GREEN** `m4-gate-M5-P2-plant-r1` 09:05:26–09:07:10 UTC **26/26**, no
  weakened fallback (same one stable baseline over two reads + exactly two
  new creators all Lock/advisory, `wireFreeSeen=0`,
  owner1→release2→replay unchanged→teammate3, crash one effect; M4
  nonowner zero jobs; coverage v5 12/221 case-scoped). **P disclosure:**
  transient /tmp attestation script earlier (reported; do not revisit);
  P2 inline only. **Release chain PASSED (A11): F13→14→15 one summary.json
  `19fd5f0210ae936a`; e2e slice v5 12 cases / 221 requirements (220
  distinct), demo 17, plant 26.**
- K and L assignments as A6 (IDs now recorded).
- **Existing lines continue** (unchanged scope): **C** recovery update
  (C5/C6 green — ledger A8), **D** private regression review, **H**
  migration (**H6 safety supervision A10** — orphan cleanup attested, NOT
  acceptance), **E** image (**E6 GREEN** — rebuild done), **J** stack
  (**J10 130/130** — rehearsal done; historical 113 retained; does NOT
  cover live gateway/identity/persistent deployment; **J11–13**
  post-verification sole manifest delta `abacus/rollback.md` clarified —
  tested original `3b6d1c90ea24f51d…`, current `77aa8ae9cbcf6893…` NOT
  tested, no executable changes; 491/491 stable), **F** independent
  release (**F8 FAILED/INCOMPLETE** retained, NOT counted; **F13→F14→F15
  PASSED** — one summary.json `19fd5f0210ae936a`), **G** independent
  review DONE (read-only): **supports guarded release + NO-GO**.
- **J5 note:** J5 (isolated foreground owner) **had a failure**; evidence
  retained; constraint standing: **NEVER touch active inputs, `target/` or
  other paths** in connection with it.

## 5. Evidence timeline (A11 gives the final isolated result)

All previously recorded green results remain valid history but are superseded
as acceptance evidence for THIS addendum; revalidation is required:
A2 fixture 51/51 ×2 + byte-determinism; B3 offline 26/26 + transform 10/10;
C4 32/32 (`m5-migration-20261224T072905Z-3163137`; H3/C3/H4 failures
retained + tabulated); D3 r5 37/37 + D4 r2 43/43; E3 r2 + E4 r1/r2 identical
image `5210461d…3d4279`; F3 51/51 validator + 33/33 preservation. None of
these exercised the decision-1 mock demo identity or the decision-2
exclusive-claim rules as specified here.

**A8 additions (historical only — NOT acceptance):** K2 184/184
(`m4-M5-K2-r1`, 08:16:02–08:18:35 UTC); L3 77/77 (`m4-M5-L3-r1`,
08:39:05–08:40:26 UTC); E5 `m5-image-e5-r1/r2` identical untagged
`sha256:e0bcfdcb323fdab099a10ed629297b4d1eb5280775e49c89b27dd6dfc4cc682b`;
J third `m5-stack-e5-r2-20261224-080538-3409505-e2f34c64` PASS 113/113
(first two failures retained); F4 historical guard env 13/13 (pre-K/L pin
107/1857 needs update); C5 green + C6 `./verify migration`
independently 32/32 (ledger A8 entry). **N4 89/89 is isolated fake DB-API
only — does NOT satisfy the decision-2/A7 evidence requirements.**

**A9 additions (historical only — NOT acceptance):** P2 plant 26/26
(`m4-gate-M5-P2-plant-r1`, 09:05:26–09:07:10 UTC; no weakened fallback);
F6 validator 51→55 + guards 24/24 + post-K/L pin 111 suites 1897 tests
server444 (preflight real-1 infinite relative dirname loop STOPPED
coordinator pidfd TERM 09:16:58 after ~7 min, NOT fail-closed exit —
retained); F7 controls 35/35 r3 after 28/35 twice + absolute/relative
89/89 reruns; E6 `m5-image-e6-r1/r2` GREEN (manifests 406; 73 context
objects byte-identical; 38 jars + four assets incl private entry, no demo
marker; untagged `sha256:54c2b01fb6c3a8289635505c0cd5542b55fc7b8f3aee9a4b60b944026ab25314`);
J10 `m5-stack-e6-r2-20261224-092542-89299-eeb52ef4` PASS 130/130
(historical 113 + 17 private-demo refusal checks retained; teardown 6/6
empty scoped filters; synthetic secrets disposed; `rollback.md` updated);
F8 `./verify release` STARTED 09:27:23 UTC (record STARTED/PENDING only).
**NO proof of Agent Canvas enforcement.**

**A10 additions (historical only — NOT acceptance):** F8 FAILED/
INCOMPLETE (guards 55 + 89, laws 111/1897, Stainless 48 uncached, mutants
3/3, e2e 12/221 v5, reload 10/10 all green — then worker session error at
the observed ~1800s ceiling ~09:57:23 while scaling; release + scale-run
wrappers both lost; NO final summary; migration NOT run — **not reusable**);
H6 safety supervision (`m5-H6-20261224T100043Z-425439/`; first
attestation 10:01:06 FAILED retained; second 10:01:45 verified orphaned
pair + tracked fixture ownership; pidfd natural exit 10:16:07 ZERO
signals; exactly one guard stop; container/volume gone 10:16:09);
F9/F10/F11 checkpoint-design drafts (defects corrected before launch);
F12 landed ~10:22 (`verify`, `tools/release/{run,checkpoint.py,README.md}`;
controls 35/35 r4, guards 30/30, synthetic 75/75/0 ×2 + mock rc0; earlier
failures retained; NOT product evidence); **F13 ACTIVE** — fresh
`m5-release-20261224T102318Z-606696/` begun 10:23:18 UTC (record START
ONLY; do not inspect; pending final report).

**A11 closeout (final — historical only; authoritative decision at top of
ledger):** F13→F14→F15 checkpoint chain PASSED (ONE summary.json
`19fd5f0210ae936a`, 10:23:18–11:14:33 UTC, 51m15s; rc75 PENDING 10:33:59
+ 10:49:20, then rc0 FINAL; seals `1345ede926eaa1d7…`/`ae0981918f783260…`
issued→consumed in order; F8 incomplete retained, NO F8 result counted);
laws 111 suites / 1897 tests (444 server) zero failed/errors/skips,
Stainless 48/48 uncached, mutants 3/3; e2e v5 12 cases / 221 requirements
(220 distinct), demo 17, plant 26; reload c1…10; scale 79/79 (100000/
1000000 nodes; 1000000/1030010 events; 2×600s); migration 32/32 + runtime
143/143, same 70 explained differences as C6 (**not zero parity
differences**); six manifests identical (492 entries, `53c101bbd6536d72…`);
E6 & J10 130/130 SEPARATE (not part of the five gates); G independent
review supports guarded release + NO-GO; J11–13 rollback.md delta
clarified (491/491 stable); F13 dotfile + G2 disclosures retained.
**Final: release PASSED; M5 BLOCKED / NOT ACCEPTED; deployment NO-GO.**

## 6. Standing constraints (carried + added by this addendum)

- **No live actions, no live authorization, no smoke.** No staging, no
  builds/tests in the recording round, no other edits, no logs, no
  credentials.
- **Private deployment remains fail-closed; no picker fallback** (decision 1).
- **Canvas-side ownership enforcement: REQUIRED (CLOSED, not optional) per
  A7 [M5-CANVAS-OWNER-20261224-0901]; BLOCKED (required, not waived) pending
  the §2b evidence set (N workstream); mock tests do not satisfy; no
  operational change.** (Supersedes the A6 "outside Dark Forest checks,
  unresolved; no permission to change" constraint, preserved as historical.)
- **The existing M5 chain ends here; NO successor ever; live cutover/smoke
  not authorized.**
- **Deployment NO-GO (A9):** actual genuine Canvas mandatory integration
  missing — source, authorized individual identity mapping, durable sink,
  native permission + direct two-user operations/race tests real PG
  adapter. No smoke/cutover. No successor. No staging.
- **Release-process limits (A10):** F8 incomplete — NOT reusable; NO reuse
  of it in F13. F13 default `./verify release` remains single foreground;
  alternative explicit finite foreground checkpoint mode
  `./verify release --checkpoint` then fixed `./verify release --continue
  <basename> <sha256>` TWICE (same one fresh id; section1 laws; section2
  e2e + reload; section3 scale + migration + final all-five validator
  recheck; rc75 intermediates PENDING/not green; externally checked
  seals/one-use claims, ≤15min gaps, 2h total, unchanged manifests/guards;
  no budget/skip/reorder relaxation). No smoke; no operational change;
  no successor.
- **A11 closeout constraints:** no hidden skip; no
  live/cutover/deploy/smoke/production trials; no publishing; intended
  chain ends with NO successor. **No status claims Agent Canvas
  enforcement delivered.** Demo opt-in is **NOT authentication**.
  Recovery semantics: pre-write quiesce/switch-back and post-write
  PG-authoritative recovery are distinct — **NO stale SQLite after
  writes**. Reproducibility: never re-use seals/run names; fresh
  checkout-local guards; `./verify release --checkpoint` + two
  `./verify release --continue <basename> <sha256>` → rc75 twice then
  rc0; NOT automatic; no smoke.
- Ledger: `docs/milestones/m5.md` (worker A) carries the cross-link +
  progress; this addendum file is the definitive design record for
  [M5-DEMO-CREATOR-20261224-0859].
