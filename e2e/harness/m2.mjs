// DarkForest M2 e2e harness (executor D; owns e2e/**). Synthetic fixtures and
// raw-protocol/window/camera helpers for the progressive-forest cases
// (window / zoom / stream-recovery). NO build slot used: everything here is
// authored + syntax-checked only until the coordinator grants a live run.
//
// Current-behavior grounding (re-read 2026-12-24 against browser/wire/server
// sources after B/C amendments):
//  - ONE window subscription + ONE independent history subscription; exact
//    generation; stage changes REPLACE via an advanced generation;
//  - snapshot = ONE bounded read segmented into bands: geometry first, labels
//    overlaying the SAME slots, then overscan; parts carry seq/total/stage/
//    band/watermark; nodes carry ABSOLUTE slot; client places by slot;
//  - plain wheel = PAN (content follows scroll, clamped to content bounds);
//    ctrl-wheel = pointer-anchored ZOOM (factor exp(-deltaY * 0.01));
//  - pan is content-CLAMPED: worldTop stays inside [0, contentHeight];
//  - new-root indicator is driven by the server's NewRoots patch op (bounded
//    roots-only probe + baseline set difference), never a local root diff;
//  - ACK accounting is strict per-entry: one m2.applied per consumed
//    opened/chunk/patch with the frame's ACTUAL byte count (window slot);
//    history pages ACK through="0" on the history slot;
//  - anchor-lost notice text: "Anchor <id> is no longer retained. Nearest
//    visible: <id|none>."
//
// Fixture design (directive 2026-12-24):
//  - 500 growth roots, EACH mapped to its OWN real conversation
//    (conv-win-g000..g499; runs share the root's conversation like the seed);
//  - births strictly below every seed root: birth = 49 - index (all < 50,
//    seed roots are 50..300) so roots order birth DESC == newest-first with
//    no id tie-break;
//  - several HUNDRED nodes more than the maximum actual watch (maxRows 499):
//    1751 visible rows total;
//  - separate LONG subtrees crossing window boundaries: g000 has 130 children
//    (a 131-row subtree — longer than the 112-row half-window, so a window
//    anchored deep in it starts mid-subtree with its first row's parent
//    OUTSIDE the window), g001 has 70, g002 has 50;
//  - REBUILD_SQL mirrors ProjectionOps.rebuild faithfully: the recursive walk
//    CTE carries parent_id, ranks come from ROW_NUMBER over child order
//    (severity DESC, birth ASC, id ASC), paths are zero-padded 9-digit ranks
//    (root path ''), chain_hidden is resolved in the walk, and
//    vdc/latest_activity are recomputed in two set-based phases. chain_hidden
//    rows are EXCLUDED at read time (server parity: PgStore eligibility uses
//    NOT chain_hidden), never walked into.

export const FOREST = "main";
// Legacy alias kept for import compatibility (E): the seed-era fixture
// conversation. Growth roots each carry their OWN conversation now.
export const GROW_CONVERSATION = "conv-win";

export const GROW_ROOTS = 500;
// Long subtrees crossing window boundaries (root id -> child count).
export const LONG_SUBTREES = Object.freeze({
  "n-win-g000": 130,
  "n-win-g001": 70,
  "n-win-g002": 50,
});
export const DEFAULT_CHILDREN = 2;

export function growRootId(i) {
  return `n-win-g${String(i).padStart(3, "0")}`;
}
export function growConvId(i) {
  return `conv-win-g${String(i).padStart(3, "0")}`;
}
export function growChildId(rootId, c) {
  return `${rootId}-c${String(c).padStart(3, "0")}`;
}
export function growBirth(i) {
  return 49 - i; // strictly below every seed root birth (50..300)
}

// Visible seed rows in authoritative DFS order (SyntheticForest): secret is
// chain-hidden, maple is outside ana/ben grants.
export const SEED_DFS_ORDER = Object.freeze([
  "n-oak-b", "n-oak-b-1", "n-oak-a", "n-oak-a-2", "n-oak-a-1", "n-oak-a-1-1",
  "n-oak-old",
]);

// Authoritative expected DFS order for the grown fixture (roots: birth DESC;
// g000 newest; children: severity/birth ties broken by id ASC).
export function expectedDfsOrder() {
  const out = [...SEED_DFS_ORDER];
  for (let i = 0; i < GROW_ROOTS; i++) {
    const r = growRootId(i);
    out.push(r);
    const n = LONG_SUBTREES[r] ?? DEFAULT_CHILDREN;
    for (let c = 0; c < n; c++) out.push(growChildId(r, c));
  }
  return out;
}

export const HIDDEN_IDS = ["n-oak-secret", "conv-oak-secret"];

// ---------------------------------------------------------------------------
// Fixture SQL. Every mutation script controls its OWN transaction (fed through
// one pg.sqlScript stdin call) and mirrors the server mutation semantics:
// journal cause vocabulary ("node-upsert" / "severity" / "node-remove"),
// rev_before == rev_after == conversation claim_rev (topology never advances
// the claim revision), owner_after from the conversation, commit_head unique
// per forest under the head lock, then pg_notify('darkforest_journal', forest).
// ---------------------------------------------------------------------------

const V = 1;

// Faithful SQL mirror of ProjectionOps.rebuild/computeAll (forest-scoped).
// The walk CTE carries parent_id; ranks are ROW_NUMBER over the exact child
// order; hidden/chain_hidden resolved like resolvedHidden; vdc and
// latest_activity recomputed in two set-based phases after insert (the
// path_ids prefix join is exact for the fixture hidden surface: the only
// hidden node is childless n-oak-secret).
export function rebuildSql(forestId = FOREST) {
  const f = forestId;
  return `
DELETE FROM node_flat WHERE forest_id = '${f}';
WITH RECURSIVE ranked AS (
  SELECT node_id,
         ROW_NUMBER() OVER (
           PARTITION BY parent_id
           ORDER BY severity DESC, birth ASC, node_id ASC
         ) AS rk
  FROM nodes
  WHERE forest_id = '${f}' AND parent_id IS NOT NULL
),
walk AS (
  SELECT
    n.node_id,
    n.node_id                                        AS root_id,
    -n.birth                                         AS root_sort_key,
    n.workspace_id,
    n.conversation_id,
    n.kind,
    n.parent_id,
    0                                                AS depth,
    1                                                AS sibling_rank,
    ''::text                                         AS path,
    n.node_id                                        AS path_ids,
    (n.hidden OR COALESCE(c.hidden, FALSE))          AS hidden,
    (n.hidden OR COALESCE(c.hidden, FALSE))          AS chain_hidden,
    n.birth,
    n.severity,
    n.status,
    n.archived
  FROM nodes n
  LEFT JOIN conversations c
    ON c.conversation_id = n.conversation_id AND c.forest_id = n.forest_id
  WHERE n.forest_id = '${f}' AND n.kind = 'Root'
  UNION ALL
  SELECT
    ch.node_id,
    w.root_id,
    w.root_sort_key,
    ch.workspace_id,
    ch.conversation_id,
    ch.kind,
    ch.parent_id,
    w.depth + 1,
    -- ROW_NUMBER() yields bigint; node_flat.sibling_rank is INT (mirrors
    -- ProjectionOps siblingRank: Int), so cast to int to match the base term.
    r.rk::int,
    CASE WHEN w.path = '' THEN lpad(r.rk::text, 9, '0')
         ELSE w.path || '.' || lpad(r.rk::text, 9, '0') END,
    w.path_ids || '/' || ch.node_id,
    -- A1.F6 ALL-KINDS hidden resolution (mirrors ProjectionOps.resolvedHidden):
    -- a node is hidden by its own flag OR by ANY conversation it belongs to
    -- (for a Run, its OWN conversation_id) — not Roots only. The old
    -- "ch.kind = Root" gate was dead code (children are Runs), so a
    -- conversation-hidden Run could surface from a stale node_flat snapshot.
    (ch.hidden OR COALESCE(c2.hidden, FALSE)),
    w.chain_hidden OR (ch.hidden OR COALESCE(c2.hidden, FALSE)),
    ch.birth,
    ch.severity,
    ch.status,
    ch.archived
  FROM nodes ch
  JOIN walk w ON w.node_id = ch.parent_id
  JOIN ranked r ON r.node_id = ch.node_id
  LEFT JOIN conversations c2
    ON c2.conversation_id = ch.conversation_id AND c2.forest_id = ch.forest_id
  WHERE ch.forest_id = '${f}'
)
INSERT INTO node_flat (forest_id, node_id, root_id, root_sort_key, workspace_id,
                       conversation_id, kind, parent_id, depth, sibling_rank, path,
                       path_ids, hidden, chain_hidden, birth, severity, status,
                       archived, vdc, latest_activity)
SELECT '${f}', node_id, root_id, root_sort_key, workspace_id, conversation_id,
       kind, parent_id, depth, sibling_rank, path, path_ids, hidden, chain_hidden,
       birth, severity, status, archived, 0, 0
FROM walk;
UPDATE node_flat nf
SET vdc = x.cnt
FROM (
  SELECT a.node_id AS node_id, count(b.node_id)::int AS cnt -- count() is bigint; node_flat.vdc is INT
  FROM node_flat a
  JOIN node_flat b
    ON b.path_ids LIKE a.path_ids || '/%'
   AND NOT b.chain_hidden
  WHERE a.forest_id = '${f}'
  GROUP BY a.node_id
) x
WHERE nf.node_id = x.node_id AND nf.forest_id = '${f}';
UPDATE node_flat nf
SET latest_activity = x.m
FROM (
  SELECT a.node_id AS node_id, MAX(e.source_time) AS m
  FROM node_flat a
  JOIN node_flat d
    ON d.node_id = a.node_id OR d.path_ids LIKE a.path_ids || '/%'
  JOIN node_events e ON e.node_id = d.node_id
  WHERE a.forest_id = '${f}' AND NOT a.chain_hidden
  GROUP BY a.node_id
) x
WHERE nf.node_id = x.node_id AND nf.forest_id = '${f}';`;
}

// Keep the old export name (E compatibility): full rebuild statements.
export const REBUILD_SQL = rebuildSql();

// Head lock + journal (+ optional notify) in ONE statement chain (mirrors
// PgStore.topologyChange: rev_before/rev_after = conversation claim_rev,
// owner_after from the conversation, commit_head = the new head). The commit
// ALWAYS advances head + journal; only the pg_notify wake hint is optional
// (the "absent notify" recovery path relies on the server's bounded polling).
export function commitTailScript(convId, op, forestId = FOREST, { notify = true } = {}) {
  const cause = String(op);
  if (!/^[a-z0-9._-]{1,64}$/.test(cause)) {
    throw new Error(`commitTailScript: invalid journal op cause: ${cause}`);
  }
  const notifySql = notify ? `\nSELECT pg_notify('darkforest_journal', '${forestId}');` : "";
  return `
WITH h AS (
  UPDATE forests SET head = head + 1 WHERE forest_id = '${forestId}' RETURNING head
)
INSERT INTO journal (forest_id, conversation_id, op, rev_before, rev_after, owner_after, commit_head)
SELECT '${forestId}', c.conversation_id, '${cause}', c.claim_rev, c.claim_rev, c.owner_id, h.head
FROM conversations c, h
WHERE c.conversation_id = '${convId}';${notifySql}`;
}

// The growth fixture: 500 roots (each with its OWN conversation) + children,
// then one faithful rebuild + ONE topology commit. Multi-row VALUES for speed.
export function growFixtureScript(forestId = FOREST) {
  const f = forestId;
  const convRows = [];
  const nodeRows = [];
  for (let i = 0; i < GROW_ROOTS; i++) {
    const conv = growConvId(i);
    const root = growRootId(i);
    const birth = growBirth(i);
    convRows.push(
      `('${conv}', '${f}', 'oak', 'Growing', false, false, NULL, 0)`);
    nodeRows.push(
      `('${root}', '${f}', 'oak', '${conv}', 'Root', NULL, 'Growing', false, false, ${birth}, 0)`);
    const n = LONG_SUBTREES[root] ?? DEFAULT_CHILDREN;
    for (let c = 0; c < n; c++) {
      nodeRows.push(
        `('${growChildId(root, c)}', '${f}', 'oak', '${conv}', 'Run', '${root}', 'Growing', false, false, ${birth}, 0)`);
    }
  }
  return `BEGIN;
INSERT INTO conversations (conversation_id, forest_id, workspace_id, status, archived, hidden, owner_id, claim_rev)
VALUES ${convRows.join(",\n")}
ON CONFLICT (conversation_id) DO NOTHING;
INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id,
     status, archived, hidden, birth, severity)
VALUES ${nodeRows.join(",\n")}
ON CONFLICT (node_id) DO NOTHING;
${rebuildSql(f)}
${commitTailScript(growConvId(0), "test.fixture.grow", f)}
COMMIT;`;
}

