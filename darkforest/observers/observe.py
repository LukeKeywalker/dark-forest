"""Observe persisted Canvas events or Claude JSONL records on their producing host."""

import argparse
import datetime
import fcntl
import json
import os
import re
import subprocess
import time
import uuid
from pathlib import Path
from darkforest.observers.codex_tool_results import CodexToolResults
from darkforest.events.failure_details import canvas_failure, child_failure
from darkforest.events.delegate_parent import parent_node
from darkforest.events.history_detail import activity_tool_name, excerpt, tool_detail, scrub
from darkforest.observers.reporter import Reporter, event_id, ingest_url, state_dir, tool_call_key
from darkforest.events.tool_details import canvas_tool, canvas_tool_name, claude_tool, normalize_tool


codex_results = CodexToolResults()


def timestamp(value):
    return datetime.datetime.fromisoformat(value.replace("Z", "+00:00")).timestamp()


def canonical(value):
    return str(uuid.UUID(value))


def activity(tool):
    key = tool.lower()
    if key in {"think", "thinking"}:
        return "thinking"
    if key in {"read", "glob", "grep", "search", "list", "read_file"}:
        return "reading"
    if key in {"edit", "write", "multiedit", "notebookedit"}:
        return "writing"
    if key in {"websearch", "webfetch", "fetch", "web_search"}:
        return "web search"
    return "tool"


def read(path):
    return json.loads(path.read_bytes())


def lease_live(path):
    lease = read(path)
    expiry = lease["expires_at"]
    valid = (
        timestamp(expiry) > time.time()
        if isinstance(expiry, str)
        else expiry > time.time()
    )
    return valid and Path("/proc", str(lease["owner_pid"])).exists()


def native_canvas(rep, root, cutoff):
    # The control plane reads these same persisted events through its bind mount.
    # PID and lease liveness are meaningful only in the owning container namespace.
    live = {}
    for d in root.iterdir():
        state = d / "base_state.json"
        if state.is_file() and read(state).get("execution_status") in {
            "running",
            "waiting_for_confirmation",
        }:
            live["canvas:" + canonical(d.name)] = (
                lambda p=d / "owner_lease.json": lease_live(p)
            )
    with rep.lock:
        rep.live = live


def live_git(workspace, t):
    # Inspect only a workspace named by a fresh run event. Historical HEAD is unknowable.
    if not workspace or not os.path.isabs(workspace) or not 0 <= time.time() - t < 15:
        return {}
    try:
        result = subprocess.run(
            [
                "git",
                "-C",
                workspace,
                "rev-parse",
                "--show-toplevel",
                "--verify",
                "HEAD",
            ],
            capture_output=True,
            text=True,
            timeout=2,
            check=False,
        )
        lines = result.stdout.rstrip().splitlines()
        if not lines or not os.path.isabs(lines[0]):
            return {}
        root = lines[0]
        revision = lines[1] if result.returncode == 0 and len(lines) == 2 else ""
        if len(revision) not in {40, 64} or any(
            c not in "0123456789abcdef" for c in revision
        ):
            revision = "Unavailable"
        return {
            "worktree": root,
            "revision": revision,
            "git_observed_at": datetime.datetime.now(datetime.timezone.utc).isoformat(),
        }
    except (OSError, ValueError, subprocess.SubprocessError):
        return {}


def transcript_metadata(rep, node, e, state, live):
    if e.get("type") not in {"assistant", "user", "summary"}:
        return
    values = {"workspace": e.get("cwd"), "branch": e.get("gitBranch")}
    if e.get("type") == "assistant":
        model = (e.get("message") or {}).get("model")
        if model and not model.startswith("<"):
            values["model"] = model
    if e.get("type") == "summary":
        values["summary"] = e.get("summary")
    values = {k: v[:4096] for k, v in values.items() if isinstance(v, str) and v}
    previous = state.setdefault("metadata", {})
    if not e.get("timestamp"):
        return
    t = timestamp(e["timestamp"])
    if live and e.get("type") == "user" and not e.get("toolUseResult"):
        previous.pop("git_probe", None)
    if (
        live
        and values.get("workspace")
        and previous.get("git_probe") != values["workspace"]
    ):
        values.update(live_git(values["workspace"], t))
        if time.time() - t < 15:
            previous["git_probe"] = values["workspace"]
    changes = {k: v for k, v in values.items() if previous.get(k) != v}
    if changes:
        rep.emit(node, t, "metadata", str(e.get("uuid") or e["timestamp"]), **changes)
        previous.update(changes)


def canvas_session(event):
    value = event.get("value")
    if event.get("key") == "agent_state" and isinstance(value, dict):
        sid = value.get("acp_session_id")
        if isinstance(sid, str) and sid:
            return "session:" + sid


def remember_tool(pending, key, name):
    # Keep only safe names for outstanding calls; abandoned calls cannot grow the checkpoint.
    if key:
        pending[key] = name
        if len(pending) > 256:
            del pending[next(iter(pending))]


