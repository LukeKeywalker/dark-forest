-- DarkForest M3 ingest migration V8 (executor F; spec tools/engine/m3-store.md).
-- ADDITIVE only: creates the three agreed ingest tables (e2e/m3-ingest.md §6 column names),
-- the per-forest source-revision counter, and a nullable dedup column on `node_events`; no
-- V1-V7 object is rewritten or altered, and V1-V7 databases converge by applying this one
-- (apply order: the runner appends "V8__ingest" after V1..V7 in Migrations.Versions). Every
-- statement is guarded (CREATE TABLE IF NOT EXISTS / IF NOT EXISTS index / DROP-free ALTER ADD
-- COLUMN IF NOT EXISTS), so the migration is idempotent and safe to re-run.
--
-- CONTRACT (normative text in tools/engine/m3-store.md):
--   * ingest_events  — the durable producer event log. `payload` is the canonical
--     ProducerJson.encodeEvent JSON (sorted keys; NO Java serialization); `source_time` keeps
--     the FULL-PRECISION producer clock (Unix seconds, Double) while the M2-facing millis
--     conversion lives in the bridge rows. UNIQUE (forest_id, event_id) == "unique
--     forest/event"; the covering index serves the forest/node/time/event history walk.
--   * ingest_nodes   — the reducer's node rows: `record` is the canonical
--     ProducerJson.encodeNode JSON ({born, fields:{key:{clock,t,value}}}); `parent_id` is the
--     record's Parent clock target, denormalized and indexed for the bounded chain walk.
--   * ingest_managed — one management record per conversation; `conversation_id` is the UUID
--     WITHOUT the 'canvas:' prefix (the reducer's node.drop(7) key); `action` is lowercase
--     archive/active/delete (delete tombstones are terminal — produced only by the separately
--     assigned management path; ingest respects them); `event_id` NULL marks a confirmed LOCAL
--     action (wins exact time ties).
--   * ingest_meta    — the store-side source-revision counter (C contract §7.8): bumped by the
--     enrichment count once per accepted batch, in the same transaction. Internal bookkeeping.
--   * node_events.ingest_event_id — nullable bridge dedup key: the M2 materialization writes
--     ONE bounded-safe history row per (node, event); a replay enrichment UPDATES that row
--     instead of duplicating it. Pre-V8 rows carry NULL and are untouched by the partial index.

CREATE TABLE IF NOT EXISTS ingest_events (
    forest_id   TEXT NOT NULL,
    event_id    TEXT NOT NULL,             -- producer id: 1..256 code points, any characters
    node_id     TEXT NOT NULL,
    source_time DOUBLE PRECISION NOT NULL, -- full-precision producer clock (Unix seconds)
    kind        TEXT NOT NULL,             -- one of the 14 producer kind strings
    payload     TEXT NOT NULL,             -- canonical ProducerJson.encodeEvent JSON
    PRIMARY KEY (forest_id, event_id)
);

CREATE INDEX IF NOT EXISTS idx_ingest_events_node_time
    ON ingest_events (forest_id, node_id, source_time, event_id);

CREATE TABLE IF NOT EXISTS ingest_nodes (
    forest_id TEXT NOT NULL,
    node_id   TEXT NOT NULL,
    parent_id TEXT,                        -- derived from the record's Parent clock (indexed)
    record    TEXT NOT NULL,               -- canonical ProducerJson.encodeNode JSON
    PRIMARY KEY (forest_id, node_id)
);

CREATE INDEX IF NOT EXISTS idx_ingest_nodes_parent
    ON ingest_nodes (forest_id, parent_id);

CREATE TABLE IF NOT EXISTS ingest_managed (
    forest_id       TEXT NOT NULL,
    conversation_id TEXT NOT NULL,         -- UUID WITHOUT the 'canvas:' prefix
    action          TEXT NOT NULL,
    changed         DOUBLE PRECISION NOT NULL,
    event_id        TEXT,                  -- NULL = confirmed LOCAL action (wins exact ties)
    PRIMARY KEY (forest_id, conversation_id),
    CONSTRAINT ingest_managed_action CHECK (action IN ('archive', 'active', 'delete'))
);

CREATE TABLE IF NOT EXISTS ingest_meta (
    forest_id       TEXT PRIMARY KEY,
    source_revision BIGINT NOT NULL DEFAULT 0
);

-- Bridge dedup key for M2-materialized history rows (nullable; partial unique index).
ALTER TABLE node_events ADD COLUMN IF NOT EXISTS ingest_event_id TEXT;

CREATE UNIQUE INDEX IF NOT EXISTS idx_node_events_ingest
    ON node_events (node_id, ingest_event_id) WHERE ingest_event_id IS NOT NULL;