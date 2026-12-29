// [M9-ISOLATED-TWO-USER-ACCEPTANCE] Playwright UI helpers for the M9
// loopback acceptance harness. NEW FILE ONLY — no other edit.
//
// CONTRACT
//   open(page, base)    page already holds its cookies; base is the
//                       https://127.0.0.1:NNNN/dark-forest/ URL. Loads the
//                       site, awaits the trusted M9 bootstrap declaration +
//                       a connected socket, ensures list mode.
//   plant(page)         Drives the REAL browser Plant flow (open dock ->
//                       workspace "mirror" -> profile "studio" -> submit)
//                       and returns the confirmed id 'canvas:<uuid>'.
//                       Honest pending is tolerated; an UNCERTAIN outcome
//                       triggers the explicit m9-recheck-status LOOKUP
//                       (status only — NEVER a replant, NEVER a mock).
//   select(page, id, canvasOrigin)
//                       Selects the ACTUAL node via the list row and
//                       awaits the trusted direct link
//                       '<canvasOrigin>/conversations/<uuid>'.
//   owner(page, id, name, rev)
//                       Waits for the row's OWN badge: owner attribute ==
//                       name ('' on release) and revision == rev (numeric).
//   act(page, op)       op 'claim' | 'release' through the UI buttons,
//                       including the explicit Refresh-selection ladder
//                       when the pin is stale; verifies enabled first.
//   denied(page, op)    Asserts the op button is NOT enabled (absent/
//                       hidden/disabled — the single "absent OR hidden"
//                       probe discipline).
//
// SELECTOR PROVENANCE (inspected from browser/src, NOT guessed):
//   #dark-forest-root[data-m9-plant="true"]:not([data-readonly])[data-canvas-origin]
//     M9PlantSurface/ForestApp bootstrap declaration (read-once).
//   [data-connection="connected"]                 ForestApp connectionStatus.
//   .darkforest-screen[data-list-view="true"] /
//   button[data-action="list-view"]                list-mode toggle + root probe.
//   button[data-action="open-plant"]               toolbar plant dock toggle.
//   [data-m3-workspace-option="<ws>"] /
//   [data-m3-profile-option="<p>"] (data-selected)  plant option chips.
//   [data-action="plant-submit"]                   the Plant submit button.
//   [data-m3-state="pending|uncertain|confirmed|failed"]
//   [data-m3-conversation-id]                      plant status panel.
//   [data-action="m9-recheck-status"]              M9 explicit status recheck
//                                                  (visible only on a declared
//                                                  surface with a terminal
//                                                  uncertain/failed outcome).
//   [data-m2-id="<id>"][data-selected="true"]      row key + primary pin.
//   a[href="<origin>/conversations/<uuid>"]        trusted direct link.
//   .claim-badge [data-claim-owner] / [data-claim-rev]
//                                                  the row's OWN current badge
//                                                  (owner '' when free/released,
//                                                  rev decimal text).
//   button[data-action="claim"|"release"|"refresh-selection"]
//   button[data-action="claim"]:visible:enabled    M7 claim controls (always
//                                                  mounted; hidden/disabled via
//                                                  attributes; title carries the
//                                                  honest blocked reason).
//
// ERROR DISCIPLINE: fixed stage codes ONLY ('M9_*'); NO identifiers, ids,
// names, origins or ports are ever logged or embedded in a message. No
// console output. Synthetic-free: every step drives the real UI.
//
// An explicit recheck reopens only a same-actor uncertain status lookup.
// A late confirmation is accepted only through the M3 state machine.

const CONNECT_MS = 20000;
const LIST_MS = 8000;
const ROW_MS = 20000;
const LINK_MS = 20000;
const PIN_MS = 10000;
const PENDING_MS = 25000;
const CONFIRMED_MS = 60000;
const RECHECK_MS = 12000;
const RECHECK_CYCLES = 3;
const OWNER_MS = 25000;
const ACT_MS = 20000;

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

function requireBase(base) {
  if (typeof base !== 'string' ||
      !/^https:\/\/127\.0\.0\.1:\d{2,5}\/dark-forest\/$/.test(base)) {
    throw new Error('M9_OPEN_BAD_BASE');
  }
  return base;
}