// Legacy alias (E compatibility): the growth INSERT block alone.
export function growWindowScript(count = GROW_ROOTS) {
  const lines = [];
  for (let i = 0; i < count; i++) {
    lines.push(`('${growConvId(i)}', '${FOREST}', 'oak', 'Growing', false, false, NULL, 0)`);
  }
  return `INSERT INTO conversations (conversation_id, forest_id, workspace_id, status, archived, hidden, owner_id, claim_rev)
VALUES ${lines.join(",\n")} ON CONFLICT (conversation_id) DO NOTHING;`;
}

// Severity change on a RUN node (server refuses roots: "root nodes order by
// birth, not severity"). Mirrors PgStore.updateSeverity + refresh + journal.
export function severityScript(nodeId, severity, { notify = true, convId = "conv-oak-target", forestId = FOREST } = {}) {
  if (!Number.isInteger(severity)) throw new Error("severityScript: severity must be an integer");
  let s = `BEGIN;
UPDATE nodes SET severity = ${severity}
WHERE node_id = '${nodeId}' AND kind = 'Run' AND forest_id = '${forestId}';`;
  s += `\n${rebuildSql(forestId)}`;
  s += `\n${commitTailScript(convId, "severity", forestId, { notify })}`;
  s += `\nCOMMIT;`;
  return s;
}

// Remove a node WITH its subtree, mirroring PgStore.removeNode + V4 grave trust
// (A1.F9 / m2-reads.md A1.4.3): events deleted, ONLY structurally-trusted
// graves retained WITH explicit V4 scope metadata, nodes deleted, projection
// refreshed, journal "node-remove" — ALL in ONE atomic transaction.
//
// V4 DENY-BY-DEFAULT: a grave whose scope was never recorded (NULL
// own/root_conversation_id) is REDACTED by the read-side trust filter (the
// removed anchor degrades to the window-start shape, never "unconstrained").
// The legacy 7-column grave INSERT therefore NO LONGER WORKS — this script
// records hidden (mirroring nodes.hidden), own_conversation_id (the removed
// node's conversation) and root_conversation_id (the TRUE root ancestor's
// conversation) using ACTUAL pre-delete ancestry.
//
// chain_ok mirrors PgStore.removeNode exactly: EVERY hop (the node and all its
// ancestors) must be in the subject forest/workspace, unhidden, of sound
// kind/parent shape, with an existing parent (for a Run), and in a visible
// conversation. Hidden-chain rows are OMITTED (no grave retained) — a raw
// script bypassing removeNode must be explicit about hidden nodes (spec
// A1.4.3 #2: set hidden=TRUE or do not inject; this script omits them).
export function removeNodeScript(nodeId, convId = "conv-oak-target", forestId = FOREST) {
  return `BEGIN;
-- Removed subtree (node + descendants), captured BEFORE any deletion.
CREATE TEMP TABLE rm_subtree AS
WITH RECURSIVE subtree AS (
  SELECT node_id FROM nodes WHERE node_id = '${nodeId}' AND forest_id = '${forestId}'
  UNION ALL
  SELECT c.node_id FROM nodes c JOIN subtree s ON c.parent_id = s.node_id
)
SELECT node_id FROM subtree;

-- Per removed row: the grave columns PLUS the FULL pre-delete ancestry trust
-- verdict. root_conversation_id = the TRUE root (parent_id IS NULL) ancestor's
-- conversation; own_conversation_id = the removed node's own conversation.
CREATE TEMP TABLE rm_rows AS
WITH RECURSIVE subj AS (
  SELECT forest_id, workspace_id FROM nodes
  WHERE node_id = '${nodeId}' AND forest_id = '${forestId}'
),
anc AS (
  SELECT s.node_id AS start_id, n.node_id, n.parent_id, n.kind, n.conversation_id,
         n.hidden, n.forest_id, n.workspace_id
  FROM rm_subtree s JOIN nodes n ON n.node_id = s.node_id
  UNION ALL
  SELECT a.start_id, p.node_id, p.parent_id, p.kind, p.conversation_id,
         p.hidden, p.forest_id, p.workspace_id
  FROM nodes p JOIN anc a ON p.node_id = a.parent_id
),
verdicts AS (
  SELECT a.start_id,
    bool_and(a.forest_id = subj.forest_id AND a.workspace_id = subj.workspace_id
             AND NOT a.hidden
             AND ((a.kind = 'Root' AND a.parent_id IS NULL) OR (a.kind = 'Run' AND a.parent_id IS NOT NULL))
             AND (a.parent_id IS NULL OR EXISTS (SELECT 1 FROM nodes p2 WHERE p2.node_id = a.parent_id))
             AND EXISTS (SELECT 1 FROM conversations cv
                          WHERE cv.conversation_id = a.conversation_id AND NOT cv.hidden)
    ) AS chain_ok
  FROM anc a CROSS JOIN subj
  GROUP BY a.start_id
),
root_convs AS (
  SELECT start_id, conversation_id AS root_conv
  FROM anc
  WHERE parent_id IS NULL
)
SELECT n.node_id, n.workspace_id, n.parent_id, n.kind, n.birth, n.severity,
       n.hidden, n.conversation_id AS own_conversation_id,
       v.chain_ok, rc.root_conv
FROM rm_subtree s
JOIN nodes n ON n.node_id = s.node_id
JOIN verdicts v ON v.start_id = n.node_id
LEFT JOIN root_convs rc ON rc.start_id = n.node_id;

DELETE FROM node_events WHERE node_id IN (SELECT node_id FROM rm_rows);
-- Prevent stale graves on re-add: a raw script bypasses addNode's stale-grave
-- drop, so clear any existing grave for the removed ids before re-inserting
-- fresh scoped graves (remove -> add -> remove must not leave stale scope).
DELETE FROM node_graves WHERE node_id IN (SELECT node_id FROM rm_rows);
-- Retain ONLY structurally-trusted graves (omit hidden-chain rows), carrying
-- the V4 scope metadata: hidden mirrors nodes.hidden, own + root conversation.
INSERT INTO node_graves (node_id, forest_id, workspace_id, parent_id, kind, birth,
                         severity, hidden, own_conversation_id, root_conversation_id)
SELECT node_id, '${forestId}', workspace_id, parent_id, kind, birth, severity,
       hidden, own_conversation_id, root_conv
FROM rm_rows WHERE chain_ok;
DELETE FROM nodes WHERE node_id IN (SELECT node_id FROM rm_rows);
DROP TABLE rm_rows;
DROP TABLE rm_subtree;
${rebuildSql(forestId)}
${commitTailScript(convId, "node-remove", forestId)}
COMMIT;`;
}

// Insert a NEW root (mirrors PgStore.addNode: conversation must exist and
// match the workspace; root has no parent; journal "node-upsert").
export function insertRootScript(nodeId, birth, { convId = null, forestId = FOREST } = {}) {
  const conv = convId ?? `conv-${nodeId}`;
  return `BEGIN;
INSERT INTO conversations (conversation_id, forest_id, workspace_id, status, archived, hidden, owner_id, claim_rev)
VALUES ('${conv}', '${forestId}', 'oak', 'Growing', false, false, NULL, 0)
ON CONFLICT (conversation_id) DO NOTHING;
INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id,
     status, archived, hidden, birth, severity)
VALUES ('${nodeId}', '${forestId}', 'oak', '${conv}', 'Root', NULL, 'Growing', false, false, ${birth}, 0)
ON CONFLICT (node_id) DO NOTHING;
${rebuildSql(forestId)}
${commitTailScript(conv, "node-upsert", forestId)}
COMMIT;`;
}

// Extra readable history events for one node (node_events; the history slot
// reads node_events directly). Journal cause "test.history".
export function historyEventsScript(nodeId, count, { startSourceTime = 5000, marker = "synthetic-history", convId = "conv-oak-target", forestId = FOREST } = {}) {
  const rows = [];
  for (let i = 0; i < count; i++) {
    rows.push(`('${nodeId}', ${startSourceTime + i * 100}, '${marker}', '{"event":"${marker}","i":${i}}')`);
  }
  return `BEGIN;
INSERT INTO node_events (node_id, source_time, kind, data)
VALUES ${rows.join(",\n")};
${commitTailScript(convId, "test.history", forestId)}
COMMIT;`;
}

// Exhaust journal coverage (the watcher sees coverage regress to empty =>
// journal gap => BOTH slots reset). NO commit row is added: coverage is
// MAX(commit_head), so appending a row would keep coverage monotone and hide
// the regression. Server parity: M2Runtime treats head as authoritative and
// coverage as a wake hint; a coverage regression forces a resnapshot.
export function pruneJournalScript(forestId = FOREST) {
  return `BEGIN;
DELETE FROM journal WHERE forest_id = '${forestId}';
COMMIT;`;
}

export function hideConversationScript(conversationId, hidden = true, forestId = FOREST) {
  return `BEGIN;
UPDATE conversations SET hidden = ${hidden ? "true" : "false"} WHERE conversation_id = '${conversationId}';
${rebuildSql(forestId)}
${commitTailScript(conversationId, "test.hide", forestId)}
COMMIT;`;
}

// ---------------------------------------------------------------------------
// Raw M2 protocol client (independent of the browser app). M1 hello with the
// "m2:" clientId prefix gates progressive support; the server then sends
// m2.supported before any m2.* frame is accepted.
// ---------------------------------------------------------------------------

import { loginCookie, ensureListViewOpen } from "./browser.mjs";
import { RawWsClient } from "./wsclient.mjs";

let subSeq = 0;
function nextSubId(prefix = "hwin") {
  subSeq += 1;
  return `${prefix}-${process.pid}-${subSeq}-${Date.now() % 100000}`;
}
let rawSeq = 0;

export function frameHello(clientId) {
  return JSON.stringify({ v: V, type: "hello", clientId });
}

export async function connectRawM2(server, actor) {
  const cookie = await loginCookie(server, actor);
  // RawWsClient sets headers.Cookie / headers.Origin VERBATIM (wsclient.mjs).
  // loginCookie returns {name, value}; the Cookie header must be a "name=value"
  // STRING, and Origin must be the real server origin — exactly the M1
  // handshake (main.mjs openRaw: cookie = `df_session=${login}` + origin).
  const client = await RawWsClient.connect({
    port: server.port,
    origin: server.origin,
    cookie: `${cookie.name}=${cookie.value}`,
  });
  rawSeq += 1;
  const clientId = `m2:harness-${actor}-${process.pid}-${rawSeq}-${Date.now()}`;
  // Install the continuous observer BEFORE hello: welcome and m2.supported can
  // arrive back-to-back before a sequential nextText waiter registers (the
  // missed-message race a second waiter would otherwise lose). The observer
  // captures both exactly once, in arrival order, independent of waiters.
  const setup = { welcome: null, supported: null };
  const obs = client.observeFrames({
    predicate: (o) => {
      const t = String(o.type ?? "");
      return t === "welcome" || t === "m2.supported";
    },
    onFrame: (o) => {
      if (o.type === "welcome" && o.actor === actor && !setup.welcome) setup.welcome = o;
      else if (o.type === "m2.supported" && !setup.supported) setup.supported = o;
    },
    maxPending: 256,
  });
  client.sendText(frameHello(clientId));
  const deadline = Date.now() + 10000;
  while ((!setup.welcome || !setup.supported) && Date.now() < deadline) {
    await new Promise((r) => setTimeout(r, 20));
    if (client.closed) break;
  }
  obs.stop();
  if (!setup.welcome) throw new Error("connectRawM2: welcome frame not received");
  if (!setup.supported) throw new Error("connectRawM2: m2.supported frame not received");
  if (!Array.isArray(setup.supported.stages) || !setup.supported.stages.includes("full")) {
    throw new Error(`m2.supported does not advertise full stage: ${JSON.stringify(setup.supported)}`);
  }
  return { client, welcome: setup.welcome, supported: setup.supported };
}

// Exact FIFO-credit ACK: one m2.applied per consumed opened/chunk/patch with
// the frame's ACTUAL UTF-8 byte count (server parity: M2Session.onApplied
// requires an exact ledger match; mismatches are only counted server-side).
export async function ackFrame(client, subId, generation, through, frameText) {
  const bytes = Buffer.byteLength(String(frameText ?? ""), "utf8");
  client.sendText(JSON.stringify({
    v: V, type: "m2.applied", subId, generation: String(generation),
    through: String(through ?? "0"), bytes,
  }));
}

