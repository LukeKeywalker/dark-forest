const activities = {
  thinking: "Thinking",
  tool: "Using a tool",
  writing: "Writing",
  reading: "Reading",
  "web search": "Searching the web",
  "subagent wait": "Waiting",
  waiting: "Waiting",
  idle: "Idle",
  unknown: "Unavailable",
};

const date = (timestamp) =>
  Number.isFinite(timestamp) ? new Date(timestamp * 1000).toLocaleString() : null;
const eventDate = new Intl.DateTimeFormat(undefined, {
  year: "numeric", month: "short", day: "numeric", hourCycle: "h23", hour: "2-digit", minute: "2-digit",
  second: "2-digit", fractionalSecondDigits: 3, timeZoneName: "short",
});
const resetDate = new Intl.DateTimeFormat(undefined, {
  year: "numeric", month: "short", day: "numeric", hourCycle: "h23", hour: "2-digit", minute: "2-digit", timeZoneName: "short",
});
function eventTime(timestamp) {
  if (!Number.isFinite(timestamp)) return "Time unavailable";
  const parts = eventDate.formatToParts(timestamp * 1000);
  return parts.map(({ type, value }, i) =>
    type === "literal" && parts[i + 1]?.type === "timeZoneName"
      ? value.replace(/\s+$/u, "\u00a0")
      : value).join("");
}
function elapsedTime(start, end) {
  const seconds = Math.max(0, Math.floor(end - start));
  if (seconds < 60) return seconds + " s";
  const minutes = Math.floor(seconds / 60);
  if (minutes < 60) return minutes + " min " + (seconds % 60) + " s";
  return Math.floor(minutes / 60) + " h " + (minutes % 60) + " min";
}
function failureDescription(data) {
  if (!data?.failure_reason) return "";
  const reset = Number.isFinite(data.reset_at) ? " Resets at " + resetDate.format(data.reset_at * 1000) + "." : "";
  return data.failure_reason + reset;
}
function eventDescription(kind, data) {
  const title = historyEventTitle(kind, data);
  return data.activity_summary ? title + " · " + data.activity_summary : title;
}
function historyEventTitle(kind, data) {
  if (data.tool_label && kind !== "tool error") {
    const name = data.tool_label;
    if (kind === "step" && data.step === "tool result") return name + " result";
    const action = {read: "Reading", read_file: "Reading", edit: "Editing", multiedit: "Editing",
      write: "Writing", write_file: "Writing"}[name.toLowerCase()];
    return action ? action + " (" + name + ")" : "Using " + name;
  }
  const state = data.state;
  const activity = activities[data.activity];
  switch (kind) {
    case "step":
      return { "user message": "User input received", "agent response": "Agent response recorded",
        "tool action": "Tool action requested", "tool result": "Tool result received" }[data.step];
    case "coordination": {
      if (data.operation === "wait") {
        const label = {in_progress: "Waiting for", completed: "Wait ended for", failed: "Wait failed for"};
        const duration = Number.isFinite(data.timeout_ms) ? " (up to " + data.timeout_ms / 1000 + " s)" : "";
        return label[data.phase] + " " + data.target + duration;
      }
      const label = data.operation === "started" ? "Start subagent" : "Contact subagent";
      return label + " " + data.target + " · " + data.phase.replace("_", " ");
    }
    case "tool error": {
      const tool = data.tool_label || data.tool_name;
      const label = tool && tool !== "Unknown tool" ? tool + " failed" : "Tool reported an error";
      const exit = Number.isInteger(data.exit_code) ? "Exit code " + data.exit_code : "";
      const reason = exit && data.tool_reason === "The command returned a nonzero exit code." ? "" : data.tool_reason;
      return [label, reason, exit].filter(Boolean).join(" · ");
    }
    case "diagnostic":
      return failureDescription(data) || "Failure diagnostic recorded";
    case "outcome":
      return {
        failed: data.failure_reason ? "Run failed · " + failureDescription(data) : "Run failed",
        finished: "Run finished",
        paused: "Run paused",
        waiting: "Run began waiting for approval",
        running: "Run resumed",
        idle: "Run became idle",
      }[state] || "Run outcome recorded";
    case "turn":
      return state === "running" ? "A turn started or resumed" : "Turn recorded";
    case "activity":
      return state === "waiting"
        ? "Run began waiting for approval"
        : data.activity === "tool" ? "Tool call · name unavailable" : activity || "Activity updated";
    case "create":
      return "Run first reported";
    case "usage": {
      const measures = [
        ["input", "input tokens total"], ["output", "output tokens total"],
        ["used", "context tokens used"], ["capacity", "token context window"],
        ["read_seconds", "s reading total"], ["tokens_per_second", "tokens/s"],
      ].filter(([key]) => Number.isFinite(data[key]))
        .map(([key, unit]) => data[key].toLocaleString() + " " + unit);
      return measures.length ? measures.join(" · ") : "Usage recorded";
    }
    case "metadata":
      return "Run details updated";
    case "link":
      return "Conversation or parent run linked";
    default:
      return "Run updated";
  }
}

