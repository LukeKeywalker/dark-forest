-- DarkForest M9 live-create ([DF-M9-LIVE-CREATE]) migration V10: durable VERIFIED ACTOR
-- BINDINGS for the creation family (spec: core/CreationBinding.scala + core/CreationGuard.scala).
--
-- ADDITIVE ONLY and OPT-IN: this version is NOT part of Migrations.Versions (V1–V9). The M8
-- private runtime readiness probe and the M8 mirror DB pin the recorded schema to EXACTLY
-- V1–V9 (docs/m8-live-read-only-forest.md §3: "No V10; uses V1–V9"; PrivateMain
-- privateReadiness is EXACT-set equality — an extra version is drift => not ready). V10 is
-- applied ONLY by the M9 live-create store (PgStore `verifiedBindings = true` /
-- PgStore.createForLiveCreate, via Migrations.M9LiveVersions), keeping the M8 read-only store
-- and every legacy route byte-identical. Every statement is guarded (CREATE TABLE IF NOT
-- EXISTS / CREATE INDEX IF NOT EXISTS), so the migration is idempotent and safe to re-run.
--
-- CONTRACT (normative text in core/CreationBinding.scala):
--   * ONE row per reserved creation uuid, keyed (forest_id, uuid): the binding correlates by
--     the STABLE SERVER-RESERVED UUID ONLY — never by a client-supplied label, never a second
--     id. `actor_id` MUST equal the creation's persisted original requester (enforced in the
--     store transaction; an identity is never substituted).
--   * `identity_ref` is an OPAQUE, BOUNDED (1..256 characters), control-character-free
--     reference to the server-verified individual identity (gateway session/subject reference).
--     It is NEVER a credential, NEVER echoed/logged, and NEVER a client-supplied actor. The
--     control-character bound is enforced at the store entry (the SQL CHECK carries the
--     length bound only).
--   * The binding is persisted STRICTLY BEFORE dispatch (the store admits it only while the
--     creation is phase 'pending' AND dispatch_state 'queued'); the dequeue gate holds any
--     unbound queued job and the confirmation gate refuses to confirm without a matching
--     binding. An existing binding is NEVER replaced (idempotent replay / conflict refusal).
--   * No triggers, no FKs, no changes to any V1–V9 object: enforcement lives in the store
--     transaction (topology lock -> creation row lock), the same discipline as V7.

CREATE TABLE IF NOT EXISTS creation_bindings (
    forest_id    TEXT NOT NULL,
    uuid         TEXT NOT NULL,             -- the stable server-reserved creation uuid
    actor_id     TEXT NOT NULL,             -- the VERIFIED individual == the persisted requester
    identity_ref TEXT NOT NULL,             -- opaque bounded verified-identity reference
    verified_at  BIGINT NOT NULL,           -- server clock at verification
    CONSTRAINT creation_bindings_pk PRIMARY KEY (forest_id, uuid),
    CONSTRAINT creation_bindings_uuid_nonempty CHECK (uuid <> ''),
    CONSTRAINT creation_bindings_actor_nonempty CHECK (actor_id <> ''),
    CONSTRAINT creation_bindings_identity_ref_bounded
        CHECK (char_length(identity_ref) BETWEEN 1 AND 256)
);

-- Actor-scoped lookup/audit index (bounded; the PK serves the uuid correlation path).
CREATE INDEX IF NOT EXISTS idx_creation_bindings_actor
    ON creation_bindings (forest_id, actor_id);