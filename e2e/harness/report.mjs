// Evidence reporting for the DarkForest e2e harness: observation recorder,
// sanitized JUnit XML, coverage inventory deltas and failure diagnostics.
//
// Sanitization rules (coordinator directive):
//  - never record cookie values, session tokens, request headers or env values;
//  - failure details carry only synthetic fixture facts (actor names,
//    conversation ids, revisions, selector names, SQL rows of the fixture);
//  - screenshots of the synthetic UI are allowed (no real data exists);
//  - no record of sessions is written (no storage/cookie dumps).
import fs from "node:fs";
import path from "node:path";

export class Recorder {
  #caseName;
  #runDir;
  #observations = new Map(); // id -> { status, detail }

  constructor(caseName, runDir) {
    this.#caseName = caseName;
    this.#runDir = runDir;
  }

  get observations() {
    return Object.fromEntries(this.#observations);
  }

  record(id, ok, detail = "") {
    detail = sanitize(detail);
    if (this.#observations.has(id)) {
      // First verdict wins; later observations of the same id only enrich detail.
      const prev = this.#observations.get(id);
      if (prev.status === "pass" && !ok) {
        this.#observations.set(id, { status: "fail", detail: `${prev.detail}; ${detail}` });
      }
      return;
    }
    this.#observations.set(id, { status: ok ? "pass" : "fail", detail });
  }

  /** Record a failure with captured page diagnostics (sanitized). */
  async failWithDiagnostics(id, detail, pages = []) {
    const failureDir = path.join(this.#runDir, "failures");
    fs.mkdirSync(failureDir, { recursive: true });
    const stamp = `${this.#caseName}-${id}`;
    const notes = [];
    for (const [index, page] of pages.entries()) {
      try {
        const shot = await page.screenshot({ fullPage: false });
        fs.writeFileSync(path.join(failureDir, `${stamp}-page${index}.png`), shot);
        notes.push(`page${index} url=${page.url()} screenshot saved`);
      } catch (err) {
        notes.push(`page${index} diagnostics unavailable: ${sanitize(String(err))}`);
      }
    }
    this.record(id, false, `${sanitize(detail)}${notes.length ? ` [${notes.join("; ")}]` : ""}`);
  }

  writeOutputs() {
    const caseDir = path.join(this.#runDir, "cases", this.#caseName);
    fs.mkdirSync(caseDir, { recursive: true });
    fs.writeFileSync(path.join(caseDir, "observations.json"),
      JSON.stringify(this.observations, null, 2) + "\n");
    fs.writeFileSync(path.join(caseDir, "junit.xml"), toJUnit(this.#caseName, this.#observations));
    const failed = [...this.#observations.entries()].filter(([, o]) => o.status === "fail");
    return { case: this.#caseName, total: this.#observations.size, failed: failed.length };
  }
}

function sanitize(text) {
  // Defensive: redact anything that looks like a cookie/header value (the whole
  // remainder of the line after such a token — diagnostics never need it).
  return String(text)
    .replace(/df_session=[^\s;"']+/g, "df_session=<redacted>")
    .replace(/\b(authorization|cookie|x-forwarded-[a-z]+|set-cookie):\s*[^\n]*/gi, "$1: <redacted>")
    .slice(0, 2000);
}

function toJUnit(caseName, observations) {
  const entries = [...observations.entries()];
  const failures = entries.filter(([, o]) => o.status === "fail").length;
  const lines = [
    '<?xml version="1.0" encoding="UTF-8"?>',
    `<testsuites name="darkforest-e2e" tests="${entries.length}" failures="${failures}" skipped="0">`,
    `  <testsuite name="e2e.${caseName}" tests="${entries.length}" failures="${failures}" skipped="0" time="0">`,
  ];
  for (const [id, obs] of entries) {
    lines.push(`    <testcase name="${escapeXml(id)}" classname="e2e.${escapeXml(caseName)}" time="0">`);
    if (obs.status === "fail") {
      lines.push(`      <failure message="${escapeXml(obs.detail)}"><![CDATA[${obs.detail}]]></failure>`);
    }
    lines.push("    </testcase>");
  }
  lines.push("  </testsuite>", "</testsuites>");
  return lines.join("\n") + "\n";
}

function escapeXml(text) {
  return String(text).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;").replace(/'/g, "&apos;");
}

/**
 * Coverage inventory enforcement: every required observation id must have been
 * executed in its case (present in observations.json) AND passed. A missing id
 * is a hard failure — no skips, no weakening.
 */
export function checkCoverage(coverage, runDir, requestedCases = null) {
  const problems = [];
  const summary = {};
  const knownCases = Object.keys(coverage.cases);
  // Enforce exactly the requested cases. An empty/omitted list enforces every
  // known case (back-compatible full-suite behaviour). A REQUESTED case with no
  // evidence file is a hard failure — never a silent skip.
  const enforce = (requestedCases && requestedCases.length > 0)
    ? knownCases.filter((c) => requestedCases.includes(c))
    : knownCases;
  for (const caseName of enforce) {
    const requiredIds = coverage.cases[caseName];
    const caseFile = path.join(runDir, "cases", caseName, "observations.json");
    let observations = {};
    if (fs.existsSync(caseFile)) {
      observations = JSON.parse(fs.readFileSync(caseFile, "utf8"));
    } else {
      problems.push(`case ${caseName}: no observations.json — the requested case produced no evidence`);
    }
    const missing = requiredIds.filter((id) => !(id in observations));
    const failed = requiredIds.filter((id) => observations[id]?.status === "fail");
    summary[caseName] = {
      required: requiredIds.length,
      observed: requiredIds.filter((id) => id in observations).length,
      passed: requiredIds.filter((id) => observations[id]?.status === "pass").length,
      missing,
      failed,
    };
    if (missing.length > 0) problems.push(`case ${caseName}: REQUIRED observations never ran: ${missing.join(", ")}`);
    if (failed.length > 0) problems.push(`case ${caseName}: observations FAILED: ${failed.join(", ")}`);
  }
  const report = { coverageVersion: coverage.version, cases: summary, ok: problems.length === 0, problems };
  fs.writeFileSync(path.join(runDir, "coverage.json"), JSON.stringify(report, null, 2) + "\n");
  return report;
}

export function writeMeta(runDir, meta) {
  fs.writeFileSync(path.join(runDir, "meta.json"), JSON.stringify(meta, null, 2) + "\n");
}
