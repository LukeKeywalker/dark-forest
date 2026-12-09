const assert = require("node:assert/strict");
const {test} = require("node:test");
const {eventDescription, investigationEvents, investigationNotes, resetDate} =
  require("../../darkforest/web/static/js/history-events.js");

const row = (time, kind, event) => [time, kind, event];
const turn = row(1796250689.5, "turn", { state: "running", activity: "thinking" });
const firstFailure = row(1796250697.8, "outcome", { state: "failed", activity: "idle" });
const reason = "The agent connection closed before the turn finished.";
const diagnostic = row(1796250748.804, "diagnostic", { failure_reason: reason });
const latestFailure = row(1796250748.811, "outcome", { state: "failed", activity: "idle" });
const phase = row(1796250691, "activity", { activity: "tool" });
const toolError = row(1796250692, "tool error", { activity: "tool" });
const failedHistory = [latestFailure, diagnostic, firstFailure, toolError, phase, turn];

test("the latest failure can use a diagnostic from a turn with repeated failed outcomes", () => {
  const result = investigationEvents(failedHistory);
  assert.equal(result.failure, latestFailure);
  assert.equal(result.diagnostic, diagnostic);
  assert.equal(result.activity, phase);
  assert.equal(result.toolErrors.length, 1);
  assert.equal(result.toolErrors[0], toolError);
});

test("late finished and idle summaries preserve the confirmed failure", () => {
  const idle = row(1796250750, "outcome", { state: "idle" });
  const finished = row(1796250749, "outcome", { state: "finished" });
  assert.equal(investigationEvents([idle, finished, ...failedHistory]).failure, latestFailure);
  assert.equal(investigationEvents([idle, finished, ...failedHistory]).diagnostic, diagnostic);
});

test("a later duplicate failure can use a diagnostic that precedes the first failure", () => {
  const early = row(1796250697.79, "diagnostic", { failure_reason: reason });
  const result = investigationEvents([latestFailure, firstFailure, early, phase, turn]);
  assert.equal(result.failure, latestFailure);
  assert.equal(result.diagnostic, early);
});

test("a tool error supplies no reason when a failed turn has no diagnostic", () => {
  const result = investigationEvents([firstFailure, toolError, phase, turn]);
  assert.equal(result.failure, firstFailure);
  assert.equal(result.diagnostic, undefined);
  assert.equal(result.toolErrors[0], toolError);
});

test("a successful retry supersedes the older failed turn", () => {
  const retry = row(1796250750, "turn", { state: "running", activity: "thinking" });
  const done = row(1796250751, "outcome", { state: "finished" });
  assert.equal(investigationEvents([done, retry, ...failedHistory]).failure, undefined);
});

test("a failed retry uses only its own diagnostics and nearby tool errors", () => {
  const retry = row(1796250750, "turn", { state: "running", activity: "thinking" });
  const failed = row(1796250751, "outcome", { state: "failed" });
  const result = investigationEvents([failed, retry, ...failedHistory]);
  assert.equal(result.failure, failed);
  assert.equal(result.diagnostic, undefined);
  assert.equal(result.toolErrors.length, 0);
  const skew = row(1796250751.01, "diagnostic", { failure_reason: reason });
  const unrelated = row(1796250760, "diagnostic", { failure_reason: "Later diagnostic" });
  assert.equal(investigationEvents([unrelated, skew, failed, retry, ...failedHistory]).diagnostic, skew);
});

test("the selected failed outcome's exact cause overrides a generic diagnostic", () => {
  const bound = row(latestFailure[0], "outcome", {state: "failed", failure_code: "timeout",
    failure_reason: "The request timed out."});
  assert.equal(investigationEvents([bound, diagnostic, ...failedHistory.slice(2)]).diagnostic, bound);
});

test("an earlier diagnosed failure is context only within the same turn", () => {
  const bound = row(firstFailure[0], "outcome", {state: "failed", failure_code: "five_hour_limit",
    failure_reason: "The provider’s five-hour usage limit was reached."});
  const sameTurn = investigationEvents([latestFailure, bound, turn]);
  assert.equal(sameTurn.diagnostic, undefined);
  assert.equal(sameTurn.relatedFailure, bound);
  const retry = row(firstFailure[0] + 1, "turn", {state: "running"});
  assert.equal(investigationEvents([latestFailure, retry, bound, turn]).relatedFailure, undefined);
  assert.equal(investigationEvents([latestFailure, bound]).relatedFailure, undefined);
  const genericReason = "The agent reported an error while processing the prompt.";
  const generic = row(latestFailure[0] - 0.1, "diagnostic", {failure_reason: genericReason});
  const notes = investigationNotes(investigationEvents([latestFailure, generic, bound, turn]));
  assert.equal(notes[0], "Earlier in this turn · " + bound[2].failure_reason);
  assert.equal(notes[1], "Latest failure · " + genericReason);
});

test("all bound history rows include the reason and any provider reset in local time", () => {
  const reset = 1796254300;
  const reason = "The provider’s five-hour usage limit was reached.";
  assert.equal(eventDescription("outcome", {state: "failed", failure_code: "five_hour_limit",
    failure_reason: reason, reset_at: reset}), "Run failed · " + reason + " Resets at " + resetDate.format(reset * 1000) + ".");
  const parts = resetDate.formatToParts(reset * 1000).map((part) => part.type);
  for (const piece of ["year", "month", "day", "hour", "minute", "timeZoneName"]) assert.ok(parts.includes(piece));
  assert.ok(!parts.includes("second"));
  assert.equal(eventDescription("outcome", {state: "failed"}), "Run failed");
});
