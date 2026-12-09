const ns = "http://www.w3.org/2000/svg",
  forest = document.querySelector("#forest"),
  runNodes = document.querySelector("#run-nodes"),
  plannerSlot = document.querySelector("#planner-slot"),
  planner = document.querySelector("#plant-node"),
  panel = document.querySelector("#details");

const activityEmoji = {
  thinking: "🤔", tool: "🛠️", writing: "🖋️", reading: "👀",
  "web search": "🕸️", waiting: "⏳", "subagent wait": "⏳", idle: "😴",
};

const outcomes = {
  failed: "Failed",
  waiting: "Waiting for approval",
  running: "In progress",
  finished: "Finished",
  paused: "Paused",
  idle: "Idle",
  unknown: "Not reported",
};
const health = {
  stale: "Stale connection",
  "possibly hung": "Possibly stalled",
};
const picked = new Set();
const foldedNodes = new Set();
const toggleBranches = document.querySelector("#toggle-branches");

let previousY = new Map();
let version = -1;
let capabilities = {};
let canvasOrigin;
function setCapabilities(snapshot) {
  capabilities = snapshot.capabilities || {};
  canvasOrigin = undefined;
  if (typeof snapshot.canvas_origin === "string" && URL.canParse(snapshot.canvas_origin)) {
    const url = new URL(snapshot.canvas_origin);
    if (["http:", "https:"].includes(url.protocol) && !url.username && !url.password) canvasOrigin = url.origin;
  }
  plannerSlot.toggleAttribute("hidden", !(capabilities.plant === true && canvasOrigin));
  if (plannerSlot.hasAttribute("hidden") && !plantPanel.hidden) {
    plantPanel.hidden = true;
    panel.hidden = false;
    showDetails(false);
  }
  if (!capabilities.management && deleteDialog.open) deleteDialog.close();
}
let nodes = new Map(),
  children = new Map(),
  selected,
  rememberedSelection,
  zoomIndex = 4,
  now = 0,
  history = [],
  historyState = "loading",
  historyRequest,
  historyRefreshPending = false,
  selectionNotice = "",
  focusedNode,
  connectionState = "connecting";
function svg(type, attrs, parent = runNodes, label) {
  const el = document.createElementNS(ns, type);
  for (const [k, v] of Object.entries(attrs)) el.setAttribute(k, v);
  if (label !== undefined) el.textContent = label;
  parent.append(el);
  return el;
}
function html(tag, label, parent) {
  const el = document.createElement(tag);
  el.textContent = label;
  parent.append(el);
  return el;
}
function conversationUrl(id) {
  if (canvasOrigin && typeof id === "string" && /^[a-zA-Z0-9_-]+$/.test(id))
    return new URL("/conversations/" + id, canvasOrigin).href;
}

function conversationLink(parent, url) {
  const link = html("a", "Open conversation ↗", parent);
  link.href = url;
  link.target = "_blank";
  link.rel = "noopener noreferrer";
  return link;
}

function ancestor(n) {
  const seen = new Set();
  while (n && !seen.has(n.id)) {
    const url = conversationUrl(n.conversation);
    if (url) return url;
    seen.add(n.id);
    n = nodes.get(n.parent);
  }
}
function inherited(n, key) {
  const seen = new Set();
  while (n && !seen.has(n.id)) {
    if (n[key]) return n[key];
    seen.add(n.id);
    n = nodes.get(n.parent);
  }
}
const types = { canvas: "Canvas", session: "Session", agent: "Agent" };
function type(n) {
  return n.id.split(":")[0];
}
function eligible(n) {
  return n?.topLevelCanvas === true && type(n) === "canvas" && Boolean(n.conversation);
}
function owner(n) {
  const seen = new Set();
  while (n && !seen.has(n.id)) {
    seen.add(n.id);
    if (type(n) === "canvas") return n;
    n = nodes.get(n.parent);
  }
}
function name(n) {
  return types[type(n)] + " · " + n.id.split(":").pop().slice(0, 12);
}
function short(text, limit) {
  return text.length > limit ? text.slice(0, limit - 1) + "…" : text;
}
function canvasTitleLabel(title) {
  return /(?:\.{3}|…)\s*$/.test(title) ? "Canvas title preview" : "Canvas title";
}
function context(n) {
  const canvas = owner(n);
  const title = canvas?.assignment;
  const summary = n.summary
    ? ["Recorded summary", n.summary]
    : n.assignment && type(n) === "agent"
      ? ["Agent assignment", n.assignment]
      : title
        ? [canvasTitleLabel(title), title]
        : ["Summary", "Unavailable"];
  const workspace = n.workspace || canvas?.workspace;
  const git = n.worktree ? n : canvas?.workspace === workspace ? canvas : null;
  return { canvas, summary, workspace, git };
}
