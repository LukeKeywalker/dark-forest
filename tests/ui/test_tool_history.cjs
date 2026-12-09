const assert = require("node:assert/strict");
const {test} = require("node:test");
const {eventDescription: description} = require("../../darkforest/web/static/js/history-events.js");

test("a tool error shows the affected tool, available reason and exit code", () => {
  assert.equal(description("tool error", {tool_name: "Bash", tool_reason: "Permission denied.",
    exit_code: 126}), "Bash failed · Permission denied. · Exit code 126");
  assert.equal(description("tool error", {tool_name: "Bash", exit_code: 3}), "Bash failed · Exit code 3");
  assert.equal(description("tool error", {tool_name: "Terminal", tool_reason: "The command returned a nonzero exit code.",
    exit_code: 1}), "Terminal failed · Exit code 1");
  assert.equal(description("tool error", {tool_name: "Read"}), "Read failed");
  assert.equal(description("tool error", {tool_name: "Unknown tool", tool_reason: "The tool timed out."}),
    "Tool reported an error · The tool timed out.");
  assert.equal(description("tool error", {}), "Tool reported an error");
});
