// DarkForest PRODUCTION mount shim (image-only; replaces the Vite dev shell main.js).
//
// Mirrors browser/web/main.js (HMR boundary, browser/contract.md §8) with the ENTIRE
// import.meta.hot block removed: no Vite, no HMR, no dev server, no debug hooks.
// Imports the optimized ES module emitted by `browser/fullLinkJS` at ./dist/main.js
// and mounts it once into #dark-forest-root. An incompatible module shape is a HARD
// error here (a dev reload fallback would mask a broken production image).
//
// MODULE_VERSION must match Mounts.moduleVersion in
// browser/src/main/scala/darkforest/browser/Main.scala (currently 2); bump together.
import * as ForestModule from "./dist/main.js";

const MODULE_VERSION = 2;

let activeModule = ForestModule;
const mounts = new Map();

function compatible(mod) {
  return mod && typeof mod.mount === "function" && typeof mod.dispose === "function" &&
    mod.version === MODULE_VERSION;
}

function disposeAll() {
  for (const root of mounts.keys()) {
    if (compatible(activeModule)) activeModule.dispose(root);
  }
  mounts.clear();
}

export function mount(root) {
  if (!compatible(activeModule)) {
    throw new Error("darkforest: bundle module incompatible with production shim");
  }
  if (mounts.has(root)) return;
  mounts.set(root, true);
  activeModule.mount(root);
}

export function dispose(root) {
  if (!mounts.has(root)) return;
  mounts.delete(root);
  if (compatible(activeModule)) activeModule.dispose(root);
}

function mountAll() {
  const root = document.getElementById("dark-forest-root");
  if (!root) throw new Error("darkforest: #dark-forest-root missing");
  mount(root);
}

mountAll();