def emit_codex_tool(rep, node, sid, event):
    details = codex_results.lookup(sid.removeprefix("session:"), event)
    if details:
        rep.tool_diagnostic(node, timestamp(event["timestamp"]), event["id"], details, "codex")
    return bool(details)


def retry_codex_tools(rep, root):
    """Recheck a bounded batch, including events in otherwise unchanged conversations."""
    now = time.time()
    with rep.lock, rep.db:
        due = rep.db.execute("""
            SELECT path,node,sid,delay FROM pending_tool_results WHERE root=? AND next_attempt<=?
            ORDER BY next_attempt,path LIMIT 16""", (str(root), now)).fetchall()
        for path, node, sid, delay in due:
            try:
                event = read(Path(path))
                if event.get("title") == "wait":
                    complete = report_wait_timing(rep, node, sid, event)
                else:
                    complete = emit_codex_tool(rep, node, sid, event)
            except FileNotFoundError:
                complete = True
            if complete:
                rep.db.execute("DELETE FROM pending_tool_results WHERE path=?", (path,))
            else:
                delay = min(delay * 2, 300)
                rep.db.execute("UPDATE pending_tool_results SET delay=?,next_attempt=? WHERE path=?",
                               (delay, now + delay, path))


def track_canvas_tool(rep, node, sid, event, pending, path):
    if event.get("kind") != "ACPToolCallEvent":
        return
    key = tool_call_key(sid or node, event.get("tool_call_id"))
    cached = pending.get(key)
    if event.get("is_error"):
        details = canvas_tool(event, cached)
        if details:
            rep.tool_diagnostic(node, timestamp(event["timestamp"]), event["id"], details)
            call_id = event.get("tool_call_id")
            if (sid and event.get("tool_kind") == "execute" and isinstance(call_id, str)
                    and call_id.startswith("exec-") and not emit_codex_tool(rep, node, sid, event)):
                rep.db.execute("INSERT OR IGNORE INTO pending_tool_results VALUES(?,?,?,?,?,?)",
                               (str(path), str(path.parents[2]), node, sid, time.time() + 2, 2))
    if event.get("is_error") or event.get("status") in {"completed", "failed", "cancelled"}:
        pending.pop(key, None)
    else:
        remember_tool(pending, key, canvas_tool_name(event, cached))


def transcript_text(value, location, findings):
    if isinstance(value, list):
        value = "\n".join(b["text"] for b in value if isinstance(b, dict)
                          and b.get("type") == "text" and isinstance(b.get("text"), str))
    if not isinstance(value, str):
        return ""
    return scrub(value, location, findings)[:1800]


def failed_transcript_call(rep, node, sid, event, src, t, calls, helper_call):
    blocks = (event.get("message") or {}).get("content")
    if not isinstance(blocks, list):
        return
    failures = []
    for block in blocks:
        if not isinstance(block, dict):
            continue
        if block.get("type") == "tool_use":
            key = tool_call_key("session:" + sid, block.get("id"))
            inputs = block.get("input")
            fields = inputs if isinstance(inputs, dict) else {}
            findings = set()
            detail = tool_detail(block.get("name"), fields)
            command = fields.get("command") if detail.get("tool_label", "").lower() in {"bash", "terminal", "powershell"} else None
            summary = transcript_text(command if command is not None else detail.get("activity_summary"), "input", findings)
            remember_tool(calls, key, (detail, summary, sorted(findings), isinstance(command, str) and bool(command)))
        elif block.get("type") == "tool_result":
            key = tool_call_key("session:" + sid, block.get("tool_use_id"))
            call = calls.pop(key, ({}, "", [], False))
            if block.get("is_error"):
                failures.append((key, call, block))
    for key, (detail, summary, prior, is_command), block in failures:
        if not key:
            continue
        findings = {tuple(pair) for pair in prior}
        output = transcript_text(block.get("content"), "output", findings)
        evidence = dict(call_key=key, tool=detail.get("tool_label", ""), input=summary,
                        output=output, findings=sorted(findings), is_command=is_command)
        source = src
        ref = transcript_reference(event, sid, helper_call)
        if len(failures) > 1:
            source = src + ":failed:" + key
            ref = {"scope": "tool", "call_key": key}
            diagnostic = claude_tool(block, normalize_tool(detail.get("tool_label")), None)
            if diagnostic:
                rep.tool_diagnostic(node, t, source, diagnostic)
        with rep.source(ref or {"scope": "tool", "call_key": key}):
            rep.emit(node, t, "tool error", source, progress=t, **detail, transcript=evidence)


def track_transcript_tools(rep, node, event, src, t, pending):
    blocks = (event.get("message") or {}).get("content")
    if not isinstance(blocks, list):
        return
    errors = []
    for block in blocks:
        if not isinstance(block, dict):
            continue
        if block.get("type") == "tool_use":
            key = tool_call_key(node, block.get("id"))
            remember_tool(pending, key, normalize_tool(block.get("name")))
        elif block.get("type") == "tool_result":
            key = tool_call_key(node, block.get("tool_use_id"))
            name = pending.pop(key, None)
            if block.get("is_error"):
                errors.append((block, key, name))
    # The original reporter emitted one error row per message, even if it had
    # several failed blocks. Only attach one call's evidence to an unambiguous row.
    if len(errors) == 1:
        block, key, name = errors[0]
        result = event.get("toolUseResult") if sum(
            isinstance(b, dict) and b.get("type") == "tool_result" for b in blocks
        ) == 1 else None
        details = claude_tool(block, name, result)
        if details:
            rep.tool_diagnostic(node, t, src, details)


