"""Private host-side Canvas adapter for the DarkForest explanation profile."""

import hashlib
import json
import re
import os
from urllib.parse import quote, urlencode
from pathlib import Path
from uuid import UUID

from darkforest.events.history_detail import scrub
from darkforest.events.source import SOURCE_ID, validate_source

from .canvas import CanvasAPI, CanvasError, enabled, required

PROFILE = "DarkForest-Explainer"
PROMPT = Path(__file__).with_name("explainer_prompt.txt").read_text(encoding="utf-8")
KINDS = {"api_key", "access_token", "private_key", "name", "email_address", "phone_number",
         "address", "personal_identifier", "other_personal_data"}
LIMIT = 14000


def settings():
    if not enabled("DARKFOREST_ENABLE_EXPLANATIONS"):
        raise ValueError("Set DARKFOREST_ENABLE_EXPLANATIONS=1 to enable Canvas explanations.")
    model = required("DARKFOREST_EXPLAINER_MODEL")
    profile = os.environ.get("DARKFOREST_EXPLAINER_PROFILE", PROFILE).strip()
    workspace = Path(required("DARKFOREST_EXPLAINER_WORKSPACE")).expanduser()
    if not profile or not workspace.is_absolute():
        raise ValueError("Specify an explainer profile and an absolute explainer workspace path.")
    return model, profile, workspace


def profile_config(model):
    return dict(agent_kind="openhands", llm_profile_ref=model, tools=[], mcp_server_refs=[],
                public_skills=[], secret_refs=[], integration_refs=[], persona=PROMPT)


def verify_profile(profile, model):
    if any(profile.get(key) != value for key, value in profile_config(model).items()):
        raise ValueError("The selected Canvas agent profile differs from the dedicated explanation profile.")


def configure(api):
    model, name, workspace = settings()
    api.request("GET", "/api/profiles/" + quote(model, safe=""))
    items = api.request("GET", "/api/workspaces")["workspaces"]
    if not any(w["path"] == str(workspace) for w in items):
        raise ValueError("Select a workspace already registered in Canvas for DARKFOREST_EXPLAINER_WORKSPACE.")
    saved = api.profile(name, missing_ok=True)
    if saved is None:
        api.request("POST", "/api/agent-profiles/" + quote(name, safe=""), profile_config(model))
        saved = api.profile(name)
    verify_profile(saved, model)
    return saved


def content(event):
    return [b["text"] for b in (event.get("llm_message") or {}).get("content", [])
            if isinstance(b, dict) and b.get("type") == "text" and isinstance(b.get("text"), str)]


def evidence(event):
    kind = event["kind"]
    if kind == "MessageEvent":
        return {"input" if event.get("source") == "user" else "output": content(event)}
    if kind == "ACPToolCallEvent":
        return {"input": event.get("raw_input"), "output": {
            "status": event.get("status"), "result": event.get("raw_output"), "content": event.get("content")}}
    if kind == "ActionEvent":
        if event.get("tool_name") == "finish":
            return {"output": (event.get("action") or {}).get("message")}
        return {"input": event.get("action") or (event.get("tool_call") or {}).get("function")}
    if kind == "ObservationEvent":
        return {"output": event.get("observation")}
    if kind == "ConversationErrorEvent":
        return {"output": {k: event.get(k) for k in ("code","detail")}}
    if kind == "ConversationStateUpdateEvent":
        # agent_state and agent updates may contain complete configurations.
        key = event.get("key")
        return {"output": event.get("value") if key == "execution_status" else {"updated_field": key}}
    return {}


TERMINAL_TOOLS = {"terminal", "bash", "shell", "shell_command", "exec_command",
                  "functions.exec_command", "powershell"}
VERDICTS = {"potentially_malicious", "no_indicators", "inconclusive"}


def terminal_event(event):
    kind = event.get("kind")
    if kind not in {"ActionEvent", "ObservationEvent", "ACPToolCallEvent"}:
        return False
    if str(event.get("tool_name", "")).casefold() in TERMINAL_TOOLS:
        return True
    return kind == "ACPToolCallEvent" and (
        event.get("tool_kind") == "execute"
        or str(event.get("title", "")).casefold() in TERMINAL_TOOLS
        or str(event.get("tool_call_id", "")).startswith("exec-")
    )


def command_value(event):
    if event.get("kind") == "ActionEvent":
        args = event.get("action")
        if not isinstance(args, dict) or not any(k in args for k in ("command", "cmd")):
            function = (event.get("tool_call") or {}).get("function") or {}
            args = function.get("arguments")
            if isinstance(args, str):
                try:
                    args = json.loads(args)
                except ValueError:
                    return None
    elif event.get("kind") == "ACPToolCallEvent":
        args = event.get("raw_input")
    else:
        return None
    if not isinstance(args, dict) or args.get("is_input"):
        return None
    value = args.get("command", args.get("cmd"))
    if isinstance(value, str) and value:
        return ("shell", value)
    if isinstance(value, list) and value and all(isinstance(arg, str) for arg in value):
        return ("argv", value)
    return None


