-- DarkForest M2-A correction migration V3 (executor A; m2-reads.md amendment).
-- ADDITIVE and idempotent; existing databases restart cleanly (IF NOT EXISTS everywhere).
-- (1) journal.commit_head: per-forest journal position filled under the head lock at commit
--     time; powers ForestReadStore.covers (no sequence-as-watermark). Nullable: rows written
--     before V3 carry NULL and are therefore never "covered".
-- (2) node_flat: the flattened DFS projection that makes window seeks genuine bounded keyset
--     queries (no N+1, no full-forest traversal per window). Rebuilt by ProjectionOps after
--     bulk import and maintained per affected tree on topology mutations.
-- (3) newest-first history keyset index on node_events.

ALTER TABLE journal ADD COLUMN IF NOT EXISTS commit_head BIGINT;

CREATE UNIQUE INDEX IF NOT EXISTS idx_journal_commit_head
    ON journal (forest_id, commit_head);

CREATE TABLE IF NOT EXISTS node_flat (
    forest_id       TEXT NOT NULL,
    node_id         TEXT NOT NULL,
    root_id         TEXT NOT NULL,
    root_sort_key   BIGINT NOT NULL,      -- -root birth: ASC index order == newest-first roots
    workspace_id    TEXT NOT NULL,
    conversation_id TEXT NOT NULL,
    kind            TEXT NOT NULL,
    parent_id       TEXT,
    depth           INT NOT NULL,
    sibling_rank    INT NOT NULL,         -- 1-based position among siblings in child order
    path            TEXT NOT NULL,        -- zero-padded sibling ranks ('0001.0002'); root = ''
    path_ids        TEXT NOT NULL,        -- ancestor ids root-first joined with '/'
    hidden          BOOLEAN NOT NULL,     -- node flag OR (Root) conversation flag
    chain_hidden    BOOLEAN NOT NULL,     -- self or any ancestor hidden
    birth           BIGINT NOT NULL,
    severity        BIGINT NOT NULL,
    status          TEXT NOT NULL,        -- Run status; Root status is read live from conversations
    archived        BOOLEAN NOT NULL DEFAULT FALSE,
    vdc             INT NOT NULL DEFAULT 0,          -- visible descendants (hidden-aware)
    latest_activity BIGINT NOT NULL DEFAULT 0,       -- max source time over VISIBLE subtree
    PRIMARY KEY (forest_id, node_id)
);

-- Window keyset seek: forest equality + DFS order (root birth DESC via sort key, then id, path).
CREATE INDEX IF NOT EXISTS idx_node_flat_window
    ON node_flat (forest_id, root_sort_key, root_id, path);

-- Child-order source for projection rebuild/refresh.
CREATE INDEX IF NOT EXISTS idx_node_flat_parent
    ON node_flat (forest_id, parent_id, severity DESC, birth, node_id);

-- Resolve mapping.
CREATE INDEX IF NOT EXISTS idx_node_flat_conv
    ON node_flat (forest_id, conversation_id);

-- Aggregate (far-zoom) root enumeration: (forest, kind, root birth sort key, root id) so the
-- root page's ORDER BY root_sort_key, root_id is index-ordered (a bounded LIMIT scan, no sort).
CREATE INDEX IF NOT EXISTS idx_node_flat_root
    ON node_flat (forest_id, kind, root_sort_key, root_id);

-- Newest-first history keyset: (node_id, source_time DESC, seq DESC).
CREATE INDEX IF NOT EXISTS idx_node_events_history
    ON node_events (node_id, source_time DESC, seq DESC);