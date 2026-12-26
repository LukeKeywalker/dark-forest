-- DarkForest M2-A security correction, migration V4 (executor A; see tools/engine/m2-reads.md A1.4).
-- ADDITIVE only (every statement is IF NOT EXISTS / nullable-defaulted); no existing migration
-- version is rewritten, and V1-V3 databases converge by applying this one (apply order: the
-- runner appends "V4__grave_trust" after V1/V2/V3 in Migrations.Versions).
--
-- node_graves trust metadata (A1.F9): a grave may serve positional memory (removed-anchor window
-- semantics) ONLY while the reader's CURRENT authorization still trusts it.
--
--   hidden                  whether the removed node was hidden at removal time. Production
--                           removeNode never retains hidden graves; the column defaults FALSE so
--                           pre-V4 rows are not retroactively marked hidden.
--
--   own_conversation_id     the conversation the removed node belonged to (scope re-checked at
--                           every read against CURRENT conversation visibility).
--   root_conversation_id    the true-root conversation of the removed subtree (likewise).
--
-- DENY-BY-DEFAULT (round-4 grant): UNKNOWN (NULL) scope DEFAULTS TO DENY. A grave whose scope was
-- never recorded — a pre-V4 row, or an e2e/harness grave injected without explicit scope — is
-- REDACTED by the read-side trust filter (treated as untrusted; the removed anchor degrades to
-- the window-start shape), never served as "unconstrained". Existing rows therefore go dark
-- until the harness records explicit scope. COORDINATION (D): e2e/harness/m2.mjs removeNodeScript
-- currently inserts only the legacy seven columns; to keep removed-anchor graves functional it
-- must also record own_conversation_id / root_conversation_id (and hidden=TRUE when removing a
-- HIDDEN node). Exact changes are specified in tools/engine/m2-reads.md A1.4.

ALTER TABLE node_graves ADD COLUMN IF NOT EXISTS hidden BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE node_graves ADD COLUMN IF NOT EXISTS own_conversation_id TEXT;
ALTER TABLE node_graves ADD COLUMN IF NOT EXISTS root_conversation_id TEXT;