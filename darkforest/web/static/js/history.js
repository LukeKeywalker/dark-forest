const historyPageSize = 25;
let historyLimit = historyPageSize;
let historyQuery = "";
let historyFilter = "all";
const missingEvidence = new Set();
function resetHistory() {
  historyRequest?.abort();
  historyRequest = undefined;
  historyRefreshPending = false;
  history = [];
  historyState = "loading";
  historyLimit = historyPageSize;
  historyQuery = "";
  historyFilter = "all";
  missingEvidence.clear();
}

async function refreshHistory(n) {
  if (historyRequest) {
    historyRefreshPending = true;
    return;
  }
  const request = new AbortController();
  historyRequest = request;
  try {
    const response = await fetch("./history?node=" + encodeURIComponent(n.id), {
      signal: request.signal,
    });
    if (!response.ok) throw new Error("History request failed");
    const rows = await response.json();
    if (!Array.isArray(rows)) throw new Error("Invalid history response");
    if (historyRequest !== request || selected !== n.id) return;
    history = rows.filter(row => row[1] !== "usage").sort((a, b) => (b[0] ?? -Infinity) - (a[0] ?? -Infinity));
    historyState = "loaded";
  } catch {
    if (historyRequest !== request || selected !== n.id) return;
    historyState = "error";
  }
  historyRequest = undefined;
  renderHistory({preserveReadingPosition: true});
  if (historyRefreshPending) {
    historyRefreshPending = false;
    refreshHistory(n);
  }
}

async function copyInvestigation(text, feedback) {
  try {
    await navigator.clipboard.writeText(text);
    feedback.textContent = "Investigation summary copied.";
  } catch {
    const section = feedback.parentElement;
    if (!section?.isConnected) return;
    const manual = html("textarea", text, section);
    manual.readOnly = true;
    manual.setAttribute("aria-label", "Investigation summary");
    manual.dataset.focus = "investigation-text";
    manual.focus();
    manual.select();
    let copied = false;
    try { copied = document.execCommand("copy"); } catch {}
    if (copied) {
      section.querySelector("button").focus();
      manual.remove();
    }
    feedback.textContent = copied ? "Investigation summary copied."
      : "Copy the selected summary with your device’s copy command.";
  }
}
function renderInvestigation(n, investigation) {
  const section = panel.querySelector(".failure-investigation");
  if (!section) return;
  const { failure, activity, toolErrors } = investigation;
  const url = ancestor(n);
  const timestamp = failure && eventTime(failure[0]);
  const notes = investigationNotes(investigation);
  if (!notes.length) notes.push(historyState === "loading" ? "Checking event history for a recorded failure reason…"
    : historyState === "error" ? "Event history could not be loaded." : "No failure reason recorded.");
  const activityText = activity && eventDescription(activity[1], activity[2]);
  const evidence = toolErrors?.length
    ? "Nearby tool " + (toolErrors.length === 1 ? "error at " : "errors at ") +
      toolErrors.slice(0, 3).map(([time]) => eventTime(time)).join(", ") +
      (toolErrors.length > 3 ? " (+" + (toolErrors.length - 3) + " more)" : "") +
      ". The history does not establish a link to the failure."
    : "";
  const lines = [
    "Run failed" + (timestamp ? " at " + timestamp : " (event time unavailable)"),
    ...notes,
    activityText && "Last recorded phase or activity before failure: " + activityText + " at " + eventTime(activity[0]),
    evidence,
  ].filter(Boolean);
  const target = timestamp ? "Review the conversation around " + timestamp + "." : "Review the conversation.";
  const summary = [...lines, "Run ID: " + n.id, url && target, url].filter(Boolean).join("\n");
  if (section.dataset.summary === summary) return;
  const active = section.contains(document.activeElement) && document.activeElement.dataset.focus;
  section.dataset.summary = summary;
  section.replaceChildren();
  for (const [index, line] of lines.entries()) {
    const paragraph = html("p", line, section);
    if (index === 1) paragraph.className = "failure-note";
  }
  if (url && timestamp) html("p", target, section);
  if (historyState !== "loading") {
    const copy = html("button", "Copy investigation summary", section);
    copy.type = "button";
    copy.dataset.focus = "copy-investigation";
    const feedback = html("p", "", section);
    feedback.setAttribute("role", "status");
    copy.onclick = () => {
      section.querySelector("textarea")?.remove();
      copyInvestigation(summary, feedback);
    };
  }
  restoreFocus(section, active, section.querySelector("button"));
}

