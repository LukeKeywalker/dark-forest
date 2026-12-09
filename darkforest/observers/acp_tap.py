"""Forward ACP stdio unchanged and record allowlisted run signals."""

import argparse
import json
import os
from pathlib import Path
import sqlite3
import signal
import subprocess
import sys
import threading
import time
import uuid
from darkforest.events.failure_details import REASONS, acp_failure
from darkforest.events.history_detail import activity_tool_name, excerpt, tool_detail
from darkforest.observers.observe import activity, remember_tool
from darkforest.observers.reporter import Reporter, ingest_url, state_dir, tool_call_key
from darkforest.events.tool_details import acp_tool, acp_tool_name


class Tap:
    def __init__(self, reporter, child):
        self.rep = reporter
        self.child = child
        self.prompts = {}
        self.topics = {}
        self.permissions = {}
        self.active = set()
        self.last = {}
        self.chunk_time = {}
        self.pending_tools = {}
        self.call_details = {}
        self.seq = 0
        self.run_id = uuid.uuid4().hex

    def emit(self, sid, kind, *, call_key=None, **data):
        t = time.time()
        self.seq += 1
        if data.get("progress") is True:
            data["progress"] = t
        source = self.run_id + "-" + str(self.seq)
        with self.rep.source({"scope": "tool", "call_key": call_key} if call_key else None):
            self.rep.emit("session:" + sid, t, kind, source, **data)
        return source, t

    def outcome(self, sid, failed, *, error=None, exit_code=None):
        source, t = self.emit(sid, "outcome", state="failed" if failed else "finished",
                              activity="idle", progress=True)
        if failed:
            if exit_code is None:
                details = acp_failure(error, t)
            else:
                code = "process_terminated" if exit_code < 0 else "process_exit"
                details = {"failure_code": code, "failure_reason": REASONS[code]}
            if details:
                self.rep.failure("session:" + sid, t, source, source, details)

    def signal(self, inbound, m):
        method = m.get("method")
        p = m.get("params") or {}
        sid = p.get("sessionId")
        key = m.get("id")
        if inbound and method == "session/prompt" and sid:
            self.prompts[key] = sid
            self.active.add(sid)
            self.rep.live["session:" + sid] = lambda: self.child.poll() is None
            prompt = p.get("prompt") or []
            topic = next((excerpt(b.get("text")) for b in prompt if isinstance(b, dict) and b.get("type") == "text"), "")
            self.topics[sid] = topic
            self.emit(sid, "turn", **({"activity_summary": topic} if topic else {}), state="running", activity="thinking", progress=True)
        elif not inbound and not method and key in self.prompts:
            sid = self.prompts.pop(key)
            self.topics.pop(sid, None)
            self.active.discard(sid)
            self.rep.live.pop("session:" + sid, None)
            self.outcome(sid, "error" in m, error=m.get("error"))
        elif not inbound and method == "session/request_permission" and sid:
            call = p.get("toolCall") or {}
            call_key = tool_call_key("session:" + sid, call.get("toolCallId"))
            name = activity_tool_name(call.get("name") or call.get("toolName"), call.get("title"), acp_tool_name(call))
            detail = {**self.call_details.get(call_key, {}), **tool_detail(name, call.get("rawInput"))}
            if detail:
                remember_tool(self.call_details, call_key, detail)
            self.permissions[key] = sid, call_key, detail
            self.emit(
                sid, "activity", state="waiting", activity="waiting", progress=True, call_key=call_key
            )
        elif inbound and not method and key in self.permissions:
            sid, call_key, detail = self.permissions.pop(key)
            self.emit(sid, "activity", state="running", activity="tool", progress=True, call_key=call_key, **detail)
        elif not inbound and method == "session/update" and sid:
            u = p.get("update") or {}
            typ = u.get("sessionUpdate")
            if typ == "usage_update" and all(
                isinstance(u.get(k), int) for k in ["size", "used"]
            ):
                self.emit(sid, "usage", capacity=u["size"], used=u["used"])
            if sid not in self.active:
                return
            tag = {
                "agent_message_chunk": "writing",
                "agent_thought_chunk": "thinking",
            }.get(typ)
            detail = {}
            call_key = None
            if tag:
                summary = self.topics.get(sid) if tag == "thinking" else excerpt((u.get("content") or {}).get("text"))
                if summary:
                    detail["activity_summary"] = summary
            if typ in {"tool_call", "tool_call_update"}:
                tag = activity(u.get("kind") or "tool")
                call_key = tool_call_key("session:" + sid, u.get("toolCallId"))
                cached = self.pending_tools.get(call_key)
                name = activity_tool_name(u.get("name") or u.get("toolName") or (u.get("_meta") or {}).get("claudeCode", {}).get("toolName"),
                                          u.get("title"), acp_tool_name(u, cached))
                detail = dict(self.call_details.get(call_key, {}))
                explicit = u.get("name") or u.get("toolName") or (u.get("_meta") or {}).get("claudeCode", {}).get("toolName")
                detail.update(tool_detail(explicit or detail.get("tool_label") or name, u.get("rawInput")))
                if "activity_summary" not in detail:
                    for location in u.get("locations") or []:
                        if isinstance(location, dict) and excerpt(location.get("path")):
                            detail["activity_summary"] = excerpt(location["path"])
                            break
                if u.get("status") == "failed":
                    source, t = self.emit(sid, "tool error", progress=True, call_key=call_key, **detail)
                    details = acp_tool(u, cached)
                    if details:
                        self.rep.tool_diagnostic("session:" + sid, t, source, details)
                remember_tool(self.pending_tools, call_key, acp_tool_name(u, cached))
                if detail:
                    remember_tool(self.call_details, call_key, detail)
            if tag:
                when = time.monotonic()
                interval = float(os.getenv("PROGRESS_SECONDS", "10"))
                if typ in {"agent_message_chunk", "agent_thought_chunk"}:
                    if when - self.chunk_time.get(sid, 0) < interval:
                        return
                    self.chunk_time[sid] = when
                prev, at = self.last.get(sid, (None, 0))
                if prev != (tag, detail, call_key) or time.monotonic() - at >= float(
                    os.getenv("PROGRESS_SECONDS", "10")
                ):
                    self.emit(sid, "activity", activity=tag, progress=True, call_key=call_key, **detail)
                    self.last[sid] = ((tag, detail, call_key), time.monotonic())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", nargs=argparse.REMAINDER, help="ACP executable and its arguments")
    args = parser.parse_args()
    command = args.command[1:] if args.command[:1] == ["--"] else args.command
    if not command:
        parser.error("provide an ACP executable")
    key = os.getenv("DARKFOREST_INGEST_KEY_FILE")
    if not key:
        print("DarkForest reporting disabled: DARKFOREST_INGEST_KEY_FILE is unset.", file=sys.stderr)
        os.execvp(command[0], command)
    data = Path(os.getenv("DARKFOREST_OBSERVER_DATA") or state_dir() / "acp").expanduser()
    try:
        data.mkdir(mode=0o700, parents=True, exist_ok=True)
        rep = Reporter(data / "queue.sqlite", ingest_url(), key)
    except (OSError, sqlite3.Error):
        print("DarkForest reporting disabled: could not open the outbox or ingest key.", file=sys.stderr)
        os.execvp(command[0], command)
    child = subprocess.Popen(
        command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, bufsize=-1
    )
    tap = Tap(rep, child)
    rep.start()
    for sig in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP):
        signal.signal(sig, lambda s, _: child.send_signal(s))

    def copy(src, dst, inbound):
        try:
            for line in src:
                try:
                    obj = json.loads(line)
                    if isinstance(obj, dict):
                        with rep.lock, rep.db:
                            params = obj.get("params") or {}
                            update = params.get("update") or {}
                            call = tool_call_key("session:" + str(params.get("sessionId")), update.get("toolCallId"))
                            with rep.source({"call_key": call, "scope": "tool"} if call else None):
                                tap.signal(inbound, obj)
                except Exception:
                    pass  # Observability must never interrupt the protocol.
                dst.write(line)
                dst.flush()
        except (BrokenPipeError, OSError):
            pass
        finally:
            if inbound:
                dst.close()

    threading.Thread(
        target=copy, args=(os.fdopen(os.dup(0), "rb"), child.stdin, True), daemon=True
    ).start()
    copy(child.stdout, sys.stdout.buffer, False)
    rc = child.wait()
    with rep.lock, rep.db:
        for sid in tap.active:
            tap.outcome(sid, True, exit_code=rc)
    return rc if rc >= 0 else 128 - rc


if __name__ == "__main__":
    sys.exit(main())
