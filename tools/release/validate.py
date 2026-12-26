#!/usr/bin/env python3
"""tools/release/validate.py — M5 release independent validators (worker F).

Status: LANDED under F3 (2026-12-24); inventories updated under F5 (STATIC
draft) and LANDED under F6 (K2 r1 / L3 r1 laws pins, e2e v5 named-id
inventory, C6 r02 recover-note pins, 55 self-test controls). The offline
self-test and the read-only validator exercises ran under F3/F4/F6; the first
REAL release execution awaits the assigned M5 build/test slot (P owns tests).
Inventories RE-PINNED for M6 REAL-2 future inputs (2026-12-25, STATIC, no
release activity): laws 115 suites / 1926 minimum tests (server 463);
e2e coverage v6 (13 cases / 231 named ids) with the new literal SHA-256
pin; ALL checks and the 55 self-test controls are INTACT (prior v4 and
other negatives preserved). REAL-7 (2026-12-25, STATIC): M2ProtocolSpec
66 -> 68 — H adds two deterministic stale-base collision safeguard tests;
totals 1928 / server 465; suite count unchanged (115); no weakening.

WHAT THIS IS
  The INDEPENDENT fixed minimum coverage inventory for the M5 release gate
  (tools/release/run). Every requirement is a FROZEN name/count/id inventory
  pinned below from the measured, sanitized evidence of the latest full runs
  (counts/ids/field names ONLY — never bodies/logs/env):
    * laws:  the 115 named direct-module suites (106 V4 + PrivateRuntimeSpec
      43 [D4 r2] + 4 L3 r1 demo suites + 4 M6 REAL-2 suites: MemoryWindow-
      TitlesSpec 5, PgWindowTitlesSpec 5, M6RunTitleSpec 11, M6RunStatusSpec
      8) with EXACT per-suite minimum test counts measured from the current
      test-reports XML (total 1928; server 465; K2 r1 raises CreationSpec
      13/13, MemoryCreationSpec 22, PgCreationSpec 27); Stainless >= 48/48
      uncached + 6 named proofs; mutation 3/3 by name; M1–M4 named laws BOTH
      stores with the EXACT producer formats (ConformanceLaws/ReadConformance/
      M3Conformance/M4Conformance prefixes, seeds 20250101-04).
    * e2e:   literal SHA-256 pin of e2e/coverage.json (v6) + the 13 canonical
      cases / 231 NAMED required ids (per-case frozen sets; obsolete v4 ids
      refused); nested error/failure/skipped rejected at EVERY level;
      fresh metadata.
    * reload: c1..c10 all-true.
    * scale:  ALL 79 exact unique junit case names + ALL gate ids per phase,
      closed ok statuses, phase counts, 100000/1000000 (base) and 1000000/
      1030010 (10x) seed counts, full 600 s holds (holdSeconds + measured
      holdMs), acceptance (never quick).
    * migration: fresh phases.rc EXACT (32 phases, no skips/dups), stable
      manifests, the runtime check inventories (bootstrap 26 / shadow 65 /
      write 30 / recover 22), SQL comparison c01–c10 (34/18/3), drain 9 named
      checks, digest equality, fixture 51/51 + WAL proof + byte identity over
      the TWO real runs, matching import digests, documented meta fields.

DIAGNOSTIC RULE: failures report CLOSED problem ids and pinned expectations
ONLY — never values parsed out of (possibly malformed) evidence.

USAGE (repo root; stdlib only; sanitized JSON on stdout; 0 ok / 1 fail / 2 misuse)
  python3 -B tools/release/validate.py --verb {laws|e2e|reload|scale|migration} \
      --root R --verif V --evid E --marker M --before B
  python3 -B tools/release/validate.py --selftest --scratch FRESH_DIR
"""

import argparse
import hashlib
import json
import os
import re
import sys
import time
import xml.etree.ElementTree as ET

# --------------------------------------------------------------------------------
# FROZEN INVENTORIES (measured from the latest full sanitized runs; update ONLY
# through a reviewed change to this owned file — never derived from a live run).
# --------------------------------------------------------------------------------

LAWS_SUITES = {
    "core/jvm": [
        "darkforest.core.CreationSpec", "darkforest.core.DecisionSpec",
        "darkforest.core.M4RunInfoSpec", "darkforest.core.ManagementSpec",
        "darkforest.core.ViewFilterSpec", "darkforest.core.ingest.IngestClockSpec",
        "darkforest.core.ingest.IngestProjectionSpec",
        "darkforest.core.ingest.IngestReplaySpec",
        "darkforest.core.ingest.IngestRunSpec",
        "darkforest.core.ingest.IngestValidateSpec",
        "darkforest.core.ingest.RichHistorySpec",
        "darkforest.core.management.ExplanationSpec",
        "darkforest.screen.m2.M2ScreenSpec",
        "darkforest.screen.m4.M4JobsScreenSpec",
        "darkforest.screen.m4.M4ScreenSpec",
    ],
    "core/js": [
        "darkforest.core.CreationSpec", "darkforest.core.DecisionSpec",
        "darkforest.core.M4RunInfoSpec", "darkforest.core.ManagementSpec",
        "darkforest.core.ViewFilterSpec", "darkforest.core.ingest.IngestClockSpec",
        "darkforest.core.ingest.IngestProjectionSpec",
        "darkforest.core.ingest.IngestReplaySpec",
        "darkforest.core.ingest.IngestRunSpec",
        "darkforest.core.ingest.IngestValidateSpec",
        "darkforest.core.ingest.RichHistorySpec",
        "darkforest.core.management.ExplanationSpec",
        "darkforest.screen.m2.M2ScreenSpec",
        "darkforest.screen.m4.M4JobsScreenSpec",
        "darkforest.screen.m4.M4ScreenSpec",
    ],
    "wire/jvm": [
        "darkforest.wire.M2WireSpec", "darkforest.wire.M3CodecSpec",
        "darkforest.wire.M4CodecSpec", "darkforest.wire.M4ViewCodecSpec",
        "darkforest.wire.NodeIdExceptionSpec", "darkforest.wire.WireSpec",
        "darkforest.wire.ingest.ProducerJsonSpec",
        "darkforest.wire.m2.M2ProjectionSpec", "darkforest.wire.m3.M3SessionSpec",
    ],
    "wire/js": [
        "darkforest.wire.M2WireSpec", "darkforest.wire.M3CodecSpec",
        "darkforest.wire.M4CodecSpec", "darkforest.wire.M4ViewCodecSpec",
        "darkforest.wire.NodeIdExceptionSpec", "darkforest.wire.WireSpec",
        "darkforest.wire.ingest.ProducerJsonSpec",
        "darkforest.wire.m2.M2ProjectionSpec", "darkforest.wire.m3.M3SessionSpec",
    ],
    "server": [
        "darkforest.server.CanvasAdapterSpec", "darkforest.server.ClaimFlowSpec",
        "darkforest.server.CreationWorkerSpec",
        "darkforest.server.DemoBindingsSpec", "darkforest.server.DemoConfigSpec",
        "darkforest.server.DemoRoutesSpec", "darkforest.server.DemoWsSpec",
        "darkforest.server.HttpRoutesSpec",
        "darkforest.server.HttpSessionSpec", "darkforest.server.IngestHttpSpec",
        "darkforest.server.JdbcSessionStoreSpec", "darkforest.server.M2DiffSpec",
        "darkforest.server.M2InvalidationSpec", "darkforest.server.M2ProtocolSpec",
        "darkforest.server.M3WsSessionSpec", "darkforest.server.M4ReadsConfigSpec",
        "darkforest.server.M4ReadsSessionSpec", "darkforest.server.M4ReadsSpec",
        "darkforest.server.M4ServerConfigSpec", "darkforest.server.M4SessionSpec",
        "darkforest.server.M4WorkerSpec", "darkforest.server.M4WsSessionSpec",
        "darkforest.server.M6RunStatusSpec", "darkforest.server.M6RunTitleSpec",
        "darkforest.server.PgLiveWindowIntegrationSpec",
        "darkforest.server.PgM4IntegrationSpec",
        "darkforest.server.PrivateCanvasAdapterSpec",
        "darkforest.server.PrivateRuntimeSpec",
        "darkforest.server.WsProtocolSpec",
    ],
    "memory": [
        "darkforest.memory.MemoryCreationSpec",
        "darkforest.memory.MemoryExplanationSpec",
        "darkforest.memory.MemoryIngestSpec",
        "darkforest.memory.MemoryJournalRangeSpec",
        "darkforest.memory.MemoryManageSpec",
        "darkforest.memory.MemoryReadSecuritySpec",
        "darkforest.memory.MemoryReadsScaleSpec",
        "darkforest.memory.MemoryReadsSpec",
        "darkforest.memory.MemoryRichHistorySpec",
        "darkforest.memory.MemoryStoreSpec",
        "darkforest.memory.MemoryViewFilterSpec",
        "darkforest.memory.MemoryWindowTitlesSpec",
    ],
    "postgres": [
        "darkforest.postgres.M4RestoreSpec", "darkforest.postgres.PgCreationSpec",
        "darkforest.postgres.PgExplanationSpec", "darkforest.postgres.PgIngestSpec",
        "darkforest.postgres.PgJournalRangeSpec", "darkforest.postgres.PgLiveWindowSpec",
        "darkforest.postgres.PgManagementSpec", "darkforest.postgres.PgReadSecuritySpec",
        "darkforest.postgres.PgReadsScaleSpec", "darkforest.postgres.PgReadsSpec",
        "darkforest.postgres.PgRichHistorySpec", "darkforest.postgres.PgRoutingStampSpec",
        "darkforest.postgres.PgStoreSpec",
        "darkforest.postgres.PgStoreWatcherSameConnSpec",
        "darkforest.postgres.PgViewFilterSpec",
        "darkforest.postgres.PgWindowTitlesSpec",
    ],
    "laws": [
        "darkforest.laws.ConformanceLawsSpec", "darkforest.laws.ConformanceSpec",
        "darkforest.laws.CoreLawsSpec", "darkforest.laws.LockOverlapSpec",
        "darkforest.laws.M3ConformanceSpec", "darkforest.laws.M4ConformanceSpec",
        "darkforest.laws.ReadConformanceSpec",
        "darkforest.laws.ScenarioConformanceSpec",
    ],
    "verification": [
        "darkforest.verification.CoverageInventorySpec",
        "darkforest.verification.NegativeControlsSpec",
    ],
}

