"""Carry the calling Claude agent through the Canvas delegate request."""

import json
import os
from pathlib import Path
import re
import shlex
import sys
import tempfile
from uuid import UUID


def parent_node(value):
    """Read current node IDs and legacy session-only UUID link files."""
    if not isinstance(value, str):
        return None
    parts = value.strip().split(":")
    try:
        if len(parts) == 1:
            return "session:" + str(UUID(parts[0]))
        if len(parts) == 2 and parts[0] == "session":
            return "session:" + str(UUID(parts[1]))
        if len(parts) == 3 and parts[0] == "agent" and re.fullmatch(r"[A-Za-z0-9._-]{1,140}", parts[2]):
            return "agent:" + str(UUID(parts[1])) + ":" + parts[2]
    except ValueError:
        pass
    return None


def session_id():
    runtime = parent_node(os.getenv("CLAUDE_CODE_SESSION_ID"))
    if runtime and runtime.startswith("session:"):
        return runtime[8:]
    pid = os.getpid()
    ancestors = []
    while pid > 1 and pid not in ancestors:
        ancestors.append(pid)
        try:
            pid = int(Path("/proc", str(pid), "stat").read_text().rsplit(")", 1)[1].split()[1])
        except (OSError, ValueError, IndexError):
            break
    sessions = {}
    for path in (Path.home() / ".claude/sessions").glob("*.json"):
        try:
            info = json.loads(path.read_bytes())
            sessions[info["pid"]] = str(UUID(info["sessionId"]))
        except (ValueError, KeyError, OSError):
            continue
    return next((sessions[pid] for pid in ancestors if pid in sessions), None)


def parent_session():
    sid = session_id()
    caller = parent_node(os.getenv("DARKFOREST_CALLER"))
    if sid and caller and caller.startswith("agent:" + sid + ":"):
        return caller
    return "session:" + sid if sid else None


def bash_hook(event):
    if event.get("tool_name") != "Bash" or not event.get("agent_id"):
        return None
    caller = parent_node(f"agent:{event.get('session_id')}:{event['agent_id']}")
    if not caller:
        return None
    tool_input = event["tool_input"]
    # Set the context for this shell invocation, including scripts it calls.
    command = "export DARKFOREST_CALLER=" + shlex.quote(caller) + "\n" + tool_input["command"]
    return {"hookSpecificOutput": {"hookEventName": "PreToolUse",
                                   "updatedInput": {**tool_input, "command": command}}}


def install_hook():
    path = Path.home() / ".claude/settings.json"
    settings = json.loads(path.read_text()) if path.exists() else {}
    groups = settings.setdefault("hooks", {}).setdefault("PreToolUse", [])
    entry = {"matcher": "Bash", "hooks": [{"type": "command",
             "command": "python3 " + shlex.quote(str(Path(__file__).resolve())) + " hook"}]}
    if entry in groups:
        return
    groups.append(entry)
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(mode="w", dir=path.parent, delete=False) as tmp:
        json.dump(settings, tmp, indent=2, ensure_ascii=False)
        tmp.write("\n")
    if path.exists():
        os.chmod(tmp.name, path.stat().st_mode & 0o777)
    os.replace(tmp.name, path)


if __name__ == "__main__":
    if sys.argv[1:] == ["install-hook"]:
        install_hook()
    elif sys.argv[1:] == ["hook"]:
        result = bash_hook(json.load(sys.stdin))
        if result:
            print(json.dumps(result))
