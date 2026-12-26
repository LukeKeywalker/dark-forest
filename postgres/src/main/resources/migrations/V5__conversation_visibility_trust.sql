-- DarkForest M2-A security correction, migration V5 (executor A; see tools/engine/m2-reads.md A1.7).
-- ADDITIVE only: creates one trigger function + trigger and ONE CHECK constraint; no existing
-- migration version is rewritten and no existing constraint is dropped, and V1-V4 databases
-- converge by applying this one (apply order: the runner appends
-- "V5__conversation_visibility_trust" after V1..V4 in Migrations.Versions). Every DDL statement is
-- IF NOT EXISTS / DROP CONSTRAINT IF EXISTS / CREATE OR REPLACE guarded, so the migration is
-- idempotent and safe to re-run on a partially-applied database.
--
-- Two independent residuals from the round-5 measured gate are closed here:
--
--   A1.6.4  STORED-AGGREGATE / CHAIN-HIDDEN STALENESS. node_flat.vdc (visible descendant count),
--           node_flat.latest_activity (max source time over the visible subtree) and
--           node_flat.chain_hidden are build-maintained snapshots. No store/wire API mutates
--           conversations.hidden, so the staleness was only reachable via raw SQL -- but a
--           conversation hidden by raw SQL left the ancestors' stored aggregates counting /
--           timestamping the now-hidden subtree, AND (symmetrically) a conversation that was
--           hidden WHEN THE PROJECTION WAS BUILT and is later un-hidden would leave chain_hidden
--           stuck TRUE, blocking the whole subtree from ever coming back without a rebuild. The
--           trigger below repairs the affected region TRANSACTIONALLY, in the same transaction as
--           the hidden flip, so rows AND aggregates are correct BEFORE any rebuild and with zero
--           per-read cost.
--
--   A1.6.5  PATH DELIMITER SAFETY. node_flat.path_ids joins ancestor NODE ids root-first with '/'.
--           An id containing '/' would split into bogus segments that match no nodes row, silently
--           shortening the ancestry walk and potentially letting a row whose true ancestor is
--           hidden pass the live eligibility filter. Ids are opaque at the boundary, but '/' is
--           reserved as the path delimiter; this migration refuses it AT THE STORAGE BOUNDARY
--           (fail loud) in addition to the store-level refusal in PgStore/MemoryStore addNode.
--           The guard is on nodes.node_id ONLY: conversation_id is NOT a path_ids component, so a
--           CHECK on it would be superfluous for path safety and risks a plan-incompatible
--           constraint; it is deliberately omitted (round-7 review). All accepted/seeded ids are
--           slash-free, so ADD CONSTRAINT validates cleanly; a stray slash-bearing id fails the
--           migration loudly rather than corrupting interpretation.

-- =================================================================================================
-- A1.6.5 storage-boundary delimiter guard (node_id only; fail loud; ids otherwise opaque)
-- =================================================================================================
ALTER TABLE nodes DROP CONSTRAINT IF EXISTS nodes_node_id_no_delimiter;
ALTER TABLE nodes ADD CONSTRAINT nodes_node_id_no_delimiter CHECK (node_id NOT LIKE '%/%');

-- =================================================================================================
-- A1.6.4 transactional projection maintenance on a REAL conversation-hidden transition
-- =================================================================================================
CREATE OR REPLACE FUNCTION darkforest_conversation_visibility_refresh() RETURNS trigger
    LANGUAGE plpgsql
AS $fn$
DECLARE
    v_forest text    := NEW.forest_id;
    v_conv   text    := NEW.conversation_id;
    v_hidden boolean := NEW.hidden;
    region   text[];
    r        record;
