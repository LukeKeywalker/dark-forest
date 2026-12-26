// Pure contract tests pinning the scale harness against the ACTUAL server /
// wire sources (read-only, deterministic — no stack touched). If a field is
// renamed or the ACK contract changes, these tests fail HERE, before any live
// run can silently mis-ACK.
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import * as C from "../harness/config.mjs";

const REPO = path.resolve(new URL(".", import.meta.url).pathname, "../../..");
const read = (rel) => fs.readFileSync(path.join(REPO, rel), "utf8");

const METRICS_SRC = "server/src/main/scala/darkforest/server/M2Metrics.scala";
const PROTOCOL_SRC = "wire/src/main/scala/darkforest/wire/M2Protocol.scala";
const PROJECTION_SRC = "wire/src/main/scala/darkforest/wire/m2/M2Projection.scala";
const SESSION_SRC = "server/src/main/scala/darkforest/server/M2Session.scala";
const STREAM_SRC = "browser/src/main/scala/darkforest/browser/M2Stream.scala";

test("every METRIC_FIELDS name exists in M2Metrics snapshotJson", () => {
  const src = read(METRICS_SRC);
  const snapshotBlock = src.slice(src.indexOf("def snapshotJson"));
  assert.ok(snapshotBlock.length > 0, "snapshotJson not found in M2Metrics.scala");
  for (const f of C.METRIC_FIELDS) {
    assert.match(snapshotBlock, new RegExp(`"${f}"\\s*->`),
      `metric field ${f} missing from snapshotJson — the harness would poll a ghost field`);
  }
  // And the harness list must not contain fields the server does not publish.
  const published = [...snapshotBlock.matchAll(/"([A-Za-z]+)"\s*->/g)].map((m) => m[1]);
  for (const f of C.METRIC_FIELDS) {
    assert.ok(published.includes(f), `${f} not published by the server`);
  }
  assert.equal(C.METRIC_FIELDS.length, published.length,
    "harness METRIC_FIELDS must cover EXACTLY the published snapshot fields");
});

test("metrics names used by the zero-for-healthy set exist", () => {
  const src = read(METRICS_SRC);
  for (const f of C.METRIC_ZERO_FOR_HEALTHY) {
    assert.ok(C.METRIC_FIELDS.includes(f), `${f} must be a published field`);
    assert.match(src, new RegExp(`"${f}"\\s*->`));
  }
});