# EXACT per-suite minimum test counts (measured from the current test-reports
# XML: 115 suites / 1928 tests / server 465 — K2 r1 creation counts + L3 r1
# demo suites; D4 r2 PrivateRuntimeSpec 43; M6 REAL-2 ADDITIVE +4 suites
# +29 tests: MemoryWindowTitlesSpec 5, PgWindowTitlesSpec 5, M6RunTitleSpec
# 11, M6RunStatusSpec 8; REAL-7 ADDITIVE +2 tests: M2ProtocolSpec 66 -> 68,
# two deterministic stale-base collision safeguard tests). A suite reporting
# FEWER fails.
LAWS_SUITE_MIN = {
    "core/jvm": {
        "darkforest.core.CreationSpec": 13, "darkforest.core.DecisionSpec": 13,
        "darkforest.core.M4RunInfoSpec": 14, "darkforest.core.ManagementSpec": 22,
        "darkforest.core.ViewFilterSpec": 18,
        "darkforest.core.ingest.IngestClockSpec": 8,
        "darkforest.core.ingest.IngestProjectionSpec": 15,
        "darkforest.core.ingest.IngestReplaySpec": 12,
        "darkforest.core.ingest.IngestRunSpec": 28,
        "darkforest.core.ingest.IngestValidateSpec": 23,
        "darkforest.core.ingest.RichHistorySpec": 14,
        "darkforest.core.management.ExplanationSpec": 16,
        "darkforest.screen.m2.M2ScreenSpec": 28,
        "darkforest.screen.m4.M4JobsScreenSpec": 8,
        "darkforest.screen.m4.M4ScreenSpec": 27,
    },
    "core/js": {
        "darkforest.core.CreationSpec": 13, "darkforest.core.DecisionSpec": 13,
        "darkforest.core.M4RunInfoSpec": 14, "darkforest.core.ManagementSpec": 22,
        "darkforest.core.ViewFilterSpec": 18,
        "darkforest.core.ingest.IngestClockSpec": 8,
        "darkforest.core.ingest.IngestProjectionSpec": 15,
        "darkforest.core.ingest.IngestReplaySpec": 12,
        "darkforest.core.ingest.IngestRunSpec": 28,
        "darkforest.core.ingest.IngestValidateSpec": 23,
        "darkforest.core.ingest.RichHistorySpec": 14,
        "darkforest.core.management.ExplanationSpec": 16,
        "darkforest.screen.m2.M2ScreenSpec": 28,
        "darkforest.screen.m4.M4JobsScreenSpec": 8,
        "darkforest.screen.m4.M4ScreenSpec": 27,
    },
    "wire/jvm": {
        "darkforest.wire.M2WireSpec": 16, "darkforest.wire.M3CodecSpec": 14,
        "darkforest.wire.M4CodecSpec": 20, "darkforest.wire.M4ViewCodecSpec": 7,
        "darkforest.wire.NodeIdExceptionSpec": 4, "darkforest.wire.WireSpec": 41,
        "darkforest.wire.ingest.ProducerJsonSpec": 31,
        "darkforest.wire.m2.M2ProjectionSpec": 59,
        "darkforest.wire.m3.M3SessionSpec": 19,
    },
    "wire/js": {
        "darkforest.wire.M2WireSpec": 16, "darkforest.wire.M3CodecSpec": 14,
        "darkforest.wire.M4CodecSpec": 20, "darkforest.wire.M4ViewCodecSpec": 7,
        "darkforest.wire.NodeIdExceptionSpec": 4, "darkforest.wire.WireSpec": 41,
        "darkforest.wire.ingest.ProducerJsonSpec": 31,
        "darkforest.wire.m2.M2ProjectionSpec": 59,
        "darkforest.wire.m3.M3SessionSpec": 19,
    },
    "server": {
        "darkforest.server.CanvasAdapterSpec": 24, "darkforest.server.ClaimFlowSpec": 6,
        "darkforest.server.CreationWorkerSpec": 19,
        "darkforest.server.DemoBindingsSpec": 9,
        "darkforest.server.DemoConfigSpec": 7,
        "darkforest.server.DemoRoutesSpec": 10,
        "darkforest.server.DemoWsSpec": 8,
        "darkforest.server.HttpRoutesSpec": 4, "darkforest.server.HttpSessionSpec": 9,
        "darkforest.server.IngestHttpSpec": 10,
        "darkforest.server.JdbcSessionStoreSpec": 3,
        "darkforest.server.M2DiffSpec": 10, "darkforest.server.M2InvalidationSpec": 71,
        "darkforest.server.M2ProtocolSpec": 68, "darkforest.server.M3WsSessionSpec": 19,
        "darkforest.server.M4ReadsConfigSpec": 10,
        "darkforest.server.M4ReadsSessionSpec": 9,
        "darkforest.server.M4ReadsSpec": 18,
        "darkforest.server.M4ServerConfigSpec": 7,
        "darkforest.server.M4SessionSpec": 22, "darkforest.server.M4WorkerSpec": 11,
        "darkforest.server.M4WsSessionSpec": 6,
        "darkforest.server.M6RunStatusSpec": 8,
        "darkforest.server.M6RunTitleSpec": 11,
        "darkforest.server.PgLiveWindowIntegrationSpec": 5,
        "darkforest.server.PgM4IntegrationSpec": 3,
        "darkforest.server.PrivateCanvasAdapterSpec": 20,
        "darkforest.server.PrivateRuntimeSpec": 43,
        "darkforest.server.WsProtocolSpec": 15,
    },
    "memory": {
        "darkforest.memory.MemoryCreationSpec": 22,
        "darkforest.memory.MemoryExplanationSpec": 16,
        "darkforest.memory.MemoryIngestSpec": 21,
        "darkforest.memory.MemoryJournalRangeSpec": 13,
        "darkforest.memory.MemoryManageSpec": 33,
        "darkforest.memory.MemoryReadSecuritySpec": 13,
        "darkforest.memory.MemoryReadsScaleSpec": 2,
        "darkforest.memory.MemoryReadsSpec": 27,
        "darkforest.memory.MemoryRichHistorySpec": 9,
        "darkforest.memory.MemoryStoreSpec": 11,
        "darkforest.memory.MemoryViewFilterSpec": 16,
        "darkforest.memory.MemoryWindowTitlesSpec": 5,
    },
    "postgres": {
        "darkforest.postgres.M4RestoreSpec": 1,
        "darkforest.postgres.PgCreationSpec": 27,
        "darkforest.postgres.PgExplanationSpec": 17,
        "darkforest.postgres.PgIngestSpec": 22,
        "darkforest.postgres.PgJournalRangeSpec": 7,
        "darkforest.postgres.PgLiveWindowSpec": 32,
        "darkforest.postgres.PgManagementSpec": 30,
        "darkforest.postgres.PgReadSecuritySpec": 24,
        "darkforest.postgres.PgReadsScaleSpec": 9,
        "darkforest.postgres.PgReadsSpec": 28,
        "darkforest.postgres.PgRichHistorySpec": 9,
        "darkforest.postgres.PgRoutingStampSpec": 28,
        "darkforest.postgres.PgStoreSpec": 12,
        "darkforest.postgres.PgStoreWatcherSameConnSpec": 14,
        "darkforest.postgres.PgViewFilterSpec": 17,
        "darkforest.postgres.PgWindowTitlesSpec": 5,
    },
    "laws": {
        "darkforest.laws.ConformanceLawsSpec": 2, "darkforest.laws.ConformanceSpec": 6,
        "darkforest.laws.CoreLawsSpec": 4, "darkforest.laws.LockOverlapSpec": 2,
        "darkforest.laws.M3ConformanceSpec": 3,
        "darkforest.laws.M4ConformanceSpec": 3,
        "darkforest.laws.ReadConformanceSpec": 4,
        "darkforest.laws.ScenarioConformanceSpec": 23,
    },
    "verification": {
        "darkforest.verification.CoverageInventorySpec": 3,
        "darkforest.verification.NegativeControlsSpec": 3,
    },
}
LAWS_SUITE_TOTAL = sum(len(v) for v in LAWS_SUITES.values())          # 115
LAWS_TOTAL_MIN = sum(v for t in LAWS_SUITE_MIN.values() for v in t.values())  # 1928

STAINLESS_PROOFS = (
    "freshEligibleAcquisitionSucceeds", "onlyOwnerCanRelease",
    "realChangeIncrementsExactlyOnce", "releaseEffectRequiresOwnership",
    "staleRequestsPreserveState", "twoSerializedClaimsCannotBothWin",
)
STAINLESS_TOTAL_FLOOR = 48
STAINLESS_RE = re.compile(
    r"total:\s*(\d+)\s+valid:\s*(\d+)\s+\((\d+) from cache,\s*(\d+) trivial\)"
    r"\s+invalid:\s*(\d+)\s+unknown:\s*(\d+)")

MUTATION_NAMES = ("unchanged-label", "stale-rev", "ownership-write")
MUTATION_SUBDIRS = ("baseline",) + MUTATION_NAMES
MUTATION_BASELINE_LINE = (
    "mutation-controls: baseline passes on unmodified sources; "
    "all 3 negative controls caught (scratch copies; repo sources unmodified)")

# Exact producer prefixes (laws/src/test/scala/darkforest/laws/*Spec.scala):
#   ConformanceLaws[kind] / ReadConformance[kind] / M3Conformance[kind] /
#   M4Conformance[kind], each printing per-property lines and one aggregate.
LAW_PREFIX = {"M1": "ConformanceLaws", "M2": "ReadConformance",
              "M3": "M3Conformance", "M4": "M4Conformance"}
LAW_SEEDS = {"M1": "20250101", "M2": "20250102", "M3": "20250103", "M4": "20250104"}
LAW_RULESETS = {
    "M1": "forest-claim-invariants", "M2": "forest-read-invariants",
    "M3": "m3-creation-ingest-invariants",
    "M4": "m4-management-explain-view-invariants",
}
LAW_COUNTS = {"M1": 4, "M2": 10, "M3": 7, "M4": 8}
LAW_NAMES = {
    "M1": ("propHead", "propJournal", "propOwnership", "propAudit"),
    "M2": ("propWindowShape", "propNoLeak", "propOverlap", "propPatchEquivalence",
           "propResolve", "propHistoryPaging", "propResolveUntrusted",
           "propUntrustedAnchorEqualsUnknown",
           "propUntrustedAnchorAggregateEqualsUnknown",
           "propRemovedHiddenAnchorEqualsUnknown"),
    "M3": ("propPlantIdempotency", "propCreationAccessScope", "propDispatchRecovery",
           "propConfirmProjection", "propIngestAtomicity", "propArchiveLifecycle",
           "propIngestScope"),
    "M4": ("propManageGrantScope", "propManageOwnershipPins",
           "propManageIdempotencyReplays", "propManageDispatchCas",
           "propManageTransferBlocking", "propExplanationGuardFold",
           "propExplanationDispatchBounds", "propViewFilterRichHistory"),
}
LAW_MIN_SUCCEEDED = 30
STORES = ("memory", "postgres")

# e2e v6 NAMED required-id inventory (13 cases / 231 ids; plant 26, demo 17,
# m6-real 10).
# Delta review vs v5 (independent, source-pinned): m6-real case + its 10 ids
# NEW ([M6-REOPEN-REAL-20261225] REAL-1 canonical case); ALL other cases
# unchanged. Delta vs v4: plant 22 -> 26 (decision-2 auto-claim ids added;
# the OBSOLETE v4 id plant-claim-confirmed-rev0 is SUPERSEDED and MUST NOT
# appear); demo case + 17 ids NEW ([M5-DEMO-CREATOR-20261224-0859] decision
# 1). webgl2-nonblank-card is an intentional cross-case shared observation
# (claim-race AND claim-lifetime): per-case uniqueness is enforced; the
# total is the sum of per-case counts (231).
E2E_CASE_IDS = {
    "claim-race": [
        "claim-label-darkforest", "race-baseline-free-rev7",
        "race-commit-blocking-evidence", "race-commit-single-winner",
        "race-commit-ben-conflict-visible", "race-commit-ben-authorized-history",
        "race-commit-both-see-owner-rev8",
        "race-commit-sql-audit-journal-receipts", "race-commit-unrelated-unchanged",
        "webgl2-nonblank-card", "race-rollback-blocking-evidence",
        "race-rollback-abort-evidence", "race-rollback-ben-wins",
        "race-rollback-ana-reconnects", "race-rollback-sql",
    ],
    "claim-lifetime": [
        "lifetime-owner-persists-restart", "lifetime-reconnect-reauth",
        "lifetime-foreign-release-denied", "lifetime-release-then-reclaim",
        "lifetime-both-see-new-owner", "webgl2-nonblank-card",
    ],
    "stale-owner": [
        "stale-pinned-revision", "stale-release-rejected",
        "stale-historical-receipt-faithful", "stale-delayed-receipt-setup",
        "stale-owner-receipt-consumed-by-ui", "stale-badge-no-regression",
        "stale-unrelated-telemetry-inert",
    ],
    "access": [
        "access-foreign-origin-ws-403", "access-foreign-origin-test-session-403",
        "access-forwarded-header-403", "access-unknown-actor-400",
        "access-unauthenticated-ws-refused", "access-actor-injection-rejected",
        "access-setup-ana-claim", "access-rae-reader-view",
        "access-history-authorized-rae", "access-rae-claim-unavailable-no-leak",
        "access-maple-forbidden",
    ],
    "m2-window": [
        "win-progressive-active", "win-hand-order", "win-sql-baseline-flat",
        "win-traverse-bidirectional", "win-dfs-overlap-no-duplicates",
        "win-sql-id-positions", "win-adjacent-window-overlap",
        "win-clipped-edge-pixels", "win-severity-reorder", "win-fold-unfold",
        "win-newroot-top", "win-newroot-scrolled-indicator",
        "win-anchor-drift-2px", "win-newroot-deep-offwindow-counts",
        "win-anchor-lost-fallback", "win-resolve-canonical-pin",
        "win-selection-eviction-survival", "win-history-multipage-live",
        "win-final-fresh-read", "win-bounded-window-reads",
    ],
    "m2-zoom": [
        "zoom-real-wheel-stage", "zoom-aggregate-measured-count",
        "zoom-expand-members-no-claim", "zoom-compact-full",
        "zoom-reduced-motion", "zoom-gl-hit-selection", "zoom-active-picking",
        "zoom-gl-context-loss-restore", "zoom-rapid-reversals",
        "zoom-held-obsolete-chunk", "zoom-pointer-anchoring",
        "zoom-fallback-non-webgl", "zoom-bounded-window-reads",
    ],
    "m2-stream-recovery": [
        "sr-snapshot-hold-tail-commit", "sr-fault-slots-active-reset",
        "sr-delayed-notify-patch", "sr-absent-notify-patch",
        "sr-omit-chunk-resnapshot", "sr-bad-base-resnapshot",
        "sr-journal-gap-exhausted", "sr-cmd-ack-lost-offscreen",
        "sr-reconnect-fresh-auth", "sr-history-denied-maple",
        "sr-history-denied-hidden", "sr-resolve-denied-no-leak",
        "sr-resolve-child-canonical", "sr-reader-full-read",
        "sr-bounded-window-no-forest-download", "sr-final-fresh-read",
    ],
    "ingest": [
        "ing-http-preflight-token-wired", "ing-reporter-baseline-delivery",
        "ing-reporter-restart-persistence", "ing-reporter-local-duplicate-merge",
        "ing-reporter-server-enrichment", "ing-reporter-conflict-quarantine-400",
        "ing-reporter-server400-split-quarantine", "ing-reporter-wrong-key-retry",
        "ing-http-auth-missing-401", "ing-http-auth-wrong-401",
        "ing-http-auth-cookie-ignored-401", "ing-http-duplicate-auth-header-401",
        "ing-http-invalid-mix-atomic-400", "ing-http-conflict-replay-400",
        "ing-http-conflict-source-400", "ing-http-clock-tie-by-event-id",
        "ing-http-clock-late-older-born-min", "ing-http-clock-newer-wins",
        "ing-http-first-seen-enrichment", "ing-http-cycle-inbatch-rollback",
        "ing-http-cycle-crossbatch-both-directions", "ing-http-exact-duplicate-inert",
        "ing-http-batch-1-204", "ing-http-batch-500-204", "ing-http-batch-501-400",
        "ing-http-batch-empty-400", "ing-http-size-1mib-204",
        "ing-http-size-over-1mib-413", "ing-http-size-mount2-1mib-204",
        "ing-http-size-mount2-over-413", "ing-http-chunked-1mib-204",
        "ing-http-chunked-over-1mib-413", "ing-http-size-zero-cl-413",
        "ing-http-malformed-utf8-400", "ing-http-204-empty-body",
        "ing-m2-legacy-root-projection", "ing-m2-legacy-root-visible-browser",
        "ing-m2-legacy-root-history", "ing-m2-archive-hide",
        "ing-m2-archive-hidden-history-denied", "ing-m2-reactivate-visible",
        "ing-m2-maple-root-ineligible", "ing-m2-claim-rev-unaffected",
        "ing-leak-transcript-not-in-wire", "ing-leak-transcript-not-in-dom",
        "ing-leak-history-safe-data",
    ],
    "plant": [
        "plant-overlap-two-blocked-backends",
        "plant-pending-canonical-author-only",
        "plant-pending-unclaimable-no-public-row",
        "plant-overlap-distinct-uuids-effects",
        "plant-autoclaim-first-visible-owner-rev1",
        "plant-timeout-lookup-same-uuid-confirmed",
        "plant-response-first-observer-post",
        "plant-autoclaim-rev1-release-replay-reclaim",
        "plant-telemetry-preserves-rev-owner",
        "plant-observer-first-history-after-confirm",
        "plant-autoclaim-nonowner-denied-zero-effects",
        "plant-autoclaim-nonowner-manage-denied-m4",
        "plant-autoclaim-teammate-view-history", "plant-teammate-live-dom",
        "plant-reader-no-choices-denied", "plant-unauthorized-refusal-receipt",
        "plant-duplicate-identical-replayed",
        "plant-duplicate-different-input-reuse", "plant-cross-family-command-reuse",
        "plant-unknown-timeout-uncertain", "plant-terminal-no-public-visibility",
        "plant-definite-refusal-failed", "plant-crash-after-remote-success-recovery",
        "plant-crash-sql-unique-effects", "plant-crash-ui-settles-after-restart",
        "plant-effect-ledger-exact",
    ],
    "legacy": [
        "legacy-fixture-posted", "legacy-gl-dom-tree-parity",
        "legacy-replay-late-outoforder-preserving",
        "legacy-search-offwindow-ancestors", "legacy-search-hidden-nonleak",
        "legacy-workspace-filter", "legacy-time-rolling", "legacy-time-custom",
        "legacy-failed-unclaimed", "legacy-outcome-activity-filters",
        "legacy-filter-summary-reset", "legacy-keyboard-traversal-zoom",
        "legacy-anchor-selection-pins", "legacy-marquee-mouse",
        "legacy-folds-view-private", "legacy-mobile-touch-indented",
        "legacy-themes-pixels", "legacy-run-info-context-tokens",
        "legacy-rich-history-diagnostics", "legacy-no-auto-explanation",
        "legacy-badge-ladder-same-head", "legacy-rolling-expiry-same-head",
        "legacy-frozen-clock-projection", "legacy-revoke-purge-focus",
    ],
    "guarded": [
        "guarded-fixture-baseline", "guarded-nonowner-manage-denied",
        "guarded-spoofed-actor-refused", "guarded-foreign-workspace-denied",
        "guarded-observer-ws-credential-rejected",
        "guarded-queued-recheck-cancelled",
        "guarded-inflight-dispatched-blocked", "guarded-ui-multi-archive",
        "guarded-applied-hide-preserve-owner", "guarded-stale-changeback-explicit",
        "guarded-delete-tombstone-terminal", "guarded-idempotent-replay",
        "guarded-no-cross-owner-cascade", "guarded-my-claims-owner-only",
        "guarded-archived-release-button", "guarded-explain-on-demand",
        "guarded-explain-wrong-user-denied", "guarded-capabilities-hidden-denied",
        "guarded-config-disabled-refusals", "guarded-read-revocation-purge",
    ],
    "demo": [
        "demo-shell-marker-gated", "demo-picker-contract",
        "demo-exchange-strict", "demo-binding-never-stored",
        "demo-two-users-concurrent-mount", "demo-direct-owner-current-claim",
        "demo-teammate-view-ben", "demo-rae-read-only-server-perms",
        "demo-pending-claim-held-before-switch",
        "demo-switch-clears-rebinds", "demo-switch-discards-pending-commands",
        "demo-rebound-rae-denied-claim", "demo-switch-no-auto-release",
        "demo-other-tab-unaffected", "demo-reload-persistence",
        "demo-mode-off-fail-closed", "demo-synthetic-no-canvas",
    ],
    "m6-real": [
        "m6real-stock-baseline", "m6real-ingest-bounded-batches",
        "m6real-sql-store-parity", "m6real-list-selected-claim",
        "m6real-list-authority", "m6real-filter-authority",
        "m6real-driver-pairs", "m6real-driver-cases-expected",
        "m6real-patch-live-title", "m6real-reconnect-persists-selected",
    ],
}
assert sum(len(v) for v in E2E_CASE_IDS.values()) == 231
E2E_CASES = {c: len(v) for c, v in E2E_CASE_IDS.items()}   # derived counts
E2E_TOTAL_IDS = 231
E2E_SEED = 21627
# LITERAL SHA-256 pin of the tracked e2e/coverage.json inventory (v6, 13 cases,
# 231 named ids; coordinator-provided literal for the M6 REAL-2 re-pin — the
# prior v5 pin 17844daf… applied to the superseded 12-case inventory).
E2E_COVERAGE_SHA = "2ac97462934213fc6b3d7bae3a7822009d38252f77fc9d02a3c0dbe9be857f17"

