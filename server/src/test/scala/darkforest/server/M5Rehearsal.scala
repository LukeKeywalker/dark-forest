package darkforest.server

import darkforest.core.*
import java.nio.file.{Files, LinkOption, Path, Paths}
import scala.util.control.NonFatal
import M5RehearsalSupport.*

/**
 * M5 migration rehearsal executable (DIRECT EXECUTOR C; contract: tools/migration/runtime.md).
 *
 *   java -cp <server/Test/fullClasspath> darkforest.server.M5Rehearsal PHASE RUN_DIR
 *
 * PHASE ∈ {bootstrap, shadow, write, recover}; RUN_DIR is the H-provisioned fresh
 * `target/verification/m5-migration-<id>` directory carrying the A-fixture inputs under
 * `legacy/`. Each phase writes `<phase>.json` EXCLUSIVELY (CREATE_NEW, 0600, robust
 * ujson.Obj/Arr encoding — valid JSON by construction) into RUN_DIR and exits 0 only when
 * every scenario ran and every bounded assertion passed; any failed assertion, skipped or
 * missing scenario exits NONZERO. A phase that recorded NO named checks fails closed.
 *
 * Diagnostics: stderr carries CLOSED codes only; the JSON report carries bounded
 * check ids/notes, counts, recorded expected differences (per-node numeric positions for
 * order drift), the failed-closed id list, and — for internal errors — the exception CLASS
 * simple name, SQLSTATE (closed 5-char token), and top Scala file NAME + line NUMBER.
 * Never stack-trace text, messages, bodies, secrets, env values or row content.
 *
 * Environment (H's guarded pg-lifecycle fixture; same variables as the M4 restore gate):
 *   DF_M5_SYNTHETIC=1  (REQUIRED, exact string)
 *   DF_PG_URL          EXACTLY jdbc:postgresql://127.0.0.1:<port>/darkforest (loopback,
 *                      port-only; no userinfo, no properties, no suffix)
 *   DF_PG_USER / DF_PG_PASSWORD  (synthetic; never read back, never echoed)
 * Alternate database names are FIXED CONSTANTS only (m5_shadow, m5_restore) on the SAME
 * host:port. No other connection input is accepted; override variables fail closed.
 *
 * Exit codes: 0 pass; 1 failed assertion / missing scenario / internal error;
 * 2 bad invocation or environment violation.
 *
 * This class is TEST-SOURCE ONLY: it is a plain object (NOT a munit Suite), so `sbt test`
 * never registers or executes it — only the explicit `java -cp` invocation above runs it.
 */
