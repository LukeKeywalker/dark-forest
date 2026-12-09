const explanationDialog = document.querySelector("#explanation-dialog");
const explanationBody = document.querySelector("#explanation-body");
const explanationReader = explanationDialog.querySelector(".explanation-scroll");
const warningLabels = {
  api_key: "API key", access_token: "Access token", private_key: "Private key",
  name: "Personal name", email_address: "Email address", phone_number: "Phone number",
  address: "Personal address", personal_identifier: "Personal identifier", other_personal_data: "Personal data",
};
const explanationStatus = document.querySelector("#explanation-status");
let explanationTask;
document.querySelector("#close-explanation").onclick = () => explanationDialog.close();
explanationDialog.onclose = () => {
  const task = explanationTask;
  if (!task || explanationDialog.open) return;
  explanationTask = undefined;
  task.request.abort();
  clearTimeout(task.timer);
  explanationBody.replaceChildren();
  explanationStatus.textContent = "";
  if (selected !== task.node) return;
  renderHistory({returnEvent: task.event});
  const candidates = panel.querySelectorAll("[data-event-id]");
  const row = [...candidates].find(item => item.dataset.eventId === task.event) ||
    [...panel.querySelectorAll("[data-history-key]")].find(item => item.dataset.historyKey === task.unlinkedKey);
  const target = row?.querySelector("button") || row || panel.querySelector(".history-heading");
  target?.focus({preventScroll: true});
  if (target) scrollInInspector(target);
};

function showCommand(section, review, task, guarded) {
  if (["unavailable", "excerpt"].includes(review.format)) return;
  const container = html("div", "", section);
  container.className = "recorded-command";
  html("h4", review.format === "argv" ? "Recorded argument list" : "Recorded command", container);
  const hint = guarded ? "The original command may include sensitive values." : "";
  const status = html("p", hint, container);
  status.setAttribute("role", "status");
  const button = html("button", "Reveal original command", container);
  button.type = "button";
  button.setAttribute("aria-controls", "command-quote");
  button.setAttribute("aria-expanded", "false");
  const quote = html("blockquote", "", container);
  quote.id = "command-quote";
  quote.className = "command-quote";
  quote.hidden = true;
  const code = html("code", "", html("pre", "", quote));

  async function toggleQuote() {
    if (button.getAttribute("aria-disabled") === "true") return;
    if (!quote.hidden) {
      quote.hidden = true;
      code.textContent = "";
      button.textContent = "Reveal original command";
      button.setAttribute("aria-expanded", "false");
      status.textContent = hint;
      return;
    }
    button.setAttribute("aria-disabled", "true");
    status.textContent = "Loading the recorded command…";
    try {
      const response = await fetch("./explanation-command", {method: "POST", cache: "no-store",
        signal: task.request.signal, headers: {"Content-Type": "application/json"},
        body: JSON.stringify({node: task.node, event: task.event})});
      if (explanationTask !== task || !container.isConnected) return;
      if (response.status === 404) {
        status.textContent = "Canvas no longer has this recorded command.";
        button.textContent = "Check again";
        return;
      }
      if (!response.ok) throw new Error();
      const source = await response.json();
      if (explanationTask !== task || !container.isConnected) return;
      if (source.format !== review.format || (source.format === "shell" ? typeof source.value !== "string"
          : !Array.isArray(source.value) || !source.value.every(arg => typeof arg === "string"))) throw new Error();
      code.textContent = source.format === "argv" ? JSON.stringify(source.value, null, 2) : source.value;
      quote.hidden = false;
      button.textContent = "Hide original command";
      button.setAttribute("aria-expanded", "true");
      status.textContent = guarded ? "Original command visible." : "";
    } catch {
      if (explanationTask !== task) return;
      status.textContent = "Could not load the recorded command.";
      button.textContent = "Retry command";
    } finally {
      button.removeAttribute("aria-disabled");
    }
  }
  button.onclick = toggleQuote;
  if (!guarded) toggleQuote();
}

