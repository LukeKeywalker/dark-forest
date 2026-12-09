function update(s) {
  const previous = nodes.get(selected);
  now = s.time;
  snapshotClockOffset = now - Date.now() / 1000;
  nodes = new Map(s.nodes.map((n) => [n.id, n]));
  refreshTimeBounds(now);
  children = new Map();
  for (const n of nodes.values()) {
    if (!children.has(n.parent)) children.set(n.parent, []);
    children.get(n.parent).push(n);
  }
  for (const list of children.values())
    list.sort((a, b) => a.born - b.born || a.id.localeCompare(b.id));
  const selectionChanged = reconcileSelection();
  const current = nodes.get(selected);
  const outcomeChanged = !selectionChanged && previous && current && outcome(previous) !== outcome(current);
  draw();
  if (dialog.open) renderFilters();
  details();
  if (selected && (version !== s.version || historyState === "loading" || outcomeChanged)) refreshHistory(nodes.get(selected));
  version = s.version;
}

const connection = document.querySelector("#connection");
const feed = new EventSource("./events");
feed.onmessage = (e) => {
  const recovered = connectionState === "disconnected";
  if (connectionState !== "live") connection.textContent = "Live";
  connectionState = "live";
  const snapshot = JSON.parse(e.data);
  setCapabilities(snapshot);
  update(snapshot);
  if (recovered && selected && historyState === "error" && !historyRequest)
    refreshHistory(nodes.get(selected));
};
feed.onerror = () => {
  if (connectionState === "disconnected") return;
  connectionState = "disconnected";
  connection.textContent = nodes.size ? "Disconnected · showing last update" : "Disconnected · reconnecting";
  if (!nodes.size) draw();
};
draw();
details();

narrowLayout.addEventListener("change", () => {
  if (!narrowLayout.matches && main.classList.contains("inspector-expanded")) setInspectorExpanded(false, true);
  else draw();
});
let previousViewportWidth = viewport.clientWidth;
new ResizeObserver(() => {
  const width = viewport.clientWidth;
  if (width === previousViewportWidth) return;
  previousViewportWidth = width;
  if (narrowLayout.matches) draw();
}).observe(viewport);

setInterval(() => {
  const clock = rangeNow();
  if (clock >= nextTimeBoundary) {
    refreshTimeBounds(clock);
    applyCriteria();
  }
  if (connectionState === "live") {
    const labels = [];
    for (const row of forest.querySelectorAll(".card-runtime")) {
      const card = row.closest("[data-node]");
      const n = nodes.get(card?.dataset.node);
      if (!n || !["running", "waiting"].includes(n.state)) continue;
      const label = canvasRunTime(n, clock);
      const old = row.querySelector("title").textContent;
      if (label === old) continue;
      row.firstChild.data = label;
      row.querySelector("title").textContent = label;
      labels.push({el: row, width: Number(row.dataset.textWidth)});
      card.setAttribute("aria-label", card.getAttribute("aria-label").replace(old, label));
    }
    fitCardLabels(labels);
  }
  const el = panel.querySelector("[data-start]");
  if (el && connectionState === "live")
    el.textContent = elapsedTime(Number(el.dataset.start), Date.now() / 1000);
}, 1000);

if (planner) {
  setupPlantTree();
  new ResizeObserver(() => draw()).observe(planner);
}
