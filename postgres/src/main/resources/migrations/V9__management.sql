-- DarkForest M4 management + explanation migration V9 (worker M4-C1; spec
-- tools/engine/m4-management.md §5.4 + tools/engine/m4-pg.md).
-- ADDITIVE only: creates the durable management tables (managed_state, manage_jobs,
-- manage_receipts + manage_receipt_results), the explanation tables (explanation_jobs,
-- explanation_report_items, explanation_refusals) and ONE new closed-vocabulary CHECK on
-- membership_grants.permission that INCLUDES 'Manage'; no existing migration version is
-- rewritten and no existing object is dropped or narrowed. V1-V8 databases converge by
-- applying this one (apply order: the runner appends "V9__management" after V1..V8 in
-- Migrations.Versions). Every statement is guarded (CREATE TABLE IF NOT EXISTS /
-- CREATE INDEX IF NOT EXISTS / DROP CONSTRAINT IF EXISTS + ADD CONSTRAINT), so the
-- migration is idempotent and safe to re-run on a partially-applied database.
--
-- CONTRACT (normative text in tools/engine/m4-management.md; PG interpretation in
-- tools/engine/m4-pg.md):
--   * managed_state — the durable M4 management state of ONE conversation (conversation_id
--     is the GLOBAL primary key, matching conversations.conversation_id). `state` is
--     live / archived / deleted; `Deleted` is TERMINAL (the tombstone preserves owner_id and
--     claim_rev on the conversations row — this table never touches them). Rows are written
--     ONLY by the management interpreter at settle (archive / delete); 'live' exists for
--     schema completeness (the absence of a row is the live baseline).
--   * manage_jobs — one row per accepted management target. UNIQUE (forest_id, actor_id,
--     command_id, conversation_id) is the job identity; `attempt` is the settle CAS token
--     (monotonic per job, 0 while queued, terminal states absorb — no re-queue, no reset,
--     so no ABA re-match). The (forest_id, state, queued_at) index serves the bounded
--     ordered dequeue; (forest_id, state, dispatched_at) serves the read-only abandoned
--     recovery; (forest_id, conversation_id, state) serves the transfer-blocking
--     (in-flight) fold of the claim family and the per-conversation guard reads.
--   * manage_receipts + manage_receipt_results — the durable receipt of a management batch
--     in the SHARED (forest_id, actor_id, command_id) key space (claims `receipts`,
--     creations/creation_refusals, explanation jobs/refusals). `input_hash` is
--     ManageRequest.inputFingerprint; the results child table stores the EXACT ordered
--     per-target outcome (position = request order) so an identical-input replay compares
--     EXACT stored fields and re-authorises per target (a revoked target answers
--     Unavailable with no jobState — the recorded outcome is never disclosed).
--   * explanation_jobs — one row per reserved explanation request (request-only: no job
--     exists without an explicit request; there is NO retry channel and nothing schedules
--     work). UNIQUE (forest_id, actor_id, command_id) is the job identity AND the receipt
--     key; `attempt` is the settle CAS token (monotonic, absorbing terminal states). The
--     diag_* columns carry the SAFE CLOSED PUBLIC diagnostic record (five bounded optional
--     fields + the closed kind) — never raw producer data, user data or credentials.
--   * explanation_report_items — the bounded visible evidence of a Ready report (summary /
--     warning / evidence rows, position-ordered). A report violating its injected bounds is
--     recorded as a bounded Failed (reason reportBoundsExceeded) and its items are NEVER
--     stored; the job row carries the reason only.
--   * explanation_refusals — PRIVATE refusal receipts in the shared key space (disabled /
--     unauthorized / conversationUnavailable / eventNotFound / eventMismatch /
--     notAFailure): the same input replayed after a grant never silently becomes a job;
--     different input under the same ID is CommandIdReuse. The exact request fields are
--     stored for the replay comparison.
--   * membership_grants.permission — V1 carried NO CHECK on the grant column; this
--     migration ADDS the closed-vocabulary guard INCLUDING 'Manage' (m4-management.md
--     §5.1/§5.4: the permission CHECK must carry the new StoreGrant case). The constraint
--     only ever refuses values outside the closed enum (fail loud); it never narrows an
--     existing accepted row (every seeded/inserted grant is in the vocabulary).