BEGIN
    -- Scope strictly to a REAL hidden transition. A no-op update (hidden set to its current value)
    -- returns without touching the projection, which keeps the trigger idempotent and avoids
    -- redundant work under concurrent writers.
    IF NOT (NEW.hidden IS DISTINCT FROM OLD.hidden) THEN
        RETURN NEW;
    END IF;

    -- SCOPED LOCKING (round-7 review): compute the affected projection region -- this
    -- conversation's rows, their ancestors up to the root, and their descendants -- and lock it in
    -- a deterministic node_id order BEFORE any aggregate / chain read. Two concurrent flips that
    -- touch overlapping regions (e.g. two conversations under a common ancestor) then serialise on
    -- the shared rows instead of interleaving reads and writes; the consistent ascending lock order
    -- rules out deadlock. Locks are released at transaction end (the trigger runs inside the
    -- firing UPDATE's transaction). The region is bounded by the flip's blast radius -- never a
    -- forest-wide lock unless the flip IS forest-wide (a root conversation).
    SELECT array_agg(node_id) INTO region
      FROM (
        WITH RECURSIVE
          seeds AS (
            SELECT node_id FROM node_flat
             WHERE forest_id = v_forest AND conversation_id = v_conv
          ),
          anc AS (
            SELECT node_id FROM seeds
            UNION
            SELECT up.node_id
              FROM anc a
              JOIN node_flat cur ON cur.node_id   = a.node_id
                                AND cur.forest_id = v_forest
              JOIN node_flat up  ON up.node_id    = cur.parent_id
                                AND up.forest_id  = v_forest
             WHERE cur.parent_id IS NOT NULL
          ),
          dsc AS (
            SELECT node_id FROM seeds
            UNION
            SELECT c.node_id
              FROM dsc d
              JOIN node_flat c ON c.parent_id  = d.node_id
                              AND c.forest_id = v_forest
          )
        SELECT node_id FROM seeds
        UNION
        SELECT node_id FROM anc
        UNION
        SELECT node_id FROM dsc
      ) reg;

    IF region IS NOT NULL THEN
      -- Walk the region in deterministic node_id order, acquiring a row lock on every row BEFORE any
      -- aggregate / chain read. A plpgsql FOR-over-cursor with FOR UPDATE locks each fetched row and
      -- holds the locks until transaction end; the consistent ascending order rules out deadlock
      -- between concurrent flips touching overlapping regions. (A FOR loop is used rather than
      -- PERFORM ... FOR UPDATE for unambiguous portability; regions here are bounded by the flip's
      -- blast radius.)
      FOR r IN
        SELECT node_id
          FROM node_flat
         WHERE forest_id = v_forest
           AND node_id = ANY (region)
         ORDER BY node_id
         FOR UPDATE
      LOOP
        NULL; -- acquiring the row locks is the side effect
      END LOOP;
    END IF;

    -- Mirror the transition onto the projection's per-node resolved-hidden snapshot for this
    -- conversation's OWN rows (node_flat.hidden = node flag OR conversation flag).
    UPDATE node_flat nf
       SET hidden = COALESCE(src.hidden, FALSE) OR v_hidden
      FROM nodes src
     WHERE nf.forest_id       = v_forest
       AND nf.conversation_id = v_conv
       AND src.forest_id      = v_forest
       AND src.node_id        = nf.node_id;

    -- chain_hidden maintenance (round-7 review item 5): recompute chain_hidden TOP-DOWN over the
    -- affected subtree (this conversation's rows plus every descendant). chain_hidden(n) is the OR
    -- of resolvedHidden over n's whole ancestry; a conversation hidden WHEN THE FLAT WAS BUILT and
    -- later un-hidden would otherwise leave chain_hidden stuck TRUE and block the subtree forever.
    -- The topmost seeds (no affected parent) take their parent's CURRENT chain_hidden -- their
    -- parents are outside the affected subtree and therefore unaffected by this flip -- and the
    -- recursion propagates the recomputed value downward, so an intermediate un-hide also clears
    -- its descendants. resolvedHidden is read LIVE (nodes.hidden OR conversations.hidden).
    WITH RECURSIVE
      down AS (
        SELECT node_id FROM node_flat
         WHERE forest_id = v_forest AND conversation_id = v_conv
        UNION
        SELECT c.node_id
          FROM down d
          JOIN node_flat c ON c.parent_id  = d.node_id
                          AND c.forest_id = v_forest
      ),
      topmost AS (
        SELECT s.node_id
          FROM node_flat s
          LEFT JOIN down d ON d.node_id = s.parent_id
         WHERE s.forest_id = v_forest
           AND s.conversation_id = v_conv
           AND (s.parent_id IS NULL OR d.node_id IS NULL)
      ),
      chain AS (
        SELECT t.node_id,
               (COALESCE(p.chain_hidden, FALSE)
                OR COALESCE(nt.hidden, FALSE)
                OR COALESCE(ct.hidden, FALSE)) AS ch
          FROM topmost t
          JOIN node_flat tf       ON tf.node_id         = t.node_id
                                 AND tf.forest_id      = v_forest
          LEFT JOIN node_flat p   ON p.node_id          = tf.parent_id
                                 AND p.forest_id       = v_forest
          LEFT JOIN nodes nt      ON nt.node_id         = t.node_id
                                 AND nt.forest_id      = v_forest
          LEFT JOIN conversations ct ON ct.conversation_id = tf.conversation_id
                                 AND ct.forest_id      = v_forest
        UNION ALL
        SELECT c.node_id,
               (ch.ch OR COALESCE(nc.hidden, FALSE) OR COALESCE(cc.hidden, FALSE)) AS ch
          FROM chain ch
          JOIN node_flat c ON c.parent_id  = ch.node_id
                          AND c.forest_id = v_forest
          LEFT JOIN nodes nc      ON nc.node_id         = c.node_id
                                 AND nc.forest_id      = v_forest
          LEFT JOIN conversations cc ON cc.conversation_id = c.conversation_id
                                 AND cc.forest_id      = v_forest
      )
    UPDATE node_flat nf
       SET chain_hidden = chain.ch
      FROM chain
     WHERE nf.node_id   = chain.node_id
       AND nf.forest_id = v_forest;

    -- Recompute the hidden-aware aggregates (vdc, latest_activity) BOTTOM-UP over the AFFECTED
    -- REGION for aggregates: this conversation's rows (whose resolved-hidden flag just flipped)
    -- plus every ancestor up to the root (whose aggregates depend on them). Deeper rows are
    -- refreshed first, so each parent reads fresh child aggregates. Per-row cost is bounded by the
    -- region (depth x branching); the untouched rest of the forest is never scanned and NO rebuild
    -- is required before the corrected aggregates are observable. Descendants keep their stored
    -- aggregates (their resolvedHidden does not depend on an ancestor's conversation); their rows
    -- are governed live by the eligibility path walk + the chain_hidden refresh above.
    --
    -- resolvedHidden is read LIVE (nodes.hidden OR conversations.hidden) rather than from the
    -- possibly-stale node_flat.hidden snapshot, so the recompute is a pure function of current
    -- state; the scoped lock above serialises concurrent writers.
    FOR r IN
        WITH RECURSIVE affected AS (
            SELECT node_id, depth
              FROM node_flat
             WHERE forest_id = v_forest
               AND conversation_id = v_conv
            UNION
            SELECT up.node_id, up.depth
              FROM affected a
              JOIN node_flat cur ON cur.node_id   = a.node_id
                                AND cur.forest_id = v_forest
              JOIN node_flat up  ON up.node_id    = cur.parent_id
                                AND up.forest_id  = v_forest
             WHERE cur.parent_id IS NOT NULL
        )
        SELECT node_id FROM affected ORDER BY depth DESC
    LOOP
        UPDATE node_flat nf
           SET vdc = COALESCE((
                   SELECT SUM(1 + c.vdc)
                     FROM node_flat c
                     LEFT JOIN nodes         cn ON cn.node_id         = c.node_id
                                               AND cn.forest_id      = v_forest
                     LEFT JOIN conversations cc ON cc.conversation_id = c.conversation_id
                                               AND cc.forest_id      = v_forest
                    WHERE c.forest_id = v_forest
                      AND c.parent_id = r.node_id
                      AND NOT (COALESCE(cn.hidden, FALSE) OR COALESCE(cc.hidden, FALSE))
               ), 0),
               latest_activity = GREATEST(
                   CASE WHEN (
                           COALESCE(sn.hidden, FALSE) OR COALESCE(sc.hidden, FALSE)
                        ) THEN 0
                        ELSE COALESCE((SELECT MAX(e.source_time)
                                         FROM node_events e
                                        WHERE e.node_id = r.node_id), 0)
                   END,
                   COALESCE((
                       SELECT MAX(c.latest_activity)
                         FROM node_flat c
                         LEFT JOIN nodes         cn ON cn.node_id         = c.node_id
                                                   AND cn.forest_id      = v_forest
                         LEFT JOIN conversations cc ON cc.conversation_id = c.conversation_id
                                                   AND cc.forest_id      = v_forest
                        WHERE c.forest_id = v_forest
                          AND c.parent_id = r.node_id
                          AND NOT (COALESCE(cn.hidden, FALSE) OR COALESCE(cc.hidden, FALSE))
                   ), 0)
               )
          FROM nodes sn
          LEFT JOIN conversations sc ON sc.conversation_id = sn.conversation_id
                                   AND sc.forest_id       = v_forest
         WHERE nf.node_id   = r.node_id
           AND nf.forest_id = v_forest
           AND sn.node_id   = r.node_id
           AND sn.forest_id = v_forest;
    END LOOP;

    RETURN NEW;
END;
$fn$;

DROP TRIGGER IF EXISTS darkforest_conversations_hidden_trg ON conversations;
CREATE TRIGGER darkforest_conversations_hidden_trg
    AFTER UPDATE OF hidden ON conversations
    FOR EACH ROW
    EXECUTE FUNCTION darkforest_conversation_visibility_refresh();