function requireCanvasId(id) {
  if (typeof id !== 'string') throw new Error('M9_SELECT_BAD_ID');
  const m = /^canvas:([0-9a-f-]{36})$/.exec(id);
  if (!m || !UUID.test(m[1])) throw new Error('M9_SELECT_BAD_ID');
  return m[1];
}

function requireOrigin(canvasOrigin) {
  if (typeof canvasOrigin !== 'string' ||
      !/^https:\/\/127\.0\.0\.1:\d{2,5}$/.test(canvasOrigin)) {
    throw new Error('M9_SELECT_BAD_ORIGIN');
  }
  return canvasOrigin;
}

// Poll a predicate on a fixed budget; throw ONE fixed stage code on timeout.
async function until(page, fn, ms, code) {
  const deadline = Date.now() + ms;
  for (;;) {
    let ok = false;
    try { ok = await fn(); } catch { ok = false; }
    if (ok) return;
    if (Date.now() > deadline) throw new Error(code);
    await page.waitForTimeout(250);
  }
}

async function isConnected(page) {
  return (await page.locator('[data-connection="connected"]').count()) > 0;
}

async function inListView(page) {
  return (await page.locator('.darkforest-screen[data-list-view="true"]').count()) > 0;
}

// Ensure list mode WITHOUT toggling it off when it is already open (the
// root probe is true while the list is explicitly open OR auto-revealed).
async function ensureList(page) {
  if (!(await inListView(page))) {
    await page.locator('button[data-action="list-view"]').first()
      .waitFor({ timeout: LIST_MS })
      .catch(() => { throw new Error('M9_OPEN_NO_LIST_TOGGLE'); });
    await page.locator('button[data-action="list-view"]').first().click();
  }
  await until(page, () => inListView(page), LIST_MS, 'M9_OPEN_NO_LIST');
}

export async function open(page, base) {
  requireBase(base);
  await page.goto(base);
  // The trusted M9 bootstrap declaration: present, exact, never
  // simultaneous with the readonly declaration; the trusted canvas origin
  // rides the SAME root (its value is the select() parameter, never pinned).
  await page.waitForSelector(
    '#dark-forest-root[data-m9-plant="true"]:not([data-readonly])[data-canvas-origin]',
    { timeout: CONNECT_MS });
  await until(page, () => isConnected(page), CONNECT_MS, 'M9_OPEN_NOT_CONNECTED');
  await ensureList(page);
}

export async function plant(page) {
  await until(page, () => isConnected(page), CONNECT_MS, 'M9_OPEN_NOT_CONNECTED');
  await ensureList(page);
  // Open the plant dock through the REAL toolbar control (skip the click
  // when the dock is already open — the toggle would close it).
  const submit = page.locator('[data-action="plant-submit"]');
  if (!(await submit.isVisible().catch(() => false))) {
    await page.locator('button[data-action="open-plant"]').click();
  }
  await submit.waitFor({ state: 'attached', timeout: ROW_MS }).catch(() => { throw new Error('M9_PLANT_NO_FORM'); });
  // The SERVER's authorized choices only — never invented options.
  const ws = page.locator('[data-m3-workspace-option="mirror"]');
  await ws.waitFor({ timeout: ROW_MS }).catch(() => { throw new Error('M9_PLANT_NO_CHOICES'); });
  if ((await ws.getAttribute('data-selected')) !== 'true') await ws.click();
  const profile = page.locator('[data-m3-profile-option="studio"]');
  await profile.waitFor({ timeout: ROW_MS }).catch(() => { throw new Error('M9_PLANT_NO_CHOICES'); });
  if ((await profile.getAttribute('data-selected')) !== 'true') await profile.click();
  await submit.click();
  // HONEST PENDING: the state probe is observed; a fast server may settle
  // before the pending state is sampled — that is not a failure.
  const stateOf = async () =>
    page.locator('[data-m3-state]').first().getAttribute('data-m3-state').catch(() => null);
  await until(page, async () => {
    const s = await stateOf();
    return s !== null && s !== 'idle';
  }, PENDING_MS, 'M9_PLANT_NO_STATE');
  // Settle ladder: confirmed returns; uncertain rides the EXPLICIT status
  // recheck (m3.status lookup only — never a replant); failed/rejected are
  // terminal.
  const deadline = Date.now() + CONFIRMED_MS;
  for (;;) {
    const s = await stateOf();
    if (s === 'confirmed') break;
    if (s === 'failed' || (s !== null && s.startsWith('rejected'))) {
      throw new Error('M9_PLANT_FAILED');
    }
    if (s === 'uncertain') {
      let left = false;
      for (let cycle = 0; cycle < RECHECK_CYCLES && !left; cycle++) {
        const recheck = page.locator('button[data-action="m9-recheck-status"]:visible');
        if ((await recheck.count()) > 0) await recheck.first().click();
        try {
          await until(page, async () => (await stateOf()) !== 'uncertain',
            RECHECK_MS, 'M9_PLANT_UNCERTAIN_CYCLE');
          left = true;
        } catch { /* one more explicit recheck cycle */ }
      }
      if (!left) throw new Error('M9_PLANT_UNCERTAIN');
    }
    if (Date.now() > deadline) throw new Error('M9_PLANT_UNSETTLED');
    await page.waitForTimeout(250);
  }
  const id = await page.locator('[data-m3-conversation-id]').first()
    .getAttribute('data-m3-conversation-id');
  requireCanvasId(id);
  return id;
}

