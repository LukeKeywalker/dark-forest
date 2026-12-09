const runPanel = document.querySelector("#run-panel");
const toggleDetails = document.querySelector("#toggle-details");
const expandInspector = document.querySelector("#expand-inspector");
const jumpHistory = document.querySelector("#jump-history");
const main = runPanel.closest("main");
const plantPanel = document.querySelector("#plant-panel");
let graphReturn;
function showDetails(open) {
  if (!open) setInspectorExpanded(false);
  if (!open && runPanel.contains(document.activeElement)) toggleDetails.focus();
  runPanel.inert = !open;
  planner?.setAttribute("aria-expanded", String(open && !plantPanel.hidden));
  main.classList.toggle("details-folded", !open);
  toggleDetails.setAttribute("aria-expanded", String(open));
  toggleDetails.title = open ? "Hide details" : "Show details";
  toggleDetails.setAttribute("aria-label", toggleDetails.title);
}
toggleDetails.onclick = () => showDetails(runPanel.inert);

const viewport = document.getElementById("viewport");
const narrowLayout = matchMedia("(max-width: 760px)");
const resizeDetails = document.querySelector("#resize-details");
if (resizeDetails) {
  const panelWidth = () => runPanel.getBoundingClientRect().width;
  const maxWidth = () => Math.floor(window.innerWidth * 0.6);
  function syncWidth() {
    resizeDetails.setAttribute("aria-valuemin", "280");
    resizeDetails.setAttribute("aria-valuemax", String(maxWidth()));
    resizeDetails.setAttribute("aria-valuenow", String(Math.round(panelWidth())));
  }
  function resizeTo(width) {
    main.style.setProperty("--preferred-inspector-width", Math.max(280, Math.min(maxWidth(), width)) + "px");
    syncWidth();
  }
  let startX, startWidth;
  resizeDetails.onpointerdown = event => {
    if (!event.isPrimary || event.button !== 0) return;
    startX = event.clientX;
    startWidth = panelWidth();
    resizeDetails.setPointerCapture(event.pointerId);
    main.classList.add("resizing-details");
  };
  resizeDetails.onpointermove = event => {
    if (resizeDetails.hasPointerCapture(event.pointerId)) resizeTo(startWidth + startX - event.clientX);
  };
  resizeDetails.onlostpointercapture = () => main.classList.remove("resizing-details");
  resizeDetails.onkeydown = event => {
    const widths = {ArrowLeft: panelWidth() + 16, ArrowRight: panelWidth() - 16, Home: 280, End: maxWidth()};
    if (!Object.hasOwn(widths, event.key)) return;
    event.preventDefault();
    resizeTo(widths[event.key]);
  };
  new ResizeObserver(syncWidth).observe(runPanel);
}
function setInspectorExpanded(expanded, restore = false) {
  if (expanded) graphReturn = { id: selected || focusedNode, x: viewport.scrollLeft, y: viewport.scrollTop };
  main.classList.toggle("inspector-expanded", expanded);
  expandInspector?.setAttribute("aria-expanded", String(expanded));
  if (expandInspector) expandInspector.textContent = expanded ? "Back to forest" : "Expand";
  if (!expanded && graphReturn) {
    const { id, x, y } = graphReturn;
    graphReturn = undefined;
    draw();
    viewport.scrollTo(x, y);
    if (restore) {
      const card = [...forest.querySelectorAll("[data-node]")]
        .find((item) => item.dataset.node === id);
      (card || viewport).focus({ preventScroll: true });
    }
  }
}
if (expandInspector) expandInspector.onclick = () =>
  setInspectorExpanded(!main.classList.contains("inspector-expanded"), true);