def canvas_diagnostic(rep, node, sid, event):
    if (
        event.get("kind") != "ConversationErrorEvent"
        or event.get("code") != "ACPPromptError"
    ):
        return
    detail = event.get("detail")
    reason = "The agent reported an error while processing the prompt."
    if isinstance(detail, str) and len(detail) <= 64:
        normalized = " ".join(detail.lower().split()).removesuffix(".")
        if normalized.removeprefix("the ") in {
            "connection closed",
            "connection is closed",
            "connection was closed",
            "connection has closed",
            "connection has been closed",
        }:
            reason = "The agent connection closed before the turn finished."
    for ident in filter(None, [node, sid]):
        rep.emit(
            ident, timestamp(event["timestamp"]), "diagnostic", event["id"],
            failure_reason=reason,
        )


def track_canvas_failure(rep, node, sid, event, context):
    """Pair adjacent error evidence and terminal status in either SDK emission order."""
    linked = canvas_session(event)
    if linked and linked != sid:
        context.clear()
        return
    if event.get("key") == "execution_status":
        if event.get("value") != "error":
            context.clear()
            return
        outcome = event["id"]
        context["outcome"] = outcome
        evidence = context.pop("evidence", None)
    elif event.get("kind") in {"ConversationErrorEvent", "MessageEvent"}:
        t = timestamp(event["timestamp"])
        details = canvas_failure(event, t)
        if not details:
            context.clear()
            return
        evidence = (event["id"], t, details)
        outcome = context.get("outcome")
        if not outcome:
            context["evidence"] = evidence
            return
    else:
        # A new user action or tool operation means the turn made progress.
        # Bookkeeping updates (stats and same-session state) can be interleaved.
        if event.get("source") == "user" or event.get("kind") in {
            "ACPToolCallEvent", "ActionEvent", "ObservationEvent"
        }:
            context.clear()
        return
    if evidence:
        source, t, details = evidence
        for ident in filter(None, [node, sid]):
            rep.failure(ident, t, outcome, source, details)


def report_wait_timing(rep, node, sid, event):
    raw = event["raw_input"]
    start = event["status"] == "in_progress"
    call = event.get("tool_call_id")
    key = tool_call_key(sid or node, call)
    if not key:
        return True
    args = {}
    if start:
        ms = raw.get("timeout_ms", raw.get("timeoutMs"))
        if type(ms) is int and 0 <= ms <= 2**53-1:
            args = {"timeout_ms": ms}
        elif sid and isinstance(call, str) and call.startswith("call_"):
            args = codex_results.wait_arguments(sid.removeprefix("session:"), call)
    t = timestamp(event["timestamp"])
    for ident in filter(None, [node, sid]):
        source = event["id"] + (":duration" if args else ":phase")
        rep.emit(ident, t, "wait timing", source, call=key, start=start,
                 related=event_id(ident, "coordination", event["id"]), **(args or {}))
    return args is not None


def record_coordination(rep, node, sid, event, path=None):
    raw = event.get("raw_input")
    if event.get("kind") != "ACPToolCallEvent" or not isinstance(raw, dict):
        return False
    phase = event.get("status")
    if phase not in {"in_progress", "completed", "failed"}:
        return False
    if event.get("title") == "wait" and isinstance(raw.get("receiverThreadIds"), list):
        targets = [v for v in raw["receiverThreadIds"] if isinstance(v, str)
                   and re.fullmatch(r"[a-zA-Z0-9._:/-]{1,128}", v)]
        if not report_wait_timing(rep, node, sid, event) and path is not None:
            rep.db.execute("INSERT OR IGNORE INTO pending_tool_results VALUES(?,?,?,?,?,?)",
                           (str(path), str(path.parents[2]), node, sid, time.time() + 2, 2))
        operation = "wait"
        target = ", ".join(targets[:8]) if targets else "any subagent update"
    elif raw.get("activityKind") in {"started", "interacted"}:
        target = raw.get("agentPath")
        if not isinstance(target, str) or not re.fullmatch(r"/[a-zA-Z0-9._/-]{1,128}", target):
            return False
        operation = raw["activityKind"]
    else:
        return False
    t = timestamp(event["timestamp"])
    for ident in filter(None, [node, sid]):
        rep.emit(ident, t, "coordination", event["id"], operation=operation,
                 target=target, phase=phase)
    return True


