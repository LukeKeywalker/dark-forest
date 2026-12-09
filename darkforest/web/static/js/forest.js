let marquee;
let consumeDragClick = false;
let touchPress;
let ignoreTouchClick = false;
viewport.addEventListener("pointerdown", (event) => {
  ignoreTouchClick = false;
  touchPress = undefined;
  if (event.pointerType !== "touch" || !event.isPrimary) return;
  const id = event.target.closest("[data-node]")?.dataset.node;
  if (eligible(nodes.get(id))) touchPress = {
    id, pointer: event.pointerId, x: event.clientX, y: event.clientY, time: event.timeStamp,
  };
});
viewport.addEventListener("pointermove", (event) => {
  if (touchPress?.pointer === event.pointerId &&
      Math.hypot(event.clientX - touchPress.x, event.clientY - touchPress.y) > 8) touchPress = undefined;
});
viewport.addEventListener("pointercancel", () => { touchPress = undefined; });
viewport.addEventListener("contextmenu", (event) => {
  if (touchPress) event.preventDefault();
});
viewport.addEventListener("pointerup", (event) => {
  const press = touchPress;
  touchPress = undefined;
  if (press?.pointer !== event.pointerId || event.timeStamp - press.time < 450) return;
  const n = nodes.get(press.id);
  if (!eligible(n) || !matchesFilters(n)) return;
  ignoreTouchClick = true;
  select(n, { ctrlKey: true });
});
viewport.addEventListener("click", (event) => {
  if (ignoreTouchClick && event.detail) {
    event.stopImmediatePropagation();
    ignoreTouchClick = false;
  }
}, true);
function forestPoint(event) {
  const bounds = viewport.getBoundingClientRect();
  const x = Math.max(0, Math.min(viewport.clientWidth, event.clientX - bounds.left - viewport.clientLeft));
  const y = Math.max(0, Math.min(viewport.clientHeight, event.clientY - bounds.top - viewport.clientTop));
  return { x: x + viewport.scrollLeft, y: y + viewport.scrollTop };
}
viewport.addEventListener("pointerdown", (event) => {
  consumeDragClick = false;
  if (event.button !== 0 || event.pointerType !== "mouse" || event.target.closest("[data-node], #plant-node") || marquee) return;
  marquee = { id: event.pointerId, start: forestPoint(event), add: event.ctrlKey || event.metaKey };
  viewport.setPointerCapture(event.pointerId);
});
function drawMarquee(event) {
  const end = forestPoint(event);
  const { start } = marquee;
  if (!marquee.box) {
    if (Math.hypot(end.x - start.x, end.y - start.y) < 5) return;
    marquee.box = document.createElement("div");
    marquee.box.className = "selection-box";
    marquee.box.setAttribute("aria-hidden", "true");
    viewport.append(marquee.box);
  }
  Object.assign(marquee.box.style, {
    left: Math.min(start.x, end.x) + "px", top: Math.min(start.y, end.y) + "px",
    width: Math.abs(start.x - end.x) + "px", height: Math.abs(start.y - end.y) + "px",
  });
}
viewport.addEventListener("pointermove", (event) => {
  if (event.pointerId === marquee?.id) drawMarquee(event);
});
function finishMarquee(event) {
  if (event.pointerId !== marquee?.id) return;
  if (event.type === "pointerup") drawMarquee(event);
  const { box, add } = marquee;
  marquee = undefined;
  if (!box) return;
  const rect = box.getBoundingClientRect();
  box.remove();
  if (event.type !== "pointerup") return;
  consumeDragClick = true;
  const hits = [];
  for (const card of forest.querySelectorAll("[data-node]")) {
    const node = nodes.get(card.dataset.node);
    if (!eligible(node) || !matchesFilters(node)) continue;
    const bounds = card.querySelector(".shell").getBoundingClientRect();
    if (bounds.left <= rect.right && bounds.right >= rect.left &&
        bounds.top <= rect.bottom && bounds.bottom >= rect.top) hits.push(node.id);
  }
  const ids = add ? currentCanvases() : new Set();
  for (const id of hits) ids.add(id);
  selectCanvases(ids);
}
for (const event of ["pointerup", "pointercancel", "lostpointercapture"])
  viewport.addEventListener(event, finishMarquee);

viewport.addEventListener("click", (event) => {
  if (consumeDragClick) { consumeDragClick = false; return; }
  if (event.button === 0 && !event.target.closest("[data-node], #plant-node")) selectCanvases(new Set());
});

let pan = null;
viewport.addEventListener("pointerdown", (e) => {
  if (e.button !== 1 || pan) return;
  e.preventDefault();
  viewport.setPointerCapture(e.pointerId);
  pan = {
    id: e.pointerId,
    x: e.clientX,
    y: e.clientY,
    left: viewport.scrollLeft,
    top: viewport.scrollTop,
  };
  viewport.classList.add("panning");
});
function endPan(e) {
  if (e.pointerId !== pan?.id) return;
  pan = null;
  viewport.classList.remove("panning");
  if (viewport.hasPointerCapture(e.pointerId))
    viewport.releasePointerCapture(e.pointerId);
}
viewport.addEventListener("pointermove", (e) => {
  if (e.pointerId !== pan?.id) return;
  if (!(e.buttons & 4)) {
    endPan(e);
    return;
  }
  viewport.scrollTo(pan.left + pan.x - e.clientX, pan.top + pan.y - e.clientY);
});
for (const event of ["pointerup", "pointercancel", "lostpointercapture"])
  viewport.addEventListener(event, endPan);