-- =================================================================================================
-- durable M4 management state (terminal tombstones live on the conversations row; owner/rev are
-- preserved there and NEVER written by this table)
-- =================================================================================================
CREATE TABLE IF NOT EXISTS managed_state (
    conversation_id TEXT PRIMARY KEY,          -- global key, matches conversations PK
    forest_id       TEXT NOT NULL,
    action          TEXT NOT NULL,             -- the latest explicit management action
    state           TEXT NOT NULL,             -- live | archived | deleted (deleted TERMINAL)
    updated_at      BIGINT NOT NULL,           -- server clock of the last state write
    CONSTRAINT managed_state_action CHECK (action IN ('archive', 'delete')),
    CONSTRAINT managed_state_state CHECK (state IN ('live', 'archived', 'deleted'))
);

CREATE INDEX IF NOT EXISTS idx_managed_state_forest
    ON managed_state (forest_id, state);

-- =================================================================================================
-- management jobs (one per accepted target; settle CAS = forest+actor+command+conversation+attempt)
-- =================================================================================================
CREATE TABLE IF NOT EXISTS manage_jobs (
    forest_id       TEXT NOT NULL,
    actor_id        TEXT NOT NULL,             -- the command owner; guards checked at acceptance
    command_id      TEXT NOT NULL,
    conversation_id TEXT NOT NULL,
    action          TEXT NOT NULL,
    observed_rev    BIGINT NOT NULL,           -- the pinned revision at acceptance
    state           TEXT NOT NULL DEFAULT 'queued',
    attempt         BIGINT NOT NULL DEFAULT 0, -- CURRENT dispatch CAS token; monotonic per job
    queued_at       BIGINT NOT NULL,
    dispatched_at   BIGINT,
    settled_at      BIGINT,
    reason          TEXT,                      -- cancellation / settle reason when terminal
    CONSTRAINT manage_jobs_job_identity UNIQUE (forest_id, actor_id, command_id, conversation_id),
    CONSTRAINT manage_jobs_action CHECK (action IN ('archive', 'delete')),
    CONSTRAINT manage_jobs_state CHECK (state IN ('queued', 'dispatched', 'uncertain', 'applied', 'cancelled')),
    CONSTRAINT manage_jobs_attempt_nonnegative CHECK (attempt >= 0),
    -- Lifecycle consistency: queued is never dispatched/settled; dispatched/uncertain carry
    -- the dispatch time and are never settled (uncertain is RECOVERABLE, not terminal);
    -- applied/cancelled are terminal and always settled.
    CONSTRAINT manage_jobs_dispatch_consistency CHECK (
        (state = 'queued'     AND dispatched_at IS NULL AND settled_at IS NULL) OR
        (state = 'dispatched' AND dispatched_at IS NOT NULL AND settled_at IS NULL) OR
        (state = 'uncertain'  AND dispatched_at IS NOT NULL AND settled_at IS NULL) OR
        (state IN ('applied', 'cancelled') AND settled_at IS NOT NULL)
    ),
    -- A cancellation always carries its reason (accessRevoked / the reject reason).
    CONSTRAINT manage_jobs_cancelled_reason CHECK (state <> 'cancelled' OR reason IS NOT NULL)
);

-- Bounded ordered dequeue: forest -> queued jobs in (queued_at, conversation_id) order.
CREATE INDEX IF NOT EXISTS idx_manage_jobs_queue
    ON manage_jobs (forest_id, state, queued_at);

-- Abandoned-dispatch recovery (read-only `manageAbandoned`): forest -> dispatched/uncertain
-- jobs in dispatch-age order.
CREATE INDEX IF NOT EXISTS idx_manage_jobs_dispatched
    ON manage_jobs (forest_id, state, dispatched_at);

