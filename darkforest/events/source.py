"""Validate event references and transcript evidence sent by producers."""

import re
from uuid import UUID

SOURCE_ID = re.compile(r"[A-Za-z0-9_-]{1,128}\Z")
DIGEST = re.compile(r"[a-f0-9]{64}\Z")


def validate_transcript(event):
    data = event["transcript"]
    if (event["kind"] != "tool error" or not event["node"].startswith(("session:", "agent:"))
            or not isinstance(data, dict) or set(data) != {"call_key", "tool", "input", "output", "findings", "is_command"}
            or not isinstance(data["call_key"], str) or not DIGEST.fullmatch(data["call_key"])
            or any(not isinstance(data[k], str) or len(data[k]) > limit
                   for k, limit in (("input", 1800), ("output", 1800), ("tool", 100)))
            or type(data["is_command"]) is not bool
            or not isinstance(data["findings"], list) or len(data["findings"]) > 32
            or any(not isinstance(pair, (list, tuple)) or len(pair) != 2 or not isinstance(pair[0], str)
                   or not re.fullmatch(r"[a-z_]{1,32}", pair[0]) or pair[1] not in ("input", "output")
                   for pair in data["findings"])):
        raise ValueError("Invalid transcript evidence")


def validate_source(ref, node):
    if not isinstance(ref, dict):
        raise ValueError("invalid source")
    if "conversation_id" in ref:
        cid = ref["conversation_id"]
        if (not isinstance(cid, str) or str(UUID(cid)) != cid or
                (node.startswith("canvas:") and node != "canvas:" + cid) or
                not {"event_id"} <= ref.keys() <= {"conversation_id", "event_id", "input_event_id", "output_event_id", "call_key"}):
            raise ValueError("invalid Canvas source")
        for key in ref.keys() - {"conversation_id", "call_key"}:
            if not isinstance(ref[key], str) or not SOURCE_ID.fullmatch(ref[key]):
                raise ValueError("invalid event ID")
    elif (ref.keys() not in ({"scope", "call_key"}, {"scope", "call_key", "helper_key"})
          or ref["scope"] not in ("tool", "helper") or node.startswith("canvas:")):
        raise ValueError("invalid call source")
    for key in ref.keys() & {"call_key", "helper_key"}:
        if not isinstance(ref[key], str) or not DIGEST.fullmatch(ref[key]):
            raise ValueError("invalid call key")