const historyClock = new Intl.DateTimeFormat(undefined, {
  hourCycle: "h23", hour: "2-digit", minute: "2-digit", second: "2-digit", fractionalSecondDigits: 3,
});
const historyDay = new Intl.DateTimeFormat(undefined, {
  year: "numeric", month: "short", day: "numeric", timeZoneName: "short",
});
const explanationLabels = {ready: "View explanation", pending: "View progress", failed: "Retry explanation",
  unavailable: "Check availability", available: "Explain event"};

function historyRowKey([time, kind, event, meta]) {
  return meta?.id || JSON.stringify([time, kind, event]);
}
function historyAnchor() {
  const section = panel.querySelector("#run-history");
  const top = runPanel.querySelector(".run-header").getBoundingClientRect().bottom;
  if (!section || section.getBoundingClientRect().top >= top) return;
  for (const row of section.querySelectorAll("[data-history-key]")) {
    const rect = row.getBoundingClientRect();
    if (rect.bottom > top && rect.top < runPanel.getBoundingClientRect().bottom)
      return {key: row.dataset.historyKey, y: rect.top};
  }
}
function restoreHistoryAnchor(anchor) {
  if (!anchor) return;
  const row = [...panel.querySelectorAll("[data-history-key]")].find(el => el.dataset.historyKey === anchor.key);
  if (row) runPanel.scrollTop += row.getBoundingClientRect().top - anchor.y;
}

