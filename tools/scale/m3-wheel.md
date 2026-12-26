# M3-I wheel-targeting fix — scale `RafMotionSampler` (STATIC, harness-only)

Scope: `tools/scale/harness/sample.mjs` — class `RafMotionSampler` ONLY, plus this
explanation. No product change, no gate/budget change, no other file. Static authorship
only (no build/execution/syntax check in this slot).

## 1. The defect (concrete harness bug)

The scale gate `evidence-honest` (budgets.mjs) requires REAL demonstrated camera motion:
`zoomMoved >= 1` AND `panMoved >= 1` AND `liveSamples >= liveSamplesMin` (>= 3 at scale 1),
plus gesture counts `> 0`, RAW RAF accounting agreement, renderer/SwiftShader marking and
RTT. Movement is counted ONLY when the expected camera attribute changes while the app
reports `data-phase == "live"` before AND after the gesture
(`data-camera-scale` for zoom; `data-camera-x/y/world-top` for pan).

`RafMotionSampler.#gestureLoop` drove ctrl-wheel zoom and plain-wheel pan with
`page.mouse.wheel(...)`, which dispatches at the CURRENT mouse position. The harness never
moved the pointer onto the progressive drawing surface:

- the only pointer-moving action was `page.click('[data-action="zoom-in"]')`, which parks
  the mouse on the **m2Controls toolbar button** — a sibling strip ABOVE `div#forest`, i.e.
  OUTSIDE the element that owns the wheel listener;
- the initial pointer position is the viewport origin (header area), also outside it.

The wheel/pan listener is attached by `ForestCameraInput.attach()` to `progressiveRegionEl`
(`ForestApp` wires `element = progressiveRegionEl`, surface `progressiveCanvasEl`). A wheel
event therefore only reaches the camera when it is dispatched WITHIN the progressive region
subtree. With the pointer parked on the toolbar, every wheel gesture landed off-surface, so
the camera never moved from the gesture and any recorded "movement" was incidental
(app-initiated `snapTo`/`shiftContent` from concurrent window/new-root activity — the
evidence recorder counts ANY camera delta, not only gesture-caused ones).

## 2. Observed actuals (F failed run — historic, preserved)

Failed run `target/verification/scale-20261223T230536Z-seed21627-full`:
**77/79 gates passed; the 2 failures were `evidence-honest` in BOTH phases**, each with
`panMoved = 0` (the failing conjunct) and `zoomMoved = 2` (passes `>= 1`). Gesture dispatch
was healthy and identical to the baseline (`zoomGestures = 135`, `panGestures = 89`,
`liveSamples = 224`, `readinessMisses = 0` — the app was live for every gesture pair), so
this was NOT a readiness/transport failure and NOT a gesture-dispatch failure: the gestures
ran but did not move the camera. The earlier accepted M2 run
`scale-20261223T194128Z-seed21627-full` (`zoomMoved = 20`, `panMoved = 5`) is UNCHANGED
historic evidence and is not retro-edited.

## 3. Causal attribution — deliberately NONE to a specific UI edit

This fix makes NO causal attribution to any particular browser/UI edit. The scale harness is
byte-identical across the accepted and failed runs; what the fix addresses is the harness's
own latent defect — wheel gestures were never deterministically targeted at the wheel-listener
surface, so their effect depended on incidental pointer geometry. Whether a given UI/layout
change altered that geometry is irrelevant to the defect and is NOT asserted here. (A real,
healthy, targeted wheel on the current product is already proven independently by the
integrated e2e run `e2e-20261223T225241Z-...`: m2-zoom `zoom-real-wheel-stage` `panOk=true`
compact→aggregate→compact→full, and m2-window `wheelPan` ok.)

## 4. The fix (targeting + execution only)

In `RafMotionSampler.#gestureLoop`:

1. **Target before EVERY wheel gesture** (ctrl-wheel zoom AND plain-wheel pan; the
   `zoomButton` click is unchanged and needs no hover): a real Playwright
   `page.locator("canvas.progressive-canvas").hover({ timeout: 2000 })` — bounded, regular
   (NO `force`), the current actionable visible surface, within the live progressive region.
   This positions the real pointer on the drawing surface so the subsequent `mouse.wheel`
   dispatches inside the wheel-listener subtree. NO simulated state, NO forced state, NO
   dispatched/synthetic events; the wheel itself remains a genuine user-input gesture.
2. **Control released on every path**: the ctrl-wheel branches now hold `Control` down and
   release it in a `finally`, so an exception during the wheel can never leave the modifier
   stuck (which would corrupt subsequent gestures).
