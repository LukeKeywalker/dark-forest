# M2 plan — hierarchical 1D forest index with multiresolution aggregates

**STATUS: PLAN ONLY — REVIEWED by the coordinator (rev3 artifact, SHA256
`954fa4a2…`) and accepted as the REQUIRED PRE-M3 PLAN ARTIFACT ONLY — no
index implementation, no benchmark result, no M2 acceptance, no M3 launch.
M2 is NOT ACCEPTED; no M3.**
Nothing below claims accepted behavior; every "current behavior" statement is
implemented/published behavior pending M2 acceptance. No implementation is
authorized or committed. Governing directives, handoff criteria, and slot
chronology live in the ledger (`docs/milestones/m2.md` §A.1–A.6); originals +
hashes under `target/verification/m2-E-plan-1212/`.

This plan designs ONE candidate structure (a per-parent B+ tree of child
subtree handles over the DFS row sequence) plus the multiresolution range
algebra, authorization, invalidation, recovery, laws, and benchmark plan that
an implementer would need. It is a prerequisite artifact: the 1D index PLAN
must be written AND reviewed before M3.

---

## 1. Published algebra the index must preserve

Implemented behavior, source-cited. The index may compute these FASTER; never
DIFFERENTLY. Two implementations share the algebra, not the code:
`core/…/WindowEngine.scala` is the REFERENCE interpreter (memory);
`postgres/…/PgStore.scala` implements SEPARATE SQL logic (parity via laws and
differential testing; mirrored conventions only). Laws (`ReadConformance`,
10 named rules) hold against both interpreters (m2-reads.md A1.8 measured).

### 1.1 Order

- Roots: birth DESC, tie node id ASC. Children: severity DESC, birth ASC, tie
  node id ASC. (ReadPolicy — total deterministic order; tuple comparisons,
  never string/label comparisons.)
- Flattened DFS key: `(root_sort_key ASC, root_id ASC, path ASC)`,
  `root_sort_key = -birth`; path = pad9 rank segments (`f"$rank%09d"`);
  depth-1 segment has NO leading dot (a leading `.` sorts before `0` —
  laws-found bug, pinned).
- Grave virtual key (PgStore.scala ~557–590, read): virtual path =
  `padRank(slot)` when the parent's path is empty (ROOT parent — no leading
  dot), else `parentPath + "." + padRank(slot)`, with the marker **`.:`**
  appended (`virtPath + ".:"`, PgStore.scala:581–582; the marker is dot-then-
  colon — NOT `:.`). It beats every digit and can never collide (child paths
  contain no `:`). Grave trust scope: own + root conversations (V4).
- Keyset paging: ROW-VALUE comparisons drive `idx_node_flat_window`
  (m2-reads.md A0.3; measured Index Scan ~2.4/20 ms, A1.8).

### 1.2 Window shape (WindowEngine.planRegular, read)

```
rank    = known-node ? rankNode(n)
        : grave      ? graveRank(g)
        : unknown    ? 0            -- never-seen anchor: deterministic start
center  = rank + anchorOffset       -- offset applies in EVERY case,
                                       including no-anchor (center = offset)
lo      = max(0, center - before)
hi      = min(totalRows, center + after + 1)
rows    = [lo, hi)                  -- HALF-OPEN integer rank range
```

Untrusted anchors NEVER disclose rank: window-start shape (trust-based, not
eligibility-based; planHash excludes the anchor). Legitimately filtered/folded
anchors keep neighbor semantics. Budgets: page ≤ 500 (validated ≤ 499 + 1);
non-primary side shrinks first; direction After/Before honoured.

### 1.3 Eligibility

ROW iff: chainVisible (node or ANY ancestor hidden ⇒ out) AND depth in range
AND not foldedOut (no ancestor in request.folds) AND matchesPredicates
(AND-combined over `{Failed, Unclaimed, Growing, Settled, Archived}`; root
status/archived mirrored LIVE from conversations; Run shape static). PG-side
adds workspace scope + grants + LIVE `path_ids` ancestry walk. Predicates do
NOT cascade — a predicate-mismatching node is not a ROW but its descendants
are checked independently (hidden/fold DO cascade).

**V5 (read in full):** `darkforest_conversations_hidden_trg` repairs the
affected region TRANSACTIONALLY on real hidden flips (scoped deterministic
locks; `chain_hidden` top-down; `vdc`/`latest_activity` bottom-up; live
resolvedHidden; correct BEFORE any rebuild; write-side only). `/` delimiter
refused at store + storage boundary (`node_id` only). Memory computes
aggregates live per read.

### 1.4 Aggregates

- `vdc` = authorized VISIBLE descendant count (hidden-aware; NOT fold/
  predicate filtered — view-independent); `latestActivity` = max source_time
  (0 = none). Stored `node_flat.vdc`/`latest_activity`; V5-kept correct.
- Wire: `clampToInt` (Int.MaxValue) — the ONLY saturation, at the wire edge.
  The EXISTING WindowEngine spans/vdc are **Int** (read-side); the PROPOSED
  index counts are 64-bit with **checked-add** — on overflow, fall back
  (recompute/fail closed), never silent saturation.
- M2PatchOp (actual enum): `Upsert / Remove / Claim / Reorder / Fold /
  Summary(nodeId, runs, activity) / NewRoots(count)`. Summary is a PER-NODE
  op; the aggregate band is ROOT-ONLY today. Page summaries are internal
  index structures — sending one as a node op would require a NEW wire
  contract; never today.

### 1.5 Bounds (verified current)