// Collect the full window slot sequence (opened/chunk*/ready) for subId+gen.
// Current segmentation: geometry part (seq 0, band "geometry"), labels
// overlaying the SAME slots, then overscan. Nodes carry ABSOLUTE slot; the
// result preserves server slot order. Single-waiter frame collection (no
// missed-message race).
export async function collectWindowParts(client, subId, generation, timeoutMs = 15000) {
  const sub = String(subId);
  const gen = String(generation);
  const isPart = (o) =>
    (o.type === "m2.opened" || o.type === "m2.chunk" || o.type === "m2.ready") &&
    String(o.subId ?? "") === sub && String(o.generation ?? "") === gen;
  // Continuous observer captures the ACTUAL raw wire text of every part frame
  // (additive; arrival order; never misses back-to-back frames). Registered
  // synchronously before the single-waiter collector, so rawTexts[i] pairs with
  // frames[i] for exact per-frame ACK byte accounting (E's observeFrames API).
  const rawTexts = [];
  const obs = client.observeFrames({
    predicate: isPart,
    onFrame: (o, text) => rawTexts.push(text),
    maxPending: 4096,
  });
  let frames;
  try {
    frames = await client.nextFramesUntil(isPart, (o) => o.type === "m2.ready", timeoutMs);
  } finally {
    obs.stop();
  }
  const byId = new Map();
  const bands = [];
  let parts = null;
  let head = null;
  let anchorHit = null;
  let anchorNeighbor = null;
  let hasMoreBefore = null;
  let hasMoreAfter = null;
  let readySeen = false;
  for (const f of frames) {
    if (f.type === "m2.opened") {
      parts = f.total;
      head = f.watermark;
      bands.push({ seq: f.seq, band: f.band, nodes: (f.nodes ?? []).length });
    }
    if (f.type === "m2.chunk") {
      bands.push({ seq: f.seq, band: f.band, nodes: (f.nodes ?? []).length });
    }
    for (const n of (f.nodes ?? [])) {
      if (!byId.has(n.id)) byId.set(n.id, { ...n });
      else byId.set(n.id, { ...byId.get(n.id), ...n }); // labels overlay geometry
    }
    if (f.type === "m2.ready") {
      readySeen = true;
      head = f.watermark ?? head;
      anchorHit = f.anchorHit ?? null;
      anchorNeighbor = f.anchorNeighbor ?? null;
      hasMoreBefore = f.hasMoreBefore ?? null;
      hasMoreAfter = f.hasMoreAfter ?? null;
    }
  }
  if (!readySeen) throw new Error(`window slot ${sub}/${gen} never became ready (frames=${frames.length})`);
  // Server sends absolute slots; order by slot when present (projection parity).
  const nodes = [...byId.values()];
  const allSlotted = nodes.every((n) => Number.isInteger(n.slot));
  if (allSlotted) nodes.sort((a, b) => a.slot - b.slot);
  const slots = nodes.map((n) => n.slot);
  const contiguous = allSlotted && slots.every((s, i) => s === i);
  return {
    rows: nodes.map((n) => n.id),
    nodes,
    parts, bands, head, anchorHit, anchorNeighbor,
    hasMoreBefore, hasMoreAfter, frames, rawTexts,
    slotsContiguous: contiguous,
  };
}

// One full window read: watch + collect. Returns the page rows in server DFS
// order (absolute slot order). ACKs every consumed part (exact bytes).
export async function watchWindowRaw(client, opts = {}) {
  const subId = opts.subId ?? nextSubId();
  const generation = String(opts.generation ?? "1");
  const frame = {
    v: V, type: "m2.watch", subId, generation,
    anchor: opts.anchor ?? null,
    before: opts.before ?? 80,
    after: opts.after ?? 80,
    depth: opts.depth ?? 32,
    layout: opts.layout ?? "workspace-v1",
    stage: opts.stage ?? "full",
    folds: opts.folds ?? [],
  };
  const frameText = JSON.stringify(frame);
  client.sendText(frameText);
  const page = await collectWindowParts(client, subId, generation, opts.timeoutMs);
  if (opts.ack !== false) {
    // Strict FIFO credit, per the wire contract (E's load.mjs parity): an
    // opened/chunk ACKs through the frame's OWN watermark with the frame's
    // ACTUAL raw UTF-8 wire length; m2.ready is a control frame and is NEVER
    // acked. (A sequential counter is wrong: the server matches strict FIFO on
    // bytes+through+subId+generation.)
    for (let i = 0; i < page.frames.length; i++) {
      const f = page.frames[i];
      if (f.type === "m2.opened" || f.type === "m2.chunk") {
        await ackFrame(client, subId, generation, f.watermark, page.rawTexts[i]);
      }
    }
  }
  return { subId, generation, ...page };
}

// Fresh authorized window read over a throwaway session (the independent
// protocol-level fresh read used by final-view comparisons).
export async function freshWindowRead(server, actor, opts = {}) {
  const { client } = await connectRawM2(server, actor);
  try {
    return await watchWindowRaw(client, opts);
  } finally {
    // E's RawWsClient.close() is SYNCHRONOUS (returns undefined): calling
    // `.catch` on the result threw "Cannot read properties of undefined"
    // AND — inside a finally — MASKED any real read error. Close defensively.
    try { client.close(); } catch { /* already closed */ }
  }
}

// One history page read (independent history slot: its own subId AND
// generation; pages ACK through="0" on the history slot).
export async function readHistoryRaw(client, opts = {}) {
  const subId = opts.subId ?? nextSubId("hhist");
  const generation = String(opts.generation ?? "1");
  const frame = {
    v: V, type: "m2.history", subId, generation,
    nodeId: opts.nodeId,
    cursor: opts.cursor ?? null,
    limit: opts.limit ?? 50,
  };
  client.sendText(JSON.stringify(frame));
  // nextText resolves with the RAW wire text; keep it for exact ACK bytes.
  const rawText = await client.nextText(
    (o) => o.type === "m2.historyPage" && String(o.subId ?? "") === subId &&
      String(o.generation ?? "") === generation, 10000);
  const page = JSON.parse(rawText);
  if (opts.ack !== false) {
    // History slot ACKs through "0"; bytes = the page's ACTUAL raw wire length.
    await ackFrame(client, subId, generation, 0, rawText);
  }
  return { subId, generation, ...page };
}

export async function freshHistoryRead(server, actor, nodeId, opts = {}) {
  const { client } = await connectRawM2(server, actor);
  try {
    return await readHistoryRaw(client, { nodeId, ...opts });
  } finally {
    // close() is synchronous (see freshWindowRead): no .catch on its result.
    try { client.close(); } catch { /* already closed */ }
  }
}

// Resolve one node (M2 command path). Returns the m2.resolve result frame.
export async function resolveRaw(client, commandId, nodeId, timeoutMs = 10000) {
  client.sendText(JSON.stringify({ v: V, type: "m2.resolve", commandId, nodeId }));
  return JSON.parse(await client.nextText(
    (o) => o.type === "m2.resolve" && o.commandId === commandId, timeoutMs));
}

// Hidden-surface guard: no frame text may carry hidden ids/conversations.
export function assertNoHiddenIds(texts, where) {
  for (const t of texts) {
    const s = typeof t === "string" ? t : JSON.stringify(t);
    for (const hid of HIDDEN_IDS) {
      if (s.includes(hid)) {
        throw new Error(`hidden id ${hid} leaked in ${where}: ${s.slice(0, 200)}`);
      }
    }
  }
}

// ---------------------------------------------------------------------------
// Bounded independent SQL window read (same request semantics as the server
// regularWindow): eligibility (forest, NOT chain_hidden, Read grant, depth
// range) + keyset paging on (root_sort_key, root_id, path). Bounded by the
// requested budget — NEVER downloads the whole forest.
// ---------------------------------------------------------------------------

function sqlElig(actor, forestId = FOREST, maxDepth = 32) {
  return `n.forest_id = '${forestId}'
    AND NOT n.chain_hidden
    AND EXISTS (SELECT 1 FROM membership_grants mg
                WHERE mg.forest_id = n.forest_id AND mg.actor_id = '${actor}'
                  AND mg.workspace_id = n.workspace_id AND mg.permission = 'Read')
    AND n.depth >= 0 AND n.depth <= ${maxDepth}`;
}

const SQL_ROW_COLS = `n.node_id`;

async function pgNodeIds(pg, query) {
  const out = await pg.sql(query);
  return out.length === 0 ? [] : out.split("\n");
}

// One bounded page for the same request the server would serve. The server
// reads an EXTENDED page (overscan margin per side: M2SessionState.extendedParams,
// extra = max(0, min(32, (500 - (before+after+1)) / 2))); by default this mirrors
// that so the SQL read matches the EXACT bounded snapshot the server produces
// (proto.rows == sql.rows). Pass extend:false for the raw core budget. Returns
// the assembled page (pre reversed + anchor + post) exactly like regularWindow,
// plus hasMore flags and the anchor-lost neighbor choice (preceding preferred).
export async function sqlWindowPage(pg, opts) {
  const actor = opts.actor ?? "ana";
  const coreBefore = opts.before ?? 80;
  const coreAfter = opts.after ?? 80;
  const maxDepth = opts.maxDepth ?? 32;
  const anchorId = opts.anchor ?? null;
  // Mirror the server's extended read (overscan margin per side).
  const maxReadRows = opts.maxReadRows ?? 500;
  const maxOverscan = opts.maxOverscanRows ?? 32;
  const extra = opts.extend === false ? 0
    : Math.max(0, Math.min(maxOverscan, Math.floor((maxReadRows - (coreBefore + coreAfter + 1)) / 2)));
  const before = coreBefore + extra;
  const after = coreAfter + extra;
  const elig = sqlElig(actor, opts.forestId ?? FOREST, maxDepth);
  const from = `FROM node_flat n`;
  const keyOf = `(n.root_sort_key, n.root_id, n.path)`;

  let anchorKey = null;
  if (anchorId !== null) {
    const out = await pg.sql(
      `SELECT n.root_sort_key || '|' || n.root_id || '|' || n.path ${from} WHERE ${elig} AND n.node_id = '${anchorId}'`);
    if (out.length > 0) {
      const [rk, rid, path] = out.trim().split("|");
      anchorKey = { rk, rid, path };
    } else {
      // sqlWindowPage is only used with EXISTING anchors (final equivalence /
      // bounded reads); a missing anchor here is unexpected — fail loudly
      // instead of silently degrading to the start window.
      throw new Error(`sqlWindowPage: anchor ${anchorId} not found under eligibility`);
    }
  }

  let pre = [];
  let post = [];
  let rows;
  let hasMoreBefore;
  let hasMoreAfter;
  let preTake = [];
  let postTake = [];
  if (anchorKey) {
    // Anchor present (server regularWindow parity): pre (backward keyset,
    // nearest-first) taken to `before` and REVERSED to DFS order, then the
    // anchor row, then post (forward keyset) taken to `after`.
    pre = await pgNodeIds(pg,
      `SELECT ${SQL_ROW_COLS} ${from} WHERE ${elig} AND ${keyOf} < (${anchorKey.rk}, '${anchorKey.rid}', '${anchorKey.path}')
       ORDER BY n.root_sort_key DESC, n.root_id DESC, n.path DESC
       LIMIT ${before + 1}`);
    post = await pgNodeIds(pg,
      `SELECT ${SQL_ROW_COLS} ${from} WHERE ${elig} AND ${keyOf} > (${anchorKey.rk}, '${anchorKey.rid}', '${anchorKey.path}')
       ORDER BY n.root_sort_key ASC, n.root_id ASC, n.path ASC
       LIMIT ${after + 1}`);
    preTake = pre.slice(0, before).reverse(); // nearest-first -> DFS order
    postTake = post.slice(0, after);
    rows = [...preTake, anchorId, ...postTake];
    hasMoreBefore = pre.length > before;
    hasMoreAfter = post.length > after;
  } else {
    // Anchor null (server startWindow parity): the FIRST after+1 eligible rows
    // from the top (the `before` budget is unused above the top).
    post = await pgNodeIds(pg,
      `SELECT ${SQL_ROW_COLS} ${from} WHERE ${elig}
       ORDER BY n.root_sort_key ASC, n.root_id ASC, n.path ASC
       LIMIT ${after + 2}`);
    rows = post.slice(0, after + 1);
    postTake = rows;
    hasMoreBefore = false;
    hasMoreAfter = post.length > after + 1;
  }

  // Anchor-lost neighbor choice (server parity: preceding row preferred,
  // then following). `pre` is nearest-first, so pre[0] is the closest preceding.
  const neighbor = pre.length > 0 ? pre[0]
    : (post.length > 0 ? post[0] : null);
  return {
    anchor: anchorId,
    anchorFound: anchorKey !== null,
    pre: preTake,
    post: postTake,
    hasMoreBefore,
    hasMoreAfter,
    neighbor,
    rows,
  };
}

