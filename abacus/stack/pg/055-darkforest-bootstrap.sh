# DarkForest M5 — private PostgreSQL bootstrap (one-shot DDL) — DRAFT 3 (J3)
#
# STATUS: STATIC DRAFT 3 — worker J (Pi-Base-Local Qwen4). J3 corrections applied
# (coordinator review blocker 3). Drafts 1/2 preserved at target/verification/
# m5-J-draft{1,2}/. Lands at abacus/stack/pg/055-darkforest-bootstrap.sh.
#
# HOW IT RUNS: the pinned postgres entrypoint (postgres@sha256:e764..., PG 16.16,
# alpine) processes /docker-entrypoint-initdb.d/* EXACTLY ONCE, only on an EMPTY
# data directory, during the initdb phase (entrypoint facts verified by reading
# the pinned entrypoint in draft1 — no container was created since):
#   * a non-executable .sh file is SOURCED into the entrypoint's bash, which runs
#     `set -Eeo pipefail`. THIS FILE IS THEREFORE SOURCED: it must NOT `exit` on
#     success (that would terminate the entrypoint before the final server exec);
#     it returns normally. On FAILURE it exits non-zero, aborting initialization
#     loudly (container exits non-zero; no retry).
#   * it runs as the image's postgres user (uid/gid 70 — image fact; draft3
#     compose runs the container as 70:70 with NO capabilities), against a
#     TEMPORARY server that is SOCKET-ONLY (listen_addresses='') — every
#     statement runs over the in-container unix socket (trust; reachable only
#     inside this isolated container). The compose healthcheck's TCP gate cannot
#     race this phase (socket-only temp server).
#   * this script changes NO shell option or state of the sourcing shell (no set
#     / umask at top level).
#
# SECURITY MODEL (J3 blocker 3 — CRITICAL):
#   * The app role darkforest_app is NOT the database owner and holds NO CREATE
#     privilege on the DATABASE: a db-owner role could provision its own schema
#     (e.g. a fake private_auth) and bypass the external gateway auth entirely.
#     The darkforest database therefore stays owned by the entrypoint's bootstrap
#     superuser (postgres); darkforest_app receives CONNECT ONLY on the database.
#   * Scope is limited to the public SCHEMA: darkforest_app OWNS schema public
#     (object-level) and holds USAGE+CREATE inside it — enough for the real
#     migrations V1..V9 ( PgIntegration.bootstrapPrivate) — and nothing beyond.
#     Creating a NEW schema (private_auth, auth, ...) requires CREATE on the
#     DATABASE, which darkforest_app does NOT have => the runtime/gateway cannot
#     be tricked into self-provisioned auth tables. The rehearsal verifies:
#     datdba == postgres, has_database_privilege('darkforest_app','darkforest',
#     'CREATE') == false, no private_auth/auth schema exists, and the exact role
#     flags below.
#   * darkforest_app flags (FIXED statement): LOGIN, NOSUPERUSER, NOCREATEDB,
#     NOCREATEROLE, NOREPLICATION, NOBYPASSRLS, CONNECTION LIMIT 8. (PG16 has no
#     "NOSYSADMIN" option — the draft1/draft2 reference was an error, removed.)
#   * PUBLIC loses USAGE/CREATE on schema public; only darkforest_app may
#     use/create in it.
#   * NO pg_hba change is made here and NO lax host line is introduced (template
#     POSTGRES_INITDB_ARGS + the entrypoint's appended `host all all all
#     scram-sha-256` keep host TCP at scram-sha-256).
#   * The runtime NEVER creates private_auth or private_auth.sessions (D3 §3.1:
#     schema-qualified gateway table provisioned and OWNED by the external
#     IdP/gateway; the app role would hold SELECT-only). Until it exists, the
#     resolver fails closed and every authenticated surface answers 401 — by
#     design. This script never touches that schema.
#
# SECRET-HANDLING RULES (J3 blocker 3; D3 §1.1):
#   * The darkforest_app role password is the content of the PRIVATE mount
#     /run/secrets/pg_app_password — the DB-side copy (pg_app_password_bootstrap
#     host file, deployment owner uid 70 mode 0400; regular file, read-only, NO
#     symlink — a symlinked mount is refused here and by the app's O_NOFOLLOW
#     read, D3 §1.1).
#   * EXACT shape enforced STRICTLY (no embedded LF/CR ever — SQL-injection-proof
#     by construction; the value never enters SQL text anyway): EXACTLY 65 bytes
#     = 64 lowercase hex chars [0-9a-f] + ONE trailing LF. Any other shape
#     (short/long, uppercase, non-hex, embedded LF/CR, missing/double trailing
#     LF) is refused with a fixed closed message. This matches the generated
#     rehearsal secret (openssl rand -hex 32 + LF) and the deployment provisioning
#     contract (rollback §4.4).
#   * The password is set with psql's `\password` meta-command — the credential
#     NEVER enters: argv, any SQL script text (no interpolated SQL), any file
#     this stack creates, stdout/stderr, server logs, or the repo. Mechanism:
#     the SQL script (quoted heredoc, zero expansion) ends with
#     `\password darkforest_app`; the secret file is then streamed by `cat`
#     DIRECTLY into psql's stdin — twice, for the "New password" / "Enter it
#     again" prompt pair. The value is NEVER held in a shell variable and is
#     retained nowhere beyond psql's internal stdin buffer + the local wire
#     protocol (inherent to any password set).
#   * psql stdout/stderr go to /dev/null (NO stderr files, NO capture files):
#     nothing is recorded that could carry statement echo or prompt text, on
#     success OR failure. SERVER LOGGING IS OFF FIRST IN THE SAME SESSION
#     (log_statement='none', log_min_error_statement='panic',
#     log_min_duration_statement=-1 — all USERTSET USERSET parameters) so even
#     an error during the sequence cannot log a statement — including failures.
#     On failure only a fixed closed message is emitted.
#
# PRIVILEGE/WIRE SUMMARY:
#   * CREATE ROLE ... (fixed) -> darkforest_app owns schema public ONLY.
#   * GRANT CONNECT on the database ONLY (no ownership transfer, no DB CREATE).
#   * REVOKE ALL ON SCHEMA public FROM PUBLIC; GRANT USAGE, CREATE ... to
#     darkforest_app (migration surface only).
#   * \password via stdin (two streamed copies of the private mount).
#
# NO SEED: this script creates NO forest rows, NO identities, NO sessions — the
# runtime applies real migrations with no seed step (D3 §6).
#
# RESIDUAL RISK (static round; first authorized run confirms): \password's exact
# non-tty stdin behavior (prompt routing, line semantics) is unverified here; any
# deviation fails the psql exit status or the confirmation pair => loud init
# abort, never a silent half-state. The two-gate db healthcheck independently
# re-proves the role semantics after init.

