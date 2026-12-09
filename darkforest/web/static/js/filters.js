const excluded = { workspaces: new Set(), outcomes: new Set(), actions: new Set() };
let failedOnly = false;
let searchQuery = "";
let canvasTimeRange = { mode: "all" };
let snapshotClockOffset = 0;
let nextTimeBoundary = Infinity;
function rangeNow() {
  return Date.now() / 1000 + snapshotClockOffset;
}
function refreshTimeBounds(at) {
  nextTimeBoundary = Infinity;
  const duration = Number(canvasTimeRange.mode);
  if (!Number.isFinite(duration)) return;
  canvasTimeRange.from = at - duration;
  canvasTimeRange.to = at;
  // The event stream can be quiet while a rolling window moves past a start time.
  for (const n of nodes.values()) {
    if (type(n) !== "canvas" || !Number.isFinite(n.born) || n.born < canvasTimeRange.from) continue;
    const boundary = n.born > at ? n.born : n.born + duration;
    nextTimeBoundary = Math.min(nextTimeBoundary, boundary);
  }
}
function matchesCanvasTime(n) {
  if (canvasTimeRange.mode === "all") return true;
  const start = owner(n)?.born;
  return Number.isFinite(start) && start >= canvasTimeRange.from && start <= canvasTimeRange.to;
}
function matchesSearch(n) {
  const { canvas, summary, workspace } = context(n);
  return !searchQuery || [
    type(n), n.id, canvas?.assignment, summary[1], n.assignment, n.summary, workspace,
  ].some((value) => value?.toLowerCase().includes(searchQuery));
}
function matchesFilters(n, ignoreOutcome = false) {
  return matchesCanvasTime(n) && matchesSearch(n) && Object.entries(filterValues(n)).every(([key, value]) => {
    if (key === "outcomes" && (ignoreOutcome || failedOnly))
      return ignoreOutcome || value === "failed";
    return !excluded[key].has(value);
  });
}
function outcome(n) {
  return n.badge === "confirmed error" ? "failed" : n.state || "unknown";
}
function action(n) {
  return n.activity || "unknown";
}
function filterValues(n) {
  return {
    workspaces: context(n).workspace || "Unavailable",
    outcomes: outcome(n),
    actions: action(n),
  };
}
function filterLabel(key, value) {
  if (key === "actions") return activities[value] || value;
  if (key === "outcomes") return outcomes[value] || value;
  return value;
}
function renderFilters() {
  const valuesByKey = new Map(
    Object.keys(excluded).map((key) => [key, new Set(excluded[key])]),
  );
  for (const n of nodes.values()) {
    for (const [key, value] of Object.entries(filterValues(n)))
      valuesByKey.get(key).add(value);
  }
  for (const [key, values] of valuesByKey) {
    const list = document.getElementById(key);
    const labels = new Map([...list.querySelectorAll("input")].map((box) => [
      box.value, box.parentElement,
    ]));
    const ordered = [...values].sort((a, b) => filterLabel(key, a).localeCompare(filterLabel(key, b)));
    for (const [index, value] of ordered.entries()) {
      let label = labels.get(value);
      if (!label) {
        label = document.createElement("label");
        const box = document.createElement("input");
        box.type = "checkbox";
        box.value = value;
        label.append(box, document.createTextNode(filterLabel(key, value)));
        box.onchange = () => {
          if (key === "outcomes" && failedOnly) {
            failedOnly = false;
            excluded.outcomes.clear();
            for (const option of list.querySelectorAll("input"))
              if (option.value !== "failed") excluded.outcomes.add(option.value);
          }
          if (box.checked) excluded[key].delete(value);
          else excluded[key].add(value);
          applyCriteria();
        };
      }
      label.firstElementChild.checked = key === "outcomes" && failedOnly
        ? value === "failed"
        : !excluded[key].has(value);
      if (list.children[index] !== label) {
        if (label.contains(document.activeElement) && list.children[index])
          list.insertBefore(list.children[index], label.nextSibling);
        else list.insertBefore(label, list.children[index] || null);
      }
      labels.delete(value);
    }
    for (const label of labels.values()) label.remove();
  }
}

