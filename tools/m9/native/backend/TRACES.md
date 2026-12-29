# M9 native backend lane — genuine-source trace to the final mutation boundary

Lane: `[DF-M9-LIVE-CREATE]` / `tools/m9/native/backend/`. Static review and
patch artifacts ONLY. No live installation, dashboard, preview or ledger was
modified. No code was executed in this lane.

## 1. Source verification (what "genuine" means here)

Genuine Agent Server source located at
`~/Projects/openhands/.local/runtime/agent-server/lib/python3.12/site-packages/openhands/agent_server/`
(installed by `scripts/backend-install.sh` via `uv pip sync` from
`requirements/agent-server.lock`, pinning `openhands-agent-server==1.69.0`).

Every file reviewed/patched was verified byte-for-byte against the
`openhands_agent_server-1.69.0.dist-info/RECORD` sha256 digests (URL-safe
base64): auth.py, event_router.py, conversation_router.py,
conversation_service.py, event_service.py, message_sender.py, api.py,
dependencies.py, jwt_auth.py — ALL MATCH. `patch/genuine/` holds
hash-verified pristine copies of the two patched files; the patches are
diffs against those copies.

**The installed copy is a live/runtime artifact and was NOT edited.** All
edits live in `patch/patched/` (candidate) and are delivered as reviewable
diffs (`patch/*.patch`) plus one new file (`patch/new/.../df_ownership.py`).

## 2. Component distinction (wrapper vs SDK vs dashboard vs backend vs assets)

| Component | Location | Role |
|---|---|---|
| Installer/wrapper | `~/Projects/openhands/scripts/backend-install.sh`, `backend.sh`, `backend-service.py`, `install.sh` | Shell/Python install + service supervision. NOT server logic. |
| Canvas UI/transport (distributed asset) | npm `@openhands/agent-canvas@1.54.0` (`requirements/package.json`) | Client/transport bundle. NOT the backend. |
| Dashboard/observer | `~/Projects/openhands/agent-dashboard/` (`agent_forest/web`, `observers`, `host`) | Read-oriented dashboard + host clients. Out of scope; untouched. |
| **Real backend** | `openhands/agent_server` in the runtime venv (1.69.0, RECORD-verified) | FastAPI routers/services; THE mutation surface this lane patches. |
| SDK | `openhands/sdk` (same venv) | `Conversation.send_message` etc. — final primitive layer beneath the backend. |

No directory name was taken as proof of deployment; the RECORD hashes and
the lock manifest are the verification basis.

## 3. Direct message/event send path → final mutation boundary

```
HTTP POST /api/conversations/{id}/events
  event_router.send_message                      (event_router.py:276)
    ├─ sender resolution: sender_message_line / project_sender_line
    │    (message_sender.py; SenderError -> 422; project scoping via tags)
    ├─ _refuse_during_gateway_run                (event_router.py:328)
    └─ async with event_service._gateway_run_lock:
         event_service.send_message              (event_service.py:1007)
           ├─ stop_goal_loop() unless _from_goal_loop/keep_goal_loop
           ├─ run_state_op(send_message, message)
           │    └─ SDK LocalConversation.send_message
           │         (sdk/conversation/impl/local_conversation.py:2547)
           │           ├─ _park_or_lock_state -> _inbox.append  (parked
           │           │    while a step holds the state lock)
           │           └─ _append_user_message   (local_conversation.py:2634)
           │                └─ self._on_event(user_msg_event)  (:2674)
           │                     = FINAL MUTATION BOUNDARY: the SDK's
           │                       synchronous FIFO state lock
           │                       (self._state), per-process, NOT a DB lock.
           └─ if run: interrupt/re-run choreography (below)
```

Key facts (confirming reference findings F1–F4 on genuine source):

- **No per-route principal wiring**: routes authenticate via dependency
  checks; `auth.authenticate` (auth.py:56) yields `Principal` with a subject
  ONLY for the verified-JWT path. Session API keys and the internal
  credential are shared/ambient — never individual (F2 confirmed).