def canvas_reference(node, sid, event, turn, tools):
    """Keep only pointers. Pair user input and agent output within one turn."""
    ref = {"conversation_id": node[7:], "event_id": event["id"]}
    kind = event["kind"]
    if kind == "MessageEvent" and event.get("source") == "user":
        turn.clear()
        tools.clear()
        turn["input_event_id"] = event["id"]
    elif ((kind == "MessageEvent" and event.get("source") == "agent")
          or (kind == "ActionEvent" and event.get("tool_name") == "finish")):
        turn["output_event_id"] = event["id"]
    if event.get("key") == "execution_status" or kind == "MessageEvent" or event.get("tool_name") == "finish":
        ref.update(turn)
    call_key = tool_call_key(sid, event.get("tool_call_id"))
    if kind == "ObservationEvent" and isinstance(event.get("action_id"), str):
        ref["input_event_id"] = event["action_id"]
    if call_key:
        ref["call_key"] = call_key
        if kind == "ACPToolCallEvent":
            if event.get("raw_input"):
                remember_tool(tools, call_key, event["id"])
            elif call_key in tools:
                ref["input_event_id"] = tools[call_key]
            if event.get("status") in {"completed", "failed", "cancelled"}:
                tools.pop(call_key, None)
    return ref


def transcript_reference(event, sid, helper_call):
    blocks = (event.get("message") or {}).get("content")
    calls = {b.get("tool_use_id") or b.get("id") for b in blocks
             if isinstance(b, dict) and b.get("type") in {"tool_use", "tool_result"}} if isinstance(blocks, list) else set()
    call = next(iter(calls)) if len(calls) == 1 else None
    key = tool_call_key("session:" + sid, call or helper_call)
    if key:
        ref = {"call_key": key, "scope": "tool" if call else "helper"}
        fallback = tool_call_key("session:" + sid, helper_call)
        if call and fallback and fallback != key:
            ref["helper_key"] = fallback
        return ref


def helper_step(rep, event, sid, node, source, helper_call):
    ref = transcript_reference(event, sid, helper_call)
    if not ref or event.get("type") not in {"assistant", "user"} or not event.get("timestamp"):
        return
    blocks = (event.get("message") or {}).get("content")
    kinds = {b.get("type") for b in blocks if isinstance(b, dict)} if isinstance(blocks, list) else set()
    if "tool_result" in kinds:
        step = "tool result"
    elif "tool_use" in kinds:
        step = "tool action"
    elif ref["scope"] == "helper":
        step = "agent response" if event["type"] == "assistant" else "user message"
    else:
        return
    detail = {}
    if isinstance(blocks, list):
        for block in blocks:
            if not isinstance(block, dict):
                continue
            if block.get("type") == "tool_use":
                detail = tool_detail(block.get("name"), block.get("input"))
                break
            if block.get("type") == "text" and step in {"agent response", "user message"}:
                summary = excerpt(block.get("text"))
                if summary:
                    detail = {"activity_summary": summary}
                    break
    elif isinstance(blocks, str) and excerpt(blocks):
        detail["activity_summary"] = excerpt(blocks)
    with rep.source(ref):
        rep.emit(node, timestamp(event["timestamp"]), "step", source, step=step, **detail)