function investigationEvents(rows) {
  // Match the server's sticky failure: only a new running turn supersedes it.
  const turnIndex = rows.findIndex(([, kind, event]) => kind === "turn" && event.state === "running");
  const current = turnIndex === -1 ? rows : rows.slice(0, turnIndex);
  const isFailure = ([, kind, event]) => kind === "outcome" && event.state === "failed";
  const failureIndex = current.findIndex(isFailure);
  if (failureIndex === -1) return {};
  const failure = current[failureIndex];
  const failedAt = failure[0];
  const preceding = current.slice(failureIndex + 1);
  // Historical records may start after the running event or omit it. In that
  // case, only attach a reason recorded near a confirmed failure.
  const legacyDiagnostic = current.find(([timestamp, kind, event]) =>
    kind === "diagnostic" && !event.outcome_id && typeof event.failure_reason === "string" &&
    event.failure_reason.trim() && timestamp <= failedAt + 1 &&
    (turnIndex !== -1 || Math.abs(timestamp - failedAt) <= 1));
  const diagnostic = failure[2].failure_code ? failure : legacyDiagnostic;
  // ACP and Canvas can report separate outcomes for one failed turn. Keep a
  // second cause attributed to its own outcome, even when timestamps differ.
  const relatedFailure = turnIndex === -1 ? undefined : preceding.find((row) =>
    isFailure(row) && row[2].failure_code && !["unknown", "prompt_error"].includes(row[2].failure_code) &&
    row[2].failure_reason !== diagnostic?.[2].failure_reason);
  const legacyBoundary = turnIndex === -1 && preceding.findIndex(([, kind, event]) =>
    kind === "outcome" && ["failed", "finished", "idle"].includes(event.state));
  const inTurn = turnIndex !== -1 ? [...preceding, rows[turnIndex]]
    : legacyBoundary === -1 ? preceding : preceding.slice(0, legacyBoundary);
  const activity = inTurn.find(([, kind, event]) =>
    ["activity", "turn", "outcome"].includes(kind) && (event.state === "waiting" ||
      (activities[event.activity] && event.activity !== "idle")));
  const toolErrors = inTurn.filter(([timestamp, kind]) =>
    kind === "tool error" && failedAt - timestamp <= 120);
  return { failure, diagnostic, relatedFailure, activity, toolErrors };
}
function investigationNotes({ failure, diagnostic, relatedFailure }) {
  const direct = failureDescription(diagnostic?.[2]);
  const related = relatedFailure && "Earlier in this turn · " + failureDescription(relatedFailure[2]);
  if (related && (failure !== diagnostic || ["unknown", "prompt_error"].includes(failure[2].failure_code))) {
    return [related, direct && "Latest failure · " + direct].filter(Boolean);
  }
  return [direct, related].filter(Boolean);
}

if (typeof module !== "undefined" && module.exports) {
  module.exports = { eventDescription, investigationEvents, investigationNotes, resetDate };
}
