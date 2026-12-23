// Dev Vite configuration for ./dev and ./verify reload (B-owned, locked Vite 6.3.5
// under tools/reload/). Production serving never uses this file: the server serves
// the fullLinkJS bundle from browser/web directly (browser/contract.md §8).
//
// Boundary (coordinator review): the PAGE and all JS are served BY VITE (root
// browser/web) so HMR works; ONLY the API surface is proxied to the server:
// test-session (cookie), login, the WebSocket stream, live/ready health and
// ingest. The login page (server-rendered) redirects to /dark-forest/ after a
// successful test-session; the shell middleware below serves the Vite index.html
// there, so login always lands inside the HMR shell — no Vite bypass.
//
// Loopback only, no public ports.
import { defineConfig } from "vite";
import { fileURLToPath } from "node:url";
import path from "node:path";

const here = path.dirname(fileURLToPath(import.meta.url));
// browser/web relative to this file (tools/reload/vite.config.mjs -> repo root ->
// browser/web). In the disposable reload copy the same relative layout holds.
const shellRoot = path.resolve(here, "..", "..", "browser", "web");

const serverPort = process.env.DF_SERVER_PORT || "8765";
const vitePort = Number(process.env.DF_VITE_PORT || "5173");
const target = `http://127.0.0.1:${serverPort}`;

// changeOrigin:false keeps the loopback Host header the server's OriginGuard expects.
const proxy = {
  "/dark-forest/test-session": { target, changeOrigin: false },
  "/dark-forest/login": { target, changeOrigin: false },
  "/dark-forest/stream": { target, changeOrigin: false, ws: true },
  "/dark-forest/live": { target, changeOrigin: false },
  "/dark-forest/ready": { target, changeOrigin: false },
  "/dark-forest/ingest": { target, changeOrigin: false },
};

/** Serve the Vite shell at /dark-forest and /dark-forest/ (login redirect target). */
function darkforestShell() {
  // API prefixes owned by Vite's proxy (including the /dark-forest/stream WS upgrade,
  // which arrives as a GET): never rewrite these.
  const PROXY_PREFIXES = ["/dark-forest/test-session", "/dark-forest/login",
    "/dark-forest/stream", "/dark-forest/live", "/dark-forest/ready", "/dark-forest/ingest"];
  return {
    name: "darkforest-shell",
    configureServer(server) {
      server.middlewares.use((req, _res, next) => {
        const url = (req.url || "").split("?")[0];
        const isGet = req.method === "GET" || req.method === "HEAD";
        const isShell = url === "/dark-forest" || url === "/dark-forest/" ||
          url === "/dark-forest/index.html";
        if (isShell && isGet) {
          req.url = "/index.html";
        } else if (isGet && url.startsWith("/dark-forest/") &&
          !PROXY_PREFIXES.some((p) => url.startsWith(p))) {
          // The /dark-forest/ landing document references its assets relatively
          // (./main.js, ./dist/main.js, ./style.css), so the browser requests them
          // under /dark-forest/. Strip the prefix so Vite resolves them under
          // browser/web (its root) instead of 404ing under browser/web/dark-forest/.
          // Vite-only: production serves /dark-forest/ assets via the server's
          // AssetServer, which this middleware never touches.
          req.url = url.slice("/dark-forest".length) || "/";
        }
        next();
      });
    },
  };
}

export default defineConfig({
  root: shellRoot,
  appType: "mpa",
  plugins: [darkforestShell()],
  server: {
    host: "127.0.0.1",
    port: vitePort,
    strictPort: true,
    proxy,
  },
  build: {
    // Never build here: the bundle comes from sbt browser/fastLinkJS (or
    // fullLinkJS) into browser/web/dist. This config only serves it.
    outDir: "dist",
    emptyOutDir: false,
  },
});