def canvas(rep, root, cutoff):
    retry_codex_tools(rep, root)
    profiles = {
        v["id"]: v["name"]
        for f in (root.parent.parent / "agent-profiles").glob("*.json")
        if (v := read(f)).get("id")
    }
    for d in root.iterdir():
        meta_path = d / "meta.json"
        if not meta_path.is_file():
            continue
        events = d / "events"
        meta_stat = meta_path.stat()
        event_mtime = events.stat().st_mtime_ns if events.is_dir() else 0
        signature = max(event_mtime, meta_stat.st_mtime_ns)
        expired = max(d.stat().st_mtime, signature / 1e9) < cutoff
        with rep.lock, rep.db:
            old, state = rep.checkpoint(d)
            if expired and (not state.get("last") or all(state.get(k) for k in (
                    "canvas_sources_v2", "tool_details_v1", "coordination_v2"))):
                continue
            node = "canvas:" + canonical(d.name)
            if not expired and state.get("active"):
                rep.live[node] = lambda p=d / "owner_lease.json": lease_live(p)
            link = (
                Path(os.getenv("DARKFOREST_LINKS_DIR") or state_dir() / "links").expanduser() / canonical(d.name)
            )
            if not expired and link.exists() and not state.get("delegated"):
                parent = parent_node(link.read_text())
                if parent:
                    rep.emit(
                        node,
                        link.stat().st_mtime,
                        "link",
                        "delegate-parent",
                        parent=parent,
                    )
                    state["delegated"] = True
                    rep.save(d, old, state)
            if not expired and state.get("sid") and os.getenv("DARKFOREST_HOST_SESSIONS"):
                registry = Path(os.environ["DARKFOREST_HOST_SESSIONS"])
                registry.mkdir(parents=True, exist_ok=True)
                name = state["sid"].removeprefix("session:")
                try:
                    record = registry / canonical(name)
                except ValueError:
                    record = None
                if record and not record.exists():
                    record.touch()
            paths = None
            legacy_backfill = not expired and not state.get("diagnostics_checked")
            failure_backfill = not expired and not state.get("linked_failures_v1")
            tool_backfill = not state.get("tool_details_v1")
            failure_context = state.setdefault("failure_context", {})
            if tool_backfill:
                state["pending_tools"] = {}
            pending_tools = state.setdefault("pending_tools", {})
            coordination_backfill = not state.get("coordination_v2")
            if legacy_backfill or failure_backfill or tool_backfill or coordination_backfill:
                last = state.get("last", "")
                if last:
                    paths = sorted(events.glob("event-*.json"))
                    historical_sid = None
                    for path in paths:
                        if path.name > last:
                            break
                        event = read(path)
                        if failure_backfill:
                            track_canvas_failure(rep, node, historical_sid, event, failure_context)
                        historical_sid = canvas_session(event) or historical_sid
                        if coordination_backfill:
                            record_coordination(rep, node, historical_sid, event, path)
                        if tool_backfill:
                            track_canvas_tool(rep, node, historical_sid, event, pending_tools, path)
                        if legacy_backfill:
                            canvas_diagnostic(rep, node, historical_sid, event)
                if legacy_backfill:
                    state["diagnostics_checked"] = True
                if failure_backfill:
                    state["linked_failures_v1"] = True
                state["coordination_v2"] = True
                state["tool_details_v1"] = True
                rep.save(d, old, state)
            backfill_sources = bool(state.get("last") and not state.get("canvas_sources_v2"))
            if expired and not backfill_sources:
                continue
            metadata_changed = state.get("archive_meta_mtime") != meta_stat.st_mtime_ns
            if (not backfill_sources and old == signature and state.get("canvas_metadata") and not metadata_changed
                    and state.get("stable_event_mtime") == event_mtime):
                continue
            meta = read(meta_path)
            if (meta.get("tags") or {}).get("forestexplanation") == "true":
                continue
            if metadata_changed:
                rep.emit(
                    node, meta_stat.st_mtime, "metadata", "archive:" + str(meta_stat.st_mtime_ns),
                    archived=(meta.get("tags") or {}).get("archived") == "true",
                )
                state["archive_meta_mtime"] = meta_stat.st_mtime_ns
            profile = profiles.get(
                (meta.get("launched_agent_profile") or {}).get("agent_profile_id"),
                "Canvas",
            )
            born = timestamp(meta["created_at"])
            if old == 0:
                data = dict(
                    conversation=canonical(d.name),
                    profile=profile,
                    state="idle",
                    activity="idle",
                )
                if meta.get("parent_conversation_id"):
                    data["parent"] = "canvas:" + canonical(
                        meta["parent_conversation_id"]
                    )
                if meta.get("title"):
                    data["assignment"] = meta["title"][:500]
                rep.emit(node, born, "create", "meta", **data)
            workspace = (meta.get("workspace") or {}).get("working_dir")
            base = d / "base_state.json"
            agent = (read(base).get("agent_state") or {}) if base.is_file() else {}
            model = agent.get("acp_current_model_id")
            observed = {
                k: v[:4096]
                for k, v in {"workspace": workspace, "model": model}.items()
                if isinstance(v, str) and v
            }
            if not state.get("canvas_metadata"):
                observed.update(live_git(workspace, born))
            changes = {
                k: v
                for k, v in observed.items()
                if state.get("canvas_metadata", {}).get(k) != v
            }
            if changes:
                rep.emit(
                    node,
                    meta_path.stat().st_mtime,
                    "metadata",
                    "canvas:" + str(signature) + ":" + str(model),
                    **changes,
                )
            state.setdefault("canvas_metadata", {}).update(observed)
            title = meta.get("title")
            if title and title != state.get("title"):
                rep.emit(
                    node,
                    meta_path.stat().st_mtime,
                    "link",
                    "title:" + str(meta_path.stat().st_mtime_ns),
                    assignment=title[:500],
                )
                state["title"] = title
            if paths is None:
                paths = sorted(events.glob("event-*.json"))
            if backfill_sources:
                for key in ("last", "sid", "source_turn", "failure_context", "pending_tools", "call_details", "turn_topic"):
                    state.pop(key, None)
                failure_context = state.setdefault("failure_context", {})
                pending_tools = state.setdefault("pending_tools", {})
            state["canvas_sources_v2"] = True
            for path in paths:
                if path.name <= state.get("last", ""):
                    continue
                e = read(path)
                t = timestamp(e["timestamp"])
                key = e.get("key")
                v = e.get("value")
                src = e["id"]
                sid = state.get("sid")
                reference = canvas_reference(node, sid, e, state.setdefault("source_turn", {}),
                                             state.setdefault("source_tools", {}))
                call = tool_call_key(sid or node, e.get("tool_call_id"))
                recent = state.setdefault("call_details", {})
                explicit = e.get("tool_name") or e.get("name")
                name = explicit or recent.get(call, {}).get("tool_label") or activity_tool_name(
                    None, e.get("title"), canvas_tool_name(e, pending_tools.get(call)))
                details = tool_detail(name, e.get("raw_input") or e.get("action"))
                if call:
                    details = {**recent.get(call, {}), **details}
                    if details:
                        remember_tool(recent, call, details)
                if e["kind"] == "MessageEvent":
                    blocks = (e.get("llm_message") or {}).get("content") or []
                    public = next((excerpt(b.get("text")) for b in blocks if isinstance(b, dict) and b.get("type") == "text"), "")
                    if public:
                        details["activity_summary"] = public
                        if e.get("source") == "user":
                            state["turn_topic"] = public
                with rep.source(reference):
                    track_canvas_failure(rep, node, sid, e, failure_context)
                    if linked_session := canvas_session(e):
                        sid = linked_session
                        state["sid"] = sid
                        rep.emit(sid, t, "link", src, parent=node, profile=profile)
                    elif key == "execution_status":
                        status = {
                            "idle": "idle",
                            "running": "running",
                            "waiting_for_confirmation": "waiting",
                            "paused": "paused",
                            "finished": "finished",
                            "error": "failed",
                            "stuck": "paused",
                        }.get(v)
                        if status:
                            state["active"] = status in {"running", "waiting"}
                            for ident in filter(None, [node, sid]):
                                rep.emit(
                                    ident,
                                    t,
                                    "turn" if status == "running" else "outcome",
                                    src,
                                    **({"activity_summary": state["turn_topic"]} if status == "running" and state.get("turn_topic") else {}),
                                    state=status,
                                    activity="waiting"
                                    if status == "waiting"
                                    else "idle"
                                    if status != "running"
                                    else "thinking",
                                    progress=t,
                                )
                    elif e["kind"] == "ACPToolCallEvent":
                        if not record_coordination(rep, node, sid, e, path) or e.get("is_error"):
                            label = activity(e.get("tool_kind") or "tool")
                            rep.emit(
                                node,
                                t,
                                "tool error" if e.get("is_error") else "activity",
                                src,
                                **details, activity=label,
                                progress=t,
                            )
                        track_canvas_tool(rep, node, sid, e, pending_tools, path)
                    elif e["kind"] in {"MessageEvent", "ActionEvent", "ObservationEvent"}:
                        step = {"MessageEvent": "user message" if e.get("source") == "user" else "agent response",
                                "ActionEvent": "tool action", "ObservationEvent": "tool result"}[e["kind"]]
                        rep.emit(node, t, "step", src, step=step, **details)
                    elif key == "stats" and sid:
                        for m in (v.get("usage_to_metrics") or {}).values():
                            u = m.get("accumulated_token_usage") or {}
                            if u.get("context_window"):
                                rep.emit(sid, t, "usage", src, capacity=u["context_window"])
                    canvas_diagnostic(rep, node, sid, e)
                state["last"] = path.name
            if state.get("active"):
                rep.live[node] = lambda p=d / "owner_lease.json": lease_live(p)
            else:
                rep.live.pop(node, None)
            # A terminal status and its following error can be written within one
            # filesystem clock tick, with a poll between them. Check the directory
            # again after its timestamp settles before taking the unchanged path.
            state["stable_event_mtime"] = (
                event_mtime if event_mtime <= time.time_ns() - 2_000_000_000 else None
            )
            rep.save(d, signature, state)