-- Transfer-blocking (in-flight) fold + per-conversation guard reads.
CREATE INDEX IF NOT EXISTS idx_manage_jobs_conversation
    ON manage_jobs (forest_id, conversation_id, state);

-- =================================================================================================
-- management receipts (shared command-key space; exact-input replay + per-target re-authorisation)
-- =================================================================================================
CREATE TABLE IF NOT EXISTS manage_receipts (
    forest_id   TEXT NOT NULL,
    actor_id    TEXT NOT NULL,
    command_id  TEXT NOT NULL,
    action      TEXT NOT NULL,
    input_hash  TEXT NOT NULL,                 -- ManageRequest.inputFingerprint
    created_at  BIGINT NOT NULL,
    CONSTRAINT manage_receipts_action CHECK (action IN ('archive', 'delete')),
    PRIMARY KEY (forest_id, actor_id, command_id)
);

-- The EXACT ordered per-target outcome of the recorded batch (position = request order):
-- `observed_rev` is the PINNED revision of the target (the exact input field), and
-- `outcome_kind`/`outcome_rev` the recorded outcome. An identical-input replay compares
-- these EXACT stored fields and re-authorises per target (a revoked target answers
-- Unavailable with no jobState — the recorded outcome is never disclosed). `job_state` is
-- deliberately NOT stored: a replay re-authorises the CURRENT job state per target (a
-- target with no job defaults to None).
CREATE TABLE IF NOT EXISTS manage_receipt_results (
    forest_id       TEXT NOT NULL,
    actor_id        TEXT NOT NULL,
    command_id      TEXT NOT NULL,
    position        INT NOT NULL,
    conversation_id TEXT NOT NULL,
    observed_rev    BIGINT NOT NULL,           -- the EXACT pinned input revision
    outcome_kind    TEXT NOT NULL,             -- ManageOutcome.wireKey
    outcome_rev     BIGINT NOT NULL,           -- the recorded revision (-1 when none)
    PRIMARY KEY (forest_id, actor_id, command_id, conversation_id),
    CONSTRAINT manage_receipt_results_position_nonnegative CHECK (position >= 0)
);

CREATE INDEX IF NOT EXISTS idx_manage_receipt_results_order
    ON manage_receipt_results (forest_id, actor_id, command_id, position);

-- =================================================================================================
-- explanation jobs (request-only; NO retry channel; settle CAS = forest+actor+command+attempt)
-- =================================================================================================
CREATE TABLE IF NOT EXISTS explanation_jobs (
    forest_id       TEXT NOT NULL,
    actor_id        TEXT NOT NULL,             -- the requester (guards checked at acceptance)
    command_id      TEXT NOT NULL,
    conversation_id TEXT NOT NULL,
    node_id         TEXT NOT NULL,
    event_seq       TEXT NOT NULL,             -- the OPAQUE decimal node_events.seq string
    state           TEXT NOT NULL DEFAULT 'pending',
    attempt         BIGINT NOT NULL DEFAULT 0, -- CURRENT dispatch CAS token; monotonic per job
    created_at      BIGINT NOT NULL,
    updated_at      BIGINT NOT NULL,
    dispatched_at   BIGINT,
    reason          TEXT,                      -- accessRevoked / reportBoundsExceeded / failure reason
    -- SAFE CLOSED PUBLIC diagnostic record (m4-management.md §4): closed kind + five bounded
    -- optional fields. NEVER raw producer data, user data or credentials.
    diag_kind       TEXT NOT NULL,
    diag_activity   TEXT,
    diag_state      TEXT,
    diag_step       TEXT,
    diag_operation  TEXT,
    diag_phase      TEXT,
    PRIMARY KEY (forest_id, actor_id, command_id),
    CONSTRAINT explanation_jobs_state CHECK (state IN ('pending', 'dispatched', 'ready', 'failed')),
    CONSTRAINT explanation_jobs_attempt_nonnegative CHECK (attempt >= 0),
    CONSTRAINT explanation_jobs_diag_kind CHECK (diag_kind IN ('toolError', 'toolDiagnostic', 'failedOutcome')),
    -- Lifecycle consistency: pending is never dispatched; dispatched carries the dispatch
    -- time; ready/failed are terminal (absorbing).
    CONSTRAINT explanation_jobs_dispatch_consistency CHECK (
        (state = 'pending'    AND dispatched_at IS NULL) OR
        (state = 'dispatched' AND dispatched_at IS NOT NULL) OR
        (state IN ('ready', 'failed'))
    ),
    -- A failed job always carries its reason (bounded; never the report).
    CONSTRAINT explanation_jobs_failed_reason CHECK (state <> 'failed' OR reason IS NOT NULL)
);

