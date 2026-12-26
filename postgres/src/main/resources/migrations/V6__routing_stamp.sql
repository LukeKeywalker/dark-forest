-- DarkForest M2 routing-stamp migration V6 (see tools/engine/m2-reads.md A3).
-- ADDITIVE only: creates the stamp singleton + a per-transaction dirty QUEUE + bump/flush
-- functions + their triggers; no existing migration version is rewritten, no existing
-- constraint/index/table is altered, and V1-V5 databases converge by applying this one (apply
-- order: the runner appends "V6__routing_stamp" after V1..V5 in Migrations.Versions). Every
-- statement is guarded (CREATE TABLE IF NOT EXISTS / CREATE OR REPLACE FUNCTION / DROP TRIGGER IF
-- EXISTS), so the migration is idempotent and safe to re-run on a partially-applied database.
--
-- WHY: a COMPLETE journalRange proves which journal rows exist in a head suffix, but it CANNOT
-- prove that view-affecting state OUTSIDE the journal is unchanged (an unjournaled grant,
-- conversation hide, node/topology edit, grave, or claim drift coincident with an activity-head
-- advance would leave a server-side skip silently stale). This migration adds a conservative
-- TRANSACTIONAL dependency stamp so a skip is only taken when the journal suffix is proven AND
-- the stamp shows no unjournaled view-affecting drift AND the claimWrites delta equals the exact
-- journaled claim+release count over the proven suffix.
--
-- LOCK-SAFETY (the reason for the QUEUE): the stamp counters must NOT be bumped mid-transaction.
-- An AFTER-statement trigger that UPDATEd the singleton directly would acquire the singleton row
-- lock at an arbitrary point, and later statements in the SAME transaction (e.g. addNode's
-- DELETE node_graves -> INSERT nodes -> node_flat projection write; or a V5 visibility flip that
-- locks the node_flat region and then the stamp) would take the singleton lock and OTHER locks in
-- an order that inverts between concurrent transactions => deadlock. Instead:
--   * bump triggers only stage a per-transaction dirty record in a SEPARATE tiny queue keyed by
--     txid_current(). The queue row is PRIVATE to the transaction (unique txid => no cross-tx
--     contention, no singleton lock mid-transaction). View-dirty is a statement-level flag;
--     claim is a ROW-level counter (counts the real number of affected rows). Both coalesce into
--     ONE queue row per transaction via ON CONFLICT.
--   * a DEFERRABLE INITIALLY DEFERRED AFTER-INSERT CONSTRAINT TRIGGER on the queue flushes at
--     PRECOMMIT: it DELETEs the queue row RETURNING the accumulated deltas and bumps the singleton
--     ONCE. The singleton lock is therefore acquired ONLY at commit -- after every user-table lock
--     has been taken WITHIN the transaction. This keeps the STAMP itself out of the mid-transaction
--     lock picture: it can never invert with a user lock taken earlier in the SAME transaction
--     (addNode's node_graves/nodes writes, or a V5 visibility flip's node_flat region), because the
--     stamp is simply not held mid-transaction. This is NOT a claim of overall deadlock-freedom:
--     user-table lock ordering remains M1's responsibility (advisory -> conversations -> grants ->
--     forest head), and concurrent transactions that invert THOSE locks can still deadlock exactly
--     as before -- the stamp just adds no new mid-transaction lock participant.
--   * rollback is atomic: the queue INSERT and the precommit bump are inside the transaction; a
--     rollback removes both and the deferred trigger never commits a bump.
--
-- DESIGN NOTES / CONTRACT:
--   * ONE tiny singleton row routing_stamp(id=1): view_epoch + claim_writes are plain BIGINT
--     COUNTERS, deliberately NOT the journal `seq` (seq is a per-row identity, not a state epoch).
--     Both columns are CHECK-ed non-negative. A counter overflow is NOT claimed impossible: if a
--     BIGINT add ever overflows, PostgreSQL raises "bigint out of range" and the precommit bump
--     fails, aborting the commit (fail closed) rather than wrapping.
--   * view_epoch is staged by AFTER-STATEMENT triggers (once per statement => bulk-safe, NEVER a
--     bulk row trigger) for every view-affecting change the journal alone cannot prove:
--       - membership_grants, workspaces, nodes, node_graves: INSERT / UPDATE / DELETE / TRUNCATE
--       - conversations: INSERT / DELETE / TRUNCATE + UPDATE OF every NON-CLAIM column
--         (conversation_id, forest_id, workspace_id, status, archived, hidden)
--       - node_flat: INSERT / DELETE / TRUNCATE + UPDATE OF every column EXCEPT latest_activity
--       - journal: DELETE / UPDATE / TRUNCATE (a PRUNE invalidates any stale proof; appends are
--         proven by journalRange and deliberately do NOT stage)
--   * claim_writes is staged by a SEPARATE AFTER-UPDATE-OF(owner_id, claim_rev) ROW trigger on
--     conversations (the only row-level trigger here; claims are per-conversation user actions,
--     never a bulk/activity path), counting the REAL number of affected rows.
--   * EXCLUDED from view_epoch (so the 1M-scale activity hot path NEVER touches these counters):
--     node_events inserts, node_flat latest_activity-only updates, journal appends, and
--     conversations not touched by an activity batch.
--   * NO data re-scan of grants/forest: each stage is a single-row queue upsert; the flush is a
--     single-row singleton bump.
--   * FAIL CLOSED on a missing/ambiguous singleton: the precommit flush RAISES if the bump does
--     not affect exactly one row, so a write that should have been stamped can never commit
--     unstamped. The queue holds ZERO committed rows (the flush DELETEs the row precommit; a
--     rollback removes the stage). There is NO stamp reset/reuse on recovery: committed counters
--     are monotonic and survive; uncommitted transactions simply vanish.
--   * UNSUPPORTED MODE: the flush constraint trigger is INITIALLY DEFERRED. Production code MUST
--     NOT issue SET CONSTRAINTS (an IMMEDIATE setting would fire the flush per row mid-transaction
--     and reintroduce the lock inversion). No production path sets it.
--
-- TRUST ASSUMPTIONS (documented boundary, NOT a proof):
--   * Only TRUSTED claim/release journal writers are assumed to update exactly ONE correct row per
--     journaled claim/release. The claimWrites delta check ENFORCES this against the journal: any
--     writer updating a different number of rows makes delta != journaled count => the consumer
--     treats it as NO-SKIP (fail safe). A future legitimate MULTI-ROW claim writer would require
--     updated protocol accounting.
--   * This stamp is NOT a proof against a FORGED journal row, nor against DIRECT alteration of the
--     internal routing_stamp / routing_stamp_queue counters (e.g. raw SQL UPDATE on the singleton
--     or queue). Those are trusted-internal tables; the stamp raises the bar for UNJOURNALED
--     application-level drift, it does not defend against someone who can already run arbitrary
--     DDL/DML on the internal counters.