// Expected DFS positions for a set of ids in the authoritative order.
export function dfsPositions(order, ids) {
  const pos = new Map();
  order.forEach((id, i) => pos.set(id, i));
  return ids.map((id) => ({ id, position: pos.get(id) ?? null }));
}

// Exact nearest neighbor from the PREVIOUS SQL order after removing one row
// (server parity: preceding eligible row preferred, then following).
export function expectedNeighborAfterRemoval(order, removedId) {
  // removedId is gone; the server's grave key lands where removedId was, so
  // the preceding row is the one before removedId in the ORIGINAL order.
  const visible = order.filter((id) => id !== removedId);
  const i = order.indexOf(removedId);
  const before = i >= 0 ? order[i - 1] ?? null : null;
  const after = i >= 0 ? order[i + 1] ?? null : null;
  return { neighbor: before ?? after, before, after, visible };
}

// ---------------------------------------------------------------------------
// Fault injector (BOTH slots: window + history). Runs as a page init script
// (addInitScript {content}); wraps every WebSocket instance's onmessage so
// server frames are held at the delivery boundary before the app sees them.
//
// cfg = {
//   holdWindow?: { generation?: string, only?: "parts"|"patch"|"all",
//                  dropSeq?: number, dropLast?: boolean, corruptBase?: boolean },
//   holdHistory?: { only?: "pages" },
// }
// Release-time fault injection (deterministic, at the delivery boundary):
//   dropSeq/dropLast  -> that part is DROPPED on release (never delivered;
//                        counted as discardedStale) — e.g. dropLast omits the
//                        final chunk so the app sees incompleteSnapshot;
//   corruptBase       -> m2.patch frames get base+1 on release (a genuinely
//                        bad base; the app must request a resnapshot).
// Evidence (window.__dfFault): per slot {armed, held, delivered, resetCount,
// discardedStale, latestGen}. Tests MUST assert the slot is actually ACTIVE
// (held > 0) before asserting the downstream effect, and MUST reset after a
// gap/resubscribe (held discarded, resetCount > 0) — "reset on gap".
// __dfFaultRelease(slot) delivers held frames; __dfFaultReset(slot) discards.
// ---------------------------------------------------------------------------

export function m2FaultInitScript(cfg = {}) {
  const content = `
(function () {
  const cfg = ${JSON.stringify(cfg)};
  const mk = (armed, filter) => ({
    armed: !!armed, filter: filter || {},
    held: [], delivered: 0, resetCount: 0, discardedStale: 0, latestGen: null,
  });
  const slots = {
    window: mk(cfg.holdWindow, cfg.holdWindow),
    history: mk(cfg.holdHistory, cfg.holdHistory),
  };
  window.__dfFault = { cfg, slots };
  // Runtime arming (e.g. arm a generation hold AFTER the page is live).
  window.__dfFaultArm = function (slotName, filter) {
    const s = slots[slotName];
    if (!s) throw new Error("unknown fault slot: " + slotName);
    s.armed = true;
    s.filter = Object.assign({}, s.filter, filter || {});
    return true;
  };
  window.__dfFaultDisarm = function (slotName) {
    const s = slots[slotName];
    if (!s) throw new Error("unknown fault slot: " + slotName);
    s.armed = false;
    return true;
  };
  function slotFor(frame) {
    const t = String(frame.type ?? "");
    if (!t.startsWith("m2.")) return null;
    if (t === "m2.supported") return null;
    const sub = String(frame.subId ?? "");
    if (t === "m2.historyPage") return sub.startsWith("hist") ? "history" : null;
    return sub.startsWith("win") ? "window" : null;
  }
  function holds(slot, frame) {
    const s = slots[slot];
    if (!s || !s.armed) return false;
    const t = String(frame.type ?? "");
    const only = s.filter.only || "all";
    if (only === "parts" && !(t === "m2.opened" || t === "m2.chunk" || t === "m2.ready")) return false;
    if (only === "patch" && t !== "m2.patch") return false;
    if (only === "pages" && t !== "m2.historyPage") return false;
    const gen = frame.generation;
    if (s.filter.generation !== undefined && s.filter.generation !== null) {
      if (String(gen ?? "") !== String(s.filter.generation)) return false;
    }
    return true;
  }
  function intercept(ws, handler, ev) {
    let frame = null;
    try { frame = JSON.parse(ev.data); } catch (e) { return false; }
    if (!frame || typeof frame !== "object") return false;
    const slot = slotFor(frame);
    if (!slot) return false;
    const s = slots[slot];
    if (s && frame.generation !== undefined) {
      const g = Number(frame.generation);
      if (Number.isFinite(g) && (s.latestGen === null || g >= s.latestGen)) s.latestGen = g;
    }
    if (holds(slot, frame)) {
      s.held.push({ ev, handler });
      return true;
    }
    return false;
  }
  const OrigWS = window.WebSocket;
  function WrappedWS(url, protocols) {
    const ws = protocols === undefined ? new OrigWS(url) : new OrigWS(url, protocols);
    const protoDesc = Object.getOwnPropertyDescriptor(OrigWS.prototype, "onmessage");
    let userFn = null;
    Object.defineProperty(ws, "onmessage", {
      configurable: true,
      get() { return userFn; },
      set(fn) {
        userFn = function (ev) {
          if (intercept(ws, fn, ev)) return;
          return fn(ev);
        };
        if (protoDesc && protoDesc.set) protoDesc.set.call(ws, userFn);
      },
    });
    const origAdd = ws.addEventListener.bind(ws);
    ws.addEventListener = function (type, listener, opts) {
      if (type === "message" && typeof listener === "function") {
        return origAdd("message", function (ev) {
          if (intercept(ws, listener, ev)) return;
          return listener(ev);
        }, opts);
      }
      return origAdd(type, listener, opts);
    };
    return ws;
  }
  WrappedWS.prototype = OrigWS.prototype;
  window.WebSocket = WrappedWS;
  window.__dfFaultRelease = function (slotName) {
    const s = slots[slotName];
    if (!s) throw new Error("unknown fault slot: " + slotName);
    // DISARM atomically BEFORE replay: once the held frames are delivered the
    // fault is spent for this case. A still-armed slot would intercept and hold
    // EVERY subsequent matching frame — e.g. the stream-recovery TAIL patch —
    // forever (the 05:20 stream-timeout cause). Reset/resubscription frames
    // must flow, not be held.
    s.armed = false;
    const held = s.held.splice(0, s.held.length);
    const dropSeq = s.filter.dropSeq;
    const dropLast = !!s.filter.dropLast;
    let maxSeq = -1;
    if (dropLast) {
      for (const { ev } of held) {
        try {
          const f = JSON.parse(ev.data);
          if (typeof f.seq === "number" && f.seq > maxSeq) maxSeq = f.seq;
        } catch (e) {}
      }
    }
    for (const { ev, handler } of held) {
      let data = ev.data;
      let drop = false;
      try {
        const f = JSON.parse(ev.data);
        if (dropSeq !== undefined && f.seq === dropSeq) drop = true;
        if (dropLast && typeof f.seq === "number" && f.seq === maxSeq) drop = true;
        if (!drop && s.filter.corruptBase && f.type === "m2.patch") {
          const base = Number(f.base);
          if (Number.isFinite(base)) {
            f.base = String(base + 1);
            data = JSON.stringify(f);
          }
        }
      } catch (e) {}
      if (drop) {
        s.discardedStale += 1;
        continue;
      }
      s.delivered += 1;
      try {
        if (data !== ev.data) handler(new MessageEvent("message", { data }));
        else handler(ev);
      } catch (e) {}
    }
    return held.length;
  };
  window.__dfFaultReset = function (slotName) {
    const s = slots[slotName];
    if (!s) throw new Error("unknown fault slot: " + slotName);
    s.discardedStale += s.held.length;
    s.held.length = 0;
    s.resetCount += 1;
    return s.resetCount;
  };
})();`;
  return { content };
}

// ---------------------------------------------------------------------------
// App + DOM helpers.
// ---------------------------------------------------------------------------

// Open the app; when expectLive, wait for the first live window (rows rendered).
// Held/dropped-snapshot callers pass expectLive:false so they can release the
// fault themselves (the old code timed out waiting for rows that were held).
//
// M6 navigation: on the full-height graph surface the row list is hidden by
// default — openM2App FIRST drives the REAL list-view control open (browser.mjs
// ensureListViewOpen) before the row wait, for every worker/tab that passes
// through here (m2, legacy, guarded, ingest, plant, main and the scale harness
// all navigate via openM2App). Held-snapshot callers use button-only probe
// mode (no rowSelector): the fault holds the window frames, so rows are
// intentionally absent — the control is driven if present, else the probe
// returns immediately; it NEVER times out on the held rows.
export async function openM2App(context, server, { timeoutMs = 20000, initScript = null, expectLive = true } = {}) {
  const page = await context.newPage();
  if (initScript) await page.addInitScript(initScript);
  // The app is mounted at /dark-forest/ (index.html). /dark-forest/live is the
  // server liveness JSON endpoint, NOT the app. Base URL is server.origin.
  await page.goto(`${server.origin}/dark-forest/`, { waitUntil: "domcontentloaded", timeout: timeoutMs });
  await page.waitForSelector("[data-region='progressive']", { timeout: timeoutMs });
  await ensureListViewOpen(page, expectLive
    ? { rowSelector: "[data-m2-id]", timeoutMs }
    : {});
  if (expectLive) {
    await page.waitForFunction(
      () => document.querySelectorAll("[data-m2-id]").length > 0,
      undefined, { timeout: timeoutMs });
  }
  return page;
}

export async function m2Probe(page, name) {
  return page.getAttribute("[data-region='progressive']", `data-${name}`);
}

export async function cameraProbes(page) {
  return page.evaluate(() => {
    const el = document.querySelector("[data-region='progressive']");
    if (!el) return null;
    const d = el.dataset;
    const root = document.querySelector("[data-m2]");
    const scale = d.cameraScale !== undefined ? Number(d.cameraScale) : null;
    return {
      m2: root ? (root.getAttribute("data-m2") ?? "") : "",
      generation: d.generation ?? null,
      phase: d.phase ?? null,
      stage: d.stage ?? null,
      retainedBytes: d.retainedBytes ?? null,
      worldTop: d.worldTop !== undefined ? Number(d.worldTop) : null,
      cameraScale: scale,
      scale,
      cameraX: d.cameraX !== undefined ? Number(d.cameraX) : null,
      cameraY: d.cameraY !== undefined ? Number(d.cameraY) : null,
      anchor: d.anchor ?? null,
      motion: d.motion ?? null,
      folds: d.folds ?? null,
    };
  });
}

export async function domRowIds(page) {
  return page.evaluate(() =>
    [...document.querySelectorAll("[data-m2-id]")].map((el) => el.getAttribute("data-m2-id")));
}

export async function domRows(page) {
  return page.evaluate(() =>
    [...document.querySelectorAll("[data-m2-id]")].map((el) => {
      const r = el.getBoundingClientRect();
      return {
        id: el.getAttribute("data-m2-id"),
        node: el.getAttribute("data-node"),
        selected: el.getAttribute("data-selected"),
        top: r.top,
        height: r.height,
        text: (el.textContent ?? "").trim().slice(0, 120),
      };
    }));
}

export async function clickRowById(page, id) {
  await page.click(`[data-m2-id='${id}']`);
}

// New-roots indicator (server-driven NewRoots patch op: button.new-root with
// "<count> new conversation(s) above — jump to top") + scrolled indicator
// (div[data-indicator='scrolled'][data-value='true|false']).
export async function indicatorState(page) {
  return page.evaluate(() => {
    const nr = document.querySelector('[data-indicator="new-root"]');
    const sc = document.querySelector('[data-indicator="scrolled"]');
    const txt = nr ? (nr.textContent ?? "").trim() : "";
    const m = txt.match(/^(\d+)/);
    return {
      present: !!nr,
      count: m ? Number(m[1]) : 0,
      text: txt,
      scrolled: sc ? sc.getAttribute("data-value") : null,
    };
  });
}

export async function m2NoticeOf(page) {
  return page.evaluate(() => {
    const el = document.querySelector(".m2-notice");
    return el ? (el.textContent ?? "").trim() : null;
  });
}

export async function waitForPhase(page, phase, timeoutMs = 15000) {
  await page.waitForFunction(
    (p) => {
      const el = document.querySelector("[data-region='progressive']");
      return el && el.dataset.phase === p;
    },
    phase, { timeout: timeoutMs });
}

