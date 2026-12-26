// DarkForest scale harness — sanitized evidence writers.
// Sanitization rules follow e2e/harness/report.mjs (the shared pattern): no
// cookie values, headers, env values or event bodies; only numbers, synthetic
// fixture ids, EXPLAIN text and timings. Failure details never contain
// credential material (defensive redaction retained).
import fs from "node:fs";
import path from "node:path";

export function writeMeta(runDir, meta) {
  fs.mkdirSync(runDir, { recursive: true });
  fs.writeFileSync(path.join(runDir, "meta.json"), JSON.stringify(meta, null, 2) + "\n");
}

export function writeMeasurements(runDir, measurements) {
  fs.mkdirSync(runDir, { recursive: true });
  fs.writeFileSync(path.join(runDir, "measurements.json"), JSON.stringify(measurements, null, 2) + "\n");
}

export function writeGates(runDir, gates) {
  fs.mkdirSync(runDir, { recursive: true });
  fs.writeFileSync(path.join(runDir, "gates.json"), JSON.stringify(gates, null, 2) + "\n");
}

export function writeExplains(runDir, explains) {
  const dir = path.join(runDir, "explains");
  fs.mkdirSync(dir, { recursive: true });
  for (const [name, text] of Object.entries(explains ?? {})) {
    if (typeof text === "string" && text.length > 0) {
      fs.writeFileSync(path.join(dir, `${name}.txt`), sanitize(text) + "\n");
    }
  }
}

export function writeSqlEvidence(runDir, evidence) {
  fs.mkdirSync(runDir, { recursive: true });
  fs.writeFileSync(path.join(runDir, "sql-evidence.json"), JSON.stringify(evidence, null, 2) + "\n");
}

/**
 * Sanitized progress metadata for the run-owned evidence directory.
 * Written EARLY and REWRITTEN at every stage boundary, on crash and on
 * watchdog timeout, so a killed run (the first live quick attempt was
 * EXTERNALLY KILLED at 1800 s with no persisted evidence) still leaves
 * honest stage durations, phase results and sanitized numeric failures.
 * STRICT content rules: stage names, durations, phase results and SANITIZED
 * failures ONLY — never raw stderr, env values, PG state, headers, URL /
 * session / user data, event bodies or secrets.
 */
export function writeProgress(runDir, progress) {
  fs.mkdirSync(runDir, { recursive: true });
  const file = path.join(runDir, "progress.json");
  // Atomic replace (tmp + rename): a kill at any instant can never leave a
  // half-written progress record behind.
  const tmp = `${file}.tmp`;
  fs.writeFileSync(tmp, JSON.stringify(progress, null, 2) + "\n");
  fs.renameSync(tmp, file);
}

/**
 * PURE: reduce an error to a sanitized progress failure record. Raw stderr
 * fragments are stripped (everything after a 'stderr:' marker), credential
 * material is redacted by `sanitize`, and the result is bounded to a short
 * single-line summary. No stack, no env, no bodies.
 */
export function sanitizeProgressFailure(err, where) {
  const kind = (err && typeof err === "object" && err.constructor && err.constructor.name)
    ? String(err.constructor.name) : "Error";
  let msg = String((err && typeof err === "object" && "message" in err) ? err.message : (err ?? ""));
  // Raw psql/docker stderr NEVER travels here: the shared PgHarness embeds
  // raw stderr in 'pg sql failed (rc=N):' / 'pg script failed (rc=N):' and
  // 'barrier holder did not confirm:' messages — everything from those
  // markers onward is stripped.
  msg = msg.split(/stderr:/i)[0]
    .split(/pg (?:sql|script) failed \(rc=\d+\):/i)[0]
    .split(/barrier holder did not confirm:/i)[0];
  msg = sanitize(msg).replace(/\s+/g, " ").trim().slice(0, 200);
  return { where: String(where ?? "?").slice(0, 80), kind, summary: msg };
}

/** Sanitized JUnit for the scale run (one testcase per gate). */
export function writeJunit(runDir, gatesReport) {
  fs.mkdirSync(runDir, { recursive: true });
  const cases = [];
  for (const phase of gatesReport.phases ?? []) {
    for (const g of phase.gates ?? []) cases.push({ name: `${phase.phase}.${g.id}`, ok: g.ok, detail: g.detail ?? "" });
    // Run-level extra gates (event growth, disk headroom, ...) are REAL gates:
    // they appear in JUnit too (never silently excluded from the report).
    for (const g of phase.extraGates ?? []) cases.push({ name: `${phase.phase}.extra.${g.id}`, ok: g.ok, detail: g.detail ?? "" });
  }
  for (const g of gatesReport.repeat?.gates ?? []) cases.push({ name: `repeat.${g.id}`, ok: g.ok, detail: g.detail ?? "" });
  const failures = cases.filter((c) => !c.ok).length;
  const lines = [
    '<?xml version="1.0" encoding="UTF-8"?>',
    `<testsuites name="darkforest-scale" tests="${cases.length}" failures="${failures}" skipped="0">`,
    `  <testsuite name="scale.${gatesReport.acceptance ? "full" : "quick-NON-ACCEPTANCE"}" tests="${cases.length}" failures="${failures}" skipped="0" time="0">`,
  ];
  for (const c of cases) {
    lines.push(`    <testcase name="${escapeXml(c.name)}" classname="scale" time="0">`);
    if (!c.ok) {
      const detail = sanitize(c.detail || "gate failed");
      lines.push(`      <failure message="${escapeXml(detail)}"><![CDATA[${detail}]]></failure>`);
    }
    lines.push("    </testcase>");
  }
  lines.push("  </testsuite>", "</testsuites>");
  fs.writeFileSync(path.join(runDir, "junit.xml"), lines.join("\n") + "\n");
}

export function sanitize(text) {
  return String(text)
    .replace(/df_session=[^\s;"']+/g, "df_session=<redacted>")
    .replace(/\b(authorization|cookie|x-forwarded-[a-z]+|set-cookie):\s*[^\n]*/gi, "$1: <redacted>")
    .replace(/PGPASSWORD=\S+/g, "PGPASSWORD=<redacted>")
    .slice(0, 4000);
}

function escapeXml(text) {
  return String(text).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;").replace(/'/g, "&apos;");
}