-- =================================================================================================
-- singleton stamp row (global conservative invalidation; transactional counter, never journal seq)
-- =================================================================================================
CREATE TABLE IF NOT EXISTS routing_stamp (
    id           SMALLINT PRIMARY KEY DEFAULT 1,
    view_epoch   BIGINT NOT NULL DEFAULT 0,
    claim_writes BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT routing_stamp_singleton CHECK (id = 1),
    CONSTRAINT routing_stamp_view_epoch_nonnegative CHECK (view_epoch >= 0),
    CONSTRAINT routing_stamp_claim_writes_nonnegative CHECK (claim_writes >= 0)
);

INSERT INTO routing_stamp (id, view_epoch, claim_writes)
VALUES (1, 0, 0)
ON CONFLICT (id) DO NOTHING;

-- =================================================================================================
-- per-transaction dirty queue (PRIVATE row per txid => no cross-transaction contention, no
-- singleton lock mid-transaction; coalesces to ONE row per transaction)
-- =================================================================================================
CREATE TABLE IF NOT EXISTS routing_stamp_queue (
    txid       BIGINT PRIMARY KEY,
    view_dirty BOOLEAN NOT NULL DEFAULT FALSE,
    claim_count INTEGER NOT NULL DEFAULT 0
);

-- =================================================================================================
-- stage functions (run INSIDE the firing transaction; touch ONLY the private queue row)
-- =================================================================================================

