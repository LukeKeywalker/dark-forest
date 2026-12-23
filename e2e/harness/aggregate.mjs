// Coverage-inventory enforcement step for e2e/run: every REQUIRED observation
// id must have been executed in its case and passed. Prints the per-case
// summary and exits 1 on any missing/failed id (no skips, no weakening).
import fs from "node:fs";
import path from "node:path";
import { checkCoverage } from "./report.mjs";

const [, , repoRoot, runDir, ...requestedCases] = process.argv;
const coverage = JSON.parse(fs.readFileSync(path.join(repoRoot, "e2e", "coverage.json"), "utf8"));
// requestedCases: the cases e2e/run actually executed. Coverage is enforced for
// exactly those; an empty/omitted list falls back to enforcing every known case.
const report = checkCoverage(coverage, runDir, requestedCases);
console.log(JSON.stringify(report.cases, null, 2));
if (!report.ok) {
  for (const p of report.problems) console.error("e2e/run coverage: " + p);
  process.exit(1);
}