function buildHistory(section) {
  const title = html("div", "", section);
  title.className = "history-title";
  const heading = html("h3", "Event history", title);
  heading.className = "history-heading";
  heading.tabIndex = -1;
  heading.dataset.focus = "history-heading";
  const about = html("button", "Log guide", title);
  about.type = "button";
  about.dataset.focus = "history-guide";
  about.setAttribute("aria-expanded", "false");
  about.setAttribute("aria-controls", "history-guide");
  const guide = html("div", "", section);
  guide.id = "history-guide";
  guide.hidden = true;
  about.onclick = () => {
    guide.hidden = !guide.hidden;
    about.setAttribute("aria-expanded", String(!guide.hidden));
  };
  html("p", "Times use the local 24-hour clock. The log shows the 100 most recent events plus retained failures, coordination events and explanation jobs. Press / in the log to find an event by text or time. Escape clears the search.", guide);
  html("p", "Select the information button for an event to see its recorded details. Warnings & failures includes flagged reports, tool errors and failed runs.", guide);
  const tools = html("div", "", section);
  tools.className = "history-tools";
  const search = html("input", "", tools);
  search.type = "search";
  search.placeholder = "Find an event";
  search.setAttribute("aria-label", "Find an event by text or time");
  search.setAttribute("aria-keyshortcuts", "/");
  search.dataset.focus = "history-search";
  search.value = historyQuery;
  function changeView() {
    historyLimit = historyPageSize;
    renderHistory();
  }
  search.oninput = () => { historyQuery = search.value; changeView(); };
  section.onkeydown = event => {
    if (event.isComposing || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return;
    if (event.key === "/" && !event.target.closest("input, select, textarea")) {
      event.preventDefault();
      search.focus();
    } else if (event.key === "Escape" && event.target === search && search.value) {
      event.preventDefault();
      search.value = "";
      search.oninput();
    }
  };
  const filter = html("select", "", tools);
  filter.setAttribute("aria-label", "Filter event history");
  filter.dataset.focus = "history-filter";
  for (const [value, label] of [["all", "All events"], ["issues", "Warnings & failures"], ["linked", "Linked evidence"]])
    html("option", label, filter).value = value;
  filter.value = historyFilter;
  filter.onchange = () => { historyFilter = filter.value; changeView(); };
  html("p", "", section).className = "history-count";
  const notice = html("div", "", section);
  notice.className = "history-notice";
  html("p", "", notice).setAttribute("role", "status");
  const retry = html("button", "Retry history", notice);
  retry.type = "button";
  retry.hidden = true;
  retry.dataset.focus = "history-retry";
  retry.onclick = () => {
    if (historyState !== "error") return;
    historyState = "loading";
    renderHistory();
    refreshHistory(nodes.get(selected));
  };
  const clear = html("button", "Show all events", notice);
  clear.type = "button";
  clear.hidden = true;
  clear.dataset.focus = "history-reset";
  clear.onclick = () => {
    search.value = historyQuery = "";
    filter.value = historyFilter = "all";
    changeView();
    search.focus();
  };
  const list = html("ol", "", section);
  list.className = "history-list";
  list.setAttribute("aria-label", "Events, newest first");
  const more = html("button", "", section);
  more.className = "older-events";
  more.type = "button";
  more.dataset.focus = "history-more";
  more.onclick = () => {
    const before = list.children.length;
    historyLimit += historyPageSize;
    renderHistory();
    list.children[before]?.focus();
  };
}

function renderHistory({returnEvent, preserveReadingPosition = false} = {}) {
  const section = panel.querySelector("#run-history");
  const n = nodes.get(selected);
  if (!section || !n) return;
  const anchor = preserveReadingPosition && historyAnchor();
  const investigation = outcome(n) === "failed" ? investigationEvents(history) : {};
  renderInvestigation(n, investigation);
  if (!section.querySelector(".history-tools")) buildHistory(section);
  const controls = section.querySelector(".history-tools");
  const count = section.querySelector(".history-count");
  const notice = section.querySelector(".history-notice");
  const list = section.querySelector("ol");
  const more = section.querySelector(".older-events");
  const active = section.contains(document.activeElement) && document.activeElement.dataset.focus;
  const query = historyQuery.trim().toLocaleLowerCase();
  const events = history.map(entry => {
    const [ts, kind, event, meta] = entry;
    const failure = kind === "tool error" || kind === "outcome" && event.state === "failed";
    const issue = failure || meta?.command_risk || meta?.warning_count > 0 || meta?.status === "failed";
    const description = entry === investigation.failure && investigation.diagnostic && !event.failure_code
      ? "Run failed · " + failureDescription(investigation.diagnostic[2]) : eventDescription(kind, event);
    const status = missingEvidence.has(meta?.id) ? "unavailable" : meta?.status || "available";
    const flags = [];
    if (meta?.command_risk) flags.push("Potentially malicious command");
    if (meta?.warning_count) flags.push(counted(meta.warning_count, "leakage warning"));
    if (status === "failed") flags.push("Explanation failed");
    if (status === "unavailable") flags.push("Linked evidence unavailable");
    return {entry, ts, key: historyRowKey(entry), kind, meta, failure, issue, description, status, flags};
  });
  const matches = events.filter(row => {
    if (historyFilter === "issues" && !row.issue || historyFilter === "linked" && !row.meta?.source_ref) return false;
    return !query || [row.description, row.kind, ...row.flags, row.status === "pending" ? "Explanation in progress" : "",
      eventTime(row.ts)].join(" ").toLocaleLowerCase().includes(query);
  });
  const wanted = matches.findLastIndex(row => (returnEvent && row.meta?.id === returnEvent) ||
    (active && (active === "explain-" + row.key || active === "row-" + row.key)) ||
    (anchor && row.key === anchor.key));
  if (wanted >= historyLimit) historyLimit = wanted + 1;
  const visible = matches.slice(0, historyLimit);
  controls.hidden = !history.length && !historyQuery && historyFilter === "all";
  const subset = query || historyFilter !== "all";
  const range = visible.length < matches.length ? visible.length + " of " + matches.length : String(matches.length);
  const summary = range + (subset ? " matching" : "") + (matches.length === 1 ? " event" : " events") + " · Newest first";
  if (count.textContent !== summary) count.textContent = summary;
  count.hidden = !history.length || !matches.length;
  count.setAttribute("role", "status");
  const stale = historyState === "error";
  const message = stale ? (history.length ? "Could not refresh event history. Showing the last loaded events." : "Could not load event history.")
    : historyState === "loading" ? (history.length ? "Refreshing event history…" : "Loading event history…")
    : !history.length ? "No events have been recorded for this run."
    : !matches.length ? "No events match this view." : "";
  const feedback = notice.querySelector("p");
  const retry = notice.querySelector('[data-focus="history-retry"]');
  const retrying = historyState === "loading" && !retry.hidden;
  if (feedback.textContent !== message) feedback.textContent = message;
  retry.hidden = !stale && !retrying;
  retry.setAttribute("aria-disabled", String(retrying));
  notice.querySelector('[data-focus="history-reset"]').hidden =
    historyState !== "loaded" || !history.length || Boolean(matches.length);
  notice.hidden = !message;
  if (active === "history-retry" && retry.hidden) {
    (controls.hidden ? panel.querySelector(".history-heading") : controls.querySelector("input")).focus({preventScroll: true});
  }
  let previousDay;
  const fragment = document.createDocumentFragment();
  for (const {entry, ts, key, meta, failure, description, status, flags} of visible) {
    const row = html("li", "", fragment);
    row.dataset.historyKey = key;
    row.dataset.focus = "row-" + key;
    row.tabIndex = -1;
    row.className = failure ? "history-error" : meta?.command_risk || meta?.warning_count ? "history-warning" : "";
    if (entry === investigation.failure) row.dataset.selectedFailure = "true";
    const day = Number.isFinite(ts) ? historyDay.format(ts * 1000) : "Date unavailable";
    if (previousDay !== day) html("span", day, row).className = "history-day";
    previousDay = day;
    const content = html("div", "", row);
    content.className = "history-entry";
    const fullTime = eventTime(ts);
    const time = html("time", Number.isFinite(ts) ? historyClock.format(ts * 1000) : fullTime, content);
    if (Number.isFinite(ts)) time.dateTime = new Date(ts * 1000).toISOString();
    time.title = fullTime;
    time.setAttribute("aria-label", fullTime);
    const title = html("strong", description, content);
    title.title = description;
    if (entry[2].activity_summary) title.className = "activity-summary";
    if (meta?.id) row.dataset.eventId = meta.id;
    const loading = capabilities.explanations && (status === "pending" || (explanationTask?.submitting &&
      explanationTask.node === n.id && explanationTask.event === meta?.id));
    const label = capabilities.explanations && meta?.source_ref
      ? explanationLabels[loading ? "pending" : status] || "Explain event" : "View recorded details";
    const button = html("button", "", content);
    button.type = "button";
    button.dataset.focus = "explain-" + key;
    button.title = loading ? "Explanation in progress · View progress" : label;
    button.setAttribute("aria-label", label + " · " + description + " · " + fullTime);
    button.setAttribute("aria-haspopup", "dialog");
    if (loading) {
      button.className = "explanation-loading";
    } else {
      const icon = svg("svg", {viewBox: "0 0 24 24", "aria-hidden": "true"}, button);
      svg("circle", {cx: 12, cy: 12, r: 9}, icon);
      svg("path", {d: "M12 11.5v5 M12 7.5h.01"}, icon);
    }
    button.onclick = () => openExplanation(n, entry);
    if (flags.length) {
      const labels = html("div", "", content);
      labels.className = "history-flags";
      for (const flag of flags) html("span", flag, labels);
    }
  }
  list.replaceChildren(fragment);
  list.hidden = !visible.length;
  more.hidden = visible.length === matches.length;
  if (!more.hidden) more.textContent = "Show " + counted(Math.min(historyPageSize, matches.length - visible.length), "older event");
  if (active && document.activeElement === document.body)
    restoreFocus(section, active, panel.querySelector(".history-heading"));
  restoreHistoryAnchor(anchor);
}
