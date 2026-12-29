# M9 native backend lane — Agent Canvas ownership enforcement patch

Status: **static review artifacts only. Nothing executed, installed,
deployed or applied.** Second pass (execution gap) complete; edits frozen.

## What is here

```
tools/m9/native/backend/
├── README.md                     # this file
├── TRACES.md                     # genuine-source trace to final mutation boundary
├── CONTRACT.md                   # cross-lane contracts + operator blockers
├── patch/
│   ├── genuine/                  # RECORD-sha256-verified pristine 1.69.0 copies
│   │   ├── event_router.py
│   │   └── conversation_router.py
│   ├── patched/                  # candidate wired copies (NOT installed)
│   │   ├── event_router.py
│   │   └── conversation_router.py
│   ├── new/openhands/agent_server/
│   │   └── df_ownership.py       # NEW guard + execution-context module
│   ├── edits/                    # PLAIN-TEXT edit-block patches (second pass)
│   │   ├── event_service.editpatch.txt
│   │   ├── conversation_service.editpatch.txt
│   │   ├── local_conversation_sdk.editpatch.txt
│   │   └── api_enforcement.editpatch.txt
│   ├── event_router.patch        # reviewable unified diff (admission wiring)
│   ├── conversation_router.patch # reviewable unified diff (30 hunks, incl.
│   │   │                         # reprovision/switches/model-router/fork/
│   │   │                         # children/navigate/unload-refuse)
│   └── HEAD.txt
└── tests/                        # synthetic tests — WRITTEN, NOT RUN here
    ├── __init__.py
    ├── fakes.py
    └── test_df_ownership.py      # ~70 cases, stdlib unittest
```

## Two-layer enforcement (second pass closes the execution gap)

**Layer 1 — admission (HTTP seams, `patch/*.patch` + `df_ownership.py`):**
individual-only identity (verified JWT subject; mixed JWT+session-key and
duplicated `X-DF-Claim-Rev`/`X-DF-Command-Id` headers fail closed),
canonical `canvas:<uuid>` conversation id, pinned revision, claim-row
adjudication (owner/grants/rev), acceptance + execution-time recheck, then
the ORIGINAL `DFExecution` (subject, actor, generation, expiry, canonical
id, operation, pin) is BOUND into the request context for the whole
handler (yield-dependency, reset after response).

**Layer 2 — effect (`patch/edits/*`, genuine SDK/agent-server seams):**
- `event_service.send_message` / `respond_to_confirmation` / `react` /
  `answer_ask`: require the bound execution (canonical id + follow-on
  operation map); refuse `DENY_MISSING_EXECUTION` otherwise.
- `event_service.run_saved_message_when_free`: delayed runs refuse without
  the original context (project_wake deliveries are refused, not run on a
  service identity).
- `conversation_service` pause/interrupt/resume/delete/update/archive/
  unarchive: gated controls; no owner-from-DB-as-caller anywhere.
- **SDK final boundary** `local_conversation._append_user_message`: inert
  unless enforcement enabled (api.py `_add_api_routes` patch); requires the
  bound execution matching `canvas:<uuid>` of `self.id`; holds the
  injected authority lock THROUGH the synchronous `_on_event` emission when
  the backend supports holding, and REFUSES (`DENY_EFFECT_UNGUARDED`) when
  it cannot — an effect the authority lock cannot cover never runs.
- Follow-on effects use an EXPLICIT map (`_EFFECT_OPS`): goal-loop nudges
  are SEND_MESSAGE effects of admitted START_GOAL/RESUME_GOAL/RUN/
  TRANSPORT_RUN; answer-ask messages of ANSWER_ASK_USER. Anything else is
  `DENY_EXECUTION_MISMATCH`.

**Transports:** the WebSocket surfaces (`session_socket.py:532`,
`sockets.py:344`) converge on `event_service.send_message`, so they are
covered by the service gate: WS sends without a bound individual execution
are REFUSED. WS handshake execution-binding is future work (seam named in
TRACES §4); until then WS user sends are denied, not admitted on a shared
credential.

## Wired routes (admission layer)

event_router: send_message, `_gateway/run`, respond_to_confirmation,
reactions, ask_user/answer.
conversation_router: archive, unarchive, pause, interrupt, delete, run,
goal ×3, mcp, secrets, confirmation_policy, security_analyzer,
switch_profile, switch_llm, switch_acp_model, switch_acp_effort,
model_router add/update, update, ask_agent, condense, fork, children,
navigate, reprovision; **unload refused** (`df_bulk_refuse` — no
per-conversation authority). The create/start_conversation root route is
NOT patched (M9 create contract owned outside this lane, per coordinator).

## Explicitly NOT guarded / residual risk (reported, not papered over)

1. **Async control effects** (pause/interrupt/resume/delete/run/goal):
   gate = admission + locked recheck immediately before effect; the effect
   itself is async and cannot be held under a DB transaction without
   backend `hold` support. Residual race window between recheck and async
   effect. Strict mode (`strict_hold=True`) refuses these paths outright
   when the backend cannot hold; call sites currently use non-strict and
   the window is DISCLOSED here.
2. **`event_service.run()` alone** (capacity retries consumed inside
   `_run_and_publish`): no message append occurs, so the SDK boundary is
   not crossed; a run without a user-event append is not individually
   attributed. Documented, not gated.
3. **WS handshake binding**: see Transports above.
4. **SDK standalone** (no agent_server importable): gate inert by design;
   a DF deployment always has agent_server installed.
5. **Durable receipt/fence sink**: still K1-blocked; fence process-local.
6. **No per-individual binding / Canvas authorizer yet**: every protected
   path denies until injected (fail closed, by design).

## Verification / proposed checks (coordinator's slot)

1. Syntax/lint of `df_ownership.py`, patched copies, and applied edits.
2. `cd tools/m9/native/backend && python3 -B -m unittest discover -s tests`
   in an isolated synthetic slot (stdlib only; genuine packages stubbed).
3. Re-verify `patch/genuine/*` against RECORD before any apply.
4. `patch --dry-run` of both `.patch` files against a scratch verified tree.
5. Manual review of each `patch/edits/*.editpatch.txt` block against the
   genuine files (UNIQUE-NOTE lines state the uniqueness basis).

## Limitations

- Patch artifacts were authored against RECORD-verified installed bytes via
  static reads; if the deployment reinstalls a different build, re-verify
  before applying.
- The edit-block artifacts for event_service/conversation_service/SDK/api
  are plain-text edit specifications (no genuine tree was copied); apply
  them manually after review.
