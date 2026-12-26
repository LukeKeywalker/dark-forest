package darkforest.screen.m4

/**
 * Pure-logic tests for the closed M4 jobs screen vocabulary and bounds
 * (browser/m4-jobs.md, M4-K1). Runs on BOTH platforms: coreJVM and coreJS
 * share `core/src/test/scala`. No DOM, no wire, no I/O. Synthetic fixtures
 * only; no test name contains a gate word.
 */
final class M4JobsScreenSpec extends munit.FunSuite:

  test("section vocabulary is closed, ordered and round-trips its wire keys") {
    assertEquals(M4JobsScreen.SectionOrder.length, 4)
    for (s <- M4JobsScreen.SectionOrder)
      assertEquals(M4JobsScreen.sectionFromWireKey(M4JobsScreen.sectionWireKey(s)), Some(s))
    assertEquals(M4JobsScreen.sectionWireKey(M4JobsScreen.Section.Manage), "manage")
    assertEquals(M4JobsScreen.sectionWireKey(M4JobsScreen.Section.Jobs), "jobs")
    assertEquals(M4JobsScreen.sectionWireKey(M4JobsScreen.Section.Claims), "claims")
    assertEquals(M4JobsScreen.sectionWireKey(M4JobsScreen.Section.Explain), "explain")
    assertEquals(M4JobsScreen.sectionFromWireKey("nope"), None)
    assertEquals(M4JobsScreen.sectionFromWireKey(""), None)
  }

  test("section wire keys are distinct") {
    val keys = M4JobsScreen.SectionOrder.map(M4JobsScreen.sectionWireKey)
    assertEquals(keys.distinct.length, keys.length)
  }

  test("notice vocabulary is closed and round-trips its keys") {
    assertEquals(M4JobsScreen.NoticeOrder.length, 4)
    for (n <- M4JobsScreen.NoticeOrder)
      assertEquals(M4JobsScreen.noticeFromWireKey(M4JobsScreen.noticeKey(n)), Some(n))
    assertEquals(M4JobsScreen.noticeKey(M4JobsScreen.Notice.Manage), "manage")
    assertEquals(M4JobsScreen.noticeKey(M4JobsScreen.Notice.Jobs), "jobs")
    assertEquals(M4JobsScreen.noticeKey(M4JobsScreen.Notice.Claims), "claims")
    assertEquals(M4JobsScreen.noticeKey(M4JobsScreen.Notice.Explain), "explain")
    assertEquals(M4JobsScreen.noticeFromWireKey("nope"), None)
  }

  test("notice keys are distinct from each other") {
    val keys = M4JobsScreen.NoticeOrder.map(M4JobsScreen.noticeKey)
    assertEquals(keys.distinct.length, keys.length)
  }

  test("bounded job and claim stack sizes stay positive and small") {
    assert(M4JobsScreen.MaxJobsShown >= 1)
    assert(M4JobsScreen.MaxJobsShown <= 16)
    assert(M4JobsScreen.MaxActiveJobs >= 1)
    assert(M4JobsScreen.MaxActiveJobs <= 3)
    assert(M4JobsScreen.MaxClaimsPages >= 2)
    assert(M4JobsScreen.MaxClaimsPages <= 16)
  }

  test("claim page limit stays inside the wire 1..100 bound") {
    assert(M4JobsScreen.claimLimitValid(M4JobsScreen.ClaimPageLimit))
    assert(!M4JobsScreen.claimLimitValid(0))
    assert(!M4JobsScreen.claimLimitValid(101))
    assert(M4JobsScreen.claimLimitValid(1))
    assert(M4JobsScreen.claimLimitValid(100))
  }

  test("poll bounds are bounded and positive") {
    assert(M4JobsScreen.StatusPollMillis >= 500)
    assert(M4JobsScreen.StatusPollMillis <= 10000)
    assert(M4JobsScreen.MaxStatusPolls >= 1)
    assert(M4JobsScreen.MaxStatusPolls <= 200)
  }

  test("report rendering bounds stay bounded and positive") {
    assert(M4JobsScreen.MaxWarningsShown >= 1)
    assert(M4JobsScreen.MaxEvidenceShown >= 1)
    assert(M4JobsScreen.MaxReportItemChars >= 64)
    assert(M4JobsScreen.MaxReportItemChars <= 8192)
  }