const dialog = document.querySelector("#filter-dialog");
const timeSelect = document.querySelector("#canvas-time-range");
const timeCustom = document.querySelector("#canvas-time-custom");
const timeFrom = document.querySelector("#canvas-time-from");
const timeTo = document.querySelector("#canvas-time-to");
const zone = Intl.DateTimeFormat().resolvedOptions().timeZone;
if (zone) document.querySelector("#canvas-time-zone").textContent = "Local time (" + zone + ")";
function localDateInput(seconds) {
  const instant = new Date(Math.floor(seconds) * 1000);
  return new Date(instant.getTime() - instant.getTimezoneOffset() * 60000).toISOString().slice(0, 19);
}
function showTimeInputs() {
  const custom = timeSelect.value === "custom";
  timeCustom.hidden = !custom;
  timeFrom.disabled = timeTo.disabled = !custom;
  if (!custom) return;
  const end = rangeNow();
  const saved = canvasTimeRange.mode === "custom";
  timeFrom.value = localDateInput(saved ? canvasTimeRange.from : end - (Number(canvasTimeRange.mode) || 3600));
  timeTo.value = localDateInput(saved ? canvasTimeRange.to : end);
  timeTo.min = timeFrom.value;
}
function setCanvasTimeRange(range) {
  canvasTimeRange = range;
  refreshTimeBounds(rangeNow());
  applyCriteria();
}
timeSelect.onchange = () => {
  showTimeInputs();
  if (timeSelect.value !== "custom")
    setCanvasTimeRange({ mode: timeSelect.value, label: timeSelect.selectedOptions[0].textContent });
};
timeFrom.oninput = () => { timeTo.min = timeFrom.value; };
dialog.querySelector("form").addEventListener("submit", (event) => {
  if (timeSelect.value !== "custom") return;
  for (const input of [timeFrom, timeTo]) {
    const instant = new Date(input.value);
    if (instant.getTime() - instant.getTimezoneOffset() * 60000 !== input.valueAsNumber) {
      // datetime-local permits wall-clock times skipped at a daylight-saving transition.
      event.preventDefault();
      input.setCustomValidity("Choose a date and time that exists in your local time zone.");
      input.reportValidity();
      input.setCustomValidity("");
      return;
    }
  }
  const from = new Date(timeFrom.value).getTime() / 1000;
  const to = new Date(timeTo.value).getTime() / 1000;
  setCanvasTimeRange({ mode: "custom", from, to, label: date(from) + " – " + date(to) });
});
const search = document.querySelector("#run-search");
const searchGroup = search?.parentElement || (() => {
  const group = document.createElement("div");
  group.className = "run-search";
  viewport.before(group);
  return group;
})();
const runSearch = search || (() => {
  html("label", "Find run", searchGroup).htmlFor = "run-search";
  const input = html("input", "", searchGroup);
  input.type = "search";
  input.id = "run-search";
  input.setAttribute("aria-keyshortcuts", "/");
  return input;
})();
const clearSearch = document.querySelector("#clear-search") || html("button", "Clear", searchGroup);
clearSearch.id = "clear-search";
clearSearch.type = "button";
clearSearch.setAttribute("aria-label", "Clear run search");
clearSearch.hidden = !runSearch.value;
function applySearch() {
  searchQuery = runSearch.value.trim().toLowerCase();
  clearSearch.hidden = !runSearch.value;
  applyCriteria();
}
function resetSearch() {
  runSearch.value = "";
  runSearch.focus();
  applySearch();
}
runSearch.addEventListener("input", applySearch);
clearSearch.onclick = resetSearch;
document.addEventListener("keydown", (event) => {
  if (event.defaultPrevented || event.isComposing || event.target.closest?.("#plant-node") || themeDialog.open || dialog.open || deleteDialog.open || explanationDialog.open || event.altKey || event.ctrlKey ||
    event.metaKey || event.shiftKey || main.classList.contains("inspector-expanded")) return;
  if (event.key === "Escape" && event.target === runSearch && runSearch.value) {
    event.preventDefault();
    resetSearch();
  } else if (event.key === "/" && !event.target.isContentEditable &&
    !event.target.closest?.("input, textarea, select, [role='textbox']")) {
    event.preventDefault();
    runSearch.focus();
  }
});
const summaryControl = document.querySelector("#filter-summary") ||
  html("output", "", viewport.parentElement.insertBefore(document.createElement("div"), viewport));