- **Locking is per-process asyncio**: `_gateway_run_lock` +
  `_active_gateway_runs` (event_service.py:328-329),
  `_conversation_lifecycle` asyncio lock (conversation_service.py:1188),
  SDK FIFO `_state` lock. No DB-level lock anywhere (F3 confirmed).
- **Direct surfaces span HTTP, gateway transport and execution controls**
  (F4 confirmed): see §4/§5.

## 4. Queued / delayed / retried / internal actions (all bypass the HTTP
guard surface — each was traced):

| Path | Location | Behavior |
|---|---|---|
| Gateway transport run | `event_router._gateway_run_endpoint` (:346) → `run_gateway_message` (:356) → `_run_gateway_message` (:382) | Holds `_gateway_run_lock` for the whole turn; `GatewayTimeout(retry_safe=True)` on deadline; only caller of `run_gateway_message` is the HTTP endpoint (verified by grep). |
| Capacity retry | `event_service.send_message` raises `ConversationRunLimitExceeded` AFTER saving the message ("retry /run without resending"); `_rerun_requested` / `_acp_internal_rerun_requested` re-arm flags (event_service.py:1069-1100) | Message already persisted; run deferred. |
| Delayed saved-message run | `event_service.run_saved_message_when_free` (:1112) — called from `project_wake.py:222` | Waits for a run slot, then runs a message saved earlier. Internal; no principal. |
| ACP internal re-run | `send_message` supersede branch: `_pin_run_session`, `interrupt(internal_acp_rerun=True)`, `run(acp_internal_rerun_generation=...)` | Destroys the in-flight prompt and re-runs internally. |
| Goal loop | `event_service` goal loop sends `RESUME_PROMPT` nudges with `send_message(..., run=False, _from_goal_loop=True)` and sender `GOAL_LOOP_SENDER`; loops `run()` until terminal/stuck | Server-delivered messages that look like user sends. |

**Consequence:** a router-only guard is insufficient. Second-pass
disposition: every seam above is gated in `patch/edits/` —
`event_service.send_message`/controls require the bound original
`DFExecution`; `run_saved_message_when_free` refuses without it; the SDK
`_append_user_message` final boundary holds the authority lock through the
synchronous emission or refuses (`DENY_EFFECT_UNGUARDED`). The owner is
never fed from the DB as the caller. WebSocket transports
(`session_socket.py:532`, `sockets.py:344`) converge on
`event_service.send_message` and are therefore refused until a handshake
binds a verified execution (seam: `_accept_authenticated_websocket` /
`_inbound_loop`); that binding is future work, disclosed, not admitted on
a shared credential.

## 5. Agent control / mutation surfaces → ConversationService

`conversation_router.py` controls (genuine line numbers): start :383,
unload :433, pause :452, interrupt :467, delete :486, run :507, goal
start/stop/resume :538/:569/:595, mcp :620, secrets :645, confirmation
policy :668, security analyzer :685, switch profile :707, switch LLM :735,
update :963, ask_agent :990, condense :1011, fork :1038, start_child :1089,
navigate :1118, archive :302, unarchive :317. All reach
`ConversationService` methods (`pause_conversation` :2044,
`interrupt_conversation` :2056, `resume_conversation` :2073,
`delete_conversation` :2107, `update_conversation` :2200,
`set_conversation_archived` :2264), each under the per-process
`_conversation_lifecycle` lock. Event controls:
`respond_to_confirmation` (event_router.py:447), `react_to_message` (:489),
`answer_ask_user` (:535).

The final mutation boundary for all of these is the same SDK state-locked
conversation object (or the file/persistence stores behind
`ConversationService`); there is no transactional boundary to hook below
the routers, which is exactly why enforcement belongs at the router/entry
seams with an injected DB-locking backend (df_ownership contract).