RELOAD_IDS = tuple("c%d" % i for i in range(1, 11))

# --- scale: the EXACT 79 junit case names + gate ids (measured AA1-r1) -----------
SCALE_BASE_IDS = (
    "hold-duration", "seed-nodes", "seed-conversations", "seed-events",
    "seed-projection", "seed-validation", "sql-validation", "subscribe-p95",
    "commit-badge-p95", "claim-visibility-p95", "release-visibility-p95",
    "claim-db-effects", "patch-frame-correlation", "claim-action-facts",
    "claim-cycle-cadence", "attribution-consistency", "geometry-total",
    "window-detail", "outstanding", "retained", "teardown-clean",
    "metrics-integrity", "live-counts", "sockets", "patch-gap-generation-bound",
    "routing-metrics", "stalled-reader", "ingest-rate", "ingest-atomic",
    "ingest-events-exact", "ingest-activity-exact", "server-ack-recorded",
    "resource-samples", "resource-cpu-calibrated", "evidence-honest",
    "contention-sampled")
SCALE_10X_IDS = tuple("seed-events-present" if g == "seed-events" else g
                      for g in SCALE_BASE_IDS)
SCALE_EXTRA_IDS = ("event-growth-exact", "disk-headroom")
SCALE_REPEAT_IDS = ("repeat-geometry-bounded", "repeat-detail-bounded",
                    "repeat-retained-bounded", "repeat-outstanding-bounded",
                    "repeat-10x-actual")
SCALE_NAMES = tuple(
    ["base.%s" % g for g in SCALE_BASE_IDS]
    + ["10x.%s" % g for g in SCALE_10X_IDS]
    + ["10x.extra.%s" % g for g in SCALE_EXTRA_IDS]
    # junit repeat cases carry a "repeat." CLASS prefix (measured: the actual
    # names are repeat.repeat-*; F3 exercise caught the missing prefix).
    + ["repeat.%s" % g for g in SCALE_REPEAT_IDS])
SCALE_JUNIT_TESTS = 79
SCALE_SEED_NODES = {"base": 100000, "10x": 1000000}
SCALE_SEED_EVENTS = {"base": 1000000, "10x": 1030010}
SCALE_HOLD_SECONDS = 600
SCALE_HOLD_MS = 600000
SCALE_SEED = 21627

# --- migration: the FIXED 32-phase inventory (worker H summary.py PHASE_ORDER) ----
MIGRATION_PHASES = (
    "fixture_r1", "fixture_r2", "fixture_validate", "offline_check",
    "offline_transform", "sbt_classpath", "extract_classpath",
    "create_shadow_db", "bootstrap", "neg_changed_source", "neg_malformed_source",
    "neg_oracle_present", "neg_nested_run_dir", "neg_constraint_rollback",
    "preflight_darkforest", "import_darkforest", "preflight_m5_shadow",
    "import_m5_shadow", "assert_equality", "compare_sqlite_pg", "digest_pre",
    "shadow", "digest_post", "digest_compare", "drain_rollback", "write",
    "nonempty_refusal", "digest_shadow_postwrite", "equality_shadow_postwrite",
    "restore_create", "restore_pipe", "recover",
)
MIGRATION_CHECK_TOTALS = {"bootstrap": 26, "shadow": 65, "write": 30, "recover": 22}
COMPARE_IDS = ("c01-arrival-order", "c02-events", "c03-source-refs",
               "c04-transcript", "c05-nodes-clocks", "c06-managed",
               "c07-quarantine", "c08-counts-head", "c09-no-fabricated-effects",
               "c10-visibility-claims")
DRAIN_IDS = ("restore-integrity", "restore-events-34", "dupes-present-pre",
             "drain1-integrity", "drain1-one-fresh", "drain1-dupes-suppressed",
             "drain2-integrity", "drain2-still-one-fresh", "drain2-dupes-suppressed")
CONTROL_NAMES = ("changed-source", "malformed-source", "oracle-present",
                 "nested-run-dir", "constraint-rollback", "nonempty-refusal")
MIGRATION_COUNTS = {"events": 34, "nodes": 18, "managed": 3, "event_sources": 3,
                    "transcript_failures": 1, "explanations": 1,
                    "source_revision_version": 2}
MIGRATION_SELFCHECKS = 51
MIGRATION_VERSION = 40

# Recover-phase CLOSED numeric notes (C6 r02 measured,
# m5-migration-20261224T084831Z-3695126). Pre-creator-era notes (C4,
# m5-migration-20261224T072905Z-3163137) DIFFER and MUST be refused — the
# decision-2 exclusive-claim evidence ([M5-DEMO-CREATOR-20261224-0859]) only
# exists in the post-creator runs.
RECOVER_NOTE_PINS = {
    "r02-restored-end-state": "head=2 receipts=4 audit=5 journal=2 planted=0",
    "r05-confirm-once": "head=3 receipts=4 ledger=1 restartHead=3",
    "r07-release-restored-only": "plant=Released(2) replayed=true stale=Stale "
                                 "alpha=Released(2) head=5",
    "r08-authoritative-invariant": "tables=31 head=2 receipts=4 audit=5 journal=2",
}

# validation_notes is a per-artifact dict (measured, full run): the EXACT key
# set is frozen (additions/removals require a reviewed inventory update).
MIGRATION_VALIDATION_NOTE_KEYS = (
    "bootstrap.json", "check-bootstrap.json", "check-recover.json",
    "check-shadow.json", "check-write.json", "compare-sqlite-pg.json",
    "digest-compare.json", "drain-summary.json", "fixture-validate.json",
    "import-darkforest", "import-m5_shadow", "import-report-darkforest.json",
    "import-report-m5_shadow.json", "neg-changed-source.json",
    "neg-constraint-rollback.json", "neg-malformed-source.json",
    "neg-nested-run-dir.json", "neg-nonempty-refusal.json",
    "neg-oracle-present.json", "offline-transform-report.json",
    "offline_check", "offline_transform", "recover.json", "shadow.json",
    "write.json",
)
assert len(MIGRATION_VALIDATION_NOTE_KEYS) == 25

