# M0 characterization fixtures

Behavioral baseline for the DarkForest rewrite ([plan](../docs/dark-forest-rewrite.md),
runbook [docs/dark-forest-e2e.md](../docs/dark-forest-e2e.md)). Everything here is
synthetic: invented event IDs, node IDs and UUIDs in throwaway temporary databases.
No production data, services, credentials or the live dashboard state are read or written.

## Contents

| Path | What it pins down |
|---|---|
| `capture_fixtures.py` | Drives the existing `darkforest.web` reducer/snapshot/history with synthetic events under an isolated `DARKFOREST_*` environment and frozen clocks; writes `fixtures/`. |
| `fixtures/replay.json` | `merge_replay`: exact duplicates are no-ops, first-seen history labels win, later evidence fills in, conflicting id/node/t/kind/immutable-data/source raise, transcripts fill missing input but never replace non-empty input. |
| `fixtures/field_clocks.json` | Per-field clocks: newest `(t, id)` wins per field, `t` decides before `id`, node birth is the minimum `t`, and a late event with an older `t` never displaces a newer field. |
| `fixtures/frozen_snapshot.json` | Snapshot under a frozen clock: `stale`/`possibly hung` badge rules (stale checked first), `run_seconds` accumulation across canvas state transitions, `topLevelCanvas`, stable `version`, empty capabilities without configuration. |
| `fixtures/ordering_hidden.json` | Node order is `ORDER BY born`; archiving a canvas hides it and all descendants; `history()` refuses hidden nodes; visible history stays readable. |
| `fixtures/history_selection.json` | History selection: newest first (`t DESC, id DESC`), usage/heartbeat excluded, bounded window plus failure anchors; diagnostics merge by event id (`outcome_id`, `tool_event_id`, wait `related`), diagnostic-only kinds never render as rows. |
| `run.sh` | One bounded command: re-captures fixtures, runs the Python `unittest` suites and the Node/Playwright UI suites, tees everything to `results/<stamp>.log`. |

## Running

```sh
characterization/run.sh          # needs node 24 via nvm and CHROME_BIN (defaults to google-chrome)
```

The recorded results for this milestone are in [docs/milestones/m0.md](../docs/milestones/m0.md).

## Why these behaviors matter for M1

- Replay/field-clock rules define the ingest reducer the Scala port must reproduce (milestone 3) and the
  event IDs the wire protocol must preserve losslessly.
- Ordering and hidden-node rules define the authorized projection the `Watch`/`Patch` frames carry.
- Selection/history rules define the inspector history read (`ForestRead.History`) contract.
- The UI suites (`tests/ui/test_selection.cjs`, `test_plant_tree.cjs`, `test_mount_path.cjs`) pin the
  selection-reuse, Plant form and relative-asset mount behavior the new browser must not regress.