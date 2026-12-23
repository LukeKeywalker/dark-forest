// Pinned sbt plugins for the DarkForest M1 build (Worker A owns project/).
// Scala.js cross-build support for coreJS / wireJS / browser. Pinned to 1.17.0 to match the
// Scala.js IR produced by the cross-published test/JSON libs (munit_sjs1, upickle_sjs1).
addSbtPlugin("org.scala-js" % "sbt-scalajs" % "1.17.0")