# --- migration: RAW per-phase named-check inventories (F3) ------------------------
# EXACT required ids, frozen from tools/migration/harness/check_phase.py
# PHASE_CHECKS (the harness's own frozen minimum inventory) — validated
# INDEPENDENTLY of summary.json / check-*.json wrappers. 26+65+30+22 = 143.
MIGRATION_RAW_COMMON = (
    "legacy-selfcheck-passed", "oracle-selfcheck-flag", "queued-present", "expectations-present",
    "x01-expectations-counts", "x02-expectations-version", "x03-expectations-hidden", "x04-expectations-orders",
    "x05-expectations-badges", "x06-expectations-born", "x07-expectations-run-seconds", "x08-expectations-managed",
    "x09-expectations-workspaces", "x10-expectations-queued"
)
MIGRATION_RAW_BOOTSTRAP = (
    "b01-env-gate", "b02-pg-major-16", "b03-migrations-exact", "b04-empty-tables-checked",
    "b04-core-tables-empty", "b05-rehearsal-schema-absent", "b06-shadow-db-exists", "b07-pg-major-16",
    "b08-migrations-exact", "b09-empty-tables-checked", "b09-core-tables-empty", "b10-rehearsal-schema-absent"
)
MIGRATION_RAW_SHADOW_PER_DB = (
    "s01-import-present", "s02-event-payload-roundtrip", "s03-node-record-roundtrip", "s04-clock-parity",
    "s05-canvas-parity", "s06-window-visible-set", "s07-window-birth-and-order", "s07b-ui-order-pin",
    "s08-window-badges", "s09-ownership-unclaimed", "s10-resolve-parity", "s10b-hidden-lookup-refusal",
    "s11-rich-history-parity", "s12-hidden-history-refusal", "s13-teammate-history", "s14-registered-order-counts",
    "s15-quarantine-audit", "s16-no-effects", "s18-public-data-authority"
)
MIGRATION_RAW_SHADOW_NODES = (
    "canvas:00000000-0000-0000-0000-000000000066", "session:alpha-work",
    "session:beta-work", "session:clock-tie",
    "session:enrich", "session:turn-then-failed"
)
MIGRATION_RAW_WRITE = (
    "w01-preconditions", "w01b-queued-recipe", "w01c-fresh-id-resolved", "w01d-fresh-id-pin",
    "w02-queued-dedup-first-accept", "w03-queued-dedup-second-accept", "w04-tombstones-preserved", "w05-claim-ana-rev0-to-1",
    "w06-teammate-read-and-unavailable", "w07-foreign-conflict-no-auto-release", "w08-claim-replay-idempotent", "w09-plant-pending-reserved",
    "w10-plant-dispatched-takework", "w11-ledger-exactly-one-create", "w12-abandoned-rediscovery-readonly", "w13-durable-summary"
)
MIGRATION_RAW_RECOVER = (
    "r01-ledger-exactly-one", "r02-restored-end-state", "r03-restore-digest-parity", "r04-worker-startup-recovery",
    "r05-confirm-once", "r06-authoritative-untouched", "r07-release-restored-only", "r08-authoritative-invariant"
)
MIGRATION_RAW_SHADOW = (
    "s01-import-present/darkforest", "s02-event-payload-roundtrip/darkforest", "s03-node-record-roundtrip/darkforest",
    "s04-clock-parity/darkforest", "s05-canvas-parity/darkforest", "s06-window-visible-set/darkforest",
    "s07-window-birth-and-order/darkforest", "s07b-ui-order-pin/darkforest", "s08-window-badges/darkforest",
    "s09-ownership-unclaimed/darkforest", "s10-resolve-parity/darkforest", "s10b-hidden-lookup-refusal/darkforest",
    "s11-rich-history-parity/darkforest", "s12-hidden-history-refusal/darkforest", "s13-teammate-history/darkforest",
    "s14-registered-order-counts/darkforest", "s15-quarantine-audit/darkforest", "s16-no-effects/darkforest",
    "s18-public-data-authority/darkforest", "s01-import-present/m5_shadow", "s02-event-payload-roundtrip/m5_shadow",
    "s03-node-record-roundtrip/m5_shadow", "s04-clock-parity/m5_shadow", "s05-canvas-parity/m5_shadow",
    "s06-window-visible-set/m5_shadow", "s07-window-birth-and-order/m5_shadow", "s07b-ui-order-pin/m5_shadow",
    "s08-window-badges/m5_shadow", "s09-ownership-unclaimed/m5_shadow", "s10-resolve-parity/m5_shadow",
    "s10b-hidden-lookup-refusal/m5_shadow", "s11-rich-history-parity/m5_shadow", "s12-hidden-history-refusal/m5_shadow",
    "s13-teammate-history/m5_shadow", "s14-registered-order-counts/m5_shadow", "s15-quarantine-audit/m5_shadow",
    "s16-no-effects/m5_shadow", "s18-public-data-authority/m5_shadow", "s11-node-history/darkforest/canvas:00000000-0000-0000-0000-000000000066",
    "s11-node-history/darkforest/session:alpha-work", "s11-node-history/darkforest/session:beta-work", "s11-node-history/darkforest/session:clock-tie",
    "s11-node-history/darkforest/session:enrich", "s11-node-history/darkforest/session:turn-then-failed", "s11-node-history/m5_shadow/canvas:00000000-0000-0000-0000-000000000066",
    "s11-node-history/m5_shadow/session:alpha-work", "s11-node-history/m5_shadow/session:beta-work", "s11-node-history/m5_shadow/session:clock-tie",
    "s11-node-history/m5_shadow/session:enrich", "s11-node-history/m5_shadow/session:turn-then-failed", "s17-cross-db-parity"
)

MIGRATION_RAW_IDS = {
    "bootstrap": MIGRATION_RAW_COMMON + MIGRATION_RAW_BOOTSTRAP,
    "shadow": MIGRATION_RAW_COMMON + MIGRATION_RAW_SHADOW,
    "write": MIGRATION_RAW_COMMON + MIGRATION_RAW_WRITE,
    "recover": MIGRATION_RAW_COMMON + MIGRATION_RAW_RECOVER,
}
assert sum(len(v) for v in MIGRATION_RAW_IDS.values()) == 143, "raw check ids must total 143"
assert set(MIGRATION_RAW_IDS) == {"bootstrap", "shadow", "write", "recover"}

# Shadow CLOSED diff registry (C4-measured): exact reason -> count; every entry
# carries exactly the closed keys {detail, reason, scope}. Total 70.
SHADOW_DIFF_REASONS = {
    "order.legacy-tree-vs-pg-projection": 22,
    "order.legacy-ui-priority-vs-pg-sibling": 10,
    "projection.default-state-idle": 6,
    "projection.registered-workspace-inheritance": 20,
    "redaction.pending-job-meta": 2,
    "redaction.public-surface": 10,
}
SHADOW_DIFF_TOTAL = 70
assert sum(SHADOW_DIFF_REASONS.values()) == SHADOW_DIFF_TOTAL

# Import reports (import-report-darkforest.json / import-report-m5_shadow.json):
# EXACT 15 digest tables per DB (matching digest-compare tables_compared),
# EXACT counts (identical in both DBs), source = the WAL-backed backup sha.
IMPORT_DIGEST_TABLES = (
    "conversations", "forests", "ingest_events", "ingest_managed", "ingest_meta",
    "ingest_nodes", "m5_rehearsal.import_audit", "m5_rehearsal.legacy_order",
    "m5_rehearsal.quarantine", "membership_grants", "node_events", "node_flat",
    "nodes", "routing_stamp", "workspaces",
)
assert len(IMPORT_DIGEST_TABLES) == 15
IMPORT_COUNTS = {
    "conversations": 5, "ingest_events": 34, "ingest_managed": 3,
    "ingest_nodes": 18, "legacy_order": 34, "node_events": 34,
    "node_flat": 18, "nodes": 18, "quarantine_rows": 1,
    "quarantined_in_flight": 1,
}
assert len(IMPORT_COUNTS) == 10

ANSI_RE = re.compile(r"\x1b\[[0-9;]*m")


class Problem(Exception):
    """A CLOSED problem id (pinned expectations only; never evidence values)."""

    def __init__(self, cid):
        super().__init__(cid)
        self.cid = cid


def require(cond, cid):
    if not cond:
        raise Problem(cid)


def strip_ansi(text):
    return ANSI_RE.sub("", text)


def read_text(path):
    with open(path, "r", encoding="utf-8", errors="replace") as fh:
        return fh.read()


def read_json(path):
    try:
        with open(path, "r", encoding="utf-8") as fh:
            return json.load(fh)
    except (OSError, ValueError):
        raise Problem("malformed-json")


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def require_fresh(path, marker_mtime, what):
    require(os.path.isfile(path) and not os.path.islink(path),
            "missing-or-symlink:%s" % what)
    require(os.stat(path).st_mtime > marker_mtime, "stale:%s" % what)


def parse_testsuite_xml(path):
    """<testsuite> root with all four attributes; returns (tests,e,f,s,root_el)."""
    try:
        root = ET.parse(path).getroot()
    except ET.ParseError:
        raise Problem("malformed-xml")
    require(root.tag == "testsuite", "bad-xml-root")
    vals = [root.get(k) for k in ("tests", "errors", "failures", "skipped")]
    require(all(v is not None for v in vals), "missing-xml-attrs")
    for v in vals:
        require(re.fullmatch(r"[0-9]+", v or ""), "nonnumeric-xml-attrs")
    t, e, f, s = (int(v) for v in vals)
    require(t >= 1, "zero-tests")
    require(e == 0 and f == 0 and s == 0, "dirty-xml-attrs")
    return t, root


def reject_nested_bad(root_el):
    """No <error>/<failure>/<skipped> element at ANY nesting level."""
    require(len(root_el.findall(".//error")) == 0, "embedded-error")
    require(len(root_el.findall(".//failure")) == 0, "embedded-failure")
    require(len(root_el.findall(".//skipped")) == 0, "embedded-skipped")


def fresh_run_dir(verif, rel_pattern, before_list):
    with open(before_list, "r", encoding="utf-8") as fh:
        before = {line.strip() for line in fh if line.strip()}
    base = os.path.dirname(os.path.join(verif, rel_pattern))
    pat = re.compile(os.path.basename(rel_pattern).replace("*", ".*"))
    found = []
    if os.path.isdir(base):
        for name in sorted(os.listdir(base)):
            if pat.fullmatch(name) and name not in before:
                p = os.path.join(base, name)
                require(os.path.isdir(p) and not os.path.islink(p), "run-dir-not-plain")
                found.append(p)
    require(len(found) == 1, "run-dir-count-not-exactly-one")
    return found[0]


# --------------------------------------------------------------------------------
# laws
# --------------------------------------------------------------------------------

def validate_laws(root, verif, evid, marker):
    mt = os.stat(marker).st_mtime
    checks = []

    # (1) EXACT fresh suite inventory per tree: every named suite present,
    #     NO extra fresh suites (additions require inventory review), per-suite
    #     minimum counts, no embedded error/failure/skipped, testcase count ==
    #     the tests attribute, no duplicate testcase names.
    total = 0
    for tree, suites in LAWS_SUITES.items():
        tdir = os.path.join(root, tree, "target", "test-reports")
        require(os.path.isdir(tdir) and not os.path.islink(tdir),
                "laws-tree-missing:%s" % tree)
        actual = set()
        for name in os.listdir(tdir):
            if name.startswith("TEST-") and name.endswith(".xml"):
                actual.add(name[len("TEST-"):-len(".xml")])
        require(actual == set(suites), "laws-suite-set-mismatch:%s" % tree)
        tree_total = 0
        for suite in suites:
            x = os.path.join(tdir, "TEST-%s.xml" % suite)
            require_fresh(x, mt, suite)
            t, root_el = parse_testsuite_xml(x)
            reject_nested_bad(root_el)
            require(t >= LAWS_SUITE_MIN[tree][suite], "suite-min:%s" % suite)
            tcs = root_el.findall("testcase")
            require(len(tcs) == t, "testcase-count-mismatch:%s" % suite)
            names = [tc.get("name") for tc in tcs]
            require(len(set(names)) == len(names), "duplicate-testcase:%s" % suite)
            tree_total += t
        total += tree_total
        checks.append("xml:%s" % tree)
    require(total >= LAWS_TOTAL_MIN, "laws-total-min")
    require(LAWS_SUITE_TOTAL == 115 and LAWS_TOTAL_MIN == 1928, "laws-inventory-pin")

    # (2) Stainless: fresh, uncached, >= 48/48, six named proofs, 0/0.
    report = os.path.join(verif, "stainless-report.txt")
    require_fresh(report, mt, "stainless-report")
    clean = strip_ansi(read_text(report))
    m = STAINLESS_RE.search(clean)
    require(m is not None, "stainless-summary-unparseable")
    total_v, valid, cached, _trivial, invalid, unknown = (int(g) for g in m.groups())
    require(total_v >= STAINLESS_TOTAL_FLOOR, "stainless-total-floor")
    require(valid == total_v, "stainless-valid-not-total")
    require(cached == 0, "stainless-cached")
    require(invalid == 0, "stainless-invalid")
    require(unknown == 0, "stainless-unknown")
    for p in STAINLESS_PROOFS:
        require(p in clean, "stainless-proof-missing")
    checks.append("stainless")

    # (3) M1–M4 named laws, BOTH stores, EXACT producer format, fixed seeds.
    log = os.path.join(verif, "root-test.log")
    require_fresh(log, mt, "root-test.log")
    lines = strip_ansi(read_text(log)).splitlines()
    for milestone in ("M1", "M2", "M3", "M4"):
        seed = LAW_SEEDS[milestone]
        prefix = LAW_PREFIX[milestone]
        ruleset = LAW_RULESETS[milestone]
        count = LAW_COUNTS[milestone]
        for store in STORES:
            agg = "%s[%s]: seed=%s properties=%d succeeded=%d discarded=0" % (
                prefix, store, seed, count, count)
            require(any(agg in ln for ln in lines),
                    "law-agg-missing:%s/%s" % (milestone, store))
            for name in LAW_NAMES[milestone]:
                exact = "%s[%s]: seed=%s property='%s.%s'" % (
                    prefix, store, seed, ruleset, name)
                hits = [ln for ln in lines if exact in ln]
                require(len(hits) == 1,
                        "law-name-count:%s/%s/%s" % (milestone, store, name))
                ln = hits[0]
                require("passed=true" in ln, "law-failed:%s/%s/%s" % (milestone, store, name))
                mm = re.search(r"succeeded=([0-9]+)", ln)
                require(mm is not None and int(mm.group(1)) >= LAW_MIN_SUCCEEDED,
                        "law-min:%s/%s/%s" % (milestone, store, name))
                require(re.search(r"discarded=0\s*$", ln) is not None,
                        "law-discard:%s/%s/%s" % (milestone, store, name))
    require(not any("passed=false" in ln for ln in lines), "law-passed-false")
    require(not any(re.search(r"discarded=[1-9]", ln) for ln in lines),
            "law-discarded-nonzero")
    checks.append("laws:M1-M4 both stores")

    # (4) mutation: baseline + 3 intended mutants caught, by name; fresh scratch.
    vlog = os.path.join(evid, "log", "laws.log")
    require_fresh(vlog, mt, "laws-child-log")
    vtext = strip_ansi(read_text(vlog))
    require(MUTATION_BASELINE_LINE in vtext, "mutation-baseline-line")
    for name in MUTATION_NAMES:
        require(("mutation-controls: caught '%s'" % name) in vtext,
                "mutation-not-caught:%s" % name)
    mut_dir = os.path.join(verif, "mutation")
    require(os.path.isdir(mut_dir) and not os.path.islink(mut_dir), "mutation-dir-missing")
    require(os.stat(mut_dir).st_mtime > mt, "stale:mutation-dir")
    for sub in MUTATION_SUBDIRS:
        d = os.path.join(mut_dir, sub)
        require(os.path.isdir(d) and not os.path.islink(d), "mutation-subdir-missing")
        require(os.stat(d).st_mtime > mt, "stale:mutation-subdir")
    checks.append("mutation:3/3")
    return checks