summaryControl.id = "filter-summary";
const clearFilters = document.querySelector("#clear-filters") ||
  html("button", "Clear filters", summaryControl.parentElement);
clearFilters.id = "clear-filters";
if (!document.querySelector("#outcomes")) {
  const fieldset = document.createElement("fieldset");
  const form = dialog.querySelector("form");
  form.insertBefore(fieldset, form.querySelector("footer"));
  html("legend", "Show run outcomes", fieldset);
  html("div", "", fieldset).id = "outcomes";
}
const failedFilter = document.getElementById("failed-runs") ||
  html("button", "", document.getElementById("filters").parentElement);
failedFilter.id = "failed-runs";
failedFilter.type = "button";
if (failedFilter.parentElement === document.getElementById("filters").parentElement)
  document.getElementById("filters").after(failedFilter);
let filterSummaryText = "";
function syncFilterSummaryText() {
  const summary = [filterSummaryText, selectionNotice].filter(Boolean).join(" · ");
  if (summaryControl.textContent !== summary) summaryControl.textContent = summary;
}
function updateFilterSummary(matched, visible) {
  const failedCount = [...nodes.values()].filter((n) =>
    outcome(n) === "failed" && matchesFilters(n, true)).length;
  const failedLabel = "Failed runs (" + failedCount + ")";
  if (failedFilter.textContent !== failedLabel) failedFilter.textContent = failedLabel;
  failedFilter.setAttribute("aria-pressed", String(failedOnly));
  const retained = visible.size - matched.size;
  const groups = [
    ["outcomes", "Outcome"], ["workspaces", "Workspace"], ["actions", "Activity"],
  ];
  const filters = groups.flatMap(([key, label]) => {
    if (key === "outcomes" && failedOnly) return ["Outcome: Failed"];
    if (!excluded[key].size) return [];
    const shown = [...new Set([...nodes.values()].map((n) => filterValues(n)[key]))]
      .filter((value) => !excluded[key].has(value))
      .map((value) => filterLabel(key, value));
    return [label + ": " + (shown.length > 3
      ? shown.length + " values selected"
      : shown.join(", ") || "None")];
  });
  if (canvasTimeRange.mode !== "all") filters.unshift("Canvas start: " + canvasTimeRange.label);
  filterSummaryText = [
    matched.size + " of " + nodes.size + " runs",
    searchQuery && "Search: " + runSearch.value.trim(),
    ...filters,
    retained ? retained + (retained === 1 ? " ancestor shown for context" : " ancestors shown for context") : "",
  ].filter(Boolean).join(" · ");
  syncFilterSummaryText();
  if (!filters.length && document.activeElement === clearFilters) {
    document.querySelector("#filters").focus({ preventScroll: true });
  }
  clearFilters.hidden = !filters.length;
}
failedFilter.onclick = () => {
  failedOnly = !failedOnly;
  applyCriteria();
};
document.querySelector("#filters").onclick = () => {
  timeSelect.value = canvasTimeRange.mode;
  showTimeInputs();
  renderFilters();
  dialog.showModal();
  const heading = dialog.querySelector("#filter-title, h2");
  if (heading) {
    heading.tabIndex = -1;
    heading.focus({ preventScroll: true });
  }
  for (const element of [dialog, dialog.querySelector("form"), dialog.querySelector(".filter-options")])
    if (element) element.scrollTop = 0;
};
function resetFilters() {
  failedOnly = false;
  canvasTimeRange = { mode: "all" };
  nextTimeBoundary = Infinity;
  timeSelect.value = "all";
  showTimeInputs();
  for (const values of Object.values(excluded)) values.clear();
  renderFilters();
  applyCriteria();
}
document.querySelector("#reset-filters").onclick = resetFilters;
clearFilters.onclick = resetFilters;
