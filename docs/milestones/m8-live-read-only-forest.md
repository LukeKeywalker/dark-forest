# M8 — Live read-only Agent Canvas forest

**Accepted on 2026-12-28** for the isolated implementation and bounded live-source comparison. The acceptance run ended before the private preview was deployed. The Python dashboard and original observer continue independently.

## Private preview after acceptance

The private preview uses a persistent PostgreSQL mirror, individual read access and periodic Canvas metadata synchronization. Connection details, session provisioning and operational data stay outside the repository. The preview leaves Canvas ownership enforcement and write access for a later milestone.

On the first live frame, a deep tree can leave the upper-left viewport empty. The graph centers the root once in that case, preserving a restored view. At low zoom the live client keeps compact individual records instead of switching to root summaries. Manual folds persist through zoom changes.

The combined client passed the isolated fixture with 70 feed tests, the isolation check and all 12 browser checks, including the deepest child at minimum zoom. An interactive check also verified that folding a branch, zooming through the former 22% threshold and unfolding it restored the same visible cards.

## What was accepted

- An opt-in, metadata-only Canvas poll and an independent private SQLite queue/cursor in `tools/m8/feed/`. Each invocation polls and drains; an operator must schedule repeated invocations. Delivery requires an authenticated HTTP 204. A partial fetch is not evidence that a branch disappeared.
- Private `readonly` mode on a separate, unseeded PostgreSQL dataset. Actual parent edges drive M2 windows. Nested Canvas rows retain their own conversation IDs; run leaves use the nearest authorized conversation. Missing parents and cycles are quarantined. No alternate client-side forest protocol or schema migration is required.
- External gateway sessions and the current mirror Read grant gate private access, including WebSocket delivery. The store refuses user writes. Only a separate producer bearer can ingest. The browser hides mutation controls and uses direct links at the trusted Canvas origin, not demo aliases or claim-root fallback.

## Guarded observations

All accepted runs used the M8 coordinator's serialized slot and fresh evidence under `target/verification/`. Counts are not additive across overlapping test runs.

| Guard | Result |
| --- | --- |
| `m4-M8-store-r4` | 408 targeted tests across 21 suites, zero skips or failures. |
| `m4-gate-M8-regression-r1` | Unfiltered existing E2E inventory: 277/277 observations, 17/17 cases. No missing observations or skips. |
| `m4-M8-parity-fixture-r7` | 70 feed tests, isolation check, 13 visible conversations, 12 parent edges, deepest depth 6, 13 own link bindings. All 12 private browser checks passed. |
| `m4-gate-M8-laws-r2` | Full laws gate passed including proof and mutation controls; 2,076 fresh tests across 123 suites, zero errors, failures or skips. |
| `m4-M8-parity-source-r2` | Authorized metadata sample: 19/19 conversations, 18/18 parent edges, deepest depth 8, 19/19 own link bindings. No user login, live browser, or message reads. |

The fixture exercised a real private server, disposable gateway session, loopback browser, and isolated PostgreSQL. It checked the deepest child's direct link **without following it**, parent navigation, zoom, and a live authenticated insertion. Without a reload, the new leaf pointed to the nearest conversation; archive removed both rows and the link, and restore brought the rows back. It also checked the anonymous refusal and absence of a picker or enabled write controls.

The source audit used only the authorized ancestor chain and direct children of the scoped tip, not a census of Canvas. It computed the expected hierarchy separately, then ran the mirror feed, real ingest boundary, store, window and M2 record mapping. Both audit modes checked clipped bindings, replay, reopen, seven denials and recovery after a Read regrant. The source verifier had no interactive session. Only counts were retained from the comparison; the guarded database was torn down.

## Trace and limits

Earlier failed attempts remain recorded, including compile and fixture corrections, a virtualized viewport that did not fit the fixture, and a laws inventory rejection caused by two new test titles containing a reserved skip marker. Both test bodies were retained and the original gate passed on rerun. After the unfiltered E2E run only two new test titles and the isolated audit harness changed; production inputs and the prior E2E inventory did not. Final fixture, laws and source gates shared one frozen 480-input manifest. The private evidence index and slot closure are under `target/verification/m8-forest-r1/`.

Eleven direct executor conversations participated; two became idle after rate limiting and their unfinished work was reassigned. One executor reported a Node syntax check and others reported source-balance scans outside the read/edit-only assignment. These are not acceptance evidence. The coordinator ran the guarded builds and tests with executors frozen.

Real individual identity, isolation of the operational database, ingest secret provisioning, polling schedule and any private service activation remain operator responsibilities. The implementation is bounded (depth 64, at most 4,096 staged Canvas nodes); this is not a scale or availability certification. See the [operator runbook](../m8-live-read-only-forest.md) for setup, refusals and rollback. No previous milestone is reopened.