function syncHistoryJump() {
  const heading = panel.querySelector(".history-heading");
  if (!heading) return;
  const atHistory = heading.getBoundingClientRect().top <=
    runPanel.querySelector(".run-header").getBoundingClientRect().bottom + 12;
  if (jumpHistory.getAttribute("aria-label") === (atHistory ? "Go to run overview" : "Go to event history")) return;
  jumpHistory.textContent = atHistory ? "Overview" : "History";
  jumpHistory.setAttribute("aria-label", atHistory ? "Go to run overview" : "Go to event history");
  jumpHistory.setAttribute("aria-controls", atHistory ? "details" : "run-history");
}
function scrollInInspector(target, alignStart = false) {
  const bounds = target.getBoundingClientRect();
  const header = runPanel.querySelector(".run-header").getBoundingClientRect();
  const top = header.bottom + 5;
  const bottom = Math.min(innerHeight, runPanel.getBoundingClientRect().bottom) - 5;
  if (alignStart || bounds.top < top) runPanel.scrollTop += bounds.top - top;
  else if (bounds.bottom > bottom) runPanel.scrollTop += bounds.bottom - bottom;
}
jumpHistory.onclick = () => {
  const showHistory = jumpHistory.getAttribute("aria-controls") === "run-history";
  if (showHistory && narrowLayout.matches && !main.classList.contains("inspector-expanded"))
    setInspectorExpanded(true);
  const target = panel.querySelector(showHistory ? ".history-heading" : ".run-title");
  if (!target) return;
  target.focus({preventScroll: true});
  scrollInInspector(target, true);
  syncHistoryJump();
};
runPanel.addEventListener("scroll", syncHistoryJump, {passive: true});

function totals(n) {
  const list = [n];
  for (let i = 0; i < list.length; i++)
    list.push(...(children.get(list[i].id) || []));
  return ["input", "output"]
    .map((k) => {
      const values = list.filter((v) => v[k] != null);
      return values.length
        ? values.reduce((s, v) => s + v[k], 0).toLocaleString() +
            (values.length < list.length ? " measured" : "")
        : "Unavailable";
    })
    .join(" / ");
}

function restoreFocus(container, key, fallback) {
  if (!key) return;
  const destination = [...container.querySelectorAll("[data-focus]")]
    .find((item) => item.dataset.focus === key);
  (destination || fallback)?.focus({ preventScroll: true });
}
function disclosure(parent, key, label, open) {
  const box = html("details", "", parent);
  box.dataset.disclosure = key;
  box.open = Boolean(open);
  const summary = html("summary", label, box);
  summary.dataset.focus = key;
  return box;
}