export async function waitForGenerationAtLeast(page, generation, timeoutMs = 15000) {
  await page.waitForFunction(
    (g) => {
      const el = document.querySelector("[data-region='progressive']");
      if (!el || el.dataset.generation === undefined || el.dataset.generation === null) return false;
      return Number(el.dataset.generation) >= Number(g);
    },
    generation, { timeout: timeoutMs });
}

export async function faultSummary(page) {
  return page.evaluate(() => {
    const f = window.__dfFault;
    if (!f) return null;
    const out = {};
    for (const [name, s] of Object.entries(f.slots)) {
      out[name] = {
        armed: s.armed, held: s.held.length, delivered: s.delivered,
        resetCount: s.resetCount, discardedStale: s.discardedStale,
        latestGen: s.latestGen,
      };
    }
    return out;
  });
}

export async function releaseFault(page, slotName = "window") {
  return page.evaluate((s) => window.__dfFaultRelease(s), slotName);
}

export async function resetFault(page, slotName = "window") {
  return page.evaluate((s) => window.__dfFaultReset(s), slotName);
}

// ---------------------------------------------------------------------------
// Camera input helpers (current model: plain wheel = PAN, ctrl-wheel = zoom;
// drag = grab-pan; both content-CLAMPED to [0, contentHeight]).
// ---------------------------------------------------------------------------

export async function regionCenter(page) {
  return page.evaluate(() => {
    const el = document.querySelector("[data-region='progressive']");
    if (!el) throw new Error("progressive region not found");
    const r = el.getBoundingClientRect();
    return { x: r.x + r.width / 2, y: r.y + r.height / 2, width: r.width, height: r.height };
  });
}

// The grab-pan surface is the CANVAS, not the region box. Return its centre +
// size so drag gestures start inside it and can be bounded to stay in-bounds.
export async function canvasCenter(page) {
  return page.evaluate(() => {
    const el = document.querySelector("canvas.progressive-canvas")
      || document.querySelector("[data-region='progressive'] canvas")
      || document.querySelector("[data-region='progressive']");
    if (!el) throw new Error("progressive canvas not found");
    const r = el.getBoundingClientRect();
    return { x: r.x + r.width / 2, y: r.y + r.height / 2, width: r.width, height: r.height };
  });
}

// Stable drag START point: a point INSIDE the progressive region whose
// topmost element is NOT a row ([data-m2-id]) AND that belongs to the region.
// A drag that begins ON a row can lose its captured target when that row
// UNMOUNTS mid-gesture (the window refetch / a server patch replaces the row)
// — the observed partial "+24" drag. Two further constraints make the FIRST
// grab move safe: (1) the point must be >= MARGIN (32px) INSIDE the region AND
// viewport edges, so the first 24px grab move — which happens BEFORE pointer
// capture is set — stays inside both; a start near an edge would let the
// pointer leave the region before capture and the region would never see the
// threshold-crossing move (the fatal down-pan -24). (2) The search is
// CENTER-OUT (clamped region centre first, then outward along the centre line,
// which crosses the 8px inter-row gaps), favouring points far from every edge
// over the old top-down rr.y+2 scan. The camera input is attached to the
// REGION div, so a pointerdown on the blank still arms the pan (bubbles to the
// region, captured past DragThresholdPx). Falls back to the canvas centre when
// no safe blank point exists (graph mode, where the canvas is the top element).
async function stableDragStart(page) {
  const pt = await page.evaluate(() => {
    const region = document.querySelector("[data-region='progressive']");
    if (!region) return null;
    const rr = region.getBoundingClientRect();
    const vw = window.innerWidth;
    const vh = window.innerHeight;
    const MARGIN = 32;
    const x0 = Math.max(rr.x, 0) + MARGIN;
    const x1 = Math.min(rr.x + rr.width, vw) - MARGIN;
    const y0 = Math.max(rr.y, 0) + MARGIN;
    const y1 = Math.min(rr.y + rr.height, vh) - MARGIN;
    if (x1 <= x0 || y1 <= y0) return null; // too small for a safe start
    const isRow = (el) => !!(el && el.closest && el.closest("[data-m2-id]"));
    // A candidate is valid iff it is inside the safe box, the topmost element
    // at that point EXISTS and BELONGS TO the region (region or a descendant —
    // never an overlapping outside panel), and is NOT a row.
    const valid = (x, y) => {
      if (x < x0 || x > x1 || y < y0 || y > y1) return false;
      const el = document.elementFromPoint(x, y);
      return el !== null && region.contains(el) && !isRow(el);
    };
    // Centre-out: clamp the region centre into the safe box, then search
    // OUTWARD from it (the vertical centre line crosses the inter-row gaps).
    const ccx = Math.min(Math.max(rr.x + rr.width / 2, x0), x1);
    const ccy = Math.min(Math.max(rr.y + rr.height / 2, y0), y1);
    if (valid(ccx, ccy)) return { x: ccx, y: ccy };
    const maxOff = Math.max(ccy - y0, y1 - ccy);
    for (let off = 4; off <= maxOff; off += 4) {
      if (valid(ccx, ccy - off)) return { x: ccx, y: ccy - off };
      if (valid(ccx, ccy + off)) return { x: ccx, y: ccy + off };
    }
    return null; // no safe blank point found
  });
  if (pt !== null) return pt;
  return canvasCenter(page); // fallback (graph mode / no region)
}

// Grab-pan drag over the CANVAS as ONE real gesture. Per-chunk settling was
// removed: ~150 chunks x a 360ms settle (plus mouse steps each) alone cost
// ~190s and breached the 300s case budget. Instead a SMALL in-canvas move
// engages the app's grab threshold/capture; once the pointer is captured the
// app tracks it, so the remaining travel uses LARGER captured steps (few, big
// moves). Real pointer input throughout; the caller settles on the observable
// window-boundary change (settleCamera), NOT per few rows. The default start
// is a STABLE blank point (stableDragStart) — never a row that could unmount
// mid-gesture and lose the captured target.
export async function dragPan(page, dy, { steps = 8, x = null, y = null } = {}) {
  const c = x === null ? await stableDragStart(page) : { x, y };
  const px = x ?? c.x;
  const py = y ?? c.y;
  const sign = dy < 0 ? -1 : 1;
  const total = Math.abs(dy);
  if (total < 0.5) return;
  await page.mouse.move(px, py);
  await page.mouse.down();
  // Small in-surface motion (within the canvas) engages grab/capture.
  const grab = Math.min(24, total);
  await page.mouse.move(px, py + sign * grab);
  // Remaining travel in larger captured steps.
  const rest = total - grab;
  if (rest > 0.5) {
    const stepCount = Math.max(1, Math.min(steps, Math.ceil(rest / 240)));
    const stepDy = (rest * sign) / stepCount;
    for (let i = 1; i <= stepCount; i++) {
      await page.mouse.move(px, py + sign * grab + stepDy * i);
    }
  }
  await page.mouse.up();
}

// Safe diagnostic snapshot for the stall/error paths — NO arbitrary waits (one
// synchronous region-probe read): sampled progress (recent worldTop + per-chunk
// deltas), the REAL generation/anchor, and the window origin + visible range
// from the region probe (data-window-origin-y / data-visible-slots).
async function gestureDiag(page, samples) {
  const d = await page.evaluate(() => {
    const el = document.querySelector("[data-region='progressive']");
    if (!el) return null;
    const ds = el.dataset;
    const num = (v) => (v === undefined ? null : Number(v));
    return {
      generation: ds.generation ?? null,
      anchor: ds.anchor ?? null,
      worldTop: num(ds.worldTop),
      originY: num(ds.windowOriginY),
      visible: ds.visibleSlots ?? null,
      scale: num(ds.cameraScale),
    };
  });
  const fmt = (v) => (typeof v === "number" ? v.toFixed(1) : String(v));
  const tail = (samples || [])
    .slice(-6)
    .map((s) => `${fmt(s.worldTop)}(d=${fmt(s.delta)})`)
    .join(",");
  return `diag{gen=${d?.generation ?? "?"},anchor=${d?.anchor ?? "?"},worldTop=${fmt(d?.worldTop)},originY=${fmt(d?.originY)},visible=${d?.visible ?? "?"},scale=${fmt(d?.scale)},progress=[${tail}]}`;
}

// Real MIDDLE-BUTTON drag for dragPanRows. ForestCameraInput arms the middle
// button (e.button==1) with IMMEDIATE setPointerCapture on pointerdown
// (ForestCameraInput.scala:322) + preventDefault — no text selection, no click,
// no browser middle-click auto-scroll, and NO DragThresholdPx gate: the FIRST
// move already pans (Camera.panBy by the per-move client delta), and capture is
// held from down, so it survives the pointer leaving the element OR a row
// unmounting mid-gesture. This is the reliable pan gesture — the left-button
// drag only ARMS on down and captures PAST the threshold, the unstable capture
// behind the r1 +24 / R2 worldTop=15656 tiny-step stalls. Because capture is
// taken at down, even a large past-top overtravel that leaves the region keeps
// panning. Real pointer travel; the caller measures the actual motion.
async function middleDragPan(page, dy, { x = null, y = null, steps = 6 } = {}) {
  const total = Math.abs(dy);
  if (total < 0.5) return;
  const c = x === null ? await stableDragStart(page) : { x, y };
  const px = x ?? c.x;
  const py = y ?? c.y;
  const sign = dy < 0 ? -1 : 1;
  await page.mouse.move(px, py);
  await page.mouse.down({ button: "middle" }); // IMMEDIATE capture + preventDefault
  // Nontrivial REAL steps: a few large captured increments. Capture is already
  // held at down, so travel past the region edge still pans.
  const stepCount = Math.max(1, Math.min(steps, Math.ceil(total / 240)));
  const stepDy = (total * sign) / stepCount;
  for (let i = 1; i <= stepCount; i++) {
    await page.mouse.move(px, py + stepDy * i);
  }
  await page.mouse.up({ button: "middle" }); // onPanEnd -> maybeRefetchWindow
}

