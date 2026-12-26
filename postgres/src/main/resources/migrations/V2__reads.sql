-- DarkForest M2 reads schema (executor A). Versioned migration V2 — ADDITIVE and idempotent
-- (tools/engine/m2-reads.md §3). Claim authority stays in the M1 `conversations` row; the M2
-- tree carries STATIC shape only (no owner/claim columns), plus per-node readable history and
-- positional graves for deterministic removed-anchor fallback.

CREATE TABLE IF NOT EXISTS nodes (
    node_id         TEXT PRIMARY KEY,
    forest_id       TEXT NOT NULL,
    workspace_id    TEXT NOT NULL,
    conversation_id TEXT NOT NULL,
    kind            TEXT NOT NULL,
    parent_id       TEXT,
    status          TEXT NOT NULL DEFAULT 'Growing',
    archived        BOOLEAN NOT NULL DEFAULT FALSE,
    hidden          BOOLEAN NOT NULL DEFAULT FALSE,
    birth           BIGINT NOT NULL,
    severity        BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT nodes_kind_check CHECK (kind IN ('Root', 'Run')),
    CONSTRAINT nodes_root_no_parent CHECK (kind <> 'Root' OR parent_id IS NULL),
    CONSTRAINT nodes_run_has_parent CHECK (kind <> 'Run' OR parent_id IS NOT NULL)
);

-- Newest-root index + keyset seek (roots: birth DESC, node_id ASC).
CREATE INDEX IF NOT EXISTS idx_nodes_roots
    ON nodes (forest_id, workspace_id, birth DESC, node_id) WHERE kind = 'Root';

-- Forest-scoped newest-first enumeration (windows without a workspace scope): forest equality
-- plus birth DESC/node_id order is served entirely by this index (no sort, no seq scan).
CREATE INDEX IF NOT EXISTS idx_nodes_roots_forest
    ON nodes (forest_id, birth DESC, node_id) WHERE kind = 'Root';

-- Ordered child seek (children: severity DESC, birth ASC, node_id ASC).
CREATE INDEX IF NOT EXISTS idx_nodes_children
    ON nodes (forest_id, parent_id, severity DESC, birth, node_id);

-- Resolve mapping: node -> owning conversation.
CREATE INDEX IF NOT EXISTS idx_nodes_conversation
    ON nodes (forest_id, conversation_id);

-- Readable per-node history; paged by keyset on (node_id, seq).
CREATE TABLE IF NOT EXISTS node_events (
    seq         BIGSERIAL PRIMARY KEY,
    node_id     TEXT NOT NULL,
    source_time BIGINT NOT NULL,
    kind        TEXT NOT NULL,
    data        TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_node_events_node ON node_events (node_id, seq);

-- Positional memory of removed nodes (deterministic nearest-neighbor fallback for window anchors).
CREATE TABLE IF NOT EXISTS node_graves (
    node_id      TEXT PRIMARY KEY,
    forest_id    TEXT NOT NULL,
    workspace_id TEXT NOT NULL,
    parent_id    TEXT,
    kind         TEXT NOT NULL,
    birth        BIGINT NOT NULL,
    severity     BIGINT NOT NULL DEFAULT 0
);