object M5Rehearsal:

  val PhaseBootstrap = "bootstrap"
  val PhaseShadow = "shadow"
  val PhaseWrite = "write"
  val PhaseRecover = "recover"
  val Phases: Set[String] = Set(PhaseBootstrap, PhaseShadow, PhaseWrite, PhaseRecover)

  val BaseDb = "darkforest"
  val ShadowDb = "m5_shadow"
  val RestoreDb = "m5_restore"

  val SyntheticSwitch = "DF_M5_SYNTHETIC"
  val SyntheticValue = "1"

  val RunDirPrefix = "m5-migration-"
  private val RunDirSlug = "^m5-migration-[A-Za-z0-9][A-Za-z0-9._-]{0,60}$".r
  private val LoopbackUrl = "^jdbc:postgresql://127\\.0\\.0\\.1:(\\d{2,5})/darkforest$".r

  /** Connection-override variables that must NEVER be set (trusted locations only; values
   *  are never echoed). Mirrors the M4 restore gate's DF_M4_RESTORE_URL rejection. */
  val ForbiddenEnv: List[String] = List(
    "DF_M5_URL", "DF_M5_PG_URL", "DF_M5_JDBC_URL", "DF_M5_REHEARSAL_URL",
    "DF_M5_DB", "DF_M5_SHADOW_DB", "DF_M5_RESTORE_DB", "DF_M4_RESTORE_URL",
  )

  // ------------------------------------------------------------------ phase context

  /** Everything a phase needs: validated paths, the validated environment, the check log. */
  final case class PhaseContext(
      phase: String,
      runDir: Path,
      legacyDir: Path,
      env: RehearsalEnv,
      checks: Checks,
      oracle: OracleDoc,
      queued: List[QueuedEventSpec],
      expectations: Option[ExpectationsDoc],
      startedUtc: String,
  ):
    def ledgerPath: Path = runDir.resolve("fake-canvas-ledger.jsonl")

  /** Validated, never-echoed connection settings (same variables as the M4 restore gate). */
  final case class RehearsalEnv(
      url: String,
      user: String,
      password: String,
      shadowUrl: String,
      restoreUrl: String,
  ):
    def urlFor(db: String): String =
      if db == BaseDb then url
      else if db == ShadowDb then shadowUrl
      else if db == RestoreDb then restoreUrl
      else throw new M5Invocation("database-name-invalid")

  // ------------------------------------------------------------------ entry point

  def main(argv: Array[String]): Unit =
    sys.exit(run(argv))

  /** Returns the process exit code: 0 pass, 1 assertion/missing scenario, 2 invocation/env. */
  def run(argv: Array[String]): Int =
    val startedUtc = M5RehearsalSupport.timestampUtc()
    val checks = new Checks()
    var phaseName = PhaseBootstrap
    var reportPath: Option[Path] = None
    try
      if argv.length != 2 then throw new M5Invocation("bad-args")
      phaseName = argv(0)
      if !Phases.contains(phaseName) then throw new M5Invocation("phase-unknown")
      val repoRoot = Paths.get("").toAbsolutePath.normalize()
      if !Files.isRegularFile(repoRoot.resolve("build.sbt")) ||
          !Files.isRegularFile(repoRoot.resolve("tools/engine/pg-lifecycle.sh")) then
        throw new M5Invocation("cwd-not-repo-root")
      val runDir = validateRunDir(repoRoot, argv(1))
      val candidate = runDir.resolve(s"$phaseName.json")
      if Files.exists(candidate, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(candidate) then
        throw new M5Invocation("phase-already-run")
      reportPath = Some(candidate)
      val env = loadEnv()
      val (legacyDir, oracle, queued, expectations) = loadLegacyInputs(runDir, checks)
      val ctx = PhaseContext(phaseName, runDir, legacyDir, env, checks, oracle, queued, expectations, startedUtc)
      phaseName match
        case PhaseBootstrap => M5RehearsalBootstrap.execute(ctx)
        case PhaseShadow => M5RehearsalShadow.execute(ctx)
        case PhaseWrite => M5RehearsalWrite.execute(ctx)
        case PhaseRecover => M5RehearsalRecover.execute(ctx)
      // The evidence report is written on EVERY path (success included): a missing or
      // unwritable report is itself a failure (nonzero exit), never a silent pass.
      // Checks.passed requires a NON-EMPTY check list — a phase that recorded nothing
      // fails closed here (no empty scenario sets).
      val code = if checks.passed then 0 else 1
      val reportOk = reportPath.forall(p => writeReport(phaseName, checks, startedUtc, None, None, p))
      if code == 0 && !reportOk then 1 else code
    catch
      case e: M5Invocation =>
        emitClosed(e.code)
        checks.recordError(e.code)
        reportPath match
          case Some(p) => writeReport(phaseName, checks, startedUtc, Some(e.code), None, p); 2
          case None => 2
      case e: M5Failure =>
        emitClosed(e.code)
        checks.recordError(e.code)
        reportPath match
          case Some(p) => writeReport(phaseName, checks, startedUtc, Some(e.code), None, p); 1
          case None => 1
      case NonFatal(e) =>
        // Bounded, content-free: the exception CLASS simple name on stderr; the JSON report
        // carries class + SQLSTATE + Scala file/line diagnostics (never messages/bodies).
        emitClosed(e.getClass.getSimpleName)
        checks.recordError(e.getClass.getSimpleName)
        val diagnostics = Some(buildDiagnostics(e))
        reportPath match
          case Some(p) => writeReport(phaseName, checks, startedUtc, None, diagnostics, p); 1
          case None => 1

  /** Stderr carries CLOSED codes only (no content, no env values, no stack traces). */
  private def emitClosed(code: String): Unit =
    Console.err.println(s"m5-rehearsal: FAILED [$code]")

  // ------------------------------------------------------------------ report writer

  /** Flat ujson array via the case-class constructor path (`Arr.apply(value:
   *  mutable.ArrayBuffer[Value])`): passing a plain collection to `ujson.Arr` would
   *  instead trigger the `ujson.Value$` `JsonableSeq` implicit conversion, WRAPPING
   *  the whole collection as ONE element (`[[...]]`). This helper is the only
   *  collection-to-array surface used here. */
  private def arrOf(items: Iterable[ujson.Value]): ujson.Arr =
    val buf = scala.collection.mutable.ArrayBuffer.empty[ujson.Value]
    items.foreach(x => buf += x)
    ujson.Arr(buf)

  /** Write `<phase>.json` EXCLUSIVELY (CREATE_NEW, 0600). Never overwrites evidence.
   *  ROBUST encoding via ujson.Obj/Arr — valid JSON by construction with proper escaping
   *  (never hand-interpolated text). */
  private def writeReport(
      phase: String,
      checks: Checks,
      startedUtc: String,
      hardError: Option[String],
      diagnostics: Option[ujson.Obj],
      path: Path,
  ): Boolean =
    val ok = checks.passed && hardError.isEmpty
    val fields: Seq[(String, ujson.Value)] = Seq(
      "schema_version" -> ujson.Num(1),
      "phase" -> ujson.Str(phase),
      "ok" -> ujson.Bool(ok),
      "started_utc" -> ujson.Str(startedUtc),
      "finished_utc" -> ujson.Str(M5RehearsalSupport.timestampUtc()),
      "checks" -> arrOf(checks.resultsList.map(c => ujson.Obj.from(Seq(
        "id" -> ujson.Str(c.id),
        "ok" -> ujson.Bool(c.ok),
        "note" -> ujson.Str(c.note))))),
      "counts" -> ujson.Obj.from(checks.countsMap.toSeq.map((k, v) => (k, ujson.Num(v.toDouble)))),
      "differences" -> arrOf(checks.diffsList.map(d => ujson.Obj.from(Seq(
        "reason" -> ujson.Str(d.reason),
        "scope" -> ujson.Str(d.scope),
        "detail" -> ujson.Str(d.detail))))),
      "failures" -> arrOf(checks.failures.map(f => ujson.Str(f))),
      "error" -> hardError.map(e => ujson.Str(e): ujson.Value).getOrElse(ujson.Null),
      "diagnostics" -> diagnostics.getOrElse(ujson.Null),
    )
    val report = ujson.Obj.from(fields).render(2)
    // A report-write failure must NEVER mask the phase outcome silently: nonzero either way.
    try
      writeFreshPrivate(path, report)
      true
    catch
      case NonFatal(_) =>
        emitClosed("report-write-failed")
        false

  // ------------------------------------------------------------------ bounded diagnostics

  private val SqlStatePattern = "^[0-9A-Za-z]{5}$".r

  /** Bounded, content-free failure diagnostics: exception CLASS simple name, SQLSTATE
   *  (closed 5-char token, if any SQLException is in the cause chain), and the top Scala
   *  source locations (file NAME + line NUMBER only). NEVER messages, bodies, credentials
   *  or env values. */
  private def buildDiagnostics(e: Throwable): ujson.Obj =
    val frames = e.getStackTrace.iterator
      .filter(f => f.getFileName != null && f.getFileName.endsWith(".scala"))
      .take(3)
      .map(f => ujson.Obj.from(Seq(
        "file" -> (f.getFileName: ujson.Value),
        "line" -> (ujson.Num(f.getLineNumber.toDouble): ujson.Value))))
      .toList
    ujson.Obj.from(Seq(
      "exception_class" -> (ujson.Str(e.getClass.getSimpleName): ujson.Value),
      "sqlstate" -> causeChainSqlState(e).map(s => (ujson.Str(s): ujson.Value)).getOrElse(ujson.Null),
      "scala_locations" -> (arrOf(frames): ujson.Value)))

  /** SQLSTATE (closed 5-char token) from the first SQLException in the cause chain; None
   *  otherwise. The exception MESSAGE is never read. */
  private def causeChainSqlState(e: Throwable): Option[String] =
    var cur: Throwable = e
    var guard = 0
    var found: Option[String] = None
    while cur != null && guard < 16 && found.isEmpty do
      cur match
        case sql: java.sql.SQLException =>
          val s = sql.getSQLState
          if s != null && SqlStatePattern.matches(s) then found = Some(s)
        case _ => ()
      cur = cur.getCause
      guard += 1
    found

  // ------------------------------------------------------------------ env gate

  /** Validate the H-provided guarded environment. NEVER echoes any value. */
  def loadEnv(): RehearsalEnv =
    if sys.env.get(SyntheticSwitch).getOrElse("") != SyntheticValue then
      throw new M5Invocation("env-synthetic-missing")
    ForbiddenEnv.foreach { name =>
      if sys.env.contains(name) then throw new M5Invocation("env-override-set")
    }
    val url = sys.env.get("DF_PG_URL").map(_.trim).filter(_.nonEmpty)
      .getOrElse(throw new M5Invocation("env-pg-url-invalid"))
    url match
      case LoopbackUrl(portStr) =>
        val port = portStr.toInt
        if port < 1024 || port > 65535 then throw new M5Invocation("env-pg-url-invalid")
      case _ => throw new M5Invocation("env-pg-url-invalid")
    val user = sys.env.get("DF_PG_USER").map(_.trim).filter(_.nonEmpty)
      .getOrElse(throw new M5Invocation("env-pg-credentials-missing"))
    val password = sys.env.get("DF_PG_PASSWORD").filter(_.nonEmpty)
      .getOrElse(throw new M5Invocation("env-pg-credentials-missing"))
    RehearsalEnv(
      url = url,
      user = user,
      password = password,
      shadowUrl = replaceDatabase(url, ShadowDb),
      restoreUrl = replaceDatabase(url, RestoreDb),
    )

  private def replaceDatabase(url: String, db: String): String =
    if !url.endsWith(s"/$BaseDb") then throw new M5Invocation("env-pg-url-invalid")
    url.dropRight(BaseDb.length) + db

  // ------------------------------------------------------------------ run-dir + legacy inputs

  private def validateRunDir(repoRoot: Path, arg: String): Path =
    val candidate = repoRoot.resolve(arg).normalize()
    if !candidate.startsWith(repoRoot) then throw new M5Invocation("run-dir-invalid")
    val verification = repoRoot.resolve("target").resolve("verification")
    if !candidate.startsWith(verification) then throw new M5Invocation("run-dir-invalid")
    if !RunDirSlug.matches(candidate.getFileName.toString) then throw new M5Invocation("run-dir-name")
    if Files.isSymbolicLink(candidate) || !Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS) then
      throw new M5Invocation("run-dir-missing")
    // NO symlinks in ANY ancestor between the repository root and the run directory, and
    // the REAL path must stay inside target/verification (traversal-via-links closed).
    var ancestor: Path = candidate
    while ancestor != repoRoot do
      if ancestor == null then throw new M5Invocation("run-dir-invalid")
      if Files.isSymbolicLink(ancestor) then throw new M5Invocation("run-dir-symlink-ancestor")
      ancestor = ancestor.getParent
    val realRoot = repoRoot.toRealPath()
    val realCandidate = candidate.toRealPath()
    if !realCandidate.startsWith(realRoot.resolve("target").resolve("verification")) then
      throw new M5Invocation("run-dir-escape")
    candidate

  /** Validate + parse the A-fixture inputs under RUN_DIR/legacy (bounded; closed codes). */
  private def loadLegacyInputs(
      runDir: Path,
      checks: Checks,
  ): (Path, OracleDoc, List[QueuedEventSpec], Option[ExpectationsDoc]) =
    val legacyDir = runDir.resolve("legacy")
    if Files.isSymbolicLink(legacyDir) || !Files.isDirectory(legacyDir, LinkOption.NOFOLLOW_LINKS) then
      throw new M5Invocation("legacy-missing")
    def regularFile(name: String): Path =
      val p = legacyDir.resolve(name)
      if Files.isSymbolicLink(p) || !Files.isRegularFile(p) then
        throw new M5Invocation("legacy-missing")
      p
    val oraclePath = regularFile("oracle.json")
    val queuedPath = regularFile("queued.json")
    val selfcheckPath = regularFile("selfcheck.json")
    val expectationsPath = legacyDir.resolve("expectations.json")

    // A's FINAL selfcheck must have passed before the rehearsal trusts the fixture.
    val selfcheck =
      try ujson.read(Files.readString(selfcheckPath))
      catch case NonFatal(_) => throw new M5Failure("selfcheck-parse")
    val selfcheckPassed = selfcheck.obj.get("passed").flatMap(_.boolOpt).getOrElse(false)
    checks.add("legacy-selfcheck-passed", selfcheckPassed, s"passed=$selfcheckPassed")

    val oracle = parseOracle(Files.readString(oraclePath))
    checks.add("oracle-selfcheck-flag", oracle.selfcheckPassed, s"passed=${oracle.selfcheckPassed}")
    if !oracle.selfcheckPassed then throw new M5Failure("oracle-selfcheck-failed")

    val queued = parseQueued(Files.readString(queuedPath))
    checks.add("queued-present", queued.nonEmpty, s"count=${queued.length}")

    val expectations =
      if Files.isRegularFile(expectationsPath) && !Files.isSymbolicLink(expectationsPath) then
        Some(parseExpectations(Files.readString(expectationsPath)))
      else None
    checks.add("expectations-present", expectations.isDefined,
      s"present=${if expectations.isDefined then 1 else 0}")
    // A's hand-authored expectations and the oracle BOTH derive from the same pinned
    // fixture constants — every discrepancy fails closed (named checks x01..x10).
    expectations.foreach(e => crossCheckExpectations(checks, oracle, e))
    (legacyDir, oracle, queued, expectations)

  private def crossCheckExpectations(checks: Checks, oracle: OracleDoc, e: ExpectationsDoc): Unit =
    checks.add("x01-expectations-counts",
      e.counts.keySet == oracle.totalCounts.keySet &&
      e.counts.forall((k, v) => oracle.totalCounts.get(k).contains(v)),
      s"keys=${e.counts.size}")
    checks.add("x02-expectations-version", e.version == oracle.versionRecompute,
      s"expected=${e.version} oracle=${oracle.versionRecompute}")
    checks.add("x03-expectations-hidden",
      e.hiddenCanvases == oracle.hiddenCanvases && e.hiddenNodeIds == oracle.hiddenNodeIds,
      s"canvases=${e.hiddenCanvases.length} nodes=${e.hiddenNodeIds.length}")
    checks.add("x04-expectations-orders",
      e.treeOrder == oracle.treeOrder && oracle.uiDfsOrder.contains(e.uiDfsOrder),
      s"tree=${e.treeOrder.length} ui=${e.uiDfsOrder.length}")
    val oracleBadge = oracle.snapshotNodes.map(n => n.id -> n.badge).toMap
    checks.add("x05-expectations-badges",
      e.badges.forall((n, b) => oracleBadge.get(n).contains(b)), s"pins=${e.badges.size}")
    checks.add("x06-expectations-born",
      e.bornOffsets.forall((n, off) =>
        oracle.snapshotNodes.find(_.id == n).exists(on => on.born == NowM5 - off.toDouble)),
      s"pins=${e.bornOffsets.size}")
    checks.add("x07-expectations-run-seconds",
      e.runSeconds.forall((n, rs) =>
        oracle.snapshotNodes.find(_.id == n).exists(on => on.runSeconds.contains(rs))),
      s"pins=${e.runSeconds.size}")
    val managedOk = e.managed.length == oracle.visibilityManagedRows.length &&
      e.managed.zip(oracle.visibilityManagedRows).forall { (row, orow) =>
        row.length == 4 &&
        row(0).str == orow.obj("conversation").str &&
        row(1).str == orow.obj("action").str &&
        math.abs(row(2).num - orow.obj("changed").num) < 1e-9 &&
        row(3).strOpt == orow.obj.get("event_id").flatMap(_.strOpt)
      }
    checks.add("x08-expectations-managed", managedOk, s"rows=${e.managed.length}")
    checks.add("x09-expectations-workspaces",
      e.workspaces.size == oracle.canvasMeta.size &&
      e.workspaces.forall((canvas, ws) => oracle.canvasMeta.get(canvas).exists(_._1.contains(ws))),
      s"canvases=${e.workspaces.size}")
    checks.add("x10-expectations-queued",
      e.queuedIds.nonEmpty && e.queuedIds == e.queuedIds.distinct && e.queuedFreshId.nonEmpty,
      s"ids=${e.queuedIds.length}")

end M5Rehearsal