viewport.addEventListener("auxclick", (e) => {
  if (e.button === 1) e.preventDefault();
});

function reconcileSelection() {
  if (picked.size) {
    for (const id of picked) {
      const n = nodes.get(id);
      if (!eligible(n) || !matchesFilters(n)) picked.delete(id);
    }
    if (picked.size > 1) return false;
    rememberedSelection = picked.values().next().value;
    picked.clear();
  }
  if (!rememberedSelection && !selected) return false;
  const removed = rememberedSelection && !nodes.has(rememberedSelection);
  const run = nodes.get(rememberedSelection);
  if (!run) rememberedSelection = undefined;
  const next = run && matchesFilters(run) ? run.id : undefined;
  selectionNotice = next ? "" : run
    ? "The selected run is hidden by the current filters."
    : removed ? "The selected run is no longer available." : "";
  if (selected === next) return false;
  selected = next;
  resetHistory();
  return true;
}
function applyCriteria({selectionOnly = false} = {}) {
  selectionNotice = "";
  const changed = reconcileSelection();
  if (selectionOnly) {
    for (const [id, {card}] of paintedBranches) {
      const pressed = id === selected || picked.has(id);
      if (card.classList.contains("selected") === pressed) continue;
      card.classList.toggle("selected", pressed);
      card.setAttribute("aria-pressed", String(pressed));
    }
    syncFilterSummaryText();
  } else draw();
  details();
  if (changed && selected) refreshHistory(nodes.get(selected));
}
function currentCanvases() {
  const ids = new Set(picked);
  if (eligible(nodes.get(selected))) ids.add(selected);
  return ids;
}
function selectCanvases(ids) {
  if (plantPanel) plantPanel.hidden = true;
  panel.hidden = false;
  picked.clear();
  rememberedSelection = undefined;
  if (ids.size === 1) rememberedSelection = ids.values().next().value;
  else for (const id of ids) picked.add(id);
  if (picked.size && selected) {
    selected = undefined;
    resetHistory();
  }
  managementStatus.textContent = "";
  showDetails(ids.size > 0);
  applyCriteria({selectionOnly: true});
}
function select(n, event) {
  if (plantPanel) plantPanel.hidden = true;
  panel.hidden = false;
  n = nodes.get(n.id);
  if (!n) return;
  const toggle = event?.ctrlKey || event?.metaKey;
  if (toggle && !eligible(n)) return;
  if (!matchesFilters(n)) {
    selectionNotice = "This ancestor is outside the current search or filters.";
    syncFilterSummaryText();
    showDetails(true);
    details();
    return;
  }
  if (toggle) {
    const ids = currentCanvases();
    if (ids.has(n.id)) ids.delete(n.id);
    else ids.add(n.id);
    selectCanvases(ids);
    return;
  }
  picked.clear();
  rememberedSelection = n.id;
  managementStatus.textContent = "";
  showDetails(true);
  applyCriteria({selectionOnly: true});
}

const zoomLevels = [
  0.4, 0.55, 0.7, 0.85, 1, 1.15, 1.3, 1.45, 1.6, 1.75, 1.9, 2,
];

