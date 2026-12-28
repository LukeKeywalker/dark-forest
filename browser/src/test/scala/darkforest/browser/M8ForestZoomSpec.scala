package darkforest.browser

import darkforest.screen.m2.ZoomStage
import darkforest.screen.m2.ZoomStage.*

class M8ForestZoomSpec extends munit.FunSuite:
  private def live(scale: Double, prior: ZoomStage): ZoomStage =
    ForestCameraInput.settledStage(scale, prior, keepIndividualNodes = true)

  test("zooming through the old aggregate band keeps the compact watch") {
    val scales = List(1.0, 0.54, 0.23, 0.22, 0.21, 0.05, 0.28, 0.29, 0.65, 0.66)
    val stages = scales.scanLeft[ZoomStage](Full)((previous, scale) => live(scale, previous))
    assertEquals(stages.sliding(2).collect { case List(a, b) if a != b => b }.toList,
      List(Compact, Full))
  }

  test("jump to minimum zoom and restore an old aggregate view without losing children") {
    assertEquals(live(0.05, Full), Compact)
    assertEquals(live(0.05, Aggregate), Compact)
    assertEquals(live(0.25, Aggregate), Compact)
    assertEquals(live(1.0, Compact), Full)
  }

  test("the original aggregate-capable protocol still settles direct jumps") {
    assertEquals(ForestCameraInput.settledStage(0.05, Full, keepIndividualNodes = false), Aggregate)
    assertEquals(ForestCameraInput.settledStage(1.0, Aggregate, keepIndividualNodes = false), Full)
  }