M2Protocol.Limits: MaxWindowRows 499, MaxFolds 64, MaxDepth 64, MaxCursor 512,
MaxNodesPerPart 128, MaxPatchOps 256, MaxHistoryLimit 200. M2Session:
MaxWindowReadRows 500, GeometryBudgetBytes 200 KiB, MaxOverscanRows 32,
ScreenRows 32, MaxPatchBytes 256 KiB (>256 ops or >256 KiB ⇒
`reset{oversize}`, never truncate). ReadPolicy: MaxPageLimit 500,
MaxAnchorOffset 1,000,000 (arithmetic overflow-free). Overscan:
`max(0, min(32, floor((500 − (before+after+1))/2)))` per side; extended read
≤ 500 rows, one REPEATABLE READ snapshot; head captured with the page.
Zoom stages: Aggregate / Compact / Full with hysteresis (M2Screen:
CompactToAggregateBelow 0.22, AggregateToCompactAbove 0.28).

---

## 2. The candidate: per-parent B+ trees of child subtree handles

ONE consistent representation:

- **Every parent keeps a B+ tree over its IMMEDIATE CHILD SUBTREE HANDLES**
  (fanout bound B ≈ 128, mirroring MaxNodesPerPart — a structural bound,
  tunable). A **sentinel-forest root group** holds the handles of all root
  nodes (root order: birth DESC, id ASC — immutable birth ⇒ stable root
  positions under child churn; 1M roots ⇒ a few page levels).
- **Page ordering is by ACTUAL TUPLE COMPARISONS** — root handles compared
  with `rootBefore` semantics (birth DESC, id ASC), child handles with
  `childBefore` semantics (severity DESC, birth ASC, id ASC). NOT by first
  IDs, NOT by DFS labels: labels are derived and churn; the ordering predicate
  is the published total order.
- **Slot semantics**: each handle slot contributes `ownEligible(row) ⊕
  orderedChildSummary`. **Fold zeroes the CHILD contribution only — the
  folded node's OWN row REMAINS if eligible**; **hidden zeroes own AND
  children**. Visibility/fold state is read at the boundary, so a flip
  updates the boundary slot + ancestor weights, not the whole subtree.
- **Stable links**: node_id → handle, handle → parent page. Identity is the
  node id; positions are derived. No materialized paths in the index — no
  relabel storms (pad9 labels in `node_flat` remain a storage concern,
  decoupled).