function status(n) {
  const result = outcome(n);
  if (result === "failed") return ["Failed", "failure"];
  if (health[n.badge]) return [outcomes[result], "warning"];
  if (result === "waiting") return [outcomes.waiting, "warning"];
  return [outcomes[result], "normal"];
}
function priorityRank(n) {
  if (outcome(n) === "failed") return 0;
  if (health[n.badge]) return 1;
  if (["waiting", "paused"].includes(outcome(n))) return 2;
  if (outcome(n) === "running") return 3;
  return 4;
}
function canvasRunTime(n, at) {
  if (!Number.isFinite(n.run_seconds)) return "Run time unavailable";
  const ticking = connectionState === "live" && ["running", "waiting"].includes(n.state);
  const seconds = n.run_seconds + (ticking ? Math.max(0, at - now) : 0);
  return "Run time " + elapsedTime(0, seconds);
}
function contextRemaining(n) {
  if (!n || !Number.isFinite(n.used) || !Number.isFinite(n.capacity) || n.capacity <= 0)
    return null;
  return Math.max(0, Math.min(1, 1 - n.used / n.capacity));
}
function fitCardLabels(labels) {
  // Measure the whole forest between writes so each pass needs just one layout.
  const clipped = labels.filter(({el, width}) => el.getComputedTextLength() > width)
    .map(({el, width}) => {
      const text = el.firstChild;
      const chars = Array.from(text.data);
      return {el, width, text, chars, low: 0, high: chars.length - 1};
    });
  let pending = clipped.filter(label => label.low < label.high);
  while (pending.length) {
    for (const label of pending) {
      label.mid = Math.ceil((label.low + label.high) / 2);
      label.text.data = label.chars.slice(0, label.mid).join("") + "…";
    }
    for (const label of pending) {
      if (label.el.getComputedTextLength() <= label.width) label.low = label.mid;
      else label.high = label.mid - 1;
    }
    pending = pending.filter(label => label.low < label.high);
  }
  for (const {text, chars, low} of clipped)
    text.data = chars.slice(0, low).join("") + "…";
}
function meter(g, fraction, x, y, width, height, label) {
  const group = svg("g", { class: "meter", "aria-label": label, role: "img" }, g);
  svg("title", {}, group, label);
  svg("rect", { x, y, width, height, rx: 4, class: "tank" }, group);
  const fuelHeight = fraction * (height - 4);
  if (fuelHeight > 0) svg("rect", {
    x: x + 2, y: y + height - 2 - fuelHeight, width: width - 4, height: fuelHeight,
    rx: 2, class: "fuel",
  }, group);
}
function drawActivityTile(parent, tileX, tileTop, tileWidth, tileHeight, glyph, label, iconOnly, showDetails) {
  const tile = svg("g", { class: "action-tile", "aria-hidden": "true" }, parent);
  svg("rect", { x: tileX, y: tileTop, width: tileWidth, height: tileHeight, rx: 4, class: "action-square" }, tile);
  const tileCenter = tileX + tileWidth / 2;
  const compactVerticalPadding = 6;
  const compactSize = Math.min(tileWidth, tileHeight - 2 * compactVerticalPadding);
  if (glyph && document.documentElement.dataset.theme !== "forest") {
    const size = iconOnly ? compactSize : 40;
    svg("image", {
      x: tileCenter - size / 2, y: tileTop + (tileHeight - size) / 2 - (showDetails ? 7 : 0),
      width: size, height: size, href: themedGlyph(glyph, document.documentElement.dataset.theme),
    }, tile);
  } else {
    // Native emoji ink sits slightly above the SVG central baseline.
    const baselineOffset = iconOnly ? compactSize * 0.035 : showDetails ? 5 : 11;
    svg("text", {
      x: tileCenter, y: tileTop + tileHeight / 2 + baselineOffset, "text-anchor": "middle",
      ...(iconOnly ? { style: "font-size: " + compactSize + "px", "dominant-baseline": "central" } : { class: "action-glyph" }),
    }, tile, glyph || "—");
  }
  if (showDetails) svg("text", {
    x: tileCenter, y: tileTop + tileHeight - 7, "text-anchor": "middle", class: "action-label",
  }, tile, label);
}
// Keep the last painted geometry so a second click can reverse a fold mid-flight.
let paintedBranches = new Map();
let foldFrame = 0;
let foldAnchorId;
let graphWidth = 0, graphHeight = 0;
const reduceForestMotion = matchMedia("(prefers-reduced-motion: reduce)");

