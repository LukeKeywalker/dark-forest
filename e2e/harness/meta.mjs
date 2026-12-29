// Run metadata writer for e2e/run (commit, seed, pinned versions, fixture
// description). Synthetic-only; no credentials or session data is recorded.
import path from "node:path";
import { writeMeta } from "./report.mjs";

const [, , repoRoot, runDir, commit, dirty, seed, pwVersion, chromium, casesArg] = process.argv;
const web = process.env.M9_GUARDED_WEB || path.join(repoRoot, "browser/web");
writeMeta(runDir, {
  suite: "darkforest-m1-e2e",
  commit,
  dirty: dirty === "yes",
  seed: Number(seed),
  cases: casesArg.split(" "),
  node: process.version,
  javaHome: process.env.JAVA_HOME ?? "",
  playwright: pwVersion,
  chromium,
  postgres: "postgres:16-alpine (run-owned disposable via tools/engine/pg-lifecycle.sh)",
  assetRoot: web,
  bundle: path.join(web, "dist/main.js"),
  classpathFile: path.join(runDir, "server-classpath.raw"),
  syntheticOnly: true,
});
