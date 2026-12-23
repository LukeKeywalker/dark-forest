// HMR boundary for the DarkForest Scala.js ES module (browser/contract.md §8).
//
// The production serving path has NO Vite dependency: this shim imports the real
// bundle emitted by `browser/fullLinkJS` at ./dist/main.js and serves browser/web
// as static files. The import.meta.hot block below is the explicit dev HMR
// boundary: on hot replacement every live mount is disposed with the OLD module
// first, the mutable active module is then assigned the NEW one, and only the new
// module is mounted — mountAll() never remounts the original module by closure
// capture. An incompatible module shape — missing exports or a changed version
// marker — falls back to a full page reload instead of guessing, so a stale
// module can never overwrite a live mount.
import * as ForestModule from "./dist/main.js";

// Must match Mounts.moduleVersion in Main.scala; bump both together.
const MODULE_VERSION = 2;

// The module currently backing the mounts. Hot replacement swaps this BEFORE
// remounting, so every mount/dispose goes through the module that is live now.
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
    window.location.reload();
    return;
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
  if (root) mount(root);
}

mountAll();

if (import.meta.hot) {
  import.meta.hot.accept("./dist/main.js", (mod) => {
    // 1. Dispose every live mount with the OLD module.
    disposeAll();
    // 2. Adopt the new module only if it is shape-compatible, then mount it.
    if (compatible(mod)) {
      activeModule = mod;
      mountAll();
    } else {
      window.location.reload();
    }
  });
  import.meta.hot.dispose(() => {
    disposeAll();
  });
}