def pid_live(root, sid):
    for f in (root / "sessions").glob("*.json"):
        try:
            v = read(f)
            if v.get("sessionId") == sid and Path("/proc", str(v["pid"])).is_dir():
                return True
        except (ValueError, KeyError, FileNotFoundError):
            continue
    return False


def report_child_failure(rep, sid, result, src, t):
    if isinstance(result, dict) and result.get("status") == "failed" and result.get("agentId"):
        details = child_failure(result, t)
        if details:
            rep.failure("agent:" + sid + ":" + result["agentId"], t, src, src, details)


def transcript_activity(rep, event, node, source, state):
    kind = event.get("type")
    if kind not in {"assistant", "user", "api-request"} or not event.get("timestamp"):
        return
    content = (event.get("message") or {}).get("content", [])
    blocks = [{"type": "text", "text": content}] if isinstance(content, str) else content
    tag = "thinking" if kind == "api-request" else None
    detail = {}
    for block in blocks or []:
        if not isinstance(block, dict):
            continue
        typ = block.get("type")
        if typ == "text" and kind == "user":
            state["turn_topic"] = excerpt(block.get("text"))
        elif typ == "thinking":
            tag = "thinking"
        elif typ == "text" and kind == "assistant":
            tag = "writing"
            detail = {"activity_summary": excerpt(block.get("text"))}
        elif typ == "tool_use":
            tag = activity(block.get("name", ""))
            detail = tool_detail(block.get("name"), block.get("input"))
    if tag == "thinking":
        detail = {"activity_summary": state.get("turn_topic")}
    t = timestamp(event["timestamp"])
    if tag and (tag != state.get("activity") or detail.get("tool_label") and detail != state.get("last_detail")
                or t - state.get("last", 0) >= float(os.getenv("PROGRESS_SECONDS", "10"))):
        rep.emit(node, t, "activity", source, activity=tag, progress=t,
                 **{k: v for k, v in detail.items() if v})
        state.update(activity=tag, last=t, last_detail=detail)


