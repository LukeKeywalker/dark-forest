-- M9 only. Owner-applied ONCE to a dedicated EMPTY V1..V10 database, after
-- provisioning private_auth.sessions (M5 column contract). Not an M8 migration.
-- No default identities, grants, endpoints or implicit enablement. The app roles
-- must not own these tables, issue sessions, or change profile/subject mappings.
CREATE SCHEMA m9;
CREATE TABLE m9.scope (
  singleton boolean PRIMARY KEY CHECK (singleton),
  scope_id uuid NOT NULL UNIQUE,
  workspace text NOT NULL CHECK (workspace LIKE '/%'),
  canvas_origin text NOT NULL CHECK (canvas_origin LIKE 'https://%'),
  enabled boolean NOT NULL DEFAULT false
);
-- Gateway-managed allowlist: one explicitly delegated session per individual.
-- Rotation replaces identity_ref AND digest, never reassigns an existing ref.
-- The issuer mounts the corresponding short-lived Canvas API JWT read-only in
-- the dispatcher. No raw bearer, cookie or client-selected subject is stored.
CREATE TABLE m9.individuals (
  actor text PRIMARY KEY, subject text UNIQUE NOT NULL CHECK (length(subject) BETWEEN 1 AND 256),
  identity_ref uuid UNIQUE NOT NULL, token_digest text NOT NULL UNIQUE,
  enabled boolean NOT NULL DEFAULT false
);
-- A gateway may deliver separate individual API tokens for interactive use
-- and dispatch. A subject match by itself never revives a rotated credential.
CREATE TABLE m9.bearers (
  identity_ref uuid NOT NULL REFERENCES m9.individuals(identity_ref) ON DELETE CASCADE,
  purpose text NOT NULL CHECK (purpose IN ('dispatch','interactive')),
  jwt_digest text UNIQUE NOT NULL CHECK (jwt_digest ~ '^[0-9a-f]{64}$'),
  PRIMARY KEY (identity_ref,purpose)
);
-- Least-privilege native authorizations (no management grant for a sender).
CREATE TABLE m9.native_access (
  actor text NOT NULL REFERENCES m9.individuals(actor),
  operation text NOT NULL CHECK (operation IN ('events','pause','interrupt','run')),
  PRIMARY KEY (actor,operation)
);
CREATE TABLE m9.profiles (
  alias text PRIMARY KEY CHECK (alias ~ '^[A-Za-z0-9._-]{1,32}$'),
  profile_id text UNIQUE NOT NULL CHECK (length(profile_id) BETWEEN 1 AND 256)
);
CREATE TABLE m9.profile_access (
  actor text NOT NULL REFERENCES m9.individuals(actor),
  alias text NOT NULL REFERENCES m9.profiles(alias), PRIMARY KEY(actor, alias)
);
CREATE VIEW m9.active AS
SELECT i.actor,i.subject,i.identity_ref,s.token_digest,s.expires_at,d.scope_id,d.workspace,d.canvas_origin
FROM m9.individuals i JOIN private_auth.sessions s ON s.actor=i.actor AND s.token_digest=i.token_digest
CROSS JOIN m9.scope d
WHERE i.enabled AND d.enabled AND s.revoked_at IS NULL AND s.expires_at > clock_timestamp()
AND EXISTS (SELECT FROM public.workspaces WHERE forest_id='main' AND workspace_id='mirror')
AND EXISTS (SELECT FROM public.membership_grants WHERE forest_id='main' AND workspace_id='mirror'
            AND actor_id=i.actor AND permission='Read');
CREATE VIEW m9.allowed AS
SELECT a.*,p.alias,p.profile_id FROM m9.active a JOIN m9.profile_access x USING(actor)
JOIN m9.profiles p USING(alias)
WHERE NOT EXISTS (SELECT FROM (VALUES ('Plant'),('Claim')) AS needed(perm)
  WHERE NOT EXISTS (SELECT FROM public.membership_grants g WHERE g.forest_id='main'
  AND g.workspace_id='mirror' AND g.actor_id=a.actor AND g.permission=needed.perm));

-- Immutably freeze the remote target as well as the verified requester. Never
-- re-resolve an old job to a different profile, workspace, user or scope.
CREATE TABLE m9.reservations (
  uuid text PRIMARY KEY REFERENCES public.creations(uuid),
  scope_id uuid NOT NULL, workspace text NOT NULL, canvas_origin text NOT NULL,
  profile_id text NOT NULL, identity_ref uuid NOT NULL, subject text NOT NULL
);
CREATE FUNCTION m9.bind_reservation() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
DECLARE auth m9.allowed%ROWTYPE;
BEGIN
  IF NEW.forest_id <> 'main' OR NEW.workspace_id <> 'mirror' OR NEW.phase <> 'pending'
     OR NEW.dispatch_state <> 'queued' THEN RAISE EXCEPTION 'reservation refused'; END IF;
  SELECT * INTO STRICT auth FROM m9.allowed WHERE actor=NEW.actor_id AND alias=NEW.profile;
  INSERT INTO public.creation_bindings (forest_id,uuid,actor_id,identity_ref,verified_at)
    VALUES (NEW.forest_id,NEW.uuid,NEW.actor_id,auth.identity_ref::text,NEW.planted_at);
  INSERT INTO m9.reservations VALUES (NEW.uuid,auth.scope_id,auth.workspace,auth.canvas_origin,
                                      auth.profile_id,auth.identity_ref,auth.subject);
  RETURN NEW;
