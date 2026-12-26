-- DarkForest M3 creation migration V7 (executor B; spec tools/engine/m3-creation.md).
-- ADDITIVE only: creates the durable creation-receipt/outbox table `creations` plus the
-- pre-reservation collision guard trigger on `conversations`; no V1-V6 object is rewritten or
-- altered, and V1-V6 databases converge by applying this one (apply order: the runner appends
-- "V7__creation" after V1..V6 in Migrations.Versions). Every statement is guarded
-- (CREATE TABLE IF NOT EXISTS / CREATE OR REPLACE FUNCTION / DROP TRIGGER IF EXISTS), so the
-- migration is idempotent and safe to re-run on a partially-applied database.
--
-- CONTRACT (summary; normative text in tools/engine/m3-creation.md):
--   * ONE row per reserved creation uuid (PRIMARY KEY). The canonical conversation id is
--     deterministically `canvas:<uuid>` and is NEVER re-minted: reconciliation of an abandoned
--     dispatch or an ambiguous remote result is a lookup by this uuid ONLY.
--   * `UNIQUE (forest_id, actor_id, command_id)` — the durable receipt key. It SHARES the
--     command-key space with the V1 `receipts` table: the store rejects a claim command whose
--     key holds a creation receipt and vice versa (CommandIdReuse), so command IDs are
--     globally unique per actor+forest across BOTH command families.
--   * Lifecycle: phase pending -> confirmed | failed | uncertain (terminal, never claimable;
--     NO conversations row is ever created for failed/uncertain). Dispatch state
--     queued -> dispatched -> settled is the worker outbox lifecycle; `attempts` is the CAS
--     token a settle must present (guarded CAS / stale outcomes). Abandoned-dispatch recovery
--     is a READ-ONLY bounded lookup over (forest_id, dispatch_state, dispatched_at) — the
--     idx_creations_forest_dispatched index below — returning the already-assigned attempts;
--     a duplicate lookup is safe because settle is CAS-guarded.
--   * An UNAUTHORIZED plant is also reserved, as a row in the separate PRIVATE
--     `creation_refusals` table (same (forest, actor, command_id) key space): no uuid, no job,
--     no disclosure; the same input replayed after a grant never silently becomes a plant.
--   * Confirmation happens EXACTLY ONCE (the store CASes phase pending -> confirmed inside the
--     settling transaction, then inserts the conversations + nodes rows, the audit row, the
--     journal row and the forest_head increment and sends the wake-up NOTIFY together).
--   * The V6 routing-stamp triggers stage the view epoch automatically for the conversations /
--     nodes / journal writes above (no new stamp participant is added here).

CREATE TABLE IF NOT EXISTS creations (
    uuid           TEXT PRIMARY KEY,          -- server-supplied reservation uuid (validated shape)
    forest_id      TEXT NOT NULL,
    actor_id       TEXT NOT NULL,             -- the requester (author-only visibility)
    command_id     TEXT NOT NULL,
    workspace_id   TEXT NOT NULL,
    profile        TEXT NOT NULL,
    input_hash     TEXT NOT NULL,             -- Plant.inputFingerprint (idempotency)
    planted_at     BIGINT NOT NULL,           -- server-supplied clock at reservation
    phase          TEXT NOT NULL DEFAULT 'pending',
    dispatch_state TEXT NOT NULL DEFAULT 'queued',
    attempts       BIGINT NOT NULL DEFAULT 0, -- dispatched-count; the settle CAS token
    dispatched_at  BIGINT,
    settled_at     BIGINT,
    settle_outcome TEXT,                      -- confirmed | failed | uncertain (terminal only)
    settle_reason  TEXT,
    CONSTRAINT creations_pk_uuid CHECK (uuid <> ''),
    CONSTRAINT creations_phase CHECK (phase IN ('pending', 'confirmed', 'failed', 'uncertain')),
    CONSTRAINT creations_dispatch_state CHECK (dispatch_state IN ('queued', 'dispatched', 'settled')),
    CONSTRAINT creations_attempts_nonnegative CHECK (attempts >= 0),
    -- Terminal phases are settled exactly (with outcome + time); pending is never settled.
    CONSTRAINT creations_phase_dispatch_consistency CHECK (
        (phase = 'pending'   AND dispatch_state <> 'settled') OR
        (phase <> 'pending'  AND dispatch_state = 'settled'
                            AND settled_at IS NOT NULL AND settle_outcome IS NOT NULL)
    ),
    -- dispatched_at is present exactly while/after dispatch began.
    CONSTRAINT creations_dispatch_at_consistency CHECK (
        (dispatch_state = 'queued'     AND dispatched_at IS NULL) OR
        (dispatch_state = 'dispatched' AND dispatched_at IS NOT NULL) OR
        (dispatch_state = 'settled')
    ),
    UNIQUE (forest_id, actor_id, command_id)
);