def transcript(rep, f, sid, node, parent, root, helper_call=None):
    with rep.lock, rep.db:
        pos, state = rep.checkpoint(f)
        if state.get("live"):
            rep.live[node] = lambda: pid_live(root, sid)
        metadata_backfill = not state.get("metadata_checked")
        failure_backfill = not state.get("linked_failures_v1")
        tool_backfill = not state.get("tool_details_v1")
        if tool_backfill:
            state["pending_tools"] = {}
        pending_tools = state.setdefault("pending_tools", {})
        source_backfill = bool(helper_call and not state.get("helper_sources_v2"))
        evidence_backfill = not state.get("failure_evidence_v2")
        calls = state.setdefault("transcript_calls", {})
        activity_backfill = not state.get("activity_details_v1")
        historical_activity = {}
        if pos and (evidence_backfill or activity_backfill or metadata_backfill or failure_backfill or tool_backfill or source_backfill):
            with f.open("rb") as stream:
                while stream.tell() < pos:
                    offset = stream.tell()
                    line = stream.readline()
                    if not line:
                        break
                    e = json.loads(line)
                    if evidence_backfill and e.get("timestamp") and e.get("type") in {"user", "assistant"}:
                        failed_transcript_call(rep, node, sid, e, e.get("uuid") or str(offset),
                                               timestamp(e["timestamp"]), calls, helper_call)
                    if activity_backfill:
                        with rep.source(transcript_reference(e, sid, helper_call)):
                            transcript_activity(rep, e, node, e.get("uuid") or str(offset), historical_activity)
                    if source_backfill:
                        helper_step(rep, e, sid, node, e.get("uuid") or str(offset), helper_call)
                    if metadata_backfill:
                        transcript_metadata(rep, node, e, state, False)
                    if (failure_backfill and e.get("timestamp") and e.get("toolUseResult")
                            and e.get("type") in {"assistant", "user", "api-request"}):
                        report_child_failure(rep, sid, e["toolUseResult"],
                                             e.get("uuid") or str(offset), timestamp(e["timestamp"]))
                    if (tool_backfill and e.get("timestamp")
                            and e.get("type") in {"assistant", "user", "api-request"}):
                        track_transcript_tools(rep, node, e, e.get("uuid") or str(offset),
                                               timestamp(e["timestamp"]), pending_tools)
            state["failure_evidence_v2"] = True
            state.update(historical_activity)
            state["activity_details_v1"] = True
            state["helper_sources_v2"] = bool(helper_call)
            state["metadata_checked"] = True
            state["linked_failures_v1"] = True
            state["tool_details_v1"] = True
            rep.save(f, pos, state)
        state["metadata_checked"] = True
        state["linked_failures_v1"] = True
        state["tool_details_v1"] = True
        state["activity_details_v1"] = True
        state["failure_evidence_v2"] = True
        if f.stat().st_size == pos:
            return
        with f.open("rb") as stream:
            stream.seek(pos)
            while line := stream.readline():
                if not line.endswith(b"\n"):
                    break
                e = json.loads(line)
                with rep.source(transcript_reference(e, sid, helper_call)):
                    transcript_metadata(rep, node, e, state, True)
                    src = e.get("uuid") or str(pos)
                    if helper_call:
                        helper_step(rep, e, sid, node, src, helper_call)
                        state["helper_sources_v2"] = True
                    pos = stream.tell()
                    if not e.get("timestamp"):
                        continue
                    t = timestamp(e["timestamp"])
                    kind = e.get("type")
                    msg = e.get("message") or {}
                    blocks = msg.get("content", [])
                    if isinstance(blocks, str):
                        blocks = []
                    if kind not in {"assistant", "user", "api-request"}:
                        continue
                    failed_transcript_call(rep, node, sid, e, src, t, calls, helper_call)
                    track_transcript_tools(rep, node, e, src, t, pending_tools)
                    if not state.get("born"):
                        state["born"] = t
                        if parent:
                            details = {}
                            mf = f.with_suffix(".meta.json")
                            if mf.is_file():
                                description = read(mf).get("description")
                                if isinstance(description, str):
                                    details["assignment"] = description[:500]
                            rep.emit(
                                node,
                                t,
                                "create",
                                src,
                                parent=parent,
                                state="running",
                                progress=t,
                                **details,
                            )
                    state["live"] = True
                    transcript_activity(rep, e, node, src, state)
                    for block in blocks:
                        if not isinstance(block, dict):
                            continue
                        typ = block.get("type")
                        if typ == "tool_use":
                            if activity(block.get("name", "")) == "reading" and block.get("id"):
                                state.setdefault("reads", {})[block["id"]] = t
                            if block.get("name") in {"Agent", "Task"}:
                                rep.save(
                                    "tool:" + sid + ":" + block["id"], 0, {"parent": node}
                                )
                        if typ == "tool_result" and block.get("tool_use_id") in state.get(
                            "reads", {}
                        ):
                            begin = state["reads"].pop(block["tool_use_id"])
                            state["reading"] = state.get("reading", 0) + max(
                                0, t - max(begin, state.get("read_end", 0))
                            )
                            state["read_end"] = t
                            rep.emit(
                                node,
                                t,
                                "usage",
                                "read:" + src,
                                read_seconds=round(state["reading"], 3),
                            )
                        if typ == "tool_result" and block.get("is_error") and not tool_call_key(node, block.get("tool_use_id")):
                            rep.emit(node, t, "tool error", src, progress=t)
                    u = msg.get("usage")
                    mid = msg.get("id")
                    if u and mid:
                        counts = (
                            sum(
                                u.get(k, 0)
                                for k in [
                                    "input_tokens",
                                    "cache_read_input_tokens",
                                    "cache_creation_input_tokens",
                                ]
                            ),
                            u.get("output_tokens", 0),
                        )
                        old = (
                            state.get("counts", [0, 0])
                            if state.get("mid") == mid
                            else [0, 0]
                        )
                        for i, k in enumerate(["input", "output"]):
                            state[k] = state.get(k, 0) + counts[i] - old[i]
                        state.update(mid=mid, counts=counts)
                        rep.emit(
                            node,
                            t,
                            "usage",
                            src,
                            input=state["input"],
                            output=state["output"],
                        )
                    result = e.get("toolUseResult")
                    if (
                        isinstance(result, dict)
                        and result.get("agentId")
                        and result.get("status") in {"completed", "failed"}
                    ):
                        child = "agent:" + sid + ":" + result["agentId"]
                        rep.emit(
                            child,
                            t,
                            "outcome",
                            src,
                            state="finished"
                            if result["status"] == "completed"
                            else "failed",
                            activity="idle",
                            progress=t,
                        )
                        report_child_failure(rep, sid, result, src, t)
                        rep.save("ended:" + child, 0, {"time": t})
                        rep.live.pop(child, None)
        rep.save(f, pos, state)
        if not rep.checkpoint("ended:" + node)[1]:
            rep.live[node] = lambda: pid_live(root, sid)