-- view-dirty stage (AFTER STATEMENT => once per statement, bulk-safe). view_dirty is set with
-- ON CONFLICT DO UPDATE (not DO NOTHING) so a later visibility change still marks the row when a
-- claim upsert created it first -- the two stage events coalesce into ONE queue row per tx.
CREATE OR REPLACE FUNCTION darkforest_routing_stamp_mark_view() RETURNS trigger
    LANGUAGE plpgsql
AS $fn$
BEGIN
    INSERT INTO routing_stamp_queue (txid, view_dirty)
    VALUES (txid_current(), TRUE)
    ON CONFLICT (txid) DO UPDATE SET view_dirty = TRUE;
    RETURN NULL; -- AFTER trigger: return value is ignored
END;
$fn$;

-- claim stage (ROW-level => counts the REAL number of affected rows; claims are never a bulk path)
CREATE OR REPLACE FUNCTION darkforest_routing_stamp_mark_claim() RETURNS trigger
    LANGUAGE plpgsql
AS $fn$
BEGIN
    INSERT INTO routing_stamp_queue (txid, claim_count)
    VALUES (txid_current(), 1)
    ON CONFLICT (txid) DO UPDATE
        SET claim_count = routing_stamp_queue.claim_count + 1;
    RETURN NULL; -- AFTER trigger: return value is ignored
END;
$fn$;

-- =================================================================================================
-- precommit flush (DEFERRED CONSTRAINT TRIGGER on the queue). Runs at COMMIT: DELETE the queue row
-- RETURNING the accumulated deltas, bump the singleton ONCE. The singleton lock is taken here --
-- strictly after every user-table lock and before commit -- so no lock inversion is possible.
-- FAIL CLOSED if the singleton is missing/ambiguous. Idempotent: a repeated deferred firing finds
-- no queue row and does nothing.
-- =================================================================================================
CREATE OR REPLACE FUNCTION darkforest_routing_stamp_flush() RETURNS trigger
    LANGUAGE plpgsql
AS $fn$
DECLARE
    v_txid  bigint  := txid_current();
    v_view  boolean;
    v_claim integer;
    v_rows  integer;
BEGIN
    DELETE FROM routing_stamp_queue WHERE txid = v_txid
        RETURNING view_dirty, claim_count INTO v_view, v_claim;
    IF FOUND THEN
        UPDATE routing_stamp
           SET view_epoch   = view_epoch   + (CASE WHEN v_view THEN 1 ELSE 0 END),
               claim_writes = claim_writes + v_claim
         WHERE id = 1;
        GET DIAGNOSTICS v_rows = ROW_COUNT;
        IF v_rows <> 1 THEN
            RAISE EXCEPTION 'routing_stamp singleton missing or ambiguous; refusing to commit an unmarked write';
        END IF;
    END IF;
    RETURN NULL; -- AFTER trigger: return value is ignored
END;
$fn$;

-- =================================================================================================
-- view_epoch stage triggers (AFTER STATEMENT => once per statement, bulk-safe; NEVER a bulk row)
-- =================================================================================================

DROP TRIGGER IF EXISTS darkforest_membership_grants_view_trg ON membership_grants;
CREATE TRIGGER darkforest_membership_grants_view_trg
    AFTER INSERT OR UPDATE OR DELETE OR TRUNCATE ON membership_grants
    FOR EACH STATEMENT EXECUTE FUNCTION darkforest_routing_stamp_mark_view();