-- Bounded ordered dequeue index: forest -> queued jobs in (planted_at, uuid) order.
CREATE INDEX IF NOT EXISTS idx_creations_forest_queue
    ON creations (forest_id, dispatch_state, planted_at);

-- Abandoned-dispatch recovery index (read-only `abandoned(...)` lookup): forest -> dispatched
-- jobs in dispatch-age order. The recovery query additionally filters phase = 'pending'.
CREATE INDEX IF NOT EXISTS idx_creations_forest_dispatched
    ON creations (forest_id, dispatch_state, dispatched_at);

-- =================================================================================================
-- PRIVATE refusal receipts (spec m3-creation.md §2.1/§3): an unauthorized plant is still reserved
-- under the shared command key, with its EXACT input fields, so (a) the same input replayed
-- after a grant never silently becomes a plant, and (b) reuse with different input — including
-- across the Claim family — is a CommandIdReuse. No uuid, no job, no disclosure; the paired
-- audit row uses an empty conversation-id sentinel (a refusal has no canonical conversation).
-- =================================================================================================
CREATE TABLE IF NOT EXISTS creation_refusals (
    forest_id    TEXT NOT NULL,
    actor_id     TEXT NOT NULL,
    command_id   TEXT NOT NULL,
    workspace_id TEXT NOT NULL,
    profile      TEXT NOT NULL,
    input_hash   TEXT NOT NULL,
    refused_at   BIGINT NOT NULL,
    PRIMARY KEY (forest_id, actor_id, command_id)
);

-- =================================================================================================
-- Pre-reservation collision rejection (storage-boundary backstop for EVERY writer, present and
-- future — including the M3 ingest writer): a `conversations` row whose id is the canonical
-- `canvas:<uuid>` of a creation that is NOT confirmed may never be inserted. The confirming
-- transaction CASes the phase to 'confirmed' BEFORE inserting the conversation row, so the
-- guard passes for the one legal writer and raises for anyone else (early observer events must
-- be staged against the reservation, not materialised early — spec m3-creation.md §5).
-- The guard extracts the uuid with `substring(NEW.conversation_id, 8)` ('canvas:' is 7 chars;
-- Creation.CanonicalPrefixLength + 1) so the lookup hits the creations uuid PRIMARY KEY instead
-- of scanning with a concatenated column expression.
-- =================================================================================================

CREATE OR REPLACE FUNCTION darkforest_creation_pre_reserved_guard() RETURNS trigger
    LANGUAGE plpgsql
AS $fn$
BEGIN
    IF NEW.conversation_id LIKE 'canvas:%' AND EXISTS (
        SELECT 1 FROM creations c
        WHERE c.uuid = substring(NEW.conversation_id, 8)
          AND c.phase <> 'confirmed'
    ) THEN
        RAISE EXCEPTION 'creation conversation pre-reserved and not confirmed: %',
            NEW.conversation_id
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$fn$;

DROP TRIGGER IF EXISTS darkforest_creation_pre_reserved_conv_ins ON conversations;
CREATE TRIGGER darkforest_creation_pre_reserved_conv_ins
    BEFORE INSERT ON conversations
    FOR EACH ROW EXECUTE FUNCTION darkforest_creation_pre_reserved_guard();