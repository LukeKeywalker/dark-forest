"""Resolve Canvas's terminal references against this host's Codex ACP rollouts."""

import json
import os
import time
from collections import OrderedDict
from pathlib import Path
from uuid import UUID

from darkforest.events.tool_details import codex_tool


class CodexToolResults:
    def __init__(self, home=None):
        self.home = Path(home or os.environ.get("CODEX_HOME") or Path.home() / ".codex").expanduser()
        self.sessions = OrderedDict()

    def lookup(self, sid, event):
        call = event.get("tool_call_id")
        if not isinstance(call, str) or not call.startswith("exec-"):
            return None
        return self._lookup(sid, call, "errors")

    def wait_arguments(self, sid, call):
        if not isinstance(call, str) or not call.startswith("call_"):
            return None
        return self._lookup(sid, call, "waits")

    def _lookup(self, sid, call, collection):
        if not isinstance(sid, str):
            return None
        try:
            if str(UUID(sid)) != sid:
                return None
        except ValueError:
            return None
        if sid not in self.sessions:
            if len(self.sessions) >= 32:
                self.sessions.popitem(last=False)
            self.sessions[sid] = {"path": None, "retry": 0}
        self.sessions.move_to_end(sid)
        entry = self.sessions[sid]
        now = time.monotonic()
        try:
            if entry["path"] is None:
                if now < entry["retry"]:
                    return None
                entry["retry"] = now + 10
                pattern = "rollout-*-" + sid + ".jsonl"
                entry["path"] = next((self.home / "sessions").glob("*/*/*/" + pattern), None)
                if entry["path"] is None:
                    entry["path"] = next((self.home / "archived_sessions").glob(pattern), None)
                if entry["path"] is None:
                    return None

            info = entry["path"].stat()
            version = (info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns)
            if entry.get("version") == version:
                return entry[collection].get(call)
            with entry["path"].open("rb") as stream:
                info = os.fstat(stream.fileno())
                version = (info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns)
                prev = entry.get("version")
                if not prev or prev[:2] != version[:2] or info.st_size <= prev[2]:
                    entry.update(offset=0, errors={}, waits={})
                offset = entry["offset"]
                stream.seek(offset)
                # Stop at a snapshot of EOF so a partial append is retried next poll.
                while offset < info.st_size:
                    line = stream.readline(info.st_size - offset)
                    if not line.endswith(b"\n"):
                        break
                    if b'"CommandExecution"' in line and b'"item_completed"' in line:
                        self._record(sid, line, entry["errors"])
                    elif b'"wait_agent"' in line and b'"function_call"' in line:
                        self._record_wait(line, entry["waits"])
                    offset += len(line)
                entry["offset"] = offset
                entry["version"] = version
        except OSError:
            # Rotation, profile storage permissions, or a temporarily missing file
            # must leave Canvas observation and the original tool error available.
            entry["path"] = None
            entry["retry"] = now + 10
            return None
        return entry[collection].get(call)

    @staticmethod
    def _record_wait(line, waits):
        try:
            row = json.loads(line)
            call = row["payload"]
            if (row.get("type") != "response_item" or call.get("type") != "function_call"
                    or call.get("name") != "wait_agent" or not isinstance(call.get("call_id"), str)):
                return
            args = json.loads(call["arguments"])
            ms = args.get("timeout_ms")
        except (ValueError, KeyError, TypeError, AttributeError, RecursionError):
            return
        waits[call["call_id"]] = {"timeout_ms": ms} if type(ms) is int and 0 <= ms <= 2**53-1 else {}

    @staticmethod
    def _record(sid, line, errors):
        try:
            record = json.loads(line)
        except (ValueError, RecursionError):
            return
        if not isinstance(record, dict) or record.get("type") != "event_msg":
            return
        event = record.get("payload")
        if not isinstance(event, dict) or event.get("type") != "item_completed" or event.get("thread_id") != sid:
            return
        item = event.get("item")
        if isinstance(item, dict) and isinstance(item.get("id"), str):
            details = codex_tool(item)
            if details:
                errors[item["id"]] = details
