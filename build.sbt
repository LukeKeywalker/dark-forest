// DarkForest M1 build — owned by Worker A (build owner).
// Scala 3 pure JVM/JS cross-builds for core + wire; JVM stores (memory, postgres),
// conformance (laws), proof/coverage harness (verification), and the server skeleton.
// See tools/engine/contract.md for the coordinated API and layout.

ThisBuild / organization := "darkforest"
ThisBuild / version      := "0.1.0-M1"
ThisBuild / scalaVersion := "3.3.6"

// Bounded, deterministic builds on a modest shared machine.
ThisBuild / parallelExecution := false
ThisBuild / updateOptions     := updateOptions.value.withCachedResolution(true)

// ---- Pinned dependency versions (verified resolvable; see contract.md §1) ----
val catsEffectV  = "3.5.7"
val http4sV      = "0.23.30"
val fs2V         = "3.11.0"
val upickleV     = "3.3.1"
val munitV       = "1.0.4"
val scalacheckV  = "1.18.1"
val disciplineV  = "1.4.0"
val postgresV    = "42.7.7"
val laminarV     = "17.1.0"
val parallelCollV = "1.0.4"

val munit         = "org.scalameta" %% "munit"          % munitV
// munit-scalacheck publishes 1.0.0 then 1.1.0 (no 1.0.x patches); 1.0.0 is the 1.0-series
// integration and is binary-compatible with the pinned munit core 1.0.4 (sbt evicts the
// transitive munit 1.0.0 up to 1.0.4).
val munitScalacheck = "org.scalameta" %% "munit-scalacheck" % "1.0.0"
val scalacheck    = "org.scalacheck" %% "scalacheck"   % scalacheckV
val discipline    = "org.typelevel" %% "discipline-core" % disciplineV
val postgresDriver = "org.postgresql" % "postgresql"    % postgresV

// Common scalac options for every Scala project.
def baseScalacOptions: Seq[String] = Seq(
  "-deprecation",
  "-feature",
  "-unchecked",
  "-source:3.3",
  "-release:21",
)

// Shared/cross source roots follow B's convention: <module>/src/{main,test}/scala is the
// cross source; <module>/{jvm,js}/src/{main,test}/scala holds platform-only code. Each platform
// project's baseDirectory is <root>/<module>/{jvm,js}, so the shared root is its parent. These
// helpers take the (absolute) project base and avoid `.value` inside a plain def.
def sharedMain(base: File): Seq[File] = Seq(base.getParentFile / "src" / "main" / "scala")
def sharedTest(base: File): Seq[File] = Seq(base.getParentFile / "src" / "test" / "scala")

// Root aggregate includes EVERY project (M1-CHECKS.md / coordinator directive): the full build is
// checked unfiltered, and included projects are kept even if a dependency (B's wire/browser, the
// server follow-up) does not yet compile. Failures are reported, never hidden by exclusion.
lazy val root = (project in file("."))
  .aggregate(
    coreJVM, coreJS,
    wireJVM, wireJS,
    browser,
    memory, postgres,
    laws, verification,
    server,
  )
  .settings(
    name := "darkforest-m1",
    publish / skip := true,
  )

// ------------------------------------------------------------------ core (JVM + JS)
lazy val coreJVM = project
  .in(file("core/jvm"))
  .settings(
    name := "core",
    scalacOptions ++= baseScalacOptions,
    Compile / unmanagedSourceDirectories ++= sharedMain(baseDirectory.value),
    Test / unmanagedSourceDirectories ++= sharedTest(baseDirectory.value),
    libraryDependencies += munit % Test,
  )

lazy val coreJS = project
  .in(file("core/js"))
  .enablePlugins(ScalaJSPlugin)
  .settings(
    name := "core",
    scalacOptions ++= baseScalacOptions,
    Compile / unmanagedSourceDirectories ++= sharedMain(baseDirectory.value),
    Test / unmanagedSourceDirectories ++= sharedTest(baseDirectory.value),
    // Scala.js cross-published test lib: %%% resolves munit_sjs1_3 (not the JVM munit_3).
    libraryDependencies += ("org.scalameta" %%% "munit" % munitV % Test),
    // Library cross-build: default (CommonJS) linking so the Scala.js test bridge works.
    // The ES-module bundle is produced only by the `browser` project.
  )