// Drag until worldTop advances by `rows` rows (80 world px per row).
// F5 LIST-mode reliability: pan is CLAMPED to the current window's slot
// extent (ForestApp contentBounds), and a single long drag saturates at that
// extent because the extension refetch (onPanEnd -> maybeRefetchWindow)
// commits only ASYNCHRONOUSLY. Chunk the travel into <=25-row sub-drags and
// track ACTUAL worldTop (the ground truth) toward the target; after a sub-drag
// whose worldTop advance falls short of its pointer travel implies, WAIT
// (bounded; REAL generation/anchor probes via awaitWindowCommit — never an
// arbitrary sleep) for the extension refetch to commit before continuing. This
// preserves the caller's "N rows == N*80 world px" semantics (the bidirectional
// traversal) without per-chunk artificial settling. A consecutive-stall cap
// fails closed instead of burning the gesture budget on a saturated window.
export async function dragPanRows(page, rows, { x = null, y = null } = {}) {
  if (Math.abs(rows) < 0.5) return;
  const startProbe = await cameraProbes(page);
  const s = (startProbe?.cameraScale ?? 1) || 1;
  // A NEGATIVE row count INTENTIONALLY drives past the top: pan is content-
  // clamped at worldTop 0, so the target is max(0, start + rows*80/scale) —
  // NEVER a negative world target (unreachable; it would only stall). The
  // traversal's dragPanRows(-300) therefore clears to the EXACT clamp (0) —
  // the genuine clamp proof — starting from whatever worldTop the probe reads
  // (0 at the top). Positive counts still advance down-content by rows*80 px.
  const target = Math.max(0, (startProbe?.worldTop ?? 0) + (rows * 80) / s);
  const samples = []; // sampled progress (worldTop, chunk delta) for stall diagnostics
  let stalled = 0;
  for (let g = 0; g < 60; g++) {
    const before = await cameraProbes(page); // full probe (generation/anchor + worldTop)
    const cur = before?.worldTop ?? 0;
    const delta = target - cur; // remaining world px
    if (Math.abs(delta) < 0.5) {
      // Intentionally-past-top gesture (target clamped to 0): VALIDATE the
      // clamp PINNED worldTop to EXACTLY zero (the final chunk overtravelled
      // past 0 and was clamped back) — not merely "close to" zero.
      if (target === 0 && Math.abs(cur) > 0.01) {
        throw new Error(`dragPanRows: past-top clamp did not pin worldTop to exact zero (worldTop ${cur}). ${await gestureDiag(page, samples)}`);
      }
      return;
    }
    // Sub-threshold remainder: the middle-button drag has NO threshold, but a
    // chunk below ~8px of pointer travel would be a TRIVIAL drag step — finish
    // the last few world px with the EXACT wheel pan instead (worldTop +=
    // deltaY/scale). This keeps every REAL drag step nontrivial and the
    // convergence deterministic; it is what lets an upward traversal reach the
    // exact clamp (0) instead of stalling on sub-threshold remainder.
    if (Math.abs(delta) * s < 8) {
      await wheelPan(page, delta * s);
      await settleCamera(page);
      samples.push({ worldTop: (await cameraProbes(page)).worldTop ?? 0, delta });
      continue;
    }
    // Chunk the remaining world delta into <=25-row pieces; pointer travel =
    // worldDelta * scale (panBy moves the world by pointerDelta/scale). Sign:
    // a positive world delta (down) drags UP (negative dy).
    const isLastChunk = Math.abs(delta) <= 25 * 80;
    let chunkWorld = Math.sign(delta) * Math.min(Math.abs(delta), 25 * 80);
    // Intentionally-past-top gesture (target clamped to 0): the FINAL upward
    // chunk must OVERSHOOT the clamp by >=80 world px so the clamp is genuinely
    // EXERCISED (worldTop is driven below 0 and pinned back), not merely landed
    // on. The convergence check at the top of the loop then validates the exact
    // zero. (A clamp-shortened move is not a stall — see `reached` below.)
    if (target === 0 && delta < 0 && isLastChunk) {
      chunkWorld = delta - 80;
    }
    await middleDragPan(page, -chunkWorld * s, { x, y }); // REAL middle-button drag up reveals content below
    await settleCamera(page);
    const after = (await cameraProbes(page)).worldTop ?? 0;
    const moved = Math.abs(after - cur); // ACTUAL motion of this real drag (measured each invocation)
    samples.push({ worldTop: after, delta: chunkWorld });
    // Reached the target (incl. the clamp pin after overtravel): do NOT count
    // the clamp-shortened move as a stall — the loop's top delta check returns
    // (and validates the exact zero for the past-top case).
    const reached = Math.abs(target - after) < 0.5;
    if (!reached && moved < Math.abs(chunkWorld) * 0.5) {
      // Saturated at the current window extent: wait for the refetch commit.
      stalled += 1;
      if (stalled > 10) {
        throw new Error(`dragPanRows: stalled at worldTop=${cur} ` +
          `(target=${target}, rows=${rows}, chunk=${chunkWorld}) — window extent saturated, ` +
          `no refetch committed. ${await gestureDiag(page, samples)}`);
      }
      // The drag's onPanEnd (and its camera publishes' onViewportChanged) already
      // request the extension refetch — wait (bounded, REAL generation/anchor
      // probes) for it to commit before the next real drag.
      const committed = await awaitWindowCommit(page, before, { timeoutMs: 5000 });
      if (!committed) {
        // Extension did not commit: combine a REAL wheel chunk (onViewportChanged
        // -> maybeRefetchWindow) to RE-REQUEST it. The wheel nudges EXTENSION
        // only — the genuine MOTION stays the REAL (middle-button) drag above,
        // never a wheel substitute.
        await wheelPan(page, Math.sign(delta) * Math.min(Math.abs(delta) * s, 800));
        await settleCamera(page);
      }
    } else {
      stalled = 0;
    }
  }
  const fin = (await cameraProbes(page)).worldTop ?? 0;
  if (Math.abs(fin - target) >= 0.5) {
    throw new Error(`dragPanRows: could not advance ${rows} rows (worldTop ${fin}, target ${target}). ${await gestureDiag(page, samples)}`);
  }
}

export async function wheelAt(page, deltaX, deltaY, { x = null, y = null, ctrl = false } = {}) {
  const c = await regionCenter(page);
  const px = x ?? c.x;
  const py = y ?? c.y;
  await page.mouse.move(px, py);
  if (ctrl) await page.keyboard.down("Control");
  await page.mouse.wheel(deltaX, deltaY);
  if (ctrl) await page.keyboard.up("Control");
}

// Plain wheel = PAN. deltaY > 0 reveals content BELOW (worldTop += deltaY/scale).
export async function wheelPan(page, deltaY, opts = {}) {
  await wheelAt(page, 0, deltaY, opts);
}

// ctrl-wheel = pointer-anchored ZOOM. One step of 100 => factor exp(-0.1)...
// actually WheelCtrlIntensity = 0.01: deltaY 100 => exp(-1) = 0.368 (zoom out
// one stage), -100 => exp(1) = 2.718 (zoom in one stage).
export async function wheelZoomStep(page, { out = true, times = 1 } = {}) {
  for (let i = 0; i < times; i++) {
    await wheelAt(page, 0, out ? 100 : -100, { ctrl: true });
  }
}

// Legacy names (E compatibility): now ctrl-wheel based.
export async function wheelZoomOut(page, times = 1, { ctrl = true } = {}) {
  await wheelZoomStep(page, { out: true, times });
}
export async function wheelZoomIn(page, times = 1, { ctrl = false } = {}) {
  await wheelZoomStep(page, { out: false, times });
}

export async function keyboardPress(page, key, times = 1) {
  for (let i = 0; i < times; i++) await page.keyboard.press(key);
}

// Poll camera probes until worldTop/scale stop changing (bounded; no sleeps).
export async function settleCamera(page, { timeoutMs = 10000, pollMs = 120 } = {}) {
  const deadline = Date.now() + timeoutMs;
  let last = null;
  let stable = 0;
  while (Date.now() < deadline) {
    const p = await cameraProbes(page);
    const key = p ? `${p.worldTop}|${p.cameraScale}|${p.cameraX}|${p.cameraY}` : null;
    if (key === last) {
      stable += 1;
      if (stable >= 3) return p;
    } else {
      stable = 0;
      last = key;
    }
    await new Promise((r) => setTimeout(r, pollMs));
  }
  throw new Error("settleCamera: camera did not converge within timeout");
}

// Bounded WINDOW-COMMIT wait. The region's data-generation advances whenever a
// re-watch COMMITs (new window rows land). Under F5 LIST mode pan is CLAMPED
// to the current window's slot extent (ForestApp contentBounds =
// [windowOriginY, windowOriginY+(count-1)*pitch]); the extension refetch
// (onPanEnd -> maybeRefetchWindow) commits ASYNCHRONOUSLY, so a gesture that
// saturates at the current extent cannot advance further until that refetch
// commits. This helper waits (bounded; polls the REAL generation/anchor probes
// — never an arbitrary sleep) for the generation to advance past
// `before.generation` OR the anchor to change. Returns whether a commit was
// observed. Fail-closed: a timeout returns false and the caller's convergence
// check still throws.
export async function awaitWindowCommit(page, before, { timeoutMs = 5000, pollMs = 100 } = {}) {
  if (before === null || before === undefined) return false;
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const p = await cameraProbes(page);
    if (p !== null) {
      const genAdvanced = p.generation !== null && before.generation !== null
        && Number(p.generation) > Number(before.generation);
      const anchorChanged = p.anchor !== null && before.anchor !== null
        && p.anchor !== before.anchor;
      if (genAdvanced || anchorChanged) return true;
    }
    await new Promise((r) => setTimeout(r, pollMs));
  }
  return false;
}

// Chunked REAL drags to an exact worldTop target (converges by measuring
// worldTop after each gesture). Target must be within [0, contentHeight]
// (pan is content-clamped). Scale-aware: Camera.panBy moves the world by
// pointerDelta/scale, so a world delta D needs |D|*scale px of pointer travel,
// and a drag only engages after DragThresholdPx (4.0) of travel. When the
// required pointer travel is below that threshold a drag can NEVER engage (the
// observed 3.18px stall) — finish with the exact wheel pan instead
// (worldTop += deltaY/scale; wheel position is irrelevant to panBy and the
// camera scale is preserved). No sleeps: every step settles on live probes.
// F5 LIST-mode reliability: pan is clamped to the current window slot extent,
// so a gesture that does NOT move worldTop toward the target has saturated at
// that extent. The extension refetch commits asynchronously (onPanEnd), so on a
// stalled gesture we WAIT (bounded; REAL generation/anchor probes via
// awaitWindowCommit) for that commit before the next gesture — the window then
// grows and the next chunk advances. A consecutive-stall cap fails closed
// instead of burning the gesture budget against a saturated window.
export async function panToExactWorldTop(page, target, { maxGestures = 40 } = {}) {
  let prev = null; // { probe, delta } recorded after the previous gesture
  let stalled = 0;
  const samples = []; // sampled progress (worldTop, chunk delta) for stall diagnostics
  for (let g = 0; g < maxGestures; g++) {
    const p = await settleCamera(page);
    const delta = target - p.worldTop;
    if (Math.abs(delta) < 0.5) return p;
    // Progress check against the PREVIOUS gesture: if worldTop did not close on
    // the target, the last gesture saturated at the window extent — wait for
    // the extension refetch to commit (bounded, REAL probes) before gesturing
    // again. The commit grows the window so the next chunk has room to advance.
    if (prev !== null) {
      const closed = Math.abs(prev.delta) - Math.abs(delta);
      if (closed < 0.5) {
        stalled += 1;
        if (stalled > 10) {
          throw new Error(`panToExactWorldTop: stalled at worldTop=${p.worldTop} ` +
            `(target=${target}) — window extent saturated and no refetch committed. ` +
            (await gestureDiag(page, samples)));
        }
        await awaitWindowCommit(page, prev.probe, { timeoutMs: 5000 });
      } else {
        stalled = 0;
      }
    }
    const scale = p.cameraScale ?? 1;
    // REAL wheel-pan chunks (reliable: onWheel preventDefault + camera pan, and
    // the camera publish fires onViewportChanged -> maybeRefetchWindow for the
    // extension). NO far-offscreen pointer motion / threshold-gated capture to
    // depend on. wheel deltaY = worldDelta * scale (worldTop += deltaY/scale).
    // Chunk to <=1600px of wheel travel but NEVER overshoot the exact target
    // (the final chunk is the exact remainder), settling each chunk.
    const wheelNeeded = delta * scale;
    const wheelChunk = Math.sign(wheelNeeded) * Math.min(Math.abs(wheelNeeded), 1600);
    await wheelPan(page, wheelChunk);
    await settleCamera(page);
    samples.push({ worldTop: (await cameraProbes(page)).worldTop ?? 0, delta: wheelChunk / scale });
    prev = { probe: p, delta };
  }
  const p = await settleCamera(page);
  if (Math.abs(p.worldTop - target) >= 0.5) {
    throw new Error(`panToExactWorldTop: could not reach ${target} (at ${p.worldTop}). ` +
      (await gestureDiag(page, samples)));
  }
  return p;
}

// ---------------------------------------------------------------------------
// GL / pixel helpers.
// ---------------------------------------------------------------------------

// ProgressiveScene clear color * 255. VERIFIED against the active palette: the
// default is Forest (ForestApp m4PaletteVar = Var(Palette.Forest)), whose
// M4Palette.glColors(Forest).clear = (0.04,0.07,0.05) -> (10,18,13); themeColors
// stays None (ForestApp calls setPalette, NEVER setTheme), so palette.clear is
// the live clearColor. The sample threshold of 12 absorbs GL float->8bit
// round/truncate drift (<=1 per channel).
export const GL_CLEAR_BG = [10, 18, 13];

export async function canvasShot(page) {
  const el = page.locator("canvas.progressive-canvas");
  return el.screenshot();
}

export async function glCounters(page) {
  return page.evaluate(() => window.__dfGlM2Counters ?? null);
}

// Canvas hit rects (canvas-local CSS px): window.__dfHits. The scene publishes
// this as a JSON STRING (js.JSON.stringify), so parse it (defensively also
// accept a raw array). Shape: {id, x, y, w, h}[].
export async function hitRects(page) {
  return page.evaluate(() => {
    const raw = window.__dfHits;
    if (raw == null) return [];
    if (Array.isArray(raw)) return raw;
    try {
      const parsed = JSON.parse(raw);
      return Array.isArray(parsed) ? parsed : [];
    } catch {
      return [];
    }
  });
}

export async function hitRectFor(page, id) {
  const rects = await hitRects(page);
  return rects.find((r) => r.id === id) ?? null;
}

// Ids of rows actually painted on the GL canvas (hit rects).
export async function canvasVisibleRowIds(page) {
  const rects = await hitRects(page);
  return rects.map((r) => r.id);
}

// Clip a canvas-local hit rect {x,y,w,h} to the canvas viewport [0,cssW]x
// [0,cssH] and return the centre of the VISIBLE region, or null when the hit
// does not intersect the canvas. Wide/offset hits (e.g. x=-785,w=1043) have a
// geometric centre off-screen; the visible centre is derived from the REAL hit
// geometry — never a fabricated coordinate.
export function visibleHitCenter(hit, cssW, cssH) {
  const x0 = Math.max(0, hit.x);
  const x1 = Math.min(cssW, hit.x + hit.w);
  const y0 = Math.max(0, hit.y);
  const y1 = Math.min(cssH, hit.y + hit.h);
  if (x1 <= x0 || y1 <= y0) return null;
  return { x: (x0 + x1) / 2, y: (y0 + y1) / 2 };
}