3. **Fail CLOSED on targeting/execution failure**: if the hover or the gesture cannot be
   performed, the sample is DISQUALIFIED — a bounded structural miss is recorded
   (`#recordMiss`: gesture kind, failing stage, and a SHORT error-class enum such as
   `timeout` / `not-visible` / `not-actionable` / `detached` / `disabled` / `error`; capped
   array; never raw messages, URLs, coordinates or any sensitive/runtime payload), the
   gesture and movement are NOT counted, and the loop moves on. There are NO retries and a
   skipped attempt is never counted as a successful one.
4. **Additive evidence only**: the result object gains `wheelHovers`, `actionMisses` and
   `missDiagnostics`. The first bounded `movementEvidence` entries (unchanged, cap 20) remain
   the proof of real targeted movement in `measurements.json`.

## 4a. Persistence whitelist + sleep cadence (coordinator follow-up, STATIC)

- **Whitelist persistence (`main.mjs`):** `m.raf` is assembled from an EXPLICIT field
  whitelist, so sampler-returned fields are dropped unless listed. Exactly three direct fields
  were added there — `wheelHovers: raf.wheelHovers`, `actionMisses: raf.actionMisses`,
  `missDiagnostics: raf.missDiagnostics` — so the targeting proof persists into the full
  `measurements.json`. This is ADDITIVE ONLY: **ZERO budget or verdict change**. The
  `evidence-honest` gate reads only the pre-existing criteria (`zoomMoved`, `panMoved`,
  `liveSamples`, gesture counts, RAW accounting, renderer, RTT); the three new fields are
  recorded, never gated, and no budget/threshold/rate was touched.
- **Sleep cadence preserved on miss (`sample.mjs`):** the post-gesture settle sleep
  `await sleep(Math.max(250, C.LOAD.gestureIntervalMs / 3))` was moved to run BEFORE the
  `if (!actionOk)` branch, so it executes on BOTH the success and the miss path. The loop
  rhythm therefore matches the original sampler even when a gesture cannot be targeted or
  executed (the miss path additionally keeps its `sleep(C.LOAD.gestureIntervalMs)` before
  advancing). No cadence, delta, direction, order or wait budget was otherwise changed.

## 5. What is deliberately UNCHANGED

Gesture kinds, order and cadence (`[ctrlZoomIn, ctrlZoomOut, zoomButton, panDown, panUp][i%5]`);
wheel deltas (±240 ctrl, ±160 pan) and directions; the `zoomButton` click
(`[data-action="zoom-in"]`, timeout 1500); readiness sampling and `readinessMisses`
accounting; all sleeps/waits; the live+expected-attribute movement criteria; the
`movementEvidence` structure and cap; every gate definition, budget, rate, threshold and hold
in `budgets.mjs`; and all case inventories. Only gesture TARGETING and EXECUTION robustness
changed.

## 6. Gate still fails closed without real movement

`budgets.mjs` is untouched. `evidence-honest` still requires `zoomMoved >= 1` AND
`panMoved >= 1` AND `liveSamples >= 3` AND `zoomGestures > 0` AND `panGestures > 0` (plus RAW
accounting, renderer, RTT). Because gesture/movement credit is now granted ONLY for a
successfully targeted, actually executed real action on a live app, the gate FAILS CLOSED if
real movement is absent or if the surface cannot be targeted (misses recorded, credit denied).
No result is fabricated, forced or tampered with: the verdict is computed from real camera
attributes exactly as before — only the determinism of gesture targeting/execution improved.

## 7. Follow-up

A separate grant to F performs the full rerun after review. Expected: targeted wheel gestures
now move the camera, restoring `panMoved >= 1` (and healthy `zoomMoved`) so `evidence-honest`
passes on real motion; `wheelHovers`/`actionMisses`/`missDiagnostics` in `measurements.json`
corroborate targeting.

**Coordinator requirement: `actionMisses` must be ZERO in BOTH phases** on the rerun — proving
every wheel gesture was successfully targeted on the real progressive surface (and that no
gesture was silently skipped). If `actionMisses` is ever non-zero, the bounded
`missDiagnostics` categories (`timeout` / `not-visible` / `not-actionable` / `detached` /
`disabled` / `error`, with gesture kind + failing stage) show which targeting step failed —
structural diagnostics only, never raw messages/URLs/coordinates. The three fields persist via
the `main.mjs` `m.raf` whitelist (§4a) and are recorded, not gated.