# --------------------------------------------------------------------------------
# e2e
# --------------------------------------------------------------------------------

def validate_e2e(root, verif, evid, marker, before, coverage_sha=E2E_COVERAGE_SHA):
    mt = os.stat(marker).st_mtime
    checks = []
    run = fresh_run_dir(verif, "e2e-*", before)

    # Literal SHA-256 pin of the tracked coverage inventory (source-pinned).
    src_path = os.path.join(root, "e2e", "coverage.json")
    require(os.path.isfile(src_path) and not os.path.islink(src_path),
            "coverage-source-missing")
    if coverage_sha is not None:
        require(sha256_file(src_path) == coverage_sha, "coverage-sha-pin-mismatch")
    src = read_json(src_path)
    require(src.get("version") == 6, "coverage-version")
    cases_src = src.get("cases")
    require(isinstance(cases_src, dict), "coverage-cases-shape")
    require(set(cases_src) == set(E2E_CASE_IDS), "coverage-case-set")
    # NAMED required-id pin: per case the source inventory must equal the
    # frozen id set EXACTLY (no obsolete ids — e.g. the superseded v4
    # plant-claim-confirmed-rev0 — no substitutions, no duplicates).
    for case, frozen_ids in E2E_CASE_IDS.items():
        ids = cases_src.get(case)
        require(isinstance(ids, list) and len(ids) == len(frozen_ids),
                "coverage-count:%s" % case)
        require(len(set(ids)) == len(ids), "coverage-dup:%s" % case)
        require(sorted(ids) == sorted(frozen_ids), "coverage-ids:%s" % case)
    require(E2E_TOTAL_IDS == 231
            and sum(len(v) for v in E2E_CASE_IDS.values()) == E2E_TOTAL_IDS,
            "e2e-total-pin")

    # Fresh metadata + run-level coverage verdict.
    meta_path = os.path.join(run, "meta.json")
    require_fresh(meta_path, mt, "e2e-meta")
    meta = read_json(meta_path)
    require(isinstance(meta.get("seed"), int) and meta["seed"] == E2E_SEED,
            "e2e-seed")
    run_cov = read_json(os.path.join(run, "coverage.json"))
    require(run_cov.get("coverageVersion") == 6, "run-coverage-version")
    require(run_cov.get("ok") is True, "run-coverage-not-ok")
    require(run_cov.get("problems") == [], "run-coverage-problems")

    cases_dir = os.path.join(run, "cases")
    require(os.path.isdir(cases_dir) and not os.path.islink(cases_dir),
            "e2e-cases-dir")
    present = sorted(n for n in os.listdir(cases_dir)
                     if os.path.isdir(os.path.join(cases_dir, n)))
    require(present == sorted(E2E_CASE_IDS), "e2e-case-dirs")

    total = 0
    for case in sorted(E2E_CASE_IDS):
        n = len(E2E_CASE_IDS[case])
        ids_expected = cases_src[case]
        ju = os.path.join(cases_dir, case, "junit.xml")
        ob = os.path.join(cases_dir, case, "observations.json")
        require_fresh(ju, mt, "junit:%s" % case)
        require_fresh(ob, mt, "observations:%s" % case)
        try:
            root_el = ET.parse(ju).getroot()
        except ET.ParseError:
            raise Problem("malformed-xml:junit:%s" % case)
        require(root_el.tag == "testsuites", "junit-root:%s" % case)
        # Root <testsuites> attributes pinned too (a fake aggregate at the ROOT
        # level is a fake total — F3 self-test caught this hole).
        require(root_el.get("tests") == str(n), "junit-root-tests:%s" % case)
        require(root_el.get("failures") == "0", "junit-root-failures:%s" % case)
        require(root_el.get("skipped") == "0", "junit-root-skipped:%s" % case)
        reject_nested_bad(root_el)   # nested errors/failures/skipped at ANY level
        suites = root_el.findall("testsuite")
        require(len(suites) == 1, "junit-suite-count:%s" % case)
        su = suites[0]
        require(su.get("name") == "e2e.%s" % case, "junit-suite-name:%s" % case)
        require(su.get("tests") == str(n), "junit-tests:%s" % case)
        require(su.get("failures") == "0", "junit-failures:%s" % case)
        require(su.get("skipped") == "0", "junit-skipped:%s" % case)
        names = [tc.get("name") for tc in su.findall("testcase")]
        require(len(names) == n, "junit-name-count:%s" % case)
        require(sorted(names) == sorted(ids_expected), "junit-ids:%s" % case)
        require(len(set(names)) == len(names), "junit-dup-ids:%s" % case)
        obs = read_json(ob)
        require(isinstance(obs, dict) and set(obs) == set(ids_expected),
                "observations-ids:%s" % case)
        for rec in obs.values():
            require(isinstance(rec, dict) and rec.get("status") == "pass",
                    "observation-status:%s" % case)
        total += len(names)
        checks.append("e2e:%s" % case)
    require(total == E2E_TOTAL_IDS, "e2e-total")
    checks.append("e2e:total-231")
    return checks


# --------------------------------------------------------------------------------
# reload (c1..c10 all-true)
# --------------------------------------------------------------------------------

def validate_reload(root, verif, evid, marker, before):
    mt = os.stat(marker).st_mtime
    run = fresh_run_dir(verif, os.path.join("reload", "*"), before)
    summ = os.path.join(run, "summary.json")
    require_fresh(summ, mt, "reload-summary")
    doc = read_json(summ)
    inv = doc.get("inventory")
    require(isinstance(inv, dict), "reload-inventory-shape")
    require(inv.get("expected") == list(RELOAD_IDS), "reload-inventory-expected")
    require(inv.get("complete") is True, "reload-incomplete")
    require(inv.get("missing") == [], "reload-missing-nonempty")
    require(inv.get("duplicated") == [], "reload-duplicated-nonempty")
    require(inv.get("skipped") == [], "reload-skipped-nonempty")
    require(doc.get("passed") == 10, "reload-passed-not-10")
    require(doc.get("failed") == 0, "reload-failed-nonzero")
    require(doc.get("skipped") == 0, "reload-skipcount-nonzero")
    require(doc.get("teardownFailed") is False, "reload-teardown-failed")
    require(doc.get("evidenceWriteFailures") == 0, "reload-evidence-write-failures")
    require(doc.get("exitCode") == 0, "reload-exitcode-nonzero")
    chk = doc.get("checks")
    require(isinstance(chk, list) and len(chk) == 10, "reload-checks-count")
    seen = []
    for c in chk:
        require(isinstance(c, dict), "reload-check-shape")
        require(c.get("passed") is True, "reload-check-not-passed")
        seen.append(c.get("id"))
    require(sorted(seen) == sorted(RELOAD_IDS), "reload-check-ids")
    require(len(set(seen)) == 10, "reload-check-duplicates")
    return ["reload:c1-c10"]


# --------------------------------------------------------------------------------
# scale (exact 79 names/ids; closed statuses; full holds; 100k/1M; acceptance)
# --------------------------------------------------------------------------------

def validate_scale(root, verif, evid, marker, before):
    mt = os.stat(marker).st_mtime
    run = fresh_run_dir(verif, "scale-*", before)
    gates_path = os.path.join(run, "gates.json")
    meas_path = os.path.join(run, "measurements.json")
    junit_path = os.path.join(run, "junit.xml")
    require_fresh(gates_path, mt, "scale-gates")
    require_fresh(meas_path, mt, "scale-measurements")
    require_fresh(junit_path, mt, "scale-junit")

    g = read_json(gates_path)
    require(g.get("ok") is True, "scale-gates-not-ok")
    require(g.get("gatesOk") is True, "scale-gatesok-false")
    require(g.get("acceptance") is True, "scale-not-acceptance")
    note = str(g.get("acceptanceNote") or "")
    require("NON-ACCEPTANCE" not in note, "scale-quick-profile")
    phases = g.get("phases")
    require(isinstance(phases, list) and len(phases) == 2, "scale-phases-count")
    require([p.get("phase") for p in phases] == ["base", "10x"], "scale-phase-names")
    expected_ids = {"base": SCALE_BASE_IDS, "10x": SCALE_10X_IDS}
    for p in phases:
        pname = p.get("phase")
        require(p.get("ok") is True, "scale-phase-not-ok")
        gates = p.get("gates")
        require(isinstance(gates, list), "scale-gates-shape")
        ids = [x.get("id") for x in gates if isinstance(x, dict)]
        require(len(ids) == len(expected_ids[pname]), "scale-gate-count")
        require(sorted(ids) == sorted(expected_ids[pname]), "scale-gate-ids")
        require(len(set(ids)) == len(ids), "scale-gate-duplicates")
        for x in gates:
            require(isinstance(x, dict) and x.get("ok") is True,
                    "scale-gate-not-ok")
        extras = p.get("extraGates") or []
        if pname == "10x":
            eids = [x.get("id") for x in extras]
            require(sorted(eids) == sorted(SCALE_EXTRA_IDS), "scale-extra-ids")
            require(all(x.get("ok") is True for x in extras), "scale-extra-not-ok")
        else:
            require(extras == [], "scale-extra-unexpected-base")
    rep = g.get("repeat")
    require(isinstance(rep, dict), "scale-repeat-shape")
    rids = [x.get("id") for x in rep.get("gates", [])]
    require(sorted(rids) == sorted(SCALE_REPEAT_IDS), "scale-repeat-ids")
    require(all(x.get("ok") is True for x in rep.get("gates", [])),
            "scale-repeat-not-ok")

    m = read_json(meas_path)
    require(m.get("seed") == SCALE_SEED, "scale-seed")
    mph = m.get("phases")
    require(isinstance(mph, list) and len(mph) == 2, "scale-meas-phases-count")
    require([p.get("name") for p in mph] == ["base", "10x"], "scale-meas-names")
    for p in mph:
        pname = p.get("name")
        require(p.get("holdSeconds") == SCALE_HOLD_SECONDS, "scale-hold-seconds")
        mm = p.get("measurements") or {}
        seed = mm.get("seed") or {}
        require(seed.get("nodesActual") == SCALE_SEED_NODES[pname],
                "scale-seed-nodes")
        require(seed.get("eventsActual") == SCALE_SEED_EVENTS[pname],
                "scale-seed-events")
        att = mm.get("attribution") or {}
        hw = att.get("holdWindow") or {}
        require(hw.get("holdMs") == SCALE_HOLD_MS, "scale-hold-ms")

    try:
        root_el = ET.parse(junit_path).getroot()
    except ET.ParseError:
        raise Problem("malformed-xml:scale-junit")
    require(root_el.tag == "testsuites", "scale-junit-root")
    require(root_el.get("tests") == str(SCALE_JUNIT_TESTS), "scale-junit-tests")
    require(root_el.get("failures") == "0", "scale-junit-failures")
    require(root_el.get("skipped") == "0", "scale-junit-skipped")
    reject_nested_bad(root_el)
    names = [tc.get("name") for tc in root_el.iter("testcase")]
    require(len(names) == SCALE_JUNIT_TESTS, "scale-junit-count")
    require(sorted(names) == sorted(SCALE_NAMES), "scale-junit-names")
    require(len(set(names)) == len(names), "scale-junit-duplicates")
    return ["scale:79/79 2x600s acceptance"]


# --------------------------------------------------------------------------------
# migration (32 phases EXACT; stable manifests; runtime inventories; measurements)
# --------------------------------------------------------------------------------

