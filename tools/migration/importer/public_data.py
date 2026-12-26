"""Port of `IngestProjection.publicEventData` (core/src/main/scala/darkforest/core/ingest/
IngestProjection.scala) — the bounded, safe PUBLIC `node_events.data` surface.

Fixed deterministic key emission order (NOT sorted — the Scala writer's order is the
contract): fields in the order archived, state, activity, input, output, used, capacity,
progress, contact, read_seconds, tokens_per_second, then activity_summary, tool_label.
NEVER emitted: parent/target/related/conversation identifiers, assignment, profile,
metadata path details, tool/outcome/event digests, wait-timing digests, transcript text,
source_ref evidence, raw tool bodies, free text outside the closed vocabularies.
"""

from errors import ImporterError
from vocab import (
    BARE_FAILURE_REASONS, COORD_OPERATIONS, COORD_PHASES, DATA_FIELD_KEYS, FAILURE_CODES,
    LABEL_KEYS, RUN_ACTIVITIES, RUN_STATES, STEP_KINDS, TOOL_NAMES, TOOL_REASONS,
)

# Public field emission order (fieldsInto in IngestProjection).
_PUBLIC_FIELD_ORDER = (
    "archived", "state", "activity", "input", "output", "used", "capacity",
    "progress", "contact", "read_seconds", "tokens_per_second",
)
# Label-bearing kinds (the legacy stored data may carry them only on these kinds).
_LABEL_KINDS = {"activity", "turn", "tool error", "step"}


def public_data(event: dict) -> str:
    """event: validated legacy row {id,node,t,kind,data(parsed)}; returns the canonical
    public JSON string for the node_events bridge row."""
    kind = event["kind"]
    d = event["_data"]
    if kind == "step":
        pairs = [("step", _str(d["step"]))]
        pairs += _labels(d)
        return _obj(pairs)
    if kind == "wait timing":
        # call/related digests are linkable identifiers — never public.
        pairs = [("start", "true" if d["start"] else "false")]
        if "timeout_ms" in d:
            pairs.append(("timeout_ms", _num(d["timeout_ms"])))
        return _obj(pairs)
    if kind == "coordination":
        # target digest — never public.
        return _obj([("operation", _str(d["operation"])), ("phase", _str(d["phase"]))])
    if kind == "tool diagnostic":
        pairs = [("tool_name", _str(d["tool_name"]))]
        if "tool_reason" in d and d["tool_reason"] in TOOL_REASONS:
            pairs.append(("tool_reason", _str(d["tool_reason"])))
        if "exit_code" in d:
            pairs.append(("exit_code", _num(d["exit_code"])))
        return _obj(pairs)
    if kind == "diagnostic":
        if set(d) == {"failure_reason"}:
            if d["failure_reason"] in BARE_FAILURE_REASONS:
                return _obj([("failure_reason", _str(d["failure_reason"]))])
            return "{}"
        code = d["failure_code"]
        pairs = [("failure_code", _str(code))]
        if d["failure_reason"] == FAILURE_CODES.get(code):
            pairs.append(("failure_reason", _str(d["failure_reason"])))
        if "reset_at" in d:
            pairs.append(("reset_at", _num(d["reset_at"])))
        return _obj(pairs)
    # Fields kinds.
    pairs = []
    for key in _PUBLIC_FIELD_ORDER:
        if key not in d:
            continue
        value = d[key]
        if key == "archived":
            pairs.append(("archived", "true" if value else "false"))
        elif key == "state":
            if value not in RUN_STATES:
                raise ImporterError("event-invalid", "public state outside vocabulary")
            pairs.append(("state", _str(value)))
        elif key == "activity":
            if value not in RUN_ACTIVITIES:
                raise ImporterError("event-invalid", "public activity outside vocabulary")
            pairs.append(("activity", _str(value)))
        else:
            pairs.append((key, _num(value)))
    if kind in _LABEL_KINDS:
        pairs += _labels(d)
    return _obj(pairs)


def _labels(d: dict):
    pairs = []
    if "activity_summary" in d:
        pairs.append(("activity_summary", _str(d["activity_summary"])))
    if "tool_label" in d:
        pairs.append(("tool_label", _str(d["tool_label"])))
    return pairs


def _num(value) -> str:
    import canonical
    return canonical.num(value)


def _str(s: str) -> str:
    import canonical
    return canonical._esc(s)


def _obj(pairs) -> str:
    """Compact JSON object with the FIXED (insertion) order — deliberately NOT sorted.
    Keys are JSON-quoted (canonical escape); values arrive pre-encoded."""
    if not pairs:
        return "{}"
    return "{" + ",".join(_str(k) + ":" + v for k, v in pairs) + "}"