function displayExplanation(report, task) {
  explanationBody.replaceChildren();
  const review = report.command_review;
  const warnings = report.warnings;
  const risk = review?.verdict === "potentially_malicious";
  const flagged = risk || warnings.length > 0;
  const checks = document.createElement("section");
  checks.className = flagged ? "report-checks flagged-checks" : "report-checks";
  const verdicts = {potentially_malicious: "Potentially malicious command",
    no_indicators: "No malicious indicators found", inconclusive: "Command risk inconclusive"};
  if (risk) html("h3", verdicts[review.verdict], checks).className = "risk-verdict";
  const leakage = html("div", "", checks);
  html("h3", "Leakage check", leakage);
  if (warnings.length) {
    html("span", counted(warnings.length, "finding"), leakage).className = "finding-count";
    const list = html("ul", "", leakage);
    for (const warning of warnings)
      html("li", warningLabels[warning.kind] + " detected in the " + warning.location + ".", list);
  } else {
    html("p", "No signs of exposed credentials or personal data found in the reviewed evidence.", leakage);
  }
  if (review) {
    if (!risk) html("h3", verdicts[review.verdict], checks);
    html("p", review.reason, checks).className = "command-reason";
  }
  if (flagged) explanationBody.append(checks);
  for (const [field, label] of [["summary", "Step summary"], ["input", "Input"], ["output", "Output"]]) {
    const section = html("section", "", explanationBody);
    section.className = "report-" + field;
    html("h3", label, section);
    html("p", report[field], section);
    if (field === "input" && review)
      showCommand(section, review, task, flagged || review.verdict !== "no_indicators");
  }
  if (!flagged) explanationBody.append(checks);
}