def validate_migration(root, verif, evid, marker, before):
    mt = os.stat(marker).st_mtime
    run = fresh_run_dir(verif, "m5-migration-*", before)

    # summary.json (worker H's frozen surface; closed diagnostics only).
    summ_path = os.path.join(run, "summary.json")
    require_fresh(summ_path, mt, "migration-summary")
    doc = read_json(summ_path)
    require(doc.get("ok") is True, "migration-summary-not-ok")
    require(doc.get("inventory_ok") is True, "migration-inventory-not-ok")
    require(doc.get("gate_rc") == 0, "migration-gate-rc")
    require(doc.get("missing_phases") == [], "migration-missing-phases")
    require(doc.get("duplicate_phases") == [], "migration-duplicate-phases")
    require(doc.get("unknown_phases") == [], "migration-unknown-phases")
    require(doc.get("failed_phases") == [], "migration-failed-phases")
    require(doc.get("artifacts_missing") == [], "migration-artifacts-missing")
    notes = doc.get("validation_notes")
    require(isinstance(notes, dict) and len(notes) >= 1,
            "migration-validation-notes-shape")
    # Frozen per-artifact validation-note inventory (measured: a dict keyed by
    # artifact name, 25 entries on a full run). Additions require review.
    require(set(notes) == set(MIGRATION_VALIDATION_NOTE_KEYS),
            "migration-validation-note-set")
    inv = doc.get("inventory")
    require(isinstance(inv, list) and len(inv) == len(MIGRATION_PHASES),
            "migration-inventory-length")
    require([e.get("id") for e in inv] == list(MIGRATION_PHASES),
            "migration-inventory-order")
    for e in inv:
        require(e.get("ran") is True and e.get("rc") == 0,
                "migration-phase-not-clean")

    # phases.rc: EXACT 32 lines, pinned order, EVERY rc == 0 — a skip token,
    # a duplicate, an unknown phase or any nonzero rc fails closed.
    prc = os.path.join(run, "phases.rc")
    require_fresh(prc, mt, "migration-phases-rc")
    entries = []
    for line in read_text(prc).splitlines():
        line = line.strip()
        if not line:
            continue
        parts = line.split()
        require(len(parts) == 2, "phases-rc-shape")
        entries.append((parts[0], parts[1]))
    require([p for p, _ in entries] == list(MIGRATION_PHASES),
            "phases-rc-order-or-completeness")
    require(len(set(p for p, _ in entries)) == len(MIGRATION_PHASES),
            "phases-rc-duplicates")
    for _pid, rc in entries:
        require(rc == "0", "phases-rc-nonzero-or-skip")

    # Stable manifests (pre == post; the gate's own drift check).
    pre = os.path.join(run, "manifest-pre.sha256")
    post = os.path.join(run, "manifest-post.sha256")
    require_fresh(pre, mt, "migration-manifest-pre")
    require_fresh(post, mt, "migration-manifest-post")
    require(sha256_file(pre) == sha256_file(post), "migration-manifest-drift")

    # Fresh runtime check inventories (EXACT counts; closed cleanliness).
    for phase, total in MIGRATION_CHECK_TOTALS.items():
        p = os.path.join(run, "check-%s.json" % phase)
        require_fresh(p, mt, "migration-check:%s" % phase)
        ch = read_json(p)
        require(ch.get("ok") is True, "migration-check-not-ok")
        require(ch.get("checks_total") == total, "migration-checks-total")
        require(ch.get("failures") == 0, "migration-check-failures")
        require(ch.get("bad_checks") == 0, "migration-bad-checks")
        require(ch.get("missing_required") == [], "migration-check-missing")
        require(ch.get("duplicate_required") == [], "migration-check-duplicates")
        require(ch.get("counts_ok") is True, "migration-check-counts")
        require(ch.get("error_present") is False, "migration-check-error")

    # RAW per-phase reports (<phase>.json): the EXACT frozen named-id inventory
    # (143 total), validated INDEPENDENTLY of summary.json / check-*.json:
    # no duplicate / missing / extra id, no skipped or failed check, no error,
    # no unexplained differences; the shadow CLOSED diff registry pinned by
    # exact reason counts with closed entry keys (C4).
    for phase, ids in MIGRATION_RAW_IDS.items():
        rp = os.path.join(run, "%s.json" % phase)
        require_fresh(rp, mt, "migration-raw:%s" % phase)
        raw = read_json(rp)
        require(raw.get("ok") is True, "migration-raw-not-ok")
        require(raw.get("error") is None, "migration-raw-error")
        require(raw.get("failures") == [], "migration-raw-failures")
        checks = raw.get("checks")
        require(isinstance(checks, list) and len(checks) == len(ids),
                "migration-raw-checks-shape")
        rids = [c.get("id") for c in checks]
        require(len(rids) == len(set(rids)), "migration-raw-duplicate-id")
        require(sorted(rids) == sorted(ids), "migration-raw-id-set")
        require(all(c.get("ok") is True for c in checks),
                "migration-raw-check-not-ok")
        diffs = raw.get("differences")
        require(isinstance(diffs, list), "migration-raw-diffs-shape")
        if phase == "shadow":
            require(len(diffs) == SHADOW_DIFF_TOTAL, "migration-shadow-diff-total")
            reg = {}
            for de in diffs:
                require(isinstance(de, dict)
                        and sorted(de.keys()) == ["detail", "reason", "scope"],
                        "migration-shadow-diff-keys")
                r = de.get("reason")
                reg[r] = reg.get(r, 0) + 1
            require(reg == SHADOW_DIFF_REASONS, "migration-shadow-diff-registry")
        else:
            require(diffs == [], "migration-raw-differences-nonempty")
        if phase == "recover":
            # CLOSED numeric notes: pre-creator green evidence is REFUSED.
            by_id = {c.get("id"): c for c in checks}
            for rid, note in RECOVER_NOTE_PINS.items():
                require(by_id.get(rid, {}).get("note") == note,
                        "migration-recover-note:%s" % rid)

    # Independent SQL comparison: c01–c10 EXACT + 34/18/3 (+ provenance counts).
    cmp_path = os.path.join(run, "compare-sqlite-pg.json")
    require_fresh(cmp_path, mt, "migration-compare")
    cmp_doc = read_json(cmp_path)
    require(cmp_doc.get("ok") is True, "migration-compare-not-ok")
    cids = [c.get("id") for c in cmp_doc.get("checks", [])]
    require(sorted(cids) == sorted(COMPARE_IDS) and len(cids) == len(COMPARE_IDS),
            "migration-compare-ids")
    require(all(c.get("ok") is True for c in cmp_doc.get("checks", [])),
            "migration-compare-check-failed")
    cm = cmp_doc.get("measurements") or {}
    require(cm.get("events_compared") == MIGRATION_COUNTS["events"], "migration-compare-events")
    require(cm.get("nodes_compared") == MIGRATION_COUNTS["nodes"], "migration-compare-nodes")
    require(cm.get("managed_compared") == MIGRATION_COUNTS["managed"], "migration-compare-managed")
    require(cm.get("quarantine_rows") == 1, "migration-compare-quarantine")
    require(cm.get("source_refs") == MIGRATION_COUNTS["event_sources"], "migration-compare-srcrefs")
    require(cm.get("transcripts") == MIGRATION_COUNTS["transcript_failures"], "migration-compare-transcripts")

    # Drain: the 9 named checks + one-fresh/35-after-each-drain.
    dr_path = os.path.join(run, "drain-summary.json")
    require_fresh(dr_path, mt, "migration-drain")
    dr = read_json(dr_path)
    require(dr.get("ok") is True, "migration-drain-not-ok")
    dids = [c.get("id") for c in dr.get("checks", [])]
    require(sorted(dids) == sorted(DRAIN_IDS) and len(dids) == len(DRAIN_IDS),
            "migration-drain-ids")
    require(all(c.get("ok") is True for c in dr.get("checks", [])),
            "migration-drain-check-failed")
    dm = dr.get("measurements") or {}
    require(dm.get("events_before") == 34, "migration-drain-before")
    require(dm.get("events_after_drain1") == 35, "migration-drain-after1")
    require(dm.get("events_after_drain2") == 35, "migration-drain-after2")
    require(dm.get("fresh_committed") == 1, "migration-drain-fresh")
    require(dm.get("max_rowid_after") == 35, "migration-drain-maxrowid")

    # Digest equality around the read-only shadow phase.
    dg_path = os.path.join(run, "digest-compare.json")
    require_fresh(dg_path, mt, "migration-digest-compare")
    dg = read_json(dg_path)
    require(dg.get("ok") is True, "migration-digest-not-ok")
    require(dg.get("tables_compared") == len(IMPORT_DIGEST_TABLES),
            "migration-digest-tables")
    require(dg.get("tables_missing") == [], "migration-digest-tables-missing")
    require(dg.get("counts_ok") is True and dg.get("identity_ok") is True,
            "migration-digest-flags")
    require(dg.get("digest_mismatches") == [], "migration-digest-mismatches")

    # Fixture: TWO real runs (r1+r2 rc=0 above) + 51/51 + WAL proof + byte identity.
    fv_path = os.path.join(run, "fixture-validate.json")
    require_fresh(fv_path, mt, "migration-fixture-validate")
    fv = read_json(fv_path)
    require(fv.get("ok") is True, "migration-fixture-not-ok")
    require(fv.get("byte_identical") is True, "migration-fixture-byte-identity")
    fvm = fv.get("measurements") or {}
    require(fvm.get("selfcheck_total") == MIGRATION_SELFCHECKS, "migration-selfchecks")
    require(fvm.get("version_recompute") == MIGRATION_VERSION, "migration-version")
    require(fvm.get("wal_main_only_events") == 0, "migration-wal-main")
    require(fvm.get("wal_backup_events") == 34, "migration-wal-backup")
    require(fvm.get("wal_committed_events") == 34, "migration-wal-committed")
    fvc = fvm.get("counts") or {}
    for k, v in MIGRATION_COUNTS.items():
        require(fvc.get(k) == v, "migration-fixture-counts")

    # Cross-artifact: both imports carry the SAME backup sha + 34/18/3 counts.
    meas = doc.get("measurements") or {}
    fx = meas.get("fixture") or {}
    sha = fx.get("backup_sha256")
    require(isinstance(sha, str) and len(sha) == 64, "migration-backup-sha-shape")
    imports = meas.get("imports") or {}
    require(set(imports) == {"darkforest", "m5_shadow"}, "migration-imports-set")
    for db, imp in imports.items():
        require(imp.get("source_sha256") == sha, "migration-import-sha-mismatch")
        c = imp.get("counts") or {}
        require(c.get("ingest_events") == 34 and c.get("ingest_nodes") == 18
                and c.get("ingest_managed") == 3 and c.get("legacy_order") == 34,
                "migration-import-counts")
    # Raw import reports: EXACT 15 digest tables per DB (same table set,
    # matching digest-compare), digest value shape, EXACT counts (identical in
    # both DBs), and the SAME WAL-backed backup sha as the source.
    for db in ("darkforest", "m5_shadow"):
        ip = os.path.join(run, "import-report-%s.json" % db)
        require_fresh(ip, mt, "migration-import-report:%s" % db)
        rep = read_json(ip)
        rdg = rep.get("digests")
        require(isinstance(rdg, dict) and sorted(rdg) == list(IMPORT_DIGEST_TABLES),
                "migration-import-digest-tables")
        for _t, dv in rdg.items():
            require(isinstance(dv, dict)
                    and isinstance(dv.get("sha256"), str)
                    and re.fullmatch(r"[0-9a-f]{64}", dv.get("sha256") or "")
                    and isinstance(dv.get("count"), int) and dv.get("count") >= 0,
                    "migration-import-digest-shape")
        require((rep.get("counts") or {}) == IMPORT_COUNTS,
                "migration-import-counts-exact")
        require(rep.get("source_sha256") == sha,
                "migration-import-source-sha")
    ot = meas.get("offline_transform") or {}
    require(ot.get("pass") == 10 and ot.get("fail") == 0, "migration-b3")
    controls = meas.get("controls") or {}
    require(set(controls) == set(CONTROL_NAMES), "migration-controls-set")
    for cname, cdoc in controls.items():
        require(cdoc.get("ok") is True, "migration-control-not-ok")

    # meta.txt (sanitized): rc / aux / postlude / phase count.
    meta_path = os.path.join(run, "meta.txt")
    require_fresh(meta_path, mt, "migration-meta")
    kv = {}
    # meta.txt may pack SEVERAL k=v pairs per line (space-separated) — F3 fix.
    for line in read_text(meta_path).splitlines():
        for tok in line.split():
            if "=" in tok:
                k, _, v = tok.partition("=")
                kv.setdefault(k.strip(), v.strip())
    require(kv.get("gate_phase_rc") == "0", "migration-meta-rc")
    require(kv.get("aux_failed") == "0", "migration-meta-aux")
    require(kv.get("postlude_ok") == "1", "migration-meta-postlude")
    require(kv.get("phases") == "32", "migration-meta-phases")
    return ["migration:32/32 + inventories + measurements"]


# --------------------------------------------------------------------------------
# offline negative self-test (SYNTHETIC evidence only; no build/docker/network)
# --------------------------------------------------------------------------------