// ------------------------------------------------------------------ wire (JVM + JS)
// B owns wire/src (flat cross tree) + wire/{jvm,js} platform dirs. A wires the build only.
lazy val wireJVM = project
  .in(file("wire/jvm"))
  .dependsOn(coreJVM)
  .settings(
    name := "wire",
    scalacOptions ++= baseScalacOptions,
    Compile / unmanagedSourceDirectories ++= sharedMain(baseDirectory.value),
    Test / unmanagedSourceDirectories ++= sharedTest(baseDirectory.value),
    libraryDependencies += ("com.lihaoyi" %% "upickle" % upickleV),
    libraryDependencies += munit % Test,
  )

lazy val wireJS = project
  .in(file("wire/js"))
  .enablePlugins(ScalaJSPlugin)
  .dependsOn(coreJS)
  .settings(
    name := "wire",
    scalacOptions ++= baseScalacOptions,
    Compile / unmanagedSourceDirectories ++= sharedMain(baseDirectory.value),
    Test / unmanagedSourceDirectories ++= sharedTest(baseDirectory.value),
    // %%% resolves the Scala.js cross-published artifacts (upickle_sjs1_3, munit_sjs1_3).
    libraryDependencies += ("com.lihaoyi" %%% "upickle" % upickleV),
    libraryDependencies += ("org.scalameta" %%% "munit" % munitV % Test),
    // Library cross-build: default (CommonJS) linking; ES module bundle is `browser`'s job.
  )

// ------------------------------------------------------------------ browser (JS, Laminar)
// Private M9 links must never write the preview's dist or share its linker cache.
// This is a guard-owned path under a fresh evidence directory, not an arbitrary
// output override. Normal non-M9 development builds keep their original layout.
def m9Web(base: File): Option[File] = sys.env.get("M9_GUARDED_WEB").map { raw =>
  val web = file(raw)
  val parent = web.getParentFile
  require(web.isAbsolute && web.isDirectory && web.getCanonicalPath == raw &&
    web.getName == "web" && parent.getName.matches("m4-(gate-)?M9-[a-zA-Z0-9._-]+") &&
    parent.getParentFile == (base.getParentFile / "target" / "verification") &&
    !java.nio.file.Files.isSymbolicLink((web / "dist").toPath) &&
    !java.nio.file.Files.isSymbolicLink((parent / "browser-target").toPath), "invalid M9 asset root")
  web
}

lazy val browser = project
  .in(file("browser"))
  .enablePlugins(ScalaJSPlugin)
  .dependsOn(wireJS)
  .settings(
    name := "browser",
    scalacOptions ++= baseScalacOptions,
    libraryDependencies += ("com.raquo" %%% "laminar" % laminarV),
    // M8 lane H (ADDITIVE, Test scope ONLY): munit for browser tests at the SAME
    // pinned version as coreJS (munitV), and a Test-scoped CommonJS linker
    // config so Node-based munit tests can link/run. The PRODUCTION (Compile)
    // ESModule linking and output directories below are UNCHANGED; the root
    // aggregate is UNCHANGED.
    libraryDependencies += ("org.scalameta" %%% "munit" % munitV % Test),
    Test / scalaJSLinkerConfig ~= (_.withModuleKind(ModuleKind.CommonJSModule)),
    scalaJSLinkerConfig ~= (_.withModuleKind(ModuleKind.ESModule)),
    target := m9Web(baseDirectory.value).map(_.getParentFile / "browser-target").getOrElse(baseDirectory.value) / "target",
    Compile / fastLinkJS / scalaJSLinkerOutputDirectory := m9Web(baseDirectory.value).getOrElse(baseDirectory.value / "web") / "dist",
    Compile / fullLinkJS / scalaJSLinkerOutputDirectory := m9Web(baseDirectory.value).getOrElse(baseDirectory.value / "web") / "dist",
  )