function openExplanation(n, entry) {
  const [timestamp, kind, event, meta] = entry;
  const task = {node: n.id, event: meta?.id, unlinkedKey: historyRowKey([timestamp, kind, event]),
    request: new AbortController()};
  explanationTask = task;
  const identity = document.querySelector("#explanation-event");
  identity.replaceChildren();
  html("strong", eventDescription(kind, event), identity);
  const runName = context(n).summary[1];
  html("span", (runName === "Unavailable" ? name(n) : short(runName, 88)) + " · " + eventTime(timestamp), identity);
  function recordedDetails() {
    explanationBody.replaceChildren();
    html("h3", "Recorded details", explanationBody);
    const explanation = {
      create: "The observer first detected this run.",
      link: "The dashboard recorded a relationship or assignment for this run.",
      metadata: "The observer updated the run information shown below.",
      outcome: "The run reported a change of state.",
      turn: "The agent started processing a turn.",
      activity: "The agent reported its current activity.",
      coordination: "The agent recorded an operation involving another agent.",
    };
    html("p", event.activity_summary || explanation[kind] || historyEventTitle(kind, event), explanationBody);
    for (const [field, value] of Object.entries(event)) {
      if (["progress", "contact", "activity_summary"].includes(field)) continue;
      html("p", field.replaceAll("_", " ") + ": " + (field === "reset_at" ? eventTime(value) : String(value)), explanationBody);
    }
    if (!event.activity_summary && ["activity", "turn", "step"].includes(kind)) {
      if (n.assignment) html("p", "Run assignment: " + n.assignment, explanationBody);
      html("p", "The observer recorded this phase without a more detailed activity summary.", explanationBody);
    }
  }
  if (!capabilities.explanations || !meta?.source_ref) {
    recordedDetails();
    setStatus("From the run log");
    explanationDialog.showModal();
    explanationReader.scrollTop = 0;
    return;
  }
  const source = meta.source_ref.scope === "transcript" ? "The explainer reviews the failed call and its recorded Claude transcript evidence."
    : meta.source_ref.transcript_event ? "The explainer reviews the Canvas event with evidence from the matching Claude tool failure."
    : meta.source_ref.scope === "helper"
    ? "The explainer reviews the enclosing helper call, which can include other steps."
    : "Analysis of the linked Canvas event.";
  html("span", source, identity);
  explanationBody.replaceChildren();
  setStatus("Reading the linked evidence…", "explanation-loading");
  explanationDialog.showModal();
  explanationReader.scrollTop = 0;

  function setStatus(message, className = "") {
    explanationStatus.className = className;
    if (explanationStatus.textContent !== message) explanationStatus.textContent = message;
  }
  function updateRow(status, extra = {}) {
    if (selected !== n.id) return;
    const current = history.find(row => row[3]?.id === meta.id)?.[3];
    if (current) Object.assign(current, {status}, extra);
    renderHistory();
  }
  async function load(start, retry = false) {
    const retryButton = explanationBody.querySelector(".retry-explanation");
    if (retryButton?.getAttribute("aria-disabled") === "true") return;
    if (retryButton) {
      retryButton.setAttribute("aria-disabled", "true");
      setStatus("Checking the linked event…", "explanation-loading");
    }
    if (start) {
      task.submitting = true;
      renderHistory();
    }
    const params = {node: task.node, event: task.event};
    try {
      const url = start ? "./explanation" : "./explanation?" + new URLSearchParams(params);
      const response = await fetch(url, {signal: task.request.signal, cache: "no-store",
        ...(start && {method: "POST", headers: {"Content-Type": "application/json"},
          body: JSON.stringify({...params, retry})})});
      if (explanationTask !== task) return;
      if (response.status === 404) {
        if (selected === n.id) {
          missingEvidence.add(meta.id);
          updateRow("unavailable");
          refreshHistory(n);
        }
        failed("The linked Canvas event is no longer available.", false, "Check availability");
        return;
      }
      if (!response.ok) throw new Error();
      const result = await response.json();
      if (explanationTask !== task) return;
      if (selected === n.id) missingEvidence.delete(meta.id);
      if (result.status === "ready") {
        if (result.needs_review && !start) {
          retryButton?.removeAttribute("aria-disabled");
          return load(true);
        }
        if (retryButton === document.activeElement) explanationReader.focus({preventScroll: true});
        displayExplanation(result.report, task);
        setStatus("Event explanation ready.", "visually-hidden");
        updateRow("ready", {command_risk: result.report.command_review?.verdict === "potentially_malicious",
          warning_count: result.report.warnings.length});
      } else if (result.status === "pending") {
        if (retryButton === document.activeElement) explanationReader.focus({preventScroll: true});
        retryButton?.remove();
        if (explanationStatus.textContent !== "The explainer is reviewing this event. You can close this window while it runs.") {
          setStatus("The explainer is reviewing this event. You can close this window while it runs.", "explanation-loading");
          updateRow("pending");
        }
        task.timer = setTimeout(() => load(false), 2000);
      } else if (result.status === "available" && !start) {
        retryButton?.removeAttribute("aria-disabled");
        return load(true);
      } else {
        updateRow("failed");
        failed("The explainer could not finish this review.", true, "Retry explanation");
      }
    } catch {
      if (explanationTask === task) failed("Could not reach the explanation service.", false, "Try again");
    } finally {
      if (start && explanationTask === task) {
        task.submitting = false;
        renderHistory();
      }
    }
  }
  function failed(message, retry, label) {
    recordedDetails();
    setStatus(message);
    const button = explanationBody.querySelector(".retry-explanation") || html("button", label, explanationBody);
    button.type = "button";
    button.className = "retry-explanation";
    button.textContent = label;
    button.removeAttribute("aria-disabled");
    button.onclick = () => load(retry, retry);
  }
  const retry = meta.status === "failed" && !missingEvidence.has(meta.id);
  load((meta.status === "available" && !missingEvidence.has(meta.id)) || retry, retry);
}