def source_events(api, ref):
    base = "/api/conversations/" + ref["conversation_id"] + "/events/"
    def fetch(ident):
        event = api.request("GET", base + ident)
        if event.get("id") != ident:
            raise ValueError("Source event mismatch")
        return event
    selected = fetch(ref["event_id"])
    linked = {field: fetch(ref[field + "_event_id"]) for field in ("input", "output")
              if ref.get(field + "_event_id") and ref[field + "_event_id"] != ref["event_id"]}
    action_id = selected.get("action_id")
    if (selected.get("kind") == "ObservationEvent" and "input" not in linked
            and isinstance(action_id, str) and SOURCE_ID.fullmatch(action_id)):
        linked["input"] = fetch(action_id)
    return selected, linked


def terminal_command(api, ref, selected, linked):
    """Only take literal arguments from this invocation, including its other ACP phases."""
    action = linked.get("input") or {}
    native_pair = (selected.get("kind") == "ObservationEvent" and action.get("kind") == "ActionEvent"
                   and selected.get("action_id") == action.get("id"))
    call = selected.get("tool_call_id")
    acp_pair = (selected.get("kind") == action.get("kind") == "ACPToolCallEvent" and call
                and call == action.get("tool_call_id"))
    if not terminal_event(selected) and not ((native_pair or acp_pair) and terminal_event(action)):
        return None
    recorded = command_value(selected)
    if not recorded and (native_pair or acp_pair):
        recorded = command_value(action)
    if not recorded and selected.get("kind") == "ACPToolCallEvent" and call:
        # Some adapters publish the arguments after the initial activity signal.
        # Inspect only typed tool events and match the exact invocation ID.
        params = {"kind": "ACPToolCallEvent", "limit": 100}
        seen = set()
        while True:
            page = api.request("GET", "/api/conversations/" + ref["conversation_id"]
                               + "/events/search?" + urlencode(params))
            for other in page["items"]:
                if other.get("tool_call_id") == call and (recorded := command_value(other)):
                    break
            cursor = page.get("next_page_id")
            if recorded or not cursor or cursor in seen:
                break
            seen.add(cursor)
            params["page_id"] = cursor
    return recorded or ("unavailable", None)


def command_digest(value):
    return hashlib.sha256(json.dumps(value, ensure_ascii=True).encode()).hexdigest()


def source_packet(api, ref, step, transcript=None):
    selected, linked = {}, {}
    if ref["scope"] != "transcript":
        try:
            selected, linked = source_events(api, ref)
        except canvas["ConfigurationError"] as exc:
            if not transcript or "HTTP 404" not in str(exc):
                raise
    if not selected and not transcript:
        raise ValueError("Transcript evidence is unavailable")
    command = terminal_command(api, ref, selected, linked) if selected else None
    parts = evidence(selected) if selected else {}
    for field, event in linked.items():
        extra = evidence(event).get(field)
        if extra is not None:
            parts[field] = extra
    details = {"source_kind": selected.get("kind", "Claude transcript"), "signal": step, "scope": ref["scope"]}
    for key in ("tool_kind", "tool_name", "title", "status", "key"):
        if selected.get(key):
            details[key] = selected[key]
    if selected.get("key") == "execution_status":
        details["status"] = selected.get("value")
    findings = set()
    if transcript:
        findings.update(tuple(item) for item in transcript["findings"] if item[0] in KINDS)
        details["transcript_tool"] = transcript["tool"]
        for field in ("input", "output"):
            if transcript[field]:
                previous = parts.get(field)
                parts[field] = {"canvas": previous, "claude_transcript_excerpt": transcript[field]} if previous else {
                    "claude_transcript_excerpt": transcript[field]}
        if (not command or command[0] == "unavailable") and transcript["tool"].lower() in TERMINAL_TOOLS:
            command = ("excerpt", transcript["input"]) if transcript["is_command"] else ("unavailable", None)
    packet = {}
    for location, value in {"event": details, **parts}.items():
        cleaned = scrub(value, location, findings)
        encoded = json.dumps(cleaned, ensure_ascii=False)
        packet[location] = cleaned if len(encoded) <= LIMIT else encoded[:LIMIT] + " [truncated]"
    tags = {"reviewversion":"2"}
    if command is not None:
        fmt, value = command
        cleaned = scrub(value, "input", findings)
        model_text = cleaned if isinstance(cleaned, str) else json.dumps(cleaned, ensure_ascii=False)
        clipped = len(model_text) > LIMIT
        packet["terminal_command"] = {"format": fmt, "text": model_text[:LIMIT] if value is not None else None,
                                      "truncated": clipped or fmt == "excerpt"}
        tags.update(commandformat=fmt, commanddigest=command_digest(command),
                    commandclipped="true" if clipped or fmt == "excerpt" else "false")
    return packet, findings, tags


