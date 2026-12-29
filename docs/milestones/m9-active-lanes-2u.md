# M9 — isolated two-user confirmation

**[M9-ACTIVE-LANES-2U] PASS: 1 fresh native run, 0 failures.** Supplemental to [the M9 record](m9-live-create.md); the prior closure remains intact. All three lane reports were reviewed and all seven executors were finished. The serialized foreground guard matched all 576 inputs of the accepted snapshot before and after the run.

The run used a new loopback-only workspace, PostgreSQL fixture and two individual logins. Chromium followed the Scala UI links into the isolated Agent Canvas conversation build. The native Agent Server and SDK executed the commands. Only the model response was static; no inference service or production account was used.

| Observation | Count |
| --- | ---: |
| UI Plants / native creation attempts / receipts / conversations | 1 / 1 / 1 / 1 |
| Recovery lookups after withheld creation reply / deliberate Plant replays | 1 / 3 |
| Creator-owned inserts at revision 1 / explicit ownership transitions | 1 / 4 |
| Accepted native UI commands / persisted user messages | 6 / 3 |
| Direct native refusals / additional delayed SDK refusals | 37 / 2 |
| Revoked session and previously issued bearer refusals | 2 |
| Roots discovered / duplicate observations / process restarts | 1 / 5 / 2 |
| Guard failures / teardown failures / remaining test stacks | 0 / 0 / 0 |

Count-only evidence: `target/verification/m9-active-lanes-2u-r1/closure.json`. Native driver result: `target/verification/m4-M9-isolated-active-lanes-2u-r1/acceptance.json`. The fixture was removed and the lock released. No deployment, cutover or production acceptance.
