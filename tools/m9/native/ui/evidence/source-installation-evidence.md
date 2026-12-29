# Source / installation evidence — Agent Canvas frontend (M9 native UI lane)

Collected by static inspection only (ls/find/grep/jq reads). No live
services, processes, logs, credentials, or conversation data were accessed.

## Installed package (LIVE — read-only, never modified)

- `~/Projects/openhands/.local/runtime` -> symlink to
  `~/Projects/openhands/.local/releases/canvas-1.54.0-20261213/.local/runtime`
  (verified with `readlink`).
- Live package root:
  `~/Projects/openhands/.local/releases/canvas-1.54.0-20261213/.local/runtime/npm/node_modules/@openhands/agent-canvas`
- `package.json`: `@openhands/agent-canvas@1.54.0`, license MIT,
  repository `https://github.com/OpenHands/OpenHands`, engines node >= 24,
  bin `agent-canvas`.
- Runtime manifest `~/Projects/openhands/requirements/package.json`:
  `abacus-openhands-runtime@1.54.0` with dependency
  `@openhands/agent-canvas@1.54.0` (also `pi-acp@0.0.36`,
  `@earendil-works/pi-coding-agent@1.10.0`).
- Launch wrappers referencing the binary: `scripts/run.sh`
  (`CANVAS_BIN=.../node_modules/.bin/agent-canvas`),
  `scripts/bind-localhost.py`, `scripts/configure-canvas-client.py`,
  `scripts/service.py` (launchd label `dev.openhands.agent-canvas`).

## Genuine source availability

- The installed package contains **no `src/` directory** (verified).
- `dist/` ships 6,041 `.js.map` files; 1,223 maps carry genuine app/SDK
  sources with full `sourcesContent` (example:
  `dist/routes/conversation.js.map` -> `../../src/routes/conversation.tsx`,
  content present). These were extracted statically to
  `tools/m9/native/ui/verified-src/` (1,180 app files, 43 SDK files).
- `build/assets/*.js` (React-Router production chunks, including
  `abacus-client-276386185b22-*` chunks) have **no accompanying .map files**
  — packaged-only assets. Used only to confirm the shipped bundle contains
  the `/shared/conversations` route string.
- No local checkout of the upstream OpenHands monorepo source exists under
  `~/Projects` (verified by directory listing).

## Non-targets explicitly separated (untouched)

- DarkForest dashboard / observers: `~/Projects/openhands/agent-dashboard/`
  (Python `agent_forest` package) and `~/Projects/agent-forest/` (dashboard
  repo). Read-only README inspection only.
- `~/Projects/dark-forest` M8 artifacts, Scala lanes, build files: untouched.
- `.local/releases/`, `.local/canary/`, `~/.openhands/`: never written.

## Integrity notes

- Extraction wrote only under `tools/m9/native/ui/verified-src/`.
- The installed release directory was not modified (read-only access).
- No git commands were run in any repository by this lane.