-- Bounded ordered dequeue: forest -> pending jobs in (created_at, conversation_id, event_seq)
-- order.
CREATE INDEX IF NOT EXISTS idx_explanation_jobs_queue
    ON explanation_jobs (forest_id, state, created_at);

-- Abandoned-dispatch recovery (read-only `explanationAbandoned`): forest -> dispatched jobs
-- in dispatch-age order.
CREATE INDEX IF NOT EXISTS idx_explanation_jobs_dispatched
    ON explanation_jobs (forest_id, state, dispatched_at);

-- =================================================================================================
-- explanation report items (the bounded visible evidence of a Ready report ONLY)
-- =================================================================================================
CREATE TABLE IF NOT EXISTS explanation_report_items (
    forest_id    TEXT NOT NULL,
    actor_id     TEXT NOT NULL,
    command_id   TEXT NOT NULL,
    position     INT NOT NULL,                 -- summary first, then warnings, then evidence
    kind         TEXT NOT NULL,
    event_id     TEXT,                         -- evidence rows only (the bounded event key)
    text         TEXT NOT NULL,
    PRIMARY KEY (forest_id, actor_id, command_id, position),
    CONSTRAINT explanation_report_items_kind CHECK (kind IN ('summary', 'warning', 'evidence')),
    CONSTRAINT explanation_report_items_position_nonnegative CHECK (position >= 0)
);

-- =================================================================================================
-- PRIVATE explanation refusal receipts (shared key space; no job, no disclosure)
-- =================================================================================================
CREATE TABLE IF NOT EXISTS explanation_refusals (
    forest_id       TEXT NOT NULL,
    actor_id        TEXT NOT NULL,
    command_id      TEXT NOT NULL,
    refusal         TEXT NOT NULL,
    input_hash      TEXT NOT NULL,             -- ExplanationRequest.inputFingerprint
    conversation_id TEXT NOT NULL,             -- the EXACT request fields for the replay comparison
    node_id         TEXT NOT NULL,
    event_seq       TEXT NOT NULL,
    refused_at      BIGINT NOT NULL,
    PRIMARY KEY (forest_id, actor_id, command_id),
    CONSTRAINT explanation_refusals_refusal CHECK (refusal IN (
        'disabled', 'unauthorized', 'conversationUnavailable',
        'eventNotFound', 'eventMismatch', 'notAFailure'))
);

-- =================================================================================================
-- membership grant vocabulary: V1 carried NO CHECK on `permission`; ADD the closed-vocabulary
-- guard INCLUDING 'Manage' (m4-management.md §5.1/§5.4). The constraint only refuses values
-- outside the closed StoreGrant enum (fail loud at the storage boundary); it never narrows an
-- existing accepted row.
-- =================================================================================================
ALTER TABLE membership_grants DROP CONSTRAINT IF EXISTS membership_grants_permission_check;
ALTER TABLE membership_grants ADD CONSTRAINT membership_grants_permission_check
    CHECK (permission IN ('Read', 'Claim', 'Plant', 'Manage'));
