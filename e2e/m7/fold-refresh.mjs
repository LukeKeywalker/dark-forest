// DarkForest MAC-R1 — fold-parent drift repro driver (`e2e/m7/fold-refresh.mjs`).
// Owner: THIS FILE ONLY. User-observed: fold parent drift on Mac Chrome (Ana,
// real PgStore/WS) on plain late updates at ~900ms while the actual root is
// folded/open. `makeFoldRefresh` RETURNS THE ASYNC `refresh()` FUNCTION ITSELF
// (caller: `const refresh = await makeFoldRefresh(...); await refresh();`),
// callable 18+ times at ~900ms; each call is ONE genuine authorized producer
// batch plus ONE combined read-only SQL verification (one psql process).
//
// WHY NOT A METADATA FIELD (statically proven, alternative used per the
// explicit MAC-R1 fallback directive):
//   * `server/M2Diff.scala shapeChanged` diffs only state/born/parent/
//     conversation/assignment/badge/topLevelCanvas/depth/severity/folded/
//     `info` (the TEN closed RunInfo fields)/aggregates; `core/RunInfo.scala`
//     carries no metadata — the closed MetadataField vocabulary (model/
//     workspace/branch/worktree/revision/git_observed_at/summary) NEVER
//     reaches an M2 row, so a metadata-only ingest produces NO m2.patch.
//   * ALTERNATIVE (real producer field, no bypass): a `usage` late update on
//     the fixture's selected root changes RunInfo.used -> shapeChanged(info)
//     -> a genuine `m2.patch` Upsert on the live WS lane. It alters NO
//     geometry, order, state, time sorting, selection or claim. Grammar is
//     the frozen REAL-3 producer wire (e2e/m6/real-fixture.mjs ev():
//     {id, node, t, kind, data}; ids /^[A-Za-z0-9._:-]{1,256}$/; t is epoch
//     SECONDS; distinct ids = new events, never replays).
//
// CANONICAL IDS (e2e/harness/m6real.mjs 362-386 discipline): fixture
//   .conversationId is the RAW uuid suffix while fixture.selectedId is
//   "canvas:"+uuid — EVERY conversations/nodes/audit/journal lookup uses the
//   FULL canonical `canvas:<uuid>` (fixture.selectedId). The ingested event
//   node IS that full canvas id.
//
// PROJECTION FORMAT (verified): `ingest_nodes.record` is canonical
//   ProducerJson.encodeNode JSON; an amount field encodes as
//   {"kind":"amount","value":<num>} under `fields` (encodeClock/
//   encodeFieldValue), so the live used value is read as
//   `record::jsonb #>> '{fields,used,value,value}'`.
//
// HOW THE TEST AWAITS THE LIVE PATCH (coordination note):
//   Raw lane: e2e/harness/m2.mjs `connectRawM2(server, actor)` then
//   `watchWindowRaw(client, { anchor: fixture.selectedId })` (frame
//   `m2.watch`, acked) — each refresh's server-side commit surfaces as an
//   `m2.patch` frame: `client.nextText((f) => f.type === "m2.patch" &&
//   f.subId === subId, timeoutMs)`; ops carry an `upsert` for
//   fixture.selectedId (M2Codec "m2.patch"). Browser lane: the app socket
//   delivers the same ops; DOM assertion on the inspector info block works.
//   Deterministic non-WS barrier: refresh() ok:true already means the commit
//   is durable (204 + bridge row + record field) before the patch is awaited.
//
// INVARIANTS per call (fail closed): HTTP 204; the durable node_events bridge
//   row for THIS event id exists; the baseline captured ONCE inside
//   makeFoldRefresh (BEFORE the first click) is preserved: conversation
//   owner/rev/status (owner via coalesce(owner_id,'free') — never empty),
//   forest node count, conversation count. Returned {ok, detail, used} lets
//   the caller compare the live used value across refreshes. No tokens ever
//   recorded/logged; no fake app hooks; read-only SQL only.

import { postIngest } from "../harness/ingest.mjs";

const m7fErr = (msg) => new Error(`fold-refresh: ${msg}`);
const EVENT_ID_RE = /^[A-Za-z0-9._:-]{1,256}$/;
const CANVAS_CONV_RE = /^canvas:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const FOREST = "main";

function safeId(value) {
  const s = String(value ?? "");
  if (!/^[A-Za-z0-9._:-]{1,256}$/.test(s)) throw m7fErr(`unsafe id rejected: ${s.slice(0, 40)}`);
  return s;
}

/**
 * Build the fold-refresh driver.
 * @param {object} p { server, producerToken, fixture, pg }
 * @returns {Promise<(n?: number) => Promise<{ok: boolean, detail: string, used: number|null}>>}
 *   THE refresh function itself (not a wrapper object).
 */