function draw(animateFold = false) {
  if (main.classList.contains("inspector-expanded")) return;
  const labels = [];
  function cardText(g, text, x, y, width, cls, description = text) {
    const el = svg("text", { x, y, class: cls }, g, short(text, 60));
    svg("title", {}, el, description);
    labels.push({el, width});
    return el;
  }
  const scroll = [viewport.scrollLeft, viewport.scrollTop];
  const active = forest.contains(document.activeElement) && document.activeElement.closest("[data-node]")?.dataset.node;
  const activeFold = document.activeElement?.dataset.fold;
  const previous = paintedBranches;
  const animate = (animateFold === true || foldFrame !== 0) && !reduceForestMotion.matches;
  cancelAnimationFrame(foldFrame);
  foldFrame = 0;
  const zoom = zoomLevels[zoomIndex];
  const oldWidth = graphWidth, oldHeight = graphHeight;
  const oldAnchor = previous.get(foldAnchorId);
  // Save the painted position, including any scroll or padding from an earlier fold.
  const box = forest.viewBox.baseVal;
  const anchorSpot = oldAnchor && {
    x: (oldAnchor.x - box.x) * zoom - scroll[0],
    y: (oldAnchor.y - box.y) * zoom - scroll[1],
  };
  runNodes.replaceChildren();
  let next = 0,
    maxDepth = 0;
  const pts = new Map(),
    bounds = new Map(),
    levels = new Map();
  const mobile = narrowLayout.matches;
  const iconOnly = zoom < 0.7;
  const showDetails = zoom >= 0.85;
  const expanded = zoom > 1;
  const headerHeight = iconOnly ? 0 : 32 / zoom;
  const tileHeight = iconOnly ? 59 : showDetails ? 71 : 44 / zoom;
  const bodyHeight = showDetails ? Math.max(tileHeight, 36 / zoom + 35) : tileHeight;
  const cardHeight = headerHeight + bodyHeight + (expanded ? 123 : 2);
  forest.style.setProperty("--node-label-size", (14 / zoom) + "px");
  const mobileWidth = Math.max(1, viewport.clientWidth);
  const inset = mobile ? 8 : 20;
  const indentation = 12;
  const foldWidth = 16;
  const foldHeight = 32;
  const expandTouchTarget = zoom < 1 && matchMedia("(any-pointer: coarse)").matches;
  const minTouchSize = expandTouchTarget ? 44 / zoom : 0;
  const hitWidth = Math.max(26, minTouchSize);
  const hitHeight = Math.max(52, minTouchSize);
  // Leave a small input boundary at reduced zoom so near-edge taps still select the card.
  const hitInset = expandTouchTarget ? 4 / zoom : 0;
  const extraWidth = hitInset + hitWidth - foldWidth;
  const step = Math.max(cardHeight + (mobile ? 11 : 17), minTouchSize + 6);
  const treeGap = mobile ? 32 : 48;
  const width = mobile ? mobileWidth - inset * 2 - 26 : iconOnly ? 104 : 300;
  // The planner keeps its DOM (and input focus) while live run nodes redraw.
  const plannerWidth = mobile ? width : 300;
  plannerSlot.setAttribute("x", inset);
  plannerSlot.setAttribute("width", plannerWidth);
  const plannerTile = planner.querySelector("svg");
  plannerTile.replaceChildren();
  drawActivityTile(plannerTile, 0, 0, 84, 71, "🌲", "New", false, true);
  const plannerHeight = planner.offsetHeight;
  plannerSlot.setAttribute("height", plannerHeight);
  // Each run row already contributes half its unused height above its card.
  // A run shell paints half its 3-unit stroke outside the row. The planner border is inside.
  const rowClearance = step - cardHeight - 3;
  const plannerTop = (treeGap + rowClearance) / 2;
  plannerSlot.setAttribute("y", plannerTop);
  const firstRowY = plannerSlot.hasAttribute("hidden") ? plannerTop : plannerTop + plannerHeight + rowClearance / 2 + treeGap;
  const lane = width + foldWidth + Math.max(32, extraWidth + 4);
  const cardWidth = (depth) => width - (mobile ? Math.min(depth, 3) * indentation : 0);
  const visible = new Set(),
    matched = new Set(),
    priority = new Map();
  for (const n of nodes.values()) {
    if (!matchesFilters(n)) continue;
    matched.add(n.id);
    const rank = priorityRank(n);
    let a = n;
    while (a && matchesCanvasTime(a) && (!priority.has(a.id) || rank < priority.get(a.id))) {
      visible.add(a.id);
      priority.set(a.id, rank);
      a = nodes.get(a.parent);
    }
  }
  updateFilterSummary(matched, visible);
  const branchIds = new Set();
  for (const id of visible) {
    const parent = nodes.get(id).parent;
    if (visible.has(parent)) branchIds.add(parent);
  }
  const expandAll = [...branchIds].some(id => foldedNodes.has(id));
  toggleBranches.disabled = branchIds.size === 0;
  toggleBranches.textContent = expandAll ? "Expand all" : "Collapse all";
  toggleBranches.onclick = () => {
    foldAnchorId = undefined;
    for (const id of branchIds) {
      if (expandAll) foldedNodes.delete(id);
      else foldedNodes.add(id);
    }
    draw(true);
  };
  function compareBranches(a, b) {
    const canvasA = type(a) === "canvas", canvasB = type(b) === "canvas";
    if (canvasA !== canvasB) return canvasA ? -1 : 1;
    if (canvasA) {
      const startA = Number.isFinite(a.born) ? a.born : -Infinity;
      const startB = Number.isFinite(b.born) ? b.born : -Infinity;
      return startB - startA || a.id.localeCompare(b.id);
    }
    return priority.get(a.id) - priority.get(b.id) ||
      a.born - b.born || a.id.localeCompare(b.id);
  }
  function visibleChildren(id) {
    return (children.get(id) || []).filter((k) => visible.has(k.id)).sort(compareBranches);
  }
  function place(n, depth) {
    const start = next,
      kids = foldedNodes.has(n.id) ? [] : visibleChildren(n.id);
    let y;
    if (mobile) {
      y = step * next++ + step / 2;
      pts.set(n.id, [inset + Math.min(depth, 3) * indentation, y, depth]);
      for (const child of kids) place(child, depth + 1);
      return y;
    }
    if (kids.length) {
      const ys = kids.map((k) => place(k, depth + 1));
      y = (ys[0] + ys[ys.length - 1]) / 2;
    } else y = step * next++ + step / 2;
    bounds.set(n.id, [start * step + step / 2 - 3, Math.max(start, next - 1) * step + step / 2 + 3]);
    if (!levels.has(depth)) levels.set(depth, []);
    levels.get(depth).push(n.id);
    pts.set(n.id, [inset + depth * lane, y, depth]);
    maxDepth = Math.max(maxDepth, depth);
    return y;
  }
  for (const n of [...nodes.values()]
    .filter((n) => visible.has(n.id) && !visible.has(n.parent))
    .sort(compareBranches)) {
    // The placement cursor is measured in rows.
    if (next > 0) next += treeGap / step;
    place(n, 0);
  }
  // Each subtree owns a disjoint vertical interval. Relax towards its prior position
  // inside that interval, keeping neighbors at least one card height apart.
  for (const ids of levels.values()) {
    let prev = -Infinity;
    for (const id of ids) {
      const point = pts.get(id),
        [lo, hi] = bounds.get(id);
      const target = previousY.get(id) ?? point[1];
      point[1] = Math.min(
        hi,
        Math.max(lo, prev + step - 6, point[1] * 0.8 + target * 0.2),
      );
      prev = point[1];
    }
  }
  if (!mobile) previousY = new Map([...pts].map(([id, p]) => [id, p[1]]));
  for (const point of pts.values()) point[1] += firstRowY;
  const runWidth = mobile ? mobileWidth + hitInset + hitWidth - 26 : pts.size ? width + inset * 2 + foldWidth + extraWidth + lane * maxDepth : 350;
  const w = Math.max(runWidth, plannerWidth + 2 * inset);
  const h = firstRowY + Math.max(pts.size ? 0 : 50, next * step);
  forest.classList.toggle("mobile-forest", mobile);
  if (!pts.has(foldAnchorId)) foldAnchorId = undefined;
  const viewportWidth = viewport.offsetWidth, viewportHeight = viewport.offsetHeight;
  let lastScrollX = scroll[0], lastScrollY = scroll[1];
  let firstSize = true;
  function sizeForest(width, height, anchor) {
    graphWidth = width;
    graphHeight = height;
    let left = 0, top = 0;
    let x = scroll[0], y = scroll[1];
    if (anchor && anchorSpot) {
      // Preserve deliberate scrolling between frames, including a mid-fold pan.
      anchorSpot.x -= viewport.scrollLeft - lastScrollX;
      anchorSpot.y -= viewport.scrollTop - lastScrollY;
      x = anchor.x * zoom - anchorSpot.x;
      y = anchor.y * zoom - anchorSpot.y;
      // Extend the canvas at either edge when the browser would clamp scrolling.
      // Put fractional scroll pixels in the SVG origin for subpixel stability.
      const scrollX = Math.max(0, Math.ceil(x)), scrollY = Math.max(0, Math.ceil(y));
      left = (x - scrollX) / zoom;
      top = (y - scrollY) / zoom;
      width = Math.max(width, (x + viewportWidth) / zoom) - left;
      height = Math.max(height, (y + viewportHeight) / zoom) - top;
      x = scrollX;
      y = scrollY;
    }
    forest.setAttribute("viewBox", `${left} ${top} ${width} ${height}`);
    forest.setAttribute("width", width * zoom);
    forest.setAttribute("height", height * zoom);
    if (firstSize || anchor) viewport.scrollTo(x, y);
    firstSize = false;
    if (anchor) {
      lastScrollX = viewport.scrollLeft;
      lastScrollY = viewport.scrollTop;
    }
  }
  const branchPaint = new Map([...branchIds].map((id, i) => [id, "branch-color-" + i]));
  const links = new Map();
  function connect(link, x, y, px, py, parentDepth) {
    // Tuck the connector five screen pixels under the fold at every zoom level.
    const sourceX = px + cardWidth(parentDepth) + foldWidth - 5 / zoom;
    link.setAttribute("d", mobile
      ? `M ${sourceX - foldWidth / 2} ${py} V ${py + step / 2} H ${px - 4} V ${y} H ${x}`
      : `M ${sourceX} ${py} C ${sourceX + 16} ${py} ${x - 16} ${y} ${x} ${y}`);
  }
  for (const [id, [x, y]] of pts) {
    const parentId = nodes.get(id).parent;
    const par = pts.get(parentId);
    if (!par) continue;
    const link = svg("path", { class: "parent-connector", stroke: "url(#" + branchPaint.get(parentId) + ")" });
    links.set(id, link);
    connect(link, x, y, ...par);
  }
  const order = [...pts.keys()].sort((a, b) =>
    pts.get(a)[1] - pts.get(b)[1] || pts.get(a)[0] - pts.get(b)[0],
  );
  if (!pts.has(focusedNode)) focusedNode = pts.has(selected) ? selected : order[0];
  const folds = new Map();
  const cards = new Map();
  function focusCard(id) {
    const card = cards.get(id);
    if (!card) return;
    cards.get(focusedNode)?.setAttribute("tabindex", "-1");
    focusedNode = id;
    card.setAttribute("tabindex", "0");
    card.focus();
  }
  for (const id of order) {
    const [x, y, depth] = pts.get(id);
    const availableWidth = cardWidth(depth);
    const n = nodes.get(id),
      g = svg("g", {
        transform: "translate(" + x + "," + (y - cardHeight / 2) + ")",
        class: type(n) + ((picked.has(id) || id === selected) ? " selected" : ""),
        role: "button",
        tabindex: id === focusedNode ? 0 : -1,
        "aria-pressed": String(picked.has(id) || id === selected),
        "data-node": id,
        "data-depth": depth,
        "data-parent": pts.has(n.parent) ? n.parent : "",
      });
    cards.set(id, g);
    const { canvas, summary, workspace, git } = context(n);
    const title = summary[1] === "Unavailable" ? name(n) : summary[1];
    const [statusText, tone] = status(n);
    const contextOnly = !matched.has(id);
    const isCanvas = type(n) === "canvas";
    const remaining = isCanvas ? null : contextRemaining(n);
    const runTime = isCanvas ? canvasRunTime(n, rangeNow()) : null;
    const contextText = remaining === null ? "Context unavailable" : Math.round(remaining * 100) + "% context remaining";
    const healthText = health[n.badge];
    const accessibleStatus = healthText
      ? [statusText, healthText].join(", ")
      : statusText;
    const parent = nodes.get(n.parent);
    g.setAttribute("aria-label", [
      name(n), accessibleStatus, title, "Activity " + activities[action(n)], runTime || contextText,
      parent ? "Child of " + name(parent) : null,
      contextOnly ? "Ancestor of a matching run" : null,
    ].filter(Boolean).join(", "));
    if (tone !== "normal") g.classList.add("exception");
    if (contextOnly) g.classList.add("ancestor-only");
    const radius = 8;
    svg("rect", { width: availableWidth, height: cardHeight, rx: radius, class: "shell" }, g);
    const textWidth = availableWidth - 24;
    if (!iconOnly) {
      // An open path fills the header without stroking its straight bottom edge.
      svg("path", {
        d: `M0 ${headerHeight} V${radius} A${radius} ${radius} 0 0 1 ${radius} 0 H${availableWidth - radius} A${radius} ${radius} 0 0 1 ${availableWidth} ${radius} V${headerHeight}`,
        class: "title-band",
      }, g);
      cardText(g, title, 12, 22 / zoom, textWidth, "card-heading");
    }
    const measured = remaining !== null;
    const meterInset = 8;
    const meterWidth = 16;
    const meterX = availableWidth - meterInset - meterWidth;
    const tileX = 2;
    const tileRight = measured ? meterX : availableWidth;
    const tileWidth = iconOnly ? tileRight - 2 * tileX : 84;
    const tileTop = iconOnly ? (cardHeight - tileHeight) / 2 : headerHeight;
    const currentAction = action(n);
    const glyph = outcome(n) === "failed" ? "💀" : activityEmoji[currentAction];
    drawActivityTile(g, tileX, tileTop, tileWidth, tileHeight, glyph,
      currentAction === "web search" ? "Web search" : activities[currentAction] || "Unavailable", iconOnly, showDetails);

    const bodyX = tileX + tileWidth + 10;
    const hasChildren = branchIds.has(id);
    const bodyWidth = availableWidth - bodyX - 10;
    const contentRight = measured ? meterX - meterInset : availableWidth - 10;
    const detailWidth = contentRight - bodyX;
    const statusLabel = isCanvas && healthText ? statusText + " · " + healthText : statusText;
    const separateWarning = healthText && !isCanvas;
    if (!iconOnly) {
      const lineGap = 17 / zoom;
      const bodyCenter = (headerHeight + cardHeight) / 2;
      const statusY = showDetails ? headerHeight + 20 / zoom : bodyCenter - (separateWarning ? lineGap / 2 : 0);
      const statusRow = cardText(g, statusLabel, bodyX, statusY, detailWidth, "card-status status-" + tone);
      if (!showDetails) statusRow.setAttribute("dominant-baseline", "central");
      if (separateWarning) {
        const warningRow = cardText(g, healthText, bodyX, statusY + lineGap, detailWidth, "card-status status-warning");
        if (!showDetails) warningRow.setAttribute("dominant-baseline", "central");
      }
    }
    if (showDetails) {
      const identityY = headerHeight + (separateWarning ? 37 : 20) / zoom + (separateWarning ? 14 : 23);
      cardText(g, name(n), bodyX, identityY, detailWidth, "sub card-identity");
      const detailY = headerHeight + bodyHeight - 5;
      if (isCanvas) {
        const row = cardText(g, runTime, bodyX, detailY, bodyWidth, "sub card-runtime");
        row.dataset.textWidth = bodyWidth;
      } else {
        cardText(g, contextText, bodyX, detailY, detailWidth, "sub card-context");
      }
    }
    if (measured) {
      const meterTop = headerHeight + meterInset;
      meter(g, remaining, meterX, meterTop, meterWidth, cardHeight - meterInset - meterTop, contextText);
    }
    if (expanded) {
      const fieldWidth = measured ? contentRight - 12 : textWidth;
      const workspaceLabel = workspace?.split("/").filter(Boolean).pop();
      if (workspaceLabel) cardText(g, workspaceLabel, 12, headerHeight + bodyHeight + 25, fieldWidth, "sub");
      const fields = [
        ["Model", n.model],
        ["Profile", canvas?.profile || n.profile],
        ["Branch", n.branch || git?.branch],
        ["Revision", git?.revision, git?.revision?.slice(0, 12)],
      ];
      let row = headerHeight + bodyHeight + 50;
      for (const [label, value, compactValue] of fields) {
        if (!value) continue;
        cardText(g, label + " " + (compactValue || value), 12, row, fieldWidth, "sub", label + " " + value);
        row += 18;
      }
    }
    if (hasChildren) {
      const right = x + availableWidth;
      const folded = foldedNodes.has(id);
      const label = (folded ? "Expand" : "Collapse") + " children of " + title;
      const fold = svg("g", {
        class: "node-fold " + type(n), role: "button", tabindex: 0, "data-fold": id,
        "aria-expanded": String(!folded), "aria-label": label,
        transform: "translate(" + right + "," +
          (y - foldHeight / 2) + ")",
      });
      folds.set(id, fold);
      svg("title", {}, fold, label);
      // Keep the entire footprint tappable, including the space around the triangle.
      svg("rect", { x: hitInset, y: (foldHeight - hitHeight) / 2, width: hitWidth, height: hitHeight,
        fill: "transparent", "pointer-events": "all", "aria-hidden": "true" }, fold);
      // Keep connectors in the background while sharing the fold's live color.
      const paint = svg("linearGradient", { id: branchPaint.get(id), gradientUnits: "userSpaceOnUse" }, fold);
      svg("stop", { offset: 0, class: "branch-color" }, paint);
      svg("polygon", {
        points: `0,0 ${foldWidth},${foldHeight / 2} 0,${foldHeight}`,
        class: "fold-face", fill: "url(#" + paint.id + ")", "pointer-events": "none",
      }, fold);
      fold.onpointerdown = event => {
        if (event.button === 0) event.stopPropagation();
      };
      fold.onclick = event => {
        event.stopPropagation();
        if (folded) foldedNodes.delete(id);
        else foldedNodes.add(id);
        foldAnchorId = id;
        fold.focus({ preventScroll: true });
        draw(true);
      };
      fold.onkeydown = event => {
        if (event.key === "Enter" || event.key === " ") {
          event.preventDefault();
          if (!event.repeat) fold.onclick(event);
        }
      };
    }
    g.onfocus = () => {
      if (focusedNode !== id) {
        cards.get(focusedNode)?.setAttribute("tabindex", "-1");
        focusedNode = id;
        g.setAttribute("tabindex", "0");
      }
    };
    g.onclick = (event) => select(n, event);
    g.onkeydown = (e) => {
      const index = order.indexOf(id);
      const destinations = {
        ArrowUp: order[index - 1],
        ArrowDown: order[index + 1],
        ArrowLeft: n.parent,
        ArrowRight: foldedNodes.has(id) ? undefined : visibleChildren(id)[0]?.id,
        Home: order[0],
        End: order.at(-1),
      };
      if (e.key === "Enter" || e.key === " ") {
        e.preventDefault();
        select(n, e);
      } else if (Object.hasOwn(destinations, e.key)) {
        e.preventDefault();
        focusCard(destinations[e.key]);
      }
    };
  }
  if (!pts.size)
    svg(
      "text",
      { x: inset, y: firstRowY + 32 },
      runNodes,
      nodes.size
        ? searchQuery ? "No runs match your search and filters." : "No runs match these filters."
        : connectionState === "live"
          ? "Waiting for the first reported run."
          : connectionState === "disconnected"
            ? "Run data unavailable. Reconnecting…"
            : "Loading runs…",
    );
  if (activeFold && folds.has(activeFold)) folds.get(activeFold).focus({ preventScroll: true });
  else if (active || activeFold) {
    if (cards.has(active || activeFold)) cards.get(active || activeFold).focus({ preventScroll: true });
    else if (focusedNode) cards.get(focusedNode)?.focus({ preventScroll: true });
    else document.querySelector("#filters").focus({ preventScroll: true });
  }
  const target = new Map();
  for (const [id, [x, y, depth]] of pts) {
    target.set(id, { x, y, depth, parent: nodes.get(id).parent, alpha: 1,
      card: cards.get(id), fold: folds.get(id), link: links.get(id) });
  }
  paintedBranches = target;
  if (animate && previous.size && target.size) {
    const scene = new Map(target);
    const retiring = svg("g", { "aria-hidden": "true", "pointer-events": "none" });
    runNodes.insertBefore(retiring, cards.values().next().value);
    for (const [id, old] of previous) {
      if (target.has(id) || !nodes.has(id)) continue;
      // Retiring graphics are paint only. Remove their input and accessibility targets.
      for (const el of [old.card, old.fold].filter(Boolean)) {
        el.removeAttribute("data-node");
        el.removeAttribute("data-depth");
        el.removeAttribute("data-fold");
        el.removeAttribute("tabindex");
        el.setAttribute("aria-hidden", "true");
        el.setAttribute("inert", "");
        el.style.pointerEvents = "none";
        retiring.append(el);
      }
      if (old.link) runNodes.prepend(old.link);
      scene.set(id, { ...old });
    }
    const ordered = [...scene.keys()].sort((a, b) => scene.get(a).depth - scene.get(b).depth);
    const hops = new Map();
    let maxExit = 0, maxLevel = 0;
    const siblingCounts = new Map();
    for (const id of ordered) {
      const branch = scene.get(id);
      const entering = !previous.has(id) || previous.get(id).alpha < 1;
      const changing = !target.has(id) || entering;
      const level = changing ? (hops.get(branch.parent) || 0) + 1 : 0;
      hops.set(id, level);
      maxLevel = Math.max(maxLevel, level);
      if (!target.has(id)) maxExit = Math.max(maxExit, level);
    }
    // Interpolate parent-relative offsets. A hidden branch starts (or ends)
    // at its parent's center and follows that parent throughout the cascade.
    const tracks = ordered.map(id => {
      const branch = scene.get(id);
      const old = previous.get(id), next = target.get(id);
      const oldParent = previous.get(branch.parent), newParent = target.get(branch.parent);
      const level = hops.get(id);
      const sibling = siblingCounts.get(branch.parent) || 0;
      if (level) siblingCounts.set(branch.parent, sibling + 1);
      const depthDelay = Math.min(48, 144 / Math.max(1, maxLevel - 1));
      const delay = level ? depthDelay * (next ? level - 1 : maxExit - level) +
        Math.min(depthDelay / 2, sibling * 10) : 0;
      return { branch, parent: scene.get(branch.parent), delay, duration: next ? 390 : 290,
        fromX: old ? old.x - (oldParent?.x || 0) : 0,
        fromY: old ? old.y - (oldParent?.y || 0) : 0,
        toX: next ? next.x - (newParent?.x || 0) : 0,
        toY: next ? next.y - (newParent?.y || 0) : 0,
        fromAlpha: old?.alpha || 0, toAlpha: next ? 1 : 0 };
    });
    const duration = tracks.reduce((end, t) => Math.max(end, t.delay + t.duration), 0);
    const start = performance.now();
    const mix = (a, b, t) => a + (b - a) * t;
    const easeInOut = t => t * t * (3 - 2 * t);
    function frame(now) {
      const elapsed = now - start;
      const finish = elapsed >= duration || reduceForestMotion.matches;
      const overall = finish ? 1 : easeInOut(elapsed / duration);
      let frameWidth = mix(oldWidth, w, overall);
      let frameHeight = mix(oldHeight, h, overall);
      for (const t of tracks) {
        const { branch, parent } = t;
        const progress = finish ? 1 : Math.max(0, Math.min(1, (elapsed - t.delay) / t.duration));
        const ease = easeInOut(progress);
        branch.x = (parent?.x || 0) + mix(t.fromX, t.toX, ease);
        branch.y = (parent?.y || 0) + mix(t.fromY, t.toY, ease);
        branch.alpha = mix(t.fromAlpha, t.toAlpha, ease);
        const { x, y, depth, card, fold, link } = branch;
        // The slowest departing branch can outlive the resize easing.
        // Keep its visible paint inside the SVG until it has folded away.
        if (!finish && branch.alpha > 0) {
          frameWidth = Math.max(frameWidth, x + cardWidth(depth) + (fold ? foldWidth : 0) + 2);
          frameHeight = Math.max(frameHeight, y + cardHeight / 2 + 2);
        }
        card.setAttribute("transform", `translate(${x},${y - cardHeight / 2})`);
        fold?.setAttribute("transform", `translate(${x + cardWidth(depth)},${y - foldHeight / 2})`);
        if (link && parent) connect(link, x, y, parent.x, parent.y, parent.depth);
        for (const el of [card, fold, link]) {
          if (el) el.style.opacity = branch.alpha === 1 ? "" : branch.alpha;
        }
      }
      sizeForest(frameWidth, frameHeight, scene.get(foldAnchorId));
      if (finish) {
        for (const [id, branch] of scene) {
          if (!target.has(id)) {
            branch.card.remove();
            branch.fold?.remove();
            branch.link?.remove();
          }
        }
        retiring.remove();
        paintedBranches = target;
        foldFrame = 0;
      } else {
        paintedBranches = scene;
        foldFrame = requestAnimationFrame(frame);
      }
    }
    frame(start);
  } else {
    sizeForest(w, h, target.get(foldAnchorId));
  }
  fitCardLabels(labels);
}