DROP TRIGGER IF EXISTS darkforest_workspaces_view_trg ON workspaces;
CREATE TRIGGER darkforest_workspaces_view_trg
    AFTER INSERT OR UPDATE OR DELETE OR TRUNCATE ON workspaces
    FOR EACH STATEMENT EXECUTE FUNCTION darkforest_routing_stamp_mark_view();

DROP TRIGGER IF EXISTS darkforest_nodes_view_trg ON nodes;
CREATE TRIGGER darkforest_nodes_view_trg
    AFTER INSERT OR UPDATE OR DELETE OR TRUNCATE ON nodes
    FOR EACH STATEMENT EXECUTE FUNCTION darkforest_routing_stamp_mark_view();

DROP TRIGGER IF EXISTS darkforest_node_graves_view_trg ON node_graves;
CREATE TRIGGER darkforest_node_graves_view_trg
    AFTER INSERT OR UPDATE OR DELETE OR TRUNCATE ON node_graves
    FOR EACH STATEMENT EXECUTE FUNCTION darkforest_routing_stamp_mark_view();

-- conversations: INSERT / DELETE / TRUNCATE + UPDATE OF every NON-CLAIM column. Claim columns
-- (owner_id, claim_rev) are staged by the separate ROW-level claim trigger below.
DROP TRIGGER IF EXISTS darkforest_conversations_view_trg ON conversations;
CREATE TRIGGER darkforest_conversations_view_trg
    AFTER INSERT OR DELETE OR TRUNCATE
    OR UPDATE OF conversation_id, forest_id, workspace_id, status, archived, hidden
    ON conversations
    FOR EACH STATEMENT EXECUTE FUNCTION darkforest_routing_stamp_mark_view();

-- node_flat: INSERT / DELETE / TRUNCATE + UPDATE OF every column EXCEPT latest_activity. A
-- latest_activity-only update (the activity hot path) does NOT match, so ingest never stages.
DROP TRIGGER IF EXISTS darkforest_node_flat_view_trg ON node_flat;
CREATE TRIGGER darkforest_node_flat_view_trg
    AFTER INSERT OR DELETE OR TRUNCATE
    OR UPDATE OF forest_id, node_id, root_id, root_sort_key, workspace_id, conversation_id,
                  kind, parent_id, depth, sibling_rank, path, path_ids, hidden, chain_hidden,
                  birth, severity, status, archived, vdc
    ON node_flat
    FOR EACH STATEMENT EXECUTE FUNCTION darkforest_routing_stamp_mark_view();

-- journal: DELETE / UPDATE / TRUNCATE only. Appends (journal INSERT) are proven by journalRange
-- and deliberately do NOT stage; a PRUNE invalidates any stale proof.
DROP TRIGGER IF EXISTS darkforest_journal_view_trg ON journal;
CREATE TRIGGER darkforest_journal_view_trg
    AFTER DELETE OR UPDATE OR TRUNCATE ON journal
    FOR EACH STATEMENT EXECUTE FUNCTION darkforest_routing_stamp_mark_view();

-- =================================================================================================
-- claimWrites stage trigger (SEPARATE; ROW-level so it counts the REAL number of affected rows)
-- =================================================================================================
DROP TRIGGER IF EXISTS darkforest_conversations_claims_trg ON conversations;
CREATE TRIGGER darkforest_conversations_claims_trg
    AFTER UPDATE OF owner_id, claim_rev ON conversations
    FOR EACH ROW EXECUTE FUNCTION darkforest_routing_stamp_mark_claim();

-- =================================================================================================
-- precommit flush constraint trigger (DEFERRED => fires at COMMIT, one flush per transaction)
-- =================================================================================================
DROP TRIGGER IF EXISTS darkforest_routing_stamp_flush_trg ON routing_stamp_queue;
CREATE CONSTRAINT TRIGGER darkforest_routing_stamp_flush_trg
    AFTER INSERT ON routing_stamp_queue
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION darkforest_routing_stamp_flush();
