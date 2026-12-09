import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
from uuid import uuid4

from darkforest.events.delegate_parent import bash_hook, install_hook, parent_node


class DelegateParentTests(unittest.TestCase):
    def test_independent_shell_calls_from_one_session(self):
        sid = str(uuid4())
        code = "from darkforest.events.delegate_parent import parent_session; print(parent_session())"
        probe = [sys.executable, "-c", code]
        import shlex
        event = {"session_id": sid, "tool_name": "Bash",
                 "tool_input": {"command": shlex.join(probe), "timeout": 5000}}
        processes = []
        for agent in ("first", None, "second"):
            result = bash_hook(dict(event, agent_id=agent))
            tool = result["hookSpecificOutput"]["updatedInput"] if agent else event["tool_input"]
            self.assertEqual(tool["timeout"], 5000)
            env = dict(os.environ, CLAUDE_CODE_SESSION_ID=sid)
            env.pop("DARKFOREST_CALLER", None)
            processes.append(subprocess.Popen(["bash", "-c", tool["command"]], env=env,
                             cwd=Path(__file__).resolve().parents[2], stdout=subprocess.PIPE, text=True))
        for agent, proc in zip(("first", None, "second"), processes):
            output, _ = proc.communicate()
            self.assertEqual(proc.returncode, 0)
            expected = f"agent:{sid}:{agent}" if agent else "session:" + sid
            self.assertEqual(output.strip(), expected)
            self.assertEqual(parent_node(output), expected)

    def test_hook_install_preserves_other_hooks(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, {"HOME": tmp}):
            config = Path(tmp) / ".claude/settings.json"
            config.parent.mkdir()
            existing = {"matcher": "Read", "hooks": []}
            config.write_text(json.dumps({"hooks": {"PreToolUse": [existing]}}))
            install_hook()
            install_hook()
            groups = json.loads(config.read_text())["hooks"]["PreToolUse"]
            self.assertEqual(len(groups), 2)
            self.assertEqual(groups[0], existing)

    def test_legacy_and_invalid_links(self):
        sid = str(uuid4())
        self.assertEqual(parent_node(sid), "session:" + sid)
        self.assertIsNone(parent_node("agent:" + sid + ":bad/agent"))
        self.assertIsNone(parent_node(None))
