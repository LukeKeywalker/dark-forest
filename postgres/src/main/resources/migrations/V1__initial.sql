-- DarkForest M1 initial schema (Worker A). Versioned migration V1.
-- Synthetic-only production-shaped storage (contract.md §5). Claim revisions are independent
-- of producer metadata; there are no leases. owner_id is nullable and claim_rev is a nonnegative
-- bigint kept through release (rewrite plan §3).

CREATE TABLE IF NOT EXISTS forests (
    forest_id  TEXT PRIMARY KEY,
    head       BIGINT NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS workspaces (
    forest_id    TEXT NOT NULL,
    workspace_id TEXT NOT NULL,
    PRIMARY KEY (forest_id, workspace_id)
);

-- NOTE: the grant column is named `permission` because `grant` is a SQL reserved word.
CREATE TABLE IF NOT EXISTS membership_grants (
    forest_id    TEXT NOT NULL,
    actor_id     TEXT NOT NULL,
    workspace_id TEXT NOT NULL,
    permission   TEXT NOT NULL,
    PRIMARY KEY (forest_id, actor_id, workspace_id, permission)
);

CREATE TABLE IF NOT EXISTS conversations (
    conversation_id TEXT PRIMARY KEY,
    forest_id       TEXT NOT NULL,
    workspace_id    TEXT NOT NULL,
    status          TEXT NOT NULL,
    archived        BOOLEAN NOT NULL DEFAULT FALSE,
    hidden          BOOLEAN NOT NULL DEFAULT FALSE,
    owner_id        TEXT,                 -- nullable; kept through release
    claim_rev       BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT conversations_claim_rev_nonnegative CHECK (claim_rev >= 0)
);

CREATE INDEX IF NOT EXISTS idx_conversations_workspace ON conversations (forest_id, workspace_id);

-- Readable synthetic history; indexed by conversation then insertion order.
CREATE TABLE IF NOT EXISTS events (
    seq             BIGSERIAL PRIMARY KEY,
    conversation_id TEXT NOT NULL,
    source_time     BIGINT NOT NULL,
    kind            TEXT NOT NULL,
    data            TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_events_conversation ON events (conversation_id, seq);

-- Idempotency receipts: unique (forest, actor, commandId); recorded outcome for replays.
-- `conversation_id` is the command's target, stored in the SAME transaction as the receipt so an
-- independent receipt lookup can re-authorise against CURRENT access (a revoked/hidden target must
-- never surface its recorded owner/revision). The PK stays (forest, actor, commandId).
CREATE TABLE IF NOT EXISTS receipts (
    forest_id       TEXT NOT NULL,
    actor_id        TEXT NOT NULL,
    command_id      TEXT NOT NULL,
    conversation_id TEXT NOT NULL,
    input_hash      TEXT NOT NULL,
    outcome_kind    TEXT NOT NULL,
    observed_owner  TEXT,
    observed_rev    BIGINT NOT NULL,
    PRIMARY KEY (forest_id, actor_id, command_id)
);

-- Audit of every decided command (change or refusal).
CREATE TABLE IF NOT EXISTS audit (
    seq               BIGSERIAL PRIMARY KEY,
    forest_id         TEXT NOT NULL,
    actor_id          TEXT NOT NULL,
    conversation_id   TEXT NOT NULL,
    command_id        TEXT NOT NULL,
    outcome_kind      TEXT NOT NULL,
    rev_before        BIGINT NOT NULL,
    rev_after         BIGINT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_audit_forest ON audit (forest_id, seq);

-- Change journal; batches commit together with the forest_head increment.
CREATE TABLE IF NOT EXISTS journal (
    seq               BIGSERIAL PRIMARY KEY,
    forest_id         TEXT NOT NULL,
    conversation_id   TEXT NOT NULL,
    op                TEXT NOT NULL,
    rev_before        BIGINT NOT NULL,
    rev_after         BIGINT NOT NULL,
    owner_after       TEXT
);

CREATE INDEX IF NOT EXISTS idx_journal_forest ON journal (forest_id, seq);