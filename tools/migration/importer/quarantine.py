"""In-flight legacy job quarantine (rewrite plan §7: "Reconcile in-flight jobs before
enabling workers").

The legacy dashboard's durable job queue is the `explanations` table (statuses pending /
ready / failed; `next_check` scheduling; failed rows are retry-eligible). The NEW
explanation system is request-only with its own durable jobs and receipts (V9), default
DISABLED — importing legacy rows as new jobs would fabricate receipts and DISPATCH work
the rehearsal must never send anywhere.

Decision (interface for worker C / the orchestrator):
  * every legacy `explanations` row is recorded TWICE, both deterministic:
      - DURABLE in `m5_rehearsal.quarantine` (created fresh-only by the import itself;
        carries forest/event/node/conversation/run/status/revision/created/next_check/
        warning_count/dispatch — digested for replay equality), and
      - a bounded human-readable manifest `RUN_DIR/quarantine.json` (written only AFTER
        a successful commit — no file side effects on error);
  * non-terminal rows (pending, failed) are marked `dispatch: "forbidden"` — they are
    RECONCILED by C before any worker is enabled, never dispatched by the importer or
    the new stack (legacy.md §4.4: a pending row whose next_check is in the past is a
    queued-retry CANDIDATE, never auto-executed);
  * terminal `ready` rows are recorded as `terminal-cached` (cached reports are not
    jobs); nothing is ever imported into the V9 explanation tables;
  * the records carry NO report bodies, NO source-ref evidence and NO free text —
    only identity, status and scheduling metadata (synthetic-only, secret-free).
"""

import json
import os

from errors import ImporterError
from vocab import EXPLANATION_IN_FLIGHT


def build_manifest(legacy: dict, forest_id: str, run_dir: str) -> dict:
    rows = legacy["explanations"]
    entries = []
    for r in sorted(rows, key=lambda r: r["event"]):
        in_flight = r["status"] in EXPLANATION_IN_FLIGHT
        entries.append({
            "event": r["event"],
            "node": r["node"],
            "conversation": r["conversation"],
            # The job `run` uuid is carried across per legacy.md §4.4 (reconciliation
            # input; synthetic deterministic uuid, not a secret).
            "run": r["run"],
            "status": r["status"],
            "created": r["created"],
            "next_check": r["next_check"],
            "revision": r["revision"],
            "warning_count": r["warning_count"],
            "in_flight": in_flight,
            "dispatch": "forbidden" if in_flight else "terminal-cached",
        })
    manifest = {
        "version": 1,
        "forest_id": forest_id,
        "policy": "reconcile-before-workers; importer never dispatches",
        "counts": {
            "total": len(entries),
            "in_flight": sum(1 for e in entries if e["in_flight"]),
            "ready_terminal": sum(1 for e in entries if e["status"] == "ready"),
        },
        "entries": entries,
    }
    return manifest


def build_durable_rows(legacy: dict, forest_id: str) -> list:
    """Rows for `m5_rehearsal.quarantine` (deterministic order by event id). The durable
    surface C digests and reconciles against; dispatch is a closed CHECK in the DDL."""
    rows = []
    for r in sorted(legacy["explanations"], key=lambda r: r["event"]):
        # status is validated upstream to pending|ready|failed: in-flight => forbidden,
        # the only remaining terminal status is ready => terminal-cached.
        dispatch = "forbidden" if r["status"] in EXPLANATION_IN_FLIGHT else "terminal-cached"
        rows.append(
            (forest_id, r["event"], r["node"], r["conversation"], r["run"], r["status"],
             r["revision"], r["created"], r["next_check"], r["warning_count"], dispatch,
        ))
    return rows


def write_manifest(manifest: dict, run_dir: str) -> str:
    path = os.path.join(run_dir, "quarantine.json")
    if os.path.islink(path):
        raise ImporterError("output-exists", "quarantine path is a symlink")
    if os.path.exists(path):
        raise ImporterError("output-exists", "quarantine path already exists; refusing to overwrite")
    try:
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            json.dump(manifest, fh, sort_keys=True, indent=1)
            fh.write("\n")
    except FileExistsError:
        raise ImporterError("output-exists", "quarantine path already exists; refusing to overwrite") from None
    except OSError:
        raise ImporterError("report-write-failed", "quarantine manifest not writable") from None
    return path
