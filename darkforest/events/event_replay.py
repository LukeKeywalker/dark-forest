"""Merge a repeated Forest event without changing its original observation."""

HISTORY_DETAILS = frozenset({"activity_summary", "tool_label"})


def merge_replay(stored, incoming):
    """Keep immutable fields and first-seen labels, filling in later evidence."""
    for field in ("id", "node", "kind", "t"):
        if stored[field] != incoming[field]:
            raise ValueError("conflicting replay")
    old_data, new_data = stored["data"], incoming["data"]
    if ({k: v for k, v in old_data.items() if k not in HISTORY_DETAILS} !=
            {k: v for k, v in new_data.items() if k not in HISTORY_DETAILS}):
        raise ValueError("conflicting replay")
    merged = {**stored, "data": {**new_data, **old_data}}

    if "source_ref" in incoming:
        if "source_ref" in stored and stored["source_ref"] != incoming["source_ref"]:
            raise ValueError("conflicting source")
        merged["source_ref"] = incoming["source_ref"]

    if "transcript" in incoming:
        new = incoming["transcript"]
        old = stored.get("transcript")
        if old is None or (old["call_key"] == new["call_key"] and not old["input"] and new["input"]):
            merged["transcript"] = new
    return merged