// Distinct (by id) hits with a visible centre inside the canvas viewport, in
// hit order, up to `limit`. Returns [{hit, cx, cy}] with cx/cy canvas-local.
export function visibleHitCenters(hits, cssW, cssH, limit = 3) {
  const seen = new Set();
  const out = [];
  for (const hit of hits) {
    if (!hit || seen.has(hit.id)) continue;
    const c = visibleHitCenter(hit, cssW, cssH);
    if (c === null) continue;
    seen.add(hit.id);
    out.push({ hit, cx: c.x, cy: c.y });
    if (out.length >= limit) break;
  }
  return out;
}

export async function loseWebglContext(page) {
  return page.evaluate(() => {
    const canvas = document.querySelector("canvas.progressive-canvas");
    if (!canvas) throw new Error("progressive canvas not found");
    const gl = canvas.getContext("webgl2") ?? canvas.getContext("webgl");
    if (!gl) throw new Error("no WebGL context on progressive canvas");
    const ext = gl.getExtension("WEBGL_lose_context");
    if (!ext) throw new Error("WEBGL_lose_context unavailable");
    // Persist the ext object: once loseContext() fires the context is LOST and
    // a FRESH getExtension("WEBGL_lose_context") returns null, so the restore
    // hook must be reused from THIS object (see restoreWebglContext).
    window.__dfLoseContextExt = ext;
    ext.loseContext();
    return true;
  });
}

export async function restoreWebglContext(page) {
  return page.evaluate(() => {
    const canvas = document.querySelector("canvas.progressive-canvas");
    if (!canvas) throw new Error("progressive canvas not found");
    const gl = canvas.getContext("webgl2") ?? canvas.getContext("webgl");
    if (!gl) throw new Error("no WebGL context on progressive canvas");
    // Reuse the ext persisted by loseWebglContext: on a LOST context a fresh
    // getExtension("WEBGL_lose_context") returns null — the exact crash the
    // 05:43 run hit. Fall back to a fresh query only if none was persisted.
    const ext = window.__dfLoseContextExt ?? gl.getExtension("WEBGL_lose_context");
    if (!ext) throw new Error("WEBGL_lose_context unavailable");
    ext.restoreContext();
    return true;
  });
}

// Screen Y (CSS px within the region) of the row at DFS index `index`.
export function rowScreenY(index, cam) {
  return index * 80 * cam.cameraScale - cam.worldTop * cam.cameraScale;
}

// Scale-aware clipped-edge evidence:
//  - measures canvas CSS box vs backing buffer (scale per axis);
//  - pans so a row straddles the BOTTOM edge (worldTop mod 80 in (248,320));
//  - edge band (bottom strip, card x-zone) must contain non-background pixels
//    (the clipped card touches the edge);
//  - gap control (right band beyond card extent at depth<=3: x > 712*scaleX)
//    must be clean background;
//  - optionally verifies a row whose PARENT IS OUTSIDE the window still
//    renders: the accessible .band-list DOM row sits BELOW the canvas (its
//    bounding rect is NEVER canvas-local), so the GL screen position is
//    predicted from the row's TRUSTED expected DFS index (pitch 80, row height
//    72, live scale/worldTop), the ACTUAL stable hit-id rect is compared to
//    that prediction (<=4px), and the pixel band is sampled at the predicted
//    canvas-local position — never from below-canvas DOM coordinates.
export async function clippedEdgeEvidence(page, {
  worldTop = 280,
  minEdgeFill = 40,
  parentId = null,
  expectedIndex = null,
} = {}) {
  // Snap to a safe row phase (+40) so the bottom-edge band always lands
  // inside a card (rows: [i*80, i*80+72], gap [72,80]) regardless of canvas
  // height; the caller's worldTop only selects the region.
  const snapped = Math.floor(worldTop / 80) * 80 + 40;
  await panToExactWorldTop(page, snapped);
  await settleCamera(page);
  const geom = await page.evaluate(() => {
    const canvas = document.querySelector("canvas.progressive-canvas");
    const r = canvas.getBoundingClientRect();
    return {
      cssW: r.width, cssH: r.height,
      bufW: canvas.width, bufH: canvas.height,
      dpr: window.devicePixelRatio || 1,
    };
  });
  const scaleX = geom.cssW / (geom.bufW / geom.dpr);
  const scaleY = geom.cssH / (geom.bufH / geom.dpr);
  // --- REAL LIST-mode GL FRAMEBUFFER capture (bounded temporary observer) ---
  // The compact-slot edge proof needs the canvas's OWN rendered pixels. Under
  // F5 LIST mode the progressive canvas is `visibility:hidden` (the List
  // REPLACES the graph), the WebGL2 context has NO preserveDrawingBuffer and
  // drawing is ON DEMAND — a settled buffer is cleared after compositing and
  // el.screenshot() would capture the OVERLAPPING DOM band list (contaminated).
  // Instead we observe the ACTUAL rendered GL framebuffer in the SAME frame as
  // the draw (the only valid read window; e2e/m7/fold-paint.mjs precedent): a
  // bounded observer wraps the canvas INSTANCE's gl.drawArraysInstanced (counts
  // every draw, calls the native EXACTLY once) and window.requestAnimationFrame;
  // after the app's draw callback in that SAME rAF turn — before compositing
  // discards the buffer — it snapshots canvas.toDataURL() IFF the frame is at
  // the snapped target. A real tiny wheel pan AWAY then BACK to the exact
  // snapped target forces fresh on-demand draws (requestProgressiveDraw has NO
  // visibility gate — LIST mode draws the compact 80px slots via m6DrawSlots
  // even while hidden; onWheel preventDefault means the wheel pans the camera,
  // never the band list). The observer restores the EXACT original
  // own/prototype state. NO product hooks, NO DOM/CSS manipulation, NO fake
  // events. A missing read FAILS CLOSED; the evidence source is recorded.
  const camScale = (await cameraProbes(page))?.cameraScale ?? 1;
  await page.evaluate(({ target, tol }) => {
    const canvas = document.querySelector("canvas.progressive-canvas");
    const gl = canvas ? canvas.getContext("webgl2") : null;
    if (!gl) {
      window.__dfEdgeProbe = { error: "no webgl2 context on progressive canvas", getCaptured: () => null, restore: () => {} };
      return;
    }
    const hadOwnDraw = Object.prototype.hasOwnProperty.call(gl, "drawArraysInstanced");
    const origDraw = gl.drawArraysInstanced;
    const origRaf = window.requestAnimationFrame;
    let draws = 0;
    let lastDraws = draws;
    let captured = null;
    const readWorldTop = () => {
      const r = document.querySelector("[data-region='progressive']");
      if (!r) return null;
      const v = r.getAttribute("data-world-top");
      return v === null || v === "" ? null : Number(v);
    };
    // Wrap the INSTANCE method: count every draw, call the native EXACTLY once.
    gl.drawArraysInstanced = function (...args) {
      draws += 1;
      return origDraw.apply(this, args);
    };
    // Same-frame capture: after the app's rAF callback (the scene draw) runs,
    // if draws advanced AND the frame sits at the snapped target, snapshot the
    // framebuffer via toDataURL BEFORE compositing discards it.
    window.requestAnimationFrame = function (cb) {
      return origRaf.call(window, function (t) {
        const r = cb(t);
        try {
          if (draws !== lastDraws) {
            lastDraws = draws;
            if (captured === null) {
              const wt = readWorldTop();
              if (wt !== null && Math.abs(wt - target) < tol) {
                captured = { dataUrl: canvas.toDataURL("image/png"), worldTop: wt };
              }
            }
          }
        } catch (e) { /* capture fault: fail closed (captured stays null) */ }
        return r;
      });
    };
    window.__dfEdgeProbe = {
      getCaptured: () => captured,
      error: null,
      restore: () => {
        window.requestAnimationFrame = origRaf;
        if (hadOwnDraw) gl.drawArraysInstanced = origDraw;
        else delete gl.drawArraysInstanced; // drop the own prop -> prototype again
      },
    };
  }, { target: snapped, tol: 0.5 });
  // Real tiny wheel pan AWAY then BACK to the exact snapped target. The
  // settleCamera between the two guarantees the away camera state is processed
  // (no coalescing to a no-op), so the BACK pan is a genuine camera change that
  // redraws AT the target — the frame the observer captures. Real input only;
  // bounded waits. The observer is torn down in a finally so a fault ANYWHERE
  // in the gesture/wait window can never LEAK the wrapped rAF / GL method into
  // later checks.
  const awayWorld = 6; // world px away from target (> tol) so the away frame is never captured
  let capturedInfo = null;
  let observerError = null;
  let awayWorldTop = null;
  try {
    await wheelPan(page, -awayWorld * camScale);
    await settleCamera(page);
    // OBSERVE the AWAY state: the wheel pan must GENUINELY move worldTop off
    // the target, so the away frame is off-target and the BACK pan is a real
    // camera change that redraws AT the target (the captured frame).
    awayWorldTop = (await cameraProbes(page))?.worldTop ?? null;
    await wheelPan(page, awayWorld * camScale);
    // Bounded wait for the at-target framebuffer capture + Live phase + valid
    // hit geometry (the scene must be live and publishing real hit rects).
    const edgeDeadline = Date.now() + 8000;
    while (Date.now() < edgeDeadline) {
      const p = await cameraProbes(page);
      const probe = await page.evaluate(() =>
        window.__dfEdgeProbe
          ? { captured: window.__dfEdgeProbe.getCaptured(), error: window.__dfEdgeProbe.error ?? null }
          : null);
      const hits = await hitRects(page);
      if (probe !== null && probe.error !== null) { observerError = probe.error; break; }
      if (probe !== null && probe.captured !== null && p !== null
          && p.phase === "live" && hits.length > 0) {
        capturedInfo = probe.captured;
        break;
      }
      await new Promise((r) => setTimeout(r, 100));
    }
  } finally {
    // Restore the EXACT original own/prototype state (always, even on fault).
    await page.evaluate(() => {
      if (window.__dfEdgeProbe) {
        try { window.__dfEdgeProbe.restore(); } catch (e) { /* best effort */ }
        delete window.__dfEdgeProbe;
      }
    });
  }
  const evidenceSource =
    "list-mode GL framebuffer via bounded same-frame draw observer " +
    "(instance gl.drawArraysInstanced wrapped, native called once; " +
    "canvas.toDataURL snapshotted in the draw's own rAF turn; restored)";
  // FAIL CLOSED if the away/back were not genuinely observed: the AWAY pan
  // must have moved worldTop off the target, AND the at-target capture (BACK)
  // must have been obtained. Without both, the framebuffer read did not
  // witness a real away-and-back redraw at the target.
  const awayExpected = snapped - awayWorld;
  const awayObserved = awayWorldTop !== null && Math.abs(awayWorldTop - awayExpected) < 2;
  const backObserved = capturedInfo !== null && typeof capturedInfo.dataUrl === "string";
  if (!awayObserved || !backObserved) {
    return {
      ok: false,
      error: "list-mode GL framebuffer away/back not observed " +
        `(away worldTop=${awayWorldTop ?? "null"} expected≈${awayExpected}±2, ` +
        `back at-target captured=${backObserved}` +
        (observerError !== null ? `; observer error=${observerError}` : "") +
        `) — compact-slot edge pixels cannot be proven non-invasively`,
      evidenceSource,
      clipped: false, edgeFill: 0, edgeNonBg: 0, edgeTotal: 0,
      gap: { nonBg: 0, total: 0, clean: false },
      parentOutside: null,
    };
  }
  const shot = Buffer.from(capturedInfo.dataUrl.split(",")[1] ?? "", "base64");
  const { decodePng, sampleRegion } = await import("./png.mjs");
  const pix = decodePng(shot);
  const sx = pix.width / geom.cssW;
  const sy = pix.height / geom.cssH;
  // Bottom edge band: last 8 CSS px of the canvas, x in the card zone.
  const edge = sampleRegion(shot,
    Math.floor(0), Math.floor((geom.cssH - 8) * sy),
    Math.floor(600 * sx), Math.floor(geom.cssH * sy),
    GL_CLEAR_BG, { threshold: 12 });
  // Gap control: right band beyond any card at depth <= 3 (indent 72 + 640).
  const gap = sampleRegion(shot,
    Math.floor(760 * sx), Math.floor(0),
    Math.floor(Math.min(geom.cssW - 1, 900) * sx), Math.floor(geom.cssH * sy),
    GL_CLEAR_BG, { threshold: 12 });
  const out = {
    ok: true,
    evidenceSource,
    clipped: edge.nonBg >= minEdgeFill,
    edgeFill: edge.nonBg / Math.max(1, edge.total),
    edgeNonBg: edge.nonBg,
    edgeTotal: edge.total,
    gap: { nonBg: gap.nonBg, total: gap.total, clean: gap.nonBg === 0 },
    scaleX, scaleY, sx, sy,
    worldTop: (await cameraProbes(page)).worldTop,
  };
  if (parentId !== null) {
    // The row whose parent is OUTSIDE the window must render. The accessible
    // .band-list DOM row sits BELOW the canvas, so its bounding rect is NEVER
    // canvas-local and must NOT be used as a canvas position. Instead: confirm
    // the DOM row exists, predict the GL screen position from the row's
    // TRUSTED expected DFS index (pitch 80, row height 72, live scale/worldTop),
    // compare the ACTUAL stable hit-id rect to that prediction (<=4px), and
    // sample the pixel band at the predicted canvas-local position.
    const inDom = await page.evaluate((pid) =>
      document.querySelector(`[data-m2-id='${pid}']`) !== null, parentId);
    const cam = await cameraProbes(page);
    const predictedTop = expectedIndex !== null ? rowScreenY(expectedIndex, cam) : null;
    const cardHeight = 72 * cam.cameraScale;
    const hit = await hitRectFor(page, parentId);
    const hitDrift = (hit !== null && predictedTop !== null)
      ? Math.abs(hit.y - predictedTop) : null;
    let rowPixels = null;
    if (inDom && hit !== null && hitDrift !== null && hitDrift <= 4 &&
        predictedTop >= 0 && predictedTop + cardHeight <= geom.cssH) {
      // Canvas-local predicted band (CSS -> shot pixels).
      const y0 = Math.max(0, Math.floor(predictedTop * sy));
      const y1 = Math.min(pix.height, Math.ceil((predictedTop + cardHeight) * sy));
      if (y1 > y0) {
        rowPixels = sampleRegion(shot,
          Math.floor(40 * sx), y0,
          Math.floor(560 * sx), y1,
          GL_CLEAR_BG, { threshold: 12 });
      }
    }
    out.parentOutside = {
      parentId, inDom, expectedIndex, predictedTop, cardHeight, hit, hitDrift, rowPixels,
    };
    if (!inDom) {
      out.ok = false;
      out.error = `row ${parentId} not in DOM`;
    } else if (predictedTop === null) {
      out.ok = false;
      out.error = `no trusted expected index for ${parentId}`;
    } else if (hit === null) {
      out.ok = false;
      out.error = `no stable hit-id for ${parentId}`;
    } else if (hitDrift > 4) {
      out.ok = false;
      out.error = `hit ${parentId} y=${hit.y} drifts ${hitDrift.toFixed(1)}px from predicted ${predictedTop.toFixed(1)} (expectedIndex=${expectedIndex}, worldTop=${cam.worldTop}, scale=${cam.cameraScale})`;
    }
  }
  return out;
}