const zoomControls = document.getElementById("plus").parentElement;
const zoomLabel = document.getElementById("zoom-level") || document.createElement("output");
zoomLabel.id = "zoom-level";
zoomLabel.setAttribute("aria-label", "Zoom level");
zoomLabel.setAttribute("aria-live", "polite");
if (!zoomLabel.isConnected) zoomControls.insertBefore(zoomLabel, document.getElementById("plus"));
function updateZoomControls() {
  const limits = [
    ["minus", zoomIndex === 0], ["plus", zoomIndex === zoomLevels.length - 1],
  ];
  const limit = limits.find(([, atLimit]) => atLimit)?.[0];
  const percent = Math.round(zoomLevels[zoomIndex] * 100) + "%";
  zoomLabel.textContent = percent;
  zoomLabel.title = limit === "minus" ? "Minimum zoom" : limit === "plus" ? "Maximum zoom" : "Current zoom level";
  zoomLabel.setAttribute("aria-label", zoomLabel.title + " " + percent);
  for (const [id, atLimit] of limits) {
    const control = document.getElementById(id);
    if (atLimit && control === document.activeElement) {
      const other = document.getElementById(id === "minus" ? "plus" : "minus");
      other.disabled = false;
      other.focus({ preventScroll: true });
    }
    control.disabled = atLimit;
    control.setAttribute("aria-disabled", String(atLimit));
  }
}
updateZoomControls();
for (const [id, delta] of [["plus", 1], ["minus", -1]]) {
  const button = document.getElementById(id);
  button.onclick = () => {
    const anchor = [...forest.querySelectorAll("[data-node]")]
      .find((card) => card.dataset.node === (selected || focusedNode));
    const origin = viewport.getBoundingClientRect();
    const before = anchor?.getBoundingClientRect();
    const anchored = before && before.right > origin.left && before.left < origin.right &&
      before.bottom > origin.top && before.top < origin.bottom;
    foldAnchorId = undefined;
    zoomIndex = Math.min(zoomLevels.length - 1, Math.max(0, zoomIndex + delta));
    draw();
    if (anchored) {
      const current = [...forest.querySelectorAll("[data-node]")]
        .find((card) => card.dataset.node === anchor.dataset.node)?.getBoundingClientRect();
      if (current) viewport.scrollBy(current.left - before.left, current.top - before.top);
    }
    updateZoomControls();
  };
}