export async function select(page, id, canvasOrigin) {
  requireCanvasId(id);
  requireOrigin(canvasOrigin);
  await ensureList(page);
  const uuid = requireCanvasId(id);
  const row = page.locator(`[data-m2-id="${id}"]:visible`).first();
  await row.waitFor({ timeout: ROW_MS }).catch(() => { throw new Error('M9_SELECT_NO_ROW'); });
  await row.click();
  // The ACTUAL primary pin (resolve/claim target) landed on this row.
  await until(page, async () =>
    (await page.locator(`[data-m2-id="${id}"][data-selected="true"]`).count()) > 0,
    PIN_MS, 'M9_SELECT_NO_PIN');
  // The trusted direct link: '<origin>/conversations/<uuid>' — the same
  // exact trusted-attribute-only target at every zoom.
  await page.waitForSelector(`a[href="${canvasOrigin}/conversations/${uuid}"]`,
    { timeout: LINK_MS })
    .catch(() => { throw new Error('M9_SELECT_NO_LINK'); });
}

export async function owner(page, id, name, rev) {
  requireCanvasId(id);
  const ownerSel = `[data-m2-id="${id}"] .claim-badge [data-claim-owner]`;
  const revSel = `[data-m2-id="${id}"] .claim-badge [data-claim-rev]`;
  const wantOwner = String(name);
  const wantRev = String(rev);
  await until(page, async () => {
    const o = await page.locator(ownerSel).first()
      .getAttribute('data-claim-owner').catch(() => null);
    const r = await page.locator(revSel).first()
      .getAttribute('data-claim-rev').catch(() => null);
    return o === wantOwner && r === wantRev;
  }, OWNER_MS, 'M9_OWNER_MISMATCH');
}

async function enabled(page, action) {
  const btn = page.locator(`button[data-action="${action}"]`);
  if ((await btn.count()) === 0) return false;
  return (await btn.first().isVisible().catch(() => false)) &&
         (await btn.first().isEnabled().catch(() => false));
}

export async function act(page, op) {
  if (op !== 'claim' && op !== 'release') throw new Error('M9_ACT_BAD_OP');
  // The stale-pin ladder: when the action is NOT enabled and the explicit
  // Refresh-selection control IS, one deliberate refresh re-pins the
  // observed revision (never an automatic re-pin, never a blind retry).
  if (!(await enabled(page, op))) {
    if (await enabled(page, 'refresh-selection')) {
      await page.locator('button[data-action="refresh-selection"]').first().click();
      await until(page, () => enabled(page, op), ACT_MS, 'M9_ACT_REFRESH_STUCK');
      return page.locator(`button[data-action="${op}"]`).first().click();
    }
    throw new Error('M9_ACT_NOT_ENABLED');
  }
  await page.locator(`button[data-action="${op}"]`).first().click();
}

export async function denied(page, op) {
  if (op !== 'claim' && op !== 'release') throw new Error('M9_ACT_BAD_OP');
  // The single "absent OR hidden OR disabled" probe — never a wait.
  const n = await page.locator(`button[data-action="${op}"]:visible:enabled`).count();
  if (n !== 0) throw new Error('M9_DENIED_ENABLED');
}