// ---------------------------------------------------------------------------
// SQL evidence helpers (independent of the browser and the raw protocol).
// ---------------------------------------------------------------------------

// Eligible DFS order for an actor (server parity: NOT chain_hidden + Read
// grant). Bounded to the fixture scale; NOT a whole-forest download in the
// window/zoom cases (those use sqlWindowPage instead).
export async function flatOrder(pg, { forestId = FOREST, actor = "ana" } = {}) {
  const out = await pg.sql(
    `SELECT n.node_id FROM node_flat n
     WHERE n.forest_id = '${forestId}' AND NOT n.chain_hidden
       AND EXISTS (SELECT 1 FROM membership_grants mg
                   WHERE mg.forest_id = n.forest_id AND mg.actor_id = '${actor}'
                     AND mg.workspace_id = n.workspace_id AND mg.permission = 'Read')
     ORDER BY n.root_sort_key ASC, n.root_id ASC, n.path ASC`);
  return out.length === 0 ? [] : out.split("\n");
}

export async function flatRow(pg, nodeId) {
  const out = await pg.sql(
    `SELECT n.node_id, n.root_sort_key, n.root_id, n.path, n.depth, n.parent_id,
            n.conversation_id, n.severity, n.birth, n.vdc, n.latest_activity,
            n.hidden, n.chain_hidden
     FROM node_flat n WHERE n.node_id = '${nodeId}'`);
  if (out.length === 0) return null;
  const [nodeId2, rk, rid, path, depth, parentId, conv, sev, birth, vdc, act, hidden, chain] =
    out.split("|");
  return {
    nodeId: nodeId2, rootSortKey: Number(rk), rootId: rid, path,
    depth: Number(depth), parentId: parentId === "" ? null : parentId,
    conversationId: conv, severity: Number(sev), birth: Number(birth),
    vdc: Number(vdc), latestActivity: Number(act),
    hidden: hidden === "t", chainHidden: chain === "t",
  };
}

export async function nodeSeverity(pg, nodeId) {
  const out = await pg.sql(
    `SELECT severity FROM nodes WHERE node_id = '${nodeId}'`);
  return out.length === 0 ? null : Number(out.trim());
}

export async function nodeExists(pg, nodeId) {
  const out = await pg.sql(
    `SELECT count(*) FROM nodes WHERE node_id = '${nodeId}'`);
  return Number(out.trim()) > 0;
}

// Journal evidence: rows + schema/cause/consistency validation, SQL-scoped
// (independent of server metrics). Topology causes never advance claim_rev
// (PgStore.topologyChange parity): rev_before == rev_after == conversation
// claim_rev at insert time.
export async function journalEvidence(pg, { forestId = FOREST } = {}) {
  const out = await pg.sql(
    `SELECT j.seq, j.conversation_id, j.op, j.rev_before, j.rev_after,
            COALESCE(j.owner_after, ''), j.commit_head
     FROM journal j WHERE j.forest_id = '${forestId}' ORDER BY j.seq`);
  const rows = out.length === 0 ? [] : out.split("\n").map((line) => {
    const [seq, conv, op, rb, ra, owner, head] = line.split("|");
    return {
      seq: Number(seq), conversationId: conv, op,
      revBefore: Number(rb), revAfter: Number(ra),
      ownerAfter: owner, commitHead: Number(head),
    };
  });
  // Schema checks.
  const heads = rows.map((r) => r.commitHead);
  const uniqueHeads = new Set(heads).size === heads.length;
  const monotoneHeads = heads.every((h, i) => i === 0 || h > heads[i - 1]);
  // Cause vocabulary (fixture-validated): every op must be one of the causes
  // the fixture/server emits; unknown causes fail loudly.
  const allowed = new Set([
    "node-upsert", "node-remove", "severity", "test.fixture.grow",
    "test.history", "test.hide",
  ]);
  const badCauses = rows.filter((r) => !allowed.has(r.op)).map((r) => `${r.seq}:${r.op}`);
  // Topology parity: rev_before == rev_after for every row (claim revs only
  // move through the M1 command path, which the fixture never exercises here).
  const revDrift = rows.filter((r) => r.revBefore !== r.revAfter).map((r) => r.seq);
  // owner_after must match the conversation's current owner (or be empty when
  // the conversation has no owner).
  const ownerMismatch = [];
  for (const r of rows) {
    const own = await pg.sql(
      `SELECT COALESCE(owner_id, '') FROM conversations WHERE conversation_id = '${r.conversationId}'`);
    const cur = own.length === 0 ? "" : own.trim();
    if (r.ownerAfter !== cur) ownerMismatch.push(`${r.seq}:${r.conversationId}`);
  }
  return {
    rows, uniqueHeads, monotoneHeads, badCauses, revDrift, ownerMismatch,
    ok: uniqueHeads && monotoneHeads && badCauses.length === 0 &&
      revDrift.length === 0 && ownerMismatch.length === 0,
  };
}

export async function journalCount(pg, { forestId = FOREST } = {}) {
  const out = await pg.sql(
    `SELECT count(*) FROM journal WHERE forest_id = '${forestId}'`);
  return Number(out.trim());
}

export async function journalCommitHeads(pg, { forestId = FOREST } = {}) {
  const out = await pg.sql(
    `SELECT DISTINCT commit_head FROM journal WHERE forest_id = '${forestId}' ORDER BY commit_head`);
  return out.length === 0 ? [] : out.split("\n").map(Number);
}

// Bounded SQL polling (no sleeps beyond the poll interval; fails loudly).
export async function waitSql(pg, description, predicate, { timeoutMs = 15000, pollMs = 200 } = {}) {
  const deadline = Date.now() + timeoutMs;
  let lastErr = null;
  while (Date.now() < deadline) {
    try {
      const v = await predicate();
      if (v) return v;
    } catch (err) {
      lastErr = err;
    }
    await new Promise((r) => setTimeout(r, pollMs));
  }
  throw new Error(`waitSql: ${description} not satisfied${lastErr ? ` (last error: ${lastErr.message})` : ""}`);
}

// Sanitized error detail for catch blocks. RawWsClient rejects with PLAIN
// objects — {status, body} on a non-101 upgrade, {error} on a socket error —
// and close info is {code, reason}. String() on those yields "[object Object]"
// (losing the cause) and a raw dump could expose a private response body, so
// extract ONLY a short status/code/reason/error, never the whole object.
export function errDetail(err) {
  if (err instanceof Error) return err.message;
  if (err && typeof err === "object") {
    const parts = [];
    if (err.status !== undefined) parts.push(`status=${err.status}`);
    if (err.code !== undefined) parts.push(`code=${err.code}`);
    const reason = err.reason ?? err.error;
    if (reason !== undefined) parts.push(`reason=${String(reason).slice(0, 160)}`);
    if (parts.length > 0) return parts.join(" ");
  }
  return String(err);
}

// The DOM visible slice must be a CONTIGUOUS slice of the expected DFS order
// (no blank seams, no duplicates, no reordering).
export function assertContiguousSlices(samples, expected, { where = "window" } = {}) {
  if (samples.length === 0) throw new Error(`${where}: empty visible slice`);
  const pos = new Map();
  expected.forEach((id, i) => pos.set(id, i));
  let prev = -1;
  const seen = new Set();
  for (const id of samples) {
    const p = pos.get(id);
    if (p === undefined) {
      throw new Error(`${where}: visible row ${id} not in expected DFS order`);
    }
    if (seen.has(id)) throw new Error(`${where}: duplicate visible row ${id}`);
    seen.add(id);
    if (p <= prev) {
      throw new Error(`${where}: visible order break at ${id} (pos ${p} <= prev ${prev})`);
    }
    prev = p;
  }
  // Contiguity: positions must form an arithmetic run with step 1.
  const positions = samples.map((id) => pos.get(id));
  for (let i = 1; i < positions.length; i++) {
    if (positions[i] !== positions[i - 1] + 1) {
      throw new Error(`${where}: visible slice not contiguous: gap between ${samples[i - 1]} (${positions[i - 1]}) and ${samples[i]} (${positions[i]})`);
    }
  }
  return true;
}

// Adjacent-window overlap agreement: rows present in BOTH window reads must
// agree on identity AND relative order (no seam corruption across windows).
export function assertAdjacentWindowsAgree(w1, w2, { where = "adjacent windows" } = {}) {
  const o1 = w1.rows ?? w1;
  const o2 = w2.rows ?? w2;
  const s1 = new Set(o1);
  const s2 = new Set(o2);
  const overlap = o1.filter((id) => s2.has(id));
  if (overlap.length === 0) {
    throw new Error(`${where}: adjacent windows share no rows (seam risk): ${JSON.stringify({ n1: o1.length, n2: o2.length })}`);
  }
  const rel1 = overlap.map((id) => o1.indexOf(id));
  const rel2 = overlap.map((id) => o2.indexOf(id));
  for (let i = 1; i < overlap.length; i++) {
    if (rel1[i] - rel1[i - 1] !== rel2[i] - rel2[i - 1]) {
      throw new Error(`${where}: overlap order disagreement at ${overlap[i]}: window1 offsets ${rel1[i - 1]}->${rel1[i]}, window2 offsets ${rel2[i - 1]}->${rel2[i]}`);
    }
  }
  return { overlapCount: overlap.length, overlap };
}

// Runtime arm/disarm of a fault slot (post-load).
export async function armFault(page, slotName, filter = {}) {
  return page.evaluate(([s, f]) => window.__dfFaultArm(s, f), [slotName, filter]);
}
export async function disarmFault(page, slotName) {
  return page.evaluate((s) => window.__dfFaultDisarm(s), slotName);
}