def claude(rep, root, cutoff):
    directory = os.getenv("DARKFOREST_ONLY_SESSIONS")
    allowed = {p.name for p in Path(directory).glob("*")} if directory else None
    for project in (root / "projects").glob("*"):
        if not project.is_dir():
            continue
        for f in project.glob("*.jsonl"):
            if (
                allowed is not None and f.stem not in allowed
            ) or f.stat().st_mtime < cutoff:
                continue
            sid = f.stem
            try:
                canonical(sid)
            except ValueError:
                continue
            session = "session:" + sid
            transcript(rep, f, sid, session, None, root)
            sub = f.with_suffix("") / "subagents"
            for child in sorted(sub.rglob("agent-*.jsonl")):
                meta = child.with_suffix(".meta.json")
                v = read(meta) if meta.is_file() else {}
                with rep.lock:
                    _, link = rep.checkpoint(
                        "tool:" + sid + ":" + v.get("toolUseId", "")
                    )
                target = link.get("parent")
                if not target and v.get("spawnDepth", 1) > 1:
                    continue
                node = "agent:" + sid + ":" + child.stem[6:]
                transcript(rep, child, sid, node, target or session, root, v.get("toolUseId"))
                with rep.lock:
                    if (
                        v.get("finished") is True
                        and not rep.checkpoint("ended:" + node)[1]
                    ):
                        t = meta.stat().st_mtime
                        with rep.db, rep.source(transcript_reference({}, sid, v.get("toolUseId"))):
                            rep.emit(
                                node,
                                t,
                                "outcome",
                                "finished-meta",
                                state="finished",
                                activity="idle",
                                progress=t,
                            )
                            rep.save("ended:" + node, 0, {"time": t})
                    if rep.checkpoint("ended:" + node)[1]:
                        rep.live.pop(node, None)


def main():
    modes = {"canvas": canvas, "claude": claude, "native-canvas": native_canvas}
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mode", choices=modes, required=True)
    parser.add_argument("--root", required=True, type=Path, help="conversation or transcript directory")
    parser.add_argument("--data", type=Path, default=os.getenv("DARKFOREST_OBSERVER_DATA"), help="observer state directory")
    parser.add_argument("--url", default=ingest_url(), help="dashboard ingest URL")
    parser.add_argument("--key", default=os.getenv("DARKFOREST_INGEST_KEY_FILE"), help="ingest key file")
    parser.add_argument("--since", default=None, type=float, help="earliest modification time (Unix seconds; default: startup)")
    args = parser.parse_args()
    if not args.key:
        parser.error("provide --key or set DARKFOREST_INGEST_KEY_FILE")
    root = args.root.expanduser()
    if not root.is_dir():
        parser.error("--root must be an existing directory")
    data = (args.data or state_dir() / args.mode).expanduser()
    data.mkdir(mode=0o700, parents=True, exist_ok=True)
    lock = (data / "observer.lock").open("a")
    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    rep = Reporter(data / "queue.sqlite", args.url, args.key)
    rep.start()
    observe = modes[args.mode]
    cutoff = args.since if args.since is not None else time.time()
    while True:
        try:
            observe(rep, root, cutoff)
        except (ValueError, KeyError, FileNotFoundError, OSError) as exc:
            print("Observation retry", type(exc).__name__, flush=True)
        time.sleep(2)


if __name__ == "__main__":
    main()