test("metrics ABI: snapshot values are NUMERIC (num() wraps every field — C's current ABI)", () => {
  const src = read(METRICS_SRC);
  // The numeric helper: ujson.Num(double) — every snapshot field goes through it.
  assert.match(src, /private def num\(v: Long\): ujson\.Num = ujson\.Num\(v\.toDouble\)/);
  const snapshotBlock = src.slice(src.indexOf("def snapshotJson"));
  const fieldLines = [...snapshotBlock.matchAll(/"([A-Za-z]+)"\s*->\s*([^,\n]+)/g)];
  assert.ok(fieldLines.length >= C.METRIC_FIELDS.length);
  for (const [, , expr] of fieldLines) {
    assert.match(expr.trim(), /^num\(/, `snapshot field value must be numeric via num(): ${expr.trim()}`);
  }
});

test("wire contract: opened/chunk carry watermark; patch carries through; ready is a control frame", () => {
  const src = read(PROTOCOL_SRC);
  // Opened and Chunk frames declare a `watermark` field (NOT `through`).
  const opened = src.slice(src.indexOf("case Opened("), src.indexOf("case Ready("));
  assert.match(opened, /watermark: Counter/);
  assert.doesNotMatch(opened, /through: Counter/);
  // Patch declares base/next/through.
  const patch = src.slice(src.indexOf("case Patch("), src.indexOf("case HistoryPage("));
  assert.match(patch, /base: Counter/);
  assert.match(patch, /next: Counter/);
  assert.match(patch, /through: Counter/);
  // Ready has NO through/ack field (control frame, never credited).
  const ready = src.slice(src.indexOf("case Ready("), src.indexOf("case Patch("));
  assert.match(ready, /watermark: Counter/);
  assert.doesNotMatch(ready, /through: Counter/);
  // Applied ACK carries subId/generation/through/bytes.
  const applied = src.slice(src.indexOf("case Applied("), src.indexOf("enum M2ServerFrame"));
  assert.match(applied, /through: Counter/);
  assert.match(applied, /bytes: Int/);
  // SEMANTIC (not comment) ACK-value source — the shared wire projection
  // (JVM+JS): the HISTORY ACK through is the Zero counter ("0") in CODE, and
  // window ACKs pop the OLDEST pending per-frame (through, bytes) pair FIFO.
  const proj = read(PROJECTION_SRC);
  assert.match(proj, /private val Zero: Counter = Counter\.of\("0"\)\.get/);
  assert.match(proj, /Some\(\(subId, gen, Zero, bytes\)\)/,
    "takeHistoryAck must emit through Zero (\"0\") in code");
  assert.match(proj, /case \(through, bytes\) :: rest =>\s*\n\s*\(state\.copy\(pendingWindowAcks = rest\), Some\(\(through, bytes\)\)\)/,
    "takeWindowAck must pop the oldest pending per-frame ACK (strict FIFO)");
});

test("server source: strict FIFO EXACT ACK matching + ready never credited + stall disconnect", () => {
  const src = read(SESSION_SRC);
  // C's ACK-ledger fix: EXACT through AND exact bytes (no <= relaxation). A
  // later entry with the same bytes NEVER matches out of order; a
  // future/incorrect through never matches; only the FIRST outstanding entry
  // for the exact slot/tag is a candidate (independent window/history FIFOs).
  assert.match(src, /entry\.through == throughLong && entry\.bytes == frame\.bytes/,
    "ACK matching must be EXACT on through AND bytes");
  assert.match(src, /st\.creditLedger\.indexWhere \{ entry =>/,
    "only the first outstanding entry is a candidate (strict FIFO)");
  // Foreign or superseded slots release NOTHING:
  assert.match(src, /if kind == null then \(st, false\)/);
  // An UNMATCHED ACK ONLY increments the mismatch counter — it releases nothing
  // and NEVER resets the stall deadline (the deadline resets ONLY on an exact match):
  assert.match(src, /case false => IO\(M2Metrics\.ackMismatch\(\)\)/);
  // A MATCHED ACK resets the stall deadline AND counts the matched bytes — and
  // ONLY on a successful exact match (never before validation):
  assert.match(src, /resetStallDeadline \*> IO\(M2Metrics\.ackBytesRecorded\(frame\.bytes\)\)/);
  const metricsSrc = read(METRICS_SRC);
  assert.match(metricsSrc, /def ackBytesRecorded\(bytes: Int\): Unit = ackBytes\.addAndGet\(bytes\.toLong\)/);
  // History ledger entries are created with through 0L — the client's
  // through="0" ACK matches EXACTLY; any other history through mismatches.
  assert.match(src, /CreditKind\.History, 0L, elig\)/,
    "history ledger entries must carry through 0L + the post-read eligibility");
  // Ready is emitted via emitControl (never credited/ACKed).
  assert.match(src, /emitControl\(M2ServerFrame\.Ready/);
  // Stalled-reader disconnect exists (close 1008 path).
  assert.match(src, /stalledDisconnect\(\)/);
  // Opened/chunk are enqueued with the DB head as the ledger `through`
  // (== the watermark sent in the frame) — the harness ACKs with the
  // watermark, which is exactly what the EXACT-match ledger expects.
  assert.match(src, /\(frame, tag, head\)/, "part ledger entries carry the head");
  // Patch exact-match compatibility (semantic): the patch frame's `through`
  // IS the ledger entry's through (both counterOf(head)):
  assert.match(src, /WsSession\.counterOf\(head\), slot\.params\.stage, operations/,
    "patch frame through must equal counterOf(head)");
  assert.match(src, /emitCredited\(patchFrame, tag, CreditKind\.Window, head, elig\)/,
    "patch ledger entry through must be head + per-frame eligibility");
  // Per-retry eligibility is RE-EVALUATED at the TOP of EACH reservation loop
  // iteration, BEFORE the state.modify reservation: ineligible => Stale (never
  // reserve/publish), so a credit wait can never publish a stale emission.
  assert.match(src, /eligible\.flatMap \{\s*\n\s*case false => IO\.pure\(CreditAcquire\.Stale\)\s*\n\s*case true =>\s*\n\s*state\.modify/);
});

test("browser reference client ACKs per-frame with actual UTF-8 bytes", () => {
  const src = read(STREAM_SRC);
  // SEMANTIC (not comment) pins: the window drain sends ONE Applied per
  // popped per-frame ACK (through + exact bytes), and the history drain does
  // the same on the history slot — a summed cross-frame ACK would match
  // nothing against the server's strict-FIFO exact ledger.
  assert.match(src, /val \(afterWinAck, winAck\) = M2Projection\.takeWindowAck\(projection\)/);
  assert.match(src, /send\(M2ClientFrame\.Applied\(windowSubId, windowGeneration, through, bytes\)\)/);
  assert.match(src, /val \(afterHistAck, histAck\) = M2Projection\.takeHistoryAck\(projection\)/);
  assert.match(src, /send\(M2ClientFrame\.Applied\(subId, gen, through, bytes\)\)/);
  assert.match(src, /while winDrain do/);
  assert.match(src, /while histDrain do/);
});

test("server source: workspace/grant revalidation uses ACTUAL current scope (C's fix)", () => {
  const src = read(SESSION_SRC);
  // The ACTUAL current workspace scope + grant vocabulary (workspacesFor /
  // grantsFor), NOT the handshake constants:
  assert.match(src, /\(deps\.reads\.workspacesFor\(actor\), deps\.reads\.grantsFor\(actor\)\)\.tupled/);
  // ANY lost workspace — even with other Read remaining — revokes the session:
  assert.match(src, /st\.workspacesAtWelcome\.exists\(ws => !currentWorkspaces\.contains\(ws\)\)/);
  // A lost Read grant revokes too:
  assert.match(src, /st\.grantsAtWelcome\.contains\("Read"\) && !grants\.contains\("Read"\)/);
  // Revocation purges BOTH slots and announces accessRevoked; the post-revocation
  // scope is ADOPTED so the purge does not repeat every revalidation window:
  assert.match(src, /logClose\("scopeRevoked"\) \*>\s*\n\s*accessRevokedPurge/);
  // Session expiry closes the socket for fresh authorization:
  assert.match(src, /logClose\("sessionExpired"\) \*>\s*\n\s*accessRevokedPurge \*> onTerminate\(CloseCodes\.Normal\)\.as\(false\)/);
  // A FAILED revalidation NEVER stamps the auth clock and NEVER revokes — it
  // marks the session UNCERTAIN (scopeUncertain = true) and stays retriable.
  // The old "swallow with IO.unit" (which recorded false progress) is GONE:
  assert.match(src, /logError\("revalidate", err\) \*>\s*\n\s*state\.update\(s => s\.copy\(scopeUncertain = true\)\)\.as\(false\)/);
  assert.doesNotMatch(src, /logError\("revalidate", err\) \*> IO\.unit/);
});

test("connection-count semantics: gauges increment on acquire, decrement on release", () => {
  const src = read(METRICS_SRC);
  assert.match(src, /activeConnections\.incrementAndGet\(\)/);
  assert.match(src, /activeConnections\.decrementAndGet\(\)/);
  assert.match(src, /activeWindowSubs\.incrementAndGet\(\)/);
  assert.match(src, /activeWindowSubs\.decrementAndGet\(\)/);
});

// ---------------------------------------------------------------------------
// Window-mask pins (coordinator directive: the validated mask must match the
// ACTUAL depth + overscan, labels per geometry chunk, and the EXPLAINs must
// mirror the current production keyset including the live ancestry-visibility
// path subplan). All read-only source pins — fail HERE if production moves.
// ---------------------------------------------------------------------------

const SESSION_STATE_SRC = "server/src/main/scala/darkforest/server/M2SessionState.scala";
const SCREEN_SRC = "core/src/main/scala/screen/m2/M2Screen.scala";
const PGSTORE_SRC = "postgres/src/main/scala/darkforest/postgres/PgStore.scala";

test("overscan formula: windowcheck.overscanRows mirrors M2Records.overscanRows exactly", async () => {
  const { overscanRows } = await import("../harness/windowcheck.mjs");
  const stateSrc = read(SESSION_STATE_SRC);
  // The Scala formula: max(0, min(MaxOverscanRows, (MaxWindowReadRows - (before + after + 1)) / 2))
  assert.match(stateSrc, /def overscanRows\(params: M2WindowParams\): Int =/,
    "M2Records.overscanRows must exist in M2SessionState.scala");
  assert.match(stateSrc, /math\.max\(0, math\.min\(M2Session\.MaxOverscanRows,\s*\(M2Session\.MaxWindowReadRows - \(params\.before \+ params\.after \+ 1\)\) \/ 2\)\)/,
    "overscan formula changed — update windowcheck.overscanRows to match");
  // Spot-check the JS mirror against the same constants for a range of inputs.
  const scalaFormula = (b, a) => Math.max(0, Math.min(C.MAX_OVERSCAN_ROWS,
    Math.trunc((C.MAX_WINDOW_READ_ROWS - (b + a + 1)) / 2))); // Scala Int truncation
  for (const [b, a] of [[0, 0], [80, 160], [0, 200], [10, 15], [40, 40], [249, 249], [300, 300]]) {
    assert.equal(overscanRows(b, a), scalaFormula(b, a), `overscanRows(${b},${a}) drifted from production`);
  }
});

test("server bounds mirror: ScreenRows/MaxNodesPerPart/MaxWindowReadRows/MaxOverscanRows + WindowSpec.MaxDepth", () => {
  const sessionSrc = read(SESSION_SRC);
  assert.match(sessionSrc, /val ScreenRows: Int = 32/);
  assert.match(sessionSrc, /val MaxNodesPerPart: Int = 128/);
  assert.match(sessionSrc, /val MaxWindowReadRows: Int = 500/);
  assert.match(sessionSrc, /val MaxOverscanRows: Int = 32/);
  assert.equal(C.SCREEN_ROWS, 32);
  assert.equal(C.MAX_NODES_PER_PART, 128);
  assert.equal(C.MAX_WINDOW_READ_ROWS, 500);
  assert.equal(C.MAX_OVERSCAN_ROWS, 32);
  // WindowSpec depth bound: the harness WATCH_DEPTH must equal the wire max.
  const screenSrc = read(SCREEN_SRC);
  assert.match(screenSrc, /val MaxDepth: Int = 64/);
  assert.equal(C.WATCH_DEPTH, 64);
});

test("snapshot parts: geometry chunks pair with labels overlays; overscan parts follow", () => {
  const src = read(SESSION_SRC);
  // buildParts interleaves each geometry chunk with its labels overlay (same
  // slots, full records) and appends the overscan chunks afterwards:
  assert.match(src, /geometryChunks\.flatMap \{ geo =>\s*\n\s*List\(\(BandKind\.Geometry, geo\.map\(M2Records\.toGeometryRecord\)\), \(BandKind\.Labels, geo\)\)\s*\n\s*\} \+\+ overscanChunks/,
    "buildParts band interleaving changed — update canonicalizeWindow pairing");
  const stateSrc = read(SESSION_STATE_SRC);
  assert.match(stateSrc, /def toGeometryRecord\(record: M2NodeRecord\): M2NodeRecord =\s*\n\s*record\.copy\(badge = "", assignment = None, claim = None\)/,
    "toGeometryRecord must strip badge/assignment/claim (geometry band carries no labels)");
  // Partition: geometry and overscan are DISJOINT slot ranges:
  assert.match(src, /val overscan = full\.filterNot\(r => r\.slot >= geoStart && r\.slot <= geoEnd\)/);
  assert.match(src, /val geometry = full\.filter\(r => r\.slot >= geoStart && r\.slot <= geoEnd\)/);
});

test("production keyset: row-value comparison + live ancestry-visibility subplan + grant check", () => {
  const src = read(PGSTORE_SRC);
  // Row-value keyset form (the one PG 16 plans as a bounded btree range scan):
  assert.match(src, /\(n\.root_sort_key, n\.root_id, n\.path\) \$op \(\?, \?, \?\)/,
    "3-column row-value keyset comparison must stay (PgStore.keyCmp)");
  assert.match(src, /\(n\.root_sort_key, n\.root_id\) \$op \(\?, \?\)/,
    "2-column root-level keyset comparison must stay (PgStore.rootKeyCmp)");
  // The LIVE ancestry-visibility path subplan (A's addition): a row is excluded
  // when ANY conversation on its path is hidden RIGHT NOW:
  assert.match(src, /FROM unnest\(string_to_array\(n\.path_ids, '\/'\)\) AS p\(pid\)\s*\n\s*\| JOIN nodes pn ON pn\.node_id = p\.pid\s*\n\s*\| JOIN conversations pc ON pc\.conversation_id = pn\.conversation_id\s*\n\s*\| WHERE pc\.hidden\)/,
    "live ancestry-visibility subplan changed — update the EXPLAIN evidence");
  // The Read grant check (membership_grants) and chain_hidden bound:
  assert.match(src, /EXISTS \(SELECT 1 FROM membership_grants mg\s*\n\s*\| WHERE mg\.forest_id = n\.forest_id AND mg\.actor_id = \?/);
  assert.match(src, /AND NOT n\.chain_hidden/);
  // flatFrom: the Root-status mirror is a LEFT JOIN gated on kind='Root':
  assert.match(src, /LEFT JOIN conversations c ON c\.conversation_id = n\.conversation_id AND n\.kind = 'Root'/);
  // Depth bounds from the request (minDepth >= 0 default; maxDepth = watch depth):
  assert.match(src, /sb\.append\(" AND n\.depth >= \?"\)/);
  assert.match(src, /sb\.append\(" AND n\.depth <= \?"\)/);
});

// ---------------------------------------------------------------------------
// Lifecycle source invariants (scale storage safety — read-only pin).
// ---------------------------------------------------------------------------

const LIFECYCLE_SRC = "tools/engine/pg-lifecycle.sh";

test("lifecycle source: NO standalone volume deletion anywhere; --rm auto-removal is the only path", () => {
  const src = read(LIFECYCLE_SRC);
  assert.doesNotMatch(src, /docker volume rm/,
    "standalone volume deletion must NEVER exist — --rm auto-removal is the only path");
  // Bounded disappearance check exists and is used by stop (never force-delete).
  assert.match(src, /volume_gone_bounded\(\) \{ # volume/);
  assert.match(src, /if ! volume_gone_bounded "\$vol"; then/);
});

test("lifecycle source: exact run-ownership verification (all three labels) on stop AND start", () => {
  const src = read(LIFECYCLE_SRC);
  // The verifier checks m1 + lifecycle + the EXACT run id:
  assert.match(src, /verify_run_ownership\(\) \{ # cid expected_run/);
  assert.match(src, /container_label "\$cid" darkforest\.m1\)" == "1"/);
  assert.match(src, /container_label "\$cid" darkforest\.lifecycle\)" == "pg"/);
  assert.match(src, /container_label "\$cid" darkforest\.run\)" == "\$expected"/);
  // STOP: verification before any removal; ambiguity is rejected, not cleaned.
  assert.match(src, /if ! verify_run_ownership "\$cid" "\$run"; then/);
  assert.match(src, /refusing to touch it — failing closed/);
  // START (A's strengthened path): the NEW container's ownership is verified
  // against the exact run id BEFORE any readiness decision — a mismatched /
  // ambiguous container retains recovery state and is never touched.
  assert.match(src, /if ! verify_run_ownership "\$cid" "\$run_id"; then/);
  assert.match(src, /could not verify container \$\{cid:0:12\} belongs to the new run/);
  // Startup-failure reclaim (abort_started_run) verifies the SAME ownership
  // (plus --rm and, for scale, the mount) before its SINGLE bounded stop.
  assert.match(src, /abort_started_run\(\) \{ # cid run_id \[volume\]/);
  assert.match(src, /if ! verify_run_ownership "\$cid" "\$rid"; then/);
});

test("lifecycle source: require_no_prior_tracking refuses ANY prior tracking before launch (fail closed)", () => {
  const src = read(LIFECYCLE_SRC);
  // The gate exists and rejects regular files, symlinks AND dangling symlinks
  // on EITHER pointer; the state is LEFT ALONE (never adopted, never deleted).
  assert.match(src, /require_no_prior_tracking\(\) \{ # 0 = clear to launch \/ nonzero = refuse \(fail closed\)/);
  assert.match(src, /\[\[ -e "\$RUN_FILE" \|\| -L "\$RUN_FILE" \|\| -e "\$ENV_FILE" \|\| -L "\$ENV_FILE" \]\]/);
  assert.match(src, /refusing to start over it -- run 'stop' \(verified\) or resolve it manually; pointer KEPT/);
  // cmd_start calls it as the FIRST launch gate (before any side effect).
  assert.match(src, /cmd_start\(\) \{\n  require_docker\n  # Fail closed BEFORE any launch side effect if prior tracking exists/);
  assert.match(src, /require_no_prior_tracking \|\| die "refusing to start over pre-existing run tracking \(pointer KEPT\)"/);
  // No adoption path remains: start never reads/overwrites a previous record.
  assert.doesNotMatch(src, /prev_id|prev_run/);
});

test("lifecycle source: scale mount verification (verify_scale_mount) gates start, abort and stop", () => {
  const src = read(LIFECYCLE_SRC);
  // verify_scale_mount: EXACTLY one mount — a Docker VOLUME (anonymous) at the
  // exact PGDATA destination; anything else is a fail-closed violation.
  assert.match(src, /verify_scale_mount\(\) \{ # cid -> prints the anonymous volume name; non-zero on violation/);
  assert.match(src, /\[\[ "\$count" == "1" \]\]/);
  assert.match(src, /\[\[ "\$mtype" == "volume" \]\]/);
  assert.match(src, /\[\[ "\$mdest" == "\$SCALE_PGDATA_MOUNT" \]\]/);
  assert.match(src, /\[\[ -n "\$mname" \]\]/);
  // START: the mount is verified on the NEW container before proceeding; a
  // violation retains recovery state (never a non-ephemeral/unverified start).
  assert.match(src, /scale_volume="\$\(verify_scale_mount "\$cid"\)" \|\| \{/);
  assert.match(src, /PGDATA mount verification failed — retaining recovery state, refusing to start/);
  // ABORT path (A's strengthened API): BEFORE the single bounded reclaim stop a
  // scale abort requires the LIVE profile=scale label, the live mount to verify
  // AND equal the recorded volume, and the recorded volume to be 64-hex; AFTER
  // the bounded stop BOTH the container AND (scale) the volume must be
  // verifiably gone — a lingering volume retains recovery state, NEVER
  // force-deleted.
  assert.match(src, /lacks the live darkforest\.profile=scale label/);
  assert.match(src, /if \[\[ "\$live_vol" != "\$vol" \]\] \|\| ! \[\[ "\$vol" =~ \^\[0-9a-f\]\{64\}\$ \]\]/);
  assert.match(src, /scale volume ownership unconfirmable[^\n]*retaining recovery state, refusing to stop/);
  assert.match(src, /if ! container_gone_bounded "\$cid"; then/);
  assert.match(src, /not verifiably gone after the bounded stop — retaining recovery state"/);
  assert.match(src, /if ! volume_gone_bounded "\$vol"; then/);
  assert.match(src, /not verifiably gone after the bounded stop — retaining recovery state \(NOT force-deleting\)/);
  // STOP: the live mount must verify AND equal the RECORDED volume, which must
  // be a 64-hex anonymous name; anything else rejects the stop (pointer KEPT).
  assert.match(src, /if ! live_vol="\$\(verify_scale_mount "\$cid"\)"; then/);
  assert.match(src, /if \[\[ "\$live_vol" != "\$vol" \]\] \|\| ! \[\[ "\$vol" =~ \^\[0-9a-f\]\{64\}\$ \]\]/);
  assert.match(src, /scale volume ownership unconfirmable/);
  // The scale profile label is required on the live scale-run container too.
  assert.match(src, /container_label "\$cid" darkforest\.profile\)" != "scale"/);
  // The backing dir is recorded for scale ONLY (default keeps the 3-field format).
  assert.match(src, /SCALE_BACKING_DIR="\$rootdir"/);
  assert.match(src, /write_run_file "\$name" "\$cid" "\$run_id" "\$scale_volume" "\$scale_backing"/);
  // The default tmpfs data dir line is byte-for-byte unchanged.
  assert.match(src, /--tmpfs "\/var\/lib\/postgresql\/data:rw,noexec,nosuid,size=\$TMPFS_SIZE"/);
});
