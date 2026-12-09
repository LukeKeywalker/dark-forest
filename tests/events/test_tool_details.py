import json
import unittest

from darkforest.events.tool_details import (TOOL_NAMES, TOOL_REASONS, acp_tool, acp_tool_name, canvas_tool,
                          canvas_tool_name, claude_tool, codex_tool, normalize_tool)

PRIVATE = "customer-private-marker"


class ToolDetailsTest(unittest.TestCase):
    def test_exact_name_or_generic_kind(self):
        self.assertEqual(acp_tool_name({"kind": "execute", "_meta": {"claudeCode": {"toolName": "Bash"}}}), "Bash")
        self.assertEqual(canvas_tool_name({"title": PRIVATE, "tool_kind": "execute"}, "Bash"), "Bash")
        self.assertEqual(canvas_tool_name({"title": "Bash", "tool_kind": "execute"}, "Terminal"), "Bash")
        self.assertEqual(canvas_tool_name({"title": "cat /" + PRIVATE, "tool_kind": "execute"}), "Terminal")
        self.assertEqual(normalize_tool("mcp__privatehost__secretworkspace"), "MCP tool")
        self.assertEqual(normalize_tool("mcp arbitrary"), "Unknown tool")
        self.assertEqual(normalize_tool(kind=["execute"]), "Unknown tool")

    def test_canvas_terminal_reference_provides_no_exit_or_command_name(self):
        for extra in [{"is_error": True}, {"status": "failed"}]:
            event = {"kind": "ACPToolCallEvent", "title": PRIVATE, "tool_kind": "execute",
                     "raw_input": {"command": PRIVATE, "exit_code": 19, "tool_name": "Bash"},
                     "content": [{"type": "terminal", "terminal_id": PRIVATE, "field_meta": {"text": PRIVATE}}],
                     **extra}
            self.assertEqual(canvas_tool(event), {"tool_name": "Terminal"})
            self.assertEqual(canvas_tool(event, "Bash"), {"tool_name": "Bash"})
        self.assertIsNone(canvas_tool({**event, "is_error": False, "status": "completed"}))

    def test_codex_known_wildcard_and_unexplained_exit(self):
        item = {"type": "CommandExecution", "status": "failed", "id": PRIVATE,
                "command": ["zsh", "-lc", "cat " + PRIVATE]}
        for prefix in ("zsh:1:", "/bin/zsh:", "zsh: line 2:"):
            first = {**item, "exit_code": 1, "aggregated_output": prefix + " no matches found: /" + PRIVATE + "/*.log"}
            self.assertEqual(codex_tool(first), {"tool_name": "Terminal", "exit_code": 1,
                             "tool_reason": "The shell wildcard matched no files."})
        for output in ("", "Rows from " + PRIVATE, "Exit code 99: " + PRIVATE,
                       "Reading a file named no matches found: example"):
            self.assertEqual(codex_tool({**item, "exit_code": 2, "aggregated_output": output}),
                             {"tool_name": "Terminal", "exit_code": 2})
        self.assertIsNone(codex_tool({**item, "status": "completed", "exit_code": 2}))
        self.assertIsNone(codex_tool({**item, "type": "ToolUse", "exit_code": 1}))

    def test_stderr_redirection_belongs_to_the_actual_last_command(self):
        item = {"type": "CommandExecution", "status": "failed", "exit_code": 2, "aggregated_output": "ordinary output"}
        for script in ("ls /private/path 2>/dev/null", "pwd; ls -la *.tmp 2> /dev/null",
                       "echo 'other output'\n/bin/ls '/path with space' 2>/dev/null\n"):
            value = codex_tool({**item, "command": ["/bin/zsh", "-lc", script]})
            self.assertEqual(value["tool_reason"], "The final command redirected its error output to /dev/null.")
        for script in ("ls /private/path 2>/dev/null; false", "echo 'ls /x 2>/dev/null'",
                       "ls /x '2>/dev/null'", "ls /x 2 >/dev/null", "ls /x # 2>/dev/null",
                       "echo sample; false # ls x 2>/dev/null", "ls /x 1>/dev/null",
                       "printf '%s' 'ls' 'x' 2>/dev/null", "false && ls /x 2>/dev/null"):
            self.assertNotIn("tool_reason", codex_tool({**item, "command": ["zsh", "-c", script]}))

    def test_claude_text_exit_and_first_tool_diagnostic(self):
        block = {"type": "tool_result", "is_error": True, "content": [
            {"type": "text", "text": "Exit code 7\nzsh:1: command not found: " + PRIVATE}]}
        result = claude_tool(block, "Bash")
        self.assertEqual(result, {"tool_name": "Bash", "exit_code": 7, "tool_reason": "The command was not found."})
        block["content"] = "Exit code 2\n" + PRIVATE
        self.assertEqual(claude_tool(block, "Bash", {"stdout": "Permission denied."}),
                         {"tool_name": "Bash", "exit_code": 2})
        self.assertIsNone(claude_tool({**block, "is_error": False}, "Bash"))
        self.assertIsNone(claude_tool({**block, "type": "tool_use"}, "Bash"))

    def test_claude_structured_reason_and_metadata(self):
        block = {"type": "tool_result", "is_error": True, "content": PRIVATE}
        for data, reason in [
            ({"interrupted": True}, "The tool was interrupted."),
            ({"error": {"code": "ETIMEDOUT"}}, "The tool timed out."),
            ({"error": {"errorCode": "EACCES", "message": PRIVATE}}, "Permission denied."),
            ({"stderr": "FileNotFoundError: [Errno 2] No such file or directory: " + PRIVATE}, "The file was not found."),
        ]:
            with self.subTest(data=data):
                self.assertEqual(claude_tool(block, "Read", data), {"tool_name": "Read", "tool_reason": reason})
        self.assertEqual(claude_tool({**block, "content": "<tool_use_error>File does not exist. " + PRIVATE + "</tool_use_error>"}, "Read"),
                         {"tool_name": "Read", "tool_reason": "The file was not found."})

    def test_acp_result_prefers_reported_code_over_adapter_fallback(self):
        update = {"sessionUpdate": "tool_call_update", "status": "failed",
                  "_meta": {"claudeCode": {"toolName": "Bash"}, "terminal_exit": {"exit_code": 1}},
                  "rawOutput": "Exit code 127\n" + PRIVATE}
        self.assertEqual(acp_tool(update), {"tool_name": "Bash", "exit_code": 127})
        del update["rawOutput"]
        self.assertEqual(acp_tool(update), {"tool_name": "Bash", "exit_code": 1})
        self.assertIsNone(acp_tool({**update, "status": "in_progress"}))
        self.assertIsNone(acp_tool({**update, "sessionUpdate": []}))

    def test_privacy_exit_bounds_and_canvas_non_acp(self):
        event = {"kind": "ACPToolCallEvent", "status": "failed", "tool_name": PRIVATE, "title": PRIVATE}
        for code in (True, 256, -256, 1.0, "2", []):
            value = canvas_tool({**event, "raw_output": {"stdout": "Exit code 2", "exit_code": code}})
            self.assertEqual(value, {"tool_name": "Unknown tool"})
        for code in (-255, 0, 255):
            self.assertEqual(canvas_tool({**event, "raw_output": {"exit_code": code}}),
                             {"tool_name": "Unknown tool", "exit_code": code})
        result = canvas_tool({"kind": "AgentErrorEvent", "tool_name": "file_editor",
                              "error": "PermissionError: [Errno 13] Permission denied: " + PRIVATE})
        self.assertEqual(result, {"tool_name": "File editor", "tool_reason": "Permission denied."})
        self.assertNotIn(PRIVATE, json.dumps(result))
        self.assertIn(result["tool_name"], TOOL_NAMES)
        self.assertIn(result["tool_reason"], TOOL_REASONS)
        self.assertEqual(canvas_tool({"kind": "ObservationEvent", "tool_name": "terminal", "observation": {
            "is_error": True, "exit_code": 2, "content": [{"type": "text", "text": PRIVATE}]}}),
            {"tool_name": "Terminal", "exit_code": 2})


if __name__ == "__main__":
    unittest.main()