// ------------------------------------------------------------------ memory (JVM)
lazy val memory = project
  .in(file("memory"))
  .dependsOn(coreJVM)
  .settings(
    name := "memory",
    scalacOptions ++= baseScalacOptions,
    libraryDependencies += munit % Test,
  )

// ------------------------------------------------------------------ postgres (JVM)
lazy val postgres = project
  .in(file("postgres"))
  // NARROW M3 wiring (coordinator-authorized, m3-B-pin): wireJVM is added SOLELY so the postgres
  // module can share C's event/node ProducerJson (wire/src/.../wire/ingest/ProducerJson.scala);
  // NOT via server. All other postgres settings are unchanged.
  .dependsOn(coreJVM, wireJVM)
  .settings(
    name := "postgres",
    scalacOptions ++= baseScalacOptions,
    libraryDependencies += postgresDriver,
    libraryDependencies += munit % Test,
    Test / fork := true,
  )

// ------------------------------------------------------------------ laws (JVM)
lazy val laws = project
  .in(file("laws"))
  .dependsOn(coreJVM, memory, postgres)
  .settings(
    name := "laws",
    scalacOptions ++= baseScalacOptions,
    libraryDependencies += munit % Test,
    libraryDependencies += munitScalacheck % Test,
    libraryDependencies += scalacheck % Test,
    libraryDependencies += discipline % Test,
    // M3-J-R7: PG ingest (postgres dependsOn wireJVM, which carries upickle) pulls ujson.Str$
    // at laws/test runtime; the forked test JVM (Test/fork) needs it on its runtime classpath
    // (ProducerJson). Pinned to wire's upickleV; Test scope only. Fixes R6 NoClassDefFoundError.
    libraryDependencies += ("com.lihaoyi" %% "upickle" % upickleV % Test),
    Test / fork := true,
  )

// ------------------------------------------------------------------ verification (JVM)
lazy val verification = project
  .in(file("verification"))
  .dependsOn(coreJVM, memory, laws)
  .settings(
    name := "verification",
    scalacOptions ++= baseScalacOptions,
    libraryDependencies += munit % Test,
    libraryDependencies += munitScalacheck % Test,
    libraryDependencies += scalacheck % Test,
    Test / fork := true,
  )

// ------------------------------------------------------------------ server (JVM, Ember)
// Follow-up integration (B / later worker) owns server sources. A defines the project graph:
// depends on wireJVM + postgres, http4s Ember 0.23 + cats-effect + fs2. Excluded from the
// root aggregate until its sources land, so M1 verification stays bounded.
lazy val server = project
  .in(file("server"))
  .dependsOn(wireJVM, postgres, memory % "test->compile")
  .settings(
    name := "server",
    scalacOptions ++= baseScalacOptions,
    libraryDependencies += ("org.http4s" %% "http4s-ember-server" % http4sV),
    libraryDependencies += ("org.http4s" %% "http4s-dsl" % http4sV),
    libraryDependencies += ("org.typelevel" %% "cats-effect" % catsEffectV),
    libraryDependencies += ("co.fs2" %% "fs2-io" % fs2V),
    libraryDependencies += munit % Test,
    Test / fork := true,
  )

// ------------------------------------------------------------------ m8Audit (JVM, NON-aggregated)
// M8 lane H: standalone audit project. Deliberately NOT part of root.aggregate
// (production build graph unchanged) and NOT invoked by any caller-provided
// task. The ONLY sanctioned caller path is tools/engine/m4-slot.sh for the
// exact M8-parity-fixture-* / M8-parity-source-* slugs, which append the
// HARDCODED tasks 'm8Audit/compile' and 'export m8Audit/Runtime/fullClasspath'
// to the same bounded sbt command. dependsOn(server) WITHOUT any change to
// server's own dependencies.
lazy val m8Audit = project
  .in(file("tools/m8/audit"))
  .dependsOn(server)
  .settings(
    name := "m8-audit",
    scalacOptions ++= baseScalacOptions,
  )