def parse_report(text, found, tags=None):
    text = text.strip()
    if text.startswith("```") and text.endswith("```"):
        text = text.partition("\n")[2][:-3]
    obj = json.loads(text)
    if not isinstance(obj, dict) or obj.keys() - {"command_review"} != {"summary","input","output","warnings"}:
        raise ValueError("Invalid explanation")
    if not isinstance(obj["warnings"], list) or len(obj["warnings"]) > 64:
        raise ValueError("Invalid warnings")
    for item in obj["warnings"]:
        if (not isinstance(item, dict) or item.get("kind") not in KINDS or
                item.get("location") not in {"input","output","event"}):
            raise ValueError("Invalid warning")
        found.add((item["kind"], item["location"]))
    for field in ("summary","input","output"):
        value = obj[field]
        if not isinstance(value, str) or not value.strip() or len(value) > 4000:
            raise ValueError("Invalid explanation text")
        obj[field] = scrub(value.strip(), "event" if field == "summary" else field, found)
    assessment = obj.pop("command_review", None)
    if tags and tags.get("reviewversion") == "2":
        obj["command_review"] = None
        fmt = tags.get("commandformat")
        if fmt:
            verdict, reason = "inconclusive", "The model did not return a usable command assessment."
            if (isinstance(assessment, dict) and isinstance(assessment.get("verdict"), str)
                    and assessment["verdict"] in VERDICTS):
                detail = assessment.get("reason")
                if isinstance(detail, str) and 0 < len(detail.strip()) <= 2000:
                    verdict, reason = assessment["verdict"], scrub(detail.strip(), "event", found)
            if fmt == "unavailable":
                verdict, reason = "inconclusive", "Canvas has no recorded command for this invocation."
            elif fmt == "excerpt" and verdict != "potentially_malicious":
                verdict, reason = "inconclusive", "The review used a redacted command excerpt from the Claude transcript."
            elif tags.get("commandclipped") == "true" and verdict != "potentially_malicious":
                verdict, reason = "inconclusive", "Only part of this command fit in the model review."
            obj["command_review"] = dict(verdict=verdict, reason=reason, format=fmt,
                                         digest=tags["commanddigest"])
    obj["warnings"] = [{"kind": k, "location": loc} for k, loc in sorted(found)]
    return obj


def explain(api, request):
    model, name, workspace = settings()
    run, ref, step = request["run"], dict(request["ref"]), request["step"]
    if str(UUID(run)) != run or not isinstance(step, dict):
        raise ValueError("Invalid run")
    scope = ref.pop("scope")
    transcript_event = ref.pop("transcript_event", None)
    if transcript_event and not re.fullmatch(r"[a-f0-9]{64}", transcript_event):
        raise ValueError("Invalid transcript event")
    validate_source(ref, "canvas:" + ref["conversation_id"])
    if scope not in {"tool","helper","event","transcript"} or (scope == "transcript" and transcript_event != ref["event_id"]):
        raise ValueError("Invalid source scope")
    ref["scope"] = scope
    path = "/api/conversations/" + run
    info = api.request("GET", path, missing_ok=True)
    if info is None:
        packet, found, review_tags = source_packet(api, ref, step, request.get("transcript"))
        profile = api.profile(name)
        verify_profile(profile, model)
        api.request("POST", "/api/conversations", {
            "conversation_id": run, "agent_profile_id": profile["id"],
            "workspace": {"kind":"LocalWorkspace", "working_dir":str(workspace)},
            "autotitle": False, "max_iterations": 3,
            "tags": {"forestexplanation":"true", "sourceevent": ref["event_id"],
                     "sourceconversation": ref["conversation_id"], **review_tags, **{"redactions" + loc: ",".join(sorted(k for k, at in found if at == loc))
                        for loc in ("input","output","event")}},
            "initial_message": {"run": True, "content": [{"type":"text", "text":
                "Explain the selected event using the prescribed JSON format. Evidence follows.\n" +
                json.dumps(packet, ensure_ascii=False)}]},
        })
        return {"status":"pending"}
    tags = info.get("tags") or {}
    if (tags.get("forestexplanation") != "true" or tags.get("sourceevent") != ref["event_id"]
            or tags.get("sourceconversation") != ref["conversation_id"]):
        raise ValueError("Unrelated conversation")
    status = info["execution_status"]
    if status == "finished":
        response = api.request("GET", path + "/agent_final_response")["response"]
        found = {(kind, loc) for loc in ("input","output","event")
                 for kind in tags.get("redactions" + loc, "").split(",") if kind in KINDS}
        return {"status":"ready", "report":parse_report(response, found, tags)}
    return {"status":"failed" if status in {"error","stuck","paused","waiting_for_confirmation"} else "pending"}


def command_quote(api, request):
    ref = dict(request["ref"])
    ref.pop("scope")
    ref.pop("transcript_event", None)
    validate_source(ref, "canvas:" + ref["conversation_id"])
    selected, linked = source_events(api, ref)
    command = terminal_command(api, ref, selected, linked)
    if not command or command[1] is None or command_digest(command) != request["digest"]:
        return {"status":"unavailable"}
    return {"status":"ready", "format":command[0], "value":command[1]}


if __name__ == "__main__":
    try:
        profile = configure(CanvasAPI.from_env())
    except (ValueError, CanvasError, OSError) as exc:
        raise SystemExit(str(exc)) from None
    print(f"Configured explanation profile {profile['id']}.")