END $$;
CREATE TRIGGER m9_bind AFTER INSERT ON public.creations FOR EACH ROW EXECUTE FUNCTION m9.bind_reservation();

-- Only the isolated native service can insert this receipt. An observer or an
-- existing conversation with a matching UUID/tag is NOT proof of creation.
CREATE TABLE m9.native_attempts (
  uuid text PRIMARY KEY REFERENCES m9.reservations(uuid)
);
CREATE TABLE m9.native_receipts (
  uuid text PRIMARY KEY REFERENCES m9.native_attempts(uuid), confirmed_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE m9.descendants (
  uuid text PRIMARY KEY, scope_id uuid NOT NULL REFERENCES m9.scope(scope_id)
);
-- Admission is committed BEFORE the SDK is invoked. Every final effect
-- consumes one stage at the original session/target/revision; there is no
-- retry-by-timeout, in-memory eviction, or implicit pin refresh.
CREATE TABLE m9.commands (
  command_id uuid PRIMARY KEY, actor text NOT NULL, identity_ref uuid NOT NULL,
  conversation_id text NOT NULL, claim_rev bigint NOT NULL CHECK(claim_rev > 0),
  operation text NOT NULL CHECK(operation IN ('events','pause','interrupt','run')),
  jwt_digest text NOT NULL CHECK (jwt_digest ~ '^[0-9a-f]{64}$')
);
CREATE TABLE m9.effects (
  command_id uuid REFERENCES m9.commands(command_id),
  stage text CHECK(stage IN ('append','pause','interrupt','run','cancel')),
  PRIMARY KEY(command_id,stage)
);
CREATE VIEW m9.dispatch AS
SELECT c.uuid,c.actor_id,c.profile,c.attempts,r.scope_id,r.workspace,r.canvas_origin,
       r.profile_id,r.identity_ref,r.subject
FROM public.creations c JOIN m9.reservations r USING(uuid)
JOIN public.creation_bindings b ON b.uuid=c.uuid AND b.forest_id=c.forest_id AND b.actor_id=c.actor_id
JOIN m9.allowed a ON a.actor=c.actor_id AND a.alias=c.profile AND a.profile_id=r.profile_id
 AND a.subject=r.subject AND a.identity_ref=r.identity_ref AND a.identity_ref::text=b.identity_ref
 AND a.scope_id=r.scope_id AND a.workspace=r.workspace AND a.canvas_origin=r.canvas_origin
WHERE c.forest_id='main' AND c.workspace_id='mirror' AND c.dispatch_state='dispatched' AND c.phase='pending';
CREATE FUNCTION m9.require_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF NEW.phase='confirmed' AND OLD.phase <> 'confirmed' AND
    NOT EXISTS (SELECT FROM m9.native_receipts n JOIN m9.dispatch d USING(uuid)
                WHERE n.uuid=NEW.uuid AND d.actor_id=NEW.actor_id AND d.profile=NEW.profile) THEN
    RAISE EXCEPTION 'native receipt required';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER m9_check_confirmation BEFORE UPDATE OF phase ON public.creations
FOR EACH ROW EXECUTE FUNCTION m9.require_receipt();

-- A private command can wait on the conversation lock. Validate the required
-- grants and active individual again in the very transaction changing the row.
CREATE FUNCTION m9.claim_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE claimant text := coalesce(NEW.owner_id,OLD.owner_id);
BEGIN
  IF NEW.forest_id <> 'main' OR NEW.workspace_id <> 'mirror' OR NEW.claim_rev <> OLD.claim_rev+1
     OR (NEW.owner_id IS NULL) = (OLD.owner_id IS NULL) THEN
    RAISE EXCEPTION 'invalid claim transition';
  END IF;
  PERFORM 1 FROM public.membership_grants WHERE forest_id='main' AND workspace_id='mirror'
    AND actor_id=claimant AND permission IN ('Claim','Read') ORDER BY permission FOR SHARE;
  IF NOT FOUND OR NOT EXISTS (SELECT FROM m9.active a JOIN public.membership_grants g ON
    g.actor_id=a.actor AND g.forest_id='main' AND g.workspace_id='mirror' AND g.permission='Claim'
    WHERE a.actor=claimant) THEN RAISE EXCEPTION 'claim authority unavailable'; END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER m9_claim BEFORE UPDATE OF owner_id,claim_rev ON public.conversations
FOR EACH ROW WHEN (OLD.owner_id IS DISTINCT FROM NEW.owner_id OR OLD.claim_rev <> NEW.claim_rev)
EXECUTE FUNCTION m9.claim_guard();