def _w(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as fh:
        fh.write(text)
    return path


def _age_marker(base):
    marker = _w(os.path.join(base, "marker"), "")
    _w(os.path.join(base, "before"), "")
    mt = time.time()
    os.utime(marker, (mt - 10, mt - 10))
    return marker


def _xml_testsuite(suite, tests, extra_body=""):
    tcs = "".join('  <testcase name="t%d" classname="%s" time="0"/>\n' % (i, suite)
                  for i in range(tests))
    return ('<?xml version="1.0" encoding="UTF-8"?>\n<testsuite name="%s" '
            'tests="%d" errors="0" failures="0" skipped="0">\n%s%s</testsuite>\n'
            % (suite, tests, tcs, extra_body))


def build_laws(base):
    root = os.path.join(base, "root")
    verif = os.path.join(base, "verif")
    evid = os.path.join(base, "evid")
    os.makedirs(os.path.join(evid, "log"), exist_ok=True)
    key_xml = None
    for tree, suites in LAWS_SUITES.items():
        tdir = os.path.join(root, tree, "target", "test-reports")
        for suite in suites:
            p = _w(os.path.join(tdir, "TEST-%s.xml" % suite),
                   _xml_testsuite(suite, LAWS_SUITE_MIN[tree][suite]))
            if key_xml is None:
                key_xml = p
    _w(os.path.join(verif, "stainless-report.txt"),
       "\n".join(STAINLESS_PROOFS) + "\n  total: 48   valid: 48   "
       "(0 from cache, 18 trivial) invalid: 0    unknown: 0    time:   10.39\n")
    lines = []
    for milestone in ("M1", "M2", "M3", "M4"):
        for store in STORES:
            lines.append("%s[%s]: seed=%s properties=%d succeeded=%d discarded=0" % (
                LAW_PREFIX[milestone], store, LAW_SEEDS[milestone],
                LAW_COUNTS[milestone], LAW_COUNTS[milestone]))
            for name in LAW_NAMES[milestone]:
                lines.append("%s[%s]: seed=%s property='%s.%s' passed=true "
                             "succeeded=30 discarded=0" % (
                                 LAW_PREFIX[milestone], store, LAW_SEEDS[milestone],
                                 LAW_RULESETS[milestone], name))
    _w(os.path.join(verif, "root-test.log"), "\n".join(lines) + "\n")
    _w(os.path.join(evid, "log", "laws.log"),
       MUTATION_BASELINE_LINE + "\n" + "\n".join(
           "mutation-controls: caught '%s' — intended assertion failed" % n
           for n in MUTATION_NAMES) + "\n")
    for sub in MUTATION_SUBDIRS:
        os.makedirs(os.path.join(verif, "mutation", sub), exist_ok=True)
    marker = _age_marker(base)
    return dict(root=root, verif=verif, evid=evid, marker=marker,
                before=os.path.join(base, "before"),
                key=key_xml,
                log=os.path.join(verif, "root-test.log"))


def build_e2e(base):
    root = os.path.join(base, "root")
    verif = os.path.join(base, "verif")
    evid = os.path.join(base, "evid")
    os.makedirs(evid, exist_ok=True)
    src_cases = {c: list(ids) for c, ids in E2E_CASE_IDS.items()}
    _w(os.path.join(root, "e2e", "coverage.json"),
       json.dumps({"version": 6, "cases": src_cases}))
    run = os.path.join(verif, "e2e-SYNTHETIC")
    _w(os.path.join(run, "meta.json"), json.dumps({"seed": E2E_SEED}))
    _w(os.path.join(run, "coverage.json"),
       json.dumps({"coverageVersion": 6, "cases": src_cases, "ok": True,
                   "problems": []}))
    key_junit = None
    for case, ids in src_cases.items():
        d = os.path.join(run, "cases", case)
        tc = "".join('  <testcase name="%s" classname="e2e.%s" time="0"/>\n' % (i, case)
                     for i in ids)
        ju = _w(os.path.join(d, "junit.xml"),
                '<?xml version="1.0" encoding="UTF-8"?>\n<testsuites tests="%d" '
                'failures="0" skipped="0">\n  <testsuite name="e2e.%s" tests="%d" '
                'failures="0" skipped="0">\n%s  </testsuite>\n</testsuites>\n'
                % (len(ids), case, len(ids), tc))
        _w(os.path.join(d, "observations.json"),
           json.dumps({i: {"status": "pass", "detail": "synthetic"} for i in ids}))
        if key_junit is None:
            key_junit = ju
    marker = _age_marker(base)
    return dict(root=root, verif=verif, evid=evid, marker=marker,
                before=os.path.join(base, "before"), key=key_junit)


def build_reload(base):
    verif = os.path.join(base, "verif")
    evid = os.path.join(base, "evid")
    os.makedirs(evid, exist_ok=True)
    run = os.path.join(verif, "reload", "synthetic-run")
    summ = {
        "runId": "synthetic-run", "generatedAt": "2026-01-01T00:00:00Z",
        "checks": [{"id": c, "name": c, "passed": True, "evidence": {},
                    "error": None} for c in RELOAD_IDS],
        "inventory": {"expected": list(RELOAD_IDS), "missing": [],
                      "duplicated": [], "skipped": [], "complete": True},
        "passed": 10, "failed": 0, "skipped": 0,
        "teardown": {"stopState": "done", "guardTeardownFailed": False,
                     "stickyFailures": 0, "copyPreserved": True, "copyDir": None},
        "teardownFailed": False, "evidenceWriteFailures": 0, "exitCode": 0,
    }
    p = _w(os.path.join(run, "summary.json"), json.dumps(summ, indent=2))
    marker = _age_marker(base)
    return dict(root=os.path.join(base, "root"), verif=verif, evid=evid,
                marker=marker, before=os.path.join(base, "before"),
                key=p, summ=summ, run=run)


def build_scale(base):
    verif = os.path.join(base, "verif")
    evid = os.path.join(base, "evid")
    os.makedirs(evid, exist_ok=True)
    run = os.path.join(verif, "scale-SYNTHETIC")
    gates = {
        "acceptance": True, "gatesOk": True, "acceptanceNote": "synthetic full",
        "phases": [
            {"phase": "base", "ok": True, "extraGates": [],
             "gates": [{"id": g, "ok": True, "detail": ""} for g in SCALE_BASE_IDS]},
            {"phase": "10x", "ok": True,
             "extraGates": [{"id": g, "ok": True, "detail": ""} for g in SCALE_EXTRA_IDS],
             "gates": [{"id": g, "ok": True, "detail": ""} for g in SCALE_10X_IDS]},
        ],
        "repeat": {"gates": [{"id": g, "ok": True, "detail": ""}
                             for g in SCALE_REPEAT_IDS]},
        "ok": True,
    }
    meas = {"seed": SCALE_SEED, "phases": [
        {"name": "base", "holdSeconds": SCALE_HOLD_SECONDS,
         "measurements": {"seed": {"nodesActual": SCALE_SEED_NODES["base"],
                                   "eventsActual": SCALE_SEED_EVENTS["base"]},
                          "attribution": {"holdWindow": {"holdMs": SCALE_HOLD_MS}}}},
        {"name": "10x", "holdSeconds": SCALE_HOLD_SECONDS,
         "measurements": {"seed": {"nodesActual": SCALE_SEED_NODES["10x"],
                                   "eventsActual": SCALE_SEED_EVENTS["10x"]},
                          "attribution": {"holdWindow": {"holdMs": SCALE_HOLD_MS}}}},
    ]}
    tc = "".join('  <testcase name="%s" classname="synthetic" time="0"/>\n' % n
                 for n in SCALE_NAMES)
    junit = ('<?xml version="1.0" encoding="UTF-8"?>\n<testsuites tests="%d" '
             'failures="0" skipped="0">\n%s</testsuites>\n' % (len(SCALE_NAMES), tc))
    _w(os.path.join(run, "gates.json"), json.dumps(gates, indent=2))
    _w(os.path.join(run, "measurements.json"), json.dumps(meas, indent=2))
    ju = _w(os.path.join(run, "junit.xml"), junit)
    marker = _age_marker(base)
    return dict(root=os.path.join(base, "root"), verif=verif, evid=evid,
                marker=marker, before=os.path.join(base, "before"),
                key=ju, gates_path=os.path.join(run, "gates.json"),
                meas_path=os.path.join(run, "measurements.json"), run=run)


def build_migration(base):
    verif = os.path.join(base, "verif")
    evid = os.path.join(base, "evid")
    os.makedirs(evid, exist_ok=True)
    run = os.path.join(verif, "m5-migration-SYNTHETIC")
    sha = "a" * 64
    counts = {"ingest_events": 34, "ingest_nodes": 18, "ingest_managed": 3,
              "legacy_order": 34, "conversations": 5}
    summ = {
        "schema_version": 1, "run_id": "m5-migration-SYNTHETIC", "gate_rc": 0,
        "ok": True, "inventory_ok": True,
        "inventory": [{"id": p, "ran": True, "rc": 0} for p in MIGRATION_PHASES],
        "missing_phases": [], "duplicate_phases": [], "unknown_phases": [],
        "failed_phases": [], "artifacts_missing": [],
        "validation_notes": {k: {"note": "synthetic frozen inventory"}
                             for k in MIGRATION_VALIDATION_NOTE_KEYS},
        "measurements": {
            "fixture": {"backup_sha256": sha, "selfcheck_total": MIGRATION_SELFCHECKS,
                        "version_recompute": MIGRATION_VERSION,
                        "wal_main_only_events": 0, "wal_backup_events": 34,
                        "wal_committed_events": 34, "byte_identical": True,
                        "counts": dict(MIGRATION_COUNTS)},
            "imports": {"darkforest": {"source_sha256": sha, "counts": counts},
                        "m5_shadow": {"source_sha256": sha, "counts": counts}},
            "offline_transform": {"pass": 10, "fail": 0},
            "controls": {c: {"ok": True} for c in CONTROL_NAMES},
        },
    }
    _w(os.path.join(run, "summary.json"), json.dumps(summ, indent=2))
    _w(os.path.join(run, "phases.rc"),
       "\n".join("%s 0" % p for p in MIGRATION_PHASES) + "\n")
    _w(os.path.join(run, "meta.txt"),
       "run_id=m5-migration-SYNTHETIC start=X end=Y phases=32 "
       "gate_phase_rc=0 aux_failed=0 postlude_ok=1 evidence=Z\n")
    manifest = "line-a  hash\nline-b  hash\n"
    _w(os.path.join(run, "manifest-pre.sha256"), manifest)
    _w(os.path.join(run, "manifest-post.sha256"), manifest)
    for phase, total in MIGRATION_CHECK_TOTALS.items():
        _w(os.path.join(run, "check-%s.json" % phase), json.dumps({
            "ok": True, "checks_total": total, "failures": 0, "bad_checks": 0,
            "missing_required": [], "duplicate_required": [], "counts_ok": True,
            "error_present": False}))
    # RAW per-phase reports (F3): exact frozen id inventories; shadow carries
    # the closed diff registry (exact reason counts, closed entry keys).
    for phase, ids in MIGRATION_RAW_IDS.items():
        diffs = []
        if phase == "shadow":
            for reason, n in sorted(SHADOW_DIFF_REASONS.items()):
                for i in range(n):
                    diffs.append({"reason": reason, "scope": "synthetic-%d" % i,
                                  "detail": "synthetic"})
        _w(os.path.join(run, "%s.json" % phase), json.dumps({
            "ok": True, "phase": phase, "error": None, "failures": [],
            "differences": diffs,
            "checks": [{"id": c,
                        "note": (RECOVER_NOTE_PINS.get(c, "synthetic")
                                 if phase == "recover" else "synthetic"),
                        "ok": True} for c in ids]}))
    # Raw import reports (F3): 15 digest tables, exact counts, WAL-backed sha.
    for db in ("darkforest", "m5_shadow"):
        _w(os.path.join(run, "import-report-%s.json" % db), json.dumps({
            "database": db, "version": 2, "forest_id": "synthetic",
            "run_slug": "m5-migration-SYNTHETIC", "source_sha256": sha,
            "digests": {t: {"sha256": "b" * 64, "count": 1}
                        for t in IMPORT_DIGEST_TABLES},
            "counts": dict(IMPORT_COUNTS)}))
    _w(os.path.join(run, "compare-sqlite-pg.json"), json.dumps({
        "ok": True,
        "checks": [{"id": c, "ok": True} for c in COMPARE_IDS],
        "measurements": {"events_compared": 34, "nodes_compared": 18,
                         "managed_compared": 3, "quarantine_rows": 1,
                         "source_refs": 3, "transcripts": 1}}))
    _w(os.path.join(run, "drain-summary.json"), json.dumps({
        "ok": True,
        "checks": [{"id": c, "ok": True} for c in DRAIN_IDS],
        "measurements": {"events_before": 34, "events_after_drain1": 35,
                         "events_after_drain2": 35, "fresh_committed": 1,
                         "max_rowid_after": 35}}))
    _w(os.path.join(run, "digest-compare.json"), json.dumps(
        {"ok": True, "tables_compared": 15, "tables_missing": [],
         "counts_ok": True, "identity_ok": True, "digest_mismatches": []}))
    _w(os.path.join(run, "fixture-validate.json"), json.dumps({
        "ok": True, "byte_identical": True,
        "measurements": {"selfcheck_total": MIGRATION_SELFCHECKS,
                         "version_recompute": MIGRATION_VERSION,
                         "wal_main_only_events": 0, "wal_backup_events": 34,
                         "wal_committed_events": 34, "counts": dict(MIGRATION_COUNTS)}}))
    marker = _age_marker(base)
    return dict(root=os.path.join(base, "root"), verif=verif, evid=evid,
                marker=marker, before=os.path.join(base, "before"),
                key=os.path.join(run, "summary.json"), run=run)


BUILDERS = {"laws": build_laws, "e2e": build_e2e, "reload": build_reload,
            "scale": build_scale, "migration": build_migration}


def _call(verb, d):
    try:
        if verb == "laws":
            checks = validate_laws(d["root"], d["verif"], d["evid"], d["marker"])
        elif verb == "e2e":
            # Self-test uses a SYNTHETIC coverage source: the literal SHA pin
            # (E2E_COVERAGE_SHA) applies to the REAL tracked file only.
            checks = validate_e2e(d["root"], d["verif"], d["evid"], d["marker"],
                                  d["before"], coverage_sha=None)
        elif verb == "reload":
            checks = validate_reload(d["root"], d["verif"], d["evid"],
                                     d["marker"], d["before"])
        elif verb == "scale":
            checks = validate_scale(d["root"], d["verif"], d["evid"],
                                    d["marker"], d["before"])
        else:  # migration
            checks = validate_migration(d["root"], d["verif"], d["evid"],
                                        d["marker"], d["before"])
        return True, checks
    except (Problem, OSError, ValueError, ET.ParseError):
        return False, []


def _extra_negatives(verb):
    """(label, mutator) pairs per verb — beyond stale/missing/malformed/skipped."""
    def laws_fake_aggregate(d):
        lines = read_text(d["log"]).splitlines()
        keep = [ln for ln in lines
                if not ("property='forest-claim-invariants.propHead'" in ln)]
        _w(d["log"], "\n".join(keep) + "\n")

    def laws_duplicate_name(d):
        text = read_text(d["log"])
        line = next(ln for ln in text.splitlines()
                    if "property='forest-read-invariants.propNoLeak'" in ln)
        _w(d["log"], text + line + "\n")

    def laws_embedded_error(d):
        with open(d["key"], "r", encoding="utf-8") as fh:
            text = fh.read()
        _w(d["key"], text.replace("</testsuite>",
                                  '  <error message="x"/>\n</testsuite>', 1))

    def laws_extra_suite(d):
        _w(os.path.join(os.path.dirname(d["key"]), "TEST-darkforest.extra.Spec.xml"),
           _xml_testsuite("darkforest.extra.Spec", 1))

    def laws_equal_freshness(d):
        m = os.stat(d["marker"]).st_mtime
        os.utime(d["key"], (m, m))

    def laws_below_min(d):
        suite = os.path.basename(d["key"])[len("TEST-"):-len(".xml")]
        # F6 fix: cut at the FULL "<root>/<tree>/target/test-reports" suffix —
        # splitting on a bare "/target" corrupts the tree key when --scratch
        # is an ABSOLUTE path under a directory containing "/target/".
        pre = d["key"].split(os.sep + "target" + os.sep + "test-reports", 1)[0]
        tree = pre.rsplit(os.sep + "root" + os.sep, 1)[-1].lstrip(os.sep)
        _w(d["key"], _xml_testsuite(suite, max(1, LAWS_SUITE_MIN[tree][suite] - 1)))

    def e2e_dup_id(d):
        with open(d["key"], "r", encoding="utf-8") as fh:
            text = fh.read()
        line = next(ln for ln in text.splitlines() if "<testcase" in ln)
        _w(d["key"], text.replace("</testsuite>", line + "  </testsuite>", 1))

    def e2e_substituted_id(d):
        with open(d["key"], "r", encoding="utf-8") as fh:
            text = fh.read()
        line = next(ln for ln in text.splitlines() if "<testcase" in ln)
        name = line.split('name="', 1)[1].split('"', 1)[0]
        _w(d["key"], text.replace(
            line, line.replace('name="%s"' % name, 'name="substituted-id"', 1), 1))

    def e2e_embedded_failure(d):
        with open(d["key"], "r", encoding="utf-8") as fh:
            text = fh.read()
        _w(d["key"], text.replace("</testsuite>",
                                  '  <failure message="x"/>\n  </testsuite>', 1))

    def e2e_fake_total(d):
        with open(d["key"], "r", encoding="utf-8") as fh:
            text = fh.read()
        _w(d["key"], text.replace('tests="15"', 'tests="16"', 1))

    def reload_fake_pass(d):
        d["summ"]["passed"] = 9
        _w(os.path.join(d["run"], "summary.json"), json.dumps(d["summ"]))

    def scale_extra_gate(d):
        g = read_json(d["gates_path"])
        g["phases"][0]["gates"].append({"id": "surprise-gate", "ok": True})
        _w(d["gates_path"], json.dumps(g))

    def scale_quick(d):
        g = read_json(d["gates_path"])
        g["acceptance"] = False
        g["acceptanceNote"] = "quick diagnostic NON-ACCEPTANCE"
        g["ok"] = False
        _w(d["gates_path"], json.dumps(g))

    def scale_wrong_hold(d):
        m = read_json(d["meas_path"])
        m["phases"][0]["holdSeconds"] = 60
        _w(d["meas_path"], json.dumps(m))

    def migration_dup_phase(d):
        with open(os.path.join(d["run"], "phases.rc"), "a", encoding="utf-8") as fh:
            fh.write("bootstrap 0\n")

    def migration_skip_token(d):
        with open(os.path.join(d["run"], "phases.rc"), "w", encoding="utf-8") as fh:
            for p in MIGRATION_PHASES:
                fh.write("%s %s\n" % (p, "skip" if p == "bootstrap" else "0"))

    def migration_wrong_total(d):
        p = os.path.join(d["run"], "check-bootstrap.json")
        ch = read_json(p)
        ch["checks_total"] = 25
        _w(p, json.dumps(ch))

    def migration_manifest_drift(d):
        _w(os.path.join(d["run"], "manifest-post.sha256"), "line-a  DIFFERENT\n")

    def migration_raw_missing_id(d):
        p = os.path.join(d["run"], "shadow.json")
        raw = read_json(p)
        raw["checks"] = raw["checks"][:-1]
        _w(p, json.dumps(raw))

    def migration_raw_duplicate_id(d):
        p = os.path.join(d["run"], "write.json")
        raw = read_json(p)
        raw["checks"].append(dict(raw["checks"][0]))
        _w(p, json.dumps(raw))

    def migration_raw_extra_id(d):
        p = os.path.join(d["run"], "recover.json")
        raw = read_json(p)
        raw["checks"].append({"id": "surprise-check", "note": "synthetic", "ok": True})
        _w(p, json.dumps(raw))

    def migration_raw_check_not_ok(d):
        p = os.path.join(d["run"], "bootstrap.json")
        raw = read_json(p)
        raw["checks"][0]["ok"] = False
        _w(p, json.dumps(raw))

    def migration_shadow_diff_count(d):
        p = os.path.join(d["run"], "shadow.json")
        raw = read_json(p)
        raw["differences"] = raw["differences"][:-1]
        _w(p, json.dumps(raw))

    def migration_shadow_diff_reason(d):
        p = os.path.join(d["run"], "shadow.json")
        raw = read_json(p)
        raw["differences"][0]["reason"] = "unregistered-reason"
        _w(p, json.dumps(raw))

    def migration_import_digest_count(d):
        p = os.path.join(d["run"], "import-report-darkforest.json")
        rep = read_json(p)
        keys = sorted(rep["digests"])
        del rep["digests"][keys[0]]
        _w(p, json.dumps(rep))

    def migration_import_count_wrong(d):
        p = os.path.join(d["run"], "import-report-m5_shadow.json")
        rep = read_json(p)
        rep["counts"]["ingest_events"] = 33
        _w(p, json.dumps(rep))

    def migration_pre_creator_notes(d):
        # C4-era (pre-creator) note for r05 — MUST be refused.
        p = os.path.join(d["run"], "recover.json")
        raw = read_json(p)
        for c in raw["checks"]:
            if c["id"] == "r05-confirm-once":
                c["note"] = "phase=confirmed ledger=1"
        _w(p, json.dumps(raw))

    def e2e_omitted_demo(d):
        # Source coverage WITHOUT the demo case (v4 shape) must be refused.
        p = os.path.join(d["root"], "e2e", "coverage.json")
        src = read_json(p)
        del src["cases"]["demo"]
        _w(p, json.dumps(src))

    def e2e_obsolete_plant(d):
        # Replace one plant id with the OBSOLETE v4 id (count still 26): the
        # named-id pin must refuse it.
        p = os.path.join(d["root"], "e2e", "coverage.json")
        src = read_json(p)
        src["cases"]["plant"][0] = "plant-claim-confirmed-rev0"
        _w(p, json.dumps(src))

    def e2e_old_evidence(d):
        # v4-shape evidence (version 4, 11 cases, plant 22) must be refused.
        p = os.path.join(d["root"], "e2e", "coverage.json")
        src = read_json(p)
        src["version"] = 4
        del src["cases"]["demo"]
        src["cases"]["plant"] = src["cases"]["plant"][:22]
        _w(p, json.dumps(src))

    return {
        "laws": [("fake-aggregate", laws_fake_aggregate),
                 ("duplicate-law-name", laws_duplicate_name),
                 ("embedded-error", laws_embedded_error),
                 ("extra-suite", laws_extra_suite),
                 ("equal-freshness", laws_equal_freshness),
                 ("below-min-count", laws_below_min)],
        "e2e": [("duplicate-id", e2e_dup_id), ("substituted-id", e2e_substituted_id),
                ("embedded-failure", e2e_embedded_failure),
                ("fake-total", e2e_fake_total),
                ("omitted-demo", e2e_omitted_demo),
                ("obsolete-plant", e2e_obsolete_plant),
                ("old-evidence", e2e_old_evidence)],
        "reload": [("fake-pass", reload_fake_pass)],
        "scale": [("extra-gate", scale_extra_gate), ("quick-profile", scale_quick),
                  ("wrong-hold", scale_wrong_hold)],
        "migration": [("duplicate-phase-line", migration_dup_phase),
                      ("skip-token", migration_skip_token),
                      ("wrong-checks-total", migration_wrong_total),
                      ("manifest-drift", migration_manifest_drift),
                      ("raw-missing-id", migration_raw_missing_id),
                      ("raw-duplicate-id", migration_raw_duplicate_id),
                      ("raw-extra-id", migration_raw_extra_id),
                      ("raw-check-not-ok", migration_raw_check_not_ok),
                      ("shadow-diff-count", migration_shadow_diff_count),
                      ("shadow-diff-reason", migration_shadow_diff_reason),
                      ("import-digest-count", migration_import_digest_count),
                      ("import-count-wrong", migration_import_count_wrong),
                      ("pre-creator-notes", migration_pre_creator_notes)],
    }[verb]


def selftest(scratch):
    require(scratch is not None, "selftest:scratch-required")
    require(not os.path.exists(scratch) and not os.path.islink(scratch or ""),
            "selftest:scratch-not-fresh")
    results = []
    all_ok = True

    def expect(label, cond):
        nonlocal all_ok
        results.append({"check": label, "ok": bool(cond)})
        if not cond:
            all_ok = False

    for verb in sorted(BUILDERS):
        # GOOD evidence must be ACCEPTED.
        good = os.path.join(scratch, verb, "good")
        os.makedirs(good, exist_ok=True)
        d = BUILDERS[verb](good)
        ok, _ = _call(verb, d)
        expect("%s:good-accepted" % verb, ok)

        # CORE negative controls: stale / missing / malformed / skipped.
        for kind in ("stale", "missing", "malformed", "skipped"):
            base = os.path.join(scratch, verb, kind)
            os.makedirs(base, exist_ok=True)
            d = BUILDERS[verb](base)
            if kind == "stale":
                m = os.stat(d["marker"]).st_mtime - 100
                os.utime(d["key"], (m, m))
            elif kind == "missing":
                os.remove(d["key"])
            elif kind == "malformed":
                with open(d["key"], "wb") as fh:
                    fh.write(b"\x00<<<not-a-valid-artifact>>>\xff")
            else:  # skipped
                if verb == "laws":
                    suite = os.path.basename(d["key"])[len("TEST-"):-len(".xml")]
                    _w(d["key"], _xml_testsuite(suite, 5).replace(
                        'skipped="0"', 'skipped="1"'))
                elif verb == "e2e":
                    with open(d["key"], "r", encoding="utf-8") as fh:
                        text = fh.read()
                    _w(d["key"], text.replace(
                        'skipped="0">', 'skipped="1">', 1)
                       .replace("</testsuite>", "  <skipped/></testsuite>", 1))
                elif verb == "reload":
                    d["summ"]["skipped"] = 1
                    d["summ"]["inventory"]["skipped"] = ["c3"]
                    d["summ"]["inventory"]["complete"] = False
                    _w(os.path.join(d["run"], "summary.json"), json.dumps(d["summ"]))
                elif verb == "scale":
                    g = read_json(d["gates_path"])
                    g["ok"] = False
                    g["gatesOk"] = False
                    _w(d["gates_path"], json.dumps(g))
                elif verb == "migration":
                    with open(os.path.join(d["run"], "phases.rc"), "w",
                              encoding="utf-8") as fh:
                        for p in MIGRATION_PHASES:
                            fh.write("%s %s\n" % (p, "skip" if p == "write" else "0"))
            ok, _ = _call(verb, d)
            expect("%s:%s-rejected" % (verb, kind), not ok)

        # VERB-SPECIFIC negative controls (fake totals, duplicates, substituted
        # IDs, embedded errors, sequential freshness, extra inventory, drift).
        for label, mutator in _extra_negatives(verb):
            base = os.path.join(scratch, verb, label)
            os.makedirs(base, exist_ok=True)
            d = BUILDERS[verb](base)
            mutator(d)
            ok, _ = _call(verb, d)
            expect("%s:%s-rejected" % (verb, label), not ok)

    print(json.dumps({"selftest": "validate.py", "ok": all_ok,
                      "results": results}, indent=2))
    return 0 if all_ok else 1


# --------------------------------------------------------------------------------
# CLI
# --------------------------------------------------------------------------------

VERB_VALIDATORS = {
    "laws": lambda a: validate_laws(a.root, a.verif, a.evid, a.marker),
    "e2e": lambda a: validate_e2e(a.root, a.verif, a.evid, a.marker, a.before),
    "reload": lambda a: validate_reload(a.root, a.verif, a.evid, a.marker, a.before),
    "scale": lambda a: validate_scale(a.root, a.verif, a.evid, a.marker, a.before),
    "migration": lambda a: validate_migration(a.root, a.verif, a.evid, a.marker, a.before),
}


def main(argv):
    ap = argparse.ArgumentParser(add_help=False)
    ap.add_argument("--verb", choices=sorted(VERB_VALIDATORS))
    ap.add_argument("--root")
    ap.add_argument("--verif")
    ap.add_argument("--evid")
    ap.add_argument("--marker")
    ap.add_argument("--before")
    ap.add_argument("--selftest", action="store_true")
    ap.add_argument("--scratch")
    args = ap.parse_args(argv)

    if args.selftest:
        return selftest(args.scratch)

    missing = [k for k in ("verb", "root", "verif", "evid", "marker", "before")
               if getattr(args, k) is None]
    if missing:
        print(json.dumps({"ok": False, "problems": ["usage:missing-input"]}))
        return 2
    for p in (args.marker, args.before):
        if not os.path.isfile(p):
            print(json.dumps({"ok": False, "problems": ["usage:missing-input"]}))
            return 2
    try:
        checks = VERB_VALIDATORS[args.verb](args)
        out = {"verb": args.verb, "ok": True, "checks": checks, "problems": []}
    except Problem as prob:
        out = {"verb": args.verb, "ok": False, "checks": [], "problems": [prob.cid]}
    except (OSError, ValueError, ET.ParseError) as exc:
        out = {"verb": args.verb, "ok": False, "checks": [],
               "problems": ["harness-%s" % type(exc).__name__]}
    print(json.dumps(out, indent=2))
    return 0 if out["ok"] else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