{
	app_secret=/run/secrets/pg_app_password

	# --- private mount preconditions (fixed closed messages; path only; NO
	# --- value retention: wc/head/tail/grep stream the file, nothing is stored)
	if [ -L "$app_secret" ]; then
		printf 'darkforest bootstrap: secret mount is a symlink (refused)\n' >&2
		exit 1
	fi
	if [ ! -f "$app_secret" ]; then
		printf 'darkforest bootstrap: missing private mount %s\n' "$app_secret" >&2
		exit 1
	fi
	# EXACT shape: 65 bytes = 64 lowercase hex + one trailing LF.
	sz="$(wc -c < "$app_secret")"
	if [ "$((sz))" != 65 ]; then
		printf 'darkforest bootstrap: app secret shape invalid (need exactly 65 bytes: 64 lowercase hex + LF)\n' >&2
		exit 1
	fi
	if ! head -c 64 "$app_secret" | grep -qxE '[0-9a-f]{64}'; then
		printf 'darkforest bootstrap: app secret shape invalid (first 64 bytes must be lowercase hex; no embedded LF/CR)\n' >&2
		exit 1
	fi
	# last byte must be the single trailing LF (byte 65):
	last="$(tail -c 1 "$app_secret")"
	if [ -n "$last" ]; then
		printf 'darkforest bootstrap: app secret must end with exactly one LF\n' >&2
		exit 1
	fi

	# --- one psql session: logging OFF first, fixed statements, then \password ---
	# The secret file is streamed by cat straight into psql's stdin (twice, for
	# the prompt pair) — never via a shell variable, argv or SQL text. psql
	# stdout/stderr go to /dev/null (nothing recorded, success or failure); the
	# exit status alone decides. J5: the pipe to psql is RESTORED (the J3
	# /dev/null-streams edit had dropped it — SQL+secrets were concatenated to
	# /dev/null and the role was never created; run-2 evidence). ON_ERROR_STOP
	# makes any statement failure abort loudly; PGHOST/PGHOSTADDR are cleared
	# (mirrors the entrypoint's own docker_process_sql); --no-password prevents
	# any unexpected auth prompt; --no-psqlrc removes rc-file side effects.
	# The default unix socket is correct for the init-phase temp server (the
	# entrypoint's own init SQL uses the same socket path).
	boot_rc=0
	{
		cat <<'SQL'
SET log_statement = 'none';
SET log_min_error_statement = 'panic';
SET log_min_duration_statement = -1;
CREATE ROLE darkforest_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS CONNECTION LIMIT 8;
GRANT CONNECT ON DATABASE darkforest TO darkforest_app;
ALTER SCHEMA public OWNER TO darkforest_app;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE, CREATE ON SCHEMA public TO darkforest_app;
\password darkforest_app
SQL
		cat "$app_secret"
		cat "$app_secret"
	} | PGHOST= PGHOSTADDR= psql -X -q -v ON_ERROR_STOP=1 \
		-U postgres -d darkforest --no-password --no-psqlrc \
		> /dev/null 2> /dev/null || boot_rc=$?

	if [ "$boot_rc" != "0" ]; then
		# NEVER print captured output (none exists — /dev/null). Fixed closed
		# message only; abort initialization loudly.
		printf 'darkforest bootstrap: role provisioning failed (output suppressed)\n' >&2
		exit 1
	fi

	# Success: no output anywhere. NOTE: the darkforest database remains owned by
	# the entrypoint superuser (postgres) — darkforest_app is NOT the db owner and
	# holds no CREATE on the database (schema-scoped grants only; see header).

	# hygiene: drop transient locals from this shared sourced shell (no secret
	# value was ever held in one).
	unset sz last boot_rc app_secret

	# SUCCESS: return normally — do NOT exit. This file is SOURCED by the
	# entrypoint; the entrypoint must continue (temp-server stop, then the final
	# server exec on TCP with scram-sha-256 host auth).
}