function details() {
  if (plantPanel && !plantPanel.hidden) return;
  const { targets } = syncActions();
  jumpHistory.hidden = !selected || Boolean(picked.size);
  const inspectedRun = document.querySelector("#inspected-run");
  inspectedRun.hidden = jumpHistory.hidden;
  if (picked.size) {
    panel.dataset.node = "";
    panel.replaceChildren();
    html("p", counted(targets.size, "conversation"), panel);
    const list = html("ul", "", panel);
    for (const [id, canvas] of targets) html("li", canvas.assignment || id, list);
    return;
  }
  const n = nodes.get(selected);
  const sameRun = Boolean(n && panel.dataset.node === n.id);
  const saved = new Map(sameRun ? [...panel.querySelectorAll("details")].map((box) => [
    box.dataset.disclosure, box.open,
  ]) : []);
  const focusInPanel = panel.contains(document.activeElement);
  const active = focusInPanel ? document.activeElement.dataset.focus : undefined;
  const savedInvestigation = sameRun && panel.querySelector(".failure-investigation");
  const savedHistory = sameRun && panel.querySelector("#run-history");
  const anchor = savedHistory && historyAnchor();
  panel.replaceChildren();
  panel.dataset.node = n?.id || "";
  if (!n) {
    const message = html("p", selectionNotice || "Select a run to inspect it.", panel);
    if (focusInPanel) {
      message.tabIndex = -1;
      message.focus({ preventScroll: true });
    }
    return;
  }
  const { canvas, summary, workspace, git } = context(n);
  inspectedRun.textContent = summary[1] === "Unavailable" ? name(n) : summary[1];
  inspectedRun.title = inspectedRun.textContent;
  const heading = html("h3", summary[1] === "Unavailable" ? name(n) : summary[1], panel);
  heading.className = "run-title";
  heading.title = summary[0];
  heading.tabIndex = -1;
  if (summary[0] === "Canvas title preview") html("p", summary[0], panel);
  const result = outcome(n);
  const [, tone] = status(n);
  const outcomeLine = html("strong", outcomes[result], panel);
  outcomeLine.className = "inspector-outcome status-" + tone;
  const identity = html("p", name(n), panel);
  identity.className = "inspector-identity";
  const url = ancestor(n);
  if (url) {
    const link = conversationLink(panel, url);
    link.dataset.focus = "conversation";
    link.onclick = () => showDetails(false);
    link.onauxclick = (event) => {
      if (event.button === 1) showDetails(false);
    };
  } else html("p", "Conversation link unavailable.", panel);
  if (result === "failed") {
    const investigation = savedInvestigation || html("section", "", panel);
    investigation.className = "failure-investigation";
    if (savedInvestigation) panel.append(investigation);
  } else if (health[n.badge]) {
    const explanation = n.badge === "stale"
      ? "Stale connection. The dashboard has stopped receiving timely updates."
      : "Possibly stalled. The run has not reported progress recently.";
    html("p", explanation, panel);
  }
  function field(group, key, value) {
    html("dt", key, group);
    return html("dd", value ?? "Unavailable", group);
  }
  const timing = html("dl", "", panel);
  timing.className = "run-timing";
  const activeRun = ["running", "waiting"].includes(result);
  field(timing, "Last reported activity", activities[action(n)]);
  field(timing, "First reported", date(n.born));
  const elapsedEnd = activeRun ? now : n.progress;
  const elapsed = field(timing, "Elapsed", elapsedEnd == null ? null : elapsedTime(n.born, elapsedEnd));
  if (activeRun) elapsed.dataset.start = n.born;
  field(timing, "Last progress", date(n.progress));
  const directChildren = children.get(n.id) || [];
  if (directChildren.length) {
    const branch = disclosure(panel, "child-runs", "Direct child runs (" + directChildren.length + ")", saved.get("child-runs"));
    const list = html("ul", "", branch);
    list.className = "child-runs";
    for (const child of directChildren) {
      const { summary: childSummary } = context(child);
      const title = childSummary[1] === "Unavailable" ? name(child) : childSummary[1] + " · " + name(child);
      const item = html("li", "", list);
      const button = html("button", title + " · " + status(child)[0], item);
      button.type = "button";
      button.dataset.focus = child.id;
      button.disabled = !matchesFilters(child);
      if (button.disabled) html("span", " Outside current search or filters", item);
      button.onclick = () => {
        select(child);
        panel.querySelector(".run-title")?.focus({ preventScroll: true });
      };
      html("small", "Branch input / output tokens: " + totals(child), item);
    }
  }
  const usage = disclosure(panel, "branch-tokens", "Token usage", saved.get("branch-tokens"));
  const usageFields = html("dl", "", usage);
  field(usageFields, "Direct input (including cache) / output tokens",
    (n.input ?? "Unavailable") + " / " + (n.output ?? "Unavailable"));
  field(usageFields, "Branch input / output tokens", totals(n));
  if (savedHistory) {
    panel.append(savedHistory);
    if (result === "failed") renderInvestigation(n, investigationEvents(history));
  } else {
    const historySection = html("div", "", panel);
    historySection.id = "run-history";
    renderHistory();
    runPanel.scrollTop = 0;
  }
  const technical = disclosure(panel, "technical", "Technical details", saved.get("technical"));
  technical.className = "technical-details";
  const info = html("dl", "", technical);
  field(info, "Node ID", n.id);
  field(info, "Last heartbeat", date(n.contact));
  field(info, "Owning Canvas", canvas?.conversation || canvas?.id);
  field(info, n.workspace ? "Workspace" : "Canvas workspace", workspace);
  field(info, "Git worktree", git?.worktree);
  field(info, "Recorded Git branch", n.branch);
  field(info, "Git revision", git?.revision);
  field(info, "Git observed at", git?.git_observed_at);
  field(info, "Model" + (type(n) === "canvas" ? " (Canvas selection)" : ""), n.model);
  field(info, "Canvas profile", canvas?.profile);
  const assignment = inherited(n, "assignment");
  field(info, assignment && assignment === canvas?.assignment &&
    (n === canvas || !n.assignment) ? canvasTitleLabel(assignment) : "Assignment", assignment);
  field(info, "Profile", inherited(n, "profile"));
  if (type(n) !== "canvas") {
    const remaining = contextRemaining(n);
    field(info, "Context remaining", remaining === null
      ? null
      : Math.round(remaining * 100) + "% (" + Math.max(0, n.capacity - n.used).toLocaleString() + " tokens)");
    field(info, "Context capacity", n.capacity?.toLocaleString());
  }
  field(info, "Reading time", n.read_seconds == null ? null : n.read_seconds + " s");
  field(info, "Generation speed", n.tokens_per_second == null ? null : n.tokens_per_second + " tokens/s");
  if (sameRun && focusInPanel)
    restoreFocus(panel, active || "run-heading", heading);
  restoreHistoryAnchor(anchor);
  syncHistoryJump();
}