export async function makeFoldRefresh({ server, producerToken, fixture, pg } = {}) {
  for (const [name, value] of Object.entries({ server, pg, fixture })) {
    if (value == null) throw m7fErr(`required parameter missing: ${name}`);
  }
  if (typeof producerToken !== "string" || producerToken.length === 0
      || producerToken.length > 512 || /[\r\n]/.test(producerToken)) {
    throw m7fErr("producerToken must be a non-empty synthetic string without newlines");
  }
  const selectedId = fixture?.selectedId;
  if (typeof selectedId !== "string" || !CANVAS_CONV_RE.test(selectedId)) {
    throw m7fErr(`fixture.selectedId is not a canonical canvas node id: ${String(selectedId).slice(0, 60)}`);
  }
  const frozenNow = fixture?.frozenNowSeconds;
  if (typeof frozenNow !== "number" || !Number.isFinite(frozenNow) || frozenNow <= 0) {
    throw m7fErr("fixture.frozenNowSeconds missing/invalid (deterministic clock required)");
  }
  // CANONICAL id for EVERY lookup and for the ingested event node (m6real
  // 362-386): the FULL "canvas:<uuid>" — never the raw uuid suffix.
  const canonicalId = safeId(selectedId);

  // ONE combined read-only query (ONE psql process per call): conversation
  // invariants + forest counts (+ optionally the bridge count and the live
  // `used` field of the projected record). coalesce(owner_id,'free') so the
  // owner column is never empty.
  const combinedQuery = (bridgeEventId) => `
    SELECT coalesce(c.owner_id, 'free'), c.claim_rev::text, c.status,
           (SELECT count(*) FROM nodes WHERE forest_id = '${FOREST}'),
           (SELECT count(*) FROM conversations WHERE forest_id = '${FOREST}')
           ${bridgeEventId ? `,
           (SELECT count(*) FROM node_events
              WHERE node_id = '${canonicalId}' AND ingest_event_id = '${safeId(bridgeEventId)}'),
           (SELECT (record::jsonb #>> '{fields,used,value,value}') FROM ingest_nodes
              WHERE forest_id = '${FOREST}' AND node_id = '${canonicalId}')` : ""}
      FROM conversations c
     WHERE c.conversation_id = '${canonicalId}'`;

  const parseRow = (row) => ({
    owner: row?.[0] ?? null, rev: row?.[1] ?? null, status: row?.[2] ?? null,
    nodes: row?.[3] != null ? Number(row[3]) : NaN,
    conversations: row?.[4] != null ? Number(row[4]) : NaN,
    bridge: row?.[5] != null ? Number(row[5]) : NaN,
    used: row?.[6] != null && row[6] !== "" ? Number(row[6]) : null,
  });

  // Baseline: ONE combined query, captured NOW (before the first click).
  const baselineRow = parseRow(await pg.sqlRow(combinedQuery(null)));
  if (baselineRow.owner == null || Number.isNaN(baselineRow.nodes) || Number.isNaN(baselineRow.conversations)) {
    throw m7fErr(`baseline unavailable: ${JSON.stringify(baselineRow)}`);
  }
  const baseline = baselineRow;

  let calls = 0;

  // THE refresh function (returned directly by makeFoldRefresh).
  async function refresh() {
    calls += 1;
    const n = calls;
    try {
      // ONE genuine producer event: a `usage` late update on the selected
      // root. Deterministic facts: distinct frozen-grammar id, instant
      // strictly ABOVE the frozen clock (seconds), used = base + n (bounded,
      // monotone; never touching capacity/input/output/state).
      const eventId = `m7fold-r${String(n).padStart(3, "0")}-usage`;
      if (!EVENT_ID_RE.test(eventId)) throw m7fErr(`internal: bad event id ${eventId}`);
      const t = frozenNow + n;
      const used = 1000 + n;
      const event = { id: eventId, node: canonicalId, t, kind: "usage", data: { used } };
      const status = await postIngest(server, producerToken, [event]);
      if (status !== 204) {
        return { ok: false, used: null, detail: `refresh ${n}: ingest status ${status} (expected 204)` };
      }
      // ONE combined verification query (ONE psql process): bridge row +
      // live used field + every baseline invariant.
      const parsed = parseRow(await pg.sqlRow(combinedQuery(eventId)));
      const bridgeOk = parsed.bridge === 1;
      const usedOk = parsed.used !== null && parsed.used === used;
      const invariantsOk = parsed.owner === baseline.owner
        && parsed.rev === baseline.rev && parsed.status === baseline.status
        && parsed.nodes === baseline.nodes && parsed.conversations === baseline.conversations;
      const ok = bridgeOk && usedOk && invariantsOk;
      return {
        ok,
        used: parsed.used,
        detail: ok
          ? `refresh ${n}: 204; bridge 1 for ${eventId}; used=${parsed.used}; ` +
            `owner='${parsed.owner}' rev='${parsed.rev}' status='${parsed.status}' counts unchanged`
          : `refresh ${n}: FAIL bridge=${parsed.bridge}(want 1) used=${parsed.used}(want ${used}) ` +
            `owner='${parsed.owner}'/'${baseline.owner}' rev='${parsed.rev}'/'${baseline.rev}' ` +
            `status='${parsed.status}'/'${baseline.status}' nodes=${parsed.nodes}/${baseline.nodes} ` +
            `conversations=${parsed.conversations}/${baseline.conversations}`,
      };
    } catch (err) {
      // Fail closed; never leak the token or any private state in the detail.
      return { ok: false, used: null, detail: `refresh ${n}: ${String(err?.message ?? err).slice(0, 200)}` };
    }
  }

  return refresh;
}

export default makeFoldRefresh;