- **Split/merge**: a page exceeding B handles splits (bounded split rule:
  median handle by page order); **the page summary is recomputed ONCE per
  split/merge** (from the children's stored summaries — §3), and the
  separator handle updates. Laminar invariant: pages are disjoint or nested.

### 2.1 Operations and costs (explicit; no undefined O(log_B))

Descent for rank/select: **prefix weight search across pages** — at each
handle, if residual == 0 and the handle's own row is eligible, RETURN the own
row; otherwise SUBTRACT the own eligible contribution (0 when the own row is
ineligible) and descend into the child group with the adjusted residual.
Across pages: locate the child whose cumulative weight contains the residual
rank, then apply the rule at that handle.

| Operation | Cost |
|---|---|
| rank(n) / select(i) / prefix descent | Σ over depth of `log_B(degree + 1)` page probes — each probe is that ANCESTOR's B+ tree page (O(B) recombine: cumulative weights + position within page); the cost runs through the ancestor B+ trees, not just a depth count |
| window page fetch (w ≤ 500 rows) | descent + O(B) leaf recombine per page visited |
| insert / delete handle | leaf O(B) recombine + the ANCESTOR B+ tree path: each affected ancestor page recombines (O(B)) and may split/merge — per affected ancestor page, not a single depth count |
| boundary visibility/fold flip | per affected ancestor: boundary slot + weight delta in each ancestor's B+ tree (counts invertible, §3.2) |
| internal page updates / deletions | **can cost the affected subtree** (an internal handle change may require recombining summaries up the affected subtree — honest bound, not O(depth) in all cases) |

Scale honesty: a 30,009-handle sibling group spans ⌈log_B(30009)⌉ = 3 page
levels at B = 128 (128² = 16,384 < 30,009 ≤ 128³) — NO claim of "≈2 levels"
and NO exact B^k-rows claim; the bound is the depth-sum above with O(B)
page recombine. **Rank inverse holds ONLY for eligible rows** (D16):
`select(rank(n)) = n` for eligible n; `rank(select(i)) = i` for eligible row
indices i. Ineligible rows have no rank (they are not rows).

---

## 3. Multiresolution range summaries — the monoid

### 3.1 Half-open integer rank ranges

A summary covers a range `[lo, hi)` of **integer DFS row ranks** (half-open;
the endpoint hi is EXCLUDED). Adjacency: `left.hi == right.lo`. The RIGHT
range OWNS the seam at hi (the boundary rank belongs to the right range).
Ranges are NOT compared by node IDs — IDs are labels; the monoid is over
rank intervals.

`S([lo,hi)) = (firstId, lastId, span, activityMax, buckets)` where firstId /
lastId are the IDs at ranks lo and hi−1 (valid-range metadata, stored
SEPARATELY from the algebra — §3.3), span = eligible row count, activityMax =
max source_time (0 = none sentinel), buckets = disjoint per-status counts
(summing to span).

### 3.2 Monoid laws (exact)

- **Identity**: the EMPTY range — span 0, activityMax 0, no first/last. Empty
  is the identity; first/last exist only for NONEMPTY ranges.
- **Combine** (concatenation of adjacent ranges, `left.hi == right.lo`):
  span and buckets ADD; activityMax = max; firstId from the left, lastId from
  the right — when one side is EMPTY (identity), take the nonempty side's
  first/last. **Associative** under concatenation (any grouping of adjacent
  ranges yields the same summary).
- **Invertibility**: counts (span, buckets) are
  **invertible** — `new = old ± delta` with the delta known from the stored
  pre-state; no recompute needed for counts. **activityMax is monoid-only:
  NON-invertible** — deletion of the range holding the max requires recompute
  **from child summaries (including ties — several children may share the
  max)**; when the node's OWN event time decreases/disappears, the own
  contribution comes **from the source** (`node_events`), not from a delta.
- **PROPOSED index counts are 64-bit with CHECKED add — on overflow, fall
  back (recompute/fail closed), never silent saturation.** The EXISTING
  WindowEngine spans/vdc are Int (read-side); the only wire saturation
  remains `clampToInt`.

### 3.3 Coarsen/finer consistency (law D15)

For every handle: `span = own + Σ children spans`; `activityMax = max(own,
children)`; first/last = subtree edges. Refining a range into its children's
ranges and recombining yields the IDENTICAL summary — coarsening is a
homomorphism. Page summaries are recomputed once per split/merge from stored
child summaries (§2); boundary clipping: a request range cutting mid-page
takes whole interior pages + leaf-descends the two edge ranges; the seam rule
(§3.1) prevents double-counting.

### 3.4 Zoom levels and the wire contract

Level k groups B^k-order handles; every level carries S. **Today the
aggregate band is ROOT-ONLY** (Summary is a per-node op); page summaries are
INTERNAL. Emitting a multi-root page summary on the wire would be a NEW
contract — a future option requiring its own review, NEVER today. Distant
jumps land at page granularity, then refine.

### 3.5 Bounded caching — stamp-only authorization REJECTED

A cache/validation key of planHash alone is INSUFFICIENT (planHash excludes
the anchor and carries no epoch/head). The key MUST be: **exact canonical
filter/plan** (the canonical request form, not a hash stand-in) ⊕ **current
authorization/visibility epoch** ⊕ **snapshot head** ⊕ **actor/scope**. On
ANY uncertainty — including hide/grant changes that were never journaled —
fall back (recompute or keyset), never serve a stale-stamped weight. Derived
per-view weights live in a bounded LRU over that key; sparse/unmaterialized
views: on-demand combine over affected ranges (cost = affected pages × O(B)
recombine) or keyset fallback — explicit, never unbounded materialization.

---

## 4. Hand-worked example (all arithmetic shown; state resets explicit)

### 4.1 Setup

Forest `main`; predicate **P = {Archived}** (only archived nodes are ROWs).
Roots (birth): R1=100, R2=90, R3=80 → root order R1, R2, R3 (tuple
comparison: birth DESC).

```
R1 (conv archived=TRUE  → ROW)
├─ X1 (archived=TRUE   → ROW)
└─ X2 (archived=FALSE  → NOT a row — predicate-mismatching PARENT)
   └─ X2a (archived=TRUE → ROW — matching descendant under the mismatching parent)
R2 (conv archived=FALSE → NOT a row — predicate-mismatching ROOT)
├─ Y1 (archived=TRUE   → ROW)
└─ Y2 (archived=FALSE  → NOT a row)
R3 (conv archived=TRUE → ROW)
├─ Z1 (Growing + archived=TRUE, birth 3, activity 500 → ROW)
└─ Z2 (Growing + archived=TRUE, birth 8, activity 300 → ROW)
```

Child order is severity DESC, birth ASC, id ASC ⇒ Z1 (birth 3) before Z2
(birth 8). **archived is a SEPARATE boolean, not a status**; status buckets
are disjoint (Growing / Failed / Settled) — all example Z rows are status
Growing + archived TRUE. No folds. **Rows (DFS): R1, X1, X2a, Y1, R3, Z1,
Z2** — 7 rows, ranks 0–6. Spans (own-inclusive): span(R1)=3 (R1+X1+X2a),
span(X2)=1 (X2a only — X2 own ineligible), span(R2)=1 (Y1 only), span(R3)=3
(own 1 + Z1 + Z2); total 3+1+3 = 7 ✓.

### 4.2 Rank, level by level (correct rule: ALL preceding subtree weights)

rank(X2a): ancestors R1 (own 1) + X2 (own 0, ineligible); at R1's level,
siblings before X2: X1 → span 1; at X2's level: none. rank = 1+0+1+0 = **2** ✓.

**Rank defect — identified and NOW CORRECTED in WindowEngine:** rank(R3)
correct = span(R1) + span(R2) = 3 + 1 = **4** ✓ (rows before R3: R1, X1,
X2a, Y1). The "sum only ELIGIBLE sibling spans" rule gives 3 — R2 is
ineligible but contains eligible row Y1. The `WindowEngine.spansBeforeSiblings`
ROOT-branch `eligible(r)` filter (child branch does not filter) was a
PRE-correction defect, identified in review and now corrected in
WindowEngine (A's integrated rank fix; memory regressions passed). **PG-side
verification and the D3 differential pin are FUTURE verification —
outstanding.** The index implements the CORRECT rule (sums ALL preceding
subtree weights including ineligible parents).

### 4.3 Fold / unfold

Fold X2: X2's CHILD contribution → 0 (the folded node's OWN row REMAINS if
eligible — here X2 is predicate-ineligible anyway, own = 0); rows become
R1, X1, Y1, R3, Z1, Z2 (6). rank(Y1) = R1 own 1 + span(X1) 1 + 0 + 0 =
**2** ✓. Unfold: X2a returns at rank 2. Fold changes ONLY view weights;
stored vdc/latestActivity do NOT move (D7).

### 4.4 Insert before an anchored ID — then RESET STATE

Insert root R0 (birth 110 — newest ⇒ FIRST in root order; archived=TRUE).
Anchored ID X1 keeps identity; its rank moves 1 → 2. Index effect: handle
insert in the sentinel root group + O(depth) weight deltas; no relabeling.

**STATE RESET** (explicit): the next example returns to the §4.1 state (no
R0), because inserting R0 changes every root-relative rank. (In the
post-R0 state, the §4.6 ranks below would all shift by +1 — stated, not
computed.)

### 4.5 Real split with ≥3 handles (2 children do NOT exceed B=2)

In the §4.1 state, R3 has TWO direct children (Z1, Z2) — that does NOT
exceed B=2. Demonstrate an actual split: **insert Z3** (Growing +
archived=TRUE, birth 5, activity 800) into R3. R3's child group now has
THREE handles; child order (severity equal, birth ASC): Z1 (3), Z3 (5),
Z2 (8). 3 > B=2 ⇒ split:

```
R3 child B+ tree:  root page
                   ├─ page P1: [Z1, Z3]   S1 = (first Z1, last Z3, span 2, maxAct 800, status buckets {Growing:2, Failed:0, Settled:0})
                   └─ page P2: [Z2]       S2 = (first Z2, last Z2, span 1, maxAct 300, status buckets {Growing:1, Failed:0, Settled:0})
```

(all Z rows: archived=TRUE — a separate boolean, not a bucket)

Recombination check: S1 ∘ S2 (adjacent, left.hi == right.lo) = the
CHILDREN-only summary: span 3, maxAct max(800, 300) = 800, first Z1, last
Z2. This is NOT R3's own-inclusive summary: after Z3, R3 has weight 4 (own
1 + children 3), FIRST = R3, LAST = Z2, maxAct 800 (R3 own activity 0);
R3's summary = own ⊕ children summary (§2 slot semantics). Ranges — LOCAL
child-slot ranks: P1 [0,2), P2 [2,3), seam at 2 owned by the RIGHT page;
R3 subtree GLOBAL rank range [4,8) (rows R3, Z1, Z3, Z2 at global ranks
4–7); child GLOBAL ranges: P1 [5,7), P2 [7,8). Split recomputed each page
summary ONCE (from the handles' stored summaries).

**STATE RESET** to the §4.1 forest (no R0, no Z3) for §4.6.

### 4.6 Distant skip / select (post-reset §4.1 state)

Request: anchor=None, `anchorOffset=5`, before=0, after=2. Per §1.2: center =
0 + 5 = 5; lo = max(0, 5−0) = 5; hi = min(7, 5+2+1) = min(7, 8) = 7; rows
[5,7) = Z1, Z2; hasMoreAfter = (7 < 7) = false. Descent for rank 5: sentinel
root group cumulative weights R1(3), R2(1) → 4 < 5; +R3(3) crosses into R3
at residual 5−4 = 1; R3's own row is eligible ⇒ subtract own (1) ⇒ residual
0 ⇒ child group first handle Z1 (rank 5) ✓. O(Σ log_B) probes — no forest
pass. Scale contrast: N=100,000, offset 99,000 ⇒ same depth-sum bound vs
today's O(N) countEligible pass.

### 4.7 Numeric bucket/max example (concrete — SPLIT state of §4.5, with Z3)

S1 = (first Z1, last Z3, span 2, activityMax 800, status buckets
{Growing:2, Failed:0, Settled:0}); S2 = (first Z2, last Z2, span 1,
activityMax 300, status buckets {Growing:1, Failed:0, Settled:0}). Combine
(adjacent): span 2+1 = 3; activityMax max(800, 300) = 800; buckets
{Growing:3, Failed:0, Settled:0}; first Z1, last Z2 — the CHILDREN-only
summary (R3 own-inclusive: span 4, first R3, last Z2, maxAct 800). Now
DELETE Z3 (the max-activity handle, 800): counts are invertible — children
span 3→2 (buckets {Growing:2}), R3 weight 4→3 — BUT activityMax CANNOT be
derived by subtraction: recompute from child summaries max(500 [Z1's
source], 300 [Z2's source]) = 500 — or, if the node's OWN event time had
merely DECREASED, the own contribution is re-read from `node_events`
(source), not delta'd.

### 4.8 Wide counts / overflow / LOD checks (done)

30,009 siblings ⇒ ⌈log_128⌉ = 3 page levels (128² = 16,384 < 30,009); pad9
width 999,999,999 ≫ 30,009; proposed index counts 64-bit checked-add
(overflow ⇒ fallback; existing WindowEngine spans/vdc are Int); wire
clampToInt only; anchorOffset ≤ 1e6; budgets ≤ 499+1; overscan keeps
extended read ≤ 500. LOD boundaries: page summaries align with seams;
Summary (per-node, root-only band) vs card ops (Upsert) — NewRoots hint is a
separate mechanism (§7.2). All within §1.5 bounds ✓.

---

## 5. Naive independent reference

The reference is an INDEPENDENT naive path (no shared code, no hidden
positions): flatten → filter → window, modelling the published shape exactly:

```text
naiveWindow(request, state, actor):
  rows = dfsFlatten(state.nodes[state.forests[request.forest]])
              .filter(n -> eligibleLive(n, request, actor))
         -- grants AND ancestor visibility checked BEFORE ranking
         -- (chainVisible: a hidden ancestor removes the subtree's rows)

  -- AUTHORIZATION FIRST: unknown OR untrusted anchors NORMALIZE TO
  -- NO-ANCHOR (the offset still applies) — never a rank of hidden input,
  -- never a position disclosure
  effectiveAnchor =
    case request.anchor of
      None                       -> None     -- no anchor
      Some(id) | isUnknown(id)   -> None     -- normalize to no-anchor
      Some(id) | isUntrusted(id) -> None     -- normalize to no-anchor
      Some(id)                   -> Some(id) -- trusted: proceed

  -- trusted anchor rank/slot (NEVER a rank of hidden input):
  rank =
    case effectiveAnchor of
      None                                 -> 0
      Some(id) | eligible(id)              -> rankOfNode(id)             -- eligible anchor: its DFS rank
      Some(id) | notEligibleOrRemoved(id)  -> precedingEligibleCount(id) -- trusted but not a row
              --   (predicate/folded out, or removed grave): slot by COUNTING
              --   PRECEDING ELIGIBLE ROWS in DFS order — removed graves use
              --   the `.:` grave slot; the hidden input itself is never ranked
      -- Aggregate zoom stage: select ELIGIBLE ROOTS ONLY; a trusted RUN
      --   anchor is mapped to its ROOT BEFORE rank computation.

  center = rank + request.anchorOffset      -- offset applies even with NO anchor
  (before, after) = budgets(request)         -- ≤500 page; non-primary side
                                             --   shrinks first; direction honoured
  lo = max(0, center - before)
  hi = min(rows.size, center + after + 1)
  page = rows[lo .. hi)                      -- HALF-OPEN rank range

  -- anchorNeighbor: EXACT published tie/edge rules (WindowEngine.planRegular):
  --   None when anchorHit or no effective anchor.
  --   Anchor present AND eligible but outside the slice:
  --     rank < lo -> row at lo-1 (nearest LEFT slice edge)
  --     else      -> row at hi (first row after the slice); when hi == totalRows
  --                  (out of range) -> row at hi-1 (last row of the slice)
  --   Anchor not a row (filtered/folded/removed — hidden/untrusted are already
  --   normalized to no-anchor above):
  --     preceding preferred -> row at rank-1; else (rank == 0) -> row at rank.
  --   (Aggregate stage mirrors the same rules over eligible roots.)
  anchorNeighbor = publishedNeighborRule(effectiveAnchor, page, lo, hi, rows)

  return WindowPage(
    rows           = page,
    lo             = lo, hi = hi,
    hasMoreBefore  = lo > 0,
    hasMoreAfter   = hi < rows.size,
    anchorHit      = effectiveAnchor in page,
    anchorNeighbor = anchorNeighbor,
    topRoot        = newest visible root,    -- grants folded, hidden excluded
    head           = snapshotHead(state))

  -- Aggregate zoom stage: render ELIGIBLE-ROOT summaries ONLY (root-only
  --   band); Compact/Full render rows/cards. Stage switches use M2Screen
  --   hysteresis.
```

`naiveRollup(range)`: fold `rowSummary` over ranks in DFS order — O(range),
obviously correct.

- **rank/select inverse (eligible rows only)**: ∀ eligible n:
  select(rank(n)) = n; ∀ eligible row index i: rank(select(i)) = i.
- **Differential**: naive reference vs index vs WindowEngine vs PgStore —
  identical pages (lo/hi/rows/flags), ranks, summaries for every sampled
  (request, state).
- **Security noninterference (projection form)**: actor A's served view is
  the projection of shared state EXCLUDING actor B's private mutations —
  invariant under B-only scope changes — EXCEPT public head/coverage
  metadata (global by design). Pins: no owner/rev disclosure (resolve
  Unavailable carries none); untrusted anchors never disclose rank;
  byte-identical windows for A when only B-scope grants change; **a root
  inaccessible TO A never hints FOR A** (§7.2).

---

## 6. Stable ID anchors under churn (condensed)

Identity = node_id; position = derived; graves = positional memory.

- **Insertion**: validated parent (grave invariant "missing parent ⇒ whole
  subtree missing" depends on it); handle insert + O(depth) ancestor-path
  cascade — O(depth) counts AFFECTED ANCESTORS, not page cost; each
  ancestor page's recombine/split cost is per §2.1; anchor identity stable,
  rank moves legitimately (§4.4).
- **Stable viewport on insert**: preserve the anchor ID + screen offset (the
  view follows the ANCHOR, not the rank); if the anchor is lost, fall back to
  the deterministic neighbor (anchorNeighbor rule); untrusted ⇒ window-start
  fallback; restore via the current camera/rebase.
- **Deletion (graves)**: subtree removed; `node_graves` positional memory
  (trust scope own + root, V4); graveRank reconstruction + defensive degrade
  to root-level key; `.:` virtual key ordering incl. the ROOT-parent no-
  leading-dot case (pinned). Count deltas invertible; activityMax per §3.2.
- **Fold/unfold**: per-view only (§4.3); stored aggregates untouched (D7).
- **Claim/hide/severity/birth churn**: claim affects owner predicates + badge
  patches (sole authority: conversations claim_rev); conversation hide —
  rows go dark live (path_ids walk) AND V5 repairs aggregates transactionally;
  severity/birth edits reorder handles (tuple comparison) + path deltas.
- **Drift detection**: bounded random spot-checks (anchor ranks vs keyset-
  derived ranks); mismatch ⇒ fail closed to keyset (§9), never serve suspect
  data.

---

## 7. Access safety and invalidation

### 7.1 Access safety (condensed; V5-corrected)

- Gravity: §6 graves; untrusted/never-was ⇒ window-start — never a guessed
  position. History cursors bound to `(forest, node, limit)` scope key;
  `CursorScopeMismatch` ⇒ slot reset; cursor ≤ 512.
- Revocations: scope revalidated on ACTUAL current grants (lost workspace
  revokes; a TRANSIENT read failure never revokes — pinned). Revocation
  bumps the auth epoch ⇒ old-epoch weights unusable ⇒ recompute-or-fallback;
  never serve stale-epoch weights.
- Inaccessible ancestors: live path_ids walk + V5 transactional aggregate
  repair. Summaries never cross an authorization seam: buckets/counts cover
  the AUTHORIZED visible range only; an inaccessible ancestor contributes 0.

### 7.2 Current conservative fast path (implemented — described, not changed)

- **Timer-driven projection tick** (`projectionTickMs`): every session with a
  live baseline re-reads + diffs WITHOUT any head/coverage change (the store
  carries no clock). **Time ticks fire even on unchanged head.**
- **Singleflight coalescing** for identical in-flight live-refresh window
  reads.
- **Journal wake as HINT only** (pg_notify + poll); readers re-read
  coverage/head in a fresh consistent snapshot; sequence is never a watermark.
- **NewRoots is probe-based, NOT notify-based**: a bounded newest-AUTHORIZED-
  root probe (roots-only, newest-first, immutable birth/id) AFTER the window
  read, with a head-consistency gate — probe head ≠ window head ⇒ DELAYED
  (no hint, no absorption, never a wrong/double count); high-water never
  regresses; pre-existing offscreen roots never announced; deleting the
  newest root cannot produce a hint; rescan idempotent; in-page new roots
  ride their upsert. **A root inaccessible TO A never hints FOR A** —
  the probe stays inside the actor's authorized scope. This path is
  independent of journal NOTIFY.

### 7.3 Future INDEX-interval routing (SEPARATE — not implemented)

This section describes FUTURE index-interval routing only — it is NOT the
present M2 journal-targeted invalidation effort (the directive's NOW item;
current conservative path = §7.2; ledger directive). The two must not be
conflated.

- **A changed head is EXPECTED** (normal operation). The skip question is
  whether the change affects the watch — not whether the head moved.
- **Events map to DFS intervals**, but skip is NOT mere intersection:
  - **positional shifts BEFORE the visible range** matter: an edit landing
    before a watch's window shifts its rank window (ranks move even when
    content ranges are disjoint) — the watch's [lo,hi) must be re-based;
  - **dependencies beyond intersection**: topRoot, page-edge neighbor flags,
    aggregate-band summaries, NewRoots hint state — a disjoint edit can still
    invalidate these;
  - view (folds/predicates) and auth-epoch changes always invalidate;
  - **fallback on uncertainty/gaps**: any gap, unknown epoch, mismatched
    head, or interval-computation uncertainty ⇒ current path (§7.2), never a
    guessed skip.
- **Coverage/continuity proof uses CONTIGUOUS `commit_head`, NOT seq** (seq
  is BIGSERIAL paging; commit_head is the unique-index-backed coverage
  watermark).
- **Journal ≠ patch ops**: journal rows are DB facts; patches are the wire
  projection with coalescing. Invalidation derives from journal.
- **Gaps require resync/reset**: a journal coverage gap ⇒ BOTH slots reset
  with reason **`journalGap`** (`M2ResetReason.JournalGap`; M2CoreBridge:
  "send `m2.reset` with reason `journalGap` and resnapshot (never partial)";
  M2Session: covers failure / empty coverage after pruning reset both slots
  with `journalGap`) — not "continue with a full re-read".
- **Convergence + continuity, NOT identical patch sequences**: coalescing
  makes sequences legitimately differ; require eventual convergence (same
  final state) + continuity (no lost/gapped change — every change delivered
  or superseded by a state-carrying update).
- **Parity prerequisite**: fresh authorized differential parity — two users
  on disjoint ranges + concurrent updates — BEFORE any skip is enabled;
  measure avoided reads/read waits, latency, stream correctness. Benefit for
  the open p95 pains is a MEASUREMENT question — no assumed win.

---

## 8. Atomicity, epochs, recovery

### 8.1 Atomicity

One head increment per transaction (journal row's `commit_head` bridges the
increment). Index maintenance rides the SAME transaction (V5 trigger is the
production precedent: scoped locks, deterministic order, same-transaction
repair). Split/merge recompute happens inside the editing transaction.

### 8.2 Epochs

Weight-cache/validation key (§3.5): exact canonical filter/plan ⊕ auth/
visibility epoch ⊕ snapshot head ⊕ actor/scope. Weights valid ONLY within
their epoch; epoch bump ⇒ recompute-or-fallback. Coverage proofs use
contiguous commit_head; pre-V3 rows (commit_head NULL) never cover; unknown
epoch ⇒ FULL rebuild, never partial.

### 8.3 Recovery — today's journal is INSUFFICIENT for full replay (honest)

The journal carries conversation/op/rev/owner/commit_head — NOT node
topology, fold state, or visibility history. **NO replay of an incomplete
journal** — a gap is healed by REBUILD FROM SOURCE, never by replaying a
partial log:

1. **Snapshot R**: consistent projection snapshot at head H (REPEATABLE
   READ).
2. **Shadow build**: build the index alongside the live keyset path.
3. **Race-free enable**: serve the shadow only after a consistent watermark
   ≥ H is observed AND the tail is provably complete (no partial-event
   visibility); the enable journal proof verifies the EXPECTED changed
   `commit_head` (the head advanced as expected during the build) with
   UNCHANGED authorization (auth epoch stable) — the proof NEVER bypasses
   policy (all authorization checks still run); OR on any gap:
   **recompute/rebuild from source** (`nodes`/`conversations`/`node_events`
   are the TRUTH; `node_flat` is DERIVED, not source of truth; the projection
   rebuild path regenerates `node_flat` + index state).
4. **Drift validation**: shadow vs live-path comparison (pages/ranks/
   summaries) MUST be zero-divergence before cutover.
5. **Atomic cutover**: watermark/epoch-gated single state flip.
6. **Corruption/failure tests**: injected partial writes, crash between head
   commit and index update, corrupted page — DETECTED by drift validation,
   resolved by fallback, never served.
7. **Rollback = FLAG to the prior keyset path — NEVER DROP**: the keyset
   path is preserved; rollback flips the serving flag back; dropping the
   index structure is not the rollback mechanism (and `node_flat` remains
   DERIVED from the source tables regardless).
8. **No production/live traffic**: shadow and drift validation run on
   SYNTHETIC fixtures only; no unapproved live rollout — every phase behind
   a coordinator grant.

---

## 9. Laws (separate additive rule set; published 10 NOT modified)

`ReadConformance.ruleSet` (10 keys) stays untouched. Index laws (e.g.
`IndexConformance`), additive:

- **D1 order parity** — index pages == reference pages, same order.
- **D2 eligibility parity** — membership identical under hidden/fold/
  predicate/depth/scope/grant combos (live path_ids + V5 semantics).
- **D3 span/rank parity — INCLUDING the §4.2 case**: the index sums ALL
  preceding subtree weights (incl. ineligible parents); the WindowEngine
  root-level `eligible` filter was a PRE-correction defect, identified in
  review and NOW CORRECTED in WindowEngine (A's integrated fix; memory
  regressions passed); the D3 differential pin and PG-side verification are
  FUTURE verification — outstanding.
- **D4 select parity** (eligible indices only). **D5 budget parity** (shrink/
  direction rules). **D6 neighbor parity** (anchorHit/anchorNeighbor).
- **D7 aggregate parity** — vdc/latestActivity identical; fold/predicate
  changes do NOT move them.
- **D8 grave parity** — graveRank == `.:` virtual-key ordering; root-parent
  no-leading-dot case pinned.
- **D9 topRoot parity** (grants folded, hidden excluded). **D10 hasMore
  parity** (lo/hi vs total rows).
- **D11 patch CONVERGENCE + CONTINUITY** (NOT byte-identical sequences under
  coalescing).
- **D12 epoch safety** — no weight outside its epoch; revocation/epoch bump
  ⇒ recompute-or-fallback (incl. unjournaled hide/grant ⇒ fallback).
- **D13 idempotent recovery** — shadow-tail/rebuild applied twice ⇒ identical
  state; NO incomplete-journal replay.
- **D14 overflow safety** — proposed index counts 64-bit CHECKED-add
  (overflow ⇒ fallback, never silent saturation); existing WindowEngine
  spans/vdc are Int; wire clamp only; bounds of §1.5/§3.2.
- **D15 coarsen/finer consistency** (§3.3) — refine-then-recombine == coarse.
- **D16 rank/select inverse — ELIGIBLE ROWS ONLY** (§2.1).
- **D17 security noninterference (projection form)** — A's view invariant
  under B-only mutations EXCEPT public head metadata; no owner/rev or rank
  disclosure; a root inaccessible TO A never hints FOR A.
- **D18 journalGap reset pin** — coverage gap ⇒ BOTH slots reset with reason
  `journalGap`, resnapshot, never partial.

Testing: randomized forest editor (add/remove/fold/claim/hide/severity/birth)
over small (exhaustive-ish) and fixture-scale (sampled) forests; randomized
requests (anchor taxonomy incl. untrusted/never-was/grave/filtered, offsets
incl. no-anchor offset, both budgets/directions, folds, predicates, scopes,
actors, all three zoom stages); FOUR-WAY differential (naive / index /
WindowEngine / PgStore) with minimal-counterexample shrinking; concurrency
scenario (two users, disjoint ranges, concurrent updates); every
uncertainty/gap path pins the fallback.

---

## 10. Rollout, shadow, fallback

- **Phase 0 (prerequisite)**: laws + differential (§9) vs WindowEngine +
  naive reference. Gate: D1–D18 green. No production change.
- **Phase 1 (shadow, synthetic only)**: build alongside `node_flat`;
  read-only comparison on synthetic fixture traffic; divergence MUST be 0;
  measure rank/jump/subscribe deltas vs keyset. Gate: zero divergence +
  measured benefit (or an honest "no benefit" report).
- **Phase 2 (served behind a flag)**: index-served reads; **fallback =
  keyset path, preserved forever**; ANY divergence/uncertainty ⇒ automatic
  flag rollback to keyset (§8.3.7 — never DROP) + resync/reset (`journalGap`
  where applicable); fallback events measured and reported, never silent.
- **Coordinator review gates between every phase**; implementation grants
  only after review. No unapproved live rollout.

---

## 11. Benchmark plan (M2 gates inclusive; config-accurate)

**Fixtures: SYNTHETIC ONLY — no production data.** Scale fixtures + laws-
scale random forests.

**M2 phases — exact (tools/scale/contract.md, read-only):**

| profile | workload | hold per phase | acceptance |
|---|---|---|---|
| `full` (default) | 100,000 seed nodes + 1,000,000 seeded events; 10x repeat adds 900,000 ADDITIONAL offscreen roots (1,000,000 total); 50/s paced live ingest | **600 s (10 min) each phase** | **YES** |
| `--quick` | identical data profile | **120 s** | **NO — NON-ACCEPTANCE in every artifact** |

- **Sockets (config-accurate)**: **20 HEALTHY TOTAL = 2 mounted real browsers
  (ana viewer + ben badge-target) + 1 warm-subscribe sampler + 1 dedicated
  claim socket + 16 other authenticated load sockets**; the deliberate
  **stalled reader is IN ADDITION** to the 20. Validation socket runs the
  five window checks BEFORE the clock.
- **Memory budgets (config-accurate)**: outstanding ≤ **1 MiB** per socket
  (queued/in-flight application data incl. reserve); browser retained scene
  cache ≤ **32 MiB**; base-vs-10x bounded comparison: bytes-per-window /
  retained / outstanding ≤ base × **1.25** growth factor AND within absolute
  budgets.
- Limits: PG `--memory 1g --cpus 1.0` no swap; host ≥ 1.5x memory; ≥ 16 GiB
  free-disk guard; watchdog +1620 s; foreground deadline with post-hold
  reserve; overscan per §1.5; per-socket ACK accounting.
- Budgets (M2 gates): subscribe p95 ≤ 500 ms; **commit-badge p95 ≤ 250 ms —
  claim commit → visible badge (a SEND→VISIBLE proxy, conservative command
  ts)**; first geometry ≤ 256 KiB (engine estimate bound 200 KiB); window
  detail ≤ 4 MiB; ingest 45–55/s; disk headroom floor 2048 MB; stall-
  disconnect budget 45 s.

**CPU methodology + baseline (prior diagnostic — NOT acceptance):**
CLK_TCK = **100 ticks/s is a CONVERSION factor, not a sampling rate** —
resource samples are taken every **5 s** (`resourceSampleIntervalMs: 5000`;
retained probing every 10 s). Measured: server CPU peak **62.04%**, steady
**35.55%**; PG **single-CPU measured peak 107.62%** (container `--cpus 1.0`;
this is a measured peak on ONE cpu, NOT a multi-core assertion); **browser
RSS absent** (not measured). Diagnostic readings only — not acceptance
evidence, not a performance verdict.

**Operations**: anchored keyset seeks (baseline — must not regress), rank,
distant jumps (anchorOffset windows incl. no-anchor offset), wide-family
branches (30k siblings), dense families (8,742×8), deep chains (40), fold
storms, claim-badge cycles, stalled-reader injection, 50/s paced ingest with
atomic journal deltas.

**Measurements** (evidence under `target/verification/<run-id>/`, sanitized):
p50/p95/p99 for subscribe (≤500 — currently 1398), commit-badge (≤250 —
currently 2258), window read, rank, jump; avoided reads / read waits (index
vs keyset vs fallback rate); EXPLAIN shapes (`idx_node_flat_window` /
`idx_node_flat_root` present; no `Seq Scan on node_flat`; re-measured on
100k/1M after integration, A1.4.4); differential parity counts (D1–D18
green, zero unexplained divergence); journal/head delta exactness;
**patchGap count — the 356 findings must reach ZERO** (not merely "not
regress"); stall-disconnect behavior; live-count gates; storage/memory
overhead.

Every existing M2 gate retained; no gate regresses. SwiftShader frames remain
calibration-only. Quick NON-ACCEPTANCE `20261223T101404Z` (failed 6/29
gates, no repeat hold) and the m2.md full-scale history are baseline context
— recorded as-is. 88/88 browser predates the server repairs; 37/37 reload
mocks are NOT live — neither counts toward any gate.

---

## 12. Provenance (short)

- Owned artifacts: this file + the ledger addendum (`docs/milestones/m2.md`
  §A.5–A.6). Prior revisions preserved under
  `target/verification/m2-E-plan-1212/` (rev1–rev3 originals + hashes).
- Sources READ across revisions (hashes in
  `target/verification/m2-E-plan-1212/rev2-sources-sha256.txt`): V5
  migration; m2-reads.md A1.5–A1.8; PgStore.scala (graveKey ~555–600);
  WindowEngine.scala (planRegular); M2CoreBridge.scala / M2Metrics.scala /
  M2Session.scala (journalGap, bounds, NewRoots); M2Protocol.scala (Limits,
  M2PatchOp); M2Screen.scala (ZoomStage hysteresis); scale config.mjs /
  budgets.mjs / contract.md (read-only).
- Static documentation only — no executions of project code, builds, tests,
  PG, Docker, status, locks, processes, or inventories. No runtime evidence
  claimed; the CPU figures in §11 are coordinator-supplied prior-diagnostic
  numbers, explicitly NOT acceptance.
- Known limitations: the §4.2 rank defect is identified and now corrected
  in WindowEngine (A's integrated fix; memory regressions passed); PG + D3
  verification outstanding; index costs are analytic, unbenchmarked;
  recovery options (§8.3) not chosen; invalidation benefit unmeasured
  (§7.3). Plan reviewed and accepted as the pre-M3 PLAN artifact only.
